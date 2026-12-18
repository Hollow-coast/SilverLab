package com.silverlab.film.engine

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GrainFieldTest {
    private val base = DevelopmentSettings(grainScale=1f)
    private fun field(s: DevelopmentSettings, crop:FloatArray = floatArrayOf(0f,0f,1f,1f),
                      w:Int = 3600, h:Int = 2400, profile: FilmProfileData? = null, table:Boolean=false) =
        GrainField.build(s,3600,2400,crop,w,h,profile,table,Rms48Geometry(3600,2400))

    @Test fun scannerSpectrumIsOptInAndStockSpecific() {
        val scan=base.copy(stock=FilmStocks.KODAK_VISION3_250D,grainMode=GrainMode.SCAN_16)
        assertEquals(-1f,field(scan).model[3],0f)
        assertEquals(-2f,field(scan.copy(stock=FilmStocks.KODAK_VISION3_500T)).model[3],0f)
        assertEquals(0f,field(scan.copy(grainScale=0f)).model[0],0f)
        assertEquals(10f/3.05f,field(scan).grid[2],1e-5f)
        for(s in listOf(scan.copy(stock=FilmStocks.KODAK_PORTRA_160),scan.copy(chemicalPushStops=1f))) {
            assertEquals(GrainMode.PHYSICAL,s.effectiveGrainMode)
            assertArrayEquals(field(s.copy(grainMode=GrainMode.PHYSICAL)).model,field(s).model,0f)
        }
    }

    @Test fun latticeSurvivesZoomAndIntensity() {
        val full = field(base).grid
        val crop = field(base.copy(grainScale=0.5f), floatArrayOf(.25f,.25f,.5f,.5f),1800,1200).grid
        assertEquals(full[2],crop[2],1e-6f)
        assertEquals(full[3],crop[3],1e-6f)
        assertEquals(full[2]*900,crop[0],0.001f)
        assertEquals(full[3]*600,crop[1],0.001f)
        assertEquals(full[2]*2,field(base,w=1800,h=1200).grid[2],1e-6f)
        assertEquals(full[3]*0.75f,field(base.copy(filmFormat=FilmFormat.HALF_FRAME)).grid[3],1e-6f)
    }

    @Test fun tableAndPhysicalAreExclusive() {
        assertEquals(0f,field(base,table=true).model[0],0f)
        assertEquals(0f,field(base.copy(grainScale=0f)).model[0],0f)
        assertTrue(field(base.copy(grainMode=GrainMode.TABLE),table=false).model[0]>0f)
    }

    @Test fun measuredProfileDoesNotLeakAcrossStocksOrDevelopment() {
        val dir=File("src/main/assets/filmprofiles").takeIf { it.isDirectory } ?: File("app/src/main/assets/filmprofiles")
        val hp=FilmProfileCodec.decode("hp5plus400",File(dir,"hp5plus400.slfp").readBytes())
        val pushed=base.copy(stock=FilmStocks.ILFORD_HP5_400,chemicalPushStops=2f)
        val f=field(pushed,profile=hp)
        assertEquals(10f/6.35f,f.grid[2],1e-5f)
        assertTrue(f.model[3]>0f)
        assertEquals(0f,field(pushed.copy(chemicalPushStops=0f),profile=hp).model[3],0f)
        assertEquals(0f,field(base.copy(chemicalPushStops=2f),profile=hp).model[3],0f)
        assertEquals(0f,field(pushed).model[3],0f)
    }

    @Test fun d65IsOptInAndNotAppliedToPushOrPrint() {
        val s=base.copy(inspectD65=true,viewAsNegative=true)
        assertTrue(ScanCalibration.available(s))
        assertFalse(ScanCalibration.available(s.copy(viewAsNegative=false)))
        assertFalse(ScanCalibration.available(s.copy(chemicalPushStops=1f)))
        assertNull(ScanCalibration.matrix(s,null))
        assertEquals(3,FilmStocks.ALL.count{ScanCalibration.available(s.copy(stock=it))})
    }
}

class ExportDimensionTest {
    @org.junit.Test fun nativeBayerOnHighTierOnlyWithinBudget() {
        assertEquals(4656,DeviceTier.HIGH.saveDimension(4656,3496))
        assertEquals(4656,DeviceTier.HIGH.saveDimension(3496,4656))
        assertEquals(4096,DeviceTier.HIGH.saveDimension(8192,6144))
        assertEquals(3072,DeviceTier.MID.saveDimension(4656,3496))
        assertEquals(2048,DeviceTier.LOW.saveDimension(4656,3496))
    }
}
