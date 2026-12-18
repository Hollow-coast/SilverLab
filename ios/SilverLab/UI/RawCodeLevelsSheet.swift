import SwiftUI
import Foundation

struct RawCodeLevelsSheet: View {
    let input: RawCodeLevelsRequest
    #if DEBUG && targetEnvironment(simulator)
    var sfrSmokeRound=0
    var ptcSmokeRound=0
    var densityProfileSmokeRound=0
    #endif
    @ObservedObject private var strings=AppStrings.shared
    @Environment(\.dismiss) private var dismiss
    @State private var outcome: Outcome = .loading
    private let amber=Color(red:0.91,green:0.55,blue:0.31)

    private enum Outcome {
        case loading
        case ready(LoadedRawCodePanel)
        case refused(BayerCodeLevels.Unavailable)
    }
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment:.leading,spacing:12) {
                    #if DEBUG && targetEnvironment(simulator)
                    BayerSlantedEdgeSection(input:input,availability:edgeAvailability,
                                          activeWidth: activeSize?.activeWidth, activeHeight: activeSize?.activeHeight,
                                          smokeRound:sfrSmokeRound,smokeDismiss:{dismiss()},
                                          smokeWalkCount: loadedPanel?.strictWalks ?? 0,
                                          smokeBankWrites: loadedPanel?.bankWrites ?? 0)
                        .id(input.id)
                    PtcPairSection(input:input,smokeRound:ptcSmokeRound,smokeDismiss:{dismiss()})
                    DensityProfileSection(input:input,smokeRound:densityProfileSmokeRound,smokeDismiss:{dismiss()})
                        .id(input.id)
                    #else
                    BayerSlantedEdgeSection(input:input,availability:edgeAvailability,
                                          activeWidth: activeSize?.activeWidth, activeHeight: activeSize?.activeHeight)
                        .id(input.id)
                    PtcPairSection(input:input)
                    DensityProfileSection(input:input).id(input.id)
                    #endif
                    switch outcome {
                    case .loading:
                        HStack {
                            ProgressView().tint(amber)
                            Text(strings.tr("Reading active Bayer sites…","Считаем отсчёты активных сайтов Bayer…"))
                        }.foregroundStyle(.secondary)
                    case .ready(let r):
                        result(r.levels)
                        #if DEBUG && targetEnvironment(simulator)
                        .task {await writeVisibleProbe(.ready(r))}
                        #endif
                    case .refused(let reason):
                        Text(message(reason))
                            .foregroundStyle(.primary)
                            .accessibilityIdentifier("raw-code-levels-refusal")
                            #if DEBUG && targetEnvironment(simulator)
                            .task {await writeVisibleProbe(.refused(reason))}
                            #endif
                    }
                }.frame(maxWidth:.infinity,alignment:.leading).padding(18)
            }
            .navigationTitle(strings.tr("RAW levels","Уровни RAW"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement:.cancellationAction) {
                    Button(strings.tr("Done","Готово")) {dismiss()}.tint(amber)
                }
            }
        }
        .preferredColorScheme(.dark)
        .presentationDetents([.large])
        .accessibilityIdentifier("raw-code-levels-sheet")
        .task(id:input.id) {
            outcome = .loading
            do {
                let report=try await input.analyzePanel()
                guard !Task.isCancelled else{return}
                outcome = .ready(report)
            } catch is CancellationError {
                return
            } catch let reason as BayerCodeLevels.Unavailable {
                guard !Task.isCancelled else{return}
                outcome = .refused(reason)
            } catch {
                guard !Task.isCancelled else{return}
                outcome = .refused(.storage)
            }
        }
    }

    private var loadedPanel: LoadedRawCodePanel? {
        guard case .ready(let panel) = outcome else { return nil }
        return panel
    }
    private var activeSize: BayerCodeLevels.Report? { loadedPanel?.levels }

    private var edgeAvailability: BayerSlantedEdgeSection.Availability {
        switch outcome {
        case .loading: return input.waitingForLosslessEdge ? .waiting : .direct
        case .refused: return input.waitingForLosslessEdge ? .proofFailed : .direct
        case .ready(let ready): return ready.losslessFields.map { .bank($0) } ?? .direct
        }
    }

    private func result(_ report:BayerCodeLevels.Report)->some View {
        VStack(alignment:.leading,spacing:11) {
            Text(strings.tr("Declared DNG levels · structural Bayer","Уровни из DNG · по структуре Bayer"))
                .foregroundStyle(amber).font(.system(.subheadline,design:.monospaced))
            Text("\(report.activeWidth)×\(report.activeHeight) · " +
                 strings.tr("declared white: \(report.white) DN","заявленный белый: \(report.white) DN"))
                .font(.caption).foregroundStyle(.secondary)
            if let l=report.linearResponseLimit,l<1 {
                Text(strings.tr("DNG declares a nonlinear highlight range. Code-stop estimate hidden.",
                                "В DNG указан нелинейный диапазон светов. Оценка запаса не выводится."))
                    .font(.caption).foregroundStyle(.secondary)
            }
            ForEach(report.sites,id:\.site.rawValue) {row in codeRow(row,white:report.white)}
            Text(strings.tr("Before white balance and development. p99.9 is nearest rank; isolated high codes still count. Digital code margin, not an exposure recommendation, full well, or film latitude.",
                            "До баланса белого и проявки. p99.9 считается по ближайшему рангу; одиночные яркие коды входят в счётчик. Это цифровой запас, не рекомендация экспозиции, ёмкость сенсора или широта плёнки."))
                .font(.caption).foregroundStyle(.secondary)
        }
        .accessibilityIdentifier("raw-code-levels-result")
    }

    private func codeRow(_ row:BayerCodeLevels.Statistics,white:Int)->some View {
        let title:String
        switch row.site {
        case .red:title="R"
        case .greenRed:title=strings.tr("G · R row","G · ряд R")
        case .greenBlue:title=strings.tr("G · B row","G · ряд B")
        case .blue:title="B"
        }
        let percent=String(format:"%.4f%%",locale:Locale(identifier:"en_US_POSIX"),100*Double(row.clipped)/Double(row.samples))
        let b=doubleLabel(row.black)
        let stops=row.codeStops.map{String(format:"%.3f",locale:Locale(identifier:"en_US_POSIX"),$0)}
        let third:String
        if row.percentile>=white {
            if let stops {third=strings.tr("At or above white · \(stops) code stops","На белом или выше · \(stops) код. стопа")}
            else {third=strings.tr("At or above white","На белом или выше")}
        } else if Double(row.percentile)<=row.black {
            third=strings.tr("At or below black · no estimate","На чёрном или ниже · без оценки")
        } else if let stops {
            third=strings.tr("Headroom: \(stops) code stops","Запас: \(stops) код. стопа")
        } else {third=strings.tr("Headroom unavailable","Запас не определён")}
        return VStack(alignment:.leading,spacing:3) {
            Text("\(title) · p99.9 \(row.percentile) DN").font(.system(.subheadline,design:.monospaced).bold())
            Text(strings.tr("≥ white \(row.clipped)/\(row.samples) (\(percent)) · ≤ black (\(b)): \(row.atOrUnderBlack)",
                            "≥ белого \(row.clipped)/\(row.samples) (\(percent)) · ≤ чёрного (\(b)): \(row.atOrUnderBlack)"))
                .font(.caption)
            Text(third).font(.caption).foregroundStyle(.secondary)
        }
        .accessibilityIdentifier("raw-code-level-\(row.site.rawValue)")
    }

    private func doubleLabel(_ d:Double)->String {
        if d.rounded()==d { return String(Int(d)) }
        var text=String(format:"%.3f",locale:Locale(identifier:"en_US_POSIX"),d)
        while text.last=="0" {text.removeLast()}
        if text.last=="." {text.removeLast()}
        return text
    }

    private func message(_ reason:BayerCodeLevels.Unavailable)->String {
        switch reason {
        case .source: return strings.tr("Not measured: this source does not establish original Bayer codes from Files.",
                                       "Не измеряется: источник не подтверждает исходные коды Bayer из «Файлов».")
        case .storage: return strings.tr("Not measured: unsupported or incomplete RAW strips.",
                                        "Не измеряется: неподдерживаемые или неполные полосы RAW.")
        case .cfa: return strings.tr("Not measured: Bayer positions could not be established.",
                                    "Не измеряется: позиции Bayer не установлены.")
        case .activeArea: return strings.tr("Not measured: active area or mosaic alignment is unsupported.",
                                           "Не измеряется: неподдерживаемая активная область или фаза мозаики.")
        case .declaredLevels: return strings.tr("Not measured: explicit black or white levels are missing or invalid.",
                                                "Не измеряется: не заданы или неверны уровни чёрного или белого.")
        case .transform: return strings.tr("Not measured: unsupported mapping, processing, or spatial black adjustment.",
                                          "Не измеряется: неподдержанное преобразование кодов, обработка или карта чёрного.")
        }
    }

    #if DEBUG && targetEnvironment(simulator)
    @MainActor
    private func writeVisibleProbe(_ outcome:Outcome)async {
        guard ProcessInfo.processInfo.arguments.contains("--silverlab-raw-levels-smoke") else{return}
        // This task belongs to the visible result/refusal view, not the renderer
        // or reader. Allow SwiftUI to commit the actual sheet before the screenshot.
        do {try await Task.sleep(nanoseconds:350_000_000)} catch {return}
        guard !Task.isCancelled else{return}
        let values:[String:Any]
        switch outcome {
        case .loading:return
        case .refused(let reason):
            values=["panel":"visible","state":"refused","reason":String(describing:reason)]
        case .ready(let panel):
            let r=panel.levels
            let names=["R","G_R","G_B","B"]
            let sites:[[String:Any]]=r.sites.map {
                ["site":names[$0.site.rawValue],"samples":$0.samples,"clipped":$0.clipped,"atOrUnderBlack":$0.atOrUnderBlack,
                 "p999":$0.percentile,"black":$0.black,"codeStops":($0.codeStops as Any?) ?? NSNull()]
            }
            values=["panel":"visible","state":"ready","width":r.activeWidth,"height":r.activeHeight,
                    "white":r.white,"sites":sites]
        }
        let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        if let json=try? JSONSerialization.data(withJSONObject:values,options:.sortedKeys) {
            try? json.write(to:folder.appendingPathComponent("sl-m14-visible-levels.json"),options:.atomic)
        }
        let close=folder.appendingPathComponent("sl-m14-close.mock")
        // Keep the launch-specific listener alive through a slow host screenshot.
        for _ in 0..<600 { // At most about 120 seconds; cancellation still ends the wait.
            if FileManager.default.fileExists(atPath:close.path) {
                guard !Task.isCancelled else{return}
                dismiss()
                return
            }
            do {try await Task.sleep(nanoseconds:200_000_000)} catch{return}
        }
    }
    #endif
}
