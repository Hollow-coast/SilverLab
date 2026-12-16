package com.silverlab.film.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilmIsoPriorityMeterTest {

    @Test
    fun anchorsSensorIsoToLoadedFilmStockWhenWithinHandheldShutter() {
        // Indoor scene: preview 10ms @ ISO 400 -> with 2.2x headroom = 8.8e9 ns*ISO -> 22ms @ ISO 400
        val (shutterNs, iso) = RawCameraController.computeFilmIsoPriorityExposure(
            previewExposureNs = 10_000_000L,
            previewIso = 400,
            postRawBoostPercent = 100,
            targetFilmIso = 400,
            minIso = 50,
            maxIso = 6400,
            minShutterNs = 100_000L,
            maxShutterNs = 1_000_000_000L
        )
        assertEquals(400, iso)
        assertEquals(22_000_000L, shutterNs)
    }

    @Test
    fun evLadderIsStrictlyMonotoneForSlideAndNegativeStocks() {
        for (stockIso in listOf(100, 400, 800)) {
            val baseExpNs = 10_000_000L
            val baseIso = 500
            val (sMinus, iMinus) = RawCameraController.computeFilmIsoPriorityExposure(
                previewExposureNs = baseExpNs / 4, // -2 EV
                previewIso = baseIso,
                postRawBoostPercent = 100,
                targetFilmIso = stockIso,
                minIso = 50,
                maxIso = 6400,
                minShutterNs = 100_000L,
                maxShutterNs = 1_000_000_000L
            )
            val (sZero, iZero) = RawCameraController.computeFilmIsoPriorityExposure(
                previewExposureNs = baseExpNs, // 0 EV
                previewIso = baseIso,
                postRawBoostPercent = 100,
                targetFilmIso = stockIso,
                minIso = 50,
                maxIso = 6400,
                minShutterNs = 100_000L,
                maxShutterNs = 1_000_000_000L
            )
            val (sPlus, iPlus) = RawCameraController.computeFilmIsoPriorityExposure(
                previewExposureNs = baseExpNs * 4, // +2 EV
                previewIso = baseIso,
                postRawBoostPercent = 100,
                targetFilmIso = stockIso,
                minIso = 50,
                maxIso = 6400,
                minShutterNs = 100_000L,
                maxShutterNs = 1_000_000_000L
            )
            val prodMinus = sMinus.toDouble() * iMinus
            val prodZero = sZero.toDouble() * iZero
            val prodPlus = sPlus.toDouble() * iPlus
            assertTrue("ISO $stockIso: -2EV ($prodMinus) must be < 0EV ($prodZero)", prodMinus < prodZero * 0.4)
            assertTrue("ISO $stockIso: 0EV ($prodZero) must be < +2EV ($prodPlus)", prodZero < prodPlus * 0.4)
        }
    }

    @Test
    fun darkSceneClampsHandheldShutterAndLiftsIsoGracefully() {
        val (shutterNs, iso) = RawCameraController.computeFilmIsoPriorityExposure(
            previewExposureNs = 33_333_333L,
            previewIso = 1600,
            postRawBoostPercent = 100,
            targetFilmIso = 100, // Ektachrome E100 in very dark room
            minIso = 50,
            maxIso = 6400,
            minShutterNs = 100_000L,
            maxShutterNs = 1_000_000_000L
        )
        assertEquals(RawCameraController.MAX_HANDHELD_SHUTTER_NS, shutterNs)
        assertTrue("ISO must lift above 100 in dark room (got $iso)", iso > 1000)
    }
}
