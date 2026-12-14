package io.github.audiz.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.audiz.dsp.AudioVisualizer
import io.github.audiz.player.PlayerUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun AnimatedPlayerCover(
    state: PlayerUiState,
    modifier: Modifier = Modifier,
    onCoverClick: (() -> Unit)? = null,
    onOpenEqualizer: (() -> Unit)? = null,
    spectrumModifier: Modifier = Modifier,
) {
    val coverCornerRadius = 24.dp
    val coverBitmap = rememberCoverBitmap(state.coverUri, 600)
    // Палитра считается по пикселям обложки — вне UI-потока
    val ambilightPalette by produceState<AmbilightPalette?>(null, coverBitmap) {
        value = coverBitmap?.let { bitmap ->
            withContext(Dispatchers.Default) { extractAmbilightPalette(bitmap) }
        }
    }

    // «Дыхание» подсветки: только во время воспроизведения и на общей сетке ~30 fps
    val isActivelyPlaying = state.isActivelyPlaying
    val breathingAlphaState = remember { mutableFloatStateOf(0.50f) }
    LaunchedEffect(isActivelyPlaying) {
        if (!isActivelyPlaying) {
            breathingAlphaState.floatValue = 0.50f
            return@LaunchedEffect
        }
        val ticker = DecorFrameTicker()
        var startNs = 0L
        while (isActive) {
            ticker.awaitFrame { frameNs, _ ->
                if (startNs == 0L) startNs = frameNs
                val halfCycles = (frameNs - startNs) / 3_200_000_000.0
                val phase = (halfCycles % 2.0).toFloat()
                val progress = if (phase < 1f) phase else 2f - phase
                breathingAlphaState.floatValue = 0.65f + 0.25f * FastOutSlowInEasing.transform(progress)
            }
        }
    }
    val breathingAlpha by breathingAlphaState

    Box(modifier, contentAlignment = Alignment.Center) {
        val glowLeft = ambilightPalette?.left ?: MaterialTheme.colorScheme.primary
        val glowRight = ambilightPalette?.right ?: MaterialTheme.colorScheme.secondary

        // Мягкий Ambilight-ореол растеризуется один раз в bitmap (при смене размера
        // или цветов), а каждый кадр выводится одной текстурой с «дышащей» прозрачностью.
        Spacer(
            modifier = Modifier
                .fillMaxSize()
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val maxDistance = 96.dp.toPx()
                    val glowImage = if (w > 0f && h > 0f) {
                        renderAmbilightGlow(
                            density = this,
                            width = w,
                            height = h,
                            maxDistance = maxDistance,
                            baseCornerRadius = coverCornerRadius.toPx(),
                            glowLeft = glowLeft,
                            glowRight = glowRight
                        )
                    } else null
                    onDrawBehind {
                        if (glowImage != null) {
                            drawImage(
                                image = glowImage,
                                topLeft = Offset(-maxDistance, -maxDistance),
                                alpha = breathingAlpha.coerceIn(0f, 1f)
                            )
                        }
                    }
                }
        )

        FullPlayerCover(
            state = state,
            bitmap = coverBitmap,
            modifier = Modifier.fillMaxSize(),
            coverCornerRadius = coverCornerRadius,
            onClick = onCoverClick,
        ) {
            if (state.isSpectrumVisualizerEnabled) {
                CoverSpectrumVisualizer(
                    isPlaying = state.isActivelyPlaying,
                    glowLeft = glowLeft,
                    glowRight = glowRight,
                    onOpenEqualizer = onOpenEqualizer,
                    coverCornerRadius = coverCornerRadius,
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .then(spectrumModifier)
                )
            }
        }
    }
}

/**
 * Растеризует мягкий Ambilight-ореол в bitmap размером обложки плюс [maxDistance] с каждой стороны:
 * широкий диффузный радиальный ореол (плавно растворяется в ноль без видимой границы)
 * + мягкое прилегающее свечение вдоль скруглённых краёв обложки.
 */
