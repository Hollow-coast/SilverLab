package com.silverlab.film.validation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Runs the §11 validation harness once, writes build/reports/validation/{validation-report.json,.md}
 * for CI artifacts and compares deterministic metrics with app/src/test/resources/validation/golden_v1.json.
 *
 * Regenerate the golden after an intentional numeric change:
 *   UPDATE_VALIDATION_GOLDEN=1 ./gradlew testDebugUnitTest --tests "*ValidationHarnessTest*"
 */
class ValidationHarnessTest {

    companion object {
        private val reportDir: File by lazy {
            File("build/reports/validation").apply { mkdirs() }
        }
        private val goldenFile = File("src/test/resources/validation/golden_v1.json")

        private val build: ValidationBuild by lazy {
            val b = ValidationHarness.build()
            File(reportDir, "validation-report.json").writeText(b.reportJson)
            File(reportDir, "validation-report.md").writeText(b.markdown)
            val update = System.getenv("UPDATE_VALIDATION_GOLDEN") == "1"
            if (update) {
                goldenFile.parentFile?.mkdirs()
                val doc = linkedMapOf(
                    "version" to 1,
                    "note" to "Deterministic metrics from app/src/test/java/com/silverlab/film/validation/ValidationHarness.kt on synthetic control scenes. Update only after reviewing validation-report.md.",
                    "values" to ValidationHarness.goldenEntries(b.metrics)
                )
                goldenFile.writeText(MiniJson.stringify(doc) + "\n")
            }
            b
        }
    }

    @Test
    fun whiteFramesConsumeDisjointConsecutiveWindows() {
        val frames = ValidationHarness.whiteNoiseFrames(7, 5, 4, 17L, 0.02)
        val reference = SplitMix64(17L)
        frames.forEach { frame ->
            frame.values.forEach { value -> assertEquals(0.02 * DensityPatch.gaussian(reference), value, 0.0) }
        }
    }

    @Test
    fun allHarnessChecksPass() {
        val b = build
        val failed = b.checks.filter { !it.pass }
        assertTrue(
            "Failed validation checks:\n" + failed.joinToString("\n") { " - ${it.id}: ${it.detail}" },
            failed.isEmpty()
        )
        assertTrue("expected a meaningful number of checks, got ${b.checks.size}", b.checks.size >= 40)
        assertTrue("expected a meaningful number of metrics, got ${b.metrics.size}", b.metrics.size >= 180)
        assertTrue(b.metrics.keys.containsAll(listOf(
            "color.portra400.colorchecker24.mean",
            "color.velvia50.skin_tones.max",
            "density.portra400.G.href_mae",
            "density.portra400.G.dmin",
            "density.portra400.G.dmax",
            "density.portra400.G.gamma",
            "grain.rms.white_sigma0p02",
            "grain.nps.white.level",
            "grain.acf.correlated.corr_len_px",
            "grain.nps.correlated.rmse",
            "mtf.analytic.mtf50",
            "mtf.analytic.mtf10",
            "mtf.table.portra400.R.mtf50", // only R crosses 50% inside this measured frequency band
            "psf.gaussian.ee50_radius_px",
            "psf.halation.fwhm_x_px",
            "parity.self.pass"
        )))
        for ((key, value) in b.metrics) assertTrue("non-finite metric $key=$value", value.isFinite())
    }

    @Test
    fun reportArtifactsAreWrittenWithRequiredSections() {
        val b = build
        val jsonFile = File(reportDir, "validation-report.json")
        val mdFile = File(reportDir, "validation-report.md")
        assertTrue(jsonFile.isFile && jsonFile.length() > 1000)
        assertTrue(mdFile.isFile && mdFile.length() > 500)
        @Suppress("UNCHECKED_CAST")
        val parsed = MiniJson.parse(jsonFile.readText()) as Map<String, Any?>
        assertEquals(1.0, (parsed["version"] as Number).toDouble(), 0.0)
        val summary = parsed["summary"] as Map<*, *>
        assertEquals((summary["checks_failed"] as Number).toInt(), 0)
        val physical = parsed["physical_validation"] as Map<*, *>
        assertEquals("not_available", physical["colorchecker_capture"])
        val sections = parsed["sections"] as Map<*, *>
        assertTrue(sections.containsKey("color"))
        assertTrue(sections.containsKey("density"))
        assertTrue(sections.containsKey("grain"))
        assertTrue(sections.containsKey("mtf_psf"))
        val parity = sections["gpu_parity"] as Map<*, *>
        assertEquals("not_run_requires_device", parity["status"])
        val md = mdFile.readText()
        assertTrue(md.contains("SilverLab validation report"))
        assertTrue(md.contains("Synthetic control scenes only"))
    }

    @Test
    fun goldenMetricsMatchWithinTolerance() {
        val b = build
        assertTrue("Golden file missing: ${goldenFile.absolutePath}", goldenFile.isFile)
        val comparison = ValidationHarness.compareGolden(b.metrics, goldenFile)
        val details = buildString {
            if (comparison.mismatches.isNotEmpty()) {
                appendLine("Mismatches (${comparison.mismatches.size}):")
                for (m in comparison.mismatches.take(30)) {
                    appendLine("  ${m.key}: expected=${m.expected} actual=${m.actual} tol=${m.tolerance}")
                }
            }
            if (comparison.missingInRun.isNotEmpty()) appendLine("Missing in run: ${comparison.missingInRun}")
            if (comparison.missingInGolden.isNotEmpty()) appendLine("New metrics not in golden: ${comparison.missingInGolden}")
        }
        assertTrue(
            "Validation golden mismatch. Review build/reports/validation/validation-report.json; " +
                "if the change is intentional, regenerate with UPDATE_VALIDATION_GOLDEN=1.\n$details",
            comparison.passed
        )
        assertFalse(comparison.mismatches.isNotEmpty())
    }

    @Test
    fun goldenFileContainsSyntheticBaselinesOnly() {
        build // ensures the golden is written first when UPDATE_VALIDATION_GOLDEN=1
        assertTrue(goldenFile.isFile)
        @Suppress("UNCHECKED_CAST")
        val parsed = MiniJson.parse(goldenFile.readText()) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val values = parsed["values"] as Map<String, Any?>
        // Every golden entry has a numeric value and a non-negative tolerance (stored explicitly).
        for ((key, raw) in values) {
            val entry = raw as Map<*, *>
            val value = (entry["value"] as Number).toDouble()
            val tol = (entry["tolerance"] as Number).toDouble()
            assertTrue("non-finite golden $key", value.isFinite())
            assertTrue("negative tolerance for $key", tol >= 0.0)
        }
        assertTrue(values.contains("color.portra400.colorchecker24.mean"))
        assertTrue(values.contains("density.portra400.G.href_mae"))
        assertTrue(values.contains("grain.nps.white.level"))
        assertTrue(values.contains("psf.halation.kernel_sum"))
        assertTrue(values.contains("parity.self.pass"))
    }
}
