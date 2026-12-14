package io.github.audiz.external.deezer

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

class DeezerRecommendationClient(
    private val getHttpClient: () -> HttpClient,
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val artistIdCache = LinkedHashMap<String, Long?>()

    suspend fun getArtistRadioTracks(artistName: String, limit: Int = 25): List<FullTrackInfo> {
        val artistId = searchArtistId(artistName) ?: return emptyList()
        return fetchArtistRadio(artistId, limit)
    }

    suspend fun searchArtistId(artistName: String): Long? {
        val normalized = artistName.trim().lowercase()
        if (normalized.isEmpty()) return null
        if (normalized in artistIdCache) return artistIdCache[normalized]

        val response = getHttpClient().get("$API_BASE/search/artist") {
            parameter("q", artistName.trim())
            parameter("limit", 3)
        }
        if (!response.status.isSuccess()) {
            throw Exception("Deezer вернул HTTP ${response.status.value}")
        }
        val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
        val items = root["data"]?.jsonArray.orEmpty()
        val exact = items.firstOrNull { el ->
            val name = el.jsonObject["name"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            name == normalized
        } ?: items.firstOrNull()
        val artistId = exact?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull

        if (artistIdCache.size >= ARTIST_CACHE_MAX_SIZE) {
            artistIdCache.keys.firstOrNull()?.let { artistIdCache.remove(it) }
        }
        artistIdCache[normalized] = artistId
        return artistId
    }

    suspend fun fetchArtistRadio(artistId: Long, limit: Int = 25): List<FullTrackInfo> {
        val response = getHttpClient().get("$API_BASE/artist/$artistId/radio") {
            parameter("limit", limit.coerceIn(1, 40))
        }
        if (!response.status.isSuccess()) {
            throw Exception("Deezer вернул HTTP ${response.status.value}")
        }
        return parseRadioResponse(response.bodyAsText(), limit)
    }

    fun parseRadioResponse(bodyText: String, limit: Int = 25): List<FullTrackInfo> {
        val root = json.parseToJsonElement(bodyText).jsonObject
        val items = root["data"]?.jsonArray ?: return emptyList()
        val result = ArrayList<FullTrackInfo>(minOf(items.size, limit))
        val seenIds = HashSet<Long>(items.size)
        for (element in items) {
            if (result.size >= limit) break
            val obj = element as? JsonObject ?: continue
            val trackId = obj["id"]?.jsonPrimitive?.longOrNull ?: continue
            if (!seenIds.add(trackId)) continue
            val title = obj["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isEmpty()) continue
            val artistObj = obj["artist"]?.jsonObject
            val artistId = artistObj?.get("id")?.jsonPrimitive?.longOrNull ?: 0L
            val artistName = artistObj?.get("name")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (artistName.isEmpty()) continue
            val albumObj = obj["album"]?.jsonObject
            val albumId = albumObj?.get("id")?.jsonPrimitive?.longOrNull ?: 0L
            val albumTitle = albumObj?.get("title")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val cover = albumObj?.get("cover_big")?.jsonPrimitive?.contentOrNull
                ?: albumObj?.get("cover_medium")?.jsonPrimitive?.contentOrNull
                ?: artistObj?.get("picture_big")?.jsonPrimitive?.contentOrNull
            val durationSec = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            result.add(
                FullTrackInfo(
                    id = "$DEEZER_TRACK_PREFIX$trackId",
                    title = title,
                    durationMs = durationSec * 1000L,
                    artists = listOf(FullArtistInfo(id = artistId, name = artistName, available = true)),
                    albums = if (albumTitle.isNotEmpty()) {
                        listOf(FullAlbumInfo(id = albumId, title = albumTitle))
                    } else {
                        emptyList()
                    },
                    coverUri = cover,
                    available = true,
                )
            )
        }
        return result
    }

    companion object {
        const val DEEZER_TRACK_PREFIX = "dz:"
        private const val API_BASE = "https://api.deezer.com"
        private const val ARTIST_CACHE_MAX_SIZE = 128

        fun isDeezerTrackId(trackId: String?): Boolean =
            trackId?.startsWith(DEEZER_TRACK_PREFIX) == true
    }
}
