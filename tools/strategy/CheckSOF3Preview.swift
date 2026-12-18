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
do {
    let args=CommandLine.arguments
    guard args.count==4 else {throw Check.input}
    switch args[1] {
    case "pair":try verifyPair(args[2],args[3])
    case "panel":try verifyPanel(args[2],args[3])
    default:throw Check.input
    }
} catch {
    fputs("SOF3 verification failed: \(error)\n",stderr)
    exit(1)
}
