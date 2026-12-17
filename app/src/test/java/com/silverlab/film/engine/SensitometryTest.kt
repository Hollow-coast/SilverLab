package com.silverlab.film.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitometryTest {

    private fun scannerFor(stock: FilmStock): ScannerProfile = when {
        stock.isReversal -> ScannerProfiles.NORITSU_HS1800
        stock.isMonochrome -> ScannerProfiles.ILFORD_MULTIGRADE_FB
        else -> ScannerProfiles.FRONTIER_SP3000
    }

    @Test
    fun hdCurveIsAnchoredMonotonicAndBounded() {
        val stock = FilmStocks.KODAK_PORTRA_400
        assertEquals(0f, Sensitometry.hdNormalizedDensity(0f, stock.gammaG, stock.toeSoftness, stock.shoulderSoftness), 1e-6f)
        assertTrue("analytic toe must preserve weak light", Sensitometry.hdNormalizedDensity(
            0.001f, stock.gammaG, stock.toeSoftness, stock.shoulderSoftness) > 0f)
        var prev = -1f
        for (h in floatArrayOf(0.001f, 0.01f, 0.05f, 0.18f, 0.5f, 1f, 2f, 4f, 16f)) {
            val d = Sensitometry.hdNormalizedDensity(h, stock.gammaG, stock.toeSoftness, stock.shoulderSoftness)
            assertTrue("density out of range at H=$h: $d", d in 0f..1f)
            assertTrue("curve not monotonic at H=$h", d >= prev - 1e-5f)
            prev = d
        }
        // H = 1.0 is not yet at full density (negative film keeps highlight latitude above white)
        val dWhite = Sensitometry.hdNormalizedDensity(1f, stock.gammaG, stock.toeSoftness, stock.shoulderSoftness)
        assertTrue("dWhite=$dWhite", dWhite in 0.55f..0.95f)
    }

    @Test
    fun negativeStocksRender18PercentGreyInTheMidtones() {
        // Audit B-03: the old pipeline mapped 18% grey to ~0.77-0.81 sRGB (+1.5..2 EV overexposure).
        for (stock in FilmStocks.ALL.filter { !it.isReversal }) {
            val scanner = scannerFor(stock)
            for (ch in 0..2) {
                val v = Sensitometry.renderChannelSrgb(0.18f, stock, scanner, ch)
                assertTrue("${stock.id} ch$ch: 18% grey -> sRGB $v", v in 0.20f..0.50f)
            }
        }
    }

    @Test
    fun negativeStocksReachPaperWhiteAtH1() {
        for (stock in FilmStocks.ALL.filter { !it.isReversal }) {
            val scanner = scannerFor(stock)
            for (ch in 0..2) {
                val v = Sensitometry.renderChannelSrgb(1.0f, stock, scanner, ch)
                assertTrue("${stock.id} ch$ch: H=1.0 -> sRGB $v", v in 0.93f..1.0f)
            }
        }
    }

    @Test
    fun exposureMonotonicallyBrightensAndEvEqualsExposure() {
        val stock = FilmStocks.KODAK_PORTRA_400
        val sc = ScannerProfiles.FRONTIER_SP3000
        var prev = -1f
        for (h in floatArrayOf(0.01f, 0.05f, 0.18f, 0.5f, 1f, 4f)) {
            val v = Sensitometry.renderChannelSrgb(h, stock, sc, 1)
            // Deep shadows below black-point crush clip to pure black, so allow equal values there
            assertTrue("non-monotonic at H=$h ($v < $prev)", v >= prev - 1e-5f)
            prev = v
        }
        val mid = floatArrayOf(0.05f, 0.18f, 0.5f, 1f).map { Sensitometry.renderChannelSrgb(it, stock, sc, 1) }
        assertTrue("midtone scale must rise strictly: $mid", mid.zipWithNext().all { (a, b) -> b > a + 0.02f })
        // +1 EV on 18% grey equals doubling the scene exposure
        val plusOneEv = Sensitometry.renderChannelSrgb(0.18f, stock, sc, 1, exposureEv = 1f)
        val doubled = Sensitometry.renderChannelSrgb(0.36f, stock, sc, 1)
        assertEquals(doubled, plusOneEv, 1e-4f)
    }

    @Test
    fun pushChangesGammaNotExposure() {
        // Audit B-09: push used to add +0.78 EV per stop. Now it only raises gamma / Dmin / Dmax,
        // so a pushed midtone gets denser (darker print), never brighter.
        for (id in listOf(FilmStocks.KODAK_PORTRA_400, FilmStocks.KODAK_TRIX_400, FilmStocks.KODAK_EKTACHROME_E100)) {
            val sc = scannerFor(id)
            val base = Sensitometry.renderChannelSrgb(0.18f, id, sc, 1, push = 0f)
            val pulled = Sensitometry.renderChannelSrgb(0.18f, id, sc, 1, push = -1f)
            val pushed1 = Sensitometry.renderChannelSrgb(0.18f, id, sc, 1, push = 1f)
            val pushed2 = Sensitometry.renderChannelSrgb(0.18f, id, sc, 1, push = 2f)
            // Reversal midtones move more gently than negative film at the same tank push.
            val midThreshold = if (id.isReversal) 0.005f else 0.01f
            assertTrue("${id.id}: pull should lighten ($pulled vs $base)", pulled > base + midThreshold)
            assertTrue("${id.id}: +1 push should darken ($pushed1 vs $base)", pushed1 < base - midThreshold)
            assertTrue("${id.id}: +2 push should darken further ($pushed2 vs $pushed1)", pushed2 < pushed1)
        }
    }

    @Test
    fun printContrastGradeSteepensMidtones() {
        val stock = FilmStocks.KODAK_PORTRA_400
        val sc = ScannerProfiles.FRONTIER_SP3000
        val soft = Sensitometry.renderChannelSrgb(0.18f, stock, sc, 1, printContrast = 0.65f)
        val normal = Sensitometry.renderChannelSrgb(0.18f, stock, sc, 1, printContrast = 1.0f)
        val hard = Sensitometry.renderChannelSrgb(0.18f, stock, sc, 1, printContrast = 1.45f)
        assertTrue("soft=$soft normal=$normal hard=$hard", soft > normal + 0.1f && normal > hard + 0.1f)
    }

    @Test
    fun scannerShoulderAndShadowLiftAreEffective() {
        // Audit B-10: both parameters were near no-ops (<0.2% / 2-7%) in v3.1.
        val crisp = Sensitometry.densityToPrint(1f, 1f, 0f, 3f, 0.85f, 0f, roll = 0f, lift = 0f, reversal = false)
        val soft = Sensitometry.densityToPrint(1f, 1f, 0f, 3f, 0.85f, 0f, roll = 1f, lift = 0f, reversal = false)
        assertTrue("soft shoulder ($soft) must sit below crisp white ($crisp)", crisp - soft > 0.05f)

        val noLift = Sensitometry.densityToPrint(0f, 1f, 0f, 3f, 0.85f, 0f, roll = 0.3f, lift = 0f, reversal = false)
        val lifted = Sensitometry.densityToPrint(0f, 1f, 0f, 3f, 0.85f, 0f, roll = 0.3f, lift = 0.05f, reversal = false)
        assertTrue("shadow lift must raise the floor ($noLift -> $lifted)", lifted - noLift > 0.03f)
    }

    @Test
    fun blackCrushNormalisesTheFloor() {
        val crushed = Sensitometry.densityToPrint(0f, 1f, 0f, 3f, 0.85f, crush = 0.2f, roll = 0.3f, lift = 0f, reversal = false)
        assertEquals(0f, crushed, 1e-6f)
        // White point is normalised after crush: dn == dWhite -> p = 1 before the shoulder
        val noShoulderRoll = 0f
        val white = Sensitometry.densityToPrint(1f, 1f, 0f, 3f, 0.85f, crush = 0.2f, roll = noShoulderRoll, lift = 0f, reversal = false)
        assertTrue("white=$white", white > 0.99f)
    }

    @Test
    fun e100EffectiveGammaMatchesSubtitle() {
        // Audit B-11: E100 claimed gamma 1.55 while the code produced a much lower contrast.
        val e100 = FilmStocks.KODAK_EKTACHROME_E100
        assertTrue(e100.isReversal)
        val eg = Sensitometry.effectiveGamma(
            e100.gammaG, e100.dMinG, e100.dMaxG, e100.toeSoftness, e100.shoulderSoftness
        )
        val effective = eg * Sensitometry.REVERSAL_SCALE * Sensitometry.GAMMA_SCALE
        assertTrue("effective E100 gamma = $effective", effective in 1.55f..1.75f)
        assertTrue(e100.subtitle.contains("1.65"))
    }

    @Test
    fun reversalStockRendersSlideToneScale() {
        val e100 = FilmStocks.KODAK_EKTACHROME_E100
        val sc = ScannerProfiles.NORITSU_HS1800
        val shadow = Sensitometry.renderChannelSrgb(0.02f, e100, sc, 1)
        val mid = Sensitometry.renderChannelSrgb(0.18f, e100, sc, 1)
        val highlight = Sensitometry.renderChannelSrgb(1.0f, e100, sc, 1)
        val peak = Sensitometry.renderChannelSrgb(4.0f, e100, sc, 1)
        assertTrue("slide scale not monotonic: $shadow $mid $highlight $peak", shadow < mid && mid < highlight && highlight < peak)
        assertTrue("shadow=$shadow", shadow < 0.25f)
        assertTrue("mid=$mid", mid in 0.28f..0.45f)
        assertTrue("highlight=$highlight", highlight > 0.90f)
        assertTrue("peak=$peak", peak > 0.97f)
    }

    @Test
    fun pushConstantsFollowDevelopmentDatasheets() {
        assertEquals(0.20f, Sensitometry.PUSH_GAMMA_PER_STOP, 0f)
        assertEquals(0.025f, Sensitometry.PUSH_DMIN_PER_STOP, 0f)
        assertEquals(0.12f, Sensitometry.PUSH_DMAX_PER_STOP, 0f)
        assertEquals(0.11f, Sensitometry.PUSH_CLUMPING_PER_STOP, 0f)
    }

    @Test
    fun reversalPrintKeepsClearBaseShadowDetail() {
        val negative = Sensitometry.densityToPrint(0f, 1f, 0f, 3f, 0.85f, 0.2f, 0.3f, 0f, false)
        val slide = Sensitometry.densityToPrint(0f, 1f, 0f, 3f, 0.85f, 0.2f, 0.3f, 0f, true)
        assertEquals(0f, negative, 1e-6f)
        assertEquals(Sensitometry.REVERSAL_BASE_LIFT, slide, 1e-6f)
        assertTrue("slide floor $slide must stay above crushed negative floor", slide > negative)
    }

    @Test
    fun shaderConstantsAreInterpolatedFromSensitometry() {
        // F-06: one single source of truth — the GLSL emulsion shader must contain the values
        // interpolated from Sensitometry rather than duplicated literals that can drift.
        val src = FilmShaders.SILVER_EMULSION_FRAG
        assertTrue(src.contains("SHOULDER_KNEE = ${Sensitometry.SHOULDER_KNEE}"))
        assertTrue(src.contains("float toeOffset = ${Sensitometry.TOE_BASE} + uToeSoftness * ${Sensitometry.TOE_SCALE};"))
        assertTrue(src.contains("float shoulderFactor = ${Sensitometry.SHOULDER_BASE} - ${Sensitometry.SHOULDER_SOFTNESS_SCALE} * uShoulderSoftness;"))
        assertTrue(src.contains("float geScalar = ${Sensitometry.GAMMA_SCALE} * max(uPaperGamma * uPrintContrast, ${Sensitometry.PAPER_GAMMA_MIN});"))
        assertTrue(src.contains("crush *= ${Sensitometry.REVERSAL_CRUSH_SCALE};"))
        assertTrue(src.contains("lift = clamp(lift + ${Sensitometry.REVERSAL_BASE_LIFT}, 0.0, 0.25);"))
        assertTrue(src.contains("max(1.0 + ${Sensitometry.PUSH_GAMMA_PER_STOP} * uChemicalPush, ${Sensitometry.PUSH_GAMMA_MIN_SCALE})"))
        assertTrue(src.contains("${Sensitometry.PUSH_DMAX_PER_STOP} * uChemicalPush"))
        assertTrue(src.contains("grainDelta(grainInput(normD)"))
        assertTrue(src.contains("sampleEmulsionTurbidity(uTurbidTex, filmUvBase, filmTexel, mtfScale)"))
        // Sanity: no unresolved template placeholder landed in the GLSL.
        assertTrue(!src.contains("Sensitometry."))
    }

    @Test
    fun grainAmplitudeUsesSharedCapsAndVanishesBelowThreshold() {
        val color = FilmStocks.CINESTILL_800T
        assertEquals(0f, Sensitometry.grainAmplitude(color, 0.01f), 0f)
        val expected = (color.grainStrength * Sensitometry.GRAIN_AMP_GAIN_COLOR * 1.25f)
            .coerceAtMost(Sensitometry.GRAIN_AMP_CAP_COLOR)
        assertEquals(expected, Sensitometry.grainAmplitude(color, 2.0f), 1e-6f)
        val mono = FilmStocks.ALL.first { it.isMonochrome }
        val expectedMono = (mono.grainStrength * Sensitometry.GRAIN_AMP_GAIN_MONO * 1.25f)
            .coerceAtMost(Sensitometry.GRAIN_AMP_CAP_MONO)
        assertEquals(expectedMono, Sensitometry.grainAmplitude(mono, 2.0f), 1e-6f)
    }

    @Test
    fun developedDensityModelsFilmBalanceSpectralMatrixAndDir() {
        val daylight = FilmStocks.KODAK_PORTRA_400
        val grey = floatArrayOf(0.18f, 0.18f, 0.18f)
        val at5500 = Sensitometry.developedDensity(grey, daylight, sceneCct = 5500, scannerWb = 0.65f)
        val at3200 = Sensitometry.developedDensity(grey, daylight, sceneCct = 3200, scannerWb = 0.65f)
        assertTrue("warm scene should raise red density: $at3200 vs $at5500", at3200[0] > at5500[0] + 0.01f)
        assertTrue("warm scene should lower blue density: $at3200 vs $at5500", at3200[2] < at5500[2] - 0.01f)
        // scannerWb=1 removes the balance difference
        val at3200Lab = Sensitometry.developedDensity(grey, daylight, sceneCct = 3200, scannerWb = 1f)
        for (c in 0..2) assertEquals(at5500[c], at3200Lab[c], 1e-4f)
        // DIR coupler increases interlayer contrast vs a stock with DIR disabled.
        val colourIn = floatArrayOf(0.55f, 0.20f, 0.06f)
        val withDir = Sensitometry.developedDensity(colourIn, daylight, sceneCct = 5500)
        val noDir = Sensitometry.developedDensity(colourIn, daylight.copy(dirCouplerStrength = 0f), sceneCct = 5500)
        val spreadWith = withDir.max() - withDir.min()
        val spreadWithout = noDir.max() - noDir.min()
        assertTrue("DIR should widen density separation: $spreadWith vs $spreadWithout", spreadWith > spreadWithout + 0.005f)
        // Monochrome path uses the shader's row-0 spectral weights.
        val mono = FilmStocks.ALL.first { it.isMonochrome }
        val lin = floatArrayOf(0.30f, 0.15f, 0.05f)
        val w0 = mono.spectralMatrix[0]; val w1 = mono.spectralMatrix[1]; val w2 = mono.spectralMatrix[2]
        val h = maxOf(w0 * lin[0] + w1 * lin[1] + w2 * lin[2], 0f)
        val dMono = Sensitometry.developedDensity(lin, mono, sceneCct = mono.balanceCct)
        val expected = Sensitometry.hdNormalizedDensity(h, mono.gammaR, mono.toeSoftness, mono.shoulderSoftness)
        assertEquals(expected, dMono[0], 1e-5f)
        assertEquals(dMono[0], dMono[1], 1e-6f)
    }

    @Test
    fun stage2ModelsScannerPaperNegativeViewAndGrain() {
        val stock = FilmStocks.KODAK_PORTRA_400
        val grey = floatArrayOf(0.18f, 0.18f, 0.18f)
        val d = Sensitometry.developedDensity(grey, stock, sceneCct = 5500)
        val frontier = Sensitometry.stage2ToLinear(d, stock, ScannerProfiles.FRONTIER_SP3000)
        val noritsu = Sensitometry.stage2ToLinear(d, stock, ScannerProfiles.NORITSU_HS1800)
        assertTrue("different scanners must produce different output", frontier.zip(noritsu).any { (a, b) -> kotlin.math.abs(a - b) > 0.02f })
        // Light-table negative view is inverted and positive, distinct from the print path.
        val negative = Sensitometry.stage2ToLinear(d, stock, ScannerProfiles.FRONTIER_SP3000, viewAsNegative = true)
        assertTrue(negative.all { it > 0f && it <= 1f })
        assertTrue(negative[0] < frontier[0].coerceAtMost(1f) + 1f)
        // Grain expectation is unchanged when the MC fluctuation sample is null; a +1 sigma sample
        // raises density in every channel within [0,1].
        val dNoGrain = Sensitometry.developedDensity(grey, stock, grainScale = 0f)
        val dExpect = Sensitometry.developedDensity(grey, stock, grainScale = 0.85f, grainFluctuation = null)
        for (c in 0..2) assertEquals(dNoGrain[c], dExpect[c], 1e-5f)
        val dPlus = Sensitometry.developedDensity(grey, stock, grainScale = 0.85f, grainFluctuation = floatArrayOf(1f, 1f, 1f))
        val dMinus = Sensitometry.developedDensity(grey, stock, grainScale = 0.85f, grainFluctuation = floatArrayOf(-1f, -1f, -1f))
        for (c in 0..2) {
            assertTrue("grain should be zero-mean around expectation: $dPlus $dMinus $dExpect", dPlus[c] > dExpect[c] && dMinus[c] < dExpect[c])
            assertTrue(dPlus[c] in 0f..1f && dMinus[c] in 0f..1f)
        }
    }

    @Test
    fun halationContributionMatchesThresholdWeightTintAndCoreWarmth() {
        val stock = FilmStocks.CINESTILL_800T
        // Below threshold -> zero glow
        val dim = Sensitometry.halationContribution(floatArrayOf(0.05f, 0.05f, 0.05f), stock, 1f)
        assertEquals(0f, dim[0], 1e-6f)
        assertEquals(0f, dim[1], 1e-6f)
        // Bright highlight -> red glow with tinted (smaller) green/blue and red core warmth.
        val bright = Sensitometry.halationContribution(floatArrayOf(1.5f, 1.5f, 1.5f), stock, 1f)
        assertTrue(bright[0] > bright[1] && bright[1] > bright[2] && bright[2] > 0f)
        // Halation obeys film-balance/exposure units: +1 EV equals doubling the linear input (x^2).
        val at0 = Sensitometry.halationContribution(floatArrayOf(0.8f, 0.8f, 0.8f), stock, 1f, exposureEv = 0f)
        val at1 = Sensitometry.halationContribution(floatArrayOf(0.8f, 0.8f, 0.8f), stock, 1f, exposureEv = 1f)
        assertTrue(at1[0] > at0[0])
    }

    @Test
    fun renderPixelSrgbCoversFullPipelineAndNegativeView() {
        val stock = FilmStocks.KODAK_EKTACHROME_E100
        val scanner = ScannerProfiles.NORITSU_HS1800
        val px = floatArrayOf(0.18f, 0.18f, 0.18f)
        val print = Sensitometry.renderPixelSrgb(px, stock, scanner, sceneCct = 5500, scannerWb = 0.65f, grainScale = 0.5f)
        val neg = Sensitometry.renderPixelSrgb(px, stock, scanner, sceneCct = 5500, scannerWb = 0.65f, grainScale = 0.5f, viewAsNegative = true)
        assertTrue(print.all { it.isFinite() && it in 0f..1f })
        assertTrue(neg.all { it.isFinite() && it in 0f..1f })
        // v0.39.2: lowering the scanner shadow-lift veil brought print and inspection views closer
        // at mid-grey (~0.03 sRGB apart for E-6), but the paths still diverge visibly.
        assertTrue("negative and print views must differ", print.zip(neg).any { (a, b) -> kotlin.math.abs(a - b) > 0.02f })
        // E-6 clear-base path keeps shadow detail: reversal floor is brighter than negative floor.
        val slideShadow = Sensitometry.stage2ToLinear(floatArrayOf(0f, 0f, 0f), stock, scanner)
        assertTrue(slideShadow[1] >= 0.009f) // ~10^-1.9 after REVERSAL_BASE_LIFT
        // Shadow inspection and print still differ strongly in the blacks.
        val printBlack = Sensitometry.renderPixelSrgb(floatArrayOf(0f, 0f, 0f), stock, scanner, sceneCct = 5500, scannerWb = 0.65f)
        val negBlack = Sensitometry.renderPixelSrgb(floatArrayOf(0f, 0f, 0f), stock, scanner, sceneCct = 5500, scannerWb = 0.65f, viewAsNegative = true)
        assertTrue("black views must differ", printBlack.zip(negBlack).any { (a, b) -> kotlin.math.abs(a - b) > 0.05f })
    }

    @Test
    fun interlayerInhibitionPreservesNeutralGreyAndCouplesAdjacentLayers() {
        // Neutral grey: every layer develops equally -> inhibition vector is zero for both polarities.
        val grey = floatArrayOf(0.5f, 0.5f, 0.5f)
        for (rev in listOf(false, true)) {
            val inh = Sensitometry.interlayerInhibition(grey, 1f, rev)
            for (c in 0..2) assertEquals(0f, inh[c], 1e-4f)
        }
        // Coupling matrix rows sum to 1.0; R-G couples strongly both ways, R-B weakly.
        for (row in 0..2) {
            val sum = (0..2).sumOf { Sensitometry.DIR_COUPLING[row * 3 + it].toDouble() }.toFloat()
            assertEquals(1f, sum, 1e-5f)
        }
        assertEquals(Sensitometry.DIR_COUPLING[1], Sensitometry.DIR_COUPLING[3], 0f)
        assertEquals(Sensitometry.DIR_COUPLING[2], Sensitometry.DIR_COUPLING[6], 0f)
        assertTrue(Sensitometry.DIR_COUPLING[1] > Sensitometry.DIR_COUPLING[2])
        // Red-heavy density: inhibitor released by red reaches green strongly (0.69) and blue weakly (0.31).
        val redHeavy = floatArrayOf(0.8f, 0.2f, 0.2f)
        val inh = Sensitometry.interlayerInhibition(redHeavy, 1f, false)
        assertEquals(0f, inh.sum(), 1e-4f)
        assertTrue("green layer must be inhibited most: ${inh[1]}", inh[1] > 0f)
        assertTrue("red layer must be inhibited least: ${inh[0]} vs ${inh[2]}", inh[0] < inh[2] && inh[2] < inh[1])
        val h = floatArrayOf(0.18f, 0.18f, 0.18f)
        val neg = Sensitometry.inhibitedExposure(h, inh, false)
        assertTrue("negative: inhibited layers lose exposure", neg[1] < h[1] && neg[0] > h[0] && neg[0] > neg[2])
        val rev = Sensitometry.inhibitedExposure(h, inh, true)
        assertTrue("reversal: inhibited layers gain exposure", rev[1] > h[1] && rev[0] < h[0] && rev[0] < rev[2])
        // DIR strength 0 disables inhibition entirely.
        val off = Sensitometry.interlayerInhibition(redHeavy, 0f, false)
        for (c in 0..2) assertEquals(0f, off[c], 1e-6f)
    }

    @Test
    fun dyeUnmixDensityKeepsNeutralGreyAndSeparatesOverlappingDyes() {
        // Every row of the coupler unmix matrix sums to 1 -> neutral density is an exact fixed point.
        for (row in 0..2) {
            val sum = (0..2).sumOf { Sensitometry.C41_COUPLER_UNMIX[row * 3 + it].toDouble() }.toFloat()
            assertEquals(1f, sum, 1e-4f)
        }
        val neutral = floatArrayOf(0.4f, 0.4f, 0.4f)
        val fixed = Sensitometry.dyeUnmixDensity(neutral)
        for (c in 0..2) assertEquals(neutral[c], fixed[c], 1e-5f)
        // Overlapping dyes: unmix widens apparent density separation while staying inside [0, 1].
        val mixed = floatArrayOf(0.9f, 0.1f, 0.1f)
        val unmixed = Sensitometry.dyeUnmixDensity(mixed)
        assertTrue(unmixed.all { it in 0f..1f })
        assertTrue("spread should increase: $unmixed", unmixed.max() - unmixed.min() > mixed.max() - mixed.min() + 0.1f)
        assertTrue(unmixed[0] > mixed[0] && unmixed[1] < mixed[1] && unmixed[2] < mixed[2])
        assertTrue(Sensitometry.DYE_UNMIX_STRENGTH in 0.01f..1f)
    }

    @Test
    fun shaderInterpolatesDirAndDyeUnmixConstants() {
        val src = FilmShaders.SILVER_EMULSION_FRAG
        assertTrue(src.contains("float k = dirStrength * ${Sensitometry.DIR_INHIBITION_GAIN};"))
        assertTrue(src.contains("mix(d, u, ${Sensitometry.DYE_UNMIX_STRENGTH})"))
        assertTrue(src.contains("interlayerInhibitedExposure(H, normD, uDirStrength)"))
        assertTrue(src.contains("dyeUnmixDensity(clamp(printD, vec3(0.0), vec3(1.0)))"))
        assertTrue("grain chroma taper uses meanD but shader never declared it",
            src.contains("float meanD = (normD.r + normD.g + normD.b) * 0.333333;"))
        for (i in Sensitometry.DIR_COUPLING.indices) {
            assertTrue("coupling[$i] missing from shader", src.contains(Sensitometry.DIR_COUPLING[i].toString()))
        }
    }

    @Test
    fun everyLabRecipeKeepsMidtonesInRange() {
        for (recipe in LabRecipes.ALL) {
            val s = recipe.settings
            val sc = s.scanner
            for (ch in 0..2) {
                val mid = Sensitometry.renderChannelSrgb(
                    0.18f, s.stock, sc, ch,
                    exposureEv = s.exposureEv,
                    push = s.chemicalPushStops,
                    printContrast = s.printContrast
                )
                assertTrue("${recipe.id} ch$ch mid-grey = $mid", mid in 0.12f..0.58f)
                val white = Sensitometry.renderChannelSrgb(
                    1.0f, s.stock, sc, ch,
                    exposureEv = s.exposureEv,
                    push = s.chemicalPushStops,
                    printContrast = s.printContrast
                )
                assertTrue("${recipe.id} ch$ch white = $white", white > 0.88f)
            }
        }
    }
}
