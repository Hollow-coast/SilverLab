package com.silverlab.film.engine

import kotlin.math.log10

/**
 * Sampled characteristic curve (SilverLab v3.4, derived from Fotufilm CC BY-SA 4.0 profile data).
 *
 * The curve is a C1 Hermite spline through every sample, with zero tangents at both endpoints
 * (constant extrapolation beyond the sampled range) and monotonicity-preserving harmonic-mean
 * tangents at interior knots where the neighbouring secants have the same sign (otherwise zero).
 * This keeps local extrema and prevents overshoot between samples.
 *
 * [logExposure] is log10 exposure relative to mid-grey (0 = 18% scene grey); [density] is diffuse
 * density in absolute units (including base+fog).
 */
data class SampledCurve(
    val logExposure: FloatArray,
    val density: FloatArray,
    val slopes: FloatArray
) {
    val sampleCount: Int get() = logExposure.size
    val densityMin: Float by lazy(LazyThreadSafetyMode.NONE) { density.minOrNull() ?: 0f }
    val densityMax: Float by lazy(LazyThreadSafetyMode.NONE) { density.maxOrNull() ?: 0f }

    /** C1 Hermite evaluation; clamps to the endpoint densities outside the sample range. */
    fun densityAt(x: Float): Float {
        val n = logExposure.size
        if (n == 0) return 0f
        if (x <= logExposure[0]) return density[0]
        if (x >= logExposure[n - 1]) return density[n - 1]
        var low = 0
        var high = n - 1
        while (high - low > 1) {
            val mid = (low + high) ushr 1
            if (logExposure[mid] <= x) low = mid else high = mid
        }
        return hermite(
            x.toDouble(), logExposure[low].toDouble(), logExposure[high].toDouble(),
            density[low].toDouble(), density[high].toDouble(),
            slopes[low].toDouble(), slopes[high].toDouble()
        ).toFloat()
    }

    /**
     * Inverse lookup: log exposure at which the curve reaches density [d].
     * For targets beyond the sampled density range returns the endpoint / peak-density knot.
     */
    fun logExposureForDensity(d: Float): Float {
        val n = density.size
        if (n == 0) return 0f
        if (n == 1) return logExposure[0]
        var upper = -1
        for (i in 0 until n) {
            if (density[i] >= d) {
                upper = i
                break
            }
        }
        if (upper < 0) {
            var peak = 0
            for (i in 1 until n) if (density[i] > density[peak]) peak = i
            return logExposure[peak]
        }
        if (upper == 0) return logExposure[0]
        var lower = upper - 1
        while (lower > 0 && density[lower] > d) lower--
        if (density[lower] > d) return logExposure[0]
        if (density[lower] == d) return logExposure[lower]
        var lo = logExposure[lower]
        var hi = logExposure[upper]
        repeat(48) {
            val mid = 0.5f * (lo + hi)
            if (densityAt(mid) < d) lo = mid else hi = mid
        }
        return 0.5f * (lo + hi)
    }

    /** Density normalized to the sampled [0..1] range (base+fog -> 0, sampled Dmax -> 1). */
    fun normalizedDensityAt(x: Float): Float {
        val range = densityMax - densityMin
        if (range <= 1e-6f) return 0f
        return ((densityAt(x) - densityMin) / range).coerceIn(0f, 1f)
    }

    /** Signed slope of the underlying spline (derivative) at [x], in density per log10 exposure. */
    fun slopeAt(x: Float): Float {
        val eps = 1e-3f
        return (densityAt(x + eps) - densityAt(x - eps)) / (2f * eps)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SampledCurve) return false
        return logExposure.contentEquals(other.logExposure) &&
            density.contentEquals(other.density) &&
            slopes.contentEquals(other.slopes)
    }

    override fun hashCode(): Int {
        var result = logExposure.contentHashCode()
        result = 31 * result + density.contentHashCode()
        result = 31 * result + slopes.contentHashCode()
        return result
    }

    companion object {
        const val MAX_SAMPLES = 1024

        fun hermite(x: Double, x0: Double, x1: Double, y0: Double, y1: Double, m0: Double, m1: Double): Double {
            val h = x1 - x0
            if (h <= 0.0) return y0
            val t = ((x - x0) / h).coerceIn(0.0, 1.0)
            val delta = y1 - y0
            val a = h * m0
            val b = h * m1
            return y0 + t * (a + t * (3.0 * delta - 2.0 * a - b + t * (-2.0 * delta + a + b)))
        }

        /**
         * Builds slopes identically to Fotufilm's SampledCharacteristicCurve: harmonic-mean
         * tangents (Fritsch-Carlson style weights) where neighbouring secants share a sign, zero at
         * extrema and endpoints. Float inputs, double intermediates.
         */
        fun slopesFor(logExposure: FloatArray, density: FloatArray): FloatArray {
            val n = density.size
            val slopes = FloatArray(n)
            for (i in 1 until n - 1) {
                val h0 = logExposure[i].toDouble() - logExposure[i - 1].toDouble()
                val h1 = logExposure[i + 1].toDouble() - logExposure[i].toDouble()
                val d0 = (density[i].toDouble() - density[i - 1].toDouble()) / h0
                val d1 = (density[i + 1].toDouble() - density[i].toDouble()) / h1
                if (d0 * d1 > 0.0) {
                    val w0 = 2.0 * h1 + h0
                    val w1 = h1 + 2.0 * h0
                    slopes[i] = ((w0 + w1) / (w0 / d0 + w1 / d1)).toFloat()
                }
            }
            return slopes
        }

        /** Validates and constructs a curve, deriving the C1 Hermite slopes. */
        fun fromSamples(logExposure: FloatArray, density: FloatArray): SampledCurve {
            require(logExposure.size == density.size) { "logExposure and density must have equal length" }
            require(logExposure.size in 2..MAX_SAMPLES) { "sampled curve needs 2..$MAX_SAMPLES points" }
            for (i in logExposure.indices) {
                require(logExposure[i].isFinite() && density[i].isFinite()) { "curve values must be finite" }
                if (i > 0) require(logExposure[i] > logExposure[i - 1]) { "logExposure must be strictly increasing" }
            }
            return SampledCurve(logExposure, density, slopesFor(logExposure, density))
        }
    }
}

