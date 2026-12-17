package com.silverlab.film.engine

/**
 * Models the second half of the physical analog pipeline (Negative -> Positive):
 * either an optical darkroom photographic paper (RA-4 / Silver-Gelatin) or a commercial lab scanner
 * (Fuji Frontier SP-3000 / Noritsu HS-1800 / Cineon Log DI).
 */
data class ScannerProfile(
    val id: String,
    val name: String,
    val subtitle: String,
    val category: String, // "LAB SCANNER", "OPTICAL PAPER", "CINEMA DI"
    // Tone curve & dynamic range parameters
    val paperGamma: Float,       // Steepness of print/scanner inversion curve
    val shoulderRoll: Float,     // Highlight white-point roll-off (0 = crisp digital, 1 = soft optical paper)
    val blackPointCrush: Float,  // Shadow Dmax depth / black point anchor
    val shadowLift: Float,       // Base fog / scanner shadow floor lift (e.g. Cineon log or Noritsu open shadows)
    // 3x3 Color Calibration Matrix (simulates scanner CCD dichroic filters or RA-4 paper dye primaries)
    val colorMatrix: FloatArray,
    // Split-toning character of scanner LUT / optical paper base
    val shadowSplitR: Float,
    val shadowSplitG: Float,
    val shadowSplitB: Float,
    val midtoneWarmthR: Float,
    val midtoneWarmthG: Float,
    val midtoneWarmthB: Float,
    val paperWhiteR: Float,
    val paperWhiteG: Float,
    val paperWhiteB: Float,
    val saturationBoost: Float,
    val microAcutance: Float,    // Subtle CCD scanner sharpening vs soft optical enlarger lens
    // v3.4: optional sampled paper/output LUT stage (spektrafilm-derived data, CC BY-SA 4.0).
    // The LUT pair is applied only when stock.id == lutStockId and both assets are present;
    // otherwise the analytic fields above are used as a fallback.
    val lutStockId: String? = null,
    val c1Asset: String? = null,
    val c2Asset: String? = null,
    // v3.5: optional Status M / print-density crosstalk metadata & honest calibration provenance
    // (inspired by DiVERE-Negative MIT / NegICC methodology; never claims universal lab calibration).
    val densityMatrix: FloatArray? = null,
    val paperCurveId: String? = null,
    val calibrationNote: String? = null
) {
    val lutCapable: Boolean get() = lutStockId != null && c1Asset != null && c2Asset != null
}

object ScannerProfiles {

    val FRONTIER_SP3000 = ScannerProfile(
        id = "frontier_sp3000",
        name = "Fuji Frontier SP-3000",
        subtitle = "Punchy S-Curve • Cool Shadows • Golden Skin",
        category = "LAB SCANNER",
        paperGamma = 1.24f,
        shoulderRoll = 0.34f,
        blackPointCrush = 0.035f,
        // v0.39.2 audit: 0.005 added a visible grey veil on night scenes; 0.003 keeps the cool
        // Frontier shadow toe without washing blacks.
        shadowLift = 0.003f,
        // Frontier CCD color matrix: vibrant reds/yellows, rich emerald greens
        colorMatrix = floatArrayOf(
            1.08f, -0.05f, -0.03f,
            -0.03f, 1.06f, -0.03f,
            -0.04f, -0.06f, 1.10f
        ),
        // Characteristic Frontier cool/cyan shadow cast
        shadowSplitR = -0.022f,
        shadowSplitG = 0.008f,
        shadowSplitB = 0.028f,
        // Warm golden-amber skin midtones
        midtoneWarmthR = 0.024f,
        midtoneWarmthG = 0.012f,
        midtoneWarmthB = -0.018f,
        paperWhiteR = 1.00f,
        paperWhiteG = 0.995f,
        paperWhiteB = 0.985f,
        saturationBoost = 1.14f,
        microAcutance = 0.28f,
        densityMatrix = floatArrayOf(
            1.06f, -0.04f, -0.02f,
            -0.02f, 1.05f, -0.03f,
            -0.03f, -0.05f, 1.08f
        ),
        paperCurveId = "analytic_frontier_s_curve",
        calibrationNote = "Analytic Frontier-inspired Status M density model; not a per-unit lab scanner calibration."
    )

