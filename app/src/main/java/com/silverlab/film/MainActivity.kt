package com.silverlab.film

import androidx.compose.runtime.saveable.rememberSaveable
import com.silverlab.film.storage.CustomRecipeStore
import com.silverlab.film.storage.RecipeCodec
import com.silverlab.film.ui.CustomRecipePanel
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
import com.silverlab.film.engine.HiBitExportException
import com.silverlab.film.engine.effectiveGrainMode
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
import com.silverlab.film.storage.LatestDocumentImport
import com.silverlab.film.storage.NegativeFiles
import com.silverlab.film.storage.NegativePreview
import com.silverlab.film.ui.CameraScreen
import com.silverlab.film.ui.DarkroomScreen
import com.silverlab.film.ui.NegativeViewer
import com.silverlab.film.ui.AppStrings
import com.silverlab.film.ui.RollArchiveScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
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

private sealed interface ImportedDocument {
    data class Raw(val frame: RawFrame) : ImportedDocument
    data class Negative(val preview: NegativePreview) : ImportedDocument
}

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
        com.silverlab.film.debug.DebugLogExporter.log("App", "Start SilverLab 0.42.0 — ${com.silverlab.film.engine.DeviceTier.summary()} | ${com.silverlab.film.engine.VulkanComputeBridge.summary}")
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
    val customRecipes = remember {
        val luts = Lut3DRepository.availableEntries().map { it.id } + LatentProfileRepository.availableProfileIds().map { "latent:" + it }
        CustomRecipeStore(java.io.File(activity.filesDir, "my-recipes"), RecipeCodec(luts.toSet()))
    }
    var myRecipesOpen by rememberSaveable { mutableStateOf(false) }
    var customName by remember { mutableStateOf<String?>(null) }
    var filmRolls by remember { mutableStateOf(rollManager.loadRolls(devSettings.stock.id)) }
    var showRollArchive by remember { mutableStateOf(false) }
    var rollExportStatus by remember { mutableStateOf<String?>(null) }

    var currentRawFrame by remember { mutableStateOf<RawFrame?>(null) }
    // Imported EXIF may be user-confirmed for this frame only. Never put this in a recipe.
    var hp5AssumedSeconds by remember(currentRawFrame) { mutableStateOf<Double?>(null) }
    var developedBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var developedTargetViewport by remember { mutableIntStateOf(0) }
    // True when developedBitmap is the settled high-sample render for the current settings.
    var developedIsFinal by remember { mutableStateOf(false) }
    var pendingExposure by remember { mutableStateOf<PendingExposure?>(null) }

    var microscopeZoom by remember { mutableIntStateOf(1) }
    var microscopeCenter by remember { mutableStateOf(Offset(0.5f, 0.5f)) }

    // HQ multi-sample 3D grain render is opt-in: fast interactive preview settles immediately and
    // the heavy full-resolution HQ pass only runs when explicitly triggered, when HQ-specific
    // parameters (grain, halation, film gate, Vulkan toggle, microscope) change while HQ is ON,
    // or on gallery export — never on every film/recipe/scanner/exposure change.
    var auto3dMonteCarlo by remember { mutableStateOf(false) }
    var manual3dTrigger by remember { mutableIntStateOf(0) }
    var lastHqParamKey by remember { mutableStateOf<Any?>(null) }
    var lastHqAutoEnabled by remember { mutableStateOf(false) }
    var lastHqManualTrigger by remember { mutableIntStateOf(0) }
    var lastExportRays by remember { mutableIntStateOf(0) }
    var is3dComplete by remember { mutableStateOf(false) }
    var crystalsBillions by remember { mutableFloatStateOf(0f) }
    var monteCarloProgress by remember { mutableStateOf<Int?>(null) }

    var cameraOrRollBusy by remember { mutableStateOf(false) }
    var filesImportBusy by remember { mutableStateOf(false) }
    val isCapturingOrLoading by remember { derivedStateOf { cameraOrRollBusy || filesImportBusy } }
    // v0.39.3: 6x Burst RAW enabled by default on supported devices (persists across capture -> darkroom -> back).
    var burstModeEnabled by remember {
        mutableStateOf(com.silverlab.film.engine.DeviceTier.current.recommendedBurstFrames >= 3)
    }
    var isDeveloping by remember { mutableStateOf(false) }
    var lastDevelopMs by remember { mutableLongStateOf(0L) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var saveStatus by remember { mutableStateOf<String?>(null) }
    var savedNegative by remember { mutableStateOf<NegativePreview?>(null) }
    var isSavingNegative by remember { mutableStateOf(false) }

    // v0.40.1: Keep Camera2 Film ISO Priority & Fixed Film AWB synced to the loaded film stock.
    LaunchedEffect(devSettings.stock.id, currentRawFrame == null) {
        cameraController.targetFilmIso = devSettings.stock.isoRating
        cameraController.filmBalanceTempK = devSettings.stock.balanceCct
        if (currentRawFrame == null) {
            cameraController.updatePreview()
        }
    }

    val filesImport = remember(scope, activity) {
        LatestDocumentImport<Uri, ImportedDocument>(
            scope = scope,
            read = { uri ->
                withContext(Dispatchers.IO) {
                    val importContext = currentCoroutineContext()
                    val checkActive = { importContext.ensureActive() }
                    val negative = NegativeFiles.openIfNegative(activity, uri, checkActive)
                    if (negative != null) ImportedDocument.Negative(negative)
                    else ImportedDocument.Raw(DngDecoder.decodeFromUri(activity, uri, checkActive))
                }
            },
            onStarted = {
                filesImportBusy = true
                errorMessage = null
            },
            onOpened = { document ->
                when (document) {
                    is ImportedDocument.Negative -> savedNegative = document.preview
                    is ImportedDocument.Raw -> {
                        val decoded = document.frame
                        val savedAutoEv = decoded.savedDngPath?.let { autoEvPrefs.getFloat("auto_ev_$it", 0f) } ?: 0f
                        val frame = if (savedAutoEv != 0f) decoded.copy(autoExposureEv = savedAutoEv) else decoded
                        microscopeZoom = 1
                        microscopeCenter = Offset(0.5f, 0.5f)
                        is3dComplete = false
                        developedIsFinal = false
                        developedBitmap = null
                        developedTargetViewport = 0
                        currentRawFrame = frame
                        savedNegative = null
                    }
                }
            },
            onFailure = { errorMessage = "Import error: ${it.message}" },
            onFinished = { filesImportBusy = false }
        )
    }
    DisposableEffect(filesImport) {
        onDispose { filesImport.cancel() }
    }
    val dngPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? -> filesImport.select(uri) }

    // Two-Stage Progressive Darkroom Pipeline:
    //  1) Immediate 2-ray preview at an interactive working resolution (<= 2048 px on the long
    //     side) so the full-resolution RGBA16F working set is not held while dragging sliders
    //     (F-08: a 4096 px raw needs two ~134 MB RGBA16F buffers).
    //  2) Optional high-sample 3D Boolean Poisson render (16 rays full frame / 24 rays microscope)
    //     at full 4096 working resolution, started after a 320 ms settle delay when auto HQ mode is
    //     enabled or explicitly requested for export.
    val tier = com.silverlab.film.engine.DeviceTier.current
    val previewMaxDim = tier.previewMaxDim
    // v0.40.0: 0 = Film, 1 = Interactive Split Curtain (RAW | FILM), 2 = Full Original Linear RAW
    var rawCompareMode by remember { mutableIntStateOf(0) }
    var originalRawBitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(currentRawFrame) {
        rawCompareMode = 0
        originalRawBitmap = null
    }
    // Render original linear RAW on demand whenever Split Curtain (1) or Full Original RAW (2) is active
    LaunchedEffect(currentRawFrame, rawCompareMode, microscopeZoom, microscopeCenter) {
        val frame = currentRawFrame ?: return@LaunchedEffect
        if (rawCompareMode == 0) return@LaunchedEffect
        try {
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
            if (rawBmp != null) originalRawBitmap = rawBmp
        } catch (_: Exception) {
        }
    }
    LaunchedEffect(currentRawFrame, devSettings, hp5AssumedSeconds, microscopeZoom, microscopeCenter, auto3dMonteCarlo, manual3dTrigger) {
        val frame = currentRawFrame ?: return@LaunchedEffect
        val myEpoch = renderEpoch.incrementAndGet()
        val hp5Duration = hp5AssumedSeconds

        isDeveloping = true
        is3dComplete = false
        developedIsFinal = false
        monteCarloProgress = null
        saveStatus = null
        delay(16)

        try {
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
                        hp5AssumedSeconds = hp5Duration,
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
                        hp5AssumedSeconds = hp5Duration,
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

            // Stage 2: smart HQ 3D render — ONLY runs when:
            //  1) User explicitly tapped HQ 3D (manual3dTrigger incremented), OR
            //  2) User just switched auto3dMonteCarlo ON, OR
            //  3) auto3dMonteCarlo is ON AND a parameter directly related to HQ 3D (grain, halation,
            //     film gate, Vulkan Ultra Lab toggle, or microscope zoom/pan) changed.
            // Changing film stock, recipe, scanner, LUT, exposure, WB, contrast, vintage lens, or
            // watermark stays on the fast ~40ms preview and defers full HQ 3D until Export!
            val currentHqParamKey = listOf(
                frame,
                devSettings.activeHp5Reciprocity,
                hp5Duration,
                devSettings.grainScale,
                devSettings.grainMode,
                devSettings.filmFormat,
                devSettings.halationScale,
                devSettings.ultraLabVulkan,
                microscopeZoom,
                microscopeCenter
            )
            val manualTriggered = manual3dTrigger != lastHqManualTrigger
            val justTurnedAutoOn = auto3dMonteCarlo && !lastHqAutoEnabled
            val hqParamsChanged = auto3dMonteCarlo && lastHqParamKey != null && currentHqParamKey != lastHqParamKey
            lastHqAutoEnabled = auto3dMonteCarlo
            lastHqManualTrigger = manual3dTrigger

            val shouldRunHq = manualTriggered || justTurnedAutoOn || hqParamsChanged
            if (shouldRunHq) {
                lastHqParamKey = currentHqParamKey
                isDeveloping = false
                delay(if (manualTriggered || justTurnedAutoOn) 40L else 320L)
                if (renderEpoch.get() != myEpoch) return@LaunchedEffect

                isDeveloping = true
                monteCarloProgress = 0
                val tMc = System.nanoTime()
                var usedRays = tier.hqMonteCarloRays
                val mcRes = withContext(glDispatcher) {
                    if (microscopeZoom > 1) {
                        val span = 1.0f / microscopeZoom.toFloat()
                        val minX = (microscopeCenter.x - span * 0.5f).coerceIn(0f, 1f - span)
                        val minY = (microscopeCenter.y - span * 0.5f).coerceIn(0f, 1f - span)
                        val (vpW, vpH) = microscopeViewportSize(frame, 1400)
                        usedRays = minOf(24, tier.hqMonteCarloRays + 6)
                        gpuEngine.develop(
                            frame = frame,
                            settings = devSettings,
                        hp5AssumedSeconds = hp5Duration,
                            maxDimension = tier.exportMaxDim,
                            cropUvRect = floatArrayOf(minX, minY, span, span),
                            targetViewportWidth = vpW,
                            targetViewportHeight = vpH,
                            monteCarloRays = usedRays,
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
                        val rays = tier.hqMonteCarloRays
                        usedRays = rays
                        gpuEngine.develop(
                            frame = frame,
                            settings = devSettings,
                        hp5AssumedSeconds = hp5Duration,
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
                    lastExportRays = usedRays
                    developedBitmap = mcRes.bitmap
                    developedTargetViewport = if (microscopeZoom > 1) 1400 else 0
                    crystalsBillions = mcRes.crystalEvaluationsBillions
                    is3dComplete = true
                    developedIsFinal = true
                }
            } else {
                // Keep lastHqParamKey synced on first frame entry so switching films doesn't falsely trigger HQ
                if (lastHqParamKey == null) lastHqParamKey = currentHqParamKey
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

    savedNegative?.let { negative ->
        NegativeViewer(negative) {
            filesImport.cancel()
            savedNegative = null
        }
        return
    }
    val activeFrame = currentRawFrame
    val activeCustomName = customName.takeIf { RecipeCodec.validId(activeRecipeId.orEmpty()) }
    if (activeFrame != null) {
        DarkroomScreen(
            activeCustomName = activeCustomName,
            rawFrame = activeFrame,
            hp5AssumedSeconds = hp5AssumedSeconds,
            onHp5DurationChange = { hp5AssumedSeconds = it },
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
            onMyRecipes = { myRecipesOpen = true },
            onSelectRecipe = { recipe ->
                activeRecipeId = recipe.id
                devSettings = recipe.settings.copy(
                    viewAsNegative = devSettings.viewAsNegative,
                    vintageLensEnabled = if (recipe in LabRecipes.FOUNDATION) false else devSettings.vintageLensEnabled,
                    watermarkEnabled = devSettings.watermarkEnabled,
                    dateStampEnabled = devSettings.dateStampEnabled,
                    ultraLabVulkan = devSettings.ultraLabVulkan
                )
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
            originalRawBitmap = originalRawBitmap,
            rawCompareMode = rawCompareMode,
            onCycleRawCompareMode = { rawCompareMode = (rawCompareMode + 1) % 3 },
            isSavingNegative=isSavingNegative,
            onSaveNegative = {
                if (!isSavingNegative) {
                    val snapshot=devSettings
                    isSavingNegative=true
                    saveStatus=null
                    errorMessage=null
                    scope.launch {
                        try {
                            val archive=withContext(glDispatcher) {
                                val request=currentCoroutineContext()
                                gpuEngine.renderD76Archive(activeFrame,snapshot, tier.saveDimension(activeFrame.width,activeFrame.height)) {!request.isActive}
                            }
                            val name=withContext(Dispatchers.IO) {NegativeFiles.saveToDownloads(activity,archive)}
                            saveStatus=AppStrings.tr("Saved: Downloads/SilverLab/","Сохранено: Downloads/SilverLab/")+name
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            errorMessage=AppStrings.tr("Could not save the density negative. Regular image export is unchanged.",
                                "Не удалось сохранить негатив плотности. Обычный экспорт изображения не затронут.")
                        } finally {
                            isSavingNegative=false
                        }
                    }
                }
            },
            onSaveToGallery = { format ->
                scope.launch {
                    saveStatus = null
                    errorMessage = null
                    try {
                        val exportSettings = devSettings
                        val shutterOverride = hp5AssumedSeconds
                        val reciprocity = com.silverlab.film.raw.Hp5Reciprocity.resolve(exportSettings.stock.profileId,
                            exportSettings.hp5Reciprocity, activeFrame.hp5Shutter, shutterOverride)
                        val d76 = exportSettings.referenceD76Minutes
                        val reference = d76 != null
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
                        val saveDim = if (isCrop) tier.exportMaxDim else
                            tier.saveDimension(activeFrame.width, activeFrame.height)
                        val (cropVpW, cropVpH) = if (isCrop) microscopeViewportSize(activeFrame, 1400) else (0 to 0)
                        val settlingSamples = if (isCrop) minOf(24, tier.hqMonteCarloRays + 6) else tier.hqMonteCarloRays
                        var usedExportRays = lastExportRays
                        var usedExportVk = !reference && !isCrop && exportSettings.ultraLabVulkan &&
                            com.silverlab.film.engine.VulkanComputeBridge.isAvailable
                        val exportStockTag = if (reference) "${exportSettings.stock.id}_d76" else "${exportSettings.stock.id}_${exportSettings.scanner.id}"
                        val exportLook = if (reference) "${exportSettings.stock.name} | D-76 $d76 min, 20 C, diffuse visual negative"
                            else "${exportSettings.stock.name} | ${exportSettings.scanner.name} | ${exportSettings.stock.process}"
                        val exportDescription = exportLook + if (isCrop) " | microscope ${cropZoom}x" else ""
                        // Shared telemetry builder; evaluated lazily so developMs / rays / backend
                        // reflect the render that actually produced the exported file.
                        val buildExportMeta: (Boolean) -> com.silverlab.film.storage.ExportMetadata = { hiBit ->
                            val netD65 = !reference && exportSettings.inspectD65 && com.silverlab.film.engine.ScanCalibration.available(exportSettings)
                            val vkTag = usedExportVk
                            com.silverlab.film.storage.ExportMetadata(
                                stockId = exportSettings.stock.id,
                                stockName = exportSettings.stock.name,
                                process = if (reference) "D-76" else exportSettings.stock.process,
                                profileMode = if (reference) "F4016_D76_ABS" else com.silverlab.film.engine.FilmProfileRepository.statusLabel(exportSettings.stock),
                                scannerId = if (reference) "none_diffuse_visual" else if (netD65) "a7r4_d65_net" else exportSettings.scanner.id,
                                scannerName = if (reference) "Diffuse visual transmission" else if (netD65) "A7R IV D65 net transmission" else exportSettings.scanner.name,
                                paperLutMode = if (reference) "bypassed" else com.silverlab.film.engine.PaperLutRepository.stageLabel(exportSettings.stock, exportSettings.scanner),
                                outputLutId = if (reference) null else exportSettings.outputLutId,
                                recipeId = activeRecipeId,
                                userEv = exportSettings.exposureEv,
                                autoEv = if (reference) 0f else activeFrame.autoExposureEv,
                                chemicalPushStops = if (reference) 0f else exportSettings.chemicalPushStops,
                                printContrast = if (reference) 1f else exportSettings.printContrast,
                                grainScale = if (reference) 0f else exportSettings.grainScale,
                                grainMode = if (reference) "BYPASSED_D76" else exportSettings.effectiveGrainMode.name,
                                halationScale = if (reference) 0f else exportSettings.halationScale,
                                scannerWb = if (reference) 0f else exportSettings.scannerWb,
                                chromaDenoise = exportSettings.chromaDenoise,
                                filmFormat = exportSettings.filmFormat.label,
                                vintageLens = !reference && exportSettings.vintageLensEnabled,
                                ultraHdr = !reference && !hiBit && exportSettings.ultraHdrEnabled,
                                watermark = !reference && !hiBit && exportSettings.watermarkEnabled,
                                dateStamp = !reference && !hiBit && exportSettings.dateStampEnabled,
                                burstFrameCount = activeFrame.burstFrameCount,
                                sceneCct = activeFrame.sceneCct,
                                deviceTier = tier.name,
                                gpuBackend = if (vkTag) "VK_FP32" else "GLES3",
                                monteCarloRays = usedExportRays.coerceAtLeast(1),
                                developMs = lastDevelopMs,
                                vkFftMs = 0L,
                                vkGrainMs = if (vkTag) com.silverlab.film.engine.VulkanComputeBridge.lastGrainDirMs else 0L,
                                isCrop = isCrop,
                                cropZoom = cropZoom,
                                sourceDngName = activeFrame.savedDngPath?.substringAfterLast('/'),
                                d76Minutes = d76,
                                hp5Reciprocity = reciprocity
                            )
                        }
                        if (format.isHiBit) {
                            // Roadmap 1.2: clean 16-bit print master straight from RGBA16F targets.
                            // Never reuses the 8-bit preview bitmap; watermark/date stamp are skipped.
                            val filename = withContext(Dispatchers.IO) {
                                GalleryExporter.saveHiBitToGallery(
                                    context = activity,
                                    format = format,
                                    stockId = exportStockTag,
                                    isNegative = exportSettings.displaysNegative,
                                    description = exportDescription,
                                    iso = activeFrame.iso,
                                    exposureTimeNs = activeFrame.exposureTimeNs,
                                    fNumber = activeFrame.apertureFNumber,
                                    focalLengthMm = activeFrame.focalLengthMm,
                                    metadataProvider = { buildExportMeta(true) },
                                    render = { sink ->
                                        val myEpoch = renderEpoch.incrementAndGet()
                                        isDeveloping = true
                                        monteCarloProgress = 0
                                        try {
                                            val t0 = System.nanoTime()
                                            val exportRays = settlingSamples
                                            usedExportRays = exportRays
                                            val hiRes = kotlinx.coroutines.runBlocking {
                                                withContext(glDispatcher) {
                                                    gpuEngine.developPrintMaster(
                                                        frame = activeFrame,
                                                        settings = exportSettings,
                                                        hp5AssumedSeconds = shutterOverride,
                                                        maxDimension = saveDim,
                                                        cropUvRect = cropUvRect ?: floatArrayOf(0f, 0f, 1f, 1f),
                                                        targetViewportWidth = cropVpW,
                                                        targetViewportHeight = cropVpH,
                                                        monteCarloRays = exportRays,
                                                        useVulkanUltraLab = usedExportVk,
                                                        isCancelled = { renderEpoch.get() != myEpoch },
                                                        onProgress = { pct, doneB ->
                                                            activity.runOnUiThread {
                                                                if (renderEpoch.get() == myEpoch) {
                                                                    monteCarloProgress = pct
                                                                    crystalsBillions = doneB
                                                                }
                                                            }
                                                        },
                                                        on16BitStrip = sink
                                                    )
                                                }
                                            }
                                            if (hiRes != null && renderEpoch.get() == myEpoch) {
                                                lastDevelopMs = (System.nanoTime() - t0) / 1_000_000L
                                                lastExportRays = exportRays
                                                usedExportVk = gpuEngine.lastGrainBackend == FilmGpuEngine.GrainBackend.VULKAN
                                                samplesB = hiRes.crystalEvaluationsBillions
                                            }
                                            hiRes != null
                                        } finally {
                                            monteCarloProgress = null
                                            isDeveloping = false
                                        }
                                    }
                                )
                            }
                            saveStatus = com.silverlab.film.ui.AppStrings.savedMsg(samplesB, filename)
                            return@launch
                        }
                        if (!reference && !exportSettings.activeHp5Reciprocity && developedIsFinal && existing != null &&
                            developedTargetViewport == expectedViewport &&
                            (isCrop || maxOf(existing.width, existing.height) >=
                                minOf(saveDim, maxOf(activeFrame.width, activeFrame.height)))) {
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
                                val exportRays = settlingSamples
                                usedExportRays = exportRays
                                val hiRes = withContext(glDispatcher) {
                                    gpuEngine.develop(
                                        frame = activeFrame,
                                        settings = exportSettings,
                                                        hp5AssumedSeconds = shutterOverride,
                                        maxDimension = saveDim,
                                        cropUvRect = cropUvRect ?: floatArrayOf(0f, 0f, 1f, 1f),
                                        targetViewportWidth = cropVpW,
                                        targetViewportHeight = cropVpH,
                                        monteCarloRays = exportRays,
                                        useVulkanUltraLab = usedExportVk,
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
                                    lastExportRays = exportRays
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
                        usedExportVk = gpuEngine.lastGrainBackend == FilmGpuEngine.GrainBackend.VULKAN
                        val exportMeta = buildExportMeta(false)
                        val filename = withContext(Dispatchers.IO) {
                            GalleryExporter.saveToGallery(
                                context = activity,
                                bitmap = bmp,
                                stockId = exportStockTag,
                                isNegative = exportSettings.displaysNegative,
                                description = exportDescription,
                                iso = activeFrame.iso,
                                exposureTimeNs = activeFrame.exposureTimeNs,
                                fNumber = activeFrame.apertureFNumber,
                                focalLengthMm = activeFrame.focalLengthMm,
                                ultraHdr = !reference && exportSettings.ultraHdrEnabled,
                                isSlideOrHalationStock = exportSettings.stock.isReversal || exportSettings.stock.id == "cinestill_800t",
                                watermark = !reference && exportSettings.watermarkEnabled,
                                dateStamp = !reference && exportSettings.dateStampEnabled,
                                metadata = exportMeta
                            )
                        }
                        saveStatus = com.silverlab.film.ui.AppStrings.savedMsg(samplesB, filename)
                    } catch (e: HiBitExportException) {
                        android.util.Log.w("SilverLabExport", e.message.orEmpty())
                        saveStatus = com.silverlab.film.ui.AppStrings.exportHiBitUnavailable(
                            e.reason == HiBitExportException.Reason.GL_FAILURE
                        )
                    } catch (e: Exception) {
                        saveStatus = "Save failed: ${e.message}"
                    }
                }
            },
            onImportDng = {
                dngPicker.launch(arrayOf("image/*", "*/*"))
            },
            onBack = {
                filesImport.cancel()
                renderEpoch.incrementAndGet()
                currentRawFrame = null
                developedBitmap = null
                developedTargetViewport = 0
                developedIsFinal = false
                lastHqParamKey = null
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
            exportStatus = rollExportStatus,
            onExportContactSheet = { roll ->
                scope.launch {
                    rollExportStatus = com.silverlab.film.ui.AppStrings.exportSheetBusy
                    try {
                        val name = withContext(Dispatchers.IO) {
                            com.silverlab.film.storage.ContactSheetExporter.saveToGallery(activity, roll)
                        }
                        rollExportStatus = com.silverlab.film.ui.AppStrings.exportSheetSaved(name)
                    } catch (e: Exception) {
                        rollExportStatus = com.silverlab.film.ui.AppStrings.exportSheetFailed(e.message ?: "error")
                    }
                }
            },
            onStartNewRoll = {
                filmRolls = rollManager.startNewRoll(devSettings.stock.id, devSettings.stock.name)
            },
            onClearArchive = {
                scope.launch {
                    rollExportStatus = null
                    filmRolls = withContext(Dispatchers.IO) {
                        rollManager.clearArchive(devSettings.stock.id, devSettings.stock.name)
                    }
                }
            },
            onOpenExposure = { exp ->
                cameraOrRollBusy = true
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
                        cameraOrRollBusy = false
                    }
                }
            },
            onBack = {
                showRollArchive = false
                rollExportStatus = null
            }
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
                    text = "SILVERLAB 0.42.0",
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
                cameraOrRollBusy = true
                errorMessage = null
                val onCaptured: (Result<RawFrame>) -> Unit = { result ->
                    activity.runOnUiThread {
                        result.onSuccess { rawFrame ->
                            // v0.40.1: Pure physical metering — no post-capture ExposureMatcher
                            // auto-boost fighting the camera EV slider. Sensor exposure is handled
                            // deterministically by Film ISO Priority in RawCameraController.
                            val rawMed = com.silverlab.film.engine.ExposureMatcher.rawMedianLinearLuma(rawFrame)
                            val previewMed = cameraController.capturedPreviewMedianSrgb
                            val autoEv = 0f
                            com.silverlab.film.debug.DebugLogExporter.log(
                                "Capture",
                                "Physical RAW captured: previewMed=%.3f, rawLinearMed=%.4f, autoEv=0.00 (manual=${cameraController.isManualExposure}, evSteps=${cameraController.evCompensationSteps}, iso=${rawFrame.iso}, expUs=${(rawFrame.exposureTimeNs ?: 0L) / 1000}, cct=${rawFrame.sceneCct}K, white=${rawFrame.whiteLevel}, wb=${rawFrame.wbGains.toList()})".format(previewMed, rawMed)
                            )
                            val matchedFrame = rawFrame
                            microscopeZoom = 1
                            microscopeCenter = Offset(0.5f, 0.5f)
                            is3dComplete = false
                            developedIsFinal = false
                            developedBitmap = null
                            developedTargetViewport = 0
                            currentRawFrame = matchedFrame
                            cameraOrRollBusy = false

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
                            cameraOrRollBusy = false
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
            activeCustomName = activeCustomName,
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
            onMyRecipes = { myRecipesOpen = true },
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
            onUpdateDevSettings = { updated ->
                activeRecipeId = null
                devSettings = updated
            },
            onOpenRolls = { showRollArchive = true },
            onOpenDarkroom = {
                val latestExp = filmRolls
                    .asSequence()
                    .flatMap { it.exposures.asReversed().asSequence() }
                    .firstOrNull { java.io.File(it.dngPath).exists() }
                if (latestExp != null) {
                    cameraOrRollBusy = true
                    errorMessage = null
                    scope.launch {
                        try {
                            val decoded = withContext(Dispatchers.IO) {
                                DngDecoder.decodeFromFile(java.io.File(latestExp.dngPath))
                            }
                            microscopeZoom = 1
                            microscopeCenter = Offset(0.5f, 0.5f)
                            is3dComplete = false
                            developedIsFinal = false
                            developedBitmap = null
                            developedTargetViewport = 0
                            lastHqParamKey = null
                            currentRawFrame = decoded
                        } catch (e: Exception) {
                            errorMessage = "Darkroom open failed: ${e.message}"
                        } finally {
                            cameraOrRollBusy = false
                        }
                    }
                } else {
                    dngPicker.launch(arrayOf("image/*", "*/*"))
                }
            },
            onCaptureRaw = performCapture,
            onImportDng = {
                dngPicker.launch(arrayOf("image/*", "*/*"))
            }
        )
    }
    if (myRecipesOpen) CustomRecipePanel(customRecipes, devSettings, activeRecipeId,
        onApply = { r -> activeRecipeId = r.id; customName = r.name; devSettings = r.settings },
        onChanged = { id, name -> if (activeRecipeId == id) { customName = name; if (name == null) activeRecipeId = null } },
        onClose = { myRecipesOpen = false }
    )

}
