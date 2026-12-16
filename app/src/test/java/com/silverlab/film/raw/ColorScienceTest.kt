package com.silverlab.film.raw

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ColorScienceTest {

    private val identity = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f
    )

    private val xyzD50ToLinearSrgb = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f
    )

    private fun apply(m: FloatArray, v: FloatArray): FloatArray = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    @Test
    fun camToXyzIdentityWithD50IlluminantEqualsD50ToSrgbMatrix() {
        val m = ColorScience.cameraToLinearSrgbFromCamToXyz(identity, ColorScience.ILLUMINANT_D50)
        assertArrayEquals(xyzD50ToLinearSrgb, m, 1e-5f)
    }

    @Test
    fun d50WhiteMapsToNeutralLinearSrgb() {
        val m = ColorScience.cameraToLinearSrgbFromCamToXyz(identity, ColorScience.ILLUMINANT_D50)
        val rgb = apply(m, floatArrayOf(0.96422f, 1.0f, 0.82521f))
        assertEquals(1f, rgb[0], 2e-3f)
        assertEquals(1f, rgb[1], 2e-3f)
        assertEquals(1f, rgb[2], 2e-3f)
    }

    @Test
    fun d65CamToXyzIsBradfordAdaptedToD50BeforeSrgb() {
        val m = ColorScience.cameraToLinearSrgbFromCamToXyz(identity, ColorScience.ILLUMINANT_D65)
        // D65 white through an identity cam->XYZ is D65 XYZ; adapted to D50 it must be neutral sRGB white.
        val rgb = apply(m, floatArrayOf(0.95047f, 1.0f, 1.08883f))
        assertEquals(1f, rgb[0], 1e-2f)
        assertEquals(1f, rgb[1], 1e-2f)
        assertEquals(1f, rgb[2], 1e-2f)
        // And D65 differs from the raw D50 matrix (adaptation actually happened)
        assertTrue(abs(m[0] - xyzD50ToLinearSrgb[0]) > 0.01f)
    }

    @Test
    fun dngColorMatrixIsInvertedBeforeUse() {
        // A plausible XYZ->camera matrix (not identity), its inverse as cam->XYZ
        val xyzToCam = floatArrayOf(
            0.60f, 0.30f, 0.10f,
            0.20f, 0.65f, 0.15f,
            0.05f, 0.20f, 0.75f
        )
        val camToXyz = ColorScience.invert3x3(xyzToCam)!!
        val fromDng = ColorScience.computeCameraToLinearSrgb(xyzToCam, ColorScience.ILLUMINANT_D50)
        val fromCam2 = ColorScience.cameraToLinearSrgbFromCamToXyz(camToXyz, ColorScience.ILLUMINANT_D50)
        assertArrayEquals(fromCam2, fromDng, 1e-5f)
    }

    @Test
    fun rowsAreNotNormalisedToUnitSum() {
        // B-15: row normalisation used to hide calibration errors; a scaled transform must stay scaled.
        val half = floatArrayOf(
            0.5f, 0f, 0f,
            0f, 0.5f, 0f,
            0f, 0f, 0.5f
        )
        val m = ColorScience.cameraToLinearSrgbFromCamToXyz(half, ColorScience.ILLUMINANT_D50)
        assertArrayEquals(xyzD50ToLinearSrgb.map { it * 0.5f }.toFloatArray(), m, 1e-5f)
        val row0Sum = m[0] + m[1] + m[2]
        assertEquals(0.5f * (3.1338561f - 1.6168667f - 0.4906146f), row0Sum, 1e-4f)
        assertTrue(abs(row0Sum - 1f) > 0.4f)
    }

    @Test
    fun unknownIlluminantSkipsAdaptation() {
        val adapted = ColorScience.adaptXyzToD50(identity, 99)
        assertArrayEquals(identity, adapted, 0f)
    }

    @Test
    fun invalidMatricesFallBackToDefault() {
        assertArrayEquals(ColorScience.DEFAULT_CAMERA_TO_SRGB, ColorScience.computeCameraToLinearSrgb(null), 0f)
        assertArrayEquals(ColorScience.DEFAULT_CAMERA_TO_SRGB, ColorScience.computeCameraToLinearSrgb(floatArrayOf(1f, 2f, 3f)), 0f)
        assertArrayEquals(
            ColorScience.DEFAULT_CAMERA_TO_SRGB,
            ColorScience.computeCameraToLinearSrgb(FloatArray(9), ColorScience.ILLUMINANT_D50),
            0f
        )
        assertArrayEquals(ColorScience.DEFAULT_CAMERA_TO_SRGB, ColorScience.cameraToLinearSrgbFromCamToXyz(null), 0f)
    }

    @Test
    fun invert3x3RoundTrips() {
        val a = floatArrayOf(
            0.8f, -0.2f, 0.1f,
            0.1f, 0.9f, -0.05f,
            -0.1f, 0.15f, 1.1f
        )
        val inv = ColorScience.invert3x3(a)!!
        val prod = ColorScience.multiply3x3(a, inv)
        assertArrayEquals(identity, prod, 1e-4f)
        assertEquals(null, ColorScience.invert3x3(FloatArray(9)))
    }

    @Test
    fun whiteBalanceGainsFromAsShotNeutral() {
        val gains = ColorScience.wbGainsFromNeutral(floatArrayOf(0.5f, 1.0f, 0.25f))
        assertArrayEquals(floatArrayOf(2f, 1f, 4f), gains, 1e-5f)
        assertArrayEquals(floatArrayOf(1.8f, 1.0f, 1.6f), ColorScience.wbGainsFromNeutral(null), 0f)
        assertArrayEquals(floatArrayOf(1.8f, 1.0f, 1.6f), ColorScience.wbGainsFromNeutral(floatArrayOf(1f, 1f)), 0f)
    }

    // Real matrices reported by the OnePlus PJZ110 HAL (4096x3072 10-bit Bayer stream).
    // SENSOR_COLOR_TRANSFORM1 == the ColorMatrix1 that DngCreator writes into the DNG archive.
    private val deviceColorMatrix1 = floatArrayOf(
        0.8633f, -0.3014f, -0.1058f,
        -0.5088f, 1.3245f, 0.1460f,
        -0.1426f, 0.2556f, 0.5118f
    )
    private val deviceForwardMatrix1 = floatArrayOf(
        0.4375f, 0.3828125f, 0.140625f,
        0.21875f, 0.71875f, 0.0625f,
        0.015625f, 0.09375f, 0.7109375f
    )
    private val deviceAsShotNeutral = floatArrayOf(0.455078125f, 1.0f, 0.55859375f)

    @Test
    fun forwardMatrixMapsWhiteBalancedNeutralToNeutralSrgb() {
        val m = ColorScience.computeCameraToLinearSrgbFromForwardMatrix(deviceForwardMatrix1)
        val white = apply(m, floatArrayOf(1f, 1f, 1f))
        assertEquals(1f, white[0], 0.02f)
        assertEquals(1f, white[1], 0.02f)
        assertEquals(1f, white[2], 0.02f)
        // This HAL's forward matrix is close to the sRGB primaries: near-identity cam_wb -> sRGB
        assertEquals(1f, m[0], 0.03f)
        assertEquals(1f, m[4], 0.03f)
        assertEquals(1f, m[8], 0.03f)
        assertTrue(abs(m[1]) < 0.03f && abs(m[2]) < 0.03f && abs(m[3]) < 0.03f && abs(m[6]) < 0.03f)
        assertArrayEquals(ColorScience.DEFAULT_CAMERA_TO_SRGB, ColorScience.computeCameraToLinearSrgbFromForwardMatrix(null), 0f)
        assertArrayEquals(ColorScience.DEFAULT_CAMERA_TO_SRGB, ColorScience.computeCameraToLinearSrgbFromForwardMatrix(floatArrayOf(1f, 2f)), 0f)
    }

    @Test
    fun deviceColorTransformIsXyzToCameraAndTintsWhenUsedWithoutInversion() {
        // Regression for the on-device red/green cast: SENSOR_COLOR_TRANSFORM1 is XYZ -> camera
        // (same convention as DNG ColorMatrix1). Using it as camera -> XYZ crushes red and
        // boosts green for a white-balanced neutral.
        val wrong = ColorScience.cameraToLinearSrgbFromCamToXyz(deviceColorMatrix1, ColorScience.ILLUMINANT_D65)
        val wrongNeutral = apply(wrong, floatArrayOf(1f, 1f, 1f))
        assertTrue("uninverted matrix should crush red", wrongNeutral[0] < 0.1f)
        assertTrue("uninverted matrix should boost green", wrongNeutral[1] > 1.0f)
        // Correct orientation (inverted + neutral scaling): neutral stays roughly grey.
        val right = ColorScience.computeCameraToLinearSrgb(deviceColorMatrix1, ColorScience.ILLUMINANT_D65, deviceAsShotNeutral)
        val neutral = apply(right, floatArrayOf(1f, 1f, 1f))
        assertEquals(1f, neutral[1], 0.1f)
        assertEquals(1f, neutral[0], 0.25f)
        assertEquals(1f, neutral[2], 0.3f)
        for (c in neutral) assertTrue(c > 0.6f)
    }

    @Test
    fun planckianXyAndCctEstimatorRoundTrip() {
        val daylight = ColorScience.planckianXy(5500f)
        assertEquals(0.3301f, daylight[0], 0.002f)
        assertEquals(0.3391f, daylight[1], 0.002f)

        val tungsten = ColorScience.planckianXy(2856f)
        assertTrue("tungsten should be redder than daylight", tungsten[0] > daylight[0])
        assertTrue("tungsten should have higher y on the Planckian locus", tungsten[1] > daylight[1])

        val recovered = ColorScience.cctFromXy(daylight[0], daylight[1])
        assertTrue("recovered CCT=$recovered", abs(recovered - 5600) < 150)
        assertEquals(5500, ColorScience.cctFromXy(0f, 0f))
    }

    @Test
    fun sceneCctComesFromNeutralPointThroughInverseColorMatrix() {
        // Identity XYZ->camera matrix: the D65 white point itself is the as-shot neutral.
        val d65Neutral = floatArrayOf(0.95047f, 1f, 1.08883f)
        val cct = ColorScience.sceneCctFromNeutral(identity, d65Neutral)
        assertTrue("D65 neutral estimated as $cct K", abs(cct - 6504) < 80)
        assertEquals(5500, ColorScience.sceneCctFromNeutral(null, d65Neutral))
        assertEquals(5500, ColorScience.sceneCctFromNeutral(identity, null))
    }

    @Test
    fun sceneCctFromAwbGainsEstimatesWarmAndCoolIlluminants() {
        // D65-referenced linear sRGB: equal gains give the D65 white point (~6500 K).
        val neutral = ColorScience.sceneCctFromAwbGains(1f, 1f, 1f)
        assertTrue("neutral gains -> $neutral K", abs(neutral - 6504) < 100)
        assertEquals(5500, ColorScience.sceneCctFromAwbGains(0f, 1f, 1f))
        assertEquals(5500, ColorScience.sceneCctFromAwbGains(Float.NaN, 1f, 1f))
        // Warm tungsten scene: AWB boosts blue (b > r), so the inverse light is red-heavy -> low CCT.
        val warm = ColorScience.sceneCctFromAwbGains(1.2f, 1f, 2.4f)
        // Cool daylight/blue scene: AWB boosts red (r > b), inverse light is blue-heavy -> high CCT.
        val cool = ColorScience.sceneCctFromAwbGains(2.2f, 1f, 1.3f)
        assertTrue("warm scene CCT $warm should be < neutral $neutral", warm < neutral - 500)
        assertTrue("cool scene CCT $cool should be > neutral $neutral", cool > neutral + 500)
    }

    @Test
    fun filmBalanceGainsFollowDatasheetTungstenAndDaylightAnchors() {
        val neutral = ColorScience.filmBalanceGains(5500, 5500)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), neutral, 1e-5f)

        // F-02: Planckian xy is D65-referenced, converted with the D65 -> linear sRGB matrix
        // (the old D50-adapted matrix tinted 5500 K red-deficient and 6500 K blue-deficient).
        // Exact anchors computed from XYZ_D65_TO_LINEAR_SRGB.
        val tungstenStockInDaylight = ColorScience.filmBalanceGains(5500, 3200, 0.65f)
        assertArrayEquals(
            "5500 K scene vs 3200 K tungsten stock, scannerWb=0.65",
            floatArrayOf(0.8603f, 1f, 1.4932f),
            tungstenStockInDaylight,
            3e-3f
        )
        assertTrue("red gain ${tungstenStockInDaylight[0]}", tungstenStockInDaylight[0] < 0.9f)
        assertTrue("blue gain ${tungstenStockInDaylight[2]}", tungstenStockInDaylight[2] > 1.4f)

        val daylightStockInTungsten = ColorScience.filmBalanceGains(3200, 5500, 0.65f)
        assertArrayEquals(
            "3200 K scene vs 5500 K daylight stock, scannerWb=0.65",
            floatArrayOf(1.2324f, 1f, 0.7953f),
            daylightStockInTungsten,
            3e-3f
        )
        assertTrue("red gain ${daylightStockInTungsten[0]}", daylightStockInTungsten[0] > 1.2f)
        assertTrue("blue gain ${daylightStockInTungsten[2]}", daylightStockInTungsten[2] < 0.85f)

        val noLabCorrection = ColorScience.filmBalanceGains(5500, 3200, 0f)
        assertArrayEquals(
            "no lab WB correction",
            floatArrayOf(0.6010f, 1f, 2.4092f),
            noLabCorrection,
            5e-3f
        )
        assertTrue(noLabCorrection[0] < tungstenStockInDaylight[0])
        assertTrue(noLabCorrection[2] > tungstenStockInDaylight[2])
        // 5500 K vs 5500 K is neutral at any scanner WB; 6500 K is slightly cooler than 5500 K.
        assertArrayEquals(floatArrayOf(0.9114f, 1f, 1.1616f), ColorScience.filmBalanceGains(6500, 5500, 0f), 5e-3f)
        assertArrayEquals(
            floatArrayOf(1f, 1f, 1f),
            ColorScience.filmBalanceGains(5500, 3200, 1f),
            1e-5f
        )
    }

    @Test
    fun colorMatrixFallbackScalesByAsShotNeutralForWhiteBalancedInput() {
        // Identity XYZ->camera matrix under D65 with the D65 white point as as-shot neutral: the
        // white-balanced neutral (1,1,1) must come out as neutral sRGB (diag(neutral) applied).
        val n65 = floatArrayOf(0.95047f, 1.0f, 1.08883f)
        val m = ColorScience.computeCameraToLinearSrgb(identity, ColorScience.ILLUMINANT_D65, n65)
        val neutral = apply(m, floatArrayOf(1f, 1f, 1f))
        assertEquals(1f, neutral[0], 2e-3f)
        assertEquals(1f, neutral[1], 2e-3f)
        assertEquals(1f, neutral[2], 2e-3f)
        // Without the neutral scaling the same input has a visible cast
        val unscaled = apply(ColorScience.computeCameraToLinearSrgb(identity, ColorScience.ILLUMINANT_D65), floatArrayOf(1f, 1f, 1f))
        assertTrue(abs(unscaled[0] - 1f) > 0.15f)
    }

    @Test
    fun dualIlluminantInterpolatesByInverseCctBetweenStdAAndD65() {
        val mD65 = floatArrayOf(
            0.8633f, -0.3014f, -0.1058f,
            -0.5088f, 1.3245f, 0.1460f,
            -0.1426f, 0.2556f, 0.5118f
        )
        val mStdA = floatArrayOf(
            1.4337f, -0.7623f, -0.2787f,
            -0.6880f, 1.7464f, 0.0267f,
            -0.1006f, 0.2025f, 0.7660f
        )
        val atD65 = ColorScience.interpolateMatrixByCct(mD65, ColorScience.ILLUMINANT_D65, mStdA, ColorScience.ILLUMINANT_STD_A, 6504)
        val atStdA = ColorScience.interpolateMatrixByCct(mD65, ColorScience.ILLUMINANT_D65, mStdA, ColorScience.ILLUMINANT_STD_A, 2856)
        val atMid = ColorScience.interpolateMatrixByCct(mD65, ColorScience.ILLUMINANT_D65, mStdA, ColorScience.ILLUMINANT_STD_A, 4000)
        assertArrayEquals(mD65, atD65, 1e-4f)
        assertArrayEquals(mStdA, atStdA, 1e-4f)
        assertTrue("mid-CCT matrix must lie strictly between D65 and StdA", atMid[0] > mD65[0] + 0.1f && atMid[0] < mStdA[0] - 0.1f)

        val (mat, cct) = ColorScience.computeDualIlluminantCameraToLinearSrgb(
            cm1 = mD65, ill1 = ColorScience.ILLUMINANT_D65,
            cm2 = mStdA, ill2 = ColorScience.ILLUMINANT_STD_A,
            asShotNeutral = deviceAsShotNeutral
        )
        assertTrue("estimated CCT=$cct", cct in 2500..9000)
        val neutral = apply(mat, floatArrayOf(1f, 1f, 1f))
        assertEquals(neutral[1], neutral[0], 0.015f)
        assertEquals(neutral[1], neutral[2], 0.015f)
    }
}
