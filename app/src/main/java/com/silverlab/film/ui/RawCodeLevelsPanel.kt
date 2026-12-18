package com.silverlab.film.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.raw.RawCodeDiagnostic
import com.silverlab.film.raw.RawCodeHistogram
import com.silverlab.film.raw.RawCodeLevels
import com.silverlab.film.raw.RawFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

private val rawAmber = Color(0xFFE88D4F)
private val rawText = Color(0xFFD0D0D6)

@Composable
internal fun RawCodeLevelsAction(frame: RawFrame, modifier: Modifier = Modifier) {
    // The raw buffer reference is the identity, not a recipe, a path, the loupe, or a preview bitmap.
    val identity: Any = frame.bayerData ?: frame.linearRgb16Data ?: frame.linearBitmap ?: frame
    var open by remember(identity, frame.rawCodeLevels) { mutableStateOf(false) }
    Text(
        AppStrings.tr("Research Lab", "Лаборатория"),
        color = rawAmber,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 10.sp,
        maxLines = 1,
        modifier = modifier
            .testTag("raw-code-levels-open")
            .clickable(role = Role.Button) { open = true }
            .padding(horizontal = 6.dp, vertical = 5.dp)
    )
    if (open) RawCodeLevelsDialog(frame, identity) { open = false }
}

