import Foundation
import CryptoKit
import Metal

let args=CommandLine.arguments
struct Expected:Decodable {let original_sha:String;let phase_sha,bits:[String]}
let fixtures=URL(fileURLWithPath:args[1],isDirectory:true)
let expected=try JSONDecoder().decode([String:Expected].self,from:Data(contentsOf:URL(fileURLWithPath:args[2])))
precondition(expected.count==6)
func hex<T:Sequence>(_ b:T)->String where T.Element==UInt8 {b.map{String(format:"%02x",$0)}.joined()}
for (name,e) in expected {
    let data=try Data(contentsOf:fixtures.appendingPathComponent(name))
    let digest=Array(SHA256.hash(data:data))
    precondition(hex(digest)==e.original_sha)
    let prefix=Array("silverlab-rms48-phase-v1\u{0}".utf8)+digest
    for i in 0..<32 { precondition(hex(SHA256.hash(data:Data(prefix+[UInt8(i)])))==e.phase_sha[i]) }
    let actual=Rms48Phases.fromOriginalContainer(data)!.words
    precondition(actual.count==32 && zip(actual,e.bits).allSatisfy{$0.0.bitPattern==UInt32($0.1,radix:16)})
}
precondition(expected["rms48-A.dng"]!.bits==expected["rms48-A-renamed.dng"]!.bits)
precondition(expected["rms48-A.dng"]!.bits != expected["rms48-B.dng"]!.bits)
precondition(Rms48Phases.fromOriginalContainer(Data())==nil && Rms48Phases.fromDigest(Data(repeating:0,count:31))==nil)
print("PASS Swift original container/phase SHA, 6 synthetic DNG inputs / 5 identities / all Float32 bits")

struct Oracle:Decodable {
    struct P:Decodable {let seed:Int;let xy,footprint:[Float];let field:Double}
    let seeds:[[String]]
    let records:[P]
}
let oracle=try JSONDecoder().decode(Oracle.self,from:Data(contentsOf:URL(fileURLWithPath:args[3])))
let inputs=oracle.records.map {SIMD4($0.xy[0],$0.xy[1],$0.footprint[0],$0.footprint[1])}
let labels=oracle.records.map{UInt32($0.seed)}
let phases=oracle.seeds.flatMap {$0.map{Float(bitPattern:UInt32($0,radix:16)!)}}
guard let gpu=MTLCreateSystemDefaultDevice(),let q=gpu.makeCommandQueue() else {fatalError("Apple Metal")}
let prod=try String(contentsOfFile:"ios/SilverLab/Engine/FilmEmulsion.metal",encoding:.utf8)
let probe="""
kernel void phaseFieldProbe(device const float4* input [[buffer(0)]],
 constant float4 *phases [[buffer(1)]], device const uint* seed [[buffer(2)]],
 device float* out [[buffer(3)]],uint i [[thread_position_in_grid]]) {
    float4 params=input[i];
    out[i]=rms48SeededField(params.xy,params.zw,phases+8*seed[i]);
}
"""
let lib=try gpu.makeLibrary(source:prod+probe,options:nil)
let state=try gpu.makeComputePipelineState(function:lib.makeFunction(name:"phaseFieldProbe")!)
func buffer<T>(_ input:[T])->MTLBuffer {
    input.withUnsafeBytes{gpu.makeBuffer(bytes:$0.baseAddress!,length:$0.count,options:.storageModeShared)!}
}
let src=buffer(inputs),bank=buffer(phases),index=buffer(labels)
let result=gpu.makeBuffer(length:inputs.count*4,options:.storageModeShared)!
let command=q.makeCommandBuffer()!,enc=command.makeComputeCommandEncoder()!
enc.setComputePipelineState(state)
enc.setBuffer(src,offset:0,index:0);enc.setBuffer(bank,offset:0,index:1);enc.setBuffer(index,offset:0,index:2);enc.setBuffer(result,offset:0,index:3)
enc.dispatchThreads(MTLSize(width:inputs.count,height:1,depth:1),threadsPerThreadgroup:MTLSize(width:64,height:1,depth:1))
enc.endEncoding();command.commit();command.waitUntilCompleted()
precondition(command.status == .completed)
let out=result.contents().bindMemory(to:Float.self,capacity:inputs.count)
var maxFull=0.0,maxNear=0.0,sum=0.0
for (i,p) in oracle.records.enumerated() {
    precondition(out[i].isFinite)
    let error=abs(Double(out[i])-p.field)
    maxFull=max(maxFull,error);sum+=error*error
    if max(abs(p.xy[0]),abs(p.xy[1]))<=1000 {maxNear=max(maxNear,error)}
}
let rms=sqrt(sum/Double(inputs.count))
print("Metal RMS48 field samples",inputs.count,"max full",maxFull,"RMSE",rms,"max ≤1mm",maxNear)
precondition(maxFull<=0.020 && rms<=0.003 && maxNear<=0.001,"predefined RMS48 FP32 tolerance")
