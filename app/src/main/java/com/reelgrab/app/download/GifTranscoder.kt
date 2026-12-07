package com.reelgrab.app.download

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Converts short MP4 loops (such as Twitter `animated_gif` or Reddit `is_gif` clips)
 * into animated `.gif` files.
 *
 * Decoder cascade:
 * 1. In-process [MediaExtractor] + [MediaCodec] (`YUV_420_888`)
 * 2. Patched-`ctts` copy + [MediaExtractor] + [MediaCodec]
 * 3. Direct pure-Kotlin [Mp4ParserFallback] (`avcC`/sample table reader) + [MediaCodec]
 * 4. Framework [MediaMetadataRetriever] via `FileDescriptor`
 */
object GifTranscoder {
    private const val MAX_DIMENSION_PX = 480
    private const val TARGET_FPS = 12
    private const val MAX_DURATION_MS = 15_000L
    private const val MAX_FRAMES = 180
    private const val CODEC_TIMEOUT_US = 10_000L

    private fun interface CodecInputFeeder {
        /** Returns true when EOS was reached or fed, false if sample was written cleanly. */
        fun feedNext(inputBuffer: ByteBuffer): SampleFeedResult
    }

    private data class SampleFeedResult(
        val bytesWritten: Int,
        val ptsUs: Long,
        val flags: Int,
        val isEos: Boolean,
    )

    suspend fun transcodeMp4ToGif(
        inputMp4: File,
        outputGif: File,
        onProgress: (percent: Int) -> Unit = {},
    ): Unit = withContext(Dispatchers.IO) {
        val errors = mutableListOf<String>()

        // 1. Standard MediaExtractor + MediaCodec (prefer default hardware/platform, then software-only)
        try {
            if (transcodeWithMediaExtractor(inputMp4, outputGif, preferSoftware = false, onProgress) > 0) return@withContext
            errors += "extractor=0_frames"
        } catch (t: Throwable) {
            outputGif.delete()
            errors += "extractor=${t.javaClass.simpleName}:${t.message}"
        }

        try {
            if (transcodeWithMediaExtractor(inputMp4, outputGif, preferSoftware = true, onProgress) > 0) return@withContext
            errors += "extractor_sw=0_frames"
        } catch (t: Throwable) {
            outputGif.delete()
            errors += "extractor_sw=${t.javaClass.simpleName}:${t.message}"
        }

        // 2. Retry after clearing malformed FullBox.flags on `ctts` (Twitter `Twitter-vork` MP4 quirk)
        val patchedTemp = File(inputMp4.parentFile, "${inputMp4.nameWithoutExtension}_ctts_fixed.mp4")
        try {
            if (Mp4ParserFallback.patchCttsFlagsIfNeeded(inputMp4, patchedTemp)) {
                try {
                    if (transcodeWithMediaExtractor(patchedTemp, outputGif, preferSoftware = false, onProgress) > 0) return@withContext
                } catch (t: Throwable) {
                    outputGif.delete()
                    errors += "patched_hw=${t.javaClass.simpleName}:${t.message}"
                }
                if (transcodeWithMediaExtractor(patchedTemp, outputGif, preferSoftware = true, onProgress) > 0) return@withContext
                errors += "patched=0_frames"
            }
        } catch (t: Throwable) {
            outputGif.delete()
            errors += "patched=${t.javaClass.simpleName}:${t.message}"
        } finally {
            patchedTemp.delete()
        }

        // 3. Direct pure-Kotlin ISO-BMFF sample feeder + MediaCodec (completely bypasses MPEG4Extractor)
        try {
            if (transcodeWithRawMp4Parser(inputMp4, outputGif, preferSoftware = true, onProgress) > 0) return@withContext
            errors += "raw_avc=0_frames"
        } catch (t: Throwable) {
            outputGif.delete()
            errors += "raw_avc=${t.javaClass.simpleName}:${t.message}"
        }

        // 4. MediaMetadataRetriever fallback
        try {
            if (transcodeWithRetriever(inputMp4, outputGif, onProgress) > 0) return@withContext
            errors += "retriever=0_frames"
        } catch (t: Throwable) {
            outputGif.delete()
            errors += "retriever=${t.javaClass.simpleName}:${t.message}"
        }

        throw IllegalStateException(
            "Unable to decode video frames from ${inputMp4.name} (${errors.joinToString("; ")})"
        )
    }

