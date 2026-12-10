package io.github.audiz.ui

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BouncingMarqueeEasingTest {

    @Test
    fun smoothEasingIsMonotonicSymmetricAndDeceleratesAtEdges() {
        val easing = createMarqueeSmoothEasing(0.2f)
        assertEquals(0f, easing.transform(0f), 1e-5f)
        assertEquals(1f, easing.transform(1f), 1e-5f)
        assertEquals(0.5f, easing.transform(0.5f), 1e-5f)

        var prev = 0f
        for (i in 1..100) {
            val t = i / 100f
            val v = easing.transform(t)
            assertTrue(v >= prev, "Easing must be monotonically non-decreasing at t=$t")
            assertEquals(1f, v + easing.transform(1f - t), 1e-4f)
            prev = v
        }

        // Скорость в самом начале и в самом конце заметно меньше крейсерской скорости в середине
        val startStep = easing.transform(0.02f) - easing.transform(0f)
        val endStep = easing.transform(1f) - easing.transform(0.98f)
        val midStep = easing.transform(0.52f) - easing.transform(0.50f)
        assertTrue(startStep < midStep * 0.2f, "Expected gentle start ramp")
        assertTrue(endStep < midStep * 0.2f, "Expected gentle end deceleration")

        // В середине крейсерская скорость равномерна
        val midStep2 = easing.transform(0.62f) - easing.transform(0.60f)
        assertTrue(abs(midStep - midStep2) < 1e-4f, "Expected constant cruise speed in the middle")
    }
}
