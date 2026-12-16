package com.silverlab.film.raw

import kotlin.math.abs

/**
 * Colour science helpers shared by live Camera2 captures and DNG imports.
 *
 * Both APIs use the DNG matrix conventions:
 *  - `ColorMatrix1` / Camera2 `SENSOR_COLOR_TRANSFORM1` map XYZ (under the calibration illuminant)
 *    -> camera native RGB, so they have to be inverted and chromatically adapted to D50.
 *    (Verified on-device: the OnePlus 13 HAL reports SENSOR_COLOR_TRANSFORM1 == the ColorMatrix1
 *    that DngCreator writes into its DNGs, and M @ D50_white equals the as-shot neutral.)
 *  - `ForwardMatrix1` / Camera2 `SENSOR_FORWARD_MATRIX1` map *white-balanced* camera RGB -> XYZ
 *    (already D50-relative). This is the preferred path because the engine applies white-balance
 *    gains before the colour matrix; the matrix needs no inversion and no adaptation.
 * Matrices are used colorimetrically; rows are NOT re-normalised.
 */
object ColorScience {
    /** TIFF/EXIF LightSource codes used by DNG CalibrationIlluminant1/2 and Camera2 reference illuminants. */
    const val ILLUMINANT_STD_A = 17
    const val ILLUMINANT_D55 = 20
    const val ILLUMINANT_D65 = 21
    const val ILLUMINANT_D75 = 22
    const val ILLUMINANT_D50 = 23
    const val ILLUMINANT_TUNGSTEN = 24

    /** Nominal correlated colour temperature (K) for standard DNG LightSource illuminant codes. */
    fun illuminantCct(illuminant: Int): Float = when (illuminant) {
        17 -> 2856f   // Standard Light A
        24 -> 3200f   // ISO Studio Tungsten
        23 -> 5003f   // D50
        20 -> 5503f   // D55
        21 -> 6504f   // D65
        22 -> 7504f   // D75
        else -> 5500f
    }

    /**
     * Adobe DNG 1.4 Section 6 inverse-temperature (1/CCT) interpolation between two 3x3 calibration
     * matrices [m1] (at [ill1]) and [m2] (at [ill2]) for a scene at [sceneCct] K.
     */
    fun interpolateMatrixByCct(
        m1: FloatArray,
        ill1: Int,
        m2: FloatArray?,
        ill2: Int?,
        sceneCct: Int
    ): FloatArray {
        if (m2 == null || m2.size != 9 || ill2 == null || m2.all { it == 0f }) return m1.copyOf()
        val t1 = illuminantCct(ill1)
        val t2 = illuminantCct(ill2)
        if (abs(t1 - t2) < 50f) return m1.copyOf()
        val invScene = 1f / sceneCct.coerceIn(1800, 15000).toFloat()
        val inv1 = 1f / t1
        val inv2 = 1f / t2
        val g = ((invScene - inv2) / (inv1 - inv2)).coerceIn(0f, 1f)
        return FloatArray(9) { i -> m1[i] * g + m2[i] * (1f - g) }
    }