    private suspend fun transcodeWithMediaExtractor(
        inputMp4: File,
        outputGif: File,
        preferSoftware: Boolean,
        onProgress: (percent: Int) -> Unit,
    ): Int {
        val extractor = MediaExtractor()
        try {
            FileInputStream(inputMp4).use { fis ->
                extractor.setDataSource(fis.fd)

                var trackIndex = -1
                var trackFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME)
                    if (mime != null && mime.startsWith("video/")) {
                        trackIndex = i
                        trackFormat = fmt
                        break
                    }
                }
                if (trackIndex < 0 || trackFormat == null) {
                    throw IllegalStateException("No video track found in ${inputMp4.name}")
                }

                extractor.selectTrack(trackIndex)
                val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
                val rotation = if (trackFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                    trackFormat.getInteger(MediaFormat.KEY_ROTATION)
                } else {
                    0
                }
                val durationUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                    trackFormat.getLong(MediaFormat.KEY_DURATION).coerceIn(100_000L, MAX_DURATION_MS * 1000L)
                } else {
                    MAX_DURATION_MS * 1000L
                }
                val rawWidth = trackFormat.getInteger(MediaFormat.KEY_WIDTH)
                val rawHeight = trackFormat.getInteger(MediaFormat.KEY_HEIGHT)

