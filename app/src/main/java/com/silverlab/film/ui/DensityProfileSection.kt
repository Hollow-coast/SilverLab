package com.silverlab.film.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.raw.DensityPrimary
import com.silverlab.film.raw.DngDensityProfile
import com.silverlab.film.raw.PtcProblem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale
import java.util.UUID

private val densityAmber = Color(0xFFE88D4F)
private enum class ReferenceRole { OPEN, DARK }
private class ProfileRequest(val capture: UUID, val open: Uri, val dark: Uri)

@Composable
internal fun DensityProfileSection(source: DensityPrimary?, identity: Any) {
    key(identity, source) { ProfileBody(source) }
}

@Composable
private fun ProfileBody(source: DensityPrimary?) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    var show by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf<ReferenceRole?>(null) }
    var open by remember { mutableStateOf<Uri?>(null) }
    var dark by remember { mutableStateOf<Uri?>(null) }
    var pending by remember { mutableStateOf<ProfileRequest?>(null) }
    var outcome by remember { mutableStateOf<DensityProfileFiles.Outcome?>(null) }

    fun reset() {
        selecting = null
        open = null
        dark = null
        pending = null
        outcome = null
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val role = selecting
        if (role != null) {
            selecting = null
            if (!show || uri == null) reset()
            else when (role) {
                ReferenceRole.OPEN -> { open = uri; dark = null }
                ReferenceRole.DARK -> if (open != null) dark = uri else reset()
            }
        }
    }
    val launched = pending
    LaunchedEffect(launched, source) {
        if (launched == null || source !is DensityPrimary.Ready || launched.capture != source.captureId) return@LaunchedEffect
        val result = DensityProfileFiles.evaluate(resolver, launched.open, launched.dark, source)
        currentCoroutineContext().ensureActive()
        if (show && pending === launched && source.captureId == launched.capture) {
            pending = null
            outcome = result
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ProfileAction("raw-density-profile-open",
            if (show) AppStrings.tr("Hide transmission profile", "Скрыть профиль пропускания")
            else AppStrings.tr("Check transmission profile", "Проверить профиль пропускания")) {
            reset()
            show = !show
        }
        if (!show) return@Column
        if (source !is DensityPrimary.Ready) {
            Text(AppStrings.tr("Profile not measured: ", "Профиль не измерен: ") +
                inputReason((source as? DensityPrimary.Denied)?.reason ?: PtcProblem.SOURCE),
                fontSize = 11.sp, modifier = Modifier.testTag("raw-density-profile-refusal"))
            return@Column
        }
        Text(AppStrings.tr(
            "Negative: the current original RAW. Choose open (light on, film removed), then dark (light blocked).",
            "Негатив: текущий исходный RAW. Выбери открытый кадр (свет включён, плёнка снята), затем тёмный (свет перекрыт)."
        ), fontSize = 11.sp)
        Text(AppStrings.tr(
            "Keep the physical module, focus, position, gain, exposure and temperature fixed. Use the same stable light for negative and open; the app cannot verify these conditions.",
            "Не меняй модуль, фокус, положение, усиление, выдержку и температуру. Для негатива и открытого кадра нужен тот же стабильный свет; приложение не может этого проверить."
        ), fontSize = 11.sp)
        ProfileAction("raw-density-profile-open-reference",
            if (open != null) AppStrings.tr("Open selected · replace", "Открытый кадр выбран · заменить")
            else AppStrings.tr("Choose open RAW", "Выбрать открытый RAW"), selecting == null) {
            reset()
            selecting = ReferenceRole.OPEN
            picker.launch(arrayOf("*/*"))
        }
        ProfileAction("raw-density-profile-dark-reference",
            if (dark != null) AppStrings.tr("Dark selected · replace", "Тёмный кадр выбран · заменить")
            else AppStrings.tr("Choose dark RAW", "Выбрать тёмный RAW"), selecting == null && open != null) {
            pending = null
            outcome = null
            dark = null
            selecting = ReferenceRole.DARK
            picker.launch(arrayOf("*/*"))
        }
        ProfileAction("raw-density-profile-measure",
            AppStrings.tr("Measure transmission profile", "Измерить профиль пропускания"),
            enabled = selecting == null && open != null && dark != null && pending == null) {
            val o = open
            val b = dark
            if (o != null && b != null) {
                outcome = null
                open = null
                dark = null
                pending = ProfileRequest(source.captureId, o, b)
            }
        }
        if (pending != null || open != null || dark != null) {
            ProfileAction("raw-density-profile-cancel", AppStrings.tr("Clear profile inputs", "Сбросить кадры профиля")) { reset() }
        }
        if (pending != null) Text(AppStrings.tr("Checking original Bayer codes…", "Проверяем исходные отсчёты Bayer…"),
            fontSize = 11.sp, modifier = Modifier.testTag("raw-density-profile-busy"))
        when (val state = outcome) {
            is DensityProfileFiles.Outcome.Ready -> ProfileResult(state.report)
            is DensityProfileFiles.Outcome.RefusedInput -> Text(
                AppStrings.tr("Profile not measured: ", "Профиль не измерен: ") + inputReason(state.reason),
                fontSize = 11.sp, modifier = Modifier.testTag("raw-density-profile-refusal"))
            is DensityProfileFiles.Outcome.RefusedProfile -> Text(
                AppStrings.tr("Profile not measured: ", "Профиль не измерен: ") + profileReason(state.result),
                fontSize = 11.sp, modifier = Modifier.testTag("raw-density-profile-refusal"))
            null -> Unit
        }
    }
}

