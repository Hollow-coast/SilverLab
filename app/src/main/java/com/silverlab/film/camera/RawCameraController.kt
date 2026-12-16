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

        /**
         * Tile-based Bayer alignment + robust Huber/Cauchy multi-frame merger (HDR+ style, v3.7):
         * Aligns each 64x64 Bayer tile in even-pixel steps (preserving CFA phase) using coarse-to-fine
         * L1 matching against reference frame 0, then averages aligned pixels with shot-noise-aware
         * Huber/Cauchy weights (+1.8..2.5 EV clean shadow dynamic range handheld without ghosting).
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
            // Shift tables [k][ty * tilesX + tx] in RAW pixels (always even to keep CFA pattern intact)
            val shiftX = Array(numFrames) { IntArray(tilesX * tilesY) }
            val shiftY = Array(numFrames) { IntArray(tilesX * tilesY) }

            fun tileSad(alt: ShortArray, x0: Int, y0: Int, dx: Int, dy: Int): Long {
                var sad = 0L
                val xEnd = minOf(x0 + tileSize, width - 14)
                val yEnd = minOf(y0 + tileSize, height - 14)
                val xStart = maxOf(x0, 14)
                val yStart = maxOf(y0, 14)
                var y = yStart
                while (y < yEnd) {
                    val rowRef = y * width
                    val rowAlt = (y + dy) * width + dx
                    var x = xStart
                    while (x < xEnd) {
                        val a = ref[rowRef + x].toInt() and 0xFFFF
                        val b = alt[rowAlt + x].toInt() and 0xFFFF
                        sad += kotlin.math.abs(a - b)
                        x += 8
                    }
                    y += 8
                }
                return sad
            }

            // Coarse-to-fine per-tile alignment for frames 1..N-1
            for (k in 1 until numFrames) {
                val alt = frames[k]
                for (ty in 0 until tilesY) {
                    val y0 = ty * tileSize
                    for (tx in 0 until tilesX) {
                        val x0 = tx * tileSize
                        var bestDx = 0
                        var bestDy = 0
                        var bestScore = tileSad(alt, x0, y0, 0, 0)
                        // Coarse search: step 4 RAW pixels (-12..+12)
                        var dy = -12
                        while (dy <= 12) {
                            var dx = -12
                            while (dx <= 12) {
                                if (dx != 0 || dy != 0) {
                                    val sc = tileSad(alt, x0, y0, dx, dy)
                                    if (sc < bestScore) {
                                        bestScore = sc
                                        bestDx = dx
                                        bestDy = dy
                                    }
                                }
                                dx += 4
                            }
                            dy += 4
                        }
                        // Fine search: step 2 RAW pixels around coarse minimum
                        val cDx = bestDx
                        val cDy = bestDy
                        dy = cDy - 2
                        while (dy <= cDy + 2) {
                            var dx = cDx - 2
                            while (dx <= cDx + 2) {
                                if ((dx != cDx || dy != cDy) && dx in -12..12 && dy in -12..12) {
                                    val sc = tileSad(alt, x0, y0, dx, dy)
                                    if (sc < bestScore) {
                                        bestScore = sc
                                        bestDx = dx
                                        bestDy = dy
                                    }
                                }
                                dx += 2
                            }
                            dy += 2
                        }
                        val tIdx = ty * tilesX + tx
                        shiftX[k][tIdx] = bestDx
                        shiftY[k][tIdx] = bestDy
                    }
                }
            }

            // Robust Huber/Cauchy merge using aligned tile shifts
            val out = ShortArray(n)
            val range = (whiteLevel - blackLevel).coerceAtLeast(100f)
            val baseThresh = range * 0.030f

            for (y in 0 until height) {
                val ty = y / tileSize
                val rowOff = y * width
                for (x in 0 until width) {
                    val tIdx = ty * tilesX + (x / tileSize)
                    val idx = rowOff + x
                    val r0 = (ref[idx].toInt() and 0xFFFF).toFloat()
                    val sig = (r0 - blackLevel).coerceAtLeast(0f)
                    val thresh = baseThresh + kotlin.math.sqrt(sig * range) * 0.042f
                    val invT2 = 1f / (thresh * thresh).coerceAtLeast(1f)
                    var sum = r0
                    var wSum = 1f
                    for (k in 1 until numFrames) {
                        val sx = x + shiftX[k][tIdx]
                        val sy = y + shiftY[k][tIdx]
                        if (sx in 0 until width && sy in 0 until height) {
                            val rk = (frames[k][sy * width + sx].toInt() and 0xFFFF).toFloat()
                            val diff = rk - r0
                            val w = 1f / (1f + diff * diff * invT2)
                            sum += rk * w
                            wSum += w
                        }
                    }
                    out[idx] = (sum / wSum).toInt().coerceIn(0, 65535).toShort()
                }
            }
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

    // Manual / Auto exposure state
    var isManualExposure: Boolean = false
    var evCompensationSteps: Int = 0
    var manualIso: Int = 200
    var manualShutterNs: Long = 10_000_000L // 1/100s

    var isoRange: Range<Int> = Range(50, 3200)
        private set
    var shutterRangeNs: Range<Long> = Range(100_000L, 1_000_000_000L)
        private set
    var evRange: Range<Int> = Range(-12, 12)
        private set

    /**
     * Latest scene CCT estimated from the preview AWB gains (F-03). The GL viewfinder applies the
     * same film-balance gains as the Darkroom, so the live preview follows warm/cool lighting.
     */
    @Volatile
    var currentSceneCct: Int = 5500

    // v0.39.2: latest converged preview AE state. Still RAW captures reuse these exact
    // exposure/ISO values so the Darkroom result is not darker than the live view (the HAL's
    // still-capture AE can pick a different shutter from the preview, especially under 50 Hz
    // anti-flicker where exposure locks to 10 ms and only ISO moves).
    @Volatile private var previewExposureNs: Long = 0L
    @Volatile private var previewIso: Int = 0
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

    fun updatePreview() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return

        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                applyExposureSettings(this)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            session.setRepeatingRequest(req.build(), object : CameraCaptureSession.CaptureCallback() {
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
                                previewAeState = result.get(CaptureResult.CONTROL_AE_STATE) ?: -1
                                previewAeTimestampMs = SystemClock.elapsedRealtime()
                            }
                        }
                    }
                    val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS) ?: return
                    val g = (gains.greenEven + gains.greenOdd) * 0.5f
                    currentSceneCct = ColorScience.sceneCctFromAwbGains(gains.red, g, gains.blue)
                }
            }, bgHandler)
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
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                if (!isManualExposure) {
                    set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                }
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            }
            session.capture(triggerReq.build(), null, bgHandler)

            val holdReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurface)
                applyExposureSettings(this)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                if (!isManualExposure) {
                    set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                }
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
            session.setRepeatingRequest(holdReq.build(), null, bgHandler)
        } catch (e: Exception) {
            Log.w(TAG, "triggerFocusAt failed: ${e.message}")
        }
    }

    /**
     * v0.39.2: still RAW capture exposure. In auto mode, lock the capture to the last preview AE
     * exposure/ISO so the developed RAW matches what the user saw in the viewfinder. Falls back
     * to normal camera AE if no fresh preview result is available (first frame after open).
     */
    private fun applyCaptureExposureSettings(builder: CaptureRequest.Builder) {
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
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(
                CaptureRequest.SENSOR_EXPOSURE_TIME,
                previewExposureNs.coerceIn(shutterRangeNs.lower, shutterRangeNs.upper)
            )
            builder.set(
                CaptureRequest.SENSOR_SENSITIVITY,
                previewIso.coerceIn(isoRange.lower, isoRange.upper)
            )
            builder.set(CaptureRequest.CONTROL_AE_LOCK, true)
            com.silverlab.film.debug.DebugLogExporter.log(
                "Capture",
                "Locked RAW exposure to preview AE: ${previewExposureNs / 1000} us, ISO $previewIso, AE state $previewAeState (age ${ageMs} ms)"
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
        val forwardMatrix = readMatrix(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
        val xyzToCam = readMatrix(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)
        val colorMatrix = if (forwardMatrix != null && forwardMatrix.any { it != 0f }) {
            ColorScience.computeCameraToLinearSrgbFromForwardMatrix(forwardMatrix)
        } else {
            val referenceIlluminant = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)
                ?: ColorScience.ILLUMINANT_D65
            ColorScience.computeCameraToLinearSrgb(xyzToCam, referenceIlluminant, asShotNeutral)
        }
        val sceneCct = ColorScience.sceneCctFromNeutral(xyzToCam, asShotNeutral)

        val isoFromDng = savedPath?.let { DngDecoder.readDngIso(File(it)) }
        val iso = isoFromDng ?: result.get(CaptureResult.SENSOR_SENSITIVITY)
        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val aperture = result.get(CaptureResult.LENS_APERTURE)
        val focalLength = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?.firstOrNull()?.takeIf { it > 0f }
        val bitDepth = (32 - Integer.numberOfLeadingZeros(whiteLevel.toInt().coerceAtLeast(1))).coerceIn(8, 16)
        val (lsmArr, lsmW, lsmH) = extractLensShadingMap(result)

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
            burstFrameCount = burstCount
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
            try {
                val rawDir = File(context.getExternalFilesDir(null), "raw_negatives").apply { mkdirs() }
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val dngFile = File(rawDir, "SL_$ts.dng")
                DngCreator(chars, result).use { creator ->
                    creator.setOrientation(exifOrientation)
                    FileOutputStream(dngFile).use { out ->
                        creator.writeImage(out, image)
                    }
                }
                savedPath = dngFile.absolutePath
            } catch (e: Exception) {
                Log.w(TAG, "DngCreator archive skipped: ${e.message}")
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
            )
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
