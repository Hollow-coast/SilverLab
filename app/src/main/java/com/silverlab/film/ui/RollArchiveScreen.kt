package com.silverlab.film.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.storage.FilmRoll
import com.silverlab.film.storage.RollExposure

private val SafelightAmber = Color(0xFFE88D4F)
private val DarkroomBg = Color(0xFF0B0B0D)
private val PanelBg = Color(0xFF16161A)

@Composable
fun RollArchiveScreen(
    rolls: List<FilmRoll>,
    activeStockName: String,
    onStartNewRoll: () -> Unit,
    onOpenExposure: (RollExposure) -> Unit,
    onClearArchive: () -> Unit,
    onExportContactSheet: ((FilmRoll) -> Unit)? = null,
    exportStatus: String? = null,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    var showClearConfirm by remember { mutableStateOf(false) }
    // F-10: surface how much storage the DNG archive occupies (each frame is ~25 MB).
    val totalFrames = rolls.sumOf { it.exposures.size }
    val totalBytes = remember(rolls) {
        var total = 0L
        val seen = HashSet<String>()
        for (roll in rolls) for (e in roll.exposures) {
            if (seen.add(e.dngPath)) total += java.io.File(e.dngPath).length().coerceAtLeast(0L)
            e.thumbPath?.let { if (seen.add(it)) total += java.io.File(it).length().coerceAtLeast(0L) }
        }
        total
    }
    val sizeLabel = when {
        totalBytes >= 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.2f GB", totalBytes / (1024.0 * 1024.0 * 1024.0))
        totalBytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", totalBytes / (1024.0 * 1024.0))
        else -> String.format(java.util.Locale.US, "%.0f KB", totalBytes / 1024.0)
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = PanelBg,
            title = {
                Text(
                    text = AppStrings.tr("CLEAR RAW ARCHIVE?", "ОЧИСТИТЬ АРХИВ RAW?"),
                    color = SafelightAmber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            },
            text = {
                Text(
                    text = AppStrings.tr(
                        "Deletes $totalFrames archived DNG negative(s) and thumbnails ($sizeLabel) from this device. Exported gallery JPEGs are untouched.",
                        "Удалит $totalFrames архивных DNG-негативов и превью ($sizeLabel) с устройства. Сохранённые в галерею JPEG останутся на месте."
                    ),
                    color = Color(0xFFB8B8C4),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    onClearArchive()
                }) {
                    Text(AppStrings.tr("DELETE", "УДАЛИТЬ"), color = SafelightAmber, fontFamily = FontFamily.Monospace)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(AppStrings.tr("CANCEL", "ОТМЕНА"), color = Color(0xFF9A9AA6), fontFamily = FontFamily.Monospace)
                }
            }
        )
    }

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
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = AppStrings.tr("35MM FILM ROLLS & CONTACT SHEETS", "КАТУШКИ 35ММ И КОНТАКТ-ЛИСТЫ"),
                    color = SafelightAmber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                )
                Text(
                    text = AppStrings.tr(
                        "Tap any archived RAW negative to re-develop or re-scan",
                        "Нажмите на любой RAW-негатив для повторной проявки"
                    ),
                    color = Color(0xFF8E8E9A),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }
            IconButton(onClick = onStartNewRoll) {
                Icon(Icons.Default.Add, contentDescription = "Load New 36-Exp Roll", tint = SafelightAmber)
            }
        }

        // Load New Roll Banner
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF1E1712))
                .border(1.dp, Color(0xFF4A3322), RoundedCornerShape(10.dp))
                .clickable { onStartNewRoll() }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    text = AppStrings.tr("LOAD NEW 36-EXPOSURE ROLL", "НОВАЯ КАТУШКА (36 КАДРОВ)"),
                    color = SafelightAmber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    maxLines = 1
                )
                Text(
                    text = AppStrings.tr("Stock: $activeStockName", "Плёнка: $activeStockName"),
                    color = Color(0xFFB8B8C4),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
            Text(
                text = AppStrings.tr("+ LOAD", "+ ЗАРЯДИТЬ"),
                color = SafelightAmber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                maxLines = 1,
                softWrap = false
            )
        }

        // Archive storage summary + cleanup (F-10)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF141418))
                .border(1.dp, Color(0xFF282830), RoundedCornerShape(8.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = AppStrings.tr(
                    "ARCHIVE: $totalFrames FRAMES • $sizeLabel",
                    "АРХИВ: $totalFrames КАДРОВ • $sizeLabel"
                ),
                color = Color(0xFFB8B8C4),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp
            )
            Text(
                text = AppStrings.tr("CLEAR", "ОЧИСТИТЬ"),
                color = if (totalFrames > 0) Color(0xFFE05A4F) else Color(0xFF55555F),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = totalFrames > 0) { showClearConfirm = true }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }

        // Roadmap 1.2: contact sheet export status (Pictures/SilverLab)
        if (!exportStatus.isNullOrBlank()) {
            Text(
                text = exportStatus,
                color = SafelightAmber,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 2.dp)
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            items(rolls, key = { it.id }) { roll ->
                FilmRollStripCard(
                    roll = roll,
                    onOpenExposure = onOpenExposure,
                    onExportSheet = if (onExportContactSheet != null && roll.exposures.isNotEmpty()) {
                        { onExportContactSheet(roll) }
                    } else null
                )
            }
        }
    }
}

