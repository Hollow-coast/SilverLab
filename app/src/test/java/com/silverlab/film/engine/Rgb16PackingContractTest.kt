package com.silverlab.film.engine

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Rgb16PackingContractTest {
    private val native = ByteOrder.nativeOrder()
    private val other = if (native == ByteOrder.BIG_ENDIAN) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
    private val witness = 0xa5.toByte()

    // Reference models each FP32 rounding explicitly via an exact wider product/addition.
    // Code boundaries are the existing two-operation contract, not a double-precision quantizer.
    private fun u16Reference(v: Float): Int = when {
        !v.isNaN() && v >= 1f -> 65535
        v <= 0f || v.isNaN() -> 0
        else -> Math.floor(((v.toDouble() * 65535.0).toFloat().toDouble() + 0.5).toFloat().toDouble()).toInt()
    }

    private fun fromBinary16(bits: Int): Float {
        val exp = (bits and 0x7c00) ushr 10
        val fraction = bits and 1023
        val positive = when (exp) {
            0 -> Math.scalb(fraction.toDouble(), -24).toFloat()
            31 -> if (fraction == 0) Float.POSITIVE_INFINITY else Float.NaN
            else -> Math.scalb((1024 + fraction).toDouble(), exp - 25).toFloat()
        }
        return if ((bits and 0x8000) == 0) positive else -positive
    }

    private fun storeReference(out: ByteArray, offset: Int, v: Float) {
        val code = u16Reference(v)
        out[offset] = (code / 256).toByte()
        out[offset + 1] = (code % 256).toByte()
    }

    @Test
    fun allBinary16WordsKeepExactBigEndianFallbackCodesInEveryChannel() {
        val w = 257
        val h = 256
        val n = w * h
        val original = ByteBuffer.allocateDirect(n * 8 + 5).order(native)
        val expected = ByteArray(n * 6 + 17) { witness }
        for (i in 0 until n) {
            val words = intArrayOf(i and 65535, (i * 16381 + 77) and 65535, 65535 - (i and 65535))
            for (c in 0..2) {
                original.putShort(words[c].toShort())
                storeReference(expected, i * 6 + c * 2, fromBinary16(words[c]))
            }
            original.putShort((i xor 0xfc01).toShort())
        }
        original.limit(n * 8 + 3).position(3).mark()
        original.order(other)
        val actual = ByteArray(expected.size) { witness }
        Rgb16Pack.rgbaHalvesToRgb16Be(original, w, h, actual)
        assertArrayEquals(expected, actual)
        assertEquals(3, original.position())
        assertEquals(n * 8 + 3, original.limit())
        assertEquals(other, original.order())
        original.reset()
        assertEquals(3, original.position())
    }

    @Test
    fun floatBoundariesAndRandomWordsMatchIndependentRoundAndByteOrder() {
        val random = Random(0xB2042)
        val special = intArrayOf(
            0, Int.MIN_VALUE, 0x00000001, 0x80000001.toInt(), 0x007fffff, 0x807fffff.toInt(),
            0x00800000, 0x80800000.toInt(), 0x7f800000, 0xff800000.toInt(), 0x7f800001,
            0x7fc00000, 0xffc00042.toInt(), 0x3f800000, 0x3f800001, 0x3f7fffff
        )
        val w = 257
        val h = 520
        val n = w * h
        val source = ByteBuffer.allocateDirect(n * 16 + 7).order(native)
        val expect = ByteArray(n * 6 + 13) { witness }
        fun pixel(i: Int, rgb: FloatArray) {
            for (c in 0..2) {
                source.putInt(rgb[c].toRawBits())
                storeReference(expect, i * 6 + 2 * c, rgb[c])
            }
            source.putInt(random.nextInt())
        }
        for (i in 0 until n) {
            val rgb = when {
                i < special.size -> FloatArray(3) { Float.fromBits(special[(i + 5 * it) % special.size]) }
                i < special.size + 2 * 65535 -> {
                    val b = i - special.size
                    val k = b / 2
                    val mid = ((k + if (b % 2 == 0) 0.5 else 0.0) / 65535.0).toFloat()
                    floatArrayOf(Math.nextDown(mid), mid, Math.nextUp(mid))
                }
                else -> FloatArray(3) { Float.fromBits(random.nextInt()) }
            }
            pixel(i, rgb)
        }
        source.limit(n * 16 + 3).position(11).mark()
        source.order(other)
        val actual = ByteArray(expect.size) { witness }
        Rgb16Pack.rgbaFloatsToRgb16Be(source, w, h, actual, FloatArray(4 * w))
        assertEquals(11, source.position())
        assertEquals(n * 16 + 3, source.limit())
        assertEquals(other, source.order())
        source.reset()
        assertEquals(11, source.position())
        assertArrayEquals(expect, actual)
    }

    @Test
    fun hdAndOddDirectStripsKeepRowOrderAndDoNotTouchUnwrittenTail() {
        for (w in listOf(1, 257, 4656)) {
            val height = 3496
            val rows = Rgb16Pack.maxStripRows(w, height, 16)
            assertTrue(w.toLong() * rows * 16 <= 8L * 1024 * 1024)
            assertTrue(rows == 256 || rows * w * 16 + w * 16 > 8 * 1024 * 1024)
            val h = rows * 2 + 1
            val rgba = ByteBuffer.allocateDirect(w * rows * 16).order(native)
            val actual = ByteArray(w * rows * 6 + 9)
            val expected = actual.clone()
            val rowScratch = FloatArray(4 * w)
            Rgb16Pack.forEachTopDownStrip(h, rows) { top, count ->
                rgba.clear()
                actual.fill(witness)
                expected.fill(witness)
                for (row in 0 until count) {
                    for (x in 0 until w) {
                        val rgb = floatArrayOf((top + row + 7f) / (h + 8f), x.toFloat() / w, 0.5625f)
                        for (c in 0..2) {
                            rgba.putFloat(rgb[c])
                            storeReference(expected, 6 * (row * w + x) + 2 * c, rgb[c])
                        }
                        rgba.putInt(0x7f800001)
                    }
                }
                rgba.flip()
                Rgb16Pack.rgbaFloatsToRgb16Be(rgba.asReadOnlyBuffer(), w, count, actual, rowScratch)
                assertArrayEquals("width=$w firstRow=$top rows=$count", expected, actual)
            }
        }
        val heap = ByteBuffer.allocate(16).order(native)
        heap.putFloat(0.25f).putFloat(0.5f).putFloat(0.75f).putInt(-1).rewind()
        val expected = byteArrayOf(0x40, 0, 0x80.toByte(), 0, 0xbf.toByte(), 0xff.toByte())
        val actual = ByteArray(6)
        Rgb16Pack.rgbaFloatsToRgb16Be(heap, 1, 1, actual, FloatArray(4))
        assertArrayEquals(expected, actual)
        val invalid = runCatching { Rgb16Pack.rgbaFloatsToRgb16Be(heap, 1, 1, actual, FloatArray(3)) }
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
        assertArrayEquals(expected, actual)
        heap.limit(15).position(1)
        val err = runCatching { Rgb16Pack.rgbaFloatsToRgb16Be(heap, 1, 1, actual, FloatArray(4)) }.exceptionOrNull()
        assertTrue(err is BufferUnderflowException)
        assertEquals(15, heap.limit())
        assertEquals(1, heap.position())
    }
}
