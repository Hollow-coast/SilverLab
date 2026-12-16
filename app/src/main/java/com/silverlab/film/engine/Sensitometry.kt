package com.silverlab.film.engine

import com.silverlab.film.raw.ColorScience
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

/**
 * Pure-JVM reference implementation of the sensitometric pipeline used by the fragment shader
 * (FilmShaders.SILVER_EMULSION_FRAG) and the live viewfinder (GlViewfinderView).
 *
 * F-06: the constants below are no longer duplicated in GLSL. Both shaders interpolate them as
 * Kotlin string templates (${'$'}{Sensitometry.X}) and the live viewfinder computes its grain
 * amplitude through [grainAmplitude], so the JVM reference, the GLSL pipeline and the live preview
 * share one single source of truth. The reference models:
 *  - spectral sensitivity matrix (with the B&W column-0 luminance weights used by the shader),
 *  - film-balance gains from scene CCT vs the stock's balance CCT ([ColorScience.filmBalanceGains]),
 *  - the anchored H&D curve, tank push/pull chemistry and DIR-coupler interlayer inhibition,
 *  - zero-mean stochastic grain amplitude (caller supplies the grain fluctuation sample),
 *  - base halation glow (single-pixel extract + tint; the spatial Gaussian blur stays GPU-side),
 *  - scanner/paper stage: density-domain tone mapping, scanner matrix, paper white,
 *    split-toning, luma-preserving dye/scanner saturation and the negative/slide light-table view.
 */
object Sensitometry {
    // ---- Shared constants (interpolated into the GLSL shaders) ----
    const val GAMMA_SCALE = 0.85f
    const val PAPER_GAMMA_MIN = 0.45f
    const val REVERSAL_SCALE = 0.65f
    const val SHOULDER_KNEE = 0.75f
    const val TOE_BASE = 0.004f
    const val TOE_SCALE = 0.022f
    const val SHOULDER_BASE = 1.44f
    const val SHOULDER_SOFTNESS_SCALE = 0.42f
    const val HD_PIVOT = 2.35f
    const val PUSH_GAMMA_PER_STOP = 0.20f
    const val PUSH_GAMMA_MIN_SCALE = 0.55f
    const val PUSH_DMAX_PER_STOP = 0.12f
    const val PUSH_DMIN_PER_STOP = 0.025f
    const val PUSH_CLUMPING_PER_STOP = 0.11f
    const val REVERSAL_CRUSH_SCALE = 0.35f
    const val REVERSAL_BASE_LIFT = 0.022f

    // Grain fluctuation amplitude: amp = clamp(grainStrength * gain * min(grainScale, cap), 0, maxAmp)
    const val GRAIN_AMP_GAIN_MONO = 2.55f
    const val GRAIN_AMP_GAIN_COLOR = 3.1f
    const val GRAIN_SCALE_CAP = 1.25f
    const val GRAIN_AMP_CAP_MONO = 0.86f
    const val GRAIN_AMP_CAP_COLOR = 0.88f
    /** Maps the density-domain grain amplitude to the live viewfinder's 8-bit preview output. */
    const val VIEWFINDER_GRAIN_OUTPUT_SCALE = 0.15f
    const val MONO_DEVELOPED_D_SCALE = 0.52f
    const val NEGATIVE_DEVELOPED_D_SCALE = 0.44f
    const val REVERSAL_DEVELOPED_D_SCALE = 0.46f
    const val HALATION_WEIGHT_SOFTNESS = 0.45f
    const val HALATION_GAIN = 0.90f
    /**
     * v0.40.0: 10-band (410-680nm) AgX spectral exposure weight paired with C-41 integral colored
     * coupler unmixing (`C41_COUPLER_UNMIX`) in print space. Pre-H&D 50% spectral overlap gives
     * authentic LED/neon highlight roll-off while post-H&D coupler unmixing (row-sum = 1.000)
     * restores 96% midtone color separation (vivid reds/greens/blues, zero grey shift).
     *
     * v0.41: the coupler unmix moved into the optical-density domain (Beer-Lambert additivity)
     * and the DIR-coupler interlayer inhibition moved into the exposure domain — see
     * [interlayerInhibition], [inhibitedExposure], [dyeUnmixDensity].
     */
    const val SPECTRAL_MIX = 0.50f
    val C41_COUPLER_UNMIX = floatArrayOf(
        1.19866f, -0.19760f, -0.00106f,
        -0.11224f, 1.23953f, -0.12729f,
        -0.00290f, -0.10866f, 1.11155f
    )

