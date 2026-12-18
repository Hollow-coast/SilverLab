import Foundation
import CryptoKit

/// One explicit, stock-matched paper model. This is not a measured lab/scanner calibration.
struct EnduraPaperCube {
    let size:Int
    let inLo,inHi,outLo,outHi:SIMD3<Float>
    let rgba:[SIMD4<Float>] // Metal x-fastest: B, then G, then R; values are RGB.

    static func parse(_ raw:Data, size expected:Int)->Self? {
        // Only the two shipped, linearly addressed SLL1 v1 cube sizes are supported.
        guard [27,45].contains(expected), raw.count==72+6*expected*expected*expected else {return nil}
        return raw.withUnsafeBytes { b in
            func u32(_ pos:Int)->UInt32 { UInt32(littleEndian:b.loadUnaligned(fromByteOffset:pos,as:UInt32.self)) }
            func f(_ pos:Int)->Float { Float(bitPattern:u32(pos)) }
            func v(_ pos:Int)->SIMD3<Float> {SIMD3(f(pos),f(pos+4),f(pos+8))}
            guard u32(0)==0x314c4c53,u32(4)==1,u32(8)==1,u32(12)==expected else {return nil}
            let inLo=v(16),inHi=v(28),outLo=v(40),outHi=v(52)
            guard (0..<3).allSatisfy({ c in
                inLo[c].isFinite && inHi[c].isFinite && outLo[c].isFinite && outHi[c].isFinite &&
                inHi[c]-inLo[c]>1e-6 && (inHi[c]-inLo[c]).isFinite &&
                outHi[c]>outLo[c] && (outHi[c]-outLo[c]).isFinite
            }) else {return nil}
            let rgba=(0..<(expected*expected*expected)).map { i -> SIMD4<Float> in
                let at=72+6*i
                func word(_ c:Int)->Float {Float(UInt16(littleEndian:b.loadUnaligned(fromByteOffset:at+2*c,as:UInt16.self)))/65535}
                let x=outLo+SIMD3(word(0),word(1),word(2))*(outHi-outLo)
                return SIMD4(x.x,x.y,x.z,1)
            }
            guard rgba.allSatisfy({$0.x.isFinite && $0.y.isFinite && $0.z.isFinite}) else {return nil}
            return Self(size:expected,inLo:inLo,inHi:inHi,outLo:outLo,outHi:outHi,rgba:rgba)
        }
    }

    func sample(_ x:SIMD3<Float>)->SIMD3<Float> {
        let coord=((x-inLo)/(inHi-inLo))
        let f=(0..<3).map { c in min(1,max(0,coord[c]))*Float(size-1) }
        let lo=f.map(Int.init),hi=lo.map{min($0+1,size-1)}
        let r=f[0]-Float(lo[0]),g=f[1]-Float(lo[1]),b=f[2]-Float(lo[2])
        func at(_ r:Int,_ g:Int,_ b:Int)->SIMD3<Float> {
            let p=rgba[(r*size+g)*size+b]
            return SIMD3(p.x,p.y,p.z)
        }
        func m(_ x:SIMD3<Float>,_ y:SIMD3<Float>,_ f:Float)->SIMD3<Float> { x+(y-x)*f }
        let near=m(m(at(lo[0],lo[1],lo[2]),at(lo[0],lo[1],hi[2]),b),
                   m(at(lo[0],hi[1],lo[2]),at(lo[0],hi[1],hi[2]),b),g)
        let far=m(m(at(hi[0],lo[1],lo[2]),at(hi[0],lo[1],hi[2]),b),
                  m(at(hi[0],hi[1],lo[2]),at(hi[0],hi[1],hi[2]),b),g)
        return m(near,far,r)
    }
}

struct EnduraNegativeReference {
    let baseFog,dMax,midNet:SIMD3<Float>

