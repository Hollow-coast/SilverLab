import Foundation

/// Odd-aware, native single-site D(x). No preview, tone curve or scanner calibration.
enum DngDensityProfile {
    static let side = 64, step = 2, stripSites = 8
    static let stripSensorWidth = stripSites * step
    private static let sensorWindow = side * step
    private static let perStrip = side * stripSites

    enum Role: String, CaseIterable, Sendable { case negative, open, dark }
    enum Problem: String, Sendable { case clipped, duplicate, range, weakOpen, weakNegative }
    struct Refusal: Error, Sendable {
        let problem: Problem
        let band: Int?
        let role: Role?

        init(_ problem: Problem, band: Int? = nil, role: Role? = nil) {
            self.problem = problem
            self.band = band
            self.role = role
        }
    }
    typealias Region = RawDensityRegion
    private static let oddOriginalMaximumPixels = 12_000_000
    struct Band: Codable, Sendable {
        let index, firstX: Int
        let signalDn, openDn, transmission, density: Double
    }
    struct Report: Codable, Sendable { let region: Region; let bands: [Band] }

    private static func withOwned<T>(_ data: Data, _ use: (PtcReadAt) throws -> T) throws -> T {
        try data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            let owned = PtcReadAt(size: raw.count) { offset, out in
                guard let dst = out.baseAddress, let src = raw.baseAddress else { throw PtcRefusal.storage }
                dst.copyMemory(from: src.advanced(by: offset), byteCount: out.count)
            }
            // Synchronous scope only: neither source nor layout with a callback escapes.
            return try use(owned)
        }
    }

    private static func matching(_ a: PtcDngReader.Layout, _ b: PtcDngReader.Layout) throws {
        let p = a.metadata, q = b.metadata
        guard p.make == q.make, p.model == q.model, p.uniqueModel == q.uniqueModel else { throw PtcRefusal.identity }
        guard p.iso == q.iso else { throw PtcRefusal.iso }
        guard p.shutter == q.shutter else { throw PtcRefusal.exposure }
        guard p.orientation == q.orientation else { throw PtcRefusal.orientation }
        guard p.width == q.width, p.height == q.height, p.active == q.active else { throw PtcRefusal.geometry }
        guard p.cfa == q.cfa else { throw PtcRefusal.cfa }
        guard p.black == q.black, p.white == q.white else { throw PtcRefusal.levels }
        guard a.scanMode != nil, a.scanMode == b.scanMode else { throw PtcRefusal.processing }
    }

    private static func region(_ metadata: PtcDngReader.Metadata) throws -> Region {
        let a = metadata.active
        guard a.width >= sensorWindow, a.height >= sensorWindow else { throw PtcRefusal.tooSmall }
        let site: Int
        switch metadata.cfa {
        case .rggb: site = 1
        case .grbg: site = 0
        case .gbrg: site = 3
        case .bggr: site = 2
        }
        // DNG CFA and BlackLevel patterns are anchored to ActiveArea, including
        // an odd origin. EXIF and rendered dimensions never enter this step.
        let x = ((a.width - sensorWindow) / 2) & ~1
        let y = ((a.height - sensorWindow) / 2) & ~1
        return Region(firstX: a.left + x + site % 2, firstY: a.top + y + site / 2)
    }

    private static func extract(
        _ source: PtcReadAt, _ layout: PtcDngReader.Layout, _ r: Region,
        row: inout [UInt8], check: () throws -> Void
    ) throws -> [UInt16] {
        var words = [UInt16]()
        words.reserveCapacity(side * side)
        for y in 0..<side {
            try check()
            let off = layout.rowStart(r.firstY + step*y) + 2*r.firstX
            try row.withUnsafeMutableBytes { (out: UnsafeMutableRawBufferPointer) in try source.read(off,out) }
            for x in 0..<side {
                let at = x * step * 2
                let a = UInt16(row[at]), b = UInt16(row[at+1])
                words.append(layout.littleEndian ? a | (b << 8) : (a << 8) | b)
            }
        }
        return words
    }

    private static func hasOddOrigin(_ m: PtcDngReader.Metadata) -> Bool {
        ((m.active.left | m.active.top) & 1) != 0
    }

    private static func verifyOddSize(_ m: PtcDngReader.Metadata) throws {
        guard m.height <= oddOriginalMaximumPixels/m.width else { throw PtcRefusal.storage }
    }

    /// Returns the even crop for the already-scheduled panel witness. Odd
    /// originals have no histogram witness, and are only decoded on demand.
    static func panelRegion(_ owned: Data, check: () throws -> Void = {}) throws -> Region? {
        try withOwned(owned) {
            let p=try PtcDngReader.readDensity($0,check:check)
            guard p.densitySOF3 != nil else { throw PtcRefusal.storage }
            let r=try region(p.metadata)
            if hasOddOrigin(p.metadata) {
                try verifyOddSize(p.metadata)
                return nil
            }
            return r
        }
    }

    private struct Collector {
        let region: Region
        private var words = [UInt16](repeating:0,count:side*side)
        private var count = 0

        init(_ r: Region) { region=r }
        mutating func add(_ x:Int,_ y:Int,_ code:UInt16) {
            let dy=y-region.firstY
            guard (0..<sensorWindow).contains(dy),dy&1==0 else { return }
            let dx=x-region.firstX
            guard (0..<sensorWindow).contains(dx),dx&1==0 else { return }
            words[(dy/2)*side+dx/2]=code
            count+=1
        }
        func exact() throws -> [UInt16] {
            guard count==words.count else {throw PtcRefusal.storage}
            return words
        }
    }

    private static func extractSOF3(_ p: PtcDngReader.Layout,_ r: Region,
                                    walk: (PtcDngReader.DensitySOF3,(Int,Int,UInt16) throws -> Void) throws -> Void,
                                    check: () throws -> Void) throws -> [UInt16] {
        guard let wire=p.densitySOF3 else {throw PtcRefusal.storage}
        var c=Collector(r)
        do { try walk(wire) { c.add($0,$1,$2) } }
        catch is StrictBayerSOF3.Failure {throw PtcRefusal.storage}
        try check()
        return try c.exact()
    }

    static func evaluate(_ owned: Data, open: PtcReadAt, dark: PtcReadAt,
                         captureID: UUID? = nil, proof: VerifiedRawDensityPatch? = nil,
                         check: () throws -> Void = {}) throws -> Report {
        let (r,white,n,o,b) = try readTriplet(owned,open:open,dark:dark,captureID:captureID,proof:proof,check:check)
        return try fromCodes(r,white:white,negative:n,open:o,dark:b,check:check)
    }

    // Kept synchronous to keep the input borrow/FDs inside the coordinated scope.
    private static func readTriplet(_ owned: Data, open: PtcReadAt, dark: PtcReadAt,
                                    captureID: UUID?, proof: VerifiedRawDensityPatch?, check: () throws -> Void) throws -> (Region,Int,[UInt16],[UInt16],[UInt16]) {
        try withOwned(owned) { negative in
            let n = try PtcDngReader.readDensity(negative,check:check)
            let o = try PtcDngReader.readDensity(open,check:check)
            let b = try PtcDngReader.readDensity(dark,check:check)
            try matching(n,o)
            try matching(n,b)
            let r = try region(n.metadata)
            var row = [UInt8](repeating:0,count:2 * (sensorWindow-1))
            let N: [UInt16]
            if n.densitySOF3 != nil {
                if hasOddOrigin(n.metadata) {
                    guard proof==nil else {throw PtcRefusal.source}
                    try verifyOddSize(n.metadata)
                    N=try extractSOF3(n,r,walk:{ wire,visit in
                        try owned.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
                            try StrictBayerSOF3.walk(raw,strip:wire.strip,width:n.metadata.width,
                                height:n.metadata.height,precision:wire.precision,checkActive:check,visit:visit)
                        }
                    },check:check)
                } else {
                    guard let proof else {throw PtcRefusal.storage}
                    guard proof.captureID==captureID,proof.region==r,proof.words.count==side*side
                    else {throw PtcRefusal.source}
                    N=proof.words
                }
            } else {
                guard proof==nil else {throw PtcRefusal.source}
                N=try extract(negative,n,r,row:&row,check:check)
            }
            var cache = [UInt8](), rows = [Int32]()
            func reference(_ source: PtcReadAt,_ p: PtcDngReader.Layout) throws -> [UInt16] {
                if p.densitySOF3==nil {return try extract(source,p,r,row:&row,check:check)}
                return try extractSOF3(p,r,walk:{ wire,visit in
                    try StrictBayerSOF3.walkPositional(source,strip:wire.strip,width:p.metadata.width,
                        height:p.metadata.height,precision:wire.precision,cache:&cache,rows:&rows,
                        checkActive:check,visit:visit)
                },check:check)
            }
            let O=try reference(open,o)
            let B=try reference(dark,b)
            try check()
            return (r,n.metadata.white,N,O,B)
        }
    }

    static func fromCodes(_ r: Region, white: Int, negative n: [UInt16], open o: [UInt16], dark b: [UInt16],
                          check: () throws -> Void = {}) throws -> Report {
        try check()
        guard (1...65535).contains(white), [n,o,b].allSatisfy({$0.count == side*side})
        else { throw PtcRefusal.storage }
        guard n != o, n != b, o != b else { throw Refusal(.duplicate) }
        let entries = [n,o,b]
        var result: [Band] = []
        for k in 0..<(side/stripSites) {
            try check()
            var sums = [Int64](repeating:0,count:3)
            for y in 0..<side {
                try check()
                for x in k*stripSites..<(k+1)*stripSites {
                    let i = y*side+x
                    for j in 0..<3 {
                        let q = entries[j][i]
                        guard Int(q) < white else { throw Refusal(.clipped,band:k+1,role:Role.allCases[j]) }
                        sums[j] += Int64(q)
                    }
                }
            }
            let N = sums[0]-sums[2], O = sums[1]-sums[2]
            guard N > 0, O > 0, N <= O else { throw Refusal(.range,band:k+1) }
            // M27 fixed engineering DN floors (not an equipment SNR claim).
            guard O >= Int64(32*perStrip) else { throw Refusal(.weakOpen,band:k+1) }
            guard N >= Int64(8*perStrip) else { throw Refusal(.weakNegative,band:k+1) }
            let T = Double(N)/Double(O)
            result.append(Band(index:k+1,firstX:r.firstX+k*stripSensorWidth,
                               signalDn:Double(N)/Double(perStrip),openDn:Double(O)/Double(perStrip),
                               transmission:T,density:N==O ? 0 : -log10(T)))
        }
        try check()
        return Report(region:r,bands:result)
    }

    #if DEBUG
    static func probeOriginalWords(_ owned: Data, open: PtcReadAt, dark: PtcReadAt,
                                   captureID: UUID? = nil, proof: VerifiedRawDensityPatch? = nil,
                                   check: () throws -> Void = {}) throws -> (Region,[UInt16],[UInt16],[UInt16]) {
        let (r,_,n,o,b) = try readTriplet(owned,open:open,dark:dark,captureID:captureID,proof:proof,check:check)
        return (r,n,o,b)
    }
    #endif
}
