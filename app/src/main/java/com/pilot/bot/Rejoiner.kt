package com.pilot.bot

import android.content.Context
import android.graphics.Rect
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

data class FamousGame(val name: String, val placeId: String)

data class CloneSlot(
    val pkg: String,
    @Volatile var username: String = "",
    @Volatile var userId: Long = 0L,
    @Volatile var status: String = "EMPTY",
    @Volatile var placeId: String = "",
    @Volatile var jobId: String = "",
    @Volatile var gameState: String = "Logged Out",
    @Volatile var fps: Int = 0,
    @Volatile var pingMs: Int = 0,
    @Volatile var memMb: Int = 0,
    @Volatile var lastPingMs: Long = 0L,
    @Volatile var lastLaunchMs: Long = 0L,
    @Volatile var lastPresenceCheckMs: Long = 0L,
    @Volatile var launchPending: Boolean = false,
    @Volatile var launchPendingSinceMs: Long = 0L,
    @Volatile var reportedOnline: Boolean = false,
    @Volatile var teleportGraceUntilMs: Long = 0L,
    @Volatile var cooldownUntilMs: Long = 0L,
    @Volatile var lastKickReason: String = "",
    @Volatile var lastDisconnectAlertMs: Long = 0L,
    @Volatile var paused: Boolean = false,
    @Volatile var lastCpuTicks: Long = -1L,
    @Volatile var frozenTicks: Int = 0,
    @Volatile var notInGameChecks: Int = 0,
    @Volatile var zeroFpsPings: Int = 0,
    @Volatile var targetBounds: Rect? = null
)

data class RejoinConfig(
    val enabled: Boolean = false,
    val autoStartOnBoot: Boolean = true,
    val targetPlaceId: String = "8304191830",
    val privateServerLinks: String = "",
    val fpsOptimization: Boolean = true,
    val render3dOff: Boolean = false,
    val nousigiKeyPath: String = "",
    val autoGetDeltaKey: Boolean = false,
    val deltaPlatoUrl: String = "",
    val startupGraceSec: Int = 180,
    val pingTimeoutSec: Int = 150,
    val staggerDelaySec: Int = 3
)

object Rejoiner {
    val FAMOUS_GAMES = listOf(
        FamousGame("Anime Adventures", "8304191830"),
        FamousGame("Blox Fruits", "2753915549"),
        FamousGame("Anime Vanguards", "16146832113"),
        FamousGame("Fisch", "16732694052"),
        FamousGame("Pet Simulator 99", "8737899170"),
        FamousGame("Steal a Brainrot", "109983668079237"),
        FamousGame("Grow a Garden", "126884695634066"),
        FamousGame("Auto (Last Place ID)", ""),
        FamousGame("Custom Place ID / VIP", "CUSTOM")
    )

    val slots = ConcurrentHashMap<String, CloneSlot>()
    private val userIdCache = ConcurrentHashMap<String, Long>()
    private val cookieCheckCache = ConcurrentHashMap<String, Triple<String, String, Long>>()
    private val running = AtomicBoolean(false)
    private val pausedGlobal = AtomicBoolean(false)
    private val forceStopped = AtomicBoolean(false)
    private val launchingNow = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val launchGeneration = AtomicLong(0L)
    private val launchExec = Executors.newSingleThreadExecutor()
    private var watchdogThread: Thread? = null

    @Volatile private var cachedPackageList: List<String> = emptyList()
    @Volatile private var lastPkgScanMs: Long = 0L

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    @Volatile private var vipIndex = 0
    @Volatile private var screenshot3dHoldUntilMs = 0L
    @Volatile var pendingLuaCaptureUser: String = ""
    @Volatile private var luaCaptureLatch: CountDownLatch? = null
    @Volatile private var luaCaptureTargetUser: String = ""
    @Volatile private var luaCaptureResultCid: String = ""

    @Volatile var lastAnyBridgePingMs: Long = 0L
    @Volatile var lastPingUser: String = ""
    @Volatile var lastPingPlaceId: String = ""

    fun isRunning(): Boolean = running.get()
    fun isPaused(): Boolean = pausedGlobal.get()
    fun isLaunching(): Boolean = launchingNow.get()

    fun setPaused(paused: Boolean) {
        pausedGlobal.set(paused)
        PilotCore.log(if (paused) "[REJOINER] Paused — watchdog & launches suspended" else "[REJOINER] Resumed")
    }

    fun loadConfig(ctx: Context): RejoinConfig {
        val p = PilotCore.prefs(ctx)
        val flagArmed = PilotCore.isRejoinArmedOnDisk()
        return RejoinConfig(
            enabled = p.getBoolean("rj_enabled", false) || flagArmed,
            autoStartOnBoot = p.getBoolean("rj_boot", true),
            targetPlaceId = p.getString("rj_place", "8304191830").orEmpty(),
            privateServerLinks = p.getString("rj_vip", "").orEmpty(),
            fpsOptimization = p.getBoolean("rj_fps", true),
            render3dOff = p.getBoolean("rj_3doff", false),
            nousigiKeyPath = p.getString("rj_nousigi_key_path", "").orEmpty(),
            autoGetDeltaKey = p.getBoolean("rj_auto_delta", false),
            deltaPlatoUrl = p.getString("rj_delta_url", "").orEmpty(),
            startupGraceSec = p.getInt("rj_startup_grace", 180).coerceIn(150, 360),
            pingTimeoutSec = p.getInt("rj_ping_timeout", 150).coerceIn(120, 360),
            staggerDelaySec = p.getInt("rj_stagger_sec", 3).coerceIn(2, 10)
        )
    }

    fun saveConfig(ctx: Context, cfg: RejoinConfig) {
        PilotCore.setRejoinArmedOnDisk(cfg.enabled)
        PilotCore.prefs(ctx).edit()
            .putBoolean("rj_enabled", cfg.enabled)
            .putBoolean("rj_boot", cfg.autoStartOnBoot)
            .putString("rj_place", cfg.targetPlaceId.trim())
            .putString("rj_vip", cfg.privateServerLinks.trim())
            .putBoolean("rj_fps", cfg.fpsOptimization)
            .putBoolean("rj_3doff", cfg.render3dOff)
            .putString("rj_nousigi_key_path", cfg.nousigiKeyPath.trim())
            .putBoolean("rj_auto_delta", cfg.autoGetDeltaKey)
            .putString("rj_delta_url", cfg.deltaPlatoUrl.trim())
            .putInt("rj_startup_grace", cfg.startupGraceSec)
            .putInt("rj_ping_timeout", cfg.pingTimeoutSec)
            .putInt("rj_stagger_sec", cfg.staggerDelaySec)
            .apply()
        PilotCore.runOffMain { deployBridgeLua(ctx, cfg) }
    }

    fun isBotActive(gen: Long? = null): Boolean {
        if (forceStopped.get() || !PilotCore.isRunning) return false
        if (gen != null && gen != sessionGeneration.get()) return false
        return true
    }

