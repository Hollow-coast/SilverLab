import Foundation

// Integer quarters of the stored ActiveArea, not screen/EXIF coordinates.
enum NativeSfrField: String, CaseIterable, Sendable {
    case topLeft, top, topRight, left, center, right, bottomLeft, bottom, bottomRight

    var xQuarter: Int {
        switch self {
        case .topLeft, .left, .bottomLeft: return 1
        case .top, .center, .bottom: return 2
        case .topRight, .right, .bottomRight: return 3
        }
    }
    var yQuarter: Int {
        switch self {
        case .topLeft, .top, .topRight: return 1
        case .left, .center, .right: return 2
        case .bottomLeft, .bottom, .bottomRight: return 3
        }
    }

    static func offset(span: Int, quarter: Int) -> Int? {
        // TIFF/DNG layout already guards this dimension. Bound it here too so
        // the exact rational comparison cannot overflow for a standalone call.
        guard (256...32768).contains(span), (1...3).contains(quarter) else { return nil }
        let numerator = span * quarter
        guard 4 * 128 <= numerator, numerator <= 4 * (span - 128) else { return nil }
        let offset = (numerator / 4 - 128) & ~1
        guard offset >= 0, offset <= span - 256 else { return nil }
        return offset
    }
}

/// A separate code-space diagnostic. No method in this type takes a CIImage,
/// RGB texture, Photos rendition or a rendered fallback.
enum BayerCodeLevels {
    enum Unavailable: Error, Sendable {
        case source, storage, cfa, activeArea, declaredLevels, transform
    }
    enum Site: Int, CaseIterable, Sendable { case red, greenRed, greenBlue, blue }
    struct Statistics: Sendable {
        let site: Site
        let samples, clipped, atOrUnderBlack, percentile: Int
        let black: Double
        let codeStops: Double?
    }
    struct Report: Sendable {
        let activeWidth, activeHeight, white: Int
        let linearResponseLimit: Double?
        let sites: [Statistics]
    }

    private struct RepeatingArea {
        let top, left, bottom, right: Int
        var width: Int { right - left }
        var height: Int { bottom - top }
    }
    private struct Layout {
        let mosaicWidth, mosaicHeight, bitDepth, stripRows, rowBytes: Int
        let isLosslessSOF3: Bool
        let strips: [Range<Int>]
        let area: RepeatingArea
        let cfa: [Site]
        let black: [Double]
        let white: Int
        let linearResponseLimit: Double?
    }

    struct FieldArea: Sendable {
        let left, top, width, height: Int
    }
    struct FieldPatch: Sendable {
        let patch: SlantedEdgeSFR.Patch
        let area: FieldArea
    }
    struct PanelReport: Sendable {
        let levels: Report
        // nil keeps the direct uncompressed read on the explicit action path.
        let losslessFields: [NativeSfrField: Result<FieldPatch, SlantedEdgeSFR.Refusal>]?
        let densityWords: [UInt16]?
        // The M24 default and portable regression probes still see the same centre.
        var losslessEdge: Result<SlantedEdgeSFR.Patch, SlantedEdgeSFR.Refusal>? {
            losslessFields?[.center]?.map { $0.patch }
        }
        #if DEBUG
        var strictWalks = 0
        var bankWrites = 0
        #endif
    }

    static func analyze(_ data: Data, checkActive: () throws -> Void = {}) throws -> Report {
        try analyzePanel(data, collectLosslessEdge: false, checkActive: checkActive).levels
    }

