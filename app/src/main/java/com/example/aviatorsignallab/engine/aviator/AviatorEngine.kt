package com.example.aviatorsignallab.engine.aviator

import android.app.Application
import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.example.aviatorsignallab.analysis.FeatureExtractor
import com.example.aviatorsignallab.analysis.LiveTickCadenceAnalyzer
import com.example.aviatorsignallab.analysis.ScientificAnalysisEngine
import com.example.aviatorsignallab.db.ResearchDatabase
import com.example.aviatorsignallab.export.CsvExporter
import com.example.aviatorsignallab.export.ZipExportManager
import com.example.aviatorsignallab.model.AlertFireLog
import com.example.aviatorsignallab.model.ResearchSummary
import com.example.aviatorsignallab.probability.ProbabilityEngine
import com.example.aviatorsignallab.protocol.GameState
import com.example.aviatorsignallab.protocol.ProtocolDiscoveryEngine
import com.example.aviatorsignallab.protocol.ServerReverseEngine
import com.example.aviatorsignallab.protocol.StateChangeListener
import com.example.aviatorsignallab.sync.WebhookSyncManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class PreCrashAlertState(
    val active: Boolean,
    val roundId: String,
    val multiplier: Double,
    val confidence: String,
    val reason: String,
    val source: String,
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * Independent Aviator Telemetry & Pre-Crash Signal Engine.
 * Owns its own protocol state machine, 20ms tick-cadence freeze monitor,
 * animation hitch handler, survival probability matrix, orderbook exposure telemetry,
 * Room DB persistence, and dataset exports.
 */
class AviatorEngine(
    private val application: Application,
    private val db: ResearchDatabase,
    private val scope: CoroutineScope,
    private val onDiagnostic: (String) -> Unit
) : StateChangeListener {

    private val analysisEngine = ScientificAnalysisEngine()
    val protocolEngine = ProtocolDiscoveryEngine(this)
    val liveTickAnalyzer = LiveTickCadenceAnalyzer()
    val webhookSyncManager = WebhookSyncManager(application)
    val zipExportManager = ZipExportManager(application)

    private val alertPrefs by lazy {
        application.getSharedPreferences("alert_settings_prefs", Context.MODE_PRIVATE)
    }

    @Volatile
    private var isActiveEngine: Boolean = false

    private var tickerJob: Job? = null
    private var riskMonitorJob: Job? = null

    private val totalEventsCount = AtomicInteger(0)
    private val recentEventCounter = AtomicInteger(0)
    private var lastPacketPostTime = 0L

    private val stutterAlertFiredForRound = AtomicBoolean(false)
    private val cadenceAlertFiredForRound = AtomicBoolean(false)
    private var consecutiveFreezeHits = 0
    private var fastPathLastRoundId = ""
    private var publishedAlertRoundId = ""
    private var publishedAlertSource = ""
    private val pendingAlertLogIdsForRound = mutableMapOf<String, MutableList<Long>>()

    var lastCrashWallTime: Long = 0L
        private set
    var lastCrashFinalMultiplier: Double = 0.0
        private set
    var lastCrashedRoundId: String = ""
        private set

    var wsCount = 0
    var fetchCount = 0
    var xhrCount = 0
    var postMsgCount = 0
    var domCount = 0

    private val _connectionStatus = MutableLiveData("STANDBY")
    val connectionStatus: LiveData<String> = _connectionStatus

    private val _totalRounds = MutableLiveData(0)
    val totalRounds: LiveData<Int> = _totalRounds

    private val _totalEvents = MutableLiveData(0)
    val totalEvents: LiveData<Int> = _totalEvents

    private val _currentRoundId = MutableLiveData("--")
    val currentRoundId: LiveData<String> = _currentRoundId

    private val _currentMultiplier = MutableLiveData(1.00)
    val currentMultiplier: LiveData<Double> = _currentMultiplier

    private val _elapsedSeconds = MutableLiveData(0.0)
    val elapsedSeconds: LiveData<Double> = _elapsedSeconds

    private val _liveEventRate = MutableLiveData("0 evt/s")
    val liveEventRate: LiveData<String> = _liveEventRate

    private val _researchSummary = MutableLiveData(ResearchSummary())
    val researchSummary: LiveData<ResearchSummary> = _researchSummary

    private val _preCrashAlert = MutableLiveData<PreCrashAlertState?>()
    val preCrashAlert: LiveData<PreCrashAlertState?> = _preCrashAlert

    private val _cadenceAlertEnabled = MutableLiveData(alertPrefs.getBoolean("cadence_alert_enabled", true))
    val cadenceAlertEnabled: LiveData<Boolean> = _cadenceAlertEnabled

    private val _isTarget10xOnly = MutableLiveData(false)
    val isTarget10xOnly: LiveData<Boolean> = _isTarget10xOnly

    private val _userTargetMultiplier = MutableLiveData(2.00)
    val userTargetMultiplier: LiveData<Double> = _userTargetMultiplier

    private val _survivalEstimate = MutableLiveData(ProbabilityEngine.estimateSurvival(1.00, 2.00))
    val survivalEstimate: LiveData<ProbabilityEngine.SurvivalEstimate> = _survivalEstimate

    private val _zoneProbabilities = MutableLiveData(ProbabilityEngine.calculateZoneProbabilities(1.00))
    val zoneProbabilities: LiveData<ProbabilityEngine.ZoneProbabilities> = _zoneProbabilities

    private val _empiricalStats = MutableLiveData<ProbabilityEngine.EmpiricalStats?>()
    val empiricalStats: LiveData<ProbabilityEngine.EmpiricalStats?> = _empiricalStats

    private val _betTelemetry = MutableLiveData(ServerReverseEngine.RoundBetTelemetry("--"))
    val betTelemetry: LiveData<ServerReverseEngine.RoundBetTelemetry> = _betTelemetry

    private val _recentDisassembledPackets = MutableLiveData<List<ServerReverseEngine.DisassembledPacket>>(emptyList())
    val recentDisassembledPackets: LiveData<List<ServerReverseEngine.DisassembledPacket>> = _recentDisassembledPackets
    private val packetDisassemblyBuffer = mutableListOf<ServerReverseEngine.DisassembledPacket>()

    init {
        loadInitialStats()
    }

    fun start() {
        if (isActiveEngine) return
        isActiveEngine = true
        onDiagnostic("[AVIATOR_ENGINE] Activated")
        startTicker()
        startRiskMonitor()
    }

    fun stop() {
        isActiveEngine = false
        tickerJob?.cancel()
        riskMonitorJob?.cancel()
        tickerJob = null
        riskMonitorJob = null
        _preCrashAlert.postValue(null)
    }

    fun setConnectionStatus(status: String) {
        _connectionStatus.postValue(status)
    }

    fun setCadenceAlertEnabled(enabled: Boolean) {
        alertPrefs.edit().putBoolean("cadence_alert_enabled", enabled).apply()
        _cadenceAlertEnabled.postValue(enabled)
        onDiagnostic(if (enabled) "[CADENCE] Cadence-Freeze Alert ENABLED" else "[CADENCE] Cadence-Freeze Alert DISABLED")
    }

    fun setTarget10xMode(enabled: Boolean) {
        _isTarget10xOnly.postValue(enabled)
        onDiagnostic(if (enabled) "[TARGET_MODE] >10x Sniper Filter" else "[TARGET_MODE] Standard >=2.00x")
    }

    fun setTargetMultiplier(target: Double) {
        val validTarget = if (target >= 1.05) target else 2.00
        _userTargetMultiplier.postValue(validTarget)
        updateProbabilityEstimates(protocolEngine.currentMultiplier, validTarget)
    }

    fun verifyProvablyFair(serverSeed: String, clientSeed: String, recordedMul: Double): ServerReverseEngine.ProvablyFairResult =
        ServerReverseEngine.verifyProvablyFair(serverSeed, clientSeed, recordedMul)

    private fun updateProbabilityEstimates(
        currentMultiplier: Double,
        target: Double = _userTargetMultiplier.value ?: 2.00
    ) {
        _survivalEstimate.postValue(ProbabilityEngine.estimateSurvival(currentMultiplier, target))
        _zoneProbabilities.postValue(ProbabilityEngine.calculateZoneProbabilities(currentMultiplier))
    }

    private fun loadInitialStats() {
        scope.launch(Dispatchers.IO) {
            val rCount = db.roundDao().getRoundsCount()
            val eCount = db.liveEventDao().getTotalEventsCount()
            totalEventsCount.set(eCount)
            _totalRounds.postValue(rCount)
            _totalEvents.postValue(eCount)

            val features = db.featureDao().getAllFeatures()
            val (summary, patterns) = analysisEngine.analyzeDataset(rCount, eCount, features)
            _researchSummary.postValue(summary)
            if (patterns.isNotEmpty()) {
                protocolEngine.updateValidatedPatterns(patterns.filter { it.isValidated }.map { it.descriptor })
            }

            val allRounds = db.roundDao().getAllRounds()
            _empiricalStats.postValue(ProbabilityEngine.analyzeEmpiricalDistribution(allRounds))
        }
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch(Dispatchers.Default) {
            while (isActive && isActiveEngine) {
                delay(1000L)
                val countInSecond = recentEventCounter.getAndSet(0)
                _liveEventRate.postValue("$countInSecond evt/s")
                _totalEvents.postValue(totalEventsCount.get())

                if (protocolEngine.currentState == GameState.LIVE) {
                    val elapsed = (System.currentTimeMillis() - protocolEngine.roundStartTime).toDouble() / 1000.0
                    _elapsedSeconds.postValue(elapsed)
                }
            }
        }
    }

    private fun startRiskMonitor() {
        riskMonitorJob?.cancel()
        riskMonitorJob = scope.launch(Dispatchers.Default) {
            while (isActive && isActiveEngine) {
                delay(20L)
                if (protocolEngine.currentState == GameState.LIVE) {
                    val currentMult = protocolEngine.currentMultiplier
                    val now = System.currentTimeMillis()
                    if (currentMult >= 1.25) {
                        val freezeResult = liveTickAnalyzer.checkForFreeze(now, currentMult)
                        if (freezeResult.freezeDetected) {
                            consecutiveFreezeHits++
                            if (consecutiveFreezeHits >= 2) {
                                onCadenceFreezeConfirmed(currentMult)
                            }
                        } else {
                            consecutiveFreezeHits = 0
                        }
                    }
                }
            }
        }
    }

    private fun onCadenceFreezeConfirmed(currentMult: Double) {
        if (!isActiveEngine || _cadenceAlertEnabled.value == false) return
        val currentRound = protocolEngine.currentRoundId
        if (currentRound.isEmpty() || currentRound == "--" || currentRound == lastCrashedRoundId) return

        val now = System.currentTimeMillis()
        val crashTime = if (lastCrashWallTime > 0) lastCrashWallTime else protocolEngine.lastCrashTimestamp
        if (crashTime > 0 && (now - crashTime < 4000L)) return

        val is10x = _isTarget10xOnly.value == true
        val minThreshold = if (is10x) 10.0 else 2.0
        if (currentMult < minThreshold) return

        synchronized(this) {
            if (fastPathLastRoundId == currentRound && cadenceAlertFiredForRound.get()) return
            fastPathLastRoundId = currentRound
            cadenceAlertFiredForRound.set(true)
            liveTickAnalyzer.markAlertFired()
        }

        val corroborated = stutterAlertFiredForRound.get()
        val reason = when {
            corroborated && is10x -> "TARGET_10X_CADENCE_CONFIRMED"
            corroborated -> "CADENCE_CONFIRMED"
            is10x -> "TARGET_10X_CADENCE_FREEZE"
            else -> "CADENCE_FREEZE"
        }
        val confidence = if (corroborated) "CRITICAL" else "HIGH"

        maybePublishPreCrashAlert(
            PreCrashAlertState(true, currentRound, currentMult, confidence, reason, "CADENCE"),
            source = "CADENCE"
        )
        onDiagnostic("[$reason] Cadence freeze @ ${"%.2f".format(currentMult)}x")
    }

    fun processRawEvent(transport: String, direction: String, payload: String?) {
        if (!isActiveEngine) return

        when (transport) {
            "WEBSOCKET" -> wsCount++
            "FETCH" -> fetchCount++
            "XHR" -> xhrCount++
            "POST_MESSAGE" -> postMsgCount++
            "DOM", "CANVAS" -> domCount++
        }
        recentEventCounter.incrementAndGet()

        val safePayload = payload ?: ""
        val now = System.currentTimeMillis()

        val disassembled = ServerReverseEngine.disassemblePacket(transport, direction, safePayload)
        synchronized(packetDisassemblyBuffer) {
            if (packetDisassemblyBuffer.size >= 100) packetDisassemblyBuffer.removeAt(0)
            packetDisassemblyBuffer.add(disassembled)
            if (now - lastPacketPostTime >= 250) {
                lastPacketPostTime = now
                _recentDisassembledPackets.postValue(packetDisassemblyBuffer.toList())
            }
        }

        val telemetry = ServerReverseEngine.processPacket(disassembled.opcode, safePayload, protocolEngine.currentMultiplier)
        _betTelemetry.postValue(telemetry)

        val isMultiplierTick = transport == "WEBSOCKET" && (safePayload.contains("\"cmd\":85") || safePayload.contains("\"mul\""))
        if (isMultiplierTick) {
            liveTickAnalyzer.recordTick(now)
        }

        val event = protocolEngine.processRawEvent(transport, direction, payload)
        totalEventsCount.incrementAndGet()

        scope.launch(Dispatchers.IO) {
            try {
                db.liveEventDao().insertEvent(event)
            } catch (_: Exception) {
            }
        }
    }

    fun onAnimationStutter(deltaMs: Double, multiplierStr: String) {
        if (!isActiveEngine) return
        val now = System.currentTimeMillis()

        val crashTime = if (lastCrashWallTime > 0) lastCrashWallTime else protocolEngine.lastCrashTimestamp
        if (crashTime > 0 && (now - crashTime < 4000L)) return

        val currentRound = protocolEngine.currentRoundId
        if (currentRound.isEmpty() || currentRound == "--" || currentRound == lastCrashedRoundId) return

        val currentMult = protocolEngine.currentMultiplier
        val parsed = multiplierStr.toDoubleOrNull() ?: 0.0
        if (currentMult < 2.0 && parsed < 2.0) return
        if (currentMult < 2.0 && parsed >= 2.0) return
        if (currentMult >= 2.0 && parsed > currentMult * 1.35) return

        val lastCrashMult = if (lastCrashFinalMultiplier > 1.0) lastCrashFinalMultiplier else protocolEngine.lastCrashFinalMultiplier
        if (crashTime > 0 && (now - crashTime < 8000L)) {
            if (lastCrashMult > 1.0 && currentMult <= lastCrashMult && parsed <= lastCrashMult) {
                return
            }
        }

        val liveMult = if (parsed in 2.0..maxOf(currentMult * 1.25, 2.0)) maxOf(parsed, currentMult) else currentMult
        val is10x = _isTarget10xOnly.value == true
        val minThreshold = if (is10x) 10.0 else 2.0
        if (liveMult < minThreshold) return

        synchronized(this) {
            if (fastPathLastRoundId == currentRound && stutterAlertFiredForRound.get()) return
            fastPathLastRoundId = currentRound
            stutterAlertFiredForRound.set(true)
            liveTickAnalyzer.markAlertFired()
        }

        _currentMultiplier.postValue(liveMult)

        val corroborated = cadenceAlertFiredForRound.get()
        val reason = when {
            corroborated && is10x -> "TARGET_10X_STUTTER_CONFIRMED"
            corroborated -> "STUTTER_CONFIRMED"
            is10x -> "TARGET_10X_SNIPER"
            else -> "ANIMATION_MICRO_BLINK"
        }

        maybePublishPreCrashAlert(
            PreCrashAlertState(true, currentRound, liveMult, "CRITICAL", reason, "STUTTER"),
            source = "STUTTER"
        )
        onDiagnostic("[$reason] Render hitch @ ${"%.2f".format(liveMult)}x (${deltaMs.toInt()}ms)")
    }

    private fun alertSourcePriority(source: String): Int = when (source) {
        "STUTTER" -> 2
        "CADENCE" -> 1
        else -> 0
    }

    private fun maybePublishPreCrashAlert(candidate: PreCrashAlertState, source: String) {
        synchronized(this) {
            if (publishedAlertRoundId == candidate.roundId) {
                if (alertSourcePriority(source) <= alertSourcePriority(publishedAlertSource)) return
            }
            publishedAlertRoundId = candidate.roundId
            publishedAlertSource = source
        }
        _preCrashAlert.postValue(candidate)

        val targetMode = if (_isTarget10xOnly.value == true) "TARGET_10X" else "ALL_2X"
        val entry = AlertFireLog(
            roundId = candidate.roundId,
            source = source,
            reason = candidate.reason,
            confidence = candidate.confidence,
            targetMode = targetMode,
            fireWallTime = candidate.timestamp,
            multiplierAtFire = candidate.multiplier
        )
        scope.launch(Dispatchers.IO) {
            try {
                val insertedId = db.alertFireLogDao().insert(entry)
                synchronized(this@AviatorEngine) {
                    pendingAlertLogIdsForRound.getOrPut(candidate.roundId) { mutableListOf() }.add(insertedId)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onStateChanged(previousState: GameState, newState: GameState, currentRoundId: String, multiplier: Double) {
        _currentRoundId.postValue(currentRoundId)
        _currentMultiplier.postValue(multiplier)
        updateProbabilityEstimates(multiplier)
        ServerReverseEngine.recalculateExposure(multiplier)
        _betTelemetry.postValue(ServerReverseEngine.currentTelemetry)

        if (newState == GameState.LIVE || protocolEngine.currentState == GameState.LIVE) {
            liveTickAnalyzer.recordTick(System.currentTimeMillis())
        }

        when (newState) {
            GameState.LIVE -> _connectionStatus.postValue("OBSERVING")
            GameState.CRASH -> {
                _connectionStatus.postValue("CRASH DETECTED")
                _preCrashAlert.postValue(null)
            }
            GameState.ROUND_START -> {
                _connectionStatus.postValue("ROUND START")
                _preCrashAlert.postValue(null)
            }
            GameState.ROUND_COMPLETE -> {
                _connectionStatus.postValue("ROUND COMPLETE")
                _preCrashAlert.postValue(null)
            }
            else -> {
                _connectionStatus.postValue("CONNECTED")
                _preCrashAlert.postValue(null)
            }
        }
    }

    override fun onRoundStarted(roundId: String, startTimestamp: Long) {
        _currentRoundId.postValue(roundId)
        _currentMultiplier.postValue(1.00)
        _elapsedSeconds.postValue(0.0)
        _preCrashAlert.postValue(null)
        updateProbabilityEstimates(1.00)
        ServerReverseEngine.onRoundStart(roundId)
        _betTelemetry.postValue(ServerReverseEngine.currentTelemetry)

        synchronized(this) {
            stutterAlertFiredForRound.set(false)
            cadenceAlertFiredForRound.set(false)
            consecutiveFreezeHits = 0
            fastPathLastRoundId = roundId
            publishedAlertRoundId = ""
            publishedAlertSource = ""
        }
        liveTickAnalyzer.onNewRound(roundId)

        scope.launch(Dispatchers.IO) {
            protocolEngine.activeRound?.let {
                db.roundDao().insertRound(it)
                _totalRounds.postValue(db.roundDao().getRoundsCount())
            }
        }
    }

    override fun onRoundCrashDetected(roundId: String, finalMultiplier: Double, crashTimestamp: Long) {
        val now = System.currentTimeMillis()
        lastCrashWallTime = now
        lastCrashFinalMultiplier = finalMultiplier
        lastCrashedRoundId = roundId

        _currentMultiplier.postValue(finalMultiplier)
        _preCrashAlert.postValue(null)

        val pendingIds = synchronized(this) { pendingAlertLogIdsForRound.remove(roundId) }
        if (!pendingIds.isNullOrEmpty()) {
            scope.launch(Dispatchers.IO) {
                try {
                    val entries = db.alertFireLogDao().getForRound(roundId)
                    for (entry in entries) {
                        if (pendingIds.contains(entry.id)) {
                            entry.roundFinalMultiplier = finalMultiplier
                            entry.roundCrashWallTime = now
                            entry.leadTimeMs = now - entry.fireWallTime
                            db.alertFireLogDao().update(entry)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        synchronized(this) {
            stutterAlertFiredForRound.set(false)
            cadenceAlertFiredForRound.set(false)
            consecutiveFreezeHits = 0
            fastPathLastRoundId = ""
            publishedAlertRoundId = ""
            publishedAlertSource = ""
        }

        scope.launch(Dispatchers.IO) {
            try {
                val round = protocolEngine.completeRound() ?: return@launch
                db.roundDao().updateRound(round)

                val allRoundEvents = db.liveEventDao().getEventsForRound(roundId)
                val combinedFeatures = FeatureExtractor.extractPreCrashFeatures(round, allRoundEvents) +
                    FeatureExtractor.extractControlFeatures(round, allRoundEvents)
                db.featureDao().insertFeatures(combinedFeatures)

                withContext(Dispatchers.Default) {
                    val allFeatures = db.featureDao().getAllFeatures()
                    val totalRCount = db.roundDao().getRoundsCount()
                    val totalECount = totalEventsCount.get()

                    val (summary, patterns) = analysisEngine.analyzeDataset(totalRCount, totalECount, allFeatures)
                    if (patterns.isNotEmpty()) {
                        db.featureDao().insertPatterns(patterns)
                        protocolEngine.updateValidatedPatterns(patterns.filter { it.isValidated }.map { it.descriptor })
                    }
                    _researchSummary.postValue(summary)
                    _totalRounds.postValue(totalRCount)

                    val allRounds = db.roundDao().getAllRounds()
                    _empiricalStats.postValue(ProbabilityEngine.analyzeEmpiricalDistribution(allRounds))
                }

                onDiagnostic("[CADENCE] Round @ ${"%.2f".format(round.finalMultiplier)}x | ${liveTickAnalyzer.getDiagnostics()}")

                if (webhookSyncManager.isSyncEnabled) {
                    webhookSyncManager.sendRoundTelemetry(round, allRoundEvents).onSuccess {
                        onDiagnostic("[WEBHOOK] Sent round ${round.roundId}")
                    }.onFailure { err ->
                        onDiagnostic("[WEBHOOK] Failed: ${err.message}")
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    fun clearDatabase(onComplete: () -> Unit) {
        scope.launch(Dispatchers.IO) {
            db.roundDao().clearAll()
            db.liveEventDao().clearAll()
            db.featureDao().clearFeatures()
            db.featureDao().clearPatterns()
            db.alertFireLogDao().clearAll()
            synchronized(this@AviatorEngine) { pendingAlertLogIdsForRound.clear() }

            liveTickAnalyzer.onNewRound("")
            _totalRounds.postValue(0)
            totalEventsCount.set(0)
            _totalEvents.postValue(0)
            _researchSummary.postValue(ResearchSummary())
            _empiricalStats.postValue(null)
            onComplete()
        }
    }

    suspend fun exportCsv(type: String): File = withContext(Dispatchers.IO) {
        val exportDir = File(application.getExternalFilesDir(null), "exports").apply { mkdirs() }
        when (type.uppercase()) {
            "ROUNDS" -> File(exportDir, "rounds_${System.currentTimeMillis()}.csv").also {
                CsvExporter.exportRounds(db.roundDao().getAllRounds(), it)
            }
            "EVENTS" -> File(exportDir, "live_events_${System.currentTimeMillis()}.csv").also {
                CsvExporter.exportLiveEvents(db.liveEventDao().getAllEvents(), it)
            }
            "FEATURES" -> File(exportDir, "round_features_${System.currentTimeMillis()}.csv").also {
                CsvExporter.exportFeatures(db.featureDao().getAllFeatures(), it)
            }
            "ALERTS" -> File(exportDir, "alert_fire_log_${System.currentTimeMillis()}.csv").also {
                CsvExporter.exportAlertFireLog(db.alertFireLogDao().getAll(), it)
            }
            else -> File(exportDir, "protocol_fields_${System.currentTimeMillis()}.csv").also {
                CsvExporter.exportProtocolFields(db.liveEventDao().getAllEvents(), it)
            }
        }
    }
}
