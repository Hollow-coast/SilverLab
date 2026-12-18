package com.silverlab.film.storage

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class NegativeArchiveTest {
    private val independent = ("534c44310100030003000000020000006b03d007b3feffff0c0000008d097d1d864c086d412f40e5f22a6d7c14bdd92821f936c16b796c83b9587716" +
        "509bd3c50000002000400080ff9fffff").chunked(2).map{it.toInt(16).toByte()}.toByteArray()

    private fun NegativeArchive.bytes() = ByteArrayOutputStream().also(::write).toByteArray()
    private fun fail(f:()->Unit) {
        try { f(); fail("accepted malformed negative") }
        catch (_: IllegalArgumentException) {}
        catch (_: IllegalStateException) {}
        catch (_: java.io.EOFException) {}
    }

    @Test fun independentGoldenRoundtrip() {
        val built=NegativeArchive.Rows(NegativeArchive.Metadata(3,2,875,-333))
        val image=floatArrayOf(0f,.5f,1f,2f,2.5f,4f)
        built.append(0){image[it]}
        built.append(1){image[it+3]}
        assertArrayEquals(independent,built.finish().bytes())
        val decoded=NegativeArchive.decode(independent)
        assertEquals(NegativeArchive.Metadata(3,2,875,-333),decoded.meta)
        assertArrayEquals(independent,decoded.bytes())
        assertEquals(40959,decoded.codeAt(1,1))
        assertEquals(4.0,decoded.densityAt(2,1),0.0)
        assertEquals(1e-4,NegativeArchive.transmittance(decoded.codeAt(2,1)),1e-15)
        assertTrue(NegativeArchive.displayGray[40959]<NegativeArchive.displayGray[16384])
    }

    @Test fun checkedQuantizationAndCanonicalInputs() {
        for (d in listOf(0.0,0.231,0.531,1.0,1.4,2.3,3.9,4.0)) {
            assertEquals(d,4.0*NegativeArchive.quantize(d)/65535.0,2.0/65535+1e-14)
        }
        for (d in listOf(Double.NaN,Double.POSITIVE_INFINITY,-.0001,4.0001)) fail {NegativeArchive.quantize(d)}
        assertEquals(875,NegativeArchive.Metadata.fromSettings(3,2,8.754f,0f).minutesCenti)
        assertEquals(-333,NegativeArchive.Metadata.fromSettings(3,2,8.75f,-.33348f).evMilli)
        assertEquals(2500,NegativeArchive.Metadata.fromSettings(3,2,10f,2.5f).evMilli)
        fail {NegativeArchive.Metadata.fromSettings(3,2,8.75f,2.5001f)}
        fail {NegativeArchive.Metadata.fromSettings(3,2,5.9999f,0f)}
    }

    @Test fun noUnwrittenOrPermutedRows() {
        val r=NegativeArchive.Rows(NegativeArchive.Metadata(2,2,875,0))
        fail {r.append(1){.2f}}
        r.append(0){.2f}
        fail {r.finish()}
        fail {r.append(0){.2f}}
        r.append(1){.3f}
        assertTrue(r.finish().densityAt(1,1)>.29)
        fail {r.finish()}
    }

    @Test fun crcAndMetadataFailClosed() {
        val cases=listOf(4,6,8,12,16,18,20,24,28,60,64)
        for (offset in cases) {
            val edited=independent.copyOf()
            edited[offset]=(edited[offset].toInt() xor 1).toByte()
            fail {NegativeArchive.decode(edited)}
        }
        fail {NegativeArchive.decode(independent.copyOf(independent.size-1))}
        fail {NegativeArchive.decode(independent+byteArrayOf(1))}
        fail {NegativeArchive.decode(byteArrayOf(0x53,0x4c,0x44,0x31))}
        for ((offset,bad) in listOf(8 to 0,12 to 5000,20 to -2501,24 to 14,28 to 42)) {
            val badFile=independent.copyOf()
            val ints=ByteBuffer.wrap(badFile).order(ByteOrder.LITTLE_ENDIAN)
            ints.putInt(offset,bad)
            val crc=CRC32().apply {update(badFile,0,60);update(badFile,64,badFile.size-64)}
            ints.putInt(60,crc.value.toInt())
            fail {NegativeArchive.decode(badFile)}
        }
        fail {NegativeArchive.Metadata(4096,4096,875,0)}
    }

    @Test fun rowBoundariesStable() {
        val m=NegativeArchive.Metadata(3,521,600,0)
        val b=NegativeArchive.Rows(m)
        for (y in 0 until m.height) b.append(y){x->.22f + y*.005f + x*.001f}
        val actual=NegativeArchive.decode(b.finish().bytes())
        for (y in listOf(0,127,128,255,256,519,520)) {
            val ref=NegativeArchive.quantize((.22f+y*.005f+2*.001f).toDouble())
            assertEquals(ref,actual.codeAt(2,y))
        }
    }
}
