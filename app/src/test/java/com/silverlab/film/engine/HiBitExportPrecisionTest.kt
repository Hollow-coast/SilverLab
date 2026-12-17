package com.silverlab.film.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class HiBitExportPrecisionTest {
    private val low = HiBitExportException.Reason.LOW_PRECISION_TARGET
    private val error = HiBitExportException.Reason.GL_FAILURE

    @Test fun floatAndHalfAreTheOnlyReadbackModes() {
        assertEquals(16, HiBitExportPrecision.requireReadback(HiBitExportPrecision.Readback.FLOAT).bytesPerPixel)
        assertEquals(8, HiBitExportPrecision.requireReadback(HiBitExportPrecision.Readback.HALF).bytesPerPixel)
        val missing = assertThrows(HiBitExportException::class.java) { HiBitExportPrecision.requireReadback(null) }
        assertEquals(HiBitExportException.Reason.NO_FLOAT_READBACK, missing.reason)
    }

    @Test fun probeRejectsEightBitGrid() {
        val (r, g, b) = HiBitExportPrecision.probeRgb
        fun u8(x: Float) = (x * 255).roundToInt() / 255f
        assertTrue(HiBitExportPrecision.matchesProbe(r, g, b))
        assertFalse(HiBitExportPrecision.matchesProbe(u8(r), u8(g), u8(b)))
        assertFalse(HiBitExportPrecision.matchesProbe(r, Float.NaN, b))
    }

    @Test fun onlyActuallyUsedLowPrecisionIntermediatesBlockMasters() {
        val p = HiBitExportPrecision
        p.requireInputs(true, false, false, d76 = true, usesLegacyHalation = true)
        p.requireInputs(true, true, false, d76 = false, usesLegacyHalation = false)
        p.requireInputs(true, true, true, d76 = false, usesLegacyHalation = true)
        assertEquals("linear source", assertThrows(HiBitExportException::class.java) {
            p.requireInputs(false, true, true, d76 = true, usesLegacyHalation = false)
        }.stage)
        assertEquals("linear denoise", assertThrows(HiBitExportException::class.java) {
            p.requireInputs(true, false, true, d76 = false, usesLegacyHalation = false)
        }.stage)
        assertEquals("active legacy halation", assertThrows(HiBitExportException::class.java) {
            p.requireInputs(true, true, false, d76 = false, usesLegacyHalation = true)
        }.stage)
        for (stage in listOf("final image", "active output LUT/table", "bound readback target")) {
            val fault = assertThrows(HiBitExportException::class.java) { p.requireTarget(false, stage) }
            assertEquals(low, fault.reason)
            assertEquals(stage, fault.stage)
        }
    }

    @Test fun queuedRenderErrorRejectsWithoutReadingStaleBuffer() {
        var didRead = false
        val fault = assertThrows(HiBitExportException::class.java) {
            HiBitExportPrecision.readStrip(128, { 0x0506 }) { didRead = true }
        }
        assertFalse(didRead)
        assertEquals(error, fault.reason)
        assertEquals("before readback row 128", fault.stage)
        assertEquals(0x0506, fault.glError)
    }

    @Test fun firstAndLaterReadFailureCannotBePassedToTheSink() {
        for (bad in 0..1) {
            val accepted = mutableListOf<Int>()
            val fault = assertThrows(HiBitExportException::class.java) {
                for (strip in 0..2) {
                    var read = false
                    HiBitExportPrecision.readStrip(768 - strip * 256, { if (read && strip == bad) 0x0500 else 0 }) {
                        read = true
                    }
                    accepted.add(strip)
                }
            }
            assertEquals((0 until bad).toList(), accepted)
            assertEquals("readback row " + (768 - bad * 256), fault.stage)
            assertEquals(0x0500, fault.glError)
        }
    }
}
