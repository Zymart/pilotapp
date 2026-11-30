package com.pilot.bot

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

data class KeyInspectReport(
    val title: String,
    val summary: String,
    val details: String,
    val keyFound: String,
    val isHealthy: Boolean
)

/**
 * In-App Embedded WebView Console Key Automator:
 * - Picks ANY available logged-in Roblox instance and snaps it to a fixed, consistent
 *   bounding box so Delta's 'Receive Key' button always lands at deterministic coordinates.
 * - Runs a real Chromium WebView inside Pilot's own overlay console with network-level ad blocking,
 *   popup blocking, expired PlatoRelay link recovery, and direct DOM evaluation.
 */
object KeyAutomator {
    const val BASEPLATE_PLACE_ID = "1818"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private val runGeneration = AtomicLong(0L)

    @Volatile private var liveStatus = "IDLE"
    @Volatile private var appInForeground = false

    @Volatile private var activeWindowManager: WindowManager? = null
    @Volatile private var activeOverlayRoot: LinearLayout? = null
    @Volatile private var activeWebView: WebView? = null
    @Volatile private var activeTitleTv: TextView? = null

    private val AD_BLOCK_KEYWORDS = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "adservice.google",
        "popads", "popcash", "propellerads", "adsterra", "exoclick", "clickadu",
        "hilltopads", "monetag", "trafficjunky", "admaven", "juicyads", "richpush",
        "onclickalgo", "acscdn", "bet365", "1xbet", "taboola", "outbrain", "mgid",
        "adnxs", "rubiconproject", "pubmatic", "criteo", "zedo", "revcontent"
    )

    private val EXPIRED_LINK_KEYWORDS = listOf(
        "link expired", "has expired", "token expired", "session expired",
        "invalid link", "invalid token", "invalid session", "session not found",
        "no longer valid", "request a new", "generate a new", "link is invalid"
    )

    private data class UiNode(
        val cls: String,
        val text: String,
        val desc: String,
        val resId: String,
        val cx: Int,
        val cy: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val enabled: Boolean
    ) {
        val label: String get() = text.ifEmpty { desc }
    }

    fun isRunning(): Boolean = running.get()
    fun getLiveStatusText(): String = liveStatus

    fun setAppForeground(fg: Boolean) {
        appInForeground = fg
    }

    fun cancel() {
        cancelFlag.set(true)
        runGeneration.incrementAndGet()
        running.set(false)
        liveStatus = "IDLE"
        destroyWebViewConsole()
    }

    private fun sleepSafe(ms: Long, gen: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cancelFlag.get() || runGeneration.get() != gen) return false
            val step = (end - System.currentTimeMillis()).coerceIn(1L, 200L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return !cancelFlag.get() && runGeneration.get() == gen
    }

    fun openChromeUrl(url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) return
        val appCtx = resolveAppContext()
        if (appCtx != null && Settings.canDrawOverlays(appCtx)) {
            openInAppWebConsole(appCtx, clean, interactiveLogin = true)
        } else {
            SuShell.exec("am start -p com.android.chrome -a android.intent.action.VIEW -d '$clean' >/dev/null 2>&1")
        }
    }

    private fun resolveAppContext(): Context? {
        return runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val app = atClass.getMethod("currentApplication").invoke(null) as? Context
            app?.applicationContext
        }.getOrNull()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openInAppWebConsole(ctx: Context, initialUrl: String, interactiveLogin: Boolean = false) {
        val appCtx = ctx.applicationContext
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                destroyWebViewConsoleInternal()

                if (!Settings.canDrawOverlays(appCtx)) {
                    SuShell.exec("cmd appops set ${appCtx.packageName} SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1")
                }

                val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val dm = appCtx.resources.displayMetrics
                val winW = (dm.widthPixels * if (interactiveLogin) 0.86f else 0.62f).toInt().coerceAtLeast(360)
                val winH = (dm.heightPixels * if (interactiveLogin) 0.84f else 0.68f).toInt().coerceAtLeast(340)

                val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val flags = if (interactiveLogin) {
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                } else {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                }

                val params = WindowManager.LayoutParams(
                    winW,
                    winH,
                    layoutType,
                    flags,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = if (interactiveLogin) Gravity.CENTER else (Gravity.TOP or Gravity.END)
                    x = if (interactiveLogin) 0 else 12
                    y = if (interactiveLogin) 0 else 44
                }

                val root = LinearLayout(appCtx).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#060B14"))
                    setPadding(4, 4, 4, 4)
                }

                val topBar = LinearLayout(appCtx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(Color.parseColor("#0F172A"))
                    setPadding(14, 6, 10, 6)
                }

                val titleTv = TextView(appCtx).apply {
                    text = if (interactiveLogin) "PILOT WEB LOGIN" else "PILOT KEY CONSOLE"
                    textSize = 11f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor("#38BDF8"))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }

                val closeBtn = Button(appCtx).apply {
                    text = "✕"
                    textSize = 11f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#991B1B"))
                    setPadding(16, 2, 16, 2)
                    minHeight = 0
                    minWidth = 0
                    setOnClickListener {
                        if (interactiveLogin) {
                            destroyWebViewConsole()
                        } else {
                            cancel()
                        }
                    }
                }

                topBar.addView(titleTv)
                topBar.addView(closeBtn)
                root.addView(topBar)

                val wv = WebView(appCtx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        loadWithOverviewMode = true
                        useWideViewPort = true
                        builtInZoomControls = false
                        displayZoomControls = false
                        mediaPlaybackRequiresUserGesture = true
                        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                        userAgentString = userAgentString
                            .replace("; wv", "")
                            .replace(Regex("""Version/\d+\.\d+\s*"""), "")
                    }

                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(this, true)

                    webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString()?.lowercase().orEmpty()
                            if (reqUrl.isNotEmpty() && AD_BLOCK_KEYWORDS.any { reqUrl.contains(it) }) {
                                return WebResourceResponse(
                                    "text/plain",
                                    "utf-8",
                                    ByteArrayInputStream(ByteArray(0))
                                )
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val nextUrl = request?.url?.toString().orEmpty()
                            val low = nextUrl.lowercase()
                            if (!low.startsWith("http://") && !low.startsWith("https://")) {
                                return true
                            }
                            if (AD_BLOCK_KEYWORDS.any { low.contains(it) }) {
                                PilotCore.log("[ADBLOCK] Blocked redirect -> ${nextUrl.take(60)}")
                                return true
                            }
                            return false
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            super.onPageFinished(view, loadedUrl)
                            runCatching { CookieManager.getInstance().flush() }
                            val host = runCatching { android.net.Uri.parse(loadedUrl).host.orEmpty() }.getOrDefault("")
                            if (host.isNotEmpty()) {
                                titleTv.text = "CONSOLE: $host"
                            }
                        }
                    }
                }

                root.addView(wv)
                wm.addView(root, params)

                activeWindowManager = wm
                activeOverlayRoot = root
                activeWebView = wv
                activeTitleTv = titleTv

                if (initialUrl.isNotBlank()) {
                    wv.loadUrl(initialUrl)
                }
            } catch (t: Throwable) {
                PilotCore.log("[WEBVIEW-ERR] ${t.message ?: "overlay failed"}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun destroyWebViewConsole() {
        mainHandler.post { destroyWebViewConsoleInternal() }
    }

    private fun destroyWebViewConsoleInternal() {
        runCatching {
            activeWebView?.stopLoading()
            activeWebView?.loadUrl("about:blank")
            activeWebView?.destroy()
        }
        activeWebView = null
        runCatching {
            val root = activeOverlayRoot
            if (root != null) {
                activeWindowManager?.removeViewImmediate(root)
            }
        }
        activeOverlayRoot = null
        activeWindowManager = null
        activeTitleTv = null
    }

    private fun evalJsInWebView(jsCode: String): String {
        val wv = activeWebView ?: return ""
        var resultStr = ""
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                wv.evaluateJavascript(jsCode) { raw ->
                    resultStr = decodeJsEvalResult(raw)
                    latch.countDown()
                }
            }.onFailure {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return resultStr
    }

    private fun decodeJsEvalResult(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return runCatching {
            JSONObject("{\"v\":$raw}").optString("v", "")
        }.getOrElse {
            raw.trim().removeSurrounding("\"")
        }
    }

    fun readClipboard(ctx: Context): String {
        var result = ""
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    result = clip.getItemAt(0).coerceToText(ctx)?.toString()?.trim().orEmpty()
                }
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        if (result.isNotEmpty()) return result
        return SuShell.exec("cmd clipboard get-primary-clip 2>/dev/null | tail -n 1").trim()
    }

    private fun setClipboard(ctx: Context, text: String) {
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PilotKey", text))
            }
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
    }

    fun cleanBakFiles(): Int {
        val out = SuShell.exec(
            "cnt=\$(find /storage/emulated/0/Delta -type f -name '*.bak*' 2>/dev/null | wc -l); " +
            "find /storage/emulated/0/Delta -type f -name '*.bak*' -delete 2>/dev/null; " +
            "echo \$cnt"
        ).trim()
        return out.toIntOrNull() ?: 0
    }

    // --- Key Inspection & Injection ---

    fun inspectNousigiKey(ctx: Context): KeyInspectReport {
        val customPath = Rejoiner.loadConfig(ctx).nousigiKeyPath
        val candidates = mutableListOf<String>()
        if (customPath.isNotBlank()) candidates.add(customPath)
        candidates.addAll(
            listOf(
                "/storage/emulated/0/Delta/Workspace/Nousigi Hub/key.txt",
                "/storage/emulated/0/Delta/Workspace/Nousigi Hub/Key.txt",
                "/storage/emulated/0/Delta/Workspace/NousigiHub/key.txt",
                "/storage/emulated/0/Delta/Autoexecute/nousigi.lua",
                "/storage/emulated/0/Delta/Autoexecute/autoexec.lua",
                "/storage/emulated/0/Delta/AutoExcecute/nousigi.lua"
            )
        )

        var foundKey = ""
        val hitFiles = mutableListOf<String>()
        val keyRx = Regex("""(?:getgenv\(\)\.(?:Key|NousigiKey|script_key)\s*=\s*["']|["']key["']\s*:\s*["']|^)([A-Za-z0-9_-]{12,64})""")

        for (path in candidates.distinct()) {
            val content = SuShell.exec("cat '$path' 2>/dev/null").trim()
            if (content.isBlank()) continue
            val m = keyRx.find(content)
            val candidate = if (content.length in 12..64 && !content.contains(" ") && !content.contains("\n")) {
                content
            } else {
                m?.groupValues?.get(1).orEmpty()
            }
            if (candidate.length >= 12) {
                if (foundKey.isEmpty()) foundKey = candidate
                hitFiles.add(path.removePrefix("/storage/emulated/0/"))
            }
        }

        if (foundKey.isEmpty()) {
            val grepLine = SuShell.exec(
                "grep -rnEI 'script_key|NousigiKey|getgenv\\(\\)\\.Key' /storage/emulated/0/Delta/Autoexecute /storage/emulated/0/Delta/AutoExcecute '/storage/emulated/0/Delta/Workspace/Nousigi Hub' 2>/dev/null | head -n 1"
            ).trim()
            val m = Regex("""["']([A-Za-z0-9_-]{12,64})["']""").find(grepLine)
            if (m != null) {
                foundKey = m.groupValues[1]
                hitFiles.add(grepLine.substringBefore(':').removePrefix("/storage/emulated/0/"))
            }
        }

        return if (foundKey.isNotEmpty()) {
            val masked = if (foundKey.length > 10) "${foundKey.take(6)}...${foundKey.takeLast(4)}" else foundKey
            KeyInspectReport(
                title = "🔑 Nousigi Key Active",
                summary = "Key: `$masked`",
                details = "Found in: ${hitFiles.distinct().joinToString(", ") { "`$it`" }.ifEmpty { "`Delta Workspace`" }}",
                keyFound = foundKey,
                isHealthy = true
            )
        } else {
            KeyInspectReport(
                title = "⚠️ Nousigi Key Missing",
                summary = "No active Nousigi / Luarmor key found in `Autoexecute` or `Nousigi Hub`.",
                details = "Tap **Change Nousigi Key** or run `!setkey <key>` to inject your key.",
                keyFound = "None",
                isHealthy = false
            )
        }
    }

    fun inspectDeltaKey(ctx: Context): KeyInspectReport {
        val deltaFiles = SuShell.execLines(
            "find /storage/emulated/0/Delta -maxdepth 3 -type f \\( -iname '*key*' -o -iname '*auth*' -o -iname '*license*' \\) 2>/dev/null"
        )
        var foundDelta = ""
        var hitPath = ""
        for (f in deltaFiles) {
            if (f.contains("Nousigi", ignoreCase = true)) continue
            val txt = SuShell.exec("cat '$f' 2>/dev/null").trim()
            if (txt.length in 10..120 && !txt.contains("\n")) {
                foundDelta = txt
                hitPath = f.removePrefix("/storage/emulated/0/")
                break
            }
        }
        val savedUrl = Rejoiner.loadConfig(ctx).deltaPlatoUrl
        return if (foundDelta.isNotEmpty()) {
            val masked = if (foundDelta.length > 10) "${foundDelta.take(6)}...${foundDelta.takeLast(4)}" else foundDelta
            KeyInspectReport(
                title = "⏳ Delta Executor Key Found",
                summary = "Key: `$masked` (`$hitPath`)",
                details = if (savedUrl.isNotBlank()) "Saved PlatoRelay URL: `$savedUrl`" else "PlatoRelay URL: *Auto-captured on Receive Key*",
                keyFound = foundDelta,
                isHealthy = true
            )
        } else {
            KeyInspectReport(
                title = "⚠️ Delta Key Not Cached",
                summary = "No cached Delta key file found on disk (Delta verifies key in-memory on game launch).",
                details = "Use **⏳ DELTA KEY** in the app (opens any available Roblox instance in a fixed centered box) to renew inside Pilot's WebView console.",
                keyFound = "None",
                isHealthy = false
            )
        }
    }

    fun updateNousigiKeyEverywhere(ctx: Context, rawKey: String): Pair<Boolean, String> {
        val cleanKey = rawKey.trim().replace("\"", "").replace("'", "")
        if (cleanKey.length < 8) return false to "Invalid key (must be at least 8 characters)."

        val cfg = Rejoiner.loadConfig(ctx)
        val hubDir = "/storage/emulated/0/Delta/Workspace/Nousigi Hub"
        val autoDirs = listOf(
            "/storage/emulated/0/Delta/Autoexecute",
            "/storage/emulated/0/Delta/AutoExcecute"
        )

        val setupCmds = StringBuilder()
        setupCmds.append("mkdir -p '$hubDir' && printf '%s' '$cleanKey' > '$hubDir/key.txt' && chmod 666 '$hubDir/key.txt'; ")
        if (cfg.nousigiKeyPath.isNotBlank()) {
            setupCmds.append("mkdir -p \"\$(dirname '${cfg.nousigiKeyPath}')\" && printf '%s' '$cleanKey' > '${cfg.nousigiKeyPath}' && chmod 666 '${cfg.nousigiKeyPath}'; ")
        }

        for (dir in autoDirs) {
            setupCmds.append(
                "mkdir -p '$dir'; " +
                "for f in '$dir'/*.lua; do " +
                "[ -f \"\$f\" ] || continue; " +
                "sed -i -E 's/(script_key|NousigiKey|Key)[[:space:]]*=[[:space:]]*[\"\\x27][^\"\\x27]*[\"\\x27]/\\1 = \"$cleanKey\"/g' \"\$f\" 2>/dev/null; " +
                "done; "
            )
        }
        SuShell.exec(setupCmds.toString())
        val cleaned = cleanBakFiles()
        PilotCore.log("[KEY] Updated Nousigi key everywhere (cleaned $cleaned .bak)")
        return true to "Updated Nousigi key in `Nousigi Hub/key.txt` + `Autoexecute` (removed `$cleaned` `.bak` file(s))."
    }

    fun applyManualKey(ctx: Context, rawKey: String): Pair<Boolean, String> {
        val clean = rawKey.trim().replace("\"", "").replace("'", "")
        if (clean.length < 8) return false to "Clipboard/input does not contain a valid key."
        setClipboard(ctx, clean)
        return updateNousigiKeyEverywhere(ctx, clean)
    }

    // --- Delta Key Renewal (Any Available Logged-In Clone -> Fixed Window Box -> Receive Key -> WebView Console) ---

    /**
     * Snaps the target Roblox clone into a fixed, consistent centered window box
     * so Delta's 'Receive Key' button always appears at deterministic screen coordinates.
     */
    private fun snapCloneToFixedKeyBox(pkg: String): Rect {
        val (rawW, rawH) = PilotCore.getDisplaySize()
        val w = max(rawW, rawH)
        val h = min(rawW, rawH)
        val left = (w * 0.12f).toInt()
        val top = (h * 0.05f).toInt()
        val right = (w * 0.88f).toInt()
        val bottom = (h * 0.92f).toInt()

        val taskId = PilotCore.findTaskId(pkg)
        if (taskId != null) {
            SuShell.exec(
                "am task set-windowing-mode $taskId 5 >/dev/null 2>&1; " +
                "am task resize $taskId $left $top $right $bottom >/dev/null 2>&1"
            )
            runCatching { Thread.sleep(350L) }
            val actual = PilotCore.findOuterWindowBounds(pkg)
            if (actual != null && actual.width() > 260) return actual
        }
        return PilotCore.findOuterWindowBounds(pkg) ?: Rect(left, top, right, bottom)
    }

    /**
     * Launches ANY available logged-in Roblox clone into Classic Baseplate (1818),
     * locks it into the fixed centered window box, and clicks Delta's 'Receive Key' button.
     */
    private fun fetchFreshDeltaUrlFromAvailableClone(ctx: Context, gen: Long): String {
        val clone = Rejoiner.pickBestTestClone(ctx)
        if (clone == null) {
            liveStatus = "IDLE (NO LOGGED-IN CLONE)"
            PilotCore.log("[DELTA-KEY] No logged-in Roblox clone available")
            return ""
        }

        val slotLabel = clone.pkg.removePrefix("com.roblox.")
        liveStatus = "DELTA KEY: JOINING BASEPLATE ($slotLabel)"
        PilotCore.log("[DELTA-KEY] Opening available instance ($slotLabel / ${clone.username}) on Baseplate ($BASEPLATE_PLACE_ID) in fixed window...")

        Rejoiner.deployBridgeLua(ctx, Rejoiner.loadConfig(ctx))
        SuShell.exec("am force-stop ${clone.pkg}")
        if (!sleepSafe(400L, gen)) return ""

        SuShell.exec("am start -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1")
        clone.lastLaunchMs = System.currentTimeMillis()
        clone.lastPingMs = 0L
        clone.launchPending = false
        clone.reportedOnline = false

        var scanAttempt = 0
        val searchDeadline = System.currentTimeMillis() + 42_000L
        while (System.currentTimeMillis() < searchDeadline) {
            if (!sleepSafe(2500L, gen)) return ""
            scanAttempt += 1

            // Bring clone to front and snap to the exact consistent window box every cycle
            SuShell.exec("monkey -p ${clone.pkg} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
            val box = snapCloneToFixedKeyBox(clone.pkg)

            // 1. Check XML nodes inside the fixed box first
            val nodes = dumpAndParseUi()
            val receiveBtn = nodes.firstOrNull { n ->
                val l = n.label.lowercase()
                n.enabled && n.cx in box.left..box.right && n.cy in box.top..box.bottom &&
                    (l.contains("receive key") || l.contains("get key") || l.contains("copy key link") || l.contains("copy link"))
            }
            if (receiveBtn != null) {
                liveStatus = "DELTA KEY: TAPPING RECEIVE KEY"
                PilotCore.log("[DELTA-KEY] Tapping '${receiveBtn.label}' on $slotLabel at (${receiveBtn.cx}, ${receiveBtn.cy})...")
                SuShell.exec("input tap ${receiveBtn.cx} ${receiveBtn.cy}")
                if (!sleepSafe(1500L, gen)) return ""
                val clip = readClipboard(ctx)
                if (clip.startsWith("http", true)) {
                    val cfg = Rejoiner.loadConfig(ctx)
                    Rejoiner.saveConfig(ctx, cfg.copy(deltaPlatoUrl = clip))
                    PilotCore.log("[DELTA-KEY] Caught fresh key URL: $clip")
                    return clip
                }
            }

            // 2. Fallback calibrated relative tap inside the fixed window box for Delta's SurfaceView overlay
            if (scanAttempt >= 3) {
                val contentTop = box.top + 36
                val contentW = (box.right - box.left).coerceAtLeast(300)
                val contentH = (box.bottom - contentTop).coerceAtLeast(240)
                val tapPoints = listOf(
                    (box.left + (contentW * 0.37f).toInt()) to (contentTop + (contentH * 0.67f).toInt()),
                    (box.left + (contentW * 0.50f).toInt()) to (contentTop + (contentH * 0.67f).toInt()),
                    (box.left + (contentW * 0.37f).toInt()) to (contentTop + (contentH * 0.73f).toInt())
                )
                val (tx, ty) = tapPoints[(scanAttempt - 3) % tapPoints.size]
                liveStatus = "DELTA KEY: FIXED-BOX TAP ($tx, $ty)"
                PilotCore.log("[DELTA-KEY] Tapping calibrated Receive Key position ($tx, $ty) inside fixed box...")
                SuShell.exec("input tap $tx $ty")
                if (!sleepSafe(1400L, gen)) return ""
                val clip = readClipboard(ctx)
                if (clip.startsWith("http", true)) {
                    val cfg = Rejoiner.loadConfig(ctx)
                    Rejoiner.saveConfig(ctx, cfg.copy(deltaPlatoUrl = clip))
                    PilotCore.log("[DELTA-KEY] Caught fresh key URL: $clip")
                    return clip
                }
            }
        }
        return ""
    }

    fun startDeltaRenewal(ctx: Context, explicitUrl: String = "") {
        PilotCore.enableSystemAdBlocker()
        cancelFlag.set(false)
        val gen = runGeneration.incrementAndGet()
        running.set(true)
        liveStatus = "DELTA KEY: PREPARING CLONE"

        Thread {
            try {
                var targetUrl = explicitUrl.trim().ifEmpty { Rejoiner.loadConfig(ctx).deltaPlatoUrl }

                if (targetUrl.isEmpty()) {
                    targetUrl = fetchFreshDeltaUrlFromAvailableClone(ctx, gen)
                    if (cancelFlag.get() || runGeneration.get() != gen) return@Thread
                }

                if (targetUrl.isEmpty()) {
                    PilotCore.log("[DELTA-KEY] Could not obtain PlatoRelay URL from clone")
                    return@Thread
                }

                openInAppWebConsole(ctx, targetUrl, interactiveLogin = false)
                val outcome = solvePortalInsideWebView(ctx, gen, isNousigiPool = false)

                if (outcome == PortalOutcome.EXPIRED_LINK && !cancelFlag.get() && runGeneration.get() == gen) {
                    destroyWebViewConsole()
                    PilotCore.log("[DELTA-KEY] PlatoRelay link is EXPIRED/INVALID — clearing saved URL & fetching fresh link...")
                    liveStatus = "EXPIRED LINK -> RE-FETCHING FROM CLONE"
                    val cfg = Rejoiner.loadConfig(ctx)
                    Rejoiner.saveConfig(ctx, cfg.copy(deltaPlatoUrl = ""))

                    val freshUrl = fetchFreshDeltaUrlFromAvailableClone(ctx, gen)
                    if (freshUrl.isNotEmpty() && !cancelFlag.get() && runGeneration.get() == gen) {
                        openInAppWebConsole(ctx, freshUrl, interactiveLogin = false)
                        solvePortalInsideWebView(ctx, gen, isNousigiPool = false)
                    } else if (!cancelFlag.get()) {
                        PilotCore.onAlert?.invoke("⚠️ Delta Link Expired", "Your PlatoRelay link expired. Open any logged-in Roblox clone on Baseplate (`1818`) and tap **Receive Key**.")
                    }
                }
            } finally {
                destroyWebViewConsole()
                if (runGeneration.get() == gen) {
                    running.set(false)
                    liveStatus = "IDLE"
                }
            }
        }.apply { isDaemon = true; start() }
    }

    fun startNousigiKeyGeneration(ctx: Context, portalUrl: String) {
        PilotCore.enableSystemAdBlocker()
        cancelFlag.set(false)
        val gen = runGeneration.incrementAndGet()
        running.set(true)
        liveStatus = "NOUSIGI 5-KEY: IN-APP CONSOLE"

        Thread {
            try {
                openInAppWebConsole(ctx, portalUrl, interactiveLogin = false)
                solvePortalInsideWebView(ctx, gen, isNousigiPool = true)
            } finally {
                destroyWebViewConsole()
                if (runGeneration.get() == gen) {
                    running.set(false)
                    liveStatus = "IDLE"
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private enum class PortalOutcome {
        SUCCESS,
        EXPIRED_LINK,
        CANCELLED_OR_TIMEOUT
    }

    private fun solvePortalInsideWebView(ctx: Context, gen: Long, isNousigiPool: Boolean): PortalOutcome {
        val collectedKeys = LinkedHashSet<String>()
        val targetCount = if (isNousigiPool) 5 else 1
        val deadline = System.currentTimeMillis() + (if (isNousigiPool) 240_000L else 120_000L)

        val domAutomationJs = """
            (function() {
                const bodyText = (document.body ? document.body.innerText : '').toLowerCase();
                const expiredPhrases = [
                    'link expired', 'has expired', 'token expired', 'session expired',
                    'invalid link', 'invalid token', 'invalid session', 'session not found',
                    'no longer valid', 'request a new', 'generate a new', 'link is invalid'
                ];
                if (expiredPhrases.some(p => bodyText.includes(p))) {
                    return 'EXPIRED';
                }

                document.querySelectorAll('iframe[src*="ads"], iframe[src*="doubleclick"], div[id*="ad-overlay"], div[class*="popup-ad"]').forEach(el => el.remove());

                const keyCandidates = Array.from(document.querySelectorAll('input[readonly], input[type="text"], code, pre, span, div, p'))
                    .map(el => (el.value || el.innerText || '').trim())
                    .filter(t => /^[A-Za-z0-9_-]{16,64}$/.test(t) && !t.startsWith('http'));
                if (keyCandidates.length > 0) {
                    return 'KEY:' + keyCandidates[0];
                }

                const targets = [
                    'copy key', 'copy', 'get key', 'receive key', 'create key', 'generate key',
                    'continue', 'next', 'go to destination', 'proceed to target', 'free access', 'authorize', 'allow'
                ];
                const clickables = Array.from(document.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]'));
                for (const el of clickables) {
                    if (el.disabled || el.offsetParent === null) continue;
                    const txt = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                    if (!txt || txt.length > 48) continue;
                    if (txt.includes('sponsored') || txt.includes('download') || txt.includes('install')) continue;
                    if (targets.some(t => txt === t || txt.startsWith(t))) {
                        el.scrollIntoView({ block: 'center' });
                        el.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                        el.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
                        el.click();
                        return 'CLICKED:' + txt;
                    }
                }
                return 'WAIT:' + (document.title || location.hostname);
            })()
        """.trimIndent()

        while (System.currentTimeMillis() < deadline) {
            if (!sleepSafe(1800L, gen)) return PortalOutcome.CANCELLED_OR_TIMEOUT

            val clip = readClipboard(ctx)
            if (looksLikeValidKey(clip) && clip !in collectedKeys) {
                if (onCapturedKey(ctx, clip, collectedKeys, targetCount, isNousigiPool)) {
                    return PortalOutcome.SUCCESS
                }
            }

            val domRes = evalJsInWebView(domAutomationJs)
            when {
                domRes == "EXPIRED" -> {
                    liveStatus = "EXPIRED LINK DETECTED"
                    return PortalOutcome.EXPIRED_LINK
                }
                domRes.startsWith("KEY:") -> {
                    val extractedKey = domRes.removePrefix("KEY:").trim()
                    if (looksLikeValidKey(extractedKey) && extractedKey !in collectedKeys) {
                        setClipboard(ctx, extractedKey)
                        if (onCapturedKey(ctx, extractedKey, collectedKeys, targetCount, isNousigiPool)) {
                            return PortalOutcome.SUCCESS
                        }
                    }
                }
                domRes.startsWith("CLICKED:") -> {
                    val btnLabel = domRes.removePrefix("CLICKED:").uppercase().take(24)
                    liveStatus = "WEB CONSOLE: $btnLabel"
                    PilotCore.log("[WEBVIEW] Clicked '$btnLabel' in page DOM")
                }
                domRes.startsWith("WAIT:") -> {
                    val pageTag = domRes.removePrefix("WAIT:").take(20)
                    liveStatus = if (isNousigiPool) "NOUSIGI POOL: ${collectedKeys.size}/5 ($pageTag)" else "WEB CONSOLE: $pageTag"
                }
            }
        }
        return PortalOutcome.CANCELLED_OR_TIMEOUT
    }

    private fun onCapturedKey(
        ctx: Context,
        key: String,
        collectedKeys: LinkedHashSet<String>,
        targetCount: Int,
        isNousigiPool: Boolean
    ): Boolean {
        collectedKeys.add(key)
        PilotCore.log("[KEY] Captured key (${collectedKeys.size}/$targetCount)")
        if (!isNousigiPool) {
            liveStatus = "DELTA KEY CAPTURED!"
            PilotCore.onAlert?.invoke("🔑 Delta Key Ready", "Captured & copied Delta key to clipboard via Pilot Web Console.")
            return true
        } else {
            val hostCloud = PilotCore.getCloud(ctx)
            val pool = PilotCore.setKeyHostPool(ctx, hostCloud, collectedKeys.toList())
            if (pool.isNotEmpty()) {
                updateNousigiKeyEverywhere(ctx, pool[0].key)
            }
            if (collectedKeys.size >= targetCount) {
                liveStatus = "NOUSIGI 5/5 KEYS READY"
                PilotCore.onAlert?.invoke("👑 5-Key Pool Complete", "Collected all 5 Nousigi keys on **$hostCloud**. Run `!distributekeys`.")
                return true
            }
            return false
        }
    }

    private fun looksLikeValidKey(s: String): Boolean {
        val clean = s.trim()
        if (clean.startsWith("http", true)) return false
        return clean.length in 16..64 && clean.matches(Regex("""^[A-Za-z0-9_-]+$"""))
    }

    private fun dumpAndParseUi(): List<UiNode> {
        val out = SuShell.exec("rm -f /sdcard/pilot_key_ui.xml && timeout 3 uiautomator dump --compressed /sdcard/pilot_key_ui.xml 2>&1")
        if (!out.contains("UI hierchary dumped", ignoreCase = true) &&
            !out.contains("UI hierarchy dumped", ignoreCase = true)
        ) {
            return emptyList()
        }
        val xml = SuShell.exec("cat /sdcard/pilot_key_ui.xml 2>/dev/null")
        if (xml.isBlank()) return emptyList()

        val list = mutableListOf<UiNode>()
        val nodeRx = Regex("""<node\b([^>]+)>""")
        val clsRx = Regex("""\bclass="([^"]*)"""")
        val textRx = Regex("""\btext="([^"]*)"""")
        val descRx = Regex("""\bcontent-desc="([^"]*)"""")
        val idRx = Regex("""\bresource-id="([^"]*)"""")
        val enRx = Regex("""\benabled="(true|false)"""")
        val boundsRx = Regex("""\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"""")

        for (m in nodeRx.findAll(xml)) {
            val attrs = m.groupValues[1]
            val bm = boundsRx.find(attrs) ?: continue
            val l = bm.groupValues[1].toInt()
            val t = bm.groupValues[2].toInt()
            val r = bm.groupValues[3].toInt()
            val b = bm.groupValues[4].toInt()
            if (r - l < 16 || b - t < 14) continue

            list.add(
                UiNode(
                    cls = clsRx.find(attrs)?.groupValues?.get(1).orEmpty(),
                    text = textRx.find(attrs)?.groupValues?.get(1).orEmpty().trim(),
                    desc = descRx.find(attrs)?.groupValues?.get(1).orEmpty().trim(),
                    resId = idRx.find(attrs)?.groupValues?.get(1).orEmpty(),
                    cx = (l + r) / 2,
                    cy = (t + b) / 2,
                    left = l,
                    top = t,
                    right = r,
                    bottom = b,
                    enabled = enRx.find(attrs)?.groupValues?.get(1) != "false"
                )
            )
        }
        return list
    }
}