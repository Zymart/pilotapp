package com.pilot.bot

import android.app.*
import android.content.*
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.*
import android.provider.Settings
import android.util.Base64
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.*
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

data class AccInfo(val pkg: String, val user: String, val status: String)

data class KeyPoolEntry(
    val slot: Int, // 1..5
    val key: String,
    val assignedCloud: String
)

data class WindowSnapshot(
    val taskId: Int?,
    val preBounds: Rect?,
    val fullW: Int,
    val fullH: Int,
    val tappedMaxBtn: Pair<Int, Int>?
)

object SuShell {
    private var proc: java.lang.Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    @Synchronized
    fun exec(cmd: String): String {
        return runCatching {
            if (proc == null || !isAlive(proc!!)) {
                runCatching { proc?.destroy() }
                val p = ProcessBuilder("su").redirectErrorStream(true).start()
                proc = p
                writer = p.outputStream.bufferedWriter()
                reader = p.inputStream.bufferedReader()
            }
            val marker = "__PILOT_END_${System.nanoTime()}__"
            writer!!.write("$cmd\necho $marker\n")
            writer!!.flush()
            val sb = StringBuilder()
            while (true) {
                val line = reader!!.readLine() ?: break
                if (line.contains(marker)) break
                sb.append(line).append('\n')
            }
            sb.toString().trim()
        }.getOrElse {
            proc = null
            ""
        }
    }

    fun execLines(cmd: String): List<String> =
        exec(cmd).lines().map { it.trim() }.filter { it.isNotEmpty() }

    private fun isAlive(p: java.lang.Process): Boolean = try {
        p.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }
}

object AppUpdater {
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    @Volatile private var updating = false

    fun normalizeUrl(raw: String): String {
        val u = raw.trim()
        if (u.isEmpty()) return ""
        val driveId = Regex("""drive\.google\.com/(?:file/d/|open\?id=|uc\?.*?\bid=)([a-zA-Z0-9_-]{15,})""").find(u)?.groupValues?.get(1)
        return if (!driveId.isNullOrEmpty()) "https://drive.google.com/uc?export=download&id=$driveId" else u
    }

