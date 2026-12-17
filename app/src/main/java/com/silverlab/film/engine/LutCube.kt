package com.silverlab.film.engine

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * 3D colour LUT decoded from SilverLab's compact "SLL1" v1 container.
 *
 * The LUT data is derived from spektrafilm by Andrea Volpato (CC BY-SA 4.0), converted offline by
 * tools/sflut_probe.py from Pocket Spektra SFL2 files. SilverLab's decoder/evaluator is an
 * independent implementation; no spektrafilm source code is included.
 *
 * Layout: x fastest, then y, then z (`index = (ix + n*iy + n^2*iz)`), matching a GL_TEXTURE_3D
 * upload where texture coordinate (u, v, w) maps to (x, y, z).
 */
data class LutCube(
    val n: Int,
    val mode: Int,
    val inLo: FloatArray,
    val inHi: FloatArray,
    val outLo: FloatArray,
    val outHi: FloatArray,
    val shA: Float = 0f,
    val shB: Float = 0f,
    /** Decoded RGB values as RGBA float pairs (alpha = 1), ready for RGBA16F upload. */
    val rgba: FloatArray
) {
    /** Per-channel input normalisation: raw LUT input -> [0, 1] cube coordinate. */
    fun normalized(x: Float, channel: Int): Float {
        if (mode == 1) {
            val lo = inLo[channel]
            val hi = inHi[channel]
            return ((x - lo) / maxOf(hi - lo, 1e-6f)).coerceIn(0f, 1f)
        }
        // mode 0 (log shaper) — kept for completeness; no mode-0 LUT is bundled in v3.4.
        if (shA <= 0f) return 0f
        val maxShaped = Math.pow(2.0, (shA - shB).toDouble()) - Math.pow(2.0, (-shB).toDouble())
        val clamped = x.coerceIn(0f, maxShaped.toFloat())
        val v = (kotlin.math.log2(clamped.toDouble() + Math.pow(2.0, (-shB).toDouble())) + shB) / shA
        return v.toFloat().coerceIn(0f, 1f)
    }

    /** Trilinear evaluation matching GL_LINEAR 3D texture filtering with clamp-to-edge. */
    fun sample(x: Float, y: Float, z: Float): FloatArray {
        val u = normalized(x, 0)
        val v = normalized(y, 1)
        val w = normalized(z, 2)
        return sampleNormalized(u, v, w)
    }

    /**
     * SLL1 3D cubes store Blue on the fastest axis (u) and Red on the slowest axis (w)
     * (`index = iB + n*iG + n^2*iR`), while [inLo]/[inHi] are ordered (R, G, B).
     * Use this helper for physical RGB lookups so R/G/B axes map to the correct cube dimensions.
     */
    fun sampleRgb(r: Float, g: Float, b: Float): FloatArray {
        val u = normalized(b, 2)
        val v = normalized(g, 1)
        val w = normalized(r, 0)
        return sampleNormalized(u, v, w)
    }

    private fun sampleNormalized(u: Float, v: Float, w: Float): FloatArray {
        val fx = u * (n - 1)
        val fy = v * (n - 1)
        val fz = w * (n - 1)
        val x0 = fx.toInt().coerceIn(0, n - 1)
        val y0 = fy.toInt().coerceIn(0, n - 1)
        val z0 = fz.toInt().coerceIn(0, n - 1)
        val x1 = (x0 + 1).coerceAtMost(n - 1)
        val y1 = (y0 + 1).coerceAtMost(n - 1)
        val z1 = (z0 + 1).coerceAtMost(n - 1)
        val tx = fx - x0
        val ty = fy - y0
        val tz = fz - z0
        val out = FloatArray(3)
        for (c in 0..2) {
            fun at(ix: Int, iy: Int, iz: Int): Float =
                rgba[((ix + n * iy + n * n * iz) * 4) + c]
            val c00 = at(x0, y0, z0) + (at(x1, y0, z0) - at(x0, y0, z0)) * tx
            val c10 = at(x0, y1, z0) + (at(x1, y1, z0) - at(x0, y1, z0)) * tx
            val c01 = at(x0, y0, z1) + (at(x1, y0, z1) - at(x0, y0, z1)) * tx
            val c11 = at(x0, y1, z1) + (at(x1, y1, z1) - at(x0, y1, z1)) * tx
            val c0 = c00 + (c10 - c00) * ty
            val c1 = c01 + (c11 - c01) * ty
            out[c] = c0 + (c1 - c0) * tz
        }
        return out
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LutCube) return false
        return n == other.n && mode == other.mode && rgba.contentEquals(other.rgba)
    }

    override fun hashCode(): Int {
        var result = n
        result = 31 * result + mode
        result = 31 * result + rgba.contentHashCode()
        return result
    }
}

