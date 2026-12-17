package com.silverlab.film.engine

/**
 * Laboratory datasheet-calibrated analog film emulsion model.
 * Parameters correspond to published Kodak, Fujifilm, and Ilford sensitometric datasheets:
 *  - Per-layer (R, G, B) base+fog + integral mask minimum density D_min
 *  - Per-layer maximum silver/dye density D_max
 *  - Per-layer linear sensitometric gradient (gamma)
 *  - 3x3 spectral sensitivity & interlayer dye crosstalk matrix
 *  - DIR (Development Inhibitor Releasing) coupler strength (chemical purity & Eberhard edge acutance)
 *  - RMS granularity-calibrated crystal radius, optical density modulation, and clumping
 */
data class FilmStock(
    val id: String,
    val name: String,
    val process: String,         // "C-41", "ECN-2", "E-6", "B&W D-76", "B&W ID-11"
    /** Film's own white balance from the datasheet: daylight 5500 K, tungsten stocks 3200 K. */
    val balanceCct: Int = 5500,
    val subtitle: String,
    val isoRating: Int,
    val isMonochrome: Boolean,
    val isReversal: Boolean = false, // true for E-6 positive slide films (Ektachrome E100)
    // Per-channel sensitometric H&D datasheet curves (Red, Green, Blue analytical densities)
    val gammaR: Float,
    val gammaG: Float,
    val gammaB: Float,
    val dMinR: Float,            // Includes C-41/ECN-2 integral orange mask density!
    val dMinG: Float,
    val dMinB: Float,
    val dMaxR: Float,
    val dMaxG: Float,
    val dMaxB: Float,
    val toeSoftness: Float,      // Shadow exposure latitude
    val shoulderSoftness: Float, // Highlight roll-off latitude
    // 3x3 Spectral Sensitivity Matrix (maps linear sRGB scene radiance -> R, G, B emulsion layer exposure)
    val spectralMatrix: FloatArray,
    // DIR-coupler interlayer chemical inhibition (0.0 for B&W, 0.15..0.45 for C-41/ECN-2 color stocks)
    val dirCouplerStrength: Float,
    // Stochastic silver halide grain parameters (48 um aperture targets, including estimates)
    val rmsGranularity: Int,     // Target diffuse RMS granularity (measured or estimated, see tools/p2) (x1000, e.g. 7..18)
    val crystalRadius: Float,
    val grainStrength: Float,
    val crystalClumping: Float,
    // Optical anti-halation backing reflection (630nm red-layer bounce)
    val halationStrength: Float,
    val halationThreshold: Float,
    val halationTintR: Float,
    val halationTintG: Float,
    val halationTintB: Float,
    // Intrinsic dye-coupler saturation
    val dyeSaturation: Float,
    // v3.4: sampled film-profile asset id (assets/filmprofiles/<profileId>.slfp, Fotufilm-derived,
    // CC BY-SA 4.0). null or a missing asset -> analytic H&D model (fallback).
    val profileId: String? = null
)

/** Film gate size; grain cell count across the short side scales with it (35 mm = 24 mm). */
enum class FilmFormat(val label: String, val shortSideMm: Int) {
    FULL_35("35MM", 24),
    HALF_FRAME("18×24", 18),
    SQUARE_120("6×6", 56),
    MEDIUM_67("6×7", 56),
    LARGE_45("4×5", 102);

    val grainCellsScale: Float get() = shortSideMm / 24f
}