    private fun sleepWhileActive(ms: Long, gen: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (!isBotActive(gen)) return false
            val step = (end - System.currentTimeMillis()).coerceIn(1L, 250L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return isBotActive(gen)
    }

    private fun sleepWhileLaunchActive(ms: Long, expectedLaunchGen: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (forceStopped.get() || launchGeneration.get() != expectedLaunchGen) return false
            val step = (end - System.currentTimeMillis()).coerceIn(1L, 150L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return !forceStopped.get() && launchGeneration.get() == expectedLaunchGen
    }

    fun discoverClones(forceRefresh: Boolean = false): List<CloneSlot> {
        val now = System.currentTimeMillis()
        val pkgs = if (!forceRefresh && cachedPackageList.isNotEmpty() && (now - lastPkgScanMs) < 45_000L) {
            cachedPackageList
        } else {
            val fresh = SuShell.execLines("pm list packages | grep 'com.roblox.clien' | sed 's/package://' | sort")
                .filter { it.startsWith("com.roblox.clien") }
            cachedPackageList = fresh
            lastPkgScanMs = now
            fresh
        }
        pkgs.forEach { pkg -> slots.putIfAbsent(pkg, CloneSlot(pkg)) }
        return pkgs.mapNotNull { slots[it] }
    }

    fun killAllRobloxInstances(): Int {
        val all = discoverClones(forceRefresh = true)
        if (all.isEmpty()) return 0
        SuShell.exec(all.joinToString("; ") { "am force-stop ${it.pkg}" })
        return all.size
    }

    fun syncAppClonerBounds(pkg: String, bounds: Rect?) {
        val r = bounds ?: run {
            val (rw, rh) = PilotCore.getDisplaySize()
            Rect(0, 0, max(rw, rh), min(rw, rh))
        }
        val prefFile = "/data/data/$pkg/shared_prefs/${pkg}_preferences.xml"
        val pyOrSh = """
            pref='$prefFile'
            mkdir -p "/data/data/$pkg/shared_prefs"
            if [ ! -f "${'$'}pref" ]; then
              printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n    <int name="free_form_window_left" value="${r.left}" />\n    <int name="free_form_window_top" value="${r.top}" />\n    <int name="free_form_window_right" value="${r.right}" />\n    <int name="free_form_window_bottom" value="${r.bottom}" />\n</map>\n' > "${'$'}pref"
            else
              sed -i -E '/name="free_form_window_(left|top|right|bottom)"/d' "${'$'}pref"
              sed -i -E 's#</map>#    <int name="free_form_window_left" value="${r.left}" />\n    <int name="free_form_window_top" value="${r.top}" />\n    <int name="free_form_window_right" value="${r.right}" />\n    <int name="free_form_window_bottom" value="${r.bottom}" />\n</map>#' "${'$'}pref"
            fi
            uid=${'$'}(stat -c '%u:%g' /data/data/$pkg 2>/dev/null)
            [ -n "${'$'}uid" ] && chown ${'$'}uid "${'$'}pref" 2>/dev/null
            chmod 660 "${'$'}pref" 2>/dev/null
        """.trimIndent()
        SuShell.exec(pyOrSh)
    }

    private fun computeSmartRects(count: Int, w: Int, h: Int): List<Rect> {
        if (count <= 0) return emptyList()
        val topOffset = 72
        val areaBottom = (h - 12).coerceAtLeast(topOffset + 240)
        return when (count) {
            1 -> {
                val left = (w * 0.06f).toInt()
                val right = (w * 0.94f).toInt()
                val bottom = (h * 0.84f).toInt().coerceAtLeast(280)
                listOf(Rect(left, topOffset, right, bottom))
            }
            2 -> {
                val halfW = w / 2
                val bottom = (h * 0.84f).toInt().coerceAtLeast(280)
                listOf(
                    Rect(4, topOffset, halfW - 2, bottom),
                    Rect(halfW + 2, topOffset, w - 4, bottom)
                )
            }
            3 -> {
                val halfW = w / 2
                val midY = topOffset + ((areaBottom - topOffset) / 2)
                val botLeft = (w * 0.22f).toInt()
                val botRight = (w * 0.78f).toInt()
                listOf(
                    Rect(4, topOffset, halfW - 2, midY - 2),
                    Rect(halfW + 2, topOffset, w - 4, midY - 2),
                    Rect(botLeft, midY + 2, botRight, areaBottom)
                )
            }
            4 -> {
                val halfW = w / 2
                val midY = topOffset + ((areaBottom - topOffset) / 2)
                listOf(
                    Rect(4, topOffset, halfW - 2, midY - 2),
                    Rect(halfW + 2, topOffset, w - 4, midY - 2),
                    Rect(4, midY + 2, halfW - 2, areaBottom),
                    Rect(halfW + 2, midY + 2, w - 4, areaBottom)
                )
            }
            else -> {
                val cols = if (count <= 6) 3 else 4
                val rows = (count + cols - 1) / cols
                val cellW = (w / cols).coerceAtLeast(200)
                val cellH = ((areaBottom - topOffset) / rows).coerceAtLeast(160)
                (0 until count).map { i ->
                    val r = i / cols
                    val c = i % cols
                    Rect(c * cellW + 2, topOffset + r * cellH + 2, (c + 1) * cellW - 2, topOffset + (r + 1) * cellH - 2)
                }
            }
        }
    }

    @Volatile private var freeformFlagsApplied = false

    private fun ensureAndroid10FreeformEnabled() {
        if (freeformFlagsApplied) return
        freeformFlagsApplied = true
        SuShell.exec(
            "settings put global enable_freeform_support 1 >/dev/null 2>&1; " +
                "settings put global force_resizable_activities 1 >/dev/null 2>&1"
        )
    }

    private fun findFreeformStackId(): Int? {
        val out = SuShell.exec("am stack list 2>/dev/null; cmd activity stack list 2>/dev/null")
        if (out.isBlank()) return null
        val idRx = Regex("""Stack\s+id=(\d+)""")
        var curStackId: Int? = null
        for (line in out.lines()) {
            val m = idRx.find(line)
            if (m != null) {
                curStackId = m.groupValues[1].toIntOrNull()
            }
            if (curStackId != null && (line.contains("freeform", true) || line.contains("windowingMode=5") || line.contains("mode=5"))) {
                return curStackId
            }
        }
        return null
    }

    private fun buildResizeShellCmd(taskId: Int, r: Rect, freeformStackId: Int? = null): String {
        val rectArgs = "${r.left} ${r.top} ${r.right} ${r.bottom}"
        val moveCmd = if (freeformStackId != null) {
            "(am stack move-task $taskId $freeformStackId true >/dev/null 2>&1 || true); sleep 0.1; "
        } else ""
        return "(am task resizeable $taskId 3 >/dev/null 2>&1 || am task resizeable $taskId 2 >/dev/null 2>&1 || true); " +
            moveCmd +
            "(cmd activity task set-windowing-mode $taskId 5 >/dev/null 2>&1 || " +
            "am task set-windowing-mode $taskId 5 >/dev/null 2>&1 || true); " +
            "(am task resize $taskId $rectArgs 2>&1 || cmd activity task resize $taskId $rectArgs 2>&1)"
    }

    private fun launchFreeformMainActivity(pkg: String) {
        SuShell.exec(
            "comp=\$(cmd package resolve-activity --brief '$pkg' 2>/dev/null | tail -n 1); " +
                "case \"\$comp\" in */*) am start --windowingMode 5 -n \"\$comp\" >/dev/null 2>&1 ;; " +
                "*) am start --windowingMode 5 -p '$pkg' -a android.intent.action.MAIN -c android.intent.category.LAUNCHER >/dev/null 2>&1 || monkey -p '$pkg' -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 ;; esac"
        )
    }

    private fun resizeTaskOrFixFullscreen(pkg: String, initialTaskId: Int, r: Rect): Int? {
        var tid: Int? = initialTaskId
        var out = SuShell.exec(buildResizeShellCmd(initialTaskId, r, freeformStackId = null)).trim()
        if (out.contains("resizeTask not allowed", true)) {
            val ffStackId = findFreeformStackId()
            if (ffStackId != null) {
                out = SuShell.exec(buildResizeShellCmd(initialTaskId, r, freeformStackId = ffStackId)).trim()
            }
        }
        if (out.contains("resizeTask not allowed", true)) {
            PilotCore.log("[ARRANGE] ${pkg.removePrefix("com.roblox.")} (#$initialTaskId) fullscreen-locked — reopening in freeform")
            syncAppClonerBounds(pkg, r)
            SuShell.exec("am force-stop $pkg >/dev/null 2>&1; sleep 0.35")
            launchFreeformMainActivity(pkg)
            runCatching { Thread.sleep(1200L) }
            tid = PilotCore.findTaskId(pkg)
            if (tid != null) {
                out = SuShell.exec(buildResizeShellCmd(tid, r, freeformStackId = null)).trim()
            }
        }
        if (out.contains("error", true) || out.contains("exception", true) || out.contains("unknown", true)) {
            PilotCore.log("[ARRANGE] ${pkg.removePrefix("com.roblox.")} (#$tid): ${out.take(110)}")
        }
        return tid
    }

    private fun applyBoundsToTaskShell(pkg: String, r: Rect): Boolean {
        ensureAndroid10FreeformEnabled()
        var taskId = PilotCore.findTaskId(pkg)
        if (taskId == null) {
            runCatching { Thread.sleep(450L) }
            taskId = PilotCore.findTaskId(pkg)
        }
        if (taskId == null) return false
        resizeTaskOrFixFullscreen(pkg, taskId, r)
        return true
    }

    fun arrangeSmartLayout(ctx: Context, ensureLaunched: Boolean = false): Int {
        ensureAndroid10FreeformEnabled()
        val (rawW, rawH) = PilotCore.getDisplaySize()
        val w = max(rawW, rawH)
        val h = min(rawW, rawH)

        // Read full package names from /proc/*/cmdline (ps -o NAME= truncates at 15 chars!)
        val runningPkgs = SuShell.exec(
            "for f in /proc/[0-9]*/cmdline; do p=\$(tr '\\0' '\\n' < \"\$f\" 2>/dev/null | head -n 1); case \"\$p\" in com.roblox.clien*) echo \"\$p\";; esac; done"
        ).lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        val activeClones = discoverClones()
            .filter { !it.paused && (hasLoggedInAccount(ctx, it.pkg, fastCheck = true) || it.pkg in runningPkgs) }
            .sortedBy { it.pkg }
        if (activeClones.isEmpty()) return 0

        val rects = computeSmartRects(activeClones.size, w, h)
        var resizedCount = 0
        activeClones.forEachIndexed { idx, slot ->
            val r = rects[idx]
            slot.targetBounds = r
            syncAppClonerBounds(slot.pkg, r)

            var taskId = PilotCore.findTaskId(slot.pkg)
            if (taskId == null && ensureLaunched) {
                launchFreeformMainActivity(slot.pkg)
                runCatching { Thread.sleep(900L) }
                taskId = PilotCore.findTaskId(slot.pkg)
            }

            if (taskId != null) {
                if (resizeTaskOrFixFullscreen(slot.pkg, taskId, r) != null) {
                    resizedCount++
                }
            } else {
                PilotCore.log("[ARRANGE] No taskId yet for ${slot.pkg.removePrefix("com.roblox.")}")
            }
        }
        PilotCore.log("[ARRANGE] Applied smart bounds to $resizedCount/${activeClones.size} clone(s) (${w}x${h})")
        return if (resizedCount > 0) resizedCount else activeClones.size
    }

    fun arrangeTopClones(ctx: Context): Int = arrangeSmartLayout(ctx, ensureLaunched = false)

    private fun resolveUserId(username: String): Long {
        if (username.isBlank()) return 0L
        userIdCache[username.lowercase()]?.let { return it }
        return runCatching {
            val payload = JSONObject()
                .put("usernames", JSONArray().put(username))
                .put("excludeBannedUsers", false)
                .toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://users.roblox.com/v1/usernames/users")
                .post(payload)
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use 0L
                val data = JSONObject(resp.body?.string().orEmpty()).optJSONArray("data")
                val id = data?.optJSONObject(0)?.optLong("id", 0L) ?: 0L
                if (id > 0L) userIdCache[username.lowercase()] = id
                id
            }
        }.getOrDefault(0L)
    }

    private fun checkRobloxPresence(slot: CloneSlot): Int {
        if (slot.username.isBlank()) return -1
        if (slot.userId <= 0L) slot.userId = resolveUserId(slot.username)
        if (slot.userId <= 0L) return -1

        val cookie = extractCookieWithWalFallback(slot.pkg)
        return runCatching {
            val payload = JSONObject()
                .put("userIds", JSONArray().put(slot.userId))
                .toString()
                .toRequestBody("application/json".toMediaType())
            val reqBuilder = Request.Builder()
                .url("https://presence.roblox.com/v1/presence/users")
                .post(payload)
            if (cookie.length >= 40) {
                reqBuilder.header("Cookie", ".ROBLOSECURITY=$cookie")
            }
            http.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use -1
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("userPresences")
                val obj = arr?.optJSONObject(0) ?: return@use -1
                val pType = obj.optInt("userPresenceType", -1)
                val place = obj.optLong("placeId", 0L)
                if (place > 0L) slot.placeId = place.toString()
                pType
            }
        }.getOrDefault(-1)
    }

