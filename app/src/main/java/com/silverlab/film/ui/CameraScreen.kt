package com.silverlab.film.ui

import android.graphics.SurfaceTexture
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.silverlab.film.camera.RawCameraController
import com.silverlab.film.engine.DevelopmentSettings
import com.silverlab.film.engine.FilmStock
import com.silverlab.film.engine.FilmProfileRepository
import com.silverlab.film.engine.FilmStocks
import com.silverlab.film.engine.LabRecipe
import com.silverlab.film.engine.LabRecipes
import com.silverlab.film.engine.PaperLutRepository
import com.silverlab.film.engine.ScannerProfile
import com.silverlab.film.engine.ScannerProfiles
import com.silverlab.film.storage.FilmRoll
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

private val SafelightAmber = Color(0xFFE88D4F)
private val PeakingCyan = Color(0xFF26F7C7)
private val DarkroomBg = Color(0xFF0B0B0D)
private val PanelBg = Color(0xFF16161A)

@Composable
fun CameraScreen(
    cameraController: RawCameraController,
    devSettings: DevelopmentSettings,
    activeRecipeId: String?,
    activeRoll: FilmRoll?,
    isCapturing: Boolean,
    burstMode: Boolean = false,
    onToggleBurst: () -> Unit = {},
    isRussian: Boolean = AppStrings.isRussian,
    onToggleLanguage: () -> Unit = {},
    errorMessage: String?,
    onSelectRecipe: (LabRecipe) -> Unit,
    onSelectStock: (FilmStock) -> Unit,
    onSelectScanner: (ScannerProfile) -> Unit,
    onOpenRolls: () -> Unit,
    onCaptureRaw: () -> Unit,
    onImportDng: () -> Unit
) {
    val selectedStock = devSettings.stock
    val selectedScanner = devSettings.scanner

    val allLenses = remember { cameraController.discoverBackCameras() }
    // Deduplicate identical logical/physical back lenses (e.g. OnePlus ID 0 & ID 2 both at 6.1mm)
    // and order naturally from widest to longest focal length.
    val rawLenses = remember(allLenses) {
        val unique = mutableListOf<com.silverlab.film.camera.CameraLensInfo>()
        for (lens in allLenses.filter { it.supportsRaw }) {
            val dup = unique.any { kotlin.math.abs(it.focalLengthMm - lens.focalLengthMm) < 0.35f }
            if (!dup) unique.add(lens)
        }
        unique.sortedBy { it.focalLengthMm }
    }
    var activeLens by remember(rawLenses) {
        val defaultMain = rawLenses.firstOrNull { it.label.startsWith("Main") } ?: rawLenses.firstOrNull()
        mutableStateOf(defaultMain)
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("silverlab_prefs", android.content.Context.MODE_PRIVATE) }
    var showOnboarding by remember { mutableStateOf(!prefs.getBoolean("onboarding_seen_038", false)) }
    var onboardingStep by remember { mutableIntStateOf(0) }
    var selfTestResult by remember { mutableStateOf<String?>(null) }
    var logExportStatus by remember { mutableStateOf<String?>(null) }

    var showDiagnostics by remember { mutableStateOf(false) }
    var showCredits by remember { mutableStateOf(false) }
    var showExposurePanel by remember { mutableStateOf(false) }
    var showFilmDrawer by remember { mutableStateOf(false) }
    var showLensDetails by remember { mutableStateOf(false) }
    var selectorTab by remember { mutableIntStateOf(0) }

    var liveFilmPreview by remember { mutableStateOf(true) }
    var focusPeaking by remember { mutableStateOf(false) }
    var showHistogram by remember { mutableStateOf(false) }
    var histogramBins by remember { mutableStateOf(FloatArray(32)) }

    // Tap-to-focus indicator state
    var focusTapPx by remember { mutableStateOf<Offset?>(null) }
    var focusSeq by remember { mutableIntStateOf(0) }

    LaunchedEffect(focusSeq) {
        if (focusTapPx != null) {
            delay(1300)
            focusTapPx = null
        }
    }

    var isManual by remember { mutableStateOf(false) }
    var evSteps by remember { mutableIntStateOf(0) }
    var manualIso by remember { mutableIntStateOf(200) }
    var shutterIndex by remember { mutableIntStateOf(5) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var viewfinderError by remember { mutableStateOf<String?>(null) }

    val shutterPresetsNs = remember {
        listOf(
            250_000L to "1/4000",
            500_000L to "1/2000",
            1_000_000L to "1/1000",
            2_000_000L to "1/500",
            4_000_000L to "1/250",
            8_000_000L to "1/125",
            16_666_666L to "1/60",
            33_333_333L to "1/30",
            66_666_666L to "1/15",
            250_000_000L to "1/4",
            1_000_000_000L to "1.0s"
        )
    }

    var surfaceTextureRef by remember { mutableStateOf<SurfaceTexture?>(null) }
    var glViewRef by remember { mutableStateOf<GlViewfinderView?>(null) }
    var isResumed by remember { mutableStateOf(true) }
    val lifecycleOwner = LocalLifecycleOwner.current

    // F-03: live scene CCT from the camera AWB gains, polled while the preview is visible.
    var liveSceneCct by remember { mutableIntStateOf(5500) }
    LaunchedEffect(activeLens, isResumed) {
        if (!isResumed || activeLens == null) return@LaunchedEffect
        while (true) {
            liveSceneCct = cameraController.currentSceneCct
            delay(400)
        }
    }

    // Properly release Camera2 & pause GL thread when screen turns off or app goes to background!
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                    glViewRef?.onResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isResumed = false
                    cameraController.closeCamera()
                    glViewRef?.onPause()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cameraController.closeCamera()
            cameraController.stopBackgroundThread()
        }
    }

    LaunchedEffect(activeLens, surfaceTextureRef, isResumed) {
        if (!isResumed) return@LaunchedEffect
        val st = surfaceTextureRef ?: return@LaunchedEffect
        val lens = activeLens ?: return@LaunchedEffect
        cameraError = null
        cameraController.openCamera(
            cameraId = lens.cameraId,
            surfaceTexture = st,
            onOpened = { },
            onError = { err -> cameraError = err }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkroomBg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Minimal Single-Row Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // Compact Brand + Active Stock Pill (taps open/close collapsible Film/Recipe drawer)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (showFilmDrawer) Color(0xFF261C15) else PanelBg)
                    .border(
                        1.dp,
                        if (showFilmDrawer) SafelightAmber else Color(0xFF2C2C36),
                        RoundedCornerShape(14.dp)
                    )
                    .clickable {
                        showFilmDrawer = !showFilmDrawer
                        if (showFilmDrawer) showExposurePanel = false
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = selectedStock.name,
                    color = SafelightAmber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = if (showFilmDrawer) "▴" else "▾",
                    color = Color(0xFF9A9AA6),
                    fontSize = 10.sp
                )
            }

            Spacer(Modifier.width(6.dp))

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                // Quick 1x / 6x Burst Pill
                HudTogglePill(
                    label = if (burstMode) AppStrings.burst6 else AppStrings.singleRaw,
                    active = burstMode,
                    activeColor = Color(0xFFFFD166),
                    onClick = onToggleBurst
                )

                // Compact Roll Counter Pill
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(PanelBg)
                        .border(1.dp, Color(0xFF2C2C36), RoundedCornerShape(14.dp))
                        .clickable { onOpenRolls() }
                        .padding(horizontal = 8.dp, vertical = 5.dp)
                ) {
                    Icon(Icons.Default.Album, contentDescription = "Film Rolls", tint = SafelightAmber, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(4.dp))
                    val count = activeRoll?.exposures?.size ?: 0
                    val max = activeRoll?.maxExposures ?: 36
                    Text(
                        text = String.format(Locale.US, "%02d/%02d", count, max),
                        color = Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp
                    )
                }

                // Collapsible Tools & Exposure Menu Button
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(if (showExposurePanel || isManual) Color(0xFF261C15) else PanelBg)
                        .border(
                            1.dp,
                            if (showExposurePanel || isManual) SafelightAmber else Color(0xFF2C2C36),
                            CircleShape
                        )
                        .clickable {
                            showExposurePanel = !showExposurePanel
                            if (showExposurePanel) showFilmDrawer = false
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Tune,
                        contentDescription = "Tools & Exposure",
                        tint = if (showExposurePanel || isManual) SafelightAmber else Color.White,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        // Slide-down Quick Tools, Exposure & Diagnostics Drawer (hidden by default)
        AnimatedVisibility(
            visible = showExposurePanel,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .background(PanelBg, RoundedCornerShape(14.dp))
                    .border(1.dp, Color(0xFF2A2A34), RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Subtle film & sensor telemetry (moved out of main top bar)
                Text(
                    text = String.format(
                        Locale.US,
                        AppStrings.tr(
                            "SILVERLAB 0.39 • %s • FILM %dK / SCENE %dK • %s",
                            "SILVERLAB 0.39 • %s • ПЛЁНКА %dK / СЦЕНА %dK • %s"
                        ),
                        selectedScanner.name.substringBefore(" ("),
                        selectedStock.balanceCct,
                        liveSceneCct,
                        devSettings.filmFormat.label
                    ),
                    color = PeakingCyan,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 8.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                // Viewfinder & Utility toggles tucked neatly inside drawer
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HudTogglePill(
                        label = if (liveFilmPreview) AppStrings.filmVf else AppStrings.rawVf,
                        active = liveFilmPreview,
                        activeColor = SafelightAmber,
                        onClick = { liveFilmPreview = !liveFilmPreview }
                    )
                    HudTogglePill(
                        label = AppStrings.peak,
                        active = focusPeaking,
                        activeColor = PeakingCyan,
                        onClick = { focusPeaking = !focusPeaking }
                    )
                    HudTogglePill(
                        label = AppStrings.hist,
                        active = showHistogram,
                        activeColor = SafelightAmber,
                        onClick = { showHistogram = !showHistogram }
                    )
                    HudTogglePill(
                        label = if (isRussian) "RU" else "EN",
                        active = true,
                        activeColor = Color(0xFFB8B8C8),
                        onClick = onToggleLanguage
                    )
                    HudTogglePill(
                        label = AppStrings.tr("DIAG / INFO", "ДИАГНОСТИКА"),
                        active = false,
                        activeColor = PeakingCyan,
                        onClick = {
                            showExposurePanel = false
                            showDiagnostics = true
                        }
                    )
                }

                // Exposure AE / Manual ISO + Shutter controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isManual) {
                            AppStrings.tr("MANUAL SHUTTER & ISO", "РУЧНАЯ ВЫДЕРЖКА И ISO")
                        } else {
                            AppStrings.tr(
                                "AUTO AE (EV ${if (evSteps >= 0) "+$evSteps" else "$evSteps"})",
                                "АВТО ЭКСПОЗИЦИЯ (EV ${if (evSteps >= 0) "+$evSteps" else "$evSteps"})"
                            )
                        },
                        color = SafelightAmber,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Switch(
                        checked = isManual,
                        onCheckedChange = { m ->
                            isManual = m
                            cameraController.isManualExposure = m
                            cameraController.updatePreview()
                        },
                        colors = SwitchDefaults.colors(checkedThumbColor = SafelightAmber)
                    )
                }

                if (!isManual) {
                    Slider(
                        value = evSteps.toFloat(),
                        onValueChange = {
                            evSteps = it.roundToInt()
                            cameraController.evCompensationSteps = evSteps
                            cameraController.updatePreview()
                        },
                        valueRange = cameraController.evRange.lower.toFloat()..cameraController.evRange.upper.toFloat(),
                        colors = SliderDefaults.colors(thumbColor = SafelightAmber, activeTrackColor = SafelightAmber)
                    )
                } else {
                    Text("ISO $manualIso", color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 10.sp)
                    Slider(
                        value = manualIso.toFloat(),
                        onValueChange = {
                            manualIso = (it / 50f).roundToInt() * 50
                            cameraController.manualIso = manualIso
                            cameraController.updatePreview()
                        },
                        valueRange = cameraController.isoRange.lower.toFloat()..minOf(cameraController.isoRange.upper, 6400).toFloat(),
                        colors = SliderDefaults.colors(thumbColor = SafelightAmber, activeTrackColor = SafelightAmber)
                    )
                    Text(
                        AppStrings.tr(
                            "SHUTTER ${shutterPresetsNs[shutterIndex].second}",
                            "ВЫДЕРЖКА ${shutterPresetsNs[shutterIndex].second}"
                        ),
                        color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 10.sp
                    )
                    Slider(
                        value = shutterIndex.toFloat(),
                        onValueChange = {
                            shutterIndex = it.roundToInt().coerceIn(0, shutterPresetsNs.lastIndex)
                            cameraController.manualShutterNs = shutterPresetsNs[shutterIndex].first
                            cameraController.updatePreview()
                        },
                        valueRange = 0f..shutterPresetsNs.lastIndex.toFloat(),
                        steps = shutterPresetsNs.size - 2,
                        colors = SliderDefaults.colors(thumbColor = SafelightAmber, activeTrackColor = SafelightAmber)
                    )
                }
            }
        }

        // True 3:4 Sensor-Aspect Live GL Film Viewfinder Container (strictly bounded so drawers never overlap)
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            val sensorAspect = activeLens?.rawSize?.let { sz ->
                if (sz.width > 0 && sz.height > 0) {
                    (minOf(sz.width, sz.height).toFloat() / maxOf(sz.width, sz.height).toFloat()).coerceIn(0.5f, 0.9f)
                } else 3f / 4f
            } ?: (3f / 4f)
            val fitW = minOf(maxWidth, maxHeight * sensorAspect)
            val fitH = fitW / sensorAspect
            Box(
                modifier = Modifier
                    .size(width = fitW, height = fitH)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color.Black)
                    .pointerInput(activeLens) {
                        detectTapGestures { tapOffset ->
                            if (showExposurePanel || showFilmDrawer || showLensDetails) {
                                showExposurePanel = false
                                showFilmDrawer = false
                                showLensDetails = false
                            }
                            val normX = (tapOffset.x / size.width.toFloat()).coerceIn(0f, 1f)
                            val normY = (tapOffset.y / size.height.toFloat()).coerceIn(0f, 1f)
                            focusTapPx = tapOffset
                            focusSeq++
                            cameraController.triggerFocusAt(normX, normY)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (activeLens != null) {
                    AndroidView(
                        factory = { ctx ->
                            GlViewfinderView(
                                context = ctx,
                                onSurfaceReady = { st -> surfaceTextureRef = st },
                                onHistogramUpdate = { bins -> histogramBins = bins },
                                onShaderError = { msg -> viewfinderError = msg }
                            ).also { glViewRef = it }
                        },
                        update = { glView ->
                            glView.liveFilmEnabled = liveFilmPreview
                            glView.focusPeakingEnabled = focusPeaking
                            glView.histogramEnabled = showHistogram
                            glView.devSettings = devSettings
                            glView.sceneCct = liveSceneCct
                            glView.requestRender()
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        text = AppStrings.tr(
                            "RAW_SENSOR camera unavailable.\nUse Import DNG below.",
                            "Камера RAW_SENSOR недоступна.\nИспользуйте Импорт DNG ниже."
                        ),
                        color = Color(0xFF9A9AA6),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp
                    )
                }

                // Tap-to-Focus Amber Reticle
                val tap = focusTapPx
                if (tap != null) {
                    val halfPx = with(LocalDensity.current) { 26.dp.roundToPx() }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .offset { IntOffset((tap.x.roundToInt() - halfPx), (tap.y.roundToInt() - halfPx)) }
                            .size(52.dp)
                            .border(1.5.dp, SafelightAmber, RoundedCornerShape(6.dp))
                    )
                }

                if (showHistogram && activeLens != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp)
                            .size(width = 108.dp, height = 46.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xAA0B0B0D))
                            .border(1.dp, Color(0xFF2E2E38), RoundedCornerShape(8.dp))
                            .padding(5.dp)
                    ) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val barW = size.width / histogramBins.size
                            for (i in histogramBins.indices) {
                                val h = (histogramBins[i].coerceIn(0f, 1f)) * size.height
                                val barColor = when {
                                    i >= 30 -> Color(0xFFFF5E5E)
                                    i <= 1 -> Color(0xFF6BA8FF)
                                    else -> SafelightAmber
                                }
                                drawRect(
                                    color = barColor,
                                    topLeft = Offset(i * barW, size.height - h),
                                    size = Size((barW - 1f).coerceAtLeast(1f), h)
                                )
                            }
                        }
                    }
                }

                if (isCapturing) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xB8000000)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = SafelightAmber)
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = AppStrings.tr(
                                    "EXPOSING ${selectedStock.name.uppercase()}...",
                                    "ЭКСПОНИРОВАНИЕ ${selectedStock.name.uppercase()}..."
                                ),
                                color = SafelightAmber,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp
                            )
                        }
                    }
                }

                val err = cameraError ?: errorMessage ?: viewfinderError
                if (err != null) {
                    Text(
                        text = err,
                        color = Color(0xFFFF6B6B),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 48.dp, start = 12.dp, end = 12.dp)
                            .background(Color(0xDD1A0000), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }

                // Floating semi-transparent focal-length bubble overlay (never shifts or resizes liveview!)
                if (rawLenses.size > 1) {
                    val mainEquivOv = (rawLenses.firstOrNull { it.label.startsWith("Main") } ?: rawLenses[rawLenses.size / 2])
                        .equiv35mm.coerceAtLeast(18).toFloat()
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showLensDetails,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0xD8121218))
                                .border(1.dp, Color(0x88444455), RoundedCornerShape(16.dp))
                                .padding(horizontal = 8.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            rawLenses.forEach { lens ->
                                val selected = lens.cameraId == activeLens?.cameraId
                                val ratio = lens.equiv35mm / mainEquivOv
                                val zLbl = when {
                                    kotlin.math.abs(ratio - 1.0f) < 0.12f -> "1×"
                                    ratio < 0.9f -> String.format(Locale.US, "%.1f×", (ratio * 10f).roundToInt() / 10f)
                                    kotlin.math.abs(ratio - ratio.roundToInt()) < 0.22f -> "${ratio.roundToInt()}×"
                                    else -> String.format(Locale.US, "%.1f×", (ratio * 10f).roundToInt() / 10f)
                                }
                                val resText = lens.rawSize?.let { "${it.width}×${it.height}" } ?: "RAW"
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) Color(0xCC2E2016) else Color(0x991C1C24))
                                        .border(
                                            1.dp,
                                            if (selected) SafelightAmber else Color(0x66383848),
                                            RoundedCornerShape(10.dp)
                                        )
                                        .clickable {
                                            activeLens = lens
                                            showLensDetails = false
                                        }
                                        .padding(horizontal = 6.dp, vertical = 6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = "${lens.equiv35mm}mm",
                                        color = if (selected) SafelightAmber else Color.White,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = String.format(Locale.US, "%s • %.1fmm", zLbl, lens.focalLengthMm),
                                        color = Color(0xFFB4B4C2),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 8.5.sp,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = resText,
                                        color = PeakingCyan,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 8.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Dedicated compact zoom switcher (0.7× / 1× / 3.3×) BELOW the liveview
        if (rawLenses.size > 1) {
            val mainEquiv = (rawLenses.firstOrNull { it.label.startsWith("Main") } ?: rawLenses[rawLenses.size / 2])
                .equiv35mm.coerceAtLeast(18).toFloat()

            fun zoomLabelFor(lens: com.silverlab.film.camera.CameraLensInfo): String {
                val ratio = lens.equiv35mm / mainEquiv
                return when {
                    kotlin.math.abs(ratio - 1.0f) < 0.12f -> "1×"
                    ratio < 0.9f -> String.format(Locale.US, "%.1f×", (ratio * 10f).roundToInt() / 10f)
                    kotlin.math.abs(ratio - ratio.roundToInt()) < 0.22f -> "${ratio.roundToInt()}×"
                    else -> String.format(Locale.US, "%.1f×", (ratio * 10f).roundToInt() / 10f)
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(PanelBg)
                        .border(1.dp, Color(0xFF282832), RoundedCornerShape(18.dp))
                        .padding(horizontal = 4.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    rawLenses.forEach { lens ->
                        val selected = lens.cameraId == activeLens?.cameraId
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) SafelightAmber else Color.Transparent)
                                .clickable {
                                    if (selected) {
                                        showLensDetails = !showLensDetails
                                    } else {
                                        activeLens = lens
                                        showLensDetails = true
                                    }
                                    if (showLensDetails) {
                                        showFilmDrawer = false
                                        showExposurePanel = false
                                    }
                                }
                                .padding(horizontal = 13.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = zoomLabelFor(lens),
                                color = if (selected) Color.Black else Color(0xFFD0D0DC),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
            }
        }

        // Slim collapsible Film / Recipe / Scanner drawer handle
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (showFilmDrawer) Color(0xFF1F1915) else PanelBg)
                .border(
                    1.dp,
                    if (showFilmDrawer) SafelightAmber.copy(alpha = 0.7f) else Color(0xFF25252E),
                    RoundedCornerShape(12.dp)
                )
                .clickable {
                    showFilmDrawer = !showFilmDrawer
                    if (showFilmDrawer) showExposurePanel = false
                }
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "${selectedStock.name}  →  ${selectedScanner.name.substringBefore(" (")}",
                color = Color(0xFFD0D0DC),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = AppStrings.tr(
                    if (showFilmDrawer) "HIDE ▾" else "FILM / RECIPES ▴",
                    if (showFilmDrawer) "СКРЫТЬ ▾" else "ПЛЁНКА / РЕЦЕПТЫ ▴"
                ),
                color = SafelightAmber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp
            )
        }

        // Collapsible Slide-Up Film / Recipes / Scanner Tray (hidden by default for clean viewfinder)
        AnimatedVisibility(
            visible = showFilmDrawer,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Quick Tabs: [★ RECIPES] | [FILM] | [SCANNER]
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TabChip(AppStrings.tabRecipes, selectorTab == 0, Modifier.weight(1f)) { selectorTab = 0 }
                    TabChip(AppStrings.tabFilm, selectorTab == 1, Modifier.weight(1f)) { selectorTab = 1 }
                    TabChip(AppStrings.tabScanner, selectorTab == 2, Modifier.weight(1f)) { selectorTab = 2 }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .wrapContentHeight()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
            when (selectorTab) {
                0 -> {
                    LabRecipes.ALL.forEach { recipe ->
                        val active = recipe.id == activeRecipeId
                        Column(
                            modifier = Modifier
                                .width(170.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) Color(0xFF261C15) else PanelBg)
                                .border(1.dp, if (active) SafelightAmber else Color(0xFF2A2A32), RoundedCornerShape(10.dp))
                                .clickable { onSelectRecipe(recipe) }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = recipe.name,
                                color = if (active) SafelightAmber else Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = recipe.displayTag(isRussian),
                                color = Color(0xFF9EF0A8),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
                1 -> {
                    FilmStocks.ALL.forEach { stock ->
                        val active = stock.id == selectedStock.id
                        Column(
                            modifier = Modifier
                                .width(164.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) Color(0xFF261C15) else PanelBg)
                                .border(1.dp, if (active) SafelightAmber else Color(0xFF2A2A32), RoundedCornerShape(10.dp))
                                .clickable { onSelectStock(stock) }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = stock.name,
                                color = if (active) SafelightAmber else Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "${stock.process} • ISO ${stock.isoRating} • ${FilmProfileRepository.statusLabel(stock)}",
                                color = Color(0xFF8E8E9A),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
                else -> {
                    ScannerProfiles.ALL.forEach { sc ->
                        val active = sc.id == selectedScanner.id
                        Column(
                            modifier = Modifier
                                .width(176.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) Color(0xFF261C15) else PanelBg)
                                .border(1.dp, if (active) SafelightAmber else Color(0xFF2A2A32), RoundedCornerShape(10.dp))
                                .clickable { onSelectScanner(sc) }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = sc.name,
                                color = if (active) SafelightAmber else Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = if (sc.lutCapable)
                                    "${sc.category} • ${PaperLutRepository.stageLabel(selectedStock, sc)}"
                                else
                                    "${sc.category} • γ=${sc.paperGamma}",
                                color = Color(0xFF8E8E9A),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
            }
        }

        // Bottom Controls: Import DNG | Shutter | Rolls Archive
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !isCapturing) { onImportDng() }
                    .padding(8.dp)
            ) {
                Icon(Icons.Default.PhotoLibrary, contentDescription = "Import DNG", tint = Color.White, modifier = Modifier.size(24.dp))
                Spacer(Modifier.height(3.dp))
                Text(AppStrings.importDng, color = Color(0xFFB0B0BC), fontFamily = FontFamily.Monospace, fontSize = 9.sp)
            }

            Box(
                modifier = Modifier
                    .size(74.dp)
                    .clip(CircleShape)
                    .border(3.dp, SafelightAmber, CircleShape)
                    .padding(6.dp)
                    .clip(CircleShape)
                    .background(if (activeLens != null && !isCapturing) Color.White else Color(0xFF44444C))
                    .clickable(enabled = activeLens != null && !isCapturing) { onCaptureRaw() }
            )

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(enabled = !isCapturing) { onOpenRolls() }
                    .padding(8.dp)
            ) {
                Icon(Icons.Default.Album, contentDescription = "Film Rolls", tint = SafelightAmber, modifier = Modifier.size(24.dp))
                Spacer(Modifier.height(3.dp))
                Text(AppStrings.rolls35mm, color = SafelightAmber, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
            }
        }
    }

    if (showDiagnostics) {
        AlertDialog(
            onDismissRequest = { showDiagnostics = false },
            containerColor = PanelBg,
            titleContentColor = SafelightAmber,
            textContentColor = Color.White,
            title = {
                Text(
                    AppStrings.tr("SilverLab 0.39 — Diagnostics & Tools", "SilverLab 0.39 — Диагностика и тесты"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "TIER: ${com.silverlab.film.engine.DeviceTier.summary()}\n" +
                            "GLES: ${com.silverlab.film.debug.DebugLogExporter.gpuRendererInfo}\n" +
                            "VK:   ${com.silverlab.film.engine.VulkanComputeBridge.summary}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        color = PeakingCyan
                    )
                    Text(
                        text = AppStrings.tr(
                            "• Adaptive Burst: ${com.silverlab.film.engine.DeviceTier.current.recommendedBurstFrames}x RAW, Export max: ${com.silverlab.film.engine.DeviceTier.current.exportMaxDim}px\n• 10-band Spectral (410-680nm) + 3D Boolean Poisson Grain + Ultra HDR Gainmap",
                            "• Адаптивный Burst: ${com.silverlab.film.engine.DeviceTier.current.recommendedBurstFrames}× RAW, макс. экспорт: ${com.silverlab.film.engine.DeviceTier.current.exportMaxDim}px\n• 10-полосный спектр (410–680 нм) + 3D Poisson зерно + Ultra HDR"
                        ),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        color = Color(0xFFB8B8C4)
                    )
                    allLenses.forEach { lens ->
                        val rawText = if (lens.supportsRaw) "RAW_SENSOR ✓ (${lens.rawSize?.width}×${lens.rawSize?.height})" else "RAW_SENSOR ✗"
                        Text(
                            text = "ID ${lens.cameraId}: ${lens.label}\n  HW: ${lens.hardwareLevel} | $rawText",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = if (lens.supportsRaw) Color(0xFF9EF0A8) else Color(0xFFAAAAAA)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = { selfTestResult = com.silverlab.film.debug.DebugLogExporter.runSelfTest() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                AppStrings.tr("SELF-TEST", "САМОТЕСТ"),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.5.sp,
                                color = PeakingCyan
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                try {
                                    val extra = "Stock=${selectedStock.id}, Scanner=${selectedScanner.id}, OutputLUT=${devSettings.outputLutId}, Burst=$burstMode"
                                    val (fn, _) = com.silverlab.film.debug.DebugLogExporter.exportReport(context, extra, launchShareSheet = true)
                                    logExportStatus = AppStrings.tr("Saved: Downloads/SilverLab/$fn", "Сохранено: Downloads/SilverLab/$fn")
                                } catch (e: Exception) {
                                    logExportStatus = "Error: ${e.message}"
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                AppStrings.tr("EXPORT LOGS", "ЭКСПОРТ ЛОГОВ"),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.5.sp,
                                color = SafelightAmber
                            )
                        }
                    }
                    selfTestResult?.let { res ->
                        Text(res, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = Color(0xFF9EF0A8))
                    }
                    logExportStatus?.let { st ->
                        Text(st, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = Color(0xFFFFD166))
                    }
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        showDiagnostics = false
                        onboardingStep = 0
                        showOnboarding = true
                    }) {
                        Text(AppStrings.tr("GUIDE", "ГИД"), color = PeakingCyan, fontFamily = FontFamily.Monospace)
                    }
                    TextButton(onClick = {
                        showDiagnostics = false
                        showCredits = true
                    }) {
                        Text("CREDITS", color = SafelightAmber, fontFamily = FontFamily.Monospace)
                    }
                    TextButton(onClick = { showDiagnostics = false }) {
                        Text(AppStrings.tr("CLOSE", "ЗАКРЫТЬ"), color = SafelightAmber, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        )
    }

    if (showOnboarding) {
        val titles = listOf(
            AppStrings.tr("1/3 • Pure RAW & Burst Capture", "1/3 • Съёмка RAW и Серия 6×"),
            AppStrings.tr("2/3 • Physical Film Darkroom", "2/3 • Физическая проявка (Darkroom)"),
            AppStrings.tr("3/3 • Pro Tips & Bug Reporting", "3/3 • Советы и экспорт логов")
        )
        val bodies = listOf(
            AppStrings.tr(
                "SilverLab bypasses smartphone ISP smoothing and captures pure Bayer RAW.\n\n• Use 1× RAW in daylight and BURST 6× (Night Halide) indoors/at night for +2 EV cleaner shadows.\n• Press Volume Up / Down as a physical shutter button.\n• Tap the viewfinder to focus and meter.",
                "SilverLab отключает цифровой шумодав смартфона и работает с чистым RAW матрицы.\n\n• Днём снимайте в 1× RAW, а вечером и дома включайте СЕРИЯ 6× — тени станут в 2–3 раза чище без мыла.\n• Кнопки громкости работают как физический спуск затвора.\n• Тап по видоискателю наводит фокус и замер."
            ),
            AppStrings.tr(
                "After each shot, SilverLab develops the negative on GPU:\n\n• Start with ★ RECIPES, then fine-tune FILM, SCANNER & OUTPUT 3D LUT (MIT & CC BY-SA).\n• TANK PUSH / PULL changes real chemical gamma & grain (never fake exposure).\n• ULTRA HDR exports glowing OLED highlights on Android 14+.",
                "После съёмки негатив проявляется на GPU через физическую модель эмульсии:\n\n• Выбирайте готовые ★ РЕЦЕПТЫ или комбинируйте ПЛЁНКУ, СКАНЕР и 3D LUT.\n• ПУШ / ПУЛЛ в бачке меняет реальный контраст и зерно (как в лаборатории).\n• ULTRA HDR сохраняет объёмное свечение бликов и галяции на OLED."
            ),
            AppStrings.tr(
                "• Try VINTAGE 35MM LENS in Sliders for classic optical vignetting & edge softness.\n• Tap GRAIN 4× to inspect individual silver-halide crystals.\n• Found a bug? Tap the (i) icon -> EXPORT LOGS to save & share a full diagnostic report (Downloads/SilverLab/).",
                "• В НАСТРОЙКАХ попробуйте ВИНТАЖНЫЙ 35ММ ОБЪЕКТИВ для мягкого оптического рисунка.\n• Нажимайте ЗЕРНО 4× для осмотра кристаллов галогенида серебра.\n• Нашли баг? Нажмите (i) → ЭКСПОРТ ЛОГОВ, чтобы сохранить и отправить полный отчёт из Downloads/SilverLab/."
            )
        )
        AlertDialog(
            onDismissRequest = {
                prefs.edit().putBoolean("onboarding_seen_038", true).apply()
                showOnboarding = false
            },
            containerColor = PanelBg,
            titleContentColor = SafelightAmber,
            textContentColor = Color.White,
            title = { Text(titles[onboardingStep], fontFamily = FontFamily.Monospace, fontSize = 14.sp) },
            text = {
                Text(
                    text = bodies[onboardingStep],
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = Color(0xFFD0D0DC)
                )
            },
            dismissButton = {
                TextButton(onClick = {
                    prefs.edit().putBoolean("onboarding_seen_038", true).apply()
                    showOnboarding = false
                }) {
                    Text(AppStrings.tr("SKIP", "ПРОПУСТИТЬ"), color = Color(0xFF9A9AA6), fontFamily = FontFamily.Monospace)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (onboardingStep < 2) {
                        onboardingStep++
                    } else {
                        prefs.edit().putBoolean("onboarding_seen_038", true).apply()
                        showOnboarding = false
                    }
                }) {
                    Text(
                        text = if (onboardingStep < 2) AppStrings.tr("NEXT →", "ДАЛЕЕ →") else AppStrings.tr("START SHOOTING", "НАЧАТЬ"),
                        color = SafelightAmber,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        )
    }

    if (showCredits) {
        AlertDialog(
            onDismissRequest = { showCredits = false },
            containerColor = PanelBg,
            titleContentColor = SafelightAmber,
            textContentColor = Color.White,
            title = {
                Text(
                    AppStrings.tr("SilverLab 0.39 — About & Credits", "SilverLab 0.39 — О приложении и лицензии"),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "1. SPECTRAL FILM LUT DATA (MIT LICENSE)",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        color = Color(0xFF9EF0A8)
                    )
                    Text(
                        text = "Output 3D LUTs (_sl) derived from Spectral Film LUT by Jan Lohse\n" +
                            "https://github.com/JanLohse/spectral_film_lut (via Norton0924/OpenSourceLuts).\n" +
                            "MIT License — attributed separately from CC BY-SA 4.0 assets.\n" +
                            "Converted to SilverLab SL_LUT3D binary (v3.5).",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = Color(0xFFB8B8C4)
                    )
                    Text(
                        text = "2. FILM PROFILE DATA — FOTUFILM (CC BY-SA 4.0)",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        color = SafelightAmber
                    )
                    Text(
                        text = "Film profile data adapted from Fotufilm (https://fotufilm.com),\n" +
                            "\u00a9 MUAStudio Inc., CC BY-SA 4.0. Changes: converted to compact binary,\n" +
                            "reduced to fields used by SilverLab.\n" +
                            "Source: github.com/dhaliwalx/fotufilm-engine (9 sampled profiles).",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = Color(0xFFB8B8C4)
                    )
                    Text(
                        text = "3. PAPER LUT & 7-EV LATENT TABLES — SPEKTRAFILM (CC BY-SA 4.0)",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        color = SafelightAmber
                    )
                    Text(
                        text = "Derived from spektrafilm by Andrea Volpato\n" +
                            "https://github.com/andreavolpato/spektrafilm\n" +
                            "Licensed CC BY-SA 4.0 — Modified by SilverLab (v3.4–v3.5).\n" +
                            "Includes Pocket Spektra paper LUT pairs (3), OpenSourceLuts _sk (4), " +
                            "and 7-EV spectral + grain tables via relaxer12/latent-spectral-tables (all 12 stocks).",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = Color(0xFFB8B8C4)
                    )
                    Text(
                        text = "None of these LUTs or scanner profiles represent a universal real lab scanner calibration.\n" +
                            "Full licence texts (MIT, CC BY-SA 4.0), attribution and CHANGELOG: app/src/main/assets/credits/.\n" +
                            "No GPL, Swift, Halide or spektrafilm source code is included.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = Color(0xFF9A9AA6)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showCredits = false }) {
                    Text("CLOSE", color = SafelightAmber, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }
}

@Composable
private fun HudTogglePill(
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) activeColor else Color(0xAA16161A))
            .border(1.dp, if (active) activeColor else Color(0xFF3A3A46), RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            color = if (active) Color.Black else Color.White,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.sp
        )
    }
}

@Composable
private fun TabChip(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF241B14) else PanelBg)
            .border(1.dp, if (selected) SafelightAmber else Color(0xFF282832), RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(vertical = 6.dp, horizontal = 8.dp)
    ) {
        Text(
            text = text,
            color = if (selected) SafelightAmber else Color(0xFFB0B0BC),
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
