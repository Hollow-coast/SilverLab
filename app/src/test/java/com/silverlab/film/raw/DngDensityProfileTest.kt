package com.silverlab.film.raw

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.log10
import org.junit.Assert.*
import org.junit.Test

class DngDensityProfileTest {
    private val side = 64
    private val white = 48_000
    private val region = DngDensityProfile.Region(38, 39)
    private val dark = ShortArray(4096) { (300 + it % 37).toShort() }
    private val open = ShortArray(4096) { (dark[it] + 4_000 + 4 * (it % 128)).toShort() }
    private val negative = ShortArray(4096) {
        val stripe = it % 64 / 8
        val delta = (open[it] - dark[it]) * (stripe + 1) / 10 + if (it % 2 == 0) 100 else -100
        (dark[it] + delta).toShort()
    }

    @Test fun usesRatioOfMeansAndPhysicalGRedPitchNotMeanLog() {
        val report = DngDensityProfile.fromCodes(region, white, negative, open, dark)
        assertEquals(region, report.region)
        assertEquals(8, report.bands.size)
        for ((i, b) in report.bands.withIndex()) {
            val sites = (0 until 4096).filter { it % 64 / 8 == i }
            assertEquals(512, sites.size)
            assertEquals(i + 1, b.index)
            assertEquals(38 + 16 * i, b.firstX)
            val n = sites.map { (negative[it] - dark[it]).toDouble() }.average()
            val o = sites.map { (open[it] - dark[it]).toDouble() }.average()
            assertEquals(n, b.signalDn, 0.0)
            assertEquals(o, b.openDn, 0.0)
            assertEquals(n / o, b.transmission, 0.0)
            assertEquals(-log10(n / o), b.density, 1e-15)
            val pixelLog = sites.map { -log10((negative[it] - dark[it]).toDouble() / (open[it] - dark[it])) }.average()
            assertTrue(kotlin.math.abs(b.density - pixelLog) > 1e-5)
        }
    }

    @Test fun unityIsExactlyZeroWithDifferentMeasuredCodes() {
        val candidate = ShortArray(4096) { (open[it] + if (it % 2 == 0) -4 else 4).toShort() }
        DngDensityProfile.fromCodes(region, white, candidate, open, dark).bands.forEach {
            assertEquals(1.0, it.transmission, 0.0)
            assertEquals(0.0.toBits(), it.density.toBits())
        }
    }

    @Test fun duplicateUsesOnlyTheMeasurementAndAllThreePairs() {
        for ((n, o, b) in listOf(Triple(open, open.copyOf(), dark), Triple(dark, open, dark.copyOf()),
            Triple(negative, dark.copyOf(), dark))) {
            val caught = assertThrows(DngDensityProfile.Refused::class.java) {
                DngDensityProfile.fromCodes(region, white, n, o, b)
            }
            assertEquals(DngDensityProfile.Problem.DUPLICATE, caught.problem)
            assertNull(caught.strip)
        }
    }

    @Test fun clippingAnyRoleFailsAtomicallyAndWeakestAcceptedCodesAreExact() {
        val D = DngDensityProfile
        for (role in DngDensityProfile.Role.entries) {
            val inputs = listOf(negative.copyOf(), open.copyOf(), dark.copyOf())
            inputs[role.ordinal][4095] = white.toShort() // exact declared white, final band
            val got = assertThrows(DngDensityProfile.Refused::class.java) {
                D.fromCodes(region, white, inputs[0], inputs[1], inputs[2])
            }
            assertEquals(DngDensityProfile.Problem.CLIPPED, got.problem)
            assertEquals(role, got.role)
            assertEquals(8, got.strip)
        }
        fun plus(amount: Int) = ShortArray(4096) { (dark[it] + amount).toShort() }
        fun reason(n: Int, o: Int) = assertThrows(DngDensityProfile.Refused::class.java) {
            D.fromCodes(region, white, plus(n), plus(o), dark)
        }.problem
        assertEquals(DngDensityProfile.Problem.WEAK_OPEN, reason(16,31))
        assertEquals(DngDensityProfile.Problem.WEAK_NEGATIVE, reason(7,32))
        assertEquals(DngDensityProfile.Problem.RANGE, reason(33,32))
        assertEquals(0.25, D.fromCodes(region,white,plus(8),plus(32),dark).bands[0].transmission,0.0)
    }

    @Test fun cancellationCannotReturnPrefixEvenAfterSeveralBands() {
        var checks = 0
        assertThrows(CancellationException::class.java) {
            DngDensityProfile.fromCodes(region, white, negative, open, dark) {
                if (++checks == 190) throw CancellationException()
            }
        }
        assertEquals(190, checks)
        assertEquals(8, DngDensityProfile.fromCodes(region, white, negative, open, dark).bands.size)
    }

    private data class Field(val size: Int, val type: Int, val bytes: ByteArray)
    private val w = 157
    private val h = 153
    private val rawAt = 4096

