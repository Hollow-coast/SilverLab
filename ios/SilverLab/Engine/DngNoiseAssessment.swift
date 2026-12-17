import Foundation

/// Assessment of metadata, not an E2V/gain fit. Never used by the renderer.
enum DngNoiseAssessment: String {
    case reported
    case residual
    case unknownProcessing
    case absent
    case unsupported
    case malformed

    var normalized: Bool { self == .reported || self == .residual || self == .unknownProcessing }

    private struct Field {
        let type: UInt64
        let count: Int
        let value: Int
    }
    private enum Processing { case unknown, none, applied }

    /// Bounded read from original classic TIFF metadata. Do not use CIRAW pixels,
    /// MakerNote or a raster preview to infer a native/read noise model.
    static func inspect(_ data: Data) -> Self {
        data.withUnsafeBytes { raw in
            let b=raw.bindMemory(to:UInt8.self)
            guard b.count>=16,b.count<=160*1024*1024 else {return .unsupported}
            let le=b[0]==0x49 && b[1]==0x49
            guard le || (b[0]==0x4d && b[1]==0x4d) else {return .unsupported}
            func word(_ at:Int,_ width:Int)->UInt64? {
                guard at>=0,at<=b.count-width else {return nil}
                var n:UInt64=0
                for i in 0..<width { n = (n<<8) | UInt64(b[at+(le ? width-1-i:i)]) }
                return n
            }
            func ifd(_ at:Int)->([UInt64:Field],Int)? {
                guard at>=8,let rawCount=word(at,2),rawCount>0,rawCount<=512 else {return nil}
                let n=Int(rawCount)
                guard at+2+n*12+4<=b.count else {return nil}
                var result:[UInt64:Field]=[:]
                for i in 0..<n {
                    let p=at+2+12*i
                    guard let k=word(p,2),let t=word(p+2,2),let count=word(p+4,4),
                          result[k]==nil else {return nil}
                    result[k]=Field(type:t,count:Int(count),value:p+8)
                }
                return (result,Int(word(at+2+n*12,4) ?? 0))
            }
            func address(_ f:Field,width:Int)->Int? {
                guard f.count>0,f.count<=512 else {return nil}
                let size=width*f.count
                let p=size<=4 ? f.value:Int(word(f.value,4) ?? UInt64(b.count))
                guard p>=0,p<=b.count-size else {return nil}
                return p
            }
            func oneShort(_ d:[UInt64:Field],_ tag:UInt64)->UInt64? {
                guard let f=d[tag],f.type==3,f.count==1 else {return nil}
                return word(f.value,2)
            }
            func bytes(_ f:Field)->[UInt8]? {
                guard f.type==1,let p=address(f,width:1) else {return nil}
                return Array(b[p..<(p+f.count)])
            }
            func hasProcessingMarker(_ d:[UInt64:Field])->Bool {
                let bad=["proraw","pro raw","hdr","multi-frame","multiframe","burst","stack","pixel shift","super resolution"]
                for tag:UInt64 in [270,271,272,305,50708] {
                    guard let f=d[tag],f.type==2,f.count<=256,let p=address(f,width:1) else {continue}
                    let text=String(decoding:b[p..<(p+f.count)],as:UTF8.self).lowercased()
                    if bad.contains(where:{text.contains($0)}) { return true }
                }
                return false
            }
            guard word(2,2)==42 else {return .unsupported}
            guard let offset=word(4,4),let (root,_)=ifd(Int(offset)) else {return .malformed}
            var todo=[Int(offset)],seen=Set<Int>(),candidates=[[UInt64:Field]]()
            while let p=todo.popLast() {
                guard seen.insert(p).inserted,seen.count<=16,let (d,next)=ifd(p) else {return .malformed}
                if hasProcessingMarker(d) {return .unsupported}
                if let photometric=oneShort(d,262),photometric==32803 || photometric==34892 {candidates.append(d)}
                if let links=d[330] {
                    guard (links.type==4 || links.type==13),links.count<=12,let start=address(links,width:4) else {return .malformed}
                    for i in 0..<links.count {
                        guard let o=word(start+4*i,4),o>0 else {return .malformed}
                        todo.append(Int(o))
                    }
                }
                if next>0 {todo.append(next)}
            }
            guard candidates.count==1,let d=candidates.first,oneShort(d,262)==32803,
                  oneShort(d,277)==1,let dimensions=d[33421],
                  dimensions.type==3,dimensions.count==2,let dim=address(dimensions,width:2),
                  word(dim,2)==2,word(dim+2,2)==2,let pattern=d[33422],
                  let cfa=bytes(pattern),cfa.sorted()==[0,1,1,2],
                  (cfa[0]==1 && cfa[3]==1) || (cfa[1]==1 && cfa[2]==1) else {return .unsupported}
            if let order=d[50710] ?? root[50710] {
                guard let planeOrder=bytes(order),planeOrder.sorted()==[0,1,2] else {return .malformed}
                guard planeOrder==[0,1,2] else {return .unsupported}
            }
            guard let version=d[50706] ?? root[50706],let versionBytes=bytes(version),
                  versionBytes.count==4,versionBytes[0]==1 else {return .unsupported}
            var processing:Processing = .unknown
            if let f=d[50935] ?? root[50935] {
                guard f.type==5,f.count==1,let at=address(f,width:8),
                      let n=word(at,4),let den=word(at+4,4),n<=den else {return .malformed}
                processing = den==0 ? .unknown : n==0 ? .none : .applied
            }
            guard let profile=d[51041] ?? root[51041] else {return .absent}
            guard profile.type==12,profile.count==2 || profile.count==6,
                  let start=address(profile,width:8) else {return .malformed}
            for i in 0..<profile.count {
                guard let bits=word(start+i*8,8) else {return .malformed}
                let x=Double(bitPattern:bits)
                guard x.isFinite, (i%2==0 ? x>0 : x>=0) else {return .malformed}
            }
            switch processing {
            case .unknown:return .unknownProcessing
            case .none:return .reported
            case .applied:return .residual
            }
        }
    }
}
