import Foundation

/// SLD1 v1, one modeled absolute diffuse visual density plane, not a RAW container.
struct NegativeArchive:Sendable {
    static let mime="application/vnd.silverlab.negative"
    static let ext="slneg"
    static let typeID="com.silverlab.negative"
    static let maxDimension=4096
    static let maxPixels=12_000_000
    static let headerBytes=64
    static let maxBytes=headerBytes+2*maxPixels
    private static let magic:UInt32=0x31444c53
    private static let reference:Data=Data([
        0x8d,0x09,0x7d,0x1d,0x86,0x4c,0x08,0x6d,0x41,0x2f,0x40,0xe5,0xf2,0x2a,0x6d,0x7c,
        0x14,0xbd,0xd9,0x28,0x21,0xf9,0x36,0xc1,0x6b,0x79,0x6c,0x83,0xb9,0x58,0x77,0x16
    ])

    enum FormatError:Error {case dimensions,unsupported,length,checksum,density,rows}

    struct Metadata:Equatable,Sendable {
        let width,height,minutesCenti,evMilli:Int
        var minutes:Float {Float(minutesCenti)/100}
        var ev:Float {Float(evMilli)/1000}
        var byteCount:Int {2*width*height}

        init(width:Int,height:Int,minutesCenti:Int,evMilli:Int)throws {
            guard (1...NegativeArchive.maxDimension).contains(width),
                  (1...NegativeArchive.maxDimension).contains(height),
                  width*height<=NegativeArchive.maxPixels else {throw FormatError.dimensions}
            guard (600...1000).contains(minutesCenti),(-2500...2500).contains(evMilli) else {throw FormatError.unsupported}
            self.width=width;self.height=height;self.minutesCenti=minutesCenti;self.evMilli=evMilli
        }
        init(width:Int,height:Int,minutes:Float,ev:Float)throws {
            guard minutes.isFinite,ev.isFinite,(6...10).contains(minutes),(-2.5...2.5).contains(ev)
            else {throw FormatError.unsupported}
            try self.init(width:width,height:height,minutesCenti:Int(floor(Double(minutes)*100+0.5)),
                          evMilli:Int(floor(Double(ev)*1000+0.5)))
        }
    }

    let meta:Metadata
    private let payload:Data

    private init(meta:Metadata,payload:Data) { self.meta=meta;self.payload=payload }

    static func matchesMagic(_ data:Data)->Bool {
        guard data.count>=4 else {return false}
        return data.withUnsafeBytes{(bytes:UnsafeRawBufferPointer) in UInt32(littleEndian:bytes.loadUnaligned(as:UInt32.self))==magic}
    }

    static func read(_ data:Data)throws->Self {
        guard (headerBytes...maxBytes).contains(data.count),matchesMagic(data) else {throw FormatError.length}
        let parsed=try data.withUnsafeBytes { (b:UnsafeRawBufferPointer) -> (Metadata,UInt32) in
            func u16(_ o:Int)->UInt16 {UInt16(littleEndian:b.loadUnaligned(fromByteOffset:o,as:UInt16.self))}
            func u32(_ o:Int)->UInt32 {UInt32(littleEndian:b.loadUnaligned(fromByteOffset:o,as:UInt32.self))}
            guard u16(4)==1,u16(6)==3,u16(18)==2000 else {throw FormatError.unsupported}
            let m=try Metadata(width:Int(u32(8)),height:Int(u32(12)),minutesCenti:Int(u16(16)),
                               evMilli:Int(Int32(bitPattern:u32(20))))
            guard u32(24)==m.byteCount, data.count==headerBytes+m.byteCount else {throw FormatError.length}
            guard b[28..<60].elementsEqual(reference) else {throw FormatError.unsupported}
            return (m,u32(60))
        }
        let payload=data.dropFirst(headerBytes)
        guard crc(data.prefix(60),payload)==parsed.1 else {throw FormatError.checksum}
        return Self(meta:parsed.0,payload:payload)
    }