    /**
     * Full Adobe DNG 1.4 dual-illuminant colour pipeline:
     *  1. Iteratively estimates scene CCT from [asShotNeutral] using interpolated CM1/CM2 (2 passes).
     *  2. Interpolates ForwardMatrix1/2 (preferred) or ColorMatrix1/2 by 1/CCT.
     *  3. Returns Pair(cameraToLinearSrgb3x3, sceneCct).
     */
    fun computeDualIlluminantCameraToLinearSrgb(
        cm1: FloatArray?,
        ill1: Int = ILLUMINANT_D65,
        cm2: FloatArray? = null,
        ill2: Int? = null,
        fm1: FloatArray? = null,
        fm2: FloatArray? = null,
        asShotNeutral: FloatArray? = null
    ): Pair<FloatArray, Int> {
        val hasCm1 = cm1 != null && cm1.size == 9 && cm1.any { it != 0f }
        val hasCm2 = cm2 != null && cm2.size == 9 && cm2.any { it != 0f } && ill2 != null
        val hasFm1 = fm1 != null && fm1.size == 9 && fm1.any { it != 0f }
        val hasFm2 = fm2 != null && fm2.size == 9 && fm2.any { it != 0f } && ill2 != null

        var sceneCct = if (hasCm1) sceneCctFromNeutral(cm1, asShotNeutral) else 5500
        if (hasCm1 && hasCm2 && asShotNeutral != null && asShotNeutral.size >= 3) {
            repeat(2) {
                val cmInterp = interpolateMatrixByCct(cm1!!, ill1, cm2, ill2, sceneCct)
                sceneCct = sceneCctFromNeutral(cmInterp, asShotNeutral)
            }
        }

        val matrix = when {
            hasFm1 -> {
                val fm = if (hasFm2) interpolateMatrixByCct(fm1!!, ill1, fm2, ill2, sceneCct) else fm1!!
                computeCameraToLinearSrgbFromForwardMatrix(fm)
            }
            hasCm1 -> {
                val cm = if (hasCm2) interpolateMatrixByCct(cm1!!, ill1, cm2, ill2, sceneCct) else cm1!!
                computeCameraToLinearSrgb(cm, ill1, asShotNeutral)
            }
            else -> DEFAULT_CAMERA_TO_SRGB.copyOf()
        }
        return matrix to sceneCct
    }

