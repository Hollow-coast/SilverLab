import Metal
import Foundation

// Run via check_metal.sh. Exercises the shipped iOS shader + SLFP2 decoder, on the host's
// Apple GPU. Does NOT establish iPhone/Android cross-device parity or measured film spectra.
func demand(_ v:@autoclosure ()->Bool,_ message:String) {
    if !v() { FileHandle.standardError.write(Data(("FAIL: "+message+"\n").utf8)); exit(1) }
}
guard let dev=MTLCreateSystemDefaultDevice(), let queue=dev.makeCommandQueue() else { fatalError("Metal host required") }
let shipped=try String(contentsOfFile:"ios/SilverLab/Engine/FilmEmulsion.metal",encoding:.utf8)
let probe="""
kernel void measure(device float* out [[buffer(0)]],constant float4& p [[buffer(1)]],uint2 xy [[thread_position_in_grid]]) {
 float2 step=float2(p.x);
 float2 pos=(float2(xy)+0.5)*step+float2(p.z,p.w);
 out[xy.y*512+xy.x]=rms48Residual(0.5,0.5,p.y,pos,step);
}
kernel void opticalProbe(texture2d<float,access::sample> src [[texture(0)]],texture2d<float,access::write> dst [[texture(1)]],constant float4& p [[buffer(0)]],uint2 xy [[thread_position_in_grid]]) {
 float2 size=float2(src.get_width(),src.get_height());
 float2 uv=(float2(xy)+0.5)/size;
 dst.write(float4(slOpticalTransfer(src,uv,1.0/(size*p.x),float3(1,.6,.35),p.y),1),xy);
}
"""
let lib=try dev.makeLibrary(source:shipped+probe,options:nil)
let measure=try dev.makeComputePipelineState(function:lib.makeFunction(name:"measure")!)
let full=try dev.makeComputePipelineState(function:lib.makeFunction(name:"emulsionKernel")!)
let side=512
let buf=dev.makeBuffer(length:side*side*4,options:.storageModeShared)!
func dispatch(_ p:MTLComputePipelineState,_ n:Int,_ f:(MTLComputeCommandEncoder)->Void) {
    let cmd=queue.makeCommandBuffer()!, e=cmd.makeComputeCommandEncoder()!
    e.setComputePipelineState(p);f(e)
    e.dispatchThreads(MTLSize(width:n,height:n,depth:1),threadsPerThreadgroup:MTLSize(width:8,height:8,depth:1))
    e.endEncoding();cmd.commit();cmd.waitUntilCompleted()
    demand(cmd.status == .completed,"Metal command: "+(cmd.error?.localizedDescription ?? "unknown"))
}
func field(_ pitch:Float,_ sigma:Float,_ x:Float=0,_ y:Float=0)->[Float] {
    var p=SIMD4(pitch,sigma,x,y)
    dispatch(measure,side) { e in e.setBuffer(buf,offset:0,index:0); e.setBytes(&p,length:16,index:1) }
    return Array(UnsafeBufferPointer(start:buf.contents().bindMemory(to:Float.self,capacity:side*side),count:side*side))
}
func stats(_ a:[Double])->(mean:Double,sd:Double) {
    let m=a.reduce(0,+)/Double(a.count)
    return (m,sqrt(a.reduce(0){ $0+($1-m)*($1-m) }/Double(a.count)))
}
let ids=["portra400":"kodak_portra_400","ektar100":"kodak_ektar_100","vision500t":"kodak_vision3_500t",
         "hp5plus400":"ilford_hp5_400","velvia50":"fuji_velvia_50","tmax100":"kodak_tmax_100"]
