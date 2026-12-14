package io.github.audiz.wave

import io.github.audiz.external.isSoundCloudTrackId
import io.github.audiz.external.isYouTubeTrackId

enum class WaveEngineSource(
    val badgeLabel: String,
    val headerPrefix: String,
) {
    YANDEX(badgeLabel = "Яндекс", headerPrefix = "МОЯ ВОЛНА"),
    OUR_YOUTUBE(badgeLabel = "YouTube", headerPrefix = "НАША ВОЛНА"),
    OUR_OFFLINE(badgeLabel = "Диск", headerPrefix = "ОФЛАЙН-ВОЛНА"),
}

fun resolveWaveEngineSource(seeds: List<String>): WaveEngineSource {
    if (!OurWaveSeeds.isOurWaveSeeds(seeds)) return WaveEngineSource.YANDEX
    return when (OurWaveSeeds.modeForSeeds(seeds)) {
        OurWaveMode.OFFLINE -> WaveEngineSource.OUR_OFFLINE
        OurWaveMode.PERSONAL, OurWaveMode.DISCOVER, OurWaveMode.TRACK -> WaveEngineSource.OUR_YOUTUBE
    }
}

fun resolveTrackSourceShortLabel(trackId: String?, isLocalTrack: Boolean): String? {
    val trimmed = trackId?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return when {
        isLocalTrack || trimmed.startsWith("local:") -> "Диск"
        isYouTubeTrackId(trimmed) -> "YT"
        isSoundCloudTrackId(trimmed) -> "SC"
        trimmed.startsWith("liked:") -> null
        else -> "ЯМ"
    }
}
