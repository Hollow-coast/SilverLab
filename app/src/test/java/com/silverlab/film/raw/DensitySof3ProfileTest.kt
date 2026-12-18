package com.silverlab.film.raw

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.log10

class DensitySof3ProfileTest {
    private val w=263
    private val h=273
    private val start=4096
    private val white=4079
    private enum class Role { NEGATIVE, OPEN, DARK }
    private data class Input(val role: Role, val depth: Int=12, val odd: Boolean=false,
                             val big: Boolean=false, val fault: String="", val boundary: Boolean=false)

    private fun geometry(odd:Boolean): Pair<Int,Int> {
        val (top,left)=if (odd) Pair(5,7) else Pair(4,6)
        val x=left+2*((259-left-128)/4)
        val y=top+2*((269-top-128)/4)+1 // BGGR G_R is the first site of the second row.
        return x to y
    }

    private fun q(input:Input, x:Int, y:Int): Int {
        val (gx,gy)=geometry(input.odd)
        val i=x-gx;val j=y-gy
        if (i !in 0..126 || j !in 0..126 || (i or j) and 1!=0)
            return if (x==0 && y==0) 0 else 700+((x*259+y*357+input.role.ordinal*23)%3200)
        val r=310+(i*13+j*31+i*j)%151
        val open=1000+(i*55+j*211)%1300
        if (input.fault=="clip" && i==4 && j==6) return white
        return when(input.role) {
            Role.DARK -> r
            Role.OPEN -> r+open
            Role.NEGATIVE -> if (input.fault=="negative signal") r-1
                else r+(open*(95-i/2)+50)/100
        }
    }

    // Independent forward predictor and MSB packer (no reporting or production reader).
    private fun jpeg(input: Input, firstY:Int, rows:Int): ByteArray {
        val stream=ByteArrayOutputStream()
        fun u16(q:Int){stream.write(q ushr 8);stream.write(q and 255)}
        fun segment(marker:Int,body:ByteArray){u16(0xff00+marker);u16(body.size+2);stream.write(body)}
        u16(0xffd8)
        val size=if(input.fault=="bad table") 4 else 5
        val dht=byteArrayOf(0)+ByteArray(16){if(it==size-1)17 else 0}+ByteArray(17){it.toByte()}
        segment(0xc4,dht)
        val precision=input.depth+if(input.fault=="wrong precision")1 else 0
        segment(0xc3,ByteBuffer.allocate(9).put(precision.toByte()).putShort(rows.toShort())
            .putShort(w.toShort()).put(1).put(1).put(0x11).put(0).array())
        if(input.fault=="restart")segment(0xdd,byteArrayOf(0,1))
        segment(0xda,byteArrayOf(1,1,0,4,0,0))
        var used=0
        var acc=0
        fun add(value:Int,n:Int) {
            acc=(acc shl n) or value
            used+=n
            while(used>=8) {
                used-=8
                val b=(acc ushr used) and 255
                stream.write(b);if(b==255)stream.write(0)
                acc=acc and ((1 shl used)-1)
            }
        }
        for (local in 0 until rows) for(x in 0 until w) {
            val y=local+firstY
            val p=when {
                local==0 && x==0 -> 1 shl (input.depth-1)
                local==0 -> q(input,x-1,y)
                x==0 -> q(input,x,y-1)
                else -> q(input,x-1,y)+q(input,x,y-1)-q(input,x-1,y-1)
            }
            val d=(q(input,x,y)-p).toShort().toInt()
            val n=32-Integer.numberOfLeadingZeros(abs(d))
            add(n,size)
            if(n in 1..15)add(if(d<0)d+(1 shl n)-1 else d,n)
        }
        if(used>0) { val n=8-used;add((1 shl n)-1,n) }
        if(input.fault!="missing EOI")u16(0xffd9)
        val bytes=stream.toByteArray()
        if (!input.boundary) return bytes
        var insert = (32767-(bytes.size-2)%32768+32768)%32768
        if (insert<4) insert+=32768
        val comment=ByteBuffer.allocate(insert).putShort(0xfffe.toShort()).putShort((insert-2).toShort()).array()
        val wire=bytes.copyOfRange(0,2)+comment+bytes.copyOfRange(2,bytes.size)
        check((wire.size-2)%32768==32767)
        return wire
    }

