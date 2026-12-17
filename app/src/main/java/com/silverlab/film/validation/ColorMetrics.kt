package com.silverlab.film.validation

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Roadmap strategy §11: color-difference metrics for the scientific validation harness.
 *
 * Pure JVM (no Android imports) so it runs in CI unit tests. sRGB D65 (IEC 61966-2-1) is converted
 * to CIE XYZ and CIELAB; perceptual differences use CIEDE2000 (kL = kC = kH = 1) following
 * Sharma, Wu & Dalal (2005). ColorChecker values used by the harness are synthetic reference
 * patches, not photographs of a physical chart.
 */
data class LabColor(val l: Double, val a: Double, val b: Double)

object ColorMetrics {
    // sRGB D65 primaries -> XYZ (IEC 61966-2-1, Y = 1 for white)
    private const val XN = 0.95047
    private const val YN = 1.0
    private const val ZN = 1.08883
    private const val EPSILON = 216.0 / 24389.0
    private const val KAPPA = 24389.0 / 27.0
    private const val DEG = 180.0 / Math.PI
    private const val RAD = Math.PI / 180.0

    /** sRGB transfer function (0..1 encoded) -> linear light. */
    fun srgbToLinear(c: Double): Double {
        val x = c.coerceIn(0.0, 1.0)
        return if (x <= 0.04045) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
    }

    fun srgbToLinear(rgb: FloatArray): FloatArray = FloatArray(3) { srgbToLinear(rgb[it].toDouble()).toFloat() }

    /** sRGB D65 encoded (0..1) -> CIELAB. */
    fun srgbToLab(rgb: FloatArray): LabColor = linearRgbToLab(
        DoubleArray(3) { srgbToLinear(rgb[it].toDouble()) }
    )

    /** Linear sRGB D65 (0..1) -> CIELAB. */
    fun linearRgbToLab(lin: DoubleArray): LabColor {
        val r = lin[0]
        val g = lin[1]
        val b = lin[2]
        val x = 0.4124564 * r + 0.3575761 * g + 0.1804375 * b
        val y = 0.2126729 * r + 0.7151522 * g + 0.0721750 * b
        val z = 0.0193339 * r + 0.1191920 * g + 0.9503041 * b
        val fx = labF(x / XN)
        val fy = labF(y / YN)
        val fz = labF(z / ZN)
        return LabColor(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
    }

    private fun labF(t: Double): Double = if (t > EPSILON) cbrt(t) else (KAPPA * t + 16.0) / 116.0

    /** CIEDE2000 color difference between two CIELAB colors (Sharma et al. 2005). */
    fun deltaE2000(c1: LabColor, c2: LabColor): Double {
        val c1p = hypot(c1.a, c1.b)
        val c2p = hypot(c2.a, c2.b)
        val cBar = 0.5 * (c1p + c2p)
        val cBar7 = cBar.pow(7)
        val g = 0.5 * (1.0 - sqrt(cBar7 / (cBar7 + 25.0.pow(7))))
        val a1p = (1.0 + g) * c1.a
        val a2p = (1.0 + g) * c2.a
        val c1pp = hypot(a1p, c1.b)
        val c2pp = hypot(a2p, c2.b)
        val h1p = hueDegrees(a1p, c1.b, c1pp)
        val h2p = hueDegrees(a2p, c2.b, c2pp)

        val dLp = c2.l - c1.l
        val dCp = c2pp - c1pp
        val dhp = when {
            c1pp * c2pp == 0.0 -> 0.0
            abs(h2p - h1p) <= 180.0 -> h2p - h1p
            h2p - h1p > 180.0 -> h2p - h1p - 360.0
            else -> h2p - h1p + 360.0
        }
        val dHp = 2.0 * sqrt(c1pp * c2pp) * sin(0.5 * dhp * RAD)

        val lBarP = 0.5 * (c1.l + c2.l)
        val cBarP = 0.5 * (c1pp + c2pp)
        val hBarP = when {
            c1pp * c2pp == 0.0 -> h1p + h2p
            abs(h1p - h2p) <= 180.0 -> 0.5 * (h1p + h2p)
            h1p + h2p < 360.0 -> 0.5 * (h1p + h2p + 360.0)
            else -> 0.5 * (h1p + h2p - 360.0)
        }

        val t = 1.0 -
            0.17 * cos((hBarP - 30.0) * RAD) +
            0.24 * cos((2.0 * hBarP) * RAD) +
            0.32 * cos((3.0 * hBarP + 6.0) * RAD) -
            0.20 * cos((4.0 * hBarP - 63.0) * RAD)
        val dTheta = 30.0 * exp(-(((hBarP - 275.0) / 25.0) * ((hBarP - 275.0) / 25.0)))
        val cBarP7 = cBarP.pow(7)
        val rC = 2.0 * sqrt(cBarP7 / (cBarP7 + 25.0.pow(7)))
        val lDelta = lBarP - 50.0
        val sL = 1.0 + (0.015 * lDelta * lDelta) / sqrt(20.0 + lDelta * lDelta)
        val sC = 1.0 + 0.045 * cBarP
        val sH = 1.0 + 0.015 * cBarP * t
        val rT = -sin(2.0 * dTheta * RAD) * rC

        val lTerm = dLp / sL
        val cTerm = dCp / sC
        val hTerm = dHp / sH
        return sqrt(lTerm * lTerm + cTerm * cTerm + hTerm * hTerm + rT * cTerm * hTerm)
    }

    private fun hueDegrees(a: Double, b: Double, c: Double): Double {
        if (c == 0.0) return 0.0
        val h = atan2(b, a) * DEG
        return if (h < 0.0) h + 360.0 else h
    }

    /** CIEDE2000 between two sRGB (0..1) colors. */
    fun deltaE2000Srgb(rgb1: FloatArray, rgb2: FloatArray): Double =
        deltaE2000(srgbToLab(rgb1), srgbToLab(rgb2))

    /** Convenience: mean / max / median of a list of ΔE2000 values. */
    fun summarize(values: DoubleArray): DeltaESummary {
        require(values.isNotEmpty()) { "values must not be empty" }
        val sorted = values.sortedArray()
        val n = values.size
        val median = if (n % 2 == 1) sorted[n / 2] else 0.5 * (sorted[n / 2 - 1] + sorted[n / 2])
        return DeltaESummary(mean = values.average(), median = median, max = sorted.last(), min = sorted.first())
    }
}

data class DeltaESummary(val mean: Double, val median: Double, val max: Double, val min: Double)
