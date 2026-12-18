package com.silverlab.film.storage

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/** SilverLab SLD1: developed T-Max 100/D-76 absolute diffuse visual D, not RAW or an RGB image. */
internal class NegativeArchive private constructor(val meta: Metadata, private val payload: ByteArray) {
    data class Metadata(val width: Int, val height: Int, val minutesCenti: Int, val evMilli: Int) {
        init {
            require(width in 1..MAX_DIMENSION && height in 1..MAX_DIMENSION &&
                width.toLong() * height <= MAX_PIXELS) { "Unsupported negative dimensions" }
            require(minutesCenti in 600..1000 && evMilli in -2500..2500) { "Unsupported D-76 exposure/time" }
        }
        val minutes: Float get() = minutesCenti / 100f
        val ev: Float get() = evMilli / 1000f
        val pixels: Int get() = width * height
        val bytes: Int get() = 2 * pixels

        companion object {
            fun fromSettings(width: Int, height: Int, minutes: Float, ev: Float): Metadata {
                require(minutes.isFinite() && minutes in 6f..10f && ev.isFinite() && ev in -2.5f..2.5f) {
                    "Unsupported D-76 exposure/time"
                }
                return Metadata(width, height, floor(minutes.toDouble() * 100.0 + 0.5).toInt(),
                    floor(ev.toDouble() * 1000.0 + 0.5).toInt())
            }
        }
    }

    fun codeAt(x: Int, y: Int): Int {
        require(x in 0 until meta.width && y in 0 until meta.height)
        val at = 2 * (y * meta.width + x)
        return (payload[at].toInt() and 255) or ((payload[at + 1].toInt() and 255) shl 8)
    }
    fun densityAt(x: Int, y: Int): Double = 4.0 * codeAt(x, y) / 65535.0

    /** Call only with a completed document; writes no file or external destination itself. */
    fun write(output: OutputStream) {
        val bytes = ByteArray(HEADER_BYTES)
        val h = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        h.put(magic).putShort(1).putShort(3).putInt(meta.width).putInt(meta.height)
        h.putShort(meta.minutesCenti.toShort()).putShort(2000).putInt(meta.evMilli).putInt(meta.bytes)
        h.put(referenceSha)
        check(h.position() == 60)
        h.putInt(checksum(bytes, payload).toInt())
        output.write(bytes)
        output.write(payload)
    }

    /** Encodes each top-down source row immediately; no full-frame float/RGB staging. */
    class Rows(val meta: Metadata) {
        private var data: ByteArray? = ByteArray(meta.bytes)
        private var next = 0
        fun append(row: Int, density: (Int) -> Float) {
            check(row == next && row < meta.height) { "Missing or repeated negative row" }
            val out = checkNotNull(data)
            for (x in 0 until meta.width) {
                val q = quantize(density(x).toDouble())
                val i = 2 * (row * meta.width + x)
                out[i] = q.toByte()
                out[i + 1] = (q ushr 8).toByte()
            }
            ++next
        }
        fun finish(): NegativeArchive {
            check(next == meta.height) { "Incomplete negative" }
            val out = checkNotNull(data)
            data = null
            return NegativeArchive(meta, out)
        }
    }

    companion object {
        const val MIME = "application/vnd.silverlab.negative"
        const val EXT = "slneg"
        const val MAX_DIMENSION = 4096
        const val MAX_PIXELS = 12_000_000
        private const val HEADER_BYTES = 64
        private val magic = byteArrayOf(0x53, 0x4c, 0x44, 0x31)
        private val referenceSha = "8d097d1d864c086d412f40e5f22a6d7c14bdd92821f936c16b796c83b9587716"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        fun matchesMagic(bytes: ByteArray): Boolean = bytes.size >= 4 && magic.indices.all { bytes[it] == magic[it] }

        fun quantize(density: Double): Int {
            require(density.isFinite() && density in 0.0..4.0) { "Invalid absolute optical density" }
            return floor(density * (65535.0 / 4.0) + 0.5).toInt()
        }

        fun transmittance(code: Int): Double = 10.0.pow(-4.0 * code / 65535.0)

        val displayGray: IntArray by lazy {
            IntArray(65536) { code ->
                val t = transmittance(code)
                val s = if (t <= 0.0031308) t * 12.92 else 1.055 * t.pow(1.0 / 2.4) - 0.055
                (s * 255.0).roundToInt().coerceIn(0, 255)
            }
        }

        fun decode(bytes: ByteArray): NegativeArchive = read(ByteArrayInputStream(bytes))

        /** Validates the fixed header and declared dimensions before allocating the one bounded plane. */
        fun read(input: InputStream): NegativeArchive {
            val stream = DataInputStream(input)
            val header = ByteArray(HEADER_BYTES).also { stream.readFully(it) }
            require(matchesMagic(header)) { "Not a SilverLab density negative" }
            val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            h.position(4)
            require(h.short.toInt() == 1 && h.short.toInt() == 3) { "Unsupported negative version or flags" }
            val width = h.int
            val height = h.int
            val minutes = h.short.toInt()
            require(h.short.toInt() == 2000) { "Unsupported D-76 bath" }
            val m = Metadata(width, height, minutes, h.int)
            require(h.int == m.bytes) { "Wrong negative payload length" }
            val reference = ByteArray(32).also { h.get(it) }
            require(reference.contentEquals(referenceSha)) { "Unknown D-76 reference data" }
            val crc = h.int.toLong() and 0xffffffffL
            val payload = ByteArray(m.bytes)
            stream.readFully(payload)
            require(stream.read() == -1 && checksum(header, payload) == crc) { "Negative checksum or file length mismatch" }
            return NegativeArchive(m, payload)
        }

        private fun checksum(header: ByteArray, data: ByteArray): Long = CRC32().apply {
            update(header, 0, 60)
            update(data, 0, data.size)
        }.value
    }
}