let pieces="app/src/main/assets/filmprofiles"
func document(_ id:String)throws->Data {try Data(contentsOf:URL(fileURLWithPath:pieces+"/v2/"+id+".slfp2"))}
let target=try document("tmax100")
var corrupt=target;corrupt[35] ^= 4
demand(ReferenceEntry.decode(corrupt,id:"tmax100")==nil,"corrupt SHA")
demand(ReferenceEntry.decode(Data(target.dropLast(5)),id:"tmax100")==nil,"short file")
demand(ReferenceEntry.decode(target,id:"portra400")==nil,"wrong id")
let desc=MTLTextureDescriptor.texture2DDescriptor(pixelFormat:.rgba32Float,width:192,height:192,mipmapped:false)
desc.storageMode = .shared; desc.usage=[.shaderRead,.shaderWrite]
let src=dev.makeTexture(descriptor:desc)!, dst=dev.makeTexture(descriptor:desc)!
let region=MTLRegionMake2D(0,0,192,192)
let optics=try dev.makeComputePipelineState(function:lib.makeFunction(name:"opticalProbe")!)
func transfer(_ rgb:[Float], _ pitch:Float, _ strength:Float)->[Float] {
    rgb.withUnsafeBytes { src.replace(region:region,mipmapLevel:0,withBytes:$0.baseAddress!,bytesPerRow:192*16) }
    var p=SIMD4<Float>(pitch,strength,0,0)
    dispatch(optics,192){ e in e.setTexture(src,index:0);e.setTexture(dst,index:1);e.setBytes(&p,length:16,index:0) }
    var result=rgb
    dst.getBytes(&result,bytesPerRow:192*16,from:region,mipmapLevel:0)
    demand(result.allSatisfy{ $0.isFinite && $0>=0 && $0<=1.00001 },"bounded optical operator")
    return result
}
let flat=[Float](repeating:0.37,count:192*192*4)
for pitch:Float in [3,7] {
    let filt=transfer(flat,pitch,1)
    let err=stride(from:0,to:filt.count,by:4).map{abs(filt[$0]-0.37)}.max()!
    demand(err<0.00001,"uniform field changed")
    for pos in [(96,96),(0,0),(191,60)] {
        let center=(pos.1*192+pos.0)*4
        var impulse=[Float](repeating:0,count:192*192*4)
        for c in 0..<3 {impulse[center+c]=1}
        let result=transfer(impulse,pitch,1), zero=transfer(impulse,pitch,0)
        let energy=(0..<3).map{ c in stride(from:c,to:result.count,by:4).reduce(0.0){ $0+Double(result[$1]) } }
        let ident=(0..<3).map{ c in stride(from:c,to:result.count,by:4).map{abs(zero[$0]-impulse[$0])}.max()! }.max()!
        demand(energy.allSatisfy{abs($0-1)<0.001} && ident<0.0001,"normalized impulse/identity")
        demand(result[center]<result[center+2] && result[center+2]<1,"positive coloured halo")
        if pos.0==96 {
            let com=(0..<192*192).reduce(0.0){$0+Double(result[$1*4])*Double($1%192)}/energy[0]
            demand(abs(com-96)<0.001,"shifted optical centroid")
        }
        print("PSF center/edge",pos,"pitch µm",pitch,"RGB energy",energy,"flat/identity max",err,ident)
    }
}
func render(_ name:String,_ pbytes:Data,_ h:Float,_ rms:Float,_ grain:Float,_ optical:Bool=false,_ pattern:Bool=false)->[Float] {
    var rgb=[Float](repeating:h,count:192*192*4)
    if pattern {for y in 0..<192 {for x in 0..<192 {for c in 0..<3 {
        rgb[(y*192+x)*4+c]=(x<97 && y>32) ? h:0.012
    }}}}
    src.replace(region:region,mipmapLevel:0,withBytes:&rgb,bytesPerRow:192*16)
    let tab=pbytes.withUnsafeBytes { dev.makeBuffer(bytes:$0.baseAddress!,length:pbytes.count,options:.storageModeShared)! }
    var p=[Float](repeating:0,count:64)
    p[2]=grain;p[7]=0.28;p[8]=0.12;p[9]=1;p[10]=0.28;p[19]=1
    let mono=name=="tmax100" || name=="hp5plus400"
    p[20]=Float(bitPattern:mono ? 1:0);p[21]=Float(bitPattern:name=="velvia50" ? 1:0)
    p[22]=Float(bitPattern:1);p[24]=Float(bitPattern:4);p[25]=rms
    p[3]=pattern ? 1:0;p[11]=0.55;p[12]=0.66;p[40]=1;p[41]=0.6;p[42]=0.35
    p[26]=Float(bitPattern:optical ? 1:0);p[28]=0.6;p[29]=0.6;p[30]=0.6
    p[56]=0.31;p[57]=0.41;p[58]=0.02;p[59]=0.02
    p[60]=24000;p[61]=24000 // synthetic square original frame, not the working texture dimensions
    if pattern {p[56]=0;p[57]=0;p[58]=1;p[59]=1}
    dispatch(full,192) { e in e.setTexture(src,index:0);e.setTexture(dst,index:1);e.setBuffer(tab,offset:0,index:1);e.setBytes(&p,length:p.count*4,index:0) }
    dst.getBytes(&rgb,bytesPerRow:192*16,from:region,mipmapLevel:0)
    demand(rgb.allSatisfy{ $0.isFinite && $0>=0 && $0<=1 },"finite full render")
    if mono { demand(stride(from:0,to:rgb.count,by:4).allSatisfy{rgb[$0]==rgb[$0+1] && rgb[$0]==rgb[$0+2]},"mono neutral") }
    return rgb
}
print("GPU:",dev.name)

