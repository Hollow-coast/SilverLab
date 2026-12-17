package com.silverlab.film.engine

import kotlin.math.abs

// Source labels do not identify a Kodak emulsion batch. Restrict this optional
// scan look to corresponding speeds and standard development.
val DevelopmentSettings.scanSpectrumAvailable: Boolean
    get() = chemicalPushStops == 0f && stock.id in listOf("kodak_vision3_250d","kodak_vision3_500t")

val DevelopmentSettings.effectiveGrainMode: GrainMode
    get() = if (grainMode == GrainMode.SCAN_16 && !scanSpectrumAvailable) GrainMode.PHYSICAL else grainMode

/** GPU ABI shared by the GLES fragment and Vulkan compute paths. */
class GrainField private constructor(val grid: FloatArray, val model: FloatArray, val mono: Boolean) {
    companion object {
        fun build(s: DevelopmentSettings, width: Int, height: Int, crop: FloatArray,
                  outputWidth: Int, outputHeight: Int, profile: FilmProfileData?, tableActive: Boolean): GrainField {
            val stock = s.stock
            val push = s.chemicalPushStops
            val measured = stock.id == "ilford_hp5_400" && profile?.id == "hp5plus400" &&
                abs(push - 2f) < 0.0001f
            val clumping = (stock.crystalClumping + Sensitometry.PUSH_CLUMPING_PER_STOP * push).coerceIn(0.05f, 0.95f)
            val gateUm = 1000f * s.filmFormat.shortSideMm
            val scan = s.effectiveGrainMode == GrainMode.SCAN_16
            // Estimated sampling pitch from a 12.5 mm wide gate at 4096 pixels.
            // The analytic stocks retain the reference 35mm cell spacing at 100%.
            // Intensity never changes the lattice, even at preview resolutions.
            val pitch = if (scan) 3.05f else if (measured) 6.35f else (24000f / 2800f) * stock.crystalRadius.coerceAtLeast(0.05f)
            val cells = gateUm / pitch / minOf(width, height)
            val grid = floatArrayOf(crop[0] * width * cells, crop[1] * height * cells,
                crop[2] * width * cells / outputWidth, crop[3] * height * cells / outputHeight)
            val amplitude = when {
                tableActive || s.grainScale <= 0.02f -> 0f
                measured -> s.grainScale
                else -> Sensitometry.grainAmplitude(stock, s.grainScale)
            }
            val model = floatArrayOf(amplitude, clumping, 0f, 0f)
            if (scan) {
                val daylight = stock.id == "kodak_vision3_250d"
                val curve = profile?.curveForChannel(1)
                val range = if (curve != null) curve.densityMax - curve.densityMin else stock.dMaxG - stock.dMinG
                // Match the existing estimated 48 um RMS at green net density 1.
                val d = (1f / range).coerceIn(0.01f,0.99f)
                val apertureGain = if (daylight) 0.3355691f else 0.3153579f
                if (amplitude > 0f) model[0] = 0.001f * stock.rmsGranularity * s.grainScale /
                    (apertureGain * range * kotlin.math.sqrt(d*(1f-d)))
                model[3] = if (daylight) -1f else -2f
            } else if (measured) {
                val curve = requireNotNull(profile).curveForChannel(0)
                model[2] = curve.densityMin + Sensitometry.PUSH_DMIN_PER_STOP * push
                model[3] = curve.densityMax + Sensitometry.PUSH_DMAX_PER_STOP * push - model[2]
            }
            return GrainField(grid, model, stock.isMonochrome)
        }
    }
}