/**
 * Runtime film profile used by the sampled H&D renderer. Field names follow the SilverLab v3.4
 * data-model contract; optional fields carried from Fotufilm are not required by the shader.
 */
data class FilmProfileData(
    val id: String,
    val curves: List<SampledCurve>,
    val sensitivity: FloatArray? = null,
    val dyeDensity: FloatArray? = null,
    val minimumDensity: FloatArray? = null,
    val grainSizeMm: Float? = null,
    val grainProfile: FloatArray? = null,
    val halation: FloatArray? = null,
    val paperCurve: SampledCurve? = null,
    val source: String = "Fotufilm (https://fotufilm.com)",
    val licence: String = "CC BY-SA 4.0",
    val isMonochrome: Boolean = false,
    val isReversal: Boolean = false,
    val grainStrength: Float? = null,
    val paperMidDensity: Float? = null,
    val paperParams: FloatArray? = null,
    val physical: PhysicalProfile? = null
) {
    init {
        require(id.isNotBlank()) { "profile id must not be blank" }
        require(curves.isNotEmpty()) { "profile needs at least one curve" }
    }

    val spectralPrint by lazy { SpectralPrint.build(this) }

    fun curveForChannel(channel: Int): SampledCurve =
        if (curves.size >= 3) curves[channel.coerceIn(0, 2)] else curves[0]

    /** log10(H / 0.18): maps SilverLab linear scene exposure H to the Fotufilm mid-grey axis. */
    fun logExposureForH(H: Float): Float = log10(maxOf(H, 1e-12f) / MID_GREY)

    fun normalizedDensity(channel: Int, H: Float): Float =
        curveForChannel(channel).normalizedDensityAt(logExposureForH(H))

    /** Normalized density at the H = 1.0 paper-white anchor for each layer. */
    fun whiteNormalizedDensity(): FloatArray {
        val x = log10(1f / MID_GREY)
        return FloatArray(3) { c -> curveForChannel(c).normalizedDensityAt(x) }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FilmProfileData) return false
        return id == other.id && curves == other.curves && isMonochrome == other.isMonochrome &&
            isReversal == other.isReversal
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + curves.hashCode()
        result = 31 * result + isMonochrome.hashCode()
        result = 31 * result + isReversal.hashCode()
        return result
    }

    companion object {
        const val MID_GREY = 0.18f
    }
}

/**
 * Builds the 1D curve LUT texture consumed by the shaders (512 samples per record, 4 rows):
 *   row 0 = normalized density of the red layer, row 1 = green, row 2 = blue,
 *   row 3 texel 0 = (dWhiteR, dWhiteG, dWhiteB, 1).
 * The LUT is uniform in x = log10(H / 0.18) over [-4, +4] (about +/-13.3 stops around 18% grey).
 */
