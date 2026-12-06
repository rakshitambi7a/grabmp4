package com.reelgrab.app.util

import android.os.SystemClock
import android.util.Log

/**
 * Structured logger for ReelGrab.
 * Emits compact stage-timing records under tag "ReelGrab" for `adb logcat -s ReelGrab`.
 */
object ReelLog {
    const val TAG = "ReelGrab"

    fun stage(jobId: String, stage: String, elapsedMs: Long, detail: String = "") {
        val msg = if (detail.isEmpty()) {
            "[$jobId] stage=$stage elapsedMs=$elapsedMs"
        } else {
            "[$jobId] stage=$stage elapsedMs=$elapsedMs $detail"
        }
        Log.i(TAG, msg)
    }

    fun info(jobId: String, message: String) {
        Log.i(TAG, "[$jobId] $message")
    }

    fun warn(jobId: String, message: String, error: Throwable? = null) {
        if (error != null) {
            Log.w(TAG, "[$jobId] $message: ${error.javaClass.simpleName}: ${error.message}", error)
        } else {
            Log.w(TAG, "[$jobId] $message")
        }
    }

    fun error(jobId: String, message: String, error: Throwable? = null) {
        if (error != null) {
            Log.e(TAG, "[$jobId] $message: ${error.javaClass.simpleName}: ${error.message}", error)
        } else {
            Log.e(TAG, "[$jobId] $message")
        }
    }

    fun elapsedMsSince(startElapsedNs: Long): Long {
        if (startElapsedNs <= 0L) return -1L
        return (SystemClock.elapsedRealtimeNanos() - startElapsedNs) / 1_000_000L
    }
}
