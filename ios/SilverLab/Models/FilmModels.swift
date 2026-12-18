import Foundation

// MARK: - Bilingual RU/EN Strings

final class AppStrings: ObservableObject {
    static let shared = AppStrings()
    @Published var isRussian: Bool = Locale.preferredLanguages.first?.hasPrefix("ru") == true

    func tr(_ en: String, _ ru: String) -> String { isRussian ? ru : en }
}

// MARK: - Film Stock & Scanner Profiles

enum FilmFormat: String, CaseIterable, Identifiable {
    case full35 = "35MM"
    case halfFrame = "18×24"
    case square120 = "6×6"
    case medium67 = "6×7"
    case large45 = "4×5"

    var id: String { rawValue }
    var rms48GateShortUm: Float {
        switch self {
        case .full35: return 24_000
        case .halfFrame: return 18_000
        case .square120, .medium67: return 56_000
        case .large45: return 102_000
        }
    }
    var grainCellsScale: Float {
        switch self {
        case .full35: return 1.0
        case .halfFrame: return 18.0 / 24.0
        case .square120, .medium67: return 56.0 / 24.0
        case .large45: return 102.0 / 24.0
        }
    }
}

enum GrainMode: String, CaseIterable, Identifiable {
    case physical = "PHYSICAL"
    case table = "TABLE"
    case rms48 = "RMS 48 µm"
    var id: String { rawValue }
}

struct FilmStock: Identifiable, Equatable {
    let id: String
    let profileId: String?
    let name: String
    let process: String
    let isoRating: Int
    let isMonochrome: Bool
    let isReversal: Bool
    let balanceCct: Int
    let gamma: SIMD3<Float>
    let dMin: SIMD3<Float>
    let dMax: SIMD3<Float>
    let toeSoftness: Float
    let shoulderSoftness: Float
    let dirCouplerStrength: Float
    let rmsGranularity: Int
    let crystalRadius: Float
    let grainStrength: Float
    let crystalClumping: Float
    let halationStrength: Float
    let halationThreshold: Float
    let halationTint: SIMD3<Float>
    let dyeSaturation: Float