data class DevelopmentSettings(
    val stock: FilmStock = FilmStocks.KODAK_PORTRA_400,
    val scanner: ScannerProfile = ScannerProfiles.FRONTIER_SP3000,
    val exposureEv: Float = 0.0f,         // -2.5 .. +2.5 EV optical exposure meter bias (0 = calibrated)
    val chemicalPushStops: Float = 0.0f,  // -1.5 .. +3.0 stops in developer tank (alters gamma, Dmax & grain!)
    val grainScale: Float = 0.85f,        // 0.0 .. 2.0 crystal grain multiplier
    val halationScale: Float = 0.80f,     // 0.0 .. 2.0 halation multiplier
    val printContrast: Float = 1.05f,     // 0.65 .. 1.45 enlarger/scanner contrast grade
    val chromaDenoise: Float = 0.88f,     // 0.0 .. 1.0 edge-preserving CMOS sensor chroma noise cleaner
    val viewAsNegative: Boolean = false,  // Inspect raw developed negative (or E-6 slide) on light table
    val scannerWb: Float = 0.38f,         // 0 = pure film balance, 0.38 = gentle lab correction, 1 = full auto-WB
    val filmFormat: FilmFormat = FilmFormat.FULL_35,
    // v3.5: optional post-display-encoding sRGB 3D Output LUT (OpenSourceLuts MIT/_sl or CC BY-SA/_sk,
    // or "latent:<stockId>" 7-EV spectral table) and grain synthesis mode (PHYSICAL vs TABLE).
    val outputLutId: String? = null,
    val grainMode: GrainMode = GrainMode.PHYSICAL,
    // v3.6: Android 14+ (API 34+) Ultra HDR Gain Map export for OLED highlights & halation glow
    val ultraHdrEnabled: Boolean = true,
    // v3.7 / v0.39.3: Vintage 35mm lens optical simulation enabled by default (cos^4 vignetting, edge softness, lateral CA)
    val vintageLensEnabled: Boolean = true,
    // v0.39.3: Vulkan 1.1 Compute "Ultra Lab" HQ backend enabled by default (auto-gated by VulkanComputeBridge.isAvailable)
    val ultraLabVulkan: Boolean = true,
    // v0.39.3: optional native-camera-style darkroom watermark strip (logo + film/EXIF telemetry)
    val watermarkEnabled: Boolean = false,
    // v0.40.0: optional 1990s 35mm glowing orange quartz date stamp ('26 12 16)
    val inspectD65: Boolean = false, // optional base-relative IT8 negative inspection
    val dateStampEnabled: Boolean = false,
    val spectral81: Boolean = false,
    val conservativeOptics: Boolean = false,
    val d76Minutes: Float? = null,
    val hp5Reciprocity: Boolean = false
) {
    // The Kodak curves are for T-Max 100 alone, not a recipe for another stock.
    val referenceD76Minutes: Float? get() =
        d76Minutes?.takeIf { stock.profileId == "tmax100" && it in 6f..10f }
    val activeHp5Reciprocity: Boolean get() = hp5Reciprocity && stock.profileId == com.silverlab.film.raw.Hp5Reciprocity.PROFILE_ID
    val displaysNegative: Boolean get() = viewAsNegative || referenceD76Minutes != null
}

object FilmStocks {

    val KODAK_PORTRA_400 = FilmStock(
        id = "kodak_portra_400",
        profileId = "portra400",
        name = "Kodak Portra 400",
        process = "C-41",
        subtitle = "γ=0.59 • RMS ≈11 • Wide Skin Latitude",
        isoRating = 400,
        isMonochrome = false,
        gammaR = 0.57f, gammaG = 0.59f, gammaB = 0.61f,
        dMinR = 0.26f, dMinG = 0.62f, dMinB = 0.86f, // Authentic C-41 orange mask analytical Dmin
        dMaxR = 2.65f, dMaxG = 2.85f, dMaxB = 3.05f,
        toeSoftness = 0.42f,
        shoulderSoftness = 0.56f,
        spectralMatrix = floatArrayOf(
            0.96f, 0.05f, -0.01f,
            0.03f, 0.95f, 0.02f,
            -0.01f, 0.04f, 0.93f
        ),
        dirCouplerStrength = 0.30f,
        rmsGranularity = 11,
        crystalRadius = 1.02f,
        grainStrength = 0.058436f,
        crystalClumping = 0.44f,
        halationStrength = 0.24f,
        halationThreshold = 0.84f,
        halationTintR = 1.0f, halationTintG = 0.34f, halationTintB = 0.10f,
        dyeSaturation = 0.96f
    )

    val KODAK_VISION3_500T = FilmStock(
        id = "kodak_vision3_500t",
        profileId = "vision500t",
        name = "Kodak Vision3 500T (5219)",
        process = "ECN-2",
        balanceCct = 3200, // Datasheet H-1-5219t: EI 500 @3200K, EI 320 in daylight with 85 filter
        subtitle = "EI 500 @3200K • 85→320 • Remjet Intact",
        isoRating = 500,
        isMonochrome = false,
        gammaR = 0.51f, gammaG = 0.52f, gammaB = 0.54f,
        dMinR = 0.30f, dMinG = 0.65f, dMinB = 0.95f, // ECN-2 analytical mask Dmin
        dMaxR = 2.95f, dMaxG = 3.15f, dMaxB = 3.35f,
        toeSoftness = 0.46f,
        shoulderSoftness = 0.60f,
        // 3200K Tungsten balance (higher blue sensitivity)
        spectralMatrix = floatArrayOf(
            0.92f, 0.04f, 0.00f,
            0.02f, 0.98f, 0.02f,
            0.00f, 0.05f, 1.14f
        ),
        dirCouplerStrength = 0.34f,
        rmsGranularity = 11,
        crystalRadius = 1.06f,
        grainStrength = 0.055796f, // Dye Layering Technology low-noise toe
        crystalClumping = 0.42f,
        halationStrength = 0.08f, // Remjet carbon backing absorbs base reflections
        halationThreshold = 0.92f,
        halationTintR = 1.0f, halationTintG = 0.28f, halationTintB = 0.08f,
        dyeSaturation = 1.00f
    )

