import Foundation
import CoreGraphics
import ImageIO

let width=CommandLine.arguments.count>5 ? (Int(CommandLine.arguments[4]) ?? 0):1728
let height=CommandLine.arguments.count>5 ? (Int(CommandLine.arguments[5]) ?? 0):256
precondition((1...4096).contains(width) && (1...4096).contains(height) && width*height<=12_000_000)

func read(_ path:String)->[UInt8] {
    guard let src=CGImageSourceCreateWithURL(URL(fileURLWithPath:path) as CFURL,nil),
          let image=CGImageSourceCreateImageAtIndex(src,0,nil),image.width==width,image.height==height else {
        fatalError("Expected a decodable \(width)×\(height) image")
    }
    var data=[UInt8](repeating:0,count:width*height*4)
    data.withUnsafeMutableBytes { pixels in
        let ctx=CGContext(data:pixels.baseAddress,width:width,height:height,bitsPerComponent:8,bytesPerRow:width*4,
                          space:CGColorSpace(name:CGColorSpace.sRGB)!,bitmapInfo:CGImageAlphaInfo.premultipliedLast.rawValue)!
        ctx.draw(image,in:CGRect(x:0,y:0,width:width,height:height))
    }
    return data
}
let on=read(CommandLine.arguments[1]),off=read(CommandLine.arguments[2])
let flipSecondY=CommandLine.arguments.count==8 && CommandLine.arguments[7]=="--flip-second-y"
var changed=0
var maxDelta=0
for i in stride(from:0,to:on.count,by:4) {
    let y=i/(4*width), x=i%(4*width)
    let j=flipSecondY ? (height-1-y)*width*4+x : i
    let rChanged: Bool = on[i] != off[j]
    let gChanged: Bool = on[i+1] != off[j+1]
    let bChanged: Bool = on[i+2] != off[j+2]
    if rChanged || gChanged || bChanged { changed += 1 }
    for channel in 0..<3 {maxDelta=max(maxDelta,abs(Int(on[i+channel])-Int(off[j+channel])))}
}
let scenario = CommandLine.arguments.count>3 ? CommandLine.arguments[3] : "RMS48 control vs candidate"
if CommandLine.arguments.count>6 {
    let limit=Int(CommandLine.arguments[6]) ?? -1
    precondition((0...255).contains(limit) && maxDelta<=limit,"\(scenario): sRGB preview mismatch")
    print("Maximum absolute sRGB code difference:",maxDelta)
} else {
    precondition(changed>100,"\(scenario): images unexpectedly identical")
}
print("\(scenario): Synthetic import → Darkroom → native render, \(width)×\(height); differing RGB pixels:",changed)

