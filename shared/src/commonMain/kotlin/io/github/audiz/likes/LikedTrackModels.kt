package io.github.audiz.likes

import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.player.LocalTrackResolver
import kotlinx.serialization.Serializable

/**
 * Каноническая ссылка на трек в конкретном сервисе (`ym`, `yt`, `sc`, и любых будущих провайдеров).
 */
data class ProviderTrackRef(
    val provider: String,
    val id: String,
) {
    val qualified: String get() = "$provider:$id"
}

const val PROVIDER_YANDEX = "ym"
const val PROVIDER_YOUTUBE = "yt"
const val PROVIDER_SOUNDCLOUD = "sc"

const val UNAVAILABLE_LIKED_PREFIX = "liked:"
const val UNAVAILABLE_LIKED_YOUTUBE_PREFIX = "liked:yt:"
const val UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX = "liked:sc:"

fun isUnavailableLikedTrackId(trackId: String?): Boolean =
    trackId != null && trackId.startsWith(UNAVAILABLE_LIKED_PREFIX)

fun extractLikedKeyFromUnavailableId(trackId: String?): String? {
    val trimmed = trackId?.trim() ?: return null
    val key = when {
        trimmed.startsWith(UNAVAILABLE_LIKED_YOUTUBE_PREFIX) -> trimmed.removePrefix(UNAVAILABLE_LIKED_YOUTUBE_PREFIX)
        trimmed.startsWith(UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX) -> trimmed.removePrefix(UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX)
        trimmed.startsWith(UNAVAILABLE_LIKED_PREFIX) -> trimmed.removePrefix(UNAVAILABLE_LIKED_PREFIX)
        else -> null
    }
    return key?.takeIf { it.isNotBlank() }
}

@Serializable
data class LikedTrackEntry(
    val key: String,
    val artist: String = "",
    val title: String,
    val version: String? = null,
    val album: String? = null,
    val year: Int? = null,
    val genre: String? = null,
    val durationMs: Long = 0L,
    val coverUri: String? = null,
    // Открытая карта ID по коду провайдера ("ym", "yt", "sc", "vk" и т.д.) для кросс-сервисной привязки без миграции схемы.
    val sourceIds: Map<String, String> = emptyMap(),
    val likedAt: Long = 0L,
)

@Serializable
data class LikedTracksSnapshot(
    val version: Int = 1,
    val entries: List<LikedTrackEntry> = emptyList(),
)

private val NUMERIC_SUFFIX_REGEX = Regex("""\s*\[\d+]\s*$""")
private val TOPIC_SUFFIX_REGEX = Regex("""\s*-\s*Topic\s*$""", RegexOption.IGNORE_CASE)
private val WHITESPACE_REGEX = Regex("""\s+""")

/**
 * Извлекает код провайдера и ID из строкового идентификатора трека:
 * - `"12345"` / `"12345:678"` -> `ym:12345`
 * - `"<prefix>:<id>"` (`"yt:abc"`, `"sc:99"`, `"vk:12_34"` и т.д.) -> `<prefix>:<id>`
 * - `"local:/.../Track [12345].mp3"` -> `ym:12345` (если в имени есть цифровой суффикс)
 */
fun parseProviderTrackRef(rawTrackId: String?): ProviderTrackRef? {
    val trimmed = rawTrackId?.trim()?.takeIf { it.isNotBlank() } ?: return null
    if (isLocalTrackId(trimmed) || trimmed.contains('/') || trimmed.contains('\\')) {
        val fileName = trimmed.removePrefix("local:")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringBeforeLast('.')
        val numericId = LocalTrackResolver.extractTrackIdSuffix(fileName) ?: return null
        return ProviderTrackRef(PROVIDER_YANDEX, numericId)
    }

    val colonIdx = trimmed.indexOf(':')
    if (colonIdx <= 0) {
        return if (trimmed.all(Char::isDigit)) ProviderTrackRef(PROVIDER_YANDEX, trimmed) else null
    }

    val prefix = trimmed.substring(0, colonIdx).trim()
    val rest = trimmed.substring(colonIdx + 1).trim()
    if (prefix.isEmpty() || rest.isEmpty()) return null

    if (prefix.all(Char::isDigit)) {
        return ProviderTrackRef(PROVIDER_YANDEX, prefix)
    }

    val normalizedProvider = prefix.lowercase()
    if (!normalizedProvider.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
        return null
    }
    if (normalizedProvider == "local" || normalizedProvider == "liked") return null

    val cleanId = rest.substringBefore(':').trim()
    return cleanId.takeIf { it.isNotEmpty() }?.let { ProviderTrackRef(normalizedProvider, it) }
}

fun normalizeTrackTastePart(value: String): String {
    var result = value.trim()
    if (result.isEmpty()) return ""
    result = result.replace(NUMERIC_SUFFIX_REGEX, "")
    result = result.replace(TOPIC_SUFFIX_REGEX, "")
    return buildString(result.length) {
        for (ch in result) {
            append(
                when (ch) {
                    'ё', 'Ё' -> 'е'
                    '’', '‘', '`', '´' -> '\''
                    '«', '»', '“', '”' -> '"'
                    '—', '–', '−' -> '-'
                    else -> ch.lowercaseChar()
                }
            )
        }
    }.trim().replace(WHITESPACE_REGEX, " ")
}

