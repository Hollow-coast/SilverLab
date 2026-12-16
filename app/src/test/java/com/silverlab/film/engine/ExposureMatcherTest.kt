package com.silverlab.film.engine

import com.silverlab.film.raw.CfaPattern
import com.silverlab.film.raw.RawFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

class ExposureMatcherTest {
    private fun decodeAsset(id: String): FilmProfileData =
        FilmProfileCodec.decode(id, File("src/main/assets/filmprofiles/$id.slfp").readBytes())

    private fun syntheticFrame(greyValue: Short): RawFrame {
        val w = 64; val h = 64
        val bayer = ShortArray(w * h) { greyValue }
        return RawFrame(
            width = w, height = h, bayerData = bayer, cfaPattern = CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f), whiteLevel = 1023f,
            wbGains = floatArrayOf(1f, 1f, 1f),
            colorMatrix = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        )
    }

    @Test fun rawMedianUsesBlackWhiteNormalization() {
        val dark = ExposureMatcher.rawMedianLinearLuma(syntheticFrame(73))
        // (73 - 64) / (1023 - 64) = 0.00938
        assertEquals(0.00938f, dark, 1e-4f)
    }

    @Test fun autoExposureLiftsDarkRawToLivePreviewMedian() {
        val settings = DevelopmentSettings(
            stock = FilmStocks.KODAK_PORTRA_400,
            scanner = ScannerProfiles.NORITSU_HS1800
        )
        val profile = decodeAsset("portra400")
        val rawMed = 0.00938f
        val previewMedian = 0.42f
        val ev = ExposureMatcher.estimateAutoExposureEv(previewMedian, rawMed, settings, 5500, profile)
        assertTrue("dark RAW should be lifted, ev=$ev", ev in 1.5f..4.6f)
        // Applying the computed EV to the RAW median must land the developed neutral luma at previewMedian.
        val lin = floatArrayOf(rawMed * 2f.pow(ev), rawMed * 2f.pow(ev), rawMed * 2f.pow(ev))
        val d = Sensitometry.developedDensity(lin, settings.stock, 5500, settings.scannerWb, 0f, 0f, 0f, null, profile)
        val out = Sensitometry.stage2ToLinear(d, settings.stock, settings.scanner, profile = profile)
        val luma = 0.2126f * Sensitometry.linearToSrgb(out[0]) + 0.7152f * Sensitometry.linearToSrgb(out[1]) + 0.0722f * Sensitometry.linearToSrgb(out[2])
        assertEquals(previewMedian, luma, 0.02f)
    }

    @Test fun autoExposureIsZeroWhenPreviewMissingOrRawAlreadyMatched() {
        val settings = DevelopmentSettings()
        assertEquals(0f, ExposureMatcher.estimateAutoExposureEv(-1f, 0.01f, settings, 5500, null), 0f)
        assertEquals(0f, ExposureMatcher.estimateAutoExposureEv(0.42f, 0f, settings, 5500, null), 0f)
        // A RAW median already near 18% linear (properly exposed daylight) needs ~0 EV.
        val ev = ExposureMatcher.estimateAutoExposureEv(0.46f, 0.18f, settings, 5500, null)
        assertTrue("properly exposed RAW should need little correction, ev=$ev", ev in -0.8f..0.8f)
    }

}
