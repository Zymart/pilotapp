package com.pilot.bot

import android.content.Context
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Lightweight WebSocket client connecting this phone directly to the central
 * Bot-Hosting deployment (Esmeringhoy). Eliminates per-phone Discord Bot tokens
 * and gateway rate-limit / token-reset storms.
 */
class HubClient(private val ctx: Context) {
    companion object {
        private val singletonLock = Any()
        @Volatile private var activeClient: HubClient? = null
    }

    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .pingInterval(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val schedExec = Executors.newSingleThreadScheduledExecutor()
    private val workerExec = Executors.newFixedThreadPool(4)

    private var ws: WebSocket? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var hbTask: ScheduledFuture<*>? = null

    @Volatile private var alive = true
    @Volatile private var connecting = false
    @Volatile private var activeEndpointKey = ""
    @Volatile private var socketSeqId = 0L
    @Volatile private var lastDialMs = 0L
    @Volatile private var connectedAtMs = 0L
    @Volatile private var lastPingSentMs = 0L
    @Volatile private var retryDelaySec = 5L
    @Volatile var isConnected = false
        private set

    fun start() {
        synchronized(singletonLock) {
            val prev = activeClient
            if (prev != null && prev !== this) {
                runCatching { prev.stop() }
            }
            activeClient = this
        }
        alive = true
        hbTask?.cancel(true)
        hbTask = schedExec.scheduleAtFixedRate({
            runCatching {
                if (alive && isConnected && ws != null) {
                    sendHelloOrPing("ping")
                }
            }
        }, 30, 30, TimeUnit.SECONDS)
        ensureConnected(forceReconnect = false)
    }

    fun stop() {
        synchronized(singletonLock) {
            if (activeClient === this) activeClient = null
        }
        alive = false
        isConnected = false
        connecting = false
        PilotCore.isHubConnected = false
        socketSeqId++
        reconnectTask?.cancel(false)
        reconnectTask = null
        hbTask?.cancel(true)
        hbTask = null
        runCatching { ws?.close(1000, "Stopped") }
        ws = null
        schedExec.shutdownNow()
        workerExec.shutdownNow()
    }

    @Synchronized
    fun ensureConnected(forceReconnect: Boolean = false) {
        if (!alive) return
        val url = PilotCore.getHubUrl(ctx)
        if (url.isBlank()) {
            closeSocketLocked("Hub URL blank")
            return
        }
        val secret = PilotCore.getHubSecret(ctx)
        val cloud = PilotCore.getCloud(ctx)
        val key = "$url|$secret|$cloud"
        val changed = key != activeEndpointKey
        if (!changed && (isConnected || connecting || ws != null) && !forceReconnect) {
            return
        }
        if (changed || forceReconnect) {
            closeSocketLocked("Config update")
        }
        connect()
    }

    @Synchronized
    private fun closeSocketLocked(reason: String) {
        socketSeqId++
        isConnected = false
        connecting = false
        PilotCore.isHubConnected = false
        reconnectTask?.cancel(false)
        reconnectTask = null
        val old = ws
        ws = null
        runCatching { old?.close(1000, reason) }
    }

    private fun buildWsUrl(rawUrl: String): String {
        val clean = rawUrl.trim().trimEnd('/')
        val base = when {
            clean.startsWith("ws://", true) || clean.startsWith("wss://", true) -> clean
            clean.startsWith("https://", true) -> "wss://" + clean.substring(8)
            clean.startsWith("http://", true) -> "ws://" + clean.substring(7)
            else -> "ws://$clean"
        }
        return if (base.endsWith("/pilot_ws")) base else "$base/pilot_ws"
    }

    @Synchronized
    private fun connect() {
        if (!alive) return
        val rawUrl = PilotCore.getHubUrl(ctx)
        if (rawUrl.isBlank()) return
        val secret = PilotCore.getHubSecret(ctx)
        val cloud = PilotCore.getCloud(ctx)
        val endpointKey = "$rawUrl|$secret|$cloud"

        if (endpointKey == activeEndpointKey && (connecting || isConnected || ws != null)) {
            return
        }

        val now = System.currentTimeMillis()
        if (lastDialMs > 0L && (now - lastDialMs) < 4_500L) {
            scheduleReconnect()
            return
        }

        closeSocketLocked("Superseded")
        activeEndpointKey = endpointKey
        lastDialMs = now
        connecting = true
        val myGen = ++socketSeqId

        val wsUrl = buildWsUrl(rawUrl)
        PilotCore.log("[HUB] Connecting to $wsUrl ...")
        val req = runCatching { Request.Builder().url(wsUrl).build() }.getOrElse {
            connecting = false
            PilotCore.log("[HUB] Invalid Hub URL: $wsUrl")
            return
        }

        ws = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(w: WebSocket, response: Response) {
                if (myGen != socketSeqId || !alive) {
                    runCatching { w.close(1000, "Stale") }
                    return
                }
                connecting = false
                isConnected = true
                connectedAtMs = System.currentTimeMillis()
                PilotCore.isHubConnected = true
                PilotCore.log("[HUB] Connected to Bot-Hosting as $cloud (${PilotCore.APP_VERSION})")
                sendHelloOrPing("hello", sockOverride = w)
            }

            override fun onMessage(w: WebSocket, text: String) {
                if (myGen != socketSeqId || !alive) return
                workerExec.execute {
                    if (myGen != socketSeqId || !alive) return@execute
                    runCatching { handleHubMessage(JSONObject(text)) }
                }
            }

            override fun onClosed(w: WebSocket, code: Int, reason: String) {
                if (myGen != socketSeqId || !alive) return
                if (ws === w) ws = null
                connecting = false
                isConnected = false
                PilotCore.isHubConnected = false
                val uptimeMs = if (connectedAtMs > 0L) System.currentTimeMillis() - connectedAtMs else 0L
                if (uptimeMs >= 30_000L) {
                    retryDelaySec = 5L
                } else if (code == 4000) {
                    retryDelaySec = retryDelaySec.coerceAtLeast(15L)
                }
                PilotCore.log("[HUB] Disconnected ($code${if (reason.isNotBlank()) ": $reason" else ""}) — retrying in ${retryDelaySec}s")
                scheduleReconnect()
            }

            override fun onFailure(w: WebSocket, t: Throwable, response: Response?) {
                if (myGen != socketSeqId || !alive) return
                if (ws === w) ws = null
                connecting = false
                isConnected = false
                PilotCore.isHubConnected = false
                val uptimeMs = if (connectedAtMs > 0L) System.currentTimeMillis() - connectedAtMs else 0L
                if (uptimeMs >= 30_000L) {
                    retryDelaySec = 5L
                }
                PilotCore.log("[HUB] Connect error (${t.message?.take(70) ?: "network"}) — retrying in ${retryDelaySec}s")
                scheduleReconnect()
            }
        })
    }

    @Synchronized
    private fun scheduleReconnect() {
        if (!alive) return
        if (reconnectTask != null && reconnectTask?.isDone == false) return
        val delay = retryDelaySec.coerceIn(5L, 60L)
        retryDelaySec = (delay * 2L).coerceAtMost(60L)
        val jitter = (Math.random() * 3.0).toLong()
        reconnectTask = schedExec.schedule({
            reconnectTask = null
            connect()
        }, delay + jitter, TimeUnit.SECONDS)
    }

    private fun buildSlotsJson(): JSONArray {
        val arr = JSONArray()
        val now = System.currentTimeMillis()
        val cached = PilotCore.cachedScan
        if (cached.isNotEmpty()) {
            cached.forEach { a ->
                val s = Rejoiner.slots[a.pkg]
                val pingAgo = if (s != null && s.lastPingMs > 0L) ((now - s.lastPingMs) / 1000L).toInt() else -1
                arr.put(
                    JSONObject()
                        .put("pkg", a.pkg)
                        .put("user", a.user)
                        .put("status", a.status)
                        .put("fps", s?.fps ?: 0)
                        .put("ping_ms", s?.pingMs ?: 0)
                        .put("mem_mb", s?.memMb ?: 0)
                        .put("ping_ago", pingAgo)
                        .put("paused", s?.paused ?: false)
                        .put("game_state", s?.gameState ?: "")
                        .put("place_id", s?.placeId ?: "")
                )
            }
        } else {
            Rejoiner.slots.values.sortedBy { it.pkg }.forEach { s ->
                val st = when {
                    s.paused -> "PAUSED"
                    s.status == "ACTIVE" && s.username.isNotBlank() -> "ACTIVE"
                    s.username.isNotBlank() -> "LOGGED OUT"
                    else -> "EMPTY"
                }
                val pingAgo = if (s.lastPingMs > 0L) ((now - s.lastPingMs) / 1000L).toInt() else -1
                arr.put(
                    JSONObject()
                        .put("pkg", s.pkg)
                        .put("user", s.username.ifBlank { "Empty" })
                        .put("status", st)
                        .put("fps", s.fps)
                        .put("ping_ms", s.pingMs)
                        .put("mem_mb", s.memMb)
                        .put("ping_ago", pingAgo)
                        .put("paused", s.paused)
                        .put("game_state", s.gameState)
                        .put("place_id", s.placeId)
                )
            }
        }
        return arr
    }

    private fun sendJson(obj: JSONObject, sockOverride: WebSocket? = null): Boolean {
        val sock = sockOverride ?: ws ?: return false
        return runCatching { sock.send(obj.toString()) }.getOrDefault(false)
    }

    fun sendHelloOrPing(msgType: String = "ping", sockOverride: WebSocket? = null) {
        val now = System.currentTimeMillis()
        if (msgType == "ping" && (now - lastPingSentMs) < 8_000L) return
        lastPingSentMs = now
        val cfg = Rejoiner.loadConfig(ctx)
        val roleArr = JSONArray().apply {
            PilotCore.getAllowedIds(ctx).forEach { put(it) }
        }
        val pkt = JSONObject()
            .put("type", msgType)
            .put("device", PilotCore.getCloud(ctx))
            .put("device_id", PilotCore.getDeviceId(ctx))
            .put("secret", PilotCore.getHubSecret(ctx))
            .put("version", PilotCore.APP_VERSION)
            .put("allowed_roles", roleArr)
            .put("ss_channel", PilotCore.getSsChannel(ctx))
            .put("webhook_url", PilotCore.getWebhookUrl(ctx))
            .put("auto_ss", PilotCore.getAutoSsEnabled(ctx))
            .put("rejoin_enabled", cfg.enabled)
            .put("rejoin_running", Rejoiner.isRunning())
            .put("rejoin_paused", Rejoiner.isPaused())
            .put("place_id", cfg.targetPlaceId)
            .put("slots", buildSlotsJson())
        sendJson(pkt, sockOverride)
    }

    fun sendEvent(
        eventName: String,
        title: String = "",
        description: String = "",
        color: Int = 0x38BDF8,
        imageFile: File? = null,
        extra: JSONObject? = null
    ): Boolean {
        if (!isConnected || ws == null) return false
        val pkt = JSONObject()
            .put("type", "event")
            .put("event", eventName)
            .put("device", PilotCore.getCloud(ctx))
            .put("title", title)
            .put("description", description)
            .put("color", color)
            .put("channel_id", PilotCore.getSsChannel(ctx))
        if (extra != null) pkt.put("extra", extra)
        if (imageFile != null && imageFile.exists() && imageFile.length() > 0L) {
            val bytes = runCatching { imageFile.readBytes() }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                pkt.put("image_b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                pkt.put("image_name", if (imageFile.name.endsWith(".png", true)) "screen.png" else "screen.jpg")
            }
        }
        return sendJson(pkt)
    }

    private fun handleHubMessage(pkt: JSONObject) {
        when (pkt.optString("type")) {
            "setup_sync" -> {
                val ch = pkt.optString("channel_id", "")
                val wh = pkt.optString("webhook_url", "")
                val roles = when (val rawRoles = pkt.opt("allowed_roles")) {
                    is JSONArray -> (0 until rawRoles.length())
                        .map { rawRoles.optString(it).trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString(",")
                    else -> rawRoles?.toString()?.trim().orEmpty()
                }
                var changed = false
                if (ch.isNotBlank() && ch != PilotCore.getSsChannel(ctx)) {
                    PilotCore.saveSsChannel(ctx, ch)
                    changed = true
                }
                if (wh.isNotBlank() && wh != PilotCore.getWebhookUrl(ctx)) {
                    PilotCore.saveWebhookUrl(ctx, wh)
                    changed = true
                }
                if (pkt.has("auto_ss")) {
                    val autoSsVal = pkt.optBoolean("auto_ss", true)
                    if (autoSsVal != PilotCore.getAutoSsEnabled(ctx)) {
                        PilotCore.saveAutoSsEnabled(ctx, autoSsVal)
                        changed = true
                    }
                }
                if (pkt.has("allowed_roles") && roles != PilotCore.getAllowedIdsRaw(ctx)) {
                    PilotCore.saveConfig(
                        ctx,
                        PilotCore.getCloud(ctx),
                        PilotCore.getToken(ctx),
                        roles,
                        PilotCore.getSsChannel(ctx),
                        PilotCore.getUpdateUrl(ctx),
                        PilotCore.getWebhookUrl(ctx),
                        PilotCore.getAutoSsEnabled(ctx)
                    )
                    changed = true
                }
                if (changed) {
                    PilotCore.log("[HUB] Synced setup (channel=$ch autoSS=${PilotCore.getAutoSsEnabled(ctx)})")
                }
            }
            "cmd" -> handleCommand(pkt)
        }
    }

    private fun reply(
        reqId: String,
        ok: Boolean = true,
        title: String = "",
        description: String = "",
        color: Int = if (ok) 0x22C55E else 0xEF4444,
        fields: List<Triple<String, String, Boolean>> = emptyList(),
        imageFile: File? = null,
        data: JSONObject? = null
    ) {
        val resp = JSONObject()
            .put("type", "resp")
            .put("req_id", reqId)
            .put("device", PilotCore.getCloud(ctx))
            .put("ok", ok)
            .put("title", title)
            .put("description", description)
            .put("color", color)
        if (fields.isNotEmpty()) {
            val fArr = JSONArray()
            fields.forEach { (n, v, inl) ->
                fArr.put(JSONObject().put("name", n).put("value", v.ifBlank { "—" }).put("inline", inl))
            }
            resp.put("fields", fArr)
        }
        if (imageFile != null && imageFile.exists() && imageFile.length() > 0L) {
            val bytes = runCatching { imageFile.readBytes() }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                resp.put("image_b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                resp.put("image_name", if (imageFile.name.endsWith(".png", true)) "screen.png" else "screen.jpg")
            }
        }
        if (data != null) resp.put("data", data)
        sendJson(resp)
    }

    private fun handleCommand(pkt: JSONObject) {
        val reqId = pkt.optString("req_id")
        val cmd = pkt.optString("cmd").lowercase()
        val args = pkt.optJSONObject("args") ?: JSONObject()
        val cl = PilotCore.getCloud(ctx)

        when (cmd) {
            "health" -> {
                val specs = PilotCore.collectDeviceSpecs(ctx)
                val clones = Rejoiner.discoverClones()
                val active = clones.count { it.status == "ACTIVE" }
                val cpuEntry = specs.entries.firstOrNull { it.key.startsWith("CPU") }
                val fields = listOf(
                    Triple("Slots", "**$active / ${clones.size}** ACTIVE", true),
                    Triple("RAM", specs["RAM"] ?: "N/A", true),
                    Triple(cpuEntry?.key ?: "CPU", cpuEntry?.value ?: "N/A", true),
                    Triple("Auto-Rejoin", if (Rejoiner.isRunning()) "🟢 Running" else "🔴 Stopped", true),
                    Triple("Auto-SS (5m)", if (PilotCore.getAutoSsEnabled(ctx)) "🟢 ON" else "⚪ OFF", true),
                    Triple("Version", PilotCore.APP_VERSION, true)
                )
                reply(reqId, true, "🩺 $cl — Fleet Health", specs["Network & Uptime"] ?: "", 0x22C55E, fields)
            }

            "scan" -> {
                val specs = PilotCore.collectDeviceSpecs(ctx)
                val list = PilotCore.scanRbx(ctx)
                val cfg = Rejoiner.loadConfig(ctx)
                val fields = mutableListOf<Triple<String, String, Boolean>>()
                specs.forEach { (k, v) -> fields.add(Triple(k, v, true)) }
                val deltaRep = DeltaKeyWatcher.inspectDeltaKey(ctx)
                fields.add(Triple("Delta Key", if (deltaRep.isHealthy) "✅ Present" else "⚠️ Needed / Missing", true))
                fields.add(Triple("Rejoin Target", cfg.privateServerLinks.ifBlank { cfg.targetPlaceId }.ifBlank { "Auto" }, true))
                fields.add(
                    Triple(
                        "Roblox Accounts (${list.size})",
                        if (list.isEmpty()) "No `com.roblox.clien*` clones found." else PilotCore.fmtAll(list),
                        false
                    )
                )
                val slotsMeta = buildSlotsJson()
                reply(
                    reqId, true,
                    "📊 $cl — Device & Fleet Scan",
                    "Connected to **Bot-Hosting Hub** • `${PilotCore.APP_VERSION}`",
                    0x38BDF8, fields,
                    data = JSONObject().put("slots", slotsMeta)
                )
            }

            "ss" -> {
                val target = args.optString("target").trim()
                val list = PilotCore.scanRbx(ctx, fastCheck = true).sortedBy { it.pkg }
                if (target.isNotEmpty() && !target.equals("all", true)) {
                    val slotNum = Regex("""^(?:slot|clone|roblox|#)?\s*(\d{1,2})$""", RegexOption.IGNORE_CASE)
                        .matchEntire(target)?.groupValues?.get(1)?.toIntOrNull()
                    val q = target.lowercase()
                    val match = list.firstOrNull { it.pkg.equals(q, true) || it.pkg.removePrefix("com.roblox.").equals(q, true) }
                        ?: (if (slotNum != null && slotNum in 1..list.size) list[slotNum - 1] else null)
                        ?: list.firstOrNull { it.user != "Empty" && it.user.equals(q, true) }
                        ?: list.firstOrNull { q.length >= 2 && it.user != "Empty" && it.user.lowercase().contains(q) }
                    if (match != null) {
                        val (img, modeLabel) = PilotCore.captureMaximizedCloneScreenshot(ctx, match.pkg)
                        if (img != null) {
                            reply(
                                reqId, true,
                                "📸 $cl — ${match.user} (${match.pkg.removePrefix("com.roblox.")})",
                                "Capture mode: **$modeLabel**",
                                0x38BDF8, imageFile = img
                            )
                            img.delete()
                        } else {
                            reply(reqId, false, "📸 $cl — Capture Failed", "Could not capture `${match.pkg}` (`$modeLabel`).", 0xEF4444)
                        }
                        return
                    }
                }
                val summary = if (list.isNotEmpty()) PilotCore.fmtAll(list) else "No Roblox slots found."
                val img = PilotCore.captureFullScreen(ctx)
                if (img != null) {
                    reply(reqId, true, "📸 $cl — Full Device Screen", summary, 0x38BDF8, imageFile = img)
                    img.delete()
                } else {
                    reply(reqId, false, "📸 $cl — Capture Failed", summary, 0xEF4444)
                }
            }

            "checkstatus" -> {
                val query = args.optString("account").ifBlank { args.optString("target") }.trim()
                val withScreenshot = args.optBoolean("with_screenshot", false)
                PilotCore.log("[HUB-CHECKSTATUS] query='${query.ifBlank { "ALL" }}' ss=$withScreenshot")
                val list = PilotCore.scanRbx(ctx, fastCheck = true)
                val q = query.lowercase()
                val candidates = linkedMapOf<String, AccInfo>()
                list.filter { it.user != "Empty" && it.user.isNotBlank() }.forEach { candidates[it.pkg] = it }
                Rejoiner.slots.values.sortedBy { it.pkg }.forEach { s ->
                    if (s.username.isNotBlank() && s.username != "Empty" && !candidates.containsKey(s.pkg)) {
                        candidates[s.pkg] = AccInfo(s.pkg, s.username, if (s.status == "LOGGED_OUT") "LOGGED OUT" else "ACTIVE")
                    }
                }
                val all = candidates.values.toList()
                // Live OS process + window check (<60ms) so a closed clone NEVER reports Online / In-Game!
                val liveMap = Rejoiner.readLiveClonePresenceMap(all.map { it.pkg })
                fun describeLiveState(acc: AccInfo, s: CloneSlot?, nowMs: Long): Triple<String, String, Int> {
                    if (acc.status == "LOGGED OUT" || s?.status == "LOGGED_OUT" || s?.status == "REVOKED") {
                        return Triple("🔴", "Logged Out", 0xEF4444)
                    }
                    if (s?.paused == true) {
                        return Triple("⏸️", "Paused", 0xF59E0B)
                    }
                    val (liveRss, hasWin) = liveMap[acc.pkg] ?: (0 to false)
                    val hasFreshPing = s != null && s.lastPingMs > 0L && (nowMs - s.lastPingMs) < 90_000L
                    // Require a REAL window on screen (or fresh Lua ping <90s) — NEVER treat a 513MB closed zombie as Open!
                    val isCloneOpen = (liveRss >= 200 && hasWin) || (liveRss >= 200 && hasFreshPing)
                    if (!isCloneOpen) {
                        if (s != null) {
                            s.memMb = 0
                            s.fps = 0
                            s.pingMs = 0
                            s.reportedOnline = false
                            if (s.status == "ACTIVE") {
                                s.gameState = if (Rejoiner.isRunning()) "Not Open" else "Stopped"
                            }
                        }
                        val label = when {
                            liveRss >= 200 -> "Not Open (Zombie ${liveRss}MB)"
                            Rejoiner.isRunning() -> "Not Open (Closed)"
                            else -> "Not Open (Stopped)"
                        }
                        return Triple("⚫", label, 0xEF4444)
                    }
                    if (s != null) s.memMb = liveRss
                    val isInGame = hasFreshPing || liveRss >= 900 || (s?.reportedOnline == true && liveRss >= 450)
                    return if (isInGame) {
                        Triple("🟢", "In-Game (${liveRss}MB)", 0x22C55E)
                    } else {
                        val gs = s?.gameState?.takeIf {
                            it.isNotBlank() && !it.equals("Ready", true) && !it.equals("Stopped", true) && !it.equals("Closed", true)
                        } ?: "Loading / Home"
                        Triple("🟡", "$gs (${liveRss}MB)", 0xF59E0B)
                    }
                }

                if (q.isEmpty() || q == "all") {
                    if (all.isEmpty()) {
                        reply(reqId, false, "⚠️ No Accounts Found ($cl)", "No logged-in accounts found on **$cl**.", 0xF59E0B)
                        return
                    }
                    val now = System.currentTimeMillis()
                    val slotFields = all.take(12).map { acc ->
                        val s = Rejoiner.slots[acc.pkg]
                        val (icon, liveState, _) = describeLiveState(acc, s, now)
                        val isOpenNow = icon == "🟢" || icon == "🟡"
                        val pingAgo = if (isOpenNow && s != null && s.lastPingMs > 0L) "${(now - s.lastPingMs) / 1000L}s ago" else "No ping"
                        val fpsPing = if (isOpenNow && s != null) "${s.fps} FPS • ${s.pingMs}ms • ${s.memMb}MB" else "0 FPS • 0ms • 0MB"
                        val errInfo = s?.lastKickReason?.takeIf { it.isNotBlank() }?.let { "\nLast: `$it`" } ?: ""
                        Triple(
                            "$icon ${acc.user} (${acc.pkg.removePrefix("com.roblox.")})",
                            "**$liveState** • $fpsPing\nPing: `$pingAgo`$errInfo",
                            true
                        )
                    }
                    val fullImg = if (withScreenshot) PilotCore.captureFullScreen(ctx) else null
                    reply(
                        reqId, true,
                        "📊 Fleet Status — $cl (${all.size} account(s))",
                        if (withScreenshot) "Live full-device screenshot attached." else "Current status — click **📸 Screenshot** below to capture.",
                        0x38BDF8, slotFields, imageFile = fullImg,
                        data = JSONObject().put("slots", buildSlotsJson())
                    )
                    fullImg?.delete()
                    return
                }

                val matches = all.filter {
                    it.user.equals(q, true) || it.pkg.equals(q, true) || it.pkg.endsWith(".$q", true)
                }.ifEmpty {
                    all.filter { it.user.lowercase().contains(q) || it.pkg.lowercase().contains(q) }
                }.ifEmpty {
                    all.filter { PilotCore.similarity(q, it.user.lowercase()) >= 0.40 }
                }

                if (matches.isEmpty()) {
                    reply(reqId, false, "⚠️ Account Not Found", "No matching account for `$query` on **$cl**.", 0xF59E0B)
                    return
                }
                val acc = matches.first()
                val slot = Rejoiner.slots[acc.pkg]
                val now = System.currentTimeMillis()
                val (statusIcon, liveStateText, statusColor) = describeLiveState(acc, slot, now)
                val isOpenNow = statusIcon == "🟢" || statusIcon == "🟡"
                val pingAgo = if (isOpenNow && slot != null && slot.lastPingMs > 0L) "${(now - slot.lastPingMs) / 1000L}s ago" else "N/A"
                val fields = mutableListOf(
                    Triple("Device", "**$cl**", true),
                    Triple("Slot", "`${acc.pkg.removePrefix("com.roblox.")}`", true),
                    Triple("Status", "$statusIcon $liveStateText", true),
                    Triple("Place / Job", "`${slot?.placeId?.ifBlank { "Auto" } ?: "Auto"}` • `${slot?.jobId?.take(10)?.ifBlank { "—" } ?: "—"}`", true),
                    Triple("FPS / Ping / RAM", "`${if (isOpenNow) slot?.fps ?: 0 else 0} FPS` • `${if (isOpenNow) slot?.pingMs ?: 0 else 0}ms` • `${if (isOpenNow) slot?.memMb ?: 0 else 0}MB` ($pingAgo)", true)
                )
                if (!slot?.lastKickReason.isNullOrBlank()) {
                    fields.add(Triple("Last Disconnect", "`${slot?.lastKickReason}`", false))
                }

                if (!withScreenshot) {
                    reply(
                        reqId, true,
                        "📊 Account Status: ${acc.user}",
                        if (isOpenNow) {
                            "Click **📸 Screenshot** below to maximize `${acc.user}`, capture full screen, and restore back to normal."
                        } else {
                            "Clone `${acc.pkg.removePrefix("com.roblox.")}` is **not currently open** on **$cl**."
                        },
                        statusColor,
                        fields,
                        data = JSONObject().put("pkg", acc.pkg).put("user", acc.user).put("paused", slot?.paused ?: false)
                    )
                    return
                }

                val (shotImg, modeLabel) = PilotCore.captureMaximizedCloneScreenshot(ctx, acc.pkg)
                val fallbackImg = shotImg ?: PilotCore.captureNativeRobloxScreenshot(ctx, acc.pkg, acc.user, timeoutMs = 2_800L)
                if (fallbackImg != null) {
                    reply(
                        reqId, true,
                        "📸 Screenshot: ${acc.user}",
                        "Capture mode: **$modeLabel**",
                        0x22C55E, fields, imageFile = fallbackImg,
                        data = JSONObject().put("pkg", acc.pkg).put("user", acc.user).put("paused", slot?.paused ?: false)
                    )
                    fallbackImg.delete()
                } else {
                    reply(
                        reqId, true,
                        "📸 Screenshot: ${acc.user} (No Image)",
                        "Could not capture render (`$modeLabel`).",
                        0xF59E0B, fields,
                        data = JSONObject().put("pkg", acc.pkg).put("user", acc.user).put("paused", slot?.paused ?: false)
                    )
                }
            }

            "rejoin" -> {
                val target = args.optString("target").trim()
                val slotOnly = args.optBoolean("slot_only", false)
                val slotIdxArg = args.optInt("slot_index", 0)
                val cfg = Rejoiner.loadConfig(ctx)
                val isPlaceOrVip = !slotOnly && (
                    target.startsWith("http", true) ||
                        (target.all { it.isDigit() } && target.length >= 5)
                    )
                if ((target.isEmpty() || target.equals("all", true)) && !slotOnly && slotIdxArg <= 0) {
                    if (!cfg.enabled) Rejoiner.saveConfig(ctx, cfg.copy(enabled = true))
                    PilotCore.setRejoinArmedOnDisk(true)
                    if (!Rejoiner.isRunning()) {
                        Rejoiner.start(ctx)
                    } else {
                        Rejoiner.killAllAndStaggeredRejoin(ctx, "Slash /rejoin")
                    }
                    reply(reqId, true, "🔁 Rejoin All Started ($cl)", "Launching all logged-in clones in tiled positions...", 0x38BDF8)
                } else if (isPlaceOrVip) {
                    val updated = if (target.startsWith("http", true)) {
                        cfg.copy(enabled = true, privateServerLinks = target)
                    } else {
                        cfg.copy(enabled = true, targetPlaceId = target, privateServerLinks = "")
                    }
                    PilotCore.setRejoinArmedOnDisk(true)
                    Rejoiner.saveConfig(ctx, updated)
                    if (!Rejoiner.isRunning()) Rejoiner.start(ctx) else Rejoiner.killAllAndStaggeredRejoin(ctx, "Target changed: $target")
                    reply(reqId, true, "🔁 Target Updated & Rejoining ($cl)", "Target: `$target`", 0x22C55E)
                } else {
                    val list = PilotCore.scanRbx(ctx, fastCheck = true).sortedBy { it.pkg }
                    val q = target.lowercase()
                    val parsedSlotNum = Regex("""^(?:slot|clone|roblox|#)?\s*(\d{1,2})$""", RegexOption.IGNORE_CASE)
                        .matchEntire(target)?.groupValues?.get(1)?.toIntOrNull()
                        ?: if (slotIdxArg > 0) slotIdxArg else null

                    val match = list.firstOrNull {
                        q.isNotEmpty() && (it.pkg.equals(q, true) || it.pkg.removePrefix("com.roblox.").equals(q, true))
                    } ?: (if (parsedSlotNum != null && parsedSlotNum in 1..list.size) list[parsedSlotNum - 1] else null)
                        ?: list.firstOrNull { q.isNotEmpty() && it.user != "Empty" && it.user.equals(q, true) }
                        ?: list.firstOrNull { q.length >= 2 && it.user != "Empty" && it.user.lowercase().contains(q) }
                        ?: list.firstOrNull { q.length >= 3 && it.user != "Empty" && PilotCore.similarity(q, it.user.lowercase()) >= 0.55 }

                    if (match == null) {
                        reply(reqId, false, "⚠️ Slot / Account Not Found ($cl)", "No slot or account matching `$target` on **$cl** (no clones were restarted).", 0xF59E0B)
                    } else if (match.user == "Empty" || match.status == "EMPTY") {
                        reply(reqId, false, "⚪ Slot Empty ($cl)", "Slot `${match.pkg.removePrefix("com.roblox.")}` has no logged-in account (other clones untouched).", 0xF59E0B)
                    } else {
                        val lockedOut = match.status == "LOGGED OUT" || Rejoiner.isSlotLockedLoggedOut(ctx, match.pkg)
                        val verifiedLoggedIn = if (lockedOut) Rejoiner.hasLoggedInAccount(ctx, match.pkg, fastCheck = false) else true
                        if (!verifiedLoggedIn) {
                            reply(reqId, false, "🔴 Account Logged Out ($cl)", "**${match.user}** (`${match.pkg.removePrefix("com.roblox.")}`) is logged out — skipped without touching other clones.", 0xEF4444)
                        } else {
                            val slot = Rejoiner.slots.getOrPut(match.pkg) { CloneSlot(match.pkg, username = match.user, status = "ACTIVE") }
                            slot.username = match.user
                            slot.status = "ACTIVE"
                            slot.paused = false
                            slot.launchPending = false
                            slot.launchPendingSinceMs = 0L
                            PilotCore.log("[HUB-REJOIN] Single-slot rejoin ONLY: ${match.user} (${match.pkg.removePrefix("com.roblox.")}) [query='$target']")
                            Rejoiner.queueStaggeredLaunch(
                                ctx,
                                slot,
                                "Slash /rejoin (slot only)",
                                isBatchItem = false,
                                allowWhenStopped = true,
                                skipAccountVerify = true,
                                ignoreGlobalPause = true
                            )
                            val slotPos = list.indexOfFirst { it.pkg == match.pkg } + 1
                            reply(
                                reqId, true,
                                "🔁 Rejoining Slot [$slotPos] — ${match.user} ($cl)",
                                "Restarting **ONLY** `${match.pkg.removePrefix("com.roblox.")}` — all other clones stay untouched.",
                                0x38BDF8
                            )
                        }
                    }
                }
            }

            "autorejoin" -> {
                val prev = Rejoiner.loadConfig(ctx)
                val action = args.optString("action").trim().lowercase()
                if (action == "status") {
                    reply(
                        reqId, true,
                        "🔁 Auto-Rejoin Status ($cl)",
                        "• **Enabled:** `${prev.enabled}` (`Running=${Rejoiner.isRunning()}`, `Paused=${Rejoiner.isPaused()}`)\n" +
                            "• **FPS Opt:** `${prev.fpsOptimization}`\n• **3D Render Off:** `${prev.render3dOff}`\n• **Target:** `${prev.privateServerLinks.ifBlank { prev.targetPlaceId }.ifBlank { "Auto" }}`",
                        if (Rejoiner.isRunning()) 0x22C55E else 0x38BDF8
                    )
                    return
                }
                val enabled = when {
                    action == "on" || action == "start" -> true
                    action == "off" || action == "stop" -> false
                    args.has("enabled") -> args.optBoolean("enabled")
                    else -> prev.enabled
                }
                val fps = if (args.has("fps_opt")) args.optBoolean("fps_opt") else prev.fpsOptimization
                val r3d = if (args.has("render_3d_off")) args.optBoolean("render_3d_off") else prev.render3dOff
                val delta = if (args.has("auto_delta")) args.optBoolean("auto_delta") else prev.autoGetDeltaKey
                val place = args.optString("place_id", "").trim().ifEmpty { prev.targetPlaceId }
                val vip = args.optString("vip_links", "").trim().ifEmpty { prev.privateServerLinks }

                PilotCore.setExplicitlyStopped(ctx, !enabled)
                PilotCore.setRejoinArmedOnDisk(enabled)
                Rejoiner.saveConfig(ctx, prev.copy(
                    enabled = enabled,
                    fpsOptimization = fps,
                    render3dOff = r3d,
                    autoGetDeltaKey = delta,
                    targetPlaceId = place,
                    privateServerLinks = vip
                ))
                if (enabled) {
                    if (!Rejoiner.isRunning()) Rejoiner.start(ctx)
                } else {
                    Rejoiner.stop()
                    Rejoiner.killAllRobloxInstances()
                }
                reply(
                    reqId, true,
                    "🔁 Auto-Rejoin ${if (enabled) "ON" else "OFF"} ($cl)",
                    "• **FPS Opt:** `$fps`\n• **3D Render Off:** `$r3d`\n• **Auto Delta Alert:** `$delta`\n• **Target:** `${vip.ifBlank { place }.ifBlank { "Auto" }}`",
                    if (enabled) 0x22C55E else 0xF59E0B
                )
            }

            "pause", "resume" -> {
                val isPause = cmd == "pause"
                val account = args.optString("account").ifBlank { args.optString("target") }.trim()
                if (account.equals("all", true) || account.isEmpty()) {
                    Rejoiner.setPaused(isPause)
                    reply(reqId, true, if (isPause) "⏸️ Paused ($cl)" else "▶️ Resumed ($cl)", "Global Auto-Rejoiner ${if (isPause) "paused" else "resumed"}.", if (isPause) 0xF59E0B else 0x22C55E)
                } else {
                    val slot = Rejoiner.setSlotPaused(ctx, account, paused = isPause)
                    if (slot != null) {
                        reply(reqId, true, if (isPause) "⏸️ Slot Paused ($cl)" else "▶️ Slot Resumed ($cl)", "**${slot.username.ifBlank { slot.pkg }}** is now **${if (isPause) "PAUSED" else "ACTIVE"}**.", if (isPause) 0xF59E0B else 0x22C55E)
                    } else {
                        reply(reqId, false, "⚠️ Slot Not Found ($cl)", "No slot matching `$account`.", 0xF59E0B)
                    }
                }
            }

            "arrange" -> {
                val n = PilotCore.arrange2x2(ctx)
                reply(reqId, true, "🪟 Clone Positions Fixed ($cl)", "Arranged **$n** logged-in clone(s) on screen.", 0x22C55E)
            }

            "killall" -> {
                val count = Rejoiner.killAllRobloxInstances()
                reply(reqId, true, "🛑 Force-Stopped ($cl)", "Stopped **$count** Roblox clone(s).", 0xEF4444)
            }

            "logs" -> {
                val dump = PilotCore.getLogs().takeLast(30).joinToString("\n").ifBlank { "No logs yet." }
                reply(reqId, true, "📜 Live Logs ($cl)", "```\n${dump.take(1850)}\n```", 0x38BDF8)
            }

            "deltalink" -> {
                DeltaKeyWatcher.clearKeyTimer(ctx)
                reply(reqId, true, "🔗 Fetching Delta Link ($cl)", "Grabbing a fresh Delta key link and sending it to Discord...", 0x38BDF8)
                DeltaKeyWatcher.fetchDeltaLinkAndNotify(ctx)
            }

            "redo_deltalink" -> {
                reply(
                    reqId, true,
                    "🔄 Redoing Delta Key Link ($cl)",
                    "Killed all Roblox clones, paused Auto-Rejoiner, and launching **1 fresh clone** to grab a brand-new Delta key link...",
                    0xF59E0B
                )
                DeltaKeyWatcher.redoFreshDeltaLink(ctx)
            }

            "activate_delta_key", "setkey" -> {
                val keyVal = args.optString("key").trim()
                val (ok, msg) = DeltaKeyWatcher.activateDeltaKeyAndRestartClones(ctx, keyVal)
                reply(reqId, ok, if (ok) "✅ Delta Key Activated ($cl)" else "❌ Delta Key Failed ($cl)", msg)
            }

            "check_delta" -> {
                val rep = DeltaKeyWatcher.inspectDeltaKey(ctx)
                reply(reqId, rep.isHealthy, "${rep.title} ($cl)", "${rep.summary}\n\n${rep.details}", if (rep.isHealthy) 0x22C55E else 0xF59E0B)
            }

            "check_nousigi" -> {
                val rep = DeltaKeyWatcher.inspectNousigiKey(ctx)
                reply(reqId, rep.isHealthy, "${rep.title} ($cl)", "${rep.summary}\n\n${rep.details}", if (rep.isHealthy) 0x22C55E else 0xF59E0B)
            }

            "change_nousigi_key" -> {
                val keyVal = args.optString("key").trim()
                val (ok, msg) = DeltaKeyWatcher.updateNousigiKeyEverywhere(ctx, keyVal)
                reply(reqId, ok, if (ok) "✅ Nousigi Key Updated ($cl)" else "❌ Update Failed ($cl)", msg)
            }

            "install_gofile_apks" -> {
                val filesArr = args.optJSONArray("files") ?: JSONArray()
                val token = args.optString("token").trim()
                val ua = args.optString("ua").trim()
                val (ok, msg) = GoFileInstaller.startBatch(ctx, filesArr, token, ua)
                reply(
                    reqId, ok,
                    if (ok) "⬇️ GoFile Download & Install ($cl)" else "⚠️ GoFile Installer Busy ($cl)",
                    msg,
                    if (ok) 0x38BDF8 else 0xF59E0B
                )
            }

            "gofile_install_status" -> {
                val st = GoFileInstaller.formatStatus()
                val busy = GoFileInstaller.isRunning()
                reply(
                    reqId, true,
                    "${if (busy) "⏳" else "📦"} GoFile Install Status ($cl)",
                    st,
                    if (busy) 0x38BDF8 else 0x22C55E
                )
            }

            "gofile_browse" -> {
                val cid = args.optString("content_id").trim()
                val fbId = args.optString("fallback_id").trim()
                val pw = args.optString("password").trim()
                val (ok, dataObj) = GoFileInstaller.browseContents(cid, fbId, pw)
                reply(
                    reqId, ok,
                    if (ok) "GoFile Browse OK" else "GoFile Browse Failed",
                    if (ok) "OK" else dataObj.optString("error", "Unknown GoFile error"),
                    if (ok) 0x22C55E else 0xEF4444,
                    data = dataObj
                )
            }

            "nousigi_state" -> {
                val list = PilotCore.scanRbx(ctx).filter { it.user != "Empty" }
                val targetUser = args.optString("account").trim().ifBlank { list.firstOrNull()?.user.orEmpty() }
                if (targetUser.isEmpty()) {
                    reply(reqId, false, "🎛️ Nousigi Config ($cl)", "No logged-in accounts found on **$cl**.", 0xF59E0B)
                    return
                }
                val match = list.firstOrNull { it.user.equals(targetUser, true) }
                    ?: list.firstOrNull { it.user.contains(targetUser, true) }
                val resolvedUser = match?.user ?: targetUser
                val reqPath = args.optString("file_path").trim()
                val cfgPath = if (reqPath.isNotEmpty()) reqPath else NousigiConfigManager.ensureDefaultConfig(ctx, resolvedUser)
                val files = NousigiConfigManager.findAllUserJsonFiles(resolvedUser)
                val settings = NousigiConfigManager.readSettings(cfgPath)

                val sArr = JSONArray()
                settings.forEach { entry ->
                    sArr.put(
                        JSONObject()
                            .put("key", entry.key)
                            .put("category", entry.category)
                            .put("type", entry.type)
                            .put("value", entry.valueStr)
                    )
                }
                val fArr = JSONArray()
                files.forEach { uf ->
                    fArr.put(JSONObject().put("name", uf.displayName).put("path", uf.fullPath))
                }
                val accArr = JSONArray()
                list.forEach { a -> accArr.put(a.user) }

                reply(
                    reqId, true,
                    "🎛️ Nousigi Config: $resolvedUser ($cl)",
                    "File: `${cfgPath.substringAfterLast("/")}` • **${settings.size}** setting(s)",
                    0xA855F7,
                    data = JSONObject()
                        .put("user", resolvedUser)
                        .put("file_path", cfgPath)
                        .put("settings", sArr)
                        .put("files", fArr)
                        .put("accounts", accArr)
                )
            }

            "nousigi_toggle" -> {
                val targetUser = args.optString("account").ifBlank { args.optString("user") }.trim()
                val settingKey = args.optString("setting_key").ifBlank { args.optString("key") }.trim()
                val reqPath = args.optString("file_path").trim()
                val cfgPath = reqPath.ifBlank { NousigiConfigManager.ensureDefaultConfig(ctx, targetUser) }
                NousigiConfigManager.toggleBooleanSetting(ctx, cfgPath, settingKey)
                handleCommand(JSONObject(pkt.toString()).put("cmd", "nousigi_state"))
            }

            "nousigi_set" -> {
                val targetUser = args.optString("account").ifBlank { args.optString("user") }.trim()
                val settingKey = args.optString("setting_key").ifBlank { args.optString("key") }.trim()
                val newVal = args.optString("value", "")
                val reqPath = args.optString("file_path").trim()
                val cfgPath = reqPath.ifBlank { NousigiConfigManager.ensureDefaultConfig(ctx, targetUser) }
                val (ok, msg) = NousigiConfigManager.updateSettingValue(ctx, cfgPath, settingKey, newVal)
                if (!ok) {
                    reply(reqId, false, "❌ Invalid Setting Value", msg)
                } else {
                    handleCommand(JSONObject(pkt.toString()).put("cmd", "nousigi_state"))
                }
            }

            "login" -> {
                val slotArg = args.optString("slot").trim()
                val user = args.optString("username").trim()
                val pass = args.optString("password", "")
                val backup = args.optString("backup_code", "").trim()
                val clones = Rejoiner.discoverClones()
                val pkg = clones.firstOrNull {
                    it.pkg.equals(slotArg, true) || it.pkg.endsWith(".$slotArg", true)
                }?.pkg ?: clones.firstOrNull()?.pkg.orEmpty()
                if (pkg.isEmpty()) {
                    reply(reqId, false, "❌ No Clone Slot", "No Roblox clone matching `$slotArg` found on **$cl**.")
                    return
                }
                val res = RobloxAutoLogin.performLogin(
                    ctx, pkg, user, pass.toCharArray(), backup,
                    onCaptchaAlert = {
                        sendEvent("alert", "🧩 CAPTCHA Detected ($cl)", "Solve the puzzle on `$pkg` within 90s — Pilot will complete 2FA automatically!", 0xF59E0B)
                    }
                )
                PilotCore.scanRbx(ctx)
                reply(reqId, res.success, if (res.success) "✅ Login Complete ($cl)" else "❌ Login Failed ($cl)", res.message)
            }

            "wipe" -> {
                val isDelete = args.optBoolean("delete", false)
                val target = args.optString("target").trim()
                val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
                if (target.equals("all", true)) {
                    list.forEach { PilotCore.wipe(ctx, it.pkg, isDelete) }
                    reply(reqId, true, if (isDelete) "🗑️ Deleted All ($cl)" else "🚪 Logged Out All ($cl)", "Processed **${list.size}** slot(s).", 0xEF4444)
                } else {
                    val match = list.firstOrNull {
                        it.user.equals(target, true) || it.pkg.equals(target, true) || it.pkg.endsWith(".$target", true)
                    }
                    if (match != null) {
                        PilotCore.wipe(ctx, match.pkg, isDelete)
                        reply(reqId, true, if (isDelete) "🗑️ Deleted ($cl)" else "🚪 Logged Out ($cl)", "Wiped **${match.user}** (`${match.pkg}`).")
                    } else {
                        reply(reqId, false, "⚠️ Slot Not Found ($cl)", "No slot matching `$target`.")
                    }
                }
            }

            "xfer_pack" -> {
                val account = args.optString("account").ifBlank { args.optString("target") }.trim()
                val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
                val match = list.firstOrNull { it.user.equals(account, true) || it.pkg.equals(account, true) || it.pkg.endsWith(".$account", true) }
                if (match == null) {
                    reply(reqId, false, "⚠️ Account Not Found", "No slot matching `$account` on **$cl**.")
                    return
                }
                val (bundle, fileCount) = PilotCore.packAccountBundle(ctx, match.pkg, match.user)
                if (bundle == null || !bundle.exists()) {
                    reply(reqId, false, "❌ Pack Failed", "Failed to package **${match.user}** on **$cl**.")
                    return
                }
                val bytes = runCatching { bundle.readBytes() }.getOrNull()
                bundle.delete()
                if (bytes == null || bytes.isEmpty()) {
                    reply(reqId, false, "❌ Pack Read Failed", "Bundle file was empty.")
                    return
                }
                PilotCore.wipe(ctx, match.pkg, true)
                reply(
                    reqId, true, "Packed ${match.user}", "",
                    data = JSONObject()
                        .put("user", match.user)
                        .put("src_pkg", match.pkg)
                        .put("file_count", fileCount)
                        .put("bundle_b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                )
            }

            "xfer_unpack" -> {
                val user = args.optString("user").ifBlank { "Account" }.trim()
                val dstSlot = args.optString("dst_slot").ifBlank { args.optString("target") }.trim()
                val b64 = args.optString("bundle_b64")
                val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
                val targetPkg = list.firstOrNull {
                    it.pkg.equals(dstSlot, true) || it.pkg.endsWith(".$dstSlot", true)
                }?.pkg ?: list.firstOrNull { it.user == "Empty" }?.pkg ?: list.firstOrNull()?.pkg.orEmpty()
                if (targetPkg.isEmpty() || b64.isBlank()) {
                    reply(reqId, false, "❌ Restore Failed", "No destination slot found on **$cl**.")
                    return
                }
                val tmp = File(ctx.cacheDir, "hub_xfer_${System.nanoTime()}.tar.gz")
                tmp.writeBytes(Base64.decode(b64, Base64.DEFAULT))
                val (ok, cnt) = PilotCore.restoreAccountBundle(ctx, targetPkg, user, tmp)
                reply(reqId, ok, if (ok) "✅ Account Moved to $cl" else "❌ Move Failed", if (ok) "Restored **$user** into `$targetPkg` (`$cnt` config file(s))." else "Target slot `$targetPkg` not found.")
            }

            "rename" -> {
                val newName = args.optString("new_name").trim()
                if (newName.isNotEmpty()) {
                    PilotCore.setCloudName(ctx, newName)
                    PilotCore.log("[RENAME] $cl -> $newName")
                    PilotCore.onHandlerIdentityChanged?.invoke()
                    ensureConnected(forceReconnect = true)
                    reply(reqId, true, "✅ Device Renamed", "Renamed **$cl** → **$newName**.")
                } else {
                    reply(reqId, false, "⚠️ Invalid Name", "Provide a new device name.")
                }
            }

            "reboot" -> {
                reply(reqId, true, "🔄 Rebooting ($cl)", "Rebooting device now...", 0xEF4444)
                workerExec.execute {
                    runCatching { Thread.sleep(900L) }
                    SuShell.exec("reboot")
                }
            }

            "pupdate" -> {
                val apkUrl = args.optString("apk_url").ifBlank { args.optString("url") }.trim()
                if (apkUrl.isNotEmpty() && !apkUrl.startsWith(AppUpdater.GITHUB_LATEST_APK, ignoreCase = true)) {
                    PilotCore.saveUpdateUrl(ctx, apkUrl)
                } else if (PilotCore.getUpdateUrl(ctx).isNotEmpty()) {
                    // Blank or built-in GitHub latest URL -> clear any stale saved Drive link
                    PilotCore.saveUpdateUrl(ctx, "")
                }
                val msg = AppUpdater.checkAndInstall(ctx, force = true)
                val ok = msg.contains("Staged", true) || msg.contains("Installing", true) || msg.contains("Already up to date", true)
                reply(reqId, ok, "🔄 OTA Update ($cl)", msg, if (ok) 0x22C55E else 0xF59E0B)
            }

            "sync_code" -> {
                val code = PilotCore.makeCode(ctx, autoRoot = true)
                reply(reqId, true, "📋 Tae ni Tmaryz Sync Code ($cl)", "Includes **Bot-Hosting Hub + Role IDs + Webhook + Auto-Rejoin** (won't overwrite Device Name):\n```\n$code\n```", 0x38BDF8)
            }

            "get_config" -> {
                val cfg = Rejoiner.loadConfig(ctx)
                val acctObj = JSONObject()
                cfg.accountTargets.forEach { (k, v) -> acctObj.put(k, v) }
                val slotsArr = JSONArray()
                Rejoiner.discoverClones().sortedBy { it.pkg }.forEach { s ->
                    slotsArr.put(
                        JSONObject()
                            .put("pkg", s.pkg)
                            .put("short_pkg", s.pkg.removePrefix("com.roblox."))
                            .put("user", s.username)
                            .put("status", s.status)
                            .put("place_id", s.placeId)
                            .put("assigned_target", Rejoiner.resolveTargetForSlot(cfg, s))
                    )
                }
                val gameName = Rejoiner.FAMOUS_GAMES.firstOrNull { it.placeId == cfg.targetPlaceId && it.placeId.isNotEmpty() }?.name
                    ?: if (cfg.targetPlaceId.isBlank()) "Auto (Last Place ID)" else "Custom (${cfg.targetPlaceId})"
                val acctLines = if (cfg.accountTargets.isEmpty()) "_None (all accounts use Default Game)_"
                else cfg.accountTargets.entries.joinToString("\n") { (k, v) ->
                    val gLabel = Rejoiner.FAMOUS_GAMES.firstOrNull { it.placeId == v }?.name ?: v
                    "• `$k` → **$gLabel** (`$v`)"
                }
                val desc = buildString {
                    append("**Default Game:** `$gameName` (`${cfg.targetPlaceId.ifBlank { "Auto" }}`)\n")
                    append("**VIP Links:** ${if (cfg.privateServerLinks.isBlank()) "`None`" else "`${cfg.privateServerLinks.take(90)}`"}\n")
                    append("**Auto-Rejoin:** `${if (cfg.enabled) "ON" else "OFF"}` (`Running=${Rejoiner.isRunning()}`, `Paused=${Rejoiner.isPaused()}`)\n")
                    append("**Anti-AFK (20m Protection):** `${if (cfg.antiAfk) "ON" else "OFF"}`\n")
                    append("**FPS Boost:** `${if (cfg.fpsOptimization) "ON" else "OFF"}`  •  **3D Render Off:** `${if (cfg.render3dOff) "ON" else "OFF"}`\n")
                    append("**Delta Key Alert:** `${if (cfg.autoGetDeltaKey) "ON" else "OFF"}`  •  **5m Auto-SS:** `${if (PilotCore.getAutoSsEnabled(ctx)) "ON" else "OFF"}`\n")
                    append("**Startup Grace:** `${cfg.startupGraceSec}s`  •  **Ping Timeout:** `${cfg.pingTimeoutSec}s`\n")
                    append("**Nousigi Key Path:** `${cfg.nousigiKeyPath.ifBlank { "Auto-detect" }}`\n\n")
                    append("**Per-Account Places:**\n$acctLines")
                }
                reply(
                    reqId, true, "⚙️ Configuration ($cl)", desc, 0x38BDF8,
                    data = JSONObject()
                        .put("device", cl)
                        .put("enabled", cfg.enabled)
                        .put("running", Rejoiner.isRunning())
                        .put("paused", Rejoiner.isPaused())
                        .put("target_place_id", cfg.targetPlaceId)
                        .put("private_server_links", cfg.privateServerLinks)
                        .put("account_targets", acctObj)
                        .put("fps_opt", cfg.fpsOptimization)
                        .put("render_3d_off", cfg.render3dOff)
                        .put("anti_afk", cfg.antiAfk)
                        .put("auto_delta", cfg.autoGetDeltaKey)
                        .put("auto_ss_5m", PilotCore.getAutoSsEnabled(ctx))
                        .put("startup_grace_sec", cfg.startupGraceSec)
                        .put("ping_timeout_sec", cfg.pingTimeoutSec)
                        .put("nousigi_key_path", cfg.nousigiKeyPath)
                        .put("slots", slotsArr)
                )
            }

            "set_config" -> {
                val cur = Rejoiner.loadConfig(ctx)
                val nextTargets = LinkedHashMap(cur.accountTargets)

                if (args.optBoolean("clear_all_account_targets", false)) {
                    nextTargets.clear()
                }
                val clearAcct = args.optString("clear_account_target", "").trim().lowercase()
                if (clearAcct.isNotEmpty()) {
                    nextTargets.remove(clearAcct)
                    nextTargets.remove("com.roblox.$clearAcct")
                }
                val setAcctObj = args.optJSONObject("set_account_target")
                if (setAcctObj != null) {
                    val acctKey = setAcctObj.optString("account", "").trim().lowercase()
                    val acctValRaw = setAcctObj.optString("target", "").trim()
                    if (acctKey.isNotEmpty()) {
                        if (acctValRaw.isEmpty() || acctValRaw.equals("clear", true) || acctValRaw.equals("default", true) || acctValRaw.equals("none", true)) {
                            nextTargets.remove(acctKey)
                        } else {
                            nextTargets[acctKey] = Rejoiner.resolveGameOrTarget(acctValRaw)
                        }
                    }
                }
                val bulkTargets = args.optJSONObject("account_targets")
                if (bulkTargets != null) {
                    val keys = bulkTargets.keys()
                    while (keys.hasNext()) {
                        val k = keys.next().trim().lowercase()
                        val v = bulkTargets.optString(k, "").trim()
                        if (k.isNotEmpty()) {
                            if (v.isEmpty() || v.equals("clear", true)) nextTargets.remove(k)
                            else nextTargets[k] = Rejoiner.resolveGameOrTarget(v)
                        }
                    }
                }

                val nextPlace = if (args.has("target_place_id")) {
                    Rejoiner.resolveGameOrTarget(args.optString("target_place_id", "").trim())
                } else cur.targetPlaceId
                val nextVip = if (args.has("private_server_links")) {
                    val raw = args.optString("private_server_links", "").trim()
                    if (raw.equals("clear", true) || raw.equals("none", true)) "" else raw
                } else cur.privateServerLinks
                val nextEnabled = if (args.has("enabled")) args.optBoolean("enabled") else cur.enabled
                val nextFps = if (args.has("fps_opt")) args.optBoolean("fps_opt") else cur.fpsOptimization
                val next3d = if (args.has("render_3d_off")) args.optBoolean("render_3d_off") else cur.render3dOff
                val nextAfk = if (args.has("anti_afk")) args.optBoolean("anti_afk") else cur.antiAfk
                val nextDelta = if (args.has("auto_delta")) args.optBoolean("auto_delta") else cur.autoGetDeltaKey
                val nextGrace = if (args.has("startup_grace_sec")) args.optInt("startup_grace_sec", cur.startupGraceSec).coerceIn(60, 360) else cur.startupGraceSec
                val nextPing = if (args.has("ping_timeout_sec")) args.optInt("ping_timeout_sec", cur.pingTimeoutSec).coerceIn(120, 360) else cur.pingTimeoutSec
                val nextKeyPath = if (args.has("nousigi_key_path")) {
                    val raw = args.optString("nousigi_key_path", "").trim()
                    if (raw.equals("clear", true) || raw.equals("auto", true)) "" else raw
                } else cur.nousigiKeyPath

                if (args.has("auto_ss_5m")) {
                    PilotCore.saveAutoSsEnabled(ctx, args.optBoolean("auto_ss_5m"))
                }

                val updated = cur.copy(
                    enabled = nextEnabled,
                    targetPlaceId = nextPlace,
                    privateServerLinks = nextVip,
                    accountTargets = nextTargets,
                    fpsOptimization = nextFps,
                    render3dOff = next3d,
                    antiAfk = nextAfk,
                    autoGetDeltaKey = nextDelta,
                    startupGraceSec = nextGrace,
                    pingTimeoutSec = nextPing,
                    nousigiKeyPath = nextKeyPath
                )
                Rejoiner.saveConfig(ctx, updated)
                if (args.has("enabled")) {
                    PilotCore.setExplicitlyStopped(ctx, !nextEnabled)
                    PilotCore.setRejoinArmedOnDisk(nextEnabled)
                    if (nextEnabled) {
                        if (!Rejoiner.isRunning()) Rejoiner.start(ctx)
                    } else {
                        Rejoiner.stop()
                        Rejoiner.killAllRobloxInstances()
                    }
                }
                if (args.optBoolean("rejoin_now", false)) {
                    PilotCore.setExplicitlyStopped(ctx, false)
                    PilotCore.setRejoinArmedOnDisk(true)
                    if (!updated.enabled) Rejoiner.saveConfig(ctx, updated.copy(enabled = true))
                    if (!Rejoiner.isRunning()) Rejoiner.start(ctx)
                    else Rejoiner.killAllAndStaggeredRejoin(ctx, "Discord /configure Apply & Rejoin")
                }
                PilotCore.onSlotsChanged?.invoke()
                // Return fresh full config snapshot so Discord /configure UI updates immediately
                handleCommand(JSONObject(pkt.toString()).put("cmd", "get_config"))
            }

            "nousigi_list" -> {
                val res = NousigiConfigHelper.listConfigs(ctx)
                val count = res.optJSONArray("files")?.length() ?: 0
                reply(reqId, true, "🧩 Nousigi Configs ($cl)", "Found **$count** config file(s).", 0x38BDF8, data = res)
            }

            "nousigi_read" -> {
                val acct = args.optString("account").trim()
                val fname = args.optString("filename").trim()
                val game = args.optString("game").trim()
                val (ok, dataObj) = NousigiConfigHelper.readConfig(ctx, acct, fname, game)
                if (ok) {
                    reply(reqId, true, "🧩 Nousigi Read ($cl)", "Loaded `${dataObj.optString("filename")}`.", 0x22C55E, data = dataObj)
                } else {
                    reply(reqId, false, "❌ Nousigi Read Failed ($cl)", dataObj.optString("error", "Read failed"), 0xEF4444, data = dataObj)
                }
            }

            "nousigi_patch" -> {
                val acct = args.optString("account").trim()
                val fname = args.optString("filename").trim()
                val game = args.optString("game").trim()
                val allAccts = args.optBoolean("target_all_accounts", false)
                val pathArr = args.optJSONArray("section_path")
                val secPath = mutableListOf<String>()
                if (pathArr != null) {
                    for (i in 0 until pathArr.length()) {
                        val seg = pathArr.optString(i).trim()
                        if (seg.isNotEmpty()) secPath.add(seg)
                    }
                }
                val updatesObj = args.optJSONObject("updates") ?: run {
                    val raw = args.optString("updates_json").trim()
                    if (raw.isNotEmpty()) runCatching { JSONObject(raw) }.getOrNull() else null
                }
                if (updatesObj == null) {
                    reply(reqId, false, "❌ Invalid Nousigi Patch", "No valid `updates` JSON provided.", 0xEF4444)
                    return
                }
                val (ok, dataObj) = NousigiConfigHelper.patchConfig(ctx, acct, fname, game, secPath, updatesObj, allAccts)
                if (ok) {
                    reply(reqId, true, "✅ Nousigi Updated ($cl)", "Updated **${dataObj.optInt("count")}** config file(s).", 0x22C55E, data = dataObj)
                } else {
                    reply(reqId, false, "❌ Nousigi Patch Failed ($cl)", dataObj.optString("error", "Patch failed"), 0xEF4444, data = dataObj)
                }
            }

            "nousigi_import" -> {
                val acct = args.optString("account").trim()
                val fname = args.optString("filename").trim()
                val game = args.optString("game").trim()
                val mode = args.optString("mode", "exact").trim()
                val preserveWh = args.optBoolean("preserve_webhook", true)
                val preserveParty = args.optBoolean("preserve_party", false)
                val allAccts = args.optBoolean("target_all_accounts", false)
                val cfgObj = args.optJSONObject("config") ?: run {
                    val raw = args.optString("config_json").trim()
                    if (raw.isNotEmpty()) runCatching { JSONObject(raw) }.getOrNull() else null
                }
                if (cfgObj == null) {
                    reply(reqId, false, "❌ Invalid Nousigi Config", "Could not parse imported JSON config.", 0xEF4444)
                    return
                }
                val (ok, dataObj) = NousigiConfigHelper.importConfig(
                    ctx, acct, fname, game, cfgObj, mode, preserveWh, preserveParty, allAccts
                )
                if (ok) {
                    reply(
                        reqId, true,
                        "✅ Nousigi Config Imported ($cl)",
                        "Applied (${dataObj.optString("mode")}) to **${dataObj.optInt("count")}** file(s).",
                        0x22C55E,
                        data = dataObj
                    )
                } else {
                    reply(reqId, false, "❌ Nousigi Import Failed ($cl)", dataObj.optString("error", "Import failed"), 0xEF4444, data = dataObj)
                }
            }

            else -> reply(reqId, false, "⚠️ Unknown Command", "Unsupported command `$cmd` on **$cl**.")
        }
    }
}
