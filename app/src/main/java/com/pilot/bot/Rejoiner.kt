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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
    @Volatile var lastTeleportAtMs: Long = 0L,
    @Volatile var cooldownUntilMs: Long = 0L,
    @Volatile var lastKickReason: String = "",
    @Volatile var lastDisconnectAlertMs: Long = 0L,
    @Volatile var paused: Boolean = false,
    @Volatile var lastCpuTicks: Long = -1L,
    @Volatile var frozenTicks: Int = 0,
    @Volatile var notInGameChecks: Int = 0,
    @Volatile var zeroFpsPings: Int = 0,
    @Volatile var logoutStrikes: Int = 0,
    @Volatile var noWindowTicks: Int = 0,
    @Volatile var lastPid: Int = 0,
    @Volatile var lastPresenceMemMb: Int = 0,
    @Volatile var noPingRejoins: Int = 0,
    @Volatile var lastNoPingRejoinResetMs: Long = 0L,
    @Volatile var lastLogoutStrikeMs: Long = 0L,
    @Volatile var dcModalStrikes: Int = 0,
    @Volatile var homeScreenStrikes: Int = 0,
    @Volatile var targetBounds: Rect? = null
)

data class RejoinConfig(
    val enabled: Boolean = false,
    val autoStartOnBoot: Boolean = true,
    val targetPlaceId: String = "8304191830",
    val privateServerLinks: String = "",
    val accountTargets: Map<String, String> = emptyMap(),
    val fpsOptimization: Boolean = true,
    val render3dOff: Boolean = false,
    val antiAfk: Boolean = true,
    val nousigiKeyPath: String = "",
    val autoGetDeltaKey: Boolean = true,
    val deltaPlatoUrl: String = "",
    val startupGraceSec: Int = 210,
    val pingTimeoutSec: Int = 360,
    val staggerDelaySec: Int = 15
)

object Rejoiner {
    val FAMOUS_GAMES = listOf(
        FamousGame("Anime Adventures", "8304191830"),
        FamousGame("Anime Pixel Legends", "127888232241302"),
        FamousGame("Anime Crusaders", "107573139811370"),
        FamousGame("Anime Vanguards", "16146832113"),
        FamousGame("Anime Defenders", "17017769292"),
        FamousGame("Anime Last Stand", "12886143095"),
        FamousGame("Arise Crossover", "87039211657390"),
        FamousGame("Blox Fruits", "2753915549"),
        FamousGame("Fisch", "16732694052"),
        FamousGame("Grow a Garden", "126884695634066"),
        FamousGame("Steal a Brainrot", "109983668079237"),
        FamousGame("Pet Simulator 99", "8737899170"),
        FamousGame("Bubble Gum Simulator INFINITY", "85896571713843"),
        FamousGame("Jujutsu Infinite", "10450270085"),
        FamousGame("Dead Rails", "116495829188952"),
        FamousGame("Blue Lock: Rivals", "18668065416"),
        FamousGame("99 Nights in the Forest", "79546208627805"),
        FamousGame("Sol's RNG", "15532962292"),
        FamousGame("Bee Swarm Simulator", "1537690962"),
        FamousGame("Auto (Last Place ID)", ""),
        FamousGame("Custom Place ID / VIP", "CUSTOM")
    )

    val slots = ConcurrentHashMap<String, CloneSlot>()
    private val userIdCache = ConcurrentHashMap<String, Long>()
    private val cookieCheckCache = ConcurrentHashMap<String, Triple<String, String, Long>>()
    // Tracks revoked `.ROBLOSECURITY` cookies ONLY after a clone is CONFIRMED logged out (memory-only,
    // cleared on every Auto-Rejoiner start) so a truly signed-out clone isn't relaunched in a loop.
    private val revokedCookies = ConcurrentHashMap.newKeySet<String>()
    private val lastLogoutAlertMs = ConcurrentHashMap<String, Long>()
    // Persisted lock for clones CONFIRMED logged out (pkg -> "diskUser|diskUid|cookieFp") so they are
    // NEVER re-opened or included in Auto-Rejoiner until a genuine new valid login happens!
    private val confirmedLoggedOutLocks = ConcurrentHashMap<String, String>()
    @Volatile private var loggedOutLocksLoaded = false

    private fun cookieFingerprint(cookie: String): String =
        if (cookie.length < 20) "" else "${cookie.length}:${cookie.take(18)}:${cookie.takeLast(18)}"

    private fun buildLogoutLockFp(diskUser: String, diskUid: Long, cookie: String, storageMtimeSec: Long = 0L): String =
        "${diskUser.lowercase()}|$diskUid|${cookieFingerprint(cookie)}|$storageMtimeSec"

    private fun ensureLoggedOutLocksLoaded(ctx: Context) {
        if (loggedOutLocksLoaded) return
        loggedOutLocksLoaded = true
        val raw = PilotCore.prefs(ctx).getString("confirmed_logged_out_locks", "").orEmpty()
        if (raw.isBlank()) return
        runCatching {
            val obj = JSONObject(raw)
            obj.keys().forEach { k ->
                val v = obj.optString(k)
                if (k.isNotBlank() && v.isNotBlank()) confirmedLoggedOutLocks[k] = v
            }
        }
    }

    private fun saveLoggedOutLocks(ctx: Context) {
        val obj = JSONObject()
        confirmedLoggedOutLocks.forEach { (k, v) -> obj.put(k, v) }
        PilotCore.prefs(ctx).edit().putString("confirmed_logged_out_locks", obj.toString()).apply()
    }

    private fun markLoggedOutLock(
        ctx: Context,
        pkg: String,
        diskUser: String,
        diskUid: Long,
        cookie: String,
        storageMtimeSec: Long = 0L
    ) {
        ensureLoggedOutLocksLoaded(ctx)
        confirmedLoggedOutLocks[pkg] = buildLogoutLockFp(diskUser, diskUid, cookie, storageMtimeSec)
        saveLoggedOutLocks(ctx)
    }

    fun clearLoggedOutLock(ctx: Context, pkg: String) {
        ensureLoggedOutLocksLoaded(ctx)
        if (confirmedLoggedOutLocks.remove(pkg) != null) {
            saveLoggedOutLocks(ctx)
        }
        cookieCheckCache.remove(pkg)
        slots[pkg]?.apply {
            logoutStrikes = 0
            lastLogoutStrikeMs = 0L
            if (status == "LOGGED_OUT" || status == "REVOKED") {
                status = "EMPTY"
            }
        }
    }

    fun isSlotLockedLoggedOut(ctx: Context, pkg: String): Boolean {
        ensureLoggedOutLocksLoaded(ctx)
        return confirmedLoggedOutLocks.containsKey(pkg)
    }

    private fun markCookieRevoked(@Suppress("UNUSED_PARAMETER") ctx: Context, cookie: String) {
        if (cookie.length < 20) return
        revokedCookies.add(cookieFingerprint(cookie))
    }

    private fun isCookieRevoked(@Suppress("UNUSED_PARAMETER") ctx: Context, cookie: String): Boolean =
        revokedCookies.contains(cookieFingerprint(cookie))

    /** Reads the REAL live RSS of a clone directly (never trusts stale `slot.memMb`, which is 0 right after restart!). */
    private fun readLiveRssMb(pkg: String): Int {
        val out = SuShell.exec(
            "for pid in \$(pidof '$pkg' 2>/dev/null); do " +
                "while read -r k v _; do [ \"\$k\" = 'VmRSS:' ] && { echo \$((v / 1024)); break; }; done < /proc/\$pid/status 2>/dev/null; done",
            timeoutMs = 5_000L
        )
        return out.lines().mapNotNull { it.trim().toIntOrNull() }.maxOrNull() ?: 0
    }

    /**
     * Returns live `(rssMb, hasLiveWindow)` for each requested `com.roblox.clie*` package in ONE fast root call.
     * Prevents reporting "ONLINE" / "🟢 (Running)" when a clone is closed or only has a tiny AppCloner stub!
     */
    fun readLiveClonePresenceMap(pkgs: Collection<String>): Map<String, Pair<Int, Boolean>> {
        val cleanPkgs = pkgs.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanPkgs.isEmpty()) return emptyMap()
        val rssLoop = cleanPkgs.joinToString("; ") { p ->
            "m=0; for pid in \$(pidof '$p' 2>/dev/null); do " +
                "while read -r k v _; do [ \"\$k\" = 'VmRSS:' ] && { v=\$((v / 1024)); [ \"\$v\" -gt \"\$m\" ] && m=\"\$v\"; break; }; done < /proc/\$pid/status 2>/dev/null; " +
                "done; echo \"RSS:$p:\$m\""
        }
        val out = SuShell.exec(
            "echo '===RSS==='; $rssLoop; echo '===WIN==='; " +
                "dumpsys window windows 2>/dev/null | grep -E 'Window #|ActivityNativeMain|ActivitySplash|ty=BASE_APPLICATION|ty=APPLICATION|ty=1 |APPLICATION_OVERLAY|ty=2038|com\\.roblox\\.clie'; " +
                "echo '===END==='",
            timeoutMs = 6_000L
        )
        if (!out.contains("===RSS===")) return emptyMap()
        val rssPart = out.substringAfter("===RSS===", "").substringBefore("===WIN===")
        val winPart = out.substringAfter("===WIN===", "").substringBefore("===END===")

