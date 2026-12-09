package com.example.aviatorsignallab.engine.colour

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Quantitative Colour Prediction Engine built from scratch for WinGo (0-9 / Red-Green-Violet).
 *
 * Architecture:
 * 1. Six independent probabilistic Colour models (Beta-Drift, Variable-Order Markov 1/2/3,
 *    Empirical Run-Length Hazard, Block-Rhythm Archetypes, Digit-to-Colour Residue Coupling,
 *    and Exact Joint Size-Colour Partition Prior).
 * 2. Walk-Forward Online Meta-Calibrator: evaluates each sub-model strictly out-of-sample across
 *    recent historical draws in the room using Brier skill weighting — never hardcoded weights.
 * 3. Independent Violet (0 / 5) Renewal Hazard Estimator for exact split-payout Expected Value
 *    (full 1.9x on pure Red/Green vs 1.45x half-win on 0/5).
 * 4. Independent Size (Big/Small) ensemble and 10-Digit Dirichlet-Poisson Posterior.
 * 5. Strict Honest Edge / Hold Gate: abstains (HOLD) whenever EV <= 0 or signal lies inside noise.
 */
object ColourPredictionModel {

    private const val PRIOR_STRENGTH_MARKOV_1 = 1.8
    private const val PRIOR_STRENGTH_MARKOV_2 = 1.4
    private const val PRIOR_STRENGTH_MARKOV_3 = 1.2
    private const val MAX_CALIBRATED_PROB = 0.70
    private const val MIN_CALIBRATED_PROB = 0.30

    fun analyzeTrends(historyNewestFirst: List<ColourDraw>): ColourTrendMetrics {
        if (historyNewestFirst.isEmpty()) return ColourTrendMetrics()

        val chrono = historyNewestFirst.reversed()
        var greenCount = 0
        var redCount = 0
        var violetCount = 0
        var bigCount = 0
        var smallCount = 0

        var maxColourStreak = 0
        var curCStreakType = ""
        var curCStreakLen = 0

        for (draw in chrono) {
            if (draw.baseColour == "GREEN") greenCount++ else redCount++
            if (draw.isViolet) violetCount++
            if (draw.size == "BIG") bigCount++ else smallCount++

            if (curCStreakType == draw.baseColour) {
                curCStreakLen++
            } else {
                curCStreakType = draw.baseColour
                curCStreakLen = 1
            }
            if (curCStreakLen > maxColourStreak) maxColourStreak = curCStreakLen
        }

        val latest = historyNewestFirst.first()
        var activeColourLen = 0
        for (draw in historyNewestFirst) {
            if (draw.baseColour == latest.baseColour) activeColourLen++ else break
        }
        var activeSizeLen = 0
        for (draw in historyNewestFirst) {
            if (draw.size == latest.size) activeSizeLen++ else break
        }

        val total = chrono.size.toDouble()
        return ColourTrendMetrics(
            totalDraws = chrono.size,
            greenCount = greenCount,
            redCount = redCount,
            violetCount = violetCount,
            bigCount = bigCount,
            smallCount = smallCount,
            greenRatioPct = ((greenCount / total) * 100.0).round1(),
            redRatioPct = ((redCount / total) * 100.0).round1(),
            violetRatioPct = ((violetCount / total) * 100.0).round1(),
            currentColourStreakType = latest.baseColour,
            currentColourStreakLen = activeColourLen,
            maxColourStreakLen = maxColourStreak,
            currentSizeStreakType = latest.size,
            currentSizeStreakLen = activeSizeLen
        )
    }