    // Bradford-adapted CIE XYZ (D50) -> Linear sRGB (D65)
    private val XYZ_D50_TO_LINEAR_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f
    )

    // Linear sRGB (D65) -> Bradford-adapted CIE XYZ (D50), exact inverse of XYZ_D50_TO_LINEAR_SRGB
    val LINEAR_SRGB_TO_XYZ_D50 = floatArrayOf(
        0.4360747f, 0.3850649f, 0.1430804f,
        0.2225045f, 0.7168786f, 0.0606169f,
        0.0139322f, 0.0971045f, 0.7141733f
    )

    // CIE XYZ (D65 white) -> Linear sRGB (IEC 61966-2-1). Used for radiometric quantities
    // (Planckian scene/film illuminant RGB, AWB gain inversion) that are already D65-referenced.
    private val XYZ_D65_TO_LINEAR_SRGB = floatArrayOf(
        3.2404542f, -1.5371385f, -0.4985314f,
        -0.9692660f, 1.8760108f, 0.0415560f,
        0.0556434f, -0.2040259f, 1.0572252f
    )

    // Bradford cone-response matrix and its inverse (chromatic adaptation)
    private val BRADFORD = floatArrayOf(
        0.8951f, 0.2664f, -0.1614f,
        -0.7502f, 1.7135f, 0.0367f,
        0.0389f, -0.0685f, 1.0296f
    )
    private val BRADFORD_INV = floatArrayOf(
        0.9869929f, -0.1470543f, 0.1599627f,
        0.4323053f, 0.5183603f, 0.0492912f,
        -0.0085287f, 0.0400428f, 0.9684867f
    )

    private val D50_WHITE = floatArrayOf(0.96422f, 1.0f, 0.82521f)

    val DEFAULT_CAMERA_TO_SRGB = floatArrayOf(
        1.60f, -0.50f, -0.10f,
        -0.22f, 1.32f, -0.10f,
        -0.04f, -0.34f, 1.38f
    )

    /** XYZ white points (Y = 1) for the illuminants we adapt from; null = unknown. */
    private fun illuminantWhite(illuminant: Int): FloatArray? = when (illuminant) {
        21 -> floatArrayOf(0.95047f, 1.0f, 1.08883f)  // D65
        20 -> floatArrayOf(0.95682f, 1.0f, 0.92149f)  // D55
        23 -> floatArrayOf(0.96422f, 1.0f, 0.82521f)  // D50
        17 -> floatArrayOf(1.09850f, 1.0f, 0.35585f)  // Standard light A
        24 -> floatArrayOf(1.09850f, 1.0f, 0.35585f)  // ISO studio tungsten (~A)
        else -> null
    }

    /**
     * DNG `ColorMatrix1` / Camera2 `SENSOR_COLOR_TRANSFORM1` (XYZ -> as-shot, non white-balanced
     * camera RGB) -> linear sRGB, for white-balanced input (the engine multiplies by wbGains
     * first). The inverse matrix is followed by a diagonal [asShotNeutral] scaling (raw = wb *
     * neutral, so XYZ = inv(M) * diag(neutral) * wb), then adapted from [illuminant] to D50.
     */
    fun computeCameraToLinearSrgb(
        xyzToCam: FloatArray?,
        illuminant: Int = ILLUMINANT_D65,
        asShotNeutral: FloatArray? = null
    ): FloatArray {
        if (xyzToCam == null || xyzToCam.size != 9) return DEFAULT_CAMERA_TO_SRGB.copyOf()
        var camToXyz = invert3x3(xyzToCam) ?: return DEFAULT_CAMERA_TO_SRGB.copyOf()
        if (asShotNeutral != null && asShotNeutral.size >= 3) {
            val diag = floatArrayOf(
                asShotNeutral[0], 0f, 0f,
                0f, asShotNeutral[1], 0f,
                0f, 0f, asShotNeutral[2]
            )
            // Adobe DNG 1.4 Section 6.2.2: adapt from the actual scene white point
            // XYZ_scene = inv(ColorMatrix) * asShotNeutral to D50 so white-balanced neutrals
            // always map cleanly to neutral linear sRGB under any illuminant.
            val sceneXyz = multiplyMatVec(camToXyz, asShotNeutral)
            camToXyz = multiply3x3(camToXyz, diag)
            if (sceneXyz[1] > 1e-4f && sceneXyz.all { it.isFinite() && it > 0f }) {
                val sceneWhite = floatArrayOf(sceneXyz[0] / sceneXyz[1], 1f, sceneXyz[2] / sceneXyz[1])
                val adapted = adaptXyzWhiteToD50(camToXyz, sceneWhite)
                val out = multiply3x3(XYZ_D50_TO_LINEAR_SRGB, adapted)
                if (out.none { it.isNaN() || it.isInfinite() }) return out
            }
        }
        return cameraToLinearSrgbFromCamToXyz(camToXyz, illuminant)
    }

    /**
     * Camera2 `SENSOR_FORWARD_MATRIX1` / DNG `ForwardMatrix1` (white-balanced camera RGB -> XYZ D50)
     * -> linear sRGB. Already D50-relative, so no inversion and no chromatic adaptation.
     */
    fun computeCameraToLinearSrgbFromForwardMatrix(forwardMatrix: FloatArray?): FloatArray {
        if (forwardMatrix == null || forwardMatrix.size != 9) return DEFAULT_CAMERA_TO_SRGB.copyOf()
        val out = multiply3x3(XYZ_D50_TO_LINEAR_SRGB, forwardMatrix)
        if (out.any { it.isNaN() || it.isInfinite() }) return DEFAULT_CAMERA_TO_SRGB.copyOf()
        return out
    }

    /**
     * Camera RGB -> XYZ of the reference illuminant -> linear sRGB.
     * Used directly, without inversion (the XYZ-space half of the pipeline).
     */
    fun cameraToLinearSrgbFromCamToXyz(camToXyz: FloatArray?, illuminant: Int = ILLUMINANT_D65): FloatArray {
        if (camToXyz == null || camToXyz.size != 9) return DEFAULT_CAMERA_TO_SRGB.copyOf()
        val adapted = adaptXyzToD50(camToXyz, illuminant)
        val out = multiply3x3(XYZ_D50_TO_LINEAR_SRGB, adapted)
        if (out.any { it.isNaN() || it.isInfinite() }) return DEFAULT_CAMERA_TO_SRGB.copyOf()
        return out
    }

    /**
     * Bradford-adapts an XYZ -> XYZ matrix whose source white point is [illuminant] to D50.
     * Unknown illuminants are passed through unchanged.
     */
    internal fun adaptXyzToD50(xyzToXyz: FloatArray, illuminant: Int): FloatArray {
        val white = illuminantWhite(illuminant) ?: return xyzToXyz.copyOf()
        return adaptXyzWhiteToD50(xyzToXyz, white)
    }

    private fun adaptXyzWhiteToD50(xyzToXyz: FloatArray, white: FloatArray): FloatArray {
        if (abs(white[0] - D50_WHITE[0]) < 1e-4f && abs(white[2] - D50_WHITE[2]) < 1e-4f) {
            return xyzToXyz.copyOf()
        }
        val srcCone = multiplyMatVec(BRADFORD, white)
        val dstCone = multiplyMatVec(BRADFORD, D50_WHITE)
        val scale = floatArrayOf(
            dstCone[0] / srcCone[0], 0f, 0f,
            0f, dstCone[1] / srcCone[1], 0f,
            0f, 0f, dstCone[2] / srcCone[2]
        )
        val m = multiply3x3(BRADFORD_INV, multiply3x3(scale, BRADFORD))
        return multiply3x3(m, xyzToXyz)
    }

    /** xy chromaticity of a Planckian radiator; Kimberly/McCamy approximation, 2000..10000 K. */
    internal fun planckianXy(cct: Float): FloatArray {
        val t = cct.coerceIn(2000f, 10000f)
        val x = if (t < 6500f) {
            -0.2661239e9f / (t * t * t) - 0.2343589e6f / (t * t) + 0.8776956e3f / t + 0.179910f
        } else {
            -3.0258469e9f / (t * t * t) + 2.1070379e6f / (t * t) + 0.2226347e3f / t + 0.240390f
        }
        val y = if (t < 2222f) {
            -1.1063814f * x * x * x - 1.34811020f * x * x + 2.18555832f * x - 0.20219683f
        } else if (t < 4000f) {
            -0.9549476f * x * x * x - 1.37418593f * x * x + 2.09137015f * x - 0.16748867f
        } else {
            3.0817580f * x * x * x - 5.87338670f * x * x + 3.75112997f * x - 0.37001483f
        }
        return floatArrayOf(x, y)
    }

    /** Correlated colour temperature from xy chromaticity (McCamy), clamped to 2000..10000 K. */
    internal fun cctFromXy(x: Float, y: Float): Int {
        if (y <= 1e-4f) return 5500
        val n = (x - 0.3320f) / (0.1858f - y)
        val cct = 449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f
        if (cct.isNaN() || cct.isInfinite()) return 5500
        return cct.coerceIn(2000f, 10000f).toInt()
    }

    /**
     * Scene illuminant CCT from a RAW neutral point. `xyzToCam` is the DNG/Camera2 ColorMatrix1
     * (XYZ -> camera native); its inverse maps the as-shot neutral into scene XYZ. This is the
     * physical light the film saw before AWB neutralised it. 5500 K if unavailable.
     */
    fun sceneCctFromNeutral(xyzToCam: FloatArray?, asShotNeutral: FloatArray?): Int {
        if (xyzToCam == null || xyzToCam.size != 9 || asShotNeutral == null || asShotNeutral.size < 3) return 5500
        val camToXyz = invert3x3(xyzToCam) ?: return 5500
        val scene = multiplyMatVec(camToXyz, asShotNeutral)
        val sum = scene[0] + scene[1] + scene[2]
        if (sum <= 0f || scene.any { it.isNaN() || it.isInfinite() }) return 5500
        return cctFromXy(scene[0] / sum, scene[1] / sum)
    }

    /**
     * Scene CCT from Camera2 `COLOR_CORRECTION_GAINS` (R, G, B). AWB multiplies the raw sensor
     * channels by these gains to neutralise the illuminant, so the light that reached the sensor
     * has relative RGB proportional to (1/r, 1/g, 1/b). Converted through linear sRGB -> XYZ (D65)
     * and McCamy's estimator. Returns 5500 K for invalid or neutral gains.
     */
    fun sceneCctFromAwbGains(rGain: Float, gGain: Float, bGain: Float): Int {
        if (rGain <= 1e-4f || gGain <= 1e-4f || bGain <= 1e-4f) return 5500
        if (rGain.isNaN() || gGain.isNaN() || bGain.isNaN()) return 5500
        // Linear sRGB (D65) -> XYZ (D65): inverse of XYZ_D65_TO_LINEAR_SRGB.
        val rInv = 1f / rGain
        val gInv = 1f / gGain
        val bInv = 1f / bGain
        val x = 0.4124564f * rInv + 0.3575761f * gInv + 0.1804375f * bInv
        val y = 0.2126729f * rInv + 0.7151522f * gInv + 0.0721750f * bInv
        val z = 0.0193339f * rInv + 0.1191920f * gInv + 0.9503041f * bInv
        val sum = x + y + z
        if (sum <= 0f || x.isNaN() || y.isNaN() || z.isNaN()) return 5500
        return cctFromXy(x / sum, y / sum)
    }

    /**
     * Linear sRGB (D65-referenced) radiance of a Planckian radiator at [cct]. This is the
     * radiometric RGB used to compare scene light with a film stock's balance illuminant.
     */
    internal fun planckianLinearRgb(cct: Float): FloatArray {
        val xy = planckianXy(cct)
        val xyz = floatArrayOf(xy[0] / xy[1], 1f, (1f - xy[0] - xy[1]) / xy[1])
        return multiplyMatVec(XYZ_D65_TO_LINEAR_SRGB, xyz)
    }

    /**
     * Channel gains of "film balance vs scene light", applied to linear RGB before the H&D curve.
     * Datasheet anchors: Portra 400 ISO 400 daylight -> ISO 100 with 80A at 3200 K; Vision3 500T
     * EI 500 tungsten -> EI 320 in daylight with an 85 filter. [scannerWb] is the fraction of the
     * cast removed by the lab scanner (0 = film's own balance, 1 = lab auto-white-balance).
     *
     * Planckian xy -> XYZ is D65-referenced, so it is converted to linear sRGB with the D65
     * matrix (the D50-adapted matrix would add a spurious warm cast to the scene: 5500 K came out
     * red-deficient and 6500 K blue-deficient).
     */
    fun filmBalanceGains(sceneCct: Int, filmCct: Int, scannerWb: Float = 0.65f): FloatArray {
        val scene = planckianLinearRgb(sceneCct.toFloat())
        val film = planckianLinearRgb(filmCct.toFloat())
        val strength = (1f - scannerWb.coerceIn(0f, 1f))
        fun gain(index: Int): Float {
            val s = scene[index] / maxOf(scene[1], 1e-3f)
            val f = film[index] / maxOf(film[1], 1e-3f)
            val raw = (s / maxOf(f, 1e-3f)).coerceIn(0.15f, 4f)
            return (1f + (raw - 1f) * strength).coerceIn(0.2f, 3f)
        }
        return floatArrayOf(gain(0), 1f, gain(2))
    }

    fun wbGainsFromNeutral(asShotNeutral: FloatArray?): FloatArray {
        if (asShotNeutral == null || asShotNeutral.size < 3) return floatArrayOf(1.8f, 1.0f, 1.6f)
        val r = asShotNeutral[0].coerceAtLeast(1e-4f)
        val g = asShotNeutral[1].coerceAtLeast(1e-4f)
        val b = asShotNeutral[2].coerceAtLeast(1e-4f)
        return floatArrayOf(g / r, 1.0f, g / b)
    }

    private fun multiplyMatVec(m: FloatArray, v: FloatArray): FloatArray = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    internal fun multiply3x3(a: FloatArray, b: FloatArray): FloatArray {
        val c = FloatArray(9)
        for (r in 0 until 3) {
            for (col in 0 until 3) {
                c[r * 3 + col] =
                    a[r * 3 + 0] * b[0 * 3 + col] +
                    a[r * 3 + 1] * b[1 * 3 + col] +
                    a[r * 3 + 2] * b[2 * 3 + col]
            }
        }
        return c
    }

    internal fun invert3x3(m: FloatArray): FloatArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]

        val c00 = e * i - f * h
        val c01 = -(d * i - f * g)
        val c02 = d * h - e * g
        val c10 = -(b * i - c * h)
        val c11 = a * i - c * g
        val c12 = -(a * h - b * g)
        val c20 = b * f - c * e
        val c21 = -(a * f - c * d)
        val c22 = a * e - b * d

        val det = a * c00 + b * c01 + c * c02
        if (abs(det) < 1e-6f) return null
        val invDet = 1.0f / det
        return floatArrayOf(
            c00 * invDet, c10 * invDet, c20 * invDet,
            c01 * invDet, c11 * invDet, c21 * invDet,
            c02 * invDet, c12 * invDet, c22 * invDet
        )
    }
}
