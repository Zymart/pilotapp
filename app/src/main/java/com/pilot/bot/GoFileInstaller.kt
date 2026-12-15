package com.pilot.bot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

data class GoFileItem(
    val name: String,
    val url: String,
    val sizeBytes: Long = 0L
)

/**
 * Streams selected GoFile APKs/files onto the UGPhone and installs every `.apk` IN-PLACE
 * (NEVER calls `pm uninstall`, keeping all Roblox clone sessions & accounts 100% intact!).
 */
object GoFileInstaller {
    private val running = AtomicBoolean(false)
    @Volatile private var totalCount: Int = 0
    @Volatile private var doneCount: Int = 0
    @Volatile private var currentStage: String = "Idle"
    @Volatile private var startedAtMs: Long = 0L
    @Volatile private var finishedAtMs: Long = 0L
    private val installedNames = CopyOnWriteArrayList<String>()
    private val failedItems = CopyOnWriteArrayList<String>()

    private const val GOFILE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val GOFILE_LANG = "en-US"
    @Volatile private var cachedGuestToken: String = ""
    @Volatile private var cachedGuestTokenMs: Long = 0L
    @Volatile private var cachedWtMode: Pair<String, String>? = null

    private fun sha256Hex(s: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun calcDynamicWt(token: String, salt: String): String {
        val slot = (System.currentTimeMillis() / 1000L) / 14400L
        return sha256Hex("$GOFILE_UA::$GOFILE_LANG::$token::$slot::$salt")
    }

    private fun getOrFetchGuestToken(forceNew: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!forceNew && cachedGuestToken.isNotBlank() && (now - cachedGuestTokenMs) < 14_400_000L) {
            return cachedGuestToken
        }
        val attempts = listOf("POST" to "https://api.gofile.io/accounts", "GET" to "https://api.gofile.io/createAccount")
        var lastErr = "no response"
        for ((method, urlStr) in attempts) {
            val res = runCatching {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("User-Agent", GOFILE_UA)
                    setRequestProperty("Origin", "https://gofile.io")
                    setRequestProperty("Referer", "https://gofile.io/")
                    setRequestProperty("Accept", "application/json, */*")
                    if (method == "POST") {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
                    }
                }
                val code = conn.responseCode
                val body = runCatching {
                    (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                }.getOrDefault("")
                conn.disconnect()
                val obj = runCatching { JSONObject(body) }.getOrNull()
                if (obj?.optString("status") == "ok") {
                    val tok = obj.optJSONObject("data")?.optString("token").orEmpty().trim()
                    if (tok.isNotBlank()) {
                        cachedGuestToken = tok
                        cachedGuestTokenMs = System.currentTimeMillis()
                        return@runCatching tok
                    }
                }
                lastErr = "HTTP $code ${obj?.optString("status").orEmpty().ifBlank { body.take(60) }}"
                ""
            }.getOrElse {
                lastErr = "${it.javaClass.simpleName}: ${it.message.orEmpty()}"
                ""
            }
            if (res.isNotBlank()) return res
        }
        if (cachedGuestToken.isNotBlank()) return cachedGuestToken
        throw RuntimeException("GoFile guest token failed ($lastErr)")
    }

    private fun collectFastWtCandidates(token: String): List<Pair<Pair<String, String>, String>> {
        val modes = LinkedHashSet<Pair<String, String>>()
        cachedWtMode?.let { modes.add(it) }
        // Try static GoFile wt FIRST (1 instant HTTP call!), then the 4 known dynamic salts — ZERO JS downloads!
        modes.add("static" to "4fd6sg89d7s6")
        listOf("5d4f7g8sd45fsd", "9844d94d963d30", "12af056dacea0b", "gf2026x").forEach { modes.add("dyn" to it) }
        return modes.map { m ->
            val wtVal = if (m.first == "dyn") calcDynamicWt(token, m.second) else m.second
            m to wtVal
        }
    }

