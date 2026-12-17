package com.silverlab.film.validation

import java.lang.StrictMath
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Roadmap strategy §11: spatial metrics — NPS, ACF, MTF and PSF.
 *
 * Pure JVM implementation (radix-2 FFT, Hann-windowed periodogram, direct autocorrelation,
 * line-spread MTF, 2D point-spread statistics) so it can run in GitHub Actions unit tests.
 * Trigonometry goes through StrictMath to keep results bit-reproducible across runners.
 */
data class DensityPatch(val width: Int, val height: Int, val values: DoubleArray) {
    init {
        require(width > 0 && height > 0) { "patch dimensions must be positive" }
        require(values.size == width * height) { "values length must equal width * height" }
    }

    operator fun get(x: Int, y: Int): Double = values[y * width + x]
    fun mean(): Double = values.average()

    /** Patch with its mean removed (density fluctuations). */
    fun zeroMean(): DensityPatch {
        val m = mean()
        return DensityPatch(width, height, DoubleArray(values.size) { values[it] - m })
    }

    companion object {
        /**
         * Deterministic approximately standard-normal sample (variance exactly 1): the sum of
         * 12 uniforms minus 6. Uses no transcendental functions, so it is bit-identical on every
         * JVM. Used for the synthetic grain fluctuation field in the validation harness.
         */
        fun gaussian(rng: SplitMix64): Double {
            var sum = 0.0
            repeat(12) { sum += rng.nextDouble() }
            return sum - 6.0
        }
    }
}

/** Deterministic PRNG (SplitMix64) — independent of java.util.Random implementation details. */
class SplitMix64(seed: Long) {
    private var state: Long = seed
    fun nextLong(): Long {
        state += -0x61c8864680b583ebL // 0x9E3779B97F4A7C15
        var z = state
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L // 0xBF58476D1CE4E5B9
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L // 0x94D049BB133111EB
        return z xor (z ushr 31)
    }

    /** Uniform in (0, 1). */
    fun nextDouble(): Double = ((nextLong() ushr 11).toDouble() + 0.5) / 9007199254740992.0
}

data class RadialSpectrum(
    /** Bin centres in cycles per mm. */
    val frequenciesCyclesPerMm: DoubleArray,
    /** Bin-averaged values (NPS in D²·mm² or ACF dimensionless). */
    val values: DoubleArray,
    val counts: IntArray
)

data class MtfCurve(
    val frequenciesCyclesPerMm: DoubleArray,
    val mtf: DoubleArray
)

data class PsfMetrics(
    val width: Int,
    val height: Int,
    val sum: Double,
    val peak: Double,
    val peakX: Int,
    val peakY: Int,
    val centroidX: Double,
    val centroidY: Double,
    val sigmaXPx: Double,
    val sigmaYPx: Double,
    /** Full width at half maximum along the horizontal axis through the peak (pixels). */
    val fwhmXPx: Double,
    /** Full width at half maximum along the vertical axis through the peak (pixels). */
    val fwhmYPx: Double,
    /** Radius (pixels) enclosing 50% of the total energy. */
    val ee50RadiusPx: Double,
    val ee50RadiusUm: Double
)

object FourierMetrics {

    // ------------------------------------------------------------------ FFT

    private fun isPowerOfTwo(n: Int) = n > 0 && (n and (n - 1)) == 0

