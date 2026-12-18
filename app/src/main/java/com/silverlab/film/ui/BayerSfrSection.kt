package com.silverlab.film.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.raw.BayerSfrInput
import com.silverlab.film.raw.RawCodeDiagnostic
import com.silverlab.film.raw.RawCodeLevels
import com.silverlab.film.raw.RawFrame
import com.silverlab.film.raw.SfrField
import com.silverlab.film.raw.SlantedEdgeSfr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

private sealed interface SfrState {
    data object Idle : SfrState
    data object Running : SfrState
    data class Ready(val data: BayerSfrInput.Measurement) : SfrState
    data class Rejected(val reason: SlantedEdgeSfr.Refusal) : SfrState
}

// Reference identity is the request stamp, even if the same field is selected again.
private class SfrRequest(val field: SfrField)

@Composable
internal fun BayerSfrSection(frame: RawFrame, identity: Any, rawResult: RawCodeDiagnostic.Result?) {
    val evidence=frame.rawCodeLevels
    val pending=evidence is RawCodeLevels.LosslessPending
    val plane=frame.bayerData
    // Only the RAW levels worker may complete the shared strip proof; this
    // section reads an already-verified input and never decompresses anything.
    val options=if(pending) (rawResult as? RawCodeDiagnostic.Result.Measured)?.levels?.sfrInput
        else (evidence as? RawCodeLevels.Verified)?.sfrInput
    val waiting=pending && plane!=null && rawResult==null
    val unavailable=pending && (plane==null || options==null || frame.burstFrameCount!=1)
    var field by remember(identity, options) { mutableStateOf(SfrField.CENTER) }
    var menuOpen by remember(identity, options) { mutableStateOf(false) }
    var request by remember(identity, options) { mutableStateOf<SfrRequest?>(null) }
    var state by remember(identity, options) { mutableStateOf<SfrState>(SfrState.Idle) }
    val window = options?.window(field)
    val badGeometry = options != null && window == null

    val started = request
    LaunchedEffect(identity, options, started) {
        if (started == null) return@LaunchedEffect
        if (options == null || plane == null || frame.burstFrameCount != 1) {
            state = SfrState.Rejected(SlantedEdgeSfr.Refusal.SOURCE)
            return@LaunchedEffect
        }
        val outcome = withContext(Dispatchers.Default) {
            val job = currentCoroutineContext()
            try { SfrState.Ready(options.analyze(plane, started.field) { job.ensureActive() }) }
            catch (e: SlantedEdgeSfr.Refused) { SfrState.Rejected(e.reason) }
        }
        currentCoroutineContext().ensureActive()
        if (request === started && field == started.field) state = outcome
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (options != null && !unavailable) {
            Box {
                TextButton(
                    onClick = { menuOpen = true },
                    colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFE88D4F)),
                    modifier = Modifier.testTag("raw-sfr-field")
                ) { Text(AppStrings.tr("Sensor region: ", "Область сенсора: ") + fieldTitle(field)) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    SfrField.entries.forEach { choice ->
                        DropdownMenuItem(
                            text = { Text(fieldTitle(choice)) },
                            onClick = {
                                menuOpen = false
                                if (choice != field) {
                                    request = null
                                    state = SfrState.Idle
                                    field = choice
                                }
                            },
                            modifier = Modifier.testTag("raw-sfr-field-${choice.name.lowercase(Locale.ROOT)}")
                        )
                    }
                }
            }
        }
        TextButton(
            enabled = !unavailable && !badGeometry && state !is SfrState.Running,
            onClick = { state = SfrState.Running; request = SfrRequest(field) },
            colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFE88D4F)),
            modifier = Modifier.testTag("raw-sfr-measure")
        ) { Text(AppStrings.tr("Analyze slanted edge", "Проверить наклонный край")) }
        when(val value=state) {
            SfrState.Idle -> when {
                waiting -> Text(AppStrings.tr(
                    "Available after verifying the original lossless Bayer codes.",
                    "Доступно после проверки исходных сжатых кодов Bayer."
                ),fontSize=11.sp,modifier=Modifier.testTag("raw-sfr-await-proof"))
                unavailable -> Text(
                    AppStrings.tr("Edge not measured: ","Край не измерен: ")+
                        if (rawResult is RawCodeDiagnostic.Result.Declined) AppStrings.tr(
                            "the original lossless Bayer codes could not be verified.",
                            "не удалось подтвердить исходные сжатые коды Bayer."
                        ) else refusal(SlantedEdgeSfr.Refusal.SOURCE),
                    fontSize=11.sp,modifier=Modifier.testTag("raw-sfr-refusal")
                )
                badGeometry -> Text(
                    AppStrings.tr("Edge not measured: ", "Край не измерен: ") + refusal(SlantedEdgeSfr.Refusal.SIZE),
                    fontSize = 11.sp, modifier = Modifier.testTag("raw-sfr-refusal")
                )
                else -> Text(AppStrings.tr(
                    "Place one slightly tilted edge in the selected sensor region of an original RAW.",
                    "Помести один слегка наклонённый край в выбранную область сенсора на исходном RAW."
                ),fontSize=11.sp)
            }
            SfrState.Running -> Text(AppStrings.tr(
                "Analyzing one green Bayer site…","Анализируем один зелёный сайт Bayer…"
            ),fontSize=11.sp)
            is SfrState.Rejected -> Text(
                AppStrings.tr("Edge not measured: ","Край не измерен: ")+refusal(value.reason),
                fontSize=11.sp,modifier=Modifier.testTag("raw-sfr-refusal")
            )
            is SfrState.Ready -> SfrResult(value.data)
        }
    }
}

