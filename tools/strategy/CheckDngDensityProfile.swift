import Foundation

@main struct CheckDngDensityProfile {
    enum Test: Error { case failed(String) }
    static func need(_ flag: @autoclosure () -> Bool,_ reason: String) throws {
        guard flag() else { throw Test.failed(reason) }
    }

    private final class Spy {
        let bytes: Data
        var rasterReads = 0
        var unexpectedWidths = false
        private let firstSample: Int

        init(_ bytes: Data) {
            self.bytes=bytes
            let b = [UInt8](bytes)
            let le = b[0] == 73
            func u16(_ i: Int) -> Int {le ? Int(b[i]) | Int(b[i+1])<<8 : Int(b[i])<<8 | Int(b[i+1])}
            func u32(_ i: Int) -> Int {le ? u16(i) | u16(i+2)<<16 : u16(i)<<16 | u16(i+2)}
            let dir = u32(4)
            let at = (0..<u16(dir)).map { dir+2+$0*12 }.first { u16($0)==273 }!
            firstSample = u32(at+4)==1 ? u32(at+8) : u32(u32(at+8))
        }

        var source: PtcReadAt {
            PtcReadAt(size:bytes.count) { offset,out in
                if offset >= self.firstSample {
                    self.rasterReads += 1
                    self.unexpectedWidths = self.unexpectedWidths || out.count != 254
                }
                self.bytes.withUnsafeBytes { (raw:UnsafeRawBufferPointer) in
                    out.baseAddress!.copyMemory(from:raw.baseAddress!.advanced(by:offset),byteCount:out.count)
                }
            }
        }
    }

