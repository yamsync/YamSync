package io.github.audiz.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** Какую долю диапазона (-1..1, всего 2) проходит значение при протягивании на всю ширину полосы. */
private const val SHADE_DRAG_SENSITIVITY = 0.6f

/** Шаг квантования значения — чтобы не перестраивать тему на каждый пиксель. */
private const val SHADE_STEP = 0.005f

/** «Залипание» на нулевой позиции: сколько нужно протянуть, чтобы сойти с исходного цвета. */
private const val SHADE_ZERO_DETENT = 0.05f

private fun quantizeShade(value: Float): Float = (value / SHADE_STEP).roundToInt() * SHADE_STEP

/**
 * Полоса тонкой подстройки акцента: слева — темнее, справа — светлее, в центре — исходный цвет.
 * Значение меняется относительным смещением с пониженной чувствительностью, поэтому даже пальцем
 * его можно сдвигать очень плавно. На нуле есть мягкая фиксация, двойное нажатие возвращает исходный цвет.
 */
@Composable
internal fun AccentShadeBar(
    baseColor: Color,
    shade: Float,
    onShadeChange: (shade: Float, persist: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var value by remember { mutableFloatStateOf(shade) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(shade) { if (!dragging) value = shade }

    val latestOnChange by rememberUpdatedState(onShadeChange)
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme

    val gradient = remember(baseColor) {
        val stops = 12
        List(stops + 1) { i -> baseColor.withAccentShade(-1f + 2f * i / stops) }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val percent = (value * 100f).roundToInt()
            Text(
                text = when {
                    percent < 0 -> "Темнее · $percent%"
                    percent > 0 -> "Светлее · +$percent%"
                    else -> "Исходный оттенок"
                },
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (value != 0f) {
                TextButton(
                    onClick = {
                        value = 0f
                        latestOnChange(0f, true)
                    },
                    modifier = Modifier.height(32.dp).pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Сбросить", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .pointerHoverIcon(PointerIcon.Hand)
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            value = 0f
                            latestOnChange(0f, true)
                        }
                    )
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ ->
                            change.consume()
                        } ?: return@awaitEachGesture
                        dragging = true
                        // Точное (неквантованное) значение и накопитель для фиксации на нуле.
                        var exact = value
                        var detent = 0f
                        val widthPx = size.width.toFloat().coerceAtLeast(1f)

                        fun applyDelta(dx: Float) {
                            val delta = dx / widthPx * SHADE_DRAG_SENSITIVITY
                            if (exact == 0f) {
                                detent += delta
                                if (abs(detent) <= SHADE_ZERO_DETENT) return
                                exact = (detent - sign(detent) * SHADE_ZERO_DETENT).coerceIn(-1f, 1f)
                                detent = 0f
                            } else {
                                val next = exact + delta
                                if (sign(next) != sign(exact)) {
                                    // Пересекли исходный цвет — останавливаемся на нём.
                                    exact = 0f
                                    detent = 0f
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                } else {
                                    exact = next.coerceIn(-1f, 1f)
                                }
                            }
                            val quantized = quantizeShade(exact)
                            if (quantized != value) {
                                value = quantized
                                latestOnChange(quantized, false)
                            }
                        }

                        try {
                            applyDelta(drag.positionChange().x)
                            horizontalDrag(drag.id) { change ->
                                change.consume()
                                applyDelta(change.positionChange().x)
                            }
                        } finally {
                            dragging = false
                            latestOnChange(value, true)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val trackColor = colors.outlineVariant
            val thumbColor = baseColor.withAccentShade(value)
            val ringColor = colors.surface
            val outlineColor = colors.onSurface.copy(alpha = 0.5f)
            Canvas(modifier = Modifier.fillMaxWidth().height(36.dp)) {
                val thumbRadius = 10.dp.toPx()
                val barHeight = 12.dp.toPx()
                val left = thumbRadius
                val right = size.width - thumbRadius
                val barTop = (size.height - barHeight) / 2f
                val centerY = size.height / 2f
                drawRoundRect(
                    brush = Brush.horizontalGradient(gradient, startX = left, endX = right),
                    topLeft = Offset(left, barTop),
                    size = Size(right - left, barHeight),
                    cornerRadius = CornerRadius(barHeight / 2f),
                )
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(left, barTop),
                    size = Size(right - left, barHeight),
                    cornerRadius = CornerRadius(barHeight / 2f),
                    style = Stroke(width = 1.dp.toPx()),
                )
                // Метка исходного цвета.
                val midX = (left + right) / 2f
                drawLine(
                    color = outlineColor,
                    start = Offset(midX, barTop - 4.dp.toPx()),
                    end = Offset(midX, barTop + barHeight + 4.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                )
                val thumbX = midX + value.coerceIn(-1f, 1f) * (right - left) / 2f
                drawCircle(color = outlineColor, radius = thumbRadius + 1.dp.toPx(), center = Offset(thumbX, centerY))
                drawCircle(color = ringColor, radius = thumbRadius, center = Offset(thumbX, centerY))
                drawCircle(color = thumbColor, radius = thumbRadius - 3.dp.toPx(), center = Offset(thumbX, centerY))
            }
        }
        Text(
            text = "Тяните влево — темнее, вправо — светлее. Двойное нажатие — исходный цвет",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}
