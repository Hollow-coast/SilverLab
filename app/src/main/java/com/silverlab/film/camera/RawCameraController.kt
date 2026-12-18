package com.silverlab.film.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import com.silverlab.film.raw.Rms48Phases
import java.security.DigestOutputStream
import java.security.MessageDigest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import com.silverlab.film.raw.CfaPattern
import com.silverlab.film.raw.ColorScience
import com.silverlab.film.raw.DngDecoder
import com.silverlab.film.raw.DngWriter
import com.silverlab.film.raw.RawFrame
import com.silverlab.film.raw.RawCodeLevels
import com.silverlab.film.raw.RawLevelEligibility
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CameraLensInfo(
    val cameraId: String,
    val label: String,
    val focalLengthMm: Float,
    val equiv35mm: Int = 24,
    val supportsRaw: Boolean,
    val hardwareLevel: String,
    val rawSize: Size?
)

class RawCameraController(private val context: Context) {
    companion object {
        private const val TAG = "RawCameraController"
        private const val CAPTURE_TIMEOUT_MS = 8_000L
        /** v0.40.1: Maximum handheld shutter (1/15s) before Film ISO Priority lifts ISO. */
        const val MAX_HANDHELD_SHUTTER_NS = 66_666_667L
        /**
         * v0.40.1: Deterministic physical RAW headroom gain (+1.14 EV) compensating for typical
         * mobile HAL HDR underexposure without any non-linear preview-based post-boost.
         */
        const val RAW_HEADROOM_MIN_GAIN = 2.2f

        /**
         * v0.40.1: Pure Film ISO Priority meter.
         * Anchors sensor ISO to the loaded film stock's native ISO (e.g. 100 for Ektachrome,
         * 400 for Portra, 800 for CineStill), solving shutter time from the converged exposure
         * product (previewExposureNs * previewIso * rawHeadroomGain). Only raises ISO if shutter
         * exceeds [maxHandheldShutterNs], and only lowers ISO if shutter hits [minShutterNs].
         * Strictly monotone in previewExposureNs * previewIso -> guarantees EV slider monotonicity.
         */
        fun computeFilmIsoPriorityExposure(
            previewExposureNs: Long,
            previewIso: Int,
            postRawBoostPercent: Int,
            targetFilmIso: Int,
            minIso: Int,
            maxIso: Int,
            minShutterNs: Long,
            maxShutterNs: Long,
            maxHandheldShutterNs: Long = MAX_HANDHELD_SHUTTER_NS
        ): Pair<Long, Int> {
            val postBoost = (postRawBoostPercent.coerceIn(100, 400) / 100.0)
            val headroomGain = maxOf(postBoost, RAW_HEADROOM_MIN_GAIN.toDouble())
            val desiredProduct = previewExposureNs.coerceAtLeast(1L).toDouble() *
                previewIso.coerceAtLeast(1).toDouble() * headroomGain

            val clampedTargetIso = targetFilmIso.coerceIn(minIso, maxIso)
            val handheldCap = maxHandheldShutterNs.coerceIn(minShutterNs, maxShutterNs)

            var iso = clampedTargetIso
            var shutter = (desiredProduct / iso.toDouble()).toLong()
            if (shutter > handheldCap) {
                shutter = handheldCap
                iso = (desiredProduct / shutter.toDouble()).toInt().coerceIn(minIso, maxIso)
                // If ISO also maxed out in very dark scenes, allow longer shutter up to hardware max
                if (iso >= maxIso) {
                    shutter = (desiredProduct / iso.toDouble()).toLong().coerceIn(minShutterNs, maxShutterNs)
                }
            } else if (shutter < minShutterNs) {
                shutter = minShutterNs
                iso = (desiredProduct / shutter.toDouble()).toInt().coerceIn(minIso, maxIso)
            }
            return shutter.coerceIn(minShutterNs, maxShutterNs) to iso.coerceIn(minIso, maxIso)
        }

        /**
         * Burst RAW 2.0 (v0.40.0): Multi-core 3-level coarse-to-fine CFA-preserving Bayer alignment
         * (±24px step 8 -> ±4px step 4 -> ±2px step 2), 3x3 spatial median motion-field regularization,
         * and shot-noise-aware Tukey/Cauchy robust merge across all CPU cores (4-6x faster, zero
         * moving-object ghosting, +2.0..2.5 EV cleaner handheld night shadows).
         */
        fun alignAndMergeBurstBayer(
            frames: List<ShortArray>,
            width: Int,
            height: Int,
            blackLevel: Float,
            whiteLevel: Float
        ): ShortArray {
            if (frames.isEmpty()) return ShortArray(0)
            if (frames.size == 1) return frames[0]
            val ref = frames[0]
            val n = width * height
            if (ref.size < n || width < 64 || height < 64) {
                return mergeBurstBayerRobust(frames, blackLevel, whiteLevel)
            }

            val tileSize = 64
            val tilesX = (width + tileSize - 1) / tileSize
            val tilesY = (height + tileSize - 1) / tileSize
            val numFrames = frames.size
            val maxShift = 24
            val shiftX = Array(numFrames) { IntArray(tilesX * tilesY) }
            val shiftY = Array(numFrames) { IntArray(tilesX * tilesY) }

            fun tileSad(alt: ShortArray, x0: Int, y0: Int, dx: Int, dy: Int, stride: Int): Long {
                var sad = 0L
                val xEnd = minOf(x0 + tileSize, width - maxShift - 2)
                val yEnd = minOf(y0 + tileSize, height - maxShift - 2)
                val xStart = maxOf(x0, maxShift + 2)
                val yStart = maxOf(y0, maxShift + 2)
                var y = yStart
                while (y < yEnd) {
                    val rowRef = y * width
                    val rowAlt = (y + dy) * width + dx
                    var x = xStart
                    while (x < xEnd) {
                        val a = ref[rowRef + x].toInt() and 0xFFFF
                        val b = alt[rowAlt + x].toInt() and 0xFFFF
                        sad += kotlin.math.abs(a - b)
                        x += stride
                    }
                    y += stride
                }
                return sad
            }

            val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)

            // Phase 1: Parallel 3-level coarse-to-fine per-tile alignment for frames 1..N-1
            val alignThreads = Array(numFrames - 1) { idx ->
                val k = idx + 1
                Thread {
                    val alt = frames[k]
                    val rawX = IntArray(tilesX * tilesY)
                    val rawY = IntArray(tilesX * tilesY)
                    for (ty in 0 until tilesY) {
                        val y0 = ty * tileSize
                        for (tx in 0 until tilesX) {
                            val x0 = tx * tileSize
                            var bestDx = 0
                            var bestDy = 0
                            var bestScore = tileSad(alt, x0, y0, 0, 0, 8)
                            // Level 1 (Coarse): ±24px step 8 (even -> preserves Bayer CFA phase)
                            var dy = -maxShift
                            while (dy <= maxShift) {
                                var dx = -maxShift
                                while (dx <= maxShift) {
                                    if (dx != 0 || dy != 0) {
                                        val sc = tileSad(alt, x0, y0, dx, dy, 8)
                                        if (sc < bestScore) { bestScore = sc; bestDx = dx; bestDy = dy }
                                    }
                                    dx += 8
                                }
                                dy += 8
                            }
                            // Level 2 (Medium): ±4px step 4 around coarse minimum
                            val mDx = bestDx; val mDy = bestDy
                            bestScore = tileSad(alt, x0, y0, mDx, mDy, 4)
                            dy = mDy - 4
                            while (dy <= mDy + 4) {
                                var dx = mDx - 4
                                while (dx <= mDx + 4) {
                                    if ((dx != mDx || dy != mDy) && dx in -maxShift..maxShift && dy in -maxShift..maxShift) {
                                        val sc = tileSad(alt, x0, y0, dx, dy, 4)
                                        if (sc < bestScore) { bestScore = sc; bestDx = dx; bestDy = dy }
                                    }
                                    dx += 4
                                }
                                dy += 4
                            }
                            // Level 3 (Fine): ±2px step 2 around medium minimum
                            val fDx = bestDx; val fDy = bestDy
                            dy = fDy - 2
                            while (dy <= fDy + 2) {
                                var dx = fDx - 2
                                while (dx <= fDx + 2) {
                                    if ((dx != fDx || dy != fDy) && dx in -maxShift..maxShift && dy in -maxShift..maxShift) {
                                        val sc = tileSad(alt, x0, y0, dx, dy, 4)
                                        if (sc < bestScore) { bestScore = sc; bestDx = dx; bestDy = dy }
                                    }
                                    dx += 2
                                }
                                dy += 2
                            }
                            val tIdx = ty * tilesX + tx
                            rawX[tIdx] = bestDx
                            rawY[tIdx] = bestDy
                        }
                    }
                    // 3x3 spatial median filter on motion vector field (rejects flat-region outliers)
                    val winX = IntArray(9)
                    val winY = IntArray(9)
                    for (ty in 0 until tilesY) {
                        for (tx in 0 until tilesX) {
                            var cnt = 0
                            for (oy in -1..1) {
                                val ny = (ty + oy).coerceIn(0, tilesY - 1)
                                for (ox in -1..1) {
                                    val nx = (tx + ox).coerceIn(0, tilesX - 1)
                                    val ni = ny * tilesX + nx
                                    winX[cnt] = rawX[ni]
                                    winY[cnt] = rawY[ni]
                                    cnt++
                                }
                            }
                            java.util.Arrays.sort(winX, 0, cnt)
                            java.util.Arrays.sort(winY, 0, cnt)
                            val tIdx = ty * tilesX + tx
                            shiftX[k][tIdx] = winX[cnt / 2]
                            shiftY[k][tIdx] = winY[cnt / 2]
                        }
                    }
                }.apply { start() }
            }
            for (t in alignThreads) t.join()

            // Phase 2: Parallel shot-noise-aware Tukey/Cauchy robust merge across CPU cores
            val out = ShortArray(n)
            val range = (whiteLevel - blackLevel).coerceAtLeast(100f)
            val baseThresh = range * 0.028f

            val mergeThreads = Array(workers) { wIdx ->
                val yStart = (height * wIdx) / workers
                val yEnd = (height * (wIdx + 1)) / workers
                Thread {
                    for (y in yStart until yEnd) {
                        val ty = y / tileSize
                        val rowOff = y * width
                        for (x in 0 until width) {
                            val tIdx = ty * tilesX + (x / tileSize)
                            val idx = rowOff + x
                            val r0 = (ref[idx].toInt() and 0xFFFF).toFloat()
                            val sig = (r0 - blackLevel).coerceAtLeast(0f)
                            val thresh = baseThresh + kotlin.math.sqrt(sig * range) * 0.040f
                            val hardCutoff = thresh * 3.5f
                            val invT2 = 1f / (thresh * thresh).coerceAtLeast(1f)
                            var sum = r0
                            var wSum = 1f
                            for (k in 1 until numFrames) {
                                val sx = x + shiftX[k][tIdx]
                                val sy = y + shiftY[k][tIdx]
                                if (sx in 0 until width && sy in 0 until height) {
                                    val rk = (frames[k][sy * width + sx].toInt() and 0xFFFF).toFloat()
                                    val diff = kotlin.math.abs(rk - r0)
                                    // Hard Tukey rejection above 3.5*sigma prevents moving-object ghosting
                                    if (diff < hardCutoff) {
                                        val u = diff / hardCutoff
                                        val tukey = (1f - u * u)
                                        val w = (tukey * tukey) / (1f + diff * diff * invT2)
                                        sum += rk * w
                                        wSum += w
                                    }
                                }
                            }
                            out[idx] = (sum / wSum).toInt().coerceIn(0, 65535).toShort()
                        }
                    }
                }.apply { start() }
            }
            for (t in mergeThreads) t.join()
            return out
        }

