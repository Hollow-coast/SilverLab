import Foundation
import SwiftUI
import UniformTypeIdentifiers

struct PtcPairSection:View {
    let input:RawCodeLevelsRequest
    #if DEBUG && targetEnvironment(simulator)
    var smokeRound=0
    var smokeDismiss:(()->Void)?=nil
    #endif
    @ObservedObject private var strings=AppStrings.shared
    @State private var showing=false
    @State private var confirmed=false
    @State private var picker=false
    @State private var selected:Pick?
    @State private var state:PairState = .idle
    private let amber=Color(red:0.91,green:0.55,blue:0.31)

    private struct Pick:Identifiable {
        let id=UUID()
        let url:URL
    }
    private enum PairState:Hashable {
        case idle,working,ready(PtcPairStats.Report),refused(PtcRefusal)
    }

    var body:some View {
        VStack(alignment:.leading,spacing:8) {
            Button {
                showing.toggle()
                if !showing {reset();confirmed=false}
            } label: {
                Text(showing ? strings.tr("Hide PTC pair","Скрыть проверку PTC")
                     : strings.tr("Check PTC pair","Проверить пару для PTC"))
            }
            .tint(amber).accessibilityIdentifier("ptc-pair-open")
            if showing {
                if input.filesDng != nil {
                    Text(strings.tr("Use two separate original single exposures of the same flat or dark scene.",
                                    "Выбери два отдельных исходных одиночных кадра одного равномерного поля или темноты."))
                    Toggle(isOn:$confirmed) {
                        Text(strings.tr("Same physical module, readout and gain; stable temperature and light.",
                                        "Один модуль камеры, режим считывания и усиление; стабильные температура и свет."))
                    }
                    .tint(amber).accessibilityIdentifier("ptc-pair-attest")
                    .onChange(of:confirmed) {_,yes in if !yes {reset()}}
                    HStack {
                        Button(strings.tr("Choose RAW (B)","Выбрать RAW (B)")) {
                            reset();picker=true
                        }
                        .tint(amber).disabled(!confirmed || state == .working)
                        .accessibilityIdentifier("ptc-pair-pick-b")
                        if state == .working {
                            Button(strings.tr("Cancel","Отмена")) {reset()}
                                .accessibilityIdentifier("ptc-pair-cancel")
                        }
                    }
                    switch state {
                    case .idle:EmptyView()
                    case .working:
                        ProgressView(strings.tr("Reading the selected Bayer file…","Читаем выбранный файл Bayer…"))
                    case .ready(let pair):PtcPairDetails(report:pair)
                    case .refused(let reason):
                        PtcPairRefusalDetails(reason:reason)
                    }
                } else {
                    Text(strings.tr("First RAW (A) not verified: ","Первый RAW (A) не подтверждён: ")+ptcMessage(.source))
                }
            }
        }
        .font(.caption)
        .fileImporter(isPresented:$picker,allowedContentTypes:[.data],allowsMultipleSelection:false) { result in
            guard showing,confirmed else {return}
            switch result {
            case .success(let urls):
                if urls.count==1 {begin(urls[0])} else {state = .refused(.unreadable)}
            case .failure:
                state = .refused(.unreadable)
            }
        } onCancellation: {reset()}
        .task(id:selected?.id) {
            guard let source=input.filesDng,let pick=selected,showing,confirmed else {return}
            do {
                let pair=try await PtcPairFiles.evaluate(ownedA:source,selectedB:pick.url)
                guard !Task.isCancelled,selected?.id==pick.id else {return}
                selected=nil
                state = .ready(pair)
            } catch is CancellationError {
                return
            } catch {
                guard !Task.isCancelled,selected?.id==pick.id else {return}
                selected=nil
                state = .refused(error as? PtcRefusal ?? .unreadable)
            }
        }
        .onChange(of:input.id) {_,_ in reset();showing=false;confirmed=false}
        #if DEBUG && targetEnvironment(simulator)
        .task(id:smokeRound) { await startSmoke() }
        .task(id:state) { await recordSmoke() }
        #endif
    }

    private func reset() {selected=nil;state = .idle}
    private func begin(_ b:URL) {selected=Pick(url:b);state = .working}

    #if DEBUG && targetEnvironment(simulator)
    private var smokeMode:String? {
        let args=ProcessInfo.processInfo.arguments
        guard smokeRound>0,let position=args.firstIndex(of:"--silverlab-ptc-pair-smoke"),
              position+1<args.count,["flat","swap","mismatch","duplicate","clip"].contains(args[position+1])
        else {return nil}
        return args[position+1]
    }

    @MainActor private func startSmoke()async {
        guard let mode=smokeMode,input.filesDng != nil else {return}
        do {try await Task.sleep(nanoseconds:250_000_000)} catch {return}
        guard !Task.isCancelled else {return}
        let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        showing=true;confirmed=true
        // Programmatic use of the same action after importing A, not a manual system-picker tap.
        begin(folder.appendingPathComponent("sl-m22-B-"+mode+".dng"))
    }

