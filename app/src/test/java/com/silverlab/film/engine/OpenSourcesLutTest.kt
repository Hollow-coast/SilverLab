package com.silverlab.film.engine

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Unit and regression tests for SilverLab v3.5 open-source LUT3D and 7-EV latent spectral/grain tables.
 */
class OpenSourcesLutTest {

    private fun assetsDir(sub: String): File {
        val candidates = listOf(
            File("src/main/assets/$sub"),
            File("app/src/main/assets/$sub")
        )
        return candidates.first { it.isDirectory }
    }

    @Test
    fun parseCube33And65IdentityExact() {
        for (n in listOf(33, 65)) {
            val sb = StringBuilder()
            sb.appendLine("# Identity $n^3 cube")
            sb.appendLine("TITLE \"Identity $n\"")
            sb.appendLine("LUT_3D_SIZE $n")
            val denom = (n - 1).toFloat()
            for (b in 0 until n) {
                for (g in 0 until n) {
                    for (r in 0 until n) {
                        sb.append(r / denom).append(' ')
                            .append(g / denom).append(' ')
                            .append(b / denom).append('\n')
                    }
                }
            }
            val lut = Lut3DLoader.parseCube(sb.toString())
            assertEquals(n, lut.size)
            assertTrue(lut.redFastest)
            val probe = lut.sample(0.25f, 0.50f, 0.75f)
            assertEquals(0.25f, probe[0], 1e-5f)
            assertEquals(0.50f, probe[1], 1e-5f)
            assertEquals(0.75f, probe[2], 1e-5f)
        }
    }

