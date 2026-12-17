import SwiftUI

@main
struct SilverLabApp: App {
    @StateObject private var camera = RawCameraManager()
    @State private var settings = LabRecipe.all[0].settings
    @State private var currentCapture: RawCaptureData?
    @State private var showSplash = true

    init() {
        Lut3DRepository.shared.loadManifest()
        LatentProfileRepository.shared.loadManifest()
    }

    var body: some Scene {
        WindowGroup {
            ZStack {
                if let capture = currentCapture {
                    DarkroomView(capture: capture, settings: $settings) {
                        currentCapture = nil
                    }
                } else {
                    CameraView(camera: camera, settings: $settings) { captured in
                        currentCapture = captured
                    }
                }
                if showSplash {
                    SplashView { showSplash = false }
                }
            }
            .preferredColorScheme(.dark)
            #if DEBUG && targetEnvironment(simulator)
            .task {
                // A fixed file in this throwaway simulator's Documents directory.
                // Exercise the same Files decoder, Metal renderer and Darkroom UI as users.
                guard ProcessInfo.processInfo.arguments.contains("--silverlab-smoke") else { return }
                let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
                do {
                    let capture=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-fixture.png"))
                    var probe=DevelopmentSettings(stock:.kodakTmax100)
                    probe.grainMode = .rms48; probe.grainScale=1; probe.conservativeOptics=true
                    settings=probe; currentCapture=capture; showSplash=false
                    let engine=MetalFilmEngine.shared
                    let outcome:String
                    if engine.gpuName=="No Metal GPU" { outcome="IMPORTED_NO_METAL" }
                    else {
                        guard ReferenceCatalog.shared.entry("tmax100")?.rms48 != nil,
                              let src=engine.decodeLinearTexture(from:capture,maxDim:1600),
                              let full=engine.renderExport(capture:capture,settings:probe),
                              let cg=full.cgImage,cg.width==1728,cg.height==256,let png=full.pngData(),
                              let _=engine.develop(linearTex:src,settings:probe,cropRect:SIMD4(0.375,0.375,0.25,0.25)),
                              let afterLoupe=engine.renderExport(capture:capture,settings:probe)?.pngData(),
                              png==afterLoupe else { throw RawCaptureData.ImportError.unsupported }
                        try png.write(to:folder.appendingPathComponent("sl-result.png"),options:.atomic)
                        var off=probe; off.grainScale=0
                        guard let control=engine.renderExport(capture:capture,settings:off)?.pngData()
                            else { throw RawCaptureData.ImportError.unsupported }
                        try control.write(to:folder.appendingPathComponent("sl-control.png"),options:.atomic)
                        // Same production export that a tap in Darkroom uses. These use
                        // the real F-4016 material kernel, not the old grain model.
                        for (t,name) in [(Float(6),"sl-d76-6.png"),(Float(10),"sl-d76-10.png")] {
                            var d76=probe; d76.d76Minutes=t
                            guard let png=engine.renderExport(capture:capture,settings:d76)?.pngData() else {
                                throw RawCaptureData.ImportError.unsupported
                            }
                            try png.write(to:folder.appendingPathComponent(name),options:.atomic)
                        }
                        outcome="IMPORTED_RENDERED"
                    }
                    try outcome.write(to:folder.appendingPathComponent("sl-result.txt"),atomically:true,encoding:.utf8)
                } catch {
                    try? "SMOKE_FAILED".write(to:folder.appendingPathComponent("sl-result.txt"),atomically:true,encoding:.utf8)
                }
            }
            #endif
        }
    }
}
