package io.github.audiz.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccentTuningTest {

    @Test
    fun dragStartsImmediatelyFromZeroAndCrossesZeroWithDetent() {
        val state = AccentTuningDragState()
        state.start(0f)

        // С нуля сдвиг начинается сразу без мёртвой зоны.
        val (first, hitZero1) = state.dragBy(15f, widthPx = 300f)
        assertFalse(hitZero1)
        assertTrue(first > 0f, "Expected immediate positive shift from zero, got $first")

        // Возврат через ноль останавливается в нуле с сигналом фиксации.
        val (crossed, hitZero2) = state.dragBy(-30f, widthPx = 300f)
        assertTrue(hitZero2)
        assertEquals(0f, crossed)

        // Небольшое продолжение движения удерживает ноль.
        val (held, _) = state.dragBy(-5f, widthPx = 300f)
        assertEquals(0f, held)

        // Дальнейший сдвиг выводит из нуля в отрицательную сторону.
        val (beyond, _) = state.dragBy(-30f, widthPx = 300f)
        assertTrue(beyond < 0f, "Expected negative shift past zero detent, got $beyond")
    }

    @Test
    fun dragClampsToBounds() {
        val state = AccentTuningDragState()
        state.start(0f)
        val (maxPos, _) = state.dragBy(2000f, widthPx = 300f)
        assertEquals(1f, maxPos)

        state.start(0f)
        val (maxNeg, _) = state.dragBy(-2000f, widthPx = 300f)
        assertEquals(-1f, maxNeg)
    }

    @Test
    fun emeraldToneShiftsBetweenTealAndLimeAndPreservesZero() {
        val baseDark = buildAppColorScheme(isDark = true, accent = AppAccentColor.EMERALD)
        val zeroDark = buildAppColorScheme(isDark = true, accent = AppAccentColor.EMERALD, shade = 0f, tone = 0f)
        assertEquals(baseDark.primary, zeroDark.primary)
        assertEquals(baseDark.primaryContainer, zeroDark.primaryContainer)

        val towardTeal = buildAppColorScheme(isDark = true, accent = AppAccentColor.EMERALD, tone = -0.5f)
        val towardLime = buildAppColorScheme(isDark = true, accent = AppAccentColor.EMERALD, tone = 0.5f)

        // При движении к бирюзовому усиливается синий канал, к лайму — красный.
        assertTrue(towardTeal.primary.blue > baseDark.primary.blue)
        assertTrue(towardLime.primary.red > baseDark.primary.red)
        assertEquals("Ближе к бирюзовому · 50%", AppAccentColor.EMERALD.toneLabel(-0.5f))
        assertEquals("Ближе к лайму · 50%", AppAccentColor.EMERALD.toneLabel(0.5f))
        assertEquals("Оттенок · исходный", AppAccentColor.EMERALD.toneLabel(0f))
    }

    @Test
    fun allAccentsAndExtremesProduceValidSchemes() {
        val values = listOf(-1f, -0.5f, 0f, 0.5f, 1f)
        for (accent in AppAccentColor.entries) {
            for (isDark in listOf(false, true)) {
                for (tone in values) {
                    for (shade in values) {
                        val scheme = buildAppColorScheme(isDark, accent, shade = shade, tone = tone)
                        assertTrue(scheme.primary.red in 0f..1f)
                        assertTrue(scheme.primary.green in 0f..1f)
                        assertTrue(scheme.primary.blue in 0f..1f)
                        val preview = accent.previewColorWith(tone = tone, shade = shade)
                        assertTrue(preview.alpha == 1f)
                    }
                }
            }
        }
    }
}
