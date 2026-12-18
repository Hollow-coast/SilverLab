import SwiftUI

struct BayerSlantedEdgeSection: View {
    let input: RawCodeLevelsRequest
    var availability:Availability = .direct
    enum Availability {
        case direct,waiting,verified(VerifiedLosslessEdge),refused(SlantedEdgeSFR.Refusal),proofFailed

        var canMeasure:Bool {
            switch self {case .direct,.verified:return true; default:return false}
        }
        var key:Int {
            switch self {
            case .direct:return 0
            case .waiting:return 1
            case .verified:return 2
            case .refused:return 3
            case .proofFailed:return 4
            }
        }
    }
    #if DEBUG && targetEnvironment(simulator)
    var smokeRound=0
    var smokeDismiss:(()->Void)?
    #endif
    @ObservedObject private var strings=AppStrings.shared
    @State private var pass=0
    @State private var outcome: Outcome = .idle
    private let amber=Color(red:0.91,green:0.55,blue:0.31)

    private enum Outcome {
        case idle, running
        case ready(SlantedEdgeSFR.Measurement)
        case refused(SlantedEdgeSFR.Refusal)
    }

    var body: some View {
        VStack(alignment:.leading,spacing:6) {
            Button(action:start) {
                Text(strings.tr("Analyze slanted edge","Проверить наклонный край"))
                    .font(.system(.subheadline,design:.monospaced)).foregroundStyle(amber)
            }
            .accessibilityIdentifier("raw-sfr-measure")
            .disabled(isRunning || !availability.canMeasure)
            switch outcome {
            case .idle:
                switch availability {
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
                    Text(strings.tr("Center one slightly tilted edge in an original RAW.",
                                    "Помести один слегка наклонённый край в центр исходного RAW."))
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
                    .task {await recordVisible(.ready(ready))}
                #endif
            case .refused(let reason):
                refusalView(reason)
                #if DEBUG && targetEnvironment(simulator)
                    .task {await recordVisible(.refused(reason))}
                #endif
            }
        }
        .task(id:input.id.uuidString+"-"+String(pass)) {
            guard pass>0,availability.canMeasure else {return}
            let proof:VerifiedLosslessEdge?
            if case .verified(let verified)=availability {proof=verified} else {proof=nil}
            do {
                let value=try await input.analyzeSlantedEdge(proof:proof)
                try Task.checkCancellation()
                outcome = .ready(value)
            } catch is CancellationError {
                return
            } catch let rejected as SlantedEdgeSFR.Refusal {
                guard !Task.isCancelled else {return}
                outcome = .refused(rejected)
            } catch {
                guard !Task.isCancelled else {return}
                outcome = .refused(.source)
            }
        }
        #if DEBUG && targetEnvironment(simulator)
        .task(id:availability.key) {
            guard (1...2).contains(smokeRound),
                  ProcessInfo.processInfo.arguments.contains("--silverlab-sof3-sfr-smoke"),
                  case .verified=availability,pass==0,!Task.isCancelled else {return}
            // Wait for the actual completed shared proof, then call the same
            // action as the button. No timer supplies readiness.
            start()
        }
        .task(id:smokeRound) {
            guard (1...2).contains(smokeRound),
                  ProcessInfo.processInfo.arguments.contains("--silverlab-sfr-smoke") else {return}
            // Exercise the same action as the visible button, not the engine or
            // a fabricated UI response. This is not a manual/user tap.
            do {try await Task.sleep(nanoseconds:250_000_000)} catch {return}
            guard !Task.isCancelled else {return}
            start()
        }
        #endif
    }

    private var isRunning:Bool {if case .running=outcome {return true};return false}
    private func start() {guard !isRunning,availability.canMeasure else {return};outcome = .running;pass += 1}

    func refusalView(_ reason:SlantedEdgeSFR.Refusal,proofFailed:Bool=false)->some View {
        let description=proofFailed
            ? strings.tr("original lossless Bayer codes could not be verified.",
                         "исходные сжатые отсчёты Bayer не подтверждены.")
            : refusal(reason)
        return Text(strings.tr("Edge not measured: ","Край не измерен: ")+description)
            .font(.caption).accessibilityIdentifier("raw-sfr-refusal")
    }

    func values(_ m:SlantedEdgeSFR.Measurement)->some View {
        let r=m.roi,e=m.response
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
        case .size:return strings.tr("active area is too small for a 256×256 sensor crop.",
                                     "активная область меньше 256×256 пикселей сенсора.")
        case .levels:return strings.tr("the central crop contains black-floor or clipped codes.",
                                       "в центре есть отсчёты на/ниже чёрного либо на/выше белого.")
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
    @MainActor
    private func recordVisible(_ visible:Outcome) async {
        let args=ProcessInfo.processInfo.arguments
        let lossless=args.contains("--silverlab-sof3-sfr-smoke")
        guard (1...2).contains(smokeRound),lossless || args.contains("--silverlab-sfr-smoke") else {return}
        // The visible result/refusal view owns the marker and allows its first
        // compositing pass before host captures a checked screenshot.
        do {try await Task.sleep(nanoseconds:350_000_000)} catch {return}
        guard !Task.isCancelled else {return}
        var values:[String:Any]
        switch visible {
        case .idle,.running:return
        case .refused(let reason):
            values=["panel":"visible","state":"refused","reason":reason.rawValue]
        case .ready(let m):
            let r=m.roi,e=m.response
            values=["panel":"visible","state":"ready","angle":e.angleDegrees,
                    "normal":[e.normalX,e.normalY],"axis":e.axis.rawValue,
                    "phases":e.phaseCounts,"max":e.usableMaximum,"curve":e.curve,
                    "sfr50":(e.sfr50 as Any?) ?? NSNull(),"sfr10":(e.sfr10 as Any?) ?? NSNull(),
                    "roi":["xy":[r.originX,r.originY],"sample":[r.sampleX,r.sampleY],"index":r.cfaIndex,
                           "width":r.width,"height":r.height,"white":r.white,"black":r.black]]
        }
        let f=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        let prefix=lossless ? "sl-m24" : "sl-m18"
        if lossless {
            values["captureID"]=input.id.uuidString
            switch availability {
            case .proofFailed:values["proof"]="storage"
            case .refused:values["proof"]="not_eligible"
            case .verified:values["proof"]="verified"
            case .waiting,.direct:return
            }
        }
        guard let json=try? JSONSerialization.data(withJSONObject:values,options:.sortedKeys) else {return}
        try? json.write(to:f.appendingPathComponent("\(prefix)-r\(smokeRound)-visible.json"),options:.atomic)
        let close=f.appendingPathComponent("\(prefix)-r\(smokeRound)-close.mock")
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
