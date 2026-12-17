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
    private var consecutiveTimeouts = 0
    private val readExec = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "SuShell-Reader").apply { isDaemon = true }
    }

    @Synchronized
    fun forceReset() {
        resetLocked()
    }

    @Synchronized
    fun exec(cmd: String, timeoutMs: Long = 15_000L): String {
        return runCatching {
            if (proc == null || !isAlive(proc!!)) {
                resetLocked()
                val p = ProcessBuilder("su").redirectErrorStream(true).start()
                proc = p
                writer = p.outputStream.bufferedWriter()
                reader = p.inputStream.bufferedReader()
            }
            val marker = "__PILOT_END_${System.nanoTime()}__"
            val curReader = reader!!
            writer!!.write("$cmd\necho $marker\n")
            writer!!.flush()

            // Hard per-command timeout: prevents ANY hung root command (screencap/dumpsys/pm)
            // from deadlocking the entire app over long 24/7 runs!
            val fut = readExec.submit<String> {
                val sb = StringBuilder()
                while (true) {
                    val line = curReader.readLine() ?: break
                    if (line.contains(marker)) break
                    sb.append(line).append('\n')
                }
                sb.toString().trim()
            }
            try {
                val res = fut.get(timeoutMs, TimeUnit.MILLISECONDS)
                consecutiveTimeouts = 0
                res
            } catch (_: TimeoutException) {
                consecutiveTimeouts++
                // Forcibly kill hung `su` & close streams FIRST so blocked readLine() exits immediately!
                resetLocked()
                fut.cancel(true)
                if (consecutiveTimeouts >= 2) {
                    PilotCore.log("[SELF-HEAL] Respawned hung root shell after ${consecutiveTimeouts}x timeout")
                }
                ""
            }
        }.getOrElse {
            resetLocked()
            ""
        }
    }

    private fun resetLocked() {
        val p = proc
        proc = null
        val w = writer
        writer = null
        val r = reader
        reader = null
        runCatching { w?.close() }
        runCatching { r?.close() }
        runCatching { p?.inputStream?.close() }
        runCatching { p?.outputStream?.close() }
        runCatching { p?.errorStream?.close() }
        runCatching {
            if (Build.VERSION.SDK_INT >= 26) p?.destroyForcibly() else p?.destroy()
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
    const val GITHUB_LATEST_PAGE = "https://github.com/Zymart/pilotapp/releases/tag/latest"
    const val GITHUB_LATEST_APK = "https://github.com/Zymart/pilotapp/releases/download/latest/app-debug.apk"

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
    private fun getArchiveVersionInfo(c: Context, apkPath: String): Pair<Long, String> {
        return runCatching {
            val pi = c.packageManager.getPackageArchiveInfo(apkPath, 0) ?: return@runCatching (0L to "")
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            val name = pi.versionName.orEmpty()
            code to name
        }.getOrDefault(0L to "")
    }

    /**
     * Reads `versionCode=` and `versionName=` from the public GitHub HTML release page
     * (NEVER hits `api.github.com` -> 0% chance of 60 req/hr shared-NAT IP rate limits!).
     */
    private fun fetchGithubLatestVersionCode(): Pair<Long, String> {
        return runCatching {
            val req = Request.Builder()
                .url(GITHUB_LATEST_PAGE)
                .header("User-Agent", "Mozilla/5.0")
                .header("Cache-Control", "no-cache")
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching (0L to "")
                val html = resp.body?.string().orEmpty()
                val vc = Regex("""versionCode\s*=\s*(\d+)""").find(html)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val vn = Regex("""versionName\s*=\s*([0-9A-Za-z._-]+)""").find(html)?.groupValues?.get(1).orEmpty()
                vc to vn
            }
        }.getOrDefault(0L to "")
    }

    @Synchronized
    fun checkAndInstall(c: Context, force: Boolean = false): String {
        if (updating) return "Update already in progress."
        updating = true
        try {
            val prefs = c.getSharedPreferences("pilot_cfg", Context.MODE_PRIVATE)
            val rawSaved = PilotCore.getUpdateUrl(c)
            // Treat built-in GitHub latest APK URL as default (never block versionCode check)
            val customRaw = if (rawSaved.startsWith(GITHUB_LATEST_APK, ignoreCase = true)) "" else rawSaved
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
                val (vc, vn) = fetchGithubLatestVersionCode()
                remoteVerCode = vc
                downloadUrl = GITHUB_LATEST_APK
                newTag = if (vc > 0L) "gh:vc:$vc:$vn" else "gh:ts:${System.currentTimeMillis() / 60000}"
            }

            if (downloadUrl.isEmpty()) return "Invalid update URL."

            // Layer 1 (zero-byte check): If GitHub release HTML versionCode <= installed versionCode, NEVER download!
            if (customRaw.isEmpty() && remoteVerCode > 0L && installedVerCode > 0L && remoteVerCode <= installedVerCode) {
                if (newTag.isNotEmpty() && newTag != lastTag) {
                    prefs.edit().putString("last_upd_tag", newTag).apply()
                }
                return "Already up to date (${PilotCore.APP_VERSION} #$installedVerCode)."
            }

            if (!force && newTag.isNotEmpty() && newTag == lastTag) {
                return "Already up to date (${PilotCore.APP_VERSION} #$installedVerCode)."
            }

            PilotCore.log("[UPD] Downloading APK from GitHub CDN (current ${PilotCore.APP_VERSION} #$installedVerCode)...")
            val apkFile = File(c.cacheDir, "pilot_update.apk")
            if (!downloadBinary(downloadUrl, apkFile)) {
                PilotCore.log("[UPD] Download failed or invalid APK.")
                return "Download failed or link is not a public APK."
            }

            // Layer 2 (APK manifest + ZIP integrity check): NEVER install a corrupt/truncated APK!
            val zipOk = runCatching {
                java.util.zip.ZipFile(apkFile).use { z ->
                    z.getEntry("AndroidManifest.xml") != null && z.getEntry("classes.dex") != null
                }
            }.getOrDefault(false)
            val (apkVerCode, apkVerName) = if (zipOk) getArchiveVersionInfo(c, apkFile.absolutePath) else (0L to "")
            if (!zipOk || apkVerCode <= 0L) {
                apkFile.delete()
                PilotCore.log("[UPD] Aborted install — downloaded APK failed integrity check (zipOk=$zipOk, ver=$apkVerCode)")
                return "Download corrupted or incomplete — keeping current app safely."
            }
            if (customRaw.isEmpty() && installedVerCode > 0L && apkVerCode <= installedVerCode) {
                apkFile.delete()
                if (newTag.isNotEmpty()) {
                    prefs.edit().putString("last_upd_tag", newTag).apply()
                }
                PilotCore.log("[UPD] Skipped install — already running latest (${PilotCore.APP_VERSION} #$installedVerCode)")
                return "Already up to date (${PilotCore.APP_VERSION} #$installedVerCode)."
            }

            val apkSize = apkFile.length()
            val tmpPath = "/data/local/tmp/pilot_upd.apk"
            // Use `cat >` (NOT `cp`) so `/data/local/tmp/pilot_upd.apk` gets clean `shell_data_file` SELinux context
            // readable by `system_server` on Android 10, and disable Play Protect ADB/CLI verifier blocks!
            val copyRes = SuShell.exec(
                "settings put global verifier_verify_adb_installs 0 >/dev/null 2>&1; " +
                    "settings put global package_verifier_enable 0 >/dev/null 2>&1; " +
                    "rm -f '$tmpPath'; cat '${apkFile.absolutePath}' > '$tmpPath' && chmod 644 '$tmpPath' && " +
                    "chcon u:object_r:shell_data_file:s0 '$tmpPath' 2>/dev/null; [ -s '$tmpPath' ] && echo READY"
            )
            apkFile.delete()
            if (!copyRes.contains("READY")) {
                PilotCore.log("[UPD] Root stage failed: $copyRes")
                return "Root stage failed: $copyRes"
            }

            // Layer 3 (Atomic PackageInstaller session): use clean `-r` ONLY (no `-d`/`-g` flags that
            // Android 10 ROMs can reject at commit time!), stage create + write SYNCHRONOUSLY while alive!
            val createOut = SuShell.exec(
                "cmd package install-create -r -S $apkSize 2>&1 || cmd package install-create -r 2>&1",
                timeoutMs = 20_000L
            )
            val sessionId = Regex("""\[(\d+)\]""").find(createOut)?.groupValues?.get(1).orEmpty()
            var writeOk = false
            var writeOut = ""
            if (sessionId.isNotEmpty()) {
                writeOut = SuShell.exec(
                    "cmd package install-write -S $apkSize $sessionId base.apk '$tmpPath' 2>&1",
                    timeoutMs = 30_000L
                )
                if (!writeOut.contains("Success", ignoreCase = true)) {
                    writeOut = SuShell.exec(
                        "cat '$tmpPath' | cmd package install-write -S $apkSize $sessionId base.apk - 2>&1",
                        timeoutMs = 30_000L
                    )
                }
                writeOk = writeOut.contains("Success", ignoreCase = true)
            }
            PilotCore.log("[UPD] PackageInstaller stage: sid=$sessionId writeOk=$writeOk (${writeOut.lineSequence().firstOrNull().orEmpty().take(90)})")

            val wasRejoinActive = Rejoiner.isRunning() ||
                Rejoiner.loadConfig(c).enabled ||
                PilotCore.isRejoinArmedOnDisk() ||
                (PilotCore.isCloudNameConfirmed(c) && !PilotCore.isExplicitlyStopped(c))
            PilotCore.setRejoinArmedOnDisk(wasRejoinActive)
            // Do NOT stamp last_upd_tag before install succeeds (versionCode check prevents re-downloads once updated)

            val targetLabel = if (apkVerName.isNotEmpty()) "v$apkVerName (#$apkVerCode)" else "#$apkVerCode"
            PilotCore.log("[UPD] Committing OTA $targetLabel (was ${PilotCore.APP_VERSION} #$installedVerCode, rejoin=$wasRejoinActive)...")
            val scriptPath = "/data/local/tmp/pilot_do_install.sh"
            val logPath = "/data/local/tmp/pilot_upd.log"
            val svcActionFlag = if (wasRejoinActive) "-a ${PilotService.ACTION_START_REJOIN}" else "-a ${PilotService.ACTION_RECONNECT_BOT}"
            val commitLine = if (writeOk && sessionId.isNotEmpty()) {
                """
                echo "[UPD] Committing session $sessionId..."
                out=${'$'}(cmd package install-commit $sessionId 2>&1)
                echo "${'$'}out"
                case "${'$'}out" in *Success*) install_ok=1;; esac
                """.trimIndent()
            } else {
                ""
            }
            // SAFE IN-PLACE ONLY: NEVER run `pm uninstall com.pilot.bot`!
            // Uses integer `sleep 1` (100% Android 10 POSIX safe) and tries clean `-r` without `-d`/`-g` first.
            val swapScript = """
                #!/system/bin/sh
                trap '' HUP PIPE INT TERM
                exec >"$logPath" 2>&1
                echo "[UPD] Started at ${'$'}(date) target=$targetLabel"
                sleep 1
                install_ok=0
                $commitLine
                if [ "${'$'}install_ok" -eq 0 ]; then
                  for attempt in 1 2; do
                    echo "[UPD] Fallback in-place install attempt ${'$'}attempt..."
                    out=${'$'}(pm install -r "$tmpPath" 2>&1)
                    echo "${'$'}out"
                    case "${'$'}out" in *Success*) install_ok=1; break;; esac
                    out2=${'$'}(cmd package install -r -S "$apkSize" < "$tmpPath" 2>&1)
                    echo "${'$'}out2"
                    case "${'$'}out2" in *Success*) install_ok=1; break;; esac
                    out3=${'$'}(pm install -r -t -d "$tmpPath" 2>&1)
                    echo "${'$'}out3"
                    case "${'$'}out3" in *Success*) install_ok=1; break;; esac
                    sleep 2
                  done
                fi
                echo "[UPD] install_ok=${'$'}install_ok (NEVER uninstalled)"
                rm -f "$tmpPath" "$scriptPath"
                mkdir -p /data/data/com.pilot.bot/files
                date +%s > /data/data/com.pilot.bot/files/pilot_heartbeat.ts 2>/dev/null
                cmd appops set com.pilot.bot SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1
                cmd appops set com.pilot.bot READ_CLIPBOARD allow >/dev/null 2>&1
                if [ "${'$'}install_ok" -eq 1 ]; then
                  # Force-restart com.pilot.bot cleanly so 100% of new APK code/services boot fresh!
                  am force-stop com.pilot.bot >/dev/null 2>&1
                  sleep 1
                else
                  sleep 1
                fi
                am start-foreground-service -n com.pilot.bot/.PilotService $svcActionFlag >/dev/null 2>&1 || am startservice -n com.pilot.bot/.PilotService $svcActionFlag >/dev/null 2>&1
                has_rbx=0
                for f in /proc/[0-9]*/cmdline; do
                  p=${'$'}(tr '\0' '\n' < "${'$'}f" 2>/dev/null | head -n 1)
                  case "${'$'}p" in com.roblox.clie*) has_rbx=1; break;; esac
                done
                if [ "${'$'}has_rbx" -eq 0 ]; then
                  am start -n com.pilot.bot/.MainActivity --activity-no-animation >/dev/null 2>&1
                fi
                echo "[UPD] Fast resume done at ${'$'}(date)"
            """.trimIndent()
            val localSh = File(c.cacheDir, "pilot_do_install.sh")
            localSh.writeText(swapScript)
            SuShell.exec("cat '${localSh.absolutePath}' > '$scriptPath' && chmod 755 '$scriptPath' && rm -f '$logPath'")
            localSh.delete()

            // Launch detached installer script
            val detachCmd = "if command -v setsid >/dev/null 2>&1; then setsid /system/bin/sh '$scriptPath' </dev/null >/dev/null 2>&1 & else nohup /system/bin/sh '$scriptPath' </dev/null >/dev/null 2>&1 & fi"
            runCatching {
                ProcessBuilder("su", "-c", detachCmd).start()
            }.onFailure {
                SuShell.exec(detachCmd)
            }

            // Diagnostic watcher: if still alive after 5s, log exact PackageManager output from installer log
            // and only try direct `pm install -r` if the detached script didn't already report signature mismatch.
            Thread {
                runCatching {
                    Thread.sleep(5_000L)
                    val logTail = SuShell.exec("tail -n 12 '$logPath' 2>/dev/null").trim()
                    if (logTail.isNotBlank()) {
                        PilotCore.log("[UPD] Installer log: ${logTail.replace('\n', ' ').take(240)}")
                    }
                    if (!logTail.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true)) {
                        val stillExists = SuShell.exec("[ -s '$tmpPath' ] && echo YES").contains("YES")
                        if (stillExists) {
                            val pmOut = SuShell.exec("pm install -r '$tmpPath' 2>&1", timeoutMs = 30_000L)
                            PilotCore.log("[UPD] Direct pm install: ${pmOut.take(180)}")
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            return if (writeOk) {
                "Staged **$targetLabel** (session `$sessionId`) — committing & restarting automatically (was ${PilotCore.APP_VERSION} #$installedVerCode)..."
            } else {
                "Installing **$targetLabel** via root fallback (was ${PilotCore.APP_VERSION} #$installedVerCode)..."
            }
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
    const val APP_VERSION = "v2.2.5"
    const val DEFAULT_DELTA_PING_ROLE = "1381256734403854436"
    const val DEFAULT_HUB_URL = "http://fi6.bot-hosting.cloud:25086"
    const val DEFAULT_HUB_SECRET = "pilot-hub-2026"
    private const val SHARED_SYNC_PATH = "/sdcard/pilot_sync.txt"
    private const val REJOIN_ARMED_PATH = "/sdcard/pilot_rejoin_armed.flag"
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
    @Volatile var onHandlerIdentityChanged: (() -> Unit)? = null
    @Volatile var onSlotsChanged: (() -> Unit)? = null
    @Volatile var cachedScan: List<AccInfo> = emptyList()
    @Volatile var screenshotInProgress: Boolean = false

    private val logLines = CopyOnWriteArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val lastHeartbeatWriteMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val guardianInstalledThisProcess = java.util.concurrent.atomic.AtomicBoolean(false)

    val isRunning: Boolean
        get() = PilotService.isRunning

    @Volatile
    var isHubConnected: Boolean = false

    val isAnyBotOnline: Boolean
        get() = isHubConnected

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

    fun isExplicitlyStopped(c: Context): Boolean =
        prefs(c).getBoolean("explicitly_stopped_rejoin", false)

    fun setExplicitlyStopped(c: Context, stopped: Boolean) {
        prefs(c).edit().putBoolean("explicitly_stopped_rejoin", stopped).apply()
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
        isHubConnected = false
        log("[CORE] Hub service stopped")
    }

    fun startRootGuardian(c: Context) {
        if (!guardianInstalledThisProcess.compareAndSet(false, true)) return
        touchHeartbeat()
        val myPid = android.os.Process.myPid()
        // Android 10-compatible root guardian:
        // 1. NEVER calls `am force-stop com.pilot.bot` (zero self-kill!).
        // 2. Keeps `com.pilot.bot` at oom_score_adj=-1000 (immune to Android lmkd).
        // 3. Keeps ALL active `com.roblox.clie*` clones at oom_score_adj=-800 EVERY 3s so lmkd NEVER kills
        //    Clone 1 when Clone 2 or Clone 3 launches on 4GB UGPhones!
        // 4. Instantly revives `PilotService` if Android lmkd ever terminates `com.pilot.bot`.
        val guardSh = """
            #!/system/bin/sh
            trap '' HUP PIPE INT TERM
            echo -1000 > /proc/${'$'}$/oom_score_adj 2>/dev/null
            rm -f '$GUARDIAN_STOP_FLAG'
            sleep 3

            while [ ! -f '$GUARDIAN_STOP_FLAG' ]; do
              pid=${'$'}(pidof com.pilot.bot 2>/dev/null)
              if [ -z "${'$'}pid" ]; then
                am start-foreground-service -n com.pilot.bot/.PilotService >/dev/null 2>&1 || am startservice -n com.pilot.bot/.PilotService >/dev/null 2>&1
                sleep 15
                continue
              fi

              for p in ${'$'}pid; do
                echo -1000 > /proc/${'$'}p/oom_score_adj 2>/dev/null
              done

              # Zero-fork OOM protection via single pidof (replaces old 500-fork /proc/*/cmdline loop!)
              for rp in ${'$'}(pidof com.roblox.clienv com.roblox.clienw com.roblox.clienx com.roblox.clieny com.roblox.clienz com.roblox.client 2>/dev/null); do
                echo -800 > "/proc/${'$'}rp/oom_score_adj" 2>/dev/null
              done

              sleep 15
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

    /**
     * Clears any legacy `dns.adguard-dns.com` Private DNS override left by older APK versions,
     * which caused DNS stalls/timeouts for Roblox and Bot-Hosting on some UGPhones.
     */
    @Synchronized
    fun clearLegacyAdGuardDns() {
        val curDns = SuShell.exec("settings get global private_dns_specifier 2>/dev/null").trim()
        if (curDns.equals("dns.adguard-dns.com", ignoreCase = true)) {
            SuShell.exec(
                "settings put global private_dns_mode off >/dev/null 2>&1; " +
                    "settings delete global private_dns_specifier >/dev/null 2>&1"
            )
            log("[NET] Cleared legacy AdGuard Private DNS -> restored fast native UGPhone DNS")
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
        clearLegacyAdGuardDns()
        installAutoExec(c)
        log("[ROOT] Auto-granted root, overlay, battery whitelist & autoexec")
        return true
    }

    @Synchronized
    fun installAutoExec(c: Context) {
        Rejoiner.deployBridgeLua(c, Rejoiner.loadConfig(c))
        log("[AUTOEXEC] Deployed pilot_bridge.lua")
    }

    fun collectDeviceSpecs(c: Context): Map<String, String> {
        // Pure POSIX /system/bin/sh (ZERO awk — Android 10 Toybox compatible!)
        val raw = SuShell.exec(
            """
            echo "MODEL=$(getprop ro.product.model)"
            echo "BRAND=$(getprop ro.product.manufacturer)"
            echo "REL=$(getprop ro.build.version.release)"
            echo "KERN=$(uname -r)"
            echo "UID=$(id -u)"
            echo "CORES=$(nproc)"
            echo "LOAD=$(cut -d' ' -f1-3 /proc/loadavg 2>/dev/null)"
            mt=0; ma=0; mf=0
            while read -r k v _; do
              case "${'$'}k" in
                MemTotal:) mt=${'$'}((v / 1024));;
                MemAvailable:) ma=${'$'}((v / 1024));;
                MemFree:) mf=${'$'}((v / 1024));;
              esac
            done < /proc/meminfo 2>/dev/null
            [ "${'$'}ma" -gt 0 ] || ma="${'$'}mf"
            mu=${'$'}((mt - ma))
            echo "MEM=${'$'}mt ${'$'}mu ${'$'}ma"
            dline=${'$'}(df -h /storage/emulated/0 2>/dev/null | tail -n 1)
            set -- ${'$'}dline
            if [ -n "${'$'}4" ] && [ -n "${'$'}2" ]; then echo "DISK=${'$'}4 free / ${'$'}2 (${'$'}5 used)"; fi
            ipout=${'$'}(ip -4 route get 1.1.1.1 2>/dev/null)
            prev=""; ipval=""
            for tok in ${'$'}ipout; do [ "${'$'}prev" = "src" ] && { ipval="${'$'}tok"; break; }; prev="${'$'}tok"; done
            echo "IP=${'$'}ipval"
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
        // Android 10 dumpsys window windows prints BOTH `mFrame=[l,t][r,b]` (real window frame)
        // AND `frame=[0,0][1280,720]` (display/inset container). Always prefer `mFrame=` FIRST,
        // and prefer a tiled (non-fullscreen) frame over a fullscreen container if multiple exist!
        val mFrameRx = Regex("""\bmFrame=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")
        val frameRx = Regex("""\bframe=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")
        val namedRectRx = Regex("""\b(?:mBounds|bounds)=Rect\((\d+),\s*(\d+)\s*-\s*(\d+),\s*(\d+)\)""")
        val namedBracketBoundsRx = Regex("""\b(?:mBounds|bounds)=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")

        fun pickBest(rx: Regex): Rect? {
            var bestTiled: Rect? = null
            var bestTiledArea = 0
            var bestAny: Rect? = null
            var bestAnyArea = 0
            for (m in rx.findAll(block)) {
                val l = m.groupValues[1].toIntOrNull() ?: 0
                val t = m.groupValues[2].toIntOrNull() ?: 0
                val r = m.groupValues[3].toIntOrNull() ?: 0
                val b = m.groupValues[4].toIntOrNull() ?: 0
                val w = r - l
                val h = b - t
                if (w < 140 || h < 140) continue
                val area = w * h
                val looksFullScreen = (l <= 4 && t <= 4 && w >= 1200 && h >= 680) ||
                    (l <= 4 && t <= 4 && w >= 680 && h >= 1200)
                if (!looksFullScreen) {
                    if (area > bestTiledArea) {
                        bestTiledArea = area
                        bestTiled = Rect(l, t, r, b)
                    }
                }
                if (area > bestAnyArea) {
                    bestAnyArea = area
                    bestAny = Rect(l, t, r, b)
                }
            }
            return bestTiled ?: bestAny
        }

        return pickBest(mFrameRx)
            ?: pickBest(frameRx)
            ?: pickBest(namedRectRx)
            ?: pickBest(namedBracketBoundsRx)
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
        var bestTiledActivity: Rect? = null
        var bestTiledActivityArea = 0
        var bestActivity: Rect? = null
        var bestActivityArea = 0
        var bestBaseApp: Rect? = null
        var bestBaseAppArea = 0

        val winDump = SuShell.exec("dumpsys window windows 2>/dev/null")
        if (winDump.isEmpty()) return null
        for (block in winDump.split("Window #").drop(1)) {
            if (!pkgRx.containsMatchIn(block)) continue
            if (block.contains("SurfaceView")) continue
            if (block.contains("ActivityProtocolLaunch")) continue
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
            val looksFullScreen = (rect.left <= 4 && rect.top <= 4 && rect.width() >= 1200 && rect.height() >= 680) ||
                (rect.left <= 4 && rect.top <= 4 && rect.width() >= 680 && rect.height() >= 1200)
            if (isActivityWin) {
                if (!looksFullScreen && area > bestTiledActivityArea) {
                    bestTiledActivityArea = area
                    bestTiledActivity = rect
                }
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
        val live = bestTiledActivity ?: bestActivity ?: bestBaseApp ?: return null
        // If dumpsys still reported a fullscreen container rect for an App Cloner floating window
        // while App Cloner's saved bounds are clearly tiled on screen, return the REAL tiled bounds!
        val liveLooksFull = (live.left <= 8 && live.top <= 8 && live.width() >= 1180 && live.height() >= 660) ||
            (live.left <= 8 && live.top <= 8 && live.width() >= 660 && live.height() >= 1180)
        if (liveLooksFull) {
            val saved = readAppClonerSavedBounds(pkg)
            if (saved != null && (saved.width() < live.width() - 80 || saved.height() < live.height() - 80)) {
                return saved
            }
        }
        return live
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
        val runningPkgs = Rejoiner.listRunningRobloxPackages().sorted()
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
                    val comp = m?.groupValues?.get(1).orEmpty()
                    // NEVER return ActivityProtocolLaunch (trampoline with no URI instantly exits!)
                    if (comp.isNotEmpty() && !comp.contains("ActivityProtocolLaunch")) return comp
                }
            }
            for (m in compRx.findAll(block)) {
                val comp = m.groupValues[1]
                if (!comp.contains("ActivityProtocolLaunch")) return comp
            }
        }
        return null
    }

    internal fun isPackageUnobstructedOnScreen(pkg: String, targetRect: Rect?): Boolean {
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

            var otherRect = parseWindowRectFromBlock(block) ?: continue
            // If a sibling App Cloner Roblox window reported a fullscreen container frame,
            // substitute its actual tiled bounds so sibling clones don't falsely "obstruct" each other!
            val otherFull = (otherRect.left <= 8 && otherRect.top <= 8 && otherRect.width() >= 1180 && otherRect.height() >= 660) ||
                (otherRect.left <= 8 && otherRect.top <= 8 && otherRect.width() >= 660 && otherRect.height() >= 1180)
            if (otherFull) {
                val sibPkg = Regex("""\b(com\.roblox\.clie[a-z0-9_]*)\b""").find(block)?.groupValues?.get(1)
                if (sibPkg != null && sibPkg != pkg) {
                    val sibSaved = readAppClonerSavedBounds(sibPkg)
                    if (sibSaved != null && (sibSaved.width() < otherRect.width() - 80 || sibSaved.height() < otherRect.height() - 80)) {
                        otherRect = sibSaved
                    }
                }
            }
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
     * Finds App Cloner's live floating title bar overlay (`TYPE_APPLICATION_OVERLAY` / `ty=2038`)
     * for `pkg` directly from `dumpsys window windows` (without the >=140px height filter used for
     * Roblox game windows). Returns exact live screen pixel bounds `[left, top, right, bottom]` of
     * the title bar both when tiled AND when maximized.
     */
    internal fun findAppClonerHeaderOverlayRect(
        pkg: String,
        expectedHeaderH: Int,
        winDumpOverride: String? = null
    ): Rect? {
        val winDump = winDumpOverride ?: SuShell.exec("dumpsys window windows 2>/dev/null")
        if (winDump.isEmpty()) return null
        val pkgRx = Regex("""\b${Regex.escape(pkg)}\b""")
        val minBarH = max(18, (expectedHeaderH * 0.55f).toInt())
        val maxBarH = max(96, (expectedHeaderH * 2.10f).toInt())
        val frameRxList = listOf(
            Regex("""mFrame=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]"""),
            Regex("""\bframe=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]"""),
            Regex("""(?:mBounds|mCompatFrame|mShownFrame|mVisibleFrame|Bounds)=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)"""),
            Regex("""(?:Frames:\s*containing|containing|frame|display)=\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
        )
        var best: Rect? = null
        var bestW = 0
        for (block in winDump.split("Window #").drop(1)) {
            if (!pkgRx.containsMatchIn(block)) continue
            if (block.contains("mHasSurface=false") || block.contains("mViewVisibility=0x8") || block.contains("isVisible=false")) continue
            val isOverlay = block.contains("APPLICATION_OVERLAY") ||
                block.contains("ty=2038") ||
                block.contains("SYSTEM_ALERT") ||
                block.contains("SYSTEM_OVERLAY")
            if (!isOverlay) continue
            for (rx in frameRxList) {
                var matchedInRx = false
                for (m in rx.findAll(block)) {
                    val l = m.groupValues[1].toIntOrNull() ?: continue
                    val t = m.groupValues[2].toIntOrNull() ?: continue
                    val r = m.groupValues[3].toIntOrNull() ?: continue
                    val b = m.groupValues[4].toIntOrNull() ?: continue
                    val w = r - l
                    val h = b - t
                    // Title bar is wide (>=180px) and thin (around 40dp), NOT a square minimized icon
                    if (w >= 180 && h in minBarH..maxBarH && w > h * 2) {
                        matchedInRx = true
                        if (w > bestW) {
                            bestW = w
                            best = Rect(l, t, r, b)
                        }
                    }
                }
                if (matchedInRx) break
            }
        }
        return best
    }

    /**
     * Detects a FULL-WIDTH focused App Cloner Material Blue (`#2196F3`) title bar near the top of
     * a live screenshot bitmap. Requires bright blue across BOTH left (14%-46%) AND right (54%-86%)
     * halves of the screen so a half-width tiled clone or small blue Roblox icon NEVER false-matches!
     * Returns exact pixel Rect `[left, top, right, bottom]` of the maximized title bar on screen.
     */
    internal fun detectMaximizedBlueTitleBar(bmp: Bitmap, expectedHeaderH: Int): Rect? {
        val w = bmp.width
        val h = bmp.height
        if (w < 300 || h < 200) return null
        fun isBlueTitlePx(px: Int): Boolean {
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            return b >= 165 && (b - r) >= 65 && (g - r) >= 30 && r <= 105
        }
        val maxScanY = min(h / 3, 240)
        val lStart = (w * 0.14f).toInt()
        val lEnd = (w * 0.46f).toInt()
        val rStart = (w * 0.54f).toInt()
        val rEnd = (w * 0.86f).toInt()
        val minBandH = max(16, (expectedHeaderH * 0.45f).toInt())
        val maxBandH = max(140, (expectedHeaderH * 2.30f).toInt())

        var bestTop = -1
        var bestBot = -1
        var curTop = -1
        var curBot = -1
        var gap = 0

        for (y in 0 until maxScanY) {
            var lTot = 0
            var lBlue = 0
            var x = lStart
            while (x <= lEnd) {
                lTot++
                if (isBlueTitlePx(bmp.getPixel(x, y))) lBlue++
                x += 4
            }
            var rTot = 0
            var rBlue = 0
            x = rStart
            while (x <= rEnd) {
                rTot++
                if (isBlueTitlePx(bmp.getPixel(x, y))) rBlue++
                x += 4
            }
            val rowIsFullBlue = lTot > 0 && rTot > 0 &&
                (lBlue.toFloat() / lTot.toFloat()) >= 0.45f &&
                (rBlue.toFloat() / rTot.toFloat()) >= 0.45f
            if (rowIsFullBlue) {
                if (curTop < 0) curTop = y
                curBot = y
                gap = 0
            } else if (curTop >= 0) {
                gap++
                if (gap > 2) {
                    val bandH = curBot - curTop + 1
                    if (bandH in minBandH..maxBandH && bandH > (bestBot - bestTop + 1)) {
                        bestTop = curTop
                        bestBot = curBot
                    }
                    curTop = -1
                    curBot = -1
                    gap = 0
                }
            }
        }
        if (curTop >= 0) {
            val bandH = curBot - curTop + 1
            if (bandH in minBandH..maxBandH && bandH > (bestBot - bestTop + 1)) {
                bestTop = curTop
                bestBot = curBot
            }
        }
        if (bestTop < 0) return null

        val midY = (bestTop + bestBot) / 2
        val sampleYs = listOf(
            (bestTop + 2).coerceAtMost(bestBot),
            midY,
            (bestBot - 2).coerceAtLeast(bestTop)
        ).distinct()
        var leftEdge = 0
        for (pxX in 0 until w / 4) {
            if (sampleYs.any { isBlueTitlePx(bmp.getPixel(pxX, it)) }) {
                leftEdge = pxX
                break
            }
        }
        var rightEdge = w - 1
        for (pxX in (w - 1) downTo (w * 3 / 4)) {
            if (sampleYs.any { isBlueTitlePx(bmp.getPixel(pxX, it)) }) {
                rightEdge = pxX
                break
            }
        }
        val barW = rightEdge - leftEdge + 1
        return if (barW >= (w * 0.72f).toInt()) Rect(leftEdge, bestTop, rightEdge + 1, bestBot + 1) else null
    }

    /**
     * Measures what fraction of screen pixels strictly OUTSIDE `excludeRect` (and its title bar)
     * changed between two full-screen captures. When a tiled clone maximizes to cover the screen,
     * pixels outside its old quadrant change dramatically (>=40%); when it restores, they return!
     */
    private fun computeOutsideDiffRatio(a: Bitmap, b: Bitmap, excludeRect: Rect, excludeHeaderH: Int): Float {
        if (a.width != b.width || a.height != b.height || a.width < 100 || a.height < 100) return 0f
        val w = a.width
        val h = a.height
        val exclL = excludeRect.left - 14
        val exclT = excludeRect.top - excludeHeaderH - 14
        val exclR = excludeRect.right + 14
        val exclB = excludeRect.bottom + 14
        val yMin = (h * 0.08f).toInt().coerceAtLeast(28)
        val yMax = (h * 0.90f).toInt().coerceAtLeast(yMin + 10)
        val xMin = 16
        val xMax = (w - 16).coerceAtLeast(xMin + 10)
        val cols = 22
        val rows = 14
        var total = 0
        var changed = 0
        for (ri in 0 until rows) {
            val y = yMin + ((yMax - yMin) * ri) / max(1, rows - 1)
            for (ci in 0 until cols) {
                val x = xMin + ((xMax - xMin) * ci) / max(1, cols - 1)
                if (x in exclL..exclR && y in exclT..exclB) continue
                val p1 = a.getPixel(x, y)
                val p2 = b.getPixel(x, y)
                val diff = abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)) +
                    abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)) +
                    abs((p1 and 0xFF) - (p2 and 0xFF))
                total++
                if (diff > 48) changed++
            }
        }
        return if (total < 10) 0f else changed.toFloat() / total.toFloat()
    }

    /**
     * Temporarily maximizes a tiled App Cloner FloatingApp window to full screen (via its exact
     * TouchListenerTop `[ □ ]` maximize button), verifies maximize LIVE via `dumpsys` overlay +
     * full-width blue title bar pixels + outside-quadrant screen diff (NEVER trusting stale XML
     * prefs!), encodes the FULL maximized screen (never cropped back to the small quadrant!), and
     * immediately taps & live-verifies Restore `[ □ ]` back to its exact normal size and position!
     */
    private data class MaxProbe(
        val rawFile: File?,
        val bmp: Bitmap?,
        val didMaximize: Boolean,
        val postHdr: Rect?,
        val blueBar: Rect?
    )

    @Synchronized
    fun captureMaximizedCloneScreenshot(c: Context, pkg: String): Pair<File?, String> {
        val isRunning = SuShell.exec("pidof $pkg 2>/dev/null").isNotBlank()
        if (!isRunning) {
            return captureFullScreen(c) to "Full Screen (App Closed)"
        }

        screenshotInProgress = true
        try {
            Rejoiner.hold3dRenderForScreenshot(12_000L)
            if (Rejoiner.loadConfig(c).render3dOff) {
                runCatching { Thread.sleep(1_800L) }
            }

            val info = Rejoiner.getLiveDisplayInfo(c)
            val headerH = info.headerH
            if (findLiveActivityWindowBounds(pkg) == null) {
                restoreMinimizedCloneIfNeeded(pkg)
            }

            val origRect = readAppClonerSavedBounds(pkg)
                ?: Rejoiner.slots[pkg]?.targetBounds
                ?: findOuterWindowBounds(pkg)
            val preHeaderOverlay = findAppClonerHeaderOverlayRect(pkg, headerH)

            val alreadySingleFull = origRect == null || (
                origRect.width() >= info.landW - 80 &&
                    origRect.height() >= info.landH - headerH - info.statusBarH - 80
                )

            fun encodeMaximizedContent(bmp: Bitmap, hdr: Rect?, blue: Rect?): File? {
                val topBar = hdr ?: blue
                val cLeft = (topBar?.left ?: 0).coerceIn(0, (bmp.width * 0.06f).toInt())
                val cRight = (topBar?.right ?: bmp.width).coerceIn((bmp.width * 0.90f).toInt(), bmp.width)
                val cTop = (topBar?.bottom ?: (info.statusBarH + headerH)).coerceIn(0, (bmp.height * 0.22f).toInt())
                val cBottom = if (info.landH in (bmp.height - 108)..bmp.height) info.landH else bmp.height
                val cw = (cRight - cLeft).coerceAtLeast(1)
                val ch = (cBottom - cTop).coerceAtLeast(1)
                val contentBmp = if (cw >= (bmp.width * 0.82f).toInt() && ch >= (bmp.height * 0.68f).toInt()) {
                    Bitmap.createBitmap(bmp, cLeft, cTop, cw, ch)
                } else {
                    bmp
                }
                val jpg = encodeDiscordJpeg(c, contentBmp, "clone_full")
                if (contentBmp !== bmp) contentBmp.recycle()
                return jpg
            }

            if (alreadySingleFull) {
                val rawFile = captureFullScreenRaw(c) ?: return null to "Capture Failed"
                val bmp = BitmapFactory.decodeFile(rawFile.absolutePath)
                if (bmp == null) return rawFile to "Full Screen"
                val blue = detectMaximizedBlueTitleBar(bmp, headerH)
                val outFile = encodeMaximizedContent(bmp, preHeaderOverlay, blue)
                bmp.recycle()
                rawFile.delete()
                if (outFile == null) return null to "Capture Failed"
                return outFile to "Full Screen"
            }

            val orig = origRect!!
            val beforeRaw = captureFullScreenRaw(c)
            val beforeBmp = beforeRaw?.let { BitmapFactory.decodeFile(it.absolutePath) }
            beforeRaw?.delete()
            val screenW = beforeBmp?.width ?: info.landW
            val screenH = beforeBmp?.height ?: info.landH

            // Helper to restore a currently-maximized clone back to `orig` with LIVE verification!
            fun restoreMaximizedAndVerify(postHdr: Rect?, blueBar: Rect?, beforeWasTiled: Boolean = true): Boolean {
                val pts = mutableListOf<Pair<Int, Int>>()
                fun addPt(rxRaw: Int, ryRaw: Int) {
                    val rx = rxRaw.coerceIn(40, screenW - max(headerH, 26) - 6)
                    val ry = ryRaw.coerceIn(10, (screenH / 4).coerceAtLeast(96))
                    if (pts.none { abs(it.first - rx) <= 6 && abs(it.second - ry) <= 6 }) {
                        pts.add(rx to ry)
                    }
                }
                // Priority 1: Exact live dumpsys overlay title bar (works regardless of color/DPI/immersive)
                if (postHdr != null && postHdr.width() >= (screenW * 0.72f).toInt()) {
                    val bh = postHdr.height().coerceIn(24, 120)
                    addPt(postHdr.right - (bh * 1.36f).toInt(), postHdr.centerY())
                }
                // Priority 2: Exact pixel-measured bright blue maximized title bar on screen!
                if (blueBar != null) {
                    val bh = blueBar.height().coerceIn(24, 120)
                    addPt(blueBar.right - (bh * 1.36f).toInt(), blueBar.centerY())
                }
                // Priority 3: Standard statusBarH + headerH/2 and immersive 0 + headerH/2 fallbacks
                val baseRight = postHdr?.right ?: blueBar?.right ?: screenW
                val baseBarH = (postHdr?.height() ?: blueBar?.height() ?: headerH).coerceIn(24, 120)
                addPt(baseRight - (baseBarH * 1.36f).toInt(), info.statusBarH + (headerH * 0.50f).toInt())
                addPt(baseRight - (baseBarH * 1.36f).toInt(), (headerH * 0.50f).toInt())
                // Priority 4: Slightly further left inside [1.0..1.8]*barH (safely AWAY from Close X)
                val bestY = postHdr?.centerY() ?: blueBar?.centerY() ?: (info.statusBarH + (headerH * 0.50f).toInt())
                addPt(baseRight - (baseBarH * 1.52f).toInt(), bestY)
                addPt(baseRight - (baseBarH * 1.22f).toInt(), bestY)

                var restoredOk = false
                for ((idx, pt) in pts.take(4).withIndex()) {
                    val (rx, ry) = pt
                    log("[CHECKSTATUS] Restore tap #${idx + 1} on ${pkg.removePrefix("com.roblox.")} @ ($rx,$ry)")
                    SuShell.exec("input swipe $rx $ry $rx $ry 120")
                    runCatching { Thread.sleep(620L) }

                    val curHdr = findAppClonerHeaderOverlayRect(pkg, headerH)
                    if (curHdr != null && curHdr.width() <= orig.width() + 90) {
                        restoredOk = true
                        break
                    }
                    val verRaw = captureFullScreenRaw(c)
                    val verBmp = verRaw?.let { BitmapFactory.decodeFile(it.absolutePath) }
                    verRaw?.delete()
                    if (verBmp != null) {
                        val stillBlue = detectMaximizedBlueTitleBar(verBmp, headerH)
                        val barGone = (blueBar != null && stillBlue == null)
                        val diffFromBefore = if (beforeBmp != null) {
                            computeOutsideDiffRatio(beforeBmp, verBmp, orig, headerH)
                        } else if (beforeWasTiled) 1f else 0f
                        val screenBackToTiled = if (beforeWasTiled) diffFromBefore < 0.35f else diffFromBefore >= 0.35f
                        val shrunk = barGone || screenBackToTiled
                        verBmp.recycle()
                        if (shrunk) {
                            restoredOk = true
                            break
                        }
                    }
                }
                if (!restoredOk) {
                    Rejoiner.syncAppClonerBounds(pkg, orig)
                }
                log("[CHECKSTATUS] Restored ${pkg.removePrefix("com.roblox.")} back to normal (ok=$restoredOk)")
                return restoredOk
            }

            // Self-heal case: if this tiled clone was ALREADY left maximized on screen before this command!
            val preBlueBar = beforeBmp?.let { detectMaximizedBlueTitleBar(it, headerH) }
            val preAlreadyMax = preHeaderOverlay != null &&
                preHeaderOverlay.width() > orig.width() + 100 &&
                preHeaderOverlay.width() >= (screenW * 0.78f).toInt()
            if (preAlreadyMax && beforeBmp != null) {
                log("[CHECKSTATUS] ${pkg.removePrefix("com.roblox.")} was already maximized -> capturing full screen & restoring to normal")
                val outFile = encodeMaximizedContent(beforeBmp, preHeaderOverlay, preBlueBar)
                val restoredOk = restoreMaximizedAndVerify(preHeaderOverlay, preBlueBar, beforeWasTiled = false)
                beforeBmp.recycle()
                return outFile to if (restoredOk) "Full-Screen (Auto-Restored)" else "Full-Screen"
            }

            // Locate exact current tiled title bar (prefer live dumpsys overlay over saved XML!)
            val tiledHeader = if (preHeaderOverlay != null &&
                preHeaderOverlay.width() in (orig.width() - 90).coerceAtLeast(160)..(orig.width() + 90)
            ) {
                preHeaderOverlay
            } else {
                Rect(orig.left, (orig.top - headerH).coerceAtLeast(0), orig.right, orig.top)
            }
            val tiledBarH = tiledHeader.height().coerceIn(24, 120)
            val titleY = tiledHeader.centerY().coerceIn(8, screenH - 8)
            val titleMidX = tiledHeader.centerX().coerceIn(
                tiledHeader.left + 14,
                (tiledHeader.right - tiledBarH * 2).coerceAtLeast(tiledHeader.left + 14)
            )
            // Exact TouchListenerTop hitbox: Close=[right-1.0*h, right], Maximize=[right-1.8*h, right-1.0*h]
            val maxX = (tiledHeader.right - (tiledBarH * 1.36f).toInt()).coerceIn(
                tiledHeader.left + 8,
                tiledHeader.right - tiledBarH - 4
            )

            log("[CHECKSTATUS] Maximizing ${pkg.removePrefix("com.roblox.")} from [${orig.left},${orig.top},${orig.right},${orig.bottom}] via tap ($maxX,$titleY)")
            SuShell.exec("input swipe $titleMidX $titleY $titleMidX $titleY 80")
            runCatching { Thread.sleep(220L) }
            SuShell.exec("input swipe $maxX $titleY $maxX $titleY 120")
            runCatching { Thread.sleep(850L) }

            fun probeMaximized(): MaxProbe {
                val rf = captureFullScreenRaw(c)
                val bmp = rf?.let { BitmapFactory.decodeFile(it.absolutePath) }
                if (bmp == null) {
                    rf?.delete()
                    return MaxProbe(null, null, false, null, null)
                }
                val postHdr = findAppClonerHeaderOverlayRect(pkg, headerH)
                val blueBar = detectMaximizedBlueTitleBar(bmp, headerH)
                val postSaved = readAppClonerSavedBounds(pkg)
                val hdrExpanded = postHdr != null && (
                    postHdr.width() > orig.width() + 100 ||
                        (postHdr.width() >= (bmp.width * 0.78f).toInt() && postHdr.top < orig.top - headerH - 36)
                    )
                val blueExpanded = blueBar != null && (
                    orig.width() < (bmp.width * 0.72f).toInt() ||
                        blueBar.top < orig.top - headerH - 36
                    )
                val diffOut = if (beforeBmp != null) computeOutsideDiffRatio(beforeBmp, bmp, orig, headerH) else 0f
                val savedExpanded = postSaved != null &&
                    (postSaved.width() > orig.width() + 80 || postSaved.height() > orig.height() + 80)
                val isMax = hdrExpanded || blueExpanded || diffOut >= 0.38f || savedExpanded
                log("[CHECKSTATUS] MaxVerify ${pkg.removePrefix("com.roblox.")}: max=$isMax (hdr=$hdrExpanded blue=$blueExpanded diff=${(diffOut * 100).toInt()}% xml=$savedExpanded)")
                return MaxProbe(rf, bmp, isMax, postHdr, blueBar)
            }

            var probe = probeMaximized()
            if (!probe.didMaximize) {
                probe.bmp?.recycle()
                probe.rawFile?.delete()
                SuShell.exec("input swipe $maxX $titleY $maxX $titleY 120")
                runCatching { Thread.sleep(850L) }
                probe = probeMaximized()
            }

            val finalProbe = probe
            val maxBmp = finalProbe.bmp
            if (!finalProbe.didMaximize || maxBmp == null) {
                log("[CHECKSTATUS] Maximize tap genuinely did not expand window -> falling back to window crop")
                beforeBmp?.recycle()
                maxBmp?.recycle()
                val rawForCrop = finalProbe.rawFile ?: captureFullScreenRaw(c) ?: return null to "Capture Failed"
                return cropToCloneWindow(c, rawForCrop, pkg, explicitBounds = orig) to "Window Crop"
            }

            // Encode the FULL maximized clone view (NEVER crop back to the old small `orig` quadrant!)
            val outFile = encodeMaximizedContent(maxBmp, finalProbe.postHdr, finalProbe.blueBar)
            maxBmp.recycle()
            finalProbe.rawFile?.delete()

            // Immediately restore the clone back to its exact normal tiled size & position!
            val restoredOk = restoreMaximizedAndVerify(finalProbe.postHdr, finalProbe.blueBar)
            beforeBmp?.recycle()

            if (outFile == null) return null to "Capture Failed"
            return outFile to if (restoredOk) "Full-Screen (Auto-Maximized & Restored)" else "Full-Screen (Auto-Maximized)"
        } finally {
            screenshotInProgress = false
        }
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

    fun scanRbx(c: Context, fastCheck: Boolean = false): List<AccInfo> {
        val clones = Rejoiner.discoverClones()
        val res = mutableListOf<AccInfo>()
        for (slot in clones) {
            val isLoggedIn = Rejoiner.hasLoggedInAccount(c, slot.pkg, fastCheck = fastCheck)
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

    fun fmtLine(idx: Int, a: AccInfo, liveMap: Map<String, Pair<Int, Boolean>>? = null): String {
        val slot = Rejoiner.slots[a.pkg]
        val now = System.currentTimeMillis()
        val liveEntry = liveMap?.get(a.pkg)
        val liveRss = liveEntry?.first ?: slot?.memMb ?: 0
        val hasWin = liveEntry?.second ?: false
        val hasFreshPing = slot != null && slot.lastPingMs > 0L && (now - slot.lastPingMs) < 90_000L
        // Require a REAL window on screen (or fresh Lua ping <90s) — NEVER show a closed 513MB zombie as Running!
        val isCloneOpen = liveRss >= 200 && (hasWin || hasFreshPing)
        val telemetry = if (isCloneOpen && slot != null && slot.lastPingMs > 0L) {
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
            "ACTIVE" -> if (isCloneOpen) {
                "🟢 *(Running • ${liveRss}MB)*$extra$telemetry"
            } else if (liveRss >= 200) {
                "⚫ *(Not Open / Zombie ${liveRss}MB)*$extra"
            } else {
                "⚫ *(Not Open)*$extra"
            }
            "LOGGED OUT" -> "🔴 *(Logged Out)*"
            else -> "⚪ *(Empty)*"
        }
        return "`[${idx + 1}]` **${a.user}** $tag — `${a.pkg.removePrefix("com.roblox.")}`"
    }

    fun fmtAll(list: List<AccInfo>): String {
        val liveMap = Rejoiner.readLiveClonePresenceMap(list.map { it.pkg })
        return list.mapIndexed { i, a -> fmtLine(i, a, liveMap) }.joinToString("\n")
    }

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

class PilotService : Service() {
    companion object {
        @Volatile var isRunning = false
        const val ACTION_START_REJOIN = "com.pilot.bot.ACTION_START_REJOIN"
        const val ACTION_RECONNECT_BOT = "com.pilot.bot.ACTION_RECONNECT_BOT"
    }
    private var hub: HubClient? = null
    private var wl: PowerManager.WakeLock? = null
    private val syncExec = Executors.newScheduledThreadPool(4) { r ->
        Thread(r, "Pilot-Sync").apply { isDaemon = true }
    }
    private val bridgePool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "Pilot-Bridge").apply { isDaemon = true }
    }
    private var localServer: ServerSocket? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @Synchronized
    private fun ensureTransportConnected(forceReconnect: Boolean) {
        if (hub == null) {
            val client = HubClient(this)
            hub = client
            installHubEventHooks()
            client.start()
        } else {
            installHubEventHooks()
            hub?.ensureConnected(forceReconnect = forceReconnect)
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
                        if (PilotCore.isExplicitlyStopped(this)) {
                            PilotCore.log("[CORE] Ignored delayed START_REJOIN — user explicitly stopped Auto-Rejoiner")
                            return@runCatching
                        }
                        // Brief settle so PilotService.onCreate's startup Rejoiner.start() wins cleanly with zero race
                        runCatching { Thread.sleep(400L) }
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
                val shouldStartRejoin = !PilotCore.isExplicitlyStopped(this) &&
                    (cfg.enabled || PilotCore.isRejoinArmedOnDisk())
                if (shouldStartRejoin) {
                    if (!cfg.enabled) Rejoiner.saveConfig(this, cfg.copy(enabled = true))
                    Rejoiner.start(this)
                } else {
                    PilotCore.log("[CORE] Service ready — Auto-Rejoiner is OFF")
                }
            }
        }.apply { isDaemon = true; start() }

        // Separate non-blocking background thread for windowing reset, root guardian & clearing legacy AdGuard DNS
        Thread {
            runCatching { Rejoiner.restoreNativeWindowingDefaults(force = true) }
            runCatching { PilotCore.startRootGuardian(this) }
            runCatching { PilotCore.clearLegacyAdGuardDns() }
            runCatching { SuShell.exec("rm -f /sdcard/pilot_key_checkpoint.json >/dev/null 2>&1") }
        }.apply { isDaemon = true; start() }

        syncExec.scheduleAtFixedRate({
            PilotCore.touchHeartbeat()
        }, 2, 10, TimeUnit.SECONDS)

        // 24/7 Liveness Self-Healer: if Rejoiner's watchdog or launch executor ever stalls >90s,
        // automatically resets hung SuShell / wedged threads and resumes monitoring seamlessly!
        syncExec.scheduleAtFixedRate({
            runCatching { Rejoiner.checkAndHealLiveness(this) }
        }, 45, 45, TimeUnit.SECONDS)

        // Passive Delta key link watcher (ultra-light 15s single-command check; catches manual staff Receive Key!)
        syncExec.scheduleAtFixedRate({
            runCatching { DeltaKeyWatcher.checkPassiveDeltaLink(this) }
        }, 12, 15, TimeUnit.SECONDS)

        var last: List<AccInfo>? = null
        syncExec.scheduleAtFixedRate({
            if (Rejoiner.isLaunching() || DeltaKeyWatcher.isFetching()) return@scheduleAtFixedRate
            // Fast 90s local disk sync while Rejoiner is active (zero HTTP/I/O lag on live Roblox clones!)
            val useFast = Rejoiner.isRunning()
            val cur = PilotCore.scanRbx(this, fastCheck = useFast)
            if (cur != last) {
                last = cur
                cur.forEach {
                    PilotCore.log("[SYNC] ${it.pkg.removePrefix("com.roblox.")} -> ${it.user} (${it.status})")
                }
                if (hub?.isConnected == true) {
                    runCatching { hub?.sendHelloOrPing("ping") }
                }
            }
        }, 15, 90, TimeUnit.SECONDS)

        syncExec.scheduleAtFixedRate({
            AppUpdater.checkAndInstall(this, force = false)
        }, 25, 900, TimeUnit.SECONDS)

        // Automatic whole-device screenshot every 5 minutes to /pilot_setup webhook/channel
        val autoSsJitterSec = 300L + (abs(PilotCore.getCloud(this).hashCode()) % 20).toLong()
        syncExec.scheduleAtFixedRate({
            runCatching {
                if (!PilotCore.getAutoSsEnabled(this)) return@runCatching
                val wh = PilotCore.getWebhookUrl(this)
                val hubReady = hub?.isConnected == true
                if (wh.isBlank() && !hubReady) return@runCatching

                val cl = PilotCore.getCloud(this)
                val list = PilotCore.cachedScan.ifEmpty { PilotCore.scanRbx(this, fastCheck = true) }
                val summary = if (list.isNotEmpty()) PilotCore.fmtAll(list) else "No Roblox slots found."
                val img = PilotCore.captureFullScreen(this)
                if (img != null) {
                    val sentWh = if (wh.isNotBlank()) {
                        PilotCore.sendWebhookEmbed(this, "📸 $cl — 5-Min Device Snapshot", summary, 0x38BDF8, img)
                    } else false
                    if (!sentWh && hubReady) {
                        hub?.sendEvent("auto_ss", "📸 $cl — 5-Min Device Snapshot", summary, 0x38BDF8, img)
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
                params["state"].orEmpty(),
                params["uid"]?.toLongOrNull() ?: 0L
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
                if (user.isNotEmpty()) {
                    PilotCore.log("[LUA-SS] $user")
                    if (hub?.isConnected == true) {
                        val acc = PilotCore.scanRbx(this, fastCheck = true).firstOrNull { it.user.equals(user, true) }
                        if (acc != null) {
                            val img = PilotCore.captureNativeRobloxScreenshot(this, acc.pkg, acc.user)
                                ?: PilotCore.captureCloneWindowScreenshot(this, acc.pkg, alreadyWaitedFor3d = true).first
                            if (img != null) {
                                hub?.sendEvent("lua_ss", "📸 ${acc.user} (${PilotCore.getCloud(this)})", "Live window capture", 0x38BDF8, img)
                                img.delete()
                            }
                        }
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
        // BootReceiver: ALWAYS start service if Hub configured OR Auto-Rejoiner is enabled/armed (works offline too!)
        val pending = goAsync()
        Thread {
            try {
                runCatching { PilotCore.clearLegacyAdGuardDns() }
                runCatching { PilotCore.tryAutoSeedFromDisk(appCtx) }
                runCatching { DeltaKeyWatcher.attach(appCtx) }
                runCatching {
                    val alreadyOpenedBefore = PilotCore.isCloudNameConfirmed(appCtx)
                    val explicitStop = PilotCore.isExplicitlyStopped(appCtx)
                    val isPkgReplace = (action == Intent.ACTION_MY_PACKAGE_REPLACED)
                    val shouldAutoRejoin = !explicitStop && (
                        Rejoiner.loadConfig(appCtx).enabled ||
                            PilotCore.isRejoinArmedOnDisk() ||
                            (alreadyOpenedBefore && isPkgReplace)
                        )
                    if (shouldAutoRejoin) {
                        val cur = Rejoiner.loadConfig(appCtx)
                        if (!cur.enabled) Rejoiner.saveConfig(appCtx, cur.copy(enabled = true))
                        PilotCore.setRejoinArmedOnDisk(true)
                        PilotCore.startService(appCtx, PilotService.ACTION_START_REJOIN)
                    } else if (PilotCore.hasBotConnectionConfig(appCtx) && PilotCore.shouldAutoStart(appCtx)) {
                        PilotCore.startService(appCtx)
                    }
                }
            } finally {
                runCatching { pending.finish() }
            }
        }.apply { isDaemon = true; start() }
    }
}