    private data class Tag(val kind:Int,val count:Int,val bytes:ByteArray)
    private fun tiff(input:Input): ByteArray {
        val order=if(input.big)ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        val compressed=input.depth!=0
        fun tag(kind:Int,vararg v:Int):Tag {
            val b=ByteBuffer.allocate(v.size*when(kind){1->1;3->2;else->4}).order(order)
            for(x in v)when(kind){1->b.put(x.toByte());3->b.putShort(x.toShort());else->b.putInt(x)}
            return Tag(kind,v.size,b.array())
        }
        fun ratio(n:Int,d:Int)=Tag(5,1,ByteBuffer.allocate(8).order(order).putInt(n).putInt(d).array())
        fun text(s:String)=Tag(2,s.length+1,s.toByteArray()+0.toByte())
        val rows=if(input.fault=="multi") 150 else h
        val chunks=(0 until h step rows).map { y ->
            val count=minOf(rows,h-y)
            if (compressed) jpeg(input,y,count) else ByteBuffer.allocate(w*count*2).order(order).apply {
                for (j in y until y+count) for (x in 0 until w) putShort(q(input,x,j).toShort())
            }.array()
        }
        val offsets=IntArray(chunks.size)
        var end=start
        for(i in chunks.indices){offsets[i]=end;end+=chunks[i].size}
        val (top,left)=if (input.odd)Pair(5,7) else Pair(4,6)
        val fields=sortedMapOf(
            254 to tag(4,0),256 to tag(4,w),257 to tag(4,h),258 to tag(3,if(compressed)input.depth else 16),
            259 to tag(3,if(compressed)7 else 1),262 to tag(3,32803),
            271 to text("SilverLab synthetic"),272 to text("M29 native"),
            273 to tag(4,*offsets),274 to tag(3,6),277 to tag(3,1),278 to tag(4,rows),
            279 to tag(4,*chunks.map{it.size}.toIntArray()),33421 to tag(3,2,2),33422 to tag(1,2,1,1,0),
            33434 to ratio(1,80),34855 to tag(3,if(input.fault=="iso") 250 else 125),
            50706 to tag(1,1,if(input.fault=="old DNG")0 else 4,0,0),50708 to text("M29 synthetic Bayer"),
            50713 to tag(3,2,2),50714 to tag(3,100,111,122,133),50717 to tag(4,white),
            50829 to tag(4,top,left,269,259),50935 to ratio(0,if(input.fault=="unknown NR")0 else 1),
        )
        when(input.fault) {
            "tile" -> fields[324]=tag(4,start)
            "opcode" -> fields[51008]=tag(1,1)
            "external JPEG table" -> fields[347]=tag(1,255,216,255,217)
            "sequence" -> fields[52548]=tag(1,1)
            "max odd", "over odd" -> {
                val mark=if(input.fault=="max odd")2400 else 2401
                fields[256]=tag(4,5000);fields[257]=tag(4,mark);fields[278]=tag(4,mark)
            }
        }
        val b=ByteBuffer.allocate(end).order(order)
        val sig=if(input.big)77.toByte() else 73.toByte()
        b.put(sig).put(sig).putShort(42).putInt(8).putShort(fields.size.toShort())
        var heap=2048
        for((id,f) in fields) {
            b.putShort(id.toShort()).putShort(f.kind.toShort()).putInt(f.count)
            if(f.bytes.size<=4) b.put(f.bytes).put(ByteArray(4-f.bytes.size))
            else {
                b.putInt(heap)
                val at=b.position()
                b.position(heap);b.put(f.bytes);heap=b.position();b.position(at)
            }
        }
        b.putInt(0)
        b.position(start)
        for(chunk in chunks)b.put(chunk)
        return b.array()
    }

    private fun frame(input:Input, check:()->Unit={}): RawFrame =
        checkNotNull(DngDecoder.parseHighBitDepthDng(tiff(input),0,null,true,check))

    private class Seen(data:ByteArray,private val start:Int) : PtcReadAt {
        private val original=PtcMemory(data)
        override val size=original.size
        val reads=mutableListOf<Pair<Long,Int>>()
        override fun readFully(offset:Long,target:ByteArray,length:Int) {
            if(offset>=start)reads+=offset to length
            original.readFully(offset,target,length)
        }
    }
    private fun trace(input:Input)=Seen(tiff(input),start)

    private fun verifyFixture(input:Input,patch:DngDensityProfile.CodePatch) {
        val (x,y)=geometry(input.odd)
        assertEquals(DngDensityProfile.Region(x,y),patch.region)
        val expected=ShortArray(4096){q(input,x+2*(it%64),y+2*(it/64)).toShort()}
        assertArrayEquals(expected,patch.values)
    }

