package com.silverlab.film.raw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Builds minimal SOF3 (ITU-T T.81 Annex H) lossless JPEG streams to exercise the DNG tile decoder.
 * A single DHT with 17 symbols (0..16) at code length 5 is used, so the 5-bit Huffman code of a
 * difference category equals the category itself.
 */
class LosslessJpegDecoderTest {

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var acc = 0
        private var nBits = 0

        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                acc = (acc shl 1) or ((value shr i) and 1)
                nBits++
                if (nBits == 8) {
                    out.write(acc and 0xFF)
                    if ((acc and 0xFF) == 0xFF) out.write(0x00) // JPEG byte stuffing
                    acc = 0
                    nBits = 0
                }
            }
        }

        fun finish(): ByteArray {
            if (nBits > 0) {
                val pad = 8 - nBits
                writeBits((1 shl pad) - 1, pad) // pad with 1 bits
            }
            return out.toByteArray()
        }
    }

    /** Returns (category SSSS, appended bits value) for a DPCM difference. */
    private fun category(diff: Int): Pair<Int, Int> {
        if (diff == 0) return 0 to 0
        if (diff == 32768) return 16 to 0
        for (ssss in 1..15) {
            val maxV = (1 shl ssss) - 1
            if (diff in (1 shl (ssss - 1))..maxV) return ssss to diff
            if (diff in -maxV..-(1 shl (ssss - 1))) return ssss to (diff + maxV)
        }
        throw IllegalArgumentException("diff out of range: $diff")
    }

    private fun dhtSegment(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(0xFF); b.write(0xC4)
        val len = 2 + 1 + 16 + 17
        b.write((len shr 8) and 0xFF); b.write(len and 0xFF)
        b.write(0x00) // DC table 0
        for (lenIndex in 1..16) b.write(if (lenIndex == 5) 17 else 0)
        for (sym in 0..16) b.write(sym)
        return b.toByteArray()
    }

    private fun buildStream(
        width: Int,
        height: Int,
        precision: Int,
        diffs: List<Int>,
        includeDht: Boolean,
        predictor: Int = 1
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(0xD8) // SOI
        if (includeDht) out.write(dhtSegment())

        // SOF3: length = 8 + 3 * Nf
        out.write(0xFF); out.write(0xC3)
        val sofLen = 8 + 3
        out.write((sofLen shr 8) and 0xFF); out.write(sofLen and 0xFF)
        out.write(precision)
        out.write((height shr 8) and 0xFF); out.write(height and 0xFF)
        out.write((width shr 8) and 0xFF); out.write(width and 0xFF)
        out.write(1) // Nf
        out.write(1); out.write(0x11); out.write(0) // component id, sampling, Tq

        // SOS: length = 6 + 2 * Ns
        out.write(0xFF); out.write(0xDA)
        val sosLen = 6 + 2
        out.write((sosLen shr 8) and 0xFF); out.write(sosLen and 0xFF)
        out.write(1) // Ns
        out.write(1); out.write(0) // Cs, Td/Ta
        out.write(predictor) // Ss (predictor selection)
        out.write(0) // Se
        out.write(0) // Ah/Al (point transform = 0)

        val bw = BitWriter()
        for (d in diffs) {
            val (ssss, v) = category(d)
            bw.writeBits(ssss, 5)
            if (ssss in 1..15) bw.writeBits(v, ssss)
        }
        out.write(bw.finish())
        out.write(0xFF); out.write(0xD9) // EOI
        return out.toByteArray()
    }

    private fun decodeSamples(data: ByteArray, tables: ByteArray? = null): IntArray {
        val tile = LosslessJpegDecoder.decode(data, 0, data.size, tables)
        return IntArray(tile.samples.size) { tile.samples[it].toInt() and 0xFFFF }
    }

    @Test
    fun precision12WrapsModulo4096Not65536() {
        // First pixel predicts 2^(P-1) = 2048, diff 0 -> 2048. Second pixel diff +2048 -> 4096 wraps to 0.
        val data = buildStream(2, 1, 12, listOf(0, 2048), includeDht = true)
        val tile = LosslessJpegDecoder.decode(data, 0, data.size)
        assertEquals(2, tile.sofWidth)
        assertEquals(1, tile.sofHeight)
        assertEquals(1, tile.numComponents)
        assertEquals(12, tile.precision)
        assertArrayEquals(intArrayOf(2048, 0), decodeSamples(data))
    }

    @Test
    fun precision14WrapsModulo16384() {
        val data = buildStream(2, 1, 14, listOf(0, 8192), includeDht = true)
        assertArrayEquals(intArrayOf(8192, 0), decodeSamples(data))
    }

    @Test
    fun negativeDifferencesAccumulateThroughPredictor1() {
        val data = buildStream(3, 1, 12, listOf(0, -100, 2047), includeDht = true)
        assertArrayEquals(intArrayOf(2048, 1948, 3995), decodeSamples(data))
    }

    @Test
    fun jpegTablesFromTag347SupplyHuffmanTables() {
        val tileOnly = buildStream(2, 1, 12, listOf(0, 2048), includeDht = false)
        // DNG JPEGTables blob: SOI + DHT + EOI
        val dht = dhtSegment()
        val tables = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + dht + byteArrayOf(0xFF.toByte(), 0xD9.toByte())

        assertArrayEquals(intArrayOf(2048, 0), decodeSamples(tileOnly, tables))

        assertThrows(IllegalStateException::class.java) {
            LosslessJpegDecoder.decode(tileOnly, 0, tileOnly.size, null)
        }
    }

    @Test
    fun malformedStreamsAreRejected() {
        val valid = buildStream(2, 1, 12, listOf(0, 2048), includeDht = true)
        assertThrows(IllegalArgumentException::class.java) {
            LosslessJpegDecoder.decode(byteArrayOf(1, 2, 3), 0, 3)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LosslessJpegDecoder.decode(valid, 0, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LosslessJpegDecoder.decode(valid, -1, 4)
        }
        assertThrows(IllegalStateException::class.java) {
            LosslessJpegDecoder.decode(valid, 0, 6) // SOI only, no SOF3/SOS
        }
        // Unsupported precision: SOI(2) + DHT(2 marker + 2 len + 1 + 16 + 17 = 38) + SOF3 marker(2) + len(2) = index 44
        val badPrecision = buildStream(2, 1, 12, listOf(0, 0), includeDht = true)
        badPrecision[44] = 1
        assertThrows(IllegalStateException::class.java) {
            LosslessJpegDecoder.decode(badPrecision, 0, badPrecision.size)
        }
    }
}
