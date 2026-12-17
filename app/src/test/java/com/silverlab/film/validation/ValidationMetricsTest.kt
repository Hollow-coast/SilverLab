package com.silverlab.film.validation

import com.silverlab.film.engine.FilmShaders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

class ValidationMetricsTest {

    // ------------------------------------------------------------------ CIEDE2000 / Lab

    @Test
    fun ciede2000MatchesSharmaReferencePairs() {
        // Sharma, Wu & Dalal (2005) test data, kL = kC = kH = 1.
        val pairs = listOf(
            Triple(doubleArrayOf(50.0, 2.6772, -79.7751), doubleArrayOf(50.0, 0.0, -82.7485), 2.0425),
            Triple(doubleArrayOf(50.0, 3.1571, -77.2803), doubleArrayOf(50.0, 0.0, -82.7485), 2.8615),
            Triple(doubleArrayOf(50.0, 2.8361, -74.0200), doubleArrayOf(50.0, 0.0, -82.7485), 3.4412),
            Triple(doubleArrayOf(50.0, -1.3802, -84.2814), doubleArrayOf(50.0, 0.0, -82.7485), 1.0000),
            Triple(doubleArrayOf(50.0, 0.0, 0.0), doubleArrayOf(50.0, -1.0, 2.0), 2.3669),
            Triple(doubleArrayOf(50.0, 2.5, 0.0), doubleArrayOf(50.0, 0.0, -2.5), 4.3065),
            Triple(doubleArrayOf(50.0, 2.5, 0.0), doubleArrayOf(73.0, 25.0, -18.0), 27.1492),
            Triple(doubleArrayOf(60.2574, -34.0099, 36.2677), doubleArrayOf(60.4626, -34.1751, 39.4387), 1.2644),
            Triple(doubleArrayOf(63.0109, -31.0961, -5.8663), doubleArrayOf(62.8187, -29.7946, -4.0864), 1.2630),
            Triple(doubleArrayOf(2.0776, 0.0795, -1.1350), doubleArrayOf(0.9033, -0.0636, -0.5514), 0.9082)
        )
        for ((a, b, expected) in pairs) {
            val got = ColorMetrics.deltaE2000(LabColor(a[0], a[1], a[2]), LabColor(b[0], b[1], b[2]))
            assertEquals("ΔE2000 mismatch for ${a.toList()} vs ${b.toList()}", expected, got, 1e-4)
        }
        assertEquals(0.0, ColorMetrics.deltaE2000(LabColor(50.0, 10.0, -20.0), LabColor(50.0, 10.0, -20.0)), 1e-12)
    }

    @Test
    fun srgbToLabMatchesKnownValues() {
        val white = ColorMetrics.srgbToLab(floatArrayOf(1f, 1f, 1f))
        assertEquals(100.0, white.l, 1e-3)
        assertEquals(0.0, white.a, 1e-3)
        assertEquals(0.0, white.b, 1e-3)
        val black = ColorMetrics.srgbToLab(floatArrayOf(0f, 0f, 0f))
        assertEquals(0.0, black.l, 1e-9)
        val mid = ColorMetrics.srgbToLab(floatArrayOf(0.5f, 0.5f, 0.5f))
        assertEquals(53.389, mid.l, 0.01)
        assertEquals(0.0, mid.a, 1e-4)
        assertEquals(0.0, mid.b, 1e-4)
        val red = ColorMetrics.srgbToLab(floatArrayOf(1f, 0f, 0f))
        assertEquals(53.2408, red.l, 0.01)
        assertEquals(80.0925, red.a, 0.01)
        assertEquals(67.2032, red.b, 0.01)
        assertEquals(0.214041, ColorMetrics.srgbToLinear(0.5), 1e-5)
        val summary = ColorMetrics.summarize(doubleArrayOf(3.0, 1.0, 2.0))
        assertEquals(2.0, summary.mean, 1e-12)
        assertEquals(2.0, summary.median, 1e-12)
        assertEquals(1.0, summary.min, 1e-12)
        assertEquals(3.0, summary.max, 1e-12)
    }

    // ------------------------------------------------------------------ density metrics