    func encoded()->Data {
        var out=Data(capacity:Self.headerBytes+payload.count)
        func add<T:FixedWidthInteger>(_ word:T) {
            var le=word.littleEndian
            withUnsafeBytes(of:&le){out.append(contentsOf:$0)}
        }
        add(Self.magic);add(UInt16(1));add(UInt16(3));add(UInt32(meta.width));add(UInt32(meta.height))
        add(UInt16(meta.minutesCenti));add(UInt16(2000));add(Int32(meta.evMilli));add(UInt32(meta.byteCount))
        out.append(Self.reference)
        let crc=Self.crc(out,payload)
        add(crc);out.append(payload)
        return out
    }

    struct Rows {
        let meta:Metadata
        private var payload:Data?
        private var next=0
        init(meta:Metadata) {self.meta=meta;payload=Data(count:meta.byteCount)}
        mutating func append(row:Int,density:(Int)->Float)throws {
            guard row==next,row<meta.height,payload != nil else {throw FormatError.rows}
            let offset=2*row*meta.width, width=meta.width
            try payload!.withUnsafeMutableBytes { (b:UnsafeMutableRawBufferPointer) in
                for x in 0..<width {
                    let q=try NegativeArchive.quantize(Double(density(x)))
                    let at=offset+2*x
                    b[at]=UInt8(truncatingIfNeeded:q);b[at+1]=UInt8(truncatingIfNeeded:q>>8)
                }
            }
            next+=1
        }
        mutating func finish()throws->NegativeArchive {
            guard next==meta.height,let p=payload else {throw FormatError.rows}
            payload=nil
            return NegativeArchive(meta:meta,payload:p)
        }
    }

    static func quantize(_ density:Double)throws->UInt16 {
        guard density.isFinite,(0...4).contains(density) else {throw FormatError.density}
        return UInt16(floor(density*(65535.0/4)+0.5))
    }
    static func transmission(_ value:UInt16)->Double {pow(10,-4*Double(value)/65535)}
    static let gray8:[UInt8]=(0...65535).map { n in
        let t=transmission(UInt16(n)),s=t<=0.0031308 ? 12.92*t : 1.055*pow(t,1/2.4)-0.055
        return UInt8(clamping:Int((255*s).rounded()))
    }
    func codeAt(_ x:Int,_ y:Int)->UInt16 {
        precondition((0..<meta.width).contains(x) && (0..<meta.height).contains(y))
        return payload.withUnsafeBytes{(bytes:UnsafeRawBufferPointer) in UInt16(littleEndian:bytes.loadUnaligned(fromByteOffset:2*(y*meta.width+x),as:UInt16.self))}
    }
    func densityAt(_ x:Int,_ y:Int)->Double {4*Double(codeAt(x,y))/65535}

    /// Convert the checked top-down payload in place to one filter-0 Gray16 row.
    func fillLinearPNGRow(_ y:Int,table:[UInt16],into row:inout [UInt8]) {
        let width=meta.width
        precondition((0..<meta.height).contains(y) && row.count==1+2*width && table.count==65536)
        payload.withUnsafeBytes { (b:UnsafeRawBufferPointer) in
            row[0]=0
            for x in 0..<width {
                let q=UInt16(littleEndian:b.loadUnaligned(fromByteOffset:2*(y*width+x),as:UInt16.self))
                let r=table[Int(q)]
                row[2*x+1]=UInt8(truncatingIfNeeded:r>>8)
                row[2*x+2]=UInt8(truncatingIfNeeded:r)
            }
        }
    }

    private static let crcTable:[UInt32]=(0..<256).map{ i in
        var c=UInt32(i)
        for _ in 0..<8 {c=(c>>1) ^ (c&1 != 0 ? 0xedb8_8320:0)}
        return c
    }
    private static func crc(_ prefix:Data,_ payload:Data)->UInt32 {
        var c:UInt32=0xffff_ffff
        for input in [prefix,payload] {
            input.withUnsafeBytes { (p:UnsafeRawBufferPointer) in
                for b in p {c=(c>>8) ^ crcTable[Int((c ^ UInt32(b))&0xff)]}
            }
        }
        return c ^ 0xffff_ffff
    }
}
