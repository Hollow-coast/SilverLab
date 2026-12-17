import Foundation
import CoreGraphics
import ImageIO

func read(_ path:String)->[UInt8] {
    guard let src=CGImageSourceCreateWithURL(URL(fileURLWithPath:path) as CFURL,nil),
          let image=CGImageSourceCreateImageAtIndex(src,0,nil),image.width==1728,image.height==256 else {
        fatalError("Expected a decodable 1728×256 image")
    }
    var data=[UInt8](repeating:0,count:1728*256*4)
    data.withUnsafeMutableBytes { pixels in
        let ctx=CGContext(data:pixels.baseAddress,width:1728,height:256,bitsPerComponent:8,bytesPerRow:1728*4,
                          space:CGColorSpace(name:CGColorSpace.sRGB)!,bitmapInfo:CGImageAlphaInfo.premultipliedLast.rawValue)!
        ctx.draw(image,in:CGRect(x:0,y:0,width:1728,height:256))
    }
    return data
}
let on=read(CommandLine.arguments[1]),off=read(CommandLine.arguments[2])
var changed=0
for i in stride(from:0,to:on.count,by:4) {
    let rChanged: Bool = on[i] != off[i]
    let gChanged: Bool = on[i+1] != off[i+1]
    let bChanged: Bool = on[i+2] != off[i+2]
    if rChanged || gChanged || bChanged { changed += 1 }
}
let scenario = CommandLine.arguments.count>3 ? CommandLine.arguments[3] : "RMS48 control vs candidate"
precondition(changed>100,"\(scenario): images unexpectedly identical")
print("\(scenario): Raster import → T-Max Darkroom → native render, 1728×256; differing RGB pixels:",changed)