    static func decode(_ raw:Data)->Self? {
        guard (20...65_536).contains(raw.count) else {return nil}
        return raw.withUnsafeBytes { b in
            func u32(_ i:Int)->UInt32 {UInt32(littleEndian:b.loadUnaligned(fromByteOffset:i,as:UInt32.self))}
            func f(_ i:Int)->Float {Float(bitPattern:u32(i))}
            // Verified stock-specific SLFP v1 CORE, identical to the packaged v2 CORE.
            guard u32(0)==0x50464c53,u32(4)==1,u32(8)==0,u32(12)==3 else {return nil}
            let n=Int(u32(16))
            guard (2...1024).contains(n),20+n*24<=raw.count else {return nil}
            var base=SIMD3<Float>(),top=SIMD3<Float>(),mid=SIMD3<Float>()
            for c in 0..<3 {
                let at=20+c*n*8
                let x=(0..<n).map {f(at+4*$0)}, y=(0..<n).map {f(at+4*(n+$0))}
                guard x.allSatisfy({$0.isFinite}),y.allSatisfy({$0.isFinite && (0...8).contains($0)}),
                      zip(x,x.dropFirst()).allSatisfy({$0.0<$0.1}),
                      let i=x.lastIndex(where:{$0<=0}),i+1<n,
                      let low=y.min(),let high=y.max(),high>low
                else {return nil}
                // The Android sampled curve uses harmonic-mean interior slopes and
                // Hermite evaluation in log10 relative exposure. H=.18 is x=0.
                func secant(_ k:Int)->Double {(Double(y[k+1])-Double(y[k]))/(Double(x[k+1])-Double(x[k]))}
                func tangent(_ k:Int)->Double {
                    guard k>0,k+1<n else {return 0}
                    let a=secant(k-1),d=secant(k)
                    return a*d>0 ? 2*a*d/(a+d):0
                }
                let h=Double(x[i+1])-Double(x[i]),t = -Double(x[i])/h
                let y0=Double(y[i]),y1=Double(y[i+1])
                let knot=(1+2*t)*(1-t)*(1-t)*y0+t*(1-t)*(1-t)*h*tangent(i)
                let next=t*t*(3-2*t)*y1+t*t*(t-1)*h*tangent(i+1)
                base[c]=low;top[c]=high;mid[c]=Float(knot+next)-low
            }
            return Self(baseFog:base,dMax:top,midNet:mid)
        }
    }
}

struct EnduraPaperModel {
    static let stockID="portra400"
    static let paperID="kodak_endura_premier"
    static let scannerID="kodak_endura_c1c2"
    static let c1File="kodak_endura_premier_c1.sllut"
    static let c2File="kodak_endura_premier_c2.sllut"
    static let c1Sha="fa1b2a35049a4fa1f7c5e69daaf1c977d2fa0374ab94391dcfc7b9a1325c5aac"
    static let c2Sha="316d8486267a04e82bc7fcb8f047e094ee180a39e0221067ef6c91c9cf9305e0"
    static let coreSha="ac08b265d4dd2d31124cf5dc51ec12a6e2fcf48d94b985d9c18aa5c809b6bf8b"
    static let slmSha="1dc065e767ad10515b9a6af310a483eba97b98abcf2e996e81cecdfc34138864"
    let c1,c2:EnduraPaperCube
    let densityScale,printerBias,floor,midLogH:SIMD3<Float>
    struct Result {let netD,c1LogH,paperLogH,c2Linear,linear:SIMD3<Float>}