    /** In-place radix-2 Cooley–Tukey FFT. `inverse = false` uses exp(-2πi kn/N). */
    fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        require(n == im.size && isPowerOfTwo(n)) { "FFT length must be a power of two" }
        if (n == 1) return
        // bit reversal
        var j = 0
        for (i in 1 until n) {
            var bit = n ushr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit ushr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        val sign = if (inverse) 1.0 else -1.0
        while (len <= n) {
            val half = len ushr 1
            val ang = sign * 2.0 * StrictMath.PI / len
            val wRe = StrictMath.cos(ang)
            val wIm = StrictMath.sin(ang)
            var start = 0
            while (start < n) {
                var curRe = 1.0
                var curIm = 0.0
                for (k in 0 until half) {
                    val i0 = start + k
                    val i1 = i0 + half
                    val tRe = curRe * re[i1] - curIm * im[i1]
                    val tIm = curRe * im[i1] + curIm * re[i1]
                    re[i1] = re[i0] - tRe
                    im[i1] = im[i0] - tIm
                    re[i0] += tRe
                    im[i0] += tIm
                    val nextRe = curRe * wRe - curIm * wIm
                    curIm = curRe * wIm + curIm * wRe
                    curRe = nextRe
                }
                start += len
            }
            len = len shl 1
        }
        if (inverse) {
            for (i in 0 until n) {
                re[i] /= n
                im[i] /= n
            }
        }
    }

    private fun fft2d(re: DoubleArray, im: DoubleArray, width: Int, height: Int) {
        val rowRe = DoubleArray(width)
        val rowIm = DoubleArray(width)
        for (y in 0 until height) {
            val off = y * width
            System.arraycopy(re, off, rowRe, 0, width)
            System.arraycopy(im, off, rowIm, 0, width)
            fft(rowRe, rowIm)
            System.arraycopy(rowRe, 0, re, off, width)
            System.arraycopy(rowIm, 0, im, off, width)
        }
        val colRe = DoubleArray(height)
        val colIm = DoubleArray(height)
        for (x in 0 until width) {
            for (y in 0 until height) {
                colRe[y] = re[y * width + x]
                colIm[y] = im[y * width + x]
            }
            fft(colRe, colIm)
            for (y in 0 until height) {
                re[y * width + x] = colRe[y]
                im[y * width + x] = colIm[y]
            }
        }
    }

    // ------------------------------------------------------------------ NPS

    /**
     * Radial noise power spectrum of a density patch (Hann-windowed 2D periodogram, averaged over
     * radial bins). Units: D² · mm² when [pixelPitchMm] is in mm and the patch values are optical
     * density. For white noise of variance σ² the expectation is σ² · pixelPitchMm².
     */
    fun radialNps(
        patch: DensityPatch,
        pixelPitchMm: Double,
        binWidthCyclesPerMm: Double,
        binCount: Int
    ): RadialSpectrum {
        val w = patch.width
        val h = patch.height
        require(isPowerOfTwo(w) && isPowerOfTwo(h)) { "NPS patch dimensions must be powers of two" }
        require(pixelPitchMm > 0.0 && binWidthCyclesPerMm > 0.0 && binCount > 0) { "invalid NPS parameters" }
        val mean = patch.mean()
        val n = w * h
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        var windowSqSum = 0.0
        for (y in 0 until h) {
            val wy = if (h == 1) 1.0 else 0.5 - 0.5 * StrictMath.cos(2.0 * StrictMath.PI * y / (h - 1))
            for (x in 0 until w) {
                val wx = if (w == 1) 1.0 else 0.5 - 0.5 * StrictMath.cos(2.0 * StrictMath.PI * x / (w - 1))
                val win = wx * wy
                val idx = y * w + x
                re[idx] = (patch.values[idx] - mean) * win
                windowSqSum += win * win
            }
        }
        fft2d(re, im, w, h)
        val meanW2 = windowSqSum / n
        val scale = pixelPitchMm * pixelPitchMm / (n * meanW2)
        val sums = DoubleArray(binCount)
        val counts = IntArray(binCount)
        val fScale = 1.0 / (pixelPitchMm * w) // cycles/mm per frequency step (x)
        val fScaleY = 1.0 / (pixelPitchMm * h)
        for (fy in 0 until h) {
            val ky = if (fy < h / 2) fy else fy - h
            val fY = ky * fScaleY
            for (fx in 0 until w) {
                if (fx == 0 && fy == 0) continue
                val kx = if (fx < w / 2) fx else fx - w
                val fX = kx * fScale
                val r = hypot(fX, fY)
                val bin = (r / binWidthCyclesPerMm).toInt()
                if (bin in 0 until binCount) {
                    val idx = fy * w + fx
                    val power = re[idx] * re[idx] + im[idx] * im[idx]
                    sums[bin] += power * scale
                    counts[bin]++
                }
            }
        }
        val values = DoubleArray(binCount) { if (counts[it] > 0) sums[it] / counts[it] else 0.0 }
        val centers = DoubleArray(binCount) { (it + 0.5) * binWidthCyclesPerMm }
        return RadialSpectrum(centers, values, counts)
    }

