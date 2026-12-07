package com.reelgrab.app.download

import android.os.SystemClock
import com.reelgrab.app.di.AppContainer
import com.reelgrab.app.notify.DownloadNotifier
import com.reelgrab.app.parse.InvalidUrlReason
import com.reelgrab.app.parse.MediaOutputFormat
import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.parse.MediaUrlParser
import com.reelgrab.app.parse.ParseResult
import com.reelgrab.app.resolve.ExtractRequest
import com.reelgrab.app.resolve.MediaResolveOutcome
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
 * parse -> (share redirect) -> deduplicate -> resolve -> download -> (DASH mux or GIF transcode) -> MediaStore save.
 */
class DownloadJobRunner(
    private val container: AppContainer,
    private val notifier: DownloadNotifier,
) {
    private data class PreparedMedia(
        val file: File,
        val outputFormat: MediaOutputFormat,
    )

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
        var activePlatform: MediaPlatform? = null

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
                (nowMs - lastProgressEmitMs >= PROGRESS_THROTTLE_MS &&
                    (indeterminate || pct != lastPercent || pct == 100))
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

            // Stage 1: Parse & sanitise URL (plus follow share redirects if needed)
            val parseStartNs = SystemClock.elapsedRealtimeNanos()
            val canonical = when (val initial = MediaUrlParser.parse(rawInput)) {
                is ParseResult.Canonical -> initial
                is ParseResult.ShareLink -> {
                    activePlatform = initial.platform
                    emitThrottledProgress(
                        title = "Resolving share link…",
                        text = "Following ${initial.platform.displayName} redirect",
                        percent = null,
                        indeterminate = true,
                        force = true,
                    )
                    when (val redirected = container.shareLinkResolver.resolve(initial.shareUrl)) {
                        is ParseResult.Canonical -> redirected
                        is ParseResult.ShareLink -> {
                            notifier.notifyError(
                                notificationId = resultNotificationId,
                                title = "Invalid link",
                                reason = "Share link did not point to a supported video or GIF.",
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
            activePlatform = canonical.platform
            ReelLog.stage(
                jobId = jobId,
                stage = "parse",
                elapsedMs = elapsedSinceNs(parseStartNs),
                detail = "platform=${canonical.platform.name} id=${canonical.mediaId} preferGif=${canonical.preferGif}",
            )

            // Stage 2: Deduplicate unless user explicitly clicked "Re-download"
            if (!forceRedownload) {
                val existing = findExistingForCanonical(canonical)
                if (existing != null) {
                    val (existingUri, existingFormat) = existing
                    ReelLog.info(jobId, "Deduplicated ${canonical.platform.name} id=${canonical.mediaId} (${existingFormat.extension})")
                    notifier.notifyAlreadyDownloaded(
                        notificationId = resultNotificationId,
                        mediaLabel = "${canonical.platform.displayName} ${canonical.mediaId}",
                        existingUri = existingUri,
                        rawInput = rawInput,
                        outputFormat = existingFormat,
                    )
                    return
                }
            }

            // Stage 3: Resolve media URL(s)
            emitThrottledProgress(
                title = "Downloading ${canonical.platform.displayName}…",
                text = "Finding highest quality stream (${canonical.mediaId})",
                percent = null,
                indeterminate = true,
                force = true,
            )
            val resolveStartNs = SystemClock.elapsedRealtimeNanos()
            val resolvedOutcome = container.mediaResolver.resolve(
                ExtractRequest(
                    platform = canonical.platform,
                    mediaId = canonical.mediaId,
                    canonicalUrl = canonical.canonicalUrl,
                    preferGif = canonical.preferGif,
                    extraHint = canonical.extraHint,
                )
            )
            val resolveElapsedMs = elapsedSinceNs(resolveStartNs)

            val media = when (resolvedOutcome) {
                is MediaResolveOutcome.Success -> {
                    ReelLog.stage(
                        jobId = jobId,
                        stage = "resolve",
                        elapsedMs = resolveElapsedMs,
                        detail = "extractor=${resolvedOutcome.extractorUsed} mode=${mediaMode(resolvedOutcome.media)} " +
                            "format=${resolvedOutcome.media.outputFormat.extension} " +
                            "res=${resolvedOutcome.media.width}x${resolvedOutcome.media.height}",
                    )
                    resolvedOutcome.media
                }
                is MediaResolveOutcome.Failure -> {
                    ReelLog.stage(
                        jobId = jobId,
                        stage = "resolve_failed",
                        elapsedMs = resolveElapsedMs,
                        detail = resolvedOutcome.attemptSummaries.joinToString("; "),
                    )
                    notifyResolveFailure(resultNotificationId, canonical.platform, resolvedOutcome.reason, rawInput)
                    return
                }
            }

            // Stage 4: Download (+ optional DASH mux or MP4-to-GIF transcode)
            val prepared = prepareMedia(
                jobId = jobId,
                canonical = canonical,
                media = media,
                jobTempDir = jobTempDir,
                emitProgress = ::emitThrottledProgress,
            )

            // Stage 5: Save into MediaStore Downloads
            emitThrottledProgress(
                title = if (prepared.outputFormat == MediaOutputFormat.GIF) "Saving GIF…" else "Saving video…",
                text = "Writing to Downloads",
                percent = 100,
                indeterminate = false,
                force = true,
            )
            val saveStartNs = SystemClock.elapsedRealtimeNanos()
            val saved = container.mediaStoreSaver.saveToDownloads(
                sourceFile = prepared.file,
                prefix = canonical.platform.filePrefix,
                mediaId = canonical.mediaId,
                outputFormat = prepared.outputFormat,
            )
            container.historyStore.recordSuccess(
                platform = canonical.platform,
                mediaId = canonical.mediaId,
                outputFormat = prepared.outputFormat,
                uri = saved.uri,
            )
            ReelLog.stage(
                jobId = jobId,
                stage = "save",
                elapsedMs = elapsedSinceNs(saveStartNs),
                detail = "file=${saved.displayName} bytes=${saved.sizeBytes} mime=${prepared.outputFormat.mimeType}",
            )
            ReelLog.stage(jobId, "total", elapsedSinceNs(jobStartNs), "file=${saved.displayName}")

            val resLabel = if (media.width > 0 && media.height > 0) "${media.width}x${media.height}" else null
            notifier.notifySuccess(
                notificationId = resultNotificationId,
                displayName = saved.displayName,
                mediaUri = saved.uri,
                outputFormat = saved.outputFormat,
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
            val platformLabel = activePlatform?.displayName ?: "host"
            notifier.notifyError(
                resultNotificationId,
                "Rate limited by $platformLabel",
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

    private suspend fun findExistingForCanonical(
        canonical: ParseResult.Canonical,
    ): Pair<android.net.Uri, MediaOutputFormat>? {
        if (canonical.preferGif || canonical.platform == MediaPlatform.GIF) {
            val gifUri = container.historyStore.findExistingCompletedUri(
                canonical.platform,
                canonical.mediaId,
                MediaOutputFormat.GIF,
            ) ?: return null
            return gifUri to MediaOutputFormat.GIF
        }
        if (canonical.platform == MediaPlatform.TWITTER || canonical.platform == MediaPlatform.REDDIT) {
            val found = container.historyStore.findAnyExistingCompleted(canonical.platform, canonical.mediaId)
                ?: return null
            return found.uri to found.outputFormat
        }
        val mp4Uri = container.historyStore.findExistingCompletedUri(
            canonical.platform,
            canonical.mediaId,
            MediaOutputFormat.MP4,
        ) ?: return null
        return mp4Uri to MediaOutputFormat.MP4
    }

    private suspend fun prepareMedia(
        jobId: String,
        canonical: ParseResult.Canonical,
        media: ResolvedMedia,
        jobTempDir: File,
        emitProgress: (String, String, Int?, Boolean, Boolean) -> Unit,
    ): PreparedMedia {
        return when (media) {
            is ResolvedMedia.Progressive -> {
                downloadProgressiveMedia(jobId, canonical, media, jobTempDir, emitProgress)
            }
            is ResolvedMedia.DashMux -> {
                try {
                    downloadAndMuxDash(jobId, canonical, media, jobTempDir, emitProgress)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    val fallback = media.fallbackProgressive ?: throw e
                    ReelLog.warn(jobId, "DASH download/mux failed, falling back to progressive stream", e)
                    downloadProgressiveMedia(jobId, canonical, fallback, jobTempDir, emitProgress)
                }
            }
            is ResolvedMedia.Mp4ToGif -> {
                val dlTitle = "Downloading ${canonical.platform.displayName} GIF…"
                val srcMp4 = File(jobTempDir, "gif_src_${canonical.mediaId}.mp4")
                downloadSingleFile(
                    url = media.videoUrl,
                    headers = media.headers,
                    destFile = srcMp4,
                    title = dlTitle,
                    jobId = jobId,
                    emitProgress = emitProgress,
                )

                val outGif = File(jobTempDir, "encoded_${canonical.mediaId}.gif")
                val encodeStartNs = SystemClock.elapsedRealtimeNanos()
                return try {
                    emitProgress("Converting to GIF…", "Encoding ${canonical.mediaId}.gif", 0, false, true)
                    GifTranscoder.transcodeMp4ToGif(srcMp4, outGif) { pct ->
                        emitProgress("Converting to GIF…", "Encoding GIF ($pct%)", pct, false, false)
                    }
                    ReelLog.stage(
                        jobId = jobId,
                        stage = "gif_transcode",
                        elapsedMs = elapsedSinceNs(encodeStartNs),
                        detail = "bytes=${outGif.length()}",
                    )
                    PreparedMedia(outGif, MediaOutputFormat.GIF)
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    val fallback = media.fallbackMp4
                    if (srcMp4.length() > 0L) {
                        ReelLog.warn(jobId, "GIF transcode failed, keeping downloaded MP4", e)
                        PreparedMedia(srcMp4, MediaOutputFormat.MP4)
                    } else if (fallback != null) {
                        ReelLog.warn(jobId, "GIF transcode failed, falling back to MP4", e)
                        downloadProgressiveMedia(jobId, canonical, fallback, jobTempDir, emitProgress)
                    } else {
                        throw e
                    }
                }
            }
        }
    }

    private suspend fun downloadProgressiveMedia(
        jobId: String,
        canonical: ParseResult.Canonical,
        media: ResolvedMedia.Progressive,
        jobTempDir: File,
        emitProgress: (String, String, Int?, Boolean, Boolean) -> Unit,
    ): PreparedMedia {
        val ext = media.outputFormat.extension
        val destFile = File(jobTempDir, "raw_${canonical.mediaId}.$ext")
        val title = if (media.outputFormat == MediaOutputFormat.GIF) {
            "Downloading GIF…"
        } else {
            "Downloading ${canonical.platform.displayName}…"
        }
        downloadSingleFile(
            url = media.url,
            headers = media.headers,
            destFile = destFile,
            title = title,
            jobId = jobId,
            emitProgress = emitProgress,
        )
        return PreparedMedia(destFile, media.outputFormat)
    }

    private suspend fun downloadSingleFile(
        url: String,
        headers: Map<String, String>,
        destFile: File,
        title: String,
        jobId: String,
        emitProgress: (String, String, Int?, Boolean, Boolean) -> Unit,
    ) {
        val dlStartNs = SystemClock.elapsedRealtimeNanos()
        val result = container.chunkDownloader.download(
            url = url,
            headers = headers,
            destFile = destFile,
        ) { downloaded, total ->
            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else null
            emitProgress(
                title,
                formatProgressText(downloaded, total),
                pct,
                total <= 0L,
                false,
            )
        }
        ReelLog.stage(
            jobId = jobId,
            stage = "download",
            elapsedMs = elapsedSinceNs(dlStartNs),
            detail = "bytes=${result.bytesWritten} chunks=${result.chunkCount}",
        )
    }

    private suspend fun downloadAndMuxDash(
        jobId: String,
        canonical: ParseResult.Canonical,
        media: ResolvedMedia.DashMux,
        jobTempDir: File,
        emitProgress: (String, String, Int?, Boolean, Boolean) -> Unit,
    ): PreparedMedia {
        val dlStartNs = SystemClock.elapsedRealtimeNanos()
        val videoFile = File(jobTempDir, "video_part.mp4")
        val audioFile = File(jobTempDir, "audio_part.m4a")
        val vDl = AtomicLong(0L)
        val aDl = AtomicLong(0L)
        val vTot = AtomicLong(0L)
        val aTot = AtomicLong(0L)

        fun updateCombinedProgress() {
            val downloaded = vDl.get() + aDl.get()
            val total = if (vTot.get() > 0L && aTot.get() > 0L) vTot.get() + aTot.get() else -1L
            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else null
            emitProgress(
                "Downloading ${canonical.platform.displayName}…",
                formatProgressText(downloaded, total),
                pct,
                total <= 0L,
                false,
            )
        }

        coroutineScope {
            val videoJob = async {
                container.chunkDownloader.download(media.videoUrl, media.headers, videoFile) { d, t ->
                    vDl.set(d)
                    if (t > 0L) vTot.set(t)
                    updateCombinedProgress()
                }
            }
            val audioJob = async {
                container.chunkDownloader.download(media.audioUrl, media.headers, audioFile) { d, t ->
                    aDl.set(d)
                    if (t > 0L) aTot.set(t)
                    updateCombinedProgress()
                }
            }
            videoJob.await()
            audioJob.await()
        }
        ReelLog.stage(
            jobId = jobId,
            stage = "download",
            elapsedMs = elapsedSinceNs(dlStartNs),
            detail = "dash_video=${videoFile.length()} dash_audio=${audioFile.length()}",
        )

        emitProgress("Merging audio & video…", "Lossless stream mux", null, true, true)
        val muxStartNs = SystemClock.elapsedRealtimeNanos()
        val muxedFile = File(jobTempDir, "muxed_${canonical.mediaId}.mp4")
        MediaMuxerHelper.mux(videoFile, audioFile, muxedFile)
        ReelLog.stage(
            jobId = jobId,
            stage = "mux",
            elapsedMs = elapsedSinceNs(muxStartNs),
            detail = "bytes=${muxedFile.length()}",
        )
        return PreparedMedia(muxedFile, MediaOutputFormat.MP4)
    }

    private fun mediaMode(media: ResolvedMedia): String = media.modeLabel

    private fun notifyParseError(notificationId: Int, invalid: ParseResult.Invalid) {
        val title = when (invalid.reason) {
            InvalidUrlReason.UNSUPPORTED_HOST -> "Unsupported link"
            InvalidUrlReason.UNSUPPORTED_PATH -> "Unsupported media URL"
            InvalidUrlReason.EMPTY_INPUT,
            InvalidUrlReason.NO_URL_FOUND,
            InvalidUrlReason.INVALID_MEDIA_ID,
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
        platform: MediaPlatform,
        failure: ResolveFailure,
        rawInput: String,
    ) {
        val cookieHint = if (platform == MediaPlatform.INSTAGRAM || platform == MediaPlatform.TWITTER || platform == MediaPlatform.REDDIT) {
            " (If private or gated, add your session cookie in cookies.txt.)"
        } else {
            ""
        }
        val (title, detail, allowRetry) = when (failure) {
            is ResolveFailure.DeletedOrPrivate -> Triple(
                "${platform.displayName} media unavailable",
                "${failure.detail}$cookieHint",
                true,
            )
            is ResolveFailure.RateLimited -> Triple(
                "Rate limited by ${platform.displayName}",
                failure.detail,
                true,
            )
            is ResolveFailure.NetworkOffline -> Triple(
                "No internet connection",
                failure.detail,
                true,
            )
            is ResolveFailure.NoVideoFound -> Triple(
                "No downloadable media found",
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
        private const val PROGRESS_THROTTLE_MS = 350L
    }
}