    static let kodakPortra400 = FilmStock(
        id: "kodak_portra_400", profileId: "portra400", name: "Kodak Portra 400", process: "C-41",
        isoRating: 400, isMonochrome: false, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.57, 0.59, 0.61), dMin: SIMD3(0.26, 0.62, 0.86), dMax: SIMD3(2.65, 2.85, 3.05),
        toeSoftness: 0.42, shoulderSoftness: 0.56, dirCouplerStrength: 0.30,
        rmsGranularity: 11, crystalRadius: 1.02, grainStrength: 0.16, crystalClumping: 0.44,
        halationStrength: 0.24, halationThreshold: 0.84, halationTint: SIMD3(1.0, 0.34, 0.10), dyeSaturation: 0.96
    )

    static let kodakPortra160 = FilmStock(
        id: "kodak_portra_160", profileId: "portra160", name: "Kodak Portra 160", process: "C-41",
        isoRating: 160, isMonochrome: false, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.55, 0.57, 0.59), dMin: SIMD3(0.24, 0.58, 0.82), dMax: SIMD3(2.60, 2.80, 3.00),
        toeSoftness: 0.44, shoulderSoftness: 0.58, dirCouplerStrength: 0.28,
        rmsGranularity: 8, crystalRadius: 0.82, grainStrength: 0.11, crystalClumping: 0.36,
        halationStrength: 0.18, halationThreshold: 0.86, halationTint: SIMD3(1.0, 0.36, 0.12), dyeSaturation: 0.92
    )

    static let kodakGold200 = FilmStock(
        id: "kodak_gold_200", profileId: "gold200", name: "Kodak Gold 200", process: "C-41",
        isoRating: 200, isMonochrome: false, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.62, 0.64, 0.66), dMin: SIMD3(0.28, 0.64, 0.88), dMax: SIMD3(2.75, 2.90, 3.10),
        toeSoftness: 0.38, shoulderSoftness: 0.50, dirCouplerStrength: 0.34,
        rmsGranularity: 12, crystalRadius: 1.05, grainStrength: 0.18, crystalClumping: 0.48,
        halationStrength: 0.26, halationThreshold: 0.82, halationTint: SIMD3(1.0, 0.38, 0.10), dyeSaturation: 1.08
    )

    static let cinestill800T = FilmStock(
        id: "cinestill_800t", profileId: "cinestill800t", name: "CineStill 800T", process: "C-41",
        isoRating: 800, isMonochrome: false, isReversal: false, balanceCct: 3200,
        gamma: SIMD3(0.63, 0.64, 0.66), dMin: SIMD3(0.24, 0.56, 0.80), dMax: SIMD3(2.65, 2.80, 2.95),
        toeSoftness: 0.36, shoulderSoftness: 0.54, dirCouplerStrength: 0.26,
        rmsGranularity: 15, crystalRadius: 1.18, grainStrength: 0.22, crystalClumping: 0.52,
        halationStrength: 0.92, halationThreshold: 0.68, halationTint: SIMD3(1.0, 0.18, 0.05), dyeSaturation: 1.05
    )

    static let kodakVision3_500T = FilmStock(
        id: "kodak_vision3_500t", profileId: "vision500t", name: "Kodak Vision3 500T", process: "ECN-2",
        isoRating: 500, isMonochrome: false, isReversal: false, balanceCct: 3200,
        gamma: SIMD3(0.54, 0.55, 0.57), dMin: SIMD3(0.22, 0.54, 0.78), dMax: SIMD3(2.55, 2.75, 2.90),
        toeSoftness: 0.48, shoulderSoftness: 0.64, dirCouplerStrength: 0.32,
        rmsGranularity: 13, crystalRadius: 1.06, grainStrength: 0.18, crystalClumping: 0.44,
        halationStrength: 0.16, halationThreshold: 0.88, halationTint: SIMD3(1.0, 0.28, 0.08), dyeSaturation: 0.98
    )

    static let kodakEktachromeE100 = FilmStock(
        id: "kodak_ektachrome_e100", profileId: "ektachromee100", name: "Kodak Ektachrome E100", process: "E-6",
        isoRating: 100, isMonochrome: false, isReversal: true, balanceCct: 5500,
        gamma: SIMD3(1.18, 1.20, 1.24), dMin: SIMD3(0.10, 0.10, 0.12), dMax: SIMD3(3.30, 3.40, 3.45),
        toeSoftness: 0.22, shoulderSoftness: 0.28, dirCouplerStrength: 0.22,
        rmsGranularity: 8, crystalRadius: 0.78, grainStrength: 0.10, crystalClumping: 0.30,
        halationStrength: 0.20, halationThreshold: 0.85, halationTint: SIMD3(1.0, 0.45, 0.25), dyeSaturation: 1.12
    )

    static let fujiSuperia400 = FilmStock(
        id: "fuji_superia_400", profileId: "superia400", name: "Fujifilm Superia 400", process: "C-41",
        isoRating: 400, isMonochrome: false, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.61, 0.64, 0.63), dMin: SIMD3(0.25, 0.60, 0.85), dMax: SIMD3(2.70, 2.90, 3.05),
        toeSoftness: 0.40, shoulderSoftness: 0.52, dirCouplerStrength: 0.35,
        rmsGranularity: 13, crystalRadius: 1.08, grainStrength: 0.19, crystalClumping: 0.48,
        halationStrength: 0.24, halationThreshold: 0.84, halationTint: SIMD3(1.0, 0.32, 0.12), dyeSaturation: 1.04
    )

    static let kodakTriX400 = FilmStock(
        id: "kodak_trix_400", profileId: "trix400", name: "Kodak Tri-X 400", process: "B&W D-76",
        isoRating: 400, isMonochrome: true, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.68, 0.68, 0.68), dMin: SIMD3(0.14, 0.14, 0.14), dMax: SIMD3(2.45, 2.45, 2.45),
        toeSoftness: 0.34, shoulderSoftness: 0.44, dirCouplerStrength: 0.0,
        rmsGranularity: 17, crystalRadius: 1.24, grainStrength: 0.28, crystalClumping: 0.62,
        halationStrength: 0.22, halationThreshold: 0.82, halationTint: SIMD3(1.0, 1.0, 1.0), dyeSaturation: 0.0
    )

    static let ilfordHP5 = FilmStock(
        id: "ilford_hp5_400", profileId: "hp5plus400", name: "Ilford HP5 Plus 400", process: "B&W ID-11",
        isoRating: 400, isMonochrome: true, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.60, 0.60, 0.60), dMin: SIMD3(0.12, 0.12, 0.12), dMax: SIMD3(2.35, 2.35, 2.35),
        toeSoftness: 0.46, shoulderSoftness: 0.54, dirCouplerStrength: 0.0,
        rmsGranularity: 16, crystalRadius: 1.18, grainStrength: 0.25, crystalClumping: 0.55,
        halationStrength: 0.18, halationThreshold: 0.84, halationTint: SIMD3(1.0, 1.0, 1.0), dyeSaturation: 0.0
    )

    static let fujiAcros100 = FilmStock(
        id: "fuji_acros_100_ii", profileId: "acros100", name: "Fujifilm Acros 100 II", process: "B&W",
        isoRating: 100, isMonochrome: true, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.66, 0.66, 0.66), dMin: SIMD3(0.08, 0.08, 0.08), dMax: SIMD3(2.45, 2.45, 2.45),
        toeSoftness: 0.38, shoulderSoftness: 0.48, dirCouplerStrength: 0.0,
        rmsGranularity: 7, crystalRadius: 0.72, grainStrength: 0.11, crystalClumping: 0.28,
        halationStrength: 0.12, halationThreshold: 0.88, halationTint: SIMD3(1.0, 1.0, 1.0), dyeSaturation: 0.0
    )

    static let kodakEktar100 = FilmStock(
        id: "kodak_ektar_100", profileId: "ektar100", name: "Kodak Ektar 100", process: "C-41",
        isoRating: 100, isMonochrome: false, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.70, 0.73, 0.76), dMin: SIMD3(0.23, 0.57, 0.85), dMax: SIMD3(2.80, 3.00, 3.20),
        toeSoftness: 0.22, shoulderSoftness: 0.34, dirCouplerStrength: 0.38,
        rmsGranularity: 8, crystalRadius: 0.78, grainStrength: 0.065023, crystalClumping: 0.30,
        halationStrength: 0.16, halationThreshold: 0.88, halationTint: SIMD3(1.00, 0.36, 0.10), dyeSaturation: 1.22
    )

    static let fujiVelvia50 = FilmStock(
        id: "fuji_velvia_50", profileId: "velvia50", name: "Fujifilm Velvia 50", process: "E-6 Slide",
        isoRating: 50, isMonochrome: false, isReversal: true, balanceCct: 5500,
        gamma: SIMD3(0.93, 0.95, 0.98), dMin: SIMD3(0.10, 0.11, 0.12), dMax: SIMD3(3.35, 3.45, 3.55),
        toeSoftness: 0.16, shoulderSoftness: 0.22, dirCouplerStrength: 0.42,
        rmsGranularity: 9, crystalRadius: 0.68, grainStrength: 0.060653, crystalClumping: 0.26,
        halationStrength: 0.10, halationThreshold: 0.90, halationTint: SIMD3(1.00, 0.38, 0.14), dyeSaturation: 1.28
    )

    static let kodakTmax100 = FilmStock(
        id: "kodak_tmax_100", profileId: "tmax100", name: "Kodak T-Max 100", process: "B&W D-76",
        isoRating: 100, isMonochrome: true, isReversal: false, balanceCct: 5500,
        gamma: SIMD3(0.66, 0.66, 0.66), dMin: SIMD3(0.12, 0.12, 0.12), dMax: SIMD3(2.35, 2.35, 2.35),
        toeSoftness: 0.28, shoulderSoftness: 0.38, dirCouplerStrength: 0.18,
        rmsGranularity: 8, crystalRadius: 0.86, grainStrength: 0.044199, crystalClumping: 0.36,
        halationStrength: 0.18, halationThreshold: 0.88, halationTint: SIMD3(0.92, 0.92, 0.92), dyeSaturation: 0.00
    )

    static let all: [FilmStock] = [
        kodakPortra400, kodakEktar100, kodakVision3_500T, fujiVelvia50, ilfordHP5, kodakTmax100,
        kodakPortra160, kodakGold200, cinestill800T, kodakEktachromeE100, fujiSuperia400,
        kodakTriX400, fujiAcros100
    ]
}

