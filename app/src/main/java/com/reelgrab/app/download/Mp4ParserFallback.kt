package com.reelgrab.app.download

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile

/**
 * Pure-Kotlin ISO-BMFF (MP4) box parser & repair helper used by [GifTranscoder] when
 * Android's `MediaExtractor` (`MPEG4Extractor`) rejects vendor-quirky MP4 files such as
 * Twitter `animated_gif` (`Twitter-vork`) clips whose `ctts` box sets non-zero flags.
 */
internal object Mp4ParserFallback {
    data class AvcSample(
        val fileOffset: Long,
        val size: Int,
        val ptsUs: Long,
        val isSync: Boolean,
    )

    data class AvcTrack(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val durationUs: Long,
        val csdAnnexB: ByteArray,
        val nalLengthSize: Int,
        val samples: List<AvcSample>,
    )

    /**
     * Copies [input] to [output], clearing non-zero `FullBox.flags` bytes on any `ctts` box
     * if present (common in Twitter `Twitter-vork` `animated_gif` MP4s where `flags=1`).
     * Returns `true` if at least one `ctts` box was patched.
     */
    fun patchCttsFlagsIfNeeded(input: File, output: File): Boolean {
        val len = input.length()
        if (len <= 0L || len > MAX_IN_MEMORY_PATCH_BYTES) return false
        val bytes = input.readBytes()
        var patched = false

        walkBoxes(bytes, 0, bytes.size, setOf("moov", "trak", "mdia", "minf", "stbl")) { type, boxStart, boxEnd, headerSize ->
            if (type == "ctts" && boxStart + headerSize + 4 <= boxEnd) {
                val ver = bytes[boxStart + headerSize].toInt() and 0xFF
                val f1 = bytes[boxStart + headerSize + 1].toInt() and 0xFF
                val f2 = bytes[boxStart + headerSize + 2].toInt() and 0xFF
                val f3 = bytes[boxStart + headerSize + 3].toInt() and 0xFF
                if ((ver == 0 || ver == 1) && (f1 != 0 || f2 != 0 || f3 != 0)) {
                    bytes[boxStart + headerSize + 1] = 0
                    bytes[boxStart + headerSize + 2] = 0
                    bytes[boxStart + headerSize + 3] = 0
                    patched = true
                }
            }
        }

        if (!patched) return false
        output.writeBytes(bytes)
        return true
    }

    /**
     * Parses a single AVC (`avc1` / `avc3`) video track's `moov` sample tables so frames can be
     * decoded directly via `MediaCodec` without going through Android's `MediaExtractor`.
     */
    fun extractAvcTrack(input: File): AvcTrack? {
        val fileLen = input.length()
        if (fileLen < 32L) return null

        RandomAccessFile(input, "r").use { raf ->
            val moovRange = findTopLevelBox(raf, fileLen, "moov") ?: return null
            val moovSize = (moovRange.second - moovRange.first).toInt()
            if (moovSize <= 8 || moovSize > MAX_MOOV_BYTES) return null

            val moov = ByteArray(moovSize)
            raf.seek(moovRange.first)
            raf.readFully(moov)

            // Parse first video trak containing an avcC box
            var result: AvcTrack? = null
            walkBoxes(moov, 8, moov.size, emptySet()) { type, start, end, _ ->
                if (result == null && type == "trak") {
                    result = parseTrak(moov, start, end)
                }
            }
            return result
        }
    }