    fun predict(
        historyNewestFirst: List<ColourDraw>,
        activeTargetPeriod: String = "--"
    ): ColourPrediction {
        val targetPeriod = resolveTargetPeriod(historyNewestFirst, activeTargetPeriod)
        val lastResultSummary = if (historyNewestFirst.isNotEmpty()) {
            val last = historyNewestFirst.first()
            val shortPeriod = if (last.periodId.length > 5) "#${last.periodId.takeLast(5)}" else last.periodId
            val vTag = if (last.isViolet) "+VIOLET" else ""
            "$shortPeriod • ${last.number} ${last.baseColour}$vTag • ${last.size}"
        } else {
            "Awaiting room feed"
        }

        if (historyNewestFirst.size < 4) {
            val baseDigits = (0..9).map { d ->
                DigitForecast(
                    digit = d,
                    baseColour = if (d % 2 == 1) "GREEN" else "RED",
                    isViolet = (d == 0 || d == 5),
                    size = if (d >= 5) "BIG" else "SMALL",
                    probabilityPct = 10.0,
                    roundsSinceSeen = 0,
                    frequencyCount = 0,
                    tag = "NEUTRAL"
                )
            }
            return ColourPrediction(
                targetPeriod = targetPeriod,
                lastResultSummary = lastResultSummary,
                allDigits = baseDigits,
                topDigits = emptyList(),
                modelConsensus = "Awaiting >= 4 draws (${historyNewestFirst.size}/4)",
                reasoning = "Collecting initial draw history before issuing statistical signals."
            )
        }

        val chrono = historyNewestFirst.reversed()

        // 1. Walk-forward online calibration across recent steps
        val calibration = runWalkForwardCalibration(chrono)

        // 2. Evaluate independent Size probability P(BIG)
        val pBig = predictSizeProbability(chrono).coerceIn(MIN_CALIBRATED_PROB, MAX_CALIBRATED_PROB)
        val pSmall = 1.0 - pBig

        // 3. Evaluate all 6 Colour sub-models on full history
        val rawSubModels = evaluateColourSubModels(chrono, pBig)
        val subModelSignals = mutableListOf<SubModelSignal>()

        var weightedLogitSum = 0.0
        var totalWeight = 0.0
        var agreeGreen = 0
        var agreeRed = 0

        for (i in rawSubModels.indices) {
            val (name, pG) = rawSubModels[i]
            val adaptiveWeight = calibration.modelWeights.getOrElse(i) { 1.0 }
            val hitPct = calibration.modelHitPct.getOrElse(i) { 50.0 }
            subModelSignals.add(
                SubModelSignal(
                    name = name,
                    greenProbability = (pG * 100.0).round1(),
                    walkForwardHitPct = hitPct.round1(),
                    weight = (adaptiveWeight * 100.0).round1() / 100.0
                )
            )
            // Combine in probability space centered at 0.5 with adaptive Brier-skill weights
            weightedLogitSum += (pG - 0.5) * adaptiveWeight
            totalWeight += adaptiveWeight

            if (pG >= 0.515) agreeGreen++ else if (pG <= 0.485) agreeRed++
        }

        val rawCombinedGreen = if (totalWeight > 0.0) {
            0.5 + (weightedLogitSum / totalWeight)
        } else {
            0.5
        }
        val pGreen = rawCombinedGreen.coerceIn(MIN_CALIBRATED_PROB, MAX_CALIBRATED_PROB)
        val pRed = 1.0 - pGreen

        // 4. Independent Violet (0 / 5) Renewal Hazard & Split-Payout Adjustment
        val (pZero, pFive) = estimateZeroAndFiveProbabilities(chrono)
        val pViolet = (pZero + pFive).coerceIn(0.10, 0.38)
        val violetAlert = pViolet >= 0.245

        // Exact Expected Value per 1 unit wagered (WinGo 1.9x payout, 1.45x half-win on 0/5)
        val pureGreenWinProb = (pGreen - pFive).coerceAtLeast(0.0)
        val halfGreenWinProb = min(pGreen, pFive)
        val evGreen = pureGreenWinProb * 0.90 + halfGreenWinProb * 0.45 - pRed * 1.00

        val pureRedWinProb = (pRed - pZero).coerceAtLeast(0.0)
        val halfRedWinProb = min(pRed, pZero)
        val evRed = pureRedWinProb * 0.90 + halfRedWinProb * 0.45 - pGreen * 1.00

        val evBig = pBig * 0.90 - pSmall * 1.00
        val evSmall = pSmall * 0.90 - pBig * 1.00

        // 5. Shannon Entropies (normalized 0..1)
        val entropyColour = calculateBinaryEntropy(chrono.takeLast(18).map { it.baseColour == "GREEN" })
        val entropySize = calculateBinaryEntropy(chrono.takeLast(18).map { it.size == "BIG" })

        // 6. Best Colour Choice & Best Size Choice
        val bestColourChoice = if (evGreen >= evRed) ColourChoice.GREEN else ColourChoice.RED
        val bestColourProb = if (bestColourChoice == ColourChoice.GREEN) pGreen else pRed
        val bestColourEV = max(evGreen, evRed)

        val bestSizeChoice = if (evBig >= evSmall) SizeChoice.BIG else SizeChoice.SMALL
        val bestSizeProb = if (bestSizeChoice == SizeChoice.BIG) pBig else pSmall
        val bestSizeEV = max(evBig, evSmall)

        // 7. Strict Precision Gating (requires consensus >= 4/6, positive walk-forward skill, and EV margin)
        val dominantColourAgree = if (bestColourChoice == ColourChoice.GREEN) agreeGreen else agreeRed
        val wfColourQualified = calibration.sampleCount < 6 || calibration.ensembleColourHitPct >= 52.0
        val wfSizeQualified = calibration.sampleCount < 6 || calibration.ensembleSizeHitPct >= 52.0

        val colourPassesGate = dominantColourAgree >= 4 &&
            wfColourQualified &&
            bestColourEV >= 0.02 &&
            bestColourProb >= 0.55 &&
            entropyColour <= 0.990

        val sizePassesGate = wfSizeQualified &&
            bestSizeEV >= 0.02 &&
            bestSizeProb >= 0.555 &&
            entropySize <= 0.990

        val recommendedMarket: String
        val recommendedTarget: String
        val primaryConfidencePct: Int
        val selectedEV: Double
        val isActionable: Boolean
        val signalTier: String

        when {
            colourPassesGate && (!sizePassesGate || bestColourEV >= bestSizeEV - 0.005) -> {
                recommendedMarket = "COLOUR"
                recommendedTarget = bestColourChoice.name
                primaryConfidencePct = (bestColourProb * 100.0).roundToInt().coerceIn(54, 68)
                selectedEV = bestColourEV
                isActionable = true
                signalTier = if (bestColourProb >= 0.59 && bestColourEV >= 0.05) "STRONG" else "CLEAR"
            }
            sizePassesGate -> {
                recommendedMarket = "SIZE"
                recommendedTarget = bestSizeChoice.name
                primaryConfidencePct = (bestSizeProb * 100.0).roundToInt().coerceIn(54, 68)
                selectedEV = bestSizeEV
                isActionable = true
                signalTier = if (bestSizeProb >= 0.59 && bestSizeEV >= 0.05) "STRONG" else "CLEAR"
            }
            else -> {
                recommendedMarket = "HOLD"
                recommendedTarget = "HOLD"
                primaryConfidencePct = (max(bestColourProb, bestSizeProb) * 100.0).roundToInt().coerceIn(50, 54)
                selectedEV = max(bestColourEV, bestSizeEV)
                isActionable = false
                signalTier = "HOLD"
            }
        }

        // 8. 10-Digit Posterior Distribution (Dirichlet + Renewal Hazard + Colour/Size Coupling)
        val allDigits = computeDigitPosterior(
            chrono = chrono,
            pGreen = pGreen,
            pBig = pBig,
            pZero = pZero,
            pFive = pFive
        )
        val topDigits = allDigits.take(3)

        // 9. Consensus & Reasoning Summary
        val activeDirectional = agreeGreen + agreeRed
        val dominantSide = if (pGreen >= pRed) agreeGreen else agreeRed
        val consensusText = if (activeDirectional == 0) {
            "Equilibrium across ${subModelSignals.size} models"
        } else {
            "$dominantSide/${subModelSignals.size} Models Aligned • WF ${(calibration.ensembleColourHitPct).round1()}%"
        }

        val reasoning = buildReasoning(
            chrono = chrono,
            recommendedMarket = recommendedMarket,
            bestColourChoice = bestColourChoice,
            bestColourProb = bestColourProb,
            bestSizeChoice = bestSizeChoice,
            bestSizeProb = bestSizeProb,
            pViolet = pViolet,
            violetAlert = violetAlert,
            subModelSignals = subModelSignals,
            entropyColour = entropyColour
        )

        return ColourPrediction(
            targetPeriod = targetPeriod,
            lastResultSummary = lastResultSummary,
            predictedColour = if (colourPassesGate || bestColourProb >= 0.508) bestColourChoice else ColourChoice.HOLD,
            greenProbabilityPct = (pGreen * 100.0).round1(),
            redProbabilityPct = (pRed * 100.0).round1(),
            violetProbabilityPct = (pViolet * 100.0).round1(),
            violetAlertActive = violetAlert,
            colourConfidencePct = (bestColourProb * 100.0).roundToInt(),
            colourExpectedValue = bestColourEV.round3(),
            predictedSize = if (sizePassesGate || bestSizeProb >= 0.508) bestSizeChoice else SizeChoice.HOLD,
            bigProbabilityPct = (pBig * 100.0).round1(),
            smallProbabilityPct = (pSmall * 100.0).round1(),
            sizeConfidencePct = (bestSizeProb * 100.0).roundToInt(),
            sizeExpectedValue = bestSizeEV.round3(),
            recommendedMarket = recommendedMarket,
            recommendedTarget = recommendedTarget,
            primaryConfidencePct = primaryConfidencePct,
            expectedValue = selectedEV.round3(),
            isActionable = isActionable,
            signalTier = signalTier,
            shannonEntropyColour = entropyColour.round3(),
            shannonEntropySize = entropySize.round3(),
            walkForwardColourHitPct = calibration.ensembleColourHitPct.round1(),
            walkForwardSizeHitPct = calibration.ensembleSizeHitPct.round1(),
            walkForwardSampleCount = calibration.sampleCount,
            topDigits = topDigits,
            allDigits = allDigits,
            subModelSignals = subModelSignals,
            modelConsensus = consensusText,
            reasoning = reasoning
        )
    }