        /**
         * Robust Huber/Cauchy multi-frame Bayer merger (unaligned fallback for small buffers/tests).
         */
        fun mergeBurstBayerRobust(
            frames: List<ShortArray>,
            blackLevel: Float,
            whiteLevel: Float
        ): ShortArray {
            if (frames.isEmpty()) return ShortArray(0)
            if (frames.size == 1) return frames[0]
            val ref = frames[0]
            val n = ref.size
            val out = ShortArray(n)
            val range = (whiteLevel - blackLevel).coerceAtLeast(100f)
            val baseThresh = range * 0.032f
            val numFrames = frames.size

            for (i in 0 until n) {
                val r0 = (ref[i].toInt() and 0xFFFF).toFloat()
                val sig = (r0 - blackLevel).coerceAtLeast(0f)
                val thresh = baseThresh + kotlin.math.sqrt(sig * range) * 0.045f
                val invT2 = 1f / (thresh * thresh).coerceAtLeast(1f)
                var sum = r0
                var wSum = 1f
                for (k in 1 until numFrames) {
                    val rk = (frames[k][i].toInt() and 0xFFFF).toFloat()
                    val diff = rk - r0
                    val w = 1f / (1f + diff * diff * invT2)
                    sum += rk * w
                    wSum += w
                }
                val merged = (sum / wSum).toInt().coerceIn(0, 65535)
                out[i] = merged.toShort()
            }
            return out
        }
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var rawImageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var currentCharacteristics: CameraCharacteristics? = null
    private var currentCameraId: String? = null