    @Test fun mixedDepthsAndOddPhaseUseExactNativeWords() {
        for(odd in listOf(false,true)) for(depth in listOf(0,12,16)) {
            val n=Input(Role.NEGATIVE,depth,odd)
            val o=Input(Role.OPEN,if(depth==12)16 else 12,odd,big=true,boundary=true)
            val b=Input(Role.DARK,0,odd)
            val frame=frame(n)
            val (top,left)=if (odd) 5 to 7 else 4 to 6
            val width=259-left; val height=269-top
            assertEquals(width to height, frame.width to frame.height)
            assertArrayEquals(ShortArray(width*height) { q(n,left+it%width,top+it/width).toShort() }, frame.bayerData)
            val owner=frame.densityPrimary as DensityPrimary.Ready
            val open=trace(o);val dark=trace(b)
            val (N,O,B)=DngDensityProfile.readCodes(owner,open,dark)
            verifyFixture(n,N);verifyFixture(o,O);verifyFixture(b,B)
            assertEquals(64,dark.reads.size)
            assertTrue(dark.reads.all{it.second==254})
            assertTrue(open.reads.size>=3)
            assertEquals((open.size-start).toInt(),open.reads.sumOf{it.second})
            assertTrue(open.reads.all{it.second in 1..StrictLosslessStrip.CACHE_BYTES})
            assertTrue(open.reads.zipWithNext().all{(a,z)->a.first+a.second==z.first})
            val result=DngDensityProfile.evaluate(owner,trace(o),trace(b))
            val plain=frame(n.copy(depth=0)).densityPrimary as DensityPrimary.Ready
            assertEquals(result,DngDensityProfile.evaluate(plain,trace(o.copy(depth=0)),trace(b)))
            assertTrue(result.bands.all{abs(it.density+log10(it.transmission))<1e-15})
            if(depth!=0 && odd) {
                assertNull(owner.plane);assertNull(owner.pending);assertSame(owner.compact,N)
                assertEquals(RawCodeLevels.Unavailable(RawCodeLevels.Reason.ACTIVE_AREA),frame.rawCodeLevels)
                assertEquals(PtcProblem.ACTIVE_AREA,(frame.ptcPrimary as PtcPrimary.Denied).reason)
            } else if(depth!=0) {
                val pending=frame.rawCodeLevels as RawCodeLevels.LosslessPending
                assertSame(owner.pending,pending)
                val verdict=pending.verify(checkNotNull(frame.bayerData)){} as RawCodeLevels.Verified
                assertSame(verdict.densityPatch,N)
                assertNotNull(verdict.sfrInput)
                assertSame(verdict,pending.verify(frame.bayerData){})
                assertNull(owner.compact)
            }
        }
    }

    @Test fun completeEntropyButMissingEndCannotPublishAnyPatch() {
        val o=trace(Input(Role.OPEN,12))
        val b=trace(Input(Role.DARK,12,fault="missing EOI"))
        val ready=frame(Input(Role.NEGATIVE,16)).densityPrimary as DensityPrimary.Ready
        val failure=assertThrows(PtcDenied::class.java){DngDensityProfile.readCodes(ready,o,b)}
        assertEquals(PtcProblem.STORAGE,failure.reason)
        assertEquals((b.size-start).toInt(),b.reads.sumOf{it.second})
        val even=frame(Input(Role.NEGATIVE,12,fault="missing EOI"))
        val evenOwner=even.densityPrimary as DensityPrimary.Ready
        assertEquals(PtcProblem.STORAGE,assertThrows(PtcDenied::class.java){
            DngDensityProfile.evaluate(evenOwner,trace(Input(Role.OPEN,12)),trace(Input(Role.DARK,12)))
        }.reason)
        assertEquals(RawCodeLevels.Unavailable(RawCodeLevels.Reason.STORAGE),
            evenOwner.pending!!.verify(checkNotNull(even.bayerData)){})
        val odd=frame(Input(Role.NEGATIVE,16,odd=true,fault="missing EOI"))
        assertEquals(PtcProblem.STORAGE,(odd.densityPrimary as DensityPrimary.Denied).reason)
    }

