import CoreImage
import CoreImage.CIFilterBuiltins
import Metal
import Photos
import UIKit
import ImageIO
import UniformTypeIdentifiers

/// Capture provenance for precision exports, independent of the selected grain model.
enum BayerOriginalOrigin {case unverified, structuralFiles, singleShotCamera}

struct RawCaptureData {
    let dngData: Data?
    let fallbackImage: UIImage?
    let label: String
    var hp5Shutter: Hp5Shutter = .unknown
    var reportedShutterSeconds: Double? = nil
    var noiseAssessment: DngNoiseAssessment = .absent
    // A large bitmap import may be shrunk and oriented during ImageIO thumbnail decode.
    // Preserve geometry from the same source header before that lossy size rounding.
    var importedBitmapGeometry: Rms48Geometry? = nil
    var archivedNegative: NegativeDisplay? = nil
    var rms48Phases: Rms48Phases? = nil
    var bayerOrigin:BayerOriginalOrigin = .unverified
    let rawCodesIdentity=UUID()
    var rawCodesFromFiles=false

    var rawCodeRequest:RawCodeLevelsRequest {
        RawCodeLevelsRequest(id:rawCodesIdentity,filesDng:rawCodesFromFiles ? dngData:nil)
    }

    enum ImportError: Error { case unsupported, tooLarge }
    static let maxImportBytes = 160 * 1024 * 1024

