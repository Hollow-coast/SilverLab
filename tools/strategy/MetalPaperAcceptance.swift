import Foundation
import Metal

let pair:SampledPrintPair = CommandLine.arguments.count>3 && CommandLine.arguments[3]=="2383" ? .projection2383 : .endura
// Predeclared before testing; do not loosen either pair's established budget.
let cpuGate=pair == .projection2383 ? 2e-6 : 1e-5
let metalGate=pair == .projection2383 ? 3e-6 : 3e-5
let srgbGate=1e-5

struct Oracle:Decodable {
    struct Row:Decodable {
        let normalized_density,net_D,raw_C1,paper_logH,C2_linear_before_floor,linear,srgb:[Double]
        let contrast:Double
        var stages:[[Double]] {[net_D,raw_C1,paper_logH,C2_linear_before_floor,linear]}
    }
    struct Point:Decodable {let role:String;let input,output:[Double]}
    let scale,printer_bias,floor,printer_mid_logH:[Double]
    let records:[Row]
    let direct:[Point]
}
func vector(_ a:[Double])->SIMD3<Float> { SIMD3(Float(a[0]),Float(a[1]),Float(a[2])) }
func f4(_ a:SIMD3<Float>,_ v:Float=0)->SIMD4<Float> { SIMD4(a.x,a.y,a.z,v) }
func error(_ a:SIMD3<Float>,_ b:[Double])->Double {
    return (0..<3).map { a[$0].isFinite ? abs(Double(a[$0])-b[$0]):.infinity }.max()!
}
let asset=URL(fileURLWithPath:CommandLine.arguments[1],isDirectory:true)
let oracle=try JSONDecoder().decode(Oracle.self,from:Data(contentsOf:URL(fileURLWithPath:CommandLine.arguments[2])))
guard let model=EnduraPaperModel.load(assets:asset,pair:pair),
      let d=MTLCreateSystemDefaultDevice(),let q=d.makeCommandQueue(),
      let tex=EnduraPaperTextures(model:model,device:d) else {fatalError("Endura inputs or Apple Metal unavailable")}
precondition(oracle.records.count>=190 && oracle.direct.count>=100)
let paramError=max(error(model.densityScale,oracle.scale),error(model.floor,oracle.floor),
                   error(model.printerBias,oracle.printer_bias),error(model.midLogH,oracle.printer_mid_logH))
precondition(paramError<=cpuGate,"mid-grey / base+fog calibration parameters disagree")
let helper="""
kernel void enduraCheck(device const float4 *inputs [[buffer(0)]], device float4 *outputs [[buffer(1)]],
 constant EnduraPaperParams& p [[buffer(2)]], texture3d<float,access::read> a [[texture(0)]],
 texture3d<float,access::read> b [[texture(1)]],uint i [[thread_position_in_grid]]) {
    float4 x=inputs[i]; uint k=i*6;
    if (x.w<0) {
        outputs[k]=float4(x.w == -1.0f ? enduraTrilinear(a,x.xyz,p.c1Lo,p.c1Hi):enduraTrilinear(b,x.xyz,p.c2Lo,p.c2Hi),1);
        return;
    }
    EnduraPaperStages y=enduraPaper(x.xyz,x.w,a,b,p);
    outputs[k]=float4(y.netD,0); outputs[k+1]=float4(y.rawLogH,0); outputs[k+2]=float4(y.paperLogH,0);
    outputs[k+3]=float4(y.rawReflection,0); outputs[k+4]=float4(y.linearReflection,0);
    outputs[k+5]=float4(linearToSrgb(y.linearReflection),0);
}
"""
let source=try String(contentsOfFile:"ios/SilverLab/Engine/FilmEmulsion.metal",encoding:.utf8)
let lib=try d.makeLibrary(source:source+helper,options:nil)
let pipe=try d.makeComputePipelineState(function:lib.makeFunction(name:"enduraCheck")!)
let input=oracle.records.map {f4(vector($0.normalized_density),Float($0.contrast))}
         + oracle.direct.map {f4(vector($0.input),$0.role=="c1" ? -1 : -2)}
