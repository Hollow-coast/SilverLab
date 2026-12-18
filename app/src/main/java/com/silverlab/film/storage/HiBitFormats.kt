package com.silverlab.film.storage

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * Roadmap 1.2 — pure-JVM building blocks for 16-bit print masters:
 *  - a compact, valid sRGB ICC v2 profile (used by PNG iCCP and TIFF ICC tag 34675);
 *  - a TIFF/EXIF IFD writer shared by PNG eXIf chunks and TIFF files;
 *  - streaming 16-bit RGB PNG (color type 2, bit depth 16, lossless) and TIFF (16-bit RGB,
 *    Adobe Deflate strips) encoders that consume big-endian RGB16 rows from [FilmGpuEngine].
 *
 * Everything in this file avoids Android framework classes so it can be unit-tested on the JVM.
 */

data class ExifInfo(
    val date: Date,
    val description: String,
    val userComment: String,
    val iso: Int?,
    val exposureTimeNs: Long?,
    val fNumber: Float?,
    val focalLengthMm: Float?,
    val width: Int,
    val height: Int,
    val software: String = GalleryExporter.SOFTWARE_TAG,
    val make: String = "SilverLab",
    val model: String = "SilverLab Film Emulsion Engine",
    val dpi: Int = 300
)

/** Common interface for the streaming 16-bit row encoders. */
internal interface Row16Encoder {
    fun writeRows(rgb16Be: ByteArray, rows: Int)
    fun finishTo(out: OutputStream)
    fun abort()
}

/**
 * Streaming sink passed to `FilmGpuEngine.develop(output16Bit = true)`. The encoder is created
 * lazily on the first strip because the final render dimensions are only known once the engine
 * reports them. Every method is called on the render thread.
 */
class HiBitExportSink(
    private val format: ExportFormat,
    private val tempFile: File,
    private val exifProvider: (Int, Int) -> ExifInfo
) : com.silverlab.film.engine.Rgb16StripSink {
    private var encoder: Row16Encoder? = null
    private var rowsWritten = 0

    var width: Int = 0
        private set
    var height: Int = 0
        private set

    val complete: Boolean
        get() = encoder != null && height > 0 && rowsWritten == height

    override fun onStrip(rgb16Be: ByteArray, width: Int, height: Int, rows: Int) {
        if (encoder == null) {
            this.width = width
            this.height = height
            encoder = when (format) {
                ExportFormat.TIFF16 -> Tiff16Encoder(width, height, tempFile, exifProvider)
                else -> Png16Encoder(width, height, tempFile, exifProvider)
            }
        }
        val enc = encoder ?: return
        require(width == this.width && height == this.height) { "strip dimensions changed mid-render" }
        enc.writeRows(rgb16Be, rows)
        rowsWritten += rows
    }

    /** Writes the container (PNG/TIFF) to [out] and removes the temporary compressed data file. */
    fun finishTo(out: OutputStream) {
        val enc = encoder ?: throw IllegalStateException("No 16-bit image was rendered")
        if (rowsWritten != height) {
            throw IllegalStateException("Incomplete 16-bit image: $rowsWritten/$height rows")
        }
        enc.finishTo(out)
    }

    fun abort() {
        encoder?.abort()
    }
}

/** Generates a minimal valid sRGB IEC61966-2.1 ICC v2 display profile (cached). */
object SrgbIccProfile {
    private val cached: ByteArray by lazy { build() }

    fun bytes(): ByteArray = cached.copyOf()

