package com.silverlab.film.raw

import kotlin.math.ln
import kotlin.math.pow

enum class Hp5ShutterSource { INELIGIBLE, NATIVE_SINGLE_BAYER, IMPORTED_CFA_UNVERIFIED }

data class Hp5Shutter(val source: Hp5ShutterSource, val reportedSeconds: Double?) {
    companion object { val UNKNOWN = Hp5Shutter(Hp5ShutterSource.INELIGIBLE, null) }
}

object Hp5Reciprocity {
    const val PROFILE_ID = "hp5plus400"
    const val EXPONENT = 1.31
    const val MAX_METERED_SECONDS = 60.0
    val maxActualSeconds = MAX_METERED_SECONDS.pow(EXPONENT)
    private val ln2 = ln(2.0)

    data class Actual(val seconds: Double, val equivalentSeconds: Double, val deltaEv: Double, val assumed: Boolean)

    /** Paper chart/metre guidance ONLY. Does not affect the rendering of a recorded frame. */
    fun recommendedDuration(meteredSeconds: Double): Double? =
        meteredSeconds.takeIf { it.isFinite() && it > 0 && it <= MAX_METERED_SECONDS }
            ?.let { if (it <= 1) it else it.pow(EXPONENT) }

    /** Invert the HARMAN low-intensity duration, assuming one constant-light exposure. */
    fun equivalentDuration(actualSeconds: Double): Double? =
        actualSeconds.takeIf { it.isFinite() && it > 0 && it <= maxActualSeconds }
            ?.let { if (it <= 1) it else it.pow(1.0 / EXPONENT) }

    fun resolve(profileId: String?, enabled: Boolean, shutter: Hp5Shutter, assumedSeconds: Double?): Actual? {
        if (!enabled || profileId != PROFILE_ID) return null
        val t = when (shutter.source) {
            Hp5ShutterSource.NATIVE_SINGLE_BAYER -> shutter.reportedSeconds
            Hp5ShutterSource.IMPORTED_CFA_UNVERIFIED -> assumedSeconds // EXIF alone does not establish a single exposure.
            Hp5ShutterSource.INELIGIBLE -> null
        } ?: return null
        val eq = equivalentDuration(t) ?: return null
        val correction = if (t <= 1) 0.0 else ln(t)*(1.0 / EXPONENT - 1.0)/ln2
        return Actual(t,eq,correction,shutter.source == Hp5ShutterSource.IMPORTED_CFA_UNVERIFIED)
    }

    /** Exclude known computational/merged Bayer files, even if their EXIF time looks reasonable. */
    internal fun markedComputational(text: String?): Boolean {
        val lower = text?.lowercase(java.util.Locale.ROOT) ?: return false
        return listOf("burst","stack","hdr","proraw","multi-frame","multiframe","pixel shift")
            .any { lower.contains(it) }
    }
}

