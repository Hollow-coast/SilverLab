package com.silverlab.film.validation

import java.lang.StrictMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Roadmap strategy §11: synthetic control scenes and charts for the validation harness.
 *
 * Physical test photographs (ColorChecker / IT8 / real film scans) are not available in CI yet, so
 * every scene here is generated deterministically from published or explicitly synthetic colour
 * values. These are regression and sanity baselines — they cannot certify realism.
 */
data class ColorPatch(val name: String, val srgb: FloatArray) {
    /** Linear-light sRGB values (0..1) for the film pipeline input. */
    fun linearRgb(): FloatArray = FloatArray(3) { ColorMetrics.srgbToLinear(srgb[it].toDouble()).toFloat() }
}

data class ColorScene(val id: String, val title: String, val patches: List<ColorPatch>, val synthetic: Boolean = true)

data class SpatialScene(
    val id: String,
    val title: String,
    val width: Int,
    val height: Int,
    /** Row-major linear sRGB, 3 floats per pixel. */
    val linearRgb: FloatArray
) {
    operator fun get(x: Int, y: Int): FloatArray {
        val base = (y * width + x) * 3
        return floatArrayOf(linearRgb[base], linearRgb[base + 1], linearRgb[base + 2])
    }
}

object ControlScenes {

    private fun patch(name: String, r: Int, g: Int, b: Int) =
        ColorPatch(name, floatArrayOf(r / 255f, g / 255f, b / 255f))

    private fun patch(name: String, r: Float, g: Float, b: Float) =
        ColorPatch(name, floatArrayOf(r, g, b))

    /**
     * X-Rite ColorChecker Classic 24-patch sRGB reference values (BabelColor average, D65).
     * Used as synthetic chart values; no physical chart photograph is involved.
     */
    val colorChecker24: List<ColorPatch> = listOf(
        patch("dark_skin", 115, 82, 68),
        patch("light_skin", 194, 150, 130),
        patch("blue_sky", 98, 122, 157),
        patch("foliage", 87, 108, 67),
        patch("blue_flower", 133, 128, 177),
        patch("bluish_green", 103, 189, 170),
        patch("orange", 214, 126, 44),
        patch("purplish_blue", 80, 91, 166),
        patch("moderate_red", 193, 90, 99),
        patch("purple", 94, 60, 108),
        patch("yellow_green", 157, 188, 64),
        patch("orange_yellow", 224, 163, 46),
        patch("blue", 56, 61, 150),
        patch("green", 70, 148, 73),
        patch("red", 175, 54, 60),
        patch("yellow", 231, 199, 31),
        patch("magenta", 187, 86, 149),
        patch("cyan", 8, 133, 161),
        patch("white_9_5", 243, 243, 242),
        patch("neutral_8", 200, 200, 200),
        patch("neutral_6_5", 160, 160, 160),
        patch("neutral_5", 122, 122, 121),
        patch("neutral_3_5", 85, 85, 85),
        patch("black_2", 52, 52, 52)
    )

    /** HSV (h in degrees, s/v in 0..1) -> sRGB 0..1, used only to synthesise deterministic patches. */
    private fun hsv(h: Double, s: Double, v: Double): FloatArray {
        val hh = ((h % 360.0) + 360.0) % 360.0 / 60.0
        val c = v * s
        val x = c * (1.0 - abs(hh % 2.0 - 1.0))
        val m = v - c
        val (r, g, b) = when (floor(hh).toInt()) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        return floatArrayOf((r + m).toFloat(), (g + m).toFloat(), (b + m).toFloat())
    }

    /**
     * Deterministic 48-patch colour grid (12 hues × 4 saturation/value levels). A stand-in for an
     * IT8-style target until real IT8 captures can be made.
     */
    fun it8Like(): List<ColorPatch> {
        val sat = doubleArrayOf(0.90, 0.65, 0.45, 0.22)
        val value = doubleArrayOf(0.92, 0.75, 0.55, 0.35)
        val out = ArrayList<ColorPatch>(48)
        for (hi in 0 until 12) {
            for (li in 0 until 4) {
                val rgb = hsv(hi * 30.0, sat[li], value[li])
                out += ColorPatch("h${hi * 30}_v$li", rgb)
            }
        }
        return out
    }