    private fun build(): ByteArray {
        // Tag payloads
        val descText = "sRGB IEC61966-2.1"
        val desc = ByteArrayOutputStream().apply {
            writeAscii32("desc")
            writeInt32(0) // reserved
            writeInt32(descText.length + 1)
            write(descText.toByteArray(Charsets.US_ASCII))
            write(0)
            // unicode language code + count, scriptcode code + count, 67-byte macintosh string
            writeInt32(0); writeInt32(0); writeShort16(0); write(0)
            write(ByteArray(67))
        }.toByteArray()
        val cprt = ByteArrayOutputStream().apply {
            writeAscii32("text")
            writeInt32(0)
            write("Public Domain sRGB profile".toByteArray(Charsets.US_ASCII))
            write(0)
        }.toByteArray()
        fun xyz(x: Double, y: Double, z: Double): ByteArray = ByteArrayOutputStream().apply {
            writeAscii32("XYZ ")
            writeInt32(0)
            writeS15Fixed16(x); writeS15Fixed16(y); writeS15Fixed16(z)
        }.toByteArray()
        fun curve(gamma: Double): ByteArray = ByteArrayOutputStream().apply {
            writeAscii32("curv")
            writeInt32(0)
            writeInt32(1)
            writeS15Fixed16(gamma)
        }.toByteArray()

        val tags: List<Pair<String, ByteArray>> = listOf(
            "bTRC" to curve(2.2),
            "bXYZ" to xyz(0.1430804, 0.0606169, 0.7141733),
            "cprt" to cprt,
            "desc" to desc,
            "gTRC" to curve(2.2),
            "gXYZ" to xyz(0.3850649, 0.7168786, 0.0971045),
            "rTRC" to curve(2.2),
            "rXYZ" to xyz(0.4360747, 0.2225045, 0.0139322),
            "wtpt" to xyz(0.9642, 1.0, 0.8249)
        )
        val headerSize = 128
        val tableSize = 4 + tags.size * 12
        var offset = align4(headerSize + tableSize)
        val dataOffsets = IntArray(tags.size)
        for (i in tags.indices) {
            dataOffsets[i] = offset
            offset = align4(offset + tags[i].second.size)
        }
        val total = offset
        val out = ByteArray(total)
        // Header
        writeU32(out, 0, total)
        writeU32(out, 4, 0) // preferred CMM
        writeU32(out, 8, 0x02100000) // ICC v2.1
        out[12] = 'm'.code.toByte(); out[13] = 'n'.code.toByte(); out[14] = 't'.code.toByte(); out[15] = 'r'.code.toByte()
        out[16] = 'R'.code.toByte(); out[17] = 'G'.code.toByte(); out[18] = 'B'.code.toByte(); out[19] = ' '.code.toByte()
        out[20] = 'X'.code.toByte(); out[21] = 'Y'.code.toByte(); out[22] = 'Z'.code.toByte(); out[23] = ' '.code.toByte()
        // Creation date: 2026-01-01 00:00:00
        writeU16BE(out, 24, 2026); writeU16BE(out, 26, 1); writeU16BE(out, 28, 1)
        out[36] = 'a'.code.toByte(); out[37] = 'c'.code.toByte(); out[38] = 's'.code.toByte(); out[39] = 'p'.code.toByte()
        // PCS illuminant D50
        writeS15Fixed16At(out, 68, 0.9642)
        writeS15Fixed16At(out, 72, 1.0)
        writeS15Fixed16At(out, 76, 0.8249)
        // Tag table
        writeU32(out, 128, tags.size)
        var tp = 132
        for (i in tags.indices) {
            val sig = tags[i].first.toByteArray(Charsets.US_ASCII)
            System.arraycopy(sig, 0, out, tp, 4)
            writeU32(out, tp + 4, dataOffsets[i])
            writeU32(out, tp + 8, tags[i].second.size)
            System.arraycopy(tags[i].second, 0, out, dataOffsets[i], tags[i].second.size)
            tp += 12
        }
        return out
    }

