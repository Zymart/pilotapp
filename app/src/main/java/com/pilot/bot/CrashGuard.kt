package com.pilot.bot

import android.content.Context
import android.os.Looper
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide crash guard.
 *  - Background-thread exceptions are logged & swallowed so one bad worker thread
 *    (Discord bot, rejoiner, bridge, screenshot) can never kill the whole app.
 *  - Main-thread crashes are saved to last_crash.txt (shown in Logs on next open)
 *    and then handed to Android's default handler.
 */
object CrashGuard {
    private val installed = AtomicBoolean(false)
    private const val CRASH_FILE = "last_crash.txt"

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

    /** Returns and clears the last saved crash report (if any). */
    fun consumeLastCrash(ctx: Context): String {
        val f = File(ctx.applicationContext.filesDir, CRASH_FILE)
        if (!f.exists()) return ""
        val txt = runCatching { f.readText() }.getOrDefault("")
        runCatching { f.delete() }
        return txt
    }

    /**
     * Android 11+: asks the system WHY the app's last process died
     * (crash, ANR, force-stop by root, low memory, native signal...).
     * Returns "" if the last exit was normal or already reported.
     */
    fun describeLastExit(ctx: Context): String {
        if (android.os.Build.VERSION.SDK_INT < 30) return ""
        return runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val info = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 1).firstOrNull() ?: return ""
            val prefs = ctx.getSharedPreferences("pilot_crashguard", Context.MODE_PRIVATE)
            if (prefs.getLong("last_exit_ts", 0L) == info.timestamp) return ""
            prefs.edit().putLong("last_exit_ts", info.timestamp).apply()

            val reason = when (info.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH (native)"
                android.app.ApplicationExitInfo.REASON_ANR -> "ANR (UI froze)"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW MEMORY"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "KILLED BY SIGNAL"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "FORCE-STOPPED"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE RESOURCE USE"
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT FAILURE"
                android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY DIED"
                android.app.ApplicationExitInfo.REASON_PACKAGE_UPDATED -> return "" // normal after installing APK
                android.app.ApplicationExitInfo.REASON_EXIT_SELF,
                android.app.ApplicationExitInfo.REASON_USER_STOPPED,
                android.app.ApplicationExitInfo.REASON_OTHER,
                android.app.ApplicationExitInfo.REASON_UNKNOWN -> return ""
                else -> "REASON ${info.reason}"
            }
            val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(info.timestamp))
            var trace = ""
            if (info.reason == android.app.ApplicationExitInfo.REASON_ANR) {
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
