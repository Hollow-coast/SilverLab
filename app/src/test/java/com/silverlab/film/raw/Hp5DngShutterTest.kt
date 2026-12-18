package com.silverlab.film.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

/** Minimal pure Bayer fixture with EXIF ExposureTime in a linked ExifIFD. */
class Hp5DngShutterTest {
    private fun dng(ratio: Pair<Int,Int>?, name:String="Synthetic QA Bayer", rawLink: Boolean=false): ByteArray {
        val buf=ByteBuffer.allocate(1600).order(ByteOrder.LITTLE_ENDIAN)
        fun long(tag:Int,value:Int)=intArrayOf(tag,4,1,value)
        fun short(tag:Int,value:Int)=intArrayOf(tag,3,1,value)
        val tags=mutableListOf(long(256,16),long(257,16),short(258,16),short(259,1),short(262,32803),
            intArrayOf(272,2,name.length+1,384),long(273,1024),short(277,1),long(278,16),
            long(279,512),short(50714,64),long(50717,4095),
            intArrayOf(33421,3,2,0x00020002),intArrayOf(33422,1,4,0x02010100),intArrayOf(50706,1,4,1025))
        if (ratio!=null) tags+=long(34665,512)
        fun writeIfd(at:Int,values:List<IntArray>,next:Int=0) {
            buf.position(at);buf.putShort(values.size.toShort())
            for((t,type,n,v) in values.sortedBy { it[0] }) {
                buf.putShort(t.toShort());buf.putShort(type.toShort());buf.putInt(n);buf.putInt(v)
            }
            buf.putInt(next)
        }
        buf.put(0,'I'.code.toByte());buf.put(1,'I'.code.toByte());buf.putShort(2,42);buf.putInt(4,8)
        writeIfd(8,tags,if(rawLink) 672 else 0)
        buf.position(384);buf.put(name.toByteArray(Charsets.US_ASCII));buf.put(0)
        if (ratio!=null) {
            writeIfd(512,listOf(intArrayOf(33434,5,1,600)))
            buf.putInt(600,ratio.first);buf.putInt(604,ratio.second)
        }
        if (rawLink) writeIfd(672,tags)
        buf.position(1024);repeat(256){buf.putShort((64+it).toShort())}
        return buf.array()
    }

    @Test fun preservesExifShutterButNeverAutomaticallyTrustsImportedCfa() {
        for ((pair,seconds,ns) in listOf(Triple(1 to 2,0.5,500000000L),Triple(1 to 1,1.0,1000000000L),
                Triple(10 to 1,10.0,10000000000L),Triple(214 to 1,214.0,214000000000L))) {
            val frame=DngDecoder.parseHighBitDepthDng(dng(pair),0,null)!!
            assertEquals(ns,frame.exposureTimeNs)
            assertEquals(Hp5ShutterSource.IMPORTED_CFA_UNVERIFIED,frame.hp5Shutter.source)
            assertEquals(seconds,frame.hp5Shutter.reportedSeconds!!,0.0)
            assertNull(Hp5Reciprocity.resolve(Hp5Reciprocity.PROFILE_ID,true,frame.hp5Shutter,null))
        }
    }

    @Test fun rms48UsesOriginalBytesNotPathAndKeepsProcessedCapturesFixed() {
        val bytes=dng(1 to 100)
        val a=DngDecoder.parseHighBitDepthDng(bytes,0,"a.dng")!!
        val nameOnly=DngDecoder.parseHighBitDepthDng(bytes,0,"name-only-burst.dng")!!
        val changed=DngDecoder.parseHighBitDepthDng(bytes+byteArrayOf(1),0,"a.dng")!!
        assertArrayEquals(a.bayerData!!,changed.bayerData!!)
        assertArrayEquals(a.rms48Phases!!.words,nameOnly.rms48Phases!!.words,0f)
        assertFalse(a.rms48Phases!!.words.contentEquals(changed.rms48Phases!!.words))
        assertNull(DngDecoder.parseHighBitDepthDng(dng(10 to 1,"SilverLab Burst 6x RAW"),0,null)!!.rms48Phases)
        assertNull(DngDecoder.parseHighBitDepthDng(dng(10 to 1,rawLink=true),0,null)!!.rms48Phases)
    }

    @Test fun missingInvalidAndKnownMergedFilesHaveNoAutomaticTrigger() {
        for (ratio in listOf(null,10 to 0,0 to 1)) {
            val frame=DngDecoder.parseHighBitDepthDng(dng(ratio),0,null)!!
            assertNull(frame.exposureTimeNs)
            assertNull(frame.hp5Shutter.reportedSeconds)
            assertNull(Hp5Reciprocity.resolve(Hp5Reciprocity.PROFILE_ID,true,frame.hp5Shutter,null))
        }
        val multi=DngDecoder.parseHighBitDepthDng(dng(10 to 1,"SilverLab Burst 6x RAW"),0,null)!!
        assertEquals(10000000000L,multi.exposureTimeNs)
        assertEquals(Hp5ShutterSource.INELIGIBLE,multi.hp5Shutter.source)
        assertNull(Hp5Reciprocity.resolve(Hp5Reciprocity.PROFILE_ID,true,multi.hp5Shutter,10.0))
        val linked=DngDecoder.parseHighBitDepthDng(dng(10 to 1,rawLink=true),0,null)!!
        assertEquals(Hp5ShutterSource.INELIGIBLE,linked.hp5Shutter.source)
    }
}

