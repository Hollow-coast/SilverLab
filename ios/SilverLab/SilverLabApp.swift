import SwiftUI
#if DEBUG && targetEnvironment(simulator)
import CryptoKit
#endif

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
                    if let negative=capture.archivedNegative {
                        NegativeViewer(negative:negative) { currentCapture=nil }
                    } else {
                        DarkroomView(capture: capture, settings: $settings) {
                            currentCapture = nil
                        }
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
                let arguments=ProcessInfo.processInfo.arguments
                let folder=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
                if let i=arguments.firstIndex(of:"--silverlab-negative-density-smoke") {
                    let n=i+1
                    guard n<arguments.count,["odd","mixed","too-small","corrupt"].contains(arguments[n]) else {return}
                    let mode=arguments[n]
                    let url=folder.appendingPathComponent("sl-m20-"+mode+".slneg")
                    do {
                        let capture=try RawCaptureData.importedFile(url)
                        let original=try Data(contentsOf:url)
                        guard mode != "corrupt",capture.dngData==nil,capture.fallbackImage==nil,
                              let negative=capture.archivedNegative,negative.archive.encoded()==original
                        else {throw NegativeArchive.FormatError.unsupported}
                        currentCapture=capture;showSplash=false
                    } catch NegativeArchive.FormatError.checksum where mode=="corrupt" {
                        try? "DENSITY_FILES_BAD_CRC_REFUSED".write(
                            to:folder.appendingPathComponent("sl-m20-rejected.txt"),atomically:true,encoding:.utf8)
                    } catch {
                        try? "M20 unexpected Files import result".write(
                            to:folder.appendingPathComponent("sl-m20-error.txt"),atomically:true,encoding:.utf8)
                    }
                    return
                }
                if arguments.contains("--silverlab-negative-smoke") {
                    negativeArchiveSmoke(folder:folder)
                    return
                }
                if arguments.contains("--silverlab-projection-smoke") {
                    projectionPrintSmoke(folder:folder)
                    return
                }
                if arguments.contains("--silverlab-color16-smoke") {
                    colorMasterSmoke(folder:folder)
                    return
                }
                if arguments.contains("--silverlab-orientation-smoke") {
                    orientationSmoke(folder:folder)
                    return
                }
                if let i=arguments.firstIndex(of:"--silverlab-ptc-pair-smoke") {
                    let n=i+1
                    guard n<arguments.count,["flat","swap","mismatch","duplicate","clip"].contains(arguments[n])
                    else {return}
                    do {
                        let mode=arguments[n]
                        let path=folder.appendingPathComponent("sl-m22-A-"+mode+".dng")
                        let imported=try RawCaptureData.importedFile(path)
                        guard let bytes=imported.rawCodeRequest.filesDng else {throw RawCaptureData.ImportError.unsupported}
                        var model=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.kodak2383Sampled)
                        model.grainScale=0;model.halationScale=0
                        guard let full=MetalFilmEngine.shared.renderExport(capture:imported,settings:model)?.pngData()
                        else {throw RawCaptureData.ImportError.unsupported}
                        try full.write(to:folder.appendingPathComponent("sl-m22-full.png"),options:.atomic)
                        let digest=SHA256.hash(data:bytes).map{String(format:"%02x",$0)}.joined()
                        try digest.write(to:folder.appendingPathComponent("sl-m22-owned-A.txt"),atomically:true,encoding:.utf8)
                        settings=model;currentCapture=imported;showSplash=false
                    } catch {
                        try? "PTC A Files import or render failed".write(
                            to:folder.appendingPathComponent("sl-m22-error.txt"),atomically:true,encoding:.utf8)
                    }
                    return
                }
                if let index=arguments.firstIndex(of:"--silverlab-raw-levels-smoke") {
                    let n=index+1
                    guard n<arguments.count else {return}
                    let name=arguments[n]
                    let m14=["rggb","bggr","denied"].contains(name)
                    let m16=["m16-native12","m16-plain12","m16-native16","m16-plain16","m16-incomplete","m16-multi"].contains(name)
                    guard m14 || m16 else {return}
                    do {
                        let url=folder.appendingPathComponent(m14 ? "sl-m14-"+name+".dng" : "sl-"+name+".dng")
                        let c=try RawCaptureData.importedFile(url)
                        guard let raw=c.rawCodeRequest.filesDng else {throw RawCaptureData.ImportError.unsupported}
                        var model=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.kodak2383Sampled)
                        model.grainScale=0;model.halationScale=0
                        if m16 {
                            // DEBUG-only pixel proof for the current, exact owned Files input.
                            let source=try Data(contentsOf:url)
                            guard raw==source,
                                  let img=MetalFilmEngine.shared.renderExport(capture:c,settings:model),
                                  let png=img.pngData()
                            else {throw RawCaptureData.ImportError.unsupported}
                            try png.write(to:folder.appendingPathComponent("sl-m16-full.png"),options:.atomic)
                            let hash=SHA256.hash(data:raw).map{String(format:"%02x",$0)}.joined()
                            try hash.write(to:folder.appendingPathComponent("sl-m16-owned.txt"),atomically:true,encoding:.utf8)
                        }
                        settings=model;currentCapture=c;showSplash=false
                    } catch {
                        try? "RAW levels fixture import failed".write(to:folder.appendingPathComponent("sl-m14-import-error.txt"),
                                                                      atomically:true,encoding:.utf8)
                    }
                    return
                }
                if let i = arguments.firstIndex(of: "--silverlab-density-profile-smoke") {
                    guard arguments.contains("--silverlab-smoke"), i + 1 < arguments.count,
                          ["profile","duplicate","sof12","sof16","sof3-missing-eoi"].contains(arguments[i+1]) else { return }
                    densityProfileSmoke(folder:folder,mode:arguments[i+1])
                    return
                }
                if let i = arguments.firstIndex(of: "--silverlab-field-sfr-smoke") {
                    guard arguments.contains("--silverlab-smoke"), i + 1 < arguments.count,
                          ["wire12", "plain-o8"].contains(arguments[i + 1]) else { return }
                    fieldSfrSmoke(folder: folder, mode: arguments[i + 1])
                    return
                }
                if let i=arguments.firstIndex(of:"--silverlab-sof3-sfr-smoke") {
                    let n=i+1
                    guard arguments.contains("--silverlab-smoke"),n<arguments.count,
                          ["vertical12","sharp16","no-eoi12","nr00-16","clip12"].contains(arguments[n])
                    else {return}
                    losslessSfrSmoke(folder:folder,mode:arguments[n])
                    return
                }
                if let index=arguments.firstIndex(of:"--silverlab-sfr-smoke") {
                    let n=index+1
                    guard n<arguments.count,["vertical","sharp","black","flat"].contains(arguments[n])
                    else {return}
                    do {
                        let url=folder.appendingPathComponent("sl-m18-"+arguments[n]+".dng")
                        let c=try RawCaptureData.importedFile(url)
                        let original=try Data(contentsOf:url)
                        guard let raw=c.rawCodeRequest.filesDng,raw==original
                        else {throw RawCaptureData.ImportError.unsupported}
                        var model=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.kodak2383Sampled)
                        model.grainScale=0;model.halationScale=0
                        guard let full=MetalFilmEngine.shared.renderExport(capture:c,settings:model)?.pngData()
                        else {throw RawCaptureData.ImportError.unsupported}
                        try full.write(to:folder.appendingPathComponent("sl-m18-full.png"),options:.atomic)
                        let hash=SHA256.hash(data:raw).map{String(format:"%02x",$0)}.joined()
                        try hash.write(to:folder.appendingPathComponent("sl-m18-owned.txt"),atomically:true,encoding:.utf8)
                        settings=model;currentCapture=c;showSplash=false
                    } catch {
                        try? "SFR fixture Files import failed".write(to:folder.appendingPathComponent("sl-m18-error.txt"),
                                                                     atomically:true,encoding:.utf8)
                    }
                    return
                }
                guard arguments.contains("--silverlab-smoke") else { return }
                do {
                    let c05=folder.appendingPathComponent("c05/metadata",isDirectory:true)
                    let controls: [(String,DngNoiseAssessment,Bool)] = [
                        ("reported",.reported,true),("residual",.residual,true),
                        ("unknown",.unknownProcessing,true),("unknown-tag-absent",.unknownProcessing,true),
                        ("absent",.absent,true),("malformed-profile",.malformed,false),
                        ("malformed-rational",.malformed,false),("permuted",.unsupported,false),
                        ("non-bayer",.unsupported,false),("linearraw",.unsupported,false),
                        ("burst",.unsupported,false)
                    ]
                    var noiseLog=""
                    for (name,expected,importRaw) in controls {
                        let file=c05.appendingPathComponent(name+".dng")
                        let observed=DngNoiseAssessment.inspect(try Data(contentsOf:file))
                        guard observed==expected else {throw RawCaptureData.ImportError.unsupported}
                        if importRaw {
                            let rawCapture=try RawCaptureData.importedFile(file)
                            guard rawCapture.dngData != nil, rawCapture.noiseAssessment==expected
                                else {throw RawCaptureData.ImportError.unsupported}
                        }
                        noiseLog += "\(name): \(observed.rawValue) \(importRaw ? "imported RAW" : "metadata only")\n"
                    }
                    try noiseLog.write(to:folder.appendingPathComponent("sl-c05-noise.txt"),atomically:true,encoding:.utf8)
                    let capture=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-fixture.png"))
                    var probe=DevelopmentSettings(stock:.kodakTmax100)
                    probe.grainMode = .rms48; probe.grainScale=1; probe.conservativeOptics=true
                    let engine=MetalFilmEngine.shared
                    let outcome:String
                    if engine.gpuName=="No Metal GPU" {
                        settings=probe; currentCapture=capture; showSplash=false
                        outcome="IMPORTED_NO_METAL"
                    }
                    else {
                        guard ReferenceCatalog.shared.entry("tmax100")?.rms48 != nil,
                              let src=engine.prepareLinearFrame(from:capture,maxDim:1600),
                              let full=engine.renderExport(capture:capture,settings:probe),
                              let cg=full.cgImage,cg.width==1728,cg.height==256,let png=full.pngData(),
                              let _=engine.develop(source:src,settings:probe,cropRect:SIMD4(0.375,0.375,0.25,0.25)),
                              let afterLoupe=engine.renderExport(capture:capture,settings:probe)?.pngData(),
                              png==afterLoupe else { throw RawCaptureData.ImportError.unsupported }
                        try png.write(to:folder.appendingPathComponent("sl-result.png"),options:.atomic)
                        // Verify the 8-bit renderer and the real Photos JPEG encoder without writing to Photos.
                        guard cg.bitsPerComponent == 8,
                              let jpeg=engine.jpegForExport(image:full,reportedShutter:nil,reciprocity:nil)
                        else {throw RawCaptureData.ImportError.unsupported}
                        try jpeg.write(to:folder.appendingPathComponent("sl-export.jpg"),options:.atomic)
                        var off=probe; off.grainScale=0
                        guard let control=engine.renderExport(capture:capture,settings:off)?.pngData()
                            else { throw RawCaptureData.ImportError.unsupported }
                        try control.write(to:folder.appendingPathComponent("sl-control.png"),options:.atomic)
                        // Native orientation + separate source/working sizes through the same
                        // prepare→Metal path that Darkroom and its independent export use.
                        let rotated=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-rms48-rotated.dng"))
                        guard rotated.dngData != nil, MetalFilmEngine.rms48ParamsABIIsValid(),
                              let small=engine.prepareLinearFrame(from:rotated,maxDim:191),
                              let large=engine.prepareLinearFrame(from:rotated,maxDim:4096),
                              small.rms48Geometry==large.rms48Geometry,
                              small.rms48Geometry.width==256,small.rms48Geometry.height==384,
                              max(small.texture.width,small.texture.height)<384,
                              large.texture.width==256,large.texture.height==384,
                              src.rms48Geometry.width==1728,src.rms48Geometry.height==256,src.texture.width<1728,
                              let tiltedLoupe=engine.develop(source:small,settings:probe,cropRect:SIMD4(0.33,0.42,0.17,0.17)),
                              tiltedLoupe.cgImage?.width==small.texture.width,
                              let rotatedOn=engine.renderExport(capture:rotated,settings:probe)?.pngData(),
                              let rotatedOff=engine.renderExport(capture:rotated,settings:off)?.pngData()
                        else {throw RawCaptureData.ImportError.unsupported}
                        try rotatedOn.write(to:folder.appendingPathComponent("sl-rms48-rotated-on.png"),options:.atomic)
                        try rotatedOff.write(to:folder.appendingPathComponent("sl-rms48-rotated-off.png"),options:.atomic)
                        let vf=small.rms48Geometry.extentUm(shortSideUm:probe.filmFormat.rms48GateShortUm)
                        let log =
                            "bitmap source \(src.rms48Geometry.width)x\(src.rms48Geometry.height) preview \(src.texture.width)x\(src.texture.height) export \(cg.width)x\(cg.height)\n" +
                            "Bayer EXIF 6 source \(small.rms48Geometry.width)x\(small.rms48Geometry.height) preview \(small.texture.width)x\(small.texture.height) export \(large.texture.width)x\(large.texture.height)\n" +
                            "logical virtual film \(vf.x)x\(vf.y) um, original geometry shared, Metal ABI passed\n"
                        try log.write(to:folder.appendingPathComponent("sl-rms48-geometry.txt"),atomically:true,encoding:.utf8)
                        // The conservative operator uses the same original geometry in a
                        // reduced loupe and a full export, including this rotated Bayer source.
                        var optics=DevelopmentSettings(stock:.cinestill800T)
                        optics.grainScale=0; optics.halationScale=1; optics.vintageLensEnabled=false
                        optics.conservativeOptics=true
                        var opticalControl=optics; opticalControl.halationScale=0
                        guard let opticsOn=engine.renderExport(capture:rotated,settings:optics)?.pngData(),
                              let opticsLoupe=engine.develop(source:small,settings:optics,cropRect:SIMD4(0.33,0.42,0.17,0.17)),
                              opticsLoupe.cgImage?.width==small.texture.width,
                              let afterOpticsLoupe=engine.renderExport(capture:rotated,settings:optics)?.pngData(),
                              opticsOn==afterOpticsLoupe,
                              let opticsOff=engine.renderExport(capture:rotated,settings:opticalControl)?.pngData()
                        else { throw RawCaptureData.ImportError.unsupported }
                        try opticsOn.write(to:folder.appendingPathComponent("sl-optics-on.png"),options:.atomic)
                        try opticsOff.write(to:folder.appendingPathComponent("sl-optics-off.png"),options:.atomic)
                        // Same production export that a tap in Darkroom uses. These use
                        // the real F-4016 material kernel, not the old grain model.
                        for (t,name) in [(Float(6),"sl-d76-6.png"),(Float(10),"sl-d76-10.png")] {
                            var d76=probe; d76.d76Minutes=t
                            guard let png=engine.renderExport(capture:capture,settings:d76)?.pngData() else {
                                throw RawCaptureData.ImportError.unsupported
                            }
                            try png.write(to:folder.appendingPathComponent(name),options:.atomic)
                        }
                        let hp5=try RawCaptureData.importedFile(folder.appendingPathComponent("hp5-ten-seconds.dng"))
                        guard hp5.hp5Shutter.source == .importedCfaUnverified,hp5.hp5Shutter.reportedSeconds==10
                            else {throw RawCaptureData.ImportError.unsupported}
                        var ordinary=DevelopmentSettings(stock:.ilfordHP5)
                        ordinary.grainScale=0;ordinary.halationScale=0;ordinary.vintageLensEnabled=false
                        var model=ordinary;model.hp5Reciprocity=true
                        var equivalent=ordinary;equivalent.exposureEv=Float(-0.7861051216909027)
                        guard let neutral=engine.renderExport(capture:hp5,settings:ordinary)?.pngData(),
                            let noConsent=engine.renderExport(capture:hp5,settings:model)?.pngData(),neutral==noConsent,
                            let result=engine.renderExport(capture:hp5,settings:model,assumedHp5Seconds:10),
                            result.cgImage?.width==384,result.cgImage?.height==256,let hp5png=result.pngData(),
                            let matched=engine.renderExport(capture:hp5,settings:equivalent)?.pngData(),hp5png==matched
                        else {throw RawCaptureData.ImportError.unsupported}
                        try neutral.write(to:folder.appendingPathComponent("sl-hp5-off.png"),options:.atomic)
                        try hp5png.write(to:folder.appendingPathComponent("sl-hp5-on.png"),options:.atomic)
                        let paperRAW=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-paper-color.dng"))
                        var analytic=DevelopmentSettings(stock:.kodakPortra400,scanner:.kodakEnduraRA4)
                        analytic.grainScale=0;analytic.halationScale=0;analytic.conservativeOptics=true
                        var paper=analytic; paper.scanner = .kodakEnduraSampled
                        var negative=paper;negative.viewAsNegative=true
                        var negativeControl=negative;negativeControl.scanner = .kodakEnduraRA4
                        var other=paper;other.stock = .kodakEktar100
                        var otherControl=other;otherControl.scanner = .kodakEnduraRA4
                        var lut=paper;lut.outputLutId="olut_D12_sk"
                        guard paperRAW.dngData != nil, engine.sampledEnduraAvailable,
                              paper.usesSampledEndura(available:true), !paper.usesSampledEndura(available:false),
                              !other.usesSampledEndura(available:true), !negative.usesSampledEndura(available:true),
                              let paperSmall=engine.prepareLinearFrame(from:paperRAW,maxDim:193),
                              let printImg=engine.renderExport(capture:paperRAW,settings:paper),
                              printImg.cgImage?.width==384,printImg.cgImage?.height==256,let printPNG=printImg.pngData(),
                              let oldPrint=engine.renderExport(capture:paperRAW,settings:analytic)?.pngData(),
                              let _=engine.develop(source:paperSmall,settings:paper,cropRect:SIMD4(0.34,0.39,0.23,0.23)),
                              let afterPaperLoupe=engine.renderExport(capture:paperRAW,settings:paper)?.pngData(),afterPaperLoupe==printPNG,
                              let neg=engine.renderExport(capture:paperRAW,settings:negative)?.pngData(),
                              let negRef=engine.renderExport(capture:paperRAW,settings:negativeControl)?.pngData(),neg==negRef,
                              let mismatched=engine.renderExport(capture:paperRAW,settings:other)?.pngData(),
                              let fallback=engine.renderExport(capture:paperRAW,settings:otherControl)?.pngData(),mismatched==fallback,
                              let withLut=engine.renderExport(capture:paperRAW,settings:lut)?.pngData(),
                              let paperJpeg=engine.jpegForExport(image:printImg,reportedShutter:nil,reciprocity:nil)
                        else {throw RawCaptureData.ImportError.unsupported}
                        try printPNG.write(to:folder.appendingPathComponent("sl-paper-on.png"),options:.atomic)
                        try oldPrint.write(to:folder.appendingPathComponent("sl-paper-analytic.png"),options:.atomic)
                        try withLut.write(to:folder.appendingPathComponent("sl-paper-with-output-lut.png"),options:.atomic)
                        try paperJpeg.write(to:folder.appendingPathComponent("sl-paper-export.jpg"),options:.atomic)
                        let paperLog="Portra400 → Endura C1+C2; native synthetic Bayer, negative and wrong stock controls exact, identical full export before/after loupe, JPEG encoder fed current paper stage"
                        try paperLog.write(to:folder.appendingPathComponent("sl-paper-route.txt"),atomically:true,encoding:.utf8)
                        try rms48RealizationsSmoke(engine:engine,folder:folder)
                        settings=paper;currentCapture=paperRAW;showSplash=false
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

    #if DEBUG && targetEnvironment(simulator)
    @MainActor private func rms48RealizationsSmoke(engine:MetalFilmEngine,folder:URL)throws {
        let dir=folder.appendingPathComponent("phase",isDirectory:true)
        func input(_ name:String)throws->RawCaptureData {
            let value=try RawCaptureData.importedFile(dir.appendingPathComponent(name))
            guard value.dngData != nil,value.rms48Phases != nil else {throw RawCaptureData.ImportError.unsupported}
            return value
        }
        let original=try input("rms48-A.dng"),renamed=try input("rms48-A-renamed.dng")
        let distinct=try input("rms48-B.dng")
        let derived=try RawCaptureData.imported(original.dngData!)
        let taggedBurst=try RawCaptureData.importedFile(dir.appendingPathComponent("hp5-multi.dng"))
        guard derived.rms48Phases == nil,taggedBurst.dngData != nil,taggedBurst.rms48Phases == nil
        else {throw RawCaptureData.ImportError.unsupported}
        let portrait6=try input("rms48-P.dng"),portrait8=try input("rms48-Q.dng")
        guard original.rms48Phases?.words==renamed.rms48Phases?.words,
              original.rms48Phases?.words != distinct.rms48Phases?.words,
              portrait6.rms48Phases?.words != portrait8.rms48Phases?.words
        else {throw RawCaptureData.ImportError.unsupported}
        var on=DevelopmentSettings(stock:.kodakTmax100)
        on.grainMode = .rms48;on.grainScale=0.82;on.halationScale=0;on.conservativeOptics=true
        var off=on;off.grainScale=0
        func full(_ c:RawCaptureData,_ s:DevelopmentSettings)throws->Data {
            guard let p=engine.renderExport(capture:c,settings:s)?.pngData() else {throw RawCaptureData.ImportError.unsupported}
            return p
        }
        let a=try full(original,on),b=try full(distinct,on),a0=try full(original,off)
        guard a != b, a != a0, a == (try full(renamed,on)), a0 == (try full(distinct,off)),
              let reduced=engine.prepareLinearFrame(from:original,maxDim:193),
              let native=engine.prepareLinearFrame(from:original,maxDim:4096),
              reduced.rms48Phases?.words==native.rms48Phases?.words,
              reduced.rms48Geometry==native.rms48Geometry,
              reduced.texture.width<native.texture.width
        else {throw RawCaptureData.ImportError.unsupported}
        let crop=SIMD4<Float>(0.31,0.42,0.18,0.18)
        guard engine.develop(source:reduced,settings:on,cropRect:crop) != nil, try a==full(original,on)
        else {throw RawCaptureData.ImportError.unsupported}
        for c in [portrait6,portrait8] {
            guard let frame=engine.renderExport(capture:c,settings:on),let cg=frame.cgImage,
                  cg.width==256,cg.height==384,let encoded=frame.pngData(),try encoded != full(c,off)
            else {throw RawCaptureData.ImportError.unsupported}
        }
        try a.write(to:folder.appendingPathComponent("sl-phase-a.png"),options:.atomic)
        try b.write(to:folder.appendingPathComponent("sl-phase-b.png"),options:.atomic)
        try a0.write(to:folder.appendingPathComponent("sl-phase-off.png"),options:.atomic)
        try "Same bytes renamed: identical; distinct Bayer container: identical OFF, different RMS48 ON; EXIF 6/8 and full/preview/loupe verified"
            .write(to:folder.appendingPathComponent("sl-phase-status.txt"),atomically:true,encoding:.utf8)
    }

    @MainActor private func projectionPrintSmoke(folder:URL) {
        let result=folder.appendingPathComponent("sl-2383-status.txt")
        let engine=MetalFilmEngine.shared
        do {
            let source=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-paper-color.dng"))
            let portrait=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-2383-portrait.dng"))
            guard source.dngData != nil,portrait.dngData != nil,
                  engine.sampledPrintAvailable(.projection2383),engine.sampledEnduraAvailable
            else {throw RawCaptureData.ImportError.unsupported}
            var analytic=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.cineonFlatLog)
            analytic.grainScale=0;analytic.halationScale=0;analytic.conservativeOptics=true
            var projection=analytic;projection.scanner = .kodak2383Sampled
            var withLUT=projection;withLUT.outputLutId="olut_D12_sk"
            var negative=projection;negative.viewAsNegative=true
            var negativeRef=negative;negativeRef.scanner = .cineonFlatLog
            var other=projection;other.stock = .kodakEktar100
            var otherRef=other;otherRef.scanner = .cineonFlatLog
            var d76=projection;d76.stock = .kodakTmax100;d76.d76Minutes=7.5
            var d76Ref=d76;d76Ref.scanner = .cineonFlatLog
            var endura=analytic;endura.stock = .kodakPortra400;endura.scanner = .kodakEnduraSampled
            var enduraRef=endura;enduraRef.scanner = .kodakEnduraRA4
            func png(_ capture:RawCaptureData,_ model:DevelopmentSettings)throws->Data {
                guard let bytes=engine.renderExport(capture:capture,settings:model)?.pngData() else {
                    throw RawCaptureData.ImportError.unsupported
                }
                return bytes
            }
            guard projection.eligibleSampledPrint == .projection2383,
                  other.eligibleSampledPrint == nil,negative.eligibleSampledPrint == nil,d76.eligibleSampledPrint == nil,
                  endura.eligibleSampledPrint == .endura,
                  let reduced=engine.prepareLinearFrame(from:source,maxDim:193),
                  let direct=engine.renderExport(capture:source,settings:projection),
                  let cg=direct.cgImage,cg.width==384,cg.height==256,cg.bitsPerComponent==8,
                  let act=direct.pngData(),
                  let jpeg=engine.jpegForExport(image:direct,reportedShutter:nil,reciprocity:nil),
                  let _=engine.develop(source:reduced,settings:projection,cropRect:SIMD4(0.35,0.37,0.25,0.25)),
                  try act==png(source,projection),
                  try png(source,negative)==png(source,negativeRef),
                  try png(source,other)==png(source,otherRef),
                  try png(source,d76)==png(source,d76Ref),
                  try png(source,endura) != png(source,enduraRef),
                  let rotated=engine.renderExport(capture:portrait,settings:projection),let rcg=rotated.cgImage,
                  rcg.width==256,rcg.height==384,let rotatedPNG=rotated.pngData(),
                  try rotatedPNG != png(portrait,analytic)
            else {throw RawCaptureData.ImportError.unsupported}
            let base=try png(source,analytic),post=try png(source,withLUT)
            guard act != base,act != post else {throw RawCaptureData.ImportError.unsupported}
            for (name,bytes) in [("sl-vision-2383.png",act),("sl-vision-cineon.png",base),
                                 ("sl-vision-post-lut.png",post),("sl-vision-2383.jpg",jpeg),
                                 ("sl-vision-2383-o6.png",rotatedPNG)] {
                try bytes.write(to:folder.appendingPathComponent(name),options:.atomic)
            }
            settings=projection;currentCapture=source;showSplash=false
            try "VISION500T_2383_PROJECTION_RENDERED".write(to:result,atomically:true,encoding:.utf8)
        } catch {
            try? "VISION500T_2383_PROJECTION_FAILED".write(to:result,atomically:true,encoding:.utf8)
        }
    }

    @MainActor private func colorMasterSmoke(folder:URL) {
        let result=folder.appendingPathComponent("sl-color16-status.txt")
        let engine=MetalFilmEngine.shared
        do {
            var model=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.kodak2383Sampled)
            model.grainScale=0;model.halationScale=0;model.conservativeOptics=true
            var post=model;post.outputLutId="olut_D12_sk"
            func raw(_ orientation:Int)throws->RawCaptureData {
                let c=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-color16-o\(orientation).dng"))
                guard c.bayerOrigin == .structuralFiles,ColorPrintMaster.accepts(c,model)
                else {throw ColorPrintMasterError.unsupportedSource}
                return c
            }
            func export(_ c:RawCaptureData,_ settings:DevelopmentSettings,_ suffix:String)throws->URL {
                let stage=try engine.renderColorMaster(capture:c,settings:settings)
                let target=folder.appendingPathComponent("sl-color16-"+suffix+".png")
                try DarkroomFilesDocument.colorWrapper(stage).write(to:target,options:.atomic,originalContentsURL:nil)
                withExtendedLifetime(stage) {}
                return target
            }
            let c=try raw(1),c6=try raw(6),c8=try raw(8)
            let full=try export(c,model,"o1")
            let _=try export(c6,model,"o6")
            let _=try export(c8,model,"o8")
            let _=try export(c,post,"o1-post")
            guard let preview=engine.prepareLinearFrame(from:c,maxDim:193),
                  engine.develop(source:preview,settings:model,cropRect:SIMD4(0.34,0.42,0.25,0.25)) != nil,
                  let old=engine.renderExport(capture:c,settings:model),
                  old.cgImage?.width==384,old.cgImage?.height==256,old.cgImage?.bitsPerComponent==8,
                  let jpeg=engine.jpegForExport(image:old,reportedShutter:nil,reciprocity:nil)
            else {throw ColorPrintMasterError.gpuFailure}
            let after=try export(c,model,"o1-after-loupe")
            guard try Data(contentsOf:full)==Data(contentsOf:after) else {throw ColorPrintMasterError.gpuFailure}
            try jpeg.write(to:folder.appendingPathComponent("sl-color16-legacy.jpg"),options:.atomic)
            settings=model;currentCapture=c;showSplash=false
            try "S_RGB16_FILES_RENDERED".write(to:result,atomically:true,encoding:.utf8)
        } catch {
            try? "S_RGB16_FILES_FAILED: \(error)".write(to:result,atomically:true,encoding:.utf8)
        }
    }

    @MainActor private func densityProfileSmoke(folder: URL, mode: String) {
        do {
            let source=mode.hasPrefix("sof") ? "m30-" : "m28-"
            let original=folder.appendingPathComponent(source+mode+"-negative.dng")
            let imported=try RawCaptureData.importedFile(original)
            let input=imported.rawCodeRequest
            guard let raw=input.filesDng else {throw PtcRefusal.source}
            var model=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.kodak2383Sampled)
            model.grainScale=0;model.halationScale=0
            try Self.densityProfileSmokeExports(capture:imported,settings:model,folder:folder,prefix:"sl-m28-before")
            let sha=SHA256.hash(data:raw).map{String(format:"%02x",$0)}.joined()
            let owned=["captureID":input.id.uuidString,"sha256":sha,"mode":mode,"state":"imported"]
            try JSONSerialization.data(withJSONObject:owned,options:.sortedKeys).write(
                to:folder.appendingPathComponent("sl-m28-owned.json"),options:.atomic)
            settings=model;currentCapture=imported;showSplash=false
        } catch {
            try? "M28 original Files import/Metal export failed".write(
                to:folder.appendingPathComponent("sl-m28-error.txt"),atomically:true,encoding:.utf8)
        }
    }

    // Only the disposable DEBUG Simulator smoke writes these synthetic exports.
    @MainActor static func densityProfileSmokeExports(capture: RawCaptureData, settings: DevelopmentSettings,
                                                       folder: URL, prefix: String) throws {
        let engine=MetalFilmEngine.shared
        guard let full=engine.renderExport(capture:capture,settings:settings),
              let png=full.pngData(),
              let jpeg=engine.jpegForExport(image:full,reportedShutter:capture.reportedShutterSeconds,
                                           reciprocity:nil) else {throw PtcRefusal.storage}
        let master=try engine.renderColorMaster(capture:capture,settings:settings)
        try png.write(to:folder.appendingPathComponent(prefix+".png"),options:.atomic)
        try jpeg.write(to:folder.appendingPathComponent(prefix+".jpg"),options:.atomic)
        try Data(contentsOf:master.file).write(to:folder.appendingPathComponent(prefix+"-rgb16.png"),options:.atomic)
    }

    @MainActor private func fieldSfrSmoke(folder: URL, mode: String) {
        let url = folder.appendingPathComponent("m26-" + mode + ".dng")
        do {
            let imported = try RawCaptureData.importedFile(url)
            let input = imported.rawCodeRequest
            guard let raw = input.filesDng, try Data(contentsOf: url) == raw
            else { throw RawCaptureData.ImportError.unsupported }
            var model = DevelopmentSettings(stock: .kodakVision3_500T, scanner: .kodak2383Sampled)
            model.grainScale = 0
            model.halationScale = 0
            guard let full = MetalFilmEngine.shared.renderExport(capture: imported, settings: model)?.pngData()
            else { throw RawCaptureData.ImportError.unsupported }
            try full.write(to: folder.appendingPathComponent("sl-m26-full.png"), options: .atomic)
            let sha = SHA256.hash(data: raw).map { String(format: "%02x", $0) }.joined()
            let owned = ["state": "imported", "mode": mode, "captureID": input.id.uuidString, "sha256": sha]
            try JSONSerialization.data(withJSONObject: owned, options: .sortedKeys).write(
                to: folder.appendingPathComponent("sl-m26-owned.json"), options: .atomic)
            settings = model
            currentCapture = imported
            showSplash = false
        } catch {
            try? "M26 original Files input or Metal render failed".write(
                to: folder.appendingPathComponent("sl-m26-error.txt"), atomically: true, encoding: .utf8)
        }
    }

    @MainActor private func losslessSfrSmoke(folder:URL,mode:String) {
        let url=folder.appendingPathComponent("m24-"+mode+"-wire.dng")
        do {
            let bytes=try Data(contentsOf:url)
            let sha=SHA256.hash(data:bytes).map{String(format:"%02x",$0)}.joined()
            let imported:RawCaptureData
            do {imported=try RawCaptureData.importedFile(url)}
            catch RawCaptureData.ImportError.unsupported where mode=="no-eoi12" {
                // A stricter Apple runtime can refuse at the original Files
                // entry. No simulated diagnostic or accepted raster.
                let denial=["state":"ingress_refused","sha256":sha,"mode":mode]
                try JSONSerialization.data(withJSONObject:denial,options:.sortedKeys).write(
                    to:folder.appendingPathComponent("sl-m24-ingress.json"),options:.atomic)
                return
            }
            let input=imported.rawCodeRequest
            guard let raw=input.filesDng,raw==bytes else {throw RawCaptureData.ImportError.unsupported}
            var model=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.kodak2383Sampled)
            model.grainScale=0;model.halationScale=0
            guard let full=MetalFilmEngine.shared.renderExport(capture:imported,settings:model)?.pngData()
            else {throw RawCaptureData.ImportError.unsupported}
            try full.write(to:folder.appendingPathComponent("sl-m24-full.png"),options:.atomic)
            let receipt=["state":"imported","mode":mode,"captureID":input.id.uuidString,"sha256":sha]
            try JSONSerialization.data(withJSONObject:receipt,options:.sortedKeys).write(
                to:folder.appendingPathComponent("sl-m24-owned.json"),options:.atomic)
            settings=model;currentCapture=imported;showSplash=false
        } catch {
            try? "M24 Files input or Metal render failed".write(
                to:folder.appendingPathComponent("sl-m24-error.txt"),atomically:true,encoding:.utf8)
        }
    }

    @MainActor private func orientationSmoke(folder:URL) {
        let status=folder.appendingPathComponent("sl-m11-status.txt")
        let engine=MetalFilmEngine.shared
        do {
            var printModel=DevelopmentSettings(stock:.kodakVision3_500T,scanner:.kodak2383Sampled)
            printModel.grainScale=0;printModel.halationScale=0;printModel.conservativeOptics=true
            for (key,ext) in [("bayer-o1","dng"),("bayer-o3","dng"),("bayer-o6","dng"),("bayer-o8","dng"),
                              ("bitmap-o1","png"),("bitmap-o6","jpg")] {
                let prefix="sl-m11-"+key
                let file=folder.appendingPathComponent(prefix+"."+ext)
                let c=try RawCaptureData.importedFile(file)
                guard ((c.dngData != nil) == (ext=="dng")),
                      let working=engine.prepareLinearFrame(from:c,maxDim:193),
                      let preview=engine.develop(source:working,settings:printModel),
                      let rendered=engine.renderExport(capture:c,settings:printModel),
                      let full=rendered.pngData(),let small=preview.pngData(),
                      let jpg=engine.jpegForExport(image:rendered,reportedShutter:c.reportedShutterSeconds,reciprocity:nil)
                else {throw RawCaptureData.ImportError.unsupported}
                if key.hasSuffix("1") || key.hasSuffix("6") {
                    guard let loupe=engine.develop(source:working,settings:printModel,cropRect:SIMD4(0.08,0.08,0.42,0.50)),
                          let crop=loupe.pngData(),engine.renderExport(capture:c,settings:printModel)?.pngData()==full
                    else {throw RawCaptureData.ImportError.unsupported}
                    try crop.write(to:folder.appendingPathComponent(prefix+"-offset-crop.png"),options:.atomic)
                }
                try full.write(to:folder.appendingPathComponent(prefix+"-full.png"),options:.atomic)
                try jpg.write(to:folder.appendingPathComponent(prefix+"-full.jpg"),options:.atomic)
                try small.write(to:folder.appendingPathComponent(prefix+"-preview.png"),options:.atomic)
            }
            let portrait=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-m11-bayer-o6.dng"))
            settings=printModel;currentCapture=portrait;showSplash=false
            try "UPRIGHT_DARKROOM_JPEG".write(to:status,atomically:true,encoding:.utf8)
        } catch {
            try? "UPRIGHT_DARKROOM_FAILED".write(to:status,atomically:true,encoding:.utf8)
        }
    }

    @MainActor private func negativeArchiveSmoke(folder:URL) {
        let e=MetalFilmEngine.shared
        let result=folder.appendingPathComponent("sl-negative-result.txt")
        do {
            let source=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-rms48-rotated.dng"))
            let golden=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-negative-independent.slneg"))
            guard source.dngData != nil,golden.dngData == nil,golden.fallbackImage == nil,
                  let other=golden.archivedNegative,other.meta.width==7,other.meta.height==517
            else {throw NegativeArchive.FormatError.unsupported}
            guard let small=e.prepareLinearFrame(from:source,maxDim:193) else {throw NegativeArchive.FormatError.unsupported}
            var set=DevelopmentSettings(stock:.kodakTmax100)
            set.d76Minutes=8.75;set.exposureEv = -0.333
            set.conservativeOptics=true;set.grainScale=2;set.outputLutId="olut_D12_sk"
            let archived=try e.renderD76Archive(capture:source,settings:set)
            let bytes=archived.encoded()
            guard archived.meta.width==256,archived.meta.height==384,
                  archived.meta.minutesCenti==875,archived.meta.evMilli == -333,
                  let _=e.develop(source:small,settings:set,cropRect:SIMD4(0.37,0.37,0.25,0.25)),
                  try e.renderD76Archive(capture:source,settings:set).encoded()==bytes,
                  let old=e.renderExport(capture:source,settings:set)?.pngData()
            else {throw NegativeArchive.FormatError.unsupported}
            let url=folder.appendingPathComponent("sl-negative-native.slneg")
            try bytes.write(to:url,options:.atomic)
            let opened=try RawCaptureData.importedFile(url)
            guard opened.dngData == nil,opened.fallbackImage == nil,
                  let view=opened.archivedNegative,view.meta==archived.meta,let png=view.image.pngData(),
                  let independent=other.image.pngData()
            else {throw NegativeArchive.FormatError.unsupported}
            try old.write(to:folder.appendingPathComponent("sl-negative-old-transmission.png"),options:.atomic)
            try png.write(to:folder.appendingPathComponent("sl-negative-archive-transmission.png"),options:.atomic)
            try independent.write(to:folder.appendingPathComponent("sl-negative-independent-transmission.png"),options:.atomic)
            let exhaustive=try RawCaptureData.importedFile(folder.appendingPathComponent("sl-negative-all-codes.slneg"))
            guard exhaustive.dngData == nil,let every=exhaustive.archivedNegative else {throw NegativeArchive.FormatError.unsupported}
            for (item,name) in [(view,"native"),(other,"independent"),(every,"all-codes")] {
                let staged=try StagedLinearTransmission(item.archive)
                let file=LinearTransmissionFile(staged)
                let target=folder.appendingPathComponent("sl-linear-"+name+".png")
                try file.stagedWrapper().write(to:target,options:.atomic,originalContentsURL:nil)
                withExtendedLifetime(file) {}
            }
            try "Production staged PNG and FileWrapper; programmatic synthetic copies, not interactive FileExporter taps"
                .write(to:folder.appendingPathComponent("sl-linear-stage.txt"),atomically:true,encoding:.utf8)
            for orientation in [1,3,6,8] {
                let prefix="sl-d76-orientation-o"+String(orientation)
                let raw=try RawCaptureData.importedFile(folder.appendingPathComponent(prefix+".dng"))
                let rendered=try e.renderD76Archive(capture:raw,settings:set)
                let path=folder.appendingPathComponent(prefix+".slneg")
                let original=rendered.encoded()
                try original.write(to:path,options:.atomic)
                let openedFile=try RawCaptureData.importedFile(path)
                guard raw.dngData != nil,openedFile.dngData==nil,openedFile.fallbackImage==nil,
                      let lightTable=openedFile.archivedNegative,lightTable.archive.encoded()==original,
                      let negativePNG=lightTable.image.pngData(),
                      let livePNG=e.renderExport(capture:raw,settings:set)?.pngData()
                else {throw NegativeArchive.FormatError.density}
                try negativePNG.write(to:folder.appendingPathComponent(prefix+"-archive.png"),options:.atomic)
                try livePNG.write(to:folder.appendingPathComponent(prefix+"-light.png"),options:.atomic)
                let stage=try StagedLinearTransmission(lightTable.archive)
                let document=LinearTransmissionFile(stage)
                try document.stagedWrapper().write(to:folder.appendingPathComponent(prefix+"-gray16.png"),
                                                   options:.atomic,originalContentsURL:nil)
                withExtendedLifetime(document) {}
            }
            currentCapture=opened;showSplash=false
            try "DENSITY_FILES_ROUNDTRIP".write(to:result,atomically:true,encoding:.utf8)
        } catch {
            try? "DENSITY_FILES_FAILED".write(to:result,atomically:true,encoding:.utf8)
        }
    }
    #endif
}
