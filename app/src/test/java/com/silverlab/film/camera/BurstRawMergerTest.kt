package com.silverlab.film.camera

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

class BurstRawMergerTest {

    @Test
    fun pyramidAlignsLargeHandheldShiftAndReducesNoise() {
        val w = 256
        val h = 256
        val rng = Random(42)

        // Smooth structured Bayer scene with edges (10-bit range 64..900)
        fun cleanPixel(x: Int, y: Int): Int {
            val base = 240.0 + 180.0 * sin(x * 0.045) * sin(y * 0.045)
            val block = if (x in 90..160 && y in 80..170) 260.0 else 0.0
            return (base + block).toInt().coerceIn(64, 950)
        }

        val clean = ShortArray(w * h) { i -> cleanPixel(i % w, i / w).toShort() }
        // 6 burst frames with large handheld shifts up to (+16, -12) px + Gaussian-like noise
        val shifts = listOf(0 to 0, 16 to -12, -14 to 10, 10 to 8, -8 to -16, 18 to 4)
        val frames = shifts.map { (sx, sy) ->
            ShortArray(w * h) { i ->
                val x = i % w
                val y = i / w
                val srcX = (x - sx).coerceIn(0, w - 1)
                val srcY = (y - sy).coerceIn(0, h - 1)
                val noise = (rng.nextInt(-18, 19) + rng.nextInt(-18, 19)) / 2
                (cleanPixel(srcX, srcY) + noise).coerceIn(64, 1023).toShort()
            }
        }

        val merged = RawCameraController.alignAndMergeBurstBayer(frames, w, h, 64f, 1023f)

        // Compare interior MSE of ref frame 0 vs merged output against ground truth
        var refErr = 0.0
        var mergedErr = 0.0
        var count = 0
        for (y in 40 until h - 40) {
            for (x in 40 until w - 40) {
                val idx = y * w + x
                val gt = clean[idx].toInt()
                val e0 = (frames[0][idx].toInt() - gt).toDouble()
                val em = (merged[idx].toInt() - gt).toDouble()
                refErr += e0 * e0
                mergedErr += em * em
                count++
            }
        }
        val refRms = kotlin.math.sqrt(refErr / count)
        val mergedRms = kotlin.math.sqrt(mergedErr / count)
        assertTrue("Burst 2.0 must cut RMS noise significantly (ref=$refRms -> merged=$mergedRms)", mergedRms < refRms * 0.65)
    }

    @Test
    fun tukeyRejectionPreventsMovingObjectGhosting() {
        val w = 128
        val h = 128
        val base = ShortArray(w * h) { 260.toShort() }
        val outlier = ShortArray(w * h) { i ->
            val x = i % w; val y = i / w
            if (x in 48..80 && y in 48..80) 900.toShort() else 260.toShort()
        }
        val merged = RawCameraController.alignAndMergeBurstBayer(
            listOf(base, outlier, base.copyOf(), base.copyOf()),
            w, h, 64f, 1023f
        )
        val centerVal = merged[64 * w + 64].toInt()
        assertTrue("Moving bright outlier must be rejected cleanly (got $centerVal)", abs(centerVal - 260) < 12)
    }
}
