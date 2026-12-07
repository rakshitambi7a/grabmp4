package com.reelgrab.app.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

class AnimatedGifEncoderTest {

    @Test
    fun encodesValidMultiFrameAnimatedGifReadableByImageIO() {
        val width = 32
        val height = 24
        val frame1 = IntArray(width * height) { i ->
            val x = i % width
            val y = i / width
            val r = (x * 8).coerceIn(0, 255)
            val g = (y * 10).coerceIn(0, 255)
            val b = ((x + y) * 4).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        // Frame 2 with >256 distinct RGB555 colors to exercise Median Cut quantization
        val frame2 = IntArray(width * height) { i ->
            val r = (i * 13) and 0xFF
            val g = (i * 29) and 0xFF
            val b = (i * 47) and 0xFF
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val frame3 = IntArray(width * height) { 0xFF00AAFF.toInt() }

        val bytes = AnimatedGifEncoder.encodeFrames(
            width = width,
            height = height,
            frames = listOf(frame1 to 80, frame2 to 80, frame3 to 100),
            loopCount = 0,
        )

        // Check GIF89a header + trailer
        assertEquals("GIF89a", String(bytes, 0, 6, Charsets.US_ASCII))
        assertEquals(0x3B, bytes.last().toInt() and 0xFF)
        assertTrue(String(bytes, Charsets.ISO_8859_1).contains("NETSCAPE2.0"))

        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        ByteArrayInputStream(bytes).use { stream ->
            ImageIO.createImageInputStream(stream).use { imageStream ->
                reader.input = imageStream
                assertEquals(3, reader.getNumImages(true))
                val img0 = reader.read(0)
                val img1 = reader.read(1)
                val img2 = reader.read(2)
                assertEquals(width, img0.width)
                assertEquals(height, img0.height)
                assertEquals(width, img1.width)
                assertEquals(width, img2.width)

                // Verify solid cyan pixel color round-trips accurately in frame 3
                val sampledRgb = img2.getRGB(5, 5) and 0xFFFFFF
                assertEquals(0x00A8FF and 0x00F8F8, sampledRgb and 0x00F8F8)
            }
        }
    }

    @Test
    fun encodesLargeFrameExercisingLzwClearCodeAndBitWidthTransitions() {
        // 128x128 noisy gradient guarantees > 4096 LZW codes to exercise dictionary reset (clearCode)
        val width = 128
        val height = 128
        val noisyFrame = IntArray(width * height) { i ->
            val v = (i * 73 + (i ushr 3) * 19) and 0xFF
            val v2 = (i * 41) and 0xFF
            val v3 = (i * 97) and 0xFF
            (0xFF shl 24) or (v shl 16) or (v2 shl 8) or v3
        }

        val bytes = AnimatedGifEncoder.encodeFrames(
            width = width,
            height = height,
            frames = listOf(noisyFrame to 50),
        )

        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        ByteArrayInputStream(bytes).use { stream ->
            ImageIO.createImageInputStream(stream).use { imageStream ->
                reader.input = imageStream
                assertEquals(1, reader.getNumImages(true))
                val decoded = reader.read(0)
                assertEquals(width, decoded.width)
                assertEquals(height, decoded.height)
            }
        }
    }

    @Test
    fun `yuvToArgb converts pure black white and scaled dimensions fit under 480px`() {
        val black = GifTranscoder.yuvToArgb(16, 128, 128)
        assertEquals(0xFF000000.toInt(), black)
        val white = GifTranscoder.yuvToArgb(235, 128, 128)
        assertEquals(0xFFFFFFFF.toInt(), white)

        assertEquals(480 to 270, GifTranscoder.computeScaledDimensions(1920, 1080))
        assertEquals(270 to 480, GifTranscoder.computeScaledDimensions(540, 960))
        assertEquals(320 to 240, GifTranscoder.computeScaledDimensions(320, 240))
    }

    @Test
    fun `Mp4ParserFallback parses avcC AnnexB and converts AVCC NALs cleanly`() {
        val avcC = byteArrayOf(
            0x01, 0x4D, 0x40, 0x16, 0xFF.toByte(), 0xE1.toByte(),
            0x00, 0x04, 0x67, 0x4D, 0x40, 0x16,
            0x01, 0x00, 0x03, 0x68, 0xEB.toByte(), 0xE5.toByte(),
        )
        val (annexB, nalLenSize) = Mp4ParserFallback.parseAvcConfigToAnnexB(avcC)!!
        assertEquals(4, nalLenSize)
        assertTrue(
            annexB.contentEquals(
                byteArrayOf(
                    0, 0, 0, 1, 0x67, 0x4D, 0x40, 0x16,
                    0, 0, 0, 1, 0x68, 0xEB.toByte(), 0xE5.toByte(),
                )
            )
        )

        val avccSample = byteArrayOf(0, 0, 0, 3, 0x65, 0x11, 0x22, 0, 0, 0, 2, 0x41, 0x33)
        val converted = Mp4ParserFallback.convertAvccSampleToAnnexB(avccSample, 4)
        assertTrue(
            converted.contentEquals(
                byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0, 0, 0, 1, 0x41, 0x33)
            )
        )
    }
}