@Composable
private fun ProfileAction(tag: String, text: String, enabled: Boolean = true, action: () -> Unit) {
    TextButton(onClick = action, enabled = enabled,
        colors = ButtonDefaults.textButtonColors(contentColor = densityAmber),
        modifier = Modifier.testTag(tag)) { Text(text) }
}

@Composable
private fun ProfileResult(report: DngDensityProfile.Report) {
    val r = report.region
    Text(AppStrings.tr("Effective transmission profile D(x)", "Эффективный профиль пропускания D(x)"),
        color = densityAmber, modifier = Modifier.testTag("raw-density-profile-result"))
    Text(AppStrings.tr(
        "First G_R sample: x=${r.firstX}, y=${r.firstY} · 64×64 G_R · native sensor axes.",
        "Первый отсчёт G_R: x=${r.firstX}, y=${r.firstY} · 64×64 G_R · исходные оси сенсора."
    ), fontSize = 11.sp, modifier = Modifier.testTag("raw-density-profile-geometry"))
    Text(AppStrings.tr(
        "G_R step: 2 sensor pixels. Each band: 16 sensor pixels wide, 512 G_R samples. No scale in µm.",
        "Шаг G_R: 2 пикселя сенсора. Полоса: 16 пикселей в ширину, 512 отсчётов G_R. Масштаб в мкм не задан."
    ), fontSize = 11.sp)
    for (b in report.bands) {
        val text = String.format(Locale.US, "%d · x=%d · T=%.5f · D=%.5f", b.index, b.firstX, b.transmission, b.density)
        Text(text, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
            modifier = Modifier.testTag("raw-density-profile-band-${b.index}"))
    }
    Text(AppStrings.tr(
        "Density in this capture chain’s G_R band includes film base plus fog. Not a calibrated scanner density, Callier Q or a development/diffusion measurement.",
        "Плотность в полосе G_R этого тракта включает подложку и вуаль. Это не калиброванная плотность сканера, не Q Каллье и не замер проявления или диффузии."
    ), fontSize = 11.sp)
}

