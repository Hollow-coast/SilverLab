package com.silverlab.film.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class PtcPairReadoutTest {
    private data class Entry(val type:Int,val count:Int,val bytes:ByteArray)

    private fun wire(
        member:Int=0, width:Int=151, height:Int=157, end:ByteOrder=ByteOrder.LITTLE_ENDIAN,
        clipped:Int=0, allEqual:Boolean=false, mark:Int=0, bad:String="",
    ): ByteArray {
        fun buffer(n:Int)=ByteBuffer.allocate(n).order(end)
        fun shorts(vararg q:Int)=Entry(3,q.size,buffer(2*q.size).apply { q.forEach { putShort(it.toShort()) } }.array())
        fun longs(vararg q:Int)=Entry(4,q.size,buffer(4*q.size).apply { q.forEach { putInt(it) } }.array())
        fun byte(vararg q:Int)=Entry(1,q.size,ByteArray(q.size) { q[it].toByte() })
        fun rat(n:Int,d:Int)=Entry(5,1,buffer(8).putInt(n).putInt(d).array())
        fun ascii(s:String)=Entry(2,s.length+1,(s+0.toChar()).toByteArray(Charsets.US_ASCII))
        val rows=39
        val strips=1+(height-1)/rows
        val top=4
        val left=6
        val bottom=height-1
        val right=width-1
        val stripLengths=IntArray(strips) { 2*width*minOf(rows,height-it*rows) }
        val root=sortedMapOf(
            254 to longs(0),256 to longs(width),257 to longs(height),258 to shorts(16),
            259 to shorts(1),262 to shorts(32803),271 to ascii("Fixture QA"),
            272 to ascii(if(bad=="model") "Different QA" else "Native PTC QA"),
            273 to longs(*IntArray(strips)),274 to shorts(if(bad=="orientation") 6 else 1),
            277 to shorts(1),278 to longs(rows),279 to longs(*stripLengths),34665 to longs(0),
            33421 to shorts(2,2),33422 to if(bad=="cfa") byte(2,1,1,0) else byte(0,1,1,2),
            50706 to byte(1,4,0,0),50710 to byte(0,1,2),50713 to shorts(2,2),
            50714 to shorts(400,401,403,if(bad=="black") 450 else 407),
            50717 to longs(if(bad=="white") 47001 else 48000),
            50829 to longs(if(bad=="odd") top+1 else top,left,bottom,right),
        )
        if(bad!="no-nr") root[50935]=when(bad) {"nr-positive"->rat(1,9);"nr-unknown"->rat(0,0);else->rat(0,1)}
        if(bad=="opcode") root[51008]=byte(0)
        if(bad=="iso-conflict") root[34855]=shorts(400)
        val exif=sortedMapOf(40961 to shorts(1))
        if(bad!="no-iso") exif[34855]=shorts(if(bad=="iso") 250 else 100)
        if(bad!="no-exposure") exif[33434]=when(bad) {
            "exposure"->rat(1,120)
            "exposure-0"->rat(1,0)
            else->rat(1,100)
        }
        val keys=root.keys.toMutableList().also { if(bad=="duplicate") it.add(1,it[0]) }
        val exifAt=8+6+12*keys.size
        root[34665]=longs(exifAt)
        val metaAt=exifAt+6+12*exif.size
        val rawAt=metaAt+keys.sumOf { root.getValue(it).bytes.size.takeIf { n->n>4 } ?:0 }+
            exif.values.sumOf {it.bytes.size.takeIf {n->n>4}?:0}
        val offsets=IntArray(strips) { rawAt+it*2*width*rows }
        if(bad=="overlap") offsets[1]=offsets[0]
        root[273]=longs(*offsets)
        if(bad=="overflow") root[257]=longs(-1)
        val b=buffer(rawAt+width*height*2+if(mark==0)0 else 19)
        b.put(if(end==ByteOrder.LITTLE_ENDIAN) 73 else 77)
        b.put(if(end==ByteOrder.LITTLE_ENDIAN) 73 else 77)
        b.putShort(42).putInt(8)
        var extra=metaAt
        fun table(vals:Map<Int,Entry>,ordered:List<Int>) {
            b.putShort(ordered.size.toShort())
            for (tag in ordered) {
                val f=vals.getValue(tag)
                b.putShort(tag.toShort()).putShort(f.type.toShort()).putInt(f.count)
                if(f.bytes.size<=4) {
                    b.put(f.bytes);repeat(4-f.bytes.size) {b.put(0)}
                } else {
                    b.putInt(extra)
                    val prev=b.position()
                    b.position(extra);b.put(f.bytes);extra=b.position();b.position(prev)
                }
            }
            b.putInt(0)
        }
        table(root,keys);table(exif,exif.keys.toList())
        b.position(rawAt)
        val ox=left+(((right-left-128)/2) and -2)
        val oy=top+(((bottom-top-128)/2) and -2)
        for(y in 0 until height) for(x in 0 until width) {
            val m=2*(y%2)+x%2
            val j=((y-oy)/2)*64+(x-ox)/2
            val inR=x in ox until ox+128 && y in oy until oy+128 && m==0
            val q=when {
                inR && j in 0 until clipped -> if(j%2==0) 0 else 65535
                mark!=0 && (x !in left until right || y !in top until bottom) -> 60477
                else -> 7000+m*400+17*x+5*y+member*(m+1)*(if(allEqual) 3 else ((x*11+y*3)%9)-1)
            }
            b.putShort(q.toShort())
        }
        return if(bad=="truncated") b.array().copyOf(b.capacity()-5) else b.array()
    }

    private fun actualA(bytes:ByteArray):PtcPrimary.Ready {
        val frame=DngDecoder.parseHighBitDepthDng(bytes,0,null,fromFilesForSfr=true)!!
        val a=frame.ptcPrimary as PtcPrimary.Ready
        assertSame(frame.bayerData,a.plane)
        return a
    }

    private fun report(a:ByteArray,b:ByteArray) =
        PtcPairStats.evaluate(actualA(a),PtcMemory(b))

    private fun refused(expected:PtcProblem, f:()->Unit) {
        try {f();fail("unexpected pass: $expected")}
        catch(e:PtcDenied) {assertEquals(expected,e.reason)}
    }

    @Test fun baselinePairSwapAndRawWordAlignment() {
        val a=wire()
        val b=wire(member=1,end=ByteOrder.BIG_ENDIAN)
        val first=report(a,b)
        val reverse=report(b,a)
        assertEquals(PtcPairStats.Region(14,16,128,128),first.region)
        assertEquals(first.region,reverse.region)
        for ((i,site) in first.sites.withIndex()) {
            val rev=reverse.sites[i]
            val dx=i%2
            val dy=i/2
            val diff=(0..63).flatMap { row -> (0..63).map { col ->
                val x=14+2*col+dx
                val y=16+2*row+dy
                -((i+1)*(((x*11+y*3)%9)-1)).toDouble()
            }}
            val mean=diff.average()
            val expected=diff.sumOf { (it-mean)*(it-mean) }/(2*(diff.size-1))
            assertEquals(listOf("R","G_R","G_B","B")[i],site.label)
            assertEquals(4096,site.valid)
            assertEquals(0,site.masked)
            assertEquals(expected,site.variance!!,1e-12)
            assertEquals(mean,site.drift!!,1e-12)
            assertEquals(site.meanA,rev.meanB)
            assertEquals(site.meanB,rev.meanA)
            assertEquals(-site.drift!!,rev.drift!!,0.0)
            assertEquals(site.variance,rev.variance)
        }
    }

    @Test fun constantDifferenceHasZeroTemporalVariance() {
        val got=report(wire(allEqual=true),wire(allEqual=true,member=1))
        got.sites.forEachIndexed { i,v ->
            assertEquals(-3.0*(i+1),v.drift!!,0.0)
            assertEquals(0.0,v.variance!!,0.0)
        }
    }

    @Test fun clampsNeitherCodeAndMasksExactlyOnePercent() {
        for (count in listOf(40,41,4096)) {
            val got=report(wire(),wire(member=1,clipped=count))
            assertEquals(count,got.sites[0].masked)
            assertEquals(4096-count,got.sites[0].valid)
            assertEquals(count==40,got.sites[0].variance!=null)
            assertTrue(got.sites.drop(1).all {it.masked==0 && it.variance!=null})
        }
    }

    @Test fun duplicateUsesCanonicalEntireActiveNativePlane() {
        val a=wire()
        val wrapped=wire(end=ByteOrder.BIG_ENDIAN,mark=1)
        assertFalse(a.contentEquals(wrapped))
        refused(PtcProblem.DUPLICATE) {report(a,wrapped)}
    }

    @Test fun rejectsUntypedOrIncompatibleMetadata() {
        val a=wire()
        for ((tag,reason) in mapOf(
            "model" to PtcProblem.IDENTITY,"orientation" to PtcProblem.ORIENTATION,
            "black" to PtcProblem.LEVELS,"white" to PtcProblem.LEVELS,"iso" to PtcProblem.ISO,
            "iso-conflict" to PtcProblem.ISO,"no-iso" to PtcProblem.ISO,
            "cfa" to PtcProblem.CFA,"no-exposure" to PtcProblem.EXPOSURE,
            "exposure" to PtcProblem.EXPOSURE,"exposure-0" to PtcProblem.EXPOSURE,
            "nr-positive" to PtcProblem.PROCESSING,"nr-unknown" to PtcProblem.PROCESSING,
            "no-nr" to PtcProblem.PROCESSING,"opcode" to PtcProblem.PROCESSING,
            "odd" to PtcProblem.ACTIVE_AREA,"truncated" to PtcProblem.STORAGE,
            "overlap" to PtcProblem.STORAGE,"duplicate" to PtcProblem.STORAGE,
            "overflow" to PtcProblem.STORAGE
        )) refused(reason) {report(a,wire(member=1,bad=tag))}
        refused(PtcProblem.TOO_SMALL) {report(wire(width=132),wire(width=132,member=1))}
        assertTrue(DngDecoder.parseHighBitDepthDng(wire(bad="no-nr"),0,null,fromFilesForSfr=true)!!.ptcPrimary is PtcPrimary.Denied)
        assertNull(DngDecoder.parseHighBitDepthDng(a,0,null)!!.ptcPrimary)
    }

    @Test fun boundedPositionalReadAndCancellationStopsBeforeTheRest() {
        val a=actualA(wire())
        val bytes=wire(member=1)
        var calls=0
        var bytesRead=0
        fun tracking(sizeOverride:Long)=object:PtcReadAt {
            override val size=sizeOverride
            override fun readFully(offset:Long,target:ByteArray,length:Int) {
                assertTrue(length<=64*1024 && offset>=0 && offset<=bytes.size-length)
                calls++;bytesRead+=length
                bytes.copyInto(target,0,offset.toInt(),offset.toInt()+length)
            }
        }
        for (length in listOf(-1L,PtcDngReader.MAX_BYTES+1)) {
            refused(PtcProblem.STORAGE) {PtcPairStats.evaluate(a,tracking(length))}
            assertEquals(0,calls)
        }
        try {
            PtcPairStats.evaluate(a,tracking(bytes.size.toLong())) {
                if(calls>45) throw CancellationException()
            }
            fail("cancelled scan returned a report")
        } catch (_:CancellationException) {
            assertTrue(calls>45 && bytesRead<bytes.size)
        }
        val result=PtcPairStats.evaluate(a,tracking(bytes.size.toLong()))
        assertEquals(4096,result.sites[0].valid)
    }
}
