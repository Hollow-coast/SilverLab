package com.silverlab.film.engine

import java.nio.BufferUnderflowException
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
    private fun channel(bytes: ByteArray, offset: Int): Int {
        val code = ((bytes[offset].toInt() and 255) shl 8) or (bytes[offset+1].toInt() and 255)
        return (code+128)/257
    }

    /** Opaque display preview, only the populated prefix of the last strip. */
    fun toPreview(rgb: ByteArray, count: Int, pixels: IntArray) {
        require(count in 0..minOf(pixels.size, rgb.size/6))
        for (i in 0 until count) {
            val p = i*6
            pixels[i] = (255 shl 24) or (channel(rgb,p) shl 16) or
                (channel(rgb,p+2) shl 8) or channel(rgb,p+4)
        }
    }


    /** Quantizes a clamped [0, 1] float to unsigned 16-bit (round-half-up, NaN -> 0). */
    fun toU16(v: Float): Int {
        if (v.isNaN() || v <= 0f) return 0
        if (v >= 1f) return 65535
        return (v * 65535f + 0.5f).toInt().coerceIn(0, 65535)
    }

    /**
     * Converts a native-order RGBA float buffer (width * rows * 4 floats) into tightly packed
     * big-endian RGB16 rows: rowBytes = width * 6, R then G then B per pixel, top row first.
     * [row] is a single RGBA row allocated once by the caller and reused across strips.
     */
    fun rgbaFloatsToRgb16Be(src: ByteBuffer, width: Int, rows: Int, dst: ByteArray, row: FloatArray) {
        val pixels = width * rows
        val need = pixels * 6
        require(dst.size >= need) { "dst too small: ${dst.size} < $need" }
        val rowFloats = width * 4
        require(row.size == rowFloats) { "scratch must be one RGBA row" }
        val bytes = src.duplicate().order(ByteOrder.nativeOrder())
        bytes.rewind()
        val rgba = bytes.asFloatBuffer()
        // Honor the caller's byte limit, including the last pixel's discarded alpha word.
        if (pixels > rgba.remaining() / 4) throw BufferUnderflowException()
        var p = 0
        repeat(rows) {
            rgba.get(row, 0, rowFloats)
            var input = 0
            repeat(width) {
                val r = toU16(row[input])
                val g = toU16(row[input + 1])
                val b = toU16(row[input + 2])
                input += 4 // Alpha is never quantized or written.
                dst[p++] = (r ushr 8).toByte()
                dst[p++] = r.toByte()
                dst[p++] = (g ushr 8).toByte()
                dst[p++] = g.toByte()
                dst[p++] = (b ushr 8).toByte()
                dst[p++] = b.toByte()
            }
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

    /** Number of rows in one bounded GPU read (direct buffer ≤ 8 MiB). */
    fun maxStripRows(width: Int, height: Int, bytesPerPixel: Int): Int {
        require(width > 0 && height > 0 && (bytesPerPixel == 8 || bytesPerPixel == 16))
        val limit = 8 * 1024 * 1024
        val rowBytes = width.toLong() * bytesPerPixel
        require(rowBytes <= limit) { "readback row exceeds strip budget" }
        return minOf(256, height, (limit / rowBytes).toInt())
    }

    /** Logical source row 0 is already the top of the image in SilverLab's offscreen FBO. */
    inline fun forEachTopDownStrip(height: Int, stripRows: Int, read: (firstRow: Int, rows: Int) -> Unit) {
        require(height > 0 && stripRows > 0)
        var first = 0
        while (first < height) {
            val rows = minOf(stripRows, height - first)
            read(first, rows)
            first += rows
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
