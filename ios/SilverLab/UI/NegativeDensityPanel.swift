import SwiftUI

struct NegativeDensityPanel:View {
    let archive:NegativeArchive
    @Environment(\.dismiss) private var dismiss
    @State private var state=NegativeDensityDetails.State.loading

    var body:some View {
        VStack(alignment:.leading,spacing:14) {
            HStack {
                Spacer()
                Button(action:{dismiss()}) {Text(AppStrings.shared.tr("Close","Закрыть"))}
                    .tint(.orange).accessibilityIdentifier("negative-density-close")
            }
            ScrollView { NegativeDensityDetails(state:state).frame(maxWidth:.infinity,alignment:.leading) }
            Spacer(minLength:0)
        }
        .padding()
        .accessibilityIdentifier("negative-density-panel")
        .task {
            do {
                let result=try await NegativeDensityStats.measureOffMain(archive)
                state=result.map(NegativeDensityDetails.State.ready) ?? .tooSmall
            } catch {
                // The task belongs to this sheet instance; cancellation publishes no result.
            }
        }
        #if DEBUG && targetEnvironment(simulator)
        .task(id:state) {await smokeVisible()}
        #endif
    }

    #if DEBUG && targetEnvironment(simulator)
    @MainActor private func smokeVisible()async {
        guard ProcessInfo.processInfo.arguments.contains("--silverlab-negative-density-smoke"),
              state != .loading else {return}
        do {try await Task.sleep(nanoseconds:350_000_000)} catch {return}
        guard !Task.isCancelled else {return}
        let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        let value:DensitySmokeReport
        switch state {
        case .loading:return
        case .tooSmall:value=DensitySmokeReport(state:"too_small",result:nil)
        case .ready(let result):value=DensitySmokeReport(state:"ready",result:result)
        }
        do {
            let encoder=JSONEncoder()
            encoder.outputFormatting=[.sortedKeys]
            try encoder.encode(value).write(to:folder.appendingPathComponent("sl-m20-visible.json"),options:.atomic)
        } catch {return}
        let close=folder.appendingPathComponent("sl-m20-close.mock")
        for _ in 0..<600 {
            if FileManager.default.fileExists(atPath:close.path) {
                guard !Task.isCancelled else {return}
                dismiss()
                return
            }
            do {try await Task.sleep(nanoseconds:200_000_000)} catch {return}
        }
    }

    private struct DensitySmokeReport:Encodable {
        let state:String
        let result:NegativeDensityStats.Result?
    }
    #endif
}

/// The same user-visible report content is used by the actual panel and native view tests.
struct NegativeDensityDetails:View {
    enum State:Hashable {
        case loading,tooSmall,ready(NegativeDensityStats.Result)

    }

    let state:State
    @ObservedObject private var strings=AppStrings.shared
    var body:some View {
        VStack(alignment:.leading,spacing:10) {
            Text(strings.tr("Central density","Плотность в центре"))
                .font(.title2.bold()).foregroundStyle(.orange)
            switch state {
            case .loading:
                Text(strings.tr("Reading saved codes…","Читаем сохранённые коды…"))
            case .tooSmall:
                Text(strings.tr(
                    "Cannot measure this area: the saved plane must be at least 64 × 64 pixels.",
                    "Для отсчёта нужна сохранённая плоскость не меньше 64 × 64 пикселей."))
            case .ready(let r):
                Text(strings.tr(
                    "Modeled absolute diffuse visual density (base + fog included). Not a densitometer reading.",
                    "Модельная абсолютная диффузная визуальная плотность, включая подложку и вуаль. Не замер денситометра."))
                Text(String(format:strings.tr(
                    "Stored area: x=%d, y=%d · %d×%d · n=%d (top-left origin)",
                    "Участок архива: x=%d, y=%d · %d×%d · n=%d (от верхнего левого угла)"),
                            r.x,r.y,r.side,r.side,r.count))
                VStack(alignment:.leading,spacing:6) {
                    Text(strings.tr("Mean D: ","Средняя D: ") + Self.format(r.meanD))
                    Text(strings.tr("Spatial σ(D): ","Разброс σ(D): ") + Self.formatSpread(r.spatialSdD))
                    Text(strings.tr("Min / max D: ","Мин. / макс. D: ") +
                         Self.format(r.minD) + " / " + Self.format(r.maxD))
                    Text(strings.tr("From mean transmission (D_T): ","По среднему пропусканию (D_T): ") +
                         Self.format(r.transmissionEquivalentD))
                }.monospacedDigit()
                Text(strings.tr(
                    "D_T is the density of a uniform area with the same mean transmission. σ describes spatial variation, not measurement error. File step: 4/65535 D.",
                    "D_T — плотность равномерного участка с таким же средним пропусканием. σ описывает разброс по участку, а не погрешность замера. Шаг файла: 4/65535 D."))
            }
        }.font(.subheadline)
    }

    static func format(_ d:Double)->String {String(format:"%.5f",locale:Locale(identifier:"en_US_POSIX"),d)}
    static func formatSpread(_ d:Double)->String { d>0 && d<0.00001 ? "<0.00001" : format(d) }
}
