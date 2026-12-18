package com.silverlab.film.raw

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.log2

/** Independent of the renderer's best-effort black/white defaults and noise metadata. */
sealed interface RawCodeLevels {
    enum class Reason { SOURCE, STORAGE, CFA, ACTIVE_AREA, DECLARED_LEVELS, TRANSFORM }
    enum class Origin { DNG_DECLARED, CAMERA2_DYNAMIC_ESTIMATED }

    data class Region(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        internal fun inside(width: Int, height: Int) =
            left in 0 until width && top in 0 until height &&
                right > left && bottom > top && right <= width && bottom <= height &&
                right - left >= 2 && bottom - top >= 2 && left % 2 == 0 && top % 2 == 0

        companion object { fun full(width: Int, height: Int) = Region(0, 0, width, height) }
    }

    data class Unavailable(val reason: Reason) : RawCodeLevels
    /** This capture is not verified until the off-main panel worker completes the full witness. */
    class LosslessPending internal constructor(
        private val originalPlane: ShortArray,
        witness: (() -> Unit) -> RawCodeLevels
    ) : RawCodeLevels {
        private data class State(val witness: ((() -> Unit) -> RawCodeLevels)?, val result: RawCodeLevels?)
        @Volatile private var state = State(witness, null)
        private val verificationGate = ReentrantLock()

        internal fun verify(plane: ShortArray, checkActive: () -> Unit): RawCodeLevels {
            checkActive()
            if (plane !== originalPlane) return Unavailable(Reason.STORAGE)
            state.result?.let { return it }

            // Closing and reopening the same capture can overlap coroutine teardown.
            // Wait off-main with cancellation checks rather than decoding a second proof.
            while (!verificationGate.tryLock(25, TimeUnit.MILLISECONDS)) checkActive()
            try {
                checkActive()
                val snapshot = state
                snapshot.result?.let { return it }
                val outcome = checkNotNull(snapshot.witness)(checkActive)
                checkActive()
                // A cancelled partial proof is not cached. A terminal verdict
                // drops the closure and its original compressed snapshot.
                state = State(null, outcome)
                return outcome
            } finally {
                verificationGate.unlock()
            }
        }
    }
    class Verified internal constructor(
        val origin: Origin,
        val cfa: CfaPattern,
        val region: Region,
        val white: Int,
        val black: List<Double>,
        val responseLimit: Double?,
        internal val sfrInput: BayerSfrInput? = null,
        internal val densityPatch: DngDensityProfile.CodePatch? = null,
    ) : RawCodeLevels
}

internal object RawLevelEligibility {
    fun checked(
        origin: RawCodeLevels.Origin, cfa: CfaPattern, region: RawCodeLevels.Region, width: Int, height: Int,
        white: Int?, black: List<Double>?, responseLimit: Double? = null, maxCode: Int = 65535
    ): RawCodeLevels {
        if (!region.inside(width, height)) return RawCodeLevels.Unavailable(RawCodeLevels.Reason.ACTIVE_AREA)
        if (white == null || white !in 1..maxCode || black == null || black.size != 4 ||
            black.any { !it.isFinite() || it < 0.0 || it >= white } ||
            (responseLimit != null && (!responseLimit.isFinite() || responseLimit <= 0.0 || responseLimit > 1.0))
        ) return RawCodeLevels.Unavailable(RawCodeLevels.Reason.DECLARED_LEVELS)
        return RawCodeLevels.Verified(origin, cfa, region, white, black.toList(), responseLimit)
    }

    /** Caller must confirm an actual complete RAW_SENSOR plane, not a preview, burst or substituted buffer. */
    fun camera2(
        sensorRawComplete: Boolean, isSingle: Boolean, cfaCode: Int?,
        width: Int, height: Int, pixelWidth: Int?, pixelHeight: Int?,
        preCorrection: RawCodeLevels.Region?, white: Int?, black: FloatArray?
    ): RawCodeLevels {
        if (!sensorRawComplete || !isSingle) return RawCodeLevels.Unavailable(RawCodeLevels.Reason.SOURCE)
        if (!CfaPattern.isBayerSensor(cfaCode)) return RawCodeLevels.Unavailable(RawCodeLevels.Reason.CFA)
        if (pixelWidth != width || pixelHeight != height || preCorrection == null)
            return RawCodeLevels.Unavailable(RawCodeLevels.Reason.ACTIVE_AREA)
        // Both per-frame keys are required. Static or guessed renderer values are not mixed in.
        return checked(
            RawCodeLevels.Origin.CAMERA2_DYNAMIC_ESTIMATED, CfaPattern.fromCamera2(cfaCode),
            preCorrection, width, height, white, black?.map { it.toDouble() }
        )
    }
}

