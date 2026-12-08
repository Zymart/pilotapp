package com.pilot.bot

import android.annotation.SuppressLint
import android.annotation.TargetApi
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
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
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

data class KeyCheckpoint(
    val url: String,
    val isNousigiPool: Boolean,
    val completedTasks: List<String>,
    val collectedKeys: List<String>,
    val updatedAtMs: Long
)

/**
 * Low-Lag, Crash-Proof Sequential Key Automator:
 * - Arms Root Guardian even when running standalone (no Discord token required) so any LMK
 *   process kill auto-restarts Pilot within 4s and resumes /sdcard/pilot_key_checkpoint.json.
 * - Uses software WebView rendering + CSS animation freeze to prevent GPU/RAM spikes on Task 2.
 * - Detaches dead WebViews before destroying so Chromium RenderProcessGone never crashes Pilot.
 */
object KeyAutomator {
    const val BASEPLATE_PLACE_ID = "1818"
    private const val CHECKPOINT_FILE = "/sdcard/pilot_key_checkpoint.json"
    private const val CHECKPOINT_TTL_MS = 45 * 60_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private val runGeneration = AtomicLong(0L)
    private val clipListenerAttached = AtomicBoolean(false)
    private val rendererRecovering = AtomicBoolean(false)

    @Volatile private var liveStatus = "IDLE"
    @Volatile private var appInForeground = false
    @Volatile private var cachedDisplayDims: Pair<Int, Int>? = null
    @Volatile private var detectedPortalUrl: String = ""
    @Volatile private var currentPortalUrl: String = ""
    @Volatile private var currentIsNousigiPool: Boolean = false
    @Volatile private var lastHandledClipUrl: String = ""
    @Volatile private var lastHandledClipTs: Long = 0L

    @Volatile private var activeWindowManager: WindowManager? = null
    @Volatile private var activeOverlayRoot: LinearLayout? = null
    @Volatile private var activeWebView: WebView? = null
    @Volatile private var activeTitleTv: TextView? = null
    @Volatile private var activeStatusTv: TextView? = null
    @Volatile private var lastHumanNotifyTs: Long = 0L

    private val AD_AND_HEAVY_MEDIA_KEYWORDS = listOf(
        "doubleclick", "googlesyndication", "googleadservices", "adservice.google",
        "popads", "popcash", "propellerads", "adsterra", "exoclick", "clickadu",
        "hilltopads", "monetag", "trafficjunky", "admaven", "juicyads", "richpush",
        "onclickalgo", "acscdn", "bet365", "1xbet", "taboola", "outbrain", "mgid",
        "adnxs", "rubiconproject", "pubmatic", "criteo", "zedo", "revcontent",
        "googlevideo.com", "youtube.com/embed", "youtube-nocookie.com",
        ".mp4", ".m3u8", ".webm", ".ts?", "clarity.ms", "hotjar", "sentry.io",
        "googletagmanager", "google-analytics", "connect.facebook.net"
    )

    private val KEY_PORTAL_HOSTS = listOf(
        "platorelay.com", "platoboost.com", "lootlabs.gg", "loot-link.com", "loot-links.com",
        "lootdest.org", "lootdest.com", "linkvertise.com", "link-target.net",
        "link-to.net", "direct-link.net", "work.ink", "bstlar.com", "nousigi.com"
    )

    private val LOCKER_AND_PORTAL_HOSTS = KEY_PORTAL_HOSTS + listOf(
        "discord.com", "cloudflare.com", "challenges.cloudflare.com"
    )

    fun isRunning(): Boolean = running.get()
    fun getLiveStatusText(): String = liveStatus

    fun setAppForeground(fg: Boolean) {
        appInForeground = fg
    }

