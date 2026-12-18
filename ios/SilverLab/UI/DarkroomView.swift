import Metal
import SwiftUI
import UniformTypeIdentifiers

/// One system presenter for the existing D-76 archive and new color master.
enum DarkroomFilesDocument:FileDocument {
    case density(NegativeFile)
    case color(StagedPNG)

    static var readableContentTypes:[UTType] {[.silverLabNegative,.png]}
    var type:UTType {isColor ? .png : .silverLabNegative}
    var filename:String {isColor ? "SilverLab-Color-sRGB-16" : "SilverLab-D76"}
    var isColor:Bool {if case .color=self {return true};return false}

    init(configuration:ReadConfiguration)throws {throw CocoaError(.fileReadUnsupportedScheme)}
    func fileWrapper(configuration:WriteConfiguration)throws->FileWrapper {
        switch self {
        case .density(let document): return try document.fileWrapper(configuration:configuration)
        case .color(let file):return try Self.colorWrapper(file)
        }
    }
    static func colorWrapper(_ file:StagedPNG)throws->FileWrapper { try FileWrapper(url:file.file,options:[]) }
}

struct DarkroomView: View {
    let capture: RawCaptureData
    @Binding var settings: DevelopmentSettings
    @ObservedObject var strings = AppStrings.shared
    let onBack: () -> Void

    @State private var linearFrame: PreparedLinearFrame?
    @State private var developedImage: UIImage?
    @State private var isDeveloping = false
    @State private var previewError=false
    @State private var activeTab = 0
    @State private var grainZoom = 1
    @State private var assumedHp5Seconds: Double?
    @State private var manualHp5 = ""
    @State private var meteredHp5 = "10"
    @State private var renderGeneration = 0
    private static let renderer = DispatchQueue(label: "org.silverlab.darkroom.render", qos: .userInitiated)
    @State private var saveBanner: String?
    @State private var isExporting=false
    @State private var filesDocument:DarkroomFilesDocument?
    @State private var showFilesExporter=false
    @State private var colorCancellation:ColorMasterCancellation?
    @State private var rawCodeSheet:RawCodeLevelsRequest?
    #if DEBUG && targetEnvironment(simulator)
    @State private var rawCodeSmokeOpened=false
    @State private var sfrSmokeRound=0
    @State private var ptcSmokeRound=0
    @State private var densityProfileSmokeRound=0
    @State private var rawCodeSmokeSettings:DevelopmentSettings?
    @State private var rawCodeSmokeZoom:Int?
    @State private var rawCodeSmokePreview:Data?
    #endif

    private let amber = Color(red: 0.91, green: 0.55, blue: 0.31)
    private let cyan = Color(red: 0.15, green: 0.97, blue: 0.78)
    private let panelBg = Color(red: 0.086, green: 0.086, blue: 0.102)

    private var activeSampledPrint:SampledPrintPair? {
        guard let pair=settings.eligibleSampledPrint,MetalFilmEngine.shared.sampledPrintAvailable(pair) else {return nil}
        return pair
    }
    private var selectedScanner:ScannerProfile {settings.effectiveScanner(sampledPrintActive:activeSampledPrint != nil)}
    private var scannerName:String {
        guard let requested=settings.requestedSampledPrint else {return selectedScanner.name}
        if settings.displaysNegative {return strings.tr("NEGATIVE", "НЕГАТИВ")}
        if activeSampledPrint == nil {
            return requested == .endura ? strings.tr("Endura (analytic)", "Endura (аналитическая)")
                : strings.tr("Cineon (analytic)", "Cineon (аналитический)")
        }
        return selectedScanner.name
    }
    private var scannerOptions:[ScannerProfile] {
        guard let pair=settings.supportedSampledPrint,!settings.displaysNegative,
              MetalFilmEngine.shared.sampledPrintAvailable(pair) else {return ScannerProfile.all}
        let analog:ScannerProfile = pair == .endura ? .kodakEnduraRA4 : .cineonFlatLog
        let sampled:ScannerProfile = pair == .endura ? .kodakEnduraSampled : .kodak2383Sampled
        return ScannerProfile.all.flatMap {$0 == analog ? [$0,sampled] : [$0]}
    }