    fun extractCookieWithWalFallback(pkg: String): String {
        return SessionVault.extractCookie(pkg)
    }

    fun readDiskAccount(pkg: String): Pair<String, Long> {
        val raw = SuShell.exec(
            "cat '/data/data/$pkg/files/appData/LocalStorage/appStorage.json' '/data/data/$pkg/files/LocalStorage/appStorage.json' 2>/dev/null; " +
            "grep -rnEI 'UserName|Username|DisplayName|UserId|userId' '/data/data/$pkg/shared_prefs/' 2>/dev/null | head -n 30"
        )
        val userRx = Regex("""(?:UserName|Username)["'>:\s]+([a-zA-Z0-9_]{3,20})""")
        val idRx = Regex("""(?:UserId|userId)["'>:\s]+(-?\d+)""")
        val user = userRx.find(raw)?.groupValues?.get(1).orEmpty()
        val uid = idRx.find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        return user to uid
    }

    fun forceRescanSlot(ctx: Context, pkg: String): CloneSlot {
        val slot = slots.getOrPut(pkg) { CloneSlot(pkg) }
        slot.status = "EMPTY"
        hasLoggedInAccount(ctx, pkg)
        return slot
    }

    private fun handleCloneLoggedOut(
        ctx: Context,
        slot: CloneSlot,
        knownUser: String,
        emptySlot: Boolean,
        reason: String
    ) {
        val wasLiveOrRunning = slot.status == "ACTIVE" || slot.reportedOnline || slot.memMb > 0 || slot.lastPingMs > 0L
        val pkg = slot.pkg
        cookieCheckCache.remove(pkg)

        if (emptySlot || knownUser.isBlank()) {
            slot.username = ""
            slot.status = "EMPTY"
            slot.gameState = "Empty"
        } else {
            slot.username = knownUser
            slot.status = "LOGGED_OUT"
            slot.gameState = "Logged Out"
        }
        slot.reportedOnline = false
        slot.launchPending = false
        slot.launchPendingSinceMs = 0L
        slot.teleportGraceUntilMs = 0L
        slot.lastPingMs = 0L
        slot.lastCpuTicks = -1L
        slot.frozenTicks = 0
        slot.notInGameChecks = 0
        slot.zeroFpsPings = 0
        slot.memMb = 0
        slot.fps = 0
        slot.pingMs = 0
        slot.lastKickReason = reason.take(160)

        // NEVER kill a clone unless Auto-Rejoiner is actively running (so users can freely open/log in manually when stopped)
        val canKillClone = isRunning() && loadConfig(ctx).enabled && !pausedGlobal.get() && !DeltaKeyWatcher.isFetching()
        val pidOut = if (canKillClone) SuShell.exec("pidof $pkg 2>/dev/null").trim() else ""
        if (canKillClone && (pidOut.isNotEmpty() || wasLiveOrRunning)) {
            SuShell.exec("am force-stop $pkg >/dev/null 2>&1; killall -9 $pkg 2>/dev/null")
            val label = knownUser.ifBlank { pkg.removePrefix("com.roblox.") }
            PilotCore.log("[LOGOUT] $label ($reason) — killed ${pkg.removePrefix("com.roblox.")} & removed from console")
            if (wasLiveOrRunning && knownUser.isNotBlank()) {
                val cl = PilotCore.getCloud(ctx)
                val shortPkg = pkg.removePrefix("com.roblox.")
                PilotCore.runOffMain {
                    PilotCore.onAlert?.invoke(
                        "🚪 Account Logged Out — $knownUser",
                        "**Device:** `$cl`\n**Account:** `$knownUser` (`$shortPkg`)\n**Reason:** $reason\n**Action:** Killed clone & removed from console panel (other clones untouched)."
                    )
                }
            }
        }

        // Refresh cachedScan immediately so Discord / UI reflect the removal right away
        PilotCore.cachedScan = slots.values.sortedBy { it.pkg }.map { s ->
            val st = when {
                s.status == "LOGGED_OUT" || s.status == "REVOKED" -> "LOGGED OUT"
                s.status == "EMPTY" || s.username.isBlank() -> "EMPTY"
                else -> "ACTIVE"
            }
            AccInfo(s.pkg, s.username.ifBlank { "Empty" }, st)
        }
        PilotCore.onSlotsChanged?.invoke()
    }