    fun isKeyPortalUrl(raw: String): Boolean {
        val clean = raw.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return false
        val host = runCatching { Uri.parse(clean).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isEmpty()) return false
        return KEY_PORTAL_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    @Synchronized
    fun saveCheckpoint(
        ctx: Context,
        url: String,
        isNousigiPool: Boolean,
        completedTasks: List<String> = emptyList(),
        collectedKeys: List<String> = emptyList()
    ) {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return
        val obj = JSONObject()
            .put("url", cleanUrl)
            .put("nousigi", isNousigiPool)
            .put("tasks", JSONArray(completedTasks.distinct()))
            .put("keys", JSONArray(collectedKeys.distinct()))
            .put("ts", System.currentTimeMillis())
        val raw = obj.toString()
        PilotCore.prefs(ctx).edit().putString("key_checkpoint_json", raw).apply()
        runCatching { File(CHECKPOINT_FILE).writeText(raw) }
        runCatching { CookieManager.getInstance().flush() }
    }

    @Synchronized
    fun loadCheckpoint(ctx: Context): KeyCheckpoint? {
        val raw = PilotCore.prefs(ctx).getString("key_checkpoint_json", "").orEmpty().ifBlank {
            runCatching {
                val f = File(CHECKPOINT_FILE)
                if (f.exists()) f.readText() else ""
            }.getOrDefault("")
        }
        if (raw.isBlank()) return null
        return runCatching {
            val obj = JSONObject(raw)
            val url = obj.optString("url", "").trim()
            val ts = obj.optLong("ts", 0L)
            if (url.isEmpty() || (System.currentTimeMillis() - ts) > CHECKPOINT_TTL_MS) {
                clearCheckpoint(ctx)
                return null
            }
            val tasksArr = obj.optJSONArray("tasks") ?: JSONArray()
            val keysArr = obj.optJSONArray("keys") ?: JSONArray()
            val tasks = (0 until tasksArr.length()).mapNotNull { tasksArr.optString(it).takeIf { s -> s.isNotBlank() } }
            val keys = (0 until keysArr.length()).mapNotNull { keysArr.optString(it).takeIf { s -> s.isNotBlank() } }
            KeyCheckpoint(
                url = url,
                isNousigiPool = obj.optBoolean("nousigi", false),
                completedTasks = tasks,
                collectedKeys = keys,
                updatedAtMs = ts
            )
        }.getOrNull()
    }

    @Synchronized
    fun clearCheckpoint(ctx: Context) {
        PilotCore.prefs(ctx).edit().remove("key_checkpoint_json").apply()
        runCatching { File(CHECKPOINT_FILE).delete() }
        SuShell.exec("rm -f '$CHECKPOINT_FILE' >/dev/null 2>&1")
    }

    private fun ensureClipboardAccess(ctx: Context) {
        SuShell.exec(
            "cmd appops set ${ctx.packageName} READ_CLIPBOARD allow >/dev/null 2>&1; " +
            "cmd appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1"
        )
    }

    fun attachClipboardDetector(ctx: Context) {
        val appCtx = ctx.applicationContext
        ensureClipboardAccess(appCtx)
        if (clipListenerAttached.compareAndSet(false, true)) {
            mainHandler.post {
                runCatching {
                    val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.addPrimaryClipChangedListener {
                        val clip = runCatching {
                            cm.primaryClip?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)?.coerceToText(appCtx)?.toString()?.trim().orEmpty()
                        }.getOrDefault("")
                        if (clip.isEmpty()) return@addPrimaryClipChangedListener

                        if (isKeyPortalUrl(clip)) {
                            val now = System.currentTimeMillis()
                            if (clip == lastHandledClipUrl && (now - lastHandledClipTs) < 12_000L) {
                                return@addPrimaryClipChangedListener
                            }
                            lastHandledClipUrl = clip
                            lastHandledClipTs = now
                            detectedPortalUrl = clip
                            PilotCore.log("[CLIP-DETECT] Caught key portal URL -> $clip")

                            if (!running.get()) {
                                SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                                startDeltaRenewal(appCtx, explicitUrl = clip)
                            }
                        }
                    }
                }.onFailure {
                    clipListenerAttached.set(false)
                }
            }
        }

        if (!running.get() && !cancelFlag.get()) {
            val pending = loadCheckpoint(appCtx)
            if (pending != null && pending.url.isNotBlank()) {
                PilotCore.log("[CHECKPOINT] Auto-resuming unfinished key session after restart...")
                if (pending.isNousigiPool) {
                    startNousigiKeyGeneration(appCtx, pending.url)
                } else {
                    startDeltaRenewal(appCtx, explicitUrl = pending.url)
                }
            }
        }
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
        detectedPortalUrl = ""
        runGeneration.incrementAndGet()
        running.set(false)
        liveStatus = "IDLE"
        if (!PilotCore.isRunning) {
            PilotCore.stopRootGuardian()
        }
        destroyWebViewConsole()
    }