private fun renderAmbilightGlow(
    density: Density,
    width: Float,
    height: Float,
    maxDistance: Float,
    baseCornerRadius: Float,
    glowLeft: Color,
    glowRight: Color
): ImageBitmap {
    val imageW = (width + 2 * maxDistance).roundToInt().coerceAtLeast(1)
    val imageH = (height + 2 * maxDistance).roundToInt().coerceAtLeast(1)
    val image = ImageBitmap(imageW, imageH)
    val canvas = androidx.compose.ui.graphics.Canvas(image)
    CanvasDrawScope().draw(density, LayoutDirection.Ltr, canvas, Size(imageW.toFloat(), imageH.toFloat())) {
        // 1. Внешнее диффузное свечение: два широких радиальных градиента,
        // которые плавно сходятся строго в 0 до границ bitmap — без читаемого овала.
        val centerY = maxDistance + height * 0.5f
        val leftCenter = Offset(maxDistance + width * 0.40f, centerY)
        val rightCenter = Offset(maxDistance + width * 0.60f, centerY)
        val lobeRadius = (maxDistance + minOf(width * 0.40f, height * 0.50f)).coerceAtLeast(1f)

        fun drawDiffuseLobe(center: Offset, color: Color) {
            drawCircle(
                brush = Brush.radialGradient(
                    colorStops = arrayOf(
                        0.00f to color.copy(alpha = 0.52f),
                        0.45f to color.copy(alpha = 0.42f),
                        0.65f to color.copy(alpha = 0.22f),
                        0.80f to color.copy(alpha = 0.08f),
                        0.92f to color.copy(alpha = 0.02f),
                        1.00f to color.copy(alpha = 0.00f),
                    ),
                    center = center,
                    radius = lobeRadius,
                ),
                radius = lobeRadius,
                center = center,
            )
        }

        drawDiffuseLobe(leftCenter, glowLeft)
        drawDiffuseLobe(rightCenter, glowRight)

        // 2. Ближнее свечение вокруг контура обложки с квадратичным затуханием строго в ноль,
        // чтобы у самих краёв арта сохранялась насыщенная подсветка без ступеньки на переходе.
        val innerDistance = maxDistance * 0.45f
        val innerSteps = 20
        for (i in innerSteps downTo 1) {
            val factor = i.toFloat() / innerSteps
            val d = factor * innerDistance
            val fade = 1f - factor
            val alpha = (0.09f * fade * fade * exp(-1.6f * factor * factor)).coerceIn(0f, 1f)
            if (alpha <= 0.0005f) continue
            drawRoundRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(glowLeft.copy(alpha = alpha), glowRight.copy(alpha = alpha)),
                    startX = maxDistance - d,
                    endX = maxDistance + width + d
                ),
                topLeft = Offset(maxDistance - d, maxDistance - d),
                size = Size(width + 2 * d, height + 2 * d),
                cornerRadius = CornerRadius(baseCornerRadius + d, baseCornerRadius + d)
            )
        }
    }
    return image
}

data class AmbilightPalette(
    val left: Color,
    val right: Color,
    val center: Color
)

/**
 * 🎨 Безопасное извлечение насыщенных (vibrant) цветов из обложки альбома.
 * Игнорирует белые/черные/серые рамки и находит истинные акцентные цвета арта.
 */
fun extractAmbilightPalette(bitmap: androidx.compose.ui.graphics.ImageBitmap?): AmbilightPalette? {
    if (bitmap == null) return null
    return runCatching {
        val pixelMap = bitmap.toPixelMap()
        val w = pixelMap.width
        val h = pixelMap.height
        if (w <= 0 || h <= 0) return null

        fun findVibrantInRegion(minX: Int, maxX: Int): Color {
            var bestScore = 0f
            var bestColor = Color.Transparent
            val stepX = ((maxX - minX) / 12).coerceAtLeast(1)
            val stepY = (h / 12).coerceAtLeast(1)

            for (x in minX until maxX step stepX) {
                for (y in 0 until h step stepY) {
                    val c = pixelMap[x, y]
                    val rf = c.red
                    val gf = c.green
                    val bf = c.blue

                    val maxVal = maxOf(rf, gf, bf)
                    val minVal = minOf(rf, gf, bf)
                    val delta = maxVal - minVal
                    val saturation = if (maxVal > 0.05f) delta / maxVal else 0f
                    val brightness = maxVal

                    if (brightness in 0.15f..0.98f && saturation > 0.20f) {
                        val score = saturation * brightness
                        if (score > bestScore) {
                            bestScore = score
                            bestColor = c
                        }
                    }
                }
            }
            return if (bestScore > 0f) bestColor else pixelMap[minX + (maxX - minX) / 2, h / 2]
        }

        val leftColor = findVibrantInRegion(0, w / 2)
        val rightColor = findVibrantInRegion(w / 2, w)
        val centerColor = pixelMap[w / 2, h / 2]

        AmbilightPalette(
            left = leftColor,
            right = rightColor,
            center = centerColor
        )
    }.getOrNull()
}