    val NORITSU_HS1800 = ScannerProfile(
        id = "noritsu_hs1800",
        name = "Noritsu HS-1800",
        subtitle = "Open Shadows • Wide Latitude • Neutral-Peach Skin",
        category = "LAB SCANNER",
        paperGamma = 1.04f,
        shoulderRoll = 0.44f,
        blackPointCrush = 0.010f,
        // v0.39.2 audit: 0.018 linear lifted every black to ~sRGB 0.145 (milky/faded midnight
        // scenes). 0.006 keeps the open Noritsu shadow floor at a realistic ~sRGB 0.08.
        shadowLift = 0.006f,
        // Neutral high-fidelity Noritsu LED illumination matrix
        colorMatrix = floatArrayOf(
            1.02f, -0.01f, -0.01f,
            -0.01f, 1.02f, -0.01f,
            -0.01f, -0.02f, 1.03f
        ),
        // Open neutral/slightly greenish-muted deep shadow floor typical of Noritsu
        shadowSplitR = -0.006f,
        shadowSplitG = 0.008f,
        shadowSplitB = 0.002f,
        // Subtle peach/pink skin midtones
        midtoneWarmthR = 0.014f,
        midtoneWarmthG = 0.002f,
        midtoneWarmthB = 0.004f,
        paperWhiteR = 1.00f,
        paperWhiteG = 1.00f,
        paperWhiteB = 1.00f,
        saturationBoost = 0.98f,
        microAcutance = 0.16f,
        densityMatrix = floatArrayOf(
            1.02f, -0.01f, -0.01f,
            -0.01f, 1.02f, -0.01f,
            -0.01f, -0.02f, 1.03f
        ),
        paperCurveId = "analytic_noritsu_wide",
        calibrationNote = "Analytic Noritsu-inspired neutral LED density model; not a per-unit lab scanner calibration."
    )

    val KODAK_ENDURA_RA4 = ScannerProfile(
        id = "kodak_endura_ra4",
        name = "Kodak Endura Premier",
        subtitle = "Optical RA-4 Wet Print • Deep Dmax • Natural Gamut",
        category = "OPTICAL PAPER",
        paperGamma = 1.18f,
        shoulderRoll = 0.56f, // Organic optical highlight roll-off on silver-halide paper
        blackPointCrush = 0.022f,
        shadowLift = 0.008f,
        // RA-4 cyan/magenta/yellow paper dye coupler primaries (deep blues, clean yellows, lifelike skin)
        colorMatrix = floatArrayOf(
            1.05f, -0.03f, -0.02f,
            -0.02f, 1.04f, -0.02f,
            -0.02f, -0.05f, 1.07f
        ),
        shadowSplitR = 0.004f,
        shadowSplitG = 0.000f,
        shadowSplitB = 0.006f,
        midtoneWarmthR = 0.016f,
        midtoneWarmthG = 0.008f,
        midtoneWarmthB = -0.008f,
        // Luminous creamy optical paper base white
        paperWhiteR = 1.00f,
        paperWhiteG = 0.992f,
        paperWhiteB = 0.976f,
        saturationBoost = 1.06f,
        microAcutance = 0.0f, // Pure optical enlarger projection (no digital sharpening)
        densityMatrix = floatArrayOf(
            1.04f, -0.03f, -0.01f,
            -0.02f, 1.04f, -0.02f,
            -0.02f, -0.04f, 1.06f
        ),
        paperCurveId = "kodak_endura_premier_ra4",
        calibrationNote = "Optical RA-4 paper dye-coupler density approximation (Endura Premier reference)."
    )