    @MainActor private func recordSmoke()async {
        guard smokeMode != nil else {return}
        let evidence:PtcSmokeReport
        switch state {
        case .idle,.working:return
        case .ready(let pair):evidence=PtcSmokeReport(state:"ready",report:pair,reason:nil)
        case .refused(let reason):evidence=PtcSmokeReport(state:"refused",report:nil,reason:reason.rawValue)
        }
        do {try await Task.sleep(nanoseconds:350_000_000)} catch {return}
        guard !Task.isCancelled else {return}
        let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        let marker="sl-m22-r"+String(smokeRound)
        do {
            let encoder=JSONEncoder()
            encoder.outputFormatting=[.sortedKeys]
            try encoder.encode(evidence).write(to:folder.appendingPathComponent(marker+"-visible.json"),options:.atomic)
        } catch {return}
        let close=folder.appendingPathComponent(marker+"-close.mock")
        for _ in 0..<600 {
            if FileManager.default.fileExists(atPath:close.path) {
                guard !Task.isCancelled else {return}
                smokeDismiss?()
                return
            }
            do {try await Task.sleep(nanoseconds:200_000_000)} catch {return}
        }
    }
    private struct PtcSmokeReport:Encodable {
        let state:String
        let report:PtcPairStats.Report?
        let reason:String?
    }
    #endif
}

struct PtcPairDetails:View {
    let report:PtcPairStats.Report
    @ObservedObject private var strings=AppStrings.shared
    var body:some View {
        let r=report.region
        VStack(alignment:.leading,spacing:6) {
            Text(strings.tr("Pair observations","Наблюдения по паре"))
                .foregroundStyle(.orange).accessibilityIdentifier("ptc-pair-result")
            Text(strings.tr("Native stored ROI:","Координаты площадки RAW:") +
                 " x=\(r.x), y=\(r.y) · \(r.width)×\(r.height)")
            ForEach(report.sites,id:\.label) { site in
                VStack(alignment:.leading,spacing:2) {
                    let fraction=String(format:"%.4f%%",locale:Locale(identifier:"en_US_POSIX"),100*site.maskedFraction)
                    Text(site.label+" · "+strings.tr("valid","учтено")+" \(site.valid) · " +
                         strings.tr("masked","исключено")+" \(site.masked) (\(fraction))")
                    if let a=site.meanA,let b=site.meanB,let d=site.drift,let v=site.variance {
                        Text(strings.tr("Means: ","Средние: ")+"A \(f(a))/B \(f(b)) DN · Δ(A−B) \(f(d,sign:true)) DN")
                        Text("Var(A−B)/2: \(f(v)) DN²")
                    } else {
                        Text(strings.tr("Variance unavailable: clipping >1% or fewer than 256 valid pairs.",
                                        "Дисперсия недоступна: клиппинг >1% или меньше 256 годных пар отсчётов."))
                    }
                }.accessibilityIdentifier("ptc-pair-site-"+site.label)
            }
            Text(strings.tr(
                "Preliminary pair only, not a calibrated noise reading. Without a dark reference there is no net signal or drift verdict. This does not replace the 18-original C05 pilot.",
                "Только предварительная пара, не калибровка шума. Без тёмной пары нельзя определить полезный сигнал или допустимость дрейфа. Это не заменяет 18 исходников пилота C05."))
                .foregroundStyle(.secondary)
        }.font(.caption).monospacedDigit()
    }
    private func f(_ number:Double,sign:Bool=false)->String {
        String(format:sign ? "%+.5f":"%.5f",locale:Locale(identifier:"en_US_POSIX"),number)
    }
}

struct PtcPairRefusalDetails:View {
    let reason:PtcRefusal
    @ObservedObject private var strings=AppStrings.shared

    var body:some View {
        Text(strings.tr("Pair not measured: ","Пара не измерена: ")+ptcMessage(reason))
            .accessibilityIdentifier("ptc-pair-refusal")
    }
}

private func ptcMessage(_ reason:PtcRefusal)->String {
    let strings=AppStrings.shared
    switch reason {
    case .source:return strings.tr("an original uncompressed Bayer DNG selected in Files is required.",
                                    "нужен исходный несжатый Bayer DNG, открытый из «Файлов».")
    case .unreadable:return strings.tr("Files did not supply a stable, seekable original.",
                                        "«Файлы» не предоставили стабильный исходник с чтением по смещению.")
    case .storage:return strings.tr("unsupported, oversized or incomplete UInt16 DNG storage.",
                                     "неподдерживаемое, слишком большое или неполное хранилище UInt16 DNG.")
    case .cfa:return strings.tr("Bayer site layout is invalid or differs.","Разметка Bayer неверна или не совпадает.")
    case .activeArea:return strings.tr("active area is invalid or has an unsupported odd origin.",
                                        "активная область неверна или начинается с нечётной координаты.")
    case .levels:return strings.tr("declared black or white levels are invalid or differ.",
                                    "объявленные уровни чёрного или белого неверны либо различаются.")
    case .processing:return strings.tr("an unprocessed single exposure with declared zero noise reduction is not established.",
                                        "не подтверждён исходный одиночный кадр с заявленным отсутствием шумоподавления.")
    case .identity:return strings.tr("camera model declarations are missing, conflicting or differ.",
                                      "объявленные сведения о модели камеры отсутствуют, противоречат друг другу или различаются.")
    case .iso:return strings.tr("ISO is missing, ambiguous or differs.","ISO не указан, неоднозначен или различается.")
    case .exposure:return strings.tr("shutter time is missing, ambiguous or differs.",
                                      "выдержка не указана, неоднозначна или различается.")
    case .geometry:return strings.tr("stored dimensions or active areas differ.","Размеры или активные области различаются.")
    case .orientation:return strings.tr("stored orientation differs or is invalid.",
                                         "ориентация в метаданных различается или неверна.")
    case .duplicate:return strings.tr("the full active Bayer codes are identical; use another exposure.",
                                       "коды всей активной области совпадают; выбери другой кадр.")
    case .tooSmall:return strings.tr("the common active area is smaller than 128×128.",
                                      "общая активная область меньше 128×128.")
    }
}