    private fun align4(v: Int) = (v + 3) and 3.inv()
    private fun ByteArrayOutputStream.writeAscii32(s: String) = write(s.toByteArray(Charsets.US_ASCII))
    private fun ByteArrayOutputStream.writeInt32(v: Int) {
        write(byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
    }
    private fun ByteArrayOutputStream.writeShort16(v: Int) {
        write(byteArrayOf((v ushr 8).toByte(), v.toByte()))
    }
    private fun ByteArrayOutputStream.writeS15Fixed16(v: Double) {
        val fixed = Math.round(v * 65536.0).toInt()
        writeInt32(fixed)
    }
    private fun writeS15Fixed16At(out: ByteArray, pos: Int, v: Double) {
        val fixed = Math.round(v * 65536.0).toInt()
        writeU32(out, pos, fixed)
    }
    internal fun writeU16BE(out: ByteArray, pos: Int, v: Int) {
        out[pos] = (v ushr 8).toByte(); out[pos + 1] = v.toByte()
    }
    internal fun writeU32(out: ByteArray, pos: Int, v: Int) {
        out[pos] = (v ushr 24).toByte(); out[pos + 1] = (v ushr 16).toByte()
        out[pos + 2] = (v ushr 8).toByte(); out[pos + 3] = v.toByte()
    }
}

/** Builds little-endian TIFF IFD blocks (EXIF for PNG eXIf, full image IFD + EXIF for TIFF). */
internal object TiffExif {
    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4
    private const val TYPE_RATIONAL = 5
    private const val TYPE_UNDEFINED = 7

    private data class Entry(val tag: Int, val type: Int, val count: Int, val value: ByteArray)

    private fun typeSize(type: Int): Int = when (type) {
        TYPE_SHORT -> 2
        TYPE_LONG -> 4
        TYPE_RATIONAL -> 8
        else -> 1
    }

    private fun align4(v: Int) = (v + 3) and 3.inv()

    private fun le16(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte())
    private fun le32(v: Long) = byteArrayOf(
        v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte()
    )

    private fun ascii(tag: Int, s: String): Entry {
        val raw = s.toByteArray(Charsets.UTF_8)
        val v = ByteArray(raw.size + 1)
        System.arraycopy(raw, 0, v, 0, raw.size)
        return Entry(tag, TYPE_ASCII, v.size, v)
    }

    private fun short(tag: Int, vararg vals: Int): Entry {
        val v = ByteArray(vals.size * 2)
        for (i in vals.indices) {
            v[i * 2] = vals[i].toByte()
            v[i * 2 + 1] = (vals[i] ushr 8).toByte()
        }
        return Entry(tag, TYPE_SHORT, vals.size, v)
    }

    private fun long(tag: Int, vararg vals: Long): Entry {
        val v = ByteArray(vals.size * 4)
        for (i in vals.indices) {
            val b = le32(vals[i])
            System.arraycopy(b, 0, v, i * 4, 4)
        }
        return Entry(tag, TYPE_LONG, vals.size, v)
    }

    private fun rational(tag: Int, vararg pairs: Pair<Long, Long>): Entry {
        val v = ByteArray(pairs.size * 8)
        for (i in pairs.indices) {
            val n = le32(pairs[i].first)
            val d = le32(pairs[i].second)
            System.arraycopy(n, 0, v, i * 8, 4)
            System.arraycopy(d, 0, v, i * 8 + 4, 4)
        }
        return Entry(tag, TYPE_RATIONAL, pairs.size, v)
    }

    private fun undefined(tag: Int, bytes: ByteArray): Entry =
        Entry(tag, TYPE_UNDEFINED, bytes.size, bytes)

    private fun formatDateTime(date: Date): String =
        SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(date)

    private fun formatOffset(date: Date): String {
        val offsetMs = TimeZone.getDefault().getOffset(date.time)
        val totalMinutes = kotlin.math.abs(offsetMs) / 60_000
        val hh = totalMinutes / 60
        val mm = totalMinutes % 60
        val sign = if (offsetMs < 0) '-' else '+'
        return String.format(Locale.US, "%c%02d:%02d", sign, hh, mm)
    }