    val ILFORD_MULTIGRADE_FB = ScannerProfile(
        id = "ilford_multigrade_fb",
        name = "Ilford Multigrade FB",
        subtitle = "Fiber-Base Silver-Gelatin Darkroom Paper (Warmtone)",
        category = "OPTICAL PAPER",
        paperGamma = 1.22f,
        shoulderRoll = 0.52f,
        blackPointCrush = 0.026f,
        shadowLift = 0.006f,
        colorMatrix = floatArrayOf(
            1.0f, 0.0f, 0.0f,
            0.0f, 1.0f, 0.0f,
            0.0f, 0.0f, 1.0f
        ),
        // Subtle selenium-toned deep shadows + warm baryta fiber paper highlights
        shadowSplitR = 0.006f,
        shadowSplitG = 0.002f,
        shadowSplitB = 0.004f,
        midtoneWarmthR = 0.010f,
        midtoneWarmthG = 0.006f,
        midtoneWarmthB = -0.006f,
        paperWhiteR = 0.996f,
        paperWhiteG = 0.988f,
        paperWhiteB = 0.968f,
        saturationBoost = 0.85f,
        microAcutance = 0.0f
    )

    val CINEON_FLAT_LOG = ScannerProfile(
        id = "cineon_flat_log",
        name = "ArrisCan / Cineon Log",
        subtitle = "Flat Cinema DI Scan • Maximum Dynamic Range",
        category = "CINEMA DI",
        paperGamma = 0.82f,
        shoulderRoll = 0.65f,
        blackPointCrush = 0.0f,
        shadowLift = 0.048f,
        colorMatrix = floatArrayOf(
            1.0f, 0.0f, 0.0f,
            0.0f, 1.0f, 0.0f,
            0.0f, 0.0f, 1.0f
        ),
        shadowSplitR = 0.0f,
        shadowSplitG = 0.0f,
        shadowSplitB = 0.0f,
        midtoneWarmthR = 0.0f,
        midtoneWarmthG = 0.0f,
        midtoneWarmthB = 0.0f,
        paperWhiteR = 0.98f,
        paperWhiteG = 0.98f,
        paperWhiteB = 0.98f,
        saturationBoost = 0.86f,
        microAcutance = 0.06f
    )

    val KODAK_ENDURA_PREMIER_LUT = ScannerProfile(
        id = "kodak_endura_premier_lut",
        name = "Kodak Endura Premier (LUT)",
        subtitle = "Sampled RA-4 Paper LUT • Stock-matched to Kodak Portra 400",
        category = "OPTICAL PAPER LUT",
        // Analytic fallback fields (active for any stock other than Portra 400 or if the LUT asset is missing)
        paperGamma = 1.18f,
        shoulderRoll = 0.56f,
        blackPointCrush = 0.022f,
        shadowLift = 0.008f,
        colorMatrix = floatArrayOf(
            1.05f, -0.03f, -0.02f,
            -0.02f, 1.04f, -0.02f,
            -0.02f, -0.05f, 1.07f
        ),
        shadowSplitR = 0.004f,
        shadowSplitG = 0.000f,
        shadowSplitB = 0.006f,
        midtoneWarmthR = 0.016f,
        midtoneWarmthG = 0.008f,
        midtoneWarmthB = -0.008f,
        paperWhiteR = 1.00f,
        paperWhiteG = 0.992f,
        paperWhiteB = 0.976f,
        saturationBoost = 1.06f,
        microAcutance = 0.0f,
        lutStockId = "kodak_portra_400",
        c1Asset = "kodak_endura_premier_c1.sllut",
        c2Asset = "kodak_endura_premier_c2.sllut",
        paperCurveId = "kodak_endura_premier_spektrafilm",
        calibrationNote = "Sampled RA-4 paper LUT derived from spektrafilm (CC BY-SA 4.0), stock-matched to Portra 400."
    )

