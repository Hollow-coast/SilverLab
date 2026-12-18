package com.silverlab.film.raw

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.silverlab.film.storage.withImportReadChecks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/**
 * Full 10/12/14/16-bit DNG / TIFF-EP decoder supporting:
 *  - Uncompressed (Compression = 1) 10/12/14/16-bit packed & unpacked Bayer CFA and 3-ch LinearRaw
 *  - Lossless JPEG SOF3 (Compression = 7) 10/12/14/16-bit Stripped & Tiled DNGs (OnePlus 13 Master/Pro RAW, GCam, Adobe DNG)
 *  - LinearizationTable (tag 50712) & ActiveArea optical margin crop (tag 50829)
 *  - Multi-threaded tile decoding across all CPU cores
 */
object DngDecoder {
    private const val TAG = "DngDecoder"

    /** Hard cap on decoded RAW pixels (80 MP) to fail cleanly instead of thrashing/OOM on hostile files. */
    private const val MAX_RAW_PIXELS = 80_000_000L
    private const val MAX_IFD_VALUES = 1_000_000

    fun decodeFromFile(file: File): RawFrame {
        val bytes = file.readBytes()
        val rotation = try {
            val exif = ExifInterface(file)
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }

        try {
            parseHighBitDepthDng(bytes, rotation, file.absolutePath)?.let { return it }
        } catch (e: OutOfMemoryError) {
            throw IllegalStateException("DNG is too large for available memory", e)
        } catch (e: Exception) {
            Log.w(TAG, "Native high-bit-depth DNG parse skipped (${e.message}), using ImageDecoder fallback")
        }

        val source = ImageDecoder.createSource(file)
        val bmp = decodeFallbackBitmap(source)
        return RawFrame(
            width = bmp.width,
            height = bmp.height,
            linearBitmap = bmp,
            sourceLabel = "Archived DNG",
            savedDngPath = file.absolutePath
        )
    }

