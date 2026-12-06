package com.reelgrab.app.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.reelgrab.app.R
import com.reelgrab.app.util.ReelLog

/**
 * Foreground download service (expanded in later milestones).
 */
class DownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("ReelGrab")
            .setContentText("Preparing download…")
            .setOngoing(true)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        startForeground(1001, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        val entryElapsedNs = intent?.getLongExtra(EXTRA_ENTRY_ELAPSED_NS, 0L) ?: 0L
        ReelLog.stage("service", "cold_start_to_service", ReelLog.elapsedMsSince(entryElapsedNs))
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        ReelLog.warn("service", "dataSync timeout reached startId=$startId fgsType=$fgsType")
        stopSelf(startId)
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.channel_downloads_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = getString(R.string.channel_downloads_desc)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "reel_downloads"
        private const val ACTION_ENQUEUE = "com.reelgrab.app.action.ENQUEUE"
        const val EXTRA_RAW_TEXT = "raw_text"
        const val EXTRA_ENTRY_ELAPSED_NS = "entry_elapsed_ns"

        fun createEnqueueIntent(
            context: Context,
            rawText: String,
            entryElapsedNs: Long,
        ): Intent {
            return Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_RAW_TEXT, rawText)
                putExtra(EXTRA_ENTRY_ELAPSED_NS, entryElapsedNs)
            }
        }
    }
}
