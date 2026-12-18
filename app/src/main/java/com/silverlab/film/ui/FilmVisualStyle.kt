package com.silverlab.film.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.silverlab.film.engine.FilmProfileRepository
import com.silverlab.film.engine.FilmStock
import com.silverlab.film.engine.LabRecipe
import com.silverlab.film.engine.PaperLutRepository
import com.silverlab.film.engine.ScannerProfile

data class CardVisualPalette(
    val accent: Color,
    val secondary: Color,
    val gradStart: Color,
    val gradEnd: Color,
    val code: String,
    val isCinema: Boolean = false
)

object FilmVisualStyle {

    fun forStock(stock: FilmStock): CardVisualPalette = when (stock.id) {
        "kodak_portra_400" -> CardVisualPalette(
            accent = Color(0xFFE89B48),
            secondary = Color(0xFFB85D28),
            gradStart = Color(0xFF332114),
            gradEnd = Color(0xFF171312),
            code = "400"
        )
        "kodak_portra_160" -> CardVisualPalette(
            accent = Color(0xFFE5B26B),
            secondary = Color(0xFFA86F38),
            gradStart = Color(0xFF2E2316),
            gradEnd = Color(0xFF161413),
            code = "160"
        )
        "kodak_gold_200" -> CardVisualPalette(
            accent = Color(0xFFF5C238),
            secondary = Color(0xFFD47A1C),
            gradStart = Color(0xFF36280E),
            gradEnd = Color(0xFF171410),
            code = "200"
        )
        "cinestill_800t" -> CardVisualPalette(
            accent = Color(0xFFFF4D5E),
            secondary = Color(0xFF28B8C8),
            gradStart = Color(0xFF36141D),
            gradEnd = Color(0xFF102129),
            code = "800T",
            isCinema = true
        )
        "kodak_vision3_500t" -> CardVisualPalette(
            accent = Color(0xFF4CA3F5),
            secondary = Color(0xFFD9823B),
            gradStart = Color(0xFF142438),
            gradEnd = Color(0xFF241914),
            code = "500T",
            isCinema = true
        )
        "kodak_ektachrome_e100" -> CardVisualPalette(
            accent = Color(0xFF4D8DFF),
            secondary = Color(0xFFF2C94C),
            gradStart = Color(0xFF13223D),
            gradEnd = Color(0xFF141620),
            code = "E100"
        )
        "kodak_trix_400" -> CardVisualPalette(
            accent = Color(0xFFE6C84F),
            secondary = Color(0xFF9EA0AA),
            gradStart = Color(0xFF2B291E),
            gradEnd = Color(0xFF16161A),
            code = "400TX"
        )
        "ilford_hp5_400" -> CardVisualPalette(
            accent = Color(0xFF5CCB8E),
            secondary = Color(0xFFB8C2BE),
            gradStart = Color(0xFF152B21),
            gradEnd = Color(0xFF151817),
            code = "HP5"
        )
        "fuji_superia_400" -> CardVisualPalette(
            accent = Color(0xFF2AD688),
            secondary = Color(0xFFE05288),
            gradStart = Color(0xFF112E22),
            gradEnd = Color(0xFF1E1420),
            code = "S400"
        )
        "fuji_acros_100_ii" -> CardVisualPalette(
            accent = Color(0xFF8CD6D0),
            secondary = Color(0xFF9AA6A8),
            gradStart = Color(0xFF172829),
            gradEnd = Color(0xFF15171A),
            code = "100II"
        )
        else -> CardVisualPalette(
            accent = Color(0xFFE88D4F),
            secondary = Color(0xFF8E8E9A),
            gradStart = Color(0xFF261C15),
            gradEnd = Color(0xFF16161A),
            code = "${stock.isoRating}"
        )
    }

    fun forRecipe(recipe: LabRecipe): CardVisualPalette = when (recipe.id) {
        "kodachrome_archive" -> CardVisualPalette(
            accent = Color(0xFFF2A93B),
            secondary = Color(0xFFD93B3B),
            gradStart = Color(0xFF361E12),
            gradEnd = Color(0xFF211316),
            code = "K64"
        )
        else -> forStock(recipe.settings.stock)
    }

