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
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MovieFilter
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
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
    activeCustomName: String?,
    activeRoll: FilmRoll?,
    isCapturing: Boolean,
    burstMode: Boolean = false,
    onToggleBurst: () -> Unit = {},
    isRussian: Boolean = AppStrings.isRussian,
    onToggleLanguage: () -> Unit = {},
    errorMessage: String?,
    onSelectRecipe: (LabRecipe) -> Unit,
    onMyRecipes: () -> Unit,
    onSelectStock: (FilmStock) -> Unit,
    onSelectScanner: (ScannerProfile) -> Unit,
    onUpdateDevSettings: (DevelopmentSettings) -> Unit = {},
    onOpenRolls: () -> Unit,
    onOpenDarkroom: () -> Unit = {},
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
    var showOnboarding by remember { mutableStateOf(!prefs.getBoolean("onboarding_seen_0391", false)) }
    var onboardingStep by remember { mutableIntStateOf(0) }
    var selfTestResult by remember { mutableStateOf<String?>(null) }
    var logExportStatus by remember { mutableStateOf<String?>(null) }

    var showAppSettings by remember { mutableStateOf(false) }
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
    // v0.41 QA T2 fix: keep the slider in sync with the controller after returning from Darkroom.
    var evSteps by remember { mutableIntStateOf(cameraController.evCompensationSteps) }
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

    // Live scene CCT and estimated Film ISO Priority shutter/ISO polled while preview is visible.
    var liveSceneCct by remember { mutableIntStateOf(5500) }
    var liveEstShutterNs by remember { mutableLongStateOf(16_666_667L) }
    var liveEstIso by remember { mutableIntStateOf(selectedStock.isoRating) }
    LaunchedEffect(activeLens, isResumed, selectedStock.id) {
        if (!isResumed || activeLens == null) return@LaunchedEffect
        while (true) {
            liveSceneCct = cameraController.currentSceneCct
            val (estS, estI) = cameraController.currentEstimatedFilmExposure()
            liveEstShutterNs = estS
            liveEstIso = estI
            delay(250)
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

    val stockPalette = FilmVisualStyle.forStock(selectedStock)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkroomBg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Static base layout — liveview height is permanently locked and never shifts when drawers open!
        Column(modifier = Modifier.fillMaxSize()) {
            // Minimal Single-Row Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Active Stock Pill with signature stock color dot (toggles floating Film/Recipe sheet)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (showFilmDrawer) stockPalette.gradStart else PanelBg)
                        .border(
                            1.dp,
                            if (showFilmDrawer) stockPalette.accent else stockPalette.accent.copy(alpha = 0.45f),
                            RoundedCornerShape(14.dp)
                        )
                        .clickable {
                            showFilmDrawer = !showFilmDrawer
                            if (showFilmDrawer) {
                                showExposurePanel = false
                                showLensDetails = false
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(stockPalette.accent)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = selectedStock.name,
                        color = stockPalette.accent,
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

                // Center top handle: opens compact shooting quick-menu (exposure, icons, film-locked params)
                Box(
                    modifier = Modifier
                        .size(width = 36.dp, height = 28.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (showExposurePanel || isManual || evSteps != 0) Color(0xFF261C15) else PanelBg)
                        .border(
                            1.dp,
                            if (showExposurePanel || isManual || evSteps != 0) SafelightAmber else Color(0xFF323240),
                            RoundedCornerShape(14.dp)
                        )
                        .clickable {
                            showExposurePanel = !showExposurePanel
                            if (showExposurePanel) {
                                showFilmDrawer = false
                                showLensDetails = false
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (showExposurePanel) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                        contentDescription = "Shooting Menu",
                        tint = if (showExposurePanel || isManual || evSteps != 0) SafelightAmber else Color(0xFFD0D0DC),
                        modifier = Modifier.size(18.dp)
                    )
                }

                Spacer(Modifier.width(6.dp))

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HudTogglePill(
                        label = if (burstMode) AppStrings.burst6 else AppStrings.singleRaw,
                        active = burstMode,
                        activeColor = Color(0xFFFFD166),
                        onClick = onToggleBurst
                    )

                    // Deep App Settings button (language, guide, diagnostics, credits, engine defaults)
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(if (showAppSettings) Color(0xFF261C15) else PanelBg)
                            .border(
                                1.dp,
                                if (showAppSettings) SafelightAmber else Color(0xFF2C2C36),
                                CircleShape
                            )
                            .clickable {
                                showExposurePanel = false
                                showFilmDrawer = false
                                showLensDetails = false
                                showAppSettings = true
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = "App Settings",
                            tint = if (showAppSettings) SafelightAmber else Color(0xFFD0D0DC),
                            modifier = Modifier.size(16.dp)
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
                                onShaderError = { msg -> viewfinderError = msg },
                                onPreviewLumaUpdate = { luma ->
                                    cameraController.previewMedianSrgb = luma
                                    cameraController.previewMedianTimestampMs = android.os.SystemClock.elapsedRealtime()
                                }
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
                            "RAW_SENSOR camera unavailable.\nUse Files to open RAW or a density negative.",
                            "Камера RAW_SENSOR недоступна.\nОткройте RAW или негатив плотности через «Файлы»."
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

                // Compact floating semi-transparent focal-length bubble (small & centered, never shifts liveview)
                if (rawLenses.size > 1) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showLensDetails,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .wrapContentWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0xDD111116))
                                .border(1.dp, Color(0x88444455), RoundedCornerShape(14.dp))
                                .padding(horizontal = 6.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            rawLenses.forEach { lens ->
                                val selected = lens.cameraId == activeLens?.cameraId
                                Column(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(if (selected) Color(0xCC2E2016) else Color(0x991C1C24))
                                        .border(
                                            1.dp,
                                            if (selected) SafelightAmber else Color(0x55383848),
                                            RoundedCornerShape(9.dp)
                                        )
                                        .clickable {
                                            activeLens = lens
                                            showLensDetails = false
                                        }
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = "${lens.equiv35mm}mm",
                                        color = if (selected) SafelightAmber else Color.White,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 10.5.sp,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = String.format(Locale.US, "%.1fmm", lens.focalLengthMm),
                                        color = Color(0xFFA8A8B6),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 7.5.sp,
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

            // Slim Film / Recipe / Scanner bar (toggles floating bottom overlay without moving liveview!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (showFilmDrawer) stockPalette.gradStart else PanelBg)
                    .border(
                        1.dp,
                        if (showFilmDrawer) stockPalette.accent else stockPalette.accent.copy(alpha = 0.35f),
                        RoundedCornerShape(12.dp)
                    )
                    .clickable {
                        showFilmDrawer = !showFilmDrawer
                        if (showFilmDrawer) {
                            showExposurePanel = false
                            showLensDetails = false
                        }
                    }
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(stockPalette.accent)
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = activeCustomName?.let(AppStrings::customRecipeTitle)
                            ?: "${selectedStock.name}  →  ${selectedScanner.name.substringBefore(" (")}",
                        modifier = Modifier.weight(1f),
                        color = Color(0xFFD8D8E4),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = AppStrings.tr(
                        if (showFilmDrawer) "HIDE ▾" else "FILM / RECIPES ▴",
                        if (showFilmDrawer) "СКРЫТЬ ▾" else "ПЛЁНКА / РЕЦЕПТЫ ▴"
                    ),
                    color = stockPalette.accent,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.sp
                )
            }

            // Bottom Controls: Darkroom (with DNG import inside) | Shutter | Rolls Archive (with frame counter)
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
                        .clickable(enabled = !isCapturing) { onOpenDarkroom() }
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Icon(Icons.Default.Tune, contentDescription = "Darkroom", tint = Color.White, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = AppStrings.tr("DARKROOM", "ДАРКРУМ"),
                        color = Color(0xFFB8B8C8),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 9.sp
                    )
                }

                Box(
                    modifier = Modifier
                        .size(74.dp)
                        .clip(CircleShape)
                        .border(3.dp, stockPalette.accent, CircleShape)
                        .padding(6.dp)
                        .clip(CircleShape)
                        .background(if (activeLens != null && !isCapturing) Color.White else Color(0xFF44444C))
                        .clickable(enabled = activeLens != null && !isCapturing) { onCaptureRaw() }
                )

                val rollCount = activeRoll?.exposures?.size ?: 0
                val rollMax = activeRoll?.maxExposures ?: 36
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !isCapturing) { onOpenRolls() }
                        .padding(horizontal = 8.dp, vertical = 8.dp)
                ) {
                    Icon(
                        Icons.Default.Album,
                        contentDescription = "Film Rolls",
                        tint = SafelightAmber,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = "${AppStrings.rolls35mm} ${String.format(Locale.US, "%02d/%02d", rollCount, rollMax)}",
                        color = SafelightAmber,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 8.5.sp
                    )
                }
            }
        } // End Static Base Column

        // FLOATING OVERLAY 1: Top Quick Shooting Menu (icons + film-locked params + shutter EV slider)
        androidx.compose.animation.AnimatedVisibility(
            visible = showExposurePanel,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 46.dp, start = 12.dp, end = 12.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xEE13131A))
                    .border(1.dp, Color(0xAA3A3A4A), RoundedCornerShape(16.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Row 1: Compact Icon Toggles (Live Film | Focus Peaking | Histogram | Mode Av/M)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ShootingIconToggle(
                        icon = Icons.Default.MovieFilter,
                        label = AppStrings.tr("FILM", "ПЛЁНКА"),
                        active = liveFilmPreview,
                        activeColor = SafelightAmber,
                        onClick = { liveFilmPreview = !liveFilmPreview }
                    )
                    ShootingIconToggle(
                        icon = Icons.Default.CenterFocusStrong,
                        label = AppStrings.tr("FOCUS", "ФОКУС"),
                        active = focusPeaking,
                        activeColor = PeakingCyan,
                        onClick = { focusPeaking = !focusPeaking }
                    )
                    ShootingIconToggle(
                        icon = Icons.Default.Equalizer,
                        label = AppStrings.tr("HIST", "ГИСТ"),
                        active = showHistogram,
                        activeColor = SafelightAmber,
                        onClick = { showHistogram = !showHistogram }
                    )
                    // Av (Film ISO Priority) vs Manual M toggle
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isManual) SafelightAmber else Color(0xFF1C1C24))
                            .border(
                                1.dp,
                                if (isManual) SafelightAmber else Color(0xFF343442),
                                RoundedCornerShape(12.dp)
                            )
                            .clickable {
                                isManual = !isManual
                                cameraController.isManualExposure = isManual
                                cameraController.updatePreview()
                            }
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (isManual) "M" else "Av",
                            color = if (isManual) Color.Black else SafelightAmber,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.ExtraBold,
                            fontSize = 14.sp
                        )
                        Text(
                            text = if (isManual) AppStrings.tr("MANUAL", "РУЧНОЙ") else AppStrings.tr("ISO PRIO", "АВТО"),
                            color = if (isManual) Color.Black else Color(0xFF9A9AA8),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 7.5.sp
                        )
                    }
                }

                // Row 2: Fixed Film-Dictated Parameters Badge (shows what is locked by the loaded film stock)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF191922))
                        .border(1.dp, stockPalette.accent.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(
                            Icons.Default.Lock,
                            contentDescription = "Film Locked",
                            tint = stockPalette.accent,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = AppStrings.tr("FILM LOCKED", "ЗАДАНО ПЛЁНКОЙ"),
                            color = Color(0xFF9E9EAC),
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 8.5.sp
                        )
                    }
                    Text(
                        text = "ISO ${selectedStock.isoRating} · ${selectedStock.balanceCct}K · ${selectedStock.process} · ${devSettings.filmFormat.label}",
                        color = PeakingCyan,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Row 3: Exposure Slider with Live Shutter Speed Readout
                if (!isManual) {
                    val evReal = evSteps * cameraController.evStepSize
                    val shutterLabel = cameraController.formatShutterSpeed(liveEstShutterNs)
                    val isoLifted = liveEstIso > selectedStock.isoRating + 25
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = AppStrings.tr("SHUTTER", "ВЫДЕРЖКА"),
                                color = Color(0xFF9E9EAC),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.5.sp
                            )
                            Text(
                                text = shutterLabel,
                                color = SafelightAmber,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 13.sp
                            )
                            if (isoLifted) {
                                Text(
                                    text = "ISO $liveEstIso↑",
                                    color = Color(0xFFFFD166),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.5.sp
                                )
                            }
                        }
                        Text(
                            text = String.format(Locale.US, "EV %+.1f", evReal),
                            color = if (evSteps == 0) Color(0xFF9E9EAC) else Color.White,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                    }
                    Slider(
                        value = evSteps.toFloat(),
                        onValueChange = {
                            evSteps = it.roundToInt()
                            cameraController.evCompensationSteps = evSteps
                            cameraController.updatePreview()
                            val (estS, estI) = cameraController.currentEstimatedFilmExposure()
                            liveEstShutterNs = estS
                            liveEstIso = estI
                        },
                        valueRange = cameraController.evRange.lower.toFloat()..cameraController.evRange.upper.toFloat(),
                        colors = SliderDefaults.colors(thumbColor = SafelightAmber, activeTrackColor = SafelightAmber)
                    )
                } else {
                    Text(
                        text = AppStrings.tr("MANUAL ISO $manualIso", "РУЧНОЙ ISO $manualIso"),
                        color = Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp
                    )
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
                            "MANUAL SHUTTER ${shutterPresetsNs[shutterIndex].second}",
                            "РУЧНАЯ ВЫДЕРЖКА ${shutterPresetsNs[shutterIndex].second}"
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

        // FLOATING OVERLAY 2: Bottom Film / Recipes / Scanner Sheet (floats over lower liveview without shifting it!)
        androidx.compose.animation.AnimatedVisibility(
            visible = showFilmDrawer,
            enter = expandVertically(expandFrom = Alignment.Bottom) + fadeIn(),
            exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 138.dp, start = 10.dp, end = 10.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xF0121218))
                    .border(1.dp, stockPalette.accent.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                    .padding(vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TabChip(AppStrings.tabRecipes, selectorTab == 0, Modifier.weight(1f)) { selectorTab = 0 }
                    TabChip(AppStrings.tabFilm, selectorTab == 1, Modifier.weight(1f)) { selectorTab = 1 }
                    TabChip(AppStrings.tabScanner, selectorTab == 2, Modifier.weight(1f)) { selectorTab = 2 }
                }

                Spacer(Modifier.height(8.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .wrapContentHeight()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when (selectorTab) {
                        0 -> {
                            MyRecipesButton(onMyRecipes, activeCustomName != null)
                            LabRecipes.ALL.forEach { recipe ->
                                StyledRecipeCard(
                                    recipe = recipe,
                                    selected = recipe.id == activeRecipeId,
                                    isRussian = isRussian,
                                    onClick = { onSelectRecipe(recipe) }
                                )
                            }
                        }
                        1 -> {
                            FilmStocks.ALL.forEach { stock ->
                                StyledFilmStockCard(
                                    stock = stock,
                                    selected = stock.id == selectedStock.id,
                                    onClick = { onSelectStock(stock) }
                                )
                            }
                        }
                        else -> {
                            ScannerProfiles.ALL.forEach { sc ->
                                StyledScannerCard(
                                    scanner = sc,
                                    activeStock = selectedStock,
                                    selected = sc.id == selectedScanner.id,
                                    onClick = { onSelectScanner(sc) }
                                )
                            }
                        }
                    }
                }
            }
        }
    } // End Outer Box

    // Deep App Settings Dialog (separates app preferences from the live shooting HUD)
    if (showAppSettings) {
        AlertDialog(
            onDismissRequest = { showAppSettings = false },
            containerColor = PanelBg,
            titleContentColor = SafelightAmber,
            textContentColor = Color.White,
            title = {
                Text(
                    AppStrings.tr("SilverLab — App Settings", "SilverLab — Настройки приложения"),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = AppStrings.tr("INTERFACE & TOOLS", "ИНТЕРФЕЙС И ИНСТРУМЕНТЫ"),
                        color = Color(0xFF8E8E9C),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp
                    )
                    // Language toggle
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF1C1C24))
                            .border(1.dp, Color(0xFF2E2E3A), RoundedCornerShape(10.dp))
                            .clickable { onToggleLanguage() }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = AppStrings.tr("Language / Язык", "Язык интерфейса"),
                            color = Color.White,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                        Text(
                            text = if (isRussian) "РУССКИЙ" else "ENGLISH",
                            color = SafelightAmber,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.5.sp
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                showAppSettings = false
                                onboardingStep = 0
                                showOnboarding = true
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(
                                AppStrings.tr("GUIDE", "ГИД"),
                                color = SafelightAmber,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                maxLines = 1
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                showAppSettings = false
                                showDiagnostics = true
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                        ) {
                            Text(
                                AppStrings.tr("DIAGNOSTICS", "ДИАГНОСТИКА"),
                                color = PeakingCyan,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                maxLines = 1
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            showAppSettings = false
                            showCredits = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            AppStrings.tr("ABOUT & LICENCES", "О ПРИЛОЖЕНИИ И ЛИЦЕНЗИИ"),
                            color = Color(0xFFD0D0DC),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp
                        )
                    }

                    HorizontalDivider(color = Color(0xFF282832))

                    Text(
                        text = AppStrings.tr("ENGINE & EXPORT DEFAULTS", "ДВИЖОК И ЭКСПОРТ ПО УМОЛЧАНИЮ"),
                        color = Color(0xFF8E8E9C),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp
                    )

                    AppSettingSwitchRow(
                        title = AppStrings.tr("Vulkan Ultra Lab (FP16)", "Vulkan Ultra Lab (FP16)"),
                        subtitle = AppStrings.tr("Shared film grain model • Vulkan compute", "Общая модель зерна • Vulkan Compute"),
                        checked = devSettings.ultraLabVulkan,
                        onCheckedChange = { onUpdateDevSettings(devSettings.copy(ultraLabVulkan = it)) }
                    )
                    AppSettingSwitchRow(
                        title = AppStrings.tr("Vintage 35mm Lens", "Винтажный объектив 35 мм"),
                        subtitle = AppStrings.tr("cos⁴ vignette, corner softness, lateral CA", "cos⁴ виньетка, мягкие края, хроматика"),
                        checked = devSettings.vintageLensEnabled,
                        onCheckedChange = { onUpdateDevSettings(devSettings.copy(vintageLensEnabled = it)) }
                    )
                    AppSettingSwitchRow(
                        title = AppStrings.tr("Ultra HDR (Gainmap)", "Ultra HDR (OLED Gainmap)"),
                        subtitle = AppStrings.tr("10-bit OLED highlight luminance map", "HDR-карта яркости для OLED-экранов"),
                        checked = devSettings.ultraHdrEnabled,
                        onCheckedChange = { onUpdateDevSettings(devSettings.copy(ultraHdrEnabled = it)) }
                    )
                    AppSettingSwitchRow(
                        title = AppStrings.tr("Darkroom Watermark", "Водяной знак внизу кадра"),
                        subtitle = AppStrings.tr("Stock, scanner & EXIF strip on export", "Плёнка, сканер и параметры на экспорте"),
                        checked = devSettings.watermarkEnabled,
                        onCheckedChange = { onUpdateDevSettings(devSettings.copy(watermarkEnabled = it)) }
                    )
                    AppSettingSwitchRow(
                        title = AppStrings.tr("35mm Quartz Date Stamp", "35-мм дата-штамп ('26)"),
                        subtitle = AppStrings.tr("Classic 1990s glowing orange LED date", "Классический оранжевый штамп даты"),
                        checked = devSettings.dateStampEnabled,
                        onCheckedChange = { onUpdateDevSettings(devSettings.copy(dateStampEnabled = it)) }
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showAppSettings = false }) {
                    Text(AppStrings.tr("CLOSE", "ЗАКРЫТЬ"), color = SafelightAmber, fontFamily = FontFamily.Monospace)
                }
            }
        )
    }

    if (showDiagnostics) {
        AlertDialog(
            onDismissRequest = { showDiagnostics = false },
            containerColor = PanelBg,
            titleContentColor = SafelightAmber,
            textContentColor = Color.White,
            title = {
                Text(
                    AppStrings.tr("SilverLab 0.41.0 — Diagnostics & Tools", "SilverLab 0.41.0 — Диагностика и тесты"),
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
                            "• Adaptive Burst: ${com.silverlab.film.engine.DeviceTier.current.recommendedBurstFrames}x RAW, Export max: ${com.silverlab.film.engine.DeviceTier.current.exportMaxDim}px\n• Vulkan 1.1 • FP32 grain • Ultra HDR",
                            "• Адаптивный Burst: ${com.silverlab.film.engine.DeviceTier.current.recommendedBurstFrames}× RAW, макс. экспорт: ${com.silverlab.film.engine.DeviceTier.current.exportMaxDim}px\n• Vulkan 1.1 • зерно FP32 • Ultra HDR"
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
            AppStrings.tr("1/4 • Pure RAW, Burst 6× & Optics", "1/4 • Чистый RAW, Серия 6× и Оптика"),
            AppStrings.tr("2/4 • Zero-Shift Drawers & Film Cards", "2/4 • Плавающие панели и Карточки плёнок"),
            AppStrings.tr("3/4 • Vulkan 1.1 Ultra Lab (FP16)", "3/4 • Физика Vulkan 1.1 Ultra Lab (FP16)"),
            AppStrings.tr("4/4 • Lab Recipes, ORIG & Microscope", "4/4 • Новые рецепты, «ОРИГ» и Микроскоп")
        )
        val bodies = listOf(
            AppStrings.tr(
                "SilverLab bypasses smartphone ISP smoothing and captures pure linear Bayer RAW.\n\n• Use 1× RAW in daylight and BURST 6× (Night Halide) indoors/at night for +2..2.5 EV cleaner shadows.\n• Tap zoom pills (0.7× / 1× / 3.3×) to open a compact 35mm-equivalent focal bubble (15–73mm).\n• Press Volume Up / Down as a physical shutter button.",
                "SilverLab обходит цифровой ISP смартфона и снимает линейный Bayer RAW.\n\n• Днём используйте 1× RAW, а в помещении и ночью — СЕРИЯ 6× (+2..2.5 стопа чистых теней без «мыла»).\n• Нажатие на активный зум (0.7× / 1× / 3.3×) открывает компактный пузырь эквивалентных фокусных (15–73mm).\n• Кнопки громкости работают как физический спуск затвора."
            ),
            AppStrings.tr(
                "Viewfinder panels float smoothly above the frame so your composition never jumps:\n\n• Top ⚙️ button opens viewfinder tools (Grid, Peaking, Histogram, Manual ISO/Shutter & GUIDE).\n• Bottom FILM / RECIPES bar opens color-coded 35mm canisters, lab recipes, and optical scanners with distinct box-art gradients.",
                "Все меню всплывают поверх видоискателя полупрозрачным слоем — кадр никогда не дёргается:\n\n• Кнопка ⚙️ сверху открывает инструменты (сетка, пикинг, гистограмма, ручной ISO/выдержка и ГИД).\n• Кнопка ПЛЁНКА / РЕЦЕПТЫ снизу открывает карточки катушек 35мм, рецептов и сканеров с фирменными цветами и иконками."
            ),
            AppStrings.tr(
                "Vulkan computes film grain from the same developed densities as OpenGL ES. Both use the same physical grid and sample budget. Unsupported devices use OpenGL ES.",
                "Vulkan рассчитывает зерно по тем же плотностям эмульсии, что и OpenGL ES. Масштаб зерна и число лучей одинаковы. Если Vulkan недоступен, используется OpenGL ES."
            ),
            AppStrings.tr(
                "• 10 updated ★ RECIPES combine sampled C1+C2 paper LUTs, 33³ spectral 3D LUTs, 7-EV latent tables, Vintage 35mm optics & Ultra HDR.\n• In Darkroom, tap ORIG to compare against pure linear RAW, or drag inside GRAIN 4×–16× to inspect silver crystals anywhere on the negative.\n• Tap ⚙️ -> (i) -> EXPORT LOGS anytime to save a diagnostic report.",
                "• 10 обновлённых ★ РЕЦЕПТОВ используют замеры фотобумаги C1+C2, спектральные 33³ 3D LUT, таблицы 7-EV, винтажную 35мм оптику и Ultra HDR.\n• В проявочной кнопка ОРИГ показывает исходный RAW без эмуляции, а лупу ЗЕРНО 4×–16× можно свободно двигать пальцем по всему кадру.\n• В ⚙️ → Диагностика доступен самотест и ЭКСПОРТ ЛОГОВ."
            )
        )
        val safeStep = onboardingStep.coerceIn(0, titles.lastIndex)
        AlertDialog(
            onDismissRequest = {
                prefs.edit().putBoolean("onboarding_seen_0391", true).apply()
                showOnboarding = false
            },
            containerColor = PanelBg,
            titleContentColor = SafelightAmber,
            textContentColor = Color.White,
            title = { Text(titles[safeStep], fontFamily = FontFamily.Monospace, fontSize = 13.5.sp) },
            text = {
                Text(
                    text = bodies[safeStep],
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    color = Color(0xFFD0D0DC)
                )
            },
            dismissButton = {
                Row {
                    if (safeStep > 0) {
                        TextButton(onClick = { onboardingStep = (safeStep - 1).coerceAtLeast(0) }) {
                            Text(AppStrings.tr("← BACK", "← НАЗАД"), color = PeakingCyan, fontFamily = FontFamily.Monospace)
                        }
                    }
                    TextButton(onClick = {
                        prefs.edit().putBoolean("onboarding_seen_0391", true).apply()
                        showOnboarding = false
                    }) {
                        Text(AppStrings.tr("SKIP", "ПРОПУСТИТЬ"), color = Color(0xFF9A9AA6), fontFamily = FontFamily.Monospace)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (safeStep < titles.lastIndex) {
                        onboardingStep = safeStep + 1
                    } else {
                        prefs.edit().putBoolean("onboarding_seen_0391", true).apply()
                        showOnboarding = false
                    }
                }) {
                    Text(
                        text = if (safeStep < titles.lastIndex) AppStrings.tr("NEXT →", "ДАЛЕЕ →") else AppStrings.tr("START SHOOTING", "НАЧАТЬ"),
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
                    AppStrings.tr("SilverLab 0.41.0 — About & Credits", "SilverLab 0.41.0 — О приложении и лицензии"),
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
                            "reduced to fields used by SilverLab; a few curves resampled to one logExposure grid.\n" +
                            "Source: github.com/dhaliwalx/fotufilm-engine (20 sampled profiles).",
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
                            "Licensed CC BY-SA 4.0 — Modified by SilverLab (v3.4–v3.6).\n" +
                            "Includes Pocket Spektra paper LUT pairs (6), OpenSourceLuts _sk (4), " +
                            "and 7-EV spectral + grain tables via relaxer12/latent-spectral-tables (all 12 stocks).",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = Color(0xFFB8B8C4)
                    )
                    Text(
                        text = "HP5 Plus +2 scan statistics: Pontus Fyhr, grainifier (CC BY 4.0), adapted as density-dependent filters.\n" +
                            "D65 negative inspection: fitted to negicc IT8 measurements (Sony ILCE-7RM4).\n" +
                            "None of these LUTs or scanner profiles represent a universal real lab scanner calibration.\n" +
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

@Composable
private fun ShootingIconToggle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) activeColor.copy(alpha = 0.16f) else Color(0xFF1C1C24))
            .border(
                1.dp,
                if (active) activeColor else Color(0xFF343442),
                RoundedCornerShape(12.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) activeColor else Color(0xFF9A9AA8),
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = label,
            color = if (active) activeColor else Color(0xFF9A9AA8),
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 7.5.sp,
            maxLines = 1
        )
    }
}

@Composable
private fun AppSettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                text = title,
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.5.sp
            )
            Text(
                text = subtitle,
                color = Color(0xFF8E8E9C),
                fontSize = 9.5.sp,
                lineHeight = 12.sp
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = SafelightAmber)
        )
    }
}
