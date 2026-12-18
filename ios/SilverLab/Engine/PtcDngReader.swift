import Foundation

enum PtcRefusal:String,Error,Sendable {
    case source,unreadable,storage,cfa,activeArea,levels,processing,identity,iso,exposure
    case geometry,orientation,duplicate,tooSmall
}

/// A bounded positional view for both the owned A bytes and one scoped descriptor B.
/// The reader is synchronous and must not outlive its owning Data borrow or descriptor.
struct PtcReadAt {
    let size:Int
    let fill:(Int,UnsafeMutableRawBufferPointer) throws -> Void

    func region(_ start:Int,_ length:Int)throws->Range<Int> {
        guard start>=0,length>=0,start<=size,length<=size-start else {throw PtcRefusal.storage}
        return start..<(start+length)
    }
    func read(_ start:Int,_ target:UnsafeMutableRawBufferPointer)throws {
        _=try region(start,target.count)
        guard target.count>0 else {return}
        try fill(start,target)
    }
    func bytes(_ start:Int,_ count:Int)throws->[UInt8] {
        _=try region(start,count)
        var buffer=Array(repeating:UInt8(0),count:count)
        try buffer.withUnsafeMutableBytes { (out:UnsafeMutableRawBufferPointer) in try read(start,out) }
        return buffer
    }
}

/// A D(x) crop in native stored coordinates, never an e-SFR patch.
struct RawDensityRegion: Equatable, Codable, Sendable {
    let firstX, firstY: Int
}

struct VerifiedRawDensityPatch: Sendable {
    let captureID: UUID
    let region: RawDensityRegion
    let words: [UInt16]
}

enum PtcDngReader {
    static let maximumBytes=128*1024*1024
    private static let maximumPixels=50_000_000
    private static let incompatible:Set<Int>=[255,288,289,322,323,324,325,330,347,50712,50715,50716,
        50830,50974,50975,51008,51009,51022,51182,52547,52548]
    private static let exifRasterTags:Set<Int>=[254,256,257,258,259,262,266,273,277,278,279,284,317,339,
        33421,33422,34665,50706,50710,50711,50713,50714,50717,50718,50734,50829]

    struct Fraction:Equatable {
        let n,d:Int
        init(_ n:Int,_ d:Int) {
            precondition(n>=0 && d>0)
            var a=n,b=d
            while b != 0 {let r=a%b;a=b;b=r}
            self.n=n/a;self.d=d/a
        }
        var value:Double {Double(n)/Double(d)}
    }

    struct Area:Equatable {
        let top,left,bottom,right:Int
        var width:Int {right-left}
        var height:Int {bottom-top}
    }

    enum CFA:Equatable {
        case rggb,grbg,gbrg,bggr
        var labels:[String] {
            switch self {
            case .rggb:return ["R","G_R","G_B","B"]
            case .grbg:return ["G_R","R","B","G_B"]
            case .gbrg:return ["G_B","B","R","G_R"]
            case .bggr:return ["B","G_B","G_R","R"]
            }
        }
    }

    struct Metadata {
        let width,height:Int
        let active:Area
        let cfa:CFA
        let black:[Fraction]
        let white,orientation,iso:Int
        let shutter:Fraction
        let make,model,uniqueModel:String?
    }
    // Additional captured settings for D(x) only. Equality of tags does not
    // prove physical module identity or an unchanged scene/light.
    struct ScanMode: Equatable {
        let exposureProgram, exposureMode, gainControl: Int?
        let fNumber, focalLength: Fraction?
        let lensModel: String?
        let analogBalance: [Fraction]?
    }

    struct DensitySOF3 {
        let strip: Range<Int>
        let precision: Int
    }

    struct Layout {
        let metadata:Metadata
        let littleEndian:Bool
        let rowsPerStrip:Int
        let offsets:[Int]
        let scanMode: ScanMode?
        let densitySOF3: DensitySOF3?
        func rowStart(_ y:Int)->Int {offsets[y/rowsPerStrip]+(y%rowsPerStrip)*metadata.width*2}
    }

    static func sameShutter(_ a:Fraction,_ b:Fraction)->Bool {
        abs(a.value-b.value)<=max(1e-9,1e-5*max(a.value,b.value))
    }
    static func read(_ source:PtcReadAt,check:() throws -> Void = {})throws->Layout {
        try read(source, density: false, check: check)
    }

    // Keep the established even-origin, tolerant PTC pair path unchanged.
    static func readDensity(_ source: PtcReadAt, check: () throws -> Void = {}) throws -> Layout {
        try read(source, density: true, check: check)
    }

