import Foundation

@main struct CheckLosslessSfr {
    enum Failed:Error { case check(String) }

    static func want(_ success:Bool,_ description:String)throws {
        if !success {throw Failed.check(description)}
    }

    static func main() async throws {
        let folder=URL(fileURLWithPath:CommandLine.arguments[1],isDirectory:true)
        func data(_ key:String,_ suffix:String)throws->Data {
            try Data(contentsOf:folder.appendingPathComponent("m24-"+key+"-"+suffix))
        }
        var activeCount=0
        for mode in ["vertical12","sharp16","no-eoi12","nr00-16","clip12","flat16"] {
            let plain=try data(mode,"plain.dng"), wire=try data(mode,"wire.dng")
            let active=try data(mode,"active.u16"), roi=try data(mode,"roi.u16")
            let inWire=RawCodeLevelsRequest(id:UUID(),filesDng:wire)
            try want(!BayerCodeLevels.hasLosslessHeader(plain) && inWire.waitingForLosslessEdge,"header storage")
            for (isWire,source) in [(false,plain),(true,wire)] {
                var collected=[UInt16]()
                do {
                    try BayerCodeLevels.visitActiveCodes(source) {collected.append($0)}
                    try want(!(mode=="no-eoi12" && isWire), "EOI was required")
                } catch BayerCodeLevels.Unavailable.storage {
                    try want(mode=="no-eoi12" && isWire,"unexpected storage refusal")
                }
                let wordBytes=collected.withUnsafeBytes {Data($0)}
                try want(wordBytes==active,"whole active source words "+mode)
                activeCount+=collected.count
            }

            do { _=try BayerCodeLevels.sfrPatch(wire);throw Failed.check("compressed allowed into direct indexing") }
            catch SlantedEdgeSFR.Refusal.source {}
            do {
                _=try wire.withUnsafeBytes { raw in
                    try PtcDngReader.read(PtcReadAt(size:raw.count) { start,out in
                        out.copyMemory(from:UnsafeRawBufferPointer(rebasing:raw[start..<start+out.count]))
                    })
                }
                throw Failed.check("compressed unexpectedly allowed in uncompressed PTC")
            } catch PtcRefusal.storage {}

            if mode=="no-eoi12" {
                do {_=try await inWire.analyzePanel();throw Failed.check("partial SOF3 proof escaped")}
                catch BayerCodeLevels.Unavailable.storage {}
                print(mode,"full active words reached but no proof without EOI")
                continue
            }
            let combined=try BayerCodeLevels.analyzePanel(wire)
            let legacy=try BayerCodeLevels.analyze(plain)
            try want(combined.levels.white==legacy.white &&
                     combined.levels.sites.map{[$0.samples,$0.clipped,$0.atOrUnderBlack,$0.percentile]} ==
                     legacy.sites.map{[$0.samples,$0.clipped,$0.atOrUnderBlack,$0.percentile]},"histogram unchanged")
            let bound=try await inWire.analyzePanel()
            guard let edge=combined.losslessEdge,let proof=bound.losslessEdge else {throw Failed.check("lossless state")}
            switch mode {
            case "nr00-16","clip12":
                var expected=SlantedEdgeSFR.Refusal.source
                if mode=="clip12" {expected = .levels}
                do {_=try edge.get();throw Failed.check("refusal yielded patch")}
                catch let reason as SlantedEdgeSFR.Refusal {try want(reason==expected,"refusal reason")}
            default:
                let compact=try edge.get()
                let compactWords=compact.words.withUnsafeBytes{Data($0)}
                try want(compactWords.count==32*1024 && compactWords==roi,"compact G_R words")
                let strictProof=try proof.get()
                if mode=="flat16" {
                    do {_=try await inWire.analyzeSlantedEdge(proof:strictProof);throw Failed.check("flat edge passed")}
                    catch SlantedEdgeSFR.Refusal.contrast {}
                    continue
                }

                let actual=try await inWire.analyzeSlantedEdge(proof:strictProof)
                let direct=try SlantedEdgeSFR.measure(BayerCodeLevels.sfrPatch(plain),checkActive:{})
                // Invalid decoder input with the same internal QA identity:
                // repeated e-SFR can only succeed by using the immutable patch.
                let repeatOnly=RawCodeLevelsRequest(id:inWire.id,filesDng:Data([0]))
                let repeated=try await repeatOnly.analyzeSlantedEdge(proof:strictProof)
                try want(actual.response.curve==direct.response.curve &&
                         actual.response.curve==repeated.response.curve,"independent full aligned curves")
                try want(actual.roi.originX==direct.roi.originX && actual.roi.originY==direct.roi.originY &&
                         actual.roi.sampleX==direct.roi.sampleX && actual.roi.sampleY==direct.roi.sampleY &&
                         actual.roi.cfaIndex==direct.roi.cfaIndex,"native coordinates unchanged")
                try want(actual.response.sfr50==direct.response.sfr50 && actual.response.sfr10==direct.response.sfr10,
                         "crossings agree")
                if mode=="sharp16" {try want(actual.response.sfr10==nil,"sharp SFR10 must remain absent")}
                let other=RawCodeLevelsRequest(id:UUID(),filesDng:wire)
                do {_=try await other.analyzeSlantedEdge(proof:strictProof);throw Failed.check("cross-capture proof")}
                catch SlantedEdgeSFR.Refusal.source {}
            }
            print(mode,"exact active/histogram/compact source outcome")
        }
        let source=try data("vertical12","wire.dng")
        var cancelAt=0
        do {
            _=try BayerCodeLevels.analyzePanel(source) {
                cancelAt+=1
                if cancelAt==80 {throw CancellationError()}
            }
            throw Failed.check("partial cancelled publication")
        } catch is CancellationError {}
        let existing=RawCodeLevelsRequest(id:UUID(),filesDng:source)
        let task=Task {try await existing.analyzePanel()}
        task.cancel()
        do {_=try await task.value;throw Failed.check("pre-cancelled worker published")}
        catch is CancellationError {}
        let retry=try await existing.analyzePanel()
        try want(retry.losslessEdge != nil && cancelAt==80,"fresh request after cancellation")
        print("Exact active words incl terminal refusals:",activeCount,
              "valid repeated compact proof, stale capture rejected, partial cancellation discarded")
    }
}
