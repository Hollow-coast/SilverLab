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
        }
    }
}
