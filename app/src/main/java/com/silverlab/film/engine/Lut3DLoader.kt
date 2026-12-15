package com.silverlab.film.engine

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * 3D Color LUT with exact 6-tetrahedron tetrahedral interpolation.
 *
 * Internal [data] layout: always RGB float triplets normalized to RED-FASTEST order
 * (`index = (ir + size * ig + size * size * ib) * 3`), matching OpenGL ES 3.0 `GL_TEXTURE_3D`
 * upload where `(u, v, w) = (r, g, b)`.
 *
 * Notice: sRGB-domain LUTs (e.g. from Jan Lohse's Spectral Film LUT [MIT] or spektrafilm-derived
 * tables [CC BY-SA 4.0]) MUST be applied strictly AFTER display encoding (sRGB in / sRGB out),
 * never to scene-linear RAW data.
 */
data class Lut3D(
    val size: Int,
    val data: FloatArray,
    val inputColorSpace: String,
    val outputColorSpace: String,
    val redFastest: Boolean,
    val sourceId: String,
    val licence: String
) {
    val isLinearInput: Boolean
        get() = inputColorSpace.contains("linear", ignoreCase = true)

    private fun vertexOffset(ir: Int, ig: Int, ib: Int): Int =
        if (redFastest) {
            (ir + size * (ig + size * ib)) * 3
        } else {
            (ib + size * (ig + size * ir)) * 3
        }

    /**
     * Exact tetrahedral interpolation in unit cube [0, 1]^3.
     * Subdivides each lattice cell into 6 tetrahedra sharing the main diagonal (0,0,0)-(1,1,1),
     * preserving neutral grey axis linearity and avoiding trilinear cross-channel artifacts.
     */
    fun sample(r: Float, g: Float, b: Float): FloatArray {
        val n1 = (size - 1).toFloat()
        val rx = r.coerceIn(0f, 1f) * n1
        val gy = g.coerceIn(0f, 1f) * n1
        val bz = b.coerceIn(0f, 1f) * n1

        val r0 = rx.toInt().coerceIn(0, size - 1)
        val g0 = gy.toInt().coerceIn(0, size - 1)
        val b0 = bz.toInt().coerceIn(0, size - 1)
        val r1 = (r0 + 1).coerceAtMost(size - 1)
        val g1 = (g0 + 1).coerceAtMost(size - 1)
        val b1 = (b0 + 1).coerceAtMost(size - 1)

        val fx = rx - r0
        val fy = gy - g0
        val fz = bz - b0

        val c000 = vertexOffset(r0, g0, b0)
        val c111 = vertexOffset(r1, g1, b1)

        val vA: Int
        val vB: Int
        val w0: Float
        val wA: Float
        val wB: Float
        val w1: Float

        if (fx >= fy) {
            if (fy >= fz) {
                // fx >= fy >= fz: (0,0,0) -> (1,0,0) -> (1,1,0) -> (1,1,1)
                vA = vertexOffset(r1, g0, b0)
                vB = vertexOffset(r1, g1, b0)
                w0 = 1f - fx; wA = fx - fy; wB = fy - fz; w1 = fz
            } else if (fx >= fz) {
                // fx >= fz > fy: (0,0,0) -> (1,0,0) -> (1,0,1) -> (1,1,1)
                vA = vertexOffset(r1, g0, b0)
                vB = vertexOffset(r1, g0, b1)
                w0 = 1f - fx; wA = fx - fz; wB = fz - fy; w1 = fy
            } else {
                // fz > fx >= fy: (0,0,0) -> (0,0,1) -> (1,0,1) -> (1,1,1)
                vA = vertexOffset(r0, g0, b1)
                vB = vertexOffset(r1, g0, b1)
                w0 = 1f - fz; wA = fz - fx; wB = fx - fy; w1 = fy
            }
        } else {
            if (fz > fy) {
                // fz > fy > fx: (0,0,0) -> (0,0,1) -> (0,1,1) -> (1,1,1)
                vA = vertexOffset(r0, g0, b1)
                vB = vertexOffset(r0, g1, b1)
                w0 = 1f - fz; wA = fz - fy; wB = fy - fx; w1 = fx
            } else if (fz > fx) {
                // fy >= fz > fx: (0,0,0) -> (0,1,0) -> (0,1,1) -> (1,1,1)
                vA = vertexOffset(r0, g1, b0)
                vB = vertexOffset(r0, g1, b1)
                w0 = 1f - fy; wA = fy - fz; wB = fz - fx; w1 = fx
            } else {
                // fy > fx >= fz: (0,0,0) -> (0,1,0) -> (1,1,0) -> (1,1,1)
                vA = vertexOffset(r0, g1, b0)
                vB = vertexOffset(r1, g1, b0)
                w0 = 1f - fy; wA = fy - fx; wB = fx - fz; w1 = fz
            }
        }

        val out = FloatArray(3)
        for (c in 0..2) {
            out[c] = w0 * data[c000 + c] + wA * data[vA + c] + wB * data[vB + c] + w1 * data[c111 + c]
        }
        return out
    }

    /** Packs RGB data into RGBA float array in RED-FASTEST order for OpenGL ES 3.0 GL_TEXTURE_3D. */
    fun toRgbaRedFastest(): FloatArray {
        val count = size * size * size
        val rgba = FloatArray(count * 4)
        var dst = 0
        for (ib in 0 until size) {
            for (ig in 0 until size) {
                for (ir in 0 until size) {
                    val src = vertexOffset(ir, ig, ib)
                    rgba[dst] = data[src]
                    rgba[dst + 1] = data[src + 1]
                    rgba[dst + 2] = data[src + 2]
                    rgba[dst + 3] = 1f
                    dst += 4
                }
            }
        }
        return rgba
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Lut3D) return false
        return size == other.size &&
            redFastest == other.redFastest &&
            inputColorSpace == other.inputColorSpace &&
            outputColorSpace == other.outputColorSpace &&
            sourceId == other.sourceId &&
            licence == other.licence &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = size
        result = 31 * result + data.contentHashCode()
        result = 31 * result + sourceId.hashCode()
        return result
    }
}

