package com.pilot.bot

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import java.io.File

class MainActivity : Activity() {
    companion object {
        const val APP_BRAND_NAME = "Tae ni Tmaryz"
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val flowClock = NeonFlowClock()
    private var currentTab = 0 // 0 = Home, 1 = Config, 2 = Logs
    private var isPopulatingFields = false
    private var safeMode = false
    private var isOnboardingActive = false

    private lateinit var rootLayout: AuroraRootLayout
    private lateinit var normalHudContainer: LinearLayout
    private lateinit var blackConsoleContainer: LinearLayout
    private lateinit var blackHeaderStatsTv: TextView
    private lateinit var blackCardsContainer: LinearLayout
    private lateinit var blackLogScrollView: ScrollView
    private lateinit var blackEventLogTv: TextView
    private lateinit var stopAutoRejoinBigBtn: NeonActionButton
    private lateinit var pauseAutoRejoinBigBtn: NeonActionButton

    private lateinit var rejoinPowerBtn: NeonActionButton
    private lateinit var statusPill: TextView
    private lateinit var cloudBadge: TextView
    private lateinit var arcGauge: TelemetryArcView
    private lateinit var chipBotTv: TextView
    private lateinit var chipWebhookTv: TextView
    private lateinit var chipAutoSsTv: TextView
    private lateinit var accountsCountBadge: TextView
    private lateinit var slotMatrixContainer: LinearLayout
    private lateinit var telemetryText: TextView

    // Floating bottom navigation dock items
    private lateinit var navHomeTab: LinearLayout
    private lateinit var navConfigTab: LinearLayout
    private lateinit var navLogsTab: LinearLayout
    private lateinit var navHomeIcon: TextView
    private lateinit var navConfigIcon: TextView
    private lateinit var navLogsIcon: TextView
    private lateinit var navHomeLabel: TextView
    private lateinit var navConfigLabel: TextView
    private lateinit var navLogsLabel: TextView

    private lateinit var fleetPane: ScrollView
    private lateinit var configPane: ScrollView
    private lateinit var consolePane: ScrollView

    // Identity, Hub, Role Lock & Sync Code inputs
    private lateinit var syncCodeInput: EditText
    private lateinit var hubUrlInput: EditText
    private lateinit var hubSecretInput: EditText
    private lateinit var allowedIdsInput: EditText
    private lateinit var cloudInput: EditText
    private lateinit var updateUrlInput: EditText
    private lateinit var autoStartBotSwitch: Switch

    // Webhook & 5-Min Auto Screenshot inputs
    private lateinit var webhookUrlInput: EditText
    private lateinit var autoSs5MinSwitch: Switch

    // Rejoiner & Delta Key inputs
    private lateinit var autoRejoinSwitch: Switch
    private lateinit var gameSpinner: Spinner
    private lateinit var placeIdInput: EditText
    private lateinit var vipInput: EditText
    private lateinit var accountTargetsInput: EditText
    private lateinit var antiAfkSwitch: Switch
    private lateinit var fpsSwitch: Switch
    private lateinit var render3dSwitch: Switch
    private lateinit var keyPathInput: EditText
    private lateinit var deltaSwitch: Switch
    private lateinit var deltaUrlInput: EditText

    // Render / state caches (zero per-tick allocations)
    private var lastBotPillState = -1
    private var lastRjBtnState = -1
    private var lastPauseBtnState = -1
    private var lastChipSig = ""
    private var lastNormalLogText = ""
    private var lastBlackLogText = ""
    private var lastBlackCardsSig = ""
    private var lastNormalMatrixSig = ""
    private var cachedRjEnabled = false

    private val autoConnectRunnable = Runnable {
        if (isPopulatingFields) return@Runnable
        saveFieldsSilent()
        ensureBotAutoConnected(requestOverlay = false)
    }

    private val refreshTick = object : Runnable {
        override fun run() {
            val rjActive = Rejoiner.isRunning()
            // Never burn GPU rendering animated aurora shaders underneath 4 live Roblox clones!
            if (rjActive) {
                flowClock.stop()
            }
            runCatching {
                PilotCore.touchHeartbeat()
                syncPowerButton()
                refreshTelemetry()
            }
            uiHandler.postDelayed(this, if (rjActive) 2500L else 1200L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashGuard.install(this)
        val deepBg = Color.parseColor("#070B16")
        window.setBackgroundDrawable(ColorDrawable(deepBg))
        window.statusBarColor = deepBg
        window.navigationBarColor = deepBg
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val lastCrash = CrashGuard.consumeLastCrash(this)
        flowClock.safeRenderMode = CrashGuard.shouldUseSafeRenderMode(this)

        if (!PilotCore.isCloudNameConfirmed(this)) {
            val gateOk = runCatching {
                PilotCore.touchHeartbeat()
                showFirstLaunchNameGate(lastCrash)
            }
            if (gateOk.isFailure) {
                CrashGuard.markUiRenderHealthy(this)
                showSafeModeScreen(gateOk.exceptionOrNull(), lastCrash)
                return
            }
            flowClock.start()
            return
        }

        launchFullAppHud(lastCrash)
    }

    private fun showFirstLaunchNameGate(lastCrash: String) {
        isOnboardingActive = true
        flowClock.clear()
        val gateRoot = AuroraRootLayout(this, flowClock)
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val centerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(22), dp(28), dp(22), dp(28))
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = neonCardBg(
                fillHex = "#E40C1426",
                sweepColors = CyberPalettes.AURORA,
                radiusDp = 24,
                strokeDp = 1.8f,
                withGlow = true
            )
            setPadding(dp(22), dp(24), dp(22), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        card.addView(GradientShimmerTextView(this, flowClock).apply {
            text = APP_BRAND_NAME
            textSize = 26f
            letterSpacing = -0.02f
            gravity = Gravity.CENTER
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        })
        card.addView(TextView(this).apply {
            text = "FIRST-TIME DEVICE SETUP  ·  ${PilotCore.APP_VERSION}"
            textSize = 10.5f
            letterSpacing = 0.10f
            gravity = Gravity.CENTER
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, dp(4), 0, dp(16))
        })
        card.addView(TextView(this).apply {
            text = "Enter a unique Device Name for this cloud phone (e.g. Device 13, Ugphone 9).\n\nApplying a Sync Code later will NEVER change this name."
            textSize = 13f
            setLineSpacing(dpf(2.5f), 1f)
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, dp(14))
        })

        val nameInput = makeInput("e.g. Device 13").apply {
            textSize = 15f
            setPadding(dp(14), dp(14), dp(14), dp(14))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        card.addView(nameInput)

        val submitAction = {
            val entered = nameInput.text.toString().trim()
            if (entered.isEmpty()) {
                toast("Please enter a Device Name first")
            } else {
                PilotCore.setCloudName(this@MainActivity, entered)
                isOnboardingActive = false
                launchFullAppHud(lastCrash)
            }
        }

        nameInput.setOnEditorActionListener { _, actionId, event ->
            val isEnter = actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO ||
                (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isEnter) {
                submitAction()
                true
            } else false
        }

        val enterBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(
                Color.parseColor("#0284C7"),
                Color.parseColor("#4F46E5"),
                Color.parseColor("#9333EA")
            ),
            borderColors = CyberPalettes.AURORA,
            cornerRadiusPx = dp(16).toFloat(),
            animateFlow = true
        ).apply {
            text = "ENTER  →"
            textSize = 15f
            letterSpacing = 0.05f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply { topMargin = dp(16) }
            setOnClickListener { submitAction() }
        }
        card.addView(enterBtn)

        centerBox.addView(card)
        scroll.addView(centerBox)
        gateRoot.addView(scroll)
        setContentView(gateRoot)
        CrashGuard.markUiRenderHealthy(this)
    }

    private fun launchFullAppHud(lastCrash: String) {
        val uiOk = runCatching {
            PilotCore.touchHeartbeat()
            cachedRjEnabled = Rejoiner.loadConfig(this).enabled
            buildHud()
            loadFieldsFromPrefs()
        }
        if (uiOk.isFailure) {
            CrashGuard.markUiRenderHealthy(this)
            showSafeModeScreen(uiOk.exceptionOrNull(), lastCrash)
            return
        }

        if (flowClock.safeRenderMode) {
            PilotCore.log("[UI] Safe Render Mode enabled (compatibility mode for your GPU)")
        }

        // If this app was ALREADY opened/configured before (NOT first-time setup!) and was NOT
        // explicitly stopped via STOP ALL, auto-start Auto-Rejoiner automatically!
        if (!isOnboardingActive && PilotCore.isCloudNameConfirmed(this) && !PilotCore.isExplicitlyStopped(this)) {
            val curCfg = Rejoiner.loadConfig(this)
            if (!curCfg.enabled) {
                Rejoiner.saveConfig(this, curCfg.copy(enabled = true))
            }
            cachedRjEnabled = true
            PilotCore.setRejoinArmedOnDisk(true)
            PilotCore.startService(this, PilotService.ACTION_START_REJOIN)
            Thread {
                runCatching {
                    if (!Rejoiner.isRunning()) Rejoiner.start(this@MainActivity)
                }
            }.apply { isDaemon = true; start() }
            syncPowerButton()
        }

        // Clear the RenderThread boot-guard once frames render cleanly for 3.5s
        rootLayout.post {
            uiHandler.postDelayed({ CrashGuard.markUiRenderHealthy(this) }, 3500L)
        }

        if (lastCrash.isNotBlank()) {
            PilotCore.log("[CRASH-REPORT] Previous crash:\n" + lastCrash.take(1500))
            showCrashReportDialog("", lastCrash)
        }
        CrashGuard.inspectLastExitAsync(this) { exitReport ->
            PilotCore.log("[EXIT-REPORT] " + exitReport.take(2500))
            uiHandler.post {
                if (!isFinishing && !isDestroyed && !safeMode && lastCrash.isBlank()) {
                    showCrashReportDialog(exitReport, "")
                }
            }
        }

        // Seed shared disk config off the UI thread so startup never stutters
        Thread {
            val seeded = runCatching { PilotCore.tryAutoSeedFromDisk(this) }.getOrDefault(false)
            uiHandler.post {
                if (isFinishing || isDestroyed || safeMode || isOnboardingActive) return@post
                runCatching {
                    if (seeded) loadFieldsFromPrefs()
                    ensureBotAutoConnected(requestOverlay = true)
                    syncPowerButton()
                }
            }
        }.apply { isDaemon = true; start() }

        flowClock.start()
        uiHandler.removeCallbacks(refreshTick)
        uiHandler.post(refreshTick)
    }

    private fun ensureBotAutoConnected(requestOverlay: Boolean = false) {
        if (PilotCore.hasBotConnectionConfig(this)) {
            PilotCore.setShouldAutoStart(this, true)
            if (::autoStartBotSwitch.isInitialized && !autoStartBotSwitch.isChecked) {
                isPopulatingFields = true
                autoStartBotSwitch.isChecked = true
                isPopulatingFields = false
            }
            if (!PilotCore.isRunning) {
                Thread {
                    val rootOk = runCatching { PilotCore.autoGrantRootAndPerms(this) }.getOrDefault(false)
                    if (requestOverlay && !rootOk && !Settings.canDrawOverlays(this)) {
                        uiHandler.post {
                            if (!isFinishing && !isDestroyed && !Settings.canDrawOverlays(this)) {
                                runCatching {
                                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
                PilotCore.startService(this)
            } else {
                if (!PilotCore.isAnyBotOnline) {
                    PilotCore.startService(this, PilotService.ACTION_RECONNECT_BOT)
                }
                if (requestOverlay && !Settings.canDrawOverlays(this)) {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    }
                }
            }
        }
        syncPowerButton()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (safeMode || isOnboardingActive) return
        resetRenderCaches()
        if (::rootLayout.isInitialized) {
            rootLayout.invalidate()
        }
        syncPowerButton()
    }

    private var lastResumeRescanMs: Long = 0L

    override fun onResume() {
        super.onResume()
        if (safeMode) return
        if (isOnboardingActive) {
            flowClock.start()
            return
        }
        runCatching {
            PilotCore.touchHeartbeat()
            DeltaKeyWatcher.attach(this)
            cachedRjEnabled = Rejoiner.loadConfig(this).enabled
            ensureBotAutoConnected(requestOverlay = false)
            syncPowerButton()
            flowClock.start()
            if (::rootLayout.isInitialized) {
                rootLayout.invalidate()
            }
            // If any slot currently shows LOGGED OUT / EMPTY (e.g. user just logged into Roblox 1),
            // re-check it off the UI thread so the badge flips back to active immediately!
            val nowMs = System.currentTimeMillis()
            val hasInactiveSlot = Rejoiner.slots.values.any {
                it.status == "LOGGED_OUT" || it.status == "REVOKED" || it.status == "EMPTY" || it.username.isBlank()
            }
            if ((hasInactiveSlot || Rejoiner.slots.isEmpty()) && (nowMs - lastResumeRescanMs) >= 5_000L) {
                lastResumeRescanMs = nowMs
                Thread {
                    runCatching {
                        PilotCore.scanRbx(this@MainActivity, fastCheck = false)
                        uiHandler.post {
                            if (!isFinishing && !isDestroyed && !safeMode) {
                                resetRenderCaches()
                                refreshTelemetry()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }
    }

    private fun showCrashReportDialog(exitInfo: String, crashTrace: String) {
        val body = buildString {
            if (exitInfo.isNotBlank()) append(exitInfo.take(2500)).append("\n\n")
            if (crashTrace.isNotBlank()) append(crashTrace.take(2500))
        }.trim()
        if (body.isEmpty()) return
        runCatching {
            android.app.AlertDialog.Builder(this)
                .setTitle("Why the app closed last time")
                .setMessage(body)
                .setPositiveButton("Copy") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("PilotCrash", body))
                    toast("Copied — send it to the developer")
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun showSafeModeScreen(err: Throwable?, lastCrash: String) {
        safeMode = true
        runCatching { flowClock.clear() }
        val trace = err?.let {
            val sw = java.io.StringWriter()
            it.printStackTrace(java.io.PrintWriter(sw))
            sw.toString()
        }.orEmpty()
        val report = buildString {
            append("Tae ni Tmaryz — Safe Mode\n\n")
            append("The UI failed to load, but the bot service keeps running.\n")
            append("Send a screenshot of this to the developer.\n\n")
            if (trace.isNotBlank()) append("UI ERROR:\n").append(trace.take(3000)).append("\n\n")
            if (lastCrash.isNotBlank()) append("PREVIOUS CRASH:\n").append(lastCrash.take(3000))
        }
        val tv = TextView(this).apply {
            text = report
            textSize = 11f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#FCA5A5"))
            setPadding(dp(16), dp(24), dp(16), dp(24))
            setTextIsSelectable(true)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#070B16"))
            addView(tv)
        })
        runCatching {
            val tok = PilotCore.getToken(this)
            if (tok.length >= 30 && !PilotCore.isRunning) PilotCore.startService(this)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (safeMode) return
        if (!hasFocus || Rejoiner.isRunning()) {
            flowClock.stop()
        } else if (!isOnboardingActive) {
            flowClock.start()
        }
    }

    override fun onPause() {
        CrashGuard.markUiRenderHealthy(this)
        flowClock.stop()
        super.onPause()
    }

    override fun onStop() {
        flowClock.stop()
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (safeMode || isOnboardingActive) return
        runCatching {
            saveFieldsSilent()
            resetRenderCaches()
            buildHud()
            loadFieldsFromPrefs()
            flowClock.start()
        }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(autoConnectRunnable)
        uiHandler.removeCallbacks(refreshTick)
        flowClock.clear()
        super.onDestroy()
    }

    private fun resetRenderCaches() {
        lastBotPillState = -1
        lastRjBtnState = -1
        lastPauseBtnState = -1
        lastChipSig = ""
        lastNormalLogText = ""
        lastBlackLogText = ""
        lastBlackCardsSig = ""
        lastNormalMatrixSig = ""
    }

    private fun readRamPercentFast(): Float {
        return runCatching {
            var memTotal = 0L
            var memAvail = 0L
            File("/proc/meminfo").useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("MemTotal:")) {
                        memTotal = line.replace(Regex("[^0-9]"), "").toLongOrNull() ?: 0L
                    } else if (line.startsWith("MemAvailable:")) {
                        memAvail = line.replace(Regex("[^0-9]"), "").toLongOrNull() ?: 0L
                    }
                    if (memTotal > 0L && memAvail > 0L) break
                }
            }
            if (memTotal > 0L) {
                (((memTotal - memAvail).coerceAtLeast(0L)) * 100f / memTotal.toFloat())
            } else 0f
        }.getOrDefault(0f)
    }

    private fun buildHud() {
        flowClock.clear()
        resetRenderCaches()

        rootLayout = AuroraRootLayout(this, flowClock)

        // Main HUD shell: Open Header -> Flowing Horizon Bar -> Content -> Floating Bottom Dock
        normalHudContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Open, borderless editorial top header (Phantom / Nothing OS aesthetic)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
        }
        val brandCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = GradientShimmerTextView(this, flowClock).apply {
            text = APP_BRAND_NAME
            textSize = 23f
            letterSpacing = -0.02f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        cloudBadge = TextView(this).apply {
            text = "${PilotCore.getCloud(this@MainActivity)}  ·  ${PilotCore.APP_VERSION}"
            textSize = 11.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(2), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        brandCol.addView(titleTv)
        brandCol.addView(cloudBadge)

        statusPill = TextView(this).apply {
            textSize = 10.5f
            letterSpacing = 0.04f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            gravity = Gravity.CENTER
        }
        topBar.addView(brandCol)
        topBar.addView(statusPill)
        normalHudContainer.addView(topBar)

        // Ultra-sleek flowing RGB aurora horizon line
        normalHudContainer.addView(NeonRibbonView(this, flowClock).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)).apply {
                leftMargin = dp(18)
                rightMargin = dp(18)
                bottomMargin = dp(6)
            }
        })

        // Scrollable tab content container
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        fleetPane = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(16), dp(8), dp(16), dp(16))
            addView(buildHomeTab())
        }
        configPane = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(16), dp(8), dp(16), dp(16))
            addView(buildConfigTab())
        }
        consolePane = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(16), dp(8), dp(16), dp(16))
            addView(buildLogsTab())
        }

        frame.addView(fleetPane)
        frame.addView(configPane)
        frame.addView(consolePane)
        normalHudContainer.addView(frame)

        // Floating Bottom Navigation Dock (thumb-zone capsule)
        val dockOuter = FrameLayout(this).apply {
            setPadding(dp(16), dp(4), dp(16), dp(12))
        }
        val dockCapsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidCardBg("#EB0C1324", "#243454", radiusDp = 24, strokeDp = 1f)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val homePair = makeBottomNavItem("⚡", "Home") { switchTab(0) }
        navHomeTab = homePair.first
        navHomeIcon = homePair.second.first
        navHomeLabel = homePair.second.second

        val cfgPair = makeBottomNavItem("⚙", "Config") { switchTab(1) }
        navConfigTab = cfgPair.first
        navConfigIcon = cfgPair.second.first
        navConfigLabel = cfgPair.second.second

        val logsPair = makeBottomNavItem("▸_", "Logs") { switchTab(2) }
        navLogsTab = logsPair.first
        navLogsIcon = logsPair.second.first
        navLogsLabel = logsPair.second.second

        dockCapsule.addView(navHomeTab)
        dockCapsule.addView(navConfigTab)
        dockCapsule.addView(navLogsTab)
        dockOuter.addView(dockCapsule)
        normalHudContainer.addView(dockOuter)

        blackConsoleContainer = buildBlackRejoinerConsoleView()

        rootLayout.addView(normalHudContainer)
        rootLayout.addView(blackConsoleContainer)

        setContentView(rootLayout)
        switchTab(currentTab)
        syncPowerButton()
    }

