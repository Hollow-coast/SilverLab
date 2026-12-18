import Foundation
import CoreGraphics
import ImageIO
import UniformTypeIdentifiers

// Independent top-left ImageIO oracle. This tool never loads SilverLab code.
let width=384,height=256
let out=URL(fileURLWithPath:CommandLine.arguments[2],isDirectory:true)
func output(_ name:String)->URL {out.appendingPathComponent(name)}
func open(_ url:URL)->(CGImageSource,CGImage) {
    guard let s=CGImageSourceCreateWithURL(url as CFURL,nil),
          let i=CGImageSourceCreateImageAtIndex(s,0,[kCGImageSourceShouldCacheImmediately:true] as CFDictionary)
    else {fatalError("Cannot decode "+url.lastPathComponent)}
    return (s,i)
}
func rgb(_ i:CGImage)->[UInt8] {
    let w=i.width,h=i.height
    var result=[UInt8](repeating:0,count:w*h*4)
    result.withUnsafeMutableBytes { (b:UnsafeMutableRawBufferPointer) in
        let ctx=CGContext(data:b.baseAddress,width:w,height:h,bitsPerComponent:8,bytesPerRow:w*4,
                          space:CGColorSpace(name:CGColorSpace.sRGB)!,
                          bitmapInfo:CGImageAlphaInfo.premultipliedLast.rawValue)!
        ctx.draw(i,in:CGRect(x:0,y:0,width:w,height:h))
    }
    return result
}
func markerStrength(_ pixels:[UInt8],_ w:Int,_ h:Int,_ orientation:Int,
                    _ u:Double,_ v:Double,mirroredY:Bool)->Double {
    func at(_ px:Double,_ py:Double,_ c:Int)->Double {
        let x,y:Double
        switch orientation {
        case 1: (x,y)=(px,py)
        case 3: (x,y)=(1-px,1-py)
        case 6: (x,y)=(1-py,px)
        case 8: (x,y)=(py,1-px)
        default: preconditionFailure("Unsupported orientation fixture")
        }
        let y0=mirroredY ? 1-y:y
        return Double(pixels[4*(Int(y0*Double(h))*w+Int(x*Double(w)))+c])
    }
    return (0..<3).map {c in abs(at(u,v,c)-(at(u-0.065,v,c)+at(u+0.065,v,c))/2)}.max()!
}
func generate() {
    var data=[UInt8]()
    for y in 0..<height {
        for x in 0..<width {
            let u=Double(x)/Double(width),v=Double(y)/Double(height)
            var rgb=[UInt8(47+60*u+32*v),UInt8(51+59*u+23*v),UInt8(55+49*u+14*v)]
            if abs(u-0.125)<0.038 && abs(v-0.145)<0.040 {rgb=[245,23,31]}
            if abs(u-0.865)<0.039 && abs(v-0.715)<0.039 {rgb=[32,52,234]}
            if abs(u-0.29)<0.038 && abs(v-0.69)<0.038 {rgb=[230,199,31]}
            data.append(contentsOf:rgb)
        }
    }
    let cg=CGImage(width:width,height:height,bitsPerComponent:8,bitsPerPixel:24,bytesPerRow:width*3,
                   space:CGColorSpace(name:CGColorSpace.sRGB)!,bitmapInfo:[],
                   provider:CGDataProvider(data:Data(data) as CFData)!,decode:nil,shouldInterpolate:false,intent:.defaultIntent)!
    let png=CGImageDestinationCreateWithURL(output("sl-m11-bitmap-o1.png") as CFURL,UTType.png.identifier as CFString,1,nil)!
    CGImageDestinationAddImage(png,cg,nil);precondition(CGImageDestinationFinalize(png))
    let jpeg=CGImageDestinationCreateWithURL(output("sl-m11-bitmap-o6.jpg") as CFURL,UTType.jpeg.identifier as CFString,1,nil)!
    let props:[CFString:Any]=[kCGImagePropertyOrientation:6,kCGImageDestinationLossyCompressionQuality:0.99,
                             kCGImagePropertyExifDictionary:[kCGImagePropertyExifExposureTime:0.025]]
    CGImageDestinationAddImage(jpeg,cg,props as CFDictionary);precondition(CGImageDestinationFinalize(jpeg))
}
func verify() {
    for (category,orientations) in [("bayer",[1,3,6,8]),("bitmap",[1,6])] {
        let markers=category=="bayer" ? [(0.125,0.145),(0.865,0.715)] : [(0.125,0.145),(0.865,0.715),(0.29,0.69)]
        for o in orientations {
            let prefix="sl-m11-"+category+"-o"+String(o)
            let (_,full)=open(output(prefix+"-full.png"))
            let (_,preview)=open(output(prefix+"-preview.png"))
            let (metadata,encoded)=open(output(prefix+"-full.jpg"))
            let flat=rgb(full),jpg=rgb(encoded)
            let expect=o<5 ? (width,height):(height,width)
            precondition(full.width==expect.0 && full.height==expect.1)
            precondition(encoded.width==expect.0 && encoded.height==expect.1 && encoded.bitsPerComponent==8)
            let info=CGImageSourceCopyPropertiesAtIndex(metadata,0,nil) as? [CFString:Any]
            precondition((info?[kCGImagePropertyOrientation] as? NSNumber)?.intValue ?? 1 == 1)
            if category=="bitmap" && o==6 {
                let exif=info?[kCGImagePropertyExifDictionary] as? [CFString:Any]
                precondition(abs(((exif?[kCGImagePropertyExifExposureTime] as? NSNumber)?.doubleValue ?? 0)-0.025)<1e-6)
            }
            for (image,bytes) in [(full,flat),(encoded,jpg),(preview,rgb(preview))] {
                for (u,v) in markers {
                    let good=markerStrength(bytes,image.width,image.height,o,u,v,mirroredY:false)
                    let mirror=markerStrength(bytes,image.width,image.height,o,u,v,mirroredY:true)
                    precondition(good>=6 && good>1.35*mirror,
                                 prefix+" top-left marker missing: "+String(good)+" / "+String(mirror))
                }
            }
            var energy=0.0
            for i in 0..<flat.count where i%4 != 3 {
                let residual=Double(flat[i])-Double(jpg[i]);energy+=residual*residual
            }
            let rmse=sqrt(energy/Double(full.width*full.height*3))
            precondition(rmse<6,prefix+" JPEG drift exceeds codec tolerance")
            print(prefix,"absolute preview/full/JPEG pass; RGB JPEG RMSE",rmse)
            if o==1 || o==6 {
                let (_,loupe)=open(output(prefix+"-offset-crop.png"))
                let v=rgb(preview), c=rgb(loupe), w=preview.width,h=preview.height
                precondition((w,h)==(loupe.width,loupe.height))
                var correct=0.0,reversed=0.0,n=0
                for y in stride(from:6,to:h-6,by:4) {
                    for x in stride(from:6,to:w-6,by:4) {
                        let sx=Int((0.08+(Double(x)+0.5)/Double(w)*0.42)*Double(w))
                        let sy=Int((0.08+(Double(y)+0.5)/Double(h)*0.50)*Double(h))
                        let wrongY=Int((0.42+(Double(y)+0.5)/Double(h)*0.50)*Double(h))
                        for k in 0..<3 {
                            let i=4*(y*w+x)+k
                            let estimated=4*(sy*w+sx)+k
                            let opposite=4*(wrongY*w+sx)+k
                            // Separate the smooth field from nearest-vs-bilinear discrepancies at edges.
                            let neighbor=[estimated-4,estimated+4,estimated-4*w,estimated+4*w].map{Int(v[$0])}
                            let code=Int(v[estimated])
                            guard let small=neighbor.min(),let large=neighbor.max(),
                                  max(large,code)-min(small,code)<=8 else {continue}
                            let a=Double(c[i])-Double(code),b=Double(c[i])-Double(v[opposite])
                            correct+=a*a;reversed+=b*b;n+=1
                        }
                    }
                }
                precondition(n>100 && correct*9<reversed && sqrt(correct/Double(n))<3,
                             prefix+" off-center loupe samples wrong visual region")
                print(prefix,"noncentral loupe correct vs wrong-Y RMS",sqrt(correct/Double(n)),sqrt(reversed/Double(n)))
            }
        }
    }
}
precondition(CommandLine.arguments.count==3)
switch CommandLine.arguments[1] {
case "generate": generate()
case "verify": verify()
default: preconditionFailure("generate|verify <directory>")
}