    private static func read(_ source: PtcReadAt, density: Bool, check: () throws -> Void) throws -> Layout {
        guard (16...maximumBytes).contains(source.size) else {throw PtcRefusal.storage}
        try check()
        let h=try source.bytes(0,8)
        let little:Bool
        if h[0]==73,h[1]==73 {little=true}
        else if h[0]==77,h[1]==77 {little=false}
        else {throw PtcRefusal.source}
        var p=Parser(source:source,little:little,density:density)
        guard p.u16(h,2)==42 else {throw PtcRefusal.source}
        return try p.layout(first:p.u32(h,4),check:check)
    }

    private struct Field { let type,count,start:Int }
    private struct Directory { let fields:[Int:Field];let next:Int }
    private struct Parser {
        let source:PtcReadAt
        let little:Bool
        let density: Bool
        var occupied:[Range<Int>]=[]
        var directories:[Range<Int>]=[]

        func u16(_ b:[UInt8],_ i:Int)->Int {
            let a=Int(b[i]),z=Int(b[i+1])
            return little ? a|(z<<8) : (a<<8)|z
        }
        func u32(_ b:[UInt8],_ i:Int)->Int {
            let a=u16(b,i),z=u16(b,i+2)
            return little ? a|(z<<16) : (a<<16)|z
        }
        func unit(_ type:Int)throws->Int {
            switch type {
            case 1,2,6,7:return 1
            case 3,8:return 2
            case 4,9,11,13:return 4
            case 5,10,12:return 8
            default:throw PtcRefusal.storage
            }
        }
        mutating func directory(_ at:Int,check:() throws -> Void)throws->Directory {
            guard at>=8 else {throw PtcRefusal.storage}
            try check()
            let n=u16(try source.bytes(at,2),0)
            guard (1...512).contains(n) else {throw PtcRefusal.storage}
            let table=try source.region(at,6+12*n)
            guard !directories.contains(where:table.overlaps),!occupied.contains(where:table.overlaps)
            else {throw PtcRefusal.storage}
            directories.append(table)
            let b=try source.bytes(at+2,12*n+4)
            var fields:[Int:Field]=[:]
            for i in 0..<n {
                if i%64==0 {try check()}
                let p=12*i,key=u16(b,p),t=u16(b,p+2),count=u32(b,p+4)
                guard (1...maximumBytes).contains(count),fields[key]==nil else {throw PtcRefusal.storage}
                let size=try unit(t)*count
                let offset=size<=4 ? at+2+p+8 : u32(b,p+8)
                let value=try source.region(offset,size)
                if size>4 {
                    guard offset>=8,!directories.contains(where:value.overlaps) else {throw PtcRefusal.storage}
                    occupied.append(value)
                }
                fields[key]=Field(type:t,count:count,start:offset)
            }
            return Directory(fields:fields,next:u32(b,12*n))
        }
        func field(_ t:[Int:Field],_ k:Int,_ n:Int,_ problem:PtcRefusal,_ types:[Int])throws->Field {
            guard let f=t[k],f.count==n,types.contains(f.type) else {throw problem}
            return f
        }
        func integers(_ f:Field)throws->[Int] {
            let size=try unit(f.type)
            let data=try source.bytes(f.start,size*f.count)
            switch f.type {
            case 1:return data.map(Int.init)
            case 3:return (0..<f.count).map{u16(data,$0*2)}
            case 4,13:return (0..<f.count).map{u32(data,$0*4)}
            default:throw PtcRefusal.storage
            }
        }
        func scalar(_ t:[Int:Field],_ k:Int,_ problem:PtcRefusal,_ types:[Int])throws->Int {
            try integers(field(t,k,1,problem,types))[0]
        }
        func opt(_ t:[Int:Field],_ k:Int,_ fallback:Int,_ problem:PtcRefusal,_ types:[Int])throws->Int {
            if t[k]==nil {return fallback}
            return try scalar(t,k,problem,types)
        }
        func fractions(_ f:Field,_ problem:PtcRefusal)throws->[Fraction] {
            let data=try source.bytes(f.start,8*f.count)
            return try (0..<f.count).map { i in
                let den=u32(data,i*8+4)
                guard den>0 else {throw problem}
                return Fraction(u32(data,i*8),den)
            }
        }
        func words(_ t:[Int:Field],_ k:Int)throws->String? {
            guard let f=t[k] else {return nil}
            guard f.type==2,(1...1024).contains(f.count) else {throw PtcRefusal.identity}
            let b=try source.bytes(f.start,f.count)
            let body=b.prefix(while:{$0 != 0})
            guard body.allSatisfy({(32...126).contains($0)}) else {throw PtcRefusal.identity}
            let s=String(decoding:body,as:UTF8.self).trimmingCharacters(in:.whitespaces)
            return s.isEmpty ? nil : s
        }

