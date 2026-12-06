package com.reelgrab.app.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import com.reelgrab.app.util.ReelLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * Losslessly muxes separate DASH video and audio MP4 files into a single MP4
 * using Android's native MediaExtractor + MediaMuxer (stream copy, zero re-encoding).
 */
object MediaMuxerHelper {
    private const val SAMPLE_BUFFER_SIZE = 1024 * 1024 // 1 MB buffer

    suspend fun mux(
        videoFile: File,
        audioFile: File,
        outputFile: File,
    ): File = withContext(Dispatchers.IO) {
        outputFile.parentFile?.mkdirs()

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIndex = findFirstTrack(videoExtractor, "video/")
                ?: throw MuxException("No video track found in DASH video segment.")
            val audioTrackIndex = findFirstTrack(audioExtractor, "audio/")

            videoExtractor.selectTrack(videoTrackIndex)
            val videoFormat = videoExtractor.getTrackFormat(videoTrackIndex)
            val audioFormat = audioTrackIndex?.let {
                audioExtractor.selectTrack(it)
                audioExtractor.getTrackFormat(it)
            }
            ReelLog.info("mux", "videoFormat=$videoFormat audioFormat=$audioFormat")

            val muxerInstance = MediaMuxer(
                outputFile.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = muxerInstance

            val outVideoTrack = try {
                muxerInstance.addTrack(videoFormat)
            } catch (e: Exception) {
                throw MuxException("Failed to add video track ($videoFormat): ${e.message}", e)
            }
            val outAudioTrack = if (audioFormat != null) {
                try {
                    muxerInstance.addTrack(audioFormat)
                } catch (e: Exception) {
                    throw MuxException("Failed to add audio track ($audioFormat): ${e.message}", e)
                }
            } else {
                -1
            }

            // Preserve video rotation metadata if present
            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                muxerInstance.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
            }

            muxerInstance.start()
            started = true

            val buffer = ByteBuffer.allocateDirect(SAMPLE_BUFFER_SIZE)
            val bufferInfo = MediaCodec.BufferInfo()

            copySamples(videoExtractor, muxerInstance, outVideoTrack, buffer, bufferInfo)
            if (outAudioTrack >= 0) {
                copySamples(audioExtractor, muxerInstance, outAudioTrack, buffer, bufferInfo)
            }

            muxerInstance.stop()
            started = false
            outputFile
        } catch (e: MuxException) {
            outputFile.delete()
            throw e
        } catch (e: Exception) {
            outputFile.delete()
            throw MuxException("Failed to mux video and audio: ${e.message}", e)
        } finally {
            if (started) {
                try { muxer?.stop() } catch (_: Exception) {}
            }
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
        }
    }

    private fun findFirstTrack(extractor: MediaExtractor, mimePrefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix, ignoreCase = true)) {
                return i
            }
        }
        return null
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        destTrackIndex: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
    ) {
        while (true) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = extractor.sampleTime
            bufferInfo.flags = extractor.sampleFlags

            muxer.writeSampleData(destTrackIndex, buffer, bufferInfo)
            if (!extractor.advance()) break
        }
    }
}