    private fun makeBottomNavItem(
        icon: String,
        label: String,
        onClick: () -> Unit
    ): Pair<LinearLayout, Pair<TextView, TextView>> {
        val iconTv = TextView(this).apply {
            text = icon
            textSize = 15f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        val labelTv = TextView(this).apply {
            text = label
            textSize = 10.5f
            letterSpacing = 0.02f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(1), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            addView(iconTv)
            addView(labelTv)
            setOnClickListener { onClick() }
        }
        return box to (iconTv to labelTv)
    }

    private fun buildHomeTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Hero Telemetry Card (single flowing aurora-bordered centerpiece)
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = neonCardBg(
                fillHex = "#D40D1528",
                sweepColors = CyberPalettes.AURORA,
                radiusDp = 22,
                strokeDp = 1.6f,
                withGlow = true
            )
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val heroTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heroTop.addView(TextView(this).apply {
            text = "SYSTEM TELEMETRY"
            textSize = 10.5f
            letterSpacing = 0.10f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        heroTop.addView(TextView(this).apply {
            text = "LIVE"
            textSize = 9.5f
            letterSpacing = 0.08f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            background = solidCardBg("#0B2438", "#1E4B6E", radiusDp = 12, strokeDp = 1f)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        })
        heroCard.addView(heroTop)

        arcGauge = TelemetryArcView(this, flowClock).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(124)).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
        }
        heroCard.addView(arcGauge)

        // Sleek 3-chip live status strip inside the Hero Card
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        chipBotTv = makeStatusChip("Bot: Idle", rightMarginDp = 6)
        chipWebhookTv = makeStatusChip("Webhook: Off", rightMarginDp = 6)
        chipAutoSsTv = makeStatusChip("5m SS: Off", rightMarginDp = 0)
        chipRow.addView(chipBotTv)
        chipRow.addView(chipWebhookTv)
        chipRow.addView(chipAutoSsTv)
        heroCard.addView(chipRow)
        col.addView(heroCard)

        // Single prominent Start Auto-Rejoin CTA button (exact user spec: ONLY 1 button here)
        rejoinPowerBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(
                Color.parseColor("#0284C7"),
                Color.parseColor("#4F46E5"),
                Color.parseColor("#9333EA")
            ),
            borderColors = CyberPalettes.AURORA,
            cornerRadiusPx = dp(18).toFloat(),
            animateFlow = true
        ).apply {
            text = "▶   START AUTO-REJOIN"
            textSize = 15f
            letterSpacing = 0.04f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(58)
            ).apply { bottomMargin = dp(18) }
            setOnClickListener { handleStartStopAutoRejoinClick() }
        }
        col.addView(rejoinPowerBtn)

        // Accounts section header directly on canvas (no outer wrapper box)
        val secRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(10))
        }
        secRow.addView(TextView(this).apply {
            text = "ROBLOX CLONES"
            textSize = 11f
            letterSpacing = 0.10f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        accountsCountBadge = TextView(this).apply {
            text = "0 slots"
            textSize = 10.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#CBD5E1"))
            background = solidCardBg("#111A2E", "#233352", radiusDp = 12, strokeDp = 1f)
            setPadding(dp(9), dp(3), dp(9), dp(3))
        }
        secRow.addView(accountsCountBadge)
        col.addView(secRow)

        slotMatrixContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(slotMatrixContainer)

        return col
    }

    private fun handleStartStopAutoRejoinClick() {
        saveFieldsSilent()
        val curCfg = Rejoiner.loadConfig(this)
        if (Rejoiner.isRunning() || curCfg.enabled) {
            PilotCore.setExplicitlyStopped(this, true)
            PilotCore.setRejoinArmedOnDisk(false)
            Rejoiner.stop()
            cachedRjEnabled = false
            isPopulatingFields = true
            autoRejoinSwitch.isChecked = false
            isPopulatingFields = false
            syncPowerButton()
            toast("Auto-Rejoin stopped — closing all clones...")
            Thread {
                Rejoiner.saveConfig(this, curCfg.copy(enabled = false))
                SuShell.forceReset()
                val killed = Rejoiner.killAllRobloxInstances()
                PilotCore.log("[REJOINER] STOP ALL closed $killed Roblox clone(s)")
            }.apply { isDaemon = true; start() }
        } else {
            // Auto-Rejoiner runs independently even if Bot-Hosting Hub is offline or unconfigured!
            PilotCore.setExplicitlyStopped(this, false)
            PilotCore.setRejoinArmedOnDisk(true)
            cachedRjEnabled = true
            Rejoiner.saveConfig(this, Rejoiner.loadConfig(this).copy(enabled = true))
            isPopulatingFields = true
            autoRejoinSwitch.isChecked = true
            isPopulatingFields = false
            if (PilotCore.hasBotConnectionConfig(this)) {
                ensureBotAutoConnected(requestOverlay = true)
            }
            PilotCore.startService(this, PilotService.ACTION_START_REJOIN)
            // Also trigger Rejoiner immediately without waiting for Hub connection
            Thread {
                runCatching {
                    if (!Rejoiner.isRunning()) Rejoiner.start(this@MainActivity)
                }
            }.apply { isDaemon = true; start() }
            toast("Starting Auto-Rejoin...")
            syncPowerButton()
        }
    }

    private fun buildConfigTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Section 1: Quick Sync Code
        col.addView(makeSectionHeader("QUICK SYNC"))
        val syncCard = makeGlassGroupCard()
        syncCodeInput = makeInput("Paste Sync Code (loads config only)")
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        codeRow.addView(makeActionPill("Apply Code", "#0F3D2E", "#22C55E", rightMarginDp = 8) {
            val code = syncCodeInput.text.toString().trim()
            if (code.isEmpty()) {
                toast("Paste a sync code first")
            } else {
                Thread {
                    val (ok, _) = PilotCore.applyCode(this, code, startSvc = true, forceStartRejoiner = false)
                    uiHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        if (ok) {
                            loadFieldsFromPrefs()
                            cachedRjEnabled = false
                            isPopulatingFields = true
                            autoRejoinSwitch.isChecked = false
                            isPopulatingFields = false
                            ensureBotAutoConnected(requestOverlay = true)
                            syncPowerButton()
                            toast("Config applied! Tap Start Auto-Rejoin on Home when ready.")
                        } else {
                            toast("Invalid sync code")
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        })
        codeRow.addView(makeActionPill("Copy Code", "#162038", "#64748B", rightMarginDp = 0) {
            saveFieldsSilent()
            val code = PilotCore.makeCode(this, autoRoot = true)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("PilotSync", code))
            toast("Full config sync code copied!")
        })
        syncCard.addView(syncCodeInput)
        syncCard.addView(codeRow)
        col.addView(syncCard)

        // Section 2: Central Bot-Hosting Hub & Role Security
        col.addView(makeSectionHeader("BOT-HOSTING HUB & ROLE SECURITY"))
        val botCard = makeGlassGroupCard()
        botCard.addView(makeFieldLabel("Central Bot Hub URL (No Token Needed)"))
        hubUrlInput = makeInput(PilotCore.DEFAULT_HUB_URL)
        botCard.addView(hubUrlInput)

        botCard.addView(makeFieldLabel("Hub Secret"))
        hubSecretInput = makeInput(PilotCore.DEFAULT_HUB_SECRET, password = true)
        botCard.addView(hubSecretInput)

        botCard.addView(makeFieldLabel("Allowed Role IDs (Server Only · Blocks DMs)"))
        allowedIdsInput = makeInput("Role IDs, comma-separated")
        botCard.addView(allowedIdsInput)

        botCard.addView(makeFieldLabel("Device Name"))
        val nameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        cloudInput = makeInput("e.g. Cloud Phone 30").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        val applyNameBtn = Button(this).apply {
            text = "Rename"
            isAllCaps = false
            textSize = 12f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            background = solidCardBg("#0C2840", "#1E5B88", radiusDp = 12, strokeDp = 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minHeight = 0
            minWidth = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener {
                val newName = cloudInput.text.toString().trim()
                if (newName.isEmpty()) {
                    toast("Enter a Device Name first")
                } else {
                    PilotCore.setCloudName(this@MainActivity, newName)
                    saveFieldsSilent()
                    cloudBadge.text = "${PilotCore.getCloud(this@MainActivity)}  ·  ${PilotCore.APP_VERSION}"
                    PilotCore.log("[RENAME] Device renamed to $newName")
                    PilotCore.onHandlerIdentityChanged?.invoke()
                    toast("Device renamed to $newName")
                }
            }
        }
        nameRow.addView(cloudInput)
        nameRow.addView(applyNameBtn)
        botCard.addView(nameRow)

        botCard.addView(makeFieldLabel("OTA APK Update URL (Optional)"))
        updateUrlInput = makeInput("Google Drive APK link")
        botCard.addView(updateUrlInput)

        botCard.addView(makeDivider())
        autoStartBotSwitch = makeSwitch("Auto-Start Bot on Boot & Restart")
        botCard.addView(autoStartBotSwitch)
        col.addView(botCard)

        // Section 3: Auto-Rejoin Engine
        col.addView(makeSectionHeader("AUTO-REJOIN ENGINE"))
        val rjCard = makeGlassGroupCard()
        autoRejoinSwitch = makeSwitch("Auto-Rejoin Watchdog Active")
        rjCard.addView(autoRejoinSwitch)
        rjCard.addView(makeDivider())

        rjCard.addView(makeFieldLabel("Game Preset"))
        gameSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                Rejoiner.FAMOUS_GAMES.map { "${it.name}${if (it.placeId.isNotEmpty() && it.placeId != "CUSTOM") " (${it.placeId})" else ""}" }
            )
            background = solidCardBg("#080D1B", "#233454", radiusDp = 12, strokeDp = 1f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (isPopulatingFields || !::placeIdInput.isInitialized) return
                    val g = Rejoiner.FAMOUS_GAMES.getOrNull(pos) ?: return
                    if (g.placeId != "CUSTOM") placeIdInput.setText(g.placeId)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        rjCard.addView(gameSpinner)

        rjCard.addView(makeFieldLabel("Place ID"))
        placeIdInput = makeInput("Blank = auto last game")
        rjCard.addView(placeIdInput)

        rjCard.addView(makeFieldLabel("Private Server Links"))
        vipInput = makeInput("Comma-separated VIP URLs")
        rjCard.addView(vipInput)

        rjCard.addView(makeFieldLabel("Per-Account Place ID / Game (1 per line: user=placeId)"))
        accountTargetsInput = makeInput("e.g.\nchokis_mingming=8304191830\nmyalt=Anime Pixel Legends").apply {
            isSingleLine = false
            minLines = 2
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        rjCard.addView(accountTargetsInput)

        rjCard.addView(makeDivider())
        antiAfkSwitch = makeSwitch("Anti-AFK (Prevents 20-Min Idle Kick)")
        fpsSwitch = makeSwitch("FPS Boost & Optimization")
        render3dSwitch = makeSwitch("3D Render Off (auto-ON for screenshots)")
        rjCard.addView(antiAfkSwitch)
        rjCard.addView(fpsSwitch)
        rjCard.addView(render3dSwitch)
        col.addView(rjCard)

        // Section 4: Webhook & Delta Key Alerts
        col.addView(makeSectionHeader("WEBHOOK (/PILOT_SETUP) & DELTA ALERTS"))
        val hookCard = makeGlassGroupCard()
        hookCard.addView(makeFieldLabel("Discord Webhook URL"))
        webhookUrlInput = makeInput("Auto-set via /pilot_setup or paste manually")
        hookCard.addView(webhookUrlInput)

        hookCard.addView(makeDivider())
        autoSs5MinSwitch = makeSwitch("Auto Whole-Device Screenshot (Every 5m)")
        deltaSwitch = makeSwitch("Send Delta Key Link Alert to Webhook")
        hookCard.addView(autoSs5MinSwitch)
        hookCard.addView(deltaSwitch)
        hookCard.addView(makeDivider())

        hookCard.addView(makeFieldLabel("Nousigi Key Path (Optional)"))
        keyPathInput = makeInput("Auto-detected if blank")
        hookCard.addView(keyPathInput)

        hookCard.addView(makeFieldLabel("Last Captured Delta Link"))
        deltaUrlInput = makeInput("Populated automatically when Delta asks")
        hookCard.addView(deltaUrlInput)
        col.addView(hookCard)

        // Primary Save CTA at bottom of Config
        val saveBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(
                Color.parseColor("#0284C7"),
                Color.parseColor("#0EA5E9"),
                Color.parseColor("#10B981")
            ),
            borderColors = CyberPalettes.EMERALD_CYAN,
            cornerRadiusPx = dp(16).toFloat(),
            animateFlow = true
        ).apply {
            text = "Save & Sync Settings"
            textSize = 14.5f
            letterSpacing = 0.02f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(10)
            }
            setOnClickListener {
                saveFieldsSilent()
                ensureBotAutoConnected(requestOverlay = false)
                if (PilotCore.isRunning && PilotCore.hasBotConnectionConfig(this@MainActivity)) {
                    PilotCore.startService(this@MainActivity, PilotService.ACTION_RECONNECT_BOT)
                }
                cloudBadge.text = "${PilotCore.getCloud(this@MainActivity)}  ·  ${PilotCore.APP_VERSION}"
                PilotCore.onHandlerIdentityChanged?.invoke()
                toast("All settings saved & synced!")
            }
        }
        col.addView(saveBtn)

        return col
    }

    private fun buildLogsTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(10))
        }
        topRow.addView(TextView(this).apply {
            text = "LIVE SYSTEM LOGS"
            textSize = 11f
            letterSpacing = 0.10f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        val clearBtn = TextView(this).apply {
            text = "Clear"
            textSize = 11.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            background = solidCardBg("#0D2137", "#1F486E", radiusDp = 14, strokeDp = 1f)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            setOnClickListener {
                PilotCore.clearLogs()
                lastNormalLogText = ""
                telemetryText.text = "Logs cleared. Listening for events..."
            }
        }
        topRow.addView(clearBtn)
        col.addView(topRow)

        val terminalCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidCardBg("#E6060A14", "#1B2A46", radiusDp = 18, strokeDp = 1f)
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        telemetryText = TextView(this).apply {
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#A7F3D0"))
            setLineSpacing(dpf(2.5f), 1f)
            text = "Waiting for events..."
        }
        terminalCard.addView(telemetryText)
        col.addView(terminalCard)

        return col
    }

    private fun buildBlackRejoinerConsoleView(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Sleek OLED live console header
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(8))
        }
        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleStack.addView(GradientShimmerTextView(this, flowClock).apply {
            text = "$APP_BRAND_NAME  ·  LIVE"
            textSize = 18f
            letterSpacing = -0.01f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        })
        blackHeaderStatsTv = TextView(this).apply {
            text = "SYNCING..."
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, dp(2), 0, 0)
        }
        titleStack.addView(blackHeaderStatsTv)

        val dockTopBtn = TextView(this).apply {
            text = "Fix Pos"
            textSize = 11.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = solidCardBg("#111A2E", "#2C436E", radiusDp = 14, strokeDp = 1f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener {
                Thread {
                    val n = Rejoiner.arrangeTopClones(this@MainActivity)
                    uiHandler.post { toast("Positioned $n clone(s)") }
                }.apply { isDaemon = true; start() }
            }
        }
        topBar.addView(titleStack)
        topBar.addView(dockTopBtn)
        wrap.addView(topBar)

        // Flowing energy ribbon
        wrap.addView(NeonRibbonView(this, flowClock).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)).apply {
                bottomMargin = dp(10)
            }
        })

        // Side-by-side neon controls (STOP ALL + PAUSE)
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        stopAutoRejoinBigBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(
                Color.parseColor("#991B1B"),
                Color.parseColor("#BE123C"),
                Color.parseColor("#7F1D1D")
            ),
            borderColors = CyberPalettes.CRIMSON_MAGENTA,
            cornerRadiusPx = dp(14).toFloat(),
            animateFlow = true
        ).apply {
            text = "■  STOP ALL"
            textSize = 12.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1.1f).apply { rightMargin = dp(8) }
            setOnClickListener {
                PilotCore.setExplicitlyStopped(this@MainActivity, true)
                PilotCore.setRejoinArmedOnDisk(false)
                Rejoiner.stop()
                cachedRjEnabled = false
                if (::autoRejoinSwitch.isInitialized) {
                    isPopulatingFields = true
                    autoRejoinSwitch.isChecked = false
                    isPopulatingFields = false
                }
                syncPowerButton()
                toast("Stopping Auto-Rejoiner & closing clones...")
                Thread {
                    val curCfg = Rejoiner.loadConfig(this@MainActivity)
                    Rejoiner.saveConfig(this@MainActivity, curCfg.copy(enabled = false))
                    SuShell.forceReset()
                    val killed = Rejoiner.killAllRobloxInstances()
                    PilotCore.log("[REJOINER] STOP ALL closed $killed Roblox clone(s)")
                }.apply { isDaemon = true; start() }
            }
        }
        pauseAutoRejoinBigBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(
                Color.parseColor("#B45309"),
                Color.parseColor("#D97706"),
                Color.parseColor("#92400E")
            ),
            borderColors = CyberPalettes.AMBER_GOLD,
            cornerRadiusPx = dp(14).toFloat(),
            animateFlow = true
        ).apply {
            text = "⏸  PAUSE"
            textSize = 12.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
            setOnClickListener {
                val nextPaused = !Rejoiner.isPaused()
                Rejoiner.setPaused(nextPaused)
                syncPowerButton()
                toast(if (nextPaused) "Auto-Rejoiner paused" else "Auto-Rejoiner resumed!")
            }
        }
        ctrlRow.addView(stopAutoRejoinBigBtn)
        ctrlRow.addView(pauseAutoRejoinBigBtn)
        wrap.addView(ctrlRow)

        val cardsScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f)
        }
        blackCardsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        cardsScroll.addView(blackCardsContainer)
        wrap.addView(cardsScroll)

        val logShell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidCardBg("#050912", "#1A2842", radiusDp = 16, strokeDp = 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(8)
            }
        }
        logShell.addView(TextView(this).apply {
            text = "● LIVE CONSOLE"
            textSize = 10f
            letterSpacing = 0.08f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#22D3EE"))
            setPadding(0, 0, 0, dp(6))
        })
        blackLogScrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        blackEventLogTv = TextView(this).apply {
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#A7F3D0"))
            setLineSpacing(dpf(2f), 1f)
            text = "Initializing console..."
        }
        blackLogScrollView.addView(blackEventLogTv)
        logShell.addView(blackLogScrollView)
        wrap.addView(logShell)

        return wrap
    }

    private fun switchTab(idx: Int) {
        currentTab = idx
        fleetPane.visibility = if (idx == 0) View.VISIBLE else View.GONE
        configPane.visibility = if (idx == 1) View.VISIBLE else View.GONE
        consolePane.visibility = if (idx == 2) View.VISIBLE else View.GONE

        fun styleNav(box: LinearLayout, icon: TextView, label: TextView, active: Boolean) {
            if (active) {
                box.background = solidCardBg("#182544", "#38BDF8", radiusDp = 18, strokeDp = 1.1f)
                icon.setTextColor(Color.parseColor("#38BDF8"))
                label.setTextColor(Color.WHITE)
            } else {
                box.background = null
                icon.setTextColor(Color.parseColor("#64748B"))
                label.setTextColor(Color.parseColor("#64748B"))
            }
        }
        styleNav(navHomeTab, navHomeIcon, navHomeLabel, idx == 0)
        styleNav(navConfigTab, navConfigIcon, navConfigLabel, idx == 1)
        styleNav(navLogsTab, navLogsIcon, navLogsLabel, idx == 2)

        if (idx == 2) {
            consolePane.post { consolePane.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun syncPowerButton() {
        if (safeMode || isOnboardingActive || !::blackConsoleContainer.isInitialized || !::chipAutoSsTv.isInitialized) return
        val svcRunning = PilotCore.isRunning
        val botConnected = PilotCore.isAnyBotOnline
        val hasBotCfg = PilotCore.hasBotConnectionConfig(this)
        val usingHub = PilotCore.getHubUrl(this).isNotBlank()
        val pillState = when {
            botConnected -> 2
            svcRunning && hasBotCfg -> 1
            else -> 0
        }
        if (pillState != lastBotPillState) {
            lastBotPillState = pillState
            when (pillState) {
                2 -> {
                    statusPill.text = if (usingHub) "● HUB ONLINE" else "● ONLINE"
                    statusPill.setTextColor(Color.parseColor("#4ADE80"))
                    statusPill.background = solidCardBg("#082E1E", "#22C55E", radiusDp = 20, strokeDp = 1f)
                }
                1 -> {
                    statusPill.text = "● CONNECTING"
                    statusPill.setTextColor(Color.parseColor("#38BDF8"))
                    statusPill.background = solidCardBg("#0B253E", "#38BDF8", radiusDp = 20, strokeDp = 1f)
                }
                else -> {
                    statusPill.text = "○ SETUP"
                    statusPill.setTextColor(Color.parseColor("#94A3B8"))
                    statusPill.background = solidCardBg("#111A2E", "#334155", radiusDp = 20, strokeDp = 1f)
                }
            }
        }

        val rjRunning = Rejoiner.isRunning()
        val rjPaused = Rejoiner.isPaused()
        val rjArmed = rjRunning || cachedRjEnabled
        val rjBtnState = when {
            rjRunning && rjPaused -> 1
            rjRunning -> 2
            rjArmed -> 3
            else -> 4
        }
        if (rjBtnState != lastRjBtnState) {
            lastRjBtnState = rjBtnState
            when (rjBtnState) {
                1 -> {
                    rejoinPowerBtn.text = "⏸   AUTO-REJOIN PAUSED"
                    rejoinPowerBtn.setPalette(
                        intArrayOf(Color.parseColor("#B45309"), Color.parseColor("#D97706"), Color.parseColor("#DC2626")),
                        CyberPalettes.AMBER_GOLD
                    )
                }
                2 -> {
                    rejoinPowerBtn.text = "■   STOP AUTO-REJOIN"
                    rejoinPowerBtn.setPalette(
                        intArrayOf(Color.parseColor("#B45309"), Color.parseColor("#D97706"), Color.parseColor("#DC2626")),
                        CyberPalettes.AMBER_GOLD
                    )
                }
                3 -> {
                    rejoinPowerBtn.text = "⏳   STARTING AUTO-REJOIN..."
                    rejoinPowerBtn.setPalette(
                        intArrayOf(Color.parseColor("#0369A1"), Color.parseColor("#0284C7"), Color.parseColor("#4F46E5")),
                        CyberPalettes.CYAN_VIOLET
                    )
                }
                else -> {
                    rejoinPowerBtn.text = "▶   START AUTO-REJOIN"
                    rejoinPowerBtn.setPalette(
                        intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#4F46E5"), Color.parseColor("#9333EA")),
                        CyberPalettes.AURORA
                    )
                }
            }
        }

        val pauseState = if (rjPaused) 1 else 0
        if (::pauseAutoRejoinBigBtn.isInitialized && pauseState != lastPauseBtnState) {
            lastPauseBtnState = pauseState
            if (rjPaused) {
                pauseAutoRejoinBigBtn.text = "▶  RESUME"
                pauseAutoRejoinBigBtn.setPalette(
                    intArrayOf(Color.parseColor("#15803D"), Color.parseColor("#0D9488"), Color.parseColor("#166534")),
                    CyberPalettes.EMERALD_CYAN
                )
            } else {
                pauseAutoRejoinBigBtn.text = "⏸  PAUSE"
                pauseAutoRejoinBigBtn.setPalette(
                    intArrayOf(Color.parseColor("#B45309"), Color.parseColor("#D97706"), Color.parseColor("#92400E")),
                    CyberPalettes.AMBER_GOLD
                )
            }
        }

        // Update 3-chip status strip only when state changes
        val hasWebhook = PilotCore.getWebhookUrl(this).isNotBlank() || PilotCore.getSsChannel(this).isNotBlank()
        val autoSsOn = PilotCore.getAutoSsEnabled(this)
        val chipSig = "$botConnected:$svcRunning:$hasBotCfg:$usingHub:$hasWebhook:$autoSsOn"
        if (chipSig != lastChipSig) {
            lastChipSig = chipSig
            val botChipLabel = when {
                botConnected -> if (usingHub) "● Hub Online" else "● Bot Online"
                svcRunning && hasBotCfg -> "● Connecting"
                else -> "○ Hub Idle"
            }
            styleChip(chipBotTv, botChipLabel, botConnected || (svcRunning && hasBotCfg))
            styleChip(chipWebhookTv, if (hasWebhook) "● Webhook" else "○ No Hook", hasWebhook)
            styleChip(chipAutoSsTv, if (autoSsOn) "● 5m SS On" else "○ 5m SS Off", autoSsOn)
        }

        if (rjRunning || rjArmed) {
            if (blackConsoleContainer.visibility != View.VISIBLE) {
                // Keep device in Landscape while Auto-Rejoiner is active so tapping Tae ni Tmaryz
                // NEVER flips the display to Portrait (720px wide) and shoves tiled clones off-screen!
                runCatching { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
                rootLayout.blackoutMode = true
                window.statusBarColor = Color.parseColor("#020408")
                window.navigationBarColor = Color.parseColor("#020408")
                normalHudContainer.visibility = View.GONE
                blackConsoleContainer.visibility = View.VISIBLE
            }
        } else {
            if (normalHudContainer.visibility != View.VISIBLE) {
                runCatching { requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
                rootLayout.blackoutMode = false
                window.statusBarColor = Color.parseColor("#070B16")
                window.navigationBarColor = Color.parseColor("#070B16")
                blackConsoleContainer.visibility = View.GONE
                normalHudContainer.visibility = View.VISIBLE
            }
        }
    }

    private fun styleChip(tv: TextView, text: String, active: Boolean) {
        tv.text = text
        if (active) {
            tv.setTextColor(Color.parseColor("#E2E8F0"))
            tv.background = solidCardBg("#11223A", "#2A4B7C", radiusDp = 12, strokeDp = 1f)
        } else {
            tv.setTextColor(Color.parseColor("#64748B"))
            tv.background = solidCardBg("#0B1120", "#1A253B", radiusDp = 12, strokeDp = 1f)
        }
    }

    private fun refreshTelemetry() {
        if (safeMode || isOnboardingActive || !::slotMatrixContainer.isInitialized || !::blackCardsContainer.isInitialized) return
        val now = System.currentTimeMillis()
        val slots = Rejoiner.slots.values.sortedBy { it.pkg }
        val onlineGaugeCount = slots.count { s ->
            s.status != "LOGGED_OUT" &&
                s.status != "REVOKED" &&
                s.status != "EMPTY" &&
                !s.paused &&
                s.username.isNotBlank() &&
                s.memMb >= 200 &&
                (s.reportedOnline || (s.lastPingMs >= s.lastLaunchMs && s.lastPingMs > 0L && (now - s.lastPingMs) < 60_000L))
        }

        val ramPctVal = readRamPercentFast()
        arcGauge.ramPct = ramPctVal
        arcGauge.activeSlots = onlineGaugeCount
        arcGauge.totalSlots = slots.size.coerceAtLeast(1)

        val logDump = PilotCore.getLogs().takeLast(80).joinToString("\n").ifBlank { "Waiting for events..." }
        if (logDump != lastNormalLogText) {
            lastNormalLogText = logDump
            telemetryText.text = logDump
            if (currentTab == 2) {
                consolePane.post { consolePane.fullScroll(View.FOCUS_DOWN) }
            }
        }

        if (Rejoiner.isRunning() || cachedRjEnabled) {
            val displaySlots = slots.filter { s ->
                s.status != "LOGGED_OUT" && s.status != "REVOKED" && s.status != "EMPTY" && s.username.isNotBlank()
            }
            val onlineDisplayCount = displaySlots.count { s ->
                s.memMb >= 200 && (s.reportedOnline || (s.lastPingMs >= s.lastLaunchMs && s.lastPingMs > 0L && (now - s.lastPingMs) < 60_000L))
            }
            val pauseSuffix = if (Rejoiner.isPaused()) "  ·  PAUSED" else ""
            blackHeaderStatsTv.text = "$onlineDisplayCount/${displaySlots.size} ONLINE  ·  RAM ${ramPctVal.toInt()}%$pauseSuffix"
            val blackStream = PilotCore.getLogs().takeLast(80).joinToString("\n").ifBlank { "Starting clones..." }
            if (blackStream != lastBlackLogText) {
                lastBlackLogText = blackStream
                blackEventLogTv.text = blackStream
                blackLogScrollView.post { blackLogScrollView.fullScroll(View.FOCUS_DOWN) }
            }

            val newCardsSig = displaySlots.joinToString("|") { s ->
                val pingBucket = if (s.lastPingMs > 0L) ((now - s.lastPingMs) / 3000L).toString() else "w"
                "${s.pkg}:${s.username}:${s.status}:${s.gameState}:${s.fps}:${s.pingMs}:${s.memMb}:${s.placeId}:${s.reportedOnline}:$pingBucket"
            }
            if (newCardsSig != lastBlackCardsSig) {
                lastBlackCardsSig = newCardsSig
                blackCardsContainer.removeAllViews()
                if (displaySlots.isEmpty()) {
                    blackCardsContainer.addView(buildEmptySlotBanner("No active Roblox accounts detected yet."))
                } else {
                    for (s in displaySlots) {
                        blackCardsContainer.addView(buildLiveSlotCard(s, now, isBlackout = true))
                    }
                }
            }
            return
        }

        accountsCountBadge.text = "${slots.size} ${if (slots.size == 1) "slot" else "slots"}"
        val newMatrixSig = slots.joinToString("|") { s ->
            val pingBucket = if (s.lastPingMs > 0L) ((now - s.lastPingMs) / 3000L).toString() else "n"
            "${s.pkg}:${s.username}:${s.status}:${s.gameState}:${s.fps}:${s.pingMs}:${s.memMb}:$pingBucket"
        }
        if (newMatrixSig != lastNormalMatrixSig) {
            lastNormalMatrixSig = newMatrixSig
            slotMatrixContainer.removeAllViews()
            if (slots.isEmpty()) {
                slotMatrixContainer.addView(buildEmptySlotBanner("No com.roblox.clien* clones detected on this device."))
            } else {
                for (s in slots) {
                    slotMatrixContainer.addView(buildLiveSlotCard(s, now, isBlackout = false))
                }
            }
        }
    }

    private fun buildEmptySlotBanner(msg: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = solidCardBg("#C80D1528", "#1E2D4A", radiusDp = 16, strokeDp = 1f)
            setPadding(dp(18), dp(20), dp(18), dp(20))
            addView(TextView(this@MainActivity).apply {
                text = msg
                textSize = 12f
                setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL)
                setTextColor(Color.parseColor("#94A3B8"))
                gravity = Gravity.CENTER
            })
        }
    }

    private fun buildLiveSlotCard(s: CloneSlot, now: Long, isBlackout: Boolean): LinearLayout {
        val isLoggedOut = s.status == "LOGGED_OUT" || s.status == "REVOKED"
        val isEmpty = s.status == "EMPTY" && s.username.isBlank()
        val isOnline = !isLoggedOut && !isEmpty && !s.paused && s.memMb >= 200 &&
            (s.reportedOnline || (s.lastPingMs >= s.lastLaunchMs && s.lastPingMs > 0L && (now - s.lastPingMs) < 45_000L))

        val accentHex = when {
            isLoggedOut -> "#EF4444"
            isEmpty -> "#64748B"
            s.paused || s.status == "COOLDOWN" -> "#F59E0B"
            isOnline -> "#22C55E"
            s.status == "OFFLINE" -> "#F43F5E"
            else -> "#38BDF8"
        }
        val badgeBgHex = when {
            isLoggedOut || s.status == "OFFLINE" -> "#2E0C16"
            isEmpty -> "#162033"
            s.paused || s.status == "COOLDOWN" -> "#2F1E09"
            isOnline -> "#082C1B"
            else -> "#0A233A"
        }
        val statusBadgeText = when {
            isLoggedOut -> "LOGGED OUT"
            isEmpty -> "EMPTY"
            s.paused -> "PAUSED"
            s.status == "COOLDOWN" -> "COOLDOWN"
            isOnline -> "ONLINE"
            s.status == "OFFLINE" -> "REJOINING"
            else -> s.gameState.uppercase().take(12)
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidCardBg(
                fillHex = if (isBlackout) "#090F1E" else "#D40E1629",
                strokeHex = if (isOnline) "#1A4D38" else "#1E2C47",
                radiusDp = 16,
                strokeDp = 1f
            )
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(9) }
        }

        val uName = s.username.ifBlank { "Empty Slot" }
        val initial = uName.firstOrNull()?.uppercaseChar()?.toString() ?: "—"

        // Modern circular avatar badge
        val avatar = TextView(this).apply {
            text = if (isEmpty) "—" else initial
            textSize = 15f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor(accentHex))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(badgeBgHex))
                setStroke(dp(1), Color.parseColor(accentHex))
            }
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { rightMargin = dp(12) }
        }
        card.addView(avatar)

        val contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val slotTag = s.pkg.removePrefix("com.roblox.")
        topRow.addView(TextView(this).apply {
            text = uName
            textSize = 14f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        })
        topRow.addView(TextView(this).apply {
            text = statusBadgeText
            textSize = 9.5f
            letterSpacing = 0.04f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(Color.parseColor(accentHex))
            background = solidCardBg(badgeBgHex, accentHex, radiusDp = 12, strokeDp = 0.9f)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        })
        contentCol.addView(topRow)

        val pingAgoStr = when {
            isLoggedOut || isEmpty -> "idle"
            s.lastPingMs > 0L -> "${(now - s.lastPingMs) / 1000L}s ago"
            else -> "waiting"
        }
        val ramStr = if (s.memMb > 0) "${s.memMb}MB" else "—"
        contentCol.addView(TextView(this).apply {
            text = "$slotTag  ·  ${s.fps} FPS  ·  ${s.pingMs}ms  ·  $ramStr  ·  $pingAgoStr"
            textSize = 10.5f
            setTypeface(Typeface.SANS_SERIF, Typeface.NORMAL)
            setTextColor(Color.parseColor("#94A3B8"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        })

        card.addView(contentCol)
        if (isLoggedOut || isEmpty) {
            card.setOnClickListener {
                toast("Rechecking ${s.username.ifBlank { slotTag }}...")
                Thread {
                    runCatching {
                        Rejoiner.clearLoggedOutLock(this@MainActivity, s.pkg)
                        Rejoiner.hasLoggedInAccount(this@MainActivity, s.pkg, fastCheck = false)
                        PilotCore.scanRbx(this@MainActivity, fastCheck = true)
                        uiHandler.post {
                            if (!isFinishing && !isDestroyed && !safeMode) {
                                resetRenderCaches()
                                refreshTelemetry()
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
            }
        }
        return card
    }

    private fun loadFieldsFromPrefs() {
        isPopulatingFields = true
        try {
            val cfg = Rejoiner.loadConfig(this)
            cachedRjEnabled = cfg.enabled
            hubUrlInput.setText(PilotCore.getHubUrl(this))
            hubSecretInput.setText(PilotCore.getHubSecret(this))
            allowedIdsInput.setText(PilotCore.getAllowedIdsRaw(this))
            cloudInput.setText(PilotCore.getCloud(this))
            cloudBadge.text = "${PilotCore.getCloud(this)}  ·  ${PilotCore.APP_VERSION}"
            updateUrlInput.setText(PilotCore.getUpdateUrl(this))
            autoStartBotSwitch.isChecked = PilotCore.shouldAutoStart(this)

            webhookUrlInput.setText(PilotCore.getWebhookUrl(this))
            autoSs5MinSwitch.isChecked = PilotCore.getAutoSsEnabled(this)

            autoRejoinSwitch.isChecked = cfg.enabled
            placeIdInput.setText(cfg.targetPlaceId)
            vipInput.setText(cfg.privateServerLinks)
            accountTargetsInput.setText(Rejoiner.formatAccountTargetsLines(cfg.accountTargets))
            antiAfkSwitch.isChecked = cfg.antiAfk
            fpsSwitch.isChecked = cfg.fpsOptimization
            render3dSwitch.isChecked = cfg.render3dOff
            keyPathInput.setText(cfg.nousigiKeyPath)
            deltaSwitch.isChecked = cfg.autoGetDeltaKey
            deltaUrlInput.setText(cfg.deltaPlatoUrl)

            val presetIdx = Rejoiner.FAMOUS_GAMES.indexOfFirst { it.placeId == cfg.targetPlaceId }
                .takeIf { it >= 0 } ?: (Rejoiner.FAMOUS_GAMES.size - 1)
            gameSpinner.setSelection(presetIdx)
        } finally {
            isPopulatingFields = false
        }
    }

    private fun saveFieldsSilent() {
        if (isPopulatingFields || isOnboardingActive || !::cloudInput.isInitialized) return
        val cloud = cloudInput.text.toString().trim().ifBlank { PilotCore.getCloud(this) }
        val hubUrl = hubUrlInput.text.toString().trim()
        val hubSecret = hubSecretInput.text.toString().trim()
        val ids = allowedIdsInput.text.toString().trim()
        val upd = updateUrlInput.text.toString().trim()
        val wh = webhookUrlInput.text.toString().trim()
        val autoSs = autoSs5MinSwitch.isChecked
        val wantAutoBot = autoStartBotSwitch.isChecked || hubUrl.isNotBlank()
        val wantRj = autoRejoinSwitch.isChecked
        cachedRjEnabled = wantRj

        PilotCore.setShouldAutoStart(this, wantAutoBot)

        val prev = Rejoiner.loadConfig(this)
        if (prev.enabled && !wantRj) {
            PilotCore.setExplicitlyStopped(this, true)
            PilotCore.setRejoinArmedOnDisk(false)
            Rejoiner.stop()
        }
        Rejoiner.saveConfig(
            this,
            prev.copy(
                enabled = wantRj,
                autoStartOnBoot = wantAutoBot,
                targetPlaceId = Rejoiner.resolveGameOrTarget(placeIdInput.text.toString().trim()),
                privateServerLinks = vipInput.text.toString().trim(),
                accountTargets = Rejoiner.parseAccountTargetsLines(accountTargetsInput.text.toString()),
                fpsOptimization = fpsSwitch.isChecked,
                render3dOff = render3dSwitch.isChecked,
                antiAfk = antiAfkSwitch.isChecked,
                nousigiKeyPath = keyPathInput.text.toString().trim(),
                autoGetDeltaKey = deltaSwitch.isChecked,
                deltaPlatoUrl = deltaUrlInput.text.toString().trim()
            )
        )
        PilotCore.saveConfig(
            this,
            cloud,
            "",
            ids,
            PilotCore.getSsChannel(this),
            upd,
            webhookUrl = wh,
            autoSs5Min = autoSs,
            hubUrl = hubUrl,
            hubSecret = hubSecret
        )
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun solidCardBg(
        fillHex: String,
        strokeHex: String,
        radiusDp: Int = 14,
        strokeDp: Float = 1f
    ) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dpf(strokeDp).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun neonCardBg(
        fillHex: String,
        sweepColors: IntArray,
        radiusDp: Int = 20,
        strokeDp: Float = 1.5f,
        withGlow: Boolean = true
    ) = AnimatedNeonCardDrawable(
        clock = flowClock,
        fillColor = Color.parseColor(fillHex),
        sweepColors = sweepColors,
        cornerRadiusPx = dp(radiusDp).toFloat(),
        strokeWidthPx = dpf(strokeDp),
        withGlow = withGlow,
        animateFlow = true
    )

    private fun makeStatusChip(initialText: String, rightMarginDp: Int) = TextView(this).apply {
        text = initialText
        textSize = 10f
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        setTextColor(Color.parseColor("#94A3B8"))
        gravity = Gravity.CENTER
        background = solidCardBg("#0B1120", "#1A253B", radiusDp = 12, strokeDp = 1f)
        setPadding(dp(6), dp(6), dp(6), dp(6))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(rightMarginDp)
        }
    }

    private fun makeSectionHeader(title: String) = TextView(this).apply {
        text = title
        textSize = 11f
        letterSpacing = 0.10f
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        setTextColor(Color.parseColor("#94A3B8"))
        setPadding(dp(4), dp(6), dp(4), dp(8))
    }

    private fun makeGlassGroupCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = solidCardBg("#D40E1629", "#1E2D4A", radiusDp = 18, strokeDp = 1f)
        setPadding(dp(14), dp(12), dp(14), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(14) }
    }

    private fun makeDivider() = View(this).apply {
        setBackgroundColor(Color.parseColor("#1A2640"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(10)
            bottomMargin = dp(6)
        }
    }

    private fun makeFieldLabel(t: String) = TextView(this).apply {
        text = t
        textSize = 11.5f
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        setTextColor(Color.parseColor("#CBD5E1"))
        setPadding(dp(2), dp(8), 0, dp(4))
    }

    private fun makeInput(hintText: String, password: Boolean = false) = EditText(this).apply {
        hint = hintText
        setHintTextColor(Color.parseColor("#64748B"))
        setTextColor(Color.parseColor("#F8FAFC"))
        textSize = 13f
        setTypeface(Typeface.SANS_SERIF)
        background = solidCardBg("#080D1B", "#233454", radiusDp = 12, strokeDp = 1f)
        setPadding(dp(12), dp(11), dp(12), dp(11))
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) }
    }

    private fun makeSwitch(label: String) = Switch(this).apply {
        text = label
        textSize = 13f
        setTypeface(Typeface.SANS_SERIF)
        setTextColor(Color.parseColor("#E2E8F0"))
        setPadding(dp(2), dp(8), dp(2), dp(6))
    }

    private fun makeActionPill(
        label: String,
        fillHex: String,
        accentHex: String,
        rightMarginDp: Int,
        onClick: () -> Unit
    ) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12.5f
        setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = solidCardBg(fillHex, accentHex, radiusDp = 12, strokeDp = 1f)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        minHeight = 0
        minWidth = 0
        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
            rightMargin = dp(rightMarginDp)
        }
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
