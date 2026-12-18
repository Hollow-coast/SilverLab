package com.silverlab.film.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.Date
import java.util.Random

class HiBitCompressedIntegrityTest {
    @get:Rule val folder = TemporaryFolder()

    private val width = 413
    private val height = 77 // Two complete TIFF strips and a 13-row tail.
    private val rowBytes = width * 6
    private val rgb16 = ByteArray(rowBytes * height).also { Random(570021L).nextBytes(it) }
    private val formats = listOf(ExportFormat.PNG16, ExportFormat.TIFF16)

    private fun sink(format: ExportFormat, beforeExif: (File) -> Unit = {}): Pair<HiBitExportSink, File> {
        val temp = Files.createTempFile(folder.root.toPath(), ".owned-compressed-", ".dat").toFile()
        val sink = HiBitExportSink(format, temp) { w, h ->
            beforeExif(temp)
            ExifInfo(Date(1_784_570_000_000L), "synthetic rows", "integrity test", 100, null, null, null, w, h)
        }
        sink.onStrip(rgb16.copyOfRange(0, 13 * rowBytes), width, height, 13)
        sink.onStrip(rgb16.copyOfRange(13 * rowBytes, 57 * rowBytes), width, height, 44)
        sink.onStrip(rgb16.copyOfRange(57 * rowBytes, rgb16.size), width, height, 20)
        assertTrue(sink.complete)
        return sink to temp
    }

    private fun truncate(temp: File, toZero: Boolean) {
        // Both fault sites are after the encoder has sealed a multi-chunk payload.
        assertTrue(temp.length() > 2 * 64 * 1024)
        RandomAccessFile(temp, "rw").use { it.setLength(if (toZero) 0 else it.length() - 1) }
    }

    private class Destination(private val firstWrite: () -> Unit = {}) : ByteArrayOutputStream() {
        var flushed = false
        override fun write(b: ByteArray, off: Int, len: Int) {
            val first = size() == 0
            super.write(b, off, len)
            if (first) firstWrite()
        }
        override fun flush() { flushed = true }
    }

    private fun successfulExport(format: ExportFormat): ByteArray {
        val (sink, temp) = sink(format)
        val out = Destination()
        sink.finishTo(out)
        assertTrue(out.flushed)
        assertFalse(temp.exists())
        return out.toByteArray()
    }

    @Test
    fun lengthPreflightRejectsATruncatedOrEmptyTemporaryPayloadBeforeSignature() {
        for (format in formats) for (toZero in listOf(false, true)) {
            val (sink, temp) = sink(format) { truncate(it, toZero) }
            val out = Destination()
            assertThrows("$format zero=$toZero", EOFException::class.java) { sink.finishTo(out) }
            assertEquals(0, out.size())
            assertFalse(out.flushed)
            assertFalse(temp.exists())
        }
    }

    @Test
    fun exactCopyStillRejectsATruncateAfterTheDestinationSignature() {
        for (format in formats) {
            val valid = successfulExport(format)
            for (toZero in listOf(false, true)) {
                val (sink, temp) = sink(format)
                val out = Destination { truncate(temp, toZero) }
                assertThrows("$format zero=$toZero", EOFException::class.java) { sink.finishTo(out) }
                assertTrue(out.size() >= 8)
                assertTrue(out.size() < valid.size)
                assertFalse(out.flushed)
                if (format == ExportFormat.PNG16) {
                    assertFalse(out.toByteArray().takeLast(12) == valid.takeLast(12)) // No IEND.
                }
                assertFalse(temp.exists())
                assertThrows(IllegalStateException::class.java) { sink.finishTo(Destination()) }
                assertArrayEquals(valid, successfulExport(format)) // Another export owns a fresh file.
            }
        }
    }

    @Test
    fun unexpectedExtraBytesBeforeTheSignatureAreAlsoRejected() {
        for (format in formats) {
            val (sink, temp) = sink(format) {
                RandomAccessFile(it, "rw").use { file -> file.setLength(file.length() + 1) }
            }
            val out = Destination()
            assertThrows(IOException::class.java) { sink.finishTo(out) }
            assertEquals(0, out.size())
            assertFalse(temp.exists())
        }
    }

    @Test
    fun destinationIOExceptionStaysAuthoritativeEvenWhenTheTempWasTruncated() {
        for (format in formats) {
            val marker = IOException("synthetic destination failed")
            val (sink, temp) = sink(format)
            val out = Destination { truncate(temp, true); throw marker }
            assertSame(marker, assertThrows(IOException::class.java) { sink.finishTo(out) })
            assertFalse(out.flushed)
            assertFalse(temp.exists())
        }
    }
}
