package com.silverlab.film.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure JVM helpers for the 16-bit export path (roadmap 1.2).
 *
 * The GLES pipeline renders the final frame into an RGBA16F framebuffer and reads it back as
 * float (or half-float) RGBA. These helpers quantize the display-referred [0, 1] RGB values to
 * big-endian unsigned 16-bit samples for PNG (color type 2, bit depth 16) and TIFF (16-bit RGB).
 */
/** Receives tightly packed big-endian RGB16 rows (width * future rows * 6 bytes, top row first). */
fun interface Rgb16StripSink {
    fun onStrip(rgb16Be: ByteArray, width: Int, height: Int, rows: Int)
}

internal object Rgb16Pack {

    /** Quantizes a clamped [0, 1] float to unsigned 16-bit (round-half-up, NaN -> 0). */
    fun toU16(v: Float): Int {
        if (v.isNaN() || v <= 0f) return 0
        if (v >= 1f) return 65535
        return (v * 65535f + 0.5f).toInt().coerceIn(0, 65535)
    }

    /**
     * Converts a native-order RGBA float buffer (width * rows * 4 floats) into tightly packed
     * big-endian RGB16 rows: rowBytes = width * 6, R then G then B per pixel, top row first.
     */
    fun rgbaFloatsToRgb16Be(src: ByteBuffer, width: Int, rows: Int, dst: ByteArray) {
        val need = width * rows * 6
        require(dst.size >= need) { "dst too small: ${dst.size} < $need" }
        val fb = src.duplicate().order(ByteOrder.nativeOrder())
        fb.rewind()
        var p = 0
        val pixels = width * rows
        for (i in 0 until pixels) {
            val r = toU16(fb.float)
            val g = toU16(fb.float)
            val b = toU16(fb.float)
            fb.float // skip alpha
            dst[p++] = (r ushr 8).toByte()
            dst[p++] = r.toByte()
            dst[p++] = (g ushr 8).toByte()
            dst[p++] = g.toByte()
            dst[p++] = (b ushr 8).toByte()
            dst[p++] = b.toByte()
        }
    }

    /** Converts a native-order RGBA half-float buffer (width * rows * 4 shorts) into RGB16 big-endian bytes. */
    fun rgbaHalvesToRgb16Be(src: ByteBuffer, width: Int, rows: Int, dst: ByteArray) {
        val need = width * rows * 6
        require(dst.size >= need) { "dst too small: ${dst.size} < $need" }
        val sb = src.duplicate().order(ByteOrder.nativeOrder())
        sb.rewind()
        var p = 0
        val pixels = width * rows
        for (i in 0 until pixels) {
            val r = toU16(halfToFloat(sb.short.toInt() and 0xFFFF))
            val g = toU16(halfToFloat(sb.short.toInt() and 0xFFFF))
            val b = toU16(halfToFloat(sb.short.toInt() and 0xFFFF))
            sb.short // skip alpha
            dst[p++] = (r ushr 8).toByte()
            dst[p++] = r.toByte()
            dst[p++] = (g ushr 8).toByte()
            dst[p++] = g.toByte()
            dst[p++] = (b ushr 8).toByte()
            dst[p++] = b.toByte()
        }
    }

    /** Converts an RGBA8 strip (4 bytes per pixel) into RGB16 big-endian bytes (value * 257). */
    fun rgba8ToRgb16Be(src: ByteBuffer, width: Int, rows: Int, dst: ByteArray) {
        val need = width * rows * 6
        require(dst.size >= need) { "dst too small: ${dst.size} < $need" }
        val bb = src.duplicate().order(ByteOrder.nativeOrder())
        bb.rewind()
        var p = 0
        val pixels = width * rows
        for (i in 0 until pixels) {
            val r = (bb.get().toInt() and 0xFF) * 257
            val g = (bb.get().toInt() and 0xFF) * 257
            val b = (bb.get().toInt() and 0xFF) * 257
            bb.get() // skip alpha
            dst[p++] = (r ushr 8).toByte()
            dst[p++] = r.toByte()
            dst[p++] = (g ushr 8).toByte()
            dst[p++] = g.toByte()
            dst[p++] = (b ushr 8).toByte()
            dst[p++] = b.toByte()
        }
    }

    /**
     * Reverses the order of [rows] rows of [rowBytes] bytes each inside [buf] (in place).
     * GL reads rows bottom-up while PNG/TIFF expect the top row first.
     */
    fun reverseRowsInPlace(buf: ByteArray, rowBytes: Int, rows: Int) {
        if (rows <= 1) return
        val tmp = ByteArray(rowBytes)
        var a = 0
        var b = rows - 1
        while (a < b) {
            val offA = a * rowBytes
            val offB = b * rowBytes
            System.arraycopy(buf, offA, tmp, 0, rowBytes)
            System.arraycopy(buf, offB, buf, offA, rowBytes)
            System.arraycopy(tmp, 0, buf, offB, rowBytes)
            a++
            b--
        }
    }

    /** IEEE 754 binary16 (half float) bit pattern -> float. */
    fun halfToFloat(h: Int): Float {
        val sign = if (h and 0x8000 != 0) -1f else 1f
        val exp = (h ushr 10) and 0x1F
        val mant = h and 0x3FF
        return when (exp) {
            0 -> {
                if (mant == 0) sign * 0f
                else sign * (mant / 1024f) * Math.pow(2.0, -14.0).toFloat()
            }
            31 -> if (mant == 0) sign * Float.POSITIVE_INFINITY else Float.NaN
            else -> sign * (1f + mant / 1024f) * Math.pow(2.0, (exp - 15).toDouble()).toFloat()
        }
    }
}