    private fun collectFallbackJsWtCandidates(token: String, alreadyTried: Set<Pair<String, String>>): List<Pair<Pair<String, String>, String>> {
        val modes = LinkedHashSet<Pair<String, String>>()
        for (jsUrl in listOf("https://gofile.io/dist/js/config.js", "https://gofile.io/dist/js/wt.obf.js")) {
            runCatching {
                val conn = (URL(jsUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    setRequestProperty("User-Agent", GOFILE_UA)
                }
                if (conn.responseCode == 200) {
                    val txt = conn.inputStream.bufferedReader().readText()
                    Regex("""wt["']?\s*[:=]\s*["']([A-Za-z0-9_-]{6,32})["']""").find(txt)?.groupValues?.get(1)?.let {
                        modes.add("static" to it)
                    }
                    Regex("""["']([0-9a-f]{12,16})["']""").findAll(txt).take(3).forEach { m ->
                        modes.add("dyn" to m.groupValues[1])
                    }
                }
                conn.disconnect()
            }
        }
        return modes.filter { it !in alreadyTried }.map { m ->
            val wtVal = if (m.first == "dyn") calcDynamicWt(token, m.second) else m.second
            m to wtVal
        }
    }

    /**
     * Fetches GoFile folder/file contents directly from this UGPhone's network (~0.5-1.5s!).
     */
    fun browseContents(contentId: String, fallbackId: String = "", password: String = ""): Pair<Boolean, JSONObject> {
        val tStart = System.currentTimeMillis()
        val cids = listOf(contentId.trim(), fallbackId.trim()).filter { it.isNotEmpty() }.distinct()
        if (cids.isEmpty()) return false to JSONObject().put("error", "Invalid GoFile content ID")
        val token = try {
            getOrFetchGuestToken(forceNew = false)
        } catch (t: Throwable) {
            return false to JSONObject().put("error", t.message ?: t.javaClass.simpleName)
        }
        val pwParam = if (password.trim().isNotEmpty()) "&password=${URLEncoder.encode(sha256Hex(password.trim()), "UTF-8")}" else ""
        val fastCandidates = collectFastWtCandidates(token)
        val tried = HashSet<Pair<String, String>>()
        var lastErr = "GoFile browse failed"

        fun tryList(list: List<Pair<Pair<String, String>, String>>): Pair<Boolean, JSONObject>? {
            for (cid in cids) {
                for ((modeKey, wtVal) in list) {
                    tried.add(modeKey)
                    val urlStr = "https://api.gofile.io/contents/$cid?cache=true&contentFilter=&page=1&pageSize=1000&sortField=name&sortDirection=1$pwParam"
                    val pair: Pair<Int, String> = try {
                        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 6_000
                            readTimeout = 8_000
                            setRequestProperty("User-Agent", GOFILE_UA)
                            setRequestProperty("Accept", "*/*")
                            setRequestProperty("Accept-Language", "$GOFILE_LANG,en;q=0.5")
                            setRequestProperty("Authorization", "Bearer $token")
                            setRequestProperty("X-Website-Token", wtVal)
                            setRequestProperty("X-BL", GOFILE_LANG)
                            setRequestProperty("Origin", "https://gofile.io")
                            setRequestProperty("Referer", "https://gofile.io/")
                        }
                        val code = conn.responseCode
                        val body = runCatching {
                            (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
                        }.getOrDefault("")
                        conn.disconnect()
                        code to body
                    } catch (t: Throwable) {
                        lastErr = "${t.javaClass.simpleName}: ${t.message.orEmpty()}"
                        continue
                    }
                    val obj = runCatching { JSONObject(pair.second) }.getOrNull()
                    val status = obj?.optString("status").orEmpty()
                    val dataObj = obj?.optJSONObject("data")
                    if (status == "ok" && dataObj != null) {
                        cachedWtMode = modeKey
                        val out = JSONObject()
                            .put("payload", dataObj)
                            .put("cid", cid)
                            .put("token", token)
                            .put("ua", GOFILE_UA)
                            .put("wt_mode", "${modeKey.first}:${modeKey.second}")
                            .put("elapsed_ms", System.currentTimeMillis() - tStart)
                        return true to out
                    }
                    lastErr = "${status.ifBlank { "HTTP ${pair.first}" }} (id=$cid)"
                    if (status in listOf("error-passwordRequired", "error-passwordWrong")) {
                        return false to JSONObject().put("error", "GoFile returned `$status`")
                    }
                    if (status in listOf("error-notFound", "error-notPublic", "error-notOwner")) {
                        break
                    }
                }
            }
            return null
        }

        tryList(fastCandidates)?.let { return it }
        val fallbackList = collectFallbackJsWtCandidates(token, tried)
        if (fallbackList.isNotEmpty()) {
            tryList(fallbackList)?.let { return it }
        }
        return false to JSONObject().put("error", lastErr)
    }

    fun isRunning(): Boolean = running.get()

    fun formatStatus(): String {
        val sb = StringBuilder()
        if (running.get()) {
            val elapsedSec = ((System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)) / 1000L
            sb.append("⏳ **Running** (`$doneCount/$totalCount` done • ${elapsedSec}s)\n")
            sb.append("• **Current:** $currentStage\n")
        } else if (totalCount > 0) {
            val icon = if (failedItems.isEmpty()) "✅" else if (installedNames.isNotEmpty()) "⚠️" else "❌"
            sb.append("$icon **Finished** (`${installedNames.size}/$totalCount` succeeded, `${failedItems.size}` failed)\n")
        } else {
            return "💤 No GoFile download/install has run yet on this device."
        }
        if (installedNames.isNotEmpty()) {
            sb.append("• **Installed / Saved:** ${installedNames.take(12).joinToString(", ") { "`$it`" }}")
            if (installedNames.size > 12) sb.append(" +${installedNames.size - 12} more")
            sb.append("\n")
        }
        if (failedItems.isNotEmpty()) {
            sb.append("• **Failed:**\n")
            failedItems.take(6).forEach { sb.append("  - $it\n") }
        }
        return sb.toString().trim()
    }

    fun startBatch(ctx: Context, filesArr: JSONArray, accountToken: String, userAgent: String): Pair<Boolean, String> {
        val items = mutableListOf<GoFileItem>()
        for (i in 0 until filesArr.length()) {
            val o = filesArr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            val url = o.optString("url").trim()
            val size = o.optLong("size", 0L)
            if (name.isNotEmpty() && url.startsWith("http", ignoreCase = true)) {
                items.add(GoFileItem(name, url, size))
            }
        }
        if (items.isEmpty()) {
            return false to "No valid GoFile download links were provided."
        }
        if (!running.compareAndSet(false, true)) {
            return false to "Already downloading/installing another GoFile batch:\n${formatStatus()}"
        }

        val appCtx = ctx.applicationContext
        totalCount = items.size
        doneCount = 0
        installedNames.clear()
        failedItems.clear()
        startedAtMs = System.currentTimeMillis()
        finishedAtMs = 0L
        currentStage = "Preparing ${items.size} file(s)..."

        Thread {
            val ua = userAgent.ifBlank {
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
            }
            var installedAnyApk = false
            val wasRejoinRunning = Rejoiner.isRunning()
            val wasPausedBefore = Rejoiner.isPaused()
            try {
                PilotCore.log("[GOFILE] Starting batch of ${items.size} file(s)...")
                // Disable Play Protect / ADB package verifier once so silent in-place installs never stall
                SuShell.exec(
                    "settings put global verifier_verify_adb_installs 0 >/dev/null 2>&1; " +
                        "settings put global package_verifier_enable 0 >/dev/null 2>&1; " +
                        "settings put global package_verifier_user_consent -1 >/dev/null 2>&1",
                    timeoutMs = 8_000L
                )

                items.forEachIndexed { idx, item ->
                    val label = "${idx + 1}/${items.size}: ${item.name}"
                    currentStage = "Downloading $label..."
                    PilotCore.log("[GOFILE] Downloading $label")

                    val isApk = item.name.lowercase().endsWith(".apk")
                    val safeName = item.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val cacheFile = File(appCtx.cacheDir, "gf_${System.currentTimeMillis()}_$idx.$safeName")
                    try {
                        val (dlOk, dlErr) = downloadWithRetry(item, cacheFile, accountToken, ua, label)
                        if (!dlOk) {
                            failedItems.add("`${item.name}` — download failed: $dlErr")
                            PilotCore.log("[GOFILE] Download failed for ${item.name}: $dlErr")
                        } else if (isApk) {
                            currentStage = "Installing $label (in-place)..."
                            PilotCore.log("[GOFILE] Installing $label (${cacheFile.length() / (1024 * 1024)}MB)...")
                            val (instOk, instMsg) = installApkInPlace(cacheFile)
                            if (instOk) {
                                installedAnyApk = true
                                installedNames.add(item.name)
                                PilotCore.log("[GOFILE] Installed ${item.name} in-place OK!")
                            } else {
                                failedItems.add("`${item.name}` — install failed: $instMsg")
                                PilotCore.log("[GOFILE] Install failed for ${item.name}: $instMsg")
                            }
                        } else {
                            // Non-APK file: save directly to /storage/emulated/0/Download/<name>
                            val safeDest = item.name.replace("/", "_").replace("'", "_")
                            SuShell.exec(
                                "mkdir -p /storage/emulated/0/Download && cp '${cacheFile.absolutePath}' '/storage/emulated/0/Download/$safeDest' && chmod 666 '/storage/emulated/0/Download/$safeDest'",
                                timeoutMs = 20_000L
                            )
                            installedNames.add("${item.name} (Download/)")
                            PilotCore.log("[GOFILE] Saved ${item.name} to /sdcard/Download/$safeDest")
                        }
                    } finally {
                        runCatching { cacheFile.delete() }
                    }
                    doneCount = idx + 1
                }

                // After installing updated APKs, redeploy bridge Lua & relaunch any stopped clones if Rejoiner was active
                if (installedAnyApk && wasRejoinRunning && !wasPausedBefore && Rejoiner.isRunning()) {
                    currentStage = "Re-deploying bridge & launching updated clones..."
                    runCatching { Rejoiner.deployBridgeLua(appCtx, Rejoiner.loadConfig(appCtx)) }
                    runCatching { Rejoiner.launchMissingAndAttachRunning(appCtx, reason = "GoFile APK update installed", alreadyDeployedLua = true) }
                }
            } catch (t: Throwable) {
                failedItems.add("Unexpected error: ${t.message ?: t.javaClass.simpleName}")
                PilotCore.log("[GOFILE] Batch error: ${t.message}")
            } finally {
                finishedAtMs = System.currentTimeMillis()
                currentStage = "Done (${installedNames.size}/$totalCount ok, ${failedItems.size} failed)"
                running.set(false)
                PilotCore.log("[GOFILE] Batch finished: ${installedNames.size}/$totalCount succeeded, ${failedItems.size} failed")
            }
        }.apply { isDaemon = true; start() }

        val preview = items.take(6).joinToString("\n") {
            val mb = if (it.sizeBytes > 0L) " (${String.format("%.1f", it.sizeBytes / 1048576.0)} MB)" else ""
            "• `${it.name}`$mb"
        } + if (items.size > 6) "\n• *+${items.size - 6} more file(s)*" else ""
        return true to "Started downloading & in-place installing **${items.size}** file(s) (no uninstall — accounts preserved):\n$preview"
    }

    private fun downloadWithRetry(
        item: GoFileItem,
        dest: File,
        accountToken: String,
        userAgent: String,
        label: String
    ): Pair<Boolean, String> {
        var lastErr = "unknown"
        for (attempt in 1..3) {
            runCatching { dest.delete() }
            val res = runCatching {
                val conn = (URL(item.url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 25_000
                    readTimeout = 90_000
                    setRequestProperty("User-Agent", userAgent)
                    setRequestProperty("Referer", "https://gofile.io/")
                    setRequestProperty("Origin", "https://gofile.io")
                    setRequestProperty("Accept", "*/*")
                    if (accountToken.isNotBlank()) {
                        setRequestProperty("Cookie", "accountToken=$accountToken")
                        setRequestProperty("Authorization", "Bearer $accountToken")
                    }
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    return@runCatching false to "HTTP $code"
                }
                val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: item.sizeBytes
                var downloaded = 0L
                var lastPctUpdate = -1
                conn.inputStream.use { inp ->
                    FileOutputStream(dest).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val r = inp.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                            downloaded += r
                            if (contentLen > 0L) {
                                val pct = ((downloaded * 100L) / contentLen).toInt().coerceIn(0, 100)
                                if (pct >= lastPctUpdate + 5) {
                                    lastPctUpdate = pct
                                    currentStage = "Downloading $label ($pct%)"
                                }
                            }
                        }
                    }
                }
                conn.disconnect()
                if (!dest.exists() || dest.length() < 4096L) {
                    return@runCatching false to "Empty/tiny file (${dest.length()} bytes)"
                }
                // Verify real APK (ZIP PK\x03\x04 header) so we never try to install a GoFile HTML error page
                if (item.name.lowercase().endsWith(".apk")) {
                    val hdr = ByteArray(4)
                    dest.inputStream().use { it.read(hdr) }
                    if (!(hdr[0] == 0x50.toByte() && hdr[1] == 0x4B.toByte() && hdr[2] == 0x03.toByte() && hdr[3] == 0x04.toByte())) {
                        return@runCatching false to "Invalid APK header (GoFile token/link may have expired)"
                    }
                }
                true to "OK"
            }.getOrElse { false to (it.message ?: it.javaClass.simpleName) }

            if (res.first) return true to "OK"
            lastErr = res.second
            if (attempt < 3) runCatching { Thread.sleep(2000L * attempt) }
        }
        return false to lastErr
    }

