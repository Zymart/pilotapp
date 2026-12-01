package com.pilot.bot

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.Settings
import android.view.Gravity
import android.view.View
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
 * Low-lag In-App WebView Console Key Automator:
 * - Syncs App Cloner FreeFormWindow bounds to fullscreen (0,0 -> fullW,fullH) and maximizes
 *   any available logged-in Roblox clone on Baseplate (1818) for reliable Receive Key taps.
 * - Uses native Android ClipboardManager + batched shell calls (no uiautomator/dumpsys spam)
 *   to eliminate device lag, and immediately closes Chrome if Delta's Loader.openWebsite() fires.
 * - Runs LootLabs tasks in parallel in a hidden background WebView so the main page never resets,
 *   taps the left checkbox on 'Confirm you are human' / Cloudflare widgets, and clicks 'Done'.
 */
object KeyAutomator {
    const val BASEPLATE_PLACE_ID = "1818"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private val runGeneration = AtomicLong(0L)

    @Volatile private var liveStatus = "IDLE"
    @Volatile private var appInForeground = false
    @Volatile private var cachedDisplayDims: Pair<Int, Int>? = null

    @Volatile private var activeWindowManager: WindowManager? = null
    @Volatile private var activeOverlayRoot: LinearLayout? = null
    @Volatile private var activeWebView: WebView? = null
    @Volatile private var bgWebView: WebView? = null
    @Volatile private var activeTitleTv: TextView? = null
    @Volatile private var activeStatusTv: TextView? = null