/** Virtual darkroom enlarger calibration (CMY printer lights + paper black-floor compensation). */
data class EnlargerCalibration(
    val densityScale: FloatArray,
    val printerBias: FloatArray,
    val paperFloor: FloatArray
)

/** A stock-matched paper stage: C1 (density above base -> paper log exposure) + C2 (log exposure -> linear paper RGB). */
data class PaperLutPair(
    val stockId: String,
    val c1: LutCube,
    val c2: LutCube
) {
    @Volatile
    private var cachedProfileKey: String? = null
    @Volatile
    private var cachedCalibration: EnlargerCalibration? = null

    /**
     * Computes exact virtual-enlarger CMY printer-light offsets so that neutral 18% scene grey
     * (H = 0.18) maps through C1(physical_density_above_base) + printerBias -> C2(...) to
     * exact neutral 18% linear print reflectance, and subtracts 78% of paper base flare [c2.outLo].
     */
    fun computeEnlargerCalibration(profile: FilmProfileData?): EnlargerCalibration {
        val key = profile?.id ?: "__analytic__"
        val hit = cachedCalibration
        if (hit != null && cachedProfileKey == key) return hit

        val densityScale = FloatArray(3) { c ->
            if (profile != null) {
                val curve = profile.curveForChannel(c)
                val whiteNorm = profile.whiteNormalizedDensity()[c].coerceAtLeast(1e-4f)
                (whiteNorm * (curve.densityMax - curve.densityMin)).coerceIn(0.4f, c1.inHi[c])
            } else {
                (c1.inHi[c] * 0.55f).coerceAtLeast(0.5f)
            }
        }

        val midAboveBase = FloatArray(3) { c ->
            if (profile != null) {
                val curve = profile.curveForChannel(c)
                (curve.densityAt(0f) - curve.densityMin).coerceIn(0f, c1.inHi[c])
            } else {
                densityScale[c] * 0.58f
            }
        }
        val rawLogE = c1.sampleRgb(midAboveBase[0], midAboveBase[1], midAboveBase[2])

        val paperFloor = FloatArray(3) { c -> (c2.outLo[c] * 0.78f).coerceIn(0f, 0.08f) }
        val targetPrint = FloatArray(3) { c -> 0.18f * (1f - paperFloor[c]) + paperFloor[c] }

        // Coordinate bisection on C2 (monotonically decreasing with paper log exposure)
        val targetLogE = FloatArray(3) { 0f }
        repeat(5) {
            for (c in 0..2) {
                var lo = c2.inLo[c]
                var hi = c2.inHi[c]
                repeat(24) {
                    val mid = 0.5f * (lo + hi)
                    val p = targetLogE.copyOf()
                    p[c] = mid
                    val v = c2.sampleRgb(p[0], p[1], p[2])[c]
                    if (v > targetPrint[c]) lo = mid else hi = mid
                }
                targetLogE[c] = 0.5f * (lo + hi)
            }
        }

        val printerBias = FloatArray(3) { c -> targetLogE[c] - rawLogE[c] }
        val cal = EnlargerCalibration(densityScale, printerBias, paperFloor)
        cachedProfileKey = key
        cachedCalibration = cal
        return cal
    }
}

/** Decoder for the little-endian "SLL1" v1 LUT container written by tools/sflut_probe.py. */
object LutCubeCodec {
    private const val MAGIC = "SLL1"
    private const val VERSION = 1
    const val HEADER_BYTES = 72

