package com.silverlab.film.storage

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class RollExposure(
    val id: String,
    val frameNumber: Int, // 1..36
    val timestampMs: Long,
    val dngPath: String,
    val thumbPath: String?,
    val stockId: String,
    val scannerId: String,
    val iso: Int?,
    val exposureTimeNs: Long?,
    val resolution: String
) {
    val frameCode: String get() = String.format(Locale.US, "%02dA", frameNumber)
}

data class FilmRoll(
    val id: String,
    val title: String,
    val loadedStockId: String,
    val maxExposures: Int = 36,
    val createdAtMs: Long,
    val exposures: List<RollExposure> = emptyList()
) {
    val isFull: Boolean get() = exposures.size >= maxExposures
}

/**
 * Manages 36-exposure virtual film rolls and contact-sheet archives of captured RAW (.dng) negatives.
 * Any frame on any roll can be reopened in the Darkroom in full 16-bit RAW precision and re-developed
 * or re-scanned on a different lab scanner (Frontier / Noritsu / Endura RA-4).
 */
class FilmRollManager(private val context: Context) {
    private val rollsDir = File(context.getExternalFilesDir(null), "film_rolls").apply { mkdirs() }
    private val thumbsDir = File(rollsDir, "thumbs").apply { mkdirs() }
    private val indexFile = File(rollsDir, "rolls_index.json")

