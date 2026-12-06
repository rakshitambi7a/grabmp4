package com.reelgrab.app.download

import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ChunkDownloaderTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = kotlin.io.path.createTempDirectory("reelgrab_dl_test").toFile()
    }

    @After
    fun tearDown() {
        server.close()
        tempDir.deleteRecursively()
    }

    @Test
    fun `downloads payload in 4 parallel chunks and verifies exact bytes`() = runBlocking {
        val totalSize = 1_200_000 // > 512KB threshold -> 4 chunks
        val payload = ByteArray(totalSize) { i -> ((i * 31) and 0xFF).toByte() }
        val rangeCalls = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Length", totalSize.toString())
                        .addHeader("Accept-Ranges", "bytes")
                        .build()
                }
                val rangeHeader = request.headers["Range"]
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    rangeCalls.incrementAndGet()
                    val (start, end) = parseRange(rangeHeader, totalSize)
                    val slice = payload.copyOfRange(start, end + 1)
                    return MockResponse.Builder()
                        .code(206)
                        .addHeader("Content-Range", "bytes $start-$end/$totalSize")
                        .addHeader("Content-Length", slice.size.toString())
                        .body(Buffer().write(slice))
                        .build()
                }
                return MockResponse.Builder().code(200).body(Buffer().write(payload)).build()
            }
        }

        val downloader = ChunkDownloader(OkHttpClient(), baseRetryDelayMs = 5L)
        val outFile = File(tempDir, "parallel.mp4")
        val progressEvents = mutableListOf<Pair<Long, Long>>()

        val result = downloader.download(
            url = server.url("/video.mp4").toString(),
            headers = mapOf("Referer" to "https://www.instagram.com/"),
            destFile = outFile,
            onProgress = { dl, tot -> synchronized(progressEvents) { progressEvents += dl to tot } },
        )

        assertEquals(4, result.chunkCount)
        assertEquals(4, rangeCalls.get())
        assertEquals(totalSize.toLong(), result.bytesWritten)
        assertArrayEquals(payload, outFile.readBytes())
        assertEquals(totalSize.toLong() to totalSize.toLong(), progressEvents.last())
    }

    @Test
    fun `retries failed chunk with intra-job offset resume`() = runBlocking {
        val totalSize = 800_000
        val payload = ByteArray(totalSize) { i -> ((i * 17 + 3) and 0xFF).toByte() }
        val seenRanges = ConcurrentHashMap<String, Int>()
        val chunk1FailOnce = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Length", totalSize.toString())
                        .addHeader("Accept-Ranges", "bytes")
                        .build()
                }
                val rangeHeader = request.headers["Range"]!!
                seenRanges.merge(rangeHeader, 1, Int::plus)
                val (start, end) = parseRange(rangeHeader, totalSize)

                // Fail chunk starting at 200_000 on first attempt with 503
                if (start == 200_000 && chunk1FailOnce.getAndIncrement() == 0) {
                    return MockResponse.Builder().code(503).body("busy").build()
                }

                val slice = payload.copyOfRange(start, end + 1)
                return MockResponse.Builder()
                    .code(206)
                    .addHeader("Content-Range", "bytes $start-$end/$totalSize")
                    .addHeader("Content-Length", slice.size.toString())
                    .body(Buffer().write(slice))
                    .build()
            }
        }

        val downloader = ChunkDownloader(OkHttpClient(), maxChunkRetries = 2, baseRetryDelayMs = 5L)
        val outFile = File(tempDir, "retry.mp4")

        val result = downloader.download(
            url = server.url("/retry.mp4").toString(),
            headers = emptyMap(),
            destFile = outFile,
        )

        assertEquals(totalSize.toLong(), result.bytesWritten)
        assertArrayEquals(payload, outFile.readBytes())
        assertEquals(2, seenRanges["bytes=200000-399999"])
        assertEquals(1, seenRanges["bytes=0-199999"])
    }

    @Test
    fun `falls back to single stream when Accept-Ranges is absent`() = runBlocking {
        val totalSize = 700_000
        val payload = ByteArray(totalSize) { i -> (i and 0xFF).toByte() }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Length", totalSize.toString())
                        .build()
                }
                return MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Length", totalSize.toString())
                    .body(Buffer().write(payload))
                    .build()
            }
        }

        val downloader = ChunkDownloader(OkHttpClient(), baseRetryDelayMs = 5L)
        val outFile = File(tempDir, "single.mp4")

        val result = downloader.download(
            url = server.url("/single.mp4").toString(),
            headers = emptyMap(),
            destFile = outFile,
        )

        assertEquals(1, result.chunkCount)
        assertEquals(totalSize.toLong(), result.bytesWritten)
        assertArrayEquals(payload, outFile.readBytes())
    }

    @Test
    fun `parses Content-Range total size`() {
        assertEquals(12345L, ChunkDownloader.parseTotalFromContentRange("bytes 0-0/12345"))
        assertEquals(null, ChunkDownloader.parseTotalFromContentRange("bytes 0-0/*"))
        assertEquals(null, ChunkDownloader.parseTotalFromContentRange(null))
    }

    private fun parseRange(header: String, totalSize: Int): Pair<Int, Int> {
        val spec = header.removePrefix("bytes=")
        val parts = spec.split('-')
        val start = parts[0].toInt()
        val end = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: (totalSize - 1)
        return start to end
    }
}