    val CINESTILL_800T = FilmStock(
        id = "cinestill_800t",
        profileId = "cinestill800t",
        name = "CineStill 800T",
        process = "C-41 (No Remjet)",
        balanceCct = 3200, // Same 5219 emulsion, tungsten balanced; remjet removed for C-41
        subtitle = "5219 C-41 Cross • 3200K Tungsten • Red Halation",
        isoRating = 800,
        isMonochrome = false,
        gammaR = 0.61f, gammaG = 0.63f, gammaB = 0.65f, // C-41 cross-processing boosts ECN-2 gamma
        dMinR = 0.28f, dMinG = 0.63f, dMinB = 0.92f,
        dMaxR = 2.85f, dMaxG = 3.05f, dMaxB = 3.25f,
        toeSoftness = 0.34f,
        shoulderSoftness = 0.45f,
        spectralMatrix = floatArrayOf(
            0.93f, 0.04f, 0.00f,
            0.02f, 0.99f, 0.02f,
            0.00f, 0.05f, 1.16f
        ),
        dirCouplerStrength = 0.32f,
        rmsGranularity = 13,
        crystalRadius = 1.28f,
        grainStrength = 0.051562f,
        crystalClumping = 0.58f,
        halationStrength = 0.95f, // Remjet removed: strong specular red/amber glow
        halationThreshold = 0.64f,
        halationTintR = 1.0f, halationTintG = 0.20f, halationTintB = 0.05f,
        dyeSaturation = 1.06f
    )

    val KODAK_PORTRA_160 = FilmStock(
        id = "kodak_portra_160",
        profileId = "portra160",
        name = "Kodak Portra 160",
        process = "C-41",
        subtitle = "Kodak E-4051 • Status M • RMS ≈9",
        isoRating = 160,
        isMonochrome = false,
        gammaR = 0.55f, gammaG = 0.56f, gammaB = 0.58f,
        dMinR = 0.25f, dMinG = 0.60f, dMinB = 0.85f,
        dMaxR = 2.60f, dMaxG = 2.80f, dMaxB = 3.00f,
        toeSoftness = 0.44f,
        shoulderSoftness = 0.58f,
        spectralMatrix = floatArrayOf(
            0.97f, 0.04f, -0.01f,
            0.02f, 0.96f, 0.02f,
            -0.01f, 0.03f, 0.94f
        ),
        dirCouplerStrength = 0.26f,
        rmsGranularity = 9,
        crystalRadius = 0.80f,
        grainStrength = 0.07985f, // Retain estimated RMS 9 after switching to E-4051.
        crystalClumping = 0.32f,
        halationStrength = 0.18f,
        halationThreshold = 0.88f,
        halationTintR = 1.0f, halationTintG = 0.36f, halationTintB = 0.12f,
        dyeSaturation = 0.92f
    )

    val KODAK_GOLD_200 = FilmStock(
        id = "kodak_gold_200",
        profileId = "gold200",
        name = "Kodak Gold 200",
        process = "C-41",
        subtitle = "γ=0.70 • RMS ≈12 • Warm Golden Couplers",
        isoRating = 200,
        isMonochrome = false,
        gammaR = 0.68f, gammaG = 0.70f, gammaB = 0.72f,
        dMinR = 0.24f, dMinG = 0.58f, dMinB = 0.84f,
        dMaxR = 2.55f, dMaxG = 2.75f, dMaxB = 2.95f,
        toeSoftness = 0.26f,
        shoulderSoftness = 0.36f,
        spectralMatrix = floatArrayOf(
            1.05f, 0.03f, -0.02f,
            0.02f, 0.99f, -0.01f,
            -0.02f, 0.02f, 0.90f
        ),
        dirCouplerStrength = 0.36f,
        rmsGranularity = 12,
        crystalRadius = 1.08f,
        grainStrength = 0.062819f,
        crystalClumping = 0.48f,
        halationStrength = 0.30f,
        halationThreshold = 0.80f,
        halationTintR = 1.0f, halationTintG = 0.42f, halationTintB = 0.08f,
        dyeSaturation = 1.14f
    )

    val FUJI_SUPERIA_400 = FilmStock(
        id = "fuji_superia_400",
        profileId = "superia400",
        name = "Fujifilm Superia 400",
        process = "C-41 (4th Cyan Layer)",
        subtitle = "Datasheet γ=0.66 • Emerald Greens • Cool Shadows",
        isoRating = 400,
        isMonochrome = false,
        gammaR = 0.64f, gammaG = 0.66f, gammaB = 0.69f,
        dMinR = 0.25f, dMinG = 0.59f, dMinB = 0.87f,
        dMaxR = 2.65f, dMaxG = 2.88f, dMaxB = 3.08f,
        toeSoftness = 0.32f,
        shoulderSoftness = 0.44f,
        // Fuji Reala/Superia 4th cyan-sensitive layer separates blue-green from pure green
        spectralMatrix = floatArrayOf(
            0.94f, 0.04f, 0.02f,
            -0.03f, 1.04f, 0.03f,
            0.01f, -0.02f, 1.03f
        ),
        dirCouplerStrength = 0.35f,
        rmsGranularity = 4,
        crystalRadius = 1.12f,
        grainStrength = 0.014680f,
        crystalClumping = 0.50f,
        halationStrength = 0.26f,
        halationThreshold = 0.82f,
        halationTintR = 0.98f, halationTintG = 0.32f, halationTintB = 0.14f,
        dyeSaturation = 1.08f
    )