    @Test
    fun densityMetricsComputeErrorGranularityGammaAndRange() {
        val ref = doubleArrayOf(0.1, 0.2, 0.3)
        val act = doubleArrayOf(0.15, 0.2, 0.36)
        val err = DensityMetrics.error(ref, act)
        assertEquals(3, err.n)
        assertEquals(0.11 / 3.0, err.mae, 1e-12)
        assertEquals(0.11 / 3.0, err.bias, 1e-12)
        assertEquals(0.06, err.maxAbs, 1e-12)
        assertEquals(sqrt((0.0025 + 0.0 + 0.0036) / 3.0), err.rmse, 1e-12)
        assertEquals(0.0, DensityMetrics.rmsGranularity(doubleArrayOf(0.42, 0.42, 0.42)), 1e-12)
        // ±0.001 D fluctuation -> RMS granularity 1.0 (×1000)
        assertEquals(1.0, DensityMetrics.rmsGranularity(doubleArrayOf(0.001, -0.001, 0.001, -0.001)), 1e-9)
        assertEquals(20.0, DensityMetrics.rmsGranularity(DoubleArray(10_000) { if (it % 2 == 0) 0.02 else -0.02 }), 1e-6)
        val x = DoubleArray(21) { -1.0 + 0.1 * it }
        val d = DoubleArray(21) { 2.0 * x[it] + 1.0 }
        assertEquals(2.0, DensityMetrics.gamma(x, d), 1e-12)
        assertEquals(3.0, DensityMetrics.contrastGamma(x, DoubleArray(21) { -3.0 * x[it] + 4.0 }), 1e-12)
        val range = DensityMetrics.range(doubleArrayOf(0.12, 1.9, -0.3))
        assertEquals(-0.3, range.dMin, 1e-12)
        assertEquals(1.9, range.dMax, 1e-12)
        assertEquals(2.2, range.range, 1e-12)
        assertNull(DensityMetrics.exposureLatitude(x, DoubleArray(21) { 0.14 }))
        assertEquals(0.625, DensityMetrics.exposureLatitude(x, DoubleArray(21) { 0.14 + 0.4 * (it * 0.5) })!!, 1e-9)
    }

    // ------------------------------------------------------------------ FFT / NPS / ACF

    @Test
    fun fftRoundTripAndImpulseSpectrum() {
        val n = 16
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        re[0] = 1.0
        FourierMetrics.fft(re, im)
        for (i in 0 until n) {
            assertEquals(1.0, re[i], 1e-12)
            assertEquals(0.0, im[i], 1e-12)
        }
        val original = DoubleArray(n) { kotlin.math.sin(it * 0.7) + 0.3 * it }
        val a = original.copyOf()
        val b = DoubleArray(n)
        FourierMetrics.fft(a, b)
        FourierMetrics.fft(a, b, inverse = true)
        for (i in 0 until n) assertEquals(original[i], a[i], 1e-10)
        assertTrue(runCatching { FourierMetrics.fft(DoubleArray(12), DoubleArray(12)) }.isFailure)
    }

    @Test
    fun whiteNoiseNpsAcfAndCorrelatedFieldMetrics() {
        val size = 64
        val pitch = 0.01
        val rng = SplitMix64(1234L)
        val values = DoubleArray(size * size) { 0.02 * DensityPatch.gaussian(rng) }
        val patch = DensityPatch(size, size, values)
        val rms = DensityMetrics.rmsGranularity(values)
        // deterministic Gaussian samples, population variance ~1 -> 20 ± 2 for 4096 samples
        assertTrue("rms=$rms", abs(rms - 20.0) < 2.0)
        val nps = FourierMetrics.radialNps(patch, pitch, 1.0, 40)
        assertEquals(40, nps.values.size)
        val analytic = 0.02 * 0.02 * pitch * pitch
        val occupied = nps.values.indices.filter { nps.counts[it] >= 8 }
        assertTrue(occupied.isNotEmpty())
        val mean = occupied.map { nps.values[it] }.average()
        assertTrue("NPS level $mean vs analytic $analytic", abs(mean / analytic - 1.0) < 0.5)
        assertEquals(0.0, FourierMetrics.npsRmse(nps, nps), 1e-18)

        val acf = FourierMetrics.acfAtLags(patch, 8)
        assertEquals(1.0, acf[0], 0.0)
        assertTrue("ACF(1) for white noise=${acf[1]}", abs(acf[1]) < 0.1)
        assertEquals(0.0, FourierMetrics.acfCorrelationLengthPx(acf), 0.0)

        // Smooth field: constant + linear ramp -> ACF decays linearly, corr length ~0.632.
        val ramp = DensityPatch(16, 16, DoubleArray(256) { (it % 16).toDouble() })
        val rampAcf = FourierMetrics.acfAtLags(ramp, 8)
        assertEquals(1.0, rampAcf[0], 0.0)
        assertTrue(rampAcf[1] > 0.7 && rampAcf[1] < 1.0)
        assertTrue(FourierMetrics.acfCorrelationLengthPx(rampAcf) > 0.5)
        val corrRmse = FourierMetrics.acfRmse(rampAcf, rampAcf)
        assertEquals(0.0, corrRmse, 1e-15)
        assertTrue(FourierMetrics.acfRmse(rampAcf, acf) > 0.0)
        val constant = DensityPatch(8, 8, DoubleArray(64) { 3.0 })
        assertEquals(1.0, FourierMetrics.acfAtLags(constant, 4)[0], 0.0)
        assertTrue(runCatching { DensityPatch(2, 2, DoubleArray(3)) }.isFailure)
    }