struct ScannerProfile: Identifiable, Equatable {
    let id: String
    let name: String
    let category: String
    let paperGamma: Float
    let shoulderRoll: Float
    let blackPointCrush: Float
    let shadowLift: Float
    let shadowSplit: SIMD3<Float>
    let midtoneWarmth: SIMD3<Float>
    let paperWhite: SIMD3<Float>
    let saturationBoost: Float

    static let frontierSP3000 = ScannerProfile(
        id: "frontier_sp3000", name: "Fuji Frontier SP-3000", category: "LAB SCANNER",
        paperGamma: 1.24, shoulderRoll: 0.34, blackPointCrush: 0.035, shadowLift: 0.005,
        shadowSplit: SIMD3(-0.022, 0.008, 0.028), midtoneWarmth: SIMD3(0.024, 0.012, -0.018),
        paperWhite: SIMD3(1.0, 0.995, 0.985), saturationBoost: 1.14
    )

    static let noritsuHS1800 = ScannerProfile(
        id: "noritsu_hs1800", name: "Noritsu HS-1800", category: "LAB SCANNER",
        paperGamma: 1.04, shoulderRoll: 0.44, blackPointCrush: 0.010, shadowLift: 0.018,
        shadowSplit: SIMD3(-0.006, 0.008, 0.002), midtoneWarmth: SIMD3(0.014, 0.002, 0.004),
        paperWhite: SIMD3(1.0, 1.0, 1.0), saturationBoost: 0.98
    )

