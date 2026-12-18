package com.silverlab.film.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.storage.NegativeFiles
import com.silverlab.film.storage.NegativePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
internal fun NegativeViewer(negative: NegativePreview,onBack: () -> Unit) {
    BackHandler(onBack=onBack)
    val meta=negative.meta
    val safelight=Color(0xffe88d4f)
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var exporting by remember(negative) { mutableStateOf(false) }
    var status by remember(negative) { mutableStateOf<String?>(null) }
    var showDensity by remember(negative.archive) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(Color(0xff0b0b0d)).statusBarsPadding().navigationBarsPadding()) {
        Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.padding(8.dp)) {
            IconButton(onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack,AppStrings.tr("Back","Назад"),tint=Color.White)
            }
            Column {
                Text(AppStrings.tr("T-Max 100 · D-76 density negative","T-Max 100 · Негатив плотности D‑76"),color=safelight,fontSize=13.sp)
                Text(String.format(Locale.US,"%d×%d · %.2f min · 20 °C · %+.3f EV",meta.width,meta.height,meta.minutes,meta.ev),
                    color=Color.LightGray,fontSize=10.sp)
            }
        }
        Image(negative.image.asImageBitmap(),AppStrings.tr("Neutral transmission of the saved negative","Нейтральная трансмиссия сохранённого негатива"),
            modifier=Modifier.fillMaxWidth().weight(1f).padding(10.dp),contentScale=ContentScale.Fit)
        Text(AppStrings.tr("Absolute diffuse visual density, including base + fog. Display: neutral transmitted light, no development.",
                           "Абсолютная диффузная оптическая плотность с подложкой и вуалью. Просмотр на просвет, без повторной проявки."),
            color=Color.LightGray,fontSize=11.sp,modifier=Modifier.padding(14.dp))
        Button(
            enabled=!exporting,
            colors=ButtonDefaults.buttonColors(containerColor=safelight,contentColor=Color(0xff0b0b0d)),
            onClick = {
                exporting=true
                status=null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val job=currentCoroutineContext()
                            NegativeFiles.saveLinearTransmission(context,negative.archive) {job.ensureActive()}
                        }
                        status=AppStrings.tr("Saved to Downloads/SilverLab","Сохранено в Downloads/SilverLab")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        status=AppStrings.tr("Could not save the linear PNG","Не удалось сохранить линейный PNG")
                    } finally {
                        exporting=false
                    }
                }
            },
            modifier=Modifier.align(Alignment.CenterHorizontally).padding(horizontal=12.dp)
        ) {
            Text(if (exporting) AppStrings.tr("Saving…","Сохранение…")
                 else AppStrings.tr("Linear transmission · 16-bit PNG","Линейная трансмиссия · PNG 16 бит"))
        }
        status?.let { Text(it,color=Color.LightGray,fontSize=11.sp,modifier=Modifier.align(Alignment.CenterHorizontally).padding(6.dp)) }
        TextButton(onClick={ showDensity=true },modifier=Modifier.align(Alignment.CenterHorizontally)) {
            Text(AppStrings.tr("Central density","Плотность в центре"),color=safelight)
        }
    }
    if (showDensity) NegativeDensityPanel(negative.archive) { showDensity=false }
}
