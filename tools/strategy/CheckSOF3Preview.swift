import CoreGraphics
import Foundation
import ImageIO
import Vision

enum Check: Error { case input, image, pixels, screenshot }

func read(_ path: String) throws -> CGImage {
    guard let src=CGImageSourceCreateWithURL(URL(fileURLWithPath:path) as CFURL,nil),
          let image=CGImageSourceCreateImageAtIndex(src,0,nil) else {throw Check.image}
    return image
}

func raster(_ path: String) throws -> ([UInt8],Int,Int) {
    let img=try read(path)
    guard img.width==253,img.height==377 else {throw Check.image}
    let w=img.width,h=img.height
    var data=[UInt8](repeating:0,count:w*h*4)
    try data.withUnsafeMutableBytes { (out:UnsafeMutableRawBufferPointer) in
        guard let cs=CGColorSpace(name:CGColorSpace.sRGB),
              let ctx=CGContext(data:out.baseAddress,width:w,height:h,bitsPerComponent:8,bytesPerRow:w*4,
                                space:cs,bitmapInfo:CGImageAlphaInfo.premultipliedLast.rawValue)
        else {throw Check.image}
        ctx.draw(img,in:CGRect(x:0,y:0,width:w,height:h))
    }
    return (data,w,h)
}
func verifyPair(_ a: String, _ b: String) throws {
    let (c,w,h)=try raster(a)
    let (d,_,_)=try raster(b)
    guard c==d else {throw Check.pixels}
    var colours=Set<Int>()
    for i in stride(from:0,to:c.count,by:4) {
        let r=Int(c[i]),g=Int(c[i+1]),b=Int(c[i+2])
        colours.insert((r << 16) | (g << 8) | b)
    }
    guard colours.count>=16 else {throw Check.pixels}
    print("Production Darkroom",w,h,"decoded RGB(A) exact, nonempty;",colours.count,"distinct RGB values")
}
func verifyPanel(_ path: String, _ type: String) throws {
    let img=try read(path)
    guard img.width>=600,img.height>img.width,type=="ready" || type=="refused" else {throw Check.screenshot}
    let request=VNRecognizeTextRequest()
    request.recognitionLevel = .accurate
    request.recognitionLanguages=["en-US"]
    try VNImageRequestHandler(cgImage:img).perform([request])
    let rows=request.results?.compactMap{$0.topCandidates(1).first?.string.lowercased()} ?? []
    let text=rows.joined(separator:" ")
    // The fresh hosted runtime runs in English. This independently rejects the
    // old camera permission overlay instead of trusting the UI marker alone.
    guard text.contains("raw levels"),!text.contains("access the camera"),
          !text.contains("would like to access"),!text.contains("allow access"),
          type=="ready" ? (text.contains("structural bayer") && text.contains("declared white"))
                        : text.contains("not measured") else {
        fputs("RAW level panel text not readable: \(text)\n",stderr)
        throw Check.screenshot
    }
    print("\(type) actual SwiftUI sheet readable, no camera overlay")
}
// M18: independently establish a real, nonblank production file and the
// visible e-SFR action/result. No reuse of RAW numbers as a pixel proof.
func checkSfrRaster(_ path:String,_ expected:String,maximum:Int=1024) throws {
    let dims=expected.split(separator:"x").compactMap{Int($0)}
    let image=try read(path)
    guard dims.count==2,dims[0]==image.width,dims[1]==image.height,
          (200...maximum).contains(image.width),(200...maximum).contains(image.height)
    else {throw Check.image}
    let width=image.width,height=image.height
    var rgb=[UInt8](repeating:0,count:width*height*4)
    try rgb.withUnsafeMutableBytes { (out:UnsafeMutableRawBufferPointer) in
        guard let cs=CGColorSpace(name:CGColorSpace.sRGB),
              let ctx=CGContext(data:out.baseAddress,width:width,height:height,bitsPerComponent:8,bytesPerRow:width*4,
                                space:cs,bitmapInfo:CGImageAlphaInfo.premultipliedLast.rawValue)
        else {throw Check.image}
        ctx.draw(image,in:CGRect(x:0,y:0,width:width,height:height))
    }
    var colours=Set<Int>()
    for i in stride(from:0,to:rgb.count,by:4) {
        let a=Int(rgb[i]),b=Int(rgb[i+1]),c=Int(rgb[i+2])
        colours.insert((a<<16)|(b<<8)|c)
    }
    guard colours.count>=32 else {throw Check.pixels}
    print("Real production Darkroom",width,height,colours.count,"distinct RGB values")
}