    static func analyzePanel(
        _ data: Data, collectLosslessEdge: Bool = true, densityRegion: RawDensityRegion? = nil,
        checkActive: () throws -> Void = {}
    ) throws -> PanelReport {
        try withPlane(data, checkActive: checkActive) { reader, layout in
            var hist = [UInt32](repeating: 0, count: 4 * 65536)
            var totals = [Int](repeating: 0, count: 4)
            func count(_ site: Int, _ code: UInt16) {
                hist[site * 65536 + Int(code)] += 1
                totals[site] += 1
            }
            var fields: [NativeSfrField: Result<FieldPatch, SlantedEdgeSFR.Refusal>]?
            var completedDensity: [UInt16]?
            #if DEBUG
            var walks = 0
            var writes = 0
            let reachedStrictWalker: (() -> Void)? = { walks += 1 }
            #else
            let reachedStrictWalker: (() -> Void)? = nil
            #endif
            if layout.isLosslessSOF3 && (collectLosslessEdge || densityRegion != nil) {
                // Both stricter source qualifiers are independent. Only
                // metadata is read again; there is one original raster walk.
                let eligible: Layout?
                if collectLosslessEdge {
                    do { eligible = try reader.layout(checkActive: checkActive, forSfr: true) }
                    catch is Unavailable { eligible=nil }
                } else { eligible=nil }
                var bank=eligible.map(EdgeBank.init)
                var density=densityRegion.flatMap { DensityBank($0, layout) }
                try reader.walkLossless(layout,checkActive:checkActive,onStrictWalk:reachedStrictWalker) { x,y,code in
                    count((y&1)*2+(x&1),code)
                    bank?.visit(x,y,code)
                    density?.visit(x,y,code)
                }
                try checkActive()
                #if DEBUG
                writes = bank?.writes ?? 0
                #endif
                // Entire original strip/entropy/EOI succeeded. No partial
                // proof (even if every ROI is already full) escapes.
                if collectLosslessEdge {
                    fields=bank?.finish() ??
                        Dictionary(uniqueKeysWithValues:NativeSfrField.allCases.map { ($0,.failure(.source)) })
                }
                completedDensity=density?.exact
            } else {
                try reader.walk(layout, checkActive: checkActive, onStrictWalk: reachedStrictWalker) { site,code in count(site,code) }
            }
            var sites = [Statistics]()
            for i in 0..<4 {
                try checkActive()
                let target = (999 * totals[i] + 999) / 1000
                var sum = 0, high = 0, low = 0, p = 0
                for q in 0..<65536 {
                    let hits = Int(hist[i * 65536 + q])
                    if sum < target && sum + hits >= target { p = q }
                    sum += hits
                    if q >= layout.white { high += hits }
                    if Double(q) <= layout.black[i] { low += hits }
                }
                let b = layout.black[i]
                let w = Double(layout.white)
                let stops: Double?
                if let limit = layout.linearResponseLimit, limit < 1 { stops = nil }
                else if Double(p) <= b { stops = nil }
                else if Double(p) >= w { stops = 0 }
                else { stops = log2((w - b) / (Double(p) - b)) }
                sites.append(Statistics(site: layout.cfa[i], samples: totals[i], clipped: high,
                                        atOrUnderBlack: low, percentile: p, black: b, codeStops: stops))
            }
            let report = Report(activeWidth:layout.area.width,activeHeight:layout.area.height,white:layout.white,
                                linearResponseLimit:layout.linearResponseLimit,
                                sites:sites.sorted { $0.site.rawValue < $1.site.rawValue })
            try checkActive()
            var panel = PanelReport(levels: report, losslessFields: fields, densityWords: completedDensity)
            #if DEBUG
            panel.strictWalks = walks
            panel.bankWrites = writes
            #endif
            return panel
        }
    }

    private static func fieldArea(_ p: Layout) -> FieldArea {
        .init(left: p.area.left, top: p.area.top, width: p.area.width, height: p.area.height)
    }

    private static func edgeROI(_ p: Layout, field: NativeSfrField) throws -> SlantedEdgeSFR.ROI {
        let side = SlantedEdgeSFR.side
        guard let dx = NativeSfrField.offset(span: p.area.width, quarter: field.xQuarter),
              let dy = NativeSfrField.offset(span: p.area.height, quarter: field.yQuarter)
        else { throw SlantedEdgeSFR.Refusal.size }
        guard let idx = p.cfa.firstIndex(of: .greenRed) else { throw SlantedEdgeSFR.Refusal.source }
        let x = p.area.left + dx, y = p.area.top + dy
        return .init(originX: x, originY: y, sampleX: x + idx % 2, sampleY: y + idx / 2,
                     cfaIndex: idx, width: side, height: side, white: p.white, black: p.black[idx])
    }

    private struct EdgeCollector {
        let field: NativeSfrField
        let roi: SlantedEdgeSFR.ROI
        var words = [UInt16]()
        var clipped = false

        init(field: NativeSfrField, roi: SlantedEdgeSFR.ROI) {
            self.field = field
            self.roi = roi
            words.reserveCapacity(roi.width * roi.height)
        }

        mutating func append(_ code: UInt16) {
            if Double(code) <= roi.black || Int(code) >= roi.white { clipped = true }
            if words.count < roi.width * roi.height { words.append(code) }
        }
        func finish(_ area: FieldArea) -> Result<FieldPatch, SlantedEdgeSFR.Refusal> {
            guard words.count == roi.width * roi.height else { return .failure(.source) }
            if clipped { return .failure(.levels) }
            return .success(.init(patch: .init(roi: roi, words: words), area: area))
        }
    }