    fun decodeSll1(bytes: ByteArray): LutCube {
        require(bytes.size >= HEADER_BYTES) { "SLL1 file too short" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = ByteArray(4)
        buf.get(magic)
        require(String(magic, Charsets.US_ASCII) == MAGIC) { "Bad SLL1 magic" }
        val version = buf.int
        require(version == VERSION) { "Unsupported SLL1 version $version" }
        val mode = buf.int
        require(mode == 0 || mode == 1) { "Unsupported LUT input mode $mode" }
        val n = buf.int
        require(n in 2..128) { "Unsupported LUT cube size $n" }
        val inLo = FloatArray(3) { buf.float }
        val inHi = FloatArray(3) { buf.float }
        val outLo = FloatArray(3) { buf.float }
        val outHi = FloatArray(3) { buf.float }
        val shA = buf.float
        val shB = buf.float
        val count = n * n * n
        val expected = HEADER_BYTES + count * 3 * 2
        require(bytes.size == expected) { "SLL1 size mismatch: ${bytes.size} != $expected (N=$n)" }

        // The payload keeps SFL2's raw u16 values: out = outLo + raw / 65535 * (outHi - outLo).
        val rgba = FloatArray(count * 4)
        val spanR = outHi[0] - outLo[0]
        val spanG = outHi[1] - outLo[1]
        val spanB = outHi[2] - outLo[2]
        for (i in 0 until count) {
            val base = i * 4
            val rawR = (buf.short.toInt() and 0xFFFF) / 65535f
            val rawG = (buf.short.toInt() and 0xFFFF) / 65535f
            val rawB = (buf.short.toInt() and 0xFFFF) / 65535f
            rgba[base] = outLo[0] + rawR * spanR
            rgba[base + 1] = outLo[1] + rawG * spanG
            rgba[base + 2] = outLo[2] + rawB * spanB
            rgba[base + 3] = 1f
        }
        return LutCube(n, mode, inLo, inHi, outLo, outHi, shA, shB, rgba)
    }
}

/**
 * Asset-backed paper LUT store (assets/paperluts/ (SLL1) + manifest.json).
 * Raw bytes are read at init and decoded lazily per cube; if no Android context has been
 * initialised or an asset is missing, [pairFor] returns null so the renderer falls back to the
 * analytic scanner/paper stage of the selected profile.
 */
object PaperLutRepository {
    private const val DIR = "paperluts"
    val KNOWN_ASSETS = listOf(
        "kodak_endura_premier_c1.sllut", "kodak_endura_premier_c2.sllut",
        "kodak_2383_c1.sllut", "kodak_2383_c2.sllut",
        "kodak_portra_endura_c1.sllut", "kodak_portra_endura_c2.sllut",
        "fujifilm_crystal_archive_typeii_c1.sllut", "fujifilm_crystal_archive_typeii_c2.sllut",
        "kodak_supra_endura_c1.sllut", "kodak_supra_endura_c2.sllut",
        "kodak_ultra_endura_c1.sllut", "kodak_ultra_endura_c2.sllut"
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var dirOverride: File? = null
    @Volatile private var loaded = false
    private val rawBytes = ConcurrentHashMap<String, ByteArray>()
    private val cubes = ConcurrentHashMap<String, LutCube>()

    fun init(context: Context) {
        appContext = context.applicationContext
        ensureLoaded()
    }

    /** Test/desktop hook: load the same assets from a plain directory (no Android Context). */
    @Synchronized
    fun initFromDirectory(dir: File) {
        dirOverride = dir
        loaded = false
        rawBytes.clear()
        cubes.clear()
        ensureLoaded()
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        val dir = dirOverride
        if (dir != null) {
            for (asset in KNOWN_ASSETS) {
                val f = File(dir, asset)
                if (f.isFile) {
                    try {
                        rawBytes[asset] = f.readBytes()
                    } catch (_: Exception) {
                    }
                }
            }
            loaded = true
            return
        }
        val ctx = appContext ?: return
        for (asset in KNOWN_ASSETS) {
            try {
                rawBytes[asset] = ctx.assets.open("$DIR/$asset").use { it.readBytes() }
            } catch (_: Exception) {
            }
        }
        loaded = true
    }

    fun cube(asset: String?): LutCube? {
        if (asset.isNullOrBlank()) return null
        if (!loaded) ensureLoaded()
        cubes[asset]?.let { return it }
        val bytes = rawBytes[asset] ?: return null
        return try {
            LutCubeCodec.decodeSll1(bytes).also { cubes[asset] = it }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns the decoded paper LUT pair only when the selected scanner profile is a LUT profile
     * bound to the selected stock (e.g. Portra 400 + Kodak Endura Premier LUT). Any mismatch or
     * missing asset returns null -> analytic fallback.
     */
    fun pairFor(stock: FilmStock, scanner: ScannerProfile): PaperLutPair? {
        if (!scanner.lutCapable) return null
        if (scanner.lutStockId != stock.id) return null
        if (stock.isMonochrome) return null
        val c1 = cube(scanner.c1Asset) ?: return null
        val c2 = cube(scanner.c2Asset) ?: return null
        return PaperLutPair(stock.id, c1, c2)
    }

    /**
     * v0.40.0: SLL1 B-fastest axis order fixed (`sampleRgb` / `.bgr` in GLSL) and virtual enlarger
     * CMY printer-light calibration (`computeEnlargerCalibration`) balances 18% grey and black floor
     * for Kodak Endura Premier, Kodak Portra Endura, and Kodak 2383 print stock.
     */
    const val RUNTIME_PAPER_LUT_CALIBRATED = true

    /** Pair used by the renderer: null while the sampled paper stage is uncalibrated. */
    fun renderPairFor(stock: FilmStock, scanner: ScannerProfile): PaperLutPair? =
        if (RUNTIME_PAPER_LUT_CALIBRATED) pairFor(stock, scanner) else null

    /** UI label reflecting the stage that actually renders. */
    fun stageLabel(stock: FilmStock, scanner: ScannerProfile): String =
        if (renderPairFor(stock, scanner) != null) "OUTPUT: LUT" else "OUTPUT: ANALYTIC"

    internal fun resetForTests() {
        rawBytes.clear()
        cubes.clear()
        appContext = null
        dirOverride = null
        loaded = false
    }
}