@Composable
private fun fieldTitle(field: SfrField): String = when (field) {
    SfrField.TOP_LEFT -> AppStrings.tr("Top left", "Сверху слева")
    SfrField.TOP -> AppStrings.tr("Top center", "Сверху по центру")
    SfrField.TOP_RIGHT -> AppStrings.tr("Top right", "Сверху справа")
    SfrField.LEFT -> AppStrings.tr("Middle left", "Слева по центру")
    SfrField.CENTER -> AppStrings.tr("Center", "Центр")
    SfrField.RIGHT -> AppStrings.tr("Middle right", "Справа по центру")
    SfrField.BOTTOM_LEFT -> AppStrings.tr("Bottom left", "Снизу слева")
    SfrField.BOTTOM -> AppStrings.tr("Bottom center", "Снизу по центру")
    SfrField.BOTTOM_RIGHT -> AppStrings.tr("Bottom right", "Снизу справа")
}

@Composable
private fun SfrResult(result: BayerSfrInput.Measurement) {
    val p=result.roi
    val edge=result.response
    val a = p.nativeArea
    val centerX = p.originX + BayerSfrInput.SIDE
    val centerY = p.originY + BayerSfrInput.SIDE
    val relativeCenter = "(${centerX - a.left}/${a.right - a.left}, ${centerY - a.top}/${a.bottom - a.top})"
    val rawOrigin = "(${p.originX},${p.originY})"
    fun value(x: Double) = String.format(Locale.US,"%.4f", x)
    fun threshold(x: Double?) = x?.let(::value) ?: AppStrings.tr("not reached","не достигнут")
    val axis=when(edge.axis) {
        SlantedEdgeSfr.EdgeAxis.NEAR_VERTICAL -> AppStrings.tr("near vertical","почти вертикаль")
        SlantedEdgeSfr.EdgeAxis.NEAR_HORIZONTAL -> AppStrings.tr("near horizontal","почти горизонталь")
    }
    Text(
        "SFR50: ${threshold(edge.sfr50)} · SFR10: ${threshold(edge.sfr10)}",
        fontFamily=FontFamily.Monospace,fontSize=12.sp,modifier=Modifier.testTag("raw-sfr-result")
    )
    Text(AppStrings.tr(
        "${value(edge.angleDegrees)}° from ${axis.removePrefix("near ")} · dark→light (${value(edge.normalX)}, ${value(edge.normalY)})",
        "$axis: ${value(edge.angleDegrees)}° · тёмное→светлое (${value(edge.normalX)}, ${value(edge.normalY)})"
    ), fontSize=11.sp)
    Text(AppStrings.tr(
        "Band: 0–${edge.usableMaximum} cycles/G sample; 1 G sample = 2 sensor pixels. Sensor axes, not EXIF.",
        "Полоса: 0–${edge.usableMaximum} цикла/шаг G; 1 шаг G = 2 пикселя сенсора. Оси сенсора, не EXIF."
    ),fontSize=11.sp)
    Text(AppStrings.tr(
        "RAW ROI origin $rawOrigin · 256×256 sensor px · ${p.width}×${p.height} G in red row.",
        "Начало области RAW $rawOrigin · 256×256 пикселей сенсора · ${p.width}×${p.height} G в красном ряду."
    ),fontSize=11.sp,modifier=Modifier.testTag("raw-sfr-origin"))
    Text(AppStrings.tr(
        "Actual center ($centerX,$centerY) · relative to ActiveArea $relativeCenter. Whole capture chain, not lens MTF.",
        "Фактический центр ($centerX,$centerY) · доли ActiveArea $relativeCenter. Весь тракт, не MTF объектива."
    ),fontSize=11.sp,modifier=Modifier.testTag("raw-sfr-center"))
}

