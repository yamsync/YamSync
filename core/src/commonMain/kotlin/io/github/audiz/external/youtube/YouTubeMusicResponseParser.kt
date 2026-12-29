package io.github.audiz.external.youtube

import io.github.audiz.external.makeYouTubeArtistId
import io.github.audiz.external.makeYouTubeBrowseId
import io.github.audiz.external.makeYouTubeTrackId
import io.github.audiz.models.ArtistInfo
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.SearchResults
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TypedResult
import io.github.audiz.models.YouTubeArtistReleasesResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

internal data class YouTubeParsedSearchItems(
    val artists: List<ArtistInfo> = emptyList(),
    val collections: List<PlaylistInfo> = emptyList(),
    val tracks: List<TrackInfo> = emptyList(),
)

internal data class YouTubeParsedArtistBrowse(
    val topSongsBrowseId: String?,
    val tracks: List<TrackInfo>,
)

internal object YouTubeMusicResponseParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val TOPIC_SUFFIX_REGEX = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)
    private val HTML_TITLE_REGEX = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val HTML_TAG_REGEX = Regex("""<[^>]+>""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val RELEASE_YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val YEAR_ONLY_REGEX = Regex("""\d{4}""")
    private val THUMBNAIL_SIZE_REGEX = Regex("""=w\d+-h\d+[^&]*""")

    private val TYPE_LABELS = setOf(
        "song", "track", "video", "music video", "audio", "album", "single", "ep",
        "playlist", "artist", "podcast", "episode",
        "песня", "композиция", "трек", "видео", "клип", "музыкальное видео", "аудио",
        "альбом", "сингл", "плейлист", "исполнитель", "подкаст", "выпуск", "эпизод",
    )

    private data class SubtitleMeta(
        val artists: List<TrackArtistInfo>,
        val albumTitle: String?,
        val durationMs: Long,
        val hasTrustedArtistPage: Boolean = false,
        val wasTopic: Boolean = false,
    )

    fun extractHttpErrorDetail(bodyText: String): String? {
        val trimmed = bodyText.trim()
        if (trimmed.isEmpty()) return null
        val jsonDetail = try {
            val errObj = json.parseToJsonElement(trimmed).jsonObject["error"]?.jsonObject
            if (errObj != null) {
                val status = errObj["status"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val message = errObj["message"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                listOf(status, message).filter { it.isNotEmpty() }.joinToString(": ").take(140).ifBlank { null }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
        if (jsonDetail != null) return jsonDetail
        val htmlTitle = HTML_TITLE_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        if (htmlTitle != null) return htmlTitle.take(120)
        return trimmed
            .replace(HTML_TAG_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
            .take(120)
            .ifBlank { null }
    }

    fun extractTopLevelKeysPreview(bodyText: String): String = runCatching {
        json.parseToJsonElement(bodyText).jsonObject.keys.take(5).joinToString(",")
    }.getOrDefault("non-json")

    fun parseRadioResponse(
        bodyText: String,
        seedVideoId: String = "",
        limit: Int = 25,
        onVisitorData: (String) -> Unit = {},
    ): List<FullTrackInfo> {
        val root = json.parseToJsonElement(bodyText).jsonObject
        captureVisitorData(root, onVisitorData)
        val collected = mutableListOf<FullTrackInfo>()
        val seenIds = HashSet<String>()
        if (seedVideoId.isNotBlank()) seenIds.add(seedVideoId)

        fun collectFromElement(element: JsonElement) {
            if (collected.size >= limit) return
            when (element) {
                is JsonObject -> {
                    element["playlistPanelVideoRenderer"]?.jsonObject?.let { renderer ->
                        parseRadioPanelTrack(renderer)?.let { track ->
                            val rawVid = track.id.removePrefix("yt:")
                            if (seenIds.add(rawVid)) {
                                collected.add(track)
                            }
                        }
                    }
                    for ((key, value) in element) {
                        if (key != "playlistPanelVideoRenderer") {
                            collectFromElement(value)
                        }
                    }
                }
                is JsonArray -> {
                    for (item in element) {
                        collectFromElement(item)
                        if (collected.size >= limit) break
                    }
                }
                else -> Unit
            }
        }

        collectFromElement(root)
        return collected.take(limit)
    }

    fun parseSearchResponse(
        rawJson: String,
        limit: Int = 25,
        onVisitorData: (String) -> Unit = {},
    ): List<TrackInfo> {
        val parsed = parseSearchSectionItems(rawJson, onVisitorData)
        return parsed.tracks.take(limit)
    }

    fun parseSearchCatalog(
        generalJson: String,
        songsJson: String?,
        query: String,
        limit: Int = 35,
        onVisitorData: (String) -> Unit = {},
    ): SearchResults {
        val general = parseSearchSectionItems(generalJson, onVisitorData)
        val songs = songsJson?.let { runCatching { parseSearchSectionItems(it, onVisitorData) }.getOrNull() }

        val resultItems = mutableListOf<TypedResult>()
        val seenArtistIds = HashSet<String>()
        val seenBrowseIds = HashSet<String>()
        val seenTrackIds = HashSet<String>()

        var artistCount = 0
        for (artist in general.artists) {
            if (artistCount >= 3) break
            if (seenArtistIds.add(artist.id)) {
                resultItems.add(TypedResult(type = "artist", artist = artist))
                artistCount++
            }
        }

        var collectionCount = 0
        for (collection in general.collections) {
            if (collectionCount >= 4) break
            val key = collection.playlistUuid ?: collection.title
            if (seenBrowseIds.add(key)) {
                resultItems.add(TypedResult(type = "playlist", playlist = collection))
                collectionCount++
            }
        }

        // Songs-filtered results provide clean track metadata (artist + album + duration) when searching by band name.
        val mergedTracks = buildList {
            if (songs != null) addAll(songs.tracks)
            addAll(general.tracks)
        }
        val trackLimit = (limit - resultItems.size).coerceAtLeast(15)
        var addedTracks = 0
        for (track in mergedTracks) {
            if (addedTracks >= trackLimit) break
            if (seenTrackIds.add(track.id)) {
                resultItems.add(TypedResult(type = "track", track = track))
                addedTracks++
            }
        }

        return SearchResults(query = query, items = resultItems)
    }

    fun parseArtistReleases(
        rawJson: String,
        artistBrowseId: String,
        artistName: String,
        minYear: Int,
        onVisitorData: (String) -> Unit = {},
    ): YouTubeArtistReleasesResult {
        val root = json.parseToJsonElement(rawJson).jsonObject
        captureVisitorData(root, onVisitorData)
        val releases = ArrayList<NewReleaseAlbum>()
        val seenReleaseIds = HashSet<String>()
        val similarArtists = ArrayList<Pair<String, String>>()
        val seenSimilarIds = HashSet<String>()

        fun walkShelves(element: JsonElement) {
            when (element) {
                is JsonObject -> {
                    val shelf = element["musicCarouselShelfRenderer"] as? JsonObject
                    if (shelf != null) {
                        val headerRuns = shelf["header"]?.jsonObject
                            ?.get("musicCarouselShelfBasicHeaderRenderer")?.jsonObject
                            ?.get("title")?.jsonObject
                            ?.get("runs") as? JsonArray
                        val headerTitle = headerRuns?.joinToString("") {
                            it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        }.orEmpty().lowercase()

                        val contents = shelf["contents"] as? JsonArray ?: JsonArray(emptyList())
                        val isReleaseShelf = ("альбом" in headerTitle || "album" in headerTitle ||
                            "сингл" in headerTitle || "single" in headerTitle ||
                            "выпуск" in headerTitle || "ep" in headerTitle) &&
                            "видео" !in headerTitle && "video" !in headerTitle &&
                            "плейлист" !in headerTitle && "playlist" !in headerTitle &&
                            "подкаст" !in headerTitle && "podcast" !in headerTitle &&
                            "встречается" !in headerTitle && "featured" !in headerTitle
                        val isSimilarShelf = "похож" in headerTitle ||
                            "fans might also like" in headerTitle ||
                            "related" in headerTitle

                        if (isReleaseShelf) {
                            val defaultType = if ("сингл" in headerTitle || "single" in headerTitle) "single" else "album"
                            for (item in contents) {
                                val twoRow = item.jsonObject["musicTwoRowItemRenderer"] as? JsonObject ?: continue
                                val title = (twoRow["title"]?.jsonObject?.get("runs") as? JsonArray)
                                    ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                                    ?.trim()
                                    .orEmpty()
                                val browseId = twoRow["navigationEndpoint"]?.jsonObject
                                    ?.get("browseEndpoint")?.jsonObject
                                    ?.get("browseId")?.jsonPrimitive?.contentOrNull
                                    .orEmpty()
                                if (title.isBlank() || !browseId.startsWith("MPREb_") || !seenReleaseIds.add(browseId)) {
                                    continue
                                }
                                val subtitle = (twoRow["subtitle"]?.jsonObject?.get("runs") as? JsonArray)
                                    ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                                    .orEmpty()
                                val year = RELEASE_YEAR_REGEX.find(subtitle)?.value?.toIntOrNull()
                                if (year == null || year < minYear) continue
                                val subLower = subtitle.lowercase()
                                val releaseType = when {
                                    "сингл" in subLower || "single" in subLower -> "single"
                                    "ep" in subLower -> "ep"
                                    else -> defaultType
                                }
                                val cover = extractBestThumbnail(twoRow["thumbnailRenderer"]?.jsonObject)
                                val stableNegativeId = -(abs(browseId.hashCode().toLong()).coerceAtLeast(1L))
                                releases.add(
                                    NewReleaseAlbum(
                                        id = stableNegativeId,
                                        title = title,
                                        artists = listOf(artistName),
                                        coverUri = cover,
                                        year = year,
                                        type = releaseType,
                                        externalBrowseId = makeYouTubeBrowseId(browseId),
                                    )
                                )
                            }
                        } else if (isSimilarShelf) {
                            for (item in contents) {
                                val twoRow = item.jsonObject["musicTwoRowItemRenderer"] as? JsonObject ?: continue
                                val simName = (twoRow["title"]?.jsonObject?.get("runs") as? JsonArray)
                                    ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                                    ?.trim()
                                    .orEmpty()
                                val simBrowseId = twoRow["navigationEndpoint"]?.jsonObject
                                    ?.get("browseEndpoint")?.jsonObject
                                    ?.get("browseId")?.jsonPrimitive?.contentOrNull
                                    .orEmpty()
                                if (simName.isNotBlank() && simBrowseId.startsWith("UC") && seenSimilarIds.add(simBrowseId)) {
                                    similarArtists.add(simName to simBrowseId)
                                }
                            }
                        }
                    }
                    for ((_, value) in element) {
                        walkShelves(value)
                    }
                }
                is JsonArray -> {
                    for (item in element) {
                        walkShelves(item)
                    }
                }
                else -> Unit
            }
        }

        walkShelves(root)
        return YouTubeArtistReleasesResult(
            artistBrowseId = artistBrowseId,
            artistName = artistName,
            releases = releases,
            similarArtists = similarArtists,
        )
    }

    fun parseSearchSectionItems(
        rawJson: String,
        onVisitorData: (String) -> Unit = {},
    ): YouTubeParsedSearchItems {
        val root = json.parseToJsonElement(rawJson).jsonObject
        captureVisitorData(root, onVisitorData)
        val tabs = root["contents"]?.jsonObject
            ?.get("tabbedSearchResultsRenderer")?.jsonObject
            ?.get("tabs")?.jsonArray
            ?: return YouTubeParsedSearchItems()

        val artists = mutableListOf<ArtistInfo>()
        val collections = mutableListOf<PlaylistInfo>()
        val tracks = mutableListOf<TrackInfo>()
        val seenArtistIds = HashSet<String>()
        val seenCollectionIds = HashSet<String>()
        val seenVideoIds = HashSet<String>()

        for (tab in tabs) {
            val sectionContents = tab.jsonObject["tabRenderer"]?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("sectionListRenderer")?.jsonObject
                ?.get("contents")?.jsonArray
                ?: continue

            for (section in sectionContents) {
                val obj = section.jsonObject
                obj["musicCardShelfRenderer"]?.jsonObject?.let { card ->
                    val cardArtist = parseCardShelfArtist(card)
                    if (cardArtist != null && seenArtistIds.add(cardArtist.id)) {
                        artists.add(cardArtist)
                    } else {
                        parseCardShelfCollection(card)?.let { collection ->
                            val key = collection.playlistUuid ?: collection.title
                            if (seenCollectionIds.add(key)) collections.add(collection)
                        }
                        parseCardShelfTrack(card)?.let { track ->
                            if (seenVideoIds.add(track.id)) tracks.add(track)
                        }
                    }
                    val fallbackArtistName = cardArtist?.name
                    card["contents"]?.jsonArray?.forEach { nested ->
                        nested.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject?.let { item ->
                            parseResponsiveTrack(item, fallbackArtistName = fallbackArtistName)?.let { track ->
                                if (seenVideoIds.add(track.id)) tracks.add(track)
                            }
                        }
                    }
                }
                obj["musicShelfRenderer"]?.jsonObject
                    ?.get("contents")?.jsonArray
                    ?.forEach { itemWrapper ->
                        itemWrapper.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject?.let { item ->
                            classifyResponsiveItem(
                                item = item,
                                artists = artists,
                                collections = collections,
                                tracks = tracks,
                                seenArtistIds = seenArtistIds,
                                seenCollectionIds = seenCollectionIds,
                                seenVideoIds = seenVideoIds,
                            )
                        }
                    }
                obj["itemSectionRenderer"]?.jsonObject
                    ?.get("contents")?.jsonArray
                    ?.forEach { itemWrapper ->
                        itemWrapper.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject?.let { item ->
                            classifyResponsiveItem(
                                item = item,
                                artists = artists,
                                collections = collections,
                                tracks = tracks,
                                seenArtistIds = seenArtistIds,
                                seenCollectionIds = seenCollectionIds,
                                seenVideoIds = seenVideoIds,
                            )
                        }
                    }
            }
        }

        return YouTubeParsedSearchItems(
            artists = artists,
            collections = collections,
            tracks = tracks,
        )
    }

    fun parseArtistBrowse(
        rawJson: String,
        onVisitorData: (String) -> Unit = {},
    ): YouTubeParsedArtistBrowse {
        val root = json.parseToJsonElement(rawJson).jsonObject
        captureVisitorData(root, onVisitorData)
        val artistName = (root["header"]?.jsonObject?.get("musicImmersiveHeaderRenderer")?.jsonObject
            ?: root["header"]?.jsonObject?.get("musicVisualHeaderRenderer")?.jsonObject
            ?: root["header"]?.jsonObject?.get("musicHeaderRenderer")?.jsonObject)
            ?.get("title")?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val sections = root["contents"]?.jsonObject
            ?.get("singleColumnBrowseResultsRenderer")?.jsonObject
            ?.get("tabs")?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("tabRenderer")?.jsonObject
            ?.get("content")?.jsonObject
            ?.get("sectionListRenderer")?.jsonObject
            ?.get("contents")?.jsonArray
            ?: return YouTubeParsedArtistBrowse(topSongsBrowseId = null, tracks = emptyList())

        var topSongsBrowseId: String? = null
        val tracks = mutableListOf<TrackInfo>()
        val seenVideoIds = HashSet<String>()

        for (section in sections) {
            val shelf = section.jsonObject["musicShelfRenderer"]?.jsonObject ?: continue
            val bottomBrowseId = shelf["bottomEndpoint"]?.jsonObject
                ?.get("browseEndpoint")?.jsonObject
                ?.get("browseId")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.startsWith("VL") || it.startsWith("PL") }
            if (topSongsBrowseId == null && bottomBrowseId != null) {
                topSongsBrowseId = bottomBrowseId
            }
            shelf["contents"]?.jsonArray?.forEach { itemWrapper ->
                itemWrapper.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject?.let { item ->
                    parseResponsiveTrack(item, fallbackArtistName = artistName)?.let { track ->
                        if (seenVideoIds.add(track.id)) tracks.add(track)
                    }
                }
            }
        }

        return YouTubeParsedArtistBrowse(topSongsBrowseId = topSongsBrowseId, tracks = tracks)
    }

    fun parseBrowseTracks(
        rawJson: String,
        onVisitorData: (String) -> Unit = {},
    ): List<TrackInfo> {
        val root = json.parseToJsonElement(rawJson).jsonObject
        captureVisitorData(root, onVisitorData)
        val twoCol = root["contents"]?.jsonObject?.get("twoColumnBrowseResultsRenderer")?.jsonObject
        val primarySections = twoCol
            ?.get("tabs")?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("tabRenderer")?.jsonObject
            ?.get("content")?.jsonObject
            ?.get("sectionListRenderer")?.jsonObject
            ?.get("contents")?.jsonArray

        val headerObj = primarySections?.firstOrNull()?.jsonObject
            ?.get("musicResponsiveHeaderRenderer")?.jsonObject
            ?: root["header"]?.jsonObject?.get("musicDetailHeaderRenderer")?.jsonObject

        val headerTitle = headerObj?.get("title")?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val headerSubtitle = headerObj?.get("subtitle")?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            .orEmpty()
            .lowercase()
        val isAlbumHeader = headerSubtitle.startsWith("альбом") ||
            headerSubtitle.startsWith("album") ||
            headerSubtitle.startsWith("сингл") ||
            headerSubtitle.startsWith("single") ||
            headerSubtitle.startsWith("ep")
        val fallbackAlbumTitle = if (isAlbumHeader) headerTitle else null
        val fallbackArtistName = headerObj?.get("straplineTextOne")?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val fallbackCoverUri = extractBestThumbnail(headerObj?.get("thumbnail")?.jsonObject)

        val secondarySections = twoCol
            ?.get("secondaryContents")?.jsonObject
            ?.get("sectionListRenderer")?.jsonObject
            ?.get("contents")?.jsonArray
            ?: root["contents"]?.jsonObject
                ?.get("singleColumnBrowseResultsRenderer")?.jsonObject
                ?.get("tabs")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("tabRenderer")?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("sectionListRenderer")?.jsonObject
                ?.get("contents")?.jsonArray
            ?: return emptyList()

        val tracks = mutableListOf<TrackInfo>()
        val seenVideoIds = HashSet<String>()
        for (section in secondarySections) {
            val obj = section.jsonObject
            val shelf = obj["musicPlaylistShelfRenderer"]?.jsonObject
                ?: obj["musicShelfRenderer"]?.jsonObject
                ?: continue
            shelf["contents"]?.jsonArray?.forEach { itemWrapper ->
                itemWrapper.jsonObject["musicResponsiveListItemRenderer"]?.jsonObject?.let { item ->
                    parseResponsiveTrack(
                        item = item,
                        fallbackArtistName = fallbackArtistName,
                        fallbackAlbumTitle = fallbackAlbumTitle,
                        fallbackCoverUri = fallbackCoverUri,
                    )?.let { track ->
                        if (seenVideoIds.add(track.id)) tracks.add(track)
                    }
                }
            }
        }
        return tracks
    }

    fun parseDurationMs(text: String): Long {
        val parts = text.trim().split(':')
        if (parts.size !in 2..3) return 0L
        val nums = parts.map { it.toLongOrNull() ?: return 0L }
        val seconds = if (nums.size == 2) {
            nums[0] * 60L + nums[1]
        } else {
            nums[0] * 3600L + nums[1] * 60L + nums[2]
        }
        return seconds * 1000L
    }

    fun upscaleThumbnailUrl(url: String): String {
        if ("googleusercontent.com" in url && "=w" in url) {
            return url.replace(THUMBNAIL_SIZE_REGEX, "=w600-h600-l90-rj")
        }
        return url
    }

    private fun captureVisitorData(root: JsonObject, onVisitorData: (String) -> Unit) {
        root["responseContext"]?.jsonObject
            ?.get("visitorData")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }
            ?.let(onVisitorData)
    }

    private fun parseRadioPanelTrack(renderer: JsonObject): FullTrackInfo? {
        val videoId = renderer["videoId"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val titleObj = renderer["title"]?.jsonObject
        val title = (titleObj?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?: titleObj?.get("simpleText")?.jsonPrimitive?.contentOrNull)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val bylineRuns = renderer["longBylineText"]?.jsonObject?.get("runs")?.jsonArray
            ?: renderer["shortBylineText"]?.jsonObject?.get("runs")?.jsonArray
        val meta = extractSubtitleMeta(bylineRuns)
        val lengthObj = renderer["lengthText"]?.jsonObject
        val lengthText = lengthObj?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?: lengthObj?.get("simpleText")?.jsonPrimitive?.contentOrNull
        val lengthDuration = lengthText?.let(::parseDurationMs) ?: 0L
        val durationMs = if (meta.durationMs > 0L) meta.durationMs else lengthDuration

        val thumbnails = renderer["thumbnail"]?.jsonObject?.get("thumbnails")?.jsonArray
            ?: renderer["thumbnail"]?.jsonObject
                ?.get("musicThumbnailRenderer")?.jsonObject
                ?.get("thumbnail")?.jsonObject
                ?.get("thumbnails")?.jsonArray
        val coverUri = thumbnails
            ?.mapNotNull { it.jsonObject["url"]?.jsonPrimitive?.contentOrNull }
            ?.lastOrNull()
            ?.let(::upscaleThumbnailUrl)

        val normalized = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = title,
            rawArtists = meta.artists.map { it.name },
            isTrustedArtist = meta.hasTrustedArtistPage,
            wasTopic = meta.wasTopic,
            hasAlbum = meta.albumTitle != null,
        )

        return FullTrackInfo(
            id = makeYouTubeTrackId(videoId),
            title = normalized.title,
            available = true,
            durationMs = durationMs,
            artists = normalized.artists
                .map { FullArtistInfo(id = 0L, name = it) }
                .ifEmpty { listOf(FullArtistInfo(id = 0L, name = "YouTube Music")) },
            albums = meta.albumTitle?.let { listOf(FullAlbumInfo(id = 0L, title = it)) } ?: emptyList(),
            coverUri = coverUri,
        )
    }

    private fun classifyResponsiveItem(
        item: JsonObject,
        artists: MutableList<ArtistInfo>,
        collections: MutableList<PlaylistInfo>,
        tracks: MutableList<TrackInfo>,
        seenArtistIds: MutableSet<String>,
        seenCollectionIds: MutableSet<String>,
        seenVideoIds: MutableSet<String>,
    ) {
        val browseEndpoint = item["navigationEndpoint"]?.jsonObject?.get("browseEndpoint")?.jsonObject
        val browseId = browseEndpoint?.get("browseId")?.jsonPrimitive?.contentOrNull.orEmpty()
        val pageType = browseEndpoint
            ?.get("browseEndpointContextSupportedData")?.jsonObject
            ?.get("browseEndpointContextMusicConfig")?.jsonObject
            ?.get("pageType")?.jsonPrimitive?.contentOrNull

        if (browseId.isNotBlank()) {
            val title = extractFlexColumnText(item, 0) ?: return
            val subtitleText = extractFlexColumnText(item, 1).orEmpty()
            val subtitleLower = subtitleText.lowercase()
            if (isNonMusicItem(subtitleLower)) return

            when {
                pageType == "MUSIC_PAGE_TYPE_ARTIST" ||
                    (browseId.startsWith("UC") && !subtitleLower.startsWith("профиль") && !subtitleLower.startsWith("profile")) -> {
                    val artistId = makeYouTubeArtistId(browseId)
                    if (seenArtistIds.add(artistId)) {
                        artists.add(
                            ArtistInfo(
                                id = artistId,
                                name = title,
                                genres = listOfNotNull(subtitleText.takeIf { it.isNotBlank() }),
                            )
                        )
                    }
                }
                browseId.startsWith("MPREb_") ||
                    browseId.startsWith("VL") ||
                    browseId.startsWith("PL") ||
                    pageType == "MUSIC_PAGE_TYPE_ALBUM" ||
                    pageType == "MUSIC_PAGE_TYPE_PLAYLIST" -> {
                    if (browseId.startsWith("MPSP")) return
                    val uuid = makeYouTubeBrowseId(browseId)
                    if (seenCollectionIds.add(uuid)) {
                        collections.add(
                            PlaylistInfo(
                                uid = 0L,
                                title = title,
                                description = subtitleText.takeIf { it.isNotBlank() },
                                trackCount = 0,
                                playlistUuid = uuid,
                                coverUri = extractBestThumbnail(item["thumbnail"]?.jsonObject),
                            )
                        )
                    }
                }
            }
            return
        }

        val subtitleLower = extractFlexColumnText(item, 1).orEmpty().lowercase()
        if (isNonMusicItem(subtitleLower)) return
        parseResponsiveTrack(item)?.let { track ->
            if (seenVideoIds.add(track.id)) tracks.add(track)
        }
    }

    private fun isNonMusicItem(subtitleLower: String): Boolean =
        subtitleLower.startsWith("выпуск") ||
            subtitleLower.startsWith("episode") ||
            subtitleLower.startsWith("подкаст") ||
            subtitleLower.startsWith("podcast") ||
            subtitleLower.startsWith("профиль") ||
            subtitleLower.startsWith("profile")

    private fun extractFlexColumnText(item: JsonObject, index: Int): String? =
        item["flexColumns"]?.jsonArray?.getOrNull(index)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun parseCardShelfArtist(card: JsonObject): ArtistInfo? {
        val onTapBrowse = card["onTap"]?.jsonObject?.get("browseEndpoint")?.jsonObject
        val titleBrowse = card["title"]?.jsonObject?.get("runs")?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("navigationEndpoint")?.jsonObject?.get("browseEndpoint")?.jsonObject
        val browseEndpoint = onTapBrowse ?: titleBrowse ?: return null
        val browseId = browseEndpoint["browseId"]?.jsonPrimitive?.contentOrNull ?: return null
        val pageType = browseEndpoint["browseEndpointContextSupportedData"]?.jsonObject
            ?.get("browseEndpointContextMusicConfig")?.jsonObject
            ?.get("pageType")?.jsonPrimitive?.contentOrNull
        if (pageType != "MUSIC_PAGE_TYPE_ARTIST" && !browseId.startsWith("UC")) return null

        val name = card["title"]?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val subtitle = card["subtitle"]?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        return ArtistInfo(
            id = makeYouTubeArtistId(browseId),
            name = name,
            genres = listOfNotNull(subtitle),
        )
    }

    private fun parseCardShelfCollection(card: JsonObject): PlaylistInfo? {
        val browseEndpoint = card["onTap"]?.jsonObject?.get("browseEndpoint")?.jsonObject
            ?: card["title"]?.jsonObject?.get("runs")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("navigationEndpoint")?.jsonObject?.get("browseEndpoint")?.jsonObject
            ?: return null
        val browseId = browseEndpoint["browseId"]?.jsonPrimitive?.contentOrNull ?: return null
        if (!browseId.startsWith("MPREb_") && !browseId.startsWith("VL") && !browseId.startsWith("PL")) {
            return null
        }

        val title = card["title"]?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val subtitle = card["subtitle"]?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        return PlaylistInfo(
            uid = 0L,
            title = title,
            description = subtitle,
            trackCount = 0,
            playlistUuid = makeYouTubeBrowseId(browseId),
            coverUri = extractBestThumbnail(card["thumbnail"]?.jsonObject),
        )
    }

    private fun parseCardShelfTrack(card: JsonObject): TrackInfo? {
        val titleRun = card["title"]?.jsonObject?.get("runs")?.jsonArray?.firstOrNull()?.jsonObject
        val videoId = titleRun
            ?.get("navigationEndpoint")?.jsonObject
            ?.get("watchEndpoint")?.jsonObject
            ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: card["onTap"]?.jsonObject
                ?.get("watchEndpoint")?.jsonObject
                ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: return null

        val title = card["title"]?.jsonObject?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val subtitleRuns = card["subtitle"]?.jsonObject?.get("runs")?.jsonArray
        val meta = extractSubtitleMeta(subtitleRuns)
        val coverUri = extractBestThumbnail(card["thumbnail"]?.jsonObject)
        val normalized = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = title,
            rawArtists = meta.artists.map { it.name },
            isTrustedArtist = meta.hasTrustedArtistPage,
            wasTopic = meta.wasTopic,
            hasAlbum = meta.albumTitle != null,
        )

        return TrackInfo(
            id = makeYouTubeTrackId(videoId),
            title = normalized.title,
            durationMs = meta.durationMs,
            artists = normalized.artists
                .map { TrackArtistInfo(id = 0L, name = it) }
                .ifEmpty { listOf(TrackArtistInfo(id = 0L, name = "YouTube Music")) },
            coverUri = coverUri,
            albums = meta.albumTitle?.let { listOf(FullAlbumInfo(id = 0L, title = it)) } ?: emptyList(),
        )
    }

    private fun parseResponsiveTrack(
        item: JsonObject,
        fallbackArtistName: String? = null,
        fallbackAlbumTitle: String? = null,
        fallbackCoverUri: String? = null,
    ): TrackInfo? {
        val videoId = item["playlistItemData"]?.jsonObject?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: item["overlay"]?.jsonObject
                ?.get("musicItemThumbnailOverlayRenderer")?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("musicPlayButtonRenderer")?.jsonObject
                ?.get("playNavigationEndpoint")?.jsonObject
                ?.get("watchEndpoint")?.jsonObject
                ?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: return null

        val flexColumns = item["flexColumns"]?.jsonArray ?: return null
        val title = flexColumns.getOrNull(0)?.jsonObject
            ?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray
            ?.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        val mergedSubtitleRuns = buildJsonArray {
            for (i in 1 until flexColumns.size) {
                val runs = flexColumns[i].jsonObject
                    .get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject
                    ?.get("text")?.jsonObject
                    ?.get("runs")?.jsonArray
                runs?.forEach { add(it) }
            }
        }

        val meta = extractSubtitleMeta(mergedSubtitleRuns.takeIf { it.isNotEmpty() })
        val fixedDuration = item["fixedColumns"]?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("musicResponsiveListItemFixedColumnRenderer")?.jsonObject
            ?.get("text")?.jsonObject
            ?.get("runs")?.jsonArray
            ?.firstOrNull()?.jsonObject
            ?.get("text")?.jsonPrimitive?.contentOrNull
            ?.let(::parseDurationMs)
            ?: 0L

        val durationMs = if (meta.durationMs > 0L) meta.durationMs else fixedDuration
        val coverUri = extractBestThumbnail(item["thumbnail"]?.jsonObject) ?: fallbackCoverUri
        val rawArtistNames = meta.artists.map { it.name }.ifEmpty { listOfNotNull(fallbackArtistName) }
        val resolvedAlbum = meta.albumTitle ?: fallbackAlbumTitle
        val normalized = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = title,
            rawArtists = rawArtistNames,
            isTrustedArtist = meta.hasTrustedArtistPage || (meta.artists.isEmpty() && fallbackArtistName != null),
            wasTopic = meta.wasTopic,
            hasAlbum = resolvedAlbum != null,
        )
        val resolvedArtists = normalized.artists
            .map { TrackArtistInfo(id = 0L, name = it) }
            .ifEmpty { listOf(TrackArtistInfo(id = 0L, name = "YouTube Music")) }

        return TrackInfo(
            id = makeYouTubeTrackId(videoId),
            title = normalized.title,
            durationMs = durationMs,
            artists = resolvedArtists,
            coverUri = coverUri,
            albums = resolvedAlbum?.let { listOf(FullAlbumInfo(id = 0L, title = it)) } ?: emptyList(),
        )
    }

    private fun extractSubtitleMeta(runs: JsonArray?): SubtitleMeta {
        if (runs == null) return SubtitleMeta(emptyList(), null, 0L)

        val artists = mutableListOf<TrackArtistInfo>()
        val fallbackCandidates = mutableListOf<String>()
        var albumTitle: String? = null
        var durationMs = 0L
        var hasTrustedArtistPage = false
        var wasTopic = false

        for (element in runs) {
            val runObj = element.jsonObject
            val text = runObj["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (text.isEmpty() || text == "•" || text == "&" || text == ",") continue

            val parsedDuration = parseDurationMs(text)
            if (parsedDuration > 0L) {
                durationMs = parsedDuration
                continue
            }

            val browseEndpoint = runObj["navigationEndpoint"]?.jsonObject?.get("browseEndpoint")?.jsonObject
            val pageType = browseEndpoint
                ?.get("browseEndpointContextSupportedData")?.jsonObject
                ?.get("browseEndpointContextMusicConfig")?.jsonObject
                ?.get("pageType")?.jsonPrimitive?.contentOrNull
            val browseId = browseEndpoint?.get("browseId")?.jsonPrimitive?.contentOrNull.orEmpty()

            when {
                pageType == "MUSIC_PAGE_TYPE_ARTIST" -> {
                    hasTrustedArtistPage = true
                    if (TOPIC_SUFFIX_REGEX.containsMatchIn(text)) wasTopic = true
                    artists.add(TrackArtistInfo(id = 0L, name = text))
                }
                pageType == "MUSIC_PAGE_TYPE_USER_CHANNEL" || browseId.startsWith("UC") -> {
                    if (TOPIC_SUFFIX_REGEX.containsMatchIn(text)) wasTopic = true
                    artists.add(TrackArtistInfo(id = 0L, name = text))
                }
                pageType == "MUSIC_PAGE_TYPE_ALBUM" || browseId.startsWith("MPREb_") -> {
                    if (albumTitle == null) albumTitle = text
                }
                else -> {
                    if (!isMetadataNoise(text)) {
                        fallbackCandidates.add(text)
                    }
                }
            }
        }

        if (artists.isEmpty() && fallbackCandidates.isNotEmpty()) {
            val first = fallbackCandidates.first()
            if (TOPIC_SUFFIX_REGEX.containsMatchIn(first)) wasTopic = true
            artists.add(TrackArtistInfo(id = 0L, name = first))
            if (albumTitle == null && fallbackCandidates.size >= 2) {
                albumTitle = fallbackCandidates[1]
            }
        } else if (albumTitle == null && fallbackCandidates.isNotEmpty()) {
            albumTitle = fallbackCandidates.first()
        }

        return SubtitleMeta(
            artists = artists,
            albumTitle = albumTitle,
            durationMs = durationMs,
            hasTrustedArtistPage = hasTrustedArtistPage,
            wasTopic = wasTopic,
        )
    }

    private fun isMetadataNoise(text: String): Boolean {
        val lower = text.lowercase()
        if (lower in TYPE_LABELS) return true
        if ("views" in lower || "просмотр" in lower || "plays" in lower || "прослуш" in lower) return true
        if ("отметок" in lower || ("likes" in lower && lower.any { it.isDigit() })) return true
        if (lower.matches(YEAR_ONLY_REGEX)) return true
        return false
    }

    private fun extractBestThumbnail(thumbnailObj: JsonObject?): String? {
        val thumbnails = thumbnailObj
            ?.get("musicThumbnailRenderer")?.jsonObject
            ?.get("thumbnail")?.jsonObject
            ?.get("thumbnails")?.jsonArray
            ?: return null

        val bestUrl = thumbnails
            .mapNotNull { it.jsonObject["url"]?.jsonPrimitive?.contentOrNull }
            .lastOrNull()
            ?: return null

        return upscaleThumbnailUrl(bestUrl)
    }
}