    private fun parseTrak(moov: ByteArray, trakStart: Int, trakEnd: Int): AvcTrack? {
        var tkhdWidth = 0
        var tkhdHeight = 0
        var timescale = 1000L
        var durationUnits = 0L
        var avcCBytes: ByteArray? = null
        var sttsData: ByteArray? = null
        var stssData: ByteArray? = null
        var cttsData: ByteArray? = null
        var stscData: ByteArray? = null
        var stszData: ByteArray? = null
        var stcoData: ByteArray? = null
        var co64Data: ByteArray? = null
        var isVideo = false

        walkBoxes(moov, trakStart + 8, trakEnd, setOf("mdia", "minf", "stbl")) { type, s, e, hdr ->
            val payloadStart = s + hdr
            when (type) {
                "tkhd" -> if (payloadStart + 84 <= e) {
                    val ver = moov[payloadStart].toInt() and 0xFF
                    val whOff = payloadStart + if (ver == 1) 88 else 76
                    if (whOff + 8 <= e) {
                        tkhdWidth = ((readU32(moov, whOff) ushr 16) and 0xFFFF).toInt()
                        tkhdHeight = ((readU32(moov, whOff + 4) ushr 16) and 0xFFFF).toInt()
                    }
                }
                "mdhd" -> if (payloadStart + 20 <= e) {
                    val ver = moov[payloadStart].toInt() and 0xFF
                    if (ver == 0 && payloadStart + 20 <= e) {
                        timescale = readU32(moov, payloadStart + 12).coerceAtLeast(1L)
                        durationUnits = readU32(moov, payloadStart + 16)
                    } else if (ver == 1 && payloadStart + 32 <= e) {
                        timescale = readU32(moov, payloadStart + 20).coerceAtLeast(1L)
                        durationUnits = readU64(moov, payloadStart + 24)
                    }
                }
                "hdlr" -> if (payloadStart + 12 <= e) {
                    val hdlrType = String(moov, payloadStart + 8, 4, Charsets.US_ASCII)
                    if (hdlrType == "vide") isVideo = true
                }
                "stsd" -> if (payloadStart + 16 <= e) {
                    // stsd: 4 ver/flags + 4 entry_count + sample entry
                    var entryPos = payloadStart + 8
                    while (entryPos + 8 <= e) {
                        val entrySz = readU32(moov, entryPos).toInt()
                        val entryType = String(moov, entryPos + 4, 4, Charsets.US_ASCII)
                        if (entrySz < 8) break
                        if ((entryType == "avc1" || entryType == "avc3") && entryPos + 86 <= entryPos + entrySz) {
                            walkBoxes(moov, entryPos + 86, minOf(e, entryPos + entrySz), emptySet()) { subType, subS, subE, subHdr ->
                                if (subType == "avcC" && subS + subHdr < subE) {
                                    avcCBytes = moov.copyOfRange(subS + subHdr, subE)
                                }
                            }
                        }
                        entryPos += entrySz
                    }
                }
                "stts" -> sttsData = moov.copyOfRange(payloadStart, e)
                "stss" -> stssData = moov.copyOfRange(payloadStart, e)
                "ctts" -> cttsData = moov.copyOfRange(payloadStart, e)
                "stsc" -> stscData = moov.copyOfRange(payloadStart, e)
                "stsz" -> stszData = moov.copyOfRange(payloadStart, e)
                "stco" -> stcoData = moov.copyOfRange(payloadStart, e)
                "co64" -> co64Data = moov.copyOfRange(payloadStart, e)
            }
        }

        if (!isVideo) return null
        val avcC = avcCBytes ?: return null
        val stsz = stszData ?: return null
        val stsc = stscData ?: return null
        val stts = sttsData ?: return null
        if (stcoData == null && co64Data == null) return null
        if (tkhdWidth <= 0 || tkhdHeight <= 0) return null

        val (csdAnnexB, nalLenSize) = parseAvcConfigToAnnexB(avcC) ?: return null
        val sampleSizes = parseStsz(stsz) ?: return null
        if (sampleSizes.isEmpty()) return null

        val chunkOffsets = if (co64Data != null) parseCo64(co64Data) else parseStco(stcoData!!)
        if (chunkOffsets.isEmpty()) return null

        val sampleOffsets = expandChunkSampleOffsets(stsc, chunkOffsets, sampleSizes)
            ?: return null
        val dtsTicks = expandStts(stts, sampleSizes.size) ?: return null
        val ctsOffsets = cttsData?.let { expandCtts(it, sampleSizes.size) }
        val syncSet = stssData?.let { parseStss(it) }

        val samples = ArrayList<AvcSample>(sampleSizes.size)
        for (idx in sampleSizes.indices) {
            val ptsTick = dtsTicks[idx] + (ctsOffsets?.getOrNull(idx) ?: 0L)
            val ptsUs = ((ptsTick.coerceAtLeast(0L)) * 1_000_000L) / timescale
            val isSync = syncSet == null || (idx + 1) in syncSet
            samples += AvcSample(
                fileOffset = sampleOffsets[idx],
                size = sampleSizes[idx],
                ptsUs = ptsUs,
                isSync = isSync,
            )
        }

        val durationUs = (durationUnits * 1_000_000L) / timescale
        return AvcTrack(
            width = tkhdWidth,
            height = tkhdHeight,
            rotation = 0,
            durationUs = durationUs.coerceAtLeast(100_000L),
            csdAnnexB = csdAnnexB,
            nalLengthSize = nalLenSize,
            samples = samples,
        )
    }