    /// Files and Photos share detection; only the Files path guarantees original bytes here.
    /// Detect DNG by content, not filename; never silently develop its embedded JPEG.
    static func imported(_ bytes: Data, originalRawContainer:Bool=false) throws -> RawCaptureData {
        guard !bytes.isEmpty, bytes.count <= maxImportBytes else { throw ImportError.tooLarge }
        guard let source=CGImageSourceCreateWithData(bytes as CFData,[kCGImageSourceShouldCache:false] as CFDictionary),
              let type=CGImageSourceGetType(source),
              let info=CGImageSourceCopyPropertiesAtIndex(source,0,nil) as? [CFString:Any],
              let w=(info[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue,
              let h=(info[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue,
              w>0, h>0, w<=32768, h<=32768, Int64(w)*Int64(h)<=200_000_000 else { throw ImportError.unsupported }
        let reported=Hp5Reciprocity.reportedExposure(info[kCGImagePropertyExifDictionary])
        if info[kCGImagePropertyDNGDictionary] != nil || UTType(type as String)?.conforms(to:.rawImage)==true {
            guard Int64(w)*Int64(h)<=60_000_000, CIRAWFilter(imageData:bytes,identifierHint:type as String) != nil else { throw ImportError.unsupported }
            let singleCfa = Hp5Reciprocity.isUnverifiedBayerDng(bytes)
            let shutter = singleCfa ? Hp5Shutter(source:.importedCfaUnverified,reportedSeconds:reported):.unknown
            let verifiedBytes=originalRawContainer && singleCfa
            return RawCaptureData(dngData:bytes,fallbackImage:nil,label:"Imported RAW",
                                  hp5Shutter:shutter,reportedShutterSeconds:reported,noiseAssessment:DngNoiseAssessment.inspect(bytes),
                                  rms48Phases:verifiedBytes ? Rms48Phases.fromOriginalContainer(bytes):nil,
                                  bayerOrigin:verifiedBytes ? .structuralFiles : .unverified,rawCodesFromFiles:originalRawContainer)
        }
        // Downsample during ImageIO decode; a huge JPEG must not expand to a 200 MP bitmap.
        let longest=max(w,h)
        let limit=min(longest,MetalFilmEngine.exportMaxDimension,
                      Int((Double(longest)*sqrt(Double(MetalFilmEngine.exportMaxPixels)/(Double(w)*Double(h)))).rounded(.down)))
        let opts:[CFString:Any]=[kCGImageSourceCreateThumbnailFromImageAlways:true,
            kCGImageSourceCreateThumbnailWithTransform:true,kCGImageSourceThumbnailMaxPixelSize:max(1,limit),
            kCGImageSourceShouldCacheImmediately:true]
        guard let cg=CGImageSourceCreateThumbnailAtIndex(source,0,opts as CFDictionary) else { throw ImportError.unsupported }
        let orientation=(info[kCGImagePropertyOrientation] as? NSNumber)?.uint32Value ?? 1
        return RawCaptureData(dngData:nil,fallbackImage:UIImage(cgImage:cg),label:"Imported Photo",reportedShutterSeconds:reported,
                              importedBitmapGeometry:Rms48Geometry(width:CGFloat(w),height:CGFloat(h),orientation:orientation))
    }

    static func importedFile(_ url:URL) throws -> RawCaptureData {
        let scoped=url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        guard url.isFileURL else {throw ImportError.tooLarge}
        let stream=try FileHandle(forReadingFrom:url)
        defer {try? stream.close()}
        let prefix=try stream.read(upToCount:4) ?? Data()
        if NegativeArchive.matchesMagic(prefix) || url.pathExtension.lowercased()==NegativeArchive.ext {
            // Size the open descriptor, not a URL resource-values cache. A
            // later explicit reopen can refer to a different file at this URL.
            let byteCount=try stream.seekToEnd()
            guard byteCount>=UInt64(NegativeArchive.headerBytes),
                  byteCount<=UInt64(NegativeArchive.maxBytes) else {throw ImportError.tooLarge}
            try stream.seek(toOffset:UInt64(prefix.count))
            let size=Int(byteCount)
            // Copy the exact contents while the scope is held. Never mmap a
            // provider's bytes or retain its URL after opening.
            var snapshot=Data(capacity:size)
            snapshot.append(prefix)
            while snapshot.count<size {
                guard let block=try stream.read(upToCount:min(size-snapshot.count,1_048_576)),!block.isEmpty
                else {throw NegativeArchive.FormatError.length}
                snapshot.append(block)
            }
            guard (try stream.read(upToCount:1))?.isEmpty != false else {throw NegativeArchive.FormatError.length}
            let display=try NegativeDisplay(NegativeArchive.read(snapshot))
            return RawCaptureData(dngData:nil,fallbackImage:nil,label:"D-76 density negative",archivedNegative:display)
        }
        guard let size=try url.resourceValues(forKeys:[.fileSizeKey]).fileSize,
              size>0,size<=maxImportBytes else {throw ImportError.tooLarge}
        return try imported(Data(contentsOf:url),originalRawContainer:true)
    }
}

struct PreparedLinearFrame {
    let texture: MTLTexture
    let rms48Geometry: Rms48Geometry
    var rms48Phases: Rms48Phases? = nil
}

/// Apple Metal compute engine mirroring Android FilmGpuEngine + Lut3DRenderer (v0.38).
final class MetalFilmEngine {
    static let shared = MetalFilmEngine()

    private let device: MTLDevice?
    private let queue: MTLCommandQueue?
    private let ciContext: CIContext?
    private var emulsionPipe: MTLComputePipelineState?
    private var rms48V1Pipe: MTLComputePipelineState?
    private var lut3dPipe: MTLComputePipelineState?
    private var d76ArchivePipe: MTLComputePipelineState?
    private var sampledPrintPipe: MTLComputePipelineState?
    private var colorProbeWrite:MTLComputePipelineState?
    private var colorProbeCopy:MTLComputePipelineState?
    private let colorProbeLock=NSLock()
    private var colorPrecisionVerified=false
    private struct PrintResources {
        let tables:EnduraPaperTextures
        let profile:MTLBuffer
    }
    // UI availability and rendering can both look up the same immutable bundle pair.
    // Cache successful uploads and denials per pair, serialized only on the first load.
    private let printLock=NSLock()
    private var printResources:[SampledPrintPair:PrintResources]=[:]
    private var checkedPrintPairs:Set<SampledPrintPair>=[]
    private func resources(for pair:SampledPrintPair)->PrintResources? {
        printLock.lock()
        defer {printLock.unlock()}
        if checkedPrintPairs.contains(pair) {return printResources[pair]}
        checkedPrintPairs.insert(pair)
        guard sampledPrintPipe != nil,let device,
              let assets=Bundle.main.resourceURL?.appendingPathComponent("assets",isDirectory:true),
              let pinned=EnduraPaperModel.loadChecked(assets:assets,pair:pair),
              let textures=EnduraPaperTextures(model:pinned.model,device:device),
              let profile=pinned.profile.withUnsafeBytes({ (b:UnsafeRawBufferPointer) -> MTLBuffer? in
                guard let address=b.baseAddress else {return nil}
                return device.makeBuffer(bytes:address,length:b.count,options:.storageModeShared)
              }) else {return nil}
        let ready=PrintResources(tables:textures,profile:profile)
        printResources[pair]=ready
        return ready
    }
    func sampledPrintAvailable(_ pair:SampledPrintPair)->Bool {resources(for:pair) != nil}
    var sampledEnduraAvailable:Bool {sampledPrintAvailable(.endura)}

    // Packed by MetalProfileTest from the same SLFP data and matrices used by GLES.
    private lazy var profiles: [String: MTLBuffer] = {
        guard let dev = device else { return [:] }
        var buffers: [String: MTLBuffer] = [:]
        let urls = Bundle.main.urls(forResourcesWithExtension: "slm1",
                                    subdirectory: "assets/filmprofiles/metal") ?? []
        for url in urls {
            guard let data = try? Data(contentsOf: url), data.count == (19 + 3 * 512) * 4 else { continue }
            buffers[url.deletingPathExtension().lastPathComponent] = data.withUnsafeBytes { bytes in
                dev.makeBuffer(bytes: bytes.baseAddress!, length: bytes.count, options: .storageModeShared)
            }
        }
        return buffers
    }()

    private var cachedLutKey: String?
    private var cachedLutTex: MTLTexture?
    private var cachedLutSize: Int = 0

    var gpuName: String { device?.name ?? "No Metal GPU" }

    private struct EmulsionParams {
        var exposureEv: Float
        var chemicalPush: Float
        var grainScale: Float
        var halationScale: Float
        var printContrast: Float
        var toeSoftness: Float
        var shoulderSoftness: Float
        var dirStrength: Float
        var grainStrength: Float
        var crystalRadius: Float
        var crystalClumping: Float
        var halationStrength: Float
        var halationThreshold: Float
        var dyeSaturation: Float
        var paperGamma: Float
        var shoulderRoll: Float
        var blackCrush: Float
        var shadowLift: Float
        var scannerSat: Float
        var formatScale: Float
        var isMono: Int32
        var isReversal: Int32
        var viewAsNegative: Int32
        var vintageLens: Int32
        var mcSamples: Int32
        var rms48: Float
        var conservativeOptics: Int32
        var d76Minutes: Float
        var gamma: SIMD3<Float>
        var dMin: SIMD3<Float>
        var dMax: SIMD3<Float>
        var halationTint: SIMD3<Float>
        var shadowSplit: SIMD3<Float>
        var midWarmth: SIMD3<Float>
        var paperWhite: SIMD3<Float>
        var cropRect: SIMD4<Float>
        var rms48FrameUm: SIMD2<Float>
        var opticalSourceRaster: SIMD2<Float>
    }

    // Metal checks the same offsets/stride at shader compile time.
    static func rms48ParamsABIIsValid() -> Bool {
        MemoryLayout<EmulsionParams>.offset(of: \EmulsionParams.cropRect) == 224 &&
        MemoryLayout<EmulsionParams>.offset(of: \EmulsionParams.rms48FrameUm) == 240 &&
        MemoryLayout<EmulsionParams>.offset(of: \EmulsionParams.opticalSourceRaster) == 248 &&
        MemoryLayout<EmulsionParams>.stride == 256
    }

    private struct Lut3DParams {
        var lutSize: Int32
        var strength: Float
        var hasGrainMat: Int32
        var grainAmt: Float
        var grainRow0: SIMD3<Float>
        var grainRow1: SIMD3<Float>
        var grainRow2: SIMD3<Float>
    }

    private init() {
        let dev = MTLCreateSystemDefaultDevice()
        self.device = dev
        self.queue = dev?.makeCommandQueue()
        if let dev = dev {
            self.ciContext = CIContext(mtlDevice: dev, options: [.workingColorSpace: CGColorSpace(name: CGColorSpace.extendedLinearSRGB)!])
            if let lib = dev.makeDefaultLibrary() {
                if let fn1 = lib.makeFunction(name: "emulsionKernel") {
                    self.emulsionPipe = try? dev.makeComputePipelineState(function: fn1)
                }
                if let seeded=lib.makeFunction(name:"emulsionRms48V1Kernel") {
                    self.rms48V1Pipe=try? dev.makeComputePipelineState(function:seeded)
                }
                if let fn2 = lib.makeFunction(name: "outputLut3dKernel") {
                    self.lut3dPipe = try? dev.makeComputePipelineState(function: fn2)
                }
                if let archiveFn=lib.makeFunction(name:"d76ArchiveDensityKernel") {
                    self.d76ArchivePipe=try? dev.makeComputePipelineState(function:archiveFn)
                }
                if let fn=lib.makeFunction(name:"colorMasterProbeWrite") {
                    self.colorProbeWrite=try? dev.makeComputePipelineState(function:fn)
                }
                if let fn=lib.makeFunction(name:"colorMasterProbeCopy") {
                    self.colorProbeCopy=try? dev.makeComputePipelineState(function:fn)
                }
                // Historical M5 entry name; both verified print pairs use this identical math.
                if let printFn=lib.makeFunction(name:"emulsionEnduraPaperKernel") {
                    self.sampledPrintPipe=try? dev.makeComputePipelineState(function:printFn)
                }

            }
        } else {
            self.ciContext = nil
        }
    }

    // 12 MP bounds the multiple live full-frame textures + readback; not a tiled exporter.
    static let exportMaxDimension=4096
    static let exportMaxPixels=12_000_000
    /// Never saves a preview/loupe or the settings used for an earlier frame.
    func renderExport(capture:RawCaptureData,settings:DevelopmentSettings,assumedHp5Seconds:Double? = nil) -> UIImage? {
        autoreleasepool {
            guard let source=prepareLinearFrame(from:capture,maxDim:Self.exportMaxDimension,maxPixels:Self.exportMaxPixels) else { return nil }
            return develop(source:source,settings:settings,cropRect:SIMD4(0,0,1,1),mcSamples:4,
                           hp5Shutter:capture.hp5Shutter,assumedHp5Seconds:assumedHp5Seconds)
        }
    }

    /// Explicit positive 16-bit export. No UIImage or legacy target can reach its encoder.
    func renderColorMaster(capture:RawCaptureData,settings:DevelopmentSettings,
                           checkActive:() throws->Void = {})throws->StagedPNG {
        guard ColorPrintMaster.accepts(capture,settings) else {throw ColorPrintMasterError.unsupportedSource}
        try checkActive()
        try qualifyColorPrecision(checkActive:checkActive)
        let final=try autoreleasepool {
            guard let source=prepareLinearFrame(from:capture,maxDim:ColorPrintMaster.maxDimension,
                                                maxPixels:ColorPrintMaster.maxPixels),
                  source.texture.pixelFormat == .rgba16Float
            else {throw ColorPrintMasterError.unsupportedSource}
            return try developedTexture(source:source,settings:settings,cropRect:SIMD4(0,0,1,1),mcSamples:4,
                                        hp5Shutter:capture.hp5Shutter,assumedHp5Seconds:nil,
                                        strict16:true,checkActive:checkActive)
        }
        guard let queue else {throw ColorPrintMasterError.gpuFailure}
        let readback=try ColorMasterReadback(final,queue:queue)
        return try StagedPNG(prefix:"SilverLabColor16-",filename:"SilverLab-Color-sRGB-16.png",checkActive:checkActive) { file in
            try StreamingPNG16.write(width:readback.width,height:readback.height,layout:.encodedSRGB,to:file,
                                     checkActive:checkActive) { y,row in
                try readback.fill(y,into:&row,checkActive:checkActive)
            }
        }
    }

    private func qualifyColorPrecision(checkActive:() throws->Void)throws {
        colorProbeLock.lock()
        defer {colorProbeLock.unlock()}
        try checkActive()
        if colorPrecisionVerified {return}
        let width=96
        let desc=MTLTextureDescriptor.texture2DDescriptor(pixelFormat:ColorPrintMaster.pixelFormat,
                                                          width:width,height:1,mipmapped:false)
        desc.storageMode = .private;desc.usage=[.shaderRead,.shaderWrite]
        guard let device,let queue,let colorProbeWrite,let colorProbeCopy,
              let front=device.makeTexture(descriptor:desc),let end=device.makeTexture(descriptor:desc),
              front.pixelFormat==ColorPrintMaster.pixelFormat,end.pixelFormat==ColorPrintMaster.pixelFormat,
              let cmd=queue.makeCommandBuffer(),let a=cmd.makeComputeCommandEncoder()
        else {throw ColorPrintMasterError.unsupportedGPU}
        let dims=MTLSize(width:width,height:1,depth:1),group=MTLSize(width:32,height:1,depth:1)
        a.setComputePipelineState(colorProbeWrite);a.setTexture(front,index:0)
        a.dispatchThreads(dims,threadsPerThreadgroup:group);a.endEncoding()
        guard let b=cmd.makeComputeCommandEncoder() else {throw ColorPrintMasterError.unsupportedGPU}
        b.setComputePipelineState(colorProbeCopy);b.setTexture(front,index:0);b.setTexture(end,index:1)
        b.dispatchThreads(dims,threadsPerThreadgroup:group);b.endEncoding()
        cmd.commit();cmd.waitUntilCompleted()
        guard cmd.status == .completed else {throw ColorPrintMasterError.unsupportedGPU}
        let readback=try ColorMasterReadback(end,queue:queue)
        var row=[UInt8](repeating:0,count:1+6*width)
        try readback.fill(0,into:&row,checkActive:checkActive)
        for x in 0..<width {
            let r=(x*487+19)%65536,g=(x*137+431)%65536
            for (c,expected) in [r,g,65535-r].enumerated() {
                let actual=Int(row[1+6*x+2*c])*256+Int(row[2+6*x+2*c])
                guard actual==expected else {throw ColorPrintMasterError.wrongPrecision}
            }
        }
        colorPrecisionVerified=true
    }

    /// Full-frame, independent of the current preview/loupe and output format.
    func renderD76Archive(capture:RawCaptureData,settings:DevelopmentSettings)throws->NegativeArchive {
        try autoreleasepool {
            guard let minute=settings.referenceD76Minutes,settings.stock.profileId=="tmax100",
                  capture.archivedNegative==nil,let dev=device,let q=queue,let pipe=d76ArchivePipe,
                  let frame=prepareLinearFrame(from:capture,maxDim:NegativeArchive.maxDimension,maxPixels:NegativeArchive.maxPixels)
            else {throw NegativeArchive.FormatError.unsupported}
            let w=frame.texture.width,h=frame.texture.height
            let meta=try NegativeArchive.Metadata(width:w,height:h,minutes:minute,ev:settings.exposureEv)
            let d=MTLTextureDescriptor.texture2DDescriptor(pixelFormat:.r32Float,width:w,height:h,mipmapped:false)
            d.storageMode = .shared; d.usage=[.shaderWrite]
            guard let density=dev.makeTexture(descriptor:d),
                  let command=q.makeCommandBuffer(),let encoder=command.makeComputeCommandEncoder()
            else {throw NegativeArchive.FormatError.unsupported}
            var p=SIMD2(meta.ev,meta.minutes)
            encoder.setComputePipelineState(pipe)
            encoder.setTexture(frame.texture,index:0);encoder.setTexture(density,index:1)
            encoder.setBytes(&p,length:MemoryLayout<SIMD2<Float>>.stride,index:0)
            encoder.dispatchThreads(MTLSize(width:w,height:h,depth:1),threadsPerThreadgroup:MTLSize(width:16,height:16,depth:1))
            encoder.endEncoding();command.commit();command.waitUntilCompleted()
            guard command.status == .completed else {throw NegativeArchive.FormatError.density}
            return try Self.readTopFirstD76Archive(density,meta:meta)
        }
    }

    /// Core Image-backed texture Y grows from the bottom; SLD1 v1 row zero
    /// is the top. Only newly rendered archives cross this boundary.
    static func readTopFirstD76Archive(_ density:MTLTexture,meta:NegativeArchive.Metadata)throws->NegativeArchive {
        let w=meta.width,h=meta.height
        guard density.pixelFormat == .r32Float,density.textureType == .type2D,density.sampleCount == 1,
              density.storageMode == .shared,density.width==w,density.height==h
        else {throw NegativeArchive.FormatError.density}
        var rows=NegativeArchive.Rows(meta:meta)
        let stripRows=min(h,128)
        var strip=[Float](repeating:0,count:w*stripRows)
        let pitch=w*MemoryLayout<Float>.stride
        for y in stride(from:0,to:h,by:stripRows) {
            if Task.isCancelled {throw CancellationError()}
            let count=min(stripRows,h-y)
            let textureY=h-y-count
            strip.withUnsafeMutableBytes { (b:UnsafeMutableRawBufferPointer) in
                density.getBytes(b.baseAddress!,bytesPerRow:pitch,from:MTLRegionMake2D(0,textureY,w,count),mipmapLevel:0)
            }
            for r in 0..<count {
                let offset=(count-1-r)*w
                try rows.append(row:y+r) {x in strip[offset+x]}
            }
        }
        return try rows.finish()
    }

    /// Decodes a Bayer RAW / ProRAW DNG into a linear RGBA16F Metal texture with ISP smoothing disabled.
    func prepareLinearFrame(from capture: RawCaptureData, maxDim: Int, maxPixels: Int = 12_000_000) -> PreparedLinearFrame? {
        guard let dev = device, let ctx = ciContext, maxDim>0, maxPixels>0 else { return nil }
        var ciImage: CIImage?
        var original = capture.importedBitmapGeometry

        if let dng = capture.dngData, let rawFilter = CIRAWFilter(imageData: dng, identifierHint: nil) {
            let native=rawFilter.nativeSize
            guard native.width.isFinite,native.height.isFinite,native.width>0,native.height>0,
                  native.width*native.height<=60_000_000 else { return nil }
            // nativeSize excludes scale and orientation. CIRAWFilter applies orientation
            // to the decoded pixels already; swap only the metadata axes for geometry.
            original=Rms48Geometry(width:native.width,height:native.height,orientation:rawFilter.orientation.rawValue)
            rawFilter.scaleFactor=Float(min(1,CGFloat(maxDim)/max(native.width,native.height),
                                             sqrt(CGFloat(maxPixels)/(native.width*native.height))))
            rawFilter.isDraftModeEnabled = false
            rawFilter.boostAmount = 0.0
            rawFilter.boostShadowAmount = 0.0
            rawFilter.luminanceNoiseReductionAmount = 0.0
            rawFilter.colorNoiseReductionAmount = 0.25
            rawFilter.sharpnessAmount = 0.0
            rawFilter.contrastAmount = 0.0
            ciImage = rawFilter.outputImage
        } else if let img = capture.fallbackImage {
            ciImage = CIImage(image: img)
        }

        guard var img = ciImage else { return nil }
        let ext = img.extent
        guard ext.width.isFinite,ext.height.isFinite,ext.width>0,ext.height>0,
              // A non-RAW in-app fallback without header metadata uses the selected
              // CIImage extent before our own working-size transform.
              let original = original ?? Rms48Geometry(width:ext.width,height:ext.height) else {return nil}
        let scale = min(1.0, CGFloat(maxDim) / max(ext.width, ext.height),
                        sqrt(CGFloat(maxPixels)/(ext.width*ext.height)))
        if scale < 1 {
            img = img.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        }
        let w = max(Int(img.extent.width.rounded(.down)), 1)
        let h = max(Int(img.extent.height.rounded(.down)), 1)

        let desc = MTLTextureDescriptor.texture2DDescriptor(pixelFormat: .rgba16Float, width: w, height: h, mipmapped: false)
        desc.usage = [.shaderRead, .shaderWrite]
        guard let tex = dev.makeTexture(descriptor: desc),
              let cmd = queue?.makeCommandBuffer() else { return nil }

        let linCS = CGColorSpace(name: CGColorSpace.extendedLinearSRGB)!
        ctx.render(img, to: tex, commandBuffer: cmd, bounds: CGRect(x: img.extent.minX, y: img.extent.minY, width: CGFloat(w), height: CGFloat(h)), colorSpace: linCS)
        cmd.commit()
        cmd.waitUntilCompleted()
        guard cmd.status == .completed else { return nil }
        return PreparedLinearFrame(texture:tex,rms48Geometry:original,rms48Phases:capture.rms48Phases)
    }

    /// The public crop is normalized in display coordinates (origin at top-left).
    /// Core Image writes the Metal raster bottom-up; keep its math and physical
    /// sampling coordinates intact, and convert only at this UI/output boundary.
    func develop(
        source: PreparedLinearFrame,
        settings: DevelopmentSettings,
        cropRect: SIMD4<Float> = SIMD4(0, 0, 1, 1),
        mcSamples: Int = 4,
        hp5Shutter: Hp5Shutter = .unknown,
        assumedHp5Seconds: Double? = nil
    ) -> UIImage? {
        let textureCrop=SIMD4(cropRect.x,1-cropRect.y-cropRect.w,cropRect.z,cropRect.w)
        guard let final=try? developedTexture(source:source,settings:settings,cropRect:textureCrop,mcSamples:mcSamples,
                                             hp5Shutter:hp5Shutter,assumedHp5Seconds:assumedHp5Seconds,
                                             strict16:false,checkActive:{}) else {return nil}
        return textureToUIImage(final)
    }

    private func developedTexture(source:PreparedLinearFrame,settings:DevelopmentSettings,cropRect:SIMD4<Float>,
                                  mcSamples:Int,hp5Shutter:Hp5Shutter,assumedHp5Seconds:Double?,
                                  strict16:Bool,checkActive:() throws->Void)throws->MTLTexture {
        try checkActive()
        guard let dev=device,let q=queue,let pipe=emulsionPipe,Self.rms48ParamsABIIsValid()
        else {throw ColorPrintMasterError.gpuFailure}
        let linearTex=source.texture
        let outW = linearTex.width
        let outH = linearTex.height

        let expected = strict16 ? ColorPrintMaster.pixelFormat : .rgba8Unorm
        let outDesc = MTLTextureDescriptor.texture2DDescriptor(pixelFormat:expected,width:outW,height:outH,mipmapped:false)
        if strict16 {outDesc.storageMode = .private}
        outDesc.usage = [.shaderRead, .shaderWrite]
        let sampled = settings.eligibleSampledPrint.flatMap { resources(for:$0) }
        guard let profile=sampled?.profile ?? profiles[settings.stock.id] else {
            NSLog("Missing or invalid SilverLab Metal profile for %@", settings.stock.id)
            throw ColorPrintMasterError.unsupportedSource
        }

        let s = settings.stock
        let sc=settings.effectiveScanner(sampledPrintActive:sampled != nil)
        let (lutTex, lutSize, grainMat) = (!settings.displaysNegative && lut3dPipe != nil)
            ? resolveOutputLut(settings: settings) : (nil, 0, nil)
        if strict16 {
            if settings.outputLutId?.isEmpty == false && (lutTex==nil || lutSize<2) {
                throw ColorPrintMasterError.missingOutputLUT
            }
            if settings.grainMode == .table && settings.grainScale>0.02 && grainMat==nil {
                throw ColorPrintMasterError.missingOutputLUT
            }
        }
        guard let stage1Tex=dev.makeTexture(descriptor:outDesc) else {throw ColorPrintMasterError.gpuFailure}
        if strict16 && stage1Tex.pixelFormat != ColorPrintMaster.pixelFormat {throw ColorPrintMasterError.wrongPrecision}
        guard let cmd=q.makeCommandBuffer(),let enc=cmd.makeComputeCommandEncoder()
        else {throw ColorPrintMasterError.gpuFailure}
        let hp5EV=Hp5Reciprocity.resolve(profileID:s.profileId,enabled:settings.hp5Reciprocity,
                                        shutter:hp5Shutter,assumed:assumedHp5Seconds)?.deltaEv ?? 0
        var params = EmulsionParams(
            exposureEv: settings.exposureEv + Float(hp5EV),
            chemicalPush: settings.chemicalPushStops,
            grainScale: grainMat == nil ? settings.grainScale : 0,
            halationScale: settings.halationScale,
            printContrast: settings.printContrast,
            toeSoftness: s.toeSoftness,
            shoulderSoftness: s.shoulderSoftness,
            dirStrength: s.dirCouplerStrength,
            grainStrength: s.grainStrength,
            crystalRadius: s.crystalRadius,
            crystalClumping: s.crystalClumping,
            halationStrength: s.halationStrength,
            halationThreshold: s.halationThreshold,
            dyeSaturation: s.dyeSaturation,
            paperGamma: sc.paperGamma,
            shoulderRoll: sc.shoulderRoll,
            blackCrush: sc.blackPointCrush,
            shadowLift: sc.shadowLift,
            scannerSat: sc.saturationBoost,
            formatScale: settings.filmFormat.grainCellsScale,
            isMono: s.isMonochrome ? 1 : 0,
            isReversal: s.isReversal ? 1 : 0,
            viewAsNegative: settings.displaysNegative ? 1 : 0,
            vintageLens: settings.vintageLensEnabled ? 1 : 0,
            mcSamples: Int32(mcSamples),
            rms48: settings.grainMode == .rms48 && settings.chemicalPushStops == 0 ?
                (ReferenceCatalog.shared.entry(s.profileId)?.rms48 ?? 0) : 0,
            conservativeOptics: settings.conservativeOptics ? 1 : 0,
            d76Minutes: settings.referenceD76Minutes ?? 0,
            gamma: s.gamma,
            dMin: s.dMin,
            dMax: s.dMax,
            halationTint: s.halationTint,
            shadowSplit: sc.shadowSplit,
            midWarmth: sc.midtoneWarmth,
            paperWhite: sc.paperWhite,
            cropRect: cropRect,
            rms48FrameUm: source.rms48Geometry.extentUm(shortSideUm:settings.filmFormat.rms48GateShortUm),
            opticalSourceRaster: SIMD2(source.rms48Geometry.width,source.rms48Geometry.height)
        )

        if let sampled,let sampledPrintPipe {
            enc.setComputePipelineState(sampledPrintPipe)
            enc.setTexture(sampled.tables.c1,index:2)
            enc.setTexture(sampled.tables.c2,index:3)
            var p=sampled.tables.params
            enc.setBytes(&p,length:MemoryLayout<EnduraPaperGPUParams>.stride,index:2)
        } else if params.rms48>0,params.grainScale>0.02,params.d76Minutes<=0,
                  let seeded=rms48V1Pipe,let phases=source.rms48Phases {
            enc.setComputePipelineState(seeded)
            phases.words.withUnsafeBytes { (b:UnsafeRawBufferPointer) in
                precondition(b.count==128) // V1, eight FP32 vec4 blocks
                enc.setBytes(b.baseAddress!,length:b.count,index:2)
            }
        } else {
            enc.setComputePipelineState(pipe)
        }
        enc.setTexture(linearTex, index: 0)
        enc.setTexture(stage1Tex, index: 1)
        enc.setBuffer(profile, offset: 0, index: 1)
        enc.setBytes(&params, length: MemoryLayout<EmulsionParams>.stride, index: 0)
        let tg = MTLSize(width: 16, height: 16, depth: 1)
        let grid = MTLSize(width: outW, height: outH, depth: 1)
        enc.dispatchThreads(grid, threadsPerThreadgroup: tg)
        enc.endEncoding()

        var finalTex = stage1Tex

        // Optional post-sRGB Output 3D LUT + latent table grain
        if !settings.displaysNegative,(lutTex != nil || grainMat != nil) {
            if let lutPipe=lut3dPipe,let lutOut=dev.makeTexture(descriptor:outDesc) {
                if strict16 && (stage1Tex.pixelFormat != ColorPrintMaster.pixelFormat ||
                                lutOut.pixelFormat != ColorPrintMaster.pixelFormat) {
                    throw ColorPrintMasterError.wrongPrecision
                }
                guard let enc2=cmd.makeComputeCommandEncoder() else {
                    if strict16 {throw ColorPrintMasterError.gpuFailure}
                    cmd.commit();cmd.waitUntilCompleted()
                    guard cmd.status == .completed else {throw ColorPrintMasterError.gpuFailure}
                    return finalTex
                }
                let gm = grainMat ?? [Float](repeating: 0, count: 9)
                var lp = Lut3DParams(
                    lutSize: Int32(lutSize),
                    strength: lutTex != nil ? 1.0 : 0.0,
                    hasGrainMat: grainMat != nil ? 1 : 0,
                    grainAmt: grainMat != nil ? 0.045 * settings.grainScale : 0.0,
                    grainRow0: SIMD3(gm[0], gm[1], gm[2]),
                    grainRow1: SIMD3(gm[3], gm[4], gm[5]),
                    grainRow2: SIMD3(gm[6], gm[7], gm[8])
                )
                enc2.setComputePipelineState(lutPipe)
                enc2.setTexture(stage1Tex, index: 0)
                enc2.setTexture(lutTex ?? dummy3DTexture(), index: 1)
                enc2.setTexture(lutOut, index: 2)
                enc2.setBytes(&lp, length: MemoryLayout<Lut3DParams>.stride, index: 0)
                enc2.dispatchThreads(grid, threadsPerThreadgroup: tg)
                enc2.endEncoding()
                finalTex = lutOut
            } else if strict16 {
                throw ColorPrintMasterError.gpuFailure
            }
        }

        try checkActive()
        cmd.commit()
        cmd.waitUntilCompleted()
        guard cmd.status == .completed else {throw ColorPrintMasterError.gpuFailure}
        try checkActive()
        if strict16 && finalTex.pixelFormat != ColorPrintMaster.pixelFormat {throw ColorPrintMasterError.wrongPrecision}
        return finalTex
    }

    private func resolveOutputLut(settings: DevelopmentSettings) -> (MTLTexture?, Int, [Float]?) {
        var activeLut: Lut3D? = nil
        var cacheKey: String? = nil
        var grainMat: [Float]? = nil

        if let lutId = settings.outputLutId, !lutId.isEmpty {
            if lutId.hasPrefix("latent:") {
                let lid = String(lutId.dropFirst("latent:".count))
                if let lp = LatentProfileRepository.shared.profile(forId: lid) {
                    cacheKey = "latent:\(lid):\(settings.exposureEv)"
                    if settings.grainMode == .table {
                        grainMat = lp.sampleMidGrainMatrix(ev: settings.exposureEv)
                    }
                    if cacheKey == cachedLutKey, let hit = cachedLutTex {
                        return (hit, cachedLutSize, grainMat)
                    }
                    activeLut = lp.lut(at: settings.exposureEv)
                }
            } else if let lut = Lut3DRepository.shared.lut(forId: lutId) {
                activeLut = lut
                cacheKey = "olut:\(lutId)"
            }
        }

        if settings.grainMode == .table && settings.outputLutId?.hasPrefix("latent:") != true {
            let ids = ["kodak_portra_400":"portrait400", "kodak_portra_160":"portrait160",
                       "kodak_gold_200":"golden200", "kodak_ektachrome_e100":"ectochrome100",
                       "kodak_vision3_500t":"cinema800t", "cinestill_800t":"cinema800t"]
            if let id = ids[settings.stock.id] {
                grainMat = LatentProfileRepository.shared.profile(forId: id)?.sampleMidGrainMatrix(ev: settings.exposureEv)
            }
        }
        if let lut = activeLut, let key = cacheKey {
            if cachedLutKey == key, let hit = cachedLutTex {
                return (hit, cachedLutSize, grainMat)
            }
            if let tex = uploadLut3D(lut) {
                cachedLutKey = key
                cachedLutTex = tex
                cachedLutSize = lut.size
                return (tex, lut.size, grainMat)
            }
        }
        return (nil, 0, grainMat)
    }

    private func uploadLut3D(_ lut: Lut3D) -> MTLTexture? {
        guard let dev = device else { return nil }
        let desc = MTLTextureDescriptor()
        desc.textureType = .type3D
        desc.pixelFormat = .rgba32Float
        desc.width = lut.size
        desc.height = lut.size
        desc.depth = lut.size
        desc.usage = [.shaderRead]
        guard let tex = dev.makeTexture(descriptor: desc) else { return nil }
        let rgba = lut.toRgbaFloat16Ready()
        rgba.withUnsafeBytes { ptr in
            tex.replace(
                region: MTLRegionMake3D(0, 0, 0, lut.size, lut.size, lut.size),
                mipmapLevel: 0,
                slice: 0,
                withBytes: ptr.baseAddress!,
                bytesPerRow: lut.size * 4 * MemoryLayout<Float>.stride,
                bytesPerImage: lut.size * lut.size * 4 * MemoryLayout<Float>.stride
            )
        }
        return tex
    }

    private func dummy3DTexture() -> MTLTexture? {
        guard let dev = device else { return nil }
        let desc = MTLTextureDescriptor()
        desc.textureType = .type3D
        desc.pixelFormat = .rgba32Float
        desc.width = 2; desc.height = 2; desc.depth = 2
        desc.usage = [.shaderRead]
        return dev.makeTexture(descriptor: desc)
    }

    private func textureToUIImage(_ tex: MTLTexture) -> UIImage? {
        let w = tex.width
        let h = tex.height
        let bytesPerRow = w * 4
        var bytes=Data(count:bytesPerRow*h)
        // CGImage expects top-first scanlines, unlike our Core Image-backed
        // texture. Swap rows in-place with one row of scratch, not a second image.
        bytes.withUnsafeMutableBytes { (p:UnsafeMutableRawBufferPointer) in
            guard let base=p.baseAddress else {return}
            tex.getBytes(base,bytesPerRow:bytesPerRow,from:MTLRegionMake2D(0,0,w,h),mipmapLevel:0)
            var row=[UInt8](repeating:0,count:bytesPerRow)
            row.withUnsafeMutableBytes { (r:UnsafeMutableRawBufferPointer) in
                guard let tmp=r.baseAddress else {return}
                for y in 0..<(h/2) {
                    let top=base.advanced(by:y*bytesPerRow)
                    let bottom=base.advanced(by:(h-1-y)*bytesPerRow)
                    memcpy(tmp,top,bytesPerRow)
                    memcpy(top,bottom,bytesPerRow)
                    memcpy(bottom,tmp,bytesPerRow)
                }
            }
        }
        let cs = CGColorSpace(name: CGColorSpace.sRGB)!
        guard let provider = CGDataProvider(data:bytes as CFData),
              let cg = CGImage(
                width: w, height: h, bitsPerComponent: 8, bitsPerPixel: 32,
                bytesPerRow: bytesPerRow, space: cs,
                bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
                provider: provider, decode: nil, shouldInterpolate: true, intent: .defaultIntent
              ) else { return nil }
        return UIImage(cgImage: cg)
    }

    /// Retain the original reported shutter when known. The HP5 simulation time
    /// and correction have their own EXIF comment; never replace ExposureTime.
    func jpegForExport(image:UIImage,reportedShutter:Double?,reciprocity:Hp5Reciprocity.Actual?) -> Data? {
        guard reportedShutter != nil || reciprocity != nil else {return image.jpegData(compressionQuality:0.97)}
        guard let cg=image.cgImage,let buffer=CFDataCreateMutable(nil,0),
              let dest=CGImageDestinationCreateWithData(buffer,UTType.jpeg.identifier as CFString,1,nil) else {return nil}
        var exif:[CFString:Any]=[:]
        if let t=reportedShutter,t.isFinite,t>0,t<1e6 {exif[kCGImagePropertyExifExposureTime]=t}
        if let hp=reciprocity {
            exif[kCGImagePropertyExifUserComment]=String(format:"HP5 t=%.6fs; eq=%.6fs; dEV=%+.6f; %@",
                locale:Locale(identifier:"en_US_POSIX"),hp.seconds,hp.equivalentSeconds,hp.deltaEv,
                hp.assumed ? "assumed_single":"native_bayer")
        }
        let props:[CFString:Any]=[kCGImageDestinationLossyCompressionQuality:0.97,kCGImagePropertyExifDictionary:exif]
        CGImageDestinationAddImage(dest,cg,props as CFDictionary)
        return CGImageDestinationFinalize(dest) ? (buffer as Data):nil
    }

    /// Exports developed UIImage to Apple Photos (with JPEG quality 0.97).
    func exportToPhotos(image: UIImage, reportedShutter: Double? = nil, reciprocity: Hp5Reciprocity.Actual? = nil,
                        completion: @escaping (Result<String, Error>) -> Void) {
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            guard status == .authorized || status == .limited else {
                DispatchQueue.main.async {
                    completion(.failure(NSError(domain: "SilverLab", code: 1, userInfo: [NSLocalizedDescriptionKey: "Photos permission denied"])))
                }
                return
            }
            guard let jpegData = self.jpegForExport(image:image,reportedShutter:reportedShutter,reciprocity:reciprocity) else {
                DispatchQueue.main.async {
                    completion(.failure(NSError(domain: "SilverLab", code: 2, userInfo: [NSLocalizedDescriptionKey: "JPEG encoding failed"])))
                }
                return
            }
            PHPhotoLibrary.shared().performChanges({
                let req = PHAssetCreationRequest.forAsset()
                req.addResource(with: .photo, data: jpegData, options: nil)
            }) { ok, err in
                DispatchQueue.main.async {
                    if ok {
                        completion(.success("Saved to Photos"))
                    } else {
                        completion(.failure(err ?? NSError(domain: "SilverLab", code: 3, userInfo: nil)))
                    }
                }
            }
        }
    }
}
