package com.example.aviatorsignallab.engine.colour

import android.app.Application
import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.example.aviatorsignallab.ai.AiConsensusEngine
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Independent Colour Prediction Engine controller.
 * Owns its own lifecycle (start/stop), CDN rollover sync, 1-second timer loop,
 * multi-room state, statistical predictor, optional AI consensus overlay, and CSV export.
 */
class ColourPredictionEngine(
    private val application: Application,
    private val scope: CoroutineScope,
    private val onDiagnostic: (String) -> Unit
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val aiPrefs by lazy {
        application.getSharedPreferences("ai_engine_prefs", Context.MODE_PRIVATE)
    }

    @Volatile
    private var isActiveEngine: Boolean = false

    private val gson = Gson()
    private var tickerJob: Job? = null
    private var pollerJob: Job? = null
    private var lastFetchTimeByRoom = mutableMapOf<ColourRoom, Long>()

    private val _activeRoom = MutableLiveData(ColourRoom.ROOM_30S)
    val activeRoom: LiveData<ColourRoom> = _activeRoom

    private val _issueInfo = MutableLiveData(
        ColourIssueInfo("--", 0, false, ColourRoom.ROOM_30S, "STANDBY")
    )
    val issueInfo: LiveData<ColourIssueInfo> = _issueInfo

    private val _history = MutableLiveData<List<ColourDraw>>(emptyList())
    val history: LiveData<List<ColourDraw>> = _history

    private val _trends = MutableLiveData(ColourTrendMetrics())
    val trends: LiveData<ColourTrendMetrics> = _trends

    private val _prediction = MutableLiveData(ColourPrediction())
    val prediction: LiveData<ColourPrediction> = _prediction

    private val _auditStats = MutableLiveData(ColourAuditStats())
    val auditStats: LiveData<ColourAuditStats> = _auditStats

    private val _auditHistory = MutableLiveData<List<ColourPredictionAudit>>(emptyList())
    val auditHistory: LiveData<List<ColourPredictionAudit>> = _auditHistory

    private val _aiProvider = MutableLiveData(
        AiConsensusEngine.AiProvider.fromCode(aiPrefs.getString("ai_provider", "OPENAI") ?: "OPENAI")
    )
    val aiProvider: LiveData<AiConsensusEngine.AiProvider> = _aiProvider

    private val _aiApiKey = MutableLiveData(aiPrefs.getString("ai_api_key", "") ?: "")
    val aiApiKey: LiveData<String> = _aiApiKey

    private val _aiStatus = MutableLiveData(buildAiStatusText(_aiProvider.value!!, _aiApiKey.value!!))
    val aiStatus: LiveData<String> = _aiStatus

    private val _engineStatus = MutableLiveData("STANDBY")
    val engineStatus: LiveData<String> = _engineStatus

    private val protocolEngine: ColourProtocolEngine = ColourProtocolEngine(object : ColourProtocolEngine.Listener {
        override fun onRoomUpdated(
            room: ColourRoom,
            issue: ColourIssueInfo,
            history: List<ColourDraw>,
            trends: ColourTrendMetrics,
            prediction: ColourPrediction
        ) {
            if (room != _activeRoom.value) return
            _issueInfo.postValue(issue)
            _history.postValue(history)
            _trends.postValue(trends)
            _prediction.postValue(prediction)
            _auditHistory.postValue(protocolEngine.getAuditLog(room))
            if (history.isNotEmpty()) {
                _engineStatus.postValue("LIVE")
            }
        }

        override fun onNewDraw(room: ColourRoom, draw: ColourDraw, history: List<ColourDraw>) {
            saveRoomHistoryCache(room, history)
            if (room != _activeRoom.value) return
            val state = protocolEngine.getActiveRoomState()
            requestAiConsensusAsync(room, history, state.currentPeriod, state.prediction)
        }

        override fun onAuditUpdated(room: ColourRoom, stats: ColourAuditStats, latest: ColourPredictionAudit?) {
            if (room != _activeRoom.value) return
            _auditStats.postValue(stats)
            _auditHistory.postValue(protocolEngine.getAuditLog(room))
        }

        override fun onDomRoomDetected(room: ColourRoom) {
            if (isActiveEngine && _activeRoom.value != room) {
                setRoom(room)
            }
        }
    })

    private fun buildAiStatusText(provider: AiConsensusEngine.AiProvider, key: String): String {
        return if (key.isBlank()) {
            "Local Quantitative Model Active"
        } else {
            "${provider.displayName} + Local Ensemble"
        }
    }

    fun start() {
        if (isActiveEngine) return
        isActiveEngine = true
        _engineStatus.postValue(if ((_history.value?.size ?: 0) > 0) "LIVE" else "SYNCING")
        onDiagnostic("[COLOUR_ENGINE] Activated (Room=${(_activeRoom.value ?: ColourRoom.ROOM_30S).shortLabel})")

        // Restore cached draws so Markov/Walk-Forward has rich history immediately
        scope.launch(Dispatchers.IO) {
            for (room in ColourRoom.entries) {
                loadRoomHistoryCache(room)
            }
        }

        tickerJob?.cancel()
        tickerJob = scope.launch(Dispatchers.Default) {
            while (isActive && isActiveEngine) {
                protocolEngine.tickLocalClocks()
                delay(1000L)
            }
        }

        pollerJob?.cancel()
        pollerJob = scope.launch(Dispatchers.IO) {
            // Immediate fetch for active room on activation
            val active = _activeRoom.value ?: ColourRoom.ROOM_30S
            fetchRoomHistory(active)

            while (isActive && isActiveEngine) {
                val room = _activeRoom.value ?: ColourRoom.ROOM_30S
                val state = protocolEngine.getActiveRoomState()
                val rem = state.remainingSeconds
                val now = System.currentTimeMillis()
                val lastFetch = lastFetchTimeByRoom[room] ?: 0L

                // Poll rapidly right around round rollover (<= 2s or >= cycle - 5s) so P arrives before P+1 locks
                val nearRollover = rem <= 2 || rem >= (room.cycleSeconds - 5)
                val minGap = if (nearRollover) 1400L else 9000L

                if (now - lastFetch >= minGap) {
                    fetchRoomHistory(room)
                }
                delay(1000L)
            }
        }
    }

    fun stop() {
        isActiveEngine = false
        tickerJob?.cancel()
        pollerJob?.cancel()
        tickerJob = null
        pollerJob = null
        _engineStatus.postValue("STANDBY")
    }

    fun setRoom(room: ColourRoom) {
        _activeRoom.postValue(room)
        protocolEngine.setActiveRoom(room)
        if (isActiveEngine) {
            scope.launch(Dispatchers.IO) {
                fetchRoomHistory(room)
            }
        }
    }

    fun isColourTraffic(url: String, payload: String?): Boolean =
        protocolEngine.isColourTraffic(url, payload)

    fun processNetworkPayload(transport: String, url: String, payload: String?) {
        if (!isActiveEngine) return
        protocolEngine.processPayload(transport, url, payload)
    }

    fun refreshAllRooms() {
        if (!isActiveEngine) return
        _engineStatus.postValue("SYNCING")
        scope.launch(Dispatchers.IO) {
            protocolEngine.clearAll()
            for (room in ColourRoom.entries) {
                runCatching { File(application.filesDir, "colour_cache_${room.roomCode}.json").delete() }
            }
            _history.postValue(emptyList())
            _trends.postValue(ColourTrendMetrics())
            _prediction.postValue(ColourPrediction())
            _auditStats.postValue(ColourAuditStats())
            _auditHistory.postValue(emptyList())

            val active = _activeRoom.value ?: ColourRoom.ROOM_30S
            fetchRoomHistory(active)
            for (room in ColourRoom.entries) {
                if (room != active) fetchRoomHistory(room)
            }
        }
    }

    private fun fetchRoomHistory(room: ColourRoom) {
        lastFetchTimeByRoom[room] = System.currentTimeMillis()
        try {
            val ts = System.currentTimeMillis()
            val url = "https://draw.ar-lottery06.com/WinGo/${room.roomCode}/GetHistoryIssuePage.json?_t=$ts"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                .header("Pragma", "no-cache")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string()
                    if (!body.isNullOrBlank()) {
                        protocolEngine.processPayload("CDN", url, body)
                        saveRoomHistoryCache(room, protocolEngine.getRecentResults(room))
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun saveRoomHistoryCache(room: ColourRoom, history: List<ColourDraw>) {
        if (history.isEmpty()) return
        try {
            val file = File(application.filesDir, "colour_cache_${room.roomCode}.json")
            file.writeText(gson.toJson(history.take(250)), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun loadRoomHistoryCache(room: ColourRoom) {
        try {
            val file = File(application.filesDir, "colour_cache_${room.roomCode}.json")
            if (!file.exists()) return
            val type = object : TypeToken<List<ColourDraw>>() {}.type
            val cached: List<ColourDraw> = gson.fromJson(file.readText(Charsets.UTF_8), type) ?: return
            if (cached.isNotEmpty()) {
                protocolEngine.updateRoomHistory(room, cached)
            }
        } catch (_: Exception) {
        }
    }

    fun saveAiConfig(provider: AiConsensusEngine.AiProvider, key: String) {
        val trimmed = key.trim()
        aiPrefs.edit()
            .putString("ai_provider", provider.code)
            .putString("ai_api_key", trimmed)
            .apply()
        _aiProvider.postValue(provider)
        _aiApiKey.postValue(trimmed)
        _aiStatus.postValue(buildAiStatusText(provider, trimmed))
    }

    private fun requestAiConsensusAsync(
        room: ColourRoom,
        history: List<ColourDraw>,
        targetPeriod: String,
        baseline: ColourPrediction
    ) {
        val key = _aiApiKey.value ?: ""
        if (key.isBlank() || history.size < 4) return
        val provider = _aiProvider.value ?: AiConsensusEngine.AiProvider.OPENAI

        scope.launch(Dispatchers.IO) {
            try {
                val ai = AiConsensusEngine.analyzeRounds(provider, key, history, targetPeriod) ?: return@launch
                val agreesOnColour = ai.recommendedColor.equals(baseline.predictedColour.name, ignoreCase = true)
                val updatedConf = if (agreesOnColour && baseline.isActionable) {
                    (baseline.primaryConfidencePct + 3).coerceAtMost(72)
                } else {
                    baseline.primaryConfidencePct
                }
                val consensusTag = if (agreesOnColour) {
                    "${baseline.modelConsensus} • AI Agrees (${provider.code})"
                } else {
                    "${baseline.modelConsensus} • AI Diverges (${ai.recommendedColor})"
                }
                val updated = baseline.copy(
                    primaryConfidencePct = updatedConf,
                    modelConsensus = consensusTag,
                    reasoning = "${baseline.reasoning} • AI: ${ai.reasoning}"
                )
                protocolEngine.applyAiOverride(room, updated)
            } catch (_: Exception) {
            }
        }
    }

    fun exportCsvFile(): File {
        val room = _activeRoom.value ?: ColourRoom.ROOM_30S
        val exportDir = File(application.getExternalFilesDir(null), "exports").apply { mkdirs() }
        val file = File(exportDir, "colour_audit_${room.roomCode}_${System.currentTimeMillis()}.csv")
        file.writeText(protocolEngine.exportAuditCsv(room), Charsets.UTF_8)
        return file
    }
}
