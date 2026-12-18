import Foundation
import SwiftUI
import UniformTypeIdentifiers

struct DensityProfileSection: View {
    let input: RawCodeLevelsRequest
    var availability: Availability = .direct

    enum Availability {
        case direct, waiting, verified(VerifiedRawDensityPatch), refused(PtcRefusal)
        var isWaiting: Bool { if case .waiting=self {return true};return false }
    }

    #if DEBUG && targetEnvironment(simulator)
    var smokeRound = 0
    var smokeDismiss: (() -> Void)? = nil
    var smokeWalkCount = 0
    #endif
    @ObservedObject private var strings = AppStrings.shared
    @State private var showing = false
    @State private var picker = false
    @State private var selecting: Role?
    @State private var open: URL?
    @State private var dark: URL?
    @State private var pending: Request?
    @State private var receipt: UUID?
    @State private var result: Outcome?
    private let amber = Color(red:0.91,green:0.55,blue:0.31)

    private enum Role { case open,dark }
    private struct Request {
        let id = UUID()
        let capture: UUID
        let open,dark: URL
    }
    private enum Outcome {
        case ready(DngDensityProfile.Report)
        case profile(DngDensityProfile.Refusal)
        case input(PtcRefusal)
    }

    var body: some View {
        VStack(alignment:.leading,spacing:6) {
            Button(showing ? strings.tr("Hide transmission profile","Скрыть профиль пропускания")
                           : strings.tr("Check transmission profile","Проверить профиль пропускания")) {
                reset()
                showing.toggle()
            }
            .tint(amber).accessibilityIdentifier("raw-density-profile-open")
            if showing {
                if input.filesDng == nil {
                    DensityProfileInputRefusal(reason:.source)
                } else if case .waiting=availability {
                    ProgressView(strings.tr("Verifying original lossless Bayer codes…",
                                            "Проверяем исходные lossless-отсчёты Bayer…"))
                        .accessibilityIdentifier("raw-density-profile-proof-waiting")
                } else if case .refused(let reason)=availability {
                    DensityProfileInputRefusal(reason:reason)
                } else {
                    Text(strings.tr(
                        "Negative: the current original RAW. Choose open (light on, film removed), then dark (light blocked).",
                        "Негатив: текущий исходный RAW. Выбери открытый кадр (свет включён, плёнка снята), затем тёмный (свет перекрыт)."))
                    Text(strings.tr(
                        "Use one physical module, position, focus, gain, exposure and temperature. The app cannot verify stable light or that these conditions match.",
                        "Не меняй физический модуль, положение, фокус, усиление, выдержку и температуру. Приложение не проверяет совпадение этих условий или стабильность света."))
                    .foregroundStyle(.secondary)
                    Button(open == nil ? strings.tr("Choose open RAW","Выбрать открытый RAW")
                                        : strings.tr("Open selected · replace","Открытый кадр выбран · заменить")) {
                        select(.open)
                    }.tint(amber).disabled(picker).accessibilityIdentifier("raw-density-profile-open-reference")
                    Button(dark == nil ? strings.tr("Choose dark RAW","Выбрать тёмный RAW")
                                        : strings.tr("Dark selected · replace","Тёмный кадр выбран · заменить")) {
                        select(.dark)
                    }.tint(amber).disabled(picker || open == nil).accessibilityIdentifier("raw-density-profile-dark-reference")
                    Button(strings.tr("Measure transmission profile","Измерить профиль пропускания"),action:begin)
                        .tint(amber).disabled(picker || open == nil || dark == nil || pending != nil)
                        .accessibilityIdentifier("raw-density-profile-measure")
                    if pending != nil || open != nil || dark != nil {
                        Button(strings.tr("Clear profile inputs","Сбросить кадры профиля")) { reset() }
                            .accessibilityIdentifier("raw-density-profile-cancel")
                    }
                    if pending != nil {
                        ProgressView(strings.tr("Checking original Bayer codes…","Проверяем исходные отсчёты Bayer…"))
                            .accessibilityIdentifier("raw-density-profile-busy")
                    }
                    if let result {
                        switch result {
                        case .ready(let report): DensityProfileDetails(report:report)
                        case .profile(let problem): DensityProfileNumericalRefusal(problem:problem)
                        case .input(let reason): DensityProfileInputRefusal(reason:reason)
                        }
                    }
                }
            }
        }
        .font(.caption)
        .fileImporter(isPresented:$picker,allowedContentTypes:[.data],allowsMultipleSelection:false) { picked in
            guard showing,let role=selecting else { return }
            switch picked {
            case .success(let urls) where urls.count == 1: accept(urls[0],role:role)
            default:
                reset()
                result = .input(.unreadable)
            }
        } onCancellation:{ reset() }
        .task(id:pending?.id) {
            guard let request=pending,let original=input.filesDng,isCurrent(request) else { return }
            let proof: VerifiedRawDensityPatch?
            switch availability {
            case .direct:proof=nil
            case .verified(let value):proof=value
            case .waiting,.refused:return
            }
            do {
                let report=try await DensityProfileFiles.evaluate(negative:original,open:request.open,dark:request.dark,
                                                                   captureID:request.capture,proof:proof)
                guard !Task.isCancelled,isCurrent(request) else { return }
                finish(.ready(report),request)
            } catch is CancellationError {
                return
            } catch let problem as DngDensityProfile.Refusal {
                guard !Task.isCancelled,isCurrent(request) else { return }
                finish(.profile(problem),request)
            } catch {
                guard !Task.isCancelled,isCurrent(request) else { return }
                finish(.input(error as? PtcRefusal ?? .unreadable),request)
            }
        }
        .onChange(of:input.id) { _,_ in reset(); showing=false }
        #if DEBUG && targetEnvironment(simulator)
        .task(id:availability.isWaiting) { await runSmoke() }
        .task(id:receipt) { await recordSmoke() }
        #endif
    }

