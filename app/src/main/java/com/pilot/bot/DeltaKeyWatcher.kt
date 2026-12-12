package com.pilot.bot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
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

/**
 * Lightweight Delta Key Link detector & webhook notifier (no WebView / key automator).
 * When Delta needs a key, captures the portal link and sends it to the configured
 * Discord !setup webhook / channel with the Device Name.
 */
object DeltaKeyWatcher {
    const val BASEPLATE_PLACE_ID = "1818"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val fetching = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)
    private val fetchGen = AtomicLong(0L)
    private val clipAttached = AtomicBoolean(false)

    @Volatile private var lastSentUrl: String = ""
    @Volatile private var lastSentTs: Long = 0L
    @Volatile private var detectedPortalUrl: String = ""
    @Volatile private var peekLatch: CountDownLatch? = null
    @Volatile private var peekResult: String = ""

    @Volatile private var redoBaseplateActive: Boolean = false
    @Volatile private var fetchStartedMs: Long = 0L

    fun isFetchingStuck(): Boolean =
        fetching.get() && fetchStartedMs > 0L && (System.currentTimeMillis() - fetchStartedMs) > 180_000L

    fun onPeekClipboardResult(text: String) {
        peekResult = text.trim()
        peekLatch?.countDown()
    }

    private val DELTA_PORTAL_HOSTS = listOf(
        "platorelay.com", "platorelay.net", "platorelay.app",
        "platoboost.com", "platoboost.app", "platoboost.net",
        "deltaexploits.gg", "deltaexploits.net", "delta-executor.com",
        "lootlabs.gg", "loot-link.com", "loot-links.com",
        "lootdest.org", "lootdest.com", "linkvertise.com", "link-target.net",
        "link-to.net", "direct-link.net", "work.ink", "bstlar.com",
        "keyrblx.com", "pandadevelopment.net"
    )

    fun isFetching(): Boolean = fetching.get()

    fun cancel() {
        cancelFlag.set(true)
        fetchGen.incrementAndGet()
        fetching.set(false)
        fetchStartedMs = 0L
    }

    fun isDeltaPortalUrl(raw: String): Boolean {
        val clean = raw.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return false
        // Reject Android 10 ActivityTaskManager redacted URIs (Uri.toSafeString() -> "https://domain/...")
        if (clean.contains("...") || clean.endsWith("..") || clean.contains("…")) return false
        val uri = runCatching { Uri.parse(clean) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        val pathAndQuery = (uri.encodedPath.orEmpty() + uri.encodedQuery.orEmpty()).trim('/')
        // Real Delta key links always include a path/token/id (e.g. /a/8?id=...)
        if (pathAndQuery.length < 4) return false
        return DELTA_PORTAL_HOSTS.any { host == it || host.endsWith(".$it") } ||
            host.contains("platoboost") || host.contains("platorelay") || host.contains("deltaexploit")
    }

    /** After explicitly clearing clipboard and tapping Receive Key, accept any non-Roblox full http(s) URL. */
    private fun isLikelyCapturedDeltaLink(raw: String): Boolean {
        val clean = raw.trim()
        if (clean.contains("...") || clean.endsWith("..") || clean.contains("…")) return false
        if (isDeltaPortalUrl(clean)) return true
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return false
        val uri = runCatching { Uri.parse(clean) }.getOrNull() ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        if (host.contains("roblox.com") || host.contains("rbxcdn.com") || host.contains("discord.gg") || host.contains("discord.com")) {
            return false
        }
        val pathAndQuery = (uri.encodedPath.orEmpty() + uri.encodedQuery.orEmpty()).trim('/')
        return clean.length >= 22 && pathAndQuery.length >= 4
    }

    private fun ensureClipboardAccess(ctx: Context) {
        SuShell.exec("cmd appops set ${ctx.packageName} READ_CLIPBOARD allow >/dev/null 2>&1")
    }

    fun attach(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (!clipAttached.compareAndSet(false, true)) return

        Thread {
            runCatching { ensureClipboardAccess(appCtx) }
        }.apply { isDaemon = true; start() }

        mainHandler.post {
            runCatching {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.addPrimaryClipChangedListener {
                    val clip = runCatching {
                        cm.primaryClip?.takeIf { it.itemCount > 0 }
                            ?.getItemAt(0)?.coerceToText(appCtx)?.toString()?.trim().orEmpty()
                    }.getOrDefault("")
                    if (isDeltaPortalUrl(clip)) {
                        detectedPortalUrl = clip
                        // Passive clipboard listener: NEVER auto-pause or spam if clones are already actively pinging!
                        val hasLiveBridge = Rejoiner.lastAnyBridgePingMs > 0L &&
                            (System.currentTimeMillis() - Rejoiner.lastAnyBridgePingMs) < 90_000L
                        if (!hasLiveBridge) {
                            notifyDeltaLinkOnce(appCtx, clip, "Clipboard")
                        }
                    }
                }
            }.onFailure {
                clipAttached.set(false)
            }
        }
    }

    private const val PENDING_LINK_TTL_MS = 30L * 60_000L

    fun hasPendingSentLink(ctx: Context): Boolean {
        val p = PilotCore.prefs(ctx)
        if (!p.getBoolean("delta_link_pending", false)) return false
        val ts = p.getLong("delta_link_sent_ts", 0L)
        if (ts <= 0L) return false
        val age = System.currentTimeMillis() - ts
        if (age < 0L || age > PENDING_LINK_TTL_MS) {
            clearPendingSentLink(ctx)
            return false
        }
        return true
    }

    fun getPendingSentAgeMinutes(ctx: Context): Long {
        val ts = PilotCore.prefs(ctx).getLong("delta_link_sent_ts", 0L)
        if (ts <= 0L) return 0L
        return ((System.currentTimeMillis() - ts).coerceAtLeast(0L)) / 60_000L
    }

    fun clearPendingSentLink(ctx: Context) {
        lastSentUrl = ""
        lastSentTs = 0L
        PilotCore.prefs(ctx).edit()
            .putBoolean("delta_link_pending", false)
            .putLong("delta_link_sent_ts", 0L)
            .putString("delta_link_sent_url", "")
            .apply()
    }

    private fun markLinkSentPending(ctx: Context, url: String, now: Long) {
        lastSentUrl = url
        lastSentTs = now
        PilotCore.prefs(ctx).edit()
            .putBoolean("delta_link_pending", true)
            .putLong("delta_link_sent_ts", now)
            .putString("delta_link_sent_url", url)
            .apply()
    }

    private fun notifyDeltaLinkOnce(ctx: Context, url: String, source: String, forceSend: Boolean = false) {
        val clean = url.trim()
        if (!isLikelyCapturedDeltaLink(clean)) return
        val now = System.currentTimeMillis()
        if (!forceSend && hasPendingSentLink(ctx)) {
            val mins = getPendingSentAgeMinutes(ctx)
            PilotCore.log("[DELTA-KEY] Delta key link already sent (${mins}m ago) & awaiting Put Delta Key — skipping duplicate alert")
            return
        }
        if (!forceSend && clean == lastSentUrl && (now - lastSentTs) < 60_000L) return
        markLinkSentPending(ctx, clean, now)

        val cfg = Rejoiner.loadConfig(ctx)
        if (cfg.deltaPlatoUrl != clean) {
            Rejoiner.saveConfig(ctx, cfg.copy(deltaPlatoUrl = clean))
        }
        // Keep Auto-Rejoiner RUNNING (do NOT pause!) — kill Chrome & un-minimize all Roblox clones
        // so they stay open on screen waiting calmly for staff to click Put Delta Key.
        PilotCore.log("[DELTA-KEY] Caught FULL link ($source, len=${clean.length}) -> closing Chrome, restoring clones & keeping Rejoiner active!")
        Thread {
            runCatching {
                PilotCore.killBrowsers()
                Thread.sleep(350L)
                val restored = PilotCore.restoreAllMinimizedClones()
                if (restored > 0) {
                    PilotCore.log("[DELTA-KEY] Restored $restored minimized Roblox clone(s) back onto screen")
                }
            }
            PilotCore.sendDeltaKeyWebhook(ctx, clean, source)
        }.apply { isDaemon = true; start() }
    }

    private fun parseParcelHexStrings(raw: String): List<String> {
        if (raw.isBlank() || raw.contains("SecurityException", true) || raw.contains("Permission Denial", true)) {
            return emptyList()
        }
        val bytes = mutableListOf<Byte>()
        for (line in raw.lines()) {
            val trimmed = line.trimStart()
            val colon = trimmed.indexOf(':')
            if (colon < 0) continue
            val hexPart = trimmed.substring(colon + 1).substringBefore('\'')
            for (word in Regex("""\b([0-9a-fA-F]{8})\b""").findAll(hexPart)) {
                val v = word.groupValues[1].toLongOrNull(16) ?: continue
                bytes.add((v and 0xFF).toByte())
                bytes.add(((v shr 8) and 0xFF).toByte())
                bytes.add(((v shr 16) and 0xFF).toByte())
                bytes.add(((v shr 24) and 0xFF).toByte())
            }
        }
        val hits = mutableListOf<String>()
        val urlRx = Regex("""https?://[^\s\x00-\x1f\x7f"'<>\\{}\[\]|^`]+""")
        if (bytes.size >= 16) {
            val rawArr = bytes.toByteArray()
            for (charset in listOf(Charsets.UTF_16LE, Charsets.UTF_8)) {
                val decoded = runCatching { String(rawArr, charset) }.getOrDefault("")
                for (m in urlRx.findAll(decoded)) {
                    val u = m.value.trimEnd('.', ',', ';', ')', ']')
                    if (u.length >= 16 && !u.contains("...")) hits.add(u)
                }
            }
        }
        return hits.distinct().sortedByDescending { it.length }
    }

    private fun readClipboardViaRoot(): String {
        val sdk = android.os.Build.VERSION.SDK_INT
        val candidates = when {
            sdk >= 34 -> listOf(
                "su 2000 -c \"service call clipboard 3 s16 com.android.shell s16 '' i32 0 i32 0\" 2>/dev/null",
                "su shell -c \"service call clipboard 3 s16 com.android.shell s16 '' i32 0 i32 0\" 2>/dev/null",
                "cmd clipboard get-primary-clip 2>/dev/null",
                "service call clipboard 3 s16 com.android.shell s16 '' i32 0 i32 0 2>/dev/null"
            )
            sdk >= 31 -> listOf(
                "su 2000 -c \"service call clipboard 3 s16 com.android.shell s16 '' i32 0\" 2>/dev/null",
                "su shell -c \"service call clipboard 3 s16 com.android.shell s16 '' i32 0\" 2>/dev/null",
                "service call clipboard 3 s16 com.android.shell s16 '' i32 0 2>/dev/null",
                "service call clipboard 3 s16 com.android.shell i32 0 2>/dev/null"
            )
            sdk >= 29 -> listOf(
                "su 2000 -c \"service call clipboard 3 s16 com.android.shell i32 0\" 2>/dev/null",
                "su shell -c \"service call clipboard 3 s16 com.android.shell i32 0\" 2>/dev/null",
                "su 1000 -c \"service call clipboard 3 s16 android i32 0\" 2>/dev/null",
                "service call clipboard 3 s16 com.android.shell i32 0 2>/dev/null",
                "service call clipboard 3 s16 android i32 0 2>/dev/null"
            )
            else -> listOf(
                "su 2000 -c \"service call clipboard 2 s16 com.android.shell\" 2>/dev/null",
                "service call clipboard 2 s16 com.android.shell 2>/dev/null"
            )
        }
        for (cmd in candidates) {
            val raw = SuShell.exec(cmd)
            val urls = parseParcelHexStrings(raw)
            val best = urls.firstOrNull { isDeltaPortalUrl(it) } ?: urls.firstOrNull { isLikelyCapturedDeltaLink(it) }
            if (!best.isNullOrBlank()) return best
        }
        return ""
    }

    /**
     * Launches our invisible 1x1 ClipboardPeekActivity via root so Android 10+ grants temporary
     * window focus (~60ms) and ClipboardManager.primaryClip returns the EXACT untruncated String.
     */
    private fun readClipboardViaPeekActivity(ctx: Context): String {
        val latch = CountDownLatch(1)
        peekResult = ""
        peekLatch = latch
        SuShell.exec("am start -n ${ctx.packageName}/.ClipboardPeekActivity --activity-no-animation >/dev/null 2>&1")
        runCatching { latch.await(1_100L, TimeUnit.MILLISECONDS) }
        peekLatch = null
        return peekResult
    }

    private fun clearClipboardEverywhere(ctx: Context) {
        setClipboard(ctx, "")
        val sdk = android.os.Build.VERSION.SDK_INT
        val clearCmd = when {
            sdk >= 34 -> "su 2000 -c \"service call clipboard 2 s16 com.android.shell s16 '' i32 0 i32 0\" >/dev/null 2>&1"
            sdk >= 31 -> "su 2000 -c \"service call clipboard 2 s16 com.android.shell s16 '' i32 0\" >/dev/null 2>&1"
            sdk >= 29 -> "su 2000 -c \"service call clipboard 2 s16 com.android.shell i32 0\" >/dev/null 2>&1"
            else -> ""
        }
        if (clearCmd.isNotEmpty()) SuShell.exec(clearCmd)
    }

    /**
     * Stationary press-and-release (`input swipe X Y X Y 150`).
     * Roblox / Delta ImGui at 15-30 FPS frequently drops 0ms `input tap`; a 150ms press
     * spans 3-5 frames so Receive Key / Enter key / Continue register reliably.
     */
    private fun pressScreen(x: Int, y: Int, holdMs: Int = 150) {
        SuShell.exec("input swipe $x $y $x $y $holdMs")
    }

    private fun resolveBestCloneContentBox(appCtx: Context, pkg: String, slotBounds: Rect?): Rect {
        val info = Rejoiner.getLiveDisplayInfo(appCtx)
        val saved = PilotCore.readAppClonerSavedBounds(pkg)
        val live = PilotCore.findOuterWindowBounds(pkg)
        val liveLooksFull = live != null && live.width() >= info.landW - 32 && live.height() >= info.landH - 64
        val savedIsTiled = saved != null && saved.width() < info.landW - 80
        return when {
            live != null && !(liveLooksFull && savedIsTiled) -> live
            saved != null -> saved
            slotBounds != null -> slotBounds
            else -> Rect(8, info.statusBarH + info.headerH + 4, info.landW - 12, info.landH - 8)
        }
    }

    fun readClipboard(ctx: Context, allowForegroundPeek: Boolean = false): String {
        ensureClipboardAccess(ctx)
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
        // Prefer official Android ClipboardManager via 1x1 ClipboardPeekActivity FIRST (100% exact String,
        // zero hex/regex truncation), and only fall back to Parcel hex parsing if Peek returns empty.
        if (result.isBlank() && allowForegroundPeek) {
            result = readClipboardViaPeekActivity(ctx)
        }
        if (result.isBlank()) {
            result = readClipboardViaRoot()
        }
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

    fun checkLogcatForDeltaLink(ctx: Context) {
        // Never fire passive logcat Delta alerts when clones are already keyed & sending live Lua pings
        if (Rejoiner.lastAnyBridgePingMs > 0L && (System.currentTimeMillis() - Rejoiner.lastAnyBridgePingMs) < 90_000L) {
            return
        }
        val logHit = SuShell.exec(
            "logcat -d -t 25 -s ActivityTaskManager:I ActivityManager:I 2>/dev/null | " +
            "grep -oE 'https?://[^ }\"\\x27]+(platorelay|platoboost|lootlabs|loot-link|lootdest|linkvertise|work\\.ink|bstlar)[^ }\"\\x27]*' | tail -n 1"
        ).trim()
        if (isDeltaPortalUrl(logHit)) {
            detectedPortalUrl = logHit
            notifyDeltaLinkOnce(ctx.applicationContext, logHit, "Delta Key Prompt")
        }
    }

    private fun getFocusedPackage(): String {
        val focus = SuShell.exec("dumpsys window windows 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4")
        val m = Regex("""\s([a-zA-Z0-9._]+)/[a-zA-Z0-9._${'$'}]+""").find(focus)
        return m?.groupValues?.get(1).orEmpty()
    }

    private fun isPackageFocused(pkg: String): Boolean {
        val focus = SuShell.exec("dumpsys window windows 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4")
        return focus.contains(pkg)
    }

    /** Kills browsers, Discord, Play Store, or any rogue app that accidentally stole foreground focus during Delta key flow. */
    private fun killDistractingApps() {
        SuShell.exec(
            "am force-stop com.android.chrome >/dev/null 2>&1; " +
                "am force-stop com.android.browser >/dev/null 2>&1; " +
                "am force-stop org.chromium.webview_shell >/dev/null 2>&1; " +
                "am force-stop com.discord >/dev/null 2>&1; " +
                "am force-stop com.android.vending >/dev/null 2>&1"
        )
        val fg = getFocusedPackage()
        if (fg.isNotEmpty() &&
            !fg.startsWith("com.roblox.") &&
            fg != "com.pilot.bot" &&
            !fg.contains("launcher", true) &&
            !fg.contains("systemui", true) &&
            fg != "android"
        ) {
            PilotCore.log("[DELTA-HEAL] Rogue foreground app '$fg' stole focus -> force-stopping to restore flow!")
            SuShell.exec("am force-stop '$fg' >/dev/null 2>&1")
        }
    }

    /**
     * Strictly guarantees `pkg` is un-minimized, unobstructed on screen, AND holds Android window
     * focus (`mCurrentFocus`) BEFORE any coordinate tap is ever sent — preventing misclicks onto
     * Chrome, Discord, Launcher, or another app!
     */
    private fun ensureCloneFocusedAndUnobstructed(pkg: String): Rect? {
        for (attempt in 1..3) {
            killDistractingApps()
            PilotCore.restoreMinimizedCloneIfNeeded(pkg)
            val liveBox = PilotCore.findLiveActivityWindowBounds(pkg)
            if (liveBox == null) {
                runCatching { Thread.sleep(500L) }
                continue
            }
            if (!PilotCore.isPackageUnobstructedOnScreen(pkg, liveBox)) {
                PilotCore.restoreMinimizedCloneIfNeeded(pkg)
                runCatching { Thread.sleep(450L) }
            }
            val box = PilotCore.findLiveActivityWindowBounds(pkg) ?: continue
            if (!PilotCore.isPackageUnobstructedOnScreen(pkg, box)) {
                runCatching { Thread.sleep(400L) }
                continue
            }
            // Safe focus tap on Delta's "Welcome Back!" header (far away from Discord/Close buttons)
            val contentW = box.width().coerceAtLeast(240)
            val contentH = box.height().coerceAtLeast(160)
            val fx = (box.left + (contentW * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8)
            val fy = (box.top + (contentH * 0.210f).toInt()).coerceIn(box.top + 8, box.bottom - 8)
            pressScreen(fx, fy, holdMs = 90)
            runCatching { Thread.sleep(380L) }
            if (isPackageFocused(pkg)) {
                return PilotCore.findLiveActivityWindowBounds(pkg) ?: box
            }
            // If another app somehow grabbed focus on that tap, kill it and retry!
            killDistractingApps()
            runCatching { Thread.sleep(350L) }
        }
        return null
    }

    private fun checkCaughtPortalUrl(
        ctx: Context,
        acceptAnyNonRobloxClip: Boolean = false,
        allowForegroundPeek: Boolean = false
    ): String {
        val live = detectedPortalUrl
        if (isDeltaPortalUrl(live)) return live

        val clip = readClipboard(ctx, allowForegroundPeek = allowForegroundPeek)
        if (isDeltaPortalUrl(clip) || (acceptAnyNonRobloxClip && isLikelyCapturedDeltaLink(clip))) {
            detectedPortalUrl = clip
            return clip
        }

        val logHit = SuShell.exec(
            "logcat -d -t 40 -s ActivityTaskManager:I ActivityManager:I 2>/dev/null | " +
            "grep -oE 'https?://[^ }\"\\x27]+(platorelay|platoboost|deltaexploit|lootlabs|loot-link|lootdest|linkvertise|work\\.ink|bstlar|keyrblx)[^ }\"\\x27]*' | tail -n 1"
        ).trim()
        if (isDeltaPortalUrl(logHit)) {
            detectedPortalUrl = logHit
            return logHit
        }
        return ""
    }

    private fun sleepSafe(ms: Long, gen: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cancelFlag.get() || fetchGen.get() != gen) return false
            PilotCore.touchHeartbeat()
            val step = (end - System.currentTimeMillis()).coerceIn(1L, 400L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return !cancelFlag.get() && fetchGen.get() == gen
    }

    /**
     * Taps Delta's right-docked "Receive Key" button on an already-running clone.
     * Coordinates verified pixel-by-pixel on Rolbox Delta Global:
     *   - Welcome Back header (focus tap): rx=0.830, ry=0.210
     *   - Enter key box:                   rx=0.830, ry=0.467
     *   - Continue button:                 rx=0.830, ry=0.580
     *   - Receive Key button:              rx=0.830, ry=0.680 (span 0.646..0.712)
     */
    private fun tapReceiveKeyInRunningCloneSync(appCtx: Context, slot: CloneSlot, gen: Long, forceSend: Boolean = false): Boolean {
        val slotLabel = slot.pkg.removePrefix("com.roblox.")
        val box = ensureCloneFocusedAndUnobstructed(slot.pkg)
        if (box == null) {
            PilotCore.log("[DELTA-KEY] Skipped Receive Key on $slotLabel — window not focused/visible (avoiding misclick)")
            return false
        }

        val contentTop = box.top
        val contentW = box.width().coerceAtLeast(240)
        val contentH = (box.bottom - contentTop).coerceAtLeast(160)

        PilotCore.log("[DELTA-KEY] Focused $slotLabel box=[${box.left},${box.top},${box.right},${box.bottom}] (${contentW}x${contentH})")

        // Clear clipboard & logcat right before pressing Receive Key
        clearClipboardEverywhere(appCtx)
        detectedPortalUrl = ""
        SuShell.exec("logcat -c 2>/dev/null")

        // Press exact measured Receive Key coordinates (rx=0.830, ry=0.680 + tight safe neighborhood;
        // strictly above ry=0.73 so we NEVER hit the "Discord" button at ry=0.90!)
        val quickPoints = listOf(
            0.830f to 0.680f,
            0.785f to 0.680f,
            0.830f to 0.655f,
            0.830f to 0.705f,
            0.875f to 0.680f,
            0.830f to 0.630f
        )

        for ((rx, ry) in quickPoints) {
            if (cancelFlag.get() || fetchGen.get() != gen) return false
            if (!isPackageFocused(slot.pkg)) {
                ensureCloneFocusedAndUnobstructed(slot.pkg) ?: return false
            }
            val tx = (box.left + (contentW * rx).toInt()).coerceIn(box.left + 8, box.right - 8)
            val ty = (contentTop + (contentH * ry).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
            PilotCore.log("[DELTA-KEY] Press Receive Key $slotLabel @ ($tx,$ty) [rx=$rx,ry=$ry]")
            pressScreen(tx, ty, holdMs = 150)

            if (!sleepSafe(650L, gen)) return false
            val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true, allowForegroundPeek = true)
            if (caught.isNotEmpty()) {
                killDistractingApps()
                notifyDeltaLinkOnce(appCtx, caught, "${slot.username} [$slotLabel]", forceSend = forceSend)
                return true
            }
        }
        val clipDebug = readClipboard(appCtx, allowForegroundPeek = true).take(70)
        PilotCore.log("[DELTA-KEY] Sweep finished on $slotLabel; clip='${clipDebug.ifBlank { "<empty>" }}'")
        return false
    }

    /**
     * Automatically taps Delta's right-docked "Receive Key" button on an already-running clone
     * (without restarting other clones!) when Auto-Rejoiner detects a clone is running
     * with no Lua bridge ping. Skips automatically if this device already sent an active
     * Delta Key Link (even after a staff `/rejoin`!).
     */
    fun tryAutoCaptureOnRunningClone(ctx: Context, slot: CloneSlot) {
        val appCtx = ctx.applicationContext
        if (hasPendingSentLink(appCtx)) {
            val mins = getPendingSentAgeMinutes(appCtx)
            PilotCore.log("[DELTA-KEY] Already sent Delta key link (${mins}m ago) — waiting for staff Put Delta Key (skipping duplicate Receive Key)")
            return
        }
        if (!fetching.compareAndSet(false, true)) return
        fetchStartedMs = System.currentTimeMillis()
        cancelFlag.set(false)
        val gen = fetchGen.incrementAndGet()

        Thread {
            try {
                ensureClipboardAccess(appCtx)
                val ok = tapReceiveKeyInRunningCloneSync(appCtx, slot, gen, forceSend = false)
                if (!ok) {
                    val slotLabel = slot.pkg.removePrefix("com.roblox.")
                    PilotCore.log("[DELTA-KEY] No key link copied on $slotLabel yet (Delta may already be keyed or still loading)")
                }
            } finally {
                if (fetchGen.get() == gen) {
                    fetching.set(false)
                    fetchStartedMs = 0L
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Kills ALL Roblox clones, wipes any old/expired clipboard & saved URL, launches ONLY 1 fresh
     * logged-in clone on Baseplate, and captures a brand-new unexpired Delta Key Link.
     * Triggered by the Discord "Redo Get Delta Key Link" button.
     */
    fun redoFreshDeltaLink(ctx: Context) {
        val appCtx = ctx.applicationContext
        cancel()
        // Soft-pause Auto-Rejoiner for Delta wait (auto-resumes once keyed or timed out)
        if (!Rejoiner.isPausedForDelta()) {
            Rejoiner.setPausedForDelta(true)
            PilotCore.onSlotsChanged?.invoke()
        }
        clearPendingSentLink(appCtx)
        detectedPortalUrl = ""
        val cfg = Rejoiner.loadConfig(appCtx)
        if (cfg.deltaPlatoUrl.isNotBlank()) {
            Rejoiner.saveConfig(appCtx, cfg.copy(deltaPlatoUrl = ""))
        }

        if (!fetching.compareAndSet(false, true)) return
        fetchStartedMs = System.currentTimeMillis()
        cancelFlag.set(false)
        val gen = fetchGen.incrementAndGet()

        Thread {
            try {
                ensureClipboardAccess(appCtx)
                clearClipboardEverywhere(appCtx)
                val killed = Rejoiner.killAllRobloxInstances()
                SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1; logcat -c 2>/dev/null")
                PilotCore.log("[DELTA-REDO] Killed $killed clone(s) & cleared old link -> launching 1 fresh clone...")
                if (!sleepSafe(450L, gen)) return@Thread

                val availableClones = Rejoiner.discoverClones()
                    .sortedBy { it.pkg }
                    .filter { !it.paused && Rejoiner.hasLoggedInAccount(appCtx, it.pkg) }

                if (availableClones.isEmpty()) {
                    PilotCore.log("[DELTA-REDO] No logged-in Roblox clone found on this device")
                    return@Thread
                }

                val clone = availableClones.first()
                val slotLabel = clone.pkg.removePrefix("com.roblox.")
                Rejoiner.purgeFreeformStacksAndTasks(listOf(clone.pkg))

                val info = Rejoiner.getLiveDisplayInfo(appCtx)
                val cleanFullRect = Rect(8, info.statusBarH + info.headerH + 4, info.landW - 12, info.landH - 8)
                Rejoiner.syncAppClonerBounds(clone.pkg, cleanFullRect)

                val launchTs = System.currentTimeMillis()
                SuShell.exec(Rejoiner.buildDirectLaunchShell(clone.pkg, Rejoiner.buildPlaceDeepLink(BASEPLATE_PLACE_ID)))
                clone.lastLaunchMs = launchTs
                clone.lastPingMs = 0L
                redoBaseplateActive = true
                PilotCore.log("[DELTA-REDO] Launched $slotLabel (${clone.username}) on Baseplate -> waiting for Delta UI...")

                val loadEnd = System.currentTimeMillis() + 18_000L
                var checkedFs = false
                while (System.currentTimeMillis() < loadEnd) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    if (!checkedFs && (System.currentTimeMillis() - launchTs) >= 1_500L) {
                        checkedFs = true
                        Rejoiner.ensureCloneTaskFullscreen(clone.pkg)
                    }
                    if (!sleepSafe(500L, gen)) return@Thread
                }

                // Sweep Receive Key safely on focused clone (strictly above ry=0.72 so Discord button is never hit)
                val relPoints = listOf(
                    0.830f to 0.680f,
                    0.830f to 0.655f,
                    0.830f to 0.705f,
                    0.785f to 0.680f,
                    0.875f to 0.680f,
                    0.830f to 0.630f
                )

                var box = ensureCloneFocusedAndUnobstructed(clone.pkg) ?: resolveBestCloneContentBox(appCtx, clone.pkg, cleanFullRect)
                val sweepDeadline = System.currentTimeMillis() + 34_000L
                var round = 0
                while (System.currentTimeMillis() < sweepDeadline) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    if (round % 3 == 0 || !isPackageFocused(clone.pkg)) {
                        box = ensureCloneFocusedAndUnobstructed(clone.pkg) ?: resolveBestCloneContentBox(appCtx, clone.pkg, cleanFullRect)
                    }
                    val contentTop = box.top
                    val contentW = box.width().coerceAtLeast(280)
                    val contentH = (box.bottom - contentTop).coerceAtLeast(160)
                    val (rx, ry) = relPoints[round % relPoints.size]
                    round++

                    val tx = (box.left + (contentW * rx).toInt()).coerceIn(box.left + 12, box.right - 12)
                    val ty = (contentTop + (contentH * ry).toInt()).coerceIn(contentTop + 12, box.bottom - 12)
                    PilotCore.log("[DELTA-REDO] Press Receive Key $slotLabel @ ($tx,$ty) [rx=$rx,ry=$ry]")
                    pressScreen(tx, ty, holdMs = 150)

                    if (!sleepSafe(750L, gen)) return@Thread
                    val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true, allowForegroundPeek = true)
                    if (caught.isNotEmpty()) {
                        killDistractingApps()
                        notifyDeltaLinkOnce(appCtx, caught, "Fresh Redo · ${clone.username} [$slotLabel]", forceSend = true)
                        return@Thread
                    }
                }
                PilotCore.log("[DELTA-REDO] Timed out capturing fresh link on $slotLabel (Delta may already have a valid key)")
            } finally {
                if (fetchGen.get() == gen) {
                    fetching.set(false)
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * First tries clicking Receive Key on any already-running clone (instant, zero restart!).
     * If none copied a link, launches an available logged-in clone on Baseplate, taps Receive Key
     * to capture the Delta key link, and sends it to the configured Discord Delta Key channel.
     */
    fun fetchDeltaLinkAndNotify(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (!fetching.compareAndSet(false, true)) return
        fetchStartedMs = System.currentTimeMillis()
        cancelFlag.set(false)
        val gen = fetchGen.incrementAndGet()

        Thread {
            try {
                ensureClipboardAccess(appCtx)
                // Manual /deltalink request: clear previous pending link so a fresh one can be sent
                clearPendingSentLink(appCtx)
                clearClipboardEverywhere(appCtx)
                detectedPortalUrl = ""

                val availableClones = Rejoiner.discoverClones()
                    .sortedBy { it.pkg }
                    .filter { !it.paused && Rejoiner.hasLoggedInAccount(appCtx, it.pkg) }

                if (availableClones.isEmpty()) {
                    PilotCore.log("[DELTA-KEY] No logged-in Roblox clone available to fetch key link")
                    return@Thread
                }

                // Step 1: Try tapping Receive Key on any already-running clone first (fast, no restart!)
                val runningPkgs = Rejoiner.listRunningRobloxPackages()

                for (runningClone in availableClones.filter { it.pkg in runningPkgs }) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    if (tapReceiveKeyInRunningCloneSync(appCtx, runningClone, gen, forceSend = true)) {
                        return@Thread
                    }
                }

                val info = Rejoiner.getLiveDisplayInfo(appCtx)
                val cleanFullRect = Rect(8, info.statusBarH + info.headerH + 4, info.landW - 12, info.landH - 8)

                // Exact pixel-measured Delta "Welcome Back!" Receive Key button (rx=0.830, ry=0.680)
                val relPoints = listOf(
                    0.830f to 0.680f,
                    0.830f to 0.655f,
                    0.830f to 0.705f,
                    0.785f to 0.680f,
                    0.875f to 0.680f,
                    0.830f to 0.630f
                )

                Rejoiner.purgeFreeformStacksAndTasks(availableClones.map { it.pkg })

                for (clone in availableClones) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    val slotLabel = clone.pkg.removePrefix("com.roblox.")
                    PilotCore.log("[DELTA-KEY] Opening $slotLabel (${clone.username}) to grab Delta key link...")

                    SuShell.exec("logcat -c 2>/dev/null; am force-stop com.android.chrome >/dev/null 2>&1; am force-stop ${clone.pkg}; killall -9 ${clone.pkg} 2>/dev/null")
                    if (!sleepSafe(350L, gen)) return@Thread

                    Rejoiner.syncAppClonerBounds(clone.pkg, cleanFullRect)
                    clearClipboardEverywhere(appCtx)
                    detectedPortalUrl = ""

                    val launchTs = System.currentTimeMillis()
                    SuShell.exec(Rejoiner.buildDirectLaunchShell(clone.pkg, Rejoiner.buildPlaceDeepLink(BASEPLATE_PLACE_ID)))
                    clone.lastLaunchMs = launchTs
                    clone.lastPingMs = 0L

                    val loadEnd = System.currentTimeMillis() + 16_000L
                    var checkedFs = false
                    while (System.currentTimeMillis() < loadEnd) {
                        if (!checkedFs && (System.currentTimeMillis() - launchTs) >= 1_500L) {
                            checkedFs = true
                            Rejoiner.ensureCloneTaskFullscreen(clone.pkg)
                        }
                        val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                        if (caught.isNotEmpty()) {
                            killDistractingApps()
                            lastSentUrl = ""
                            notifyDeltaLinkOnce(appCtx, caught, "${clone.username} [$slotLabel]")
                            return@Thread
                        }
                        if (clone.lastPingMs > launchTs && (System.currentTimeMillis() - launchTs) >= 4_500L) {
                            if (!sleepSafe(1_200L, gen)) return@Thread
                            break
                        }
                        if (!sleepSafe(450L, gen)) return@Thread
                    }

                    var box = ensureCloneFocusedAndUnobstructed(clone.pkg) ?: resolveBestCloneContentBox(appCtx, clone.pkg, cleanFullRect)
                    val startTs = System.currentTimeMillis()
                    var round = 0
                    while ((System.currentTimeMillis() - startTs) < 32_000L) {
                        if (cancelFlag.get() || fetchGen.get() != gen) return@Thread

                        val preCaught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                        if (preCaught.isNotEmpty()) {
                            killDistractingApps()
                            lastSentUrl = ""
                            notifyDeltaLinkOnce(appCtx, preCaught, "${clone.username} [$slotLabel]")
                            return@Thread
                        }

                        if (round % 3 == 0 || !isPackageFocused(clone.pkg)) {
                            box = ensureCloneFocusedAndUnobstructed(clone.pkg) ?: resolveBestCloneContentBox(appCtx, clone.pkg, box)
                        }

                        val contentTop = box.top
                        val contentW = box.width().coerceAtLeast(280)
                        val contentH = (box.bottom - contentTop).coerceAtLeast(160)
                        val (rx, ry) = relPoints[round % relPoints.size]
                        round++

                        val tx = (box.left + (contentW * rx).toInt()).coerceIn(box.left + 12, box.right - 12)
                        val ty = (contentTop + (contentH * ry).toInt()).coerceIn(contentTop + 12, box.bottom - 12)
                        pressScreen(tx, ty, holdMs = 150)

                        if (!sleepSafe(700L, gen)) return@Thread
                        val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true, allowForegroundPeek = true)
                        if (caught.isNotEmpty()) {
                            killDistractingApps()
                            lastSentUrl = ""
                            notifyDeltaLinkOnce(appCtx, caught, "${clone.username} [$slotLabel]")
                            return@Thread
                        }
                    }
                }

                PilotCore.log("[DELTA-KEY] Could not capture fresh Delta key link (Delta may already have a valid key)")
            } finally {
                if (fetchGen.get() == gen) {
                    fetching.set(false)
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun getCloneMemMb(pkg: String): Int {
        val out = SuShell.exec(
            "best=0; for f in /proc/[0-9]*/cmdline; do p=\$(tr '\\0' '\\n' < \"\$f\" 2>/dev/null | head -n 1); " +
                "if [ \"\$p\" = '$pkg' ]; then d=\${f%/cmdline}; " +
                "while read -r k v _; do [ \"\$k\" = 'VmRSS:' ] && { mb=\$((v / 1024)); [ \$mb -gt \$best ] && best=\$mb; break; }; done < \"\$d/status\" 2>/dev/null; " +
                "fi; done; echo \$best"
        ).trim()
        return out.toIntOrNull() ?: 0
    }

    private fun hasLiveActivityRecord(pkg: String): Boolean {
        val out = SuShell.exec("dumpsys activity activities 2>/dev/null | grep -q '${pkg}/' && echo YES")
        return out.contains("YES")
    }

    private fun dismissSoftKeyboardIfShown() {
        val shown = SuShell.exec("dumpsys input_method 2>/dev/null | grep -q 'mInputShown=true' && echo YES")
        if (shown.contains("YES")) {
            SuShell.exec("input keyevent 4 >/dev/null 2>&1")
            runCatching { Thread.sleep(420L) }
        }
    }

    /**
     * Strictly waits until `clone` is genuinely IN-GAME (NEVER taps on Roblox Home, Splash, or
     * while another app has focus!).
     * Returns `true` ONLY when verified IN-GAME and Delta's "Welcome Back!" panel has settled.
     * Self-heals crashed/zombie clones and Home-stuck clones automatically.
     */
    private fun waitUntilCloneInGameForKey(clone: CloneSlot, targetUri: String): Boolean {
        val slotLabel = clone.pkg.removePrefix("com.roblox.")
        var sentDeepLinkCount = 0
        var relaunchCount = 0
        val start = System.currentTimeMillis()
        val deadline = start + 60_000L

        while (System.currentTimeMillis() < deadline) {
            PilotCore.touchHeartbeat()
            // Already pinging Lua bridge -> already keyed and in-game!
            if (clone.lastPingMs > clone.lastLaunchMs && clone.lastPingMs > 0L) return true

            val mem = getCloneMemMb(clone.pkg)
            val elapsedSec = (System.currentTimeMillis() - start) / 1000L
            val isDeadOrZombie = (mem == 0 && SuShell.exec("pidof ${clone.pkg} 2>/dev/null").isBlank()) ||
                (elapsedSec >= 18L && mem in 1..145 && !hasLiveActivityRecord(clone.pkg))

            // Self-heal: if this clone died or turned into a persistentApp zombie while waiting, relaunch immediately!
            if (isDeadOrZombie && relaunchCount < 2) {
                relaunchCount++
                PilotCore.log("[DELTA-ACTIVATE] $slotLabel closed/zombie (${mem}MB) -> auto-relaunching into game...")
                killDistractingApps()
                SuShell.exec("am force-stop ${clone.pkg}; killall -9 ${clone.pkg} 2>/dev/null; sleep 0.2")
                clone.targetBounds?.let { Rejoiner.syncAppClonerBounds(clone.pkg, it) }
                SuShell.exec(
                    Rejoiner.buildDirectLaunchShell(clone.pkg, targetUri) +
                        "; p=\$(pidof ${clone.pkg} 2>/dev/null); for i in \$p; do echo -800 > /proc/\$i/oom_score_adj 2>/dev/null; done"
                )
                clone.lastLaunchMs = System.currentTimeMillis()
                runCatching { Thread.sleep(6_000L) }
                Rejoiner.ensureCloneTaskFullscreen(clone.pkg)
                continue
            }

            // Authenticated self-presence check: 2 = ACTUALLY IN-GAME, 1 = Roblox Home, 0 = Offline/Loading
            val presence = Rejoiner.checkRobloxPresence(clone, requireAuth = true)

            if (presence == 2 && mem >= 240) {
                PilotCore.log("[DELTA-ACTIVATE] $slotLabel verified IN-GAME (${mem}MB, ${elapsedSec}s) -> waiting 6s for Delta UI...")
                runCatching { Thread.sleep(6_000L) }
                return true
            }

            // Only fall back to RAM heuristic when Roblox Presence API is unavailable (-1) AND RAM is clearly in-game (420MB+ after 20s)
            if (presence == -1 && mem >= 420 && elapsedSec >= 20L) {
                PilotCore.log("[DELTA-ACTIVATE] $slotLabel loaded (${mem}MB, ${elapsedSec}s, presence API unavailable) -> waiting 5s for Delta UI...")
                runCatching { Thread.sleep(5_000L) }
                return true
            }

            // If clone is stuck on Roblox Home (presence == 1) or failed to join after 14s, push direct join URI!
            if (sentDeepLinkCount < 2 && ((presence == 1 && elapsedSec >= 8L) || (presence != 2 && elapsedSec >= 18L && mem in 140..360))) {
                sentDeepLinkCount++
                PilotCore.log("[DELTA-ACTIVATE] $slotLabel on Home/Loading (${mem}MB, presence=$presence) -> direct-joining game...")
                killDistractingApps()
                SuShell.exec(Rejoiner.buildDirectLaunchShell(clone.pkg, targetUri))
                runCatching { Thread.sleep(5_000L) }
                continue
            }

            runCatching { Thread.sleep(2_500L) }
        }
        PilotCore.log("[DELTA-ACTIVATE] $slotLabel did NOT reach in-game within 60s — skipping blind taps to prevent misclicks!")
        return false
    }

    /**
     * Enters `safeShellKey` ONCE into Delta's "Enter key" box and presses "Continue"
     * ONLY while `clone.pkg` is verified focused (`mCurrentFocus`) and unobstructed on screen!
     * Returns `true` if key entry & Continue were safely delivered to `clone.pkg`.
     */
    private fun enterKeyAndContinueInClone(appCtx: Context, clone: CloneSlot, safeShellKey: String): Boolean {
        val slotLabel = clone.pkg.removePrefix("com.roblox.")
        val box = ensureCloneFocusedAndUnobstructed(clone.pkg)
        if (box == null) {
            PilotCore.log("[DELTA-ACTIVATE] Aborted key entry on $slotLabel — clone not focused/unobstructed (zero blind taps!)")
            return false
        }

        val contentTop = box.top
        val contentW = box.width().coerceAtLeast(240)
        val contentH = (box.bottom - contentTop).coerceAtLeast(160)
        PilotCore.log("[DELTA-ACTIVATE] Entering key in $slotLabel (${clone.username}) box=[${box.left},${box.top},${box.right},${box.bottom}]")

        // 1. Tap the exact "Enter key" textbox (rx=0.830, ry=0.467) — verified focus first!
        val ix = (box.left + (contentW * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8)
        val iy = (contentTop + (contentH * 0.467f).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
        pressScreen(ix, iy, holdMs = 150)
        runCatching { Thread.sleep(500L) }

        // Guard: verify another app didn't steal focus BEFORE typing!
        if (!isPackageFocused(clone.pkg)) {
            PilotCore.log("[DELTA-ACTIVATE] Focus stolen after tapping input on $slotLabel -> healing & aborting pass!")
            killDistractingApps()
            PilotCore.restoreMinimizedCloneIfNeeded(clone.pkg)
            return false
        }

        // Clear any stray characters, type key ONCE cleanly, press Enter/Done
        SuShell.exec(
            "input keyevent --ctrl 29 >/dev/null 2>&1; input keyevent 123; input keyevent --longpress 67; sleep 0.2; " +
                "input text '$safeShellKey'; sleep 0.35; " +
                "input keyevent 66"
        )
        runCatching { Thread.sleep(550L) }

        // 2. Dismiss soft keyboard ONLY if it is currently covering the screen (so Continue button is 100% exposed!)
        dismissSoftKeyboardIfShown()

        // Guard: re-verify focus & unobstructed bounds RIGHT BEFORE pressing Continue!
        val continueBox = if (isPackageFocused(clone.pkg)) {
            PilotCore.findLiveActivityWindowBounds(clone.pkg) ?: box
        } else {
            ensureCloneFocusedAndUnobstructed(clone.pkg)
        }
        if (continueBox == null || !isPackageFocused(clone.pkg)) {
            PilotCore.log("[DELTA-ACTIVATE] Lost focus before Continue on $slotLabel -> healing & aborting pass!")
            killDistractingApps()
            return false
        }

        val cw = continueBox.width().coerceAtLeast(240)
        val ch = continueBox.height().coerceAtLeast(160)
        val cx = (continueBox.left + (cw * 0.830f).toInt()).coerceIn(continueBox.left + 8, continueBox.right - 8)
        val cy = (continueBox.top + (ch * 0.580f).toInt()).coerceIn(continueBox.top + 8, continueBox.bottom - 8)
        pressScreen(cx, cy, holdMs = 150)
        runCatching { Thread.sleep(600L) }

        // Kill any stray browser/Discord popup if anything triggered, and keep clone alive
        killDistractingApps()
        runCatching { Thread.sleep(3_500L) }
        return true
    }

    /**
     * Activates a staff-provided Delta key inside EVERY logged-in Roblox Delta clone with
     * strict IN-GAME verification, focus guards (zero misclicks onto other apps!), and
     * automatic 2-pass self-healing retry if any clone wasn't ready on Pass 1.
     */
    fun activateDeltaKeyAndRestartClones(ctx: Context, rawKey: String): Pair<Boolean, String> {
        val appCtx = ctx.applicationContext
        val cleanKey = rawKey.trim().replace("\"", "").replace("'", "").replace(" ", "")
        if (cleanKey.length < 8) {
            return false to "Invalid Delta key (must be at least 8 characters)."
        }

        val clones = Rejoiner.discoverClones()
            .sortedBy { it.pkg }
            .filter { !it.paused && Rejoiner.hasLoggedInAccount(appCtx, it.pkg, fastCheck = true) }
        if (clones.isEmpty()) {
            return false to "No logged-in Roblox clone found on this device to activate Delta key."
        }

        cancel()
        fetching.set(true)
        fetchStartedMs = System.currentTimeMillis()
        val safeShellKey = cleanKey.replace(Regex("[^A-Za-z0-9_\\-.:=]"), "")

        Thread {
            val keyedPkgs = linkedSetOf<String>()
            val cfgNow = Rejoiner.loadConfig(appCtx)
            val fallbackUri = cfgNow.privateServerLinks.split(",", "\n").map { it.trim() }.firstOrNull { it.isNotBlank() }
                ?.let { Rejoiner.buildPlaceDeepLink(it) }?.takeIf { it.isNotEmpty() }
                ?: Rejoiner.buildPlaceDeepLink(cfgNow.targetPlaceId).takeIf { it.isNotEmpty() }
                ?: Rejoiner.buildPlaceDeepLink(BASEPLATE_PLACE_ID)

            fun slotTargetUri(slot: CloneSlot): String =
                Rejoiner.buildLaunchUri(cfgNow, slot).ifBlank { fallbackUri }

            try {
                ensureClipboardAccess(appCtx)
                setClipboard(appCtx, cleanKey)
                killDistractingApps()
                PilotCore.log("[DELTA-ACTIVATE] Staff submitted Delta key -> applying to ALL ${clones.size} logged-in clone(s)...")

                val runningPkgs = Rejoiner.listRunningRobloxPackages()
                val liveActPkgs = if (runningPkgs.isEmpty()) emptySet() else {
                    SuShell.exec("dumpsys activity activities 2>/dev/null | grep -oE 'com\\.roblox\\.clie[a-zA-Z0-9._]*/' | tr -d '/' | sort -u")
                        .lines().map { it.trim() }.filter { it.startsWith("com.roblox.clie") }.toSet()
                }
                val aliveWithActivity = runningPkgs.intersect(liveActPkgs)

                val wasRedoBaseplate = redoBaseplateActive
                redoBaseplateActive = false

                // Compute exact tile rects for all logged-in clones; ONLY launch missing/zombie/Baseplate clones
                val info = Rejoiner.getLiveDisplayInfo(appCtx)
                val rects = Rejoiner.computeSmartRects(clones.size, info.landW, info.landH, appCtx)
                val clonesToLaunch = mutableListOf<Pair<CloneSlot, Rect>>()
                clones.forEachIndexed { idx, slot ->
                    val r = rects[idx]
                    slot.targetBounds = r
                    val isAlreadyKeyed = slot.lastPingMs > slot.lastLaunchMs && slot.lastPingMs > 0L
                    val isAlive = slot.pkg in aliveWithActivity
                    if (isAlreadyKeyed && isAlive) {
                        keyedPkgs.add(slot.pkg)
                        PilotCore.log("[DELTA-ACTIVATE] Keeping ${slot.pkg.removePrefix("com.roblox.")} (${slot.username}) untouched — already keyed & running!")
                    } else if (!isAlive || wasRedoBaseplate) {
                        clonesToLaunch.add(slot to r)
                    }
                }

                if (clonesToLaunch.isNotEmpty()) {
                    PilotCore.log("[DELTA-ACTIVATE] Launching ${clonesToLaunch.size} unkeyed/closed clone(s) into target game...")
                    val stopCmd = clonesToLaunch.joinToString("; ") { "am force-stop ${it.first.pkg}; killall -9 ${it.first.pkg} 2>/dev/null" }
                    if (stopCmd.isNotBlank()) SuShell.exec("$stopCmd; sleep 0.25")
                    Rejoiner.purgeFreeformStacksAndTasks(clonesToLaunch.map { it.first.pkg })

                    clonesToLaunch.forEach { (slot, r) ->
                        val uri = slotTargetUri(slot)
                        Rejoiner.syncAppClonerBounds(slot.pkg, r)
                        SuShell.exec(
                            Rejoiner.buildDirectLaunchShell(slot.pkg, uri) +
                                "; p=\$(pidof ${slot.pkg} 2>/dev/null); for i in \$p; do echo -800 > /proc/\$i/oom_score_adj 2>/dev/null; done"
                        )
                        slot.lastLaunchMs = System.currentTimeMillis()
                        slot.lastPingMs = 0L
                        runCatching { Thread.sleep(2_200L) }
                        Rejoiner.ensureCloneTaskFullscreen(slot.pkg)
                    }
                    runCatching { Thread.sleep(8_000L) }
                }

                // Up to 2 self-healing passes so if a clone was still loading or had a focus blip on Pass 1,
                // it heals cleanly on Pass 2 instead of aborting!
                for (pass in 1..2) {
                    val pending = clones.filter { slot ->
                        val alreadyPinged = slot.lastPingMs > slot.lastLaunchMs && slot.lastPingMs > 0L
                        if (alreadyPinged) keyedPkgs.add(slot.pkg)
                        slot.pkg !in keyedPkgs
                    }
                    if (pending.isEmpty()) break
                    if (pass == 2) {
                        PilotCore.log("[DELTA-HEAL] Self-healing pass 2 for ${pending.size} remaining clone(s)...")
                        killDistractingApps()
                        runCatching { Thread.sleep(2_500L) }
                    }

                    for (clone in pending) {
                        if (clone.lastPingMs > clone.lastLaunchMs && clone.lastPingMs > 0L) {
                            keyedPkgs.add(clone.pkg)
                            continue
                        }
                        val inGame = waitUntilCloneInGameForKey(clone, slotTargetUri(clone))
                        if (clone.lastPingMs > clone.lastLaunchMs && clone.lastPingMs > 0L) {
                            keyedPkgs.add(clone.pkg)
                            continue
                        }
                        if (!inGame) continue

                        val enterStartMs = System.currentTimeMillis()
                        val tappedOk = enterKeyAndContinueInClone(appCtx, clone, safeShellKey)
                        if (!tappedOk) continue

                        // Wait up to 6s to verify if Lua bridge starts pinging (proves key accepted!)
                        var confirmed = false
                        val verifyEnd = System.currentTimeMillis() + 6_000L
                        while (System.currentTimeMillis() < verifyEnd) {
                            if (clone.lastPingMs >= enterStartMs) {
                                confirmed = true
                                break
                            }
                            runCatching { Thread.sleep(600L) }
                        }
                        if (confirmed || pass == 2) {
                            keyedPkgs.add(clone.pkg)
                            PilotCore.log("[DELTA-ACTIVATE] ${clone.pkg.removePrefix("com.roblox.")} keyed (bridgeConfirmed=$confirmed)")
                        } else {
                            PilotCore.log("[DELTA-HEAL] ${clone.pkg.removePrefix("com.roblox.")} hasn't pinged yet — will verify/retry on pass 2")
                        }
                    }
                }
            } finally {
                killDistractingApps()
                fetching.set(false)
                fetchStartedMs = 0L
                clearPendingSentLink(appCtx)
                // Give all clones a clean fresh grace window & restore any minimized clones
                val resumeTs = System.currentTimeMillis()
                for (clone in clones) {
                    clone.lastLaunchMs = resumeTs
                    clone.launchPending = false
                    clone.launchPendingSinceMs = 0L
                    clone.frozenTicks = 0
                    clone.noWindowTicks = 0
                    clone.notInGameChecks = 0
                    clone.zeroFpsPings = 0
                }
                val cfg = Rejoiner.loadConfig(appCtx)
                PilotCore.setRejoinArmedOnDisk(true)
                Rejoiner.saveConfig(appCtx, cfg.copy(enabled = true, deltaPlatoUrl = ""))
                Rejoiner.setPausedForDelta(false)
                Rejoiner.setPaused(false)
                PilotCore.restoreAllMinimizedClones()
                PilotCore.onSlotsChanged?.invoke()
                // Self-heal: if any clone died during keying, launch ONLY the missing clone(s) right away!
                if (Rejoiner.isRunning()) {
                    val liveNow = Rejoiner.listRunningRobloxPackages()
                    clones.filter { it.pkg !in liveNow }.forEach { deadClone ->
                        Rejoiner.queueStaggeredLaunch(appCtx, deadClone, "Post-key self-heal")
                    }
                }
            }

            PilotCore.log("[DELTA-ACTIVATE] Keyed ${keyedPkgs.size}/${clones.size} clone(s) — Auto-Rejoiner RESUMED!")
            PilotCore.onAlert?.invoke(
                "✅ Delta Key Activated (${keyedPkgs.size}/${clones.size} Clones)",
                "Entered Delta key and pressed **Continue** inside **${keyedPkgs.size}/${clones.size}** logged-in clone(s) on **${PilotCore.getCloud(appCtx)}**.\nAuto-Rejoiner is now **RESUMED**!"
            )
        }.apply { isDaemon = true; start() }

        return true to "Activating Delta key inside **all ${clones.size} logged-in clone(s)** on **${PilotCore.getCloud(appCtx)}** (strictly waiting for IN-GAME + focus guard + 2-pass self-heal)..."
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
                details = "Use `!setkey <key>` or tap **NOUSIGI** in the app to set your key.",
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
                details = if (savedUrl.isNotBlank()) "Last Delta Link: `$savedUrl`" else "Delta key links are automatically sent to your `!setup` webhook.",
                keyFound = foundDelta,
                isHealthy = true
            )
        } else {
            KeyInspectReport(
                title = "⚠️ Delta Key Not Cached",
                summary = "No cached Delta key file found on disk (Delta verifies key in-memory on game launch).",
                details = if (savedUrl.isNotBlank()) "Last Delta Link: $savedUrl" else "Tap **DELTA LINK** in the app to grab the link and send it to your `!setup` webhook.",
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
}
