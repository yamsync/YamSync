package io.github.audiz.api

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.LrcParser
import io.github.audiz.models.LyricsSource
import io.github.audiz.models.TrackLyrics
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

@Serializable
private data class LrcLibEntry(
    val id: Long = 0L,
    val trackName: String? = null,
    val artistName: String? = null,
    val albumName: String? = null,
    val duration: Double? = null,
    val instrumental: Boolean = false,
    val plainLyrics: String? = null,
    val syncedLyrics: String? = null,
)

class LyricsClient(
    private val context: ApiSessionContext,
) {
    private val client get() = context.client
    private val json get() = context.json

    private fun HttpRequestBuilder.applyAuthHeaders() {
        with(context) { applyAuthHeaders() }
    }

    /**
     * Загружает текст песни из сетевых источников (LRCLIB + Яндекс Музыка параллельно).
     * Приоритет: синхронизированный LRC → текст из Яндекс Музыки → обычный текст из LRCLIB.
     */
    suspend fun fetchOnlineLyrics(
        yandexTrackId: String?,
        title: String,
        artist: String,
        album: String? = null,
        durationMs: Long = 0L,
    ): TrackLyrics? = coroutineScope {
        val cleanYandexId = yandexTrackId
            ?.takeIf { it.isNotBlank() && !it.startsWith("local:") }
            ?.substringBefore(":")
            ?.takeIf { it.all(Char::isDigit) }

        val lrcLibDeferred = async {
            if (title.isNotBlank()) {
                fetchFromLrcLib(title = title, artist = artist, album = album, durationMs = durationMs)
            } else null
        }
        val yandexDeferred = async {
            if (cleanYandexId != null && context.getAuthHeader() != null) {
                fetchFromYandexSupplement(cleanYandexId)
            } else null
        }

        val lrcLibResult = lrcLibDeferred.await()
        if (lrcLibResult != null && lrcLibResult.isSynced) {
            yandexDeferred.cancel()
            return@coroutineScope lrcLibResult
        }

        val yandexResult = yandexDeferred.await()
        if (yandexResult != null) {
            return@coroutineScope yandexResult
        }

        lrcLibResult
    }

    private suspend fun fetchFromYandexSupplement(trackId: String): TrackLyrics? {
        return try {
            val response: HttpResponse = client.get("${ApiUrls.TRACKS_URL}/$trackId/supplement") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) {
                CoreLogger.d("LyricsClient", "Yandex supplement для $trackId вернул ${response.status}")
                return null
            }
            val bodyText = response.bodyAsText()
            val root = json.parseToJsonElement(bodyText).jsonObject
            val resultObj = root["result"] as? JsonObject ?: return null
            val lyricsObj = resultObj["lyrics"] as? JsonObject ?: return null
            val fullText = lyricsObj["fullLyrics"]?.jsonPrimitive?.content?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: lyricsObj["lyrics"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
                ?: return null

            val parsedLrc = LrcParser.parse(fullText)
            if (parsedLrc.isNotEmpty()) {
                TrackLyrics(
                    lines = parsedLrc,
                    plainText = LrcParser.toPlainText(parsedLrc),
                    isSynced = true,
                    source = LyricsSource.YANDEX_MUSIC,
                )
            } else {
                TrackLyrics(
                    lines = emptyList(),
                    plainText = fullText,
                    isSynced = false,
                    source = LyricsSource.YANDEX_MUSIC,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.w("LyricsClient", "Ошибка загрузки текста из Яндекс Музыки ($trackId): ${e.message}")
            null
        }
    }

    private suspend fun fetchFromLrcLib(
        title: String,
        artist: String,
        album: String?,
        durationMs: Long,
    ): TrackLyrics? {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        val durationSec = (durationMs / 1000L).takeIf { it > 0L }

        // 1. Точный запрос /api/get
        if (cleanArtist.isNotBlank()) {
            val exact = queryLrcLibGet(cleanTitle, cleanArtist, album?.trim(), durationSec)
            if (exact != null) return exact
        }

        // 2. Поисковый запрос /api/search (учитывает отличия в написании и нескольких артистов)
        val primaryArtist = cleanArtist.substringBefore(",").substringBefore(" feat.").substringBefore(" ft.").trim()
        val searchResult = queryLrcLibSearch(cleanTitle, primaryArtist, durationSec)
        if (searchResult != null) return searchResult

        return null
    }

    private suspend fun queryLrcLibGet(
        title: String,
        artist: String,
        album: String?,
        durationSec: Long?,
    ): TrackLyrics? {
        return try {
            val response: HttpResponse = client.get(LRCLIB_GET_URL) {
                header(HttpHeaders.UserAgent, LRCLIB_USER_AGENT)
                parameter("track_name", title)
                parameter("artist_name", artist)
                if (!album.isNullOrBlank()) parameter("album_name", album)
                if (durationSec != null) parameter("duration", durationSec)
            }
            if (response.status != HttpStatusCode.OK) return null
            val entry = json.decodeFromString<LrcLibEntry>(response.bodyAsText())
            entry.toTrackLyrics()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("LyricsClient", "LRCLIB /api/get ошибка: ${e.message}")
            null
        }
    }

    private suspend fun queryLrcLibSearch(
        title: String,
        artist: String,
        durationSec: Long?,
    ): TrackLyrics? {
        return try {
            val response: HttpResponse = client.get(LRCLIB_SEARCH_URL) {
                header(HttpHeaders.UserAgent, LRCLIB_USER_AGENT)
                parameter("track_name", title)
                if (artist.isNotBlank()) parameter("artist_name", artist)
            }
            if (response.status != HttpStatusCode.OK) return null
            val entries = json.decodeFromString<List<LrcLibEntry>>(response.bodyAsText())
            if (entries.isEmpty()) return null

            val candidates = entries.filter { !it.instrumental && (!it.syncedLyrics.isNullOrBlank() || !it.plainLyrics.isNullOrBlank()) }
            if (candidates.isEmpty()) return null

            val durationFiltered = if (durationSec != null) {
                candidates.filter { entry ->
                    val d = entry.duration ?: return@filter true
                    abs(d - durationSec) <= 6.0
                }.ifEmpty { candidates }
            } else {
                candidates
            }

            // Предпочитаем запись с синхронизированным текстом и ближайшей длительностью
            val best = durationFiltered.sortedWith(
                compareByDescending<LrcLibEntry> { !it.syncedLyrics.isNullOrBlank() }
                    .thenBy { entry ->
                        if (durationSec != null && entry.duration != null) abs(entry.duration - durationSec) else 0.0
                    }
            ).firstOrNull()

            best?.toTrackLyrics()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("LyricsClient", "LRCLIB /api/search ошибка: ${e.message}")
            null
        }
    }

    private fun LrcLibEntry.toTrackLyrics(): TrackLyrics? {
        if (instrumental) return null
        val synced = syncedLyrics?.trim()?.takeIf { it.isNotBlank() }
        if (synced != null) {
            val lines = LrcParser.parse(synced)
            if (lines.isNotEmpty()) {
                return TrackLyrics(
                    lines = lines,
                    plainText = plainLyrics?.trim()?.takeIf { it.isNotBlank() } ?: LrcParser.toPlainText(lines),
                    isSynced = true,
                    source = LyricsSource.LRCLIB,
                )
            }
        }
        val plain = plainLyrics?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return TrackLyrics(
            lines = emptyList(),
            plainText = plain,
            isSynced = false,
            source = LyricsSource.LRCLIB,
        )
    }

    companion object {
        private const val LRCLIB_GET_URL = "https://lrclib.net/api/get"
        private const val LRCLIB_SEARCH_URL = "https://lrclib.net/api/search"
        private const val LRCLIB_USER_AGENT = "Audiz/1.0 (https://github.com/audiz)"
    }
}
