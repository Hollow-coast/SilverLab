import Foundation

/// Double-precision single-ROI C08 e-SFR. No pitch, optical model or renderer input.
/// tools/strategy/slanted_edge.py and Android SL-MOBILE-17 define the common thresholds.
enum SlantedEdgeSFR {
    enum Axis: String, Sendable { case nearVertical="near_vertical", nearHorizontal="near_horizontal" }
    enum Refusal: String, Error, Sendable {
        case source, size, levels, contrast, plateaus, isolation, trajectory, angle
        case margins, phases, halo, response, ambiguous
    }
    struct Report: Sendable {
        let axis: Axis
        let angleDegrees, normalX, normalY, edgeRms: Double
        let acceptedLines: Int
        let phaseCounts: [Int]
        let usableMaximum: Double
        let sfr50, sfr10: Double?
        let curve: [Double]  // f = i × 0.5/250, native units of the effective sampled ROI
    }
    struct ROI: Sendable {
        let originX, originY, sampleX, sampleY, cfaIndex, width, height, white: Int
        let black: Double
    }
    struct Patch: Sendable {
        let roi: ROI
        let words: [UInt16]
    }
    struct Measurement: Sendable {
        let roi: ROI
        let response: Report
    }
    static let side=128
    private static let step=0.25
    private static let half=16.0
    private static let nf=250
    private static let bins=128

    private struct Point { let y: Int; let x: Double }
    private struct Fit {
        let slope, intercept, rms: Double
        let count: Int
        let angle, polarity, left, right: Double
    }

    private struct Sum {
        var total=0.0
        var residual=0.0
        mutating func add(_ x:Double) {
            let t=total+x
            residual += abs(total)>=abs(x) ? (total-t)+x : (x-t)+total
            total=t
        }
        var value:Double {total+residual}
    }
    private static func sum(_ n:Int,_ value:(Int)->Double)->Double {
        var s=Sum()
        for i in 0..<n {s.add(value(i))}
        return s.value
    }
    private static func median(_ values:[Double])->Double {
        let q=values.sorted()
        let mid=q.count/2
        return q.count%2==0 ? (q[mid-1]+q[mid])/2 : q[mid]
    }
    private static func lineFit(_ p:[Point]) throws -> (Double,Double) {
        let n=Double(p.count)
        let cx=sum(p.count){Double(p[$0].y)}/n
        let cy=sum(p.count){p[$0].x}/n
        let xx=sum(p.count){let d=Double(p[$0].y)-cx;return d*d}
        guard xx>0 else {throw Refusal.trajectory}
        let k=sum(p.count){(Double(p[$0].y)-cx)*(p[$0].x-cy)}/xx
        return (k,cy-k*cx)
    }