    // ------------------------------------------------------------------ MTF / PSF

    @Test
    fun gaussianLsfMtfMatchesAnalyticPrediction() {
        val sigmaPx = 1.2
        val pitch = 0.01
        val lsf = DoubleArray(33) { idx ->
            val x = (idx - 16).toDouble()
            exp(-(x * x) / (2.0 * sigmaPx * sigmaPx))
        }
        val curve = FourierMetrics.mtfFromLsf(lsf, pitch)
        assertEquals(1.0, curve.mtf[0], 1e-9)
        for (i in 1 until curve.mtf.size) assertTrue(curve.mtf[i] <= 1.0 + 1e-9)
        val f50 = FourierMetrics.mtf50(curve)!!
        val f10 = FourierMetrics.mtf10(curve)!!
        val analytic50 = sqrt(ln(2.0) / (2.0 * Math.PI * Math.PI)) / sigmaPx / pitch
        val analytic10 = sqrt(ln(10.0) / (2.0 * Math.PI * Math.PI)) / sigmaPx / pitch
        assertTrue("f50=$f50 analytic=$analytic50", abs(f50 - analytic50) / analytic50 < 0.02)
        assertTrue("f10=$f10 analytic=$analytic10", abs(f10 - analytic10) / analytic10 < 0.03)
        assertTrue(f10 > f50)
        // Edge ESF of a Gaussian LSF: Erf-like step, MTF close to LSF version.
        val esf = DoubleArray(64) { x ->
            val dx = (x - 31.5) / sigmaPx
            0.5 * (1.0 + kotlin.math.tanh(0.7978845608 * dx))
        }
        val edgeCurve = FourierMetrics.mtfFromEdge(esf, pitch)
        assertNotNull(FourierMetrics.mtf50(edgeCurve))
        assertEquals(12.5, FourierMetrics.mtfFrequencyAt(MtfCurve(doubleArrayOf(0.0, 10.0, 20.0), doubleArrayOf(1.0, 0.6, 0.2)), 0.5)!!, 1e-9)
        assertNull(FourierMetrics.mtfFrequencyAt(MtfCurve(doubleArrayOf(0.0, 10.0), doubleArrayOf(1.0, 0.9)), 0.5))
    }

    @Test
    fun mtfTableCrossingInterpolatesLogFrequency() {
        val freqs = doubleArrayOf(10.0, 20.0, 40.0, 80.0)
        val resp = doubleArrayOf(120.0, 80.0, 35.0, 12.0)
        val f50 = FourierMetrics.tableCrossing(freqs, resp, 50.0)!!
        // 50 is 60% of the way from 80 to 35 between 20 and 40 cyc/mm on a log axis
        val expected = 20.0 * (40.0 / 20.0).pow((80.0 - 50.0) / (80.0 - 35.0))
        assertEquals(expected, f50, 1e-9)
        assertEquals(20.0, FourierMetrics.tableCrossing(doubleArrayOf(10.0, 20.0, 40.0), doubleArrayOf(60.0, 50.0, 10.0), 50.0)!!, 1e-9)
        assertNull(FourierMetrics.tableCrossing(freqs, resp, 5.0))
    }