    fun skinTones(): List<ColorPatch> = listOf(
        patch("skin_light", 0.90f, 0.72f, 0.60f),
        patch("skin_medium", 0.80f, 0.58f, 0.45f),
        patch("skin_tan", 0.65f, 0.45f, 0.34f),
        patch("skin_deep", 0.45f, 0.30f, 0.22f),
        patch("skin_pale", 0.92f, 0.78f, 0.68f),
        patch("skin_olive", 0.72f, 0.52f, 0.42f)
    )

    fun foliage(): List<ColorPatch> = listOf(
        patch("leaf_dark", 0.25f, 0.38f, 0.12f),
        patch("leaf_fresh", 0.35f, 0.48f, 0.16f),
        patch("leaf_deep", 0.15f, 0.28f, 0.10f),
        patch("grass_sun", 0.55f, 0.60f, 0.20f),
        patch("grass_dry", 0.75f, 0.65f, 0.18f),
        patch("pine_shadow", 0.10f, 0.20f, 0.12f)
    )

    fun neonSigns(): List<ColorPatch> = listOf(
        patch("neon_pink", 1.0f, 0.05f, 0.35f),
        patch("neon_cyan", 0.05f, 0.95f, 0.90f),
        patch("neon_orange", 1.0f, 0.50f, 0.0f),
        patch("neon_violet", 0.35f, 0.10f, 1.0f),
        patch("neon_green", 0.10f, 1.0f, 0.25f),
        patch("neon_yellow", 1.0f, 0.92f, 0.10f)
    )

    fun mixedLighting(): List<ColorPatch> = listOf(
        patch("tungsten_wall", 0.85f, 0.70f, 0.50f),
        patch("daylight_window", 0.55f, 0.60f, 0.72f),
        patch("led_warm", 0.75f, 0.62f, 0.48f),
        patch("fluorescent_cool", 0.35f, 0.42f, 0.50f),
        patch("cafe_table", 0.90f, 0.78f, 0.60f),
        patch("shadow_cool", 0.28f, 0.32f, 0.40f)
    )

    fun nightScene(): List<ColorPatch> = listOf(
        patch("night_black", 0.010f, 0.012f, 0.025f),
        patch("night_shadow", 0.030f, 0.030f, 0.050f),
        patch("night_mid", 0.060f, 0.050f, 0.080f),
        patch("night_sky", 0.120f, 0.100f, 0.140f),
        patch("lamp_warm", 0.250f, 0.150f, 0.100f),
        patch("window_glow", 0.020f, 0.040f, 0.070f)
    )

    /** Neutral grey fields around 18 % for exposure offsets −4..+4 EV. */
    fun neutralGrayFields(): List<ColorPatch> =
        (-4..4).map { ev ->
            val v = (0.18 * 2.0.pow(ev)).coerceIn(0.0, 1.0).toFloat()
            patch("grey_${ev}ev", v, v, v)
        }

    /** Neutral step wedge from [evMin] to [evMax] stops in [step] increments (linear scene values). */
    fun stepWedge(evMin: Float = -6f, evMax: Float = 6f, step: Float = 0.5f): List<ColorPatch> {
        val out = ArrayList<ColorPatch>()
        var ev = evMin
        while (ev <= evMax + 1e-4f) {
            val v = (0.18 * 2.0.pow(ev.toDouble())).toFloat()
            out += patch("ev_${"%.2f".format(java.util.Locale.US, ev)}", v, v, v)
            ev += step
        }
        return out
    }

    /** All colour-scene control sets used for ΔE2000 / colour regression. */
    fun colorScenes(): List<ColorScene> = listOf(
        ColorScene("colorchecker24", "ColorChecker Classic 24 (synthetic reference values)", colorChecker24),
        ColorScene("it8_like", "Synthetic 48-patch colour grid (IT8 stand-in)", it8Like()),
        ColorScene("skin_tones", "Skin tones (synthetic patches)", skinTones()),
        ColorScene("foliage", "Foliage (synthetic patches)", foliage()),
        ColorScene("neon_signs", "Neon signs (synthetic patches)", neonSigns()),
        ColorScene("mixed_lighting", "Mixed lighting (synthetic patches)", mixedLighting()),
        ColorScene("night_scene", "Night scene (synthetic patches)", nightScene())
    )

    // ------------------------------------------------------------------ spatial scenes

