package com.reelgrab.app.entry

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import com.reelgrab.app.download.DownloadService
import com.reelgrab.app.util.ReelLog

/**
 * Invisible, zero-layout entry point for ACTION_SEND and ACTION_VIEW intents.
 * Extracts raw text/URL, promotes straight to a foreground Service while still in
 * the foreground launch window, and terminates immediately.
 */
class ShareReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val entryElapsedNs = SystemClock.elapsedRealtimeNanos()
        super.onCreate(savedInstanceState)
        try {
            handleIntent(intent, entryElapsedNs)
        } finally {
            finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        val entryElapsedNs = SystemClock.elapsedRealtimeNanos()
        super.onNewIntent(intent)
        try {
            handleIntent(intent, entryElapsedNs)
        } finally {
            finish()
        }
    }

    private fun handleIntent(incoming: Intent?, entryElapsedNs: Long) {
        if (incoming == null) return
        val rawInput = extractRawInput(incoming) ?: run {
            ReelLog.warn("entry", "Ignored intent with empty payload action=${incoming.action}")
            return
        }
        val serviceIntent = DownloadService.createEnqueueIntent(
            context = this,
            rawText = rawInput,
            entryElapsedNs = entryElapsedNs,
        )
        // Must be called before finish() while Activity holds foreground FGS-start exemption
        startForegroundService(serviceIntent)
    }

    private fun extractRawInput(incoming: Intent): String? {
        return when (incoming.action) {
            Intent.ACTION_SEND -> {
                incoming.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
                    ?: incoming.clipData
                        ?.takeIf { it.itemCount > 0 }
                        ?.getItemAt(0)
                        ?.coerceToText(this)
                        ?.toString()
                        ?.takeIf { it.isNotBlank() }
            }
            Intent.ACTION_VIEW -> incoming.dataString?.takeIf { it.isNotBlank() }
            else -> incoming.dataString?.takeIf { it.isNotBlank() }
                ?: incoming.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }
        }
    }
}
