package com.silverlab.film.engine

import com.silverlab.film.raw.CfaPattern
import com.silverlab.film.raw.RawFrame
import kotlin.math.ln
import kotlin.math.pow

/**
 * v0.39.2 live-preview / Darkroom exposure matcher.
 *
 * On several Camera2 HALs (observed on OnePlus PJZ110) the preview OES stream is brightened by
 * ISP tone-mapping / digital gain while the RAW stream at the exact same AE settings is 3-4 stops
 * darker. The camera viewfinder (film live preview on the OES stream) therefore looked correct
 * while the exported Darkroom render of the RAW was dark and muddy. This helper measures the RAW
 * median linear signal and computes a hidden exposure offset so that, after the current
 * stock/scanner/UHDR-free film stage, the developed median luminance matches the film preview's
 * median luminance the user actually saw. Manual exposure is never altered (caller skips it).
 */
object ExposureMatcher {
    /** The live preview is only used to LIFT an underexposed RAW; it must never crush one. */
    const val MIN_GAIN_EV = 0.0f
    const val MAX_GAIN_EV = 4.5f

    /** Median scene-linear luminance (sRGB primaries, WB applied) of a Bayer RAW frame. */
    fun rawMedianLinearLuma(frame: RawFrame): Float {
        val bayer = frame.bayerData ?: return 0f
        val w = frame.width
        val h = frame.height
        if (w < 4 || h < 4 || bayer.size < w * h) return 0f

        // slot = (y&1)*2 + (x&1) -> channel index (0=R, 1=G, 2=B)
        val slotChannel = when (frame.cfaPattern) {
            CfaPattern.RGGB -> intArrayOf(0, 1, 1, 2)
            CfaPattern.GRBG -> intArrayOf(1, 0, 2, 1)
            CfaPattern.GBRG -> intArrayOf(1, 2, 0, 1)
            CfaPattern.BGGR -> intArrayOf(2, 1, 1, 0)
        }
        val bl = frame.blackLevel
        val black = if (bl.isNotEmpty()) bl.sum() / bl.size else 64f
        val span = (frame.whiteLevel - black).coerceAtLeast(1f)
        val wb = frame.wbGains
        val cm = frame.colorMatrix

        val stepX = maxOf(2, w / 512)
        val stepY = maxOf(2, h / 256)
        val gridW = (w + stepX - 1) / stepX
        val gridH = (h + stepY - 1) / stepY
        val cap = gridW * gridH * 4
        val buffers = Array(3) { FloatArray(cap) }
        val counts = IntArray(3)
        // Sample complete 2x2 Bayer quads at each grid point so all four CFA parities (R, Gr, Gb, B)
        // are represented equally; stepping by even strides over raw pixel coordinates alone would
        // hit only one parity and leave G/B empty.
        for (gy in 0 until gridH) {
            val y0 = gy * stepY
            if (y0 >= h) break
            val y1 = minOf(y0 + 1, h - 1)
            for (gx in 0 until gridW) {
                val x0 = gx * stepX
                if (x0 >= w) break
                val x1 = minOf(x0 + 1, w - 1)
                for (dy in 0..1) {
                    val yy = if (dy == 0) y0 else y1
                    val row = yy * w
                    val slotBase = (yy and 1) * 2
                    for (dx in 0..1) {
                        val xx = if (dx == 0) x0 else x1
                        val ch = slotChannel[slotBase + (xx and 1)]
                        val v = ((bayer[row + xx].toFloat() - black) / span).coerceIn(0f, 1f)
                        buffers[ch][counts[ch]++] = v
                    }
                }
            }
        }
        val med = FloatArray(3)
        for (c in 0..2) {
            val n = counts[c]
            if (n == 0) return 0f
            val arr = buffers[c]
            java.util.Arrays.sort(arr, 0, n)
            med[c] = arr[n / 2] * (if (c < wb.size) wb[c] else 1f)
        }
        if (cm.size >= 9) {
            val r = cm[0] * med[0] + cm[1] * med[1] + cm[2] * med[2]
            val g = cm[3] * med[0] + cm[4] * med[1] + cm[5] * med[2]
            val b = cm[6] * med[0] + cm[7] * med[1] + cm[8] * med[2]
            return maxOf(
                0.2126f * r.coerceAtLeast(0f) + 0.7152f * g.coerceAtLeast(0f) + 0.0722f * b.coerceAtLeast(0f),
                0f
            )
        }
        return 0.2126f * med[0] + 0.7152f * med[1] + 0.0722f * med[2]
    }

    /** Renders a neutral patch at exposure H through the JVM reference and returns output sRGB luma. */
    private fun renderedNeutralLuma(
        H: Float,
        settings: DevelopmentSettings,
        sceneCct: Int,
        profile: FilmProfileData?
    ): Float {
        val rgb = Sensitometry.renderPixelSrgb(
            linRgb = floatArrayOf(H, H, H),
            stock = settings.stock,
            scanner = settings.scanner,
            sceneCct = sceneCct,
            scannerWb = settings.scannerWb,
            exposureEv = 0f,
            push = settings.chemicalPushStops,
            printContrast = settings.printContrast,
            grainScale = 0f,
            halationScale = 0f,
            viewAsNegative = settings.viewAsNegative,
            profile = profile
        )
        return 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
    }

    /**
     * Exposure offset (EV) that maps the RAW median to the film output median observed in live view.
     * Returns 0 when inputs are missing/invalid or the preview is stale. Callers must skip this in
     * manual exposure mode.
     */
    fun estimateAutoExposureEv(
        previewMedianSrgb: Float,
        rawMedianLinear: Float,
        settings: DevelopmentSettings,
        sceneCct: Int,
        profile: FilmProfileData?
    ): Float {
        // Below ~0.15 the live preview histogram is at the black floor (camera blink / not ready).
        if (previewMedianSrgb !in 0.15f..0.95f) return 0f
        if (rawMedianLinear <= 1e-6f || !rawMedianLinear.isFinite()) return 0f

        // Solve F(H_target) = previewMedian by bisection (all film stages are monotone in H).
        var lo = 0.0003f
        var hi = 4.0f
        if (renderedNeutralLuma(lo, settings, sceneCct, profile) >= previewMedianSrgb) {
            hi = lo
        } else if (renderedNeutralLuma(hi, settings, sceneCct, profile) <= previewMedianSrgb) {
            lo = hi
        } else {
            repeat(22) {
                val mid = 0.5f * (lo + hi)
                if (renderedNeutralLuma(mid, settings, sceneCct, profile) < previewMedianSrgb) lo = mid else hi = mid
            }
        }
        val targetH = 0.5f * (lo + hi)
        var gain = targetH / rawMedianLinear
        gain = gain.coerceIn(2f.pow(MIN_GAIN_EV), 2f.pow(MAX_GAIN_EV))
        return ln(gain.toDouble()).toFloat() / ln(2.0).toFloat()
    }
}
