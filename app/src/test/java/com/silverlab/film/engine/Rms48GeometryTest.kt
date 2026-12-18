package com.silverlab.film.engine

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class Rms48GeometryTest {
    private val s = DevelopmentSettings(stock = FilmStocks.KODAK_TMAX_100, grainMode = GrainMode.RMS_48)
    private val root = File("src/main/assets/filmprofiles/v2").takeIf(File::isDirectory)
        ?: File("app/src/main/assets/filmprofiles/v2")
    private fun profile(stock: FilmStock) =
        FilmProfileCodec.decode(stock.profileId!!, File(root,stock.profileId + ".slfp2").readBytes())

    @Test fun nondivisibleWorkingResizeDoesNotMovePhysicalCoordinates() {
        val real=Rms48Geometry.fromSource(5472,3648,0)
        val expectedOld=Rms48Geometry(2048,1365).extentUm(24000f).first
        assertEquals(36000f,real.extentUm(24000f).first,0f)
        assertEquals(8.791, expectedOld.toDouble()-36000.0,.003)
        val crop=floatArrayOf(.173f,.233f,.39f,.57f)
        val workingA=GrainField.build(s,2048,1365,crop,259,177,profile(s.stock),false,real)
        val workingB=GrainField.build(s,5472,3648,crop,259,177,profile(s.stock),false,real)
        assertArrayEquals(workingA.grid,workingB.grid,0f)
        assertArrayEquals(workingA.model,workingB.model,0f)
        val pitch = 24000f / 3648
        assertArrayEquals(floatArrayOf(crop[0]*5472*pitch,crop[1]*3648*pitch,
            crop[2]*5472*pitch/259,crop[3]*3648*pitch/177),workingB.grid,0f)
        val legacy=s.copy(grainMode=GrainMode.PHYSICAL)
        val untouched=GrainField.build(legacy,2048,1365,crop,259,177,profile(s.stock),false,real)
        val otherGeometry=GrainField.build(legacy,2048,1365,crop,259,177,profile(s.stock),false,
                                          Rms48Geometry(2113,1317))
        assertArrayEquals(untouched.grid,otherGeometry.grid,0f)
        assertArrayEquals(untouched.model,otherGeometry.model,0f)
        val cinema=s.copy(stock=FilmStocks.DARKROOM_FAVORITES.first { it.id=="kodak_vision3_500t" },grainMode=GrainMode.SCAN_16)
        val scanA=GrainField.build(cinema,2048,1365,crop,259,177,profile(cinema.stock),false,real)
        val scanB=GrainField.build(cinema,2048,1365,crop,259,177,profile(cinema.stock),false,Rms48Geometry(2113,1317))
        assertArrayEquals(scanA.grid,scanB.grid,0f)
        assertArrayEquals(scanA.model,scanB.model,0f)
    }

    @Test fun rotationGateAndPixelCentersMatchSeparateDoubleOracle() {
        for ((w,h) in listOf(1802 to 1198,640 to 384,8000 to 5333,1023 to 1501))
            for (rot in listOf(0,90,180,270))
                for (gate in listOf(18000f,24000f,56000f,102000f)) {
                    val swap=rot==90 || rot==270
                    val W=if(swap) h else w
                    val H=if(swap) w else h
                    val native=Rms48Geometry.fromSource(w,h,rot)
                    assertEquals(W,native.width); assertEquals(H,native.height)
                    val fullUm=doubleArrayOf(W.toDouble(),H.toDouble()).map{it*gate/minOf(W,H)}
                    val crop=floatArrayOf(.13f,.29f,.43f,.52f)
                    val outX=257;val outY=171
                    val grid=native.grid(gate,crop,outX,outY)
                    for ((i,j) in listOf(0 to 0, outX-1 to outY-1,73 to 101)) {
                        val actualX=grid[0]+(i+0.5f)*grid[2]
                        val actualY=grid[1]+(j+0.5f)*grid[3]
                        val exactX=fullUm[0]*(crop[0]+(i+.5)*crop[2]/outX)
                        val exactY=fullUm[1]*(crop[1]+(j+.5)*crop[3]/outY)
                        assertEquals(exactX,actualX.toDouble(),.022)
                        assertEquals(exactY,actualY.toDouble(),.022)
                    }
                    assertEquals(fullUm[0]*crop[2]/outX,grid[2].toDouble(),.00008)
                    assertEquals(fullUm[1]*crop[3]/outY,grid[3].toDouble(),.00008)
                }
    }
}