/**
 * Decoders for:
 *  - SilverLab SL_LUT3D binary container (written by tools/cube_to_silverlab_lut.py & tools/opensourceluts_import.py)
 *  - OpenSourceLuts LUT1 binary container (magic "LUT1" + uint32 LE size + RGB uint16 LE, red-fastest)
 *  - Adobe .cube 3D LUT text format (33^3 / 65^3, red-fastest)
 */
object Lut3DLoader {
    private const val MAGIC_SL = "SL_LUT3D"
    private const val MAGIC_LUT1 = "LUT1"
    const val FLAG_RED_FASTEST = 1 shl 0
    const val FLAG_UINT16 = 1 shl 1
    const val FLAG_LINEAR_IN = 1 shl 2

    fun decodeSlLut3d(
        bytes: ByteArray,
        sourceId: String = "sl_lut3d",
        licence: String = "MIT"
    ): Lut3D {
        require(bytes.size >= 24) { "SL_LUT3D buffer too short: ${bytes.size}" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magicBytes = ByteArray(8)
        buf.get(magicBytes)
        require(String(magicBytes, Charsets.US_ASCII) == MAGIC_SL) { "Invalid SL_LUT3D magic" }

        val version = buf.int
        require(version == 1) { "Unsupported SL_LUT3D version $version" }
        val size = buf.int
        require(size in 2..129) { "Invalid LUT size $size" }
        val flags = buf.int
        val redFastest = (flags and FLAG_RED_FASTEST) != 0
        val isUint16 = (flags and FLAG_UINT16) != 0

        val inLen = buf.short.toInt() and 0xFFFF
        val inBytes = ByteArray(inLen)
        buf.get(inBytes)
        val inputCs = String(inBytes, Charsets.UTF_8)

        val outLen = buf.short.toInt() and 0xFFFF
        val outBytes = ByteArray(outLen)
        buf.get(outBytes)
        val outputCs = String(outBytes, Charsets.UTF_8)

        val count = size * size * size
        val floats = FloatArray(count * 3)
        if (isUint16) {
            require(buf.remaining() == count * 3 * 2) {
                "SL_LUT3D uint16 payload size mismatch: ${buf.remaining()} != ${count * 6}"
            }
            for (i in floats.indices) {
                floats[i] = (buf.short.toInt() and 0xFFFF) / 65535f
            }
        } else {
            require(buf.remaining() == count * 3 * 4) {
                "SL_LUT3D float32 payload size mismatch: ${buf.remaining()} != ${count * 12}"
            }
            for (i in floats.indices) {
                floats[i] = buf.float
            }
        }

        return Lut3D(
            size = size,
            data = floats,
            inputColorSpace = inputCs,
            outputColorSpace = outputCs,
            redFastest = redFastest,
            sourceId = sourceId,
            licence = licence
        )
    }

    /** Decodes Hugging Face Norton0924/OpenSourceLuts LUT1 binary (red-fastest, uint16 LE, sRGB in/out). */
    fun decodeLut1(
        bytes: ByteArray,
        sourceId: String = "opensourceluts",
        licence: String = "MIT"
    ): Lut3D {
        require(bytes.size >= 8) { "LUT1 buffer too short" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magicBytes = ByteArray(4)
        buf.get(magicBytes)
        require(String(magicBytes, Charsets.US_ASCII) == MAGIC_LUT1) { "Invalid LUT1 magic" }
        val size = buf.int
        require(size in 2..129) { "Invalid LUT1 size $size" }
        val count = size * size * size
        require(buf.remaining() == count * 3 * 2) {
            "LUT1 payload size mismatch: ${buf.remaining()} != ${count * 6}"
        }
        val floats = FloatArray(count * 3)
        for (i in floats.indices) {
            floats[i] = (buf.short.toInt() and 0xFFFF) / 65535f
        }
        return Lut3D(
            size = size,
            data = floats,
            inputColorSpace = "sRGB",
            outputColorSpace = "sRGB",
            redFastest = true,
            sourceId = sourceId,
            licence = licence
        )
    }

    /** Parses Adobe .cube 3D LUT text (33^3 / 65^3, red-fastest). */
    fun parseCube(
        text: String,
        inputColorSpace: String = "sRGB",
        outputColorSpace: String = "sRGB",
        sourceId: String = "spectral_film_lut",
        licence: String = "MIT"
    ): Lut3D {
        var size = 0
        var idx = 0
        var floats: FloatArray? = null

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"))
            when (parts[0].uppercase()) {
                "TITLE", "DOMAIN_MIN", "DOMAIN_MAX", "LUT_1D_SIZE", "LUT_1D_INPUT_RANGE", "LUT_3D_INPUT_RANGE" -> continue
                "LUT_3D_SIZE" -> {
                    size = parts[1].toInt()
                    require(size in 2..129) { "Invalid LUT_3D_SIZE $size" }
                    floats = FloatArray(size * size * size * 3)
                }
                else -> {
                    if (parts.size >= 3) {
                        val r = parts[0].toFloatOrNull() ?: continue
                        val g = parts[1].toFloatOrNull() ?: continue
                        val b = parts[2].toFloatOrNull() ?: continue
                        val arr = floats ?: throw IllegalArgumentException("RGB data before LUT_3D_SIZE")
                        require(idx + 3 <= arr.size) { "Too many RGB entries for size $size" }
                        arr[idx++] = r
                        arr[idx++] = g
                        arr[idx++] = b
                    }
                }
            }
        }
        val finalArr = floats ?: throw IllegalArgumentException("Missing LUT_3D_SIZE in .cube")
        require(idx == finalArr.size) { "Expected ${finalArr.size / 3} entries, got ${idx / 3}" }
        return Lut3D(
            size = size,
            data = finalArr,
            inputColorSpace = inputColorSpace,
            outputColorSpace = outputColorSpace,
            redFastest = true,
            sourceId = sourceId,
            licence = licence
        )
    }

    /** Utility to transpose a red-slowest (blue-fastest) RGB FloatArray into red-fastest order. */
    fun transposeRedSlowestToRedFastest(src: FloatArray, size: Int): FloatArray {
        require(src.size == size * size * size * 3) { "Array size mismatch for transpose" }
        val dst = FloatArray(src.size)
        for (r in 0 until size) {
            for (g in 0 until size) {
                for (b in 0 until size) {
                    val sIdx = ((r * size + g) * size + b) * 3
                    val dIdx = ((b * size + g) * size + r) * 3
                    dst[dIdx] = src[sIdx]
                    dst[dIdx + 1] = src[sIdx + 1]
                    dst[dIdx + 2] = src[sIdx + 2]
                }
            }
        }
        return dst
    }
}

data class OutputLutEntry(
    val id: String,
    val file: String,
    val size: Int,
    val referenceFilm: String,
    val printPaper: String,
    val sourceId: String,
    val sourceName: String,
    val licence: String,
    val attribution: String,
    val inputColorSpace: String = "sRGB",
    val outputColorSpace: String = "sRGB"
) {
    val badgeLabel: String
        get() = when {
            licence.contains("MIT", ignoreCase = true) -> "MIT SPECTRAL"
            sourceId.contains("latent", ignoreCase = true) -> "LATENT TABLE"
            else -> "CC BY-SA SPECTRAL"
        }

    val shortSource: String
        get() = when {
            sourceName.contains("Lohse", ignoreCase = true) -> "Jan Lohse"
            sourceName.contains("spektrafilm", ignoreCase = true) || sourceName.contains("Volpato", ignoreCase = true) -> "spektrafilm"
            else -> sourceName
        }
}

/**
 * Asset-backed Output 3D LUT repository (assets/outputluts/manifest.json + *.sl3d).
 * Safe fallback: returns null / empty if uninitialized or asset is missing.
 */
object Lut3DRepository {
    private const val DIR = "outputluts"
    private const val MANIFEST = "manifest.json"

