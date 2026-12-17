package com.silverlab.film.validation

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Roadmap strategy §11: density-domain metrics (MAE Density, RMS Granularity, Gamma, Dmin/Dmax).
 * Pure JVM.
 */
data class DensityErrorSummary(
    val n: Int,
    val mae: Double,
    val rmse: Double,
    val maxAbs: Double,
    val bias: Double
)

data class DensityRange(val dMin: Double, val dMax: Double) {
    val range: Double get() = dMax - dMin
}

object DensityMetrics {
    /** Error of [actual] relative to [reference] (density units). */
    fun error(reference: DoubleArray, actual: DoubleArray): DensityErrorSummary {
        require(reference.size == actual.size) { "arrays must have equal length" }
        require(reference.isNotEmpty()) { "arrays must not be empty" }
        var sumAbs = 0.0
        var sumSq = 0.0
        var maxAbs = 0.0
        var bias = 0.0
        for (i in reference.indices) {
            val d = actual[i] - reference[i]
            sumAbs += abs(d)
            sumSq += d * d
            bias += d
            if (abs(d) > maxAbs) maxAbs = abs(d)
        }
        val n = reference.size
        return DensityErrorSummary(
            n = n,
            mae = sumAbs / n,
            rmse = sqrt(sumSq / n),
            maxAbs = maxAbs,
            bias = bias / n
        )
    }

    fun mae(reference: DoubleArray, actual: DoubleArray): Double = error(reference, actual).mae

    /** Min and max of a density curve or patch. */
    fun range(values: DoubleArray): DensityRange {
        require(values.isNotEmpty()) { "values must not be empty" }
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (v in values) {
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        return DensityRange(lo, hi)
    }

    /**
     * Diffuse RMS granularity: 1000 × population standard deviation of optical density over a
     * uniform patch (ISO 10505-style reporting convention, density units × 1000).
     */
    fun rmsGranularity(densityPatch: DoubleArray): Double {
        require(densityPatch.isNotEmpty()) { "patch must not be empty" }
        var mean = 0.0
        for (v in densityPatch) mean += v
        mean /= densityPatch.size
        var variance = 0.0
        for (v in densityPatch) {
            val d = v - mean
            variance += d * d
        }
        variance /= densityPatch.size
        return 1000.0 * sqrt(variance)
    }

    /**
     * Mean optical density of a patch; diffuse density over a uniform field.
     */
    fun meanDensity(densityPatch: DoubleArray): Double = densityPatch.average()

    /**
     * Sensitometric gamma: least-squares slope dD / d(log10 E) over the supplied exposure range.
     * Returns the signed slope (negative for reversal stocks whose density falls with exposure).
     */
    fun gamma(log10Exposure: DoubleArray, density: DoubleArray): Double {
        require(log10Exposure.size == density.size) { "arrays must have equal length" }
        require(log10Exposure.size >= 2) { "at least two points are required" }
        val n = log10Exposure.size
        var mx = 0.0
        var my = 0.0
        for (i in 0 until n) {
            mx += log10Exposure[i]
            my += density[i]
        }
        mx /= n
        my /= n
        var cov = 0.0
        var varX = 0.0
        for (i in 0 until n) {
            val dx = log10Exposure[i] - mx
            cov += dx * (density[i] - my)
            varX += dx * dx
        }
        require(varX > 0.0) { "exposure axis must vary" }
        return cov / varX
    }

    /** Absolute contrast of the tone curve (positive for both negative and reversal stocks). */
    fun contrastGamma(log10Exposure: DoubleArray, density: DoubleArray): Double =
        abs(gamma(log10Exposure, density))

    /**
     * Speed point (first exposure where density exceeds base + [criterion], default 0.1 above Dmin)
     * and the exposure latitude (log10 E range) between [densityLow] and [densityHigh] above Dmin.
     * Returns null when the curve never reaches the requested densities.
     */
    fun exposureLatitude(
        log10Exposure: DoubleArray,
        density: DoubleArray,
        densityLow: Double = 0.25,
        densityHigh: Double = 1.5
    ): Double? {
        require(log10Exposure.size == density.size && log10Exposure.size >= 2)
        val sorted = log10Exposure.indices.sortedBy { log10Exposure[it] }
        val base = density[sorted.first()]
        fun crossing(target: Double): Double? {
            for (k in 1 until sorted.size) {
                val i0 = sorted[k - 1]
                val i1 = sorted[k]
                val d0 = density[i0] - base
                val d1 = density[i1] - base
                if ((d0 <= target && d1 >= target) || (d0 >= target && d1 <= target)) {
                    if (d1 == d0) return log10Exposure[i1]
                    val t = ((target - d0) / (d1 - d0)).coerceIn(0.0, 1.0)
                    return log10Exposure[i0] + t * (log10Exposure[i1] - log10Exposure[i0])
                }
            }
            return null
        }
        val lo = crossing(densityLow) ?: return null
        val hi = crossing(densityHigh) ?: return null
        return abs(hi - lo)
    }
}