    private static func locate(_ rows:[[Double]],_ checkActive:()throws->Void) throws -> Fit {
        let n=rows.count,m=rows[0].count
        let side=max(6,m/8)
        var left=[Double](repeating:0,count:n),right=left
        for y in 0..<n {
            try checkActive()
            left[y]=median(Array(rows[y].prefix(side)))
            right[y]=median(Array(rows[y].suffix(side)))
        }
        let a=median(left), b=median(right)
        let polarity:Double=b>a ? 1 : -1
        let height=abs(b-a)
        let contrast=height/(a+b)
        guard (0.06...0.72).contains(contrast),height>=0.025 else {throw Refusal.contrast}
        for plate in [left,right] {
            let mid=median(plate)
            let dev=plate.map{abs($0-mid)}.sorted()
            guard dev[Int(0.9*Double(n))]<=0.09*height else {throw Refusal.plateaus}
        }
        var points=[Point]()
        points.reserveCapacity(n)
        var delta=[Double](repeating:0,count:m-1)
        var artifacts=0
        for y in 0..<n {
            try checkActive()
            let row=rows[y]
            for x in delta.indices {delta[x]=polarity*(row[x+1]-row[x])}
            var best=side-1
            for x in side..<(m-side) where delta[x]>delta[best] {best=x}
            let lo=max(0,best-8),hi=min(m-1,best+9)
            let mass=sum(hi-lo){delta[lo+$0]}
            let local=polarity*(right[y]-left[y])
            var far=0.0
            for x in (side-1)..<(m-side-2) where x+3<=lo || x>=hi {
                far=max(far,abs(delta[x]+delta[x+1]+delta[x+2]))
            }
            if far>0.14*height {artifacts+=1;continue}
            if mass>=0.65*height && mass<=1.24*height && abs(local-height)<=0.21*height {
                let x=sum(hi-lo){let j=lo+$0;return (Double(j)+0.5)*delta[j]}/mass
                if x>Double(side) && x<Double(m-1-side) {points.append(Point(y:y,x:x))}
            }
        }
        let rn=Double(n)
        guard Double(artifacts)<=0.04*rn,Double(points.count)>=0.86*rn else {throw Refusal.isolation}
        let (k0,b0)=try lineFit(points)
        let res=points.map{$0.x-k0*Double($0.y)-b0}
        let midpoint=median(res)
        let mad=median(res.map{abs($0-midpoint)})
        let gate=max(0.23,4.5*mad)
        let good=points.indices.compactMap{abs(res[$0]-midpoint)<=gate ? points[$0] : nil}
        guard Double(good.count)>=0.86*rn else {throw Refusal.trajectory}
        let (k,offset)=try lineFit(good)
        let err=good.map{$0.x-k*Double($0.y)-offset}
        let rms=sqrt(sum(err.count){err[$0]*err[$0]}/Double(err.count))
        guard rms<=0.19 else {throw Refusal.trajectory}
        for i in 0..<4 {
            try checkActive()
            let lo=Double(i)*rn/4,hi=Double(i+1)*rn/4
            var s=Sum(),count=0
            for j in good.indices where Double(good[j].y)>=lo && Double(good[j].y)<hi {count+=1;s.add(err[j])}
            guard Double(count)>=0.72*rn/4,abs(s.value/Double(count))<=0.13 else {throw Refusal.trajectory}
        }
        let angle=atan(abs(k))*180/Double.pi
        guard (2.5...9.0).contains(angle) else {throw Refusal.angle}
        let last=offset+Double(n-1)*k
        guard min(offset,last,Double(m-1)-offset,Double(m-1)-last)>=half*hypot(1,k)+1 else {throw Refusal.margins}
        return Fit(slope:k,intercept:offset,rms:rms,count:good.count,angle:angle,polarity:polarity,left:a,right:b)
    }

    private static func cross(_ curve:[Double],_ level:Double,_ maxF:Double)->Double? {
        let last=Int(maxF*2*Double(nf)+1e-10)
        for i in 0..<last {
            let a=curve[i],b=curve[i+1]
            guard a>=level,a>b,b<=level else {continue}
            let end=min(i+3,last)
            if i+2<=end && ((i+2)...end).contains(where:{curve[$0]>level+0.012}) {continue}
            return 0.5*Double(i)/Double(nf)+(0.5/Double(nf))*(a-level)/(a-b)
        }
        return nil
    }

