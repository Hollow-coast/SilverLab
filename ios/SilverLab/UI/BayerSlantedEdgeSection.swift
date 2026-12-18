import SwiftUI

struct BayerSlantedEdgeSection: View {
    let input: RawCodeLevelsRequest
    var availability: Availability = .direct
    var activeWidth: Int? = nil
    var activeHeight: Int? = nil

    enum Availability {
        case direct, waiting, bank(VerifiedLosslessFields), proofFailed
    }
    private enum SelectedInput {
        case direct, waiting, verified(VerifiedLosslessEdge), refused(SlantedEdgeSFR.Refusal), proofFailed

        var canMeasure: Bool {
            switch self { case .direct,.verified: return true; default: return false }
        }
        var key: Int {
            switch self {
            case .direct: return 0
            case .waiting: return 1
            case .verified: return 2
            case .refused: return 3
            case .proofFailed: return 4
            }
        }
    }
    private struct Request: Equatable {
        let stamp = UUID()
        let capture: UUID
        let field: NativeSfrField
    }

    #if DEBUG && targetEnvironment(simulator)
    var smokeRound = 0
    var smokeDismiss: (() -> Void)?
    var smokeWalkCount = 0
    var smokeBankWrites = 0
    #endif
    @ObservedObject private var strings = AppStrings.shared
    @State private var field: NativeSfrField = .center
    @State private var request: Request?
    @State private var outcome: Outcome = .idle
    private let amber = Color(red: 0.91, green: 0.55, blue: 0.31)

    private enum Outcome {
        case idle, running
        case ready(MeasuredSfrField)
        case refused(SlantedEdgeSFR.Refusal)
    }

    private var selectedInput: SelectedInput {
        switch availability {
        case .waiting: return .waiting
        case .proofFailed: return .proofFailed
        case .bank(let bank):
            switch bank.edge(field) {
            case .success(let proof): return .verified(proof)
            case .failure(let reason): return .refused(reason)
            }
        case .direct:
            if let w = activeWidth, let h = activeHeight,
               NativeSfrField.offset(span: w, quarter: field.xQuarter) == nil ||
               NativeSfrField.offset(span: h, quarter: field.yQuarter) == nil {
                return .refused(.size)
            }
            return .direct
        }
    }