    private fun resolveTargetPeriod(historyNewestFirst: List<ColourDraw>, activeTargetPeriod: String): String {
        val latestDrawPeriod = historyNewestFirst.firstOrNull()?.periodId?.toLongOrNull()
        val providedPeriod = activeTargetPeriod.toLongOrNull()
        if (providedPeriod != null && (latestDrawPeriod == null || providedPeriod > latestDrawPeriod)) {
            return activeTargetPeriod
        }
        if (latestDrawPeriod != null) {
            return (latestDrawPeriod + 1L).toString()
        }
        return if (activeTargetPeriod.isNotBlank() && activeTargetPeriod != "--") activeTargetPeriod else "--"
    }

    // -------------------------------------------------------------------------
    // 6-Model Colour Ensemble
    // -------------------------------------------------------------------------

    private fun evaluateColourSubModels(chrono: List<ColourDraw>, pBig: Double): List<Pair<String, Double>> {
        return listOf(
            "BetaDrift" to modelBetaDriftColour(chrono),
            "Markov123" to modelMarkovColour(chrono),
            "RunHazard" to modelRunHazardColour(chrono),
            "BlockRhythm" to modelBlockRhythmColour(chrono),
            "DigitCoupled" to modelDigitToColour(chrono),
            "SizePartition" to (0.40 + 0.20 * pBig)
        )
    }