    private fun basicIfd0(info: ExifInfo): List<Entry> = listOf(
        ascii(0x010E, info.description),
        ascii(0x010F, info.make),
        ascii(0x0110, info.model),
        short(0x0112, 1),
        ascii(0x0131, info.software),
        ascii(0x0132, formatDateTime(info.date))
    )

    private fun exifIfd(info: ExifInfo): List<Entry> {
        val list = mutableListOf<Entry>()
        val dt = formatDateTime(info.date)
        val off = formatOffset(info.date)
        if (info.exposureTimeNs != null && info.exposureTimeNs > 0L) {
            val sec = info.exposureTimeNs / 1_000_000_000.0
            val pair = if (sec < 0.5) {
                1L to kotlin.math.round(1.0 / sec).toLong().coerceAtLeast(1L)
            } else {
                kotlin.math.round(sec * 1000.0).toLong().coerceAtLeast(1L) to 1000L
            }
            list += rational(0x829A, pair)
        }
        if (info.fNumber != null && info.fNumber > 0f) {
            list += rational(0x829D, kotlin.math.round(info.fNumber * 100.0).toLong() to 100L)
        }
        if (info.iso != null && info.iso > 0) list += short(0x8827, info.iso)
        list += undefined(0x9000, "0232".toByteArray(Charsets.US_ASCII))
        list += ascii(0x9003, dt)
        list += ascii(0x9004, dt)
        list += ascii(0x9010, off)
        list += ascii(0x9011, off)
        list += ascii(0x9012, off)
        list += undefined(0x9101, byteArrayOf(1, 2, 3, 0))
        if (info.focalLengthMm != null && info.focalLengthMm > 0f) {
            list += rational(0x920A, kotlin.math.round(info.focalLengthMm * 100.0).toLong() to 100L)
        }
        list += undefined(0x9286, "ASCII\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII) + info.userComment.toByteArray(Charsets.UTF_8))
        list += short(0xA001, 1)
        list += long(0xA002, info.width.toLong())
        list += long(0xA003, info.height.toLong())
        return list
    }

    /** Serializes IFD0 (+ optional EXIF IFD) with all offsets relative to the TIFF header at 0. */
    private fun serialize(ifd0Raw: List<Entry>, exifRaw: List<Entry>?, baseOffset: Int): ByteArray {
        val ifd0 = ifd0Raw.toMutableList()
        if (exifRaw != null) ifd0 += Entry(0x8769, TYPE_LONG, 1, ByteArray(4))
        val sorted0 = ifd0.sortedBy { it.tag }
        val ptrIdx = if (exifRaw != null) sorted0.indexOfFirst { it.tag == 0x8769 } else -1

        fun tableSize(n: Int) = 2 + n * 12 + 4
        var rel = tableSize(sorted0.size)
        val overflow0 = HashMap<Int, Int>()
        for ((i, e) in sorted0.withIndex()) {
            val sz = e.count * typeSize(e.type)
            if (sz > 4) {
                rel = align4(rel)
                overflow0[i] = baseOffset + rel
                rel += sz
            }
        }
        val exifRel = align4(rel)
        val exifAbs = baseOffset + exifRel
        val final0 = if (exifRaw != null && ptrIdx >= 0) {
            sorted0.toMutableList().also { it[ptrIdx] = Entry(0x8769, TYPE_LONG, 1, le32(exifAbs.toLong())) }
        } else sorted0

        var total = if (exifRaw != null) exifRel + tableSize(exifRaw.size) else rel
        val overflowE = HashMap<Int, Int>()
        if (exifRaw != null) {
            var r = exifRel + tableSize(exifRaw.size)
            for ((i, e) in exifRaw.withIndex()) {
                val sz = e.count * typeSize(e.type)
                if (sz > 4) {
                    r = align4(r)
                    overflowE[i] = baseOffset + r
                    r += sz
                }
            }
            total = maxOf(total, r)
        }
        val buf = ByteArray(total - 0)
        fun writeIfd(start: Int, entries: List<Entry>, overflow: Map<Int, Int>) {
            var p = start
            buf[p++] = (entries.size and 0xFF).toByte()
            buf[p++] = ((entries.size ushr 8) and 0xFF).toByte()
            for ((i, e) in entries.withIndex()) {
                buf[p] = (e.tag and 0xFF).toByte(); buf[p + 1] = ((e.tag ushr 8) and 0xFF).toByte()
                buf[p + 2] = (e.type and 0xFF).toByte(); buf[p + 3] = ((e.type ushr 8) and 0xFF).toByte()
                val cnt = le32(e.count.toLong())
                System.arraycopy(cnt, 0, buf, p + 4, 4)
                val sz = e.count * typeSize(e.type)
                if (sz <= 4) {
                    System.arraycopy(e.value, 0, buf, p + 8, sz)
                } else {
                    val abs = overflow[i] ?: error("missing overflow offset")
                    System.arraycopy(le32(abs.toLong()), 0, buf, p + 8, 4)
                    System.arraycopy(e.value, 0, buf, abs - baseOffset, sz)
                }
                p += 12
            }
            // next IFD offset = 0 (already zero)
        }
        writeIfd(0, final0, overflow0)
        if (exifRaw != null) writeIfd(exifRel, exifRaw, overflowE)
        return buf
    }

    /** Full TIFF header + IFD0 + ExifIFD block for a PNG `eXIf` chunk. */
    fun buildExifTiffBlock(info: ExifInfo): ByteArray {
        val body = serialize(basicIfd0(info), exifIfd(info), baseOffset = 8)
        val out = ByteArray(8 + body.size)
        out[0] = 'I'.code.toByte(); out[1] = 'I'.code.toByte()
        out[2] = 42; out[3] = 0
        System.arraycopy(le32(8), 0, out, 4, 4)
        System.arraycopy(body, 0, out, 8, body.size)
        return out
    }

    /**
     * Image IFD0 + EXIF IFD block (without the 8-byte TIFF header) placed at [baseOffset] inside
     * the TIFF file. Strip offsets are absolute file offsets.
     */
    fun buildTiffIfdBlock(
        info: ExifInfo,
        stripOffsets: LongArray,
        stripByteCounts: LongArray,
        rowsPerStrip: Int,
        iccProfile: ByteArray,
        baseOffset: Int
    ): ByteArray {
        val entries = mutableListOf<Entry>()
        entries += basicIfd0(info) // ImageDescription, Make, Model, Orientation, Software, DateTime
        entries += long(0x0100, info.width.toLong())            // ImageWidth
        entries += long(0x0101, info.height.toLong())           // ImageLength
        entries += short(0x0102, 16, 16, 16)                    // BitsPerSample
        entries += short(0x0103, 8)                             // Compression = Adobe Deflate
        entries += short(0x0106, 2)                             // PhotometricInterpretation = RGB
        entries += long(0x0111, *stripOffsets.toList().toLongArray())   // StripOffsets
        entries += short(0x0115, 3)                             // SamplesPerPixel
        entries += long(0x0116, rowsPerStrip.toLong())          // RowsPerStrip
        entries += long(0x0117, *stripByteCounts.toList().toLongArray()) // StripByteCounts
        entries += rational(0x011A, info.dpi.toLong() to 1L)    // XResolution
        entries += rational(0x011B, info.dpi.toLong() to 1L)    // YResolution
        entries += short(0x011C, 1)                             // PlanarConfiguration = chunky
        entries += short(0x0128, 2)                             // ResolutionUnit = inch
        entries += short(0x0153, 1, 1, 1)                       // SampleFormat = unsigned int
        entries += undefined(0x8773, iccProfile)                // ICC Profile
        return serialize(entries, exifIfd(info), baseOffset)
    }

    fun rowByteCount(width: Int, height: Int): Long = width.toLong() * height.toLong() * 6L
}

/** Checks the sealed temp on the same descriptor used for the bounded copy. */
private inline fun copyCompleteCompressedData(
    tempFile: File,
    expectedBytes: Long,
    buffer: ByteArray,
    writePrefix: () -> Unit,
    writeBlock: (ByteArray, Int) -> Unit
) {
    FileInputStream(tempFile).use { input ->
        val actualBytes = input.channel.size()
        if (actualBytes < expectedBytes) {
            throw EOFException("Truncated compressed image data: $actualBytes/$expectedBytes bytes")
        }
        if (actualBytes != expectedBytes) {
            throw IOException("Unexpected compressed image data length: $actualBytes/$expectedBytes bytes")
        }
        writePrefix()
        var copied = 0L
        while (copied < expectedBytes) {
            val count = minOf(buffer.size.toLong(), expectedBytes - copied).toInt()
            var filled = 0
            while (filled < count) {
                val n = input.read(buffer, filled, count - filled)
                if (n <= 0) {
                    throw EOFException("Truncated compressed image data: ${copied + filled}/$expectedBytes bytes")
                }
                filled += n
            }
            writeBlock(buffer, count)
            copied += count
        }
    }
}

/** Lossless 16-bit RGB PNG encoder (color type 2, bit depth 16, zlib IDAT, iCCP + eXIf). */
internal class Png16Encoder(
    private val width: Int,
    private val height: Int,
    private val tempFile: File,
    private val exifProvider: (width: Int, height: Int) -> ExifInfo
) : Row16Encoder {
    private val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
    private val tempOut = FileOutputStream(tempFile)
    private val rowWithFilter = ByteArray(1 + width * 6)
    private val drain = ByteArray(64 * 1024)
    private var rowsWritten = 0
    private var closed = false
    private var deflaterEnded = false

    override fun writeRows(rgb16Be: ByteArray, rows: Int) {
        check(!closed) { "encoder closed" }
        require(rows >= 0 && rowsWritten + rows <= height) { "too many rows: ${rowsWritten + rows} > $height" }
        val rowBytes = width * 6
        require(rgb16Be.size >= rowBytes * rows) { "row buffer too small" }
        rowWithFilter[0] = 0 // filter type None
        for (r in 0 until rows) {
            System.arraycopy(rgb16Be, r * rowBytes, rowWithFilter, 1, rowBytes)
            deflater.setInput(rowWithFilter, 0, rowBytes + 1)
            while (!deflater.needsInput()) {
                val n = deflater.deflate(drain)
                if (n > 0) tempOut.write(drain, 0, n)
            }
        }
        rowsWritten += rows
    }

    private fun flushDeflater() {
        deflater.finish()
        while (!deflater.finished()) {
            val n = deflater.deflate(drain)
            if (n > 0) tempOut.write(drain, 0, n)
        }
        tempOut.flush()
    }

    override fun finishTo(out: OutputStream) {
        val err = when {
            closed -> "encoder closed"
            rowsWritten != height -> "incomplete image: $rowsWritten/$height rows"
            else -> null
        }
        if (err != null) {
            abort()
            throw IllegalStateException(err)
        }
        try {
            flushDeflater()
            tempOut.close()
            closed = true
            // Every byte returned by the deflater was written to the temp stream before close.
            val compressedBytes = deflater.bytesWritten
            val exif = TiffExif.buildExifTiffBlock(exifProvider(width, height))
            // Preserve the existing 64 KiB IDAT boundaries for valid exports.
            copyCompleteCompressedData(tempFile, compressedBytes, drain, writePrefix = {
                out.write(PNG_SIGNATURE)
                // IHDR
                val ihdr = ByteArray(13)
                SrgbIccProfile.writeU32(ihdr, 0, width)
                SrgbIccProfile.writeU32(ihdr, 4, height)
                ihdr[8] = 16 // bit depth
                ihdr[9] = 2  // color type RGB
                ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0
                writeChunk(out, "IHDR", ihdr, ihdr.size)
                // iCCP (sRGB IEC61966-2.1)
                val icc = SrgbIccProfile.bytes()
                val zIcc = deflateBytes(icc)
                val name = "sRGB IEC61966-2.1".toByteArray(Charsets.ISO_8859_1)
                val iccp = ByteArray(name.size + 2 + zIcc.size)
                System.arraycopy(name, 0, iccp, 0, name.size)
                iccp[name.size] = 0
                iccp[name.size + 1] = 0 // zlib compression
                System.arraycopy(zIcc, 0, iccp, name.size + 2, zIcc.size)
                writeChunk(out, "iCCP", iccp, iccp.size)
                // pHYs (300 dpi)
                val ppm = Math.round(300.0 / 0.0254).toInt()
                val phys = ByteArray(9)
                SrgbIccProfile.writeU32(phys, 0, ppm)
                SrgbIccProfile.writeU32(phys, 4, ppm)
                phys[8] = 1
                writeChunk(out, "pHYs", phys, phys.size)
                // eXIf before IDAT for maximum viewer compatibility
                writeChunk(out, "eXIf", exif, exif.size)
            }) { bytes, count -> writeChunk(out, "IDAT", bytes, count) }
            writeChunk(out, "IEND", ByteArray(0), 0)
            out.flush()
        } finally {
            abort()
        }
    }

    override fun abort() {
        // The compressed file can already be closed while the PNG is still being written.
        if (!deflaterEnded) {
            deflaterEnded = true
            try { deflater.end() } catch (_: Exception) {}
        }
        if (!closed) {
            closed = true
            try { tempOut.close() } catch (_: Exception) {}
        }
        try { tempFile.delete() } catch (_: SecurityException) {}
    }

    companion object {
        val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )

        private fun deflateBytes(data: ByteArray): ByteArray {
            val d = Deflater(Deflater.DEFAULT_COMPRESSION)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            d.setInput(data)
            d.finish()
            while (!d.finished()) {
                val n = d.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            d.end()
            return out.toByteArray()
        }

        private fun writeChunk(out: OutputStream, type: String, data: ByteArray, len: Int) {
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            val hdr = ByteArray(8)
            SrgbIccProfile.writeU32(hdr, 0, len)
            System.arraycopy(typeBytes, 0, hdr, 4, 4)
            out.write(hdr)
            if (len > 0) out.write(data, 0, len)
            val crc = CRC32()
            crc.update(typeBytes)
            if (len > 0) crc.update(data, 0, len)
            val c = crc.value.toInt()
            out.write(byteArrayOf((c ushr 24).toByte(), (c ushr 16).toByte(), (c ushr 8).toByte(), c.toByte()))
        }
    }
}

/** 16-bit RGB TIFF encoder (little-endian, Adobe Deflate strips, sRGB ICC + full EXIF). */
internal class Tiff16Encoder(
    private val width: Int,
    private val height: Int,
    private val tempFile: File,
    private val exifProvider: (width: Int, height: Int) -> ExifInfo
) : Row16Encoder {
    private val rowsPerStrip = minOf(32, height).coerceAtLeast(1)
    private val stripBuf = ByteArray(rowsPerStrip * width * 6)
    private val drain = ByteArray(64 * 1024)
    private var stripRows = 0
    private var stripFill = 0 // bytes filled in stripBuf
    private val tempOut = FileOutputStream(tempFile)
    private var deflater: Deflater? = null
    private val byteCounts = ArrayList<Long>()
    private var totalDataBytes = 0L
    private var rowsWritten = 0
    private var closed = false

    override fun writeRows(rgb16Be: ByteArray, rows: Int) {
        check(!closed) { "encoder closed" }
        require(rows >= 0 && rowsWritten + rows <= height) { "too many rows: ${rowsWritten + rows} > $height" }
        val rowBytes = width * 6
        require(rgb16Be.size >= rowBytes * rows) { "row buffer too small" }
        var srcRow = 0
        while (srcRow < rows) {
            val roomRows = rowsPerStrip - stripRows
            val take = minOf(roomRows, rows - srcRow)
            // TIFF byte order ("II" little-endian header) applies to 16-bit samples too: swap
            // every big-endian RGB16 sample from the GPU read-back into little-endian.
            var s = srcRow * rowBytes
            var d = stripFill
            val end = s + take * rowBytes
            while (s < end) {
                stripBuf[d] = rgb16Be[s + 1]
                stripBuf[d + 1] = rgb16Be[s]
                s += 2
                d += 2
            }
            stripFill += take * rowBytes
            stripRows += take
            srcRow += take
            if (stripRows == rowsPerStrip) flushStrip()
        }
        rowsWritten += rows
    }

    private fun flushStrip() {
        if (stripRows == 0) return
        var complete = false
        try {
            val def = deflater ?: Deflater(Deflater.DEFAULT_COMPRESSION).also { deflater = it }
            // Each TIFF strip is a complete, independently decodable zlib stream.
            if (byteCounts.isNotEmpty()) def.reset()
            def.setInput(stripBuf, 0, stripFill)
            def.finish()
            var written = 0L
            while (!def.finished()) {
                val n = def.deflate(drain)
                if (n > 0) {
                    tempOut.write(drain, 0, n)
                    written += n
                }
            }
            byteCounts.add(written)
            totalDataBytes += written
            stripRows = 0
            stripFill = 0
            complete = true
        } finally {
            // A partial strip has already changed the temp file and cannot be retried in place.
            if (!complete) abort()
        }
    }

    override fun finishTo(out: OutputStream) {
        val err = when {
            closed -> "encoder closed"
            rowsWritten != height -> "incomplete image: $rowsWritten/$height rows"
            else -> null
        }
        if (err != null) {
            abort()
            throw IllegalStateException(err)
        }
        try {
            flushStrip()
            releaseDeflater()
            tempOut.flush()
            tempOut.close()
            closed = true
            val info = exifProvider(width, height)
            val icc = SrgbIccProfile.bytes()
            val counts = byteCounts.toLongArray()
            require(counts.isNotEmpty())
            // Pass 1: placeholder strip offsets to learn the block size (offsets are fixed-size LONGs)
            val placeholder = LongArray(counts.size)
            val probeBlock = TiffExif.buildTiffIfdBlock(info, placeholder, counts, rowsPerStrip, icc, 8)
            val blockLen = probeBlock.size
            // Pass 2: real strip offsets start right after header (8) + IFD block
            val offsets = LongArray(counts.size)
            var pos = 8L + blockLen.toLong()
            for (i in counts.indices) {
                offsets[i] = pos
                pos += counts[i]
            }
            val block = TiffExif.buildTiffIfdBlock(info, offsets, counts, rowsPerStrip, icc, 8)
            require(block.size == blockLen) { "TIFF IFD size changed between passes" }
            copyCompleteCompressedData(tempFile, totalDataBytes, drain, writePrefix = {
                // Header: II, 42, IFD at offset 8
                out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0))
                out.write(block)
            }) { bytes, count -> out.write(bytes, 0, count) }
            out.flush()
        } finally {
            abort()
        }
    }

    private fun releaseDeflater() {
        val def = deflater ?: return
        deflater = null
        try { def.end() } catch (_: Exception) {}
    }

    override fun abort() {
        releaseDeflater()
        if (!closed) {
            closed = true
            try { tempOut.close() } catch (_: Exception) {}
        }
        try { tempFile.delete() } catch (_: SecurityException) {}
    }

    companion object {
        val TIFF_HEADER = byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0)
    }
}
