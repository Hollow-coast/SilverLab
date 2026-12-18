import Foundation
import Metal

enum ColorPrintMasterError:Error {
    case unsupportedSource,unsupportedGPU,wrongPrecision,gpuFailure,missingOutputLUT
}

final class ColorMasterCancellation:Sendable {
    private let lock=NSLock()
    // The state is never accessed outside the lock; only this small token crosses queues.
    private let storage=State()
    private final class State:@unchecked Sendable {var cancelled=false}
    func cancel() {lock.lock();storage.cancelled=true;lock.unlock()}
    func check()throws {
        lock.lock()
        let stopped=storage.cancelled
        lock.unlock()
        if stopped {throw CancellationError()}
    }
}

enum ColorPrintMaster {
    static let maxDimension=4096
    static let maxPixels=6_000_000
    static let stripRows=32
    static let pixelFormat:MTLPixelFormat = .rgba16Unorm

    /// Structurally checked Files Bayer or a confirmed camera shot; two sampled positives only.
    static func accepts(_ capture:RawCaptureData,_ settings:DevelopmentSettings)->Bool {
        capture.dngData != nil && capture.bayerOrigin != .unverified && !settings.displaysNegative &&
        (settings.supportedSampledPrint == .endura || settings.supportedSampledPrint == .projection2383)
    }
}

/// Stream packed big-endian RGB from the *actual* final 16-bit normalized Metal texture.
final class ColorMasterReadback {
    let width,height:Int
    private let texture:MTLTexture
    private let queue:MTLCommandQueue
    private let buffer:MTLBuffer
    private let pitch:Int
    private var stripeStart = -1
    private var stripeCount = 0
    private var nextRow = 0

    init(_ texture:MTLTexture,queue:MTLCommandQueue)throws {
        let w=texture.width,h=texture.height
        guard texture.pixelFormat==ColorPrintMaster.pixelFormat,texture.textureType == .type2D,
              (1...ColorPrintMaster.maxDimension).contains(w),(1...ColorPrintMaster.maxDimension).contains(h),
              w*h<=ColorPrintMaster.maxPixels,texture.sampleCount==1 else {throw ColorPrintMasterError.wrongPrecision}
        let rowPitch=(w*8+255)/256*256 // aligned private texture → shared buffer blit
        guard let bytes=texture.device.makeBuffer(length:rowPitch*min(h,ColorPrintMaster.stripRows),options:.storageModeShared)
        else {throw ColorPrintMasterError.unsupportedGPU}
        width=w;height=h;pitch=rowPitch;self.texture=texture;self.queue=queue;buffer=bytes
    }

    func fill(_ y:Int,into row:inout [UInt8],checkActive:() throws->Void)throws {
        guard y==nextRow,y<height,row.count==1+6*width else {throw ColorPrintMasterError.wrongPrecision}
        if y>=stripeStart+stripeCount {
            try checkActive()
            stripeStart=y;stripeCount=min(ColorPrintMaster.stripRows,height-y)
            guard let cmd=queue.makeCommandBuffer(),let b=cmd.makeBlitCommandEncoder()
            else {throw ColorPrintMasterError.gpuFailure}
            // Core Image supplied an already EXIF-oriented image, in a bottom-up texture.
            // PNG scanlines start at the top; reverse only this new export's row ordering.
            let sourceY=height-stripeStart-stripeCount
            b.copy(from:texture,sourceSlice:0,sourceLevel:0,sourceOrigin:MTLOrigin(x:0,y:sourceY,z:0),
                   sourceSize:MTLSize(width:width,height:stripeCount,depth:1),to:buffer,destinationOffset:0,
                   destinationBytesPerRow:pitch,destinationBytesPerImage:pitch*stripeCount)
            b.endEncoding();cmd.commit();cmd.waitUntilCompleted()
            guard cmd.status == .completed else {throw ColorPrintMasterError.gpuFailure}
            try checkActive()
        }
        let source=UnsafeRawBufferPointer(start:buffer.contents(),count:buffer.length)
        let offset=(stripeCount-1-(y-stripeStart))*pitch
        row[0]=0
        for x in 0..<width {
            for c in 0..<3 {
                let v=UInt16(littleEndian:source.loadUnaligned(fromByteOffset:offset+8*x+2*c,as:UInt16.self))
                row[1+6*x+2*c]=UInt8(truncatingIfNeeded:v>>8)
                row[2+6*x+2*c]=UInt8(truncatingIfNeeded:v)
            }
        }
        nextRow+=1
    }
}