    val KODAK_EKTACHROME_E100 = FilmStock(
        id = "kodak_ektachrome_e100",
        profileId = "ektachromee100",
        name = "Kodak Ektachrome E100",
        process = "E-6 Slide",
        subtitle = "Color Reversal Transparency • γ≈1.65 • RMS 8",
        isoRating = 100,
        isMonochrome = false,
        isReversal = true, // Positive transparency on clear base!
        // Normalized H&D gamma parameter chosen so the reversal tone map yields an effective
        // dye-density gradient of ~1.65 (0.65 reversal scale x 0.85 tone scale x effectiveGamma;
        // was 0.88-0.90 against a claimed 1.55, see audit B-11).
        gammaR = 0.91f, gammaG = 0.92f, gammaB = 0.93f,
        dMinR = 0.12f, dMinG = 0.13f, dMinB = 0.14f, // Clear E-6 slide base (no orange mask)
        dMaxR = 3.30f, dMaxG = 3.40f, dMaxB = 3.45f,
        toeSoftness = 0.18f,
        shoulderSoftness = 0.24f,
        spectralMatrix = floatArrayOf(
            0.99f, 0.01f, 0.00f,
            0.00f, 1.00f, 0.01f,
            0.00f, 0.01f, 1.01f
        ),
        dirCouplerStrength = 0.40f,
        rmsGranularity = 8,
        crystalRadius = 0.78f,
        grainStrength = 0.043627f,
        crystalClumping = 0.30f,
        halationStrength = 0.12f,
        halationThreshold = 0.88f,
        halationTintR = 1.0f, halationTintG = 0.40f, halationTintB = 0.16f,
        dyeSaturation = 1.16f
    )

    val KODAK_TRIX_400 = FilmStock(
        id = "kodak_trix_400",
        profileId = "trix400",
        name = "Kodak Tri-X 400 (400TX)",
        process = "B&W D-76 (1+1)",
        subtitle = "Datasheet γ=0.68 • RMS 17 • Cubic Silver Halide",
        isoRating = 400,
        isMonochrome = true,
        gammaR = 0.68f, gammaG = 0.68f, gammaB = 0.68f,
        dMinR = 0.14f, dMinG = 0.14f, dMinB = 0.14f,
        dMaxR = 2.25f, dMaxG = 2.25f, dMaxB = 2.25f,
        toeSoftness = 0.24f,
        shoulderSoftness = 0.34f,
        // Panchromatic spectral weights (first row used for B&W luminance integration)
        spectralMatrix = floatArrayOf(
            0.29f, 0.59f, 0.12f,
            0.29f, 0.59f, 0.12f,
            0.29f, 0.59f, 0.12f
        ),
        dirCouplerStrength = 0.18f, // Bromide drag / Eberhard edge acutance in D-76 (1+1)
        rmsGranularity = 17,
        crystalRadius = 1.52f,
        grainStrength = 0.048054f,
        crystalClumping = 0.74f,
        halationStrength = 0.22f,
        halationThreshold = 0.82f,
        halationTintR = 0.92f, halationTintG = 0.92f, halationTintB = 0.92f,
        dyeSaturation = 0.0f
    )

    val ILFORD_HP5_400 = FilmStock(
        id = "ilford_hp5_400",
        profileId = "hp5plus400",
        name = "Ilford HP5 Plus 400",
        process = "B&W ID-11",
        subtitle = "γ=0.62 • RMS ≈16 • Long Midtone Scale",
        isoRating = 400,
        isMonochrome = true,
        gammaR = 0.62f, gammaG = 0.62f, gammaB = 0.62f,
        dMinR = 0.12f, dMinG = 0.12f, dMinB = 0.12f,
        dMaxR = 2.12f, dMaxG = 2.12f, dMaxB = 2.12f,
        toeSoftness = 0.32f,
        shoulderSoftness = 0.44f,
        spectralMatrix = floatArrayOf(
            0.27f, 0.58f, 0.15f,
            0.27f, 0.58f, 0.15f,
            0.27f, 0.58f, 0.15f
        ),
        dirCouplerStrength = 0.14f,
        rmsGranularity = 16,
        crystalRadius = 1.44f,
        grainStrength = 0.043320f,
        crystalClumping = 0.66f,
        halationStrength = 0.20f,
        halationThreshold = 0.84f,
        halationTintR = 0.92f, halationTintG = 0.92f, halationTintB = 0.92f,
        dyeSaturation = 0.0f
    )

