package com.example.aviatorsignallab.engine.colour

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Protocol parser, per-room state machine, and unbiased prediction auditor for Colour Prediction (WinGo).
 * Maintains isolated state across 30s, 1m, 3m, and 5m rooms.
 */
class ColourProtocolEngine(
    private val listener: Listener? = null
) {
    interface Listener {
        fun onRoomUpdated(
            room: ColourRoom,
            issue: ColourIssueInfo,
            history: List<ColourDraw>,
            trends: ColourTrendMetrics,
            prediction: ColourPrediction
        ) {}

        fun onNewDraw(room: ColourRoom, draw: ColourDraw, history: List<ColourDraw>) {}
        fun onAuditUpdated(room: ColourRoom, stats: ColourAuditStats, latest: ColourPredictionAudit?) {}
        fun onDomRoomDetected(room: ColourRoom) {}
    }

    data class LockedPrediction(
        val prediction: ColourPrediction,
        val basedOnLatestPeriod: String
    )

    data class RoomState(
        val room: ColourRoom,
        var currentPeriod: String = "--",
        var remainingSeconds: Int = 0,
        var isLocked: Boolean = false,
        var issueSource: String = "SYNCING",
        var lastDomSyncWallTime: Long = 0L,
        var lastRolloverWallTime: Long = 0L,
        val history: MutableList<ColourDraw> = mutableListOf(),
        var trends: ColourTrendMetrics = ColourTrendMetrics(),
        var prediction: ColourPrediction = ColourPrediction(),
        val pendingPredictions: MutableMap<String, LockedPrediction> = mutableMapOf(),
        val auditHistory: MutableList<ColourPredictionAudit> = mutableListOf(),
        var cooldownRemaining: Int = 0
    )

    val roomStates: Map<ColourRoom, RoomState> = ColourRoom.entries.associateWith { RoomState(it) }

    @Volatile
    var activeRoom: ColourRoom = ColourRoom.ROOM_30S
        private set

    fun setActiveRoom(room: ColourRoom) {
        activeRoom = room
        val state = roomStates[room] ?: return
        val issue = ColourIssueInfo(state.currentPeriod, state.remainingSeconds, state.isLocked, room, state.issueSource)
        listener?.onRoomUpdated(room, issue, state.history.toList(), state.trends, state.prediction)
        listener?.onAuditUpdated(room, getAuditStats(room), state.auditHistory.firstOrNull())
    }

    fun getActiveRoomState(): RoomState = roomStates[activeRoom] ?: roomStates.values.first()

    fun isColourTraffic(url: String, payload: String?): Boolean {
        val lowerUrl = url.lowercase()
        val lowerPayload = (payload ?: "").lowercase()

        val isUrlMatch = lowerUrl.contains("wingo") ||
            lowerUrl.contains("lottery") ||
            lowerUrl.contains("emerdlist") ||
            lowerUrl.contains("gethistoryissuepage") ||
            lowerUrl.contains("getgameissue") ||
            lowerUrl.contains("getwinthelotteryresult") ||
            lowerUrl.contains("wingo_dom")

        val isPayloadMatch = lowerPayload.contains("issuenumber") ||
            lowerPayload.contains("periodid") ||
            lowerPayload.contains("wingo_dom_sync") ||
            lowerPayload.contains("wingo_live_state") ||
            lowerPayload.contains("gethistoryissuepage") ||
            (lowerPayload.contains("\"number\"") && lowerPayload.contains("\"color\"") && lowerPayload.contains("\"premium\""))

        return isUrlMatch || isPayloadMatch
    }

    @Synchronized
    fun processPayload(transport: String, url: String, payload: String?) {
        if (payload.isNullOrBlank()) return
        try {
            val trimmed = payload.trim()
            val cleanJson = if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                trimmed
            } else {
                val idx = trimmed.indexOfAny(charArrayOf('{', '['))
                if (idx != -1) trimmed.substring(idx) else trimmed
            }

            val element = JsonParser.parseString(cleanJson)
            if (element.isJsonObject) {
                parseJsonObject(element.asJsonObject, url, transport)
            } else if (element.isJsonArray) {
                parseResultsArray(element.asJsonArray, ColourRoom.fromString(url))
            }
        } catch (_: Exception) {
        }
    }

    private fun JsonObject.optStringSafe(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.optIntSafe(key: String): Int? = try {
        get(key)?.takeIf { it.isJsonPrimitive }?.asInt
    } catch (_: Exception) {
        null
    }

    private fun JsonObject.optBoolSafe(key: String): Boolean? = try {
        get(key)?.takeIf { it.isJsonPrimitive }?.asBoolean
    } catch (_: Exception) {
        null
    }

    private fun parseJsonObject(obj: JsonObject, url: String, transport: String) {
        val typeStr = obj.optStringSafe("type") ?: ""
        if (typeStr == "WINGO_DOM_SYNC" || typeStr == "WINGO_LIVE_STATE") {
            val roomStr = obj.optStringSafe("gameType") ?: "30sec"
            val period = obj.optStringSafe("periodId") ?: "--"
            val periodRoom = ColourRoom.fromPeriodId(period)
            val room = periodRoom ?: ColourRoom.fromString(roomStr)
            val seconds = obj.optIntSafe("remainingSeconds") ?: 0
            val isLocked = obj.optBoolSafe("isLocked") ?: (seconds <= 5)
            if (periodRoom != null && periodRoom != activeRoom) {
                listener?.onDomRoomDetected(periodRoom)
            }
            updateRoomIssue(room, period, seconds, isLocked, source = "DOM")
            return
        }

        var detectedRoom = ColourRoom.fromString(url)
        obj.optStringSafe("gameCode")?.let { detectedRoom = ColourRoom.fromString(it) }
        obj.optIntSafe("typeId")?.let { tid ->
            when (tid) {
                30 -> detectedRoom = ColourRoom.ROOM_30S
                1 -> detectedRoom = ColourRoom.ROOM_1M
                2 -> detectedRoom = ColourRoom.ROOM_3M
                3 -> detectedRoom = ColourRoom.ROOM_5M
            }
        }

        val periodCandidate = obj.optStringSafe("issueNumber")
            ?: obj.optStringSafe("periodId")
            ?: obj.optStringSafe("issue")

        if (periodCandidate != null) {
            ColourRoom.fromPeriodId(periodCandidate)?.let { detectedRoom = it }
        }

        val timeRemaining = obj.optIntSafe("countdown")
            ?: obj.optIntSafe("remainingTime")
            ?: obj.optIntSafe("seconds")

        if (periodCandidate != null && timeRemaining != null && isValidPeriodId(periodCandidate)) {
            val src = if (transport == "CDN") "CDN" else "NET"
            updateRoomIssue(detectedRoom, periodCandidate, timeRemaining, timeRemaining <= 5, source = src)
        }

        for (key in listOf("data", "list", "history", "rows")) {
            if (!obj.has(key)) continue
            val child = obj.get(key)
            if (child.isJsonArray) {
                parseResultsArray(child.asJsonArray, detectedRoom)
            } else if (child.isJsonObject) {
                parseJsonObject(child.asJsonObject, url, transport)
            }
        }

        if (obj.has("number") || obj.has("openNumber") || obj.has("winNumber") || obj.has("premium")) {
            val draw = extractSingleDraw(obj)
            if (draw != null) {
                val targetRoom = ColourRoom.fromPeriodId(draw.periodId) ?: detectedRoom
                registerNewDraw(targetRoom, draw)
            }
        }
    }

    private fun parseResultsArray(arr: JsonArray, fallbackRoom: ColourRoom) {
        val extracted = mutableListOf<ColourDraw>()
        var targetRoom = fallbackRoom
        for (item in arr) {
            if (!item.isJsonObject) continue
            val draw = extractSingleDraw(item.asJsonObject)
            if (draw != null) {
                ColourRoom.fromPeriodId(draw.periodId)?.let { targetRoom = it }
                extracted.add(draw)
            }
        }
        if (extracted.isNotEmpty()) {
            updateRoomHistory(targetRoom, extracted)
        }
    }

    private fun extractSingleDraw(obj: JsonObject): ColourDraw? {
        val numVal = listOf("number", "openNumber", "winNumber", "premium")
            .firstNotNullOfOrNull { key -> obj.optStringSafe(key)?.toIntOrNull() }
            ?: return null

        if (numVal !in 0..9) return null

        val period = obj.optStringSafe("issueNumber")
            ?: obj.optStringSafe("periodId")
            ?: obj.optStringSafe("issue")
            ?: return null

        if (!isValidPeriodId(period)) return null

        val size = if (numVal >= 5) "BIG" else "SMALL"
        val baseColour = if (numVal % 2 == 1) "GREEN" else "RED"
        val isViolet = (numVal == 0 || numVal == 5)
        val colourName = when (numVal) {
            0 -> "RED_VIOLET"
            5 -> "GREEN_VIOLET"
            1, 3, 7, 9 -> "GREEN"
            else -> "RED"
        }

        return ColourDraw(
            periodId = period,
            number = numVal,
            size = size,
            colour = colourName,
            baseColour = baseColour,
            isViolet = isViolet
        )
    }

    private fun isValidPeriodId(period: String): Boolean =
        period != "--" && period.length >= 8 && period.all { it.isDigit() }

    @Synchronized
    fun updateRoomIssue(
        room: ColourRoom,
        period: String,
        remainingSeconds: Int,
        isLocked: Boolean,
        source: String = "CLOCK"
    ) {
        val state = roomStates[room] ?: return
        val latestNum = state.history.firstOrNull()?.periodId?.toLongOrNull()
        val incomingNum = period.toLongOrNull()

        val resolvedPeriod = when {
            incomingNum != null && (latestNum == null || incomingNum > latestNum) -> period
            latestNum != null -> (latestNum + 1L).toString()
            else -> period
        }

        val periodChanged = state.currentPeriod != resolvedPeriod
        state.currentPeriod = resolvedPeriod
        state.remainingSeconds = remainingSeconds.coerceIn(0, room.cycleSeconds)
        state.isLocked = isLocked
        state.issueSource = source
        if (source == "DOM") {
            state.lastDomSyncWallTime = System.currentTimeMillis()
        }

        if (periodChanged && state.history.size >= 4) {
            val newPred = applyCooldownIfNeeded(state, ColourPredictionModel.predict(state.history.toList(), resolvedPeriod))
            state.prediction = newPred
            lockPredictionForTarget(state, newPred)
        } else if (state.history.isNotEmpty() && state.prediction.targetPeriod != resolvedPeriod) {
            val newPred = applyCooldownIfNeeded(state, ColourPredictionModel.predict(state.history.toList(), resolvedPeriod))
            state.prediction = newPred
            lockPredictionForTarget(state, newPred)
        }

        val issue = ColourIssueInfo(state.currentPeriod, state.remainingSeconds, state.isLocked, room, state.issueSource)
        if (room == activeRoom) {
            listener?.onRoomUpdated(room, issue, state.history.toList(), state.trends, state.prediction)
        }
    }

    /**
     * Advances local 1-second countdown smoothly when DOM sync is absent or between polls.
     */
    @Synchronized
    fun tickLocalClocks(nowMs: Long = System.currentTimeMillis()) {
        for (room in ColourRoom.entries) {
            val state = roomStates[room] ?: continue
            // If DOM recently updated within 1.5s, trust DOM's exact countdown
            if (nowMs - state.lastDomSyncWallTime < 1500L) continue

            if (state.remainingSeconds > 0) {
                state.remainingSeconds -= 1
                state.isLocked = state.remainingSeconds <= 5
            } else {
                // Derive aligned countdown from epoch seconds modulo room cycle
                val epochSec = nowMs / 1000L
                val rem = (room.cycleSeconds - (epochSec % room.cycleSeconds).toInt()).let {
                    if (it == 0) room.cycleSeconds else it
                }
                state.remainingSeconds = rem
                state.isLocked = rem <= 5
            }

            if (state.currentPeriod == "--" && state.history.isNotEmpty()) {
                state.history.firstOrNull()?.periodId?.toLongOrNull()?.let { latest ->
                    state.currentPeriod = (latest + 1L).toString()
                }
            }

            if (room == activeRoom) {
                val issue = ColourIssueInfo(
                    currentPeriod = state.currentPeriod,
                    remainingSeconds = state.remainingSeconds,
                    isLocked = state.isLocked,
                    room = room,
                    source = if (state.issueSource == "DOM") "CLOCK" else state.issueSource
                )
                listener?.onRoomUpdated(room, issue, state.history.toList(), state.trends, state.prediction)
            }
        }
    }

    @Synchronized
    fun updateRoomHistory(room: ColourRoom, draws: List<ColourDraw>) {
        val state = roomStates[room] ?: return
        val validDraws = draws.filter { isValidPeriodId(it.periodId) }
        if (validDraws.isEmpty()) return

        val previousLatest = state.history.firstOrNull()?.periodId
        val newlyAdded = mutableListOf<ColourDraw>()

        val existingIds = state.history.map { it.periodId }.toMutableSet()
        for (item in validDraws) {
            if (existingIds.add(item.periodId)) {
                state.history.add(item)
                newlyAdded.add(item)
            }
        }
        state.history.sortByDescending { it.periodId.toLongOrNull() ?: 0L }
        while (state.history.size > 500) {
            state.history.removeAt(state.history.size - 1)
        }

        // Audit any newly arrived draws against committed pending predictions (ordered oldest -> newest)
        for (item in newlyAdded.sortedBy { it.periodId.toLongOrNull() ?: 0L }) {
            if (state.pendingPredictions.containsKey(item.periodId)) {
                auditDrawResult(room, item)
            }
        }

        val newLatest = state.history.firstOrNull()?.periodId
        if (newLatest != null && newLatest != previousLatest) {
            state.lastRolloverWallTime = System.currentTimeMillis()
            newLatest.toLongOrNull()?.let { latestNum ->
                val curNum = state.currentPeriod.toLongOrNull()
                if (curNum == null || curNum <= latestNum) {
                    state.currentPeriod = (latestNum + 1L).toString()
                    state.remainingSeconds = room.cycleSeconds
                    state.isLocked = false
                    state.issueSource = "CDN"
                }
            }
        }

        val snapshot = state.history.toList()
        state.trends = ColourPredictionModel.analyzeTrends(snapshot)
        val pred = applyCooldownIfNeeded(state, ColourPredictionModel.predict(snapshot, state.currentPeriod))
        state.prediction = pred
        lockPredictionForTarget(state, pred)

        val issue = ColourIssueInfo(state.currentPeriod, state.remainingSeconds, state.isLocked, room, state.issueSource)
        if (room == activeRoom) {
            listener?.onRoomUpdated(room, issue, snapshot, state.trends, pred)
        }
    }

    @Synchronized
    private fun registerNewDraw(room: ColourRoom, draw: ColourDraw) {
        if (!isValidPeriodId(draw.periodId)) return
        val state = roomStates[room] ?: return

        auditDrawResult(room, draw)

        var added = false
        if (state.history.none { it.periodId == draw.periodId }) {
            state.history.add(draw)
            state.history.sortByDescending { it.periodId.toLongOrNull() ?: 0L }
            while (state.history.size > 500) {
                state.history.removeAt(state.history.size - 1)
            }
            added = true
        }

        if (added) {
            draw.periodId.toLongOrNull()?.let { latestNum ->
                val curNum = state.currentPeriod.toLongOrNull()
                if (curNum == null || curNum <= latestNum) {
                    state.currentPeriod = (latestNum + 1L).toString()
                    state.remainingSeconds = room.cycleSeconds
                    state.isLocked = false
                }
            }
        }

        val snapshot = state.history.toList()
        state.trends = ColourPredictionModel.analyzeTrends(snapshot)
        val pred = applyCooldownIfNeeded(state, ColourPredictionModel.predict(snapshot, state.currentPeriod))
        state.prediction = pred
        lockPredictionForTarget(state, pred)

        val issue = ColourIssueInfo(state.currentPeriod, state.remainingSeconds, state.isLocked, room, state.issueSource)
        if (room == activeRoom) {
            if (added) listener?.onNewDraw(room, draw, snapshot)
            listener?.onRoomUpdated(room, issue, snapshot, state.trends, pred)
        }
    }

    /**
     * Locks or upgrades the pending prediction for [pred.targetPeriod].
     * Critical fix: when DOM advances to period P+1 a second or two before CDN returns period P's draw,
     * the initial prediction was computed without draw P. Once draw P arrives (making basedOnLatestPeriod
     * newer), we MUST upgrade the prediction for P+1 so it uses the true t-1 draw instead of stale t-2.
     */
    private fun lockPredictionForTarget(state: RoomState, pred: ColourPrediction) {
        if (!isValidPeriodId(pred.targetPeriod)) return
        val latestInHistory = state.history.firstOrNull()?.periodId ?: ""
        val existing = state.pendingPredictions[pred.targetPeriod]

        val shouldStore = when {
            existing == null -> true
            existing.prediction.modelConsensus.startsWith("Awaiting") -> true
            latestInHistory.isNotEmpty() &&
                (latestInHistory.toLongOrNull() ?: 0L) > (existing.basedOnLatestPeriod.toLongOrNull() ?: 0L) -> true
            else -> false
        }

        if (shouldStore) {
            state.pendingPredictions[pred.targetPeriod] = LockedPrediction(pred, latestInHistory)
        }

        if (state.pendingPredictions.size > 30) {
            val oldestKey = state.pendingPredictions.keys.minByOrNull { it.toLongOrNull() ?: Long.MAX_VALUE }
            if (oldestKey != null && oldestKey != pred.targetPeriod) {
                state.pendingPredictions.remove(oldestKey)
            }
        }
    }

    /**
     * Allows merging an external AI consensus update into the active prediction only if not yet audited.
     */
    @Synchronized
    fun applyAiOverride(room: ColourRoom, updated: ColourPrediction) {
        val state = roomStates[room] ?: return
        if (state.prediction.targetPeriod == updated.targetPeriod) {
            state.prediction = updated
            val latest = state.history.firstOrNull()?.periodId ?: ""
            state.pendingPredictions[updated.targetPeriod] = LockedPrediction(updated, latest)
            if (room == activeRoom) {
                val issue = ColourIssueInfo(state.currentPeriod, state.remainingSeconds, state.isLocked, room, state.issueSource)
                listener?.onRoomUpdated(room, issue, state.history.toList(), state.trends, updated)
            }
        }
    }

    private fun auditDrawResult(room: ColourRoom, draw: ColourDraw) {
        val state = roomStates[room] ?: return
        val pending = state.pendingPredictions.remove(draw.periodId)?.prediction ?: return
        if (state.auditHistory.any { it.periodId == draw.periodId }) return

        val isColourWin = pending.predictedColour != ColourChoice.HOLD &&
            draw.baseColour.equals(pending.predictedColour.name, ignoreCase = true)
        val isHalfVioletWin = (draw.number == 0 && pending.predictedColour == ColourChoice.RED) ||
            (draw.number == 5 && pending.predictedColour == ColourChoice.GREEN)
        val isSizeWin = pending.predictedSize != SizeChoice.HOLD &&
            draw.size.equals(pending.predictedSize.name, ignoreCase = true)
        val topDigits = pending.topDigits.map { it.digit }
        val isDigitWin = topDigits.contains(draw.number)

        val isPrimaryWin: Boolean
        val profitUnits: Double
        if (!pending.isActionable || pending.recommendedMarket == "HOLD") {
            isPrimaryWin = false
            profitUnits = 0.0
        } else if (pending.recommendedMarket == "COLOUR") {
            isPrimaryWin = isColourWin
            profitUnits = when {
                isHalfVioletWin -> 0.45
                isColourWin -> 0.90
                else -> -1.00
            }
        } else {
            isPrimaryWin = isSizeWin
            profitUnits = if (isSizeWin) 0.90 else -1.00
        }

        val audit = ColourPredictionAudit(
            periodId = draw.periodId,
            room = room,
            predictedColour = pending.predictedColour,
            actualBaseColour = draw.baseColour,
            isColourWin = isColourWin,
            isHalfVioletWin = isHalfVioletWin,
            predictedSize = pending.predictedSize,
            actualSize = draw.size,
            isSizeWin = isSizeWin,
            predictedDigits = topDigits,
            actualNumber = draw.number,
            isDigitWin = isDigitWin,
            recommendedMarket = pending.recommendedMarket,
            recommendedTarget = pending.recommendedTarget,
            isActionable = pending.isActionable,
            isPrimaryWin = isPrimaryWin,
            confidencePct = pending.primaryConfidencePct,
            simulatedProfitUnits = profitUnits,
            expectedValue = pending.expectedValue
        )

        state.auditHistory.add(0, audit)
        while (state.auditHistory.size > 200) {
            state.auditHistory.removeAt(state.auditHistory.size - 1)
        }

        if (state.cooldownRemaining > 0) {
            state.cooldownRemaining -= 1
        }
        if (audit.isActionable && !audit.isPrimaryWin) {
            val recentActive = state.auditHistory.filter { it.isActionable }.take(2)
            if (recentActive.size == 2 && !recentActive[0].isPrimaryWin && !recentActive[1].isPrimaryWin) {
                state.cooldownRemaining = 2
            }
        }

        listener?.onAuditUpdated(room, getAuditStats(room), audit)
    }

    private fun applyCooldownIfNeeded(state: RoomState, raw: ColourPrediction): ColourPrediction {
        if (state.cooldownRemaining <= 0 || !raw.isActionable) return raw
        return raw.copy(
            recommendedMarket = "HOLD",
            recommendedTarget = "HOLD",
            isActionable = false,
            signalTier = "HOLD",
            reasoning = "Regime-shift cooldown (${state.cooldownRemaining} rounds left) after 2 consecutive misses • ${raw.reasoning}"
        )
    }

    @Synchronized
    fun getAuditStats(room: ColourRoom = activeRoom): ColourAuditStats {
        val state = roomStates[room] ?: return ColourAuditStats()
        val total = state.auditHistory.size
        if (total == 0) return ColourAuditStats()

        val colourCallCount = state.auditHistory.count { it.predictedColour != ColourChoice.HOLD }
        val colourWins = state.auditHistory.count { it.isColourWin }
        val sizeCallCount = state.auditHistory.count { it.predictedSize != SizeChoice.HOLD }
        val sizeWins = state.auditHistory.count { it.isSizeWin }
        val digitWins = state.auditHistory.count { it.isDigitWin }

        val activeAudits = state.auditHistory.filter { it.isActionable && it.recommendedMarket != "HOLD" }
        val activeCount = activeAudits.size
        val holdCount = total - activeCount
        val primaryWins = activeAudits.count { it.isPrimaryWin }
        val netProfit = state.auditHistory.sumOf { it.simulatedProfitUnits }
        val roiPct = if (activeCount > 0) (netProfit / activeCount.toDouble()) * 100.0 else 0.0

        return ColourAuditStats(
            totalAudited = total,
            colourWins = colourWins,
            colourWinPct = if (colourCallCount > 0) (colourWins.toDouble() / colourCallCount) * 100.0 else 0.0,
            sizeWins = sizeWins,
            sizeWinPct = if (sizeCallCount > 0) (sizeWins.toDouble() / sizeCallCount) * 100.0 else 0.0,
            digitWins = digitWins,
            digitWinPct = (digitWins.toDouble() / total) * 100.0,
            activeSignalsCount = activeCount,
            holdCount = holdCount,
            primaryWins = primaryWins,
            primaryWinPct = if (activeCount > 0) (primaryWins.toDouble() / activeCount) * 100.0 else 0.0,
            netUnitsProfit = netProfit,
            roiPct = roiPct
        )
    }

    @Synchronized
    fun getAuditLog(room: ColourRoom = activeRoom): List<ColourPredictionAudit> =
        roomStates[room]?.auditHistory?.toList() ?: emptyList()

    @Synchronized
    fun getRecentResults(room: ColourRoom = activeRoom): List<ColourDraw> =
        roomStates[room]?.history?.toList() ?: emptyList()

    @Synchronized
    fun clearAll() {
        for (state in roomStates.values) {
            state.currentPeriod = "--"
            state.remainingSeconds = 0
            state.isLocked = false
            state.issueSource = "SYNCING"
            state.history.clear()
            state.pendingPredictions.clear()
            state.auditHistory.clear()
            state.cooldownRemaining = 0
            state.trends = ColourTrendMetrics()
            state.prediction = ColourPrediction()
        }
    }

    @Synchronized
    fun exportAuditCsv(room: ColourRoom = activeRoom): String {
        val state = roomStates[room] ?: return ""
        val stats = getAuditStats(room)
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()

        sb.appendLine("# COLOUR PREDICTION ENGINE AUDIT REPORT")
        sb.appendLine("# Exported,${sdf.format(Date())}")
        sb.appendLine("# Room,${room.displayName} (${room.roomCode})")
        sb.appendLine("# Audited Rounds,${stats.totalAudited}")
        sb.appendLine("# Colour Accuracy,${"%.1f".format(stats.colourWinPct)}% (${stats.colourWins})")
        sb.appendLine("# Size Accuracy,${"%.1f".format(stats.sizeWinPct)}% (${stats.sizeWins})")
        sb.appendLine("# Primary Signal Accuracy,${"%.1f".format(stats.primaryWinPct)}% (${stats.primaryWins}/${stats.activeSignalsCount})")
        sb.appendLine("# Net Units,${"%+.2f".format(stats.netUnitsProfit)} (ROI ${"%.1f".format(stats.roiPct)}%)")
        sb.appendLine()
        sb.appendLine("section,period_id,room,market,target,actual_number,actual_colour,actual_size,colour_hit,size_hit,digit_hit,primary_hit,confidence_pct,ev,profit_units")

        for (a in state.auditHistory) {
            sb.appendLine(
                listOf(
                    "AUDIT",
                    a.periodId,
                    a.room.roomCode,
                    a.recommendedMarket,
                    a.recommendedTarget,
                    a.actualNumber,
                    a.actualBaseColour,
                    a.actualSize,
                    a.isColourWin,
                    a.isSizeWin,
                    a.isDigitWin,
                    if (a.isActionable) a.isPrimaryWin.toString() else "HOLD",
                    a.confidencePct,
                    "%.3f".format(a.expectedValue),
                    "%+.2f".format(a.simulatedProfitUnits)
                ).joinToString(",")
            )
        }

        sb.appendLine()
        sb.appendLine("section,period_id,number,base_colour,colour_label,size,is_violet,timestamp")
        for (d in state.history) {
            sb.appendLine("DRAW,${d.periodId},${d.number},${d.baseColour},${d.colour},${d.size},${d.isViolet},${d.timestamp}")
        }
        return sb.toString()
    }
}