    /**
     * Model 1: Multi-horizon Beta-Binomial drift & extreme saturation reversion.
     */
    private fun modelBetaDriftColour(chrono: List<ColourDraw>): Double {
        val w12 = chrono.takeLast(12)
        val w24 = chrono.takeLast(24)
        val w60 = chrono.takeLast(60)

        val p12 = (w12.count { it.baseColour == "GREEN" } + 4.0) / (w12.size + 8.0)
        val p24 = (w24.count { it.baseColour == "GREEN" } + 6.0) / (w24.size + 12.0)
        val p60 = (w60.count { it.baseColour == "GREEN" } + 10.0) / (w60.size + 20.0)

        val g24 = w24.count { it.baseColour == "GREEN" }.toDouble()
        val n24 = w24.size.toDouble()
        val z24 = if (n24 >= 8.0) (g24 - 0.5 * n24) / sqrt(0.25 * n24) else 0.0

        return when {
            n24 >= 16.0 && abs(z24) >= 1.90 -> {
                // Statistically extreme saturation in 24 draws -> mean-reversion pull
                val reversion = if (z24 > 0) -0.10 else 0.10
                (0.50 + reversion).coerceIn(0.35, 0.65)
            }
            abs(z24) >= 0.75 && ((p12 - 0.5) * (p24 - 0.5) > 0.0) -> {
                // Short and medium horizons aligned -> regime persistence
                (0.50 + (p12 - 0.5) * 0.45 + (p24 - 0.5) * 0.30 + (p60 - 0.5) * 0.15).coerceIn(0.35, 0.65)
            }
            else -> (0.50 + (p12 - 0.5) * 0.25).coerceIn(0.42, 0.58)
        }
    }

    /**
     * Model 2: Smoothed Variable-Order Markov Chain (Orders 1, 2, 3) on Colour.
     */
    private fun modelMarkovColour(chrono: List<ColourDraw>): Double {
        val n = chrono.size
        if (n < 3) return 0.50
        val seq = chrono.map { it.baseColour == "GREEN" }

        // Exponential recency decay so current regime carries ~2x weight of older draws
        fun decay(idx: Int): Double = exp(-0.025 * (n - 2 - idx))

        // Order 1
        var g1 = 0.0
        var tot1 = 0.0
        val last1 = seq[n - 1]
        for (i in 0 until n - 1) {
            if (seq[i] == last1) {
                val d = decay(i)
                tot1 += d
                if (seq[i + 1]) g1 += d
            }
        }
        val p1 = (g1 + PRIOR_STRENGTH_MARKOV_1) / (tot1 + 2.0 * PRIOR_STRENGTH_MARKOV_1)
        val w1 = tot1 / (tot1 + 6.0)

        // Order 2
        var p2 = 0.50
        var w2 = 0.0
        if (n >= 4) {
            var g2 = 0.0
            var tot2 = 0.0
            val a = seq[n - 2]
            val b = seq[n - 1]
            for (i in 0 until n - 2) {
                if (seq[i] == a && seq[i + 1] == b) {
                    val d = decay(i)
                    tot2 += d
                    if (seq[i + 2]) g2 += d
                }
            }
            p2 = (g2 + PRIOR_STRENGTH_MARKOV_2) / (tot2 + 2.0 * PRIOR_STRENGTH_MARKOV_2)
            w2 = (tot2 / (tot2 + 4.0)) * 1.45
        }

        // Order 3
        var p3 = 0.50
        var w3 = 0.0
        if (n >= 6) {
            var g3 = 0.0
            var tot3 = 0.0
            val a = seq[n - 3]
            val b = seq[n - 2]
            val c = seq[n - 1]
            for (i in 0 until n - 3) {
                if (seq[i] == a && seq[i + 1] == b && seq[i + 2] == c) {
                    val d = decay(i)
                    tot3 += d
                    if (seq[i + 3]) g3 += d
                }
            }
            p3 = (g3 + PRIOR_STRENGTH_MARKOV_3) / (tot3 + 2.0 * PRIOR_STRENGTH_MARKOV_3)
            w3 = (tot3 / (tot3 + 3.0)) * 1.85
        }

        val denom = w1 + w2 + w3
        if (denom <= 0.0) return 0.50
        val blended = 0.50 + ((p1 - 0.5) * w1 + (p2 - 0.5) * w2 + (p3 - 0.5) * w3) / denom
        return blended.coerceIn(0.30, 0.70)
    }

