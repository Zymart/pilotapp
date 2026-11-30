package com.pilot.bot

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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

/** Custom Tactical Arc Telemetry Gauge (RAM % + Active Slots) */
class TelemetryArcView(context: Context) : View(context) {
    var ramPct: Float = 0f
    var activeSlots: Int = 0
    var totalSlots: Int = 4

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        color = Color.parseColor("#1E293B")
        strokeCap = Paint.Cap.ROUND
    }
    private val ramPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        color = Color.parseColor("#06B6D4")
        strokeCap = Paint.Cap.ROUND
    }
    private val slotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        color = Color.parseColor("#10B981")
        strokeCap = Paint.Cap.ROUND
    }
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = 24f
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 15f
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h = height.toFloat()
        val r = (h * 0.36f).coerceAtMost(48f)
        val cy = h * 0.52f

        val cx1 = width * 0.25f
        val rect1 = RectF(cx1 - r, cy - r, cx1 + r, cy + r)
        canvas.drawArc(rect1, 135f, 270f, false, trackPaint)
        ramPaint.color = when {
            ramPct > 85f -> Color.parseColor("#EF4444")
            ramPct > 70f -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#06B6D4")
        }
        canvas.drawArc(rect1, 135f, (ramPct.coerceIn(0f, 100f) / 100f) * 270f, false, ramPaint)
        canvas.drawText("${ramPct.toInt()}%", cx1, cy + 7f, numPaint)
        canvas.drawText("RAM", cx1, cy + r + 14f, subPaint)

        val cx2 = width * 0.75f
        val rect2 = RectF(cx2 - r, cy - r, cx2 + r, cy + r)
        canvas.drawArc(rect2, 135f, 270f, false, trackPaint)
        val ratio = if (totalSlots > 0) (activeSlots.toFloat() / totalSlots.toFloat()).coerceIn(0f, 1f) else 0f
        canvas.drawArc(rect2, 135f, ratio * 270f, false, slotPaint)
        canvas.drawText("$activeSlots/$totalSlots", cx2, cy + 7f, numPaint)
        canvas.drawText("SLOTS", cx2, cy + r + 14f, subPaint)
    }
}

class MainActivity : Activity() {
    private val uiHandler = Handler(Looper.getMainLooper())
    private var currentTab = 0 // 0 = FLEET, 1 = CONFIG, 2 = CONSOLE
    private var pausedAtMs = 0L
    private var isPopulatingFields = false

    private lateinit var rootLayout: LinearLayout
    private lateinit var normalHudContainer: LinearLayout
    private lateinit var blackConsoleContainer: LinearLayout
    private lateinit var blackHeaderStatsTv: TextView
    private lateinit var blackCardsContainer: LinearLayout
    private lateinit var blackLogScrollView: ScrollView
    private lateinit var blackEventLogTv: TextView
    private lateinit var stopAutoRejoinBigBtn: Button
    private lateinit var pauseAutoRejoinBigBtn: Button

    private lateinit var rejoinPowerBtn: Button
    private lateinit var statusPill: TextView
    private lateinit var cloudBadge: TextView
    private lateinit var arcGauge: TelemetryArcView
    private lateinit var keyStatusText: TextView
    private lateinit var slotMatrixContainer: LinearLayout
    private lateinit var telemetryText: TextView

    private lateinit var tabFleetBtn: Button
    private lateinit var tabConfigBtn: Button
    private lateinit var tabConsoleBtn: Button
    private lateinit var fleetPane: ScrollView
    private lateinit var configPane: ScrollView
    private lateinit var consolePane: ScrollView

    // Identity & Sync Code inputs
    private lateinit var syncCodeInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var allowedIdsInput: EditText
    private lateinit var cloudInput: EditText
    private lateinit var updateUrlInput: EditText
    private lateinit var autoStartBotSwitch: Switch

