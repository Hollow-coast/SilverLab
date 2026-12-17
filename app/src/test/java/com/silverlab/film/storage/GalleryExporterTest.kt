package com.silverlab.film.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryExporterTest {

    @Test
    fun exportMetadataUserCommentContainsAllDebugFields() {
        val meta = ExportMetadata(
            stockId = "kodak_portra_400",
            stockName = "Kodak Portra 400",
            process = "C-41",
            profileMode = "SAMPLED",
            scannerId = "frontier_sp3000",
            scannerName = "Fuji Frontier SP-3000",
            paperLutMode = "OUTPUT: ANALYTIC",
            outputLutId = "olut_P06_sl",
            recipeId = "portra_daylight_gold",
            userEv = 0.25f,
            autoEv = 1.40f,
            chemicalPushStops = 1.0f,
            printContrast = 1.08f,
            grainScale = 0.85f,
            grainMode = "PHYSICAL",
            halationScale = 0.80f,
            scannerWb = 0.65f,
            chromaDenoise = 0.88f,
            filmFormat = "35MM",
            vintageLens = true,
            ultraHdr = true,
            watermark = true,
            dateStamp = true,
            burstFrameCount = 6,
            sceneCct = 5800,
            deviceTier = "HIGH",
            gpuBackend = "VK_FP16",
            monteCarloRays = 64,
            developMs = 420L,
            vkFftMs = 11L,
            vkGrainMs = 195L,
            sourceDngName = "SL_BURST_6X_test.dng"
        )
        val comment = meta.toExifUserComment(GalleryExporter.SOFTWARE_TAG)
        assertTrue(comment.contains("SilverLab 0.41.0"))
        assertTrue(comment.contains("stock=kodak_portra_400(SAMPLED)"))
        assertTrue(comment.contains("scanner=frontier_sp3000"))
        assertTrue(comment.contains("lut=olut_P06_sl"))
        assertTrue(comment.contains("ev=+1.65(u+0.25,a+1.40)"))
        assertTrue(comment.contains("push=+1.0"))
        assertTrue(comment.contains("burst=6x"))
        assertTrue(comment.contains("gpu=VK_FP16"))
        assertTrue(comment.contains("rays=64"))
        assertTrue(comment.contains("vkMs=11+195"))
        assertTrue(comment.contains("vintage=1"))
        assertTrue(comment.contains("wm=1"))
        assertTrue(comment.contains("ds=1"))
        assertTrue(comment.contains("src=SL_BURST_6X_test.dng"))
    }

    @Test
    fun lensShadingMapNormalizesCenterToUnityAndClampsCorners() {
        // 3x3 RGBA lens shading map where center (1,1) has raw HAL gain ~2.0 and corners have 3.5 / 1.0
        val w = 3
        val h = 3
        val raw = FloatArray(w * h * 4) { 2.0f }
        // Corner (0,0) = extreme 4.0 (ratio 2.0 -> clamped to 1.45)
        raw[0] = 4.0f; raw[1] = 4.0f; raw[2] = 4.0f; raw[3] = 4.0f
        // Corner (2,2) = low 1.0 (ratio 0.5 -> clamped to 0.85)
        val last = (w * h - 1) * 4
        raw[last] = 1.0f; raw[last + 1] = 1.0f; raw[last + 2] = 1.0f; raw[last + 3] = 1.0f

        val norm = com.silverlab.film.engine.FilmGpuEngine.normalizeLensShadingMap(raw, w, h)
        val center = (1 * w + 1) * 4
        for (c in 0..3) {
            org.junit.Assert.assertEquals(1.0f, norm[center + c], 1e-5f)
            org.junit.Assert.assertEquals(1.45f, norm[c], 1e-5f)
            org.junit.Assert.assertEquals(0.85f, norm[last + c], 1e-5f)
        }
    }

    @Test
    fun spliceApp1ExifPreservesTrailingUltraHdrGainmapBytes() {
        // Minimal primary JPEG: SOI + APP2(MPF) + SOS + EOI + trailing secondary Gainmap JPEG
        val mpfPayload = byteArrayOf(0xFF.toByte(), 0xE2.toByte(), 0x00, 0x06, 'M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0x00)
        val sosAndTail = byteArrayOf(
            0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0x11, 0x22,
            0xFF.toByte(), 0xD9.toByte(), // Primary EOI
            0xFF.toByte(), 0xD8.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xFF.toByte(), 0xD9.toByte() // Secondary Gainmap JPEG
        )
        val uhdr = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + mpfPayload + sosAndTail

        val exifPayload = byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(), 0x00, 0x0A,
            'E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0x00, 0x00,
            0x49, 0x49
        )

        val spliced = GalleryExporter.spliceApp1ExifIntoJpeg(uhdr, exifPayload)
        assertNotNull(spliced)
        val extracted = GalleryExporter.extractApp1ExifSegment(spliced!!)
        assertArrayEquals(exifPayload, extracted)

        // Trailing MPF + SOS + secondary Gainmap JPEG must remain byte-for-byte identical
        val tailStart = 2 + exifPayload.size
        val actualTail = spliced.copyOfRange(tailStart, spliced.size)
        assertArrayEquals(mpfPayload + sosAndTail, actualTail)
    }
}
