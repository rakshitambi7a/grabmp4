package com.reelgrab.app.download

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import kotlin.math.abs

/**
 * Pure-Kotlin GIF89a animated encoder with per-frame RGB555 Median Cut quantization
 * and LSB-first LZW compression (sub-256 adaptive local palette per frame).
 *
 * Requires zero native libraries or heavy imaging dependencies, keeping APK size minimal.
 */
class AnimatedGifEncoder(
    private val outputStream: OutputStream,
    private val loopCount: Int = 0,
) {
    private var width: Int = 0
    private var height: Int = 0
    private var started: Boolean = false
    private var finished: Boolean = false

    private val histogram = IntArray(HISTOGRAM_SIZE)
    private val bucketToPalette = ByteArray(HISTOGRAM_SIZE)
    private val nonZeroBuckets = IntArray(HISTOGRAM_SIZE)
    private val paletteRgb = IntArray(256)

    // Reusable LZW state
    private val hashTable = IntArray(LZW_HASH_SIZE)
    private val codeTable = IntArray(LZW_HASH_SIZE)
    private var curAccum = 0
    private var curBits = 0
    private val subBlock = ByteArray(256)
    private var subBlockCount = 0

    fun addFrame(argbPixels: IntArray, frameWidth: Int, frameHeight: Int, delayMs: Int) {
        require(!finished) { "AnimatedGifEncoder already finished" }
        require(frameWidth > 0 && frameHeight > 0) { "Frame dimensions must be positive" }
        require(argbPixels.size >= frameWidth * frameHeight) { "Pixel buffer smaller than frame dimensions" }

        if (!started) {
            width = frameWidth
            height = frameHeight
            writeHeaderAndNetscapeLoop()
            started = true
        } else {
            require(frameWidth == width && frameHeight == height) {
                "All GIF frames must share dimensions ($width x $height)"
            }
        }

        val pixelCount = width * height
        quantizeFrame(argbPixels, pixelCount)

        // Graphic Control Extension (delay in 1/100ths of a second)
        val delayCs = (delayMs / 10).coerceAtLeast(2)
        outputStream.write(0x21)
        outputStream.write(0xF9)
        outputStream.write(0x04)
        outputStream.write(0x04) // disposal = do not dispose (no transparency needed for video frames)
        writeShortLe(delayCs)
        outputStream.write(0x00) // transparent index unused
        outputStream.write(0x00) // terminator

        // Image Descriptor with Local Color Table (256 entries -> bit 7 = 1, size = 7 -> 0x87)
        outputStream.write(0x2C)
        writeShortLe(0)
        writeShortLe(0)
        writeShortLe(width)
        writeShortLe(height)
        outputStream.write(0x87)

        // Local Color Table (256 * 3 bytes)
        val paletteBytes = ByteArray(256 * 3)
        for (i in 0 until 256) {
            val rgb = paletteRgb[i]
            val offset = i * 3
            paletteBytes[offset] = ((rgb ushr 16) and 0xFF).toByte()
            paletteBytes[offset + 1] = ((rgb ushr 8) and 0xFF).toByte()
            paletteBytes[offset + 2] = (rgb and 0xFF).toByte()
        }
        outputStream.write(paletteBytes)

        // Image Data: LZW minimum code size = 8
        outputStream.write(8)
        compressLzw(argbPixels, pixelCount)
        outputStream.write(0x00) // End of image data sub-blocks
    }

    fun finish() {
        if (finished) return
        if (started) {
            outputStream.write(0x3B) // GIF Trailer
        }
        outputStream.flush()
        finished = true
    }

    private fun writeHeaderAndNetscapeLoop() {
        // Header: "GIF89a"
        outputStream.write(byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte()))
        // Logical Screen Descriptor
        writeShortLe(width)
        writeShortLe(height)
        // Packed fields: global color table = 0, color res = 7 (8 bits/channel -> 0x70)
        outputStream.write(0x70)
        outputStream.write(0x00) // background color index
        outputStream.write(0x00) // pixel aspect ratio

        // Application Extension: NETSCAPE2.0 looping
        outputStream.write(0x21)
        outputStream.write(0xFF)
        outputStream.write(0x0B)
        outputStream.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        outputStream.write(0x03)
        outputStream.write(0x01)
        writeShortLe(loopCount.coerceIn(0, 0xFFFF))
        outputStream.write(0x00)
    }

    private fun quantizeFrame(argbPixels: IntArray, pixelCount: Int) {
        histogram.fill(0)
        var uniqueCount = 0
        for (i in 0 until pixelCount) {
            val rgb = argbPixels[i]
            val key = ((rgb ushr 9) and 0x7C00) or ((rgb ushr 6) and 0x03E0) or ((rgb ushr 3) and 0x001F)
            if (histogram[key] == 0) {
                nonZeroBuckets[uniqueCount++] = key
            }
            histogram[key]++
        }

        if (uniqueCount <= 256) {
            paletteRgb.fill(0)
            for (idx in 0 until uniqueCount) {
                val key = nonZeroBuckets[idx]
                bucketToPalette[key] = idx.toByte()
                val r = ((key ushr 10) and 0x1F) * 255 / 31
                val g = ((key ushr 5) and 0x1F) * 255 / 31
                val b = (key and 0x1F) * 255 / 31
                paletteRgb[idx] = (r shl 16) or (g shl 8) or b
            }
            return
        }

        // Median cut over unique RGB555 buckets
        val boxes = ArrayList<ColorBox>(256)
        boxes.add(createBox(0, uniqueCount))

        while (boxes.size < 256) {
            var bestIdx = -1
            var bestScore = -1
            for (i in boxes.indices) {
                val box = boxes[i]
                if (box.count <= 1) continue
                val span = maxOf(box.rMax - box.rMin, box.gMax - box.gMin, box.bMax - box.bMin)
                val score = span * box.population
                if (span > 0 && score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            if (bestIdx < 0) break

            val target = boxes[bestIdx]
            val axis = target.longestAxis()
            sortBucketsByAxis(target.start, target.start + target.count, axis)

            val halfPop = target.population / 2
            var acc = 0
            var split = target.start + 1
            val limit = target.start + target.count - 1
            while (split < limit) {
                acc += histogram[nonZeroBuckets[split - 1]]
                if (acc >= halfPop) break
                split++
            }

            boxes[bestIdx] = createBox(target.start, split - target.start)
            boxes.add(createBox(split, target.start + target.count - split))
        }

        paletteRgb.fill(0)
        for (boxIdx in boxes.indices) {
            val box = boxes[boxIdx]
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var totalPop = 0L
            for (j in box.start until box.start + box.count) {
                val key = nonZeroBuckets[j]
                val pop = histogram[key].toLong()
                val r = ((key ushr 10) and 0x1F) * 255 / 31
                val g = ((key ushr 5) and 0x1F) * 255 / 31
                val b = (key and 0x1F) * 255 / 31
                sumR += r * pop
                sumG += g * pop
                sumB += b * pop
                totalPop += pop
                bucketToPalette[key] = boxIdx.toByte()
            }
            if (totalPop > 0) {
                val avgR = (sumR / totalPop).toInt().coerceIn(0, 255)
                val avgG = (sumG / totalPop).toInt().coerceIn(0, 255)
                val avgB = (sumB / totalPop).toInt().coerceIn(0, 255)
                paletteRgb[boxIdx] = (avgR shl 16) or (avgG shl 8) or avgB
            }
        }
    }

    private fun createBox(start: Int, count: Int): ColorBox {
        var rMin = 31
        var rMax = 0
        var gMin = 31
        var gMax = 0
        var bMin = 31
        var bMax = 0
        var pop = 0
        for (i in start until start + count) {
            val key = nonZeroBuckets[i]
            val r = (key ushr 10) and 0x1F
            val g = (key ushr 5) and 0x1F
            val b = key and 0x1F
            if (r < rMin) rMin = r
            if (r > rMax) rMax = r
            if (g < gMin) gMin = g
            if (g > gMax) gMax = g
            if (b < bMin) bMin = b
            if (b > bMax) bMax = b
            pop += histogram[key]
        }
        return ColorBox(start, count, pop, rMin, rMax, gMin, gMax, bMin, bMax)
    }

    private fun sortBucketsByAxis(from: Int, to: Int, axis: Int) {
        // Insertion/quicksort hybrid on primitive IntArray with zero object allocation
        quickSortAxis(from, to - 1, axis)
    }

    private fun quickSortAxis(low: Int, high: Int, axis: Int) {
        if (low >= high) return
        if (high - low < 16) {
            for (i in low + 1..high) {
                val key = nonZeroBuckets[i]
                val kv = axisValue(key, axis)
                var j = i - 1
                while (j >= low && axisValue(nonZeroBuckets[j], axis) > kv) {
                    nonZeroBuckets[j + 1] = nonZeroBuckets[j]
                    j--
                }
                nonZeroBuckets[j + 1] = key
            }
            return
        }
        val pivot = axisValue(nonZeroBuckets[(low + high) ushr 1], axis)
        var i = low
        var j = high
        while (i <= j) {
            while (axisValue(nonZeroBuckets[i], axis) < pivot) i++
            while (axisValue(nonZeroBuckets[j], axis) > pivot) j--
            if (i <= j) {
                val tmp = nonZeroBuckets[i]
                nonZeroBuckets[i] = nonZeroBuckets[j]
                nonZeroBuckets[j] = tmp
                i++
                j--
            }
        }
        if (low < j) quickSortAxis(low, j, axis)
        if (i < high) quickSortAxis(i, high, axis)
    }

    private fun axisValue(key: Int, axis: Int): Int = when (axis) {
        0 -> (key ushr 10) and 0x1F
        1 -> (key ushr 5) and 0x1F
        else -> key and 0x1F
    }

    private fun compressLzw(argbPixels: IntArray, pixelCount: Int) {
        val clearCode = 256
        val eofCode = 257
        var freeEnt = 258
        var nBits = 9
        var maxCode = (1 shl nBits) - 1
        var clearFlag = false

        curAccum = 0
        curBits = 0
        subBlockCount = 0
        hashTable.fill(-1)

        fun emitCode(code: Int) {
            curAccum = curAccum or (code shl curBits)
            curBits += nBits
            while (curBits >= 8) {
                writeSubByte((curAccum and 0xFF).toByte())
                curAccum = curAccum ushr 8
                curBits -= 8
            }
            if (freeEnt > maxCode || clearFlag) {
                if (clearFlag) {
                    nBits = 9
                    maxCode = (1 shl nBits) - 1
                    clearFlag = false
                } else {
                    nBits++
                    maxCode = if (nBits == 12) 4096 else (1 shl nBits) - 1
                }
            }
            if (code == eofCode) {
                while (curBits > 0) {
                    writeSubByte((curAccum and 0xFF).toByte())
                    curAccum = curAccum ushr 8
                    curBits -= 8
                }
                flushSubBlock()
            }
        }

        fun pixelIndex(pos: Int): Int {
            val rgb = argbPixels[pos]
            val key = ((rgb ushr 9) and 0x7C00) or ((rgb ushr 6) and 0x03E0) or ((rgb ushr 3) and 0x001F)
            return bucketToPalette[key].toInt() and 0xFF
        }

        emitCode(clearCode)
        var ent = pixelIndex(0)

        for (p in 1 until pixelCount) {
            val c = pixelIndex(p)
            val fCode = (c shl 12) + ent
            var hashIdx = (c shl 4) xor ent
            var probeStep = if (hashIdx == 0) 1 else LZW_HASH_SIZE - hashIdx

            var matched = false
            var entry = hashTable[hashIdx]
            if (entry == fCode) {
                ent = codeTable[hashIdx]
                matched = true
            } else if (entry >= 0) {
                while (true) {
                    hashIdx -= probeStep
                    if (hashIdx < 0) hashIdx += LZW_HASH_SIZE
                    entry = hashTable[hashIdx]
                    if (entry == fCode) {
                        ent = codeTable[hashIdx]
                        matched = true
                        break
                    }
                    if (entry < 0) break
                }
            }

            if (!matched) {
                emitCode(ent)
                ent = c
                if (freeEnt < 4096) {
                    codeTable[hashIdx] = freeEnt++
                    hashTable[hashIdx] = fCode
                } else {
                    hashTable.fill(-1)
                    freeEnt = 258
                    clearFlag = true
                    emitCode(clearCode)
                }
            }
        }

        emitCode(ent)
        emitCode(eofCode)
    }

    private fun writeSubByte(b: Byte) {
        subBlock[subBlockCount++] = b
        if (subBlockCount >= 254) {
            flushSubBlock()
        }
    }

    private fun flushSubBlock() {
        if (subBlockCount > 0) {
            outputStream.write(subBlockCount)
            outputStream.write(subBlock, 0, subBlockCount)
            subBlockCount = 0
        }
    }

    private fun writeShortLe(value: Int) {
        outputStream.write(value and 0xFF)
        outputStream.write((value ushr 8) and 0xFF)
    }

    private class ColorBox(
        val start: Int,
        val count: Int,
        val population: Int,
        val rMin: Int,
        val rMax: Int,
        val gMin: Int,
        val gMax: Int,
        val bMin: Int,
        val bMax: Int,
    ) {
        fun longestAxis(): Int {
            val rSpan = rMax - rMin
            val gSpan = gMax - gMin
            val bSpan = bMax - bMin
            return when {
                rSpan >= gSpan && rSpan >= bSpan -> 0
                gSpan >= rSpan && gSpan >= bSpan -> 1
                else -> 2
            }
        }
    }

    companion object {
        private const val HISTOGRAM_SIZE = 32768
        private const val LZW_HASH_SIZE = 5003

        /** Convenience helper for callers that just want the encoded bytes in memory. */
        fun encodeFrames(
            width: Int,
            height: Int,
            frames: List<Pair<IntArray, Int>>,
            loopCount: Int = 0,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            val encoder = AnimatedGifEncoder(out, loopCount = loopCount)
            for ((pixels, delayMs) in frames) {
                encoder.addFrame(pixels, width, height, delayMs)
            }
            encoder.finish()
            return out.toByteArray()
        }
    }
}
