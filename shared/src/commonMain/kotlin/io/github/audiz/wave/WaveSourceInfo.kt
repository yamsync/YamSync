package io.github.audiz.wave

import io.github.audiz.external.isSoundCloudTrackId
import io.github.audiz.external.isYouTubeTrackId
import io.github.audiz.likes.UNAVAILABLE_LIKED_PREFIX
import io.github.audiz.likes.UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX
import io.github.audiz.likes.UNAVAILABLE_LIKED_YOUTUBE_PREFIX

enum class WaveEngineSource(
    val badgeLabel: String,
    val compactBadgeLabel: String,
    val headerPrefix: String,
) {
    YANDEX(badgeLabel = "Яндекс", compactBadgeLabel = "ЯМ", headerPrefix = "МОЯ ВОЛНА"),
    OUR_SERVER(badgeLabel = "Сервер", compactBadgeLabel = "ИИ+", headerPrefix = "НАША ВОЛНА"),
    OUR_MICROAI(badgeLabel = "Микро-ИИ", compactBadgeLabel = "ИИ", headerPrefix = "НАША ВОЛНА"),
    OUR_YOUTUBE(badgeLabel = "YouTube", compactBadgeLabel = "YT", headerPrefix = "НАША ВОЛНА"),
    OUR_OFFLINE(badgeLabel = "Диск", compactBadgeLabel = "ОФ", headerPrefix = "ОФЛАЙН-ВОЛНА"),
}

fun resolveWaveEngineSource(seeds: List<String>): WaveEngineSource {
    if (!OurWaveSeeds.isOurWaveSeeds(seeds)) return WaveEngineSource.YANDEX
    return when (OurWaveSeeds.modeForSeeds(seeds)) {
        OurWaveMode.OFFLINE -> WaveEngineSource.OUR_OFFLINE
        OurWaveMode.LIBRARY, OurWaveMode.LIBRARY_PLUS_ONE -> WaveEngineSource.OUR_MICROAI
        OurWaveMode.PERSONAL, OurWaveMode.DISCOVER, OurWaveMode.TRACK -> WaveEngineSource.OUR_YOUTUBE
    }
}

fun resolveTrackSourceShortLabel(
    trackId: String?,
    isLocalTrack: Boolean,
    isOverridden: Boolean = false,
    isRemoteFallback: Boolean = false,
): String? {
    val trimmed = trackId?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return when {
        isLocalTrack || trimmed.startsWith("local:") -> "Диск"
        isYouTubeTrackId(trimmed) -> if (isRemoteFallback) "WEB" else "YT"
        isSoundCloudTrackId(trimmed) -> "SC"
        isOverridden -> "FckCensor"
        trimmed.startsWith(UNAVAILABLE_LIKED_YOUTUBE_PREFIX) -> "YT · выкл"
        trimmed.startsWith(UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX) -> "SC · выкл"
        trimmed.startsWith(UNAVAILABLE_LIKED_PREFIX) -> "Офлайн"
        else -> "ЯМ"
    }
}
