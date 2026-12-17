package com.silverlab.film.storage

import com.silverlab.film.engine.*
import com.silverlab.film.validation.MiniJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Film and scanner references are canonical catalogue IDs, never paths or embedded profiles. */
data class CustomRecipe(val id: String, val name: String, val color: String, val settings: DevelopmentSettings)

class RecipeProblem(val kind: Kind) : IllegalArgumentException(kind.name) {
    enum class Kind { INVALID, VERSION, CATALOGUE, TOO_LARGE, DUPLICATE, FULL, NAME }
}

class RecipeCodec(private val knownOutputLuts: Set<String>) {
    companion object {
        const val MAX_BYTES = 16 * 1024
        const val MAX_NAME = 64
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val rgb = Regex("#[0-9A-Fa-f]{6}")
        fun validId(id: String) = uuid.matches(id)

        /** Shared metadata only. The physical cache file is uniquely named and never uses user input. */
        fun exportDisplayName(name: String): String {
            val stem = name.take(MAX_NAME).map { if (it.isLetterOrDigit() || it in " -_") it else '_' }
                .joinToString("").trim(' ', '-', '_').ifEmpty { "Recipe" }
            return "SilverLab-$stem.slrecipe"
        }
        fun name(raw: String): String = raw.trim().also {
            if (it.length !in 1..MAX_NAME || it.any(Char::isISOControl) || !Charsets.UTF_8.newEncoder().canEncode(it))
                throw RecipeProblem(RecipeProblem.Kind.NAME)
        }

        fun read(input: InputStream): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) throw IOException("Empty read")
                if (n > MAX_BYTES - out.size()) throw RecipeProblem(RecipeProblem.Kind.TOO_LARGE)
                out.write(buf, 0, n)
            }
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(out.toByteArray())).toString()
        }
    }

    private fun invalid(): Nothing = throw RecipeProblem(RecipeProblem.Kind.INVALID)
    private fun unknown(): Nothing = throw RecipeProblem(RecipeProblem.Kind.CATALOGUE)
    fun encode(r: CustomRecipe): String {
        val s = r.settings
        if (s.d76Minutes != null && s.referenceD76Minutes == null) invalid()
        val version = when {
            s.activeHp5Reciprocity -> 4
            s.referenceD76Minutes != null -> 3
            s.conservativeOptics || s.grainMode == GrainMode.RMS_48 -> 2
            else -> 1
        }
        return MiniJson.stringify(linkedMapOf(
            "type" to "SilverLab.recipe", "version" to version, "id" to r.id,
            "name" to name(r.name), "color" to r.color, "settings" to linkedMapOf(
                "stock" to s.stock.id, "scanner" to s.scanner.id, "exposureEv" to s.exposureEv,
                "chemicalPushStops" to s.chemicalPushStops, "grainScale" to s.grainScale,
                "halationScale" to s.halationScale, "printContrast" to s.printContrast, "chromaDenoise" to s.chromaDenoise,
                "viewAsNegative" to s.viewAsNegative, "scannerWb" to s.scannerWb, "filmFormat" to s.filmFormat.name,
                "outputLutId" to s.outputLutId, "grainMode" to s.grainMode.name, "ultraHdrEnabled" to s.ultraHdrEnabled,
                "vintageLensEnabled" to s.vintageLensEnabled, "ultraLabVulkan" to s.ultraLabVulkan,
                "watermarkEnabled" to s.watermarkEnabled, "inspectD65" to s.inspectD65,
                "dateStampEnabled" to s.dateStampEnabled, "spectral81" to s.spectral81
             ).apply {
                if (version >= 2) put("conservativeOptics",s.conservativeOptics)
                if (version == 3) put("d76Minutes",s.referenceD76Minutes)
                if (version == 4) put("hp5Reciprocity",true)
            }
        )) + "\n"
    }

    fun decode(text: String): CustomRecipe {
        if (text.length > MAX_BYTES || text.toByteArray().size > MAX_BYTES) throw RecipeProblem(RecipeProblem.Kind.TOO_LARGE)
        val root = MiniJson.parse(text, maxDepth = 3) as? Map<*, *> ?: invalid()
        if (root["type"] != "SilverLab.recipe") invalid()
        val version = root["version"]
        if (version != 1.0 && version != 2.0 && version != 3.0 && version != 4.0) throw RecipeProblem(RecipeProblem.Kind.VERSION)
        val id = (root["id"] as? String)?.takeIf(::validId) ?: invalid()
        val name = name(root["name"] as? String ?: invalid())
        val color = (root["color"] as? String)?.takeIf(rgb::matches)?.uppercase(java.util.Locale.ROOT) ?: invalid()
        val s = root["settings"] as? Map<*, *> ?: invalid()
        fun string(k: String) = s[k] as? String ?: invalid()
        fun flag(k: String) = s[k] as? Boolean ?: invalid()
        fun number(k: String, min: Double, max: Double): Float {
            val value = s[k] as? Double ?: invalid()
            if (!value.isFinite() || value.toFloat() !in min.toFloat()..max.toFloat()) invalid()
            return value.toFloat()
        }
        if (version == 1.0 && ("conservativeOptics" in s || string("grainMode") == GrainMode.RMS_48.name)) invalid()
        if ("outputLutId" !in s) invalid()
        val lut = s["outputLutId"]?.let { it as? String ?: invalid() }
        if (lut != null && lut !in knownOutputLuts) unknown()
        val stock = FilmStocks.ALL.find { it.id == string("stock") } ?: unknown()
        val hp5Reciprocity = if (version == 4.0) {
            if (stock.profileId != com.silverlab.film.raw.Hp5Reciprocity.PROFILE_ID || !flag("hp5Reciprocity")) invalid()
            true
        } else {
            if ("hp5Reciprocity" in s) invalid()
            false
        }
        val d76Minutes = if (version == 3.0) {
            if (stock.profileId != "tmax100") invalid()
            val value = s["d76Minutes"] as? Double ?: invalid()
            if (!value.isFinite() || value !in 6.0..10.0) invalid()
            value.toFloat()
        } else {
            if ("d76Minutes" in s) invalid()
            null
        }
        return CustomRecipe(id, name, color, DevelopmentSettings(
            stock = stock,
            scanner = ScannerProfiles.ALL.find { it.id == string("scanner") } ?: unknown(),
            exposureEv = number("exposureEv", -2.5, 2.5), chemicalPushStops = number("chemicalPushStops", -1.5, 3.0),
            grainScale = number("grainScale", 0.0, 2.0), halationScale = number("halationScale", 0.0, 2.0),
            printContrast = number("printContrast", 0.65f.toDouble(), 1.45f.toDouble()), chromaDenoise = number("chromaDenoise", 0.0, 1.0),
            viewAsNegative = flag("viewAsNegative"), scannerWb = number("scannerWb", 0.0, 1.0),
            filmFormat = FilmFormat.entries.find { it.name == string("filmFormat") } ?: unknown(), outputLutId = lut,
            grainMode = GrainMode.entries.find { it.name == string("grainMode") } ?: unknown(), ultraHdrEnabled = flag("ultraHdrEnabled"),
            vintageLensEnabled = flag("vintageLensEnabled"), ultraLabVulkan = flag("ultraLabVulkan"),
            watermarkEnabled = flag("watermarkEnabled"), inspectD65 = flag("inspectD65"),
            dateStampEnabled = flag("dateStampEnabled"), spectral81 = flag("spectral81"),
            conservativeOptics = if (version != 1.0) flag("conservativeOptics") else false,
            d76Minutes = d76Minutes,
            hp5Reciprocity = hp5Reciprocity
        ))
    }
}

