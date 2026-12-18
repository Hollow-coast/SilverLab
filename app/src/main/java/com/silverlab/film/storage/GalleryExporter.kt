package com.silverlab.film.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Gainmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Full processing & troubleshooting telemetry embedded into EXIF UserComment (even on Ultra HDR
 * JPEGs via safe APP1 splicing) and optionally rendered onto the native-style darkroom watermark.
 */
data class ExportMetadata(
    val stockId: String,
    val stockName: String,
    val process: String,
    val profileMode: String,
    val scannerId: String,
    val scannerName: String,
    val paperLutMode: String,
    val outputLutId: String?,
    val recipeId: String?,
    val userEv: Float,
    val autoEv: Float,
    val chemicalPushStops: Float,
    val printContrast: Float,
    val grainScale: Float,
    val grainMode: String,
    val halationScale: Float,
    val scannerWb: Float,
    val chromaDenoise: Float,
    val filmFormat: String,
    val vintageLens: Boolean,
    val ultraHdr: Boolean,
    val watermark: Boolean,
    val dateStamp: Boolean = false,
    val burstFrameCount: Int,
    val sceneCct: Int,
    val deviceTier: String,
    val gpuBackend: String,
    val monteCarloRays: Int,
    val developMs: Long,
    val vkFftMs: Long = 0L,
    val vkGrainMs: Long = 0L,
    val isCrop: Boolean = false,
    val cropZoom: Int = 1,
    val sourceDngName: String? = null,
    val d76Minutes: Float? = null,
    val hp5Reciprocity: com.silverlab.film.raw.Hp5Reciprocity.Actual? = null
) {
    /** Compact, greppable key=value string written into EXIF UserComment for bug reports & repro. */
    fun toExifUserComment(softwareTag: String): String = buildString {
        append(softwareTag)
        append(" | stock=").append(stockId).append("(").append(profileMode).append(")")
        append(" | scanner=").append(scannerId).append("(").append(paperLutMode).append(")")
        d76Minutes?.let {
            append(String.format(Locale.US, " | D76=%.2fmin,20C,small_tank,F-4016_p8,absolute_D", it))
        }
        hp5Reciprocity?.let {
            append(String.format(Locale.US, " | HP5_rec_t=%.6fs,eq=%.6fs,dEV=%+.6f,source=%s",
                it.seconds, it.equivalentSeconds, it.deltaEv, if (it.assumed) "assumed_single" else "native_bayer"))
        }
        if (!outputLutId.isNullOrBlank()) append(" | lut=").append(outputLutId)
        if (!recipeId.isNullOrBlank()) append(" | recipe=").append(recipeId)
        append(String.format(Locale.US, " | ev=%+.2f(u%+.2f,a%+.2f)", userEv + autoEv, userEv, autoEv))
        append(String.format(Locale.US, " | push=%+.1f | contrast=%.2f | wb=%.2f", chemicalPushStops, printContrast, scannerWb))
        append(String.format(Locale.US, " | grain=%.2f(%s,%s) | hal=%.2f | denoise=%.2f", grainScale, grainMode, filmFormat, halationScale, chromaDenoise))
        append(" | cct=").append(sceneCct).append("K | burst=").append(burstFrameCount).append("x")
        append(" | gpu=").append(gpuBackend).append(" | rays=").append(monteCarloRays).append(" | ms=").append(developMs)
        if (vkFftMs > 0L || vkGrainMs > 0L) append(" | vkMs=").append(vkFftMs).append("+").append(vkGrainMs)
        append(" | tier=").append(deviceTier)
        append(" | uhdr=").append(if (ultraHdr) 1 else 0)
        append(" | vintage=").append(if (vintageLens) 1 else 0)
        append(" | wm=").append(if (watermark) 1 else 0)
        append(" | ds=").append(if (dateStamp) 1 else 0)
        if (isCrop) append(" | crop=").append(cropZoom).append("x")
        if (!sourceDngName.isNullOrBlank()) append(" | src=").append(sourceDngName)
    }
}

object GalleryExporter {
    const val SOFTWARE_TAG = "SilverLab 0.42.0"