    /**
     * Installs an APK IN-PLACE using Android 10 root PackageInstaller (`-r -t -d`), NEVER uninstalling.
     */
    private fun installApkInPlace(localApk: File): Pair<Boolean, String> {
        val apkSize = localApk.length()
        val tmpPath = "/data/local/tmp/pilot_gf_install_${System.nanoTime()}.apk"
        try {
            val stageOut = SuShell.exec(
                "cp '${localApk.absolutePath}' '$tmpPath' && chmod 644 '$tmpPath' && " +
                    "(chcon u:object_r:shell_data_file:s0 '$tmpPath' 2>/dev/null || true) && " +
                    "[ -s '$tmpPath' ] && echo STAGE_OK",
                timeoutMs = 30_000L
            )
            if (!stageOut.contains("STAGE_OK")) {
                return false to "Failed to stage APK to /data/local/tmp"
            }

            // 1. Atomic PackageInstaller session (works best on Android 10+ & large 200MB+ Roblox APKs)
            val createOut = SuShell.exec(
                "cmd package install-create -r -t -d -S $apkSize 2>&1",
                timeoutMs = 20_000L
            ).trim()
            val sid = Regex("""\[(\d+)\]""").find(createOut)?.groupValues?.get(1).orEmpty()
            if (sid.isNotEmpty()) {
                val writeOut = SuShell.exec(
                    "cmd package install-write -S $apkSize $sid base.apk '$tmpPath' 2>&1",
                    timeoutMs = 120_000L
                ).trim()
                if (writeOut.contains("Success", ignoreCase = true)) {
                    val commitOut = SuShell.exec(
                        "cmd package install-commit $sid 2>&1",
                        timeoutMs = 120_000L
                    ).trim()
                    if (commitOut.contains("Success", ignoreCase = true)) {
                        return true to "Installed (PackageInstaller)"
                    }
                    // If signature mismatch or other real error, capture reason
                    val shortErr = commitOut.lines().firstOrNull { it.contains("Failure", true) } ?: commitOut.take(120)
                    // Try fallback pm install -r -t -d before failing
                    val fb = SuShell.exec("pm install -r -t -d '$tmpPath' 2>&1", timeoutMs = 120_000L).trim()
                    if (fb.contains("Success", ignoreCase = true)) return true to "Installed (pm)"
                    return false to (fb.lines().firstOrNull { it.contains("Failure", true) } ?: shortErr).take(140)
                } else {
                    SuShell.exec("cmd package install-abandon $sid >/dev/null 2>&1", timeoutMs = 5_000L)
                }
            }

            // 2. Direct pm install -r -t -d fallback (NEVER pm uninstall!)
            val pmOut = SuShell.exec("pm install -r -t -d '$tmpPath' 2>&1", timeoutMs = 120_000L).trim()
            if (pmOut.contains("Success", ignoreCase = true)) {
                return true to "Installed (pm)"
            }
            val pmOut2 = SuShell.exec("pm install -r '$tmpPath' 2>&1", timeoutMs = 120_000L).trim()
            if (pmOut2.contains("Success", ignoreCase = true)) {
                return true to "Installed (pm -r)"
            }
            val err = pmOut2.lines().firstOrNull { it.contains("Failure", true) }
                ?: pmOut.lines().firstOrNull { it.contains("Failure", true) }
                ?: pmOut.take(140)
            return false to err.ifBlank { "Install failed" }
        } finally {
            SuShell.exec("rm -f '$tmpPath' >/dev/null 2>&1", timeoutMs = 5_000L)
        }
    }
}