    private fun smoothstep01(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    private fun spatial(id: String, title: String, w: Int, h: Int, gen: (Int, Int) -> FloatArray): SpatialScene {
        val data = FloatArray(w * h * 3)
        for (y in 0 until h) for (x in 0 until w) {
            val rgb = gen(x, y)
            val base = (y * w + x) * 3
            data[base] = rgb[0]
            data[base + 1] = rgb[1]
            data[base + 2] = rgb[2]
        }
        return SpatialScene(id, title, w, h, data)
    }

    /**
     * Slanted-edge target: linear luminance step from [low] to [high] on a line tilted by
     * [angleDeg] degrees, 4×4 supersampled. [transitionPx] is the softness of the scene edge in
     * pixels (3 px keeps the synthetic edge MTF50 below the 10 µm Nyquist limit).
     */
    fun slantedEdge(
        width: Int = 192,
        height: Int = 192,
        angleDeg: Double = 5.0,
        low: Float = 0.02f,
        high: Float = 0.90f,
        transitionPx: Double = 3.0
    ): SpatialScene {
        require(transitionPx > 0.0)
        val theta = angleDeg * PI / 180.0
        val cosT = cos(theta)
        val sinT = StrictMath.sin(theta)
        val cx = (width - 1) / 2.0
        val cy = (height - 1) / 2.0
        return spatial("slanted_edge", "Slanted edge ${"%.1f".format(java.util.Locale.US, angleDeg)}°", width, height) { x, y ->
            var acc = 0.0
            for (sy in 0 until 4) for (sx in 0 until 4) {
                val px = x + (sx + 0.5) / 4.0 - 0.5
                val py = y + (sy + 0.5) / 4.0 - 0.5
                val d = (px - cx) * cosT + (py - cy) * sinT
                acc += smoothstep01((d + 0.5 * transitionPx) / transitionPx)
            }
            val v = (low + (high - low) * (acc / 16.0)).toFloat()
            floatArrayOf(v, v, v)
        }
    }

    /**
     * White point source on black with a Gaussian profile of [sigmaPx] (linear RGB). Used to test
     * PSF/encircled-energy and halation-scatter metrics.
     */
    fun pointSource(size: Int = 65, sigmaPx: Double = 1.5, intensity: Float = 1.0f): SpatialScene {
        require(size > 0 && sigmaPx > 0.0)
        val c = (size - 1) / 2.0
        return spatial("point_source", "Point source σ=${"%.2f".format(java.util.Locale.US, sigmaPx)} px", size, size) { x, y ->
            val dx = x - c
            val dy = y - c
            val v = (intensity * StrictMath.exp(-(dx * dx + dy * dy) / (2.0 * sigmaPx * sigmaPx))).toFloat()
            floatArrayOf(v, v, v)
        }
    }

    /**
     * Resolution target: vertical bar groups of increasing spatial frequency (square waves with
     * 4 px plateaus down to 1 px bars) plus horizontal bars, linear 0.02..0.90.
     */
    fun resolutionTarget(size: Int = 192): SpatialScene {
        val periods = intArrayOf(32, 16, 8, 4, 2)
        return spatial("resolution_target", "Resolution target (bar groups)", size, size) { x, y ->
            val band = (y * periods.size / size).coerceIn(0, periods.size - 1)
            val period = periods[band]
            val half = (period / 2).coerceAtLeast(1)
            // Left half: vertical bars of the band's period; right half: horizontal bars.
            val on = if (x < size / 2) ((x / half) % 2 == 0) else ((y / half) % 2 == 0)
            val v = if (on) 0.90f else 0.04f
            floatArrayOf(v, v, v)
        }
    }

    /**
     * Microtexture patch: mid-grey (0.18) linear luminance with deterministic additive noise
     * (variance scaled by [sigmaLinear]) for texture / grain regression checks.
     */
    fun microtextureNoise(size: Int = 128, seed: Long = 0x51_4C_4D_54L, sigmaLinear: Double = 0.03): SpatialScene {
        val rng = SplitMix64(seed)
        return spatial("microtexture_noise", "Microtexture noise (synthetic)", size, size) { _, _ ->
            val v = (0.18 + sigmaLinear * DensityPatch.gaussian(rng)).coerceIn(0.0, 1.0).toFloat()
            floatArrayOf(v, v, v)
        }
    }

    /** All spatial scenes for the report (each deterministic). */
    fun spatialScenes(): List<SpatialScene> = listOf(
        slantedEdge(),
        pointSource(),
        resolutionTarget(),
        microtextureNoise()
    )

    /** Deterministic world-space distance helper for tests (kept internal to the scene toolkit). */
    internal fun distance(x: Double, y: Double, cx: Double, cy: Double): Double = hypot(x - cx, y - cy)
}
