package com.silverlab.film.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SampledProfileTest {

    private fun assetsDir(rel: String): File {
        val direct = File("src/main/assets/$rel")
        if (direct.exists()) return direct
        return File("app/src/main/assets/$rel")
    }

    private fun decodeAsset(id: String): FilmProfileData {
        val bytes = File(assetsDir("filmprofiles"), "$id.slfp").readBytes()
        return FilmProfileCodec.decode(id, bytes)
    }

    @Test fun hermiteSlopesAreZeroAtEndpointsAndExtrema() {
        val xs = floatArrayOf(-2f, -1f, 0f, 1f, 2f)
        val ys = floatArrayOf(0.1f, 0.5f, 1.2f, 1.2f, 0.9f)
        val slopes = SampledCurve.slopesFor(xs, ys)
        assertEquals(0f, slopes[0], 1e-6f)
        assertEquals(0f, slopes[4], 1e-6f)
        // Knot 2 is a local maximum (d0 > 0, d1 = 0) -> zero tangent (no overshoot).
        assertEquals(0f, slopes[2], 1e-6f)
        // Interior monotone knots use the harmonic mean of neighbouring secants.
        // d0 = 0.4, d1 = 0.7, h0 = h1 = 1 -> w0 = w1 = 3 -> m = (6)/(3/0.4 + 3/0.7) = 2/(2.5+1.428571) = 0.50909
        assertEquals(0.5090909f, slopes[1], 1e-5f)
    }

    @Test fun hermiteIsC1AndClampedOutsideRange() {
        val curve = SampledCurve.fromSamples(
            floatArrayOf(0f, 1f, 2f),
            floatArrayOf(0f, 1f, 2f)
        )
        // Endpoints use clamped (zero) tangents, so the curve stays inside the node range and is
        // monotone without overshoot; at the interior knot the spline reproduces y = x exactly.
        assertEquals(1f, curve.densityAt(1f), 1e-5f)
        var prev = curve.densityAt(0f)
        for (x in 1..20) {
            val y = curve.densityAt(x * 0.1f)
            assertTrue("monotone at x=${x * 0.1f}", y >= prev - 1e-6f)
            prev = y
        }
        assertEquals(0f, curve.densityAt(-5f), 1e-6f)
        assertEquals(2f, curve.densityAt(9f), 1e-6f)
        // Continuity of the derivative across the interior knot (C1 Hermite).
        val left = (curve.densityAt(1f) - curve.densityAt(0.999f)) / 0.001f
        val right = (curve.densityAt(1.001f) - curve.densityAt(1f)) / 0.001f
        assertEquals(left, right, 2e-2f)
        assertEquals(1f, left, 0.05f)
    }

    @Test fun normalizedDensityAndInverseLookup() {
        val curve = SampledCurve.fromSamples(
            floatArrayOf(-2f, -1f, 0f, 1f, 2f),
            floatArrayOf(0.1f, 0.2f, 0.8f, 1.6f, 2.0f)
        )
        assertEquals(0f, curve.normalizedDensityAt(-2f), 1e-6f)
        assertEquals(1f, curve.normalizedDensityAt(2f), 1e-6f)
        for (x in listOf(-1.5f, -0.4f, 0.3f, 1.2f)) {
            val d = curve.densityAt(x)
            val back = curve.logExposureForDensity(d)
            assertEquals(x, back, 2e-3f)
        }
    }

    @Test fun fromSamplesRejectsInvalidInput() {
        try {
            SampledCurve.fromSamples(floatArrayOf(0f, 0f), floatArrayOf(0f, 1f))
            throw AssertionError("expected non-increasing x to be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            SampledCurve.fromSamples(floatArrayOf(0f), floatArrayOf(0f))
            throw AssertionError("expected single-point curve to be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun decodedFotufilmAssetsHaveExpectedShapeAndFlags() {
        val portra = decodeAsset("portra400")
        assertEquals("portra400", portra.id)
        assertEquals(3, portra.curves.size)
        assertEquals(490, portra.curves[0].sampleCount)
        assertFalse(portra.isMonochrome)
        assertFalse(portra.isReversal)
        assertEquals(9, portra.sensitivity!!.size)
        assertEquals(3, portra.dyeDensity!!.size)
        assertEquals(3, portra.halation!!.size)
        assertEquals(81, portra.minimumDensity!!.size)
        assertEquals(18, portra.grainProfile!!.size)
        assertEquals(6, portra.paperParams!!.size)
        assertNull(portra.paperCurve) // parametric in Fotufilm, not sampled
        assertTrue(portra.grainSizeMm!! > 0f)

        val ektachrome = decodeAsset("ektachromee100")
        assertTrue(ektachrome.isReversal)
        assertEquals(898, ektachrome.curves[0].sampleCount)

        for (monoId in listOf("trix400", "hp5plus400", "acros100")) {
            val mono = decodeAsset(monoId)
            assertTrue(monoId, mono.isMonochrome)
            assertEquals(963, mono.curves[0].sampleCount)
            // B&W Fotufilm profiles do not carry a minimumDensity array.
            assertNull(monoId, mono.minimumDensity)
        }

        for ((id, count) in listOf("gold200" to 490, "superia400" to 490, "cinestill800t" to 483, "vision500t" to 483)) {
            val p = decodeAsset(id)
            assertEquals(3, p.curves.size)
            for (c in 0..2) assertEquals("$id curve $c", count, p.curves[c].sampleCount)
            val curve = p.curves[0]
            assertEquals(0f, curve.normalizedDensityAt(curve.logExposure.first()), 1e-6f)
            assertEquals(1f, curve.normalizedDensityAt(curve.logExposure.last()), 1e-6f)
        }
    }

    @Test fun slfpEncodedLengthMatchesExpected() {
        val portraBytes = File(assetsDir("filmprofiles"), "portra400.slfp").readBytes()
        assertEquals(FilmProfileCodec.expectedLength(3, 490, 18, 6), portraBytes.size)
        val trixBytes = File(assetsDir("filmprofiles"), "trix400.slfp").readBytes()
        assertEquals(FilmProfileCodec.expectedLength(3, 963, 18, 6), trixBytes.size)
        val e100Bytes = File(assetsDir("filmprofiles"), "ektachromee100.slfp").readBytes()
        assertEquals(FilmProfileCodec.expectedLength(3, 898, 18, 6), e100Bytes.size)
    }

    @Test fun curveLutHas512SamplesPerRecordAndMatchesCurve() {
        val portra = decodeAsset("portra400")
        val lut = ProfileCurveLut.build(portra)
        assertEquals(ProfileCurveLut.WIDTH * ProfileCurveLut.ROWS * 4, lut.size)
        for (H in listOf(0.05f, 0.18f, 0.5f, 1.0f, 2.5f)) {
            for (c in 0..2) {
                val direct = portra.normalizedDensity(c, H)
                val viaLut = ProfileCurveLut.sample(lut, c, H)
                assertEquals("H=$H c=$c", direct, viaLut, 3e-3f)
            }
        }
        val white = ProfileCurveLut.white(lut)
        val directWhite = portra.whiteNormalizedDensity()
        for (c in 0..2) assertEquals(directWhite[c], white[c], 5e-3f)
    }

    @Test fun portra160MatchesKodakStatusM() {
        val p=decodeAsset("portra160")
        val bases=floatArrayOf(0.223f,0.637f,0.854f)
        val greys=floatArrayOf(0.848f,1.316f,1.645f)
        for (c in 0..2) {
            val curve=p.curveForChannel(c)
            assertEquals(bases[c],curve.densityMin,0.002f)
            assertEquals(greys[c],curve.densityAt(0f),0.002f)
            assertTrue(curve.densityAt(1.7f)>curve.densityAt(1f))
        }
        assertNull(p.sensitivity)
        assertNull(p.grainProfile)
    }

    @Test fun missingRepositoryFallsBackToAnalytic() {
        FilmProfileRepository.resetForTests()
        assertNull(FilmProfileRepository.profileFor(FilmStocks.KODAK_PORTRA_400))
        assertEquals("ANALYTIC", FilmProfileRepository.statusLabel(FilmStocks.KODAK_PORTRA_400))
        assertEquals("portra160", FilmStocks.KODAK_PORTRA_160.profileId)
        assertEquals("ANALYTIC", FilmProfileRepository.statusLabel(FilmStocks.KODAK_PORTRA_160))
        val packaged = assetsDir("filmprofiles").listFiles()!!.filter { it.extension == "slfp" }
        assertEquals(packaged.map { it.nameWithoutExtension }.toSet(), FilmProfileRepository.KNOWN_IDS.toSet())
        assertEquals(21, FilmStocks.ALL.count { it.profileId != null })
        for (id in FilmProfileRepository.KNOWN_IDS) {
            assertEquals(1, FilmStocks.ALL.count { it.profileId == id })
        }
    }

    @Test fun sll1DecodeUsesRawU16Mapping() {
        val dir = assetsDir("paperluts")
        val c2 = LutCubeCodec.decodeSll1(File(dir, "kodak_endura_premier_c2.sllut").readBytes())
        // Raw u16 payload mapped with outLo..outHi: C2 low corner is paper white, high corner print black.
        val first = c2.sample(c2.inLo[0], c2.inLo[1], c2.inLo[2])
        val last = c2.sample(c2.inHi[0], c2.inHi[1], c2.inHi[2])
        for (c in 0..2) {
            assertEquals(c2.rgba[c], first[c], 1e-5f)
            assertTrue("white[$c]=${first[c]}", first[c] > 0.7f)
            val lastBase = (c2.n * c2.n * c2.n - 1) * 4 + c
            assertEquals(c2.rgba[lastBase], last[c], 1e-5f)
            assertTrue("black[$c]=${last[c]}", last[c] < 0.2f)
            assertTrue(c2.rgba[c] in c2.outLo[c]..c2.outHi[c])
        }
        // Independent trilinear reference (same formula as tools/sflut_probe.py).
        val x = 0.6f * c2.inHi[0] + 0.4f * c2.inLo[0]
        val y = 0.3f * c2.inHi[1] + 0.7f * c2.inLo[1]
        val z = 0.5f * c2.inHi[2] + 0.5f * c2.inLo[2]
        val got = c2.sample(x, y, z)
        for (c in 0..2) assertEquals("channel $c", pythonRefSample(c2, x, y, z)[c], got[c], 2e-4f)
        // Fixed vectors produced independently by tools/sflut_probe.py sample_lut(..., codec="sll1").
        val goldenC2 = listOf(
            floatArrayOf(0.15f, 0.845120f, 0.849986f, 0.868572f),
            floatArrayOf(0.50f, 0.832888f, 0.849556f, 0.870947f),
            floatArrayOf(0.85f, 0.018575f, 0.045552f, 0.056621f)
        )
        for (row in goldenC2) {
            val f = row[0]
            val px = FloatArray(3) { c2.inLo[it] + (c2.inHi[it] - c2.inLo[it]) * f }
            val v = c2.sample(px[0], px[1], px[2])
            for (c in 0..2) assertEquals("C2 f=$f c=$c", row[1 + c], v[c], 4e-4f)
        }
        val c1 = LutCubeCodec.decodeSll1(File(dir, "kodak_endura_premier_c1.sllut").readBytes())
        val goldenC1 = listOf(
            floatArrayOf(0.2f, 0.605539f, 0.596343f, 0.635064f),
            floatArrayOf(1.0f, -0.252358f, -0.359648f, -0.250892f),
            floatArrayOf(1.8f, -1.040663f, -1.299953f, -1.122228f)
        )
        for (row in goldenC1) {
            val v = c1.sample(row[0], row[0], row[0])
            for (c in 0..2) assertEquals("C1 d=${row[0]} c=$c", row[1 + c], v[c], 4e-4f)
        }
    }

    /** Test-side mirror of the u16 trilinear reference in tools/sflut_probe.py. */
    private fun pythonRefSample(c: LutCube, x: Float, y: Float, z: Float): FloatArray {
        val n = c.n
        val s = floatArrayOf(c.normalized(x, 0), c.normalized(y, 1), c.normalized(z, 2))
        val f = FloatArray(3) { s[it] * (n - 1) }
        val i = IntArray(3) { minOf(n - 2, f[it].toInt()) }
        val t = FloatArray(3) { f[it] - i[it] }
        val out = FloatArray(3)
        for (ch in 0..2) {
            var v = 0f
            for (dz in 0..1) for (dy in 0..1) for (dx in 0..1) {
                val w = (if (dx == 1) t[0] else 1 - t[0]) * (if (dy == 1) t[1] else 1 - t[1]) *
                    (if (dz == 1) t[2] else 1 - t[2])
                v += w * c.rgba[((i[0] + dx + n * (i[1] + dy) + n * n * (i[2] + dz)) * 4) + ch]
            }
            out[ch] = v
        }
        return out
    }

    @Test fun paperLutDecodesAndMatchesStockScopedPairing() {
        val dir = assetsDir("paperluts")
        PaperLutRepository.resetForTests()
        PaperLutRepository.initFromDirectory(dir)
        val c1 = LutCubeRepositoryProbe.cube("kodak_endura_premier_c1.sllut")
        assertNotNull(c1)
        assertEquals(27, c1!!.n)
        assertEquals(1, c1.mode)
        assertEquals(27 * 27 * 27 * 4, c1.rgba.size)
        assertEquals(0f, c1.inLo[0], 1e-6f)
        assertTrue(c1.inHi[0] > 2f)

        val c2 = LutCubeRepositoryProbe.cube("kodak_endura_premier_c2.sllut")!!
        assertEquals(45, c2.n)
        assertEquals(45 * 45 * 45 * 4, c2.rgba.size)
        // C2 maps paper log exposure to print reflectance: low exposure (inLo) -> paper white,
        // high exposure (inHi) -> deep print black.
        val white = c2.sample(c2.inLo[0], c2.inLo[1], c2.inLo[2])
        assertTrue("white=$white", white[0] > 0.7f && white[1] > 0.7f && white[2] > 0.7f)
        val black = c2.sample(c2.inHi[0], c2.inHi[1], c2.inHi[2])
        assertTrue("black=$black", black[0] < 0.1f && black[1] < 0.1f && black[2] < 0.1f)
        // C1 maps film density above base to paper log exposure (dense negative areas -> darker print).
        val c1Clear = c1.sample(0f, 0f, 0f)
        val c1Dense = c1.sample(c1.inHi[0], c1.inHi[1], c1.inHi[2])
        assertTrue("clear=$c1Clear dense=$c1Dense", c1Clear[0] > c1Dense[0])

        val enduraPortra = PaperLutRepository.pairFor(FilmStocks.KODAK_PORTRA_400, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT)
        assertNotNull(enduraPortra)
        assertEquals("kodak_portra_400", enduraPortra!!.stockId)
        // Stock mismatch -> analytic fallback (LUT is stock-matched).
        assertNull(PaperLutRepository.pairFor(FilmStocks.KODAK_GOLD_200, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT))
        assertNull(PaperLutRepository.pairFor(FilmStocks.KODAK_PORTRA_160, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT))
        // Non-LUT scanners never use a LUT stage.
        assertNull(PaperLutRepository.pairFor(FilmStocks.KODAK_PORTRA_400, ScannerProfiles.FRONTIER_SP3000))
        assertNotNull(PaperLutRepository.pairFor(FilmStocks.KODAK_GOLD_200, ScannerProfiles.KODAK_PORTRA_ENDURA_LUT))
        assertNotNull(PaperLutRepository.pairFor(FilmStocks.KODAK_VISION3_500T, ScannerProfiles.KODAK_2383_LUT))
        assertNull(PaperLutRepository.pairFor(FilmStocks.KODAK_VISION3_500T, ScannerProfiles.KODAK_PORTRA_ENDURA_LUT))
        // v0.40.0: SLL1 B-fastest axis fixed and enlarger CMY printer-light calibration enabled!
        assertNotNull(PaperLutRepository.renderPairFor(FilmStocks.KODAK_PORTRA_400, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT))
        assertNotNull(PaperLutRepository.renderPairFor(FilmStocks.KODAK_GOLD_200, ScannerProfiles.KODAK_PORTRA_ENDURA_LUT))
        assertNotNull(PaperLutRepository.renderPairFor(FilmStocks.KODAK_VISION3_500T, ScannerProfiles.KODAK_2383_LUT))
        assertEquals("OUTPUT: LUT", PaperLutRepository.stageLabel(FilmStocks.KODAK_PORTRA_400, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT))
        assertEquals("OUTPUT: ANALYTIC", PaperLutRepository.stageLabel(FilmStocks.KODAK_GOLD_200, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT))

        // Verify all 3 calibrated paper LUT pairs map 18% grey -> neutral ~0.46 sRGB (no cyan cast!)
        val calibratedChecks = listOf(
            Triple(FilmStocks.KODAK_PORTRA_400, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT, "portra400"),
            Triple(FilmStocks.KODAK_GOLD_200, ScannerProfiles.KODAK_PORTRA_ENDURA_LUT, "gold200"),
            Triple(FilmStocks.KODAK_VISION3_500T, ScannerProfiles.KODAK_2383_LUT, "vision500t")
        )
        for ((stock, scanner, profId) in calibratedChecks) {
            val prof = decodeAsset(profId)
            val pair = PaperLutRepository.renderPairFor(stock, scanner)!!
            val midSrgb = Sensitometry.renderPixelSrgb(
                floatArrayOf(0.18f, 0.18f, 0.18f), stock, scanner,
                sceneCct = stock.balanceCct, scannerWb = 1.0f,
                profile = prof, paperLut = pair
            )
            fun printAt(push: Float, contrast: Float) = Sensitometry.renderPixelSrgb(
                FloatArray(3) { 0.08f }, stock, scanner, sceneCct = stock.balanceCct,
                push = push, printContrast = contrast, profile = prof, paperLut = pair
            )[1]
            assertTrue(printAt(-1f, 1f) > printAt(0f, 1f))
            assertTrue(printAt(0f, 1f) > printAt(1f, 1f))
            assertTrue(printAt(0f, 0.8f) > printAt(0f, 1.2f))
            val spread = midSrgb.max() - midSrgb.min()
            assertTrue("${stock.id}/${scanner.id} mid-grey must be balanced (spread=$spread, rgb=${midSrgb.toList()})", spread < 0.09f)
            assertTrue("${stock.id}/${scanner.id} mid-grey must be in midtones (${midSrgb[1]})", midSrgb[1] in 0.40f..0.52f)
            val darkSrgb = Sensitometry.renderPixelSrgb(
                floatArrayOf(0.01f, 0.01f, 0.01f), stock, scanner,
                sceneCct = stock.balanceCct, scannerWb = 1.0f,
                profile = prof, paperLut = pair
            )
            assertTrue("${stock.id}/${scanner.id} deep shadow must stay dark (${darkSrgb[1]})", darkSrgb[1] < 0.22f)
        }
        PaperLutRepository.resetForTests()
        assertNull(PaperLutRepository.pairFor(FilmStocks.KODAK_PORTRA_400, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT))
    }

    @Test fun lutAssetSizesMatchHeader() {
        val dir = assetsDir("paperluts")
        for (asset in PaperLutRepository.KNOWN_ASSETS) {
            val bytes = File(dir, asset).readBytes()
            val cube = LutCubeCodec.decodeSll1(bytes)
            val expected = LutCubeCodec.HEADER_BYTES + cube.n * cube.n * cube.n * 3 * 2
            assertEquals(asset, expected, bytes.size)
        }
    }

    @Test fun sampledPathAndLutStageProduceFiniteOutputs() {
        val portra = decodeAsset("portra400")
        val scenario = FilmStocks.KODAK_PORTRA_400
        val scene = floatArrayOf(0.5f, 0.4f, 0.3f)
        val sampled = Sensitometry.renderPixelSrgb(
            scene, scenario, ScannerProfiles.FRONTIER_SP3000, profile = portra
        )
        val analytic = Sensitometry.renderPixelSrgb(
            scene, scenario, ScannerProfiles.FRONTIER_SP3000, profile = null
        )
        for (c in 0..2) {
            assertTrue(sampled[c].isFinite() && sampled[c] in 0f..1f)
            assertTrue(analytic[c].isFinite() && analytic[c] in 0f..1f)
        }
        // Sampled and analytic curves are different models, so outputs must differ measurably.
        val diff = (0..2).sumOf { kotlin.math.abs((sampled[it] - analytic[it]).toDouble()) }
        assertTrue("sampled and analytic should differ, got diff=$diff", diff > 0.01)

        val dir = assetsDir("paperluts")
        PaperLutRepository.resetForTests()
        PaperLutRepository.initFromDirectory(dir)
        val pair = PaperLutRepository.pairFor(FilmStocks.KODAK_PORTRA_400, ScannerProfiles.KODAK_ENDURA_PREMIER_LUT)!!
        val withLut = Sensitometry.stage2ToLinear(
            floatArrayOf(0.3f, 0.4f, 0.5f),
            FilmStocks.KODAK_PORTRA_400,
            ScannerProfiles.KODAK_ENDURA_PREMIER_LUT,
            paperLut = pair
        )
        val fallback = Sensitometry.stage2ToLinear(
            floatArrayOf(0.3f, 0.4f, 0.5f),
            FilmStocks.KODAK_PORTRA_400,
            ScannerProfiles.KODAK_ENDURA_PREMIER_LUT,
            paperLut = null
        )
        for (c in 0..2) {
            assertTrue(withLut[c].isFinite() && withLut[c] in 0f..1f)
            assertTrue(fallback[c].isFinite() && fallback[c] in 0f..1f)
        }
        assertTrue(withLut.sum() > 0f)
        PaperLutRepository.resetForTests()
    }

    @Test fun sampledNegativesKeepHighlightLatitudeAndPrintTone() {
        val scanner = ScannerProfiles.FRONTIER_SP3000
        val negatives = FilmStocks.ALL.filter { it.profileId != null && !it.isReversal }
        assertEquals(17, negatives.size)
        for (stock in negatives) {
            val profile = decodeAsset(stock.profileId!!)
            for (ch in 0..2) {
                val base = floatArrayOf(0.002f, 0.18f, 1.0f).map { H ->
                    Sensitometry.renderChannelSrgb(
                        H, stock, scanner, ch, exposureEv = 0f, push = 0f, printContrast = 1f,
                        sceneCct = stock.balanceCct, scannerWb = 0.65f, profile = profile
                    )
                }
                val analyticMid = Sensitometry.renderChannelSrgb(
                    0.18f, stock, scanner, ch, exposureEv = 0f, push = 0f, printContrast = 1f,
                    sceneCct = stock.balanceCct, scannerWb = 0.65f, profile = null
                )
                assertTrue("${stock.id} ch$ch black=${base[0]} must not be milky", base[0] < 0.22f)
                assertTrue("${stock.id} ch$ch mid=${base[1]}", base[1] in 0.20f..0.55f)
                assertTrue("${stock.id} ch$ch white=${base[2]}", base[2] > 0.88f)
                assertTrue(
                    "${stock.id} ch$ch anchored=$base[1] analytic=$analyticMid must stay close",
                    kotlin.math.abs(base[1] - analyticMid) < 0.16f
                )
            }
            val aboveWhite = Sensitometry.developedDensity(
                FloatArray(3) { 2f }, stock, sceneCct = stock.balanceCct, profile = profile
            )
            val atWhite = Sensitometry.developedDensity(
                floatArrayOf(1f, 1f, 1f), stock, sceneCct = stock.balanceCct,
                scannerWb = 0.65f, exposureEv = 0f, push = 0f, profile = profile
            )
            val atZero = Sensitometry.developedDensity(
                floatArrayOf(1e-6f, 1e-6f, 1e-6f), stock, sceneCct = stock.balanceCct,
                scannerWb = 0.65f, exposureEv = 0f, push = 0f, profile = profile
            )
            for (c in 0..2) {
                assertTrue("${stock.id} c$c white point=${atWhite[c]}", kotlin.math.abs(atWhite[c] - profile.whiteNormalizedDensity()[c]) < 0.025f)
                assertTrue("${stock.id} lost highlights", aboveWhite[c] > atWhite[c])
                assertTrue("${stock.id} c$c black floor=${atZero[c]}", atZero[c] < 0.10f)
            }
        }
    }

    @Test fun anchoredSampledProfileNeutralisesSuperiaShadowsAndRespectsPush() {
        val profile = decodeAsset("superia400")
        val stock = FilmStocks.FUJI_SUPERIA_400
        val scanner = ScannerProfiles.FRONTIER_SP3000
        val dark = Sensitometry.renderPixelSrgb(
            floatArrayOf(0.002f, 0.002f, 0.002f), stock, scanner,
            sceneCct = stock.balanceCct, scannerWb = 0.65f, exposureEv = 0f,
            push = 0f, printContrast = 1f, profile = profile
        )
        assertTrue("Superia shadows must be neutral, got ${dark.toList()}", dark.max() - dark.min() < 0.06f)
        assertTrue("Superia shadows must not be milky, got ${dark.toList()}", dark.max() < 0.16f)

        val portraProfile = decodeAsset("portra400")
        val portra = FilmStocks.KODAK_PORTRA_400
        val midNoPush = Sensitometry.renderChannelSrgb(
            0.18f, portra, scanner, 0, sceneCct = portra.balanceCct, scannerWb = 0.65f,
            exposureEv = 0f, push = 0f, printContrast = 1f, profile = portraProfile
        )
        val midPush = Sensitometry.renderChannelSrgb(
            0.18f, portra, scanner, 0, sceneCct = portra.balanceCct, scannerWb = 0.65f,
            exposureEv = 0f, push = 1f, printContrast = 1f, profile = portraProfile
        )
        val whitePush = Sensitometry.renderChannelSrgb(
            1.0f, portra, scanner, 0, sceneCct = portra.balanceCct, scannerWb = 0.65f,
            exposureEv = 0f, push = 1f, printContrast = 1f, profile = portraProfile
        )
        assertTrue("push should deepen sampled midtones: $midPush vs $midNoPush", midPush < midNoPush - 0.03f)
        assertTrue("sampled push must keep white: $whitePush", whitePush > 0.85f)
    }

    @Test fun sampledReversalCurveIsNotAnchored() {
        val profile = decodeAsset("ektachromee100")
        val stock = FilmStocks.KODAK_EKTACHROME_E100
        val scanner = ScannerProfiles.FRONTIER_SP3000
        val shadow = Sensitometry.renderChannelSrgb(
            0.02f, stock, scanner, 1, sceneCct = stock.balanceCct, scannerWb = 0.65f,
            exposureEv = 0f, push = 0f, printContrast = 1f, profile = profile
        )
        val white = Sensitometry.renderChannelSrgb(
            1.0f, stock, scanner, 1, sceneCct = stock.balanceCct, scannerWb = 0.65f,
            exposureEv = 0f, push = 0f, printContrast = 1f, profile = profile
        )
        assertTrue("E-6 sampled shadow=$shadow", shadow < 0.35f)
        assertTrue("E-6 sampled white=$white", white > 0.85f)
    }

    @Test fun attributionStringsLicencesAndVersionArePresent() {
        val credits = assetsDir("credits")
        assertTrue(File(credits, "CC-BY-SA-4.0.txt").length() > 10000)
        assertTrue(File(credits, "FOTUFILM_ATTRIBUTION.txt").isFile)
        assertTrue(File(credits, "SPEKTRAFILM_ATTRIBUTION.txt").isFile)
        assertTrue(File(credits, "CHANGELOG.md").isFile)

        val fotufilm = File(credits, "FOTUFILM_ATTRIBUTION.txt").readText().replace("\r\n", "\n")
        assertTrue(fotufilm.contains(Credits.FOTUFILM_ATTRIBUTION))
        val spektra = File(credits, "SPEKTRAFILM_ATTRIBUTION.txt").readText().replace("\r\n", "\n")
        assertTrue(spektra.contains(Credits.SPEKTRAFILM_ATTRIBUTION))
        assertTrue(spektra.contains("Derived from spektrafilm by Andrea Volpato"))
        assertTrue(spektra.contains("Modified by SilverLab"))
        assertTrue(Credits.FOTUFILM_ATTRIBUTION.contains("© MUAStudio Inc., CC BY-SA 4.0"))
        assertTrue(Credits.SPEKTRAFILM_ATTRIBUTION.contains("© MUAStudio") == false)
        assertEquals("SILVERLAB 0.42.0", Credits.APP_VERSION_LABEL)
        assertEquals("SilverLab 0.42.0", Credits.SOFTWARE_TAG)

        // Attribution strings must not be mixed: each data set has its own credits file.
        assertFalse(spektra.contains("MUAStudio"))
        assertFalse(fotufilm.contains("Andrea Volpato"))
    }

    @Test fun releaseVersionAndManifestAttribution() {
        val gradle = listOf(File("build.gradle.kts"), File("app/build.gradle.kts"))
            .first { it.isFile }.readText()
        assertTrue(gradle.contains("versionCode = 46"))
        assertTrue(gradle.contains("versionName = \"0.42.0\""))
        val filmManifest = File(assetsDir("filmprofiles"), "manifest.json").readText()
        assertTrue(filmManifest.contains("CC BY-SA 4.0"))
        assertTrue(filmManifest.contains("MUAStudio Inc."))
        assertEquals(21, Regex("\"asset\": \"[a-z0-9]+\\.slfp\"").findAll(filmManifest).count())
        val lutManifest = File(assetsDir("paperluts"), "manifest.json").readText()
        assertTrue(lutManifest.contains("Modified by SilverLab"))
        assertEquals(12, Regex("\"asset\": \"[a-z0-9_]+\\.sllut\"").findAll(lutManifest).count())
    }

    @Test fun goldenCurvesMatchFotufilmSwiftReference() {
        val cache = HashMap<String, FilmProfileData>()
        fun profile(id: String) = cache.getOrPut(id) { decodeAsset(id) }

        var maxDensityDiff = 0f
        var maxNormDiff = 0f
        var rows = 0
        streamResource("golden/fotufilm_curves.csv").bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(",")
                val id = parts[0]
                val layer = parts[1].toInt()
                val x = parts[2].toFloat()
                val goldenD = parts[3].toFloat()
                val goldenN = parts[4].toFloat()
                val curve = profile(id).curveForChannel(layer)
                val d = curve.densityAt(x)
                val n = curve.normalizedDensityAt(x)
                maxDensityDiff = maxOf(maxDensityDiff, kotlin.math.abs(d - goldenD))
                maxNormDiff = maxOf(maxNormDiff, kotlin.math.abs(n - goldenN))
                rows++
            }
        }
        assertEquals(9 * 3 * 29, rows)
        assertTrue("golden density max diff $maxDensityDiff", maxDensityDiff < 2e-4f)
        assertTrue("golden normalized max diff $maxNormDiff", maxNormDiff < 2e-4f)
        println("GOLDEN_CURVES rows=$rows maxDensityDiff=$maxDensityDiff maxNormalizedDiff=$maxNormDiff")

        var maxWhiteDiff = 0f
        var whiteRows = 0
        streamResource("golden/fotufilm_white.csv").bufferedReader().useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val p = line.split(",")
                val profile = profile(p[0])
                val layer = p[1].toInt()
                val curve = profile.curveForChannel(layer)
                assertEquals("dMin ${p[0]}", p[2].toFloat(), curve.densityMin, 1e-5f)
                assertEquals("dMax ${p[0]}", p[3].toFloat(), curve.densityMax, 1e-5f)
                val goldenWhite = p[6].toFloat()
                val white = profile.whiteNormalizedDensity()[layer]
                maxWhiteDiff = maxOf(maxWhiteDiff, kotlin.math.abs(white - goldenWhite))
                // The LUT white row must carry the same values.
                val lut = ProfileCurveLut.build(profile)
                assertEquals(white, ProfileCurveLut.white(lut)[layer], 1e-6f)
                whiteRows++
            }
        }
        assertEquals(9 * 3, whiteRows)
        assertTrue("golden white diff $maxWhiteDiff", maxWhiteDiff < 2e-4f)
        println("GOLDEN_WHITE rows=$whiteRows maxWhiteDiff=$maxWhiteDiff")
    }


    @Test fun defaultSettingsEnableVulkanAndVintageLens() {
        val defaults = DevelopmentSettings()
        assertTrue("Vulkan Ultra Lab should default to on (runtime-gated by VulkanComputeBridge.isAvailable)", defaults.ultraLabVulkan)
        assertTrue("Vintage 35mm lens should default to on", defaults.vintageLensEnabled)
        assertFalse("Watermark strip should default to off (opt-in)", defaults.watermarkEnabled)
    }

    @Test fun sampledNegativeBlackFloorIsDeepOnNoritsuAndFrontier() {
        val scanners = listOf(ScannerProfiles.NORITSU_HS1800, ScannerProfiles.FRONTIER_SP3000)
        val negatives = FilmStocks.ALL.filter { it.profileId != null && !it.isReversal }
        for (stock in negatives) {
            val profile = decodeAsset(stock.profileId!!)
            for (scanner in scanners) {
                for (ch in 0..2) {
                    val black = Sensitometry.renderChannelSrgb(
                        0f, stock, scanner, ch, sceneCct = stock.balanceCct, scannerWb = 0.65f,
                        exposureEv = 0f, push = 0f, printContrast = 1f, profile = profile
                    )
                    assertTrue(
                        "${stock.id}/${scanner.id} ch$ch black=$black must be deep, not milky",
                        black < 0.12f
                    )
                    val mid = Sensitometry.renderChannelSrgb(
                        0.18f, stock, scanner, ch, sceneCct = stock.balanceCct, scannerWb = 0.65f,
                        exposureEv = 0f, push = 0f, printContrast = 1f, profile = profile
                    )
                    assertTrue("${stock.id}/${scanner.id} ch$ch mid=$mid", mid in 0.25f..0.58f)
                }
            }
        }
    }

    @Test fun spectralMixIsSharedModerateAndNeutralPreserving() {
        assertTrue("SPECTRAL_MIX=${Sensitometry.SPECTRAL_MIX}", Sensitometry.SPECTRAL_MIX in 0.20f..0.55f)
        // The final Darkroom shader must interpolate the exact same blended constant, not a literal.
        assertTrue(FilmShaders.SILVER_EMULSION_FRAG.contains("spectralEmulsionExposure(lin), ${Sensitometry.SPECTRAL_MIX}"))
        // C-41 integral colored coupler unmix matrix must have exact 1.000 row sums (neutral white preservation).
        val u = Sensitometry.C41_COUPLER_UNMIX
        for (r in 0..2) {
            assertEquals("C41_COUPLER_UNMIX row $r sum", 1.0f, u[r * 3] + u[r * 3 + 1] + u[r * 3 + 2], 1e-4f)
        }
        // Neutral grey stays neutral under the 10-band reconstruction.
        val grey = floatArrayOf(0.18f, 0.18f, 0.18f)
        val mixed = Sensitometry.applySpectralMix(grey)
        for (c in 0..2) {
            assertEquals("neutral channel $c", 0.18f, mixed[c], 0.01f)
        }
        // Saturated red is no longer drained as heavily as spectral-only.
        val red = floatArrayOf(0.6f, 0.05f, 0.03f)
        val oldBlend = Sensitometry.spectralEmulsionExposure(red)
        val mixedRed = Sensitometry.applySpectralMix(red)
        assertTrue("red R should stay closer to source than spectral-only: ${mixedRed[0]} vs ${oldBlend[0]}", mixedRed[0] > 0.35f)
    }

    @Test fun monochromeUsesFirstSpectralRow() {
        for (stock in FilmStocks.ALL.filter { it.isMonochrome }) {
            val profile = decodeAsset(stock.profileId ?: continue)
            for (c in 0..2) {
                val input = FloatArray(3).also { it[c] = 1f }
                val d = Sensitometry.developedDensity(input, stock, sceneCct = stock.balanceCct, profile = profile)
                assertEquals(profile.normalizedDensity(0, stock.spectralMatrix[c]), d[0], 1e-5f)
            }
        }
    }

    @Test fun transmissionMatchesProfileDensity() {
        for (stock in FilmStocks.ALL) {
            val profile = decodeAsset(stock.profileId ?: continue)
            for (h in listOf(0.01f, 0.18f, 1f, 4f)) {
                val d = FloatArray(3) { profile.normalizedDensity(it, h) }
                val t = Sensitometry.stage2ToLinear(d, stock, ScannerProfiles.FRONTIER_SP3000,
                    viewAsNegative = true, profile = profile)
                for (c in 0..2) {
                    val curve = profile.curveForChannel(c)
                    val raw = curve.densityAt(profile.logExposureForH(h))
                    val expected = if (stock.isReversal) curve.densityMax + curve.densityMin - raw else raw
                    assertEquals(expected, -kotlin.math.log10(t[c]), 1e-5f)
                }
            }
        }
    }

    private fun streamResource(path: String) =
        javaClass.classLoader!!.getResourceAsStream(path)
            ?: throw AssertionError("Missing test resource $path")
}

/** Small probe to reach the internal test helpers of PaperLutRepository via its public cube(). */
private object LutCubeRepositoryProbe {
    fun cube(asset: String): LutCube? = PaperLutRepository.cube(asset)
}
