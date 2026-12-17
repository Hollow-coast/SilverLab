package com.silverlab.film.validation

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Roadmap strategy §11: GPU parity metrics between two compute engines (Vulkan / GLES / Metal)
 * rendered from the same source frame and grain seed.
 *
 * Target criteria from the strategy: max difference ≤ 1/255 and ≥ 99.999% identical 8-bit pixels.
 * Pure JVM helper: the actual cross-backend capture requires a device and is not part of CI.
 */
data class GpuParityReport(
    val samples: Int,
    val pixels: Int,
    val maxAbsDiff: Double,
    val meanAbsDiff: Double,
    val rmse: Double,
    /** Fraction of channel samples whose difference is ≤ 1/255. */
    val withinOneLsbFraction: Double,
    /** Fraction of pixels whose 8-bit rounded R, G and B values match exactly. */
    val identicalPixelFraction: Double,
    /** Fraction of 8-bit channel samples that match exactly. */
    val identicalSampleFraction: Double,
    val passMaxDiff: Boolean,
    val passPixelMatch: Boolean
) {
    val pass: Boolean get() = passMaxDiff && passPixelMatch
}

object GpuParity {
    const val MAX_DIFF_LIMIT = 1.0 / 255.0
    const val MIN_IDENTICAL_PIXEL_FRACTION = 0.99999 // 99.999 %

    /** Compares two normalised RGB float rasters (3 floats per pixel, row-major). */
    fun compare(expected: FloatArray, actual: FloatArray): GpuParityReport {
        require(expected.size == actual.size) { "rasters must have equal size" }
        require(expected.size % 3 == 0) { "raster must be RGB (multiple of 3 floats)" }
        val samples = expected.size
        val pixels = samples / 3
        if (samples == 0) {
            return GpuParityReport(0, 0, 0.0, 0.0, 0.0, 1.0, 1.0, 1.0, true, true)
        }
        var maxDiff = 0.0
        var sumAbs = 0.0
        var sumSq = 0.0
        var within = 0
        var identicalSamples = 0
        var identicalPixels = 0
        for (i in 0 until samples) {
            val a = expected[i].toDouble()
            val b = actual[i].toDouble()
            val d = abs(a - b)
            if (d > maxDiff) maxDiff = d
            sumAbs += d
            sumSq += d * d
            if (d <= MAX_DIFF_LIMIT + 1e-9) within++
            val qa = quantize8(a)
            val qb = quantize8(b)
            if (qa == qb) identicalSamples++
        }
        for (p in 0 until pixels) {
            val base = p * 3
            if (quantize8(expected[base].toDouble()) == quantize8(actual[base].toDouble()) &&
                quantize8(expected[base + 1].toDouble()) == quantize8(actual[base + 1].toDouble()) &&
                quantize8(expected[base + 2].toDouble()) == quantize8(actual[base + 2].toDouble())
            ) identicalPixels++
        }
        val identicalPixelFraction = identicalPixels.toDouble() / pixels
        return GpuParityReport(
            samples = samples,
            pixels = pixels,
            maxAbsDiff = maxDiff,
            meanAbsDiff = sumAbs / samples,
            rmse = sqrt(sumSq / samples),
            withinOneLsbFraction = within.toDouble() / samples,
            identicalPixelFraction = identicalPixelFraction,
            identicalSampleFraction = identicalSamples.toDouble() / samples,
            passMaxDiff = maxDiff <= MAX_DIFF_LIMIT + 1e-9,
            passPixelMatch = identicalPixelFraction >= MIN_IDENTICAL_PIXEL_FRACTION
        )
    }

    private fun quantize8(v: Double): Int = (v.coerceIn(0.0, 1.0) * 255.0 + 0.5).toInt().coerceIn(0, 255)

    /** Convenience: compares 8-bit sRGB rasters (0..255) by normalising to 0..1. */
    fun compare8Bit(expected: IntArray, actual: IntArray): GpuParityReport {
        require(expected.size == actual.size) { "rasters must have equal size" }
        val a = FloatArray(expected.size) { expected[it] / 255f }
        val b = FloatArray(actual.size) { actual[it] / 255f }
        return compare(a, b)
    }
}
