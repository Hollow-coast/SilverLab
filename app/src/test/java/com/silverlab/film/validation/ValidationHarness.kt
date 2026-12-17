package com.silverlab.film.validation

import java.lang.StrictMath
import com.silverlab.film.engine.FilmProfileCodec
import com.silverlab.film.engine.FilmProfileData
import com.silverlab.film.engine.FilmShaders
import com.silverlab.film.engine.FilmStock
import com.silverlab.film.engine.FilmStocks
import com.silverlab.film.engine.ScannerProfile
import com.silverlab.film.engine.ScannerProfiles
import com.silverlab.film.engine.Sensitometry
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

data class ValidationCheck(val id: String, val pass: Boolean, val detail: String)

data class ValidationBuild(
    val metrics: Map<String, Double>,
    val checks: List<ValidationCheck>,
    val sections: Map<String, Any?>,
    val reportJson: String,
    val markdown: String
)

data class GoldenMismatch(val key: String, val expected: Double, val actual: Double, val tolerance: Double)

data class GoldenComparison(
    val mismatches: List<GoldenMismatch>,
    val missingInGolden: List<String>,
    val missingInRun: List<String>
) {
    val passed: Boolean get() = mismatches.isEmpty() && missingInGolden.isEmpty() && missingInRun.isEmpty()
}

/**
 * Roadmap strategy §11: scientific validation harness for the pure-JVM film pipeline.
 *
 * Everything here runs on synthetic control scenes (ColorChecker-like reference values, neutral
 * wedges, slanted edge, point source, microtexture noise, resolution target) and the bundled v2
 * film profiles (Portra 400, Ektar 100, Vision3 500T, Velvia 50, HP5 Plus, T-Max 100).
 * Real ColorChecker/IT8 captures and cross-backend GPU renders are not available in CI; the report
 * states this explicitly instead of claiming physical certification.
 */
object ValidationHarness {
    const val REPORT_VERSION = 1

    private val assetsDir: File by lazy {
        listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
    }

    private data class Target(val key: String, val stock: FilmStock, val scanner: ScannerProfile, val profile: FilmProfileData)

    private val targetKeys = listOf("portra400", "ektar100", "vision500t", "velvia50", "hp5plus400", "tmax100")

    private fun scannerFor(stock: FilmStock): ScannerProfile = when {
        stock.isReversal -> ScannerProfiles.NORITSU_HS1800
        stock.isMonochrome -> ScannerProfiles.ILFORD_MULTIGRADE_FB
        else -> ScannerProfiles.FRONTIER_SP3000
    }

    private fun stockFor(key: String): FilmStock = when (key) {
        "portra400" -> FilmStocks.KODAK_PORTRA_400
        "ektar100" -> FilmStocks.KODAK_EKTAR_100
        "vision500t" -> FilmStocks.KODAK_VISION3_500T
        "velvia50" -> FilmStocks.FUJI_VELVIA_50
        "hp5plus400" -> FilmStocks.ILFORD_HP5_400
        "tmax100" -> FilmStocks.KODAK_TMAX_100
        else -> error("Unknown target $key")
    }

    private val targets: List<Target> by lazy {
        targetKeys.map { key ->
            val stock = stockFor(key)
            val bytes = File(assetsDir, "filmprofiles/v2/$key.slfp2").readBytes()
            val profile = FilmProfileCodec.decode(key, bytes)
            Target(key, stock, scannerFor(stock), profile)
        }
    }

    /** Absolute tolerance stored in the golden file; comparison also allows 1e-4 relative drift. */
    fun toleranceFor(key: String): Double = when {
        key.startsWith("color.") -> 2e-3
        key.startsWith("psf.") -> 1e-3
        key.startsWith("mtf.table.") -> 2e-3
        key.startsWith("grain.nps.") -> 1e-9
        key.startsWith("grain.rms4.") -> 1e-3
        key.startsWith("density.") -> 2e-4
        else -> 5e-4
    }

    fun withinTolerance(actual: Double, expected: Double, tolerance: Double): Boolean {
        if (!actual.isFinite() || !expected.isFinite()) return false
        return abs(actual - expected) <= tolerance + 1e-4 * abs(expected)
    }

    // ------------------------------------------------------------------ color

    private fun validateColor(metrics: LinkedHashMap<String, Double>, checks: MutableList<ValidationCheck>, sections: MutableMap<String, Any?>) {
        val colorSection = LinkedHashMap<String, Any?>()
        for (t in targets) {
            val perScene = LinkedHashMap<String, Any?>()
            for (scene in ControlScenes.colorScenes()) {
                val values = DoubleArray(scene.patches.size)
                var finite = true
                for ((i, patch) in scene.patches.withIndex()) {
                    val out = Sensitometry.renderPixelSrgb(
                        patch.linearRgb(), t.stock, t.scanner,
                        sceneCct = t.stock.balanceCct, scannerWb = 0.65f,
                        profile = t.profile
                    )
                    if (!out.all { it.isFinite() && it in 0f..1f }) finite = false
                    values[i] = ColorMetrics.deltaE2000Srgb(patch.srgb, out)
                }
                val summary = ColorMetrics.summarize(values)
                metrics["color.${t.key}.${scene.id}.mean"] = summary.mean
                metrics["color.${t.key}.${scene.id}.median"] = summary.median
                metrics["color.${t.key}.${scene.id}.max"] = summary.max
                perScene[scene.id] = linkedMapOf(
                    "patches" to scene.patches.size,
                    "mean" to summary.mean,
                    "median" to summary.median,
                    "max" to summary.max,
                    "min" to summary.min
                )
                checks.add(ValidationCheck("color.${t.key}.${scene.id}.finite", finite && summary.mean.isFinite(), "n=${scene.patches.size} mean=${fmt(summary.mean)} max=${fmt(summary.max)}"))
            }
            colorSection[t.key] = linkedMapOf(
                "stock" to t.stock.name,
                "profile" to t.profile.id,
                "scanner" to t.scanner.name,
                "scenes" to perScene
            )
        }
        sections["color"] = linkedMapOf(
            "metric" to "CIEDE2000 (sRGB D65 -> CIELAB), source synthetic patch vs rendered pixel",
            "scenes" to ControlScenes.colorScenes().map { mapOf("id" to it.id, "title" to it.title, "patches" to it.patches.size, "synthetic" to it.synthetic) },
            "results" to colorSection
        )
    }

