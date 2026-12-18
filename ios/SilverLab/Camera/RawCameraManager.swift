import AVFoundation
import ImageIO
import UIKit

/// AVFoundation Bayer RAW & Apple ProRAW camera manager for iOS (v0.38).
final class RawCameraManager: NSObject, ObservableObject {
    let session = AVCaptureSession()
    private let photoOutput = AVCapturePhotoOutput()
    private let queue = DispatchQueue(label: "com.silverlab.ios.camera")

    @Published var isAuthorized = false
    @Published var isCapturing = false
    @Published var supportsBayerRaw = false
    @Published var supportsProRaw = false
    @Published var useProRaw = false
    @Published var activeLensLabel = "Wide"
    @Published var errorMessage: String?

    private var requestedSingleBayer = false
    private var activeDevice: AVCaptureDevice?
    private var captureCompletion: ((Result<RawCaptureData, Error>) -> Void)?

    override init() {
        super.init()
        #if DEBUG && targetEnvironment(simulator)
        if ProcessInfo.processInfo.arguments.contains("--silverlab-smoke") { return }
        #endif
        checkPermissionAndConfigure()
    }

    func checkPermissionAndConfigure() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            DispatchQueue.main.async { self.isAuthorized = true }
            configureSession(deviceType: .builtInWideAngleCamera, label: "Wide")
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                DispatchQueue.main.async { self.isAuthorized = granted }
                if granted { self.configureSession(deviceType: .builtInWideAngleCamera, label: "Wide") }
            }
        default:
            DispatchQueue.main.async { self.isAuthorized = false }
        }
    }

    func switchLens(deviceType: AVCaptureDevice.DeviceType, label: String) {
        configureSession(deviceType: deviceType, label: label)
    }

    private func configureSession(deviceType: AVCaptureDevice.DeviceType, label: String) {
        queue.async {
            self.session.beginConfiguration()
            self.session.sessionPreset = .photo
            self.session.inputs.forEach { self.session.removeInput($0) }

            guard let device = AVCaptureDevice.default(deviceType, for: .video, position: .back)
                    ?? AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
                  let input = try? AVCaptureDeviceInput(device: device),
                  self.session.canAddInput(input) else {
                self.session.commitConfiguration()
                DispatchQueue.main.async { self.errorMessage = "Camera unavailable (Simulator or restricted device)" }
                return
            }

            self.session.addInput(input)
            self.activeDevice = device

            if !self.session.outputs.contains(self.photoOutput), self.session.canAddOutput(self.photoOutput) {
                self.session.addOutput(self.photoOutput)
            }

            let proRaw = self.photoOutput.isAppleProRAWSupported
            if proRaw {
                self.photoOutput.isAppleProRAWEnabled = true
            }
            let bayer = !self.photoOutput.availableRawPhotoPixelFormatTypes.isEmpty

            self.session.commitConfiguration()
            if !self.session.isRunning {
                self.session.startRunning()
            }

            DispatchQueue.main.async {
                self.activeLensLabel = label
                self.supportsProRaw = proRaw
                self.supportsBayerRaw = bayer
                self.errorMessage = nil
            }
        }
    }

    func focus(at point: CGPoint) {
        queue.async {
            guard let dev = self.activeDevice else { return }
            try? dev.lockForConfiguration()
            if dev.isFocusPointOfInterestSupported {
                dev.focusPointOfInterest = point
                dev.focusMode = .autoFocus
            }
            if dev.isExposurePointOfInterestSupported {
                dev.exposurePointOfInterest = point
                dev.exposureMode = .autoExpose
            }
            dev.unlockForConfiguration()
        }
    }

    func captureRaw(completion: @escaping (Result<RawCaptureData, Error>) -> Void) {
        queue.async {
            DispatchQueue.main.async { self.isCapturing = true }
            self.captureCompletion = completion

            let rawTypes = self.photoOutput.availableRawPhotoPixelFormatTypes
            let chosenRaw: OSType?
            if self.useProRaw && self.supportsProRaw {
                chosenRaw = rawTypes.first(where: { AVCapturePhotoOutput.isAppleProRAWPixelFormat($0) })
            } else {
                chosenRaw = rawTypes.first(where: { AVCapturePhotoOutput.isBayerRAWPixelFormat($0) }) ?? rawTypes.first
            }

            let settings: AVCapturePhotoSettings
            if let rawFmt = chosenRaw {
                settings = AVCapturePhotoSettings(rawPixelFormatType: rawFmt)
            } else {
                settings = AVCapturePhotoSettings()
            }
            self.requestedSingleBayer = chosenRaw.map { AVCapturePhotoOutput.isBayerRAWPixelFormat($0) } ?? false
            self.photoOutput.capturePhoto(with: settings, delegate: self)
        }
    }
}

extension RawCameraManager: AVCapturePhotoCaptureDelegate {
    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        let cb = captureCompletion
        captureCompletion = nil
        DispatchQueue.main.async { self.isCapturing = false }

        if let error = error {
            DispatchQueue.main.async { cb?(.failure(error)) }
            return
        }
        guard let data = photo.fileDataRepresentation() else {
            DispatchQueue.main.async {
                cb?(.failure(NSError(domain: "SilverLab", code: 10, userInfo: [NSLocalizedDescriptionKey: "Empty photo data"])))
            }
            return
        }
        let actualBayer = photo.isRawPhoto && requestedSingleBayer && (photo.pixelBuffer.map {
            AVCapturePhotoOutput.isBayerRAWPixelFormat(CVPixelBufferGetPixelFormatType($0))
        } ?? Hp5Reciprocity.isUnverifiedBayerDng(data))
        var reported = Hp5Reciprocity.reportedExposure(photo.metadata[kCGImagePropertyExifDictionary as String])
        if reported == nil, let source=CGImageSourceCreateWithData(data as CFData,nil),
           let properties=CGImageSourceCopyPropertiesAtIndex(source,0,nil) as? [CFString:Any] {
            reported=Hp5Reciprocity.reportedExposure(properties[kCGImagePropertyExifDictionary])
        }
        let shutter = actualBayer ? Hp5Shutter(source:.nativeSingleBayer,reportedSeconds:reported):.unknown
        let label = photo.isRawPhoto ? (actualBayer ? "12-bit Bayer RAW DNG" : "Apple ProRAW DNG") : "Photo Capture"
        let isRaw=photo.isRawPhoto, exposure=reported
        queue.async {
            let capture=RawCaptureData(
                dngData:isRaw ? data:nil,fallbackImage:isRaw ? nil:UIImage(data:data),
                label:label,hp5Shutter:shutter,reportedShutterSeconds:exposure,
                noiseAssessment:isRaw ? DngNoiseAssessment.inspect(data):.absent,
                rms48Phases:actualBayer ? Rms48Phases.fromOriginalContainer(data):nil,
                bayerOrigin:actualBayer ? .singleShotCamera : .unverified
            )
            DispatchQueue.main.async {cb?(.success(capture))}
        }
    }
}