    /** RMSE between two radial spectra (same binning assumed). Units follow the spectra. */
    fun npsRmse(measured: RadialSpectrum, reference: RadialSpectrum): Double {
        require(measured.values.size == reference.values.size) { "spectra must share binning" }
        var sum = 0.0
        for (i in measured.values.indices) {
            val d = measured.values[i] - reference.values[i]
            sum += d * d
        }
        return sqrt(sum / measured.values.size)
    }

    // ------------------------------------------------------------------ ACF

    /**
     * Direction-averaged autocorrelation function at integer pixel lags 0..[maxLag]:
     * acf(lag) = mean[(D(x)−μ)(D(x+lag·d)−μ)] / variance, averaged over horizontal and vertical
     * directions. acf(0) = 1 exactly; white noise gives ~0 for lag ≥ 1.
     */
    fun acfAtLags(patch: DensityPatch, maxLag: Int): DoubleArray {
        require(maxLag >= 0) { "maxLag must be >= 0" }
        val w = patch.width
        val h = patch.height
        val mean = patch.mean()
        var variance = 0.0
        for (v in patch.values) {
            val d = v - mean
            variance += d * d
        }
        variance /= patch.values.size
        val out = DoubleArray(maxLag + 1)
        out[0] = 1.0
        if (variance <= 0.0) return out
        for (lag in 1..maxLag) {
            var sum = 0.0
            var count = 0
            if (lag < w) {
                for (y in 0 until h) {
                    val row = y * w
                    for (x in 0 until w - lag) {
                        sum += (patch.values[row + x] - mean) * (patch.values[row + x + lag] - mean)
                        count++
                    }
                }
            }
            if (lag < h) {
                for (y in 0 until h - lag) {
                    val row0 = y * w
                    val row1 = (y + lag) * w
                    for (x in 0 until w) {
                        sum += (patch.values[row0 + x] - mean) * (patch.values[row1 + x] - mean)
                        count++
                    }
                }
            }
            out[lag] = if (count > 0) (sum / count) / variance else 0.0
        }
        return out
    }

    /**
     * Correlation length (pixels): first lag ≥ 1 where the ACF falls below 1/e, linearly
     * interpolated between the bracketing integer lags. Uncorrelated white noise (ACF(1) ≤ 1/e)
     * has correlation length 0; returns 0 when the ACF never drops below 1/e.
     */
    fun acfCorrelationLengthPx(acf: DoubleArray): Double {
        require(acf.isNotEmpty()) { "ACF must not be empty" }
        val threshold = StrictMath.exp(-1.0)
        if (acf.size < 2 || acf[0] <= threshold || acf[1] <= threshold) return 0.0
        for (lag in 2 until acf.size) {
            if (acf[lag] <= threshold) {
                val prev = acf[lag - 1]
                val cur = acf[lag]
                val t = if (prev == cur) 0.0 else (prev - threshold) / (prev - cur)
                return (lag - 1) + t.coerceIn(0.0, 1.0)
            }
        }
        return 0.0
    }

    /** RMSE between two ACF curves sampled at the same lags. */
    fun acfRmse(measured: DoubleArray, reference: DoubleArray): Double {
        require(measured.size == reference.size) { "ACF curves must share lag sampling" }
        var sum = 0.0
        for (i in measured.indices) {
            val d = measured[i] - reference[i]
            sum += d * d
        }
        return sqrt(sum / measured.size)
    }

