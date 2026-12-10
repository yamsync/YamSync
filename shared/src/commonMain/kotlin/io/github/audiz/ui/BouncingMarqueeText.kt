package io.github.audiz.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Плавная C²-трапециевидная функция сглаживания для бегущей строки:
 * - на первых [rampFraction] времени скорость мягко разгоняется по синусоиде от 0 до крейсерской;
 * - в середине строка движется с постоянной комфортной скоростью;
 * - на последних [rampFraction] времени скорость плавно затухает до 0 без резкой остановки.
 */
internal fun createMarqueeSmoothEasing(rampFraction: Float): Easing {
    val r = rampFraction.coerceIn(0.05f, 0.5f)
    val invOneMinusR = 1f / (1f - r)
    val piFloat = PI.toFloat()
    return Easing { fraction ->
        val t = fraction.coerceIn(0f, 1f)
        when {
            t < r -> {
                val u = t / r
                (r * 0.5f * invOneMinusR) * (u - sin(piFloat * u) / piFloat)
            }
            t > 1f - r -> {
                val w = (1f - t) / r
                1f - (r * 0.5f * invOneMinusR) * (w - sin(piFloat * w) / piFloat)
            }
            else -> {
                (t - r * 0.5f) * invOneMinusR
            }
        }
    }
}

enum class TrackTitleMarqueeMode(val key: String, val title: String) {
    BOUNCE("bounce", "Вперёд-назад"),
    LOOP("loop", "По кругу"),
    OFF("off", "Не двигать");

    companion object {
        fun fromKey(key: String?): TrackTitleMarqueeMode =
            entries.firstOrNull { it.key == key } ?: BOUNCE
    }
}

val LocalTrackTitleMarqueeMode = compositionLocalOf { TrackTitleMarqueeMode.BOUNCE }

