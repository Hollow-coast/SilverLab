package com.silverlab.film.raw

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Direct Double-precision port of the bounded C08 single-ROI e-SFR kernel
 * (tools/strategy/slanted_edge.py). No optics, scanner calibration or pitch assumed.
 */
internal object SlantedEdgeSfr {
    enum class EdgeAxis { NEAR_VERTICAL, NEAR_HORIZONTAL }
    enum class Refusal {
        SOURCE, SIZE, LEVELS, CONTRAST, PLATEAUS, ISOLATION, TRAJECTORY, ANGLE,
        MARGINS, PHASES, HALO, RESPONSE, AMBIGUOUS
    }
    class Refused(val reason: Refusal) : RuntimeException(null, null, false, false)
    data class Report(
        val axis: EdgeAxis,
        val angleDegrees: Double,
        val normalX: Double,
        val normalY: Double,
        val edgeRms: Double,
        val acceptedLines: Int,
        val phaseCounts: List<Int>,
        val usableMaximum: Double,
        val sfr50: Double?,
        val sfr10: Double?,
        val curve: DoubleArray  // f = i * 0.5 / 250, native units of this regular ROI
    )

    private const val STEP = 0.25
    private const val HALF = 16.0
    private const val NF = 250
    private const val BINS = 128

    private fun need(ok: Boolean, reason: Refusal) {
        if (!ok) throw Refused(reason)
    }

    private data class Point(val y: Int, val x: Double)
    private data class Fit(
        val slope: Double, val intercept: Double, val rms: Double, val count: Int,
        val angle: Double, val polarity: Int, val a: Double, val b: Double
    )

    // Compensated accumulation avoids embedding a numerical change in the port.
    private class Sum {
        private var total = 0.0
        private var residual = 0.0
        fun add(x: Double) {
            val t = total+x
            residual += if (abs(total) >= abs(x)) (total-t)+x else (x-t)+total
            total = t
        }
        fun value(): Double = total+residual
    }
    private inline fun sum(n: Int, f: (Int) -> Double): Double {
        val s = Sum()
        for (i in 0 until n) s.add(f(i))
        return s.value()
    }
    private fun medianInPlace(a: DoubleArray): Double {
        a.sort()
        val mid = a.size/2
        return if (a.size%2==0) (a[mid-1]+a[mid])/2.0 else a[mid]
    }
    private fun lineFit(p: List<Point>): Pair<Double, Double> {
        val cx=sum(p.size){p[it].y.toDouble()}/p.size
        val cy=sum(p.size){p[it].x}/p.size
        val xx=sum(p.size){val dx=p[it].y-cx;dx*dx}
        need(xx>0,Refusal.TRAJECTORY)
        val k=sum(p.size){(p[it].y-cx)*(p[it].x-cy)}/xx
        return k to cy-k*cx
    }

    private fun locate(rows: Array<DoubleArray>, checkActive: () -> Unit): Fit {
        val n=rows.size
        val m=rows[0].size
        val side=max(6,m/8)
        val left=DoubleArray(n)
        val right=DoubleArray(n)
        for (y in 0 until n) {
            checkActive()
            left[y]=medianInPlace(rows[y].copyOfRange(0,side))
            right[y]=medianInPlace(rows[y].copyOfRange(m-side,m))
        }
        val plateA=medianInPlace(left.copyOf())
        val plateB=medianInPlace(right.copyOf())
        val polarity=if(plateB>plateA) 1 else -1
        val height=abs(plateB-plateA)
        val contrast=height/(plateA+plateB)
        need(contrast in .06.. .72 && height>=.025,Refusal.CONTRAST)
        for (plate in arrayOf(left,right)) {
            val mid=medianInPlace(plate.copyOf())
            val dev=DoubleArray(n){abs(plate[it]-mid)}.apply{sort()}
            need(dev[(.9*n).toInt()]<=.09*height,Refusal.PLATEAUS)
        }
        val points=ArrayList<Point>(n)
        val delta=DoubleArray(m-1)
        var artifacts=0
        for (y in 0 until n) {
            checkActive()
            val row=rows[y]
            for (x in delta.indices) delta[x]=polarity*(row[x+1]-row[x])
            var best=side-1
            // Python max uses the first index on ties.
            for (x in side until m-side) if(delta[x]>delta[best]) best=x
            val lo=max(0,best-8)
            val hi=min(m-1,best+9)
            val mass=sum(hi-lo){delta[lo+it]}
            val local=polarity*(right[y]-left[y])
            var far=0.0
            for (x in side-1 until m-side-2)
                if(x+3<=lo || x>=hi) far=max(far,abs(delta[x]+delta[x+1]+delta[x+2]))
            if(far>.14*height) {
                artifacts++
                continue
            }
            if(mass>=.65*height && mass<=1.24*height && abs(local-height)<=.21*height) {
                val x=sum(hi-lo){val j=it+lo;(j+.5)*delta[j]}/mass
                if(x>side && x<m-1-side) points.add(Point(y,x))
            }
        }
        need(artifacts<=.04*n && points.size>=.86*n,Refusal.ISOLATION)
        val (k0,b0)=lineFit(points)
        val residual=DoubleArray(points.size){points[it].x-k0*points[it].y-b0}
        val med=medianInPlace(residual.copyOf())
        val mad=medianInPlace(DoubleArray(residual.size){abs(residual[it]-med)})
        val gate=max(.23,4.5*mad)
        val good=points.filterIndexed{i,_->abs(residual[i]-med)<=gate}
        need(good.size>=.86*n,Refusal.TRAJECTORY)
        val (k,b)=lineFit(good)
        val err=DoubleArray(good.size){good[it].x-k*good[it].y-b}
        val rms=sqrt(sum(err.size){err[it]*err[it]}/err.size)
        need(rms<=.19,Refusal.TRAJECTORY)
        for (i in 0..3) {
            val start=i*n/4.0
            val end=(i+1)*n/4.0
            var count=0
            val sum=Sum()
            for (j in good.indices) if(good[j].y>=start && good[j].y<end) {
                count++;sum.add(err[j])
            }
            need(count>=.72*n/4 && abs(sum.value()/count)<=.13,Refusal.TRAJECTORY)
        }
        val angle=Math.toDegrees(atan(abs(k)))
        need(angle in 2.5..9.0,Refusal.ANGLE)
        val last=b+(n-1)*k
        need(minOf(b,last,m-1-b,m-1-last)>=HALF*hypot(1.0,k)+1,Refusal.MARGINS)
        return Fit(k,b,rms,good.size,angle,polarity,plateA,plateB)
    }