func checkSfrPanel(_ path:String,_ type:String) throws {
    let img=try read(path)
    guard img.width>=600,img.height>img.width,["ready","refused","no-crossing"].contains(type)
    else {throw Check.screenshot}
    let request=VNRecognizeTextRequest()
    request.recognitionLevel = .accurate
    request.recognitionLanguages=["en-US"]
    try VNImageRequestHandler(cgImage:img).perform([request])
    let rows=request.results?.compactMap{$0.topCandidates(1).first?.string.lowercased()} ?? []
    let text=rows.joined(separator:" ")
    let compact=text.filter{!$0.isWhitespace}.replacingOccurrences(of:"sfr5o",with:"sfr50")
        .replacingOccurrences(of:"sfr1o",with:"sfr10")
    let resultReadable=type=="refused" ? text.contains("not measured")
        : compact.contains("sfr50") && compact.contains("sfr10") &&
          (type != "no-crossing" || text.contains("not reached"))
    guard text.contains("raw levels"),!text.contains("access the camera"),
          !text.contains("would like to access"),!text.contains("allow access"),resultReadable else {
        fputs("Slanted-edge panel text not readable: \(text)\n",stderr)
        throw Check.screenshot
    }
    print(type,"actual SwiftUI e-SFR section readable, no camera overlay")
}
// Match the actual new coordinates separately from the inherited e-SFR guard.
func readableFieldSfrText(_ text: String, field: String, roi: [Int], center: [Int]) -> Bool {
    let names = ["center":"center", "topLeft":"top left", "bottomRight":"bottom right"]
    guard let name = names[field], roi.count == 2, center.count == 2,
          text.range(of: #"\bsensor\s+region\s*:\s*"# + name + #"\b"#, options: .regularExpression) != nil,
          !text.contains("access the camera"), !text.contains("would like to access"),
          !text.contains("allow access"), !text.contains("central density") else { return false }
    let xy = #"\s*\(?\s*"# + String(roi[0]) + #"\s*,\s*"# + String(roi[1]) + #"\s*\)?"#
    let middle = #"\s*\(?\s*"# + String(center[0]) + #"\s*,\s*"# + String(center[1]) + #"\s*\)?"#
    // OCR may recognize only this literal ROI label as ROL/RO1; numeric
    // coordinates and 128×128 remain mandatory and are never substituted.
    return text.range(of: #"\braw\s+ro[il1]\s+origin"# + xy + #"\b"#, options: .regularExpression) != nil &&
           text.range(of: #"\bactual\s+center"# + middle + #"\b"#, options: .regularExpression) != nil &&
           text.range(of: #"\b128\s*[×x]\s*128\s+g\s+in\s+red\s+row\b"#, options: .regularExpression) != nil
}

func checkFieldSfrPanel(_ path: String, _ report: String) throws {
    let data = try Data(contentsOf: URL(fileURLWithPath: report))
    guard let report = try JSONSerialization.jsonObject(with: data) as? [String:Any],
          let field = report["field"] as? String,
          let center = report["center"] as? [Int],
          let shape = report["roi"] as? [String:Any], let roi = shape["xy"] as? [Int],
          report["state"] as? String == "ready"
    else { throw Check.input }
    try checkSfrPanel(path, report["sfr10"] is NSNull ? "no-crossing" : "ready")
    let img = try read(path)
    let request = VNRecognizeTextRequest()
    request.recognitionLevel = .accurate
    request.recognitionLanguages = ["en-US"]
    try VNImageRequestHandler(cgImage:img).perform([request])
    let text = (request.results?.compactMap { $0.topCandidates(1).first?.string.lowercased() } ?? [])
        .joined(separator: " ")
    guard readableFieldSfrText(text, field: field, roi: roi, center: center) else {
        fputs("Native SFR field and coordinates not readable: \(text)\n", stderr)
        throw Check.screenshot
    }
    print(field, "actual selected SFR region, center and native G_R grid readable")
}

func checkDensityPanel(_ path:String,_ mode:String) throws {
    let img=try read(path)
    guard img.width>=600,img.height>img.width,["odd","mixed","too-small"].contains(mode)
    else {throw Check.screenshot}
    let request=VNRecognizeTextRequest()
    request.recognitionLevel = .accurate
    request.recognitionLanguages=["en-US"]
    try VNImageRequestHandler(cgImage:img).perform([request])
    let text=(request.results?.compactMap{$0.topCandidates(1).first?.string.lowercased()} ?? [])
        .joined(separator:" ")
    let readable:Bool
    switch mode {
    case "odd":
        readable=text.contains("mean d") && text.contains("mean transmission") &&
                 text.contains("1.26302") && text.contains("1.26256")
    case "mixed":
        readable=text.contains("mean d") && text.contains("mean transmission") &&
                 text.contains("2.00000") && text.contains("0.30099")
    default:
        readable=text.contains("cannot measure this area") && !text.contains("mean transmission")
    }
    guard text.contains("central density"),!text.contains("access the camera"),
          !text.contains("would like to access"),!text.contains("allow access"),readable else {
        fputs("Density panel text not readable: \(text)\n",stderr)
        throw Check.screenshot
    }
    print(mode,"actual SwiftUI density panel readable, no camera overlay")
}

// M28: match coordinates and the displayed numeric bands against the
// independently checked JSON. Do not accept digits guessed from OCR.
func checkRawDensityProfilePanel(_ path:String,_ receipt:String) throws {
    let img=try read(path)
    let data=try Data(contentsOf:URL(fileURLWithPath:receipt))
    guard img.width>=600,img.height>img.width,
          let value=try JSONSerialization.jsonObject(with:data) as? [String:Any],
          let state=value["state"] as? String else {throw Check.screenshot}
    let request=VNRecognizeTextRequest()
    request.recognitionLevel = .accurate
    request.recognitionLanguages=["en-US"]
    try VNImageRequestHandler(cgImage:img).perform([request])
    let text=(request.results?.compactMap{$0.topCandidates(1).first?.string.lowercased()} ?? [])
        .joined(separator:" ")
    func has(_ pattern:String)->Bool {text.range(of:pattern,options:.regularExpression) != nil}
    let cfa = #"g\s*[_ -]?\s*r"#
    let named=text.contains("effective transmission profile")
    let readable:Bool
    switch state {
    case "refused":
        guard let reason=value["reason"] as? String,value["report"]==nil else {throw Check.input}
        switch reason {
        case "duplicate":
            readable = !named && text.contains("profile not measured") && has(#"identical\s+"# + cfa + #"\s+samples"#)
        case "storage":
            guard value["sourceProof"] as? String=="terminal-refusal" else {throw Check.input}
            readable = !named && text.contains("profile not measured") &&
                text.contains("raw storage could not be verified") && has(#"\bsof\s*3\s+strip\b"#)
        default: throw Check.input
        }
    case "ready":
        guard let report=value["report"] as? [String:Any],let region=report["region"] as? [String:Int],
              let x=region["firstX"],let y=region["firstY"],(0...12000).contains(x),(0...12000).contains(y),
              let bands=report["bands"] as? [[String:Any]],bands.count==8 else {throw Check.input}
        let coords = #"\bfirst\s+"# + cfa
            + #"\s+sample\s*:\s*x\s*=\s*"# + String(x) + #"\s*,?\s*y\s*=\s*"# + String(y)
            + #"\b[^0-9]{0,8}64\s*[×x]\s*64\b"#
        let posix=Locale(identifier:"en_US_POSIX")
        var matches=0
        for (index,band) in bands.enumerated() {
            guard let first=band["firstX"] as? Int,first==x+16*index,
                  let t=band["transmission"] as? Double,t>0,t<=1,
                  let d=band["density"] as? Double,d.isFinite,d>=0 else {throw Check.input}
            let tText=NSRegularExpression.escapedPattern(for:String(format:"%.5f",locale:posix,t))
            let dText=NSRegularExpression.escapedPattern(for:String(format:"%.5f",locale:posix,d))
            let row = #"\bx\s*=\s*"# + String(first) + #"\b[^a-z0-9]{0,8}t\s*=\s*"# + tText
                + #"\b[^a-z0-9]{0,8}d\s*=\s*"# + dText + #"\b"#
            if has(row) {matches += 1}
        }
        let oddSOF3 = value["sourceProof"] as? String == "odd-on-demand"
        // In the new odd SOF3 smoke the same screen contains a successful
        // D(x) and an independent histogram refusal. Require actual pixels
        // to name that refusal; older receipts do not select this extra gate.
        let histogram = #"\braw\s+histogram\s+not\s+measured\s*:\s*active\s+area\b"#
        readable = named && has(coords) && matches>=2 &&
            (!oddSOF3 || (has(histogram) && !text.contains("profile not measured")))
    default:
        throw Check.input
    }
    guard text.contains("raw levels"),!text.contains("central density"),!text.contains("access the camera"),
          !text.contains("would like to access"),!text.contains("allow access"),readable else {
        fputs("RAW transmission profile not readable: \(text)\n",stderr)
        throw Check.screenshot
    }
    print(state,"actual SwiftUI RAW transmission profile readable, no camera overlay")
}

func readablePtcPanelText(_ text:String,_ mode:String)->Bool {
    guard text.contains("raw levels"),!text.contains("access the camera"),
          !text.contains("would like to access"),!text.contains("allow access") else {return false}
    switch mode {
    case "mismatch":return text.contains("pair not measured") && text.contains("iso")
    case "duplicate":return text.contains("pair not measured") && text.contains("codes are identical")
    case "clip":return text.contains("pair observations") && text.contains("variance unavailable")
    case "flat","swap":
        // Hosted Vision recognized the last I in "ROI" as L. Accept that
        // alias only on the label with both real coordinates and the full size.
        let roi = #"\bnative\s+stored\s+ro[il]:\s*x\s*=\s*[0-9]+\s*,\s*y\s*=\s*[0-9]+(?:\s*[·•]\s*|\s+)128\s*[×x]\s*128\b"#
        return text.contains("pair observations") && text.range(of:roi,options:.regularExpression) != nil &&
            text.contains("4096") && text.contains("means:")
    default:return false
    }
}

func checkPtcPanel(_ path:String,_ mode:String) throws {
    let img=try read(path)
    guard img.width>=600,img.height>img.width,["flat","swap","clip","mismatch","duplicate"].contains(mode)
    else {throw Check.screenshot}
    let request=VNRecognizeTextRequest()
    request.recognitionLevel = .accurate
    request.recognitionLanguages=["en-US"]
    try VNImageRequestHandler(cgImage:img).perform([request])
    let text=(request.results?.compactMap{$0.topCandidates(1).first?.string.lowercased()} ?? [])
        .joined(separator:" ")
    guard readablePtcPanelText(text,mode) else {
        fputs("PTC panel text not readable: \(text)\n",stderr)
        throw Check.screenshot
    }
    print(mode,"actual SwiftUI Bayer pair panel readable, no camera overlay")
}

do {
    let args=CommandLine.arguments
    guard args.count==4 else {throw Check.input}
    switch args[1] {
    case "pair":try verifyPair(args[2],args[3])
    case "panel":try verifyPanel(args[2],args[3])
    case "sfr-raster":try checkSfrRaster(args[2],args[3])
    case "sfr-panel":try checkSfrPanel(args[2],args[3])
    case "sfr-field-raster":try checkSfrRaster(args[2],args[3],maximum:1536)
    case "sfr-field-panel":try checkFieldSfrPanel(args[2],args[3])
    case "density-panel":try checkDensityPanel(args[2],args[3])
    case "ptc-panel":try checkPtcPanel(args[2],args[3])
    case "raw-profile-panel":try checkRawDensityProfilePanel(args[2],args[3])
    default:throw Check.input
    }
} catch {
    fputs("SOF3 verification failed: \(error)\n",stderr)
    exit(1)
}
