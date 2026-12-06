package com.reelgrab.app.download

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.reelgrab.app.ReelGrabApp
import com.reelgrab.app.notify.DownloadNotifier
import com.reelgrab.app.util.ReelLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground download service (foregroundServiceType="dataSync") limiting concurrent downloads
 * to 2 jobs, handling Android 15+ dataSync timeouts, and stopping as soon as the queue empties.
 */
class DownloadService : Service() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        ReelLog.error("service", "Uncaught coroutine failure", throwable)
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val concurrencySemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private val activeJobs = ConcurrentHashMap<String, ActiveJobState>()
    private val jobSeq = AtomicInteger(1)

    @Volatile
    private var latestStartId: Int = 0

    private val container by lazy(LazyThreadSafetyMode.NONE) {
        (application as ReelGrabApp).container
    }

    private data class ActiveJobState(
        val jobId: String,
        val rawText: String,
        val resultNotifId: Int,
        val coroutineJob: Job,
    )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId

        val notifier = container.notifier
        notifier.ensureChannel()

        // Always promote immediately before inspecting payload/starting IO work
        val initialNotification = notifier.buildForegroundNotification(
            title = "ReelGrab",
            text = "Preparing download…",
            indeterminate = true,
            cancelJobId = null,
        )
        startForeground(
            DownloadNotifier.FOREGROUND_NOTIFICATION_ID,
            initialNotification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        if (intent == null) {
            stopWhenIdle()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_CANCEL_JOB) {
            val cancelId = intent.getStringExtra(EXTRA_JOB_ID)
            if (cancelId != null) {
                activeJobs[cancelId]?.coroutineJob?.cancel(
                    CancellationException("Cancelled from notification")
                )
            }
            stopWhenIdle()
            return START_NOT_STICKY
        }

        val rawText = intent.getStringExtra(EXTRA_RAW_TEXT)
        if (rawText.isNullOrBlank()) {
            stopWhenIdle()
            return START_NOT_STICKY
        }

        val entryElapsedNs = intent.getLongExtra(EXTRA_ENTRY_ELAPSED_NS, 0L)
        val forceRedownload = intent.getBooleanExtra(EXTRA_FORCE_REDOWNLOAD, false)

        val jobId = "j${jobSeq.getAndIncrement()}"
        if (entryElapsedNs > 0L) {
            ReelLog.stage(jobId, "cold_start_to_service", ReelLog.elapsedMsSince(entryElapsedNs))
        }
        val resultNotifId = notifier.nextNotificationId()

        val launchedJob = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                concurrencySemaphore.withPermit {
                    val runner = container.createJobRunner()
                    runner.execute(
                        jobId = jobId,
                        rawInput = rawText,
                        entryElapsedNs = entryElapsedNs,
                        forceRedownload = forceRedownload,
                        resultNotificationId = resultNotifId,
                    ) { update ->
                        val activeCount = activeJobs.size
                        val title = if (activeCount > 1) {
                            "${update.title} ($activeCount active)"
                        } else {
                            update.title
                        }
                        notifier.updateForegroundProgress(
                            title = title,
                            text = update.text,
                            progressPercent = update.percent,
                            indeterminate = update.indeterminate,
                            cancelJobId = jobId,
                        )
                    }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                ReelLog.error(jobId, "Unexpected failure in service job", t)
                notifier.notifyError(
                    notificationId = resultNotifId,
                    title = "Download failed",
                    reason = t.message ?: "Unexpected error.",
                    retryRawInput = rawText,
                )
            } finally {
                activeJobs.remove(jobId)
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    stopWhenIdle()
                }
            }
        }

        activeJobs[jobId] = ActiveJobState(
            jobId = jobId,
            rawText = rawText,
            resultNotifId = resultNotifId,
            coroutineJob = launchedJob,
        )
        launchedJob.start()

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        ReelLog.warn("service", "dataSync timeout reached startId=$startId fgsType=$fgsType")
        val interrupted = activeJobs.values.toList()
        for (state in interrupted) {
            state.coroutineJob.cancel(CancellationException("Android dataSync time limit reached"))
            container.notifier.notifyError(
                notificationId = state.resultNotifId,
                title = "Download paused",
                reason = "System background dataSync limit reached. Tap Retry to resume.",
                retryRawInput = state.rawText,
            )
        }
        activeJobs.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun stopWhenIdle() {
        if (activeJobs.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(latestStartId)
        }
    }

    companion object {
        private const val MAX_CONCURRENT_DOWNLOADS = 2
        private const val ACTION_ENQUEUE = "com.reelgrab.app.action.ENQUEUE"
        private const val ACTION_CANCEL_JOB = "com.reelgrab.app.action.CANCEL_JOB"

        const val EXTRA_RAW_TEXT = "raw_text"
        const val EXTRA_ENTRY_ELAPSED_NS = "entry_elapsed_ns"
        const val EXTRA_FORCE_REDOWNLOAD = "force_redownload"
        const val EXTRA_JOB_ID = "job_id"

        fun createEnqueueIntent(
            context: Context,
            rawText: String,
            entryElapsedNs: Long,
            forceRedownload: Boolean = false,
        ): Intent {
            return Intent(context, DownloadService::class.java).apply {
                action = ACTION_ENQUEUE
                putExtra(EXTRA_RAW_TEXT, rawText)
                putExtra(EXTRA_ENTRY_ELAPSED_NS, entryElapsedNs)
                putExtra(EXTRA_FORCE_REDOWNLOAD, forceRedownload)
            }
        }

        fun createCancelIntent(context: Context, jobId: String): Intent {
            return Intent(context, DownloadService::class.java).apply {
                action = ACTION_CANCEL_JOB
                putExtra(EXTRA_JOB_ID, jobId)
            }
        }
    }
}