    /** Converts AVCDecoderConfigurationRecord (`avcC`) SPS+PPS into Annex-B (`00 00 00 01 ...`). */
    internal fun parseAvcConfigToAnnexB(avcC: ByteArray): Pair<ByteArray, Int>? {
        if (avcC.size < 7) return null
        val nalLenSize = ((avcC[4].toInt() and 0x03) + 1)
        var pos = 5
        val out = ByteArrayOutputStream()

        val numSps = avcC[pos++].toInt() and 0x1F
        repeat(numSps) {
            if (pos + 2 > avcC.size) return null
            val spsLen = ((avcC[pos].toInt() and 0xFF) shl 8) or (avcC[pos + 1].toInt() and 0xFF)
            pos += 2
            if (pos + spsLen > avcC.size) return null
            out.write(START_CODE)
            out.write(avcC, pos, spsLen)
            pos += spsLen
        }

        if (pos >= avcC.size) return null
        val numPps = avcC[pos++].toInt() and 0xFF
        repeat(numPps) {
            if (pos + 2 > avcC.size) return null
            val ppsLen = ((avcC[pos].toInt() and 0xFF) shl 8) or (avcC[pos + 1].toInt() and 0xFF)
            pos += 2
            if (pos + ppsLen > avcC.size) return null
            out.write(START_CODE)
            out.write(avcC, pos, ppsLen)
            pos += ppsLen
        }

        return out.toByteArray() to nalLenSize
    }

    /** Converts a length-prefixed AVCC sample into Annex-B (`00 00 00 01`) frames. */
    internal fun convertAvccSampleToAnnexB(sampleBytes: ByteArray, nalLengthSize: Int): ByteArray {
        if (nalLengthSize == 4) {
            val out = sampleBytes.copyOf()
            var pos = 0
            while (pos + 4 <= out.size) {
                val nalLen = ((out[pos].toInt() and 0xFF) shl 24) or
                    ((out[pos + 1].toInt() and 0xFF) shl 16) or
                    ((out[pos + 2].toInt() and 0xFF) shl 8) or
                    (out[pos + 3].toInt() and 0xFF)
                out[pos] = 0
                out[pos + 1] = 0
                out[pos + 2] = 0
                out[pos + 3] = 1
                if (nalLen <= 0) break
                pos += 4 + nalLen
            }
            return out
        }

        val out = ByteArrayOutputStream(sampleBytes.size + 16)
        var pos = 0
        while (pos + nalLengthSize <= sampleBytes.size) {
            var nalLen = 0
            for (k in 0 until nalLengthSize) {
                nalLen = (nalLen shl 8) or (sampleBytes[pos + k].toInt() and 0xFF)
            }
            pos += nalLengthSize
            if (nalLen <= 0 || pos + nalLen > sampleBytes.size) break
            out.write(START_CODE)
            out.write(sampleBytes, pos, nalLen)
            pos += nalLen
        }
        return out.toByteArray()
    }

    private fun parseStsz(stsz: ByteArray): IntArray? {
        if (stsz.size < 12) return null
        val uniformSize = readU32(stsz, 4).toInt()
        val count = readU32(stsz, 8).toInt().coerceIn(0, 100_000)
        if (count == 0) return null
        if (uniformSize > 0) {
            return IntArray(count) { uniformSize }
        }
        if (12 + count * 4 > stsz.size) return null
        return IntArray(count) { i -> readU32(stsz, 12 + i * 4).toInt() }
    }

    private fun parseStco(stco: ByteArray): LongArray {
        if (stco.size < 8) return LongArray(0)
        val count = readU32(stco, 4).toInt().coerceIn(0, 100_000)
        if (8 + count * 4 > stco.size) return LongArray(0)
        return LongArray(count) { i -> readU32(stco, 8 + i * 4) }
    }

    private fun parseCo64(co64: ByteArray): LongArray {
        if (co64.size < 8) return LongArray(0)
        val count = readU32(co64, 4).toInt().coerceIn(0, 100_000)
        if (8 + count * 8 > co64.size) return LongArray(0)
        return LongArray(count) { i -> readU64(co64, 8 + i * 8) }
    }

    private fun expandChunkSampleOffsets(
        stsc: ByteArray,
        chunkOffsets: LongArray,
        sampleSizes: IntArray,
    ): LongArray? {
        if (stsc.size < 8) return null
        val entryCount = readU32(stsc, 4).toInt().coerceIn(0, 50_000)
        if (entryCount == 0 || 8 + entryCount * 12 > stsc.size) return null

        val firstChunks = IntArray(entryCount)
        val samplesPerChunk = IntArray(entryCount)
        for (i in 0 until entryCount) {
            firstChunks[i] = readU32(stsc, 8 + i * 12).toInt()
            samplesPerChunk[i] = readU32(stsc, 12 + i * 12).toInt()
        }

        val out = LongArray(sampleSizes.size)
        var sampleIdx = 0
        var runIdx = 0
        for (chunkIdx in chunkOffsets.indices) {
            val chunkNumber = chunkIdx + 1
            while (runIdx + 1 < entryCount && chunkNumber >= firstChunks[runIdx + 1]) {
                runIdx++
            }
            val spc = samplesPerChunk[runIdx]
            var offset = chunkOffsets[chunkIdx]
            repeat(spc) {
                if (sampleIdx >= sampleSizes.size) return out
                out[sampleIdx] = offset
                offset += sampleSizes[sampleIdx]
                sampleIdx++
            }
        }
        return if (sampleIdx == sampleSizes.size) out else null
    }

