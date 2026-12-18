import Foundation

@main struct CheckSof3DensityProfile {
    enum Failed: Error { case test(String) }
    static func need(_ good:@autoclosure ()->Bool,_ why:String) throws {
        guard good() else {throw Failed.test(why)}
    }

    final class Watch {
        let data:Data
        let raster:Range<Int>
        var reads=[Range<Int>]()
        init(_ data:Data,_ layout:PtcDngReader.Layout) {
            self.data=data
            raster=layout.densitySOF3?.strip ?? layout.offsets[0]..<data.count
        }
        var source:PtcReadAt {
            PtcReadAt(size:data.count) { at,out in
                let span=at..<(at+out.count)
                if self.raster.overlaps(span) {
                    try need(self.raster.lowerBound<=span.lowerBound && span.upperBound<=self.raster.upperBound,
                             "read beyond declared SOF3 strip")
                    self.reads.append(span)
                }
                self.data.withUnsafeBytes { (bytes:UnsafeRawBufferPointer) in
                    out.baseAddress!.copyMemory(from:bytes.baseAddress!.advanced(by:at),byteCount:out.count)
                }
            }
        }
        func singleRead(sof3:Bool) throws {
            if sof3 {
                try need(reads.first?.lowerBound==raster.lowerBound && reads.last?.upperBound==raster.upperBound,
                         "complete one compressed strip")
                let contiguous=zip(reads,reads.dropFirst()).allSatisfy{$0.upperBound==$1.lowerBound}
                try need(reads.count>=3 && reads.allSatisfy{$0.count<=32768} && contiguous,"bounded single walk")
            } else {
                try need(reads.count==64 && reads.allSatisfy{$0.count==254},"bounded U16 direct")
            }
        }
    }

