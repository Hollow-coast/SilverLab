package com.silverlab.film.raw

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Minimal, self-contained Adobe DNG 1.4 (uncompressed 16-bit CFA Bayer TIFF) writer.
 * Used by SilverLab v3.7 to archive merged Multi-Frame Burst RAW ("Night Halide") negatives so
 * they can be reopened from 35MM ROLLS (or Lightroom/Darktable) with full stacked dynamic range.
 */
object DngWriter {

    private const val TYPE_BYTE = 1
    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_RATIONAL = 5
    private const val TYPE_SRATIONAL = 10

    private data class Tag(val id: Int, val type: Int, val count: Int, val payload: ByteArray)

    fun writeBayerDng(
        file: File,
        frame: RawFrame,
        softwareTag: String = "SilverLab 0.42.0"
    ) {
        val bayer = frame.bayerData ?: throw IllegalArgumentException("RawFrame has no Bayer data")
        val w = frame.width
        val h = frame.height
        require(bayer.size >= w * h) { "Bayer buffer smaller than ${w}x$h" }

        val orientation = when (frame.rotationDegrees) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }
        val cfaBytes = when (frame.cfaPattern) {
            CfaPattern.RGGB -> byteArrayOf(0, 1, 1, 2)
            CfaPattern.GRBG -> byteArrayOf(1, 0, 2, 1)
            CfaPattern.GBRG -> byteArrayOf(1, 2, 0, 1)
            CfaPattern.BGGR -> byteArrayOf(2, 1, 1, 0)
        }

        // Convert wbGains back to AsShotNeutral (1 / gain, normalized)
        val neutral = floatArrayOf(
            if (frame.wbGains[0] > 1e-4f) 1f / frame.wbGains[0] else 0.55f,
            if (frame.wbGains[1] > 1e-4f) 1f / frame.wbGains[1] else 1.0f,
            if (frame.wbGains[2] > 1e-4f) 1f / frame.wbGains[2] else 0.62f
        )

        // ForwardMatrix1 (tag 50964): white-balanced camera RGB -> XYZ D50, so DngDecoder and
        // third-party RAW editors recover frame.colorMatrix with 100% fidelity.
        val fm1 = ColorScience.multiply3x3(ColorScience.LINEAR_SRGB_TO_XYZ_D50, frame.colorMatrix)
        // DNG ColorMatrix1 (XYZ -> raw camera RGB) fallback for viewers that ignore ForwardMatrix1
        val cm1 = invert3x3OrIdentity(frame.colorMatrix)

        val imageByteCount = w * h * 2
        val tags = mutableListOf<Tag>()