    var body: some View {
        VStack(alignment:.leading,spacing:6) {
            if input.filesDng != nil {
                Menu {
                    ForEach(NativeSfrField.allCases, id: \.self) { choice in
                        Button { select(choice) } label: { Text(fieldTitle(choice)) }
                            .accessibilityIdentifier("raw-sfr-field-\(choice.rawValue)")
                    }
                } label: {
                    Text(strings.tr("Sensor region: ", "Область сенсора: ") + fieldTitle(field))
                        .font(.system(.caption, design: .monospaced)).foregroundStyle(amber)
                }
                .accessibilityIdentifier("raw-sfr-field")
            }
            Button(action:start) {
                Text(strings.tr("Analyze slanted edge","Проверить наклонный край"))
                    .font(.system(.subheadline,design:.monospaced)).foregroundStyle(amber)
            }
            .accessibilityIdentifier("raw-sfr-measure")
            .disabled(isRunning || !selectedInput.canMeasure)
            switch outcome {
            case .idle:
                switch selectedInput {
                case .waiting:
                    Text(strings.tr("Waiting for verification of the original lossless Bayer codes…",
                                    "Ждём проверки исходных сжатых отсчётов Bayer…"))
                        .font(.caption).foregroundStyle(.secondary)
                case .proofFailed:
                    refusalView(.source,proofFailed:true)
                        #if DEBUG && targetEnvironment(simulator)
                        .task {await recordVisible(.refused(.source))}
                        #endif
                case .refused(let reason):
                    refusalView(reason)
                        #if DEBUG && targetEnvironment(simulator)
                        .task {await recordVisible(.refused(reason))}
                        #endif
                case .direct,.verified:
                    Text(strings.tr("Place one slightly tilted edge in the selected sensor region of an original RAW.",
                                    "Помести один слегка наклонённый край в выбранную область сенсора на исходном RAW."))
                        .font(.caption).foregroundStyle(.secondary)
                }
            case .running:
                HStack {
                    ProgressView().tint(amber)
                    Text(strings.tr("Analyzing one green Bayer site…","Анализируем один зелёный сайт Bayer…"))
                }.font(.caption).foregroundStyle(.secondary)
            case .ready(let ready):
                values(ready).accessibilityIdentifier("raw-sfr-result")
                #if DEBUG && targetEnvironment(simulator)
                    .task(id: request) {await recordVisible(.ready(ready))}
                #endif
            case .refused(let reason):
                refusalView(reason)
                #if DEBUG && targetEnvironment(simulator)
                    .task {await recordVisible(.refused(reason))}
                #endif
            }
        }
        .task(id: request) {
            guard let started = request, started.capture == input.id, started.field == field,
                  selectedInput.canMeasure else { return }
            let proof: VerifiedLosslessEdge?
            if case .verified(let verified) = selectedInput { proof = verified } else { proof = nil }
            do {
                let value = try await input.analyzeSlantedField(started.field, proof: proof)
                try Task.checkCancellation()
                guard isCurrent(started) else { return }
                outcome = .ready(value)
            } catch is CancellationError {
                return
            } catch let rejected as SlantedEdgeSFR.Refusal {
                guard !Task.isCancelled, isCurrent(started) else { return }
                outcome = .refused(rejected)
            } catch {
                guard !Task.isCancelled, isCurrent(started) else { return }
                outcome = .refused(.source)
            }
        }
        #if DEBUG && targetEnvironment(simulator)
        .task(id:selectedInput.key) {
            guard (1...2).contains(smokeRound),
                  ProcessInfo.processInfo.arguments.contains("--silverlab-sof3-sfr-smoke"),
                  case .verified=selectedInput,request==nil,!Task.isCancelled else {return}
            start()
        }
        .task(id:smokeRound) {
            guard (1...2).contains(smokeRound),
                  ProcessInfo.processInfo.arguments.contains("--silverlab-sfr-smoke") else {return}
            // Exercise the production action, not an engine-only report.
            do {try await Task.sleep(nanoseconds:250_000_000)} catch {return}
            guard !Task.isCancelled else {return}
            start()
        }
        .task(id: selectedInput.key) {
            guard (1...2).contains(smokeRound), let mode = fieldSmokeMode, request == nil,
                  field == .center, selectedInput.canMeasure, !Task.isCancelled else { return }
            if mode == "plain-o8" || smokeRound == 2 { select(.bottomRight) }
            start()
        }
        #endif
    }

    private var isRunning: Bool { if case .running = outcome { return true }; return false }

    private func isCurrent(_ started: Request) -> Bool {
        request == started && started.capture == input.id && started.field == field
    }

    private func select(_ choice: NativeSfrField) {
        guard choice != field else { return }
        request = nil       // invalidate any late completion before SwiftUI cancels its task
        outcome = .idle
        field = choice
    }

    private func start() {
        guard !isRunning, selectedInput.canMeasure else { return }
        outcome = .running
        request = Request(capture: input.id, field: field)
    }

    private func fieldTitle(_ field: NativeSfrField) -> String {
        switch field {
        case .topLeft: return strings.tr("Top left", "Сверху слева")
        case .top: return strings.tr("Top center", "Сверху по центру")
        case .topRight: return strings.tr("Top right", "Сверху справа")
        case .left: return strings.tr("Middle left", "Слева по центру")
        case .center: return strings.tr("Center", "Центр")
        case .right: return strings.tr("Middle right", "Справа по центру")
        case .bottomLeft: return strings.tr("Bottom left", "Снизу слева")
        case .bottom: return strings.tr("Bottom center", "Снизу по центру")
        case .bottomRight: return strings.tr("Bottom right", "Снизу справа")
        }
    }

    func refusalView(_ reason:SlantedEdgeSFR.Refusal,proofFailed:Bool=false)->some View {
        let description=proofFailed
            ? strings.tr("original lossless Bayer codes could not be verified.",
                         "исходные сжатые отсчёты Bayer не подтверждены.")
            : refusal(reason)
        return Text(strings.tr("Edge not measured: ","Край не измерен: ")+description)
            .font(.caption).accessibilityIdentifier("raw-sfr-refusal")
    }