    // ------------------------------------------------------------------ density

    private fun validateDensity(metrics: LinkedHashMap<String, Double>, checks: MutableList<ValidationCheck>, sections: MutableMap<String, Any?>) {
        val densitySection = LinkedHashMap<String, Any?>()
        for (t in targets) {
            val physical = t.profile.physical
            val profileOut = LinkedHashMap<String, Any?>()
            val channels = t.profile.curves.indices.toList()
            for (ch in channels) {
                val label = if (t.profile.curves.size == 1) "Y" else "RGB"[ch].toString()
                val curve = t.profile.curveForChannel(ch)
                val dMin = curve.densityMin.toDouble()
                val dMax = curve.densityMax.toDouble()
                val range = DensityMetrics.range(doubleArrayOf(dMin, dMax))
                // Regression slope over a uniform log10 exposure grid (-2..+2 EV in 0.05 steps).
                val xs = DoubleArray(81) { -2.0 + 0.05 * it }
                val ys = DoubleArray(xs.size) { curve.densityAt(xs[it].toFloat()).toDouble() }
                val gamma = DensityMetrics.gamma(xs, ys)
                val contrastGamma = DensityMetrics.contrastGamma(xs, ys)
                metrics["density.${t.key}.$label.dmin"] = dMin
                metrics["density.${t.key}.$label.dmax"] = dMax
                metrics["density.${t.key}.$label.range"] = range.range
                metrics["density.${t.key}.$label.gamma"] = gamma
                metrics["density.${t.key}.$label.contrast_gamma"] = contrastGamma
                profileOut[label] = linkedMapOf(
                    "dmin" to dMin, "dmax" to dMax, "range" to range.range,
                    "gamma" to gamma, "contrast_gamma" to contrastGamma
                )
                checks.add(ValidationCheck(
                    "density.${t.key}.$label.range",
                    dMin.isFinite() && dMax.isFinite() && dMax > dMin && contrastGamma > 0.05,
                    "Dmin=${fmt(dMin)} Dmax=${fmt(dMax)} gamma=${fmt(gamma)}"
                ))
            }

            val href = physical?.tables?.get("HREF")
            if (href != null) {
                val meta = physical.records.getValue("HREF")
                val align = meta.conditions.substringBefore(" ")
                val unitChannels = meta.units.substringAfter('_')
                for ((i, chChar) in unitChannels.withIndex()) {
                    val ch = if (chChar == 'Y') 0 else "RGB".indexOf(chChar)
                    val curve = t.profile.curveForChannel(ch)
                    val sum = curve.densityMin + curve.densityMax
                    val x0 = if (align == "grey") 0f else curve.logExposureForDensity(if (t.profile.isReversal) sum - 1f else 1f)
                    val reference = DoubleArray(href.rows)
                    val actual = DoubleArray(href.rows)
                    for (r in 0 until href.rows) {
                        val ev = href[r, 0]
                        reference[r] = href[r, i + 1].toDouble()
                        val raw = curve.densityAt(x0 + ev * log10(2f))
                        actual[r] = (if (t.profile.isReversal) sum - raw else raw).toDouble()
                    }
                    val err = DensityMetrics.error(reference, actual)
                    metrics["density.${t.key}.$chChar.href_mae"] = err.mae
                    metrics["density.${t.key}.$chChar.href_rmse"] = err.rmse
                    metrics["density.${t.key}.$chChar.href_max_abs"] = err.maxAbs
                    metrics["density.${t.key}.$chChar.href_bias"] = err.bias
                    checks.add(ValidationCheck(
                        "density.${t.key}.$chChar.href_mae",
                        err.mae.isFinite() && err.mae < 0.5,
                        "n=${err.n} MAE=${fmt(err.mae)} RMSE=${fmt(err.rmse)} max=${fmt(err.maxAbs)}"
                    ))
                }
            }
            densitySection[t.key] = profileOut
        }
        sections["density"] = linkedMapOf(
            "metric" to "Dmin/Dmax, sensitometric gamma dD/d(log10 E), HREF MAE Density (profile curves vs reference table)",
            "results" to densitySection
        )
    }

    // ------------------------------------------------------------------ grain

    private fun gaussianPatch(width: Int, height: Int, seed: Long, sigma: Double): DensityPatch {
        val rng = SplitMix64(seed)
        val values = DoubleArray(width * height) { sigma * DensityPatch.gaussian(rng) }
        return DensityPatch(width, height, values)
    }