    static func main() async throws {
        try need(CommandLine.arguments.count==2,"pass fixtures directory")
        let dir=URL(fileURLWithPath:CommandLine.arguments[1],isDirectory:true)
        func read(_ f: String)throws->Data { try Data(contentsOf:dir.appendingPathComponent(f)) }
        func input(_ f: String)throws->Data { try read(f+".dng") }
        func codes(_ input:[UInt16])->Data {
            var little=input.map(\.littleEndian)
            return little.withUnsafeMutableBytes { (raw:UnsafeMutableRawBufferPointer) in Data(raw) }
        }
        let oracle=try JSONSerialization.jsonObject(with:read("m28-oracle.json")) as! [String:Any]
        let portable=oracle["portable"] as! [String:[String:Any]]
        var exact=0, maximum=0.0
        for (label,caseSpec) in portable.sorted(by:{$0.key<$1.key}) + [("apple",oracle["profile"] as! [String:Any])] {
            let args=caseSpec["triple"] as! [String]
            let n=try input(args[0]), o=try Spy(input(args[1])), b=try Spy(input(args[2]))
            let (region,N,O,B)=try DngDensityProfile.probeOriginalWords(n,open:o.source,dark:b.source)
            for (raw,expected) in zip([N,O,B],args) {
                let truth=try read(expected+"-gr.u16")
                try need(raw.count==4096 && codes(raw)==truth,"exact G_R words \(label)")
                exact += raw.count
            }
            try need(o.rasterReads==64 && b.rasterReads==64 && !o.unexpectedWidths && !b.unexpectedWidths,
                     "bounded positional rows")
            let truth=caseSpec["first"] as! [Int]
            try need([region.firstX,region.firstY]==truth,"captured native G_R first")
            let result=try DngDensityProfile.fromCodes(region,white:48000,negative:N,open:O,dark:B)
            let bins=caseSpec["bands"] as! [[String:Any]]
            try need(result.bands.count==8 && result.bands.count==bins.count,"profile shape")
            for (i,pair) in zip(result.bands,bins).enumerated() {
                let (a,b)=pair
                try need(a.index==i+1 && a.firstX==b["x"] as? Int,"stored sensor x")
                for (actual,key) in [(a.signalDn,"signal"),(a.openDn,"open"),(a.transmission,"T"),(a.density,"D")] {
                    let expected=Double(b[key] as! String)!
                    maximum=max(maximum,abs(actual-expected))
                    try need(abs(actual-expected)<1e-12,"Decimal-70 reading \(label) \(key)")
                }
                if label=="grbg" {try need(a.transmission==1 && a.density.bitPattern==0,"exact unity")}
            }
            print(label,region.firstX,region.firstY,"4096×3 exact G_R, 8 bands")
        }
        let n=try input("m28-profile-negative"), originalO=try input("m28-profile-open")
        for (id,reason): (String,PtcRefusal) in [("other-iso",.iso),("other-shutter",.exposure),
            ("other-analog",.processing),("other-orient",.orientation),("truncated",.storage),("nr00",.processing)] {
            let o=Spy(originalO),b=try Spy(input("m28-deny-"+id))
            do { _=try DngDensityProfile.evaluate(n,open:o.source,dark:b.source); throw Test.failed("mismatch passed") }
            catch let caught as PtcRefusal { try need(caught==reason,"wrong metadata refusal "+id) }
            try need(o.rasterReads==0 && b.rasterReads==0,"metadata before pixels")
        }
        let roleNames=["negative","open","dark"]
        for role in DngDensityProfile.Role.allCases {
            let paths=roleNames.map { $0==role.rawValue ? "m28-clipped-"+$0 : "m28-profile-"+$0 }
            let clipN=try input(paths[0]),clipO=try Spy(input(paths[1])),clipB=try Spy(input(paths[2]))
            do { _=try DngDensityProfile.evaluate(clipN,open:clipO.source,dark:clipB.source); throw Test.failed("clip passed") }
            catch let fail as DngDensityProfile.Refusal {
                try need(fail.problem == .clipped && fail.role==role,"exact declared white")
            }
        }
        do {
            _ = try DngDensityProfile.evaluate(n,open:Spy(originalO).source,dark:Spy(input("m28-duplicate-dark")).source)
            throw Test.failed("identical words in distinct wrappers accepted")
        } catch let e as DngDensityProfile.Refusal { try need(e.problem == .duplicate,"duplicate") }
        let zeros=[UInt16](repeating:300,count:4096)
        func base(_ n: UInt16) -> [UInt16] { [UInt16](repeating:n,count:4096) }
        let region=DngDensityProfile.Region(firstX:103,firstY:80)
        for (i,j,reason): (UInt16,UInt16,DngDensityProfile.Problem) in [
            (316,331,.weakOpen),(307,332,.weakNegative),(333,332,.range),(299,330,.range)] {
            do {
                _=try DngDensityProfile.fromCodes(region,white:48000,negative:base(i),open:base(j),dark:zeros)
                throw Test.failed("below DN floor/range accepted")
            } catch let e as DngDensityProfile.Refusal {try need(e.problem==reason,"wrong numerical refusal")}
        }
        let boundary=try DngDensityProfile.fromCodes(region,white:48000,negative:base(308),open:base(332),dark:zeros)
        try need(boundary.bands.allSatisfy{$0.transmission==0.25},"exact 8/32 DN boundary")
        // M22 keeps its own even ActiveArea and tolerance; this legacy pair does not acquire D(x) support.
        do {
            _=try PtcDngReader.read(Spy(n).source)
            throw Test.failed("legacy PTC accepted odd origin")
        } catch PtcRefusal.activeArea {}
        // Exercise the real FD coordinator; no UIKit, no physical sensor.
        let openURL=dir.appendingPathComponent("m28-profile-open.dng")
        let darkURL=dir.appendingPathComponent("m28-profile-dark.dng")
        let native=try await DensityProfileFiles.evaluate(negative:n,open:openURL,dark:darkURL)
        try need(native.bands.count==8,"native read completion")
        try await DensityProfileFiles.cancelBeforeAccessorControl(negative:n,open:openURL,dark:darkURL)
        try await DensityProfileFiles.cancelDuringReadControl(negative:n,open:openURL,dark:darkURL)
        do {
            _=try await DensityProfileFiles.evaluate(negative:n,open:openURL,dark:darkURL) {throw CancellationError()}
            throw Test.failed("transport abort while active not refused")
        } catch PtcRefusal.unreadable {}
        print("Original words:",exact,"40 bands, max numerical deviation:",maximum,
              "metadata before raster, clipping, duplicate, thresholds, legacy PTC and both cancellation points passed")
    }
}