    static func directed(
        _ samples:[UInt16],width:Int,height:Int,white:Int,axis:Axis,checkActive:()throws->Void={}
    ) throws -> Report {
        guard (64...256).contains(width),(64...256).contains(height),samples.count==width*height
        else {throw Refusal.size}
        guard (256...65535).contains(white) else {throw Refusal.levels}
        try checkActive()
        let horizontal=axis == .nearHorizontal
        let n=horizontal ? width : height,m=horizontal ? height : width
        var rows=[[Double]]()
        rows.reserveCapacity(n)
        for y in 0..<n {
            try checkActive()
            var row=[Double](repeating:0,count:m)
            for x in 0..<m {
                let q=samples[horizontal ? x*width+y : y*width+x]
                guard q>0,Int(q)<white else {throw Refusal.levels}
                row[x]=Double(q)/Double(white)
            }
            rows.append(row)
        }
        let fit=try locate(rows,checkActive)
        let norm=hypot(1,fit.slope)
        var sums=[Double](repeating:0,count:bins)
        var binCounts=[Int](repeating:0,count:bins)
        var phases=[Int](repeating:0,count:4)
        for y in 0..<n {
            try checkActive()
            let center=fit.intercept+fit.slope*Double(y)
            phases[Int(floor((center-floor(center))*4))%4]+=1
            for x in 0..<m {
                let d=(Double(x)-center)/norm
                let j=Int(floor((d+half)/step))
                if j>=0 && j<bins {
                    sums[j]+=rows[y][x]
                    binCounts[j]+=1
                }
            }
        }
        guard Double(phases.min() ?? 0)>=0.095*Double(n),(binCounts.min() ?? 0)>=max(4,n/12)
        else {throw Refusal.phases}
        let a=sums.indices.map{sums[$0]/Double(binCounts[$0])}
        let lo=sum(16){a[$0]}/16,hi=sum(16){a[bins-16+$0]}/16
        let contrast=fit.polarity*(hi-lo)
        guard contrast>=0.025,abs(contrast-abs(fit.right-fit.left))<=0.13*contrast
        else {throw Refusal.response}
        let esf=a.map{($0-lo)/(hi-lo)}
        let over=max(0,(esf.max() ?? 1)-1,-(esf.min() ?? 0))
        guard over<=0.085 else {throw Refusal.halo}
        var neg=0.0
        let centers=(0..<(bins-1)).map{-half+Double($0+1)*step}
        let lsf=centers.indices.map{ i -> Double in
            let radius=abs(centers[i])
            let taper=radius<=12 ? 1.0 : 0.5*(1+cos(Double.pi*(radius-12)/4))
            let g=(esf[i+1]-esf[i])*taper
            neg+=max(0,-g)
            return g
        }
        let dc=sum(lsf.count){lsf[$0]}
        guard (0.90...1.10).contains(dc),neg<=0.22 else {throw Refusal.response}
        let usable=(over<=0.04 && neg<=0.12) ? 0.5 : 0.4
        var curve=[Double]()
        curve.reserveCapacity(nf+1)
        for i in 0...nf {
            try checkActive()
            let f=0.5*Double(i)/Double(nf)
            let ang=2*Double.pi*f
            let re=sum(lsf.count){lsf[$0]*cos(ang*centers[$0])}
            let im=sum(lsf.count){lsf[$0]*sin(ang*centers[$0])}
            let t=Double.pi*f*step
            let correction=i==0 ? 1.0 : t/sin(t)
            curve.append(hypot(re,im)*correction/dc)
        }
        let nx=fit.polarity/norm,ny = -fit.polarity*fit.slope/norm
        return Report(axis:axis,angleDegrees:fit.angle,normalX:horizontal ? ny : nx,
            normalY:horizontal ? nx : ny,edgeRms:fit.rms,acceptedLines:fit.count,
            phaseCounts:phases,usableMaximum:usable,sfr50:cross(curve,0.5,usable),
            sfr10:cross(curve,0.1,usable),curve:curve)
    }

    static func measure(_ patch:Patch,checkActive:()throws->Void) throws -> Measurement {
        let axes:[Axis]=[.nearVertical,.nearHorizontal]
        let blocked:[Refusal]=[.source,.size,.levels,.contrast,.plateaus,.isolation,.trajectory,.angle,
                               .margins,.phases,.halo,.response,.ambiguous]
        var report:Report?
        var reason:Refusal?
        for axis in axes {
            try checkActive()
            let result:Report
            do {
                result=try directed(patch.words,width:patch.roi.width,height:patch.roi.height,white:patch.roi.white,
                                    axis:axis,checkActive:checkActive)
            } catch let refused as Refusal {
                if let previous=reason,blocked.firstIndex(of:previous)! >= blocked.firstIndex(of:refused)! {continue}
                reason=refused;continue
            }
            if report != nil {throw Refusal.ambiguous}
            report=result
        }
        guard let report else {throw reason ?? Refusal.ambiguous}
        try checkActive()
        return Measurement(roi:patch.roi,response:report)
    }
}
