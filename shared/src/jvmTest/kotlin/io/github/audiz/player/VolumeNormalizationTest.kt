package io.github.audiz.player

import io.github.audiz.models.TrackR128Info
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VolumeNormalizationTest {

    @Test
    fun youTubeAttenuatesLoudTracksAndNeverBoostsQuietOnes() {
        assertEquals(1.0f, VolumeNormalization.gainFromYouTubeLoudnessDb(null))
        assertEquals(1.0f, VolumeNormalization.gainFromYouTubeLoudnessDb(Double.NaN))
        assertEquals(1.0f, VolumeNormalization.gainFromYouTubeLoudnessDb(0.0))
        assertEquals(1.0f, VolumeNormalization.gainFromYouTubeLoudnessDb(-4.5))

        val gain6Db = VolumeNormalization.gainFromYouTubeLoudnessDb(6.0206)
        assertTrue(abs(gain6Db - 0.5f) < 0.01f, "Expected ~0.5 for +6 dB, got $gain6Db")

        assertEquals(
            VolumeNormalization.MIN_GAIN,
            VolumeNormalization.gainFromYouTubeLoudnessDb(30.0),
        )
    }

    @Test
    fun r128AttenuatesTracksLouderThanTargetLufs() {
        assertEquals(1.0f, VolumeNormalization.gainFromR128(null))
        assertEquals(1.0f, VolumeNormalization.gainFromR128(TrackR128Info(-14.0, -1.0)))
        assertEquals(1.0f, VolumeNormalization.gainFromR128(TrackR128Info(-18.5, -1.0)))

        val gainMinus8 = VolumeNormalization.gainFromR128(TrackR128Info(-8.0, 0.0))
        assertTrue(abs(gainMinus8 - 0.5f) < 0.01f, "Expected ~0.5 for -8 LUFS, got $gainMinus8")
    }

    @Test
    fun resolveTrackGainRespectsToggleAndPrefersLoudnessDb() {
        val loudR128 = TrackR128Info(-8.0, 0.0)
        assertEquals(
            1.0f,
            VolumeNormalization.resolveTrackGain(enabled = false, loudnessDb = 6.0, r128 = loudR128),
        )

        val fromYouTube = VolumeNormalization.resolveTrackGain(enabled = true, loudnessDb = 0.0, r128 = loudR128)
        assertEquals(1.0f, fromYouTube)

        val fromR128 = VolumeNormalization.resolveTrackGain(enabled = true, loudnessDb = null, r128 = loudR128)
        assertTrue(abs(fromR128 - 0.5f) < 0.01f)
    }
}