@Composable
private fun refusal(reason: SlantedEdgeSfr.Refusal): String = when(reason) {
    SlantedEdgeSfr.Refusal.SOURCE -> AppStrings.tr(
        "requires verified original Bayer codes in a Files DNG that declares no prior noise reduction.",
        "нужен DNG из «Файлов» с подтверждёнными исходными кодами Bayer и отметкой об отсутствии шумоподавления."
    )
    SlantedEdgeSfr.Refusal.SIZE -> AppStrings.tr(
        "a 256×256 sensor crop does not fit at the selected position.",
        "в выбранной позиции не помещается область 256×256 пикселей сенсора."
    )
    SlantedEdgeSfr.Refusal.LEVELS -> AppStrings.tr(
        "the selected crop contains black-floor or clipped codes.",
        "в выбранной области есть отсчёты на/ниже чёрного либо на/выше белого."
    )
    SlantedEdgeSfr.Refusal.CONTRAST -> AppStrings.tr("edge contrast is unsuitable.","неподходящий контраст края.")
    SlantedEdgeSfr.Refusal.PLATEAUS -> AppStrings.tr("brightness varies along the edge.","яркость меняется вдоль края.")
    SlantedEdgeSfr.Refusal.ISOLATION -> AppStrings.tr("no single isolated edge.","нет одного изолированного края.")
    SlantedEdgeSfr.Refusal.TRAJECTORY -> AppStrings.tr("edge is not reliably straight.","прямой край не подтверждён.")
    SlantedEdgeSfr.Refusal.ANGLE -> AppStrings.tr("tilt is outside 2.5–9°.","наклон вне 2,5–9°.")
    SlantedEdgeSfr.Refusal.MARGINS -> AppStrings.tr("edge is too close to the crop boundary.","край слишком близко к границе области.")
    SlantedEdgeSfr.Refusal.PHASES -> AppStrings.tr("insufficient subpixel coverage.","недостаточно субпиксельных отсчётов.")
    SlantedEdgeSfr.Refusal.HALO -> AppStrings.tr("strong halo or ringing.","сильный ореол или звон.")
    SlantedEdgeSfr.Refusal.RESPONSE -> AppStrings.tr("the transition is not reliable.","недостоверная характеристика перехода.")
    SlantedEdgeSfr.Refusal.AMBIGUOUS -> AppStrings.tr("edge direction is ambiguous.","направление края неоднозначно.")
}