    /** Separable [1,2,1]/4 binomial blur with edge clamping, applied twice (PSD gain cos^4). */
    private fun blur121Twice(patch: DensityPatch): DensityPatch {
        var cur = patch
        repeat(2) {
            val w = cur.width
            val h = cur.height
            val tmp = DoubleArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val xm = maxOf(x - 1, 0)
                val xp = minOf(x + 1, w - 1)
                tmp[y * w + x] = 0.25 * cur[y, xm] + 0.5 * cur[y, x] + 0.25 * cur[y, xp]
            }
            val out = DoubleArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val ym = maxOf(y - 1, 0)
                val yp = minOf(y + 1, h - 1)
                out[y * w + x] = 0.25 * tmp[ym * w + x] + 0.5 * tmp[y * w + x] + 0.25 * tmp[yp * w + x]
            }
            cur = DensityPatch(w, h, out)
        }
        return cur
    }

    /** Analytic radial NPS reference for the twice-blurred white-noise field, same binning as radialNps. */
    private fun analyticCorrelatedNps(
        patch: DensityPatch, sigma: Double, pitchMm: Double, binWidth: Double, binCount: Int
    ): RadialSpectrum {
        val w = patch.width
        val h = patch.height
        val sums = DoubleArray(binCount)
        val counts = IntArray(binCount)
        val scaleX = 1.0 / (pitchMm * w)
        val scaleY = 1.0 / (pitchMm * h)
        for (fy in 0 until h) {
            val ky = if (fy < h / 2) fy else fy - h
            val fyCyc = ky * scaleY
            val hy = StrictMath.cos(StrictMath.PI * fyCyc * pitchMm).pow(8)
            for (fx in 0 until w) {
                if (fx == 0 && fy == 0) continue
                val kx = if (fx < w / 2) fx else fx - w
                val fxCyc = kx * scaleX
                val hx = StrictMath.cos(StrictMath.PI * fxCyc * pitchMm).pow(8)
                val r = StrictMath.hypot(fxCyc, fyCyc)
                val bin = (r / binWidth).toInt()
                if (bin in 0 until binCount) {
                    sums[bin] += sigma * sigma * pitchMm * pitchMm * hx * hy
                    counts[bin]++
                }
            }
        }
        val values = DoubleArray(binCount) { if (counts[it] > 0) sums[it] / counts[it] else 0.0 }
        val centers = DoubleArray(binCount) { (it + 0.5) * binWidth }
        return RadialSpectrum(centers, values, counts)
    }

    /** Ensemble-averaged radial NPS over equally sized patches (same grid -> identical counts). */
    private fun ensembleRadialNps(
        patches: List<DensityPatch>, pitchMm: Double, binWidth: Double, binCount: Int
    ): RadialSpectrum {
        require(patches.isNotEmpty())
        val sums = DoubleArray(binCount)
        var counts: IntArray? = null
        for (p in patches) {
            val spectrum = FourierMetrics.radialNps(p, pitchMm, binWidth, binCount)
            for (i in 0 until binCount) sums[i] += spectrum.values[i]
            if (counts == null) counts = spectrum.counts.copyOf()
        }
        val values = DoubleArray(binCount) { sums[it] / patches.size }
        return RadialSpectrum(DoubleArray(binCount) { (it + 0.5) * binWidth }, values, counts!!)
    }

    private fun validateGrain(metrics: LinkedHashMap<String, Double>, checks: MutableList<ValidationCheck>, sections: MutableMap<String, Any?>) {
        val size = 64
        val pitchMm = 0.01
        val sigma = 0.02
        val white = gaussianPatch(size, size, 0x51_4C_47_31L, sigma)
        val rms = DensityMetrics.rmsGranularity(white.values)
        metrics["grain.rms.white_sigma0p02"] = rms
        checks.add(ValidationCheck("grain.rms.white", abs(rms - 20.0) < 0.5, "RMS granularity=${fmt(rms)} (expect 20.0 ± 0.5)"))

        val bins = 40
        val binWidth = 1.0 // cycles/mm
        val frames = 24
        val whiteNps = ensembleRadialNps(
            (0 until frames).map { gaussianPatch(size, size, 0x51_4C_47_31L + it * -0x61C8864680B583EBL, sigma) },
            pitchMm, binWidth, bins
        )
        val analyticLevel = sigma * sigma * pitchMm * pitchMm
        val occupied = whiteNps.values.indices.filter { whiteNps.counts[it] >= 8 }
        val measuredLevel = occupied.map { whiteNps.values[it] }.average()
        val relLevel = measuredLevel / analyticLevel
        var sq = 0.0
        for (i in occupied) {
            val d = whiteNps.values[i] - analyticLevel
            sq += d * d
        }
        val relRmseWhite = sqrt(sq / occupied.size) / analyticLevel
        metrics["grain.nps.white.level"] = measuredLevel
        metrics["grain.nps.white.rel_level"] = relLevel
        metrics["grain.nps.white.rel_rmse_to_analytic"] = relRmseWhite
        checks.add(ValidationCheck(
            "grain.nps.white",
            abs(relLevel - 1.0) < 0.15 && relRmseWhite < 0.35,
            "mean NPS=${fmt(measuredLevel)} D²mm² (analytic ${fmt(analyticLevel)}), relRMSE=${fmt(relRmseWhite)}"
        ))

        val acfWhite = FourierMetrics.acfAtLags(white, 8)
        metrics["grain.acf.white.lag1"] = acfWhite[1]
        metrics["grain.acf.white.lag2"] = acfWhite[2]
        metrics["grain.acf.white.corr_len"] = FourierMetrics.acfCorrelationLengthPx(acfWhite)
        val whiteDelta = DoubleArray(acfWhite.size) { if (it == 0) 1.0 else 0.0 }
        metrics["grain.acf.white.rmse_to_delta"] = FourierMetrics.acfRmse(acfWhite, whiteDelta)
        checks.add(ValidationCheck(
            "grain.acf.white",
            abs(acfWhite[1]) < 0.05 && FourierMetrics.acfCorrelationLengthPx(acfWhite) == 0.0,
            "ACF(1)=${fmt(acfWhite[1])}, corrLen=${fmt(FourierMetrics.acfCorrelationLengthPx(acfWhite))} px"
        ))

        val correlated = blur121Twice(white)
        val acfCorr = FourierMetrics.acfAtLags(correlated, 8)
        for (lag in 1..4) metrics["grain.acf.correlated.lag$lag"] = acfCorr[lag]
        val corrLen = FourierMetrics.acfCorrelationLengthPx(acfCorr)
        metrics["grain.acf.correlated.corr_len_px"] = corrLen
        val corrNps = ensembleRadialNps(
            (0 until frames).map {
                blur121Twice(gaussianPatch(size, size, 0x51_4C_47_31L + it * -0x61C8864680B583EBL, sigma))
            },
            pitchMm, binWidth, bins
        )
        val corrRef = analyticCorrelatedNps(correlated, sigma, pitchMm, binWidth, bins)
        val npsRmse = FourierMetrics.npsRmse(corrNps, corrRef)
        val corrLevel = corrNps.values.indices.filter { corrNps.counts[it] >= 8 }.map { corrNps.values[it] }.average()
        metrics["grain.nps.correlated.rmse"] = npsRmse
        metrics["grain.nps.correlated.rel_rmse"] = npsRmse / corrLevel
        metrics["grain.nps.correlated.level"] = corrLevel
        checks.add(ValidationCheck(
            "grain.acf.correlated",
            acfCorr[1] > 0.2 && corrLen > 0.5 && corrLen < 4.0,
            "ACF(1)=${fmt(acfCorr[1])}, corrLen=${fmt(corrLen)} px"
        ))
        checks.add(ValidationCheck(
            "grain.nps.correlated",
            npsRmse / corrLevel < 0.35,
            "NPS RMSE=${fmt(npsRmse)} D²mm² over $frames frames, rel=${fmt(npsRmse / corrLevel)}"
        ))

        // Pipeline grain response: density fluctuation is linear in the supplied zero-mean sample
        // (away from clipping) and scales with the stock's grain amplitude.
        val portra = targets.first { it.key == "portra400" }
        val grey = floatArrayOf(0.18f, 0.18f, 0.18f)
        val base = Sensitometry.developedDensity(grey, portra.stock, sceneCct = portra.stock.balanceCct, profile = portra.profile)
        val rng = SplitMix64(0x47_52_41_49L)
        val unit = DoubleArray(size * size) { DensityPatch.gaussian(rng) }
        fun densityDelta(sampleSigma: Double): DoubleArray = DoubleArray(size * size) { i ->
            val v = (sampleSigma * unit[i]).toFloat()
            val fl = floatArrayOf(v, v, v)
            val d = Sensitometry.developedDensity(
                grey, portra.stock, sceneCct = portra.stock.balanceCct, grainScale = 1f,
                grainFluctuation = fl, profile = portra.profile
            )
            d[1].toDouble() - base[1].toDouble()
        }
        // Small sample amplitudes keep the response away from the 0..1 density clamps.
        val rms1 = DensityMetrics.rmsGranularity(densityDelta(0.25))
        val rms2 = DensityMetrics.rmsGranularity(densityDelta(0.5))
        val amp = Sensitometry.grainAmplitude(portra.stock, 1f)
        metrics["grain.pipeline.portra.rms_per_unit"] = rms1 / 0.25
        metrics["grain.pipeline.portra.linearity_ratio"] = rms2 / rms1
        checks.add(ValidationCheck(
            "grain.pipeline.portra",
            rms1 > 0.0 && abs(rms2 / rms1 - 2.0) < 0.03,
            "RMS(σ=0.25)=${fmt(rms1)} ×1000D, RMS(σ=0.5)/RMS(σ=0.25)=${fmt(rms2 / rms1)}, amplitude=${fmt(amp.toDouble())}"
        ))

        // Measured calibration tables bundled with the v2 profiles.
        val hp5 = targets.first { it.key == "hp5plus400" }.profile.physical!!.tables.getValue("ACF1")
        var rhoX = 0.0
        var rhoY = 0.0
        var sig = 0.0
        for (r in 0 until hp5.rows) {
            sig += hp5[r, 1]
            rhoX += hp5[r, 2]
            rhoY += hp5[r, 3]
        }
        metrics["grain.acf1.hp5.mean_sigma"] = sig / hp5.rows
        metrics["grain.acf1.hp5.mean_rho_x"] = rhoX / hp5.rows
        metrics["grain.acf1.hp5.mean_rho_y"] = rhoY / hp5.rows
        checks.add(ValidationCheck(
            "grain.acf1.hp5",
            hp5.rows == 22 && (rhoX / hp5.rows) > 0.0 && (rhoY / hp5.rows) > 0.0,
            "rows=${hp5.rows} mean rho_x=${fmt(rhoX / hp5.rows)} rho_y=${fmt(rhoY / hp5.rows)}"
        ))

        val visionNps = targets.first { it.key == "vision500t" }.profile.physical!!.tables.getValue("NPSR")
        val fit = DoubleArray(visionNps.rows) { visionNps[it, 1].toDouble() }
        val check = DoubleArray(visionNps.rows) { visionNps[it, 2].toDouble() }
        val npsTableRmse = FourierMetrics.npsRmse(
            RadialSpectrum(DoubleArray(visionNps.rows) { visionNps[it, 0].toDouble() }, fit, IntArray(visionNps.rows) { 1 }),
            RadialSpectrum(DoubleArray(visionNps.rows) { visionNps[it, 0].toDouble() }, check, IntArray(visionNps.rows) { 1 })
        )
        metrics["grain.npsr.vision500t.rmse_db"] = npsTableRmse
        checks.add(ValidationCheck(
            "grain.npsr.vision500t",
            visionNps.rows == 11 && npsTableRmse.isFinite() && npsTableRmse < 3.0,
            "NPSR fit-vs-check RMSE=${fmt(npsTableRmse)} dB over ${visionNps.rows} bins"
        ))

        for ((key, expected) in listOf("velvia50" to 9.0, "tmax100" to 8.0)) {
            val table = targets.first { it.key == key }.profile.physical!!.tables.getValue("RMS4")
            metrics["grain.rms4.$key"] = table[0, 0].toDouble()
            checks.add(ValidationCheck(
                "grain.rms4.$key",
                abs(table[0, 0] - expected) < 1e-4,
                "RMS granularity (×1000D, 48 µm)=${fmt(table[0, 0].toDouble())}"
            ))
        }

        sections["grain"] = linkedMapOf(
            "metric" to "RMS Granularity (1000×σ_D), radial NPS (Hann-windowed FFT), direction-averaged ACF, NPS RMSE",
            "fields" to linkedMapOf(
                "size" to size, "pixel_pitch_mm" to pitchMm, "sigma_D" to sigma, "nps_bins" to bins, "nps_bin_width_cyc_per_mm" to binWidth, "nps_ensemble_frames" to frames,
                "white_rms_x1000" to rms, "correlated_acf" to acfCorr.toList(), "white_acf" to acfWhite.toList()
            )
        )
    }

    // ------------------------------------------------------------------ MTF / PSF

    private fun validateMtfPsf(metrics: LinkedHashMap<String, Double>, checks: MutableList<ValidationCheck>, sections: MutableMap<String, Any?>) {
        val pitchMm = 0.01 // 10 µm pixel pitch
        // Analytic Gaussian LSF -> MTF
        val gSigmaPx = 1.2
        val lsf = DoubleArray(33) { idx ->
            val x = (idx - 16).toDouble()
            StrictMath.exp(-(x * x) / (2.0 * gSigmaPx * gSigmaPx))
        }
        val gaussianMtf = FourierMetrics.mtfFromLsf(lsf, pitchMm)
        val mtf50 = FourierMetrics.mtf50(gaussianMtf)
        val mtf10 = FourierMetrics.mtf10(gaussianMtf)
        val analytic50 = sqrt(ln(2.0) / (2.0 * Math.PI * Math.PI)) / gSigmaPx / pitchMm
        val analytic10 = sqrt(ln(10.0) / (2.0 * Math.PI * Math.PI)) / gSigmaPx / pitchMm
        requireNotNull(mtf50); requireNotNull(mtf10)
        metrics["mtf.analytic.mtf50"] = mtf50
        metrics["mtf.analytic.mtf10"] = mtf10
        metrics["mtf.analytic.mtf50_rel_error"] = abs(mtf50 - analytic50) / analytic50
        metrics["mtf.analytic.mtf10_rel_error"] = abs(mtf10 - analytic10) / analytic10
        checks.add(ValidationCheck(
            "mtf.analytic.gaussian_lsf",
            abs(mtf50 - analytic50) / analytic50 < 0.02 && abs(mtf10 - analytic10) / analytic10 < 0.03,
            "MTF50=${fmt(mtf50)} (analytic ${fmt(analytic50)}) cyc/mm, MTF10=${fmt(mtf10)} (analytic ${fmt(analytic10)}) cyc/mm"
        ))

        // Synthetic step edge from the control-scene generator (angle 0: exact column ESF).
        val edgeScene = ControlScenes.slantedEdge(width = 192, height = 192, angleDeg = 0.0)
        val esf = DoubleArray(edgeScene.width) { x ->
            var sum = 0.0
            for (y in 0 until edgeScene.height) sum += edgeScene[x, y][1]
            sum / edgeScene.height
        }
        val edgeCurve = FourierMetrics.mtfFromEdge(esf, pitchMm)
        val edge50 = FourierMetrics.mtf50(edgeCurve)
        requireNotNull(edge50)
        metrics["mtf.edge_synthetic.mtf50"] = edge50
        checks.add(ValidationCheck(
            "mtf.edge_synthetic",
            edge50 > 0.0 && edge50 < 0.5 / pitchMm,
            "synthetic smoothstep edge MTF50=${fmt(edge50)} cyc/mm (Nyquist ${fmt(0.5 / pitchMm)})"
        ))

        // Full-pipeline ESF (scene linear step -> film -> sRGB -> linear) for two reference stocks.
        for ((key, channel) in listOf("portra400" to 1, "velvia50" to 1)) {
            val t = targets.first { it.key == key }
            val esfRendered = DoubleArray(64) { x ->
                val u = ((x - 31.5) / 6.0).coerceIn(-1.0, 1.0)
                val smooth = (u + 1.0) * 0.5
                val ramp = smooth * smooth * (3.0 - 2.0 * smooth)
                val H = 0.03 + (0.70 - 0.03) * ramp
                val srgb = Sensitometry.renderChannelSrgb(
                    H.toFloat(), t.stock, t.scanner, channel,
                    sceneCct = t.stock.balanceCct, profile = t.profile
                )
                ColorMetrics.srgbToLinear(srgb.toDouble())
            }
            val curve = FourierMetrics.mtfFromEdge(esfRendered, pitchMm)
            val f50 = FourierMetrics.mtf50(curve)
            val f10 = FourierMetrics.mtf10(curve)
            requireNotNull(f50); requireNotNull(f10)
            metrics["mtf.pipeline.$key.green.mtf50"] = f50
            metrics["mtf.pipeline.$key.green.mtf10"] = f10
            checks.add(ValidationCheck(
                "mtf.pipeline.$key.green",
                f50 > 1.0 && f50 < 0.5 / pitchMm && f10 > f50,
                "MTF50=${fmt(f50)} cyc/mm, MTF10=${fmt(f10)} cyc/mm"
            ))
        }

        // Measured MTFR tables bundled with the profiles.
        val tableSection = LinkedHashMap<String, Any?>()
        for (t in targets) {
            val table = t.profile.physical?.tables?.get("MTFR") ?: continue
            val meta = t.profile.physical.records.getValue("MTFR")
            val chNames = meta.units.substringAfter('_')
            val perCh = LinkedHashMap<String, Any?>()
            for ((i, ch) in chNames.withIndex()) {
                val j = i + 1
                val freqs = DoubleArray(table.rows) { table[it, 0].toDouble() }
                val resp = DoubleArray(table.rows) { table[it, j].toDouble() }
                val f50 = FourierMetrics.tableCrossing(freqs, resp, 50.0)
                val f10 = FourierMetrics.tableCrossing(freqs, resp, 10.0)
                if (f50 != null) metrics["mtf.table.${t.key}.$ch.mtf50"] = f50
                if (f10 != null) metrics["mtf.table.${t.key}.$ch.mtf10"] = f10
                perCh[ch.toString()] = linkedMapOf("mtf50" to f50, "mtf10" to f10, "rows" to table.rows)
                checks.add(ValidationCheck(
                    "mtf.table.${t.key}.$ch",
                    (f50 == null || (f50 > 0.0 && f50 <= freqs.last())) &&
                        (f10 == null || (f10 > 0.0 && f10 <= freqs.last())),
                    "MTF50=${f50?.let { fmt(it) } ?: "outside band"}, MTF10=${f10?.let { fmt(it) } ?: "outside band"} (${fmt(freqs.last())} cyc/mm max)"
                ))
            }
            tableSection[t.key] = perCh
        }

        // PSF: analytic Gaussian, control-scene point source, and the halation blur shader kernel.
        val psfSigma = 1.5
        val psfSize = 65
        val gauss = FourierMetrics.gaussianPsf(psfSize, psfSigma)
        val gaussMetrics = FourierMetrics.psfMetrics(gauss, psfSize, psfSize, pitchMm)
        metrics["psf.gaussian.sigma_x_px"] = gaussMetrics.sigmaXPx
        metrics["psf.gaussian.sigma_y_px"] = gaussMetrics.sigmaYPx
        metrics["psf.gaussian.fwhm_x_px"] = gaussMetrics.fwhmXPx
        metrics["psf.gaussian.fwhm_y_px"] = gaussMetrics.fwhmYPx
        metrics["psf.gaussian.ee50_radius_px"] = gaussMetrics.ee50RadiusPx
        val fwhmAnalytic = 2.0 * sqrt(2.0 * ln(2.0)) * psfSigma
        val ee50Analytic = psfSigma * sqrt(2.0 * ln(2.0)) // radius where 1 - exp(-r²/(2σ²)) = 0.5
        checks.add(ValidationCheck(
            "psf.gaussian",
            abs(gaussMetrics.fwhmXPx - fwhmAnalytic) / fwhmAnalytic < 0.01 &&
                abs(gaussMetrics.ee50RadiusPx - ee50Analytic) / ee50Analytic < 0.02 &&
                abs(gaussMetrics.centroidX - 32.0) < 1e-6,
            "FWHM=${fmt(gaussMetrics.fwhmXPx)} px (analytic ${fmt(fwhmAnalytic)}), EE50=${fmt(gaussMetrics.ee50RadiusPx)} px (analytic ${fmt(ee50Analytic)})"
        ))

        val pointScene = ControlScenes.pointSource(psfSize, psfSigma)
        val pointPatch = DoubleArray(psfSize * psfSize) { i ->
            val x = i % psfSize
            val y = i / psfSize
            pointScene[x, y][1].toDouble()
        }
        val pointMetrics = FourierMetrics.psfMetrics(pointPatch, psfSize, psfSize, pitchMm)
        metrics["psf.point_source.sigma_x_px"] = pointMetrics.sigmaXPx
        metrics["psf.point_source.fwhm_x_px"] = pointMetrics.fwhmXPx
        metrics["psf.point_source.ee50_radius_px"] = pointMetrics.ee50RadiusPx
        metrics["psf.point_source.ee50_radius_um"] = pointMetrics.ee50RadiusUm
        checks.add(ValidationCheck(
            "psf.point_source",
            abs(pointMetrics.sigmaXPx - psfSigma) < 0.05 && pointMetrics.peakX == 32 && pointMetrics.peakY == 32,
            "scene point source σ=${fmt(pointMetrics.sigmaXPx)} px, FWHM=${fmt(pointMetrics.fwhmXPx)} px, EE50=${fmt(pointMetrics.ee50RadiusPx)} px"
        ))

        val kernel = FourierMetrics.halationKernelFromGlsl(FilmShaders.GAUSSIAN_BLUR_FRAG)
        val kernelSum = kernel.sum()
        val halationPsf = FourierMetrics.separablePsf(kernel)
        val halMetrics = FourierMetrics.psfMetrics(halationPsf, 9, 9, pitchMm)
        metrics["psf.halation.kernel_sum"] = kernelSum
        metrics["psf.halation.peak"] = halMetrics.peak
        metrics["psf.halation.fwhm_x_px"] = halMetrics.fwhmXPx
        metrics["psf.halation.ee50_radius_px"] = halMetrics.ee50RadiusPx
        checks.add(ValidationCheck(
            "psf.halation_kernel",
            abs(kernelSum - 1.0) < 1e-4 && halMetrics.peakX == 4 && halMetrics.peakY == 4 && halMetrics.peak > 0.05,
            "9-tap GLSL kernel sum=${fmt(kernelSum)}, 2D PSF peak=${fmt(halMetrics.peak)}, FWHM=${fmt(halMetrics.fwhmXPx)} px"
        ))

        sections["mtf_psf"] = linkedMapOf(
            "metric" to "MTF50/MTF10 from LSF/ESF (cycles/mm), profile MTFR table crossings, PSF Gaussian FWHM/EE50, halation blur PSF",
            "pixel_pitch_mm" to pitchMm,
            "analytic_gaussian_lsf" to linkedMapOf("mtf50" to mtf50, "mtf10" to mtf10, "analytic_mtf50" to analytic50, "analytic_mtf10" to analytic10),
            "pipeline_esf" to listOf("portra400", "velvia50"),
            "mtfr_tables" to tableSection,
            "halation_kernel_1d" to kernel.toList()
        )
    }

    // ------------------------------------------------------------------ GPU parity

    private fun quantize8(v: Double): Int = (v.coerceIn(0.0, 1.0) * 255.0 + 0.5).toInt().coerceIn(0, 255)

    private fun validateParity(metrics: LinkedHashMap<String, Double>, checks: MutableList<ValidationCheck>, sections: MutableMap<String, Any?>) {
        val pixels = 512 * 512
        val rng = SplitMix64(0x50_41_52_49L)
        val expected = FloatArray(pixels * 3) { (rng.nextDouble() * 0.98 + 0.01).toFloat() }
        val identical = GpuParity.compare(expected, expected.copyOf())
        metrics["parity.self.max_abs_diff"] = identical.maxAbsDiff
        metrics["parity.self.identical_pixel_fraction"] = identical.identicalPixelFraction
        metrics["parity.self.pass"] = if (identical.pass) 1.0 else 0.0
        checks.add(ValidationCheck("parity.self", identical.pass && identical.maxAbsDiff == 0.0, "identical rasters: diff=0, pass=${identical.pass}"))

        // One pixel shifted by exactly +1/255: within the max-diff budget and 99.999% pixel match target.
        val oneLsb = expected.copyOf()
        oneLsb[300] = (oneLsb[300] + 1.0 / 255.0).toFloat()
        oneLsb[301] = (oneLsb[301] + 1.0 / 255.0).toFloat()
        oneLsb[302] = (oneLsb[302] + 1.0 / 255.0).toFloat()
        val within = GpuParity.compare(expected, oneLsb)
        metrics["parity.one_lsb.max_abs_diff"] = within.maxAbsDiff
        metrics["parity.one_lsb.within_one_lsb_fraction"] = within.withinOneLsbFraction
        metrics["parity.one_lsb.identical_pixel_fraction"] = within.identicalPixelFraction
        metrics["parity.one_lsb.pass"] = if (within.pass) 1.0 else 0.0
        checks.add(ValidationCheck(
            "parity.one_lsb",
            within.passMaxDiff && within.passPixelMatch && within.identicalPixelFraction > 0.99999,
            "maxDiff=${fmt(within.maxAbsDiff)} (limit ${fmt(GpuParity.MAX_DIFF_LIMIT)}), identicalPixels=${fmt(within.identicalPixelFraction)}"
        ))

        // One pixel shifted by +2/255: must fail the max-diff budget.
        val twoLsb = expected.copyOf()
        twoLsb[0] = (twoLsb[0] - 2.0 / 255.0).toFloat()
        val violated = GpuParity.compare(expected, twoLsb)
        metrics["parity.two_lsb.max_abs_diff"] = violated.maxAbsDiff
        metrics["parity.two_lsb.pass"] = if (violated.pass) 1.0 else 0.0
        checks.add(ValidationCheck(
            "parity.two_lsb_detected",
            !violated.passMaxDiff && violated.maxAbsDiff > GpuParity.MAX_DIFF_LIMIT,
            "2/255 shift detected: maxDiff=${fmt(violated.maxAbsDiff)}, passMaxDiff=${violated.passMaxDiff}"
        ))

        // CPU pipeline determinism as an 8-bit RGB patch (same input twice -> identical pixels).
        val portra = targets.first { it.key == "portra400" }
        val w = 16
        val h = 16
        val a = IntArray(w * h * 3)
        val b = IntArray(w * h * 3)
        val scene = ControlScenes.microtextureNoise(w, seed = 0x44_45_54L)
        for (p in 0 until w * h) {
            val x = p % w
            val y = p / w
            val rgb = scene[x, y]
            val linear = floatArrayOf(
                ColorMetrics.srgbToLinear(rgb[0].toDouble()).toFloat(),
                ColorMetrics.srgbToLinear(rgb[1].toDouble()).toFloat(),
                ColorMetrics.srgbToLinear(rgb[2].toDouble()).toFloat()
            )
            val outA = Sensitometry.renderPixelSrgb(linear, portra.stock, portra.scanner, sceneCct = portra.stock.balanceCct, profile = portra.profile)
            val outB = Sensitometry.renderPixelSrgb(linear, portra.stock, portra.scanner, sceneCct = portra.stock.balanceCct, profile = portra.profile)
            for (c in 0..2) {
                a[p * 3 + c] = quantize8(outA[c].toDouble())
                b[p * 3 + c] = quantize8(outB[c].toDouble())
            }
        }
        val cpuDet = GpuParity.compare8Bit(a, b)
        metrics["parity.cpu_determinism.max_abs_diff"] = cpuDet.maxAbsDiff
        metrics["parity.cpu_determinism.identical_pixel_fraction"] = cpuDet.identicalPixelFraction
        metrics["parity.cpu_determinism.pass"] = if (cpuDet.pass) 1.0 else 0.0
        checks.add(ValidationCheck(
            "parity.cpu_determinism",
            cpuDet.pass && cpuDet.maxAbsDiff == 0.0,
            "Portra 400 16×16 microtexture rendered twice: identical=${fmt(cpuDet.identicalPixelFraction)}"
        ))

        sections["gpu_parity"] = linkedMapOf(
            "status" to "not_run_requires_device",
            "criteria" to linkedMapOf(
                "max_abs_diff" to GpuParity.MAX_DIFF_LIMIT,
                "min_identical_pixel_fraction" to GpuParity.MIN_IDENTICAL_PIXEL_FRACTION
            ),
            "note" to "Cross-backend Vulkan/GLES/Metal pixel parity needs a physical Android device and identical grain seed; CI verifies the parity metric and CPU determinism only.",
            "cpu_self_test" to linkedMapOf(
                "pixels" to pixels,
                "self_max_abs_diff" to identical.maxAbsDiff,
                "one_lsb_identical_pixel_fraction" to within.identicalPixelFraction,
                "one_lsb_pass" to within.pass,
                "two_lsb_detected" to !violated.pass
            )
        )
    }

    // ------------------------------------------------------------------ build

    private fun fmt(v: Double): String =
        if (v != 0.0 && abs(v) < 1e-3) String.format(Locale.US, "%.3e", v) else String.format(Locale.US, "%.4f", v)

    fun goldenEntries(metrics: Map<String, Double>): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (key in metrics.keys.sorted()) {
            val value = metrics.getValue(key)
            out[key] = linkedMapOf("value" to value, "tolerance" to toleranceFor(key))
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    fun compareGolden(metrics: Map<String, Double>, goldenFile: File): GoldenComparison {
        require(goldenFile.isFile) { "Golden file not found: ${goldenFile.absolutePath}" }
        val parsed = MiniJson.parse(goldenFile.readText()) as Map<String, Any?>
        val entries = (parsed["values"] as? Map<String, Any?>) ?: parsed
        val mismatches = ArrayList<GoldenMismatch>()
        val missingInRun = ArrayList<String>()
        val goldenKeys = entries.keys.filter { it != "version" }.toSet()
        for (key in goldenKeys.sorted()) {
            val entry = entries[key]
            val expected: Double
            val tol: Double
            if (entry is Map<*, *>) {
                expected = (entry["value"] as Number).toDouble()
                tol = (entry["tolerance"] as? Number)?.toDouble() ?: toleranceFor(key)
            } else {
                expected = (entry as Number).toDouble()
                tol = toleranceFor(key)
            }
            val actual = metrics[key]
            if (actual == null) {
                missingInRun.add(key)
            } else if (!withinTolerance(actual, expected, tol)) {
                mismatches.add(GoldenMismatch(key, expected, actual, tol))
            }
        }
        val missingInGolden = metrics.keys.filter { it !in goldenKeys }.sorted()
        return GoldenComparison(mismatches, missingInGolden, missingInRun)
    }

    fun build(): ValidationBuild {
        val metrics = LinkedHashMap<String, Double>()
        val checks = ArrayList<ValidationCheck>()
        val sections = LinkedHashMap<String, Any?>()

        validateColor(metrics, checks, sections)
        validateDensity(metrics, checks, sections)
        validateGrain(metrics, checks, sections)
        validateMtfPsf(metrics, checks, sections)
        validateParity(metrics, checks, sections)

        val failed = checks.filter { !it.pass }
        val report = linkedMapOf<String, Any?>(
            "version" to REPORT_VERSION,
            "suite" to "SilverLab scientific validation harness (roadmap strategy §11)",
            "pipeline_version" to "0.41.0",
            "golden_file" to "app/src/test/resources/validation/golden_v1.json",
            "physical_validation" to linkedMapOf(
                "colorchecker_capture" to "not_available",
                "note" to "No real ColorChecker/IT8/real film scans are used; colour scenes are synthetic reference values. Metrics are regression/sanity baselines, not physical certification."
            ),
            "summary" to linkedMapOf(
                "metrics" to metrics.size,
                "checks_total" to checks.size,
                "checks_passed" to checks.size - failed.size,
                "checks_failed" to failed.size
            ),
            "checks" to checks.map { linkedMapOf("id" to it.id, "pass" to it.pass, "detail" to it.detail) },
            "metrics" to LinkedHashMap<String, Any?>().apply { putAll(metrics) },
            "sections" to sections
        )
        val json = MiniJson.stringify(report) + "\n"

        val md = StringBuilder()
        md.appendLine("# SilverLab validation report (§11)")
        md.appendLine()
        md.appendLine("- Pipeline version: 0.41.0 (v0.41.0-beta)")
        md.appendLine("- Metrics: ${metrics.size}, checks: ${checks.size - failed.size}/${checks.size} passed")
        md.appendLine("- Synthetic control scenes only: real ColorChecker/IT8 captures are not available in CI; cross-backend GPU parity not run (requires device).")
        md.appendLine()
        md.appendLine("## Checks")
        md.appendLine()
        md.appendLine("| Check | Result | Detail |")
        md.appendLine("|---|---|---|")
        for (c in checks) md.appendLine("| ${c.id} | ${if (c.pass) "PASS" else "FAIL"} | ${c.detail.replace("|", "/")} |")
        md.appendLine()
        md.appendLine("## Key metrics")
        md.appendLine()
        md.appendLine("| Metric | Value |")
        md.appendLine("|---|---|")
        val highlights = metrics.keys.filter {
            it.startsWith("color.") && it.endsWith(".mean") && it.contains(".colorchecker24.") ||
                it.startsWith("density.") && (it.endsWith(".href_mae") || it.endsWith(".gamma")) ||
                it.startsWith("mtf.") && (it.endsWith(".mtf50") || it.endsWith(".mtf10")) ||
                it.startsWith("psf.") && (it.endsWith(".ee50_radius_px") || it.endsWith(".fwhm_x_px")) ||
                it.startsWith("grain.") && (it.endsWith(".rms.white_sigma0p02") || it.endsWith(".corr_len_px") || it.endsWith(".rmse_db")) ||
                it.startsWith("parity.")
        }
        for (key in highlights) md.appendLine("| $key | ${fmt(metrics.getValue(key))} |")
        md.appendLine()
        md.appendLine("Full metric list and per-stock breakdown: `validation-report.json` (build/reports/validation).")
        return ValidationBuild(metrics, checks, sections, json, md.toString())
    }
}
