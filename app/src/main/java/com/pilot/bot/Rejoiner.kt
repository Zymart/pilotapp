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
    @Volatile var status: String = "EMPTY", // ACTIVE, OFFLINE, NO_DELTA_KEY, LOGGED_OUT, PAUSED, REVOKED, EMPTY, COOLDOWN
    @Volatile var placeId: String = "",
    @Volatile var jobId: String = "",
    @Volatile var gameState: String = "Idle",
    @Volatile var fps: Int = 0,
    @Volatile var pingMs: Int = 0,
    @Volatile var memMb: Int = 0,
    @Volatile var lastPingMs: Long = 0L,
    @Volatile var lastLaunchMs: Long = 0L,
    @Volatile var lastPresenceCheckMs: Long = 0L,
    @Volatile var reportedOnline: Boolean = false,
    @Volatile var teleportGraceUntilMs: Long = 0L,
    @Volatile var cooldownUntilMs: Long = 0L,
    @Volatile var lastKickReason: String = "",
    @Volatile var paused: Boolean = false
)

data class RejoinConfig(
    val enabled: Boolean = true,
    val autoStartOnBoot: Boolean = true,
    val targetPlaceId: String = "8304191830",
    val privateServerLinks: String = "",
    val fpsOptimization: Boolean = true,
    val render3dOff: Boolean = false,
    val nousigiKeyPath: String = "",
    val autoGetDeltaKey: Boolean = false,
    val deltaPlatoUrl: String = "",
    val startupGraceSec: Int = 45,
    val pingTimeoutSec: Int = 35,
    val staggerDelaySec: Int = 2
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
    private val running = AtomicBoolean(false)
    private val forceStopped = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val launchGeneration = AtomicLong(0L)
    private val launchExec = Executors.newSingleThreadExecutor()
    private var watchdogThread: Thread? = null

    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    @Volatile private var vipIndex = 0
    @Volatile private var screenshot3dHoldUntilMs = 0L
    @Volatile var pendingLuaCaptureUser: String = ""

    @Volatile var lastAnyBridgePingMs: Long = 0L
    @Volatile var lastPingUser: String = ""
    @Volatile var lastPingPlaceId: String = ""

    fun isRunning(): Boolean = running.get()

    fun loadConfig(ctx: Context): RejoinConfig {
        val p = PilotCore.prefs(ctx)
        return RejoinConfig(
            enabled = p.getBoolean("rj_enabled", true),
            autoStartOnBoot = p.getBoolean("rj_boot", true),
            targetPlaceId = p.getString("rj_place", "8304191830").orEmpty(),
            privateServerLinks = p.getString("rj_vip", "").orEmpty(),
            fpsOptimization = p.getBoolean("rj_fps", true),
            render3dOff = p.getBoolean("rj_3doff", false),
            nousigiKeyPath = p.getString("rj_nousigi_key_path", "").orEmpty(),
            autoGetDeltaKey = p.getBoolean("rj_auto_delta", false),
            deltaPlatoUrl = p.getString("rj_delta_url", "").orEmpty(),
            startupGraceSec = p.getInt("rj_startup_grace", 45).coerceIn(30, 180),
            pingTimeoutSec = p.getInt("rj_ping_timeout", 35).coerceIn(25, 180),
            staggerDelaySec = p.getInt("rj_stagger_sec", 2).coerceIn(1, 10)
        )
    }

    fun saveConfig(ctx: Context, cfg: RejoinConfig) {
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
        deployBridgeLua(ctx, cfg)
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

    fun discoverClones(): List<CloneSlot> {
        val pkgs = SuShell.execLines("pm list packages | grep 'com.roblox.clien' | sed 's/package://' | sort")
            .filter { it.startsWith("com.roblox.clien") }
        pkgs.forEach { pkg -> slots.putIfAbsent(pkg, CloneSlot(pkg)) }
        return pkgs.mapNotNull { slots[it] }
    }

    /** Force-stops every installed Roblox clone in one fast batched root command. */
    fun killAllRobloxInstances(): Int {
        val all = discoverClones()
        if (all.isEmpty()) return 0
        SuShell.exec(all.joinToString("; ") { "am force-stop ${it.pkg}" })
        return all.size
    }

    /**
     * Arranges active Roblox clone windows across the top strip of the screen
     * so they remain visible on top while the black console + Stop button sit below.
     */
    fun arrangeTopClones(ctx: Context): Int {
        val (rawW, rawH) = PilotCore.getDisplaySize()
        val w = max(rawW, rawH)
        val h = min(rawW, rawH)
        val topOffset = 34
        val topAreaBottom = (h * 0.56f).toInt().coerceAtLeast(240)

        val activeClones = discoverClones().filter { !it.paused && hasLoggedInAccount(ctx, it.pkg) }.take(4)
        if (activeClones.isEmpty()) return 0

        val count = activeClones.size
        val colW = w / count
        activeClones.forEachIndexed { idx, slot ->
            val taskId = PilotCore.findTaskId(slot.pkg)
            if (taskId != null) {
                val rect = Rect(idx * colW, topOffset, (idx + 1) * colW, topAreaBottom)
                SuShell.exec(
                    "am task set-windowing-mode $taskId 5 >/dev/null 2>&1; " +
                    "am task resize $taskId ${rect.left} ${rect.top} ${rect.right} ${rect.bottom} >/dev/null 2>&1"
                )
            }
        }
        return count
    }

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

    /** 2 = In-Game, 1 = Website/Home, 0 = Offline, -1 = API error */
    private fun checkRobloxPresence(slot: CloneSlot): Int {
        if (slot.username.isBlank()) return -1
        if (slot.userId <= 0L) slot.userId = resolveUserId(slot.username)
        if (slot.userId <= 0L) return -1

        val cookie = SessionVault.extractCookie(slot.pkg)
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

    fun forceRescanSlot(ctx: Context, pkg: String): CloneSlot {
        val slot = slots.getOrPut(pkg) { CloneSlot(pkg) }
        val cookie = SessionVault.extractCookie(pkg)
        val validUser = if (cookie.length >= 40) {
            SessionVault.validateCookie(cookie) ?: PilotCore.readDiskUsername(pkg).takeIf { it.isNotEmpty() }
        } else null
        if (!validUser.isNullOrEmpty()) {
            slot.username = validUser
            if (!slot.paused) slot.status = "ACTIVE"
            ctx.applicationContext.getSharedPreferences("pilot_hist", Context.MODE_PRIVATE)
                .edit().putString(pkg, validUser).apply()
            SessionVault.snapshot(ctx, pkg, validUser)
        } else {
            val histUser = PilotCore.getSlotHistoryUser(ctx, pkg)
            if (histUser.isNotEmpty()) {
                slot.username = histUser
                if (slot.status != "REVOKED") slot.status = "LOGGED_OUT"
            } else {
                slot.username = ""
                slot.status = "EMPTY"
            }
        }
        return slot
    }

    fun hasLoggedInAccount(ctx: Context, pkg: String): Boolean {
        val slot = slots.getOrPut(pkg) { CloneSlot(pkg) }
        if (slot.status == "REVOKED") return false

        val cookie = SessionVault.extractCookie(pkg)
        val diskUser = PilotCore.readDiskUsername(pkg)

        if (cookie.length >= 40 && diskUser.isNotEmpty()) {
            if (slot.username != diskUser) slot.username = diskUser
            if (!slot.paused && (slot.status == "EMPTY" || slot.status == "LOGGED_OUT")) {
                slot.status = "ACTIVE"
            }
            return true
        }

        val (res, restoredUser) = SessionVault.tryRestore(ctx, pkg)
        return when (res) {
            SessionVault.RestoreResult.RESTORED -> {
                slot.username = restoredUser
                slot.status = "ACTIVE"
                true
            }
            SessionVault.RestoreResult.REVOKED -> {
                slot.status = "REVOKED"
                false
            }
            SessionVault.RestoreResult.NO_BACKUP -> {
                val histUser = PilotCore.getSlotHistoryUser(ctx, pkg)
                if (histUser.isNotEmpty()) {
                    slot.username = histUser
                    slot.status = "LOGGED_OUT"
                } else {
                    slot.username = ""
                    slot.status = "EMPTY"
                }
                false
            }
        }
    }

    fun pickBestTestClone(ctx: Context): CloneSlot? {
        PilotCore.scanRbx(ctx)
        val all = discoverClones()
        val eligible = all.filter { !it.paused && hasLoggedInAccount(ctx, it.pkg) }
        return eligible.firstOrNull { it.status == "ACTIVE" } ?: eligible.firstOrNull()
    }

    fun launchSingleCloneToPlace(ctx: Context, pkg: String, placeId: String): Boolean {
        if (!hasLoggedInAccount(ctx, pkg)) {
            PilotCore.log("[REJOINER] Blocked launch of $pkg (Logged Out / Empty)")
            return false
        }
        deployBridgeLua(ctx, loadConfig(ctx))
        SuShell.exec("am force-stop $pkg")
        runCatching { Thread.sleep(300) }
        val uri = "roblox://experiences/start?placeId=$placeId"
        SuShell.exec("am start -p $pkg -a android.intent.action.VIEW -d '$uri' >/dev/null 2>&1")
        slots[pkg]?.apply {
            lastLaunchMs = System.currentTimeMillis()
            lastPingMs = 0L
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
            matched.username = user
            matched.placeId = placeId
            if (jobId.isNotBlank()) matched.jobId = jobId
            if (state.isNotBlank()) matched.gameState = state
            matched.fps = fps
            if (pingMs > 0) matched.pingMs = pingMs
            if (memMb > 0) matched.memMb = memMb
            matched.lastPingMs = now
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
        slot.teleportGraceUntilMs = System.currentTimeMillis() + 45_000L
        slot.gameState = "Teleporting"
    }

    fun hold3dRenderForScreenshot(ms: Long = 6000L) {
        screenshot3dHoldUntilMs = System.currentTimeMillis() + ms
    }

    fun requestLuaNativeCapture(username: String) {
        hold3dRenderForScreenshot(7000L)
        pendingLuaCaptureUser = username.trim()
    }

    fun onBridgeKick(ctx: Context, user: String, code: String, msg: String) {
        val slot = slots.values.firstOrNull { it.username.equals(user, ignoreCase = true) } ?: return
        slot.lastKickReason = "$code: $msg"
        slot.gameState = "Disconnected ($code)"
        slot.reportedOnline = false
        PilotCore.log("[REJOINER] $user kicked ($code): $msg")

        if (!isBotActive()) return

        when {
            code == "273" || msg.contains("same account", true) -> {
                slot.paused = true
                slot.status = "PAUSED"
                savePausedState(ctx)
                PilotCore.onAlert?.invoke("⏸️ Slot Paused (Error 273)", "**$user** opened on another device. Use `!resume $user`.")
            }
            code == "268" -> {
                slot.cooldownUntilMs = System.currentTimeMillis() + 600_000L
                slot.status = "COOLDOWN"
                SuShell.exec("am force-stop ${slot.pkg} && rm -rf /data/data/${slot.pkg}/cache/* 2>/dev/null")
                PilotCore.onAlert?.invoke("🛡️ Error 268 Cooldown", "**$user** paused for 10m.")
            }
            else -> {
                queueStaggeredLaunch(ctx, slot, "Kick ($code)")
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
     * Starts Auto-Rejoiner: clears console logs, kills all Roblox clones immediately,
     * launches active clones fresh (2s stagger), and monitors them every 2.5 seconds.
     */
    fun start(ctx: Context) {
        val cfg = loadConfig(ctx)
        if (!cfg.enabled) {
            PilotCore.log("[REJOINER] Disabled in CONFIG")
            return
        }
        forceStopped.set(false)
        val gen = sessionGeneration.incrementAndGet()
        if (!running.compareAndSet(false, true)) return

        PilotCore.clearLogs()
        deployBridgeLua(ctx, cfg)
        restorePausedState(ctx)

        watchdogThread = Thread {
            PilotCore.log("[REJOINER] Started — killing all clones & launching fresh")
            runCatching { killAllAndStaggeredRejoin(ctx, reason = "Auto-Rejoiner started") }

            while (running.get() && isBotActive(gen)) {
                if (!sleepWhileActive(2_500L, gen)) break
                runCatching { tickWatchdog(ctx, gen) }
            }
            PilotCore.log("[REJOINER] Stopped")
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        forceStopped.set(true)
        sessionGeneration.incrementAndGet()
        launchGeneration.incrementAndGet()
        running.set(false)
        KeyAutomator.cancel()
        watchdogThread?.interrupt()
        watchdogThread = null
        slots.values.forEach { it.reportedOnline = false }
        PilotCore.log("[REJOINER] Hard-stopped")
    }

    private fun tickWatchdog(ctx: Context, gen: Long) {
        if (!isBotActive(gen) || KeyAutomator.isRunning()) return

        val cfg = loadConfig(ctx)
        if (!cfg.enabled) return
        val list = discoverClones()
        val now = System.currentTimeMillis()

        // Single batched shell check for BOTH live ActivityRecords (catches closed/swiped-away windows instantly)
        // AND live PIDs (catches hard process crashes).
        val stateDump = SuShell.exec(
            "echo '===ACT==='; dumpsys activity activities 2>/dev/null | grep -oE 'com\\.roblox\\.clien[a-zA-Z0-9_]*' | sort -u; " +
            "echo '===PID==='; ps -A -o NAME 2>/dev/null | grep -oE 'com\\.roblox\\.clien[a-zA-Z0-9_]*' | sort -u"
        )
        val actPart = stateDump.substringAfter("===ACT===", "").substringBefore("===PID===")
        val pidPart = stateDump.substringAfter("===PID===", "")
        val liveActivities = actPart.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val liveProcesses = pidPart.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        for (slot in list) {
            if (!isBotActive(gen)) return

            if (slot.paused) {
                slot.status = "PAUSED"
                continue
            }
            if (slot.cooldownUntilMs > now) {
                slot.status = "COOLDOWN"
                continue
            }
            if (slot.username.isBlank() || slot.status == "EMPTY" || slot.status == "LOGGED_OUT" || slot.status == "REVOKED") {
                continue
            }

            val sinceLaunch = now - slot.lastLaunchMs
            val hasProcess = slot.pkg in liveProcesses
            val hasActivity = slot.pkg in liveActivities

            // 1. Instant close / crash detection (after 5s launch settle window):
            // Closing via 'X' or Recents removes ActivityRecord immediately even if cached PID lingers!
            if (sinceLaunch > 5_000L && (!hasProcess || !hasActivity)) {
                slot.status = "OFFLINE"
                slot.gameState = if (!hasProcess) "Process Closed" else "Window Closed"
                slot.reportedOnline = false
                slot.lastLaunchMs = now
                PilotCore.log("[REJOINER] ${slot.username} closed -> fast rejoining")
                queueStaggeredLaunch(ctx, slot, "Closed", gen)
                continue
            }

            if (now < slot.teleportGraceUntilMs) continue

            // 2. Fresh Delta /ping -> confirmed online
            val hasFreshPing = slot.lastPingMs > 0L && (now - slot.lastPingMs) < (cfg.pingTimeoutSec * 1000L)
            if (hasFreshPing) {
                if (!slot.reportedOnline) {
                    slot.reportedOnline = true
                    PilotCore.log("Online Account - ${slot.username} (Bridge)")
                }
                continue
            }

            // 3. Fallback Presence API check (when Delta didn't ping after boot window)
            if (sinceLaunch > (cfg.startupGraceSec * 1000L) && (now - slot.lastPresenceCheckMs) > 15_000L) {
                slot.lastPresenceCheckMs = now
                val presence = checkRobloxPresence(slot)
                when (presence) {
                    2 -> {
                        slot.status = "ACTIVE"
                        slot.gameState = "In-Game"
                        if (!slot.reportedOnline) {
                            slot.reportedOnline = true
                            PilotCore.log("Online Account - ${slot.username} (In-Game)")
                        }
                    }
                    0, 1 -> {
                        slot.status = "OFFLINE"
                        slot.gameState = "Not In-Game"
                        slot.reportedOnline = false
                        slot.lastLaunchMs = now
                        PilotCore.log("[REJOINER] ${slot.username} not in-game -> rejoining")
                        queueStaggeredLaunch(ctx, slot, "Not in-game", gen)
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
        alreadyKilled: Boolean = false
    ) {
        forceStopped.set(false)
        slot.lastLaunchMs = System.currentTimeMillis()
        slot.reportedOnline = false
        launchExec.execute {
            if (forceStopped.get() || launchGeneration.get() != expectedLaunchGen) return@execute
            if (running.get() && expectedGen != sessionGeneration.get()) return@execute
            if (slot.paused || slot.username.isBlank()) return@execute

            val cfg = loadConfig(ctx)
            PilotCore.log("[REJOINER] Launching ${slot.username} (${slot.pkg.removePrefix("com.roblox.")}) — $reason")

            if (!alreadyKilled) {
                SuShell.exec("am force-stop ${slot.pkg}")
                if (!sleepWhileLaunchActive(250L, expectedLaunchGen)) return@execute
            }

            val deepLink = buildLaunchUri(cfg, slot)
            if (deepLink.isNotBlank()) {
                SuShell.exec("am start -p ${slot.pkg} -a android.intent.action.VIEW -d '$deepLink' >/dev/null 2>&1")
            } else {
                SuShell.exec("monkey -p ${slot.pkg} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
            }
            slot.lastLaunchMs = System.currentTimeMillis()
            slot.lastPingMs = 0L
            slot.lastPresenceCheckMs = 0L
            slot.reportedOnline = false
            slot.status = "ACTIVE"
            slot.gameState = "Launching"

            val staggerMs = (cfg.staggerDelaySec.coerceIn(1, 10)) * 1000L
            sleepWhileLaunchActive(staggerMs, expectedLaunchGen)
        }
    }

    fun killAllAndStaggeredRejoin(ctx: Context, reason: String = "Manual rejoin") {
        KeyAutomator.cancel()
        forceStopped.set(false)
        val gen = sessionGeneration.get()
        val lGen = launchGeneration.incrementAndGet()

        val killedCount = killAllRobloxInstances()
        PilotCore.scanRbx(ctx)
        val eligible = discoverClones().filter { !it.paused && hasLoggedInAccount(ctx, it.pkg) }

        PilotCore.log("[REJOINER] Killed $killedCount clone(s) -> fast-launching ${eligible.size} active ($reason)")
        if (eligible.isEmpty()) return

        if (!sleepWhileLaunchActive(350L, lGen)) return
        val now = System.currentTimeMillis()
        eligible.forEach { slot ->
            slot.lastLaunchMs = now
            slot.lastPingMs = 0L
            slot.lastPresenceCheckMs = 0L
            slot.reportedOnline = false
            slot.gameState = "Queued"
            queueStaggeredLaunch(ctx, slot, reason, gen, lGen, alreadyKilled = true)
        }

        // Dock launched clones neatly across the top strip after stagger finishes so black console + Stop button stay clear below
        launchExec.execute {
            if (!forceStopped.get() && launchGeneration.get() == lGen) {
                if (sleepWhileLaunchActive(1200L, lGen)) {
                    arrangeTopClones(ctx)
                }
            }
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
            "roblox://experiences/start?placeId=$pid"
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

            local req = (syn and syn.request) or http_request or request
            if not req then return end

            repeat task.wait(0.5) until Players.LocalPlayer
            local lp = Players.LocalPlayer

            local function enc(s) return HttpService:UrlEncode(tostring(s or "")) end

            pcall(function()
                req({
                    Url = "http://127.0.0.1:8765/ping?user=" .. enc(lp.Name)
                        .. "&placeId=" .. enc(game.PlaceId)
                        .. "&jobId=" .. enc(game.JobId)
                        .. "&fps=30&ping=0&mem=0&state=Loaded",
                    Method = "GET"
                })
            end)

            getgenv().PilotSnap = function()
                pcall(function()
                    pcall(function()
                        local cs = game:GetService("CaptureService")
                        cs:CaptureScreenshot(function() end)
                    end)
                    req({ Url = "http://127.0.0.1:8765/ss?user=" .. enc(lp.Name), Method = "GET" })
                end)
            end

            lp.OnTeleport:Connect(function()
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

            GuiService.ErrorMessageChanged:Connect(function(msg)
                local code = ""
                pcall(function() code = tostring(GuiService:GetErrorCode().Value) end)
                pcall(function()
                    req({ Url = "http://127.0.0.1:8765/kick?user=" .. enc(lp.Name) .. "&code=" .. enc(code) .. "&msg=" .. enc(msg), Method = "GET" })
                end)
            end)

            local frames = 0
            RunService.RenderStepped:Connect(function() frames += 1 end)

            task.spawn(function()
                local cycle = 0
                while true do
                    cycle += 1
                    local fps = math.floor(frames / 8)
                    frames = 0
                    local pingMs = 0
                    local memMb = 0
                    pcall(function() pingMs = math.floor(Stats.Network.ServerStatsItem["Data Ping"]:GetValue()) end)
                    pcall(function() memMb = math.floor(Stats:GetTotalMemoryUsageMb()) end)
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
                                pcall(function() RunService:Set3dRenderingEnabled(true) end)
                                task.wait(0.25)
                                pcall(function()
                                    local cs = game:GetService("CaptureService")
                                    cs:CaptureScreenshot(function() end)
                                end)
                                req({ Url = "http://127.0.0.1:8765/ss?user=" .. enc(lp.Name), Method = "GET" })
                            end
                        end)
                    end
                    if cycle % 15 == 0 then
                        pcall(function() collectgarbage("collect") end)
                    end
                    task.wait(8)
                end
            end)
        """.trimIndent()

        val tmp = File(ctx.cacheDir, "pilot_bridge.lua")
        FileOutputStream(tmp).use { it.write(lua.toByteArray(Charsets.UTF_8)) }
        SuShell.exec(
            "for d in /storage/emulated/0/Delta/Autoexecute /storage/emulated/0/Delta/AutoExcecute; do " +
            "mkdir -p \"${'$'}d\" && cp '${tmp.absolutePath}' \"${'$'}d/pilot_bridge.lua\" && chmod 666 \"${'$'}d/pilot_bridge.lua\"; " +
            "done"
        )
        tmp.delete()
    }
}