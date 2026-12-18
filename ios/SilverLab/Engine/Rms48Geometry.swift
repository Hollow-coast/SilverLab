import Foundation

/// Oriented source image geometry, before the working texture is scaled or rounded.
/// The micron extent is the selected virtual film gate, not a measured sensor/film area.
struct Rms48Geometry: Equatable {
    let width: Float
    let height: Float

    init?(width: CGFloat, height: CGFloat, orientation: UInt32 = 1) {
        guard width.isFinite, height.isFinite, width > 0, height > 0 else { return nil }
        let swaps = (5...8).contains(orientation)
        self.width = Float(swaps ? height : width)
        self.height = Float(swaps ? width : height)
        guard self.width.isFinite, self.height.isFinite else { return nil }
    }

    func extentUm(shortSideUm: Float) -> SIMD2<Float> {
        SIMD2(width, height) * (shortSideUm / min(width, height))
    }
}
