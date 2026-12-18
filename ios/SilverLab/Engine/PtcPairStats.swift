import CryptoKit
import Foundation

enum PtcPairStats {
    static let side=128

    struct Region:Codable,Hashable,Sendable {
        let x,y,width,height:Int
    }
    struct Site:Codable,Hashable,Sendable {
        let label:String
        let valid,masked:Int
        let meanA,meanB,drift,variance:Double?
        var maskedFraction:Double {Double(masked)/Double(valid+masked)}
    }
    struct Report:Codable,Hashable,Sendable {
        let region:Region
        let sites:[Site]
    }

    private struct Moments {
        var n=0,masked=0
        var a:Int64=0,b:Int64=0,d:Int64=0,d2:Int64=0

        mutating func add(_ u:Int,_ v:Int,_ white:Int) {
            if min(u,v)<=0 || max(u,v)>=white {masked+=1;return}
            n+=1
            a+=Int64(u);b+=Int64(v)
            let diff=Int64(u-v)
            d+=diff;d2+=diff*diff
        }
        func row(_ label:String)->Site {
            guard n>=256,masked*100<=n+masked else {
                return Site(label:label,valid:n,masked:masked,meanA:nil,meanB:nil,drift:nil,variance:nil)
            }
            let nn=Int64(n)
            let numerator=nn*d2-d*d // <= 4096² × 65535²; exact Int64.
            return Site(label:label,valid:n,masked:masked,meanA:Double(a)/Double(n),
                        meanB:Double(b)/Double(n),drift:Double(d)/Double(n),variance:Double(numerator)/Double(2*nn*(nn-1)))
        }
    }

    private static func compare(_ a:PtcDngReader.Metadata,_ b:PtcDngReader.Metadata)throws {
        guard a.make==b.make,a.model==b.model,a.uniqueModel==b.uniqueModel else {throw PtcRefusal.identity}
        guard a.iso==b.iso else {throw PtcRefusal.iso}
        guard PtcDngReader.sameShutter(a.shutter,b.shutter) else {throw PtcRefusal.exposure}
        guard a.width==b.width,a.height==b.height,a.active==b.active else {throw PtcRefusal.geometry}
        guard a.orientation==b.orientation else {throw PtcRefusal.orientation}
        guard a.cfa==b.cfa else {throw PtcRefusal.cfa}
        guard a.black==b.black,a.white==b.white else {throw PtcRefusal.levels}
    }

    private static func sample(_ bytes:UnsafeRawBufferPointer,_ at:Int,_ little:Bool)->Int {
        let q=bytes.loadUnaligned(fromByteOffset:at,as:UInt16.self)
        return Int(little ? UInt16(littleEndian:q) : UInt16(bigEndian:q))
    }

    static func evaluate(_ a:Data,_ b:PtcReadAt,check:() throws -> Void = {})throws->Report {
        try a.withUnsafeBytes { (owned:UnsafeRawBufferPointer) in
            let available=PtcReadAt(size:owned.count) { offset,target in
                target.copyMemory(from:UnsafeRawBufferPointer(rebasing:owned[offset..<(offset+target.count)]))
            }
            let la=try PtcDngReader.read(available,check:check)
            let lb=try PtcDngReader.read(b,check:check)
            let m=la.metadata
            try compare(m,lb.metadata)
            let area=m.active
            guard area.width>=side,area.height>=side else {throw PtcRefusal.tooSmall}
            let x0=((area.width-side)/2) & ~1
            let y0=((area.height-side)/2) & ~1
            let start=2*area.left,end=2*area.right
            var bRow=[UInt8](repeating:0,count:2*m.width)
            var swappedA=[UInt8](repeating:0,count:8192)
            var shaA=SHA256(),shaB=SHA256()
            var moments=Array(repeating:Moments(),count:4)
            for y in 0..<area.height {
                try check()
                let absoluteY=y+area.top
                let aOffset=la.rowStart(absoluteY)
                let aRange=(aOffset+start)..<(aOffset+end)
                let aSlice=UnsafeRawBufferPointer(rebasing:owned[aRange])
                if la.littleEndian {
                    shaA.update(bufferPointer:aSlice)
                } else {
                    var processed=0
                    let capacity=swappedA.count
                    while processed<aSlice.count {
                        let amount=min(aSlice.count-processed,capacity)
                        swappedA.withUnsafeMutableBytes { (scratch:UnsafeMutableRawBufferPointer) in
                            for i in stride(from:0,to:amount,by:2) {
                                scratch[i]=aSlice[processed+i+1];scratch[i+1]=aSlice[processed+i]
                            }
                            shaA.update(bufferPointer:UnsafeRawBufferPointer(rebasing:scratch[0..<amount]))
                        }
                        processed+=amount
                    }
                }
                try bRow.withUnsafeMutableBytes { (row:UnsafeMutableRawBufferPointer) in
                    try b.read(lb.rowStart(absoluteY),row)
                    if !lb.littleEndian {
                        for p in stride(from:start,to:end,by:2) {
                            let high=row[p];row[p]=row[p+1];row[p+1]=high
                        }
                    }
                    // Use the same read for the canonical B hash and the per-site observations.
                    shaB.update(bufferPointer:UnsafeRawBufferPointer(rebasing:row[start..<end]))
                    if y>=y0,y<y0+side {
                        let codes=UnsafeRawBufferPointer(row)
                        for x in x0..<(x0+side) {
                            let pos=2*x
                            moments[(y&1)*2+(x&1)].add(sample(aSlice,pos,la.littleEndian),
                                                      sample(codes,start+pos,true),m.white)
                        }
                    }
                }
            }
            try check()
            guard shaA.finalize() != shaB.finalize() else {throw PtcRefusal.duplicate}
            return Report(region:Region(x:area.left+x0,y:area.top+y0,width:side,height:side),
                          sites:zip(m.cfa.labels,moments).map{$1.row($0)})
        }
    }
}