    // ------------------------------------------------------------------ MTF

    private fun nextPowerOfTwo(n: Int): Int {
        var p = 1
        while (p < n) p = p shl 1
        return p
    }

    /**
     * MTF of a line-spread function. The LSF is centred in a zero-padded power-of-two buffer
     * (zero padding 4×), Fourier-transformed, normalised to MTF(0) = 1. Frequencies in cycles/mm.
     */
    fun mtfFromLsf(lsf: DoubleArray, pixelPitchMm: Double): MtfCurve {
        require(lsf.isNotEmpty() && pixelPitchMm > 0.0) { "invalid MTF input" }
        val n = maxOf(64, nextPowerOfTwo(lsf.size * 4))
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        val offset = (n - lsf.size) / 2
        for (i in lsf.indices) re[offset + i] = lsf[i]
        fft(re, im)
        val dc = re[0]
        require(abs(dc) > 1e-15) { "LSF has zero integral" }
        val half = n / 2
        val freqs = DoubleArray(half + 1)
        val mtf = DoubleArray(half + 1)
        val df = 1.0 / (n * pixelPitchMm)
        for (k in 0..half) {
            freqs[k] = k * df
            mtf[k] = hypot(re[k], im[k]) / abs(dc)
        }
        mtf[0] = 1.0
        return MtfCurve(freqs, mtf)
    }

    /**
     * MTF from an edge-spread function: differentiate the ESF (central differences) and evaluate
     * [mtfFromLsf]. Works for synthetic edges (cumulative Gaussian LSF, sampled step edges).
     */
    fun mtfFromEdge(esf: DoubleArray, pixelPitchMm: Double): MtfCurve {
        require(esf.size >= 2) { "ESF needs at least two samples" }
        val lsf = DoubleArray(esf.size - 1)
        for (i in 0 until lsf.size) lsf[i] = esf[i + 1] - esf[i]
        return mtfFromLsf(lsf, pixelPitchMm)
    }

    /**
     * Frequency (cycles/mm) at which the MTF first falls to [target] (e.g. 0.5 for MTF50,
     * 0.10 for MTF10). Interpolates linearly in frequency; null if the curve never reaches it.
     */
    fun mtfFrequencyAt(curve: MtfCurve, target: Double): Double? {
        require(target in 0.0..1.0) { "target must be in 0..1" }
        for (k in 1 until curve.mtf.size) {
            val prev = curve.mtf[k - 1]
            val cur = curve.mtf[k]
            if (prev >= target && cur <= target) {
                if (prev == cur) return curve.frequenciesCyclesPerMm[k]
                val t = ((prev - target) / (prev - cur)).coerceIn(0.0, 1.0)
                return curve.frequenciesCyclesPerMm[k - 1] +
                    t * (curve.frequenciesCyclesPerMm[k] - curve.frequenciesCyclesPerMm[k - 1])
            }
        }
        return null
    }

    fun mtf50(curve: MtfCurve): Double? = mtfFrequencyAt(curve, 0.5)

    fun mtf10(curve: MtfCurve): Double? = mtfFrequencyAt(curve, 0.10)

    /**
     * MTF crossing frequency for a tabulated measured MTF (e.g. profile MTFR tables: column 0 =
     * cycles/mm, other columns = response in percent). Matches the foundation test convention:
     * log-frequency interpolation between the bracketing rows; null if outside the sampled band.
     */
    fun tableCrossing(
        frequenciesCyclesPerMm: DoubleArray,
        responsePercent: DoubleArray,
        targetPercent: Double
    ): Double? {
        require(frequenciesCyclesPerMm.size == responsePercent.size && frequenciesCyclesPerMm.size >= 2)
        for (r in 1 until frequenciesCyclesPerMm.size) {
            val f0 = frequenciesCyclesPerMm[r - 1]
            val f1 = frequenciesCyclesPerMm[r]
            val v0 = responsePercent[r - 1]
            val v1 = responsePercent[r]
            if (v0 >= targetPercent && v1 <= targetPercent) {
                if (v0 == v1) return f1
                val t = (targetPercent - v0) / (v1 - v0)
                return f0 * StrictMath.pow(f1 / f0, t)
            }
        }
        return null
    }