    val FUJI_ACROS_100_II = FilmStock(
        id = "fuji_acros_100_ii",
        profileId = "acros100",
        name = "Fujifilm Acros 100 II",
        process = "B&W Super-Fine-Σ",
        subtitle = "Datasheet γ=0.66 • RMS 7 • Orthopanchromatic T-Grain",
        isoRating = 100,
        isMonochrome = true,
        gammaR = 0.66f, gammaG = 0.66f, gammaB = 0.66f,
        dMinR = 0.08f, dMinG = 0.08f, dMinB = 0.08f,
        dMaxR = 2.45f, dMaxG = 2.45f, dMaxB = 2.45f,
        toeSoftness = 0.28f,
        shoulderSoftness = 0.38f,
        // Orthopanchromatic drop above 620nm: lower red response gives sculpted skin & dramatic foliage
        spectralMatrix = floatArrayOf(
            0.20f, 0.64f, 0.16f,
            0.20f, 0.64f, 0.16f,
            0.20f, 0.64f, 0.16f
        ),
        dirCouplerStrength = 0.22f,
        rmsGranularity = 7,
        crystalRadius = 0.76f,
        grainStrength = 0.040249f,
        crystalClumping = 0.28f,
        halationStrength = 0.10f,
        halationThreshold = 0.90f,
        halationTintR = 0.94f, halationTintG = 0.94f, halationTintB = 0.94f,
        dyeSaturation = 0.0f
    )

    val KODAK_PORTRA_800 = FilmStock(
        id = "kodak_portra_800",
        name = "Kodak Portra 800",
        process = "C-41",
        balanceCct = 5500,
        subtitle = "ISO 800 • Wide Latitude • Fine Grain",
        isoRating = 800,
        isMonochrome = false,
        isReversal = false,
        gammaR = 0.61f, gammaG = 0.63f, gammaB = 0.65f,
        dMinR = 0.27f, dMinG = 0.63f, dMinB = 0.88f,
        dMaxR = 2.75f, dMaxG = 2.95f, dMaxB = 3.15f,
        toeSoftness = 0.36f,
        shoulderSoftness = 0.48f,
        spectralMatrix = floatArrayOf(
        0.96f, 0.04f, -0.01f,
        0.02f, 0.96f, 0.02f,
        -0.01f, 0.03f, 0.95f,
        ),
        dirCouplerStrength = 0.32f,
        rmsGranularity = 14,
        crystalRadius = 1.18f,
        grainStrength = 0.057439f,
        crystalClumping = 0.52f,
        halationStrength = 0.30f,
        halationThreshold = 0.78f,
        halationTintR = 1.00f, halationTintG = 0.36f, halationTintB = 0.12f,
        dyeSaturation = 1.00f
    )

    val KODAK_EKTAR_100 = FilmStock(
        id = "kodak_ektar_100",
        profileId = "ektar100",
        name = "Kodak Ektar 100",
        process = "C-41",
        balanceCct = 5500,
        subtitle = "ISO 100 • Ultra-Fine Grain • Vivid Dyes",
        isoRating = 100,
        isMonochrome = false,
        isReversal = false,
        gammaR = 0.70f, gammaG = 0.73f, gammaB = 0.76f,
        dMinR = 0.23f, dMinG = 0.57f, dMinB = 0.85f,
        dMaxR = 2.80f, dMaxG = 3.00f, dMaxB = 3.20f,
        toeSoftness = 0.22f,
        shoulderSoftness = 0.34f,
        spectralMatrix = floatArrayOf(
        1.04f, 0.02f, -0.01f,
        -0.01f, 1.03f, 0.01f,
        -0.01f, 0.02f, 1.00f,
        ),
        dirCouplerStrength = 0.38f,
        rmsGranularity = 8,
        crystalRadius = 0.78f,
        grainStrength = 0.065023f,
        crystalClumping = 0.30f,
        halationStrength = 0.16f,
        halationThreshold = 0.88f,
        halationTintR = 1.00f, halationTintG = 0.36f, halationTintB = 0.10f,
        dyeSaturation = 1.22f
    )

    val FUJI_PRO_400H = FilmStock(
        id = "fuji_pro_400h",
        profileId = "pro400h",
        name = "Fujifilm Pro 400H",
        process = "C-41",
        balanceCct = 5500,
        subtitle = "ISO 400 • Pastel Skin • Fourth Cyan Layer",
        isoRating = 400,
        isMonochrome = false,
        isReversal = false,
        gammaR = 0.62f, gammaG = 0.64f, gammaB = 0.67f,
        dMinR = 0.24f, dMinG = 0.58f, dMinB = 0.86f,
        dMaxR = 2.70f, dMaxG = 2.92f, dMaxB = 3.12f,
        toeSoftness = 0.38f,
        shoulderSoftness = 0.50f,
        spectralMatrix = floatArrayOf(
        0.95f, 0.03f, 0.01f,
        -0.03f, 1.03f, 0.03f,
        0.01f, -0.02f, 1.02f,
        ),
        dirCouplerStrength = 0.32f,
        rmsGranularity = 4,
        crystalRadius = 1.00f,
        grainStrength = 0.016967f,
        crystalClumping = 0.44f,
        halationStrength = 0.22f,
        halationThreshold = 0.84f,
        halationTintR = 0.98f, halationTintG = 0.34f, halationTintB = 0.14f,
        dyeSaturation = 1.02f
    )