    private struct Manifest:Decodable {
        let formatVersion:Int
        let license:String
        struct File:Decodable {let paperId,role,asset,sourceFile,sha256:String;let bytes,n,mode:Int}
        let files:[File]
    }
    static func hash(_ raw:Data)->String { SHA256.hash(data:raw).map{String(format:"%02x",$0)}.joined() }
    static func load(assets:URL)->Self? {
        func get(_ path:String,_ size:ClosedRange<Int>)->Data? {
            let url=assets.appendingPathComponent(path)
            guard let n=try? url.resourceValues(forKeys:[.fileSizeKey]).fileSize,size.contains(n),
                  let d=try? Data(contentsOf:url),d.count==n else {return nil}
            return d
        }
        guard let man=get("paperluts/manifest.json",1...65536),
              let a=get("paperluts/"+c1File,118170...118170),
              let b=get("paperluts/"+c2File,546822...546822),
              let p=get("filmprofiles/portra400.slfp",20...65536),
              let slm=get("filmprofiles/metal/kodak_portra_400.slm1",6220...6220)
        else {return nil}
        return validated(manifest:man,c1:a,c2:b,core:p,slm:slm)
    }
    static func validated(manifest:Data,c1 a:Data,c2 b:Data,core:Data,slm:Data)->Self? {
        guard (1...65536).contains(manifest.count),a.count==118170,b.count==546822,
              (20...65536).contains(core.count),slm.count==6220,
              let m=try? JSONDecoder().decode(Manifest.self,from:manifest),m.formatVersion==1,m.license=="CC BY-SA 4.0"
        else {return nil}
        func row(_ role:String,_ asset:String,_ source:String,_ expected:String,_ bytes:Int,_ size:Int)->Bool {
            let rows=m.files.filter{$0.asset==asset || ($0.paperId==paperID && $0.role==role)}
            guard rows.count==1,let f=rows.first else {return false}
            return f.role==role && f.asset==asset && f.paperId==paperID && f.sourceFile==source &&
                f.sha256==expected && f.bytes==bytes && f.n==size && f.mode==1
        }
        guard row("c1",c1File,"C1_kodak_portra_400__kodak_endura_premier.sflut",c1Sha,118170,27),
              row("c2",c2File,"C2_kodak_endura_premier.sflut",c2Sha,546822,45),
              hash(a)==c1Sha,hash(b)==c2Sha,hash(core)==coreSha,hash(slm)==slmSha,
              let c1=EnduraPaperCube.parse(a,size:27),let c2=EnduraPaperCube.parse(b,size:45),
              let ref=EnduraNegativeReference.decode(core) else {return nil}
        func component(_ f:(Int)->Float)->SIMD3<Float> {SIMD3(f(0),f(1),f(2))}
        let scale=ref.dMax-ref.baseFog
        let mid=component{min(c1.inHi[$0],max(0,ref.midNet[$0]))}
        let raw=c1.sample(mid)
        let floor=component{min(0.08,max(0,c2.outLo[$0]*0.78))}
        let target=0.18*(1-floor)+floor
        var midLogH=SIMD3<Float>(repeating:0)
        for _ in 0..<5 {
            for c in 0..<3 {
                var lo=c2.inLo[c], hi=c2.inHi[c]
                for _ in 0..<24 {
                    let v=0.5*(lo+hi)
                    var row=midLogH;row[c]=v
                    if c2.sample(row)[c]>target[c] {lo=v} else {hi=v}
                }
                midLogH[c]=0.5*(lo+hi)
            }
        }
        return Self(c1:c1,c2:c2,densityScale:scale,printerBias:midLogH-raw,floor:floor,midLogH:midLogH)
    }

    func evaluate(_ normalizedDensity:SIMD3<Float>,contrast:Float)->Result {
        func clamp(_ x:SIMD3<Float>)->SIMD3<Float> {SIMD3(min(1,max(0,x.x)),min(1,max(0,x.y)),min(1,max(0,x.z)))}
        let net=clamp(normalizedDensity)*densityScale
        let raw=c1.sample(net)
        let logH=midLogH+contrast*(raw+printerBias-midLogH)
        let c2RGB=c2.sample(logH)
        let linear=clamp((c2RGB-floor)/(1-floor))
        return Result(netD:net,c1LogH:raw,paperLogH:logH,c2Linear:c2RGB,linear:linear)
    }
}

#if canImport(Metal)
import Metal

struct EnduraPaperGPUParams {
    let c1Lo,c1Hi,c2Lo,c2Hi:SIMD3<Float>
    let densityScale,printerBias,floor,midLogH:SIMD3<Float>
    static var abiMatches:Bool {
        MemoryLayout<Self>.offset(of: \Self.densityScale)==64 &&
        MemoryLayout<Self>.offset(of: \Self.midLogH)==112 &&
        MemoryLayout<Self>.stride==128
    }
    init(_ m:EnduraPaperModel) {
        c1Lo=m.c1.inLo;c1Hi=m.c1.inHi;c2Lo=m.c2.inLo;c2Hi=m.c2.inHi
        densityScale=m.densityScale;printerBias=m.printerBias;floor=m.floor;midLogH=m.midLogH
    }
}

struct EnduraPaperTextures {
    let c1,c2:MTLTexture
    let params:EnduraPaperGPUParams

    init?(model:EnduraPaperModel,device:MTLDevice) {
        guard EnduraPaperGPUParams.abiMatches else {return nil}
        func texture(_ cube:EnduraPaperCube)->MTLTexture? {
            let n=cube.size,d=MTLTextureDescriptor()
            d.textureType = .type3D;d.pixelFormat = .rgba32Float
            d.width=n;d.height=n;d.depth=n;d.storageMode = .shared;d.usage = [.shaderRead]
            guard let t=device.makeTexture(descriptor:d) else {return nil}
            cube.rgba.withUnsafeBytes { b in
                t.replace(region:MTLRegionMake3D(0,0,0,n,n,n),mipmapLevel:0,slice:0,withBytes:b.baseAddress!,
                          bytesPerRow:n*16,bytesPerImage:n*n*16)
            }
            return t
        }
        guard let a=texture(model.c1),let b=texture(model.c2) else {return nil}
        c1=a;c2=b;params=EnduraPaperGPUParams(model)
    }
}
#endif
