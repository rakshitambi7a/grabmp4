package com.reelgrab.app.download

import android.os.SystemClock
import com.reelgrab.app.di.AppContainer
import com.reelgrab.app.notify.DownloadNotifier
import com.reelgrab.app.parse.InvalidUrlReason
import com.reelgrab.app.parse.ParseResult
import com.reelgrab.app.parse.ReelUrlParser
import com.reelgrab.app.resolve.ReelResolveOutcome
import com.reelgrab.app.resolve.ResolveFailure
import com.reelgrab.app.resolve.ResolvedMedia
import com.reelgrab.app.util.ReelLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.File
import java.util.concurrent.atomic.AtomicLong

data class JobProgressUpdate(
    val title: String,
    val text: String,
    val percent: Int?,
    val indeterminate: Boolean,
)

/**
 * Executes the complete end-to-end download pipeline for one shared input:
 * parse -> (share redirect) -> deduplicate -> resolve -> download -> (DASH mux) -> MediaStore save.
 */
class DownloadJobRunner(
    private val container: AppContainer,
    private val notifier: DownloadNotifier,
) {
    suspend fun execute(
        jobId: String,
        rawInput: String,
        entryElapsedNs: Long,
        forceRedownload: Boolean,
        resultNotificationId: Int,
        onProgressUpdate: (JobProgressUpdate) -> Unit,
    ) {
        val jobStartNs = SystemClock.elapsedRealtimeNanos()
        val jobTempDir = File(container.appContext.cacheDir, "jobs/$jobId").apply { mkdirs() }
        var lastProgressEmitMs = 0L
        var lastPercent = -1

        fun emitThrottledProgress(
            title: String,
            text: String,
            percent: Int?,
            indeterminate: Boolean,
            force: Boolean = false,
        ) {
            val nowMs = SystemClock.elapsedRealtime()
            val pct = percent ?: -1
            if (force ||
                indeterminate ||
                nowMs - lastProgressEmitMs >= PROGRESS_THROTTLE_MS ||
                (pct >= 0 && pct - lastPercent >= 2) ||
                pct == 100
            ) {
                lastProgressEmitMs = nowMs
                if (pct >= 0) lastPercent = pct
                onProgressUpdate(JobProgressUpdate(title, text, percent, indeterminate))
            }
        }

        try {
            if (entryElapsedNs > 0L) {
                ReelLog.stage(jobId, "cold_start_to_worker", ReelLog.elapsedMsSince(entryElapsedNs))
            }

            // Stage 1: Parse & sanitise URL (plus follow /share/... redirects if needed)
            val parseStartNs = SystemClock.elapsedRealtimeNanos()
            val canonical = when (val initial = ReelUrlParser.parse(rawInput)) {
                is ParseResult.Canonical -> initial
                is ParseResult.ShareLink -> {
                    emitThrottledProgress("Resolving share link…", "Following Instagram redirect", null, true, force = true)
                    when (val redirected = container.shareLinkResolver.resolve(initial.shareUrl)) {
                        is ParseResult.Canonical -> redirected
                        is ParseResult.ShareLink -> {
                            notifier.notifyError(
                                notificationId = resultNotificationId,
                                title = "Invalid link",
                                reason = "Share link did not point to an Instagram reel.",
                                retryRawInput = null,
                            )
                            return
                        }
                        is ParseResult.Invalid -> {
                            notifyParseError(resultNotificationId, redirected)
                            return
                        }
                    }
                }
                is ParseResult.Invalid -> {
                    notifyParseError(resultNotificationId, initial)
                    return
                }
            }
            ReelLog.stage(
                jobId,
                "parse",
                elapsedSinceNs(parseStartNs),
                "shortcode=${canonical.shortcode}",
            )

            // Stage 2: Deduplicate unless user explicitly clicked "Re-download"
            if (!forceRedownload) {
                val existingUri = container.historyStore.findExistingCompletedUri(canonical.shortcode)
                if (existingUri != null) {
                    ReelLog.info(jobId, "Deduplicated shortcode=${canonical.shortcode}")
                    notifier.notifyAlreadyDownloaded(
                        notificationId = resultNotificationId,
                        shortcode = canonical.shortcode,
                        existingUri = existingUri,
                        rawInput = rawInput,
                    )
                    return
                }
            }

            // Stage 3: Resolve media URL(s)
            emitThrottledProgress(
                title = "Downloading reel…",
                text = "Finding highest quality stream (${canonical.shortcode})",
                percent = null,
                indeterminate = true,
                force = true,
            )
            val resolveStartNs = SystemClock.elapsedRealtimeNanos()
            val resolvedOutcome = container.reelResolver.resolve(canonical.shortcode, canonical.canonicalUrl)
            val resolveElapsedMs = elapsedSinceNs(resolveStartNs)

            val media = when (resolvedOutcome) {
                is ReelResolveOutcome.Success -> {
                    ReelLog.stage(
                        jobId,
                        "resolve",
                        resolveElapsedMs,
                        "extractor=${resolvedOutcome.extractorUsed} res=${resolvedOutcome.media.width}x${resolvedOutcome.media.height} mode=${resolvedOutcome.media.modeLabel}",
                    )
                    resolvedOutcome.media
                }
                is ReelResolveOutcome.Failure -> {
                    ReelLog.warn(
                        jobId,
                        "resolve failed elapsedMs=$resolveElapsedMs attempts=${resolvedOutcome.attemptSummaries.joinToString(" | ")}",
                    )
                    notifyResolveFailure(resultNotificationId, resolvedOutcome.reason, rawInput)
                    return
                }
            }

            // Stage 4: Download (+ optional DASH lossless mux)
            val finalMp4 = File(jobTempDir, "final_${canonical.shortcode}.mp4")
            val dlStartNs = SystemClock.elapsedRealtimeNanos()

            when (media) {
                is ResolvedMedia.Progressive -> {
                    val dlResult = container.chunkDownloader.download(
                        url = media.url,
                        headers = media.headers,
                        destFile = finalMp4,
                    ) { downloaded, total ->
                        val pct = if (total > 0L) ((downloaded * 100L) / total).toInt() else null
                        val sizeText = formatProgressText(downloaded, total)
                        emitThrottledProgress("Downloading…", sizeText, pct, pct == null)
                    }
                    ReelLog.stage(
                        jobId,
                        "download",
                        elapsedSinceNs(dlStartNs),
                        "bytes=${dlResult.bytesWritten} chunks=${dlResult.chunkCount} mode=progressive",
                    )
                }

                is ResolvedMedia.DashMux -> {
                    val videoPart = File(jobTempDir, "dash_video.mp4")
                    val audioPart = File(jobTempDir, "dash_audio.mp4")
                    val videoBytes = AtomicLong(0L)
                    val audioBytes = AtomicLong(0L)
                    val videoTotal = AtomicLong(0L)
                    val audioTotal = AtomicLong(0L)

                    fun updateCombinedProgress() {
                        val dl = videoBytes.get() + audioBytes.get()
                        val tot = videoTotal.get() + audioTotal.get()
                        val pct = if (tot > 0L && videoTotal.get() > 0L && audioTotal.get() > 0L) {
                            ((dl * 100L) / tot).toInt()
                        } else {
                            null
                        }
                        emitThrottledProgress("Downloading…", formatProgressText(dl, tot), pct, pct == null)
                    }

                    val (vRes, aRes) = coroutineScope {
                        val vJob = async {
                            container.chunkDownloader.download(media.videoUrl, media.headers, videoPart) { d, t ->
                                videoBytes.set(d)
                                if (t > 0L) videoTotal.set(t)
                                updateCombinedProgress()
                            }
                        }
                        val aJob = async {
                            container.chunkDownloader.download(media.audioUrl, media.headers, audioPart) { d, t ->
                                audioBytes.set(d)
                                if (t > 0L) audioTotal.set(t)
                                updateCombinedProgress()
                            }
                        }
                        vJob.await() to aJob.await()
                    }
                    ReelLog.stage(
                        jobId,
                        "download",
                        elapsedSinceNs(dlStartNs),
                        "bytes=${vRes.bytesWritten + aRes.bytesWritten} chunks=${vRes.chunkCount}+${aRes.chunkCount} mode=dash",
                    )

                    emitThrottledProgress("Merging video & audio…", "Lossless MP4 stream copy", null, true, force = true)
                    val muxStartNs = SystemClock.elapsedRealtimeNanos()
                    try {
                        MediaMuxerHelper.mux(videoPart, audioPart, finalMp4)
                        ReelLog.stage(jobId, "mux", elapsedSinceNs(muxStartNs), "bytes=${finalMp4.length()}")
                    } catch (muxErr: MuxException) {
                        val fallback = media.fallbackProgressive
                            ?: throw muxErr
                        ReelLog.warn(
                            jobId,
                            "DASH mux unsupported (${muxErr.message}); falling back to progressive MP4",
                        )
                        videoPart.delete()
                        audioPart.delete()
                        val fbStartNs = SystemClock.elapsedRealtimeNanos()
                        val fbRes = container.chunkDownloader.download(
                            url = fallback.url,
                            headers = fallback.headers,
                            destFile = finalMp4,
                        ) { downloaded, total ->
                            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt() else null
                            emitThrottledProgress("Downloading…", formatProgressText(downloaded, total), pct, pct == null)
                        }
                        ReelLog.stage(
                            jobId,
                            "download_fallback",
                            elapsedSinceNs(fbStartNs),
                            "bytes=${fbRes.bytesWritten} chunks=${fbRes.chunkCount} mode=progressive",
                        )
                    }
                }
            }

            // Stage 5: Save to MediaStore.Downloads
            emitThrottledProgress("Saving to Downloads…", "Writing ${canonical.shortcode}", 100, false, force = true)
            val saveStartNs = SystemClock.elapsedRealtimeNanos()
            val saved = container.mediaStoreSaver.saveToDownloads(finalMp4, canonical.shortcode)
            container.historyStore.recordSuccess(canonical.shortcode, saved.uri)
            ReelLog.stage(
                jobId,
                "save",
                elapsedSinceNs(saveStartNs),
                "file=${saved.displayName} bytes=${saved.sizeBytes}",
            )
            ReelLog.stage(jobId, "total", elapsedSinceNs(jobStartNs), "file=${saved.displayName}")

            val resLabel = if (media.width > 0 && media.height > 0) "${media.width}x${media.height}" else null
            notifier.notifySuccess(
                notificationId = resultNotificationId,
                displayName = saved.displayName,
                mediaUri = saved.uri,
                resolutionLabel = resLabel,
            )
        } catch (c: CancellationException) {
            ReelLog.info(jobId, "Cancelled: ${c.message ?: "user or system cancelled"}")
            throw c
        } catch (e: NetworkOfflineException) {
            ReelLog.warn(jobId, "Network offline during download", e)
            notifier.notifyError(
                resultNotificationId,
                "No internet connection",
                e.message ?: "Check your connection and tap Retry.",
                rawInput,
            )
        } catch (e: RateLimitedException) {
            ReelLog.warn(jobId, "Rate limited during download", e)
            notifier.notifyError(
                resultNotificationId,
                "Rate limited by Instagram",
                e.message ?: "Too many requests. Wait briefly and tap Retry.",
                rawInput,
            )
        } catch (e: NoStorageSpaceException) {
            ReelLog.error(jobId, "Insufficient storage space", e)
            notifier.notifyError(
                resultNotificationId,
                "Not enough storage space",
                e.message ?: "Free up device storage and tap Retry.",
                rawInput,
            )
        } catch (e: MuxException) {
            ReelLog.error(jobId, "DASH mux failure", e)
            notifier.notifyError(
                resultNotificationId,
                "Video merge failed",
                e.message ?: "Unable to combine video and audio streams.",
                rawInput,
            )
        } catch (e: Exception) {
            ReelLog.error(jobId, "Download failed", e)
            notifier.notifyError(
                resultNotificationId,
                "Download failed",
                e.message ?: "An unexpected error occurred.",
                rawInput,
            )
        } finally {
            jobTempDir.deleteRecursively()
        }
    }

    private fun notifyParseError(notificationId: Int, invalid: ParseResult.Invalid) {
        val title = when (invalid.reason) {
            InvalidUrlReason.NOT_INSTAGRAM_HOST -> "Not an Instagram link"
            InvalidUrlReason.UNSUPPORTED_PATH -> "Unsupported Instagram link"
            InvalidUrlReason.EMPTY_INPUT,
            InvalidUrlReason.NO_URL_FOUND,
            InvalidUrlReason.INVALID_SHORTCODE,
            InvalidUrlReason.MALFORMED_URL -> "Invalid link"
        }
        notifier.notifyError(
            notificationId = notificationId,
            title = title,
            reason = invalid.message,
            retryRawInput = null,
        )
    }

    private fun notifyResolveFailure(
        notificationId: Int,
        failure: ResolveFailure,
        rawInput: String,
    ) {
        val (title, detail, allowRetry) = when (failure) {
            is ResolveFailure.DeletedOrPrivate -> Triple(
                "Reel unavailable",
                "${failure.detail} (If private, add your session cookie in cookies.txt.)",
                true,
            )
            is ResolveFailure.RateLimited -> Triple(
                "Rate limited by Instagram",
                failure.detail,
                true,
            )
            is ResolveFailure.NetworkOffline -> Triple(
                "No internet connection",
                failure.detail,
                true,
            )
            is ResolveFailure.NoVideoFound -> Triple(
                "No video in post",
                failure.detail,
                false,
            )
            is ResolveFailure.ExtractorError -> Triple(
                "Extraction failed",
                "All extractors failed: ${failure.detail}",
                true,
            )
        }
        notifier.notifyError(
            notificationId = notificationId,
            title = title,
            reason = detail,
            retryRawInput = if (allowRetry) rawInput else null,
        )
    }

    private fun formatProgressText(downloaded: Long, total: Long): String {
        val dlMb = downloaded / (1024.0 * 1024.0)
        return if (total > 0L) {
            val totMb = total / (1024.0 * 1024.0)
            String.format(java.util.Locale.US, "%.1f / %.1f MB", dlMb, totMb)
        } else {
            String.format(java.util.Locale.US, "%.1f MB downloaded", dlMb)
        }
    }

    private fun elapsedSinceNs(startNs: Long): Long =
        (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L

    companion object {
        private const val PROGRESS_THROTTLE_MS = 200L
    }
}