    private fun sleepSafe(ms: Long, gen: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cancelFlag.get() || runGeneration.get() != gen) return false
            PilotCore.touchHeartbeat()
            val step = (end - System.currentTimeMillis()).coerceIn(1L, 450L)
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
    private fun configureStandardWebView(wv: WebView, blockImagesInitially: Boolean = true) {
        wv.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = false
            setGeolocationEnabled(false)
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            blockNetworkImage = blockImagesInitially
            loadsImagesAutomatically = !blockImagesInitially
            cacheMode = WebSettings.LOAD_NO_CACHE
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace(Regex("""Version/\d+\.\d+\s*"""), "")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false) }
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)
    }

    private fun setWebViewImagesEnabled(enabled: Boolean) {
        mainHandler.post {
            runCatching {
                activeWebView?.settings?.apply {
                    if (blockNetworkImage == enabled) {
                        blockNetworkImage = !enabled
                        loadsImagesAutomatically = enabled
                    }
                }
            }
        }
    }

    private fun setConsoleInteractive(interactive: Boolean) {
        mainHandler.post {
            runCatching {
                val root = activeOverlayRoot ?: return@runCatching
                val wm = activeWindowManager ?: return@runCatching
                val lp = root.layoutParams as? WindowManager.LayoutParams ?: return@runCatching
                val targetFlags = if (interactive) {
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                } else {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                }
                if (lp.flags != targetFlags) {
                    lp.flags = targetFlags
                    wm.updateViewLayout(root, lp)
                }
            }
        }
    }

    private fun notifyHumanVerificationNeeded(ctx: Context, isNousigiPool: Boolean) {
        setConsoleInteractive(true)
        setWebViewImagesEnabled(true)
        updateBanner("⚠️ HUMAN VERIFICATION NEEDED — TAP TO SOLVE")
        val now = System.currentTimeMillis()
        if ((now - lastHumanNotifyTs) < 45_000L) return
        lastHumanNotifyTs = now

        val deviceName = PilotCore.getCloud(ctx)
        val keyKind = if (isNousigiPool) "Nousigi Key Pool" else "Delta Key"
        val portal = currentPortalUrl.ifBlank { "Key Portal" }
        PilotCore.log("[VERIFY] Human verification required on $deviceName ($portal)")
        PilotCore.onAlert?.invoke(
            "⚠️ Human Verification Needed",
            "**Device Name:** `$deviceName`\n" +
                "**Need:** Complete the human verification on this device to continue getting the $keyKind.\n" +
                "**Portal:** `$portal`"
        )
    }

    private fun isLockerOrPortalUrl(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isEmpty()) return true
        return LOCKER_AND_PORTAL_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    private fun buildConsoleWebChromeClient(): WebChromeClient {
        return object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean = false

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }
        }
    }

    private fun buildConsoleWebViewClient(appCtx: Context, interactiveLogin: Boolean): WebViewClient {
        return object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString()?.lowercase().orEmpty()
                if (reqUrl.isNotEmpty() && AD_AND_HEAVY_MEDIA_KEYWORDS.any { reqUrl.contains(it) }) {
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
                if (AD_AND_HEAVY_MEDIA_KEYWORDS.any { low.contains(it) }) {
                    return true
                }
                if (!interactiveLogin && request?.isForMainFrame == true && !isLockerOrPortalUrl(nextUrl)) {
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                super.onPageFinished(view, loadedUrl)
                runCatching { CookieManager.getInstance().flush() }
                val clean = loadedUrl.orEmpty()
                if (!interactiveLogin && clean.startsWith("http", true) && isLockerOrPortalUrl(clean)) {
                    currentPortalUrl = clean
                    val existing = loadCheckpoint(appCtx)
                    saveCheckpoint(
                        appCtx,
                        url = clean,
                        isNousigiPool = currentIsNousigiPool,
                        completedTasks = existing?.completedTasks ?: emptyList(),
                        collectedKeys = existing?.collectedKeys ?: emptyList()
                    )
                    runCatching {
                        view?.evaluateJavascript(
                            """
                            (function(){
                                if (document.getElementById('pilot-lite-css')) return;
                                const s = document.createElement('style');
                                s.id = 'pilot-lite-css';
                                s.textContent = '*, *::before, *::after { animation-duration: 0.001ms !important; transition-duration: 0.001ms !important; box-shadow: none !important; backdrop-filter: none !important; }';
                                (document.head || document.documentElement).appendChild(s);
                            })();
                            """.trimIndent(),
                            null
                        )
                    }
                }
                val host = runCatching { Uri.parse(clean).host.orEmpty() }.getOrDefault("")
                if (host.isNotEmpty()) {
                    activeTitleTv?.text = "CONSOLE • $host"
                }
            }

            @TargetApi(Build.VERSION_CODES.O)
            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                PilotCore.log("[WEBVIEW-RECOVER] Renderer killed (didCrash=${detail?.didCrash()}) — rebuilding safely...")
                rebuildWebViewInPlace(appCtx, interactiveLogin)
                return true
            }
        }
    }

    private fun detachAndDestroyWebViewSafely(root: LinearLayout?, wv: WebView?) {
        if (wv == null) return
        runCatching {
            wv.stopLoading()
            root?.removeView(wv)
        }
        mainHandler.postDelayed({
            runCatching { wv.destroy() }
        }, 350L)
    }

    private fun rebuildWebViewInPlace(ctx: Context, interactiveLogin: Boolean = false) {
        val appCtx = ctx.applicationContext
        if (!rendererRecovering.compareAndSet(false, true)) return
        mainHandler.post {
            try {
                val root = activeOverlayRoot
                val oldWv = activeWebView
                activeWebView = null
                detachAndDestroyWebViewSafely(root, oldWv)

                if (root != null && !cancelFlag.get()) {
                    val resumeUrl = loadCheckpoint(appCtx)?.url
                        ?.ifBlank { currentPortalUrl }
                        ?: currentPortalUrl
                    val freshWv = WebView(appCtx).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            0,
                            1f
                        )
                        configureStandardWebView(this, blockImagesInitially = !interactiveLogin)
                        webChromeClient = buildConsoleWebChromeClient()
                        webViewClient = buildConsoleWebViewClient(appCtx, interactiveLogin)
                    }
                    root.addView(freshWv)
                    activeWebView = freshWv
                    if (resumeUrl.isNotBlank()) {
                        activeStatusTv?.text = "♻️ RECOVERED SESSION — RESUMING..."
                        freshWv.loadUrl(resumeUrl)
                    }
                }
            } catch (t: Throwable) {
                PilotCore.log("[WEBVIEW-RECOVER-ERR] ${t.message}")
            } finally {
                rendererRecovering.set(false)
            }
        }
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
                            clearCheckpoint(appCtx)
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
                    configureStandardWebView(this, blockImagesInitially = !interactiveLogin)
                    webChromeClient = buildConsoleWebChromeClient()
                    webViewClient = buildConsoleWebViewClient(appCtx, interactiveLogin)
                }

                root.addView(wv)
                wm.addView(root, params)

                activeWindowManager = wm
                activeOverlayRoot = root
                activeWebView = wv
                activeTitleTv = titleTv
                activeStatusTv = statusTv

                if (initialUrl.isNotBlank()) {
                    currentPortalUrl = initialUrl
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
        val oldWv = activeWebView
        activeWebView = null
        val root = activeOverlayRoot
        activeOverlayRoot = null
        val wm = activeWindowManager
        activeWindowManager = null
        activeTitleTv = null
        activeStatusTv = null

        detachAndDestroyWebViewSafely(root, oldWv)
        runCatching {
            if (root != null) {
                wm?.removeViewImmediate(root)
            }
        }
    }

    private fun evalJsInWebView(jsCode: String): String {
        if (rendererRecovering.get()) return ""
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
        latch.await(2500, TimeUnit.MILLISECONDS)
        return resultStr
    }

    private fun tapWebViewNormalizedPoint(normX: Float, normY: Float) {
        if (rendererRecovering.get()) return
        val wv = activeWebView ?: return
        var screenX = -1
        var screenY = -1
        val latch = CountDownLatch(1)
        mainHandler.post {
            runCatching {
                val loc = IntArray(2)
                wv.getLocationOnScreen(loc)
                val w = wv.width.coerceAtLeast(100)
                val h = wv.height.coerceAtLeast(100)
                screenX = loc[0] + (w * normX.coerceIn(0.02f, 0.98f)).toInt()
                screenY = loc[1] + (h * normY.coerceIn(0.02f, 0.98f)).toInt()
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        if (screenX > 0 && screenY > 0) {
            SuShell.exec("input tap $screenX $screenY")
        }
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
        latch.await(1200, TimeUnit.MILLISECONDS)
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
        latch.await(1200, TimeUnit.MILLISECONDS)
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

    private fun maximizeAndGetLiveBounds(pkg: String, fullW: Int, fullH: Int, allowHeaderTap: Boolean = false): Rect {
        Rejoiner.syncAppClonerBounds(pkg, Rect(0, 0, fullW, fullH))
        val taskId = PilotCore.findTaskId(pkg)
        if (taskId != null) {
            SuShell.exec("am task set-windowing-mode $taskId 1 >/dev/null 2>&1; am task resize $taskId 0 0 $fullW $fullH >/dev/null 2>&1")
        }
        var bounds = PilotCore.findOuterWindowBounds(pkg)
        if (allowHeaderTap && bounds != null && bounds.top > 10 && (bounds.width() < fullW - 40 || bounds.height() < fullH - 80)) {
            val maxX = (bounds.right - 64).coerceIn(10, fullW - 10)
            val maxY = (bounds.top + 20).coerceIn(8, fullH - 10)
            SuShell.exec("input tap $maxX $maxY; sleep 0.25")
            bounds = PilotCore.findOuterWindowBounds(pkg)
        }
        return bounds ?: Rect(0, 0, fullW, fullH)
    }

    private fun checkCaughtPortalUrl(ctx: Context): String {
        val live = detectedPortalUrl
        if (isKeyPortalUrl(live)) return live

        val clip = readClipboard(ctx)
        if (isKeyPortalUrl(clip)) {
            detectedPortalUrl = clip
            return clip
        }

        val logHit = SuShell.exec(
            "logcat -d -t 40 -s ActivityTaskManager:I ActivityManager:I 2>/dev/null | " +
            "grep -oE 'https?://[^ }\"\\x27]+(platorelay|platoboost|lootlabs|loot-link|lootdest|linkvertise|work\\.ink|bstlar)[^ }\"\\x27]*' | tail -n 1"
        ).trim()
        if (isKeyPortalUrl(logHit)) {
            detectedPortalUrl = logHit
            return logHit
        }
        return ""
    }

    private fun findReceiveKeyXmlButton(box: Rect): Pair<Int, Int>? {
        val out = SuShell.exec("rm -f /sdcard/pilot_key_ui.xml && timeout 4 uiautomator dump --compressed /sdcard/pilot_key_ui.xml 2>&1")
        if (!out.contains("dumped", ignoreCase = true)) return null
        val xml = SuShell.exec("cat /sdcard/pilot_key_ui.xml 2>/dev/null")
        if (xml.isBlank()) return null

        val nodeRx = Regex("""<node\b([^>]+)>""")
        val textRx = Regex("""\btext="([^"]*)"""")
        val descRx = Regex("""\bcontent-desc="([^"]*)"""")
        val boundsRx = Regex("""\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"""")

        for (m in nodeRx.findAll(xml)) {
            val attrs = m.groupValues[1]
            val textVal = textRx.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase().orEmpty()
            val descVal = descRx.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase().orEmpty()
            val matched = listOf(textVal, descVal).any { label ->
                label.contains("receive key") ||
                    label.contains("get key") ||
                    label.contains("copy key") ||
                    label.contains("copy link")
            }
            if (!matched) continue

            val bm = boundsRx.find(attrs) ?: continue
            val cx = (bm.groupValues[1].toInt() + bm.groupValues[3].toInt()) / 2
            val cy = (bm.groupValues[2].toInt() + bm.groupValues[4].toInt()) / 2
            if (cx in box.left..box.right && cy in box.top..box.bottom) {
                return cx to cy
            }
        }
        return null
    }

    private fun fetchFreshDeltaUrlFromAvailableClone(ctx: Context, gen: Long): String {
        ensureClipboardAccess(ctx)
        val allClones = Rejoiner.discoverClones().sortedBy { it.pkg }
        val availableClones = allClones.filter { !it.paused && Rejoiner.hasLoggedInAccount(ctx, it.pkg) }

        if (availableClones.isEmpty()) {
            updateBanner("WAITING FOR LOGGED-IN CLONE...")
            PilotCore.log("[DELTA-KEY] No logged-in Roblox clone available yet")
            return ""
        }

        val (fullW, fullH) = getLandscapeDisplayDims()

        for (clone in availableClones) {
            if (cancelFlag.get() || runGeneration.get() != gen) return ""

            val earlyUrl = checkCaughtPortalUrl(ctx)
            if (earlyUrl.isNotEmpty()) return earlyUrl

            val slotLabel = clone.pkg.removePrefix("com.roblox.")
            updateBanner("DELTA KEY: OPENING $slotLabel FULLSCREEN")
            PilotCore.log("[DELTA-KEY] Launching available clone ($slotLabel / ${clone.username}) fullscreen (${fullW}x${fullH}) on Baseplate ($BASEPLATE_PLACE_ID)...")

            SuShell.exec("logcat -c 2>/dev/null; am force-stop ${clone.pkg}")
            if (!sleepSafe(350L, gen)) return ""

            Rejoiner.syncAppClonerBounds(clone.pkg, Rect(0, 0, fullW, fullH))
            setClipboard(ctx, "")
            detectedPortalUrl = ""

            val launchTs = System.currentTimeMillis()
            SuShell.exec("am start --windowingMode 1 -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1")
            clone.lastLaunchMs = launchTs
            clone.lastPingMs = 0L
            clone.launchPending = false
            clone.reportedOnline = false

            // Wait up to 16s for Baseplate + Delta overlay to finish loading (exit early if bridge pings or URL appears)
            val loadEnd = System.currentTimeMillis() + 16_000L
            while (System.currentTimeMillis() < loadEnd) {
                val caught = checkCaughtPortalUrl(ctx)
                if (caught.isNotEmpty()) {
                    SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                    Rejoiner.saveConfig(ctx, Rejoiner.loadConfig(ctx).copy(deltaPlatoUrl = caught))
                    return caught
                }
                if (clone.lastPingMs > launchTs && (System.currentTimeMillis() - launchTs) >= 5_000L) {
                    if (!sleepSafe(1_500L, gen)) return ""
                    break
                }
                if (!sleepSafe(500L, gen)) return ""
            }

            // Calibrated sweep across Delta's Receive Key button area (landscape modal)
            val relPoints = listOf(
                0.37f to 0.67f,
                0.35f to 0.72f,
                0.42f to 0.67f,
                0.42f to 0.72f,
                0.33f to 0.63f,
                0.48f to 0.67f,
                0.48f to 0.73f,
                0.38f to 0.77f,
                0.50f to 0.62f
            )

            var box = maximizeAndGetLiveBounds(clone.pkg, fullW, fullH, allowHeaderTap = true)
            val startTs = System.currentTimeMillis()
            var round = 0
            while ((System.currentTimeMillis() - startTs) < 30_000L) {
                if (cancelFlag.get() || runGeneration.get() != gen) return ""

                val preTapCaught = checkCaughtPortalUrl(ctx)
                if (preTapCaught.isNotEmpty()) {
                    SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                    Rejoiner.saveConfig(ctx, Rejoiner.loadConfig(ctx).copy(deltaPlatoUrl = preTapCaught))
                    return preTapCaught
                }

                // Only check XML periodically (Delta renders in SurfaceView, though some dialogs expose Android Views)
                if (round % 3 == 0) {
                    box = maximizeAndGetLiveBounds(clone.pkg, fullW, fullH, allowHeaderTap = false)
                    val xmlBtn = findReceiveKeyXmlButton(box)
                    if (xmlBtn != null) {
                        updateBanner("DELTA KEY: TAPPING RECEIVE KEY (${xmlBtn.first}, ${xmlBtn.second})")
                        SuShell.exec("input tap ${xmlBtn.first} ${xmlBtn.second}")
                        if (!sleepSafe(1_400L, gen)) return ""
                        val caught = checkCaughtPortalUrl(ctx)
                        if (caught.isNotEmpty()) {
                            SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                            Rejoiner.saveConfig(ctx, Rejoiner.loadConfig(ctx).copy(deltaPlatoUrl = caught))
                            PilotCore.log("[DELTA-KEY] Caught fresh key URL from $slotLabel (XML): $caught")
                            return caught
                        }
                    }
                }

                val isWindowed = box.width() < fullW - 40 || box.top > 10
                val contentTop = if (isWindowed) box.top + 38 else box.top
                val contentW = box.width().coerceAtLeast(280)
                val contentH = (box.bottom - contentTop).coerceAtLeast(240)

                val (rx, ry) = relPoints[round % relPoints.size]
                round += 1

                val tx = (box.left + (contentW * rx).toInt()).coerceIn(box.left + 12, box.right - 12)
                val ty = (contentTop + (contentH * ry).toInt()).coerceIn(contentTop + 12, box.bottom - 12)

                updateBanner("DELTA KEY: TAP RECEIVE KEY ($tx, $ty)")
                SuShell.exec("input tap $tx $ty")

                val waitEnd = System.currentTimeMillis() + 1_400L
                while (System.currentTimeMillis() < waitEnd) {
                    val caughtUrl = checkCaughtPortalUrl(ctx)
                    if (caughtUrl.isNotEmpty()) {
                        SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                        Rejoiner.saveConfig(ctx, Rejoiner.loadConfig(ctx).copy(deltaPlatoUrl = caughtUrl))
                        PilotCore.log("[DELTA-KEY] Caught fresh key URL from $slotLabel: $caughtUrl")
                        return caughtUrl
                    }
                    if (!sleepSafe(350L, gen)) return ""
                }
            }
        }
        return ""
    }

    fun startDeltaRenewal(ctx: Context, explicitUrl: String = "") {
        val appCtx = ctx.applicationContext
        cancelFlag.set(false)
        val gen = runGeneration.incrementAndGet()
        running.set(true)
        currentIsNousigiPool = false
        updateBanner("DELTA KEY: PREPARING CLONE")

        PilotCore.startRootGuardian(appCtx)

        Thread {
            try {
                PilotCore.enableSystemAdBlocker()
                Rejoiner.deployBridgeLua(appCtx, Rejoiner.loadConfig(appCtx))

                var nextExplicit = explicitUrl.trim()

                while (!cancelFlag.get() && runGeneration.get() == gen) {
                    PilotCore.touchHeartbeat()
                    val savedCheckpoint = loadCheckpoint(appCtx)?.takeIf { !it.isNousigiPool }
                    val liveClipUrl = readClipboard(appCtx).takeIf { isKeyPortalUrl(it) }.orEmpty()
                    var targetUrl = nextExplicit
                        .ifEmpty { savedCheckpoint?.url.orEmpty() }
                        .ifEmpty { liveClipUrl }
                        .ifEmpty { Rejoiner.loadConfig(appCtx).deltaPlatoUrl }
                    nextExplicit = ""

                    if (targetUrl.isEmpty()) {
                        targetUrl = fetchFreshDeltaUrlFromAvailableClone(appCtx, gen)
                        if (cancelFlag.get() || runGeneration.get() != gen) break
                    }

                    if (targetUrl.isEmpty()) {
                        updateBanner("RETRYING CLONE SEARCH IN 4S...")
                        if (!sleepSafe(4_000L, gen)) break
                        continue
                    }

                    saveCheckpoint(
                        appCtx,
                        url = targetUrl,
                        isNousigiPool = false,
                        completedTasks = savedCheckpoint?.completedTasks ?: emptyList(),
                        collectedKeys = savedCheckpoint?.collectedKeys ?: emptyList()
                    )

                    if (activeWebView == null || activeOverlayRoot == null) {
                        openInAppWebConsole(appCtx, targetUrl, interactiveLogin = false)
                    } else if (currentPortalUrl != targetUrl) {
                        mainHandler.post { activeWebView?.loadUrl(targetUrl) }
                    }

                    val outcome = solvePortalInsideWebView(
                        appCtx,
                        gen,
                        isNousigiPool = false,
                        initialCheckpoint = savedCheckpoint
                    )

                    when (outcome) {
                        PortalOutcome.SUCCESS, PortalOutcome.CANCELLED -> break
                        PortalOutcome.EXPIRED_LINK -> {
                            destroyWebViewConsole()
                            clearCheckpoint(appCtx)
                            PilotCore.log("[DELTA-KEY] Link expired — clearing & fetching fresh link...")
                            updateBanner("EXPIRED LINK -> FETCHING FRESH LINK")
                            val cfg = Rejoiner.loadConfig(appCtx)
                            Rejoiner.saveConfig(appCtx, cfg.copy(deltaPlatoUrl = ""))
                            if (!sleepSafe(1_000L, gen)) break
                        }
                        PortalOutcome.STALLED_OR_RELOAD -> {
                            PilotCore.log("[DELTA-KEY] Cycle stalled/reloading — keeping automation alive...")
                            updateBanner("♻️ RELOADING CHECKPOINT...")
                            rebuildWebViewInPlace(appCtx, interactiveLogin = false)
                            if (!sleepSafe(2_500L, gen)) break
                        }
                    }
                }
            } finally {
                destroyWebViewConsole()
                if (runGeneration.get() == gen) {
                    running.set(false)
                    liveStatus = "IDLE"
                    if (!PilotCore.isRunning) {
                        PilotCore.stopRootGuardian()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    fun startNousigiKeyGeneration(ctx: Context, portalUrl: String) {
        val appCtx = ctx.applicationContext
        cancelFlag.set(false)
        val gen = runGeneration.incrementAndGet()
        running.set(true)
        currentIsNousigiPool = true
        updateBanner("NOUSIGI 5-KEY: IN-APP CONSOLE")

        PilotCore.startRootGuardian(appCtx)

        Thread {
            try {
                PilotCore.enableSystemAdBlocker()
                var nextUrl = portalUrl.trim()

                while (!cancelFlag.get() && runGeneration.get() == gen) {
                    PilotCore.touchHeartbeat()
                    val savedCheckpoint = loadCheckpoint(appCtx)?.takeIf { it.isNousigiPool }
                    val effectiveUrl = nextUrl.ifEmpty { savedCheckpoint?.url.orEmpty() }
                    nextUrl = ""
                    if (effectiveUrl.isEmpty()) break

                    saveCheckpoint(
                        appCtx,
                        url = effectiveUrl,
                        isNousigiPool = true,
                        completedTasks = savedCheckpoint?.completedTasks ?: emptyList(),
                        collectedKeys = savedCheckpoint?.collectedKeys ?: emptyList()
                    )

                    if (activeWebView == null || activeOverlayRoot == null) {
                        openInAppWebConsole(appCtx, effectiveUrl, interactiveLogin = false)
                    } else {
                        mainHandler.post { activeWebView?.loadUrl(effectiveUrl) }
                    }

                    val outcome = solvePortalInsideWebView(
                        appCtx,
                        gen,
                        isNousigiPool = true,
                        initialCheckpoint = savedCheckpoint
                    )

                    when (outcome) {
                        PortalOutcome.SUCCESS, PortalOutcome.CANCELLED -> break
                        PortalOutcome.EXPIRED_LINK -> {
                            clearCheckpoint(appCtx)
                            updateBanner("⚠️ NOUSIGI PORTAL EXPIRED — RELOADING")
                            rebuildWebViewInPlace(appCtx, interactiveLogin = false)
                            if (!sleepSafe(2_000L, gen)) break
                        }
                        PortalOutcome.STALLED_OR_RELOAD -> {
                            updateBanner("♻️ RELOADING NOUSIGI POOL...")
                            rebuildWebViewInPlace(appCtx, interactiveLogin = false)
                            if (!sleepSafe(2_500L, gen)) break
                        }
                    }
                }
            } finally {
                destroyWebViewConsole()
                if (runGeneration.get() == gen) {
                    running.set(false)
                    liveStatus = "IDLE"
                    if (!PilotCore.isRunning) {
                        PilotCore.stopRootGuardian()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private enum class PortalOutcome {
        SUCCESS,
        EXPIRED_LINK,
        STALLED_OR_RELOAD,
        CANCELLED
    }

    private fun solvePortalInsideWebView(
        ctx: Context,
        gen: Long,
        isNousigiPool: Boolean,
        initialCheckpoint: KeyCheckpoint? = null
    ): PortalOutcome {
        val collectedKeys = LinkedHashSet<String>(initialCheckpoint?.collectedKeys ?: emptyList())
        val completedTasks = LinkedHashSet<String>(initialCheckpoint?.completedTasks ?: emptyList())
        val targetCount = if (isNousigiPool) 5 else 1
        val cycleDeadline = System.currentTimeMillis() + (if (isNousigiPool) 360_000L else 270_000L)
        var consecutiveEmptyEval = 0
        lastHumanNotifyTs = 0L

        val domAutomationJs = """
            (function() {
                window.__pilotActiveTask = window.__pilotActiveTask || null;
                window.__pilotLastTurnstileTap = window.__pilotLastTurnstileTap || 0;

                const hrefNow = (location.href || '').toLowerCase();
                if (hrefNow.startsWith('chrome-error:') || hrefNow === 'about:blank') {
                    return 'RELOAD_NEEDED';
                }

                const vw = window.innerWidth || document.documentElement.clientWidth || 1;
                const vh = window.innerHeight || document.documentElement.clientHeight || 1;

                const bodyText = (document.body ? document.body.innerText : '').toLowerCase();
                const expiredPhrases = [
                    'link expired', 'has expired', 'token expired', 'session expired',
                    'invalid link', 'invalid token', 'invalid session', 'session not found',
                    'no longer valid', 'request a new', 'generate a new', 'link is invalid'
                ];
                if (expiredPhrases.some(p => bodyText.includes(p))) {
                    return 'EXPIRED';
                }

                const keyCandidates = Array.from(document.querySelectorAll('input[readonly], input[type="text"], code, pre, span, div, p'))
                    .map(el => (el.value || el.innerText || '').trim())
                    .filter(t => /^[A-Za-z0-9_-]{16,64}$/.test(t) && !t.startsWith('http'));
                if (keyCandidates.length > 0) {
                    return 'KEY:' + keyCandidates[0];
                }

                function fireClick(el) {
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

                const subHeaders = Array.from(document.querySelectorAll('p, span, div, h2, h3'));
                for (const el of subHeaders) {
                    const txt = (el.innerText || '').trim().toLowerCase();
                    if (txt.includes('complete the quick check below') || txt.includes('verify you are human')) {
                        const subRect = el.getBoundingClientRect();
                        if (subRect.width > 80 && subRect.height > 8 && subRect.top >= 0) {
                            const btns = Array.from(document.querySelectorAll('button, a, [role="button"]'));
                            for (const b of btns) {
                                if (!isUsable(b)) continue;
                                const bt = (b.innerText || '').trim().toLowerCase();
                                if (bt === 'continue' || bt === 'done') {
                                    const lastB = parseInt(b.dataset.pilotBtnTs || '0', 10);
                                    if (now - lastB >= 3000) {
                                        b.dataset.pilotBtnTs = String(now);
                                        fireClick(b);
                                        return 'CLICKED:' + bt;
                                    }
                                }
                            }
                            el.scrollIntoView({ block: 'center' });
                            return 'HUMAN_VERIFY_NEEDED';
                        }
                    }
                }

                const turnstileIframes = Array.from(document.querySelectorAll(
                    'iframe[src*="challenges.cloudflare.com"], iframe[src*="turnstile"], iframe[src*="hcaptcha"]'
                ));
                for (const ifr of turnstileIframes) {
                    if (ifr.offsetParent === null) continue;
                    const r = ifr.getBoundingClientRect();
                    if (r.width >= 140 && r.height >= 45) {
                        ifr.scrollIntoView({ block: 'center' });
                        return 'HUMAN_VERIFY_NEEDED';
                    }
                }

                const unlockTargets = [
                    'copy key', 'copy', 'claim reward', 'unlock content', 'unlock', 'get key', 'receive key',
                    'create key', 'generate key', 'continue', 'go to destination',
                    'proceed to target', 'free access', 'authorize', 'allow', 'next', 'claim', 'done'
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

                const taskKeywords = [
                    'be up to date', 'subscribe', 'watch a video', 'watch', 'video',
                    'complete and get rewarded', 'confirm you are human',
                    'click & send', 'send sms', 'unlock your reward',
                    'explore content', 'quick survey', 'quick verification',
                    'read', 'article', 'discover', 'explore', 'visit', 'website',
                    'search results', 'offer', 'task', 'step', 'search', 'browse', 'rewarded'
                ];
                const rawCandidates = Array.from(document.querySelectorAll(
                    'a, button, [role="button"], [class*="task"], [class*="step"], [class*="item"], [class*="card"], [class*="offer"], div'
                ));
                const tasks = [];
                for (const el of rawCandidates) {
                    const rawTxt = (el.innerText || el.getAttribute('aria-label') || '').trim();
                    const low = rawTxt.toLowerCase();
                    if (!low || low.length < 6 || low.length > 140) continue;
                    if (low.includes('complete tasks to continue') || low.includes('claim reward') || low.includes('complete the quick check below')) continue;

                    const r = el.getBoundingClientRect();
                    if (r.width < 150 || r.height < 38 || r.height > 120) continue;

                    const hasSecTag = /\b\d+\s*sec\b/.test(low);
                    const matchesKw = taskKeywords.some(k => low.includes(k));
                    if (!hasSecTag && !matchesKw) continue;

                    const firstLine = low.split('\n')[0].trim().slice(0, 48);
                    if (!firstLine) continue;

                    if (tasks.some(t => t.key === firstLine || Math.abs(t.top - r.top) < 20)) continue;

                    const svgHtml = (el.innerHTML || '').toLowerCase();
                    const isChecked = low.includes('completed') || low.includes('verified') || low.includes('done') ||
                        low.includes('✓') || low.includes('✔') ||
                        svgHtml.includes('#22c55e') || svgHtml.includes('#10b981') ||
                        svgHtml.includes('#16a34a') || svgHtml.includes('#4ade80') ||
                        svgHtml.includes('#38bdf8') || svgHtml.includes('#06b6d4') ||
                        svgHtml.includes('34, 197, 94') || svgHtml.includes('16, 185, 129');

                    const noEstLow = low.replace(/~\s*\d+\s*sec/g, '');
                    const hasCountdown = /\b\d+\s*s\b/.test(noEstLow) || /\b0:\d{2}\b/.test(noEstLow) ||
                        noEstLow.includes('checking') || noEstLow.includes('in progress');
                    const hasActiveSpinner = el.querySelector('[class*="animate-spin"], [class*="spinner"], [class*="loader"], [aria-busy="true"]') !== null;

                    tasks.push({
                        el,
                        key: firstLine,
                        shortTitle: firstLine.toUpperCase().slice(0, 24),
                        top: r.top,
                        rect: r,
                        isChecked,
                        isActivelySpinning: !isChecked && (hasCountdown || hasActiveSpinner)
                    });
                }

                tasks.sort((a, b) => a.top - b.top);

                for (let i = 0; i < tasks.length; i++) {
                    const t = tasks[i];
                    if (t.isChecked) {
                        if (window.__pilotActiveTask && window.__pilotActiveTask.key === t.key) {
                            window.__pilotActiveTask = null;
                            return 'TASK_DONE:' + t.shortTitle;
                        }
                        continue;
                    }

                    const active = window.__pilotActiveTask;
                    const isSameActive = active && active.key === t.key;
                    const elapsedMs = isSameActive ? (now - active.ts) : 999999;

                    if (t.isActivelySpinning || (isSameActive && elapsedMs < 12000)) {
                        if (!isSameActive) {
                            window.__pilotActiveTask = { key: t.key, ts: now, retries: 0 };
                        }
                        return 'WAIT_TASK:' + (i + 1) + '/' + tasks.length + ':' + t.shortTitle;
                    }

                    if (isSameActive && elapsedMs < 210000 && (active.retries || 0) >= 1) {
                        return 'WAIT_TASK:' + (i + 1) + '/' + tasks.length + ':' + t.shortTitle;
                    }

                    if (!isUsable(t.el)) continue;

                    const nextRetries = isSameActive ? ((active.retries || 0) + 1) : 0;
                    window.__pilotActiveTask = { key: t.key, ts: now, retries: nextRetries };

                    t.el.scrollIntoView({ block: 'center' });
                    const freshRect = t.el.getBoundingClientRect();
                    const cx = freshRect.left + (freshRect.width * 0.50);
                    const cy = freshRect.top + (freshRect.height * 0.50);

                    fireClick(t.el);

                    return 'TASK_NORM:' + (cx / vw).toFixed(4) + ',' + (cy / vh).toFixed(4) + ',' +
                        '[' + (i + 1) + '/' + tasks.length + '] ' + t.shortTitle;
                }

                return 'WAIT:' + (document.title || location.hostname);
            })()
        """.trimIndent()

        while (System.currentTimeMillis() < cycleDeadline) {
            if (!sleepSafe(3500L, gen)) return PortalOutcome.CANCELLED

            val clip = readClipboard(ctx)
            if (looksLikeValidKey(clip) && clip !in collectedKeys) {
                if (onCapturedKey(ctx, clip, collectedKeys, completedTasks, targetCount, isNousigiPool)) {
                    return PortalOutcome.SUCCESS
                }
            }

            if (activeWebView == null && !rendererRecovering.get()) {
                return PortalOutcome.STALLED_OR_RELOAD
            }

            val domRes = evalJsInWebView(domAutomationJs)
            if (domRes.isEmpty()) {
                consecutiveEmptyEval++
                if (consecutiveEmptyEval >= 5) {
                    PilotCore.log("[WEBVIEW-WATCHDOG] Renderer unresponsive — recovering WebView...")
                    return PortalOutcome.STALLED_OR_RELOAD
                }
                continue
            }
            consecutiveEmptyEval = 0

            when {
                domRes == "RELOAD_NEEDED" -> {
                    return PortalOutcome.STALLED_OR_RELOAD
                }
                domRes == "EXPIRED" -> {
                    updateBanner("EXPIRED LINK DETECTED")
                    clearCheckpoint(ctx)
                    return PortalOutcome.EXPIRED_LINK
                }
                domRes.startsWith("KEY:") -> {
                    val extractedKey = domRes.removePrefix("KEY:").trim()
                    if (looksLikeValidKey(extractedKey) && extractedKey !in collectedKeys) {
                        setClipboard(ctx, extractedKey)
                        if (onCapturedKey(ctx, extractedKey, collectedKeys, completedTasks, targetCount, isNousigiPool)) {
                            return PortalOutcome.SUCCESS
                        }
                    }
                }
                domRes.startsWith("TASK_DONE:") -> {
                    val doneLabel = domRes.removePrefix("TASK_DONE:").trim()
                    if (doneLabel.isNotEmpty()) {
                        completedTasks.add(doneLabel)
                        saveCheckpoint(
                            ctx,
                            url = currentPortalUrl,
                            isNousigiPool = isNousigiPool,
                            completedTasks = completedTasks.toList(),
                            collectedKeys = collectedKeys.toList()
                        )
                        updateBanner("✅ TASK DONE: $doneLabel")
                        PilotCore.log("[CHECKPOINT] Saved completed task '$doneLabel' (${completedTasks.size} done)")
                    }
                }
                domRes == "HUMAN_VERIFY_NEEDED" -> {
                    notifyHumanVerificationNeeded(ctx, isNousigiPool)
                }
                domRes.startsWith("TASK_NORM:") -> {
                    val parts = domRes.removePrefix("TASK_NORM:").split(",", limit = 3)
                    if (parts.size >= 3) {
                        val nx = parts[0].toFloatOrNull() ?: 0.5f
                        val ny = parts[1].toFloatOrNull() ?: 0.5f
                        val taskLabel = parts[2].trim()
                        if (taskLabel.contains("HUMAN")) {
                            notifyHumanVerificationNeeded(ctx, isNousigiPool)
                        } else {
                            saveCheckpoint(
                                ctx,
                                url = currentPortalUrl,
                                isNousigiPool = isNousigiPool,
                                completedTasks = completedTasks.toList(),
                                collectedKeys = collectedKeys.toList()
                            )
                            updateBanner("🎯 STARTED TASK $taskLabel")
                            PilotCore.log("[TASK] Tapped $taskLabel at norm ($nx, $ny) — waiting for checkmark")
                            tapWebViewNormalizedPoint(nx, ny)
                        }
                    }
                }
                domRes.startsWith("WAIT_TASK:") -> {
                    val parts = domRes.removePrefix("WAIT_TASK:").split(":", limit = 2)
                    val progress = parts.getOrNull(0).orEmpty()
                    val title = parts.getOrNull(1).orEmpty()
                    if (title.contains("HUMAN")) {
                        notifyHumanVerificationNeeded(ctx, isNousigiPool)
                    } else {
                        updateBanner("⏳ WAITING TASK $progress: $title")
                    }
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
        return if (cancelFlag.get() || runGeneration.get() != gen) {
            PortalOutcome.CANCELLED
        } else {
            PortalOutcome.STALLED_OR_RELOAD
        }
    }

    private fun onCapturedKey(
        ctx: Context,
        key: String,
        collectedKeys: LinkedHashSet<String>,
        completedTasks: LinkedHashSet<String>,
        targetCount: Int,
        isNousigiPool: Boolean
    ): Boolean {
        collectedKeys.add(key)
        PilotCore.log("[KEY] Captured key (${collectedKeys.size}/$targetCount)")
        if (!isNousigiPool) {
            clearCheckpoint(ctx)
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
                clearCheckpoint(ctx)
                updateBanner("👑 NOUSIGI 5/5 KEYS READY")
                PilotCore.onAlert?.invoke("👑 5-Key Pool Complete", "Collected all 5 Nousigi keys on **$hostCloud**. Run `!distributekeys`.")
                return true
            } else {
                saveCheckpoint(
                    ctx,
                    url = currentPortalUrl,
                    isNousigiPool = true,
                    completedTasks = completedTasks.toList(),
                    collectedKeys = collectedKeys.toList()
                )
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