    func values(_ value: MeasuredSfrField) -> some View {
        let r = value.measurement.roi, e = value.measurement.response
        let centerX = r.originX + SlantedEdgeSFR.side, centerY = r.originY + SlantedEdgeSFR.side
        let a = value.area
        let relative = "(\(centerX - a.left)/\(a.width), \(centerY - a.top)/\(a.height))"
        let axis=e.axis == .nearVertical ? strings.tr("vertical","вертикали") :
            strings.tr("horizontal","горизонтали")
        let unit=strings.tr("cycles/G sample","цикла/шаг G")
        let phases=e.phaseCounts.map(String.init).joined(separator:"/")
        return VStack(alignment:.leading,spacing:4) {
            Text("SFR50: \(threshold(e.sfr50)) · SFR10: \(threshold(e.sfr10))")
                .font(.system(.caption,design:.monospaced)).foregroundStyle(amber)
            Text(strings.tr(
                "\(display(e.angleDegrees))° from \(axis) · dark→light (\(display(e.normalX)), \(display(e.normalY)))",
                "\(display(e.angleDegrees))° от \(axis) · тёмное→светлое (\(display(e.normalX)), \(display(e.normalY)))"
            ))
            Text(strings.tr(
                "Band: 0–\(e.usableMaximum) \(unit) · phases \(phases). Sensor axes, not EXIF.",
                "Полоса: 0–\(e.usableMaximum) \(unit) · фазы \(phases). Оси сенсора, не EXIF."
            ))
            Text(strings.tr(
                "\(r.width)×\(r.height) G in red row · RAW ROI origin (\(r.originX),\(r.originY)). 1 G step = 2 sensor pixels.",
                "\(r.width)×\(r.height) G в красном ряду · начало области RAW (\(r.originX),\(r.originY)). 1 шаг G = 2 пикселя сенсора."
            ))
            Text(strings.tr(
                "Actual center (\(centerX),\(centerY)) · relative to ActiveArea \(relative).",
                "Фактический центр (\(centerX),\(centerY)) · доли ActiveArea \(relative)."
            ))
            .accessibilityIdentifier("raw-sfr-center")
            Text(strings.tr("Whole capture chain, not lens MTF.","Весь тракт, не MTF объектива."))
        }.font(.caption)
    }

    private func display(_ x:Double)->String {String(format:"%.4f",locale:Locale(identifier:"en_US_POSIX"),x)}
    private func threshold(_ x:Double?)->String {x.map(display) ?? strings.tr("not reached","не достигнут")}
    private func refusal(_ r:SlantedEdgeSFR.Refusal)->String {
        switch r {
        case .source:return strings.tr(
            "requires verified original Bayer codes in a Files DNG that declares no prior noise reduction.",
            "нужен DNG из «Файлов» с подтверждёнными исходными отсчётами Bayer и отметкой об отсутствии шумоподавления.")
        case .size:return strings.tr("a 256×256 sensor crop does not fit at the selected position.",
                                     "в выбранной позиции не помещается область 256×256 пикселей сенсора.")
        case .levels:return strings.tr("the selected crop contains black-floor or clipped codes.",
                                       "в выбранной области есть отсчёты на/ниже чёрного либо на/выше белого.")
        case .contrast:return strings.tr("edge contrast is unsuitable.","неподходящий контраст края.")
        case .plateaus:return strings.tr("brightness varies along the edge.","яркость меняется вдоль края.")
        case .isolation:return strings.tr("no single isolated edge.","нет одного изолированного края.")
        case .trajectory:return strings.tr("edge is not reliably straight.","прямой край не подтверждён.")
        case .angle:return strings.tr("tilt is outside 2.5–9°.","наклон вне 2,5–9°.")
        case .margins:return strings.tr("edge is too close to the crop boundary.","край слишком близко к границе области.")
        case .phases:return strings.tr("insufficient subpixel coverage.","недостаточно субпиксельных отсчётов.")
        case .halo:return strings.tr("strong halo or ringing.","сильный ореол или звон.")
        case .response:return strings.tr("the transition is not reliable.","недостоверная характеристика перехода.")
        case .ambiguous:return strings.tr("edge direction is ambiguous.","направление края неоднозначно.")
        }
    }