/** App-private, one atomically replaced file per UUID. An unreadable record is never overwritten by import. */
class CustomRecipeStore(private val dir: File, val codec: RecipeCodec) {
    // Two Activity instances may open the same directory; serialize check + replace across them.
    private companion object { val guard = Any() }
    data class Inventory(val recipes: List<CustomRecipe>, val unavailable: Int)
    private fun record(id: String): File {
        require(RecipeCodec.validId(id))
        return File(dir, "$id.slrecipe")
    }
    private fun files(): List<File> {
        if (!dir.exists()) return emptyList()
        return dir.listFiles()?.filter { it.extension == "slrecipe" } ?: throw IOException("Cannot list recipe store")
    }
    private fun read(f: File): CustomRecipe = codec.decode(f.inputStream().use(RecipeCodec::read)).also {
        require(f.nameWithoutExtension == it.id)
    }
    fun inventory(): Inventory = synchronized(guard) {
        val files = files()
        val records = files.mapNotNull { try { read(it) } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null } }
        Inventory(records.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { r: CustomRecipe -> r.name }.thenBy { it.id }), files.size - records.size)
    }
    private fun write(r: CustomRecipe): CustomRecipe {
        val data = codec.encode(r)
        val checked = codec.decode(data)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create recipe store")
        val tmp = File.createTempFile("pending-", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { it.write(data.toByteArray(Charsets.UTF_8)); it.fd.sync() }
            Files.move(tmp.toPath(), record(r.id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
        return checked
    }
    private fun insert(r: CustomRecipe): CustomRecipe {
        val f = record(r.id)
        if (f.exists()) {
            if (codec.encode(read(f)) == codec.encode(r)) return r
            throw RecipeProblem(RecipeProblem.Kind.DUPLICATE)
        }
        if (files().size >= 128) throw RecipeProblem(RecipeProblem.Kind.FULL)
        return write(r)
    }
    fun create(name: String, color: String, settings: DevelopmentSettings) = synchronized(guard) {
        insert(CustomRecipe(UUID.randomUUID().toString(), RecipeCodec.name(name), color, settings))
    }
    fun import(input: InputStream): CustomRecipe {
        val recipe = codec.decode(RecipeCodec.read(input)) // do not hold the lock while reading an external provider
        return synchronized(guard) { insert(recipe) }
    }
    fun rename(id: String, name: String, color: String): CustomRecipe = synchronized(guard) {
        write(read(record(id)).copy(name = RecipeCodec.name(name), color = color))
    }
    fun delete(id: String) = synchronized(guard) { Files.delete(record(id).toPath()) }
}