    private fun expandStts(stts: ByteArray, sampleCount: Int): LongArray? {
        if (stts.size < 8) return null
        val entries = readU32(stts, 4).toInt().coerceIn(0, 50_000)
        if (8 + entries * 8 > stts.size) return null
        val out = LongArray(sampleCount)
        var idx = 0
        var dts = 0L
        for (e in 0 until entries) {
            val cnt = readU32(stts, 8 + e * 8).toInt()
            val delta = readU32(stts, 12 + e * 8)
            repeat(cnt) {
                if (idx >= sampleCount) return out
                out[idx++] = dts
                dts += delta
            }
        }
        return out
    }

    private fun expandCtts(ctts: ByteArray, sampleCount: Int): LongArray {
        val out = LongArray(sampleCount)
        if (ctts.size < 8) return out
        val ver = ctts[0].toInt() and 0xFF
        val entries = readU32(ctts, 4).toInt().coerceIn(0, 50_000)
        if (8 + entries * 8 > ctts.size) return out
        var idx = 0
        for (e in 0 until entries) {
            val cnt = readU32(ctts, 8 + e * 8).toInt()
            val off = if (ver == 1) readI32(ctts, 12 + e * 8).toLong() else readU32(ctts, 12 + e * 8)
            repeat(cnt) {
                if (idx >= sampleCount) return out
                out[idx++] = off
            }
        }
        return out
    }

    private fun parseStss(stss: ByteArray): HashSet<Int> {
        val set = HashSet<Int>()
        if (stss.size < 8) return set
        val cnt = readU32(stss, 4).toInt().coerceIn(0, 50_000)
        if (8 + cnt * 4 > stss.size) return set
        for (i in 0 until cnt) {
            set += readU32(stss, 8 + i * 4).toInt()
        }
        return set
    }

    private fun findTopLevelBox(raf: RandomAccessFile, fileLen: Long, targetType: String): Pair<Long, Long>? {
        var pos = 0L
        val hdr = ByteArray(16)
        while (pos + 8 <= fileLen) {
            raf.seek(pos)
            raf.readFully(hdr, 0, 8)
            var size = readU32(hdr, 0)
            val type = String(hdr, 4, 4, Charsets.US_ASCII)
            if (size == 1L && pos + 16 <= fileLen) {
                raf.readFully(hdr, 8, 8)
                size = readU64(hdr, 8)
            } else if (size == 0L) {
                size = fileLen - pos
            }
            if (size < 8L) return null
            val end = (pos + size).coerceAtMost(fileLen)
            if (type == targetType) return pos to end
            pos = end
        }
        return null
    }

    private fun walkBoxes(
        buf: ByteArray,
        start: Int,
        end: Int,
        recurseInto: Set<String>,
        visitor: (type: String, boxStart: Int, boxEnd: Int, headerSize: Int) -> Unit,
    ) {
        var pos = start
        while (pos + 8 <= end) {
            var size = readU32(buf, pos)
            val type = String(buf, pos + 4, 4, Charsets.US_ASCII)
            var hdrSize = 8
            if (size == 1L && pos + 16 <= end) {
                size = readU64(buf, pos + 8)
                hdrSize = 16
            } else if (size == 0L) {
                size = (end - pos).toLong()
            }
            if (size < hdrSize || size > end - pos) break
            val boxEnd = pos + size.toInt()
            visitor(type, pos, boxEnd, hdrSize)
            if (type in recurseInto && pos + hdrSize < boxEnd) {
                walkBoxes(buf, pos + hdrSize, boxEnd, recurseInto, visitor)
            }
            pos = boxEnd
        }
    }

    private fun readU32(buf: ByteArray, off: Int): Long =
        ((buf[off].toLong() and 0xFF) shl 24) or
            ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or
            (buf[off + 3].toLong() and 0xFF)

    private fun readI32(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)

    private fun readU64(buf: ByteArray, off: Int): Long =
        (readU32(buf, off) shl 32) or readU32(buf, off + 4)

    private val START_CODE = byteArrayOf(0, 0, 0, 1)
    private const val MAX_IN_MEMORY_PATCH_BYTES = 20L * 1024L * 1024L
    private const val MAX_MOOV_BYTES = 4 * 1024 * 1024
}