fun buildCanonicalTrackTasteKey(
    artist: String,
    title: String,
    version: String? = null,
): String {
    val displayTitle = LocalTrackResolver.formatTrackTitle(title, version)
    val normArtist = normalizeTrackTastePart(artist)
    val normTitle = normalizeTrackTastePart(displayTitle)
    return "$normArtist::$normTitle"
}

/**
 * Набор ключей сопоставления по первому и полному списку артистов с учётом `version`
 * (чтобы `Track` и `Track (Remix)` не пересекались, но совпали с локальным/внешним треком).
 */
fun buildTrackTasteLookupKeys(
    artist: String,
    title: String,
    artists: List<String> = emptyList(),
    version: String? = null,
): List<String> {
    val normTitle = normalizeTrackTastePart(LocalTrackResolver.formatTrackTitle(title, version))
    if (normTitle.isBlank()) return emptyList()

    val artistCandidates = LinkedHashSet<String>()
    val cleanJoined = artist.trim()
    if (cleanJoined.isNotBlank()) artistCandidates.add(cleanJoined)
    for (name in artists) {
        val clean = name.trim()
        if (clean.isNotBlank()) artistCandidates.add(clean)
    }
    if (artists.size > 1) {
        artistCandidates.add(artists.joinToString(", ") { it.trim() })
    }
    if (artistCandidates.isEmpty()) {
        artistCandidates.add("")
    }

    return artistCandidates.map { candidateArtist ->
        "${normalizeTrackTastePart(candidateArtist)}::$normTitle"
    }.distinct()
}

fun FullTrackInfo.toLikedTrackEntry(likedAt: Long = 0L): LikedTrackEntry {
    val artistNames = artists.map { it.name.trim() }.filter { it.isNotEmpty() }
    val joinedArtists = artistNames.joinToString(", ")
    val cleanTitle = title.replace(NUMERIC_SUFFIX_REGEX, "").trim().ifBlank { title.trim() }
    val primaryKey = buildCanonicalTrackTasteKey(
        artist = artistNames.firstOrNull().orEmpty().ifBlank { joinedArtists },
        title = cleanTitle,
        version = version,
    )

    val collectedIds = LinkedHashMap<String, String>()
    parseProviderTrackRef(realId)?.let { collectedIds[it.provider] = it.id }
    parseProviderTrackRef(id)?.let { ref ->
        if (!collectedIds.containsKey(ref.provider)) {
            collectedIds[ref.provider] = ref.id
        }
    }

    val primaryAlbum = albums.firstOrNull()
    return LikedTrackEntry(
        key = primaryKey,
        artist = joinedArtists,
        title = cleanTitle,
        version = version?.trim()?.takeIf { it.isNotEmpty() },
        album = primaryAlbum?.title?.trim()?.takeIf { it.isNotEmpty() },
        year = primaryAlbum?.year?.takeIf { it > 0 },
        genre = primaryAlbum?.genre?.trim()?.takeIf { it.isNotEmpty() },
        durationMs = durationMs.coerceAtLeast(0L),
        coverUri = coverUri?.trim()?.takeIf { it.isNotEmpty() },
        sourceIds = collectedIds,
        likedAt = likedAt,
    )
}

fun LikedTrackEntry.toPlaybackTrackInfo(
    localFilePath: String? = null,
    allowYandex: Boolean = true,
    allowYouTube: Boolean = true,
    allowSoundCloud: Boolean = true,
    preferYandex: Boolean = true,
): FullTrackInfo {
    val ymId = sourceIds[PROVIDER_YANDEX]?.takeIf { allowYandex && it.isNotBlank() }
    val ytId = sourceIds[PROVIDER_YOUTUBE]?.takeIf { allowYouTube && it.isNotBlank() }?.let { "yt:$it" }
    val scId = sourceIds[PROVIDER_SOUNDCLOUD]?.takeIf { allowSoundCloud && it.isNotBlank() }?.let { "sc:$it" }
    val primaryOnlineId = if (preferYandex) {
        ymId ?: ytId ?: scId
    } else {
        ytId ?: ymId ?: scId
    }
    val resolvedId = when {
        primaryOnlineId != null -> primaryOnlineId
        !localFilePath.isNullOrBlank() -> "local:$localFilePath"
        !sourceIds[PROVIDER_YOUTUBE].isNullOrBlank() -> "$UNAVAILABLE_LIKED_YOUTUBE_PREFIX$key"
        !sourceIds[PROVIDER_SOUNDCLOUD].isNullOrBlank() -> "$UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX$key"
        else -> "$UNAVAILABLE_LIKED_PREFIX$key"
    }
    val resolvedRealId = when {
        !localFilePath.isNullOrBlank() -> localFilePath
        else -> null
    }
    val artistList = artist.split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { FullArtistInfo(id = 0L, name = it) }
    val albumList = if (!album.isNullOrBlank() || year != null || !genre.isNullOrBlank()) {
        listOf(
            FullAlbumInfo(
                id = 0L,
                title = album.orEmpty(),
                year = year,
                genre = genre,
            )
        )
    } else emptyList()

    return FullTrackInfo(
        id = resolvedId,
        realId = resolvedRealId,
        title = title,
        version = version,
        available = primaryOnlineId != null || !localFilePath.isNullOrBlank(),
        durationMs = durationMs,
        artists = artistList,
        albums = albumList,
        coverUri = resolveTrackCoverUri(coverUri, resolvedId),
    )
}
