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

    private fun compare(a: PtcDngReader.Metadata,b: PtcDngReader.Metadata, strict: Boolean) {
        if (a.make!=b.make || a.model!=b.model || a.uniqueModel!=b.uniqueModel) denyPtc(PtcProblem.IDENTITY)
        if (a.iso!=b.iso) denyPtc(PtcProblem.ISO)
        if (if (strict) a.shutter!=b.shutter else !PtcDngReader.sameShutter(a.shutter,b.shutter))
            denyPtc(PtcProblem.EXPOSURE)
        if (a.width!=b.width || a.height!=b.height || a.active!=b.active) denyPtc(PtcProblem.GEOMETRY)
        if (a.orientation!=b.orientation) denyPtc(PtcProblem.ORIENTATION)
        if (a.cfa!=b.cfa) denyPtc(PtcProblem.CFA)
        if (a.black!=b.black || a.white!=b.white) denyPtc(PtcProblem.LEVELS)
    }

    fun evaluate(a: PtcPrimary.Ready,input: PtcReadAt,check: () -> Unit = {}): Report {
        val b = PtcDngReader.readPairSource(input,strictPeer=a.losslessWitness != null,check=check)
        val strict = a.losslessWitness!=null || b.densitySof3!=null
        compare(a.metadata,b.metadata,strict)
        if (!strict) return evaluatePlain(a,b,check)
        val required = a.strictPeerMode ?: denyPtc(PtcProblem.PROCESSING)
        if (required!=b.scanMode) denyPtc(PtcProblem.PROCESSING)
        return evaluateWithLossless(a,b,check)
    }

    /** The legacy U16/U16 path and sampling/digest order are unchanged. */
    private fun evaluatePlain(a: PtcPrimary.Ready,b: PtcDngReader.Layout,check: () -> Unit): Report {
        val m=a.metadata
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
        return toReport(m.cfa,Region(area.left+x0,area.top+y0,SIDE,SIDE),accum)
    }

    /** Full ActiveArea, row major, LE UInt16. Reused for A then B, never persisted. */
    private class CanonicalActiveDigest {
        private val sha=MessageDigest.getInstance("SHA-256")
        private val bytes=ByteArray(8192)
        private var used=0

        fun append(q: Int) {
            bytes[used++]=q.toByte()
            bytes[used++]=(q ushr 8).toByte()
            if (used==bytes.size) {
                sha.update(bytes)
                used=0
            }
        }

        fun finish(): ByteArray {
            if (used!=0) sha.update(bytes,0,used)
            used=0
            return sha.digest()
        }
    }

    private fun evaluateWithLossless(a: PtcPrimary.Ready,b: PtcDngReader.Layout,check: () -> Unit): Report {
        val m=a.metadata
        val area=m.active
        if (area.width<SIDE || area.height<SIDE) denyPtc(PtcProblem.TOO_SMALL)
        check()
        if (a.losslessWitness != null) {
            // Shares the original-image lock, full strip witness and terminal
            // verdict of histogram/e-SFR/D(x). It cannot certify another plane.
            val verdict=a.losslessWitness.verify(a.plane,check) as? RawCodeLevels.Verified
                ?: denyPtc(PtcProblem.STORAGE)
            if (verdict.origin!=RawCodeLevels.Origin.DNG_DECLARED ||
                verdict.region!=RawCodeLevels.Region.full(area.width,area.height))
                denyPtc(PtcProblem.STORAGE)
        }
        val x0=((area.width-SIDE)/2) and -2
        val y0=((area.height-SIDE)/2) and -2
        val r=Region(area.left+x0,area.top+y0,SIDE,SIDE)
        val digest=CanonicalActiveDigest()
        val patch=ShortArray(SIDE*SIDE)
        // This scan is over the already-owned, validated A plane only after
        // the explicit pair action. No second A entropy decode or full copy.
        for (y in 0 until area.height) {
            check()
            val row=y*area.width
            val insideY=y in y0 until y0+SIDE
            for (x in 0 until area.width) {
                val q=a.plane[row+x]
                digest.append(q.toInt() and 65535)
                if (insideY && x in x0 until x0+SIDE) patch[(y-y0)*SIDE+x-x0]=q
            }
        }
        val shaA=digest.finish()
        val accum=Array(4) {Moments()}
        fun visit(x: Int,y: Int,q: Int) {
            if (x !in area.left until area.right || y !in area.top until area.bottom) return
            digest.append(q)
            val dx=x-r.x
            val dy=y-r.y
            if (dx in 0 until SIDE && dy in 0 until SIDE) {
                val sample=patch[dy*SIDE+dx].toInt() and 65535
                accum[(dy and 1)*2+(dx and 1)].add(sample,q,m.white)
            }
        }
        if (b.densitySof3!=null) {
            try {
                b.walkDensitySof3(IntArray(m.width),IntArray(m.width),check,::visit)
            } catch (_: StrictLosslessStrip.Rejected) {
                denyPtc(PtcProblem.STORAGE)
            }
        } else {
            // Mixed wire-A/plain-B: read only the active spans, preserving
            // native stored ordering and the bounded-reference-buffer rule.
            val windowSamples=StrictLosslessStrip.CACHE_BYTES/2
            val row=ByteArray(minOf(area.width,windowSamples)*2)
            val little=b.endian==ByteOrder.LITTLE_ENDIAN
            for (y in area.top until area.bottom) {
                var x=area.left
                while (x<area.right) {
                    check()
                    val n=minOf(area.right-x,windowSamples)
                    b.readWindowRow(y,x,n,row)
                    for (i in 0 until n) {
                        val u=row[i*2].toInt() and 255
                        val v=row[i*2+1].toInt() and 255
                        visit(x+i,y,if (little) u or (v shl 8) else (u shl 8) or v)
                    }
                    x+=n
                }
            }
        }
        check()
        // Strict walk has consumed and verified EOI. A full row/ROI before a
        // missing terminal marker never reaches this decision.
        if (MessageDigest.isEqual(shaA,digest.finish())) denyPtc(PtcProblem.DUPLICATE)
        return toReport(m.cfa,r,accum)
    }

    private fun toReport(cfa: CfaPattern,r: Region,accum: Array<Moments>): Report {
        val labels=when(cfa) {
            CfaPattern.RGGB -> listOf("R","G_R","G_B","B")
            CfaPattern.GRBG -> listOf("G_R","R","B","G_B")
            CfaPattern.GBRG -> listOf("G_B","B","R","G_R")
            CfaPattern.BGGR -> listOf("B","G_B","G_R","R")
        }
        return Report(r,accum.mapIndexed { i,k -> k.site(labels[i]) })
    }
}