    val FUJI_VELVIA_50 = FilmStock(
        id = "fuji_velvia_50",
        profileId = "velvia50",
        name = "Fujifilm Velvia 50",
        process = "E-6 Slide",
        balanceCct = 5500,
        subtitle = "ISO 50 • High Saturation • Punchy Slides",
        isoRating = 50,
        isMonochrome = false,
        isReversal = true,
        gammaR = 0.93f, gammaG = 0.95f, gammaB = 0.98f,
        dMinR = 0.10f, dMinG = 0.11f, dMinB = 0.12f,
        dMaxR = 3.35f, dMaxG = 3.45f, dMaxB = 3.55f,
        toeSoftness = 0.16f,
        shoulderSoftness = 0.22f,
        spectralMatrix = floatArrayOf(
        1.02f, 0.00f, -0.01f,
        0.00f, 1.03f, 0.00f,
        -0.01f, 0.01f, 1.02f,
        ),
        dirCouplerStrength = 0.42f,
        rmsGranularity = 9,
        crystalRadius = 0.68f,
        grainStrength = 0.060653f,
        crystalClumping = 0.26f,
        halationStrength = 0.10f,
        halationThreshold = 0.90f,
        halationTintR = 1.00f, halationTintG = 0.38f, halationTintB = 0.14f,
        dyeSaturation = 1.28f
    )

    val FUJI_PROVIA_100F = FilmStock(
        id = "fuji_provia_100f",
        profileId = "provia100f",
        name = "Fujifilm Provia 100F",
        process = "E-6 Slide",
        balanceCct = 5500,
        subtitle = "ISO 100 • Fine Grain • Neutral Slides",
        isoRating = 100,
        isMonochrome = false,
        isReversal = true,
        gammaR = 0.90f, gammaG = 0.92f, gammaB = 0.94f,
        dMinR = 0.11f, dMinG = 0.12f, dMinB = 0.13f,
        dMaxR = 3.28f, dMaxG = 3.38f, dMaxB = 3.48f,
        toeSoftness = 0.18f,
        shoulderSoftness = 0.24f,
        spectralMatrix = floatArrayOf(
        1.00f, 0.01f, 0.00f,
        0.00f, 1.01f, 0.01f,
        0.00f, 0.01f, 1.01f,
        ),
        dirCouplerStrength = 0.40f,
        rmsGranularity = 8,
        crystalRadius = 0.72f,
        grainStrength = 0.052005f,
        crystalClumping = 0.28f,
        halationStrength = 0.12f,
        halationThreshold = 0.89f,
        halationTintR = 1.00f, halationTintG = 0.38f, halationTintB = 0.14f,
        dyeSaturation = 1.16f
    )

    val ILFORD_DELTA_3200 = FilmStock(
        id = "ilford_delta_3200",
        profileId = "delta3200",
        name = "Ilford Delta 3200",
        process = "B&W D-76 (1+1)",
        balanceCct = 5500,
        subtitle = "ISO 3200 • Available Darkness • Cubic Grain",
        isoRating = 3200,
        isMonochrome = true,
        isReversal = false,
        gammaR = 0.62f, gammaG = 0.62f, gammaB = 0.62f,
        dMinR = 0.16f, dMinG = 0.16f, dMinB = 0.16f,
        dMaxR = 2.20f, dMaxG = 2.20f, dMaxB = 2.20f,
        toeSoftness = 0.26f,
        shoulderSoftness = 0.36f,
        spectralMatrix = floatArrayOf(
        0.29f, 0.59f, 0.12f,
        0.29f, 0.59f, 0.12f,
        0.29f, 0.59f, 0.12f,
        ),
        dirCouplerStrength = 0.20f,
        rmsGranularity = 26,
        crystalRadius = 1.72f,
        grainStrength = 0.073044f,
        crystalClumping = 0.78f,
        halationStrength = 0.26f,
        halationThreshold = 0.80f,
        halationTintR = 0.92f, halationTintG = 0.92f, halationTintB = 0.92f,
        dyeSaturation = 0.00f
    )

    val KODAK_ULTRAMAX_400 = FilmStock(
        id = "kodak_ultramax_400",
        profileId = "ultramax400",
        name = "Kodak UltraMax 400",
        process = "C-41",
        balanceCct = 5500,
        subtitle = "ISO 400 • Everyday Color • Strong Dyes",
        isoRating = 400,
        isMonochrome = false,
        isReversal = false,
        gammaR = 0.65f, gammaG = 0.67f, gammaB = 0.70f,
        dMinR = 0.28f, dMinG = 0.63f, dMinB = 0.90f,
        dMaxR = 2.60f, dMaxG = 2.82f, dMaxB = 3.02f,
        toeSoftness = 0.30f,
        shoulderSoftness = 0.42f,
        spectralMatrix = floatArrayOf(
        1.02f, 0.03f, -0.01f,
        -0.01f, 1.01f, 0.01f,
        -0.01f, 0.02f, 0.96f,
        ),
        dirCouplerStrength = 0.34f,
        rmsGranularity = 13,
        crystalRadius = 1.14f,
        grainStrength = 0.057615f,
        crystalClumping = 0.50f,
        halationStrength = 0.28f,
        halationThreshold = 0.82f,
        halationTintR = 1.00f, halationTintG = 0.40f, halationTintB = 0.12f,
        dyeSaturation = 1.10f
    )

