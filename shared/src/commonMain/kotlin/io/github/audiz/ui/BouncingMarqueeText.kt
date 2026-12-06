package io.github.audiz.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.roundToInt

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
    val loopGapPx = with(LocalDensity.current) { 48.dp.roundToPx() }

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

    LaunchedEffect(mode, stableMaxScroll, text, approxCharWidthPx, loopCycleDistancePx) {
        scrollOffset.snapTo(0f)
        if (stableMaxScroll <= 0 || mode == TrackTitleMarqueeMode.OFF) {
            return@LaunchedEffect
        }

        when (mode) {
            TrackTitleMarqueeMode.BOUNCE -> {
                while (isActive) {
                    delay(pauseStartMs)
                    val hiddenChars = (stableMaxScroll / approxCharWidthPx).coerceAtLeast(1f)
                    val duration = (hiddenChars * msPerChar).toInt().coerceAtLeast(3500)

                    scrollOffset.animateTo(
                        targetValue = stableMaxScroll.toFloat(),
                        animationSpec = tween(durationMillis = duration, easing = LinearEasing)
                    )
                    delay(pauseEndMs)
                    scrollOffset.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = duration, easing = LinearEasing)
                    )
                }
            }
            TrackTitleMarqueeMode.LOOP -> {
                if (loopCycleDistancePx <= 0) return@LaunchedEffect
                while (isActive) {
                    scrollOffset.snapTo(0f)
                    delay(pauseStartMs)
                    val totalChars = (loopCycleDistancePx / approxCharWidthPx).coerceAtLeast(1f)
                    val duration = (totalChars * msPerChar).toInt().coerceAtLeast(3500)

                    scrollOffset.animateTo(
                        targetValue = loopCycleDistancePx.toFloat(),
                        animationSpec = tween(durationMillis = duration, easing = LinearEasing)
                    )
                }
            }
            TrackTitleMarqueeMode.OFF -> Unit
        }
    }

    val boxModifier = if (enableCopy) {
        modifier
            .clipToBounds()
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
                        .offset { IntOffset(-scrollOffset.value.roundToInt(), 0) }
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
                    .offset { IntOffset(-scrollOffset.value.roundToInt(), 0) }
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
                        .offset { IntOffset((loopCycleDistancePx - scrollOffset.value).roundToInt(), 0) }
                )
            }
        }
    }
}
