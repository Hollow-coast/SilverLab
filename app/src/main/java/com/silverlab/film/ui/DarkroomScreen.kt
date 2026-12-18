package com.silverlab.film.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.engine.DevelopmentSettings
import com.silverlab.film.engine.FilmFormat
import com.silverlab.film.engine.FilmProfileRepository
import com.silverlab.film.engine.FilmStocks
import com.silverlab.film.engine.GrainMode
import com.silverlab.film.engine.scanSpectrumAvailable
import com.silverlab.film.engine.effectiveGrainMode
import com.silverlab.film.engine.rms48Available
import com.silverlab.film.engine.ReferenceMeasurements
import com.silverlab.film.engine.ScanCalibration
import com.silverlab.film.engine.LabRecipe
import com.silverlab.film.engine.LabRecipes
import com.silverlab.film.engine.LatentProfileRepository
import com.silverlab.film.engine.Lut3DRepository
import com.silverlab.film.engine.PaperLutRepository
import com.silverlab.film.engine.ScannerProfiles
import com.silverlab.film.raw.RawFrame
import com.silverlab.film.storage.ExportFormat
import java.util.Locale

private val SafelightAmber = Color(0xFFE88D4F)
private val MicroscopeCyan = Color(0xFF26F7C7)
private val MonteCarloGold = Color(0xFFFFD166)
private val DarkroomBg = Color(0xFF0B0B0D)
private val PanelBg = Color(0xFF16161A)