    @Test
    fun psfMetricsMatchGaussianAndHalationKernelExtraction() {
        val size = 65
        val sigma = 1.5
        val psf = FourierMetrics.gaussianPsf(size, sigma)
        val m = FourierMetrics.psfMetrics(psf, size, size, 0.01)
        assertEquals(1.0, m.sum, 1e-12)
        assertEquals(32, m.peakX)
        assertEquals(32, m.peakY)
        assertEquals(32.0, m.centroidX, 1e-9)
        assertEquals(32.0, m.centroidY, 1e-9)
        assertEquals(sigma, m.sigmaXPx, 1e-6)
        assertEquals(2.0 * sqrt(2.0 * ln(2.0)) * sigma, m.fwhmXPx, 0.02)
        assertEquals(sigma * sqrt(2.0 * ln(2.0)), m.ee50RadiusPx, 0.03)
        assertEquals(m.ee50RadiusPx * 0.01 * 1000.0, m.ee50RadiusUm, 1e-9)
        val ee = FourierMetrics.encircledEnergy(psf, size, size, 0.01, 3.0)
        assertTrue(ee > 0.0 && ee < 1.0)

        val kernel = FourierMetrics.halationKernelFromGlsl(FilmShaders.GAUSSIAN_BLUR_FRAG)
        assertEquals(9, kernel.size)
        for (i in 0..4) assertEquals(kernel[4 - i], kernel[4 + i], 0.0)
        assertEquals(1.0, kernel.sum(), 1e-6)
        assertTrue(kernel[4] > kernel[3] && kernel[3] > kernel[4 + 4])
        val psf2d = FourierMetrics.separablePsf(kernel)
        val hm = FourierMetrics.psfMetrics(psf2d, 9, 9, 0.01)
        assertEquals(1.0, hm.sum, 1e-9)
        assertEquals(4, hm.peakX)
        assertEquals(4, hm.peakY)
        assertTrue(hm.fwhmXPx > 1.0 && hm.ee50RadiusPx > 0.0)
        assertTrue(runCatching { FourierMetrics.halationKernelFromGlsl("void main() {}") }.isFailure)
    }

    // ------------------------------------------------------------------ GPU parity

    @Test
    fun gpuParityReportsMaxDiffAndPixelMatch() {
        val pixels = 512 * 512
        val rng = SplitMix64(99L)
        val a = FloatArray(pixels * 3) { (rng.nextDouble()).toFloat() }
        val same = GpuParity.compare(a, a.copyOf())
        assertTrue(same.pass)
        assertEquals(0.0, same.maxAbsDiff, 0.0)
        assertEquals(1.0, same.identicalPixelFraction, 0.0)

        val oneLsb = a.copyOf()
        oneLsb[0] = (a[0] + 1.0 / 255.0).toFloat()
        oneLsb[1] = (a[1] + 1.0 / 255.0).toFloat()
        oneLsb[2] = (a[2] + 1.0 / 255.0).toFloat()
        val r = GpuParity.compare(a, oneLsb)
        assertTrue(r.pass)
        assertTrue(r.maxAbsDiff <= GpuParity.MAX_DIFF_LIMIT + 1e-9)
        assertTrue(r.identicalPixelFraction > 0.99999)

        val twoLsb = a.copyOf()
        twoLsb[0] = (a[0] + 2.0 / 255.0).toFloat()
        val bad = GpuParity.compare(a, twoLsb)
        assertFalse(bad.pass)
        assertTrue(bad.maxAbsDiff > GpuParity.MAX_DIFF_LIMIT)

        // Many scattered 1-LSB differences violate the 99.999% identical-pixel requirement.
        val noisy = a.copyOf()
        for (p in 0 until 100) {
            noisy[p * 3] = (a[p * 3] + 1.0 / 255.0).toFloat()
        }
        val nr = GpuParity.compare(a, noisy)
        assertTrue(nr.passMaxDiff)
        assertFalse(nr.passPixelMatch)
        assertFalse(nr.pass)
        assertTrue(runCatching { GpuParity.compare(FloatArray(4), FloatArray(6)) }.isFailure)
        assertTrue(runCatching { GpuParity.compare(FloatArray(4), FloatArray(4)) }.isFailure)

        val r8 = GpuParity.compare8Bit(intArrayOf(0, 128, 255), intArrayOf(0, 128, 255))
        assertTrue(r8.pass)
    }