    fun decodeFromUri(context: Context, uri: Uri, checkActive: () -> Unit = {}): RawFrame {
        checkActive()
        val bytes = context.contentResolver.openInputStream(uri)?.use {
            it.withImportReadChecks(checkActive).readBytes()
        } ?: throw IllegalStateException("Cannot read selected file")
        checkActive()

        val rotation = readExifRotation(context, uri)
        checkActive()

        try {
            val rawFrame = parseHighBitDepthDng(bytes, rotation, null, fromFilesForSfr = true, checkActive=checkActive)
            if (rawFrame != null) {
                Log.i(TAG, "Decoded high-bit-depth DNG: ${rawFrame.summaryString()}")
                return rawFrame
            }
        } catch (e: OutOfMemoryError) {
            throw IllegalStateException("DNG is too large for available memory", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Native 16-bit DNG parse skipped (${e.message}), using ImageDecoder fallback")
        }

        checkActive()
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val argbBitmap = decodeFallbackBitmap(source)

        return RawFrame(
            width = argbBitmap.width,
            height = argbBitmap.height,
            linearBitmap = argbBitmap,
            rotationDegrees = 0,
            sourceLabel = "Imported Image"
        )
    }

    private fun decodeFallbackBitmap(source: ImageDecoder.Source): Bitmap {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.isMutableRequired = false
            val maxDim = maxOf(info.size.width, info.size.height)
            if (maxDim > 4096) {
                val scale = 4096f / maxDim
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1)
                )
            }
        }
        return if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap
        else bitmap.copy(Bitmap.Config.ARGB_8888, false)
    }

    private fun readExifRotation(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private data class IfdInfo(
        var width: Int = 0,
        var height: Int = 0,
        var bitsPerSample: Int = 0,
        var compression: Int = 0,
        var photometric: Int = 0,
        var samplesPerPixel: Int = 1,
        var rowsPerStrip: Int = 0,
        var stripOffsets: IntArray? = null,
        var stripByteCounts: IntArray? = null,
        var tileWidth: Int = 0,
        var tileLength: Int = 0,
        var tileOffsets: IntArray? = null,
        var tileByteCounts: IntArray? = null,
        var subIfdOffsets: IntArray? = null,
        var cfaPattern: ByteArray? = null,
        var cfaPatternIsBayerSized: Boolean = false,
        var linearizationTable: IntArray? = null,
        var activeArea: IntArray? = null, // [top, left, bottom, right]
        var blackLevel: FloatArray? = null,
        var whiteLevel: Float? = null,
        var noiseProfile: FloatArray? = null,
        var noiseProfilePresent: Boolean = false,
        var cfaPlaneOrder: ByteArray? = null,
        var cfaLayout: Int? = null,
        var blackLevelRepeat: IntArray? = null,
        var sampleFormat: Int? = null,
        var dngActiveArea: DngBlackDeltas.Field? = null,
        var dngBlackRepeat: DngBlackDeltas.Field? = null,
        var dngBaseBlack: DngBlackDeltas.Field? = null,
        var dngWhite: DngBlackDeltas.Field? = null,
        var dngBlackDeltaH: DngBlackDeltas.Field? = null,
        var dngBlackDeltaV: DngBlackDeltas.Field? = null,
        var nrProcessing: NoiseAssessment.Processing? = null,
        var asShotNeutral: FloatArray? = null,
        var colorMatrix1: FloatArray? = null,
        var colorMatrix2: FloatArray? = null,
        var forwardMatrix1: FloatArray? = null,
        var forwardMatrix2: FloatArray? = null,
        var calibrationIlluminant1: Int? = null,
        var calibrationIlluminant2: Int? = null,
        var orientation: Int? = null,
        var iso: Int? = null,
        var apertureFNumber: Float? = null,
        var exposureSeconds: Double? = null,
        var dngVersion: Boolean = false,
        var cfaDimensions: IntArray? = null,
        var computational: Boolean = false,
        var nextIfdOffset: Int? = null,
        var focalLengthMm: Float? = null,
        var exifIfdOffset: Int? = null,
        var predictor: Int = 1,
        var jpegTables: ByteArray? = null
    )

    /**
     * Reads the ISO speed (tag 34855) from a DNG/TIFF archive written by DngCreator without decoding
     * the image. The archive tag is the authoritative value the camera HAL stored, so the archive
     * index and the DNG itself agree even when `CaptureResult.SENSOR_SENSITIVITY` differs slightly.
     */
    fun readDngIso(file: File): Int? = try {
        val size = minOf(file.length(), 262_144L).toInt()
        val bytes = ByteArray(size)
        var read = 0
        file.inputStream().use { input ->
            while (read < size) {
                val n = input.read(bytes, read, size - read)
                if (n <= 0) break
                read += n
            }
        }
        readDngIso(bytes, read)
    } catch (_: Exception) {
        null
    }

    internal fun readDngIso(bytes: ByteArray, length: Int = bytes.size): Int? {
        if (length < 16) return null
        val order = when {
            bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        val buf = try {
            ByteBuffer.wrap(bytes, 0, length).slice().order(order)
        } catch (_: Exception) {
            return null
        }
        if ((buf.getShort(2).toInt() and 0xFFFF) != 42) return null
        val ifd0 = readIfd(buf, buf.getInt(4)) ?: return null
        ifd0.iso?.let { return it }
        ifd0.exifIfdOffset?.let { off -> readIfd(buf, off)?.iso?.let { return it } }
        ifd0.subIfdOffsets?.forEach { off -> readIfd(buf, off)?.iso?.let { return it } }
        return null
    }

    internal fun parseHighBitDepthDng(bytes: ByteArray, fallbackRotation: Int, savedPath: String?): RawFrame? =
        parseHighBitDepthDng(bytes, fallbackRotation, savedPath, fromFilesForSfr = false)

    internal fun parseHighBitDepthDng(
        bytes: ByteArray, fallbackRotation: Int, savedPath: String?, fromFilesForSfr: Boolean,
        checkActive: () -> Unit = {},
    ): RawFrame? {
        if (bytes.size < 16) return null
        val order = when {
            bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        val buf = ByteBuffer.wrap(bytes).order(order)
        val magic = buf.getShort(2).toInt() and 0xFFFF
        if (magic != 42) return null

        val ifd0Offset = buf.getInt(4)
        val ifd0 = readIfd(buf, ifd0Offset) ?: return null

        val candidates = mutableListOf(ifd0)
        ifd0.subIfdOffsets?.forEach { subOff ->
            readIfd(buf, subOff)?.let { candidates.add(it) }
        }

        // Select the highest-resolution RAW IFD: Bayer CFA (32803) or LinearRaw (34892),
        // with Uncompressed (1) or Lossless JPEG SOF3 (7)
        val rawIfd = candidates
            .filter {
                (it.photometric == 32803 || it.photometric == 34892) &&
                    (it.compression == 1 || it.compression == 7) &&
                    it.width > 0 && it.height > 0 &&
                    ((it.stripOffsets != null && it.stripByteCounts != null) ||
                        (it.tileOffsets != null && it.tileByteCounts != null))
            }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: return null

        val fullW = rawIfd.width
        val fullH = rawIfd.height
        if (fullW <= 0 || fullH <= 0 || fullW.toLong() * fullH > MAX_RAW_PIXELS) {
            throw IllegalStateException("Unsupported DNG dimensions ${fullW}x$fullH")
        }
        val spp = rawIfd.samplesPerPixel.coerceIn(1, 4)
        val isBayer = rawIfd.photometric == 32803
        val outChannels = if (isBayer) 1 else 3

        val fullBuffer = ShortArray(fullW * fullH * outChannels)
        var detectedBitDepth = rawIfd.bitsPerSample.coerceIn(8, 16)
        val jpegTables = rawIfd.jpegTables ?: ifd0.jpegTables

        if (rawIfd.tileOffsets != null && rawIfd.tileByteCounts != null && rawIfd.tileWidth > 0 && rawIfd.tileLength > 0) {
            // Tiled DNG (standard for OnePlus / Qualcomm / Adobe DNG) — decode tiles in parallel!
            val tw = rawIfd.tileWidth
            val th = rawIfd.tileLength
            val tilesAcross = (fullW + tw - 1) / tw
            val tilesDown = (fullH + th - 1) / th
            val tileCount = minOf(rawIfd.tileOffsets!!.size, rawIfd.tileByteCounts!!.size, tilesAcross * tilesDown)
            val offsets = rawIfd.tileOffsets!!
            val counts = rawIfd.tileByteCounts!!

            val precisions = runBlocking(Dispatchers.Default) {
                (0 until tileCount).map { idx ->
                    async {
                        val tileX = (idx % tilesAcross) * tw
                        val tileY = (idx / tilesAcross) * th
                        if (tileX >= fullW || tileY >= fullH) return@async 0
                        decodeChunkIntoImage(
                            bytes = bytes,
                            buf = buf,
                            compression = rawIfd.compression,
                            bitsPerSample = rawIfd.bitsPerSample,
                            spp = spp,
                            outChannels = outChannels,
                            chunkOffset = offsets[idx],
                            chunkByteCount = counts[idx],
                            chunkW = tw,
                            chunkH = th,
                            dstX = tileX,
                            dstY = tileY,
                            fullW = fullW,
                            fullH = fullH,
                            dst = fullBuffer,
                            predictor = rawIfd.predictor,
                            jpegTables = jpegTables
                        )
                    }
                }.awaitAll()
            }
            precisions.firstOrNull { it > 0 }?.let { detectedBitDepth = it }
        } else {
            // Stripped DNG (standard for Android DngCreator)
            val offsets = rawIfd.stripOffsets!!
            val counts = rawIfd.stripByteCounts!!
            val rps = if (rawIfd.rowsPerStrip > 0) rawIfd.rowsPerStrip else fullH
            val maxStrips = (fullH + rps - 1) / rps
            val stripCount = minOf(offsets.size, counts.size, maxStrips)

            val precisions = runBlocking(Dispatchers.Default) {
                (0 until stripCount).map { idx ->
                    async {
                        val stripY = idx * rps
                        val stripH = minOf(rps, fullH - stripY)
                        if (stripH <= 0) 0 else {
                            decodeChunkIntoImage(
                                bytes = bytes,
                                buf = buf,
                                compression = rawIfd.compression,
                                bitsPerSample = rawIfd.bitsPerSample,
                                spp = spp,
                                outChannels = outChannels,
                                chunkOffset = offsets[idx],
                                chunkByteCount = counts[idx],
                                chunkW = fullW,
                                chunkH = stripH,
                                dstX = 0,
                                dstY = stripY,
                                fullW = fullW,
                                fullH = fullH,
                                dst = fullBuffer,
                                predictor = rawIfd.predictor,
                                jpegTables = jpegTables
                            )
                        }
                    }
                }.awaitAll()
            }
            precisions.firstOrNull { it > 0 }?.let { detectedBitDepth = it }
        }

        // Apply optional DNG LinearizationTable (Tag 50712)
        val linLut = rawIfd.linearizationTable ?: ifd0.linearizationTable
        if (linLut != null && linLut.isNotEmpty()) {
            val maxIdx = linLut.lastIndex
            for (i in fullBuffer.indices) {
                val v = (fullBuffer[i].toInt() and 0xFFFF).coerceIn(0, maxIdx)
                fullBuffer[i] = linLut[v].toShort()
            }
        }

        val cfaBytes = rawIfd.cfaPattern ?: ifd0.cfaPattern
        val planeOrder = rawIfd.cfaPlaneOrder ?: ifd0.cfaPlaneOrder
        // Apply optional DNG ActiveArea crop (Tag 50829: [top, left, bottom, right]).
        val active = rawIfd.activeArea ?: ifd0.activeArea
        val finalW: Int
        val finalH: Int
        val croppedBuffer: ShortArray
        val areaInside = active != null && active.size >= 4 &&
            active[0] >= 0 && active[1] >= 0 && active[2] <= fullH && active[3] <= fullW
        val crops = areaInside &&
            (active[0] > 0 || active[1] > 0 || active[2] < fullH || active[3] < fullW)
        val hasBlackDeltas = rawIfd.dngBlackDeltaH != null || rawIfd.dngBlackDeltaV != null
        // The declared Bayer plane is identical on Files import and archive reopen.
        // Keep measurement eligibility separate and reject ambiguous input provenance.
        val importedDng = fromFilesForSfr && savedPath == null
        val archivedDng = !fromFilesForSfr && !savedPath.isNullOrBlank()
        val allowPhaseSpan = (importedDng || archivedDng) &&
            rawIfd.bitsPerSample in 8..16 &&
            rawIfd.dngBlackRepeat?.let { it.type == 3 && it.count == 2 } == true &&
            when (val declared = rawIfd.dngActiveArea) {
                null -> active == null && ifd0.dngActiveArea == null
                else -> declared.count == 4 && rawIfd.activeArea?.size == 4 &&
                    when (declared.type) {
                        3 -> declared.start(buf, 8L) != null  // SHORT
                        4 -> declared.start(buf, 16L) != null // LONG
                        else -> false
                    }
            }
        // DNG 1.7.1: CFAPattern and BlackLevel start at ActiveArea, not stored (0,0).
        // Keep the existing crop for non-Bayer and alternate layouts.
        val blackRepeat = rawIfd.blackLevelRepeat ?: ifd0.blackLevelRepeat
        val exactBayer = (crops || hasBlackDeltas || allowPhaseSpan) && isBayer && rawIfd.samplesPerPixel == 1 &&
            (rawIfd.dngVersion || ifd0.dngVersion) &&
            (active == null || (areaInside && active.size == 4 && active[2] > active[0] && active[3] > active[1])) &&
            (rawIfd.cfaDimensions ?: ifd0.cfaDimensions)?.contentEquals(intArrayOf(2, 2)) == true &&
            (rawIfd.cfaLayout ?: ifd0.cfaLayout ?: 1) == 1 && NoiseAssessment.supportedPlaneOrder(planeOrder) &&
            (if (rawIfd.cfaPattern != null) rawIfd else ifd0).cfaPatternIsBayerSized &&
            cfaBytes?.takeIf { it.size == 4 }?.let { standardBayerPattern(it, 0) } != null &&
            (blackRepeat == null || blackRepeat.contentEquals(intArrayOf(1, 1)) ||
                blackRepeat.contentEquals(intArrayOf(2, 2)))
        if (crops) {
            val bottom = active[2]
            val right = active[3]
            val top = if (isBayer && !exactBayer) (active[0] and -2) else active[0]
            val left = if (isBayer && !exactBayer) (active[1] and -2) else active[1]
            val minExtent = if (exactBayer) 1 else 2
            finalW = (right - left).coerceAtLeast(minExtent)
            finalH = (bottom - top).coerceAtLeast(minExtent)
            croppedBuffer = ShortArray(finalW * finalH * outChannels)
            for (y in 0 until finalH) {
                val srcPos = ((top + y) * fullW + left) * outChannels
                val dstPos = y * finalW * outChannels
                System.arraycopy(fullBuffer, srcPos, croppedBuffer, dstPos, finalW * outChannels)
            }
        } else {
            finalW = fullW
            finalH = fullH
            croppedBuffer = fullBuffer
        }

        // A stored (possibly odd) crop origin is already encoded in both declared phases.
        val cfa = decodeCfaPattern(cfaBytes)
        val black = rawIfd.blackLevel ?: ifd0.blackLevel ?: floatArrayOf(0f, 0f, 0f, 0f)
        val black4 = when {
            black.size >= 4 -> floatArrayOf(black[0], black[1], black[2], black[3])
            black.size == 3 -> floatArrayOf(black[0], black[1], black[2], black[1])
            black.isNotEmpty() -> floatArrayOf(black[0], black[0], black[0], black[0])
            else -> floatArrayOf(0f, 0f, 0f, 0f)
        }
        val defaultWhite = ((1 shl detectedBitDepth) - 1).toFloat()
        val white = rawIfd.whiteLevel ?: ifd0.whiteLevel ?: defaultWhite
        // A declared-but-unsupported or unusable correction leaves the original
        // best-effort renderer intact. Do not mix one trustworthy axis with a bad one,
        // or interpret preview-IFD geometry/levels as a RAW calibration.
        val dngBlackDeltas = if ((hasBlackDeltas || allowPhaseSpan) && exactBayer &&
            (rawIfd.sampleFormat ?: 1) == 1 && rawIfd.cfaPatternIsBayerSized &&
            rawIfd.cfaDimensions?.contentEquals(intArrayOf(2, 2)) == true &&
            (rawIfd.activeArea != null || !crops)
        ) DngBlackDeltas.read(buf, finalW, finalH, rawIfd.dngBlackDeltaH, rawIfd.dngBlackDeltaV,
            rawIfd.dngBaseBlack, rawIfd.blackLevelRepeat, rawIfd.dngWhite, defaultWhite, allowPhaseSpan) else null
        val neutral = ifd0.asShotNeutral ?: rawIfd.asShotNeutral
        val cm1 = ifd0.colorMatrix1 ?: rawIfd.colorMatrix1
        val cm2 = ifd0.colorMatrix2 ?: rawIfd.colorMatrix2
        val fm1 = ifd0.forwardMatrix1 ?: rawIfd.forwardMatrix1
        val fm2 = ifd0.forwardMatrix2 ?: rawIfd.forwardMatrix2
        val ill1 = ifd0.calibrationIlluminant1 ?: rawIfd.calibrationIlluminant1 ?: ColorScience.ILLUMINANT_D65
        val ill2 = ifd0.calibrationIlluminant2 ?: rawIfd.calibrationIlluminant2
        // Adobe DNG 1.4 dual-illuminant 1/CCT interpolation of ForwardMatrix1/2 (preferred) or ColorMatrix1/2.
        val (colorMatrix, sceneCct) = ColorScience.computeDualIlluminantCameraToLinearSrgb(
            cm1 = cm1,
            ill1 = ill1,
            cm2 = cm2,
            ill2 = ill2,
            fm1 = fm1,
            fm2 = fm2,
            asShotNeutral = neutral
        )
        // Some DNG writers keep ISO / FNumber / FocalLength in the EXIF IFD (tag 34665).
        val exifIfd = ifd0.exifIfdOffset?.let { readIfd(buf, it) }
        val iso = ifd0.iso ?: rawIfd.iso ?: exifIfd?.iso
        val exposures = listOfNotNull(exifIfd?.exposureSeconds, ifd0.exposureSeconds, rawIfd.exposureSeconds)
        // If two IFDs disagree, do not propose a duration from ambiguous metadata.
        val exposure = exposures.firstOrNull()?.takeIf { first ->
            exposures.all { kotlin.math.abs(it - first) < 1e-6 * first }
        }
        val exposureNs = exposure?.takeIf { it < 1e6 }?.let { kotlin.math.round(it*1e9).toLong() }?.takeIf { it > 0L }
        val originalBayerContainer = isBayer && rawIfd.samplesPerPixel == 1 &&
            candidates.count { it.photometric == 32803 || it.photometric == 34892 } == 1 &&
            (ifd0.dngVersion || rawIfd.dngVersion) &&
            rawIfd.cfaDimensions?.contentEquals(intArrayOf(2,2)) == true &&
            rawIfd.cfaPattern?.map { it.toInt() }?.sorted() == listOf(0,1,1,2) &&
            !candidates.any { it.computational || it.nextIfdOffset != 0 } && exifIfd?.computational != true
        val rawLooksSingleCfa = originalBayerContainer && !Hp5Reciprocity.markedComputational(savedPath?.substringAfterLast('/'))
        val hp5Shutter = if (rawLooksSingleCfa) Hp5Shutter(Hp5ShutterSource.IMPORTED_CFA_UNVERIFIED, exposure)
            else Hp5Shutter.UNKNOWN
        val aperture = (ifd0.apertureFNumber ?: rawIfd.apertureFNumber ?: exifIfd?.apertureFNumber)
            ?.takeIf { it > 0f }
        val focalLength = (ifd0.focalLengthMm ?: rawIfd.focalLengthMm ?: exifIfd?.focalLengthMm)
            ?.takeIf { it > 0f }

        val rot = when (ifd0.orientation ?: rawIfd.orientation) {
            6 -> 90
            3 -> 180
            8 -> 270
            1 -> 0
            else -> fallbackRotation
        }

        val noiseIfd = if (rawIfd.noiseProfilePresent) rawIfd else ifd0
        val assessment = NoiseAssessment.fromDng(
            noiseIfd.noiseProfile, noiseIfd.noiseProfilePresent, planeOrder,
            rawIfd.nrProcessing ?: ifd0.nrProcessing ?: NoiseAssessment.Processing.UNKNOWN,
            nativeBayer = rawLooksSingleCfa && rawIfd.cfaPatternIsBayerSized &&
                rawIfd.cfaPattern?.let { (it[0].toInt() == 1 && it[3].toInt() == 1) ||
                    (it[1].toInt() == 1 && it[2].toInt() == 1) } == true
        )
        // Do not change the ordinary legacy path or use new diagnostic data
        // for rendering. A known non-RGB plane ordering is not safely indexable.
        val legacyNoise = if (NoiseAssessment.supportedPlaneOrder(planeOrder))
            SensorNoise.parse(rawIfd.noiseProfile ?: ifd0.noiseProfile) else null

        val compTag = if (rawIfd.compression == 7) "Lossless DNG" else "Uncompressed DNG"
        // Accepted native DNG bytes are already in memory. Do not re-open a
        // path, distinguish a rename, or keep an identity for a bitmap fallback.
        val phases = if (originalBayerContainer) Rms48Phases.fromOriginalContainer(bytes) else null

        return if (isBayer) {
            val fileInput = fromFilesForSfr && savedPath == null
            val declaredArea = active?.toList() ?: listOf(0,0,fullH,fullW)
            val qualified = fileInput && rawIfd === ifd0 && originalBayerContainer
            val sof3Check = if (qualified && rawIfd.compression == 7) {
                try {
                    Result.success(DngDensityProfile.prepareSof3(bytes,croppedBuffer.size,fullW,fullH,
                        finalW,finalH,cfa,declaredArea,checkActive))
                } catch (failure: PtcDenied) {
                    Result.failure(failure)
                }
            } else null
            val sof3Layout = sof3Check?.getOrNull()
            val sameWitnessRegion = sof3Layout?.metadata?.takeUnless(DngDensityProfile::isOdd)
                ?.let(DngDensityProfile::region)
            val levels = DngCodeLevels.inspect(
                buf, ifd0Offset, fullW, fullH, finalW, finalH,
                rawIfd === ifd0 && candidates.count { it.photometric == 32803 || it.photometric == 34892 } == 1 &&
                    !ifd0.computational && exifIfd?.computational != true,
                losslessPlane = croppedBuffer.takeIf { rawIfd.compression == 7 && rawLooksSingleCfa },
                sfrFilesPlane = croppedBuffer.takeIf {
                    fileInput && rawLooksSingleCfa && (rawIfd.compression == 1 || rawIfd.compression == 7)
                },
                densityRegion = sameWitnessRegion,
            )
            val density = when {
                !fileInput -> null
                rawIfd.compression != 1 && rawIfd.compression != 7 -> null
                !qualified -> DensityPrimary.Denied(PtcProblem.SOURCE)
                rawIfd.compression == 1 -> DngDensityProfile.bind(
                    bytes,croppedBuffer,fullW,fullH,finalW,finalH,cfa,declaredArea
                )
                sof3Layout != null -> DngDensityProfile.bindSof3(sof3Layout,croppedBuffer,levels,checkActive)
                else -> DensityPrimary.Denied((sof3Check?.exceptionOrNull() as? PtcDenied)?.reason ?: PtcProblem.STORAGE)
            }
            RawFrame(
                width = finalW,
                height = finalH,
                bayerData = croppedBuffer,
                sensorNoise = legacyNoise,
                noiseAssessment = assessment,
                cfaPattern = cfa,
                blackLevel = black4,
                whiteLevel = white,
                wbGains = ColorScience.wbGainsFromNeutral(neutral),
                colorMatrix = colorMatrix,
                rotationDegrees = rot,
                sourceLabel = compTag,
                iso = iso,
                exposureTimeNs = exposureNs,
                hp5Shutter = hp5Shutter,
                apertureFNumber = aperture,
                focalLengthMm = focalLength,
                bitDepth = detectedBitDepth,
                sceneCct = sceneCct,
                savedDngPath = savedPath,
                rms48Phases = phases,
                ptcPrimary = if (fileInput) {
                    when {
                        !qualified -> PtcPrimary.Denied(PtcProblem.SOURCE)
                        rawIfd.compression == 7 -> PtcDngReader.bindSof3(
                            bytes,croppedBuffer,fullW,fullH,finalW,finalH,cfa,declaredArea,levels
                        )
                        else -> PtcDngReader.bind(
                            bytes,croppedBuffer,fullW,fullH,finalW,finalH,cfa,declaredArea
                        )
                    }
                } else null,
                densityPrimary = density,
                rawCodeLevels = levels,
                dngBlackDeltas = dngBlackDeltas,
            )
        } else {
            RawFrame(
                width = finalW,
                height = finalH,
                linearRgb16Data = croppedBuffer,
                blackLevel = black4,
                whiteLevel = white,
                wbGains = ColorScience.wbGainsFromNeutral(neutral),
                colorMatrix = colorMatrix,
                rotationDegrees = rot,
                sourceLabel = "$compTag (LinearRaw)",
                iso = iso,
                noiseAssessment = assessment,
                exposureTimeNs = exposureNs,
                apertureFNumber = aperture,
                focalLengthMm = focalLength,
                bitDepth = detectedBitDepth,
                sceneCct = sceneCct,
                savedDngPath = savedPath
            )
        }
    }

    internal fun decodeChunkIntoImage(
        bytes: ByteArray,
        buf: ByteBuffer,
        compression: Int,
        bitsPerSample: Int,
        spp: Int,
        outChannels: Int,
        chunkOffset: Int,
        chunkByteCount: Int,
        chunkW: Int,
        chunkH: Int,
        dstX: Int,
        dstY: Int,
        fullW: Int,
        fullH: Int,
        dst: ShortArray,
        predictor: Int = 1,
        jpegTables: ByteArray? = null
    ): Int {
        if (chunkOffset < 0 || chunkByteCount < 0 || chunkOffset.toLong() + chunkByteCount.toLong() > bytes.size) {
            throw IllegalStateException("DNG chunk out of bounds")
        }

        val copyW = minOf(chunkW, fullW - dstX)
        val copyH = minOf(chunkH, fullH - dstY)
        if (copyW <= 0 || copyH <= 0) return bitsPerSample

        if (compression == 7) {
            val tile = LosslessJpegDecoder.decode(bytes, chunkOffset, chunkByteCount, jpegTables)
            val src = tile.samples

            if (outChannels == 1) {
                // Bayer CFA tile: handle 1-comp (W x H), 2-comp (W/2 x H), or 4-comp (W/2 x H/2 or W/4 x H).
                // Edge tiles are clipped to the image boundary, so their SOF3 dimensions are smaller
                // than chunkW/2 x chunkH/2 (e.g. ceil(copyW/2) x ceil(copyH/2)). Recognise the 2x2-block
                // layout by SOF fitting inside half the tile in BOTH axes; a sequential 4-comp raster
                // stays full tile height (H), so it is not caught here.
                val isQuarterBlocks = tile.numComponents == 4 &&
                    tile.sofWidth <= (chunkW + 1) / 2 && tile.sofHeight <= (chunkH + 1) / 2 &&
                    src.size >= tile.sofWidth * tile.sofHeight * 4
                if (isQuarterBlocks) {
                    for (sy in 0 until tile.sofHeight) {
                        val y0 = sy * 2
                        val y1 = y0 + 1
                        for (sx in 0 until tile.sofWidth) {
                            val x0 = sx * 2
                            val base = (sy * tile.sofWidth + sx) * 4
                            if (y0 < copyH && x0 < copyW) dst[(dstY + y0) * fullW + dstX + x0] = src[base]
                            if (y0 < copyH && x0 + 1 < copyW) dst[(dstY + y0) * fullW + dstX + x0 + 1] = src[base + 1]
                            if (y1 < copyH && x0 < copyW) dst[(dstY + y1) * fullW + dstX + x0] = src[base + 2]
                            if (y1 < copyH && x0 + 1 < copyW) dst[(dstY + y1) * fullW + dstX + x0 + 1] = src[base + 3]
                        }
                    }
                } else {
                    // Sequential raster row (covers 1-comp WxH, 2-comp (W/2)xH, 4-comp (W/4)xH)
                    val rowSamples = tile.sofWidth * tile.numComponents
                    val validW = minOf(copyW, rowSamples)
                    val validH = minOf(copyH, tile.sofHeight)
                    for (y in 0 until validH) {
                        System.arraycopy(src, y * rowSamples, dst, (dstY + y) * fullW + dstX, validW)
                    }
                }
            } else {
                // 3-channel LinearRaw tile
                val nc = tile.numComponents
                val validW = minOf(copyW, tile.sofWidth)
                val validH = minOf(copyH, tile.sofHeight)
                for (y in 0 until validH) {
                    val srcRow = y * tile.sofWidth * nc
                    val dstRow = ((dstY + y) * fullW + dstX) * 3
                    for (x in 0 until validW) {
                        dst[dstRow + x * 3] = src[srcRow + x * nc]
                        dst[dstRow + x * 3 + 1] = src[srcRow + x * nc + minOf(1, nc - 1)]
                        dst[dstRow + x * 3 + 2] = src[srcRow + x * nc + minOf(2, nc - 1)]
                    }
                }
            }
            return tile.precision
        } else {
            // Uncompressed (compression == 1): 16-bit or packed 10/12/14-bit.
            // Packed rows follow the Adobe DNG SDK (dng_read_image.cpp::ReadUncompressed):
            // MSB-first bit stream, restarted and byte-aligned at the beginning of every row.
            val totalChunkSamples = chunkW * chunkH * spp
            val unpacked = ShortArray(totalChunkSamples)
            val bitMask = (1 shl bitsPerSample.coerceIn(1, 16)) - 1
            when (bitsPerSample) {
                16 -> {
                    var pos = chunkOffset
                    val maxS = minOf(totalChunkSamples, chunkByteCount / 2)
                    for (i in 0 until maxS) {
                        unpacked[i] = buf.getShort(pos)
                        pos += 2
                    }
                }
                8, 10, 12, 14 -> {
                    val rowSamples = chunkW * spp
                    val rowBytes = (rowSamples * bitsPerSample + 7) / 8
                    val chunkEnd = chunkOffset + chunkByteCount
                    var rowBase = chunkOffset
                    for (y in 0 until chunkH) {
                        if (rowBase + rowBytes > chunkEnd) break
                        var bitAcc = 0
                        var bitCnt = 0
                        var bPos = rowBase
                        val dstRow = y * rowSamples
                        for (i in 0 until rowSamples) {
                            while (bitCnt < bitsPerSample) {
                                bitAcc = (bitAcc shl 8) or (bytes[bPos++].toInt() and 0xFF)
                                bitCnt += 8
                            }
                            val v = (bitAcc ushr (bitCnt - bitsPerSample)) and bitMask
                            bitCnt -= bitsPerSample
                            unpacked[dstRow + i] = v.toShort()
                        }
                        rowBase += rowBytes
                    }
                }
                // Unsupported bit depth must fail loudly so callers fall back to ImageDecoder
                // instead of silently producing a black frame from an all-zero buffer.
                else -> throw IllegalStateException("Unsupported DNG BitsPerSample $bitsPerSample")
            }

            // TIFF Predictor = 2 (horizontal differencing): undo per row, per component, modulo 2^P.
            if (predictor == 2) {
                for (y in 0 until chunkH) {
                    val row = y * chunkW * spp
                    for (x in 1 until chunkW) {
                        for (c in 0 until spp) {
                            val idx = row + x * spp + c
                            val prev = unpacked[idx - spp].toInt() and 0xFFFF
                            val cur = unpacked[idx].toInt() and 0xFFFF
                            unpacked[idx] = ((prev + cur) and bitMask).toShort()
                        }
                    }
                }
            }

            if (outChannels == 1) {
                for (y in 0 until copyH) {
                    System.arraycopy(unpacked, y * chunkW, dst, (dstY + y) * fullW + dstX, copyW)
                }
            } else {
                for (y in 0 until copyH) {
                    val srcRow = y * chunkW * spp
                    val dstRow = ((dstY + y) * fullW + dstX) * 3
                    for (x in 0 until copyW) {
                        dst[dstRow + x * 3] = unpacked[srcRow + x * spp]
                        dst[dstRow + x * 3 + 1] = unpacked[srcRow + x * spp + minOf(1, spp - 1)]
                        dst[dstRow + x * 3 + 2] = unpacked[srcRow + x * spp + minOf(2, spp - 1)]
                    }
                }
            }
            return bitsPerSample
        }
    }

    internal fun decodeCfaPattern(cfa: ByteArray?): CfaPattern {
        if (cfa == null || cfa.size < 4) return CfaPattern.RGGB
        // Handle both 4-byte raw CFAPattern (33422) and 8-byte EXIF CFAPattern with 2x2 header
        val start = if (cfa.size >= 8 && cfa[1].toInt() == 2 && cfa[3].toInt() == 2) 4 else 0
        if (start + 4 > cfa.size) return CfaPattern.RGGB
        return standardBayerPattern(cfa, start) ?: CfaPattern.RGGB
    }

    private fun standardBayerPattern(cfa: ByteArray, start: Int): CfaPattern? =
        when (List(4) { cfa[start + it].toInt() and 0xFF }) {
            listOf(0, 1, 1, 2) -> CfaPattern.RGGB
            listOf(1, 0, 2, 1) -> CfaPattern.GRBG
            listOf(1, 2, 0, 1) -> CfaPattern.GBRG
            listOf(2, 1, 1, 0) -> CfaPattern.BGGR
            else -> null
        }

    private fun readIfd(buf: ByteBuffer, offset: Int): IfdInfo? {
        if (offset < 0 || offset.toLong() + 2L > buf.capacity()) return null
        val count = buf.getShort(offset).toInt() and 0xFFFF
        val info = IfdInfo()
        var pos = offset + 2

        for (i in 0 until count) {
            if (pos + 12 > buf.capacity()) break
            val tag = buf.getShort(pos).toInt() and 0xFFFF
            val type = buf.getShort(pos + 2).toInt() and 0xFFFF
            val num = buf.getInt(pos + 4)
            val valOrOffPos = pos + 8
            fun rememberField(previous: DngBlackDeltas.Field?) =
                DngBlackDeltas.Field(if (previous == null && num in 1..MAX_IFD_VALUES) type else -1, num, valOrOffPos)
            when (tag) {
                339 -> info.sampleFormat = if (info.sampleFormat == null && type == 3 && num == 1)
                    readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0 else 0
                50713 -> info.dngBlackRepeat = rememberField(info.dngBlackRepeat)
                50714 -> info.dngBaseBlack = rememberField(info.dngBaseBlack)
                50715 -> info.dngBlackDeltaH = rememberField(info.dngBlackDeltaH)
                50716 -> info.dngBlackDeltaV = rememberField(info.dngBlackDeltaV)
                50717 -> info.dngWhite = rememberField(info.dngWhite)
                50829 -> info.dngActiveArea = rememberField(info.dngActiveArea)
            }
            if (num < 0 || num > MAX_IFD_VALUES) {
                pos += 12
                continue
            }

            when (tag) {
                256 -> info.width = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                257 -> info.height = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                258 -> info.bitsPerSample = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                259 -> info.compression = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                262 -> info.photometric = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                273 -> info.stripOffsets = readIntList(buf, type, num, valOrOffPos)
                274 -> info.orientation = readIntList(buf, type, num, valOrOffPos).firstOrNull()
                277 -> info.samplesPerPixel = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 1
                278 -> info.rowsPerStrip = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                279 -> info.stripByteCounts = readIntList(buf, type, num, valOrOffPos)
                317 -> info.predictor = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 1
                322 -> info.tileWidth = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                323 -> info.tileLength = readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0
                324 -> info.tileOffsets = readIntList(buf, type, num, valOrOffPos)
                325 -> info.tileByteCounts = readIntList(buf, type, num, valOrOffPos)
                330 -> info.subIfdOffsets = readIntList(buf, type, num, valOrOffPos)
                347 -> info.jpegTables = readByteList(buf, type, num, valOrOffPos)
                270,272,305 -> if (type == 2 && num in 1..256) {
                    val txt = readByteList(buf, type, num, valOrOffPos).toString(Charsets.US_ASCII)
                    info.computational = info.computational || Hp5Reciprocity.markedComputational(txt) ||
                        (tag == 305 && txt.startsWith("SilverLab "))
                }
                33421 -> if (type == 3 && num == 2) info.cfaDimensions = readIntList(buf,type,num,valOrOffPos)
                33434 -> if (type == 5 && num == 1) {
                    val at = buf.getInt(valOrOffPos)
                    if (at >= 0 && at.toLong()+8L <= buf.capacity()) {
                        val n = buf.getInt(at).toLong() and 0xffffffffL
                        val d = buf.getInt(at+4).toLong() and 0xffffffffL
                        if (n > 0L && d > 0L) info.exposureSeconds = n.toDouble() / d
                    }
                }
                50706 -> if (type == 1 && num == 4) info.dngVersion = buf.get(valOrOffPos).toInt() == 1
                33422 -> {
                    info.cfaPattern = readByteList(buf, type, num, valOrOffPos)
                    info.cfaPatternIsBayerSized = type == 1 && num == 4
                }
                33437 -> info.apertureFNumber = readFloatList(buf, type, num, valOrOffPos).firstOrNull()
                34665 -> info.exifIfdOffset = readIntList(buf, type, num, valOrOffPos).firstOrNull()
                34855 -> info.iso = readIntList(buf, type, num, valOrOffPos).firstOrNull()
                37386 -> info.focalLengthMm = readFloatList(buf, type, num, valOrOffPos).firstOrNull()
                50711 -> info.cfaLayout = if (type == 3 && num == 1)
                    readIntList(buf, type, num, valOrOffPos).firstOrNull() ?: 0 else 0
                50712 -> info.linearizationTable = readIntList(buf, type, num, valOrOffPos)
                50713 -> info.blackLevelRepeat = if (type == 3 && num == 2)
                    readIntList(buf, type, num, valOrOffPos) else intArrayOf()
                50714 -> info.blackLevel = readFloatList(buf, type, num, valOrOffPos)
                50717 -> info.whiteLevel = readFloatList(buf, type, num, valOrOffPos).firstOrNull()
                50721 -> info.colorMatrix1 = readFloatList(buf, type, num, valOrOffPos)
                50722 -> info.colorMatrix2 = readFloatList(buf, type, num, valOrOffPos)
                50710 -> info.cfaPlaneOrder = if (type == 1 && num in 1..8)
                    readByteList(buf,type,num,valOrOffPos) else byteArrayOf()
                50935 -> {
                    info.nrProcessing = NoiseAssessment.Processing.MALFORMED
                    if (type == 5 && num == 1) {
                        val at = buf.getInt(valOrOffPos)
                        if (at >= 0 && at.toLong()+8L <= buf.capacity()) {
                            val n = buf.getInt(at).toLong() and 0xffffffffL
                            val d = buf.getInt(at+4).toLong() and 0xffffffffL
                            info.nrProcessing = when {
                                n == 0L && d == 0L -> NoiseAssessment.Processing.UNKNOWN
                                d == 0L || n > d -> NoiseAssessment.Processing.MALFORMED
                                n == 0L -> NoiseAssessment.Processing.NONE
                                else -> NoiseAssessment.Processing.APPLIED
                            }
                        }
                    }
                }
                51041 -> {
                    info.noiseProfilePresent = true
                    if (type == 12 && num in listOf(2,6)) info.noiseProfile = readFloatList(buf,type,num,valOrOffPos)
                }
                50728 -> info.asShotNeutral = readFloatList(buf, type, num, valOrOffPos)
                50778 -> info.calibrationIlluminant1 = readIntList(buf, type, num, valOrOffPos).firstOrNull()
                50779 -> info.calibrationIlluminant2 = readIntList(buf, type, num, valOrOffPos).firstOrNull()
                50829 -> info.activeArea = readIntList(buf, type, num, valOrOffPos)
                50964 -> info.forwardMatrix1 = readFloatList(buf, type, num, valOrOffPos)
                50965 -> info.forwardMatrix2 = readFloatList(buf, type, num, valOrOffPos)
            }
            pos += 12
        }
        if (pos.toLong()+4L <= buf.capacity()) info.nextIfdOffset = buf.getInt(pos)
        return info
    }

    private fun typeSize(type: Int): Int = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11 -> 4
        5, 10, 12 -> 8
        else -> 1
    }

    private fun dataOffset(buf: ByteBuffer, type: Int, num: Int, valOrOffPos: Int): Int {
        val totalBytes = typeSize(type) * num
        return if (totalBytes <= 4) valOrOffPos else buf.getInt(valOrOffPos)
    }

    private fun readByteList(buf: ByteBuffer, type: Int, num: Int, valOrOffPos: Int): ByteArray {
        val off = dataOffset(buf, type, num, valOrOffPos)
        if (num <= 0 || num > MAX_IFD_VALUES) return ByteArray(0)
        if (off < 0 || off.toLong() + num > buf.capacity()) return ByteArray(0)
        return ByteArray(num) { idx -> buf.get(off + idx) }
    }

    private fun readIntList(buf: ByteBuffer, type: Int, num: Int, valOrOffPos: Int): IntArray {
        if (num <= 0 || num > MAX_IFD_VALUES) return IntArray(0)
        val off = dataOffset(buf, type, num, valOrOffPos)
        val size = typeSize(type)
        if (off < 0 || off.toLong() + num.toLong() * size > buf.capacity()) return IntArray(0)
        return IntArray(num) { idx ->
            val p = off + idx * size
            when (type) {
                1, 7 -> buf.get(p).toInt() and 0xFF
                3 -> buf.getShort(p).toInt() and 0xFFFF
                4 -> buf.getInt(p)
                8 -> buf.getShort(p).toInt()
                9 -> buf.getInt(p)
                else -> buf.getInt(p)
            }
        }
    }

    private fun readFloatList(buf: ByteBuffer, type: Int, num: Int, valOrOffPos: Int): FloatArray {
        if (num <= 0 || num > MAX_IFD_VALUES) return FloatArray(0)
        val off = dataOffset(buf, type, num, valOrOffPos)
        val size = typeSize(type)
        if (off < 0 || off.toLong() + num.toLong() * size > buf.capacity()) return FloatArray(0)
        return FloatArray(num) { idx ->
            val p = off + idx * size
            when (type) {
                3 -> (buf.getShort(p).toInt() and 0xFFFF).toFloat()
                4 -> buf.getInt(p).toFloat()
                5 -> {
                    val n = buf.getInt(p).toLong() and 0xFFFFFFFFL
                    val d = buf.getInt(p + 4).toLong() and 0xFFFFFFFFL
                    if (d != 0L) n.toFloat() / d.toFloat() else 0f
                }
                10 -> {
                    val n = buf.getInt(p)
                    val d = buf.getInt(p + 4)
                    if (d != 0) n.toFloat() / d.toFloat() else 0f
                }
                11 -> buf.getFloat(p)
                12 -> buf.getDouble(p).toFloat()
                else -> 0f
            }
        }
    }
}