    val KODACHROME_64 = FilmStock(
        id = "kodachrome_64",
        profileId = "kodachrome64",
        name = "Kodachrome 64 (K-14)",
        process = "E-6 Slide",
        balanceCct = 5500,
        subtitle = "ISO 64 • K-14 Dyes • Warm Reds (E-6 model)",
        isoRating = 64,
        isMonochrome = false,
        isReversal = true,
        gammaR = 0.92f, gammaG = 0.94f, gammaB = 0.96f,
        dMinR = 0.13f, dMinG = 0.14f, dMinB = 0.15f,
        dMaxR = 3.40f, dMaxG = 3.50f, dMaxB = 3.60f,
        toeSoftness = 0.17f,
        shoulderSoftness = 0.23f,
        spectralMatrix = floatArrayOf(
        1.01f, 0.00f, 0.00f,
        0.00f, 1.01f, 0.01f,
        0.00f, 0.01f, 1.01f,
        ),
        dirCouplerStrength = 0.44f,
        rmsGranularity = 10,
        crystalRadius = 0.76f,
        grainStrength = 0.061057f,
        crystalClumping = 0.28f,
        halationStrength = 0.14f,
        halationThreshold = 0.90f,
        halationTintR = 1.00f, halationTintG = 0.40f, halationTintB = 0.16f,
        dyeSaturation = 1.30f
    )

    val CINESTILL_400D = FilmStock(
        id = "cinestill_400d",
        name = "CineStill 400D",
        process = "C-41 (No Remjet)",
        balanceCct = 3200,
        subtitle = "Vision3 250D Cross • 3200K • Red Halation",
        isoRating = 400,
        isMonochrome = false,
        isReversal = false,
        gammaR = 0.58f, gammaG = 0.60f, gammaB = 0.62f,
        dMinR = 0.28f, dMinG = 0.62f, dMinB = 0.90f,
        dMaxR = 2.80f, dMaxG = 3.00f, dMaxB = 3.20f,
        toeSoftness = 0.38f,
        shoulderSoftness = 0.50f,
        spectralMatrix = floatArrayOf(
        0.93f, 0.04f, 0.00f,
        0.02f, 0.99f, 0.02f,
        0.00f, 0.05f, 1.14f,
        ),
        dirCouplerStrength = 0.32f,
        rmsGranularity = 12,
        crystalRadius = 1.10f,
        grainStrength = 0.050877f,
        crystalClumping = 0.52f,
        halationStrength = 0.72f,
        halationThreshold = 0.72f,
        halationTintR = 1.00f, halationTintG = 0.24f, halationTintB = 0.08f,
        dyeSaturation = 1.08f
    )

    val KODAK_VISION3_250D = FilmStock(
        id = "kodak_vision3_250d",
        profileId = "vision250d",
        name = "Kodak Vision3 250D (5207)",
        process = "ECN-2",
        balanceCct = 5500,
        subtitle = "EI 250 Daylight • Fine Grain • Remjet",
        isoRating = 250,
        isMonochrome = false,
        isReversal = false,
        gammaR = 0.60f, gammaG = 0.61f, gammaB = 0.63f,
        dMinR = 0.28f, dMinG = 0.62f, dMinB = 0.90f,
        dMaxR = 2.90f, dMaxG = 3.10f, dMaxB = 3.30f,
        toeSoftness = 0.42f,
        shoulderSoftness = 0.50f,
        spectralMatrix = floatArrayOf(
        0.95f, 0.03f, 0.00f,
        0.02f, 0.97f, 0.02f,
        0.00f, 0.04f, 1.03f,
        ),
        dirCouplerStrength = 0.32f,
        rmsGranularity = 9,
        crystalRadius = 0.96f,
        grainStrength = 0.050782f,
        crystalClumping = 0.40f,
        halationStrength = 0.08f,
        halationThreshold = 0.92f,
        halationTintR = 1.00f, halationTintG = 0.28f, halationTintB = 0.08f,
        dyeSaturation = 0.98f
    )

