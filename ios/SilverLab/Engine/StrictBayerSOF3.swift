import Foundation

/// Bounded, self-contained JPEG SOF3 reader for the RAW-reported DN diagnostic.
/// T.81 A.5 / Annex B,C,H. This has no bridge to Core Image or image rendering.
enum StrictBayerSOF3 {
    enum Failure: Error { case bounds, marker, frame, table, scan, entropy, range, end }

    private protocol StripBytes {
        var limit: Int { get }
        func byte(_ index: Int) throws -> UInt8
    }

    private struct DirectBytes: StripBytes {
        let raw: UnsafeRawBufferPointer
        var limit: Int { raw.count }
        @inline(__always) func byte(_ index: Int) -> UInt8 { raw[index] }
    }

    static let positionalCapacity = 32 * 1024

    // One reusable scratch window across the two coordinated reference
    // descriptors. Its pointer and read closure never leave this walk.
    private final class PositionalBytes: StripBytes {
        let source: PtcReadAt
        let base, limit: Int
        let cache: UnsafeMutableRawBufferPointer
        let check: () throws -> Void
        private var start = -1, end = -1, lookBehindAt = -1
        private var lookBehind: UInt8 = 0

        init(_ source: PtcReadAt, strip: Range<Int>, cache: UnsafeMutableRawBufferPointer,
             check: @escaping () throws -> Void) {
            self.source=source; base=strip.lowerBound; limit=strip.count; self.cache=cache; self.check=check
        }

        func byte(_ index: Int) throws -> UInt8 {
            if index == lookBehindAt, index >= 0 { return lookBehind }
            if index < start || index >= end {
                try check()
                guard index >= 0, index < limit else { throw Failure.bounds }
                let aligned = index & ~(StrictBayerSOF3.positionalCapacity-1)
                let n = min(cache.count,limit-aligned)
                // Entropy peeks past FF when checking stuffing then may read
                // that FF again during EOI. Do not fetch the previous block twice.
                let previous = aligned-1
                lookBehindAt = previous >= start && previous < end ? previous : -1
                if lookBehindAt >= 0 { lookBehind = cache[previous-start] }
                try source.read(base+aligned,UnsafeMutableRawBufferPointer(start:cache.baseAddress,count:n))
                start=aligned; end=aligned+n
                try check()
            }
            return cache[index-start]
        }
    }

    static func walk(
        _ bytes: UnsafeRawBufferPointer, strip: Range<Int>, width: Int, height: Int, precision: Int,
        checkActive: () throws -> Void, visit: (Int, Int, UInt16) throws -> Void
    ) throws {
        var rows = [Int32]()
        try walkBytes(DirectBytes(raw:bytes),strip:strip,width:width,height:height,precision:precision,
                      rows:&rows,checkActive:checkActive,visit:visit)
    }

    static func walkPositional(
        _ source: PtcReadAt, strip: Range<Int>, width: Int, height: Int, precision: Int,
        cache: inout [UInt8], rows: inout [Int32], checkActive: () throws -> Void,
        visit: (Int, Int, UInt16) throws -> Void
    ) throws {
        _ = try source.region(strip.lowerBound,strip.count)
        if cache.count != positionalCapacity { cache = [UInt8](repeating:0,count:positionalCapacity) }
        try withoutActuallyEscaping(checkActive) { check in
            try cache.withUnsafeMutableBytes { (out: UnsafeMutableRawBufferPointer) in
                let window = PositionalBytes(source,strip:strip,cache:out,check:check)
                try walkBytes(window,strip:0..<strip.count,width:width,height:height,precision:precision,
                              rows:&rows,checkActive:check,visit:visit)
            }
        }
    }