    /**
     * Writes a JPEG (or ISO 21496-1 Ultra HDR Gain Map JPEG on Android 14+ when [ultraHdr] is true)
     * into Pictures/SilverLab via MediaStore, embedding full diagnostic EXIF into BOTH standard
     * and Ultra HDR JPEGs without corrupting the trailing MPF Gainmap stream.
     */
    fun saveToGallery(
        context: Context,
        bitmap: Bitmap,
        stockId: String,
        isNegative: Boolean,
        description: String = "",
        iso: Int? = null,
        exposureTimeNs: Long? = null,
        fNumber: Float? = null,
        focalLengthMm: Float? = null,
        capturedAtMs: Long? = null,
        ultraHdr: Boolean = false,
        isSlideOrHalationStock: Boolean = false,
        watermark: Boolean = false,
        dateStamp: Boolean = false,
        metadata: ExportMetadata? = null
    ): String {
        val now = if (capturedAtMs != null && capturedAtMs > 0L) Date(capturedAtMs) else Date()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val unique = UUID.randomUUID().toString().replace("-", "").take(6)
        val useUltraHdr = ultraHdr && !isNegative && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        val suffix = when {
            isNegative -> "NEG"
            useUltraHdr -> "UHDR"
            else -> "PRINT"
        }
        val displayName = "SilverLab_${stockId}_${suffix}_${ts}_$unique.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SilverLab")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore entry")

        val tmpFile = File(context.cacheDir, "sl_export_${ts}_${unique}.jpg")
        val exifSeedFile = File(context.cacheDir, "sl_exif_${ts}_${unique}.jpg")
        var stampedBmp: Bitmap? = null
        var watermarkedBmp: Bitmap? = null
        try {
            val frameBmp = if (dateStamp && !isNegative) {
                applyQuartzDateStamp(bitmap, now).also { stampedBmp = it }
            } else {
                bitmap
            }
            val baseBmp = if (watermark && !isNegative) {
                applyDarkroomWatermark(
                    src = frameBmp,
                    metadata = metadata,
                    iso = iso,
                    exposureTimeNs = exposureTimeNs,
                    fNumber = fNumber,
                    focalLengthMm = focalLengthMm
                ).also { watermarkedBmp = it }
            } else {
                frameBmp
            }

            var exportBmp = baseBmp
            if (useUltraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                exportBmp = baseBmp.copy(Bitmap.Config.ARGB_8888, true)
                exportBmp.gainmap = buildFilmGainmap(exportBmp, isSlideOrHalationStock)
            }
            FileOutputStream(tmpFile).use { out ->
                if (!exportBmp.compress(Bitmap.CompressFormat.JPEG, 97, out)) {
                    throw IllegalStateException("JPEG compression failed")
                }
            }
            if (exportBmp !== baseBmp) {
                exportBmp.recycle()
            }

            val finalDesc = description.ifBlank { "SilverLab $stockId" }
            val userComment = metadata?.toExifUserComment(SOFTWARE_TAG)
                ?: "$SOFTWARE_TAG | stock=$stockId | desc=$finalDesc"

            if (!useUltraHdr) {
                writeExif(
                    file = tmpFile,
                    date = now,
                    description = finalDesc,
                    userComment = userComment,
                    iso = iso,
                    exposureTimeNs = exposureTimeNs,
                    fNumber = fNumber,
                    focalLengthMm = focalLengthMm
                )
            } else {
                // ExifInterface may drop the trailing gain map. Keep both JPEG streams and
                // update the MPF lengths/offsets affected by the APP1 metadata edit instead.
                injectExifIntoUltraHdrFile(
                    uhdrFile = tmpFile,
                    seedFile = exifSeedFile,
                    date = now,
                    description = finalDesc,
                    userComment = userComment,
                    iso = iso,
                    exposureTimeNs = exposureTimeNs,
                    fNumber = fNumber,
                    focalLengthMm = focalLengthMm
                )
            }

            resolver.openOutputStream(uri)?.use { out ->
                tmpFile.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Failed to open output stream")

            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return displayName
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            throw e
        } finally {
            stampedBmp?.recycle()
            watermarkedBmp?.recycle()
            tmpFile.delete()
            exifSeedFile.delete()
        }
    }

