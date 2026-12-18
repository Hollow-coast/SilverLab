import Foundation

let u=URL(fileURLWithPath:CommandLine.arguments[1])
let packet=try Data(contentsOf:u)
let a=try NegativeArchive.read(packet)
precondition(a.meta.width==7 && a.meta.height==517 && a.meta.minutesCenti==875 && a.meta.evMilli == -333)
precondition(a.encoded()==packet)
var rows=NegativeArchive.Rows(meta:a.meta)
for y in 0..<a.meta.height {
    let c:[Float]=[0.231,0.5+Float(y%257)/256,0.92+0.002*Float(y),1.3,1.95+0.003*Float(y),3.25,4.0-Float(y%23)*0.06]
    try rows.append(row:y){x in c[x]}
}
let b=try rows.finish()
for y in 0..<a.meta.height {for x in 0..<a.meta.width {
    // The shader source is float32, the independent fixture expressions double.
    precondition(abs(Int(a.codeAt(x,y))-Int(b.codeAt(x,y)))<=1)
}}
for y in [0,127,128,255,256,516] {
    let c=try NegativeArchive.quantize(0.5+Double(y%257)/256)
    precondition(a.codeAt(1,y)==c)
}
for v in [Data(),Data(packet.dropLast()),packet+Data([0])] {
    precondition((try? NegativeArchive.read(v))==nil)
}
for offset in [4,6,16,18,20,28,60,64,128] {
    var v=packet
    v[offset] ^= 1
    precondition((try? NegativeArchive.read(v))==nil)
}
precondition((try? NegativeArchive.quantize(.nan))==nil && (try? NegativeArchive.quantize(4.01))==nil)
precondition(abs(NegativeArchive.transmission(a.codeAt(5,0))-pow(10,-a.densityAt(5,0)))<1e-12)
print("PASS Swift SLD1: exact independent Python golden file roundtrip, all rows + corrupt bounds/CRC rejected")
