package com.reelgrab.app.notify

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.reelgrab.app.R
import com.reelgrab.app.download.DownloadService
import com.reelgrab.app.parse.MediaOutputFormat
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages the single notification channel and renders progress, completion,
 * duplicate, and actionable error notifications. Works safely even when
 * POST_NOTIFICATIONS has not been granted.
 */
class DownloadNotifier(private val context: Context) {
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val nextId = AtomicInteger(2000)

    fun ensureChannel() {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.channel_downloads_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.channel_downloads_desc)
        }
        manager.createNotificationChannel(channel)
    }

    fun nextNotificationId(): Int = nextId.getAndIncrement()

    fun buildForegroundNotification(
        title: String,
        text: String,
        progressPercent: Int? = null,
        indeterminate: Boolean = true,
        cancelJobId: String? = null,
    ): Notification {
        ensureChannel()
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)

        if (indeterminate) {
            builder.setProgress(0, 0, true)
        } else if (progressPercent != null) {
            builder.setProgress(100, progressPercent.coerceIn(0, 100), false)
        }

        if (cancelJobId != null) {
            val cancelIntent = DownloadService.createCancelIntent(context, cancelJobId)
            val cancelPi = PendingIntent.getService(
                context,
                cancelJobId.hashCode(),
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(null, "Cancel", cancelPi).build()
            )
        }
        return builder.build()
    }

    fun updateForegroundProgress(
        title: String,
        text: String,
        progressPercent: Int?,
        indeterminate: Boolean,
        cancelJobId: String?,
    ) {
        val notification = buildForegroundNotification(
            title = title,
            text = text,
            progressPercent = progressPercent,
            indeterminate = indeterminate,
            cancelJobId = cancelJobId,
        )
        postSafely(FOREGROUND_NOTIFICATION_ID, notification)
    }

    fun notifySuccess(
        notificationId: Int,
        displayName: String,
        mediaUri: Uri,
        outputFormat: MediaOutputFormat = MediaOutputFormat.MP4,
        resolutionLabel: String? = null,
    ) {
        ensureChannel()
        val openPendingIntent = buildOpenMediaPendingIntent(notificationId, mediaUri, outputFormat.mimeType)
        val detail = if (!resolutionLabel.isNullOrBlank()) {
            "Saved $displayName ($resolutionLabel)"
        } else {
            "Saved $displayName"
        }

        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Saved to Downloads")
            .setContentText(detail)
            .setStyle(Notification.BigTextStyle().bigText(detail))
            .setContentIntent(openPendingIntent)
            .setAutoCancel(true)
            .build()

        postSafely(notificationId, notification)
    }

    fun notifyAlreadyDownloaded(
        notificationId: Int,
        mediaLabel: String,
        existingUri: Uri,
        rawInput: String,
        outputFormat: MediaOutputFormat = MediaOutputFormat.MP4,
    ) {
        ensureChannel()
        val openPi = buildOpenMediaPendingIntent(notificationId, existingUri, outputFormat.mimeType)
        val redownloadPi = buildRetryPendingIntent(
            requestCode = notificationId + 10_000,
            rawInput = rawInput,
            forceRedownload = true,
        )

        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Already downloaded")
            .setContentText("$mediaLabel is already in Downloads. Tap to open.")
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(null, "Re-download", redownloadPi).build()
            )
            .build()

        postSafely(notificationId, notification)
    }

    fun notifyError(
        notificationId: Int,
        title: String,
        reason: String,
        retryRawInput: String?,
    ) {
        ensureChannel()
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(reason)
            .setStyle(Notification.BigTextStyle().bigText(reason))
            .setAutoCancel(true)

        if (!retryRawInput.isNullOrBlank()) {
            val retryPi = buildRetryPendingIntent(
                requestCode = notificationId + 20_000,
                rawInput = retryRawInput,
                forceRedownload = false,
            )
            builder.addAction(
                Notification.Action.Builder(null, "Retry", retryPi).build()
            )
        }

        postSafely(notificationId, builder.build())
    }

    private fun buildOpenMediaPendingIntent(
        requestCode: Int,
        mediaUri: Uri,
        mimeType: String,
    ): PendingIntent {
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(mediaUri, mimeType)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            viewIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildRetryPendingIntent(
        requestCode: Int,
        rawInput: String,
        forceRedownload: Boolean,
    ): PendingIntent {
        val intent = DownloadService.createEnqueueIntent(
            context = context,
            rawText = rawInput,
            entryElapsedNs = 0L,
            forceRedownload = forceRedownload,
        )
        return PendingIntent.getForegroundService(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @SuppressLint("MissingPermission")
    private fun postSafely(id: Int, notification: Notification) {
        if (!canPostNotifications()) return
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // Ignored gracefully when POST_NOTIFICATIONS is denied
        }
    }

    fun canPostNotifications(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    companion object {
        const val CHANNEL_ID = "reel_downloads"
        const val FOREGROUND_NOTIFICATION_ID = 1001
    }
}
