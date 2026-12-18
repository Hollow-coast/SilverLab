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

/// Only presented for an explicitly requested output; keep the private
/// staged PNG alive while FileExporter and its FileWrapper use it.
struct LinearTransmissionFile:FileDocument {
    static var readableContentTypes:[UTType] { [.png] }
    let staged:StagedLinearTransmission
    init(_ staged:StagedLinearTransmission) {self.staged=staged}
    init(configuration:ReadConfiguration)throws {throw LinearTransmissionPNG.WriteError.file}
    func fileWrapper(configuration:WriteConfiguration)throws->FileWrapper {try stagedWrapper()}
    func stagedWrapper()throws->FileWrapper {
        // Owned regular file, not an external provider URL. Permit lazy reads.
        try FileWrapper(url:staged.file,options:[])
    }
}

struct NegativeDisplay {
    let archive:NegativeArchive
    var meta:NegativeArchive.Metadata {archive.meta}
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
        self.archive=archive;self.image=UIImage(cgImage:cg)
    }
}

struct NegativeViewer:View {
    let negative:NegativeDisplay
    let onBack:()->Void
    @ObservedObject var strings=AppStrings.shared
    @State private var preparation:Task<Void,Never>?
    @State private var linearFile:LinearTransmissionFile?
    @State private var showExporter=false
    @State private var status:String?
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
            Button(action:prepareExport) {
                Text(preparation == nil ? strings.tr("Linear transmission · 16-bit PNG","Линейная трансмиссия · PNG 16 бит")
                     : strings.tr("Preparing…","Подготовка…"))
            }
            .disabled(preparation != nil || linearFile != nil)
            .tint(.orange)
            .accessibilityIdentifier("linear-transmission-export")
            if let status {Text(status).font(.caption).foregroundColor(.secondary)}
        }
        .padding(.vertical,8).background(Color(white:0.044).ignoresSafeArea())
        .accessibilityIdentifier("negative-archive-view")
        .onDisappear {preparation?.cancel()}
        .fileExporter(isPresented:$showExporter,document:linearFile,contentTypes:[.png],
                      defaultFilename:"SilverLab-D76-Linear",onCompletion:{ result in
            linearFile=nil
            switch result {
            case .success: status=strings.tr("Linear PNG saved in Files","Линейный PNG сохранён в «Файлах»")
            case .failure: status=strings.tr("Could not save the linear PNG","Не удалось сохранить линейный PNG")
            }
        },onCancellation:{linearFile=nil})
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

    @MainActor private func prepareExport() {
        guard preparation == nil,linearFile == nil else {return}
        status=nil
        let archive=negative.archive
        let worker=Task.detached(priority:.userInitiated) {
            try StagedLinearTransmission(archive,checkActive:{try Task.checkCancellation()})
        }
        preparation=Task { @MainActor in
            defer {preparation=nil}
            do {
                let staged=try await withTaskCancellationHandler(operation:{try await worker.value},
                                                                  onCancel:{worker.cancel()})
                try Task.checkCancellation()
                linearFile=LinearTransmissionFile(staged)
                showExporter=true
            } catch is CancellationError {
                // Returning to the previous screen never publishes a partial file.
            } catch {
                status=strings.tr("Could not save the linear PNG","Не удалось сохранить линейный PNG")
            }
        }
    }
}
