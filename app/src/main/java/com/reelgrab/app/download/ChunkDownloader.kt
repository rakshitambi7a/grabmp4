package com.reelgrab.app.download

import com.reelgrab.app.resolve.executeCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

data class DownloadResult(
    val file: File,
    val bytesWritten: Long,
    val chunkCount: Int,
)

/**
 * High-throughput HTTP downloader using 4..8 parallel HTTP Range chunks with positional
 * FileChannel writes, per-chunk retries + intra-job resume, and Content-Length verification.
 * Falls back automatically to single-stream download when Accept-Ranges is not advertised.
 */
class ChunkDownloader(
    private val client: OkHttpClient,
    private val maxChunkRetries: Int = 3,
    private val baseRetryDelayMs: Long = 350L,
) {
    suspend fun download(
        url: String,
        headers: Map<String, String>,
        destFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): DownloadResult = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()

        val probe = probeRemote(url, headers, destFile, onProgress)
        if (probe.alreadyStreamed) {
            return@withContext DownloadResult(
                file = destFile,
                bytesWritten = probe.totalBytes,
                chunkCount = 1,
            )
        }

        val totalBytes = probe.totalBytes
        if (probe.supportsRanges && totalBytes >= MIN_CHUNK_THRESHOLD_BYTES) {
            downloadChunked(
                url = url,
                headers = headers,
                destFile = destFile,
                totalBytes = totalBytes,
                onProgress = onProgress,
            )
        } else {
            downloadSingleStream(
                url = url,
                headers = headers,
                destFile = destFile,
                expectedLength = totalBytes,
                onProgress = onProgress,
            )
        }
    }

    private data class ProbeInfo(
        val supportsRanges: Boolean,
        val totalBytes: Long,
        val alreadyStreamed: Boolean = false,
    )

    private suspend fun probeRemote(
        url: String,
        headers: Map<String, String>,
        destFile: File,
        onProgress: (Long, Long) -> Unit,
    ): ProbeInfo {
        val headReq = Request.Builder()
            .url(url)
            .head()
            .applyHeaders(headers)
            .build()

        try {
            client.executeCancellable(headReq).use { resp ->
                if (resp.isSuccessful) {
                    val length = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val acceptRanges = resp.header("Accept-Ranges")
                        ?.contains("bytes", ignoreCase = true) == true
                    if (length > 0L || acceptRanges) {
                        return ProbeInfo(supportsRanges = acceptRanges && length > 0L, totalBytes = length)
                    }
                } else if (resp.code == 429) {
                    throw RateLimitedException("CDN rate limit reached (HTTP 429).")
                }
            }
        } catch (e: UnknownHostException) {
            throw NetworkOfflineException("No internet connection.", e)
        } catch (e: ConnectException) {
            throw NetworkOfflineException("Unable to reach media server.", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RateLimitedException) {
            throw e
        } catch (_: IOException) {
            // Fall through to Range 0-0 GET probe
        }

        // Fallback probe: GET Range: bytes=0-0 (also streams directly if server ignores Range and returns 200)
        val probeGet = Request.Builder()
            .url(url)
            .get()
            .applyHeaders(headers)
            .header("Range", "bytes=0-0")
            .build()

        try {
            client.executeCancellable(probeGet).use { resp ->
                if (resp.code == 429) throw RateLimitedException("CDN rate limit reached (HTTP 429).")
                if (resp.code == 206) {
                    val contentRange = resp.header("Content-Range")
                    val total = parseTotalFromContentRange(contentRange) ?: -1L
                    return ProbeInfo(supportsRanges = total > 0L, totalBytes = total)
                }
                if (resp.isSuccessful) {
                    val expectedLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val written = writeResponseToFile(resp, destFile, expectedLength, onProgress)
                    return ProbeInfo(
                        supportsRanges = false,
                        totalBytes = written,
                        alreadyStreamed = true,
                    )
                }
                throw IOException("Unexpected HTTP ${resp.code} probing media URL")
            }
        } catch (e: UnknownHostException) {
            throw NetworkOfflineException("No internet connection.", e)
        } catch (e: ConnectException) {
            throw NetworkOfflineException("Unable to reach media server.", e)
        }
    }

    private suspend fun downloadChunked(
        url: String,
        headers: Map<String, String>,
        destFile: File,
        totalBytes: Long,
        onProgress: (Long, Long) -> Unit,
    ): DownloadResult {
        val chunkCount = selectChunkCount(totalBytes)
        val chunkSize = totalBytes / chunkCount
        val ranges = (0 until chunkCount).map { idx ->
            val start = idx * chunkSize
            val end = if (idx == chunkCount - 1) totalBytes - 1 else ((idx + 1) * chunkSize) - 1
            ChunkSpec(index = idx, start = start, end = end)
        }

        val stateFile = File(destFile.parentFile, "${destFile.name}.chunks")
        val completed = loadCompletedMask(stateFile, url, totalBytes, chunkCount)
        val downloadedCounter = AtomicLong(
            ranges.filter { completed[it.index] }.sumOf { it.length }
        )
        if (downloadedCounter.get() > 0L) {
            onProgress(downloadedCounter.get(), totalBytes)
        }

        FileChannel.open(
            destFile.toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
        ).use { channel ->
            // Pre-size file cleanly on initial download
            if (!completed.any { it }) {
                channel.truncate(0L)
            }

            try {
                coroutineScope {
                    ranges.map { spec ->
                        async(Dispatchers.IO) {
                            if (completed[spec.index]) return@async
                            downloadSingleChunkWithResume(
                                url = url,
                                headers = headers,
                                channel = channel,
                                spec = spec,
                                totalBytes = totalBytes,
                                downloadedCounter = downloadedCounter,
                                onProgress = onProgress,
                            )
                            completed[spec.index] = true
                            saveCompletedMask(stateFile, url, totalBytes, completed)
                        }
                    }.awaitAll()
                }
            } catch (e: FallbackToSingleStreamException) {
                stateFile.delete()
                return downloadSingleStream(
                    url = url,
                    headers = headers,
                    destFile = destFile,
                    expectedLength = totalBytes,
                    onProgress = onProgress,
                )
            }

            channel.force(true)
        }

        val actualSize = destFile.length()
        if (actualSize != totalBytes) {
            throw ChunkVerificationException(
                "Downloaded size mismatch: expected $totalBytes bytes, got $actualSize bytes."
            )
        }
        stateFile.delete()
        onProgress(totalBytes, totalBytes)
        return DownloadResult(file = destFile, bytesWritten = actualSize, chunkCount = chunkCount)
    }

    private suspend fun downloadSingleChunkWithResume(
        url: String,
        headers: Map<String, String>,
        channel: FileChannel,
        spec: ChunkSpec,
        totalBytes: Long,
        downloadedCounter: AtomicLong,
        onProgress: (Long, Long) -> Unit,
    ) {
        var chunkOffset = 0L
        var attempt = 0
        val expectedChunkLen = spec.length

        while (chunkOffset < expectedChunkLen) {
            val rangeStart = spec.start + chunkOffset
            val req = Request.Builder()
                .url(url)
                .get()
                .applyHeaders(headers)
                .header("Range", "bytes=$rangeStart-${spec.end}")
                .build()

            try {
                client.executeCancellable(req).use { resp ->
                    if (resp.code == 429) {
                        throw RateLimitedException("CDN rate limit reached (HTTP 429).")
                    }
                    if (resp.code == 200 && spec.index == 0 && chunkOffset == 0L) {
                        // Server ignored Range header; fall back cleanly to single stream
                        throw FallbackToSingleStreamException()
                    }
                    if (resp.code != 206) {
                        throw IOException("Expected HTTP 206 for chunk ${spec.index}, got ${resp.code}")
                    }

                    val body = resp.body
                    val stream = body.byteStream()
                    val buf = ByteArray(IO_BUFFER_SIZE)
                    while (true) {
                        val read = stream.read(buf)
                        if (read == -1) break
                        if (read == 0) continue

                        val remainingInChunk = expectedChunkLen - chunkOffset
                        val bytesToWrite = minOf(read.toLong(), remainingInChunk).toInt()
                        if (bytesToWrite <= 0) break

                        val bb = ByteBuffer.wrap(buf, 0, bytesToWrite)
                        var writePos = spec.start + chunkOffset
                        while (bb.hasRemaining()) {
                            val n = channel.write(bb, writePos)
                            writePos += n
                        }
                        chunkOffset += bytesToWrite
                        val totalNow = downloadedCounter.addAndGet(bytesToWrite.toLong())
                        onProgress(totalNow.coerceAtMost(totalBytes), totalBytes)
                    }
                }

                if (chunkOffset < expectedChunkLen) {
                    throw IOException(
                        "Chunk ${spec.index} truncated at $chunkOffset/$expectedChunkLen bytes"
                    )
                }
            } catch (c: CancellationException) {
                throw c
            } catch (f: FallbackToSingleStreamException) {
                throw f
            } catch (e: UnknownHostException) {
                throw NetworkOfflineException("No internet connection.", e)
            } catch (e: ConnectException) {
                throw NetworkOfflineException("Unable to reach media server.", e)
            } catch (e: Exception) {
                if (attempt >= maxChunkRetries) {
                    if (e is RateLimitedException) throw e
                    throw ChunkVerificationException(
                        "Chunk ${spec.index} failed after ${attempt + 1} attempts: ${e.message}",
                        e,
                    )
                }
                val delayMs = (baseRetryDelayMs shl attempt) + Random.nextLong(0L, 150L)
                attempt++
                delay(delayMs)
            }
        }
    }

    private suspend fun downloadSingleStream(
        url: String,
        headers: Map<String, String>,
        destFile: File,
        expectedLength: Long,
        onProgress: (Long, Long) -> Unit,
    ): DownloadResult {
        var attempt = 0
        while (true) {
            val req = Request.Builder()
                .url(url)
                .get()
                .applyHeaders(headers)
                .build()
            try {
                client.executeCancellable(req).use { resp ->
                    if (resp.code == 429) throw RateLimitedException("CDN rate limit reached (HTTP 429).")
                    if (!resp.isSuccessful) {
                        throw IOException("Single-stream download HTTP ${resp.code}")
                    }
                    val respLength = resp.header("Content-Length")?.toLongOrNull() ?: expectedLength
                    val written = writeResponseToFile(resp, destFile, respLength, onProgress)
                    return DownloadResult(file = destFile, bytesWritten = written, chunkCount = 1)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: UnknownHostException) {
                throw NetworkOfflineException("No internet connection.", e)
            } catch (e: ConnectException) {
                throw NetworkOfflineException("Unable to reach media server.", e)
            } catch (e: Exception) {
                if (attempt >= maxChunkRetries) {
                    if (e is RateLimitedException) throw e
                    throw ChunkVerificationException(
                        "Stream download failed: ${e.message}",
                        e,
                    )
                }
                val delayMs = (baseRetryDelayMs shl attempt) + Random.nextLong(0L, 150L)
                attempt++
                delay(delayMs)
            }
        }
    }

    private fun writeResponseToFile(
        resp: okhttp3.Response,
        destFile: File,
        expectedLength: Long,
        onProgress: (Long, Long) -> Unit,
    ): Long {
        var written = 0L
        val buf = ByteArray(IO_BUFFER_SIZE)
        destFile.outputStream().buffered(IO_BUFFER_SIZE).use { out ->
            val stream = resp.body.byteStream()
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                if (read > 0) {
                    out.write(buf, 0, read)
                    written += read
                    onProgress(written, expectedLength)
                }
            }
            out.flush()
        }
        if (expectedLength > 0L && written != expectedLength) {
            throw ChunkVerificationException(
                "Content-Length verification failed: expected $expectedLength, wrote $written."
            )
        }
        onProgress(written, written)
        return written
    }

    private fun selectChunkCount(totalBytes: Long): Int = when {
        totalBytes < 8L * 1024L * 1024L -> 4
        totalBytes < 24L * 1024L * 1024L -> 6
        else -> 8
    }

    private fun loadCompletedMask(
        stateFile: File,
        url: String,
        totalBytes: Long,
        chunkCount: Int,
    ): BooleanArray {
        val mask = BooleanArray(chunkCount)
        if (!stateFile.exists()) return mask
        val lines = runCatching { stateFile.readLines() }.getOrNull() ?: return mask
        if (lines.size < 3) return mask
        if (lines[0] != url.hashCode().toString() || lines[1].toLongOrNull() != totalBytes) {
            return mask
        }
        val bits = lines[2]
        if (bits.length != chunkCount) return mask
        for (i in 0 until chunkCount) {
            mask[i] = bits[i] == '1'
        }
        return mask
    }

    @Synchronized
    private fun saveCompletedMask(
        stateFile: File,
        url: String,
        totalBytes: Long,
        mask: BooleanArray,
    ) {
        val bits = CharArray(mask.size) { if (mask[it]) '1' else '0' }.concatToString()
        stateFile.writeText("${url.hashCode()}\n$totalBytes\n$bits")
    }

    private fun Request.Builder.applyHeaders(headers: Map<String, String>): Request.Builder = apply {
        for ((k, v) in headers) {
            header(k, v)
        }
    }

    private data class ChunkSpec(val index: Int, val start: Long, val end: Long) {
        val length: Long get() = (end - start) + 1L
    }

    private class FallbackToSingleStreamException : Exception()

    companion object {
        const val MIN_CHUNK_THRESHOLD_BYTES = 512L * 1024L
        private const val IO_BUFFER_SIZE = 64 * 1024

        internal fun parseTotalFromContentRange(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val slash = header.lastIndexOf('/')
            if (slash < 0 || slash == header.length - 1) return null
            val totalPart = header.substring(slash + 1).trim()
            return if (totalPart == "*") null else totalPart.toLongOrNull()
        }
    }
}
