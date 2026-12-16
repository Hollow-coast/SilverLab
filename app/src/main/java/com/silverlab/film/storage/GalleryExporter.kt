package com.silverlab.film.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Gainmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.pow
import kotlin.math.roundToInt

object GalleryExporter {
    private const val SOFTWARE_TAG = "SilverLab 0.39.2"

    /**
     * Writes a JPEG (or ISO 21496-1 Ultra HDR Gain Map JPEG on Android 14+ when [ultraHdr] is true)
     * into Pictures/SilverLab via MediaStore.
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
        isSlideOrHalationStock: Boolean = false
    ): String {
        val now = Date()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)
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
        try {
            var exportBmp = bitmap
            if (useUltraHdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                exportBmp = bitmap.copy(Bitmap.Config.ARGB_8888, true)
                exportBmp.gainmap = buildFilmGainmap(exportBmp, isSlideOrHalationStock)
            }
            FileOutputStream(tmpFile).use { out ->
                if (!exportBmp.compress(Bitmap.CompressFormat.JPEG, 97, out)) {
                    throw IllegalStateException("JPEG compression failed")
                }
            }
            if (exportBmp !== bitmap) {
                exportBmp.recycle()
            }
            // Note: ExifInterface 1.3.7 rewrites the primary JPEG and strips trailing MPF gainmap
            // images after EOI, so for Ultra HDR we preserve the intact ISO 21496-1 MPF stream.
            if (!useUltraHdr) {
                writeExif(
                    file = tmpFile,
                    date = now,
                    description = description.ifBlank { "SilverLab $stockId" },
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
            tmpFile.delete()
        }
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

    /** EXIF is best-effort metadata: an embedding failure must not lose the exported photo. */
    private fun writeExif(
        file: File,
        date: Date,
        description: String,
        iso: Int?,
        exposureTimeNs: Long?,
        fNumber: Float?,
        focalLengthMm: Float?
    ) {
        try {
            val exif = ExifInterface(file.absolutePath)
            exif.setAttribute(ExifInterface.TAG_MAKE, "SilverLab")
            exif.setAttribute(ExifInterface.TAG_MODEL, "SilverLab Film Emulsion Engine")
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, SOFTWARE_TAG)
            exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, description)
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

    private fun formatOffset(date: Date): String {
        val offsetMs = TimeZone.getDefault().getOffset(date.time)
        val totalMinutes = kotlin.math.abs(offsetMs) / 60_000
        val hh = totalMinutes / 60
        val mm = totalMinutes % 60
        val sign = if (offsetMs < 0) '-' else '+'
        return String.format(Locale.US, "%c%02d:%02d", sign, hh, mm)
    }
}
