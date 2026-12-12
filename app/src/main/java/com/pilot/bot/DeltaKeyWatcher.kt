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
    }

    fun isDeltaPortalUrl(raw: String): Boolean {
        val clean = raw.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return false
        val host = runCatching { Uri.parse(clean).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isEmpty()) return false
        return DELTA_PORTAL_HOSTS.any { host == it || host.endsWith(".$it") } ||
            host.contains("platoboost") || host.contains("platorelay") || host.contains("deltaexploit")
    }

    /** After explicitly clearing clipboard and tapping Receive Key, accept any non-Roblox http(s) URL. */
    private fun isLikelyCapturedDeltaLink(raw: String): Boolean {
        val clean = raw.trim()
        if (isDeltaPortalUrl(clean)) return true
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) return false
        val host = runCatching { Uri.parse(clean).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host.isEmpty()) return false
        if (host.contains("roblox.com") || host.contains("rbxcdn.com") || host.contains("discord.gg") || host.contains("discord.com")) {
            return false
        }
        return clean.length >= 18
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
                        notifyDeltaLinkOnce(appCtx, clip, "Clipboard")
                    }
                }
            }.onFailure {
                clipAttached.set(false)
            }
        }
    }

    private fun notifyDeltaLinkOnce(ctx: Context, url: String, source: String) {
        val clean = url.trim()
        if (!isLikelyCapturedDeltaLink(clean)) return
        val now = System.currentTimeMillis()
        if (clean == lastSentUrl && (now - lastSentTs) < 60_000L) return
        lastSentUrl = clean
        lastSentTs = now

        val cfg = Rejoiner.loadConfig(ctx)
        if (cfg.deltaPlatoUrl != clean) {
            Rejoiner.saveConfig(ctx, cfg.copy(deltaPlatoUrl = clean))
        }
        PilotCore.log("[DELTA-KEY] Caught link ($source) -> sending alert + Put Delta Key button")
        Thread {
            PilotCore.sendDeltaKeyWebhook(ctx, clean, source)
        }.apply { isDaemon = true; start() }
    }

    fun readClipboard(ctx: Context): String {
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

    private fun checkCaughtPortalUrl(ctx: Context, acceptAnyNonRobloxClip: Boolean = false): String {
        val live = detectedPortalUrl
        if (isDeltaPortalUrl(live)) return live

        val clip = readClipboard(ctx)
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
     * Automatically taps Delta's right-docked "Receive Key" button on an already-running clone
     * (without restarting other clones!) when Auto-Rejoiner detects the account is In-Game
     * with no Lua bridge ping. Copies the link to clipboard (kills Chrome if opened) and sends
     * it to Discord with the Put Delta Key button.
     */
    fun tryAutoCaptureOnRunningClone(ctx: Context, slot: CloneSlot) {
        val appCtx = ctx.applicationContext
        if (!fetching.compareAndSet(false, true)) return
        cancelFlag.set(false)
        val gen = fetchGen.incrementAndGet()

        Thread {
            var caughtAny = false
            try {
                ensureClipboardAccess(appCtx)
                val slotLabel = slot.pkg.removePrefix("com.roblox.")
                val box = PilotCore.findOuterWindowBounds(slot.pkg)
                    ?: slot.targetBounds
                    ?: run {
                        val info = Rejoiner.getLiveDisplayInfo(appCtx)
                        Rect(8, info.statusBarH + info.headerH + 4, info.landW - 12, info.landH - 8)
                    }

                // Focus this clone window gently by tapping its center-right area (inside Delta panel)
                setClipboard(appCtx, "")
                detectedPortalUrl = ""
                SuShell.exec("logcat -c 2>/dev/null")

                val contentTop = box.top
                val contentW = box.width().coerceAtLeast(240)
                val contentH = (box.bottom - contentTop).coerceAtLeast(180)

                val quickPoints = listOf(
                    0.835f to 0.61f,
                    0.835f to 0.58f,
                    0.835f to 0.64f,
                    0.800f to 0.61f,
                    0.870f to 0.61f,
                    0.835f to 0.55f,
                    0.835f to 0.67f,
                    0.500f to 0.66f,
                    0.420f to 0.66f
                )

                // First check UI XML for an exact "Receive Key" button inside this clone window
                val xmlBtn = findReceiveKeyXmlButton(box)
                if (xmlBtn != null) {
                    SuShell.exec("input tap ${xmlBtn.first} ${xmlBtn.second}")
                    if (!sleepSafe(950L, gen)) return@Thread
                    val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                    if (caught.isNotEmpty()) {
                        SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                        lastSentUrl = ""
                        notifyDeltaLinkOnce(appCtx, caught, "${slot.username} [$slotLabel]")
                        caughtAny = true
                        return@Thread
                    }
                }

                for ((rx, ry) in quickPoints) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    val tx = (box.left + (contentW * rx).toInt()).coerceIn(box.left + 8, box.right - 8)
                    val ty = (contentTop + (contentH * ry).toInt()).coerceIn(contentTop + 8, box.bottom - 8)
                    SuShell.exec("input tap $tx $ty")

                    val waitEnd = System.currentTimeMillis() + 900L
                    while (System.currentTimeMillis() < waitEnd) {
                        val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                        if (caught.isNotEmpty()) {
                            SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                            lastSentUrl = ""
                            notifyDeltaLinkOnce(appCtx, caught, "${slot.username} [$slotLabel]")
                            caughtAny = true
                            return@Thread
                        }
                        if (!sleepSafe(300L, gen)) return@Thread
                    }
                }
                if (!caughtAny) {
                    PilotCore.log("[DELTA-KEY] Running-clone tap did not copy a link on $slotLabel (Delta may already be keyed or still loading)")
                }
            } finally {
                if (fetchGen.get() == gen) {
                    fetching.set(false)
                }
            }
        }.apply { isDaemon = true; start() }
    }

    /**
     * Launches an available logged-in Roblox Delta clone on Baseplate, taps Receive Key
     * to capture the Delta key link, and sends it to the configured !setup Discord webhook.
     */
    fun fetchDeltaLinkAndNotify(ctx: Context) {
        val appCtx = ctx.applicationContext
        if (!fetching.compareAndSet(false, true)) return
        cancelFlag.set(false)
        val gen = fetchGen.incrementAndGet()

        Thread {
            try {
                ensureClipboardAccess(appCtx)
                val savedUrl = Rejoiner.loadConfig(appCtx).deltaPlatoUrl.trim()
                val clipUrl = readClipboard(appCtx).takeIf { isDeltaPortalUrl(it) }.orEmpty()
                if (clipUrl.isNotEmpty()) {
                    PilotCore.sendDeltaKeyWebhook(appCtx, clipUrl, "Clipboard")
                    return@Thread
                }

                val availableClones = Rejoiner.discoverClones()
                    .sortedBy { it.pkg }
                    .filter { !it.paused && Rejoiner.hasLoggedInAccount(appCtx, it.pkg) }

                if (availableClones.isEmpty()) {
                    if (isDeltaPortalUrl(savedUrl)) {
                        PilotCore.sendDeltaKeyWebhook(appCtx, savedUrl, "Saved Link")
                    } else {
                        PilotCore.log("[DELTA-KEY] No logged-in Roblox clone available to fetch key link")
                    }
                    return@Thread
                }

                val info = Rejoiner.getLiveDisplayInfo(appCtx)
                val cleanFullRect = Rect(8, info.statusBarH + info.headerH + 4, info.landW - 12, info.landH - 8)

                // Exact Delta "Welcome Back!" right-docked panel coordinates first (x≈0.835, y≈0.61),
                // followed by center-modal fallbacks in case Delta updates its UI layout.
                val relPoints = listOf(
                    0.835f to 0.61f,
                    0.835f to 0.58f,
                    0.835f to 0.64f,
                    0.800f to 0.61f,
                    0.870f to 0.61f,
                    0.835f to 0.55f,
                    0.835f to 0.67f,
                    0.42f to 0.66f,
                    0.50f to 0.66f,
                    0.58f to 0.66f,
                    0.44f to 0.72f,
                    0.56f to 0.72f
                )

                Rejoiner.purgeFreeformStacksAndTasks(availableClones.map { it.pkg })

                for (clone in availableClones) {
                    if (cancelFlag.get() || fetchGen.get() != gen) return@Thread
                    val slotLabel = clone.pkg.removePrefix("com.roblox.")
                    PilotCore.log("[DELTA-KEY] Opening $slotLabel (${clone.username}) to grab Delta key link...")

                    SuShell.exec("logcat -c 2>/dev/null; am force-stop com.android.chrome >/dev/null 2>&1; am force-stop ${clone.pkg}; killall -9 ${clone.pkg} 2>/dev/null")
                    if (!sleepSafe(350L, gen)) return@Thread

                    Rejoiner.syncAppClonerBounds(clone.pkg, cleanFullRect)
                    setClipboard(appCtx, "")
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

                    var box = PilotCore.findOuterWindowBounds(clone.pkg) ?: cleanFullRect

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

                        if (!isPackageFocused(clone.pkg)) {
                            PilotCore.log("[DELTA-KEY] Clone lost focus — stopping taps to avoid ghost touches")
                            return@Thread
                        }

                        if (round % 4 == 0) {
                            box = PilotCore.findOuterWindowBounds(clone.pkg) ?: box
                            val xmlBtn = findReceiveKeyXmlButton(box)
                            if (xmlBtn != null && isPackageFocused(clone.pkg)) {
                                SuShell.exec("input tap ${xmlBtn.first} ${xmlBtn.second}")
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
                        val contentH = (box.bottom - contentTop).coerceAtLeast(240)
                        val (rx, ry) = relPoints[round % relPoints.size]
                        round++

                        val tx = (box.left + (contentW * rx).toInt()).coerceIn(box.left + 12, box.right - 12)
                        val ty = (contentTop + (contentH * ry).toInt()).coerceIn(contentTop + 12, box.bottom - 12)
                        if (!isPackageFocused(clone.pkg)) {
                            PilotCore.log("[DELTA-KEY] Clone lost focus — aborting tap")
                            return@Thread
                        }
                        SuShell.exec("input tap $tx $ty")

                        val waitEnd = System.currentTimeMillis() + 1_050L
                        while (System.currentTimeMillis() < waitEnd) {
                            val caught = checkCaughtPortalUrl(appCtx, acceptAnyNonRobloxClip = true)
                            if (caught.isNotEmpty()) {
                                SuShell.exec("am force-stop com.android.chrome >/dev/null 2>&1")
                                lastSentUrl = ""
                                notifyDeltaLinkOnce(appCtx, caught, "${clone.username} [$slotLabel]")
                                return@Thread
                            }
                            if (!sleepSafe(350L, gen)) return@Thread
                        }
                    }
                }

                if (isDeltaPortalUrl(savedUrl)) {
                    PilotCore.sendDeltaKeyWebhook(appCtx, savedUrl, "Saved Link Fallback")
                } else {
                    PilotCore.log("[DELTA-KEY] Could not capture Delta key link (Delta may already have a valid key)")
                }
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

    /**
     * Activates a staff-provided Delta key inside a Roblox Delta clone (clipboard + input + Continue),
     * then restarts all logged-in clones via Rejoiner.
     */
    fun activateDeltaKeyAndRestartClones(ctx: Context, rawKey: String): Pair<Boolean, String> {
        val appCtx = ctx.applicationContext
        val cleanKey = rawKey.trim().replace("\"", "").replace("'", "").replace(" ", "")
        if (cleanKey.length < 8) {
            return false to "Invalid Delta key (must be at least 8 characters)."
        }

        cancel()
        fetching.set(true)
        try {
            ensureClipboardAccess(appCtx)
            setClipboard(appCtx, cleanKey)
            PilotCore.log("[DELTA-ACTIVATE] Staff submitted Delta key -> activating on device...")

            val clones = Rejoiner.discoverClones()
                .sortedBy { it.pkg }
                .filter { !it.paused && Rejoiner.hasLoggedInAccount(appCtx, it.pkg) }
            val targetClone = clones.firstOrNull()
                ?: return false to "No logged-in Roblox clone found on this device to activate Delta key."

            val (rawW, rawH) = PilotCore.getDisplaySize(appCtx)
            val fullW = max(rawW, rawH)
            val fullH = min(rawW, rawH)
            val (_, headerH, statusBarH) = Rejoiner.getFloatingMetrics(appCtx)
            val cleanFullRect = Rect(4, max(statusBarH, 24) + headerH + 2, fullW - 4, fullH - 6)

            Rejoiner.restoreNativeWindowingDefaults()
            val isRunning = SuShell.exec("pidof ${targetClone.pkg} 2>/dev/null").isNotBlank()
            if (!isRunning) {
                Rejoiner.syncAppClonerBounds(targetClone.pkg, cleanFullRect)
                SuShell.exec(
                    "(am start --windowingMode 1 -p ${targetClone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1 || " +
                        "am start -p ${targetClone.pkg} -a android.intent.action.VIEW -d 'roblox://placeId=$BASEPLATE_PLACE_ID' >/dev/null 2>&1)"
                )
                runCatching { Thread.sleep(13_000L) }
            }

            val box = PilotCore.findOuterWindowBounds(targetClone.pkg) ?: cleanFullRect
            val contentTop = box.top
            val contentW = box.width().coerceAtLeast(280)
            val contentH = (box.bottom - contentTop).coerceAtLeast(240)

            // 1. Focus the Delta "Enter key" text box (XML EditText or calibrated right-docked Welcome Back panel)
            val xmlInput = findXmlNodeCenter(box) { cls, txt, desc ->
                cls.contains("edittext") || txt.contains("enter key") || desc.contains("enter key")
            }
            val inputTargets = if (xmlInput != null) {
                listOf(xmlInput)
            } else {
                listOf(
                    (box.left + (contentW * 0.835f).toInt()) to (contentTop + (contentH * 0.40f).toInt()),
                    (box.left + (contentW * 0.835f).toInt()) to (contentTop + (contentH * 0.37f).toInt()),
                    (box.left + (contentW * 0.835f).toInt()) to (contentTop + (contentH * 0.43f).toInt()),
                    (box.left + (contentW * 0.48f).toInt()) to (contentTop + (contentH * 0.48f).toInt())
                )
            }

            val safeShellKey = cleanKey.replace(Regex("[^A-Za-z0-9_\\-.:=]"), "")
            for ((ix, iy) in inputTargets) {
                if (!isPackageFocused(targetClone.pkg)) break
                SuShell.exec(
                    "input tap $ix $iy; sleep 0.35; " +
                    "input keyevent 123; input keyevent --longpress 67; sleep 0.15; " +
                    "input text '$safeShellKey'; sleep 0.25; " +
                    "input keyevent 66"
                )
                runCatching { Thread.sleep(450L) }
            }

            // 2. Tap Continue / Verify / Check Key button (right-docked Welcome Back panel first)
            val xmlContinue = findXmlNodeCenter(box) { _, txt, desc ->
                listOf(txt, desc).any {
                    it.contains("continue") || it.contains("verify") || it.contains("check key") || it.contains("activate")
                }
            }
            val continueTargets = if (xmlContinue != null) {
                listOf(xmlContinue)
            } else {
                listOf(
                    (box.left + (contentW * 0.835f).toInt()) to (contentTop + (contentH * 0.51f).toInt()),
                    (box.left + (contentW * 0.835f).toInt()) to (contentTop + (contentH * 0.48f).toInt()),
                    (box.left + (contentW * 0.835f).toInt()) to (contentTop + (contentH * 0.54f).toInt()),
                    (box.left + (contentW * 0.58f).toInt()) to (contentTop + (contentH * 0.66f).toInt())
                )
            }
            for ((cx, cy) in continueTargets) {
                if (!isPackageFocused(targetClone.pkg)) break
                SuShell.exec("input tap $cx $cy")
                runCatching { Thread.sleep(550L) }
            }

            // Wait for Delta to bind key to device HWID, then restart all clones
            runCatching { Thread.sleep(5_500L) }
        } finally {
            fetching.set(false)
        }

        val cfg = Rejoiner.loadConfig(appCtx)
        Rejoiner.saveConfig(appCtx, cfg.copy(deltaPlatoUrl = ""))
        PilotCore.log("[DELTA-ACTIVATE] Key submitted -> restarting all logged-in clones...")
        Rejoiner.killAllAndStaggeredRejoin(appCtx, "Delta key activated by staff")
        return true to "Delta key entered & activated on **${PilotCore.getCloud(appCtx)}** — restarting all logged-in clones now!"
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
