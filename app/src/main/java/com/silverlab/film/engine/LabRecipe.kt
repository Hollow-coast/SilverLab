package com.silverlab.film.engine

/**
 * Curated ready-made darkroom recipes combining a specific datasheet FilmStock,
 * Lab Scanner / Optical Paper, and optimal exposure / push / grain / halation chemistry.
 */
data class LabRecipe(
    val id: String,
    val name: String,
    val tag: String,
    val description: String,
    val settings: DevelopmentSettings
)

object LabRecipes {

    val PORTRA_DAYLIGHT_GOLD = LabRecipe(
        id = "portra_daylight_gold",
        name = "Portra Daylight Lab",
        tag = "PORTRAIT • SKIN",
        description = "Portra 400 (+0.3 EV overexposed, as labs recommend) scanned on Fuji Frontier SP-3000.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_PORTRA_400,
            scanner = ScannerProfiles.FRONTIER_SP3000,
            exposureEv = 0.25f,
            chemicalPushStops = 0.0f,
            grainScale = 0.85f,
            halationScale = 0.75f,
            printContrast = 1.04f,
            chromaDenoise = 0.88f
        )
    )

    val NIGHT_NEON_HALATION = LabRecipe(
        id = "night_neon_halation",
        name = "Night Neon 800T",
        tag = "NIGHT • HALATION",
        description = "CineStill 800T pushed +0.5 stop on Noritsu HS-1800: open shadows & 630nm red glow.",
        settings = DevelopmentSettings(
            stock = FilmStocks.CINESTILL_800T,
            scanner = ScannerProfiles.NORITSU_HS1800,
            exposureEv = 0.0f,
            chemicalPushStops = 0.4f,
            grainScale = 0.90f,
            halationScale = 1.30f,
            printContrast = 1.08f,
            chromaDenoise = 0.92f
        )
    )

    val HOLLYWOOD_ECN2_PRINT = LabRecipe(
        id = "hollywood_ecn2_print",
        name = "Hollywood 35mm Print",
        tag = "CINEMA • ECN-2",
        description = "Kodak Vision3 500T (5219) printed optically on Kodak Endura RA-4: deep blacks, soft highlights.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_VISION3_500T,
            scanner = ScannerProfiles.KODAK_ENDURA_RA4,
            exposureEv = 0.15f,
            chemicalPushStops = 0.0f,
            grainScale = 0.80f,
            halationScale = 0.60f,
            printContrast = 1.12f,
            chromaDenoise = 0.90f
        )
    )

    val STREET_GRIT_1600 = LabRecipe(
        id = "street_grit_1600",
        name = "Street Grit EI 1600",
        tag = "B&W • +1.5 PUSH",
        description = "Kodak Tri-X 400 pushed in D-76 on Ilford Multigrade FB: deep silver blacks & organic clumps.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_TRIX_400,
            scanner = ScannerProfiles.ILFORD_MULTIGRADE_FB,
            exposureEv = 0.05f,
            chemicalPushStops = 1.4f,
            grainScale = 0.95f,
            halationScale = 0.75f,
            printContrast = 1.06f,
            chromaDenoise = 0.88f
        )
    )

    val GOLDEN_90S_SUMMER = LabRecipe(
        id = "golden_90s_summer",
        name = "Golden 90s Point & Shoot",
        tag = "WARM • NOSTALGIA",
        description = "Kodak Gold 200 on Frontier SP-3000: warm golden highlights, punchy reds, deep cool shadows.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_GOLD_200,
            scanner = ScannerProfiles.FRONTIER_SP3000,
            exposureEv = 0.20f,
            chemicalPushStops = 0.0f,
            grainScale = 0.85f,
            halationScale = 0.85f,
            printContrast = 1.06f,
            chromaDenoise = 0.88f
        )
    )

    val TOKYO_EMERALD = LabRecipe(
        id = "tokyo_emerald",
        name = "Tokyo Emerald 400",
        tag = "FUJI • GREENS",
        description = "Fujifilm Superia 400 (4th cyan layer) on Frontier SP-3000: lush greens & cyan shadow split.",
        settings = DevelopmentSettings(
            stock = FilmStocks.FUJI_SUPERIA_400,
            scanner = ScannerProfiles.FRONTIER_SP3000,
            exposureEv = 0.15f,
            chemicalPushStops = 0.0f,
            grainScale = 0.85f,
            halationScale = 0.75f,
            printContrast = 1.06f,
            chromaDenoise = 0.88f
        )
    )

    val FINE_ART_SILVER = LabRecipe(
        id = "fine_art_silver",
        name = "Fine-Art Studio B&W",
        tag = "B&W • MICRO-FINE",
        description = "Fujifilm Acros 100 II on Ilford Multigrade FB Warmtone: silky tonal scale & ultra-fine T-grain.",
        settings = DevelopmentSettings(
            stock = FilmStocks.FUJI_ACROS_100_II,
            scanner = ScannerProfiles.ILFORD_MULTIGRADE_FB,
            exposureEv = 0.10f,
            chemicalPushStops = 0.0f,
            grainScale = 0.75f,
            halationScale = 0.50f,
            printContrast = 1.10f,
            chromaDenoise = 0.85f
        )
    )

    val NATGEO_SLIDE = LabRecipe(
        id = "natgeo_slide",
        name = "E-6 Reversal Slide",
        tag = "SLIDE • VIVID",
        description = "Kodak Ektachrome E100 scanned clean on Noritsu HS-1800: rich transparency saturation & pure blacks.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_EKTACHROME_E100,
            scanner = ScannerProfiles.NORITSU_HS1800,
            exposureEv = 0.0f,
            chemicalPushStops = 0.0f,
            grainScale = 0.70f,
            halationScale = 0.45f,
            printContrast = 1.12f,
            chromaDenoise = 0.90f
        )
    )

    val ALL = listOf(
        PORTRA_DAYLIGHT_GOLD,
        NIGHT_NEON_HALATION,
        HOLLYWOOD_ECN2_PRINT,
        STREET_GRIT_1600,
        GOLDEN_90S_SUMMER,
        TOKYO_EMERALD,
        FINE_ART_SILVER,
        NATGEO_SLIDE
    )
}