    private val AD_BLOCK_KEYWORDS = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "adservice.google",
        "popads", "popcash", "propellerads", "adsterra", "exoclick", "clickadu",
        "hilltopads", "monetag", "trafficjunky", "admaven", "juicyads", "richpush",
        "onclickalgo", "acscdn", "bet365", "1xbet", "taboola", "outbrain", "mgid",
        "adnxs", "rubiconproject", "pubmatic", "criteo", "zedo", "revcontent"
    )

    private val LOCKER_AND_PORTAL_HOSTS = listOf(
        "platorelay.com", "lootlabs.gg", "loot-link.com", "loot-links.com",
        "lootdest.org", "lootdest.com", "linkvertise.com", "link-target.net",
        "link-to.net", "direct-link.net", "work.ink", "bstlar.com",
        "nousigi.com", "discord.com", "cloudflare.com", "challenges.cloudflare.com"
    )

    fun isRunning(): Boolean = running.get()
    fun getLiveStatusText(): String = liveStatus

    fun setAppForeground(fg: Boolean) {
        appInForeground = fg
    }

    private fun getLandscapeDisplayDims(): Pair<Int, Int> {
        cachedDisplayDims?.let { return it }
        val (rawW, rawH) = PilotCore.getDisplaySize()
        val dims = max(rawW, rawH) to min(rawW, rawH)
        cachedDisplayDims = dims
        return dims
    }

    private fun updateBanner(status: String, hostHeader: String? = null) {
        liveStatus = status
        mainHandler.post {
            activeOverlayRoot?.visibility = View.VISIBLE
            activeStatusTv?.text = status
            if (!hostHeader.isNullOrBlank()) {
                activeTitleTv?.text = hostHeader
            }
        }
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
            val step = (end - System.currentTimeMillis()).coerceIn(1L, 250L)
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
    private fun configureStandardWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace(Regex("""Version/\d+\.\d+\s*"""), "")
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)
    }

    private fun isLockerOrPortalUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isEmpty()) return true
        return LOCKER_AND_PORTAL_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    private fun routeTaskToBackgroundWebView(
        appCtx: Context,
        targetUrl: String = "",
        transportMsg: Message? = null
    ) {
        mainHandler.post {
            try {
                destroyBgWebViewInternal()
                val childWv = WebView(appCtx).apply {
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(1, 1)
                }
                configureStandardWebView(childWv)
                childWv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val reqUrl = request?.url?.toString()?.lowercase().orEmpty()
                        if (reqUrl.isNotEmpty() && AD_BLOCK_KEYWORDS.any { reqUrl.contains(it) }) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url?.toString()?.lowercase().orEmpty()
                        return !u.startsWith("http://") && !u.startsWith("https://")
                    }
                }

                activeOverlayRoot?.addView(childWv)
                bgWebView = childWv

                if (transportMsg != null) {
                    val transport = transportMsg.obj as? WebView.WebViewTransport
                    transport?.webView = childWv
                    transportMsg.sendToTarget()
                } else if (targetUrl.isNotBlank()) {
                    childWv.loadUrl(targetUrl)
                }
            } catch (t: Throwable) {
                PilotCore.log("[TASK-BG-ERR] ${t.message}")
            }
        }
    }

    private fun destroyBgWebViewInternal() {
        runCatching {
            bgWebView?.stopLoading()
            bgWebView?.loadUrl("about:blank")
            activeOverlayRoot?.removeView(bgWebView)
            bgWebView?.destroy()
        }
        bgWebView = null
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
                val winW = (dm.widthPixels * if (interactiveLogin) 0.86f else 0.72f).toInt().coerceAtLeast(380)
                val winH = (dm.heightPixels * if (interactiveLogin) 0.84f else 0.78f).toInt().coerceAtLeast(360)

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
                    y = if (interactiveLogin) 0 else 38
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
                    setPadding(12, 6, 10, 6)
                }

                val labelCol = LinearLayout(appCtx).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }

                val titleTv = TextView(appCtx).apply {
                    text = if (interactiveLogin) "PILOT WEB LOGIN" else "PILOT KEY CONSOLE"
                    textSize = 10f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor("#38BDF8"))
                }

                val statusTv = TextView(appCtx).apply {
                    text = if (interactiveLogin) "READY" else "LOADING PORTAL..."
                    textSize = 10.5f
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor("#FBBF24"))
                }

                labelCol.addView(titleTv)
                labelCol.addView(statusTv)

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

                topBar.addView(labelCol)
                topBar.addView(closeBtn)
                root.addView(topBar)

                val wv = WebView(appCtx).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                    configureStandardWebView(this)

                    webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message?
                        ): Boolean {
                            if (interactiveLogin || resultMsg == null) return false
                            routeTaskToBackgroundWebView(appCtx, transportMsg = resultMsg)
                            return true
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val reqUrl = request?.url?.toString()?.lowercase().orEmpty()
                            if (reqUrl.isNotEmpty() && AD_BLOCK_KEYWORDS.any { reqUrl.contains(it) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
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
                                PilotCore.log("[ADBLOCK] Blocked ad redirect -> ${nextUrl.take(55)}")
                                return true
                            }
                            if (!interactiveLogin && request?.isForMainFrame == true && !isLockerOrPortalUrl(nextUrl)) {
                                routeTaskToBackgroundWebView(appCtx, targetUrl = nextUrl)
                                return true
                            }
                            return false
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            super.onPageFinished(view, loadedUrl)
                            runCatching { CookieManager.getInstance().flush() }
                            val host = runCatching { Uri.parse(loadedUrl).host.orEmpty() }.getOrDefault("")
                            if (host.isNotEmpty()) {
                                titleTv.text = "CONSOLE • $host"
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
                activeStatusTv = statusTv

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
        destroyBgWebViewInternal()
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
        activeStatusTv = null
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
        latch.await(2, TimeUnit.SECONDS)
        return resultStr
    }

    private fun tapWebViewCssPoint(cssX: Float, cssY: Float) {
        val wv = activeWebView ?: return
        var screenX = -1
        var screenY = -1
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val loc = IntArray(2)
                wv.getLocationOnScreen(loc)
                @Suppress("DEPRECATION")
                val scale = wv.scale.takeIf { it > 0f } ?: wv.resources.displayMetrics.density
                screenX = loc[0] + (cssX * scale).toInt()
                screenY = loc[1] + (cssY * scale).toInt()
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        if (screenX > 0 && screenY > 0) {
            SuShell.exec("input tap $screenX $screenY")
        }
    }

    private fun tapWebViewCssRect(cssLeft: Float, cssTop: Float, cssWidth: Float, cssHeight: Float) {
        val cx = cssLeft + (cssWidth.coerceAtLeast(16f) / 2f)
        val cy = cssTop + (cssHeight.coerceAtLeast(16f) / 2f)
        tapWebViewCssPoint(cx, cy)
    }

    private fun decodeJsEvalResult(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return runCatching {
            JSONObject("{\"v\":$raw}").optString("v", "")
        }.getOrElse {
            raw.trim().removeSurrounding("\"")
        }
    }

    /** Zero-shell clipboard read using Android's ClipboardManager directly so polling never lags. */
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
        latch.await(1500, TimeUnit.MILLISECONDS)
        return result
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
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    fun cleanBakFiles(): Int {
        val out = SuShell.exec(
            "cnt=\$(find /storage/emulated/0/Delta -type f -name '*.bak*' 2>/dev/null | wc -l); " +
            "find /storage/emulated/0/Delta -type f -name '*.bak*' -delete 2>/dev/null; " +
            "echo \$cnt"
        ).trim()
        return out.toIntOrNull() ?: 0
    }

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
                details = "Use **⏳ DELTA KEY** in the app (opens any available logged-in Roblox clone fullscreen) to renew inside Pilot's WebView console.",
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

    /**
     * Updates App Cloner's FreeFormWindow bounds (free_form_window_*) + Android task bounds
     * in a single shell call so the clone opens in true landscape fullscreen without fighting App Cloner.
     */
    private fun ensureCloneLandscapeFullscreen(pkg: String, fullW: Int, fullH: Int): Rect {
        Rejoiner.syncAppClonerBounds(pkg, Rect(0, 0, fullW, fullH))
        val bounds = PilotCore.findOuterWindowBounds(pkg)
        val taskId = PilotCore.findTaskId(pkg)

        val cmds = StringBuilder()
        if (bounds != null && (bounds.width() < fullW - 40 || bounds.height() < fullH - 80)) {
            val maxX = (bounds.right - 56).coerceIn(10, fullW - 10)
            val maxY = (bounds.top + 22).coerceIn(8, fullH - 10)
            cmds.append("input tap $maxX $maxY; sleep 0.25; ")
        }
        if (taskId != null) {
            cmds.append("am task set-windowing-mode $taskId 1 >/dev/null 2>&1; am task resize $taskId 0 0 $fullW $fullH >/dev/null 2>&1")
        }
        if (cmds.isNotEmpty()) {
            SuShell.exec(cmds.toString())
        }
        val after = PilotCore.findOuterWindowBounds(pkg)
        return if (after != null && after.width() > 300) after else Rect(0, 0, fullW, fullH)
    }

    private fun extractDeltaUrlFromLogsOrClip(ctx: Context): String {
        val clip = readClipboard(ctx)
        if (clip.startsWith("http", true)) return clip

        // Delta's Loader.openWebsite(url) fires Intent(ACTION_VIEW, url) — check recent ActivityTaskManager log
        val logHit = SuShell.exec(
            "logcat -d -t 40 -s ActivityTaskManager:I ActivityManager:I 2>/dev/null | " +
            "grep -oE 'https?://[^ }\"\\x27]+(platorelay|lootlabs|loot-link|lootdest|linkvertise|work\\.ink)[^ }\"\\x27]*' | tail -n 1"
        ).trim()
        return if (logHit.startsWith("http", true)) logHit else ""
    }

    private fun fetchFreshDeltaUrlFromAvailableClone(ctx: Context, gen: Long): String {
        val allClones = Rejoiner.discoverClones().sortedBy { it.pkg }
        val availableClones = allClones.filter { !it.paused && Rejoiner.hasLoggedInAccount(ctx, it.pkg) }

        if (availableClones.isEmpty()) {
            updateBanner("IDLE (NO LOGGED-IN CLONE)")
            PilotCore.log("[DELTA-KEY] No logged-in Roblox clone available")
            return ""
        }

        val (fullW, fullH) = getLandscapeDisplayDims()

        for (clone in availableClones) {
            if (cancelFlag.get() || runGeneration.get() != gen) return ""

            val slotLabel = clone.pkg.removePrefix("com.roblox.")
            updateBanner("DELTA KEY: OPENING $slotLabel FULLSCREEN")
            PilotCore.log("[DELTA-KEY] Launching available clone ($slotLabel / ${clone.username}) fullscreen (${fullW}x${fullH}) on Baseplate ($BASEPLATE_PLACE_ID)...")

            // Pre-write fullscreen bounds into App Cloner's shared_prefs BEFORE launching
            Rejoiner.syncAppClonerBounds(clone.pkg, Rect(0, 0, fullW, fullH))
            setClipboard(ctx, "")
            SuShell.exec(
                "logcat -c 2>/dev/null; " +
                "am force-stop ${clone.pkg}; sleep 0.3; " +
                "am start --windowingMode 1 -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1"
            )
            clone.lastLaunchMs = System.currentTimeMillis()
            clone.lastPingMs = 0L
            clone.launchPending = false
            clone.reportedOnline = false

            if (!sleepSafe(8_500L, gen)) return ""

            val box = ensureCloneLandscapeFullscreen(clone.pkg, fullW, fullH)
            val w = box.width().coerceAtLeast(fullW)
            val h = box.height().coerceAtLeast(fullH)

            // Calibrated Receive Key targets for Delta's centered landscape prompt
            val tapGrid = listOf(
                (box.left + (w * 0.37f).toInt()) to (box.top + (h * 0.66f).toInt()),
                (box.left + (w * 0.37f).toInt()) to (box.top + (h * 0.72f).toInt()),
                (box.left + (w * 0.45f).toInt()) to (box.top + (h * 0.66f).toInt()),
                (box.left + (w * 0.37f).toInt()) to (box.top + (h * 0.60f).toInt()),
                (box.left + (w * 0.56f).toInt()) to (box.top + (h * 0.66f).toInt())
            )

            val startTs = System.currentTimeMillis()
            var round = 0
            while ((System.currentTimeMillis() - startTs) < 28_000L) {
                if (cancelFlag.get() || runGeneration.get() != gen) return ""

                val (tx, ty) = tapGrid[round % tapGrid.size]
                round += 1

                updateBanner("DELTA KEY: TAP RECEIVE KEY ($tx, $ty)")
                // Bring clone to front + tap Receive Key in a single shell call (zero lag)
                SuShell.exec("monkey -p ${clone.pkg} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; input tap $tx $ty")

                if (!sleepSafe(1300L, gen)) return ""

                val caughtUrl = extractDeltaUrlFromLogsOrClip(ctx)
                if (caughtUrl.isNotEmpty()) {
                    // Stop Chrome immediately if Delta's Loader.openWebsite() launched it
                    SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                    val cfg = Rejoiner.loadConfig(ctx)
                    Rejoiner.saveConfig(ctx, cfg.copy(deltaPlatoUrl = caughtUrl))
                    PilotCore.log("[DELTA-KEY] Caught fresh key URL from $slotLabel: $caughtUrl")
                    return caughtUrl
                }
            }
        }
        return ""
    }

    fun startDeltaRenewal(ctx: Context, explicitUrl: String = "") {
        cancelFlag.set(false)
        val gen = runGeneration.incrementAndGet()
        running.set(true)
        updateBanner("DELTA KEY: PREPARING CLONE")

        Thread {
            try {
                PilotCore.enableSystemAdBlocker()
                Rejoiner.deployBridgeLua(ctx, Rejoiner.loadConfig(ctx))

                var targetUrl = explicitUrl.trim().ifEmpty { Rejoiner.loadConfig(ctx).deltaPlatoUrl }

                if (targetUrl.isEmpty()) {
                    targetUrl = fetchFreshDeltaUrlFromAvailableClone(ctx, gen)
                    if (cancelFlag.get() || runGeneration.get() != gen) return@Thread
                }

                if (targetUrl.isEmpty()) {
                    PilotCore.log("[DELTA-KEY] Could not obtain PlatoRelay URL from available clones")
                    return@Thread
                }

                openInAppWebConsole(ctx, targetUrl, interactiveLogin = false)
                val outcome = solvePortalInsideWebView(ctx, gen, isNousigiPool = false)

                if (outcome == PortalOutcome.EXPIRED_LINK && !cancelFlag.get() && runGeneration.get() == gen) {
                    destroyWebViewConsole()
                    PilotCore.log("[DELTA-KEY] PlatoRelay link is EXPIRED/INVALID — clearing saved URL & fetching fresh link...")
                    updateBanner("EXPIRED LINK -> RE-FETCHING FROM CLONE")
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
        cancelFlag.set(false)
        val gen = runGeneration.incrementAndGet()
        running.set(true)
        updateBanner("NOUSIGI 5-KEY: IN-APP CONSOLE")

        Thread {
            try {
                PilotCore.enableSystemAdBlocker()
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
        val deadline = System.currentTimeMillis() + (if (isNousigiPool) 360_000L else 300_000L)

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

                function fireClick(el) {
                    el.scrollIntoView({ block: 'center' });
                    const opts = { bubbles: true, cancelable: true, view: window };
                    el.dispatchEvent(new PointerEvent('pointerdown', opts));
                    el.dispatchEvent(new MouseEvent('mousedown', opts));
                    el.dispatchEvent(new PointerEvent('pointerup', opts));
                    el.dispatchEvent(new MouseEvent('mouseup', opts));
                    el.click();
                }

                function isUsable(el) {
                    if (!el || el.disabled || el.offsetParent === null) return false;
                    if (el.getAttribute('aria-disabled') === 'true') return false;
                    if (el.classList && (el.classList.contains('disabled') || el.classList.contains('opacity-50'))) return false;
                    const st = window.getComputedStyle(el);
                    if (st.pointerEvents === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.45) return false;
                    return true;
                }

                const now = Date.now();

                // 1. Cloudflare Turnstile / Human verification left checkbox
                const verifySelectors = [
                    'iframe[src*="challenges.cloudflare.com"]',
                    'iframe[src*="turnstile"]',
                    'iframe[src*="hcaptcha"]',
                    '[class*="cf-turnstile"]',
                    '[id*="cf-turnstile"]',
                    '[class*="turnstile"]',
                    '[id*="turnstile"]'
                ];
                for (const sel of verifySelectors) {
                    const el = document.querySelector(sel);
                    if (!el || el.offsetParent === null) continue;
                    const lastVerify = parseInt(el.dataset.pilotVerifyTs || '0', 10);
                    if (now - lastVerify < 5500) continue;
                    el.dataset.pilotVerifyTs = String(now);
                    el.scrollIntoView({ block: 'center' });
                    const r = el.getBoundingClientRect();
                    if (r.width > 20 && r.height > 16) {
                        const boxX = r.left + Math.min(24, r.width * 0.10);
                        const boxY = r.top + (r.height * 0.50);
                        return 'VERIFY_BOX:' + boxX.toFixed(1) + ',' + boxY.toFixed(1) + ',Verify Human';
                    }
                }

                // 2. 'Confirm you are human' card/widget -> target left checkbox
                const allEls = Array.from(document.querySelectorAll('div, section, button, a, label, span'));
                for (const el of allEls) {
                    const txt = (el.innerText || '').trim().toLowerCase();
                    if (!txt || txt.length > 140) continue;
                    if (txt.includes('confirm you are human') || txt.includes('verify you are human')) {
                        const r = el.getBoundingClientRect();
                        if (r.width < 120 || r.height < 28) continue;
                        const lastHuman = parseInt(el.dataset.pilotHumanTs || '0', 10);
                        if (now - lastHuman < 5500) continue;
                        el.dataset.pilotHumanTs = String(now);
                        el.scrollIntoView({ block: 'center' });
                        const updated = el.getBoundingClientRect();
                        const boxX = updated.left + Math.min(28, updated.width * 0.12);
                        const boxY = updated.top + (updated.height * 0.55);
                        return 'VERIFY_BOX:' + boxX.toFixed(1) + ',' + boxY.toFixed(1) + ',Confirm Human';
                    }
                }

                // 3. Done / Claim / Unlock / Continue / Copy buttons
                const unlockTargets = [
                    'copy key', 'copy', 'done', 'claim reward', 'unlock content', 'unlock', 'get key', 'receive key',
                    'create key', 'generate key', 'continue', 'go to destination',
                    'proceed to target', 'free access', 'authorize', 'allow', 'next', 'claim', 'verify'
                ];
                const clickables = Array.from(document.querySelectorAll('button, a, [role="button"], input[type="button"], input[type="submit"]'));
                for (const el of clickables) {
                    if (!isUsable(el)) continue;
                    const txt = (el.innerText || el.value || el.getAttribute('aria-label') || '').trim().toLowerCase();
                    if (!txt || txt.length > 52) continue;
                    if (txt.includes('sponsored') || txt.includes('download') || txt.includes('install')) continue;
                    if (unlockTargets.some(t => txt === t || txt.startsWith(t))) {
                        const lastBtn = parseInt(el.dataset.pilotBtnTs || '0', 10);
                        if (now - lastBtn < 3500) continue;
                        el.dataset.pilotBtnTs = String(now);
                        fireClick(el);
                        return 'CLICKED:' + txt;
                    }
                }

                // 4. Parallel LootLabs tasks
                const taskKeywords = [
                    'confirm you are human', 'confirm', 'human', 'verification',
                    'complete', 'read', 'article', 'discover', 'explore', 'visit', 'website',
                    'search results', 'click', 'view', 'open', 'offer', 'task', 'step',
                    'start', 'search', 'browse', 'rewarded'
                ];
                const taskCandidates = Array.from(document.querySelectorAll(
                    'a, button, [role="button"], [class*="task"], [class*="step"], [class*="item"], [class*="card"], [class*="offer"], div'
                ));
                let runningTimers = 0;
                for (const el of taskCandidates) {
                    const rawTxt = (el.innerText || el.getAttribute('aria-label') || '').trim();
                    const low = rawTxt.toLowerCase();
                    if (!low || low.length < 4 || low.length > 130) continue;
                    if (low.includes('complete tasks to continue') || low.includes('claim reward')) continue;

                    const r = el.getBoundingClientRect();
                    if (r.width < 120 || r.height < 28 || r.height > 140) continue;

                    if (low.includes('completed') || low.includes('verified') || low.includes('done') ||
                        low.includes('✓') || low.includes('✔')) {
                        continue;
                    }

                    if (/\b\d+\s*s\b/.test(low) || /\b0:\d{2}\b/.test(low) || low.includes('checking') || low.includes('in progress')) {
                        runningTimers++;
                        continue;
                    }

                    if (!isUsable(el)) continue;
                    const lastTry = parseInt(el.dataset.pilotTaskTs || '0', 10);
                    if (now - lastTry < 15000) {
                        runningTimers++;
                        continue;
                    }

                    const href = (el.getAttribute('href') || '').toLowerCase();
                    const isExternalTaskLink = href.startsWith('http') && !href.includes(location.hostname);
                    const matchesTaskText = taskKeywords.some(k => low.includes(k));

                    if (isExternalTaskLink || matchesTaskText) {
                        el.dataset.pilotTaskTs = String(now);
                        fireClick(el);
                        const shortLabel = rawTxt.replace(/\s+/g, ' ').slice(0, 26);
                        return 'TASK_TAP:' + Math.round(r.left) + ',' + Math.round(r.top) + ',' + Math.round(r.width) + ',' + Math.round(r.height) + ',' + shortLabel;
                    }
                }

                if (runningTimers > 0) {
                    return 'TIMERS:' + runningTimers + ' TASK TIMER(S) RUNNING';
                }

                return 'WAIT:' + (document.title || location.hostname);
            })()
        """.trimIndent()

        while (System.currentTimeMillis() < deadline) {
            if (!sleepSafe(2100L, gen)) return PortalOutcome.CANCELLED_OR_TIMEOUT

            val clip = readClipboard(ctx)
            if (looksLikeValidKey(clip) && clip !in collectedKeys) {
                if (onCapturedKey(ctx, clip, collectedKeys, targetCount, isNousigiPool)) {
                    return PortalOutcome.SUCCESS
                }
            }

            val domRes = evalJsInWebView(domAutomationJs)
            when {
                domRes == "EXPIRED" -> {
                    updateBanner("EXPIRED LINK DETECTED")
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
                domRes.startsWith("VERIFY_BOX:") -> {
                    val parts = domRes.removePrefix("VERIFY_BOX:").split(",", limit = 3)
                    if (parts.size >= 2) {
                        val x = parts[0].toFloatOrNull() ?: 0f
                        val y = parts[1].toFloatOrNull() ?: 0f
                        val label = parts.getOrNull(2).orEmpty().uppercase().take(20)
                        updateBanner("🛡️ TAP CHECKBOX: $label")
                        PilotCore.log("[VERIFY] Tapping human checkbox at CSS ($x, $y)")
                        tapWebViewCssPoint(x, y)
                    }
                }
                domRes.startsWith("TASK_TAP:") -> {
                    val parts = domRes.removePrefix("TASK_TAP:").split(",", limit = 5)
                    if (parts.size >= 5) {
                        val l = parts[0].toFloatOrNull() ?: 0f
                        val t = parts[1].toFloatOrNull() ?: 0f
                        val w = parts[2].toFloatOrNull() ?: 0f
                        val h = parts[3].toFloatOrNull() ?: 0f
                        val taskLabel = parts[4].trim()
                        updateBanner("🎯 STARTED TASK: ${taskLabel.uppercase()}")
                        PilotCore.log("[TASK] Clicking LootLabs task '$taskLabel'")
                        tapWebViewCssRect(l, t, w, h)
                    }
                }
                domRes.startsWith("TIMERS:") -> {
                    val info = domRes.removePrefix("TIMERS:")
                    updateBanner("⏳ $info...")
                }
                domRes.startsWith("CLICKED:") -> {
                    val btnLabel = domRes.removePrefix("CLICKED:").uppercase().take(24)
                    updateBanner("⚡ STEP: $btnLabel")
                    PilotCore.log("[WEBVIEW] Clicked '$btnLabel' in page DOM")
                }
                domRes.startsWith("WAIT:") -> {
                    val pageTag = domRes.removePrefix("WAIT:").take(22)
                    val bannerMsg = if (isNousigiPool) {
                        "POOL (${collectedKeys.size}/5) • $pageTag"
                    } else {
                        "SCANNING • $pageTag"
                    }
                    updateBanner(bannerMsg)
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
            updateBanner("🔑 DELTA KEY CAPTURED!")
            PilotCore.onAlert?.invoke("🔑 Delta Key Ready", "Captured & copied Delta key to clipboard via Pilot Web Console.")
            return true
        } else {
            val hostCloud = PilotCore.getCloud(ctx)
            val pool = PilotCore.setKeyHostPool(ctx, hostCloud, collectedKeys.toList())
            if (pool.isNotEmpty()) {
                updateNousigiKeyEverywhere(ctx, pool[0].key)
            }
            if (collectedKeys.size >= targetCount) {
                updateBanner("👑 NOUSIGI 5/5 KEYS READY")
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
}