        fun putLong(v: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        fun putShort(v: Int) = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(v.toShort()).array()
        fun putShorts(vararg vs: Int): ByteArray {
            val bb = ByteBuffer.allocate(vs.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            vs.forEach { bb.putShort(it.toShort()) }
            return bb.array()
        }
        fun putRationals(vals: FloatArray, signed: Boolean): ByteArray {
            val bb = ByteBuffer.allocate(vals.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            val den = 10000
            for (v in vals) {
                val num = (v * den).roundToInt()
                bb.putInt(if (signed) num else num.coerceAtLeast(0))
                bb.putInt(den)
            }
            return bb.array()
        }

        val swBytes = (softwareTag + "\u0000").toByteArray(Charsets.US_ASCII)
        val makeBytes = "SilverLab\u0000".toByteArray(Charsets.US_ASCII)
        val modelBytes = "SilverLab Burst ${frame.burstFrameCount}x RAW\u0000".toByteArray(Charsets.US_ASCII)

        // Placeholder for StripOffsets (tag 273) — patched once header size is known
        tags += Tag(254, TYPE_LONG, 1, putLong(0))                              // NewSubfileType = full-res
        tags += Tag(256, TYPE_LONG, 1, putLong(w))                              // ImageWidth
        tags += Tag(257, TYPE_LONG, 1, putLong(h))                              // ImageLength
        tags += Tag(258, TYPE_SHORT, 1, putShort(16))                           // BitsPerSample
        tags += Tag(259, TYPE_SHORT, 1, putShort(1))                            // Compression = Uncompressed
        tags += Tag(262, TYPE_SHORT, 1, putShort(32803))                        // Photometric = CFA
        tags += Tag(271, TYPE_ASCII, makeBytes.size, makeBytes)                 // Make
        tags += Tag(272, TYPE_ASCII, modelBytes.size, modelBytes)               // Model
        tags += Tag(273, TYPE_LONG, 1, putLong(0))                              // StripOffsets (patched below)
        tags += Tag(274, TYPE_SHORT, 1, putShort(orientation))                  // Orientation
        tags += Tag(277, TYPE_SHORT, 1, putShort(1))                            // SamplesPerPixel
        tags += Tag(278, TYPE_LONG, 1, putLong(h))                              // RowsPerStrip
        tags += Tag(279, TYPE_LONG, 1, putLong(imageByteCount))                 // StripByteCounts
        tags += Tag(284, TYPE_SHORT, 1, putShort(1))                            // PlanarConfiguration
        tags += Tag(305, TYPE_ASCII, swBytes.size, swBytes)                     // Software
        tags += Tag(33421, TYPE_SHORT, 2, putShorts(2, 2))                      // CFARepeatPatternDim
        tags += Tag(33422, TYPE_BYTE, 4, cfaBytes)                              // CFAPattern
        frame.iso?.let { iso ->
            tags += Tag(34855, TYPE_SHORT, 1, putShort(iso.coerceIn(1, 65535))) // ISOSpeedRatings
        }
        tags += Tag(50706, TYPE_BYTE, 4, byteArrayOf(1, 4, 0, 0))               // DNGVersion 1.4.0.0
        tags += Tag(50707, TYPE_BYTE, 4, byteArrayOf(1, 1, 0, 0))               // DNGBackwardVersion
        tags += Tag(50714, TYPE_RATIONAL, 4, putRationals(frame.blackLevel, signed = false)) // BlackLevel
        tags += Tag(50717, TYPE_LONG, 1, putLong(frame.whiteLevel.roundToInt().coerceAtLeast(1))) // WhiteLevel
        tags += Tag(50721, TYPE_SRATIONAL, 9, putRationals(cm1, signed = true)) // ColorMatrix1
        tags += Tag(50728, TYPE_RATIONAL, 3, putRationals(neutral, signed = false)) // AsShotNeutral
        tags += Tag(50778, TYPE_SHORT, 1, putShort(21))                         // CalibrationIlluminant1 = D65
        tags += Tag(50964, TYPE_SRATIONAL, 9, putRationals(fm1, signed = true)) // ForwardMatrix1

        tags.sortBy { it.id }

        // Layout: [8-byte TIFF header] [IFD: 2 + N*12 + 4] [extra tag payloads] [16-bit Bayer strip]
        val ifdOffset = 8
        val ifdSize = 2 + tags.size * 12 + 4
        var extraCursor = ifdOffset + ifdSize
        val extraOffsets = IntArray(tags.size)
        for (i in tags.indices) {
            val p = tags[i].payload
            if (p.size > 4) {
                extraOffsets[i] = extraCursor
                extraCursor += p.size + (p.size and 1) // pad to even offset
            }
        }
        // Align pixel strip to 4-byte boundary
        val stripOffset = (extraCursor + 3) and 3.inv()
        val headerBuf = ByteBuffer.allocate(stripOffset).order(ByteOrder.LITTLE_ENDIAN)

        // TIFF Header (Little Endian, magic 42, IFD at offset 8)
        headerBuf.put('I'.code.toByte())
        headerBuf.put('I'.code.toByte())
        headerBuf.putShort(42)
        headerBuf.putInt(ifdOffset)

        // IFD entries
        headerBuf.putShort(tags.size.toShort())
        for (i in tags.indices) {
            val t = tags[i]
            headerBuf.putShort(t.id.toShort())
            headerBuf.putShort(t.type.toShort())
            headerBuf.putInt(t.count)
            if (t.id == 273) {
                headerBuf.putInt(stripOffset)
            } else if (t.payload.size <= 4) {
                headerBuf.put(t.payload)
                repeat(4 - t.payload.size) { headerBuf.put(0) }
            } else {
                headerBuf.putInt(extraOffsets[i])
            }
        }
        headerBuf.putInt(0) // next IFD = none

        // Extra payloads
        for (i in tags.indices) {
            val p = tags[i].payload
            if (p.size > 4) {
                headerBuf.position(extraOffsets[i])
                headerBuf.put(p)
            }
        }

        file.parentFile?.mkdirs()
        BufferedOutputStream(FileOutputStream(file), 65536).use { out ->
            out.write(headerBuf.array())
            val rowBuf = ByteArray(w * 2)
            for (y in 0 until h) {
                val rowStart = y * w
                var j = 0
                for (x in 0 until w) {
                    val v = bayer[rowStart + x].toInt() and 0xFFFF
                    rowBuf[j++] = (v and 0xFF).toByte()
                    rowBuf[j++] = ((v ushr 8) and 0xFF).toByte()
                }
                out.write(rowBuf)
            }
        }
    }

    private fun invert3x3OrIdentity(m: FloatArray): FloatArray {
        if (m.size < 9) return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val k = m[8]
        val det = a * (e * k - f * h) - b * (d * k - f * g) + c * (d * h - e * g)
        if (kotlin.math.abs(det) < 1e-6f) return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val inv = 1f / det
        return floatArrayOf(
            (e * k - f * h) * inv, (c * h - b * k) * inv, (b * f - c * e) * inv,
            (f * g - d * k) * inv, (a * k - c * g) * inv, (c * d - a * f) * inv,
            (d * h - e * g) * inv, (b * g - a * h) * inv, (a * e - b * d) * inv
        )
    }
}
