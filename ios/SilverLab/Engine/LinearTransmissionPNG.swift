import Foundation
import zlib

/// PNG Gray16 directly from checked SLD1 codes. No image framework or color transform.
enum LinearTransmissionPNG {
    enum WriteError: Error {case file,compression}

    private static let levels:[UInt16]=(0...65535).map { n in
        UInt16(floor(65535.0*NegativeArchive.transmission(UInt16(n))+0.5))
    }

    static func write(_ archive:NegativeArchive,to file:FileHandle,
                      checkActive:() throws -> Void = {})throws {
        let m=archive.meta
        try StreamingPNG16.write(width:m.width,height:m.height,layout:.linearGray,
                                 to:file,checkActive:checkActive) { y,row in
            archive.fillLinearPNGRow(y,table:levels,into:&row)
        }
    }
}

/// Shared framed zlib and CRC envelope, with disjoint, explicit transfer metadata.
enum StreamingPNG16 {
    enum Layout {
        case linearGray, encodedSRGB
        var channels:Int {self == .linearGray ? 1 : 3}
        var colorType:UInt8 {self == .linearGray ? 0 : 2}
    }

    static func write(width:Int,height:Int,layout:Layout,to file:FileHandle,
                      checkActive:() throws -> Void,
                      fillRow:(Int,inout [UInt8]) throws -> Void)throws {
        guard (1...4096).contains(width),(1...4096).contains(height),
              width*height<=12_000_000 else {throw LinearTransmissionPNG.WriteError.file}
        func be(_ n:UInt32)->[UInt8] {
            [UInt8(truncatingIfNeeded:n>>24),UInt8(truncatingIfNeeded:n>>16),
             UInt8(truncatingIfNeeded:n>>8),UInt8(truncatingIfNeeded:n)]
        }
        func chunk(_ tag:[UInt8],_ bytes:UnsafeRawBufferPointer)throws {
            let crcTag=tag.withUnsafeBufferPointer {(b:UnsafeBufferPointer<UInt8>) in crc32(0,b.baseAddress,uInt(b.count))}
            let crc=bytes.isEmpty ? crcTag : crc32(crcTag,bytes.bindMemory(to:UInt8.self).baseAddress,uInt(bytes.count))
            try file.write(contentsOf:Data(be(UInt32(bytes.count))+tag))
            if let addr=bytes.baseAddress,!bytes.isEmpty {
                try file.write(contentsOf:Data(bytes:addr,count:bytes.count))
            }
            try file.write(contentsOf:Data(be(UInt32(truncatingIfNeeded:crc))))
        }
        func small(_ tag:[UInt8],_ bytes:[UInt8])throws {
            try bytes.withUnsafeBytes {(b:UnsafeRawBufferPointer) in try chunk(tag,b)}
        }
        try checkActive()
        try file.write(contentsOf:Data([137,80,78,71,13,10,26,10]))
        try small([73,72,68,82],be(UInt32(width))+be(UInt32(height))+[16,layout.colorType,0,0,0])
        switch layout {
        case .linearGray: try small([103,65,77,65],be(100_000)) // exactly the existing M8 bytes
        case .encodedSRGB: try small([115,82,71,66],[0]) // sRGB, perceptual intent
        }
        var z=z_stream()
        guard deflateInit_(&z,Z_DEFAULT_COMPRESSION,zlibVersion(),Int32(MemoryLayout<z_stream>.size))==Z_OK
        else {throw LinearTransmissionPNG.WriteError.compression}
        defer {_ = deflateEnd(&z)}
        let rowCount=1+2*layout.channels*width
        var row=[UInt8](repeating:0,count:rowCount)
        let outCount=32*1024
        var compressed=[UInt8](repeating:0,count:outCount)
        func drain(_ flush:Int32)throws->Int32 {
            try compressed.withUnsafeMutableBytes { (b:UnsafeMutableRawBufferPointer) -> Int32 in
                z.next_out=b.bindMemory(to:UInt8.self).baseAddress
                z.avail_out=uInt(outCount)
                let inputBefore=z.avail_in
                let status=deflate(&z,flush)
                z.next_out=nil
                let n=outCount-Int(z.avail_out)
                guard (status==Z_OK || status==Z_STREAM_END),
                      n>0 || z.avail_in<inputBefore || status==Z_STREAM_END else {throw LinearTransmissionPNG.WriteError.compression}
                if n>0 {try chunk([73,68,65,84],UnsafeRawBufferPointer(start:b.baseAddress,count:n))}
                return status
            }
        }
        for y in 0..<height {
            try checkActive()
            try fillRow(y,&row)
            guard row.count==rowCount && row[0]==0 else {throw LinearTransmissionPNG.WriteError.file}
            try row.withUnsafeMutableBytes { (b:UnsafeMutableRawBufferPointer) in
                z.next_in=b.bindMemory(to:UInt8.self).baseAddress
                z.avail_in=uInt(b.count)
                defer {z.next_in=nil}
                while z.avail_in>0 {_ = try drain(Z_NO_FLUSH)}
            }
        }
        try checkActive()
        while try drain(Z_FINISH) != Z_STREAM_END {}
        try checkActive()
        try small([73,69,78,68],[])
    }
}

/// App-private streaming stage. FileExporter wrappers may be lazy; the staged
/// file survives all copies of this object and is deleted after the last release.
struct StagedLinearTransmission:Sendable {
    private let stage:StagedPNG
    var file:URL {stage.file}
    init(_ archive:NegativeArchive,checkActive:() throws -> Void = {})throws {
        stage=try StagedPNG(prefix:"SilverLabLinear-",filename:"SilverLab-D76-Linear.png",checkActive:checkActive) { stream in
            try LinearTransmissionPNG.write(archive,to:stream,checkActive:checkActive)
        }
    }
}

final class StagedPNG:Sendable {
    let file:URL
    private let directory:URL

    init(prefix:String,filename:String,checkActive:() throws -> Void,
         write:(FileHandle) throws -> Void)throws {
        try checkActive()
        let fm=FileManager.default
        let dir=fm.temporaryDirectory.appendingPathComponent(prefix+UUID().uuidString,isDirectory:true)
        try fm.createDirectory(at:dir,withIntermediateDirectories:false,attributes:[.posixPermissions:0o700])
        do {
            let url=dir.appendingPathComponent(filename)
            guard fm.createFile(atPath:url.path,contents:nil,attributes:[.posixPermissions:0o600])
            else {throw LinearTransmissionPNG.WriteError.file}
            let stream=try FileHandle(forWritingTo:url)
            do {
                try write(stream)
                try stream.close()
            } catch {
                try? stream.close()
                throw error
            }
            try checkActive()
            self.directory=dir;self.file=url
        } catch {
            try? fm.removeItem(at:dir)
            throw error
        }
    }

    deinit {try? FileManager.default.removeItem(at:directory)}
}