    // ------------------------------------------------------------------ synthetic scenes / JSON

    @Test
    fun controlScenesAreDeterministicAndWellFormed() {
        assertEquals(4, ControlScenes.spatialScenes().size) // slanted edge, point source, resolution target, microtexture noise
        assertEquals(24, ControlScenes.colorChecker24.size)
        assertEquals(24, ControlScenes.colorChecker24.map { it.name }.toSet().size)
        assertEquals(48, ControlScenes.it8Like().size)
        assertEquals(6, ControlScenes.skinTones().size)
        assertEquals(6, ControlScenes.foliage().size)
        assertEquals(6, ControlScenes.neonSigns().size)
        assertEquals(6, ControlScenes.mixedLighting().size)
        assertEquals(6, ControlScenes.nightScene().size)
        assertEquals(7, ControlScenes.colorScenes().size)
        assertEquals(9, ControlScenes.neutralGrayFields().size)
        assertTrue(ControlScenes.stepWedge().size >= 20)
        for (p in ControlScenes.colorChecker24) {
            assertTrue(p.name, p.srgb.all { it in 0f..1f })
            assertTrue(p.linearRgb().all { it in 0f..1f })
        }
        // White patch of ColorChecker is light neutral, black patch is dark neutral.
        val white = ControlScenes.colorChecker24[18].srgb
        assertTrue(white.all { it > 0.9f } && abs(white[0] - white[2]) < 0.02f)
        val black = ControlScenes.colorChecker24[23].srgb
        assertTrue(black.all { it < 0.3f })

        val edge = ControlScenes.slantedEdge()
        assertEquals(192 * 192 * 3, edge.linearRgb.size)
        assertTrue(edge.linearRgb.all { it.isFinite() && it >= 0f })
        assertTrue(ControlScenes.slantedEdge().linearRgb.contentEquals(edge.linearRgb))
        val point = ControlScenes.pointSource()
        assertEquals(65, point.width)
        assertTrue(point[32, 32][0] > 0.9f && point[0, 0][0] < 0.01f)
        val target = ControlScenes.resolutionTarget()
        assertEquals(192, target.width)
        val noiseA = ControlScenes.microtextureNoise()
        val noiseB = ControlScenes.microtextureNoise()
        assertTrue(noiseA.linearRgb.contentEquals(noiseB.linearRgb))
        assertTrue(noiseA.linearRgb.all { it in 0f..1f })
        assertTrue(noiseA.linearRgb.distinct().size > 100)
        assertEquals(500.0, ControlScenes.distance(3.0, 4.0, 0.0, 0.0) * 100.0, 1e-9)
    }

    @Test
    fun miniJsonRoundTripsReportStructures() {
        val value = linkedMapOf<String, Any?>(
            "version" to 1,
            "name" to "test \"quoted\"\nline",
            "pi" to 3.5,
            "flag" to true,
            "none" to null,
            "list" to listOf(1, 2.5, "x", linkedMapOf("k" to -0.25)),
            "empty" to emptyList<Any>()
        )
        val text = MiniJson.stringify(value)
        @Suppress("UNCHECKED_CAST")
        val parsed = MiniJson.parse(text) as Map<String, Any?>
        assertEquals(1.0, (parsed["version"] as Number).toDouble(), 0.0)
        assertEquals("test \"quoted\"\nline", parsed["name"])
        assertEquals(3.5, (parsed["pi"] as Number).toDouble(), 0.0)
        assertEquals(true, parsed["flag"])
        assertNull(parsed["none"])
        val list = parsed["list"] as List<*>
        assertEquals(4, list.size)
        assertEquals("x", list[2])
        assertEquals(-0.25, ((list[3] as Map<*, *>)["k"] as Number).toDouble(), 0.0)
        assertTrue((parsed["empty"] as List<*>).isEmpty())
        assertTrue(runCatching { MiniJson.parse("{\"a\": 1} trailing") }.isFailure)
        assertTrue(runCatching { MiniJson.stringify(Double.NaN) }.isFailure)
    }
}
