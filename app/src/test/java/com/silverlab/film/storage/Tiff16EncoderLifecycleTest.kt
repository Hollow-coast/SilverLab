package com.silverlab.film.storage

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Date
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.Inflater
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Tiff16EncoderLifecycleTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val width = 399
    private val height = 65
    private val raw = ByteArray(width * height * 6).also { Random(2519).nextBytes(it) }

    private fun exif(w: Int, h: Int) = ExifInfo(
        Date(0L), "SilverLab TIFF16 QA", "synthetic input", 100, 12500000L, 4f, 35f, w, h,
        "SilverLab TIFF16 QA", "SilverLab", "Synthetic RGB16", 300
    )

    private val nativeField = Tiff16Encoder::class.java.getDeclaredField("deflater").apply { isAccessible = true }
    private val tempField = Tiff16Encoder::class.java.getDeclaredField("tempOut").apply { isAccessible = true }

    private class CountedDeflater : Deflater(Deflater.DEFAULT_COMPRESSION) {
        var ends = 0
            private set
        var resets = 0
            private set
        var afterEnd: Exception? = null
        var observedDrain: ByteArray? = null
            private set
        override fun reset() { resets++; super.reset() }
        override fun deflate(output: ByteArray): Int {
            observedDrain?.let { assertSame(it, output) }
            observedDrain = output
            return super.deflate(output)
        }
        override fun end() {
            ends++
            super.end()
            afterEnd?.let { throw it }
        }
    }

    private fun swapTemp(encoder: Tiff16Encoder, stream: FileOutputStream) {
        (tempField.get(encoder) as FileOutputStream).close()
        tempField.set(encoder, stream)
    }

    private fun withSpy(
        file: File = tmp.newFile(),
        exif: (Int, Int) -> ExifInfo = ::exif,
        test: (Tiff16Encoder, CountedDeflater, File) -> Unit
    ) {
        val encoder = Tiff16Encoder(width, height, file, exif)
        val native = CountedDeflater()
        try {
            assertNull(nativeField.get(encoder))
            nativeField.set(encoder, native)
            test(encoder, native, file)
        } finally {
            encoder.abort()
            if (native.ends == 0) native.end()
        }
    }

    private fun closedExactlyOnce(encoder: Tiff16Encoder, native: CountedDeflater) {
        assertEquals(1, native.ends)
        assertTrue(runCatching { native.bytesWritten }.isFailure)
        assertNull(nativeField.get(encoder))
        assertTrue(runCatching { encoder.writeRows(raw, 1) }.exceptionOrNull() is IllegalStateException)
        val out = ByteArrayOutputStream()
        assertEquals("encoder closed", runCatching { encoder.finishTo(out) }.exceptionOrNull()?.message)
        assertEquals(0, out.size())
        encoder.abort()
        encoder.abort()
        assertEquals(1, native.ends)
    }

    /** Parse TIFF little-endian LONG fields without using the encoder's IFD writer. */
    private fun tiffStrips(bytes: ByteArray): List<ByteArray> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x4949.toShort(), b.getShort(0))
        assertEquals(42.toShort(), b.getShort(2))
        val ifd = b.getInt(4)
        val fields = (0 until (b.getShort(ifd).toInt() and 0xffff)).associate { index ->
            val start = ifd + 2 + index * 12
            (b.getShort(start).toInt() and 0xffff) to start
        }
        fun numbers(tag: Int): List<Int> {
            val row = fields.getValue(tag)
            assertEquals(4.toShort(), b.getShort(row + 2)) // LONG
            val n = b.getInt(row + 4)
            val offset = if (n == 1) row + 8 else b.getInt(row + 8)
            return (0 until n).map { b.getInt(offset + 4 * it) }
        }
        assertEquals(listOf(32), numbers(0x116))
        val offsets = numbers(0x111)
        val counts = numbers(0x117)
        assertEquals((height + 31) / 32, offsets.size)
        assertEquals(offsets.size, counts.size)
        var end = offsets.first()
        return offsets.zip(counts).map { (offset, count) ->
            assertEquals(end, offset)
            assertTrue(count > 0)
            end = offset + count
            bytes.copyOfRange(offset, end)
        }.also { assertEquals(bytes.size, end) }
    }

    private fun freshZlib(data: ByteArray): ByteArray {
        val def = Deflater(Deflater.DEFAULT_COMPRESSION)
        val out = ByteArrayOutputStream()
        val block = ByteArray(64 * 1024)
        try {
            def.setInput(data)
            def.finish()
            while (!def.finished()) out.write(block, 0, def.deflate(block))
        } finally { def.end() }
        return out.toByteArray()
    }

    private fun assertIndependentStreams(bytes: ByteArray, source: ByteArray) {
        val rowBytes = width * 6
        tiffStrips(bytes).forEachIndexed { index, wire ->
            val begin = index * 32 * rowBytes
            val end = minOf(source.size, begin + 32 * rowBytes)
            val little = ByteArray(end - begin) { source[begin + (it xor 1)] }
            assertArrayEquals("fresh zlib strip $index", freshZlib(little), wire)
            val inflater = Inflater()
            try {
                inflater.setInput(wire)
                val expanded = ByteArray(little.size + 1)
                val n = inflater.inflate(expanded)
                assertEquals(little.size, n)
                assertTrue(inflater.finished())
                assertEquals(0, inflater.remaining)
                assertArrayEquals(little, expanded.copyOf(n))
            } finally { inflater.end() }
        }
    }

    @Test
    fun partialSecondStripWriteIsTerminalAndTheSameIOExceptionEscapes() {
        val file = tmp.newFile()
        val encoder = Tiff16Encoder(width, height, file, ::exif)
        val marker = IOException("synthetic write failure in second strip")
        var armed = false
        var attempted = 0
        var closes = 0
        val stream = object : FileOutputStream(file) {
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                if (armed && ++attempted == 2) throw marker
                super.write(bytes, off, len)
            }
            override fun close() { closes++; super.close() }
        }
        swapTemp(encoder, stream)
        val native = CountedDeflater()
        nativeField.set(encoder, native)
        try {
            val strip = width * 32 * 6
            encoder.writeRows(raw.copyOfRange(0, strip), 32)
            val first = file.length()
            assertTrue(first > 65536)
            armed = true
            val error = runCatching { encoder.writeRows(raw.copyOfRange(strip, strip * 2), 32) }.exceptionOrNull()
            assertSame(marker, error)
            assertEquals("at least one real drain write succeeded before the simulated error", 2, attempted)
            println("B5 second strip partial write: firstBytes=$first afterFailureBytes=${file.length()} exists=${file.exists()} closes=$closes sameIOException=${error === marker}")
            assertFalse("a partial second-strip write must not leave the private temp file live", file.exists())
            assertEquals(1, closes)
            assertEquals(1, native.resets)
            closedExactlyOnce(encoder, native)
            assertEquals(1, closes)
        } finally {
            encoder.abort()
            if (native.ends == 0) native.end()
        }

        // Retrying the whole export uses a new encoder. No bytes from the failed attempt survive.
        val next = tmp.newFile()
        val fresh = Tiff16Encoder(width, height, next, ::exif)
        val complete = ByteArrayOutputStream()
        fresh.writeRows(raw, height)
        fresh.finishTo(complete)
        assertFalse(next.exists())
        assertIndependentStreams(complete.toByteArray(), raw)
    }

    @Test
    fun splitCallsAndShortTailReuseOneDrainAndMatchIndependentStreams() = withSpy { e, d, file ->
        val row = width * 6
        val mixed = raw.copyOf()
        for (i in row * 32 until row * 64) mixed[i] = (i and 3).toByte()
        val actual = object : ByteArrayOutputStream() {
            var stripWrites = 0
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (bytes === d.observedDrain) stripWrites++
                super.write(bytes, offset, length)
            }
        }
        e.writeRows(mixed.copyOfRange(0, row * 13), 13)
        e.writeRows(mixed.copyOfRange(row * 13, row * 59), 46)
        e.writeRows(mixed.copyOfRange(row * 59, mixed.size), 6)
        assertEquals(1, d.resets)
        e.finishTo(actual)
        assertTrue("the compression drain was also used to copy the streams", actual.stripWrites > 0)
        assertEquals(2, d.resets)
        assertIndependentStreams(actual.toByteArray(), mixed)
        assertFalse(file.exists())
        closedExactlyOnce(e, d)
    }

    @Test
    fun incompleteFinishAndAbortAfterOneStripReleaseOnce() {
        for (finish in listOf(false, true)) withSpy { e, d, file ->
            e.writeRows(raw, 35)
            if (finish) {
                val out = ByteArrayOutputStream()
                assertEquals("incomplete image: 35/65 rows", runCatching { e.finishTo(out) }.exceptionOrNull()?.message)
                assertEquals(0, out.size())
            } else e.abort()
            assertFalse(file.exists())
            closedExactlyOnce(e, d)
        }
    }

    @Test
    fun deferredExifAndFinalOutputFailuresStayAuthoritative() {
        val marker = IllegalArgumentException("Exif callback marker")
        withSpy(exif = { _, _ -> throw marker }) { e, d, file ->
            e.writeRows(raw, height)
            assertSame(marker, runCatching { e.finishTo(ByteArrayOutputStream()) }.exceptionOrNull())
            assertFalse(file.exists())
            closedExactlyOnce(e, d)
        }
        for (onFlush in listOf(false, true)) withSpy { e, d, file ->
            val error = IOException(if (onFlush) "output flush marker" else "output write marker")
            val out = object : OutputStream() {
                override fun write(byte: Int) { if (!onFlush) throw error }
                override fun flush() { if (onFlush) throw error }
            }
            e.writeRows(raw, height)
            assertSame(error, runCatching { e.finishTo(out) }.exceptionOrNull())
            assertFalse(file.exists())
            closedExactlyOnce(e, d)
        }
    }

    @Test
    fun cleanupDenialAndEndFailureCannotMaskAnOutputIOException() {
        val file = tmp.newFile()
        val denied = object : File(file.path) {
            override fun delete(): Boolean = throw SecurityException("synthetic temp cleanup denial")
        }
        try {
            withSpy(denied) { e, d, _ ->
                d.afterEnd = IllegalStateException("synthetic cleanup error after native end")
                val error = IOException("primary final data write failure")
                val out = object : OutputStream() { override fun write(b: Int) { throw error } }
                e.writeRows(raw, height)
                assertSame(error, runCatching { e.finishTo(out) }.exceptionOrNull())
                closedExactlyOnce(e, d)
            }
        } finally { file.delete() }
    }

    @Test
    fun tempCloseFailureRetriesCleanupWithoutPublishingAnyHeader() = withSpy { e, d, file ->
        val error = IOException("temp close failure before releasing the fd")
        var count = 0
        val stream = object : FileOutputStream(file) {
            override fun close() {
                if (++count == 1) throw error
                super.close()
            }
        }
        swapTemp(e, stream)
        e.writeRows(raw, height)
        val out = ByteArrayOutputStream()
        assertSame(error, runCatching { e.finishTo(out) }.exceptionOrNull())
        assertEquals(0, out.size())
        closedExactlyOnce(e, d)
        assertEquals(2, count)
        assertFalse(stream.channel.isOpen)
        assertFalse(file.exists())
    }
}
