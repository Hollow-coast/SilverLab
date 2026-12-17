import Foundation
import ImageIO

enum Hp5ShutterSource { case ineligible, nativeSingleBayer, importedCfaUnverified }
struct Hp5Shutter {
    let source: Hp5ShutterSource
    let reportedSeconds: Double?
    static let unknown = Hp5Shutter(source:.ineligible,reportedSeconds:nil)
}

enum Hp5Reciprocity {
    static let profileID="hp5plus400"
    static let exponent=1.31
    static let maxMeteredSeconds=60.0
    static let maxActualSeconds=pow(maxMeteredSeconds,exponent)

    struct Actual {
        let seconds: Double
        let equivalentSeconds: Double
        let deltaEv: Double
        let assumed: Bool
    }

    static func recommendedDuration(_ seconds:Double)->Double? {
        guard seconds.isFinite,seconds>0,seconds<=maxMeteredSeconds else {return nil}
        return seconds<=1 ? seconds:pow(seconds,exponent)
    }
    static func equivalentDuration(_ seconds:Double)->Double? {
        guard seconds.isFinite,seconds>0,seconds<=maxActualSeconds else {return nil}
        return seconds<=1 ? seconds:pow(seconds,1/exponent)
    }
    static func resolve(profileID:String?,enabled:Bool,shutter:Hp5Shutter,assumed:Double?)->Actual? {
        guard enabled,profileID==Self.profileID else {return nil}
        let seconds:Double?
        switch shutter.source {
        case .nativeSingleBayer: seconds=shutter.reportedSeconds
        case .importedCfaUnverified: seconds=assumed
        case .ineligible: return nil
        }
        guard let t=seconds,let eq=equivalentDuration(t) else {return nil}
        return Actual(seconds:t,equivalentSeconds:eq,deltaEv:t<=1 ? 0:log2(t)*(1/exponent-1),
                      assumed:shutter.source == .importedCfaUnverified)
    }

    static func reportedExposure(_ exif:Any?) -> Double? {
        guard let dict=exif as? [String:Any],
              let value=dict[kCGImagePropertyExifExposureTime as String] as? NSNumber,
              CFGetTypeID(value) != CFBooleanGetTypeID() else {return nil}
        let t=value.doubleValue
        // ImageIO can produce Int32.max for an invalid rational with denominator zero.
        // This metadata sanity limit is not our much shorter, model-specific pilot limit.
        return t.isFinite && t>0 && t<1e6 ? t:nil
    }

    private static func markedComputational(_ text:String)->Bool {
        let lower=text.lowercased()
        return ["burst","stack","hdr","proraw","multi-frame","multiframe","pixel shift"].contains { lower.contains($0) }
    }

    /// Bounded classic TIFF metadata screening; a CFA structure alone is *not*
    /// proof of a single camera integration. No scan of image pixels is performed.
    static func isUnverifiedBayerDng(_ data:Data)->Bool {
        data.withUnsafeBytes { raw in
            let b=raw.bindMemory(to:UInt8.self)
            guard b.count>=16 else {return false}
            let le=b[0]==0x49 && b[1]==0x49
            guard le || (b[0]==0x4d && b[1]==0x4d) else {return false}
            func read(_ p:Int,_ n:Int)->Int? {
                guard p>=0,p<=b.count-n else {return nil}
                var v=0
                for i in 0..<n {v = v*256+Int(b[p+(le ? n-1-i:i)])}
                return v
            }
            guard read(2,2)==42,let root=read(4,4),root>0 else {return false}
            var pending=[root],seen=Set<Int>(),rawCount=0,cfaOkay=false,hasDng=false
            while let pos=pending.popLast() {
                guard seen.insert(pos).inserted,seen.count<=16,
                      let count=read(pos,2),count<=1024,pos+2+12*count+4<=b.count else {return false}
                var photo:Int?,samples=1,repeat2x2=false,pattern=false
                for i in 0..<count {
                    let p=pos+2+12*i
                    guard let tag=read(p,2),let type=read(p+2,2),let n=read(p+4,4) else {return false}
                    let v=p+8
                    switch tag {
                    case 262: if type==3 && n==1 {photo=read(v,2)}
                    case 277: if type==3 && n==1 {samples=read(v,2) ?? 0}
                    case 50706: if type==1 && n==4 && b[v]==1 {hasDng=true}
                    case 33421: repeat2x2 = type==3 && n==2 && read(v,2)==2 && read(v+2,2)==2
                    case 33422: pattern = type==1 && n==4 && b[v..<(v+4)].sorted()==[0,1,1,2]
                    case 270,272,305:
                        if type==2 && n>0 && n<=256,let start=n<=4 ? v:read(v,4),start<=b.count-n {
                            let text=String(decoding:b[start..<(start+n)],as:UTF8.self)
                            if markedComputational(text) || (tag==305 && text.hasPrefix("SilverLab ")) {return false}
                        }
                    case 330:
                        guard (type==4 || type==13),n>0,n<=12,let start=n==1 ? v:read(v,4) else {return false}
                        for k in 0..<n {
                            guard let offset=read(start+4*k,4),offset>0 else {return false}
                            pending.append(offset)
                        }
                    default: break
                    }
                }
                if photo==32803 || photo==34892 {
                    rawCount+=1
                    cfaOkay=photo==32803 && samples==1 && repeat2x2 && pattern
                }
                if let next=read(pos+2+12*count,4),next>0 {pending.append(next)}
            }
            return rawCount==1 && cfaOkay && hasDng
        }
    }
}