    fun hasLoggedInAccount(ctx: Context, pkg: String, fastCheck: Boolean = false): Boolean {
        val slot = slots.getOrPut(pkg) { CloneSlot(pkg) }
        val hp = ctx.applicationContext.getSharedPreferences("pilot_hist", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        val candidates = SessionVault.extractCookieCandidates(pkg)
        val cached = cookieCheckCache[pkg]
        var cookie = candidates.firstOrNull { cached != null && it == cached.first }
            ?: candidates.firstOrNull().orEmpty()
        val (diskUser, diskUid) = readDiskAccount(pkg)
        val histUser = hp.getString(pkg, "").orEmpty()
        val hasDiskSession = diskUser.isNotEmpty() && diskUid > 0L

        if (cookie.length >= 40 || hasDiskSession) {
            val cachedOk = cookie.length >= 40 && cached != null && cached.first == cookie && (now - cached.third) < 15_000L
            val skipNet = cookie.length < 40 || cachedOk || (fastCheck && cached != null && cached.first == cookie)

            var explicitRevoked = false
            var netUser: String? = null
            if (!skipNet && cookie.length >= 40) {
                var allRevoked = true
                for (cand in candidates) {
                    val outcome = SessionVault.validateCookieDetailed(cand)
                    when (outcome.status) {
                        SessionVault.CookieStatus.VALID -> {
                            cookie = cand
                            netUser = outcome.username
                            cookieCheckCache[pkg] = Triple(cand, outcome.username, now)
                            allRevoked = false
                            break
                        }
                        SessionVault.CookieStatus.NET_ERROR -> {
                            allRevoked = false
                            netUser = cached?.second
                            break
                        }
                        SessionVault.CookieStatus.REVOKED -> Unit
                    }
                }
                if (allRevoked) {
                    explicitRevoked = true
                }
            } else {
                netUser = cached?.second
            }

            if (explicitRevoked && !hasDiskSession) {
                SessionVault.deleteVault(ctx, pkg)
                val knownUser = diskUser.ifEmpty { slot.username }.ifEmpty { histUser }
                handleCloneLoggedOut(ctx, slot, knownUser, emptySlot = false, reason = "Session expired or logged out")
                return false
            }
            if (explicitRevoked && hasDiskSession) {
                // Cookie file on disk may be stale/unflushed while appStorage.json holds an active session; keep local identity
                cookieCheckCache.remove(pkg)
            }

            val resolvedUser = netUser?.takeIf { it.isNotEmpty() }
                ?: diskUser.ifEmpty { slot.username }.ifEmpty { histUser }

            if (resolvedUser.isNotEmpty()) {
                val prevStatus = slot.status
                slot.username = resolvedUser
                if (diskUid > 0L) slot.userId = diskUid
                if (!slot.paused) slot.status = "ACTIVE"
                if (slot.gameState == "Logged Out" || slot.gameState == "Empty") {
                    slot.gameState = "Ready"
                }
                if (hp.getString(pkg, null) != resolvedUser) {
                    hp.edit().putString(pkg, resolvedUser).apply()
                }
                if (prevStatus == "LOGGED_OUT" || prevStatus == "REVOKED" || prevStatus == "EMPTY") {
                    PilotCore.onSlotsChanged?.invoke()
                }
                if (cookie.length >= 40) {
                    SessionVault.snapshot(ctx, pkg, resolvedUser)
                }
                return true
            }
        } else {
            cookieCheckCache.remove(pkg)
        }

        // Only attempt Vault restore when Auto-Rejoiner is running or if no active UI login is in progress
        if (cookie.length < 40 && !hasDiskSession && isRunning() && !pausedGlobal.get() && !DeltaKeyWatcher.isFetching()) {
            val (res, restoredUser) = SessionVault.tryRestore(ctx, pkg)
            when (res) {
                SessionVault.RestoreResult.RESTORED -> {
                    slot.username = restoredUser
                    if (!slot.paused) slot.status = "ACTIVE"
                    if (slot.gameState == "Logged Out" || slot.gameState == "Empty") {
                        slot.gameState = "Ready"
                    }
                    PilotCore.onSlotsChanged?.invoke()
                    return true
                }
                SessionVault.RestoreResult.REVOKED -> {
                    val knownUser = histUser.ifEmpty { diskUser }.ifEmpty { slot.username }
                    handleCloneLoggedOut(ctx, slot, knownUser, emptySlot = false, reason = "Session logged out / revoked")
                    return false
                }
                SessionVault.RestoreResult.NO_BACKUP -> Unit
            }
        }

        val knownUser = histUser.ifEmpty { diskUser }.ifEmpty { slot.username }
        handleCloneLoggedOut(ctx, slot, knownUser, emptySlot = knownUser.isEmpty(), reason = "Logged out (no active session)")
        return false
    }

    fun pickBestTestClone(ctx: Context): CloneSlot? {
        PilotCore.scanRbx(ctx)
        val all = discoverClones().sortedBy { it.pkg }
        val eligible = all.filter { !it.paused && hasLoggedInAccount(ctx, it.pkg) }
        return eligible.firstOrNull { it.status == "ACTIVE" } ?: eligible.firstOrNull()
    }

    fun launchSingleCloneToPlace(ctx: Context, pkg: String, placeId: String): Boolean {
        if (!hasLoggedInAccount(ctx, pkg)) {
            PilotCore.log("[REJOINER] Blocked launch of $pkg (Logged Out / Empty)")
            return false
        }
        deployBridgeLua(ctx, loadConfig(ctx))
        val uri = "roblox://placeId=$placeId"
        SuShell.exec("am force-stop $pkg; sleep 0.3; am start -p $pkg -a android.intent.action.VIEW -d '$uri' >/dev/null 2>&1")
        slots[pkg]?.apply {
            lastLaunchMs = System.currentTimeMillis()
            lastPingMs = 0L
            launchPending = false
            reportedOnline = false
        }
        return true
    }

    fun onBridgePing(
        ctx: Context,
        user: String,
        placeId: String,
        fps: Int,
        pingMs: Int = 0,
        memMb: Int = 0,
        jobId: String = "",
        state: String = ""
    ): String {
        val now = System.currentTimeMillis()
        lastAnyBridgePingMs = now
        lastPingUser = user
        lastPingPlaceId = placeId

        val matched = slots.values.firstOrNull { it.username.equals(user, ignoreCase = true) }
            ?: slots.values.firstOrNull { it.username.isBlank() }
        if (matched != null) {
            val prevPlace = matched.placeId
            matched.username = user
            if (placeId.isNotBlank() && placeId != "0") {
                if (prevPlace.isNotBlank() && prevPlace != "0" && prevPlace != placeId) {
                    matched.teleportGraceUntilMs = max(matched.teleportGraceUntilMs, now + 90_000L)
                    PilotCore.log("[REJOINER] $user changed place ($prevPlace -> $placeId) — extended load grace")
                }
                matched.placeId = placeId
            }
            if (jobId.isNotBlank()) matched.jobId = jobId
            if (state.isNotBlank()) matched.gameState = state
            if (fps > 0) {
                matched.fps = fps
                matched.zeroFpsPings = 0
                matched.lastKickReason = ""
            } else {
                matched.fps = 0
                matched.zeroFpsPings++
            }
            if (pingMs > 0) matched.pingMs = pingMs
            if (memMb > 0) matched.memMb = memMb
            matched.lastPingMs = now
            matched.launchPending = false
            matched.launchPendingSinceMs = 0L
            matched.notInGameChecks = 0
            matched.frozenTicks = 0
            if (!matched.paused) matched.status = "ACTIVE"
            if (!matched.reportedOnline) {
                matched.reportedOnline = true
                PilotCore.log("Online Account - $user (Bridge)")
            }
        }

        val cfg = loadConfig(ctx)
        val want3dOff = cfg.render3dOff && now > screenshot3dHoldUntilMs
        val wantCapture = pendingLuaCaptureUser.isNotEmpty() && pendingLuaCaptureUser.equals(user, ignoreCase = true)
        if (wantCapture) pendingLuaCaptureUser = ""
        return """{"ok":true,"fpsOpt":${cfg.fpsOptimization},"render3dOff":$want3dOff,"capture":$wantCapture}"""
    }

    fun onBridgeTeleport(user: String) {
        val slot = slots.values.firstOrNull { it.username.equals(user, ignoreCase = true) } ?: return
        slot.teleportGraceUntilMs = System.currentTimeMillis() + 180_000L
        slot.lastCpuTicks = -1L
        slot.frozenTicks = 0
        slot.zeroFpsPings = 0
        slot.notInGameChecks = 0
        slot.gameState = "Teleporting"
        PilotCore.log("[REJOINER] $user teleporting to another place — 180s grace active")
    }

    fun hold3dRenderForScreenshot(ms: Long = 8000L) {
        screenshot3dHoldUntilMs = max(screenshot3dHoldUntilMs, System.currentTimeMillis() + ms)
    }

    fun requestLuaNativeCapture(username: String) {
        hold3dRenderForScreenshot(10_000L)
        val clean = username.trim()
        luaCaptureTargetUser = clean
        luaCaptureResultCid = ""
        luaCaptureLatch = CountDownLatch(1)
        pendingLuaCaptureUser = clean
    }

    fun onLuaCaptureDone(username: String, cid: String) {
        val cleanUser = username.trim()
        if (luaCaptureTargetUser.isEmpty() || luaCaptureTargetUser.equals(cleanUser, ignoreCase = true)) {
            luaCaptureResultCid = cid.trim()
            luaCaptureLatch?.countDown()
        }
    }

    fun awaitLuaCaptureDone(timeoutMs: Long = 5500L): Pair<Boolean, String> {
        val latch = luaCaptureLatch ?: return false to ""
        val done = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!done) {
            pendingLuaCaptureUser = ""
        }
        val cid = luaCaptureResultCid
        luaCaptureLatch = null
        return done to cid
    }

    private fun mapErrorCodeMeaning(code: String): String = when (code.trim()) {
        "256" -> "Error Code 256 — Lost connection due to unknown network error"
        "267" -> "Error Code 267 — Kicked from experience / game script"
        "268" -> "Error Code 268 — Kicked for unexpected client behavior (10m cooldown)"
        "273" -> "Error Code 273 — Same account launched from another device"
        "277" -> "Error Code 277 — Lost connection to Roblox game server"
        "279" -> "Error Code 279 — Failed to connect to game server (timeout / ID=17)"
        "280" -> "Error Code 280 — Roblox client version is out of date"
        "292" -> "Error Code 292 — Low memory disconnect on device"
        "524" -> "Error Code 524 — Not authorized to join this experience (VIP / Private server permission)"
        "529" -> "Error Code 529 — Roblox service unavailable / server error"
        "772" -> "Error Code 772 — Failed to join experience (server full or closed)"
        "773" -> "Error Code 773 — Teleport failed / restricted place"
        else -> ""
    }

    private fun describeDisconnectReason(code: String, msg: String = "", fallback: String = ""): String {
        val cleanCode = code.trim()
        val cleanMsg = msg.replace(Regex("""\s+"""), " ").trim()
        val known = mapErrorCodeMeaning(cleanCode)
        return when {
            known.isNotEmpty() && cleanMsg.isNotEmpty() -> "$known\nDetails: `$cleanMsg`"
            known.isNotEmpty() -> known
            cleanCode.isNotEmpty() && cleanMsg.isNotEmpty() -> "Error Code $cleanCode — $cleanMsg"
            cleanCode.isNotEmpty() -> "Disconnected (Code $cleanCode)"
            cleanMsg.isNotEmpty() -> cleanMsg
            fallback.isNotEmpty() -> fallback
            else -> "Unexpected disconnect / session ended"
        }
    }

    /**
     * Checks recent Android logcat / Roblox prompt errors for codes (e.g. Join Error 524, 256, 773)
     * when Lua bridge wasn't able to report a disconnect directly.
     */
    private fun detectOnScreenErrorForSlot(pkg: String): Pair<String, String>? {
        val out = SuShell.exec(
            "logcat -d -t 220 2>/dev/null | grep -iE 'Error Code:|ErrorCode|TeleportInitFailed|Join Error|Disconnected' | tail -n 12"
        )
        if (out.isBlank()) return null
        val errCodeRx = Regex("""(?:Error\s*Code|ErrorCode)[:=\s]+(\d{3,4})""", RegexOption.IGNORE_CASE)
        val hits = errCodeRx.findAll(out).toList()
        val code = hits.lastOrNull()?.groupValues?.get(1).orEmpty()
        if (code.isNotEmpty() && code != "0") {
            val line = out.lines().lastOrNull { it.contains(code) }.orEmpty().take(160)
            return code to line
        }
        return null
    }

    private fun notifyDisconnectAlert(ctx: Context, slot: CloneSlot, reasonText: String, actionTaken: String) {
        val now = System.currentTimeMillis()
        if ((now - slot.lastDisconnectAlertMs) < 20_000L) return
        slot.lastDisconnectAlertMs = now
        val user = slot.username.ifBlank { slot.pkg.removePrefix("com.roblox.") }
        val shortPkg = slot.pkg.removePrefix("com.roblox.")
        val cl = PilotCore.getCloud(ctx)
        val placeStr = slot.placeId.ifBlank { "Auto" }
        val body = "**Device:** `$cl`\n" +
            "**Account:** `$user` (`$shortPkg`)\n" +
            "**Reason:** $reasonText\n" +
            "**Place ID:** `$placeStr`\n" +
            "**Action:** $actionTaken"
        PilotCore.runOffMain {
            PilotCore.onAlert?.invoke("⚠️ Account Disconnected — $user", body)
        }
    }

