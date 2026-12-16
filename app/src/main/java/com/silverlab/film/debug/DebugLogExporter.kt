package com.silverlab.film.debug

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.silverlab.film.engine.Credits
import com.silverlab.film.engine.DeviceTier
import com.silverlab.film.engine.FilmProfileRepository
import com.silverlab.film.engine.FilmStocks
import com.silverlab.film.engine.LatentProfileRepository
import com.silverlab.film.engine.Lut3DRepository
import com.silverlab.film.engine.PaperLutRepository
import com.silverlab.film.engine.ScannerProfiles
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * In-app diagnostic ring-buffer, self-test runner, and one-tap Bug Report exporter (v0.38).
 * Saves reports to Downloads/SilverLab/ via MediaStore and opens the Android share sheet.
 */
object DebugLogExporter {
    private const val TAG = "SilverLabDiag"
    private const val MAX_EVENTS = 300

    private val ring = ArrayDeque<String>(MAX_EVENTS)
    private val tsFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    var gpuRendererInfo: String = "Pending GL init"

    @Volatile
    var vulkanInfo: String = "Not probed"

    @Synchronized
    fun log(category: String, message: String) {
        val line = "${tsFmt.format(Date())} [$category] $message"
        if (ring.size >= MAX_EVENTS) ring.removeFirst()
        ring.addLast(line)
        Log.i(TAG, "[$category] $message")
    }

    @Synchronized
    fun logError(category: String, message: String, err: Throwable? = null) {
        val detail = if (err != null) "$message — ${err.javaClass.simpleName}: ${err.message}" else message
        val line = "${tsFmt.format(Date())} [ERR/$category] $detail"
        if (ring.size >= MAX_EVENTS) ring.removeFirst()
        ring.addLast(line)
        Log.e(TAG, "[$category] $detail", err)
    }

    /** Runs a fast in-app asset & LUT integrity self-test and returns a concise human-readable summary. */
    fun runSelfTest(): String {
        val t0 = System.nanoTime()
        var filmOk = 0
        for (s in FilmStocks.ALL) {
            if (FilmProfileRepository.profileFor(s) != null) filmOk++
        }
        var paperOk = 0
        for (sc in ScannerProfiles.ALL) {
            if (sc.lutCapable) {
                val st = FilmStocks.byId(sc.lutStockId ?: "")
                if (PaperLutRepository.pairFor(st, sc) != null) paperOk++
            }
        }
        val outEntries = Lut3DRepository.availableEntries()
        val sampleOutOk = outEntries.firstOrNull()?.let { Lut3DRepository.lutForId(it.id) != null } == true
        val latentIds = LatentProfileRepository.availableProfileIds()
        val sampleLatentOk = latentIds.firstOrNull()?.let { LatentProfileRepository.profileForId(it)?.hasGrainTable == true } == true
        val ms = (System.nanoTime() - t0) / 1_000_000L

        val status = if (filmOk >= 9 && paperOk >= 3 && outEntries.size >= 11 && sampleOutOk && latentIds.size >= 12 && sampleLatentOk) {
            "PASS"
        } else {
            "WARN"
        }
        val report = "$status (${ms}ms): FilmProfiles=$filmOk/9, PaperLUTs=$paperOk/3, Output3DLUTs=${outEntries.size}/11, Latent7EV=${latentIds.size}/12"
        log("SelfTest", report)
        return report
    }

    fun buildReportText(extraContext: String = ""): String {
        val sb = StringBuilder()
        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
        sb.appendLine("=== ${Credits.SOFTWARE_TAG} Diagnostic Bug Report ===")
        sb.appendLine("Timestamp: $nowStr")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}, ${Build.HARDWARE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("Tier: ${DeviceTier.summary()}")
        sb.appendLine("GPU: $gpuRendererInfo")
        sb.appendLine("Vulkan: $vulkanInfo")
        sb.appendLine("Self-Test: ${runSelfTest()}")
        if (extraContext.isNotBlank()) {
            sb.appendLine("\n--- Active State ---")
            sb.appendLine(extraContext.trim())
        }
        sb.appendLine("\n--- SilverLab Event Log (${ring.size} entries) ---")
        synchronized(this) {
            for (line in ring) sb.appendLine(line)
        }
        sb.appendLine("\n--- Process Logcat (last 250 lines) ---")
        sb.appendLine(captureProcessLogcat())
        return sb.toString()
    }

    /** Saves report to Downloads/SilverLab/ via MediaStore and returns (filename, contentUriString). */
    fun exportReport(context: Context, extraContext: String = "", launchShareSheet: Boolean = true): Pair<String, String?> {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "SilverLab_Log_$ts.txt"
        val body = buildReportText(extraContext)

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, filename)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/SilverLab")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create Downloads entry")
        resolver.openOutputStream(uri)?.use { out ->
            out.write(body.toByteArray(Charsets.UTF_8))
        } ?: throw IllegalStateException("Failed to open report output stream")
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)

        if (launchShareSheet) {
            try {
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "SilverLab 0.40.1 Bug Report ($ts)")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(share, "Share SilverLab Log"))
            } catch (e: Exception) {
                Log.w(TAG, "Share sheet skipped: ${e.message}")
            }
        }
        log("ExportLog", "Saved Downloads/SilverLab/$filename (${body.length} bytes)")
        return filename to uri.toString()
    }

    private fun captureProcessLogcat(): String {
        return try {
            val pid = android.os.Process.myPid()
            val proc = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-t", "250", "--pid=$pid"))
            BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                br.readText().ifBlank { "(empty)" }
            }
        } catch (e: Exception) {
            "(logcat unavailable: ${e.message})"
        }
    }
}
