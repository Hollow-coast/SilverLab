package com.silverlab.film.raw

import com.silverlab.film.ui.PtcPairFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class PtcSof3PairTest {
    private val w=263; private val h=271; private val offset=2048
    private val left=10;private val top=8;private val right=259;private val bottom=265
    private val rx=left+((right-left-128)/2 and -2)
    private val ry=top+((bottom-top-128)/2 and -2)
    private val white=4000
    private data class Wire(val depth:Int=12,val role:Int=0,val big:Boolean=false,val fault:String="")

    private fun q(wire:Wire,x:Int,y:Int):Int {
        val dx=x-rx;val dy=y-ry
        val phase=((y-top) and 1)*2+((x-left) and 1)
        val sample = 390+phase*640+(x*109+y*47+x*y*17)%1033
        val index=(dy/2)*64+dx/2
        if (wire.fault=="limits" && dx in 0..127 && dy in 0..127) {
            if (phase==0 && index<40) return if(index%2==0)0 else white
            if (phase==1 && index<41) return white
        }
        if (wire.fault=="outside" && x==left && y==top) return sample+1
        return if(x==0 && y==0) 0 else sample+wire.role*((x+17*y)%11-4)
    }

    private fun encode(source:Wire,y0:Int,rows:Int):ByteArray {
        val out=ByteArrayOutputStream()
        fun u16(q:Int){out.write(q ushr 8);out.write(q and 255)}
        fun segment(mark:Int,value:ByteArray){u16(0xff00+mark);u16(value.size+2);out.write(value)}
        u16(0xffd8)
        segment(0xc4,byteArrayOf(0)+ByteArray(16){if(it==4)17 else 0}+ByteArray(17){it.toByte()})
        segment(0xc3,ByteBuffer.allocate(9).put(source.depth.toByte()).putShort(rows.toShort()).putShort(w.toShort())
            .put(1).put(1).put(0x11).put(0).array())
        if(source.fault=="restart")segment(0xdd,byteArrayOf(0,1))
        segment(0xda,byteArrayOf(1,1,0,4,0,0))
        var acc=0;var bits=0
        fun emit(v:Int,n:Int){
            acc=(acc shl n) or v;bits+=n
            while(bits>=8){
                bits-=8
                val t=(acc ushr bits) and 255
                out.write(t);if(t==255)out.write(0)
                acc=acc and ((1 shl bits)-1)
            }
        }
        for (j in 0 until rows) for(x in 0 until w){
            val y=y0+j
            val p=when {
                j==0 && x==0 -> 1 shl (source.depth-1)
                j==0 -> q(source,x-1,y)
                x==0 -> q(source,x,y-1)
                else -> q(source,x-1,y)+q(source,x,y-1)-q(source,x-1,y-1)
            }
            val d=(q(source,x,y)-p).toShort().toInt()
            val n=32-Integer.numberOfLeadingZeros(abs(d))
            emit(n,5)
            if(n in 1..15)emit(if(d<0)d+(1 shl n)-1 else d,n)
        }
        if(bits>0){val n=8-bits;emit((1 shl n)-1,n)}
        if(source.fault!="no EOI")u16(0xffd9)
        return out.toByteArray()
    }

    private data class Tag(val kind:Int,val n:Int,val bytes:ByteArray)
    private fun dng(wire:Wire):ByteArray {
        val order=if(wire.big) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        fun o(size:Int)=ByteBuffer.allocate(size).order(order)
        fun tag(kind:Int,vararg arr:Int):Tag {
            val b=o(arr.size*when(kind){1->1;3->2;else->4})
            for(a in arr)when(kind){1->b.put(a.toByte());3->b.putShort(a.toShort());else->b.putInt(a)}
            return Tag(kind,arr.size,b.array())
        }
        fun fraction(n:Int,d:Int)=Tag(5,1,o(8).putInt(n).putInt(d).array())
        fun text(s:String)=Tag(2,s.length+1,s.toByteArray()+0.toByte())
        val rows=if(wire.fault=="multi")150 else h
        val chunks=(0 until h step rows).map { y->
            val n=minOf(rows,h-y)
            if(wire.depth!=0)encode(wire,y,n) else o(w*n*2).apply{
                for(yy in y until y+n)for(x in 0 until w)putShort(q(wire,x,yy).toShort())
            }.array()
        }
        var end=offset
        val offsets=chunks.map{val at=end;end+=it.size;at}
        val listed=sortedMapOf(
            254 to tag(4,0),256 to tag(4,w),257 to tag(4,h),258 to tag(3,if(wire.depth==0)16 else wire.depth),
            259 to tag(3,if(wire.depth==0)1 else 7),262 to tag(3,32803),271 to text("Synthetic"),
            272 to text("M31 test"),273 to tag(4,*offsets.toIntArray()),274 to tag(3,6),277 to tag(3,1),
            278 to tag(4,rows),279 to tag(4,*chunks.map{it.size}.toIntArray()),33421 to tag(3,2,2),33422 to tag(1,1,2,0,1),
            33434 to (if(wire.fault=="near shutter")fraction(100000,8000002) else fraction(1,80)),
            34855 to tag(3,if(wire.fault=="ISO")160 else 125),41986 to tag(3,if(wire.fault=="mode")0 else 1),
            50706 to tag(1,1,4,0,0),50708 to text("M31 fixture"),50713 to tag(3,2,2),
            50714 to tag(3,114,202,96,113),50717 to tag(4,white),
            50829 to tag(4,top,if(wire.fault=="odd")left+1 else left,bottom,right),
            50935 to fraction(0,if(wire.fault=="unknown")0 else 1),
        )
        when(wire.fault) {
            "opcode" -> listed[51008]=tag(1,1)
            "tile" -> listed[324]=tag(4,offset)
            "table" -> listed[347]=tag(1,255,216,255,217)
        }
        val b=o(end)
        val sig=if(wire.big)77.toByte() else 73.toByte()
        b.put(sig).put(sig).putShort(42).putInt(8).putShort(listed.size.toShort())
        var heap=1536
        for((id,t) in listed) {
            b.putShort(id.toShort()).putShort(t.kind.toShort()).putInt(t.n)
            if(t.bytes.size<=4)b.put(t.bytes).put(ByteArray(4-t.bytes.size)) else {
                b.putInt(heap)
                val at=b.position();b.position(heap);b.put(t.bytes);heap=b.position();b.position(at)
            }
        }
        b.putInt(0)
        b.position(offset)
        for(chunk in chunks)b.put(chunk)
        return b.array()
    }

    private fun current(wire:Wire):RawFrame =
        checkNotNull(DngDecoder.parseHighBitDepthDng(dng(wire),0,null,true))
    private fun ready(wire:Wire):PtcPrimary.Ready=current(wire).ptcPrimary as PtcPrimary.Ready

    private class Spy(val bytes:ByteArray) : PtcReadAt {
        override val size=bytes.size.toLong()
        val trace=mutableListOf<Pair<Long,Int>>()
        override fun readFully(offset:Long,target:ByteArray,length:Int) {
            if(offset>=2048)trace+=offset to length
            bytes.copyInto(target,0,offset.toInt(),offset.toInt()+length)
        }
    }

    @Test fun completeFourSitePairUsesSameWitnessAndOneBoundedReference() {
        val expected=PtcPairStats.evaluate(ready(Wire(depth=0)),PtcMemory(dng(Wire(0,1))))
        assertEquals(PtcPairStats.Region(rx,ry,128,128),expected.region)
        assertEquals(listOf("G_B","B","R","G_R"),expected.sites.map{it.label})
        for((site,moments) in expected.sites.withIndex()) {
            val xs=rx+site%2;val ys=ry+site/2
            val va=List(4096){q(Wire(),xs+2*(it%64),ys+2*(it/64)).toDouble()}
            val vb=List(4096){q(Wire(role=1),xs+2*(it%64),ys+2*(it/64)).toDouble()}
            val diff=va.zip(vb).map{(a,b)->a-b}
            val mean=diff.average()
            assertEquals(4096,moments.valid)
            assertEquals(va.average(),moments.meanA!!,1e-12)
            assertEquals(vb.average(),moments.meanB!!,1e-12)
            assertEquals(mean,moments.drift!!,1e-12)
            assertEquals(diff.sumOf{(it-mean)*(it-mean)}/8190,moments.variance!!,1e-12)
        }
        for((aDepth,bDepth) in listOf(12 to 12,16 to 16,0 to 12,16 to 0,12 to 16)) {
            val frame=current(Wire(aDepth))
            val a=frame.ptcPrimary as PtcPrimary.Ready
            if(aDepth!=0) {
                val pending=frame.rawCodeLevels as RawCodeLevels.LosslessPending
                assertSame(pending,a.losslessWitness)
                assertSame(frame.bayerData,a.plane)
                val verdict=pending.verify(a.plane){}
                assertTrue(verdict is RawCodeLevels.Verified)
                assertSame(verdict,pending.verify(a.plane){})
            }
            val b=Spy(dng(Wire(bDepth,1,big=true)))
            assertEquals(expected,PtcPairStats.evaluate(a,b))
            if(bDepth!=0) {
                assertTrue(b.trace.size>=3 && b.trace.all{it.second<=32768})
                assertTrue(b.trace.zipWithNext().all{(p,n)->p.first+p.second==n.first})
                assertEquals(b.bytes.size-offset,b.trace.sumOf{it.second})
            }
        }
    }

    @Test fun clippingBoundaryAndFullActiveDuplicateNotJustPatch() {
        val a=ready(Wire())
        val masked=PtcPairStats.evaluate(a,PtcMemory(dng(Wire(16,1,fault="limits"))))
        assertEquals(40,masked.sites[0].masked);assertNotNull(masked.sites[0].variance)
        assertEquals(41,masked.sites[1].masked);assertNull(masked.sites[1].variance)
        assertEquals(PtcProblem.DUPLICATE,assertThrows(PtcDenied::class.java){
            PtcPairStats.evaluate(a,PtcMemory(dng(Wire(0,big=true))))
        }.reason)
        val outside=PtcPairStats.evaluate(a,PtcMemory(dng(Wire(16,fault="outside"))))
        assertTrue(outside.sites.all{it.drift==0.0 && it.variance==0.0})
    }

    @Test fun allMetadataComparedBeforeReferenceEntropyAndOldPlainToleranceRetained() {
        val a=ready(Wire())
        for((fault,reason) in mapOf("ISO" to PtcProblem.ISO,"unknown" to PtcProblem.PROCESSING,
            "mode" to PtcProblem.PROCESSING,"near shutter" to PtcProblem.EXPOSURE,"tile" to PtcProblem.PROCESSING,
            "table" to PtcProblem.PROCESSING,"opcode" to PtcProblem.PROCESSING,"multi" to PtcProblem.STORAGE,
            "odd" to PtcProblem.ACTIVE_AREA)) {
            val b=Spy(dng(Wire(16,1,fault=fault)))
            assertEquals(fault,reason,assertThrows(PtcDenied::class.java){PtcPairStats.evaluate(a,b)}.reason)
            assertTrue(fault,b.trace.isEmpty())
        }
        val old=ready(Wire(0))
        for(fault in listOf("mode","near shutter")) {
            val standard=PtcPairStats.evaluate(old,PtcMemory(dng(Wire(0,1))))
            assertEquals(standard,PtcPairStats.evaluate(old,PtcMemory(dng(Wire(0,1,fault=fault)))))
        }
        assertEquals(PtcProblem.ACTIVE_AREA,(current(Wire(fault="odd")).ptcPrimary as PtcPrimary.Denied).reason)
    }

    @Test fun noPartialEndAndNoOtherAPhysicalPlaneCanLaunderProof() {
        val a=ready(Wire())
        val b=Spy(dng(Wire(16,1,fault="no EOI")))
        assertEquals(PtcProblem.STORAGE,assertThrows(PtcDenied::class.java){PtcPairStats.evaluate(a,b)}.reason)
        assertEquals(b.bytes.size-offset,b.trace.sumOf{it.second})
        for(fault in listOf("no EOI","restart")) {
            val invalid=ready(Wire(fault=fault))
            val untouched=Spy(dng(Wire(12,1)))
            assertEquals(PtcProblem.STORAGE,assertThrows(PtcDenied::class.java){
                PtcPairStats.evaluate(invalid,untouched)
            }.reason)
            assertTrue(untouched.trace.isEmpty())
        }
        val stale=PtcPrimary.Ready(a.metadata,a.plane.clone(),a.strictPeerMode,a.losslessWitness)
        val untouched=Spy(dng(Wire(12,1)))
        assertEquals(PtcProblem.STORAGE,assertThrows(PtcDenied::class.java){
            PtcPairStats.evaluate(stale,untouched)
        }.reason)
        assertTrue(untouched.trace.isEmpty())
    }

    @Test fun providerCancellationWhileActiveIsTerminalAndWorkerCloses() = runBlocking {
        val a=ready(Wire())
        val closed=AtomicInteger()
        val aborted=withTimeout(4000) {
            PtcPairFiles.evaluateScoped(a,open={
                object:PtcPairFiles.ScopedPairSource {
                    override val size=4000L
                    override fun readFully(offset:Long,target:ByteArray,length:Int) {throw CancellationException("provider")}
                    override fun verifyUnchanged() {error("no result")}
                    override fun close() {closed.incrementAndGet()}
                }
            },cancelOpen={error("request is still active")})
        }
        assertEquals(PtcPairFiles.Outcome.Refused(PtcProblem.UNREADABLE),aborted)
        assertEquals(1,closed.get())
        val abortedBeforeOpen=withTimeout(4000) {
            PtcPairFiles.evaluateScoped(a,open={throw CancellationException("provider open")},cancelOpen={})
        }
        assertEquals(PtcPairFiles.Outcome.Refused(PtcProblem.UNREADABLE),abortedBeforeOpen)
    }

    @Test fun changedReferenceAfterEntropyIsNeverPublishedAndWorkerCloses() = runBlocking {
        val a=ready(Wire(depth=16))
        val b=dng(Wire(12,1))
        val verified=AtomicInteger();val closed=AtomicInteger()
        suspend fun tryProvider(changed:Boolean)=withTimeout(4000) {
            PtcPairFiles.evaluateScoped(a,open={
                object:PtcPairFiles.ScopedPairSource {
                    override val size=b.size.toLong()
                    override fun readFully(offset:Long,target:ByteArray,length:Int) {
                        b.copyInto(target,0,offset.toInt(),offset.toInt()+length)
                    }
                    override fun verifyUnchanged() {
                        verified.incrementAndGet()
                        if(changed) denyPtc(PtcProblem.UNREADABLE)
                    }
                    override fun close() {closed.incrementAndGet()}
                }
            },cancelOpen={})
        }
        assertEquals(PtcPairFiles.Outcome.Refused(PtcProblem.UNREADABLE),tryProvider(true))
        assertEquals(1,verified.get());assertEquals(1,closed.get())
        assertTrue(tryProvider(false) is PtcPairFiles.Outcome.Ready)
        assertEquals(2,verified.get());assertEquals(2,closed.get())
    }

    @Test fun actualUserCancellationNeverClosesUnderReferenceRead() = runBlocking {
        val a=ready(Wire())
        val b=dng(Wire(16,1))
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val cancellation=CountDownLatch(1)
        val finallyClosed=CountDownLatch(1)
        val closed=AtomicInteger()
        val job=async {
            PtcPairFiles.evaluateScoped(a,open={ active ->
                object:PtcPairFiles.ScopedPairSource {
                    override val size=b.size.toLong()
                    override fun readFully(offset:Long,target:ByteArray,length:Int) {
                        if(offset>=2048) {
                            entered.countDown()
                            assertTrue(release.await(5,TimeUnit.SECONDS))
                        }
                        active()
                        assertEquals(0,closed.get())
                        b.copyInto(target,0,offset.toInt(),offset.toInt()+length)
                    }
                    override fun verifyUnchanged() {error("cancelled")}
                    override fun close() {closed.incrementAndGet();finallyClosed.countDown()}
                }
            },cancelOpen={cancellation.countDown()})
        }
        try {
            withContext(Dispatchers.IO){assertTrue(entered.await(5,TimeUnit.SECONDS))}
            job.cancel()
            withContext(Dispatchers.IO){assertTrue(cancellation.await(5,TimeUnit.SECONDS))}
            assertEquals(0,closed.get())
        } finally { release.countDown() }
        job.join()
        withContext(Dispatchers.IO){assertTrue(finallyClosed.await(5,TimeUnit.SECONDS))}
        assertEquals(1,closed.get())
        assertTrue(job.isCancelled)
    }
}