internal object RawCodeHistogram {
    enum class Site { R, GREEN_RED_ROW, GREEN_BLUE_ROW, B }
    data class Summary(
        val site: Site, val black: Double, val samples: Int, val atOrAboveWhite: Int,
        val atOrBelowBlack: Int, val percentileCode: Int, val codeHeadroom: Double?
    )

    private val layouts = listOf(
        listOf(Site.R, Site.GREEN_RED_ROW, Site.GREEN_BLUE_ROW, Site.B),
        listOf(Site.GREEN_RED_ROW, Site.R, Site.B, Site.GREEN_BLUE_ROW),
        listOf(Site.GREEN_BLUE_ROW, Site.B, Site.R, Site.GREEN_RED_ROW),
        listOf(Site.B, Site.GREEN_BLUE_ROW, Site.GREEN_RED_ROW, Site.R)
    )

    /** Exactly one pass over the checked active mosaic, plus the 1 MiB counters. */
    fun analyze(
        width: Int, height: Int, plane: ShortArray, levels: RawCodeLevels.Verified,
        checkActive: () -> Unit = {}
    ): List<Summary> {
        val region = levels.region
        require(width > 0 && height > 0 && width.toLong() * height == plane.size.toLong() &&
            plane.size <= 80_000_000 && region.inside(width, height))
        checkActive()
        val histograms = Array(4) { IntArray(65536) }
        val counts = IntArray(4)
        for (y in region.top until region.bottom) {
            checkActive()
            val siteStart = (y and 1) * 2
            val first = histograms[siteStart]
            val second = histograms[siteStart + 1]
            val row = y * width
            var x = region.left
            while (x + 1 < region.right) {
                first[plane[row + x].toInt() and 0xFFFF]++
                second[plane[row + x + 1].toInt() and 0xFFFF]++
                x += 2
            }
            if (x < region.right) first[plane[row + x].toInt() and 0xFFFF]++
            counts[siteStart] += (region.right - region.left + 1) / 2
            counts[siteStart + 1] += (region.right - region.left) / 2
        }
        return histograms.mapIndexed { index, histogram ->
            checkActive()
            val n = counts[index]
            val rank = (999L * n + 999L) / 1000L
            val black = levels.black[index]
            var cumulative = 0
            var threshold = 0
            var below = 0
            var clipped = 0
            for (q in histogram.indices) {
                val count = histogram[q]
                if (cumulative < rank && cumulative + count >= rank) threshold = q
                if (q >= levels.white) clipped += count
                if (q <= black) below += count
                cumulative += count
            }
            val headroom = when {
                levels.responseLimit?.let { it < 1.0 } == true -> null
                threshold <= black -> null
                threshold >= levels.white -> 0.0
                else -> log2((levels.white - black) / (threshold - black))
            }
            Summary(layouts[levels.cfa.code][index], black, n, clipped, below, threshold, headroom)
        }.sortedBy { it.site.ordinal }
    }
}

/** Runs a capture's proof and histogram before the UI publishes any numeric result. */
internal object RawCodeDiagnostic {
    sealed interface Result {
        data class Measured(val levels: RawCodeLevels.Verified, val sites: List<RawCodeHistogram.Summary>) : Result
        data class Declined(val reason: RawCodeLevels.Reason) : Result
    }

    fun read(
        width: Int, height: Int, plane: ShortArray, evidence: RawCodeLevels, checkActive: () -> Unit
    ): Result {
        val checked = if (evidence is RawCodeLevels.LosslessPending) evidence.verify(plane, checkActive) else evidence
        return when (checked) {
            is RawCodeLevels.Verified -> Result.Measured(
                checked, RawCodeHistogram.analyze(width, height, plane, checked, checkActive)
            )
            is RawCodeLevels.Unavailable -> Result.Declined(checked.reason)
            is RawCodeLevels.LosslessPending -> Result.Declined(RawCodeLevels.Reason.STORAGE)
        }
    }
}
