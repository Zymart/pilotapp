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

    private fun isPackageFocused(pkg: String): Boolean {
        val focus = SuShell.exec("dumpsys window windows 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4")
        return focus.contains(pkg)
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
        PilotCore.killBrowsers()
        PilotCore.restoreMinimizedCloneIfNeeded(slot.pkg)
        val liveBox = PilotCore.findLiveActivityWindowBounds(slot.pkg)
        if (liveBox == null) {
            PilotCore.log("[DELTA-KEY] Skipped Receive Key on $slotLabel — window not visible on screen (avoiding Chrome/Home tap)")
            return false
        }
        val box = liveBox

        val contentTop = box.top
        val contentW = box.width().coerceAtLeast(240)
        val contentH = (box.bottom - contentTop).coerceAtLeast(160)

        PilotCore.log("[DELTA-KEY] Focusing $slotLabel box=[${box.left},${box.top},${box.right},${box.bottom}] (${contentW}x${contentH})")

        // 1. Focus the FloatingApp window safely by pressing the "Welcome Back!" header text
        val focusX = (box.left + (contentW * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8)
        val focusY = (contentTop + (contentH * 0.210f).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
        pressScreen(focusX, focusY, holdMs = 90)
        if (!sleepSafe(420L, gen)) return false

        // 2. Clear clipboard & logcat right before pressing Receive Key
        clearClipboardEverywhere(appCtx)
        detectedPortalUrl = ""
        SuShell.exec("logcat -c 2>/dev/null")

        // 3. Try XML match inside this clone's exact window bounds first
        val xmlBtn = findReceiveKeyXmlButton(box)
        if (xmlBtn != null) {
            pressScreen(xmlBtn.first, xmlBtn.second, holdMs = 150)
            if (!sleepSafe(950L, gen)) return false
            val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
            if (caught.isNotEmpty()) {
                SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                notifyDeltaLinkOnce(appCtx, caught, "${slot.username} [$slotLabel]", forceSend = forceSend)
                return true
            }
        }

        // 4. Press exact measured Receive Key coordinates (rx=0.830, ry=0.680 + tight neighborhood)
        //    using 150ms stationary touch so Roblox/Delta ImGui registers the click across frames.
        val quickPoints = listOf(
            0.830f to 0.680f,
            0.785f to 0.680f,
            0.830f to 0.655f,
            0.830f to 0.705f,
            0.875f to 0.680f,
            0.830f to 0.630f,
            0.830f to 0.730f,
            0.830f to 0.605f
        )

        for ((rx, ry) in quickPoints) {
            if (cancelFlag.get() || fetchGen.get() != gen) return false
            val tx = (box.left + (contentW * rx).toInt()).coerceIn(box.left + 8, box.right - 8)
            val ty = (contentTop + (contentH * ry).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
            PilotCore.log("[DELTA-KEY] Press Receive Key $slotLabel @ ($tx,$ty) [rx=$rx,ry=$ry]")
            pressScreen(tx, ty, holdMs = 150)

            // Wait ~650ms for Delta to copy the link, then read clipboard WITH Android 10 foreground peek fallback!
            if (!sleepSafe(650L, gen)) return false
            val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true, allowForegroundPeek = true)
            if (caught.isNotEmpty()) {
                SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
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
                SuShell.exec(
                    "(am start --windowingMode 1 --activity-clear-task --activity-new-task -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1 || " +
                        "am start --activity-clear-task --activity-new-task -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1 || " +
                        "am start -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1)"
                )
                clone.lastLaunchMs = launchTs
                clone.lastPingMs = 0L
                redoBaseplateActive = true
                PilotCore.log("[DELTA-REDO] Launched $slotLabel (${clone.username}) on Baseplate -> waiting for Delta UI...")

                val loadEnd = System.currentTimeMillis() + 18_000L
                var checkedFs = false
                while (System.currentTimeMillis() < loadEnd) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    if (!checkedFs && (System.currentTimeMillis() - launchTs) >= 1_200L) {
                        checkedFs = true
                        Rejoiner.ensureCloneTaskFullscreen(clone.pkg)
                    }
                    if (!sleepSafe(500L, gen)) return@Thread
                }

                // Sweep Receive Key up to 2 passes on the fresh clone
                val relPoints = listOf(
                    0.830f to 0.680f,
                    0.830f to 0.655f,
                    0.830f to 0.705f,
                    0.785f to 0.680f,
                    0.875f to 0.680f,
                    0.830f to 0.630f,
                    0.830f to 0.730f,
                    0.830f to 0.605f
                )

                var box = resolveBestCloneContentBox(appCtx, clone.pkg, cleanFullRect)
                val initFx = (box.left + (box.width() * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8)
                val initFy = (box.top + (box.height() * 0.210f).toInt()).coerceIn(box.top + 8, box.bottom - 8)
                pressScreen(initFx, initFy, holdMs = 90)
                if (!sleepSafe(450L, gen)) return@Thread

                val sweepDeadline = System.currentTimeMillis() + 36_000L
                var round = 0
                while (System.currentTimeMillis() < sweepDeadline) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    if (round % 4 == 0) {
                        box = resolveBestCloneContentBox(appCtx, clone.pkg, cleanFullRect)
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
                        SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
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
                val runningPkgs = SuShell.exec(
                    "for f in /proc/[0-9]*/cmdline; do p=\$(tr '\\0' '\\n' < \"\$f\" 2>/dev/null | head -n 1); case \"\$p\" in com.roblox.clien*) echo \"\$p\";; esac; done"
                ).lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

                for (runningClone in availableClones.filter { it.pkg in runningPkgs }) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    if (tapReceiveKeyInRunningCloneSync(appCtx, runningClone, gen, forceSend = true)) {
                        return@Thread
                    }
                }

                val info = Rejoiner.getLiveDisplayInfo(appCtx)
                val cleanFullRect = Rect(8, info.statusBarH + info.headerH + 4, info.landW - 12, info.landH - 8)

                // Exact pixel-measured Delta "Welcome Back!" Receive Key button (rx=0.830, ry=0.680),
                // followed by tight neighborhood and center-modal fallbacks.
                val relPoints = listOf(
                    0.830f to 0.680f,
                    0.830f to 0.655f,
                    0.830f to 0.705f,
                    0.785f to 0.680f,
                    0.875f to 0.680f,
                    0.830f to 0.630f,
                    0.830f to 0.730f,
                    0.42f to 0.66f,
                    0.50f to 0.66f,
                    0.58f to 0.66f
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
                    SuShell.exec(
                        "(am start --windowingMode 1 -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1 || " +
                            "am start -p ${clone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1)"
                    )
                    clone.lastLaunchMs = launchTs
                    clone.lastPingMs = 0L

                    val loadEnd = System.currentTimeMillis() + 14_000L
                    var checkedFs = false
                    while (System.currentTimeMillis() < loadEnd) {
                        if (!checkedFs && (System.currentTimeMillis() - launchTs) >= 1_200L) {
                            checkedFs = true
                            Rejoiner.ensureCloneTaskFullscreen(clone.pkg)
                        }
                        val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                        if (caught.isNotEmpty()) {
                            SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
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

                    var box = resolveBestCloneContentBox(appCtx, clone.pkg, cleanFullRect)
                    // Focus clone safely before sweeping
                    val initFx = (box.left + (box.width() * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8)
                    val initFy = (box.top + (box.height() * 0.210f).toInt()).coerceIn(box.top + 8, box.bottom - 8)
                    pressScreen(initFx, initFy, holdMs = 90)
                    if (!sleepSafe(380L, gen)) return@Thread

                    val startTs = System.currentTimeMillis()
                    var round = 0
                    while ((System.currentTimeMillis() - startTs) < 34_000L) {
                        if (cancelFlag.get() || fetchGen.get() != gen) return@Thread

                        val preCaught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                        if (preCaught.isNotEmpty()) {
                            SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                            lastSentUrl = ""
                            notifyDeltaLinkOnce(appCtx, preCaught, "${clone.username} [$slotLabel]")
                            return@Thread
                        }

                        if (round % 4 == 0) {
                            box = resolveBestCloneContentBox(appCtx, clone.pkg, box)
                            val xmlBtn = findReceiveKeyXmlButton(box)
                            if (xmlBtn != null) {
                                pressScreen(xmlBtn.first, xmlBtn.second, holdMs = 150)
                                if (!sleepSafe(1_050L, gen)) return@Thread
                                val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                                if (caught.isNotEmpty()) {
                                    SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                                    lastSentUrl = ""
                                    notifyDeltaLinkOnce(appCtx, caught, "${clone.username} [$slotLabel]")
                                    return@Thread
                                }
                            }
                        }

                        // FloatingApp's Activity window frame IS already the exact Roblox content box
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
                            SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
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

    private fun findXmlNodeCenter(box: Rect, matcher: (className: String, text: String, desc: String) -> Boolean): Pair<Int, Int>? {
        val out = SuShell.exec("rm -f /sdcard/pilot_key_ui.xml && timeout 4 uiautomator dump --compressed /sdcard/pilot_key_ui.xml 2>&1")
        if (!out.contains("dumped", ignoreCase = true)) return null
        val xml = SuShell.exec("cat /sdcard/pilot_key_ui.xml 2>/dev/null")
        if (xml.isBlank()) return null

        val nodeRx = Regex("""<node\b([^>]+)>""")
        val classRx = Regex("""\bclass="([^"]*)"""")
        val textRx = Regex("""\btext="([^"]*)"""")
        val descRx = Regex("""\bcontent-desc="([^"]*)"""")
        val boundsRx = Regex("""\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"""")

        for (m in nodeRx.findAll(xml)) {
            val attrs = m.groupValues[1]
            val cls = classRx.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase().orEmpty()
            val txt = textRx.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase().orEmpty()
            val desc = descRx.find(attrs)?.groupValues?.get(1)?.trim()?.lowercase().orEmpty()
            if (!matcher(cls, txt, desc)) continue

            val bm = boundsRx.find(attrs) ?: continue
            val cx = (bm.groupValues[1].toInt() + bm.groupValues[3].toInt()) / 2
            val cy = (bm.groupValues[2].toInt() + bm.groupValues[4].toInt()) / 2
            if (cx in box.left..box.right && cy in box.top..box.bottom) {
                return cx to cy
            }
        }
        return null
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

    /**
     * Waits until `clone` is actually IN-GAME (not on Roblox Home!) so Delta's "Welcome Back!"
     * key prompt is rendered before we tap Enter key + Continue. If the clone is sitting on
     * Roblox Home, sends the game VIEW deep-link (NEVER ACTION_MAIN!) so it joins the game first.
     */
    private fun waitUntilCloneInGameForKey(clone: CloneSlot, targetUri: String) {
        val slotLabel = clone.pkg.removePrefix("com.roblox.")
        var sentDeepLinkCount = 0
        val start = System.currentTimeMillis()
        val deadline = start + 35_000L

        while (System.currentTimeMillis() < deadline) {
            // Already pinging Lua bridge -> already keyed and in-game!
            if (clone.lastPingMs > clone.lastLaunchMs && clone.lastPingMs > 0L) return

            val mem = getCloneMemMb(clone.pkg)
            // Self-heal: if this clone died/crashed while waiting, relaunch it immediately!
            if (mem == 0 && SuShell.exec("pidof ${clone.pkg} 2>/dev/null").isBlank()) {
                PilotCore.log("[DELTA-ACTIVATE] $slotLabel closed while waiting -> auto-relaunching...")
                clone.targetBounds?.let { Rejoiner.syncAppClonerBounds(clone.pkg, it) }
                SuShell.exec(
                    "(am start --windowingMode 1 --activity-clear-task --activity-new-task -p ${clone.pkg} -a android.intent.action.VIEW -d '$targetUri' >/dev/null 2>&1 || " +
                        "am start -p ${clone.pkg} -a android.intent.action.VIEW -d '$targetUri' >/dev/null 2>&1)"
                )
                clone.lastLaunchMs = System.currentTimeMillis()
                runCatching { Thread.sleep(5_000L) }
                Rejoiner.ensureCloneTaskFullscreen(clone.pkg)
                continue
            }

            val presence = Rejoiner.checkRobloxPresence(clone)
            val elapsedSec = (System.currentTimeMillis() - start) / 1000L

            if ((presence == 2 && mem >= 220) || (mem >= 320 && elapsedSec >= 8L)) {
                PilotCore.log("[DELTA-ACTIVATE] $slotLabel is IN-GAME (${mem}MB, ${elapsedSec}s) -> waiting 4s for Delta UI...")
                runCatching { Thread.sleep(4_000L) }
                return
            }

            // If clone is on Roblox Home (presence == 1) or low RAM after 9s, push VIEW deep-link so it joins the game!
            if (sentDeepLinkCount < 2 && (presence == 1 || (elapsedSec >= 9L && mem in 1..280))) {
                sentDeepLinkCount++
                PilotCore.log("[DELTA-ACTIVATE] $slotLabel is on Home (${mem}MB, presence=$presence) -> joining game via deep-link...")
                SuShell.exec(
                    "(am start --windowingMode 1 -p ${clone.pkg} -a android.intent.action.VIEW -d '$targetUri' >/dev/null 2>&1 || " +
                        "am start -p ${clone.pkg} -a android.intent.action.VIEW -d '$targetUri' >/dev/null 2>&1)"
                )
                runCatching { Thread.sleep(4_000L) }
                continue
            }

            runCatching { Thread.sleep(2_500L) }
        }
        PilotCore.log("[DELTA-ACTIVATE] $slotLabel wait timeout -> proceeding to enter key")
    }

    /**
     * Focuses `clone` via its own tiled window (NEVER sending ACTION_MAIN which kicks Roblox
     * back to the Home screen!), enters `safeShellKey` ONCE into Delta's "Enter key" box,
     * and presses "Continue".
     */
    private fun enterKeyAndContinueInClone(appCtx: Context, clone: CloneSlot, safeShellKey: String) {
        val slotLabel = clone.pkg.removePrefix("com.roblox.")
        // CRITICAL: Close Chrome and ensure this clone is UN-MINIMIZED & genuinely visible on screen
        // BEFORE tapping any coordinates, so we NEVER accidentally click Chrome or Android Home icons!
        PilotCore.killBrowsers()
        PilotCore.restoreMinimizedCloneIfNeeded(clone.pkg)
        var liveBox = PilotCore.findLiveActivityWindowBounds(clone.pkg)
        if (liveBox == null) {
            runCatching { Thread.sleep(600L) }
            PilotCore.killBrowsers()
            PilotCore.restoreMinimizedCloneIfNeeded(clone.pkg)
            liveBox = PilotCore.findLiveActivityWindowBounds(clone.pkg)
        }
        if (liveBox == null) {
            PilotCore.log("[DELTA-ACTIVATE] Skipped $slotLabel — window not visible on screen (avoiding Home/Chrome tap)")
            return
        }
        val box = liveBox
        val contentTop = box.top
        val contentW = box.width().coerceAtLeast(240)
        val contentH = (box.bottom - contentTop).coerceAtLeast(160)

        PilotCore.log("[DELTA-ACTIVATE] Entering key in $slotLabel (${clone.username}) liveBox=[${box.left},${box.top},${box.right},${box.bottom}]")

        // 0. Focus this tiled clone safely by pressing its "Welcome Back!" header (does NOT kick to Roblox Home!)
        val focusX = (box.left + (contentW * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8)
        val focusY = (contentTop + (contentH * 0.210f).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
        pressScreen(focusX, focusY, holdMs = 90)
        runCatching { Thread.sleep(450L) }

        // 1. Tap the "Enter key" textbox ONCE (exact pixel-measured rx=0.830, ry=0.467)
        val xmlInput = findXmlNodeCenter(box) { cls, txt, desc ->
            cls.contains("edittext") || txt.contains("enter key") || desc.contains("enter key")
        }
        val (ix, iy) = xmlInput ?: (
            (box.left + (contentW * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8) to
                (contentTop + (contentH * 0.467f).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
        )

        // Re-verify Chrome didn't pop up right before typing
        PilotCore.killBrowsers()
        // Focus EditText, clear any existing text, type key ONCE, press Enter/Done
        SuShell.exec(
            "input swipe $ix $iy $ix $iy 150; sleep 0.5; " +
                "input keyevent --ctrl 29 >/dev/null 2>&1; input keyevent 123; input keyevent --longpress 67; sleep 0.2; " +
                "input text '$safeShellKey'; sleep 0.35; " +
                "input keyevent 66"
        )
        runCatching { Thread.sleep(550L) }

        // 2. Press "Continue" button (exact pixel-measured rx=0.830, ry=0.580)
        val xmlContinue = findXmlNodeCenter(box) { _, txt, desc ->
            listOf(txt, desc).any {
                it.contains("continue") || it.contains("verify") || it.contains("check key") || it.contains("activate")
            }
        }
        val (cx, cy) = xmlContinue ?: (
            (box.left + (contentW * 0.830f).toInt()).coerceIn(box.left + 8, box.right - 8) to
                (contentTop + (contentH * 0.580f).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
        )
        pressScreen(cx, cy, holdMs = 150)
        runCatching { Thread.sleep(650L) }
        // Second press slightly higher in case first tap dismissed soft keyboard
        val cy2 = (contentTop + (contentH * 0.565f).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
        pressScreen(cx, cy2, holdMs = 150)
        PilotCore.killBrowsers()
        // Wait for Delta to verify & save key inside this clone
        runCatching { Thread.sleep(3_200L) }
    }

    /**
     * Activates a staff-provided Delta key inside EVERY logged-in Roblox Delta clone
     * (types key ONCE + clicks Continue in each clone), then unpauses/resumes Auto-Rejoiner.
     *
     * - If all logged-in clones are already running in the game (not on Baseplate), keys every
     *   clone directly in place without killing them.
     * - If some clones were killed (e.g. after "Redo Get Delta Key Link"), launches all logged-in
     *   clones tiled into the configured game first, waits for Delta UI, then enters the key and
     *   clicks Continue inside EVERY clone!
     */
    fun activateDeltaKeyAndRestartClones(ctx: Context, rawKey: String): Pair<Boolean, String> {
        val appCtx = ctx.applicationContext
        val cleanKey = rawKey.trim().replace("\"", "").replace("'", "").replace(" ", "")
        if (cleanKey.length < 8) {
            return false to "Invalid Delta key (must be at least 8 characters)."
        }

        val clones = Rejoiner.discoverClones()
            .sortedBy { it.pkg }
            .filter { !it.paused && Rejoiner.hasLoggedInAccount(appCtx, it.pkg) }
        if (clones.isEmpty()) {
            return false to "No logged-in Roblox clone found on this device to activate Delta key."
        }

        cancel()
        fetching.set(true)
        fetchStartedMs = System.currentTimeMillis()
        val safeShellKey = cleanKey.replace(Regex("[^A-Za-z0-9_\\-.:=]"), "")

        Thread {
            var keyedCount = 0
            try {
                ensureClipboardAccess(appCtx)
                setClipboard(appCtx, cleanKey)
                // Always close Chrome first so it never covers the Roblox clones during key entry!
                SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                PilotCore.log("[DELTA-ACTIVATE] Staff submitted Delta key -> applying to ALL ${clones.size} logged-in clone(s)...")

                val runningPkgs = SuShell.exec(
                    "for f in /proc/[0-9]*/cmdline; do p=\$(tr '\\0' '\\n' < \"\$f\" 2>/dev/null | head -n 1); case \"\$p\" in com.roblox.clien*) echo \"\$p\";; esac; done"
                ).lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

                val cfgNow = Rejoiner.loadConfig(appCtx)
                val fallbackUri = cfgNow.privateServerLinks.split(",", "\n").map { it.trim() }.firstOrNull { it.startsWith("http", true) }
                    ?: Rejoiner.resolveGameOrTarget(cfgNow.targetPlaceId).takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }?.let { "roblox://placeId=$it" }
                    ?: "roblox://placeId=$BASEPLATE_PLACE_ID"

                fun slotTargetUri(slot: CloneSlot): String =
                    Rejoiner.buildLaunchUri(cfgNow, slot).ifBlank { fallbackUri }

                val wasRedoBaseplate = redoBaseplateActive
                redoBaseplateActive = false

                // Compute exact tile rects for all logged-in clones, and ONLY launch clones that are
                // NOT running (or were stuck on Baseplate from Redo). NEVER kill an already-keyed clone!
                val info = Rejoiner.getLiveDisplayInfo(appCtx)
                val rects = Rejoiner.computeSmartRects(clones.size, info.landW, info.landH, appCtx)
                val clonesToLaunch = mutableListOf<Pair<CloneSlot, Rect>>()
                clones.forEachIndexed { idx, slot ->
                    val r = rects[idx]
                    slot.targetBounds = r
                    val isAlreadyKeyed = slot.lastPingMs > slot.lastLaunchMs && slot.lastPingMs > 0L
                    val isRunning = slot.pkg in runningPkgs
                    if (isAlreadyKeyed && isRunning) {
                        PilotCore.log("[DELTA-ACTIVATE] Keeping ${slot.pkg.removePrefix("com.roblox.")} (${slot.username}) untouched — already keyed & running!")
                    } else if (!isRunning || wasRedoBaseplate) {
                        clonesToLaunch.add(slot to r)
                    }
                }

                if (clonesToLaunch.isNotEmpty()) {
                    PilotCore.log("[DELTA-ACTIVATE] Launching ${clonesToLaunch.size} unkeyed/closed clone(s) into target game without disturbing keyed clones...")
                    if (wasRedoBaseplate) {
                        // Only stop the non-keyed clones (e.g. Baseplate redo clone), NEVER kill already-keyed clones
                        val stopCmd = clonesToLaunch.joinToString("; ") { "am force-stop ${it.first.pkg}; killall -9 ${it.first.pkg} 2>/dev/null" }
                        if (stopCmd.isNotBlank()) SuShell.exec("$stopCmd; sleep 0.35")
                    }
                    Rejoiner.purgeFreeformStacksAndTasks(clonesToLaunch.map { it.first.pkg })

                    clonesToLaunch.forEach { (slot, r) ->
                        val uri = slotTargetUri(slot)
                        Rejoiner.syncAppClonerBounds(slot.pkg, r)
                        SuShell.exec(
                            "(am start --windowingMode 1 --activity-clear-task --activity-new-task -p ${slot.pkg} -a android.intent.action.VIEW -d '$uri' >/dev/null 2>&1 || " +
                                "am start --activity-clear-task --activity-new-task -p ${slot.pkg} -a android.intent.action.VIEW -d '$uri' >/dev/null 2>&1 || " +
                                "am start -p ${slot.pkg} -a android.intent.action.VIEW -d '$uri' >/dev/null 2>&1)"
                        )
                        slot.lastLaunchMs = System.currentTimeMillis()
                        slot.lastPingMs = 0L
                        runCatching { Thread.sleep(2_000L) }
                        Rejoiner.ensureCloneTaskFullscreen(slot.pkg)
                    }

                    // Initial settle wait before per-clone IN-GAME readiness check
                    runCatching { Thread.sleep(10_000L) }
                }

                // Wait for EACH clone to actually be IN-GAME (not on Roblox Home!), then enter key ONCE + Continue!
                for (clone in clones) {
                    if (clone.lastPingMs > clone.lastLaunchMs && clone.lastPingMs > 0L) {
                        PilotCore.log("[DELTA-ACTIVATE] ${clone.pkg.removePrefix("com.roblox.")} already keyed & running bridge — skipping")
                        keyedCount++
                        continue
                    }
                    waitUntilCloneInGameForKey(clone, slotTargetUri(clone))
                    if (clone.lastPingMs > clone.lastLaunchMs && clone.lastPingMs > 0L) {
                        keyedCount++
                        continue
                    }
                    enterKeyAndContinueInClone(appCtx, clone, safeShellKey)
                    keyedCount++
                }
            } finally {
                fetching.set(false)
                fetchStartedMs = 0L
                clearPendingSentLink(appCtx)
                // Give all clones a clean fresh startup grace window so watchdog stays calm & never panics
                val resumeTs = System.currentTimeMillis()
                for (clone in clones) {
                    clone.lastLaunchMs = resumeTs
                    clone.launchPending = false
                    clone.launchPendingSinceMs = 0L
                    clone.frozenTicks = 0
                    clone.notInGameChecks = 0
                    clone.zeroFpsPings = 0
                }
                val cfg = Rejoiner.loadConfig(appCtx)
                PilotCore.setRejoinArmedOnDisk(true)
                Rejoiner.saveConfig(appCtx, cfg.copy(enabled = true, deltaPlatoUrl = ""))
                Rejoiner.setPausedForDelta(false)
                Rejoiner.setPaused(false)
                PilotCore.onSlotsChanged?.invoke()
            }

            PilotCore.log("[DELTA-ACTIVATE] Entered key & pressed Continue on $keyedCount/${clones.size} clone(s) — Auto-Rejoiner RESUMED!")
            PilotCore.onAlert?.invoke(
                "✅ Delta Key Activated ($keyedCount/${clones.size} Clones)",
                "Entered Delta key and pressed **Continue** inside all **$keyedCount** logged-in clone(s) on **${PilotCore.getCloud(appCtx)}**.\nAuto-Rejoiner is now **RESUMED**!"
            )
        }.apply { isDaemon = true; start() }

        return true to "Activating Delta key inside **all ${clones.size} logged-in clone(s)** on **${PilotCore.getCloud(appCtx)}** (Enter key + Continue on each clone, then resuming Auto-Rejoiner)..."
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
