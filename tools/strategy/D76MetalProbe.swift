import Foundation
import Metal

let args=CommandLine.arguments
precondition(args.count==3,"D76MetalProbe fixture.f32 output-prefix")
let input=try Data(contentsOf:URL(fileURLWithPath:args[1]))
precondition(!input.isEmpty && input.count%16==0)
let w=input.count/16
let device=MTLCreateSystemDefaultDevice()!
let queue=device.makeCommandQueue()!
let production=try String(contentsOfFile:"ios/SilverLab/Engine/FilmEmulsion.metal",encoding:.utf8)
let probe="""
kernel void d76ReadDensity(texture2d<float,access::read> src [[texture(0)]],
                           texture2d<float,access::write> dst [[texture(1)]],
                           constant float& t [[buffer(0)]],uint x [[thread_position_in_grid]]) {
    float d=slD76DensityFromLinear(src.read(uint2(x,0)).rgb,0.0,t);
    dst.write(float4(d,d,d,1),uint2(x,0));
}
"""
let lib=try device.makeLibrary(source:production+probe,options:nil)
let density=try device.makeComputePipelineState(function:lib.makeFunction(name:"d76ReadDensity")!)
let display=try device.makeComputePipelineState(function:lib.makeFunction(name:"emulsionKernel")!)
let desc=MTLTextureDescriptor.texture2DDescriptor(pixelFormat:.rgba32Float,width:w,height:1,mipmapped:false)
desc.storageMode = .shared
desc.usage=[.shaderRead,.shaderWrite]
let src=device.makeTexture(descriptor:desc)!, out=device.makeTexture(descriptor:desc)!
let region=MTLRegionMake2D(0,0,w,1)
input.withUnsafeBytes{src.replace(region:region,mipmapLevel:0,withBytes:$0.baseAddress!,bytesPerRow:w*16)}
let bytes=try Data(contentsOf:URL(fileURLWithPath:"app/src/main/assets/filmprofiles/metal/kodak_tmax_100.slm1"))
let table=bytes.withUnsafeBytes{device.makeBuffer(bytes:$0.baseAddress!,length:bytes.count,options:.storageModeShared)!}
var dp=Data(), sp=Data()
for minute:Float in [6,7.5,8.75,10] {
    var time=minute
    for p in [density,display] {
        let cmd=queue.makeCommandBuffer()!, enc=cmd.makeComputeCommandEncoder()!
        enc.setComputePipelineState(p)
        enc.setTexture(src,index:0);enc.setTexture(out,index:1)
        if p === density {
            enc.setBytes(&time,length:4,index:0)
        } else {
            var params=[Float](repeating:0,count:64)
            params[20]=Float(bitPattern:1);params[27]=minute;params[58]=1;params[59]=1;params[62]=Float(w);params[63]=1
            enc.setBuffer(table,offset:0,index:1)
            enc.setBytes(&params,length:params.count*4,index:0)
        }
        enc.dispatchThreads(MTLSize(width:w,height:1,depth:1),threadsPerThreadgroup:MTLSize(width:16,height:1,depth:1))
        enc.endEncoding();cmd.commit();cmd.waitUntilCompleted()
        precondition(cmd.status == .completed, cmd.error?.localizedDescription ?? "Metal completion failed")
        var pixels=[Float](repeating:0,count:w*4)
        out.getBytes(&pixels,bytesPerRow:w*16,from:region,mipmapLevel:0)
        if p === density {dp.append(pixels.withUnsafeBytes{Data($0)})} else {sp.append(pixels.withUnsafeBytes{Data($0)})}
    }
}
try dp.write(to:URL(fileURLWithPath:args[2]+"-D.f32"))
try sp.write(to:URL(fileURLWithPath:args[2]+"-display.f32"))
print("Metal host: \(device.name); \(w) synthetic samples × 4 tank times, FP32 readback")