@Composable
private fun inputReason(reason: PtcProblem): String = when (reason) {
    PtcProblem.SOURCE -> AppStrings.tr(
        "three original native Bayer exposures from Files are required.",
        "нужны три исходных кадра Bayer из «Файлов».")
    PtcProblem.STORAGE -> AppStrings.tr(
        "RAW storage could not be verified: use uncompressed UInt16 or a supported, complete 12/16-bit SOF3 strip.",
        "Не удалось проверить хранение RAW: нужен несжатый UInt16 или поддерживаемая полная полоса SOF3 12/16 бит.")
    PtcProblem.UNREADABLE -> AppStrings.tr("Files did not supply a stable seekable original.",
        "«Файлы» не предоставили стабильный оригинал с позиционным чтением.")
    PtcProblem.CFA -> AppStrings.tr("Bayer phase is invalid or differs.", "Фаза Bayer неверна или различается.")
    PtcProblem.ACTIVE_AREA, PtcProblem.GEOMETRY -> AppStrings.tr(
        "stored geometry or ActiveArea is invalid or differs.", "Исходная геометрия или ActiveArea неверна либо различается.")
    PtcProblem.LEVELS -> AppStrings.tr("declared black or white levels are invalid or differ.",
        "Заявленные уровни чёрного или белого неверны либо различаются.")
    PtcProblem.PROCESSING -> AppStrings.tr("original single-exposure processing or matching modes could not be verified.",
        "Не подтверждены исходная одиночная экспозиция или совпадение режимов.")
    PtcProblem.IDENTITY -> AppStrings.tr("camera identifications are insufficient or differ.",
        "Идентификаторы камеры неполны или различаются.")
    PtcProblem.ISO -> AppStrings.tr("ISO is missing or differs.", "ISO отсутствует или различается.")
    PtcProblem.EXPOSURE -> AppStrings.tr("shutter time is missing or differs.", "Выдержка отсутствует или различается.")
    PtcProblem.ORIENTATION -> AppStrings.tr("stored orientation is missing, invalid or differs.",
        "Исходная ориентация отсутствует, неверна или различается.")
    PtcProblem.TOO_SMALL -> AppStrings.tr("ActiveArea is smaller than 128×128 sensor pixels.",
        "ActiveArea меньше 128×128 пикселей сенсора.")
    PtcProblem.DUPLICATE -> AppStrings.tr("reference exposures are not independent.", "Опорные кадры не независимы.")
}

@Composable
private fun profileReason(value: DngDensityProfile.Refused): String {
    val band = value.strip?.let { AppStrings.tr("band $it: ", "полоса $it: ") } ?: ""
    return band + when (value.problem) {
        DngDensityProfile.Problem.DUPLICATE -> AppStrings.tr(
            "two roles use identical G_R samples; choose separate original exposures.",
            "в двух ролях одинаковые отсчёты G_R; выбери разные исходные экспозиции.")
        DngDensityProfile.Problem.CLIPPED -> {
            val role = when (value.role) {
                DngDensityProfile.Role.NEGATIVE -> AppStrings.tr("negative", "негатив")
                DngDensityProfile.Role.OPEN -> AppStrings.tr("open", "открытый кадр")
                DngDensityProfile.Role.DARK -> AppStrings.tr("dark", "тёмный кадр")
                null -> ""
            }
            AppStrings.tr("$role reaches declared white.", "$role: есть отсчёты на уровне белого или выше.")
        }
        DngDensityProfile.Problem.RANGE -> AppStrings.tr("the dark-corrected ratio is outside 0 < T ≤ 1.",
            "Отношение после вычитания тёмного кадра вне 0 < T ≤ 1.")
        DngDensityProfile.Problem.WEAK_OPEN -> AppStrings.tr("open signal minus dark is below 32 DN.",
            "Средний открытый сигнал за вычетом тёмного меньше 32 DN.")
        DngDensityProfile.Problem.WEAK_NEGATIVE -> AppStrings.tr("negative signal minus dark is below 8 DN.",
            "Средний сигнал негатива за вычетом тёмного меньше 8 DN.")
    }
}
