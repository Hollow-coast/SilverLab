import Foundation

// Test-only Apple host probe. This is not linked to the SilverLab iOS app.
func evaluate(_ w: [Double], _ d: [Double], _ e: [Double], _ r: [Double],
              energySource: Bool, perEnergyReceiver: Bool) -> (Double,Double) {
    let exponent = energySource && !perEnergyReceiver ? 1.0 : !energySource && perEnergyReceiver ? -1.0 : 0.0
    let eMax = e.max()!
    let rMax = r.max()!
    var weights = [Double](repeating: 0, count: w.count)
    var film = weights
    for i in w.indices {
        let lambda = pow(w[i]/550.0,exponent)
        weights[i] = (e[i]/eMax)*(r[i]/rMax)*lambda
        film[i] = weights[i]*pow(10.0,-d[i])
    }
    var clear = 0.0
    var signal = 0.0
    for i in 0..<(w.count-1) {
        let halfWidth = (w[i+1]-w[i])*0.5
        clear += halfWidth*(weights[i]+weights[i+1])
        signal += halfWidth*(film[i]+film[i+1])
    }
    precondition(clear>1e-6)
    let ratio = signal/clear
    return (ratio,ratio < 1.0 ? -log10(ratio) : 0)
}

func vec(_ s: Substring) -> [Double] { s.split(separator:",").map { Double($0)! } }

var n = 0
var err = 0.0
while let line = readLine() {
    if line.isEmpty { continue }
    let f = line.split(separator:"\t")
    precondition(f.count==9)
    let (t,d) = evaluate(vec(f[3]),vec(f[4]),vec(f[5]),vec(f[6]),
                         energySource:f[1]=="relative_energy_per_nm",
                         perEnergyReceiver:f[2]=="relative_response_per_energy")
    let et = abs(t-Double(f[7])!)
    let ed = abs(d-Double(f[8])!)
    err = max(err,max(et,ed))
    precondition(err<=2e-12,"Swift parity mismatch at \(f[0]): \(err)")
    n += 1
}
precondition(n>0)
print("Swift host parity: \(n) cases, max |S/S0,D_scan| error \(err)")
