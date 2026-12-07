package io.github.audiz.api

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.LrcParser
import io.github.audiz.models.TrackExtendedInfo
import io.github.audiz.models.TrackR128Info
import io.github.audiz.models.TrackWikiSummary
import io.github.audiz.models.WikiSubject
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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

        val yandexArtistBioDeferred = async {
            if (primaryArtistId != null && context.getAuthHeader() != null) {
                fetchYandexArtistDescription(primaryArtistId, primaryArtistName)
            } else null
        }

        val songWikiDeferred = async {
            if (title.isNotBlank() && primaryArtistName.isNotBlank()) {
                withTimeoutOrNull(WIKI_TIMEOUT_MS) {
                    fetchSongWikiSummary(title = title, artist = primaryArtistName)
                }
            } else null
        }

        val musicBrainzWikiDeferred = async {
            if (title.isNotBlank() && primaryArtistName.isNotBlank()) {
                withTimeoutOrNull(MUSICBRAINZ_TIMEOUT_MS) {
                    fetchArtistWikiViaMusicBrainz(title = title, artist = primaryArtistName)
                }
            } else null
        }

        val yandexTrack = yandexTrackDeferred.await()
        val yandexArtistBio = yandexArtistBioDeferred.await()
        val songWiki = songWikiDeferred.await()

        // Приоритет справки:
        // 1) статья о песне в Википедии,
        // 2) биография артиста из Яндекс brief-info,
        // 3) точный артист через MusicBrainz → Wikidata → Wikipedia (любой язык),
        // 4) прямой поиск артиста в Википедии как fallback.
        val rawWiki: TrackWikiSummary? = if (songWiki != null) {
            musicBrainzWikiDeferred.cancel()
            songWiki
        } else if (yandexArtistBio != null) {
            musicBrainzWikiDeferred.cancel()
            yandexArtistBio
        } else {
            musicBrainzWikiDeferred.await()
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
            releaseDate = yandexTrack?.releaseDate,
            genre = yandexTrack?.genre,
            trackPosition = yandexTrack?.trackPosition,
            albumTrackCount = yandexTrack?.albumTrackCount,
            labels = yandexTrack?.labels.orEmpty(),
            isExplicit = yandexTrack?.isExplicit == true,
            durationMs = yandexTrack?.durationMs?.takeIf { it > 0L } ?: durationMs,
            bitrate = bitrate,
            fileSizeBytes = yandexTrack?.fileSizeBytes,
            r128 = yandexTrack?.r128,
            localFilePath = localFilePath,
            playlists = playlists,
            wikiSummary = finalWiki,
        )
    }

    private data class ParsedYandexTrackMeta(
        val title: String? = null,
        val version: String? = null,
        val artists: List<FullArtistInfo> = emptyList(),
        val coverUri: String? = null,
        val albumId: Long? = null,
        val albumTitle: String? = null,
        val albumYear: Int? = null,
        val releaseDate: String? = null,
        val genre: String? = null,
        val trackPosition: Int? = null,
        val albumTrackCount: Int? = null,
        val labels: List<String> = emptyList(),
        val isExplicit: Boolean = false,
        val durationMs: Long = 0L,
        val fileSizeBytes: Long? = null,
        val r128: TrackR128Info? = null,
    )

    private suspend fun fetchYandexTrackJson(trackId: String): ParsedYandexTrackMeta? {
        return try {
            val response: HttpResponse = client.get("${ApiUrls.TRACKS_URL}/$trackId") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val resultArray = root["result"] as? JsonArray ?: return null
            val trackObj = resultArray.firstOrNull()?.jsonObject ?: return null

            val artists = (trackObj["artists"] as? JsonArray).orEmpty().mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.longOrNull ?: 0L
                FullArtistInfo(id = id, name = name, available = true)
            }

            val firstAlbum = (trackObj["albums"] as? JsonArray)?.firstOrNull() as? JsonObject
            val labelsFromAlbum = (firstAlbum?.get("labels") as? JsonArray).orEmpty().mapNotNull { elem ->
                when (elem) {
                    is JsonObject -> elem["name"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
                    else -> elem.jsonPrimitive.content.trim().takeIf { it.isNotBlank() }
                }
            }
            val majorName = (trackObj["major"] as? JsonObject)
                ?.get("name")?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() }
            val labels = (labelsFromAlbum + listOfNotNull(majorName)).distinct()

            val r128Obj = trackObj["r128"] as? JsonObject
            val r128 = if (r128Obj != null) {
                val i = r128Obj["i"]?.jsonPrimitive?.doubleOrNull
                val tp = r128Obj["tp"]?.jsonPrimitive?.doubleOrNull
                if (i != null && tp != null) TrackR128Info(i, tp) else null
            } else null

            val contentWarning = trackObj["contentWarning"]?.jsonPrimitive?.content.orEmpty()
            val trackPosObj = firstAlbum?.get("trackPosition") as? JsonObject

            ParsedYandexTrackMeta(
                title = trackObj["title"]?.jsonPrimitive?.content,
                version = trackObj["version"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotBlank() },
                artists = artists,
                coverUri = trackObj["coverUri"]?.jsonPrimitive?.content,
                albumId = firstAlbum?.get("id")?.jsonPrimitive?.longOrNull,
                albumTitle = firstAlbum?.get("title")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                albumYear = firstAlbum?.get("year")?.jsonPrimitive?.intOrNull,
                releaseDate = firstAlbum?.get("releaseDate")?.jsonPrimitive?.content?.substringBefore("T")?.takeIf { it.isNotBlank() },
                genre = firstAlbum?.get("genre")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                trackPosition = trackPosObj?.get("index")?.jsonPrimitive?.intOrNull,
                albumTrackCount = firstAlbum?.get("trackCount")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 },
                labels = labels,
                isExplicit = contentWarning.equals("explicit", ignoreCase = true),
                durationMs = trackObj["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                fileSizeBytes = trackObj["fileSize"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0L },
                r128 = r128,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.w("TrackInfoClient", "Ошибка загрузки метаданных трека ($trackId): ${e.message}")
            null
        }
    }

    private suspend fun fetchYandexArtistDescription(artistId: Long, artistName: String): TrackWikiSummary? {
        return try {
            val response: HttpResponse = client.get("https://api.music.yandex.ru/artists/$artistId/brief-info") {
                applyAuthHeaders()
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val resultObj = root["result"] as? JsonObject ?: return null
            val artistObj = resultObj["artist"] as? JsonObject ?: return null
            val descObj = artistObj["description"] as? JsonObject ?: return null
            val text = descObj["text"]?.jsonPrimitive?.content?.trim()?.takeIf { it.length >= 40 } ?: return null
            val uri = descObj["uri"]?.jsonPrimitive?.content?.trim()?.takeIf { it.startsWith("http") }

            TrackWikiSummary(
                title = artistObj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: artistName,
                extract = text,
                sourceUrl = uri,
                sourceName = if (uri?.contains("wikipedia", ignoreCase = true) == true) "Яндекс / Википедия" else "Яндекс Музыка",
                subject = WikiSubject.ARTIST,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "Не удалось загрузить brief-info артиста $artistId: ${e.message}")
            null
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

    private suspend fun getMusicBrainzWithRetry(
        url: String,
        params: Map<String, String>,
    ): HttpResponse? {
        repeat(2) { attempt ->
            val resp: HttpResponse = client.get(url) {
                header(HttpHeaders.UserAgent, WIKI_USER_AGENT)
                header(HttpHeaders.Accept, "application/json")
                for ((k, v) in params) {
                    parameter(k, v)
                }
            }
            if (resp.status == HttpStatusCode.OK) return resp
            if (resp.status == HttpStatusCode.ServiceUnavailable && attempt == 0) {
                delay(1_200L)
            } else {
                CoreLogger.d("TrackInfoClient", "MusicBrainz $url вернул ${resp.status}")
                return null
            }
        }
        return null
    }

    /**
     * Точная идентификация артиста по паре (трек + артист) через MusicBrainz → Wikidata → Wikipedia.
     * Исключает путаницу с тёзками и одноимёнными альбомами (например, группа Kind of Blue vs альбом Майлза Дэвиса)
     * и находит статьи даже на других языках (de/fr/ja/pl и др.) с последующим переводом.
     */
    private suspend fun fetchArtistWikiViaMusicBrainz(title: String, artist: String): TrackWikiSummary? {
        return try {
            val escapedTitle = title
                .substringBefore("(")
                .substringBefore("[")
                .replace("\"", "")
                .trim()
                .ifBlank { title.replace("\"", "").trim() }
            val escapedArtist = artist.replace("\"", "").trim()
            val query = "recording:\"$escapedTitle\" AND artist:\"$escapedArtist\""
            val recResp = getMusicBrainzWithRetry(
                MUSICBRAINZ_RECORDING_URL,
                mapOf("query" to query, "fmt" to "json", "limit" to "3"),
            ) ?: return null
            val recRoot = json.parseToJsonElement(recResp.bodyAsText()).jsonObject
            val recordings = recRoot["recordings"] as? JsonArray ?: return null
            val bestRecording = recordings.firstOrNull() as? JsonObject ?: return null
            val score = bestRecording["score"]?.jsonPrimitive?.intOrNull ?: 0
            if (score < 70) return null

            val artistCredits = bestRecording["artist-credit"] as? JsonArray ?: return null
            val matchedArtistObj = artistCredits.mapNotNull { (it as? JsonObject)?.get("artist") as? JsonObject }
                .firstOrNull { obj ->
                    val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                    name.equals(escapedArtist, ignoreCase = true) || containsWholeTerm(name, escapedArtist)
                }
                ?: (artistCredits.firstOrNull() as? JsonObject)?.get("artist") as? JsonObject
                ?: return null

            val mbid = matchedArtistObj["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return null

            // MusicBrainz ограничивает частоту до 1 запроса в секунду с одного клиента
            delay(1_150L)

            val artistResp = getMusicBrainzWithRetry(
                "$MUSICBRAINZ_ARTIST_URL/$mbid",
                mapOf("inc" to "url-rels", "fmt" to "json"),
            ) ?: return null
            val artistRoot = json.parseToJsonElement(artistResp.bodyAsText()).jsonObject
            val relations = artistRoot["relations"] as? JsonArray ?: return null

            val wikidataUrl = relations.mapNotNull { it as? JsonObject }
                .firstOrNull { it["type"]?.jsonPrimitive?.content == "wikidata" }
                ?.get("url")?.jsonObject
                ?.get("resource")?.jsonPrimitive?.content
                ?: return null
            val qid = wikidataUrl.substringAfterLast('/').takeIf { it.startsWith("Q") } ?: return null

            val (wikiLang, wikiTitle) = fetchBestWikidataWikiLink(qid) ?: return null
            fetchWikiRestSummary(wikiLang, wikiTitle, WikiSubject.ARTIST)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("TrackInfoClient", "MusicBrainz/Wikidata lookup ошибка: ${e.message}")
            null
        }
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
        private const val WIKI_TIMEOUT_MS = 4_000L
        private const val MUSICBRAINZ_TIMEOUT_MS = 10_000L
        private const val WIKI_TRANSLATE_TIMEOUT_MS = 4_000L
        private const val WIKI_USER_AGENT = "YamSync/1.1.3 (https://github.com/yamsync/YamSync)"
        private const val MUSICBRAINZ_RECORDING_URL = "https://musicbrainz.org/ws/2/recording/"
        private const val MUSICBRAINZ_ARTIST_URL = "https://musicbrainz.org/ws/2/artist"
        private const val WIKIDATA_API_URL = "https://www.wikidata.org/w/api.php"
        private val WIKI_SITE_KEY_REGEX = Regex("^[a-z]{2,3}wiki$")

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