@Composable
fun DarkroomScreen(
    rawFrame: RawFrame,
    hp5AssumedSeconds: Double?,
    onHp5DurationChange: (Double?) -> Unit,
    developedBitmap: Bitmap?,
    settings: DevelopmentSettings,
    activeRecipeId: String?,
    microscopeZoom: Int,
    microscopeCenter: Offset,
    auto3dMonteCarlo: Boolean,
    is3dComplete: Boolean,
    crystalsBillions: Float,
    monteCarloProgress: Int?,
    isDeveloping: Boolean,
    lastDevelopTimeMs: Long,
    saveStatus: String?,
    onDismissSaveStatus: () -> Unit = {},
    errorMessage: String?,
    onDismissError: () -> Unit,
    onToggleAuto3d: () -> Unit,
    onSelectRecipe: (LabRecipe) -> Unit,
    onMyRecipes: () -> Unit,
    activeCustomName: String?,
    onSettingsChange: (DevelopmentSettings) -> Unit,
    onMicroscopeChange: (Int, Offset) -> Unit,
    onTrigger3dNow: () -> Unit,
    originalRawBitmap: Bitmap? = null,
    rawCompareMode: Int = 0, // 0 = Film, 1 = Split Curtain (RAW | FILM), 2 = Full Original RAW
    onCycleRawCompareMode: () -> Unit = {},
    onImportDng: (() -> Unit)? = null,
    onSaveNegative: (() -> Unit)? = null,
    isSavingNegative: Boolean = false,
    onSaveToGallery: (ExportFormat) -> Unit,
    onBack: () -> Unit
) {
    BackHandler {
        if (microscopeZoom > 1) {
            onMicroscopeChange(1, Offset(0.5f, 0.5f))
        } else {
            onBack()
        }
    }

    var activeTab by remember { mutableIntStateOf(0) }
    var splitFraction by remember { mutableFloatStateOf(0.50f) }
    val rms48Loupe = microscopeZoom > 1 && settings.effectiveGrainMode == GrainMode.RMS_48 &&
        settings.referenceD76Minutes == null
    val rms48LoupeTitle = if (rms48Loupe) AppStrings.tr(
        "RMS 48 µm GRAIN · ${microscopeZoom}×",
        "ЗЕРНО RMS 48 мкм · ${microscopeZoom}×"
    ) else null

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkroomBg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = {
                if (microscopeZoom > 1) onMicroscopeChange(1, Offset(0.5f, 0.5f))
                else onBack()
            }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                val modeTitle = when {
                    rms48LoupeTitle != null -> rms48LoupeTitle
                    microscopeZoom > 1 -> AppStrings.tr(
                        "3D POISSON MICROSCOPE (${microscopeZoom}× • 24 RAYS/PX)",
                        "3D МИКРОСКОП ЗЕРНА (${microscopeZoom}× • 24 ЛУЧА/PX)"
                    )
                    settings.viewAsNegative && settings.stock.isReversal -> AppStrings.tr(
                        "E-6 POSITIVE SLIDE LIGHT TABLE",
                        "ПРОСМОТР СЛАЙДА E-6"
                    )
                    settings.referenceD76Minutes != null -> AppStrings.tr("D-76 REFERENCE NEGATIVE", "ПАСПОРТНЫЙ НЕГАТИВ D‑76")
                    settings.viewAsNegative -> AppStrings.tr(
                        "${settings.stock.process} DEVELOPED NEGATIVE",
                        "ПРОЯВЛЕННЫЙ НЕГАТИВ ${settings.stock.process}"
                    )
                    is3dComplete -> String.format(
                        Locale.US,
                        AppStrings.tr("✓ %.1fB GRAIN SAMPLES", "✓ %.1f млрд КРИСТАЛЛОВ"),
                        crystalsBillions
                    )
                    else -> "${settings.stock.name} → ${settings.scanner.name.substringBefore(" (")}"
                }
                Text(
                    text = rms48LoupeTitle ?: modeTitle.uppercase(),
                    color = when {
                        microscopeZoom > 1 -> MicroscopeCyan
                        is3dComplete -> MonteCarloGold
                        else -> SafelightAmber
                    },
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${rawFrame.summaryString()} • ${lastDevelopTimeMs}ms GPU",
                    color = Color(0xFF8E8E9A),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (rawFrame.isPureBayer || rawFrame.isLinearRgb16) {
                        Text(rawNoiseCaption(rawFrame.noiseAssessment), color = Color(0xFF8E8E9A),
                            fontFamily = FontFamily.Monospace, fontSize = 8.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false))
                    }
                    RawCodeLevelsAction(rawFrame)
                }
            }

            if (onImportDng != null) {
                IconButton(onClick = onImportDng) {
                    Icon(
                        Icons.Default.PhotoLibrary,
                        contentDescription = AppStrings.tr("Import RAW or density negative", "Открыть RAW или негатив плотности"),
                        tint = Color(0xFFB8B8C8),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            // Roadmap 1.2: export menu — JPEG/Ultra HDR, PNG 16-bit, TIFF 16-bit print masters.
            var showExportMenu by remember { mutableStateOf(false) }
            val uhdrActive = settings.referenceD76Minutes == null && settings.ultraHdrEnabled &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            Box {
                IconButton(onClick = { showExportMenu = true }, enabled = developedBitmap != null && !isSavingNegative) {
                    Icon(
                        Icons.Default.Download,
                        contentDescription = AppStrings.exportMenuTitle,
                        tint = SafelightAmber
                    )
                }
                DropdownMenu(
                    expanded = showExportMenu,
                    onDismissRequest = { showExportMenu = false },
                    containerColor = PanelBg
                ) {
                    if (settings.referenceD76Minutes != null && onSaveNegative != null) {
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(AppStrings.tr("Density negative (.slneg)","Негатив плотности (.slneg)"),
                                        color=Color.White,fontSize=12.sp,fontFamily=FontFamily.Monospace)
                                    Text(AppStrings.tr("Full frame · Downloads/SilverLab","Полный кадр · Downloads/SilverLab"),
                                        color=Color(0xFF8E8E9A),fontSize=9.sp,fontFamily=FontFamily.Monospace)
                                }
                            },
                            onClick = {showExportMenu=false; onSaveNegative()}
                        )
                        HorizontalDivider(color = Color(0xFF2A2A32))
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = if (uhdrActive) AppStrings.exportJpegUltraHdr else AppStrings.exportJpeg,
                                color = Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp
                            )
                        },
                        onClick = {
                            showExportMenu = false
                            onSaveToGallery(ExportFormat.JPEG)
                        }
                    )
                    HorizontalDivider(color = Color(0xFF2A2A32))
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = AppStrings.exportPng16,
                                    color = Color.White,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                                Text(
                                    text = AppStrings.exportHiBitNote,
                                    color = Color(0xFF8E8E9A),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp
                                )
                            }
                        },
                        onClick = {
                            showExportMenu = false
                            onSaveToGallery(ExportFormat.PNG16)
                        }
                    )
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = AppStrings.exportTiff16,
                                    color = Color.White,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp
                                )
                                Text(
                                    text = AppStrings.exportHiBitNote,
                                    color = Color(0xFF8E8E9A),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp
                                )
                            }
                        },
                        onClick = {
                            showExportMenu = false
                            onSaveToGallery(ExportFormat.TIFF16)
                        }
                    )
                }
            }
        }

        // Main Film Viewport
        val latestCenter by rememberUpdatedState(microscopeCenter)
        val latestOnMicroscopeChange by rememberUpdatedState(onMicroscopeChange)
        val latestCompareMode by rememberUpdatedState(rawCompareMode)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 10.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black)
                .clipToBounds()
                .pointerInput(microscopeZoom, rawCompareMode == 1) {
                    if (latestCompareMode == 1) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val w = size.width.coerceAtLeast(1).toFloat()
                            splitFraction = (splitFraction + dragAmount.x / w).coerceIn(0.06f, 0.94f)
                        }
                    } else if (microscopeZoom > 1) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val c = latestCenter
                            val sensX = 1.0f / (size.width.coerceAtLeast(1) * microscopeZoom.toFloat())
                            val sensY = 1.0f / (size.height.coerceAtLeast(1) * microscopeZoom.toFloat())
                            val halfSpan = 0.5f / microscopeZoom.toFloat()
                            val newX = (c.x - dragAmount.x * sensX)
                                .coerceIn(halfSpan, 1f - halfSpan)
                            val newY = (c.y - dragAmount.y * sensY)
                                .coerceIn(halfSpan, 1f - halfSpan)
                            latestOnMicroscopeChange(microscopeZoom, Offset(newX, newY))
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (rawCompareMode == 2 && originalRawBitmap != null) {
                Image(
                    bitmap = originalRawBitmap.asImageBitmap(),
                    contentDescription = "Original Linear RAW",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            } else if (developedBitmap != null) {
                Image(
                    bitmap = developedBitmap.asImageBitmap(),
                    contentDescription = "Developed Film",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // v0.40.0: Interactive Before/After Split-Screen Curtain (Left = Pure RAW, Right = Developed Film)
            if (rawCompareMode == 1 && originalRawBitmap != null && developedBitmap != null) {
                Image(
                    bitmap = originalRawBitmap.asImageBitmap(),
                    contentDescription = "Original RAW Split",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .drawWithContent {
                            clipRect(right = size.width * splitFraction) {
                                this@drawWithContent.drawContent()
                            }
                        }
                )
                androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
                    val x = size.width * splitFraction
                    drawLine(
                        color = SafelightAmber,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = 2.5.dp.toPx()
                    )
                    drawCircle(
                        color = Color(0xEE141418),
                        radius = 16.dp.toPx(),
                        center = Offset(x, size.height * 0.5f)
                    )
                    drawCircle(
                        color = SafelightAmber,
                        radius = 16.dp.toPx(),
                        center = Offset(x, size.height * 0.5f),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx())
                    )
                    val cy = size.height * 0.5f
                    val d = 5.dp.toPx()
                    drawLine(SafelightAmber, Offset(x - d * 1.4f, cy), Offset(x - d * 0.5f, cy - d), 2.dp.toPx())
                    drawLine(SafelightAmber, Offset(x - d * 1.4f, cy), Offset(x - d * 0.5f, cy + d), 2.dp.toPx())
                    drawLine(SafelightAmber, Offset(x + d * 1.4f, cy), Offset(x + d * 0.5f, cy - d), 2.dp.toPx())
                    drawLine(SafelightAmber, Offset(x + d * 1.4f, cy), Offset(x + d * 0.5f, cy + d), 2.dp.toPx())
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .background(Color(0xCC16161C), RoundedCornerShape(6.dp))
                        .border(1.dp, Color(0xFFB8B8C8), RoundedCornerShape(6.dp))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text("RAW", color = Color.White, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 9.sp)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .background(Color(0xCC1C140C), RoundedCornerShape(6.dp))
                        .border(1.dp, SafelightAmber, RoundedCornerShape(6.dp))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = settings.stock.name.substringAfter(" ").uppercase(Locale.US),
                        color = SafelightAmber,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.sp
                    )
                }
            }

            if (microscopeZoom > 1) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .background(Color(0xCC061814), RoundedCornerShape(8.dp))
                        .border(1.dp, MicroscopeCyan, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = rms48LoupeTitle ?: AppStrings.tr(
                            "BOOLEAN POISSON GRAIN (${microscopeZoom}×)",
                            "3D-ЗЕРНО (${microscopeZoom}×)"
                        ),
                        color = MicroscopeCyan,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp
                    )
                    Text(
                        text = String.format(
                            Locale.US,
                            AppStrings.tr(
                                "Drag to inspect grain • (%.2f, %.2f)",
                                "Тяните для осмотра зерна • (%.2f, %.2f)"
                            ),
                            microscopeCenter.x,
                            microscopeCenter.y
                        ),
                        color = Color(0xFFB8EFE2),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp
                    )
                }
            }

            // Live high-sample render progress bar & grain-sample counter
            if (isDeveloping) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xE612100A))
                        .border(1.dp, if (monteCarloProgress != null) MonteCarloGold else SafelightAmber, RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (monteCarloProgress != null) {
                        Text(
                            text = String.format(
                                Locale.US,
                                AppStrings.tr(
                                    "HQ GRAIN RENDER: %.1fB SAMPLES (%d%%)",
                                    "HQ ПРОЯВКА ЗЕРНА: %.1f млрд (%d%%)"
                                ),
                                crystalsBillions,
                                monteCarloProgress
                            ),
                            color = MonteCarloGold,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { (monteCarloProgress / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .width(210.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            color = MonteCarloGold,
                            trackColor = Color(0xFF332B14)
                        )
                    } else {
                        Text(
                            text = AppStrings.tr("LATENT PREVIEW...", "ПРЕДПРОСМОТР..."),
                            color = SafelightAmber,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            fontSize = 9.sp
                        )
                    }
                }
            }

            if (rawCompareMode == 2) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .background(Color(0xDD1A1A22), RoundedCornerShape(8.dp))
                        .border(1.dp, Color(0xFFE0E0EA), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = AppStrings.tr("RAW ORIGINAL · NO EMULATION", "ОРИГИНАЛ RAW · БЕЗ ЭМУЛЯЦИИ"),
                        color = Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp
                    )
                }
            }

            // Bottom Viewport Action Pills: ORIG/SPLIT | NEGATIVE | GRAIN MICROSCOPE | HQ 3D
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 6.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val cmpBg = when (rawCompareMode) {
                    1 -> Color(0xDD122826)
                    2 -> Color(0xFFE8E8F0)
                    else -> Color(0xDD16161A)
                }
                val cmpBorder = when (rawCompareMode) {
                    1 -> MicroscopeCyan
                    2 -> Color.White
                    else -> Color(0xFF4A4A55)
                }
                val cmpTextColor = when (rawCompareMode) {
                    1 -> MicroscopeCyan
                    2 -> Color.Black
                    else -> Color.White
                }
                val cmpLabel = when (rawCompareMode) {
                    1 -> AppStrings.tr("A│B", "А│Б")
                    2 -> AppStrings.tr("ORIG ●", "ОРИГ ●")
                    else -> AppStrings.tr("ORIG", "ОРИГ")
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(cmpBg)
                        .border(1.dp, cmpBorder, RoundedCornerShape(20.dp))
                        .clickable { onCycleRawCompareMode() }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = cmpLabel,
                        color = cmpTextColor,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                val negLabel = when {
                    settings.referenceD76Minutes != null -> "D-76 ●"
                    settings.viewAsNegative && settings.stock.isReversal -> AppStrings.tr("E-6 ●", "E-6 ●")
                    settings.viewAsNegative -> "${AppStrings.negative} ●"
                    else -> AppStrings.negative
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (settings.displaysNegative) SafelightAmber else Color(0xDD16161A))
                        .border(1.dp, SafelightAmber, RoundedCornerShape(20.dp))
                        .clickable(enabled = settings.referenceD76Minutes == null) { onSettingsChange(settings.copy(viewAsNegative = !settings.viewAsNegative)) }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = negLabel,
                        color = if (settings.displaysNegative) Color.Black else Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                val microActive = microscopeZoom > 1
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (microActive) MicroscopeCyan else Color(0xDD16161A))
                        .border(1.dp, if (microActive) MicroscopeCyan else Color(0xFF4A4A55), RoundedCornerShape(20.dp))
                        .clickable {
                            val nextZoom = when (microscopeZoom) {
                                1 -> 4
                                4 -> 8
                                8 -> 16
                                else -> 1
                            }
                            val nextCenter = if (nextZoom == 1) Offset(0.5f, 0.5f) else microscopeCenter
                            onMicroscopeChange(nextZoom, nextCenter)
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Default.Search,
                        contentDescription = "Microscope",
                        tint = if (microActive) Color.Black else Color.White,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = "${AppStrings.grainPrefix} ${microscopeZoom}×",
                        color = if (microActive) Color.Black else Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }

                // Opt-in high-sample (16/24-ray) grain render toggle / manual trigger
                if (settings.referenceD76Minutes == null) Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (auto3dMonteCarlo || is3dComplete) MonteCarloGold else Color(0xDD16161A))
                        .border(1.dp, MonteCarloGold, RoundedCornerShape(20.dp))
                        .clickable {
                            if (!auto3dMonteCarlo && !is3dComplete) {
                                onTrigger3dNow()
                            }
                            onToggleAuto3d()
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.Default.AutoAwesome,
                        contentDescription = "HQ 3D grain render",
                        tint = if (auto3dMonteCarlo || is3dComplete) Color.Black else MonteCarloGold,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = if (auto3dMonteCarlo) AppStrings.hqOn else AppStrings.hqOff,
                        color = if (auto3dMonteCarlo || is3dComplete) Color.Black else MonteCarloGold,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            if (errorMessage != null) {
                Text(
                    text = "⚠ $errorMessage  (tap to dismiss)",
                    color = Color(0xFFFF8A8A),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 56.dp, start = 10.dp, end = 10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xEE260808))
                        .clickable { onDismissError() }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            if (saveStatus != null) {
                Text(
                    text = saveStatus,
                    color = Color(0xFF9EF0A8),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = if (errorMessage != null) 98.dp else 56.dp, start = 10.dp, end = 10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xEE0B1F10), RoundedCornerShape(8.dp))
                        .clickable { onDismissSaveStatus() }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        // 4 Darkroom Tabs: [★ RECIPES] | [FILM] | [SCANNER] | [SLIDERS]
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            DarkroomTabButton(AppStrings.tabRecipes, activeTab == 0, Modifier.weight(1.1f)) { activeTab = 0 }
            DarkroomTabButton(AppStrings.tabFilm, activeTab == 1, Modifier.weight(0.9f)) { activeTab = 1 }
            DarkroomTabButton(AppStrings.tabScanner, activeTab == 2, Modifier.weight(1f)) { activeTab = 2 }
            DarkroomTabButton(AppStrings.tabSliders, activeTab == 3, Modifier.weight(1f)) { activeTab = 3 }
        }

        // Responsive Control Deck
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (activeTab == 3) Modifier.height(236.dp) else Modifier.wrapContentHeight())
                .padding(start = 10.dp, end = 10.dp, bottom = 6.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(PanelBg)
                .padding(12.dp)
        ) {
            when (activeTab) {
                0 -> {
                    val activeRecipe = LabRecipes.ALL.firstOrNull { it.id == activeRecipeId }
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF0E0E12))
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            val isRu = AppStrings.isRussian
                            Text(
                                text = activeRecipe?.let { "★ ${it.name} [${it.displayTag(isRu)}]" }
                                    ?: activeCustomName?.let(AppStrings::customRecipeTitle) ?: AppStrings.tr(
                                        "CUSTOM LAB COMBINATION (${settings.stock.name})",
                                        "СВОЯ КОМБИНАЦИЯ (${settings.stock.name})"
                                    ),
                                color = SafelightAmber,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = activeRecipe?.displayDescription(isRu)
                                    ?: if (activeCustomName != null) "${settings.stock.name} · ${settings.scanner.name}" else AppStrings.tr(
                                        "Pick any ready-made lab recipe below, then fine-tune in FILM / SCANNER / SLIDERS.",
                                        "Выберите готовый рецепт ниже и при желании подстройте во вкладках ПЛЁНКА / СКАНЕР / НАСТРОЙКИ."
                                    ),
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(Modifier.height(10.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MyRecipesButton(onMyRecipes, activeCustomName != null)
                            (LabRecipes.FOUNDATION + LabRecipes.CREATIVE).forEach { recipe ->
                                StyledRecipeCard(
                                    recipe = recipe,
                                    selected = recipe.id == activeRecipeId,
                                    isRussian = AppStrings.isRussian,
                                    onClick = { onSelectRecipe(recipe) }
                                )
                            }
                        }
                    }
                }

                1 -> {
                    val s = settings.stock
                    val profile = FilmProfileRepository.profileFor(s)
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF0E0E12))
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${s.name} [${s.process}]",
                                    color = SafelightAmber,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = GrainProvenanceCaption.darkroom(settings, profile, settings.effectiveGrainMode, AppStrings.isRussian)
                                        + " • DIR ${(s.dirCouplerStrength * 100).toInt()}%",
                                    color = Color(0xFF9EF0A8),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    maxLines = 1
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "γ=(%.2f,%.2f,%.2f) • Dmin=(%.2f,%.2f,%.2f) • Dmax=%.2f",
                                    s.gammaR, s.gammaG, s.gammaB,
                                    s.dMinR, s.dMinG, s.dMinB,
                                    s.dMaxB
                                ),
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "BALANCE: FILM %dK • SCENE %dK • SCANNER WB %d%%",
                                    s.balanceCct, rawFrame.sceneCct, (settings.scannerWb * 100f).toInt()
                                ),
                                color = MicroscopeCyan,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(2.dp))
                            val sampledStatus = FilmProfileRepository.statusLabel(s)
                            val physical = profile?.physical
                            if (physical?.spectrum != null) {
                                val it8 = settings.inspectD65 && com.silverlab.film.engine.ScanCalibration.available(settings)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = when {
                                            it8 -> "IT8 D65 • 81 OFF"
                                            AppStrings.isRussian -> "Спектр • 81 длина волны (β)"
                                            else -> "Spectrum • 81 wavelengths (beta)"
                                        },
                                        color = MicroscopeCyan, fontSize = 11.sp,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Switch(checked = settings.spectral81 && !it8, enabled = !it8,
                                        onCheckedChange = { onSettingsChange(settings.copy(spectral81 = it)) })
                                }
                            }
                            var details by remember { mutableStateOf(false) }
                            Text(
                                text = (if (details) "− " else "+ ") +
                                    AppStrings.tr("Film profile and LUT", "Паспорт плёнки и LUT"),
                                modifier = Modifier.fillMaxWidth().clickable { details = !details }
                                    .padding(vertical = 12.dp),
                                color = MicroscopeCyan, fontSize = 12.sp
                            )
                            if (details) {
                                GrainProvenanceCaption.referenceDetails(settings, profile, AppStrings.isRussian)?.let { reference ->
                                    Text(reference, color = MicroscopeCyan, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
                                }
                                ReferenceMeasurements.mtfSummary(physical)?.let { summary ->
                                    Text(AppStrings.tr("Film reference · ", "Паспорт плёнки · ") + summary,
                                        color = MicroscopeCyan, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
                                    val band=ReferenceMeasurements.mtfRange(physical)
                                    Text(AppStrings.tr("— = no crossing within $band cy/mm", "— = нет пересечения в диапазоне $band цикл/мм"),
                                        color = Color.LightGray, fontSize = 9.sp)
                                }
                                val sourceName = when {
                                    sampledStatus != "SAMPLED" -> "Analytic"
                                    s.profileId == "portra160" -> "Kodak E-4051"
                                    else -> "Fotufilm"
                                }
                                val lutId = settings.outputLutId
                                val lutEntry = if (!lutId.isNullOrBlank() && !lutId.startsWith("latent:")) Lut3DRepository.entryForId(lutId) else null
                                val lutBadge = when {
                                    lutId != null && lutId.startsWith("latent:") -> "LUT: LATENT TABLE 7-EV • SOURCE: spektrafilm (CC BY-SA)"
                                    lutEntry != null -> "LUT: ${lutEntry.badgeLabel} • SOURCE: ${lutEntry.shortSource} (${lutEntry.licence})"
                                    else -> "LUT: NONE (ANALYTIC) • SOURCE: $sourceName"
                                }
                                Text(
                                    text = if (sampledStatus == "SAMPLED")
                                        if (physical == null) "SLFP v1 • ${s.profileId} • LUT 512"
                                        else "SLFP v2 • ${s.profileId} • ${physical.tables.keys.joinToString(" ")}"
                                    else
                                        "PROFILE: ANALYTIC (no sampled profile asset for this stock)",
                                    color = if (sampledStatus == "SAMPLED") Color(0xFF9EF0A8) else Color(0xFFFFC56E),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.sp,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = lutBadge,
                                    color = if (lutId != null) MicroscopeCyan else Color(0xFF9A9AA6),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.sp,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val favorites = FilmStocks.DARKROOM_FAVORITES
                            (favorites + (FilmStocks.ALL - favorites)).forEach { stock ->
                                StyledFilmStockCard(
                                    stock = stock,
                                    favorite = stock in favorites,
                                    selected = stock.id == s.id,
                                    onClick = { onSettingsChange(settings.copy(stock = stock,
                                        d76Minutes = settings.d76Minutes.takeIf { stock.profileId == "tmax100" },
                                        hp5Reciprocity = settings.hp5Reciprocity && stock.profileId == com.silverlab.film.raw.Hp5Reciprocity.PROFILE_ID)) }
                                )
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = AppStrings.filmGateHeader,
                            color = Color(0xFF9A9AA6),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilmFormat.entries.forEach { format ->
                                val active = format == settings.filmFormat
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(if (active) Color(0xFF261C15) else Color(0xFF1E1E24))
                                        .border(
                                            1.dp,
                                            if (active) SafelightAmber else Color(0xFF2E2E38),
                                            RoundedCornerShape(16.dp)
                                        )
                                        .clickable {
                                            onSettingsChange(settings.copy(filmFormat = format))
                                        }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        text = format.label,
                                        color = if (active) SafelightAmber else Color.White,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 9.sp
                                    )
                                }
                            }
                        }
                    }
                }

                2 -> if (settings.referenceD76Minutes != null) {
                    Text(AppStrings.tr("D-76 reference: neutral negative only. Scanner, paper and LUT are bypassed.",
                        "D‑76: только нейтральный негатив. Сканер, бумага и LUT не применяются."),
                        color = MicroscopeCyan, modifier = Modifier.padding(12.dp), fontSize = 12.sp)
                } else {
                    val sc = settings.scanner
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (ScanCalibration.available(settings)) {
                            Text(
                                text = "A7R IV · D65 · " + AppStrings.tr("Base-relative negative", "Негатив без маски") +
                                    if (settings.inspectD65) "  ●" else "  ○",
                                color = if (settings.inspectD65) MicroscopeCyan else Color.White,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { onSettingsChange(settings.copy(inspectD65 = !settings.inspectD65)) }
                                    .padding(10.dp),
                                fontSize = 12.sp
                            )
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0xFF0E0E12))
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${sc.name} [${sc.category}]",
                                    color = SafelightAmber,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = PaperLutRepository.stageLabel(settings.stock, sc),
                                    color = if (PaperLutRepository.renderPairFor(settings.stock, sc) != null) Color(0xFF9EF0A8) else Color(0xFFFFC56E),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.sp,
                                    maxLines = 1
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = sc.subtitle,
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (sc.lutCapable && sc.lutStockId != settings.stock.id) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "ANALYTIC FALLBACK: LUT needs stock ${sc.lutStockId}",
                                    color = Color(0xFFFFC56E),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ScannerProfiles.ALL.forEach { profile ->
                                StyledScannerCard(
                                    scanner = profile,
                                    activeStock = settings.stock,
                                    selected = profile.id == sc.id,
                                    onClick = { onSettingsChange(settings.copy(scanner = profile)) }
                                )
                            }
                        }

                        Spacer(Modifier.height(8.dp))
                        val outputLuts = remember { Lut3DRepository.availableEntries() }
                        val latentIds = remember { LatentProfileRepository.availableProfileIds().sorted() }
                        Text(
                            text = AppStrings.outputLutHeader,
                            color = Color(0xFF9A9AA6),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp
                        )
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val noneActive = settings.outputLutId == null
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (noneActive) Color(0xFF261C15) else Color(0xFF1E1E24))
                                    .border(1.dp, if (noneActive) SafelightAmber else Color(0xFF2E2E38), RoundedCornerShape(14.dp))
                                    .clickable { onSettingsChange(settings.copy(outputLutId = null)) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    text = AppStrings.none,
                                    color = if (noneActive) SafelightAmber else Color.White,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 9.sp
                                )
                            }
                            outputLuts.forEach { entry ->
                                val active = settings.outputLutId == entry.id
                                val isMit = entry.licence.equals("MIT", ignoreCase = true)
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (active) Color(0xFF122826) else Color(0xFF1E1E24))
                                        .border(
                                            1.dp,
                                            if (active) MicroscopeCyan else Color(0xFF2E2E38),
                                            RoundedCornerShape(14.dp)
                                        )
                                        .clickable { onSettingsChange(settings.copy(outputLutId = entry.id)) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        text = "${entry.referenceFilm} [${if (isMit) "MIT" else "CC BY-SA"}]",
                                        color = if (active) MicroscopeCyan else Color.White,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 9.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                            latentIds.forEach { lid ->
                                val fullId = "latent:$lid"
                                val active = settings.outputLutId == fullId
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (active) Color(0xFF261C15) else Color(0xFF1E1E24))
                                        .border(
                                            1.dp,
                                            if (active) MonteCarloGold else Color(0xFF2E2E38),
                                            RoundedCornerShape(14.dp)
                                        )
                                        .clickable { onSettingsChange(settings.copy(outputLutId = fullId)) }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Text(
                                        text = "7-EV ${lid.uppercase()} [CC BY-SA]",
                                        color = if (active) MonteCarloGold else Color.White,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 9.sp,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }

                else -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        DarkroomSlider(
                            label = AppStrings.slExposure,
                            valueText = String.format(Locale.US, "%+.2f EV", settings.exposureEv),
                            value = settings.exposureEv,
                            range = -2.5f..2.5f,
                            onValueChange = { onSettingsChange(settings.copy(exposureEv = it)) }
                        )
                        if (settings.stock.profileId == com.silverlab.film.raw.Hp5Reciprocity.PROFILE_ID) {
                            Hp5ReciprocityControls(
                                rawFrame, settings, hp5AssumedSeconds, onHp5DurationChange, onSettingsChange
                            )
                        }
                        val d76 = settings.referenceD76Minutes
                        if (settings.stock.profileId == "tmax100") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(AppStrings.tr("D-76 reference negative (beta)", "Паспортный негатив D‑76 (β)"),
                                    modifier = Modifier.weight(1f), color = MicroscopeCyan, fontSize = 11.sp)
                                Switch(checked = d76 != null, onCheckedChange = {
                                    onSettingsChange(settings.copy(d76Minutes = if (it) 7.5f else null))
                                })
                            }
                        }
                        if (d76 != null) {
                            Text(AppStrings.tr("Small tank · 20 °C · daylight · diffuse visual",
                                "Малый бак · 20 °C · дневной свет · диффузная плотность"),
                                color = MicroscopeCyan, fontSize = 10.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for ((t, name) in listOf(6f to "6", 7.5f to "7.5", 10f to "10")) {
                                    Text(name + AppStrings.tr(" min", " мин"),
                                        color = if (d76 == t) Color.Black else Color.White,
                                        modifier = Modifier.clip(RoundedCornerShape(6.dp))
                                            .background(if (d76 == t) SafelightAmber else Color(0xFF25252B))
                                            .clickable { onSettingsChange(settings.copy(d76Minutes = t)) }
                                            .padding(horizontal = 12.dp, vertical = 8.dp), fontSize = 11.sp)
                                }
                            }
                            DarkroomSlider(
                                label = AppStrings.tr("Development time", "Время проявки"),
                                valueText = String.format(Locale.US, "%.2f %s%s", d76, AppStrings.tr("min", "мин"),
                                    if (d76 in listOf(6f, 7.5f, 10f)) "" else AppStrings.tr(" · interpolated", " · интерполяция")),
                                value = d76, range = 6f..10f,
                                onValueChange = { onSettingsChange(settings.copy(d76Minutes = kotlin.math.round(it * 20f) / 20f)) }
                            )
                            Text(AppStrings.tr("logH −3.1…+0.6; outside: limited to the nearest measured boundary. Push, grain, vintage optics and print are bypassed.",
                                "logH −3,1…+0,6; за границами удерживается край измеренного диапазона. Пуш, зерно, оптика и печать не применяются."),
                                color = Color.LightGray, fontSize = 10.sp)
                        } else {
                        DarkroomSlider(
                            label = AppStrings.slScannerWb,
                            valueText = String.format(Locale.US, "%d%%", (settings.scannerWb * 100f).toInt()),
                            value = settings.scannerWb,
                            range = 0f..1f,
                            onValueChange = { onSettingsChange(settings.copy(scannerWb = it)) }
                        )
                        val effIso = (settings.stock.isoRating * Math.pow(2.0, settings.chemicalPushStops.toDouble())).toInt()
                        DarkroomSlider(
                            label = AppStrings.slPush(effIso),
                            valueText = String.format(Locale.US, "%+.1f ST", settings.chemicalPushStops),
                            value = settings.chemicalPushStops,
                            range = -1.5f..3.0f,
                            onValueChange = { onSettingsChange(settings.copy(chemicalPushStops = it)) }
                        )
                        DarkroomSlider(
                            label = AppStrings.slGrainScale,
                            valueText = String.format(Locale.US, "%.0f%%", settings.grainScale * 100f),
                            value = settings.grainScale,
                            range = 0f..2.0f,
                            onValueChange = { onSettingsChange(settings.copy(grainScale = it)) }
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            val hasLatentGrain = LatentProfileRepository.profileForStock(settings.stock)?.hasGrainTable == true
                            Text(
                                text = if (settings.scanSpectrumAvailable || settings.rms48Available) AppStrings.tr("GRAIN", "ЗЕРНО") else AppStrings.slGrainMode(hasLatentGrain),
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                GrainMode.entries.forEach { gm ->
                                    if (gm == GrainMode.SCAN_16 && !settings.scanSpectrumAvailable) return@forEach
                                    if (gm == GrainMode.RMS_48 && !settings.rms48Available) return@forEach
                                    val active = settings.effectiveGrainMode == gm
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (active) Color(0xFF261C15) else Color(0xFF1E1E24))
                                            .border(
                                                1.dp,
                                                if (active) SafelightAmber else Color(0xFF2E2E38),
                                                RoundedCornerShape(10.dp)
                                            )
                                            .clickable { onSettingsChange(settings.copy(grainMode = gm)) }
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                    ) {
                                        Text(
                                            text = when (gm) {
                                                GrainMode.PHYSICAL -> AppStrings.tr("PHYSICAL", "ФИЗИКА")
                                                GrainMode.RMS_48 -> "RMS 48 µm"
                                                GrainMode.SCAN_16 -> AppStrings.tr("SCAN 16", "СКАН 16")
                                                GrainMode.TABLE -> AppStrings.tr("TABLE", "ТАБЛИЦА")
                                            },
                                            color = if (active) SafelightAmber else Color.White,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 8.5.sp
                                        )
                                    }
                                }
                            }
                        }
                        if(settings.effectiveGrainMode==GrainMode.RMS_48) {
                            Text(AppStrings.tr("48 µm aperture RMS at one density. Texture and exposure response are modeled.",
                                "Паспортная RMS на апертуре 48 мкм в одной точке. Рисунок и отклик по плотности моделируются."),
                                color = Color.LightGray, fontSize = 10.sp)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = AppStrings.slUltraHdr,
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp
                            )
                            val uhdrSupported = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (uhdrSupported && settings.ultraHdrEnabled) Color(0xFF122826) else Color(0xFF1E1E24))
                                    .border(
                                        1.dp,
                                        if (uhdrSupported && settings.ultraHdrEnabled) MicroscopeCyan else Color(0xFF2E2E38),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable(enabled = uhdrSupported) {
                                        onSettingsChange(settings.copy(ultraHdrEnabled = !settings.ultraHdrEnabled))
                                    }
                                    .padding(horizontal = 10.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = when {
                                        !uhdrSupported -> "API 34+"
                                        settings.ultraHdrEnabled -> AppStrings.on
                                        else -> AppStrings.off
                                    },
                                    color = if (uhdrSupported && settings.ultraHdrEnabled) MicroscopeCyan else Color(0xFF8E8E9A),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 8.5.sp
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = AppStrings.slVintageLens,
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (settings.vintageLensEnabled) Color(0xFF261C15) else Color(0xFF1E1E24))
                                    .border(
                                        1.dp,
                                        if (settings.vintageLensEnabled) SafelightAmber else Color(0xFF2E2E38),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onSettingsChange(settings.copy(vintageLensEnabled = !settings.vintageLensEnabled)) }
                                    .padding(horizontal = 10.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = if (settings.vintageLensEnabled) AppStrings.on else AppStrings.off,
                                    color = if (settings.vintageLensEnabled) SafelightAmber else Color.White,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 8.5.sp
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = AppStrings.slWatermark,
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (settings.watermarkEnabled) Color(0xFF261C15) else Color(0xFF1E1E24))
                                    .border(
                                        1.dp,
                                        if (settings.watermarkEnabled) SafelightAmber else Color(0xFF2E2E38),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onSettingsChange(settings.copy(watermarkEnabled = !settings.watermarkEnabled)) }
                                    .padding(horizontal = 10.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = if (settings.watermarkEnabled) AppStrings.on else AppStrings.off,
                                    color = if (settings.watermarkEnabled) SafelightAmber else Color.White,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 8.5.sp
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = AppStrings.slDateStamp,
                                color = Color(0xFF9A9AA6),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (settings.dateStampEnabled) Color(0xFF2B140C) else Color(0xFF1E1E24))
                                    .border(
                                        1.dp,
                                        if (settings.dateStampEnabled) Color(0xFFFF6B2B) else Color(0xFF2E2E38),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .clickable { onSettingsChange(settings.copy(dateStampEnabled = !settings.dateStampEnabled)) }
                                    .padding(horizontal = 10.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = if (settings.dateStampEnabled) AppStrings.on else AppStrings.off,
                                    color = if (settings.dateStampEnabled) Color(0xFFFF7A3D) else Color.White,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 8.5.sp
                                )
                            }
                        }
                        if (com.silverlab.film.engine.VulkanComputeBridge.isAvailable) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = AppStrings.tr(
                                        "VULKAN ULTRA LAB (GRAIN)",
                                        "VULKAN ULTRA LAB (ЗЕРНО)"
                                    ),
                                    color = Color(0xFF9A9AA6),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 9.sp
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (settings.ultraLabVulkan) Color(0xFF152426) else Color(0xFF1E1E24))
                                        .border(
                                            1.dp,
                                            if (settings.ultraLabVulkan) Color(0xFF26F7C7) else Color(0xFF2E2E38),
                                            RoundedCornerShape(10.dp)
                                        )
                                        .clickable { onSettingsChange(settings.copy(ultraLabVulkan = !settings.ultraLabVulkan)) }
                                        .padding(horizontal = 10.dp, vertical = 3.dp)
                                ) {
                                    Text(
                                        text = if (settings.ultraLabVulkan) {
                                            "VK FP32"
                                        } else AppStrings.off,
                                        color = if (settings.ultraLabVulkan) Color(0xFF26F7C7) else Color.White,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 8.5.sp
                                    )
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(AppStrings.tr("Conserve optical energy (beta)", "Сохранение энергии света (β)"),
                                color = MicroscopeCyan, modifier = Modifier.weight(1f), fontSize = 11.sp)
                            Switch(checked = settings.conservativeOptics,
                                onCheckedChange = { onSettingsChange(settings.copy(conservativeOptics = it)) })
                        }
                        DarkroomSlider(
                            label = AppStrings.slHalation,
                            valueText = String.format(Locale.US, "%.0f%%", settings.halationScale * 100f),
                            value = settings.halationScale,
                            range = 0f..2.0f,
                            onValueChange = { onSettingsChange(settings.copy(halationScale = it)) }
                        )
                        DarkroomSlider(
                            label = AppStrings.slPrintContrast,
                            valueText = String.format(Locale.US, "%.2f", settings.printContrast),
                            value = settings.printContrast,
                            range = 0.65f..1.45f,
                            onValueChange = { onSettingsChange(settings.copy(printContrast = it)) }
                        )
                        }
                        DarkroomSlider(
                            label = AppStrings.slChromaDenoise,
                            valueText = String.format(Locale.US, "%.0f%%", settings.chromaDenoise * 100f),
                            value = settings.chromaDenoise,
                            range = 0.0f..1.0f,
                            onValueChange = { onSettingsChange(settings.copy(chromaDenoise = it)) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DarkroomTabButton(
    title: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) Color(0xFF261C15) else PanelBg)
            .border(1.dp, if (selected) SafelightAmber else Color(0xFF282832), RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(vertical = 7.dp, horizontal = 4.dp)
    ) {
        Text(
            text = title,
            color = if (selected) SafelightAmber else Color(0xFFB0B0BC),
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 9.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun DarkroomSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = Color(0xFFB0B0BC), fontFamily = FontFamily.Monospace, fontSize = 9.sp, maxLines = 1)
            Text(valueText, color = SafelightAmber, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 9.sp)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            modifier = Modifier.height(26.dp),
            colors = SliderDefaults.colors(
                thumbColor = SafelightAmber,
                activeTrackColor = SafelightAmber,
                inactiveTrackColor = Color(0xFF2D2D36)
            )
        )
    }
}