    private func isCurrent(_ request: Request) -> Bool {
        showing && input.id == request.capture && pending?.id == request.id
    }

    private func reset() {
        selecting=nil
        open=nil
        dark=nil
        pending=nil
        result=nil
        receipt=nil
    }

    private func select(_ role: Role) {
        if role == .open { reset() }
        else { pending=nil; dark=nil; result=nil; receipt=nil }
        selecting=role
        picker=true
    }

    private func accept(_ url: URL, role: Role) {
        selecting=nil
        switch role {
        case .open: open=url; dark=nil
        case .dark: if open != nil { dark=url } else { reset() }
        }
    }

    private func begin() {
        guard let open,let dark,input.filesDng != nil,showing else { return }
        pending=Request(capture:input.id,open:open,dark:dark)
        self.open=nil
        self.dark=nil
        result=nil
        receipt=nil
    }

    private func finish(_ newValue: Outcome,_ request: Request) {
        pending=nil
        result=newValue
        receipt=request.id
    }

    #if DEBUG && targetEnvironment(simulator)
    private var smokeMode: String? {
        let args=ProcessInfo.processInfo.arguments
        guard (1...2).contains(smokeRound),let i=args.firstIndex(of:"--silverlab-density-profile-smoke"),
              i+1<args.count,["profile","duplicate","sof12","sof16","sof3-missing-eoi"].contains(args[i+1])
        else { return nil }
        return args[i+1]
    }

    @MainActor private func runSmoke() async {
        guard let mode=smokeMode,input.filesDng != nil,!availability.isWaiting else {return}
        try? await Task.sleep(nanoseconds:250_000_000)
        guard !Task.isCancelled,!showing else {return}
        let dir=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        showing=true
        if case .refused(let reason)=availability {
            // Capture the genuinely displayed strict-source refusal, not a
            // simulated Files result or a fabricated report.
            result = .input(reason)
            receipt = UUID()
            return
        }
        let source=mode.hasPrefix("sof") ? "m30-" : "m28-"
        // Invoke the same role assignment and calculation as the Files
        // callbacks/buttons, not a simulated response or manual picker claim.
        accept(dir.appendingPathComponent(source+mode+"-open.dng"),role:.open)
        accept(dir.appendingPathComponent(source+mode+"-dark.dng"),role:.dark)
        begin()
    }