    // ------------------------------------------------------------------ PSF

    /** Analytic (truncated, normalised) Gaussian point-spread function for tests/benchmarks. */
    fun gaussianPsf(size: Int, sigmaPx: Double): DoubleArray {
        require(size > 0 && sigmaPx > 0.0)
        val c = (size - 1) / 2.0
        val out = DoubleArray(size * size)
        var sum = 0.0
        for (y in 0 until size) for (x in 0 until size) {
            val dx = x - c
            val dy = y - c
            val v = StrictMath.exp(-(dx * dx + dy * dy) / (2.0 * sigmaPx * sigmaPx))
            out[y * size + x] = v
            sum += v
        }
        for (i in out.indices) out[i] /= sum
        return out
    }

    /** Encircled energy: fraction of total PSF intensity inside [radiusPx] of the centroid. */
    fun encircledEnergy(psf: DoubleArray, width: Int, height: Int, pitchMm: Double, radiusPx: Double): Double {
        require(psf.size == width * height)
        val total = psf.sum()
        if (total <= 0.0) return 0.0
        val c = centroid(psf, width, height)
        var inside = 0.0
        for (y in 0 until height) for (x in 0 until width) {
            val r = hypot(x - c.first, y - c.second)
            if (r <= radiusPx) inside += psf[y * width + x]
        }
        return inside / total
    }

    private fun centroid(psf: DoubleArray, width: Int, height: Int): Pair<Double, Double> {
        var total = 0.0
        var sx = 0.0
        var sy = 0.0
        for (y in 0 until height) for (x in 0 until width) {
            val v = psf[y * width + x]
            total += v
            sx += x * v
            sy += y * v
        }
        if (total <= 0.0) return 0.0 to 0.0
        return (sx / total) to (sy / total)
    }

