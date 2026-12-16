package com.silverlab.film.engine

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.silverlab.film.debug.DebugLogExporter
import java.nio.ByteBuffer
import kotlin.math.pow

/**
 * JNI bridge to SilverLab's native Vulkan 1.1 Compute "Ultra Lab" engine (`libsilverlab_vk.so`).
 *
 * Implements:
 *  - 2D Radix-2 FFT physical multi-scale substrate halation (pre-H&D)
 *  - Tiled 32-64 ray R2 Quasi-Monte-Carlo 3D bi-modal silver-halide emulsion + DIR Eberhard micro-contrast
 *  - Native FP16 (`VK_KHR_shader_float16_int8`) with FP32 sensitometric accumulators
 *  - Safe automatic fallback to OpenGL ES 3.0 if Vulkan or native library is unavailable
 */
object VulkanComputeBridge {
    private const val TAG = "SilverLabVK"

    interface ProgressListener {
        fun onProgress(fraction: Float)
    }

    private val libraryLoaded: Boolean = try {
        System.loadLibrary("silverlab_vk")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "Native Vulkan library not loaded (GLES 3.0 fallback): ${t.message}")
        false
    }

    @Volatile
    private var probed = false

    @Volatile
    var isAvailable: Boolean = false
        private set

    @Volatile
    var supportsFp16: Boolean = false
        private set

    @Volatile
    var summary: String = "GLES 3.0 (Vulkan not probed)"
        private set

    @Volatile
    var deviceName: String = ""
        private set

    fun probe(): Boolean {
        if (probed) return isAvailable
        probed = true
        if (!libraryLoaded) {
            isAvailable = false
            supportsFp16 = false
            summary = "Unavailable (GLES 3.0 fallback)"
            return false
        }
        return try {
            val avail = nativeProbeAvailable()
            val fp16 = if (avail) nativeSupportsFp16() else false
            val sum = nativeGetSummary()
            val dev = nativeGetDeviceName()
            isAvailable = avail
            supportsFp16 = fp16
            summary = sum
            deviceName = dev
            DebugLogExporter.vulkanInfo = sum
            if (avail && DebugLogExporter.gpuRendererInfo == "Pending GL init" && dev.isNotBlank()) {
                DebugLogExporter.gpuRendererInfo = dev
            }
            DebugLogExporter.log("Vulkan", "Probe: $sum")
            avail
        } catch (t: Throwable) {
            isAvailable = false
            supportsFp16 = false
            summary = "Probe error (GLES 3.0 fallback)"
            DebugLogExporter.logError("Vulkan", "Probe failed", t)
            false
        }
    }

    /**
     * Selects 32-64 Quasi-Monte-Carlo rays adaptively based on DeviceTier and Android thermal state
     * so flagship phones run at full 64 rays while warm devices throttle gracefully without overheating.
     */
    fun thermalSafeRayCount(context: Context?): Int {
        val base = when (DeviceTier.current) {
            DeviceTier.HIGH -> 64
            DeviceTier.MID -> 32
            DeviceTier.LOW -> 24
        }
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return base
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return base
        return when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE,
            PowerManager.THERMAL_STATUS_LIGHT -> base
            PowerManager.THERMAL_STATUS_MODERATE -> base.coerceAtMost(32)
            else -> 24
        }
    }

    /**
     * Runs the Vulkan Compute Ultra Lab pipeline on a demosaiced linear RGBA32F direct ByteBuffer.
     * Returns an ARGB_8888 Bitmap on success, or null to trigger transparent GLES 3.0 fallback.
     */
    fun developUltraLab(
        linearFloatBuf: ByteBuffer,
        width: Int,
        height: Int,
        settings: DevelopmentSettings,
        rayCount: Int,
        onProgress: ((Float) -> Unit)? = null
    ): Bitmap? {
        if (!probe()) return null
        if (!linearFloatBuf.isDirect) return null

        val stock = settings.stock
        val scanner = settings.scanner

        val intParams = intArrayOf(
            rayCount.coerceIn(16, 64),
            if (stock.isMonochrome) 1 else 0,
            if (stock.isReversal) 1 else 0,
            if (settings.viewAsNegative) 1 else 0
        )

        val expGain = 2.0f.pow(settings.exposureEv)
        val dMaxAvg = (stock.dMaxR + stock.dMaxG + stock.dMaxB) / 3f
        // Map stock halation radius (CineStill 800T has strongest substrate bounce without remjet)
        val isRemjetRemoved = stock.id.contains("cinestill", ignoreCase = true)
        val psfHalRadius = if (isRemjetRemoved) 0.042f else 0.018f
        val psfTurbRadius = 0.0045f

        val floatParams = floatArrayOf(
            // 0..7: exposure, push/pull, grain, halation, DIR, vintage lens, temp shift
            expGain,
            settings.chemicalPushStops,
            stock.grainStrength * settings.grainScale,
            (0.65f / stock.crystalRadius.coerceAtLeast(0.4f)) * settings.filmFormat.grainCellsScale,
            stock.halationStrength * settings.halationScale,
            stock.dirCouplerStrength,
            if (settings.vintageLensEnabled) 1.0f else 0.0f,
            0.0f,
            // 8..11: gammaRGB + Dmax
            stock.gammaR,
            stock.gammaG,
            stock.gammaB,
            dMaxAvg,
            // 12..15: dminRGB + shoulderSoftness
            stock.dMinR,
            stock.dMinG,
            stock.dMinB,
            stock.shoulderSoftness.coerceIn(0.35f, 1.5f),
            // 16..19: scannerGainRGB + contrast
            scanner.paperWhiteR + scanner.midtoneWarmthR,
            scanner.paperWhiteG + scanner.midtoneWarmthG,
            scanner.paperWhiteB + scanner.midtoneWarmthB,
            scanner.paperGamma * settings.printContrast,
            // 20..23: scannerShadowRGB + saturation
            scanner.shadowSplitR + scanner.shadowLift,
            scanner.shadowSplitG + scanner.shadowLift,
            scanner.shadowSplitB + scanner.shadowLift,
            (stock.dyeSaturation * scanner.saturationBoost).coerceIn(0.5f, 1.6f),
            // 24..29: Physical 2D FFT PSF config
            psfHalRadius,
            psfTurbRadius,
            stock.halationTintR,
            stock.halationTintG,
            stock.halationTintB,
            stock.halationThreshold.coerceIn(0.35f, 1.2f)
        )

        val outBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val listener = if (onProgress != null) {
            object : ProgressListener {
                override fun onProgress(fraction: Float) {
                    onProgress(fraction)
                }
            }
        } else null

        val t0 = System.nanoTime()
        val ok = try {
            nativeRunUltraLab(
                linearFloatBuf,
                width,
                height,
                intParams,
                floatParams,
                outBitmap,
                listener
            )
        } catch (t: Throwable) {
            DebugLogExporter.logError("Vulkan", "runUltraLab exception", t)
            false
        }
        val ms = (System.nanoTime() - t0) / 1_000_000L

        if (!ok) {
            outBitmap.recycle()
            return null
        }
        DebugLogExporter.log("Vulkan", "Ultra Lab ${width}x${height} (${rayCount} rays + 2D FFT) finished in ${ms}ms")
        return outBitmap
    }

    @Volatile
    var lastFftMs: Long = 0L
        private set

    @Volatile
    var lastGrainDirMs: Long = 0L
        private set

    /**
     * Runs 512x512 2D Radix-2 FFT -> Physical Lorentzian Substrate PSF -> 2D IFFT in-place on
     * an RGBA32F direct ByteBuffer. Used by FilmGpuEngine for 100% gamma/color-consistent HQ renders.
     */
    fun runFftHalationInPlace(
        rgba512DirectBuf: ByteBuffer,
        aspect: Float,
        stock: FilmStock
    ): Boolean {
        if (!probe() || !rgba512DirectBuf.isDirect) return false
        val isRemjetRemoved = stock.id.contains("cinestill", ignoreCase = true)
        val halRadius = if (isRemjetRemoved) 0.042f else 0.018f
        val turbRadius = 0.0045f
        val t0 = System.nanoTime()
        val ok = try {
            // v0.39.2 audit fix: the 2D FFT map is uploaded into halationTexA and the final
            // SilverLab emulsion shader already multiplies it by uHalationTint. Passing the stock
            // tint into the PSF as well applied the tint twice (R^2, G^2, B^2 -> orange cast).
            // Keep the PSF spectrally shaped (channel radii in halation_psf_mul.comp) but neutral in
            // amplitude here, mirroring the Gaussian blur fallback which is also tinted only in-shader.
            nativeRunFftHalation(
                rgba512DirectBuf,
                aspect,
                halRadius,
                turbRadius,
                1.0f,
                1.0f,
                1.0f
            )
        } catch (t: Throwable) {
            DebugLogExporter.logError("Vulkan", "runFftHalation exception", t)
            false
        }
        val ms = (System.nanoTime() - t0) / 1_000_000L
        if (ok) {
            lastFftMs = ms
            DebugLogExporter.log("Vulkan", "2D FFT Halation (512x512 PSF) finished in ${ms}ms")
        }
        return ok
    }

    /**
     * Modules B & C: Runs tiled 32-64 ray Sobol/R2 3D multi-layer AgX crystal simulation +
     * workgroup-shared DIR Eberhard developer exhaustion in native FP16 (`RGBA16F` -> `RGBA16F`),
     * preserving 100.00% WYSIWYG gamma & color parity with `SILVER_EMULSION_FRAG`.
     */
    fun runUltraGrainDirField(
        inRgba16fDirectBuf: ByteBuffer,
        outRgba16fDirectBuf: ByteBuffer,
        width: Int,
        height: Int,
        settings: DevelopmentSettings,
        rayCount: Int,
        onProgress: ((Float) -> Unit)? = null
    ): Boolean {
        if (!probe() || !inRgba16fDirectBuf.isDirect || !outRgba16fDirectBuf.isDirect) return false
        val stock = settings.stock
        val intParams = intArrayOf(
            rayCount.coerceIn(24, 64),
            if (stock.isMonochrome) 1 else 0,
            stock.isoRating
        )
        val expGain = 2.0f.pow(settings.exposureEv)
        val gammaAvg = (stock.gammaR + stock.gammaG + stock.gammaB) / 3f
        val dRangeAvg = ((stock.dMaxR - stock.dMinR) + (stock.dMaxG - stock.dMinG) + (stock.dMaxB - stock.dMinB)) / 3f
        val cellsAcross = (2400f / stock.crystalRadius.coerceAtLeast(0.45f)) * settings.filmFormat.grainCellsScale

        val floatParams = floatArrayOf(
            expGain,
            settings.chemicalPushStops,
            stock.grainStrength * settings.grainScale,
            cellsAcross,
            stock.dirCouplerStrength,
            stock.crystalClumping,
            gammaAvg,
            dRangeAvg
        )
        val listener = if (onProgress != null) {
            object : ProgressListener {
                override fun onProgress(fraction: Float) {
                    onProgress(fraction)
                }
            }
        } else null

        val t0 = System.nanoTime()
        val ok = try {
            nativeRunUltraGrainDirField(
                inRgba16fDirectBuf,
                outRgba16fDirectBuf,
                width,
                height,
                intParams,
                floatParams,
                listener
            )
        } catch (t: Throwable) {
            DebugLogExporter.logError("Vulkan", "runUltraGrainDirField exception", t)
            false
        }
        val ms = (System.nanoTime() - t0) / 1_000_000L
        if (ok) {
            lastGrainDirMs = ms
            DebugLogExporter.log("Vulkan", "Ultra 3D Grain+DIR ${width}x${height} (${rayCount} Sobol/R2 rays, FP16=$supportsFp16) in ${ms}ms")
        }
        return ok
    }

    private external fun nativeProbeAvailable(): Boolean
    private external fun nativeSupportsFp16(): Boolean
    private external fun nativeGetSummary(): String
    private external fun nativeGetDeviceName(): String
    private external fun nativeRunUltraGrainDirField(
        inHalfDirectBuf: ByteBuffer,
        outHalfDirectBuf: ByteBuffer,
        width: Int,
        height: Int,
        intParams: IntArray,
        floatParams: FloatArray,
        progressCallback: ProgressListener?
    ): Boolean
    private external fun nativeRunFftHalation(
        rgba512DirectBuf: ByteBuffer,
        aspect: Float,
        halRadius: Float,
        turbRadius: Float,
        rWeight: Float,
        gWeight: Float,
        bWeight: Float
    ): Boolean
    private external fun nativeRunUltraLab(
        linearFloatDirectBuf: ByteBuffer,
        width: Int,
        height: Int,
        intParams: IntArray,
        floatParams: FloatArray,
        outBitmap: Bitmap,
        progressCallback: ProgressListener?
    ): Boolean

    private external fun nativeShutdown()
}
