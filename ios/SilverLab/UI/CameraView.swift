import AVFoundation
import PhotosUI
import UniformTypeIdentifiers
import SwiftUI

struct CameraPreviewRepresentable: UIViewRepresentable {
    let session: AVCaptureSession

    func makeUIView(context: Context) -> PreviewUIView {
        let v = PreviewUIView()
        v.previewLayer.session = session
        v.previewLayer.videoGravity = .resizeAspectFill
        return v
    }

    func updateUIView(_ uiView: PreviewUIView, context: Context) {}

    final class PreviewUIView: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    }
}

struct CameraView: View {
    @ObservedObject var camera: RawCameraManager
    @ObservedObject var strings = AppStrings.shared
    @Binding var settings: DevelopmentSettings
    let onCaptured: (RawCaptureData) -> Void

    @State private var selectedTab = 0
    @State private var showDiagnostics = false
    @State private var pickedPhoto: PhotosPickerItem?
    @State private var pickFile=false
    @State private var importFailed=false

    private let amber = Color(red: 0.91, green: 0.55, blue: 0.31)
    private let cyan = Color(red: 0.15, green: 0.97, blue: 0.78)
    private let panelBg = Color(red: 0.086, green: 0.086, blue: 0.102)

    var body: some View {
        VStack(spacing: 8) {
            // Header
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text("SILVERLAB 0.40.1")
                        .font(.system(size: 15, weight: .bold, design: .monospaced))
                        .foregroundColor(amber)
                    let sampled=settings.eligibleSampledPrint.map {MetalFilmEngine.shared.sampledPrintAvailable($0)} ?? false
                    Text("\(settings.stock.name) → \(settings.effectiveScanner(sampledPrintActive:sampled).name)")
                        .font(.system(size: 10, design: .monospaced))
                        .foregroundColor(.gray)
                        .lineLimit(1)
                }
                Spacer()
                Button(strings.isRussian ? "RU" : "EN") {
                    strings.isRussian.toggle()
                }
                .font(.system(size: 10, weight: .bold, design: .monospaced))
                .foregroundColor(amber)
                .padding(.horizontal, 8).padding(.vertical, 5)
                .background(panelBg).cornerRadius(8)

                Button { showDiagnostics = true } label: {
                    Image(systemName: "info.circle")
                        .foregroundColor(.gray)
                }
                .padding(.leading, 4)
            }
            .padding(.horizontal, 12)

            // Live 3:4 Viewfinder
            ZStack {
                CameraPreviewRepresentable(session: camera.session)
                    .aspectRatio(3.0 / 4.0, contentMode: .fit)
                    .cornerRadius(16)
                    .overlay(
                        VStack {
                            HStack {
                                Spacer()
                                if camera.supportsProRaw {
                                    Button(camera.useProRaw ? "ProRAW" : "BAYER RAW") {
                                        camera.useProRaw.toggle()
                                    }
                                    .font(.system(size: 10, weight: .bold, design: .monospaced))
                                    .foregroundColor(.black)
                                    .padding(.horizontal, 10).padding(.vertical, 5)
                                    .background(camera.useProRaw ? cyan : amber)
                                    .cornerRadius(12)
                                }
                            }
                            .padding(10)
                            Spacer()
                            HStack(spacing: 8) {
                                lensButton("0.5×", .builtInUltraWideCamera, "UltraWide")
                                lensButton("1×", .builtInWideAngleCamera, "Wide")
                                lensButton("3×", .builtInTelephotoCamera, "Tele")
                            }
                            .padding(6)
                            .background(Color.black.opacity(0.65))
                            .cornerRadius(16)
                            .padding(.bottom, 10)
                        }
                    )

                if let err = camera.errorMessage {
                    Text(err)
                        .font(.system(size: 11, design: .monospaced))
                        .foregroundColor(.white)
                        .padding(10)
                        .background(Color.black.opacity(0.75))
                        .cornerRadius(8)
                }
            }
            .padding(.horizontal, 10)