    /**
     * Roadmap 1.2: writes a clean 16-bit print master (PNG16 or TIFF16) into Pictures/SilverLab.
     *
     * [render] must run the 16-bit GPU pipeline (RGBA16F render targets + 16-bit strip read-back)
     * and feed the [HiBitExportSink]; it returns false when cancelled/failed. Watermark and date
     * stamp are intentionally not applied to masters. EXIF and the sRGB ICC profile are embedded
     * by the streaming encoders.
     */
    fun saveHiBitToGallery(
        context: Context,
        format: ExportFormat,
        stockId: String,
        isNegative: Boolean,
        description: String = "",
        iso: Int? = null,
        exposureTimeNs: Long? = null,
        fNumber: Float? = null,
        focalLengthMm: Float? = null,
        capturedAtMs: Long? = null,
        metadataProvider: () -> ExportMetadata? = { null },
        render: (HiBitExportSink) -> Boolean
    ): String {
        require(format.isHiBit) { "saveHiBitToGallery requires PNG16 or TIFF16" }
        val now = if (capturedAtMs != null && capturedAtMs > 0L) Date(capturedAtMs) else Date()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val unique = UUID.randomUUID().toString().replace("-", "").take(6)
        val suffix = if (isNegative) "NEG" else format.name
        val finalDesc = description.ifBlank { "SilverLab $stockId" }
        val tempFile = File(context.cacheDir, "sl_hibit_${ts}_${unique}.dat")
        val sink = HiBitExportSink(format, tempFile) { w, h ->
            // Built lazily in finishTo(), i.e. after the render, so telemetry (developMs, rays,
            // GPU backend) is final when EXIF is written.
            val baseComment = metadataProvider()?.toExifUserComment(SOFTWARE_TAG)
                ?: "$SOFTWARE_TAG | stock=$stockId | desc=$finalDesc"
            ExifInfo(
                date = now,
                description = finalDesc,
                userComment = "$baseComment | bit=${format.name}",
                iso = iso,
                exposureTimeNs = exposureTimeNs,
                fNumber = fNumber,
                focalLengthMm = focalLengthMm,
                width = w,
                height = h
            )
        }
        var uri: android.net.Uri? = null
        try {
            val ok = render(sink)
            if (!ok || !sink.complete) throw IllegalStateException("16-bit render failed or was cancelled")
            val displayName = "SilverLab_${stockId}_${suffix}_${ts}_$unique.${format.ext}"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, format.mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SilverLab")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val inserted = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Failed to create MediaStore entry")
            uri = inserted
            resolver.openOutputStream(inserted)?.use { out -> sink.finishTo(out) }
                ?: throw IllegalStateException("Failed to open output stream")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            values.put(MediaStore.Images.Media.DATE_TAKEN, now.time)
            check(resolver.update(inserted, values, null, null) == 1) {
                "Could not publish the 16-bit image"
            }
            uri = null
            return displayName
        } finally {
            try {
                uri?.let { context.contentResolver.delete(it, null, null) }
            } catch (cleanupError: Exception) {
                android.util.Log.w("SilverLabExport", "Could not delete pending print master", cleanupError)
            } finally {
                sink.abort()
                tempFile.delete()
            }
        }
    }

    /**
     * Imprints an authentic 1990s 35mm point-and-shoot quartz LED date stamp (`'26 12 16`)
     * in the bottom-right corner with warm red-orange emulsion halation glow.
     */
    fun applyQuartzDateStamp(src: Bitmap, date: Date): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val w = out.width.toFloat()
        val h = out.height.toFloat()
        val shortSide = minOf(w, h)
        val stampText = SimpleDateFormat("''yy MM dd", Locale.US).format(date)
        val textSize = (shortSide * 0.036f).coerceIn(22f, 118f)
        val marginX = w * 0.055f
        val marginY = h * 0.048f

        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.textSize = textSize
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
            letterSpacing = 0.14f
        }
        val x = w - marginX
        val y = h - marginY

        // 3-layer optical emulsion bloom (deep red outer halo -> orange core -> warm amber center)
        val glowOuter = Paint(basePaint).apply {
            color = Color.argb(120, 255, 52, 12)
            setShadowLayer(textSize * 0.42f, 0f, 0f, Color.argb(185, 255, 42, 0))
        }
        val glowMid = Paint(basePaint).apply {
            color = Color.argb(215, 255, 118, 34)
            setShadowLayer(textSize * 0.16f, 0f, 0f, Color.argb(220, 255, 92, 18))
        }
        val coreHot = Paint(basePaint).apply {
            color = Color.argb(235, 255, 214, 148)
        }
        canvas.drawText(stampText, x, y, glowOuter)
        canvas.drawText(stampText, x, y, glowMid)
        canvas.drawText(stampText, x, y, coreHot)
        return out
    }

    /**
     * Renders a native-camera-style darkroom footer strip below [src] without cropping the frame.
     * Left: SilverLab film-canister emblem + Stock / Scanner.
     * Right: Shooting & processing telemetry (lens, aperture, shutter, ISO, burst, push, GPU).
     */
    fun applyDarkroomWatermark(
        src: Bitmap,
        metadata: ExportMetadata?,
        iso: Int?,
        exposureTimeNs: Long?,
        fNumber: Float?,
        focalLengthMm: Float?
    ): Bitmap {
        val w = src.width
        val h = src.height
        val barH = (minOf(w, h) * 0.082f).roundToInt().coerceIn(96, 260)
        val out = Bitmap.createBitmap(w, h + barH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.rgb(14, 14, 18))
        canvas.drawBitmap(src, 0f, 0f, null)

        val padX = (w * 0.036f).coerceAtLeast(24f)
        val barTop = h.toFloat()

        // Subtle darkroom divider hairline
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(42, 42, 52)
            strokeWidth = (barH * 0.012f).coerceAtLeast(1.5f)
        }
        canvas.drawLine(0f, barTop, w.toFloat(), barTop, linePaint)

        // Left: Minimalist 35mm film-canister emblem
        val iconH = barH * 0.48f
        val iconW = iconH * 0.72f
        val iconX = padX
        val iconY = barTop + (barH - iconH) * 0.5f
        val amber = Color.rgb(232, 141, 79)
        val canisterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(34, 34, 42) }
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = amber }
        val spoolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(180, 180, 192) }
        // Spool top cap
        canvas.drawRoundRect(
            RectF(iconX + iconW * 0.28f, iconY - iconH * 0.12f, iconX + iconW * 0.72f, iconY + iconH * 0.08f),
            iconW * 0.12f, iconW * 0.12f, spoolPaint
        )
        // Canister body
        canvas.drawRoundRect(
            RectF(iconX, iconY, iconX + iconW, iconY + iconH),
            iconW * 0.18f, iconW * 0.18f, canisterPaint
        )
        // Amber film band
        canvas.drawRect(
            iconX + iconW * 0.08f,
            iconY + iconH * 0.24f,
            iconX + iconW * 0.92f,
            iconY + iconH * 0.74f,
            accentPaint
        )

        val textX = iconX + iconW + padX * 0.55f
        val titleSize = (barH * 0.24f).coerceIn(18f, 58f)
        val subSize = (barH * 0.165f).coerceIn(13f, 40f)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = titleSize
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.04f
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(166, 166, 178)
            textSize = subSize
            typeface = Typeface.MONOSPACE
        }
        val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = amber
            textSize = subSize
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.08f
        }

        val stockTitle = (metadata?.stockName ?: "SILVERLAB FILM").uppercase(Locale.US)
        val scannerSub = buildString {
            append("SILVERLAB")
            if (metadata != null) {
                append(" • ").append(metadata.scannerName)
                append(" • ").append(metadata.filmFormat)
                if (!metadata.outputLutId.isNullOrBlank()) {
                    append(" • LUT")
                }
            }
        }
        val yLine1 = barTop + barH * 0.44f
        val yLine2 = barTop + barH * 0.75f
        canvas.drawText(stockTitle, textX, yLine1, titlePaint)
        canvas.drawText(scannerSub, textX, yLine2, subPaint)

        // Right: Camera optical & lab telemetry
        val rightTitlePaint = Paint(titlePaint).apply {
            textAlign = Paint.Align.RIGHT
            textSize = (barH * 0.20f).coerceIn(15f, 48f)
            color = Color.rgb(230, 230, 238)
        }
        val rightSubPaint = Paint(brandPaint).apply {
            textAlign = Paint.Align.RIGHT
            textSize = (barH * 0.155f).coerceIn(12f, 36f)
        }

        val camParts = mutableListOf<String>()
        if (focalLengthMm != null && focalLengthMm > 0f) {
            camParts += String.format(Locale.US, "%.1fmm", focalLengthMm)
        }
        if (fNumber != null && fNumber > 0f) {
            camParts += String.format(Locale.US, "f/%.1f", fNumber)
        }
        if (exposureTimeNs != null && exposureTimeNs > 0L) {
            camParts += formatShutterReadable(exposureTimeNs)
        }
        if (iso != null && iso > 0) {
            camParts += "ISO $iso"
        }
        val rightLine1 = if (camParts.isNotEmpty()) camParts.joinToString("  ") else "RAW_SENSOR"

        val labParts = mutableListOf<String>()
        if (metadata != null) {
            labParts += if (metadata.burstFrameCount > 1) "${metadata.burstFrameCount}× RAW" else "1× RAW"
            if (kotlin.math.abs(metadata.chemicalPushStops) >= 0.05f) {
                labParts += String.format(Locale.US, "PUSH %+.1f", metadata.chemicalPushStops)
            }
            labParts += String.format(Locale.US, "EV %+.2f", metadata.userEv + metadata.autoEv)
            labParts += metadata.gpuBackend
        } else {
            labParts += SOFTWARE_TAG
        }
        val rightLine2 = labParts.joinToString(" • ")

        val rightX = w - padX
        canvas.drawText(rightLine1, rightX, yLine1, rightTitlePaint)
        canvas.drawText(rightLine2, rightX, yLine2, rightSubPaint)

        return out
    }

    /**
     * Builds an Android 14+ (API 34+) Ultra HDR Gainmap at 1/4 resolution.
     * Shadows & midtones stay strictly at 1.0x (authentic film density), while specular highlights,
     * neon lamps and red halation bloom smoothly into HDR headroom (up to 3.5x on E-6 slides / CineStill 800T).
     */
    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    fun buildFilmGainmap(src: Bitmap, isSlideOrHalation: Boolean): Gainmap {
        val gw = (src.width / 4).coerceAtLeast(1)
        val gh = (src.height / 4).coerceAtLeast(1)
        val down = Bitmap.createScaledBitmap(src, gw, gh, true)
        val pixels = IntArray(gw * gh)
        down.getPixels(pixels, 0, gw, 0, 0, gw, gh)
        down.recycle()

        val gainPixels = IntArray(gw * gh)
        val knee = if (isSlideOrHalation) 0.50f else 0.60f
        val invSpan = 1f / (1f - knee)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            val rLin = r.toDouble().pow(2.2).toFloat()
            val gLin = g.toDouble().pow(2.2).toFloat()
            val bLin = b.toDouble().pow(2.2).toFloat()
            val lum = 0.2126f * rLin + 0.7152f * gLin + 0.0722f * bLin
            // Extra red halation boost for neon / CineStill 800T glow
            val halationGlow = if (isSlideOrHalation) ((rLin - gLin * 0.65f).coerceAtLeast(0f) * 0.45f) else 0f
            val energy = (lum + halationGlow).coerceIn(0f, 1.5f)
            val t = ((energy - knee) * invSpan).coerceIn(0f, 1f)
            val smooth = t * t * (3f - 2f * t)
            val gr = (smooth * 255f).roundToInt().coerceIn(0, 255)
            val gg = (smooth * (if (isSlideOrHalation) 0.88f else 1.0f) * 255f).roundToInt().coerceIn(0, 255)
            val gb = (smooth * (if (isSlideOrHalation) 0.82f else 1.0f) * 255f).roundToInt().coerceIn(0, 255)
            gainPixels[i] = (0xFF shl 24) or (gr shl 16) or (gg shl 8) or gb
        }

        val gainBmp = Bitmap.createBitmap(gw, gh, Bitmap.Config.ARGB_8888)
        gainBmp.setPixels(gainPixels, 0, gw, 0, 0, gw, gh)

        val maxRatio = if (isSlideOrHalation) 3.5f else 2.4f
        return Gainmap(gainBmp).apply {
            setRatioMin(1.0f, 1.0f, 1.0f)
            setRatioMax(maxRatio, maxRatio, maxRatio)
            setGamma(1.0f, 1.0f, 1.0f)
            setEpsilonSdr(0.01f, 0.01f, 0.01f)
            setEpsilonHdr(0.01f, 0.01f, 0.01f)
            setMinDisplayRatioForHdrTransition(1.0f)
            setDisplayRatioForFullHdr(maxRatio)
        }
    }

    /**
     * Generates a standards-compliant APP1 (Exif\0\0) segment via ExifInterface on a tiny 1x1 JPEG
     * and splices it into [uhdrFile]. Preserve XMP and both image streams while maintaining the
     * two-image MPF index. An unfamiliar index leaves the original Ultra HDR file unchanged.
     */
    private fun injectExifIntoUltraHdrFile(
        uhdrFile: File,
        seedFile: File,
        date: Date,
        description: String,
        userComment: String,
        iso: Int?,
        exposureTimeNs: Long?,
        fNumber: Float?,
        focalLengthMm: Float?
    ) {
        try {
            val tiny = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            FileOutputStream(seedFile).use { out ->
                tiny.compress(Bitmap.CompressFormat.JPEG, 50, out)
            }
            tiny.recycle()
            writeExif(
                file = seedFile,
                date = date,
                description = description,
                userComment = userComment,
                iso = iso,
                exposureTimeNs = exposureTimeNs,
                fNumber = fNumber,
                focalLengthMm = focalLengthMm
            )
            val app1Exif = extractApp1ExifSegment(seedFile.readBytes()) ?: return
            val uhdrBytes = uhdrFile.readBytes()
            val merged = spliceApp1ExifIntoJpeg(uhdrBytes, app1Exif) ?: return
            uhdrFile.writeBytes(merged)
        } catch (_: Exception) {
            // Best-effort: never fail an Ultra HDR save if EXIF splicing encounters an unexpected layout
        }
    }

    /** Extracts the raw `FF E1 [lenHi lenLo] Exif\0\0 ...` APP1 segment from a JPEG byte array. */
    internal fun extractApp1ExifSegment(jpeg: ByteArray): ByteArray? {
        if (jpeg.size < 4 || (jpeg[0].toInt() and 0xFF) != 0xFF || (jpeg[1].toInt() and 0xFF) != 0xD8) return null
        var pos = 2
        while (pos + 4 <= jpeg.size) {
            if ((jpeg[pos].toInt() and 0xFF) != 0xFF) break
            val marker = jpeg[pos + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break // SOS or EOI
            val segLen = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            if (segLen < 2 || pos + 2 + segLen > jpeg.size) break
            if (marker == 0xE1 && segLen >= 8 &&
                jpeg[pos + 4] == 'E'.code.toByte() &&
                jpeg[pos + 5] == 'x'.code.toByte() &&
                jpeg[pos + 6] == 'i'.code.toByte() &&
                jpeg[pos + 7] == 'f'.code.toByte() &&
                jpeg[pos + 8] == 0.toByte() &&
                jpeg[pos + 9] == 0.toByte()
            ) {
                return jpeg.copyOfRange(pos, pos + 2 + segLen)
            }
            pos += 2 + segLen
        }
        return null
    }

    /**
     * Adds/replaces Exif without touching either JPEG scan or the gain-map bytes. For the Android
     * two-image MPF, the primary size changes by the Exif segment delta; the secondary offset is
     * relative to the TIFF header and changes only if Exif lies after that header.
     */
    internal fun spliceApp1ExifIntoJpeg(jpeg: ByteArray, app1ExifSegment: ByteArray): ByteArray? {
        fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff
        fun ByteArray.u16be(at: Int) = (u8(at) shl 8) or u8(at + 1)
        val exifId = byteArrayOf(69, 120, 105, 102, 0, 0)
        val mpfId = byteArrayOf(77, 80, 70, 0)
        fun ByteArray.hasId(at: Int, end: Int, id: ByteArray) =
            end - at >= id.size && id.indices.all { this[at + it] == id[it] }

        if (jpeg.size < 4 || jpeg.u16be(0) != 0xffd8 ||
            app1ExifSegment.size < 10 || app1ExifSegment.u16be(0) != 0xffe1 ||
            app1ExifSegment.u16be(2) != app1ExifSegment.size - 2 ||
            !app1ExifSegment.hasId(4, app1ExifSegment.size, exifId)
        ) return null

        var exifStart = 2
        var exifEnd = 2
        var mpfStart = -1
        var mpfEnd = -1
        var pos = 2
        while (pos < jpeg.size) {
            if (jpeg.u8(pos++) != 0xff) return null
            while (pos < jpeg.size && jpeg.u8(pos) == 0xff) pos++
            if (pos == jpeg.size) return null
            val markerStart = pos - 1
            val marker = jpeg.u8(pos++)
            if (marker == 0xda || marker == 0xd9) break
            if (marker == 0 || marker in 0xd0..0xd8 || jpeg.size - pos < 2) return null
            val length = jpeg.u16be(pos)
            if (length < 2 || length > jpeg.size - pos) return null
            val end = pos + length
            if (marker == 0xe1 && jpeg.hasId(pos + 2, end, exifId)) {
                if (exifEnd != exifStart) return null
                exifStart = markerStart
                exifEnd = end
            }
            if (marker == 0xe2 && jpeg.hasId(pos + 2, end, mpfId)) {
                if (mpfStart >= 0) return null
                mpfStart = pos + 2 + mpfId.size
                mpfEnd = end
            }
            pos = end
        }

        val delta = app1ExifSegment.size - (exifEnd - exifStart)
        if (jpeg.size.toLong() + delta > Int.MAX_VALUE) return null
        val index = if (mpfStart >= 0) {
            twoImageMpf(jpeg, mpfStart, mpfEnd, pos) ?: return null
        } else null

        val out = ByteArray(jpeg.size + delta)
        jpeg.copyInto(out, 0, 0, exifStart)
        app1ExifSegment.copyInto(out, exifStart)
        jpeg.copyInto(out, exifStart + app1ExifSegment.size, exifEnd)
        if (index != null) {
            val shiftedHeader = exifEnd <= mpfStart
            val field = index.primarySizeField + if (shiftedHeader) delta else 0
            val dest = ByteBuffer.wrap(out).order(index.order)
            dest.putInt(field, index.primarySize + delta)
            if (!shiftedHeader) dest.putInt(field + 20, index.secondaryOffset + delta)
        }
        return out
    }

    private data class TwoImageMpf(
        val order: ByteOrder, val primarySizeField: Int, val primarySize: Int, val secondaryOffset: Int
    )

    /** Accept the two contiguous JPEGs emitted by Android, not a general MPO container. */
    private fun twoImageMpf(jpeg: ByteArray, tiff: Int, end: Int, headerEnd: Int): TwoImageMpf? {
        val extent = end - tiff
        if (extent < 8) return null
        val fields = ByteBuffer.wrap(jpeg)
        val order = when (fields.getShort(tiff).toInt()) {
            0x4949 -> ByteOrder.LITTLE_ENDIAN
            0x4d4d -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        fields.order(order)
        if (fields.getShort(tiff + 2).toInt() != 42) return null
        val ifd = fields.getInt(tiff + 4)
        if (ifd !in 8..extent - 6) return null
        val n = fields.getShort(tiff + ifd).toInt() and 0xffff
        if (n > (extent - ifd - 6) / 12) return null
        val ifdEnd = ifd + 6 + n * 12
        // Android's gain-map MP Index has no chained Attribute IFD. Do not edit other MPO layouts.
        if (fields.getInt(tiff + ifdEnd - 4) != 0) return null
        var sawTwo = false
        var entry = -1
        for (i in 0 until n) {
            val tag = tiff + ifd + 2 + i * 12
            when (fields.getShort(tag).toInt() and 0xffff) {
                0xb001 -> {
                    if (sawTwo || fields.getShort(tag + 2).toInt() != 4 ||
                        fields.getInt(tag + 4) != 1 || fields.getInt(tag + 8) != 2
                    ) return null
                    sawTwo = true
                }
                0xb002 -> {
                    if (entry >= 0 || fields.getShort(tag + 2).toInt() != 7 ||
                        fields.getInt(tag + 4) != 32
                    ) return null
                    entry = fields.getInt(tag + 8)
                    if (entry !in ifdEnd..extent - 32) return null
                }
            }
        }
        if (!sawTwo || entry < 0) return null
        val first = tiff + entry
        val primary = fields.getInt(first + 4)
        val secondarySize = fields.getInt(first + 20)
        val secondaryOff = fields.getInt(first + 24)
        if (fields.getInt(first + 8) != 0 ||
            primary !in headerEnd..jpeg.size - 4 || secondarySize != jpeg.size - primary ||
            secondaryOff != primary - tiff
        ) return null
        if (jpeg[primary - 2] != 0xff.toByte() || jpeg[primary - 1] != 0xd9.toByte() ||
            jpeg[primary] != 0xff.toByte() || jpeg[primary + 1] != 0xd8.toByte() ||
            jpeg[jpeg.lastIndex - 1] != 0xff.toByte() || jpeg.last() != 0xd9.toByte()
        ) return null
        return TwoImageMpf(order, first + 4, primary, secondaryOff)
    }

    /** EXIF is best-effort metadata: an embedding failure must not lose the exported photo. */
    private fun writeExif(
        file: File,
        date: Date,
        description: String,
        userComment: String,
        iso: Int?,
        exposureTimeNs: Long?,
        fNumber: Float?,
        focalLengthMm: Float?
    ) {
        try {
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_MAKE, "SilverLab")
            exif.setAttribute(ExifInterface.TAG_MODEL, "SilverLab Film Emulsion Engine (${Build.MODEL})")
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, SOFTWARE_TAG)
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, description)
            exif.setAttribute(ExifInterface.TAG_USER_COMMENT, userComment)
            val dateTime = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(date)
            exif.setAttribute(ExifInterface.TAG_DATETIME, dateTime)
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dateTime)
            exif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, dateTime)
            val offset = formatOffset(date)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME, offset)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, offset)
            exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, offset)
            exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())

            if (iso != null && iso > 0) {
                exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
                @Suppress("DEPRECATION")
                exif.setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, iso.toString())
            }
            if (exposureTimeNs != null && exposureTimeNs > 0L) {
                exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, formatExposureTime(exposureTimeNs))
            }
            if (fNumber != null && fNumber > 0f) {
                exif.setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", fNumber))
            }
            if (focalLengthMm != null && focalLengthMm > 0f) {
                exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, String.format(Locale.US, "%.2f", focalLengthMm))
            }
            exif.saveAttributes()
        } catch (_: Exception) {
        }
    }

    private fun formatExposureTime(ns: Long): String {
        val sec = ns / 1_000_000_000.0
        return if (sec > 0.0 && sec < 0.5) {
            val denom = (1.0 / sec).roundToInt().coerceAtLeast(1)
            "1/$denom"
        } else {
            val num = (sec * 1000.0).roundToInt().coerceAtLeast(1)
            "$num/1000"
        }
    }

    private fun formatShutterReadable(ns: Long): String {
        val sec = ns / 1_000_000_000.0
        return if (sec > 0.0 && sec < 0.5) {
            "1/${(1.0 / sec).roundToInt().coerceAtLeast(1)}s"
        } else {
            String.format(Locale.US, "%.1fs", sec)
        }
    }

    private fun formatOffset(date: Date): String {
        val offsetMs = TimeZone.getDefault().getOffset(date.time)
        val totalMinutes = kotlin.math.abs(offsetMs) / 60_000
        val hh = totalMinutes / 60
        val mm = totalMinutes % 60
        val sign = if (offsetMs < 0) '-' else '+'
        return String.format(Locale.US, "%c%02d:%02d", sign, hh, mm)
    }
}