    static let kodakEnduraRA4 = ScannerProfile(
        id: "kodak_endura_ra4", name: "Kodak Endura Premier", category: "OPTICAL PAPER",
        paperGamma: 1.18, shoulderRoll: 0.56, blackPointCrush: 0.022, shadowLift: 0.008,
        shadowSplit: SIMD3(0.004, 0.0, 0.006), midtoneWarmth: SIMD3(0.016, 0.008, -0.008),
        paperWhite: SIMD3(1.0, 0.992, 0.976), saturationBoost: 1.06
    )

    static let kodakEnduraSampled = ScannerProfile(
        id: EnduraPaperModel.scannerID, name: "Endura Premier · C1+C2", category: "PAPER MODEL",
        paperGamma: kodakEnduraRA4.paperGamma, shoulderRoll: kodakEnduraRA4.shoulderRoll,
        blackPointCrush: kodakEnduraRA4.blackPointCrush, shadowLift: kodakEnduraRA4.shadowLift,
        shadowSplit: kodakEnduraRA4.shadowSplit, midtoneWarmth: kodakEnduraRA4.midtoneWarmth,
        paperWhite: kodakEnduraRA4.paperWhite, saturationBoost: kodakEnduraRA4.saturationBoost
    )

    static let ilfordMultigradeFB = ScannerProfile(
        id: "ilford_multigrade_fb", name: "Ilford Multigrade FB", category: "OPTICAL PAPER",
        paperGamma: 1.22, shoulderRoll: 0.52, blackPointCrush: 0.026, shadowLift: 0.006,
        shadowSplit: SIMD3(0.006, 0.002, 0.004), midtoneWarmth: SIMD3(0.010, 0.006, -0.006),
        paperWhite: SIMD3(0.996, 0.988, 0.968), saturationBoost: 0.85
    )

    static let cineonFlatLog = ScannerProfile(
        id: "cineon_flat_log", name: "ArrisCan / Cineon Log", category: "CINEMA DI",
        paperGamma: 0.82, shoulderRoll: 0.65, blackPointCrush: 0.0, shadowLift: 0.048,
        shadowSplit: SIMD3(0, 0, 0), midtoneWarmth: SIMD3(0, 0, 0),
        paperWhite: SIMD3(0.98, 0.98, 0.98), saturationBoost: 0.86
    )

    static let kodak2383Sampled = ScannerProfile(
        id: SampledPrintPair.projection2383.rawValue, name: "Kodak 2383 · C1+C2", category: "PROJECTION PRINT MODEL",
        paperGamma: cineonFlatLog.paperGamma, shoulderRoll: cineonFlatLog.shoulderRoll,
        blackPointCrush: cineonFlatLog.blackPointCrush, shadowLift: cineonFlatLog.shadowLift,
        shadowSplit: cineonFlatLog.shadowSplit, midtoneWarmth: cineonFlatLog.midtoneWarmth,
        paperWhite: cineonFlatLog.paperWhite, saturationBoost: cineonFlatLog.saturationBoost
    )