    private struct EdgeBank {
        let area: FieldArea
        let xPhase, yPhase: Int
        var collectors: [EdgeCollector] = []
        var refused: [NativeSfrField: Result<FieldPatch, SlantedEdgeSFR.Refusal>] = [:]
        var row = -1
        var rowCollectors: [Int] = []

        init(_ p: Layout) {
            area = BayerCodeLevels.fieldArea(p)
            let site = p.cfa.firstIndex(of: .greenRed)
            xPhase = (site ?? 0) % 2
            yPhase = (site ?? 0) / 2
            rowCollectors.reserveCapacity(9)
            for field in NativeSfrField.allCases {
                do {
                    collectors.append(try EdgeCollector(field: field, roi: BayerCodeLevels.edgeROI(p, field: field)))
                } catch let reason as SlantedEdgeSFR.Refusal {
                    refused[field] = .failure(reason)
                } catch {
                    refused[field] = .failure(.source)
                }
            }
        }

        mutating func visit(_ x: Int, _ y: Int, _ code: UInt16) {
            if row != y {
                row = y
                rowCollectors.removeAll(keepingCapacity: true)
                if y & 1 == yPhase {
                    // Bounded prepared set recomputed only at the row transition.
                    // A sensor word can belong to more than one overlapping ROI.
                    for i in collectors.indices {
                        let r = collectors[i].roi
                        if y >= r.sampleY && y < r.sampleY + 2 * r.height { rowCollectors.append(i) }
                    }
                }
            }
            guard !rowCollectors.isEmpty, x & 1 == xPhase else { return }
            for i in rowCollectors {
                let r = collectors[i].roi
                if x >= r.sampleX && x < r.sampleX + 2 * r.width { collectors[i].append(code) }
            }
        }
        #if DEBUG
        var writes: Int { collectors.reduce(0) { $0 + $1.words.count } }
        #endif
        func finish() -> [NativeSfrField: Result<FieldPatch, SlantedEdgeSFR.Refusal>] {
            var values = refused
            for collector in collectors { values[collector.field] = collector.finish(area) }
            return values
        }
    }

    private struct DensityBank {
        let region: RawDensityRegion
        private var words=[UInt16](repeating:0,count:64*64)
        private var writes=0

        init?(_ r: RawDensityRegion,_ p: Layout) {
            let a=p.area
            guard a.width>=128,a.height>=128,let site=p.cfa.firstIndex(of:.greenRed) else {return nil}
            let x=a.left+((a.width-128)/2 & ~1)+site%2, y=a.top+((a.height-128)/2 & ~1)+site/2
            guard r.firstX==x,r.firstY==y else {return nil}
            region=r
        }

        mutating func visit(_ x:Int,_ y:Int,_ q:UInt16) {
            let j=y-region.firstY
            guard (0..<128).contains(j),j&1==0 else {return}
            let i=x-region.firstX
            guard (0..<128).contains(i),i&1==0 else {return}
            // Never use e-SFR's black/white eligibility; B may lie below black.
            words[(j/2)*64+i/2]=q
            writes+=1
        }

        var exact: [UInt16]? {writes==words.count ? words : nil}
    }

    // Presentation hint only. It never qualifies metadata, samples, or proof.
    static func hasLosslessHeader(_ data:Data)->Bool {
        guard data.count>=16 else{return false}
        return data.withUnsafeBytes { (bytes:UnsafeRawBufferPointer) in
            guard let r=try? Reader(bytes) else{return false}
            let start=r.u32(4)
            guard start>=8,start<=bytes.count-2 else{return false}
            let n=r.u16(start)
            guard (1...4096).contains(n),start+2+12*n<=bytes.count else{return false}
            for i in 0..<n {
                let at=start+2+12*i
                if r.u16(at)==259 {return r.u16(at+2)==3 && r.u32(at+4)==1 && r.u16(at+8)==7}
            }
            return false
        }
    }

    /// Direct 128² G-in-red-row crop from the same bounded, immutable DNG.
    /// Never runs a full raster walk or reads a Core Image result.
    static func sfrPatch(_ data: Data, checkActive: () throws -> Void = {}) throws -> SlantedEdgeSFR.Patch {
        try sfrFieldPatch(data, field: .center, checkActive: checkActive).patch
    }

    static func sfrFieldPatch(_ data: Data, field: NativeSfrField,
                              checkActive: () throws -> Void = {}) throws -> FieldPatch {
        try readSfrPatch(data, field: field, requireUnsigned16Storage: true, checkActive: checkActive)
    }

