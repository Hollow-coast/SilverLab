package com.silverlab.film.storage

import com.silverlab.film.engine.*
import com.silverlab.film.validation.MiniJson
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class CustomRecipesTest {
    @get:Rule val folder = TemporaryFolder()
    private val id = "954dddde-1fe7-4817-b56a-8921b84b088d"
    private val codec = RecipeCodec(setOf("example", "latent:portra400"))
    private val settings = DevelopmentSettings(
        stock = FilmStocks.ALL.last(), scanner = ScannerProfiles.ALL.last(), exposureEv = -2.25f,
        chemicalPushStops = 2.75f, grainScale = 1.75f, halationScale = 1.25f, printContrast = 1.45f,
        chromaDenoise = 0.125f, viewAsNegative = true, scannerWb = 0.75f, filmFormat = FilmFormat.MEDIUM_67,
        outputLutId = "latent:portra400", grainMode = GrainMode.SCAN_16, ultraHdrEnabled = false,
        vintageLensEnabled = false, ultraLabVulkan = false, watermarkEnabled = true, inspectD65 = true,
        dateStampEnabled = true, spectral81 = true)
    private val data = CustomRecipe(id, "Тест \"01\"", "#ABCDEF", settings)
    private fun store() = CustomRecipeStore(File(folder.root, "recipes"), codec)
    private fun refused(block: () -> Unit) { try { block(); fail("unexpectedly accepted") } catch (_: IllegalArgumentException) {} }
    @Suppress("UNCHECKED_CAST")
    private fun modified(block: (MutableMap<String, Any?>, MutableMap<String, Any?>) -> Unit): String {
        val root = MiniJson.parse(codec.encode(data)) as MutableMap<String, Any?>
        block(root, root["settings"] as MutableMap<String, Any?>)
        return MiniJson.stringify(root)
    }
    @Test fun exportNameIsReadableAndNeverContainsDirectoryOrReservedDelimiters() {
        assertEquals("SilverLab-Мой Portra 400.slrecipe", RecipeCodec.exportDisplayName("Мой Portra 400"))
        assertEquals("SilverLab-Recipe.slrecipe", RecipeCodec.exportDisplayName("../\\:"))
        assertEquals("SilverLab-CON.slrecipe", RecipeCodec.exportDisplayName("CON"))
        assertFalse(RecipeCodec.exportDisplayName("../X:Y/Z").any { it in "/\\:" })
    }
    @Test fun everySettingIncludingExportFlagsRoundTrips() {
        assertEquals(data, codec.decode(codec.encode(data)))
        val defaults = data.copy(settings = DevelopmentSettings())
        assertEquals(defaults, codec.decode(codec.encode(defaults)))
        for (c in listOf(0.65f, 1.45f)) {
            val r = data.copy(settings = settings.copy(printContrast = c))
            assertEquals(r, codec.decode(codec.encode(r)))
        }
    }
    @Test fun measuredModeAndConservativeOpticsRoundTripWithoutMigratingOldRecipes() {
        for ((mode,optics) in listOf(GrainMode.RMS_48 to false,GrainMode.RMS_48 to true,GrainMode.SCAN_16 to true)) {
            val r=data.copy(settings=settings.copy(stock=FilmStocks.KODAK_TMAX_100,grainMode=mode,conservativeOptics=optics))
            val encoded=codec.encode(r)
            assertEquals(2,(MiniJson.parse(encoded) as Map<*,*>)["version"].let { (it as Number).toInt() })
            assertEquals(r,codec.decode(encoded))
        }
        refused { codec.decode(modified { _, s -> s["grainMode"]=GrainMode.RMS_48.name }) }
        val old=codec.encode(data)
        assertFalse(old.contains("conservativeOptics"))
        assertFalse(codec.decode(old).settings.conservativeOptics)
    }
    @Suppress("UNCHECKED_CAST")
    @Test fun d76IsVersionThreeAndConstrainedToTheCorrectStockAndRange() {
        for (minutes in listOf(6f,7.5f,8.75f,10f)) {
            val r = data.copy(settings=settings.copy(stock=FilmStocks.KODAK_TMAX_100,d76Minutes=minutes))
            val doc = codec.encode(r)
            assertEquals(3.0,(MiniJson.parse(doc) as Map<*,*>)["version"])
            assertEquals(r,codec.decode(doc))
            for (bad in listOf(5.99,10.01,"7.5","NaN",null)) {
                val json = MiniJson.parse(doc) as MutableMap<String, Any?>
                (json["settings"] as MutableMap<String, Any?>)["d76Minutes"] = bad
                val badDoc = MiniJson.stringify(json)
                refused { codec.decode(badDoc) }
            }
            refused { codec.decode(doc.replace("kodak_tmax_100","kodak_portra_400")) }
        }
        assertNull(codec.decode(codec.encode(data)).settings.referenceD76Minutes)
        assertNull(settings.copy(stock=FilmStocks.KODAK_TMAX_100,d76Minutes=Float.NaN).referenceD76Minutes)
        assertFalse(settings.copy(stock=FilmStocks.KODAK_PORTRA_400,viewAsNegative=false,d76Minutes=7.5f).displaysNegative)
    }
    @Test fun fileRoundTripSurvivesRestartEditAndRemoval() {
        val created = store().create("  Night Film  ", "#aabbcc", settings)
        val reopened = store().inventory().recipes.single()
        assertEquals(created, reopened); assertEquals("Night Film", reopened.name); assertEquals("#AABBCC", reopened.color)
        val renamed = store().rename(reopened.id, "Lab", "#998877")
        assertEquals(created.id, renamed.id); assertEquals(created.settings, renamed.settings)
        val bytes = codec.encode(renamed).toByteArray()
        val second = CustomRecipeStore(folder.newFolder("second"), codec)
        assertEquals(renamed, second.import(bytes.inputStream()))
        assertEquals(renamed, second.import(bytes.inputStream()))
        assertEquals(1, second.inventory().recipes.size)
        store().delete(renamed.id); assertTrue(store().inventory().recipes.isEmpty())
        assertEquals(renamed, second.inventory().recipes.single())
    }
    @Test fun rejectsUnknownAndMalformedDocumentsWithoutDamagingSavedRecord() {
        val s = store()
        s.import(codec.encode(data).byteInputStream())
        val bad = listOf("{", "{}", "{}X", "[]", modified { m, _ -> m["version"] = 2 },
            modified { m, _ -> m["id"] = "../invalid" }, modified { m, _ -> m["color"] = "cyan" },
            modified { m, _ -> m["name"] = " " }, modified { m, _ -> m["name"] = "x".repeat(65) },
            modified { _, m -> m["stock"] = "absent" }, modified { _, m -> m["scanner"] = "absent" },
            modified { _, m -> m["outputLutId"] = "unknown" }, modified { _, m -> m.remove("outputLutId") },
            modified { _, m -> m["viewAsNegative"] = 1 }, modified { _, m -> m.remove("dateStampEnabled") },
            modified { _, m -> m["filmFormat"] = "unknown" }, modified { _, m -> m["grainMode"] = "unknown" },
            modified { _, m -> m["exposureEv"] = 2.75 }, modified { _, m -> m["scannerWb"] = -0.5 },
            modified { _, m -> m["grainScale"] = "NaN" }, modified { _, m -> m["grainScale"] = 4.0 },
            modified { m, _ -> m["extra"] = listOf(listOf(listOf(listOf(0)))) },
            codec.encode(data).replace("\"version\": 1,", "\"version\": 1, \"version\": 1,"),
            codec.encode(data).replace("\"version\": 1,", "\"version\": 01,"))
        for (doc in bad) refused { s.import(doc.byteInputStream()) }
        refused { s.import(ByteArrayInputStream(ByteArray(RecipeCodec.MAX_BYTES + 1))) }
        try { s.import(byteArrayOf(0xc3.toByte(), 0x28).inputStream()); fail() }
        catch (_: java.nio.charset.CharacterCodingException) {}
        assertEquals(listOf(data), s.inventory().recipes)
    }
    @Test fun idCollisionAndCorruptRecordAreNeverReplaced() {
        val s = store(); val original = codec.encode(data); s.import(original.byteInputStream())
        refused { s.import(codec.encode(data.copy(name = "Other")).byteInputStream()) }
        assertEquals(listOf(data), s.inventory().recipes)
        val f = File(folder.root, "recipes/$id.slrecipe"); f.writeText("broken")
        refused { s.import(original.byteInputStream()) }
        val good = s.create("Second", "#556677", settings)
        assertEquals(1, s.inventory().unavailable); assertEquals(listOf(good), s.inventory().recipes)
        assertEquals("broken", f.readText())
    }
    @Test fun concurrentConflictsFromTwoActivityStoresKeepExactlyOneRecord() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf("Left", "Right").map { name ->
                val client = store()
                workers.submit<Boolean> {
                    gate.await()
                    try { client.import(codec.encode(data.copy(name = name)).byteInputStream()); true }
                    catch (e: RecipeProblem) { assertEquals(RecipeProblem.Kind.DUPLICATE, e.kind); false }
                }
            }
            gate.countDown()
            assertEquals(1, attempts.count { it.get(10, java.util.concurrent.TimeUnit.SECONDS) })
            assertEquals(1, store().inventory().recipes.size)
        } finally { workers.shutdownNow() }
    }
    @Test fun storeFailureLeavesOtherRecordsUntouchedAndPresetIdsAreSeparate() {
        val s = store(); val r = s.create("One", "#FFFFFF", settings)
        refused { s.rename(r.id, " ", "#FFFFFF") }
        refused { s.rename(r.id, "Bad color", "red") }
        assertEquals(r, s.inventory().recipes.single())
        assertTrue(LabRecipes.ALL.none { it.id == r.id }); assertFalse(RecipeCodec.validId(LabRecipes.ALL.first().id))
    }
}
