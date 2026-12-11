package com.pilot.bot

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import java.io.File

class MainActivity : Activity() {
    companion object {
        const val APP_BRAND_NAME = "TAE NI TMARYZ"
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val flowClock = NeonFlowClock()
    private var currentTab = 0 // 0 = FLEET, 1 = CONFIG, 2 = CONSOLE
    private var pausedAtMs = 0L
    private var isPopulatingFields = false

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
    private lateinit var slotMatrixContainer: LinearLayout
    private lateinit var telemetryText: TextView

    private lateinit var tabFleetBtn: Button
    private lateinit var tabConfigBtn: Button
    private lateinit var tabConsoleBtn: Button
    private lateinit var fleetPane: ScrollView
    private lateinit var configPane: ScrollView
    private lateinit var consolePane: ScrollView

    // Identity, Role Lock & Sync Code inputs
    private lateinit var syncCodeInput: EditText
    private lateinit var tokenInput: EditText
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
    private lateinit var fpsSwitch: Switch
    private lateinit var render3dSwitch: Switch
    private lateinit var keyPathInput: EditText
    private lateinit var deltaSwitch: Switch
    private lateinit var deltaUrlInput: EditText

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
            PilotCore.touchHeartbeat()
            syncPowerButton()
            refreshTelemetry()
            uiHandler.postDelayed(this, 1200L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deepObsidian = Color.parseColor("#050814")
        window.setBackgroundDrawable(ColorDrawable(deepObsidian))
        window.statusBarColor = deepObsidian
        window.navigationBarColor = deepObsidian
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        PilotCore.touchHeartbeat()
        PilotCore.tryAutoSeedFromDisk(this)
        cachedRjEnabled = Rejoiner.loadConfig(this).enabled
        buildHud()
        loadFieldsFromPrefs()

        ensureBotAutoConnected(requestOverlay = true)
        flowClock.start()
        uiHandler.post(refreshTick)
    }

    private fun ensureBotAutoConnected(requestOverlay: Boolean = false) {
        val tok = PilotCore.getToken(this)
        if (tok.length >= 30 && tok.contains(".")) {
            PilotCore.setShouldAutoStart(this, true)
            if (::autoStartBotSwitch.isInitialized && !autoStartBotSwitch.isChecked) {
                isPopulatingFields = true
                autoStartBotSwitch.isChecked = true
                isPopulatingFields = false
            }
            if (requestOverlay && !Settings.canDrawOverlays(this)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
            if (!PilotCore.isRunning) {
                Thread { PilotCore.autoGrantRootAndPerms(this) }.start()
                PilotCore.startService(this)
            }
        }
        syncPowerButton()
    }

    override fun onRestart() {
        super.onRestart()
        val awayMs = if (pausedAtMs > 0L) (System.currentTimeMillis() - pausedAtMs) else 0L
        if (awayMs > 10_000L) {
            resetRenderCaches()
            buildHud()
            loadFieldsFromPrefs()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        resetRenderCaches()
        if (::rootLayout.isInitialized) {
            rootLayout.invalidate()
            rootLayout.requestLayout()
        }
        syncPowerButton()
    }

    override fun onResume() {
        super.onResume()
        pausedAtMs = 0L
        PilotCore.touchHeartbeat()
        DeltaKeyWatcher.attach(this)
        cachedRjEnabled = Rejoiner.loadConfig(this).enabled
        ensureBotAutoConnected(requestOverlay = false)
        syncPowerButton()
        flowClock.start()
        if (::rootLayout.isInitialized) {
            rootLayout.invalidate()
        }
    }

    override fun onPause() {
        pausedAtMs = System.currentTimeMillis()
        flowClock.stop()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        saveFieldsSilent()
        resetRenderCaches()
        buildHud()
        loadFieldsFromPrefs()
        flowClock.start()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(autoConnectRunnable)
        uiHandler.removeCallbacks(refreshTick)
        flowClock.clear()
        super.onDestroy()
    }

    private fun resetRenderCaches() {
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
        rootLayout = AuroraRootLayout(this, flowClock).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        normalHudContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Hero Brand Header with flowing rainbow/aurora border + shimmering title text
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = neonCardBg(
                fillHex = "#D60B1122",
                sweepColors = CyberPalettes.AURORA,
                radiusDp = 16,
                strokeDp = 1.6f,
                withGlow = true
            )
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = GradientShimmerTextView(this, flowClock).apply {
            text = APP_BRAND_NAME
            textSize = 17.5f
            letterSpacing = 0.08f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        cloudBadge = TextView(this).apply {
            text = "${PilotCore.getCloud(this@MainActivity)}  •  ${PilotCore.APP_VERSION}"
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(2), 0, 0)
        }
        titleCol.addView(title)
        titleCol.addView(cloudBadge)

        statusPill = TextView(this).apply {
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(11), dp(6), dp(11), dp(6))
        }
        header.addView(titleCol)
        header.addView(statusPill)
        normalHudContainer.addView(header)

        // Flowing animated RGB ribbon divider
        val ribbon = NeonRibbonView(this, flowClock).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
                leftMargin = dp(6)
                rightMargin = dp(6)
            }
        }
        normalHudContainer.addView(ribbon)

        // Floating glass segmented navigation dock
        val dockShell = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = solidCardBg("#C40A1020", "#1E2D4A", radiusDp = 14)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        tabFleetBtn = makeTabBtn("⚡ FLEET") { switchTab(0) }
        tabConfigBtn = makeTabBtn("⚙️ CONFIG") { switchTab(1) }
        tabConsoleBtn = makeTabBtn("📟 CONSOLE") { switchTab(2) }
        dockShell.addView(tabFleetBtn)
        dockShell.addView(tabConfigBtn)
        dockShell.addView(tabConsoleBtn)
        normalHudContainer.addView(dockShell)

        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        fleetPane = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(buildFleetTab())
        }
        configPane = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(buildConfigTab())
        }
        consolePane = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(buildConsoleTab())
        }

        frame.addView(fleetPane)
        frame.addView(configPane)
        frame.addView(consolePane)
        normalHudContainer.addView(frame)

        blackConsoleContainer = buildBlackRejoinerConsoleView()

        rootLayout.addView(normalHudContainer)
        rootLayout.addView(blackConsoleContainer)

        setContentView(rootLayout)
        switchTab(currentTab)
        syncPowerButton()
    }

    private fun buildBlackRejoinerConsoleView(): LinearLayout {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top OLED live banner with flowing aurora title
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = neonCardBg("#E6060913", CyberPalettes.AURORA, radiusDp = 14, strokeDp = 1.4f, withGlow = true)
            setPadding(dp(12), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val titleStack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleStack.addView(GradientShimmerTextView(this, flowClock).apply {
            text = "$APP_BRAND_NAME  //  LIVE"
            textSize = 13f
            letterSpacing = 0.06f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        })
        blackHeaderStatsTv = TextView(this).apply {
            text = "SYNCING..."
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        titleStack.addView(blackHeaderStatsTv)

        val dockTopBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(Color.parseColor("#0F172A"), Color.parseColor("#1E293B")),
            borderColors = CyberPalettes.CYAN_VIOLET,
            cornerRadiusPx = dp(10).toFloat(),
            animateFlow = true
        ).apply {
            text = "🪟 DOCK"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            minHeight = 0
            minWidth = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
            setOnClickListener {
                Thread {
                    val n = Rejoiner.arrangeTopClones(this@MainActivity)
                    uiHandler.post { toast("Docked $n clone(s) on top") }
                }.start()
            }
        }
        topBar.addView(titleStack)
        topBar.addView(dockTopBtn)
        wrap.addView(topBar)

        // Flowing energy ribbon
        wrap.addView(NeonRibbonView(this, flowClock).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                bottomMargin = dp(8)
                leftMargin = dp(4)
                rightMargin = dp(4)
            }
        })

        // Side-by-side neon action controls (STOP + PAUSE)
        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        stopAutoRejoinBigBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(Color.parseColor("#991B1B"), Color.parseColor("#BE123C"), Color.parseColor("#7F1D1D")),
            borderColors = CyberPalettes.CRIMSON_MAGENTA,
            cornerRadiusPx = dp(12).toFloat(),
            animateFlow = true
        ).apply {
            text = "■ STOP ALL"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1.15f).apply { rightMargin = dp(6) }
            setOnClickListener {
                Rejoiner.stop()
                cachedRjEnabled = false
                if (::autoRejoinSwitch.isInitialized) {
                    isPopulatingFields = true
                    autoRejoinSwitch.isChecked = false
                    isPopulatingFields = false
                }
                syncPowerButton()
                toast("Stopping Auto-Rejoiner & closing all Roblox clones...")
                Thread {
                    val curCfg = Rejoiner.loadConfig(this@MainActivity)
                    Rejoiner.saveConfig(this@MainActivity, curCfg.copy(enabled = false))
                    Rejoiner.killAllRobloxInstances()
                }.start()
            }
        }
        pauseAutoRejoinBigBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(Color.parseColor("#B45309"), Color.parseColor("#D97706"), Color.parseColor("#92400E")),
            borderColors = CyberPalettes.AMBER_GOLD,
            cornerRadiusPx = dp(12).toFloat(),
            animateFlow = true
        ).apply {
            text = "⏸ PAUSE"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f)
            setOnClickListener {
                val nextPaused = !Rejoiner.isPaused()
                Rejoiner.setPaused(nextPaused)
                syncPowerButton()
                toast(if (nextPaused) "Auto-Rejoiner paused (clones stay open)" else "Auto-Rejoiner resumed!")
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
            background = neonCardBg("#E604070F", CyberPalettes.SUBTLE_GLASS, radiusDp = 14, strokeDp = 1.2f, withGlow = false)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(6)
            }
        }
        logShell.addView(TextView(this).apply {
            text = "● LIVE STREAM CONSOLE"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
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

        fun styleTab(btn: Button, active: Boolean) {
            if (active) {
                btn.background = neonCardBg("#E0111C38", CyberPalettes.CYAN_VIOLET, radiusDp = 10, strokeDp = 1.5f, withGlow = true)
                btn.setTextColor(Color.WHITE)
            } else {
                btn.background = ColorDrawable(Color.TRANSPARENT)
                btn.setTextColor(Color.parseColor("#94A3B8"))
            }
        }
        styleTab(tabFleetBtn, idx == 0)
        styleTab(tabConfigBtn, idx == 1)
        styleTab(tabConsoleBtn, idx == 2)

        if (idx == 2) {
            consolePane.post { consolePane.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun buildFleetTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val reactorCard = makeCard("⚡ COMMAND CORE & TELEMETRY", CyberPalettes.AURORA, glow = true)

        rejoinPowerBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#4F46E5"), Color.parseColor("#7C3AED")),
            borderColors = CyberPalettes.AURORA,
            cornerRadiusPx = dp(14).toFloat(),
            animateFlow = true
        ).apply {
            textSize = 13f
            letterSpacing = 0.04f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50))
            setOnClickListener {
                saveFieldsSilent()
                val curCfg = Rejoiner.loadConfig(this@MainActivity)
                if (Rejoiner.isRunning() || curCfg.enabled) {
                    Rejoiner.stop()
                    cachedRjEnabled = false
                    isPopulatingFields = true
                    autoRejoinSwitch.isChecked = false
                    isPopulatingFields = false
                    syncPowerButton()
                    toast("Auto-Rejoiner stopped")
                    Thread {
                        Rejoiner.saveConfig(this@MainActivity, curCfg.copy(enabled = false))
                        Rejoiner.killAllRobloxInstances()
                    }.start()
                } else {
                    val tok = PilotCore.getToken(this@MainActivity)
                    if (tok.length < 30 || !tok.contains(".")) {
                        switchTab(1)
                        toast("Add your Discord Bot Token in CONFIG first!")
                        return@setOnClickListener
                    }
                    ensureBotAutoConnected(requestOverlay = true)
                    cachedRjEnabled = true
                    Rejoiner.saveConfig(this@MainActivity, Rejoiner.loadConfig(this@MainActivity).copy(enabled = true))
                    isPopulatingFields = true
                    autoRejoinSwitch.isChecked = true
                    isPopulatingFields = false
                    Rejoiner.start(this@MainActivity)
                    toast("Auto-Rejoiner started!")
                    syncPowerButton()
                }
            }
        }
        reactorCard.addView(rejoinPowerBtn)

        arcGauge = TelemetryArcView(this, flowClock).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(116)).apply {
                topMargin = dp(10)
                bottomMargin = dp(6)
            }
        }
        reactorCard.addView(arcGauge)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        row1.addView(makeSmallBtn("🔁 REJOIN", "#1E3A8A", "#38BDF8") {
            saveFieldsSilent()
            Thread { Rejoiner.killAllAndStaggeredRejoin(this, "HUD button") }.start()
            toast("Rejoining logged-in clones only")
        })
        row1.addView(makeSmallBtn("🪟 2×2 GRID", "#0C4A6E", "#22D3EE") {
            Thread {
                val n = PilotCore.arrange2x2(this)
                uiHandler.post { toast("Arranged $n logged-in clone(s)") }
            }.start()
        })
        row1.addView(makeSmallBtn("🧹 .BAK", "#1E293B", "#64748B", isLast = true) {
            Thread {
                val n = DeltaKeyWatcher.cleanBakFiles()
                uiHandler.post { toast("Removed $n .bak file(s)") }
            }.start()
        })
        reactorCard.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        row2.addView(makeSmallBtn("🔑 NOUSIGI", "#4C1D95", "#C084FC") { showNousigiKeyDialog() })
        row2.addView(makeSmallBtn("🔗 DELTA LINK", "#115E59", "#2DD4BF") {
            saveFieldsSilent()
            DeltaKeyWatcher.fetchDeltaLinkAndNotify(this)
            toast("Grabbing Delta key link -> sending to !setup webhook...")
        })
        row2.addView(makeSmallBtn("📋 PASTE KEY", "#78350F", "#FBBF24", isLast = true) {
            saveFieldsSilent()
            Thread {
                val clip = DeltaKeyWatcher.readClipboard(this)
                val (_, msg) = DeltaKeyWatcher.applyManualKey(this, clip)
                uiHandler.post { toast(msg.replace("`", "").replace("*", "")) }
            }.start()
        })
        reactorCard.addView(row2)
        col.addView(reactorCard)

        val matrixCard = makeCard("🎮 ROBLOX CLONE SLOT MATRIX", CyberPalettes.SUBTLE_GLASS)
        slotMatrixContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        matrixCard.addView(slotMatrixContainer)
        col.addView(matrixCard)

        return col
    }

    private fun buildConfigTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val idCard = makeCard("🔐 SYNC CODE, ROLE LOCK & BOT IDENTITY", CyberPalettes.CYAN_VIOLET, glow = true)
        syncCodeInput = makeInput("Paste Sync Code (loads config only — tap Start to play)")
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        codeRow.addView(makeSmallBtn("✨ APPLY CODE", "#14532D", "#4ADE80") {
            val code = syncCodeInput.text.toString().trim()
            if (code.isEmpty()) {
                toast("Paste a sync code first")
            } else {
                Thread {
                    val (ok, _) = PilotCore.applyCode(this, code, startSvc = true, forceStartRejoiner = false)
                    uiHandler.post {
                        if (ok) {
                            loadFieldsFromPrefs()
                            cachedRjEnabled = false
                            isPopulatingFields = true
                            autoRejoinSwitch.isChecked = false
                            isPopulatingFields = false
                            ensureBotAutoConnected(requestOverlay = true)
                            syncPowerButton()
                            toast("Config applied! Tap START AUTO-REJOINER when ready.")
                        } else {
                            toast("Invalid sync code")
                        }
                    }
                }.start()
            }
        })
        codeRow.addView(makeSmallBtn("📋 COPY CONFIG", "#1E293B", "#94A3B8", isLast = true) {
            saveFieldsSilent()
            val code = PilotCore.makeCode(this, autoRoot = true)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("PilotSync", code))
            toast("Full config sync code copied!")
        })

        tokenInput = makeInput("Discord Bot Token (auto-connects on paste)", password = true)
        tokenInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (isPopulatingFields) return
                val clean = PilotCore.cleanBotToken(s?.toString().orEmpty())
                if (clean.length >= 30 && clean.contains(".")) {
                    uiHandler.removeCallbacks(autoConnectRunnable)
                    uiHandler.postDelayed(autoConnectRunnable, 450L)
                }
            }
        })

        val roleLabel = makeLabel("Allowed Role ID(s) — Server Only (Blocks all DMs)")
        allowedIdsInput = makeInput("Discord Role ID(s), comma-separated (required to use bot)")
        cloudInput = makeInput("Cloud Phone Name (e.g. Cloud Phone 30)")
        val nameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        nameRow.addView(makeSmallBtn("✏️ APPLY DEVICE NAME", "#0C4A6E", "#38BDF8", isLast = true) {
            val newName = cloudInput.text.toString().trim()
            if (newName.isEmpty()) {
                toast("Enter a Cloud Phone Name first")
            } else {
                PilotCore.setCloudName(this, newName)
                saveFieldsSilent()
                cloudBadge.text = "${PilotCore.getCloud(this)}  •  ${PilotCore.APP_VERSION}"
                PilotCore.log("[RENAME] Device renamed to $newName")
                PilotCore.onHandlerIdentityChanged?.invoke()
                toast("Device name updated to $newName!")
            }
        })

        updateUrlInput = makeInput("Google Drive APK Update URL (optional)")
        autoStartBotSwitch = makeSwitch("Auto-Start Discord Bot on Device Boot & Restart")

        idCard.addView(syncCodeInput)
        idCard.addView(codeRow)
        idCard.addView(tokenInput)
        idCard.addView(roleLabel)
        idCard.addView(allowedIdsInput)
        idCard.addView(cloudInput)
        idCard.addView(nameRow)
        idCard.addView(updateUrlInput)
        idCard.addView(autoStartBotSwitch)
        col.addView(idCard)

        val rjCard = makeCard("🚀 REJOINER & PERFORMANCE", CyberPalettes.SUBTLE_GLASS)
        autoRejoinSwitch = makeSwitch("Enable Auto-Rejoin Watchdog (Auto-resumes after reboot)")
        rjCard.addView(autoRejoinSwitch)
        rjCard.addView(makeLabel("Famous Game Preset"))
        gameSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                Rejoiner.FAMOUS_GAMES.map { "${it.name}${if (it.placeId.isNotEmpty() && it.placeId != "CUSTOM") " (${it.placeId})" else ""}" }
            )
            background = solidCardBg("#070B16", "#2B3D63", radiusDp = 12)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    val g = Rejoiner.FAMOUS_GAMES[pos]
                    if (g.placeId != "CUSTOM") placeIdInput.setText(g.placeId)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
        rjCard.addView(gameSpinner)
        placeIdInput = makeInput("Place ID (blank = Auto last game)")
        vipInput = makeInput("Private Server Link(s), comma-separated")
        fpsSwitch = makeSwitch("Auto FPS Optimization (ON by default)")
        render3dSwitch = makeSwitch("Ultra-Low GPU: 3D Render Off (auto-ON for screenshots)")
        rjCard.addView(placeIdInput)
        rjCard.addView(vipInput)
        rjCard.addView(fpsSwitch)
        rjCard.addView(render3dSwitch)
        col.addView(rjCard)

        val keyCard = makeCard("📡 WEBHOOK (!SETUP), 5-MIN AUTO-SS & DELTA ALERTS", CyberPalettes.EMERALD_CYAN)
        webhookUrlInput = makeInput("Discord Webhook URL (auto-set by !setup or paste manually)")
        autoSs5MinSwitch = makeSwitch("Auto Whole-Device Screenshot Every 5 Mins (to !setup)")
        deltaSwitch = makeSwitch("Alert Webhook With Delta Key Link When Needed")
        keyPathInput = makeInput("Nousigi Key File Path (optional, auto-detected)")
        deltaUrlInput = makeInput("Last Captured Delta Key Link")
        keyCard.addView(webhookUrlInput)
        keyCard.addView(autoSs5MinSwitch)
        keyCard.addView(deltaSwitch)
        keyCard.addView(keyPathInput)
        keyCard.addView(deltaUrlInput)

        val saveBtn = NeonActionButton(
            context = this,
            clock = flowClock,
            gradientColors = intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#0EA5E9"), Color.parseColor("#10B981")),
            borderColors = CyberPalettes.EMERALD_CYAN,
            cornerRadiusPx = dp(14).toFloat(),
            animateFlow = true
        ).apply {
            text = "💾  SAVE ALL SETTINGS & SYNC"
            textSize = 12.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                saveFieldsSilent()
                ensureBotAutoConnected(requestOverlay = false)
                cloudBadge.text = "${PilotCore.getCloud(this@MainActivity)}  •  ${PilotCore.APP_VERSION}"
                PilotCore.onHandlerIdentityChanged?.invoke()
                toast("All settings saved & synced!")
            }
        }
        keyCard.addView(saveBtn)
        col.addView(keyCard)

        return col
    }

    private fun buildConsoleTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val logCard = makeCard("📟 LIVE SYSTEM TELEMETRY STREAM", CyberPalettes.EMERALD_CYAN, glow = true)

        val actionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        actionBar.addView(makeSmallBtn("🧹 CLEAR LOGS", "#1E293B", "#38BDF8", isLast = true) {
            PilotCore.clearLogs()
            lastNormalLogText = ""
            telemetryText.text = "Logs cleared. Listening for events..."
        })
        logCard.addView(actionBar)

        telemetryText = TextView(this).apply {
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#A7F3D0"))
            background = solidCardBg("#060A13", "#1A2942", radiusDp = 12)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            text = "Waiting for events..."
        }
        logCard.addView(telemetryText)
        col.addView(logCard)
        return col
    }

    private fun showNousigiKeyDialog() {
        val rep = DeltaKeyWatcher.inspectNousigiKey(this)
        val input = EditText(this).apply {
            hint = "Enter new Nousigi / Luarmor key"
            if (rep.keyFound != "None") setText(rep.keyFound)
        }
        AlertDialog.Builder(this)
            .setTitle("Update Nousigi Key (Autoexecute + Hub)")
            .setMessage("Current: ${rep.keyFound}\nUpdates Autoexecute & Nousigi Hub and removes .bak files.")
            .setView(input)
            .setPositiveButton("Update") { _, _ ->
                val newKey = input.text.toString().trim()
                Thread {
                    val (ok, msg) = DeltaKeyWatcher.updateNousigiKeyEverywhere(this, newKey)
                    uiHandler.post { toast(if (ok) "Nousigi key updated & .bak cleaned!" else msg) }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun syncPowerButton() {
        val botOnline = PilotCore.isRunning
        val hasToken = PilotCore.getToken(this).length >= 30
        if (botOnline) {
            statusPill.text = "● ONLINE"
            statusPill.setTextColor(Color.parseColor("#4ADE80"))
            statusPill.background = neonCardBg("#E6062E1A", CyberPalettes.EMERALD_CYAN, radiusDp = 20, strokeDp = 1.2f, withGlow = false)
        } else if (hasToken) {
            statusPill.text = "⏳ BOOTING"
            statusPill.setTextColor(Color.parseColor("#38BDF8"))
            statusPill.background = neonCardBg("#E60B2942", CyberPalettes.CYAN_VIOLET, radiusDp = 20, strokeDp = 1.2f, withGlow = false)
        } else {
            statusPill.text = "○ NO TOKEN"
            statusPill.setTextColor(Color.parseColor("#94A3B8"))
            statusPill.background = solidCardBg("#0F172A", "#334155", radiusDp = 20)
        }

        val rjRunning = Rejoiner.isRunning()
        val rjPaused = Rejoiner.isPaused()
        val rjArmed = rjRunning || cachedRjEnabled
        if (!hasToken) {
            rejoinPowerBtn.text = "🔒  ADD BOT TOKEN IN CONFIG"
            rejoinPowerBtn.setPalette(
                intArrayOf(Color.parseColor("#1E293B"), Color.parseColor("#0F172A")),
                CyberPalettes.SUBTLE_GLASS
            )
        } else if (rjRunning) {
            rejoinPowerBtn.text = if (rjPaused) "⏸  AUTO-REJOINER PAUSED" else "■  STOP AUTO-REJOINER"
            rejoinPowerBtn.setPalette(
                intArrayOf(Color.parseColor("#B45309"), Color.parseColor("#D97706"), Color.parseColor("#DC2626")),
                CyberPalettes.AMBER_GOLD
            )
        } else if (rjArmed) {
            rejoinPowerBtn.text = "⏳  AUTO-REJOIN STARTING..."
            rejoinPowerBtn.setPalette(
                intArrayOf(Color.parseColor("#0369A1"), Color.parseColor("#0284C7"), Color.parseColor("#4F46E5")),
                CyberPalettes.CYAN_VIOLET
            )
        } else {
            rejoinPowerBtn.text = "▶  START AUTO-REJOINER"
            rejoinPowerBtn.setPalette(
                intArrayOf(Color.parseColor("#0284C7"), Color.parseColor("#4F46E5"), Color.parseColor("#9333EA")),
                CyberPalettes.AURORA
            )
        }

        if (::pauseAutoRejoinBigBtn.isInitialized) {
            if (rjPaused) {
                pauseAutoRejoinBigBtn.text = "▶ RESUME"
                pauseAutoRejoinBigBtn.setPalette(
                    intArrayOf(Color.parseColor("#15803D"), Color.parseColor("#0D9488"), Color.parseColor("#166534")),
                    CyberPalettes.EMERALD_CYAN
                )
            } else {
                pauseAutoRejoinBigBtn.text = "⏸ PAUSE"
                pauseAutoRejoinBigBtn.setPalette(
                    intArrayOf(Color.parseColor("#B45309"), Color.parseColor("#D97706"), Color.parseColor("#92400E")),
                    CyberPalettes.AMBER_GOLD
                )
            }
        }

        if (rjRunning) {
            if (blackConsoleContainer.visibility != View.VISIBLE) {
                rootLayout.blackoutMode = true
                window.statusBarColor = Color.parseColor("#020409")
                window.navigationBarColor = Color.parseColor("#020409")
                normalHudContainer.visibility = View.GONE
                blackConsoleContainer.visibility = View.VISIBLE
            }
        } else {
            if (normalHudContainer.visibility != View.VISIBLE) {
                rootLayout.blackoutMode = false
                window.statusBarColor = Color.parseColor("#050814")
                window.navigationBarColor = Color.parseColor("#050814")
                blackConsoleContainer.visibility = View.GONE
                normalHudContainer.visibility = View.VISIBLE
            }
        }
    }

    private fun refreshTelemetry() {
        val now = System.currentTimeMillis()
        val slots = Rejoiner.slots.values.sortedBy { it.pkg }
        val activeCount = slots.count { it.status == "ACTIVE" }

        val ramPctVal = readRamPercentFast()
        arcGauge.ramPct = ramPctVal
        arcGauge.activeSlots = activeCount
        arcGauge.totalSlots = slots.size.coerceAtLeast(1)
        arcGauge.invalidate()

        val logDump = PilotCore.getLogs().takeLast(80).joinToString("\n").ifBlank { "Waiting for events..." }
        if (logDump != lastNormalLogText) {
            lastNormalLogText = logDump
            telemetryText.text = logDump
            if (currentTab == 2) {
                consolePane.post { consolePane.fullScroll(View.FOCUS_DOWN) }
            }
        }

        if (Rejoiner.isRunning()) {
            val pauseSuffix = if (Rejoiner.isPaused()) " • PAUSED" else ""
            blackHeaderStatsTv.text = "$activeCount/${slots.size} ONLINE  •  RAM ${ramPctVal.toInt()}%$pauseSuffix"
            val blackStream = PilotCore.getLogs().takeLast(80).joinToString("\n").ifBlank { "Starting clones..." }
            if (blackStream != lastBlackLogText) {
                lastBlackLogText = blackStream
                blackEventLogTv.text = blackStream
                blackLogScrollView.post { blackLogScrollView.fullScroll(View.FOCUS_DOWN) }
            }

            val displaySlots = slots.filter { it.username.isNotBlank() || it.status != "EMPTY" }.ifEmpty { slots }
            val newCardsSig = displaySlots.joinToString("|") { s ->
                val pingBucket = if (s.lastPingMs > 0L) ((now - s.lastPingMs) / 3000L).toString() else "w"
                "${s.pkg}:${s.username}:${s.status}:${s.gameState}:${s.fps}:${s.pingMs}:${s.memMb}:${s.placeId}:${s.reportedOnline}:$pingBucket"
            }
            if (newCardsSig != lastBlackCardsSig) {
                lastBlackCardsSig = newCardsSig
                blackCardsContainer.removeAllViews()
                if (displaySlots.isEmpty()) {
                    blackCardsContainer.addView(buildEmptySlotBanner("No Roblox clone accounts detected yet."))
                } else {
                    for (s in displaySlots) {
                        blackCardsContainer.addView(buildLiveSlotCard(s, now, isBlackout = true))
                    }
                }
            }
            return
        }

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
            background = solidCardBg("#080D1B", "#1E2D4A", radiusDp = 12)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            addView(TextView(this@MainActivity).apply {
                text = "🛰️  $msg"
                textSize = 11.5f
                setTypeface(Typeface.MONOSPACE)
                setTextColor(Color.parseColor("#94A3B8"))
                gravity = Gravity.CENTER
            })
        }
    }

    private fun buildLiveSlotCard(s: CloneSlot, now: Long, isBlackout: Boolean): LinearLayout {
        val isLoggedOut = s.status == "LOGGED_OUT" || s.status == "REVOKED"
        val isEmpty = s.status == "EMPTY" && s.username.isBlank()
        val isOnline = !isLoggedOut && !isEmpty &&
            (s.reportedOnline || (s.lastPingMs > 0L && (now - s.lastPingMs) < 45_000L))

        val accentHex = when {
            isLoggedOut -> "#EF4444"
            isEmpty -> "#64748B"
            s.paused || s.status == "COOLDOWN" -> "#F59E0B"
            isOnline -> "#22C55E"
            s.status == "OFFLINE" -> "#F43F5E"
            else -> "#38BDF8"
        }
        val badgeBgHex = when {
            isLoggedOut || s.status == "OFFLINE" -> "#3B0A14"
            isEmpty -> "#1E293B"
            s.paused || s.status == "COOLDOWN" -> "#3B2306"
            isOnline -> "#06351E"
            else -> "#0A2842"
        }
        val statusBadgeText = when {
            isLoggedOut -> "LOGGED OUT"
            isEmpty -> "EMPTY"
            s.paused -> "PAUSED"
            s.status == "COOLDOWN" -> "268 COOLDOWN"
            isOnline -> "ONLINE • ${s.gameState.uppercase()}"
            s.status == "OFFLINE" -> "REJOINING"
            else -> s.gameState.uppercase()
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = solidCardBg(if (isBlackout) "#080D1A" else "#0C1326", accentHex, radiusDp = 12)
            setPadding(dp(10), dp(9), dp(12), dp(9))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        // Left glowing accent indicator bar
        val bar = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(accentHex))
                cornerRadius = dp(4).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(38)).apply { rightMargin = dp(10) }
        }
        card.addView(bar)

        val contentCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        // Top row: Username + Slot tag + Colored Status Pill
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val uName = s.username.ifBlank { "(Empty Slot)" }
        val slotTag = s.pkg.removePrefix("com.roblox.")
        topRow.addView(TextView(this).apply {
            text = "$uName  [$slotTag]"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topRow.addView(TextView(this).apply {
            text = statusBadgeText
            textSize = 9.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor(accentHex))
            background = solidCardBg(badgeBgHex, accentHex, radiusDp = 20)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        })
        contentCol.addView(topRow)

        // Bottom metrics row
        val pingAgoStr = when {
            isLoggedOut || isEmpty -> "—"
            s.lastPingMs > 0L -> "${(now - s.lastPingMs) / 1000L}s ago"
            else -> "waiting"
        }
        val placeStr = if (isLoggedOut || isEmpty) "—" else s.placeId.ifBlank { "Auto" }
        val ramStr = if (s.memMb > 0) "${s.memMb}MB" else "—"
        contentCol.addView(TextView(this).apply {
            text = "⚡ ${s.fps} FPS  •  📡 ${s.pingMs}ms  •  💾 $ramStr  •  🎮 $placeStr  ($pingAgoStr)"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, 0)
        })

        card.addView(contentCol)
        return card
    }

    private fun loadFieldsFromPrefs() {
        isPopulatingFields = true
        try {
            val cfg = Rejoiner.loadConfig(this)
            cachedRjEnabled = cfg.enabled
            tokenInput.setText(PilotCore.getToken(this))
            allowedIdsInput.setText(PilotCore.getAllowedIdsRaw(this))
            cloudInput.setText(PilotCore.getCloud(this))
            updateUrlInput.setText(PilotCore.getUpdateUrl(this))
            autoStartBotSwitch.isChecked = PilotCore.shouldAutoStart(this)

            webhookUrlInput.setText(PilotCore.getWebhookUrl(this))
            autoSs5MinSwitch.isChecked = PilotCore.getAutoSsEnabled(this)

            autoRejoinSwitch.isChecked = cfg.enabled
            placeIdInput.setText(cfg.targetPlaceId)
            vipInput.setText(cfg.privateServerLinks)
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
        if (isPopulatingFields) return
        val cloud = cloudInput.text.toString().trim().ifBlank { PilotCore.getCloud(this) }
        val tok = tokenInput.text.toString().trim()
        val ids = allowedIdsInput.text.toString().trim()
        val upd = updateUrlInput.text.toString().trim()
        val wh = webhookUrlInput.text.toString().trim()
        val autoSs = autoSs5MinSwitch.isChecked
        val wantAutoBot = autoStartBotSwitch.isChecked || PilotCore.cleanBotToken(tok).length >= 30
        val wantRj = autoRejoinSwitch.isChecked
        cachedRjEnabled = wantRj

        PilotCore.setShouldAutoStart(this, wantAutoBot)

        val prev = Rejoiner.loadConfig(this)
        Rejoiner.saveConfig(
            this,
            prev.copy(
                enabled = wantRj,
                autoStartOnBoot = wantAutoBot,
                targetPlaceId = placeIdInput.text.toString().trim(),
                privateServerLinks = vipInput.text.toString().trim(),
                fpsOptimization = fpsSwitch.isChecked,
                render3dOff = render3dSwitch.isChecked,
                nousigiKeyPath = keyPathInput.text.toString().trim(),
                autoGetDeltaKey = deltaSwitch.isChecked,
                deltaPlatoUrl = deltaUrlInput.text.toString().trim()
            )
        )
        PilotCore.saveConfig(this, cloud, tok, ids, PilotCore.getSsChannel(this), upd, webhookUrl = wh, autoSs5Min = autoSs)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun solidCardBg(fillHex: String, strokeHex: String, radiusDp: Int = 12) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun neonCardBg(
        fillHex: String,
        sweepColors: IntArray,
        radiusDp: Int = 16,
        strokeDp: Float = 1.4f,
        withGlow: Boolean = false
    ) = AnimatedNeonCardDrawable(
        clock = flowClock,
        fillColor = Color.parseColor(fillHex),
        sweepColors = sweepColors,
        cornerRadiusPx = dp(radiusDp).toFloat(),
        strokeWidthPx = dpf(strokeDp),
        withGlow = withGlow,
        withTopHighlight = true
    )

    private fun makeCard(header: String, borderPalette: IntArray = CyberPalettes.SUBTLE_GLASS, glow: Boolean = false): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = neonCardBg("#CC0B1122", borderPalette, radiusDp = 16, strokeDp = if (glow) 1.5f else 1.1f, withGlow = glow)
            setPadding(dp(14), dp(12), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
            addView(TextView(this@MainActivity).apply {
                text = header
                textSize = 10.5f
                letterSpacing = 0.06f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor("#38BDF8"))
                setPadding(0, 0, 0, dp(8))
            })
        }

    private fun makeLabel(t: String) = TextView(this).apply {
        text = t
        textSize = 11f
        setTextColor(Color.parseColor("#94A3B8"))
        setPadding(0, dp(6), 0, dp(4))
    }

    private fun makeInput(hintText: String, password: Boolean = false) = EditText(this).apply {
        hint = hintText
        setHintTextColor(Color.parseColor("#64748B"))
        setTextColor(Color.parseColor("#F8FAFC"))
        textSize = 12f
        background = solidCardBg("#070B16", "#263859", radiusDp = 12)
        setPadding(dp(12), dp(11), dp(12), dp(11))
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) }
    }

    private fun makeSwitch(label: String) = Switch(this).apply {
        text = label
        textSize = 12f
        setTextColor(Color.parseColor("#E2E8F0"))
        setPadding(dp(2), dp(8), dp(2), dp(6))
    }

    private fun makeTabBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        letterSpacing = 0.04f
        isAllCaps = false
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(4) }
        setOnClickListener { onClick() }
    }

    private fun makeSmallBtn(
        label: String,
        fillHex: String,
        accentHex: String = fillHex,
        isLast: Boolean = false,
        onClick: () -> Unit
    ) = NeonActionButton(
        context = this,
        clock = flowClock,
        gradientColors = intArrayOf(Color.parseColor(fillHex), Color.parseColor("#0B1120")),
        borderColors = intArrayOf(Color.parseColor(accentHex), Color.parseColor("#1E293B"), Color.parseColor(accentHex)),
        cornerRadiusPx = dp(12).toFloat(),
        animateFlow = true
    ).apply {
        text = label
        textSize = 10f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(6), dp(4), dp(6), dp(4))
        layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            if (!isLast) rightMargin = dp(6)
        }
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