/**
 * Бегущая строка для названия трека с настраиваемым режимом циркуляции:
 * - [TrackTitleMarqueeMode.BOUNCE]: движение вперёд и назад (по умолчанию).
 * - [TrackTitleMarqueeMode.LOOP]: бесшовное движение по кругу в одну сторону (влево).
 * - [TrackTitleMarqueeMode.OFF]: неподвижный текст с многоточием при обрезке.
 *
 * Поддерживает:
 * - Двойной клик: выделить весь текст и скопировать в буфер обмена.
 * - Одиночный клик: снять выделение.
 * - Защита от колебаний ширины часов (стабилизация maxScroll, чтобы бегущая строка не сбивалась).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BouncingMarqueeText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleSmall,
    color: Color = Color.Unspecified,
    pauseStartMs: Long = 1500L,
    pauseEndMs: Long = 1500L,
    msPerChar: Long = 650L,
    enableCopy: Boolean = true,
    mode: TrackTitleMarqueeMode = LocalTrackTitleMarqueeMode.current,
) {
    var contentWidthPx by remember(text) { mutableStateOf(0) }
    var containerWidthPx by remember { mutableStateOf(0) }
    val clipboardManager = LocalClipboardManager.current
    var isSelected by remember(text) { mutableStateOf(false) }
    val density = LocalDensity.current
    val loopGapPx = with(density) { 48.dp.roundToPx() }
    val edgeFadeWidthPx = with(density) { 14.dp.toPx() }

    // Стабилизируем maxScroll: небольшие колебания на 1-4 px из-за тикающих часов не должны перезапускать LaunchedEffect
    val rawMaxScroll = (contentWidthPx - containerWidthPx).coerceAtLeast(0)
    var stableMaxScroll by remember(text) { mutableStateOf(rawMaxScroll) }

    if (abs(rawMaxScroll - stableMaxScroll) > 4 || (stableMaxScroll == 0 && rawMaxScroll > 0) || (rawMaxScroll == 0 && stableMaxScroll > 0)) {
        stableMaxScroll = rawMaxScroll
    }

    val scrollOffset = remember(text) { Animatable(0f) }

    val approxCharWidthPx = if (text.isNotEmpty() && contentWidthPx > 0) {
        contentWidthPx.toFloat() / text.length.toFloat()
    } else 15f

    val loopCycleDistancePx = contentWidthPx + loopGapPx
    val currentApproxCharWidthPx by rememberUpdatedState(approxCharWidthPx)
    val currentLoopCycleDistancePx by rememberUpdatedState(loopCycleDistancePx)

    LaunchedEffect(mode, stableMaxScroll, text) {
        scrollOffset.snapTo(0f)
        if (stableMaxScroll <= 0 || mode == TrackTitleMarqueeMode.OFF) {
            return@LaunchedEffect
        }

        when (mode) {
            TrackTitleMarqueeMode.BOUNCE -> {
                while (isActive) {
                    delay(pauseStartMs)
                    val charWidth = currentApproxCharWidthPx.coerceAtLeast(1f)
                    val hiddenChars = (stableMaxScroll / charWidth).coerceAtLeast(1f)
                    val baseDuration = (hiddenChars * msPerChar).toInt().coerceAtLeast(3500)
                    val rampFraction = (900f / baseDuration).coerceIn(0.12f, 0.30f)
                    // Компенсируем время разгона и торможения, чтобы крейсерская скорость в середине осталась прежней
                    val duration = (baseDuration / (1f - rampFraction)).toInt()
                    val easing = createMarqueeSmoothEasing(rampFraction)

                    scrollOffset.animateTo(
                        targetValue = stableMaxScroll.toFloat(),
                        animationSpec = tween(durationMillis = duration, easing = easing)
                    )
                    delay(pauseEndMs)
                    scrollOffset.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = duration, easing = easing)
                    )
                }
            }
            TrackTitleMarqueeMode.LOOP -> {
                while (isActive) {
                    val cycleDist = currentLoopCycleDistancePx
                    if (cycleDist <= 0) return@LaunchedEffect
                    scrollOffset.snapTo(0f)
                    delay(pauseStartMs)
                    val charWidth = currentApproxCharWidthPx.coerceAtLeast(1f)
                    val totalChars = (cycleDist / charWidth).coerceAtLeast(1f)
                    val baseDuration = (totalChars * msPerChar).toInt().coerceAtLeast(3500)
                    val rampFraction = (900f / baseDuration).coerceIn(0.10f, 0.25f)
                    val duration = (baseDuration / (1f - rampFraction)).toInt()
                    val easing = createMarqueeSmoothEasing(rampFraction)

                    scrollOffset.animateTo(
                        targetValue = cycleDist.toFloat(),
                        animationSpec = tween(durationMillis = duration, easing = easing)
                    )
                }
            }
            TrackTitleMarqueeMode.OFF -> Unit
        }
    }

    val isMarqueeActive = mode != TrackTitleMarqueeMode.OFF && stableMaxScroll > 0
    val fadeModifier = if (isMarqueeActive && edgeFadeWidthPx > 0f) {
        Modifier
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                val fadeW = edgeFadeWidthPx.coerceAtMost(size.width * 0.25f)
                if (fadeW > 1f) {
                    val offsetVal = scrollOffset.value
                    val leftStrength = (offsetVal / fadeW).coerceIn(0f, 1f)
                    if (leftStrength > 0.01f) {
                        drawRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(Color.Black.copy(alpha = 1f - leftStrength), Color.Black),
                                startX = 0f,
                                endX = fadeW
                            ),
                            topLeft = Offset.Zero,
                            size = Size(fadeW, size.height),
                            blendMode = BlendMode.DstIn
                        )
                    }
                    val rightStrength = when (mode) {
                        TrackTitleMarqueeMode.BOUNCE -> ((stableMaxScroll - offsetVal) / fadeW).coerceIn(0f, 1f)
                        TrackTitleMarqueeMode.LOOP -> 1f
                        TrackTitleMarqueeMode.OFF -> 0f
                    }
                    if (rightStrength > 0.01f) {
                        drawRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(Color.Black, Color.Black.copy(alpha = 1f - rightStrength)),
                                startX = size.width - fadeW,
                                endX = size.width
                            ),
                            topLeft = Offset(size.width - fadeW, 0f),
                            size = Size(fadeW, size.height),
                            blendMode = BlendMode.DstIn
                        )
                    }
                }
            }
    } else {
        Modifier
    }

    val boxModifier = if (enableCopy) {
        modifier
            .clipToBounds()
            .then(fadeModifier)
            .onSizeChanged { containerWidthPx = it.width }
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    if (isSelected) {
                        isSelected = false
                    }
                },
                onDoubleClick = {
                    isSelected = true
                    clipboardManager.setText(AnnotatedString(text))
                }
            )
    } else {
        modifier
            .clipToBounds()
            .then(fadeModifier)
            .onSizeChanged { containerWidthPx = it.width }
    }

    Box(modifier = boxModifier) {
        if (mode == TrackTitleMarqueeMode.OFF) {
            if (enableCopy && isSelected) {
                SelectionContainer {
                    Text(
                        text = text,
                        style = style,
                        color = color,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Text(
                    text = text,
                    style = style,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (enableCopy && isSelected) {
            SelectionContainer {
                Text(
                    text = text,
                    style = style,
                    color = color,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .wrapContentWidth(align = Alignment.Start, unbounded = true)
                        .graphicsLayer { translationX = -scrollOffset.value }
                )
            }
        } else {
            Text(
                text = text,
                style = style,
                color = color,
                maxLines = 1,
                softWrap = false,
                onTextLayout = { textLayoutResult ->
                    contentWidthPx = textLayoutResult.size.width
                },
                modifier = Modifier
                    .wrapContentWidth(align = Alignment.Start, unbounded = true)
                    .graphicsLayer { translationX = -scrollOffset.value }
            )
            if (mode == TrackTitleMarqueeMode.LOOP && stableMaxScroll > 0 && loopCycleDistancePx > 0) {
                Text(
                    text = text,
                    style = style,
                    color = color,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .wrapContentWidth(align = Alignment.Start, unbounded = true)
                        .graphicsLayer { translationX = loopCycleDistancePx - scrollOffset.value }
                )
            }
        }
    }
}