    var body: some View {
        VStack(spacing: 8) {
            // Top bar
            HStack {
                Button(action: onBack) {
                    Image(systemName: "chevron.left").foregroundColor(.white).font(.title3)
                }
                Spacer()
                VStack(spacing: 2) {
                    Text(settings.referenceD76Minutes == nil ? "\(settings.stock.name) → \(scannerName)" : "\(settings.stock.name) · D‑76 N")
                        .font(.system(size: 11, weight: .bold, design: .monospaced))
                        .foregroundColor(amber).lineLimit(1)
                    Text(capture.label + strings.tr(" · Export ≤4096 px / 12 MP", " · Экспорт ≤4096 px / 12 Мп"))
                        .font(.system(size: 9, design: .monospaced)).foregroundColor(.gray)
                    HStack(spacing:5) {
                        if capture.dngData != nil {
                            Text(rawNoiseCaption).font(.system(size:8,design:.monospaced)).foregroundColor(.secondary).lineLimit(1)
                        }
                        Button {rawCodeSheet=capture.rawCodeRequest} label:{
                            Text(strings.tr("RAW levels","Уровни RAW")).font(.system(size:10,weight:.semibold,design:.monospaced))
                                .fixedSize(horizontal:true,vertical:false)
                                .padding(.vertical,5).padding(.horizontal,3).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain).foregroundStyle(amber)
                        .disabled(isExporting || showFilesExporter)
                        .accessibilityIdentifier("raw-code-levels-open")
                    }
                }
                Spacer()
                exportControl
            }
            .padding(.horizontal, 12)

            // Developed Viewport
            ZStack {
                RoundedRectangle(cornerRadius: 14).fill(Color.black)
                if let img = developedImage {
                    Image(uiImage: img)
                        .resizable()
                        .scaledToFit()
                        .cornerRadius(12)
                } else if previewError {
                    Text(strings.tr("Preview unavailable. This device needs a supported image decoder and Metal GPU.",
                                    "Предпросмотр недоступен. Нужны поддерживаемый декодер и Metal GPU."))
                        .font(.caption).foregroundColor(.white).padding()
                } else {
                    ProgressView().tint(amber)
                }

                if let banner = saveBanner {
                    VStack {
                        Text(banner)
                            .font(.system(size: 10, weight: .bold, design: .monospaced))
                            .foregroundColor(Color(red: 0.62, green: 0.94, blue: 0.66))
                            .padding(.horizontal, 12).padding(.vertical, 6)
                            .background(Color(red: 0.04, green: 0.12, blue: 0.06))
                            .cornerRadius(8)
                            .onTapGesture { saveBanner = nil }
                        Spacer()
                    }
                    .padding(.top, 10)
                }

                VStack {
                    Spacer()
                    HStack(spacing: 8) {
                        if settings.referenceD76Minutes == nil {
                            pill(settings.viewAsNegative ? strings.tr("NEGATIVE ●", "НЕГАТИВ ●") : strings.tr("NEGATIVE", "НЕГАТИВ"), active: settings.viewAsNegative) {
                                settings.viewAsNegative.toggle()
                            }
                        } else {
                            Text("D‑76 ●").font(.system(size: 10, weight: .bold, design: .monospaced))
                                .padding(.horizontal,12).padding(.vertical,6).background(amber).foregroundColor(.black).cornerRadius(16)
                        }
                        pill("\(strings.tr("GRAIN", "ЗЕРНО")) \(grainZoom)×", active: grainZoom > 1) {
                            grainZoom = (grainZoom == 1) ? 4 : 1
                        }
                    }
                    .padding(.bottom, 10)
                }
            }
            .padding(.horizontal, 10)

            // 4 Darkroom Tabs
            HStack(spacing: 6) {
                tab(strings.tr("★ RECIPES", "★ РЕЦЕПТЫ"), 0)
                tab(strings.tr("FILM", "ПЛЁНКА"), 1)
                tab(strings.tr("SCANNER / LUT", "СКАНЕР / LUT"), 2)
                tab(strings.tr("SLIDERS", "НАСТРОЙКИ"), 3)
            }
            .padding(.horizontal, 10)

            // Control Deck
            Group {
                if activeTab == 0 {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(LabRecipe.all) { r in
                                Button { settings = r.settings } label: {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(r.name).font(.system(size: 11, weight: .bold, design: .monospaced)).foregroundColor(.white)
                                        Text(r.tag).font(.system(size: 9, design: .monospaced)).foregroundColor(cyan)
                                    }
                                    .padding(10).frame(width: 170, alignment: .leading)
                                    .background(Color(white: 0.14)).cornerRadius(10)
                                }
                            }
                        }
                    }
                } else if activeTab == 1 {
                    if let meta=ReferenceCatalog.shared.entry(settings.stock.profileId), let label=meta.mtfSummary {
                        VStack(alignment:.leading,spacing:2) {
                            Text(strings.tr("Film reference · ", "Паспорт плёнки · ") + label)
                            if let range=meta.mtfRange {
                                Text(strings.tr("— = no crossing within "+range+" cy/mm","— = нет пересечения в диапазоне "+range+" цикл/мм"))
                            }
                        }.font(.system(size: 10, design: .monospaced)).foregroundColor(cyan)
                    }
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(FilmStock.all) { st in
                                Button {
                                    settings.stock = st
                                    if st.profileId != "tmax100" {settings.d76Minutes=nil}
                                    if st.profileId != Hp5Reciprocity.profileID {
                                        settings.hp5Reciprocity=false;assumedHp5Seconds=nil
                                    }
                                } label: {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(st.name).font(.system(size: 11, weight: .bold, design: .monospaced))
                                            .foregroundColor(st.id == settings.stock.id ? amber : .white)
                                        Text("\(st.process) • ISO \(st.isoRating)").font(.system(size: 9, design: .monospaced)).foregroundColor(.gray)
                                    }
                                    .padding(10).frame(width: 164, alignment: .leading)
                                    .background(Color(white: 0.14)).cornerRadius(10)
                                }
                            }
                        }
                    }
                } else if activeTab == 2 && settings.referenceD76Minutes != nil {
                    Text(strings.tr("D-76 reference: neutral negative only. Scanner, paper and LUT are bypassed.",
                        "D‑76: только нейтральный негатив. Сканер, бумага и LUT не применяются."))
                        .font(.caption).foregroundColor(cyan)
                } else if activeTab == 2 {
                    VStack(alignment: .leading, spacing: 8) {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(scannerOptions) { sc in
                                    Button { settings.scanner = sc } label: {
                                        Text(sc.name).font(.system(size: 10, weight: .bold, design: .monospaced))
                                            .foregroundColor(sc.id == selectedScanner.id ? amber : .white)
                                            .padding(.horizontal, 10).padding(.vertical, 8)
                                            .background(Color(white: 0.14)).cornerRadius(10)
                                    }
                                    .accessibilityIdentifier("scanner-"+sc.id)
                                }
                            }
                        }
                        if activeSampledPrint == .endura {
                            Text(strings.tr("C1+C2 paper model · Portra 400 only · not a lab calibration",
                                            "Бумажная модель C1+C2 · только Portra 400 · не лабораторная калибровка"))
                                .accessibilityIdentifier("sampled-paper-active")
                                .font(.caption2).foregroundColor(cyan)
                        } else if activeSampledPrint == .projection2383 {
                            Text(strings.tr("Projection print model · Vision3 500T only · not a projector calibration",
                                            "Модель проекционной печати · только Vision3 500T · не калибровка проектора"))
                                .accessibilityIdentifier("sampled-projection-active")
                                .font(.caption2).foregroundColor(cyan)
                        } else if let requested=settings.requestedSampledPrint {
                            if settings.displaysNegative {
                                Text(requested == .endura
                                     ? strings.tr("Paper is bypassed in Negative.", "В режиме «Негатив» бумага не применяется.")
                                     : strings.tr("Projection print is bypassed in Negative.", "В режиме «Негатив» проекционная печать не применяется."))
                                    .font(.caption2).foregroundColor(cyan)
                            } else {
                                Text(requested == .endura
                                     ? strings.tr("C1+C2 unavailable for this film or device. Showing analytic Endura.",
                                                  "C1+C2 недоступна для этой плёнки или устройства. Показана аналитическая Endura.")
                                     : strings.tr("C1+C2 unavailable for this film or device. Showing analytic Cineon.",
                                                  "C1+C2 недоступна для этой плёнки или устройства. Используется аналитический Cineon."))
                                    .accessibilityIdentifier(requested == .endura ? "sampled-paper-fallback" : "sampled-projection-fallback")
                                    .font(.caption2).foregroundColor(cyan)
                            }
                        } else if let applicable=settings.supportedSampledPrint,!settings.displaysNegative,
                                  !MetalFilmEngine.shared.sampledPrintAvailable(applicable) {
                            Text(applicable == .endura
                                 ? strings.tr("C1+C2 paper model unavailable.", "Бумажная модель C1+C2 недоступна.")
                                 : strings.tr("C1+C2 projection print model unavailable.", "Модель проекционной печати C1+C2 недоступна."))
                                .font(.caption2).foregroundColor(.gray)
                        }
                        Text(strings.tr("OUTPUT 3D LUT (33³ TETRAHEDRAL)", "ВЫХОДНОЙ 3D LUT (33³)"))
                            .font(.system(size: 9, design: .monospaced)).foregroundColor(.gray)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 6) {
                                lutChip(strings.tr("NONE", "НЕТ"), id: nil)
                                ForEach(Lut3DRepository.shared.entries) { e in
                                    lutChip("\(e.referenceFilm) [\(e.license)]", id: e.id)
                                }
                                ForEach(LatentProfileRepository.shared.profileIds, id: \.self) { lid in
                                    lutChip("7-EV \(lid.uppercased())", id: "latent:\(lid)")
                                }
                            }
                        }
                    }
                } else {
                    ScrollView {
                        VStack(spacing: 6) {
                            sliderRow(strings.tr("EXPOSURE EV", "ЭКСПОЗИЦИЯ"), value: $settings.exposureEv, range: -2.5...2.5)
                            if settings.stock.profileId == Hp5Reciprocity.profileID { hp5Panel }
                            if settings.stock.profileId == "tmax100" {
                                Toggle(strings.tr("D-76 reference negative (beta)", "Паспортный негатив D‑76 (β)"), isOn:Binding(
                                    get: {settings.referenceD76Minutes != nil},
                                    set: {settings.d76Minutes = $0 ? 7.5 : nil}
                                )).font(.system(size:11,design:.monospaced)).tint(amber)
                            }
                            if let d76=settings.referenceD76Minutes {
                                Text(strings.tr("Small tank · 20 °C · daylight · diffuse visual","Малый бак · 20 °C · дневной свет · диффузная плотность"))
                                    .font(.caption2).foregroundColor(cyan)
                                HStack {
                                    ForEach([Float(6),7.5,10],id:\.self) { t in
                                        pill(String(format:"%g",t)+strings.tr(" min"," мин"),active:d76==t){settings.d76Minutes=t}
                                    }
                                }
                                sliderRow(strings.tr("Development time (min)","Время проявки (мин)"), value:Binding(
                                    get: {settings.referenceD76Minutes ?? 7.5},
                                    set: {settings.d76Minutes=($0*20).rounded()/20}
                                ),range:6...10)
                                if ![Float(6),7.5,10].contains(d76) {
                                    Text(strings.tr("Between published curves · interpolated", "Между кривыми · интерполяция")).font(.caption2).foregroundColor(cyan)
                                }
                                Text(strings.tr("logH −3.1…+0.6, capped at the measured boundaries. Push, grain, vintage optics and print are bypassed.",
                                    "logH −3,1…+0,6; за границами удерживается край измеренного диапазона. Пуш, зерно, оптика и печать не применяются."))
                                    .font(.caption2).foregroundColor(.secondary)
                            } else {
                            sliderRow(strings.tr("TANK PUSH / PULL", "ПУШ / ПУЛЛ В БАЧКЕ"), value: $settings.chemicalPushStops, range: -1.5...3.0)
                            if ReferenceCatalog.shared.entry(settings.stock.profileId)?.rms48 != nil && settings.chemicalPushStops == 0 {
                                Toggle(strings.tr("48 µm reference grain", "Зерно по паспорту 48 мкм"), isOn: Binding(
                                    get: { settings.grainMode == .rms48 },
                                    set: { settings.grainMode = $0 ? .rms48 : .physical }
                                )).font(.system(size: 11, design: .monospaced)).tint(amber)
                            }
                            if settings.grainMode == .rms48 && settings.chemicalPushStops == 0 && ReferenceCatalog.shared.entry(settings.stock.profileId)?.rms48 != nil {
                                Text(strings.tr("48 µm aperture RMS at one density. Texture and exposure response are modeled.",
                                       "Паспортная RMS на апертуре 48 мкм в одной точке. Рисунок и отклик по плотности моделируются."))
                                    .font(.caption2).foregroundColor(.secondary)
                            }
                            sliderRow(strings.tr("GRAIN STRENGTH", "ИНТЕНСИВНОСТЬ ЗЕРНА"), value: $settings.grainScale, range: 0...2.0)
                            Toggle(strings.tr("Conserve optical energy (beta)", "Сохранение энергии света (β)"), isOn:$settings.conservativeOptics)
                                .font(.system(size: 11, design: .monospaced)).tint(amber)
                            sliderRow(strings.tr("HALATION", "ГАЛЯЦИЯ"), value: $settings.halationScale, range: 0...2.0)
                            sliderRow(strings.tr("CONTRAST", "КОНТРАСТ"), value: $settings.printContrast, range: 0.65...1.45)
                            Toggle(strings.tr("VINTAGE 35MM LENS (COS⁴ + CA)", "ВИНТАЖНЫЙ 35ММ ОБЪЕКТИВ"), isOn: $settings.vintageLensEnabled)
                                .font(.system(size: 10, design: .monospaced)).tint(amber)
                            }
                        }
                    }
                    .frame(height: 185)
                }
            }
            .padding(10)
            .background(panelBg)
            .cornerRadius(14)
            .padding(.horizontal, 10)
            .padding(.bottom, 6)
        }
        .background(Color(red: 0.043, green: 0.043, blue: 0.051).ignoresSafeArea())
        .onAppear {
            #if DEBUG && targetEnvironment(simulator)
            let launch=ProcessInfo.processInfo.arguments
            if (settings.requestsSampledEndura && launch.contains("--silverlab-smoke")) ||
               (settings.requestedSampledPrint == .projection2383 &&
                (launch.contains("--silverlab-projection-smoke") || launch.contains("--silverlab-color16-smoke"))) {
                activeTab=2
            }
            #endif
            decodeAndRender()
        }
        .onChange(of: settings) { _, _ in renderCurrent() }
        .onChange(of: assumedHp5Seconds) { _, _ in renderCurrent() }
        .onChange(of: grainZoom) { _, _ in renderCurrent() }
        .onDisappear {colorCancellation?.cancel()}
        .onChange(of:capture.rawCodesIdentity) { _, _ in rawCodeSheet=nil }
        .sheet(item:$rawCodeSheet,onDismiss:rawCodeDismissed) { input in
            #if DEBUG && targetEnvironment(simulator)
            if densityProfileSmokeRound>0 {
                RawCodeLevelsSheet(input:input,densityProfileSmokeRound:densityProfileSmokeRound)
                    .id(input.id.uuidString+"-density-profile-"+String(densityProfileSmokeRound))
            } else if ptcSmokeRound>0 {
                RawCodeLevelsSheet(input:input,ptcSmokeRound:ptcSmokeRound)
                    .id(input.id.uuidString+"-ptc-"+String(ptcSmokeRound))
            } else if sfrSmokeRound>0 {
                RawCodeLevelsSheet(input:input,sfrSmokeRound:sfrSmokeRound)
                    .id(input.id.uuidString+"-sfr-"+String(sfrSmokeRound))
            } else {
                RawCodeLevelsSheet(input:input).id(input.id)
            }
            #else
            RawCodeLevelsSheet(input:input).id(input.id)
            #endif
        }
        .fileExporter(isPresented:$showFilesExporter,document:filesDocument,
                      contentTypes:[filesDocument?.type ?? .silverLabNegative],
                      defaultFilename:filesDocument?.filename ?? "SilverLab-D76",onCompletion:{ result in
            let color=filesDocument?.isColor == true
            filesDocument=nil
            if color {
                switch result {
                case .success:saveBanner=strings.tr("16-bit color PNG saved in Files","Цветной PNG 16 бит сохранён в «Файлах»")
                case .failure:saveBanner=strings.tr("Could not save the 16-bit color PNG.","Не удалось сохранить цветной PNG 16 бит.")
                }
            } else {
                switch result {
                case .success:saveBanner=strings.tr("Density negative saved in Files","Негатив плотности сохранён в «Файлах»")
                case .failure:saveBanner=strings.tr("Could not save the density negative.","Не удалось сохранить негатив плотности.")
                }
            }
        },onCancellation:{ filesDocument=nil })

    }

    @ViewBuilder private var exportControl:some View {
        if settings.referenceD76Minutes != nil {
            Menu {
                Button(strings.tr("Save image to Photos","Сохранить изображение в «Фото»"),action:exportCurrent)
                Button(strings.tr("Density negative (.slneg) · full frame","Негатив плотности (.slneg) · полный кадр"),action:exportDensity)
            } label: {
                Image(systemName:"square.and.arrow.down").foregroundColor(amber).font(.title3)
            }
            .disabled(isExporting || linearFrame == nil)
            .accessibilityIdentifier("reference-negative-export-menu")
        } else if ColorPrintMaster.accepts(capture,settings) {
            Menu {
                Button(strings.tr("Save image to Photos","Сохранить изображение в «Фото»"),action:exportCurrent)
                Button(strings.tr("Color PNG 16-bit · sRGB","Цветной PNG 16 бит · sRGB"),action:exportColorMaster)
                    .accessibilityIdentifier("color16-files-action")
            } label: {
                Image(systemName:"square.and.arrow.down").foregroundColor(amber).font(.title3)
            }
            .disabled(isExporting || linearFrame == nil || filesDocument != nil)
            .accessibilityIdentifier("color16-export-menu")
            .accessibilityHint(strings.tr("Color PNG: full frame up to 4096 px and 6 MP",
                                          "Цветной PNG: полный кадр до 4096 пикселей и 6 Мп"))
        } else {
            Button {exportCurrent()} label: {
                Image(systemName:"square.and.arrow.down").foregroundColor(amber).font(.title3)
            }
            .disabled(isExporting || linearFrame == nil)
            .accessibilityLabel(strings.tr("Save full frame, up to 4096 px and 12 MP","Сохранить полный кадр, до 4096 пикселей и 12 Мп"))
        }
    }

    private func exportDensity() {
        guard !isExporting,settings.referenceD76Minutes != nil else {return}
        let input=capture,snapshot=settings
        isExporting=true
        saveBanner=strings.tr("Rendering full-frame density…","Проявка плотности полного кадра…")
        Self.renderer.async {
            do {
                let archive=try MetalFilmEngine.shared.renderD76Archive(capture:input,settings:snapshot)
                DispatchQueue.main.async {
                    isExporting=false
                    saveBanner=nil
                    filesDocument = .density(NegativeFile(archive))
                    showFilesExporter=true
                }
            } catch {
                DispatchQueue.main.async {
                    isExporting=false
                    saveBanner=strings.tr("Could not save the density negative. Image export is unchanged.",
                                          "Не удалось сохранить негатив плотности. Экспорт изображения не изменён.")
                }
            }
        }
    }

    private func exportColorMaster() {
        guard !isExporting,filesDocument==nil,ColorPrintMaster.accepts(capture,settings) else {return}
        let input=capture,snapshot=settings,cancel=ColorMasterCancellation()
        colorCancellation=cancel
        isExporting=true
        saveBanner=strings.tr("Rendering full-frame PNG 16-bit · up to 6 MP…",
                              "Проявка полного кадра PNG 16 бит · до 6 Мп…")
        Self.renderer.async {
            do {
                let stage=try MetalFilmEngine.shared.renderColorMaster(capture:input,settings:snapshot,checkActive:cancel.check)
                DispatchQueue.main.async {
                    guard colorCancellation === cancel else {return}
                    isExporting=false;colorCancellation=nil
                    do {try cancel.check()} catch {saveBanner=nil;return}
                    saveBanner=nil
                    filesDocument = .color(stage)
                    showFilesExporter=true
                }
            } catch {
                DispatchQueue.main.async {
                    guard colorCancellation === cancel else {return}
                    isExporting=false;colorCancellation=nil
                    if error is CancellationError {saveBanner=nil;return}
                    switch error as? ColorPrintMasterError {
                    case .unsupportedGPU,.wrongPrecision:
                        saveBanner=strings.tr("16-bit color is unavailable on this device. No file created.",
                                              "16-битный цвет на этом устройстве недоступен. Файл не создан.")
                    case .missingOutputLUT:
                        saveBanner=strings.tr("The selected output processing is unavailable. No file created.",
                                              "Выбранная выходная обработка недоступна. Файл не создан.")
                    default:
                        saveBanner=strings.tr("Could not prepare the 16-bit color PNG. Original unchanged.",
                                              "Не удалось подготовить цветной PNG 16 бит. Оригинал не изменён.")
                    }
                }
            }
        }
    }

    private func decodeAndRender() {
        DispatchQueue.global(qos: .userInitiated).async {
            let frame = MetalFilmEngine.shared.prepareLinearFrame(from: capture, maxDim: 1600)
            DispatchQueue.main.async {
                self.linearFrame = frame
                self.previewError = frame == nil
                self.renderCurrent()
            }
        }
    }

    private func renderCurrent() {
        guard let frame = linearFrame else { return }
        let curSettings = settings
        let hp5Time=assumedHp5Seconds
        let z = Float(grainZoom)
        let span = 1.0 / z
        let crop = SIMD4<Float>((1.0 - span) * 0.5, (1.0 - span) * 0.5, span, span)
        renderGeneration += 1
        let generation = renderGeneration
        Self.renderer.async {
            guard DispatchQueue.main.sync(execute: { generation == self.renderGeneration }) else { return }
            let img = MetalFilmEngine.shared.develop(source:frame,settings:curSettings,cropRect:crop,mcSamples:z > 1 ? 8 : 3,
                                                     hp5Shutter:capture.hp5Shutter,assumedHp5Seconds:hp5Time)
            DispatchQueue.main.async {
                guard generation == self.renderGeneration else {return}
                self.developedImage=img; self.previewError=img == nil
                #if DEBUG && targetEnvironment(simulator)
                let smokeArgs=ProcessInfo.processInfo.arguments
                let isSfrSmoke=smokeArgs.contains("--silverlab-sfr-smoke") ||
                    smokeArgs.contains("--silverlab-sof3-sfr-smoke") ||
                    smokeArgs.contains("--silverlab-field-sfr-smoke")
                let isPtcSmoke=smokeArgs.contains("--silverlab-ptc-pair-smoke")
                let isProfileSmoke=smokeArgs.contains("--silverlab-density-profile-smoke")
                if img != nil,!rawCodeSmokeOpened,
                   smokeArgs.contains("--silverlab-raw-levels-smoke") || isSfrSmoke || isPtcSmoke || isProfileSmoke {
                    rawCodeSmokeOpened=true
                    sfrSmokeRound=isSfrSmoke ? 1 : 0
                    ptcSmokeRound=isPtcSmoke ? 1 : 0
                    densityProfileSmokeRound=isProfileSmoke ? 1 : 0
                    rawCodeSmokeSettings=settings;rawCodeSmokeZoom=grainZoom
                    rawCodeSmokePreview=img?.pngData()
                    rawCodeSheet=capture.rawCodeRequest
                }
                if let live=img?.cgImage,live.height>live.width,self.capture.dngData != nil,
                   ProcessInfo.processInfo.arguments.contains("--silverlab-orientation-smoke") {
                    let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
                    try? "Native portrait Darkroom preview assigned; Photos JPEG encoder tested separately (no Photos save)".write(
                        to:folder.appendingPathComponent("sl-m11-ui.txt"),atomically:true,encoding:.utf8)
                }
                if img != nil,self.activeTab==2,let pair=self.activeSampledPrint {
                    let launch=ProcessInfo.processInfo.arguments
                    let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
                    if pair == .endura,launch.contains("--silverlab-smoke") {
                        try? "C1+C2 selected; Darkroom preview rendered".write(
                            to:folder.appendingPathComponent("sl-paper-ui.txt"),atomically:true,encoding:.utf8)
                    } else if pair == .projection2383,launch.contains("--silverlab-projection-smoke") {
                        try? "Kodak 2383 C1+C2 selected; Darkroom preview rendered".write(
                            to:folder.appendingPathComponent("sl-2383-ui.txt"),atomically:true,encoding:.utf8)
                    } else if pair == .projection2383,launch.contains("--silverlab-color16-smoke"),
                              ColorPrintMaster.accepts(self.capture,curSettings) {
                        try? "Darkroom preview with Color PNG16 Files action; synthetic programmatic FileWrapper transfer, no Photos save".write(
                            to:folder.appendingPathComponent("sl-color16-ui.txt"),atomically:true,encoding:.utf8)
                    }
                }
                #endif
            }
        }
    }

    private func rawCodeDismissed() {
        #if DEBUG && targetEnvironment(simulator)
        let args=ProcessInfo.processInfo.arguments
        let losslessSfr=args.contains("--silverlab-sof3-sfr-smoke")
        let fieldSfr=args.contains("--silverlab-field-sfr-smoke")
        let sfr=args.contains("--silverlab-sfr-smoke") || losslessSfr || fieldSfr
        let ptc=args.contains("--silverlab-ptc-pair-smoke")
        let profile=args.contains("--silverlab-density-profile-smoke")
        guard rawCodeSmokeOpened,args.contains("--silverlab-raw-levels-smoke") || sfr || ptc || profile else{return}
        let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
        let unchanged=rawCodeSmokeSettings==settings && rawCodeSmokeZoom==grainZoom &&
            rawCodeSmokePreview != nil && rawCodeSmokePreview==developedImage?.pngData()
        if profile {
            let round=densityProfileSmokeRound,id=capture.rawCodeRequest.id
            let prefix="sl-m28-r"+String(round)
            var passed=unchanged
            do {
                try SilverLabApp.densityProfileSmokeExports(capture:capture,settings:settings,folder:folder,prefix:prefix+"-after")
                for ext in [".png",".jpg","-rgb16.png"] {
                    let before=try Data(contentsOf:folder.appendingPathComponent("sl-m28-before"+ext))
                    let after=try Data(contentsOf:folder.appendingPathComponent(prefix+"-after"+ext))
                    passed=passed && before==after
                }
            } catch {passed=false}
            let marker=(passed ? "DENSITY_PROFILE_CLOSED_UNCHANGED " : "DENSITY_PROFILE_CLOSE_FAILED ")+id.uuidString
            try? marker.write(to:folder.appendingPathComponent(prefix+"-closed.txt"),atomically:true,encoding:.utf8)
            let again=args.firstIndex(of:"--silverlab-density-profile-smoke").map {
                $0+1<args.count && args[$0+1]=="profile"
            } ?? false
            if passed,round==1,again {
                Task { @MainActor in
                    await Task.yield()
                    guard !Task.isCancelled,densityProfileSmokeRound==1,rawCodeSheet==nil,capture.rawCodeRequest.id==id
                    else {return}
                    densityProfileSmokeRound=2
                    rawCodeSheet=capture.rawCodeRequest
                }
            }
            return
        }
        if ptc {
            let round=ptcSmokeRound
            try? (unchanged ? "PTC_PAIR_CLOSED_UNCHANGED" : "PTC_PAIR_CLOSE_FAILED")
                .write(to:folder.appendingPathComponent("sl-m22-r\(round)-closed.txt"),atomically:true,encoding:.utf8)
            let repeatFlat=args.firstIndex(of:"--silverlab-ptc-pair-smoke").map {
                $0+1<args.count && args[$0+1]=="flat"
            } ?? false
            if unchanged,round==1,repeatFlat {
                Task { @MainActor in
                    do {try await Task.sleep(nanoseconds:300_000_000)} catch {return}
                    guard ptcSmokeRound==1,rawCodeSheet==nil else {return}
                    ptcSmokeRound=2
                    rawCodeSheet=capture.rawCodeRequest
                }
            }
            return
        }
        if fieldSfr {
            let round = sfrSmokeRound, id = capture.rawCodeRequest.id
            let marker = (unchanged ? "SFR_FIELD_CLOSED_UNCHANGED " : "SFR_FIELD_CLOSE_FAILED ") + id.uuidString
            try? marker.write(to: folder.appendingPathComponent("sl-m26-r\(round)-closed.txt"),
                              atomically: true, encoding: .utf8)
            let reopen = args.firstIndex(of: "--silverlab-field-sfr-smoke").map {
                $0 + 1 < args.count && args[$0 + 1] == "wire12"
            } ?? false
            if unchanged, round == 1, reopen {
                Task { @MainActor in
                    await Task.yield()
                    guard !Task.isCancelled, sfrSmokeRound == 1, rawCodeSheet == nil,
                          capture.rawCodeRequest.id == id else { return }
                    sfrSmokeRound = 2
                    rawCodeSheet = capture.rawCodeRequest
                }
            }
            return
        }
        if losslessSfr {
            let round=sfrSmokeRound,id=capture.rawCodeRequest.id
            let marker=(unchanged ? "SFR_CLOSED_UNCHANGED " : "SFR_CLOSE_FAILED ")+id.uuidString
            try? marker.write(to:folder.appendingPathComponent("sl-m24-r\(round)-closed.txt"),
                              atomically:true,encoding:.utf8)
            let vertical=args.firstIndex(of:"--silverlab-sof3-sfr-smoke").map {
                $0+1<args.count && args[$0+1]=="vertical12"
            } ?? false
            if unchanged,round==1,vertical {
                Task { @MainActor in
                    await Task.yield()
                    guard !Task.isCancelled,sfrSmokeRound==1,rawCodeSheet==nil,capture.rawCodeRequest.id==id
                    else {return}
                    sfrSmokeRound=2
                    rawCodeSheet=capture.rawCodeRequest
                }
            }
            return
        }
        if sfr {
            let round=sfrSmokeRound
            try? (unchanged ? "SFR_CLOSED_UNCHANGED" : "SFR_CLOSE_FAILED")
                .write(to:folder.appendingPathComponent("sl-m18-r\(round)-closed.txt"),atomically:true,encoding:.utf8)
            if unchanged && round==1 {
                // The first disclosure actually dismissed. Reopen the same
                // snapshot through its real SwiftUI presentation after dismissal.
                Task { @MainActor in
                    do {try await Task.sleep(nanoseconds:300_000_000)} catch {return}
                    guard sfrSmokeRound==1,rawCodeSheet==nil else {return}
                    sfrSmokeRound=2
                    rawCodeSheet=capture.rawCodeRequest
                }
            }
            return
        }
        try? (unchanged ? "RAW_LEVELS_CLOSED_UNCHANGED" : "RAW_LEVELS_CLOSE_FAILED")
            .write(to:folder.appendingPathComponent("sl-m14-closed.txt"),atomically:true,encoding:.utf8)
        #endif
    }

    private func exportCurrent() {
        guard !isExporting else { return }
        let snapshot=settings, input=capture, hp5Time=assumedHp5Seconds
        let reciprocity=Hp5Reciprocity.resolve(profileID:snapshot.stock.profileId,enabled:snapshot.hp5Reciprocity,
                                              shutter:input.hp5Shutter,assumed:hp5Time)
        isExporting=true
        saveBanner=strings.tr("Rendering full frame…","Проявка полного кадра…")
        Self.renderer.async {
            guard let img=MetalFilmEngine.shared.renderExport(capture:input,settings:snapshot,assumedHp5Seconds:hp5Time), let cg=img.cgImage else {
                DispatchQueue.main.async {
                    isExporting=false
                    saveBanner=strings.tr("Export failed. Original unchanged.","Не удалось выполнить экспорт. Оригинал не изменён.")
                }
                return
            }
            MetalFilmEngine.shared.exportToPhotos(image:img,reportedShutter:snapshot.activeHp5Reciprocity ? input.reportedShutterSeconds:nil,
                                                  reciprocity:reciprocity) { res in
                isExporting=false
                switch res {
                case .success:
                    saveBanner=strings.tr("Saved to Photos","Сохранено в Фото")+" · "+String(cg.width)+"×"+String(cg.height)
                case .failure(let err):
                    saveBanner=strings.tr("Could not save: ","Не удалось сохранить: ")+err.localizedDescription
                }
            }
        }
    }

    private var rawNoiseCaption: String {
        switch capture.noiseAssessment {
        case .reported: return strings.tr("DNG noise: reported (normalized)", "Шум DNG: профиль (норм.)")
        case .residual: return strings.tr("DNG noise: reported residual", "Шум DNG: остаточный профиль")
        case .unknownProcessing: return strings.tr("DNG noise: processing unknown", "Шум DNG: обработка неясна")
        case .absent: return strings.tr("DNG noise: no profile", "Шум DNG: нет профиля")
        case .unsupported: return strings.tr("DNG noise: unsupported source", "Шум DNG: источник не поддержан")
        case .malformed: return strings.tr("DNG noise: invalid metadata", "Шум DNG: неверные метаданные")
        }
    }

    private var hp5Panel: some View {
        VStack(alignment:.leading,spacing:6) {
            Toggle(strings.tr("HP5+ long-exposure reciprocity (beta)","HP5+ · длинная выдержка (β)"),isOn:Binding(
                get:{settings.activeHp5Reciprocity},
                set:{settings.hp5Reciprocity=$0; if !$0 {assumedHp5Seconds=nil}}
            )).font(.system(size:11,design:.monospaced)).tint(amber)
            if settings.activeHp5Reciprocity {
                let shutter=capture.hp5Shutter
                let solution=Hp5Reciprocity.resolve(profileID:settings.stock.profileId,enabled:true,
                                                     shutter:shutter,assumed:assumedHp5Seconds)
                if let r=solution {
                    let title=r.assumed ? strings.tr("Assumed single RAW","Задано: одиночный RAW")
                        : strings.tr("Actual Bayer shutter","Фактическая выдержка Bayer")
                    let time=String(format:"%.3f → %.3f",r.seconds,r.equivalentSeconds)
                    let ev=String(format:"%+.3f EV",r.deltaEv)
                    Text(title+": "+time+" "+strings.tr("s","с")+"; "+ev).font(.caption2).foregroundColor(cyan)
                } else {
                    Text(strings.tr("Inactive: no supported single-frame duration.",
                                    "Не применяется: нет подтверждённого времени одиночного кадра.")).font(.caption2)
                }
                if shutter.source == .importedCfaUnverified {
                    Text(strings.tr("Imported Bayer: EXIF alone does not establish a single exposure.",
                        "Импорт Bayer: EXIF сам по себе не доказывает, что снят один кадр.")).font(.caption2)
                    if let t=shutter.reportedSeconds,Hp5Reciprocity.equivalentDuration(t) != nil {
                        Button(strings.tr("Confirm single shot using EXIF","Подтвердить одиночный кадр по EXIF")
                               + " " + String(format:"%.3f",t)) {assumedHp5Seconds=t}
                            .font(.caption2).foregroundColor(cyan)
                    }
                    let typed=manualHp5.replacingOccurrences(of:",",with:".")
                    let actual=Double(typed)
                    TextField(strings.tr("Assumed actual shutter (s)","Заданная фактическая выдержка (с)"),text:$manualHp5)
                        .keyboardType(.decimalPad).font(.caption2).textFieldStyle(.roundedBorder)
                    HStack {
                        Button(strings.tr("Use for this shot only","Применить только к этому кадру")) {assumedHp5Seconds=actual}
                            .disabled(actual.flatMap{Hp5Reciprocity.equivalentDuration($0)}==nil)
                        if assumedHp5Seconds != nil {
                            Button(strings.tr("Clear","Сбросить")) {assumedHp5Seconds=nil}
                        }
                    }.font(.caption2)
                }
                TextField(strings.tr("Metered shutter (s), for real film","По экспонометру (с), для реальной плёнки"),text:$meteredHp5)
                    .keyboardType(.decimalPad).font(.caption2).textFieldStyle(.roundedBorder)
                let meter=Double(meteredHp5.replacingOccurrences(of:",",with:"."))
                if let t=meter.flatMap({Hp5Reciprocity.recommendedDuration($0)}) {
                    Text(strings.tr("Recommended film shutter:","Выдержка для плёнки:")+" "+String(format:"%.3f",t)+" "+strings.tr("s","с"))
                        .font(.caption2).foregroundColor(cyan)
                } else {
                    Text(strings.tr("Enter a time above 0 and up to 60 s.","Введите время больше нуля и до 60 с.")).font(.caption2)
                }
                Text(strings.tr("Meter guidance does not change this image. Pilot: metered ≤60 s, actual ≤213.49 s. HARMAN; no film test yet.",
                    "Совет экспонометра не меняет кадр. Пилот: по экспонометру ≤60 с, фактически ≤213,49 с. По HARMAN, без плёночной проверки."))
                    .font(.caption2).foregroundColor(.secondary)
            }
        }
    }

    private func pill(_ title: String, active: Bool, action: @escaping () -> Void) -> some View {
        Button(title, action: action)
            .font(.system(size: 10, weight: .bold, design: .monospaced))
            .foregroundColor(active ? .black : .white)
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(active ? amber : Color.black.opacity(0.72))
            .cornerRadius(16)
    }

    private func tab(_ title: String, _ idx: Int) -> some View {
        Button(title) { activeTab = idx }
            .font(.system(size: 9.5, weight: .bold, design: .monospaced))
            .foregroundColor(activeTab == idx ? amber : .gray)
            .frame(maxWidth: .infinity).padding(.vertical, 7)
            .background(activeTab == idx ? Color(red: 0.15, green: 0.11, blue: 0.08) : panelBg)
            .cornerRadius(8)
    }

    private func lutChip(_ title: String, id: String?) -> some View {
        let active = settings.outputLutId == id
        return Button(title) { settings.outputLutId = id }
            .font(.system(size: 9, weight: .bold, design: .monospaced))
            .foregroundColor(active ? cyan : .white)
            .padding(.horizontal, 9).padding(.vertical, 5)
            .background(active ? Color(red: 0.07, green: 0.16, blue: 0.15) : Color(white: 0.14))
            .cornerRadius(12)
    }

    private func sliderRow(_ label: String, value: Binding<Float>, range: ClosedRange<Float>) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            HStack {
                Text(label).font(.system(size: 9, design: .monospaced)).foregroundColor(.gray)
                Spacer()
                Text(String(format: "%.2f", value.wrappedValue)).font(.system(size: 9, weight: .bold, design: .monospaced)).foregroundColor(amber)
            }
            Slider(value: value, in: range).tint(amber)
        }
    }
}