    /**
     * Model 3: Empirical Run-Length Survival Hazard & Alternation (Chop) Detector.
     * Isolates exact current run length with recency weighting.
     */
    private fun modelRunHazardColour(chrono: List<ColourDraw>): Double {
        val n = chrono.size
        if (n < 5) return 0.50
        val seq = chrono.map { it.baseColour == "GREEN" }
        val latestIsGreen = seq.last()

        var streakLen = 1
        for (i in n - 1 downTo 1) {
            if (seq[i] == seq[i - 1]) streakLen++ else break
        }

        var chopLen = 1
        for (i in n - 1 downTo 1) {
            if (seq[i] != seq[i - 1]) chopLen++ else break
        }

        var exactCont = 0.0
        var exactTot = 0.0
        var geCont = 0.0
        var geTot = 0.0

        var runningStreak = 1
        for (i in 0 until n - 1) {
            if (i > 0 && seq[i] == seq[i - 1]) runningStreak++ else runningStreak = 1
            val w = exp(-0.025 * (n - 2 - i))
            val continued = (seq[i + 1] == seq[i])
            if (runningStreak == streakLen) {
                exactTot += w
                if (continued) exactCont += w
            }
            if (runningStreak >= streakLen) {
                geTot += w
                if (continued) geCont += w
            }
        }

        val pContinueStreak = if (exactTot >= 3.0) {
            (exactCont + 1.2) / (exactTot + 2.4)
        } else {
            (exactCont * 2.5 + geCont + 1.5) / (exactTot * 2.5 + geTot + 3.0)
        }

        var pGreenFromStreak = if (latestIsGreen) pContinueStreak else (1.0 - pContinueStreak)

        if (chopLen >= 3) {
            var chopCont = 0.0
            var chopTot = 0.0
            var runningChop = 1
            for (i in 0 until n - 1) {
                if (i > 0 && seq[i] != seq[i - 1]) runningChop++ else runningChop = 1
                if (runningChop >= 3) {
                    val w = exp(-0.025 * (n - 2 - i))
                    chopTot += w
                    if (seq[i + 1] != seq[i]) chopCont += w
                }
            }
            val pChopKeep = (chopCont + 1.5) / (chopTot + 3.0)
            // If chop continues, next is opposite of latestIsGreen
            val pGreenFromChop = if (latestIsGreen) (1.0 - pChopKeep) else pChopKeep
            pGreenFromStreak = 0.45 * pGreenFromStreak + 0.55 * pGreenFromChop
        }

        return pGreenFromStreak.coerceIn(0.32, 0.68)
    }

    /**
     * Model 4: Block-Length Rhythm Archetype (e.g. 2-2 pairs, 2-1-2, 3-2 ladders).
     */
    private fun modelBlockRhythmColour(chrono: List<ColourDraw>): Double {
        val n = chrono.size
        if (n < 6) return 0.50

        // Compress into blocks of consecutive same-colour draws: Pair(isGreen, length)
        val blocks = mutableListOf<Pair<Boolean, Int>>()
        var curColor = chrono[0].baseColour == "GREEN"
        var curLen = 1
        for (i in 1 until n) {
            val c = chrono[i].baseColour == "GREEN"
            if (c == curColor) {
                curLen++
            } else {
                blocks.add(curColor to curLen)
                curColor = c
                curLen = 1
            }
        }
        blocks.add(curColor to curLen)

        if (blocks.size < 3) return 0.50

        val activeColor = blocks.last().first
        val activeLen = blocks.last().second
        val prevLen = blocks[blocks.size - 2].second

        // Scan historical block transitions where (block[k-1].len == prevLen && block[k].len >= activeLen)
        var extendCount = 0
        var totalObs = 0
        for (k in 1 until blocks.size - 1) {
            if (blocks[k - 1].second == prevLen && blocks[k].second >= activeLen) {
                totalObs++
                if (blocks[k].second > activeLen) extendCount++
            }
        }

        val pExtend = (extendCount + 2.5) / (totalObs + 5.0)
        val pGreen = if (activeColor) pExtend else (1.0 - pExtend)
        return pGreen.coerceIn(0.35, 0.65)
    }

