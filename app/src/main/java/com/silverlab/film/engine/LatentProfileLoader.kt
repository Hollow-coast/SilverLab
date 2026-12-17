package com.silverlab.film.engine

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

enum class GrainMode(val label: String) {
    PHYSICAL("PHYSICAL"),
    TABLE("TABLE"),
    SCAN_16("SCAN 16"),
    RMS_48("RMS 48 µm")
}

/**
 * Spektrafilm-derived multi-EV latent spectral film profile (CC BY-SA 4.0) from
 * relaxer12/latent-spectral-tables.
 *
 * - [exposureTables]: 7 x 33^3 sRGB-in / sRGB-out LUTs for stops [-4, -3, -2, -1, 0, +1, +2].
 * - [grainTables]: optional 9^3 x 7 x 3x3 Float32 matrix table mapping per-layer dye noise -> output RGB delta.
 */
data class LatentFilmProfile(
    val id: String,
    val exposureTables: List<Lut3D>,
    val silver: FloatArray?,
    val couplers: FloatArray?,
    val scatter: FloatArray?,
    val grainUm: Float?,
    val grainN: Int?,
    val grainTables: FloatArray?,
    val source: String,
    val licence: String,
    val exposureStops: FloatArray = DEFAULT_STOPS,
    val grainGridSize: Int = 9
) {
    val hasGrainTable: Boolean
        get() = grainTables != null && grainTables.size == grainGridSize * grainGridSize * grainGridSize * exposureTables.size * 9

    /** Selects the nearest stop LUT (0..6) for a given EV shift in [-4, +2]. */
    fun tableIndexForEv(ev: Float): Int {
        val clamped = ev.coerceIn(exposureStops.first(), exposureStops.last())
        var bestIdx = 0
        var bestDist = Float.MAX_VALUE
        for (i in exposureStops.indices) {
            val d = kotlin.math.abs(exposureStops[i] - clamped)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun bracket(ev: Float): Triple<Int,Int,Float> {
        val x = ev.coerceIn(exposureStops.first(), exposureStops.last())
        val at = exposureStops.binarySearch(x)
        if (at >= 0) return Triple(at, at, 0f)
        val hi = -at - 1
        val lo = hi - 1
        return Triple(lo, hi, (x - exposureStops[lo]) / (exposureStops[hi] - exposureStops[lo]))
    }

    // Vertex interpolation commutes with the linear weights of each tetrahedron.
    // Keep only the most recent blend for a live preview, never a cache per slider position.
    @Volatile private var lastBlend: Pair<Float, Lut3D>? = null

    fun lutAtEv(ev: Float): Lut3D {
        val (lo, hi, t) = bracket(ev)
        val a = exposureTables[lo]
        if (lo == hi) return a
        lastBlend?.let { if (it.first == ev) return it.second }
        val b = exposureTables[hi].data
        val result = a.copy(data = FloatArray(a.data.size) { i -> a.data[i] + t * (b[i] - a.data[i]) })
        lastBlend = ev to result
        return result
    }

    fun sampleAtEv(r: Float, g: Float, b: Float, ev: Float): FloatArray {
        if (exposureTables.isEmpty()) return floatArrayOf(r, g, b)
        val (lo, hi, t) = bracket(ev)
        val a = exposureTables[lo].sample(r, g, b)
        if (lo == hi) return a
        val c = exposureTables[hi].sample(r, g, b)
        return FloatArray(3) { a[it] + t * (c[it] - a[it]) }
    }

    /**
     * Samples the 3x3 dye-noise -> output RGB modulation matrix from the 9^3 x 7 grain table
     * at sRGB coordinate (r, g, b) and exposure stop [ev]. Returns identity-scaled null if absent.
     */
    fun sampleGrainMatrix(r: Float, g: Float, b: Float, ev: Float): FloatArray? {
        val gt = grainTables ?: return null
        if (!hasGrainTable) return null
        val n = grainGridSize
        val (lo, hi, t) = bracket(ev)
        val ir = (r.coerceIn(0f, 1f) * (n - 1)).toInt().coerceIn(0, n - 1)
        val ig = (g.coerceIn(0f, 1f) * (n - 1)).toInt().coerceIn(0, n - 1)
        val ib = (b.coerceIn(0f, 1f) * (n - 1)).toInt().coerceIn(0, n - 1)
        val cellIdx = (lo * n * n * n) + ((ir * n + ig) * n + ib)
        val base = cellIdx * 9
        if (base + 9 > gt.size) return null
        val next = base + (hi - lo) * n * n * n * 9
        return FloatArray(9) { k -> gt[base + k] + t * (gt[next + k] - gt[base + k]) }
    }

    companion object {
        val DEFAULT_STOPS = floatArrayOf(-4f, -3f, -2f, -1f, 0f, 1f, 2f)
    }
}

/** Decoder for SilverLab's compact SLLT0001 latent profile binary written by tools/latent_tables_import.py. */
object LatentProfileLoader {
    private const val MAGIC = "SLLT0001"
    private const val HEADER_BYTES = 8 + 24 + 28 // magic(8) + 6 uint32(24) + 7 float32 stops(28) = 60 bytes

    fun decodeSllt(
        id: String,
        bytes: ByteArray,
        metaJson: String? = null
    ): LatentFilmProfile {
        require(bytes.size >= HEADER_BYTES) { "SLLT0001 buffer too short: ${bytes.size}" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magicBytes = ByteArray(8)
        buf.get(magicBytes)
        require(String(magicBytes, Charsets.US_ASCII) == MAGIC) { "Invalid SLLT0001 magic" }

        val version = buf.int
        require(version == 1) { "Unsupported SLLT version $version" }
        val lutSize = buf.int
        val stopCount = buf.int
        val flags = buf.int
        val grainGrid = buf.int
        buf.int // reserved
        require(lutSize in 2..65 && stopCount in 1..7) { "Invalid SLLT dims: N=$lutSize stops=$stopCount" }

        val stops = FloatArray(7) { buf.float }.copyOf(stopCount)
        require(stops.all { it.isFinite() } && (1 until stops.size).all { stops[it] > stops[it - 1] })
        val redFastest = (flags and Lut3DLoader.FLAG_RED_FASTEST) != 0

        val perStopFloats = lutSize * lutSize * lutSize * 3
        val tables = ArrayList<Lut3D>(stopCount)
        for (s in 0 until stopCount) {
            val arr = FloatArray(perStopFloats)
            for (i in arr.indices) {
                arr[i] = (buf.short.toInt() and 0xFFFF) / 65535f
            }
            tables.add(
                Lut3D(
                    size = lutSize,
                    data = arr,
                    inputColorSpace = "sRGB",
                    outputColorSpace = "sRGB",
                    redFastest = redFastest,
                    sourceId = "latent_spectral_tables",
                    licence = "CC BY-SA 4.0"
                )
            )
        }

        val grainFloats = if (grainGrid > 0) {
            val gCount = grainGrid * grainGrid * grainGrid * stopCount * 9
            require(buf.remaining() >= gCount * 4) {
                "SLLT grain table truncated: ${buf.remaining()} < ${gCount * 4}"
            }
            FloatArray(gCount) { buf.float }
        } else null

        var grainUm: Float? = null
        var grainN: Int? = null
        var source = "Derived from spektrafilm by Andrea Volpato via relaxer12/latent-spectral-tables"
        var licence = "CC BY-SA 4.0"
        if (!metaJson.isNullOrBlank()) {
            Regex("\"grainUm\"\\s*:\\s*([0-9.eE+-]+)").find(metaJson)?.groupValues?.get(1)?.toFloatOrNull()?.let { grainUm = it }
            Regex("\"grainN\"\\s*:\\s*(\\d+)").find(metaJson)?.groupValues?.get(1)?.toIntOrNull()?.let { grainN = it }
            Regex("\"source\"\\s*:\\s*\"([^\"]+)\"").find(metaJson)?.groupValues?.get(1)?.let { source = it }
            Regex("\"license\"\\s*:\\s*\"([^\"]+)\"").find(metaJson)?.groupValues?.get(1)?.let { licence = it }
        }

        return LatentFilmProfile(
            id = id,
            exposureTables = tables,
            silver = null,
            couplers = null,
            scatter = null,
            grainUm = grainUm,
            grainN = grainN,
            grainTables = grainFloats,
            source = source,
            licence = licence,
            exposureStops = stops,
            grainGridSize = if (grainGrid > 0) grainGrid else 9
        )
    }
}

/**
 * Asset-backed repository for latent spectral profiles (assets/latentprofiles/).
 * Maps SilverLab stock IDs -> latent profile IDs where available.
 */
object LatentProfileRepository {
    private const val DIR = "latentprofiles"
    private const val MANIFEST = "manifest.json"

    val STOCK_TO_LATENT_ID = mapOf(
        "kodak_portra_400" to "portrait400",
        "kodak_portra_160" to "portrait160",
        "kodak_gold_200" to "golden200",
        "kodak_ektachrome_e100" to "ectochrome100",
        "kodak_vision3_500t" to "cinema800t",
        "cinestill_800t" to "cinema800t"
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var dirOverride: File? = null
    @Volatile private var loaded = false

    private val availableIds = mutableSetOf<String>()
    private val cache = ConcurrentHashMap<String, LatentFilmProfile>()

    fun init(context: Context) {
        appContext = context.applicationContext
        ensureLoaded()
    }

    @Synchronized
    fun initFromDirectory(dir: File) {
        dirOverride = dir
        loaded = false
        availableIds.clear()
        cache.clear()
        ensureLoaded()
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        val text = readBytes(MANIFEST)?.toString(Charsets.UTF_8) ?: run {
            loaded = true
            return
        }
        val profilesStart = text.indexOf("\"profiles\"")
        val section = if (profilesStart >= 0) text.substring(profilesStart) else text
        val idRe = Regex("\"id\"\\s*:\\s*\"([a-z0-9_]+)\"")
        for (m in idRe.findAll(section)) {
            val id = m.groupValues[1]
            if (id.isNotBlank()) availableIds.add(id)
        }
        loaded = true
    }

    fun availableProfileIds(): Set<String> {
        if (!loaded) ensureLoaded()
        return availableIds.toSet()
    }

    fun profileForStock(stock: FilmStock): LatentFilmProfile? {
        val latentId = STOCK_TO_LATENT_ID[stock.id] ?: return null
        return profileForId(latentId)
    }

    fun profileForId(id: String?): LatentFilmProfile? {
        if (id.isNullOrBlank()) return null
        if (!loaded) ensureLoaded()
        cache[id]?.let { return it }
        if (id !in availableIds) return null
        val bin = readBytes("film_profile_latent_$id.bin") ?: return null
        val json = readBytes("film_profile_latent_$id.json")?.toString(Charsets.UTF_8)
        return try {
            LatentProfileLoader.decodeSllt(id, bin, json).also { cache[id] = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun readBytes(name: String): ByteArray? {
        val dir = dirOverride
        if (dir != null) {
            val f = File(dir, name)
            return if (f.isFile) f.readBytes() else null
        }
        val ctx = appContext ?: return null
        return try {
            ctx.assets.open("$DIR/$name").use { it.readBytes() }
        } catch (_: Exception) {
            null
        }
    }

    internal fun resetForTests() {
        availableIds.clear()
        cache.clear()
        appContext = null
        dirOverride = null
        loaded = false
    }
}


/** Missing tables and light-table output retain physical grain. */
fun DevelopmentSettings.tableGrain(): FloatArray? {
    if (viewAsNegative || grainMode != GrainMode.TABLE || grainScale <= 0.02f) return null
    val profile = if (outputLutId?.startsWith("latent:") == true)
        LatentProfileRepository.profileForId(outputLutId.removePrefix("latent:"))
    else LatentProfileRepository.profileForStock(stock)
    return profile?.sampleGrainMatrix(0.5f, 0.5f, 0.5f, exposureEv)
}
