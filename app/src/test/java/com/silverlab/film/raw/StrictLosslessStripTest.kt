package com.silverlab.film.raw

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class StrictLosslessStripTest {
    private val w = 19
    private val h = 17
    private val rows = 7
    private data class Jpeg(val bytes: ByteArray, val categories16: Int, val stuffed: Int)
    private data class Tag(val id: Int, val type: Int, val count: Int, val value: ByteArray)

    // Independent writer uses forward DPCM, then parses its bit string as octets;
    // no shared predictor/Huffman/entropy code from either decoder.
    private fun encode(
        input: IntArray, width: Int, height: Int, precision: Int, prediction: Int,
        longCodes: Boolean = false, changes: String? = null
    ): Jpeg {
        val coded = StringBuilder()
        val size = if (longCodes) 10 else 5
        var wide = 0
        fun bits(v: Int, n: Int) { coded.append(v.toString(2).padStart(n, '0')) }
        for (i in input.indices) {
            val (x, y) = (i % width) to (i / width)
            val expected = if (i == 0) 1 shl (precision - 1) else if (y == 0) input[i - 1]
                else if (x == 0) input[i - width] else {
                    val l = input[i - 1]; val u = input[i - width]; val a = input[i - width - 1]
                    listOf(l, u, a, l + u - a, l + Math.floorDiv(u - a, 2),
                        u + Math.floorDiv(l - a, 2), (l + u) / 2)[prediction - 1]
                }
            val d = (input[i] - expected).toShort().toInt()
            val category = if (d == 0) 0 else Integer.SIZE - Integer.numberOfLeadingZeros(abs(d))
            bits(category, size)
            if (category == 16) wide++ else if (category != 0) {
                bits(d + if (d < 0) (1 shl category) - 1 else 0, category)
            }
        }
        while (coded.length % 8 != 0) coded.append('1')
        val stream = ByteArrayOutputStream()
        fun u16(v: Int) { stream.write(v ushr 8); stream.write(v and 255) }
        fun segment(id: Int, bytes: ByteArray) {
            u16(0xFF00 or id); u16(2 + bytes.size); stream.write(bytes)
        }
        u16(0xFFD8)
        val frame = ByteBuffer.allocate(9).put((if (changes == "other precision") precision + 1 else precision).toByte())
            .putShort(height.toShort()).putShort((if (changes == "short SOF") width - 1 else width).toShort())
            .put(1).put(7).put(0x11).put(0).array()
        segment(if (changes == "lossy") 0xC0 else 0xC3, frame)
        val dht = ByteArray(34)
        dht[0] = 2
        dht[size] = 17
        for (i in 0..16) dht[17 + i] = i.toByte()
        if (changes == "noncanonical DHT") { dht[size] = 15; dht[1] = 2 }
        segment(0xC4, dht)
        if (changes == "DRI") segment(0xDD, byteArrayOf(0, 1))
        segment(0xDA, byteArrayOf(1, (if (changes == "wrong component") 3 else 7).toByte(),
            (if (changes == "missing table") 0 else 0x20).toByte(), prediction.toByte(), 0,
            (if (changes == "Pt") 1 else 0).toByte()))
        var stuffed = 0
        for (i in 0 until coded.length step 8) {
            if (changes == "incomplete scan" && i >= coded.length / 2) break
            val b = coded.substring(i, i + 8).toInt(2)
            stream.write(b)
            if (b == 255) { stream.write(0); stuffed++ }
        }
        if (changes != "no EOI") u16(0xFFD9)
        if (changes == "after EOI") stream.write(4)
        return Jpeg(stream.toByteArray(), wide, stuffed)
    }

    private fun writeTiff(
        samples: IntArray, precision: Int, prediction: Int, compressed: Boolean, order: ByteOrder,
        change: String? = null, nr: Pair<Int, Int>? = null
    ): ByteArray {
        fun tag(id: Int, int: Boolean, vararg v: Int): Tag {
            val b = ByteBuffer.allocate(v.size * (if (int) 4 else 2)).order(order)
            for (q in v) if (int) b.putInt(q) else b.putShort(q.toShort())
            return Tag(id, if (int) 4 else 3, v.size, b.array())
        }
        fun byte(id: Int, vararg v: Int) = Tag(id, 1, v.size, ByteArray(v.size) { v[it].toByte() })
        val chunks = (0 until h step rows).mapIndexed { i, y ->
            val nr = minOf(rows, h - y)
            val data = samples.copyOfRange(w * y, w * (y + nr))
            if (compressed) encode(data, w, nr, precision, prediction, changes = if (i == 2) change else null).bytes
            else if (precision == 16) {
                ByteBuffer.allocate(2 * data.size).order(order).apply {
                    for (v in data) putShort(v.toShort())
                }.array()
            } else {
                val b = ByteArrayOutputStream()
                for (yy in 0 until nr) {
                    val binary = data.sliceArray(w * yy until w * (yy + 1)).joinToString("") {
                        it.toString(2).padStart(precision, '0')
                    }
                    val padded = binary.padEnd((binary.length + 7) / 8 * 8, '0')
                    for (at in padded.indices step 8) b.write(padded.substring(at, at + 8).toInt(2))
                }
                b.toByteArray()
            }
        }
        val offsets = IntArray(chunks.size)
        var payload = 1536
        for ((i, chunk) in chunks.withIndex()) {
            offsets[i] = payload
            payload += chunk.size
            payload += payload % 2
        }
        val tags = mutableListOf(
            tag(254, true, 0), tag(256, true, w), tag(257, true, h), tag(258, false, precision),
            tag(259, false, if (compressed) 7 else 1), tag(262, false, 32803), tag(273, true, *offsets),
            tag(277, false, 1), tag(278, true, rows), tag(279, true, *chunks.map { it.size }.toIntArray()),
            tag(33421, false, 2, 2), byte(33422, 0, 1, 1, 2),
            byte(50706, 1, if (change == "old DNG") 0 else 4, 0, 0),
            tag(50713, false, 2, 2), tag(50714, false, 61, 73, 87, 91),
            tag(50717, true, (1 shl precision) - 73), tag(50829, true, 2, 2, h, w)
        )
        if (nr != null) {
            val encoded = ByteBuffer.allocate(8).order(order).putInt(nr.first).putInt(nr.second).array()
            tags.add(Tag(50935, 5, 1, encoded))
        }
        if (change == "sequence") tags.add(byte(52548, 1))
        if (change == "external tables") tags.add(byte(347, 0xFF, 0xD8, 0xFF, 0xD9))
        if (change == "interleaved rows") tags.add(tag(50975, true, 2))
        if (change == "opcodes") tags.add(byte(51008, 0, 0, 0, 0))
        if (change == "missing white") tags.removeAll { it.id == 50717 }
        val buffer = ByteBuffer.allocate(payload).order(order)
        val sig = if (order == ByteOrder.LITTLE_ENDIAN) 'I' else 'M'
        buffer.put(sig.code.toByte()).put(sig.code.toByte()).putShort(42).putInt(8).putShort(tags.size.toShort())
        var extra = 600
        for (t in tags.sortedBy(Tag::id)) {
            buffer.putShort(t.id.toShort()).putShort(t.type.toShort()).putInt(t.count)
            if (t.value.size <= 4) buffer.put(t.value).put(ByteArray(4 - t.value.size))
            else {
                buffer.putInt(extra)
                val pos = buffer.position()
                buffer.position(extra); buffer.put(t.value); extra += t.value.size; buffer.position(pos)
            }
        }
        buffer.putInt(0)
        for ((i, chunk) in chunks.withIndex()) { buffer.position(offsets[i]); buffer.put(chunk) }
        return buffer.array()
    }

    private fun codes(precision: Int): IntArray {
        val max = (1 shl precision) - 1
        val rng = java.util.Random(221419)
        return IntArray(w * h) { i ->
            when {
                i == 0 || i == 8 || i % 17 == 0 -> 0
                i % 19 == 0 || i == 61 -> max
                i % 13 == 0 -> 61
                else -> rng.nextInt(max + 1)
            }
        }
    }

    private fun decode(data: ByteArray) = checkNotNull(DngDecoder.parseHighBitDepthDng(data, 0, null))
    private fun measure(f: RawFrame, check: () -> Unit = {}) = RawCodeDiagnostic.read(
        f.width, f.height, f.bayerData!!, f.rawCodeLevels, check
    )

    @Test fun independentDpcmMatchesEveryWordAndHistogramAtAllDepthsAndPredictors() {
        for (depth in listOf(10, 12, 14, 16)) for (pred in 1..7) {
            val source = codes(depth)
            val order = if (pred % 2 == 0) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
            val packed = decode(writeTiff(source, depth, pred, false, order))
            val lossless = decode(writeTiff(source, depth, pred, true, order))
            assertTrue(lossless.rawCodeLevels is RawCodeLevels.LosslessPending)
            val known = (2 until h).flatMap { y -> (2 until w).map { x -> source[y * w + x].toShort() } }.toShortArray()
            assertArrayEquals(known, packed.bayerData)
            assertArrayEquals(known, lossless.bayerData)
            val a = measure(lossless) as RawCodeDiagnostic.Result.Measured
            val b = measure(packed) as RawCodeDiagnostic.Result.Measured
            assertEquals(RawCodeLevels.Origin.DNG_DECLARED, a.levels.origin)
            assertEquals(b.levels.white, a.levels.white)
            assertEquals(b.levels.black, a.levels.black)
            assertEquals(b.sites, a.sites)
        }
    }

    @Test fun sfrRequiresTheSameCompletedFilesProofAndDoesNotChangeHistogramEligibility() {
        val pattern = codes(12)
        fun frame(nr: Pair<Int, Int>?, change: String? = null, files: Boolean = true) =
            checkNotNull(DngDecoder.parseHighBitDepthDng(
                writeTiff(pattern, 12, 4, true, ByteOrder.BIG_ENDIAN, change, nr), 0, null,
                fromFilesForSfr = files
            ))

        val good = frame(0 to 1)
        assertTrue(good.rawCodeLevels is RawCodeLevels.LosslessPending)
        val accepted = measure(good) as RawCodeDiagnostic.Result.Measured
        val input = checkNotNull(accepted.levels.sfrInput)
        assertEquals(SlantedEdgeSfr.Refusal.SIZE, assertThrows(SlantedEdgeSfr.Refused::class.java) {
            input.patch(good.bayerData!!)
        }.reason)
        assertEquals(SlantedEdgeSfr.Refusal.SOURCE, assertThrows(SlantedEdgeSfr.Refused::class.java) {
            input.patch(good.bayerData!!.copyOf())
        }.reason)
        assertSame(input, (measure(good) as RawCodeDiagnostic.Result.Measured).levels.sfrInput)

        for (legacy in listOf(frame(null), frame(0 to 0), frame(1 to 2), frame(0 to 1, "sequence"),
                              frame(0 to 1, files = false))) {
            val levels = measure(legacy) as RawCodeDiagnostic.Result.Measured
            assertEquals(accepted.sites, levels.sites)
            assertNull(levels.levels.sfrInput)
        }
        val truncated = frame(0 to 1, "no EOI")
        assertEquals(RawCodeDiagnostic.Result.Declined(RawCodeLevels.Reason.STORAGE), measure(truncated))
    }

    @Test fun longHuffmanCodesByteStuffingAndSignedCategory16ReadExactlyAllSamples() {
        val source = codes(16)
        val stream = encode(source, w, h, 16, 4, longCodes = true)
        assertTrue(stream.categories16 > 0)
        assertTrue(stream.stuffed > 0)
        val output = IntArray(source.size)
        StrictLosslessStrip.walk(ByteBuffer.wrap(stream.bytes), 0, stream.bytes.size, w, h, 16,
            IntArray(w), IntArray(w), {}) { x, y, value -> output[y * w + x] = value }
        assertArrayEquals(source, output)
    }

    @Test fun permitsLegalWideDiffAtLowPrecisionWithoutMaskingAnImpossibleCode() {
        fun walk(a: IntArray): IntArray {
            val input = encode(a, 2, 2, 10, 4).bytes
            val out = IntArray(4)
            StrictLosslessStrip.walk(ByteBuffer.wrap(input), 0, input.size, 2, 2, 10,
                IntArray(2), IntArray(2), {}) { x, y, v -> out[y * 2 + x] = v }
            return out
        }
        val valid = intArrayOf(0, 1023, 1023, 1) // predictor 2046, category 11 at precision 10
        assertArrayEquals(valid, walk(valid))
        val denied = assertThrows(StrictLosslessStrip.Rejected::class.java) { walk(intArrayOf(1024, 0, 0, 0)) }
        assertEquals(StrictLosslessStrip.Stage.CODE_RANGE, denied.stage)
    }

    @Test fun refusesUnsupportedDeclarationsAndOrdinaryShortPhotostreamsWithoutGuessing() {
        val testCases = mapOf(
            "other precision" to StrictLosslessStrip.Stage.FRAME, "short SOF" to StrictLosslessStrip.Stage.FRAME,
            "lossy" to StrictLosslessStrip.Stage.MARKER, "noncanonical DHT" to StrictLosslessStrip.Stage.TABLE,
            "DRI" to StrictLosslessStrip.Stage.MARKER, "wrong component" to StrictLosslessStrip.Stage.SCAN,
            "missing table" to StrictLosslessStrip.Stage.TABLE, "Pt" to StrictLosslessStrip.Stage.SCAN,
            "no EOI" to StrictLosslessStrip.Stage.END, "after EOI" to StrictLosslessStrip.Stage.END,
            "incomplete scan" to StrictLosslessStrip.Stage.ENTROPY
        )
        for ((c, stage) in testCases) {
            val input = encode(codes(12), w, h, 12, 2, changes = c).bytes
            val denied = assertThrows(c, StrictLosslessStrip.Rejected::class.java) {
                StrictLosslessStrip.walk(ByteBuffer.wrap(input), 0, input.size, w, h, 12,
                    IntArray(w), IntArray(w), {}) { _, _, _ -> }
            }
            assertEquals(c, stage, denied.stage)
        }
        val order = ByteOrder.LITTLE_ENDIAN
        for (c in listOf("old DNG", "external tables", "interleaved rows", "opcodes", "missing white",
            "no EOI", "incomplete scan", "missing table", "short SOF")) {
            val f = decode(writeTiff(codes(12), 12, 2, true, order, c))
            assertTrue("Renderer still imports $c", f.bayerData != null)
            assertTrue("Diagnostic refuses $c", measure(f) is RawCodeDiagnostic.Result.Declined)
        }
    }

    @Test fun onlyOneFillPaddingAndARealEndMarkerAfterLastSample() {
        val codes = intArrayOf(512, 512, 512, 512)
        val valid = encode(codes, 2, 2, 10, 1).bytes // 4x5 entropy bits: four one-fill bits remain.
        fun walk(b: ByteArray): List<Int> {
            val out = mutableListOf<Int>()
            StrictLosslessStrip.walk(ByteBuffer.wrap(b), 0, b.size, 2, 2, 10,
                IntArray(2), IntArray(2), {}) { _, _, value -> out += value }
            return out
        }
        assertEquals(codes.toList(), walk(valid))
        val invalid = valid.copyOf().apply { this[lastIndex - 2] = (this[lastIndex - 2].toInt() and 0xFE).toByte() }
        val denied = assertThrows(StrictLosslessStrip.Rejected::class.java) { walk(invalid) }
        assertEquals(StrictLosslessStrip.Stage.END, denied.stage)
    }

    @Test fun mismatchedLegacyActiveCodeAndCancelledScanNeverProduceMeasurements() {
        val f = decode(writeTiff(codes(16), 16, 6, true, ByteOrder.BIG_ENDIAN))
        assertTrue(measure(f) is RawCodeDiagnostic.Result.Measured)
        val inexact = f.bayerData!!.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toShort() }
        assertTrue(measure(f.copy(bayerData = inexact)) is RawCodeDiagnostic.Result.Declined)
        val fresh = decode(writeTiff(codes(16), 16, 6, true, ByteOrder.BIG_ENDIAN))
        var checkpoints = 0
        assertThrows(kotlin.coroutines.cancellation.CancellationException::class.java) {
            measure(fresh) {
                if (++checkpoints == 13) throw kotlin.coroutines.cancellation.CancellationException("closed")
            }
        }
        assertEquals(13, checkpoints)
        assertTrue(measure(fresh) is RawCodeDiagnostic.Result.Measured)
        val misread = decode(writeTiff(codes(16), 16, 6, true, ByteOrder.BIG_ENDIAN))
        misread.bayerData!!.also { it[it.lastIndex] = (it.last().toInt() xor 1).toShort() }
        assertTrue(measure(misread) is RawCodeDiagnostic.Result.Declined)
    }
}