    #if DEBUG
    // A reader-only parity check, not a supported Files/UI profile. On the
    // tested Apple route these packed fixtures reported extent but blank pixels.
    static func sfrPackedReaderControl(_ data: Data) throws -> SlantedEdgeSFR.Patch {
        try readSfrPatch(data, field: .center, requireUnsigned16Storage: false, checkActive: {}).patch
    }
    #endif

    private static func readSfrPatch(
        _ data: Data, field: NativeSfrField, requireUnsigned16Storage: Bool, checkActive: () throws -> Void
    ) throws -> FieldPatch {
        do {
            return try withPlane(data, checkActive:checkActive, forSfr:true) { reader,p in
                // Direct indexing is only for uncompressed source bytes.
                guard !p.isLosslessSOF3,!requireUnsigned16Storage || p.bitDepth==16
                else {throw SlantedEdgeSFR.Refusal.source}
                let roi=try edgeROI(p, field: field)
                let side=roi.width,sx=roi.sampleX,sy=roi.sampleY
                var words=[UInt16]()
                words.reserveCapacity(side*side)
                for j in 0..<side {
                    try checkActive()
                    let pixelY=sy+2*j
                    let row=p.strips[pixelY/p.stripRows].lowerBound+(pixelY%p.stripRows)*p.rowBytes
                    for i in 0..<side {
                        let q=reader.uncompressedCode(row:row,x:sx+2*i,bits:p.bitDepth)
                        guard Double(q)>roi.black,Int(q)<roi.white else {throw SlantedEdgeSFR.Refusal.levels}
                        words.append(q)
                    }
                }
                try checkActive()
                return FieldPatch(patch: .init(roi: roi, words: words), area: fieldArea(p))
            }
        } catch is Unavailable {
            throw SlantedEdgeSFR.Refusal.source
        }
    }

    #if DEBUG
    // Independent QA can compare the actual bit stream in row order. Production
    // statistics use the same walker, without ever materializing a mosaic.
    static func visitActiveCodes(_ data: Data, visitor: (UInt16) throws -> Void) throws {
        try withPlane(data, checkActive: {}) { reader, layout in
            try reader.walk(layout, checkActive: {}) { _, code in try visitor(code) }
        }
    }
    #endif

    private static func withPlane<T>(
        _ data: Data, checkActive: () throws -> Void, forSfr:Bool=false, _ body: (Reader, Layout) throws -> T
    ) throws -> T {
        try checkActive()
        guard (16...(160 * 1024 * 1024)).contains(data.count) else { throw Unavailable.storage }
        return try data.withUnsafeBytes { (bytes: UnsafeRawBufferPointer) in
            let reader = try Reader(bytes)
            return try body(reader, reader.layout(checkActive:checkActive,forSfr:forSfr))
        }
    }

    private struct Tag {
        let type, count, start: Int
    }
    private struct Directory {
        let fields: [Int: Tag]
        let occupied: [Range<Int>]
        let next: Int
    }

    private struct Reader {
        let bytes: UnsafeRawBufferPointer
        let littleEndian: Bool
        init(_ bytes: UnsafeRawBufferPointer) throws {
            self.bytes = bytes
            if bytes[0] == 0x49 && bytes[1] == 0x49 { littleEndian = true }
            else if bytes[0] == 0x4D && bytes[1] == 0x4D { littleEndian = false }
            else { throw Unavailable.source }
            guard u16(2) == 42 else { throw Unavailable.source }
        }
        func u16(_ at: Int) -> Int {
            let v = bytes.loadUnaligned(fromByteOffset: at, as: UInt16.self)
            return Int(littleEndian ? UInt16(littleEndian: v) : UInt16(bigEndian: v))
        }
        func u32(_ at: Int) -> Int {
            let v = bytes.loadUnaligned(fromByteOffset: at, as: UInt32.self)
            return Int(littleEndian ? UInt32(littleEndian: v) : UInt32(bigEndian: v))
        }
        func region(_ at: Int, _ length: Int) throws -> Range<Int> {
            guard at >= 0, length >= 0, at <= bytes.count, length <= bytes.count - at else {
                throw Unavailable.storage
            }
            return at..<(at + length)
        }