    fun forScanner(scanner: ScannerProfile): CardVisualPalette = when {
        scanner.id.contains("frontier") -> CardVisualPalette(
            accent = Color(0xFF2ED199),
            secondary = Color(0xFF167A59),
            gradStart = Color(0xFF112B23),
            gradEnd = Color(0xFF15181B),
            code = "SP3K"
        )
        scanner.id.contains("noritsu") -> CardVisualPalette(
            accent = Color(0xFF7395FF),
            secondary = Color(0xFF3F59B5),
            gradStart = Color(0xFF151E38),
            gradEnd = Color(0xFF15161D),
            code = "HS18"
        )
        scanner.id.contains("2383") -> CardVisualPalette(
            accent = Color(0xFF45B8FF),
            secondary = Color(0xFFE08B3E),
            gradStart = Color(0xFF132738),
            gradEnd = Color(0xFF241A13),
            code = "2383",
            isCinema = true
        )
        scanner.id.contains("premier_lut") || scanner.id.contains("portra_endura_lut") -> CardVisualPalette(
            accent = Color(0xFFF0A84B),
            secondary = Color(0xFFC45B3B),
            gradStart = Color(0xFF302013),
            gradEnd = Color(0xFF181518),
            code = "LUT"
        )
        scanner.id.contains("endura") -> CardVisualPalette(
            accent = Color(0xFFE59247),
            secondary = Color(0xFF9C4E24),
            gradStart = Color(0xFF2B1D13),
            gradEnd = Color(0xFF161518),
            code = "RA-4"
        )
        scanner.id.contains("ilford") -> CardVisualPalette(
            accent = Color(0xFFC8CED8),
            secondary = Color(0xFF6E7685),
            gradStart = Color(0xFF23262E),
            gradEnd = Color(0xFF15161A),
            code = "FB"
        )
        else -> CardVisualPalette(
            accent = Color(0xFF4DD4C6),
            secondary = Color(0xFF2A7B75),
            gradStart = Color(0xFF122929),
            gradEnd = Color(0xFF15171A),
            code = "LOG"
        )
    }
}

/** Miniature 35mm film canister (or cinema reel) drawn in the stock's signature box-art colors. */
@Composable
fun FilmCanisterBadge(palette: CardVisualPalette, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(28.dp, 32.dp)) {
        val w = size.width
        val h = size.height
        if (palette.isCinema) {
            // 35mm Cinema Reel icon
            val r = minOf(w, h) * 0.44f
            val c = Offset(w * 0.5f, h * 0.5f)
            drawCircle(color = palette.secondary.copy(alpha = 0.32f), radius = r, center = c)
            drawCircle(color = palette.accent, radius = r, center = c, style = Stroke(width = 3.2f))
            drawCircle(color = palette.accent, radius = r * 0.28f, center = c)
            drawCircle(color = palette.secondary, radius = r * 0.16f, center = Offset(c.x, c.y - r * 0.58f))
            drawCircle(color = palette.secondary, radius = r * 0.16f, center = Offset(c.x - r * 0.50f, c.y + r * 0.30f))
            drawCircle(color = palette.secondary, radius = r * 0.16f, center = Offset(c.x + r * 0.50f, c.y + r * 0.30f))
        } else {
            // Classic 35mm DX Film Canister
            // Top spool nub
            drawRoundRect(
                color = Color(0xFFB8BAC4),
                topLeft = Offset(w * 0.34f, h * 0.04f),
                size = Size(w * 0.32f, h * 0.13f),
                cornerRadius = CornerRadius(3f, 3f)
            )
            // Canister body
            drawRoundRect(
                color = Color(0xFF1E1E24),
                topLeft = Offset(w * 0.16f, h * 0.15f),
                size = Size(w * 0.68f, h * 0.78f),
                cornerRadius = CornerRadius(6f, 6f)
            )
            // Signature color label band
            drawRect(
                color = palette.accent,
                topLeft = Offset(w * 0.16f, h * 0.30f),
                size = Size(w * 0.68f, h * 0.34f)
            )
            // Secondary stripe
            drawRect(
                color = palette.secondary,
                topLeft = Offset(w * 0.16f, h * 0.64f),
                size = Size(w * 0.68f, h * 0.11f)
            )
            // Canister outline
            drawRoundRect(
                color = palette.accent.copy(alpha = 0.75f),
                topLeft = Offset(w * 0.16f, h * 0.15f),
                size = Size(w * 0.68f, h * 0.78f),
                cornerRadius = CornerRadius(6f, 6f),
                style = Stroke(width = 2.2f)
            )
        }
    }
}

