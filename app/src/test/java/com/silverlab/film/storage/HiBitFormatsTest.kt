package com.silverlab.film.storage

import androidx.exifinterface.media.ExifInterface
import com.silverlab.film.engine.Rgb16Pack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Date
import java.util.zip.CRC32
import java.util.zip.Inflater

/**
 * Roadmap 1.2 tests: 16-bit RGB packing, PNG16/TIFF16 encoders (signatures, bit depth, ICC, EXIF)
 * and contact-sheet layout. Runs on the JVM without Android framework classes.
 */
class HiBitFormatsTest {

    // ------------------------------------------------------------------ Rgb16Pack

    @Test
    fun packQuantizesFloatsAndHalfFloatsToU16() {
        assertEquals(0, Rgb16Pack.toU16(-0.5f))
        assertEquals(0, Rgb16Pack.toU16(Float.NaN))
        assertEquals(65535, Rgb16Pack.toU16(1.5f))
        assertEquals(32768, Rgb16Pack.toU16(0.5f + 0.5f / 65535f))
        assertEquals(65535, Rgb16Pack.toU16(1f))
        assertEquals(0, Rgb16Pack.toU16(0f))

        // 1.0 half = 0x3C00, 0.5 half = 0x3800, 0.0 = 0x0000
        assertEquals(1f, Rgb16Pack.halfToFloat(0x3C00), 0f)
        assertEquals(0.5f, Rgb16Pack.halfToFloat(0x3800), 0f)
        assertEquals(0f, Rgb16Pack.halfToFloat(0x0000), 0f)
        assertEquals(0.25f, Rgb16Pack.halfToFloat(0x3400), 0f)
    }

    @Test
    fun packKeepsLogicalTopRowInBothReadbackModes() {
        val floats = floatArrayOf(0.5f, 1f, 0.25f, 1f, 0f, 0f, 0f, 1f)
        val halves = intArrayOf(0x3800, 0x3c00, 0x3400, 0x3c00, 0, 0, 0, 0x3c00)
        val floatSrc = ByteBuffer.allocateDirect(floats.size * 4).order(ByteOrder.nativeOrder())
        val halfSrc = ByteBuffer.allocateDirect(halves.size * 2).order(ByteOrder.nativeOrder())
        for (f in floats) floatSrc.putFloat(f)
        for (h in halves) halfSrc.putShort(h.toShort())
        val f = ByteArray(12)
        val h = ByteArray(12)
        Rgb16Pack.rgbaFloatsToRgb16Be(floatSrc, 1, 2, f, FloatArray(4))
        Rgb16Pack.rgbaHalvesToRgb16Be(halfSrc, 1, 2, h)
        assertTrue(f.contentEquals(h))
        assertEquals(listOf(0x80,0,0xff,0xff,0x40,0,0,0,0,0,0,0), f.map { it.toInt() and 0xff })
    }

    @Test
    fun readbackBandsStartAtLogicalTopAndKeepTheShortTail() {
        for ((height, limit, want) in listOf(
            Triple(19, 256, listOf(0 to 19)),
            Triple(257, 256, listOf(0 to 256, 256 to 1)),
            Triple(641, 256, listOf(0 to 256, 256 to 256, 512 to 129)),
            Triple(641, 128, listOf(0 to 128, 128 to 128, 256 to 128, 384 to 128, 512 to 128, 640 to 1))
        )) {
            val seen = mutableListOf<Pair<Int, Int>>()
            val rows = mutableListOf<Int>()
            Rgb16Pack.forEachTopDownStrip(height, limit) { origin, count ->
                seen.add(origin to count)
                rows.addAll(origin until origin + count)
            }
            assertEquals(want, seen)
            assertEquals((0 until height).toList(), rows)
        }
        assertEquals(128, Rgb16Pack.maxStripRows(4096, 641, 16))
        assertEquals(256, Rgb16Pack.maxStripRows(4096, 641, 8))
        assertEquals(19, Rgb16Pack.maxStripRows(640, 19, 8))
    }