    static let all: [ScannerProfile] = [
        frontierSP3000, noritsuHS1800, kodakEnduraRA4, ilfordMultigradeFB, cineonFlatLog
    ]
}

struct DevelopmentSettings: Equatable {
    var stock: FilmStock = .kodakPortra400
    var scanner: ScannerProfile = .frontierSP3000
    var exposureEv: Float = 0.0
    var chemicalPushStops: Float = 0.0
    var grainScale: Float = 0.85
    var halationScale: Float = 0.80
    var conservativeOptics=false
    var d76Minutes: Float? = nil
    var hp5Reciprocity=false
    var activeHp5Reciprocity: Bool { hp5Reciprocity && stock.profileId == Hp5Reciprocity.profileID }
    var referenceD76Minutes: Float? {
        guard stock.profileId == "tmax100", let t=d76Minutes, (6...10).contains(t) else {return nil}
        return t
    }
    var displaysNegative: Bool { viewAsNegative || referenceD76Minutes != nil }
    var requestedSampledPrint:SampledPrintPair? {SampledPrintPair(rawValue:scanner.id)}
    var supportedSampledPrint:SampledPrintPair? {
        SampledPrintPair.allCases.first {stock.id==$0.source.stockID && stock.profileId==$0.source.profileID}
    }
    var eligibleSampledPrint:SampledPrintPair? {
        guard let requested=requestedSampledPrint,requested==supportedSampledPrint,!displaysNegative else {return nil}
        return requested
    }
    var requestsSampledEndura:Bool {requestedSampledPrint == .endura}
    func usesSampledEndura(available:Bool)->Bool {eligibleSampledPrint == .endura && available}
    func effectiveScanner(sampledPrintActive:Bool)->ScannerProfile {
        guard !sampledPrintActive,let pair=requestedSampledPrint else {return scanner}
        return pair == .endura ? .kodakEnduraRA4 : .cineonFlatLog
    }

    var printContrast: Float = 1.05
    var viewAsNegative: Bool = false
    var scannerWb: Float = 0.38
    var filmFormat: FilmFormat = .full35
    var outputLutId: String? = nil
    var grainMode: GrainMode = .physical
    var ultraHdrEnabled: Bool = true
    var vintageLensEnabled: Bool = false
}

struct LabRecipe: Identifiable {
    let id: String
    let name: String
    let tag: String
    let settings: DevelopmentSettings

    static let all: [LabRecipe] = [
        LabRecipe(
            id: "portra_daylight", name: "Portra Daylight Lab", tag: "PORTRAIT • SKIN",
            settings: DevelopmentSettings(stock: .kodakPortra400, scanner: .frontierSP3000, exposureEv: 0.30, grainScale: 0.80)
        ),
        LabRecipe(
            id: "night_neon_800t", name: "Night Neon 800T", tag: "NIGHT • HALATION",
            settings: DevelopmentSettings(stock: .cinestill800T, scanner: .noritsuHS1800, exposureEv: 0.0, halationScale: 1.25)
        ),
        LabRecipe(
            id: "gold_summer", name: "Gold 200 Warm Print", tag: "WARM • DAILY",
            settings: DevelopmentSettings(stock: .kodakGold200, scanner: .kodakEnduraRA4, exposureEv: 0.15)
        ),
        LabRecipe(
            id: "ektachrome_slide", name: "Ektachrome E100 Slide", tag: "E-6 • VIVID",
            settings: DevelopmentSettings(stock: .kodakEktachromeE100, scanner: .frontierSP3000, exposureEv: -0.10, grainScale: 0.65)
        ),
        LabRecipe(
            id: "trix_street", name: "Tri-X 400 Street (+1)", tag: "B&W • GRITTY",
            settings: DevelopmentSettings(stock: .kodakTriX400, scanner: .ilfordMultigradeFB, chemicalPushStops: 1.0, grainScale: 1.0)
        )
    ]
}