    static func main() async throws {
        try need(CommandLine.arguments.count==2,"pass fixture folder")
        let dir=URL(fileURLWithPath:CommandLine.arguments[1],isDirectory:true)
        func read(_ s:String)throws->Data {try Data(contentsOf:dir.appendingPathComponent(s))}
        func dng(_ s:String)throws->Data {try read(s+".dng")}
        func borrow<T>(_ bytes:Data,_ body:(PtcReadAt)throws->T) throws -> T {
            try bytes.withUnsafeBytes { (ptr:UnsafeRawBufferPointer) in
                try body(PtcReadAt(size:ptr.count){at,out in
                    out.baseAddress!.copyMemory(from:ptr.baseAddress!.advanced(by:at),byteCount:out.count)
                })
            }
        }
        func watch(_ name:String)throws->Watch {
            let bytes=try dng(name)
            let layout=try borrow(bytes){try PtcDngReader.readDensity($0)}
            return Watch(bytes,layout)
        }
        func words(_ a:[UInt16])->Data {
            var values=a.map{$0.littleEndian}
            return values.withUnsafeMutableBytes{(p:UnsafeMutableRawBufferPointer)in Data(p)}
        }
        let oracle=try JSONSerialization.jsonObject(with:read("m30-oracle.json")) as! [String:Any]
        let cases=oracle["cases"] as! [String:[String:Any]]
        var all=0,bands=0,maxError=0.0,shared=0,odd=0
        for region in ["even","odd","grbg","gbrg"] {
            let values=cases[region]!
            for combination in (region=="odd" ? [["u16","u16","u16"],["16","16","u16"]] :
                                [["u16","u16","u16"],["12","16","12"],["16","u16","16"]]) {
                let prefix="m30-"+region+"-"
                let n=try dng(prefix+"negative-"+combination[0])
                let current=RawCodeLevelsRequest(id:UUID(),filesDng:n)
                let proof:VerifiedRawDensityPatch?
                if combination[0]=="u16" {
                    proof=nil
                } else if let r=try DngDensityProfile.panelRegion(n) {
                    let panel=try await current.analyzePanel(densityRegion:r)
                    try need(panel.strictWalks==1 && panel.losslessFields != nil,"one shared original walker")
                    proof=panel.densityPatch
                    try need(proof?.captureID==current.id && proof?.words.count==4096,"exact shared identity")
                    shared+=1
                } else {
                    do { _=try await current.analyzePanel();throw Failed.test("odd histogram policy") }
                    catch BayerCodeLevels.Unavailable.activeArea {}
                    proof=nil;odd+=1
                }
                let o=try watch(prefix+"open-"+combination[1]),b=try watch(prefix+"dark-"+combination[2])
                let (r,N,O,B)=try DngDensityProfile.probeOriginalWords(n,open:o.source,dark:b.source,
                                                                      captureID:current.id,proof:proof)
                for (plane,role) in zip([N,O,B],["negative","open","dark"]) {
                    let expected=try read(prefix+role+".u16")
                    try need(plane.count==4096 && words(plane)==expected,"same 4096 native UInt16 "+role)
                    all+=plane.count
                }
                try o.singleRead(sof3:combination[1] != "u16")
                try b.singleRead(sof3:combination[2] != "u16")
                let xy=values["origin"] as! [Int]
                try need(xy==[r.firstX,r.firstY] && B.contains(where:{$0 < (region=="odd" ? 1400 : 175)}),"native coordinates and valid dark at/below black")
                let white=(region=="odd") ? 3949*8 : 3949
                let result=try DngDensityProfile.fromCodes(r,white:white,negative:N,open:O,dark:B)
                let expected=values["bands"] as! [[String:Any]]
                for (x,y) in zip(result.bands,expected) {
                    try need(x.index==y["index"] as? Int && x.firstX==y["x"] as? Int,"bin geometry")
                    for (n,k) in [(x.signalDn,"signal"),(x.openDn,"opened"),(x.transmission,"T"),(x.density,"D")] {
                        let delta=abs(n-Double(y[k] as! String)!)
                        try need(delta<1e-12,"Decimal70")
                        maxError=max(delta,maxError)
                    }
                    bands+=1
                }
            }
        }

        let belowCap=try DngDensityProfile.panelRegion(dng("m30-limit-odd"))
        try need(belowCap==nil,"odd gate accepts exactly 12M in preflight")
        do { _=try DngDensityProfile.panelRegion(dng("m30-over-odd"));throw Failed.test("odd cap") }
        catch PtcRefusal.storage {}
        do {
            _=try PtcDngReader.readDensity(PtcReadAt(size:PtcDngReader.maximumBytes+1) { _,_ in
                throw Failed.test("file cap must precede reading")
            })
            throw Failed.test("128MiB limit")
        } catch PtcRefusal.storage {}

        let original=try dng("m30-sof12-negative")
        let req=RawCodeLevelsRequest(id:UUID(),filesDng:original)
        let r=try DngDensityProfile.panelRegion(original)!
        let proof=try await req.analyzePanel(densityRegion:r).densityPatch!
        let validOpen=try watch("m30-sof12-open")
        let validDark=try watch("m30-sof12-dark")
        for correct in [false,true] {
            do {
                let _=try DngDensityProfile.evaluate(original,open:validOpen.source,dark:validDark.source,
                     captureID:correct ? req.id:UUID(),proof:correct ? nil:proof)
                throw Failed.test("current proof was not mandatory")
            } catch let found as PtcRefusal {
                try need(found==(correct ? .storage:.source),"same-capture proof required")
            }
        }
        try need(validOpen.reads.isEmpty && validDark.reads.isEmpty,"wrong current proof must not read reference entropy")
        for (id,reason) in [("iso",PtcRefusal.iso),("unknown-nr",.processing),("wrong-bits",.storage),("tile",.processing)] {
            let bad=try dng("m30-deny-"+id)
            let observed=PtcReadAt(size:bad.count){at,out in
                try need(at+out.count<2048,"metadata before any denied reference")
                bad.withUnsafeBytes{(p:UnsafeRawBufferPointer)in
                    out.baseAddress!.copyMemory(from:p.baseAddress!.advanced(by:at),byteCount:out.count)
                }
            }
            do {
                _=try DngDensityProfile.evaluate(original,open:validOpen.source,dark:observed,
                                                 captureID:req.id,proof:proof)
                throw Failed.test("metadata refusal "+id)
            } catch let failure as PtcRefusal {try need(failure==reason,"metadata mismatch "+id)}
            try need(validOpen.reads.isEmpty,"matching both references before either raster")
        }
        do {
            let bad=try watch("m30-sof3-missing-eoi-negative")
            _=try DngDensityProfile.evaluate(original,open:validOpen.source,dark:bad.source,
                                             captureID:req.id,proof:proof)
            throw Failed.test("missing EOI supported")
        } catch PtcRefusal.storage {}
        let malformed=try dng("m30-sof3-missing-eoi-negative")
        let malformedReq=RawCodeLevelsRequest(id:UUID(),filesDng:malformed)
        let malformedCrop=try DngDensityProfile.panelRegion(malformed)
        do { _=try await malformedReq.analyzePanel(densityRegion:malformedCrop);throw Failed.test("partial proof") }
        catch BayerCodeLevels.Unavailable.storage {}

        let otherO=try watch("m30-even-open-12")
        let sameO=try watch("m30-even-open-u16")
        do {
            _=try DngDensityProfile.evaluate(original,open:otherO.source,dark:sameO.source,
                                             captureID:req.id,proof:proof)
            throw Failed.test("same used codes across wrappers")
        } catch let refusal as DngDensityProfile.Refusal {try need(refusal.problem == .duplicate,"role equality")}

        for (label,reason) in [("clipped",DngDensityProfile.Problem.clipped),("weak-negative",.weakNegative)] {
            let badCurrent=try dng("m30-deny-"+label)
            let check=RawCodeLevelsRequest(id:UUID(),filesDng:badCurrent)
            let target=try DngDensityProfile.panelRegion(badCurrent)!
            let badProof=try await check.analyzePanel(densityRegion:target).densityPatch
            do {
                _=try DngDensityProfile.evaluate(badCurrent,open:try watch("m30-sof12-open").source,
                    dark:try watch("m30-sof12-dark").source,captureID:check.id,proof:badProof)
                throw Failed.test("invalid density "+label)
            } catch let refusal as DngDensityProfile.Refusal {try need(refusal.problem==reason,label)}
        }

        let oddOriginal=try dng("m30-sof16-negative")
        let open=dir.appendingPathComponent("m30-sof16-open.dng"), dark=dir.appendingPathComponent("m30-sof16-dark.dng")
        try await DensityProfileFiles.cancelBeforeAccessorControl(negative:oddOriginal,open:open,dark:dark)
        try await DensityProfileFiles.cancelDuringReadControl(negative:oddOriginal,open:open,dark:dark,rasterReadSize:32768)
        do {
            _=try await DensityProfileFiles.evaluate(negative:oddOriginal,open:open,dark:dark,checkActive:{throw CancellationError()})
            throw Failed.test("provider abort left no refusal")
        } catch PtcRefusal.unreadable {}
        let accepted=try await DensityProfileFiles.evaluate(negative:oddOriginal,open:open,dark:dark)
        try need(accepted.bands.count==8,"fresh Files request after cancellation")
        print(all,"original G_R exact;",bands,"Decimal-70 bands, max deviation",maxError,
              ";",shared,"even shared original proofs,",odd,"odd on-demand and old histogram refusals; strict EOI + native FD cancellation verified")
    }
}