        mutating func layout(first:Int,check:() throws -> Void)throws->Layout {
            let root=try directory(first,check:check),t=root.fields
            guard root.next==0,!t.keys.contains(where:incompatible.contains),
                  try opt(t,254,0,.source,[4])==0 else {throw PtcRefusal.processing}
            let e:[Int:Field]
            if t[34665] != nil {
                let exif=try directory(scalar(t,34665,.storage,[4,13]),check:check)
                guard exif.next==0,!exif.fields.keys.contains(where:{incompatible.contains($0)||exifRasterTags.contains($0)})
                else {throw PtcRefusal.processing}
                e=exif.fields
            } else {e=[:]}
            let version=try integers(field(t,50706,4,.source,[1]))
            guard version[0]==1,version[1]<=7,try scalar(t,262,.source,[3])==32803 else {throw PtcRefusal.source}
            let compression=try scalar(t,259,.storage,[3]), precision=try scalar(t,258,.storage,[3])
            let sof3=density && compression==7
            guard sof3 ? (version[1]>=1 && (precision==12 || precision==16)) :
                (compression==1 && precision==16) else {throw PtcRefusal.storage}
            guard try scalar(t,277,.storage,[3])==1 else {throw PtcRefusal.storage}
            for k in [266,284,317,339] {
                guard try opt(t,k,1,.storage,[3])==1 else {throw PtcRefusal.storage}
            }
            let w=try scalar(t,256,.storage,[3,4]),h=try scalar(t,257,.storage,[3,4])
            guard (1...32768).contains(w),h>0,h<=maximumPixels/w,!sof3 || (w>=2 && h<=32768) else {throw PtcRefusal.storage}
            let rows=min(h,try scalar(t,278,.storage,[3,4]))
            guard rows>0 else {throw PtcRefusal.storage}
            let n=(h-1)/rows+1
            guard n<=4096,!sof3 || n==1 else {throw PtcRefusal.storage}
            let offsets=try integers(field(t,273,n,.storage,[3,4]))
            let sizes=try integers(field(t,279,n,.storage,[3,4]))
            var strips:[Range<Int>]=[]
            strips.reserveCapacity(n)
            for i in 0..<n {
                if i%64==0 {try check()}
                guard offsets[i]>=8,sof3 ? sizes[i]>=4 : sizes[i]==2*w*min(rows,h-i*rows)
                else {throw PtcRefusal.storage}
                strips.append(try source.region(offsets[i],sizes[i]))
            }
            strips.sort{$0.lowerBound<$1.lowerBound}
            for i in 1..<strips.count where strips[i-1].overlaps(strips[i]) {throw PtcRefusal.storage}
            for place in occupied+directories {
                var low=0,high=strips.count
                while low<high {
                    let mid=(low+high)/2
                    if strips[mid].upperBound<=place.lowerBound {low=mid+1} else {high=mid}
                }
                if low<strips.count,strips[low].overlaps(place) {throw PtcRefusal.storage}
            }
            guard try integers(field(t,33421,2,.cfa,[3]))==[2,2],try opt(t,50711,1,.cfa,[3])==1
            else {throw PtcRefusal.cfa}
            if t[50710] != nil {
                guard try integers(field(t,50710,3,.cfa,[1]))==[0,1,2] else {throw PtcRefusal.cfa}
            }
            let cfa:CFA
            switch try integers(field(t,33422,4,.cfa,[1])) {
            case [0,1,1,2]:cfa = .rggb
            case [1,0,2,1]:cfa = .grbg
            case [1,2,0,1]:cfa = .gbrg
            case [2,1,1,0]:cfa = .bggr
            default:throw PtcRefusal.cfa
            }
            let a=t[50829]==nil ? [0,0,h,w] : try integers(field(t,50829,4,.activeArea,[3,4]))
            guard a[2]<=h,a[3]<=w,a[0]<a[2],a[1]<a[3],density || (a[0]%2==0 && a[1]%2==0)
            else {throw PtcRefusal.activeArea}
            let area=Area(top:a[0],left:a[1],bottom:a[2],right:a[3])
            var blackCount=1
            if t[50713] != nil {
                switch try integers(field(t,50713,2,.levels,[3])) {
                case [1,1]:blackCount=1
                case [2,2]:blackCount=4
                default:throw PtcRefusal.levels
                }
            }
            let q=try field(t,50714,blackCount,.levels,[3,4,5])
            let blackValues=q.type==5 ? try fractions(q,.levels) : try integers(q).map{Fraction($0,1)}
            let black=(0..<4).map{blackValues[$0%blackCount]}
            let white=try scalar(t,50717,.levels,[3,4])
            guard (1...((1<<precision)-1)).contains(white),black.allSatisfy({$0.n<white*$0.d}) else {throw PtcRefusal.levels}
            let unit=Fraction(1,1)
            if t[50718] != nil {
                guard try fractions(field(t,50718,2,.processing,[5]),.processing).allSatisfy({$0==unit})
                else {throw PtcRefusal.processing}
            }
            if t[50734] != nil {
                guard try fractions(field(t,50734,1,.processing,[5]),.processing)[0]==unit
                else {throw PtcRefusal.processing}
            }

            let both=[t,e]
            let nrs=try both.filter{$0[50935] != nil}.map {
                try fractions(field($0,50935,1,.processing,[5]),.processing)[0]
            }
            guard !nrs.isEmpty,nrs.allSatisfy({$0.n==0}) else {throw PtcRefusal.processing}
            let computed="pro\\s*raw|hdr|pixel[ -]?shift|multi[ -]?frame|burst|stack|super\\s*resolution"
            for dir in both {for key in [270,271,272,305,50708] {
                if let value=try words(dir,key),
                   value.range(of:computed,options:[.caseInsensitive,.regularExpression]) != nil {throw PtcRefusal.processing}
            }}
            func identity(_ key:Int)throws->String? {
                let found=try both.compactMap{try words($0,key)}
                guard Set(found).count<=1 else {throw PtcRefusal.identity}
                return found.first
            }
            let model=try identity(272),unique=try identity(50708)
            guard model != nil || unique != nil else {throw PtcRefusal.identity}
            let iso=try both.filter{$0[34855] != nil}.map{try scalar($0,34855,.iso,[3])}
            guard let fixed=iso.first,fixed>0,Set(iso).count==1 else {throw PtcRefusal.iso}
            let times=try both.filter{$0[33434] != nil}.map {
                try fractions(field($0,33434,1,.exposure,[5]),.exposure)[0]
            }
            guard let shutter=times.first,times.allSatisfy({$0.n>0 && (density ? shutter==$0 : sameShutter(shutter,$0))})
            else {throw PtcRefusal.exposure}
            let ori=try both.filter{$0[274] != nil}.map{try scalar($0,274,.orientation,[3])}
            guard ori.allSatisfy({(1...8).contains($0)}),Set(ori).count<=1 else {throw PtcRefusal.orientation}
            let metadata=try Metadata(width:w,height:h,active:area,cfa:cfa,black:black,white:white,orientation:ori.first ?? 1,
                                      iso:fixed,shutter:shutter,make:identity(271),model:model,uniqueModel:unique)
            let mode: ScanMode?
            if density {
                guard metadata.uniqueModel != nil || (metadata.make != nil && metadata.model != nil)
                else { throw PtcRefusal.identity }
                guard !ori.isEmpty else { throw PtcRefusal.orientation }
                func flag(_ tag: Int, _ range: ClosedRange<Int>) throws -> Int? {
                    let a = try both.filter { $0[tag] != nil }.map { try scalar($0, tag, .processing, [3]) }
                    guard Set(a).count <= 1, a.allSatisfy(range.contains) else { throw PtcRefusal.processing }
                    return a.first
                }
                func optical(_ tag: Int) throws -> Fraction? {
                    let a = try both.filter { $0[tag] != nil }.map {
                        try fractions(field($0, tag, 1, .processing, [5]), .processing)[0]
                    }
                    guard a.allSatisfy({ $0.n > 0 && $0 == a.first }) else { throw PtcRefusal.processing }
                    return a.first
                }
                // AnalogBalance describes gains already applied to the raw DN.
                guard e[50727] == nil else { throw PtcRefusal.processing }
                let analog = t[50727] == nil ? nil : try fractions(field(t,50727,3,.processing,[5]),.processing)
                guard analog?.allSatisfy({ $0.n > 0 }) ?? true else { throw PtcRefusal.processing }
                mode = try ScanMode(exposureProgram: flag(34850,0...8), exposureMode: flag(41986,0...2),
                    gainControl: flag(41991,0...4), fNumber: optical(33437), focalLength: optical(37386),
                    lensModel: identity(42036), analogBalance: analog)
            } else { mode = nil }
            return Layout(metadata:metadata,littleEndian:little,rowsPerStrip:rows,offsets:offsets,scanMode:mode,
                          densitySOF3:sof3 ? DensitySOF3(strip:strips[0],precision:precision) : nil)
        }
    }
}