    /**
     * Point-spread statistics: energy, peak, centroid, second-moment widths, FWHM along the axes
     * through the peak (linear interpolation of the half-maximum crossing) and the 50%
     * encircled-energy radius.
     */
    fun psfMetrics(psf: DoubleArray, width: Int, height: Int, pitchMm: Double = 0.0): PsfMetrics {
        require(width > 0 && height > 0 && psf.size == width * height) { "PSF size mismatch" }
        require(pitchMm >= 0.0)
        var total = 0.0
        var peak = Double.NEGATIVE_INFINITY
        var peakX = 0
        var peakY = 0
        for (y in 0 until height) for (x in 0 until width) {
            val v = psf[y * width + x]
            total += v
            if (v > peak) {
                peak = v
                peakX = x
                peakY = y
            }
        }
        val c = centroid(psf, width, height)
        var varX = 0.0
        var varY = 0.0
        for (y in 0 until height) for (x in 0 until width) {
            val v = psf[y * width + x]
            val dx = x - c.first
            val dy = y - c.second
            varX += v * dx * dx
            varY += v * dy * dy
        }
        if (total > 0.0) {
            varX /= total
            varY /= total
        }
        val half = peak * 0.5

        fun halfWidth(direction: (Int) -> Pair<Int, Int>): Double {
            // walk right/up from the peak until the profile drops to half maximum
            fun walk(sign: Int): Double {
                var prevD = 0
                var prevV = peak
                var step = 1
                while (true) {
                    val (dx, dy) = direction(step * sign)
                    val x = peakX + dx
                    val y = peakY + dy
                    if (x !in 0 until width || y !in 0 until height) return Double.NaN
                    val v = psf[y * width + x]
                    if (v <= half) {
                        val t = if (prevV == v) 0.0 else ((prevV - half) / (prevV - v)).coerceIn(0.0, 1.0)
                        return prevD + t * (step - prevD)
                    }
                    prevD = step
                    prevV = v
                    step++
                }
            }
            val right = walk(1)
            val left = walk(-1)
            return if (right.isNaN() || left.isNaN()) Double.NaN else right + left
        }
        val fwhmX = halfWidth { it to 0 }
        val fwhmY = halfWidth { 0 to it }

        // Encircled-energy 50% radius: distribute each pixel's energy over its area with 4×4
        // sub-samples (removes pixel-centre radial quantisation) into fine shells around the
        // centroid and linearly interpolate the half-energy crossing inside the crossing shell.
        val shellWidth = 0.02
        val maxRadius = hypot(width.toDouble(), height.toDouble())
        val shellCount = (maxRadius / shellWidth).toInt() + 2
        val shellEnergy = DoubleArray(shellCount)
        val sub = 4
        val subWeight = 1.0 / (sub * sub)
        for (y in 0 until height) for (x in 0 until width) {
            val v = psf[y * width + x]
            if (v > 0.0) {
                val px = v * subWeight
                for (sy in 0 until sub) for (sx in 0 until sub) {
                    val rx = x + (sx + 0.5) / sub - 0.5
                    val ry = y + (sy + 0.5) / sub - 0.5
                    val r = hypot(rx - c.first, ry - c.second)
                    val bin = (r / shellWidth).toInt().coerceIn(0, shellCount - 1)
                    shellEnergy[bin] += px
                }
            }
        }
        var cum = 0.0
        var ee50 = Double.NaN
        if (total > 0.0) {
            for (bin in 0 until shellCount) {
                val next = cum + shellEnergy[bin] / total
                if (next >= 0.5) {
                    val frac = if (shellEnergy[bin] <= 0.0) 0.0 else ((0.5 - cum) / (shellEnergy[bin] / total)).coerceIn(0.0, 1.0)
                    ee50 = (bin + frac) * shellWidth
                    break
                }
                cum = next
            }
        }
        return PsfMetrics(
            width = width, height = height, sum = total, peak = peak,
            peakX = peakX, peakY = peakY, centroidX = c.first, centroidY = c.second,
            sigmaXPx = sqrt(varX), sigmaYPx = sqrt(varY),
            fwhmXPx = fwhmX, fwhmYPx = fwhmY,
            ee50RadiusPx = ee50, ee50RadiusUm = ee50 * pitchMm * 1000.0
        )
    }

    /**
     * Extracts the 1D 9-tap Gaussian blur kernel (w0..w4) from the halation blur shader source, so
     * the validation harness measures the same kernel the GPU runs. Returns kernel of length 9
     * ordered by offset −4..+4.
     */
    fun halationKernelFromGlsl(glslSource: String): DoubleArray {
        val regex = Regex("""const\s+float\s+w(\d)\s*=\s*([0-9.eE+-]+)\s*;""")
        val found = HashMap<Int, Double>()
        for (m in regex.findAll(glslSource)) {
            val idx = m.groupValues[1].toInt()
            val value = m.groupValues[2].toDouble()
            found[idx] = value
        }
        require(found.keys.containsAll(listOf(0, 1, 2, 3, 4))) {
            "halation blur shader must define w0..w4 (found ${found.keys.sorted()})"
        }
        return DoubleArray(9) { offset ->
            val k = abs(offset - 4)
            found.getValue(k)
        }
    }

    /** 2D separable point-spread function from a symmetric 1D kernel. */
    fun separablePsf(kernel1d: DoubleArray): DoubleArray {
        val n = kernel1d.size
        val out = DoubleArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            out[y * n + x] = kernel1d[y] * kernel1d[x]
        }
        return out
    }
}
