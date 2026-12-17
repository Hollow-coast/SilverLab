package com.silverlab.film.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmStockTest {

    @Test
    fun foundationRecipesMatchFavorites() {
        val favorites = FilmStocks.DARKROOM_FAVORITES
        assertEquals(listOf("portra400","ektar100","vision500t","velvia50","hp5plus400","tmax100"),
            favorites.map { it.profileId })
        assertEquals(favorites, LabRecipes.FOUNDATION.map { it.settings.stock })
        for (recipe in LabRecipes.FOUNDATION) with(recipe.settings) {
            assertEquals(GrainMode.PHYSICAL, grainMode)
            assertEquals(1f, grainScale, 0f)
            assertEquals(0f, exposureEv, 0f)
            assertEquals(0f, chemicalPushStops, 0f)
            assertFalse(ultraHdrEnabled || vintageLensEnabled || outputLutId != null)
        }
    }

    @Test
    fun identifiersAreUniqueAcrossCatalogues() {
        assertEquals(FilmStocks.ALL.size, FilmStocks.ALL.map { it.id }.distinct().size)
        assertEquals(ScannerProfiles.ALL.size, ScannerProfiles.ALL.map { it.id }.distinct().size)
        assertEquals(LabRecipes.ALL.size, LabRecipes.ALL.map { it.id }.distinct().size)
        assertTrue(FilmStocks.ALL.size >= 10)
        assertTrue(ScannerProfiles.ALL.size >= 5)
        assertTrue(LabRecipes.ALL.size >= 8)
    }

    @Test
    fun stockParametersArePhysicallySane() {
        for (s in FilmStocks.ALL) {
            assertTrue("${s.id}: Dmax must exceed Dmin", s.dMaxR > s.dMinR && s.dMaxG > s.dMinG && s.dMaxB > s.dMinB)
            assertTrue("${s.id}: gamma", s.gammaR in 0.3f..1.2f && s.gammaG in 0.3f..1.2f && s.gammaB in 0.3f..1.2f)
            assertTrue("${s.id}: ISO", s.isoRating in 25..3200)
            assertTrue("${s.id}: RMS", s.rmsGranularity in 4..30)
            assertTrue("${s.id}: grainStrength", s.grainStrength in 0.01f..0.6f)
            assertTrue("${s.id}: crystalRadius", s.crystalRadius in 0.3f..2.5f)
            assertTrue("${s.id}: clumping", s.crystalClumping in 0f..1f)
            assertTrue("${s.id}: toe/shoulder", s.toeSoftness in 0f..1f && s.shoulderSoftness in 0f..1f)
            assertTrue("${s.id}: halation", s.halationStrength in 0f..1.5f && s.halationThreshold in 0.5f..1f)
            if (!s.isMonochrome) {
                assertTrue("${s.id}: dyeSaturation", s.dyeSaturation in 0.5f..1.5f)
            }
            assertEquals("${s.id}: spectral matrix", 9, s.spectralMatrix.size)
            assertTrue("${s.id}: spectral matrix finite", s.spectralMatrix.all { it.isFinite() })
            if (s.isMonochrome) {
                // On B&W stocks this field drives developer-exhaustion edge acutance, not colour couplers
                assertTrue("${s.id}: mono edge acutance", s.dirCouplerStrength in 0.05f..0.35f)
                assertFalse("${s.id}: mono stock is never reversal", s.isReversal)
            } else {
                assertTrue("${s.id}: DIR coupler", s.dirCouplerStrength in 0.15f..0.6f)
            }
        }
    }

    @Test
    fun reversalStocksAreClearBaseSlides() {
        // v0.41 / roadmap 1.1: four reversal stocks (E-6 + K-14 modelled as E-6).
        val expected = setOf(
            "kodak_ektachrome_e100", "fuji_velvia_50", "fuji_provia_100f", "kodachrome_64"
        )
        val reversals = FilmStocks.ALL.filter { it.isReversal }
        assertEquals(expected, reversals.map { it.id }.toSet())
        assertEquals(expected.size, reversals.size)
        for (stock in reversals) {
            // Slide base is clear: no orange mask, and dyes reach higher density than a negative.
            assertTrue("${stock.id}: clear slide base", stock.dMinR < 0.3f && stock.dMinG < 0.3f && stock.dMinB < 0.3f)
            assertTrue("${stock.id}: slide Dmax", stock.dMaxG > 3.0f)
        }
    }

    @Test
    fun scannerProfilesAreSane() {
        for (p in ScannerProfiles.ALL) {
            assertTrue("${p.id}: paperGamma", p.paperGamma in 0.6f..1.6f)
            assertTrue("${p.id}: shoulderRoll", p.shoulderRoll in 0f..1f)
            assertTrue("${p.id}: blackPointCrush", p.blackPointCrush in 0f..0.2f)
            assertTrue("${p.id}: shadowLift", p.shadowLift in 0f..0.1f)
            assertTrue("${p.id}: saturationBoost", p.saturationBoost in 0.5f..1.5f)
            assertTrue("${p.id}: microAcutance", p.microAcutance in 0f..1f)
            assertEquals("${p.id}: colorMatrix", 9, p.colorMatrix.size)
            assertTrue("${p.id}: paper white", p.paperWhiteR in 0.9f..1.05f && p.paperWhiteG in 0.9f..1.05f && p.paperWhiteB in 0.9f..1.05f)
        }
        assertSame(ScannerProfiles.FRONTIER_SP3000, ScannerProfiles.byId("does_not_exist"))
        assertSame(FilmStocks.KODAK_PORTRA_400, FilmStocks.byId("does_not_exist"))
    }

    @Test
    fun labRecipesReferenceCatalogueEntriesAndValidRanges() {
        for (recipe in LabRecipes.ALL) {
            val s = recipe.settings
            assertTrue("${recipe.id}: stock not in catalogue", FilmStocks.ALL.any { it === s.stock })
            assertTrue("${recipe.id}: scanner not in catalogue", ScannerProfiles.ALL.any { it === s.scanner })
            assertTrue("${recipe.id}: exposureEv", s.exposureEv in -2.5f..2.5f)
            assertTrue("${recipe.id}: push", s.chemicalPushStops in -1.5f..3.0f)
            assertTrue("${recipe.id}: grainScale", s.grainScale in 0f..2f)
            assertTrue("${recipe.id}: halationScale", s.halationScale in 0f..2f)
            assertTrue("${recipe.id}: printContrast", s.printContrast in 0.65f..1.45f)
            assertTrue("${recipe.id}: chromaDenoise", s.chromaDenoise in 0f..1f)
            assertFalse("${recipe.id}: recipes open as positive print", s.viewAsNegative)
            assertTrue(recipe.name.isNotBlank() && recipe.tag.isNotBlank() && recipe.description.isNotBlank())
        }
    }

    @Test
    fun defaultDevelopmentSettingsStartAtZeroExposureBias() {
        // Audit P0 #2: no hidden +0.2 EV exposure bias in the defaults.
        assertEquals(0f, DevelopmentSettings().exposureEv, 0f)
    }

    @Test
    fun datasheetFilmBalanceAndGateFormatAreModelled() {
        assertEquals(5500, FilmStocks.KODAK_PORTRA_400.balanceCct)
        assertEquals(3200, FilmStocks.KODAK_VISION3_500T.balanceCct)
        assertEquals(3200, FilmStocks.CINESTILL_800T.balanceCct)
        assertTrue(FilmStocks.KODAK_VISION3_500T.subtitle.contains("3200K"))

        val defaults = DevelopmentSettings()
        assertEquals(FilmFormat.FULL_35, defaults.filmFormat)
        assertEquals(0.38f, defaults.scannerWb, 0f)

        assertEquals(1f, FilmFormat.FULL_35.grainCellsScale, 1e-5f)
        assertTrue(FilmFormat.HALF_FRAME.grainCellsScale < 1f)
        assertEquals(56f / 24f, FilmFormat.SQUARE_120.grainCellsScale, 1e-5f)
        assertTrue(FilmFormat.LARGE_45.grainCellsScale > FilmFormat.MEDIUM_67.grainCellsScale)
    }

    @Test fun diffuseGranularityReferences() {
        val expected = mapOf("fuji_superia_200" to 4, "fuji_superia_400" to 4, "fuji_pro_400h" to 4,
            "kodak_tmax_100" to 8, "kodak_trix_400" to 17, "fuji_provia_100f" to 8,
            "fuji_velvia_50" to 9, "kodachrome_64" to 10, "kodak_ektachrome_e100" to 8)
        for ((id,value) in expected) {
            val stock = FilmStocks.ALL.single { it.id == id }
            assertTrue(id, stock.rmsGranularity == value)
            if (value == 4) assertTrue(id, stock.grainStrength in 0.01f..0.02f)
        }
    }
}