    val KODAK_PORTRA_ENDURA_LUT = ScannerProfile(
        id = "kodak_portra_endura_lut",
        name = "Kodak Portra Endura (LUT)",
        subtitle = "Sampled RA-4 Paper LUT • Stock-matched to Kodak Gold 200",
        category = "OPTICAL PAPER LUT",
        paperGamma = 1.12f,
        shoulderRoll = 0.52f,
        blackPointCrush = 0.018f,
        shadowLift = 0.010f,
        colorMatrix = floatArrayOf(
            1.04f, -0.02f, -0.02f,
            -0.02f, 1.03f, -0.02f,
            -0.02f, -0.04f, 1.06f
        ),
        shadowSplitR = 0.006f,
        shadowSplitG = 0.002f,
        shadowSplitB = 0.004f,
        midtoneWarmthR = 0.018f,
        midtoneWarmthG = 0.008f,
        midtoneWarmthB = -0.008f,
        paperWhiteR = 1.00f,
        paperWhiteG = 0.988f,
        paperWhiteB = 0.970f,
        saturationBoost = 1.08f,
        microAcutance = 0.0f,
        lutStockId = "kodak_gold_200",
        c1Asset = "kodak_portra_endura_c1.sllut",
        c2Asset = "kodak_portra_endura_c2.sllut",
        paperCurveId = "kodak_portra_endura_spektrafilm",
        calibrationNote = "Sampled RA-4 paper LUT derived from spektrafilm (CC BY-SA 4.0), stock-matched to Gold 200."
    )

    val KODAK_2383_LUT = ScannerProfile(
        id = "kodak_2383_lut",
        name = "Kodak 2383 Print (LUT)",
        subtitle = "Sampled Cinema Print LUT • Stock-matched to Vision3 500T",
        category = "CINEMA PRINT LUT",
        paperGamma = 1.46f,
        shoulderRoll = 0.42f,
        blackPointCrush = 0.030f,
        shadowLift = 0.008f,
        colorMatrix = floatArrayOf(
            1.10f, -0.04f, -0.04f,
            -0.04f, 1.08f, -0.03f,
            -0.04f, -0.05f, 1.09f
        ),
        shadowSplitR = 0.002f,
        shadowSplitG = 0.000f,
        shadowSplitB = 0.006f,
        midtoneWarmthR = 0.014f,
        midtoneWarmthG = 0.004f,
        midtoneWarmthB = -0.010f,
        paperWhiteR = 0.995f,
        paperWhiteG = 0.985f,
        paperWhiteB = 0.965f,
        saturationBoost = 1.10f,
        microAcutance = 0.0f,
        lutStockId = "kodak_vision3_500t",
        c1Asset = "kodak_2383_c1.sllut",
        c2Asset = "kodak_2383_c2.sllut",
        paperCurveId = "kodak_2383_spektrafilm",
        calibrationNote = "Sampled cinema print LUT derived from spektrafilm (CC BY-SA 4.0), stock-matched to Vision3 500T."
    )

    val FUJI_CRYSTAL_ARCHIVE_LUT = ScannerProfile(
        id = "fujifilm_crystal_archive_typeii_lut",
        name = "Fujifilm Crystal Archive Type II (LUT)",
        subtitle = "Sampled RA-4 Paper LUT • Crystal Archive Type II",
        category = "OPTICAL PAPER LUT",
        paperGamma = 1.14f,
        shoulderRoll = 0.54f,
        blackPointCrush = 0.020f,
        shadowLift = 0.010f,
        colorMatrix = floatArrayOf(
        1.04f, -0.02f, -0.02f,
        -0.02f, 1.03f, -0.02f,
        -0.02f, -0.04f, 1.06f,
        ),
        shadowSplitR = 0.005f,
        shadowSplitG = 0.001f,
        shadowSplitB = 0.004f,
        midtoneWarmthR = 0.014f,
        midtoneWarmthG = 0.006f,
        midtoneWarmthB = -0.006f,
        paperWhiteR = 1.000f,
        paperWhiteG = 0.994f,
        paperWhiteB = 0.982f,
        saturationBoost = 1.04f,
        microAcutance = 0.0f,
        lutStockId = "kodak_portra_400",
        c1Asset = "fujifilm_crystal_archive_typeii_c1.sllut",
        c2Asset = "fujifilm_crystal_archive_typeii_c2.sllut",
        paperCurveId = "fujifilm_crystal_archive_typeii_spektrafilm",
        calibrationNote = "Sampled RA-4 paper LUT derived from spektrafilm (CC BY-SA 4.0), stock-matched to Portra 400 on Fuji Crystal Archive Type II."
    )

