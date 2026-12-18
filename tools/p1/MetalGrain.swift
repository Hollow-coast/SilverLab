import Metal
import Foundation
let dev=MTLCreateSystemDefaultDevice()!
let lib=try dev.makeLibrary(source: String(contentsOfFile:"ios/SilverLab/Engine/FilmEmulsion.metal",encoding:.utf8), options:nil)
let pipe=try dev.makeComputePipelineState(function:lib.makeFunction(name:"emulsionKernel")!)
let queue=dev.makeCommandQueue()!
let n=512
let desc=MTLTextureDescriptor.texture2DDescriptor(pixelFormat:.rgba32Float,width:n,height:n,mipmapped:false)
desc.storageMode = .shared
desc.usage=[.shaderRead,.shaderWrite]
let src=dev.makeTexture(descriptor:desc)!
let dst=dev.makeTexture(descriptor:desc)!
let region=MTLRegionMake2D(0,0,n,n)
let data=try Data(contentsOf:URL(fileURLWithPath:"app/src/main/assets/filmprofiles/metal/kodak_portra_400.slm1"))
let buffer=data.withUnsafeBytes { dev.makeBuffer(bytes:$0.baseAddress!,length:data.count,options:.storageModeShared)! }
func run(_ h:Float,_ grain:Float,_ rays:Int)->Double {
 var b=[Float](repeating:h,count:n*n*4)
 src.replace(region:region,mipmapLevel:0,withBytes:&b,bytesPerRow:n*16)
 var p=[Float](repeating:0,count:64)
 p[2]=grain; p[7]=0.3; p[8]=0.16; p[9]=1.02; p[10]=0.44;p[19]=1
 p[22]=Float(bitPattern:1);p[24]=Float(bitPattern:UInt32(rays));p[58]=1;p[59]=1;p[62]=Float(n);p[63]=Float(n)
 let cmd=queue.makeCommandBuffer()!
 let enc=cmd.makeComputeCommandEncoder()!
 enc.setComputePipelineState(pipe)
 enc.setTexture(src,index:0);enc.setTexture(dst,index:1);enc.setBuffer(buffer,offset:0,index:1)
 enc.setBytes(&p,length:p.count*4,index:0)
 let size=MTLSize(width:16,height:16,depth:1)
 enc.dispatchThreads(MTLSize(width:n,height:n,depth:1),threadsPerThreadgroup:size)
 enc.endEncoding();cmd.commit();cmd.waitUntilCompleted()
 precondition(cmd.status == .completed)
 dst.getBytes(&b,bytesPerRow:n*16,from:region,mipmapLevel:0)
 var mean=0.0, sq=0.0
 for i in stride(from:0,to:b.count,by:4) {
  let x=Double(b[i+1])
  let d = -log10(x > 0.04045 ? pow((x+0.055)/1.055,2.4) : x/12.92)
  mean+=d; sq+=d*d
 }
 mean/=Double(n*n)
 print("H",h,"grain",grain,"rays",rays,"mean D",mean,"SD",sqrt(max(0,sq/Double(n*n)-mean*mean)))
 return mean
}
let base=run(0.18,0,1)
for rays in [1,4,16] {precondition(abs(run(0.18,1,rays)-base)<0.002)}
let white=run(1,0,1), high=run(2,0,1), upper=run(4,0,1)
precondition(white<high && high<upper)