        val rssMap = HashMap<String, Int>()
        for (line in rssPart.lines()) {
            if (!line.startsWith("RSS:")) continue
            val parts = line.split(':')
            if (parts.size >= 3) {
                rssMap[parts[1].trim()] = parts[2].trim().toIntOrNull() ?: 0
            }
        }
        val winPkgs = HashSet<String>()
        if (winPart.isNotBlank()) {
            val blocks = winPart.split("Window #").drop(1)
            for (b in blocks) {
                val header = b.lineSequence().firstOrNull().orEmpty()
                if (header.contains("ActivityProtocolLaunch")) continue
                val p = cleanPkgs.firstOrNull { b.contains(it) } ?: continue
                val isReal = header.contains("$p/com.roblox.client.") ||
                    b.contains("ActivityNativeMain") ||
                    b.contains("ActivitySplash") ||
                    b.contains("ty=BASE_APPLICATION") ||
                    b.contains("ty=APPLICATION") ||
                    b.contains("ty=1 ") ||
                    b.contains("APPLICATION_OVERLAY") ||
                    b.contains("ty=2038")
                if (isReal) winPkgs.add(p)
            }
        }
        val result = LinkedHashMap<String, Pair<Int, Boolean>>()
        for (p in cleanPkgs) {
            result[p] = (rssMap[p] ?: 0) to (p in winPkgs)
        }
        return result
    }
    private val running = AtomicBoolean(false)
    private val pausedGlobal = AtomicBoolean(false)
    private val pausedForDelta = AtomicBoolean(false)
    @Volatile private var pausedForDeltaSinceMs: Long = 0L
    private val forceStopped = AtomicBoolean(false)
    private val launchingNow = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val launchGeneration = AtomicLong(0L)
    @Volatile private var launchExec = newLaunchExecutor()
    @Volatile private var launchTaskStartedMs: Long = 0L
    @Volatile private var lastWatchdogTickMs: Long = 0L
    private var watchdogThread: Thread? = null

    private fun newLaunchExecutor() = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Rejoiner-Launch").apply { isDaemon = true }
    }

    @Synchronized
    private fun resetLaunchExecutor() {
        val old = launchExec
        launchExec = newLaunchExecutor()
        launchTaskStartedMs = 0L
        runCatching { old.shutdownNow() }
    }

    /**
     * 24/7 Liveness Self-Healer (called every 30s from PilotService):
     *   - If `launchExec` gets wedged >90s on a hung root/network call, forcibly resets SuShell + launchExec.
     *   - If `watchdogThread` died or froze >90s while Rejoiner is ON, resets SuShell and respawns the
     *     watchdog loop cleanly WITHOUT killing healthy running Roblox clones!
     */
    fun checkAndHealLiveness(ctx: Context) {
        if (!running.get() || isPaused() || DeltaKeyWatcher.isFetching()) return
        val now = System.currentTimeMillis()

        if (launchTaskStartedMs > 0L && (now - launchTaskStartedMs) > 90_000L) {
            PilotCore.log("[SELF-HEAL] Launch queue stalled >90s -> resetting SuShell & launch worker!")
            SuShell.forceReset()
            launchGeneration.incrementAndGet()
            launchingNow.set(false)
            resetLaunchExecutor()
            slots.values.forEach {
                it.launchPending = false
                it.launchPendingSinceMs = 0L
            }
        }

        val wd = watchdogThread
        val wdDead = wd == null || !wd.isAlive
        val wdLimitMs = if (launchingNow.get()) 180_000L else 90_000L
        val wdStuck = lastWatchdogTickMs > 0L && (now - lastWatchdogTickMs) > wdLimitMs
        if (wdDead || wdStuck) {
            PilotCore.log("[SELF-HEAL] Watchdog ${if (wdDead) "stopped" else "froze >${wdLimitMs / 1000L}s"} -> resetting SuShell & reviving watchdog!")
            SuShell.forceReset()
            runCatching { wd?.interrupt() }
            spawnWatchdogLoop(ctx.applicationContext, sessionGeneration.incrementAndGet(), runInitialAttach = wdDead)
        }
    }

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
    @Volatile private var lastAutoDeltaCheckMs: Long = 0L

    fun isRunning(): Boolean = running.get()
    fun isPaused(): Boolean = pausedGlobal.get() || pausedForDelta.get()
    fun isPausedForDelta(): Boolean = pausedForDelta.get()
    fun isLaunching(): Boolean = launchingNow.get()

    fun setPaused(paused: Boolean) {
        pausedGlobal.set(paused)
        if (!paused) {
            pausedForDelta.set(false)
            pausedForDeltaSinceMs = 0L
        }
        PilotCore.log(if (paused) "[REJOINER] Paused by user — watchdog & launches suspended" else "[REJOINER] Resumed")
    }

    fun setPausedForDelta(paused: Boolean) {
        val was = pausedForDelta.getAndSet(paused)
        pausedForDeltaSinceMs = if (paused) System.currentTimeMillis() else 0L
        if (paused && !was) {
            PilotCore.log("[REJOINER] Waiting for Delta key (auto-resumes once keyed)")
        } else if (!paused && was) {
            PilotCore.log("[REJOINER] Resumed after Delta key wait")
        }
    }

    fun resolveGameOrTarget(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true) || clean.all { it.isDigit() }) {
            return clean
        }
        val low = clean.lowercase()
        val exact = FAMOUS_GAMES.firstOrNull {
            it.placeId.isNotEmpty() && it.placeId != "CUSTOM" && it.name.equals(clean, ignoreCase = true)
        }
        if (exact != null) return exact.placeId
        val partial = FAMOUS_GAMES.firstOrNull {
            it.placeId.isNotEmpty() && it.placeId != "CUSTOM" &&
                (it.name.lowercase().contains(low) || low.contains(it.name.lowercase()))
        }
        return partial?.placeId ?: clean
    }

    fun parseAccountTargetsJson(raw: String): Map<String, String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, String>()
        if (trimmed.startsWith("{")) {
            runCatching {
                val obj = JSONObject(trimmed)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next().trim().lowercase()
                    val v = resolveGameOrTarget(obj.optString(k, "").ifBlank { obj.optString(k.uppercase(), "") })
                    if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
                }
            }
            if (out.isNotEmpty()) return out
        }
        return parseAccountTargetsLines(trimmed)
    }

    fun parseAccountTargetsLines(raw: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for (line in raw.lines()) {
            val s = line.trim()
            if (s.isEmpty() || s.startsWith("#")) continue
            val sep = when {
                s.contains("=") -> '='
                s.contains(":") && !s.startsWith("http", true) -> ':'
                else -> continue
            }
            val key = s.substringBefore(sep).trim().lowercase()
            val value = resolveGameOrTarget(s.substringAfter(sep).trim())
            if (key.isNotEmpty() && value.isNotEmpty()) {
                out[key] = value
            }
        }
        return out
    }

    fun serializeAccountTargetsJson(map: Map<String, String>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            val ck = k.trim().lowercase()
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) obj.put(ck, cv)
        }
        return obj.toString()
    }

    fun formatAccountTargetsLines(map: Map<String, String>): String {
        return map.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }

    fun resolveTargetForSlot(cfg: RejoinConfig, slot: CloneSlot): String {
        if (cfg.accountTargets.isEmpty()) return ""
        val keysToTry = listOf(
            slot.username.trim().lowercase(),
            slot.pkg.trim().lowercase(),
            slot.pkg.removePrefix("com.roblox.").trim().lowercase()
        ).filter { it.isNotEmpty() }
        for (k in keysToTry) {
            val hit = cfg.accountTargets[k]
            if (!hit.isNullOrBlank()) return resolveGameOrTarget(hit)
        }
        return ""
    }

    fun loadConfig(ctx: Context): RejoinConfig {
        val p = PilotCore.prefs(ctx)
        val flagArmed = PilotCore.isRejoinArmedOnDisk()
        val rawPlace = p.getString("rj_place", "8304191830").orEmpty().trim()
        val healedPlace = if (rawPlace.isNotEmpty() && rawPlace.all { it.isDigit() } && rawPlace.length <= 4) {
            p.edit().putString("rj_place", "8304191830").apply()
            PilotCore.log("[REJOINER] Auto-healed invalid short placeId '$rawPlace' -> 8304191830")
            "8304191830"
        } else {
            rawPlace
        }
        return RejoinConfig(
            enabled = p.getBoolean("rj_enabled", false) || flagArmed,
            autoStartOnBoot = p.getBoolean("rj_boot", true),
            targetPlaceId = healedPlace,
            privateServerLinks = p.getString("rj_vip", "").orEmpty(),
            accountTargets = parseAccountTargetsJson(p.getString("rj_account_targets", "").orEmpty()),
            fpsOptimization = p.getBoolean("rj_fps", true),
            render3dOff = p.getBoolean("rj_3doff", false),
            antiAfk = p.getBoolean("rj_anti_afk", true),
            nousigiKeyPath = p.getString("rj_nousigi_key_path", "").orEmpty(),
            autoGetDeltaKey = p.getBoolean("rj_auto_delta", true),
            deltaPlatoUrl = p.getString("rj_delta_url", "").orEmpty(),
            startupGraceSec = p.getInt("rj_startup_grace", 210).coerceIn(180, 420),
            pingTimeoutSec = p.getInt("rj_ping_timeout", 360).coerceIn(300, 720),
            staggerDelaySec = p.getInt("rj_stagger_sec", 15).coerceIn(15, 30)
        )
    }

    fun saveConfig(ctx: Context, cfg: RejoinConfig) {
        PilotCore.setRejoinArmedOnDisk(cfg.enabled)
        PilotCore.prefs(ctx).edit()
            .putBoolean("rj_enabled", cfg.enabled)
            .putBoolean("rj_boot", cfg.autoStartOnBoot)
            .putString("rj_place", cfg.targetPlaceId.trim())
            .putString("rj_vip", cfg.privateServerLinks.trim())
            .putString("rj_account_targets", serializeAccountTargetsJson(cfg.accountTargets))
            .putBoolean("rj_fps", cfg.fpsOptimization)
            .putBoolean("rj_3doff", cfg.render3dOff)
            .putBoolean("rj_anti_afk", cfg.antiAfk)
            .putString("rj_nousigi_key_path", cfg.nousigiKeyPath.trim())
            .putBoolean("rj_auto_delta", cfg.autoGetDeltaKey)
            .putString("rj_delta_url", cfg.deltaPlatoUrl.trim())
            .putInt("rj_startup_grace", cfg.startupGraceSec)
            .putInt("rj_ping_timeout", cfg.pingTimeoutSec)
            .putInt("rj_stagger_sec", cfg.staggerDelaySec)
            .apply()
        PilotCore.runOffMain { deployBridgeLua(ctx, cfg) }
    }

    // Auto-Rejoiner runs 100% independently — NEVER blocked or killed if Bot-Hosting Hub is offline!
    fun isBotActive(gen: Long? = null): Boolean {
        if (forceStopped.get()) return false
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

    /**
     * Ultra-fast running-clone lookup (~15ms, 1-2 forks instead of 700 /proc forks!).
     * Uses `pidof` on the known installed `com.roblox.clie*` packages (with fast `/data/data` fallback).
     */
    fun listRunningRobloxPackages(): Set<String> {
        val knownPkgs = cachedPackageList.ifEmpty {
            discoverClones(forceRefresh = true).map { it.pkg }
        }
        if (knownPkgs.isEmpty()) return emptySet()
        val cmd = knownPkgs.joinToString("; ") { p ->
            "pidof '$p' >/dev/null 2>&1 && echo '$p'"
        }
        return SuShell.exec(cmd, timeoutMs = 8_000L)
            .lines().map { it.trim() }.filter { it.startsWith("com.roblox.clie") }.toSet()
    }

    fun discoverClones(forceRefresh: Boolean = false): List<CloneSlot> {
        val now = System.currentTimeMillis()
        val pkgs = if (!forceRefresh && cachedPackageList.isNotEmpty() && (now - lastPkgScanMs) < 45_000L) {
            cachedPackageList
        } else {
            val fromPm = SuShell.execLines("pm list packages 2>/dev/null | grep 'com.roblox.clie' | sed 's/package://' | sort")
                .filter { it.startsWith("com.roblox.clie") }
            val fresh = if (fromPm.isNotEmpty()) {
                fromPm
            } else {
                // Fallback to /data/data scan if pm service momentarily hiccups
                SuShell.execLines("for d in /data/data/com.roblox.clie*; do [ -d \"\$d\" ] && basename \"\$d\"; done | sort")
                    .filter { it.startsWith("com.roblox.clie") }
            }
            if (fresh.isNotEmpty()) {
                cachedPackageList = fresh
                lastPkgScanMs = now
                // Prune uninstalled packages from slots map
                val freshSet = fresh.toSet()
                slots.keys.retainAll(freshSet)
                fresh
            } else {
                cachedPackageList
            }
        }
        pkgs.forEach { pkg -> slots.putIfAbsent(pkg, CloneSlot(pkg)) }
        return pkgs.mapNotNull { slots[it] }
    }

    /**
     * Kills ONLY the exact package `pkg` in ~25ms (NEVER `killall -9` AND NEVER 700-fork /proc loops!).
     * Uses `am force-stop $pkg` + `pidof $pkg` verified against exact `/proc/$_pid/cmdline`
     * so sibling clones (`clienv/w/x/y`) are 100% untouched AND root shell never times out!
     */
    fun buildExactStopPackageCmd(pkg: String): String =
        "am force-stop '$pkg' >/dev/null 2>&1; " +
            "for _pid in \$(pidof '$pkg' 2>/dev/null); do " +
            "_p=\$(tr '\\0' '\\n' < \"/proc/\$_pid/cmdline\" 2>/dev/null | head -n 1); " +
            "case \"\$_p\" in '$pkg'|'$pkg':*) kill -9 \"\$_pid\" 2>/dev/null;; esac; " +
            "done"

    /**
     * Reliably kills ALL installed Roblox clones in ~100ms (2 passes of `am force-stop` + `pidof` `kill -9`,
     * so `persistentApp` clones can NEVER survive STOP ALL!).
     */
    fun killAllRobloxInstances(): Int {
        val all = discoverClones(forceRefresh = true)
        if (all.isEmpty()) return 0
        val pkgs = all.map { it.pkg }
        val pkgArgs = pkgs.joinToString(" ") { "'$it'" }
        val forceStops = pkgs.joinToString("; ") { "am force-stop '$it' >/dev/null 2>&1" }
        val killPass = "$forceStops; for _pid in \$(pidof $pkgArgs 2>/dev/null); do kill -9 \"\$_pid\" 2>/dev/null; done"
        SuShell.exec("$killPass; sleep 0.35; $killPass", timeoutMs = 12_000L)
        return all.size
    }

    /**
     * Writes exact App Cloner FloatingApp window bounds into
     * `/data/data/<pkg>/shared_prefs/<pkg>_preferences.xml`.
     *
     * Verified against Rolbox Delta Global APK (`FloatingWindowManager` in `secondary.dex`):
     *   - Primary keys: `app_cloner_current_window_left/top/right/bottom` (activity content rect;
     *     the 40dp App Cloner title bar is drawn ABOVE `top`)
     *   - Original pre-maximize keys: `app_cloner_original_window_left/top/right/bottom`
     *   - Legacy fallback keys: `free_form_window_left/top/right/bottom`
     *
     * MUST be called while the clone process is stopped (`am force-stop`) so
     * `FloatingWindowManager` loads the new rect cleanly in its constructor on launch.
     */
    fun syncAppClonerBounds(pkg: String, bounds: Rect?) {
        val r = bounds ?: run {
            val (rw, rh) = PilotCore.getDisplaySize()
            Rect(4, 96, max(rw, rh) - 4, min(rw, rh) - 6)
        }
        val prefFile = "/data/data/$pkg/shared_prefs/${pkg}_preferences.xml"
        val sh = """
            pref='$prefFile'
            tmp="${'$'}pref.tmp"
            mkdir -p "/data/data/$pkg/shared_prefs"
            {
              printf '<?xml version="1.0" encoding="utf-8" standalone="yes" ?>\n<map>\n'
              if [ -f "${'$'}pref" ]; then
                grep -vE '<\?xml|<map|</map>|name="(app_cloner_(current|original)_window|free_form_window)_(left|top|right|bottom)"' "${'$'}pref" 2>/dev/null
              fi
              printf '    <int name="app_cloner_current_window_left" value="${r.left}" />\n'
              printf '    <int name="app_cloner_current_window_top" value="${r.top}" />\n'
              printf '    <int name="app_cloner_current_window_right" value="${r.right}" />\n'
              printf '    <int name="app_cloner_current_window_bottom" value="${r.bottom}" />\n'
              printf '    <int name="app_cloner_original_window_left" value="${r.left}" />\n'
              printf '    <int name="app_cloner_original_window_top" value="${r.top}" />\n'
              printf '    <int name="app_cloner_original_window_right" value="${r.right}" />\n'
              printf '    <int name="app_cloner_original_window_bottom" value="${r.bottom}" />\n'
              printf '    <int name="free_form_window_left" value="${r.left}" />\n'
              printf '    <int name="free_form_window_top" value="${r.top}" />\n'
              printf '    <int name="free_form_window_right" value="${r.right}" />\n'
              printf '    <int name="free_form_window_bottom" value="${r.bottom}" />\n'
              printf '</map>\n'
            } > "${'$'}tmp" && mv "${'$'}tmp" "${'$'}pref"
            uid=${'$'}(stat -c '%u:%g' "/data/data/$pkg" 2>/dev/null)
            [ -n "${'$'}uid" ] && chown ${'$'}uid "/data/data/$pkg/shared_prefs" "${'$'}pref" 2>/dev/null
            chmod 660 "${'$'}pref" 2>/dev/null
            restorecon "${'$'}pref" 2>/dev/null
        """.trimIndent()
        SuShell.exec(sh)
    }

    data class LiveDisplayInfo(
        val landW: Int,
        val landH: Int,
        val dpi: Int,
        val smallestWidthDp: Int,
        val headerH: Int,
        val statusBarH: Int
    )

    /**
     * Reads LIVE Android display dimensions, `wm density` (Developer Options -> Smallest width),
     * and exact App Cloner FloatingWindowManager `mHeaderHeight = round(dpi * 40 / 160)`.
     * Never relies on stale Service DisplayMetrics after the user changes Smallest width.
     */
    fun getLiveDisplayInfo(ctx: Context? = PilotCore.appCtxRef): LiveDisplayInfo {
        val raw = SuShell.exec(
            "echo '===SIZE==='; wm size 2>/dev/null; " +
                "echo '===DENS==='; wm density 2>/dev/null; " +
                "echo '===DISP==='; dumpsys window displays 2>/dev/null | grep -oE '(app|cur)=[0-9]+x[0-9]+' | head -n 4"
        )
        val sizePart = raw.substringAfter("===SIZE===", "").substringBefore("===DENS===")
        val densPart = raw.substringAfter("===DENS===", "").substringBefore("===DISP===")
        val dispPart = raw.substringAfter("===DISP===", "")

        // Prefer Override size (last match in `wm size`), then `app=`/`cur=`, then WindowManager fallback
        val wmSizeMatch = Regex("""(\d+)x(\d+)""").findAll(sizePart).lastOrNull()
        val appDispMatch = Regex("""app=(\d+)x(\d+)""").find(dispPart) ?: Regex("""cur=(\d+)x(\d+)""").find(dispPart)
        val fallbackPair = PilotCore.getDisplaySize(ctx)

        val rawW = appDispMatch?.groupValues?.get(1)?.toIntOrNull()
            ?: wmSizeMatch?.groupValues?.get(1)?.toIntOrNull()
            ?: fallbackPair.first
        val rawH = appDispMatch?.groupValues?.get(2)?.toIntOrNull()
            ?: wmSizeMatch?.groupValues?.get(2)?.toIntOrNull()
            ?: fallbackPair.second

        // Rolbox Delta Global locks rotation to LANDSCAPE, so FloatingWindowManager.mScreenSize is landscape
        val landW = max(rawW, rawH).coerceAtLeast(640)
        val landH = min(rawW, rawH).coerceAtLeast(360)

        // Read LIVE density DPI from `wm density` (Override density reflects Developer Options -> Smallest width!)
        val wmDpi = Regex("""(\d+)""").findAll(densPart).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
        val ctxDpi = runCatching { ctx?.resources?.displayMetrics?.densityDpi ?: 0 }.getOrDefault(0)
        val dpi = (wmDpi ?: if (ctxDpi > 0) ctxDpi else 240).coerceIn(100, 640)

        val smallestWidthDp = ((landH * 160f) / dpi.toFloat()).roundToInt().coerceAtLeast(240)
        // Exact formula from FloatingWindowManager.dp2px(40f) in secondary.dex: round(densityDpi * 40 / 160)
        val headerH = ((dpi * 40f) / 160f).roundToInt().coerceIn(26, 120)
        // Status bar is 24dp at current live DPI
        val statusBarH = ((dpi * 24f) / 160f).roundToInt().coerceIn(18, 84)

        return LiveDisplayInfo(
            landW = landW,
            landH = landH,
            dpi = dpi,
            smallestWidthDp = smallestWidthDp,
            headerH = headerH,
            statusBarH = statusBarH
        )
    }

    fun getFloatingMetrics(ctx: Context? = PilotCore.appCtxRef): Triple<Float, Int, Int> {
        val info = getLiveDisplayInfo(ctx)
        return Triple(info.dpi / 160f, info.headerH, info.statusBarH)
    }

    /**
     * Computes clean, uniform landscape tile rects (`mRect` content bounds = position AND size)
     * for App Cloner `FloatingApp`, strictly inside the live screen with exact Smallest-Width DPI scaling.
     * Reserves App Cloner's exact 40dp title bar ABOVE every row so rows never overlap and
     * every clone fits 100% inside the visible landscape screen.
     */
    fun computeSmartRects(count: Int, w: Int, h: Int, ctx: Context? = PilotCore.appCtxRef): List<Rect> {
        if (count <= 0) return emptyList()
        val info = getLiveDisplayInfo(ctx)
        val landW = if (w > 100 && h > 100) max(w, h).coerceAtLeast(640) else info.landW
        val landH = if (w > 100 && h > 100) min(w, h).coerceAtLeast(360) else info.landH
        val headerH = info.headerH
        val statusBarH = info.statusBarH

        // App Cloner FloatingWindowManager enforces mMinWidth = dp2px(160f), mMinHeight = dp2px(120f)
        val minW = ((info.dpi * 160f) / 160f).roundToInt().coerceIn(120, (landW - 20).coerceAtLeast(120))
        val minH = ((info.dpi * 120f) / 160f).roundToInt().coerceIn(90, (landH - statusBarH - headerH - 20).coerceAtLeast(90))

        // Keep safe right/bottom padding so windows NEVER touch UGPhone's right sidebar or go off-screen
        val marginL = 8
        val marginR = 12
        val gapX = 10
        val gapY = 8
        val topEdge = statusBarH + 4
        val bottomEdge = landH - 8
        val usableW = (landW - marginL - marginR).coerceAtLeast(minW)
        val usableH = (bottomEdge - topEdge).coerceAtLeast(headerH + minH)

        val rawList = when (count) {
            1 -> {
                val padX = (usableW * 0.04f).roundToInt()
                listOf(Rect(marginL + padX, topEdge + headerH, landW - marginR - padX, bottomEdge))
            }
            2 -> {
                val tileW = ((usableW - gapX) / 2).coerceAtLeast(minW)
                val top = topEdge + headerH
                listOf(
                    Rect(marginL, top, marginL + tileW, bottomEdge),
                    Rect(marginL + tileW + gapX, top, (marginL + tileW * 2 + gapX).coerceAtMost(landW - marginR), bottomEdge)
                )
            }
            3 -> {
                val tileW = ((usableW - gapX) / 2).coerceAtLeast(minW)
                val rowTotalH = (usableH - gapY) / 2
                val r1Top = topEdge + headerH
                val r1Bot = (topEdge + rowTotalH).coerceAtLeast(r1Top + minH)
                val r2Top = (r1Bot + gapY + headerH).coerceAtMost(bottomEdge - minH)
                val botLeft = marginL + ((usableW - tileW) / 2).coerceAtLeast(0)
                listOf(
                    Rect(marginL, r1Top, marginL + tileW, r1Bot),
                    Rect(marginL + tileW + gapX, r1Top, (marginL + tileW * 2 + gapX).coerceAtMost(landW - marginR), r1Bot),
                    Rect(botLeft, r2Top, (botLeft + tileW).coerceAtMost(landW - marginR), bottomEdge)
                )
            }
            4 -> {
                val tileW = ((usableW - gapX) / 2).coerceAtLeast(minW)
                val rowTotalH = (usableH - gapY) / 2
                val r1Top = topEdge + headerH
                val r1Bot = (topEdge + rowTotalH).coerceAtLeast(r1Top + minH)
                val r2Top = (r1Bot + gapY + headerH).coerceAtMost(bottomEdge - minH)
                listOf(
                    Rect(marginL, r1Top, marginL + tileW, r1Bot),
                    Rect(marginL + tileW + gapX, r1Top, (marginL + tileW * 2 + gapX).coerceAtMost(landW - marginR), r1Bot),
                    Rect(marginL, r2Top, marginL + tileW, bottomEdge),
                    Rect(marginL + tileW + gapX, r2Top, (marginL + tileW * 2 + gapX).coerceAtMost(landW - marginR), bottomEdge)
                )
            }
            else -> {
                val cols = if (count <= 6) 3 else 4
                val rows = (count + cols - 1) / cols
                val cellW = ((usableW - gapX * (cols - 1)) / cols).coerceAtLeast(minW)
                val rowTotalH = ((usableH - gapY * (rows - 1)) / rows).coerceAtLeast(headerH + minH)
                (0 until count).map { i ->
                    val r = i / cols
                    val c = i % cols
                    val l = marginL + c * (cellW + gapX)
                    val cellTop = topEdge + r * (rowTotalH + gapY)
                    val t = cellTop + headerH
                    val b = (cellTop + rowTotalH).coerceAtMost(bottomEdge)
                    Rect(l, t, (l + cellW).coerceAtMost(landW - marginR), b)
                }
            }
        }

        return rawList.map { rect ->
            val maxLeft = (landW - minW - marginR).coerceAtLeast(marginL)
            val l = rect.left.coerceIn(marginL, maxLeft)
            val r = rect.right.coerceIn(l + minW, landW - marginR)
            val minTop = headerH + 4
            val maxTop = (landH - minH - 6).coerceAtLeast(minTop)
            val t = rect.top.coerceIn(minTop, maxTop)
            val b = rect.bottom.coerceIn(t + minH, landH - 6)
            Rect(l, t, r, b)
        }
    }

    @Volatile private var windowingResetDone = false

    fun restoreNativeWindowingDefaults(force: Boolean = false) {
        if (windowingResetDone && !force) return
        windowingResetDone = true
        // Keep Android freeform mode explicitly OFF (0) so Android 10 NEVER draws a 2nd white/gray
        // DecorCaptionView ([ □ × ]) bar or double-offsets FloatingApp's lp.x off the right edge.
        SuShell.exec(
            "settings put global enable_freeform_support 0 >/dev/null 2>&1; " +
                "settings put global force_resizable_activities 0 >/dev/null 2>&1; " +
                "settings put global enable_non_resizable_multi_window 0 >/dev/null 2>&1"
        )
    }

    /**
     * Destroys ONLY stale Android 10 FREEFORM stacks (`windowingMode=5`) and resets cached
     * Roblox `TaskRecord`s ONLY for `targetPkgs` — NEVER touching or removing fullscreen stacks
     * of other currently-running Roblox clones!
     */
    fun purgeFreeformStacksAndTasks(targetPkgs: List<String> = emptyList()) {
        restoreNativeWindowingDefaults()
        // Fast pre-check: 99.9% of the time there are ZERO Android freeform stacks once disabled.
        // Avoid running 6+ slow `dumpsys` calls on every single clone launch!
        val stackList = SuShell.exec("am stack list 2>/dev/null")
        val hasAnyFreeform = stackList.contains("windowingMode=5") || stackList.contains("freeform", ignoreCase = true)
        if (!hasAnyFreeform) return

        val targetSet = targetPkgs.toSet()
        val aliveOtherPkgs = listRunningRobloxPackages().filter { it !in targetSet }.toSet()
        val actDump = SuShell.exec("dumpsys activity activities 2>/dev/null")
        val cmds = mutableListOf<String>()

        // Parse FULL multi-line stack blocks in Android 10.
        // ONLY remove FREEFORM (`windowingMode=5`) stacks, NEVER touching stacks of live non-target clones.
        val stackIds = linkedSetOf<Int>()
        var fullscreenStackId: Int? = null
        val idStartRx = Regex("""^(\d+)""")
        for (src in listOf(stackList, actDump)) {
            for (block in src.split(Regex("""Stack(?:\s+id=|\s+#)""")).drop(1)) {
                val sid = idStartRx.find(block.trimStart())?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val isFreeform = block.contains("windowingMode=5") ||
                    block.contains("mWindowingMode=freeform", ignoreCase = true) ||
                    block.contains("freeform", ignoreCase = true)
                val isHome = block.contains("activityType=home", ignoreCase = true) || sid == 0
                if (!isFreeform && !isHome && fullscreenStackId == null && sid > 0) {
                    fullscreenStackId = sid
                }
                if (!isFreeform) continue
                // NEVER touch a stack that contains ANY live surviving sibling clone (check FULL block, not truncated!)
                if (aliveOtherPkgs.any { block.contains(it) }) continue
                stackIds.add(sid)
            }
        }

        val pkgs = if (targetPkgs.isNotEmpty()) targetPkgs else discoverClones().map { it.pkg }.filter { it !in aliveOtherPkgs }
        val taskIds = linkedSetOf<Int>()
        for (pkg in pkgs) {
            PilotCore.findTaskId(pkg)?.let { taskIds.add(it) }
        }

        for (tid in taskIds) {
            if (fullscreenStackId != null && fullscreenStackId !in stackIds) {
                cmds.add("am stack move-task $tid $fullscreenStackId true >/dev/null 2>&1")
            }
            cmds.add("am task set-windowing-mode $tid 1 >/dev/null 2>&1; cmd activity task set-windowing-mode $tid 1 >/dev/null 2>&1")
        }
        for (sid in stackIds) {
            cmds.add("am stack remove $sid >/dev/null 2>&1; cmd activity stack remove $sid >/dev/null 2>&1")
        }
        if (pkgs.isNotEmpty()) {
            val grepPattern = pkgs.joinToString("|") { it.replace(".", "\\.") }
            cmds.add("for f in /data/system_ce/0/recent_tasks/*_task.xml; do [ -f \"\$f\" ] || continue; grep -qE '$grepPattern' \"\$f\" 2>/dev/null && rm -f \"\$f\"; done")
        }

        if (cmds.isNotEmpty()) {
            SuShell.exec(cmds.distinct().joinToString("; "))
            PilotCore.log("[ARRANGE] Purged ${stackIds.size} freeform stack(s), ${taskIds.size} target task(s)")
        }
    }

    /**
     * Ensures the newly launched clone is in a Fullscreen task (`WINDOWING_MODE_FULLSCREEN = 1`)
     * ONLY if `am stack list` shows any freeform stack (`windowingMode=5`).
     */
    fun ensureCloneTaskFullscreen(pkg: String) {
        val stackList = SuShell.exec("am stack list 2>/dev/null")
        if (!stackList.contains("windowingMode=5") && !stackList.contains("freeform", ignoreCase = true)) return
        val tid = PilotCore.findTaskId(pkg) ?: return
        var taskInFreeform = false
        var fsStackId: Int? = null
        val idStartRx = Regex("""^(\d+)""")
        for (block in stackList.split(Regex("""Stack(?:\s+id=|\s+#)""")).drop(1)) {
            val sid = idStartRx.find(block.trimStart())?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val isFreeform = block.contains("windowingMode=5") || block.contains("freeform", ignoreCase = true)
            val isHome = block.contains("activityType=home", ignoreCase = true) || sid == 0
            if (!isFreeform && !isHome && fsStackId == null && sid > 0) {
                fsStackId = sid
            }
            if (isFreeform && (block.contains("taskId=$tid:") || block.contains("taskId=$tid ") || block.contains(pkg))) {
                taskInFreeform = true
            }
        }
        if (!taskInFreeform) return
        val moveCmd = if (fsStackId != null) "am stack move-task $tid $fsStackId true >/dev/null 2>&1; " else ""
        SuShell.exec(
            "${moveCmd}am task set-windowing-mode $tid 1 >/dev/null 2>&1; " +
                "cmd activity task set-windowing-mode $tid 1 >/dev/null 2>&1"
        )
        PilotCore.log("[ARRANGE] Moved ${pkg.removePrefix("com.roblox.")} (#$tid) out of freeform -> stack #$fsStackId")
    }

    /**
     * Converts a Place ID or Roblox URL into Roblox v2.747+ DIRECT-JOIN protocol URI
     * (`roblox://experiences/start?placeId=...`, verified in `classes2.dex` of Rolbox Delta Global).
     * Avoids the old `roblox://placeId=...` bug that stops on the "Experience Details [Join]" Home sheet!
     */
    fun buildPlaceDeepLink(targetRaw: String): String {
        val clean = targetRaw.trim()
        if (clean.isEmpty()) return ""
        if (clean.all { it.isDigit() }) {
            return "roblox://experiences/start?placeId=$clean"
        }
        if (clean.startsWith("roblox://", true) || clean.startsWith("robloxmobile://", true)) {
            return clean
        }
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
            val pidMatch = Regex("""/games/(\d+)""").find(clean)?.groupValues?.get(1)
            val linkCodeMatch = Regex("""[?&](?:privateServerLinkCode|linkCode)=([^&]+)""").find(clean)?.groupValues?.get(1)
            if (!pidMatch.isNullOrEmpty() && !linkCodeMatch.isNullOrEmpty()) {
                return "roblox://experiences/start?placeId=$pidMatch&linkCode=$linkCodeMatch"
            }
            if (!pidMatch.isNullOrEmpty() && !clean.contains("/share", true)) {
                return "roblox://experiences/start?placeId=$pidMatch"
            }
            // Keep `/share?code=...&type=Server` URLs intact — ActivityProtocolLaunch handles www.roblox.com/share directly
            return clean
        }
        val resolved = resolveGameOrTarget(clean)
        return if (resolved.all { it.isDigit() } && resolved.isNotEmpty()) {
            "roblox://experiences/start?placeId=$resolved"
        } else ""
    }

    /**
     * Launches a Roblox clone directly into its target experience via `ActivityProtocolLaunch`
     * (verified in Rolbox Delta Global `AndroidManifest.xml`), checking `am start` output text
     * rather than just exit code (Android 10 `am` often returns exit code 0 even on errors!).
     */
    fun buildDirectLaunchShell(pkg: String, deepLink: String): String {
        val safeUri = deepLink.replace("'", "")
        return if (safeUri.isNotBlank()) {
            "out=\$(am start -n '$pkg/com.roblox.client.ActivityProtocolLaunch' -a android.intent.action.VIEW -d '$safeUri' 2>&1); " +
                "case \"\$out\" in *Error*|*Exception*|*unable*|*does\\ not\\ exist*) " +
                "am start -p '$pkg' -a android.intent.action.VIEW -d '$safeUri' >/dev/null 2>&1;; esac"
        } else {
            "out=\$(am start -n '$pkg/com.roblox.client.startup.ActivitySplash' -a android.intent.action.MAIN -c android.intent.category.LAUNCHER 2>&1); " +
                "case \"\$out\" in *Error*|*Exception*|*unable*|*does\\ not\\ exist*) " +
                "monkey -p '$pkg' -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1;; esac"
        }
    }

    private fun buildFullscreenLaunchShell(pkg: String, deepLink: String): String =
        buildDirectLaunchShell(pkg, deepLink)

    fun arrangeSmartLayout(ctx: Context, ensureLaunched: Boolean = false): Int {
        val info = getLiveDisplayInfo(ctx)
        val runningPkgs = listRunningRobloxPackages()

        val activeClones = discoverClones()
            .filter {
                !it.paused &&
                    it.status != "LOGGED_OUT" &&
                    it.status != "REVOKED" &&
                    !isSlotLockedLoggedOut(ctx, it.pkg) &&
                    (hasLoggedInAccount(ctx, it.pkg, fastCheck = true) || it.pkg in runningPkgs)
            }
            .sortedBy { it.pkg }
        if (activeClones.isEmpty()) return 0

        // Purge any stale Android 10 freeform stacks/tasks BEFORE relaunching
        purgeFreeformStacksAndTasks(activeClones.map { it.pkg })

        val cfg = loadConfig(ctx)
        val rects = computeSmartRects(activeClones.size, info.landW, info.landH, ctx)
        var positionedCount = 0

        PilotCore.log(
            "[ARRANGE] Screen ${info.landW}x${info.landH} | dpi=${info.dpi} (sw=${info.smallestWidthDp}dp, bar=${info.headerH}px) -> tiling ${activeClones.size} clone(s)"
        )

        // Stop all active clones first so FloatingWindowManager cannot overwrite XML on exit
        val toStop = activeClones.filter { it.pkg in runningPkgs }
        if (toStop.isNotEmpty()) {
            SuShell.exec(toStop.joinToString("; ") { buildExactStopPackageCmd(it.pkg) } + "; sleep 0.35")
            purgeFreeformStacksAndTasks(activeClones.map { it.pkg })
        }

        // Write exact position + size to every clone's FloatingWindowManager SharedPreferences
        // (kill again right before writing in case persistentApp respawned a process)
        activeClones.forEachIndexed { idx, slot ->
            val r = rects[idx]
            slot.targetBounds = r
            SuShell.exec(buildExactStopPackageCmd(slot.pkg))
            syncAppClonerBounds(slot.pkg, r)
            val verify = PilotCore.readAppClonerSavedBounds(slot.pkg)
            PilotCore.log("[ARRANGE] ${slot.pkg.removePrefix("com.roblox.")} -> target=[${r.left},${r.top},${r.right},${r.bottom}] (${r.width()}x${r.height()}) saved=$verify")
        }

        // Relaunch running clones (or all active clones when ensureLaunched=true) into exact size & position
        activeClones.forEachIndexed { idx, slot ->
            val shouldLaunch = (slot.pkg in runningPkgs) || ensureLaunched
            if (shouldLaunch) {
                val deepLink = buildLaunchUri(cfg, slot)
                SuShell.exec(buildFullscreenLaunchShell(slot.pkg, deepLink))
                slot.lastLaunchMs = System.currentTimeMillis()
                slot.lastPingMs = 0L
                slot.reportedOnline = false
                slot.gameState = "Arranging..."
                positionedCount++
                runCatching { Thread.sleep(850L) }
                ensureCloneTaskFullscreen(slot.pkg)
            } else {
                positionedCount++
            }
        }
        PilotCore.log("[ARRANGE] Applied exact size & position to $positionedCount/${activeClones.size} clone(s)")
        return positionedCount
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

    internal fun checkRobloxPresence(slot: CloneSlot, requireAuth: Boolean = false): Int {
        if (slot.username.isBlank()) return -1
        if (slot.userId <= 0L) slot.userId = resolveUserId(slot.username)
        if (slot.userId <= 0L) return -1

        val cachedCookie = cookieCheckCache[slot.pkg]?.first.orEmpty()
        val cookie = if (cachedCookie.length >= 40) cachedCookie else extractCookieWithWalFallback(slot.pkg)
        if (requireAuth && cookie.length < 40) return -1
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

    fun readDiskAccountWithMtime(pkg: String): Triple<String, Long, Long> {
        val raw = SuShell.exec(
            "m=0; for p in " +
                "'/data/data/$pkg/files/appData/LocalStorage/appStorage.json' " +
                "'/data/data/$pkg/files/LocalStorage/appStorage.json' " +
                "'/data/data/$pkg/app_webview/Default/Network/Cookies' " +
                "'/data/data/$pkg/app_webview/Default/Network/Cookies-wal' " +
                "'/data/data/$pkg/app_webview/Default/Cookies'; do " +
                "t=\$(stat -c '%Y' \"\$p\" 2>/dev/null || echo 0); " +
                "case \"\$t\" in ''|*[!0-9]*) t=0;; esac; " +
                "[ \"\$t\" -gt \"\$m\" ] && m=\"\$t\"; done; " +
                "echo \"__MTIME__:\$m\"; " +
                "cat '/data/data/$pkg/files/appData/LocalStorage/appStorage.json' '/data/data/$pkg/files/LocalStorage/appStorage.json' 2>/dev/null; " +
                "grep -rnEI 'UserName|Username|DisplayName|UserId|userId' '/data/data/$pkg/shared_prefs/' 2>/dev/null | head -n 30"
        )
        val mtimeSec = Regex("""__MTIME__:(\d+)""").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val userRx = Regex("""(?:UserName|Username)["'>:\s]+([a-zA-Z0-9_]{3,20})""")
        val idRx = Regex("""(?:UserId|userId)["'>:\s]+(-?\d+)""")
        val badUsers = setOf("null", "none", "true", "false", "unknown", "empty")
        val user = userRx.findAll(raw)
            .map { it.groupValues[1] }
            .firstOrNull { it.lowercase() !in badUsers }
            .orEmpty()
        val uid = idRx.findAll(raw)
            .mapNotNull { it.groupValues[1].toLongOrNull() }
            .firstOrNull { it > 0L }
            ?: 0L
        return Triple(user, uid, mtimeSec)
    }

    fun readDiskAccount(pkg: String): Pair<String, Long> {
        val (u, id, _) = readDiskAccountWithMtime(pkg)
        return u to id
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
            SuShell.exec(buildExactStopPackageCmd(pkg))
            val label = knownUser.ifBlank { pkg.removePrefix("com.roblox.") }
            PilotCore.log("[LOGOUT] $label ($reason) — killed ${pkg.removePrefix("com.roblox.")} & removed from console")
            // Killing the top clone can cause Android 10 to resume MainActivity on top of surviving clones;
            // immediately bring all remaining live Roblox clones back in front!
            Thread {
                runCatching {
                    Thread.sleep(450L)
                    PilotCore.restoreAllMinimizedClones()
                }
            }.apply { isDaemon = true; start() }
            if (wasLiveOrRunning && knownUser.isNotBlank()) {
                val nowAlert = System.currentTimeMillis()
                val prevAlert = lastLogoutAlertMs[pkg] ?: 0L
                if ((nowAlert - prevAlert) >= 900_000L) {
                    lastLogoutAlertMs[pkg] = nowAlert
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

    /**
     * Clean, zero-loop account checker:
     * - Once a clone is CONFIRMED logged out (3x explicit Roblox 401/403 on low-RAM login screen,
     *   or wiped/no session), it is locked in `confirmedLoggedOutLocks` and COMPLETELY REMOVED from
     *   Auto-Rejoiner so it is NEVER re-opened or killed in a loop!
     * - Never falsely marks a logged-in account logged out when cookies are unreadable/encrypted.
     * - Auto-unlocks immediately when you genuinely log an account back in (live Lua ping, new
     *   valid HTTP-200 cookie, or clone manually opened >= 500MB with updated appStorage.json).
     */
    fun hasLoggedInAccount(ctx: Context, pkg: String, fastCheck: Boolean = false): Boolean {
        val slot = slots.getOrPut(pkg) { CloneSlot(pkg) }
        val hp = ctx.applicationContext.getSharedPreferences("pilot_hist", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()

        // If the Lua bridge JUST pinged from inside this live game, the account is 100% logged in!
        if (slot.username.isNotBlank() && slot.lastPingMs > 0L && (now - slot.lastPingMs) < 90_000L) {
            clearLoggedOutLock(ctx, pkg)
            slot.logoutStrikes = 0
            slot.lastLogoutStrikeMs = 0L
            if (!slot.paused) slot.status = "ACTIVE"
            return true
        }

        ensureLoggedOutLocksLoaded(ctx)
        val rawCandidates = SessionVault.extractCookieCandidates(pkg)
        val (diskUser, diskUid, storageMtimeSec) = readDiskAccountWithMtime(pkg)
        val histUser = hp.getString(pkg, "").orEmpty()
        val hasDiskSession = diskUser.isNotEmpty() && diskUid > 0L

        // Permanently exclude CONFIRMED logged-out clones from Auto-Rejoiner until a genuinely NEW login!
        val lockedFp = confirmedLoggedOutLocks[pkg]
        if (lockedFp != null) {
            val parts = lockedFp.split('|')
            val lockedUser = parts.getOrNull(0).orEmpty()
            val lockedCookieFp = parts.getOrNull(2).orEmpty()
            val lockedMtime = parts.getOrNull(3)?.toLongOrNull() ?: 0L
            val curCookieFp = cookieFingerprint(rawCandidates.firstOrNull().orEmpty())
            val diskUpdated = storageMtimeSec > 0L && lockedMtime > 0L && storageMtimeSec > lockedMtime
            val userChanged = diskUser.isNotEmpty() && !diskUser.equals(lockedUser, ignoreCase = true)
            val cookieChanged = curCookieFp.isNotEmpty() && curCookieFp != lockedCookieFp

            // Fast exit: nothing changed on disk since logout -> stay cleanly excluded (0ms, zero relaunch!)
            if (fastCheck || (!diskUpdated && !userChanged && !cookieChanged)) {
                if (slot.status != "LOGGED_OUT") {
                    slot.status = "LOGGED_OUT"
                    slot.gameState = "Logged Out"
                    if (slot.username.isBlank()) slot.username = diskUser.ifEmpty { histUser }
                }
                return false
            }

            // Something changed on disk — verify a genuinely valid login before unlocking!
            var unlockedUser: String? = null
            var unlockedCookie = ""
            for (cand in rawCandidates) {
                val out = SessionVault.validateCookieDetailed(cand)
                if (out.status == SessionVault.CookieStatus.VALID && out.username.isNotEmpty()) {
                    unlockedUser = out.username
                    unlockedCookie = cand
                    break
                }
            }
            val liveRssNow = if (unlockedUser == null && hasDiskSession) readLiveRssMb(pkg) else 0
            val unlockedByManualOpen = unlockedUser == null && hasDiskSession &&
                liveRssNow >= 500 && (diskUpdated || userChanged)

            if (unlockedUser != null) {
                clearLoggedOutLock(ctx, pkg)
                revokedCookies.remove(cookieFingerprint(unlockedCookie))
                cookieCheckCache[pkg] = Triple(unlockedCookie, unlockedUser, now)
                PilotCore.log("[REJOINER] Detected NEW valid login for $unlockedUser (${pkg.removePrefix("com.roblox.")}) -> unlocking slot!")
            } else if (unlockedByManualOpen) {
                clearLoggedOutLock(ctx, pkg)
                PilotCore.log("[REJOINER] Detected active manual login for $diskUser (${pkg.removePrefix("com.roblox.")}, ${liveRssNow}MB) -> unlocking slot!")
            } else {
                // Still revoked / not validly logged in -> update lock mtime & stay excluded!
                markLoggedOutLock(ctx, pkg, diskUser, diskUid, rawCandidates.firstOrNull().orEmpty(), storageMtimeSec)
                slot.status = "LOGGED_OUT"
                slot.gameState = "Logged Out"
                return false
            }
        }

        val candidates = rawCandidates
        val cached = cookieCheckCache[pkg]
        var cookie = candidates.firstOrNull { cached != null && it == cached.first }
            ?: candidates.firstOrNull().orEmpty()

        if (cookie.length >= 40 || hasDiskSession) {
            val cachedOk = cookie.length >= 40 && cached != null && cached.first == cookie && (now - cached.third) < 300_000L
            val skipNet = fastCheck || cookie.length < 40 || cachedOk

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
                slot.logoutStrikes++
                if (slot.status == "ACTIVE" && slot.logoutStrikes < 3) {
                    return true
                }
                slot.logoutStrikes = 0
                markLoggedOutLock(ctx, pkg, diskUser, diskUid, rawCandidates.firstOrNull().orEmpty(), storageMtimeSec)
                SessionVault.deleteVault(ctx, pkg)
                val knownUser = diskUser.ifEmpty { slot.username }.ifEmpty { histUser }
                handleCloneLoggedOut(ctx, slot, knownUser, emptySlot = false, reason = "Session expired or logged out")
                return false
            }

            var pendingRevokeStrike = false
            if (explicitRevoked && hasDiskSession) {
                // Only confirm logout when running >= 45s on true low-RAM login screen (< 450MB),
                // no live Lua ping, not in-game by Roblox Presence, confirmed 3x spaced >= 30s apart.
                cookieCheckCache.remove(pkg)
                if (diskUser.isNotEmpty() && slot.username.isBlank()) slot.username = diskUser
                if (diskUid > 0L && slot.userId <= 0L) slot.userId = diskUid
                val liveRss = readLiveRssMb(pkg)
                if (liveRss > 0) slot.memMb = liveRss
                val hasLivePing = slot.lastPingMs > 0L && (now - slot.lastPingMs) < 180_000L
                val runningLongEnough = liveRss > 0 && slot.lastLaunchMs > 0L && (now - slot.lastLaunchMs) >= 45_000L
                val stuckOnLoginScreenRam = runningLongEnough && liveRss < 450
                val isInGamePresence = !hasLivePing && stuckOnLoginScreenRam && slot.username.isNotBlank() &&
                    checkRobloxPresence(slot, requireAuth = false) == 2
                if (hasLivePing || !stuckOnLoginScreenRam || isInGamePresence) {
                    slot.logoutStrikes = 0
                    slot.lastLogoutStrikeMs = 0L
                } else {
                    if (slot.lastLogoutStrikeMs == 0L || (now - slot.lastLogoutStrikeMs) >= 30_000L) {
                        slot.logoutStrikes++
                        slot.lastLogoutStrikeMs = now
                    }
                    if (slot.logoutStrikes >= 3) {
                        slot.logoutStrikes = 0
                        slot.lastLogoutStrikeMs = 0L
                        markLoggedOutLock(ctx, pkg, diskUser, diskUid, rawCandidates.firstOrNull().orEmpty(), storageMtimeSec)
                        SessionVault.deleteVault(ctx, pkg)
                        val knownUser = diskUser.ifEmpty { slot.username }.ifEmpty { histUser }
                        handleCloneLoggedOut(ctx, slot, knownUser, emptySlot = false, reason = "Account signed out (cookies revoked, ${liveRss}MB — removed from rejoin)")
                        return false
                    }
                    pendingRevokeStrike = true
                }
            }

            val resolvedUser = netUser?.takeIf { it.isNotEmpty() }
                ?: diskUser.ifEmpty { slot.username }.ifEmpty { histUser }

            if (resolvedUser.isNotEmpty()) {
                val prevStatus = slot.status
                if (!pendingRevokeStrike) slot.logoutStrikes = 0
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
                if (!fastCheck && cookie.length >= 40 && !explicitRevoked) {
                    SessionVault.snapshot(ctx, pkg, resolvedUser)
                }
                return true
            }
        } else {
            cookieCheckCache.remove(pkg)
        }

        // Only attempt Vault restore when Auto-Rejoiner is running and no cookie/disk session exists
        if (cookie.length < 40 && !hasDiskSession && isRunning() && !pausedGlobal.get() && !DeltaKeyWatcher.isFetching()) {
            val (res, restoredUser) = SessionVault.tryRestore(ctx, pkg)
            when (res) {
                SessionVault.RestoreResult.RESTORED -> {
                    slot.logoutStrikes = 0
                    slot.username = restoredUser
                    if (!slot.paused) slot.status = "ACTIVE"
                    if (slot.gameState == "Logged Out" || slot.gameState == "Empty") {
                        slot.gameState = "Ready"
                    }
                    PilotCore.onSlotsChanged?.invoke()
                    return true
                }
                SessionVault.RestoreResult.REVOKED -> {
                    slot.logoutStrikes++
                    if (slot.status == "ACTIVE" && slot.logoutStrikes < 3) {
                        return true
                    }
                    slot.logoutStrikes = 0
                    val knownUser = histUser.ifEmpty { diskUser }.ifEmpty { slot.username }
                    handleCloneLoggedOut(ctx, slot, knownUser, emptySlot = false, reason = "Session logged out / revoked")
                    return false
                }
                SessionVault.RestoreResult.NO_BACKUP -> Unit
            }
        }

        // Require 3 consecutive failed session reads for an ACTIVE slot so a mid-write lock on
        // appStorage.json / Cookies SQLite never falsely kills a live running Roblox clone!
        if (slot.status == "ACTIVE" && slot.username.isNotBlank()) {
            slot.logoutStrikes++
            if (slot.logoutStrikes < 3) {
                return true
            }
        }
        slot.logoutStrikes = 0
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
        restoreNativeWindowingDefaults()
        deployBridgeLua(ctx, loadConfig(ctx))
        val uri = buildPlaceDeepLink(placeId)
        SuShell.exec(buildExactStopPackageCmd(pkg) + "; sleep 0.25")
        val targetRect = slots[pkg]?.targetBounds
        if (targetRect != null) {
            syncAppClonerBounds(pkg, targetRect)
        }
        SuShell.exec(buildDirectLaunchShell(pkg, uri))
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
        state: String = "",
        uid: Long = 0L
    ): String {
        val now = System.currentTimeMillis()
        lastAnyBridgePingMs = now
        lastPingUser = user
        lastPingPlaceId = placeId
        // A live Lua bridge ping proves Delta is now keyed — auto-clear pending link, sync 23h key timer & auto-unpause Delta wait!
        if (DeltaKeyWatcher.hasPendingSentLink(ctx)) {
            DeltaKeyWatcher.clearPendingSentLink(ctx)
        }
        DeltaKeyWatcher.syncTimerFromLiveBridgeIfUnset(ctx)
        if (pausedForDelta.get() && !DeltaKeyWatcher.isFetching()) {
            setPausedForDelta(false)
            PilotCore.log("[SELF-HEAL] Live Lua ping from $user -> auto-resumed Rejoiner!")
            PilotCore.onSlotsChanged?.invoke()
        }

        val matched = slots.values.firstOrNull { it.username.equals(user, ignoreCase = true) }
            ?: (if (uid > 0L) slots.values.firstOrNull { it.userId == uid } else null)
            ?: slots.values.firstOrNull { it.username.isBlank() }
            // Fallback: if a running slot had a stale/DisplayName username and hasn't pinged yet, bind it instead of dropping pings!
            ?: slots.values.filter { !it.paused && it.memMb >= 220 && (it.lastPingMs < it.lastLaunchMs || (now - it.lastPingMs) > 60_000L) }
                .minByOrNull { it.pkg }
        if (matched != null) {
            clearLoggedOutLock(ctx, matched.pkg)
            val prevPlace = matched.placeId
            matched.username = user
            if (uid > 0L) matched.userId = uid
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
        return """{"ok":true,"fpsOpt":${cfg.fpsOptimization},"render3dOff":$want3dOff,"antiAfk":${cfg.antiAfk},"capture":$wantCapture}"""
    }

    fun onBridgeTeleport(user: String) {
        val slot = slots.values.firstOrNull { it.username.equals(user, ignoreCase = true) } ?: return
        val now = System.currentTimeMillis()
        slot.lastTeleportAtMs = now
        slot.teleportGraceUntilMs = now + 180_000L
        slot.lastCpuTicks = -1L
        slot.frozenTicks = 0
        slot.zeroFpsPings = 0
        slot.notInGameChecks = 0
        slot.dcModalStrikes = 0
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
        "260" -> "Error Code 260 — Connection timed out / failed to receive server data"
        "262" -> "Error Code 262 — Error sending/loading player data"
        "266" -> "Error Code 266 — Connection timed out (network hiccup)"
        "267" -> "Error Code 267 — Kicked from experience (Failed Data Load / Game Script / Moderator Kick)"
        "268" -> "Error Code 268 — Kicked for unexpected client behavior (10m cooldown)"
        "273" -> "Error Code 273 — Same account launched from another device"
        "274" -> "Error Code 274 — Game server shut down / maintenance"
        "277" -> "Error Code 277 — Lost connection to Roblox game server"
        "278" -> "Error Code 278 — Kicked due to 20-minute inactivity (AFK)"
        "279" -> "Error Code 279 — Failed to connect to game server (timeout / ID=17)"
        "280" -> "Error Code 280 — Roblox client version is out of date"
        "291" -> "Error Code 291 — Player removed from DataModel / kicked"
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
     * Checks recent Android logcat ONLY for this clone's exact PID (prevents cross-clone false
     * positives where Clone 1's old disconnect log would falsely trigger Clone 2 & Clone 3!).
     */
    private val REAL_DISCONNECT_CODES = setOf(
        "256", "260", "262", "264", "266", "267", "268", "272", "273", "274", "275",
        "277", "278", "279", "280", "284", "285", "290", "291", "292", "304",
        "517", "522", "523", "524", "528", "529", "610", "769", "770", "771", "772", "773"
    )

    private fun detectOnScreenErrorForSlot(pkg: String, pid: Int = 0, launchMs: Long = 0L): Pair<String, String>? {
        val resolvedPid = if (pid > 0) pid else {
            SuShell.exec("pidof $pkg 2>/dev/null").trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull() ?: 0
        }
        val errCodeRx = Regex(
            """(?:Error\s*Code|ErrorCode|error_code|disconnect\s+with\s+reason|disconnectWithReason)["':=\s(]+(\d{3,4})""",
            RegexOption.IGNORE_CASE
        )

        // 1. Check per-PID Android logcat (strict explicit Error Code ONLY — NEVER random asset/sound warnings!)
        if (resolvedPid > 0) {
            val out = SuShell.exec(
                "logcat -d --pid=$resolvedPid -t 150 2>/dev/null | grep -iE 'Error Code:|ErrorCode|disconnect with reason|TeleportInitFailed|ShowErrorWindow' | tail -n 8",
                timeoutMs = 5_000L
            )
            if (out.isNotBlank()) {
                val code = errCodeRx.findAll(out).lastOrNull()?.groupValues?.get(1).orEmpty()
                if (code in REAL_DISCONNECT_CODES) {
                    val line = out.lines().lastOrNull { it.contains(code) }.orEmpty().take(160)
                    return code to line
                }
            }
        }

        // 2. Check Roblox's own internal `.log` file (last 220 lines!) modified >= 5s AFTER this clone launched.
        //    Matches real disconnect codes & modal messages while STILL ignoring harmless rbxassetid asset warnings!
        val launchEpochSec = if (launchMs > 0L) (launchMs / 1000L) + 5L else 0L
        val logOut = SuShell.exec(
            "f=\$(ls -t '/data/data/$pkg/files/appData/logs/'*.log '/storage/emulated/0/Android/data/$pkg/files/logs/'*.log 2>/dev/null | head -n 1); " +
                "if [ -n \"\$f\" ]; then " +
                "mt=\$(stat -c %Y \"\$f\" 2>/dev/null || echo 0); " +
                "if [ \"\$mt\" -ge $launchEpochSec ]; then " +
                "tail -n 220 \"\$f\" 2>/dev/null | grep -iE 'Error Code:|ErrorCode|disconnect with reason|Game failed to load|You have been kicked|You were kicked|missing or corrupted files|Lost connection due to|Connection lost|Failed to connect to the Game|game is already full|Same account launched|Server has shut down|idle for 20 minutes|disconnected from the game|please rejoin' | grep -viE 'rbxassetid|http://|https://' | tail -n 8; " +
                "fi; fi",
            timeoutMs = 5_000L
        )
        if (logOut.isNotBlank()) {
            val code = errCodeRx.findAll(logOut).lastOrNull()?.groupValues?.get(1).orEmpty()
            if (code in REAL_DISCONNECT_CODES) {
                val line = logOut.lines().lastOrNull { it.contains(code) }.orEmpty().take(160)
                return code to line
            }
            if (logOut.contains("Game failed to load", ignoreCase = true) ||
                logOut.contains("You have been kicked", ignoreCase = true) ||
                logOut.contains("You were kicked", ignoreCase = true) ||
                logOut.contains("game is already full", ignoreCase = true) ||
                logOut.contains("missing or corrupted files", ignoreCase = true) ||
                logOut.contains("Lost connection due to", ignoreCase = true) ||
                logOut.contains("Connection lost", ignoreCase = true) ||
                logOut.contains("Failed to connect to the Game", ignoreCase = true) ||
                logOut.contains("Server has shut down", ignoreCase = true) ||
                logOut.contains("idle for 20 minutes", ignoreCase = true) ||
                logOut.contains("please rejoin", ignoreCase = true)
            ) {
                val line = logOut.lines().lastOrNull().orEmpty().take(160)
                val inferred = when {
                    logOut.contains("corrupted", ignoreCase = true) -> "304"
                    logOut.contains("20 minutes", ignoreCase = true) -> "278"
                    logOut.contains("Failed to connect", ignoreCase = true) -> "279"
                    logOut.contains("Lost connection", ignoreCase = true) || logOut.contains("Connection lost", ignoreCase = true) -> "277"
                    logOut.contains("shut down", ignoreCase = true) -> "274"
                    else -> "267"
                }
                return inferred to line
            }
        }
        return null
    }

    /**
     * Live visual detector for Roblox's centered gray "Disconnected" modal (`#393B3D`) with a
     * solid bright-white `[ Leave ]` or `[ Reconnect ]` button (catches Error 267 "Game failed
     * to load", Error 277/278/279/524/529 EVEN when `pilot_bridge.lua` never loaded!).
     * Empirically verified on real screenshots: Disconnected modal scores gray=0.90, whiteMax=1.00;
     * healthy in-game & Delta Welcome Back clones score gray=0.00-0.01, whiteMax=0.00.
     */
    private fun detectDisconnectedModalInBitmap(bmp: android.graphics.Bitmap, box: Rect): Boolean {
        val bL = box.left.coerceIn(0, bmp.width - 2)
        val bT = box.top.coerceIn(0, bmp.height - 2)
        val bR = box.right.coerceIn(bL + 2, bmp.width)
        val bB = box.bottom.coerceIn(bT + 2, bmp.height)
        val bW = bR - bL
        val bH = bB - bT
        if (bW < 180 || bH < 100) return false

        val step = if (bW >= 700 || bH >= 400) 4 else 2
        val cx1 = bL + (bW * 0.25f).toInt()
        val cx2 = bL + (bW * 0.75f).toInt()
        val cy1 = bT + (bH * 0.14f).toInt()
        val cy2 = bT + (bH * 0.68f).toInt()
        var grayCount = 0
        var grayTot = 0
        var y = cy1
        while (y <= cy2) {
            var x = cx1
            while (x <= cx2) {
                val px = bmp.getPixel(x, y)
                val r = android.graphics.Color.red(px)
                val g = android.graphics.Color.green(px)
                val b = android.graphics.Color.blue(px)
                grayTot++
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                if (r in 46..74 && (maxC - minC) <= 9) grayCount++
                x += step
            }
            y += step
        }
        val grayRatio = if (grayTot > 0) grayCount.toFloat() / grayTot.toFloat() else 0f
        if (grayRatio < 0.60f) return false

        val wy1 = bT + (bH * 0.66f).toInt()
        val wy2 = (bT + (bH * 0.94f).toInt()).coerceAtMost(bB - 1)
        val wx1 = bL + (bW * 0.24f).toInt()
        val wx2 = bL + (bW * 0.76f).toInt()
        val rx1 = bL + (bW * 0.50f).toInt()
        val rx2 = bL + (bW * 0.75f).toInt()

        var whiteRows = 0
        var bestFullWhite = 0f
        var bestRightWhite = 0f
        var wy = wy1
        while (wy <= wy2) {
            var wFull = 0
            var tFull = 0
            var wRight = 0
            var tRight = 0
            var wx = wx1
            while (wx <= wx2) {
                val px = bmp.getPixel(wx, wy)
                val isWhite = android.graphics.Color.red(px) >= 225 &&
                    android.graphics.Color.green(px) >= 225 &&
                    android.graphics.Color.blue(px) >= 225
                tFull++
                if (isWhite) wFull++
                if (wx in rx1..rx2) {
                    tRight++
                    if (isWhite) wRight++
                }
                wx += 2
            }
            val fullFrac = if (tFull > 0) wFull.toFloat() / tFull.toFloat() else 0f
            val rightFrac = if (tRight > 0) wRight.toFloat() / tRight.toFloat() else 0f
            if (fullFrac > bestFullWhite) bestFullWhite = fullFrac
            if (rightFrac > bestRightWhite) bestRightWhite = rightFrac
            if (fullFrac >= 0.78f || rightFrac >= 0.78f) whiteRows++
            wy += 2
        }
        val totalScanRows = max(1, (wy2 - wy1) / 2)
        val whiteRowFrac = whiteRows.toFloat() / totalScanRows.toFloat()
        return (bestFullWhite >= 0.80f || bestRightWhite >= 0.80f) && whiteRowFrac >= 0.14f
    }

    /**
     * Detects Roblox Light-Mode Home screen (`#FFFFFF` / `#F2F4F5` white background & friend strip)
     * inside a clone's content box — empirically verified: Home scores 0.494 white / 0.485 whiteRows,
     * while live 3D game screens score 0.000 / 0.000!
     */
    private fun detectRobloxLightHomeInBitmap(bmp: android.graphics.Bitmap, box: Rect): Boolean {
        val bL = box.left.coerceIn(0, bmp.width - 2)
        val bT = box.top.coerceIn(0, bmp.height - 2)
        val bR = box.right.coerceIn(bL + 2, bmp.width)
        val bB = box.bottom.coerceIn(bT + 2, bmp.height)
        val bW = bR - bL
        val bH = bB - bT
        if (bW < 180 || bH < 100) return false

        var white = 0
        var tot = 0
        var whiteRows = 0
        var totRows = 0
        var y = bT
        while (y < bB) {
            var rw = 0
            var rt = 0
            var x = bL
            while (x < bR) {
                val px = bmp.getPixel(x, y)
                val r = android.graphics.Color.red(px)
                val g = android.graphics.Color.green(px)
                val b = android.graphics.Color.blue(px)
                tot++
                rt++
                if (r >= 232 && g >= 232 && b >= 232) {
                    white++
                    rw++
                }
                x += 4
            }
            totRows++
            if (rt > 0 && rw.toFloat() / rt.toFloat() >= 0.45f) whiteRows++
            y += 4
        }
        val whitePct = if (tot > 0) white.toFloat() / tot.toFloat() else 0f
        val whiteRowFrac = if (totRows > 0) whiteRows.toFloat() / totRows.toFloat() else 0f
        return whitePct >= 0.34f && whiteRowFrac >= 0.32f
    }

    /**
     * Zero-extra-dumpsys visual scan: captures ONE shared screen bitmap (ONLY called when at least 1
     * clone is silent/unpinged!) and reuses pre-parsed `liveBoundsMap` (0 WindowManager locks inside loop!).
     * Never aborts just because `MainActivity` sits underneath floating Roblox overlay windows!
     */
    private fun scanClonesShowingDisconnectedModal(
        ctx: Context,
        allLiveCandidates: List<CloneSlot>,
        unpingedPkgs: Set<String>,
        liveBoundsMap: Map<String, Rect> = emptyMap()
    ): Pair<Set<String>, Pair<Set<String>, Set<String>>> {
        val emptyRes = emptySet<String>() to (emptySet<String>() to emptySet<String>())
        if (allLiveCandidates.isEmpty() || PilotCore.screenshotInProgress) return emptyRes
        val ts = System.nanoTime()
        val tmpPath = "/data/local/tmp/pilot_dcscan_$ts.png"
        val localFile = File(ctx.cacheDir, "dcscan_$ts.png")
        try {
            SuShell.exec(
                "rm -f '$tmpPath'; (screencap -p '$tmpPath' 2>/dev/null || screencap -p > '$tmpPath' 2>/dev/null); " +
                    "if [ -s '$tmpPath' ]; then cp '$tmpPath' '${localFile.absolutePath}' && chmod 666 '${localFile.absolutePath}'; fi; " +
                    "rm -f '$tmpPath'",
                timeoutMs = 8_000L
            )
            if (!localFile.exists() || localFile.length() < 1024L) return emptyRes
            val bmp = android.graphics.BitmapFactory.decodeFile(localFile.absolutePath) ?: return emptyRes
            try {
                val dcHits = HashSet<String>()
                val homeNudgeHits = HashSet<String>()
                val homeRejoinHits = HashSet<String>()
                for (slot in allLiveCandidates) {
                    val liveBox = liveBoundsMap[slot.pkg]
                    val targetBox = slot.targetBounds
                    val liveLooksFull = liveBox != null &&
                        liveBox.width() >= (bmp.width * 0.88f).toInt() &&
                        liveBox.height() >= (bmp.height * 0.88f).toInt()
                    val box = when {
                        allLiveCandidates.size >= 2 && liveLooksFull && targetBox != null -> targetBox
                        liveBox != null -> liveBox
                        targetBox != null -> targetBox
                        else -> continue
                    }
                    if (detectDisconnectedModalInBitmap(bmp, box)) {
                        slot.dcModalStrikes++
                        slot.homeScreenStrikes = 0
                        if (slot.dcModalStrikes >= 2) {
                            dcHits.add(slot.pkg)
                            slot.dcModalStrikes = 0
                        }
                        continue
                    } else {
                        slot.dcModalStrikes = 0
                    }

                    if (slot.pkg in unpingedPkgs && detectRobloxLightHomeInBitmap(bmp, box)) {
                        slot.homeScreenStrikes++
                        slot.gameState = "Roblox Home (${slot.memMb}MB)"
                        slot.reportedOnline = false
                        if (slot.homeScreenStrikes == 1) {
                            homeNudgeHits.add(slot.pkg)
                        } else if (slot.homeScreenStrikes >= 2) {
                            homeRejoinHits.add(slot.pkg)
                            slot.homeScreenStrikes = 0
                        }
                    } else {
                        slot.homeScreenStrikes = 0
                    }
                }
                return dcHits to (homeNudgeHits to homeRejoinHits)
            } finally {
                bmp.recycle()
            }
        } catch (_: Throwable) {
            return emptyRes
        } finally {
            runCatching { localFile.delete() }
        }
    }

    private fun notifyDisconnectAlert(ctx: Context, slot: CloneSlot, reasonText: String, actionTaken: String) {
        val now = System.currentTimeMillis()
        if ((now - slot.lastDisconnectAlertMs) < 180_000L) return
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
        val lowMsg = cleanMsg.lowercase()
        val isRealKickMsg = lowMsg.contains("kicked") || lowMsg.contains("disconnected") ||
            lowMsg.contains("already full") || lowMsg.contains("failed to load") ||
            lowMsg.contains("lost connection") || lowMsg.contains("corrupted") ||
            lowMsg.contains("please rejoin") || lowMsg.contains("unexpected error") ||
            lowMsg.contains("20 minutes") || lowMsg.contains("shut down")
        if (System.currentTimeMillis() < slot.teleportGraceUntilMs && cleanCode.equals("PROMPT", true) && !isRealKickMsg) {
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
                SuShell.exec(buildExactStopPackageCmd(slot.pkg) + "; rm -rf /data/data/${slot.pkg}/cache/* 2>/dev/null")
                notifyDisconnectAlert(ctx, slot, detailedReason, "Paused slot for 10m cooldown + cleared cache.")
            }
            else -> {
                slot.status = "OFFLINE"
                val isDataOrModKick = cleanCode == "267" || cleanCode == "291" ||
                    cleanMsg.contains("data", true) || cleanMsg.contains("moderator", true) ||
                    cleanMsg.contains("failed to load", true)
                val isAfkKick = cleanCode == "278" || cleanMsg.contains("20 minutes", true) || cleanMsg.contains("idle", true)
                val shouldClearCache = cleanCode in setOf(
                    "256", "260", "262", "264", "266", "267", "272", "274", "275", "277", "278", "279",
                    "284", "285", "290", "291", "292", "304", "517", "522", "523", "524", "528", "529",
                    "610", "769", "770", "771", "772", "773", "PROMPT"
                ) || isDataOrModKick || isAfkKick
                val actionLabel = when {
                    isAfkKick -> "Auto-rejoining after 20m AFK kick (cache cleared)"
                    isDataOrModKick -> "Waiting 6s for DataStore/kick recovery, then auto-rejoining (cache cleared)"
                    else -> "Auto-rejoining clone${if (shouldClearCache) " (cache cleared)" else ""}"
                }
                notifyDisconnectAlert(ctx, slot, detailedReason, actionLabel)
                if (isDataOrModKick) {
                    val kickGen = sessionGeneration.get()
                    // Brief 6s delay so Roblox DataStore session lock releases cleanly before rejoining
                    slot.launchPending = true
                    slot.launchPendingSinceMs = System.currentTimeMillis()
                    Thread {
                        runCatching { Thread.sleep(6_000L) }
                        if (!pausedGlobal.get() && running.get() && !forceStopped.get() && isBotActive(kickGen) && !DeltaKeyWatcher.isFetching()) {
                            queueStaggeredLaunch(ctx, slot, "Kick/DataLoad ($cleanCode)", kickGen, clearCache = true)
                        } else {
                            slot.launchPending = false
                        }
                    }.apply { isDaemon = true; start() }
                } else {
                    queueStaggeredLaunch(ctx, slot, "Disconnected ($cleanCode)", clearCache = shouldClearCache)
                }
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

    /**
     * Built-in Android + Roblox RAM/GPU Optimizer:
     *   - Disables Android system window/transition/animator scales (zero SurfaceFlinger animation lag).
     *   - Kills background bloat (Chrome/Play Store/Browser/Gallery) and trims cached memory so 4GB UGPhones
     *     give maximum RAM & CPU to the Roblox clones.
     *   - Shields `com.pilot.bot` from LMKD kills (`oom_score_adj=-500`).
     */
    fun optimizeDeviceForRoblox() {
        SuShell.exec(
            "settings put global window_animation_scale 0 >/dev/null 2>&1; " +
                "settings put global transition_animation_scale 0 >/dev/null 2>&1; " +
                "settings put global animator_duration_scale 0 >/dev/null 2>&1; " +
                "am force-stop com.android.chrome >/dev/null 2>&1; " +
                "am force-stop com.android.browser >/dev/null 2>&1; " +
                "am force-stop com.android.vending >/dev/null 2>&1; " +
                "am force-stop com.android.gallery3d >/dev/null 2>&1; " +
                "am force-stop com.google.android.youtube >/dev/null 2>&1; " +
                "for _p in \$(pidof com.pilot.bot 2>/dev/null); do echo -500 > /proc/\$_p/oom_score_adj 2>/dev/null; done; " +
                "sync 2>/dev/null; echo 3 > /proc/sys/vm/drop_caches 2>/dev/null",
            timeoutMs = 10_000L
        )
    }

    @Synchronized
    fun start(ctx: Context) {
        val appCtx = ctx.applicationContext
        DeltaKeyWatcher.attach(appCtx)
        val cfg = loadConfig(appCtx)
        if (!cfg.enabled) {
            PilotCore.log("[REJOINER] Disabled in CONFIG")
            return
        }
        // CRITICAL: Acquire `running` FIRST before mutating sessionGeneration or any flags!
        // Previously, concurrent start() calls (PilotService.onCreate + ACTION_START_REJOIN) incremented
        // sessionGeneration AFTER the first start() began, invalidating its gen and aborting EVERY launch!
        if (!running.compareAndSet(false, true)) return
        forceStopped.set(false)
        pausedGlobal.set(false)
        pausedForDelta.set(false)
        pausedForDeltaSinceMs = 0L
        launchingNow.set(false)
        val gen = sessionGeneration.incrementAndGet()

        resetLaunchExecutor()
        revokedCookies.clear()
        slots.values.forEach { it.logoutStrikes = 0; it.lastLogoutStrikeMs = 0L }
        lastWatchdogTickMs = System.currentTimeMillis()
        PilotCore.clearLogs()
        PilotCore.log("[REJOINER] ⚡ Starting Auto-Rejoiner + Built-in RAM/FPS Optimizer...")

        // Run device optimizer in background; bridge Lua is deployed synchronously right before
        // launch/restart inside spawnWatchdogLoop so new scripts are 100% on disk first!
        Thread {
            runCatching { optimizeDeviceForRoblox() }
        }.apply { isDaemon = true; start() }

        spawnWatchdogLoop(appCtx, gen, runInitialAttach = true)
    }

    private fun getInstalledAppVersionCode(ctx: Context): Long {
        return runCatching {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        }.getOrDefault(0L)
    }

    private fun spawnWatchdogLoop(appCtx: Context, gen: Long, runInitialAttach: Boolean) {
        lastWatchdogTickMs = System.currentTimeMillis()
        watchdogThread = Thread({
            if (runInitialAttach) {
                lastWatchdogTickMs = System.currentTimeMillis()
                runCatching { restorePausedState(appCtx) }
                // Always deploy latest pilot_bridge.lua (and remove legacy 00_pilot_bridge.lua) BEFORE launching!
                runCatching { deployBridgeLua(appCtx, loadConfig(appCtx)) }
                lastWatchdogTickMs = System.currentTimeMillis()
                val curVer = getInstalledAppVersionCode(appCtx)
                val prevVer = PilotCore.prefs(appCtx).getLong("last_applied_ver_code", 0L)
                val justUpdated = curVer > 0L && curVer != prevVer
                if (justUpdated) {
                    PilotCore.prefs(appCtx).edit().putLong("last_applied_ver_code", curVer).apply()
                    // Clear any leftover logout locks from earlier versions (<= v2.1.8)
                    if (prevVer < 70L) {
                        ensureLoggedOutLocksLoaded(appCtx)
                        confirmedLoggedOutLocks.clear()
                        saveLoggedOutLocks(appCtx)
                    }
                    PilotCore.log("[REJOINER] 🔄 Update ${PilotCore.APP_VERSION} (#$curVer) detected -> restarting clones so all new systems & scripts apply cleanly!")
                    runCatching { killAllAndStaggeredRejoin(appCtx, reason = "Applied update ${PilotCore.APP_VERSION}", alreadyDeployedLua = true) }
                } else {
                    runCatching { launchMissingAndAttachRunning(appCtx, reason = "Auto-Rejoiner started", alreadyDeployedLua = true) }
                }
                lastWatchdogTickMs = System.currentTimeMillis()
            }

            var tickCount = 0
            while (running.get() && isBotActive(gen)) {
                lastWatchdogTickMs = System.currentTimeMillis()
                // Ultra-low-CPU 5s tick interval (60% less root/proc overhead vs 2s, still catches crashes in 5s!)
                if (!sleepWhileActive(5_000L, gen)) break
                val nowLoop = System.currentTimeMillis()
                lastWatchdogTickMs = nowLoop
                // Periodic RAM cache trim every ~15 minutes (180 ticks * 5s = 900s)
                if (tickCount > 0 && tickCount % 180 == 0) {
                    runCatching { SuShell.exec("echo 3 > /proc/sys/vm/drop_caches 2>/dev/null", timeoutMs = 4_000L) }
                }
                // Self-healing #1: recover if DeltaKeyWatcher ever hangs for > 3 minutes
                if (DeltaKeyWatcher.isFetchingStuck()) {
                    PilotCore.log("[SELF-HEAL] DeltaKeyWatcher hung >3m — resetting so Rejoiner can recover!")
                    DeltaKeyWatcher.cancel()
                    setPausedForDelta(false)
                }
                // Self-healing #2: if waiting for Delta key > 15m with no key submitted, auto-resume cleanly
                if (pausedForDelta.get() && !DeltaKeyWatcher.isFetching() &&
                    pausedForDeltaSinceMs > 0L && (nowLoop - pausedForDeltaSinceMs) > 15L * 60_000L
                ) {
                    PilotCore.log("[SELF-HEAL] Delta-key pause timed out (15m) — auto-resuming watchdog!")
                    DeltaKeyWatcher.clearPendingSentLink(appCtx)
                    setPausedForDelta(false)
                    PilotCore.onSlotsChanged?.invoke()
                }
                if (!isPaused() && !DeltaKeyWatcher.isFetching()) {
                    runCatching { tickWatchdog(appCtx, gen, tickCount++) }
                }
            }
            if (!running.get()) {
                PilotCore.log("[REJOINER] Stopped")
            }
        }, "Rejoiner-Watchdog").apply { isDaemon = true; start() }
    }

    fun stop() {
        forceStopped.set(true)
        pausedGlobal.set(false)
        pausedForDelta.set(false)
        pausedForDeltaSinceMs = 0L
        launchingNow.set(false)
        lastWatchdogTickMs = 0L
        lastAnyBridgePingMs = 0L
        sessionGeneration.incrementAndGet()
        launchGeneration.incrementAndGet()
        running.set(false)
        DeltaKeyWatcher.cancel()
        resetLaunchExecutor()
        watchdogThread?.interrupt()
        watchdogThread = null
        slots.values.forEach {
            it.launchPending = false
            it.launchPendingSinceMs = 0L
            it.reportedOnline = false
            it.lastPingMs = 0L
            it.lastLaunchMs = 0L
            it.lastPresenceCheckMs = 0L
            it.teleportGraceUntilMs = 0L
            it.lastCpuTicks = -1L
            it.frozenTicks = 0
            it.noWindowTicks = 0
            it.notInGameChecks = 0
            it.zeroFpsPings = 0
            it.fps = 0
            it.pingMs = 0
            it.memMb = 0
            if (it.status == "ACTIVE" || it.status == "OFFLINE") {
                it.gameState = "Stopped"
            }
        }
        PilotCore.onSlotsChanged?.invoke()
        PilotCore.log("[REJOINER] Hard-stopped")
    }

    private fun tickWatchdog(ctx: Context, gen: Long, tickCount: Int) {
        if (!isBotActive(gen) || pausedGlobal.get() || DeltaKeyWatcher.isFetching()) return

        val cfg = loadConfig(ctx)
        if (!cfg.enabled) return
        // Only rescan `pm list packages` every ~5 minutes (60 * 5s = 300s) so PackageManager never stalls Roblox!
        val list = discoverClones(forceRefresh = (tickCount > 0 && tickCount % 60 == 0))
        if (list.isEmpty()) return
        val now = System.currentTimeMillis()

        // Ultra-fast `pidof` scan (~15ms, inspects ONLY installed Roblox clone packages)
        val pkgLoopCmd = list.joinToString("; ") { s ->
            val p = s.pkg
            "for pid in \$(pidof '$p' 2>/dev/null); do " +
                "dir=\"/proc/\$pid\"; [ -d \"\$dir\" ] || continue; " +
                "echo -800 > \"\$dir/oom_score_adj\" 2>/dev/null; " +
                "rss=0; while read -r k v _; do [ \"\$k\" = 'VmRSS:' ] && { rss=\$((v / 1024)); break; }; done < \"\$dir/status\" 2>/dev/null; " +
                "cpu=0; if read -r st < \"\$dir/stat\" 2>/dev/null; then rest=\"\${st##*) }\"; set -- \$rest; cpu=\$(( \${12:-0} + \${13:-0} )); fi; " +
                "echo '$p':\"\$pid:\$rss:\$cpu\"; done"
        }
        val procDump = SuShell.exec("echo '===PROC==='; $pkgLoopCmd; echo '===END==='", timeoutMs = 10_000L)
        if (!procDump.contains("===PROC===") || !procDump.contains("===END===")) return

        val procPart = procDump.substringAfter("===PROC===", "").substringBefore("===END===")
        val liveMemMap = HashMap<String, Int>()
        val liveCpuMap = HashMap<String, Long>()
        val livePidMap = HashMap<String, Int>()
        for (line in procPart.lines()) {
            val parts = line.split(':')
            if (parts.size >= 4) {
                val p = parts[0].trim()
                val pid = parts[1].trim().toIntOrNull() ?: 0
                val mb = parts[2].trim().toIntOrNull() ?: 0
                val cpu = parts[3].trim().toLongOrNull() ?: 0L
                if (p.isNotEmpty()) {
                    val prevMem = liveMemMap[p] ?: -1
                    if (mb >= prevMem) {
                        liveMemMap[p] = mb
                        if (pid > 0) livePidMap[p] = pid
                    }
                    liveCpuMap[p] = (liveCpuMap[p] ?: 0L) + cpu
                }
            }
        }

        // Check if ANY active clone is silent / unpinged (needs visual or window verification!)
        val anySilentActiveClone = list.any { s ->
            !s.paused && !s.launchPending &&
                s.status != "LOGGED_OUT" && s.status != "REVOKED" && s.status != "EMPTY" &&
                s.username.isNotBlank() &&
                liveMemMap.containsKey(s.pkg) &&
                !(s.lastPingMs >= s.lastLaunchMs && s.lastPingMs > 0L && (now - s.lastPingMs) < 22_000L && s.fps > 0)
        }

        // Single combined `dumpsys window windows` pass every ~20s (4 * 5s) ONLY when a clone is silent
        // (or every 60s baseline), parsing BOTH live windows AND exact Rect bounds in ONE call (ZERO lag!).
        val needVisualScanThisTick = (tickCount > 0 && tickCount % 5 == 0 && anySilentActiveClone && !DeltaKeyWatcher.hasPendingSentLink(ctx))
        val checkWindowsThisTick = needVisualScanThisTick || (tickCount % 4 == 0 && anySilentActiveClone) || (tickCount % 12 == 0)
        val liveWindowBoundsMap = HashMap<String, Rect>()
        val liveWindowPkgs: Set<String>? = if (checkWindowsThisTick) {
            val winDump = SuShell.exec("dumpsys window windows 2>/dev/null", timeoutMs = 8_000L)
            if (winDump.length < 400 || !winDump.contains("Window #")) null else {
                val found = HashSet<String>()
                val pkgLineRx = Regex("""\b(com\.roblox\.clie[a-zA-Z0-9._]*)\b""")
                val frameRx = Regex("""(?:mFrame|frame)=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")
                for (block in winDump.split("Window #").drop(1)) {
                    val header = block.lineSequence().firstOrNull().orEmpty()
                    if (header.contains("ActivityProtocolLaunch")) continue
                    val m = pkgLineRx.find(header) ?: pkgLineRx.find(block) ?: continue
                    val p = m.groupValues[1]
                    val isRealWin = header.contains("$p/com.roblox.client.") ||
                        block.contains("ActivityNativeMain") ||
                        block.contains("ActivitySplash") ||
                        block.contains("ty=BASE_APPLICATION") ||
                        block.contains("ty=APPLICATION") ||
                        block.contains("ty=1 ") ||
                        block.contains("APPLICATION_OVERLAY") ||
                        block.contains("ty=2038")
                    if (isRealWin) {
                        found.add(p)
                        val fm = frameRx.find(block)
                        if (fm != null) {
                            val r = Rect(
                                fm.groupValues[1].toInt(),
                                fm.groupValues[2].toInt(),
                                fm.groupValues[3].toInt(),
                                fm.groupValues[4].toInt()
                            )
                            val prev = liveWindowBoundsMap[p]
                            if (r.width() >= 180 && r.height() >= 100 &&
                                (prev == null || (r.width() * r.height()) > (prev.width() * prev.height()))
                            ) {
                                liveWindowBoundsMap[p] = r
                            }
                        }
                    }
                }
                found
            }
        } else null

        // Common-sense Delta Key detection: ALL clones share ONE Delta license file!
        val anyCloneActivelyKeyed = list.any { s ->
            s.lastPingMs >= s.lastLaunchMs && s.lastPingMs > 0L && (now - s.lastPingMs) < 180_000L
        }

        // ZERO-LAG SMART VISUAL SCANNER (every ~25s ONLY when >=1 clone is silent/unpinged!):
        //   - When ALL clones are actively pinging Lua with fps > 0 -> ZERO screencaps, ZERO GPU stutter!
        //   - When ANY clone is silent (e.g. "Game failed to load", "Lost connection", Error 267/256/277/279/304,
        //     or stuck on Roblox Home) -> runs ONE shared screencap reusing `liveWindowBoundsMap`!
        //   - Only skips the first 25s of a teleport (NOT 180s!) because teleport screens score 0.000 white-button
        //     while real Disconnected modals score 1.000 white-button!
        val (visualDcPkgs, visualHomePair) = if (needVisualScanThisTick) {
            val scanTargets = list.filter { s ->
                !s.paused && !s.launchPending &&
                    s.status != "LOGGED_OUT" && s.status != "REVOKED" && s.status != "EMPTY" &&
                    s.username.isNotBlank() &&
                    liveMemMap.containsKey(s.pkg) &&
                    (now - s.lastLaunchMs) >= 30_000L &&
                    (s.lastTeleportAtMs == 0L || (now - s.lastTeleportAtMs) >= 25_000L) &&
                    !(s.lastPingMs >= s.lastLaunchMs && s.lastPingMs > 0L && (now - s.lastPingMs) < 20_000L && s.fps > 0)
            }
            val unpingedHomeCandidates = scanTargets.filter { s ->
                (now - s.lastLaunchMs) >= 60_000L &&
                    now >= s.teleportGraceUntilMs &&
                    !(s.lastPingMs >= s.lastLaunchMs && s.lastPingMs > 0L && (now - s.lastPingMs) < 60_000L)
            }.map { it.pkg }.toSet()
            if (scanTargets.isNotEmpty()) scanClonesShowingDisconnectedModal(ctx, scanTargets, unpingedHomeCandidates, liveWindowBoundsMap)
            else emptySet<String>() to (emptySet<String>() to emptySet<String>())
        } else emptySet<String>() to (emptySet<String>() to emptySet<String>())
        val (visualHomeNudgePkgs, visualHomeRejoinPkgs) = visualHomePair

        // EXTENDED ping checking & generous startup grace so slow 4-clone UGPhones load calmly!
        val startupGraceMs = cfg.startupGraceSec.coerceIn(180, 420) * 1000L
        val pingTimeoutMs = cfg.pingTimeoutSec.coerceIn(300, 720) * 1000L

        for (slot in list) {
            if (!isBotActive(gen) || isPaused() || DeltaKeyWatcher.isFetching()) return

            if (slot.paused) {
                slot.status = "PAUSED"
                continue
            }
            if (slot.cooldownUntilMs > now) {
                slot.status = "COOLDOWN"
                continue
            }

            // Confirmed LOGGED OUT / EMPTY slots are COMPLETELY REMOVED from Auto-Rejoiner!
            // Zero re-opening, zero kill loops — only passively checks every ~2 minutes (24 * 5s)
            // in case you manually logged a brand-new valid account into that slot.
            if (slot.username.isBlank() || slot.status == "EMPTY" || slot.status == "LOGGED_OUT" || slot.status == "REVOKED" || isSlotLockedLoggedOut(ctx, slot.pkg)) {
                val checkMod = if (slot.status == "LOGGED_OUT" || slot.status == "REVOKED" || isSlotLockedLoggedOut(ctx, slot.pkg)) 24 else 12
                if (tickCount > 0 && tickCount % checkMod == 0 && hasLoggedInAccount(ctx, slot.pkg, fastCheck = false)) {
                    PilotCore.log("[REJOINER] Detected NEW valid login for ${slot.username} (${slot.pkg.removePrefix("com.roblox.")}) -> launching")
                    queueStaggeredLaunch(ctx, slot, "New login detected", gen)
                } else if (slot.username.isBlank() || slot.status != "ACTIVE") {
                    slot.memMb = 0
                    slot.fps = 0
                    slot.pingMs = 0
                    slot.reportedOnline = false
                }
                continue
            }

            if (slot.launchPending) {
                val stuckLimitMs = if (launchingNow.get()) 150_000L else 60_000L
                if (slot.launchPendingSinceMs > 0L && (now - slot.launchPendingSinceMs) > stuckLimitMs) {
                    PilotCore.log("[REJOINER] Cleared stuck launchPending for ${slot.username}")
                    slot.launchPending = false
                    slot.launchPendingSinceMs = 0L
                } else {
                    continue
                }
            }

            val sinceLaunch = now - slot.lastLaunchMs
            val hasProcess = liveMemMap.containsKey(slot.pkg)
            val pidNow = livePidMap[slot.pkg] ?: 0
            slot.lastPid = pidNow
            val hasRecentBridgePing = slot.lastPingMs >= slot.lastLaunchMs &&
                slot.lastPingMs > 0L && (now - slot.lastPingMs) < 90_000L

            if (hasProcess) {
                val rss = liveMemMap[slot.pkg] ?: 0
                if (rss > 0) slot.memMb = rss
                val cpu = liveCpuMap[slot.pkg] ?: 0L
                if (cpu > 0L) {
                    val cpuDelta = if (slot.lastCpuTicks > 0L && cpu >= slot.lastCpuTicks) cpu - slot.lastCpuTicks else -1L
                    slot.lastCpuTicks = cpu
                    if (cpuDelta in 0L..1L) {
                        slot.frozenTicks++
                    } else if (cpuDelta > 1L) {
                        slot.frozenTicks = 0
                    }
                } else {
                    slot.frozenTicks = 0
                }
                if (liveWindowPkgs != null) {
                    if (slot.pkg in liveWindowPkgs) {
                        slot.noWindowTicks = 0
                    } else {
                        slot.noWindowTicks++
                        // CRITICAL: NEVER report ONLINE when the clone has NO window on screen & no fresh ping!
                        if (!hasRecentBridgePing) {
                            slot.reportedOnline = false
                            slot.fps = 0
                            slot.pingMs = 0
                        }
                    }
                }
            } else {
                slot.memMb = 0
                slot.fps = 0
                slot.pingMs = 0
                slot.reportedOnline = false
                slot.lastCpuTicks = -1L
                slot.frozenTicks = 0
                slot.noWindowTicks = 0
            }

            // Wait 20s after launch before crash-checking so slow UGPhones finish spawning the process
            if (sinceLaunch < 20_000L) {
                slot.gameState = "Loading Game..."
                continue
            }

            // ULTIMATE DETECTOR Layer 1: Instant Process Exit -> instant rejoin ONLY this clone!
            if (!hasProcess) {
                // Double-check it wasn't just locked/logged out!
                if (isSlotLockedLoggedOut(ctx, slot.pkg) || !hasLoggedInAccount(ctx, slot.pkg, fastCheck = true)) {
                    continue
                }
                val reasonDesc = "Roblox app closed or crashed (process exited)"
                slot.status = "OFFLINE"
                slot.gameState = "Closed"
                slot.lastKickReason = reasonDesc
                slot.reportedOnline = false
                PilotCore.log("[REJOINER] ${slot.username} closed/crashed -> instant rejoin!")
                notifyDisconnectAlert(ctx, slot, reasonDesc, "Instant auto-rejoining clone")
                queueStaggeredLaunch(ctx, slot, "Closed/Crashed", gen)
                continue
            }

            // ULTIMATE DETECTOR Layer 2: Missing / Closed Window Zombie Detector (catches 513MB closed ghosts!)
            // Runs on 20s window pass -> 3 consecutive misses (~60s) with NO fresh Lua ping (<90s)
            if (sinceLaunch >= 45_000L && slot.noWindowTicks >= 3 && !hasRecentBridgePing) {
                val confirmStillInGame = slot.memMb >= 950 && checkRobloxPresence(slot, requireAuth = false) == 2
                if (confirmStillInGame) {
                    slot.noWindowTicks = 0
                } else {
                    val zombieMb = slot.memMb
                    val reasonDesc = "Clone not open on screen (${zombieMb}MB zombie process, no live window)"
                    slot.status = "OFFLINE"
                    slot.gameState = "Not Open"
                    slot.lastKickReason = reasonDesc
                    slot.reportedOnline = false
                    slot.noWindowTicks = 0
                    slot.memMb = 0
                    PilotCore.log("[REJOINER] ${slot.username} not open on screen (${zombieMb}MB zombie, no window) -> rejoining ONLY this clone!")
                    notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining closed/zombie clone")
                    queueStaggeredLaunch(ctx, slot, "Not Open (No Window)", gen, clearCache = false)
                    continue
                }
            } else if (hasRecentBridgePing) {
                slot.noWindowTicks = 0
            }

            // While waiting for staff to submit a Delta Key Link, keep clones alive & un-minimized — NEVER spam rejoins!
            if (DeltaKeyWatcher.hasPendingSentLink(ctx) && slot.lastPingMs == 0L) {
                slot.gameState = "Waiting for Key"
                if (tickCount % 8 == 0 && PilotCore.findLiveActivityWindowBounds(slot.pkg) == null) {
                    PilotCore.restoreMinimizedCloneIfNeeded(slot.pkg)
                }
                continue
            }

            // Fast auto Delta Key detection when NO clone on this phone is keyed yet!
            val anyLaunchInFlightEarly = launchingNow.get() || list.any { it.launchPending }
            if (!anyCloneActivelyKeyed &&
                !DeltaKeyWatcher.isKeyTimerActive(ctx) &&
                cfg.autoGetDeltaKey &&
                sinceLaunch >= 65_000L &&
                slot.lastPingMs == 0L &&
                slot.memMb >= 850 &&
                !anyLaunchInFlightEarly &&
                !DeltaKeyWatcher.isFetching() &&
                !DeltaKeyWatcher.hasPendingSentLink(ctx) &&
                (now - lastAutoDeltaCheckMs) >= 60_000L
            ) {
                lastAutoDeltaCheckMs = now
                DeltaKeyWatcher.tryAutoCaptureOnRunningClone(ctx, slot)
                return
            }

            // ULTIMATE DETECTOR Layer 4a: Visual Light-Mode Roblox Home recovery (catches 1100MB+ Home!)
            if (slot.pkg in visualHomeNudgePkgs) {
                val deepLink = buildLaunchUri(cfg, slot)
                if (deepLink.isNotBlank() && running.get() && !forceStopped.get() && isBotActive(gen)) {
                    PilotCore.log("[REJOINER] ${slot.username} visually on Roblox Home (${slot.memMb}MB, 1/2) -> sending warm direct-join nudge (no kill!)")
                    SuShell.exec(buildDirectLaunchShell(slot.pkg, deepLink))
                }
                continue
            }
            if (slot.pkg in visualHomeRejoinPkgs) {
                val reasonDesc = "Stuck on Roblox Home screen (${slot.memMb}MB, confirmed visually 2x after nudge)"
                slot.status = "OFFLINE"
                slot.gameState = "Stuck on Home"
                slot.lastKickReason = reasonDesc
                slot.reportedOnline = false
                PilotCore.log("[REJOINER] ${slot.username} still on Roblox Home (${slot.memMb}MB, 2/2) -> rejoining ONLY this clone!")
                notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone stuck on Roblox Home")
                queueStaggeredLaunch(ctx, slot, "Stuck on Home (Visual)", gen, clearCache = false)
                continue
            }

            // ULTIMATE DETECTOR Layer 3 & 5: Visual Disconnected-modal + per-PID logcat + Roblox .log check!
            // Runs as soon as >= 25s past teleport start (NOT blocked for 180s!) so "Game failed to load",
            // "game is already full", and "Lost connection" during Lobby->Match teleports reconnect fast!
            val pastShortTeleportSettle = (slot.lastTeleportAtMs == 0L) || ((now - slot.lastTeleportAtMs) >= 25_000L)
            val visualDcHit = (slot.pkg in visualDcPkgs) && pastShortTeleportSettle
            val recentlyPinged = slot.lastPingMs >= slot.lastLaunchMs && slot.lastPingMs > 0L && (now - slot.lastPingMs) < 30_000L
            val runLogErrCheck = visualDcHit || (!recentlyPinged && tickCount % 5 == 0 && sinceLaunch >= 35_000L && pastShortTeleportSettle)
            if (runLogErrCheck) {
                val pidErr = detectOnScreenErrorForSlot(slot.pkg, pidNow, slot.lastLaunchMs)
                    ?: if (visualDcHit) ("267" to "Disconnected popup detected on screen (Leave / Reconnect dialog)") else null
                if (pidErr != null) {
                    val code = pidErr.first
                    val reasonDesc = if (visualDcHit && pidErr.second.startsWith("Disconnected popup")) {
                        "Disconnected popup on screen (Error 267 / Kicked / Lost Connection)"
                    } else {
                        describeDisconnectReason(code, pidErr.second)
                    }
                    if (code == "273") {
                        slot.paused = true
                        slot.status = "PAUSED"
                        savePausedState(ctx)
                        notifyDisconnectAlert(ctx, slot, reasonDesc, "Paused slot (same account on another device). Use `/resume`.")
                        continue
                    } else if (code == "268") {
                        slot.cooldownUntilMs = now + 600_000L
                        slot.status = "COOLDOWN"
                        SuShell.exec(buildExactStopPackageCmd(slot.pkg) + "; rm -rf /data/data/${slot.pkg}/cache/* 2>/dev/null")
                        notifyDisconnectAlert(ctx, slot, reasonDesc, "Paused slot for 10m cooldown + cleared cache.")
                        continue
                    } else {
                        slot.status = "OFFLINE"
                        slot.gameState = "Disconnected ($code)"
                        slot.lastKickReason = reasonDesc.take(160)
                        slot.reportedOnline = false
                        slot.teleportGraceUntilMs = 0L
                        slot.lastTeleportAtMs = 0L
                        PilotCore.log("[REJOINER] ${slot.username} disconnected ($code${if (visualDcHit) ", visual modal" else ""}) -> rejoining ONLY this clone!")
                        notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining ONLY this clone")
                        val shouldWipeCache = !visualDcHit && code in setOf("268", "304")
                        queueStaggeredLaunch(ctx, slot, "Disconnected ($code)", gen, clearCache = shouldWipeCache)
                        continue
                    }
                }
            }

            // Live logout check for low-RAM unpinged clones (only < 450MB true login screen, every ~35s!)
            if (tickCount % 7 == 0 && sinceLaunch >= 45_000L && slot.memMb in 1..449 && !recentlyPinged) {
                if (!hasLoggedInAccount(ctx, slot.pkg, fastCheck = false)) {
                    continue
                }
            }

            if (now < slot.teleportGraceUntilMs) continue

            // ULTIMATE DETECTOR Layer 7: OS-Level Hard Freeze Detector (5s tick -> 16 ticks = 80s of 0 CPU!)
            val isHardFrozen = sinceLaunch >= 90_000L && slot.lastCpuTicks > 0L && slot.frozenTicks >= 16
            val isRenderFrozen = sinceLaunch >= 90_000L && !cfg.render3dOff && slot.zeroFpsPings >= 20 && slot.frozenTicks >= 10
            if (isHardFrozen || isRenderFrozen) {
                val frozenSec = slot.frozenTicks * 5
                val reasonDesc = if (isRenderFrozen) {
                    "Roblox render frozen (0 FPS & 0 CPU for ${frozenSec}s, ${slot.memMb}MB)"
                } else {
                    "Roblox frozen/hung (0 CPU activity for ${frozenSec}s, ${slot.memMb}MB)"
                }
                slot.status = "OFFLINE"
                slot.gameState = "Frozen -> Rejoin"
                slot.lastKickReason = reasonDesc.take(160)
                slot.reportedOnline = false
                slot.frozenTicks = 0
                slot.zeroFpsPings = 0
                slot.dcModalStrikes = 0
                PilotCore.log("[REJOINER] ${slot.username} frozen ($reasonDesc) -> killing & rejoining ONLY this clone!")
                notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining ONLY frozen clone")
                queueStaggeredLaunch(ctx, slot, "Frozen (${frozenSec}s)", gen, clearCache = false)
                continue
            }

            // EXTENDED Lua Bridge Ping Check (default 360s = 6 minutes!)
            val hasFreshPing = slot.lastPingMs >= slot.lastLaunchMs && slot.lastPingMs > 0L && (now - slot.lastPingMs) < pingTimeoutMs
            if (hasFreshPing) {
                slot.notInGameChecks = 0
                if (!slot.reportedOnline) {
                    slot.reportedOnline = true
                    PilotCore.log("Online Account - ${slot.username} (Bridge)")
                }
                continue
            }

            // FULL STARTUP + EXECUTOR LOADING GRACE (210s default!)
            if (sinceLaunch < startupGraceMs) {
                slot.status = "ACTIVE"
                slot.gameState = if (slot.memMb >= 220) "Loading Executor..." else "Loading Game..."
                continue
            }

            // v1.8.2 COMMON-SENSE SIBLING-KEYED RULE (with EXTENDED 300s/360s ping windows!):
            // If ANOTHER clone on this phone IS actively pinging, Delta is 100% KEYED!
            //   - Never pinged after 300s (5m) AND not confirmed in-game at >=950MB -> rejoin ONLY this clone!
            //   - Previously pinged, then went silent for >= pingTimeoutMs (360s / 6m!) AND (<950MB OR no live window)
            //     (catches 513MB zombies with `ping 2747s ago`!) -> rejoin ONLY this clone!
            val neverPingedSinceLaunch = slot.lastPingMs < slot.lastLaunchMs && sinceLaunch >= max(startupGraceMs, 300_000L)
            val stalePingDied = slot.lastPingMs >= slot.lastLaunchMs && slot.lastPingMs > 0L && (now - slot.lastPingMs) >= pingTimeoutMs
            if (anyCloneActivelyKeyed && (neverPingedSinceLaunch || stalePingDied)) {
                val missingWinNow = slot.noWindowTicks >= 2
                val lowRamOrMissingWin = slot.memMb < 950 || missingWinNow
                val presCheck = if (!lowRamOrMissingWin) checkRobloxPresence(slot, requireAuth = false) else -1
                if (lowRamOrMissingWin || presCheck != 2) {
                    val silentSec = if (stalePingDied) (now - slot.lastPingMs) / 1000L else sinceLaunch / 1000L
                    val reasonDesc = if (stalePingDied) {
                        "Bridge ping died (${silentSec}s ago, ${slot.memMb}MB) while sibling clone is active"
                    } else {
                        "No executor ping after ${silentSec}s while sibling clone is keyed & active (${slot.memMb}MB)"
                    }
                    slot.status = "OFFLINE"
                    slot.reportedOnline = false
                    slot.gameState = "No Ping -> Rejoin"
                    slot.lastKickReason = reasonDesc.take(160)
                    PilotCore.log("[REJOINER] ${slot.username} silent for ${silentSec}s (${slot.memMb}MB) while Delta is keyed -> killing & rejoining ONLY this clone!")
                    notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining unpinged/silent clone")
                    queueStaggeredLaunch(ctx, slot, "Extended Ping Timeout", gen, clearCache = false)
                    continue
                }
            }

            // v1.8.2 ROBLOX API-FIRST HEALTH CHECK (every 30s):
            //   - presence == 2 (IN-GAME) -> healthy (only when clone actually has a window!)
            //   - presence == 0 while RAM >= 950MB & active CPU & live window -> privacy-hidden IN-GAME!
            //   - presence == 1 (Home) or low-RAM 0 -> warm nudge at 2/4, rejoin ONLY this clone at 4/4!
            if ((now - slot.lastPresenceCheckMs) > 30_000L) {
                slot.lastPresenceCheckMs = now
                val presence = checkRobloxPresence(slot, requireAuth = true)
                val prevMem = slot.lastPresenceMemMb
                slot.lastPresenceMemMb = slot.memMb
                val ramActivelyGrowing = prevMem > 0 && slot.memMb >= prevMem + 50
                val hasVerifiedOwnCookie = cookieCheckCache[slot.pkg]?.let { (now - it.third) < 600_000L } == true
                val verifiedAuthHome = hasVerifiedOwnCookie && presence == 1 && sinceLaunch >= 180_000L && !ramActivelyGrowing
                val hasWindowOk = slot.noWindowTicks == 0
                val highRamActiveInGame = hasWindowOk && slot.memMb >= 950 && slot.frozenTicks < 12 && !verifiedAuthHome

                when {
                    (presence == 2 && hasWindowOk) || highRamActiveInGame -> {
                        slot.notInGameChecks = 0
                        slot.status = "ACTIVE"
                        slot.gameState = if (slot.lastPingMs > 0L) "In-Game (API)" else "In-Game (${slot.memMb}MB)"
                        if (!slot.reportedOnline) {
                            slot.reportedOnline = true
                            val tag = if (presence == 2) "Roblox API In-Game" else "Active In-Game"
                            PilotCore.log("Online Account - ${slot.username} ($tag, ${slot.memMb}MB)")
                        }
                        val anyLaunchInFlight = launchingNow.get() || list.any { it.launchPending }
                        val staleTimerExpiredEarly = DeltaKeyWatcher.isKeyTimerActive(ctx) &&
                            !anyCloneActivelyKeyed &&
                            slot.lastPingMs == 0L &&
                            !anyLaunchInFlight &&
                            (now - slot.lastLaunchMs) >= 150_000L &&
                            (lastAnyBridgePingMs == 0L || (now - lastAnyBridgePingMs) >= 240_000L)
                        if (staleTimerExpiredEarly) {
                            PilotCore.log("[DELTA-TIMER] No Lua bridge pings for 4m+ while clones are in-game -> auto-clearing stale timer to check Delta key!")
                            DeltaKeyWatcher.clearKeyTimer(ctx)
                        }
                        if (!anyCloneActivelyKeyed &&
                            !DeltaKeyWatcher.isKeyTimerActive(ctx) &&
                            cfg.autoGetDeltaKey &&
                            slot.lastPingMs == 0L &&
                            !anyLaunchInFlight &&
                            !DeltaKeyWatcher.isFetching() &&
                            !DeltaKeyWatcher.hasPendingSentLink(ctx) &&
                            (now - lastAutoDeltaCheckMs) >= 90_000L
                        ) {
                            lastAutoDeltaCheckMs = now
                            DeltaKeyWatcher.tryAutoCaptureOnRunningClone(ctx, slot)
                            return
                        }
                    }
                    (presence == 0 || presence == 1) && ramActivelyGrowing -> {
                        slot.notInGameChecks = 0
                        slot.status = "ACTIVE"
                        slot.gameState = "Loading Map (${slot.memMb}MB)..."
                    }
                    presence == 0 || presence == 1 -> {
                        slot.notInGameChecks++
                        val canNudgeOrRejoin = (slot.memMb < 950) || verifiedAuthHome || !hasWindowOk
                        if (slot.notInGameChecks == 2 && canNudgeOrRejoin) {
                            val deepLink = buildLaunchUri(cfg, slot)
                            if (deepLink.isNotBlank() && running.get() && !forceStopped.get() && isBotActive(gen)) {
                                PilotCore.log("[REJOINER] ${slot.username} on Home/Loading (${slot.memMb}MB, 2/4) -> sending warm direct-join nudge (no kill!)")
                                SuShell.exec(buildDirectLaunchShell(slot.pkg, deepLink))
                            }
                            slot.gameState = "Joining Game..."
                        } else if (slot.notInGameChecks >= 4 && canNudgeOrRejoin) {
                            val reasonDesc = if (presence == 1) "Stuck on Roblox Home (${slot.memMb}MB, confirmed 4x by Roblox API)"
                            else "Not in game / Disconnected (${slot.memMb}MB, confirmed 4x by Roblox API)"
                            slot.status = "OFFLINE"
                            slot.reportedOnline = false
                            slot.notInGameChecks = 0
                            slot.gameState = if (presence == 1) "Stuck on Home" else "Disconnected"
                            slot.lastKickReason = reasonDesc.take(160)
                            PilotCore.log("[REJOINER] ${slot.username} $reasonDesc -> rejoining ONLY this clone!")
                            notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining clone")
                            queueStaggeredLaunch(ctx, slot, slot.gameState, gen, clearCache = false)
                            continue
                        } else {
                            slot.gameState = if (presence == 1) "Joining (${slot.notInGameChecks}/4)..." else "Loading (${slot.notInGameChecks}/4)..."
                        }
                    }
                    else -> {
                        if (slot.lastCpuTicks > 0L && slot.frozenTicks >= 24) {
                            val frozenSec = slot.frozenTicks * 5
                            val reasonDesc = "App hard-frozen (0 CPU activity for ${frozenSec}s, ${slot.memMb}MB)"
                            slot.status = "OFFLINE"
                            slot.gameState = "Frozen (Hard Hang)"
                            slot.lastKickReason = reasonDesc.take(160)
                            slot.reportedOnline = false
                            slot.frozenTicks = 0
                            PilotCore.log("[REJOINER] ${slot.username} hard-frozen ($reasonDesc) -> rejoining")
                            notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining ONLY frozen clone")
                            queueStaggeredLaunch(ctx, slot, "Hard freeze (${frozenSec}s)", gen, clearCache = false)
                            continue
                        } else if (slot.memMb >= 220 && hasWindowOk) {
                            slot.status = "ACTIVE"
                            slot.gameState = "In-Game (${slot.memMb}MB)"
                        }
                    }
                }
            } else if (slot.lastCpuTicks > 0L && slot.frozenTicks >= 24 && slot.memMb in 1..200) {
                val frozenSec = slot.frozenTicks * 5
                val reasonDesc = "Stuck on black/loading screen (0 CPU for ${frozenSec}s, ${slot.memMb}MB)"
                slot.status = "OFFLINE"
                slot.gameState = "Black Screen"
                slot.lastKickReason = reasonDesc.take(160)
                slot.reportedOnline = false
                slot.frozenTicks = 0
                PilotCore.log("[REJOINER] ${slot.username} $reasonDesc -> rejoining!")
                notifyDisconnectAlert(ctx, slot, reasonDesc, "Auto-rejoining ONLY stuck clone")
                queueStaggeredLaunch(ctx, slot, "Stuck black screen", gen, clearCache = false)
                continue
            }
        }
    }

    /**
     * Post-launch consistency check — NEVER kills a running/booting clone!
     * 1. After 6s, retries ONLY if a clone's process completely failed to spawn (Android dropped intent).
     * 2. After 14s more (20s total), if a clone landed on Roblox Home instead of joining (common when
     *    cold-booting multiple clones), sends ONE gentle warm direct-join deep-link nudge WITHOUT killing it!
     */
    private fun postVerifyLaunchedClones(ctx: Context, launched: List<CloneSlot>, expectedLaunchGen: Long) {
        if (launched.isEmpty()) return
        if (!sleepWhileLaunchActive(6_000L, expectedLaunchGen)) return
        val cfg = loadConfig(ctx)
        val alivePkgs = listRunningRobloxPackages()
        for (slot in launched) {
            if (!running.get() || forceStopped.get() || launchGeneration.get() != expectedLaunchGen) return
            ensureCloneTaskFullscreen(slot.pkg)
            if (slot.pkg !in alivePkgs) {
                PilotCore.log("[REJOINER] ${slot.pkg.removePrefix("com.roblox.")} didn't start -> retrying once!")
                slot.targetBounds?.let { syncAppClonerBounds(slot.pkg, it) }
                SuShell.exec(
                    buildDirectLaunchShell(slot.pkg, buildLaunchUri(cfg, slot)) +
                        "; p=\$(pidof ${slot.pkg} 2>/dev/null); for i in \$p; do echo -800 > /proc/\$i/oom_score_adj 2>/dev/null; done"
                )
                slot.lastLaunchMs = System.currentTimeMillis()
            }
        }

        // Wait until ~22s after batch launch so cold Splash finishes, then warm-nudge any clone still on Roblox Home!
        if (!sleepWhileLaunchActive(16_000L, expectedLaunchGen)) return
        val aliveWarm = listRunningRobloxPackages()
        for (slot in launched) {
            if (!running.get() || forceStopped.get() || launchGeneration.get() != expectedLaunchGen) return
            if (slot.pkg !in aliveWarm) continue
            if (slot.lastPingMs >= slot.lastLaunchMs && slot.lastPingMs > 0L) continue
            val presence = checkRobloxPresence(slot, requireAuth = false)
            if (presence == 1) {
                val deepLink = buildLaunchUri(cfg, slot)
                if (deepLink.isNotBlank()) {
                    PilotCore.log("[REJOINER] ${slot.username} landed on Home after cold boot -> sending warm direct-join intent!")
                    SuShell.exec(buildDirectLaunchShell(slot.pkg, deepLink))
                    if (!sleepWhileLaunchActive(2_000L, expectedLaunchGen)) return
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
        skipAccountVerify: Boolean = false,
        isBatchItem: Boolean = false,
        allowWhenStopped: Boolean = false,
        paceAfterSec: Int = 0,
        ignoreGlobalPause: Boolean = false
    ) {
        if ((!allowWhenStopped && (!running.get() || forceStopped.get())) || (!ignoreGlobalPause && isPaused())) {
            slot.launchPending = false
            slot.launchPendingSinceMs = 0L
            return
        }
        val nowQ = System.currentTimeMillis()
        // Prevent duplicate back-to-back single-clone launches while one is already queued!
        if (!isBatchItem && slot.launchPending && slot.launchPendingSinceMs > 0L && (nowQ - slot.launchPendingSinceMs) < 60_000L) {
            return
        }
        if (allowWhenStopped) forceStopped.set(false)
        slot.launchPending = true
        slot.launchPendingSinceMs = nowQ
        slot.reportedOnline = false
        launchExec.execute {
            launchTaskStartedMs = System.currentTimeMillis()
            var launchedOk = false
            try {
                if ((!allowWhenStopped && (!running.get() || forceStopped.get())) ||
                    (!ignoreGlobalPause && isPaused()) ||
                    launchGeneration.get() != expectedLaunchGen
                ) return@execute
                slot.launchPendingSinceMs = System.currentTimeMillis()
                if (!allowWhenStopped && expectedGen != sessionGeneration.get()) return@execute
                if (slot.paused ||
                    slot.status == "LOGGED_OUT" ||
                    slot.status == "REVOKED" ||
                    isSlotLockedLoggedOut(ctx, slot.pkg) ||
                    (!skipAccountVerify && !hasLoggedInAccount(ctx, slot.pkg, fastCheck = true))
                ) {
                    PilotCore.log("[REJOINER] Skipped ${slot.username.ifBlank { slot.pkg }} (${slot.gameState})")
                    return@execute
                }

                val cfg = loadConfig(ctx)
                // On single-clone rejoins (!isBatchItem), NEVER call restoreNativeWindowingDefaults() or
                // purgeFreeformStacksAndTasks() — those touch shared ActivityManager stacks and can knock out
                // the other 3 surviving Roblox clones!
                if (isBatchItem) {
                    restoreNativeWindowingDefaults()
                }
                // Always ensure this slot has valid in-screen tile bounds even if launched individually
                if (slot.targetBounds == null) {
                    val infoNow = getLiveDisplayInfo(ctx)
                    val activeList = discoverClones()
                        .filter { !it.paused && (it.pkg == slot.pkg || it.username.isNotBlank() || it.status == "ACTIVE") }
                        .sortedBy { it.pkg }
                    val idx = activeList.indexOfFirst { it.pkg == slot.pkg }.coerceAtLeast(0)
                    val computed = computeSmartRects(activeList.size.coerceAtLeast(1), infoNow.landW, infoNow.landH, ctx)
                    slot.targetBounds = computed.getOrNull(idx)
                }
                val targetRect = slot.targetBounds
                PilotCore.log("[REJOINER] ⚡ Launching ${slot.username} (${slot.pkg.removePrefix("com.roblox.")}) — $reason")

                // Shield ALL surviving sibling clones with oom_score_adj=-900 and drop Linux page cache
                // BEFORE restarting this 1 clone so Android lmkd NEVER OOM-kills sibling clones during boot!
                val siblingShield = if (!isBatchItem) {
                    val siblings = slots.keys.filter { it != slot.pkg }
                    val shieldLoop = siblings.joinToString("; ") { sp ->
                        "for _sp in \$(pidof '$sp' 2>/dev/null); do echo -900 > /proc/\$_sp/oom_score_adj 2>/dev/null; done"
                    }
                    "$shieldLoop; echo 3 > /proc/sys/vm/drop_caches 2>/dev/null; "
                } else ""

                val stopCmd = StringBuilder()
                stopCmd.append(siblingShield)
                stopCmd.append(buildExactStopPackageCmd(slot.pkg)).append("; ")
                if (!alreadyKilled && clearCache) {
                    stopCmd.append("rm -rf /data/data/${slot.pkg}/cache/* /data/data/${slot.pkg}/code_cache/* 2>/dev/null; ")
                }
                stopCmd.append("sleep 0.25")
                SuShell.exec(stopCmd.toString())
                // ONLY purge freeform stacks on full batch launches, NEVER during single-clone rejoins!
                if (!alreadyKilled && isBatchItem) {
                    purgeFreeformStacksAndTasks(listOf(slot.pkg))
                }
                // ALWAYS write FloatingWindowManager bounds IMMEDIATELY after force-stop so
                // persistentApp cannot respawn and overwrite our XML before launch!
                if (targetRect != null) {
                    syncAppClonerBounds(slot.pkg, targetRect)
                }

                if (!allowWhenStopped && (!running.get() || forceStopped.get() || isPaused() || expectedGen != sessionGeneration.get())) {
                    return@execute
                }
                val deepLink = buildLaunchUri(cfg, slot)
                SuShell.exec(
                    buildDirectLaunchShell(slot.pkg, deepLink) +
                        "; p=\$(pidof ${slot.pkg} 2>/dev/null); for i in \$p; do echo -800 > /proc/\$i/oom_score_adj 2>/dev/null; done"
                )

                val launchedNow = System.currentTimeMillis()
                slot.lastLaunchMs = launchedNow
                slot.lastPingMs = 0L
                slot.lastPresenceCheckMs = 0L
                slot.teleportGraceUntilMs = 0L
                slot.lastTeleportAtMs = 0L
                slot.lastCpuTicks = -1L
                slot.frozenTicks = 0
                slot.noWindowTicks = 0
                slot.notInGameChecks = 0
                slot.zeroFpsPings = 0
                slot.dcModalStrikes = 0
                slot.homeScreenStrikes = 0
                slot.reportedOnline = false
                slot.status = "ACTIVE"
                slot.gameState = "Running"
                launchedOk = true
            } finally {
                slot.launchPending = false
                slot.launchPendingSinceMs = 0L
            }

            if (launchedOk) {
                if (isBatchItem) {
                    // Anti-lag paced launch timer: 1st clone launches INSTANTLY, then waits ~15s
                    // before launching 2nd, 3rd, 4th so clones NEVER fight over CPU/RAM at once!
                    val waitSec = if (paceAfterSec > 0) paceAfterSec else 0
                    if (waitSec > 0) {
                        PilotCore.log("[REJOINER] ⏱️ Waiting ${waitSec}s before next clone (anti-lag stagger)...")
                        val endAt = System.currentTimeMillis() + (waitSec * 1_000L)
                        while (System.currentTimeMillis() < endAt) {
                            launchTaskStartedMs = System.currentTimeMillis()
                            // Refresh queued siblings' timestamps so watchdog never clears them early
                            slots.values.forEach { s ->
                                if (s.launchPending) s.launchPendingSinceMs = launchTaskStartedMs
                            }
                            // If this clone ALREADY loaded & sent a live Lua bridge ping after >=6s, advance early!
                            val waitedMs = (waitSec * 1_000L) - (endAt - System.currentTimeMillis())
                            if (waitedMs >= 6_000L && slot.lastPingMs >= slot.lastLaunchMs && slot.lastPingMs > 0L) {
                                PilotCore.log("[REJOINER] ⚡ ${slot.username} joined early -> launching next clone now!")
                                break
                            }
                            if (!sleepWhileLaunchActive(1_000L, expectedLaunchGen)) break
                        }
                    }
                } else {
                    // Run single-clone postVerify in its OWN daemon thread so it NEVER blocks launchExec for 22s!
                    Thread {
                        runCatching { postVerifyLaunchedClones(ctx, listOf(slot), expectedLaunchGen) }
                    }.apply { isDaemon = true; start() }
                }
            }
            launchTaskStartedMs = 0L
        }
    }

    /**
     * Starts Auto-Rejoiner WITHOUT killing already-running VISIBLE logged-in Roblox clones!
     * - Dead zombie `persistentApp` processes (no window!) are treated as closed & immediately relaunched.
     * - If 0 visible clones are running, performs a clean lightning tiled launch of all logged-in clones.
     * - If 1+ visible clones are ALREADY running, preserves them and launches ONLY the missing/closed clones.
     */
    fun launchMissingAndAttachRunning(ctx: Context, reason: String = "Auto-Rejoiner started", alreadyDeployedLua: Boolean = false) {
        // Check BOTH real RAM (>=220MB) AND a real live game window/icon in `dumpsys window windows`
        // (using ultra-fast `pidof` on known packages — ~20ms instead of 700 /proc forks!)
        val knownSlots = discoverClones(forceRefresh = true)
        val memCmd = knownSlots.joinToString("; ") { s ->
            val p = s.pkg
            "for pid in \$(pidof '$p' 2>/dev/null); do " +
                "rss=0; while read -r k v _; do [ \"\$k\" = 'VmRSS:' ] && { rss=\$((v / 1024)); break; }; done < \"/proc/\$pid/status\" 2>/dev/null; " +
                "echo '$p':\"\$rss\"; done"
        }
        val memOut = if (memCmd.isBlank()) "" else SuShell.exec(memCmd, timeoutMs = 10_000L)
        val liveRssMap = HashMap<String, Int>()
        for (line in memOut.lines()) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                val p = line.substring(0, idx).trim()
                val mb = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                if (p.isNotEmpty() && mb > (liveRssMap[p] ?: -1)) liveRssMap[p] = mb
            }
        }
        val winDump = if (liveRssMap.isEmpty()) "" else SuShell.exec("dumpsys window windows 2>/dev/null")
        val realWindowPkgs = HashSet<String>()
        if (winDump.isNotBlank()) {
            val pkgLineRx = Regex("""\b(com\.roblox\.clie[a-zA-Z0-9._]*)\b""")
            for (block in winDump.split("Window #").drop(1)) {
                val header = block.lineSequence().firstOrNull().orEmpty()
                if (header.contains("ActivityProtocolLaunch")) continue
                val m = pkgLineRx.find(header) ?: pkgLineRx.find(block) ?: continue
                val p = m.groupValues[1]
                val isRealWin = header.contains("$p/com.roblox.client.") ||
                    block.contains("ty=BASE_APPLICATION") ||
                    block.contains("ty=APPLICATION") ||
                    block.contains("ty=1 ") ||
                    block.contains("APPLICATION_OVERLAY") ||
                    block.contains("ty=2038")
                if (isRealWin) realWindowPkgs.add(p)
            }
        }
        // Only preserve a clone if it has BOTH >=220MB RAM AND a real visible/minimized game window!
        val visibleRunningPkgs = liveRssMap.entries
            .filter { (pkg, mb) -> mb >= 220 && pkg in realWindowPkgs }
            .map { it.key }
            .toSet()

        if (visibleRunningPkgs.isEmpty()) {
            killAllAndStaggeredRejoin(ctx, reason = reason, alreadyDeployedLua = alreadyDeployedLua)
            return
        }

        if (!running.get() || forceStopped.get()) return
        DeltaKeyWatcher.cancel()
        launchingNow.set(true)
        var queuedBatchReset = false
        try {
            val gen = sessionGeneration.get()
            val lGen = launchGeneration.incrementAndGet()

            if (!alreadyDeployedLua) {
                deployBridgeLua(ctx, loadConfig(ctx))
            }

            val allClones = discoverClones(forceRefresh = true).sortedBy { it.pkg }
            val eligible = mutableListOf<CloneSlot>()
            for (s in allClones) {
                if (s.paused) continue
                val wasLockedOrOut = s.status == "LOGGED_OUT" || s.status == "REVOKED" || isSlotLockedLoggedOut(ctx, s.pkg)
                if (wasLockedOrOut) {
                    // Re-check with fastCheck=false on start so accounts logged back in manually unlock immediately!
                    if (hasLoggedInAccount(ctx, s.pkg, fastCheck = false)) {
                        eligible.add(s)
                    } else {
                        PilotCore.log("[REJOINER] Skipping ${s.username.ifBlank { s.pkg }} (Logged Out — excluded from rejoin)")
                    }
                    continue
                }
                if (hasLoggedInAccount(ctx, s.pkg, fastCheck = true) || s.pkg in visibleRunningPkgs) {
                    eligible.add(s)
                }
            }

            PilotCore.cachedScan = allClones.map { s ->
                val st = when {
                    s.status == "ACTIVE" && s.username.isNotBlank() -> "ACTIVE"
                    s.username.isNotBlank() -> "LOGGED OUT"
                    else -> "EMPTY"
                }
                AccInfo(s.pkg, s.username.ifBlank { "Empty" }, st)
            }
            if (eligible.isEmpty()) return

            val info = getLiveDisplayInfo(ctx)
            val rects = computeSmartRects(eligible.size, info.landW, info.landH, ctx)
            val nowTs = System.currentTimeMillis()
            val missing = mutableListOf<CloneSlot>()
            var keptCount = 0

            eligible.forEachIndexed { idx, slot ->
                val r = rects[idx]
                slot.targetBounds = r
                if (slot.pkg in visibleRunningPkgs) {
                    keptCount++
                    val curMb = liveRssMap[slot.pkg] ?: 0
                    if (curMb > 0) slot.memMb = curMb
                    // Already-live preserved clones don't need 180s cold-boot grace — show ONLINE right away!
                    if (slot.lastLaunchMs == 0L) {
                        slot.lastLaunchMs = if (curMb >= 950) (nowTs - 180_000L) else nowTs
                    }
                    slot.launchPending = false
                    slot.launchPendingSinceMs = 0L
                    slot.noWindowTicks = 0
                    slot.status = "ACTIVE"
                    if (curMb >= 950) {
                        slot.reportedOnline = true
                        slot.gameState = "In-Game (${curMb}MB)"
                    } else if (slot.gameState == "Ready" || slot.gameState == "Queued" || slot.gameState == "Closed") {
                        slot.gameState = "Running"
                    }
                } else {
                    slot.launchPending = true
                    slot.launchPendingSinceMs = nowTs
                    slot.lastPingMs = 0L
                    slot.lastPresenceCheckMs = 0L
                    slot.lastCpuTicks = -1L
                    slot.frozenTicks = 0
                    slot.noWindowTicks = 0
                    slot.notInGameChecks = 0
                    slot.zeroFpsPings = 0
                    slot.reportedOnline = false
                    slot.gameState = "Queued"
                    missing.add(slot)
                }
            }

            PilotCore.log("[REJOINER] ⚡ Preserved $keptCount running clone(s) -> launching ${missing.size} missing clone(s) ($reason)")
            if (keptCount > 0) {
                PilotCore.restoreAllMinimizedClones()
                // Also re-verify after 1.5s in case MainActivity finished opening on top of preserved clones
                Thread {
                    runCatching {
                        Thread.sleep(1_500L)
                        if (running.get() && !isPaused()) PilotCore.restoreAllMinimizedClones()
                    }
                }.apply { isDaemon = true; start() }
            }
            if (missing.isNotEmpty()) {
                val paceSec = loadConfig(ctx).staggerDelaySec.coerceIn(10, 30)
                purgeFreeformStacksAndTasks(missing.map { it.pkg })
                missing.forEachIndexed { idx, slot ->
                    val waitAfter = if (idx < missing.lastIndex) paceSec else 0
                    queueStaggeredLaunch(ctx, slot, reason, gen, lGen, alreadyKilled = false, skipAccountVerify = true, isBatchItem = true, paceAfterSec = waitAfter)
                }
            }

            queuedBatchReset = true
            launchExec.execute {
                try {
                    if (missing.isNotEmpty()) {
                        postVerifyLaunchedClones(ctx, missing, lGen)
                    }
                } finally {
                    launchingNow.set(false)
                }
            }
        } finally {
            if (!queuedBatchReset) launchingNow.set(false)
        }
    }

    fun killAllAndStaggeredRejoin(ctx: Context, reason: String = "Manual rejoin", alreadyDeployedLua: Boolean = false) {
        if (!running.get() || forceStopped.get()) return
        DeltaKeyWatcher.cancel()
        launchingNow.set(true)
        var queuedBatchReset = false
        try {
            val gen = sessionGeneration.get()
            val lGen = launchGeneration.incrementAndGet()

            if (!alreadyDeployedLua) {
                deployBridgeLua(ctx, loadConfig(ctx))
            }
            val killedCount = killAllRobloxInstances()

            val allClones = discoverClones(forceRefresh = true).sortedBy { it.pkg }
            val eligible = mutableListOf<CloneSlot>()
            for (s in allClones) {
                if (s.paused) continue
                val needsFullRecheck = s.status == "LOGGED_OUT" || s.status == "REVOKED" || isSlotLockedLoggedOut(ctx, s.pkg)
                if (hasLoggedInAccount(ctx, s.pkg, fastCheck = !needsFullRecheck)) {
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

            PilotCore.log("[REJOINER] ⚡ Stopped $killedCount clone(s) -> fast-launching ${eligible.size} account(s) ($reason)")
            if (eligible.isEmpty()) return

            // Purge stale Android 10 freeform stacks/tasks and wait briefly so killed clones exit cleanly
            if (!sleepWhileLaunchActive(250L, lGen)) return
            purgeFreeformStacksAndTasks(eligible.map { it.pkg })

            // Read LIVE screen dimensions & Smallest Width DPI, then write exact size + position BEFORE launch
            val info = getLiveDisplayInfo(ctx)
            val rects = computeSmartRects(eligible.size, info.landW, info.landH, ctx)
            eligible.forEachIndexed { idx, slot ->
                val r = rects[idx]
                slot.targetBounds = r
                syncAppClonerBounds(slot.pkg, r)
            }
            PilotCore.log(
                "[ARRANGE] Pre-tiled ${eligible.size} clone(s) for ${info.landW}x${info.landH} (dpi=${info.dpi}, sw=${info.smallestWidthDp}dp, bar=${info.headerH}px)"
            )

            val nowTs = System.currentTimeMillis()
            eligible.forEach { slot ->
                slot.launchPending = true
                slot.launchPendingSinceMs = nowTs
                slot.lastPingMs = 0L
                slot.lastPresenceCheckMs = 0L
                slot.lastCpuTicks = -1L
                slot.frozenTicks = 0
                slot.noWindowTicks = 0
                slot.notInGameChecks = 0
                slot.zeroFpsPings = 0
                slot.reportedOnline = false
                slot.gameState = "Queued"
            }

            val paceSec = loadConfig(ctx).staggerDelaySec.coerceIn(10, 30)
            eligible.forEachIndexed { idx, slot ->
                val waitAfter = if (idx < eligible.lastIndex) paceSec else 0
                queueStaggeredLaunch(ctx, slot, reason, gen, lGen, alreadyKilled = true, skipAccountVerify = true, isBatchItem = true, paceAfterSec = waitAfter)
            }

            queuedBatchReset = true
            launchExec.execute {
                try {
                    postVerifyLaunchedClones(ctx, eligible, lGen)
                } finally {
                    launchingNow.set(false)
                }
            }
        } finally {
            if (!queuedBatchReset) launchingNow.set(false)
        }
    }

    internal fun buildLaunchUri(cfg: RejoinConfig, slot: CloneSlot): String {
        // 1. Per-account Place ID / VIP Link override has highest priority!
        val acctTarget = resolveTargetForSlot(cfg, slot)
        if (acctTarget.isNotEmpty()) {
            val built = buildPlaceDeepLink(acctTarget)
            if (built.isNotEmpty()) return built
        }
        // 2. Device-wide VIP private server links
        val vips = cfg.privateServerLinks.split(",", "\n").map { it.trim() }.filter { it.isNotBlank() }
        if (vips.isNotEmpty()) {
            val pick = vips[vipIndex++ % vips.size]
            val built = buildPlaceDeepLink(pick)
            if (built.isNotEmpty()) return built
        }
        // 3. Device-wide Place ID or slot's last known placeId -> direct join `roblox://experiences/start?placeId=...`
        val pid = resolveGameOrTarget(cfg.targetPlaceId).ifBlank { slot.placeId }
        return buildPlaceDeepLink(pid)
    }

    fun deployBridgeLua(ctx: Context, cfg: RejoinConfig) {
        val lua = """
            -- Pilot v2.2.4 Zero-Lag Fast Bridge (pilot_bridge.lua: runs AFTER Nousigi, catches ALL kicks/Failed-to-Load <2s, 4s low-CPU ping!)
            if getgenv().__PILOT_BRIDGE_V224 then return end
            getgenv().__PILOT_BRIDGE_V224 = true

            task.spawn(function()
            local okMain, _ = pcall(function()
            local Players = game:GetService("Players")
            local RunService = game:GetService("RunService")
            local GuiService = game:GetService("GuiService")
            local VirtualUser = game:GetService("VirtualUser")
            local Lighting = game:GetService("Lighting")
            local HttpService = game:GetService("HttpService")
            local Stats = game:GetService("Stats")

            local req = (syn and syn.request) or (http and http.request) or http_request or request
            if not req then
                local tReq = os.clock()
                while not req and (os.clock() - tReq) < 5.0 do
                    task.wait(0.1)
                    req = (syn and syn.request) or (http and http.request) or http_request or request
                end
            end
            if not req then return end

            -- Do NOT block first ping on game.Loaded:Wait() so Lobby pings immediately once LocalPlayer exists!
            while not Players.LocalPlayer do
                task.wait(0.1)
            end
            local lp = Players.LocalPlayer

            local function enc(s) return HttpService:UrlEncode(tostring(s or "")) end

            local function getMetrics()
                local pingMs = 0
                local memMb = 0
                pcall(function() pingMs = math.floor(Stats.Network.ServerStatsItem["Data Ping"]:GetValue()) end)
                pcall(function() memMb = math.floor(Stats:GetTotalMemoryUsageMb()) end)
                return pingMs, memMb
            end

            -- INSTANT Lobby / In-Game ping the moment LocalPlayer exists (zero interference with Nousigi)
            task.spawn(function()
                local initPing, initMem = getMetrics()
                local initState = (game.PlaceId == 8304191830) and "Lobby" or "In-Game"
                pcall(function()
                    req({
                        Url = "http://127.0.0.1:8765/ping?user=" .. enc(lp.Name)
                            .. "&uid=" .. enc(lp.UserId)
                            .. "&placeId=" .. enc(game.PlaceId)
                            .. "&jobId=" .. enc(game.JobId)
                            .. "&fps=60&ping=" .. initPing .. "&mem=" .. initMem .. "&state=" .. enc(initState),
                        Method = "GET"
                    })
                end)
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

            local antiAfkEnabled = ${cfg.antiAfk}
            local function pulseAntiAfk()
                if not antiAfkEnabled then return end
                pcall(function()
                    VirtualUser:CaptureController()
                    VirtualUser:Button2Down(Vector2.new(0, 0), workspace.CurrentCamera and workspace.CurrentCamera.CFrame or CFrame.new())
                    task.wait(0.05)
                    VirtualUser:Button2Up(Vector2.new(0, 0), workspace.CurrentCamera and workspace.CurrentCamera.CFrame or CFrame.new())
                    VirtualUser:ClickButton2(Vector2.new())
                end)
            end

            -- Disable Roblox's built-in 20-minute AFK idle connections AFTER game loads (never touch internals early!)
            task.spawn(function()
                if not game:IsLoaded() then pcall(function() game.Loaded:Wait() end) end
                if antiAfkEnabled and type(getconnections) == "function" then
                    pcall(function()
                        for _, conn in ipairs(getconnections(lp.Idled)) do
                            if conn.Disable then conn:Disable() end
                        end
                    end)
                end
            end)

            lp.Idled:Connect(function()
                pulseAntiAfk()
            end)

            -- Proactive Anti-AFK keepalive every 9 minutes (540s) so 20-minute AFK kick (Code 278) never triggers
            task.spawn(function()
                while true do
                    task.wait(540)
                    pulseAntiAfk()
                end
            end)

            local fpsApplied = false
            local function applyFpsBoost()
                if fpsApplied then return end
                fpsApplied = true
                task.spawn(function()
                    -- Wait until game is fully loaded + 15s so Nousigi finishes initializing untouched!
                    if not game:IsLoaded() then pcall(function() game.Loaded:Wait() end) end
                    task.wait(15)
                    pcall(function()
                        -- Cap FPS to 20 so 4 clones don't starve the virtual GPU trying to render 60 FPS each!
                        if type(setfpscap) == "function" then
                            pcall(setfpscap, 20)
                        end
                        settings().Rendering.QualityLevel = Enum.QualityLevel.Level01
                        Lighting.GlobalShadows = false
                        Lighting.FogEnd = 9e9
                        Lighting.Brightness = 1
                        pcall(function()
                            local terrain = workspace:FindFirstChildOfClass("Terrain")
                            if terrain then
                                terrain.WaterWaveSize = 0
                                terrain.WaterWaveSpeed = 0
                                terrain.WaterReflectance = 0
                                terrain.WaterTransparency = 0
                            end
                        end)
                        for _, v in ipairs(Lighting:GetChildren()) do
                            if v:IsA("PostEffect") or v:IsA("Atmosphere") or v:IsA("BloomEffect") or v:IsA("BlurEffect") or v:IsA("SunRaysEffect") then
                                v.Enabled = false
                            end
                        end
                        local list = workspace:GetDescendants()
                        for i = 1, #list do
                            local d = list[i]
                            if d:IsA("ParticleEmitter") or d:IsA("Trail") or d:IsA("Beam") or d:IsA("Smoke") or d:IsA("Fire") or d:IsA("Sparkles") then
                                d.Enabled = false
                            elseif d:IsA("BasePart") then
                                d.CastShadow = false
                                d.Material = Enum.Material.SmoothPlastic
                                d.Reflectance = 0
                            elseif d:IsA("Decal") or d:IsA("Texture") then
                                d.Transparency = 1
                            end
                            if i % 150 == 0 then task.wait() end
                        end
                        pcall(function() collectgarbage("collect") end)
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
                    elseif ov then
                        -- Also catch non-standard kick / data-load / moderator / AFK prompts inside promptOverlay
                        local txt = extractPromptText(ov)
                        local low = string.lower(txt)
                        if txt ~= "" and (
                            string.find(low, "disconnected", 1, true)
                            or string.find(low, "kicked", 1, true)
                            or string.find(low, "20 minutes", 1, true)
                            or string.find(low, "lost connection", 1, true)
                            or string.find(low, "connection failed", 1, true)
                            or string.find(low, "failed to connect", 1, true)
                            or string.find(low, "unable to join", 1, true)
                            or string.find(low, "teleport failed", 1, true)
                            or string.find(low, "server is full", 1, true)
                            or string.find(low, "error code", 1, true)
                            or string.find(low, "check your internet", 1, true)
                            or string.find(low, "unknown error", 1, true)
                            or string.find(low, "please reconnect", 1, true)
                            or string.find(low, "please rejoin", 1, true)
                            or string.find(low, "already full", 1, true)
                            or string.find(low, "unexpected error", 1, true)
                            or string.find(low, "corrupted", 1, true)
                            or string.find(low, "reinstall", 1, true)
                            or string.find(low, "failed to load", 1, true)
                            or string.find(low, "data", 1, true) and string.find(low, "rejoin", 1, true)
                            or string.find(low, "moderator", 1, true)
                            or string.find(low, "shut down", 1, true)
                        ) then
                            promptVisible = true
                            promptText = txt
                        end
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
                    -- Check disconnect popups every 2s (0 HTTP!), send HTTP ping every 4s (halves socket CPU!)
                    if cycle % 2 ~= 0 then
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
                                .. "&uid=" .. enc(lp.UserId)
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
                            if data.antiAfk ~= nil then antiAfkEnabled = data.antiAfk end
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
            end) -- end pcall
            end) -- end outer task.spawn
        """.trimIndent()

        val tmp = File(ctx.cacheDir, "pilot_bridge.lua")
        FileOutputStream(tmp).use { it.write(lua.toByteArray(Charsets.UTF_8)) }
        SuShell.exec(
            "for d in /storage/emulated/0/Delta/Autoexecute /storage/emulated/0/Delta/AutoExcecute; do " +
            "mkdir -p \"${'$'}d\" && rm -f \"${'$'}d/00_pilot_bridge.lua\" && cp '${tmp.absolutePath}' \"${'$'}d/pilot_bridge.lua\" && chmod 666 \"${'$'}d/pilot_bridge.lua\"; " +
            "done; " +
            "for p in \$(pm list packages 2>/dev/null | grep 'com.roblox.clie' | sed 's/package://'); do " +
            "for sub in \"/storage/emulated/0/Android/data/${'$'}p/files/Delta/Autoexecute\" \"/storage/emulated/0/Android/data/${'$'}p/files/Delta/AutoExcecute\"; do " +
            "mkdir -p \"${'$'}sub\" && rm -f \"${'$'}sub/00_pilot_bridge.lua\" && cp '${tmp.absolutePath}' \"${'$'}sub/pilot_bridge.lua\" && chmod 666 \"${'$'}sub/pilot_bridge.lua\"; " +
            "done; done"
        )
        tmp.delete()
    }
}