    private fun cross(curve: DoubleArray, level: Double, maxF: Double): Double? {
        val last=(maxF*2*NF+1e-10).toInt()
        for (i in 0 until last) {
            val a=curve[i]
            val b=curve[i+1]
            if(a>=level && a>b && b<=level) {
                var stable=true
                for (j in i+2..min(i+3,last)) if(curve[j]>level+.012) stable=false
                if(stable) return (.5*i/NF)+(.5/NF)*(a-level)/(a-b)
            }
        }
        return null
    }

    fun directed(
        samples: IntArray, width: Int, height: Int, white: Int, axis: EdgeAxis,
        checkActive: () -> Unit = {}
    ): Report {
        need(width in 64..256 && height in 64..256 && samples.size==width*height,Refusal.SIZE)
        need(white in 256..65535,Refusal.LEVELS)
        checkActive()
        val horizontal=axis==EdgeAxis.NEAR_HORIZONTAL
        val n=if(horizontal) width else height
        val m=if(horizontal) height else width
        val rows=Array(n){ y ->
            checkActive()
            DoubleArray(m){ x ->
                val value=samples[if(horizontal) x*width+y else y*width+x]
                need(value in 1 until white,Refusal.LEVELS)
                value.toDouble()/white
            }
        }
        val fit=locate(rows,checkActive)
        val norm=hypot(1.0,fit.slope)
        val sums=DoubleArray(BINS)
        val binCounts=IntArray(BINS)
        val phases=IntArray(4)
        for (y in rows.indices) {
            checkActive()
            val center=fit.intercept+fit.slope*y
            phases[(floor((center-floor(center))*4).toInt())%4]++
            for (x in rows[y].indices) {
                val d=(x-center)/norm
                val j=floor((d+HALF)/STEP).toInt()
                if(j in 0 until BINS) {
                    sums[j]+=rows[y][x]
                    binCounts[j]++
                }
            }
        }
        need(phases.min()>=.095*n && binCounts.min()>=max(4,n/12),Refusal.PHASES)
        val a=DoubleArray(BINS){sums[it]/binCounts[it]}
        val lo=sum(16){a[it]}/16
        val hi=sum(16){a[BINS-16+it]}/16
        val contrast=fit.polarity*(hi-lo)
        need(contrast>=.025 && abs(contrast-abs(fit.b-fit.a))<=.13*contrast,Refusal.RESPONSE)
        val esf=DoubleArray(BINS){(a[it]-lo)/(hi-lo)}
        val over=maxOf(0.0,esf.max()-1,-esf.min())
        need(over<=.085,Refusal.HALO)
        var neg=0.0
        val centers=DoubleArray(BINS-1){-HALF+(it+1)*STEP}
        val lsf=DoubleArray(BINS-1){ i ->
            val radius=abs(centers[i])
            val taper=if(radius<=12) 1.0 else .5*(1+cos(PI*(radius-12)/4))
            val g=(esf[i+1]-esf[i])*taper
            neg+=max(0.0,-g)
            g
        }
        val dc=sum(lsf.size){lsf[it]}
        need(dc in .90..1.10 && neg<=.22,Refusal.RESPONSE)
        val usable=if(over<=.04 && neg<=.12) .5 else .4
        val curve=DoubleArray(NF+1){ i ->
            checkActive()
            val f=.5*i/NF
            val ang=2*PI*f
            val real=sum(lsf.size){lsf[it]*cos(ang*centers[it])}
            val imag=sum(lsf.size){lsf[it]*sin(ang*centers[it])}
            val t=PI*f*STEP
            val correction=if(i==0) 1.0 else t/sin(t)
            hypot(real,imag)*correction/dc
        }
        val nx=fit.polarity/norm
        val ny=-fit.polarity*fit.slope/norm
        return Report(axis,fit.angle,if(horizontal) ny else nx,if(horizontal) nx else ny,fit.rms,
            fit.count,phases.toList(),usable,cross(curve,.5,usable),cross(curve,.1,usable),curve)
    }

    fun automatic(
        samples: IntArray, width: Int, height: Int, white: Int, checkActive: () -> Unit = {}
    ): Report {
        var accepted: Report?=null
        var failure: Refusal?=null
        for (axis in EdgeAxis.entries) {
            checkActive()
            val candidate=try { directed(samples,width,height,white,axis,checkActive) }
            catch(e:Refused) {
                // For the diagnostic prefer the failed axis that got further
                // through the gates over a perpendicular initial contrast refusal.
                val previous=failure
                if(previous==null || e.reason.ordinal>previous.ordinal) failure=e.reason
                continue
            }
            if(accepted!=null) throw Refused(Refusal.AMBIGUOUS)
            accepted=candidate
        }
        return accepted ?: throw Refused(failure ?: Refusal.AMBIGUOUS)
    }
}
