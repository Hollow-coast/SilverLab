package com.silverlab.film.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.silverlab.film.storage.NegativeArchive
import com.silverlab.film.storage.NegativeDensityStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun NegativeDensityPanel(archive: NegativeArchive, onDismiss: () -> Unit) {
    val eligible = NegativeDensityStats.isAvailable(archive)
    var report by remember(archive) { mutableStateOf<NegativeDensityStats.Result?>(null) }
    if (eligible) {
        LaunchedEffect(archive) {
            report = withContext(Dispatchers.Default) {
                val context = currentCoroutineContext()
                NegativeDensityStats.measure(archive) { context.ensureActive() }
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(AppStrings.tr("Central density", "Плотность в центре")) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val stats = report
                when {
                    !eligible -> Text(AppStrings.tr(
                        "Cannot measure this area: the saved plane must be at least 64 × 64 pixels.",
                        "Для отсчёта нужна сохранённая плоскость не меньше 64 × 64 пикселей.",
                    ))
                    stats == null -> Text(AppStrings.tr("Reading saved codes…", "Читаем сохранённые коды…"))
                    else -> {
                        Text(AppStrings.tr(
                            "Modeled absolute diffuse visual density (base + fog included). Not a densitometer reading.",
                            "Модельная абсолютная диффузная визуальная плотность, включая подложку и вуаль. Не замер денситометра.",
                        ))
                        Text(String.format(
                            Locale.US,
                            AppStrings.tr(
                                "Stored area: x=%d, y=%d · %d×%d · n=%d (top-left origin)",
                                "Участок архива: x=%d, y=%d · %d×%d · n=%d (от верхнего левого угла)",
                            ),
                            stats.x, stats.y, stats.side, stats.side, stats.count,
                        ))
                        Text(AppStrings.tr("Mean D: ", "Средняя D: ") + formatDensity(stats.meanD))
                        Text(AppStrings.tr("Spatial σ(D): ", "Разброс σ(D): ") + formatSpatialSpread(stats.spatialSdD))
                        Text(AppStrings.tr("Min / max D: ", "Мин. / макс. D: ") +
                            formatDensity(stats.minD) + " / " + formatDensity(stats.maxD))
                        Text(AppStrings.tr("From mean transmission (D_T): ", "По среднему пропусканию (D_T): ") +
                            formatDensity(stats.transmissionEquivalentD))
                        Text(AppStrings.tr(
                            "D_T is the density of a uniform area with the same mean transmission. σ describes spatial variation, not measurement error. File step: 4/65535 D.",
                            "D_T — плотность равномерного участка с таким же средним пропусканием. σ описывает разброс по участку, а не погрешность замера. Шаг файла: 4/65535 D.",
                        ))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(AppStrings.tr("Close", "Закрыть")) }
        },
    )
}

private fun formatDensity(d: Double): String = String.format(Locale.US, "%.5f", d)

private fun formatSpatialSpread(d: Double): String =
    if (d > 0.0 && d < 0.00001) "<0.00001" else formatDensity(d)