@Composable
private fun FilmRollStripCard(
    roll: FilmRoll,
    onOpenExposure: (RollExposure) -> Unit,
    onExportSheet: (() -> Unit)? = null
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(PanelBg)
            .border(1.dp, Color(0xFF282830), RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = roll.title,
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                maxLines = 1,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            )
            if (onExportSheet != null) {
                Text(
                    text = AppStrings.exportSheet,
                    color = SafelightAmber,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .padding(end = 8.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFF1E1712))
                        .border(1.dp, Color(0xFF4A3322), RoundedCornerShape(6.dp))
                        .clickable { onExportSheet() }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }
            Text(
                text = AppStrings.tr("${roll.exposures.size}/${roll.maxExposures} EXP", "${roll.exposures.size}/${roll.maxExposures} КАДР."),
                color = SafelightAmber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                maxLines = 1,
                softWrap = false
            )
        }

        Spacer(Modifier.height(10.dp))

        if (roll.exposures.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(84.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF0E0E11)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = AppStrings.tr(
                        "UNEXPOSED ROLL • SHOOT IN CAMERA TO POPULATE FRAMES",
                        "ПУСТАЯ КАТУШКА • СДЕЛАЙТЕ СНИМКИ В КАМЕРЕ"
                    ),
                    color = Color(0xFF6E6E7A),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }
        } else {
            // Perforated 35mm contact strip
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF070708))
                    .padding(vertical = 6.dp)
            ) {
                SprocketRow()
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(roll.exposures.reversed(), key = { it.id }) { exp ->
                        ExposureFrameCell(exp = exp, onClick = { onOpenExposure(exp) })
                    }
                }
                SprocketRow()
            }
        }
    }
}

@Composable
private fun SprocketRow() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        repeat(16) {
            Box(
                modifier = Modifier
                    .size(width = 10.dp, height = 6.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(0xFF222228))
            )
        }
    }
}

@Composable
private fun ExposureFrameCell(
    exp: RollExposure,
    onClick: () -> Unit
) {
    val thumbBmp = remember(exp.thumbPath) {
        exp.thumbPath?.let { path ->
            try {
                BitmapFactory.decodeFile(path)
            } catch (_: Exception) {
                null
            }
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(106.dp)
            .clickable { onClick() }
    ) {
        Box(
            modifier = Modifier
                .size(width = 104.dp, height = 78.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Color(0xFF1A1410))
                .border(1.dp, Color(0xFF3E2C1E), RoundedCornerShape(4.dp)),
            contentAlignment = Alignment.Center
        ) {
            if (thumbBmp != null) {
                Image(
                    bitmap = thumbBmp.asImageBitmap(),
                    contentDescription = exp.frameCode,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Text(
                    text = "RAW DNG",
                    color = SafelightAmber,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "▶ ${exp.frameCode}",
                color = SafelightAmber,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.sp
            )
            Text(
                text = exp.iso?.let { "ISO $it" } ?: "DNG",
                color = Color(0xFF8E8E9A),
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp
            )
        }
    }
}
