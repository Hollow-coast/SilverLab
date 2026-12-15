package com.silverlab.film.raw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Synthetic TIFF/DNG fixtures for the high-bit-depth parser. All files are little-endian ("II").
 */
class DngDecoderTest {

    private companion object {
        const val TYPE_BYTE = 1
        const val TYPE_SHORT = 3
        const val TYPE_LONG = 4
        const val TYPE_RATIONAL = 5
        const val TYPE_SRATIONAL = 10
    }

    /** Packs samples MSB-first, restarting byte-aligned at every row (Adobe DNG SDK ReadUncompressed). */
    private fun packMsbPerRow(rows: List<IntArray>, bits: Int): ByteArray {
        val out = ByteArrayOutputStream()
        for (row in rows) {
            val rowBytes = ByteArray((row.size * bits + 7) / 8)
            var bitPos = 0
            for (s in row) {
                for (b in bits - 1 downTo 0) {
                    if ((s shr b) and 1 == 1) {
                        rowBytes[bitPos / 8] = (rowBytes[bitPos / 8].toInt() or (1 shl (7 - (bitPos % 8)))).toByte()
                    }
                    bitPos++
                }
            }
            out.write(rowBytes)
        }
        return out.toByteArray()
    }

    private class Entry(val tag: Int, val type: Int, val count: Int, val inline: ByteArray?, val extra: ByteArray?)

    private fun shortEntry(tag: Int, v: Int) = Entry(tag, TYPE_SHORT, 1, leShort(v), null)
    private fun longEntry(tag: Int, v: Int) = Entry(tag, TYPE_LONG, 1, leInt(v), null)
    private fun bytesEntry(tag: Int, bytes: ByteArray) = Entry(tag, TYPE_BYTE, bytes.size, bytes, null)
    private fun sRationalEntry(tag: Int, values: FloatArray) = Entry(tag, TYPE_SRATIONAL, values.size, null, sRationals(values))
    private fun rationalEntry(tag: Int, values: FloatArray) = Entry(tag, TYPE_RATIONAL, values.size, null, rationals(values))

    private fun leShort(v: Int): ByteArray = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
    private fun leInt(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun sRationals(values: FloatArray): ByteArray {
        val b = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) {
            b.putInt(Math.round(v * 100000f))
            b.putInt(100000)
        }
        return b.array()
    }

    private fun rationals(values: FloatArray): ByteArray {
        val b = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (v in values) {
            b.putInt(Math.round(v * 100000f))
            b.putInt(100000)
        }
        return b.array()
    }

    private fun buildDng(
        width: Int,
        height: Int,
        bits: Int,
        pixelData: ByteArray,
        stripByteCount: Int = pixelData.size,
        orientation: Int = 1,
        predictor: Int = 1,
        cfa: ByteArray = byteArrayOf(0, 1, 1, 2),
        blackLevel: Int = 64,
        whiteLevel: Int = 1023,
        illuminant: Int = 21,
        neutral: FloatArray = floatArrayOf(0.5f, 1.0f, 0.25f),
        colorMatrix: FloatArray = floatArrayOf(
            1f, 0f, 0f,
            0f, 1f, 0f,
            0f, 0f, 1f
        ),
        forwardMatrix: FloatArray? = null,
        iso: Int? = null,
        tiled: Boolean = false,
        tileWidth: Int = 0,
        tileHeight: Int = 0,
        compression: Int = 1,
        samplesPerPixel: Int = 1
    ): ByteArray {
        // Raw (Sub)IFD — the actual CFA data
        val rawEntries = (if (tiled) listOf(
            longEntry(256, width),
            longEntry(257, height),
            shortEntry(258, bits),
            shortEntry(259, compression),
            shortEntry(262, 32803),
            shortEntry(277, samplesPerPixel),
            longEntry(322, tileWidth),
            longEntry(323, tileHeight),
            longEntry(324, 0), // patched with dataOffset below
            longEntry(325, stripByteCount),
            bytesEntry(33422, cfa),
            shortEntry(50714, blackLevel),
            shortEntry(50717, whiteLevel)
        ) else listOf(
            longEntry(256, width),
            longEntry(257, height),
            shortEntry(258, bits),
            shortEntry(259, compression),
            shortEntry(262, 32803),
            longEntry(273, 0), // patched with dataOffset below
            shortEntry(277, samplesPerPixel),
            longEntry(278, height),
            longEntry(279, stripByteCount),
            shortEntry(317, predictor),
            bytesEntry(33422, cfa),
            shortEntry(50714, blackLevel),
            shortEntry(50717, whiteLevel)
        )).sortedBy { it.tag }

        // IFD0 — preview/container IFD that points at the raw IFD via SubIFDs (330)
        val ifd0Entries = listOf(
            longEntry(256, width),
            longEntry(257, height),
            shortEntry(258, 8),
            shortEntry(259, 1),
            shortEntry(262, 2), // RGB preview -> not selected as RAW IFD
            shortEntry(274, orientation),
            longEntry(273, 0),
            shortEntry(277, 1),
            longEntry(278, height),
            longEntry(279, 0),
            longEntry(330, 0), // patched with rawIfdOffset
            sRationalEntry(50721, colorMatrix),
            rationalEntry(50728, neutral),
            shortEntry(50778, illuminant)
        ).plus(
            if (forwardMatrix != null) listOf(sRationalEntry(50964, forwardMatrix)) else emptyList()
        ).plus(
            if (iso != null) listOf(shortEntry(34855, iso)) else emptyList()
        ).sortedBy { it.tag }

        val ifd0Offset = 8
        val ifd0Size = 2 + ifd0Entries.size * 12 + 4
        val rawIfdOffset = ifd0Offset + ifd0Size
        val rawSize = 2 + rawEntries.size * 12 + 4
        var extraPos = rawIfdOffset + rawSize
        val extraOffsets = HashMap<Entry, Int>()
        for (e in ifd0Entries + rawEntries) {
            val extra = e.extra
            if (extra != null) {
                extraOffsets[e] = extraPos
                extraPos += extra.size
            }
        }
        val dataOffset = extraPos
        val total = dataOffset + pixelData.size
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)

