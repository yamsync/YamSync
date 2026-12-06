package io.github.audiz.player

import io.github.audiz.models.ArtistInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocalTrackId

/** Формирует список исполнителей для отображения и отдельного клика в плеере. */
internal fun resolveDisplayArtists(
    trackArtists: List<FullArtistInfo>,
    artistName: String,
): List<FullArtistInfo> {
    val valid = trackArtists.filter { it.name.isNotBlank() }
    if (valid.size > 1) return valid
    val single = valid.firstOrNull()
    if (single != null && single.id > 0) return listOf(single)

    val rawName = single?.name?.trim()?.takeIf { it.isNotBlank() } ?: artistName.trim()
    if (rawName.isBlank()) return emptyList()

    val splitNames = rawName.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    return if (splitNames.size > 1) {
        splitNames.map { FullArtistInfo(id = 0, name = it) }
    } else {
        listOf(FullArtistInfo(id = single?.id ?: 0, name = rawName))
    }
}

/** Восстанавливает ID исполнителя, если плеер получил только имя из локального файла. */
internal suspend fun resolvePlayerArtist(
    track: FullTrackInfo,
    fallbackName: String,
    getTrackDetails: suspend (String) -> FullTrackInfo?,
    searchArtists: suspend (String) -> List<ArtistInfo>,
    preferredArtist: FullArtistInfo? = null,
): FullArtistInfo? {
    if (preferredArtist != null) {
        if (preferredArtist.id > 0) return preferredArtist
        val targetName = preferredArtist.name.trim()
        if (targetName.isBlank() || targetName.equals("Unknown Artist", ignoreCase = true)) return null
        track.artists.firstOrNull { it.id > 0 && it.name.trim().equals(targetName, ignoreCase = true) }
            ?.let { return it }
        if (track.id.isNotBlank() && !isLocalTrackId(track.id)) {
            getTrackDetails(track.id)?.artists?.firstOrNull {
                it.id > 0 && it.name.trim().equals(targetName, ignoreCase = true)
            }?.let { return it }
        }
        val found = searchArtists(targetName).firstOrNull {
            it.name.trim().equals(targetName, ignoreCase = true) && (it.id.toLongOrNull() ?: 0L) > 0
        } ?: return null
        return FullArtistInfo(id = found.id.toLong(), name = found.name)
    }

    track.artists.firstOrNull { it.id > 0 }?.let { return it }
    if (track.id.isNotBlank() && !isLocalTrackId(track.id)) {
        getTrackDetails(track.id)?.artists?.firstOrNull { it.id > 0 }?.let { return it }
    }
    val name = track.artists.firstOrNull { it.name.isNotBlank() }?.name?.trim()
        ?: fallbackName.trim()
    if (name.isBlank() || name.equals("Unknown Artist", ignoreCase = true)) return null
    val artist = searchArtists(name).firstOrNull {
        it.name.trim().equals(name, ignoreCase = true) && (it.id.toLongOrNull() ?: 0L) > 0
    } ?: return null
    return FullArtistInfo(id = artist.id.toLong(), name = artist.name)
}
