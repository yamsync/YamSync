package io.github.audiz.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.AppConfigKeys
import io.github.audiz.AudioPlayer
import io.github.audiz.external.isYouTubeTrackId
import io.github.audiz.loadAppConfig
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.saveAppConfig
import io.github.audiz.util.AppLogger
import kotlin.math.round

internal data class ResolvedStreamInfo(
    val isExternalOverride: Boolean,
    val isRemoteAudioFallback: Boolean = false,
    val totalSizeBytes: Long,
    val bitrate: Int?,
)

internal class PlaybackLoudnessController(
    private val audioPlayer: AudioPlayer,
    private val findTrackInfo: (String) -> FullTrackInfo?,
    private val getCurrentTrackId: () -> String?,
    private val getCurrentFilePath: () -> String?,
    private val getCurrentArtistName: () -> String,
    private val getCurrentTrackTitle: () -> String,
    private val getTrackLoudnessStore: () -> TrackLoudnessStore?,
) {
    var isYouTubeVolumeNormalizationEnabled by mutableStateOf(
        loadAppConfig(AppConfigKeys.PLAYER_YOUTUBE_VOLUME_NORMALIZATION)?.toBooleanStrictOrNull()
            ?: loadAppConfig(AppConfigKeys.PLAYER_VOLUME_NORMALIZATION)?.toBooleanStrictOrNull()
            ?: true,
    )
        private set

    var isYandexVolumeNormalizationEnabled by mutableStateOf(
        loadAppConfig(AppConfigKeys.PLAYER_YANDEX_VOLUME_NORMALIZATION)?.toBooleanStrictOrNull() ?: false,
    )
        private set

    var youtubeLoudnessOffsetDb by mutableStateOf(
        loadAppConfig(AppConfigKeys.PLAYER_YOUTUBE_LOUDNESS_OFFSET_DB)?.toFloatOrNull()
            ?.takeIf { it.isFinite() }
            ?.coerceIn(
                VolumeNormalization.MIN_LOUDNESS_OFFSET_DB.toFloat(),
                VolumeNormalization.MAX_LOUDNESS_OFFSET_DB.toFloat(),
            )
            ?: VolumeNormalization.DEFAULT_YOUTUBE_OFFSET_DB.toFloat(),
    )
        private set

    var yandexLoudnessOffsetDb by mutableStateOf(
        loadAppConfig(AppConfigKeys.PLAYER_YANDEX_LOUDNESS_OFFSET_DB)?.toFloatOrNull()
            ?.takeIf { it.isFinite() }
            ?.coerceIn(
                VolumeNormalization.MIN_LOUDNESS_OFFSET_DB.toFloat(),
                VolumeNormalization.MAX_LOUDNESS_OFFSET_DB.toFloat(),
            )
            ?: VolumeNormalization.DEFAULT_YANDEX_OFFSET_DB.toFloat(),
    )
        private set

    private val resolvedStreamInfoByTrackId = LinkedHashMap<String, ResolvedStreamInfo>()
    private val streamLoudnessDbCache = LinkedHashMap<String, Double>()
    private val streamDurationMsCache = LinkedHashMap<String, Long>()

    fun clearResolvedStreamMetaCache() {
        resolvedStreamInfoByTrackId.clear()
    }

    fun cacheStreamInfo(resolvedTrackId: String, info: ResolvedStreamInfo) {
        val cacheKey = resolvedTrackId.substringBefore(':')
        if (resolvedStreamInfoByTrackId.size >= MAX_STREAM_INFO_CACHE) {
            resolvedStreamInfoByTrackId.entries.firstOrNull()?.let { resolvedStreamInfoByTrackId.remove(it.key) }
        }
        resolvedStreamInfoByTrackId[cacheKey] = info
    }

    fun cachedStreamInfo(trackId: String): ResolvedStreamInfo? =
        resolvedStreamInfoByTrackId[trackId.substringBefore(':')]

    fun cachedLoudnessDb(trackId: String): Double? = streamLoudnessDbCache[trackId]

    fun toggleYouTubeVolumeNormalization(enabled: Boolean) {
        isYouTubeVolumeNormalizationEnabled = enabled
        saveAppConfig(AppConfigKeys.PLAYER_YOUTUBE_VOLUME_NORMALIZATION, enabled.toString())
        reapplyCurrentTrackNormalization()
    }

    fun toggleYandexVolumeNormalization(enabled: Boolean) {
        isYandexVolumeNormalizationEnabled = enabled
        saveAppConfig(AppConfigKeys.PLAYER_YANDEX_VOLUME_NORMALIZATION, enabled.toString())
        reapplyCurrentTrackNormalization()
    }

    fun updateYouTubeLoudnessOffsetDb(offsetDb: Float) {
        val rounded = sanitizeLoudnessOffsetDb(offsetDb)
        youtubeLoudnessOffsetDb = rounded
        saveAppConfig(AppConfigKeys.PLAYER_YOUTUBE_LOUDNESS_OFFSET_DB, rounded.toString())
        if (isYouTubeVolumeNormalizationEnabled) {
            reapplyCurrentTrackNormalization()
        }
    }

    fun updateYandexLoudnessOffsetDb(offsetDb: Float) {
        val rounded = sanitizeLoudnessOffsetDb(offsetDb)
        yandexLoudnessOffsetDb = rounded
        saveAppConfig(AppConfigKeys.PLAYER_YANDEX_LOUDNESS_OFFSET_DB, rounded.toString())
        if (isYandexVolumeNormalizationEnabled) {
            reapplyCurrentTrackNormalization()
        }
    }

    fun rememberLoudnessDb(targetTrackId: String, loudnessDb: Double?) {
        if (loudnessDb == null || !loudnessDb.isFinite()) return
        if (streamLoudnessDbCache.size >= MAX_TRACK_META_CACHE && targetTrackId !in streamLoudnessDbCache) {
            streamLoudnessDbCache.keys.firstOrNull()?.let(streamLoudnessDbCache::remove)
        }
        streamLoudnessDbCache[targetTrackId] = loudnessDb
    }

    fun rememberDurationMs(targetTrackId: String, durationMs: Long?) {
        if (durationMs == null || durationMs <= 0L) return
        if (streamDurationMsCache.size >= MAX_TRACK_META_CACHE && targetTrackId !in streamDurationMsCache) {
            streamDurationMsCache.keys.firstOrNull()?.let(streamDurationMsCache::remove)
        }
        streamDurationMsCache[targetTrackId] = durationMs
    }

    fun resolveKnownDurationMs(vararg trackIds: String): Long {
        for (id in trackIds) {
            streamDurationMsCache[id]?.takeIf { it > 0L }?.let { return it }
            findTrackInfo(id)?.durationMs?.takeIf { it > 0L }?.let { return it }
        }
        return 0L
    }

    fun applyTrackNormalizationGain(targetTrackId: String, loudnessDbOverride: Double? = null) {
        val trackInfo = findTrackInfo(targetTrackId)
        val r128 = trackInfo?.r128
        val currentTrackId = getCurrentTrackId()
        val filePath = getCurrentFilePath()?.takeIf { currentTrackId == targetTrackId }
            ?: targetTrackId.removePrefix("local:").takeIf { targetTrackId.startsWith("local:") }
        val resolvedArtist = trackInfo?.artists?.joinToString(", ") { it.name }.orEmpty()
            .ifBlank { if (currentTrackId == targetTrackId) getCurrentArtistName() else "" }
        val resolvedTitle = trackInfo?.title.orEmpty()
            .ifBlank { if (currentTrackId == targetTrackId) getCurrentTrackTitle() else "" }
        val loudnessDb = loudnessDbOverride
            ?: streamLoudnessDbCache[targetTrackId]
            ?: if (r128 == null) getTrackLoudnessStore()?.findLoudnessDb(filePath, resolvedArtist, resolvedTitle) else null
        val isYouTubeTrack = isYouTubeTrackId(targetTrackId) ||
            loudnessDbOverride != null ||
            streamLoudnessDbCache.containsKey(targetTrackId) ||
            (filePath != null && (filePath.contains("/YouTube/", ignoreCase = true) || filePath.contains("\\YouTube\\", ignoreCase = true)))
        val gain = VolumeNormalization.resolveTrackGain(
            youtubeEnabled = isYouTubeVolumeNormalizationEnabled,
            yandexEnabled = isYandexVolumeNormalizationEnabled,
            loudnessDb = loudnessDb,
            r128 = r128,
            youtubeOffsetDb = youtubeLoudnessOffsetDb.toDouble(),
            yandexOffsetDb = yandexLoudnessOffsetDb.toDouble(),
            isYouTubeTrack = isYouTubeTrack,
        )
        if (loudnessDb != null || r128 != null || gain != VolumeNormalization.NEUTRAL_GAIN) {
            val activeEnabled = if (isYouTubeTrack) isYouTubeVolumeNormalizationEnabled else isYandexVolumeNormalizationEnabled
            val activeOffset = if (isYouTubeTrack) youtubeLoudnessOffsetDb else yandexLoudnessOffsetDb
            AppLogger.d(
                TAG,
                "🎚️ Нормализация [$targetTrackId]: source=${if (isYouTubeTrack) "YT" else "Yandex"}, enabled=$activeEnabled, loudnessDb=$loudnessDb, r128=${r128?.integratedLoudness}, offsetDb=$activeOffset, gain=$gain",
            )
        }
        audioPlayer.setTrackGain(gain)
    }

    inline fun startPlayerWithNormalization(
        targetTrackId: String,
        crossfadeMs: Long,
        loudnessDbOverride: Double? = null,
        start: () -> Unit,
    ) {
        rememberLoudnessDb(targetTrackId, loudnessDbOverride)
        if (crossfadeMs > 0L) {
            start()
            applyTrackNormalizationGain(targetTrackId, loudnessDbOverride)
        } else {
            applyTrackNormalizationGain(targetTrackId, loudnessDbOverride)
            start()
        }
    }

    private fun reapplyCurrentTrackNormalization() {
        val currentId = getCurrentTrackId()
        if (currentId != null) {
            applyTrackNormalizationGain(currentId)
        } else {
            audioPlayer.setTrackGain(VolumeNormalization.NEUTRAL_GAIN)
        }
    }

    private fun sanitizeLoudnessOffsetDb(offsetDb: Float): Float {
        val clamped = offsetDb.coerceIn(
            VolumeNormalization.MIN_LOUDNESS_OFFSET_DB.toFloat(),
            VolumeNormalization.MAX_LOUDNESS_OFFSET_DB.toFloat(),
        )
        return round(clamped * 2f) / 2f
    }

    private companion object {
        const val TAG = "PlaybackManager"
        const val MAX_STREAM_INFO_CACHE = 16
        const val MAX_TRACK_META_CACHE = 128
    }
}
