package com.example.aviatorsignallab.engine.colour

/**
 * Supported WinGo / Colour Prediction rooms on damansuperstar1.com / ar-lottery06 CDN.
 */
enum class ColourRoom(
    val roomCode: String,
    val displayName: String,
    val shortLabel: String,
    val cycleSeconds: Int,
    val idPattern: String
) {
    ROOM_30S("WinGo_30S", "WinGo 30sec", "30s", 30, "10005"),
    ROOM_1M("WinGo_1M", "WinGo 1 Min", "1m", 60, "10001"),
    ROOM_3M("WinGo_3M", "WinGo 3 Min", "3m", 180, "10002"),
    ROOM_5M("WinGo_5M", "WinGo 5 Min", "5m", 300, "10003");

    companion object {
        fun fromString(str: String): ColourRoom {
            val lower = str.lowercase()
            return when {
                lower.contains("30s") || lower.contains("30sec") || lower.contains("10005") -> ROOM_30S
                lower.contains("3m") || lower.contains("3min") || lower.contains("10002") -> ROOM_3M
                lower.contains("5m") || lower.contains("5min") || lower.contains("10003") -> ROOM_5M
                lower.contains("1m") || lower.contains("1min") || lower.contains("10001") -> ROOM_1M
                else -> ROOM_30S
            }
        }

        fun fromPeriodId(periodId: String): ColourRoom? {
            if (periodId.length >= 13) {
                return when (periodId.substring(8, 13)) {
                    "10005" -> ROOM_30S
                    "10001" -> ROOM_1M
                    "10002" -> ROOM_3M
                    "10003" -> ROOM_5M
                    else -> null
                }
            }
            return null
        }
    }
}

enum class ColourChoice {
    GREEN,
    RED,
    HOLD
}

enum class SizeChoice {
    BIG,
    SMALL,
    HOLD
}

data class ColourDraw(
    val periodId: String,
    val number: Int,
    val size: String,       // "BIG" (5-9) or "SMALL" (0-4)
    val colour: String,     // "GREEN", "RED", "GREEN_VIOLET", "RED_VIOLET"
    val baseColour: String = if (number % 2 == 1) "GREEN" else "RED",
    val isViolet: Boolean = (number == 0 || number == 5),
    val timestamp: Long = System.currentTimeMillis()
)

data class ColourIssueInfo(
    val currentPeriod: String,
    val remainingSeconds: Int,
    val isLocked: Boolean,
    val room: ColourRoom,
    val source: String = "SYNCING" // "DOM", "CDN", "CLOCK"
)

data class DigitForecast(
    val digit: Int,
    val baseColour: String,
    val isViolet: Boolean,
    val size: String,
    val probabilityPct: Double,
    val roundsSinceSeen: Int,
    val frequencyCount: Int,
    val tag: String // "TOP", "DUE", "HOT", "NEUTRAL"
)

data class SubModelSignal(
    val name: String,
    val greenProbability: Double,
    val walkForwardHitPct: Double,
    val weight: Double
)

data class ColourTrendMetrics(
    val totalDraws: Int = 0,
    val greenCount: Int = 0,
    val redCount: Int = 0,
    val violetCount: Int = 0,
    val bigCount: Int = 0,
    val smallCount: Int = 0,
    val greenRatioPct: Double = 50.0,
    val redRatioPct: Double = 50.0,
    val violetRatioPct: Double = 20.0,
    val currentColourStreakType: String = "NONE",
    val currentColourStreakLen: Int = 0,
    val maxColourStreakLen: Int = 0,
    val currentSizeStreakType: String = "NONE",
    val currentSizeStreakLen: Int = 0
)

data class ColourPrediction(
    val targetPeriod: String = "--",
    val lastResultSummary: String = "Awaiting room feed",

    // Primary Colour Prediction
    val predictedColour: ColourChoice = ColourChoice.HOLD,
    val greenProbabilityPct: Double = 50.0,
    val redProbabilityPct: Double = 50.0,
    val violetProbabilityPct: Double = 20.0,
    val violetAlertActive: Boolean = false,
    val colourConfidencePct: Int = 50,
    val colourExpectedValue: Double = -0.05,

    // Secondary Size Prediction
    val predictedSize: SizeChoice = SizeChoice.HOLD,
    val bigProbabilityPct: Double = 50.0,
    val smallProbabilityPct: Double = 50.0,
    val sizeConfidencePct: Int = 50,
    val sizeExpectedValue: Double = -0.05,

    // Unified Actionable Recommendation
    val recommendedMarket: String = "HOLD", // "COLOUR", "SIZE", "HOLD"
    val recommendedTarget: String = "HOLD", // "GREEN", "RED", "BIG", "SMALL", "HOLD"
    val primaryConfidencePct: Int = 50,
    val expectedValue: Double = 0.0,
    val isActionable: Boolean = false,
    val signalTier: String = "HOLD", // "STRONG", "CLEAR", "HOLD"

    // Quantitative Diagnostics & Verification
    val shannonEntropyColour: Double = 1.0,
    val shannonEntropySize: Double = 1.0,
    val walkForwardColourHitPct: Double = 0.0,
    val walkForwardSizeHitPct: Double = 0.0,
    val walkForwardSampleCount: Int = 0,
    val topDigits: List<DigitForecast> = emptyList(),
    val allDigits: List<DigitForecast> = emptyList(),
    val subModelSignals: List<SubModelSignal> = emptyList(),
    val modelConsensus: String = "Calibrating",
    val reasoning: String = "Awaiting initial draws for calibration"
)

data class ColourPredictionAudit(
    val periodId: String,
    val room: ColourRoom,
    val predictedColour: ColourChoice,
    val actualBaseColour: String,
    val isColourWin: Boolean,
    val isHalfVioletWin: Boolean,
    val predictedSize: SizeChoice,
    val actualSize: String,
    val isSizeWin: Boolean,
    val predictedDigits: List<Int>,
    val actualNumber: Int,
    val isDigitWin: Boolean,
    val recommendedMarket: String,
    val recommendedTarget: String,
    val isActionable: Boolean,
    val isPrimaryWin: Boolean,
    val confidencePct: Int,
    val simulatedProfitUnits: Double,
    val expectedValue: Double,
    val timestamp: Long = System.currentTimeMillis()
)

data class ColourAuditStats(
    val totalAudited: Int = 0,
    val colourWins: Int = 0,
    val colourWinPct: Double = 0.0,
    val sizeWins: Int = 0,
    val sizeWinPct: Double = 0.0,
    val digitWins: Int = 0,
    val digitWinPct: Double = 0.0,
    val activeSignalsCount: Int = 0,
    val holdCount: Int = 0,
    val primaryWins: Int = 0,
    val primaryWinPct: Double = 0.0,
    val netUnitsProfit: Double = 0.0,
    val roiPct: Double = 0.0
)
