package com.silverlab.film

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.silverlab.film.camera.RawCameraController
import com.silverlab.film.engine.FilmGpuEngine
import com.silverlab.film.engine.FilmProfileRepository
import com.silverlab.film.engine.LatentProfileRepository
import com.silverlab.film.engine.Lut3DRepository
import com.silverlab.film.engine.PaperLutRepository
import com.silverlab.film.engine.FilmStocks
import com.silverlab.film.engine.LabRecipes
import com.silverlab.film.engine.ScannerProfiles
import com.silverlab.film.raw.DngDecoder
import com.silverlab.film.raw.RawFrame
import com.silverlab.film.storage.FilmRollManager
import com.silverlab.film.storage.GalleryExporter
import com.silverlab.film.ui.CameraScreen
import com.silverlab.film.ui.DarkroomScreen
import com.silverlab.film.ui.RollArchiveScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Metadata needed to append a freshly captured DNG to the current film roll once its preview exists. */
private data class PendingExposure(
    val dngPath: String,
    val stockId: String,
    val stockName: String,
    val scannerId: String,
    val iso: Int?,
    val exposureTimeNs: Long?,
    val width: Int,
    val height: Int
)

class MainActivity : ComponentActivity() {
    private val glDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SilverLab-GL").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val gpuEngine = FilmGpuEngine()