        func directory(_ at: Int, checkActive: () throws -> Void) throws -> Directory {
            guard at >= 8 else { throw Unavailable.storage }
            _ = try region(at, 2)
            let count = u16(at)
            guard (1...4096).contains(count) else { throw Unavailable.storage }
            let loc = try region(at, 2 + 12 * count + 4)
            var fields = [Int: Tag]()
            var occupied = [loc]
            for i in 0..<count {
                if i % 64 == 0 { try checkActive() }
                let pos = at + 2 + 12 * i
                let key = u16(pos), type = u16(pos + 2), n = u32(pos + 4)
                let item: Int
                switch type {
                case 1,2,6,7: item = 1
                case 3,8: item = 2
                case 4,9,11,13: item = 4
                case 5,10,12: item = 8
                default: throw Unavailable.storage
                }
                guard n > 0, n <= bytes.count / item, fields[key] == nil else { throw Unavailable.storage }
                let size = n * item
                let pointer = size <= 4 ? pos + 8 : u32(pos + 8)
                guard pointer >= 8 else { throw Unavailable.storage }
                let entry = try region(pointer, size)
                if size > 4 { occupied.append(entry) }
                fields[key] = Tag(type: type, count: n, start: pointer)
            }
            return Directory(fields: fields, occupied: occupied, next: u32(loc.upperBound - 4))
        }

        func integral(_ t: Tag, _ i: Int) -> Int {
            switch t.type {
            case 1: return Int(bytes[t.start + i])
            case 3: return u16(t.start + 2*i)
            default: return u32(t.start + 4*i) // Caller explicitly checks allowed types.
            }
        }
        func fraction(_ t: Tag, _ i: Int) throws -> Double {
            let p=t.start + 8*i
            let d=u32(p + 4)
            guard d > 0 else { throw Unavailable.declaredLevels }
            return Double(u32(p)) / Double(d)
        }

        func hasProcessedMarker(_ fields: [Int: Tag]) -> Bool {
            for key in [270, 272, 305, 50708] {
                guard let t=fields[key], t.type==2 else { continue }
                // Long descriptions need not be asserted as native.
                if t.count>256 { return true }
                let desc=String(decoding:bytes[t.start..<(t.start+t.count)],as:UTF8.self).lowercased()
                if ["burst","stack","hdr","proraw","multi-frame","multiframe","pixel shift","computational"]
                    .contains(where:{desc.contains($0)}) || (key==305 && desc.hasPrefix("silverlab ")) {return true}
            }
            return false
        }