    // ---- v0.41: full spectral dye unmix + interlayer interimage (DIR) model ----
    /**
     * Physical interlayer interimage coupling matrix K (row-major, row = inhibited layer,
     * column = inhibitor source layer; layers ordered R=0, G=1, B=2). DIR couplers released while
     * a layer develops diffuse into neighbouring layers: adjacent layers (R–G, G–B) inhibit each
     * other strongly, the far pair (R–B) weakly. Every row sums to 1.0, so a neutral grey (equal
     * layer densities) is inhibited equally in all layers and stays neutral.
     */
    val DIR_COUPLING = floatArrayOf(
        0f, 0.69f, 0.31f,
        0.69f, 0f, 0.31f,
        0.31f, 0.69f, 0f
    )
    /** Calibrated so midtone colour separation matches the v0.40.1 look (see UnmixTune calibration). */
    const val DIR_INHIBITION_GAIN = 6.0f
    /** Density-domain dye unmix blend: 0 = off, 1 = full [C41_COUPLER_UNMIX] matrix. */
    const val DYE_UNMIX_STRENGTH = 0.60f
    const val LUMA_R = 0.2126f
    const val LUMA_G = 0.7152f
    const val LUMA_B = 0.0722f

    fun toeOffset(toeSoftness: Float): Float = TOE_BASE + toeSoftness * TOE_SCALE

    fun shoulderFactor(shoulderSoftness: Float): Float = SHOULDER_BASE - SHOULDER_SOFTNESS_SCALE * shoulderSoftness

    /** Anchored H&D normalized density curve [0..1]; H = 0 gives exactly 0. */
    fun hdNormalizedDensity(H: Float, gamma: Float, toeSoftness: Float, shoulderSoftness: Float): Float {
        val toe = toeOffset(toeSoftness)
        val sf = shoulderFactor(shoulderSoftness)
        fun sig(h: Float): Float {
            val logH = log2(maxOf(h, 0f) + toe)
            val x = (logH + HD_PIVOT) * gamma
            return 1f / (1f + exp(-x * sf))
        }
        val s0 = sig(toe)
        val s = sig(H)
        return ((s - s0) / maxOf(1f - s0, 1e-4f)).coerceIn(0f, 1f)
    }

    private fun log2(x: Float): Float = (ln(x.toDouble()) / ln(2.0)).toFloat()