    @Test
    fun floatingAndHalfStripsKeepEveryUniqueRowAcrossBoundaries() {
        val height = 641
        for (bytesPerPixel in listOf(8,16)) {
            val out = mutableListOf<Int>()
            // Small one-pixel row memory; use the real 4096-column band sizing to
            // cover distinct float and half strip boundaries without a large allocation.
            val stripRows = Rgb16Pack.maxStripRows(4096, height, bytesPerPixel)
            Rgb16Pack.forEachTopDownStrip(height, stripRows) { at, rows ->
                val buf = ByteBuffer.allocateDirect(bytesPerPixel * rows).order(ByteOrder.nativeOrder())
                for (y in at until at + rows) {
                    val marker = 0x3800 + y
                    if (bytesPerPixel == 8) repeat(4) { buf.putShort(marker.toShort()) }
                    else repeat(4) { buf.putFloat(Rgb16Pack.halfToFloat(marker)) }
                }
                val packed = ByteArray(6 * rows)
                if (bytesPerPixel == 8) Rgb16Pack.rgbaHalvesToRgb16Be(buf, 1, rows, packed)
                else Rgb16Pack.rgbaFloatsToRgb16Be(buf, 1, rows, packed, FloatArray(4))
                for (j in 0 until rows) {
                    out.add(((packed[6 * j].toInt() and 0xff) shl 8) or (packed[6 * j + 1].toInt() and 0xff))
                }
            }
            assertEquals((0 until height).map { Rgb16Pack.toU16(Rgb16Pack.halfToFloat(0x3800 + it)) },out)
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun sampleRgb16(width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height * 6)
        var p = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val r = (0x1000 + y * 0x0100 + x * 0x0010) and 0xFFFF
                val g = (0x8000 + y * 0x0200 + x * 0x0020) and 0xFFFF
                val b = (0xF000 - y * 0x0100 - x * 0x0005) and 0xFFFF
                out[p++] = (r ushr 8).toByte(); out[p++] = r.toByte()
                out[p++] = (g ushr 8).toByte(); out[p++] = g.toByte()
                out[p++] = (b ushr 8).toByte(); out[p++] = b.toByte()
            }
        }
        return out
    }

    private fun sampleExifInfo(width: Int, height: Int) = ExifInfo(
        date = Date(1_784_570_000_000L),
        description = "Kodak Portra 400 | Fuji Frontier SP-3000 | C-41",
        userComment = "SilverLab 0.42.0 | stock=kodak_portra_400 | ev=+0.25 | bit=PNG16",
        iso = 400,
        exposureTimeNs = 1_000_000_000L / 125L,
        fNumber = 2.8f,
        focalLengthMm = 35f,
        width = width,
        height = height
    )

    private fun u16le(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun u32le(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or
        ((b[o + 1].toInt() and 0xFF) shl 8) or
        ((b[o + 2].toInt() and 0xFF) shl 16) or
        ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun u32be(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 24) or
        ((b[o + 1].toInt() and 0xFF) shl 16) or
        ((b[o + 2].toInt() and 0xFF) shl 8) or
        (b[o + 3].toInt() and 0xFF)

    private fun inflate(data: ByteArray): ByteArray {
        val inf = Inflater()
        inf.setInput(data)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n > 0) out.write(buf, 0, n)
            else if (inf.needsInput()) break
        }
        inf.end()
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ PNG16

    @Test
    fun png16HasValidSignatureChunksBitDepthIccAndExif() {
        val w = 5
        val h = 3
        val src = sampleRgb16(w, h)
        val tmp = Files.createTempFile("sl_png16_", ".dat").toFile()
        val outFile = Files.createTempFile("sl_png16_", ".png").toFile()
        val enc = Png16Encoder(w, h, tmp) { width, height -> sampleExifInfo(width, height) }
        enc.writeRows(src, 1)
        enc.writeRows(src.copyOfRange(w * 6, src.size), h - 1)
        outFile.outputStream().use { enc.finishTo(it) }
        val png = outFile.readBytes()

        // Signature
        assertTrue(png.size > 60)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue(sig.contentEquals(png.copyOfRange(0, 8)))

        // Walk chunks, verify CRC and collect payloads
        val chunks = LinkedHashMap<String, ByteArray>()
        var p = 8
        val crc = CRC32()
        while (p < png.size) {
            val len = u32be(png, p)
            val type = String(png, p + 4, 4, Charsets.US_ASCII)
            val data = png.copyOfRange(p + 8, p + 8 + len)
            crc.reset()
            crc.update(png, p + 4, 4 + len)
            val expectedCrc = u32be(png, p + 8 + len).toLong() and 0xFFFFFFFFL
            assertEquals("CRC of chunk $type", expectedCrc, crc.value)
            assertFalse("duplicate chunk $type", chunks.containsKey(type))
            chunks[type] = data
            p += 12 + len
        }
        assertEquals(png.size, p)
        assertEquals(listOf("IHDR", "iCCP", "pHYs", "eXIf", "IDAT", "IEND"), chunks.keys.toList())

        // IHDR: 16-bit RGB
        val ihdr = chunks["IHDR"]!!
        assertEquals(13, ihdr.size)
        assertEquals(w, u32be(ihdr, 0))
        assertEquals(h, u32be(ihdr, 4))
        assertEquals(16, ihdr[8].toInt() and 0xFF) // bit depth
        assertEquals(2, ihdr[9].toInt() and 0xFF)  // color type RGB
        assertEquals(0, ihdr[10].toInt())
        assertEquals(0, ihdr[11].toInt())
        assertEquals(0, ihdr[12].toInt())

        // iCCP: name + compression 0 (deflate) + valid ICC profile with sRGB 'acsp' signature
        val iccp = chunks["iCCP"]!!
        val nameEnd = iccp.indexOfFirst { it.toInt() == 0 }
        assertEquals("sRGB IEC61966-2.1", String(iccp, 0, nameEnd, Charsets.US_ASCII))
        assertEquals(0, iccp[nameEnd + 1].toInt())
        val icc = inflate(iccp.copyOfRange(nameEnd + 2, iccp.size))
        assertEquals(icc.size, u32be(icc, 0))
        assertEquals("acsp", String(icc, 36, 4, Charsets.US_ASCII))
        assertEquals("RGB ", String(icc, 16, 4, Charsets.US_ASCII))
        val tagCount = u32be(icc, 128)
        assertEquals(9, tagCount)

        // IDAT: filter 0 + 16-bit big-endian RGB samples, same rows that were fed in
        val raw = inflate(chunks["IDAT"]!!)
        assertEquals(h * (1 + w * 6), raw.size)
        var rp = 0
        var sp = 0
        for (y in 0 until h) {
            assertEquals("filter byte row $y", 0, raw[rp].toInt())
            rp++
            for (x in 0 until w * 6) {
                assertEquals("pixel byte $y/$x", src[sp++].toInt(), raw[rp++].toInt())
            }
        }

        // EXIF via AndroidX ExifInterface (PNG eXIf chunk)
        val exif = ExifInterface(outFile)
        assertEquals(w.toString(), exif.getAttribute(ExifInterface.TAG_IMAGE_WIDTH))
        assertEquals(h.toString(), exif.getAttribute(ExifInterface.TAG_IMAGE_LENGTH))
        assertEquals("SilverLab", exif.getAttribute(ExifInterface.TAG_MAKE))
        assertEquals(GalleryExporter.SOFTWARE_TAG, exif.getAttribute(ExifInterface.TAG_SOFTWARE))
        assertTrue(exif.getAttribute(ExifInterface.TAG_USER_COMMENT)!!.contains("stock=kodak_portra_400"))
        assertTrue(exif.getAttribute(ExifInterface.TAG_USER_COMMENT)!!.contains("bit=PNG16"))
        assertEquals("400", exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY))
        // ExifInterface normalises rationals (e.g. "3500/100" or "35/1"): compare numerically.
        fun rational(s: String?): Double {
            val parts = (s ?: "").split("/")
            return if (parts.size == 2) parts[0].toDouble() / parts[1].toDouble() else parts[0].toDouble()
        }
        assertEquals(35.0, rational(exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH)), 1e-4)
        assertEquals(2.8, rational(exif.getAttribute(ExifInterface.TAG_F_NUMBER)), 1e-4)
        assertEquals(1.0 / 125.0, rational(exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)), 1e-6)
        assertTrue(exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)!!.contains("Portra 400"))

        outFile.delete()
        assertFalse("temp file removed after finish", tmp.exists())
    }

    @Test
    fun png16RejectsIncompleteOrOversizedInput() {
        val tmp = Files.createTempFile("sl_png16_bad_", ".dat").toFile()
        val enc = Png16Encoder(4, 4, tmp) { w, h -> sampleExifInfo(w, h) }
        enc.writeRows(ByteArray(4 * 6 * 2), 2)
        var threw = false
        try {
            enc.finishTo(ByteArrayOutputStream())
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("incomplete image must fail", threw)
        assertFalse(tmp.exists())

        val tmp2 = Files.createTempFile("sl_png16_bad2_", ".dat").toFile()
        val enc2 = Png16Encoder(4, 4, tmp2) { w, h -> sampleExifInfo(w, h) }
        ranCatching { enc2.writeRows(ByteArray(4 * 6 * 5), 5) }
        enc2.abort()
        assertFalse(tmp2.exists())
    }

    private inline fun ranCatching(block: () -> Unit): Boolean {
        return try {
            block(); false
        } catch (_: IllegalArgumentException) {
            true
        }
    }

    // ------------------------------------------------------------------ TIFF16

    private data class TiffEntry(val tag: Int, val type: Int, val count: Int, val valueField: Int)

    private fun parseTiffIfd(tiff: ByteArray, ifdStart: Int): Pair<List<TiffEntry>, Int> {
        val n = u16le(tiff, ifdStart)
        val list = ArrayList<TiffEntry>(n)
        var p = ifdStart + 2
        for (i in 0 until n) {
            val tag = u16le(tiff, p)
            val type = u16le(tiff, p + 2)
            val count = u32le(tiff, p + 4)
            val value = u32le(tiff, p + 8)
            list.add(TiffEntry(tag, type, count, value))
            p += 12
        }
        return list to u32le(tiff, p)
    }

    private fun tiffEntry(tiff: ByteArray, e: TiffEntry): ByteArray {
        val size = when (e.type) {
            2, 7 -> e.count
            3 -> e.count * 2
            4 -> e.count * 4
            5 -> e.count * 8
            else -> e.count
        }
        return if (size <= 4) {
            // inline: bytes as stored little-endian in the value field
            ByteArray(4).also {
                it[0] = e.valueField.toByte(); it[1] = (e.valueField ushr 8).toByte()
                it[2] = (e.valueField ushr 16).toByte(); it[3] = (e.valueField ushr 24).toByte()
            }.copyOfRange(0, size)
        } else {
            val off = e.valueField
            tiff.copyOfRange(off, off + size)
        }
    }

    private fun tiffAscii(tiff: ByteArray, e: TiffEntry): String =
        String(tiffEntry(tiff, e), Charsets.UTF_8).trimEnd('\u0000')

    @Test
    fun tiff16HasValidHeader16BitSamplesDeflateStripsIccAndExif() {
        val w = 6
        val h = 35 // rowsPerStrip = 32 -> two strips (32 + 3 rows)
        val src = sampleRgb16(w, h)
        val tmp = Files.createTempFile("sl_tiff16_", ".dat").toFile()
        val outFile = Files.createTempFile("sl_tiff16_", ".tif").toFile()
        val enc = Tiff16Encoder(w, h, tmp) { width, height ->
            sampleExifInfo(width, height).copy(
                userComment = sampleExifInfo(width, height).userComment.replace("bit=PNG16", "bit=TIFF16")
            )
        }
        enc.writeRows(src.copyOfRange(0, w * 6 * 10), 10)
        enc.writeRows(src.copyOfRange(w * 6 * 10, src.size), h - 10)
        outFile.outputStream().use { enc.finishTo(it) }
        val tiff = outFile.readBytes()

        // Header: little-endian TIFF, magic 42, IFD0 at offset 8
        assertEquals('I'.code.toByte(), tiff[0])
        assertEquals('I'.code.toByte(), tiff[1])
        assertEquals(42, u16le(tiff, 2))
        assertEquals(8, u32le(tiff, 4))

        val (ifd0, nextIfd) = parseTiffIfd(tiff, 8)
        assertEquals(0, nextIfd)
        assertTrue("IFD0 sorted by tag", ifd0.map { it.tag }.let { it == it.sorted() })
        val byTag = ifd0.associateBy { it.tag }

        // Image structure: 16-bit RGB, Adobe Deflate (8), 3 samples/px, chunky
        assertEquals(w, u32le(tiffEntry(tiff, byTag[0x0100]!!), 0))
        assertEquals(h, u32le(tiffEntry(tiff, byTag[0x0101]!!), 0))
        val bits = tiffEntry(tiff, byTag[0x0102]!!)
        assertEquals(6, bits.size)
        assertEquals(16, u16le(bits, 0)); assertEquals(16, u16le(bits, 2)); assertEquals(16, u16le(bits, 4))
        assertEquals(8, u16le(tiffEntry(tiff, byTag[0x0103]!!), 0))   // compression
        assertEquals(2, u16le(tiffEntry(tiff, byTag[0x0106]!!), 0))   // photometric RGB
        assertEquals(3, u16le(tiffEntry(tiff, byTag[0x0115]!!), 0))   // samples/pixel
        assertEquals(32, u32le(tiffEntry(tiff, byTag[0x0116]!!), 0))   // rows/strip
        assertEquals(1, u16le(tiffEntry(tiff, byTag[0x011C]!!), 0))   // planar chunky
        assertEquals(2, u16le(tiffEntry(tiff, byTag[0x0128]!!), 0))   // resolution unit inch
        val sampleFmt = tiffEntry(tiff, byTag[0x0153]!!)
        assertEquals(6, sampleFmt.size)
        assertEquals(1, u16le(sampleFmt, 0)); assertEquals(1, u16le(sampleFmt, 2)); assertEquals(1, u16le(sampleFmt, 4))
        assertEquals(300, u32le(tiffEntry(tiff, byTag[0x011A]!!), 0)) // XResolution numerator
        assertEquals(1, u32le(tiffEntry(tiff, byTag[0x011A]!!), 4))

        // ICC profile tag 34675 contains a valid sRGB profile
        val iccEntry = byTag[0x8773]!!
        assertEquals(7, iccEntry.type)
        val icc = tiffEntry(tiff, iccEntry)
        assertEquals("acsp", String(icc, 36, 4, Charsets.US_ASCII))

        // Strips: offsets and byte counts -> inflate -> little-endian RGB16 matching the source
        val offsets = tiffEntry(tiff, byTag[0x0111]!!)
        val counts = tiffEntry(tiff, byTag[0x0117]!!)
        assertEquals(2, byTag[0x0111]!!.count)
        assertEquals(2, byTag[0x0117]!!.count)
        assertEquals(0x0111, ifd0.first { it.tag == 0x0111 }.tag)
        val stripData = ByteArrayOutputStream()
        var expectedOffset = 0L
        for (i in 0 until 2) {
            val off = u32le(offsets, i * 4)
            val cnt = u32le(counts, i * 4)
            if (i == 0) expectedOffset = off.toLong()
            assertEquals(expectedOffset + if (i == 0) 0L else u32le(counts, 0).toLong(), off.toLong())
            val inflated = inflate(tiff.copyOfRange(off, off + cnt))
            stripData.write(inflated)
        }
        val decoded = stripData.toByteArray()
        assertEquals(w * h * 6, decoded.size)
        // Source samples are big-endian; TIFF "II" stores 16-bit samples little-endian.
        var p = 0
        while (p < decoded.size) {
            assertEquals("sample swap at $p", src[p + 1].toInt(), decoded[p].toInt())
            assertEquals("sample swap at ${p + 1}", src[p].toInt(), decoded[p + 1].toInt())
            p += 2
        }

        // EXIF IFD via tag 0x8769
        val exifPtr = byTag[0x8769]!!
        assertEquals(4, exifPtr.type)
        val (exifIfd, _) = parseTiffIfd(tiff, exifPtr.valueField)
        val exifByTag = exifIfd.associateBy { it.tag }
        val uc = tiffEntry(tiff, exifByTag[0x9286]!!)
        assertEquals("ASCII\u0000\u0000\u0000", String(uc, 0, 8, Charsets.US_ASCII))
        val ucText = String(uc, 8, uc.size - 8, Charsets.UTF_8)
        assertTrue(ucText.contains("stock=kodak_portra_400"))
        assertTrue(ucText.contains("bit=TIFF16"))
        assertEquals(400, u16le(tiffEntry(tiff, exifByTag[0x8827]!!), 0))
        val fn = tiffEntry(tiff, exifByTag[0x829D]!!)
        assertEquals(280, u32le(fn, 0)); assertEquals(100, u32le(fn, 4))
        val fl = tiffEntry(tiff, exifByTag[0x920A]!!)
        assertEquals(3500, u32le(fl, 0)); assertEquals(100, u32le(fl, 4))
        assertEquals(w, u32le(tiffEntry(tiff, exifByTag[0xA002]!!), 0))
        assertEquals(h, u32le(tiffEntry(tiff, exifByTag[0xA003]!!), 0))
        assertEquals("SilverLab", tiffAscii(tiff, byTag[0x010F]!!))
        assertTrue(tiffAscii(tiff, byTag[0x010E]!!).contains("Portra 400"))
        assertEquals("SilverLab 0.42.0", tiffAscii(tiff, byTag[0x0131]!!))
        // Date/time format yyyy:MM:dd HH:mm:ss
        val dt = tiffAscii(tiff, byTag[0x0132]!!)
        assertTrue(Regex("\\d{4}:\\d{2}:\\d{2} \\d{2}:\\d{2}:\\d{2}").matches(dt))

        outFile.delete()
        assertFalse("temp file removed after finish", tmp.exists())
    }

    @Test
    fun hiBitExportSinkCreatesEncoderLazilyAndValidatesCompleteness() {
        val w = 4
        val h = 2
        val tmp = Files.createTempFile("sl_sink_", ".dat").toFile()
        val sink = HiBitExportSink(ExportFormat.PNG16, tmp) { width, height -> sampleExifInfo(width, height) }
        assertFalse(sink.complete)
        val src = sampleRgb16(w, h)
        sink.onStrip(src, w, h, 1)
        assertFalse(sink.complete)
        assertTrue(sink.complete.not())
        assertEquals(w, sink.width)
        assertEquals(h, sink.height)
        sink.onStrip(src.copyOfRange(w * 6, src.size), w, h, 1)
        assertTrue(sink.complete)
        val out = ByteArrayOutputStream()
        sink.finishTo(out)
        val bytes = out.toByteArray()
        assertEquals(Png16Encoder.PNG_SIGNATURE.toList(), bytes.copyOfRange(0, 8).toList())
        assertFalse(tmp.exists())

        // Incomplete sink must refuse to finish
        val tmp2 = Files.createTempFile("sl_sink2_", ".dat").toFile()
        val sink2 = HiBitExportSink(ExportFormat.TIFF16, tmp2) { width, height -> sampleExifInfo(width, height) }
        sink2.onStrip(src, w, h, 1)
        var threw = false
        try {
            sink2.finishTo(ByteArrayOutputStream())
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        sink2.abort()
        assertFalse(tmp2.exists())
    }

    // ------------------------------------------------------------------ ExportFormat

    @Test
    fun exportFormatKeysAndMimeTypes() {
        assertEquals(ExportFormat.JPEG, ExportFormat.fromKey(null))
        assertEquals(ExportFormat.JPEG, ExportFormat.fromKey("garbage"))
        assertEquals(ExportFormat.PNG16, ExportFormat.fromKey("PNG16"))
        assertEquals(ExportFormat.TIFF16, ExportFormat.fromKey("TIFF16"))
        assertEquals("image/png", ExportFormat.PNG16.mimeType)
        assertEquals("image/tiff", ExportFormat.TIFF16.mimeType)
        assertTrue(ExportFormat.PNG16.isHiBit)
        assertTrue(ExportFormat.TIFF16.isHiBit)
        assertFalse(ExportFormat.JPEG.isHiBit)
        assertEquals("png", ExportFormat.PNG16.ext)
        assertEquals("tif", ExportFormat.TIFF16.ext)
        assertEquals("jpg", ExportFormat.JPEG.ext)
    }

    // ------------------------------------------------------------------ contact sheet layout

    private fun exposure(n: Int, ts: Long = 1_700_000_000_000L + n, iso: Int = 400) = RollExposure(
        id = "e$n",
        frameNumber = n,
        timestampMs = ts,
        dngPath = "/tmp/frame_$n.dng",
        thumbPath = null,
        stockId = "kodak_portra_400",
        scannerId = "noritsu_hs1800",
        iso = iso,
        exposureTimeNs = 10_000_000L,
        resolution = "4000×3000"
    )

    @Test
    fun contactSheetLayoutStaysInBoundsForEveryRollSize() {
        // 1, 4, 6, 7, 24 and a full 36-exposure roll
        for (count in listOf(1, 4, 6, 7, 24, 36)) {
            val spec = ContactSheetLayout.compute(count)
            assertEquals(count.coerceAtMost(6), spec.cols)
            assertEquals((count + spec.cols - 1) / spec.cols, spec.rows)
            assertEquals(spec.cols * spec.cellW + (spec.cols - 1) * spec.gapX + 2 * spec.marginX, spec.width)
            assertEquals(spec.headerHeight + spec.filmHeight + spec.footerHeight, spec.height)
            assertTrue(spec.height > spec.headerHeight + spec.footerHeight)
            val rects = ArrayList<IntArray>()
            for (i in 0 until count) {
                val x = spec.cellX(i)
                val y = spec.cellY(i)
                // fully inside the canvas and below the header / above the footer
                assertTrue(x >= spec.marginX && x + spec.frameW <= spec.width - spec.marginX)
                assertTrue(y >= spec.gridTop && y + spec.cellH <= spec.filmTop + spec.filmHeight - spec.sprocketBand)
                // no overlap with earlier cells
                for (r in rects) {
                    val overlap = x < r[0] + spec.cellW && r[0] < x + spec.cellW && y < r[1] + spec.cellH && r[1] < y + spec.cellH
                    assertFalse("cells overlap for count=$count", overlap)
                }
                rects.add(intArrayOf(x, y))
            }
        }
        // 36 frames -> 6 x 6 grid
        val full = ContactSheetLayout.compute(36)
        assertEquals(6, full.cols)
        assertEquals(6, full.rows)
        assertEquals(ContactSheetLayout.MAX_COLS, ContactSheetLayout.columnsFor(36))
        assertEquals(1, ContactSheetLayout.columnsFor(1))
    }

    @Test
    fun contactSheetOrdersExposuresChronologicallyAndSanitizesFileName() {
        val roll = FilmRoll(
            id = "r1",
            title = "Roll #03 • Kodak Portra 400 (17 Dec)",
            loadedStockId = "kodak_portra_400",
            maxExposures = 36,
            createdAtMs = 1_700_000_000_000L,
            exposures = listOf(exposure(3), exposure(1), exposure(2))
        )
        val ordered = ContactSheetLayout.orderedExposures(roll)
        assertEquals(listOf(1, 2, 3), ordered.map { it.frameNumber })
        assertEquals("01A", ordered.first().frameCode)
        assertEquals("Roll_03", ContactSheetLayout.fileSlug(roll.title))
        assertEquals("Roll", ContactSheetLayout.fileSlug("###"))
        assertTrue(ContactSheetLayout.fileSlug("Roll #1 " + "x".repeat(80)).length <= 32)
    }
}