/**
 * Спектр вдоль нижнего края обложки с плавным уменьшением высоты и прозрачности по краям.
 * Цвета следуют палитре обложки; клик открывает эквалайзер.
 */
@Composable
fun CoverSpectrumVisualizer(
    isPlaying: Boolean,
    glowLeft: Color,
    glowRight: Color,
    onOpenEqualizer: (() -> Unit)?,
    coverCornerRadius: Dp = 24.dp,
    modifier: Modifier = Modifier
) {
    var frame by remember {
        mutableStateOf(AudioVisualizer.advanceSpectrumFrame(0.016f, isPlaying))
    }

    LaunchedEffect(isPlaying) {
        if (!isPlaying) {
            frame = AudioVisualizer.advanceSpectrumFrame(0.016f, false)
        } else {
            val ticker = DecorFrameTicker()
            while (isActive) {
                ticker.awaitFrame { _, dt ->
                    frame = AudioVisualizer.advanceSpectrumFrame(dt.coerceIn(0.005f, 0.05f), true)
                }
            }
        }
    }

    val numBars = AudioVisualizer.SPECTRUM_BAND_COUNT
    val heightEnvelope = remember(numBars) {
        FloatArray(numBars) { index ->
            sin(PI * (index + 0.5) / numBars).toFloat().pow(0.8f)
        }
    }
    val edgeOpacity = remember(numBars) {
        FloatArray(numBars) { index ->
            val position = (index + 0.5f) / numBars
            val fade = (minOf(position, 1f - position) / 0.14f).coerceIn(0f, 1f)
            fade * fade * (3f - 2f * fade)
        }
    }
    val style = LocalAppInterfaceStyle.current
    val spectrumPrimary = MaterialTheme.colorScheme.primary
    val spectrumSecondary = MaterialTheme.colorScheme.secondary
    val spectrumTertiary = MaterialTheme.colorScheme.tertiary
    val spectrumBackground = MaterialTheme.colorScheme.background
    val visualizerShape = if (style == AppInterfaceStyle.ORIGINAL) {
        RoundedCornerShape(bottomStart = coverCornerRadius, bottomEnd = coverCornerRadius)
    } else {
        LocalAppStyle.current.coverShape
    }
    val scrim = when (style) {
        AppInterfaceStyle.ORIGINAL -> Brush.verticalGradient(
            listOf(Color.Transparent, Color(0x08000000), Color(0x33000000), Color(0x80000000)),
        )
        AppInterfaceStyle.AURORA -> Brush.verticalGradient(
            listOf(Color.Transparent, spectrumPrimary.copy(alpha = 0.05f), spectrumBackground.copy(alpha = 0.48f)),
        )
        AppInterfaceStyle.CALM -> Brush.verticalGradient(
            listOf(Color.Transparent, spectrumBackground.copy(alpha = 0.12f), spectrumBackground.copy(alpha = 0.36f)),
        )
        AppInterfaceStyle.FOCUS -> Brush.verticalGradient(
            listOf(Color.Transparent, spectrumBackground.copy(alpha = 0.24f)),
        )
        AppInterfaceStyle.AFTERHOURS -> Brush.verticalGradient(
            listOf(spectrumPrimary.copy(alpha = 0.04f), Color.Black.copy(alpha = 0.70f)),
        )
        AppInterfaceStyle.CASSETTE -> Brush.verticalGradient(
            listOf(Color(0xFF2A1B12).copy(alpha = 0.08f), Color(0xFF160F0B).copy(alpha = 0.62f)),
        )
    }
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1f / 0.28f)
            .clip(visualizerShape)
            .background(scrim)
            .then(
                if (onOpenEqualizer != null) {
                    Modifier
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onOpenEqualizer.invoke() }
                        )
                        .pointerHoverIcon(PointerIcon.Hand)
                } else {
                    Modifier
                }
            )
    ) {
        val bottomInset = maxOf(maxWidth * 0.045f, coverCornerRadius * 0.45f)
        val spectrumHeight = maxWidth * 0.20f
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(spectrumHeight + bottomInset)
                .align(Alignment.BottomCenter)
        ) {
            val totalW = size.width
            val maxH = size.height - bottomInset.toPx()
            if (totalW <= 0f || maxH <= 0f) return@Canvas
            val barLevels = frame.levels
            val capLevels = frame.peakCaps
            val sideInset = maxOf(totalW * 0.035f, coverCornerRadius.toPx() / 3f)
            val availableW = totalW - 2f * sideInset
            if (availableW <= 0f) return@Canvas
            val preferredSpacing = when (style) {
                AppInterfaceStyle.FOCUS -> 4.dp.toPx()
                AppInterfaceStyle.CASSETTE -> 2.dp.toPx()
                else -> if (numBars >= 25) 2.dp.toPx() else 4.dp.toPx()
            }
            val spacing = minOf(preferredSpacing, availableW / (numBars * 2f))
            val fullBarW = (availableW - (numBars - 1) * spacing) / numBars
            val barW = if (style == AppInterfaceStyle.FOCUS) fullBarW * 0.48f else fullBarW
            val startX = sideInset
            val peakH = 2.dp.toPx()
            val baseline = maxH
            val barBrush = when (style) {
                AppInterfaceStyle.ORIGINAL -> Brush.horizontalGradient(
                    colors = listOf(
                        lerp(glowLeft, Color(0xFFFFF3D4), 0.55f).copy(alpha = 0.98f),
                        lerp(glowRight, Color(0xFFFFF3D4), 0.55f).copy(alpha = 0.98f),
                    ),
                    startX = startX,
                    endX = startX + availableW,
                )
                AppInterfaceStyle.AURORA -> Brush.horizontalGradient(
                    colors = listOf(spectrumTertiary, spectrumPrimary, spectrumSecondary),
                    startX = startX,
                    endX = startX + availableW,
                )
                AppInterfaceStyle.AFTERHOURS -> Brush.verticalGradient(
                    colors = listOf(spectrumSecondary, spectrumPrimary),
                    startY = 0f,
                    endY = maxH,
                )
                AppInterfaceStyle.CASSETTE -> Brush.verticalGradient(
                    colors = listOf(Color(0xFFFFE082), Color(0xFFFFB74D), Color(0xFFD87635)),
                    startY = 0f,
                    endY = maxH,
                )
                else -> Brush.verticalGradient(
                    colors = listOf(spectrumPrimary, spectrumPrimary.copy(alpha = 0.58f)),
                    startY = 0f,
                    endY = maxH,
                )
            }

            if (style == AppInterfaceStyle.CALM) {
                val step = availableW / (numBars - 1).coerceAtLeast(1)
                var previous: Offset? = null
                for (i in 0 until numBars) {
                    val level = if (i < barLevels.size) barLevels[i] else AudioVisualizer.RESTING_LEVEL
                    val envelope = heightEnvelope[i]
                    val point = Offset(
                        x = startX + i * step,
                        y = baseline - maxH * level.coerceIn(0.04f, 1f) * envelope,
                    )
                    previous?.let { start ->
                        drawLine(
                            color = spectrumPrimary.copy(alpha = edgeOpacity[i]),
                            start = start,
                            end = point,
                            strokeWidth = 3.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                    drawCircle(
                        color = spectrumTertiary.copy(alpha = edgeOpacity[i]),
                        radius = 2.3.dp.toPx(),
                        center = point,
                    )
                    previous = point
                }
                return@Canvas
            }

            for (i in 0 until numBars) {
                val rawLevel = if (i < barLevels.size) barLevels[i] else AudioVisualizer.RESTING_LEVEL
                val level = if (style == AppInterfaceStyle.CASSETTE) {
                    kotlin.math.floor(rawLevel.coerceIn(0f, 1f) * 10f) / 10f
                } else {
                    rawLevel
                }
                val envelope = heightEnvelope[i]
                val opacity = edgeOpacity[i]
                val h = (maxH * level.coerceIn(0.08f, 1f)).coerceAtLeast(minOf(barW, maxH)) * envelope
                val x = startX + i * (fullBarW + spacing) + (fullBarW - barW) / 2f
                val y = baseline - h
                val barRadius = when (style) {
                    AppInterfaceStyle.AURORA -> CornerRadius(barW / 2f, barW / 2f)
                    AppInterfaceStyle.CASSETTE -> CornerRadius.Zero
                    else -> CornerRadius(minOf(1.dp.toPx(), barW * 0.2f))
                }

                if (style == AppInterfaceStyle.AURORA) {
                    drawRoundRect(
                        color = spectrumPrimary.copy(alpha = 0.12f * opacity),
                        topLeft = Offset(x - spacing / 2f, y - spacing),
                        size = Size(barW + spacing, h + spacing),
                        cornerRadius = CornerRadius(barW, barW),
                    )
                }

                if (style == AppInterfaceStyle.AFTERHOURS) {
                    val segmentGap = 2.dp.toPx()
                    val segmentH = ((h - segmentGap * 3) / 4f).coerceAtLeast(1f)
                    repeat(4) { segment ->
                        val segmentY = baseline - (segment + 1) * segmentH - segment * segmentGap
                        drawRoundRect(
                            brush = barBrush,
                            topLeft = Offset(x, segmentY),
                            size = Size(barW, segmentH),
                            cornerRadius = CornerRadius(1.dp.toPx()),
                            alpha = opacity,
                        )
                    }
                } else {
                    drawRoundRect(
                        brush = barBrush,
                        topLeft = Offset(x, y),
                        size = Size(barW, h),
                        cornerRadius = barRadius,
                        alpha = opacity,
                    )
                }

                if (style == AppInterfaceStyle.ORIGINAL) {
                    val capLevel = if (i < capLevels.size) capLevels[i].coerceAtLeast(level) else level
                    val taperedPeakH = peakH * envelope
                    val targetPeakY = baseline - maxH * capLevel.coerceIn(0.08f, 1f) * envelope
                    val peakY = targetPeakY.coerceAtMost(y - 2.dp.toPx() * envelope).coerceAtLeast(0f)
                    drawRect(
                        color = Color.White.copy(alpha = 0.94f * opacity),
                        topLeft = Offset(x, peakY),
                        size = Size(barW, taperedPeakH),
                    )
                }
            }

            if (style == AppInterfaceStyle.CASSETTE) {
                var scanY = 0f
                while (scanY < size.height) {
                    drawLine(
                        color = Color.Black.copy(alpha = 0.16f),
                        start = Offset(0f, scanY),
                        end = Offset(size.width, scanY),
                        strokeWidth = 0.7.dp.toPx(),
                    )
                    scanY += 4.dp.toPx()
                }
            }

            if (style == AppInterfaceStyle.ORIGINAL || style == AppInterfaceStyle.AURORA) {
                val reflectionTop = baseline + 1.dp.toPx()
                val reflectionScale = ((size.height - reflectionTop) / maxH).coerceIn(0f, 0.30f)
                if (reflectionScale > 0f) {
                    for (i in 0 until numBars) {
                        val level = if (i < barLevels.size) barLevels[i] else AudioVisualizer.RESTING_LEVEL
                        val envelope = heightEnvelope[i]
                        val opacity = edgeOpacity[i]
                        val h = (maxH * level.coerceIn(0.08f, 1f)).coerceAtLeast(minOf(barW, maxH)) * envelope
                        val x = startX + i * (fullBarW + spacing) + (fullBarW - barW) / 2f
                        drawRoundRect(
                            brush = barBrush,
                            topLeft = Offset(x, reflectionTop),
                            size = Size(barW, h * reflectionScale),
                            cornerRadius = CornerRadius(minOf(1.dp.toPx(), barW * 0.2f)),
                            alpha = opacity * if (style == AppInterfaceStyle.AURORA) 0.20f else 0.38f,
                        )
                    }
                }
            }
        }
    }
}
