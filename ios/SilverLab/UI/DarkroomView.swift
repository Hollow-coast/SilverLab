import Metal
import SwiftUI

struct DarkroomView: View {
    let capture: RawCaptureData
    @Binding var settings: DevelopmentSettings
    @ObservedObject var strings = AppStrings.shared
    let onBack: () -> Void

    @State private var linearTex: MTLTexture?
    @State private var developedImage: UIImage?
    @State private var isDeveloping = false
    @State private var activeTab = 0
    @State private var grainZoom = 1
    @State private var saveBanner: String?

    private let amber = Color(red: 0.91, green: 0.55, blue: 0.31)
    private let cyan = Color(red: 0.15, green: 0.97, blue: 0.78)
    private let panelBg = Color(red: 0.086, green: 0.086, blue: 0.102)

    var body: some View {
        VStack(spacing: 8) {
            // Top bar
            HStack {
                Button(action: onBack) {
                    Image(systemName: "chevron.left").foregroundColor(.white).font(.title3)
                }
                Spacer()
                VStack(spacing: 2) {
                    Text("\(settings.stock.name) → \(settings.scanner.name)")
                        .font(.system(size: 11, weight: .bold, design: .monospaced))
                        .foregroundColor(amber).lineLimit(1)
                    Text(capture.label)
                        .font(.system(size: 9, design: .monospaced)).foregroundColor(.gray)
                }
                Spacer()
                Button { exportCurrent() } label: {
                    Image(systemName: "square.and.arrow.down").foregroundColor(amber).font(.title3)
                }
                .disabled(developedImage == nil)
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
                        pill(settings.viewAsNegative ? strings.tr("NEGATIVE ●", "НЕГАТИВ ●") : strings.tr("NEGATIVE", "НЕГАТИВ"), active: settings.viewAsNegative) {
                            settings.viewAsNegative.toggle()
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
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(FilmStock.all) { st in
                                Button { settings.stock = st } label: {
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
                } else if activeTab == 2 {
                    VStack(alignment: .leading, spacing: 8) {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                ForEach(ScannerProfile.all) { sc in
                                    Button { settings.scanner = sc } label: {
                                        Text(sc.name).font(.system(size: 10, weight: .bold, design: .monospaced))
                                            .foregroundColor(sc.id == settings.scanner.id ? amber : .white)
                                            .padding(.horizontal, 10).padding(.vertical, 8)
                                            .background(Color(white: 0.14)).cornerRadius(10)
                                    }
                                }
                            }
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
                            sliderRow(strings.tr("TANK PUSH / PULL", "ПУШ / ПУЛЛ В БАЧКЕ"), value: $settings.chemicalPushStops, range: -1.5...3.0)
                            sliderRow(strings.tr("GRAIN SCALE", "РАЗМЕР ЗЕРНА"), value: $settings.grainScale, range: 0...2.0)
                            sliderRow(strings.tr("HALATION", "ГАЛЯЦИЯ"), value: $settings.halationScale, range: 0...2.0)
                            sliderRow(strings.tr("CONTRAST", "КОНТРАСТ"), value: $settings.printContrast, range: 0.65...1.45)
                            Toggle(strings.tr("VINTAGE 35MM LENS (COS⁴ + CA)", "ВИНТАЖНЫЙ 35ММ ОБЪЕКТИВ"), isOn: $settings.vintageLensEnabled)
                                .font(.system(size: 10, design: .monospaced)).tint(amber)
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
        .onAppear { decodeAndRender() }
        .onChange(of: settings) { _, _ in renderCurrent() }
        .onChange(of: grainZoom) { _, _ in renderCurrent() }
    }

    private func decodeAndRender() {
        DispatchQueue.global(qos: .userInitiated).async {
            let tex = MetalFilmEngine.shared.decodeLinearTexture(from: capture, maxDim: 1600)
            DispatchQueue.main.async {
                self.linearTex = tex
                self.renderCurrent()
            }
        }
    }

    private func renderCurrent() {
        guard let tex = linearTex else { return }
        let curSettings = settings
        let z = Float(grainZoom)
        let span = 1.0 / z
        let crop = SIMD4<Float>((1.0 - span) * 0.5, (1.0 - span) * 0.5, span, span)
        DispatchQueue.global(qos: .userInitiated).async {
            let img = MetalFilmEngine.shared.develop(linearTex: tex, settings: curSettings, cropRect: crop, mcSamples: z > 1 ? 8 : 3)
            DispatchQueue.main.async { self.developedImage = img }
        }
    }

    private func exportCurrent() {
        guard let img = developedImage else { return }
        MetalFilmEngine.shared.exportToPhotos(image: img) { res in
            switch res {
            case .success(let msg):
                saveBanner = msg
                DispatchQueue.main.asyncAfter(deadline: .now() + 3.5) { saveBanner = nil }
            case .failure(let err):
                saveBanner = "Error: \(err.localizedDescription)"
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
