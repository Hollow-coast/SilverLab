package com.silverlab.film.raw

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import kotlin.math.log2

class RawCodeHistogramTest {
    private val blacks = listOf(768.0, 896.0, 1024.0, 1280.0)
    private fun levels(cfa: CfaPattern, region: RawCodeLevels.Region, w: Int, h: Int, limit: Double? = null) =
        RawLevelEligibility.checked(RawCodeLevels.Origin.DNG_DECLARED,cfa,region,w,h,55000,blacks,limit)
            as RawCodeLevels.Verified

    @Test fun allFourUnsignedSitesUseActivelyCroppedCodesAndIndependentPercentileCounts() {
        val w=387
        val h=259
        val area=RawCodeLevels.Region(4,2,385,257)
        val data=ShortArray(w*h) { 65535.toShort() } // excluded optical margin
        val testCounts=intArrayOf(0,0,0,0)
        for (y in area.top until area.bottom) for (x in area.left until area.right) {
            val i=2*(y and 1)+(x and 1)
            val k=testCounts[i]++
            val v=when (i) {
                0 -> if (k==0) 65535 else if (k==1) 768 else 49000
                1 -> if (k<37) 55000 else 8700
                2 -> 1024
                else -> 65535
            }
            data[y*w+x]=v.toShort()
        }
        val s=RawCodeHistogram.analyze(w,h,data,levels(CfaPattern.RGGB,area,w,h))
        assertEquals(listOf(24448,24320,24257,24130),s.map { it.samples })
        assertEquals(listOf(1,37,0,24130),s.map { it.atOrAboveWhite })
        assertEquals(listOf(1,0,24257,0),s.map { it.atOrBelowBlack })
        assertEquals(listOf(49000,55000,1024,65535),s.map { it.percentileCode })
        assertEquals(log2((55000-768.0)/(49000-768.0)),s[0].codeHeadroom!!,1e-12)
        assertEquals(0.0,s[1].codeHeadroom!!,0.0)
        assertNull(s[2].codeHeadroom)
        assertEquals(0.0,s[3].codeHeadroom!!,0.0)
    }

    @Test fun nearestRankSeparatesOneBrightCodeFromThePercentileAtExactlyOnePerThousand() {
        for ((n,p) in listOf(999 to 65535,1000 to 4096,1001 to 4096)) {
            val w=2
            val h=n*2
            val d=ShortArray(w*h) { 4096 }
            d[0]=65535.toShort()
            val s=RawCodeHistogram.analyze(w,h,d,levels(CfaPattern.RGGB,RawCodeLevels.Region.full(w,h),w,h))
            assertEquals(n,s[0].samples)
            assertEquals(1,s[0].atOrAboveWhite)
            assertEquals(p,s[0].percentileCode)
        }
    }

    @Test fun greenSitesFollowRedAndBlueRowsInEveryLayout() {
        val codes=listOf(
            CfaPattern.RGGB to listOf(2000,4000,8000,16000),
            CfaPattern.GRBG to listOf(4000,2000,16000,8000),
            CfaPattern.GBRG to listOf(8000,16000,2000,4000),
            CfaPattern.BGGR to listOf(16000,8000,4000,2000)
        )
        val mosaic=shortArrayOf(2000,4000,8000,16000)
        for ((cfa,expected) in codes) {
            val s=RawCodeHistogram.analyze(2,2,mosaic,levels(cfa,RawCodeLevels.Region.full(2,2),2,2))
            assertEquals(expected,s.map { it.percentileCode })
        }
    }

    @Test fun limitedResponseSuppressesStopsAndDoesNotChangeThresholdCounts() {
        val data=shortArrayOf(2000,4000,55000.toShort(),65535.toShort())
        val a=levels(CfaPattern.RGGB,RawCodeLevels.Region.full(2,2),2,2,.83)
        val s=RawCodeHistogram.analyze(2,2,data,a)
        assertEquals(listOf(0,0,1,1),s.map { it.atOrAboveWhite })
        assertTrue(s.all { it.codeHeadroom==null })
    }

    @Test fun cancellationIsCheckedBeforePublishingOnAStripBoundary() {
        val data=ShortArray(192*160) { 2000 }
        var checks=0
        try {
            RawCodeHistogram.analyze(192,160,data,levels(CfaPattern.RGGB,RawCodeLevels.Region.full(192,160),192,160)) {
                if (++checks==37) throw CancellationException()
            }
            fail("cancelled scan completed")
        } catch (_: CancellationException) {
            assertEquals(37,checks)
        }
    }

    @Test fun cameraMetadataTestDoublesProveIndividualGatesWithoutADevice() {
        val active=RawCodeLevels.Region(4,2,124,94)
        val black=floatArrayOf(127.5f,130.25f,132f,129f)
        fun synthetic(
            complete: Boolean = true, single: Boolean = true, cfa: Int? = 3, sizeWidth: Int? = 128,
            sizeHeight: Int? = 96, roi: RawCodeLevels.Region? = active, white: Int? = 4095, levels: FloatArray? = black
        ) = RawLevelEligibility.camera2(complete,single,cfa,128,96,sizeWidth,sizeHeight,roi,white,levels)
        val q=synthetic() as RawCodeLevels.Verified
        assertEquals(RawCodeLevels.Origin.CAMERA2_DYNAMIC_ESTIMATED,q.origin)
        assertEquals(CfaPattern.BGGR,q.cfa)
        val s=RawCodeHistogram.analyze(128,96,ShortArray(128*96){2000},q)
        assertEquals(listOf(2760,2760,2760,2760),s.map { it.samples })
        assertEquals(listOf(129.0,132.0,130.25,127.5),s.map { it.black })
        for (bad in listOf(
            synthetic(complete=false), synthetic(single=false),synthetic(cfa=5),synthetic(sizeWidth=120),
            synthetic(sizeHeight=null),synthetic(roi=null),synthetic(roi=RawCodeLevels.Region(5,3,124,94)),
            synthetic(white=null),synthetic(levels=null),synthetic(white=131),synthetic(levels=floatArrayOf(128f,128f)),
            synthetic(levels=floatArrayOf(128f,Float.NaN,128f,128f)),synthetic(roi=RawCodeLevels.Region(4,2,124,100)),
            synthetic(roi=RawCodeLevels.Region(Int.MAX_VALUE,2,Int.MIN_VALUE,94))
        )) assertTrue(bad is RawCodeLevels.Unavailable)
        black[0]=999f
        assertEquals(127.5,q.black.first(),0.0)
    }
}
