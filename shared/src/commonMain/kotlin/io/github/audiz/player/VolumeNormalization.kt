package io.github.audiz.player

import io.github.audiz.models.TrackR128Info
import kotlin.math.pow

object VolumeNormalization {
    // Единый целевой уровень (стандарт YouTube / Spotify) в режиме attenuate-only:
    // громкие треки приглушаются к -14 LUFS, тихие не усиливаются выше 1.0x во избежание клиппинга.
    const val TARGET_LUFS = -14.0
    const val MIN_GAIN = 0.2f
    const val MAX_GAIN = 1.0f

    fun gainFromYouTubeLoudnessDb(loudnessDb: Double?): Float {
        if (loudnessDb == null || !loudnessDb.isFinite() || loudnessDb <= 0.0) {
            return MAX_GAIN
        }
        return 10.0.pow(-loudnessDb / 20.0).toFloat().coerceIn(MIN_GAIN, MAX_GAIN)
    }

    fun gainFromR128(r128: TrackR128Info?): Float {
        if (r128 == null || !r128.integratedLoudness.isFinite()) {
            return MAX_GAIN
        }
        val deltaDb = r128.integratedLoudness - TARGET_LUFS
        if (deltaDb <= 0.0) {
            return MAX_GAIN
        }
        return 10.0.pow(-deltaDb / 20.0).toFloat().coerceIn(MIN_GAIN, MAX_GAIN)
    }

    fun resolveTrackGain(
        enabled: Boolean,
        loudnessDb: Double?,
        r128: TrackR128Info?,
    ): Float {
        if (!enabled) return MAX_GAIN
        if (loudnessDb != null && loudnessDb.isFinite()) {
            return gainFromYouTubeLoudnessDb(loudnessDb)
        }
        return gainFromR128(r128)
    }
}
