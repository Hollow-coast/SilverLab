package com.silverlab.film.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.cos
import kotlin.math.sin

/**
 * Analog Darkroom & 35mm Film Strip animated splash screen (v0.38).
 * Replaces the plain system grey/black launch screen with a safelight amber developing aperture,
 * 35mm film sprocket perforations, and emulsion edge markings; fades out smoothly (~1.15 s) or on tap.
 */
@Composable
fun SilverLabSplashOverlay(onFinished: () -> Unit) {
    val developProgress = remember { Animatable(0f) }
    val apertureSpin = remember { Animatable(0f) }
    val overlayAlpha = remember { Animatable(1f) }
    var dismissed by remember { mutableStateOf(false) }

    fun dismissNow() {
        if (dismissed) return
        dismissed = true
        onFinished()
    }

    LaunchedEffect(Unit) {
        launch {
            developProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 720, easing = FastOutSlowInEasing)
            )
        }
        launch {
            apertureSpin.animateTo(
                targetValue = 60f,
                animationSpec = tween(durationMillis = 950, easing = LinearEasing)
            )
        }
        delay(980)
        overlayAlpha.animateTo(
            targetValue = 0f,
            animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing)
        )
        dismissNow()
    }

    val p = developProgress.value
    val rot = apertureSpin.value

    Box(
        modifier = Modifier
            .fillMaxSize()
            .alpha(overlayAlpha.value)
            .background(Color(0xFF0B0B0D))
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() }
            ) { dismissNow() }
    ) {
        // Safelight radial glow + 35mm film sprocket borders + animated 6-blade aperture
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val cy = h * 0.46f

            // Warm darkroom safelight glow expanding as the latent image "develops"
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFE88D4F).copy(alpha = 0.24f * p),
                        Color(0xFF8C2D19).copy(alpha = 0.10f * p),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = w * (0.48f + 0.18f * p)
                ),
                radius = w * 0.7f,
                center = Offset(cx, cy)
            )

            // Top & bottom 35mm film sprocket perforations
            val sprocketW = 24f
            val sprocketH = 34f
            val pitch = 68f
            val count = (w / pitch).toInt() + 2
            val sprocketColor = Color(0xFF232026).copy(alpha = 0.4f + 0.6f * p)
            val borderColor = Color(0xFFE88D4F).copy(alpha = 0.18f * p)
            for (i in 0 until count) {
                val x = i * pitch + 16f
                drawRoundRect(
                    color = sprocketColor,
                    topLeft = Offset(x, 62f),
                    size = Size(sprocketW, sprocketH),
                    cornerRadius = CornerRadius(6f, 6f)
                )
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(x, 62f),
                    size = Size(sprocketW, sprocketH),
                    cornerRadius = CornerRadius(6f, 6f),
                    style = Stroke(width = 1.2f)
                )
                drawRoundRect(
                    color = sprocketColor,
                    topLeft = Offset(x, h - 108f),
                    size = Size(sprocketW, sprocketH),
                    cornerRadius = CornerRadius(6f, 6f)
                )
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(x, h - 108f),
                    size = Size(sprocketW, sprocketH),
                    cornerRadius = CornerRadius(6f, 6f),
                    style = Stroke(width = 1.2f)
                )
            }

            // Animated 6-blade mechanical iris aperture
            val outerR = minOf(w, h) * 0.155f
            val innerR = outerR * (0.34f + 0.22f * p)
            drawCircle(
                color = Color(0xFFE88D4F).copy(alpha = 0.65f * p),
                radius = outerR,
                center = Offset(cx, cy),
                style = Stroke(width = 3.2f)
            )
            drawCircle(
                color = Color(0xFF26F7C7).copy(alpha = 0.28f * p),
                radius = outerR + 14f,
                center = Offset(cx, cy),
                style = Stroke(width = 1.4f)
            )
            rotate(degrees = rot, pivot = Offset(cx, cy)) {
                for (b in 0 until 6) {
                    val a0 = Math.toRadians(b * 60.0)
                    val a1 = Math.toRadians(b * 60.0 + 78.0)
                    val p0 = Offset(
                        cx + (innerR * cos(a0)).toFloat(),
                        cy + (innerR * sin(a0)).toFloat()
                    )
                    val p1 = Offset(
                        cx + (outerR * cos(a1)).toFloat(),
                        cy + (outerR * sin(a1)).toFloat()
                    )
                    drawLine(
                        color = Color(0xFFE88D4F).copy(alpha = 0.85f * p),
                        start = p0,
                        end = p1,
                        strokeWidth = 3.0f
                    )
                }
            }
        }

        // Top 35mm rebate film-edge code
        Text(
            text = "◀ 36A   SILVERLAB 0.39.2 SAFETY FILM   400TX • PORTRA • 500T   37 ▶",
            color = Color(0xFFE88D4F).copy(alpha = 0.45f * p),
            fontFamily = FontFamily.Monospace,
            fontSize = 8.5.sp,
            letterSpacing = 1.5.sp,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 42.dp)
        )

        // Center brand typography emerging from the darkroom bath
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(top = 180.dp)
                .alpha(p)
        ) {
            Text(
                text = "SILVERLAB",
                color = Color(0xFFE88D4F),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 28.sp,
                letterSpacing = 8.sp
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = AppStrings.tr(
                    "PHYSICAL SILVER-HALIDE EMULSION ENGINE",
                    "ФИЗИЧЕСКИЙ ДВИЖОК ПЛЁНОЧНОЙ ЭМУЛЬСИИ"
                ),
                color = Color(0xFFB8B8C4),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 1.8.sp
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "v0.39.2 • RAW_SENSOR • VULKAN FP16 / GLES • ULTRA HDR",
                color = Color(0xFF26F7C7).copy(alpha = 0.80f),
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                letterSpacing = 1.2.sp
            )
        }

        // Bottom rebate marking
        Text(
            text = "DARKROOM SAFELIGHT INITIALIZING...",
            color = Color(0xFF7E7E8A).copy(alpha = 0.7f * p),
            fontFamily = FontFamily.Monospace,
            fontSize = 8.5.sp,
            letterSpacing = 2.sp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 44.dp)
        )
    }
}