    /**
     * Model 5: Digit-to-Colour Conditional Transition & Step-Parity Coupling.
     */
    private fun modelDigitToColour(chrono: List<ColourDraw>): Double {
        val n = chrono.size
        if (n < 5) return 0.50

        val lastDigit = chrono.last().number
        var gCount = 0
        var total = 0
        for (i in 0 until n - 1) {
            if (chrono[i].number == lastDigit) {
                total++
                if (chrono[i + 1].baseColour == "GREEN") gCount++
            }
        }
        val pDigitNextGreen = (gCount + 3.0) / (total + 6.0)

        // Also examine post-Violet (0 or 5) dispersion when last draw was Violet
        var pVioletResponse = 0.50
        var vWeight = 0.0
        if (chrono.last().isViolet) {
            var vg = 0
            var vTot = 0
            for (i in 0 until n - 1) {
                if (chrono[i].isViolet) {
                    vTot++
                    if (chrono[i + 1].baseColour == "GREEN") vg++
                }
            }
            pVioletResponse = (vg + 2.5) / (vTot + 5.0)
            vWeight = (vTot / (vTot + 4.0)) * 0.6
        }

        val dWeight = total / (total + 5.0)
        val combined = 0.50 + ((pDigitNextGreen - 0.50) * dWeight + (pVioletResponse - 0.50) * vWeight) /
            max(1.0, dWeight + vWeight)
        return combined.coerceIn(0.35, 0.65)
    }

    // -------------------------------------------------------------------------
    // Independent Size Ensemble (BIG / SMALL)
    // -------------------------------------------------------------------------

    private fun predictSizeProbability(chrono: List<ColourDraw>): Double {
        val n = chrono.size
        if (n < 4) return 0.50
        val seq = chrono.map { it.size == "BIG" }

        // 1. Beta-Drift
        val w12 = seq.takeLast(12)
        val w24 = seq.takeLast(24)
        val p12 = (w12.count { it } + 4.0) / (w12.size + 8.0)
        val p24 = (w24.count { it } + 6.0) / (w24.size + 12.0)
        val z24 = if (w24.size >= 8) (w24.count { it } - 0.5 * w24.size) / sqrt(0.25 * w24.size) else 0.0
        val betaBig = when {
            w24.size >= 16 && abs(z24) >= 1.90 -> if (z24 > 0) 0.40 else 0.60
            abs(z24) >= 0.75 && ((p12 - 0.5) * (p24 - 0.5) > 0.0) -> 0.50 + (p12 - 0.5) * 0.45 + (p24 - 0.5) * 0.30
            else -> 0.50 + (p12 - 0.5) * 0.25
        }

        // 2. Markov Order 1 & 2
        var b1 = 0
        var t1 = 0
        val last = seq.last()
        for (i in 0 until n - 1) {
            if (seq[i] == last) {
                t1++
                if (seq[i + 1]) b1++
            }
        }
        val m1 = (b1 + 3.5) / (t1 + 7.0)

        var m2 = 0.50
        var w2 = 0.0
        if (n >= 4) {
            var b2 = 0
            var t2 = 0
            for (i in 0 until n - 2) {
                if (seq[i] == seq[n - 2] && seq[i + 1] == seq[n - 1]) {
                    t2++
                    if (seq[i + 2]) b2++
                }
            }
            m2 = (b2 + 2.8) / (t2 + 5.6)
            w2 = (t2 / (t2 + 5.0)) * 1.4
        }
        val markovBig = 0.50 + ((m1 - 0.5) * (t1 / (t1 + 8.0)) + (m2 - 0.5) * w2) / max(0.5, (t1 / (t1 + 8.0)) + w2)

        // 3. Run-Length Hazard
        var streak = 1
        for (i in n - 1 downTo 1) if (seq[i] == seq[i - 1]) streak++ else break
        var cCont = 0
        var cTot = 0
        var rLen = 1
        for (i in 0 until n - 1) {
            if (i > 0 && seq[i] == seq[i - 1]) rLen++ else rLen = 1
            if (rLen >= streak) {
                cTot++
                if (seq[i + 1] == seq[i]) cCont++
            }
        }
        val pCont = (cCont + 3.0) / (cTot + 6.0)
        val hazardBig = if (last) pCont else (1.0 - pCont)

        return (0.35 * betaBig + 0.35 * markovBig + 0.30 * hazardBig).coerceIn(MIN_CALIBRATED_PROB, MAX_CALIBRATED_PROB)
    }

    // -------------------------------------------------------------------------
    // Walk-Forward Out-of-Sample Meta-Calibrator
    // -------------------------------------------------------------------------

    private data class CalibrationResult(
        val modelWeights: List<Double>,
        val modelHitPct: List<Double>,
        val ensembleColourHitPct: Double,
        val ensembleSizeHitPct: Double,
        val sampleCount: Int
    )

