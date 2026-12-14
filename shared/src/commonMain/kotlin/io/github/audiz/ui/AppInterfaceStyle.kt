package io.github.audiz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
data class AppStyleTokens(
    val style: AppInterfaceStyle,
    val cardShape: CornerBasedShape,
    val coverShape: CornerBasedShape,
    val fieldShape: CornerBasedShape,
    val buttonShape: CornerBasedShape,
    val cardBorderWidth: Dp,
    val cardBorderAlpha: Float,
    val tonalCard: Boolean,
    val compactRows: Boolean,
)

val LocalAppStyle = staticCompositionLocalOf {
    AppStyleTokens(
        style = AppInterfaceStyle.ORIGINAL,
        cardShape = RoundedCornerShape(12.dp),
        coverShape = RoundedCornerShape(8.dp),
        fieldShape = RoundedCornerShape(12.dp),
        buttonShape = RoundedCornerShape(12.dp),
        cardBorderWidth = 0.dp,
        cardBorderAlpha = 0f,
        tonalCard = false,
        compactRows = false,
    )
}

@Composable
fun appStyleTokens(style: AppInterfaceStyle = LocalAppStyle.current.style): AppStyleTokens = when (style) {
    AppInterfaceStyle.ORIGINAL -> AppStyleTokens(
        style, RoundedCornerShape(12.dp), RoundedCornerShape(8.dp), RoundedCornerShape(12.dp),
        RoundedCornerShape(12.dp), 0.dp, 0f, tonalCard = false, compactRows = false,
    )
    AppInterfaceStyle.AURORA -> AppStyleTokens(
        style, RoundedCornerShape(28.dp), RoundedCornerShape(22.dp), RoundedCornerShape(22.dp),
        RoundedCornerShape(20.dp), 1.dp, 0.24f, tonalCard = true, compactRows = false,
    )
    AppInterfaceStyle.CALM -> AppStyleTokens(
        style, RoundedCornerShape(32.dp), RoundedCornerShape(26.dp), RoundedCornerShape(28.dp),
        RoundedCornerShape(26.dp), 0.dp, 0f, tonalCard = true, compactRows = false,
    )
    AppInterfaceStyle.FOCUS -> AppStyleTokens(
        style, RoundedCornerShape(18.dp), RoundedCornerShape(12.dp), RoundedCornerShape(14.dp),
        RoundedCornerShape(14.dp), 1.dp, 0.12f, tonalCard = false, compactRows = true,
    )
    AppInterfaceStyle.AFTERHOURS -> AppStyleTokens(
        style, CutCornerShape(16.dp), CutCornerShape(12.dp), CutCornerShape(10.dp),
        CutCornerShape(10.dp), 1.dp, 0.34f, tonalCard = true, compactRows = true,
    )
    AppInterfaceStyle.CASSETTE -> AppStyleTokens(
        style, RoundedCornerShape(10.dp), RoundedCornerShape(6.dp), RoundedCornerShape(8.dp),
        RoundedCornerShape(8.dp), 1.dp, 0.28f, tonalCard = true, compactRows = true,
    )
}

fun appShapes(tokens: AppStyleTokens): Shapes = Shapes(
    extraSmall = tokens.coverShape,
    small = tokens.buttonShape,
    medium = tokens.cardShape,
    large = tokens.cardShape,
    extraLarge = tokens.cardShape,
)

fun appTypography(style: AppInterfaceStyle): Typography {
    val base = Typography()
    if (style == AppInterfaceStyle.ORIGINAL) return base
    val headlineWeight = when (style) {
        AppInterfaceStyle.AFTERHOURS -> FontWeight.Black
        AppInterfaceStyle.CASSETTE -> FontWeight.Bold
        else -> FontWeight.SemiBold
    }
    val spacing = when (style) {
        AppInterfaceStyle.AFTERHOURS -> (-0.7).sp
        AppInterfaceStyle.CASSETTE -> 0.2.sp
        AppInterfaceStyle.FOCUS -> 0.1.sp
        else -> (-0.25).sp
    }
    fun TextStyle.display() = copy(fontWeight = headlineWeight, letterSpacing = spacing)
    fun TextStyle.label() = copy(
        fontWeight = if (style == AppInterfaceStyle.AFTERHOURS || style == AppInterfaceStyle.CASSETTE) FontWeight.Bold else fontWeight,
        letterSpacing = if (style == AppInterfaceStyle.AFTERHOURS || style == AppInterfaceStyle.CASSETTE) 0.7.sp else letterSpacing,
    )
    return base.copy(
        displayLarge = base.displayLarge.display(), displayMedium = base.displayMedium.display(), displaySmall = base.displaySmall.display(),
        headlineLarge = base.headlineLarge.display(), headlineMedium = base.headlineMedium.display(), headlineSmall = base.headlineSmall.display(),
        titleLarge = base.titleLarge.display(), titleMedium = base.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = base.labelLarge.label(), labelMedium = base.labelMedium.label(), labelSmall = base.labelSmall.label(),
    )
}