    @Test fun strictMetadataFailurePrecedesBothReferences() {
        val primary=frame(Input(Role.NEGATIVE,12)).densityPrimary as DensityPrimary.Ready
        for((fault,reason) in listOf("iso" to PtcProblem.ISO,"unknown NR" to PtcProblem.PROCESSING,
            "old DNG" to PtcProblem.STORAGE,"multi" to PtcProblem.STORAGE,"tile" to PtcProblem.PROCESSING,
            "external JPEG table" to PtcProblem.PROCESSING,"sequence" to PtcProblem.PROCESSING,
            "opcode" to PtcProblem.PROCESSING)) {
            val o=trace(Input(Role.OPEN,12))
            val b=trace(Input(Role.DARK,16,fault=fault))
            val got=assertThrows(PtcDenied::class.java){DngDensityProfile.readCodes(primary,o,b)}
            assertEquals(fault,reason,got.reason)
            assertTrue(fault,o.reads.isEmpty() && b.reads.isEmpty())
        }
        for(fault in listOf("wrong precision","bad table","restart")) {
            val got=assertThrows(PtcDenied::class.java){DngDensityProfile.readCodes(primary,
                trace(Input(Role.OPEN,12)),trace(Input(Role.DARK,12,fault=fault)))}
            assertEquals(fault,PtcProblem.STORAGE,got.reason)
        }
    }

    @Test fun mixedWrapperDuplicateClipAndNegativeSignal() {
        val owner=frame(Input(Role.NEGATIVE)).densityPrimary as DensityPrimary.Ready
        val open=trace(Input(Role.OPEN,16))
        val duplicate=trace(Input(Role.OPEN,0,big=true))
        val result=assertThrows(DngDensityProfile.Refused::class.java){DngDensityProfile.evaluate(owner,open,duplicate)}
        assertEquals(DngDensityProfile.Problem.DUPLICATE,result.problem)
        val clipped=assertThrows(DngDensityProfile.Refused::class.java){DngDensityProfile.evaluate(owner,
            trace(Input(Role.OPEN,12)),trace(Input(Role.DARK,12,fault="clip")))}
        assertEquals(DngDensityProfile.Problem.CLIPPED,clipped.problem)
        val wrong=frame(Input(Role.NEGATIVE,12,fault="negative signal")).densityPrimary as DensityPrimary.Ready
        assertEquals(DngDensityProfile.Problem.RANGE,assertThrows(DngDensityProfile.Refused::class.java){
            DngDensityProfile.evaluate(wrong,trace(Input(Role.OPEN,16)),trace(Input(Role.DARK,0)))
        }.problem)
    }

    @Test fun cancellationAndOddCapDoNotKeepSourceOrCacheAPartialWitness() {
        val case=Input(Role.NEGATIVE,16,odd=true)
        var calls=0
        assertThrows(CancellationException::class.java){ frame(case) {if(++calls>240)throw CancellationException()} }
        val accepted=frame(case).densityPrimary as DensityPrimary.Ready
        assertNull(accepted.plane);assertNull(accepted.pending)
        assertEquals(4096,accepted.compact!!.values.size)
        assertNotEquals(accepted.captureId,(frame(case).densityPrimary as DensityPrimary.Ready).captureId)
        val exactLimit=DngDensityProfile.prepareSof3(tiff(case.copy(fault="max odd")),252*264,5000,2400,
            252,264,CfaPattern.BGGR,listOf(5,7,269,259)){}
        assertEquals(12_000_000,exactLimit.metadata.width*exactLimit.metadata.height)
        val tooLarge=assertThrows(PtcDenied::class.java){
            DngDensityProfile.prepareSof3(tiff(case.copy(fault="over odd")),252*264,5000,2401,
                252,264,CfaPattern.BGGR,listOf(5,7,269,259)){}
        }
        assertEquals(PtcProblem.STORAGE,tooLarge.reason)
        val oversized = object : PtcReadAt {
            override val size = PtcDngReader.MAX_BYTES+1
            override fun readFully(offset:Long,target:ByteArray,length:Int) = error("over cap must not read")
        }
        assertEquals(PtcProblem.STORAGE,assertThrows(PtcDenied::class.java){
            PtcDngReader.readDensity(oversized)
        }.reason)
        val even=frame(case.copy(odd=false)).densityPrimary as DensityPrimary.Ready
        val o=trace(Input(Role.OPEN,12));val b=trace(Input(Role.DARK,12))
        assertThrows(CancellationException::class.java){DngDensityProfile.readCodes(even,o,b){
            if(o.reads.size==1)throw CancellationException()
        }}
        assertEquals(1,o.reads.size);assertTrue(b.reads.isEmpty())
        assertEquals(8,DngDensityProfile.evaluate(even,trace(Input(Role.OPEN,12)),trace(Input(Role.DARK,0))).bands.size)
    }
}