    @Volatile private var appContext: Context? = null
    @Volatile private var dirOverride: File? = null
    @Volatile private var loaded = false

    private val entriesList = mutableListOf<OutputLutEntry>()
    private val entryMap = ConcurrentHashMap<String, OutputLutEntry>()
    private val rawBytes = ConcurrentHashMap<String, ByteArray>()
    private val decoded = ConcurrentHashMap<String, Lut3D>()

    fun init(context: Context) {
        appContext = context.applicationContext
        ensureLoaded()
    }

    @Synchronized
    fun initFromDirectory(dir: File) {
        dirOverride = dir
        loaded = false
        entriesList.clear()
        entryMap.clear()
        rawBytes.clear()
        decoded.clear()
        ensureLoaded()
    }

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        val manifestText = readAssetText(MANIFEST) ?: run {
            loaded = true
            return
        }
        try {
            // Pure-Kotlin parser so both Android runtime and JVM unit tests work identically
            // (Android unit tests stub org.json.JSONObject with default nulls).
            val lutsStart = manifestText.indexOf("\"luts\"")
            val section = if (lutsStart >= 0) manifestText.substring(lutsStart) else manifestText
            val blockRe = Regex("""\{\s*"id"\s*:\s*"([^"]+)"[\s\S]*?"sanity"\s*:\s*\{[\s\S]*?\}\s*\}""")
            fun strField(block: String, key: String, fallback: String = ""): String =
                Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"").find(block)?.groupValues?.get(1) ?: fallback
            fun intField(block: String, key: String, fallback: Int): Int =
                Regex("\"$key\"\\s*:\\s*(\\d+)").find(block)?.groupValues?.get(1)?.toIntOrNull() ?: fallback

