package io.github.audiz.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeHeroBackdropAnalyzerTest {

    @Test
    fun computeSampleRegionMapsCenterCropIntoTextBand() {
        assertNull(computeHeroTextSampleRegion(0, 600, 1.5f))
        assertNull(computeHeroTextSampleRegion(600, 0, 1.5f))

        // Квадратная обложка 600x600 в окне ~328x214 (aspect ≈ 1.53):
        // по вертикали видно около 65% центра, текстовая полоса внутри этой видимой области.
        val region = computeHeroTextSampleRegion(600, 600, 328f / 214f)
        assertNotNull(region)
        assertTrue(region.x0 in 20..50)
        assertTrue(region.x1 in 530..570)
        assertTrue(region.y0 > 200 && region.y1 < 480)
        assertTrue(region.width > 400 && region.height > 150)
    }

    @Test
    fun scoreLuminancesCatchesBrightPatches() {
        val uniformDark = FloatArray(100) { 0.06f }
        assertEquals(0.06f, scoreLuminances(uniformDark, 100), 1e-4f)

        val darkWithPatch = FloatArray(100) { i -> if (i >= 75) 0.85f else 0.05f }
        val score = scoreLuminances(darkWithPatch, 100)
        assertTrue(score > 0.50f, "Expected bright patch p80 to raise score, got $score")
    }

    @Test
    fun adaptiveProtectionVanishesOnMatchedThemeAndRampsOnContrastingCovers() {
        // Тёмная тема: тёмный фон -> 0, светлый -> 1.
        assertEquals(0f, computeAdaptiveProtection(0.08f, isDarkTheme = true), 1e-5f)
        assertEquals(1f, computeAdaptiveProtection(0.75f, isDarkTheme = true), 1e-5f)
        val midDark = computeAdaptiveProtection(0.35f, isDarkTheme = true)
        assertTrue(midDark in 0.2f..0.7f, "Expected smooth mid protection, got $midDark")

        // Светлая тема: белый фон -> 0, тёмный -> 1.
        assertEquals(0f, computeAdaptiveProtection(0.88f, isDarkTheme = false), 1e-5f)
        assertEquals(1f, computeAdaptiveProtection(0.10f, isDarkTheme = false), 1e-5f)
    }
}
