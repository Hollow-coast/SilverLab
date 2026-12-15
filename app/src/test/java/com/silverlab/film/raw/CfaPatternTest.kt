package com.silverlab.film.raw

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CfaPatternTest {

    @Test
    fun camera2BayerConstantsMapOneToOne() {
        // android.hardware.camera2.CameraMetadata SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_*
        assertEquals(CfaPattern.RGGB, CfaPattern.fromCamera2(0))
        assertEquals(CfaPattern.GRBG, CfaPattern.fromCamera2(1))
        assertEquals(CfaPattern.GBRG, CfaPattern.fromCamera2(2))
        assertEquals(CfaPattern.BGGR, CfaPattern.fromCamera2(3))
    }

    @Test
    fun nonBayerArrangementsFallBackToRggbAndAreFlagged() {
        assertEquals(CfaPattern.RGGB, CfaPattern.fromCamera2(4)) // RGB
        assertEquals(CfaPattern.RGGB, CfaPattern.fromCamera2(5)) // MONO
        assertEquals(CfaPattern.RGGB, CfaPattern.fromCamera2(6)) // NIR
        assertEquals(CfaPattern.RGGB, CfaPattern.fromCamera2(null))

        assertTrue(CfaPattern.isBayerSensor(0))
        assertTrue(CfaPattern.isBayerSensor(3))
        assertFalse(CfaPattern.isBayerSensor(4))
        assertFalse(CfaPattern.isBayerSensor(5))
        assertFalse(CfaPattern.isBayerSensor(6))
        assertFalse(CfaPattern.isBayerSensor(null))
    }

    @Test
    fun codesMatchShaderUniformContract() {
        assertEquals(0, CfaPattern.RGGB.code)
        assertEquals(1, CfaPattern.GRBG.code)
        assertEquals(2, CfaPattern.GBRG.code)
        assertEquals(3, CfaPattern.BGGR.code)
    }
}
