package com.silverlab.film.raw

import java.nio.ByteBuffer

/**
 * Verifies one self-contained DNG SOF3 strip (T.81 A.5, Annex B/C/H).
 * It never pads a short scan or guesses a table. The ordinary DNG decoder
 * deliberately has a wider/different compatibility contract and is not called here.
 */
internal object StrictLosslessStrip {
    enum class Stage { BOUNDS, MARKER, FRAME, TABLE, SCAN, ENTROPY, CODE_RANGE, END, LEGACY_MISMATCH }
    class Rejected(val stage: Stage) : RuntimeException(null, null, false, false)
    private fun deny(stage: Stage): Nothing = throw Rejected(stage)

    fun interface Sink { fun sample(x: Int, y: Int, code: Int) }

    fun walk(
        data: ByteBuffer, offset: Int, length: Int, width: Int, height: Int, precision: Int,
        rowA: IntArray, rowB: IntArray, checkActive: () -> Unit, sink: Sink
    ) = walkBytes(Bytes(data), offset, length, width, height, precision, rowA, rowB, checkActive, sink)

    internal const val CACHE_BYTES = 32 * 1024

    /** Same decoder, one read-only strip window, never a materialized payload. */
    fun walkPositional(
        source: PtcReadAt, offset: Long, length: Int, width: Int, height: Int, precision: Int,
        rowA: IntArray, rowB: IntArray, checkActive: () -> Unit, sink: Sink,
    ) {
        if (offset < 0 || length < 4 || offset > source.size - length) deny(Stage.BOUNDS)
        walkBytes(Bytes(null, StripCache(source, offset, length, checkActive)), 0, length,
            width, height, precision, rowA, rowB, checkActive, sink)
    }

    private class Bytes(val buffer: ByteBuffer?, val cache: StripCache? = null) {
        val limit = buffer?.limit() ?: checkNotNull(cache).length
        fun u8(i: Int): Int = (if (buffer != null) buffer.get(i) else checkNotNull(cache).get(i)).toInt() and 255
    }

    private class StripCache(
        val source: PtcReadAt, val start: Long, val length: Int, val check: () -> Unit,
    ) {
        private val bytes = ByteArray(minOf(CACHE_BYTES,length))
        private var first = -1
        private var end = -1
        private var lookBehindAt = -1
        private var lookBehind: Byte = 0
        fun get(at: Int): Byte {
            if (at == lookBehindAt && at >= 0) return lookBehind
            if (at !in first until end) {
                check()
                if (at !in 0 until length) deny(Stage.BOUNDS)
                // Align to strip-relative blocks. The final read ends at the
                // declared strip boundary, never at the following file block.
                val aligned = at and -CACHE_BYTES
                val count = minOf(bytes.size,length-aligned)
                // ensure() can peek through a chunk edge at FF, then
                // finish() consumes that same FF. Keep one look-behind so
                // a marker on the boundary cannot reread two whole chunks.
                val previous = aligned-1
                lookBehindAt = if (previous in first until end) previous else -1
                if (lookBehindAt >= 0) lookBehind = bytes[previous-first]
                source.readFully(start + aligned,bytes,count)
                first = aligned
                end = aligned + count
                check()
            }
            return bytes[at-first]
        }
    }

    private fun walkBytes(
        data: Bytes, offset: Int, length: Int, width: Int, height: Int, precision: Int,
        rowA: IntArray, rowB: IntArray, checkActive: () -> Unit, sink: Sink,
    ) {
        if (width !in 2..32768 || height !in 1..32768 || precision !in setOf(10, 12, 14, 16) ||
            rowA.size != width || rowB.size != width || rowA === rowB ||
            offset < 0 || length < 4 || offset.toLong() + length > data.limit
        ) deny(Stage.BOUNDS)
        val end = offset + length
        fun u8(i: Int) = data.u8(i)
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        if (u16(offset) != 0xFFD8) deny(Stage.MARKER)

        val tables = arrayOfNulls<Huffman>(4)
        var component: Int? = null
        var pos = offset + 2
        var headerSegments = 0
        while (pos + 4 <= end) {
            checkActive()
            if (++headerSegments > 64 || u8(pos++) != 255) deny(Stage.MARKER)
            // Bounded JPEG fill bytes before a marker. No resynchronization search.
            var fill = 0
            while (pos < end && u8(pos) == 255) {
                pos++
                if (++fill > 32) deny(Stage.MARKER)
            }
            if (pos + 3 > end) deny(Stage.MARKER)
            val marker = u8(pos++)
            val lengthField = u16(pos)
            if (lengthField < 2 || lengthField > end - pos) deny(Stage.MARKER)
            val payload = pos + 2
            val segmentEnd = pos + lengthField
            when (marker) {
                0xC3 -> {
                    if (component != null || lengthField != 11 || u8(payload) != precision ||
                        u16(payload + 1) != height || u16(payload + 3) != width ||
                        u8(payload + 5) != 1 || u8(payload + 7) != 0x11 ||
                        u8(payload + 8) != 0
                    ) deny(Stage.FRAME)
                    component = u8(payload + 6)
                }
                0xC4 -> {
                    var p = payload
                    if (segmentEnd - p < 18) deny(Stage.TABLE)
                    while (p < segmentEnd) {
                        if (segmentEnd - p < 18) deny(Stage.TABLE)
                        val index = u8(p++)
                        if (index !in 0..3 || tables[index] != null) deny(Stage.TABLE)
                        val lengths = IntArray(17)
                        var count = 0
                        for (n in 1..16) { lengths[n] = u8(p++); count += lengths[n] }
                        if (count !in 1..17 || count > segmentEnd - p) deny(Stage.TABLE)
                        val symbols = IntArray(count) { u8(p++) }
                        var present = 0
                        for (code in symbols) {
                            if (code > 16 || present and (1 shl code) != 0) deny(Stage.TABLE)
                            present = present or (1 shl code)
                        }
                        tables[index] = Huffman(lengths, symbols)
                    }
                }
                0xDA -> {
                    val id = component ?: deny(Stage.FRAME)
                    if (lengthField != 8 || u8(payload) != 1 || u8(payload + 1) != id ||
                        u8(payload + 4) != 0 || u8(payload + 5) != 0
                    ) deny(Stage.SCAN)
                    val selectors = u8(payload + 2)
                    if (selectors and 15 != 0 || (selectors ushr 4) !in 0..3) deny(Stage.SCAN)
                    val table = tables[selectors ushr 4] ?: deny(Stage.TABLE)
                    val predictor = u8(payload + 3)
                    if (predictor !in 1..7) deny(Stage.SCAN)
                    decode(data, segmentEnd, end, width, height, precision, predictor, table,
                        rowA, rowB, checkActive, sink)
                    return
                }
                // Application and comment segments carry no sample values in this profile.
                in 0xE0..0xEF, 0xFE -> Unit
                else -> deny(Stage.MARKER) // Other SOF, DRI/restarts, DNL, duplicate SOI, etc.
            }
            pos = segmentEnd
        }
        deny(Stage.SCAN)
    }

