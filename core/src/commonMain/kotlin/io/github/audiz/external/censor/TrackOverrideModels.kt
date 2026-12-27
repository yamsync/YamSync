package io.github.audiz.external.censor

import io.github.audiz.external.isExternalTrackId
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.isLocal
import io.github.audiz.models.isLocalTrackId
import kotlinx.serialization.Serializable

@Serializable
data class TrackOverrideArtist(
    val id: Long = 0L,
    val name: String,
)

@Serializable
data class TrackOverrideMeta(
    val title: String? = null,
    val version: String? = null,
    val artists: List<TrackOverrideArtist> = emptyList(),
    val coverUri: String? = null,
    val durationMs: Long? = null,
)

@Serializable
data class TrackOverrideCatalog(
    val audioUrls: Map<String, String> = emptyMap(),
    val trackMeta: Map<String, TrackOverrideMeta> = emptyMap(),
) {
    val audioCount: Int get() = audioUrls.size
    val metaCount: Int get() = trackMeta.size

    fun audioUrlFor(trackId: String?): String? {
        val baseId = normalizeOverrideTrackId(trackId) ?: return null
        return audioUrls[baseId]
    }

    fun metaFor(trackId: String?): TrackOverrideMeta? {
        val baseId = normalizeOverrideTrackId(trackId) ?: return null
        return trackMeta[baseId]
    }

    fun hasOverride(trackId: String?): Boolean {
        val baseId = normalizeOverrideTrackId(trackId) ?: return false
        return baseId in audioUrls || baseId in trackMeta
    }

    fun hasAudioOverride(trackId: String?): Boolean {
        val baseId = normalizeOverrideTrackId(trackId) ?: return false
        return baseId in audioUrls
    }

    companion object {
        val EMPTY = TrackOverrideCatalog()
    }
}

data class DetectedAudioFormat(
    val codec: String,
    val isFragmentedMp4: Boolean = false,
)

interface TrackOverrideProvider {
    val isEnabled: Boolean

    fun resolveAudioUrl(trackId: String): String?

    fun resolveTrackMeta(trackId: String): TrackOverrideMeta?

    fun isKnownOverrideUrl(url: String): Boolean
}

fun normalizeOverrideTrackId(trackId: String?): String? {
    if (trackId.isNullOrBlank()) return null
    val trimmed = trackId.trim()
    if (isLocalTrackId(trimmed) || isExternalTrackId(trimmed)) return null
    return trimmed.substringBefore(':').takeIf { it.isNotBlank() }
}

fun FullTrackInfo.applyTrackOverride(provider: TrackOverrideProvider?): FullTrackInfo {
    if (provider == null || !provider.isEnabled || isLocal || isExternalTrackId(id)) return this
    val audioUrl = provider.resolveAudioUrl(id)
    val meta = provider.resolveTrackMeta(id)
    if (audioUrl == null && meta == null) return this

    val updatedArtists = if (meta != null && meta.artists.isNotEmpty()) {
        meta.artists.map { FullArtistInfo(id = it.id, name = it.name, available = true) }
    } else {
        artists
    }

    return copy(
        title = meta?.title?.takeIf { it.isNotBlank() } ?: title,
        version = meta?.version?.takeIf { it.isNotBlank() } ?: version,
        artists = updatedArtists,
        coverUri = meta?.coverUri?.takeIf { it.isNotBlank() } ?: coverUri,
        durationMs = meta?.durationMs?.takeIf { it > 0L } ?: durationMs,
        available = available || audioUrl != null,
    )
}

fun TrackInfo.applyTrackOverride(provider: TrackOverrideProvider?): TrackInfo {
    if (provider == null || !provider.isEnabled || isLocalTrackId(id) || isExternalTrackId(id)) return this
    val meta = provider.resolveTrackMeta(id) ?: return this
    val updatedArtists = if (meta.artists.isNotEmpty()) {
        meta.artists.map { TrackArtistInfo(id = it.id, name = it.name) }
    } else {
        artists
    }
    return copy(
        title = meta.title?.takeIf { it.isNotBlank() } ?: title,
        artists = updatedArtists,
        coverUri = meta.coverUri?.takeIf { it.isNotBlank() } ?: coverUri,
        durationMs = meta.durationMs?.takeIf { it > 0L } ?: durationMs,
    )
}