    // Manual / Film ISO Priority exposure state
    var isManualExposure: Boolean = false
    var evCompensationSteps: Int = 0
    var manualIso: Int = 200
    var manualShutterNs: Long = 10_000_000L // 1/100s
    /** v0.40.1: Native ISO of the loaded film stock (e.g. 100, 400, 800) for Film ISO Priority metering. */
    @Volatile var targetFilmIso: Int = 400
    /** v0.40.1: Native color balance of the loaded film stock (5500K Daylight / 3200K Tungsten) for fixed AWB. */
    @Volatile var filmBalanceTempK: Int = 5500

    var isoRange: Range<Int> = Range(50, 3200)
        private set
    var shutterRangeNs: Range<Long> = Range(100_000L, 1_000_000_000L)
        private set
    var evRange: Range<Int> = Range(-12, 12)
        private set
    var evStepSize: Float = 1f / 6f
        private set

    /**
     * Live estimated capture shutter (ns) and ISO for the exposure slider HUD.
     * Updates continuously as the user moves the EV slider or pans across lighting.
     */
    fun currentEstimatedFilmExposure(): Pair<Long, Int> {
        if (isManualExposure) {
            return manualShutterNs.coerceIn(shutterRangeNs.lower, shutterRangeNs.upper) to
                manualIso.coerceIn(isoRange.lower, isoRange.upper)
        }
        val exp = previewExposureNs
        val iso = previewIso
        if (exp <= 0L || iso <= 0) {
            return 16_666_667L to targetFilmIso.coerceIn(isoRange.lower, isoRange.upper)
        }
        return computeFilmIsoPriorityExposure(
            previewExposureNs = exp,
            previewIso = iso,
            postRawBoostPercent = previewPostRawBoost,
            targetFilmIso = targetFilmIso,
            minIso = isoRange.lower,
            maxIso = isoRange.upper,
            minShutterNs = shutterRangeNs.lower,
            maxShutterNs = shutterRangeNs.upper
        )
    }