    private fun runWalkForwardCalibration(chrono: List<ColourDraw>): CalibrationResult {
        val n = chrono.size
        val numModels = 6
        val defaultWeights = List(numModels) { 1.0 }
        val defaultHits = List(numModels) { 50.0 }

        if (n < 14) {
            return CalibrationResult(defaultWeights, defaultHits, 50.0, 50.0, 0)
        }

        val startIdx = max(10, n - 35)
        val brierSums = DoubleArray(numModels)
        val hits = IntArray(numModels)
        val counts = IntArray(numModels)

        var ensColourHits = 0
        var ensSizeHits = 0
        var totalSteps = 0

        for (t in startIdx until n) {
            val prefix = chrono.subList(0, t)
            val actualDraw = chrono[t]
            val actualIsGreen = actualDraw.baseColour == "GREEN"
            val actualIsBig = actualDraw.size == "BIG"

            val pBigStep = predictSizeProbability(prefix)
            val subPreds = evaluateColourSubModels(prefix, pBigStep)

            // Current online weights from steps before t
            val curWeights = DoubleArray(numModels) { idx ->
                if (counts[idx] < 4) 1.0 else {
                    val meanBrier = brierSums[idx] / counts[idx]
                    val skill = (0.25 - meanBrier) * 18.0
                    exp(skill.coerceIn(-1.0, 1.0))
                }
            }

            var wSum = 0.0
            var diffSum = 0.0
            for (idx in subPreds.indices) {
                val pG = subPreds[idx].second
                val y = if (actualIsGreen) 1.0 else 0.0
                val err = pG - y
                brierSums[idx] += err * err
                counts[idx]++
                if ((pG >= 0.5 && actualIsGreen) || (pG < 0.5 && !actualIsGreen)) {
                    hits[idx]++
                }
                diffSum += (pG - 0.5) * curWeights[idx]
                wSum += curWeights[idx]
            }

            val ensPG = if (wSum > 0.0) 0.5 + diffSum / wSum else 0.5
            if ((ensPG >= 0.5 && actualIsGreen) || (ensPG < 0.5 && !actualIsGreen)) ensColourHits++
            if ((pBigStep >= 0.5 && actualIsBig) || (pBigStep < 0.5 && !actualIsBig)) ensSizeHits++
            totalSteps++
        }

        val finalWeights = (0 until numModels).map { idx ->
            if (counts[idx] == 0) 1.0 else {
                val meanBrier = brierSums[idx] / counts[idx]
                val skill = (0.25 - meanBrier) * 18.0
                exp(skill.coerceIn(-1.0, 1.0))
            }
        }
        val finalHits = (0 until numModels).map { idx ->
            if (counts[idx] > 0) (hits[idx].toDouble() / counts[idx]) * 100.0 else 50.0
        }

        val ensColourPct = if (totalSteps > 0) (ensColourHits.toDouble() / totalSteps) * 100.0 else 50.0
        val ensSizePct = if (totalSteps > 0) (ensSizeHits.toDouble() / totalSteps) * 100.0 else 50.0

        return CalibrationResult(
            modelWeights = finalWeights,
            modelHitPct = finalHits,
            ensembleColourHitPct = ensColourPct,
            ensembleSizeHitPct = ensSizePct,
            sampleCount = totalSteps
        )
    }

    // -------------------------------------------------------------------------
    // Violet Hazard & 10-Digit Posterior
    // -------------------------------------------------------------------------

    private fun estimateZeroAndFiveProbabilities(chrono: List<ColourDraw>): Pair<Double, Double> {
        val window = chrono.takeLast(40)
        val n = window.size.coerceAtLeast(1)

        var gap0 = 0
        for (i in chrono.size - 1 downTo 0) {
            if (chrono[i].number == 0) break else gap0++
        }
        var gap5 = 0
        for (i in chrono.size - 1 downTo 0) {
            if (chrono[i].number == 5) break else gap5++
        }

        val freq0 = window.count { it.number == 0 }
        val freq5 = window.count { it.number == 5 }

        // Dirichlet-shrunk base rate (prior mean 0.10 per digit)
        val base0 = (freq0 + 3.0) / (n + 30.0)
        val base5 = (freq5 + 3.0) / (n + 30.0)

        // Overdue renewal boost capped gently
        val hazardBoost0 = ((gap0 - 8).coerceAtLeast(0) * 0.0045).coerceAtMost(0.06)
        val hazardBoost5 = ((gap5 - 8).coerceAtLeast(0) * 0.0045).coerceAtMost(0.06)

        val p0 = (base0 + hazardBoost0).coerceIn(0.05, 0.20)
        val p5 = (base5 + hazardBoost5).coerceIn(0.05, 0.20)
        return Pair(p0, p5)
    }

