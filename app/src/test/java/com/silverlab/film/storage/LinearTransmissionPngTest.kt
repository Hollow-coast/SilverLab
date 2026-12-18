package com.silverlab.film.storage

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream
import org.junit.Assert.*
import org.junit.Test

class LinearTransmissionPngTest {
    private fun ramp(width: Int, height: Int, minutes: Int = 750): NegativeArchive {
        val rows = NegativeArchive.Rows(NegativeArchive.Metadata(width, height, minutes, 0))
        repeat(height) { y -> rows.append(y) { x -> ((y * width + x) * 4.0 / 65535.0).toFloat() } }
        return rows.finish()
    }

    private fun png(frame: NegativeArchive): ByteArray = ByteArrayOutputStream().also {
        LinearTransmissionPng.write(frame, it)
    }.toByteArray()

    @Test fun everyStoredDensityCodeMatchesIndependentDecimalGolden() {
        val w = 256
        val h = 256
        val result = png(ramp(w, h))
        val input = DataInputStream(ByteArrayInputStream(result))
        val signature = ByteArray(8).also { input.readFully(it) }
        assertArrayEquals(byteArrayOf(0x89.toByte(),80,78,71,13,10,26,10),signature)
        val tags = mutableListOf<String>()
        val idat = ByteArrayOutputStream()
        while (input.available() > 0) {
            val size = input.readInt()
            assertTrue(size in 0..32768)
            val name = ByteArray(4).also { input.readFully(it) }
            val data = ByteArray(size).also { input.readFully(it) }
            val crc = CRC32().apply { update(name);update(data) }
            assertEquals(crc.value.toInt(), input.readInt())
            val key = String(name, Charsets.US_ASCII).also { tags.add(it) }
            when (key) {
                "IHDR" -> assertArrayEquals(byteArrayOf(0,0,1,0,0,0,1,0,16,0,0,0,0),data)
                "gAMA" -> assertArrayEquals(byteArrayOf(0,1,0x86.toByte(),0xa0.toByte()),data)
                "IDAT" -> idat.write(data)
                "IEND" -> assertEquals(0,data.size)
                else -> fail("unwanted PNG chunk")
            }
        }
        assertTrue(tags.take(2) == listOf("IHDR","gAMA") && tags.last() == "IEND" &&
            tags.drop(2).dropLast(1).all { it == "IDAT" })
        val bytes = InflaterInputStream(ByteArrayInputStream(idat.toByteArray())).readBytes()
        val stride = 1 + 2 * w
        assertEquals(h * stride, bytes.size)
        val digest = MessageDigest.getInstance("SHA-256")
        repeat(h) { row ->
            assertEquals(0, bytes[row*stride].toInt())
            digest.update(bytes,row*stride+1,stride-1)
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals("13c992d2fac0950c28b5c44029c8a7ebf7b7680ac81d68c9ddcd0f236be8ce6a",sha)
        val boundary = (25188 / w) * stride + 1 + 2 * (25188 % w)
        assertEquals(1901, ((bytes[boundary].toInt() and 255) shl 8) or (bytes[boundary+1].toInt() and 255))
    }

    @Test fun samePlaneIgnoresDevelopmentSettingsAndCanBeRetriedAfterCancellation() {
        val first = ramp(7, 521)
        assertArrayEquals(png(first),png(ramp(7,521,875)))
        val partial = ByteArrayOutputStream()
        var checkpoint = 0
        assertThrows(CancellationException::class.java) {
            LinearTransmissionPng.write(first,partial) {
                if (++checkpoint==258) throw CancellationException()
            }
        }
        assertTrue(partial.size() in 1 until png(first).size)
        assertArrayEquals(png(first),png(first))
    }

    @Test fun outputFailurePropagatesBeforeCompletion() {
        val first = ramp(256,256)
        val fake = object:OutputStream() {
            var written=0
            override fun write(b:Int) { if (++written > 17_000) throw IOException("Synthetic disk failure") }
        }
        assertThrows(IOException::class.java) { LinearTransmissionPng.write(first,fake) }
        assertTrue(fake.written>17_000)
    }
}