let src=input.withUnsafeBytes {(b:UnsafeRawBufferPointer) in d.makeBuffer(bytes:b.baseAddress!,length:b.count,options:.storageModeShared)!}
let dst=d.makeBuffer(length:input.count*6*16,options:.storageModeShared)!
let command=q.makeCommandBuffer()!, encoder=command.makeComputeCommandEncoder()!
var params=tex.params
encoder.setComputePipelineState(pipe);encoder.setBuffer(src,offset:0,index:0);encoder.setBuffer(dst,offset:0,index:1)
encoder.setBytes(&params,length:128,index:2);encoder.setTexture(tex.c1,index:0);encoder.setTexture(tex.c2,index:1)
encoder.dispatchThreads(MTLSize(width:input.count,height:1,depth:1),threadsPerThreadgroup:MTLSize(width:32,height:1,depth:1))
encoder.endEncoding();command.commit();command.waitUntilCompleted()
precondition(command.status == .completed,"Endura compute dispatch failed")
let outputs=dst.contents().bindMemory(to:SIMD4<Float>.self,capacity:input.count*6)
func gpu(_ i:Int,_ j:Int)->SIMD3<Float> { let v=outputs[6*i+j];return SIMD3(v.x,v.y,v.z) }
var swiftError=Array(repeating:0.0,count:5),metalError=swiftError
var maxNeutral=0.0,maxSrgb=0.0
for (i,x) in oracle.records.enumerated() {
    let v=model.evaluate(vector(x.normalized_density),contrast:Float(x.contrast))
    let sv=[v.netD,v.c1LogH,v.paperLogH,v.c2Linear,v.linear]
    for j in 0..<5 {
        swiftError[j]=max(swiftError[j],error(sv[j],x.stages[j]))
        metalError[j]=max(metalError[j],error(gpu(i,j),x.stages[j]))
    }
    maxSrgb=max(maxSrgb,error(gpu(i,5),x.srgb))
    if i<5 {maxNeutral=max(maxNeutral,error(gpu(i,4),[0.18,0.18,0.18]))}
}
precondition(swiftError.allSatisfy{$0<=cpuGate} && metalError.allSatisfy{$0<=metalGate})
precondition(maxNeutral<=metalGate,"H=.18 model timing anchor varies with contrast")
if pair == .projection2383 {precondition(maxSrgb<=srgbGate,"once-only sRGB encoding differs from independent expected") }
var directSwift=0.0,directMetal=0.0
for (n,pt) in oracle.direct.enumerated() {
    let table=pt.role=="c1" ? model.c1:model.c2
    directSwift=max(directSwift,error(table.sample(vector(pt.input)),pt.output))
    directMetal=max(directMetal,error(gpu(oracle.records.count+n,0),pt.output))
}
precondition(directSwift<=cpuGate && directMetal<=metalGate)
let manifest=try Data(contentsOf:asset.appendingPathComponent("paperluts/manifest.json"))
typealias Pack=(c1:Data,c2:Data,core:Data,slm:Data)
func pack(_ pair:SampledPrintPair)throws->Pack {
    func data(_ path:String)throws->Data {try Data(contentsOf:asset.appendingPathComponent(path))}
    let s=pair.source
    return try (data("paperluts/"+s.c1File),data("paperluts/"+s.c2File),data(s.corePath),data(s.slmPath))
}
let own=try pack(pair)
let (c1,c2,ref,slm)=own
func accepted(_ man:Data,_ a:Data,_ b:Data,_ p:Data,_ s:Data)->Bool {
    EnduraPaperModel.validated(manifest:man,c1:a,c2:b,core:p,slm:s,pair:pair) != nil
}
var badC1=c1;badC1[77] ^= 1
var badRef=ref;badRef[24] ^= 1
var badSlm=slm;badSlm[40] ^= 1
let text=String(decoding:manifest,as:UTF8.self)
let swapped=Data(text.replacingOccurrences(of:pair.source.sourceC1,
                                            with:"C1_wrong_negative__"+pair.source.paperID+".sflut").utf8)
let badRole=Data(text.replacingOccurrences(of:"\"role\": \"c1\"",with:"\"role\": \"c7\"").utf8)
var wrongMode=c1;wrongMode[8]=0
var nanRange=c1;nanRange[16]=0;nanRange[17]=0;nanRange[18]=192;nanRange[19]=127
precondition(accepted(manifest,c1,c2,ref,slm))
precondition(!accepted(manifest,badC1,c2,ref,slm) && !accepted(manifest,c1,Data(c2.dropLast()),ref,slm))
precondition(!accepted(swapped,c1,c2,ref,slm) && !accepted(badRole,c1,c2,ref,slm))
precondition(!accepted(manifest,c1,c2,badRef,slm) && !accepted(manifest,c1,c2,ref,badSlm))
precondition(EnduraPaperCube.parse(wrongMode,size:27)==nil && EnduraPaperCube.parse(nanRange,size:27)==nil)
if pair == .projection2383 {
    let endura=try pack(.endura)
    func okEndura(_ m:Data)->Bool {
        EnduraPaperModel.validated(manifest:m,c1:endura.c1,c2:endura.c2,core:endura.core,slm:endura.slm) != nil
    }
    let root=try JSONSerialization.jsonObject(with:manifest) as! [String:Any]
    let rows=root["files"] as! [[String:Any]]
    func edit(_ revised:[[String:Any]])throws->Data {
        var r=root;r["files"]=revised
        return try JSONSerialization.data(withJSONObject:r)
    }
    let onlyEndura=try edit(rows.filter{($0["paperId"] as? String) != "kodak_2383"})
    let only2383=try edit(rows.filter{($0["paperId"] as? String) != "kodak_endura_premier"})
    let duplicate=try edit(rows+[rows.first{($0["asset"] as? String)==pair.source.c1File}!])
    let malformed=try edit(rows.map{ row in
        var r=row
        if (r["asset"] as? String)==pair.source.c2File {r["bytes"]="not a number"}
        return r
    })
    precondition(okEndura(onlyEndura) && !accepted(onlyEndura,c1,c2,ref,slm))
    precondition(!okEndura(only2383) && accepted(only2383,c1,c2,ref,slm))
    precondition(okEndura(duplicate) && !accepted(duplicate,c1,c2,ref,slm))
    precondition(okEndura(malformed) && !accepted(malformed,c1,c2,ref,slm))
    precondition(!accepted(manifest,endura.c1,c2,ref,slm))
    precondition(!accepted(manifest,c1,c2,endura.core,endura.slm))
    print("PASS two-way row isolation, malformed other entry, duplicate, wrong negative/texture")
}
let pairName=pair == .endura ? "Endura" : "Vision3 500T → 2383"
print(pairName,oracle.records.count,"pipeline cases +",oracle.direct.count,"asymmetric/node/clamped cube points")
print("Order [net D, C1 log exposure, timed log exposure, C2 linear, corrected linear RGB]")
print("Swift max errors",swiftError,"Metal max errors",metalError)
print("Direct Swift/Metal errors",directSwift,directMetal,"reference parameters max",paramError,"neutral max",maxNeutral,"sRGB max",maxSrgb)
print("PASS",pairName,"C1+C2 /",d.name,"; 8 base denial controls, existing licensed cubes only, no phone measurement.")