                trackFormat.setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )

                val codec = createDecoder(mime, preferSoftware).also {
                    it.configure(trackFormat, null, null, 0)
                    it.start()
                }

                return runMediaCodecToGifLoop(
                    codec = codec,
                    srcWidth = rawWidth,
                    srcHeight = rawHeight,
                    rotation = rotation,
                    durationUs = durationUs,
                    outputGif = outputGif,
                    onProgress = onProgress,
                ) { inputBuffer ->
                    val size = extractor.readSampleData(inputBuffer, 0)
                    if (size < 0) {
                        SampleFeedResult(0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM, true)
                    } else {
                        val pts = extractor.sampleTime.coerceAtLeast(0L)
                        val flags = extractor.sampleFlags
                        extractor.advance()
                        SampleFeedResult(size, pts, flags, false)
                    }
                }
            }
        } finally {
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun transcodeWithRawMp4Parser(
        inputMp4: File,
        outputGif: File,
        preferSoftware: Boolean,
        onProgress: (percent: Int) -> Unit,
    ): Int {
        val track = Mp4ParserFallback.extractAvcTrack(inputMp4)
            ?: throw IllegalStateException("No parseable AVC video track in ${inputMp4.name}")

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, track.width, track.height).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(track.csdAnnexB))
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, track.samples.maxOfOrNull { it.size + 64 } ?: 262_144)
        }

        val codec = createDecoder(MediaFormat.MIMETYPE_VIDEO_AVC, preferSoftware).also {
            it.configure(format, null, null, 0)
            it.start()
        }

        return RandomAccessFile(inputMp4, "r").use { raf ->
            var sampleCursor = 0
            runMediaCodecToGifLoop(
                codec = codec,
                srcWidth = track.width,
                srcHeight = track.height,
                rotation = track.rotation,
                durationUs = track.durationUs.coerceIn(100_000L, MAX_DURATION_MS * 1000L),
                outputGif = outputGif,
                onProgress = onProgress,
            ) { inputBuffer ->
                if (sampleCursor >= track.samples.size) {
                    SampleFeedResult(0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM, true)
                } else {
                    val sample = track.samples[sampleCursor++]
                    val raw = ByteArray(sample.size)
                    raf.seek(sample.fileOffset)
                    raf.readFully(raw)
                    val annexB = Mp4ParserFallback.convertAvccSampleToAnnexB(raw, track.nalLengthSize)
                    inputBuffer.clear()
                    inputBuffer.put(annexB)
                    val flags = if (sample.isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    SampleFeedResult(annexB.size, sample.ptsUs, flags, false)
                }
            }
        }
    }

    private fun createDecoder(mime: String, preferSoftware: Boolean): MediaCodec {
        if (preferSoftware) {
            val infos = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            val swCodec = infos.firstOrNull { info ->
                !info.isEncoder && info.isSoftwareOnly &&
                    info.name.startsWith("c2.android.", ignoreCase = true) &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            } ?: infos.firstOrNull { info ->
                !info.isEncoder && info.isSoftwareOnly &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            if (swCodec != null) {
                return MediaCodec.createByCodecName(swCodec.name)
            }
        }
        return MediaCodec.createDecoderByType(mime)
    }

    private suspend fun runMediaCodecToGifLoop(
        codec: MediaCodec,
        srcWidth: Int,
        srcHeight: Int,
        rotation: Int,
        durationUs: Long,
        outputGif: File,
        onProgress: (percent: Int) -> Unit,
        feeder: CodecInputFeeder,
    ): Int {
        val orientedWidth = if (rotation == 90 || rotation == 270) srcHeight else srcWidth
        val orientedHeight = if (rotation == 90 || rotation == 270) srcWidth else srcHeight
        val (targetWidth, targetHeight) = computeScaledDimensions(orientedWidth, orientedHeight)

        val frameStepMs = (1000L / TARGET_FPS).coerceAtLeast(40L)
        val stepUs = frameStepMs * 1000L
        val maxPtsUs = MAX_DURATION_MS * 1000L

        val bufferInfo = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        var encodedFrames = 0
        var firstPtsUs = Long.MIN_VALUE
        var nextCaptureUs = Long.MIN_VALUE
        val argbBuffer = IntArray(targetWidth * targetHeight)
        var tryAgainLoops = 0

        try {
            BufferedOutputStream(FileOutputStream(outputGif), 64 * 1024).use { bos ->
                val encoder = AnimatedGifEncoder(bos, loopCount = 0)
                while (!outputDone && encodedFrames < MAX_FRAMES) {
                    currentCoroutineContext().ensureActive()

                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val fed = feeder.feedNext(inBuf)
                                if (fed.isEos) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, fed.bytesWritten, fed.ptsUs, fed.flags)
                                }
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                    when {
                        outIdx >= 0 -> {
                            tryAgainLoops = 0
                            val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            if (bufferInfo.size > 0) {
                                val ptsUs = bufferInfo.presentationTimeUs
                                if (firstPtsUs == Long.MIN_VALUE) {
                                    firstPtsUs = ptsUs
                                    nextCaptureUs = ptsUs
                                }
                                if (ptsUs - firstPtsUs > maxPtsUs) {
                                    outputDone = true
                                } else if (ptsUs >= nextCaptureUs) {
                                    val image = codec.getOutputImage(outIdx)
                                    if (image != null) {
                                        try {
                                            yuvImageToScaledArgb(
                                                planes = image.planes,
                                                cropRect = image.cropRect,
                                                imageWidth = image.width,
                                                imageHeight = image.height,
                                                rotation = rotation,
                                                targetWidth = targetWidth,
                                                targetHeight = targetHeight,
                                                outArgb = argbBuffer,
                                            )
                                            encoder.addFrame(argbBuffer, targetWidth, targetHeight, frameStepMs.toInt())
                                            encodedFrames++
                                            val pct = (((ptsUs - firstPtsUs) * 100L) / durationUs.coerceAtLeast(1L))
                                                .toInt()
                                                .coerceIn(1, 99)
                                            onProgress(pct)
                                        } finally {
                                            image.close()
                                        }
                                        nextCaptureUs = max(nextCaptureUs + stepUs, ptsUs + stepUs / 2L)
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (isEos) outputDone = true
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (inputDone && ++tryAgainLoops > 50) {
                                outputDone = true
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            tryAgainLoops = 0
                        }
                    }
                }
                if (encodedFrames > 0) {
                    encoder.finish()
                    onProgress(100)
                }
            }
        } finally {
            try {
                codec.stop()
            } catch (_: Throwable) {
            }
            try {
                codec.release()
            } catch (_: Throwable) {
            }
        }
        return encodedFrames
    }

    private suspend fun transcodeWithRetriever(
        inputMp4: File,
        outputGif: File,
        onProgress: (percent: Int) -> Unit,
    ): Int {
        val retriever = MediaMetadataRetriever()
        try {
            FileInputStream(inputMp4).use { fis ->
                retriever.setDataSource(fis.fd)
            }

            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?.coerceAtLeast(100L)
                ?: 3_000L
            val effectiveDurationMs = durationMs.coerceAtMost(MAX_DURATION_MS)
            val frameStepMs = (1000L / TARGET_FPS).coerceAtLeast(40L)
            val totalFrames = ((effectiveDurationMs + frameStepMs - 1) / frameStepMs)
                .toInt()
                .coerceIn(1, MAX_FRAMES)

            val rawWidth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 480
            val rawHeight = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 480
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val orientedWidth = if (rotation == 90 || rotation == 270) rawHeight else rawWidth
            val orientedHeight = if (rotation == 90 || rotation == 270) rawWidth else rawHeight

            val (targetWidth, targetHeight) = computeScaledDimensions(orientedWidth, orientedHeight)

            var encodedFrames = 0
            var expectedWidth = 0
            var expectedHeight = 0
            var pixelBuffer: IntArray? = null

            BufferedOutputStream(FileOutputStream(outputGif), 64 * 1024).use { bos ->
                val encoder = AnimatedGifEncoder(bos, loopCount = 0)
                for (index in 0 until totalFrames) {
                    currentCoroutineContext().ensureActive()
                    val timeUs = index * frameStepMs * 1000L
                    val rawBitmap = extractScaledFrame(retriever, timeUs, targetWidth, targetHeight)
                        ?: continue

                    val bitmap = if (expectedWidth == 0) {
                        expectedWidth = rawBitmap.width
                        expectedHeight = rawBitmap.height
                        rawBitmap
                    } else if (rawBitmap.width != expectedWidth || rawBitmap.height != expectedHeight) {
                        val normalized = Bitmap.createScaledBitmap(rawBitmap, expectedWidth, expectedHeight, true)
                        if (normalized !== rawBitmap) rawBitmap.recycle()
                        normalized
                    } else {
                        rawBitmap
                    }

                    try {
                        val w = bitmap.width
                        val h = bitmap.height
                        val buf = pixelBuffer?.takeIf { it.size == w * h }
                            ?: IntArray(w * h).also { pixelBuffer = it }
                        bitmap.getPixels(buf, 0, w, 0, 0, w, h)
                        encoder.addFrame(buf, w, h, frameStepMs.toInt())
                        encodedFrames++
                    } finally {
                        bitmap.recycle()
                    }

                    val pct = (((index + 1) * 100L) / totalFrames).toInt().coerceIn(0, 100)
                    onProgress(pct)
                }
                if (encodedFrames > 0) {
                    encoder.finish()
                }
            }
            return encodedFrames
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun computeScaledDimensions(srcWidth: Int, srcHeight: Int): Pair<Int, Int> {
        val w = srcWidth.coerceAtLeast(16)
        val h = srcHeight.coerceAtLeast(16)
        val longest = max(w, h)
        if (longest <= MAX_DIMENSION_PX) {
            return w to h
        }
        val scale = MAX_DIMENSION_PX.toDouble() / longest.toDouble()
        val outW = (w * scale).roundToInt().coerceAtLeast(16)
        val outH = (h * scale).roundToInt().coerceAtLeast(16)
        return outW to outH
    }

    internal fun yuvToArgb(yByte: Int, uByte: Int, vByte: Int): Int {
        val c = ((yByte and 0xFF) - 16).coerceAtLeast(0)
        val d = (uByte and 0xFF) - 128
        val e = (vByte and 0xFF) - 128
        val r = ((298 * c + 409 * e + 128) shr 8).coerceIn(0, 255)
        val g = ((298 * c - 100 * d - 208 * e + 128) shr 8).coerceIn(0, 255)
        val b = ((298 * c + 516 * d + 128) shr 8).coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun yuvImageToScaledArgb(
        planes: Array<android.media.Image.Plane>,
        cropRect: Rect,
        imageWidth: Int,
        imageHeight: Int,
        rotation: Int,
        targetWidth: Int,
        targetHeight: Int,
        outArgb: IntArray,
    ) {
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        val yBuf: ByteBuffer = yPlane.buffer
        val uBuf: ByteBuffer = uPlane.buffer
        val vBuf: ByteBuffer = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixStride = vPlane.pixelStride

        val cropLeft = cropRect.left.coerceIn(0, imageWidth - 1)
        val cropTop = cropRect.top.coerceIn(0, imageHeight - 1)
        val srcW = cropRect.width().coerceAtLeast(1)
        val srcH = cropRect.height().coerceAtLeast(1)

        val orientedW = if (rotation == 90 || rotation == 270) srcH else srcW
        val orientedH = if (rotation == 90 || rotation == 270) srcW else srcH

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        for (dy in 0 until targetHeight) {
            val oy = (dy * orientedH) / targetHeight
            val rowOutOffset = dy * targetWidth
            for (dx in 0 until targetWidth) {
                val ox = (dx * orientedW) / targetWidth
                val sx: Int
                val sy: Int
                when (rotation) {
                    90 -> {
                        sx = cropLeft + oy
                        sy = cropTop + (srcH - 1 - ox)
                    }
                    180 -> {
                        sx = cropLeft + (srcW - 1 - ox)
                        sy = cropTop + (srcH - 1 - oy)
                    }
                    270 -> {
                        sx = cropLeft + (srcW - 1 - oy)
                        sy = cropTop + ox
                    }
                    else -> {
                        sx = cropLeft + ox
                        sy = cropTop + oy
                    }
                }
                val yIdx = (sy * yRowStride + sx * yPixStride).coerceIn(0, yLimit - 1)
                val uvX = sx ushr 1
                val uvY = sy ushr 1
                val uIdx = (uvY * uRowStride + uvX * uPixStride).coerceIn(0, uLimit - 1)
                val vIdx = (uvY * vRowStride + uvX * vPixStride).coerceIn(0, vLimit - 1)

                outArgb[rowOutOffset + dx] = yuvToArgb(
                    yBuf.get(yIdx).toInt(),
                    uBuf.get(uIdx).toInt(),
                    vBuf.get(vIdx).toInt(),
                )
            }
        }
    }

    private fun extractScaledFrame(
        retriever: MediaMetadataRetriever,
        timeUs: Long,
        targetWidth: Int,
        targetHeight: Int,
    ): Bitmap? {
        if (Build.VERSION.SDK_INT >= 27) {
            val scaled = retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST,
                targetWidth,
                targetHeight,
            ) ?: retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                targetWidth,
                targetHeight,
            )
            if (scaled != null) return scaled
        }
        val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            ?: return null
        if (raw.width == targetWidth && raw.height == targetHeight) return raw
        val resized = Bitmap.createScaledBitmap(raw, targetWidth, targetHeight, true)
        if (resized !== raw) raw.recycle()
        return resized
    }
}