        func layout(checkActive: () throws -> Void, forSfr:Bool) throws -> Layout {
            let d=try directory(u32(4),checkActive:checkActive)
            let f=d.fields
            guard d.next==0, f[330]==nil, !hasProcessedMarker(f) else { throw Unavailable.source }
            var occupied=d.occupied
            occupied.append(0..<8)
            var exifFields: [Int:Tag] = [:]
            if let exif=f[34665] {
                guard [4,13].contains(exif.type),exif.count==1 else { throw Unavailable.source }
                let local=try directory(integral(exif,0),checkActive:checkActive)
                guard local.next==0,!hasProcessedMarker(local.fields),
                      ![256,257,258,262,273,279,330,33422,50713,50714,50717,50829].contains(where:{local.fields[$0] != nil})
                else { throw Unavailable.source }
                if forSfr && local.occupied.contains(where:{e in occupied.contains(where:{e.overlaps($0)})}) {
                    throw Unavailable.source
                }
                exifFields=local.fields
                occupied.append(contentsOf:local.occupied)
            }
            func tag(_ k:Int,_ n:Int,_ types:[Int],_ reason:Unavailable)throws->Tag {
                guard let t=f[k], t.count==n, types.contains(t.type) else { throw reason }
                return t
            }
            func scalar(_ k:Int,_ types:[Int],_ reason:Unavailable)throws->Int {
                integral(try tag(k,1,types,reason),0)
            }
            func oneWhenPresent(_ k:Int)throws {
                if f[k] != nil {
                    guard try scalar(k,[3],.storage)==1 else { throw Unavailable.storage }
                }
            }

            let version=try tag(50706,4,[1],.source)
            guard integral(version,0)==1 else { throw Unavailable.source }
            guard try scalar(262,[3],.source)==32803, try scalar(277,[3],.source)==1
            else { throw Unavailable.source }
            let compression=try scalar(259,[3],.storage)
            guard [1,7].contains(compression), ![322,323,324,325].contains(where:{f[$0] != nil})
            else { throw Unavailable.storage }
            let sof3=(compression==7)
            if forSfr {
                // Tighter eligibility only for the SFR ROI, not the RAW histogram.
                let special=[255,288,289,347,50712,50715,50716,50974,50975,51008,51009,51022,51182,52547,52548]
                if special.contains(where:{f[$0] != nil}) {throw Unavailable.transform}
                if f[254] != nil {
                    guard try scalar(254,[4],.source)==0 else {throw Unavailable.source}
                }
                if f[50718] != nil {
                    let scale=try tag(50718,2,[5],.transform)
                    for i in 0..<2 {
                        let v=scale.start+8*i
                        guard u32(v)>0,u32(v)==u32(v+4) else {throw Unavailable.transform}
                    }
                }
                let nr=try tag(50935,1,[5],.transform)
                guard u32(nr.start)==0,u32(nr.start+4)>0 else {throw Unavailable.transform}
                let conflicting=Set(special+[254,256,257,258,259,262,273,277,278,279,330,33422,
                    34665,50706,50713,50714,50717,50718,50829,50935])
                if conflicting.contains(where:{exifFields[$0] != nil}) {throw Unavailable.source}
            }
            if sof3 {
                guard bytes.count <= 128*1024*1024, integral(version,1)>=1, f[347]==nil
                else {throw Unavailable.storage}
                if f[254] != nil {
                    guard try scalar(254,[4],.source)==0 else {throw Unavailable.source}
                }
                if [50974,50975,52547].contains(where:{f[$0] != nil}) {throw Unavailable.transform}
                if [254,259,278,322,323,324,325,347,50706,50974,50975,52547,51008,51009,51022]
                    .contains(where:{exifFields[$0] != nil}) {throw Unavailable.source}
            }
            try oneWhenPresent(266);try oneWhenPresent(284);try oneWhenPresent(317);try oneWhenPresent(339)
            let w=try scalar(256,[3,4],.storage), h=try scalar(257,[3,4],.storage)
            guard (2...32768).contains(w),(2...32768).contains(h),w*h<=60_000_000
            else { throw Unavailable.storage }
            let bits=try scalar(258,[3],.storage)
            guard [10,12,14,16].contains(bits), !sof3 || bits==12 || bits==16
            else { throw Unavailable.storage }

            let rows=try scalar(278,[3,4],.storage)
            guard rows>=1 else { throw Unavailable.storage }
            let n=(h-1)/rows+1
            guard !sof3 || n==1 else {throw Unavailable.storage}
            let offsets=try tag(273,n,[3,4],.storage)
            let sizes=try tag(279,n,[3,4],.storage)
            let rowBytes=(w*bits+7)/8
            var strips=[Range<Int>]()
            strips.reserveCapacity(n)
            for i in 0..<n {
                if i%64==0 { try checkActive() }
                let off=integral(offsets,i),size=integral(sizes,i)
                guard off>=8, sof3 ? size>=4 : size==rowBytes*min(rows,h-i*rows)
                else { throw Unavailable.storage }
                strips.append(try region(off,size))
            }
            let sorted=strips.sorted{$0.lowerBound<$1.lowerBound}
            for i in 1..<sorted.count {
                if sorted[i].lowerBound<sorted[i-1].upperBound { throw Unavailable.storage }
            }
            for place in occupied {
                var left=0,right=sorted.count
                while left<right {
                    let mid=(left+right)/2
                    if sorted[mid].upperBound<=place.lowerBound { left=mid+1 } else { right=mid }
                }
                if left<sorted.count && sorted[left].lowerBound<place.upperBound {throw Unavailable.storage}
            }

            let cfaSize=try tag(33421,2,[3],.cfa)
            guard integral(cfaSize,0)==2,integral(cfaSize,1)==2 else { throw Unavailable.cfa }
            if f[50711] != nil {
                guard try scalar(50711,[3],.cfa)==1 else {throw Unavailable.cfa}
            }
            if f[50710] != nil {
                let map=try tag(50710,3,[1],.cfa)
                guard (0..<3).allSatisfy({integral(map,$0)==$0}) else { throw Unavailable.cfa }
            }
            let pattern=try tag(33422,4,[1],.cfa)
            let cfa:[Site]
            switch (0..<4).map({integral(pattern,$0)}) {
            case [0,1,1,2]: cfa=[.red,.greenRed,.greenBlue,.blue]
            case [1,0,2,1]: cfa=[.greenRed,.red,.blue,.greenBlue]
            case [1,2,0,1]: cfa=[.greenBlue,.blue,.red,.greenRed]
            case [2,1,1,0]: cfa=[.blue,.greenBlue,.greenRed,.red]
            default: throw Unavailable.cfa
            }

            if f[50830] != nil {throw Unavailable.activeArea}
            let area:RepeatingArea
            if f[50829] != nil {
                let a=try tag(50829,4,[3,4],.activeArea)
                area=RepeatingArea(top:integral(a,0),left:integral(a,1),
                                   bottom:integral(a,2),right:integral(a,3))
            } else {
                area=RepeatingArea(top:0,left:0,bottom:h,right:w)
            }
            guard area.top%2==0,area.left%2==0,area.right<=w,area.bottom<=h,
                  area.width>=2,area.height>=2 else {throw Unavailable.activeArea}
            if [50715,50716,51008,51009,51022].contains(where:{f[$0] != nil}) {throw Unavailable.transform}
            if f[50935] != nil {
                // A known noise-reduced Bayer source is outside this conservative pilot.
                let nr=try tag(50935,1,[5],.transform)
                if u32(nr.start)>0 {throw Unavailable.transform}
            }
            let maxCode=(1<<bits)-1
            if f[50712] != nil {
                let linear=try tag(50712,maxCode+1,[3],.transform)
                for i in 0...maxCode {
                    if i%4096==0 {try checkActive()}
                    guard integral(linear,i)==i else {throw Unavailable.transform}
                }
            }
            let blackCount:Int
            if f[50713] != nil {
                let dim=try tag(50713,2,[3],.declaredLevels)
                let (a,b)=(integral(dim,0),integral(dim,1))
                if a==1 && b==1 {blackCount=1}
                else if a==2 && b==2 {blackCount=4}
                else {throw Unavailable.declaredLevels}
            } else {blackCount=1}
            let bl=try tag(50714,blackCount,[3,4,5],.declaredLevels)
            let black=try (0..<4).map { i -> Double in
                let n=i%blackCount
                return bl.type==5 ? try fraction(bl,n) : Double(integral(bl,n))
            }
            let white=try scalar(50717,[3,4],.declaredLevels)
            guard (1...maxCode).contains(white), black.allSatisfy({$0.isFinite && $0>=0 && $0<Double(white)})
            else {throw Unavailable.declaredLevels}
            var limit:Double?
            if f[50734] != nil {
                let t=try fraction(tag(50734,1,[5],.declaredLevels),0)
                guard t>0,t<=1 else {throw Unavailable.declaredLevels}
                limit=t
            }
            if forSfr {
                guard white>=256,limit.map({$0<1}) != true else {throw Unavailable.declaredLevels}
            }
            return Layout(mosaicWidth:w,mosaicHeight:h,bitDepth:bits,stripRows:rows,rowBytes:rowBytes,
                          isLosslessSOF3:sof3,strips:strips,area:area,cfa:cfa,black:black,white:white,linearResponseLimit:limit)
        }