    val ILFORD_FP4_PLUS_125 = FilmStock(
        id = "ilford_fp4_plus_125",
        profileId = "fp4plus125",
        name = "Ilford FP4 Plus 125",
        process = "B&W ID-11",
        balanceCct = 5500,
        subtitle = "ISO 125 • Classic Fine Grain • Long Scale",
        isoRating = 125,
        isMonochrome = true,
        isReversal = false,
        gammaR = 0.64f, gammaG = 0.64f, gammaB = 0.64f,
        dMinR = 0.10f, dMinG = 0.10f, dMinB = 0.10f,
        dMaxR = 2.20f, dMaxG = 2.20f, dMaxB = 2.20f,
        toeSoftness = 0.30f,
        shoulderSoftness = 0.42f,
        spectralMatrix = floatArrayOf(
        0.29f, 0.59f, 0.12f,
        0.29f, 0.59f, 0.12f,
        0.29f, 0.59f, 0.12f,
        ),
        dirCouplerStrength = 0.16f,
        rmsGranularity = 12,
        crystalRadius = 1.10f,
        grainStrength = 0.060462f,
        crystalClumping = 0.50f,
        halationStrength = 0.18f,
        halationThreshold = 0.86f,
        halationTintR = 0.92f, halationTintG = 0.92f, halationTintB = 0.92f,
        dyeSaturation = 0.00f
    )

    val KODAK_TMAX_100 = FilmStock(
        id = "kodak_tmax_100",
        profileId = "tmax100",
        name = "Kodak T-Max 100",
        process = "B&W D-76",
        balanceCct = 5500,
        subtitle = "ISO 100 • T-Grain • Fine Detail",
        isoRating = 100,
        isMonochrome = true,
        isReversal = false,
        gammaR = 0.66f, gammaG = 0.66f, gammaB = 0.66f,
        dMinR = 0.12f, dMinG = 0.12f, dMinB = 0.12f,
        dMaxR = 2.35f, dMaxG = 2.35f, dMaxB = 2.35f,
        toeSoftness = 0.28f,
        shoulderSoftness = 0.38f,
        spectralMatrix = floatArrayOf(
        0.30f, 0.58f, 0.12f,
        0.30f, 0.58f, 0.12f,
        0.30f, 0.58f, 0.12f,
        ),
        dirCouplerStrength = 0.18f,
        rmsGranularity = 8,
        crystalRadius = 0.86f,
        grainStrength = 0.044199f,
        crystalClumping = 0.36f,
        halationStrength = 0.18f,
        halationThreshold = 0.88f,
        halationTintR = 0.92f, halationTintG = 0.92f, halationTintB = 0.92f,
        dyeSaturation = 0.00f
    )

    val FUJI_SUPERIA_200 = FilmStock(
        id = "fuji_superia_200",
        profileId = "superia200",
        name = "Fujifilm Superia 200",
        process = "C-41",
        balanceCct = 5500,
        subtitle = "ISO 200 • Everyday Fuji Color • Cool Greens",
        isoRating = 200,
        isMonochrome = false,
        isReversal = false,
        gammaR = 0.65f, gammaG = 0.67f, gammaB = 0.70f,
        dMinR = 0.25f, dMinG = 0.59f, dMinB = 0.87f,
        dMaxR = 2.65f, dMaxG = 2.88f, dMaxB = 3.08f,
        toeSoftness = 0.30f,
        shoulderSoftness = 0.42f,
        spectralMatrix = floatArrayOf(
        0.95f, 0.03f, 0.01f,
        -0.03f, 1.03f, 0.03f,
        0.01f, -0.02f, 1.02f,
        ),
        dirCouplerStrength = 0.34f,
        rmsGranularity = 4,
        crystalRadius = 1.04f,
        grainStrength = 0.015491f,
        crystalClumping = 0.46f,
        halationStrength = 0.26f,
        halationThreshold = 0.82f,
        halationTintR = 0.98f, halationTintG = 0.34f, halationTintB = 0.14f,
        dyeSaturation = 1.06f
    )
    val DARKROOM_FAVORITES = listOf(
        KODAK_PORTRA_400, KODAK_EKTAR_100, KODAK_VISION3_500T,
        FUJI_VELVIA_50, ILFORD_HP5_400, KODAK_TMAX_100
    )

    val ALL = listOf(
        KODAK_PORTRA_400,
        CINESTILL_800T,
        KODAK_VISION3_500T,
        KODAK_TRIX_400,
        KODAK_GOLD_200,
        FUJI_SUPERIA_400,
        KODAK_PORTRA_160,
        KODAK_EKTACHROME_E100,
        ILFORD_HP5_400,
        FUJI_ACROS_100_II,
        KODAK_PORTRA_800,
        KODAK_EKTAR_100,
        FUJI_PRO_400H,
        FUJI_VELVIA_50,
        FUJI_PROVIA_100F,
        ILFORD_DELTA_3200,
        KODAK_ULTRAMAX_400,
        KODACHROME_64,
        CINESTILL_400D,
        KODAK_VISION3_250D,
        ILFORD_FP4_PLUS_125,
        KODAK_TMAX_100,
        FUJI_SUPERIA_200
    )

    fun byId(id: String): FilmStock = ALL.firstOrNull { it.id == id } ?: KODAK_PORTRA_400
}