    fun effectiveGamma(gamma: Float, dMin: Float, dMax: Float, toe: Float, shoulder: Float, push: Float = 0f): Float {
        val g = gamma * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE)
        val dn1 = hdNormalizedDensity(0.18f, g, toe, shoulder)
        val dn2 = hdNormalizedDensity(0.36f, g, toe, shoulder)
        return kotlin.math.abs(dn2 - dn1) * (dMax - dMin) / 0.30103f
    }

    /** Density-domain tone mapping: normalized density -> linear print / scanner light. */
    fun densityToPrint(
        dn: Float,
        dWhite: Float,
        dMin: Float,
        dMax: Float,
        ge: Float,
        crush: Float,
        roll: Float,
        lift: Float,
        reversal: Boolean
    ): Float {
        var p = if (reversal) {
            10f.pow(-(ge * REVERSAL_SCALE) * (1f - dn) * (dMax - dMin))
        } else {
            10f.pow(ge * (dn - dWhite) * (dMax - dMin))
        }
        // E-6 transparency is printed on a clear base, so scanner black crush must not swallow
        // the last stop of shadow detail; a small clear-base fog lift replaces it.
        val effCrush = (if (reversal) crush * REVERSAL_CRUSH_SCALE else crush).coerceIn(0f, 0.6f)
        val effLift = (if (reversal) lift + REVERSAL_BASE_LIFT else lift).coerceIn(0f, 0.25f)
        p = maxOf(p - effCrush, 0f) / maxOf(1f - effCrush, 1e-3f)
        if (p > SHOULDER_KNEE) {
            // Higher roll = softer shoulder (rate falls toward 1, max compression at white)
            val k = 1f + 4f * (1f - roll)
            p = SHOULDER_KNEE + (1f - SHOULDER_KNEE) * (1f - exp(-(p - SHOULDER_KNEE) / (1f - SHOULDER_KNEE) * k))
        }
        return p + effLift * (1f - p) * (1f - p)
    }

    fun linearToSrgb(c: Float): Float {
        val x = c.coerceIn(0f, 1f)
        return if (x <= 0.0031308f) x * 12.92f else 1.055f * x.pow(1f / 2.4f) - 0.055f
    }

    /** Zero-mean grain fluctuation amplitude shared by the emulsion shader and the live viewfinder. */
    fun grainAmplitude(stock: FilmStock, grainScale: Float): Float {
        if (grainScale <= 0.02f) return 0f
        val gain = if (stock.isMonochrome) GRAIN_AMP_GAIN_MONO else GRAIN_AMP_GAIN_COLOR
        val cap = if (stock.isMonochrome) GRAIN_AMP_CAP_MONO else GRAIN_AMP_CAP_COLOR
        return (stock.grainStrength * gain * minOf(grainScale, GRAIN_SCALE_CAP)).coerceIn(0f, cap)
    }

    // ---- Vector helpers mirroring the GLSL pipeline ----
    private fun mat3MulVec(m: FloatArray, v: FloatArray): FloatArray = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Single-pixel halation contribution in linear film exposure (extract weight + tint). The GPU
     * additionally blurs the extracted highlights with a separable Gaussian; the blur cannot be
     * represented per pixel, but the threshold, weight curve, tint and scale are identical.
     */
    fun halationContribution(
        linRgb: FloatArray,
        stock: FilmStock,
        halationScale: Float,
        exposureEv: Float = 0f
    ): FloatArray {
        val mult = 2f.pow(exposureEv)
        val r = linRgb[0] * mult
        val g = linRgb[1] * mult
        val b = linRgb[2] * mult
        val lum = LUMA_R * r + LUMA_G * g + LUMA_B * b
        val excess = maxOf(lum - stock.halationThreshold, 0f)
        val weight = excess / (excess + HALATION_WEIGHT_SOFTNESS)
        val gain = stock.halationStrength * halationScale * HALATION_GAIN * weight
        val glowR = r * gain * stock.halationTintR
        val glowG = g * gain * stock.halationTintG
        val glowB = b * gain * stock.halationTintB
        // Core warmth: red glow leaking into G/B over the lamp core
        val core = glowR * smoothstep(0.9f, 2.5f, lum)
        return floatArrayOf(glowR, glowG + core * 0.22f, glowB + core * 0.08f)
    }

    /** Raw sampled curve density (normalised over the full 24-decade dmin..dmax curve). */
    private fun sampledRaw(profile: FilmProfileData, channel: Int, H: Float): Float =
        profile.normalizedDensity(channel, H)

    /**
     * v0.39.2 anchor for negative sampled profiles: raw sampled density divided by its H=1.0
     * white point so H->0 reaches the Dmin floor, H=1 maps to white and contrast matches the
     * analytic H&D curve. Mirrors sampledAnchoredDensity() in the GLSL shaders.
     */
    private fun sampledAnchored(profile: FilmProfileData, channel: Int, H: Float): Float {
        val white = profile.whiteNormalizedDensity()[channel].coerceAtLeast(1e-4f)
        return (sampledRaw(profile, channel, H) / white).coerceIn(0f, 1f)
    }

    /** JVM mirror of the shaders' 10-band spectral reconstruction (410..680 nm, 30 nm step). */
    fun spectralEmulsionExposure(lin: FloatArray): FloatArray {
        val br = floatArrayOf(0.01f, 0.02f, 0.03f, 0.05f, 0.09f, 0.19f, 0.48f, 0.82f, 0.94f, 0.98f)
        val bg = floatArrayOf(0.04f, 0.09f, 0.22f, 0.56f, 0.80f, 0.74f, 0.48f, 0.16f, 0.05f, 0.01f)
        val bb = floatArrayOf(0.95f, 0.89f, 0.75f, 0.39f, 0.11f, 0.07f, 0.04f, 0.02f, 0.01f, 0.01f)
        val sB = floatArrayOf(0.26f, 0.34f, 0.24f, 0.11f, 0.04f, 0.01f, 0f, 0f, 0f, 0f)
        val sG = floatArrayOf(0.01f, 0.03f, 0.09f, 0.18f, 0.28f, 0.24f, 0.12f, 0.04f, 0.01f, 0f)
        val sR = floatArrayOf(0f, 0f, 0.01f, 0.02f, 0.05f, 0.12f, 0.26f, 0.28f, 0.17f, 0.09f)
        var ar = 0f; var ag = 0f; var ab = 0f
        for (i in 0..9) {
            val spd = lin[0] * br[i] + lin[1] * bg[i] + lin[2] * bb[i]
            ar += spd * sR[i]; ag += spd * sG[i]; ab += spd * sB[i]
        }
        return floatArrayOf(maxOf(ar, 0f), maxOf(ag, 0f), maxOf(ab, 0f))
    }

    /** Mixes the 10-band reconstruction into linear RGB with [SPECTRAL_MIX]. */
    fun applySpectralMix(lin: FloatArray): FloatArray {
        val spec = spectralEmulsionExposure(lin)
        return floatArrayOf(
            lin[0] + (spec[0] - lin[0]) * SPECTRAL_MIX,
            lin[1] + (spec[1] - lin[1]) * SPECTRAL_MIX,
            lin[2] + (spec[2] - lin[2]) * SPECTRAL_MIX
        )
    }

    // ---- v0.41: interlayer interimage (DIR) + spectral dye unmix ----

    /**
     * Exposure-domain interlayer interimage (DIR) inhibition.
     * [normD] is the first-pass developed density of each layer. Inhibitor release is proportional
     * to the developed dye amount: [normD] for negative stocks and (1 - [normD]) for reversal
     * stocks, where a high normalized density means clear (undeveloped) film. The inhibition
     * vector is centred on its mean so the common-mode density shift cancels — a neutral grey
     * (equal layer densities) is an exact fixed point and midtone brightness is preserved.
     * Negative stocks attenuate the exposure of inhibited layers (H * exp(-inhib)); reversal
     * stocks raise it (H * exp(+inhib)) because inhibition suppresses dye formation.
     */
    fun interlayerInhibition(normD: FloatArray, dirStrength: Float, reversal: Boolean = false): FloatArray {
        val s0 = if (reversal) 1f - normD[0] else normD[0]
        val s1 = if (reversal) 1f - normD[1] else normD[1]
        val s2 = if (reversal) 1f - normD[2] else normD[2]
        val k = dirStrength * DIR_INHIBITION_GAIN
        val i0 = k * (DIR_COUPLING[1] * s1 + DIR_COUPLING[2] * s2)
        val i1 = k * (DIR_COUPLING[3] * s0 + DIR_COUPLING[5] * s2)
        val i2 = k * (DIR_COUPLING[6] * s0 + DIR_COUPLING[7] * s1)
        val mean = (i0 + i1 + i2) * 0.333333f
        return floatArrayOf(i0 - mean, i1 - mean, i2 - mean)
    }

    /** Applies [interlayerInhibition] to layer exposures H (linear exposure units). */
    fun inhibitedExposure(H: FloatArray, inhibition: FloatArray, reversal: Boolean): FloatArray {
        val sign = if (reversal) 1f else -1f
        return floatArrayOf(
            H[0] * exp(sign * inhibition[0]),
            H[1] * exp(sign * inhibition[1]),
            H[2] * exp(sign * inhibition[2])
        )
    }

    /**
     * Spectral dye unmix in optical-density domain (Beer-Lambert: densities of overlapping dyes
     * add linearly). Maps apparent channel densities to dye-layer densities; every row of
     * [C41_COUPLER_UNMIX] sums to 1.0, so neutral grey is an exact fixed point. The matrix is
     * applied before the scanner/paper tone curve (no print-light fade needed: saturated
     * highlights converge to paper white naturally through [densityToPrint]).
     */
    fun dyeUnmixDensity(d: FloatArray): FloatArray {
        val u = mat3MulVec(C41_COUPLER_UNMIX, d)
        return floatArrayOf(
            (d[0] + (u[0] - d[0]) * DYE_UNMIX_STRENGTH).coerceIn(0f, 1f),
            (d[1] + (u[1] - d[1]) * DYE_UNMIX_STRENGTH).coerceIn(0f, 1f),
            (d[2] + (u[2] - d[2]) * DYE_UNMIX_STRENGTH).coerceIn(0f, 1f)
        )
    }

    /**
     * Film exposure -> developed normalized density (R, G, B), mirroring the shader from scene
     * linear sRGB through film balance, spectral matrix, H&D curve, DIR coupler and grain amplitude.
     * [grainFluctuation] is the zero-mean per-channel Monte-Carlo grain sample; pass null/zeros to
     * obtain the calibrated expectation E[developedD] (no grain contribution).
     */
    fun developedDensity(
        linRgb: FloatArray,
        stock: FilmStock,
        sceneCct: Int = 5500,
        scannerWb: Float = 0.65f,
        exposureEv: Float = 0f,
        push: Float = 0f,
        grainScale: Float = 0f,
        grainFluctuation: FloatArray? = null,
        profile: FilmProfileData? = null
    ): FloatArray {
        val gains = ColorScience.filmBalanceGains(sceneCct, stock.balanceCct, scannerWb)
        val mult = 2f.pow(exposureEv)
        val samplePushScale = maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE)
        val lin = floatArrayOf(
            maxOf(linRgb[0] * gains[0] * mult, 0f),
            maxOf(linRgb[1] * gains[1] * mult, 0f),
            maxOf(linRgb[2] * gains[2] * mult, 0f)
        )
        val pushPos = maxOf(push, 0f)
        val effGamma = floatArrayOf(
            stock.gammaR * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE),
            stock.gammaG * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE),
            stock.gammaB * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE)
        )
        val effDMin = floatArrayOf(
            stock.dMinR + PUSH_DMIN_PER_STOP * pushPos,
            stock.dMinG + PUSH_DMIN_PER_STOP * pushPos,
            stock.dMinB + PUSH_DMIN_PER_STOP * pushPos
        )
        val effDMax = floatArrayOf(
            stock.dMaxR + PUSH_DMAX_PER_STOP * push,
            stock.dMaxG + PUSH_DMAX_PER_STOP * push,
            stock.dMaxB + PUSH_DMAX_PER_STOP * push
        )
        val clumping = (stock.crystalClumping + PUSH_CLUMPING_PER_STOP * push).coerceIn(0.05f, 0.95f)
        val sigmaR = (0.18f + 0.22f * clumping).coerceIn(0.12f, 0.44f)
        val amp = grainAmplitude(stock, grainScale)
        // Grain variance-restoring gain depends on density; use the calibrated mid-scale value for
        // the expectation model (the exact per-pixel gain is evaluated in the shader).
        val grainGain = 1.0f + 0.35f * sigmaR

        if (stock.isMonochrome) {
            // Shader reads specWeights = vec3(uSpectralMatrix[0][0], [1][0], [2][0]) — column 0 of
            // the row-major stock matrix equals row 0 for all identical-row B&W stocks.
            val w0 = stock.spectralMatrix[0]
            val w1 = stock.spectralMatrix[3]
            val w2 = stock.spectralMatrix[6]
            val H = maxOf(w0 * lin[0] + w1 * lin[1] + w2 * lin[2], 0f)
            // v3.4: sampled film profile (1D LUT path); push/pull scales the normalized density.
            var d = if (profile != null) {
                if (stock.isReversal) {
                    (profile.normalizedDensity(0, H) * samplePushScale).coerceIn(0f, 1f)
                } else {
                    sampledAnchored(profile, 0, H)
                }
            } else {
                hdNormalizedDensity(H, effGamma[0], stock.toeSoftness, stock.shoulderSoftness)
            }
            if (amp > 0f && grainFluctuation != null) {
                d = (d + amp * grainGain * grainFluctuation[0]).coerceIn(0f, 1f)
            }
            return floatArrayOf(d, d, d)
        }

        val rawH = mat3MulVec(stock.spectralMatrix, applySpectralMix(lin))
        val H = floatArrayOf(maxOf(rawH[0], 0f), maxOf(rawH[1], 0f), maxOf(rawH[2], 0f))
        fun curveDensity(exposure: FloatArray): FloatArray = FloatArray(3) { c ->
            if (profile != null) {
                if (stock.isReversal) {
                    (profile.normalizedDensity(c, exposure[c]) * samplePushScale).coerceIn(0f, 1f)
                } else {
                    sampledAnchored(profile, c, exposure[c])
                }
            } else {
                hdNormalizedDensity(exposure[c], effGamma[c], stock.toeSoftness, stock.shoulderSoftness)
            }
        }
        val firstPass = curveDensity(H)
        // v0.41: exposure-domain interlayer interimage (DIR) inhibition — the inhibitor released
        // by each layer's developed silver attenuates (negative) or raises (reversal) neighbouring
        // layer exposures, then the H&D curve is re-evaluated at the inhibited exposure.
        val inhibitedH = inhibitedExposure(
            H, interlayerInhibition(firstPass, stock.dirCouplerStrength, stock.isReversal), stock.isReversal
        )
        val normD = curveDensity(inhibitedH)
        for (c in 0..2) {
            var d = normD[c]
            if (amp > 0f && grainFluctuation != null) {
                d = (d + amp * grainGain * grainFluctuation[c]).coerceIn(0f, 1f)
            }
            normD[c] = d
        }
        return normD
    }

    /**
     * Stage 2: developed density -> linear scanner/paper output (or light-table inspection when
     * [viewAsNegative] is true). Mirrors the shader's scanner/paper block exactly.
     */
    fun stage2ToLinear(
        developedD: FloatArray,
        stock: FilmStock,
        scanner: ScannerProfile,
        exposureEv: Float = 0f,
        push: Float = 0f,
        printContrast: Float = 1f,
        viewAsNegative: Boolean = false,
        profile: FilmProfileData? = null,
        paperLut: PaperLutPair? = null
    ): FloatArray {
        val pushPos = maxOf(push, 0f)
        val pushScale = maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE)
        val effDMin = floatArrayOf(
            stock.dMinR + PUSH_DMIN_PER_STOP * pushPos,
            stock.dMinG + PUSH_DMIN_PER_STOP * pushPos,
            stock.dMinB + PUSH_DMIN_PER_STOP * pushPos
        )
        val effDMax = floatArrayOf(
            stock.dMaxR + PUSH_DMAX_PER_STOP * push,
            stock.dMaxG + PUSH_DMAX_PER_STOP * push,
            stock.dMaxB + PUSH_DMAX_PER_STOP * push
        )
        val effGamma = floatArrayOf(
            stock.gammaR * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE),
            stock.gammaG * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE),
            stock.gammaB * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE)
        )
        val d = floatArrayOf(
            developedD[0].coerceIn(0f, 1f),
            developedD[1].coerceIn(0f, 1f),
            developedD[2].coerceIn(0f, 1f)
        )

        if (viewAsNegative) {
            if (stock.isMonochrome) {
                val physicalD = effDMin[0] + d[0] * (effDMax[0] - effDMin[0]) * MONO_DEVELOPED_D_SCALE
                val v = 10f.pow(-physicalD)
                return floatArrayOf(v * 0.97f, v * 0.98f, v * 1.00f)
            }
            val scale = if (stock.isReversal) REVERSAL_DEVELOPED_D_SCALE else NEGATIVE_DEVELOPED_D_SCALE
            return FloatArray(3) { c ->
                val filmD = if (stock.isReversal) {
                    effDMin[c] + (1f - d[c]) * (effDMax[c] - effDMin[c]) * scale
                } else {
                    effDMin[c] + d[c] * (effDMax[c] - effDMin[c]) * scale
                }
                10f.pow(-filmD)
            }
        }

        // v0.40.0: calibrated optical paper/output LUT stage (C1 physical density above base ->
        // paper log exposure + enlarger CMY printer bias, C2 -> linear print RGB with base-flare floor).
        if (paperLut != null) {
            val cal = paperLut.computeEnlargerCalibration(profile)
            val aboveBase = FloatArray(3) { c -> d[c].coerceIn(0f, 1f) * cal.densityScale[c] }
            val rawLogE = paperLut.c1.sampleRgb(aboveBase[0], aboveBase[1], aboveBase[2])
            val logE = FloatArray(3) { c -> rawLogE[c] + cal.printerBias[c] }
            val lin = paperLut.c2.sampleRgb(logE[0], logE[1], logE[2])
            return FloatArray(3) { c ->
                val v = (maxOf(lin[c], 0f) - cal.paperFloor[c]) / maxOf(1f - cal.paperFloor[c], 0.1f)
                v.coerceIn(0f, 1f)
            }
        }

        var geScalar = GAMMA_SCALE * maxOf(scanner.paperGamma * printContrast, PAPER_GAMMA_MIN)
        if (profile != null && !stock.isReversal) geScalar *= pushScale
        var crush = scanner.blackPointCrush.coerceIn(0f, 0.6f)
        val roll = scanner.shoulderRoll.coerceIn(0f, 1f)
        var lift = scanner.shadowLift.coerceIn(0f, 0.25f)
        if (stock.isReversal) {
            crush *= REVERSAL_CRUSH_SCALE
            lift = (lift + REVERSAL_BASE_LIFT).coerceIn(0f, 0.25f)
        }

        if (stock.isMonochrome) {
            val dWhite = if (profile != null) {
                if (stock.isReversal) 0f else 1f
            } else {
                hdNormalizedDensity(1f, effGamma[0], stock.toeSoftness, stock.shoulderSoftness)
            }
            val p = densityToPrint(d[0], dWhite, effDMin[0], effDMax[0], geScalar, crush, roll, lift, stock.isReversal)
            val shadowTerm = (1f - p) * (1f - p) * p
            val midTerm = 4f * p * (1f - p)
            return floatArrayOf(
                p * scanner.paperWhiteR + scanner.shadowSplitR * shadowTerm + scanner.midtoneWarmthR * midTerm,
                p * scanner.paperWhiteG + scanner.shadowSplitG * shadowTerm + scanner.midtoneWarmthG * midTerm,
                p * scanner.paperWhiteB + scanner.shadowSplitB * shadowTerm + scanner.midtoneWarmthB * midTerm
            )
        }

        val dWhite = FloatArray(3) { c ->
            if (profile != null) {
                if (stock.isReversal) 0f else 1f
            } else {
                hdNormalizedDensity(1f, effGamma[c], stock.toeSoftness, stock.shoulderSoftness)
            }
        }
        // v0.41: spectral dye unmix in optical-density domain (Beer-Lambert), applied before the
        // scanner/paper tone curve; replaces the v0.40 print-light matrix + highlight fade.
        val unmixedD = dyeUnmixDensity(d)
        val p = FloatArray(3) { c ->
            densityToPrint(unmixedD[c], dWhite[c], effDMin[c], effDMax[c], geScalar, crush, roll, lift, stock.isReversal)
        }
        var cp = mat3MulVec(scanner.colorMatrix, p)
        for (c in 0..2) cp[c] = maxOf(cp[c], 0f)
        val luma = LUMA_R * cp[0] + LUMA_G * cp[1] + LUMA_B * cp[2]
        cp[0] *= scanner.paperWhiteR
        cp[1] *= scanner.paperWhiteG
        cp[2] *= scanner.paperWhiteB
        val shadowMask = (1f - luma) * (1f - luma) * smoothstep(0f, 0.12f, luma)
        val midTerm = 4f * luma * (1f - luma)
        cp[0] += scanner.shadowSplitR * shadowMask + scanner.midtoneWarmthR * midTerm
        cp[1] += scanner.shadowSplitG * shadowMask + scanner.midtoneWarmthG * midTerm
        cp[2] += scanner.shadowSplitB * shadowMask + scanner.midtoneWarmthB * midTerm
        val newLuma = LUMA_R * cp[0] + LUMA_G * cp[1] + LUMA_B * cp[2]
        val sat = stock.dyeSaturation * scanner.saturationBoost
        for (c in 0..2) cp[c] = newLuma + (cp[c] - newLuma) * sat
        return cp
    }

    /**
     * Full single-pixel reference render: linear scene sRGB + halation -> film balance -> spectral
     * matrix -> H&D + DIR -> grain amplitude -> scanner/paper -> sRGB. Pass [grainFluctuation]
     * (zero-mean) to include a grain sample; pass [viewAsNegative] for light-table inspection.
     */
    fun renderPixelSrgb(
        linRgb: FloatArray,
        stock: FilmStock,
        scanner: ScannerProfile,
        sceneCct: Int = stock.balanceCct,
        scannerWb: Float = 0.65f,
        exposureEv: Float = 0f,
        push: Float = 0f,
        printContrast: Float = 1f,
        grainScale: Float = 0f,
        halationScale: Float = 0f,
        grainFluctuation: FloatArray? = null,
        viewAsNegative: Boolean = false,
        profile: FilmProfileData? = null,
        paperLut: PaperLutPair? = null
    ): FloatArray {
        // Halation is added before film balance in the Darkroom shader (after scattering). Here the
        // contribution is computed in scene-linear exposure units, so divide out the EV multiplier
        // that halationContribution applies internally before adding to pre-exposure linear RGB.
        val lin = linRgb.copyOf()
        if (halationScale > 0f && stock.halationStrength > 0f) {
            val glow = halationContribution(lin, stock, halationScale, exposureEv)
            val undoEv = 2f.pow(-exposureEv)
            for (c in 0..2) lin[c] = maxOf(lin[c] + glow[c] * undoEv, 0f)
        }
        val d = developedDensity(lin, stock, sceneCct, scannerWb, exposureEv, push, grainScale, grainFluctuation, profile)
        val linearOut = stage2ToLinear(d, stock, scanner, exposureEv, push, printContrast, viewAsNegative, profile, paperLut)
        return floatArrayOf(
            linearToSrgb(linearOut[0]),
            linearToSrgb(linearOut[1]),
            linearToSrgb(linearOut[2])
        )
    }

    /** Complete single-channel render of one exposure level H for a stock/scanner pair. */
    fun renderChannelSrgb(
        H: Float,
        stock: FilmStock,
        scanner: ScannerProfile,
        channel: Int,
        exposureEv: Float = 0f,
        push: Float = 0f,
        printContrast: Float = 1f,
        sceneCct: Int = stock.balanceCct,
        scannerWb: Float = 0.65f,
        profile: FilmProfileData? = null,
        paperLut: PaperLutPair? = null
    ): Float {
        val gamma = when (channel) { 0 -> stock.gammaR; 1 -> stock.gammaG; else -> stock.gammaB }
        val dMin = when (channel) { 0 -> stock.dMinR; 1 -> stock.dMinG; else -> stock.dMinB }
        val dMax = when (channel) { 0 -> stock.dMaxR; 1 -> stock.dMaxG; else -> stock.dMaxB }
        val h = H * 2f.pow(exposureEv)
        val effGamma = gamma * maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE)
        val effDMin = dMin + PUSH_DMIN_PER_STOP * maxOf(push, 0f)
        val effDMax = dMax + PUSH_DMAX_PER_STOP * push
        // Film balance gain for this channel (scene illuminant vs stock balance), matching the shader.
        val gains = ColorScience.filmBalanceGains(sceneCct, stock.balanceCct, scannerWb)
        val pushScale = maxOf(1f + PUSH_GAMMA_PER_STOP * push, PUSH_GAMMA_MIN_SCALE)
        val dn = if (profile != null) {
            if (stock.isReversal) {
                (profile.normalizedDensity(channel, h * gains[channel]) * pushScale).coerceIn(0f, 1f)
            } else {
                sampledAnchored(profile, channel, h * gains[channel])
            }
        } else {
            hdNormalizedDensity(h * gains[channel], effGamma, stock.toeSoftness, stock.shoulderSoftness)
        }
        val dWhite = if (profile != null) {
            if (stock.isReversal) 0f else 1f
        } else {
            hdNormalizedDensity(1f, effGamma, stock.toeSoftness, stock.shoulderSoftness)
        }
        if (paperLut != null) {
            val cal = paperLut.computeEnlargerCalibration(profile)
            val aboveBase = dn.coerceIn(0f, 1f) * cal.densityScale[channel]
            val rawLogE = paperLut.c1.sampleRgb(
                if (channel == 0) aboveBase else cal.densityScale[0] * 0.5f,
                if (channel == 1) aboveBase else cal.densityScale[1] * 0.5f,
                if (channel == 2) aboveBase else cal.densityScale[2] * 0.5f
            )
            val logE = FloatArray(3) { c -> rawLogE[c] + cal.printerBias[c] }
            val lin = paperLut.c2.sampleRgb(logE[0], logE[1], logE[2])
            val v = (maxOf(lin[channel], 0f) - cal.paperFloor[channel]) / maxOf(1f - cal.paperFloor[channel], 0.1f)
            return linearToSrgb(v.coerceIn(0f, 1f))
        }
        val geBase = GAMMA_SCALE * maxOf(scanner.paperGamma * printContrast, PAPER_GAMMA_MIN)
        val ge = if (profile != null && !stock.isReversal) geBase * pushScale else geBase
        val p = densityToPrint(
            dn, dWhite, effDMin, effDMax, ge,
            scanner.blackPointCrush, scanner.shoulderRoll, scanner.shadowLift, stock.isReversal
        )
        return linearToSrgb(p)
    }

    /** Convenience for tests: rounded sRGB 0..255 of [renderPixelSrgb]. */
    internal fun srgb255(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
}
