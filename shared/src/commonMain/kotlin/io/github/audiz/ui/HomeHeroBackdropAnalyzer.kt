package io.github.audiz.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.luminance
import io.github.audiz.DispatcherIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal data class PixelRegion(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
    val width: Int get() = (x1 - x0).coerceAtLeast(1)
    val height: Int get() = (y1 - y0).coerceAtLeast(1)
}

/**
 * Вычисляет область [bitmap], реально попадающую под текстовую полосу главной (с учётом `ContentScale.Crop`).
 */
internal fun computeHeroTextSampleRegion(
    bitmapWidth: Int,
    bitmapHeight: Int,
    containerAspect: Float,
): PixelRegion? {
    if (bitmapWidth <= 0 || bitmapHeight <= 0) return null
    val safeAspect = if (containerAspect.isFinite() && containerAspect > 0.05f) containerAspect else 1.53f
    val bmpAspect = bitmapWidth.toFloat() / bitmapHeight.toFloat()

    val visW: Float
    val visH: Float
    if (safeAspect > bmpAspect) {
        visW = 1f
        visH = (bmpAspect / safeAspect).coerceIn(0.05f, 1f)
    } else {
        visW = (safeAspect / bmpAspect).coerceIn(0.05f, 1f)
        visH = 1f
    }
    val visLeft = (1f - visW) / 2f
    val visTop = (1f - visH) / 2f

    val x0 = ((visLeft + 0.05f * visW) * bitmapWidth).toInt().coerceIn(0, bitmapWidth - 1)
    val x1 = ((visLeft + 0.92f * visW) * bitmapWidth).toInt().coerceIn(x0 + 1, bitmapWidth)
    val y0 = ((visTop + 0.34f * visH) * bitmapHeight).toInt().coerceIn(0, bitmapHeight - 1)
    val y1 = ((visTop + 0.86f * visH) * bitmapHeight).toInt().coerceIn(y0 + 1, bitmapHeight)
    return PixelRegion(x0, y0, x1, y1)
}

/**
 * Комбинирует среднюю яркость и 80-й перцентиль, чтобы отлавливать локальные светлые пятна на пёстрых обложках.
 */
internal fun scoreLuminances(samples: FloatArray, count: Int): Float {
    if (count <= 0) return 0f
    val slice = samples.copyOf(count)
    slice.sort()
    var sum = 0f
    for (v in slice) sum += v
    val mean = sum / count
    val p80Index = ((count - 1) * 0.80f).roundToInt().coerceIn(0, count - 1)
    return (0.45f * mean + 0.55f * slice[p80Index]).coerceIn(0f, 1f)
}

private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * Преобразует яркость обложки в коэффициент защиты текста (`0..1`):
 * в тёмной теме усиливается на светлых обложках и исчезает на тёмных; в светлой — наоборот.
 */
internal fun computeAdaptiveProtection(rawLightness: Float, isDarkTheme: Boolean): Float {
    val safe = if (rawLightness.isFinite()) rawLightness.coerceIn(0f, 1f) else 0f
    return if (isDarkTheme) {
        smoothstep(0.14f, 0.58f, safe)
    } else {
        smoothstep(0.25f, 0.75f, 1f - safe)
    }
}

internal fun measureHeroTextZoneLightness(bitmap: ImageBitmap, containerAspect: Float): Float {
    val region = computeHeroTextSampleRegion(bitmap.width, bitmap.height, containerAspect) ?: return 0f
    val rw = region.width
    val rh = region.height
    return try {
        val buffer = IntArray(rw * rh)
        bitmap.readPixels(buffer, startX = region.x0, startY = region.y0, width = rw, height = rh)
        val cols = 16
        val rows = 10
        val samples = FloatArray(cols * rows)
        var count = 0
        for (gy in 0 until rows) {
            val y = ((gy + 0.5f) / rows * rh).toInt().coerceIn(0, rh - 1)
            val rowOffset = y * rw
            for (gx in 0 until cols) {
                val x = ((gx + 0.5f) / cols * rw).toInt().coerceIn(0, rw - 1)
                val color = Color(buffer[rowOffset + x])
                if (color.alpha > 0.05f) {
                    samples[count++] = color.luminance()
                }
            }
        }
        scoreLuminances(samples, count)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        0f
    }
}

/**
 * Измеряет яркость зоны под текстом обложки вне UI-потока и возвращает плавно анимированный коэффициент [0..1].
 */
@Composable
internal fun rememberHeroBackdropProtection(
    bitmap: ImageBitmap?,
    containerAspect: Float,
    isDarkTheme: Boolean,
): Float {
    val aspectBucket = (if (containerAspect.isFinite()) containerAspect else 1.53f)
        .coerceIn(0.5f, 6f)
        .let { (it * 10f).roundToInt() }

    val rawLightness by produceState(initialValue = 0f, key1 = bitmap, key2 = aspectBucket) {
        value = if (bitmap == null) {
            0f
        } else {
            withContext(DispatcherIO) {
                measureHeroTextZoneLightness(bitmap, aspectBucket / 10f)
            }
        }
    }

    val target = if (bitmap == null) 0f else computeAdaptiveProtection(rawLightness, isDarkTheme)
    val animated by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
        label = "HeroBackdropProtection",
    )
    return if (bitmap == null) 0f else animated
}