    private static func walkBytes<Input: StripBytes>(
        _ bytes: Input, strip: Range<Int>, width: Int, height: Int, precision: Int, rows: inout [Int32],
        checkActive: () throws -> Void, visit: (Int, Int, UInt16) throws -> Void
    ) throws {
        guard strip.lowerBound >= 0, strip.upperBound <= bytes.limit, strip.count >= 4,
              (2...32768).contains(width), (1...32768).contains(height), width*height <= 60_000_000,
              precision == 12 || precision == 16
        else { throw Failure.bounds }
        var pos = strip.lowerBound
        let end = strip.upperBound
        func u8(_ i: Int) throws -> Int { Int(try bytes.byte(i)) }
        func u16(_ i: Int) throws -> Int { try (u8(i) << 8) | u8(i + 1) }
        guard try u16(pos) == 0xFFD8 else { throw Failure.marker }
        pos += 2
        var component: Int?
        var tables = [Huffman?](repeating: nil, count: 4)
        var markers = 0
        while end-pos >= 4 {
            try checkActive()
            markers += 1
            guard markers <= 64, try u8(pos) == 255 else { throw Failure.marker }
            pos += 1
            var fill = 0
            while try pos < end && u8(pos) == 255 {
                pos += 1; fill += 1
                if fill > 32 { throw Failure.marker }
            }
            guard end-pos >= 3 else { throw Failure.marker }
            let marker = try u8(pos); pos += 1
            let length = try u16(pos)
            guard length >= 2, length <= end-pos else { throw Failure.marker }
            let payload = pos + 2, segmentEnd = pos + length
            switch marker {
            case 0xC3:
                guard component == nil, length == 11, try u8(payload) == precision,
                      try u16(payload + 1) == height, try u16(payload + 3) == width,
                      try u8(payload + 5) == 1, try u8(payload + 7) == 0x11, try u8(payload + 8) == 0
                else { throw Failure.frame }
                component = try u8(payload + 6)
            case 0xC4:
                var at = payload
                guard segmentEnd-at >= 18 else { throw Failure.table }
                while at < segmentEnd {
                    try checkActive()
                    guard segmentEnd-at >= 18 else { throw Failure.table }
                    let index = try u8(at); at += 1
                    guard index <= 3, tables[index] == nil else { throw Failure.table }
                    var lengths = [Int](repeating: 0, count: 17)
                    for n in 1...16 { lengths[n] = try u8(at); at += 1 }
                    let count = lengths.reduce(0,+)
                    guard (1...17).contains(count), count <= segmentEnd-at else { throw Failure.table }
                    var found = 0
                    var values = [Int]()
                    for _ in 0..<count {
                        let code = try u8(at); at += 1
                        guard code <= 16, (found & (1 << code)) == 0 else { throw Failure.table }
                        found |= 1 << code
                        values.append(code)
                    }
                    tables[index] = try Huffman(lengths, values)
                }
            case 0xDA:
                guard let id = component else { throw Failure.frame }
                guard length == 8, try u8(payload) == 1, try u8(payload + 1) == id,
                      try u8(payload + 4) == 0, try u8(payload + 5) == 0
                else { throw Failure.scan }
                let selectors = try u8(payload + 2), predictor = try u8(payload + 3)
                guard (selectors & 15) == 0, (selectors >> 4) <= 3, (1...7).contains(predictor)
                else { throw Failure.scan }
                guard let table = tables[selectors >> 4] else { throw Failure.table }
                try samples(bytes, pos:segmentEnd, end:end, width:width, height:height, precision:precision,
                            predictor:predictor, table:table, rows:&rows, checkActive:checkActive, visit:visit)
                return
            case 0xE0...0xEF, 0xFE: break    // bounded, non-picture APP/COM data
            default: throw Failure.marker   // other frame types, DRI, DNL, second SOI, etc.
            }
            pos = segmentEnd
        }
        throw Failure.scan
    }

    private struct Huffman {
        private var first = [Int](repeating: 0, count: 17)
        private var last = [Int](repeating: -1, count: 17)
        private var base = [Int](repeating: 0, count: 17)
        private var fast = [Int](repeating: 0, count: 256)
        private let symbols: [Int]

