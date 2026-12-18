package com.silverlab.film.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.raw.PtcPairStats
import com.silverlab.film.raw.PtcPrimary
import com.silverlab.film.raw.PtcProblem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

private val ptcAmber=Color(0xFFE88D4F)

@Composable
internal fun PtcPairSection(source: PtcPrimary?, identity: Any) {
    // Recreate the launcher and all result state when the underlying opened A changes.
    key(identity,source) { PairBody(source) }
}

@Composable
private fun PairBody(source:PtcPrimary?) {
    val resolver=LocalContext.current.applicationContext.contentResolver
    var showing by remember {mutableStateOf(false)}
    var confirmed by remember {mutableStateOf(false)}
    var candidate by remember {mutableStateOf<Uri?>(null)}
    var pending by remember {mutableStateOf(false)}
    var report by remember {mutableStateOf<PtcPairFiles.Outcome?>(null)}
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        // Dismiss/cancel clears the old report even when a picker returns no document.
        report=null
        candidate=uri
        pending=uri!=null
    }
    if (source is PtcPrimary.Ready && candidate!=null && confirmed) LaunchedEffect(candidate,source) {
        val chosen=candidate ?: return@LaunchedEffect
        val result=PtcPairFiles.evaluate(resolver,chosen,source)
        currentCoroutineContext().ensureActive()
        if (candidate==chosen && confirmed && showing) {
            pending=false
            report=result
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        TextButton(onClick={
            showing=!showing
            if(!showing) {candidate=null;pending=false;report=null;confirmed=false}
        },colors=ButtonDefaults.textButtonColors(contentColor=ptcAmber),modifier=Modifier.testTag("ptc-pair-open")) {
            Text(if (showing) AppStrings.tr("Hide PTC pair","Скрыть проверку PTC")
                 else AppStrings.tr("Check PTC pair","Проверить пару для PTC"))
        }
        if (!showing) return@Column
        if (source !is PtcPrimary.Ready) {
            Text(AppStrings.tr("First RAW (A) not verified: ","Первый RAW (A) не подтверждён: ") +
                pairRefusal((source as? PtcPrimary.Denied)?.reason ?: PtcProblem.SOURCE),
                modifier=Modifier.testTag("ptc-pair-a-refusal"),fontSize=12.sp)
            return@Column
        }
        Text(AppStrings.tr(
            "Use two separate original single exposures of the same flat or dark scene.",
            "Выбери два отдельных исходных одиночных кадра одного равномерного поля или темноты."),
            fontSize=12.sp)
        Row(verticalAlignment=Alignment.CenterVertically) {
            Checkbox(checked=confirmed,onCheckedChange={
                confirmed=it
                if (!it) {candidate=null;pending=false;report=null}
            },modifier=Modifier.testTag("ptc-pair-attest"))
            Text(AppStrings.tr(
                "Same physical module, readout and gain; stable temperature and light.",
                "Один модуль камеры, режим считывания и усиление; стабильные температура и свет."),
                fontSize=12.sp)
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            TextButton(enabled=confirmed && !pending, onClick={
                report=null;candidate=null
                // Some SAF providers offer original .dng only as application/octet-stream.
                picker.launch(arrayOf("*/*"))
            },colors=ButtonDefaults.textButtonColors(contentColor=ptcAmber),
                modifier=Modifier.testTag("ptc-pair-pick-b")) {
                Text(AppStrings.tr("Choose RAW (B)","Выбрать RAW (B)"))
            }
            if(pending) TextButton(onClick={candidate=null;pending=false;report=null},
                modifier=Modifier.testTag("ptc-pair-cancel")) {Text(AppStrings.tr("Cancel","Отмена"))}
        }
        if(pending) Text(AppStrings.tr("Reading the selected Bayer file…","Читаем выбранный файл Bayer…"),fontSize=12.sp)
        when(val outcome=report) {
            is PtcPairFiles.Outcome.Ready -> PtcPairReport(outcome.report)
            is PtcPairFiles.Outcome.Refused -> Text(AppStrings.tr("Pair not measured: ","Пара не измерена: ")+pairRefusal(outcome.reason),
                modifier=Modifier.testTag("ptc-pair-refusal"),fontSize=12.sp)
            null -> Unit
        }
    }
}

