package com.silverlab.film.storage

import java.io.DataOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.floor

/** Complete validated SLD1 in, linear grayscale 16-bit PNG out. No display or RAW path. */
internal object LinearTransmissionPng {
    private val signature = byteArrayOf(0x89.toByte(), 80, 78, 71, 13, 10, 26, 10)

    private val levels: ShortArray by lazy {
        ShortArray(65536) { q ->
            floor(65535.0 * NegativeArchive.transmittance(q) + 0.5).toInt().toShort()
        }
    }

    fun write(archive: NegativeArchive, output: OutputStream, checkActive: () -> Unit = {}) {
        checkActive()
        val out = DataOutputStream(output)
        val m = archive.meta
        val row = ByteArray(1 + 2 * m.width) // filter None + big-endian Gray16
        val compressed = ByteArray(32 * 1024)
        val ihdr = byteArrayOf(
            (m.width ushr 24).toByte(), (m.width ushr 16).toByte(), (m.width ushr 8).toByte(), m.width.toByte(),
            (m.height ushr 24).toByte(), (m.height ushr 16).toByte(), (m.height ushr 8).toByte(), m.height.toByte(),
            16, 0, 0, 0, 0
        )
        out.write(signature)
        chunk(out, IHDR, ihdr)
        chunk(out, GAMA, byteArrayOf(0, 1, 0x86.toByte(), 0xa0.toByte())) // 100000 = gamma 1
        val deflate = Deflater()
        try {
            val table = levels
            for (y in 0 until m.height) {
                checkActive()
                for (x in 0 until m.width) {
                    val r = table[archive.codeAt(x, y)].toInt() and 65535
                    row[2 * x + 1] = (r ushr 8).toByte()
                    row[2 * x + 2] = r.toByte()
                }
                deflate.setInput(row)
                while (!deflate.needsInput()) drain(deflate, out, compressed, finishing = false)
            }
            checkActive()
            deflate.finish()
            while (!deflate.finished()) drain(deflate, out, compressed, finishing = true)
        } finally {
            deflate.end()
        }
        checkActive()
        chunk(out, IEND, byteArrayOf())
        out.flush()
    }

    private fun drain(deflate: Deflater, output: DataOutputStream, buffer: ByteArray, finishing: Boolean) {
        val n = deflate.deflate(buffer)
        check(n > 0 || deflate.finished() || (!finishing && deflate.needsInput())) { "PNG deflate made no progress" }
        if (n > 0) chunk(output, IDAT, buffer, n)
    }

    private fun chunk(out: DataOutputStream, tag: ByteArray, bytes: ByteArray, count: Int = bytes.size) {
        out.writeInt(count)
        out.write(tag)
        out.write(bytes, 0, count)
        val crc = CRC32()
        crc.update(tag)
        crc.update(bytes, 0, count)
        out.writeInt(crc.value.toInt())
    }

    private val IHDR = "IHDR".toByteArray(Charsets.US_ASCII)
    private val GAMA = "gAMA".toByteArray(Charsets.US_ASCII)
    private val IDAT = "IDAT".toByteArray(Charsets.US_ASCII)
    private val IEND = "IEND".toByteArray(Charsets.US_ASCII)
}