        init(_ lengths: [Int], _ values: [Int]) throws {
            symbols = values
            var code = 0, index = 0
            for n in 1...16 {
                first[n] = code
                base[n] = index-code
                let count = lengths[n]
                // Annex C reserves the all-ones code against one-filled tails.
                if count > 0 {
                    guard code+count < (1 << n) else { throw Failure.table }
                    last[n] = code+count-1
                }
                for _ in 0..<count {
                    if n <= 8 {
                        let start = code << (8-n)
                        for slot in start..<(start+(1 << (8-n))) { fast[slot] = (n << 8) | values[index] }
                    }
                    code += 1; index += 1
                }
                code <<= 1
            }
        }
        func symbol<Input: StripBytes>(_ stream: inout Entropy<Input>) throws -> Int {
            if try stream.ensure(8) {
                let hit = fast[stream.peek(8)]
                if hit != 0 {
                    stream.drop(hit >> 8)
                    return hit & 255
                }
            }
            var code = 0
            for n in 1...16 {
                code = (code << 1) | (try stream.read(1))
                if first[n] <= code && code <= last[n] { return symbols[code+base[n]] }
            }
            throw Failure.entropy
        }
    }

    private struct Entropy<Input: StripBytes> {
        let bytes: Input
        var pos: Int
        let end: Int
        private var count = 0
        private var value: UInt32 = 0

        init(_ bytes: Input, pos: Int, end: Int) {
            self.bytes=bytes;self.pos=pos;self.end=end
        }

        mutating func ensure(_ n: Int) throws -> Bool {
            while count < n && pos < end {
                let b = try bytes.byte(pos)
                if b == 255 {
                    guard end-pos >= 2, try bytes.byte(pos + 1) == 0 else { break }
                    pos += 2
                } else { pos += 1 }
                value = (value << 8) | UInt32(b)
                count += 8
            }
            return count >= n
        }
        func peek(_ n: Int) -> Int { Int((value >> (count-n)) & ((1 << n)-1)) }
        mutating func drop(_ n: Int) { count -= n }
        mutating func read(_ n: Int) throws -> Int {
            guard try ensure(n) else { throw Failure.entropy }
            let result = peek(n)
            drop(n)
            return result
        }

        mutating func finish() throws {
            guard count <= 7, count==0 || peek(count)==(1 << count)-1, pos < end, try bytes.byte(pos)==255
            else { throw Failure.end }
            pos += 1
            var fill = 0
            while try pos < end && bytes.byte(pos) == 255 {
                pos += 1; fill += 1
                if fill > 32 { throw Failure.end }
            }
            guard end-pos == 1, try bytes.byte(pos) == 0xD9 else { throw Failure.end }
        }
    }

    private static func samples<Input: StripBytes>(
        _ bytes: Input, pos: Int, end: Int, width: Int, height: Int, precision: Int,
        predictor: Int, table: Huffman, rows: inout [Int32], checkActive: () throws -> Void, visit: (Int, Int, UInt16) throws -> Void
    ) throws {
        var stream = Entropy(bytes, pos:pos, end:end)
        let maximum = (1 << precision)-1
        if rows.count != 2*width { rows = [Int32](repeating:0,count:2*width) }
        try rows.withUnsafeMutableBufferPointer { buffer in
            var prev = 0, curr = width
            for y in 0..<height {
                try checkActive()
                for x in 0..<width {
                    if x != 0 && (x & 4095)==0 { try checkActive() }
                    let category = try table.symbol(&stream)
                    let difference: Int
                    switch category {
                    case 0: difference = 0
                    case 16: difference = -32768 // DNG v1.1+ / T.81: no appended magnitude.
                    default:
                        let value = try stream.read(category)
                        difference = value < (1 << (category-1)) ? value-((1 << category)-1) : value
                    }
                    let p: Int
                    if x==0 && y==0 { p=1 << (precision-1) }
                    else if y==0 { p=Int(buffer[curr+x-1]) }
                    else if x==0 { p=Int(buffer[prev+x]) }
                    else {
                        let a=Int(buffer[curr+x-1]), b=Int(buffer[prev+x]), c=Int(buffer[prev+x-1])
                        switch predictor {
                        case 1:p=a
                        case 2:p=b
                        case 3:p=c
                        case 4:p=a+b-c
                        case 5:p=a+((b-c) >> 1)
                        case 6:p=b+((a-c) >> 1)
                        default:p=(a+b) >> 1
                        }
                    }
                    let q = (p+difference) & 65535 // T.81 A.5: modulus 2^16, not declared precision.
                    guard q <= maximum else { throw Failure.range }
                    buffer[curr+x] = Int32(q)
                    try visit(x,y,UInt16(q))
                }
                swap(&prev,&curr)
            }
        }
        try stream.finish()
        try checkActive()
    }
}
