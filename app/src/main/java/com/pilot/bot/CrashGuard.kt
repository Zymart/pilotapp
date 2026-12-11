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
}
