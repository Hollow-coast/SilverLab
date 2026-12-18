package com.silverlab.film.ui

import com.silverlab.film.engine.DevelopmentSettings
import com.silverlab.film.engine.Evidence
import com.silverlab.film.engine.EvidenceRecord
import com.silverlab.film.engine.FilmProfileCodec
import com.silverlab.film.engine.FilmStock
import com.silverlab.film.engine.FilmStocks
import com.silverlab.film.engine.GrainMode
import com.silverlab.film.engine.PhysicalTable
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class GrainProvenanceCaptionTest {
    private val dir = File("src/main/assets/filmprofiles/v2").takeIf(File::isDirectory)
        ?: File("app/src/main/assets/filmprofiles/v2")
    private fun profile(stock: FilmStock) = FilmProfileCodec.decode(
        stock.profileId!!, File(dir, "${stock.profileId}.slfp2").readBytes()
    )
    private val caption = GrainProvenanceCaption
    private val portra = FilmStocks.KODAK_PORTRA_160
    private val velvia = FilmStocks.FUJI_VELVIA_50
    private val tmax = FilmStocks.KODAK_TMAX_100
    private val vision = FilmStocks.KODAK_VISION3_500T

    @Test
    fun portraEstimateIsNotTheStatusMOrPrintGrainIndexReference() {
        val p = profile(portra)
        val s = DevelopmentSettings(stock = portra)
        assertEquals(9, portra.rmsGranularity)
        assertEquals("Kodak E-4051 • H&D (Status M)", portra.subtitle)
        assertEquals("Model RMS ≈9", caption.stock(portra, p, false))
        assertEquals("RMS модели ≈9", caption.stock(portra, p, true))
        assertEquals("Model RMS ≈9", caption.darkroom(s, p, GrainMode.PHYSICAL, false))
        assertNull(caption.referenceDetails(s, p, false))
        val portra400 = FilmStocks.KODAK_PORTRA_400
        assertEquals("Model RMS ≈11", caption.stock(portra400, profile(portra400), false))
    }

    @Test
    fun slideAndBwCardDescribeStockReferenceWhilePhysicalModeUsesModelCaption() {
        for ((film, number) in listOf(velvia to 9, tmax to 8)) {
            val p = profile(film)
            val s = DevelopmentSettings(stock = film)
            assertEquals("Ref RMS $number", caption.stock(film, p, false))
            assertEquals("RMS пасп. $number", caption.stock(film, p, true))
            assertEquals("Model RMS ≈$number", caption.darkroom(s, p, GrainMode.PHYSICAL, false))
            assertEquals("Ref RMS $number", caption.darkroom(s, p, GrainMode.RMS_48, false))
        }
        assertEquals("Film reference: RMS 9 · 48 µm · Dmin+1 · E-6 · no push/pull",
            caption.referenceDetails(DevelopmentSettings(stock = velvia), profile(velvia), false))
        assertEquals("Паспорт плёнки: RMS 8 · 48 мкм · Dmin+1 · D-76, 20°C · без push/pull",
            caption.referenceDetails(DevelopmentSettings(stock = tmax), profile(tmax), true))
    }

    @Test
    fun referenceFailsClosedForNonstandardPushAndUnsupportedOrMalformedRecords() {
        val p = profile(velvia)
        val s = DevelopmentSettings(stock = velvia)
        val pushed = s.copy(chemicalPushStops = 1f)
        assertNull(caption.referenceDetails(pushed, p, false))
        assertEquals("Model RMS ≈9", caption.darkroom(pushed, p, GrainMode.RMS_48, false))
        for (invalid in listOf(null, p.copy(physical = null), profile(tmax), p.copy(id = "unknown"))) {
            assertEquals("Model RMS ≈9", caption.stock(velvia, invalid, false))
            assertNull(caption.referenceDetails(s, invalid, false))
        }
        val invalidStock = velvia.copy(id = "wrong_stock")
        assertNull(caption.referenceDetails(s.copy(stock = invalidStock), p, false))
        assertNull(caption.referenceDetails(s.copy(stock = velvia.copy(profileId = "wrong_profile")), p, false))
        val physical = p.physical!!
        val original = physical.records.getValue("RMS4")
        for (record: EvidenceRecord in listOf(original.copy(kind = Evidence.MEASURED),
            original.copy(kind = Evidence.ESTIMATED), original.copy(units = "PGI"),
            original.copy(conditions = "48 um, net D=2"), original.copy(sha256 = "0".repeat(64)))) {
            val forged = p.copy(physical = physical.copy(records = physical.records + ("RMS4" to record)))
            assertEquals("Model RMS ≈9", caption.stock(velvia, forged, false))
            assertNull(caption.referenceDetails(s, forged, false))
        }
        for (invalidTable in listOf(PhysicalTable(0, 0, floatArrayOf()), PhysicalTable(1, 1, floatArrayOf(Float.NaN)))) {
            val malformed = p.copy(physical = physical.copy(tables = physical.tables + ("RMS4" to invalidTable)))
            assertNull(caption.referenceDetails(s, malformed, false))
        }
    }

    @Test
    fun scanTableAndReferenceNegativeNeverPresentMeasuredFrameRms() {
        val p = profile(vision)
        val scan = DevelopmentSettings(stock = vision, grainMode = GrainMode.SCAN_16)
        assertEquals("Scan proxy", caption.darkroom(scan, p, GrainMode.SCAN_16, false))
        assertEquals("Прокси скана", caption.darkroom(scan, p, GrainMode.SCAN_16, true))
        assertEquals("Model RMS ≈${vision.rmsGranularity}", caption.stock(vision, p, false))
        assertNull(caption.referenceDetails(scan, p, true))
        assertEquals("Model RMS ≈${vision.rmsGranularity}", caption.darkroom(
            scan.copy(chemicalPushStops = -.5f), p, GrainMode.SCAN_16, false))
        assertEquals("Modeled grain", caption.darkroom(scan, p, GrainMode.TABLE, false))
        val bw = DevelopmentSettings(stock = tmax, grainMode = GrainMode.RMS_48, d76Minutes = 7f)
        assertEquals("Grain bypass", caption.darkroom(bw, profile(tmax), GrainMode.RMS_48, false))
        assertEquals("Зерно отключено", caption.darkroom(bw, profile(tmax), GrainMode.RMS_48, true))
        assertTrue(caption.referenceDetails(bw, profile(tmax), false)!!.startsWith("Film reference:"))
    }
}
