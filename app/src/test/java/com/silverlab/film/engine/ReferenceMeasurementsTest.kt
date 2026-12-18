package com.silverlab.film.engine

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ReferenceMeasurementsTest {
    private val dir=File("src/main/assets/filmprofiles/v2").takeIf(File::isDirectory) ?: File("app/src/main/assets/filmprofiles/v2")
    private fun profile(s:FilmStock) = FilmProfileCodec.decode(s.profileId!!, File(dir,"${s.profileId}.slfp2").readBytes())
    private val crop=floatArrayOf(0f,0f,1f,1f)
    private fun make(s:DevelopmentSettings,p:FilmProfileData?,c:FloatArray=crop,w:Int=4000,h:Int=3000,table:Boolean=false)=
        GrainField.build(s,4000,3000,c,w,h,p,table,Rms48Geometry(4000,3000))

    @Test fun sixReferencesUseOnlyTheirOwnManufacturerMeasurement() {
        for(stock in FilmStocks.DARKROOM_FAVORITES) {
            val p=profile(stock)
            val s=DevelopmentSettings(stock=stock,grainMode=GrainMode.RMS_48,grainScale=1f)
            val legacy=make(s.copy(grainMode=GrainMode.PHYSICAL),p)
            val rms=make(s,p)
            if(stock.profileId in setOf("tmax100","velvia50")) {
                assertEquals(-3f,rms.model[3],0f)
                val c=p.curveForChannel(if(stock.isMonochrome) 0 else 1)
                val range=c.densityMax-c.densityMin
                assertEquals(if(stock.isMonochrome) 0.008f else 0.009f,rms.model[0]*range,1e-6f)
                val netDensity = (if (stock.isReversal) 1f - rms.model[1] else rms.model[1]) * range
                assertEquals(1f, netDensity, 1e-5f)
                if (stock.isReversal) {
                    // AF3-0221E2 p.7 §17: absolute density is Dmin+1, not D=1.
                    assertTrue(c.densityMin > 0.05f)
                    assertEquals(c.densityMin + 1f, c.densityMin + netDensity, 1e-5f)
                    assertNotEquals(1f, c.densityMin + netDensity, 0.01f)
                }
                assertEquals(0f,make(s,p,table=true).model[0],0f)
                assertEquals(0f,make(s.copy(grainScale=0f),p).model[0],0f)
                assertEquals(1.5f*rms.model[0],make(s.copy(grainScale=1.5f),p).model[0],1e-7f)
                val push=s.copy(chemicalPushStops=1f)
                assertArrayEquals(make(push.copy(grainMode=GrainMode.PHYSICAL),p).model,make(push,p).model,0f)
            } else assertArrayEquals(legacy.model,rms.model,0f)
            assertNotEquals(-3f,make(s,null).model[3])
        }
    }

    @Test fun wrongStockAndEvidenceDontSelectRms() {
        val s=DevelopmentSettings(stock=FilmStocks.KODAK_TMAX_100,grainMode=GrainMode.RMS_48)
        assertNotEquals(-3f,make(s,profile(FilmStocks.FUJI_VELVIA_50)).model[3])
        val p=profile(s.stock);val ph=p.physical!!
        val forged=ph.records.toMutableMap(); forged["RMS4"]=forged.getValue("RMS4").copy(kind=Evidence.ESTIMATED)
        assertNotEquals(-3f,make(s,p.copy(physical=ph.copy(records=forged))).model[3])
    }

    @Test fun gridIsAbsoluteMicronsAndMatchesCroppedFilmArea() {
        val s=DevelopmentSettings(stock=FilmStocks.KODAK_TMAX_100,grainMode=GrainMode.RMS_48)
        val p=profile(s.stock)
        assertArrayEquals(floatArrayOf(0f,0f,8f,8f),make(s,p).grid,1e-6f)
        assertArrayEquals(floatArrayOf(8000f,6000f,8f,8f),make(s,p,floatArrayOf(.25f,.25f,.5f,.5f),2000,1500).grid,1e-5f)
        assertEquals(6f,make(s.copy(filmFormat=FilmFormat.HALF_FRAME),p).grid[2],1e-7f)
        assertEquals(16f,make(s,p,crop,2000,1500).grid[3],1e-7f)
    }

    @Test fun manufacturerMtfIsBracketedNeverExtrapolated() {
        val t=PhysicalTable(3,2,floatArrayOf(10f,120f,20f,60f,80f,40f))
        assertEquals(40f,ReferenceMeasurements.crossing(t,1,50f)!!,0.001f)
        assertNull(ReferenceMeasurements.crossing(t,1,10f))
        assertEquals(20f,ReferenceMeasurements.crossing(t,1,60f)!!,0.001f)
        val summaries=FilmStocks.DARKROOM_FAVORITES.associate { it.profileId to ReferenceMeasurements.mtfSummary(profile(it).physical) }
        assertNull(summaries["hp5plus400"]); assertEquals(5,summaries.values.count { it!=null })
        assertTrue(summaries.getValue("tmax100")!!.contains("Y —/—"))
        assertTrue(summaries.getValue("portra400")!!.matches(Regex(".*R [0-9.]+/— +G —/— +B —/—.*")))
        assertEquals("3–60",ReferenceMeasurements.mtfRange(profile(FilmStocks.KODAK_PORTRA_400).physical))
        assertTrue(summaries.getValue("velvia50")!!.contains("Y 47.8/—"))
    }
}