    @Synchronized
    fun loadRolls(defaultStockId: String): List<FilmRoll> {
        if (!indexFile.exists()) {
            val initial = createNewRollInternal("Roll #01", defaultStockId)
            saveRolls(listOf(initial))
            return listOf(initial)
        }
        return try {
            val arr = JSONArray(indexFile.readText())
            val list = mutableListOf<FilmRoll>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val expArr = obj.optJSONArray("exposures") ?: JSONArray()
                val exps = mutableListOf<RollExposure>()
                for (j in 0 until expArr.length()) {
                    val e = expArr.getJSONObject(j)
                    val dngPath = e.getString("dngPath")
                    if (File(dngPath).exists()) {
                        exps.add(
                            RollExposure(
                                id = e.getString("id"),
                                frameNumber = e.getInt("frameNumber"),
                                timestampMs = e.getLong("timestampMs"),
                                dngPath = dngPath,
                                thumbPath = e.optString("thumbPath").takeIf { it.isNotBlank() },
                                stockId = e.optString("stockId", defaultStockId),
                                scannerId = e.optString("scannerId", "frontier_sp3000"),
                                iso = if (e.has("iso")) e.getInt("iso") else null,
                                exposureTimeNs = if (e.has("exposureTimeNs")) e.getLong("exposureTimeNs") else null,
                                resolution = e.optString("resolution", "")
                            )
                        )
                    }
                }
                list.add(
                    FilmRoll(
                        id = obj.getString("id"),
                        title = obj.getString("title"),
                        loadedStockId = obj.optString("loadedStockId", defaultStockId),
                        maxExposures = obj.optInt("maxExposures", 36),
                        createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                        exposures = exps
                    )
                )
            }
            if (list.isEmpty()) {
                val initial = createNewRollInternal("Roll #01", defaultStockId)
                saveRolls(listOf(initial))
                listOf(initial)
            } else list
        } catch (_: Exception) {
            val initial = createNewRollInternal("Roll #01", defaultStockId)
            saveRolls(listOf(initial))
            listOf(initial)
        }
    }

    @Synchronized
    fun startNewRoll(stockId: String, stockName: String): List<FilmRoll> {
        val current = loadRolls(stockId).toMutableList()
        val rollNum = current.size + 1
        val dateStr = SimpleDateFormat("dd MMM", Locale.US).format(Date())
        val newRoll = createNewRollInternal(
            title = String.format(Locale.US, "Roll #%02d • %s (%s)", rollNum, stockName, dateStr),
            stockId = stockId
        )
        current.add(0, newRoll)
        saveRolls(current)
        return current
    }

    /**
     * F-10: total on-disk size of archived DNG negatives and thumbnails, used by the roll archive
     * UI to show how much storage the RAW archive occupies and to offer cleanup.
     */
    @Synchronized
    fun archiveSizeBytes(rolls: List<FilmRoll>): Long {
        var total = 0L
        val seen = HashSet<String>()
        for (roll in rolls) {
            for (e in roll.exposures) {
                if (seen.add(e.dngPath)) total += File(e.dngPath).length().coerceAtLeast(0L)
                val tp = e.thumbPath
                if (tp != null && seen.add(tp)) total += File(tp).length().coerceAtLeast(0L)
            }
        }
        return total
    }

    /**
     * F-10: deletes every archived DNG + thumbnail referenced by the roll index and resets the
     * archive to a single fresh roll. Only files referenced from the index are removed.
     */
    @Synchronized
    fun clearArchive(defaultStockId: String, defaultStockName: String): List<FilmRoll> {
        val rolls = loadRolls(defaultStockId)
        val files = HashSet<File>()
        for (roll in rolls) {
            for (e in roll.exposures) {
                files.add(File(e.dngPath))
                e.thumbPath?.let { files.add(File(it)) }
            }
        }
        for (f in files) {
            try {
                if (f.exists()) f.delete()
            } catch (_: Exception) {
            }
        }
        val dateStr = SimpleDateFormat("dd MMM", Locale.US).format(Date())
        val fresh = createNewRollInternal(
            title = String.format(Locale.US, "Roll #01 • %s (%s)", defaultStockName, dateStr),
            stockId = defaultStockId
        )
        saveRolls(listOf(fresh))
        return listOf(fresh)
    }

    @Synchronized
    fun recordExposure(
        dngPath: String,
        previewBitmap: Bitmap?,
        stockId: String,
        stockName: String,
        scannerId: String,
        iso: Int?,
        exposureTimeNs: Long?,
        width: Int,
        height: Int
    ): List<FilmRoll> {
        val rolls = loadRolls(stockId).toMutableList()
        var activeRoll = rolls.firstOrNull()
        if (activeRoll == null || activeRoll.isFull) {
            val rollNum = rolls.size + 1
            activeRoll = createNewRollInternal(
                title = String.format(Locale.US, "Roll #%02d • %s", rollNum, stockName),
                stockId = stockId
            )
            rolls.add(0, activeRoll)
        }

        val expId = UUID.randomUUID().toString().take(8)
        var savedThumbPath: String? = null
        if (previewBitmap != null) {
            try {
                val maxSide = 320f
                val scale = (maxSide / maxOf(previewBitmap.width, previewBitmap.height)).coerceAtMost(1f)
                val tw = (previewBitmap.width * scale).toInt().coerceAtLeast(1)
                val th = (previewBitmap.height * scale).toInt().coerceAtLeast(1)
                val thumb = Bitmap.createScaledBitmap(previewBitmap, tw, th, true)
                val tf = File(thumbsDir, "thumb_$expId.jpg")
                FileOutputStream(tf).use { out ->
                    thumb.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                savedThumbPath = tf.absolutePath
            } catch (_: Exception) {
            }
        }

        val nextFrameNum = activeRoll.exposures.size + 1
        val exposure = RollExposure(
            id = expId,
            frameNumber = nextFrameNum,
            timestampMs = System.currentTimeMillis(),
            dngPath = dngPath,
            thumbPath = savedThumbPath,
            stockId = stockId,
            scannerId = scannerId,
            iso = iso,
            exposureTimeNs = exposureTimeNs,
            resolution = "${width}×${height}"
        )

        val updatedRoll = activeRoll.copy(exposures = activeRoll.exposures + exposure)
        rolls[0] = updatedRoll
        saveRolls(rolls)
        return rolls
    }

    private fun createNewRollInternal(title: String, stockId: String): FilmRoll {
        return FilmRoll(
            id = UUID.randomUUID().toString().take(8),
            title = title,
            loadedStockId = stockId,
            maxExposures = 36,
            createdAtMs = System.currentTimeMillis(),
            exposures = emptyList()
        )
    }

    private fun saveRolls(rolls: List<FilmRoll>) {
        val arr = JSONArray()
        for (roll in rolls) {
            val obj = JSONObject().apply {
                put("id", roll.id)
                put("title", roll.title)
                put("loadedStockId", roll.loadedStockId)
                put("maxExposures", roll.maxExposures)
                put("createdAtMs", roll.createdAtMs)
                val expArr = JSONArray()
                for (e in roll.exposures) {
                    expArr.put(
                        JSONObject().apply {
                            put("id", e.id)
                            put("frameNumber", e.frameNumber)
                            put("timestampMs", e.timestampMs)
                            put("dngPath", e.dngPath)
                            if (e.thumbPath != null) put("thumbPath", e.thumbPath)
                            put("stockId", e.stockId)
                            put("scannerId", e.scannerId)
                            if (e.iso != null) put("iso", e.iso)
                            if (e.exposureTimeNs != null) put("exposureTimeNs", e.exposureTimeNs)
                            put("resolution", e.resolution)
                        }
                    )
                }
                put("exposures", expArr)
            }
            arr.put(obj)
        }
        // Atomic replace: write a sibling temp file, fsync it, then rename over the live index so a
        // crash or kill mid-write can never truncate the archive.
        val payload = arr.toString()
        val tmp = File(rollsDir, "rolls_index.json.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(payload.toByteArray(Charsets.UTF_8))
                out.flush()
                try {
                    out.fd.sync()
                } catch (_: Exception) {
                }
            }
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(payload)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }
}