            // Quick Tabs: Recipes / Film / Scanner
            HStack(spacing: 6) {
                tabButton(strings.tr("★ RECIPES", "★ РЕЦЕПТЫ"), 0)
                tabButton(strings.tr("FILM", "ПЛЁНКА"), 1)
                tabButton(strings.tr("SCANNER", "СКАНЕР"), 2)
            }
            .padding(.horizontal, 10)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 8) {
                    if selectedTab == 0 {
                        ForEach(LabRecipe.all) { r in
                            Button { settings = r.settings } label: {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(r.name).font(.system(size: 11, weight: .bold, design: .monospaced)).foregroundColor(.white)
                                    Text(r.tag).font(.system(size: 9, design: .monospaced)).foregroundColor(cyan)
                                }
                                .padding(10).frame(width: 164, alignment: .leading)
                                .background(panelBg).cornerRadius(10)
                            }
                        }
                    } else if selectedTab == 1 {
                        ForEach(FilmStock.all) { st in
                            Button { settings.stock = st } label: {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(st.name).font(.system(size: 11, weight: .bold, design: .monospaced))
                                        .foregroundColor(st.id == settings.stock.id ? amber : .white)
                                    Text("\(st.process) • ISO \(st.isoRating)").font(.system(size: 9, design: .monospaced)).foregroundColor(.gray)
                                }
                                .padding(10).frame(width: 164, alignment: .leading)
                                .background(panelBg).cornerRadius(10)
                            }
                        }
                    } else {
                        ForEach(ScannerProfile.all) { sc in
                            Button { settings.scanner = sc } label: {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text(sc.name).font(.system(size: 11, weight: .bold, design: .monospaced))
                                        .foregroundColor(sc.id == settings.scanner.id ? amber : .white)
                                    Text(sc.category).font(.system(size: 9, design: .monospaced)).foregroundColor(.gray)
                                }
                                .padding(10).frame(width: 170, alignment: .leading)
                                .background(panelBg).cornerRadius(10)
                            }
                        }
                    }
                }
                .padding(.horizontal, 10)
            }
            .frame(height: 62)

            // Bottom Shutter Bar
            HStack {
                PhotosPicker(selection: $pickedPhoto, matching: .images, preferredItemEncoding: .current) {
                    VStack(spacing: 3) {
                        Image(systemName: "photo.on.rectangle")
                            .font(.system(size: 20))
                            .foregroundColor(.gray)
                        Text(strings.tr("IMPORT", "ИМПОРТ"))
                            .font(.system(size: 9, design: .monospaced))
                            .foregroundColor(.gray)
                    }
                }
                .onChange(of: pickedPhoto) { _, item in
                    guard let item = item else { return }
                    Task {
                        do {
                            guard let data=try await item.loadTransferable(type:Data.self) else { throw RawCaptureData.ImportError.unsupported }
                            let capture=try await Task.detached { try RawCaptureData.imported(data) }.value
                            await MainActor.run { onCaptured(capture) }
                        } catch { await MainActor.run { importFailed=true } }
                    }
                }

                Spacer()

                Button {
                    camera.captureRaw { res in
                        if case .success(let cap) = res { onCaptured(cap) }
                    }
                } label: {
                    ZStack {
                        Circle().stroke(amber, lineWidth: 3).frame(width: 68, height: 68)
                        Circle().fill(camera.isCapturing ? Color.gray : Color.white).frame(width: 56, height: 56)
                    }
                }
                .disabled(camera.isCapturing)

                Spacer()
                Button { pickFile=true } label: {
                    VStack(spacing:3) {
                        Image(systemName:"folder").font(.system(size:20))
                        Text(strings.tr("FILES","ФАЙЛЫ")).font(.system(size:9,design:.monospaced))
                    }.foregroundColor(.gray)
                }
            }
            .padding(.horizontal, 28)
            .padding(.bottom, 8)
        }
        .background(Color(red: 0.043, green: 0.043, blue: 0.051).ignoresSafeArea())
        .fileImporter(isPresented:$pickFile,allowedContentTypes:[.image,.rawImage,.silverLabNegative]) { result in
            guard case .success(let url)=result else { return }
            Task {
                do {
                    let capture=try await Task.detached { try RawCaptureData.importedFile(url) }.value
                    await MainActor.run { onCaptured(capture) }
                } catch { await MainActor.run { importFailed=true } }
            }
        }
        .alert(strings.tr("Cannot open this image","Не удалось открыть изображение"),isPresented:$importFailed) {
            Button("OK",role:.cancel){}
        } message: { Text(strings.tr("Choose a supported image (RAW: up to 60 MP) or a valid D-76 density negative (.slneg).","Выберите поддерживаемое изображение (RAW: до 60 Мп) или корректный негатив плотности D‑76 (.slneg).")) }
        .alert("SilverLab 0.40.1 — iOS Metal Diagnostics", isPresented: $showDiagnostics) {
            Button("OK", role: .cancel) {}
        } message: {
            Text(
                "GPU: \(MetalFilmEngine.shared.gpuName)\n" +
                "Bayer RAW: \(camera.supportsBayerRaw ? "✓" : "✗") | Apple ProRAW: \(camera.supportsProRaw ? "✓" : "✗")\n" +
                "Output 3D LUTs: \(Lut3DRepository.shared.entries.count)/11\n" +
                "7-EV Latent Profiles: \(LatentProfileRepository.shared.profileIds.count)/12"
            )
        }
    }

    private func lensButton(_ title: String, _ type: AVCaptureDevice.DeviceType, _ label: String) -> some View {
        Button(title) { camera.switchLens(deviceType: type, label: label) }
            .font(.system(size: 11, weight: .bold, design: .monospaced))
            .foregroundColor(camera.activeLensLabel == label ? .black : .white)
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background(camera.activeLensLabel == label ? amber : Color.clear)
            .cornerRadius(12)
    }

    private func tabButton(_ title: String, _ idx: Int) -> some View {
        Button(title) { selectedTab = idx }
            .font(.system(size: 10, weight: .bold, design: .monospaced))
            .foregroundColor(selectedTab == idx ? amber : .gray)
            .frame(maxWidth: .infinity).padding(.vertical, 7)
            .background(selectedTab == idx ? Color(red: 0.15, green: 0.11, blue: 0.08) : panelBg)
            .cornerRadius(8)
    }
}