    @MainActor private func recordSmoke() async {
        guard smokeMode != nil,let issued=receipt,let shown=result else {return}
        let id=input.id
        do {try await Task.sleep(nanoseconds:350_000_000)} catch {return}
        guard !Task.isCancelled,receipt==issued,showing,input.id==id else {return}
        var evidence: SmokeReport
        switch shown {
        case .ready(let profile):
            evidence=SmokeReport(state:"ready",captureID:id.uuidString,request:issued.uuidString,
                                 report:profile,reason:nil)
        case .profile(let p):
            evidence=SmokeReport(state:"refused",captureID:id.uuidString,request:issued.uuidString,
                                 report:nil,reason:p.problem.rawValue)
        case .input(let p):
            evidence=SmokeReport(state:"refused",captureID:id.uuidString,request:issued.uuidString,
                                 report:nil,reason:p.rawValue)
        }
        if let mode=smokeMode, mode.hasPrefix("sof") {
            switch (mode, availability, shown) {
            case ("sof12",.verified(let proof),.ready):
                guard proof.captureID==id,proof.words.count==4096,smokeWalkCount==1 else {return}
                evidence.sourceProof="shared"
                evidence.strictWalks=smokeWalkCount
            case ("sof16",.direct,.ready): evidence.sourceProof="odd-on-demand"
            case ("sof3-missing-eoi",.refused(.storage),.input(.storage)): evidence.sourceProof="terminal-refusal"
            default: return
            }
        }
        let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        let marker="sl-m28-r"+String(smokeRound)
        do {
            let enc=JSONEncoder()
            enc.outputFormatting=[.sortedKeys]
            try enc.encode(evidence).write(to:folder.appendingPathComponent(marker+"-visible.json"),options:.atomic)
        } catch {return}
        let close=folder.appendingPathComponent(marker+"-close.mock")
        for _ in 0..<600 {
            guard !Task.isCancelled,receipt==issued,showing,input.id==id else {return}
            if FileManager.default.fileExists(atPath:close.path) { smokeDismiss?();return }
            do {try await Task.sleep(nanoseconds:200_000_000)} catch {return}
        }
    }

    private struct SmokeReport: Encodable {
        let state,captureID,request: String
        let report: DngDensityProfile.Report?
        let reason: String?
        var sourceProof: String? = nil
        var strictWalks: Int? = nil
    }
    #endif
}

struct DensityProfileDetails: View {
    let report: DngDensityProfile.Report
    @ObservedObject private var strings=AppStrings.shared

    var body: some View {
        let r=report.region
        VStack(alignment:.leading,spacing:4) {
            Text(strings.tr("Effective transmission profile D(x)","Эффективный профиль пропускания D(x)"))
                .foregroundStyle(.orange).accessibilityIdentifier("raw-density-profile-result")
            Text(strings.tr(
                "First G_R sample: x=\(r.firstX), y=\(r.firstY) · 64×64 G_R · native sensor axes.",
                "Первый отсчёт G_R: x=\(r.firstX), y=\(r.firstY) · 64×64 G_R · исходные оси сенсора."))
                .accessibilityIdentifier("raw-density-profile-geometry")
            Text(strings.tr(
                "G_R step: 2 sensor pixels. Each band: 16 sensor pixels wide, 512 G_R samples.",
                "Шаг G_R: 2 пикселя сенсора. Полоса: 16 пикселей в ширину, 512 отсчётов G_R."))
            ForEach(report.bands,id:\.index) { b in
                Text(String(format:"%d · x=%d · T=%.5f · D=%.5f",locale:Locale(identifier:"en_US_POSIX"),
                            b.index,b.firstX,b.transmission,b.density))
                    .font(.system(.caption,design:.monospaced))
                    .accessibilityIdentifier("raw-density-profile-band-"+String(b.index))
            }
            Text(strings.tr(
                "Density in this capture chain’s G_R band includes base plus fog. Not a calibrated density, Callier Q or a development/diffusion measurement. No scale in µm.",
                "Плотность в полосе G_R этого тракта включает подложку и вуаль. Это не калиброванная плотность, не Q Каллье и не замер проявления или диффузии. Масштаб в мкм не задан."))
                .foregroundStyle(.secondary)
        }.font(.caption)
    }
}

