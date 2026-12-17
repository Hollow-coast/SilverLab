package com.silverlab.film.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * Adaptive hardware performance profile (v0.38) so SilverLab stays smooth and OOM-free across
 * flagship (OnePlus 13 / S24 / Pixel 9 Pro), mid-range (6 GB RAM), and budget (<=4 GB RAM) Android devices.
 */
enum class DeviceTier(
    val label: String,
    val previewMaxDim: Int,
    val exportMaxDim: Int,
    val hqMonteCarloRays: Int,
    val recommendedBurstFrames: Int,
    val microscopeMaxSide: Int
) {
    HIGH(
        label = "HIGH",
        previewMaxDim = 1280,
        exportMaxDim = 4096,
        hqMonteCarloRays = 16,
        recommendedBurstFrames = 6,
        microscopeMaxSide = 1400
    ),
    MID(
        label = "MID",
        previewMaxDim = 1024,
        exportMaxDim = 3072,
        hqMonteCarloRays = 10,
        recommendedBurstFrames = 4,
        microscopeMaxSide = 1024
    ),
    LOW(
        label = "LOW",
        previewMaxDim = 768,
        exportMaxDim = 2048,
        hqMonteCarloRays = 6,
        recommendedBurstFrames = 3,
        microscopeMaxSide = 768
    );

    // Keep interactive rendering bounded. Save native Bayer frames on high-end
    // devices within the tested 20 Mi-pixel memory budget.
    fun saveDimension(width: Int, height: Int): Int =
        if (this == HIGH && width.toLong() * height <= 20L * 1024 * 1024)
            maxOf(width, height) else exportMaxDim

    companion object {
        @Volatile
        var current: DeviceTier = HIGH
            private set

        @Volatile
        var totalRamMb: Long = 0L
            private set

        @Volatile
        var cpuCores: Int = 8
            private set

        fun detect(context: Context): DeviceTier {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            val ramMb = mi.totalMem / (1024L * 1024L)
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val lowRamFlag = am?.isLowRamDevice == true
            totalRamMb = ramMb
            cpuCores = cores

            val tier = when {
                lowRamFlag || ramMb in 1..4600 || cores <= 4 -> LOW
                ramMb in 4601..7200 -> MID
                else -> HIGH
            }
            current = tier
            return tier
        }

        fun summary(): String =
            "${current.label} (${totalRamMb} MB RAM, ${cpuCores} cores, ${Build.MANUFACTURER} ${Build.MODEL}, API ${Build.VERSION.SDK_INT})"
    }
}