    @Suppress("DEPRECATION")
    private fun getInstalledVersionCode(c: Context): Long {
        return runCatching {
            val pi = c.packageManager.getPackageInfo(c.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        }.getOrDefault(0L)
    }

    @Suppress("DEPRECATION")
    private fun getArchiveVersionCode(c: Context, apkPath: String): Long {
        return runCatching {
            val pi = c.packageManager.getPackageArchiveInfo(apkPath, 0) ?: return@runCatching 0L
            if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        }.getOrDefault(0L)
    }

    @Synchronized
    fun checkAndInstall(c: Context, force: Boolean = false): String {
        if (updating) return "Update already in progress."
        updating = true
        try {
            val prefs = c.getSharedPreferences("pilot_cfg", Context.MODE_PRIVATE)
            val customRaw = PilotCore.getUpdateUrl(c)
            val lastTag = prefs.getString("last_upd_tag", "") ?: ""
            val installedVerCode = getInstalledVersionCode(c)

            var downloadUrl = ""
            var newTag = ""
            var remoteVerCode = 0L

            if (customRaw.isNotEmpty()) {
                downloadUrl = normalizeUrl(customRaw)
                val headReq = Request.Builder().url(downloadUrl).head()
                    .header("User-Agent", "Mozilla/5.0").build()
                val sig = runCatching {
                    http.newCall(headReq).execute().use { r ->
                        val etag = r.header("ETag") ?: ""
                        val len = r.header("Content-Length") ?: ""
                        val mod = r.header("Last-Modified") ?: ""
                        "$downloadUrl|$etag|$len|$mod"
                    }
                }.getOrDefault("$downloadUrl|${System.currentTimeMillis() / 3600000}")
                newTag = sig
            } else {
                val apiUrl = "https://api.github.com/repos/Zymart/pilotapp/releases/tags/latest"
                val req = Request.Builder().url(apiUrl)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "PilotUpdater").build()
                val body = runCatching {
                    http.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() ?: "" else "" }
                }.getOrDefault("")
                if (body.isEmpty()) {
                    PilotCore.log("[UPD] No GitHub release found (set Drive URL or make repo public).")
                    return "No release found (paste a Google Drive APK link or make repo public)."
                }
                val json = JSONObject(body)
                val relBody = json.optString("body", "")
                val relName = json.optString("name", "")
                remoteVerCode = Regex("""versionCode\s*=\s*(\d+)""").find(relBody)?.groupValues?.get(1)?.toLongOrNull()
                    ?: Regex("""#(\d+)\b""").find(relName)?.groupValues?.get(1)?.toLongOrNull()
                    ?: 0L
                val assets = json.optJSONArray("assets")
                if (assets != null && assets.length() > 0) {
                    val a = assets.getJSONObject(0)
                    downloadUrl = a.getString("browser_download_url")
                    newTag = "gh:${a.optLong("id")}:${a.optString("updated_at")}"
                }
            }

            if (downloadUrl.isEmpty()) return "Invalid update URL."

            // Layer 1 (zero-byte check): If GitHub release versionCode <= installed versionCode, NEVER download!
            if (customRaw.isEmpty() && remoteVerCode > 0L && installedVerCode > 0L && remoteVerCode <= installedVerCode) {
                if (newTag.isNotEmpty() && newTag != lastTag) {
                    prefs.edit().putString("last_upd_tag", newTag).apply()
                }
                return "Already up to date (${PilotCore.APP_VERSION} #$installedVerCode)."
            }

            if (!force && newTag.isNotEmpty() && newTag == lastTag) {
                return "Already up to date (${PilotCore.APP_VERSION} #$installedVerCode)."
            }

            PilotCore.log("[UPD] Downloading APK (current ${PilotCore.APP_VERSION} #$installedVerCode)...")
            val apkFile = File(c.cacheDir, "pilot_update.apk")
            if (!downloadBinary(downloadUrl, apkFile)) {
                PilotCore.log("[UPD] Download failed or invalid APK.")
                return "Download failed or link is not a public APK."
            }

            // Layer 2 (APK manifest check): Verify downloaded APK is actually newer than installed app
            val apkVerCode = getArchiveVersionCode(c, apkFile.absolutePath)
            if (customRaw.isEmpty() && apkVerCode > 0L && installedVerCode > 0L && apkVerCode <= installedVerCode) {
                apkFile.delete()
                if (newTag.isNotEmpty()) {
                    prefs.edit().putString("last_upd_tag", newTag).apply()
                }
                PilotCore.log("[UPD] Skipped install — already running latest (${PilotCore.APP_VERSION} #$installedVerCode)")
                return "Already up to date (${PilotCore.APP_VERSION} #$installedVerCode)."
            }

            val tmpPath = "/data/local/tmp/pilot_upd.apk"
            val copyRes = SuShell.exec("cp '${apkFile.absolutePath}' '$tmpPath' && chmod 644 '$tmpPath' && [ -s '$tmpPath' ] && echo READY")
            apkFile.delete()
            if (!copyRes.contains("READY")) {
                PilotCore.log("[UPD] Root copy failed: $copyRes")
                return "Root stage failed: $copyRes"
            }

            val wasRejoinActive = Rejoiner.isRunning() || Rejoiner.loadConfig(c).enabled || PilotCore.isRejoinArmedOnDisk()
            PilotCore.setRejoinArmedOnDisk(wasRejoinActive)
            prefs.edit().putString("last_upd_tag", newTag).commit()

            PilotCore.log("[UPD] Launching fast detached OTA installer (rejoin=$wasRejoinActive)...")
            val scriptPath = "/data/local/tmp/pilot_do_install.sh"
            val logPath = "/data/local/tmp/pilot_upd.log"
            val svcActionFlag = if (wasRejoinActive) "-a ${PilotService.ACTION_START_REJOIN}" else "-a ${PilotService.ACTION_RECONNECT_BOT}"
            val swapScript = """
                #!/system/bin/sh
                trap '' HUP PIPE INT TERM
                exec >"$logPath" 2>&1
                echo "[UPD] Started at ${'$'}(date)"
                for cg in /acct/uid_0/tasks /sys/fs/cgroup/cgroup.procs /dev/cpuset/foreground/tasks /dev/stune/foreground/tasks; do
                  [ -w "${'$'}cg" ] && echo ${'$'}$ > "${'$'}cg" 2>/dev/null
                done
                sleep 0.3
                rm -rf /data/local/tmp/pilot_prefs_bak
                cp -rf /data/data/com.pilot.bot/shared_prefs /data/local/tmp/pilot_prefs_bak 2>/dev/null
                sz=${'$'}(wc -c < "$tmpPath" 2>/dev/null | tr -dc '0-9')
                echo "[UPD] APK size=${'$'}sz"
                install_ok=0
                did_clean=0
                if [ -n "${'$'}sz" ] && [ "${'$'}sz" -gt 100000 ]; then
                  (cmd package install -r -d -g -S "${'$'}sz" < "$tmpPath" || pm install -r -d -g -S "${'$'}sz" < "$tmpPath") && install_ok=1
                fi
                if [ "${'$'}install_ok" -ne 1 ]; then
                  (cmd package install -r -d -g "$tmpPath" || pm install -r -d -g "$tmpPath") && install_ok=1
                fi
                if [ "${'$'}install_ok" -ne 1 ]; then
                  echo "[UPD] In-place failed; trying clean uninstall + install"
                  did_clean=1
                  pm uninstall com.pilot.bot
                  sleep 0.5
                  if [ -n "${'$'}sz" ] && [ "${'$'}sz" -gt 100000 ]; then
                    (cmd package install -g -S "${'$'}sz" < "$tmpPath" || pm install -g -S "${'$'}sz" < "$tmpPath") && install_ok=1
                  fi
                  if [ "${'$'}install_ok" -ne 1 ]; then
                    (cmd package install -g "$tmpPath" || pm install -g "$tmpPath") && install_ok=1
                  fi
                fi
                echo "[UPD] install_ok=${'$'}install_ok did_clean=${'$'}did_clean"
                rm -f "$tmpPath" "$scriptPath"
                if [ "${'$'}did_clean" -eq 1 ] && [ -d /data/local/tmp/pilot_prefs_bak ]; then
                  mkdir -p /data/data/com.pilot.bot/shared_prefs
                  cp -rf /data/local/tmp/pilot_prefs_bak/. /data/data/com.pilot.bot/shared_prefs/
                  uid=${'$'}(stat -c "%u:%g" /data/data/com.pilot.bot 2>/dev/null)
                  [ -n "${'$'}uid" ] && chown -R ${'$'}uid /data/data/com.pilot.bot/shared_prefs
                  restorecon -RF /data/data/com.pilot.bot/shared_prefs 2>/dev/null
                fi
                rm -rf /data/local/tmp/pilot_prefs_bak
                mkdir -p /data/data/com.pilot.bot/files
                date +%s > /data/data/com.pilot.bot/files/pilot_heartbeat.ts 2>/dev/null
                cmd appops set com.pilot.bot SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1
                cmd appops set com.pilot.bot READ_CLIPBOARD allow >/dev/null 2>&1
                # Immediately start PilotService (continues flow & brings running clones to front in <1s)
                am start-foreground-service -n com.pilot.bot/.PilotService $svcActionFlag >/dev/null 2>&1 || am startservice -n com.pilot.bot/.PilotService $svcActionFlag >/dev/null 2>&1
                # Only open MainActivity UI if no Roblox clones are currently running (never cover live Roblox clones!)
                has_rbx=0
                for f in /proc/[0-9]*/cmdline; do
                  p=${'$'}(tr '\0' '\n' < "${'$'}f" 2>/dev/null | head -n 1)
                  case "${'$'}p" in com.roblox.clien*) has_rbx=1; break;; esac
                done
                if [ "${'$'}has_rbx" -eq 0 ]; then
                  am start -n com.pilot.bot/.MainActivity --activity-no-animation >/dev/null 2>&1
                fi
                echo "[UPD] Fast resume done at ${'$'}(date)"
            """.trimIndent()
            val localSh = File(c.cacheDir, "pilot_do_install.sh")
            localSh.writeText(swapScript)
            SuShell.exec("cp '${localSh.absolutePath}' '$scriptPath' && chmod 755 '$scriptPath' && rm -f '$logPath'")
            localSh.delete()

            // Launch in a standalone root shell (never relying on setsid existing on Android 10)
            val detachCmd = "if command -v setsid >/dev/null 2>&1; then setsid /system/bin/sh '$scriptPath' </dev/null >/dev/null 2>&1 & else nohup /system/bin/sh '$scriptPath' </dev/null >/dev/null 2>&1 & fi; sleep 0.25"
            runCatching {
                ProcessBuilder("su", "-c", detachCmd).start()
            }.onFailure {
                SuShell.exec(detachCmd)
            }
            return "Installing update & reopening Pilot automatically (was ${PilotCore.APP_VERSION})..."
        } finally {
            updating = false
        }
    }

    private fun downloadBinary(url: String, dest: File): Boolean {
        return runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    PilotCore.log("[UPD] HTTP ${resp.code} downloading APK")
                    return false
                }
                val ctype = resp.header("Content-Type") ?: ""
                if (ctype.contains("text/html", ignoreCase = true)) {
                    val html = resp.body?.string() ?: return false
                    val confirm = Regex("""name="confirm"\s+value="([^"]+)"""").find(html)?.groupValues?.get(1) ?: "t"
                    val uuid = Regex("""name="uuid"\s+value="([^"]+)"""").find(html)?.groupValues?.get(1)
                    val id = Regex("""[?&]id=([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1)
                    if (!id.isNullOrEmpty() && !url.contains("confirm=")) {
                        val bypass = "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=$confirm" +
                                (if (!uuid.isNullOrEmpty()) "&uuid=$uuid" else "")
                        return downloadBinary(bypass, dest)
                    }
                    return false
                }
                val body = resp.body ?: return false
                body.byteStream().use { input ->
                    FileOutputStream(dest).use { output ->
                        input.copyTo(output, bufferSize = 32_768)
                    }
                }
                if (!dest.exists() || dest.length() < 100_000L) return false
                val hdr = ByteArray(2)
                dest.inputStream().use { if (it.read(hdr) < 2) return false }
                if (hdr[0] != 0x50.toByte() || hdr[1] != 0x4B.toByte()) {
                    dest.delete()
                    return false
                }
                true
            }
        }.getOrElse {
            PilotCore.log("[UPD] Download error: ${it.message}")
            false
        }
    }
}

object PilotCore {
    const val APP_VERSION = "v1.5.9"
    const val DEFAULT_DELTA_PING_ROLE = "1381256734403854436"
    const val DEFAULT_HUB_URL = "http://fi6.bot-hosting.cloud:25086"
    const val DEFAULT_HUB_SECRET = "pilot-hub-2026"
    private const val SHARED_SYNC_PATH = "/sdcard/pilot_sync.txt"
    private const val REJOIN_ARMED_PATH = "/sdcard/pilot_rejoin_armed.flag"
    private const val KEY_POOL_PATH = "/sdcard/pilot_keypool.json"
    private const val GUARDIAN_SCRIPT = "/data/local/tmp/pilot_watchdog.sh"
    private const val GUARDIAN_STOP_FLAG = "/data/local/tmp/pilot_watchdog.stop"
    private const val HEARTBEAT_FILE = "/data/data/com.pilot.bot/files/pilot_heartbeat.ts"
    private const val LEGACY_GUARDIAN_SCRIPT = "/data/local/tmp/pilot_guardian.sh"
    private const val LEGACY_GUARDIAN_STOP_FLAG = "/data/local/tmp/pilot_guardian.stop"
    private const val LEGACY_HEARTBEAT_FILE = "/data/local/tmp/pilot_heartbeat.ts"

    var logs = "Engine $APP_VERSION initialized.\n"
    var onLog: (() -> Unit)? = null
    @Volatile var onAlert: ((title: String, body: String) -> Unit)? = null
    @Volatile var onDeltaKeyAlert: ((keyUrl: String, source: String) -> Unit)? = null
    @Volatile var onTriggerHostDistribute: (() -> Unit)? = null
    @Volatile var onHandlerIdentityChanged: (() -> Unit)? = null
    @Volatile var onSlotsChanged: (() -> Unit)? = null
    @Volatile var cachedScan: List<AccInfo> = emptyList()

    private val logLines = CopyOnWriteArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lastHeartbeatWriteMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val guardianInstalledThisProcess = java.util.concurrent.atomic.AtomicBoolean(false)

    val isRunning: Boolean
        get() = PilotService.isRunning

    @Volatile
    var isBotGatewayConnected: Boolean = false

    @Volatile
    var isHubConnected: Boolean = false

    val isAnyBotOnline: Boolean
        get() = isHubConnected || isBotGatewayConnected

    fun log(msg: String) {
        val stamped = "[${timeFmt.format(Date())}] $msg"
        logLines.add(stamped)
        while (logLines.size > 150) {
            runCatching { logLines.removeAt(0) }
        }
        logs = (logs + stamped + "\n").takeLast(2800)
        onLog?.invoke()
    }

    fun getLogs(): List<String> = logLines.toList()

    fun clearLogs() {
        logLines.clear()
        logs = ""
        onLog?.invoke()
    }

    fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences("pilot_cfg", Context.MODE_PRIVATE)

    private fun histPrefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences("pilot_hist", Context.MODE_PRIVATE)

    fun getSlotHistoryUser(c: Context, pkg: String): String =
        histPrefs(c).getString(pkg, "").orEmpty()

    fun readDiskUsername(pkg: String): String =
        Rejoiner.readDiskAccount(pkg).first

    fun setShouldAutoStart(c: Context, shouldStart: Boolean) {
        prefs(c).edit().putBoolean("bot_should_autostart", shouldStart).apply()
    }

    fun shouldAutoStart(c: Context): Boolean =
        prefs(c).getBoolean("bot_should_autostart", true)

    @Volatile private var armedFlagCache: Boolean? = null

    fun isMainThread(): Boolean = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

    /** Runs root work off the UI thread (SuShell is synchronized and can block for seconds). */
    fun runOffMain(block: () -> Unit) {
        if (isMainThread()) {
            Thread { runCatching { block() } }.apply { isDaemon = true; start() }
        } else {
            runCatching { block() }
        }
    }

    fun setRejoinArmedOnDisk(armed: Boolean) {
        armedFlagCache = armed
        runOffMain {
            if (armed) {
                runCatching { File(REJOIN_ARMED_PATH).writeText("1") }
                SuShell.exec("printf '1' > '$REJOIN_ARMED_PATH' && chmod 666 '$REJOIN_ARMED_PATH'")
            } else {
                runCatching { File(REJOIN_ARMED_PATH).delete() }
                SuShell.exec("rm -f '$REJOIN_ARMED_PATH'")
            }
        }
    }

    fun isRejoinArmedOnDisk(): Boolean {
        armedFlagCache?.let { return it }
        if (runCatching { File(REJOIN_ARMED_PATH).exists() }.getOrDefault(false)) {
            armedFlagCache = true
            return true
        }
        // Never block the UI thread on a root shell call (causes ANR "app keeps crashing")
        if (isMainThread()) {
            runOffMain {
                armedFlagCache = SuShell.exec("[ -f '$REJOIN_ARMED_PATH' ] && echo YES").contains("YES")
            }
            return false
        }
        val res = SuShell.exec("[ -f '$REJOIN_ARMED_PATH' ] && echo YES").contains("YES")
        armedFlagCache = res
        return res
    }

    /**
     * Heartbeat lives in the app's OWN data dir (always writable by the app, readable by root).
     * Never needs su, so it can't get stuck behind the synchronized SuShell lock â€” this is what
     * previously let the old guardian think the app was frozen and force-stop it on open.
     */
    fun touchHeartbeat() {
        val now = System.currentTimeMillis()
        val prev = lastHeartbeatWriteMs.get()
        if (now - prev < 3_000L) return
        if (!lastHeartbeatWriteMs.compareAndSet(prev, now)) return
        runCatching {
            val f = File(HEARTBEAT_FILE)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "pilot_heartbeat.tmp")
            tmp.writeText((now / 1000L).toString())
            if (!tmp.renameTo(f)) {
                runCatching { f.delete() }
                tmp.renameTo(f)
            }
        }
    }

    /** One-shot root command in its own su process (does NOT share the SuShell lock). */
    fun suOneShot(cmd: String, timeoutSec: Long = 12L): String {
        return runCatching {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching { p.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } }
            }.apply { isDaemon = true; start() }
            val deadline = System.currentTimeMillis() + timeoutSec * 1000L
            var finished = false
            while (System.currentTimeMillis() < deadline) {
                val done = runCatching { p.exitValue(); true }.getOrDefault(false)
                if (done) { finished = true; break }
                Thread.sleep(80L)
            }
            if (!finished) {
                runCatching { p.destroy() }
            }
            reader.join(500L)
            out.toString().trim()
        }.getOrDefault("")
    }

    fun startService(c: Context, action: String? = null) {
        val app = c.applicationContext
        touchHeartbeat()
        val svc = Intent(app, PilotService::class.java).apply {
            if (!action.isNullOrBlank()) setAction(action)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(svc) else app.startService(svc)
        }.onFailure {
            runCatching { app.startService(svc) }
        }
        Thread {
            runCatching { startRootGuardian(app) }
        }.apply { isDaemon = true; start() }
    }

    fun stopService(c: Context) {
        val app = c.applicationContext
        Thread {
            runCatching { stopRootGuardian() }
        }.apply { isDaemon = true; start() }
        Rejoiner.stop()
        runCatching { app.stopService(Intent(app, PilotService::class.java)) }
        PilotService.isRunning = false
        isBotGatewayConnected = false
        log("[CORE] Discord bot service stopped")
    }

    fun startRootGuardian(c: Context) {
        if (!guardianInstalledThisProcess.compareAndSet(false, true)) return
        touchHeartbeat()
        val myPid = android.os.Process.myPid()
        // Android 10-compatible root guardian:
        // 1. NEVER calls `am force-stop com.pilot.bot` (zero self-kill!).
        // 2. Keeps `com.pilot.bot` at oom_score_adj=-1000 (immune to Android lmkd when 3 Roblox clones hit 3.5GB+ RAM).
        // 3. Keeps active `com.roblox.clien*` main processes at oom_score_adj=0 so lmkd kills Chrome/cached apps FIRST.
        // 4. Instantly revives `PilotService` if Android lmkd ever terminates `com.pilot.bot`.
        val guardSh = """
            #!/system/bin/sh
            trap '' HUP PIPE INT TERM
            echo -1000 > /proc/${'$'}$/oom_score_adj 2>/dev/null
            rm -f '$GUARDIAN_STOP_FLAG'
            sleep 6

            while [ ! -f '$GUARDIAN_STOP_FLAG' ]; do
              pid=${'$'}(pidof com.pilot.bot 2>/dev/null)
              if [ -z "${'$'}pid" ]; then
                am start-foreground-service -n com.pilot.bot/.PilotService >/dev/null 2>&1 || am startservice -n com.pilot.bot/.PilotService >/dev/null 2>&1
                sleep 12
                continue
              fi

              for p in ${'$'}pid; do
                echo -1000 > /proc/${'$'}p/oom_score_adj 2>/dev/null
              done

              # Protect live Roblox clones from background-cached OOM kills (keep at foreground adj=0)
              for f in /proc/[0-9]*/cmdline; do
                pkg=${'$'}(tr '\0' '\n' < "${'$'}f" 2>/dev/null | head -n 1)
                case "${'$'}pkg" in com.roblox.clien*)
                  rdir=${'$'}{f%/cmdline}
                  echo 0 > "${'$'}rdir/oom_score_adj" 2>/dev/null
                  ;;
                esac
              done

              sleep 8
            done
        """.trimIndent()
        val local = File(c.cacheDir, "pilot_watchdog.sh")
        local.writeText(guardSh)
        suOneShot(
            // Retire any legacy guardian (22s/90s force-stop) from older APKs for good
            "touch '$LEGACY_GUARDIAN_STOP_FLAG' 2>/dev/null; " +
            "pkill -f 'pilot_guardian[.]sh' 2>/dev/null; " +
            "rm -f '$LEGACY_GUARDIAN_SCRIPT' '$LEGACY_HEARTBEAT_FILE' 2>/dev/null; " +
            "pkill -f 'pilot_watchdog[.]sh' 2>/dev/null; " +
            "echo -1000 > /proc/$myPid/oom_score_adj 2>/dev/null; " +
            "rm -f '$GUARDIAN_STOP_FLAG'; " +
            "cp '${local.absolutePath}' '$GUARDIAN_SCRIPT' && chmod 755 '$GUARDIAN_SCRIPT'"
        )
        local.delete()
        // Android 10 Toybox does NOT ship `setsid` — fall back cleanly to `nohup` or plain background sh!
        runCatching {
            val launchSh = "if command -v setsid >/dev/null 2>&1; then setsid sh '$GUARDIAN_SCRIPT' </dev/null >/dev/null 2>&1 & " +
                "elif command -v nohup >/dev/null 2>&1; then nohup sh '$GUARDIAN_SCRIPT' </dev/null >/dev/null 2>&1 & " +
                "else (sh '$GUARDIAN_SCRIPT' </dev/null >/dev/null 2>&1 &); fi"
            ProcessBuilder("su", "-c", launchSh).start()
        }
    }

    fun stopRootGuardian() {
        guardianInstalledThisProcess.set(false)
        suOneShot(
            "touch '$GUARDIAN_STOP_FLAG' '$LEGACY_GUARDIAN_STOP_FLAG' 2>/dev/null; " +
            "pkill -f 'pilot_watchdog[.]sh' 2>/dev/null; pkill -f 'pilot_guardian[.]sh' 2>/dev/null"
        )
    }

    fun isKeyHost(c: Context): Boolean {
        if (prefs(c).getBoolean("is_key_host", false)) return true
        val f = File(KEY_POOL_PATH)
        return f.exists() && f.length() > 10L
    }

    fun setKeyHostFlag(c: Context, isHost: Boolean) {
        prefs(c).edit().putBoolean("is_key_host", isHost).apply()
        if (!isHost) {
            runCatching { File(KEY_POOL_PATH).delete() }
            SuShell.exec("rm -f '$KEY_POOL_PATH'")
        }
    }

    fun triggerDistributeFromHud(c: Context) {
        if (onTriggerHostDistribute != null) {
            onTriggerHostDistribute?.invoke()
        } else {
            startService(c)
        }
    }

    @Synchronized
    fun setKeyHostPool(c: Context, hostCloud: String, rawKeys: List<String>): List<KeyPoolEntry> {
        val cleanKeys = rawKeys.map { it.trim().replace("\"", "").replace("'", "") }
            .filter { it.length >= 8 }
            .distinct()
            .take(5)

        val entries = cleanKeys.mapIndexed { idx, k ->
            KeyPoolEntry(
                slot = idx + 1,
                key = k,
                assignedCloud = if (idx == 0) hostCloud else ""
            )
        }
        saveKeyPool(c, entries)
        setKeyHostFlag(c, entries.isNotEmpty())
        return entries
    }

    @Synchronized
    fun getKeyPool(c: Context): List<KeyPoolEntry> {
        val raw = prefs(c).getString("key_pool_json", "").orEmpty().ifBlank {
            runCatching {
                val f = File(KEY_POOL_PATH)
                if (f.exists()) f.readText() else SuShell.exec("cat '$KEY_POOL_PATH' 2>/dev/null")
            }.getOrDefault("")
        }
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                KeyPoolEntry(
                    slot = o.optInt("slot", i + 1),
                    key = o.optString("key", ""),
                    assignedCloud = o.optString("cloud", "")
                )
            }.filter { it.key.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    private fun saveKeyPool(c: Context, entries: List<KeyPoolEntry>) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("slot", e.slot)
                    .put("key", e.key)
                    .put("cloud", e.assignedCloud)
            )
        }
        val str = arr.toString()
        prefs(c).edit().putString("key_pool_json", str).apply()
        runCatching { File(KEY_POOL_PATH).writeText(str) }
        SuShell.exec("printf '%s' '$str' > '$KEY_POOL_PATH' && chmod 666 '$KEY_POOL_PATH'")
    }

    @Synchronized
    fun assignNextPoolKeyToCloud(c: Context, targetCloud: String): KeyPoolEntry? {
        val cleanTarget = targetCloud.trim()
        if (cleanTarget.isEmpty()) return null
        val list = getKeyPool(c).toMutableList()
        if (list.isEmpty()) return null

        val existingIdx = list.indexOfFirst { it.assignedCloud.equals(cleanTarget, ignoreCase = true) }
        if (existingIdx >= 0) return list[existingIdx]

        val freeIdx = list.indexOfFirst { it.assignedCloud.isBlank() }
        if (freeIdx < 0) return null

        val claimed = list[freeIdx].copy(assignedCloud = cleanTarget)
        list[freeIdx] = claimed
        saveKeyPool(c, list)
        return claimed
    }

    fun cleanBotToken(raw: String): String =
        raw.replace("@", "").replace(Regex("""\s+"""), "").trim()

    fun parseAllowedIds(raw: String): List<String> =
        raw.split(",", ";", " ", "\n", "\t")
            .map { it.replace(Regex("""[^0-9]"""), "") }
            .filter { it.length >= 15 }
            .distinct()

    fun getCloud(c: Context): String {
        val f = File("/sdcard/cloud_name.txt")
        if (f.exists()) {
            val t = runCatching { f.readText().trim() }.getOrDefault("")
            if (t.isNotEmpty() && t != "Not Set") return t
        }
        val saved = prefs(c).getString("cloud", "")?.ifEmpty { prefs(c).getString("cloud_name", "") } ?: ""
        if (saved.isNotEmpty() && saved != "Not Set") return saved

        val detected = detectDeviceName(c)
        setCloudName(c, detected)
        return detected
    }

    private fun detectDeviceName(c: Context): String {
        val bad = setOf("", "android", "localhost", "generic", "sdk", "unknown", "not set")
        val sysName = runCatching {
            Settings.Global.getString(c.contentResolver, "device_name")?.trim() ?: ""
        }.getOrDefault("")
        if (sysName.lowercase() !in bad && !sysName.startsWith("umu", true)) return sysName

        val propName = if (isMainThread()) null else SuShell.exec("getprop persist.sys.device_name; getprop ro.product.marketname").lines()
            .map { it.trim() }.firstOrNull { it.lowercase() !in bad }
        if (!propName.isNullOrEmpty()) return propName

        val aid = runCatching {
            Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        }.getOrDefault("")
        val suffix = if (aid.length >= 4) aid.takeLast(4).uppercase() else (1000..9999).random().toString()
        return "UG-DE-$suffix"
    }

    fun isCloudNameConfirmed(c: Context): Boolean {
        val p = prefs(c)
        if (p.getBoolean("cloud_name_confirmed", false)) return true
        val f = File("/sdcard/cloud_name.txt")
        if (f.exists()) {
            val t = runCatching { f.readText().trim() }.getOrDefault("")
            if (t.isNotEmpty() && t != "Not Set" && !t.startsWith("UG-DE-")) {
                p.edit().putBoolean("cloud_name_confirmed", true).apply()
                return true
            }
        }
        val saved = p.getString("cloud", "")?.trim().orEmpty()
        if (saved.isNotEmpty() && saved != "Not Set" && !saved.startsWith("UG-DE-")) {
            p.edit().putBoolean("cloud_name_confirmed", true).apply()
            return true
        }
        return false
    }

    fun setCloudName(c: Context, name: String) {
        val clean = name.trim().ifEmpty { detectDeviceName(c) }
        prefs(c).edit()
            .putString("cloud", clean)
            .putString("cloud_name", clean)
            .putBoolean("cloud_name_confirmed", true)
            .apply()
        runCatching { File("/sdcard/cloud_name.txt").writeText(clean) }
    }

    fun matchesCloudTarget(c: Context, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        val cl = getCloud(c)
        if (cl.equals(q, ignoreCase = true)) return true
        val numSuffix = cl.substringAfterLast(" ", "").substringAfterLast("-", "")
        return numSuffix.isNotEmpty() && numSuffix.equals(q, ignoreCase = true)
    }

    fun getToken(c: Context): String {
        val raw = prefs(c).getString("token", "")?.ifEmpty { prefs(c).getString("bot_token", "") } ?: ""
        return cleanBotToken(raw)
    }

    fun getAllowedIdsRaw(c: Context): String {
        val saved = prefs(c).getString("allowed_ids", "") ?: ""
        if (saved.isNotEmpty()) return saved
        val legacyUid = prefs(c).getLong("user_id", 0L)
        return if (legacyUid != 0L) legacyUid.toString() else ""
    }

    fun getAllowedIds(c: Context): Set<String> = parseAllowedIds(getAllowedIdsRaw(c)).toSet()

    fun getPrimaryUserId(c: Context): Long {
        val ids = parseAllowedIds(getAllowedIdsRaw(c))
        return ids.firstOrNull()?.toLongOrNull() ?: prefs(c).getLong("user_id", 0L)
    }

    fun isAuthorized(c: Context, guildId: String, userId: String, roles: JSONArray?): Boolean {
        if (guildId.isBlank()) return false // Block all DMs
        val allowedRoles = getAllowedIds(c)
        if (allowedRoles.isEmpty()) return false // Require Allowed Role ID(s) in CONFIG
        if (roles == null) return false
        for (i in 0 until roles.length()) {
            val r = roles.optString(i)
            if (r.isNotEmpty() && r in allowedRoles) return true
        }
        return false
    }

    private val webhookHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    fun getSsChannel(c: Context) = prefs(c).getString("ss_channel", "") ?: ""
    fun getUpdateUrl(c: Context) = prefs(c).getString("upd_url", "") ?: ""
    fun getWebhookUrl(c: Context) = prefs(c).getString("webhook_url", "") ?: ""
    fun getAutoSsEnabled(c: Context) = prefs(c).getBoolean("auto_ss_5m", false)

    fun getDeviceId(c: Context): String {
        val p = prefs(c)
        val cached = p.getString("hub_device_id", "")?.trim().orEmpty()
        if (cached.isNotEmpty()) return cached
        val aid = runCatching {
            Settings.Secure.getString(c.contentResolver, Settings.Secure.ANDROID_ID)?.trim().orEmpty()
        }.getOrDefault("")
        val id = aid.ifEmpty { java.util.UUID.randomUUID().toString().replace("-", "").take(12) }
        p.edit().putString("hub_device_id", id).apply()
        return id
    }

    fun getHubUrl(c: Context): String {
        val prefsObj = prefs(c)
        if (!prefsObj.contains("hub_url")) return DEFAULT_HUB_URL
        return prefsObj.getString("hub_url", DEFAULT_HUB_URL)?.trim().orEmpty()
    }

    fun getHubSecret(c: Context): String {
        val prefsObj = prefs(c)
        if (!prefsObj.contains("hub_secret")) return DEFAULT_HUB_SECRET
        return prefsObj.getString("hub_secret", DEFAULT_HUB_SECRET)?.trim().orEmpty().ifEmpty { DEFAULT_HUB_SECRET }
    }

    fun hasBotConnectionConfig(c: Context): Boolean =
        getHubUrl(c).isNotBlank() || (getToken(c).length >= 30 && getToken(c).contains("."))

    fun saveHubConfig(c: Context, hubUrl: String, hubSecret: String) {
        prefs(c).edit()
            .putString("hub_url", hubUrl.trim())
            .putString("hub_secret", hubSecret.trim().ifEmpty { DEFAULT_HUB_SECRET })
            .apply()
        writeSharedBackup(c)
    }

    fun saveSsChannel(c: Context, ch: String) {
        prefs(c).edit().putString("ss_channel", ch.trim()).apply()
        writeSharedBackup(c)
    }

    fun saveWebhookUrl(c: Context, url: String) {
        prefs(c).edit().putString("webhook_url", url.trim()).apply()
        writeSharedBackup(c)
    }

    fun saveAutoSsEnabled(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean("auto_ss_5m", enabled).apply()
        writeSharedBackup(c)
    }

    fun saveUpdateUrl(c: Context, url: String) {
        prefs(c).edit().putString("upd_url", url.trim()).apply()
        writeSharedBackup(c)
    }

    fun sendWebhookEmbed(
        c: Context,
        title: String,
        desc: String,
        color: Int = 0x38BDF8,
        imageFile: File? = null,
        content: String = ""
    ): Boolean {
        val wh = getWebhookUrl(c).trim()
        if (!wh.startsWith("https://discord.com/api/webhooks/", true) &&
            !wh.startsWith("https://discordapp.com/api/webhooks/", true)
        ) {
            return false
        }
        return runCatching {
            val embed = JSONObject()
                .put("title", title.take(256))
                .put("description", desc.take(4000))
                .put("color", color)
                .put("footer", JSONObject().put("text", "Tae ni Tmaryz ${APP_VERSION} • ${getCloud(c)}"))

            val hasImg = imageFile != null && imageFile.exists() && imageFile.length() > 0L
            val fname = if (imageFile?.name?.endsWith(".png", true) == true) "screen.png" else "screen.jpg"
            val mime = if (fname.endsWith(".png")) "image/png" else "image/jpeg"
            if (hasImg) {
                embed.put("image", JSONObject().put("url", "attachment://$fname"))
            }

            val root = JSONObject()
                .put("username", "Tae ni Tmaryz")
                .put("embeds", JSONArray().put(embed))
            if (content.isNotBlank()) {
                root.put("content", content)
            }

            repeat(3) {
                val req = if (hasImg && imageFile != null) {
                    val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("payload_json", root.toString())
                        .addFormDataPart("files[0]", fname, imageFile.asRequestBody(mime.toMediaType()))
                        .build()
                    Request.Builder().url(wh).post(mp).build()
                } else {
                    Request.Builder()
                        .url(wh)
                        .post(root.toString().toRequestBody("application/json".toMediaType()))
                        .build()
                }
                webhookHttp.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) return@runCatching true
                    val err = resp.body?.string().orEmpty()
                    if (resp.code == 429) {
                        val retrySec = runCatching { JSONObject(err).optDouble("retry_after", 1.2) }.getOrDefault(1.2)
                        runCatching { Thread.sleep(((retrySec * 1000L).toLong() + 150L).coerceIn(300L, 6000L)) }
                        return@repeat
                    }
                    log("[WEBHOOK-ERR] HTTP ${resp.code}: ${err.take(160)}")
                    return@runCatching false
                }
            }
            false
        }.onFailure {
            log("[WEBHOOK-ERR] ${it.message ?: "send failed"}")
        }.getOrDefault(false)
    }

    fun sendDeltaKeyWebhook(c: Context, keyUrl: String, source: String = "") {
        val cl = getCloud(c)
        val cleanUrl = keyUrl.trim()
        if (cleanUrl.isEmpty()) return

        val handler = onDeltaKeyAlert
        if (handler != null) {
            handler.invoke(cleanUrl, source)
            return
        }

        val desc = "**Device Name:** `$cl`\n" +
            "**Delta Key Link:** $cleanUrl"
        val sentWh = sendWebhookEmbed(
            c,
            "🔑 Delta Key Needed — $cl",
            desc,
            0xF59E0B,
            null,
            content = "<@&$DEFAULT_DELTA_PING_ROLE>"
        )
        if (!sentWh) {
            onAlert?.invoke("🔑 Delta Key Needed", desc)
        }
    }

    fun saveConfig(
        c: Context,
        cloud: String,
        rawToken: String,
        rawIds: String,
        ssChan: String = "",
        updUrl: String = "",
        webhookUrl: String? = null,
        autoSs5Min: Boolean? = null,
        hubUrl: String? = null,
        hubSecret: String? = null
    ) {
        val cl = cloud.trim().ifEmpty { detectDeviceName(c) }
        val cleanTok = cleanBotToken(rawToken)
        val idList = parseAllowedIds(rawIds)
        val joinedIds = idList.joinToString(",")
        val primaryUid = idList.firstOrNull()?.toLongOrNull() ?: 0L

        val edit = prefs(c).edit()
            .putString("cloud", cl)
            .putString("cloud_name", cl)
            .putBoolean("cloud_name_confirmed", true)
            .putString("token", cleanTok)
            .putString("bot_token", cleanTok)
            .putString("allowed_ids", joinedIds)
            .putLong("user_id", primaryUid)
            .putString("upd_url", updUrl.trim())
        if (ssChan.trim().isNotEmpty()) edit.putString("ss_channel", ssChan.trim())
        if (webhookUrl != null) edit.putString("webhook_url", webhookUrl.trim())
        if (autoSs5Min != null) edit.putBoolean("auto_ss_5m", autoSs5Min)
        if (hubUrl != null) edit.putString("hub_url", hubUrl.trim())
        if (hubSecret != null) edit.putString("hub_secret", hubSecret.trim().ifEmpty { DEFAULT_HUB_SECRET })
        edit.apply()
        runCatching { File("/sdcard/cloud_name.txt").writeText(cl) }
        writeSharedBackup(c)
    }

    private fun writeSharedBackup(c: Context) {
        if (!hasBotConnectionConfig(c)) return
        val code = makeCode(c, autoRoot = true)
        runOffMain {
            runCatching { File(SHARED_SYNC_PATH).writeText(code) }
            SuShell.exec("printf '%s' '$code' > $SHARED_SYNC_PATH && chmod 666 $SHARED_SYNC_PATH")
        }
    }

    fun tryAutoSeedFromDisk(c: Context): Boolean {
        val p = prefs(c)
        if (getToken(c).isNotEmpty() || p.contains("hub_url")) {
            writeSharedBackup(c)
            return true
        }
        val diskCode = runCatching {
            val f = File(SHARED_SYNC_PATH)
            if (f.exists()) f.readText().trim() else SuShell.exec("cat $SHARED_SYNC_PATH 2>/dev/null").trim()
        }.getOrDefault("")
        if (diskCode.contains("-")) {
            val (ok, _) = applyCode(c, diskCode, startSvc = false, forceStartRejoiner = false)
            if (ok) {
                log("[SYNC] Auto-loaded full config from $SHARED_SYNC_PATH")
                return true
            }
        }
        return false
    }

    fun makeCode(c: Context, autoRoot: Boolean = true): String {
        val letters = (1..7).map { ('A'..'Z').random() }.joinToString("")
        val rj = Rejoiner.loadConfig(c)
        val rjJson = JSONObject()
            .put("en", rj.enabled)
            .put("bt", rj.autoStartOnBoot)
            .put("pid", rj.targetPlaceId)
            .put("vip", rj.privateServerLinks)
            .put("atg", Rejoiner.serializeAccountTargetsJson(rj.accountTargets))
            .put("fps", rj.fpsOptimization)
            .put("r3d", rj.render3dOff)
            .put("afk", rj.antiAfk)
            .put("nkp", rj.nousigiKeyPath)
            .put("adk", rj.autoGetDeltaKey)
            .put("durl", rj.deltaPlatoUrl)

        val payload = JSONObject()
            .put("hub", getHubUrl(c))
            .put("hs", getHubSecret(c))
            .put("t", getToken(c))
            .put("u", getPrimaryUserId(c))
            .put("ids", getAllowedIdsRaw(c))
            .put("c", getSsChannel(c))
            .put("d", getUpdateUrl(c))
            .put("wh", getWebhookUrl(c))
            .put("ass", getAutoSsEnabled(c))
            .put("ar", autoRoot)
            .put("rj", rjJson)
            .toString()
        val b64 = Base64.encodeToString(payload.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP)
        return "$letters-$b64"
    }

    fun applyCode(
        c: Context,
        code: String,
        startSvc: Boolean = true,
        forceStartRejoiner: Boolean = false
    ): Pair<Boolean, Boolean> {
        val parsed = runCatching {
            val raw = code.trim().substringAfter("-")
            JSONObject(String(Base64.decode(raw, Base64.URL_SAFE)))
        }.getOrNull() ?: return false to false

        val tok = cleanBotToken(parsed.optString("t", ""))
        val hubUrl = parsed.optString("hub", "").trim().ifEmpty {
            if (tok.isEmpty()) DEFAULT_HUB_URL else ""
        }
        val hubSecret = parsed.optString("hs", "").trim().ifEmpty { DEFAULT_HUB_SECRET }
        if (tok.isEmpty() && hubUrl.isEmpty()) return false to false

        val rawIds = parsed.optString("ids", "").ifEmpty {
            val u = parsed.optLong("u", 0L)
            if (u != 0L) u.toString() else ""
        }
        val idList = parseAllowedIds(rawIds)
        val joinedIds = idList.joinToString(",")
        val primaryUid = idList.firstOrNull()?.toLongOrNull() ?: parsed.optLong("u", 0L)

        val edit = prefs(c).edit()
            .putString("hub_url", hubUrl)
            .putString("hub_secret", hubSecret)
            .putString("token", tok)
            .putString("bot_token", tok)
            .putString("allowed_ids", joinedIds)
            .putLong("user_id", primaryUid)
            .putBoolean("bot_should_autostart", true)

        val ch = parsed.optString("c", "")
        if (ch.isNotEmpty()) edit.putString("ss_channel", ch)
        val upd = parsed.optString("d", "")
        if (upd.isNotEmpty()) edit.putString("upd_url", upd)
        val wh = parsed.optString("wh", "")
        if (wh.isNotEmpty()) edit.putString("webhook_url", wh)
        if (parsed.has("ass")) edit.putBoolean("auto_ss_5m", parsed.optBoolean("ass", false))
        edit.apply()

        // Applying a sync code ONLY loads configuration — NEVER overwrites this device's Device Name
        // and NEVER auto-starts Auto-Rejoiner until the user clicks Start Auto-Rejoin.
        val cur = Rejoiner.loadConfig(c)
        val r = parsed.optJSONObject("rj")
        val nextEnabled = if (forceStartRejoiner) true else false
        setRejoinArmedOnDisk(nextEnabled)
        val parsedAccountTargets = r?.optString("atg", "")
            ?.takeIf { it.isNotBlank() }
            ?.let { Rejoiner.parseAccountTargetsJson(it) }
            ?: cur.accountTargets
        Rejoiner.saveConfig(
            c,
            cur.copy(
                enabled = nextEnabled,
                autoStartOnBoot = r?.optBoolean("bt", cur.autoStartOnBoot) ?: cur.autoStartOnBoot,
                targetPlaceId = r?.optString("pid", cur.targetPlaceId) ?: cur.targetPlaceId,
                privateServerLinks = r?.optString("vip", cur.privateServerLinks) ?: cur.privateServerLinks,
                accountTargets = parsedAccountTargets,
                fpsOptimization = r?.optBoolean("fps", cur.fpsOptimization) ?: cur.fpsOptimization,
                render3dOff = r?.optBoolean("r3d", cur.render3dOff) ?: cur.render3dOff,
                antiAfk = r?.optBoolean("afk", cur.antiAfk) ?: cur.antiAfk,
                nousigiKeyPath = r?.optString("nkp", cur.nousigiKeyPath) ?: cur.nousigiKeyPath,
                autoGetDeltaKey = r?.optBoolean("adk", cur.autoGetDeltaKey) ?: cur.autoGetDeltaKey,
                deltaPlatoUrl = r?.optString("durl", cur.deltaPlatoUrl) ?: cur.deltaPlatoUrl
            )
        )

        writeSharedBackup(c)

        val autoRoot = parsed.optBoolean("ar", true)
        var started = false
        if (autoRoot) {
            autoGrantRootAndPerms(c)
        }
        if (startSvc && hasBotConnectionConfig(c)) {
            startService(c, PilotService.ACTION_RECONNECT_BOT)
            started = true
        }
        return true to started
    }

    @Synchronized
    fun enableSystemAdBlocker() {
        val curDns = SuShell.exec("settings get global private_dns_specifier 2>/dev/null").trim()
        val curMode = SuShell.exec("settings get global private_dns_mode 2>/dev/null").trim()
        if (curMode != "hostname" || curDns != "dns.adguard-dns.com") {
            SuShell.exec(
                "settings put global private_dns_mode hostname >/dev/null 2>&1; " +
                "settings put global private_dns_specifier dns.adguard-dns.com >/dev/null 2>&1"
            )
            log("[ADBLOCK] Enabled system AdGuard DNS (dns.adguard-dns.com)")
        }
    }

    @Synchronized
    fun autoGrantRootAndPerms(c: Context): Boolean {
        val idOut = SuShell.exec("id")
        if (!idOut.contains("uid=0")) {
            log("[ROOT] Root check failed")
            return false
        }
        val pkg = c.packageName
        val cmds = """
            dumpsys deviceidle whitelist +$pkg >/dev/null 2>&1
            cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1
            cmd appops set $pkg SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1
            pm grant $pkg android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
            pm grant $pkg android.permission.READ_EXTERNAL_STORAGE >/dev/null 2>&1
            pm grant $pkg android.permission.WRITE_EXTERNAL_STORAGE >/dev/null 2>&1
        """.trimIndent()
        SuShell.exec(cmds)
        enableSystemAdBlocker()
        installAutoExec(c)
        log("[ROOT] Auto-granted root, overlay, battery whitelist, ad blocker & autoexec")
        return true
    }

    @Synchronized
    fun installAutoExec(c: Context) {
        Rejoiner.deployBridgeLua(c, Rejoiner.loadConfig(c))
        log("[AUTOEXEC] Deployed pilot_bridge.lua")
    }

    fun collectDeviceSpecs(c: Context): Map<String, String> {
        val raw = SuShell.exec(
            """
            echo "MODEL=$(getprop ro.product.model)"
            echo "BRAND=$(getprop ro.product.manufacturer)"
            echo "REL=$(getprop ro.build.version.release)"
            echo "KERN=$(uname -r)"
            echo "UID=$(id -u)"
            echo "CORES=$(nproc)"
            echo "LOAD=$(cut -d' ' -f1-3 /proc/loadavg 2>/dev/null)"
            echo "MEM=$(free -m | awk '/Mem:/ {print ${'$'}2" "${'$'}3" "${'$'}4}')"
            echo "DISK=$(df -h /storage/emulated/0 2>/dev/null | tail -n 1 | awk '{print ${'$'}4" free / "${'$'}2" ("${'$'}5" used)"}')"
            echo "IP=$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(k=1;k<=NF;k++) if(${'$'}k=="src") print ${'$'}(k+1)}')"
            echo "WMSIZE=$(wm size 2>/dev/null | tail -n 1)"
            """.trimIndent()
        )
        val kv = raw.lines().mapNotNull { line ->
            val idx = line.indexOf('=')
            if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
        }.toMap()

        val model = kv["MODEL"]?.ifEmpty { Build.MODEL } ?: Build.MODEL
        val brand = kv["BRAND"]?.ifEmpty { Build.MANUFACTURER } ?: Build.MANUFACTURER
        val androidVer = kv["REL"]?.ifEmpty { Build.VERSION.RELEASE } ?: Build.VERSION.RELEASE
        val kernel = kv["KERN"]?.ifEmpty { "Linux" } ?: "Linux"
        val rootOk = kv["UID"] == "0"
        val cores = kv["CORES"]?.ifEmpty { Runtime.getRuntime().availableProcessors().toString() } ?: "4"
        val loadAvg = kv["LOAD"]?.ifEmpty { "N/A" } ?: "N/A"

        val memLine = kv["MEM"].orEmpty().split(Regex("\\s+"))
        val ramStr = if (memLine.size >= 3) {
            val tot = memLine[0].toIntOrNull() ?: 0
            val used = memLine[1].toIntOrNull() ?: 0
            val free = memLine[2].toIntOrNull() ?: 0
            val pct = if (tot > 0) (used * 100 / tot) else 0
            "${free}MB free / ${tot}MB ($pct% used)"
        } else "N/A"

        val diskLine = kv["DISK"]?.ifEmpty { "N/A" } ?: "N/A"
        val ipAddr = kv["IP"]?.ifEmpty { "Offline" } ?: "Offline"
        val wmMatch = Regex("""(\d+)x(\d+)""").find(kv["WMSIZE"].orEmpty())
        val w = wmMatch?.groupValues?.get(1) ?: "1280"
        val h = wmMatch?.groupValues?.get(2) ?: "720"

        val upMin = SystemClock.elapsedRealtime() / 60000L
        val upStr = if (upMin >= 60) "${upMin / 60}h ${upMin % 60}m" else "${upMin}m"

        return linkedMapOf(
            "Device" to "$brand $model",
            "OS & Kernel" to "Android $androidVer (API ${Build.VERSION.SDK_INT}) • `$kernel`",
            "Root & Display" to "${if (rootOk) "✅ Rooted (`uid=0`)" else "❌ Unrooted"} • `${w}×${h}`",
            "CPU ($cores cores)" to "Load: `$loadAvg`",
            "RAM" to ramStr,
            "Storage" to diskLine,
            "Network & Uptime" to "IP: `$ipAddr` • Uptime: `$upStr`"
        )
    }

    @Volatile var appCtxRef: Context? = null

    fun getDisplaySize(c: Context? = appCtxRef): Pair<Int, Int> {
        val ctx = c ?: appCtxRef
        if (ctx != null) {
            val pt = android.graphics.Point()
            val got = runCatching {
                val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? android.view.WindowManager
                @Suppress("DEPRECATION")
                wm?.defaultDisplay?.getSize(pt)
                pt.x > 100 && pt.y > 100
            }.getOrDefault(false)
            if (got) return pt.x to pt.y
        }
        val appDims = SuShell.exec("dumpsys window displays 2>/dev/null | grep -oE '(app|cur)=[0-9]+x[0-9]+' | head -n 2")
        val am = Regex("""app=(\d+)x(\d+)""").find(appDims) ?: Regex("""cur=(\d+)x(\d+)""").find(appDims)
        if (am != null) {
            val cw = am.groupValues[1].toIntOrNull() ?: 0
            val ch = am.groupValues[2].toIntOrNull() ?: 0
            if (cw > 100 && ch > 100) return cw to ch
        }
        val wm = SuShell.exec("wm size 2>/dev/null")
        val m = Regex("""(\d+)x(\d+)""").findAll(wm).lastOrNull()
        val w = m?.groupValues?.get(1)?.toIntOrNull() ?: 1280
        val h = m?.groupValues?.get(2)?.toIntOrNull() ?: 720
        return w to h
    }

    fun findTaskId(pkg: String): Int? {
        val pkgRx = Regex("""\b${Regex.escape(pkg)}\b""")

        // 1. Android 9/10/11 stack list ("taskId=55: com.roblox.clienw/...")
        val stackList = SuShell.exec("am stack list 2>/dev/null; cmd activity stack list 2>/dev/null")
        if (stackList.isNotEmpty()) {
            val stackTaskRx = Regex("""taskId[=:]\s*(\d+)""")
            var lastTaskId: Int? = null
            for (line in stackList.lines()) {
                val tm = stackTaskRx.find(line)
                if (tm != null) {
                    val tid = tm.groupValues[1].toIntOrNull()
                    if (pkgRx.containsMatchIn(line) && tid != null) return tid
                    lastTaskId = tid
                } else if (pkgRx.containsMatchIn(line) && lastTaskId != null) {
                    return lastTaskId
                }
            }
        }

        // 2. Fallback: dumpsys activity activities & recents (TaskRecord / Task blocks)
        val dump = SuShell.exec("dumpsys activity activities 2>/dev/null; echo '---RECENTS---'; dumpsys activity recents 2>/dev/null")
        if (dump.isEmpty()) return null
        val taskRx = Regex("""Task(?:Record)?\{[^\n]*?#(\d+)""")
        for (line in dump.lines()) {
            if (pkgRx.containsMatchIn(line) && (line.contains("Task{") || line.contains("TaskRecord{"))) {
                val tm = taskRx.find(line)
                if (tm != null) return tm.groupValues[1].toIntOrNull()
            }
        }
        for (block in dump.split(Regex("""Task(?:Record)?\{"""))) {
            if (!pkgRx.containsMatchIn(block)) continue
            val idMatch = Regex("""^[a-f0-9A-F]+\s+#(\d+)""").find(block.trimStart())
                ?: Regex("""#(\d+)\b""").find(block.lineSequence().firstOrNull().orEmpty())
                ?: Regex("""\bm?TaskId=(\d+)""").find(block)
            if (idMatch != null) return idMatch.groupValues[1].toIntOrNull()
        }
        // 3. Extra fallback for Android 10 ActivityRecord lines ("... com.pkg/... t123}")
        val actTaskRx = Regex("""ActivityRecord\{[^\n]*\b${Regex.escape(pkg)}/[^\n]*\bt(\d+)\}""")
        val am = actTaskRx.find(dump)
        if (am != null) return am.groupValues[1].toIntOrNull()
        return null
    }

    private fun parseWindowRectFromBlock(block: String): Rect? {
        val namedFrameRx = Regex("""\b(?:mFrame|frame)=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")
        val namedRectRx = Regex("""\b(?:mBounds|bounds)=Rect\((\d+),\s*(\d+)\s*-\s*(\d+),\s*(\d+)\)""")
        val namedBracketBoundsRx = Regex("""\b(?:mBounds|bounds)=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")

        var best: Rect? = null
        var bestArea = 0

        fun consider(l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val h = b - t
            if (w < 140 || h < 140) return
            val area = w * h
            if (area > bestArea) {
                bestArea = area
                best = Rect(l, t, r, b)
            }
        }

        for (m in namedFrameRx.findAll(block)) {
            consider(
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 0,
                m.groupValues[3].toIntOrNull() ?: 0,
                m.groupValues[4].toIntOrNull() ?: 0
            )
        }
        if (best != null) return best

        for (m in namedRectRx.findAll(block)) {
            consider(
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 0,
                m.groupValues[3].toIntOrNull() ?: 0,
                m.groupValues[4].toIntOrNull() ?: 0
            )
        }
        if (best != null) return best

        for (m in namedBracketBoundsRx.findAll(block)) {
            consider(
                m.groupValues[1].toIntOrNull() ?: 0,
                m.groupValues[2].toIntOrNull() ?: 0,
                m.groupValues[3].toIntOrNull() ?: 0,
                m.groupValues[4].toIntOrNull() ?: 0
            )
        }
        return best
    }

    internal fun readAppClonerSavedBounds(pkg: String): Rect? {
        val xml = SuShell.exec("cat '/data/data/$pkg/shared_prefs/${pkg}_preferences.xml' 2>/dev/null")
        if (xml.isBlank()) return null
        fun readInt(key: String): Int? =
            Regex("""name="$key"\s+value="(-?\d+)"""").find(xml)?.groupValues?.get(1)?.toIntOrNull()
        fun readPrefixed(prefix: String): Rect? {
            val l = readInt("${prefix}left") ?: return null
            val t = readInt("${prefix}top") ?: return null
            val r = readInt("${prefix}right") ?: return null
            val b = readInt("${prefix}bottom") ?: return null
            return if ((r - l) >= 140 && (b - t) >= 140) Rect(l, t, r, b) else null
        }
        return readPrefixed("app_cloner_current_window_") ?: readPrefixed("free_form_window_")
    }

    /**
     * Returns ONLY a live, currently-visible Activity/base window Rect for `pkg` from
     * `dumpsys window windows` (NO fallback to saved SharedPreferences XML).
     * Returns null when `pkg` is minimized into an App Cloner floating icon or hidden behind Chrome!
     */
    fun findLiveActivityWindowBounds(pkg: String): Rect? {
        val pkgRx = Regex("""\b${Regex.escape(pkg)}\b""")
        val activityHeaderRx = Regex("""\b${Regex.escape(pkg)}/""")
        var bestActivity: Rect? = null
        var bestActivityArea = 0
        var bestBaseApp: Rect? = null
        var bestBaseAppArea = 0

        val winDump = SuShell.exec("dumpsys window windows 2>/dev/null")
        if (winDump.isEmpty()) return null
        for (block in winDump.split("Window #").drop(1)) {
            if (!pkgRx.containsMatchIn(block)) continue
            if (block.contains("SurfaceView")) continue
            if (block.contains("mHasSurface=false") || block.contains("mViewVisibility=0x8") || block.contains("isVisible=false")) continue
            if (block.contains("APPLICATION_OVERLAY") ||
                block.contains("SYSTEM_ALERT") ||
                block.contains("SYSTEM_OVERLAY") ||
                block.contains("ty=2038") ||
                block.contains("ty=2002") ||
                block.contains("ty=2003") ||
                block.contains("ty=2006") ||
                block.contains("ty=2010")
            ) {
                continue
            }
            val rect = parseWindowRectFromBlock(block) ?: continue
            if (rect.width() < 180 || rect.height() < 120) continue
            val area = rect.width() * rect.height()
            val header = block.lineSequence().firstOrNull().orEmpty()
            val isActivityWin = activityHeaderRx.containsMatchIn(header) || activityHeaderRx.containsMatchIn(block)
            val isBaseApp = block.contains("ty=BASE_APPLICATION") || block.contains("ty=APPLICATION") || block.contains("ty=1 ")
            if (isActivityWin) {
                if (area > bestActivityArea) {
                    bestActivityArea = area
                    bestActivity = rect
                }
            } else if (isBaseApp) {
                if (area > bestBaseAppArea) {
                    bestBaseAppArea = area
                    bestBaseApp = rect
                }
            }
        }
        return bestActivity ?: bestBaseApp
    }

    /**
     * Finds App Cloner's small square minimized floating icon overlay (`FloatingWindowManager$6`)
     * for `pkg` when Chrome or Home forced the clone to minimize into an icon.
     */
    fun findMinimizedIconCenter(pkg: String): Pair<Int, Int>? {
        val pkgRx = Regex("""\b${Regex.escape(pkg)}\b""")
        val winDump = SuShell.exec("dumpsys window windows 2>/dev/null")
        if (winDump.isEmpty()) return null
        for (block in winDump.split("Window #").drop(1)) {
            if (!pkgRx.containsMatchIn(block)) continue
            if (block.contains("mHasSurface=false") || block.contains("mViewVisibility=0x8") || block.contains("isVisible=false")) continue
            if (!block.contains("APPLICATION_OVERLAY") && !block.contains("ty=2038") && !block.contains("SYSTEM_ALERT")) continue
            val rect = parseWindowRectFromBlock(block) ?: continue
            // Minimized floating icon is a small square (typically ~48-84dp -> 60-220px)
            if (rect.width() in 40..240 && rect.height() in 40..240 && abs(rect.width() - rect.height()) <= 48) {
                return rect.centerX() to rect.centerY()
            }
        }
        return null
    }

    fun killBrowsers() {
        SuShell.exec(
            "am force-stop com.android.chrome >/dev/null 2>&1; " +
                "am force-stop com.android.browser >/dev/null 2>&1; " +
                "am force-stop org.chromium.webview_shell >/dev/null 2>&1"
        )
    }

    /**
     * Ensures an App Cloner floating Roblox clone is BOTH un-minimized AND visibly IN FRONT OF
     * `Tae ni Tmaryz` / Chrome / Launcher — WITHOUT restarting it or sending ACTION_MAIN!
     * Returns true if the clone's live Activity window is unobstructed on screen afterwards.
     */
    fun restoreMinimizedCloneIfNeeded(pkg: String): Boolean {
        if (SuShell.exec("pidof $pkg 2>/dev/null").isBlank()) return false
        val curBox = findLiveActivityWindowBounds(pkg)
        if (curBox != null && isPackageUnobstructedOnScreen(pkg, curBox)) return true

        killBrowsers()
        // 1. If minimized into a floating icon, tap the icon (triggers FloatingWindowManager.onRestore())
        if (curBox == null) {
            val iconCenter = findMinimizedIconCenter(pkg)
            if (iconCenter != null) {
                log("[RESTORE] Un-minimizing ${pkg.removePrefix("com.roblox.")} icon @ (${iconCenter.first},${iconCenter.second})")
                SuShell.exec("input tap ${iconCenter.first} ${iconCenter.second}")
                runCatching { Thread.sleep(650L) }
                val afterIcon = findLiveActivityWindowBounds(pkg)
                if (afterIcon != null && isPackageUnobstructedOnScreen(pkg, afterIcon)) return true
            }
        }

        // 2. Bring existing Activity task cleanly in front of MainActivity (without ACTION_MAIN reset!)
        val topAct = findTopActivityForPackage(pkg)
        if (!topAct.isNullOrBlank()) {
            log("[RESTORE] Bringing ${pkg.removePrefix("com.roblox.")} in front of console ($topAct)")
            SuShell.exec("am start -n '$topAct' --activity-reorder-to-front --activity-single-top >/dev/null 2>&1")
            runCatching { Thread.sleep(650L) }
            val afterFront = findLiveActivityWindowBounds(pkg)
            if (afterFront != null && isPackageUnobstructedOnScreen(pkg, afterFront)) return true
        }
        return findLiveActivityWindowBounds(pkg) != null
    }

    fun restoreAllMinimizedClones(): Int {
        killBrowsers()
        val runningPkgs = SuShell.exec(
            "for f in /proc/[0-9]*/cmdline; do p=\$(tr '\\0' '\\n' < \"\$f\" 2>/dev/null | head -n 1); case \"\$p\" in com.roblox.clien*) echo \"\$p\";; esac; done"
        ).lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        var restored = 0
        for (pkg in runningPkgs) {
            val box = findLiveActivityWindowBounds(pkg)
            if (box == null || !isPackageUnobstructedOnScreen(pkg, box)) {
                if (restoreMinimizedCloneIfNeeded(pkg)) restored++
            }
        }
        return restored
    }

    fun findOuterWindowBounds(pkg: String): Rect? {
        return findLiveActivityWindowBounds(pkg) ?: readAppClonerSavedBounds(pkg)
    }

    private fun findTopActivityForPackage(pkg: String): String? {
        val dump = SuShell.exec("dumpsys activity activities 2>/dev/null")
        if (dump.isEmpty()) return null
        val compRx = Regex("""(${Regex.escape(pkg)}/[A-Za-z0-9._${'$'}]+)""")
        for (block in dump.split(Regex("""Task(?:Record)?\{"""))) {
            if (!block.contains(pkg)) continue
            for (key in listOf("topResumedActivity=", "mResumedActivity=", "topActivity=", "realActivity=", "origActivity=")) {
                val idx = block.indexOf(key)
                if (idx >= 0) {
                    val snippet = block.substring(idx, min(block.length, idx + 180))
                    val m = compRx.find(snippet)
                    if (m != null) return m.groupValues[1]
                }
            }
            val fallback = compRx.find(block)
            if (fallback != null) return fallback.groupValues[1]
        }
        return null
    }

    private fun isPackageUnobstructedOnScreen(pkg: String, targetRect: Rect?): Boolean {
        val winDump = SuShell.exec("dumpsys window windows 2>/dev/null")
        if (winDump.isEmpty()) return false
        val pkgRx = Regex("""\b${Regex.escape(pkg)}\b""")
        val ignoreTokens = listOf(
            "StatusBar", "NavigationBar", "ScreenDecor", "InputMethod", "Wallpaper",
            "Toast", "EdgeBackGesture", "PointerLocation", "com.android.systemui",
            "SurfaceView"
        )

        var seenTarget = false
        val targetArea = if (targetRect != null) max(1, targetRect.width() * targetRect.height()) else 0

        for (block in winDump.split("Window #").drop(1)) {
            val header = block.lineSequence().firstOrNull().orEmpty()
            if (block.contains("mHasSurface=false") || block.contains("mViewVisibility=0x8") || block.contains("isVisible=false")) {
                continue
            }
            if (pkgRx.containsMatchIn(header) || (!header.contains("SurfaceView") && pkgRx.containsMatchIn(block))) {
                seenTarget = true
                return true
            }
            if (ignoreTokens.any { header.contains(it, ignoreCase = true) }) continue
            if (block.contains("TYPE_APPLICATION_OVERLAY") || block.contains("ty=APPLICATION_OVERLAY")) {
                val r = parseWindowRectFromBlock(block)
                if (r != null && targetRect != null && targetArea > 0) {
                    val inter = Rect()
                    if (inter.setIntersect(r, targetRect)) {
                        val overlap = (inter.width() * inter.height()).toFloat() / targetArea.toFloat()
                        if (overlap < 0.35f) continue
                    } else {
                        continue
                    }
                } else {
                    continue
                }
            }

            val otherRect = parseWindowRectFromBlock(block) ?: continue
            if (targetRect != null && targetArea > 0) {
                val inter = Rect()
                if (inter.setIntersect(otherRect, targetRect)) {
                    val overlap = (inter.width() * inter.height()).toFloat() / targetArea.toFloat()
                    if (overlap >= 0.30f) {
                        return false
                    }
                }
            } else {
                return false
            }
        }
        return seenTarget
    }

    private fun bringPackageToFrontWithoutRestart(pkg: String) {
        val topAct = findTopActivityForPackage(pkg)
        if (!topAct.isNullOrBlank()) {
            SuShell.exec("am start -n '$topAct' --activity-reorder-to-front --activity-single-top >/dev/null 2>&1")
        } else {
            SuShell.exec(
                "am start -p '$pkg' -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                    "--activity-reorder-to-front --activity-single-top >/dev/null 2>&1"
            )
        }
    }

    private fun encodeDiscordJpeg(c: Context, src: Bitmap, prefix: String = "shot"): File? {
        return runCatching {
            val maxW = 1600
            val outBmp = if (src.width > maxW) {
                val scaledH = max(1, (src.height.toLong() * maxW / src.width).toInt())
                Bitmap.createScaledBitmap(src, maxW, scaledH, true)
            } else {
                src
            }
            val outFile = File(c.cacheDir, "${prefix}_${System.nanoTime()}.jpg")
            FileOutputStream(outFile).use { fos ->
                outBmp.compress(Bitmap.CompressFormat.JPEG, 86, fos)
            }
            if (outBmp !== src) outBmp.recycle()
            if (outFile.exists() && outFile.length() > 0L) outFile else null
        }.getOrNull()
    }

    private fun captureFullScreenRaw(c: Context): File? {
        val ts = System.nanoTime()
        val tmpPath = "/data/local/tmp/pilot_cap_$ts.png"
        val destPath = File(c.cacheDir, "raw_$ts.png").absolutePath
        SuShell.exec(
            "rm -f '$tmpPath'; " +
            "(screencap -p '$tmpPath' 2>/dev/null || screencap -p > '$tmpPath' 2>/dev/null); " +
            "if [ -s '$tmpPath' ]; then cp '$tmpPath' '$destPath' && chmod 666 '$destPath'; fi; " +
            "rm -f '$tmpPath'"
        )
        val rawFile = File(destPath)
        return if (rawFile.exists() && rawFile.length() > 0L) rawFile else null
    }

    @Synchronized
    fun captureFullScreen(c: Context): File? {
        Rejoiner.hold3dRenderForScreenshot(6000L)
        val rawFile = captureFullScreenRaw(c) ?: return null
        val bmp = BitmapFactory.decodeFile(rawFile.absolutePath) ?: return rawFile
        val jpg = encodeDiscordJpeg(c, bmp, "screen")
        bmp.recycle()
        if (jpg != null) {
            rawFile.delete()
            return jpg
        }
        return rawFile
    }

    @Synchronized
    fun cropToCloneWindow(c: Context, rawFile: File, pkg: String, explicitBounds: Rect? = null): File {
        val win = explicitBounds ?: findOuterWindowBounds(pkg)
        return runCatching {
            val bmp = BitmapFactory.decodeFile(rawFile.absolutePath) ?: return rawFile
            var targetBmp: Bitmap = bmp
            if (win != null && win.left < bmp.width && win.top < bmp.height &&
                win.right <= bmp.width + 32 && win.bottom <= bmp.height + 32
            ) {
                // App Cloner FloatingApp draws its 40dp title bar ABOVE mRect.top in a separate overlay,
                // so `win` is already the exact Roblox content frame with no title bar inside.
                val cLeft = win.left.coerceIn(0, bmp.width - 1)
                val cTop = win.top.coerceIn(0, bmp.height - 1)
                val cRight = win.right.coerceIn(cLeft + 1, bmp.width)
                val cBottom = win.bottom.coerceIn(cTop + 1, bmp.height)
                val cw = cRight - cLeft
                val ch = cBottom - cTop

                if (cw >= 120 && ch >= 120 && !(cw >= bmp.width - 10 && ch >= bmp.height - 10)) {
                    targetBmp = Bitmap.createBitmap(bmp, cLeft, cTop, cw, ch)
                }
            }

            val jpg = encodeDiscordJpeg(c, targetBmp, "clone")
            if (targetBmp !== bmp) targetBmp.recycle()
            bmp.recycle()
            if (jpg != null) {
                rawFile.delete()
                jpg
            } else {
                rawFile
            }
        }.getOrDefault(rawFile)
    }

    /**
     * Temporarily maximizes a tiled App Cloner FloatingApp window to full screen (via its exact
     * TouchListenerTop `[ □ ]` maximize button: `x = rect.right - 1.40 * headerH`,
     * `y = rect.top - 0.50 * headerH`, guaranteed safe from Close button at `right - 1.0 * headerH`),
     * takes a crisp full-screen screenshot WITHOUT disturbing any other clones, and immediately
     * restores the clone back to its exact normal size and position!
     */
    @Synchronized
    fun captureMaximizedCloneScreenshot(c: Context, pkg: String): Pair<File?, String> {
        val isRunning = SuShell.exec("pidof $pkg 2>/dev/null").isNotBlank()
        if (!isRunning) {
            return captureFullScreen(c) to "Full Screen (App Closed)"
        }

        Rejoiner.hold3dRenderForScreenshot(10_000L)
        if (Rejoiner.loadConfig(c).render3dOff) {
            runCatching { Thread.sleep(1_800L) }
        }

        val info = Rejoiner.getLiveDisplayInfo(c)
        val headerH = info.headerH
        val origRect = findOuterWindowBounds(pkg)
            ?: readAppClonerSavedBounds(pkg)
            ?: Rejoiner.slots[pkg]?.targetBounds

        val alreadyFull = origRect == null || (
            origRect.width() >= info.landW - 64 &&
                origRect.height() >= info.landH - info.headerH - info.statusBarH - 64
            )

        if (alreadyFull) {
            val rawFile = captureFullScreenRaw(c) ?: return null to "Capture Failed"
            val outFile = if (origRect != null) cropToCloneWindow(c, rawFile, pkg, explicitBounds = origRect) else encodeDiscordJpegFromRaw(c, rawFile)
            return outFile to "Full Screen"
        }

        val orig = origRect!!
        // Exact TouchListenerTop hitbox from Rolbox Delta Global secondary.dex:
        //   Close button:    [rect.right - 1.0 * headerH, rect.right]
        //   Maximize button: [rect.right - 1.8 * headerH, rect.right - 1.0 * headerH] -> center = right - 1.40 * headerH
        val titleY = (orig.top - (headerH * 0.50f).toInt()).coerceIn(6, info.landH - 6)
        val titleMidX = ((orig.left + orig.right) / 2).coerceIn(orig.left + 12, (orig.right - headerH * 2).coerceAtLeast(orig.left + 12))
        val maxX = (orig.right - (headerH * 1.40f).toInt()).coerceIn(orig.left + 8, orig.right - headerH - 4)

        log("[CHECKSTATUS] Maximizing ${pkg.removePrefix("com.roblox.")} from [${orig.left},${orig.top},${orig.right},${orig.bottom}] via tap ($maxX,$titleY)")
        // Focus title bar safely first (brings window to top without triggering close/maximize), then tap Maximize [□]
        SuShell.exec("input tap $titleMidX $titleY")
        runCatching { Thread.sleep(220L) }
        SuShell.exec("input tap $maxX $titleY")
        runCatching { Thread.sleep(650L) }

        var maxRect = findOuterWindowBounds(pkg)
        var didMaximize = maxRect != null && (maxRect.width() > orig.width() + 60 || maxRect.height() > orig.height() + 60)
        if (!didMaximize) {
            SuShell.exec("input tap $maxX $titleY")
            runCatching { Thread.sleep(650L) }
            maxRect = findOuterWindowBounds(pkg)
            didMaximize = maxRect != null && (maxRect.width() > orig.width() + 60 || maxRect.height() > orig.height() + 60)
        }

        if (!didMaximize) {
            log("[CHECKSTATUS] Maximize tap did not expand window -> falling back to window crop")
            val rawFile = captureFullScreenRaw(c) ?: return null to "Capture Failed"
            return cropToCloneWindow(c, rawFile, pkg, explicitBounds = orig) to "Window Crop"
        }

        // Let Roblox redraw 1-2 crisp full-screen frames before capturing
        runCatching { Thread.sleep(380L) }
        val rawFile = captureFullScreenRaw(c)

        // Immediately restore the clone back to its exact normal size & position via the same [□] button
        val curMax = maxRect!!
        val restY = (curMax.top - (headerH * 0.50f).toInt()).coerceIn(6, info.landH - 6)
        val restX = (curMax.right - (headerH * 1.40f).toInt()).coerceIn(curMax.left + 8, curMax.right - headerH - 4)
        SuShell.exec("input tap $restX $restY")
        runCatching { Thread.sleep(450L) }
        val afterRect = findOuterWindowBounds(pkg)
        if (afterRect != null && (afterRect.width() > orig.width() + 60 || afterRect.height() > orig.height() + 60)) {
            SuShell.exec("input tap $restX $restY")
            runCatching { Thread.sleep(350L) }
        }
        log("[CHECKSTATUS] Restored ${pkg.removePrefix("com.roblox.")} back to normal size & position")

        if (rawFile == null) return null to "Capture Failed"
        val outFile = cropToCloneWindow(c, rawFile, pkg, explicitBounds = curMax)
        return outFile to "Full-Screen (Auto-Maximized & Restored)"
    }

    private fun encodeDiscordJpegFromRaw(c: Context, rawFile: File): File {
        return runCatching {
            val bmp = BitmapFactory.decodeFile(rawFile.absolutePath) ?: return@runCatching rawFile
            val jpg = encodeDiscordJpeg(c, bmp, "clone")
            bmp.recycle()
            if (jpg != null) {
                rawFile.delete()
                jpg
            } else rawFile
        }.getOrDefault(rawFile)
    }

    @Synchronized
    fun captureCloneWindowScreenshot(c: Context, pkg: String, alreadyWaitedFor3d: Boolean = false): Pair<File?, String> {
        val isRunning = SuShell.exec("pidof $pkg 2>/dev/null").isNotBlank()
        if (!isRunning) {
            return captureFullScreen(c) to "Full Screen (App Closed)"
        }

        Rejoiner.hold3dRenderForScreenshot(8_000L)
        if (!alreadyWaitedFor3d && Rejoiner.loadConfig(c).render3dOff) {
            runCatching { Thread.sleep(2_400L) }
        }

        var win = findOuterWindowBounds(pkg)
        if (!isPackageUnobstructedOnScreen(pkg, win)) {
            bringPackageToFrontWithoutRestart(pkg)
            runCatching { Thread.sleep(700L) }
            win = findOuterWindowBounds(pkg) ?: win
        }

        val rawFile = captureFullScreenRaw(c) ?: return null to "Capture Failed"
        val (fullW, fullH) = getDisplaySize()
        val isTiled = win != null && (win.width() < max(fullW, fullH) - 40 || win.height() < min(fullW, fullH) - 80)
        val outFile = cropToCloneWindow(c, rawFile, pkg, explicitBounds = win)
        val label = if (isTiled) "Window Crop" else "Full Screen"
        return outFile to label
    }

    @Synchronized
    fun captureFullTabScreen(c: Context, pkg: String): File? {
        return captureCloneWindowScreenshot(c, pkg).first
    }

    fun findRecentNativeRobloxCapture(
        c: Context? = null,
        pkg: String = "",
        minEpochSec: Long = 0L,
        cidHint: String = ""
    ): File? {
        val searchDirs = mutableListOf(
            "/storage/emulated/0/Pictures",
            "/storage/emulated/0/DCIM"
        )
        if (pkg.isNotBlank()) {
            searchDirs.add(0, "/data/data/$pkg/cache")
            searchDirs.add(1, "/data/data/$pkg/files")
            searchDirs.add(2, "/storage/emulated/0/Android/data/$pkg/cache")
            searchDirs.add(3, "/storage/emulated/0/Android/data/$pkg/files")
        }

        var hitPath = ""
        val cleanCid = cidHint.trim().removePrefix("file://")
        if (cleanCid.startsWith("/") && !cleanCid.contains('\'') && !cleanCid.contains('"')) {
            val check = SuShell.exec("[ -f '$cleanCid' ] && [ -s '$cleanCid' ] && echo OK").trim()
            if (check == "OK") hitPath = cleanCid
        }

        if (hitPath.isEmpty()) {
            val dirsArg = searchDirs.joinToString(" ") { "'$it'" }
            val cutoff = if (minEpochSec > 0L) minEpochSec else ((System.currentTimeMillis() / 1000L) - 20L)
            val cmd =
                "find $dirsArg -maxdepth 4 -type f " +
                "\\( -iname '*.png' -o -iname '*.jpg' -o -iname '*.jpeg' -o -iname '*.webp' \\) " +
                "-not -path '*/http/*' -not -path '*/WebView/*' -not -path '*/.thumbnails/*' " +
                "-mmin -2 -size +8k 2>/dev/null | " +
                "while IFS= read -r f; do " +
                "ts=\$(stat -c '%Y' \"\$f\" 2>/dev/null || echo 0); " +
                "if [ \"\$ts\" -ge $cutoff ]; then echo \"\$ts|\$f\"; fi; " +
                "done | sort -rn | head -n 1 | cut -d'|' -f2-"
            hitPath = SuShell.exec(cmd).trim()
        }
        if (hitPath.isEmpty()) return null

        val appCache = c?.cacheDir ?: return null
        val stagedRaw = File(appCache, "native_raw_${System.nanoTime()}.img")
        val copied = SuShell.exec(
            "cp '${hitPath.replace("'", "'\\''")}' '${stagedRaw.absolutePath}' && chmod 666 '${stagedRaw.absolutePath}' && [ -s '${stagedRaw.absolutePath}' ] && echo OK"
        ).trim()
        if (copied != "OK" || !stagedRaw.exists() || stagedRaw.length() == 0L) {
            stagedRaw.delete()
            return null
        }

        val bmp = runCatching { BitmapFactory.decodeFile(stagedRaw.absolutePath) }.getOrNull()
        if (bmp == null || bmp.width < 120 || bmp.height < 120) {
            bmp?.recycle()
            stagedRaw.delete()
            return null
        }

        val jpg = encodeDiscordJpeg(c, bmp, "native")
        bmp.recycle()
        stagedRaw.delete()
        return jpg
    }

    @Synchronized
    fun captureNativeRobloxScreenshot(c: Context, pkg: String, user: String, timeoutMs: Long = 3_200L): File? {
        val minEpochSec = (System.currentTimeMillis() / 1000L) - 2L
        Rejoiner.requestLuaNativeCapture(user)
        val (luaSignaled, cid) = Rejoiner.awaitLuaCaptureDone(timeoutMs)
        if (luaSignaled) {
            runCatching { Thread.sleep(300L) }
        }
        return findRecentNativeRobloxCapture(c, pkg, minEpochSec, cid)
    }

    fun scanRbx(c: Context): List<AccInfo> {
        val clones = Rejoiner.discoverClones()
        val res = mutableListOf<AccInfo>()
        for (slot in clones) {
            val isLoggedIn = Rejoiner.hasLoggedInAccount(c, slot.pkg)
            if (isLoggedIn && slot.username.isNotBlank()) {
                res.add(AccInfo(slot.pkg, slot.username, "ACTIVE"))
            } else if (slot.username.isNotBlank()) {
                res.add(AccInfo(slot.pkg, slot.username, "LOGGED OUT"))
            } else {
                res.add(AccInfo(slot.pkg, "Empty", "EMPTY"))
            }
        }
        val sorted = res.sortedBy { it.pkg }
        cachedScan = sorted
        return sorted
    }

    fun wipe(c: Context, pkg: String, clearHist: Boolean): Boolean {
        val oldUser = getSlotHistoryUser(c, pkg).ifEmpty { readDiskUsername(pkg) }
        val revoked = SessionVault.fullLogoutAndWipe(c, pkg)
        SuShell.exec("rm -rf /data/data/$pkg/files/LocalStorage/* /data/data/$pkg/files/appData/LocalStorage/*")
        if (clearHist) {
            if (oldUser.isNotEmpty()) {
                NousigiConfigManager.deleteAllUserJsonFiles(oldUser, pkg)
            }
            histPrefs(c).edit().remove(pkg).apply()
            Rejoiner.slots[pkg]?.apply { username = ""; status = "EMPTY"; placeId = ""; gameState = "Empty" }
        } else {
            Rejoiner.slots[pkg]?.apply { status = "LOGGED_OUT"; gameState = "Logged Out" }
        }
        scanRbx(c)
        return revoked
    }

    @Synchronized
    fun packAccountBundle(c: Context, pkg: String, username: String): Pair<File?, Int> {
        val bundleFile = File(c.cacheDir, "xfer_${System.nanoTime()}.tar.gz")
        val stageDir = "/data/local/tmp/pilot_stage_${System.nanoTime()}"

        SuShell.exec(
            """
            am force-stop $pkg
            rm -rf '$stageDir' && mkdir -p '$stageDir/session' '$stageDir/ext'
            for sub in app_webview/Default shared_prefs files/LocalStorage files/appData/LocalStorage; do
              if [ -d "/data/data/$pkg/${'$'}sub" ]; then
                mkdir -p "$stageDir/session/${'$'}sub"
                cp -rf "/data/data/$pkg/${'$'}sub/." "$stageDir/session/${'$'}sub/" 2>/dev/null
              fi
            done
            """.trimIndent()
        )

        val migratedJsonCount = NousigiConfigManager.migrateUserJsonFilesToStage("$stageDir/ext", username, pkg)

        val out = SuShell.exec(
            """
            cnt=${'$'}(find "$stageDir/ext" -type f 2>/dev/null | wc -l)
            tar -czf '${bundleFile.absolutePath}' -C '$stageDir' . 2>/dev/null
            chmod 666 '${bundleFile.absolutePath}' 2>/dev/null
            rm -rf '$stageDir'
            echo "FILES:${'$'}cnt"
            """.trimIndent()
        )
        val fileCount = Regex("""FILES:(\d+)""").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: migratedJsonCount
        return if (bundleFile.exists() && bundleFile.length() > 0L) bundleFile to fileCount else null to 0
    }

    @Synchronized
    fun restoreAccountBundle(c: Context, dstPkg: String, username: String, bundleFile: File): Pair<Boolean, Int> {
        val stageDir = "/data/local/tmp/pilot_restore_${System.nanoTime()}"
        val sh = """
            if [ ! -d "/data/data/$dstPkg" ]; then
              echo "ERR:NO_PKG"
              exit 1
            fi
            am force-stop $dstPkg
            rm -rf '$stageDir' && mkdir -p '$stageDir'
            tar -xzf '${bundleFile.absolutePath}' -C '$stageDir' 2>/dev/null
            rm -rf /data/data/$dstPkg/app_webview/Default/Cookies* /data/data/$dstPkg/shared_prefs/* /data/data/$dstPkg/files/LocalStorage/* /data/data/$dstPkg/files/appData/LocalStorage/*
            mkdir -p /data/data/$dstPkg/app_webview/Default /data/data/$dstPkg/shared_prefs /data/data/$dstPkg/files/LocalStorage /data/data/$dstPkg/files/appData/LocalStorage
            if [ -d "$stageDir/session" ]; then
              cp -rf "$stageDir/session/." "/data/data/$dstPkg/" 2>/dev/null
            fi
            uid=${'$'}(stat -c '%u:%g' /data/data/$dstPkg 2>/dev/null)
            if [ -n "${'$'}uid" ]; then
              chown -R ${'$'}uid /data/data/$dstPkg/app_webview /data/data/$dstPkg/shared_prefs /data/data/$dstPkg/files 2>/dev/null
            fi
            restorecon -RF /data/data/$dstPkg 2>/dev/null
            cnt=0
            if [ -d "$stageDir/ext" ]; then
              cnt=${'$'}(find "$stageDir/ext" -type f 2>/dev/null | wc -l)
              cp -rf "$stageDir/ext/." "/storage/emulated/0/" 2>/dev/null
              chmod -R 777 /storage/emulated/0/Delta 2>/dev/null
            fi
            rm -rf '$stageDir'
            echo "RESTORED:${'$'}cnt"
        """.trimIndent()

        val out = SuShell.exec(sh)
        bundleFile.delete()
        DeltaKeyWatcher.cleanBakFiles()
        val ok = out.contains("RESTORED:")
        val count = Regex("""RESTORED:(\d+)""").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        if (ok && username.isNotEmpty() && username != "Empty") {
            histPrefs(c).edit().putString(dstPkg, username).apply()
            SessionVault.snapshot(c, dstPkg, username)
        }
        scanRbx(c)
        return ok to count
    }

    fun arrange2x2(c: Context): Int {
        scanRbx(c)
        return Rejoiner.arrangeSmartLayout(c, ensureLaunched = true)
    }

    fun fmtLine(idx: Int, a: AccInfo): String {
        val slot = Rejoiner.slots[a.pkg]
        val now = System.currentTimeMillis()
        val telemetry = if (slot != null && slot.lastPingMs > 0L) {
            val ago = (now - slot.lastPingMs) / 1000L
            " • `${slot.fps} FPS` • `${slot.pingMs}ms` • ping `${ago}s` ago"
        } else ""
        val extra = when {
            slot != null && slot.status == "NO_DELTA_KEY" -> " ⚠️ *(No Delta Key)*"
            slot != null && slot.status == "COOLDOWN" -> " 🛡️ *(268 Cooldown)*"
            slot != null && slot.paused -> " ⏸️ *(Paused)*"
            else -> ""
        }
        val tag = when (a.status) {
            "ACTIVE" -> "🟢 *(Running)*$extra$telemetry"
            "LOGGED OUT" -> "🔴 *(Logged Out)*"
            else -> "⚪ *(Empty)*"
        }
        return "`[${idx + 1}]` **${a.user}** $tag — `${a.pkg.removePrefix("com.roblox.")}`"
    }

    fun fmtAll(list: List<AccInfo>) = list.mapIndexed { i, a -> fmtLine(i, a) }.joinToString("\n")

    fun similarity(s1: String, s2: String): Double {
        val longer = if (s1.length >= s2.length) s1 else s2
        val shorter = if (s1.length >= s2.length) s2 else s1
        if (longer.isEmpty()) return 1.0
        val costs = IntArray(shorter.length + 1) { it }
        for (i in 1..longer.length) {
            var lastVal = i
            for (j in 1..shorter.length) {
                val newVal = if (longer[i - 1] == shorter[j - 1]) costs[j - 1]
                else min(min(costs[j - 1], lastVal), costs[j]) + 1
                costs[j - 1] = lastVal
                lastVal = newVal
            }
            costs[shorter.length] = lastVal
        }
        return (longer.length - costs[shorter.length]) / longer.length.toDouble()
    }
}

class DiscordBot(private val ctx: Context) {
    companion object {
        const val COLOR_BLUE = 0x38BDF8
        const val COLOR_GREEN = 0x22C55E
        const val COLOR_AMBER = 0xF59E0B
        const val COLOR_RED = 0xEF4444
        const val COLOR_PURPLE = 0xA855F7
    }

    private val wsClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val restClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
    private val hbExec = Executors.newSingleThreadScheduledExecutor()
    private val pktExec = Executors.newCachedThreadPool()
    private val interactionExec = Executors.newCachedThreadPool()
    private val ioExec = Executors.newFixedThreadPool(4)
    private var ws: WebSocket? = null
    private var hbTask: ScheduledFuture<*>? = null
    private var reconnectTask: ScheduledFuture<*>? = null
    private var seq: Int? = null
    @Volatile private var botId: String = ""
    @Volatile private var alive = true
    @Volatile private var activeChannelId: String = ""
    @Volatile private var activeToken: String = ""
    @Volatile private var connecting: Boolean = false
    @Volatile private var missingTokenLogged: Boolean = false
    @Volatile private var authFailedStop: Boolean = false
    @Volatile private var socketSeqId: Long = 0L
    @Volatile private var lastConnectAttemptMs: Long = 0L
    @Volatile private var retryDelaySec: Long = 5L
    @Volatile var isGatewayReady: Boolean = false
        private set

    fun start() {
        activeChannelId = PilotCore.getSsChannel(ctx)

        PilotCore.onAlert = { title, body ->
            val targetCh = activeChannelId.ifEmpty { PilotCore.getSsChannel(ctx) }
            if (targetCh.isNotEmpty()) {
                ioExec.execute {
                    val color = if (title.contains("⚠️") || title.contains("🚫") || title.contains("🔒")) COLOR_AMBER else COLOR_GREEN
                    sendEmbed(targetCh, "${PilotCore.getCloud(ctx)} • $title", body, color)
                }
            }
        }
        PilotCore.onDeltaKeyAlert = { keyUrl, _ ->
            val targetCh = PilotCore.getSsChannel(ctx).ifEmpty { activeChannelId }
            val cl = PilotCore.getCloud(ctx)
            val desc = "**Device Name:** `$cl`\n**Delta Key Link:** $keyUrl"
            if (targetCh.isNotEmpty()) {
                ioExec.execute {
                    val putKeyBtn = JSONObject()
                        .put("type", 2)
                        .put("style", 3)
                        .put("label", "🔑 Put Delta Key")
                        .put("custom_id", "pilot_delta_key_btn:$cl")
                    val row = JSONArray().put(
                        JSONObject().put("type", 1).put("components", JSONArray().put(putKeyBtn))
                    )
                    sendEmbed(targetCh, "🔑 Delta Key Needed — $cl", desc, COLOR_AMBER, components = row)
                }
            } else {
                ioExec.execute {
                    PilotCore.sendWebhookEmbed(ctx, "🔑 Delta Key Needed — $cl", desc, COLOR_AMBER, null)
                }
            }
        }
        PilotCore.onTriggerHostDistribute = {
            val targetCh = activeChannelId.ifEmpty { PilotCore.getSsChannel(ctx) }
            if (targetCh.isNotEmpty()) {
                ioExec.execute {
                    sendEmbed(
                        targetCh,
                        "📡 Distributing Pool Keys from ${PilotCore.getCloud(ctx)}...",
                        "Assigning remaining keys (`1 key = 1 UGPhone`) to online worker phones, cleaning `.bak` files & rejoining active clones...",
                        COLOR_BLUE
                    )
                    apiPost(
                        "https://discord.com/api/v10/channels/$targetCh/messages",
                        JSONObject().put("content", "PILOT_HOST_DISTRIBUTE_REQ")
                    )
                }
            }
        }

        connect()
    }

    fun stop() {
        alive = false
        connecting = false
        isGatewayReady = false
        PilotCore.isBotGatewayConnected = false
        socketSeqId++
        PilotCore.onAlert = null
        PilotCore.onDeltaKeyAlert = null
        PilotCore.onTriggerHostDistribute = null
        PilotCore.onHandlerIdentityChanged = null
        reconnectTask?.cancel(false)
        reconnectTask = null
        hbTask?.cancel(true)
        hbTask = null
        ws?.close(1000, "Stopped")
        ws = null
        hbExec.shutdownNow()
        pktExec.shutdownNow()
        interactionExec.shutdownNow()
        ioExec.shutdownNow()
    }

    private fun cloudJitterMs(): Long {
        val cl = PilotCore.getCloud(ctx)
        return ((abs(cl.hashCode()) % 16) * 115L) + 120L
    }

    private fun buildEmbed(
        title: String,
        description: String,
        color: Int = COLOR_BLUE,
        fields: List<Triple<String, String, Boolean>> = emptyList(),
        imageFilename: String? = null,
        customFooter: String? = null
    ): JSONObject {
        val footerText = customFooter ?: "Pilot ${PilotCore.APP_VERSION} • ${PilotCore.getCloud(ctx)}"
        val embed = JSONObject()
            .put("title", title.take(256))
            .put("description", description.take(4000))
            .put("color", color)
            .put("footer", JSONObject().put("text", footerText.take(2048)))

        if (fields.isNotEmpty()) {
            val arr = JSONArray()
            fields.take(25).forEach { (name, value, inline) ->
                arr.put(
                    JSONObject()
                        .put("name", name.take(256))
                        .put("value", value.ifBlank { "—" }.take(1024))
                        .put("inline", inline)
                )
            }
            embed.put("fields", arr)
        }
        if (!imageFilename.isNullOrEmpty()) {
            embed.put("image", JSONObject().put("url", "attachment://$imageFilename"))
        }
        return embed
    }

    private fun sendEmbed(
        ch: String,
        title: String,
        description: String,
        color: Int = COLOR_BLUE,
        fields: List<Triple<String, String, Boolean>> = emptyList(),
        components: JSONArray? = null,
        customFooter: String? = null
    ): String {
        val payload = JSONObject()
            .put("content", "")
            .put("embeds", JSONArray().put(buildEmbed(title, description, color, fields, null, customFooter)))
        if (components != null) payload.put("components", components)
        return apiPost("https://discord.com/api/v10/channels/$ch/messages", payload)
    }

    private fun replyEmbed(
        id: String,
        token: String,
        type: Int,
        title: String,
        description: String,
        color: Int = COLOR_BLUE,
        fields: List<Triple<String, String, Boolean>> = emptyList(),
        components: JSONArray? = null,
        ephemeral: Boolean = true
    ) {
        val data = JSONObject()
            .put("content", "")
            .put("embeds", JSONArray().put(buildEmbed(title, description, color, fields)))
        if (components != null) data.put("components", components)
        if (ephemeral && type == 4) data.put("flags", 64)
        replyInteraction(id, token, type, data)
    }

    private fun deferInteraction(id: String, token: String, ephemeral: Boolean = false) {
        val data = JSONObject()
        if (ephemeral) data.put("flags", 64)
        replyInteraction(id, token, 5, data)
    }

    private fun editDeferredEmbed(
        appId: String,
        token: String,
        title: String,
        description: String,
        color: Int = COLOR_BLUE,
        fields: List<Triple<String, String, Boolean>> = emptyList(),
        components: JSONArray? = null
    ) {
        val targetApp = appId.ifEmpty { botId }
        if (targetApp.isEmpty()) return
        val body = JSONObject()
            .put("content", "")
            .put("embeds", JSONArray().put(buildEmbed(title, description, color, fields)))
        if (components != null) body.put("components", components)
        apiPatchNoAuth("https://discord.com/api/v10/webhooks/$targetApp/$token/messages/@original", body)
    }

    private fun reactCheckmark(ch: String, msgId: String) {
        if (ch.isEmpty() || msgId.isEmpty()) return
        executeWithRateLimit {
            Request.Builder()
                .url("https://discord.com/api/v10/channels/$ch/messages/$msgId/reactions/%E2%9C%85/@me")
                .header("Authorization", "Bot ${PilotCore.getToken(ctx)}")
                .put("".toRequestBody("application/json".toMediaType()))
                .build()
        }
    }

    private fun runCoordinatedOtaUpdate(ch: String, anchorMsgId: String) {
        val myCloud = PilotCore.getCloud(ctx)
        val titlePrefix = "🔄 Pilot OTA Update"

        runCatching { Thread.sleep(cloudJitterMs()) }

        var canonical = findCanonicalEmbedMessage(ch, anchorMsgId, titlePrefix)
        if (canonical == null) {
            val postedRaw = sendEmbed(
                ch,
                "$titlePrefix — 1 Cloud Updating...",
                "• **$myCloud:** ⏳ Downloading & installing...",
                COLOR_BLUE
            )
            val postedId = runCatching { JSONObject(postedRaw).getString("id") }.getOrDefault("")
            runCatching { Thread.sleep(450L) }
            val check = findCanonicalEmbedMessage(ch, anchorMsgId, titlePrefix)
            if (check != null && postedId.isNotEmpty() && check.optString("id") != postedId) {
                apiDelete("https://discord.com/api/v10/channels/$ch/messages/$postedId")
                canonical = check
            } else if (postedId.isNotEmpty()) {
                canonical = runCatching { JSONObject(postedRaw) }.getOrNull()
            }
        }

        val targetMsgId = canonical?.optString("id").orEmpty()
        if (targetMsgId.isNotEmpty()) {
            val stagger = ((abs(myCloud.hashCode()) % 24) * 180L) + 350L
            runCatching { Thread.sleep(stagger) }
            patchSharedUpdateLine(ch, targetMsgId, myCloud, "⏳ Downloading & installing...")
        }

        val resultStatus = AppUpdater.checkAndInstall(ctx, force = true)
        val icon = when {
            resultStatus.contains("installed", true) || resultStatus.contains("Installing update", true) -> "✅"
            resultStatus.contains("Already up to date", true) -> "ℹ️"
            else -> "❌"
        }

        if (targetMsgId.isNotEmpty()) {
            patchSharedUpdateLine(ch, targetMsgId, myCloud, "$icon $resultStatus")
        } else {
            sendEmbed(ch, "$titlePrefix ($myCloud)", "$icon $resultStatus", COLOR_BLUE)
        }
    }

    private fun patchSharedUpdateLine(ch: String, msgId: String, cloudName: String, statusText: String) {
        repeat(4) {
            val latestRaw = apiGet("https://discord.com/api/v10/channels/$ch/messages/$msgId")
            val latestMsg = runCatching { JSONObject(latestRaw) }.getOrNull() ?: return
            val embeds = latestMsg.optJSONArray("embeds") ?: return
            if (embeds.length() == 0) return
            val oldEmbed = embeds.getJSONObject(0)
            val desc = oldEmbed.optString("description")

            val lines = LinkedHashMap<String, String>()
            for (line in desc.lines()) {
                val m = Regex("""^• \*\*(.+?):\*\* (.+)$""").find(line.trim())
                if (m != null) {
                    lines[m.groupValues[1]] = m.groupValues[2]
                }
            }
            lines[cloudName] = statusText

            val sortedLines = lines.keys.sortedWith { a, b -> naturalCompare(a, b) }
                .joinToString("\n") { k -> "• **$k:** ${lines[k]}" }

            val total = lines.size
            val doneCount = lines.values.count { !it.startsWith("⏳") }
            val allDone = total > 0 && doneCount == total
            val title = if (allDone) {
                "✅ Pilot OTA Update Complete ($doneCount/$total Clouds)"
            } else {
                "🔄 Pilot OTA Update — $total Cloud(s) ($doneCount/$total Done)..."
            }
            val color = if (allDone) COLOR_GREEN else COLOR_BLUE

            val patched = apiPatch(
                "https://discord.com/api/v10/channels/$ch/messages/$msgId",
                JSONObject().put("embeds", JSONArray().put(buildEmbed(title, sortedLines, color)))
            )
            if (patched.isNotEmpty()) return
            runCatching { Thread.sleep(300L) }
        }
    }

    fun captureAndSendAll(ch: String) {
        val cl = PilotCore.getCloud(ctx)
        val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
        val summary = if (list.isNotEmpty()) PilotCore.fmtAll(list) else "No Roblox slots found."
        val img = PilotCore.captureFullScreen(ctx)
        if (img != null) {
            sendImageEmbed(ch, "📸 $cl — Full Device Screen", summary, COLOR_BLUE, img)
            img.delete()
        } else {
            sendEmbed(ch, "📸 $cl — Screen Capture Failed", summary, COLOR_RED)
        }
    }

    fun sendAccountShot(ch: String, triggerMsgId: String, rawQuery: String) {
        val cl = PilotCore.getCloud(ctx)
        val list = PilotCore.scanRbx(ctx)
        val query = rawQuery.trim()
        val q = query.lowercase()

        val candidateMap = LinkedHashMap<String, Pair<Int, AccInfo>>()
        list.forEachIndexed { i, a ->
            if (a.user != "Empty" && a.user.isNotBlank()) {
                candidateMap[a.pkg] = i to a
            }
        }
        Rejoiner.slots.values.sortedBy { it.pkg }.forEachIndexed { idx, s ->
            if (s.username.isNotBlank() && s.username != "Empty" && !candidateMap.containsKey(s.pkg)) {
                val st = if (s.status == "LOGGED_OUT" || s.status == "REVOKED") "LOGGED OUT" else "ACTIVE"
                candidateMap[s.pkg] = idx to AccInfo(s.pkg, s.username, st)
            }
        }

        val allCandidates = candidateMap.values.toList()
        var matches = allCandidates.filter { (_, a) -> a.user.equals(q, ignoreCase = true) }
        if (matches.isEmpty()) {
            matches = allCandidates.filter { (_, a) -> a.user.lowercase().contains(q) }
        }
        if (matches.isEmpty()) {
            matches = allCandidates.filter { (_, a) -> PilotCore.similarity(q, a.user.lowercase()) >= 0.45 }
        }

        if (matches.isEmpty()) {
            if (triggerMsgId.isNotEmpty()) {
                runCatching { Thread.sleep(2400L) }
                if (!hasBotRepliedAfter(ch, triggerMsgId)) {
                    postSingleCoordinatorEmbed(
                        ch, triggerMsgId,
                        "⚠️ Account Not Found",
                        "No matching account found for `$query` on any online cloud phone.",
                        COLOR_AMBER, null
                    )
                }
            }
            return
        }

        for ((idx, acc) in matches) {
            val slot = Rejoiner.slots[acc.pkg]
            val now = System.currentTimeMillis()
            val isInGame = acc.status == "ACTIVE" && slot != null && slot.lastPingMs > 0L && (now - slot.lastPingMs) < 35_000L

            var img: File? = null
            var captureMode = "None"
            if (isInGame) {
                img = PilotCore.captureNativeRobloxScreenshot(ctx, acc.pkg, acc.user)
                if (img != null) {
                    captureMode = "In-Roblox"
                }
            }
            if (img == null) {
                val (fallbackImg, modeLabel) = PilotCore.captureCloneWindowScreenshot(ctx, acc.pkg, alreadyWaitedFor3d = isInGame)
                img = fallbackImg
                captureMode = modeLabel
            }
            PilotCore.log("[CHECKSTATUS] ${acc.user} (${acc.pkg}) capture=$captureMode ok=${img != null}")

            val placeStr = slot?.placeId?.ifBlank { "Auto" } ?: "N/A"
            val jobStr = slot?.jobId?.take(12)?.ifBlank { "—" } ?: "—"
            val stateStr = slot?.gameState ?: acc.status
            val fpsStr = if (slot != null && slot.fps > 0) "${slot.fps} FPS" else "—"
            val pingStr = if (slot != null && slot.pingMs > 0) "${slot.pingMs} ms" else "—"
            val memStr = if (slot != null && slot.memMb > 0) "${slot.memMb} MB" else "—"
            val agoStr = if (slot != null && slot.lastPingMs > 0L) "${(now - slot.lastPingMs) / 1000L}s ago" else "No ping"
            val nousigiFound = NousigiConfigManager.findAllUserJsonFiles(acc.user).size

            val fields = listOf(
                Triple("🎮 Game & Server", "Place: `$placeStr`\nJob: `$jobStr`", true),
                Triple("⚡ Performance", "`$fpsStr` • `$pingStr`\nRAM: `$memStr`", true),
                Triple("📡 State & Config", "State: **$stateStr**\nPing: `$agoStr` • JSONs: `$nousigiFound`\nShot: `$captureMode`", true)
            )

            fun btn(label: String, customId: String, style: Int): JSONObject =
                JSONObject().put("type", 2).put("style", style).put("label", label).put("custom_id", customId)

            val row = JSONArray().put(
                JSONObject().put("type", 1).put(
                    "components", JSONArray()
                        .put(btn("🔁 Rejoin Slot", "pilot_slotact:rejoin:$cl:${acc.pkg}", 3))
                        .put(btn("🎛️ Nousigi Config", "pilot_slotact:nousigi:$cl:${acc.user}", 1))
                        .put(btn("📸 Refresh Shot", "pilot_slotact:refresh:$cl:${acc.user}", 2))
                        .put(btn(if (slot?.paused == true) "▶️ Resume" else "⏸️ Pause", "pilot_slotact:togglepause:$cl:${acc.pkg}", 2))
                )
            )

            val color = when {
                acc.status != "ACTIVE" -> COLOR_RED
                slot?.paused == true -> COLOR_AMBER
                else -> COLOR_GREEN
            }
            val desc = PilotCore.fmtLine(idx, acc)
            if (img != null) {
                val uploaded = sendImageEmbed(ch, "📊 $cl — Live Account Status (${acc.user})", desc, color, img, fields, row)
                if (img.absolutePath.startsWith(ctx.cacheDir.absolutePath)) img.delete()
                if (!uploaded) {
                    sendEmbed(ch, "📊 $cl — Live Account Status (${acc.user})", desc, color, fields, row)
                }
            } else {
                sendEmbed(ch, "📊 $cl — Live Account Status (${acc.user})", desc, color, fields, row)
            }
        }
    }

    fun sendLuaWindowShot(ch: String, exactUser: String, cidHint: String = "") {
        val cl = PilotCore.getCloud(ctx)
        val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
        val q = exactUser.trim().lowercase()
        val match = list.mapIndexedNotNull { i, a ->
            if (a.user != "Empty" && a.user.lowercase() == q) i to a else null
        }.firstOrNull() ?: return

        val (idx, acc) = match
        val nativeImg = PilotCore.findRecentNativeRobloxCapture(ctx, acc.pkg, cidHint = cidHint)
        val img = nativeImg ?: PilotCore.captureCloneWindowScreenshot(ctx, acc.pkg, alreadyWaitedFor3d = true).first
        val desc = PilotCore.fmtLine(idx, acc)
        if (img != null) {
            sendImageEmbed(ch, "📸 $cl — Lua Snapshot (${acc.user})", desc, COLOR_PURPLE, img)
            if (img.absolutePath.startsWith(ctx.cacheDir.absolutePath)) img.delete()
        }
    }

    private fun buildNousigiEditorPayload(
        cloud: String,
        username: String,
        filePathArg: String = "",
        categoryFilter: String = "All",
        page: Int = 0
    ): Pair<JSONObject, JSONArray> {
        val uid = NousigiConfigManager.resolveUserId(username)
        val allFiles = NousigiConfigManager.findAllUserJsonFiles(username, uid)
        val activePath = filePathArg.ifBlank { NousigiConfigManager.ensureDefaultConfig(ctx, username) }
        val settings = NousigiConfigManager.readSettings(activePath)
        val filtered = if (categoryFilter.equals("All", true)) settings
        else settings.filter { it.category.equals(categoryFilter, true) }

        val pageSize = 15
        val totalPages = max(1, (filtered.size + pageSize - 1) / pageSize)
        val safePage = page.coerceIn(0, totalPages - 1)
        val slice = filtered.drop(safePage * pageSize).take(pageSize)

        val fileSummary = if (allFiles.isEmpty()) "`${activePath.removePrefix("/storage/emulated/0/")}`"
        else allFiles.joinToString("\n") {
            val mark = if (it.fullPath == activePath) "👉 " else "• "
            "$mark`${it.displayName}`"
        }

        val lines = if (slice.isEmpty()) {
            "*No configurable settings in category **$categoryFilter**.*"
        } else {
            slice.joinToString("\n") { entry ->
                val icon = when (entry.type) {
                    "bool" -> if (entry.valueStr.equals("true", true)) "🟢" else "🔴"
                    "number" -> "🔢"
                    else -> "📝"
                }
                val dispVal = if (entry.valueStr.length > 42) entry.valueStr.take(39) + "..." else entry.valueStr.ifBlank { "(blank)" }
                "$icon **${entry.key}:** `$dispVal`"
            }
        }

        val fields = listOf(
            Triple("📁 Detected User JSONs (${max(1, allFiles.size)})", fileSummary.take(1000), false),
            Triple("🎛️ Settings — $categoryFilter (Page ${safePage + 1}/$totalPages)", lines.take(1000), false)
        )

        val embed = buildEmbed(
            title = "🎛️ Nousigi UI Config — $username ($cloud)",
            description = "Select any setting below to toggle `true/false` instantly or edit text/numbers (`.bak` files auto-cleaned):",
            color = COLOR_PURPLE,
            fields = fields
        )

        val rows = JSONArray()

        val cats = listOf("All", "Auto Joiners", "Match Flow", "Webhooks", "Other")
        val catOpts = JSONArray()
        cats.forEach { cName ->
            catOpts.put(
                JSONObject()
                    .put("label", "Category: $cName")
                    .put("value", cName)
                    .put("default", cName.equals(categoryFilter, true))
            )
        }
        rows.put(
            JSONObject().put("type", 1).put(
                "components", JSONArray().put(
                    JSONObject()
                        .put("type", 3)
                        .put("custom_id", "pilot_ns_cat:$cloud:$username:$safePage")
                        .put("placeholder", "Filter Category ($categoryFilter)...")
                        .put("options", catOpts)
                )
            )
        )

        if (slice.isNotEmpty()) {
            val setOpts = JSONArray()
            slice.forEach { entry ->
                val badge = when (entry.type) {
                    "bool" -> if (entry.valueStr.equals("true", true)) "[ON] " else "[OFF] "
                    else -> "[EDIT] "
                }
                setOpts.put(
                    JSONObject()
                        .put("label", "$badge${entry.key}".take(100))
                        .put("value", entry.key.take(100))
                        .put("description", "Current: ${entry.valueStr}".take(100))
                )
            }
            rows.put(
                JSONObject().put("type", 1).put(
                    "components", JSONArray().put(
                        JSONObject()
                            .put("type", 3)
                            .put("custom_id", "pilot_ns_edit:$cloud:$username:$categoryFilter:$safePage")
                            .put("placeholder", "Tap a setting to toggle or edit...")
                            .put("options", setOpts)
                    )
                )
            )
        }

        if (allFiles.size > 1) {
            val fileOpts = JSONArray()
            allFiles.take(25).forEach { uf ->
                fileOpts.put(
                    JSONObject()
                        .put("label", uf.displayName.take(100))
                        .put("value", uf.fullPath.take(100))
                        .put("default", uf.fullPath == activePath)
                )
            }
            rows.put(
                JSONObject().put("type", 1).put(
                    "components", JSONArray().put(
                        JSONObject()
                            .put("type", 3)
                            .put("custom_id", "pilot_ns_file:$cloud:$username")
                            .put("placeholder", "Switch user JSON file (${allFiles.size} found)...")
                            .put("options", fileOpts)
                    )
                )
            )
        }

        fun btn(label: String, customId: String, style: Int, disabled: Boolean = false): JSONObject =
            JSONObject().put("type", 2).put("style", style).put("label", label).put("custom_id", customId).put("disabled", disabled)

        val btnArr = JSONArray()
            .put(btn("◀ Prev", "pilot_ns_btn:prev:$cloud:$username:$categoryFilter:$safePage", 2, safePage <= 0))
            .put(btn("Next ▶", "pilot_ns_btn:next:$cloud:$username:$categoryFilter:$safePage", 2, safePage >= totalPages - 1))
            .put(btn("🔁 Rejoin $username", "pilot_ns_btn:rejoin:$cloud:$username:$categoryFilter:$safePage", 3))
        rows.put(JSONObject().put("type", 1).put("components", btnArr))

        return embed to rows
    }

    private fun formatKeyPoolSummary(hostCloud: String, entries: List<KeyPoolEntry>): String {
        if (entries.isEmpty()) return "Key pool is empty. Run `!addkeys <k1> <k2> <k3> <k4> <k5>` on your Key Host UGPhone."
        return entries.joinToString("\n") { e ->
            val owner = if (e.assignedCloud.isBlank()) "⚪ *Unassigned (Saved for future phone)*"
            else if (e.assignedCloud.equals(hostCloud, true)) "👑 **$hostCloud (Host)**"
            else "📱 **${e.assignedCloud}**"
            val masked = if (e.key.length > 12) "${e.key.take(6)}...${e.key.takeLast(4)}" else e.key
            "`[${e.slot}/5]` `$masked` → $owner"
        }
    }

    @Synchronized
    fun ensureConnected(forceReconnect: Boolean = false) {
        if (!alive) return
        val tok = PilotCore.getToken(ctx)
        if (tok.isEmpty()) return

        val tokenChanged = tok != activeToken
        if (tokenChanged) {
            authFailedStop = false
            retryDelaySec = 5L
        }
        if (authFailedStop) return

        // NEVER tear down an already-connected or actively-connecting socket with the same token
        if (!tokenChanged && (isGatewayReady || connecting || ws != null)) {
            return
        }
        if (tokenChanged || forceReconnect) {
            closeCurrentSocketLocked("Token update")
        }
        connect()
    }

    @Synchronized
    private fun closeCurrentSocketLocked(reason: String) {
        socketSeqId++ // Invalidate all callbacks from the previous socket BEFORE closing it
        isGatewayReady = false
        PilotCore.isBotGatewayConnected = false
        connecting = false
        reconnectTask?.cancel(false)
        reconnectTask = null
        hbTask?.cancel(true)
        hbTask = null
        val old = ws
        ws = null
        runCatching { old?.close(1000, reason) }
    }

    @Synchronized
    private fun connect() {
        if (!alive || authFailedStop) return
        val token = PilotCore.getToken(ctx)
        if (token.isEmpty()) {
            isGatewayReady = false
            PilotCore.isBotGatewayConnected = false
            connecting = false
            if (!missingTokenLogged) {
                missingTokenLogged = true
                PilotCore.log("[BOT] Waiting for Discord Bot Token...")
            }
            return
        }
        missingTokenLogged = false

        // Single-flight guard: never open a second socket if one is already connecting or open for the same token
        if (token == activeToken && (connecting || isGatewayReady || ws != null)) {
            return
        }

        // Hard rate-limit: never dial Discord Gateway more than once per 5 seconds
        val now = System.currentTimeMillis()
        if (lastConnectAttemptMs > 0L && (now - lastConnectAttemptMs) < 5_000L) {
            scheduleReconnect()
            return
        }

        closeCurrentSocketLocked("Superseded")
        lastConnectAttemptMs = now
        connecting = true
        activeToken = token
        val myGen = ++socketSeqId
        PilotCore.log("[BOT] Connecting to Discord Gateway...")

        val req = Request.Builder().url("wss://gateway.discord.gg/?v=10&encoding=json").build()
        ws = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(w: WebSocket, response: Response) {
                if (myGen != socketSeqId || !alive) {
                    runCatching { w.close(1000, "Stale") }
                    return
                }
                connecting = false
            }

            override fun onMessage(w: WebSocket, text: String) {
                if (myGen != socketSeqId || !alive) return
                pktExec.execute {
                    if (myGen != socketSeqId || !alive) return@execute
                    handlePacket(w, JSONObject(text), myGen)
                }
            }

            override fun onClosed(w: WebSocket, code: Int, reason: String) {
                if (myGen != socketSeqId || !alive) return
                if (ws === w) ws = null
                connecting = false
                isGatewayReady = false
                PilotCore.isBotGatewayConnected = false
                if (code == 4004) {
                    authFailedStop = true
                    PilotCore.log("[ERR] Discord rejected token (4004 Authentication Failed) — paste a new Bot Token in Config")
                    return
                }
                PilotCore.log("[BOT] Disconnected ($code${if (reason.isNotBlank()) ": $reason" else ""}) — retrying in ${retryDelaySec}s")
                scheduleReconnect()
            }

            override fun onFailure(w: WebSocket, t: Throwable, response: Response?) {
                if (myGen != socketSeqId || !alive) return
                if (ws === w) ws = null
                connecting = false
                isGatewayReady = false
                PilotCore.isBotGatewayConnected = false
                PilotCore.log("[BOT] Connect error (${t.message?.take(70) ?: "network"}) — retrying in ${retryDelaySec}s")
                scheduleReconnect()
            }
        })
    }

    @Synchronized
    private fun scheduleReconnect() {
        hbTask?.cancel(true)
        hbTask = null
        if (!alive || authFailedStop) return
        if (reconnectTask != null && reconnectTask?.isDone == false) return
        val delay = retryDelaySec.coerceIn(5L, 30L)
        retryDelaySec = (delay * 2L).coerceAtMost(30L)
        reconnectTask = hbExec.schedule({
            reconnectTask = null
            connect()
        }, delay, TimeUnit.SECONDS)
    }

    private fun handlePacket(w: WebSocket, pkt: JSONObject, myGen: Long) {
        if (myGen != socketSeqId || !alive) return
        if (!pkt.isNull("s")) seq = pkt.getInt("s")
        when (pkt.optInt("op")) {
            10 -> {
                val interval = max(1000L, pkt.getJSONObject("d").getLong("heartbeat_interval"))
                hbTask?.cancel(true)
                hbTask = hbExec.scheduleAtFixedRate({
                    if (myGen != socketSeqId || !alive) return@scheduleAtFixedRate
                    runCatching {
                        w.send(JSONObject().put("op", 1).put("d", seq ?: JSONObject.NULL).toString())
                    }
                }, Random.nextLong(500L, interval), interval, TimeUnit.MILLISECONDS)

                val idPayload = JSONObject().put("op", 2).put("d", JSONObject()
                    .put("token", PilotCore.getToken(ctx))
                    .put("intents", 37377)
                    .put("properties", JSONObject().put("os", "android").put("browser", "pilot").put("device", "pilot")))
                w.send(idPayload.toString())
            }
            1 -> w.send(JSONObject().put("op", 1).put("d", seq ?: JSONObject.NULL).toString())
            7, 9 -> {
                if (myGen != socketSeqId || !alive) return
                isGatewayReady = false
                PilotCore.isBotGatewayConnected = false
                if (ws === w) ws = null
                socketSeqId++
                runCatching { w.close(4000, "Reconnect") }
                scheduleReconnect()
            }
            0 -> {
                val type = pkt.optString("t")
                val d = pkt.optJSONObject("d") ?: return
                if (type == "READY") {
                    val userObj = d.getJSONObject("user")
                    botId = userObj.optString("id", "")
                    val u = userObj.getString("username")
                    retryDelaySec = 5L
                    isGatewayReady = true
                    connecting = false
                    PilotCore.isBotGatewayConnected = true
                    PilotCore.log("[ONLINE] $u | ${PilotCore.getCloud(ctx)} (${PilotCore.APP_VERSION})")
                } else if (type == "MESSAGE_CREATE") onMessageCreate(d)
                else if (type == "INTERACTION_CREATE") interactionExec.execute { onInteraction(d) }
            }
        }
    }

    private fun ensureChannelWebhook(ch: String, createIfMissing: Boolean): String {
        return runCatching {
            val existingRaw = apiGet("https://discord.com/api/v10/channels/$ch/webhooks")
            if (existingRaw.startsWith("[")) {
                val arr = JSONArray(existingRaw)
                for (i in 0 until arr.length()) {
                    val wh = arr.optJSONObject(i) ?: continue
                    val id = wh.optString("id", "")
                    val tok = wh.optString("token", "")
                    val name = wh.optString("name", "")
                    if (id.isNotEmpty() && tok.isNotEmpty() && name.equals("Tae ni Tmaryz", ignoreCase = true)) {
                        return@runCatching "https://discord.com/api/webhooks/$id/$tok"
                    }
                }
            }
            if (!createIfMissing) return@runCatching ""
            val createdRaw = apiPost(
                "https://discord.com/api/v10/channels/$ch/webhooks",
                JSONObject().put("name", "Tae ni Tmaryz")
            )
            val created = runCatching { JSONObject(createdRaw) }.getOrNull()
            val cid = created?.optString("id", "").orEmpty()
            val ctok = created?.optString("token", "").orEmpty()
            if (cid.isNotEmpty() && ctok.isNotEmpty()) {
                "https://discord.com/api/webhooks/$cid/$ctok"
            } else ""
        }.getOrDefault("")
    }

    private fun onMessageCreate(d: JSONObject) {
        val author = d.optJSONObject("author") ?: return
        val authorId = author.optString("id")
        val guildId = d.optString("guild_id", "")
        val memberRoles = d.optJSONObject("member")?.optJSONArray("roles")
        val content = d.optString("content").trim()
        val ch = d.getString("channel_id")
        val msgId = d.optString("id", "")
        val cl = PilotCore.getCloud(ctx)

        // Strictly ignore all Direct Messages (only allow server channels)
        if (guildId.isBlank()) return

        if (authorId == botId) {
            val atts = d.optJSONArray("attachments")
            if (atts != null && atts.length() > 0) {
                val fname = atts.getJSONObject(0).optString("filename")
                if (fname.startsWith("pilot_xfer__")) {
                    ioExec.execute { handleTransferAttachment(d, fname, atts.getJSONObject(0).optString("url")) }
                }
            }

            if (content == "PILOT_HOST_DISTRIBUTE_REQ" && !PilotCore.isKeyHost(ctx)) {
                ioExec.execute {
                    val jitter = ((abs(cl.hashCode()) % 24) * 140L) + 350L
                    Thread.sleep(jitter)
                    apiPost(
                        "https://discord.com/api/v10/channels/$ch/messages",
                        JSONObject().put("content", "PILOT_WORKER_PING::$cl")
                    )
                }
                return
            }

            if (content.startsWith("PILOT_WORKER_PING::")) {
                val workerCloud = content.removePrefix("PILOT_WORKER_PING::").trim()
                if (PilotCore.isKeyHost(ctx) && workerCloud.isNotEmpty() && !workerCloud.equals(cl, true)) {
                    ioExec.execute {
                        if (msgId.isNotEmpty()) apiDelete("https://discord.com/api/v10/channels/$ch/messages/$msgId")
                        val claimed = PilotCore.assignNextPoolKeyToCloud(ctx, workerCloud)
                        if (claimed != null) {
                            sendEmbed(
                                ch,
                                "🔑 Key Transferred → $workerCloud (Slot ${claimed.slot}/5)",
                                "Assigned unique Nousigi key to **$workerCloud** (`1 key = 1 device` HWID safe).\nApplying to `Autoexecute` + `Nousigi Hub`...",
                                COLOR_GREEN,
                                customFooter = "PILOT_KEY_PUSH|${claimed.assignedCloud}|${claimed.key}"
                            )
                        }
                    }
                }
                return
            }

            val embeds = d.optJSONArray("embeds")
            if (embeds != null && embeds.length() > 0) {
                val footerText = embeds.getJSONObject(0).optJSONObject("footer")?.optString("text").orEmpty()
                if (footerText.startsWith("PILOT_KEY_PUSH|")) {
                    val parts = footerText.split("|", limit = 3)
                    if (parts.size == 3 && parts[1].equals(cl, ignoreCase = true)) {
                        val incomingKey = parts[2].trim()
                        ioExec.execute {
                            val (ok, _) = DeltaKeyWatcher.updateNousigiKeyEverywhere(ctx, incomingKey)
                            if (ok) {
                                reactCheckmark(ch, msgId)
                                if (Rejoiner.loadConfig(ctx).enabled && Rejoiner.isRunning()) {
                                    Rejoiner.killAllAndStaggeredRejoin(ctx, "Nousigi key synced from Host")
                                }
                            }
                        }
                    }
                } else if (footerText.startsWith("PILOT_HOST_CLAIM|")) {
                    val hostName = footerText.removePrefix("PILOT_HOST_CLAIM|").trim()
                    if (!hostName.equals(cl, ignoreCase = true) && PilotCore.isKeyHost(ctx)) {
                        PilotCore.setKeyHostFlag(ctx, false)
                    }
                }
            }
            return
        }

        if (!PilotCore.isAuthorized(ctx, guildId, authorId, memberRoles)) return
        activeChannelId = ch

        if (!content.startsWith("!")) return
        val parts = content.split(" ", limit = 2)
        val cmd = parts[0].lowercase()
        val arg = parts.getOrNull(1)?.trim() ?: ""

        when (cmd) {
            "!help", "!commands" -> ioExec.execute { sendHelp(ch, msgId) }
            "!setup" -> ioExec.execute {
                val cleanArg = arg.trim()
                if (cleanArg.equals("off", ignoreCase = true) || cleanArg.equals("stop", ignoreCase = true)) {
                    PilotCore.saveAutoSsEnabled(ctx, false)
                    val won = postSingleCoordinatorEmbed(
                        ch, msgId,
                        "⏸️ Auto 5-Min Screenshots Paused",
                        "Disabled automatic 5-minute whole-device screenshots across all online phones.\nRun `!setup` again anytime to re-enable.",
                        COLOR_AMBER, null
                    )
                    if (!won) PilotCore.log("[SETUP] Auto 5-min screenshots disabled")
                    return@execute
                }

                PilotCore.saveSsChannel(ctx, ch)
                PilotCore.saveAutoSsEnabled(ctx, true)

                val explicitWh = cleanArg.takeIf {
                    it.startsWith("https://discord.com/api/webhooks/", true) ||
                        it.startsWith("https://discordapp.com/api/webhooks/", true)
                }.orEmpty()

                if (explicitWh.isNotEmpty()) {
                    PilotCore.saveWebhookUrl(ctx, explicitWh)
                    val won = postSingleCoordinatorEmbed(
                        ch, msgId,
                        "✅ Setup Complete — Webhook Linked",
                        "• **Channel:** `<#$ch>`\n" +
                            "• **Webhook:** Connected (Custom URL)\n" +
                            "• **Auto Device Screenshot:** Enabled (every **5 minutes**)\n" +
                            "• **Delta Key Alerts:** Auto-sent here with key link\n\n" +
                            "Use `!setup off` to pause auto screenshots.",
                        COLOR_GREEN, null
                    )
                    if (!won) PilotCore.log("[SETUP] Synced custom webhook & 5-min auto-SS")
                } else {
                    val won = postSingleCoordinatorEmbed(
                        ch, msgId,
                        "⏳ Setting Up Webhook & 5-Min Auto Screenshots...",
                        "Configuring `<#$ch>` for all online devices...",
                        COLOR_BLUE, null
                    )
                    if (won) {
                        val whUrl = ensureChannelWebhook(ch, createIfMissing = true)
                        if (whUrl.isNotEmpty()) {
                            PilotCore.saveWebhookUrl(ctx, whUrl)
                        }
                        val whStatus = if (whUrl.isNotEmpty()) "Connected (`Tae ni Tmaryz`)" else "Channel Bot Fallback *(grant Manage Webhooks for webhook mode)*"
                        val canonical = findCanonicalEmbedMessage(ch, msgId, "⏳ Setting Up Webhook")
                        val targetId = canonical?.optString("id").orEmpty()
                        val doneDesc = "• **Channel:** `<#$ch>`\n" +
                            "• **Webhook:** $whStatus\n" +
                            "• **Auto Device Screenshot:** Enabled (every **5 minutes**)\n" +
                            "• **Delta Key Alerts:** Auto-sent here with key link\n\n" +
                            "Use `!setup off` to pause auto screenshots."
                        if (targetId.isNotEmpty()) {
                            apiPatch(
                                "https://discord.com/api/v10/channels/$ch/messages/$targetId",
                                JSONObject().put("embeds", JSONArray().put(buildEmbed("✅ Setup Complete — Tae ni Tmaryz", doneDesc, COLOR_GREEN)))
                            )
                        }
                    } else {
                        runCatching { Thread.sleep(2500L) }
                        val sharedWh = ensureChannelWebhook(ch, createIfMissing = false)
                        if (sharedWh.isNotEmpty()) {
                            PilotCore.saveWebhookUrl(ctx, sharedWh)
                        }
                        PilotCore.log("[SETUP] Synced channel $ch & webhook=${sharedWh.isNotEmpty()} (5-min auto-SS ON)")
                    }
                }
            }
            "!version", "!ver" -> ioExec.execute {
                collectAndPostSharedCloudMenu(ch, msgId, "scan_device", "📱 Online Fleet (${PilotCore.APP_VERSION})")
            }
            "!health" -> ioExec.execute {
                Thread.sleep(cloudJitterMs())
                val specs = PilotCore.collectDeviceSpecs(ctx)
                val slots = Rejoiner.discoverClones()
                val active = slots.count { it.status == "ACTIVE" }
                val cpuEntry = specs.entries.firstOrNull { it.key.startsWith("CPU") }
                val whStatus = if (PilotCore.getWebhookUrl(ctx).isNotBlank()) "Linked" else "Not Set"
                val autoSs = if (PilotCore.getAutoSsEnabled(ctx)) "ON (5m)" else "OFF"
                val fields = listOf(
                    Triple("Slots", "**$active / ${slots.size}** ACTIVE", true),
                    Triple("RAM", specs["RAM"] ?: "N/A", true),
                    Triple(cpuEntry?.key ?: "CPU", cpuEntry?.value ?: "N/A", true),
                    Triple("Webhook & Auto-SS", "Webhook: `$whStatus` • Auto-SS: `$autoSs`", false)
                )
                sendEmbed(ch, "🩺 $cl — Fleet Health", specs["Network & Uptime"] ?: "", COLOR_GREEN, fields)
            }
            "!addkeys" -> ioExec.execute {
                val tokens = arg.split(Regex("\\s+")).filter { it.isNotBlank() }
                if (tokens.isEmpty()) {
                    postSingleCoordinatorEmbed(ch, msgId, "⚠️ Missing Keys", "Usage: `!addkeys [host_cloud] <key1> <key2> <key3> <key4> <key5>`", COLOR_AMBER, null)
                    return@execute
                }
                val firstIsCloud = tokens.size >= 2 && tokens[0].length < 20 && !tokens[0].contains("_")
                val targetHost = if (firstIsCloud) tokens[0] else ""
                val keyList = if (firstIsCloud) tokens.drop(1) else tokens

                if (targetHost.isNotEmpty() && !PilotCore.matchesCloudTarget(ctx, targetHost)) return@execute
                if (targetHost.isEmpty()) {
                    Thread.sleep(cloudJitterMs())
                    if (hasBotRepliedAfter(ch, msgId)) return@execute
                }

                val entries = PilotCore.setKeyHostPool(ctx, cl, keyList)
                if (entries.isEmpty()) {
                    sendEmbed(ch, "❌ No Valid Keys", "Provide up to 5 valid Nousigi keys.", COLOR_RED)
                    return@execute
                }
                DeltaKeyWatcher.updateNousigiKeyEverywhere(ctx, entries[0].key)
                if (Rejoiner.loadConfig(ctx).enabled && Rejoiner.isRunning()) {
                    Rejoiner.killAllAndStaggeredRejoin(ctx, "Host Key 1/5 applied")
                }

                val summary = formatKeyPoolSummary(cl, entries)
                sendEmbed(
                    ch,
                    "👑 5-Key Host Pool Ready ($cl)",
                    "Loaded **${entries.size}/5** keys onto **$cl** (Slot `1/${entries.size}` applied locally; any extra keys stay saved until needed).\n" +
                    "Run `!distributekeys` to transfer Slots `2–${entries.size}` to online worker UGPhones:\n\n$summary",
                    COLOR_GREEN,
                    customFooter = "PILOT_HOST_CLAIM|$cl"
                )
            }
            "!distributekeys" -> ioExec.execute {
                if (PilotCore.isKeyHost(ctx)) {
                    val pool = PilotCore.getKeyPool(ctx)
                    if (pool.isEmpty()) {
                        sendEmbed(ch, "⚠️ Key Pool Empty ($cl)", "Load keys first using `!addkeys <k1> <k2> <k3> <k4> <k5>` or the Host button in `CONFIG`.", COLOR_AMBER)
                    } else {
                        sendEmbed(
                            ch,
                            "📡 Distributing Pool Keys from $cl...",
                            "Assigning remaining keys (`1 key = 1 UGPhone`) to online worker phones, cleaning `.bak` files & rejoining active clones...",
                            COLOR_BLUE
                        )
                    }
                } else {
                    val jitter = ((abs(cl.hashCode()) % 24) * 140L) + 350L
                    Thread.sleep(jitter)
                    apiPost(
                        "https://discord.com/api/v10/channels/$ch/messages",
                        JSONObject().put("content", "PILOT_WORKER_PING::$cl")
                    )
                }
            }
            "!keypool" -> ioExec.execute {
                if (!PilotCore.isKeyHost(ctx)) return@execute
                val pool = PilotCore.getKeyPool(ctx)
                sendEmbed(
                    ch,
                    "🔑 5-Key Host Pool Status ($cl)",
                    formatKeyPoolSummary(cl, pool),
                    COLOR_PURPLE
                )
            }
            "!nousigi" -> ioExec.execute {
                if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "nousigi_pick", "🎛️ Select UGPhone to Configure Nousigi UI")
                } else {
                    val list = PilotCore.scanRbx(ctx)
                    val q = arg.lowercase()
                    val match = list.firstOrNull { it.user != "Empty" && it.user.equals(q, true) }
                        ?: list.firstOrNull { it.user != "Empty" && it.user.lowercase().contains(q) }
                    if (match != null) {
                        val (embed, rows) = buildNousigiEditorPayload(cl, match.user)
                        sendEmbed(ch, embed.getString("title"), embed.getString("description"), COLOR_PURPLE, extractFields(embed), rows)
                    } else {
                        runCatching { Thread.sleep(2400L) }
                        if (!hasBotRepliedAfter(ch, msgId)) {
                            postSingleCoordinatorEmbed(ch, msgId, "⚠️ Account Not Found", "No account matching `$arg` found on any online UGPhone.", COLOR_AMBER, null)
                        }
                    }
                }
            }
            "!createconfig", "!newconfig" -> ioExec.execute {
                val btn = JSONObject()
                    .put("type", 2)
                    .put("style", 1)
                    .put("label", "⚙️ Open Config Builder")
                    .put("custom_id", "pilot_cfg_btn:open:$cl")
                val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(btn)))
                postSingleCoordinatorEmbed(
                    ch,
                    msgId,
                    "🛠️ Pilot Sync Config Builder",
                    "Click the button below to enter your **Bot Token** (include one `@` inside to bypass Discord's scanner) and **Allowed User/Role ID(s)** (comma-separated).",
                    COLOR_BLUE,
                    row
                )
            }
            "!login" -> ioExec.execute {
                if (arg.isNotEmpty() && PilotCore.matchesCloudTarget(ctx, arg)) {
                    postLoginSlotMenuToChannel(ch, cl)
                } else if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "login", "🔐 Select Cloud Phone to Login Roblox Account")
                }
            }
            "!autorejoin", "!ar" -> ioExec.execute {
                collectAndPostSharedCloudMenu(ch, msgId, "ar", "🔁 Select Cloud Phone to Configure Auto-Rejoin & Keys", includeAllOption = true)
            }
            "!rejoin" -> {
                if (arg.isEmpty()) {
                    ioExec.execute { postSingleCoordinatorEmbed(ch, msgId, "⚠️ Missing Username", "Usage: `!rejoin <username>`", COLOR_AMBER, null) }
                } else {
                    ioExec.execute {
                        val list = PilotCore.scanRbx(ctx)
                        val q = arg.lowercase()
                        val match = list.firstOrNull {
                            it.user != "Empty" && it.status == "ACTIVE" &&
                                (it.user.lowercase().contains(q) || PilotCore.similarity(q, it.user.lowercase()) >= 0.45)
                        }
                        if (match != null) {
                            sendEmbed(ch, "🔁 Force-Rejoining Account", "Restarting **${match.user}** (`${match.pkg}`) on **$cl**...", COLOR_BLUE)
                            val slot = Rejoiner.slots.getOrPut(match.pkg) { CloneSlot(match.pkg, username = match.user, status = "ACTIVE") }
                            Rejoiner.queueStaggeredLaunch(ctx, slot, "Manual !rejoin")
                        } else {
                            runCatching { Thread.sleep(2400L) }
                            if (!hasBotRepliedAfter(ch, msgId)) {
                                postSingleCoordinatorEmbed(ch, msgId, "⚠️ Active Account Not Found", "No logged-in account found for `$arg` on any online cloud phone.", COLOR_AMBER, null)
                            }
                        }
                    }
                }
            }
            "!pause", "!resume" -> {
                if (arg.isEmpty()) return
                ioExec.execute {
                    val slot = Rejoiner.setSlotPaused(ctx, arg, paused = (cmd == "!pause"))
                    if (slot != null) {
                        val isPaused = cmd == "!pause"
                        sendEmbed(
                            ch,
                            if (isPaused) "⏸️ Slot Paused" else "▶️ Slot Resumed",
                            "**${slot.username.ifBlank { slot.pkg }}** on **$cl** is now **${if (isPaused) "PAUSED" else "ACTIVE"}**.",
                            if (isPaused) COLOR_AMBER else COLOR_GREEN
                        )
                    }
                }
            }
            "!deltalink" -> {
                val targetCloud = arg.trim()
                if (targetCloud.isNotEmpty() && !PilotCore.matchesCloudTarget(ctx, targetCloud)) return
                ioExec.execute {
                    if (targetCloud.isEmpty()) {
                        val won = postSingleCoordinatorEmbed(
                            ch, msgId,
                            "🔗 Fetching Delta Key Link",
                            "Grabbing Delta key link on **$cl** and sending it to your `!setup` webhook...",
                            COLOR_BLUE, null
                        )
                        if (!won) return@execute
                    }
                    DeltaKeyWatcher.fetchDeltaLinkAndNotify(ctx)
                }
            }
            "!setkey" -> {
                val tokens = arg.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (tokens.isEmpty()) {
                    ioExec.execute { postSingleCoordinatorEmbed(ch, msgId, "⚠️ Missing Key", "Usage: `!setkey [cloud] <nousigi_key>`", COLOR_AMBER, null) }
                    return
                }
                val targetCloud = if (tokens.size >= 2) tokens[0] else ""
                val keyVal = if (tokens.size >= 2) tokens[1] else tokens[0]
                if (targetCloud.isNotEmpty() && !PilotCore.matchesCloudTarget(ctx, targetCloud)) return
                ioExec.execute {
                    val (ok, msg) = DeltaKeyWatcher.applyManualKey(ctx, keyVal)
                    sendEmbed(ch, if (ok) "✅ Key Updated ($cl)" else "❌ Key Update Failed ($cl)", msg, if (ok) COLOR_GREEN else COLOR_RED)
                }
            }
            "!setconfig" -> {
                if (arg.isEmpty()) return
                ioExec.execute {
                    val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
                    val match = list.firstOrNull { it.user != "Empty" && it.user.equals(arg, ignoreCase = true) } ?: return@execute
                    var jsonPayload = ""
                    val atts = d.optJSONArray("attachments")
                    if (atts != null && atts.length() > 0) {
                        val fileUrl = atts.getJSONObject(0).optString("url")
                        if (fileUrl.isNotEmpty()) {
                            jsonPayload = runCatching {
                                restClient.newCall(Request.Builder().url(fileUrl).build()).execute().use { it.body?.string().orEmpty() }
                            }.getOrDefault("")
                        }
                    }
                    if (jsonPayload.isBlank()) {
                        val block = Regex("```(?:json)?\\s*([\\s\\S]+?)```").find(content)?.groupValues?.get(1)
                        if (!block.isNullOrBlank()) jsonPayload = block.trim()
                    }
                    if (jsonPayload.isNotBlank()) {
                        val dir = "/storage/emulated/0/Delta/Workspace/Nousigi Hub"
                        val fileName = "${match.user}_AnimeAdventures.json"
                        val tmp = File(ctx.cacheDir, fileName)
                        tmp.writeText(jsonPayload)
                        SuShell.exec("mkdir -p '$dir' && cp '${tmp.absolutePath}' '$dir/$fileName' && chmod 666 '$dir/$fileName'")
                        tmp.delete()
                        DeltaKeyWatcher.cleanBakFiles()
                        sendEmbed(ch, "✅ Nousigi Config Saved", "Saved `$fileName` on **$cl**.", COLOR_GREEN)
                    }
                }
            }
            "!pushscript" -> {
                val atts = d.optJSONArray("attachments") ?: return
                if (atts.length() == 0) return
                val att = atts.getJSONObject(0)
                val name = att.optString("filename")
                val url = att.optString("url")
                if (!name.endsWith(".lua", true) || url.isEmpty()) return
                ioExec.execute {
                    val body = runCatching {
                        restClient.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string().orEmpty() }
                    }.getOrDefault("")
                    if (body.isNotBlank()) {
                        val tmp = File(ctx.cacheDir, name)
                        tmp.writeText(body)
                        SuShell.exec(
                            "for d in /storage/emulated/0/Delta/Autoexecute /storage/emulated/0/Delta/AutoExcecute; do " +
                            "mkdir -p \"\${d}\" && cp '${tmp.absolutePath}' \"\${d}/$name\" && chmod 666 \"\${d}/$name\"; done"
                        )
                        tmp.delete()
                        DeltaKeyWatcher.cleanBakFiles()
                        sendEmbed(ch, "📜 Script Deployed ($cl)", "Copied `$name` to `Delta/Autoexecute/`.", COLOR_GREEN)
                    }
                }
            }
            "!scan" -> ioExec.execute {
                if (arg.isNotEmpty()) {
                    if (PilotCore.matchesCloudTarget(ctx, arg)) {
                        val (embed, buttons) = buildDeviceScanDashboard(cl)
                        sendEmbed(ch, embed.getString("title"), embed.getString("description"), COLOR_BLUE, extractFields(embed), buttons)
                    }
                } else {
                    collectAndPostSharedCloudMenu(ch, msgId, "scan_device", "📱 Select UGPhone to Inspect Device & Fleet")
                }
            }
            "!logout" -> ioExec.execute {
                collectAndPostSharedCloudMenu(ch, msgId, "l", "🚪 Select Cloud to Logout (Revoke Token + Wipe)")
            }
            "!delete" -> ioExec.execute {
                collectAndPostSharedCloudMenu(ch, msgId, "d", "🗑️ Select Cloud to Delete Account & History")
            }
            "!arrange" -> ioExec.execute {
                if (arg.isNotEmpty() && PilotCore.matchesCloudTarget(ctx, arg)) {
                    val n = PilotCore.arrange2x2(ctx)
                    sendEmbed(ch, "🪟 Arranged Windows ($cl)", "Organized **$n** logged-in clone(s) cleanly on screen.", COLOR_GREEN)
                } else if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "arrange", "🪟 Select Cloud to Arrange Windows", includeAllOption = true)
                }
            }
            "!logs" -> ioExec.execute {
                if (arg.isNotEmpty() && PilotCore.matchesCloudTarget(ctx, arg)) {
                    val dump = PilotCore.getLogs().takeLast(25).joinToString("\n").ifBlank { "No logs yet." }
                    sendEmbed(ch, "📜 Live Logs ($cl)", "```\n${dump.take(1800)}\n```", COLOR_BLUE)
                } else if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "logs", "📜 Select Cloud to View Live Logs")
                }
            }
            "!killall" -> ioExec.execute {
                if (arg.isNotEmpty() && PilotCore.matchesCloudTarget(ctx, arg)) {
                    val list = Rejoiner.discoverClones()
                    list.forEach { SuShell.exec("am force-stop ${it.pkg}") }
                    sendEmbed(ch, "🛑 Force-Stopped ($cl)", "Stopped **${list.size}** clones.", COLOR_RED)
                } else if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "killall", "🛑 Select Cloud to Force-Stop All Clones", includeAllOption = true)
                }
            }
            "!reboot" -> ioExec.execute {
                if (arg.isNotEmpty() && PilotCore.matchesCloudTarget(ctx, arg)) {
                    sendEmbed(ch, "🔄 Rebooting ($cl)", "Rebooting device now...", COLOR_RED)
                    Thread.sleep(1000)
                    SuShell.exec("reboot")
                } else if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "reboot", "🔄 Select Cloud Phone to Reboot")
                }
            }
            "!changeslot" -> ioExec.execute {
                if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "cs1", "📦 Select Source Cloud (Account Location)")
                } else {
                    val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
                    val match = list.firstOrNull { it.user != "Empty" && it.user.equals(arg, ignoreCase = true) }
                    if (match != null) {
                        val title = "📦 Moving `${match.user}` (from $cl)"
                        val sentRes = sendEmbed(ch, title, "Select Destination Cloud Phone:", COLOR_BLUE)
                        val anchorId = runCatching { JSONObject(sentRes).getString("id") }.getOrDefault(msgId)
                        collectAndPostSharedCloudMenu(ch, anchorId, "cs_dst:$cl:${match.pkg}:${match.user}", title)
                    }
                }
            }
            "!rename" -> {
                if (arg.isEmpty()) {
                    ioExec.execute { postSingleCoordinatorEmbed(ch, msgId, "⚠️ Missing Name", "Usage: `!rename <New Cloud Name>`", COLOR_AMBER, null) }
                } else {
                    ioExec.execute {
                        collectAndPostSharedCloudMenu(ch, msgId, "r:$arg", "✏️ Select Cloud to Rename to `$arg`")
                    }
                }
            }
            "!update" -> {
                if (arg.isNotEmpty()) PilotCore.saveUpdateUrl(ctx, arg)
                ioExec.execute {
                    runCoordinatedOtaUpdate(ch, msgId)
                }
            }
            "!sschannel" -> {
                PilotCore.saveSsChannel(ctx, ch)
                ioExec.execute {
                    val won = postSingleCoordinatorEmbed(
                        ch, msgId, "✅ Alert & Screenshot Channel Set",
                        "All online UGPhones synced to `<#$ch>`.", COLOR_GREEN, null
                    )
                    if (!won) PilotCore.log("[SYNC] Screenshot channel synced to $ch")
                }
            }
            "!ss" -> ioExec.execute {
                if (arg.equals("all", ignoreCase = true)) {
                    captureAndSendAll(ch)
                } else if (arg.isNotEmpty() && PilotCore.matchesCloudTarget(ctx, arg)) {
                    captureAndSendAll(ch)
                } else if (arg.isEmpty()) {
                    collectAndPostSharedCloudMenu(ch, msgId, "ss", "📸 Select Cloud to Screenshot")
                }
            }
            "!checkstatus" -> {
                if (arg.isEmpty()) {
                    ioExec.execute { postSingleCoordinatorEmbed(ch, msgId, "⚠️ Missing Username", "Usage: `!checkstatus <username>`", COLOR_AMBER, null) }
                } else {
                    ioExec.execute { sendAccountShot(ch, msgId, arg) }
                }
            }
            "!search" -> {
                if (arg.isEmpty()) {
                    ioExec.execute { postSingleCoordinatorEmbed(ch, msgId, "⚠️ Missing Username", "Usage: `!search <username>`", COLOR_AMBER, null) }
                    return
                }
                ioExec.execute {
                    val list = PilotCore.scanRbx(ctx)
                    val q = arg.lowercase()
                    val hits = list.mapIndexedNotNull { i, a ->
                        if (a.user != "Empty" && (a.user.lowercase().contains(q) || PilotCore.similarity(q, a.user.lowercase()) >= 0.45)) {
                            PilotCore.fmtLine(i, a)
                        } else null
                    }
                    if (hits.isNotEmpty()) {
                        sendEmbed(ch, "🔍 Match Found on $cl", hits.joinToString("\n"), COLOR_GREEN)
                    } else {
                        runCatching { Thread.sleep(2400L) }
                        if (!hasBotRepliedAfter(ch, msgId)) {
                            postSingleCoordinatorEmbed(ch, msgId, "⚠️ Account Not Found", "No matching account found for `$arg` on any online cloud phone.", COLOR_AMBER, null)
                        }
                    }
                }
            }
            "!config" -> {
                ioExec.execute {
                    val code = PilotCore.makeCode(ctx, autoRoot = true)
                    val won = postSingleCoordinatorEmbed(
                        ch,
                        msgId,
                        "📋 Full Pilot Sync Code",
                        "Includes **Bot Identity + Rejoiner + Key Settings**:\n```\n$code\n```",
                        COLOR_BLUE,
                        null
                    )
                    if (won) {
                        val dmRes = apiPost("https://discord.com/api/v10/users/@me/channels", JSONObject().put("recipient_id", authorId))
                        val dmCh = runCatching { JSONObject(dmRes).getString("id") }.getOrDefault("")
                        if (dmCh.isNotEmpty()) {
                            sendEmbed(dmCh, "📋 Your Full Pilot Sync Code", "`$code`\n```\n$code\n```", COLOR_BLUE)
                        }
                    }
                }
            }
            else -> ioExec.execute {
                postSingleCoordinatorEmbed(ch, msgId, "⚠️ Unknown Command", "Type `!help` to view all available commands.", COLOR_AMBER, null)
            }
        }
    }

    private fun extractFields(embed: JSONObject): List<Triple<String, String, Boolean>> {
        val arr = embed.optJSONArray("fields") ?: return emptyList()
        val list = mutableListOf<Triple<String, String, Boolean>>()
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i)
            list.add(Triple(f.optString("name"), f.optString("value"), f.optBoolean("inline")))
        }
        return list
    }

    private fun postLoginSlotMenuToChannel(ch: String, cloud: String) {
        val list = PilotCore.scanRbx(ctx)
        if (list.isEmpty()) {
            sendEmbed(ch, "📱 $cloud", "No Roblox instances found.", COLOR_AMBER)
            return
        }
        val opts = JSONArray()
        list.take(25).forEachIndexed { idx, a ->
            opts.put(
                JSONObject()
                    .put("label", "[${idx + 1}] ${a.user} [${a.status}] (${a.pkg.removePrefix("com.roblox.")})".take(100))
                    .put("value", a.pkg.take(100))
                    .put("description", "Login Roblox account into ${a.pkg}".take(100))
            )
        }
        val menu = JSONObject().put("type", 3).put("custom_id", "pilot_login_slot:go:$cloud")
            .put("placeholder", "Select Roblox slot on $cloud...").put("options", opts)
        val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
        sendEmbed(ch, "🔐 Select Slot ($cloud)", PilotCore.fmtAll(list), COLOR_BLUE, components = row)
    }

    private fun buildDeviceScanDashboard(cloud: String): Pair<JSONObject, JSONArray> {
        val specs = PilotCore.collectDeviceSpecs(ctx)
        val scanList = PilotCore.scanRbx(ctx)
        val slotsText = if (scanList.isEmpty()) "No `com.roblox.clien*` clones installed." else PilotCore.fmtAll(scanList)

        val fields = mutableListOf<Triple<String, String, Boolean>>()
        specs.forEach { (k, v) -> fields.add(Triple(k, v, true)) }
        fields.add(Triple("🎮 Roblox Slots (${scanList.size})", slotsText, false))

        val embed = buildEmbed(
            title = "📱 $cloud — Device & Fleet Dashboard",
            description = "Live hardware telemetry, active executor slots, and instant key/config/device controls:",
            color = COLOR_BLUE,
            fields = fields
        )

        fun btn(label: String, customId: String, style: Int): JSONObject =
            JSONObject()
                .put("type", 2)
                .put("style", style)
                .put("label", label)
                .put("custom_id", customId)

        val row1 = JSONObject().put("type", 1).put(
            "components", JSONArray()
                .put(btn("🔑 Check Nousigi Key", "pilot_dev:check_nousigi:$cloud", 1))
                .put(btn("⏳ Check Delta Key", "pilot_dev:check_delta:$cloud", 1))
                .put(btn("✏️ Change Nousigi Key", "pilot_dev:change_nousigi:$cloud", 3))
                .put(btn("🎛️ Nousigi Config", "pilot_dev:nousigi_cfg:$cloud", 1))
                .put(btn("🔁 Rejoin All", "pilot_dev:rejoin_all:$cloud", 3))
        )

        val row2 = JSONObject().put("type", 1).put(
            "components", JSONArray()
                .put(btn("📥 Pull Key from Host", "pilot_dev:pull_key:$cloud", 3))
                .put(btn("🛑 Kill All", "pilot_dev:kill_all:$cloud", 4))
                .put(btn("🪟 Arrange Windows", "pilot_dev:arrange:$cloud", 2))
                .put(btn("📸 Screenshot", "pilot_dev:ss:$cloud", 2))
                .put(btn("🔄 Reboot Device", "pilot_dev:reboot:$cloud", 4))
        )

        return embed to JSONArray().put(row1).put(row2)
    }

    private fun postSingleCoordinatorEmbed(
        ch: String,
        anchorMsgId: String,
        title: String,
        description: String,
        color: Int,
        components: JSONArray?
    ): Boolean {
        runCatching { Thread.sleep(cloudJitterMs()) }
        if (findCanonicalEmbedMessage(ch, anchorMsgId, title) != null) return false

        val postedRaw = sendEmbed(ch, title, description, color, emptyList(), components)
        val postedId = runCatching { JSONObject(postedRaw).getString("id") }.getOrDefault("")
        if (postedId.isEmpty()) return false

        runCatching { Thread.sleep(450L) }
        val canonical = findCanonicalEmbedMessage(ch, anchorMsgId, title)
        if (canonical != null && canonical.optString("id") != postedId) {
            apiDelete("https://discord.com/api/v10/channels/$ch/messages/$postedId")
            return false
        }
        return true
    }

    private fun naturalCompare(a: String, b: String): Int {
        val rx = Regex("""(\d+|\D+)""")
        val pa = rx.findAll(a).map { it.value }.toList()
        val pb = rx.findAll(b).map { it.value }.toList()
        for (i in 0 until min(pa.size, pb.size)) {
            val na = pa[i].toLongOrNull()
            val nb = pb[i].toLongOrNull()
            val cmp = if (na != null && nb != null) na.compareTo(nb) else pa[i].compareTo(pb[i], ignoreCase = true)
            if (cmp != 0) return cmp
        }
        return pa.size.compareTo(pb.size)
    }

    private fun collectAndPostSharedCloudMenu(
        ch: String,
        anchorMsgId: String,
        mode: String,
        title: String,
        includeAllOption: Boolean = false
    ) {
        val myCloud = PilotCore.getCloud(ctx)
        val myVer = PilotCore.APP_VERSION

        val rankJitter = (abs(myCloud.hashCode()) % 18) * 145L + 150L
        runCatching { Thread.sleep(rankJitter) }

        var existing = findCanonicalEmbedMessage(ch, anchorMsgId, title)
        if (existing == null) {
            val opts = JSONArray()
            if (includeAllOption) {
                opts.put(
                    JSONObject()
                        .put("label", "🌐 ALL ONLINE CLOUDS")
                        .put("value", "ALL")
                        .put("description", "Apply across every online UGPhone")
                )
            }
            opts.put(
                JSONObject()
                    .put("label", "📱 $myCloud".take(100))
                    .put("value", myCloud.take(100))
                    .put("description", "$myVer • Tap to select".take(100))
            )
            val menu = JSONObject()
                .put("type", 3)
                .put("custom_id", "pilot_cloud:$mode:row0")
                .put("placeholder", "Select Cloud Phone...")
                .put("options", opts)
            val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
            val postedRaw = sendEmbed(ch, title, "Choose a UGPhone from the dropdown below (or pass cloud name directly):", COLOR_BLUE, emptyList(), row)
            val postedId = runCatching { JSONObject(postedRaw).getString("id") }.getOrDefault("")

            runCatching { Thread.sleep(500L) }
            val canonical = findCanonicalEmbedMessage(ch, anchorMsgId, title)
            if (canonical != null && postedId.isNotEmpty() && canonical.optString("id") != postedId) {
                apiDelete("https://discord.com/api/v10/channels/$ch/messages/$postedId")
                existing = canonical
            } else {
                return
            }
        }

        val targetId = existing.optString("id")
        if (targetId.isEmpty()) return

        repeat(3) { attempt ->
            if (attempt > 0) {
                runCatching { Thread.sleep(((abs(myCloud.hashCode()) % 12) * 160L) + 250L) }
            }
            val latestRaw = apiGet("https://discord.com/api/v10/channels/$ch/messages/$targetId")
            val latestMsg = runCatching { JSONObject(latestRaw) }.getOrNull() ?: return
            val comps = latestMsg.optJSONArray("components") ?: return

            val seenClouds = LinkedHashMap<String, JSONObject>()
            var hasAllOpt = includeAllOption
            for (r in 0 until comps.length()) {
                val rowComps = comps.getJSONObject(r).optJSONArray("components") ?: continue
                for (c in 0 until rowComps.length()) {
                    val opts = rowComps.getJSONObject(c).optJSONArray("options") ?: continue
                    for (o in 0 until opts.length()) {
                        val opt = opts.getJSONObject(o)
                        val v = opt.optString("value")
                        if (v == "ALL") hasAllOpt = true
                        else if (v.isNotEmpty()) seenClouds[v] = opt
                    }
                }
            }

            if (seenClouds.containsKey(myCloud)) return

            seenClouds[myCloud] = JSONObject()
                .put("label", "📱 $myCloud".take(100))
                .put("value", myCloud.take(100))
                .put("description", "$myVer • Tap to select".take(100))

            val sortedOpts = mutableListOf<JSONObject>()
            if (hasAllOpt) {
                sortedOpts.add(
                    JSONObject()
                        .put("label", "🌐 ALL ONLINE CLOUDS")
                        .put("value", "ALL")
                        .put("description", "Apply across all ${seenClouds.size} online clouds")
                )
            }
            seenClouds.keys.sortedWith { a, b -> naturalCompare(a, b) }.forEach { k ->
                seenClouds[k]?.let { sortedOpts.add(it) }
            }

            val newRows = JSONArray()
            val chunks = sortedOpts.chunked(25).take(5)
            chunks.forEachIndexed { idx, chunk ->
                val arr = JSONArray()
                chunk.forEach { arr.put(it) }
                val ph = if (chunks.size > 1) {
                    "Select Cloud (${idx * 25 + 1}–${idx * 25 + chunk.size})..."
                } else {
                    "Select Cloud (${seenClouds.size} online)..."
                }
                val menu = JSONObject()
                    .put("type", 3)
                    .put("custom_id", "pilot_cloud:$mode:row$idx")
                    .put("placeholder", ph)
                    .put("options", arr)
                newRows.put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
            }

            apiPatch("https://discord.com/api/v10/channels/$ch/messages/$targetId", JSONObject().put("components", newRows))
        }
    }

    private fun findCanonicalEmbedMessage(ch: String, anchorMsgId: String, embedTitlePrefix: String): JSONObject? {
        if (botId.isEmpty() || anchorMsgId.isEmpty()) return null
        val raw = apiGet("https://discord.com/api/v10/channels/$ch/messages?after=$anchorMsgId&limit=15")
        return runCatching {
            val arr = JSONArray(raw)
            val matches = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                if (m.optJSONObject("author")?.optString("id") != botId) continue
                val embeds = m.optJSONArray("embeds") ?: continue
                if (embeds.length() > 0 && embeds.getJSONObject(0).optString("title").startsWith(embedTitlePrefix)) {
                    matches.add(m)
                }
            }
            matches.minByOrNull { it.optString("id").toLongOrNull() ?: Long.MAX_VALUE }
        }.getOrNull()
    }

    private fun hasBotRepliedAfter(ch: String, triggerMsgId: String): Boolean {
        if (botId.isEmpty() || triggerMsgId.isEmpty()) return false
        val afterRaw = apiGet("https://discord.com/api/v10/channels/$ch/messages?after=$triggerMsgId&limit=10")
        return runCatching {
            val arr = JSONArray(afterRaw)
            (0 until arr.length()).any { i ->
                arr.getJSONObject(i).optJSONObject("author")?.optString("id") == botId
            }
        }.getOrDefault(false)
    }

    private fun handleTransferAttachment(d: JSONObject, filename: String, fileUrl: String) {
        val stem = filename.removePrefix("pilot_xfer__").removeSuffix(".tar.gz")
        val parts = stem.split("__")
        if (parts.size < 5) return
        val srcCloud = parts[0]
        val srcPkg = parts[1]
        val srcUser = parts[2]
        val dstCloud = parts[3]
        val dstPkg = parts[4]
        val myCloud = PilotCore.getCloud(ctx)
        if (!dstCloud.equals(myCloud, ignoreCase = true)) return

        val ch = d.optString("channel_id")
        val msgId = d.optString("id")
        if (fileUrl.isEmpty()) return

        PilotCore.log("[XFER-IN] Receiving $srcUser from $srcCloud -> $dstPkg")
        val tmpBundle = File(ctx.cacheDir, "recv_${System.nanoTime()}.tar.gz")
        val downloaded = runCatching {
            val req = Request.Builder().url(fileUrl).build()
            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val bytes = resp.body?.bytes() ?: return@use false
                FileOutputStream(tmpBundle).use { it.write(bytes) }
                true
            }
        }.getOrDefault(false)

        if (!downloaded) {
            sendEmbed(ch, "❌ Slot Transfer Failed ($myCloud)", "Failed to download transfer bundle for **$srcUser**.", COLOR_RED)
            return
        }

        val (ok, scriptCount) = PilotCore.restoreAccountBundle(ctx, dstPkg, srcUser, tmpBundle)
        if (msgId.isNotEmpty()) apiDelete("https://discord.com/api/v10/channels/$ch/messages/$msgId")

        if (ok) {
            PilotCore.log("[XFER-OK] $srcUser restored to $dstPkg (+$scriptCount JSON/script files)")
            sendEmbed(
                ch,
                "✅ Slot Transfer Complete",
                "• **Account:** `$srcUser`\n" +
                "• **From:** **$srcCloud** (`$srcPkg` → now Empty)\n" +
                "• **To:** **$myCloud** (`$dstPkg`)\n" +
                "• **Nousigi / Workspace JSONs Restored:** `$scriptCount` file(s)",
                COLOR_GREEN
            )
        } else {
            sendEmbed(ch, "❌ Slot Transfer Failed ($myCloud)", "Target package `$dstPkg` not found on this cloud phone.", COLOR_RED)
        }
    }

    private fun sendHelp(ch: String, triggerMsgId: String) {
        val fields = listOf(
            Triple(
                "📡 Webhook Setup & Auto Screenshots",
                "• `!setup [optional_webhook_url]` — Set this channel as the Webhook & **auto 5-minute whole-device screenshot** channel (also receives Delta key links)\n" +
                "• `!setup off` — Pause automatic 5-minute screenshots\n" +
                "• `!deltalink [cloud]` — Grab a Delta key link & send it to your `!setup` webhook",
                false
            ),
            Triple(
                "📱 Device Dashboard, Keys & Nousigi UI",
                "• `!scan [cloud]` — Inspect **device specs + slots** (`Check Nousigi/Delta Key`, `Change Key`, `Nousigi Config`, `Rejoin All`, `Kill All`, `Arrange Windows`, `Screenshot`, `Reboot`)\n" +
                "• `!nousigi [username]` — Edit Nousigi Auto Joiners, Webhooks & JSON settings in Discord\n" +
                "• `!health` / `!setkey [cloud] <key>`",
                false
            ),
            Triple(
                "🔐 Accounts, Rejoiner & Live Status (Server Role-Locked)",
                "• `!login [cloud]` / `!logout` / `!delete` / `!changeslot [username]`\n" +
                "• `!autorejoin` (`!ar`) / `!rejoin <user>` / `!pause <user>` / `!resume <user>`\n" +
                "• `!checkstatus <user>` / `!ss [cloud|all]` / `!sschannel` / `!setconfig <user>` / `!pushscript`\n" +
                "• `!createconfig` / `!config` / `!rename <name>` / `!update`",
                false
            )
        )

        val won = postSingleCoordinatorEmbed(
            ch,
            triggerMsgId,
            "📖 Tae ni Tmaryz Commands (${PilotCore.APP_VERSION})",
            "Commands are server-only (DMs blocked) and locked to your configured **Allowed Role ID(s)**:",
            COLOR_BLUE,
            null
        )
        if (won) {
            val canonical = findCanonicalEmbedMessage(ch, triggerMsgId, "📖 Tae ni Tmaryz Commands")
            val targetId = canonical?.optString("id").orEmpty()
            if (targetId.isNotEmpty()) {
                apiPatch(
                    "https://discord.com/api/v10/channels/$ch/messages/$targetId",
                    JSONObject().put("embeds", JSONArray().put(buildEmbed("📖 Tae ni Tmaryz Commands (${PilotCore.APP_VERSION})", "Commands are server-only (DMs blocked) and locked to your configured **Allowed Role ID(s)**:", COLOR_BLUE, fields)))
                )
            }
        }
    }

    private fun openCreateConfigModal(id: String, token: String, targetCloud: String) {
        val fToken = JSONObject()
            .put("type", 4).put("custom_id", "token")
            .put("label", "Bot Token (put 1 @ inside to bypass)")
            .put("style", 1).put("min_length", 20).put("max_length", 150)
            .put("placeholder", "Paste token with one @ inside (e.g. MTIz...@abc.xyz)")
            .put("required", true)

        val fIds = JSONObject()
            .put("type", 4).put("custom_id", "ids")
            .put("label", "Allowed Role ID(s) (Server Only, comma-sep)")
            .put("style", 1).put("min_length", 15).put("max_length", 300)
            .put("placeholder", "1381256734403854436")
            .put("required", true)

        val fChan = JSONObject()
            .put("type", 4).put("custom_id", "ss_ch")
            .put("label", "Screenshot & Alert Channel ID (optional)")
            .put("style", 1).put("required", false)
            .put("placeholder", "Leave blank to keep existing")

        val fUpd = JSONObject()
            .put("type", 4).put("custom_id", "upd_url")
            .put("label", "Google Drive APK Update Link (optional)")
            .put("style", 1).put("required", false)
            .put("placeholder", "https://drive.google.com/file/d/.../view")

        val rows = JSONArray()
            .put(JSONObject().put("type", 1).put("components", JSONArray().put(fToken)))
            .put(JSONObject().put("type", 1).put("components", JSONArray().put(fIds)))
            .put(JSONObject().put("type", 1).put("components", JSONArray().put(fChan)))
            .put(JSONObject().put("type", 1).put("components", JSONArray().put(fUpd)))

        val modalData = JSONObject()
            .put("custom_id", "pilot_cfg_modal:$targetCloud")
            .put("title", "Create Pilot Sync Config")
            .put("components", rows)

        replyInteraction(id, token, 9, modalData)
    }

    private fun openLoginModal(id: String, token: String, targetCloud: String, pkg: String) {
        fun row(cid: String, label: String, req: Boolean, ph: String) = JSONObject().put("type", 1).put(
            "components", JSONArray().put(
                JSONObject()
                    .put("type", 4)
                    .put("custom_id", cid)
                    .put("label", label)
                    .put("style", 1)
                    .put("required", req)
                    .put("placeholder", ph)
            )
        )
        val modalData = JSONObject()
            .put("custom_id", "pilot_login_modal:$targetCloud:$pkg")
            .put("title", "Roblox Login ($targetCloud)")
            .put("components", JSONArray()
                .put(row("login_user", "Roblox Username", true, "Enter username"))
                .put(row("login_pass", "Roblox Password", true, "Enter password"))
                .put(row("login_backup", "2FA Backup Code (Optional)", false, "9-character backup code"))
            )
        replyInteraction(id, token, 9, modalData)
    }

    private fun openPutDeltaKeyModal(id: String, token: String, targetCloud: String) {
        val input = JSONObject()
            .put("type", 4)
            .put("custom_id", "delta_key_input")
            .put("label", "Delta Key")
            .put("style", 1)
            .put("min_length", 8)
            .put("max_length", 120)
            .put("placeholder", "Paste the Delta key here...")
            .put("required", true)

        val modalData = JSONObject()
            .put("custom_id", "pilot_delta_key_modal:$targetCloud")
            .put("title", "Put Delta Key ($targetCloud)".take(45))
            .put("components", JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(input))))

        replyInteraction(id, token, 9, modalData)
    }

    private fun openChangeNousigiKeyModal(id: String, token: String, targetCloud: String) {
        val current = DeltaKeyWatcher.inspectNousigiKey(ctx).keyFound.takeIf { it != "None" }.orEmpty()
        val input = JSONObject()
            .put("type", 4)
            .put("custom_id", "new_nousigi_key")
            .put("label", "New Nousigi / Luarmor Key")
            .put("style", 1)
            .put("min_length", 8)
            .put("max_length", 100)
            .put("placeholder", "Paste new 32-character Nousigi key...")
            .put("required", true)
        if (current.isNotEmpty()) input.put("value", current)

        val modalData = JSONObject()
            .put("custom_id", "pilot_nousigi_modal:$targetCloud")
            .put("title", "Change Nousigi Key ($targetCloud)")
            .put("components", JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(input))))

        replyInteraction(id, token, 9, modalData)
    }

    private fun openNousigiSettingModal(
        id: String,
        token: String,
        targetCloud: String,
        username: String,
        settingKey: String,
        currentValue: String
    ) {
        val input = JSONObject()
            .put("type", 4)
            .put("custom_id", "ns_val")
            .put("label", settingKey.take(45))
            .put("style", 1)
            .put("min_length", 0)
            .put("max_length", 300)
            .put("placeholder", "Enter value for $settingKey...")
            .put("required", false)
        if (currentValue.isNotEmpty()) input.put("value", currentValue.take(300))

        val modalData = JSONObject()
            .put("custom_id", "pilot_ns_val_modal:$targetCloud:$username:$settingKey")
            .put("title", "Edit Nousigi Setting ($username)".take(45))
            .put("components", JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(input))))

        replyInteraction(id, token, 9, modalData)
    }

    private fun onInteraction(d: JSONObject) {
        val intType = d.optInt("type")
        if (intType != 3 && intType != 5) return

        val guildId = d.optString("guild_id", "")
        if (guildId.isBlank()) return // Block all DM interactions

        val id = d.getString("id")
        val token = d.getString("token")
        val appId = d.optString("application_id").ifEmpty { botId }
        val user = d.optJSONObject("member")?.optJSONObject("user") ?: d.optJSONObject("user") ?: return
        val userId = user.optString("id")
        val memberRoles = d.optJSONObject("member")?.optJSONArray("roles")
        val ch = d.optString("channel_id")
        val msgObj = d.optJSONObject("message")
        val msgId = msgObj?.optString("id") ?: ""
        val data = d.getJSONObject("data")
        val cid = data.optString("custom_id")
        val myCloud = PilotCore.getCloud(ctx)

        if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
            if (cid.endsWith(":$myCloud", ignoreCase = true) || cid.contains(":$myCloud:", ignoreCase = true)) {
                replyEmbed(id, token, 4, "⛔ Unauthorized", "You need the configured **Allowed Role ID** to use this bot.", COLOR_RED)
            }
            return
        }

        if (intType == 5) {
            if (cid.startsWith("pilot_delta_key_modal:")) {
                val targetCloud = cid.removePrefix("pilot_delta_key_modal:")
                if (!targetCloud.equals(myCloud, ignoreCase = true)) return
                var deltaKey = ""
                val rows = data.optJSONArray("components")
                if (rows != null) {
                    for (r in 0 until rows.length()) {
                        val comps = rows.getJSONObject(r).optJSONArray("components") ?: continue
                        for (c in 0 until comps.length()) {
                            val item = comps.getJSONObject(c)
                            if (item.optString("custom_id") == "delta_key_input") {
                                deltaKey = item.optString("value", "").trim()
                            }
                        }
                    }
                }
                if (deltaKey.length < 8) {
                    replyEmbed(id, token, 4, "❌ Invalid Delta Key", "Please paste a valid Delta key (at least 8 characters).", COLOR_RED)
                    return
                }
                replyEmbed(
                    id, token, 4,
                    "⏳ Activating Delta Key ($myCloud)",
                    "Submitting Delta key on **$myCloud** and restarting all logged-in clones...",
                    COLOR_BLUE,
                    ephemeral = false
                )
                ioExec.execute {
                    val (ok, msg) = DeltaKeyWatcher.activateDeltaKeyAndRestartClones(ctx, deltaKey)
                    if (ch.isNotEmpty()) {
                        sendEmbed(
                            ch,
                            if (ok) "✅ Delta Key Activated ($myCloud)" else "❌ Delta Key Activation Failed ($myCloud)",
                            msg,
                            if (ok) COLOR_GREEN else COLOR_RED
                        )
                    }
                }
                return
            }

            if (cid.startsWith("pilot_ns_val_modal:")) {
                val p = cid.removePrefix("pilot_ns_val_modal:").split(":", limit = 3)
                if (p.size < 3 || !p[0].equals(myCloud, ignoreCase = true)) return
                if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) return
                val targetUser = p[1]
                val settingKey = p[2]
                var newVal = ""
                val rows = data.optJSONArray("components")
                if (rows != null) {
                    for (r in 0 until rows.length()) {
                        val comps = rows.getJSONObject(r).optJSONArray("components") ?: continue
                        for (c in 0 until comps.length()) {
                            val item = comps.getJSONObject(c)
                            if (item.optString("custom_id") == "ns_val") newVal = item.optString("value", "")
                        }
                    }
                }
                val cfgPath = NousigiConfigManager.ensureDefaultConfig(ctx, targetUser)
                val (ok, msg) = NousigiConfigManager.updateSettingValue(ctx, cfgPath, settingKey, newVal)
                if (!ok) {
                    replyEmbed(id, token, 4, "❌ Invalid Value", msg, COLOR_RED)
                } else {
                    val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, targetUser, cfgPath)
                    val respData = JSONObject()
                        .put("content", "")
                        .put("embeds", JSONArray().put(embed))
                        .put("components", rowsComp)
                    replyInteraction(id, token, 7, respData)
                }
                return
            }

            if (cid.startsWith("pilot_nousigi_modal:")) {
                val targetCloud = cid.removePrefix("pilot_nousigi_modal:")
                if (!targetCloud.equals(myCloud, ignoreCase = true)) return
                if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                    replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized to control this bot.", COLOR_RED)
                    return
                }
                var newKey = ""
                val rows = data.optJSONArray("components")
                if (rows != null) {
                    for (r in 0 until rows.length()) {
                        val comps = rows.getJSONObject(r).optJSONArray("components") ?: continue
                        for (c in 0 until comps.length()) {
                            val item = comps.getJSONObject(c)
                            if (item.optString("custom_id") == "new_nousigi_key") {
                                newKey = item.optString("value", "").trim()
                            }
                        }
                    }
                }
                val (ok, msg) = DeltaKeyWatcher.updateNousigiKeyEverywhere(ctx, newKey)
                replyEmbed(
                    id, token, 4,
                    if (ok) "✅ Nousigi Key Updated on $myCloud" else "❌ Failed to Update Nousigi Key",
                    msg,
                    if (ok) COLOR_GREEN else COLOR_RED,
                    ephemeral = false
                )
                return
            }

            if (cid.startsWith("pilot_login_modal:")) {
                val p = cid.removePrefix("pilot_login_modal:").split(":", limit = 2)
                if (p.size < 2 || !p[0].equals(myCloud, ignoreCase = true)) return
                val pkg = p[1]
                if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                    replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized.", COLOR_RED)
                    return
                }
                var rbxUser = ""
                var rbxPass = ""
                var rbxBackup = ""
                val rows = data.optJSONArray("components")
                if (rows != null) {
                    for (r in 0 until rows.length()) {
                        val comps = rows.getJSONObject(r).optJSONArray("components") ?: continue
                        for (c in 0 until comps.length()) {
                            val item = comps.getJSONObject(c)
                            when (item.optString("custom_id")) {
                                "login_user" -> rbxUser = item.optString("value", "").trim()
                                "login_pass" -> rbxPass = item.optString("value", "")
                                "login_backup" -> rbxBackup = item.optString("value", "").trim()
                            }
                        }
                    }
                }
                replyEmbed(id, token, 4, "🔐 Logging In ($myCloud)", "Logging **$rbxUser** into `$pkg`...", COLOR_BLUE)
                ioExec.execute {
                    val res = RobloxAutoLogin.performLogin(
                        ctx, pkg, rbxUser, rbxPass.toCharArray(), rbxBackup,
                        onCaptchaAlert = {
                            if (ch.isNotEmpty()) {
                                sendEmbed(ch, "🧩 CAPTCHA Detected ($myCloud)", "Solve the puzzle on `$pkg` within 90s — Pilot will complete 2FA automatically!", COLOR_AMBER)
                            }
                        }
                    )
                    PilotCore.scanRbx(ctx)
                    if (ch.isNotEmpty()) {
                        sendEmbed(ch, if (res.success) "✅ Login Complete ($myCloud)" else "❌ Login Failed ($myCloud)", res.message, if (res.success) COLOR_GREEN else COLOR_RED)
                    }
                }
                return
            }

            if (cid.startsWith("pilot_ar_modal:")) {
                val targetCloud = cid.removePrefix("pilot_ar_modal:")
                if (targetCloud != "ALL" && !targetCloud.equals(myCloud, ignoreCase = true)) return
                if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) return
                var targetLink = ""
                val rows = data.optJSONArray("components")
                if (rows != null) {
                    for (r in 0 until rows.length()) {
                        val comps = rows.getJSONObject(r).optJSONArray("components") ?: continue
                        for (c in 0 until comps.length()) {
                            val item = comps.getJSONObject(c)
                            if (item.optString("custom_id") == "target") targetLink = item.optString("value", "").trim()
                        }
                    }
                }
                val prev = Rejoiner.loadConfig(ctx)
                val updated = if (targetLink.startsWith("http", true)) {
                    prev.copy(enabled = true, privateServerLinks = targetLink)
                } else {
                    prev.copy(enabled = true, targetPlaceId = targetLink, privateServerLinks = "")
                }
                PilotCore.setRejoinArmedOnDisk(true)
                Rejoiner.saveConfig(ctx, updated)
                if (!Rejoiner.isRunning() && PilotCore.isRunning) Rejoiner.start(ctx)
                if (!targetCloud.equals("ALL", true) || myCloud.equals(PilotCore.getCloud(ctx), true)) {
                    replyEmbed(
                        id, token, 4,
                        "✅ Rejoiner Target Updated ($targetCloud)",
                        "New target: `${targetLink.ifEmpty { "Auto Last Place ID" }}`",
                        COLOR_GREEN
                    )
                }
                return
            }

            if (!cid.startsWith("pilot_cfg_modal:")) return
            val targetCloud = cid.removePrefix("pilot_cfg_modal:")
            if (!targetCloud.equals(myCloud, ignoreCase = true)) return
            if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized.", COLOR_RED)
                return
            }

            val fields = HashMap<String, String>()
            val rows = data.optJSONArray("components")
            if (rows != null) {
                for (r in 0 until rows.length()) {
                    val comps = rows.getJSONObject(r).optJSONArray("components") ?: continue
                    for (c in 0 until comps.length()) {
                        val item = comps.getJSONObject(c)
                        fields[item.optString("custom_id")] = item.optString("value", "")
                    }
                }
            }

            val cleanToken = PilotCore.cleanBotToken(fields["token"] ?: "")
            val idList = PilotCore.parseAllowedIds(fields["ids"] ?: "")
            if (cleanToken.length < 30 || !cleanToken.contains(".")) {
                replyEmbed(id, token, 4, "❌ Invalid Token", "Invalid Bot Token format after removing `@`.", COLOR_RED)
                return
            }
            if (idList.isEmpty()) {
                replyEmbed(id, token, 4, "❌ Missing IDs", "Enter at least one valid numeric User ID or Role ID.", COLOR_RED)
                return
            }

            val ssChan = (fields["ss_ch"] ?: "").trim().ifEmpty { PilotCore.getSsChannel(ctx) }
            val updUrl = (fields["upd_url"] ?: "").trim().ifEmpty { PilotCore.getUpdateUrl(ctx) }

            PilotCore.saveConfig(ctx, myCloud, cleanToken, idList.joinToString(","), ssChan, updUrl)
            val syncCode = PilotCore.makeCode(ctx, autoRoot = true)

            replyEmbed(
                id, token, 4,
                "✅ Full Tae ni Tmaryz Sync Code Generated",
                "• **Allowed Role IDs (${idList.size}):** `${idList.joinToString(", ")}`\n" +
                "• **Includes:** Bot Identity + Role Lock + Webhook/Auto-SS + Rejoiner Settings\n\n" +
                "**Paste into Tae ni Tmaryz → APPLY CODE (loads config only; tap Start Auto-Rejoiner when ready):**\n```\n$syncCode\n```",
                COLOR_GREEN
            )

            ioExec.execute {
                PilotCore.autoGrantRootAndPerms(ctx)
                val dmRes = apiPost("https://discord.com/api/v10/users/@me/channels", JSONObject().put("recipient_id", userId))
                val dmCh = runCatching { JSONObject(dmRes).getString("id") }.getOrDefault("")
                if (dmCh.isNotEmpty()) {
                    sendEmbed(dmCh, "📋 Your Full Pilot Sync Code", "`$syncCode`\n```\n$syncCode\n```", COLOR_BLUE)
                }
            }
            return
        }

        if (cid.startsWith("pilot_slotact:")) {
            val parts = cid.split(":", limit = 4)
            if (parts.size < 4) return
            val act = parts[1]
            val targetCloud = parts[2]
            val targetRef = parts[3]
            if (!targetCloud.equals(myCloud, ignoreCase = true)) return
            if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized.", COLOR_RED)
                return
            }

            when (act) {
                "rejoin" -> {
                    val slot = Rejoiner.slots[targetRef] ?: CloneSlot(targetRef)
                    replyEmbed(id, token, 4, "🔁 Rejoining Slot ($myCloud)", "Restarting **${slot.username.ifBlank { targetRef }}**...", COLOR_BLUE)
                    Rejoiner.queueStaggeredLaunch(ctx, slot, "!checkstatus Rejoin button")
                }
                "nousigi" -> {
                    deferInteraction(id, token, ephemeral = false)
                    val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, targetRef)
                    val body = JSONObject().put("content", "").put("embeds", JSONArray().put(embed)).put("components", rowsComp)
                    apiPatchNoAuth("https://discord.com/api/v10/webhooks/$appId/$token/messages/@original", body)
                }
                "refresh" -> {
                    replyEmbed(id, token, 4, "📸 Refreshing Status ($myCloud)", "Capturing cropped render for **$targetRef**...", COLOR_BLUE)
                    ioExec.execute { if (ch.isNotEmpty()) sendAccountShot(ch, "", targetRef) }
                }
                "togglepause" -> {
                    val cur = Rejoiner.slots[targetRef]?.paused ?: false
                    val updated = Rejoiner.setSlotPaused(ctx, targetRef, !cur)
                    replyEmbed(
                        id, token, 4,
                        if (!cur) "⏸️ Slot Paused ($myCloud)" else "▶️ Slot Resumed ($myCloud)",
                        "**${updated?.username?.ifBlank { targetRef } ?: targetRef}** is now **${if (!cur) "PAUSED" else "ACTIVE"}**.",
                        if (!cur) COLOR_AMBER else COLOR_GREEN
                    )
                }
            }
            return
        }

        if (cid.startsWith("pilot_ns_btn:")) {
            val p = cid.removePrefix("pilot_ns_btn:").split(":", limit = 5)
            if (p.size < 5) return
            val act = p[0]
            val targetCloud = p[1]
            val targetUser = p[2]
            val cat = p[3]
            val page = p[4].toIntOrNull() ?: 0
            if (!targetCloud.equals(myCloud, ignoreCase = true)) return
            if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) return

            if (act == "rejoin") {
                val list = PilotCore.scanRbx(ctx)
                val acc = list.firstOrNull { it.user.equals(targetUser, true) }
                if (acc != null) {
                    val slot = Rejoiner.slots.getOrPut(acc.pkg) { CloneSlot(acc.pkg, username = acc.user, status = "ACTIVE") }
                    Rejoiner.queueStaggeredLaunch(ctx, slot, "Nousigi UI Config Save")
                    replyEmbed(id, token, 4, "🔁 Rejoining $targetUser ($myCloud)", "Restarting `${acc.pkg}` to apply updated Nousigi JSON...", COLOR_GREEN)
                } else {
                    replyEmbed(id, token, 4, "⚠️ Slot Not Active", "Could not find an active slot for **$targetUser**.", COLOR_AMBER)
                }
                return
            }

            val nextPage = if (act == "next") page + 1 else (page - 1).coerceAtLeast(0)
            val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, targetUser, "", cat, nextPage)
            val respData = JSONObject().put("content", "").put("embeds", JSONArray().put(embed)).put("components", rowsComp)
            replyInteraction(id, token, 7, respData)
            return
        }

        if (cid.startsWith("pilot_dev:")) {
            val parts = cid.split(":", limit = 3)
            if (parts.size < 3) return
            val devAction = parts[1]
            val targetCloud = parts[2]

            if (devAction == "pull_key") {
                if (targetCloud.equals(myCloud, ignoreCase = true)) {
                    if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                        replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized.", COLOR_RED)
                        return
                    }
                    if (PilotCore.isKeyHost(ctx)) {
                        val pool = PilotCore.getKeyPool(ctx)
                        val hostKey = pool.firstOrNull()?.key
                        if (hostKey != null) {
                            DeltaKeyWatcher.updateNousigiKeyEverywhere(ctx, hostKey)
                            replyEmbed(id, token, 4, "👑 Host Key Applied ($myCloud)", "Re-applied Slot `1/${pool.size}` on Host and cleaned `.bak` files.", COLOR_GREEN)
                        } else {
                            replyEmbed(id, token, 4, "⚠️ Pool Empty", "Load keys first with `!addkeys` or the Host button in `CONFIG`.", COLOR_AMBER)
                        }
                    } else {
                        replyEmbed(id, token, 4, "📥 Requesting Key from Host ($myCloud)", "Waiting for Key Host UGPhone to assign your dedicated key...", COLOR_BLUE)
                    }
                } else if (PilotCore.isKeyHost(ctx) && !targetCloud.equals(myCloud, ignoreCase = true)) {
                    val claimed = PilotCore.assignNextPoolKeyToCloud(ctx, targetCloud)
                    if (claimed != null && ch.isNotEmpty()) {
                        sendEmbed(
                            ch,
                            "🔑 Key Transferred → $targetCloud (Slot ${claimed.slot}/5)",
                            "Assigned unique Nousigi key to **$targetCloud** (`1 key = 1 device` HWID safe).\nApplying to `Autoexecute` + `Nousigi Hub`...",
                            COLOR_GREEN,
                            customFooter = "PILOT_KEY_PUSH|${claimed.assignedCloud}|${claimed.key}"
                        )
                    } else if (ch.isNotEmpty()) {
                        sendEmbed(
                            ch,
                            "⚠️ No Free Keys in Host Pool ($myCloud)",
                            "All 5 slots in the Host pool are already locked to other devices (`!keypool` to inspect).",
                            COLOR_AMBER
                        )
                    }
                }
                return
            }

            if (!targetCloud.equals(myCloud, ignoreCase = true)) return

            if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized to control **$myCloud**.", COLOR_RED)
                return
            }

            if (devAction == "change_nousigi") {
                openChangeNousigiKeyModal(id, token, myCloud)
                return
            }

            deferInteraction(id, token, ephemeral = (devAction == "ss"))

            ioExec.execute {
                when (devAction) {
                    "check_nousigi" -> {
                        val rep = DeltaKeyWatcher.inspectNousigiKey(ctx)
                        editDeferredEmbed(
                            appId, token,
                            "${rep.title} ($myCloud)",
                            "${rep.summary}\n\n${rep.details}",
                            if (rep.isHealthy) COLOR_GREEN else COLOR_AMBER
                        )
                    }
                    "check_delta" -> {
                        val rep = DeltaKeyWatcher.inspectDeltaKey(ctx)
                        editDeferredEmbed(
                            appId, token,
                            "${rep.title} ($myCloud)",
                            "${rep.summary}\n\n${rep.details}",
                            if (rep.isHealthy) COLOR_GREEN else COLOR_AMBER
                        )
                    }
                    "nousigi_cfg" -> {
                        val list = PilotCore.scanRbx(ctx).filter { it.user != "Empty" }
                        if (list.isEmpty()) {
                            editDeferredEmbed(appId, token, "🎛️ Nousigi Config ($myCloud)", "No accounts found on **$myCloud**.", COLOR_AMBER)
                        } else if (list.size == 1) {
                            val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, list[0].user)
                            val body = JSONObject().put("content", "").put("embeds", JSONArray().put(embed)).put("components", rowsComp)
                            apiPatchNoAuth("https://discord.com/api/v10/webhooks/$appId/$token/messages/@original", body)
                        } else {
                            val opts = JSONArray()
                            list.take(25).forEach { a ->
                                opts.put(JSONObject().put("label", "${a.user} [${a.status}]").put("value", a.user))
                            }
                            val menu = JSONObject().put("type", 3).put("custom_id", "pilot_ns_acc:pick:$myCloud")
                                .put("placeholder", "Select account on $myCloud...").put("options", opts)
                            val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
                            editDeferredEmbed(appId, token, "🎛️ Select Account ($myCloud)", "Choose an account to configure its Nousigi JSON:", COLOR_PURPLE, components = row)
                        }
                    }
                    "rejoin_all" -> {
                        editDeferredEmbed(appId, token, "🔁 Rejoin All Queued ($myCloud)", "Restarting active logged-in clones only (skipping Empty/Logged Out)...", COLOR_BLUE)
                        Rejoiner.killAllAndStaggeredRejoin(ctx, "!scan Rejoin All button")
                    }
                    "kill_all" -> {
                        val list = Rejoiner.discoverClones()
                        list.forEach { SuShell.exec("am force-stop ${it.pkg}") }
                        editDeferredEmbed(appId, token, "🛑 Force-Stopped Clones ($myCloud)", "Stopped **${list.size}** Roblox clone(s).", COLOR_RED)
                    }
                    "arrange" -> {
                        val n = PilotCore.arrange2x2(ctx)
                        editDeferredEmbed(appId, token, "🪟 Arranged Windows ($myCloud)", "Organized **$n** logged-in clone(s) cleanly on screen.", COLOR_GREEN)
                    }
                    "ss" -> {
                        editDeferredEmbed(appId, token, "📸 Capturing Screenshot ($myCloud)", "Uploading full device screen...", COLOR_BLUE)
                        if (ch.isNotEmpty()) captureAndSendAll(ch)
                    }
                    "reboot" -> {
                        editDeferredEmbed(appId, token, "🔄 Rebooting Device ($myCloud)", "Rebooting UGPhone now...", COLOR_RED)
                        Thread.sleep(1200)
                        SuShell.exec("reboot")
                    }
                }
            }
            return
        }

        if (cid.startsWith("pilot_delta_key_btn:")) {
            val targetCloud = cid.removePrefix("pilot_delta_key_btn:")
            if (!targetCloud.equals(myCloud, ignoreCase = true)) return
            openPutDeltaKeyModal(id, token, myCloud)
            return
        }

        if (cid.startsWith("pilot_cfg_btn:open:")) {
            val targetCloud = cid.removePrefix("pilot_cfg_btn:open:")
            if (!targetCloud.equals(myCloud, ignoreCase = true)) return
            if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized.", COLOR_RED)
                return
            }
            openCreateConfigModal(id, token, myCloud)
            return
        }

        val vals = data.optJSONArray("values") ?: return
        val sel = vals.optString(0).trim()

        if (cid.startsWith("pilot_ns_acc:")) {
            val targetCloud = cid.removePrefix("pilot_ns_acc:pick:")
            if (!targetCloud.equals(myCloud, ignoreCase = true)) return
            val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, sel)
            val respData = JSONObject().put("content", "").put("embeds", JSONArray().put(embed)).put("components", rowsComp)
            replyInteraction(id, token, 7, respData)
            return
        }
        if (cid.startsWith("pilot_ns_cat:")) {
            val p = cid.removePrefix("pilot_ns_cat:").split(":", limit = 3)
            if (p.size < 3 || !p[0].equals(myCloud, ignoreCase = true)) return
            val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, p[1], "", sel, 0)
            val respData = JSONObject().put("content", "").put("embeds", JSONArray().put(embed)).put("components", rowsComp)
            replyInteraction(id, token, 7, respData)
            return
        }
        if (cid.startsWith("pilot_ns_file:")) {
            val p = cid.removePrefix("pilot_ns_file:").split(":", limit = 2)
            if (p.size < 2 || !p[0].equals(myCloud, ignoreCase = true)) return
            val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, p[1], sel, "All", 0)
            val respData = JSONObject().put("content", "").put("embeds", JSONArray().put(embed)).put("components", rowsComp)
            replyInteraction(id, token, 7, respData)
            return
        }
        if (cid.startsWith("pilot_ns_edit:")) {
            val p = cid.removePrefix("pilot_ns_edit:").split(":", limit = 4)
            if (p.size < 4 || !p[0].equals(myCloud, ignoreCase = true)) return
            val targetUser = p[1]
            val cat = p[2]
            val page = p[3].toIntOrNull() ?: 0
            val cfgPath = NousigiConfigManager.ensureDefaultConfig(ctx, targetUser)
            val entry = NousigiConfigManager.readSettings(cfgPath).firstOrNull { it.key == sel } ?: return
            if (entry.type == "bool") {
                NousigiConfigManager.toggleBooleanSetting(ctx, cfgPath, sel)
                val (embed, rowsComp) = buildNousigiEditorPayload(myCloud, targetUser, cfgPath, cat, page)
                val respData = JSONObject().put("content", "").put("embeds", JSONArray().put(embed)).put("components", rowsComp)
                replyInteraction(id, token, 7, respData)
            } else {
                openNousigiSettingModal(id, token, myCloud, targetUser, sel, entry.valueStr)
            }
            return
        }

        val firstColon = cid.indexOf(':')
        val lastColon = cid.lastIndexOf(':')
        if (firstColon <= 0 || lastColon <= firstColon) return

        val kind = cid.substring(0, firstColon)
        val mode = cid.substring(firstColon + 1, lastColon)
        val suffix = cid.substring(lastColon + 1)

        if (kind == "pilot_cloud") {
            val isAll = sel.equals("ALL", ignoreCase = true)
            if (!isAll && !sel.equals(myCloud, ignoreCase = true)) return
            if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
                if (!isAll) replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized.", COLOR_RED)
                return
            }

            if (mode == "scan_device") {
                deferInteraction(id, token, ephemeral = false)
                ioExec.execute {
                    val (embed, buttons) = buildDeviceScanDashboard(myCloud)
                    val body = JSONObject()
                        .put("content", "")
                        .put("embeds", JSONArray().put(embed))
                        .put("components", buttons)
                    apiPatchNoAuth("https://discord.com/api/v10/webhooks/$appId/$token/messages/@original", body)
                }
                return
            }

            if (mode == "nousigi_pick") {
                deferInteraction(id, token, ephemeral = false)
                ioExec.execute {
                    val list = PilotCore.scanRbx(ctx).filter { it.user != "Empty" }
                    if (list.isEmpty()) {
                        editDeferredEmbed(appId, token, "🎛️ $myCloud", "No accounts found on **$myCloud**.", COLOR_AMBER)
                        return@execute
                    }
                    val opts = JSONArray()
                    list.take(25).forEach { a ->
                        opts.put(JSONObject().put("label", "${a.user} [${a.status}] (${a.pkg.removePrefix("com.roblox.")})").put("value", a.user))
                    }
                    val menu = JSONObject().put("type", 3).put("custom_id", "pilot_ns_acc:pick:$myCloud")
                        .put("placeholder", "Select account on $myCloud...").put("options", opts)
                    val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
                    editDeferredEmbed(appId, token, "🎛️ Select Account ($myCloud)", PilotCore.fmtAll(list), COLOR_PURPLE, components = row)
                }
                return
            }

            if (mode == "ar") {
                if (isAll) {
                    runCatching { Thread.sleep(cloudJitterMs()) }
                    if (hasBotRepliedAfter(ch, msgId)) return
                }
                sendRejoinerPanelReply(id, token, if (isAll) "ALL" else myCloud)
                return
            }

            if (mode == "arrange") {
                if (!isAll) deferInteraction(id, token, ephemeral = true)
                ioExec.execute {
                    val n = PilotCore.arrange2x2(ctx)
                    if (!isAll) editDeferredEmbed(appId, token, "🪟 Arranged Windows ($myCloud)", "Organized **$n** logged-in clone(s) cleanly on screen.", COLOR_GREEN)
                    else sendEmbed(ch, "🪟 Arranged Windows ($myCloud)", "Organized **$n** logged-in clone(s) cleanly on screen.", COLOR_GREEN)
                }
                return
            }

            if (mode == "killall") {
                if (!isAll) deferInteraction(id, token, ephemeral = true)
                ioExec.execute {
                    val list = Rejoiner.discoverClones()
                    list.forEach { SuShell.exec("am force-stop ${it.pkg}") }
                    if (!isAll) editDeferredEmbed(appId, token, "🛑 Force-Stopped ($myCloud)", "Stopped **${list.size}** clones.", COLOR_RED)
                    else sendEmbed(ch, "🛑 Force-Stopped ($myCloud)", "Stopped **${list.size}** clones.", COLOR_RED)
                }
                return
            }

            if (mode == "logs") {
                val dump = PilotCore.getLogs().takeLast(25).joinToString("\n").ifBlank { "No logs yet." }
                replyEmbed(id, token, 4, "📜 Live Logs ($myCloud)", "```\n${dump.take(1800)}\n```", COLOR_BLUE)
                return
            }

            if (mode == "reboot") {
                replyEmbed(id, token, 4, "🔄 Rebooting ($myCloud)", "Rebooting device now...", COLOR_RED)
                ioExec.execute {
                    Thread.sleep(1000)
                    SuShell.exec("reboot")
                }
                return
            }

            if (mode.startsWith("r:")) {
                val newName = mode.removePrefix("r:").trim()
                PilotCore.setCloudName(ctx, newName)
                PilotCore.log("[RENAME] $myCloud -> $newName")
                replyEmbed(id, token, 4, "✅ Cloud Renamed", "Renamed **$myCloud** to **$newName**.", COLOR_GREEN)
                return
            }

            if (mode == "ss") {
                replyEmbed(id, token, 4, "📸 Capturing Screen ($myCloud)", "Uploading full screen...", COLOR_BLUE)
                ioExec.execute { if (ch.isNotEmpty()) captureAndSendAll(ch) }
                return
            }

            if (mode.startsWith("cs_dst:")) {
                val srcParts = mode.removePrefix("cs_dst:").split(":", limit = 3)
                if (srcParts.size < 3) return
                val srcCloud = srcParts[0]
                val srcPkg = srcParts[1]
                val srcUser = srcParts[2]

                deferInteraction(id, token, ephemeral = true)
                ioExec.execute {
                    val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
                    val opts = JSONArray()
                    list.forEachIndexed { i, a ->
                        if (!(myCloud.equals(srcCloud, ignoreCase = true) && a.pkg == srcPkg)) {
                            opts.put(
                                JSONObject()
                                    .put("label", "[${i + 1}] ${a.user} [${a.status}] (${a.pkg.removePrefix("com.roblox.")})".take(100))
                                    .put("value", a.pkg.take(100))
                                    .put("description", "Move $srcUser into this slot on $myCloud".take(100))
                            )
                        }
                    }
                    if (opts.length() == 0) {
                        editDeferredEmbed(appId, token, "⚠️ No Slots Available", "No destination slots available on **$myCloud**.", COLOR_AMBER)
                        return@execute
                    }
                    val menu = JSONObject()
                        .put("type", 3)
                        .put("custom_id", "pilot_cs3:$srcCloud|$srcPkg|$srcUser:$myCloud")
                        .put("placeholder", "Pick destination slot on $myCloud...")
                        .put("options", opts)
                    val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
                    editDeferredEmbed(
                        appId, token,
                        "📦 Select Destination Slot ($myCloud)",
                        "Moving **$srcUser** from **$srcCloud**:\n${PilotCore.fmtAll(list)}",
                        COLOR_BLUE, components = row
                    )
                }
                return
            }

            deferInteraction(id, token, ephemeral = true)
            ioExec.execute {
                val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }
                if (list.isEmpty()) {
                    editDeferredEmbed(appId, token, "📱 $myCloud", "No Roblox instances found.", COLOR_AMBER)
                    return@execute
                }

                if (mode == "login") {
                    val opts = JSONArray()
                    list.take(25).forEachIndexed { idx, a ->
                        opts.put(JSONObject()
                            .put("label", "[${idx + 1}] ${a.user} [${a.status}] (${a.pkg.removePrefix("com.roblox.")})".take(100))
                            .put("value", a.pkg.take(100))
                            .put("description", "Login Roblox account into ${a.pkg}".take(100)))
                    }
                    val menu = JSONObject().put("type", 3).put("custom_id", "pilot_login_slot:go:$myCloud")
                        .put("placeholder", "Select Roblox slot on $myCloud...").put("options", opts)
                    val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
                    editDeferredEmbed(appId, token, "🔐 Select Slot ($myCloud)", PilotCore.fmtAll(list), COLOR_BLUE, components = row)
                } else if (mode == "cs1") {
                    val activeList = list.filter { it.user != "Empty" }
                    if (activeList.isEmpty()) {
                        editDeferredEmbed(appId, token, "📱 $myCloud", "No accounts available to move.", COLOR_AMBER)
                        return@execute
                    }
                    val opts = JSONArray()
                    activeList.take(25).forEach { a ->
                        opts.put(JSONObject().put("label", "${a.user} [${a.status}] (${a.pkg.removePrefix("com.roblox.")})".take(100)).put("value", "${a.pkg}|${a.user}".take(100)))
                    }
                    val menu = JSONObject().put("type", 3).put("custom_id", "pilot_cs2:move:$myCloud")
                        .put("placeholder", "Select account to move from $myCloud...").put("options", opts)
                    val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
                    editDeferredEmbed(appId, token, "📦 Select Account to Move ($myCloud)", PilotCore.fmtAll(list), COLOR_BLUE, components = row)
                } else {
                    val opts = JSONArray().put(JSONObject().put("label", if (mode == "d") "DELETE ALL DATA & HISTORY" else "LOGOUT ALL ON THIS CLOUD").put("value", "ALL"))
                    list.take(24).forEach { a -> opts.put(JSONObject().put("label", "${a.user} [${a.status}] (${a.pkg.removePrefix("com.roblox.")})".take(100)).put("value", a.pkg.take(100))) }
                    val menu = JSONObject().put("type", 3).put("custom_id", "pilot_acc:$mode:$myCloud")
                        .put("placeholder", "Select account on $myCloud...").put("options", opts)
                    val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))
                    val label = if (mode == "d") "Select account to **DELETE** (revokes token + wipes vault + user JSONs + history):" else "Select account to **LOGOUT** (revokes token + wipes vault):"
                    editDeferredEmbed(appId, token, if (mode == "d") "🗑️ Delete Slot ($myCloud)" else "🚪 Logout Slot ($myCloud)", "$label\n${PilotCore.fmtAll(list)}", COLOR_AMBER, components = row)
                }
            }
            return
        }

        if (kind == "pilot_cs3") {
            val srcParts = mode.split("|", limit = 3)
            if (srcParts.size < 3) return
            val srcCloud = srcParts[0]
            val srcPkg = srcParts[1]
            val srcUser = srcParts[2]
            val dstCloud = suffix
            val dstPkg = sel

            if (dstCloud.equals(myCloud, ignoreCase = true)) {
                replyEmbed(
                    id, token, 7,
                    "⏳ Transferring Account",
                    "Packing **$srcUser** + all Nousigi/cache JSONs on **$srcCloud** (`$srcPkg`) → **$dstCloud** (`$dstPkg`)...",
                    COLOR_BLUE, components = JSONArray()
                )
            }

            if (srcCloud.equals(myCloud, ignoreCase = true)) {
                ioExec.execute {
                    val (bundle, fileCount) = PilotCore.packAccountBundle(ctx, srcPkg, srcUser)
                    PilotCore.wipe(ctx, srcPkg, true)
                    if (bundle == null) {
                        sendEmbed(ch, "❌ Transfer Pack Failed ($myCloud)", "Failed to package **$srcUser**.", COLOR_RED)
                        return@execute
                    }
                    if (dstCloud.equals(myCloud, ignoreCase = true)) {
                        val (ok, restoredFiles) = PilotCore.restoreAccountBundle(ctx, dstPkg, srcUser, bundle)
                        if (ok) sendEmbed(ch, "✅ Local Slot Move Complete ($myCloud)", "Moved **$srcUser**: `$srcPkg` → `$dstPkg` (`$restoredFiles` JSON/workspace file(s)).", COLOR_GREEN)
                        else sendEmbed(ch, "❌ Local Move Failed ($myCloud)", "Target slot `$dstPkg` not found.", COLOR_RED)
                    } else {
                        PilotCore.log("[XFER-OUT] Packed $srcUser (+$fileCount JSON/workspace files) -> $dstCloud")
                        val safeName = "pilot_xfer__${srcCloud}__${srcPkg}__${srcUser}__${dstCloud}__${dstPkg}.tar.gz"
                        sendFileEmbed(ch, "📦 Encrypted Transfer Bundle", "Transferring **$srcUser** (`$srcCloud` → **$dstCloud**)...", COLOR_BLUE, bundle, safeName)
                        bundle.delete()
                    }
                }
            }
            return
        }

        val isAllTarget = suffix.equals("ALL", ignoreCase = true)
        if (!isAllTarget && !suffix.equals(myCloud, ignoreCase = true)) return

        if (!PilotCore.isAuthorized(ctx, guildId, userId, memberRoles)) {
            if (!isAllTarget) replyEmbed(id, token, 4, "⛔ Unauthorized", "You are not authorized.", COLOR_RED)
            return
        }

        if (kind == "pilot_login_slot") {
            openLoginModal(id, token, myCloud, sel)
        } else if (kind == "pilot_ar_act") {
            val cfg = Rejoiner.loadConfig(ctx)
            when (sel) {
                "TOGGLE_RJ" -> {
                    val nextEnabled = !cfg.enabled
                    PilotCore.setRejoinArmedOnDisk(nextEnabled)
                    Rejoiner.saveConfig(ctx, cfg.copy(enabled = nextEnabled))
                    if (nextEnabled && PilotCore.isRunning) Rejoiner.start(ctx) else Rejoiner.stop()
                }
                "TOGGLE_FPS" -> Rejoiner.saveConfig(ctx, cfg.copy(fpsOptimization = !cfg.fpsOptimization))
                "TOGGLE_3D" -> Rejoiner.saveConfig(ctx, cfg.copy(render3dOff = !cfg.render3dOff))
                "TOGGLE_DELTA" -> Rejoiner.saveConfig(ctx, cfg.copy(autoGetDeltaKey = !cfg.autoGetDeltaKey))
                "RUN_DELTA" -> DeltaKeyWatcher.fetchDeltaLinkAndNotify(ctx)
                "REJOIN_ALL" -> ioExec.execute { Rejoiner.killAllAndStaggeredRejoin(ctx, "Discord panel") }
                "ON_LINK" -> {
                    if (!isAllTarget || myCloud.equals(PilotCore.getCloud(ctx), true)) {
                        val fTarget = JSONObject()
                            .put("type", 4).put("custom_id", "target")
                            .put("label", "Place ID or Private Server URL")
                            .put("style", 1).put("min_length", 4).put("max_length", 300)
                            .put("placeholder", "e.g. 8304191830 or https://www.roblox.com/games/...")
                            .put("required", false)
                        val modal = JSONObject()
                            .put("custom_id", "pilot_ar_modal:$suffix")
                            .put("title", "Rejoiner Target ($suffix)")
                            .put("components", JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(fTarget))))
                        replyInteraction(id, token, 9, modal)
                    }
                    return
                }
                else -> if (sel.startsWith("GAME:")) {
                    val pid = sel.removePrefix("GAME:")
                    PilotCore.setRejoinArmedOnDisk(true)
                    Rejoiner.saveConfig(ctx, cfg.copy(enabled = true, targetPlaceId = pid, privateServerLinks = ""))
                    if (!Rejoiner.isRunning() && PilotCore.isRunning) Rejoiner.start(ctx)
                }
            }
            if (!isAllTarget) {
                replyEmbed(
                    id, token, 7,
                    "✅ Rejoiner Setting Updated",
                    "Applied **$sel** on **$myCloud**.",
                    COLOR_GREEN, components = JSONArray()
                )
            }
        } else if (kind == "pilot_cs2") {
            val srcPkg = sel.substringBefore("|")
            val srcUser = sel.substringAfter("|", "")
            val title = "📦 Moving `$srcUser` (from $myCloud)"
            replyEmbed(id, token, 7, title, "Select Destination Cloud Phone below:", COLOR_BLUE, components = JSONArray())
            if (ch.isNotEmpty() && msgId.isNotEmpty()) {
                ioExec.execute {
                    collectAndPostSharedCloudMenu(ch, msgId, "cs_dst:$myCloud:$srcPkg:$srcUser", title)
                }
            }
        } else if (kind == "pilot_acc") {
            val isDel = mode == "d"
            if (sel == "ALL") {
                val msg = if (isDel) "Deleting ALL accounts, revoking tokens, purging user JSONs & clearing history on **$myCloud**." else "Logging out ALL accounts & revoking tokens on **$myCloud**."
                replyEmbed(id, token, 7, if (isDel) "🗑️ Deleting All Slots" else "🚪 Logging Out All Slots", msg, COLOR_RED, components = JSONArray())
                ioExec.execute {
                    PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(ctx) }.forEach { PilotCore.wipe(ctx, it.pkg, isDel) }
                }
            } else {
                val msg = if (isDel) "Deleted `$sel` (server token revoked + vault, user JSONs & history cleared)." else "Logged out `$sel` (server token revoked + vault wiped)."
                replyEmbed(id, token, 7, if (isDel) "🗑️ Slot Deleted ($myCloud)" else "🚪 Slot Logged Out ($myCloud)", msg, COLOR_GREEN, components = JSONArray())
                ioExec.execute { PilotCore.wipe(ctx, sel, isDel) }
            }
        }
    }

    private fun sendRejoinerPanelReply(id: String, token: String, targetTag: String) {
        val cfg = Rejoiner.loadConfig(ctx)
        val opts = JSONArray()
            .put(JSONObject().put("label", "Toggle Auto-Rejoin (${if (cfg.enabled) "ON" else "OFF"})").put("value", "TOGGLE_RJ"))
            .put(JSONObject().put("label", "Set Custom Place ID / VIP Link").put("value", "ON_LINK"))
            .put(JSONObject().put("label", "Toggle FPS Optimizer (${if (cfg.fpsOptimization) "ON" else "OFF"})").put("value", "TOGGLE_FPS"))
            .put(JSONObject().put("label", "Toggle 3D Render Off (${if (cfg.render3dOff) "ON" else "OFF"})").put("value", "TOGGLE_3D"))
            .put(JSONObject().put("label", "Toggle Delta Key Link Alert (${if (cfg.autoGetDeltaKey) "ON" else "OFF"})").put("value", "TOGGLE_DELTA"))
            .put(JSONObject().put("label", "Grab Delta Key Link & Send Webhook").put("value", "RUN_DELTA"))
            .put(JSONObject().put("label", "Kill All & Staggered Rejoin Now").put("value", "REJOIN_ALL"))

        Rejoiner.FAMOUS_GAMES.filter { it.placeId.isNotEmpty() && it.placeId != "CUSTOM" }.forEach { g ->
            opts.put(JSONObject().put("label", "Game: ${g.name} (${g.placeId})").put("value", "GAME:${g.placeId}"))
        }

        val menu = JSONObject()
            .put("type", 3)
            .put("custom_id", "pilot_ar_act:cfg:$targetTag")
            .put("placeholder", "Select setting or game for $targetTag...")
            .put("options", opts)
        val row = JSONArray().put(JSONObject().put("type", 1).put("components", JSONArray().put(menu)))

        replyEmbed(
            id, token, 4,
            "🔁 Rejoiner & Key Control ($targetTag)",
            "• **Rejoiner:** ${if (cfg.enabled) "🟢 ON" else "🔴 OFF"} | **Target:** `${cfg.targetPlaceId.ifEmpty { "Auto" }}`\n" +
            "• **FPS Opt:** `${cfg.fpsOptimization}` | **3D Render Off:** `${cfg.render3dOff}`\n" +
            "• **Chrome Delta Key:** `${cfg.autoGetDeltaKey}`",
            COLOR_BLUE, components = row
        )
    }

    private fun sendFileEmbed(ch: String, title: String, desc: String, color: Int, file: File, fileName: String) {
        runCatching {
            val payload = JSONObject()
                .put("content", "")
                .put("embeds", JSONArray().put(buildEmbed(title, desc, color)))
                .toString()
            val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", payload)
                .addFormDataPart("files[0]", fileName, file.asRequestBody("application/gzip".toMediaType()))
                .build()
            val req = Request.Builder()
                .url("https://discord.com/api/v10/channels/$ch/messages")
                .header("Authorization", "Bot ${PilotCore.getToken(ctx)}")
                .post(mp)
                .build()
            restClient.newCall(req).execute().close()
        }
    }

    private fun sendImageEmbed(
        ch: String,
        title: String,
        desc: String,
        color: Int,
        file: File,
        fields: List<Triple<String, String, Boolean>> = emptyList(),
        components: JSONArray? = null
    ): Boolean {
        return runCatching {
            val isJpg = file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true)
            val mime = if (isJpg) "image/jpeg" else "image/png"
            val fname = if (isJpg) "screen.jpg" else "screen.png"
            val rootObj = JSONObject()
                .put("content", "")
                .put("embeds", JSONArray().put(buildEmbed(title, desc, color, fields, imageFilename = fname)))
            if (components != null) rootObj.put("components", components)

            repeat(3) {
                val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("payload_json", rootObj.toString())
                    .addFormDataPart("files[0]", fname, file.asRequestBody(mime.toMediaType()))
                    .build()
                val req = Request.Builder()
                    .url("https://discord.com/api/v10/channels/$ch/messages")
                    .header("Authorization", "Bot ${PilotCore.getToken(ctx)}")
                    .post(mp)
                    .build()
                restClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) return@runCatching true
                    val err = resp.body?.string().orEmpty()
                    if (resp.code == 429) {
                        val retrySec = runCatching { JSONObject(err).optDouble("retry_after", 1.2) }.getOrDefault(1.2)
                        runCatching { Thread.sleep(((retrySec * 1000L).toLong() + 150L).coerceIn(300L, 6000L)) }
                        return@repeat
                    }
                    PilotCore.log("[IMG-ERR] HTTP ${resp.code}: ${err.take(180)}")
                    return@runCatching false
                }
            }
            false
        }.onFailure {
            PilotCore.log("[IMG-ERR] ${it.message ?: "upload failed"}")
        }.getOrDefault(false)
    }

    private fun replyInteraction(id: String, token: String, type: Int, data: JSONObject) {
        runCatching {
            val body = JSONObject().put("type", type).put("data", data).toString()
                .toRequestBody("application/json".toMediaType())
            val req = Request.Builder()
                .url("https://discord.com/api/v10/interactions/$id/$token/callback")
                .post(body)
                .build()
            restClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string()?.take(180) ?: ""
                    PilotCore.log("[INT-ERR] HTTP ${resp.code}: $err")
                }
            }
        }.onFailure {
            PilotCore.log("[INT-ERR] ${it.message ?: "callback failed"}")
        }
    }

    private fun executeWithRateLimit(reqBuilder: () -> Request): String {
        repeat(3) {
            val resp = runCatching { restClient.newCall(reqBuilder()).execute() }.getOrNull() ?: return ""
            resp.use { r ->
                val raw = r.body?.string().orEmpty()
                if (r.code == 429) {
                    val retrySec = runCatching { JSONObject(raw).optDouble("retry_after", 1.2) }.getOrDefault(1.2)
                    runCatching { Thread.sleep(((retrySec * 1000L).toLong() + 150L).coerceIn(300L, 6000L)) }
                    return@repeat
                }
                return raw
            }
        }
        return ""
    }

    private fun apiDelete(url: String) {
        executeWithRateLimit {
            Request.Builder().url(url).header("Authorization", "Bot ${PilotCore.getToken(ctx)}").delete().build()
        }
    }

    private fun apiGet(url: String): String = executeWithRateLimit {
        Request.Builder().url(url).header("Authorization", "Bot ${PilotCore.getToken(ctx)}").get().build()
    }

    private fun apiPatch(url: String, json: JSONObject): String = executeWithRateLimit {
        val body = json.toString().toRequestBody("application/json".toMediaType())
        Request.Builder().url(url).header("Authorization", "Bot ${PilotCore.getToken(ctx)}").patch(body).build()
    }

    private fun apiPatchNoAuth(url: String, json: JSONObject): String = executeWithRateLimit {
        val body = json.toString().toRequestBody("application/json".toMediaType())
        Request.Builder().url(url).patch(body).build()
    }

    private fun apiPost(url: String, json: JSONObject, auth: Boolean = true): String = executeWithRateLimit {
        val body = json.toString().toRequestBody("application/json".toMediaType())
        val b = Request.Builder().url(url).post(body)
        if (auth) b.header("Authorization", "Bot ${PilotCore.getToken(ctx)}")
        b.build()
    }
}

