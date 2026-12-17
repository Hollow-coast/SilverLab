package com.silverlab.film.engine

/**
 * Curated ready-made darkroom recipes (v0.41) updated for SilverLab's modern physical pipeline:
 *  - Sampled Fotufilm H&D profiles (SLFP) + Pocket Spektra C1+C2 optical paper / 2383 cinema LUTs
 *  - Post-sRGB 33^3 tetrahedral Spectral 3D LUTs (Jan Lohse MIT / spektrafilm) & 7-EV Latent tables
 *  - Vulkan 1.1 Compute 2D FFT substrate halation + 64-ray Sobol/R2 3D AgX grain + DIR Eberhard
 *  - Vintage 35mm Lens optics (cos^4 falloff & lateral CA) + Android 14+ Ultra HDR OLED Gainmap
 */
data class LabRecipe(
    val id: String,
    val name: String,
    val tag: String,
    val description: String,
    val settings: DevelopmentSettings,
    val tagRu: String = tag,
    val descriptionRu: String = description
) {
    fun displayTag(isRussian: Boolean): String = if (isRussian) tagRu else tag
    fun displayDescription(isRussian: Boolean): String = if (isRussian) descriptionRu else description
}

object LabRecipes {

    val PORTRA_DAYLIGHT_GOLD = LabRecipe(
        id = "portra_daylight_gold",
        name = "Portra Daylight Lab",
        tag = "PORTRAIT • RA-4 LUT",
        tagRu = "ПОРТРЕТ • RA-4 LUT",
        description = "Portra 400 (+0.25 EV) printed through sampled Kodak Endura Premier C1+C2 paper LUT + Ultra HDR.",
        descriptionRu = "Portra 400 (+0.25 EV), печать через табличный LUT бумаги Kodak Endura Premier (C1+C2) + Ultra HDR.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_PORTRA_400,
            scanner = ScannerProfiles.KODAK_ENDURA_PREMIER_LUT,
            exposureEv = 0.25f,
            chemicalPushStops = 0.0f,
            grainScale = 0.82f,
            halationScale = 0.72f,
            printContrast = 1.02f,
            chromaDenoise = 0.86f,
            scannerWb = 0.40f,
            outputLutId = null,
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val NIGHT_NEON_HALATION = LabRecipe(
        id = "night_neon_halation",
        name = "Night Neon 800T",
        tag = "HALATION • CINE 800T",
        tagRu = "ГАЛЯЦИЯ • CINE 800T",
        description = "CineStill 800T (+0.4 push) on Noritsu HS-1800: strong red substrate halation glow & Ultra HDR.",
        descriptionRu = "CineStill 800T (пуш +0.4) на Noritsu HS-1800: выраженная красная галяция подложки и свечение Ultra HDR.",
        settings = DevelopmentSettings(
            stock = FilmStocks.CINESTILL_800T,
            scanner = ScannerProfiles.NORITSU_HS1800,
            exposureEv = 0.0f,
            chemicalPushStops = 0.4f,
            grainScale = 0.88f,
            halationScale = 1.35f,
            printContrast = 1.06f,
            chromaDenoise = 0.90f,
            scannerWb = 0.30f,
            outputLutId = null,
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val HOLLYWOOD_ECN2_PRINT = LabRecipe(
        id = "hollywood_ecn2_print",
        name = "Hollywood 2383 Print",
        tag = "ECN-2 • 2383 LUT",
        tagRu = "КИНО • 2383 LUT",
        description = "Vision3 500T (5219) through sampled Kodak 2383 Cinema Print C1+C2 LUT + Vintage 35mm lens falloff.",
        descriptionRu = "Киноплёнка Vision3 500T через табличный кинопринт Kodak 2383 (C1+C2 LUT) + винтажная 35-мм оптика.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_VISION3_500T,
            scanner = ScannerProfiles.KODAK_2383_LUT,
            exposureEv = 0.20f,
            chemicalPushStops = 0.0f,
            grainScale = 0.78f,
            halationScale = 0.65f,
            printContrast = 0.95f,
            chromaDenoise = 0.88f,
            scannerWb = 0.35f,
            outputLutId = null,
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val STUDIO_PORTRA_160 = LabRecipe(
        id = "studio_portra_160",
        name = "Editorial Portra 160",
        tag = "FINE SKIN • 3D LUT",
        tagRu = "СТУДИЯ • 3D LUT",
        description = "Portra 160 on Noritsu HS-1800 + Spectral Portra Endura 33³ tetrahedral LUT: micro-fine grain & pastel skin.",
        descriptionRu = "Portra 160 на Noritsu HS-1800 + спектральный 33³ LUT Portra Endura: сверхмелкое зерно и чистый скинтон.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_PORTRA_160,
            scanner = ScannerProfiles.NORITSU_HS1800,
            exposureEv = 0.20f,
            chemicalPushStops = 0.0f,
            grainScale = 0.72f,
            halationScale = 0.55f,
            printContrast = 1.03f,
            chromaDenoise = 0.86f,
            scannerWb = 0.42f,
            outputLutId = "olut_P06_sl",
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val GOLDEN_90S_SUMMER = LabRecipe(
        id = "golden_90s_summer",
        name = "Golden 90s Compact",
        tag = "WARM • VINTAGE 35MM",
        tagRu = "90-Е • 35ММ ЛИНЗА",
        description = "Kodak Gold 200 through sampled Portra Endura C1+C2 LUT + Vintage 35mm lens vignette & warm highlights.",
        descriptionRu = "Kodak Gold 200 через бумажный LUT Portra Endura + винтажный 35-мм объектив и тёплые золотистые света.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_GOLD_200,
            scanner = ScannerProfiles.KODAK_PORTRA_ENDURA_LUT,
            exposureEv = 0.20f,
            chemicalPushStops = 0.0f,
            grainScale = 0.88f,
            halationScale = 0.88f,
            printContrast = 1.05f,
            chromaDenoise = 0.86f,
            scannerWb = 0.35f,
            outputLutId = null,
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val TOKYO_EMERALD = LabRecipe(
        id = "tokyo_emerald",
        name = "Tokyo Emerald 400",
        tag = "FUJI • CRYSTAL DPII",
        tagRu = "FUJI • CRYSTAL DPII",
        description = "Superia X-TRA 400 on Frontier SP-3000 + Fuji Crystal Archive DPII 33³ LUT: emerald greens & cool shadows.",
        descriptionRu = "Superia X-TRA 400 на Frontier SP-3000 + 33³ LUT бумаги Fuji Crystal Archive DPII: изумрудная зелень.",
        settings = DevelopmentSettings(
            stock = FilmStocks.FUJI_SUPERIA_400,
            scanner = ScannerProfiles.FRONTIER_SP3000,
            exposureEv = 0.15f,
            chemicalPushStops = 0.0f,
            grainScale = 0.85f,
            halationScale = 0.75f,
            printContrast = 1.04f,
            chromaDenoise = 0.88f,
            scannerWb = 0.38f,
            outputLutId = "olut_D12_sl",
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val STREET_GRIT_1600 = LabRecipe(
        id = "street_grit_1600",
        name = "Street Grit EI 1600",
        tag = "B&W • +1.4 PUSH",
        tagRu = "Ч/Б • ПУШ +1.4",
        description = "Tri-X 400 pushed +1.4 in D-76 on Ilford Multigrade FB + Polymax Grade 2 LUT & Vintage 35mm optics.",
        descriptionRu = "Tri-X 400 с пушем +1.4 в D-76 на Ilford Multigrade FB + LUT Polymax Grade 2 и 35-мм оптика.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_TRIX_400,
            scanner = ScannerProfiles.ILFORD_MULTIGRADE_FB,
            exposureEv = 0.05f,
            chemicalPushStops = 1.4f,
            grainScale = 0.96f,
            halationScale = 0.75f,
            printContrast = 1.06f,
            chromaDenoise = 0.88f,
            scannerWb = 0.38f,
            outputLutId = "olut_B18_sl",
            ultraHdrEnabled = false,
            vintageLensEnabled = true
        )
    )

    val FINE_ART_SILVER = LabRecipe(
        id = "fine_art_silver",
        name = "Fine-Art Acros II",
        tag = "B&W • SUPER-FINE",
        tagRu = "Ч/Б • МИКРОЗЕРНО",
        description = "Fujifilm Neopan Acros 100 II on Ilford Multigrade FB: 64-ray Sobol T-grain & DIR Eberhard acutance.",
        descriptionRu = "Fujifilm Acros 100 II на бумаге Ilford Multigrade FB: сверхтонкое 64-лучевое зерно и резкость Эберхарда.",
        settings = DevelopmentSettings(
            stock = FilmStocks.FUJI_ACROS_100_II,
            scanner = ScannerProfiles.ILFORD_MULTIGRADE_FB,
            exposureEv = 0.10f,
            chemicalPushStops = 0.0f,
            grainScale = 0.72f,
            halationScale = 0.48f,
            printContrast = 1.08f,
            chromaDenoise = 0.85f,
            scannerWb = 0.38f,
            outputLutId = null,
            ultraHdrEnabled = false,
            vintageLensEnabled = false
        )
    )

    val NATGEO_SLIDE = LabRecipe(
        id = "natgeo_slide",
        name = "E-6 Projector Slide",
        tag = "SLIDE • ULTRA HDR",
        tagRu = "СЛАЙД • ULTRA HDR",
        description = "Ektachrome E100 + Spectral 100D 33³ LUT & Ultra HDR Gainmap: slide-projector brilliance on OLED.",
        descriptionRu = "Слайд Ektachrome E100 + спектральный 33³ LUT 100D и Ultra HDR: свечение диапроектора на OLED-экране.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_EKTACHROME_E100,
            scanner = ScannerProfiles.NORITSU_HS1800,
            exposureEv = 0.0f,
            chemicalPushStops = 0.0f,
            grainScale = 0.68f,
            halationScale = 0.45f,
            printContrast = 1.10f,
            chromaDenoise = 0.90f,
            scannerWb = 0.45f,
            outputLutId = "olut_S11_sl",
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val KODACHROME_ARCHIVE = LabRecipe(
        id = "kodachrome_archive",
        name = "Kodachrome 64 Archive",
        tag = "7-EV LATENT • K-14",
        tagRu = "7-EV ТАБЛИЦА • K-14",
        description = "E100 reversal base graded through 7-EV Kodachrome 64 latent dye table + Vintage 35mm optics.",
        descriptionRu = "Позитивная база с 7-EV спектральной таблицей красителей Kodachrome 64 (K-14) и винтажной 35-мм линзой.",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_EKTACHROME_E100,
            scanner = ScannerProfiles.NORITSU_HS1800,
            exposureEv = 0.0f,
            chemicalPushStops = 0.0f,
            grainScale = 0.75f,
            halationScale = 0.42f,
            printContrast = 1.08f,
            chromaDenoise = 0.88f,
            scannerWb = 0.38f,
            outputLutId = "latent:kodachrome64",
            grainMode = GrainMode.TABLE,
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    /** v0.41 / roadmap 1.1: new stocks bound to their 7-EV latent spectral tables. */
    val PORTRA800_LATENT_ARCHIVE = LabRecipe(
        id = "portra800_latent_archive",
        name = "Portra 800 Latent Archive",
        tag = "7-EV LATENT • PORTRA 800",
        tagRu = "7-EV ТАБЛИЦА • PORTRA 800",
        description = "Kodak Portra 800 through the 7-EV latent dye table baked from spektrafilm (CC BY-SA 4.0).",
        descriptionRu = "Kodak Portra 800 через 7-EV таблицу красителей spektrafilm (CC BY-SA 4.0).",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_PORTRA_800,
            scanner = ScannerProfiles.FRONTIER_SP3000,
            exposureEv = 0.0f,
            chemicalPushStops = 0.0f,
            grainScale = 0.82f,
            halationScale = 0.70f,
            printContrast = 1.06f,
            chromaDenoise = 0.86f,
            scannerWb = 0.38f,
            outputLutId = "latent:portrait800",
            grainMode = GrainMode.TABLE,
            ultraHdrEnabled = true,
            vintageLensEnabled = true
        )
    )

    val EKTAR100_LATENT_VIVID = LabRecipe(
        id = "ektar100_latent_vivid",
        name = "Ektar 100 Latent Vivid",
        tag = "7-EV LATENT • EKTAR 100",
        tagRu = "7-EV ТАБЛИЦА • EKTAR 100",
        description = "Kodak Ektar 100 through the 7-EV latent dye table baked from spektrafilm (CC BY-SA 4.0).",
        descriptionRu = "Kodak Ektar 100 через 7-EV таблицу красителей spektrafilm (CC BY-SA 4.0).",
        settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_EKTAR_100,
            scanner = ScannerProfiles.FRONTIER_SP3000,
            exposureEv = 0.0f,
            chemicalPushStops = 0.0f,
            grainScale = 0.62f,
            halationScale = 0.45f,
            printContrast = 1.10f,
            chromaDenoise = 0.90f,
            scannerWb = 0.38f,
            outputLutId = "latent:ekstar100",
            grainMode = GrainMode.TABLE,
            ultraHdrEnabled = false,
            vintageLensEnabled = true
        )
    )

    // Common presentation for side-by-side comparisons, separate from creative prints.
    val FOUNDATION = FilmStocks.DARKROOM_FAVORITES.map { stock ->
        val scanner = if (stock.isMonochrome) ScannerProfiles.ILFORD_MULTIGRADE_FB
                      else ScannerProfiles.NORITSU_HS1800
        LabRecipe(
            id = "foundation_${stock.profileId}",
            name = stock.name.substringAfter(" "),
            tag = "★ BASE • ${stock.process}",
            tagRu = "★ БАЗА • ${stock.process}",
            description = "${stock.name} · ${scanner.name} · 35 mm, 0 EV, standard development, physical grain, no vintage lens.",
            descriptionRu = "${stock.name} · ${scanner.name} · 35 мм, 0 EV, штатная проявка, физическое зерно, без винтажной оптики.",
            settings = DevelopmentSettings(
                stock = stock, scanner = scanner, grainScale = 1f, halationScale = 1f,
                printContrast = 1f, scannerWb = 0f, grainMode = GrainMode.PHYSICAL,
                vintageLensEnabled = false, ultraHdrEnabled = false
            )
        )
    }

    val CREATIVE = listOf(
        PORTRA_DAYLIGHT_GOLD,
        NIGHT_NEON_HALATION,
        HOLLYWOOD_ECN2_PRINT,
        STUDIO_PORTRA_160,
        GOLDEN_90S_SUMMER,
        TOKYO_EMERALD,
        STREET_GRIT_1600,
        FINE_ART_SILVER,
        NATGEO_SLIDE,
        KODACHROME_ARCHIVE,
        PORTRA800_LATENT_ARCHIVE,
        EKTAR100_LATENT_VIVID
    )
    val ALL = CREATIVE + FOUNDATION
}
