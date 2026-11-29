package com.pilot.bot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class KeyInspectReport(
    val title: String,
    val summary: String,
    val details: String,
    val keyFound: String,
    val isHealthy: Boolean
)

/**
 * In-Browser DOM Key Automator:
 * - Targets Classic Baseplate (Place ID 1818) on the 2nd Roblox clone (Rejoiner.pickBestTestClone)
 *   to tap Delta's 'Receive Key' button.
 * - Detects expired/invalid auth.platorelay.com links automatically, clears the stale URL,
 *   and re-fetches a fresh link from the 2nd Roblox clone.
 * - Operates INSIDE Chrome's page DOM via CDP Runtime.evaluate (127.0.0.1:9222) with zero ad-baiting.
 */
object KeyAutomator {
    const val BASEPLATE_PLACE_ID = "1818" // Official Roblox Classic Baseplate
    private const val CDP_BASE = "http://127.0.0.1:9222"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private val runGeneration = AtomicLong(0L)

    private val cdpHttp = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    @Volatile private var liveStatus = "IDLE"
    @Volatile private var appInForeground = false

    private val AD_REDIRECT_KEYWORDS = listOf(
        "doubleclick", "googlesyndication", "popads", "popcash", "propellerads",
        "adsterra", "exoclick", "clickadu", "hilltopads", "monetag", "trafficjunky",
        "admaven", "juicyads", "richpush", "onclickalgo", "acscdn", "bet365", "1xbet"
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

    private fun ensureChromeWithCdp(url: String) {
        PilotCore.enableSystemAdBlocker()
        val clean = url.trim()
        val cdpAlive = runCatching {
            cdpHttp.newCall(Request.Builder().url("$CDP_BASE/json/version").build()).execute().use { it.isSuccessful }
        }.getOrDefault(false)

        if (!cdpAlive) {
            SuShell.exec(
                "am force-stop com.android.chrome; " +
                "echo 'chrome --remote-debugging-port=9222 --disable-popup-blocking' > /data/local/tmp/chrome-command-line; " +
                "chmod 644 /data/local/tmp/chrome-command-line"
            )
            runCatching { Thread.sleep(350L) }
        }

        if (clean.isNotEmpty()) {
            SuShell.exec("am start -p com.android.chrome -a android.intent.action.VIEW -d '$clean' >/dev/null 2>&1")
        } else {
            SuShell.exec("monkey -p com.android.chrome -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
        }
    }

    fun openChromeUrl(url: String) {
        ensureChromeWithCdp(url)
    }

    private fun evalJsInTab(wsUrl: String, jsCode: String): String {
        if (wsUrl.isBlank()) return ""
        var resultStr = ""
        val latch = CountDownLatch(1)
        val req = Request.Builder().url(wsUrl).build()
        val socket = cdpHttp.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val cmd = JSONObject()
                    .put("id", 1)
                    .put("method", "Runtime.evaluate")
                    .put(
                        "params",
                        JSONObject()
                            .put("expression", jsCode)
                            .put("returnByValue", true)
                            .put("awaitPromise", true)
                    )
                webSocket.send(cmd.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val root = JSONObject(text)
                    if (root.optInt("id") == 1) {
                        val resObj = root.optJSONObject("result")?.optJSONObject("result")
                        resultStr = resObj?.optString("value").orEmpty()
                        webSocket.close(1000, "done")
                        latch.countDown()
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                latch.countDown()
            }
        })
        latch.await(3, TimeUnit.SECONDS)
        runCatching { socket.cancel() }
        return resultStr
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
                details = "Use **⏳ DELTA KEY** in the app (targets **2nd Roblox instance** on Classic Baseplate `1818`) to renew automatically.",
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

    // --- Delta Key Renewal (2nd Roblox Instance -> Classic Baseplate 1818 -> Receive Key -> In-Browser DOM Solver) ---

    /**
     * Launches the 2nd Roblox clone directly into Classic Baseplate (Place ID 1818)
     * and taps Delta's 'Receive Key' button to copy a fresh PlatoRelay URL.
     */
    private fun fetchFreshDeltaUrlFromSecondClone(ctx: Context, gen: Long): String {
        val clone = Rejoiner.pickBestTestClone(ctx)
        if (clone == null) {
            liveStatus = "IDLE (NO LOGGED-IN CLONE)"
            PilotCore.log("[DELTA-KEY] No logged-in Roblox clone available")
            return ""
        }

        val slotLabel = clone.pkg.removePrefix("com.roblox.")
        liveStatus = "DELTA KEY: JOINING BASEPLATE ($slotLabel)"
        PilotCore.log("[DELTA-KEY] Launching 2nd instance ($slotLabel / ${clone.username}) into Classic Baseplate ($BASEPLATE_PLACE_ID)...")

        Rejoiner.deployBridgeLua(ctx, Rejoiner.loadConfig(ctx))
        SuShell.exec("am force-stop ${clone.pkg}")
        if (!sleepSafe(400L, gen)) return ""

        // Use direct roblox://placeId=1818 URI so cloned APKs join Classic Baseplate (1818) directly
        SuShell.exec("am start -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1")
        clone.lastLaunchMs = System.currentTimeMillis()
        clone.lastPingMs = 0L
        clone.launchPending = false
        clone.reportedOnline = false

        val searchDeadline = System.currentTimeMillis() + 40_000L
        while (System.currentTimeMillis() < searchDeadline) {
            if (!sleepSafe(2500L, gen)) return ""
            SuShell.exec("monkey -p ${clone.pkg} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
            val nodes = dumpAndParseUi()
            val receiveBtn = nodes.firstOrNull { n ->
                val l = n.label.lowercase()
                n.enabled && (l.contains("receive key") || l.contains("get key") || l.contains("copy key link"))
            }
            if (receiveBtn != null) {
                liveStatus = "DELTA KEY: TAPPING RECEIVE KEY"
                PilotCore.log("[DELTA-KEY] Tapping '${receiveBtn.label}' on $slotLabel...")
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
        }
        return ""
    }

    fun startDeltaRenewal(ctx: Context, explicitUrl: String = "") {
        PilotCore.enableSystemAdBlocker()
        cancelFlag.set(false)
        val gen = runGeneration.incrementAndGet()
        running.set(true)
        liveStatus = "DELTA KEY: PREPARING 2ND CLONE"

        Thread {
            try {
                var targetUrl = explicitUrl.trim().ifEmpty { Rejoiner.loadConfig(ctx).deltaPlatoUrl }

                if (targetUrl.isEmpty()) {
                    targetUrl = fetchFreshDeltaUrlFromSecondClone(ctx, gen)
                    if (cancelFlag.get() || runGeneration.get() != gen) return@Thread
                }

                ensureChromeWithCdp(targetUrl)
                val outcome = solvePortalInsideBrowser(ctx, gen, isNousigiPool = false)

                // If the PlatoRelay link was expired/invalid, clear it and automatically get a fresh link from the 2nd Roblox clone
                if (outcome == PortalOutcome.EXPIRED_LINK && !cancelFlag.get() && runGeneration.get() == gen) {
                    PilotCore.log("[DELTA-KEY] PlatoRelay link is EXPIRED/INVALID — clearing saved URL & fetching fresh link from 2nd clone...")
                    liveStatus = "EXPIRED LINK -> RE-FETCHING FROM 2ND CLONE"
                    val cfg = Rejoiner.loadConfig(ctx)
                    Rejoiner.saveConfig(ctx, cfg.copy(deltaPlatoUrl = ""))

                    val freshUrl = fetchFreshDeltaUrlFromSecondClone(ctx, gen)
                    if (freshUrl.isNotEmpty() && !cancelFlag.get() && runGeneration.get() == gen) {
                        ensureChromeWithCdp(freshUrl)
                        solvePortalInsideBrowser(ctx, gen, isNousigiPool = false)
                    } else if (!cancelFlag.get()) {
                        PilotCore.onAlert?.invoke("⚠️ Delta Link Expired", "Your PlatoRelay link expired. Open the 2nd Roblox clone on Baseplate (`1818`) and tap **Receive Key**.")
                    }
                }
            } finally {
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
        liveStatus = "NOUSIGI 5-KEY: OPENING PORTAL"

        Thread {
            try {
                ensureChromeWithCdp(portalUrl)
                solvePortalInsideBrowser(ctx, gen, isNousigiPool = true)
            } finally {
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

    private fun solvePortalInsideBrowser(ctx: Context, gen: Long, isNousigiPool: Boolean): PortalOutcome {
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

                // Remove overlay ad iframes/modals inside the page DOM
                document.querySelectorAll('iframe[src*="ads"], iframe[src*="doubleclick"], div[id*="ad-overlay"], div[class*="popup-ad"]').forEach(el => el.remove());

                // Check if the generated key is already rendered on the page
                const keyCandidates = Array.from(document.querySelectorAll('input[readonly], code, pre, span, div, p'))
                    .map(el => (el.value || el.innerText || '').trim())
                    .filter(t => /^[A-Za-z0-9_-]{16,64}$/.test(t) && !t.startsWith('http'));
                if (keyCandidates.length > 0) {
                    return 'KEY:' + keyCandidates[0];
                }

                // Click real DOM progression buttons inside the page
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
                        el.click();
                        return 'CLICKED:' + txt;
                    }
                }
                return 'WAIT:' + document.title;
            })()
        """.trimIndent()

        while (System.currentTimeMillis() < deadline) {
            if (!sleepSafe(2200L, gen)) return PortalOutcome.CANCELLED_OR_TIMEOUT
            PilotCore.enableSystemAdBlocker()

            val clip = readClipboard(ctx)
            if (looksLikeValidKey(clip) && clip !in collectedKeys) {
                if (onCapturedKey(ctx, clip, collectedKeys, targetCount, isNousigiPool)) {
                    return PortalOutcome.SUCCESS
                }
            }

            // Try in-browser CDP DOM execution first
            val tabsRaw = runCatching {
                cdpHttp.newCall(Request.Builder().url("$CDP_BASE/json").build()).execute().use {
                    if (it.isSuccessful) it.body?.string().orEmpty() else ""
                }
            }.getOrDefault("")

            if (tabsRaw.startsWith("[")) {
                val tabs = runCatching { JSONArray(tabsRaw) }.getOrNull()
                if (tabs != null && tabs.length() > 0) {
                    var activeWs = ""
                    for (i in 0 until tabs.length()) {
                        val tab = tabs.getJSONObject(i)
                        if (tab.optString("type") != "page") continue
                        val tabId = tab.optString("id")
                        val tabUrl = tab.optString("url").lowercase()

                        if (AD_REDIRECT_KEYWORDS.any { tabUrl.contains(it) }) {
                            PilotCore.log("[ADBLOCK] Closed ad tab via CDP ($tabUrl)")
                            runCatching {
                                cdpHttp.newCall(Request.Builder().url("$CDP_BASE/json/close/$tabId").build()).execute().close()
                            }
                            continue
                        }
                        if (activeWs.isEmpty() && tab.has("webSocketDebuggerUrl")) {
                            activeWs = tab.getString("webSocketDebuggerUrl")
                        }
                    }

                    if (activeWs.isNotEmpty()) {
                        val domRes = evalJsInTab(activeWs, domAutomationJs)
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
                                liveStatus = "DOM CLICK: $btnLabel"
                                PilotCore.log("[DOM] Clicked '$btnLabel' inside page")
                            }
                            domRes.startsWith("WAIT:") -> {
                                liveStatus = if (isNousigiPool) "NOUSIGI POOL: ${collectedKeys.size}/5 KEYS" else "IN-PAGE: SOLVING..."
                            }
                        }
                        continue
                    }
                }
            }

            // Fallback UI XML check if CDP socket isn't exposed on this ROM
            val nodes = dumpAndParseUi()
            if (nodes.isEmpty()) continue

            val combinedPageText = nodes.joinToString(" ") { it.label.lowercase() }
            if (EXPIRED_LINK_KEYWORDS.any { combinedPageText.contains(it) }) {
                liveStatus = "EXPIRED LINK DETECTED"
                return PortalOutcome.EXPIRED_LINK
            }

            val urlNode = nodes.firstOrNull { it.resId.contains("url_bar", ignoreCase = true) }
            val currentUrl = urlNode?.label?.lowercase().orEmpty()
            if (currentUrl.isNotEmpty() && AD_REDIRECT_KEYWORDS.any { currentUrl.contains(it) }) {
                liveStatus = "AD BLOCKED: CLOSING REDIRECT"
                SuShell.exec("input keyevent --ctrl 51")
                continue
            }

            val actionBtn = nodes.firstOrNull { n ->
                val l = n.label.lowercase().trim()
                n.enabled && n.cy > 140 && !isAdNode(n) && (
                    l == "continue" || l == "next" || l == "get key" || l == "receive key" ||
                    l == "copy" || l == "copy key" || l == "authorize" || l == "allow" ||
                    l.startsWith("free access") || l.contains("go to destination") ||
                    l.contains("proceed to target") || l.contains("create key") || l.contains("generate key")
                )
            }
            if (actionBtn != null) {
                liveStatus = "PORTAL: ${actionBtn.label.uppercase().take(22)}"
                PilotCore.log("[KEY-AUTO] Tapping '${actionBtn.label}'")
                SuShell.exec("input tap ${actionBtn.cx} ${actionBtn.cy}")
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
            PilotCore.onAlert?.invoke("🔑 Delta Key Ready", "Captured & copied Delta key to clipboard.")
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

    private fun isAdNode(n: UiNode): Boolean {
        val combined = "${n.label} ${n.resId}".lowercase()
        return AD_REDIRECT_KEYWORDS.any { combined.contains(it) } ||
            combined.contains("advertisement") ||
            combined.contains("sponsored") ||
            combined.contains("install app") ||
            combined.contains("download now")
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