    #if DEBUG && targetEnvironment(simulator)
    private var fieldSmokeMode: String? {
        let args = ProcessInfo.processInfo.arguments
        guard let i = args.firstIndex(of: "--silverlab-field-sfr-smoke"), i + 1 < args.count else { return nil }
        return args[i + 1]
    }

    @MainActor
    private func recordVisible(_ visible:Outcome) async {
        let args=ProcessInfo.processInfo.arguments
        let lossless=args.contains("--silverlab-sof3-sfr-smoke")
        let fieldMode = fieldSmokeMode, selectedField = field, started = request
        guard (1...2).contains(smokeRound),
              lossless || fieldMode != nil || args.contains("--silverlab-sfr-smoke") else {return}
        // The visible result/refusal view owns the marker and allows its first
        // compositing pass before host captures a checked screenshot.
        do {try await Task.sleep(nanoseconds:350_000_000)} catch {return}
        guard !Task.isCancelled, field == selectedField, request == started else {return}
        var values:[String:Any]
        switch visible {
        case .idle,.running:return
        case .refused(let reason):
            values=["panel":"visible","state":"refused","reason":reason.rawValue]
        case .ready(let m):
            let r=m.measurement.roi,e=m.measurement.response
            values=["panel":"visible","state":"ready","angle":e.angleDegrees,
                    "normal":[e.normalX,e.normalY],"axis":e.axis.rawValue,
                    "phases":e.phaseCounts,"max":e.usableMaximum,"curve":e.curve,
                    "sfr50":(e.sfr50 as Any?) ?? NSNull(),"sfr10":(e.sfr10 as Any?) ?? NSNull(),
                    "roi":["xy":[r.originX,r.originY],"sample":[r.sampleX,r.sampleY],"index":r.cfaIndex,
                           "width":r.width,"height":r.height,"white":r.white,"black":r.black]]
            if fieldMode != nil {
                let cx = r.originX + SlantedEdgeSFR.side, cy = r.originY + SlantedEdgeSFR.side
                values["center"] = [cx, cy]
                values["relative"] = [[cx - m.area.left, m.area.width], [cy - m.area.top, m.area.height]]
            }
        }
        let f=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        let prefix = fieldMode != nil ? "sl-m26" : (lossless ? "sl-m24" : "sl-m18")
        if fieldMode != nil {
            values["captureID"] = input.id.uuidString
            values["field"] = selectedField.rawValue
            values["strictWalks"] = smokeWalkCount
            values["bankWrites"] = smokeBankWrites
            if let started { values["request"] = started.stamp.uuidString }
        }
        if lossless {
            values["captureID"]=input.id.uuidString
            switch selectedInput {
            case .proofFailed:values["proof"]="storage"
            case .refused:values["proof"]="not_eligible"
            case .verified:values["proof"]="verified"
            case .waiting,.direct:return
            }
        }
        guard let json=try? JSONSerialization.data(withJSONObject:values,options:.sortedKeys) else {return}
        let stem = "\(prefix)-r\(smokeRound)"
        let visibleSuffix = fieldMode == nil ? "" : "-\(selectedField.rawValue)"
        try? json.write(to:f.appendingPathComponent("\(stem)\(visibleSuffix)-visible.json"),options:.atomic)
        if fieldMode == "wire12", smokeRound == 1, selectedField == .center {
            let change = f.appendingPathComponent("\(stem)-change.mock")
            for _ in 0..<600 {
                guard !Task.isCancelled, request == started, field == selectedField else { return }
                if FileManager.default.fileExists(atPath: change.path) {
                    select(.topLeft)
                    start()
                    return
                }
                do {try await Task.sleep(nanoseconds:200_000_000)} catch {return}
            }
            return
        }
        let close=f.appendingPathComponent("\(stem)-close.mock")
        // Each visible smoke round owns its own bounded host-close wait.
        for _ in 0..<600 { // At most about 120 seconds; cancellation still ends the wait.
            if FileManager.default.fileExists(atPath:close.path) {
                if !Task.isCancelled {smokeDismiss?()}
                return
            }
            do {try await Task.sleep(nanoseconds:200_000_000)} catch {return}
        }
    }
    #endif
}
