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
let changed=stride(from:0,to:on.count,by:4).filter{on[$0] != off[$0] || on[$0+1] != off[$0+1] || on[$0+2] != off[$0+2]}.count
precondition(changed>100,"RMS48 control and candidate unexpectedly identical")
print("Raster import → T-Max Darkroom → native render: 1728×256; differing RGB pixels:",changed)

