package com.silverlab.film.storage

import org.junit.Assert.assertArrayEquals
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        assertTrue(comment.contains("SilverLab 0.42.0"))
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

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun segment(marker: Int, data: ByteArray) =
        bytes(255, marker, (data.size + 2) shr 8, (data.size + 2) and 255) + data

    private val soi = bytes(255, 216)
    private val eoi = bytes(255, 217)
    private val scan = bytes(255, 218, 0, 2, 0x11, 255, 0, 0x22)
    private val xmp = segment(225, "http://ns.adobe.com/xap/1.0/\u0000example".encodeToByteArray())
    private val secondary = soi + scan + eoi
    private fun exif(extra: Int) = segment(225, bytes(69, 120, 105, 102, 0, 0) + ByteArray(extra) { 0x49 })

    private data class Fixture(val bytes: ByteArray, val tiff: Int, val eoiEnd: Int, val order: ByteOrder)

    private fun fixture(order: ByteOrder, prior: ByteArray, afterMpf: Boolean): Fixture {
        val tiff = soi.size + xmp.size + (if (afterMpf) 0 else prior.size) + 8
        val primary = soi.size + xmp.size + 8 + 70 + prior.size + scan.size + eoi.size
        val buf = ByteBuffer.allocate(70).order(order)
        buf.putShort(if (order == ByteOrder.BIG_ENDIAN) 0x4d4d else 0x4949).putShort(42).putInt(8)
        buf.putShort(2)
        buf.putShort(0xb001.toShort()).putShort(4).putInt(1).putInt(2)
        buf.putShort(0xb002.toShort()).putShort(7).putInt(32).putInt(38)
        buf.putInt(0)
        buf.putInt(0x030000).putInt(primary).putInt(0).putInt(0)
        buf.putInt(0).putInt(secondary.size).putInt(primary - tiff).putInt(0)
        val mpf = segment(226, bytes(77, 80, 70, 0) + buf.array())
        val header = if (afterMpf) soi + xmp + mpf + prior else soi + xmp + prior + mpf
        return Fixture(header + scan + eoi + secondary, tiff, primary, order)
    }

    @Test
    fun insertsExifAndUpdatesOnlyMpfPrimarySizeInBothByteOrders() {
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            val f = fixture(order, byteArrayOf(), afterMpf = false)
            assertSplice(f, exif(37), byteArrayOf(), afterMpf = false)
        }
    }

    @Test
    fun replacesLongerAndShorterExifOnEitherSideOfMpf() {
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            for (afterMpf in listOf(false, true)) {
                for (n in listOf(4, 17, 61)) {
                    val prior = exif(17)
                    assertSplice(fixture(order, prior, afterMpf), exif(n), prior, afterMpf)
                }
            }
        }
    }

    private fun assertSplice(f: Fixture, newExif: ByteArray, prior: ByteArray, afterMpf: Boolean) {
        val old = f.bytes.clone()
        val out = requireNotNull(GalleryExporter.spliceApp1ExifIntoJpeg(f.bytes, newExif))
        val delta = newExif.size - prior.size
        val primaryEnd = f.eoiEnd + delta
        val newTiff = f.tiff + if (afterMpf) 0 else delta
        val mp = ByteBuffer.wrap(out).order(f.order)
        assertArrayEquals(old, f.bytes)
        assertArrayEquals(newExif, GalleryExporter.extractApp1ExifSegment(out))
        assertEquals(primaryEnd, mp.getInt(newTiff + 42))
        assertEquals(0, mp.getInt(newTiff + 46))
        assertEquals(secondary.size, mp.getInt(newTiff + 58))
        assertEquals(primaryEnd, newTiff + mp.getInt(newTiff + 62))
        assertArrayEquals(scan + eoi + secondary, out.copyOfRange(primaryEnd - scan.size - 2, out.size))

        // Restore only the two allowed words, then compare every byte of the resulting envelope.
        val expectedBytes = if (prior.isEmpty()) {
            old.copyOfRange(0, 2) + newExif + old.copyOfRange(2, old.size)
        } else {
            val at = soi.size + xmp.size + if (afterMpf) 78 else 0
            old.copyOfRange(0, at) + newExif + old.copyOfRange(at + prior.size, old.size)
        }
        mp.putInt(newTiff + 42, f.eoiEnd).putInt(newTiff + 62, f.eoiEnd - f.tiff)
        assertArrayEquals(expectedBytes, out)
    }

    @Test
    fun unknownMpfOrWrongSizesRefuseMetadataEditWithoutMutatingJpeg() {
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            val f = fixture(order, byteArrayOf(), afterMpf = false)
            val bad = listOf(4 to -1, 18 to 3, 30 to 48, 26 to Int.MAX_VALUE, 34 to Int.MAX_VALUE,
                42 to f.eoiEnd - 1, 46 to 1, 58 to secondary.size - 1, 62 to f.eoiEnd - f.tiff + 1)
            for ((at, value) in bad) {
                val input = f.bytes.clone()
                ByteBuffer.wrap(input).order(order).putInt(f.tiff + at, value)
                val before = input.clone()
                assertNull("invalid field $at", GalleryExporter.spliceApp1ExifIntoJpeg(input, exif(10)))
                assertArrayEquals(before, input)
            }
        }
        val mpf = segment(226, bytes(77, 80, 70, 0))
        assertNull(GalleryExporter.spliceApp1ExifIntoJpeg(soi + mpf + scan + eoi + secondary, exif(10)))
    }

    @Test
    fun plainJpegKeepsExistingExifSpliceBehavior() {
        val prior = exif(20)
        val newer = exif(4)
        val jpeg = soi + xmp + prior + scan + eoi
        assertArrayEquals(soi + xmp + newer + scan + eoi, GalleryExporter.spliceApp1ExifIntoJpeg(jpeg, newer))
        assertArrayEquals(soi + newer + xmp + scan + eoi, GalleryExporter.spliceApp1ExifIntoJpeg(soi + xmp + scan + eoi, newer))
        assertNull(GalleryExporter.spliceApp1ExifIntoJpeg(jpeg, newer.copyOf(newer.size - 1)))
    }
}
