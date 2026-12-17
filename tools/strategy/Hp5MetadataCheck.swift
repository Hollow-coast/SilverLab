import Foundation
import ImageIO
import CoreImage

func check(_ condition:@autoclosure ()->Bool,_ label:String) {
    if !condition() {fatalError("HP5 QA: "+label)}
}
let fixture=URL(fileURLWithPath:CommandLine.arguments[1])
let H=Hp5Reciprocity.self, source=Hp5ShutterSource.importedCfaUnverified
let anchors=[(10.0,20.417379),(30.0,86.105094),(60.0,213.490295)]
for (metered,ref) in anchors {
    let actual=H.recommendedDuration(metered)!
    check(abs(actual-ref)<1e-6,"guide \(metered)")
    check(abs(H.equivalentDuration(actual)!-metered)<1e-12,"inverse")
}
for invalid in [Double.nan,.infinity,-.infinity,0,-1,214] {
    check(H.equivalentDuration(invalid)==nil,"invalid actual")
}
for (suffix,seconds,cfa) in [("half-second",0.5,true),("one-second",1.0,true),("ten-seconds",10.0,true),
                             ("missing",nil,true),("invalid-exif",nil,true),("multi",10.0,false),("too-long",214.0,true)] {
    let u=fixture.appendingPathComponent("hp5-"+suffix+".dng")
    let data=try Data(contentsOf:u)
    let info=CGImageSourceCopyPropertiesAtIndex(CGImageSourceCreateWithData(data as CFData,nil)!,0,nil) as! [CFString:Any]
    let exif=H.reportedExposure(info[kCGImagePropertyExifDictionary])
    check(exif==seconds,"ImageIO exposure \(suffix): \(String(describing:exif))")
    check(H.isUnverifiedBayerDng(data)==cfa,"Bayer evidence \(suffix)")
    check(CIRAWFilter(imageData:data,identifierHint:"com.adobe.raw-image")?.outputImage != nil,"CIRAWDecoder \(suffix)")
    let shutter=Hp5Shutter(source:cfa ? source:.ineligible,reportedSeconds:exif)
    check(H.resolve(profileID:H.profileID,enabled:true,shutter:shutter,assumed:nil)==nil,"unconfirmed EXIF")
    if let t=exif,cfa,t<=H.maxActualSeconds {
        let decision=H.resolve(profileID:H.profileID,enabled:true,shutter:shutter,assumed:t)!
        check(decision.assumed && decision.deltaEv<=0,"import source")
        if t<=1 {check(decision.deltaEv==0,"exact short-exposure neutral")}
        if t==10 {
            check(abs(decision.equivalentSeconds-5.799076)<1e-6,"actual inverse")
            check(abs(decision.deltaEv - (-0.786105122))<1e-9,"actual EV")
        }
    } else if !cfa {
        check(H.resolve(profileID:H.profileID,enabled:true,shutter:shutter,assumed:10)==nil,"known multi inactive")
    }
    print(suffix,"reported:",exif as Any,"CFA shape:",cfa)
}
check(H.resolve(profileID:"tmax100",enabled:true,shutter:Hp5Shutter(source:.nativeSingleBayer,reportedSeconds:10),assumed:nil)==nil,"other stock")
check(H.resolve(profileID:H.profileID,enabled:false,shutter:Hp5Shutter(source:.nativeSingleBayer,reportedSeconds:10),assumed:nil)==nil,"opt in")
print("PASS: 7 synthetic DNG metadata variants, guarded input, HARMAN values and inverse; ImageIO/Core Image macOS host")