// The shipped complete shader sees the same output crop/pixel-box with different
// *input* working textures. Uniform input removes resampling of image content.
let staticTable=try Data(contentsOf:URL(fileURLWithPath:pieces+"/metal/kodak_tmax_100.slm1"))
let staticBuffer=staticTable.withUnsafeBytes {
    dev.makeBuffer(bytes:$0.baseAddress!,length:staticTable.count,options:.storageModeShared)!
}
func renderGeometry(_ w:Int,_ h:Int,_ extent:SIMD2<Float>,_ enabled:Bool)->[Float] {
    let backing=MTLTextureDescriptor.texture2DDescriptor(pixelFormat:.rgba32Float,width:w,height:h,mipmapped:false)
    backing.storageMode = .shared; backing.usage=[.shaderRead]
    let supplied=dev.makeTexture(descriptor:backing)!
    let neutral=[Float](repeating:0.18,count:w*h*4)
    neutral.withUnsafeBytes { supplied.replace(region:MTLRegionMake2D(0,0,w,h),mipmapLevel:0,
                                              withBytes:$0.baseAddress!,bytesPerRow:w*16) }
    var p=[Float](repeating:0,count:64)
    p[2]=enabled ? 1 : 0; p[7]=0.28;p[8]=0.12;p[9]=1;p[10]=0.28;p[19]=1
    p[20]=Float(bitPattern:1);p[22]=Float(bitPattern:1);p[24]=Float(bitPattern:4);p[25]=0.008
    p[56]=0.36;p[57]=0.42;p[58]=0.12;p[59]=0.12
    p[60]=extent.x;p[61]=extent.y
    dispatch(full,192) { e in
        e.setTexture(supplied,index:0);e.setTexture(dst,index:1)
        e.setBuffer(staticBuffer,offset:0,index:1);e.setBytes(&p,length:p.count*4,index:0)
    }
    var rgb=[Float](repeating:0,count:192*192*4)
    dst.getBytes(&rgb,bytesPerRow:192*16,from:region,mipmapLevel:0)
    return stride(from:1,to:rgb.count,by:4).map { rgb[$0] }
}
for orientation:UInt32 in [1,3,6,8] {
    let original=Rms48Geometry(width:1802,height:1198,orientation:orientation)!
    let flip=orientation==6 || orientation==8
    let wh=flip ? (510,768,1198,1802):(768,510,1802,1198)
    for gate:Float in [18_000,24_000,56_000,102_000] {
        let expectedLong=Double(gate)*1802.0/1198.0
        let geometry=original.extentUm(shortSideUm:gate)
        demand(abs(Double(geometry[flip ? 1 : 0])-expectedLong)<0.02,"RMS48 original oriented gate")
        demand(abs(geometry[flip ? 0 : 1]-gate)<0.01,"RMS48 short gate")
    }
    if orientation==3 || orientation==8 {continue} // Same sizes; actual rotations also verified by the native app.
    let extent=original.extentUm(shortSideUm:24_000)
    let smallOn=renderGeometry(wh.0,wh.1,extent,true)
    let smallOff=renderGeometry(wh.0,wh.1,extent,false)
    let bigOn=renderGeometry(wh.2,wh.3,extent,true)
    let bigOff=renderGeometry(wh.2,wh.3,extent,false)
    let wrongExtent=Rms48Geometry(width:CGFloat(wh.0),height:CGFloat(wh.1))!.extentUm(shortSideUm:24_000)
    let wrong=renderGeometry(wh.0,wh.1,wrongExtent,true)
    let d1=zip(smallOn,smallOff).map { $0-$1 }
    let d2=zip(bigOn,bigOff).map { $0-$1 }
    let maxDelta=zip(d1,d2).map{abs($0-$1)}.max()!
    let oldError=zip(wrong,smallOn).map{abs($0-$1)}.max()!
    let signal=stats(d1.map(Double.init)).sd
    demand(maxDelta<=0.000003 && signal>0.0005 && oldError>0.001,
           "RMS48 resolution, effect and old phase positive control")
    print("RMS48 actual full Metal; source EXIF",orientation,"working",wh,"common output 192x192 and crop",
          "grain-on minus off SD",signal,"max resize delta",maxDelta,"old grid max delta",oldError)
}
for id in ids.keys.sorted() {
    guard let entry=ReferenceEntry.decode(try document(id),id:id) else { fatalError("missing "+id) }
    let bytes=try Data(contentsOf:URL(fileURLWithPath:pieces+"/metal/"+ids[id]!+".slm1"))
    let opA=render(id,bytes,0.6,0,0,false,true), opB=render(id,bytes,0.6,0,0,true,true)
    demand(zip(opA,opB).contains{abs($0-$1)>0.00001},"full optical setting not wired: "+id)
    if id=="portra400" { demand(entry.mtfChannels.first?.label=="R" && entry.mtfChannels.first?.mtf50 != nil && entry.mtfRange=="3–60","RGB band and red MTF50") }
    var effects=[Double]()
    for h:Float in [0.09,0.18,0.72] {
        let base=render(id,bytes,h,0,0)
        let candidate=render(id,bytes,h,entry.rms48 ?? 0,1)
        let delta=stride(from:0,to:base.count,by:4).map { Double(candidate[$0+1]-base[$0+1]) }
        effects.append(stats(delta).sd)
        if entry.rms48 != nil {
            demand(stats(delta).sd>0.00005,"full effect absent "+id)
            demand(abs(stats(delta).mean)<0.002,"full mean shift "+id)
            demand(candidate==render(id,bytes,h,entry.rms48 ?? 0,1),"repeatability")
        }
    }
    print(id,entry.mtfSummary ?? "no manufacturer MTFR", "green encoded SD at H=.09/.18/.72",effects)
    if let sigma=entry.rms48 {
        // Independent numerical disk integration: 2 µm fine pixels inside a 48 µm
        // circular footprint. No Bessel function or generator normalizer in the oracle.
        let fine=field(2,sigma,700,400), coarse=field(4,sigma,700,400)
        let offsets=(-12...12).flatMap { y in (-12...12).compactMap { x in x*x+y*y<=144 ? (x,y):nil } }
        var apertures=[Double](), maxErr:Float=0
        for y in stride(from:12,to:side-12,by:5) {
            for x in stride(from:12,to:side-12,by:5) {
                apertures.append(offsets.reduce(0.0){ $0+Double(fine[(y+$1.1)*side+x+$1.0]) }/Double(offsets.count))
            }
        }
        for y in 0..<256 {for x in 0..<256 {
            let at=y*2*side+x*2
            let avg=(fine[at]+fine[at+1]+fine[at+side]+fine[at+side+1])*0.25
            maxErr=max(maxErr,abs(coarse[y*side+x]-avg))
        }}
        let a=stats(apertures)
        demand(abs(a.sd/Double(sigma)-1)<0.10 && abs(a.mean)<Double(sigma)*0.07,"48 µm disk SD "+id)
        demand(maxErr<0.00003,"box-footprint consistency")
        let crop=field(2,sigma,700+128*2,400+64*2)
        var cropErr:Float=0
        for y in 0..<128 {for x in 0..<128 {cropErr=max(cropErr,abs(crop[y*side+x]-fine[(y+64)*side+x+128]))}}
        demand(cropErr<0.00001,"anchored crop")
        print("48 µm disk: target",sigma,"observed",a.sd,"mean",a.mean,"2×2 max",maxErr,"crop max",cropErr)
    }
}
print("PASS: six packaged references, 18 full Metal renders with controls, disk RMS/crop/pixel integration; host, not iPhone.")

