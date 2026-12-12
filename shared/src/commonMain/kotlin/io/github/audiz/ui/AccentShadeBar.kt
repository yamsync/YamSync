package io.github.audiz.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/** Доля диапазона (-1..1), проходимая при протягивании на всю ширину полосы. */
private const val TUNING_DRAG_SENSITIVITY = 0.65f

/** Шаг квантования, чтобы не перестраивать тему на каждый субпиксель. */
private const val TUNING_STEP = 0.005f

/** Фиксация при прохождении через ноль во время активного перетаскивания. */
private const val CROSSING_ZERO_DETENT = 0.03f

internal fun quantizeTuning(value: Float): Float {
    val q = (value / TUNING_STEP).roundToInt() * TUNING_STEP
    return if (q == 0f) 0f else q
}

/**
 * Накопитель относительного горизонтального сдвига в диапазоне [-1, 1] с мягкой фиксацией на 0 при пересечении.
 */
internal class AccentTuningDragState {
    private var exact = 0f
    private var pausedAtZero = false
    private var detentAccum = 0f

    fun start(initial: Float) {
        exact = if (initial.isFinite()) initial.coerceIn(-1f, 1f) else 0f
        pausedAtZero = false
        detentAccum = 0f
    }

    /** Применяет сдвиг [dx] (px) по полосе шириной [widthPx] и возвращает `(квантованное значение, фиксация в 0)`. */
    fun dragBy(dx: Float, widthPx: Float): Pair<Float, Boolean> {
        if (dx == 0f) return quantizeTuning(exact) to false
        val safeWidth = widthPx.coerceAtLeast(1f)
        val delta = dx / safeWidth * TUNING_DRAG_SENSITIVITY
        var hitZero = false
        if (pausedAtZero) {
            detentAccum += delta
            if (abs(detentAccum) <= CROSSING_ZERO_DETENT) return 0f to false
            exact = (detentAccum - sign(detentAccum) * CROSSING_ZERO_DETENT).coerceIn(-1f, 1f)
            pausedAtZero = false
            detentAccum = 0f
        } else {
            val next = exact + delta
            if (exact != 0f && sign(next) != sign(exact)) {
                // Пересекли исходный цвет — мягко фиксируемся в нуле.
                exact = 0f
                pausedAtZero = true
                detentAccum = 0f
                hitZero = true
            } else {
                exact = next.coerceIn(-1f, 1f)
            }
        }
        return quantizeTuning(exact) to hitZero
    }
}

/**
 * Полосы тонкой подстройки акцента: оттенка (сдвиг к соседним цветам) и яркости (темнее / светлее).
 */
