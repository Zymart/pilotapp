package com.pilot.bot

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager

/**
 * Invisible 1x1 translucent Activity used ONLY on Android 10+ right after pressing Delta's
 * "Receive Key" button when background ClipboardManager reads are blocked by OS policy.
 * Acquires focus for ~60ms, reads the exact untruncated ClipboardManager primaryClip String,
 * delivers it to DeltaKeyWatcher, and finishes immediately with zero animation.
 */
class ClipboardPeekActivity : Activity() {
    private var delivered = false
    private val handler = Handler(Looper.getMainLooper())
    private val fallbackFinish = Runnable {
        if (!delivered) {
            delivered = true
            readAndDeliver()
        }
        finishSilently()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        runCatching {
            window.setLayout(1, 1)
            window.setGravity(Gravity.TOP or Gravity.START)
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            window.setDimAmount(0f)
        }
        handler.postDelayed(fallbackFinish, 500L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !delivered) {
            delivered = true
            handler.removeCallbacks(fallbackFinish)
            handler.post {
                readAndDeliver()
                finishSilently()
            }
        }
    }

    private fun readAndDeliver() {
        val text = runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this)?.toString()?.trim().orEmpty()
            } else {
                ""
            }
        }.getOrDefault("")
        DeltaKeyWatcher.onPeekClipboardResult(text)
    }

    private fun finishSilently() {
        runCatching {
            finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(fallbackFinish)
        if (!delivered) {
            delivered = true
            DeltaKeyWatcher.onPeekClipboardResult("")
        }
        super.onDestroy()
    }
}