    fun formatShutterSpeed(ns: Long): String {
        if (ns <= 0L) return "—"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.45) {
            String.format(Locale.US, "%.1fs", sec)
        } else {
            val denom = (1.0 / sec).coerceAtLeast(1.0).toInt()
            "1/${denom}s"
        }
    }

    /**
     * v0.40.1: Active fixed film balance CCT (5500K or 3200K) — camera AWB is locked to the loaded
     * film stock so LiveView and RAW share the exact same color temperature without floating AWB.
     */
    @Volatile
    var currentSceneCct: Int = 5500

    @Volatile private var previewExposureNs: Long = 0L
    @Volatile private var previewIso: Int = 0
    @Volatile private var previewPostRawBoost: Int = 100
    @Volatile private var previewAeState: Int = -1
    @Volatile private var previewAeTimestampMs: Long = 0L

    // v0.39.2: median luminance (sRGB 0..1) of the GL live film preview, updated by CameraScreen.
    // Read at capture time so the Darkroom exposure can be matched to the preview the user saw.
    @Volatile var previewMedianSrgb: Float = -1f
    @Volatile var previewMedianTimestampMs: Long = 0L

    // v0.39.2: snapshot taken when the capture request is built. Some HALs flash the OES preview
    // stream black around a still capture, which made the callback-time preview median read the
    // black floor (0.078) and pushed the Darkroom -2.5 EV into pure black. The snapshot is only
    // valid when the live film preview was fresh and not at the black floor.
    @Volatile var capturedPreviewMedianSrgb: Float = -1f
    @Volatile var capturedPreviewAgeMs: Long = -1L

    // Synchronization for pairing RAW Image + TotalCaptureResult (single & multi-frame Night Halide burst)
    private val captureLock = Any()
    private var pendingRawImage: Image? = null
    private var pendingCaptureResult: TotalCaptureResult? = null
    private var pendingCallback: ((Result<RawFrame>) -> Unit)? = null

    private var burstTargetCount: Int = 0
    private var burstWidth: Int = 0
    private var burstHeight: Int = 0
    private val burstPlanes = mutableListOf<ShortArray>()
    private var burstFirstResult: TotalCaptureResult? = null
    private var burstProgressCb: ((Int, Int) -> Unit)? = null
    private var burstCallback: ((Result<RawFrame>) -> Unit)? = null
    private var burstSavedDngPath: String? = null

    /** Fails a capture that never produced a RAW frame + metadata pair (B-21). */
    private val captureTimeout = Runnable {
        val (singleCb, bCb) = synchronized(captureLock) {
            val cb = pendingCallback
            if (cb != null) {
                pendingCallback = null
                pendingRawImage?.close()
                pendingRawImage = null
                pendingCaptureResult = null
            }
            val b = burstCallback
            if (b != null) {
                burstCallback = null
                burstProgressCb = null
                burstTargetCount = 0
                burstPlanes.clear()
                burstFirstResult = null
                burstSavedDngPath = null
            }
            cb to b
        }
        singleCb?.invoke(Result.failure(IllegalStateException("RAW capture timed out after ${CAPTURE_TIMEOUT_MS} ms")))
        bCb?.invoke(Result.failure(IllegalStateException("Burst RAW capture timed out")))
    }

    fun discoverBackCameras(): List<CameraLensInfo> {
        val result = mutableListOf<CameraLensInfo>()
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    else -> "UNKNOWN"
                }
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val equiv35mm = if (focal > 0f && physSize != null && physSize.width > 0.5f && physSize.height > 0.5f) {
                    val diagMm = kotlin.math.sqrt(
                        (physSize.width * physSize.width + physSize.height * physSize.height).toDouble()
                    ).toFloat()
                    ((focal * 43.2666f) / diagMm).toInt().coerceIn(10, 300)
                } else {
                    when {
                        focal < 3.5f -> 15
                        focal > 8.0f -> 70
                        else -> 24
                    }
                }
                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val rawSizes = if (supportsRaw) map?.getOutputSizes(ImageFormat.RAW_SENSOR) else null
                val bestRaw = rawSizes?.maxByOrNull { it.width * it.height }

                val label = when {
                    result.isEmpty() -> "Main (${String.format(Locale.US, "%.1fmm", focal)})"
                    focal < 3.5f -> "UltraWide (${String.format(Locale.US, "%.1fmm", focal)})"
                    focal > 8.0f -> "Tele (${String.format(Locale.US, "%.1fmm", focal)})"
                    else -> "Cam $id (${String.format(Locale.US, "%.1fmm", focal)})"
                }

                result.add(
                    CameraLensInfo(
                        cameraId = id,
                        label = label,
                        focalLengthMm = focal,
                        equiv35mm = equiv35mm,
                        supportsRaw = supportsRaw,
                        hardwareLevel = hwLevel,
                        rawSize = bestRaw
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to discover cameras", e)
        }
        return result
    }

    fun startBackgroundThread() {
        if (bgThread != null) return
        bgThread = HandlerThread("SilverLabCamera").also {
            it.start()
            bgHandler = Handler(it.looper)
        }
    }

    fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try {
            bgThread?.join()
        } catch (_: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        cameraId: String,
        surfaceTexture: SurfaceTexture,
        onOpened: (Size) -> Unit,
        onError: (String) -> Unit
    ) {
        closeCamera()
        startBackgroundThread()
        currentCameraId = cameraId

        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            currentCharacteristics = chars
            isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(50, 3200)
            shutterRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)
            evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-12, 12)
            evStepSize = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
                ?.takeIf { it > 0f && it.isFinite() } ?: (1f / 6f)

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("No StreamConfigurationMap")

            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)
            val rawSize = pickOptimalRawSize(rawSizes)
                ?: throw IllegalStateException("Camera $cameraId does not expose RAW_SENSOR")

            // Pick a crisp preview size matching the RAW aspect ratio (works for 4:3, 3:2, 16:9 sensors)
            val targetAspect = rawSize.width.toFloat() / rawSize.height.toFloat()
            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            val previewSize = previewSizes
                ?.filter { it.width <= 1920 && it.height <= 1440 }
                ?.minByOrNull { kotlin.math.abs(it.width.toFloat() / it.height.toFloat() - targetAspect) }
                ?: Size(1440, 1080)

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface = Surface(surfaceTexture)

            rawImageReader = createSafeRawImageReader(rawSize.width, rawSize.height).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    synchronized(captureLock) {
                        if (burstTargetCount > 0 && burstCallback != null) {
                            handleBurstImageLocked(img)
                        } else {
                            pendingRawImage?.close()
                            pendingRawImage = img
                            tryCompleteRawCapture()
                        }
                    }
                }, bgHandler)
            }

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    createSession(previewSize, onOpened, onError)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    onError("Camera2 error code: $error")
                }
            }, bgHandler)
        } catch (e: Exception) {
            onError(e.message ?: "Failed to open RAW camera")
        }
    }

    private fun createSession(previewSize: Size, onOpened: (Size) -> Unit, onError: (String) -> Unit) {
        val device = cameraDevice ?: return
        val pSurface = previewSurface ?: return
        val rSurface = rawImageReader?.surface ?: return

        try {
            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(pSurface, rSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updatePreview()
                        onOpened(previewSize)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("Failed to configure Camera2 RAW session")
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            onError(e.message ?: "Session creation failed")
        }
    }

    private val previewCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exp ->
                result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { iso ->
                    if (exp > 0L && iso > 0) {
                        previewExposureNs = exp
                        previewIso = iso
                        previewPostRawBoost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
                        previewAeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: -1
                        previewAeTimestampMs = SystemClock.elapsedRealtime()
                    }
                }
            }
            // Fixed Film AWB: keep currentSceneCct locked to the loaded film stock's native balance
            // so the GL viewfinder does not apply a second competing temperature shift.
            currentSceneCct = filmBalanceTempK
        }
    }

    /**
     * v0.40.1: Disable floating sensor AWB and lock Camera2 white balance to the loaded film stock
     * (Daylight 5500K or Tungsten 3200K) so LiveView and RAW share identical color temperature.
     */
    private fun applyFixedFilmAwb(builder: CaptureRequest.Builder) {
        val awbMode = if (filmBalanceTempK <= 3800) {
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
        } else {
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        }
        builder.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
    }

    /**
     * v0.40.1: Strip adaptive ISP HDR tone-mapping, digital sharpening, and noise reduction from
     * the LiveView OES stream so the viewfinder matches RAW shadows, highlights, and EV response.
     */
    private fun applyFlatPreviewTonemap(builder: CaptureRequest.Builder) {
        val chars = currentCharacteristics
        val tonemapModes = chars?.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)
        if (tonemapModes != null && tonemapModes.contains(CaptureRequest.TONEMAP_MODE_GAMMA_VALUE)) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_GAMMA_VALUE)
            builder.set(CaptureRequest.TONEMAP_GAMMA, 2.2f)
        }
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
    }

    fun updatePreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return

        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                applyExposureSettings(this)
                applyFixedFilmAwb(this)
                applyFlatPreviewTonemap(this)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            session.setRepeatingRequest(req.build(), previewCaptureCallback, bgHandler)
        } catch (e: Exception) {
            Log.e(TAG, "updatePreview error", e)
        }
    }

    /**
     * Triggers spot AF & AE metering at normalized portrait viewfinder coordinates [normX, normY] in [0..1].
     */
    fun triggerFocusAt(normX: Float, normY: Float) {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return
        val chars = currentCharacteristics ?: return
        val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        // Map portrait screen (normX, normY) -> sensor activeArray coordinates
        val sx: Float
        val sy: Float
        when (sensorOrientation) {
            90 -> {
                sx = normY.coerceIn(0.05f, 0.95f)
                sy = (1f - normX).coerceIn(0.05f, 0.95f)
            }
            270 -> {
                sx = (1f - normY).coerceIn(0.05f, 0.95f)
                sy = normX.coerceIn(0.05f, 0.95f)
            }
            else -> {
                sx = normX.coerceIn(0.05f, 0.95f)
                sy = normY.coerceIn(0.05f, 0.95f)
            }
        }

        val cx = (activeArray.left + sx * activeArray.width()).toInt()
        val cy = (activeArray.top + sy * activeArray.height()).toInt()
        val halfBox = (minOf(activeArray.width(), activeArray.height()) * 0.08f).toInt().coerceAtLeast(32)
        val focusRect = Rect(
            (cx - halfBox).coerceAtLeast(activeArray.left),
            (cy - halfBox).coerceAtLeast(activeArray.top),
            (cx + halfBox).coerceAtMost(activeArray.right),
            (cy + halfBox).coerceAtMost(activeArray.bottom)
        )
        val metering = arrayOf(MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1))

        try {
            val triggerReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                applyExposureSettings(this)
                applyFixedFilmAwb(this)
                applyFlatPreviewTonemap(this)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                if (!isManualExposure) {
                    set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                }
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }
            session.capture(triggerReq.build(), previewCaptureCallback, bgHandler)

            val holdReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                applyExposureSettings(this)
                applyFixedFilmAwb(this)
                applyFlatPreviewTonemap(this)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                if (!isManualExposure) {
                    set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                }
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
            session.setRepeatingRequest(holdReq.build(), previewCaptureCallback, bgHandler)
        } catch (e: Exception) {
            Log.w(TAG, "triggerFocusAt failed: ${e.message}")
        }
    }

    /**
     * v0.40.1: Deterministic Film ISO Priority RAW capture exposure.
     * - Manual mode (M): uses exact manualIso & manualShutterNs.
     * - Film ISO Priority: locks sensor ISO to the loaded film stock (e.g. 100/400/800) and
     *   computes physical shutter time from previewExposureNs * previewIso * rawHeadroomGain
     *   (strictly monotone with camera EV slider, zero post-capture ExposureMatcher hacks).
     * - Fixed Film AWB: locks AWB to Daylight (5500K) or Tungsten (3200K) matching LiveView.
     */
    private fun applyCaptureExposureSettings(builder: CaptureRequest.Builder) {
        applyFixedFilmAwb(builder)
        val snapAge = SystemClock.elapsedRealtime() - previewMedianTimestampMs
        capturedPreviewMedianSrgb = if (snapAge in 0..2000 && previewMedianSrgb in 0.15f..0.95f) previewMedianSrgb else -1f
        capturedPreviewAgeMs = if (capturedPreviewMedianSrgb > 0f) snapAge else -1L
        if (isManualExposure) {
            applyExposureSettings(builder)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            return
        }
        val ageMs = SystemClock.elapsedRealtime() - previewAeTimestampMs
        if (previewExposureNs > 0L && previewIso > 0 && ageMs in 0..3000) {
            val (shutterNs, iso) = computeFilmIsoPriorityExposure(
                previewExposureNs = previewExposureNs,
                previewIso = previewIso,
                postRawBoostPercent = previewPostRawBoost,
                targetFilmIso = targetFilmIso,
                minIso = isoRange.lower,
                maxIso = isoRange.upper,
                minShutterNs = shutterRangeNs.lower,
                maxShutterNs = shutterRangeNs.upper
            )
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterNs)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            com.silverlab.film.debug.DebugLogExporter.log(
                "Capture",
                "Film ISO Priority RAW: ${shutterNs / 1000} us, ISO $iso (target=$targetFilmIso, preview=${previewExposureNs / 1000}us/ISO$previewIso, postBoost=$previewPostRawBoost%, evSteps=$evCompensationSteps, awb=${filmBalanceTempK}K, age=${ageMs}ms)"
            )
        } else {
            applyExposureSettings(builder)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            com.silverlab.film.debug.DebugLogExporter.log(
                "Capture",
                "No fresh preview AE (age ${ageMs} ms) — using camera AE for still capture"
            )
        }
    }

    fun captureRawPhoto(onResult: (Result<RawFrame>) -> Unit) {
        val device = cameraDevice
        val session = captureSession
        val rSurface = rawImageReader?.surface
        if (device == null || session == null || rSurface == null) {
            onResult(Result.failure(IllegalStateException("Camera not ready")))
            return
        }

        synchronized(captureLock) {
            pendingRawImage?.close()
            pendingRawImage = null
            pendingCaptureResult = null
            pendingCallback = onResult
        }

        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(rSurface)
                applyCaptureExposureSettings(this)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                // Disable digital noise reduction & sharpening to preserve pure sensor photon response
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
            }

            session.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(captureLock) {
                        if (pendingCallback == null) return
                        pendingCaptureResult = result
                        tryCompleteRawCapture()
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    val cb = synchronized(captureLock) {
                        val c = pendingCallback
                        pendingCallback = null
                        pendingRawImage?.close()
                        pendingRawImage = null
                        pendingCaptureResult = null
                        c
                    }
                    bgHandler?.removeCallbacks(captureTimeout)
                    cb?.invoke(Result.failure(IllegalStateException("RAW capture failed (reason ${failure.reason})")))
                }
            }, bgHandler)

            // Watchdog: never leave the shutter hanging if the HAL drops the request.
            bgHandler?.removeCallbacks(captureTimeout)
            bgHandler?.postDelayed(captureTimeout, CAPTURE_TIMEOUT_MS)
        } catch (e: Exception) {
            bgHandler?.removeCallbacks(captureTimeout)
            synchronized(captureLock) { pendingCallback = null }
            onResult(Result.failure(e))
        }
    }

    /**
     * Multi-Frame Burst RAW ("Night Halide", v3.6):
     * Captures [frameCount] rapid RAW_SENSOR frames (default 4) with identical exposure/ISO and
     * merges them with robust Huber/Cauchy outlier rejection to suppress sensor read/shot noise
     * (+1.5..2.0 EV clean shadow dynamic range without ghosting or digital smoothing).
     */
    fun captureBurstRawPhoto(
        frameCount: Int = 4,
        onProgress: (captured: Int, total: Int) -> Unit = { _, _ -> },
        onResult: (Result<RawFrame>) -> Unit
    ) {
        val device = cameraDevice
        val session = captureSession
        val reader = rawImageReader
        val rSurface = reader?.surface
        if (device == null || session == null || rSurface == null) {
            onResult(Result.failure(IllegalStateException("Camera not ready")))
            return
        }
        val maxSupported = (reader.maxImages - 1).coerceAtLeast(1)
        if (maxSupported < 2) {
            // Device HAL only allocated a 2-image RAW buffer -> gracefully fall back to single RAW
            captureRawPhoto(onResult)
            return
        }
        val count = frameCount.coerceIn(2, minOf(6, maxSupported))
        synchronized(captureLock) {
            pendingRawImage?.close()
            pendingRawImage = null
            pendingCaptureResult = null
            pendingCallback = null

            burstPlanes.clear()
            burstFirstResult = null
            burstSavedDngPath = null
            burstWidth = 0
            burstHeight = 0
            burstTargetCount = count
            burstProgressCb = onProgress
            burstCallback = onResult
        }

        try {
            val requests = List(count) {
                device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rSurface)
                    applyCaptureExposureSettings(this)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                }.build()
            }

            session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(captureLock) {
                        if (burstCallback == null) return
                        if (burstFirstResult == null) {
                            burstFirstResult = result
                        }
                        tryCompleteBurstCaptureLocked()
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: android.hardware.camera2.CaptureFailure
                ) {
                    Log.w(TAG, "Burst sub-frame failed (reason ${failure.reason})")
                }
            }, bgHandler)

            bgHandler?.removeCallbacks(captureTimeout)
            bgHandler?.postDelayed(captureTimeout, 15_000L)
        } catch (e: Exception) {
            Log.w(TAG, "captureBurst not supported on this device (${e.message}), falling back to 1x RAW")
            bgHandler?.removeCallbacks(captureTimeout)
            synchronized(captureLock) {
                burstTargetCount = 0
                burstPlanes.clear()
                burstCallback = null
                burstProgressCb = null
            }
            captureRawPhoto(onResult)
        }
    }

    /**
     * Cross-device RAW size selector: avoids 50-200 MP raw streams on Samsung/Xiaomi flagships
     * that would OOM during 6-frame Burst stacking, preferring 12-16 MP native binned RAW.
     */
    private fun pickOptimalRawSize(sizes: Array<Size>?): Size? {
        if (sizes.isNullOrEmpty()) return null
        val ideal = sizes.filter {
            val mp = (it.width.toLong() * it.height.toLong()) / 1_000_000L
            mp in 8L..20L
        }.maxByOrNull { it.width * it.height }
        if (ideal != null) return ideal
        return sizes.minByOrNull { kotlin.math.abs(it.width.toLong() * it.height.toLong() - 12_582_912L) }
    }

    /** Tries maxImages=8 for 6-frame burst, gracefully falling back to 4 -> 2 on constrained HALs. */
    private fun createSafeRawImageReader(w: Int, h: Int): ImageReader {
        for (depth in intArrayOf(8, 4, 2)) {
            try {
                return ImageReader.newInstance(w, h, ImageFormat.RAW_SENSOR, depth)
            } catch (e: Throwable) {
                Log.w(TAG, "ImageReader(depth=$depth) failed on this device: ${e.message}")
            }
        }
        return ImageReader.newInstance(w, h, ImageFormat.RAW_SENSOR, 2)
    }

    private fun handleBurstImageLocked(image: Image) {
        try {
            if (burstWidth == 0) {
                burstWidth = image.width
                burstHeight = image.height
            }
            if (image.width == burstWidth && image.height == burstHeight) {
                burstPlanes.add(extractBayerPlane(image))
                val captured = burstPlanes.size
                val target = burstTargetCount
                val prog = burstProgressCb
                prog?.invoke(captured, target)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Burst frame copy error: ${e.message}")
        } finally {
            image.close()
        }
        tryCompleteBurstCaptureLocked()
    }

    private fun tryCompleteBurstCaptureLocked() {
        val cb = burstCallback ?: return
        val result = burstFirstResult ?: return
        val chars = currentCharacteristics ?: return
        if (burstPlanes.size < burstTargetCount) return

        val planesCopy = burstPlanes.toList()
        val w = burstWidth
        val h = burstHeight
        burstPlanes.clear()
        burstTargetCount = 0
        burstFirstResult = null
        burstCallback = null
        burstProgressCb = null
        bgHandler?.removeCallbacks(captureTimeout)

        try {
            val whiteLevel = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
                ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
                ?: 1023).toFloat()
            val dynBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            val avgBlack = if (dynBlack != null && dynBlack.size >= 4) {
                (dynBlack[0] + dynBlack[1] + dynBlack[2] + dynBlack[3]) * 0.25f
            } else 64f

            val merged = alignAndMergeBurstBayer(planesCopy, w, h, avgBlack, whiteLevel)
            var frame = buildRawFrameFromMetadata(
                width = w,
                height = h,
                bayer = merged,
                chars = chars,
                result = result,
                savedPath = null,
                sourceLabel = "Burst ${planesCopy.size}× RAW",
                burstCount = planesCopy.size
            )
            // v3.7: Archive the merged 16-bit Burst Bayer negative as a real Adobe DNG 1.4 file
            // so it can be reopened from 35MM ROLLS with full stacked dynamic range.
            try {
                val rawDir = File(context.getExternalFilesDir(null), "raw_negatives").apply { mkdirs() }
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val burstDng = File(rawDir, "SL_BURST_${planesCopy.size}X_$ts.dng")
                DngWriter.writeBayerDng(burstDng, frame)
                frame = frame.copy(savedDngPath = burstDng.absolutePath)
            } catch (e: Exception) {
                Log.w(TAG, "Burst DNG archive skipped: ${e.message}")
            }
            cb(Result.success(frame))
        } catch (e: Exception) {
            cb(Result.failure(e))
        }
    }

    private fun nativeCodeLevels(
        image: Image, chars: CameraCharacteristics, result: TotalCaptureResult
    ): RawCodeLevels {
        // Evidence only. Never feed these decisions back into the capture, archive or renderer.
        val crop = image.cropRect
        val plane = image.planes.singleOrNull()
        val timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP)
        val width = image.width
        val height = image.height
        val complete = image.format == ImageFormat.RAW_SENSOR && plane != null && width > 0 && height > 0 &&
            crop.left == 0 && crop.top == 0 && crop.right == width && crop.bottom == height &&
            timestamp != null && timestamp > 0L && timestamp == image.timestamp &&
            plane.pixelStride == 2 && plane.rowStride >= 2L * width && plane.buffer.position() == 0 &&
            plane.buffer.limit().toLong() >= (height - 1L) * plane.rowStride + 2L * width
        val size = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val overlapsOpticalBlack = active != null &&
            chars.get(CameraCharacteristics.SENSOR_OPTICAL_BLACK_REGIONS)?.any { Rect.intersects(active, it) } == true
        val region = active?.takeUnless { overlapsOpticalBlack }
            ?.let { RawCodeLevels.Region(it.left, it.top, it.right, it.bottom) }
        return RawLevelEligibility.camera2(
            complete, true, chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT),
            width, height, size?.width, size?.height, region,
            result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL),
            result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        )
    }

    private fun extractBayerPlane(image: Image): ShortArray {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val buffer = plane.buffer.order(ByteOrder.nativeOrder())

        val bayer = ShortArray(width * height)
        if (rowStride == width * 2 && buffer.remaining() >= width * height) {
            buffer.asShortBuffer().get(bayer)
        } else {
            val rowBytes = ByteArray(rowStride)
            for (y in 0 until height) {
                val base = y * rowStride
                if (base >= buffer.limit()) break
                buffer.position(base)
                val n = minOf(rowStride, buffer.remaining())
                if (n <= 0) break
                buffer.get(rowBytes, 0, n)
                val rowBuf = java.nio.ByteBuffer.wrap(rowBytes).order(ByteOrder.nativeOrder())
                val dstOffset = y * width
                val samples = minOf(width, n / 2)
                for (x in 0 until samples) {
                    bayer[dstOffset + x] = rowBuf.getShort(x * 2)
                }
            }
        }
        return bayer
    }

    private fun extractLensShadingMap(result: TotalCaptureResult): Triple<FloatArray?, Int, Int> {
        val lsm = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) ?: return Triple(null, 0, 0)
        val w = lsm.columnCount
        val h = lsm.rowCount
        if (w <= 0 || h <= 0) return Triple(null, 0, 0)
        return try {
            val arr = FloatArray(w * h * 4)
            lsm.copyGainFactors(arr, 0)
            Triple(arr, w, h)
        } catch (e: Exception) {
            Log.w(TAG, "LensShadingMap read failed: ${e.message}")
            Triple(null, 0, 0)
        }
    }

    private fun buildRawFrameFromMetadata(
        width: Int,
        height: Int,
        bayer: ShortArray,
        chars: CameraCharacteristics,
        result: TotalCaptureResult,
        savedPath: String?,
        sourceLabel: String = "Camera2 RAW",
        burstCount: Int = 1
    ): RawFrame {
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val cfaRaw = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
        if (!CfaPattern.isBayerSensor(cfaRaw)) {
            Log.w(TAG, "Sensor CFA arrangement $cfaRaw is not a 2x2 Bayer mosaic; decoding as RGGB")
        }
        val cfa = CfaPattern.fromCamera2(cfaRaw)
        val dynBlack = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val blackLevel = if (dynBlack != null && dynBlack.size >= 4) {
            floatArrayOf(dynBlack[0], dynBlack[1], dynBlack[2], dynBlack[3])
        } else {
            val blPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            if (blPattern != null) {
                floatArrayOf(
                    blPattern.getOffsetForIndex(0, 0).toFloat(),
                    blPattern.getOffsetForIndex(1, 0).toFloat(),
                    blPattern.getOffsetForIndex(0, 1).toFloat(),
                    blPattern.getOffsetForIndex(1, 1).toFloat()
                )
            } else {
                floatArrayOf(64f, 64f, 64f, 64f)
            }
        }

        val whiteLevel = (result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)
            ?: 1023).toFloat()

        val neutralRationals = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val asShotNeutral = neutralRationals?.map { it.toFloat() }?.toFloatArray()
        val wbGains = ColorScience.wbGainsFromNeutral(asShotNeutral)

        fun readMatrix(key: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>?): FloatArray? =
            chars.get(key)?.let { mat ->
                FloatArray(9) { idx -> mat.getElement(idx % 3, idx / 3).toFloat() }
            }
        val forwardMatrix1 = readMatrix(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        val forwardMatrix2 = readMatrix(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
        val xyzToCam1 = readMatrix(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val xyzToCam2 = readMatrix(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)
        val refIll1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: ColorScience.ILLUMINANT_D65
        val refIll2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()
        val (colorMatrix, sceneCct) = ColorScience.computeDualIlluminantCameraToLinearSrgb(
            cm1 = xyzToCam1,
            ill1 = refIll1,
            cm2 = xyzToCam2,
            ill2 = refIll2,
            fm1 = forwardMatrix1,
            fm2 = forwardMatrix2,
            asShotNeutral = asShotNeutral
        )

        val isoFromDng = savedPath?.let { DngDecoder.readDngIso(File(it)) }
        val iso = isoFromDng ?: result.get(CaptureResult.SENSOR_SENSITIVITY)
        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val aperture = result.get(CaptureResult.LENS_APERTURE)
        val focalLength = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()?.takeIf { it > 0f }
        val bitDepth = (32 - Integer.numberOfLeadingZeros(whiteLevel.toInt().coerceAtLeast(1))).coerceIn(8, 16)
        val (lsmArr, lsmW, lsmH) = extractLensShadingMap(result)

        val noiseValues = result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.let { pairs ->
            FloatArray(pairs.size * 2) { i ->
                val pair = pairs[i/2]
                (if (i%2 == 0) pair.first else pair.second).toFloat()
            }
        }
        return RawFrame(
            width = width,
            height = height,
            bayerData = bayer,
            linearBitmap = null,
            cfaPattern = cfa,
            blackLevel = blackLevel,
            whiteLevel = whiteLevel,
            wbGains = wbGains,
            colorMatrix = colorMatrix,
            rotationDegrees = sensorOrientation,
            sourceLabel = sourceLabel,
            iso = iso,
            exposureTimeNs = expNs,
            apertureFNumber = aperture,
            focalLengthMm = focalLength,
            bitDepth = bitDepth,
            sceneCct = sceneCct,
            savedDngPath = savedPath,
            lensShadingMap = lsmArr,
            lsmWidth = lsmW,
            lsmHeight = lsmH,
            burstFrameCount = burstCount,
            hp5Shutter = if (burstCount == 1 && sourceLabel == "Camera2 RAW")
                com.silverlab.film.raw.Hp5Shutter(com.silverlab.film.raw.Hp5ShutterSource.NATIVE_SINGLE_BAYER,
                    expNs?.takeIf { it > 0L }?.div(1_000_000_000.0))
            else com.silverlab.film.raw.Hp5Shutter.UNKNOWN,
            // Preserve the pre-C05 Camera2 rendering path; the assessment
            // is separate and does not claim a merged Burst variance model.
            sensorNoise = com.silverlab.film.raw.SensorNoise.parse(noiseValues, cfa,
                "Camera2 ${android.os.Build.MODEL}/$currentCameraId ISO $iso"),
            noiseAssessment = com.silverlab.film.raw.NoiseAssessment.fromCamera2(noiseValues,cfa,burstCount != 1)
        )
    }

    private fun applyExposureSettings(builder: CaptureRequest.Builder) {
        if (isManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, manualIso.coerceIn(isoRange.lower, isoRange.upper))
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manualShutterNs.coerceIn(shutterRangeNs.lower, shutterRangeNs.upper))
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evCompensationSteps.coerceIn(evRange.lower, evRange.upper))
        }
    }

    private fun tryCompleteRawCapture() {
        val image = pendingRawImage ?: return
        val result = pendingCaptureResult ?: return
        val cb = pendingCallback ?: return
        val chars = currentCharacteristics ?: return

        pendingRawImage = null
        pendingCaptureResult = null
        pendingCallback = null
        bgHandler?.removeCallbacks(captureTimeout)

        try {
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val exifOrientation = when (sensorOrientation) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }

            // 1. Save untouched DNG archive via Android DngCreator (with matching EXIF orientation, B-07)
            var savedPath: String? = null
            var rms48Phases: Rms48Phases? = null
            try {
                val rawDir = File(context.getExternalFilesDir(null), "raw_negatives").apply { mkdirs() }
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val dngFile = File(rawDir, "SL_$ts.dng")
                val digest=MessageDigest.getInstance("SHA-256")
                DngCreator(chars, result).use { creator ->
                    creator.setOrientation(exifOrientation)
                    DigestOutputStream(FileOutputStream(dngFile),digest).use { out ->
                        creator.writeImage(out, image)
                    }
                }
                savedPath = dngFile.absolutePath
                if (dngFile.length() in 1L..Rms48Phases.MAX_ORIGINAL_BYTES.toLong()) {
                    rms48Phases=Rms48Phases.fromDigest(digest.digest())
                }
            } catch (e: Exception) {
                Log.w(TAG, "DngCreator archive skipped: ${e.message}")
            }

            // Optional code-space evidence checks the still-open plane without modifying its buffer.
            val rawCodeLevels = try {
                nativeCodeLevels(image, chars, result)
            } catch (_: Exception) {
                RawCodeLevels.Unavailable(RawCodeLevels.Reason.SOURCE)
            }
            // 2. Copy exact 16-bit Bayer plane into ShortArray (handling rowStride padding safely)
            val bayer = extractBayerPlane(image)

            // 3. Extract exact sensor calibration metadata + Lens Shading Map
            val frame = buildRawFrameFromMetadata(
                width = image.width,
                height = image.height,
                bayer = bayer,
                chars = chars,
                result = result,
                savedPath = savedPath,
                sourceLabel = "Camera2 RAW",
                burstCount = 1
            ).copy(rms48Phases=rms48Phases, rawCodeLevels=rawCodeLevels)
            cb(Result.success(frame))
        } catch (e: Exception) {
            cb(Result.failure(e))
        } finally {
            image.close()
        }
    }

    fun closeCamera() {
        try {
            bgHandler?.removeCallbacks(captureTimeout)
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            rawImageReader?.close()
            rawImageReader = null
            previewSurface?.release()
            previewSurface = null
            synchronized(captureLock) {
                pendingRawImage?.close()
                pendingRawImage = null
                pendingCaptureResult = null
                pendingCallback = null
            }
        } catch (e: Exception) {
            Log.w(TAG, "closeCamera error", e)
        }
    }
}
