package com.silverlab.film.storage

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Roadmap 1.2: contact sheet geometry (pure JVM, unit-tested).
 *
 * Layout: dark poster with a header, a perforated 35 mm film band holding up to 6 columns of
 * frames (newest rolls usually fit in one 6-column row; a full 36-exposure roll becomes 6x6),
 * and a footer. Frame images are 3:2 landscape cells with a caption line underneath.
 */
data class ContactSheetSpec(
    val width: Int,
    val height: Int,
    val cols: Int,
    val rows: Int,
    val frameCount: Int,
    val marginX: Int,
    val headerHeight: Int,
    val footerHeight: Int,
    val sprocketBand: Int,
    val frameW: Int,
    val frameH: Int,
    val labelH: Int,
    val gapX: Int,
    val gapY: Int
) {
    val cellW: Int get() = frameW
    val cellH: Int get() = frameH + labelH
    val filmTop: Int get() = headerHeight
    val filmHeight: Int get() = sprocketBand + rows * cellH + (rows - 1) * gapY + sprocketBand
    val gridTop: Int get() = filmTop + sprocketBand

    /** Top-left pixel of frame [index] in exposure order (row-major, left to right). */
    fun cellX(index: Int): Int {
        require(index in 0 until frameCount) { "index $index out of 0..${frameCount - 1}" }
        val col = index % cols
        return marginX + col * (cellW + gapX)
    }

    fun cellY(index: Int): Int {
        require(index in 0 until frameCount) { "index $index out of 0..${frameCount - 1}" }
        val row = index / cols
        return gridTop + row * (cellH + gapY)
    }
}

object ContactSheetLayout {
    const val MAX_COLS = 6
    const val FRAME_W = 600
    const val FRAME_H = 400
    const val LABEL_H = 30
    const val GAP_X = 28
    const val GAP_Y = 34
    const val MARGIN_X = 54
    const val HEADER_H = 132
    const val FOOTER_H = 64
    const val SPROCKET_BAND = 48

    fun columnsFor(frameCount: Int): Int {
        require(frameCount > 0) { "frameCount must be positive" }
        return frameCount.coerceAtMost(MAX_COLS)
    }

    fun compute(frameCount: Int, cols: Int = columnsFor(frameCount)): ContactSheetSpec {
        require(frameCount > 0) { "frameCount must be positive" }
        require(cols in 1..MAX_COLS) { "cols must be in 1..$MAX_COLS" }
        val rows = (frameCount + cols - 1) / cols
        val contentW = cols * FRAME_W + (cols - 1) * GAP_X
        val width = contentW + 2 * MARGIN_X
        val filmH = SPROCKET_BAND + rows * (FRAME_H + LABEL_H) + (rows - 1) * GAP_Y + SPROCKET_BAND
        val height = HEADER_H + filmH + FOOTER_H
        return ContactSheetSpec(
            width = width,
            height = height,
            cols = cols,
            rows = rows,
            frameCount = frameCount,
            marginX = MARGIN_X,
            headerHeight = HEADER_H,
            footerHeight = FOOTER_H,
            sprocketBand = SPROCKET_BAND,
            frameW = FRAME_W,
            frameH = FRAME_H,
            labelH = LABEL_H,
            gapX = GAP_X,
            gapY = GAP_Y
        )
    }

    /** Contact sheets read chronologically: lowest frame number first (top-left). */
    fun orderedExposures(roll: FilmRoll): List<RollExposure> =
        roll.exposures.sortedWith(compareBy<RollExposure> { it.frameNumber }.thenBy { it.timestampMs })

    /** Safe filename stem derived from the roll title, e.g. "Roll #01 • Portra 400" -> "Roll_01". */
    fun fileSlug(rollTitle: String): String {
        val head = rollTitle.substringBefore("•").trim().ifEmpty { rollTitle }
        val cleaned = head.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_')
        return cleaned.ifEmpty { "Roll" }.take(32)
    }
}

/**
 * Renders a [FilmRoll] as a printable contact sheet and writes it to Pictures/SilverLab.
 */
object ContactSheetExporter {
    private const val BG = 0xFF0B0B0D.toInt()
    private const val FILM_BG = 0xFF070708.toInt()
    private const val PANEL = 0xFF16161A.toInt()
    private const val AMBER = 0xFFE88D4F.toInt()
    private const val DIM = 0xFF8E8E9A.toInt()
    private const val BORDER = 0xFF3E2C1E.toInt()
    private const val SPROCKET = 0xFF222228.toInt()

