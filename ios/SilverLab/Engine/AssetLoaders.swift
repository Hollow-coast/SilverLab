import Foundation

// MARK: - SL_LUT3D Binary Loader (MIT _sl & CC BY-SA _sk)

struct OutputLutEntry: Identifiable, Hashable {
    let id: String
    let file: String
    let size: Int
    let referenceFilm: String
    let sourceName: String
    let license: String
}

struct Lut3D {
    let size: Int
    let data: [Float] // red-fastest RGB floats [size^3 * 3]

    func toRgbaFloat16Ready() -> [Float] {
        let count = size * size * size
        var out = [Float](repeating: 1.0, count: count * 4)
        for i in 0..<count {
            out[i * 4] = data[i * 3]
            out[i * 4 + 1] = data[i * 3 + 1]
            out[i * 4 + 2] = data[i * 3 + 2]
            out[i * 4 + 3] = 1.0
        }
        return out
    }
}

final class Lut3DRepository {
    static let shared = Lut3DRepository()
    private(set) var entries: [OutputLutEntry] = []
    private var cache: [String: Lut3D] = [:]

    func loadManifest() {
        guard entries.isEmpty else { return }
        guard let url = Bundle.main.url(forResource: "manifest", withExtension: "json", subdirectory: "assets/outputluts"),
              let raw = try? Data(contentsOf: url),
              let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              let list = json["luts"] as? [[String: Any]] else { return }
        entries = list.compactMap { o in
            guard let id = o["id"] as? String, let file = o["file"] as? String else { return nil }
            return OutputLutEntry(
                id: id,
                file: file,
                size: (o["size"] as? Int) ?? 33,
                referenceFilm: (o["referenceFilm"] as? String) ?? id,
                sourceName: (o["sourceName"] as? String) ?? "OpenSourceLuts",
                license: (o["license"] as? String) ?? "MIT"
            )
        }
    }

    func lut(forId id: String) -> Lut3D? {
        if let hit = cache[id] { return hit }
        loadManifest()
        guard let entry = entries.first(where: { $0.id == id }) else { return nil }
        let base = (entry.file as NSString).deletingPathExtension
        let ext = (entry.file as NSString).pathExtension
        guard let url = Bundle.main.url(forResource: base, withExtension: ext, subdirectory: "assets/outputluts"),
              let data = try? Data(contentsOf: url),
              let decoded = decodeSlLut3D(data) else { return nil }
        cache[id] = decoded
        return decoded
    }

    func decodeSlLut3D(_ data: Data) -> Lut3D? {
        guard data.count >= 28 else { return nil }
        let magic = String(data: data.subdata(in: 0..<8), encoding: .ascii)
        guard magic == "SL_LUT3D" else { return nil }
        let size = Int(data.readUInt32LE(at: 12))
        let flags = data.readUInt32LE(at: 16)
        guard size >= 2 && size <= 129 else { return nil }
        let count = size * size * size * 3
        let isUint16 = (flags & 1) != 0
        var floats = [Float](repeating: 0, count: count)
        if isUint16 {
            guard data.count >= 28 + count * 2 else { return nil }
            data.withUnsafeBytes { ptr in
                let base = ptr.baseAddress!.advanced(by: 28).assumingMemoryBound(to: UInt16.self)
                for i in 0..<count {
                    floats[i] = Float(UInt16(littleEndian: base[i])) / 65535.0
                }
            }
        } else {
            guard data.count >= 28 + count * 4 else { return nil }
            data.withUnsafeBytes { ptr in
                let base = ptr.baseAddress!.advanced(by: 28).assumingMemoryBound(to: Float.self)
                for i in 0..<count { floats[i] = base[i] }
            }
        }
        return Lut3D(size: size, data: floats)
    }
}

// MARK: - SLLT0001 7-EV Latent Spectral + Grain Loader (all 12 stocks)

struct LatentProfile {
    let id: String
    let exposureStops: [Float]
    let exposureTables: [Lut3D]
    let grainGridSize: Int
    let grainTables: [Float]?