@Composable
private fun RawCodeLevelsDialog(frame: RawFrame, identity: Any, onDismiss: () -> Unit) {
    var measurement by remember(identity) { mutableStateOf(false) }
    val evidence = frame.rawCodeLevels
    val raw = frame.bayerData
    var result by remember(identity, evidence) { mutableStateOf<RawCodeDiagnostic.Result?>(null) }
    val canRead = raw != null && evidence !is RawCodeLevels.Unavailable
    if (canRead) LaunchedEffect(identity, evidence) {
        try {
            result = withContext(Dispatchers.Default) {
                val job = currentCoroutineContext()
                RawCodeDiagnostic.read(frame.width, frame.height, raw, evidence) { job.ensureActive() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            result = RawCodeDiagnostic.Result.Declined(RawCodeLevels.Reason.STORAGE)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF16161A),
        titleContentColor = rawAmber,
        textContentColor = rawText,
        modifier = Modifier.testTag("raw-code-levels-dialog"),
        title = {
            Column {
                Text(AppStrings.tr("Research Lab", "Лаборатория"))
                Row {
                    for (tab in listOf(false, true)) {
                        TextButton(
                            onClick = { measurement = tab },
                            modifier = Modifier.testTag(if (tab) "lab-measure" else "lab-levels"),
                            enabled = measurement != tab,
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = rawText, disabledContentColor = rawAmber)
                        ) {
                            Text(if (tab) AppStrings.tr("Measurements", "Измерения")
                                 else AppStrings.tr("RAW levels", "Уровни RAW"),
                                fontWeight = if (measurement == tab) FontWeight.Bold else FontWeight.Normal)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss, colors = ButtonDefaults.textButtonColors(contentColor = rawAmber),
                modifier = Modifier.testTag("raw-code-levels-close")
            ) { Text(AppStrings.tr("Done", "Готово")) }
        },
        text = {
            Column(
                Modifier.heightIn(max = 430.dp).verticalScroll(key(measurement) { rememberScrollState() }),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (measurement) {
                    Text(AppStrings.tr("Sharpness · slanted edge", "Резкость · наклонный край"), color = rawAmber)
                    BayerSfrSection(frame, identity, result)
                    Text(AppStrings.tr("Sensor noise · two RAW files", "Шум сенсора · два RAW"), color = rawAmber)
                    PtcPairSection(frame.ptcPrimary, identity)
                    Text(AppStrings.tr("Negative transmission · three RAW files", "Пропускание негатива · три RAW"), color = rawAmber)
                    DensityProfileSection(frame.densityPrimary, identity)
                    return@Column
                }
                val state = result
                when {
                    !canRead -> ContentUnavailable(frame, (evidence as? RawCodeLevels.Unavailable)?.reason)
                    state is RawCodeDiagnostic.Result.Declined -> ContentUnavailable(frame, state.reason)
                    state is RawCodeDiagnostic.Result.Measured -> {
                        val checked = state.levels
                        val title = when (checked.origin) {
                            RawCodeLevels.Origin.DNG_DECLARED -> AppStrings.tr(
                                "Declared DNG levels · structural Bayer",
                                "Уровни из DNG · по структуре Bayer"
                            )
                            RawCodeLevels.Origin.CAMERA2_DYNAMIC_ESTIMATED -> AppStrings.tr(
                                "Camera2 · per-frame estimated levels",
                                "Camera2 · оценка уровней этого кадра"
                            )
                        }
                        val r = checked.region
                        Text("$title · ${r.right - r.left}×${r.bottom - r.top}", fontSize = 13.sp)
                        Text(
                            AppStrings.tr("Declared white: ${checked.white} DN", "Заявленный белый: ${checked.white} DN"),
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp
                        )
                        if (checked.responseLimit?.let { it < 1.0 } == true) {
                            Text(AppStrings.tr(
                                "DNG declares a nonlinear highlight range. Code-stop estimate hidden.",
                                "В DNG указан нелинейный диапазон светов. Оценка запаса не выводится."
                            ))
                        }
                        state.sites.forEach { row -> CodeLevelSite(row, checked.white) }
                        Text(AppStrings.tr(
                            "Before white balance and development. p99.9 uses nearest rank; isolated high codes still count above. " +
                                "Digital code margin, not an exposure recommendation, sensor full well or film latitude.",
                            "До баланса белого и проявки. p99.9 берётся по ближайшему рангу; одиночные яркие коды всё равно в счётчике. " +
                                "Это цифровой запас, не рекомендация экспозиции, ёмкость сенсора или широта плёнки."
                        ), fontSize = 12.sp)
                    }
                    else -> if (evidence is RawCodeLevels.LosslessPending) {
                        Text(AppStrings.tr("Verifying lossless Bayer strips…", "Проверяем сжатые полосы Bayer…"))
                    } else {
                        Text(AppStrings.tr("Reading active Bayer sites…", "Считаем отсчёты активных сайтов Bayer…"))
                    }
                }
            }
        }
    )
}

@Composable
private fun ContentUnavailable(frame: RawFrame, reason: RawCodeLevels.Reason?) {
    val description = when {
        frame.burstFrameCount > 1 -> AppStrings.tr("merged RAW", "объединённый RAW")
        reason == RawCodeLevels.Reason.STORAGE -> AppStrings.tr(
            "RAW storage unsupported or incomplete in this mode",
            "этот формат хранения RAW не поддержан или данные неполны"
        )
        reason == RawCodeLevels.Reason.CFA -> AppStrings.tr("Bayer layout not established", "разметка Bayer не установлена")
        reason == RawCodeLevels.Reason.ACTIVE_AREA -> AppStrings.tr(
            "active area or mosaic alignment not established",
            "активная область или фаза мозаики не установлены"
        )
        reason == RawCodeLevels.Reason.DECLARED_LEVELS -> AppStrings.tr(
            "explicit black or white levels missing or invalid",
            "не заданы или неверны уровни чёрного или белого"
        )
        reason == RawCodeLevels.Reason.TRANSFORM -> AppStrings.tr(
            "unsupported code mapping or spatial black adjustment",
            "неподдержанное преобразование кодов или карта чёрного"
        )
        else -> AppStrings.tr(
            "no eligible native Bayer codes (processed, ambiguous, or raster source)",
            "нет подходящих кодов Bayer (обработанный, неоднозначный или растровый источник)"
        )
    }
    Text(AppStrings.tr("Not measured: $description.", "Не измеряется: $description."))
}

@Composable
private fun CodeLevelSite(row: RawCodeHistogram.Summary, white: Int) {
    val tag = when (row.site) {
        RawCodeHistogram.Site.R -> "R"
        RawCodeHistogram.Site.GREEN_RED_ROW -> AppStrings.tr("G · R row", "G · ряд R")
        RawCodeHistogram.Site.GREEN_BLUE_ROW -> AppStrings.tr("G · B row", "G · ряд B")
        RawCodeHistogram.Site.B -> "B"
    }
    val percent = String.format(Locale.US, "%.4f%%", 100.0 * row.atOrAboveWhite / row.samples)
    val black = if (row.black % 1 == 0.0) row.black.toInt().toString() else
        String.format(Locale.US, "%.3f", row.black).trimEnd('0').trimEnd('.')
    val stops = row.codeHeadroom?.let { String.format(Locale.US, "%.3f", it) }
    Column(Modifier.testTag("raw-code-level-${row.site.name}")) {
        Text("$tag · p99.9 ${row.percentileCode} DN", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        Text(
            AppStrings.tr(
                "≥ white ${row.atOrAboveWhite}/${row.samples} ($percent) · ≤ black ($black) ${row.atOrBelowBlack}",
                "≥ белого ${row.atOrAboveWhite}/${row.samples} ($percent) · ≤ чёрного ($black) ${row.atOrBelowBlack}"
            ), fontSize = 12.sp
        )
        val explanation = when {
            row.percentileCode >= white && stops != null ->
                AppStrings.tr("At or above white · $stops code stops", "На белом или выше · $stops код. стопа")
            row.percentileCode >= white -> AppStrings.tr("At or above white", "На белом или выше")
            row.percentileCode <= row.black -> AppStrings.tr("At or below black · no estimate", "На чёрном или ниже · без оценки")
            stops != null -> AppStrings.tr("Headroom: $stops code stops", "Запас: $stops код. стопа")
            else -> AppStrings.tr("Headroom unavailable", "Запас не определён")
        }
        Text(explanation, fontSize = 12.sp)
    }
}