struct DensityProfileInputRefusal: View {
    let reason: PtcRefusal
    @ObservedObject private var strings=AppStrings.shared
    var body: some View {
        Text(strings.tr("Profile not measured: ","Профиль не измерен: ")+message)
            .font(.caption).accessibilityIdentifier("raw-density-profile-refusal")
    }
    private var message: String {
        switch reason {
        case .source: return strings.tr(
            "three original native Bayer DNGs from Files are required.",
            "нужны три исходных кадра Bayer из «Файлов».")
        case .storage: return strings.tr(
            "RAW storage could not be verified: use uncompressed UInt16 or a supported, complete 12/16-bit SOF3 strip.",
            "Не удалось проверить хранение RAW: нужен несжатый UInt16 или поддерживаемая полная полоса SOF3 12/16 бит.")
        case .unreadable: return strings.tr("Files did not supply a stable seekable original.",
            "«Файлы» не предоставили стабильный оригинал с позиционным чтением.")
        case .cfa: return strings.tr("Bayer phase is invalid or differs.","Фаза Bayer неверна или различается.")
        case .activeArea,.geometry: return strings.tr(
            "stored geometry or ActiveArea is invalid or differs.","Исходная геометрия или ActiveArea неверна либо различается.")
        case .levels: return strings.tr("declared black or white levels are invalid or differ.",
            "Объявленные уровни чёрного или белого неверны либо различаются.")
        case .processing: return strings.tr("original single exposure or matching declared modes could not be established.",
            "Не подтверждены исходная одиночная экспозиция или совпадение объявленных режимов.")
        case .identity: return strings.tr("camera identifications are insufficient or differ.",
            "Идентификаторы камеры неполны или различаются.")
        case .iso: return strings.tr("ISO is missing or differs.","ISO отсутствует или различается.")
        case .exposure: return strings.tr("shutter time is missing or differs.","Выдержка отсутствует или различается.")
        case .orientation: return strings.tr("stored orientation is missing, invalid or differs.",
            "Исходная ориентация отсутствует, неверна или различается.")
        case .tooSmall: return strings.tr("ActiveArea is smaller than 128×128 sensor pixels.",
            "ActiveArea меньше 128×128 пикселей сенсора.")
        case .duplicate: return strings.tr("reference exposures are not independent.","Опорные кадры не независимы.")
        }
    }
}

struct DensityProfileNumericalRefusal: View {
    let problem: DngDensityProfile.Refusal
    @ObservedObject private var strings=AppStrings.shared
    var body: some View {
        let band=problem.band.map { strings.tr("band \($0): ","полоса \($0): ") } ?? ""
        Text(strings.tr("Profile not measured: ","Профиль не измерен: ")+band+message)
            .font(.caption).accessibilityIdentifier("raw-density-profile-refusal")
    }
    private var message: String {
        switch problem.problem {
        case .duplicate: return strings.tr(
            "two roles use identical G_R samples; choose separate original exposures.",
            "в двух ролях одинаковые отсчёты G_R; выбери разные исходные экспозиции.")
        case .range: return strings.tr("the dark-corrected ratio is outside 0 < T ≤ 1.",
            "Отношение после вычитания тёмного кадра вне 0 < T ≤ 1.")
        case .weakOpen: return strings.tr("open signal minus dark is below 32 DN.",
            "Средний открытый сигнал за вычетом тёмного меньше 32 DN.")
        case .weakNegative: return strings.tr("negative signal minus dark is below 8 DN.",
            "Средний сигнал негатива за вычетом тёмного меньше 8 DN.")
        case .clipped:
            let role: String
            switch problem.role {
            case .negative: role = strings.tr("negative","негатив")
            case .open: role = strings.tr("open","открытый кадр")
            case .dark: role = strings.tr("dark","тёмный кадр")
            case nil: role = ""
            }
            return strings.tr("\(role) reaches declared white.","\(role): есть отсчёты на уровне белого или выше.")
        }
    }
}
