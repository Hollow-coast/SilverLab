package com.silverlab.film.engine

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Decoder for the compact little-endian "SLFP" v1 binary produced by
 * tools/fotufilm_to_silverlab.py (Fotufilm profile data, CC BY-SA 4.0).
 * Pure JVM so unit tests can validate layout, sample count and endianness without Android.
 */
object FilmProfileCodec {
    private const val MAGIC = "SLFP"
    private const val VERSION = 1
    private const val FLAG_MONOCHROME = 1
    private const val FLAG_REVERSAL = 2
    private const val MIN_DENSITY_BANDS = 81

    fun decode(bytes: ByteArray): FilmProfileData {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 20) { "SLFP profile too short" }
        val magic = ByteArray(4)
        buf.get(magic)
        require(String(magic, Charsets.US_ASCII) == MAGIC) { "Bad SLFP magic" }
        val version = buf.int
        if (version == 2) return PhysicalProfileCodec.decode(bytes)
        require(version == VERSION) { "Unsupported SLFP version $version" }
        val flags = buf.int
        require(flags in 0..3)
        val curveCount = buf.int
        val sampleCount = buf.int
        require(curveCount in 1..3) { "Unsupported curve count $curveCount" }
        require(sampleCount in 2..SampledCurve.MAX_SAMPLES) { "Unsupported sample count $sampleCount" }
        val curveFloatCount = curveCount * sampleCount * 2
        require(buf.remaining() >= curveFloatCount * 4 + 12 + 36 + 12 + 12 + MIN_DENSITY_BANDS * 4 + 8 + 4) {
            "SLFP payload truncated"
        }
        val curves = ArrayList<SampledCurve>(curveCount)
        repeat(curveCount) {
            val xs = FloatArray(sampleCount)
            val ys = FloatArray(sampleCount)
            for (i in 0 until sampleCount) xs[i] = buf.float
            for (i in 0 until sampleCount) ys[i] = buf.float
            curves += SampledCurve.fromSamples(xs, ys)
        }
        val grainSizeRaw = buf.float
        val grainStrengthRaw = buf.float
        val paperMidDensityRaw = buf.float
        val sensitivity = FloatArray(9) { buf.float }
        val dyeDensity = FloatArray(3) { buf.float }
        val halation = FloatArray(3) { buf.float }
        val minimumDensity = FloatArray(MIN_DENSITY_BANDS) { buf.float }
        val gpRows = buf.int
        val gpCols = buf.int
        require(gpRows in 0..16 && gpCols in 0..64) { "Invalid grain profile dimensions" }
        val gpCount = gpRows * gpCols
        require(buf.remaining() >= gpCount * 4 + 4) { "SLFP grain profile truncated" }
        val grainProfile = if (gpCount > 0) FloatArray(gpCount) { buf.float } else null
        val paperParamCount = buf.int
        require(paperParamCount in 0..64) { "Invalid paper param count" }
        require(buf.remaining() >= paperParamCount * 4) { "SLFP paper params truncated" }
        val paperParams = if (paperParamCount > 0) FloatArray(paperParamCount) { buf.float } else null
        require(!buf.hasRemaining())
        require(listOf(grainSizeRaw,grainStrengthRaw,paperMidDensityRaw).all { it.isFinite() })
        require(listOfNotNull(sensitivity,dyeDensity,halation,minimumDensity,grainProfile,paperParams)
            .all { a -> a.all { it.isFinite() } })
        return FilmProfileData(
            id = "unknown",
            curves = curves,
            sensitivity = sensitivity.takeIf { it.any { v -> v != 0f } },
            dyeDensity = dyeDensity.takeIf { it.any { v -> v != 0f } },
            minimumDensity = minimumDensity.takeIf { it.any { v -> v != 0f } },
            grainSizeMm = grainSizeRaw.takeIf { it > 0f },
            grainProfile = grainProfile,
            halation = halation.takeIf { it.any { v -> v != 0f } },
            paperCurve = null,
            source = "Fotufilm (https://fotufilm.com) — SLFP v1",
            licence = "CC BY-SA 4.0",
            isMonochrome = (flags and FLAG_MONOCHROME) != 0,
            isReversal = (flags and FLAG_REVERSAL) != 0,
            grainStrength = grainStrengthRaw.takeIf { it > 0f },
            paperMidDensity = paperMidDensityRaw.takeIf { it > 0f },
            paperParams = paperParams
        )
    }

    /** Decodes and assigns the profile id (the id is not stored inside the binary payload). */
    fun decode(id: String, bytes: ByteArray): FilmProfileData {
        val p = decode(bytes)
        if (p.physical != null) {
            require(p.id == id) { "SLFP2 stock mismatch" }
            return p
        }
        return if (id == "portra160")
            p.copy(id=id,source="Kodak E-4051 (1-25), Status M",licence="See Kodak E-4051")
        else p.copy(id=id)
    }

    /** Total encoded size for a profile with [curveCount] curves of [sampleCount] points. */
    fun expectedLength(curveCount: Int, sampleCount: Int, grainProfileCount: Int = 18, paperParams: Int = 6): Int =
        20 + curveCount * sampleCount * 2 * 4 + 12 + 36 + 12 + 12 + MIN_DENSITY_BANDS * 4 +
            8 + grainProfileCount * 4 + 4 + paperParams * 4
}

/**
 * Asset-backed profile store. Profiles load once from assets/filmprofiles/<id>.slfp.
 * When no Android context has been initialised (e.g. pure-JVM unit tests) or an asset is missing,
 * [profileFor] returns null so the renderer falls back to the analytic H&D model.
 */
object FilmProfileRepository {
    private const val DIR = "filmprofiles"
    val KNOWN_IDS = FilmStocks.ALL.mapNotNull { it.profileId }.distinct()

    @Volatile private var appContext: Context? = null
    @Volatile private var loaded = false
    private val profiles = ConcurrentHashMap<String, FilmProfileData>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    fun init(context: Context) {
        appContext = context.applicationContext
        ensureLoaded()
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        val ctx = appContext ?: return
        for (id in KNOWN_IDS) {
            val p = loadBest(id) { path -> ctx.assets.open(path).use { it.readBytes() } }
            if (p != null) profiles[id] = p else missing += id
        }
        loaded = true
    }

    internal fun loadBest(id: String, read: (String) -> ByteArray): FilmProfileData? {
        for (name in listOf("$DIR/v2/$id.slfp2","$DIR/$id.slfp")) {
            try {
                val p = FilmProfileCodec.decode(id,read(name))
                require((p.physical != null) == name.endsWith(".slfp2"))
                return p
            } catch (_: Exception) {
                // Older installs and invalid containers fall back to v1, then analytic.
            }
        }
        return null
    }

    /** Returns the decoded profile for [id], or null when unavailable (fallback to analytic). */
    fun profileForId(id: String?): FilmProfileData? {
        if (id.isNullOrBlank()) return null
        if (!loaded) ensureLoaded()
        return profiles[id]
    }

    /**
     * Profile for a stock. Returns null when the stock has no [FilmStock.profileId], the repository
     * has no Android context / loaded asset, or decoding failed -> analytic fallback.
     */
    fun profileFor(stock: FilmStock): FilmProfileData? = profileForId(stock.profileId)

    fun statusLabel(stock: FilmStock): String =
        if (profileFor(stock) != null) "SAMPLED" else "ANALYTIC"

    /** Test hook: clears loaded state without touching assets (used by unit tests only). */
    internal fun resetForTests() {
        profiles.clear()
        missing.clear()
        loaded = false
    }
}