    private class Huffman(lengths: IntArray, val symbols: IntArray) {
        val first = IntArray(17)
        val last = IntArray(17) { -1 }
        val base = IntArray(17)
        val fast = IntArray(256)

        init {
            var code = 0
            var k = 0
            for (n in 1..16) {
                first[n] = code
                base[n] = k - code
                val count = lengths[n]
                // Annex C excludes an all-ones code. It is reserved against fill bits.
                if (count > 0 && code + count >= (1 shl n)) deny(Stage.TABLE)
                if (count > 0) last[n] = code + count - 1
                repeat(count) {
                    val symbol = symbols[k++]
                    if (n <= 8) {
                        val shift = 8 - n
                        val index = code shl shift
                        fast.fill((n shl 8) or symbol, index, index + (1 shl shift))
                    }
                    code++
                }
                code = code shl 1
            }
        }

        fun get(reader: Entropy): Int {
            if (reader.ensure(8)) {
                val hit = fast[reader.peek(8)]
                if (hit != 0) {
                    reader.drop(hit ushr 8)
                    return hit and 255
                }
            }
            var code = 0
            for (n in 1..16) {
                code = (code shl 1) or reader.read(1)
                if (code >= first[n] && code <= last[n]) return symbols[code + base[n]]
            }
            deny(Stage.ENTROPY)
        }
    }

    private class Entropy(val input: Bytes, var pos: Int, val end: Int) {
        private var bits = 0
        private var accumulator = 0
        private fun u8(i: Int) = input.u8(i)

        fun ensure(n: Int): Boolean {
            while (bits < n && pos < end) {
                val b = u8(pos)
                if (b == 255) {
                    if (pos + 1 >= end || u8(pos + 1) != 0) break
                    pos += 2 // FF00 represents an entropy data byte FF.
                } else pos++
                accumulator = (accumulator shl 8) or b
                bits += 8
            }
            return bits >= n
        }

        fun peek(n: Int) = (accumulator ushr (bits - n)) and ((1 shl n) - 1)
        fun drop(n: Int) { bits -= n }
        fun read(n: Int): Int {
            if (!ensure(n)) deny(Stage.ENTROPY)
            return peek(n).also { drop(n) }
        }

        fun finish() {
            // Only a partial byte of all-ones can remain; no extra coded symbols,
            // second scan, restart, missing EOI, or trailing bytes are accepted.
            if (bits > 7 || (bits > 0 && peek(bits) != (1 shl bits) - 1)) deny(Stage.END)
            if (pos >= end || u8(pos++) != 255) deny(Stage.END)
            var fill = 0
            while (pos < end && u8(pos) == 255) {
                pos++
                if (++fill > 32) deny(Stage.END)
            }
            if (end - pos != 1 || u8(pos) != 0xD9) deny(Stage.END)
        }
    }

    private fun decode(
        data: Bytes, start: Int, end: Int, width: Int, height: Int, precision: Int, predictor: Int,
        table: Huffman, rowA: IntArray, rowB: IntArray, checkActive: () -> Unit, sink: Sink
    ) {
        val input = Entropy(data, start, end)
        val maximum = (1 shl precision) - 1
        var previous = rowA
        var current = rowB
        for (y in 0 until height) {
            checkActive()
            for (x in 0 until width) {
                val category = table.get(input)
                val diff = when (category) {
                    0 -> 0
                    16 -> -32768 // T.81 H.1.2.2 and Adobe DNG >= 1.1: no magnitude bits.
                    else -> {
                        val v = input.read(category)
                        if (v < (1 shl (category - 1))) v - ((1 shl category) - 1) else v
                    }
                }
                val pred = when {
                    x == 0 && y == 0 -> 1 shl (precision - 1)
                    y == 0 -> current[x - 1]
                    x == 0 -> previous[x]
                    else -> {
                        val a = current[x - 1]
                        val b = previous[x]
                        val c = previous[x - 1]
                        when (predictor) {
                            1 -> a
                            2 -> b
                            3 -> c
                            4 -> a + b - c
                            5 -> a + ((b - c) shr 1)
                            6 -> b + ((a - c) shr 1)
                            else -> (a + b) shr 1
                        }
                    }
                }
                val value = (pred + diff) and 0xFFFF
                if (value > maximum) deny(Stage.CODE_RANGE)
                current[x] = value
                sink.sample(x, y, value)
            }
            val swap = previous
            previous = current
            current = swap
        }
        input.finish()
    }
}
