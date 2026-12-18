import Foundation

@main struct CheckFieldSfr {
    enum Check: Error { case failed(String), cancelled }
    static func need(_ ok: @autoclosure () -> Bool, _ why: String) throws {
        guard ok() else { throw Check.failed(why) }
    }
    static func words(_ file: URL) throws -> [UInt16] {
        let data = try Data(contentsOf: file)
        try need(data.count % 2 == 0, "u16 fixture")
        return data.withUnsafeBytes { (raw: UnsafeRawBufferPointer) in
            stride(from: 0, to: raw.count, by: 2).map { UInt16(raw[$0]) | UInt16(raw[$0+1]) << 8 }
        }
    }

    static func main() async throws {
        try need(CommandLine.arguments.count == 2, "fixtures directory required")
        let dir = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        func file(_ s: String) -> URL { dir.appendingPathComponent(s) }
        let oracle = try JSONSerialization.jsonObject(with: Data(contentsOf: file("m26-oracle.json"))) as! [String:[String:Any]]
        var sourceWords = 0, patchWords = 0, prescanned = 0, measurements = 0, curvePoints = 0
        var worst = 0.0
        try need(NativeSfrField.offset(span: 512, quarter: 1) == 0, "512 left")
        try need(NativeSfrField.offset(span: 512, quarter: 3) == 256, "512 upper half-open")
        try need(NativeSfrField.offset(span: 511, quarter: 1) == nil, "511 left")
        try need(NativeSfrField.offset(span: 511, quarter: 3) == nil, "511 right")
        try need(NativeSfrField.offset(span: 256, quarter: 2) == 0 && NativeSfrField.offset(span: 255, quarter: 2) == nil, "center minimum")
        for span in 256...32768 {
            try need(NativeSfrField.offset(span: span, quarter: 2) == ((span - 256) / 2 & ~1),
                     "old center parity")
        }
        // A near-60MP geometry check only; never allocate a picture at this size.
        let hypotheticalWidth = 7999, hypotheticalHeight = 7483
        try need(hypotheticalWidth * hypotheticalHeight == 59_856_517, "geometry budget")
        let bandRows = Set((1...3).flatMap { q -> [Int] in
            let offset = NativeSfrField.offset(span: hypotheticalHeight, quarter: q)!
            return (0..<128).map { offset + 2 * $0 }
        })
        try need(bandRows.count == 384 && NativeSfrField.allCases.count * 128 * 128 * 2 == 294_912,
                 "at most 384 active row alternatives and 288 KiB code budget")
        for name in oracle.keys.sorted() {
            let e = oracle[name]!
            let data = try Data(contentsOf: file("m26-\(name).dng"))
            let req = RawCodeLevelsRequest(id: UUID(), filesDng: data)
            let expected = try words(file("m26-\(e["stem"]!)-active.u16"))
            var i = 0
            do {
                try BayerCodeLevels.visitActiveCodes(data) { code in
                    try need(i < expected.count && code == expected[i], "active code \(name) index \(i)")
                    i += 1
                }
                try need(e["status"] as? String != "storage", "missing EOI accepted")
            } catch BayerCodeLevels.Unavailable.storage {
                try need(e["status"] as? String == "storage", "unexpected storage refusal")
                try need(i == expected.count, "fixture must truncate only after all active words")
                do { _ = try await req.analyzePanel(); throw Check.failed("incomplete proof") }
                catch BayerCodeLevels.Unavailable.storage { }
            }
            try need(i == expected.count, "active coverage")
            sourceWords += i
            if e["status"] as? String == "storage" { continue }

            let panel = try BayerCodeLevels.analyzePanel(data)
            let directHistogram = try BayerCodeLevels.analyze(data)
            try need(panel.levels.sites.map(\.samples) == directHistogram.sites.map(\.samples) &&
                     panel.levels.sites.map(\.percentile) == directHistogram.sites.map(\.percentile) &&
                     panel.levels.sites.map(\.clipped) == directHistogram.sites.map(\.clipped) &&
                     panel.levels.sites.map(\.atOrUnderBlack) == directHistogram.sites.map(\.atOrUnderBlack) &&
                     panel.levels.sites.map(\.codeStops) == directHistogram.sites.map(\.codeStops), "histogram unchanged")
            let loaded = try await req.analyzePanel()
            let compressed = e["storage"] as? Int == 7
            try need(loaded.strictWalks == (compressed ? 1 : 0) && panel.strictWalks == loaded.strictWalks &&
                     panel.bankWrites == e["bank_writes"] as? Int && loaded.bankWrites == panel.bankWrites,
                     "expected actual strict full walks and compact writes")
            prescanned += panel.bankWrites
            let fields = e["fields"] as! [String:[String:Any]]
            if e["status"] as? String == "source" {
                for field in NativeSfrField.allCases {
                    guard case .failure(.source)? = loaded.losslessFields?.edge(field) else {
                        throw Check.failed("NR 0/0 all fields")
                    }
                }
                continue
            }

            for field in NativeSfrField.allCases {
                let f = fields[field.rawValue]!
                let read: BayerCodeLevels.FieldPatch
                do {
                    if compressed { read = try panel.losslessFields![field]!.get() }
                    else { read = try BayerCodeLevels.sfrFieldPatch(data, field: field) }
                } catch let reason as SlantedEdgeSFR.Refusal {
                    try need(reason.rawValue == f["refusal"] as? String, "wrong crop refusal")
                    continue
                }
                let r = read.patch.roi
                let origin = f["xy"] as! [Int], sample = f["sample"] as! [Int]
                let relative = f["relative"] as! [[Int]]
                try need([r.originX,r.originY] == origin && [r.sampleX,r.sampleY] == sample &&
                         r.cfaIndex == f["cfa"] as? Int && r.black == (f["black"] as! Double) &&
                         r.white == f["white"] as? Int && [r.originX+128,r.originY+128] == f["center"] as? [Int] &&
                         [[r.originX+128-read.area.left,read.area.width],
                          [r.originY+128-read.area.top,read.area.height]] == relative, "native ROI parity")
                let expectedPatch = try words(file("m26-\(e["stem"]!)-\(field.rawValue).u16"))
                try need(read.patch.words.count == 16_384 && read.patch.words == expectedPatch, "full G_R window parity")
                patchWords += 16_384
                let proof = try loaded.losslessFields?.edge(field).get()
                guard let ref = f["reference"] as? [String:Any] else {
                    do { _ = try await req.analyzeSlantedField(field, proof: proof); throw Check.failed("flat edge accepted") }
                    catch SlantedEdgeSFR.Refusal.contrast { }
                    continue
                }
                let measured = try await req.analyzeSlantedField(field, proof: proof)
                let repeatField = try await req.analyzeSlantedField(field, proof: proof)
                let m = measured.measurement.response
                if let proof, field == .topLeft {
                    for (id, wrongField) in [(UUID(),field),(req.id,.center)] {
                        let other = RawCodeLevelsRequest(id: id, filesDng: data)
                        do {
                            _ = try await other.analyzeSlantedField(wrongField, proof: proof)
                            throw Check.failed("capture or field mismatch accepted")
                        } catch SlantedEdgeSFR.Refusal.source { }
                    }
                }
                try need(m.curve == repeatField.measurement.response.curve, "repeat drift")
                let target = ref["curve"] as! [[Double]]
                try need(target.count == 251 && m.curve.count == 251 &&
                         m.axis.rawValue == (ref["edge_fit"] as! [String:Any])["orientation"] as? String, "curve shape")
                for (actual, expected) in zip(m.curve, target) { worst = max(worst, abs(actual - expected[1])) }
                try need(worst < 1e-10, "C08 curve")
                for (threshold, expectedKey) in [(m.sfr50,"mtf50"),(m.sfr10,"mtf10")] {
                    let expected = (ref[expectedKey] as! [String:Any])["cycles_per_pixel"] as? Double
                    try need((threshold == nil) == (expected == nil), "threshold availability")
                    if let threshold, let expected { try need(abs(threshold-expected) < 1e-10, "crossing") }
                }
                measurements += 1
                curvePoints += target.count
            }
            if name == "wire12" {
                var polls = 0
                do {
                    _ = try BayerCodeLevels.analyzePanel(data) {
                        polls += 1
                        if polls == 721 { throw Check.cancelled }
                    }
                    throw Check.failed("cancelled bank escaped")
                } catch Check.cancelled { }
                try need(polls == 721, "cancel test")
                print("Cancelled in strict walk and discarded; next checked bank still independent.")
            }
            print(name, expected.count, "native U16 words; walker calls", panel.strictWalks,
                  "bank writes", panel.bankWrites)
        }
        print(sourceWords, "source words;", patchWords, "complete window words;",
              prescanned, "bounded selected-site stores;", measurements, "positive field measurements;",
              curvePoints, "C08 points; max delta", worst)
    }
}
