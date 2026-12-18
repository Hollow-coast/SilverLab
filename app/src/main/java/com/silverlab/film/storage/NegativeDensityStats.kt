package com.silverlab.film.storage

import kotlin.math.log10
import kotlin.math.sqrt

/** Stored model-density statistics, never a measurement of the preview or the film. */
internal object NegativeDensityStats {
    const val SIDE = 64
    private const val N = SIDE * SIDE
    private const val D_PER_CODE = 4.0 / 65535.0

    data class Result(
        val x: Int,
        val y: Int,
        val side: Int,
        val count: Int,
        val meanD: Double,
        val spatialSdD: Double,
        val minD: Double,
        val maxD: Double,
        val transmissionEquivalentD: Double,
    )

    fun isAvailable(archive: NegativeArchive): Boolean =
        archive.meta.width >= SIDE && archive.meta.height >= SIDE

    /** Visits the fixed square in the immutable, validated top-left archive coordinate system. */
    fun measure(archive: NegativeArchive, checkActive: () -> Unit = {}): Result? {
        checkActive()
        if (!isAvailable(archive)) return null
        val x0 = (archive.meta.width - SIDE) / 2
        val y0 = (archive.meta.height - SIDE) / 2
        var sum = 0L
        var sumSquared = 0L
        var low = 65535
        var high = 0
        var sumT = 0.0
        var correction = 0.0
        for (y in y0 until y0 + SIDE) {
            checkActive()
            for (x in x0 until x0 + SIDE) {
                val q = archive.codeAt(x, y)
                sum += q.toLong()
                sumSquared += q.toLong() * q
                if (q < low) low = q
                if (q > high) high = q

                // Kahan sum of actual modeled transmittance, before any Gray16 or display mapping.
                val adjusted = NegativeArchive.transmittance(q) - correction
                val next = sumT + adjusted
                correction = (next - sumT) - adjusted
                sumT = next
            }
        }
        checkActive()
        // Calculate in code space before converting to D; both terms are <= N² × 65535² < Long.MAX.
        val varianceNumerator = N.toLong() * sumSquared - sum * sum
        val meanT = sumT / N
        return Result(
            x0, y0, SIDE, N,
            meanD = (sum.toDouble() / N) * D_PER_CODE,
            spatialSdD = (sqrt(varianceNumerator.toDouble()) / N) * D_PER_CODE,
            minD = low * D_PER_CODE,
            maxD = high * D_PER_CODE,
            transmissionEquivalentD = if (meanT == 1.0) 0.0 else -log10(meanT),
        )
    }
}
