package com.example.aviatorsignallab

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Gravity
import android.view.View
import android.view.Window
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.aviatorsignallab.ai.AiConsensusEngine
import com.example.aviatorsignallab.databinding.ActivityMainBinding
import com.example.aviatorsignallab.engine.EngineMode
import com.example.aviatorsignallab.engine.colour.ColourChoice
import com.example.aviatorsignallab.engine.colour.ColourDraw
import com.example.aviatorsignallab.engine.colour.ColourPrediction
import com.example.aviatorsignallab.engine.colour.ColourPredictionAudit
import com.example.aviatorsignallab.engine.colour.ColourRoom
import com.example.aviatorsignallab.probability.ProbabilityEngine
import com.example.aviatorsignallab.protocol.ServerReverseEngine
import com.example.aviatorsignallab.ui.ResearchViewModel
import com.example.aviatorsignallab.ui.TrafficInspectorDialog
import com.example.aviatorsignallab.update.ApkInstaller
import com.example.aviatorsignallab.update.ReleaseMetadata
import com.example.aviatorsignallab.update.UpdateCheckResult
import com.example.aviatorsignallab.update.UpdateManager
import com.example.aviatorsignallab.webview.GameProtocolBridge
import com.example.aviatorsignallab.webview.InstrumentedWebChromeClient
import com.example.aviatorsignallab.webview.InstrumentedWebViewClient
import com.example.aviatorsignallab.webview.ScriptInjector
import com.example.aviatorsignallab.webview.WebChromeStatusListener
import com.example.aviatorsignallab.webview.WebViewStatusListener
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), WebViewStatusListener, WebChromeStatusListener {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: ResearchViewModel by viewModels()
    private lateinit var bottomSheetBehavior: BottomSheetBehavior<View>
    private lateinit var updateManager: UpdateManager
    private lateinit var activeWebView: WebView

    private var isPreCrashAlertActive: Boolean = false
    private var isPreCrashAlertTarget10x: Boolean = false
    private var userDismissedAlertBanner: Boolean = false

    @Suppress("DEPRECATION")
    private val deviceFrameIntervalMs: Double by lazy {
        val refreshRateHz = windowManager.defaultDisplay?.refreshRate ?: 60f
        if (refreshRateHz > 1f) 1000.0 / refreshRateHz else 16.6
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val statusBarHeight = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            binding.topAppBar.setPadding(
                binding.topAppBar.paddingLeft,
                statusBarHeight + dp(6),
                binding.topAppBar.paddingRight,
                dp(8)
            )
            insets
        }

        updateManager = UpdateManager(this)
        activeWebView = binding.webView

        setupBottomSheet()
        configureWebView(activeWebView)
        observeViewModel()
        setupListeners()
        setupBackNavigation()

        activeWebView.loadUrl(BuildConfig.TARGET_URL)
    }

    private fun setupBottomSheet() {
        val sheetView = binding.bottomSheetResearch.root
        bottomSheetBehavior = BottomSheetBehavior.from(sheetView)
        bottomSheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN

        bottomSheetBehavior.addBottomSheetCallback(object : BottomSheetBehavior.BottomSheetCallback() {
            override fun onStateChanged(bottomSheet: View, newState: Int) {
                if (newState == BottomSheetBehavior.STATE_HIDDEN || newState == BottomSheetBehavior.STATE_COLLAPSED) {
                    binding.bottomNav.menu.findItem(R.id.nav_game)?.isChecked = true
                } else if (newState == BottomSheetBehavior.STATE_EXPANDED) {
                    binding.bottomNav.menu.findItem(R.id.nav_signals)?.isChecked = true
                }
            }

            override fun onSlide(bottomSheet: View, slideOffset: Float) {}
        })

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_game -> {
                    bottomSheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN
                    true
                }
                R.id.nav_signals -> {
                    bottomSheetBehavior.state = BottomSheetBehavior.STATE_EXPANDED
                    true
                }
                R.id.nav_traffic -> {
                    bottomSheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN
                    TrafficInspectorDialog(this, viewModel).show()
                    binding.bottomNav.post {
                        binding.bottomNav.menu.findItem(R.id.nav_game)?.isChecked = true
                    }
                    true
                }
                R.id.nav_tools -> {
                    bottomSheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN
                    showToolsDialog()
                    binding.bottomNav.post {
                        binding.bottomNav.menu.findItem(R.id.nav_game)?.isChecked = true
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        val settings = webView.settings
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true

        val defaultUa = settings.userAgentString
        settings.userAgentString = defaultUa.replace("; wv", "").replace("Version/4.0 ", "")

        webView.addJavascriptInterface(GameProtocolBridge(viewModel), "AndroidBridge")
        webView.webViewClient = InstrumentedWebViewClient(this, deviceFrameIntervalMs)
        webView.webChromeClient = InstrumentedWebChromeClient(this)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(
                webView,
                ScriptInjector.buildInjectionScript(deviceFrameIntervalMs),
                setOf("*")
            )
        }
    }

    private fun observeViewModel() {
        val sheet = binding.bottomSheetResearch
        val aviator = viewModel.aviatorEngine
        val colour = viewModel.colourEngine

        // 1. Engine Mode Separation Switcher
        viewModel.activeMode.observe(this) { mode ->
            val isColour = mode == EngineMode.COLOUR
            val unselColor = ContextCompat.getColor(this, R.color.text_secondary)

            if (isColour) {
                binding.btnModeColour.setBackgroundResource(R.drawable.bg_segmented_active)
                binding.btnModeColour.setTextColor(Color.WHITE)
                binding.btnModeAviator.setBackgroundResource(0)
                binding.btnModeAviator.setTextColor(unselColor)

                binding.colourHudBar.visibility = View.VISIBLE
                binding.aviatorHudBar.visibility = View.GONE
                binding.bannerPreCrashAlert.visibility = View.GONE

                sheet.layoutSheetColour.visibility = View.VISIBLE
                sheet.layoutSheetAviator.visibility = View.GONE
                sheet.tvSheetEngineTitle.text = "Colour Prediction Studio"
                sheet.tvSheetEngineSubtitle.text = "6-Model Ensemble & Walk-Forward Audit"
            } else {
                binding.btnModeAviator.setBackgroundResource(R.drawable.bg_segmented_active)
                binding.btnModeAviator.setTextColor(Color.WHITE)
                binding.btnModeColour.setBackgroundResource(0)
                binding.btnModeColour.setTextColor(unselColor)

                binding.colourHudBar.visibility = View.GONE
                binding.aviatorHudBar.visibility = View.VISIBLE

                sheet.layoutSheetColour.visibility = View.GONE
                sheet.layoutSheetAviator.visibility = View.VISIBLE
                sheet.tvSheetEngineTitle.text = "Aviator Signal Lab"
                sheet.tvSheetEngineSubtitle.text = "Pre-Crash Cadence & Render Telemetry"
            }
            refreshStatusBadge()
        }

        // 2. Connection / Engine Status
        viewModel.webConnectionStatus.observe(this) { refreshStatusBadge() }
        aviator.connectionStatus.observe(this) { status ->
            if (viewModel.activeMode.value == EngineMode.AVIATOR) {
                refreshStatusBadge()
                if (status != "OBSERVING") {
                    binding.bannerPreCrashAlert.visibility = View.GONE
                    activeWebView.evaluateJavascript(
                        "if (typeof window.__purgeRoundData === 'function') window.__purgeRoundData();",
                        null
                    )
                }
            }
        }
        colour.engineStatus.observe(this) {
            if (viewModel.activeMode.value == EngineMode.COLOUR) refreshStatusBadge()
        }

        // 3. Colour Prediction Engine Observers
        colour.activeRoom.observe(this) { activeRoom ->
            updateRoomChips(activeRoom)
        }

        colour.issueInfo.observe(this) { issue ->
            val mins = issue.remainingSeconds / 60
            val secs = issue.remainingSeconds % 60
            val timerText = String.format(Locale.US, "%02d:%02d", mins, secs)
            val shortPeriod = if (issue.currentPeriod.length > 5) {
                "#${issue.currentPeriod.takeLast(5)}"
            } else {
                "#${issue.currentPeriod}"
            }

            binding.tvHudColourPeriod.text = shortPeriod
            binding.tvHudColourTimer.text = timerText
            sheet.tvSheetColourPeriod.text = "Period ${issue.currentPeriod} (${issue.room.shortLabel})"
            sheet.tvSheetColourTimer.text = timerText

            val timerColor = if (issue.isLocked) {
                ContextCompat.getColor(this, R.color.accent_rose)
            } else {
                ContextCompat.getColor(this, R.color.text_primary)
            }
            binding.tvHudColourTimer.setTextColor(timerColor)
            sheet.tvSheetColourTimer.setTextColor(timerColor)

            if (issue.isLocked) {
                sheet.tvSheetColourLock.text = "LOCKED"
                sheet.tvSheetColourLock.setTextColor(ContextCompat.getColor(this, R.color.accent_rose))
            } else {
                sheet.tvSheetColourLock.text = "OPEN"
                sheet.tvSheetColourLock.setTextColor(ContextCompat.getColor(this, R.color.wingo_green))
            }
        }

        colour.prediction.observe(this) { pred ->
            renderColourPrediction(pred)
        }

        colour.history.observe(this) { draws ->
            val audits = colour.auditHistory.value ?: emptyList()
            renderColourHistory(draws, audits)
        }

        colour.auditStats.observe(this) { stats ->
            if (stats.totalAudited > 0) {
                sheet.tvAuditCountBadge.text = "${stats.totalAudited} Audited"
                sheet.tvAuditColourAcc.text = "${"%.0f".format(stats.colourWinPct)}% (${stats.colourWins})"
                sheet.tvAuditSizeAcc.text = "${"%.0f".format(stats.sizeWinPct)}% (${stats.sizeWins})"
                sheet.tvAuditDigitAcc.text = "${"%.0f".format(stats.digitWinPct)}% (${stats.digitWins})"

                val sign = if (stats.netUnitsProfit >= 0) "+" else ""
                sheet.tvAuditNetSummary.text =
                    "Actionable: ${stats.primaryWins}/${stats.activeSignalsCount} (${"%.0f".format(stats.primaryWinPct)}%) • Hold: ${stats.holdCount} • Net: $sign${"%.2f".format(stats.netUnitsProfit)}u"
                val netColor = if (stats.netUnitsProfit >= 0) R.color.accent_emerald else R.color.accent_rose
                sheet.tvAuditNetSummary.setTextColor(ContextCompat.getColor(this, netColor))
            } else {
                sheet.tvAuditCountBadge.text = "0 Audited"
                sheet.tvAuditColourAcc.text = "--%"
                sheet.tvAuditSizeAcc.text = "--%"
                sheet.tvAuditDigitAcc.text = "--%"
                sheet.tvAuditNetSummary.text = "Actionable: 0 • Net: 0.00u (Awaiting round settlement)"
                sheet.tvAuditNetSummary.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        colour.auditHistory.observe(this) { audits ->
            val draws = colour.history.value ?: emptyList()
            renderColourHistory(draws, audits)
        }

        colour.aiStatus.observe(this) { status ->
            sheet.tvAiStatusInline.text = status
        }

        // 4. Aviator Engine Observers
        aviator.currentRoundId.observe(this) { roundId ->
            binding.tvHudRoundId.text = if (roundId == "--") "RND --" else "#${roundId.takeLast(6)}"
            binding.bannerPreCrashAlert.visibility = View.GONE
            activeWebView.evaluateJavascript(
                "if (typeof window.__purgeRoundData === 'function') window.__purgeRoundData();",
                null
            )
        }

        aviator.currentMultiplier.observe(this) { mult ->
            val status = aviator.connectionStatus.value ?: "STANDBY"
            if (mult > 1.0) {
                val formatted = "%.2fx".format(mult)
                binding.tvHudMultiplier.text = formatted
                if (isPreCrashAlertActive) renderAlertBannerText(mult)

                val isLiveFlight = status == "OBSERVING" || status == "ROUND START"
                if (mult >= 1.10 && isLiveFlight) {
                    activeWebView.evaluateJavascript("if (typeof window.__syncFlight === 'function') window.__syncFlight($mult, true);", null)
                } else if (!isLiveFlight) {
                    activeWebView.evaluateJavascript("if (typeof window.__syncFlight === 'function') window.__syncFlight(0.0, false);", null)
                }

                val colorRes = when {
                    status == "CRASH DETECTED" -> R.color.accent_rose
                    mult >= 10.0 -> R.color.accent_purple
                    mult >= 2.0 -> R.color.accent_emerald
                    else -> R.color.accent_cyan
                }
                binding.tvHudMultiplier.setTextColor(ContextCompat.getColor(this, colorRes))
            } else {
                binding.tvHudMultiplier.text = "--"
                binding.tvHudMultiplier.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            }
        }

        aviator.survivalEstimate.observe(this) { est ->
            val curRound = aviator.currentRoundId.value ?: "--"
            val status = aviator.connectionStatus.value ?: "STANDBY"
            if (curRound != "--" && status != "STANDBY") {
                binding.tvHudSurvival.text = "${est.targetHitPct.toInt()}% -> ${"%.1f".format(est.targetMultiplier)}x"
                sheet.tvAviatorMilestoneProb.text = "${est.milestoneSurvivalPct.toInt()}% -> ${"%.1f".format(est.nextMilestone)}x"
                sheet.tvAviatorTargetProb.text = "${est.targetHitPct.toInt()}%"
                val colorRes = when (est.riskLevel) {
                    ProbabilityEngine.RiskLevel.SAFE -> R.color.accent_emerald
                    ProbabilityEngine.RiskLevel.MODERATE -> R.color.accent_amber
                    ProbabilityEngine.RiskLevel.HIGH -> R.color.accent_rose
                    ProbabilityEngine.RiskLevel.EXTREME -> R.color.accent_purple
                }
                binding.tvHudSurvival.setTextColor(ContextCompat.getColor(this, colorRes))
            } else {
                binding.tvHudSurvival.text = "--% -> ${"%.1f".format(est.targetMultiplier)}x"
                sheet.tvAviatorMilestoneProb.text = "--%"
                sheet.tvAviatorTargetProb.text = "--%"
                binding.tvHudSurvival.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            }
            sheet.btnAviatorTargetPicker.text = "Target: ${"%.2f".format(est.targetMultiplier)}x"
        }

        aviator.zoneProbabilities.observe(this) { zones ->
            sheet.tvAviatorZoneSummary.text =
                "Safe ${zones.safePct}% | Boost ${zones.boostPct}% | Rocket ${zones.rocketPct}% | Moon ${zones.moonshotPct}%"
        }

        aviator.liveEventRate.observe(this) { rate ->
            sheet.tvAviatorEventRate.text = rate
        }

        aviator.researchSummary.observe(this) { summary ->
            sheet.tvSheetRoundsAnalyzed.text = "${summary.crashRoundsAnalyzed} crashes"
            sheet.tvSignalConclusion.text = summary.conclusion
            sheet.tvOutOfSamplePrec.text = "%.2f".format(summary.bestPrecision)
            sheet.tvFalsePositiveRate.text = "%.1f%%".format(summary.bestFalsePositiveRate * 100.0)
            sheet.tvConfidenceLevel.text = summary.confidence
            sheet.tvSignalDetails.text = if (summary.activeCandidateDescriptor != null && summary.activeCandidateDescriptor != "NONE_VALIDATED") {
                "Validated signature: ${summary.activeCandidateDescriptor}"
            } else {
                "Comparing T-0.1s..T-5.0s pre-crash windows against mid-flight controls."
            }
        }

        aviator.isTarget10xOnly.observe(this) { is10x ->
            val unselColor = ContextCompat.getColor(this, R.color.text_secondary)
            if (is10x) {
                binding.btnTarget10x.setBackgroundResource(R.drawable.bg_segmented_active)
                binding.btnTarget10x.setTextColor(Color.WHITE)
                binding.btnTargetStandard.setBackgroundResource(0)
                binding.btnTargetStandard.setTextColor(unselColor)
            } else {
                binding.btnTargetStandard.setBackgroundResource(R.drawable.bg_segmented_active)
                binding.btnTargetStandard.setTextColor(Color.WHITE)
                binding.btnTarget10x.setBackgroundResource(0)
                binding.btnTarget10x.setTextColor(unselColor)
            }
        }

        aviator.preCrashAlert.observe(this) { alert ->
            if (viewModel.activeMode.value != EngineMode.AVIATOR) {
                isPreCrashAlertActive = false
                binding.bannerPreCrashAlert.visibility = View.GONE
                return@observe
            }

            val curRound = aviator.currentRoundId.value ?: "--"
            val curStatus = aviator.connectionStatus.value ?: ""
            val curMult = aviator.currentMultiplier.value ?: 1.0
            val is10x = aviator.isTarget10xOnly.value == true
            val minMult = if (is10x) 10.0 else 2.0

            if (alert != null && alert.active &&
                curRound != "--" && alert.roundId == curRound &&
                curStatus == "OBSERVING" &&
                curMult >= minMult &&
                alert.multiplier >= minMult &&
                alert.multiplier <= curMult * 1.35
            ) {
                isPreCrashAlertActive = true
                isPreCrashAlertTarget10x = is10x
                userDismissedAlertBanner = false
                binding.bannerPreCrashAlert.visibility = View.VISIBLE
                renderAlertBannerText(maxOf(alert.multiplier, curMult))
                triggerImmediateVibration()
            } else {
                isPreCrashAlertActive = false
                binding.bannerPreCrashAlert.visibility = View.GONE
            }
        }
    }

    private fun refreshStatusBadge() {
        val status = if (viewModel.isPaused) {
            "PAUSED"
        } else if (viewModel.activeMode.value == EngineMode.COLOUR) {
            viewModel.colourEngine.engineStatus.value ?: "SYNCING"
        } else {
            viewModel.aviatorEngine.connectionStatus.value ?: viewModel.webConnectionStatus.value ?: "STANDBY"
        }

        binding.tvConnectionStatus.text = status
        val colorRes = when (status) {
            "LIVE", "OBSERVING", "CONNECTED" -> R.color.accent_emerald
            "SYNCING", "CONNECTING", "ROUND START" -> R.color.accent_cyan
            "CRASH DETECTED", "ERROR" -> R.color.accent_rose
            "PAUSED" -> R.color.accent_amber
            else -> R.color.text_muted
        }
        val color = ContextCompat.getColor(this, colorRes)
        binding.tvConnectionStatus.setTextColor(color)
        val dot = ContextCompat.getDrawable(this, R.drawable.bg_status_dot)?.mutate()
        dot?.setTint(color)
        binding.viewStatusDot.background = dot
    }

    private fun updateRoomChips(activeRoom: ColourRoom) {
        val sheet = binding.bottomSheetResearch
        val pairs = listOf(
            binding.chipRoom30s to ColourRoom.ROOM_30S,
            binding.chipRoom1m to ColourRoom.ROOM_1M,
            binding.chipRoom3m to ColourRoom.ROOM_3M,
            binding.chipRoom5m to ColourRoom.ROOM_5M,
            sheet.sheetChip30s to ColourRoom.ROOM_30S,
            sheet.sheetChip1m to ColourRoom.ROOM_1M,
            sheet.sheetChip3m to ColourRoom.ROOM_3M,
            sheet.sheetChip5m to ColourRoom.ROOM_5M
        )
        val unselColor = ContextCompat.getColor(this, R.color.text_secondary)
        for ((chip, room) in pairs) {
            if (room == activeRoom) {
                chip.setBackgroundResource(R.drawable.bg_segmented_active)
                chip.setTextColor(Color.WHITE)
            } else {
                chip.setBackgroundResource(0)
                chip.setTextColor(unselColor)
            }
        }
    }

    private fun renderColourPrediction(pred: ColourPrediction) {
        val sheet = binding.bottomSheetResearch

        // 1. Top HUD Signal Pill + Primary Number Ball
        val hudSignal = binding.tvHudColourSignal
        val sizeTag = if (pred.predictedSize.name != "HOLD") pred.predictedSize.name else {
            if (pred.bigProbabilityPct >= pred.smallProbabilityPct) "BIG" else "SMALL"
        }
        if (!pred.isActionable || pred.recommendedMarket == "HOLD") {
            val leanTag = when (pred.predictedColour) {
                ColourChoice.GREEN -> "HOLD • G/${sizeTag.take(1)}"
                ColourChoice.RED -> "HOLD • R/${sizeTag.take(1)}"
                ColourChoice.HOLD -> "HOLD"
            }
            hudSignal.text = leanTag
            hudSignal.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            hudSignal.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.bg_card)
            )
        } else {
            hudSignal.text = "${pred.recommendedTarget} • $sizeTag ${pred.primaryConfidencePct}%"
            val (fgColor, bgColor) = when (pred.recommendedTarget) {
                "GREEN" -> R.color.wingo_green to R.color.tint_green_bg
                "RED" -> R.color.wingo_red to R.color.tint_red_bg
                "BIG" -> R.color.wingo_big to R.color.tint_amber_bg
                else -> R.color.wingo_small to R.color.tint_blue_bg
            }
            hudSignal.setTextColor(ContextCompat.getColor(this, fgColor))
            hudSignal.backgroundTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this, bgColor)
            )
        }

        val topDigit = pred.topDigits.firstOrNull()
        if (topDigit != null) {
            binding.tvHudColourDigit.text = topDigit.digit.toString()
            val bg = ContextCompat.getDrawable(this, R.drawable.bg_wingo_ball)?.mutate()
            bg?.setTint(digitDisplayColor(topDigit.baseColour, topDigit.isViolet))
            binding.tvHudColourDigit.background = bg
        } else {
            binding.tvHudColourDigit.text = "-"
        }

        // 2. Studio Card
        sheet.tvSheetColourLast.text = pred.lastResultSummary
        sheet.tvPredTierBadge.text = pred.signalTier

        val tierColor = when (pred.signalTier) {
            "STRONG" -> R.color.accent_emerald
            "CLEAR" -> R.color.accent_cyan
            else -> R.color.text_secondary
        }
        sheet.tvPredTierBadge.setTextColor(ContextCompat.getColor(this, tierColor))

        if (pred.isActionable) {
            sheet.tvPredHeroTarget.text = "${pred.recommendedMarket}: ${pred.recommendedTarget}"
            val heroColor = when (pred.recommendedTarget) {
                "GREEN" -> R.color.wingo_green
                "RED" -> R.color.wingo_red
                "BIG" -> R.color.wingo_big
                else -> R.color.wingo_small
            }
            sheet.tvPredHeroTarget.setTextColor(ContextCompat.getColor(this, heroColor))
            sheet.tvPredHeroPct.text = "${pred.primaryConfidencePct}%"
            sheet.tvPredHeroPct.setTextColor(ContextCompat.getColor(this, heroColor))
        } else {
            sheet.tvPredHeroTarget.text = "HOLD — NO EDGE"
            sheet.tvPredHeroTarget.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            sheet.tvPredHeroPct.text = "${pred.primaryConfidencePct}%"
            sheet.tvPredHeroPct.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        val evSign = if (pred.expectedValue >= 0) "+" else ""
        sheet.tvPredHeroMeta.text =
            "Round #${pred.targetPeriod.takeLast(5)} • EV $evSign${"%.3f".format(pred.expectedValue)} • H=${"%.2f".format(pred.shannonEntropyColour)}"

        // Colour Split Bars
        sheet.tvProbGreen.text = "GREEN ${"%.1f".format(pred.greenProbabilityPct)}%"
        sheet.tvProbRed.text = "RED ${"%.1f".format(pred.redProbabilityPct)}%"
        sheet.pbColourBalance.progress = pred.greenProbabilityPct.roundToInt().coerceIn(0, 100)

        val violetPrefix = if (pred.violetAlertActive) "HIGH VIOLET RISK (0/5): " else "Violet (0/5) Risk: "
        sheet.tvProbViolet.text = "$violetPrefix${"%.1f".format(pred.violetProbabilityPct)}%"
        sheet.tvProbViolet.setTextColor(
            ContextCompat.getColor(
                this,
                if (pred.violetAlertActive) R.color.accent_purple else R.color.text_secondary
            )
        )

        // Size Bias Well
        sheet.tvPredSizeLean.text = pred.predictedSize.name
        sheet.tvPredSizeLean.setTextColor(
            ContextCompat.getColor(
                this,
                when (pred.predictedSize.name) {
                    "BIG" -> R.color.wingo_big
                    "SMALL" -> R.color.wingo_small
                    else -> R.color.text_secondary
                }
            )
        )
        sheet.tvProbSizeSplit.text = "B ${pred.bigProbabilityPct.toInt()}% / S ${pred.smallProbabilityPct.toInt()}%"

        // Walk-Forward Backtest display
        sheet.tvWalkForwardAcc.text = if (pred.walkForwardSampleCount > 0) {
            "${"%.1f".format(pred.walkForwardColourHitPct)}% (${pred.walkForwardSampleCount})"
        } else {
            "--%"
        }

        sheet.tvPredReasoning.text = "${pred.modelConsensus} • ${pred.reasoning}"

        // Top-3 Digit Balls & Summary
        if (pred.topDigits.isNotEmpty()) {
            val combinedPct = pred.topDigits.sumOf { it.probabilityPct }
            sheet.tvPredNumbersSummary.text =
                "Pick #${pred.topDigits.first().digit} • Top-3 ${"%.0f".format(combinedPct)}%"
        } else {
            sheet.tvPredNumbersSummary.text = "Primary -- • Top-3 --%"
        }
        sheet.llTopDigitsContainer.removeAllViews()
        for (digitInfo in pred.topDigits) {
            val pill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(3), dp(8), dp(3))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginStart = dp(6)
                layoutParams = lp
                setBackgroundResource(R.drawable.bg_pill_badge)
            }
            val ball = TextView(this).apply {
                text = digitInfo.digit.toString()
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                val sizePx = dp(20)
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
                val bg = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_wingo_ball)?.mutate()
                bg?.setTint(digitDisplayColor(digitInfo.baseColour, digitInfo.isViolet))
                background = bg
            }
            val probTv = TextView(this).apply {
                text = " ${"%.0f".format(digitInfo.probabilityPct)}%"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
            }
            pill.addView(ball)
            pill.addView(probTv)
            sheet.llTopDigitsContainer.addView(pill)
        }

        // Sub-Model Telemetry Rows
        sheet.llSubModelsContainer.removeAllViews()
        if (pred.subModelSignals.isEmpty()) {
            val tv = TextView(this).apply {
                text = "Collecting >= 4 draws to activate sub-models..."
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
            }
            sheet.llSubModelsContainer.addView(tv)
        } else {
            for (sig in pred.subModelSignals) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                val tvName = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f)
                    text = sig.name
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                }
                val leanStr = if (sig.greenProbability >= 50.0) {
                    "G ${"%.1f".format(sig.greenProbability)}%"
                } else {
                    "R ${"%.1f".format(100.0 - sig.greenProbability)}%"
                }
                val tvLean = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
                    text = leanStr
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTextColor(
                        ContextCompat.getColor(
                            this@MainActivity,
                            when {
                                sig.greenProbability >= 52.0 -> R.color.wingo_green
                                sig.greenProbability <= 48.0 -> R.color.wingo_red
                                else -> R.color.text_muted
                            }
                        )
                    )
                }
                val tvWf = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
                    gravity = Gravity.END
                    text = "WF ${"%.0f".format(sig.walkForwardHitPct)}% • w=${"%.2f".format(sig.weight)}"
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                }
                row.addView(tvName)
                row.addView(tvLean)
                row.addView(tvWf)
                sheet.llSubModelsContainer.addView(row)
            }
        }
    }

    private fun renderColourHistory(draws: List<ColourDraw>, audits: List<ColourPredictionAudit>) {
        val sheet = binding.bottomSheetResearch
        val auditMap = audits.associateBy { it.periodId }

        sheet.llColourBeadRoad.removeAllViews()
        sheet.llColourHistoryTable.removeAllViews()

        if (draws.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "Syncing live room draw stream..."
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
                setPadding(0, dp(8), 0, dp(8))
            }
            sheet.llColourHistoryTable.addView(emptyTv)
            return
        }

        // Bead road (last 14 draws, newest left)
        for (draw in draws.take(14)) {
            val ball = TextView(this).apply {
                text = draw.number.toString()
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                val sizePx = dp(24)
                val lp = LinearLayout.LayoutParams(sizePx, sizePx)
                lp.marginEnd = dp(5)
                layoutParams = lp
                val bg = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_wingo_ball)?.mutate()
                bg?.setTint(digitDisplayColor(draw.baseColour, draw.isViolet))
                background = bg
            }
            sheet.llColourBeadRoad.addView(ball)
        }

        // History table (top 15 draws)
        for (draw in draws.take(15)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(5), 0, dp(5))
            }
            val audit = auditMap[draw.periodId]
            val numTag = if (audit?.isDigitWin == true) " #" else ""
            val hitBadge = when {
                audit == null -> ""
                !audit.isActionable -> " [HOLD$numTag]"
                audit.isPrimaryWin -> " [HIT$numTag]"
                else -> " [MISS$numTag]"
            }
            val tvPeriod = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
                text = "#${draw.periodId.takeLast(5)}$hitBadge"
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        when {
                            audit == null -> R.color.text_primary
                            !audit.isActionable -> R.color.text_secondary
                            audit.isPrimaryWin -> R.color.accent_emerald
                            else -> R.color.accent_rose
                        }
                    )
                )
            }
            val tvDigit = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.6f)
                text = draw.number.toString()
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(digitDisplayColor(draw.baseColour, draw.isViolet))
            }
            val tvColour = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
                text = if (draw.isViolet) "${draw.baseColour}+V" else draw.baseColour
                textSize = 11f
                setTextColor(digitDisplayColor(draw.baseColour, draw.isViolet))
            }
            val tvSize = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.7f)
                text = draw.size
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (draw.size == "BIG") R.color.wingo_big else R.color.wingo_small
                    )
                )
            }
            row.addView(tvPeriod)
            row.addView(tvDigit)
            row.addView(tvColour)
            row.addView(tvSize)
            sheet.llColourHistoryTable.addView(row)
        }
    }

    private fun digitDisplayColor(baseColour: String, isViolet: Boolean): Int {
        return when {
            isViolet -> ContextCompat.getColor(this, R.color.wingo_violet)
            baseColour == "GREEN" -> ContextCompat.getColor(this, R.color.wingo_green)
            else -> ContextCompat.getColor(this, R.color.wingo_red)
        }
    }

    private fun renderAlertBannerText(liveM: Double) {
        if (userDismissedAlertBanner) return
        binding.tvAlertTitle.text = if (isPreCrashAlertTarget10x) {
            "TARGET >10x ANOMALY @ %.2fx".format(liveM)
        } else {
            "PRE-CRASH ANOMALY @ %.2fx".format(liveM)
        }
        binding.tvAlertSubtitle.text = "Cadence / frame timing shift detected before crash"
    }

    private fun triggerImmediateVibration() {
        try {
            val timings = longArrayOf(0L, 140L, 70L, 140L)
            val amplitudes = intArrayOf(0, 220, 0, 220)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(timings, -1)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun setupListeners() {
        val sheet = binding.bottomSheetResearch

        // Independent Engine Switchers
        binding.btnModeColour.setOnClickListener {
            viewModel.switchEngineMode(EngineMode.COLOUR)
        }
        binding.btnModeAviator.setOnClickListener {
            viewModel.switchEngineMode(EngineMode.AVIATOR)
        }

        // Top Bar Actions
        binding.btnQuickRefresh.setOnClickListener {
            if (viewModel.activeMode.value == EngineMode.COLOUR) {
                viewModel.colourEngine.refreshAllRooms()
                Toast.makeText(this, "Syncing Colour Prediction rooms...", Toast.LENGTH_SHORT).show()
            } else {
                activeWebView.reload()
                Toast.makeText(this, "Reloading WebView...", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnOpenTools.setOnClickListener {
            showToolsDialog()
        }

        // Colour HUD Strip & Sheet Room Tabs
        val roomChips = listOf(
            binding.chipRoom30s to ColourRoom.ROOM_30S,
            binding.chipRoom1m to ColourRoom.ROOM_1M,
            binding.chipRoom3m to ColourRoom.ROOM_3M,
            binding.chipRoom5m to ColourRoom.ROOM_5M,
            sheet.sheetChip30s to ColourRoom.ROOM_30S,
            sheet.sheetChip1m to ColourRoom.ROOM_1M,
            sheet.sheetChip3m to ColourRoom.ROOM_3M,
            sheet.sheetChip5m to ColourRoom.ROOM_5M
        )
        for ((chip, room) in roomChips) {
            chip.setOnClickListener { viewModel.colourEngine.setRoom(room) }
        }

        binding.tvHudColourSignal.setOnClickListener {
            bottomSheetBehavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        binding.tvHudColourDigit.setOnClickListener {
            bottomSheetBehavior.state = BottomSheetBehavior.STATE_EXPANDED
        }

        // Aviator HUD Strip Controls
        binding.tvHudRoundId.setOnClickListener {
            val rid = viewModel.aviatorEngine.currentRoundId.value ?: "--"
            if (rid != "--") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Round ID", rid))
                Toast.makeText(this, "Copied Round ID: $rid", Toast.LENGTH_SHORT).show()
            }
        }
        binding.tvHudSurvival.setOnClickListener { showProbabilityDetailsDialog() }
        binding.btnTargetStandard.setOnClickListener { viewModel.aviatorEngine.setTarget10xMode(false) }
        binding.btnTarget10x.setOnClickListener { viewModel.aviatorEngine.setTarget10xMode(true) }

        binding.ivAlertDismiss.setOnClickListener {
            userDismissedAlertBanner = true
            binding.bannerPreCrashAlert.visibility = View.GONE
        }

        // Analytics Sheet Controls
        sheet.btnSheetClose.setOnClickListener {
            bottomSheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN
        }
        sheet.btnSheetRefresh.setOnClickListener {
            if (viewModel.activeMode.value == EngineMode.COLOUR) {
                viewModel.colourEngine.refreshAllRooms()
                Toast.makeText(this, "Resyncing Colour Prediction engine...", Toast.LENGTH_SHORT).show()
            } else {
                activeWebView.reload()
            }
        }
        sheet.btnSheetExport.setOnClickListener {
            val type = if (viewModel.activeMode.value == EngineMode.COLOUR) "COLOUR_AUDIT" else "ROUNDS"
            exportCsvAndShare(type)
        }

        sheet.btnConfigureAiInline.setOnClickListener { showAiConfigDialog() }

        // Aviator Studio Controls
        sheet.btnAviatorTargetPicker.setOnClickListener { showTargetMultiplierPicker() }
        sheet.btnSheetBetExposure.setOnClickListener { showBetVolumeExposureDialog() }
        sheet.btnSheetProvablyFair.setOnClickListener { showProvablyFairDialog() }

        sheet.btnExportRoundsCsv.setOnClickListener { exportCsvAndShare("ROUNDS") }
        sheet.btnExportEventsCsv.setOnClickListener { exportCsvAndShare("EVENTS") }
        sheet.btnExportFeaturesCsv.setOnClickListener { exportCsvAndShare("FEATURES") }
        sheet.btnExportAlertsCsv.setOnClickListener { exportCsvAndShare("ALERTS") }
        sheet.btnExportProtocolCsv.setOnClickListener { exportCsvAndShare("PROTOCOL") }
        sheet.btnExportAllZip.setOnClickListener { exportAllZipAndShare() }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (bottomSheetBehavior.state == BottomSheetBehavior.STATE_EXPANDED) {
                    bottomSheetBehavior.state = BottomSheetBehavior.STATE_HIDDEN
                    binding.bottomNav.menu.findItem(R.id.nav_game)?.isChecked = true
                } else if (activeWebView.canGoBack()) {
                    activeWebView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun showToolsDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_tools, null)
        val tvVer = dialogView.findViewById<TextView>(R.id.tvToolsVersion)
        val btnReload = dialogView.findViewById<MaterialButton>(R.id.btnToolReload)
        val btnPause = dialogView.findViewById<MaterialButton>(R.id.btnToolPauseResume)
        val btnExport = dialogView.findViewById<MaterialButton>(R.id.btnToolExportActive)
        val btnAi = dialogView.findViewById<MaterialButton>(R.id.btnToolAiConfig)
        val btnWebhook = dialogView.findViewById<MaterialButton>(R.id.btnToolWebhook)
        val btnUpdate = dialogView.findViewById<MaterialButton>(R.id.btnToolCheckUpdate)
        val btnClear = dialogView.findViewById<MaterialButton>(R.id.btnToolClearData)

        tvVer.text = "v${BuildConfig.VERSION_NAME}"
        btnPause.text = getString(if (viewModel.isPaused) R.string.btn_resume else R.string.btn_pause)

        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        btnReload.setOnClickListener {
            activeWebView.reload()
            dialog.dismiss()
        }
        btnPause.setOnClickListener {
            val paused = viewModel.togglePause()
            Toast.makeText(this, if (paused) "Capture paused" else "Capture resumed", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        btnExport.setOnClickListener {
            dialog.dismiss()
            if (viewModel.activeMode.value == EngineMode.COLOUR) {
                exportCsvAndShare("COLOUR_AUDIT")
            } else {
                exportAllZipAndShare()
            }
        }
        btnAi.setOnClickListener {
            dialog.dismiss()
            showAiConfigDialog()
        }
        btnWebhook.setOnClickListener {
            dialog.dismiss()
            showWebhookConfigDialog()
        }
        btnUpdate.setOnClickListener {
            dialog.dismiss()
            checkForAppUpdates(showToastIfCurrent = true)
        }
        btnClear.setOnClickListener {
            dialog.dismiss()
            AlertDialog.Builder(this)
                .setTitle("Clear Stored Data")
                .setMessage("Clear recorded Aviator rounds, events, and extracted features?")
                .setPositiveButton("Clear") { _, _ ->
                    viewModel.aviatorEngine.clearDatabase {
                        runOnUiThread {
                            Toast.makeText(this, "Database cleared", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        dialog.show()
    }

    private fun showExportSuccessDialog(file: File) {
        val saved = viewModel.aviatorEngine.zipExportManager.saveToDownloads(file)
        val msg = if (saved) {
            "Saved to Downloads/AviatorSignalLab/${file.name}"
        } else {
            "Generated: ${file.name}"
        }
        AlertDialog.Builder(this)
            .setTitle("Dataset Exported")
            .setMessage(msg)
            .setPositiveButton("Open") { _, _ -> viewModel.aviatorEngine.zipExportManager.openExportFile(file) }
            .setNeutralButton("Share") { _, _ -> viewModel.aviatorEngine.zipExportManager.shareExportFile(file) }
            .setNegativeButton("Done", null)
            .show()
    }

    private fun exportCsvAndShare(type: String) {
        lifecycleScope.launch {
            try {
                val file = viewModel.exportCsvForType(type)
                showExportSuccessDialog(file)
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun exportAllZipAndShare() {
        lifecycleScope.launch {
            try {
                val zipFile = viewModel.aviatorEngine.zipExportManager.exportAllAsZip()
                showExportSuccessDialog(zipFile)
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun checkForAppUpdates(showToastIfCurrent: Boolean) {
        lifecycleScope.launch {
            Toast.makeText(this@MainActivity, "Checking for updates...", Toast.LENGTH_SHORT).show()
            when (val result = updateManager.checkForUpdates()) {
                is UpdateCheckResult.UpdateAvailable -> showUpdateDialog(result.metadata)
                is UpdateCheckResult.UpToDate -> if (showToastIfCurrent) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("App is Up to Date")
                        .setMessage("Version: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})")
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Settings") { _, _ -> showUpdateConfigDialog() }
                        .show()
                }
                is UpdateCheckResult.Error -> if (showToastIfCurrent) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Update Check Notice")
                        .setMessage(result.message)
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Settings") { _, _ -> showUpdateConfigDialog() }
                        .show()
                }
            }
        }
    }

    private fun showUpdateConfigDialog() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_update_config)

        val tvInstalled = dialog.findViewById<TextView>(R.id.tvCurrentInstalledVersion)
        val etUrl = dialog.findViewById<TextInputEditText>(R.id.etUpdateUrl)
        val etToken = dialog.findViewById<TextInputEditText>(R.id.etGitHubToken)
        val btnReset = dialog.findViewById<Button>(R.id.btnResetDefaultUpdate)
        val btnCancel = dialog.findViewById<Button>(R.id.btnCancelUpdateConfig)
        val btnSave = dialog.findViewById<Button>(R.id.btnSaveUpdateConfig)

        tvInstalled.text = "Installed: v${BuildConfig.VERSION_NAME} (Build ${BuildConfig.VERSION_CODE})"
        etUrl.setText(updateManager.getEffectiveUpdateUrl())
        etToken.setText(updateManager.getGitHubToken() ?: "")

        btnReset.setOnClickListener {
            updateManager.setCustomUpdateUrl(null)
            updateManager.setGitHubToken(null)
            etUrl.setText(updateManager.getEffectiveUpdateUrl())
            etToken.setText("")
        }
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            val url = etUrl.text?.toString()?.trim()
            val token = etToken.text?.toString()?.trim()
            updateManager.setCustomUpdateUrl(if (!url.isNullOrBlank()) url else null)
            updateManager.setGitHubToken(if (!token.isNullOrBlank()) token else null)
            dialog.dismiss()
            checkForAppUpdates(showToastIfCurrent = true)
        }
        dialog.show()
    }

    private fun showUpdateDialog(metadata: ReleaseMetadata) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_update)

        val tvComparison = dialog.findViewById<TextView>(R.id.tvVersionComparison)
        val tvNotes = dialog.findViewById<TextView>(R.id.tvReleaseNotes)
        val pbDownload = dialog.findViewById<ProgressBar>(R.id.pbDownloadProgress)
        val tvStatus = dialog.findViewById<TextView>(R.id.tvDownloadStatus)
        val btnNow = dialog.findViewById<Button>(R.id.btnUpdateNow)
        val btnLater = dialog.findViewById<Button>(R.id.btnUpdateLater)

        tvComparison.text = "Current: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) -> New: v${metadata.versionName} (${metadata.versionCode})"
        tvNotes.text = metadata.releaseNotes ?: "Bug fixes and enhancements."

        btnLater.setOnClickListener { dialog.dismiss() }
        btnNow.setOnClickListener {
            btnNow.isEnabled = false
            btnLater.isEnabled = false
            pbDownload.visibility = View.VISIBLE
            tvStatus.visibility = View.VISIBLE

            lifecycleScope.launch {
                val result = updateManager.downloadAndInstallApk(metadata) { progress ->
                    runOnUiThread {
                        pbDownload.progress = progress
                        tvStatus.text = "Downloading: $progress%"
                    }
                }
                result.onSuccess { apkFile ->
                    dialog.dismiss()
                    ApkInstaller.installApk(this@MainActivity, apkFile)
                }.onFailure { err ->
                    btnNow.isEnabled = true
                    btnLater.isEnabled = true
                    tvStatus.text = "Download failed: ${err.message}"
                }
            }
        }
        dialog.show()
    }

    private fun showWebhookConfigDialog() {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_webhook_config)

        val switchSync = dialog.findViewById<SwitchMaterial>(R.id.switchEnableWebhook)
        val etUrl = dialog.findViewById<TextInputEditText>(R.id.etWebhookUrl)
        val btnSave = dialog.findViewById<Button>(R.id.btnSaveWebhook)
        val btnCancel = dialog.findViewById<Button>(R.id.btnCancelWebhook)

        switchSync.isChecked = viewModel.aviatorEngine.webhookSyncManager.isSyncEnabled
        etUrl.setText(viewModel.aviatorEngine.webhookSyncManager.webhookUrl)

        btnCancel.setOnClickListener { dialog.dismiss() }
        btnSave.setOnClickListener {
            viewModel.aviatorEngine.webhookSyncManager.webhookUrl = etUrl.text?.toString()?.trim() ?: ""
            viewModel.aviatorEngine.webhookSyncManager.isSyncEnabled = switchSync.isChecked
            dialog.dismiss()
        }
        dialog.show()
    }

    override fun onPageLoadStarted(url: String) {
        viewModel.setWebConnectionStatus("CONNECTING")
        binding.webProgressBar.visibility = View.VISIBLE
    }

    override fun onPageLoadFinished(url: String) {
        viewModel.setWebConnectionStatus("CONNECTED")
        binding.webProgressBar.visibility = View.GONE
    }

    override fun onRendererCrashed() {
        viewModel.onDiagnosticsReceived("CRITICAL: WebView renderer crashed. Recreating WebView...")
        binding.webViewContainer.removeView(activeWebView)
        val replacement = WebView(this).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        binding.webViewContainer.addView(replacement, 0)
        activeWebView = replacement
        configureWebView(activeWebView)
        activeWebView.loadUrl(BuildConfig.TARGET_URL)
    }

    override fun onWebError(description: String) {
        viewModel.onDiagnosticsReceived("WebView Error: $description")
    }

    override fun onProgressChanged(progress: Int) {
        binding.webProgressBar.progress = progress
        if (progress >= 100) binding.webProgressBar.visibility = View.GONE
    }

    override fun onConsoleLog(level: String, message: String, sourceId: String, lineNumber: Int) {
        viewModel.onDiagnosticsReceived("[$level] $sourceId:$lineNumber - $message")
    }

    private fun showTargetMultiplierPicker() {
        val targets = arrayOf("1.50x", "1.80x", "2.00x", "2.50x", "3.00x", "5.00x", "10.00x", "20.00x")
        val values = doubleArrayOf(1.50, 1.80, 2.00, 2.50, 3.00, 5.00, 10.00, 20.00)
        AlertDialog.Builder(this)
            .setTitle("Target Survival Multiplier")
            .setItems(targets) { _, which ->
                viewModel.aviatorEngine.setTargetMultiplier(values[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showProbabilityDetailsDialog() {
        val aviator = viewModel.aviatorEngine
        val est = aviator.survivalEstimate.value
        val zones = aviator.zoneProbabilities.value
        val stats = aviator.empiricalStats.value
        val currentMult = aviator.currentMultiplier.value ?: 1.00

        val sb = StringBuilder()
        sb.append("Current Multiplier: ${"%.2f".format(currentMult)}x\n")
        if (est != null) {
            sb.append("Next Milestone: ${"%.2f".format(est.nextMilestone)}x (${est.milestoneSurvivalPct}%)\n")
            sb.append("Target: ${"%.2f".format(est.targetMultiplier)}x (${est.targetHitPct}%)\n")
            sb.append("Risk Tier: ${est.riskLevel.name}\n\n")
        }
        if (zones != null) {
            sb.append("Zone Distribution:\n")
            sb.append("- Safe (1.00x-2.00x): ${zones.safePct}%\n")
            sb.append("- Boost (2.01x-5.00x): ${zones.boostPct}%\n")
            sb.append("- Rocket (5.01x-20.00x): ${zones.rocketPct}%\n")
            sb.append("- Moonshot (20.01x+): ${zones.moonshotPct}%\n\n")
        }
        if (stats != null) {
            sb.append("Empirical Captured Rounds (${stats.sampleSize}):\n")
            sb.append("- Median: ${stats.medianMultiplier}x | Mean: ${stats.averageMultiplier}x\n")
        }
        AlertDialog.Builder(this)
            .setTitle("Aviator Probability Matrix")
            .setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .setNeutralButton("Change Target") { _, _ -> showTargetMultiplierPicker() }
            .show()
    }

    private fun showBetVolumeExposureDialog() {
        val telem = viewModel.aviatorEngine.betTelemetry.value ?: ServerReverseEngine.currentTelemetry
        val mult = viewModel.aviatorEngine.currentMultiplier.value ?: 1.00

        val sb = StringBuilder()
        sb.append("Round: ${telem.roundId} @ ${"%.2f".format(mult)}x\n\n")
        sb.append("Total Bets: ${telem.totalBetsCount}\n")
        sb.append("Wager Pool: ${"%.2f".format(telem.totalWagerPool)}\n")
        sb.append("Cashed Out: ${"%.2f".format(telem.cashedOutAmount)}\n")
        sb.append("In Flight: ${"%.2f".format(telem.activeWagerRemaining)}\n")
        val plSign = if (telem.casinoNetProfitLoss >= 0) "+" else "-"
        sb.append("Operator Margin: $plSign${"%.2f".format(abs(telem.casinoNetProfitLoss))}\n")

        if (telem.whaleBets.isNotEmpty()) {
            sb.append("\nLarge Active Bets:\n")
            for (w in telem.whaleBets.take(5)) {
                val state = if (w.isCashedOut) "Cashed @ ${w.cashedMultiplier}x" else "Active"
                sb.append("- ${w.userId}: ${"%.2f".format(w.amount)} ($state)\n")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Live Orderbook Telemetry")
            .setMessage(sb.toString())
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showProvablyFairDialog() {
        val view = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(6))
        }
        val capturedSeed = viewModel.aviatorEngine.protocolEngine.lastCapturedServerSeed ?: ""
        val capturedMult = viewModel.aviatorEngine.protocolEngine.lastCrashFinalMultiplier
            .takeIf { it > 1.0 } ?: (viewModel.aviatorEngine.currentMultiplier.value ?: 1.00)

        val etServerSeed = EditText(this).apply {
            hint = "Enter 64-char server seed from round audit"
            setText(capturedSeed)
            textSize = 12f
        }
        val etClientSeed = EditText(this).apply {
            hint = "Enter combined client seed"
            textSize = 12f
        }
        val etRecordedMul = EditText(this).apply {
            hint = "Recorded crash multiplier"
            setText("%.2f".format(capturedMult))
            textSize = 12f
        }

        view.addView(TextView(this).apply { text = "Server Seed:"; textSize = 11f })
        view.addView(etServerSeed)
        view.addView(TextView(this).apply { text = "Client Seed:"; textSize = 11f })
        view.addView(etClientSeed)
        view.addView(TextView(this).apply { text = "Recorded Multiplier:"; textSize = 11f })
        view.addView(etRecordedMul)

        AlertDialog.Builder(this)
            .setTitle("Provably Fair SHA-512 Verifier")
            .setView(view)
            .setPositiveButton("Verify") { _, _ ->
                val sSeed = etServerSeed.text.toString().trim()
                val cSeed = etClientSeed.text.toString().trim()
                if (sSeed.isEmpty() || cSeed.isEmpty()) {
                    Toast.makeText(this, "Enter both server and client seeds", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val recMul = etRecordedMul.text.toString().toDoubleOrNull() ?: 1.00
                val res = viewModel.aviatorEngine.verifyProvablyFair(sSeed, cSeed, recMul)
                val statusText = if (res.isValid) "VERIFIED MATCH" else "MISMATCH"
                val detailMsg = """
                    Status: $statusText
                    Calculated: ${res.calculatedMultiplier}x
                    Recorded: ${res.recordedMultiplier}x
                    Instant 1.00x: ${res.instantCrash}
                    HMAC-SHA512: ${res.hmacSha512Hex.take(24)}...
                """.trimIndent()
                AlertDialog.Builder(this)
                    .setTitle("Audit Result")
                    .setMessage(detailMsg)
                    .setPositiveButton("OK", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAiConfigDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_ai_config, null)
        val rbOpenAi = dialogView.findViewById<RadioButton>(R.id.rbProviderOpenAi)
        val rbGemini = dialogView.findViewById<RadioButton>(R.id.rbProviderGemini)
        val tilKey = dialogView.findViewById<TextInputLayout>(R.id.tilAiApiKey)
        val etKey = dialogView.findViewById<TextInputEditText>(R.id.etAiApiKey)
        val tvTestResult = dialogView.findViewById<TextView>(R.id.tvAiTestResult)
        val btnTest = dialogView.findViewById<Button>(R.id.btnAiTestConnection)
        val btnLocal = dialogView.findViewById<Button>(R.id.btnAiUseLocalMode)
        val btnSave = dialogView.findViewById<Button>(R.id.btnAiSave)
        val switchCadenceAlert = dialogView.findViewById<SwitchMaterial>(R.id.switchCadenceAlert)

        switchCadenceAlert.isChecked = viewModel.aviatorEngine.cadenceAlertEnabled.value ?: true
        switchCadenceAlert.setOnCheckedChangeListener { _, isChecked ->
            viewModel.aviatorEngine.setCadenceAlertEnabled(isChecked)
        }

        val currentProvider = viewModel.colourEngine.aiProvider.value ?: AiConsensusEngine.AiProvider.OPENAI
        if (currentProvider == AiConsensusEngine.AiProvider.OPENAI) {
            rbOpenAi.isChecked = true
            tilKey.hint = "OpenAI API Key (sk-...)"
        } else {
            rbGemini.isChecked = true
            tilKey.hint = "Gemini API Key (aistudio.google.com)"
        }
        etKey.setText(viewModel.colourEngine.aiApiKey.value ?: "")

        rbOpenAi.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                tilKey.hint = "OpenAI API Key (sk-...)"
                tvTestResult.visibility = View.GONE
            }
        }
        rbGemini.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                tilKey.hint = "Gemini API Key (aistudio.google.com)"
                tvTestResult.visibility = View.GONE
            }
        }

        val dialog = AlertDialog.Builder(this).setView(dialogView).create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        btnTest.setOnClickListener {
            val key = etKey.text?.toString()?.trim() ?: ""
            if (key.isBlank()) {
                tvTestResult.visibility = View.VISIBLE
                tvTestResult.text = "Please enter an API Key first."
                tvTestResult.setTextColor(ContextCompat.getColor(this, R.color.accent_rose))
                return@setOnClickListener
            }
            val provider = if (rbOpenAi.isChecked) AiConsensusEngine.AiProvider.OPENAI else AiConsensusEngine.AiProvider.GEMINI
            tvTestResult.visibility = View.VISIBLE
            tvTestResult.text = "Testing ${provider.displayName}..."
            tvTestResult.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))

            lifecycleScope.launch(Dispatchers.IO) {
                val (success, msg) = AiConsensusEngine.testConnection(provider, key)
                withContext(Dispatchers.Main) {
                    tvTestResult.text = msg
                    tvTestResult.setTextColor(
                        ContextCompat.getColor(
                            this@MainActivity,
                            if (success) R.color.accent_emerald else R.color.accent_rose
                        )
                    )
                }
            }
        }

        btnLocal.setOnClickListener {
            viewModel.colourEngine.saveAiConfig(AiConsensusEngine.AiProvider.OPENAI, "")
            dialog.dismiss()
        }

        btnSave.setOnClickListener {
            val key = etKey.text?.toString()?.trim() ?: ""
            val provider = if (rbOpenAi.isChecked) AiConsensusEngine.AiProvider.OPENAI else AiConsensusEngine.AiProvider.GEMINI
            viewModel.colourEngine.saveAiConfig(provider, key)
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}