        buf.put('I'.code.toByte()).put('I'.code.toByte())
        buf.putShort(42)
        buf.putInt(ifd0Offset)

        fun writeIfd(offset: Int, entries: List<Entry>, patchTag: Int, patchValue: Int) {
            buf.position(offset)
            buf.putShort(entries.size.toShort())
            for (e in entries) {
                buf.putShort(e.tag.toShort())
                buf.putShort(e.type.toShort())
                buf.putInt(e.count)
                val slot = buf.position()
                if (e.tag == patchTag) {
                    buf.putInt(patchValue)
                } else if (e.inline != null) {
                    buf.put(e.inline)
                    repeat(4 - e.inline.size) { buf.put(0) }
                } else {
                    buf.putInt(extraOffsets.getValue(e))
                }
                buf.position(slot + 4)
            }
            buf.putInt(0) // next IFD
        }

        writeIfd(ifd0Offset, ifd0Entries, 330, rawIfdOffset)
        // Strip/tile offset for IFD0 preview is irrelevant; patch the raw data offset to dataOffset
        writeIfd(rawIfdOffset, rawEntries, if (tiled) 324 else 273, dataOffset)

        for (e in ifd0Entries + rawEntries) {
            val extra = e.extra ?: continue
            buf.position(extraOffsets.getValue(e))
            buf.put(extra)
        }
        buf.position(dataOffset)
        buf.put(pixelData)
        return buf.array()
    }

    @Test
    fun packed10BitRowsAreByteAlignedAndMsbFirst() {
        // 3 samples per row = 30 bits -> 4 bytes per row with 2 padding bits (row alignment matters)
        val rows = listOf(intArrayOf(0, 1, 1023), intArrayOf(512, 256, 128))
        val dng = buildDng(width = 3, height = 2, bits = 10, pixelData = packMsbPerRow(rows, 10), orientation = 6)

        val frame = DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)
        assertNotNull(frame)
        frame!!
        assertEquals(3, frame.width)
        assertEquals(2, frame.height)
        assertEquals(10, frame.bitDepth)
        assertEquals(CfaPattern.RGGB, frame.cfaPattern)
        assertEquals(90, frame.rotationDegrees)
        assertArrayEquals(intArrayOf(0, 1, 1023, 512, 256, 128), frame.bayerData!!.map { it.toInt() and 0xFFFF }.toIntArray())
        assertArrayEquals(floatArrayOf(64f, 64f, 64f, 64f), frame.blackLevel, 1e-4f)
        assertEquals(1023f, frame.whiteLevel, 1e-4f)
        assertArrayEquals(floatArrayOf(2f, 1f, 4f), frame.wbGains, 1e-3f)
        assertEquals("Uncompressed DNG", frame.sourceLabel)
    }

    @Test
    fun packed12BitRowsDecodeExactly() {
        val rows = listOf(intArrayOf(0x123, 0x456, 0x789, 0xFFF), intArrayOf(0xABC, 0xDEF, 0x001, 0x800))
        val dng = buildDng(width = 4, height = 2, bits = 12, pixelData = packMsbPerRow(rows, 12), whiteLevel = 4095)

        val frame = DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)!!
        assertEquals(12, frame.bitDepth)
        assertArrayEquals(
            intArrayOf(0x123, 0x456, 0x789, 0xFFF, 0xABC, 0xDEF, 0x001, 0x800),
            frame.bayerData!!.map { it.toInt() and 0xFFFF }.toIntArray()
        )
    }

    @Test
    fun packed14BitRowsDecodeExactly() {
        val rows = listOf(intArrayOf(0x0001, 0x3FFF), intArrayOf(0x2AAA, 0x1555))
        val dng = buildDng(width = 2, height = 2, bits = 14, pixelData = packMsbPerRow(rows, 14), whiteLevel = 16383)
        val frame = DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)!!
        assertEquals(14, frame.bitDepth)
        assertArrayEquals(
            intArrayOf(0x0001, 0x3FFF, 0x2AAA, 0x1555),
            frame.bayerData!!.map { it.toInt() and 0xFFFF }.toIntArray()
        )
    }

    @Test
    fun predictor2HorizontalDifferencingIsUndone() {
        val bits = 12
        val mask = (1 shl bits) - 1
        val original = listOf(intArrayOf(100, 4090, 50, 2048), intArrayOf(0, 1, 4095, 123))
        val diffs = original.map { row ->
            IntArray(row.size) { i -> if (i == 0) row[0] else (row[i] - row[i - 1]) and mask }
        }
        val dng = buildDng(
            width = 4, height = 2, bits = bits,
            pixelData = packMsbPerRow(diffs, bits),
            predictor = 2, whiteLevel = 4095
        )
        val frame = DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)!!
        assertArrayEquals(
            original.flatMap { it.toList() }.toIntArray(),
            frame.bayerData!!.map { it.toInt() and 0xFFFF }.toIntArray()
        )
    }

    @Test
    fun unpacked16BitLittleEndianDecodes() {
        val samples = intArrayOf(0x1234, 0xABCD, 0x00FF)
        val raw = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { raw.putShort(it.toShort()) }
        val dng = buildDng(width = 3, height = 1, bits = 16, pixelData = raw.array(), whiteLevel = 65535)
        val frame = DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)!!
        assertEquals(16, frame.bitDepth)
        assertArrayEquals(samples, frame.bayerData!!.map { it.toInt() and 0xFFFF }.toIntArray())
    }

    @Test
    fun oversizedDimensionsAreRejectedBeforeAllocation() {
        // 10000 x 10000 = 100 MP > MAX_RAW_PIXELS (80 MP)
        val dng = buildDng(width = 10_000, height = 10_000, bits = 12, pixelData = ByteArray(4), stripByteCount = 4)
        val ex = assertThrows(IllegalStateException::class.java) {
            DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)
        }
        assertTrue(ex.message!!.contains("Unsupported DNG dimensions"))
    }

    @Test
    fun truncatedOrForeignFilesReturnNull() {
        assertNull(DngDecoder.parseHighBitDepthDng(ByteArray(0), 0, null))
        assertNull(DngDecoder.parseHighBitDepthDng(ByteArray(32), 0, null))
        assertNull(DngDecoder.parseHighBitDepthDng("not a tiff file at all".toByteArray(), 0, null))
        // Big-endian magic with truncated IFD
        assertNull(DngDecoder.parseHighBitDepthDng(byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8), 0, null))
    }

    @Test
    fun chunkOutOfBoundsThrows() {
        val bytes = ByteArray(8)
        val ex = assertThrows(IllegalStateException::class.java) {
            DngDecoder.decodeChunkIntoImage(
                bytes = bytes,
                buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN),
                compression = 1,
                bitsPerSample = 16,
                spp = 1,
                outChannels = 1,
                chunkOffset = 4,
                chunkByteCount = 100,
                chunkW = 1,
                chunkH = 1,
                dstX = 0,
                dstY = 0,
                fullW = 1,
                fullH = 1,
                dst = ShortArray(1)
            )
        }
        assertTrue(ex.message!!.contains("out of bounds"))
    }

    @Test
    fun forwardMatrixTagIsPreferredOverColorMatrix() {
        // Device matrices (OnePlus PJZ110): ForwardMatrix1 must win over ColorMatrix1.
        val fm = floatArrayOf(
            0.4375f, 0.3828125f, 0.140625f,
            0.21875f, 0.71875f, 0.0625f,
            0.015625f, 0.09375f, 0.7109375f
        )
        val cm = floatArrayOf(
            0.8633f, -0.3014f, -0.1058f,
            -0.5088f, 1.3245f, 0.1460f,
            -0.1426f, 0.2556f, 0.5118f
        )
        val neutral = floatArrayOf(0.455f, 1.0f, 0.559f)
        val pixel = packMsbPerRow(listOf(intArrayOf(100, 200), intArrayOf(300, 400)), 12)

        val withFm = buildDng(
            width = 2, height = 2, bits = 12, pixelData = pixel, whiteLevel = 4095,
            neutral = neutral, colorMatrix = cm, forwardMatrix = fm
        )
        val frameFm = DngDecoder.parseHighBitDepthDng(withFm, 0, null)!!
        assertArrayEquals(ColorScience.computeCameraToLinearSrgbFromForwardMatrix(fm), frameFm.colorMatrix, 1e-4f)
        // Near-identity sRGB transform for this device, not the inverted-matrix fallback.
        assertEquals(1f, frameFm.colorMatrix[0], 0.03f)
        assertEquals(1f, frameFm.colorMatrix[4], 0.03f)
        assertEquals(1f, frameFm.colorMatrix[8], 0.03f)

        val withoutFm = buildDng(
            width = 2, height = 2, bits = 12, pixelData = pixel, whiteLevel = 4095,
            neutral = neutral, colorMatrix = cm
        )
        val frameCm = DngDecoder.parseHighBitDepthDng(withoutFm, 0, null)!!
        assertArrayEquals(
            ColorScience.computeCameraToLinearSrgb(cm, ColorScience.ILLUMINANT_D65, neutral),
            frameCm.colorMatrix,
            1e-4f
        )
        assertTrue(abs(frameCm.colorMatrix[0] - frameFm.colorMatrix[0]) > 0.2f)
    }

    /** Minimal 4-component SOF3 stream (one DHT, predictor 1) with constant per-component values. */
    private fun lossless4Comp(width: Int, height: Int, values: IntArray, precision: Int = 12): ByteArray {
        fun category(diff: Int): Pair<Int, Int> {
            if (diff == 0) return 0 to 0
            for (ssss in 1..15) {
                val maxV = (1 shl ssss) - 1
                if (diff in (1 shl (ssss - 1))..maxV) return ssss to diff
                if (diff in -maxV..-(1 shl (ssss - 1))) return ssss to (diff + maxV)
            }
            throw IllegalArgumentException("diff out of range: $diff")
        }
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }
        out.write(0xFF); out.write(0xD8) // SOI
        // DHT: symbols 0..16 at code length 5 (one table)
        out.write(0xFF); out.write(0xC4)
        u16(2 + 1 + 16 + 17)
        out.write(0)
        for (len in 1..16) out.write(if (len == 5) 17 else 0)
        for (sym in 0..16) out.write(sym)
        // SOF3, 4 components
        out.write(0xFF); out.write(0xC3)
        u16(8 + 3 * 4)
        out.write(precision); u16(height); u16(width); out.write(4)
        for (c in 0 until 4) { out.write(c + 1); out.write(0x11); out.write(0) }
        // SOS with all 4 components, predictor 1
        out.write(0xFF); out.write(0xDA)
        u16(6 + 2 * 4)
        out.write(4)
        for (c in 0 until 4) { out.write(c + 1); out.write(0) }
        out.write(1); out.write(0); out.write(0)
        // DPCM bitstream: first pixel has init predictor 2^(P-1); the rest are zero diffs.
        val init = 1 shl (precision - 1)
        val diffs = ArrayList<Int>()
        for (c in 0 until 4) diffs.add(values[c] - init)
        repeat(width * height - 1) { repeat(4) { diffs.add(0) } }
        var acc = 0
        var nBits = 0
        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                acc = (acc shl 1) or ((value shr i) and 1)
                nBits++
                if (nBits == 8) {
                    out.write(acc and 0xFF)
                    if ((acc and 0xFF) == 0xFF) out.write(0)
                    acc = 0; nBits = 0
                }
            }
        }
        for (d in diffs) {
            val (ssss, v) = category(d)
            writeBits(ssss, 5)
            if (ssss in 1..15) writeBits(v, ssss)
        }
        if (nBits > 0) writeBits((1 shl (8 - nBits)) - 1, 8 - nBits)
        out.write(0xFF); out.write(0xD9) // EOI
        return out.toByteArray()
    }

    @Test
    fun fourComponentLosslessEdgeTileAggregatesTruncatedSof() {
        // F-04: an edge tile's SOF3 is smaller than chunkW/2 x chunkH/2 (here 3x2 for an 8x8 tile).
        // 2x2 blocks must still be aggregated using the actual SOF dimensions.
        val tileStream = lossless4Comp(3, 2, intArrayOf(100, 200, 300, 400))
        val dng = buildDng(
            width = 5, height = 4, bits = 12,
            pixelData = tileStream,
            stripByteCount = tileStream.size,
            whiteLevel = 4095,
            tiled = true, tileWidth = 8, tileHeight = 8,
            compression = 7, samplesPerPixel = 4
        )
        val frame = DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)!!
        assertEquals(5, frame.width)
        assertEquals(4, frame.height)
        assertEquals(12, frame.bitDepth)
        val expected = intArrayOf(
            100, 200, 100, 200, 100,
            300, 400, 300, 400, 300,
            100, 200, 100, 200, 100,
            300, 400, 300, 400, 300
        )
        assertArrayEquals(expected, frame.bayerData!!.map { it.toInt() and 0xFFFF }.toIntArray())
    }

    @Test
    fun uncompressed8BitBayerDecodesInsteadOfBlackFrame() {
        // F-05: 8-bit uncompressed DNG used to hit `else -> return 0` (silent black frame).
        val pixels = byteArrayOf(0, 127, -1, 1, 64, -128)
        val dng = buildDng(width = 3, height = 2, bits = 8, pixelData = pixels, whiteLevel = 255)
        val frame = DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)!!
        assertEquals(8, frame.bitDepth)
        assertEquals(255f, frame.whiteLevel, 1e-4f)
        assertArrayEquals(
            intArrayOf(0, 127, 255, 1, 64, 128),
            frame.bayerData!!.map { it.toInt() and 0xFFFF }.toIntArray()
        )
    }

    @Test
    fun unsupportedBitDepthFailsLoudly() {
        // F-05: unsupported depths must throw so callers fall back to ImageDecoder.
        val dng = buildDng(width = 2, height = 2, bits = 9, pixelData = ByteArray(8))
        val ex = assertThrows(IllegalStateException::class.java) {
            DngDecoder.parseHighBitDepthDng(dng, fallbackRotation = 0, savedPath = null)
        }
        assertTrue(ex.message!!.contains("Unsupported DNG BitsPerSample"))
    }

    @Test
    fun isoTagIsExposedOnFrameAndReadableWithoutDecoding() {
        val rows = listOf(intArrayOf(100, 200), intArrayOf(300, 400))
        val dng = buildDng(width = 2, height = 2, bits = 12, pixelData = packMsbPerRow(rows, 12), whiteLevel = 4095, iso = 1000)
        val frame = DngDecoder.parseHighBitDepthDng(dng, 0, null)!!
        assertEquals(1000, frame.iso)
        assertEquals(1000, DngDecoder.readDngIso(dng))
        val noIso = buildDng(width = 2, height = 2, bits = 12, pixelData = packMsbPerRow(rows, 12), whiteLevel = 4095)
        assertNull(DngDecoder.readDngIso(noIso))
    }

    @Test
    fun cfaPatternBytesDecodeToEnum() {
        assertEquals(CfaPattern.RGGB, DngDecoder.decodeCfaPattern(byteArrayOf(0, 1, 1, 2)))
        assertEquals(CfaPattern.GRBG, DngDecoder.decodeCfaPattern(byteArrayOf(1, 0, 2, 1)))
        assertEquals(CfaPattern.GBRG, DngDecoder.decodeCfaPattern(byteArrayOf(1, 2, 0, 1)))
        assertEquals(CfaPattern.BGGR, DngDecoder.decodeCfaPattern(byteArrayOf(2, 1, 1, 0)))
        // 8-byte EXIF-style CFAPattern with 2x2 header
        assertEquals(CfaPattern.BGGR, DngDecoder.decodeCfaPattern(byteArrayOf(0, 2, 0, 2, 2, 1, 1, 0)))
        assertEquals(CfaPattern.RGGB, DngDecoder.decodeCfaPattern(null))
        assertEquals(CfaPattern.RGGB, DngDecoder.decodeCfaPattern(byteArrayOf(9, 9)))
    }
}
