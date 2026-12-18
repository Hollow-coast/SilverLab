import SwiftUI
import UniformTypeIdentifiers
import CoreGraphics
import UIKit

extension UTType {
    static let silverLabNegative=UTType(exportedAs:NegativeArchive.typeID,conformingTo:.data)
}

struct NegativeFile:FileDocument {
    static var readableContentTypes:[UTType] { [.silverLabNegative] }
    let archive:NegativeArchive
    init(_ archive:NegativeArchive) {self.archive=archive}
    init(configuration:ReadConfiguration)throws {
        guard let bytes=configuration.file.regularFileContents else {throw NegativeArchive.FormatError.length}
        archive=try NegativeArchive.read(bytes)
    }
    func fileWrapper(configuration:WriteConfiguration)throws->FileWrapper {
        FileWrapper(regularFileWithContents:archive.encoded())
    }
}

struct NegativeDisplay {
    let meta:NegativeArchive.Metadata
    let image:UIImage

    init(_ archive:NegativeArchive)throws {
        let m=archive.meta
        let scale=min(1,1600.0/Double(max(m.width,m.height)))
        let w=max(1,Int((Double(m.width)*scale).rounded())),h=max(1,Int((Double(m.height)*scale).rounded()))
        var bytes=Data(count:w*h*4)
        let levels=NegativeArchive.gray8
        bytes.withUnsafeMutableBytes { (p:UnsafeMutableRawBufferPointer) in
            for y in 0..<h {
                let sy=min(m.height-1,(2*y+1)*m.height/(2*h))
                for x in 0..<w {
                    let sx=min(m.width-1,(2*x+1)*m.width/(2*w))
                    let v=levels[Int(archive.codeAt(sx,sy))]
                    let i=(y*w+x)*4
                    p[i]=v;p[i+1]=v;p[i+2]=v;p[i+3]=255
                }
            }
        }
        guard let provider=CGDataProvider(data:bytes as CFData),let space=CGColorSpace(name:CGColorSpace.sRGB),
              let cg=CGImage(width:w,height:h,bitsPerComponent:8,bitsPerPixel:32,bytesPerRow:w*4,
                             space:space,bitmapInfo:CGBitmapInfo(rawValue:CGImageAlphaInfo.noneSkipLast.rawValue),
                             provider:provider,decode:nil,shouldInterpolate:false,intent:.defaultIntent)
        else {throw NegativeArchive.FormatError.density}
        self.meta=m;self.image=UIImage(cgImage:cg)
    }
}

struct NegativeViewer:View {
    let negative:NegativeDisplay
    let onBack:()->Void
    @ObservedObject var strings=AppStrings.shared
    var body:some View {
        VStack(spacing:10) {
            HStack {
                Button(action:onBack) {Image(systemName:"chevron.left")}
                    .accessibilityLabel(strings.tr("Back","Назад"))
                Spacer()
                VStack {
                    Text(strings.tr("T-Max 100 · D-76 density negative","T-Max 100 · Негатив плотности D‑76"))
                        .foregroundColor(.orange).font(.system(size:12,weight:.bold,design:.monospaced))
                    let m=negative.meta
                    Text(String(format:"%d×%d · %.2f min · 20 °C · %+.3f EV",m.width,m.height,m.minutes,m.ev))
                        .font(.system(size:10,design:.monospaced)).foregroundColor(.secondary)
                }
                Spacer()
            }.padding(.horizontal,12)
            Image(uiImage:negative.image).resizable().scaledToFit()
                .accessibilityLabel(strings.tr("Neutral transmission of the saved negative","Нейтральная трансмиссия сохранённого негатива"))
                .frame(maxWidth:.infinity,maxHeight:.infinity)
            Text(strings.tr("Absolute diffuse visual density, including base + fog. Display: neutral transmitted light, no development.",
                            "Абсолютная диффузная оптическая плотность с подложкой и вуалью. Просмотр на просвет, без повторной проявки."))
                .font(.caption).foregroundColor(.secondary).padding()
        }
        .padding(.vertical,8).background(Color(white:0.044).ignoresSafeArea())
        .accessibilityIdentifier("negative-archive-view")
        #if DEBUG && targetEnvironment(simulator)
        .onAppear {
            if ProcessInfo.processInfo.arguments.contains("--silverlab-negative-smoke") {
                let dir=FileManager.default.urls(for:.documentDirectory,in:.userDomainMask)[0]
                try? "Negative viewer rendered without RAW".write(
                    to:dir.appendingPathComponent("sl-negative-ui.txt"),atomically:true,encoding:.utf8)
            }
        }
        #endif
    }
}
