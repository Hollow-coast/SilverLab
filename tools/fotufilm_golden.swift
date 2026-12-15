import Foundation
import FotufilmCore

let stocksDir = CommandLine.arguments.count > 1 ? CommandLine.arguments[1] : "Sources/FotufilmCore/Stocks"
let outPath = CommandLine.arguments.count > 2 ? CommandLine.arguments[2] : "/tmp/golden/fotufilm_curves.json"
let definitions = try FilmStockPack.load(directory: URL(fileURLWithPath: stocksDir, isDirectory: true))
let ids = ["portra400", "vision500t", "cinestill800t", "gold200", "superia400",
           "ektachromee100", "trix400", "hp5plus400", "acros100"]
var result: [String: Any] = [:]
for id in ids {
    guard let def = definitions[id] else { fatalError("missing stock \(id)") }
    let stock = def.stock
    var layers: [[String: Any]] = []
    for layer in 0..<min(3, stock.curves.count) {
        let curve = stock.curves[layer]
        var xs: [Double] = []
        var densities: [Double] = []
        var normalized: [Double] = []
        let dMin = curve.dMin
        let dMax = curve.dMax
        let sampledMin = curve.sampled?.density.min() ?? dMin
        let sampledMax = curve.sampled?.density.max() ?? dMax
        var x = -3.0
        while x <= 4.0001 {
            let xf = Float(x)
            let d = curve.density(logExposure: xf)
            let nd = (d - sampledMin) / max(sampledMax - sampledMin, 1e-9)
            xs.append(x)
            densities.append(Double(d))
            normalized.append(Double(nd))
            x += 0.25
        }
        let whiteX = Float(log10(1.0 / 0.18))
        let whiteD = (curve.density(logExposure: whiteX) - sampledMin) / max(sampledMax - sampledMin, 1e-9)
        layers.append([
            "layer": layer,
            "dMin": Double(dMin),
            "dMax": Double(dMax),
            "sampledMin": Double(sampledMin),
            "sampledMax": Double(sampledMax),
            "sampleCount": curve.sampled?.logExposure.count ?? 0,
            "xs": xs,
            "density": densities,
            "normalized": normalized,
            "whiteNormalized": Double(whiteD)
        ])
    }
    result[id] = layers
}
let data = try JSONSerialization.data(withJSONObject: result, options: [.sortedKeys])
try data.write(to: URL(fileURLWithPath: outPath))
print("wrote \(outPath) (\(data.count) bytes)")
