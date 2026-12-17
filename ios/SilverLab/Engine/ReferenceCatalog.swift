import Foundation
import CryptoKit

/// Bounded, read-only view of the existing SLFP2 scientific record. The SLM1
/// buffer remains the density renderer. No unknown chunk is interpreted as code.
struct ReferenceEntry {
    let rms48: Float?
    let mtfChannels: [(label:String,mtf50:Float?,mtf10:Float?)]
    let mtfRange: String?
    var mtfSummary: String? {
        guard !mtfChannels.isEmpty else { return nil }
        func value(_ x: Float?) -> String {
            x.map { String(format: "%.1f", locale: Locale(identifier: "en_US_POSIX"), $0) } ?? "—"
        }
        let values=mtfChannels.map { $0.label+" "+value($0.mtf50)+"/"+value($0.mtf10) }.joined(separator:"   ")
        return "MTF50/10 · "+values+" cy/mm"
    }

    static func decode(_ file: Data, id: String) -> ReferenceEntry? {
        guard (48...1_048_576).contains(file.count) else { return nil }
        let bytes = [UInt8](file)
        let end = bytes.count - 32
        guard Array(SHA256.hash(data: file.prefix(end))) == Array(bytes[end...]) else { return nil }
        func word(_ i: Int) -> UInt32 {
            UInt32(bytes[i]) | UInt32(bytes[i+1]) << 8 | UInt32(bytes[i+2]) << 16 | UInt32(bytes[i+3]) << 24
        }
        func name(_ range: Range<Int>) -> String? { String(bytes: bytes[range], encoding: .utf8) }
        guard name(0..<4) == "SLFP", word(4) == 2, (3...64).contains(word(8)), Int(word(12)) == end-16 else { return nil }
        var offset = 16, chunks: [String:Range<Int>] = [:]
        for _ in 0..<word(8) {
            guard offset+8 <= end, let tag = name(offset..<offset+4),
                  tag.range(of: "^[A-Z][A-Z0-9]{3}$", options:.regularExpression) != nil,
                  chunks[tag] == nil else { return nil }
            let length = Int(word(offset+4)); offset += 8
            guard length > 0, length <= end-offset else { return nil }
            chunks[tag] = offset..<offset+length; offset += length
        }
        guard offset == end, let meta=chunks["META"], name(meta)==id,
              let core=chunks["CORE"], core.count>=20, name(core.lowerBound..<core.lowerBound+4)=="SLFP",
              word(core.lowerBound+4)==1, let prov=chunks["PROV"], let text=name(prov) else { return nil }
        var records: [String:[String]] = [:]
        for row in text.split(separator:"\n") {
            let f=row.split(separator:"\t",omittingEmptySubsequences:false).map(String.init)
            guard f.count==6, f.allSatisfy({ !$0.isEmpty }), records[f[0]] == nil,
                  f[4].hasPrefix("https://"), f[5].range(of:"^[a-f0-9]{64}$",options:.regularExpression) != nil else { return nil }
            records[f[0]]=f
        }
        guard Set(records.keys) == Set(chunks.keys).subtracting(["META","PROV"]) else { return nil }
        func values(_ tag:String) -> [[Float]]? {
            guard let r=chunks[tag], r.count>=8 else { return nil }
            let n=Int(word(r.lowerBound)), m=Int(word(r.lowerBound+4))
            guard (1...4096).contains(n), (1...8).contains(m), 8+4*n*m==r.count else { return nil }
            let cells=(0..<n).map { row in (0..<m).map { col in Float(bitPattern:word(r.lowerBound+8+4*(row*m+col))) } }
            return cells.allSatisfy({ $0.allSatisfy({ $0.isFinite }) }) ? cells : nil
        }
        var rms:Float?, range:String?
        var channels:[(String,Float?,Float?)]=[]
        if let rec=records["RMS4"] {
            guard let v=values("RMS4"), v.count==1, v[0].count==1, (0.1...100).contains(v[0][0]) else { return nil }
            if ["tmax100","velvia50"].contains(id), rec[1]=="MANUFACTURER", rec[2]=="1000_sigma_D", rec[3].hasPrefix("48 um,") {
                rms=v[0][0]*0.001
            }
        }
        if let rec=records["MTFR"] {
            guard let v=values("MTFR"), v.count>=2, [2,4].contains(v[0].count),
                  v[0][0]>0, v.allSatisfy({ $0.allSatisfy({ $0 >= 0 }) }),
                  zip(v,v.dropFirst()).allSatisfy({ $0.0[0] < $0.1[0] }) else { return nil }
            if rec[1]=="MANUFACTURER" {
                func crossing(_ col:Int,_ t:Float) -> Float? {
                    for (a,b) in zip(v,v.dropFirst()) where a[col]>=t && b[col]<=t && a[col]>b[col] {
                        return exp(log(a[0])+(log(b[0])-log(a[0]))*(a[col]-t)/(a[col]-b[col]))
                    }
                    return nil
                }
                let labels=v[0].count==4 ? ["R","G","B"] : [rec[2].hasSuffix("Y") ? "Y" : "G"]
                channels=labels.enumerated().map { i,label in (label,crossing(i+1,50),crossing(i+1,10)) }
                range=String(format:"%.0f–%.0f",locale:Locale(identifier:"en_US_POSIX"),v[0][0],v[v.count-1][0])
            }
        }
        return ReferenceEntry(rms48:rms,mtfChannels:channels,mtfRange:range)
    }
}

final class ReferenceCatalog {
    static let shared = ReferenceCatalog()
    private let entries: [String:ReferenceEntry]
    init(bundle:Bundle = .main) {
        var result: [String:ReferenceEntry]=[:]
        for id in ["portra400","ektar100","vision500t","velvia50","hp5plus400","tmax100"] {
            guard let u=bundle.url(forResource:id,withExtension:"slfp2",subdirectory:"assets/filmprofiles/v2"),
                  let size=try? u.resourceValues(forKeys:[.fileSizeKey]).fileSize,
                  (48...1_048_576).contains(size), let bytes=try? Data(contentsOf:u) else { continue }
            result[id]=ReferenceEntry.decode(bytes,id:id)
        }
        entries=result
    }
    func entry(_ id:String?) -> ReferenceEntry? { id.flatMap { entries[$0] } }
}