            for (m in blockRe.findAll(section)) {
                val b = m.value
                val id = m.groupValues[1]
                val file = strField(b, "file")
                if (id.isBlank() || file.isBlank()) continue
                val entry = OutputLutEntry(
                    id = id,
                    file = file,
                    size = intField(b, "size", 33),
                    referenceFilm = strField(b, "referenceFilm", id),
                    printPaper = strField(b, "printPaper", ""),
                    sourceId = strField(b, "sourceId", "spectral_film_lut"),
                    sourceName = strField(b, "sourceName", "Jan Lohse (Spectral Film LUT)"),
                    licence = strField(b, "license", "MIT"),
                    attribution = strField(b, "attribution", ""),
                    inputColorSpace = strField(b, "inputColorSpace", "sRGB"),
                    outputColorSpace = strField(b, "outputColorSpace", "sRGB")
                )
                entriesList.add(entry)
                entryMap[entry.id] = entry
            }
        } catch (_: Exception) {
        }
        loaded = true
    }

    fun availableEntries(): List<OutputLutEntry> {
        if (!loaded) ensureLoaded()
        return entriesList.toList()
    }

    fun entryForId(id: String?): OutputLutEntry? {
        if (id.isNullOrBlank()) return null
        if (!loaded) ensureLoaded()
        return entryMap[id]
    }

    fun lutForId(id: String?): Lut3D? {
        if (id.isNullOrBlank()) return null
        if (!loaded) ensureLoaded()
        decoded[id]?.let { return it }
        val entry = entryMap[id] ?: return null
        val bytes = rawBytes[entry.file] ?: readAssetBytes(entry.file)?.also { rawBytes[entry.file] = it } ?: return null
        return try {
            Lut3DLoader.decodeSlLut3d(bytes, sourceId = entry.sourceId, licence = entry.licence)
                .also { decoded[id] = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun readAssetText(name: String): String? = readAssetBytes(name)?.toString(Charsets.UTF_8)

    private fun readAssetBytes(name: String): ByteArray? {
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
        entriesList.clear()
        entryMap.clear()
        rawBytes.clear()
        decoded.clear()
        appContext = null
        dirOverride = null
        loaded = false
    }
}