class PilotService : Service() {
    companion object {
        @Volatile var isRunning = false
        const val ACTION_START_REJOIN = "com.pilot.bot.ACTION_START_REJOIN"
        const val ACTION_RECONNECT_BOT = "com.pilot.bot.ACTION_RECONNECT_BOT"
    }
    private var bot: DiscordBot? = null
    private var hub: HubClient? = null
    private var wl: PowerManager.WakeLock? = null
    private val syncExec = Executors.newScheduledThreadPool(2)
    private val bridgePool = Executors.newFixedThreadPool(4)
    private var localServer: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun useHubMode(): Boolean = PilotCore.getHubUrl(this).isNotBlank()

    private fun ensureTransportConnected(forceReconnect: Boolean) {
        if (useHubMode()) {
            bot?.stop()
            bot = null
            if (hub == null) {
                hub = HubClient(this).apply { start() }
            } else {
                hub?.ensureConnected(forceReconnect = forceReconnect)
            }
            installHubEventHooks()
        } else {
            hub?.stop()
            hub = null
            if (bot == null) {
                bot = DiscordBot(this).apply { start() }
            } else {
                bot?.ensureConnected(forceReconnect = forceReconnect)
            }
        }
    }

    private fun installHubEventHooks() {
        PilotCore.onAlert = { title, body ->
            val sent = hub?.sendEvent("alert", "${PilotCore.getCloud(this)} • $title", body, 0x38BDF8) ?: false
            if (!sent) PilotCore.sendWebhookEmbed(this, "$title — ${PilotCore.getCloud(this)}", body, 0x38BDF8, null)
        }
        PilotCore.onDeltaKeyAlert = { keyUrl, _ ->
            val cl = PilotCore.getCloud(this)
            val desc = "**Device Name:** `$cl`\n**Delta Key Link:** $keyUrl"
            val sent = hub?.sendEvent(
                "delta_key",
                "🔑 Delta Key Needed — $cl",
                desc,
                0xF59E0B,
                extra = JSONObject().put("key_url", keyUrl)
            ) ?: false
            if (!sent) {
                PilotCore.sendWebhookEmbed(
                    this,
                    "🔑 Delta Key Needed — $cl",
                    desc,
                    0xF59E0B,
                    null,
                    content = "<@&${PilotCore.DEFAULT_DELTA_PING_ROLE}>"
                )
            }
        }
        PilotCore.onHandlerIdentityChanged = {
            Thread { runCatching { hub?.ensureConnected(forceReconnect = true) } }.apply { isDaemon = true; start() }
        }
        PilotCore.onSlotsChanged = {
            Thread { runCatching { if (hub?.isConnected == true) hub?.sendHelloOrPing("ping") } }.apply { isDaemon = true; start() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECONNECT_BOT -> {
                Thread {
                    runCatching { ensureTransportConnected(forceReconnect = false) }
                }.apply { isDaemon = true; start() }
            }
            ACTION_START_REJOIN -> {
                Thread {
                    runCatching {
                        ensureTransportConnected(forceReconnect = false)
                        val cur = Rejoiner.loadConfig(this)
                        if (!cur.enabled) Rejoiner.saveConfig(this, cur.copy(enabled = true))
                        if (!Rejoiner.isRunning()) Rejoiner.start(this)
                    }
                }.apply { isDaemon = true; start() }
            }
            else -> {
                if (PilotCore.hasBotConnectionConfig(this)) {
                    Thread {
                        runCatching { ensureTransportConnected(forceReconnect = false) }
                    }.apply { isDaemon = true; start() }
                }
            }
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        PilotCore.appCtxRef = applicationContext
        CrashGuard.install(this)
        isRunning = true

        // Call startForeground immediately so Android never throws ForegroundServiceDidNotStartInTimeException
        val chId = "pilot_svc"
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(NotificationChannel(chId, "Tae ni Tmaryz", NotificationManager.IMPORTANCE_LOW))
        }
        val notif = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, chId) else Notification.Builder(this))
            .setContentTitle("Tae ni Tmaryz (${PilotCore.getCloud(this)}) • ${PilotCore.APP_VERSION}")
            .setContentText("Bot-Hosting Hub, Auto-SS & Roblox Bridge Active")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(1, notif)
            }
        }.onFailure {
            runCatching { startForeground(1, notif) }
        }

        PilotCore.touchHeartbeat()
        DeltaKeyWatcher.attach(this)

        runCatching {
            wl = (getSystemService(POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Pilot::Lock")?.apply { acquire() }
        }

        // Fast parallel startup path: connect Hub AND resume Rejoiner immediately in parallel!
        Thread {
            runCatching { PilotCore.tryAutoSeedFromDisk(this) }
            runCatching { ensureTransportConnected(forceReconnect = false) }
        }.apply { isDaemon = true; start() }

        Thread {
            runCatching {
                val cfg = Rejoiner.loadConfig(this)
                val shouldStartRejoin = cfg.enabled || PilotCore.isRejoinArmedOnDisk()
                if (shouldStartRejoin) {
                    if (!cfg.enabled) Rejoiner.saveConfig(this, cfg.copy(enabled = true))
                    Rejoiner.start(this)
                } else {
                    PilotCore.log("[CORE] Service ready — Auto-Rejoiner is OFF")
                }
            }
        }.apply { isDaemon = true; start() }

        // Separate non-blocking background thread for system adblocker, windowing reset & root guardian
        Thread {
            runCatching { Rejoiner.restoreNativeWindowingDefaults(force = true) }
            runCatching { PilotCore.startRootGuardian(this) }
            runCatching { PilotCore.enableSystemAdBlocker() }
            runCatching { SuShell.exec("rm -f /sdcard/pilot_key_checkpoint.json >/dev/null 2>&1") }
        }.apply { isDaemon = true; start() }

        syncExec.scheduleAtFixedRate({
            PilotCore.touchHeartbeat()
        }, 1, 2, TimeUnit.SECONDS)

        var last: List<AccInfo>? = null
        syncExec.scheduleAtFixedRate({
            if (Rejoiner.isLaunching() || DeltaKeyWatcher.isFetching()) return@scheduleAtFixedRate
            val cur = PilotCore.scanRbx(this)
            if (cur != last) {
                last = cur
                cur.forEach {
                    PilotCore.log("[SYNC] ${it.pkg.removePrefix("com.roblox.")} -> ${it.user} (${it.status})")
                }
                if (hub?.isConnected == true) {
                    runCatching { hub?.sendHelloOrPing("ping") }
                }
            }
        }, 6, 12, TimeUnit.SECONDS)

        syncExec.scheduleAtFixedRate({
            AppUpdater.checkAndInstall(this, force = false)
        }, 25, 900, TimeUnit.SECONDS)

        // Automatic whole-device screenshot every 5 minutes to !setup / /pilot_setup webhook/channel
        val autoSsJitterSec = 300L + (abs(PilotCore.getCloud(this).hashCode()) % 20).toLong()
        syncExec.scheduleAtFixedRate({
            runCatching {
                if (!PilotCore.getAutoSsEnabled(this)) return@runCatching
                val wh = PilotCore.getWebhookUrl(this)
                val ssCh = PilotCore.getSsChannel(this)
                val hubReady = hub?.isConnected == true
                if (wh.isBlank() && ssCh.isBlank() && !hubReady) return@runCatching

                val cl = PilotCore.getCloud(this)
                val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(this) }
                val summary = if (list.isNotEmpty()) PilotCore.fmtAll(list) else "No Roblox slots found."
                val img = PilotCore.captureFullScreen(this)
                if (img != null) {
                    val sentWh = if (wh.isNotBlank()) {
                        PilotCore.sendWebhookEmbed(this, "📸 $cl — 5-Min Device Snapshot", summary, 0x38BDF8, img)
                    } else false
                    if (!sentWh && hubReady) {
                        hub?.sendEvent("auto_ss", "📸 $cl — 5-Min Device Snapshot", summary, 0x38BDF8, img)
                    } else if (!sentWh && ssCh.isNotBlank()) {
                        bot?.captureAndSendAll(ssCh)
                    }
                    if (img.absolutePath.startsWith(cacheDir.absolutePath)) img.delete()
                }
            }
        }, autoSsJitterSec, 300L, TimeUnit.SECONDS)

        Thread {
            runCatching {
                localServer = ServerSocket(8765, 40, InetAddress.getByName("127.0.0.1"))
                PilotCore.log("[BRIDGE] HTTP server listening on 127.0.0.1:8765")
                while (isRunning) {
                    val sock = localServer?.accept() ?: break
                    bridgePool.execute {
                        runCatching {
                            val reqLine = sock.getInputStream().bufferedReader().readLine() ?: ""
                            val pathAndQuery = reqLine.substringAfter(" ", "").substringBefore(" ")
                            val respBody = handleLocalBridgePath(pathAndQuery)
                            val bytes = respBody.toByteArray(Charsets.UTF_8)
                            val header = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n"
                            sock.getOutputStream().apply {
                                write(header.toByteArray(Charsets.UTF_8))
                                write(bytes)
                                flush()
                            }
                            sock.close()
                        }
                    }
                }
            }
        }.start()
    }

    private fun handleLocalBridgePath(pathAndQuery: String): String {
        val path = pathAndQuery.substringBefore("?")
        val rawQuery = pathAndQuery.substringAfter("?", "")
        val params = if (rawQuery.isEmpty()) emptyMap() else rawQuery.split("&").mapNotNull { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) null else URLDecoder.decode(part.substring(0, idx), "UTF-8") to URLDecoder.decode(part.substring(idx + 1), "UTF-8")
        }.toMap()

        return when (path) {
            "/ping" -> Rejoiner.onBridgePing(
                this,
                params["user"].orEmpty(),
                params["placeId"].orEmpty(),
                params["fps"]?.toIntOrNull() ?: 0,
                params["ping"]?.toIntOrNull() ?: 0,
                params["mem"]?.toIntOrNull() ?: 0,
                params["jobId"].orEmpty(),
                params["state"].orEmpty()
            )
            "/teleport" -> {
                Rejoiner.onBridgeTeleport(params["user"].orEmpty())
                """{"ok":true}"""
            }
            "/kick" -> {
                Rejoiner.onBridgeKick(this, params["user"].orEmpty(), params["code"].orEmpty(), params["msg"].orEmpty())
                """{"ok":true}"""
            }
            "/capture_done" -> {
                val user = params["user"].orEmpty().trim()
                val cid = params["cid"].orEmpty().trim()
                Rejoiner.onLuaCaptureDone(user, cid)
                """{"ok":true}"""
            }
            "/ss" -> {
                val user = params["user"].orEmpty().trim()
                val cid = params["cid"].orEmpty().trim()
                val ch = PilotCore.getSsChannel(this)
                if (user.isNotEmpty()) {
                    PilotCore.log("[LUA-SS] $user")
                    if (hub?.isConnected == true) {
                        val acc = PilotCore.scanRbx(this).firstOrNull { it.user.equals(user, true) }
                        if (acc != null) {
                            val img = PilotCore.captureNativeRobloxScreenshot(this, acc.pkg, acc.user)
                                ?: PilotCore.captureCloneWindowScreenshot(this, acc.pkg, alreadyWaitedFor3d = true).first
                            if (img != null) {
                                hub?.sendEvent("lua_ss", "📸 ${acc.user} (${PilotCore.getCloud(this)})", "Live window capture", 0x38BDF8, img)
                                img.delete()
                            }
                        }
                    } else if (ch.isNotEmpty()) {
                        bot?.sendLuaWindowShot(ch, user, cid)
                    }
                }
                """{"ok":true}"""
            }
            else -> """{"ok":true}"""
        }
    }

    override fun onDestroy() {
        isRunning = false
        runCatching { localServer?.close() }
        syncExec.shutdownNow()
        bridgePool.shutdownNow()
        Rejoiner.stop()
        hub?.stop()
        bot?.stop()
        runCatching { if (wl?.isHeld == true) wl?.release() }
        super.onDestroy()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val bootActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
        if (action !in bootActions) return

        val appCtx = context.applicationContext
        CrashGuard.install(appCtx)
        val pending = goAsync()
        Thread {
            try {
                runCatching { PilotCore.enableSystemAdBlocker() }
                runCatching { PilotCore.tryAutoSeedFromDisk(appCtx) }
                runCatching { DeltaKeyWatcher.attach(appCtx) }
                runCatching {
                    if (PilotCore.hasBotConnectionConfig(appCtx) && PilotCore.shouldAutoStart(appCtx)) {
                        PilotCore.startService(appCtx)
                    }
                }
            } finally {
                runCatching { pending.finish() }
            }
        }.apply { isDaemon = true; start() }
    }
}