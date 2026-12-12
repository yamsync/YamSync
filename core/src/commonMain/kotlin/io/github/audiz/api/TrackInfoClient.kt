package io.github.audiz.api

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.ArtistExternalLink
import io.github.audiz.models.ArtistYandexProfile
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LrcParser
import io.github.audiz.models.SimilarArtistSummary
import io.github.audiz.models.TrackAlbumSummary
import io.github.audiz.models.TrackExtendedInfo
import io.github.audiz.models.TrackR128Info
import io.github.audiz.models.TrackVideoSummary
import io.github.audiz.models.TrackWikiSummary
import io.github.audiz.models.WikiSubject
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

class TrackInfoClient(
    private val context: ApiSessionContext,
    private val translateToRussian: (suspend (String) -> String?)? = null,
) {
    private val client get() = context.client
    private val json get() = context.json

    private fun HttpRequestBuilder.applyAuthHeaders() {
        with(context) { applyAuthHeaders() }
    }

    /**
     * Загружает расширенные метаданные трека из Яндекс API и краткую справку (Википедия / Яндекс brief-info)
     * параллельно. Недоступность Википедии тихо игнорируется по короткому таймауту.
     */
    suspend fun fetchTrackExtendedInfo(
        yandexTrackId: String?,
        title: String,
        artistName: String,
        artists: List<FullArtistInfo>,
        coverUri: String?,
        durationMs: Long,
        bitrate: Int?,
        localFilePath: String?,
        playlists: List<String>,
        allowTranslation: Boolean = true,
    ): TrackExtendedInfo = coroutineScope {
        val cleanYandexId = yandexTrackId
            ?.takeIf { it.isNotBlank() && !it.startsWith("local:") }
            ?.substringBefore(":")
            ?.takeIf { it.all(Char::isDigit) }

        val primaryArtistName = artists.firstOrNull()?.name?.takeIf { it.isNotBlank() }
            ?: artistName.substringBefore(",").trim()
        val primaryArtistId = artists.firstOrNull()?.id?.takeIf { it > 0L }

        val yandexTrackDeferred = async {
            if (cleanYandexId != null && context.getAuthHeader() != null) {
                fetchYandexTrackJson(cleanYandexId)
            } else null
        }

        val yandexSupplementDeferred = async {
            if (cleanYandexId != null && context.getAuthHeader() != null) {
                withTimeoutOrNull(YANDEX_EXTRA_TIMEOUT_MS) {
                    fetchYandexTrackSupplement(cleanYandexId)
                }
            } else null
        }

        val yandexArtistBriefDeferred = async {
            if (primaryArtistId != null && context.getAuthHeader() != null) {
                fetchYandexArtistBriefInfo(primaryArtistId, primaryArtistName)
            } else null
        }

        val similarTracksDeferred = async {
            if (cleanYandexId != null && context.getAuthHeader() != null) {
                fetchYandexSimilarTracks(cleanYandexId)
            } else emptyList()
        }

        val songWikiDeferred = async {
            if (title.isNotBlank() && primaryArtistName.isNotBlank()) {
                withTimeoutOrNull(WIKI_TIMEOUT_MS) {
                    fetchSongWikiSummary(title = title, artist = primaryArtistName)
                }
            } else null
        }

        val wikidataArtistDeferred = async {
            if (primaryArtistName.isNotBlank()) {
                withTimeoutOrNull(WIKIDATA_TIMEOUT_MS) {
                    fetchArtistWikiViaWikidata(artist = primaryArtistName)
                }
            } else null
        }

        val yandexTrack = yandexTrackDeferred.await()
        val albumDetailsDeferred = async {
            val albumId = yandexTrack?.albumId
            if (albumId != null && yandexTrack.albumLikesCount == null && context.getAuthHeader() != null) {
                withTimeoutOrNull(YANDEX_EXTRA_TIMEOUT_MS) {
                    fetchYandexAlbumMeta(albumId)
                }
            } else null
        }
        val yandexSupplement = yandexSupplementDeferred.await()
        val yandexArtistBrief = yandexArtistBriefDeferred.await()
        val yandexArtistBio = yandexArtistBrief?.description
        val similarTracks = similarTracksDeferred.await()
        val albumDetails = albumDetailsDeferred.await()
        val songWiki = songWikiDeferred.await()

        // Приоритет справки:
        // 1) статья о песне в Википедии,
        // 2) биография артиста из Яндекс brief-info,
        // 3) точный артист через Wikidata (отсекает альбомы/фильмы по description и находит статью на любом языке),
        // 4) прямой поиск артиста в Википедии как fallback.
        val rawWiki: TrackWikiSummary? = if (songWiki != null) {
            wikidataArtistDeferred.cancel()
            songWiki
        } else if (yandexArtistBio != null) {
            wikidataArtistDeferred.cancel()
            yandexArtistBio
        } else {
            wikidataArtistDeferred.await()
                ?: if (primaryArtistName.isNotBlank()) {
                    withTimeoutOrNull(WIKI_TIMEOUT_MS) {
                        fetchArtistWikiSummary(primaryArtistName)
                    }
                } else null
        }

        val finalWiki = if (
            rawWiki != null &&
            allowTranslation &&
            translateToRussian != null &&
            !LrcParser.isMostlyRussian(rawWiki.extract)
        ) {
            val translated = withTimeoutOrNull(WIKI_TRANSLATE_TIMEOUT_MS) {
                translateToRussian.invoke(rawWiki.extract)
            }
            if (!translated.isNullOrBlank()) {
                rawWiki.copy(
                    extract = translated,
                    sourceName = "Wikipedia (перевод)",
                )
            } else rawWiki
        } else {
            rawWiki
        }

        val mergedArtists = yandexTrack?.artists?.takeIf { it.isNotEmpty() } ?: artists
        TrackExtendedInfo(
            trackId = yandexTrackId,
            title = yandexTrack?.title?.takeIf { it.isNotBlank() } ?: title,
            version = yandexTrack?.version,
            artists = mergedArtists,
            artistName = artistName.ifBlank { mergedArtists.joinToString(", ") { it.name } },
            coverUri = coverUri ?: yandexTrack?.coverUri,
            albumId = yandexTrack?.albumId,
            albumTitle = yandexTrack?.albumTitle,
            albumYear = yandexTrack?.albumYear,
            albumType = yandexTrack?.albumType ?: albumDetails?.type,
            albumLikesCount = yandexTrack?.albumLikesCount ?: albumDetails?.likesCount,
            releaseDate = yandexTrack?.releaseDate ?: albumDetails?.releaseDate,
            genre = yandexTrack?.genre ?: albumDetails?.genre,
            trackPosition = yandexTrack?.trackPosition,
            discNumber = yandexTrack?.discNumber,
            albumTrackCount = yandexTrack?.albumTrackCount,
            otherAlbums = yandexTrack?.otherAlbums.orEmpty(),
            labels = (yandexTrack?.labels.orEmpty().ifEmpty { albumDetails?.labels.orEmpty() }),
            isExplicit = yandexTrack?.isExplicit == true,
            lyricsAvailable = yandexTrack?.lyricsAvailable ?: yandexSupplement?.hasLyrics,
            hasSyncedLyrics = yandexTrack?.hasSyncedLyrics ?: yandexSupplement?.hasSyncedLyrics,
            trackSource = yandexTrack?.trackSource,
            disclaimers = yandexTrack?.disclaimers.orEmpty(),
            lyricist = yandexTrack?.lyricist,
            composer = yandexTrack?.composer,
            durationMs = yandexTrack?.durationMs?.takeIf { it > 0L } ?: durationMs,
            bitrate = bitrate,
            fileSizeBytes = yandexTrack?.fileSizeBytes,
            r128 = yandexTrack?.r128,
            localFilePath = localFilePath,
            playlists = playlists,
            wikiSummary = finalWiki,
            trackDescription = yandexSupplement?.description,
            videos = yandexSupplement?.videos.orEmpty(),
            artistProfile = yandexArtistBrief?.profile,
            similarTracks = similarTracks,
            similarArtists = yandexArtistBrief?.similarArtists.orEmpty(),
        )
    }

    data class ParsedYandexTrackMeta(
        val title: String? = null,
        val version: String? = null,
        val artists: List<FullArtistInfo> = emptyList(),
        val coverUri: String? = null,
        val albumId: Long? = null,
        val albumTitle: String? = null,
        val albumYear: Int? = null,
        val albumType: String? = null,
        val albumLikesCount: Int? = null,
        val releaseDate: String? = null,
        val genre: String? = null,
        val trackPosition: Int? = null,
        val discNumber: Int? = null,
        val albumTrackCount: Int? = null,
        val otherAlbums: List<TrackAlbumSummary> = emptyList(),
        val labels: List<String> = emptyList(),
        val isExplicit: Boolean = false,
        val lyricsAvailable: Boolean? = null,
        val hasSyncedLyrics: Boolean? = null,
        val trackSource: String? = null,
        val disclaimers: List<String> = emptyList(),
        val lyricist: String? = null,
        val composer: String? = null,
        val durationMs: Long = 0L,
        val fileSizeBytes: Long? = null,
        val r128: TrackR128Info? = null,
    )

    internal data class ParsedAlbumMeta(
        val likesCount: Int? = null,
        val type: String? = null,
        val releaseDate: String? = null,
        val genre: String? = null,
        val labels: List<String> = emptyList(),
    )

    data class ParsedTrackSupplement(
        val description: String? = null,
        val videos: List<TrackVideoSummary> = emptyList(),
        val hasLyrics: Boolean? = null,
        val hasSyncedLyrics: Boolean? = null,
    )

    data class ParsedArtistBriefInfo(
        val description: TrackWikiSummary? = null,
        val similarArtists: List<SimilarArtistSummary> = emptyList(),
        val profile: ArtistYandexProfile? = null,
    )

    private suspend fun fetchYandexTrackJson(trackId: String): ParsedYandexTrackMeta? {
        return try {
            val response: HttpResponse = client.get("${ApiUrls.TRACKS_URL}/$trackId") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val resultArray = root["result"] as? JsonArray ?: return null
            val trackObj = resultArray.firstOrNull() as? JsonObject ?: return null
            parseYandexTrackMeta(trackObj)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.w("TrackInfoClient", "Ошибка загрузки метаданных трека ($trackId): ${e.message}")
            null
        }
    }

    private suspend fun fetchYandexAlbumMeta(albumId: Long): ParsedAlbumMeta? {
        return try {
            val response: HttpResponse = client.get("https://api.music.yandex.ru/albums/$albumId") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val resultObj = root["result"] as? JsonObject ?: return null
            ParsedAlbumMeta(
                likesCount = resultObj.intOrNull("likesCount")?.takeIf { it > 0 },
                type = resultObj.nonBlankString("type"),
                releaseDate = resultObj.nonBlankString("releaseDate")?.substringBefore("T")?.takeIf { it.isNotBlank() },
                genre = resultObj.nonBlankString("genre"),
                labels = parseLabelsArray(resultObj["labels"] as? JsonArray),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "Не удалось загрузить метаданные альбома $albumId: ${e.message}")
            null
        }
    }

    private suspend fun fetchYandexTrackSupplement(trackId: String): ParsedTrackSupplement? {
        return try {
            val response: HttpResponse = client.get("${ApiUrls.TRACKS_URL}/$trackId/supplement") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val resultObj = root["result"] as? JsonObject ?: return null
            parseYandexTrackSupplement(resultObj)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "Не удалось загрузить supplement трека ($trackId): ${e.message}")
            null
        }
    }

    private suspend fun fetchYandexArtistBriefInfo(artistId: Long, artistName: String): ParsedArtistBriefInfo? {
        return try {
            val response: HttpResponse = client.get("https://api.music.yandex.ru/artists/$artistId/brief-info") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val resultObj = root["result"] as? JsonObject ?: return null
            parseYandexArtistBriefInfo(resultObj, artistId, artistName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "Не удалось загрузить brief-info артиста $artistId: ${e.message}")
            null
        }
    }

    private suspend fun fetchYandexSimilarTracks(trackId: String): List<FullTrackInfo> {
        return try {
            val response: HttpResponse = client.get("${ApiUrls.TRACKS_URL}/$trackId/similar") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) return emptyList()
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val resultObj = root["result"] as? JsonObject ?: return emptyList()
            val tracksArray = resultObj["similarTracks"] as? JsonArray ?: return emptyList()

            tracksArray.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val title = obj["title"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val durationMs = obj["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L
                val coverUri = obj["coverUri"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                val artists = (obj["artists"] as? JsonArray).orEmpty().mapNotNull { a ->
                    val aObj = a as? JsonObject ?: return@mapNotNull null
                    val aName = aObj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val aId = aObj["id"]?.jsonPrimitive?.longOrNull ?: 0L
                    FullArtistInfo(id = aId, name = aName, available = true)
                }
                val albums = (obj["albums"] as? JsonArray).orEmpty().take(1).mapNotNull { al ->
                    val alObj = al as? JsonObject ?: return@mapNotNull null
                    val alId = alObj["id"]?.jsonPrimitive?.longOrNull ?: 0L
                    val alTitle = alObj["title"]?.jsonPrimitive?.content.orEmpty()
                    FullAlbumInfo(
                        id = alId,
                        title = alTitle,
                        year = alObj["year"]?.jsonPrimitive?.intOrNull,
                        genre = alObj["genre"]?.jsonPrimitive?.content,
                    )
                }
                FullTrackInfo(
                    id = id,
                    title = title,
                    available = true,
                    durationMs = durationMs,
                    artists = artists,
                    albums = albums,
                    coverUri = coverUri,
                )
            }.take(8)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "Не удалось загрузить похожие треки ($trackId): ${e.message}")
            emptyList()
        }
    }

    private suspend fun fetchSongWikiSummary(title: String, artist: String): TrackWikiSummary? {
        // 1. Мягкий поиск в русской Википедии (без жёстких кавычек)
        val ru = searchAndFetchWikiSummary(
            lang = "ru",
            searchQuery = "$title $artist песня",
            expectedTitle = title,
            artistHint = artist,
            subject = WikiSubject.SONG,
        )
        if (ru != null) return ru

        // 2. Поиск в английской Википедии с автоматическим переходом на русскую статью через langlinks
        return searchAndFetchWikiSummary(
            lang = "en",
            searchQuery = "\"$title\" \"$artist\" song",
            expectedTitle = title,
            artistHint = artist,
            subject = WikiSubject.SONG,
            preferRussianLangLink = true,
        )
    }

    private suspend fun fetchArtistWikiSummary(artist: String): TrackWikiSummary? {
        val ru = searchAndFetchWikiSummary(
            lang = "ru",
            searchQuery = "$artist музыкант группа певец",
            expectedTitle = artist,
            artistHint = artist,
            subject = WikiSubject.ARTIST,
        )
        if (ru != null) return ru

        return searchAndFetchWikiSummary(
            lang = "en",
            searchQuery = "\"$artist\" musician band singer",
            expectedTitle = artist,
            artistHint = artist,
            subject = WikiSubject.ARTIST,
            preferRussianLangLink = true,
        )
    }

    private suspend fun searchAndFetchWikiSummary(
        lang: String,
        searchQuery: String,
        expectedTitle: String,
        artistHint: String,
        subject: WikiSubject,
        preferRussianLangLink: Boolean = false,
    ): TrackWikiSummary? {
        return try {
            val searchResp: HttpResponse = client.get("https://$lang.wikipedia.org/w/api.php") {
                header(HttpHeaders.UserAgent, WIKI_USER_AGENT)
                parameter("action", "query")
                parameter("list", "search")
                parameter("format", "json")
                parameter("utf8", "1")
                parameter("srlimit", "5")
                parameter("srsearch", searchQuery)
            }
            if (searchResp.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(searchResp.bodyAsText()).jsonObject
            val results = (root["query"] as? JsonObject)?.get("search")?.jsonArray.orEmpty()
            if (results.isEmpty()) return null

            val titles = results.mapNotNull { it.jsonObject["title"]?.jsonPrimitive?.content }
            val normalizedExpected = expectedTitle.lowercase().trim()
            val orderedCandidates = titles.sortedByDescending { pageTitle ->
                val lower = pageTitle.lowercase()
                when {
                    lower == normalizedExpected -> 3
                    lower.startsWith("$normalizedExpected (") -> 2
                    containsWholeTerm(pageTitle, expectedTitle) -> 1
                    else -> 0
                }
            }.take(3)

            for (candidateTitle in orderedCandidates) {
                val originalSummary = fetchWikiRestSummary(lang, candidateTitle, subject) ?: continue
                if (!isWikiSummaryRelevant(originalSummary, expectedTitle, artistHint, subject)) {
                    continue
                }

                // Если статья нашлась на английском — проверяем наличие русской версии через langlinks
                if (lang == "en" && preferRussianLangLink) {
                    val ruTitle = fetchRussianLangLinkTitle(candidateTitle)
                    if (!ruTitle.isNullOrBlank()) {
                        val ruSummary = fetchWikiRestSummary("ru", ruTitle, subject)
                        if (ruSummary != null) return ruSummary
                    }
                }

                return originalSummary
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "Wikipedia ($lang) недоступна или ошибка: ${e.message}")
            null
        }
    }

    private suspend fun fetchRussianLangLinkTitle(enTitle: String): String? {
        return try {
            val response: HttpResponse = client.get("https://en.wikipedia.org/w/api.php") {
                header(HttpHeaders.UserAgent, WIKI_USER_AGENT)
                parameter("action", "query")
                parameter("titles", enTitle)
                parameter("prop", "langlinks")
                parameter("lllang", "ru")
                parameter("format", "json")
                parameter("utf8", "1")
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val pages = (root["query"] as? JsonObject)?.get("pages") as? JsonObject ?: return null
            val firstPage = pages.values.firstOrNull() as? JsonObject ?: return null
            val langLinks = firstPage["langlinks"] as? JsonArray ?: return null
            val ruLink = langLinks.firstOrNull() as? JsonObject ?: return null
            ruLink["*"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Точная идентификация артиста через Wikidata (`wbsearchentities` → `sitelinks` → Wikipedia REST summary).
     * Отсекает одноимённые альбомы, песни и фильмы по структурированному `description` сущности
     * и находит статью на любом языке (`ruwiki` → `enwiki` → `dewiki`/`frwiki`/и др.) с последующим переводом.
     */
    private suspend fun fetchArtistWikiViaWikidata(artist: String): TrackWikiSummary? {
        return try {
            val cleanArtist = artist.trim()
            val qid = searchWikidataArtistQid(cleanArtist, "en")
                ?: searchWikidataArtistQid(cleanArtist, "ru")
                ?: return null

            val (wikiLang, wikiTitle) = fetchBestWikidataWikiLink(qid) ?: return null
            fetchWikiRestSummary(wikiLang, wikiTitle, WikiSubject.ARTIST)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "Wikidata artist lookup ошибка: ${e.message}")
            null
        }
    }

    private suspend fun searchWikidataArtistQid(artist: String, lang: String): String? {
        val resp: HttpResponse = client.get(WIKIDATA_API_URL) {
            header(HttpHeaders.UserAgent, WIKI_USER_AGENT)
            parameter("action", "wbsearchentities")
            parameter("search", artist)
            parameter("language", lang)
            parameter("uselang", lang)
            parameter("format", "json")
            parameter("limit", "7")
        }
        if (resp.status != HttpStatusCode.OK) return null
        val root = json.parseToJsonElement(resp.bodyAsText()).jsonObject
        val items = root["search"] as? JsonArray ?: return null

        val lowerArtist = artist.lowercase()
        for (elem in items) {
            val obj = elem as? JsonObject ?: continue
            val id = obj["id"]?.jsonPrimitive?.content?.takeIf { it.startsWith("Q") } ?: continue
            val label = obj["label"]?.jsonPrimitive?.content.orEmpty()
            val desc = obj["description"]?.jsonPrimitive?.content.orEmpty().lowercase()
            if (desc.isBlank()) continue

            val labelMatches = label.equals(artist, ignoreCase = true) ||
                containsWholeTerm(label, lowerArtist)
            if (!labelMatches) continue

            if (NON_ARTIST_LEAD_MARKERS.any { desc.contains(it) }) continue
            if (WIKIDATA_ARTIST_DESC_MARKERS.any { desc.contains(it) }) {
                return id
            }
        }
        return null
    }

    private suspend fun fetchBestWikidataWikiLink(qid: String): Pair<String, String>? {
        return try {
            val resp: HttpResponse = client.get(WIKIDATA_API_URL) {
                header(HttpHeaders.UserAgent, WIKI_USER_AGENT)
                parameter("action", "wbgetentities")
                parameter("ids", qid)
                parameter("props", "sitelinks")
                parameter("format", "json")
            }
            if (resp.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(resp.bodyAsText()).jsonObject
            val entity = (root["entities"] as? JsonObject)?.get(qid) as? JsonObject ?: return null
            val sitelinks = entity["sitelinks"] as? JsonObject ?: return null

            fun titleFor(siteKey: String): String? =
                (sitelinks[siteKey] as? JsonObject)?.get("title")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }

            titleFor("ruwiki")?.let { return "ru" to it }
            titleFor("enwiki")?.let { return "en" to it }

            for ((siteKey, value) in sitelinks) {
                if (!WIKI_SITE_KEY_REGEX.matches(siteKey)) continue
                val lang = siteKey.removeSuffix("wiki")
                val pageTitle = (value as? JsonObject)?.get("title")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: continue
                return lang to pageTitle
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fetchWikiRestSummary(
        lang: String,
        pageTitle: String,
        subject: WikiSubject,
    ): TrackWikiSummary? {
        val encodedTitle = pageTitle.replace(' ', '_').encodeURLPathPart()
        var url = "https://$lang.wikipedia.org/api/rest_v1/page/summary/$encodedTitle"
        var summaryResp: HttpResponse = client.get(url) {
            header(HttpHeaders.UserAgent, WIKI_USER_AGENT)
        }
        // ApiSessionContext.client имеет followRedirects = false, поэтому обрабатываем 301/302 вручную
        if (summaryResp.status.value in 301..308) {
            val location = summaryResp.headers[HttpHeaders.Location]?.takeIf { it.isNotBlank() } ?: return null
            url = if (location.startsWith("http")) location else "https://$lang.wikipedia.org$location"
            summaryResp = client.get(url) {
                header(HttpHeaders.UserAgent, WIKI_USER_AGENT)
            }
        }
        if (summaryResp.status != HttpStatusCode.OK) return null
        val summaryObj = json.parseToJsonElement(summaryResp.bodyAsText()).jsonObject
        val pageType = summaryObj["type"]?.jsonPrimitive?.content.orEmpty()
        if (pageType == "disambiguation") return null

        val extract = summaryObj["extract"]?.jsonPrimitive?.content?.trim()
            ?.takeIf { it.length >= 40 } ?: return null
        val pageUrl = (summaryObj["content_urls"] as? JsonObject)
            ?.get("desktop")?.jsonObject
            ?.get("page")?.jsonPrimitive?.content

        return TrackWikiSummary(
            title = summaryObj["title"]?.jsonPrimitive?.content ?: pageTitle,
            extract = extract,
            sourceUrl = pageUrl,
            sourceName = if (lang == "ru") "Википедия" else "Wikipedia (${lang.uppercase()})",
            subject = subject,
        )
    }

    companion object {
        private const val YANDEX_EXTRA_TIMEOUT_MS = 2_500L
        private const val WIKI_TIMEOUT_MS = 4_000L
        private const val WIKIDATA_TIMEOUT_MS = 5_000L
        private const val WIKI_TRANSLATE_TIMEOUT_MS = 4_000L
        private const val WIKI_USER_AGENT = "YamSync/1.1.3 (https://github.com/yamsync/YamSync)"
        private const val WIKIDATA_API_URL = "https://www.wikidata.org/w/api.php"
        private val WIKI_SITE_KEY_REGEX = Regex("^[a-z]{2,3}wiki$")

        private fun JsonObject.nonBlankString(key: String): String? =
            (this[key] as? JsonPrimitive)?.content?.trim()?.takeIf { it.isNotBlank() && it != "null" }

        private fun JsonObject.intOrNull(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.longOrNull(key: String): Long? =
            (this[key] as? JsonPrimitive)?.longOrNull

        private fun JsonObject.booleanOrNull(key: String): Boolean? =
            (this[key] as? JsonPrimitive)?.booleanOrNull

        private fun parseLabelsArray(labelsArray: JsonArray?): List<String> =
            labelsArray.orEmpty().mapNotNull { elem ->
                when (elem) {
                    is JsonObject -> elem.nonBlankString("name")
                    is JsonPrimitive -> elem.content.trim().takeIf { it.isNotBlank() }
                    else -> null
                }
            }.distinct()

        private fun formatDisclaimerLabel(raw: String): String? {
            val clean = raw.trim()
            if (clean.isBlank()) return null
            return when (clean.lowercase()) {
                "explicit", "modal", "exclamationicon", "description", "information" -> null
                "foreignagent", "foreign_agent" -> "Есть пометка закона"
                "age18", "18plus", "18+" -> "18+"
                else -> clean
            }
        }

        fun parseYandexTrackMeta(trackObj: JsonObject): ParsedYandexTrackMeta {
            val artists = (trackObj["artists"] as? JsonArray).orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = obj.nonBlankString("name") ?: return@mapNotNull null
                val id = obj.longOrNull("id") ?: 0L
                FullArtistInfo(id = id, name = name, available = true)
            }

            val albumsArray = (trackObj["albums"] as? JsonArray).orEmpty()
            val firstAlbum = albumsArray.firstOrNull() as? JsonObject
            val primaryAlbumId = firstAlbum?.longOrNull("id")
            val otherAlbums = albumsArray.drop(1).mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = obj.longOrNull("id")?.takeIf { it > 0L } ?: return@mapNotNull null
                if (id == primaryAlbumId) return@mapNotNull null
                val title = obj.nonBlankString("title") ?: return@mapNotNull null
                TrackAlbumSummary(
                    id = id,
                    title = title,
                    year = obj.intOrNull("year"),
                    type = obj.nonBlankString("type"),
                    likesCount = obj.intOrNull("likesCount")?.takeIf { it > 0 },
                )
            }.distinctBy { it.id }

            val labelsFromAlbum = parseLabelsArray(firstAlbum?.get("labels") as? JsonArray)
            val majorName = (trackObj["major"] as? JsonObject)?.nonBlankString("name")
            val labels = (labelsFromAlbum + listOfNotNull(majorName)).distinct()

            val r128Obj = trackObj["r128"] as? JsonObject
            val r128 = if (r128Obj != null) {
                val i = (r128Obj["i"] as? JsonPrimitive)?.doubleOrNull
                val tp = (r128Obj["tp"] as? JsonPrimitive)?.doubleOrNull
                if (i != null && tp != null) TrackR128Info(i, tp) else null
            } else null

            val contentWarning = trackObj.nonBlankString("contentWarning").orEmpty()
            val trackPosObj = firstAlbum?.get("trackPosition") as? JsonObject

            val lyricsInfoObj = trackObj["lyricsInfo"] as? JsonObject
            val hasSyncedLyrics = lyricsInfoObj?.booleanOrNull("hasAvailableSyncLyrics")
            val hasTextLyrics = lyricsInfoObj?.booleanOrNull("hasAvailableTextLyrics")
            val lyricsAvailable = trackObj.booleanOrNull("lyricsAvailable")
                ?: if (lyricsInfoObj != null) (hasSyncedLyrics == true || hasTextLyrics == true) else null

            val disclaimers = (trackObj["disclaimers"] as? JsonArray).orEmpty().mapNotNull { elem ->
                when (elem) {
                    is JsonObject -> elem.nonBlankString("title")
                        ?: elem.nonBlankString("reason")
                        ?: elem.nonBlankString("type")?.let(::formatDisclaimerLabel)
                    is JsonPrimitive -> formatDisclaimerLabel(elem.content)
                    else -> null
                }
            }.distinct()

            val metaObj = trackObj["metaData"] as? JsonObject
            return ParsedYandexTrackMeta(
                title = trackObj.nonBlankString("title"),
                version = trackObj.nonBlankString("version"),
                artists = artists,
                coverUri = trackObj.nonBlankString("coverUri"),
                albumId = primaryAlbumId,
                albumTitle = firstAlbum?.nonBlankString("title"),
                albumYear = firstAlbum?.intOrNull("year"),
                albumType = firstAlbum?.nonBlankString("type"),
                albumLikesCount = firstAlbum?.intOrNull("likesCount")?.takeIf { it > 0 },
                releaseDate = firstAlbum?.nonBlankString("releaseDate")?.substringBefore("T")?.takeIf { it.isNotBlank() },
                genre = firstAlbum?.nonBlankString("genre"),
                trackPosition = trackPosObj?.intOrNull("index"),
                discNumber = trackPosObj?.intOrNull("volume")?.takeIf { it > 0 },
                albumTrackCount = firstAlbum?.intOrNull("trackCount")?.takeIf { it > 0 },
                otherAlbums = otherAlbums,
                labels = labels,
                isExplicit = contentWarning.equals("explicit", ignoreCase = true),
                lyricsAvailable = lyricsAvailable,
                hasSyncedLyrics = hasSyncedLyrics,
                trackSource = trackObj.nonBlankString("trackSource"),
                disclaimers = disclaimers,
                lyricist = metaObj?.nonBlankString("lyricist"),
                composer = metaObj?.nonBlankString("composer"),
                durationMs = trackObj.longOrNull("durationMs") ?: 0L,
                fileSizeBytes = trackObj.longOrNull("fileSize")?.takeIf { it > 0L },
                r128 = r128,
            )
        }

        fun parseYandexTrackSupplement(resultObj: JsonObject): ParsedTrackSupplement {
            val description = resultObj.nonBlankString("description")
            val videos = (resultObj["videos"] as? JsonArray).orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val provider = obj.nonBlankString("provider")
                val rawUrl = obj.nonBlankString("url")?.takeIf { it.startsWith("http") }
                val providerVideoId = obj.nonBlankString("providerVideoId")
                val url = rawUrl ?: if (provider.equals("youtube", ignoreCase = true) && providerVideoId != null) {
                    "https://www.youtube.com/watch?v=$providerVideoId"
                } else null
                url ?: return@mapNotNull null
                val title = obj.nonBlankString("title") ?: provider ?: "Видео"
                TrackVideoSummary(title = title, url = url, provider = provider)
            }.distinctBy { it.url }.take(6)

            val lyricsObj = resultObj["lyrics"] as? JsonObject
            val fullLyrics = lyricsObj?.nonBlankString("fullLyrics") ?: lyricsObj?.nonBlankString("lyrics")
            val hasLyrics = if (fullLyrics != null) true else null
            val hasSynced = if (fullLyrics != null) LrcParser.parse(fullLyrics).isNotEmpty() else null
            return ParsedTrackSupplement(
                description = description,
                videos = videos,
                hasLyrics = hasLyrics,
                hasSyncedLyrics = hasSynced,
            )
        }

        fun parseYandexArtistBriefInfo(
            resultObj: JsonObject,
            artistId: Long,
            fallbackArtistName: String,
        ): ParsedArtistBriefInfo {
            val artistObj = resultObj["artist"] as? JsonObject
            val resolvedName = artistObj?.nonBlankString("name") ?: fallbackArtistName
            val descObj = artistObj?.get("description") as? JsonObject
            val text = descObj?.nonBlankString("text")?.takeIf { it.length >= 40 }
            val uri = descObj?.nonBlankString("uri")?.takeIf { it.startsWith("http") }
            val description = if (text != null) {
                TrackWikiSummary(
                    title = resolvedName,
                    extract = text,
                    sourceUrl = uri,
                    sourceName = if (uri?.contains("wikipedia", ignoreCase = true) == true) "Яндекс / Википедия" else "Яндекс Музыка",
                    subject = WikiSubject.ARTIST,
                )
            } else null

            val similarArtists = (resultObj["similarArtists"] as? JsonArray).orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = obj.longOrNull("id")?.takeIf { it > 0L } ?: return@mapNotNull null
                val name = obj.nonBlankString("name") ?: return@mapNotNull null
                val coverUri = (obj["cover"] as? JsonObject)?.nonBlankString("uri")
                SimilarArtistSummary(id = id, name = name, coverUri = coverUri)
            }.take(8)

            val ratingsObj = resultObj["ratings"] as? JsonObject
            val statsObj = resultObj["stats"] as? JsonObject
            val countsObj = (resultObj["counts"] as? JsonObject) ?: (artistObj?.get("counts") as? JsonObject)
            val genres = (artistObj?.get("genres") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.content?.trim()?.takeIf(String::isNotBlank) }
                .distinct()
            val linksArray = (resultObj["links"] as? JsonArray) ?: (artistObj?.get("links") as? JsonArray)
            val links = linksArray.orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val href = obj.nonBlankString("href")?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                val type = obj.nonBlankString("type")
                val linkTitle = obj.nonBlankString("title") ?: type ?: return@mapNotNull null
                ArtistExternalLink(title = linkTitle, url = href, type = type)
            }.distinctBy { it.url }.take(6)

            val profile = if (resolvedName.isNotBlank()) {
                ArtistYandexProfile(
                    artistId = artistId,
                    name = resolvedName,
                    likesCount = ratingsObj?.intOrNull("likesCount")?.takeIf { it > 0 }
                        ?: artistObj?.intOrNull("likesCount")?.takeIf { it > 0 },
                    monthListeners = statsObj?.longOrNull("lastMonthListeners")?.takeIf { it > 0L },
                    monthListenersDelta = statsObj?.longOrNull("lastMonthListenersDelta"),
                    tracksCount = countsObj?.intOrNull("tracks")?.takeIf { it > 0 },
                    albumsCount = countsObj?.intOrNull("directAlbums")?.takeIf { it > 0 },
                    genres = genres,
                    links = links,
                ).takeIf { it.hasAnyInfo }
            } else null

            return ParsedArtistBriefInfo(
                description = description,
                similarArtists = similarArtists,
                profile = profile,
            )
        }

        private val WIKIDATA_ARTIST_DESC_MARKERS = listOf(
            "band", "musician", "singer", "rapper", "composer", "dj", "duo", "trio",
            "music group", "musical group", "rock group", "pop group", "vocalist", "producer", "songwriter",
            "группа", "музыкант", "певец", "певица", "исполнител", "рэпер", "композитор", "диджей", "коллектив", "дуэт",
        )

        private val SONG_KEYWORDS = listOf(
            "песн", "сингл", "композиц", "трек", "альбом", "музык",
            "song", "single", "track", "album", "recorded by", "released",
        )
        private val ARTIST_KEYWORDS = listOf(
            "музыкант", "группа", "рок-группа", "поп-группа", "коллектив", "дуэт", "трио", "проект",
            "певец", "певица", "исполнител", "рэпер", "композитор", "диджей", "вокалист", "продюсер",
            "musician", "band", "duo", "trio", "singer", "rapper", "composer", "dj", "songwriter",
            "producer", "vocalist", "music group", "musical group", "recording artist",
        )
        private val NON_ARTIST_LEAD_MARKERS = listOf(
            "студийный альбом", "концертный альбом", "дебютный альбом", "мини-альбом",
            "сборник ", "— альбом", "- альбом", "альбом американского", "альбом британского",
            "альбом российского", "альбом группы", "— песня", "- песня", "— сингл", "- сингл",
            "— композиция", "саундтрек", "— фильм", "— роман", "— книга", "— сериал", "видеоигра",
            "studio album", "live album", "debut album", "compilation album", "greatest hits album",
            "album by", "song by", "single by", "extended play", "ep by", "soundtrack album",
            "is a song", "is a single", "is an album", "is a studio album", "is the debut",
            "is a film", "is a novel", "is a book", "video game",
        )

        /**
         * Проверяет, что статья действительно относится к искомой песне или исполнителю,
         * а не является случайным музыкантом или чужим альбомом/фильмом с тем же названием.
         */
        fun isWikiSummaryRelevant(
            summary: TrackWikiSummary,
            expectedTitle: String,
            artistHint: String,
            subject: WikiSubject,
        ): Boolean {
            val lowerExtract = summary.extract.lowercase()
            val cleanArtist = artistHint.trim()
            val cleanExpected = expectedTitle.trim()

            return when (subject) {
                WikiSubject.SONG -> {
                    val hasMusicKeyword = SONG_KEYWORDS.any { lowerExtract.contains(it) }
                    val hasArtist = cleanArtist.length >= 2 &&
                        (containsWholeTerm(summary.extract, cleanArtist) || containsWholeTerm(summary.title, cleanArtist))
                    val hasSongTitle = cleanExpected.length >= 2 &&
                        (containsWholeTerm(summary.title, cleanExpected) || containsWholeTerm(summary.extract, cleanExpected))
                    hasMusicKeyword && hasArtist && hasSongTitle
                }
                WikiSubject.ARTIST -> {
                    // Смотрим на начало выдержки (определение сущности в Википедии),
                    // не обрезая по «. », т.к. в русских статьях часто есть «англ. », «род. » и т.п.
                    val leadText = lowerExtract.take(240)
                    if (NON_ARTIST_LEAD_MARKERS.any { leadText.contains(it) }) {
                        return false
                    }
                    val hasArtistKeyword = ARTIST_KEYWORDS.any { leadText.contains(it) }
                    val matchesArtist = cleanArtist.length >= 2 &&
                        (containsWholeTerm(summary.title, cleanArtist) || containsWholeTerm(summary.extract, cleanArtist))
                    hasArtistKeyword && matchesArtist
                }
            }
        }

        /**
         * Проверяет вхождение [term] в [text] по границам слов (без ложных срабатываний на подстроки).
         */
        fun containsWholeTerm(text: String, term: String): Boolean {
            val needle = term.trim()
            if (needle.isEmpty() || text.length < needle.length) return false
            var startIndex = 0
            while (startIndex <= text.length - needle.length) {
                val idx = text.indexOf(needle, startIndex, ignoreCase = true)
                if (idx < 0) return false
                val beforeOk = idx == 0 || !text[idx - 1].isLetterOrDigit()
                val endIdx = idx + needle.length
                val afterOk = endIdx == text.length || !text[endIdx].isLetterOrDigit()
                if (beforeOk && afterOk) return true
                startIndex = idx + 1
            }
            return false
        }
    }
}
