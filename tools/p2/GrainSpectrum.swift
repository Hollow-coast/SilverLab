import Foundation
import Metal

// Desktop diagnostic for the Android analytic kernel. No substitute for driver tests.
let device = MTLCreateSystemDefaultDevice()!
let queue = device.makeCommandQueue()!
var src = try String(contentsOfFile:"app/src/main/resources/silverlab/grain.glsl",encoding:.utf8)
// Keep the full shared shader, translating only GLSL syntax.
src=src.replacingOccurrences(of:" = float[22](",with:" = {")
    .replacingOccurrences(of:" = vec4[22](",with:" = {")
    .replacingOccurrences(of:" = vec2[9](",with:" = {")
    .replacingOccurrences(of:" = vec4[32](",with:" = {")
for name in ["HP5_SIGMA","HP5_TAPS","SCAN_CDF","rms48Wave"] {
    let start=src.range(of:"const "+(name=="HP5_SIGMA" ? "float" : (name=="SCAN_CDF" ? "vec2" : "vec4"))+" "+name)!.upperBound
    let close=src.range(of:");",range:start..<src.endIndex)!
    src.replaceSubrange(close,with:"};")
}
for (a,b) in [("\nconst ","\nconstant "),("ivec2","int2"),("vec2","float2"),("vec3","float3"),("vec4","float4"),("out float gain","thread float& gain"),("out float3 gain","thread float3& gain"),("inversesqrt","rsqrt"),("roundEven","rint")] {
    src=("\n"+src).replacingOccurrences(of:a,with:b)
}
src="#include <metal_stdlib>\nusing namespace metal;\n"+src+"""
kernel void field(device float* outD [[buffer(0)]],constant float* p [[buffer(1)]],uint2 xy [[thread_position_in_grid]]) {
    float4 grid = float4(p[4],p[4],p[0],p[0]);
    float4 model = float4(p[1],p[2],0,p[6]);
    float3 d = grainInput(float3(p[3]));
    float3 delta = grainResidual(grainDelta(d,float2(xy)+0.5,grid,model,16,p[5]>0));
    outD[xy.y*512+xy.x] = delta.g;
}
"""
let lib = try device.makeLibrary(source:src,options:nil)
let pipe = try device.makeComputePipelineState(function:lib.makeFunction(name:"field")!)
let buf = device.makeBuffer(length:512*512*4,options:.storageModeShared)!
while let line=readLine() {
    var p=line.split(separator:" ").map {Float($0)!}
    precondition(p.count==7)
    let cmd=queue.makeCommandBuffer()!
    let enc=cmd.makeComputeCommandEncoder()!
    enc.setComputePipelineState(pipe)
    enc.setBuffer(buf,offset:0,index:0)
    enc.setBytes(&p,length:p.count*4,index:1)
    enc.dispatchThreads(MTLSize(width:512,height:512,depth:1),threadsPerThreadgroup:MTLSize(width:16,height:16,depth:1))
    enc.endEncoding()
    cmd.commit()
    cmd.waitUntilCompleted()
    precondition(cmd.status == .completed)
    FileHandle.standardOutput.write(Data(bytes:buf.contents(),count:buf.length))
}
