package com.silverlab.film.storage

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

class NegativeDensityStatsTest {
    /** Independent wire construction, with raw U16 input, no production density writer. */
    private fun packet(
        width: Int, height: Int, minutes: Int = 750, ev: Int = 0,
        code: (Int, Int) -> Int,
    ): ByteArray {
        val bodySize = width * height * 2
        val wire = ByteBuffer.allocate(64 + bodySize).order(ByteOrder.LITTLE_ENDIAN)
        wire.put(byteArrayOf(83, 76, 68, 49)).putShort(1).putShort(3).putInt(width).putInt(height)
            .putShort(minutes.toShort()).putShort(2000).putInt(ev).putInt(bodySize)
        "8d097d1d864c086d412f40e5f22a6d7c14bdd92821f936c16b796c83b9587716"
            .chunked(2).forEach { wire.put(it.toInt(16).toByte()) }
        wire.position(64)
        for (y in 0 until height) for (x in 0 until width) wire.putShort(code(x, y).toShort())
        val bytes = wire.array()
        wire.putInt(60, CRC32().apply { update(bytes, 0, 60); update(bytes, 64, bodySize) }.value.toInt())
        return bytes
    }

    private fun NegativeArchive.bytes() = ByteArrayOutputStream().also(::write).toByteArray()
    private fun NegativeArchive.gray16(): ByteArray =
        ByteArrayOutputStream().also { LinearTransmissionPng.write(this, it) }.toByteArray()

    private fun oddCode(x: Int, y: Int): Int = when {
        x in 33 until 97 && y in 97 until 161 -> 20000 + 17 * (y - 97) + 5 * (x - 33)
        y < 129 -> 250 + (x * 61 + y * 283) % 12000
        else -> 50000 + (x * 83 + y * 73) % 15536
    }

    @Test fun oddCenterFromTopLeft_matchesIndependentOracle() {
        val archive = NegativeArchive.decode(packet(131, 259, code = ::oddCode))
        val got = NegativeDensityStats.measure(archive)!!
        assertEquals(listOf(33, 97, 64, 4096), listOf(got.x, got.y, got.side, got.count))
        assertEquals(1.2630197604333562, got.meanD, 1e-12)
        assertEquals(0.0199796484156665, got.spatialSdD, 1e-12)
        assertEquals(1.2207217517357138, got.minD, 1e-12)
        assertEquals(1.3053177691309987, got.maxD, 1e-12)
        assertEquals(1.2625602632, got.transmissionEquivalentD, 1e-10)
        val flipped = NegativeArchive.decode(packet(131, 259) { x, y -> oddCode(x, 258 - y) })
        assertEquals(1.2959875925078201, NegativeDensityStats.measure(flipped)!!.meanD, 1e-12)
    }

    @Test fun fullDynamicRange_distinguishesTheTwoMeans() {
        val got = NegativeDensityStats.measure(NegativeArchive.decode(packet(64, 64) { x, _ ->
            if (x < 32) 0 else 65535
        }))!!
        assertEquals(0, got.x)
        assertEquals(0, got.y)
        assertEquals(2.0, got.meanD, 1e-12)
        assertEquals(2.0, got.spatialSdD, 1e-12)
        assertEquals(0.0, got.minD, 1e-12)
        assertEquals(4.0, got.maxD, 1e-12)
        assertEquals(0.3009865683871186, got.transmissionEquivalentD, 1e-12)
    }

    @Test fun exactVariance_forNearConstantHighAndConstantEndpoints() {
        val got = NegativeDensityStats.measure(NegativeArchive.decode(packet(64, 64) { x, y ->
            if (x == 0 && y == 0) 65534 else 65535
        }))!!
        assertEquals(9.53572498457789e-7, got.spatialSdD, 1e-12)
        assertEquals(3.9999999850986114, got.meanD, 1e-12)
        assertEquals(3.999999985097564, got.transmissionEquivalentD, 1e-12)
        for ((q, expected) in listOf(0 to 0.0,65535 to 4.0,32768 to 2.0000305180437934)) {
            val constant = NegativeDensityStats.measure(NegativeArchive.decode(packet(65, 65) { _, _ -> q }))!!
            assertEquals(0.0, constant.spatialSdD, 0.0)
            for (d in listOf(constant.minD, constant.maxD, constant.meanD, constant.transmissionEquivalentD)) {
                assertEquals(expected, d, 1e-12)
            }
        }
    }

    @Test fun tooSmallOnEitherAxis_doesNotPreventOpeningAndGray16() {
        for ((w,h) in listOf(63 to 66,66 to 63,1 to 1)) {
            val archive = NegativeArchive.decode(packet(w,h) { _, _ -> 0 })
            assertFalse(NegativeDensityStats.isAvailable(archive))
            assertNull(NegativeDensityStats.measure(archive))
            assertTrue(archive.gray16().isNotEmpty())
        }
    }

    @Test fun samePayloadDifferentReceiptAndImmutableOpenedBytes() {
        val source = packet(131, 259, code = ::oddCode)
        val archive = NegativeArchive.decode(source)
        val grayBefore = archive.gray16()
        val savedBytes = source.copyOf()
        val before = NegativeDensityStats.measure(archive)
        val differentReceipt = NegativeArchive.decode(packet(131, 259, 950, -2250, ::oddCode))
        assertNotEquals(archive.meta, differentReceipt.meta)
        assertEquals(before, NegativeDensityStats.measure(differentReceipt))
        packet(131,259) { _,_ -> 65535 }.copyInto(source)
        assertNotEquals(before, NegativeDensityStats.measure(NegativeArchive.decode(source)))
        assertEquals(before, NegativeDensityStats.measure(archive))
        assertArrayEquals(savedBytes, archive.bytes())
        assertArrayEquals(grayBefore, archive.gray16())
    }

    @Test fun archiveValidationRejectsCorruptOrWrongModeBeforeAnyDiagnostic() {
        val valid = packet(64, 64) { _, _ -> 44444 }
        val modifiedHeader = valid.copyOf().apply {
            this[6] = 1
            val crc = CRC32().also { it.update(this, 0, 60); it.update(this, 64, size - 64) }
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(60, crc.value.toInt())
        }
        val badCrc = valid.copyOf().apply { this[1000] = (this[1000].toInt() xor 1).toByte() }
        for (bad in listOf(modifiedHeader, badCrc)) {
            try {
                NegativeDensityStats.measure(NegativeArchive.decode(bad))
                fail("Invalid wire input reached the diagnostic")
            } catch (_: IllegalArgumentException) { /* expected */ }
        }
    }

    @Test fun cancellationBeforeOrDuringRead_neverReturnsPartialStats() {
        val a = NegativeArchive.decode(packet(64,64) { _,_ -> 23456 })
        for (stop in listOf(1,23,66)) {
            var checks = 0
            try {
                NegativeDensityStats.measure(a) { if (++checks == stop) throw CancellationException() }
                fail("Neither cancellation nor end-of-read was observed")
            } catch (_: CancellationException) {
                assertEquals(stop, checks)
            }
        }
        assertEquals(4096, NegativeDensityStats.measure(a)!!.count)
    }
}