    @Test
    fun decodeLut1HeaderAndUint16Payload() {
        val n = 5
        val count = n * n * n
        val bb = ByteBuffer.allocate(8 + count * 6).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("LUT1".toByteArray(Charsets.US_ASCII))
        bb.putInt(n)
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    val rv = ((r.toFloat() / (n - 1)) * 65535f).toInt().toShort()
                    val gv = ((g.toFloat() / (n - 1)) * 65535f).toInt().toShort()
                    val bv = ((b.toFloat() / (n - 1)) * 65535f).toInt().toShort()
                    bb.putShort(rv)
                    bb.putShort(gv)
                    bb.putShort(bv)
                }
            }
        }
        val lut = Lut3DLoader.decodeLut1(bb.array(), sourceId = "test_sl", licence = "MIT")
        assertEquals(n, lut.size)
        assertEquals("sRGB", lut.inputColorSpace)
        assertEquals("MIT", lut.licence)
        val mid = lut.sample(0.5f, 0.5f, 0.5f)
        assertEquals(0.5f, mid[0], 1e-4f)
        assertEquals(0.5f, mid[1], 1e-4f)
        assertEquals(0.5f, mid[2], 1e-4f)
    }

    @Test
    fun transposeRedSlowestToRedFastestMatchesAxisOrder() {
        val n = 4
        val redSlowest = FloatArray(n * n * n * 3)
        var idx = 0
        for (r in 0 until n) {
            for (g in 0 until n) {
                for (b in 0 until n) {
                    redSlowest[idx++] = r / (n - 1f)
                    redSlowest[idx++] = g / (n - 1f)
                    redSlowest[idx++] = b / (n - 1f)
                }
            }
        }
        val redFastest = Lut3DLoader.transposeRedSlowestToRedFastest(redSlowest, n)
        val lut = Lut3D(
            size = n,
            data = redFastest,
            inputColorSpace = "sRGB",
            outputColorSpace = "sRGB",
            redFastest = true,
            sourceId = "test",
            licence = "MIT"
        )
        val out = lut.sample(0.15f, 0.62f, 0.88f)
        assertEquals(0.15f, out[0], 1e-5f)
        assertEquals(0.62f, out[1], 1e-5f)
        assertEquals(0.88f, out[2], 1e-5f)
    }

    @Test
    fun tetrahedralInterpolationExactOnAllCornersAndSixTetrahedra() {
        // Affine function f(r, g, b) = (0.2 + 0.5r + 0.1g + 0.05b, 0.1 + 0.2r + 0.6g + 0.1b, 0.05 + 0.1r + 0.2g + 0.65b)
        // Tetrahedral interpolation MUST reproduce any affine function to float precision in all 6 tetrahedra.
        fun affine(r: Float, g: Float, b: Float) = floatArrayOf(
            0.20f + 0.50f * r + 0.10f * g + 0.05f * b,
            0.10f + 0.20f * r + 0.60f * g + 0.10f * b,
            0.05f + 0.10f * r + 0.20f * g + 0.65f * b
        )
        val n = 9
        val data = FloatArray(n * n * n * 3)
        var idx = 0
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    val v = affine(r / (n - 1f), g / (n - 1f), b / (n - 1f))
                    data[idx++] = v[0]; data[idx++] = v[1]; data[idx++] = v[2]
                }
            }
        }
        val lut = Lut3D(
            size = n,
            data = data,
            inputColorSpace = "sRGB",
            outputColorSpace = "sRGB",
            redFastest = true,
            sourceId = "test",
            licence = "MIT"
        )

        // All 8 corners
        for (r in listOf(0f, 1f)) {
            for (g in listOf(0f, 1f)) {
                for (b in listOf(0f, 1f)) {
                    val expected = affine(r, g, b)
                    val got = lut.sample(r, g, b)
                    assertEquals(expected[0], got[0], 1e-5f)
                    assertEquals(expected[1], got[1], 1e-5f)
                    assertEquals(expected[2], got[2], 1e-5f)
                }
            }
        }

        // 6 interior permutations covering all 6 tetrahedra inside a voxel
        val interiorProbes = listOf(
            floatArrayOf(0.73f, 0.41f, 0.17f), // f.r >= f.g >= f.b
            floatArrayOf(0.73f, 0.17f, 0.41f), // f.r >= f.b > f.g
            floatArrayOf(0.41f, 0.17f, 0.73f), // f.b > f.r >= f.g
            floatArrayOf(0.17f, 0.41f, 0.73f), // f.b > f.g > f.r
            floatArrayOf(0.17f, 0.73f, 0.41f), // f.g >= f.b > f.r
            floatArrayOf(0.41f, 0.73f, 0.17f)  // f.g > f.r >= f.b
        )
        for (p in interiorProbes) {
            val expected = affine(p[0], p[1], p[2])
            val got = lut.sample(p[0], p[1], p[2])
            assertEquals(expected[0], got[0], 1e-5f)
            assertEquals(expected[1], got[1], 1e-5f)
            assertEquals(expected[2], got[2], 1e-5f)
        }
    }

    @Test
    fun bundledOutputLutsLoadAndSanityCheck() {
        Lut3DRepository.initFromDirectory(assetsDir("outputluts"))
        val entries = Lut3DRepository.availableEntries()
        assertEquals(11, entries.size)
        val mitCount = entries.count { it.licence.equals("MIT", ignoreCase = true) }
        val ccCount = entries.count { it.licence.contains("CC BY-SA", ignoreCase = true) }
        assertEquals(7, mitCount)
        assertEquals(4, ccCount)
        // Ensure zero RawTherapee (_rt) looks were bundled
        assertTrue(entries.none { it.id.endsWith("_rt") })

        for (e in entries) {
            val lut = Lut3DRepository.lutForId(e.id)
            assertNotNull("Failed to decode ${e.id}", lut)
            assertEquals(33, lut!!.size)
            assertEquals("sRGB", lut.inputColorSpace)
            val blk = lut.sample(0f, 0f, 0f)
            val mid = lut.sample(0.5f, 0.5f, 0.5f)
            val wht = lut.sample(1f, 1f, 1f)
            // Monotonic luminance black < mid < white and finite
            val lBlk = 0.2126f * blk[0] + 0.7152f * blk[1] + 0.0722f * blk[2]
            val lMid = 0.2126f * mid[0] + 0.7152f * mid[1] + 0.0722f * mid[2]
            val lWht = 0.2126f * wht[0] + 0.7152f * wht[1] + 0.0722f * wht[2]
            assertTrue("Non-monotonic grey ramp for ${e.id}: $lBlk, $lMid, $lWht", lBlk < lMid && lMid < lWht)
        }
        // Fallback on missing asset returns null
        assertNull(Lut3DRepository.lutForId("non_existent_lut_id"))
        Lut3DRepository.resetForTests()
    }

    @Test
    fun bundledLatent7EvProfilesAndGrainTables9x9x9x7x9() {
        LatentProfileRepository.initFromDirectory(assetsDir("latentprofiles"))
        val ids = LatentProfileRepository.availableProfileIds()
        assertEquals(
            setOf(
                "portrait400", "portrait160", "portrait800", "golden200",
                "cinema800t", "cinema400d", "ectochrome100", "ekstar100",
                "kodachrome64", "pro400h", "ultra400", "velvet50"
            ),
            ids
        )

        for (id in ids) {
            val lp = LatentProfileRepository.profileForId(id)
            assertNotNull("Failed to decode latent profile $id", lp)
            assertEquals(7, lp!!.exposureTables.size)
            assertArrayEquals(floatArrayOf(-4f, -3f, -2f, -1f, 0f, 1f, 2f), lp.exposureStops, 1e-4f)
            assertEquals(0, lp.tableIndexForEv(-4f))
            assertEquals(4, lp.tableIndexForEv(0f))
            assertEquals(6, lp.tableIndexForEv(2f))
            assertEquals(6, lp.tableIndexForEv(3.5f)) // clamped

            // Check 0 EV grey ramp monotonicity and distinct EV exposure tables (-3 vs 0 vs +2 EV)
            val blk = lp.sampleAtEv(0f, 0f, 0f, 0f)
            val nom = lp.sampleAtEv(0.5f, 0.5f, 0.5f, 0f)
            val wht = lp.sampleAtEv(1f, 1f, 1f, 0f)
            val dark = lp.sampleAtEv(0.5f, 0.5f, 0.5f, -3f)
            val over = lp.sampleAtEv(0.5f, 0.5f, 0.5f, 2f)
            val lBlk = 0.2126f * blk[0] + 0.7152f * blk[1] + 0.0722f * blk[2]
            val lNom = 0.2126f * nom[0] + 0.7152f * nom[1] + 0.0722f * nom[2]
            val lWht = 0.2126f * wht[0] + 0.7152f * wht[1] + 0.0722f * wht[2]
            assertTrue("Expected monotonic 0 EV ramp for $id ($lBlk, $lNom, $lWht)", lBlk < lNom && lNom < lWht)
            val diffDarkOver = abs(dark[0] - over[0]) + abs(dark[1] - over[1]) + abs(dark[2] - over[2])
            assertTrue("Expected -3 EV and +2 EV tables to differ for $id ($diffDarkOver)", diffDarkOver > 1e-3f)

            for (ev in listOf(-3.75f, -0.5f, 0.499f, 0.5f, 0.501f, 1.3f)) {
                val expected = lp.sampleAtEv(0.13f, 0.42f, 0.8f, ev)
                assertArrayEquals(expected, lp.lutAtEv(ev).sample(0.13f, 0.42f, 0.8f), 1e-5f)
            }
            val left = lp.sampleGrainMatrix(0.5f,0.5f,0.5f,0f)!!
            val right = lp.sampleGrainMatrix(0.5f,0.5f,0.5f,1f)!!
            assertArrayEquals(FloatArray(9) { (left[it]+right[it])*0.5f },
                lp.sampleGrainMatrix(0.5f,0.5f,0.5f,0.5f)!!, 1e-6f)
            // Check grain table dimensions: 9^3 * 7 * 9 = 45927 floats
            assertTrue(lp.hasGrainTable)
            assertEquals(9, lp.grainGridSize)
            assertEquals(9 * 9 * 9 * 7 * 9, lp.grainTables!!.size)
            val gm = lp.sampleGrainMatrix(0.5f, 0.5f, 0.5f, 0f)
            assertNotNull(gm)
            assertEquals(9, gm!!.size)
            assertTrue(gm.all { it.isFinite() })
            // Non-trivial grain covariance matrix at mid-grey
            assertTrue(gm.any { abs(it) > 1e-5f })
        }

        // Portra 160 now has a latent profile mapped
        assertNotNull(LatentProfileRepository.profileForStock(FilmStocks.KODAK_PORTRA_160))
        // Missing profile fallback -> null
        assertNull(LatentProfileRepository.profileForId("unknown_stock_id"))
        assertNull(LatentProfileRepository.profileForStock(FilmStocks.KODAK_TRIX_400))
        LatentProfileRepository.resetForTests()
    }

    @Test
    fun creditsLicensesAndSeparateAttributionArePresent() {
        val credits = assetsDir("credits")
        val mitLicense = File(credits, "SPECTRAL_FILM_LUT_LICENSE.txt")
        val mitAttr = File(credits, "SPECTRAL_FILM_LUT_ATTRIBUTION.txt")
        val latentAttr = File(credits, "LATENT_TABLES_ATTRIBUTION.txt")
        assertTrue(mitLicense.isFile && mitLicense.readText().contains("MIT License"))
        assertTrue(mitAttr.isFile && mitAttr.readText().contains("Jan Lohse"))
        assertTrue(latentAttr.isFile && latentAttr.readText().contains("CC BY-SA 4.0"))
        assertTrue(latentAttr.readText().contains("Andrea Volpato"))
        // MIT license file must not be conflated with CC BY-SA
        assertFalse(mitLicense.readText().contains("CC BY-SA"))

        val outManifest = File(assetsDir("outputluts"), "manifest.json").readText()
        assertTrue(outManifest.contains("MIT"))
        assertTrue(outManifest.contains("CC BY-SA 4.0"))
        assertFalse(Regex("\"id\"\\s*:\\s*\"[^\"]*_rt\"").containsMatchIn(outManifest))

        val latentManifest = File(assetsDir("latentprofiles"), "manifest.json").readText()
        assertTrue(latentManifest.contains("CC BY-SA 4.0"))
        assertTrue(latentManifest.contains("portrait160"))
    }

    @Test
    fun scannerProfilesCarryHonestCalibrationNotes() {
        assertNotNull(ScannerProfiles.FRONTIER_SP3000.densityMatrix)
        assertNotNull(ScannerProfiles.FRONTIER_SP3000.calibrationNote)
        assertTrue(ScannerProfiles.FRONTIER_SP3000.calibrationNote!!.contains("not a per-unit lab scanner calibration"))
        assertNotNull(ScannerProfiles.KODAK_ENDURA_RA4.paperCurveId)
        assertNotNull(ScannerProfiles.KODAK_ENDURA_PREMIER_LUT.calibrationNote)
    }

    @Test
    fun burstRawRobustMergerReducesNoiseAndRejectsMotionOutliers() {
        // 4 Bayer frames: pixel 0..3 static with noise around 400; pixel 4 has moving object (900 in frame 2)
        val f0 = shortArrayOf(390, 410, 395, 405, 400)
        val f1 = shortArrayOf(410, 390, 405, 395, 402)
        val f2 = shortArrayOf(398, 402, 400, 400, 950) // motion outlier on pixel 4
        val f3 = shortArrayOf(402, 398, 400, 400, 398)
        val merged = com.silverlab.film.camera.RawCameraController.mergeBurstBayerRobust(
            listOf(f0, f1, f2, f3), blackLevel = 64f, whiteLevel = 1023f
        )
        // Static pixels converge tightly to 400 (noise std-dev cut by ~2x)
        for (i in 0..3) {
            assertTrue("Expected static pixel $i near 400, got ${merged[i]}", abs(merged[i].toInt() - 400) <= 3)
        }
        // Moving outlier (950 vs 400) is robustly rejected -> stays near reference 400 (no ghosting)
        assertTrue("Expected outlier pixel 4 near 400, got ${merged[4]}", abs(merged[4].toInt() - 400) <= 15)
    }

    @Test
    fun burstRawTileAlignmentRecoversShiftedFrames() {
        val w = 128
        val h = 128
        // Create a textured synthetic Bayer pattern with a sharp step edge in the center
        fun makeFrame(dx: Int, dy: Int, noise: Int): ShortArray {
            val arr = ShortArray(w * h)
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val sx = x - dx
                    val sy = y - dy
                    val base = if (sx > 64 && sy > 64) 700 else 260
                    val n = if (((x + y) and 1) == 0) noise else -noise
                    arr[y * w + x] = (base + n).coerceIn(64, 1023).toShort()
                }
            }
            return arr
        }
        val f0 = makeFrame(0, 0, 12)
        val f1 = makeFrame(4, -2, -12) // shifted handheld sub-frame
        val f2 = makeFrame(-2, 4, 8)
        val merged = com.silverlab.film.camera.RawCameraController.alignAndMergeBurstBayer(
            listOf(f0, f1, f2), w, h, blackLevel = 64f, whiteLevel = 1023f
        )
        // Inside the bright quadrant (90, 90), aligned merge cancels opposite noise and stays sharp at ~700
        val vBright = merged[90 * w + 90].toInt() and 0xFFFF
        val vDark = merged[30 * w + 30].toInt() and 0xFFFF
        assertTrue("Expected aligned bright pixel near 700, got $vBright", abs(vBright - 700) <= 6)
        assertTrue("Expected aligned dark pixel near 260, got $vDark", abs(vDark - 260) <= 6)
    }

    @Test
    fun dngWriterRoundTripsThroughDngDecoder() {
        val w = 16
        val h = 16
        val bayer = ShortArray(w * h) { i -> (100 + (i * 3) % 800).toShort() }
        val src = com.silverlab.film.raw.RawFrame(
            width = w,
            height = h,
            bayerData = bayer,
            cfaPattern = com.silverlab.film.raw.CfaPattern.RGGB,
            blackLevel = floatArrayOf(64f, 64f, 64f, 64f),
            whiteLevel = 1023f,
            wbGains = floatArrayOf(1.85f, 1.0f, 1.60f),
            rotationDegrees = 90,
            iso = 800,
            burstFrameCount = 6
        )
        val tmp = File.createTempFile("sl_burst_test_", ".dng")
        try {
            com.silverlab.film.raw.DngWriter.writeBayerDng(tmp, src)
            assertTrue(tmp.length() > w * h * 2)
            val decoded = com.silverlab.film.raw.DngDecoder.decodeFromFile(tmp)
            assertEquals(w, decoded.width)
            assertEquals(h, decoded.height)
            assertEquals(90, decoded.rotationDegrees)
            assertEquals(800, decoded.iso)
            assertArrayEquals(bayer, decoded.bayerData)
        } finally {
            tmp.delete()
        }
    }
}
