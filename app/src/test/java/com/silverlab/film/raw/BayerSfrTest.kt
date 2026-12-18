package com.silverlab.film.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.tan
import kotlin.math.tanh
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class BayerSfrTest {
    private val w=284
    private val h=281
    private val white=16000
    private val black=intArrayOf(101,121,133,147)
    private val left=4
    private val top=2
    private val right=282
    private val bottom=279
    private val sx=left+(((right-left-256)/2) and -2)
    private val sy=top+(((bottom-top-256)/2) and -2)

    private fun input(angle: Double=5.0, horizontal: Boolean=false, reverse: Boolean=false): IntArray {
        val slope=tan(Math.toRadians(angle))
        return IntArray(128*128){ i ->
            val x=if(horizontal) i/128 else i%128
            val y=if(horizontal) i%128 else i/128
            val t=(x-63.5)-slope*(y-63.5)+.12
            (4000+3500*(1+(if(reverse) -1 else 1)*tanh(t/1.8))).toInt()
        }
    }

    private data class Tag(val id:Int,val type:Int,val count:Int,val bytes:ByteArray)
    private val greenRed=mapOf(CfaPattern.RGGB to 1,CfaPattern.GRBG to 0,CfaPattern.GBRG to 3,CfaPattern.BGGR to 2)
    private val layouts=mapOf(CfaPattern.RGGB to intArrayOf(0,1,1,2),
        CfaPattern.GRBG to intArrayOf(1,0,2,1),CfaPattern.GBRG to intArrayOf(1,2,0,1),
        CfaPattern.BGGR to intArrayOf(2,1,1,0))

    private fun dng(
        pattern:CfaPattern=CfaPattern.RGGB, orientation:Int=1, order:ByteOrder=ByteOrder.LITTLE_ENDIAN,
        variant:String?=null, testInput:IntArray=input()
    ):ByteArray {
        val data=ByteBuffer.allocate(4096+2*w*h).order(order)
        fun short(id:Int,vararg v:Int)=Tag(id,3,v.size,ByteBuffer.allocate(2*v.size).order(order)
            .apply{for(q in v)putShort(q.toShort())}.array())
        fun long(id:Int,vararg v:Int)=Tag(id,4,v.size,ByteBuffer.allocate(4*v.size).order(order)
            .apply{for(q in v)putInt(q)}.array())
        fun rational(id:Int,vararg v:Int)=long(id,*v).let{Tag(id,5,v.size/2,it.bytes)}
        fun byte(id:Int,vararg v:Int)=Tag(id,1,v.size,ByteArray(v.size){v[it].toByte()})
        val tags=mutableListOf(
            long(254,0),long(256,w),long(257,h),short(258,16),short(259,1),short(262,32803),
            long(273,4096),short(274,orientation),short(277,1),long(278,h),long(279,2*w*h),
            short(33421,2,2),byte(33422,*layouts.getValue(pattern)),byte(50706,1,4,0,0),
            short(50713,2,2),short(50714,*black),long(50717,white),long(50829,top,left,bottom,right)
        )
        if(variant!="absent") tags.add(rational(50935,if(variant=="applied") 1 else 0,if(variant=="unknown") 0 else 1))
        when(variant) {
            "nonlinear" -> tags.add(rational(50734,9,10))
            "enhanced" -> tags.add(byte(51182,65))
            "sequence" -> tags.add(byte(52548,65))
            "opcode" -> tags.add(byte(51008,0,0,0,0))
            "layout" -> tags.add(long(52547,2))
            "scale" -> tags.add(rational(50718,3,2,1,1))
            "missing white" -> tags.removeAll{it.id==50717}
            "odd origin" -> {tags.removeAll{it.id==50829};tags.add(long(50829,top+1,left,bottom,right))}
        }
        val sig=if(order==ByteOrder.LITTLE_ENDIAN) 73 else 77
        data.put(sig.toByte()).put(sig.toByte()).putShort(42).putInt(8).putShort(tags.size.toShort())
        var extra=1024
        for(t in tags.sortedBy(Tag::id)) {
            data.putShort(t.id.toShort()).putShort(t.type.toShort()).putInt(t.count)
            if(t.bytes.size<=4) data.put(t.bytes).put(ByteArray(4-t.bytes.size))
            else {
                data.putInt(extra);val p=data.position()
                data.position(extra);data.put(t.bytes);extra+=t.bytes.size;data.position(p)
            }
        }
        data.putInt(0)
        for(i in 0 until w*h) data.putShort(4096+2*i,(1600+i%511).toShort())
        val idx=greenRed.getValue(pattern)
        for(i in testInput.indices) {
            val y=sy+idx/2+2*(i/128);val x=sx+idx%2+2*(i%128)
            data.putShort(4096+2*(y*w+x),testInput[i].toShort())
        }
        return data.array()
    }

    private fun fromFiles(bytes:ByteArray)=checkNotNull(DngDecoder.parseHighBitDepthDng(bytes,0,null,true))
    private fun qualified(f:RawFrame)=checkNotNull((f.rawCodeLevels as? RawCodeLevels.Verified)?.sfrInput)

    @Test fun exactGRedSiteAndOriginalOriginForEveryPatternAndExifOrientation() {
        val codes=input()
        for(p in CfaPattern.entries) for(o in listOf(1,6,8)) {
            val byteOrder=if(o==6) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
            val f=fromFiles(dng(p,o,byteOrder,testInput=codes))
            val evidence=qualified(f)
            val patch=evidence.patch(f.bayerData!!)
            assertArrayEquals(codes,patch.words)
            assertEquals(sx,patch.roi.originX);assertEquals(sy,patch.roi.originY)
            val i=greenRed.getValue(p)
            assertEquals(i,patch.roi.cfaIndex)
            assertEquals(sx+i%2,patch.roi.sampleX);assertEquals(sy+i/2,patch.roi.sampleY)
            assertEquals(white,patch.roi.white)
            assertEquals(black[i].toDouble(),patch.roi.black,0.0)
            assertEquals(SlantedEdgeSfr.EdgeAxis.NEAR_VERTICAL,evidence.analyze(f.bayerData!!){ }.response.axis)
        }
    }

    @Test fun caseSpecificProcessingGatesDoNotChangeRawLevels() {
        for (choice in listOf("absent","applied","unknown","nonlinear","enhanced","sequence","opcode","layout","scale")) {
            val bytes=dng(variant=choice)
            val old=checkNotNull(DngDecoder.parseHighBitDepthDng(bytes,0,null))
            val f=fromFiles(bytes)
            val proof=f.rawCodeLevels as RawCodeLevels.Verified
            assertNull(choice,proof.sfrInput)
            val a=RawCodeHistogram.analyze(f.width,f.height,f.bayerData!!,proof)
            val b=RawCodeHistogram.analyze(old.width,old.height,old.bayerData!!,old.rawCodeLevels as RawCodeLevels.Verified)
            assertEquals(choice,b,a)
        }
        val code=dng()
        val archived=checkNotNull(DngDecoder.parseHighBitDepthDng(code,0,"/synthetic/archive.dng"))
        assertNull((archived.rawCodeLevels as RawCodeLevels.Verified).sfrInput)
        assertTrue(fromFiles(dng(variant="missing white")).rawCodeLevels is RawCodeLevels.Unavailable)
        assertTrue(fromFiles(dng(variant="odd origin")).rawCodeLevels is RawCodeLevels.Unavailable)
    }

    @Test fun fixedKernelFindsOnlyTheAcceptedOrientationAndBoundsItsNumbers() {
        for (horizontal in listOf(false,true)) for (reverse in listOf(false,true)) {
            val result=SlantedEdgeSfr.automatic(input(horizontal=horizontal,reverse=reverse),128,128,white)
            assertEquals(if(horizontal) SlantedEdgeSfr.EdgeAxis.NEAR_HORIZONTAL else
                SlantedEdgeSfr.EdgeAxis.NEAR_VERTICAL,result.axis)
            val normal=if(horizontal) result.normalY else result.normalX
            assertTrue(if(reverse) normal<-.98 else normal>.98)
            assertEquals(5.0,result.angleDegrees,.1)
            assertEquals(1.0,result.curve.first(),1e-12)
            assertEquals(251,result.curve.size)
            assertTrue(result.sfr50!! in 0.10..0.45)
            assertTrue(result.sfr10!! in result.sfr50!!..result.usableMaximum)
        }
    }

    @Test fun wrongIdentityClippingCutsAndCancellationNeverPublishMeasurement() {
        val f=fromFiles(dng())
        val evidence=qualified(f)
        val plane=f.bayerData!!
        fun rejected(r:SlantedEdgeSfr.Refusal, task:()->Unit) {
            assertEquals(r,assertThrows(SlantedEdgeSfr.Refused::class.java, task).reason)
        }
        rejected(SlantedEdgeSfr.Refusal.SOURCE){evidence.analyze(plane.copyOf()){}}
        val nearBlack=fromFiles(dng(testInput=input().apply{this[0]=black[1]}))
        rejected(SlantedEdgeSfr.Refusal.LEVELS){qualified(nearBlack).patch(nearBlack.bayerData!!)}
        val clipped=fromFiles(dng(testInput=input().apply{this[lastIndex]=white}))
        rejected(SlantedEdgeSfr.Refusal.LEVELS){qualified(clipped).patch(clipped.bayerData!!)}
        rejected(SlantedEdgeSfr.Refusal.SIZE){SlantedEdgeSfr.automatic(IntArray(0),0,128,white)}
        rejected(SlantedEdgeSfr.Refusal.ANGLE){SlantedEdgeSfr.automatic(input(angle=0.0),128,128,white)}
        rejected(SlantedEdgeSfr.Refusal.CONTRAST){SlantedEdgeSfr.automatic(IntArray(128*128){1000},128,128,white)}
        var checkpoints=0
        assertThrows(CancellationException::class.java) {
            evidence.analyze(plane) { if (++checkpoints==170) throw CancellationException("closed") }
        }
        assertEquals(170,checkpoints)
        assertEquals(SlantedEdgeSfr.EdgeAxis.NEAR_VERTICAL,evidence.analyze(plane){}.response.axis)
    }
}
