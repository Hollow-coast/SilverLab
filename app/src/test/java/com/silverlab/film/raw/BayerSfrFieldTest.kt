package com.silverlab.film.raw

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class BayerSfrFieldTest {
    private val black = listOf(80.0, 91.0, 102.0, 119.0)

    private fun input(area: RawCodeLevels.Region, plane: ShortArray = ShortArray(0), cfa: CfaPattern = CfaPattern.BGGR) =
        BayerSfrInput(plane, area, cfa, 65535, black)

    @Test fun rationalFitRejectsBeforeRoundingAndKeepsTheUpperBoundHalfOpen() {
        fun horizontal(n: Int) = input(RawCodeLevels.Region(6, 4, 6 + n, 4 + 640))
        fun vertical(n: Int) = input(RawCodeLevels.Region(6, 4, 6 + 640, 4 + n))
        for (f in listOf(SfrField.LEFT, SfrField.RIGHT)) assertNull(horizontal(511).window(f))
        for (f in listOf(SfrField.TOP, SfrField.BOTTOM)) assertNull(vertical(511).window(f))
        assertEquals(6, horizontal(512).window(SfrField.LEFT)!!.left)
        assertEquals(518, horizontal(512).window(SfrField.RIGHT)!!.right)
        assertEquals(4, vertical(512).window(SfrField.TOP)!!.top)
        assertEquals(516, vertical(512).window(SfrField.BOTTOM)!!.bottom)
        assertEquals(518, horizontal(513).window(SfrField.RIGHT)!!.right)
        assertEquals(516, vertical(513).window(SfrField.BOTTOM)!!.bottom)
        assertNotNull(horizontal(256).window(SfrField.CENTER))
        assertNotNull(vertical(256).window(SfrField.CENTER))
        assertNull(horizontal(255).window(SfrField.CENTER))
        assertNull(vertical(255).window(SfrField.CENTER))
    }

    @Test fun nativeAnchorsAndCenterMatchTheOriginalFormulaAcrossSpansAndOffsets() {
        val area = RawCodeLevels.Region(6, 4, 1247, 1091)
        val field = input(area)
        val x = listOf(188, 498, 808)
        val y = listOf(146, 418, 690)
        for ((i, choice) in SfrField.entries.withIndex()) {
            assertEquals(RawCodeLevels.Region(x[i % 3], y[i / 3], x[i % 3] + 256, y[i / 3] + 256),
                field.window(choice))
        }
        for (span in 256..1040) {
            val window = input(RawCodeLevels.Region(24, 10, 24 + span, 10 + span)).window(SfrField.CENTER)!!
            val old = ((span - 256) / 2) and -2
            assertEquals(24 + old, window.left)
            assertEquals(10 + old, window.top)
        }
        assertNull(input(RawCodeLevels.Region(1, 4, 1300, 1200)).window(SfrField.TOP_LEFT))
        val largest = input(RawCodeLevels.Region(0, 0, Int.MAX_VALUE - 1, Int.MAX_VALUE - 1))
            .window(SfrField.BOTTOM_RIGHT)!!
        assertEquals(1_610_612_606, largest.left)
        assertEquals(largest.left + 256, largest.right)
    }

    @Test fun everyFieldAddressSelectsOnlyTheVerifiedGreenRedSite() {
        val area = RawCodeLevels.Region(6, 4, 1247, 1091)
        val w = 1241
        val h = 1087
        fun word(x: Int, y: Int) = 1000 + (x * 131 + y * 4171 + x * y * 7) % 63_000
        val plane = ShortArray(w * h) { i -> word(i % w + area.left, i / w + area.top).toShort() }
        for ((cfa, offsets) in listOf(
            CfaPattern.RGGB to (1 to 0), CfaPattern.GRBG to (0 to 0),
            CfaPattern.GBRG to (1 to 1), CfaPattern.BGGR to (0 to 1))) {
            val proof = input(area, plane, cfa)
            for (field in SfrField.entries) {
                val (roi, patch) = proof.patch(plane, field)
                val (dx, dy) = offsets
                assertEquals(roi.originX + dx, roi.sampleX)
                assertEquals(roi.originY + dy, roi.sampleY)
                assertEquals(area, roi.nativeArea)
                assertEquals(black[2 * dy + dx], roi.black, 0.0)
                assertArrayEquals(IntArray(16_384) { i -> word(roi.sampleX + 2 * (i % 128), roi.sampleY + 2 * (i / 128)) },
                    patch)
            }
            assertArrayEquals(proof.patch(plane).words, proof.patch(plane, SfrField.CENTER).words)
        }
    }

    @Test fun wrongSourceGeometryAndCancellationCannotProduceAFieldResult() {
        val area = RawCodeLevels.Region(6, 4, 517, 600)
        val raw = ShortArray(511 * 596) { 2000 }
        val verified = input(area, raw)
        assertEquals(SlantedEdgeSfr.Refusal.SOURCE,
            assertThrows(SlantedEdgeSfr.Refused::class.java) {
                verified.patch(raw.copyOf(), SfrField.CENTER)
            }.reason)
        assertEquals(SlantedEdgeSfr.Refusal.SIZE,
            assertThrows(SlantedEdgeSfr.Refused::class.java) {
                verified.patch(raw, SfrField.RIGHT)
            }.reason)
        var rows = 0
        assertThrows(CancellationException::class.java) {
            verified.analyze(raw, SfrField.TOP) { if (++rows == 43) throw CancellationException() }
        }
        assertEquals(43, rows)
        assertEquals(SlantedEdgeSfr.Refusal.CONTRAST,
            assertThrows(SlantedEdgeSfr.Refused::class.java) {
                verified.analyze(raw, SfrField.TOP) {}
            }.reason)
    }
}
