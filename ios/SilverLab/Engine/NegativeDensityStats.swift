import Foundation

/// Modeled absolute D statistics over exact stored codes, not a preview or a film measurement.
enum NegativeDensityStats {
    static let side=64
    private static let count=side*side
    private static let densityPerCode=4.0/65535.0

    struct Result:Codable,Hashable,Sendable {
        let x:Int
        let y:Int
        let side:Int
        let count:Int
        let meanD:Double
        let spatialSdD:Double
        let minD:Double
        let maxD:Double
        let transmissionEquivalentD:Double
    }

    static func measure(_ archive:NegativeArchive,checkActive:() throws -> Void = {})throws->Result? {
        try checkActive()
        guard archive.meta.width>=side,archive.meta.height>=side else {return nil}
        let x0=(archive.meta.width-side)/2
        let y0=(archive.meta.height-side)/2
        var sum:Int64=0
        var sumSquares:Int64=0
        var low:UInt16=65535
        var high:UInt16=0
        var sumT=0.0
        var correction=0.0
        for y in y0..<(y0+side) {
            try checkActive()
            for x in x0..<(x0+side) {
                let q=archive.codeAt(x,y)
                let c=Int64(q)
                sum += c
                sumSquares += c*c
                low=min(low,q)
                high=max(high,q)

                // Compensated sum before any Gray16, gamma or display quantization.
                let adjusted=NegativeArchive.transmission(q)-correction
                let next=sumT+adjusted
                correction=(next-sumT)-adjusted
                sumT=next
            }
        }
        try checkActive()
        // Both products fit Int64 (<= 4096²×65535²); no floating subtraction of close moments.
        let varianceNumerator=Int64(count)*sumSquares-sum*sum
        let n=Double(count)
        let averageT=sumT/n
        return Result(x:x0,y:y0,side:side,count:count,
                      meanD:(Double(sum)/n)*densityPerCode,
                      spatialSdD:(sqrt(Double(varianceNumerator))/n)*densityPerCode,
                      minD:Double(low)*densityPerCode,maxD:Double(high)*densityPerCode,
                      transmissionEquivalentD:averageT == 1 ? 0 : -log10(averageT))
    }

    /// The caller (the visible sheet) owns this work and cancels it on dismissal.
    static func measureOffMain(_ archive:NegativeArchive)async throws->Result? {
        let worker=Task.detached(priority:.userInitiated) {
            try measure(archive,checkActive:{try Task.checkCancellation()})
        }
        let answer=try await withTaskCancellationHandler(operation:{try await worker.value},
                                                          onCancel:{worker.cancel()})
        try Task.checkCancellation()
        return answer
    }
}