@Composable
private fun PtcPairReport(report:PtcPairStats.Report) {
    val r=report.region
    Text(AppStrings.tr("Pair observations","Наблюдения по паре"),
        color=ptcAmber,modifier=Modifier.testTag("ptc-pair-result"))
    Text(AppStrings.tr("Native stored ROI:","Координаты площадки RAW:")+" x=${r.x}, y=${r.y} · ${r.width}×${r.height}",fontSize=12.sp)
    for (site in report.sites) {
        val name=site.label
        val fraction=String.format(Locale.US,"%.4f%%",site.maskedFraction*100)
        Column(Modifier.padding(bottom=4.dp).testTag("ptc-pair-site-$name")) {
            Text("$name · "+AppStrings.tr("valid","учтено")+" ${site.valid} · "+
                AppStrings.tr("masked","исключено")+" ${site.masked} ($fraction)",fontSize=12.sp)
            val variance=site.variance
            if (variance==null) {
                Text(AppStrings.tr("Variance unavailable: clipping >1% or fewer than 256 valid pairs.",
                    "Дисперсия недоступна: клиппинг >1% или меньше 256 годных пар отсчётов."),fontSize=12.sp)
            } else {
                val avg=String.format(Locale.US,"A %.5f / B %.5f DN",site.meanA,site.meanB)
                val drift=String.format(Locale.US,"%+.5f DN",site.drift)
                val noise=String.format(Locale.US,"%.5f DN²",variance)
                Text(AppStrings.tr("Means: ","Средние: ")+avg+" · Δ(A−B) $drift",fontSize=12.sp)
                Text("Var(A−B)/2: $noise",fontSize=12.sp)
            }
        }
    }
    Text(AppStrings.tr(
        "Preliminary pair only, not a calibrated noise reading. Without a dark reference there is no net signal or drift verdict. This does not replace the 18-original C05 pilot.",
        "Только предварительная пара, не калибровка шума. Без тёмной пары нельзя определить полезный сигнал или оценить допустимость дрейфа. Это не заменяет 18 исходников пилота C05."
    ),fontSize=12.sp)
}

private fun pairRefusal(reason:PtcProblem):String = when(reason) {
    PtcProblem.SOURCE -> AppStrings.tr("an original native Bayer DNG selected in Files is required.",
        "нужен исходный Bayer DNG, открытый из «Файлов».")
    PtcProblem.UNREADABLE -> AppStrings.tr("Files did not supply a stable, seekable original.",
        "«Файлы» не предоставили стабильный исходник с чтением по смещению.")
    PtcProblem.STORAGE -> AppStrings.tr(
        "unsupported or incomplete RAW storage: use uncompressed UInt16 or a verified single 12/16-bit SOF3 strip.",
        "Неподдерживаемое или неполное хранилище RAW: нужен несжатый UInt16 или одна проверенная полоса SOF3 12/16 бит.")
    PtcProblem.CFA -> AppStrings.tr("Bayer site layout is invalid or differs.","Разметка Bayer неверна или не совпадает.")
    PtcProblem.ACTIVE_AREA -> AppStrings.tr("active area is invalid or has an unsupported odd origin.",
        "активная область неверна или начинается с нечётной координаты.")
    PtcProblem.LEVELS -> AppStrings.tr("declared black or white levels are invalid or differ.",
        "объявленные уровни чёрного или белого неверны либо различаются.")
    PtcProblem.PROCESSING -> AppStrings.tr("an unprocessed single exposure with declared zero noise reduction is not established.",
        "не подтверждён исходный одиночный кадр с заявленным отсутствием шумоподавления.")
    PtcProblem.IDENTITY -> AppStrings.tr("camera model declarations are missing, conflicting or differ.",
        "объявленные сведения о модели камеры отсутствуют, противоречат друг другу или различаются.")
    PtcProblem.ISO -> AppStrings.tr("ISO is missing, ambiguous or differs.","ISO не указан, неоднозначен или различается.")
    PtcProblem.EXPOSURE -> AppStrings.tr("shutter time is missing, ambiguous or differs.",
        "выдержка не указана, неоднозначна или различается.")
    PtcProblem.GEOMETRY -> AppStrings.tr("stored dimensions or active areas differ.","Размеры или активные области различаются.")
    PtcProblem.ORIENTATION -> AppStrings.tr("stored orientation differs or is invalid.",
        "ориентация в метаданных различается или неверна.")
    PtcProblem.DUPLICATE -> AppStrings.tr("the full active Bayer codes are identical; use another exposure.",
        "коды всей активной области совпадают; выбери другой кадр.")
    PtcProblem.TOO_SMALL -> AppStrings.tr("the common active area is smaller than 128×128.",
        "общая активная область меньше 128×128.")
}