    fun onBridgeKick(ctx: Context, user: String, code: String, msg: String) {
        val cleanCode = code.trim()
        val cleanMsg = msg.trim()
        // Ignore bogus empty/code-0 resets fired during Roblox place teleports
        if ((cleanCode.isBlank() || cleanCode == "0" || cleanCode.equals("PROMPT", true)) && cleanMsg.isBlank()) {
            return
        }
        val slot = slots.values.firstOrNull { it.username.equals(user, ignoreCase = true) } ?: return
        if (System.currentTimeMillis() < slot.teleportGraceUntilMs && cleanCode.equals("PROMPT", true)) {
            PilotCore.log("[REJOINER] Ignored transient prompt for $user during teleport grace ($cleanMsg)")
            return
        }

        val detailedReason = describeDisconnectReason(cleanCode, cleanMsg)
        slot.lastKickReason = if (cleanCode.isNotEmpty()) "Code $cleanCode: ${cleanMsg.ifBlank { mapErrorCodeMeaning(cleanCode) }}".take(160) else cleanMsg.take(160)
        slot.gameState = "Disconnected ($cleanCode)"
        slot.reportedOnline = false
        slot.teleportGraceUntilMs = 0L
        slot.lastPingMs = 0L
        PilotCore.log("[REJOINER] $user disconnected ($cleanCode): $cleanMsg")

        if (!isBotActive() || !running.get() || pausedGlobal.get() || DeltaKeyWatcher.isFetching()) return
        if (slot.launchPending) return

        when {
            cleanCode == "273" || cleanMsg.contains("same account", true) -> {
                slot.paused = true
                slot.status = "PAUSED"
                savePausedState(ctx)
                notifyDisconnectAlert(ctx, slot, detailedReason, "Paused slot (same account on another device). Use `/resume`.")
            }
            cleanCode == "268" -> {
                slot.cooldownUntilMs = System.currentTimeMillis() + 600_000L
                slot.status = "COOLDOWN"
                SuShell.exec("am force-stop ${slot.pkg} && rm -rf /data/data/${slot.pkg}/cache/* 2>/dev/null")
                notifyDisconnectAlert(ctx, slot, detailedReason, "Paused slot for 10m cooldown + cleared cache.")
            }
            else -> {
                slot.status = "OFFLINE"
                val shouldClearCache = cleanCode in setOf("256", "277", "279", "524", "772", "773", "PROMPT")
                notifyDisconnectAlert(ctx, slot, detailedReason, "Auto-rejoining clone${if (shouldClearCache) " (cache cleared)" else ""}")
                queueStaggeredLaunch(ctx, slot, "Disconnected ($cleanCode)", clearCache = shouldClearCache)
            }
        }
    }

    private fun savePausedState(ctx: Context) {
        val pausedPkgs = slots.values.filter { it.paused }.joinToString(",") { it.pkg }
        PilotCore.prefs(ctx).edit().putString("rj_paused_pkgs", pausedPkgs).apply()
    }

    private fun restorePausedState(ctx: Context) {
        val saved = PilotCore.prefs(ctx).getString("rj_paused_pkgs", "").orEmpty()
        if (saved.isBlank()) return
        saved.split(",").filter { it.isNotBlank() }.forEach { pkg ->
            slots.getOrPut(pkg) { CloneSlot(pkg) }.apply {
                paused = true
                status = "PAUSED"
            }
        }
    }

    fun setSlotPaused(ctx: Context, userOrPkg: String, paused: Boolean): CloneSlot? {
        val s = slots.values.firstOrNull {
            it.username.equals(userOrPkg, true) || it.pkg.equals(userOrPkg, true)
        } ?: return null
        s.paused = paused
        s.cooldownUntilMs = 0L
        s.status = if (paused) "PAUSED" else "ACTIVE"
        savePausedState(ctx)
        return s
    }