/** Miniature optical scanner / dichroic prism badge in the scanner's signature color. */
@Composable
fun ScannerOpticBadge(palette: CardVisualPalette, isLut: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.size(28.dp, 30.dp)) {
        val w = size.width
        val h = size.height
        val c = Offset(w * 0.5f, h * 0.5f)
        drawRoundRect(
            color = palette.gradStart,
            topLeft = Offset(w * 0.10f, h * 0.12f),
            size = Size(w * 0.80f, h * 0.76f),
            cornerRadius = CornerRadius(8f, 8f)
        )
        drawRoundRect(
            color = palette.accent.copy(alpha = 0.85f),
            topLeft = Offset(w * 0.10f, h * 0.12f),
            size = Size(w * 0.80f, h * 0.76f),
            cornerRadius = CornerRadius(8f, 8f),
            style = Stroke(width = 2.4f)
        )
        // Optical lens element
        drawCircle(color = palette.secondary.copy(alpha = 0.45f), radius = w * 0.24f, center = c)
        drawCircle(color = palette.accent, radius = w * 0.24f, center = c, style = Stroke(width = 2.2f))
        if (isLut) {
            drawCircle(color = Color.White, radius = w * 0.08f, center = Offset(c.x + w * 0.07f, c.y - w * 0.07f))
        }
    }
}

@Composable
fun StyledRecipeCard(
    recipe: LabRecipe,
    selected: Boolean,
    isRussian: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pal = FilmVisualStyle.forRecipe(recipe)
    val bgBrush = Brush.linearGradient(
        colors = if (selected) {
            listOf(pal.gradStart, pal.gradEnd)
        } else {
            listOf(pal.gradStart.copy(alpha = 0.55f), Color(0xFF15151A))
        }
    )
    Row(
        modifier = modifier
            .width(184.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bgBrush)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) pal.accent else pal.accent.copy(alpha = 0.28f),
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilmCanisterBadge(palette = pal)
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = recipe.name,
                color = if (selected) pal.accent else Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = recipe.displayTag(isRussian),
                color = pal.accent.copy(alpha = 0.92f),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = "${recipe.settings.stock.name.substringAfter(" ")} → ${recipe.settings.scanner.name.substringBefore(" ")}",
                color = Color(0xFF9E9EAA),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun StyledFilmStockCard(
    stock: FilmStock,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    favorite: Boolean = false
) {
    val pal = FilmVisualStyle.forStock(stock)
    val bgBrush = Brush.linearGradient(
        colors = if (selected) {
            listOf(pal.gradStart, pal.gradEnd)
        } else {
            listOf(pal.gradStart.copy(alpha = 0.55f), Color(0xFF15151A))
        }
    )
    Row(
        modifier = modifier
            .width(178.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bgBrush)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) pal.accent else pal.accent.copy(alpha = 0.28f),
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilmCanisterBadge(palette = pal)
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stock.name,
                color = if (selected) pal.accent else Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = (if (favorite) "★ " else "") + "${stock.process} • ISO ${stock.isoRating}",
                color = pal.accent.copy(alpha = 0.90f),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.5.sp,
                maxLines = 1
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = GrainProvenanceCaption.stock(stock, FilmProfileRepository.profileFor(stock), AppStrings.isRussian)
                    + " • ${FilmProfileRepository.statusLabel(stock)}",
                color = Color(0xFF9E9EAA),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun StyledScannerCard(
    scanner: ScannerProfile,
    activeStock: FilmStock,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pal = FilmVisualStyle.forScanner(scanner)
    val bgBrush = Brush.linearGradient(
        colors = if (selected) {
            listOf(pal.gradStart, pal.gradEnd)
        } else {
            listOf(pal.gradStart.copy(alpha = 0.55f), Color(0xFF15151A))
        }
    )
    Row(
        modifier = modifier
            .width(186.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bgBrush)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) pal.accent else pal.accent.copy(alpha = 0.28f),
                shape = RoundedCornerShape(12.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ScannerOpticBadge(palette = pal, isLut = scanner.lutCapable)
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = scanner.name,
                color = if (selected) pal.accent else Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = scanner.category,
                color = pal.accent.copy(alpha = 0.90f),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.5.sp,
                maxLines = 1
            )
            Spacer(Modifier.height(1.dp))
            Text(
                text = if (scanner.lutCapable)
                    PaperLutRepository.stageLabel(activeStock, scanner)
                else
                    "γ=${scanner.paperGamma} • Roll ${scanner.shoulderRoll}",
                color = Color(0xFF9E9EAA),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