    val KODAK_SUPRA_ENDURA_LUT = ScannerProfile(
        id = "kodak_supra_endura_lut",
        name = "Kodak Supra Endura (LUT)",
        subtitle = "Sampled RA-4 Paper LUT • Stock-matched to Kodak Portra 800",
        category = "OPTICAL PAPER LUT",
        paperGamma = 1.16f,
        shoulderRoll = 0.50f,
        blackPointCrush = 0.022f,
        shadowLift = 0.009f,
        colorMatrix = floatArrayOf(
        1.05f, -0.03f, -0.02f,
        -0.02f, 1.04f, -0.02f,
        -0.02f, -0.05f, 1.07f,
        ),
        shadowSplitR = 0.004f,
        shadowSplitG = 0.000f,
        shadowSplitB = 0.005f,
        midtoneWarmthR = 0.016f,
        midtoneWarmthG = 0.008f,
        midtoneWarmthB = -0.008f,
        paperWhiteR = 1.000f,
        paperWhiteG = 0.990f,
        paperWhiteB = 0.974f,
        saturationBoost = 1.08f,
        microAcutance = 0.0f,
        lutStockId = "kodak_portra_800",
        c1Asset = "kodak_supra_endura_c1.sllut",
        c2Asset = "kodak_supra_endura_c2.sllut",
        paperCurveId = "kodak_supra_endura_spektrafilm",
        calibrationNote = "Sampled RA-4 paper LUT derived from spektrafilm (CC BY-SA 4.0), stock-matched to Portra 800."
    )

    val KODAK_ULTRA_ENDURA_LUT = ScannerProfile(
        id = "kodak_ultra_endura_lut",
        name = "Kodak Ultra Endura (LUT)",
        subtitle = "Sampled RA-4 Paper LUT • Stock-matched to Kodak Ektar 100",
        category = "OPTICAL PAPER LUT",
        paperGamma = 1.20f,
        shoulderRoll = 0.48f,
        blackPointCrush = 0.024f,
        shadowLift = 0.008f,
        colorMatrix = floatArrayOf(
        1.07f, -0.04f, -0.03f,
        -0.03f, 1.06f, -0.03f,
        -0.03f, -0.06f, 1.09f,
        ),
        shadowSplitR = 0.003f,
        shadowSplitG = 0.000f,
        shadowSplitB = 0.006f,
        midtoneWarmthR = 0.018f,
        midtoneWarmthG = 0.006f,
        midtoneWarmthB = -0.010f,
        paperWhiteR = 1.000f,
        paperWhiteG = 0.988f,
        paperWhiteB = 0.970f,
        saturationBoost = 1.12f,
        microAcutance = 0.0f,
        lutStockId = "kodak_ektar_100",
        c1Asset = "kodak_ultra_endura_c1.sllut",
        c2Asset = "kodak_ultra_endura_c2.sllut",
        paperCurveId = "kodak_ultra_endura_spektrafilm",
        calibrationNote = "Sampled RA-4 paper LUT derived from spektrafilm (CC BY-SA 4.0), stock-matched to Ektar 100."
    )
    val ALL = listOf(
        FRONTIER_SP3000,
        NORITSU_HS1800,
        KODAK_ENDURA_RA4,
        ILFORD_MULTIGRADE_FB,
        CINEON_FLAT_LOG,
        KODAK_ENDURA_PREMIER_LUT,
        KODAK_PORTRA_ENDURA_LUT,
        KODAK_2383_LUT,
        FUJI_CRYSTAL_ARCHIVE_LUT,
        KODAK_SUPRA_ENDURA_LUT,
        KODAK_ULTRA_ENDURA_LUT
    )

    fun byId(id: String): ScannerProfile = ALL.firstOrNull { it.id == id } ?: FRONTIER_SP3000
}