@Composable
fun appCardColor(): Color {
    val colors = MaterialTheme.colorScheme
    return when (LocalAppStyle.current.style) {
        AppInterfaceStyle.ORIGINAL -> colors.surfaceContainerLow
        AppInterfaceStyle.AURORA -> colors.surfaceContainer.copy(alpha = 0.72f)
        AppInterfaceStyle.CALM -> colors.primaryContainer.copy(alpha = 0.38f)
        AppInterfaceStyle.FOCUS -> colors.surfaceContainerLow
        AppInterfaceStyle.AFTERHOURS -> colors.surfaceContainer.copy(alpha = 0.88f)
        AppInterfaceStyle.CASSETTE -> colors.secondaryContainer.copy(alpha = 0.44f)
    }
}

fun Modifier.appCard(modifier: Modifier = Modifier): Modifier = composed {
    val tokens = LocalAppStyle.current
    val colors = MaterialTheme.colorScheme
    this.then(modifier)
        .clip(tokens.cardShape)
        .background(appCardColor())
        .border(tokens.cardBorderWidth, colors.primary.copy(alpha = tokens.cardBorderAlpha), tokens.cardShape)
}

@Composable
fun AppStyleBackdrop(style: AppInterfaceStyle = LocalAppStyle.current.style) {
    if (style == AppInterfaceStyle.ORIGINAL) return
    val colors = MaterialTheme.colorScheme
    val dark = colors.background.luminance() < 0.5f
    Box(
        Modifier.fillMaxSize().drawBehind {
            when (style) {
                AppInterfaceStyle.AURORA -> {
                    drawRect(Brush.radialGradient(listOf(colors.primary.copy(alpha = if (dark) 0.18f else 0.13f), Color.Transparent), center = Offset(size.width * 0.12f, 0f), radius = size.width * 0.8f))
                    drawRect(Brush.radialGradient(listOf(colors.secondary.copy(alpha = if (dark) 0.14f else 0.10f), Color.Transparent), center = Offset(size.width, size.height * 0.35f), radius = size.height * 0.7f))
                }
                AppInterfaceStyle.CALM -> {
                    drawRect(Brush.verticalGradient(listOf(colors.primaryContainer.copy(alpha = 0.48f), colors.background, colors.secondaryContainer.copy(alpha = 0.30f))))
                    repeat(4) { index ->
                        val y = size.height * (0.2f + index * 0.22f)
                        drawOval(colors.primary.copy(alpha = 0.025f), topLeft = Offset(-size.width * 0.25f, y), size = Size(size.width * 1.5f, size.height * 0.18f))
                    }
                }
                AppInterfaceStyle.FOCUS -> {
                    drawRect(Brush.radialGradient(listOf(colors.secondaryContainer.copy(alpha = 0.38f), colors.background), center = Offset(size.width * 0.5f, size.height * 0.15f), radius = size.maxDimension))
                }
                AppInterfaceStyle.AFTERHOURS -> {
                    drawRect(Brush.radialGradient(listOf(colors.primary.copy(alpha = 0.07f), Color.Transparent), center = Offset(size.width * 0.8f, 0f), radius = size.width))
                    val gap = 44.dp.toPx()
                    var x = -size.height
                    while (x < size.width) {
                        drawLine(colors.primary.copy(alpha = 0.028f), Offset(x, size.height), Offset(x + size.height, 0f), strokeWidth = 1.dp.toPx())
                        x += gap
                    }
                    drawRect(colors.primary.copy(alpha = 0.5f), topLeft = Offset.Zero, size = Size(size.width, 2.dp.toPx()))
                }
                AppInterfaceStyle.CASSETTE -> {
                    drawRect(Brush.verticalGradient(listOf(colors.secondaryContainer.copy(alpha = 0.26f), colors.background)))
                    val step = 5.dp.toPx()
                    var y = 0f
                    var index = 0
                    while (y < size.height) {
                        if (index % 2 == 0) drawLine(colors.secondary.copy(alpha = 0.022f), Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                        y += step
                        index++
                    }
                    drawCircle(colors.primary.copy(alpha = 0.035f), radius = size.minDimension * 0.34f, center = Offset(size.width * 0.92f, size.height * 0.12f), style = Stroke(width = 18.dp.toPx()))
                }
                AppInterfaceStyle.ORIGINAL -> Unit
            }
        }
    )
}
