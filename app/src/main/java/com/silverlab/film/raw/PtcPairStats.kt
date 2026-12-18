package com.silverlab.film.raw

import java.nio.ByteOrder
import java.security.MessageDigest

internal object PtcPairStats {
    const val SIDE = 128
    private const val MIN_VALID = 256

    data class Region(val x: Int,val y: Int,val width: Int,val height: Int)
    data class Site(
        val label: String,val valid: Int,val masked: Int,
        val meanA: Double?,val meanB: Double?,val drift: Double?,val variance: Double?,
    ) {
        val maskedFraction: Double get() = masked.toDouble()/(valid+masked)
    }
    data class Report(val region: Region,val sites: List<Site>)

    private class Moments {
        var n = 0
        var masked = 0
        var a = 0L
        var b = 0L
        var d = 0L
        var d2 = 0L

        fun add(u: Int,v: Int,white: Int) {
            if (minOf(u,v)<=0 || maxOf(u,v)>=white) {masked++;return}
            n++
            a+=u.toLong()
            b+=v.toLong()
            val diff=(u-v).toLong()
            d+=diff
            d2+=diff*diff
        }

        fun site(label: String): Site {
            // An exact <=1% comparison (40 accepted out of 4096; 41 exceeds 1%).
            if (n < MIN_VALID || masked*100 > n+masked) return Site(label,n,masked,null,null,null,null)
            val nn=n.toLong()
            val numerator=nn*d2-d*d // bounded by 4096² × 65535²
            val variance=numerator.toDouble()/(2*nn*(nn-1)).toDouble()
            return Site(label,n,masked,a.toDouble()/n,b.toDouble()/n,d.toDouble()/n,variance)
        }
    }

    private fun compare(a: PtcDngReader.Metadata,b: PtcDngReader.Metadata) {
        if (a.make!=b.make || a.model!=b.model || a.uniqueModel!=b.uniqueModel) denyPtc(PtcProblem.IDENTITY)
        if (a.iso!=b.iso) denyPtc(PtcProblem.ISO)
        if (!PtcDngReader.sameShutter(a.shutter,b.shutter)) denyPtc(PtcProblem.EXPOSURE)
        if (a.width!=b.width || a.height!=b.height || a.active!=b.active) denyPtc(PtcProblem.GEOMETRY)
        if (a.orientation!=b.orientation) denyPtc(PtcProblem.ORIENTATION)
        if (a.cfa!=b.cfa) denyPtc(PtcProblem.CFA)
        if (a.black!=b.black || a.white!=b.white) denyPtc(PtcProblem.LEVELS)
    }

    fun evaluate(a: PtcPrimary.Ready,input: PtcReadAt,check: () -> Unit = {}): Report {
        val b=PtcDngReader.read(input,check)
        val m=a.metadata
        compare(m,b.metadata)
        val area=m.active
        if (area.width<SIDE || area.height<SIDE) denyPtc(PtcProblem.TOO_SMALL)
        val x0=((area.width-SIDE)/2) and -2
        val y0=((area.height-SIDE)/2) and -2
        val start=2*area.left
        val end=2*area.right
        val row=ByteArray(2*m.width)
        val packedA=ByteArray(8192)
        val shaA=MessageDigest.getInstance("SHA-256")
        val shaB=MessageDigest.getInstance("SHA-256")
        val accum=Array(4) {Moments()}
        val little=b.endian==ByteOrder.LITTLE_ENDIAN
        for (y in 0 until area.height) {
            check()
            b.readRow(area.top+y,row)
            if (!little) {
                for (p in start until end step 2) {
                    val high=row[p];row[p]=row[p+1];row[p+1]=high
                }
            }
            shaB.update(row,start,end-start)
            val rowStart=y*area.width
            var offset=0
            for (x in 0 until area.width) {
                val q=a.plane[rowStart+x].toInt() and 0xffff
                packedA[offset++]=q.toByte()
                packedA[offset++]=(q ushr 8).toByte()
                if (offset==packedA.size) {
                    shaA.update(packedA)
                    offset=0
                }
                if (y in y0 until y0+SIDE && x in x0 until x0+SIDE) {
                    val i=start+x*2
                    val v=(row[i].toInt() and 255) or ((row[i+1].toInt() and 255) shl 8)
                    accum[(y and 1)*2+(x and 1)].add(q,v,m.white)
                }
            }
            if (offset>0) shaA.update(packedA,0,offset)
        }
        check()
        if (MessageDigest.isEqual(shaA.digest(),shaB.digest())) denyPtc(PtcProblem.DUPLICATE)
        val labels=when(m.cfa) {
            CfaPattern.RGGB -> listOf("R","G_R","G_B","B")
            CfaPattern.GRBG -> listOf("G_R","R","B","G_B")
            CfaPattern.GBRG -> listOf("G_B","B","R","G_R")
            CfaPattern.BGGR -> listOf("B","G_B","G_R","R")
        }
        val sites=accum.mapIndexed { i,k -> k.site(labels[i]) }
        return Report(Region(area.left+x0,area.top+y0,SIDE,SIDE),sites)
    }
}