    // 5-Key Host Mode inputs
    private lateinit var keyHostSwitch: Switch
    private lateinit var hostActionsContainer: LinearLayout
    private lateinit var nousigiGetUrlInput: EditText
    private lateinit var hostPoolSummaryTv: TextView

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
            syncPowerButton()
            refreshTelemetry()
            uiHandler.postDelayed(this, 1200L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching { window.decorView.setLayerType(View.LAYER_TYPE_SOFTWARE, null) }

        PilotCore.tryAutoSeedFromDisk(this)
        cachedRjEnabled = Rejoiner.loadConfig(this).enabled
        buildHud()
        loadFieldsFromPrefs()

        ensureBotAutoConnected(requestOverlay = true)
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
        KeyAutomator.setAppForeground(true)
        cachedRjEnabled = Rejoiner.loadConfig(this).enabled
        ensureBotAutoConnected(requestOverlay = false)
        refreshHostPoolSummary()
        syncPowerButton()
        if (::rootLayout.isInitialized) {
            rootLayout.invalidate()
        }
    }

    override fun onPause() {
        pausedAtMs = System.currentTimeMillis()
        KeyAutomator.setAppForeground(false)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        saveFieldsSilent()
        resetRenderCaches()
        buildHud()
        loadFieldsFromPrefs()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(autoConnectRunnable)
        uiHandler.removeCallbacks(refreshTick)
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
        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#060B14"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }

        // --- 1. STANDARD FLEET / CONFIG / CONSOLE HUD ---
        normalHudContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = cardBg("#0D1526", "#1E293B")
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            text = "PILOT // FLEET COMMAND"
            textSize = 14f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        cloudBadge = TextView(this).apply {
            text = "${PilotCore.getCloud(this@MainActivity)} • ${PilotCore.APP_VERSION}"
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#38BDF8"))
        }
        titleCol.addView(title)
        titleCol.addView(cloudBadge)

        statusPill = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        header.addView(titleCol)
        header.addView(statusPill)
        normalHudContainer.addView(header)

        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8); bottomMargin = dp(8) }
        }
        tabFleetBtn = makeTabBtn("⚡ FLEET") { switchTab(0) }
        tabConfigBtn = makeTabBtn("⚙️ CONFIG") { switchTab(1) }
        tabConsoleBtn = makeTabBtn("📟 CONSOLE") { switchTab(2) }
        dock.addView(tabFleetBtn)
        dock.addView(tabConfigBtn)
        dock.addView(tabConsoleBtn)
        normalHudContainer.addView(dock)

        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        fleetPane = ScrollView(this).apply { addView(buildFleetTab()) }
        configPane = ScrollView(this).apply { addView(buildConfigTab()) }
        consolePane = ScrollView(this).apply { addView(buildConsoleTab()) }

        frame.addView(fleetPane)
        frame.addView(configPane)
        frame.addView(consolePane)
        normalHudContainer.addView(frame)

        // --- 2. PITCH-BLACK AUTO-REJOINER CONSOLE MODE ---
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
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        // 1. Top Stop Button
        stopAutoRejoinBigBtn = Button(this).apply {
            text = "■  STOP AUTO-REJOINER (STOP ALL)"
            textSize = 12.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = cardBg("#991B1B", "#EF4444")
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                bottomMargin = dp(6)
            }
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
        wrap.addView(stopAutoRejoinBigBtn)

        // 2. Pause / Resume Button directly below Stop Button
        pauseAutoRejoinBigBtn = Button(this).apply {
            text = "⏸  PAUSE AUTO-REJOINER"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = cardBg("#B45309", "#F59E0B")
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                bottomMargin = dp(6)
            }
            setOnClickListener {
                val nextPaused = !Rejoiner.isPaused()
                Rejoiner.setPaused(nextPaused)
                syncPowerButton()
                toast(if (nextPaused) "Auto-Rejoiner paused (clones stay open)" else "Auto-Rejoiner resumed!")
            }
        }
        wrap.addView(pauseAutoRejoinBigBtn)

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg("#05080F", "#1E293B")
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        val liveBadge = TextView(this).apply {
            text = "● AUTO-REJOINER CONSOLE"
            textSize = 11.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#22C55E"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        blackHeaderStatsTv = TextView(this).apply {
            text = "SYNCING..."
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, dp(8), 0)
        }
        val dockTopBtn = Button(this).apply {
            text = "🪟 DOCK TOP"
            textSize = 9.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = cardBg("#0F172A", "#334155")
            setPadding(dp(8), dp(2), dp(8), dp(2))
            minHeight = 0
            minWidth = 0
            setOnClickListener {
                Thread {
                    val n = Rejoiner.arrangeTopClones(this@MainActivity)
                    uiHandler.post { toast("Docked $n clone(s) on top") }
                }.start()
            }
        }
        topBar.addView(liveBadge)
        topBar.addView(blackHeaderStatsTv)
        topBar.addView(dockTopBtn)
        wrap.addView(topBar)

        val cardsScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f)
        }
        blackCardsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        cardsScroll.addView(blackCardsContainer)
        wrap.addView(cardsScroll)

        val logShell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#04070D", "#1E293B")
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(4)
            }
        }
        logShell.addView(TextView(this).apply {
            text = "CONSOLE // AUTO-SCROLL LIVE STREAM"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, 0, dp(4))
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
            btn.background = if (active) cardBg("#0284C7", "#38BDF8") else cardBg("#0F172A", "#1E293B")
            btn.setTextColor(if (active) Color.WHITE else Color.parseColor("#94A3B8"))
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

        val reactorCard = makeCard("AUTO-REJOINER & SYSTEM TELEMETRY")

        rejoinPowerBtn = Button(this).apply {
            textSize = 12.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46))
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

        arcGauge = TelemetryArcView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(105)).apply {
                topMargin = dp(8)
            }
        }
        reactorCard.addView(arcGauge)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        row1.addView(makeSmallBtn("🔁 REJOIN ACTIVE", "#1D4ED8") {
            saveFieldsSilent()
            Thread { Rejoiner.killAllAndStaggeredRejoin(this, "HUD button") }.start()
            toast("Rejoining logged-in clones only")
        })
        row1.addView(makeSmallBtn("🪟 ARRANGE 2×2", "#0369A1") {
            Thread {
                val n = PilotCore.arrange2x2(this)
                uiHandler.post { toast("Arranged $n logged-in clone(s)") }
            }.start()
        })
        row1.addView(makeSmallBtn("🧹 CLEAN .BAK", "#334155") {
            Thread {
                val n = KeyAutomator.cleanBakFiles()
                uiHandler.post { toast("Removed $n .bak file(s)") }
            }.start()
        })
        reactorCard.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        row2.addView(makeSmallBtn("🔑 SET NOUSIGI", "#6D28D9") { showNousigiKeyDialog() })
        row2.addView(makeSmallBtn("⏳ DELTA KEY", "#0F766E") {
            saveFieldsSilent()
            KeyAutomator.startDeltaRenewal(this)
            toast("Testing Classic Baseplate (${KeyAutomator.BASEPLATE_PLACE_ID})...")
        })
        row2.addView(makeSmallBtn("📋 PASTE KEY", "#B45309") {
            saveFieldsSilent()
            Thread {
                val clip = KeyAutomator.readClipboard(this)
                val (_, msg) = KeyAutomator.applyManualKey(this, clip)
                uiHandler.post { toast(msg.replace("`", "").replace("*", "")) }
            }.start()
        })
        reactorCard.addView(row2)
        col.addView(reactorCard)

        val keyCard = makeCard("KEY WATCHER & EXECUTOR STATUS")
        keyStatusText = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            text = "IDLE"
        }
        keyCard.addView(keyStatusText)
        col.addView(keyCard)

        val matrixCard = makeCard("ROBLOX CLONE SLOT MATRIX")
        slotMatrixContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        matrixCard.addView(slotMatrixContainer)
        col.addView(matrixCard)

        return col
    }

    private fun buildConfigTab(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val idCard = makeCard("ALL-IN-ONE SYNC CODE & BOT IDENTITY (AUTO-CONNECTS)")
        syncCodeInput = makeInput("Paste XXXXXXX-... Sync Code (auto-connects & starts Auto-Rejoiner)")
        val codeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        codeRow.addView(makeSmallBtn("APPLY CODE", "#15803D") {
            val code = syncCodeInput.text.toString().trim()
            if (code.isEmpty()) {
                toast("Paste a sync code first")
            } else {
                Thread {
                    val (ok, _) = PilotCore.applyCode(this, code, startSvc = true, forceStartRejoiner = true)
                    uiHandler.post {
                        if (ok) {
                            loadFieldsFromPrefs()
                            cachedRjEnabled = true
                            ensureBotAutoConnected(requestOverlay = true)
                            Rejoiner.start(this)
                            syncPowerButton()
                            toast("Config applied — Bot connected & Auto-Rejoiner started!")
                        } else {
                            toast("Invalid sync code")
                        }
                    }
                }.start()
            }
        })
        codeRow.addView(makeSmallBtn("COPY FULL CONFIG", "#334155") {
            saveFieldsSilent()
            val code = PilotCore.makeCode(this, autoRoot = true)
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("PilotSync", code))
            toast("Full config sync code copied!")
        })

        tokenInput = makeInput("Discord Bot Token (auto-connects as soon as pasted)", password = true)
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

        allowedIdsInput = makeInput("Allowed User/Role IDs (comma-separated)")
        cloudInput = makeInput("Cloud Phone Name (e.g. Cloud Phone 30)")
        val nameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        nameRow.addView(makeSmallBtn("✏️ APPLY NAME", "#0284C7") {
            val newName = cloudInput.text.toString().trim()
            if (newName.isEmpty()) {
                toast("Enter a Cloud Phone Name first")
            } else {
                PilotCore.setCloudName(this, newName)
                saveFieldsSilent()
                cloudBadge.text = "${PilotCore.getCloud(this)} • ${PilotCore.APP_VERSION}"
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
        idCard.addView(allowedIdsInput)
        idCard.addView(cloudInput)
        idCard.addView(nameRow)
        idCard.addView(updateUrlInput)
        idCard.addView(autoStartBotSwitch)
        col.addView(idCard)

        val hostCard = makeCard("👑 5-KEY HOST MODE (1 HOST → 5 UGPHONES)")
        keyHostSwitch = makeSwitch("Turn On as Key Host (Manages 5 Nousigi Keys)")
        keyHostSwitch.setOnCheckedChangeListener { _, isChecked ->
            PilotCore.setKeyHostFlag(this, isChecked)
            hostActionsContainer.visibility = if (isChecked) View.VISIBLE else View.GONE
            refreshHostPoolSummary()
        }
        hostCard.addView(keyHostSwitch)

        hostActionsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (PilotCore.isKeyHost(this@MainActivity)) View.VISIBLE else View.GONE
        }

        hostActionsContainer.addView(TextView(this).apply {
            text = "1) Login to Discord & Linkvertise in Chrome first, then tap Start Get Nousigi Key:"
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(6))
        })

        val loginRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        loginRow.addView(makeSmallBtn("💬 1. LOGIN DISCORD", "#4F46E5") {
            KeyAutomator.openChromeUrl("https://discord.com/login")
            toast("Opened Discord login in Chrome")
        })
        loginRow.addView(makeSmallBtn("🔗 2. LOGIN LINKVERTISE", "#D97706") {
            KeyAutomator.openChromeUrl("https://publisher.linkvertise.com/login")
            toast("Opened Linkvertise login in Chrome")
        })
        hostActionsContainer.addView(loginRow)

        nousigiGetUrlInput = makeInput("Nousigi Key Portal / Discord Link (default: getkey.nousigi.com)")

        val genRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        genRow.addView(makeSmallBtn("🔑 3. START GET NOUSIGI KEY", "#15803D") {
            saveFieldsSilent()
            val portalUrl = nousigiGetUrlInput.text.toString().trim().ifBlank { "https://getkey.nousigi.com/" }
            KeyAutomator.startNousigiKeyGeneration(this, portalUrl)
            toast("Starting Nousigi Key Generator (5-Key Host Pool)...")
        })
        genRow.addView(makeSmallBtn("📡 SEND TO 4 PHONES", "#0284C7") {
            val ch = PilotCore.getSsChannel(this)
            if (ch.isEmpty()) {
                toast("Run !sschannel in Discord first so Host knows the channel")
            } else {
                Thread {
                    PilotCore.triggerDistributeFromHud(this)
                    uiHandler.post { toast("Triggered !distributekeys in Discord!") }
                }.start()
            }
        })

        hostPoolSummaryTv = TextView(this).apply {
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(8), 0, 0)
        }

        hostActionsContainer.addView(nousigiGetUrlInput)
        hostActionsContainer.addView(genRow)
        hostActionsContainer.addView(hostPoolSummaryTv)
        hostCard.addView(hostActionsContainer)
        col.addView(hostCard)

        val rjCard = makeCard("REJOINER & PERFORMANCE")
        autoRejoinSwitch = makeSwitch("Enable Auto-Rejoin Watchdog (Also resumes after reboot if ON)")
        rjCard.addView(autoRejoinSwitch)
        rjCard.addView(makeLabel("Famous Game Preset"))
        gameSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                Rejoiner.FAMOUS_GAMES.map { "${it.name}${if (it.placeId.isNotEmpty() && it.placeId != "CUSTOM") " (${it.placeId})" else ""}" }
            )
            setBackgroundColor(Color.parseColor("#1E293B"))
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

        val keyCard = makeCard("KEY PATHS & DELTA PLATORELAY")
        keyPathInput = makeInput("Nousigi Key File Path (auto-detected if blank)")
        deltaSwitch = makeSwitch("Test Baseplate & Open Chrome on Missing Delta Key")
        deltaUrlInput = makeInput("Saved PlatoRelay URL (auto-caught on Receive Key)")
        keyCard.addView(keyPathInput)
        keyCard.addView(deltaSwitch)
        keyCard.addView(deltaUrlInput)

        val saveBtn = Button(this).apply {
            text = "SAVE ALL SETTINGS & SYNC"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = cardBg("#0284C7", "#38BDF8")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            setOnClickListener {
                saveFieldsSilent()
                ensureBotAutoConnected(requestOverlay = false)
                cloudBadge.text = "${PilotCore.getCloud(this@MainActivity)} • ${PilotCore.APP_VERSION}"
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
        val logCard = makeCard("LIVE SYSTEM TELEMETRY STREAM")
        telemetryText = TextView(this).apply {
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE)
            setTextColor(Color.parseColor("#CBD5E1"))
            text = "Waiting for events..."
        }
        logCard.addView(telemetryText)
        col.addView(logCard)
        return col
    }

    private fun showNousigiKeyDialog() {
        val rep = KeyAutomator.inspectNousigiKey(this)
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
                    val (ok, msg) = KeyAutomator.updateNousigiKeyEverywhere(this, newKey)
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
            statusPill.text = "● BOT AUTO-CONNECTED"
            statusPill.setTextColor(Color.parseColor("#4ADE80"))
            statusPill.background = cardBg("#052E16", "#166534")
        } else if (hasToken) {
            statusPill.text = "⏳ CONNECTING BOT..."
            statusPill.setTextColor(Color.parseColor("#38BDF8"))
            statusPill.background = cardBg("#0C4A6E", "#0284C7")
        } else {
            statusPill.text = "○ ADD TOKEN IN CONFIG"
            statusPill.setTextColor(Color.parseColor("#94A3B8"))
            statusPill.background = cardBg("#0F172A", "#334155")
        }

        val rjRunning = Rejoiner.isRunning()
        val rjPaused = Rejoiner.isPaused()
        val rjArmed = rjRunning || cachedRjEnabled
        if (!botOnline) {
            rejoinPowerBtn.text = "🔒 AUTO-REJOIN (NEEDS BOT TOKEN)"
            rejoinPowerBtn.background = cardBg("#1E293B", "#475569")
        } else if (rjRunning) {
            rejoinPowerBtn.text = if (rjPaused) "⏸ AUTO-REJOINER PAUSED" else "■ STOP AUTO-REJOINER"
            rejoinPowerBtn.background = cardBg("#B45309", "#FBBF24")
        } else if (rjArmed) {
            rejoinPowerBtn.text = "⏳ AUTO-REJOIN ARMED"
            rejoinPowerBtn.background = cardBg("#0369A1", "#38BDF8")
        } else {
            rejoinPowerBtn.text = "▶ START AUTO-REJOINER"
            rejoinPowerBtn.background = cardBg("#1D4ED8", "#60A5FA")
        }

        if (::pauseAutoRejoinBigBtn.isInitialized) {
            if (rjPaused) {
                pauseAutoRejoinBigBtn.text = "▶  RESUME AUTO-REJOINER"
                pauseAutoRejoinBigBtn.background = cardBg("#15803D", "#22C55E")
            } else {
                pauseAutoRejoinBigBtn.text = "⏸  PAUSE AUTO-REJOINER"
                pauseAutoRejoinBigBtn.background = cardBg("#B45309", "#F59E0B")
            }
        }

        if (rjRunning) {
            if (blackConsoleContainer.visibility != View.VISIBLE) {
                rootLayout.setBackgroundColor(Color.BLACK)
                normalHudContainer.visibility = View.GONE
                blackConsoleContainer.visibility = View.VISIBLE
            }
        } else {
            if (normalHudContainer.visibility != View.VISIBLE) {
                rootLayout.setBackgroundColor(Color.parseColor("#060B14"))
                blackConsoleContainer.visibility = View.GONE
                normalHudContainer.visibility = View.VISIBLE
            }
        }
    }

    private fun refreshHostPoolSummary() {
        if (!::hostPoolSummaryTv.isInitialized) return
        val pool = PilotCore.getKeyPool(this)
        if (pool.isEmpty()) {
            hostPoolSummaryTv.text = "Host Pool: 0/5 keys stored."
        } else {
            val lines = pool.joinToString("\n") { e ->
                val owner = e.assignedCloud.ifBlank { "Free" }
                val masked = if (e.key.length > 10) "${e.key.take(5)}...${e.key.takeLast(4)}" else e.key
                "[${e.slot}/5] $masked -> $owner"
            }
            hostPoolSummaryTv.text = "Host Pool (${pool.size}/5):\n$lines"
        }
    }

    private fun refreshTelemetry() {
        val active = KeyAutomator.isRunning()
        keyStatusText.text = KeyAutomator.getLiveStatusText()
        keyStatusText.setTextColor(Color.parseColor(if (active) "#FBBF24" else "#38BDF8"))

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

        // Update Pitch-Black Rejoiner Console UI when active
        if (Rejoiner.isRunning()) {
            val pauseSuffix = if (Rejoiner.isPaused()) " • PAUSED" else ""
            blackHeaderStatsTv.text = "$activeCount/${slots.size} ONLINE • RAM ${ramPctVal.toInt()}%$pauseSuffix"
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
                    blackCardsContainer.addView(TextView(this).apply {
                        text = "No Roblox clone accounts detected."
                        textSize = 11f
                        setTypeface(Typeface.MONOSPACE)
                        setTextColor(Color.parseColor("#64748B"))
                        setPadding(dp(4), dp(8), dp(4), dp(8))
                    })
                } else {
                    for (s in displaySlots) {
                        val isLoggedOut = s.status == "LOGGED_OUT" || s.status == "REVOKED"
                        val isEmpty = s.status == "EMPTY" && s.username.isBlank()
                        val isOnline = !isLoggedOut && !isEmpty &&
                            (s.reportedOnline || (s.lastPingMs > 0L && (now - s.lastPingMs) < 45_000L))

                        val borderHex = when {
                            isLoggedOut -> "#EF4444"
                            isEmpty -> "#475569"
                            s.paused || s.status == "COOLDOWN" -> "#F59E0B"
                            isOnline -> "#22C55E"
                            s.status == "OFFLINE" -> "#EF4444"
                            else -> "#38BDF8"
                        }
                        val statusBadge = when {
                            isLoggedOut -> "🔴 Logged Out"
                            isEmpty -> "⚪ Empty"
                            s.paused -> "⏸️ PAUSED"
                            s.status == "COOLDOWN" -> "🛡️ 268 COOLDOWN"
                            isOnline -> "🟢 ONLINE • ${s.gameState}"
                            s.status == "OFFLINE" -> "🔴 REJOINING • ${s.gameState}"
                            else -> "🔵 ${s.gameState.uppercase()}"
                        }

                        val card = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            background = cardBg("#060A12", borderHex)
                            setPadding(dp(11), dp(8), dp(11), dp(8))
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(6) }
                        }

                        val uName = s.username.ifBlank { "(Empty Slot)" }
                        val slotTag = s.pkg.removePrefix("com.roblox.")
                        val pingAgoStr = when {
                            isLoggedOut || isEmpty -> "—"
                            s.lastPingMs > 0L -> "${(now - s.lastPingMs) / 1000L}s ago"
                            else -> "Waiting..."
                        }
                        val placeStr = if (isLoggedOut || isEmpty) "—" else s.placeId.ifBlank { "Auto" }
                        val ramStr = if (s.memMb > 0) "${s.memMb} MB" else "—"

                        card.addView(TextView(this).apply {
                            text = "User        : $uName  [$slotTag]"
                            textSize = 11.5f
                            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                            setTextColor(Color.parseColor("#F8FAFC"))
                        })
                        card.addView(TextView(this).apply {
                            text = "Status      : $statusBadge"
                            textSize = 11f
                            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                            setTextColor(Color.parseColor(borderHex))
                        })
                        card.addView(TextView(this).apply {
                            text = "FPS         : ${s.fps} FPS   •   Ping : ${s.pingMs} ms"
                            textSize = 10.5f
                            setTypeface(Typeface.MONOSPACE)
                            setTextColor(Color.parseColor("#38BDF8"))
                        })
                        card.addView(TextView(this).apply {
                            text = "Latest Ping : $pingAgoStr   •   Place : $placeStr   •   RAM : $ramStr"
                            textSize = 10f
                            setTypeface(Typeface.MONOSPACE)
                            setTextColor(Color.parseColor("#94A3B8"))
                        })

                        blackCardsContainer.addView(card)
                    }
                }
            }
            return
        }

        // Standard Fleet Tab Slot Matrix
        val newMatrixSig = slots.joinToString("|") { s ->
            val pingBucket = if (s.lastPingMs > 0L) ((now - s.lastPingMs) / 3000L).toString() else "n"
            "${s.pkg}:${s.username}:${s.status}:${s.gameState}:${s.fps}:${s.pingMs}:${s.memMb}:$pingBucket"
        }
        if (newMatrixSig != lastNormalMatrixSig) {
            lastNormalMatrixSig = newMatrixSig
            slotMatrixContainer.removeAllViews()
            if (slots.isEmpty()) {
                slotMatrixContainer.addView(TextView(this).apply {
                    text = "No com.roblox.clien* clones detected."
                    textSize = 11f
                    setTextColor(Color.parseColor("#64748B"))
                })
            } else {
                for (s in slots) {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = cardBg("#0B1220", "#1E293B")
                        setPadding(dp(10), dp(7), dp(10), dp(7))
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }
                    val dotColor = when (s.status) {
                        "ACTIVE" -> "#22C55E"
                        "PAUSED", "COOLDOWN", "NO_DELTA_KEY" -> "#F59E0B"
                        "LOGGED_OUT", "REVOKED", "OFFLINE" -> "#EF4444"
                        else -> "#475569"
                    }
                    val dot = TextView(this).apply {
                        text = "● "
                        textSize = 13f
                        setTextColor(Color.parseColor(dotColor))
                    }
                    val infoCol = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    val nameTv = TextView(this).apply {
                        val u = s.username.ifBlank { "(Empty Slot)" }
                        text = "$u  [${s.pkg.removePrefix("com.roblox.")}]"
                        textSize = 11.5f
                        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                        setTextColor(Color.parseColor("#F1F5F9"))
                    }
                    val subTv = TextView(this).apply {
                        val pingAgo = if (s.lastPingMs > 0) "${(now - s.lastPingMs) / 1000}s ago" else "no ping"
                        val stateLabel = if (s.status == "LOGGED_OUT" || s.status == "REVOKED") "Logged Out" else "${s.status} • ${s.gameState}"
                        text = "$stateLabel • ${s.fps} FPS • ${s.pingMs}ms • ${s.memMb}MB ($pingAgo)"
                        textSize = 10f
                        setTypeface(Typeface.MONOSPACE)
                        setTextColor(Color.parseColor("#94A3B8"))
                    }
                    infoCol.addView(nameTv)
                    infoCol.addView(subTv)
                    card.addView(dot)
                    card.addView(infoCol)
                    slotMatrixContainer.addView(card)
                }
            }
        }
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

            val isHost = PilotCore.isKeyHost(this)
            keyHostSwitch.isChecked = isHost
            hostActionsContainer.visibility = if (isHost) View.VISIBLE else View.GONE
            nousigiGetUrlInput.setText(PilotCore.prefs(this).getString("nousigi_get_url", "https://getkey.nousigi.com/"))
            refreshHostPoolSummary()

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
        val wantAutoBot = autoStartBotSwitch.isChecked || PilotCore.cleanBotToken(tok).length >= 30
        val wantRj = autoRejoinSwitch.isChecked
        cachedRjEnabled = wantRj

        PilotCore.setShouldAutoStart(this, wantAutoBot)
        PilotCore.setKeyHostFlag(this, keyHostSwitch.isChecked)
        PilotCore.prefs(this).edit()
            .putString("nousigi_get_url", nousigiGetUrlInput.text.toString().trim())
            .apply()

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
        PilotCore.saveConfig(this, cloud, tok, ids, PilotCore.getSsChannel(this), upd)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(fillHex: String, strokeHex: String) = GradientDrawable().apply {
        setColor(Color.parseColor(fillHex))
        setStroke(dp(1), Color.parseColor(strokeHex))
        cornerRadius = dp(10).toFloat()
    }

    private fun makeCard(header: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBg("#0D1526", "#1E293B")
        setPadding(dp(12), dp(10), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
        addView(TextView(this@MainActivity).apply {
            text = header
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, 0, dp(6))
        })
    }

    private fun makeLabel(t: String) = TextView(this).apply {
        text = t; textSize = 11f; setTextColor(Color.parseColor("#94A3B8"))
        setPadding(0, dp(4), 0, dp(2))
    }

    private fun makeInput(hintText: String, password: Boolean = false) = EditText(this).apply {
        hint = hintText
        setHintTextColor(Color.parseColor("#475569"))
        setTextColor(Color.parseColor("#F8FAFC"))
        textSize = 12f
        background = cardBg("#090E1A", "#334155")
        setPadding(dp(10), dp(8), dp(10), dp(8))
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(6) }
    }

    private fun makeSwitch(label: String) = Switch(this).apply {
        text = label
        textSize = 12f
        setTextColor(Color.parseColor("#E2E8F0"))
        setPadding(0, dp(6), 0, dp(4))
    }

    private fun makeTabBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) }
        setOnClickListener { onClick() }
    }

    private fun makeSmallBtn(label: String, hex: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 9.5f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(Color.WHITE)
        background = cardBg(hex, hex)
        layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { rightMargin = dp(4) }
        setOnClickListener { onClick() }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}