@Composable
internal fun AccentAppearanceTuningBars(
    accent: AppAccentColor,
    isDarkScheme: Boolean,
    tone: Float,
    shade: Float,
    onToneChange: (tone: Float, persist: Boolean) -> Unit,
    onShadeChange: (shade: Float, persist: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val stops = 16
    val toneGradient = remember(accent, isDarkScheme, shade) {
        List(stops + 1) { i ->
            accent.primaryColorWith(isDark = isDarkScheme, tone = -1f + 2f * i / stops, shade = shade)
        }
    }
    val shadeGradient = remember(accent, isDarkScheme, tone) {
        List(stops + 1) { i ->
            accent.primaryColorWith(isDark = isDarkScheme, tone = tone, shade = -1f + 2f * i / stops)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        AccentTuningBar(
            value = tone,
            titleForValue = { accent.toneLabel(it) },
            gradient = toneGradient,
            thumbColorForValue = { accent.primaryColorWith(isDark = isDarkScheme, tone = it, shade = shade) },
            onValueChange = onToneChange,
        )
        Spacer(modifier = Modifier.height(4.dp))
        AccentTuningBar(
            value = shade,
            titleForValue = { current ->
                val percent = (current * 100f).roundToInt()
                when {
                    percent < 0 -> "Темнее · $percent%"
                    percent > 0 -> "Светлее · +$percent%"
                    else -> "Яркость · исходная"
                }
            },
            gradient = shadeGradient,
            thumbColorForValue = { accent.primaryColorWith(isDark = isDarkScheme, tone = tone, shade = it) },
            onValueChange = onShadeChange,
        )
        Text(
            text = "Тяните влево или вправо для плавной подстройки. Двойное нажатие — сброс",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

/**
 * Полноширинная полоса плавной относительной подстройки параметра в диапазоне [-1, 1] с центром в 0.
 *
 * Отсчёт ведётся от сдвига указателя, чтобы можно было точно подбирать цвет пальцем без случайных скачков
 * при касании. Начало сдвига с нуля происходит сразу, а при пересечении нуля в движении ползунок мягко
 * фиксируется в центре. Двойное нажатие или кнопка «Сбросить» возвращают исходное значение.
 */
@Composable
private fun AccentTuningBar(
    value: Float,
    titleForValue: (Float) -> String,
    gradient: List<Color>,
    thumbColorForValue: (Float) -> Color,
    onValueChange: (value: Float, persist: Boolean) -> Unit,
) {
    var currentValue by remember { mutableFloatStateOf(value) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(value) { if (!dragging) currentValue = value }

    val latestOnChange by rememberUpdatedState(onValueChange)
    val haptic = LocalHapticFeedback.current
    val colors = MaterialTheme.colorScheme

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 30.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = titleForValue(currentValue),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (currentValue != 0f) {
                Text(
                    text = "Сбросить",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.primary,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(role = Role.Button) {
                            currentValue = 0f
                            latestOnChange(0f, true)
                        }
                        .pointerHoverIcon(PointerIcon.Hand)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .pointerHoverIcon(PointerIcon.Hand)
                .pointerInput(Unit) {
                    val dragState = AccentTuningDragState()

                    fun finishDrag() {
                        if (!dragging) return
                        dragging = false
                        latestOnChange(currentValue, true)
                    }

                    try {
                        detectHorizontalDragGestures(
                            onDragStart = {
                                dragging = true
                                dragState.start(currentValue)
                            },
                            onDragEnd = ::finishDrag,
                            onDragCancel = ::finishDrag,
                            onHorizontalDrag = { _, dragAmount ->
                                val (quantized, hitZero) = dragState.dragBy(dragAmount, size.width.toFloat())
                                if (hitZero) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                if (quantized != currentValue) {
                                    currentValue = quantized
                                    latestOnChange(quantized, false)
                                }
                            },
                        )
                    } finally {
                        finishDrag()
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onDoubleTap = {
                            currentValue = 0f
                            latestOnChange(0f, true)
                        }
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            val trackColor = colors.outlineVariant
            val thumbColor = thumbColorForValue(currentValue)
            val ringColor = colors.surface
            val outlineColor = colors.onSurface.copy(alpha = 0.5f)
            Canvas(modifier = Modifier.fillMaxWidth().height(34.dp)) {
                val thumbRadius = 9.5.dp.toPx()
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
                val midX = (left + right) / 2f
                drawLine(
                    color = outlineColor,
                    start = Offset(midX, barTop - 4.dp.toPx()),
                    end = Offset(midX, barTop + barHeight + 4.dp.toPx()),
                    strokeWidth = 2.dp.toPx(),
                )
                val thumbX = midX + currentValue.coerceIn(-1f, 1f) * (right - left) / 2f
                drawCircle(color = outlineColor, radius = thumbRadius + 1.dp.toPx(), center = Offset(thumbX, centerY))
                drawCircle(color = ringColor, radius = thumbRadius, center = Offset(thumbX, centerY))
                drawCircle(color = thumbColor, radius = thumbRadius - 3.dp.toPx(), center = Offset(thumbX, centerY))
            }
        }
    }
}
