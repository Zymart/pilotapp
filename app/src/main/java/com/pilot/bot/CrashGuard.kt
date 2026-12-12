package com.pilot.bot

import android.annotation.TargetApi
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Looper
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide crash guard (compatible with Android 7 - 15, including Android 10 / API 29).
 *  - Background-thread exceptions are logged & swallowed so one bad worker thread
 *    (Discord bot, rejoiner, bridge, screenshot) can never kill the whole app.
 *  - Main-thread crashes are saved to last_crash.txt (shown in a popup & Logs on next open).
 *  - Native RenderThread crash guard: if UI dies while drawing its first frames, the next launch
 *    automatically uses SafeRenderMode (zero animated shaders) so the UI always opens.
 *  - On Android 10 (API 29) and below, inspects rooted logcat for fatal/native/force-stop exits.
 */
object CrashGuard {
    private val installed = AtomicBoolean(false)
    private const val CRASH_FILE = "last_crash.txt"
    private const val PREFS_NAME = "pilot_crashguard"

    fun install(ctx: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val isMain = thread == Looper.getMainLooper().thread

            runCatching {
                File(appCtx.filesDir, CRASH_FILE).writeText(
                    "[$stamp] ${if (isMain) "MAIN" else "BG"} thread '${thread.name}' (${PilotCore.APP_VERSION})\n$trace"
                )
            }
            runCatching {
                PilotCore.log("[CRASH-GUARD] ${thread.name}: ${error.javaClass.simpleName}: ${error.message?.take(140)}")
            }

            if (isMain) {
                previous?.uncaughtException(thread, error)
            }
            // Background threads: swallow so the app/service keeps running.
        }
    }

    /**
     * Marks UI frame rendering as starting. If the previous launch never reached
     * [markUiRenderHealthy] (for example, an Android 10 RenderThread / Skia native crash),
     * returns true so MainActivity switches to static safe rendering.
     */
    fun shouldUseSafeRenderMode(ctx: Context): Boolean {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val stuckBooting = prefs.getBoolean("ui_boot_guard_active", false)
        val latchedSafe = prefs.getBoolean("safe_render_latched", false)
        if (stuckBooting && !latchedSafe) {
            prefs.edit().putBoolean("safe_render_latched", true).apply()
        }
        prefs.edit().putBoolean("ui_boot_guard_active", true).commit()
        return stuckBooting || latchedSafe
    }

    fun markUiRenderHealthy(ctx: Context) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("ui_boot_guard_active", false)
            .apply()
    }

    /** Returns and clears the last saved crash report (if any). */
    fun consumeLastCrash(ctx: Context): String {
        val f = File(ctx.applicationContext.filesDir, CRASH_FILE)
        if (!f.exists()) return ""
        val txt = runCatching { f.readText() }.getOrDefault("")
        runCatching { f.delete() }
        return txt
    }

    /**
     * Fetches the system exit/crash reason from the previous run (works on BOTH Android 11+
     * via ApplicationExitInfo AND Android 7-10 via rooted logcat on a background thread).
     */
    fun inspectLastExitAsync(ctx: Context, onFound: (String) -> Unit) {
        val appCtx = ctx.applicationContext
        Thread {
            val report = if (Build.VERSION.SDK_INT >= 30) {
                Api30ExitInspector.describe(appCtx)
            } else {
                describeViaLogcat(appCtx)
            }
            if (report.isNotBlank()) {
                onFound(report)
            }
        }.apply { isDaemon = true; start() }
    }

    private fun describeViaLogcat(ctx: Context): String {
        return runCatching {
            val raw = PilotCore.suOneShot(
                "logcat -d -b crash -t 30 2>/dev/null; " +
                    "echo '---SYS---'; " +
                    "logcat -d -t 140 2>/dev/null | grep -E 'FATAL EXCEPTION|ANR in com\\.pilot\\.bot|SIGSEGV|SIGABRT|libhwui|Force stopping com\\.pilot\\.bot|WIN DEATH.*com\\.pilot\\.bot|Process com\\.pilot\\.bot.*has died' | tail -n 15",
                timeoutSec = 4L
            )
            if (raw.isBlank()) return ""
            val crashPart = raw.substringBefore("---SYS---").trim()
            val sysPart = raw.substringAfter("---SYS---", "").trim()
            val relevantCrash = if (crashPart.contains("com.pilot.bot")) {
                crashPart.lines().takeLast(25).joinToString("\n")
            } else ""
            val combined = listOf(relevantCrash, sysPart).filter { it.isNotBlank() }.joinToString("\n").trim()
            if (combined.isBlank()) return ""

            val sig = combined.hashCode().toString()
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.getString("last_logcat_sig", "") == sig) return ""
            prefs.edit().putString("last_logcat_sig", sig).apply()
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) previous exit log:\n$combined"
        }.getOrDefault("")
    }

    @TargetApi(30)
    private object Api30ExitInspector {
        fun describe(ctx: Context): String {
            return runCatching {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val info = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull() ?: return ""
                val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (prefs.getLong("last_exit_ts", 0L) == info.timestamp) return ""
                prefs.edit().putLong("last_exit_ts", info.timestamp).apply()

                val reason = when (info.reason) {
                    ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH (native)"
                    ApplicationExitInfo.REASON_ANR -> "ANR (UI froze)"
                    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY"
                    ApplicationExitInfo.REASON_SIGNALED -> "KILLED BY SIGNAL"
                    ApplicationExitInfo.REASON_USER_REQUESTED -> "FORCE-STOPPED"
                    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE RESOURCE USE"
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT FAILURE"
                    ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY DIED"
                    ApplicationExitInfo.REASON_PACKAGE_UPDATED -> return ""
                    ApplicationExitInfo.REASON_EXIT_SELF,
                    ApplicationExitInfo.REASON_USER_STOPPED,
                    ApplicationExitInfo.REASON_OTHER,
                    ApplicationExitInfo.REASON_UNKNOWN -> return ""
                    else -> "REASON ${info.reason}"
                }
                val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(info.timestamp))
                var trace = ""
                if (info.reason == ApplicationExitInfo.REASON_ANR) {
                    trace = runCatching {
                        info.traceInputStream?.bufferedReader()?.use { r ->
                            r.lineSequence().take(45).joinToString("\n")
                        }.orEmpty()
                    }.getOrDefault("")
                }
                "Last close @ $stamp: $reason — ${info.description.orEmpty()}" +
                    (if (trace.isNotBlank()) "\n$trace" else "")
            }.getOrDefault("")
        }
    }
}