    fun start(ctx: Context) {
        DeltaKeyWatcher.attach(ctx)
        if (!PilotCore.isRunning) {
            PilotCore.log("[REJOINER] Blocked — start Discord Bot first")
            return
        }
        val cfg = loadConfig(ctx)
        if (!cfg.enabled) {
            PilotCore.log("[REJOINER] Disabled in CONFIG")
            return
        }
        forceStopped.set(false)
        pausedGlobal.set(false)
        val gen = sessionGeneration.incrementAndGet()
        if (!running.compareAndSet(false, true)) return

        PilotCore.clearLogs()

        watchdogThread = Thread {
            PilotCore.log("[REJOINER] Preparing bridge & verifying clone sessions...")
            runCatching { deployBridgeLua(ctx, cfg) }
            runCatching { restorePausedState(ctx) }
            runCatching { killAllAndStaggeredRejoin(ctx, reason = "Auto-Rejoiner started", alreadyDeployedLua = true) }

            var tickCount = 0
            while (running.get() && isBotActive(gen)) {
                if (!sleepWhileActive(4_000L, gen)) break
                if (!pausedGlobal.get() && !DeltaKeyWatcher.isFetching()) {
                    runCatching { tickWatchdog(ctx, gen, tickCount++) }
                }
            }
            PilotCore.log("[REJOINER] Stopped")
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        forceStopped.set(true)
        pausedGlobal.set(false)
        sessionGeneration.incrementAndGet()
        launchGeneration.incrementAndGet()
        running.set(false)
        DeltaKeyWatcher.cancel()
        watchdogThread?.interrupt()
        watchdogThread = null
        slots.values.forEach {
            it.launchPending = false
            it.reportedOnline = false
            it.fps = 0
            it.pingMs = 0
            it.memMb = 0
        }
        PilotCore.log("[REJOINER] Hard-stopped")
    }

    private fun tickWatchdog(ctx: Context, gen: Long, tickCount: Int) {
        if (!isBotActive(gen) || pausedGlobal.get() || DeltaKeyWatcher.isFetching()) return
        if (tickCount % 5 == 0) {
            runCatching { DeltaKeyWatcher.checkLogcatForDeltaLink(ctx) }
        }

        val cfg = loadConfig(ctx)
        if (!cfg.enabled) return
        val list = discoverClones(forceRefresh = (tickCount % 12 == 0))
        val now = System.currentTimeMillis()

        val procDump = SuShell.exec(
            "echo '===PROC==='; for f in /proc/[0-9]*/cmdline; do " +
            "pkg=\$(tr '\\0' '\\n' < \"\$f\" 2>/dev/null | head -n 1); " +
            "case \"\$pkg\" in com.roblox.clien*) " +
            "dir=\${f%/cmdline}; " +
            "rss=\$(awk '/VmRSS:/ {print int(\$2/1024)}' \"\$dir/status\" 2>/dev/null); " +
            "cpu=\$(awk -F')' '{split(\$2,a,\" \"); print int(a[12]+a[13])}' \"\$dir/stat\" 2>/dev/null); " +
            "echo \"\$pkg:\${rss:-0}:\${cpu:-0}\";; esac; done; echo '===END==='"
        )
        if (!procDump.contains("===PROC===") || !procDump.contains("===END===")) return

        val procPart = procDump.substringAfter("===PROC===", "").substringBefore("===END===")
        val liveMemMap = HashMap<String, Int>()
        val liveCpuMap = HashMap<String, Long>()
        for (line in procPart.lines()) {
            val parts = line.split(':')
            if (parts.size >= 2) {
                val p = parts[0].trim()
                val mb = parts[1].trim().toIntOrNull() ?: 0
                val cpu = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: 0L
                if (p.isNotEmpty()) {
                    val prevMem = liveMemMap[p] ?: 0
                    if (mb > prevMem) liveMemMap[p] = mb
                    liveCpuMap[p] = (liveCpuMap[p] ?: 0L) + cpu
                }
            }
        }

        val startupGraceMs = cfg.startupGraceSec.coerceIn(150, 360) * 1000L
        val pingTimeoutMs = cfg.pingTimeoutSec.coerceIn(120, 360) * 1000L

        for (slot in list) {
            if (!isBotActive(gen) || pausedGlobal.get() || DeltaKeyWatcher.isFetching()) return

            if (slot.paused) {
                slot.status = "PAUSED"
                continue
            }
            if (slot.cooldownUntilMs > now) {
                slot.status = "COOLDOWN"
                continue
            }

            if (slot.username.isBlank() || slot.status == "EMPTY" || slot.status == "LOGGED_OUT" || slot.status == "REVOKED") {
                if (hasLoggedInAccount(ctx, slot.pkg, fastCheck = false)) {
                    PilotCore.log("[REJOINER] Detected active session for ${slot.username} (${slot.pkg.removePrefix("com.roblox.")}) -> launching")
                    queueStaggeredLaunch(ctx, slot, "Session detected", gen)
                } else {
                    slot.memMb = 0
                    slot.fps = 0
                    slot.pingMs = 0
                }
                continue
            }

            if (slot.launchPending) {
                if (slot.launchPendingSinceMs > 0L && (now - slot.launchPendingSinceMs) > 45_000L) {
                    PilotCore.log("[REJOINER] Cleared stuck launchPending for ${slot.username}")
                    slot.launchPending = false
                    slot.launchPendingSinceMs = 0L
                } else {
                    continue
                }
            }

            val sinceLaunch = now - slot.lastLaunchMs
            val hasProcess = liveMemMap.containsKey(slot.pkg)

            if (hasProcess) {
                val rss = liveMemMap[slot.pkg] ?: 0
                if (rss > 0) slot.memMb = rss
                val cpu = liveCpuMap[slot.pkg] ?: 0L
                val cpuDelta = if (slot.lastCpuTicks >= 0L && cpu >= slot.lastCpuTicks) cpu - slot.lastCpuTicks else -1L
                slot.lastCpuTicks = cpu
                if (cpuDelta in 0L..1L) {
                    slot.frozenTicks++
                } else if (cpuDelta > 1L) {
                    slot.frozenTicks = 0
                }
            } else {
                slot.memMb = 0
                slot.lastCpuTicks = -1L
                slot.frozenTicks = 0
            }

            if (sinceLaunch < 25_000L) continue

            if (!hasProcess) {
                val detected = detectOnScreenErrorForSlot(slot.pkg)
                val reasonDesc = if (detected != null) {
                    describeDisconnectReason(detected.first, detected.second)
                } else {
                    "Roblox app closed or crashed (process exited)"
                }
                slot.status = "OFFLINE"
                slot.gameState = "Closed"
                slot.lastKickReason = reasonDesc.take(160)
                slot.reportedOnline = false
                PilotCore.log("[REJOINER] ${slot.username} closed ($reasonDesc) -> rejoining")
                notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone")
                queueStaggeredLaunch(ctx, slot, "Closed", gen)
                continue
            }

            if (now < slot.teleportGraceUntilMs) continue

            val hasFreshPing = slot.lastPingMs > 0L && (now - slot.lastPingMs) < pingTimeoutMs
            if (hasFreshPing) {
                // Only suspect 0-FPS freeze after ~90s of 0 FPS when 3D render isn't disabled, and confirm server isn't In-Game
                if (!cfg.render3dOff && slot.zeroFpsPings >= 45) {
                    val presence = checkRobloxPresence(slot)
                    slot.lastPresenceCheckMs = now
                    if (presence == 2) {
                        slot.zeroFpsPings = 0
                    } else if (presence == 0 || presence == 1) {
                        val detected = detectOnScreenErrorForSlot(slot.pkg)
                        val reasonDesc = if (detected != null) describeDisconnectReason(detected.first, detected.second)
                        else "Render frozen (0 FPS for 90s+ · Roblox presence=$presence)"
                        slot.status = "OFFLINE"
                        slot.gameState = "Frozen (0 FPS)"
                        slot.lastKickReason = reasonDesc.take(160)
                        slot.reportedOnline = false
                        PilotCore.log("[REJOINER] ${slot.username} render frozen ($reasonDesc) -> rejoining")
                        notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone (cache cleared)")
                        queueStaggeredLaunch(ctx, slot, "Render frozen (0 FPS)", gen, clearCache = true)
                        continue
                    }
                }
                // Safety net: verify Roblox Presence every 45s in case Lua ping stayed alive on a Disconnected screen.
                // Require 4 consecutive non-InGame checks (45s*4) so server teleports never false-trigger.
                if ((now - slot.lastPresenceCheckMs) > 45_000L && sinceLaunch >= startupGraceMs) {
                    slot.lastPresenceCheckMs = now
                    val presence = checkRobloxPresence(slot)
                    if (presence == 2) {
                        slot.notInGameChecks = 0
                    } else if (presence == 0 || presence == 1) {
                        slot.notInGameChecks++
                        if (slot.notInGameChecks >= 4) {
                            val detected = detectOnScreenErrorForSlot(slot.pkg)
                            val reasonDesc = if (detected != null) describeDisconnectReason(detected.first, detected.second)
                            else "Disconnected / Stuck on Home (Roblox presence=$presence for 3m+)"
                            slot.status = "OFFLINE"
                            slot.gameState = "Disconnected"
                            slot.lastKickReason = reasonDesc.take(160)
                            slot.reportedOnline = false
                            PilotCore.log("[REJOINER] ${slot.username} disconnected on server ($reasonDesc) -> rejoining")
                            notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone (cache cleared)")
                            queueStaggeredLaunch(ctx, slot, "Disconnected (presence=$presence)", gen, clearCache = true)
                            continue
                        }
                    }
                }
                if (!slot.reportedOnline) {
                    slot.reportedOnline = true
                    PilotCore.log("Online Account - ${slot.username} (Bridge)")
                }
                continue
            }

            // Previously had active bridge pings, now silent past pingTimeoutSec (e.g. lag spike, teleport, or hang):
            // NEVER kill if Roblox Presence API says account is still In-Game (presence == 2)!
            if (slot.lastPingMs > 0L && (now - slot.lastPingMs) >= pingTimeoutMs) {
                if ((now - slot.lastPresenceCheckMs) > 20_000L) {
                    slot.lastPresenceCheckMs = now
                    val presence = checkRobloxPresence(slot)
                    when (presence) {
                        2 -> {
                            // Still online in-game (lag spike or executor bridge paused) — refresh ping grace!
                            slot.notInGameChecks = 0
                            slot.frozenTicks = 0
                            slot.lastPingMs = now - (pingTimeoutMs / 2L)
                            slot.status = "ACTIVE"
                            slot.gameState = "In-Game (Lag/Late)"
                            continue
                        }
                        0, 1 -> {
                            slot.notInGameChecks++
                            if (slot.notInGameChecks >= 3) {
                                val silentSec = (now - slot.lastPingMs) / 1000L
                                val detected = detectOnScreenErrorForSlot(slot.pkg)
                                val reasonDesc = if (detected != null) describeDisconnectReason(detected.first, detected.second)
                                else "Bridge ping timed out (${silentSec}s) & account offline on Roblox (presence=$presence)"
                                slot.status = "OFFLINE"
                                slot.gameState = "Frozen (${silentSec}s)"
                                slot.lastKickReason = reasonDesc.take(160)
                                slot.reportedOnline = false
                                PilotCore.log("[REJOINER] ${slot.username} lost ping & offline ($reasonDesc) -> rejoining")
                                notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone (cache cleared)")
                                queueStaggeredLaunch(ctx, slot, "Frozen / Ping timeout (${silentSec}s)", gen, clearCache = true)
                                continue
                            }
                        }
                        else -> {
                            // Presence unavailable: only rejoin if ping has been silent for 2x timeout AND CPU is idle
                            if ((now - slot.lastPingMs) >= pingTimeoutMs * 2L && slot.frozenTicks >= 12) {
                                val silentSec = (now - slot.lastPingMs) / 1000L
                                val reasonDesc = "App froze / bridge silent for ${silentSec}s (${slot.memMb}MB, 0 CPU activity)"
                                slot.status = "OFFLINE"
                                slot.gameState = "Frozen (${silentSec}s)"
                                slot.lastKickReason = reasonDesc.take(160)
                                slot.reportedOnline = false
                                PilotCore.log("[REJOINER] ${slot.username} froze / lost ping (${silentSec}s, ${slot.memMb}MB) -> rejoining")
                                notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone (cache cleared)")
                                queueStaggeredLaunch(ctx, slot, "Frozen / Ping timeout (${silentSec}s)", gen, clearCache = true)
                                continue
                            }
                        }
                    }
                }
                continue
            }

            // Never pinged since launch (e.g. late autoexec / slow device / teleporting):
            // Wait until startupGraceSec (default 180s) unless CPU completely deadlocked past 120s AND server confirms not In-Game.
            if (sinceLaunch >= 120_000L && slot.frozenTicks >= 18) {
                if ((now - slot.lastPresenceCheckMs) > 20_000L) {
                    slot.lastPresenceCheckMs = now
                    val presence = checkRobloxPresence(slot)
                    if (presence == 2) {
                        slot.frozenTicks = 0
                        slot.notInGameChecks = 0
                        slot.status = "ACTIVE"
                        slot.gameState = "In-Game (No Bridge)"
                        if (!slot.reportedOnline) {
                            slot.reportedOnline = true
                            PilotCore.log("Online Account - ${slot.username} (In-Game)")
                        }
                    } else if ((presence == 0 || presence == 1) && sinceLaunch >= startupGraceMs) {
                        val detected = detectOnScreenErrorForSlot(slot.pkg)
                        val reasonDesc = if (detected != null) describeDisconnectReason(detected.first, detected.second)
                        else "Frozen / black screen after launch (0 CPU ${slot.frozenTicks * 4}s, presence=$presence)"
                        slot.status = "OFFLINE"
                        slot.gameState = "Black Screen / Frozen"
                        slot.lastKickReason = reasonDesc.take(160)
                        slot.reportedOnline = false
                        PilotCore.log("[REJOINER] ${slot.username} frozen/black screen ($reasonDesc) -> rejoining")
                        notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone (cache cleared)")
                        queueStaggeredLaunch(ctx, slot, "Frozen / Black screen", gen, clearCache = true)
                        continue
                    }
                }
            }

            if (sinceLaunch < startupGraceMs) continue

            if ((now - slot.lastPresenceCheckMs) > 22_000L) {
                slot.lastPresenceCheckMs = now
                val presence = checkRobloxPresence(slot)
                when (presence) {
                    2 -> {
                        slot.notInGameChecks = 0
                        slot.frozenTicks = 0
                        slot.status = "ACTIVE"
                        slot.gameState = "In-Game"
                        if (!slot.reportedOnline) {
                            slot.reportedOnline = true
                            PilotCore.log("Online Account - ${slot.username} (In-Game)")
                        }
                    }
                    0, 1 -> {
                        slot.notInGameChecks++
                        if (slot.notInGameChecks >= 4) {
                            val detected = detectOnScreenErrorForSlot(slot.pkg)
                            val fallbackDesc = if (presence == 1) "Stuck on Roblox Home / Failed to join server (${sinceLaunch / 1000L}s)"
                            else "Black screen / offline (${sinceLaunch / 1000L}s since launch, ${slot.memMb}MB)"
                            val reasonDesc = if (detected != null) describeDisconnectReason(detected.first, detected.second) else fallbackDesc
                            slot.status = "OFFLINE"
                            slot.reportedOnline = false
                            slot.gameState = if (presence == 1) "Stuck on Home" else "Black Screen / Offline"
                            slot.lastKickReason = reasonDesc.take(160)
                            PilotCore.log("[REJOINER] ${slot.username} ${slot.gameState} ($reasonDesc) -> rejoining")
                            notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone (cache cleared)")
                            queueStaggeredLaunch(ctx, slot, slot.gameState, gen, clearCache = true)
                            continue
                        } else {
                            slot.gameState = if (presence == 1) "Loading / Joining..." else "Checking..."
                        }
                    }
                    else -> {
                        // Presence API unavailable & no bridge ping: only rejoin on truly dead low-memory shell after prolonged wait
                        if (slot.memMb in 1..120 && slot.frozenTicks >= 16 && sinceLaunch >= startupGraceMs + 60_000L) {
                            val reasonDesc = "Stuck on black/loading screen (${slot.memMb}MB RAM, no ping for ${(sinceLaunch / 1000L)}s)"
                            slot.status = "OFFLINE"
                            slot.gameState = "Black Screen"
                            slot.lastKickReason = reasonDesc.take(160)
                            slot.reportedOnline = false
                            PilotCore.log("[REJOINER] ${slot.username} $reasonDesc -> rejoining")
                            notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone (cache cleared)")
                            queueStaggeredLaunch(ctx, slot, "Stuck black/loading screen", gen, clearCache = true)
                            continue
                        }
                    }
                }
            }
        }
    }

    fun queueStaggeredLaunch(
        ctx: Context,
        slot: CloneSlot,
        reason: String,
        expectedGen: Long = sessionGeneration.get(),
        expectedLaunchGen: Long = launchGeneration.get(),
        alreadyKilled: Boolean = false,
        clearCache: Boolean = false,
        skipAccountVerify: Boolean = false
    ) {
        if (pausedGlobal.get() || DeltaKeyWatcher.isFetching()) {
            slot.launchPending = false
            slot.launchPendingSinceMs = 0L
            return
        }
        forceStopped.set(false)
        slot.launchPending = true
        slot.launchPendingSinceMs = System.currentTimeMillis()
        slot.reportedOnline = false
        launchExec.execute {
            try {
                if (forceStopped.get() || pausedGlobal.get() || DeltaKeyWatcher.isFetching() || launchGeneration.get() != expectedLaunchGen) return@execute
                if (running.get() && expectedGen != sessionGeneration.get()) return@execute
                if (slot.paused || (!skipAccountVerify && !hasLoggedInAccount(ctx, slot.pkg, fastCheck = true))) {
                    PilotCore.log("[REJOINER] Skipped ${slot.username.ifBlank { slot.pkg }} (${slot.gameState})")
                    return@execute
                }

                val cfg = loadConfig(ctx)
                ensureAndroid10FreeformEnabled()
                val targetRect = slot.targetBounds
                if (targetRect != null && !alreadyKilled) {
                    syncAppClonerBounds(slot.pkg, targetRect)
                }
                PilotCore.log("[REJOINER] Launching ${slot.username} (${slot.pkg.removePrefix("com.roblox.")}) — $reason")

                val deepLink = buildLaunchUri(cfg, slot)
                val launchCmd = StringBuilder()
                if (!alreadyKilled) {
                    launchCmd.append("am force-stop ${slot.pkg}; killall -9 ${slot.pkg} 2>/dev/null; ")
                    if (clearCache) {
                        launchCmd.append("rm -rf /data/data/${slot.pkg}/cache/* /data/data/${slot.pkg}/code_cache/* 2>/dev/null; ")
                    }
                    launchCmd.append("sleep 0.4; ")
                }
                val modePrefix = if (targetRect != null) "--windowingMode 5 " else ""
                if (deepLink.isNotBlank()) {
                    launchCmd.append(
                        "(am start ${modePrefix}-p ${slot.pkg} -a android.intent.action.VIEW -d '$deepLink' >/dev/null 2>&1 || " +
                        "am start -p ${slot.pkg} -a android.intent.action.VIEW -d '$deepLink' >/dev/null 2>&1)"
                    )
                } else {
                    launchCmd.append(
                        "(am start ${modePrefix}-p ${slot.pkg} -a android.intent.action.MAIN -c android.intent.category.LAUNCHER >/dev/null 2>&1 || " +
                        "monkey -p ${slot.pkg} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1)"
                    )
                }
                SuShell.exec(launchCmd.toString())

                if (targetRect != null) {
                    sleepWhileLaunchActive(1400L, expectedLaunchGen)
                    if (!applyBoundsToTaskShell(slot.pkg, targetRect)) {
                        sleepWhileLaunchActive(1200L, expectedLaunchGen)
                        applyBoundsToTaskShell(slot.pkg, targetRect)
                    }
                }

                val launchedNow = System.currentTimeMillis()
                slot.lastLaunchMs = launchedNow
                slot.lastPingMs = 0L
                slot.lastPresenceCheckMs = 0L
                slot.lastCpuTicks = -1L
                slot.frozenTicks = 0
                slot.notInGameChecks = 0
                slot.zeroFpsPings = 0
                slot.reportedOnline = false
                slot.status = "ACTIVE"
                slot.gameState = "Running"
            } finally {
                slot.launchPending = false
                slot.launchPendingSinceMs = 0L
            }

            val staggerMs = (loadConfig(ctx).staggerDelaySec.coerceIn(1, 10)) * 1000L
            sleepWhileLaunchActive(staggerMs, expectedLaunchGen)
        }
    }

    fun killAllAndStaggeredRejoin(ctx: Context, reason: String = "Manual rejoin", alreadyDeployedLua: Boolean = false) {
        DeltaKeyWatcher.cancel()
        forceStopped.set(false)
        launchingNow.set(true)
        try {
            val gen = sessionGeneration.get()
            val lGen = launchGeneration.incrementAndGet()

            if (!alreadyDeployedLua) {
                deployBridgeLua(ctx, loadConfig(ctx))
            }
            val killedCount = killAllRobloxInstances()

            val allClones = discoverClones().sortedBy { it.pkg }
            val eligible = mutableListOf<CloneSlot>()
            for (s in allClones) {
                if (s.paused) continue
                if (hasLoggedInAccount(ctx, s.pkg, fastCheck = true)) {
                    eligible.add(s)
                } else {
                    PilotCore.log("[REJOINER] Skipping ${s.username.ifBlank { s.pkg }} (${s.gameState})")
                }
            }

            // Update PilotCore.cachedScan so !scan / status works immediately without re-scanning
            PilotCore.cachedScan = allClones.map { s ->
                val st = when {
                    s.status == "ACTIVE" && s.username.isNotBlank() -> "ACTIVE"
                    s.username.isNotBlank() -> "LOGGED OUT"
                    else -> "EMPTY"
                }
                AccInfo(s.pkg, s.username.ifBlank { "Empty" }, st)
            }

            PilotCore.log("[REJOINER] Stopped $killedCount clone(s) -> launching ${eligible.size} account(s) ($reason)")
            if (eligible.isEmpty()) return

            // Pre-compute and write App Cloner freeform window bounds BEFORE any clone launches
            val (rawW, rawH) = PilotCore.getDisplaySize()
            val rects = computeSmartRects(eligible.size, max(rawW, rawH), min(rawW, rawH))
            eligible.forEachIndexed { idx, slot ->
                val r = rects[idx]
                slot.targetBounds = r
                syncAppClonerBounds(slot.pkg, r)
            }

            val nowTs = System.currentTimeMillis()
            eligible.forEach { slot ->
                slot.launchPending = true
                slot.launchPendingSinceMs = nowTs
                slot.lastPingMs = 0L
                slot.lastPresenceCheckMs = 0L
                slot.lastCpuTicks = -1L
                slot.frozenTicks = 0
                slot.notInGameChecks = 0
                slot.zeroFpsPings = 0
                slot.reportedOnline = false
                slot.gameState = "Queued"
            }

            if (!sleepWhileLaunchActive(250L, lGen)) {
                eligible.forEach {
                    it.launchPending = false
                    it.launchPendingSinceMs = 0L
                }
                return
            }

            eligible.forEach { slot ->
                queueStaggeredLaunch(ctx, slot, reason, gen, lGen, alreadyKilled = true, skipAccountVerify = true)
            }

            launchExec.execute {
                try {
                    if (!forceStopped.get() && launchGeneration.get() == lGen) {
                        if (sleepWhileLaunchActive(1800L, lGen)) {
                            arrangeSmartLayout(ctx, ensureLaunched = false)
                        }
                        if (sleepWhileLaunchActive(2800L, lGen)) {
                            arrangeSmartLayout(ctx, ensureLaunched = false)
                        }
                    }
                } finally {
                    launchingNow.set(false)
                }
            }
        } catch (t: Throwable) {
            launchingNow.set(false)
            throw t
        }
    }

    private fun buildLaunchUri(cfg: RejoinConfig, slot: CloneSlot): String {
        val vips = cfg.privateServerLinks.split(",", "\n").map { it.trim() }.filter { it.isNotBlank() }
        if (vips.isNotEmpty()) {
            val pick = vips[vipIndex++ % vips.size]
            if (pick.startsWith("http", true)) return pick
        }
        val pid = cfg.targetPlaceId.ifBlank { slot.placeId }
        return if (pid.all { it.isDigit() } && pid.isNotBlank()) {
            "roblox://placeId=$pid"
        } else ""
    }

    fun deployBridgeLua(ctx: Context, cfg: RejoinConfig) {
        val lua = """
            -- Pilot v1.4.6 Bridge
            if getgenv().__PILOT_BRIDGE_V146 then return end
            getgenv().__PILOT_BRIDGE_V146 = true

            local Players = game:GetService("Players")
            local RunService = game:GetService("RunService")
            local GuiService = game:GetService("GuiService")
            local VirtualUser = game:GetService("VirtualUser")
            local Lighting = game:GetService("Lighting")
            local HttpService = game:GetService("HttpService")
            local Stats = game:GetService("Stats")

            local req = (syn and syn.request) or (http and http.request) or http_request or request
            if not req then return end

            repeat task.wait(0.3) until Players.LocalPlayer
            local lp = Players.LocalPlayer

            local function enc(s) return HttpService:UrlEncode(tostring(s or "")) end

            local function getMetrics()
                local pingMs = 0
                local memMb = 0
                pcall(function() pingMs = math.floor(Stats.Network.ServerStatsItem["Data Ping"]:GetValue()) end)
                pcall(function() memMb = math.floor(Stats:GetTotalMemoryUsageMb()) end)
                return pingMs, memMb
            end

            local initPing, initMem = getMetrics()
            pcall(function()
                req({
                    Url = "http://127.0.0.1:8765/ping?user=" .. enc(lp.Name)
                        .. "&placeId=" .. enc(game.PlaceId)
                        .. "&jobId=" .. enc(game.JobId)
                        .. "&fps=60&ping=" .. initPing .. "&mem=" .. initMem .. "&state=In-Game",
                    Method = "GET"
                })
            end)

            local function runNativeCapture()
                pcall(function() RunService:Set3dRenderingEnabled(true) end)
                pcall(function()
                    for _ = 1, 3 do
                        RunService.RenderStepped:Wait()
                    end
                end)
                task.wait(0.2)
                local done = false
                local capturedCid = ""
                local called = pcall(function()
                    local cs = game:GetService("CaptureService")
                    cs:CaptureScreenshot(function(cid)
                        capturedCid = tostring(cid or "")
                        done = true
                    end)
                end)
                if called then
                    local t0 = os.clock()
                    while not done and (os.clock() - t0) < 2.0 do
                        task.wait(0.08)
                    end
                end
                return done, capturedCid
            end

            getgenv().PilotSnap = function()
                pcall(function()
                    local _, cid = runNativeCapture()
                    req({ Url = "http://127.0.0.1:8765/ss?user=" .. enc(lp.Name) .. "&cid=" .. enc(cid), Method = "GET" })
                end)
            end

            local isTeleporting = false
            lp.OnTeleport:Connect(function(tpState)
                if tpState == Enum.TeleportState.Failed then
                    isTeleporting = false
                    return
                end
                isTeleporting = true
                pcall(function()
                    req({ Url = "http://127.0.0.1:8765/teleport?user=" .. enc(lp.Name), Method = "GET" })
                end)
            end)

            lp.Idled:Connect(function()
                pcall(function()
                    VirtualUser:CaptureController()
                    VirtualUser:ClickButton2(Vector2.new())
                end)
            end)

            local fpsApplied = false
            local function applyFpsBoost()
                if fpsApplied then return end
                fpsApplied = true
                task.spawn(function()
                    pcall(function()
                        settings().Rendering.QualityLevel = Enum.QualityLevel.Level01
                        Lighting.GlobalShadows = false
                        Lighting.FogEnd = 9e9
                        Lighting.Brightness = 1
                        for _, v in ipairs(Lighting:GetChildren()) do
                            if v:IsA("PostEffect") or v:IsA("Atmosphere") then v.Enabled = false end
                        end
                        local list = workspace:GetDescendants()
                        for i = 1, #list do
                            local d = list[i]
                            if d:IsA("ParticleEmitter") or d:IsA("Trail") or d:IsA("Beam") then
                                d.Enabled = false
                            elseif d:IsA("BasePart") then
                                d.CastShadow = false
                            end
                            if i % 200 == 0 then task.wait() end
                        end
                    end)
                end)
            end
            if ${cfg.fpsOptimization} then applyFpsBoost() end

            local function extractPromptText(ep)
                local parts = {}
                pcall(function()
                    for _, desc in ipairs(ep:GetDescendants()) do
                        if desc:IsA("TextLabel") and desc.Visible and desc.Text and desc.Text ~= "" then
                            table.insert(parts, desc.Text)
                        end
                    end
                end)
                return table.concat(parts, " | ")
            end

            local function detectDisconnectError()
                local codeVal = 0
                local errMsg = ""
                pcall(function()
                    local ec = GuiService:GetErrorCode()
                    if ec then codeVal = tonumber(ec.Value) or 0 end
                end)
                pcall(function() errMsg = tostring(GuiService:GetErrorMessage() or "") end)
                if codeVal > 0 then
                    return tostring(codeVal), errMsg
                end
                local promptVisible = false
                local promptText = ""
                pcall(function()
                    local cg = game:GetService("CoreGui")
                    local pg = cg and cg:FindFirstChild("RobloxPromptGui")
                    local ov = pg and pg:FindFirstChild("promptOverlay")
                    local ep = ov and ov:FindFirstChild("ErrorPrompt")
                    if ep and ep.Visible then
                        promptVisible = true
                        promptText = extractPromptText(ep)
                    end
                end)
                if promptVisible and (errMsg ~= "" or promptText ~= "") then
                    local full = (errMsg ~= "" and errMsg or promptText)
                    local parsedCode = string.match(full, "Error Code:%s*(%d+)")
                    return (parsedCode or "PROMPT"), full
                end
                return "", ""
            end

            local lastKickSentAt = 0
            local function notifyKick(code, msg)
                if (code == "" or code == "0" or code == "PROMPT") and (msg == nil or msg == "") then return end
                local tNow = os.clock()
                if (tNow - lastKickSentAt) < 4 then return end
                lastKickSentAt = tNow
                pcall(function()
                    req({ Url = "http://127.0.0.1:8765/kick?user=" .. enc(lp.Name) .. "&code=" .. enc(code) .. "&msg=" .. enc(msg), Method = "GET" })
                end)
            end

            GuiService.ErrorMessageChanged:Connect(function(msg)
                if msg == nil or msg == "" then return end
                task.delay(2.0, function()
                    local c, m = detectDisconnectError()
                    if c ~= "" then
                        notifyKick(c, m ~= "" and m or msg)
                    end
                end)
            end)

            local frames = 0
            RunService.RenderStepped:Connect(function() frames += 1 end)

            task.spawn(function()
                local cycle = 0
                local lastClock = os.clock()
                while true do
                    task.wait(2)
                    cycle += 1
                    local errCode, errMsg = detectDisconnectError()
                    if errCode ~= "" then
                        task.wait(1.5)
                        local c2, m2 = detectDisconnectError()
                        if c2 ~= "" then
                            notifyKick(c2, m2)
                        end
                        continue
                    end
                    local nowClock = os.clock()
                    local dt = math.max(0.5, nowClock - lastClock)
                    lastClock = nowClock
                    local fps = math.floor(frames / dt)
                    frames = 0
                    local pingMs, memMb = getMetrics()
                    local state = (game.PlaceId == 8304191830) and "Lobby" or "In-Match"

                    local ok, res = pcall(function()
                        return req({
                            Url = "http://127.0.0.1:8765/ping?user=" .. enc(lp.Name)
                                .. "&placeId=" .. enc(game.PlaceId)
                                .. "&jobId=" .. enc(game.JobId)
                                .. "&fps=" .. fps
                                .. "&ping=" .. pingMs
                                .. "&mem=" .. memMb
                                .. "&state=" .. enc(state),
                            Method = "GET"
                        })
                    end)
                    if ok and res and res.Body then
                        pcall(function()
                            local data = HttpService:JSONDecode(res.Body)
                            if data.fpsOpt then applyFpsBoost() end
                            pcall(function() RunService:Set3dRenderingEnabled(not data.render3dOff) end)
                            if data.capture then
                                local capOk, cid = runNativeCapture()
                                req({
                                    Url = "http://127.0.0.1:8765/capture_done?user=" .. enc(lp.Name)
                                        .. "&cid=" .. enc(cid)
                                        .. "&ok=" .. (capOk and "1" or "0"),
                                    Method = "GET"
                                })
                            end
                        end)
                    end
                    if cycle % 45 == 0 then
                        pcall(function() collectgarbage("collect") end)
                    end
                end
            end)
        """.trimIndent()

        val tmp = File(ctx.cacheDir, "pilot_bridge.lua")
        FileOutputStream(tmp).use { it.write(lua.toByteArray(Charsets.UTF_8)) }
        SuShell.exec(
            "for d in /storage/emulated/0/Delta/Autoexecute /storage/emulated/0/Delta/AutoExcecute; do " +
            "mkdir -p \"${'$'}d\" && cp '${tmp.absolutePath}' \"${'$'}d/pilot_bridge.lua\" && chmod 666 \"${'$'}d/pilot_bridge.lua\"; " +
            "done; " +
            "for p in \$(pm list packages | grep 'com.roblox.clien' | sed 's/package://'); do " +
            "for sub in \"/storage/emulated/0/Android/data/${'$'}p/files/Delta/Autoexecute\" \"/storage/emulated/0/Android/data/${'$'}p/files/Delta/AutoExcecute\"; do " +
            "mkdir -p \"${'$'}sub\" && cp '${tmp.absolutePath}' \"${'$'}sub/pilot_bridge.lua\" && chmod 666 \"${'$'}sub/pilot_bridge.lua\"; " +
            "done; done"
        )
        tmp.delete()
    }
}