        func uncompressedCode(row: Int, x: Int, bits: Int) -> UInt16 {
            if bits==16 {return UInt16(u16(row+2*x))}
            return packedCode(row:row,x:x,bits:bits,mask:(1<<bits)-1)
        }

        @inline(__always)
        func packedCode(row:Int,x:Int,bits:Int,mask:Int)->UInt16 {
            // TIFF/DNG packed strips restart byte-aligned and MSB first each row.
            let start=x*bits
            let spill=(start&7)+bits
            let addr=row+(start>>3)
            var word=(Int(bytes[addr])<<8)|Int(bytes[addr+1])
            let capacity:Int
            if spill>16 {word=(word<<8)|Int(bytes[addr+2]);capacity=24}
            else {capacity=16}
            return UInt16((word>>(capacity-spill))&mask)
        }

        func walk(_ p: Layout, checkActive: () throws -> Void, onStrictWalk: (() -> Void)? = nil,
                  visit: (Int, UInt16) throws -> Void) throws {
            let a=p.area
            if p.isLosslessSOF3 {
                try walkLossless(p,checkActive:checkActive,onStrictWalk:onStrictWalk) { x,y,code in
                    try visit((y&1)*2+(x&1),code)
                }
                return
            }
            let bits=p.bitDepth
            let mask=(1<<bits)-1
            for y in a.top..<a.bottom {
                try checkActive()
                let row=p.strips[y/p.stripRows].lowerBound + (y%p.stripRows)*p.rowBytes
                let phase=(y&1)*2
                if bits==16 {
                    for x in a.left..<a.right {
                        try visit(phase+(x&1),UInt16(u16(row+2*x)))
                    }
                } else {
                    for x in a.left..<a.right {
                        try visit(phase+(x&1),packedCode(row:row,x:x,bits:bits,mask:mask))
                    }
                }
            }
        }
        func walkLossless(_ p:Layout, checkActive:() throws -> Void, onStrictWalk: (() -> Void)? = nil,
                          visit:(Int,Int,UInt16) throws -> Void)throws {
            let a=p.area
            do {
                onStrictWalk?()
                try StrictBayerSOF3.walk(bytes,strip:p.strips[0],width:p.mosaicWidth,height:p.mosaicHeight,
                                         precision:p.bitDepth,checkActive:checkActive) { x,y,code in
                    if x>=a.left && x<a.right && y>=a.top && y<a.bottom {try visit(x,y,code)}
                }
            } catch is StrictBayerSOF3.Failure {
                throw Unavailable.storage
            }
        }
    }
}