    private fun computeDigitPosterior(
        chrono: List<ColourDraw>,
        pGreen: Double,
        pBig: Double,
        pZero: Double,
        pFive: Double
    ): List<DigitForecast> {
        val window = chrono.takeLast(40)
        val counts = IntArray(10)
        val roundsSinceSeen = IntArray(10) { chrono.size }

        for ((idx, draw) in chrono.asReversed().withIndex()) {
            val d = draw.number
            if (d in 0..9 && roundsSinceSeen[d] == chrono.size) {
                roundsSinceSeen[d] = idx
            }
        }
        for (draw in window) {
            if (draw.number in 0..9) counts[draw.number]++
        }

        val lastDigit = chrono.last().number
        val transCounts = IntArray(10)
        var transTotal = 0
        for (i in 0 until chrono.size - 1) {
            if (chrono[i].number == lastDigit) {
                val nxt = chrono[i + 1].number
                if (nxt in 0..9) {
                    transCounts[nxt]++
                    transTotal++
                }
            }
        }

        val rawWeights = DoubleArray(10)
        for (d in 0..9) {
            val freqPosterior = (counts[d] + 3.0) / (window.size + 30.0)
            val markovPosterior = (transCounts[d] + 1.5) / (transTotal + 15.0)
            val gap = roundsSinceSeen[d]
            val renewalMultiplier = when {
                gap >= 14 -> 1.24
                gap >= 10 -> 1.12
                gap == 0 -> 0.94
                else -> 1.0
            }

            // Couple cleanly with Colour & Size posteriors
            val isGreen = (d % 2 == 1)
            val isBig = (d >= 5)
            val colourWeight = if (isGreen) (pGreen / 0.50) else ((1.0 - pGreen) / 0.50)
            val sizeWeight = if (isBig) (pBig / 0.50) else ((1.0 - pBig) / 0.50)
            val violetFactor = when (d) {
                0 -> pZero / 0.10
                5 -> pFive / 0.10
                else -> 1.0
            }

            rawWeights[d] = (0.55 * freqPosterior + 0.45 * markovPosterior) *
                renewalMultiplier *
                (0.5 + 0.5 * colourWeight) *
                (0.6 + 0.4 * sizeWeight) *
                (0.7 + 0.3 * violetFactor)
        }

        val sum = rawWeights.sum().coerceAtLeast(1e-9)
        val forecasts = (0..9).map { d ->
            val probPct = ((rawWeights[d] / sum) * 100.0).round1()
            val gap = roundsSinceSeen[d]
            val freq = counts[d]
            val tag = when {
                gap >= 12 -> "DUE"
                freq >= 6 -> "HOT"
                else -> "NEUTRAL"
            }
            DigitForecast(
                digit = d,
                baseColour = if (d % 2 == 1) "GREEN" else "RED",
                isViolet = (d == 0 || d == 5),
                size = if (d >= 5) "BIG" else "SMALL",
                probabilityPct = probPct,
                roundsSinceSeen = gap,
                frequencyCount = freq,
                tag = tag
            )
        }.sortedByDescending { it.probabilityPct }

        val topSet = forecasts.take(3).map { it.digit }.toSet()
        return forecasts.map { f ->
            if (f.digit in topSet) f.copy(tag = "TOP") else f
        }
    }

    private fun calculateBinaryEntropy(series: List<Boolean>): Double {
        if (series.size < 6) return 1.0
        val p = series.count { it }.toDouble() / series.size.toDouble()
        val q = 1.0 - p
        if (p <= 0.0 || q <= 0.0) return 0.0
        val log2 = { x: Double -> ln(x) / ln(2.0) }
        return -(p * log2(p) + q * log2(q))
    }

    private fun buildReasoning(
        chrono: List<ColourDraw>,
        recommendedMarket: String,
        bestColourChoice: ColourChoice,
        bestColourProb: Double,
        bestSizeChoice: SizeChoice,
        bestSizeProb: Double,
        pViolet: Double,
        violetAlert: Boolean,
        subModelSignals: List<SubModelSignal>,
        entropyColour: Double
    ): String {
        val topDriver = subModelSignals
            .maxByOrNull { abs(it.greenProbability - 50.0) * it.weight }
        val violetNote = if (violetAlert) " | Violet risk elevated (${(pViolet * 100).round1()}%)" else ""

        return when (recommendedMarket) {
            "COLOUR" -> {
                val pct = (bestColourProb * 100.0).round1()
                val driverName = topDriver?.name ?: "Ensemble"
                "${bestColourChoice.name} favoured at $pct% (led by $driverName, H=${entropyColour.round2()})$violetNote"
            }
            "SIZE" -> {
                val pct = (bestSizeProb * 100.0).round1()
                "${bestSizeChoice.name} structure leads at $pct% while Colour sits near equilibrium$violetNote"
            }
            else -> {
                "Colour (${(bestColourProb * 100.0).round1()}%) and Size (${(bestSizeProb * 100.0).round1()}%) within house-edge band (n=${chrono.size}, H=${entropyColour.round2()})$violetNote"
            }
        }
    }

    private fun Double.round1(): Double = (this * 10.0).roundToInt() / 10.0
    private fun Double.round2(): Double = (this * 100.0).roundToInt() / 100.0
    private fun Double.round3(): Double = (this * 1000.0).roundToInt() / 1000.0
}