    /** Composes the sheet bitmap. Caller owns the returned bitmap and should recycle it. */
    fun render(context: Context, roll: FilmRoll): Bitmap {
        val exposures = ContactSheetLayout.orderedExposures(roll)
        require(exposures.isNotEmpty()) { "Roll has no exposures" }
        val spec = ContactSheetLayout.compute(exposures.size)
        val bmp = Bitmap.createBitmap(spec.width, spec.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(BG)

        val monoBold = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        val mono = Typeface.MONOSPACE

        // Header
        val header = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AMBER
            typeface = monoBold
            textSize = 40f
            letterSpacing = 0.08f
        }
        canvas.drawText("SILVERLAB • 35MM CONTACT SHEET", spec.marginX.toFloat(), 62f, header)
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = monoBold
            textSize = 34f
        }
        canvas.drawText(roll.title, spec.marginX.toFloat(), 108f, titlePaint)
        val rightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = DIM
            typeface = mono
            textSize = 26f
            textAlign = Paint.Align.RIGHT
        }
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(roll.createdAtMs))
        canvas.drawText(
            "${exposures.size}/${roll.maxExposures} EXP • $dateStr",
            (spec.width - spec.marginX).toFloat(), 62f, rightPaint
        )
        val stockName = exposures.lastOrNull()?.stockId ?: roll.loadedStockId
        canvas.drawText(stockName, (spec.width - spec.marginX).toFloat(), 100f, rightPaint)

        // Perforated film band
        canvas.drawRect(
            0f, spec.filmTop.toFloat(), spec.width.toFloat(),
            (spec.filmTop + spec.filmHeight).toFloat(),
            Paint().apply { color = FILM_BG }
        )
        val holePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SPROCKET }
        val holeW = 38f
        val holeH = 22f
        val holeStep = 58f
        var hx = 28f
        while (hx + holeW < spec.width - 20f) {
            // top band and bottom band
            canvas.drawRoundRect(
                RectF(hx, spec.filmTop + 13f, hx + holeW, spec.filmTop + 13f + holeH),
                6f, 6f, holePaint
            )
            val by = spec.filmTop + spec.filmHeight - 13f - holeH
            canvas.drawRoundRect(RectF(hx, by, hx + holeW, by + holeH), 6f, 6f, holePaint)
            hx += holeStep
        }

        val frameBg = Paint().apply { color = 0xFF1A1410.toInt() }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BORDER
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AMBER
            typeface = monoBold
            textSize = 24f
        }
        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = DIM
            typeface = mono
            textSize = 22f
            textAlign = Paint.Align.RIGHT
        }
        val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AMBER
            typeface = monoBold
            textSize = 28f
            textAlign = Paint.Align.CENTER
        }
        val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

        for ((i, exp) in exposures.withIndex()) {
            val x = spec.cellX(i)
            val y = spec.cellY(i)
            val frameRect = RectF(x.toFloat(), y.toFloat(), (x + spec.frameW).toFloat(), (y + spec.frameH).toFloat())
            canvas.drawRect(frameRect, frameBg)
            val thumb = decodeThumb(exp.thumbPath)
            if (thumb != null) {
                drawCenterCrop(canvas, thumb, frameRect, bitmapPaint)
                thumb.recycle()
            } else {
                canvas.drawText(
                    "RAW DNG",
                    frameRect.centerX(),
                    frameRect.centerY() + 10f,
                    placeholderPaint
                )
            }
            canvas.drawRect(frameRect, borderPaint)

            val baseline = (y + spec.frameH + 23).toFloat()
            canvas.drawText("▶ ${exp.frameCode}", x.toFloat() + 2f, baseline, codePaint)
            val meta = exp.iso?.let { "ISO $it • ${exp.resolution}" } ?: exp.resolution.ifBlank { "DNG" }
            canvas.drawText(meta, (x + spec.frameW).toFloat() - 2f, baseline, metaPaint)
        }

        // Footer
        val footerY = spec.height - spec.footerHeight
        canvas.drawRect(0f, footerY.toFloat(), spec.width.toFloat(), spec.height.toFloat(), Paint().apply { color = PANEL })
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = DIM
            typeface = mono
            textSize = 22f
        }
        canvas.drawText(
            "${GalleryExporter.SOFTWARE_TAG} • archive contact sheet • ${spec.cols}x${spec.rows} • ${exposures.size} frames",
            spec.marginX.toFloat(), footerY + 40f, footerPaint
        )
        return bmp
    }

    private fun decodeThumb(path: String?): Bitmap? {
        if (path.isNullOrBlank()) return null
        return try {
            val f = File(path)
            if (f.exists()) BitmapFactory.decodeFile(path) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun drawCenterCrop(canvas: Canvas, src: Bitmap, dst: RectF, paint: Paint) {
        val srcAspect = src.width.toFloat() / src.height.coerceAtLeast(1).toFloat()
        val dstAspect = dst.width() / dst.height().coerceAtLeast(1f)
        val srcRect = if (srcAspect > dstAspect) {
            val w = (src.height * dstAspect).toInt().coerceIn(1, src.width)
            val left = (src.width - w) / 2
            Rect(left, 0, left + w, src.height)
        } else {
            val h = (src.width / dstAspect).toInt().coerceIn(1, src.height)
            val top = (src.height - h) / 2
            Rect(0, top, src.width, top + h)
        }
        canvas.drawBitmap(src, srcRect, dst, paint)
    }

    /**
     * Renders [roll] and writes a JPEG contact sheet into Pictures/SilverLab via MediaStore.
     * Returns the display file name.
     */
    fun saveToGallery(context: Context, roll: FilmRoll, capturedAtMs: Long = System.currentTimeMillis()): String {
        val exposures = ContactSheetLayout.orderedExposures(roll)
        require(exposures.isNotEmpty()) { "Roll has no exposures" }
        val now = Date(capturedAtMs)
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
        val unique = UUID.randomUUID().toString().replace("-", "").take(6)
        val slug = ContactSheetLayout.fileSlug(roll.title)
        val displayName = "SilverLab_ContactSheet_${slug}_${ts}_${unique}.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SilverLab")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore entry")
        var bmp: Bitmap? = null
        try {
            bmp = render(context, roll)
            resolver.openOutputStream(uri)?.use { out ->
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                    throw IllegalStateException("JPEG compression failed")
                }
            } ?: throw IllegalStateException("Failed to open output stream")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            values.put(MediaStore.Images.Media.DATE_TAKEN, capturedAtMs)
            resolver.update(uri, values, null, null)
            return displayName
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        } finally {
            bmp?.recycle()
        }
    }
}