    func tableIndex(forEv ev: Float) -> Int {
        guard !exposureStops.isEmpty else { return 0 }
        var best = 0
        var bestDist = abs(ev - exposureStops[0])
        for i in 1..<exposureStops.count {
            let d = abs(ev - exposureStops[i])
            if d < bestDist { bestDist = d; best = i }
        }
        return best
    }

    func sampleMidGrainMatrix(ev: Float) -> [Float]? {
        guard let gt = grainTables, grainGridSize >= 2 else { return nil }
        let stopIdx = tableIndex(forEv: ev)
        let g = grainGridSize
        let mid = g / 2
        let base = ((((mid * g + mid) * g + mid) * exposureStops.count) + stopIdx) * 9
        guard base + 9 <= gt.count else { return nil }
        return Array(gt[base..<(base + 9)])
    }
}

final class LatentProfileRepository {
    static let shared = LatentProfileRepository()
    private(set) var profileIds: [String] = []
    private var cache: [String: LatentProfile] = [:]

    func loadManifest() {
        guard profileIds.isEmpty else { return }
        guard let url = Bundle.main.url(forResource: "manifest", withExtension: "json", subdirectory: "assets/latentprofiles"),
              let raw = try? Data(contentsOf: url),
              let json = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              let list = json["profiles"] as? [[String: Any]] else { return }
        profileIds = list.compactMap { $0["id"] as? String }.sorted()
    }

    func profile(forId id: String) -> LatentProfile? {
        if let hit = cache[id] { return hit }
        loadManifest()
        guard let url = Bundle.main.url(forResource: "film_profile_latent_\(id)", withExtension: "bin", subdirectory: "assets/latentprofiles"),
              let data = try? Data(contentsOf: url),
              let decoded = decodeSllt(id: id, data: data) else { return nil }
        cache[id] = decoded
        return decoded
    }

    private func decodeSllt(id: String, data: Data) -> LatentProfile? {
        guard data.count >= 28 else { return nil }
        guard String(data: data.subdata(in: 0..<8), encoding: .ascii) == "SLLT0001" else { return nil }
        let lutSize = Int(data.readUInt32LE(at: 12))
        let numStops = Int(data.readUInt32LE(at: 16))
        let flags = data.readUInt32LE(at: 20)
        let grainGrid = Int(data.readUInt32LE(at: 24))
        var cursor = 28
        var stops = [Float](repeating: 0, count: numStops)
        for i in 0..<numStops {
            stops[i] = Float(bitPattern: data.readUInt32LE(at: cursor))
            cursor += 4
        }
        let perTable = lutSize * lutSize * lutSize * 3
        var tables: [Lut3D] = []
        tables.reserveCapacity(numStops)
        data.withUnsafeBytes { ptr in
            for _ in 0..<numStops {
                var arr = [Float](repeating: 0, count: perTable)
                let base = ptr.baseAddress!.advanced(by: cursor).assumingMemoryBound(to: UInt16.self)
                for i in 0..<perTable {
                    arr[i] = Float(UInt16(littleEndian: base[i])) / 65535.0
                }
                tables.append(Lut3D(size: lutSize, data: arr))
                cursor += perTable * 2
            }
        }
        var grainFloats: [Float]? = nil
        if (flags & 1) != 0 && grainGrid > 0 {
            let gCount = grainGrid * grainGrid * grainGrid * numStops * 9
            if data.count >= cursor + gCount * 4 {
                var gArr = [Float](repeating: 0, count: gCount)
                data.withUnsafeBytes { ptr in
                    let base = ptr.baseAddress!.advanced(by: cursor).assumingMemoryBound(to: Float.self)
                    for i in 0..<gCount { gArr[i] = base[i] }
                }
                grainFloats = gArr
            }
        }
        return LatentProfile(id: id, exposureStops: stops, exposureTables: tables, grainGridSize: grainGrid, grainTables: grainFloats)
    }
}

private extension Data {
    func readUInt32LE(at offset: Int) -> UInt32 {
        withUnsafeBytes { ptr in
            let b = ptr.baseAddress!.advanced(by: offset).assumingMemoryBound(to: UInt8.self)
            return UInt32(b[0]) | (UInt32(b[1]) << 8) | (UInt32(b[2]) << 16) | (UInt32(b[3]) << 24)
        }
    }
}