struct VerifiedLosslessEdge: Sendable {
    fileprivate let captureID: UUID
    fileprivate let field: NativeSfrField
    fileprivate let value: BayerCodeLevels.FieldPatch
}

struct VerifiedLosslessFields: Sendable {
    fileprivate let captureID: UUID
    fileprivate let fields: [NativeSfrField: Result<BayerCodeLevels.FieldPatch, SlantedEdgeSFR.Refusal>]

    func edge(_ field: NativeSfrField) -> Result<VerifiedLosslessEdge, SlantedEdgeSFR.Refusal> {
        (fields[field] ?? .failure(.source)).map {
            VerifiedLosslessEdge(captureID: captureID, field: field, value: $0)
        }
    }
}

struct MeasuredSfrField: Sendable {
    let measurement: SlantedEdgeSFR.Measurement
    let area: BayerCodeLevels.FieldArea
}

struct LoadedRawCodePanel: Sendable {
    let levels: BayerCodeLevels.Report
    let losslessFields: VerifiedLosslessFields?
    let densityPatch: VerifiedRawDensityPatch?
    var losslessEdge: Result<VerifiedLosslessEdge, SlantedEdgeSFR.Refusal>? {
        losslessFields?.edge(.center)
    }
    #if DEBUG
    var strictWalks = 0
    var bankWrites = 0
    #endif
}

struct RawCodeLevelsRequest: Identifiable, Sendable {
    let id: UUID
    let filesDng: Data?

    func analyze() async throws -> BayerCodeLevels.Report {
        try Task.checkCancellation()
        guard let data=filesDng else { throw BayerCodeLevels.Unavailable.source }
        let worker=Task.detached(priority:.userInitiated) {
            try BayerCodeLevels.analyze(data,checkActive:{try Task.checkCancellation()})
        }
        let report=try await withTaskCancellationHandler(operation:{try await worker.value},
                                                          onCancel:{worker.cancel()})
        try Task.checkCancellation()
        return report
    }
    var waitingForLosslessEdge:Bool {filesDng.map(BayerCodeLevels.hasLosslessHeader) ?? false}

    func analyzePanel(densityRegion: RawDensityRegion? = nil) async throws -> LoadedRawCodePanel {
        try Task.checkCancellation()
        guard let data=filesDng else {throw BayerCodeLevels.Unavailable.source}
        let worker=Task.detached(priority:.userInitiated) {
            try BayerCodeLevels.analyzePanel(data,densityRegion:densityRegion,checkActive:{try Task.checkCancellation()})
        }
        let value=try await withTaskCancellationHandler(operation:{try await worker.value},onCancel:{worker.cancel()})
        try Task.checkCancellation()
        let proof: VerifiedRawDensityPatch?
        if let r=densityRegion,let words=value.densityWords {
            proof=VerifiedRawDensityPatch(captureID:id,region:r,words:words)
        } else {proof=nil}
        var panel = LoadedRawCodePanel(levels: value.levels, losslessFields: value.losslessFields.map {
            VerifiedLosslessFields(captureID: id, fields: $0)
        }, densityPatch:proof)
        #if DEBUG
        panel.strictWalks = value.strictWalks
        panel.bankWrites = value.bankWrites
        #endif
        return panel
    }

    func analyzeSlantedEdge(proof: VerifiedLosslessEdge? = nil) async throws -> SlantedEdgeSFR.Measurement {
        try await analyzeSlantedField(.center, proof: proof).measurement
    }

    func analyzeSlantedField(_ field: NativeSfrField, proof: VerifiedLosslessEdge? = nil) async throws -> MeasuredSfrField {
        try Task.checkCancellation()
        guard let data = filesDng, proof.map({ $0.captureID == id && $0.field == field }) ?? true
        else { throw SlantedEdgeSFR.Refusal.source }
        let worker = Task.detached(priority: .userInitiated) {
            let cancel = { try Task.checkCancellation() }
            let value: BayerCodeLevels.FieldPatch
            if let proof { value = proof.value }
            else { value = try BayerCodeLevels.sfrFieldPatch(data, field: field, checkActive: cancel) }
            return MeasuredSfrField(measurement: try SlantedEdgeSFR.measure(value.patch, checkActive: cancel),
                                    area: value.area)
        }
        let outcome = try await withTaskCancellationHandler(operation: { try await worker.value },
                                                            onCancel: { worker.cancel() })
        try Task.checkCancellation()
        return outcome
    }
}