object ProfileCurveLut {
    const val WIDTH = 512
    const val ROWS = 4
    const val WHITE_ROW = 3
    const val LOG_X_MIN = -4f
    const val LOG_X_MAX = 4f

    fun build(profile: FilmProfileData): FloatArray {
        val out = FloatArray(WIDTH * ROWS * 4)
        for (row in 0 until 3) {
            val curve = profile.curveForChannel(row)
            for (i in 0 until WIDTH) {
                val x = LOG_X_MIN + (LOG_X_MAX - LOG_X_MIN) * (i.toFloat() / (WIDTH - 1).toFloat())
                val v = curve.normalizedDensityAt(x)
                val base = (row * WIDTH + i) * 4
                out[base] = v
                out[base + 1] = v
                out[base + 2] = v
                out[base + 3] = 1f
            }
        }
        val white = profile.whiteNormalizedDensity()
        val wbase = (WHITE_ROW * WIDTH) * 4
        out[wbase] = white[0]
        out[wbase + 1] = white[1]
        out[wbase + 2] = white[2]
        out[wbase + 3] = 1f
        return out
    }

    /** JVM mirror of the GLSL texelFetch lookup for unit tests. */
    fun sample(lut: FloatArray, row: Int, H: Float): Float {
        val x = log10(maxOf(H, 1e-9f) / FilmProfileData.MID_GREY)
        val u = ((x - LOG_X_MIN) / (LOG_X_MAX - LOG_X_MIN)).coerceIn(0f, 1f) * (WIDTH - 1).toFloat()
        val i0 = u.toInt().coerceIn(0, WIDTH - 1)
        val i1 = (i0 + 1).coerceAtMost(WIDTH - 1)
        val f = u - i0.toFloat()
        val a = lut[(row * WIDTH + i0) * 4]
        val b = lut[(row * WIDTH + i1) * 4]
        return a + (b - a) * f
    }

    fun white(lut: FloatArray): FloatArray {
        val base = (WHITE_ROW * WIDTH) * 4
        return floatArrayOf(lut[base], lut[base + 1], lut[base + 2])
    }

    /** Slope multiplier for negative log exposure or reversal density. */
    fun pushScale(push: Float): Float =
        maxOf(1f + Sensitometry.PUSH_GAMMA_PER_STOP * push, Sensitometry.PUSH_GAMMA_MIN_SCALE)

    fun scaledWhite(lut: FloatArray, push: Float): FloatArray {
        val s = pushScale(push)
        val w = white(lut)
        return floatArrayOf(
            (w[0] * s).coerceIn(0f, 1f),
            (w[1] * s).coerceIn(0f, 1f),
            (w[2] * s).coerceIn(0f, 1f)
        )
    }
}

/** Shared attribution / version strings (must match app/src/main/assets/credits/). */
object Credits {
    const val APP_VERSION_LABEL = "SILVERLAB 0.42.0"
    const val SOFTWARE_TAG = "SilverLab 0.42.0"

    const val FOTUFILM_ATTRIBUTION =
        "Film profile data adapted from Fotufilm (https://fotufilm.com),\n" +
            "\u00a9 MUAStudio Inc., CC BY-SA 4.0. Changes: converted to compact binary,\n" +
            "reduced to fields used by SilverLab; a few curves resampled to one logExposure grid."

    const val SPEKTRAFILM_ATTRIBUTION =
        "Derived from spektrafilm by Andrea Volpato\n" +
            "https://github.com/andreavolpato/spektrafilm\n" +
            "Licensed CC BY-SA 4.0\n" +
            "Modified by SilverLab (v3.4–v3.6)."

    const val SPECTRAL_FILM_LUT_ATTRIBUTION =
        "Output 3D LUT data (_sl) derived from Spectral Film LUT by Jan Lohse\n" +
            "https://github.com/JanLohse/spectral_film_lut (via Norton0924/OpenSourceLuts)\n" +
            "Licensed MIT License — separate from CC BY-SA 4.0 assets.\n" +
            "Converted to SilverLab SL_LUT3D binary (v3.5)."

    const val LATENT_TABLES_ATTRIBUTION =
        "7-EV spectral LUT & grain tables derived from spektrafilm by Andrea Volpato\n" +
            "via relaxer12/latent-spectral-tables (CC BY-SA 4.0)\n" +
            "Modified by SilverLab (v3.5): axis-transposed and packed into SLLT binary."
}
