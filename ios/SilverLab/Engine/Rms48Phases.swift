import Foundation
import CryptoKit

/// Frame-local phase realization; no digest or frame ID is retained after derivation.
struct Rms48Phases {
    static let abiVersion=1
    static let count=32
    static let maxOriginalBytes=160*1024*1024
    private static let domain=Array("silverlab-rms48-phase-v1".utf8)+[0]
    let words:[Float]

    static func fromOriginalContainer(_ original:Data)->Self? {
        guard !original.isEmpty,original.count<=maxOriginalBytes else {return nil}
        return fromDigest(Data(SHA256.hash(data:original)))
    }
    static func fromDigest(_ digest:Data)->Self? {
        guard digest.count==32 else {return nil}
        let prefix=Self.domain+Array(digest)
        let words=(0..<count).map { i -> Float in
            let h=Array(SHA256.hash(data:Data(prefix+[UInt8(i)])))
            let q=(Int(h[0])<<16)|(Int(h[1])<<8)|Int(h[2])
            return Float(2*Double.pi*Double(q)/16777216)
        }
        return Self(words:words)
    }
}