@Composable
private fun Hp5ReciprocityControls(
    frame: RawFrame,
    settings: DevelopmentSettings,
    assumedSeconds: Double?,
    changeDuration: (Double?) -> Unit,
    changeSettings: (DevelopmentSettings) -> Unit
) {
    val tr: (String, String) -> String = { en, ru -> AppStrings.tr(en, ru) }
    val law = com.silverlab.film.raw.Hp5Reciprocity
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(tr("HP5+ long-exposure reciprocity (beta)", "HP5+ · длинная выдержка (β)"),
            modifier = Modifier.weight(1f), color = MicroscopeCyan, fontSize = 11.sp)
        Switch(checked = settings.activeHp5Reciprocity, onCheckedChange = {
            if (!it) changeDuration(null)
            changeSettings(settings.copy(hp5Reciprocity = it))
        })
    }
    if (!settings.activeHp5Reciprocity) return
    val shutter = frame.hp5Shutter
    val measured = shutter.reportedSeconds
    val solution = law.resolve(settings.stock.profileId, true, shutter, assumedSeconds)
    val unit = tr("s", "с")
    if (solution != null) {
        val label = if (solution.assumed) tr("Assumed single RAW", "Задано: одиночный RAW") else tr("Actual Camera2 shutter", "Фактическая выдержка Camera2")
        Text(String.format(Locale.US, "%s: %.3f %s → %.3f %s; %+.3f EV", label, solution.seconds, unit,
            solution.equivalentSeconds, unit, solution.deltaEv), fontSize = 10.sp, color = MicroscopeCyan)
    } else {
        Text(tr("Inactive: no supported single-frame duration within the pilot range.",
            "Не применяется: нет подтверждённого времени одиночного кадра в диапазоне модели."),
            fontSize = 10.sp, color = Color.LightGray)
    }
    if (shutter.source == com.silverlab.film.raw.Hp5ShutterSource.IMPORTED_CFA_UNVERIFIED) {
        Text(tr("Imported Bayer: EXIF alone does not establish a single exposure.",
            "Импорт Bayer: EXIF сам по себе не доказывает, что снят один кадр."),
            fontSize = 10.sp, color = Color.LightGray)
        if (measured != null && law.equivalentDuration(measured) != null) {
            TextButton(onClick = { changeDuration(measured) }) {
                Text(String.format(Locale.US, "%s %.3f %s", tr("Confirm single shot using EXIF",
                    "Подтвердить одиночный кадр по EXIF"), measured, unit), fontSize = 10.sp)
            }
        }
        var manual by remember(frame) { mutableStateOf("") }
        val parsed = manual.replace(',', '.').toDoubleOrNull()
        val valid = parsed != null && law.equivalentDuration(parsed) != null
        OutlinedTextField(value = manual, onValueChange = { if (it.length <= 10) manual = it }, singleLine = true,
            label = { Text(tr("Assumed actual shutter (s)", "Заданная фактическая выдержка (с)"), fontSize = 10.sp) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
        Row {
            TextButton(onClick = { changeDuration(parsed) }, enabled = valid) {
                Text(tr("Use for this shot only", "Применить только к этому кадру"), fontSize = 10.sp)
            }
            if (assumedSeconds != null) TextButton(onClick = { changeDuration(null) }) {
                Text(tr("Clear", "Сбросить"), fontSize = 10.sp)
            }
        }
    }
    var metered by remember { mutableStateOf("10") }
    val recommendation = metered.replace(',', '.').toDoubleOrNull()?.let(law::recommendedDuration)
    OutlinedTextField(value = metered, onValueChange = { if (it.length <= 8) metered = it },
        label = { Text(tr("Metered shutter (s), for real film", "По экспонометру (с), для реальной плёнки"), fontSize = 10.sp) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), singleLine = true, modifier = Modifier.fillMaxWidth())
    val guidance = if (recommendation == null) tr("Enter a time above 0 and up to 60 s.","Введите время больше нуля и до 60 с.")
        else String.format(Locale.US, "%s %.3f %s",tr("Recommended film shutter:", "Выдержка для плёнки:"),recommendation,unit)
    Text(guidance, color = MicroscopeCyan, fontSize = 10.sp)
    Text(tr("Meter guidance does not change this image. Pilot: metered up to 60 s, actual up to 213.49 s. Based on HARMAN; no film test yet.",
        "Совет экспонометра не изменяет кадр. Диапазон пилота: по экспонометру до 60 с, фактически до 213,49 с. По HARMAN, без плёночной проверки."),
        color = Color.LightGray, fontSize = 10.sp)
}


private fun rawNoiseCaption(a: com.silverlab.film.raw.NoiseAssessment): String {
    val src = if (a.source == com.silverlab.film.raw.NoiseAssessment.Source.CAMERA2) "Camera2" else "DNG"
    return when (a.status) {
        com.silverlab.film.raw.NoiseAssessment.Status.REPORTED -> AppStrings.tr("$src noise: reported (normalized)", "Шум $src: профиль (норм.)")
        com.silverlab.film.raw.NoiseAssessment.Status.RESIDUAL -> AppStrings.tr("$src noise: reported residual", "Шум $src: остаточный профиль")
        com.silverlab.film.raw.NoiseAssessment.Status.UNKNOWN_PROCESSING -> AppStrings.tr("$src noise: processing unknown", "Шум $src: обработка неясна")
        com.silverlab.film.raw.NoiseAssessment.Status.ABSENT -> AppStrings.tr("$src noise: no profile", "Шум $src: нет профиля")
        com.silverlab.film.raw.NoiseAssessment.Status.UNSUPPORTED -> AppStrings.tr("$src noise: unsupported source", "Шум $src: источник не поддержан")
        com.silverlab.film.raw.NoiseAssessment.Status.MALFORMED -> AppStrings.tr("$src noise: invalid metadata", "Шум $src: неверные метаданные")
    }
}