    /** v3.8: Hardware volume-button shutter hook (active only on the live camera screen). */
    @Volatile
    var volumeShutterHandler: (() -> Boolean)? = null

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event?.repeatCount == 0) {
                val handled = volumeShutterHandler?.invoke() == true
                if (handled) return true
            } else if (volumeShutterHandler != null) {
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val tier = com.silverlab.film.engine.DeviceTier.detect(applicationContext)
        com.silverlab.film.engine.VulkanComputeBridge.probe()
        com.silverlab.film.debug.DebugLogExporter.log("App", "Start SilverLab 0.39.2 — ${com.silverlab.film.engine.DeviceTier.summary()} | ${com.silverlab.film.engine.VulkanComputeBridge.summary}")
        FilmProfileRepository.init(applicationContext)
        PaperLutRepository.init(applicationContext)
        Lut3DRepository.init(applicationContext)
        LatentProfileRepository.init(applicationContext)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                var showSplash by remember { mutableStateOf(true) }
                Box(modifier = Modifier.fillMaxSize()) {
                    SilverLabApp(
                        activity = this@MainActivity,
                        gpuEngine = gpuEngine,
                        glDispatcher = glDispatcher
                    )
                    if (showSplash) {
                        com.silverlab.film.ui.SilverLabSplashOverlay(
                            onFinished = { showSplash = false }
                        )
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        glDispatcher.executor.execute {
            gpuEngine.release()
        }
        glDispatcher.close()
    }
}

/** Computes aspect-preserving viewport dimensions for the Grain Microscope crop (fixes vertical squishing). */
private fun microscopeViewportSize(frame: RawFrame, maxSide: Int): Pair<Int, Int> {
    val rotated = frame.rotationDegrees == 90 || frame.rotationDegrees == 270
    val srcW = (if (rotated) frame.height else frame.width).coerceAtLeast(1)
    val srcH = (if (rotated) frame.width else frame.height).coerceAtLeast(1)
    return if (srcW >= srcH) {
        maxSide to ((maxSide.toFloat() * srcH / srcW).toInt().coerceAtLeast(64))
    } else {
        ((maxSide.toFloat() * srcW / srcH).toInt().coerceAtLeast(64)) to maxSide
    }
}

@Composable
private fun SilverLabApp(
    activity: ComponentActivity,
    gpuEngine: FilmGpuEngine,
    glDispatcher: kotlinx.coroutines.CoroutineDispatcher
) {
    val scope = rememberCoroutineScope()
    val cameraController = remember { RawCameraController(activity) }
    val rollManager = remember { FilmRollManager(activity) }
    // v0.39.2: persist the hidden RAW-to-liveview exposure match per captured DNG path so a roll
    // reopened from the archive keeps the same brightness as the original capture.
    val autoEvPrefs = remember { activity.getSharedPreferences("silverlab_prefs", android.content.Context.MODE_PRIVATE) }
    val renderEpoch = remember { AtomicInteger(0) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    var activeRecipeId by remember { mutableStateOf<String?>(LabRecipes.PORTRA_DAYLIGHT_GOLD.id) }
    var devSettings by remember { mutableStateOf(LabRecipes.PORTRA_DAYLIGHT_GOLD.settings) }
    var filmRolls by remember { mutableStateOf(rollManager.loadRolls(devSettings.stock.id)) }
    var showRollArchive by remember { mutableStateOf(false) }

    var currentRawFrame by remember { mutableStateOf<RawFrame?>(null) }
    var developedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var developedTargetViewport by remember { mutableIntStateOf(0) }
    // True when developedBitmap is the settled high-sample render for the current settings.
    var developedIsFinal by remember { mutableStateOf(false) }
    var pendingExposure by remember { mutableStateOf<PendingExposure?>(null) }

    var microscopeZoom by remember { mutableIntStateOf(1) }
    var microscopeCenter by remember { mutableStateOf(Offset(0.5f, 0.5f)) }

    // HQ multi-sample 3D grain render is opt-in: the fast 2-ray preview settles immediately and
    // the heavy full-resolution render only runs when the user switches it on or exports.
    var auto3dMonteCarlo by remember { mutableStateOf(false) }
    var manual3dTrigger by remember { mutableIntStateOf(0) }
    var is3dComplete by remember { mutableStateOf(false) }
    var crystalsBillions by remember { mutableFloatStateOf(0f) }
    var monteCarloProgress by remember { mutableStateOf<Int?>(null) }

    var isCapturingOrLoading by remember { mutableStateOf(false) }
    // v0.39.2 audit fix: hoisted out of the camera branch so opening the Darkroom (activeFrame != null)
    // no longer discards the BURST 6x toggle; it now persists across capture -> develop -> export -> back.
    var burstModeEnabled by remember { mutableStateOf(false) }
    var isDeveloping by remember { mutableStateOf(false) }
    var lastDevelopMs by remember { mutableLongStateOf(0L) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var saveStatus by remember { mutableStateOf<String?>(null) }

    val dngPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isCapturingOrLoading = true
        errorMessage = null
        scope.launch {
            try {
                val decoded = withContext(Dispatchers.IO) {
                    DngDecoder.decodeFromUri(activity, uri)
                }
                val savedAutoEv = decoded.savedDngPath?.let { autoEvPrefs.getFloat("auto_ev_$it", 0f) } ?: 0f
                val frame = if (savedAutoEv != 0f) decoded.copy(autoExposureEv = savedAutoEv) else decoded
                microscopeZoom = 1
                microscopeCenter = Offset(0.5f, 0.5f)
                is3dComplete = false
                developedIsFinal = false
                developedBitmap = null
                developedTargetViewport = 0
                currentRawFrame = frame
            } catch (e: Exception) {
                errorMessage = "Import error: ${e.message}"
            } finally {
                isCapturingOrLoading = false
            }
        }
    }

    // Two-Stage Progressive Darkroom Pipeline:
    //  1) Immediate 2-ray preview at an interactive working resolution (<= 2048 px on the long
    //     side) so the full-resolution RGBA16F working set is not held while dragging sliders
    //     (F-08: a 4096 px raw needs two ~134 MB RGBA16F buffers).
    //  2) Optional high-sample 3D Boolean Poisson render (16 rays full frame / 24 rays microscope)
    //     at full 4096 working resolution, started after a 320 ms settle delay when auto HQ mode is
    //     enabled or explicitly requested for export.
    val tier = com.silverlab.film.engine.DeviceTier.current
    val previewMaxDim = tier.previewMaxDim
    var showOriginalRaw by remember { mutableStateOf(false) }
    LaunchedEffect(currentRawFrame) { showOriginalRaw = false }
    LaunchedEffect(currentRawFrame, devSettings, microscopeZoom, microscopeCenter, auto3dMonteCarlo, manual3dTrigger, showOriginalRaw) {
        val frame = currentRawFrame ?: return@LaunchedEffect
        val myEpoch = renderEpoch.incrementAndGet()

        isDeveloping = true
        is3dComplete = false
        developedIsFinal = false
        monteCarloProgress = null
        saveStatus = null
        delay(16)

        try {
            if (showOriginalRaw) {
                val t0 = System.nanoTime()
                val rawBmp = withContext(glDispatcher) {
                    if (microscopeZoom > 1) {
                        val span = 1.0f / microscopeZoom.toFloat()
                        val minX = (microscopeCenter.x - span * 0.5f).coerceIn(0f, 1f - span)
                        val minY = (microscopeCenter.y - span * 0.5f).coerceIn(0f, 1f - span)
                        val (vpW, vpH) = microscopeViewportSize(frame, 1000)
                        gpuEngine.renderRawOriginal(
                            frame = frame,
                            maxDimension = previewMaxDim,
                            cropUvRect = floatArrayOf(minX, minY, span, span),
                            targetViewportWidth = vpW,
                            targetViewportHeight = vpH
                        )
                    } else {
                        gpuEngine.renderRawOriginal(frame = frame, maxDimension = previewMaxDim)
                    }
                }
                if (renderEpoch.get() == myEpoch && rawBmp != null) {
                    lastDevelopMs = (System.nanoTime() - t0) / 1_000_000L
                    developedBitmap = rawBmp
                    errorMessage = null
                }
                return@LaunchedEffect
            }

            // Stage 1: fast interactive preview (6 rays on HIGH / 4 on MID / 2 on LOW)
            val previewRays = when (tier) {
                com.silverlab.film.engine.DeviceTier.HIGH -> 6
                com.silverlab.film.engine.DeviceTier.MID -> 4
                com.silverlab.film.engine.DeviceTier.LOW -> 2
            }
            val t0 = System.nanoTime()
            val fastRes = withContext(glDispatcher) {
                if (microscopeZoom > 1) {
                    val span = 1.0f / microscopeZoom.toFloat()
                    val minX = (microscopeCenter.x - span * 0.5f).coerceIn(0f, 1f - span)
                    val minY = (microscopeCenter.y - span * 0.5f).coerceIn(0f, 1f - span)
                    val (vpW, vpH) = microscopeViewportSize(frame, 1000)
                    gpuEngine.develop(
                        frame = frame,
                        settings = devSettings,
                        maxDimension = previewMaxDim,
                        cropUvRect = floatArrayOf(minX, minY, span, span),
                        targetViewportWidth = vpW,
                        targetViewportHeight = vpH,
                        monteCarloRays = previewRays,
                        isCancelled = { renderEpoch.get() != myEpoch }
                    )
                } else {
                    gpuEngine.develop(
                        frame = frame,
                        settings = devSettings,
                        maxDimension = previewMaxDim,
                        monteCarloRays = previewRays,
                        isCancelled = { renderEpoch.get() != myEpoch }
                    )
                }
            }

            if (renderEpoch.get() != myEpoch) return@LaunchedEffect
            if (fastRes != null) {
                lastDevelopMs = (System.nanoTime() - t0) / 1_000_000L
                developedBitmap = fastRes.bitmap
                crystalsBillions = fastRes.crystalEvaluationsBillions
                errorMessage = null
            }

            // Stage 2: opt-in high-sample render after the sliders settle
            if (auto3dMonteCarlo) {
                isDeveloping = false
                delay(320)
                if (renderEpoch.get() != myEpoch) return@LaunchedEffect

                isDeveloping = true
                monteCarloProgress = 0
                val tMc = System.nanoTime()
                val mcRes = withContext(glDispatcher) {
                    if (microscopeZoom > 1) {
                        val span = 1.0f / microscopeZoom.toFloat()
                        val minX = (microscopeCenter.x - span * 0.5f).coerceIn(0f, 1f - span)
                        val minY = (microscopeCenter.y - span * 0.5f).coerceIn(0f, 1f - span)
                        val (vpW, vpH) = microscopeViewportSize(frame, 1400)
                        gpuEngine.develop(
                            frame = frame,
                            settings = devSettings,
                            maxDimension = tier.exportMaxDim,
                            cropUvRect = floatArrayOf(minX, minY, span, span),
                            targetViewportWidth = vpW,
                            targetViewportHeight = vpH,
                            monteCarloRays = minOf(24, tier.hqMonteCarloRays + 6),
                            isCancelled = { renderEpoch.get() != myEpoch },
                            onProgress = { pct, partialBmp, doneB ->
                                activity.runOnUiThread {
                                    if (renderEpoch.get() == myEpoch) {
                                        monteCarloProgress = pct
                                        crystalsBillions = doneB
                                        if (partialBmp != null) developedBitmap = partialBmp
                                    }
                                }
                            }
                        )
                    } else {
                        val useVk = devSettings.ultraLabVulkan && com.silverlab.film.engine.VulkanComputeBridge.isAvailable
                        val rays = if (useVk) {
                            com.silverlab.film.engine.VulkanComputeBridge.thermalSafeRayCount(activity)
                        } else {
                            tier.hqMonteCarloRays
                        }
                        gpuEngine.develop(
                            frame = frame,
                            settings = devSettings,
                            maxDimension = tier.exportMaxDim,
                            monteCarloRays = rays,
                            useVulkanUltraLab = useVk,
                            isCancelled = { renderEpoch.get() != myEpoch },
                            onProgress = { pct, partialBmp, doneB ->
                                activity.runOnUiThread {
                                    if (renderEpoch.get() == myEpoch) {
                                        monteCarloProgress = pct
                                        crystalsBillions = doneB
                                        if (partialBmp != null) developedBitmap = partialBmp
                                    }
                                }
                            }
                        )
                    }
                }

                if (renderEpoch.get() == myEpoch && mcRes != null) {
                    lastDevelopMs = (System.nanoTime() - tMc) / 1_000_000L
                    developedBitmap = mcRes.bitmap
                    developedTargetViewport = if (microscopeZoom > 1) 1400 else 0
                    crystalsBillions = mcRes.crystalEvaluationsBillions
                    is3dComplete = true
                    developedIsFinal = true
                }
            }
        } catch (e: Exception) {
            com.silverlab.film.debug.DebugLogExporter.logError("GPU", "Darkroom develop error", e)
            if (renderEpoch.get() == myEpoch) {
                errorMessage = "GPU engine error: ${e.message}"
            }
        } finally {
            if (renderEpoch.get() == myEpoch) {
                monteCarloProgress = null
                isDeveloping = false
            }
        }
    }

    // Auto-dismiss the "Saved: ..." toast banner after 3.5 seconds so it never stays stuck on screen
    LaunchedEffect(saveStatus) {
        if (saveStatus != null) {
            delay(3500)
            saveStatus = null
        }
    }

    // Record the roll thumbnail from the already developed preview instead of running a second GPU pass.
    LaunchedEffect(developedBitmap, pendingExposure) {
        val pending = pendingExposure
        val bmp = developedBitmap
        if (pending != null && bmp != null) {
            pendingExposure = null
            try {
                val updated = withContext(Dispatchers.IO) {
                    rollManager.recordExposure(
                        dngPath = pending.dngPath,
                        previewBitmap = bmp,
                        stockId = pending.stockId,
                        stockName = pending.stockName,
                        scannerId = pending.scannerId,
                        iso = pending.iso,
                        exposureTimeNs = pending.exposureTimeNs,
                        width = pending.width,
                        height = pending.height
                    )
                }
                filmRolls = updated
            } catch (_: Exception) {
                // Archive bookkeeping must never break the capture flow
            }
        }
    }

    val activeFrame = currentRawFrame
    if (activeFrame != null) {
        DarkroomScreen(
            rawFrame = activeFrame,
            developedBitmap = developedBitmap,
            settings = devSettings,
            activeRecipeId = activeRecipeId,
            microscopeZoom = microscopeZoom,
            microscopeCenter = microscopeCenter,
            auto3dMonteCarlo = auto3dMonteCarlo,
            is3dComplete = is3dComplete,
            crystalsBillions = crystalsBillions,
            monteCarloProgress = monteCarloProgress,
            isDeveloping = isDeveloping,
            lastDevelopTimeMs = lastDevelopMs,
            saveStatus = saveStatus,
            onDismissSaveStatus = { saveStatus = null },
            errorMessage = errorMessage,
            onDismissError = { errorMessage = null },
            onToggleAuto3d = { auto3dMonteCarlo = !auto3dMonteCarlo },
            onSelectRecipe = { recipe ->
                activeRecipeId = recipe.id
                devSettings = recipe.settings.copy(viewAsNegative = devSettings.viewAsNegative)
            },
            onSettingsChange = { newSettings ->
                activeRecipeId = null
                devSettings = newSettings
            },
            onMicroscopeChange = { z, center ->
                microscopeZoom = z
                microscopeCenter = center
            },
            onTrigger3dNow = { manual3dTrigger++ },
            showOriginalRaw = showOriginalRaw,
            onToggleOriginalRaw = { showOriginalRaw = !showOriginalRaw },
            onSaveToGallery = {
                scope.launch {
                    saveStatus = null
                    errorMessage = null
                    try {
                        var bitmapToSave: Bitmap? = null
                        var samplesB = 0f
                        val existing = developedBitmap
                        val isCrop = microscopeZoom > 1
                        val cropZoom = microscopeZoom
                        val cropCenter = microscopeCenter
                        val cropUvRect = if (isCrop) {
                            val span = 1.0f / cropZoom.toFloat()
                            floatArrayOf(
                                (cropCenter.x - span * 0.5f).coerceIn(0f, 1f - span),
                                (cropCenter.y - span * 0.5f).coerceIn(0f, 1f - span),
                                span,
                                span
                            )
                        } else null
                        val expectedViewport = if (isCrop) 1400 else 0
                        val (cropVpW, cropVpH) = if (isCrop) microscopeViewportSize(activeFrame, 1400) else (0 to 0)
                        val settlingSamples = if (isCrop) 24 else 16
                        if (developedIsFinal && existing != null &&
                            (!isCrop || developedTargetViewport == expectedViewport)) {
                            // Final high-sample frame for these exact settings is already on screen
                            // (including an HQ microscope crop rendered with its cropUvRect).
                            bitmapToSave = existing
                            samplesB = crystalsBillions
                        } else {
                            val myEpoch = renderEpoch.incrementAndGet()
                            isDeveloping = true
                            monteCarloProgress = 0
                            try {
                                val t0 = System.nanoTime()
                                val hiRes = withContext(glDispatcher) {
                                    val useVk = !isCrop && devSettings.ultraLabVulkan &&
                                        com.silverlab.film.engine.VulkanComputeBridge.isAvailable
                                    val exportRays = if (useVk) {
                                        com.silverlab.film.engine.VulkanComputeBridge.thermalSafeRayCount(activity)
                                    } else {
                                        settlingSamples
                                    }
                                    gpuEngine.develop(
                                        frame = activeFrame,
                                        settings = devSettings,
                                        maxDimension = 4096,
                                        cropUvRect = cropUvRect ?: floatArrayOf(0f, 0f, 1f, 1f),
                                        targetViewportWidth = cropVpW,
                                        targetViewportHeight = cropVpH,
                                        monteCarloRays = exportRays,
                                        useVulkanUltraLab = useVk,
                                        isCancelled = { renderEpoch.get() != myEpoch },
                                        onProgress = { pct, _, doneB ->
                                            activity.runOnUiThread {
                                                if (renderEpoch.get() == myEpoch) {
                                                    monteCarloProgress = pct
                                                    crystalsBillions = doneB
                                                }
                                            }
                                        }
                                    )
                                } ?: throw IllegalStateException("Cancelled")

                                if (renderEpoch.get() == myEpoch) {
                                    lastDevelopMs = (System.nanoTime() - t0) / 1_000_000L
                                    // F-09: only replace the on-screen developed bitmap for the
                                    // full-frame non-crop export. A microscope export renders its
                                    // own cropped HQ frame and must not overwrite the live view.
                                    if (!isCrop) {
                                        developedBitmap = hiRes.bitmap
                                        developedTargetViewport = 0
                                        crystalsBillions = hiRes.crystalEvaluationsBillions
                                        is3dComplete = true
                                        developedIsFinal = true
                                    }
                                }
                                bitmapToSave = hiRes.bitmap
                                samplesB = hiRes.crystalEvaluationsBillions
                            } finally {
                                monteCarloProgress = null
                                isDeveloping = false
                            }
                        }

                        val bmp = bitmapToSave ?: throw IllegalStateException("No frame to export")
                        val filename = withContext(Dispatchers.IO) {
                            GalleryExporter.saveToGallery(
                                context = activity,
                                bitmap = bmp,
                                stockId = "${devSettings.stock.id}_${devSettings.scanner.id}",
                                isNegative = devSettings.viewAsNegative,
                                description = "${devSettings.stock.name} | ${devSettings.scanner.name} | ${devSettings.stock.process}" +
                                    if (isCrop) " | microscope ${cropZoom}x" else "",
                                iso = activeFrame.iso,
                                exposureTimeNs = activeFrame.exposureTimeNs,
                                fNumber = activeFrame.apertureFNumber,
                                focalLengthMm = activeFrame.focalLengthMm,
                                ultraHdr = devSettings.ultraHdrEnabled,
                                isSlideOrHalationStock = devSettings.stock.isReversal || devSettings.stock.id == "cinestill_800t"
                            )
                        }
                        saveStatus = com.silverlab.film.ui.AppStrings.savedMsg(samplesB, filename)
                    } catch (e: Exception) {
                        saveStatus = "Save failed: ${e.message}"
                    }
                }
            },
            onBack = {
                renderEpoch.incrementAndGet()
                currentRawFrame = null
                developedBitmap = null
                developedTargetViewport = 0
                developedIsFinal = false
                microscopeZoom = 1
                is3dComplete = false
                saveStatus = null
                errorMessage = null
                // F-08: drop the frame-sized GPU buffers and cached RawFrame as soon as the
                // Darkroom closes; the next capture re-uploads what it needs.
                scope.launch {
                    withContext(glDispatcher) {
                        try { gpuEngine.releaseFrameCache() } catch (_: Exception) {}
                    }
                }
            }
        )
    } else if (showRollArchive) {
        RollArchiveScreen(
            rolls = filmRolls,
            activeStockName = devSettings.stock.name,
            onStartNewRoll = {
                filmRolls = rollManager.startNewRoll(devSettings.stock.id, devSettings.stock.name)
            },
            onClearArchive = {
                scope.launch {
                    filmRolls = withContext(Dispatchers.IO) {
                        rollManager.clearArchive(devSettings.stock.id, devSettings.stock.name)
                    }
                }
            },
            onOpenExposure = { exp ->
                isCapturingOrLoading = true
                showRollArchive = false
                scope.launch {
                    try {
                        val decoded = withContext(Dispatchers.IO) {
                            DngDecoder.decodeFromFile(File(exp.dngPath))
                        }
                        val savedAutoEv = autoEvPrefs.getFloat("auto_ev_${exp.dngPath}", 0f)
                        val frame = if (savedAutoEv != 0f) decoded.copy(autoExposureEv = savedAutoEv) else decoded
                        activeRecipeId = null
                        devSettings = devSettings.copy(
                            stock = FilmStocks.byId(exp.stockId),
                            scanner = ScannerProfiles.byId(exp.scannerId)
                        )
                        microscopeZoom = 1
                        microscopeCenter = Offset(0.5f, 0.5f)
                        developedIsFinal = false
                        developedBitmap = null
                        currentRawFrame = frame
                    } catch (e: Exception) {
                        errorMessage = "Failed to reopen DNG: ${e.message}"
                    } finally {
                        isCapturingOrLoading = false
                    }
                }
            },
            onBack = { showRollArchive = false }
        )
    } else if (!hasCameraPermission) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0B0D))
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = "SILVERLAB 0.39.2",
                    color = Color(0xFFE88D4F),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 22.sp,
                    letterSpacing = 3.sp
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    text = com.silverlab.film.ui.AppStrings.grantCameraDesc,
                    color = Color(0xFFB0B0BC),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(22.dp))
                Button(
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE88D4F))
                ) {
                    Text(com.silverlab.film.ui.AppStrings.grantCameraBtn, color = Color.Black, fontFamily = FontFamily.Monospace)
                }
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = { dngPicker.launch(arrayOf("image/*", "*/*")) }
                ) {
                    Text(com.silverlab.film.ui.AppStrings.orImportDng, color = Color.White, fontFamily = FontFamily.Monospace)
                }
            }
        }
    } else {
        var isRussianUi by remember { mutableStateOf(com.silverlab.film.ui.AppStrings.isRussian) }

        val performCapture: () -> Unit = {
            if (!isCapturingOrLoading) {
                isCapturingOrLoading = true
                errorMessage = null
                val onCaptured: (Result<RawFrame>) -> Unit = { result ->
                    activity.runOnUiThread {
                        result.onSuccess { rawFrame ->
                            // v0.39.2: match Darkroom exposure to the live film preview median.
                            // Camera OES preview is brightened by ISP tone mapping while RAW is dark;
                            // estimate the hidden EV offset needed so F(raw * 2^ev) ~= preview luma.
                            val previewMed = cameraController.capturedPreviewMedianSrgb
                            val previewAge = cameraController.capturedPreviewAgeMs
                            val autoEv = if (!cameraController.isManualExposure && previewMed > 0.15f && previewAge in 0..2500) {
                                val rawMed = com.silverlab.film.engine.ExposureMatcher.rawMedianLinearLuma(rawFrame)
                                val ev = com.silverlab.film.engine.ExposureMatcher.estimateAutoExposureEv(
                                    previewMedianSrgb = previewMed,
                                    rawMedianLinear = rawMed,
                                    settings = devSettings,
                                    sceneCct = rawFrame.sceneCct,
                                    profile = com.silverlab.film.engine.FilmProfileRepository.profileFor(devSettings.stock)
                                )
                                com.silverlab.film.debug.DebugLogExporter.log(
                                    "Capture",
                                    "Live preview median %.3f, RAW linear median %.4f -> auto exposure %+.2f EV (age ${previewAge} ms; white=${rawFrame.whiteLevel}, black=${rawFrame.blackLevel.toList()}, wb=${rawFrame.wbGains.toList()}, cm=${rawFrame.colorMatrix.toList()}, center=${rawFrame.bayerData?.getOrNull((rawFrame.height / 2) * rawFrame.width + rawFrame.width / 2)})".format(previewMed, rawMed, ev)
                                )
                                if (ev > 0f) ev else 0f
                            } else {
                                com.silverlab.film.debug.DebugLogExporter.log(
                                    "Capture",
                                    "Auto exposure match skipped (manual=${cameraController.isManualExposure}, previewMedian=$previewMed, age=${previewAge} ms)"
                                )
                                0f
                            }
                            val matchedFrame = if (autoEv != 0f) rawFrame.copy(autoExposureEv = autoEv) else rawFrame
                            microscopeZoom = 1
                            microscopeCenter = Offset(0.5f, 0.5f)
                            is3dComplete = false
                            developedIsFinal = false
                            developedBitmap = null
                            developedTargetViewport = 0
                            currentRawFrame = matchedFrame
                            isCapturingOrLoading = false

                            val dngPath = matchedFrame.savedDngPath
                            if (dngPath != null) {
                                autoEvPrefs.edit().putFloat("auto_ev_$dngPath", autoEv).apply()
                                pendingExposure = PendingExposure(
                                    dngPath = dngPath,
                                    stockId = devSettings.stock.id,
                                    stockName = devSettings.stock.name,
                                    scannerId = devSettings.scanner.id,
                                    iso = matchedFrame.iso,
                                    exposureTimeNs = matchedFrame.exposureTimeNs,
                                    width = matchedFrame.width,
                                    height = matchedFrame.height
                                )
                            }
                        }.onFailure { err ->
                            isCapturingOrLoading = false
                            errorMessage = "Capture failed: ${err.message}"
                        }
                    }
                }
                if (burstModeEnabled) {
                    val burstCount = com.silverlab.film.engine.DeviceTier.current.recommendedBurstFrames
                    com.silverlab.film.debug.DebugLogExporter.log("Capture", "Starting Burst ${burstCount}x RAW")
                    cameraController.captureBurstRawPhoto(frameCount = burstCount, onResult = onCaptured)
                } else {
                    com.silverlab.film.debug.DebugLogExporter.log("Capture", "Starting 1x RAW")
                    cameraController.captureRawPhoto(onCaptured)
                }
            }
        }

        // Bind hardware volume up/down buttons to shutter while live camera is open
        DisposableEffect(burstModeEnabled, isCapturingOrLoading) {
            val mainAct = activity as? MainActivity
            mainAct?.volumeShutterHandler = {
                performCapture()
                true
            }
            onDispose {
                mainAct?.volumeShutterHandler = null
            }
        }

        CameraScreen(
            cameraController = cameraController,
            devSettings = devSettings,
            activeRecipeId = activeRecipeId,
            activeRoll = filmRolls.firstOrNull(),
            isCapturing = isCapturingOrLoading,
            burstMode = burstModeEnabled,
            onToggleBurst = { burstModeEnabled = !burstModeEnabled },
            isRussian = isRussianUi,
            onToggleLanguage = {
                isRussianUi = !isRussianUi
                com.silverlab.film.ui.AppStrings.isRussian = isRussianUi
            },
            errorMessage = errorMessage,
            onSelectRecipe = { recipe ->
                activeRecipeId = recipe.id
                devSettings = recipe.settings
            },
            onSelectStock = { stock ->
                activeRecipeId = null
                devSettings = devSettings.copy(stock = stock)
            },
            onSelectScanner = { sc ->
                activeRecipeId = null
                devSettings = devSettings.copy(scanner = sc)
            },
            onOpenRolls = { showRollArchive = true },
            onCaptureRaw = performCapture,
            onImportDng = {
                dngPicker.launch(arrayOf("image/*", "*/*"))
            }
        )
    }
}