    /** TIFF writer used only in JVM; all usable codes are patterned from ActiveArea (5,7), not stored (0,0). */
    private fun file(role: Int, order: ByteOrder, iso: Int = 125, exposureMode: Int = 1): ByteArray {
        fun shorts(vararg a: Int) = Field(a.size, 3, ByteBuffer.allocate(a.size * 2).order(order)
            .apply { a.forEach { putShort(it.toShort()) } }.array())
        fun longs(vararg a: Int) = Field(a.size, 4, ByteBuffer.allocate(a.size * 4).order(order)
            .apply { a.forEach(::putInt) }.array())
        fun ration(n: Int, d: Int) = Field(1, 5, ByteBuffer.allocate(8).order(order).putInt(n).putInt(d).array())
        fun bytes(vararg a: Int) = Field(a.size, 1, ByteArray(a.size) { a[it].toByte() })
        fun text(s: String) = Field(s.length+1,2,(s + 0.toChar()).toByteArray(Charsets.US_ASCII))
        val tags = sortedMapOf(
            254 to longs(0),256 to longs(w),257 to longs(h),258 to shorts(16),259 to shorts(1),
            262 to shorts(32803),271 to text("Test"),272 to text("Test M27"),
            273 to longs(rawAt),274 to shorts(6),277 to shorts(1),278 to longs(h),279 to longs(2 * w * h),
            33421 to shorts(2,2),33422 to bytes(0,1,1,2),33434 to ration(1,80),34855 to shorts(iso),
            41986 to shorts(exposureMode),50706 to bytes(1,4,0,0),50713 to shorts(2,2),
            50714 to shorts(401,407,414,416),50717 to longs(white),
            50829 to longs(5,7,151,155),50935 to ration(0,1)
        )
        val b = ByteBuffer.allocate(rawAt + 2 * w * h).order(order)
        val endian = if (order == ByteOrder.LITTLE_ENDIAN) 73 else 77
        b.put(endian.toByte()).put(endian.toByte()).putShort(42).putInt(8).putShort(tags.size.toShort())
        var extra = 1024
        for ((id, f) in tags) {
            b.putShort(id.toShort()).putShort(f.type.toShort()).putInt(f.size)
            if (f.bytes.size <= 4) b.put(f.bytes).put(ByteArray(4-f.bytes.size))
            else {
                b.putInt(extra)
                val remember = b.position()
                b.position(extra); b.put(f.bytes); extra = b.position()
                b.position(remember)
            }
        }
        b.putInt(0)
        b.position(rawAt)
        for (y in 0 until h) for (x in 0 until w) {
            val phase = 2 * ((y-5) and 1) + ((x-7) and 1)
            val baseline = 290 + (x * y) % 71
            val value = if (phase != 1) 8000+phase*1000 else baseline + when (role) {
                0 -> (4000 + 8*x + 4*y)/2
                1 -> 4000 + 8*x + 4*y
                else -> 0
            }
            b.putShort(value.toShort())
        }
        return b.array()
    }

    private class Watch(raw: ByteArray, val rawAt: Int) : PtcReadAt {
        private val base = PtcMemory(raw)
        override val size = base.size
        val raster = ArrayList<Pair<Long,Int>>()
        override fun readFully(offset: Long, target: ByteArray, length: Int) {
            if (offset >= rawAt) raster.add(offset to length)
            base.readFully(offset, target, length)
        }
    }

    @Test fun nativeOwnedOddPhaseAndMetadataBeforeAnyReferenceRow() {
        val order = ByteOrder.LITTLE_ENDIAN
        val frame = DngDecoder.parseHighBitDepthDng(file(0,order),0,null,fromFilesForSfr=true)!!
        val owned = frame.densityPrimary as DensityPrimary.Ready
        assertSame(frame.bayerData, owned.plane)
        assertEquals(7, owned.storageX)
        assertEquals(5, owned.storageY)
        assertEquals(148, owned.stride)
        assertTrue(frame.ptcPrimary is PtcPrimary.Denied)
        assertEquals(PtcProblem.ACTIVE_AREA, (frame.ptcPrimary as PtcPrimary.Denied).reason)
        val o = Watch(file(1,ByteOrder.BIG_ENDIAN),rawAt)
        val b = Watch(file(2,order),rawAt)
        val ok = DngDensityProfile.evaluate(owned,o,b)
        assertEquals(DngDensityProfile.Region(18,13),ok.region)
        ok.bands.forEach { assertEquals(0.5,it.transmission,0.0) }
        for (trace in listOf(o.raster,b.raster)) {
            assertEquals(side,trace.size)
            for ((y, io) in trace.withIndex()) {
                assertEquals(rawAt + 2L*((13+2*y)*w+18),io.first)
                assertEquals(254,io.second)
            }
        }
        for ((reason, broken) in listOf(PtcProblem.ISO to file(2,order,iso=250),
            PtcProblem.PROCESSING to file(2,order,exposureMode=0))) {
            val never = Watch(file(1,order),rawAt)
            val mismatch = Watch(broken,rawAt)
            val error = assertThrows(PtcDenied::class.java) {DngDensityProfile.evaluate(owned,never,mismatch)}
            assertEquals(reason,error.reason)
            assertEquals(0,never.raster.size)
            assertEquals(0,mismatch.raster.size)
        }
        assertNotEquals(owned.captureId,
            (DngDecoder.parseHighBitDepthDng(file(0,order),0,null,fromFilesForSfr=true)!!.densityPrimary as DensityPrimary.Ready).captureId)
        assertNull(DngDecoder.parseHighBitDepthDng(file(0,order),0,"saved-camera.dng")!!.densityPrimary)
    }
}
