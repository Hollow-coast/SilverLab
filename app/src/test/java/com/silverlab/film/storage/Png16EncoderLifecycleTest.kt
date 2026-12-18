package com.silverlab.film.storage

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.Date
import java.util.zip.Deflater
import java.util.zip.InflaterInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Png16EncoderLifecycleTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val width = 11
    private val height = 5
    private val raw = ByteArray(width * height * 6) { ((it * 37) xor (it ushr 1)).toByte() }
    private fun exif(w: Int, h: Int) = ExifInfo(
        Date(0L), "SilverLab B3 QA", "synthetic input", 100, 12500000L, 4f, 35f, w, h,
        "SilverLab B3 QA", "SilverLab", "Synthetic RGB16", 300
    )

    private class CountedDeflater : Deflater(Deflater.DEFAULT_COMPRESSION) {
        var ends = 0
            private set
        var afterEnd: Exception? = null
        override fun end() {
            ends++
            super.end()
            afterEnd?.let { throw it }
        }
    }

    /** Test-only spy on the production zlib resource. No production injection or GC dependency. */
    private fun withEncoder(
        provider: (Int, Int) -> ExifInfo = ::exif,
        payload: File? = null,
        test: (Png16Encoder, CountedDeflater, File) -> Unit
    ) {
        val temp = payload ?: tmp.newFile()
        val encoder = Png16Encoder(width, height, temp, provider)
        val native = CountedDeflater()
        val field = Png16Encoder::class.java.getDeclaredField("deflater").apply { isAccessible = true }
        val original = field.get(encoder) as Deflater
        field.set(encoder, native)
        original.end()
        try {
            assertEquals(0, native.bytesWritten)
            test(encoder, native, temp)
        } finally {
            // Release even in the deliberately failing baseline test.
            if (native.ends == 0) runCatching { native.end() }
        }
    }

    private fun checkClosedOnce(e: Png16Encoder, d: CountedDeflater, file: File) {
        assertEquals("native zlib end() calls before repeated cleanup", 1, d.ends)
        assertTrue(runCatching { d.bytesWritten }.isFailure)
        assertFalse(file.exists())
        e.abort()
        e.abort()
        assertTrue(runCatching { e.writeRows(raw, 1) }.exceptionOrNull() is IllegalStateException)
        val repeat = ByteArrayOutputStream()
        val cause = runCatching { e.finishTo(repeat) }.exceptionOrNull()
        assertEquals("encoder closed", cause?.message)
        assertEquals(0, repeat.size())
        assertEquals("repeated cleanup did not re-end zlib", 1, d.ends)
    }

    @Test
    fun finishReleasesNativeZlibAndLeavesExactRgb16Scanlines() = withEncoder { e, d, file ->
        val out = ByteArrayOutputStream()
        e.writeRows(raw, 2)
        e.writeRows(raw.copyOfRange(width * 6 * 2, raw.size), height - 2)
        e.finishTo(out)
        checkClosedOnce(e, d, file)
        val bytes = out.toByteArray()
        val compressed = ByteArrayOutputStream()
        var p = Png16Encoder.PNG_SIGNATURE.size
        while (p < bytes.size) {
            val n = ByteBuffer.wrap(bytes, p, 4).int
            val tag = String(bytes, p + 4, 4, Charsets.US_ASCII)
            if (tag == "IDAT") compressed.write(bytes, p + 8, n)
            p += n + 12
        }
        val expected = ByteArray(height * (width * 6 + 1))
        for (r in 0 until height) {
            raw.copyInto(expected, r * (width * 6 + 1) + 1, r * width * 6, (r + 1) * width * 6)
        }
        assertArrayEquals(expected, InflaterInputStream(compressed.toByteArray().inputStream()).use { it.readBytes() })
    }

    @Test
    fun abortTwiceReleasesOnce() = withEncoder { e, d, file ->
        e.writeRows(raw, 1)
        e.abort()
        checkClosedOnce(e, d, file)
    }

    @Test
    fun incompleteFinishReleasesAndKeepsTheOriginalError() = withEncoder { e, d, file ->
        e.writeRows(raw, height - 1)
        val out = ByteArrayOutputStream()
        val err = runCatching { e.finishTo(out) }.exceptionOrNull()
        assertEquals("incomplete image: 4/5 rows", err?.message)
        assertEquals(0, out.size())
        checkClosedOnce(e, d, file)
    }

    @Test
    fun outputWriteAndFlushFailuresKeepTheSameIOException() {
        for (onFlush in listOf(false, true)) withEncoder { e, d, file ->
            val failure = IOException(if (onFlush) "flush marker" else "write marker")
            val out = object : OutputStream() {
                override fun write(b: Int) {
                    if (!onFlush) throw failure
                }
                override fun flush() {
                    if (onFlush) throw failure
                }
            }
            e.writeRows(raw, height)
            assertSame(failure, runCatching { e.finishTo(out) }.exceptionOrNull())
            checkClosedOnce(e, d, file)
        }
    }

    @Test
    fun exifProviderFailureReleasesZlibAndRemainsTheSameError() {
        val failure = IllegalArgumentException("Exif callback marker")
        withEncoder(provider = { _, _ -> throw failure }) { e, d, file ->
            e.writeRows(raw, height)
            assertSame(failure, runCatching { e.finishTo(ByteArrayOutputStream()) }.exceptionOrNull())
            checkClosedOnce(e, d, file)
        }
    }

    @Test
    fun cleanupFailuresCannotReplaceTheOriginalIOException() {
        val temp = tmp.newFile()
        val cannotDelete = object : File(temp.path) {
            override fun delete(): Boolean = throw SecurityException("synthetic temp cleanup failure")
        }
        try {
            withEncoder(payload = cannotDelete) { e, d, _ ->
                d.afterEnd = IllegalStateException("synthetic cleanup failure after native end")
                val failure = IOException("primary output marker")
                val out = object : OutputStream() {
                    override fun write(b: Int) { throw failure }
                }
                e.writeRows(raw, height)
                assertSame(failure, runCatching { e.finishTo(out) }.exceptionOrNull())
                assertEquals(1, d.ends)
                assertTrue(runCatching { d.bytesWritten }.isFailure)
                e.abort()
                assertEquals(1, d.ends)
            }
        } finally {
            temp.delete()
        }
    }
}
