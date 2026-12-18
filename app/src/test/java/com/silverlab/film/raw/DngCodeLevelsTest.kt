package com.silverlab.film.raw

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Byte-level tests for proof metadata, through the same decoder as Files. */
class DngCodeLevelsTest {
    private data class Tag(val id: Int, val type: Int, val count: Int, val data: ByteArray)

    private fun fixture(
        orientation: Int = 1, limit: Pair<Int, Int> = 1 to 1, change: String? = null,
        order: ByteOrder = ByteOrder.LITTLE_ENDIAN
    ): ByteArray {
        val w=19
        val h=17
        val chunkHeight=7
        val offsets=intArrayOf(3072,4096,5120)
        val bytes=ByteBuffer.allocate(6144).order(order)
        fun shorts(id: Int,vararg v: Int)=Tag(id,3,v.size,ByteBuffer.allocate(2*v.size).order(order)
            .apply { for (p in v) putShort(p.toShort()) }.array())
        fun longs(id: Int,vararg v: Int)=Tag(id,4,v.size,ByteBuffer.allocate(4*v.size).order(order)
            .apply { for (p in v) putInt(p) }.array())
        fun rational(id: Int,vararg v: Pair<Int, Int>)=Tag(id,5,v.size,ByteBuffer.allocate(v.size*8).order(order)
            .apply { for ((n,d) in v) {putInt(n);putInt(d)} }.array())
        fun byteTag(id: Int,vararg v: Int)=Tag(id,1,v.size,ByteArray(v.size){v[it].toByte()})
        val fields=mutableListOf(
            longs(256,w),longs(257,h),shorts(258,16),shorts(259,1),shorts(262,32803),
            longs(273,*offsets),shorts(274,orientation),shorts(277,1),longs(278,chunkHeight),
            longs(279,2*w*7,2*w*7,2*w*3),shorts(33421,2,2),byteTag(33422,0,1,1,2),
            byteTag(50706,1,4,0,0),shorts(50713,2,2),shorts(50714,768,896,1024,1280),
            longs(50717,55000),rational(50734,limit),longs(50829,2,2,17,19)
        )
        fun replace(t: Tag) { fields.removeAll{it.id==t.id};fields.add(t) }
        when(change) {
            "white absent" -> fields.removeAll{it.id==50717}
            "white rational" -> replace(rational(50717,55000 to 1))
            "black bad count" -> replace(shorts(50714,768,896,1024))
            "rational zero denominator" -> replace(rational(50714,768 to 0,896 to 1,1024 to 1,1280 to 1))
            "black deltas" -> fields.add(rational(50715,0 to 1))
            "cfa invalid" -> replace(byteTag(33422,0,2,1,1))
            "odd active" -> replace(longs(50829,3,2,17,19))
            "overlapping mask" -> fields.add(longs(50830,4,4,8,8))
            "linearization" -> fields.add(shorts(50712,0,4,8,16))
            "missing strip" -> {replace(longs(273,3072,4096));replace(longs(279,2*w*7,2*w*7))}
            "short strip" -> replace(longs(279,2*w*7,2*w*7,2*w*3-2))
            "alias strip" -> replace(longs(273,3072,4096,3072))
            "duplicate level" -> fields.add(longs(50717,60001))
            "burst" -> {
                val b="SilverLab Burst 6x RAW\u0000".toByteArray(Charsets.US_ASCII)
                fields.add(Tag(272,2,b.size,b))
            }
        }
        bytes.put(0,if (order==ByteOrder.LITTLE_ENDIAN) 'I'.code.toByte() else 'M'.code.toByte())
        bytes.put(1,bytes.get(0)); bytes.putShort(2,42); bytes.putInt(4,8)
        bytes.position(8);bytes.putShort(fields.size.toShort())
        var extra=512
        for (t in fields.sortedBy { it.id }) {
            bytes.putShort(t.id.toShort());bytes.putShort(t.type.toShort());bytes.putInt(t.count)
            if (t.data.size<=4) {
                bytes.put(t.data)
                repeat(4-t.data.size){bytes.put(0)}
            } else {
                bytes.putInt(extra)
                val save=bytes.position();bytes.position(extra)
                bytes.put(t.data);extra+=t.data.size;bytes.position(save)
            }
        }
        bytes.putInt(0)
        for (y in 0 until h) for (x in 0 until w) {
            val q=if (y<2 || x<2) 65535 else listOf(49000,55000,1024,65535)[(y and 1)*2+(x and 1)]
            bytes.putShort(offsets[y/chunkHeight]+2*((y%chunkHeight)*w+x),q.toShort())
        }
        return bytes.array()
    }

    private fun decode(b: ByteArray,path: String?=null) =
        checkNotNull(DngDecoder.parseHighBitDepthDng(b,0,path))
    private fun evidence(frame: RawFrame) = frame.rawCodeLevels as RawCodeLevels.Verified
    private fun analyze(frame: RawFrame) =
        RawCodeHistogram.analyze(frame.width,frame.height,frame.bayerData!!,evidence(frame))

    @Test fun actualDngKeepsCodesInBothByteOrdersAndExcludesOpticalMargins() {
        for (o in listOf(ByteOrder.LITTLE_ENDIAN,ByteOrder.BIG_ENDIAN)) {
            val f=decode(fixture(order=o))
            assertEquals(17 to 15,f.width to f.height)
            assertEquals(RawCodeLevels.Origin.DNG_DECLARED,evidence(f).origin)
            val sites=analyze(f)
            assertEquals(listOf(72,64,63,56),sites.map{it.samples})
            assertEquals(listOf(49000,55000,1024,65535),sites.map{it.percentileCode})
            assertEquals(listOf(0,64,0,56),sites.map{it.atOrAboveWhite})
        }
    }

    @Test fun rotatingOrRenamingDoesNotChangeRawLevels() {
        val goal=analyze(decode(fixture()))
        for (tag in listOf(1,3,6,8)) assertEquals(goal,analyze(decode(fixture(orientation=tag),"/input/unrelated-name.dng")))
    }

    @Test fun ambiguousProofNeverBlocksLegacyBayerImport() {
        val issues=listOf("white absent","white rational","black bad count","rational zero denominator",
            "black deltas","cfa invalid","odd active","overlapping mask","linearization",
            "missing strip","short strip","alias strip","duplicate level","burst")
        for (name in issues) {
            val f=decode(fixture(change=name))
            assertTrue(name, f.isPureBayer)
            assertTrue(name, f.rawCodeLevels is RawCodeLevels.Unavailable)
        }
    }

    @Test fun declaredLinearResponseLimitIsIndependentOfSaturationAndNoise() {
        val f=decode(fixture(limit=4 to 5))
        assertEquals(.8,evidence(f).responseLimit!!,1e-12)
        assertTrue(analyze(f).all { it.codeHeadroom==null })
        assertEquals(64,analyze(f)[1].atOrAboveWhite)
        assertEquals(NoiseAssessment.Status.ABSENT,f.noiseAssessment.status)
    }
}
