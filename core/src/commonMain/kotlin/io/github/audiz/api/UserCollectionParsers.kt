package io.github.audiz.api

import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.YandexLikedAlbum
import io.github.audiz.models.YandexLikedArtist
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

object UserCollectionParsers {
    private val COMPILATION_ARTIST_NAMES = setOf(
        "various artists",
        "various",
        "сборник",
        "разные исполнители",
        "va",
    )

    fun parseIso8601EpochMs(raw: String?): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        text.toLongOrNull()?.let { numeric ->
            return when {
                numeric >= 1_000_000_000_000L -> numeric
                numeric >= 1_000_000_000L -> numeric * 1_000L
                else -> 0L
            }
        }
        if (text.length < 10 || text[4] != '-' || text[7] != '-') return 0L
        val year = text.substring(0, 4).toIntOrNull() ?: return 0L
        val month = text.substring(5, 7).toIntOrNull() ?: return 0L
        val day = text.substring(8, 10).toIntOrNull() ?: return 0L
        if (year !in 1970..2200 || month !in 1..12 || day !in 1..31) return 0L

        var hour = 0
        var minute = 0
        var second = 0
        var millis = 0
        var tzOffsetSec = 0L

        if (text.length > 10) {
            val sep = text[10]
            if (sep != 'T' && sep != 't' && sep != ' ') return 0L
            if (text.length < 19 || text[13] != ':' || text[16] != ':') return 0L
            hour = text.substring(11, 13).toIntOrNull() ?: return 0L
            minute = text.substring(14, 16).toIntOrNull() ?: return 0L
            second = text.substring(17, 19).toIntOrNull() ?: return 0L
            if (hour !in 0..23 || minute !in 0..59 || second !in 0..59) return 0L

            var idx = 19
            if (idx < text.length && text[idx] == '.') {
                idx++
                val fracStart = idx
                while (idx < text.length && text[idx].isDigit()) idx++
                val frac = text.substring(fracStart, idx)
                if (frac.isNotEmpty()) {
                    millis = frac.take(3).padEnd(3, '0').toIntOrNull() ?: 0
                }
            }
            if (idx < text.length) {
                when (val tzChar = text[idx]) {
                    'Z', 'z' -> tzOffsetSec = 0L
                    '+', '-' -> {
                        val sign = if (tzChar == '+') 1L else -1L
                        val rest = text.substring(idx + 1).replace(":", "")
                        if (rest.length < 2) return 0L
                        val tzH = rest.substring(0, 2).toIntOrNull() ?: return 0L
                        val tzM = if (rest.length >= 4) rest.substring(2, 4).toIntOrNull() ?: return 0L else 0
                        if (tzH !in 0..23 || tzM !in 0..59) return 0L
                        tzOffsetSec = sign * (tzH * 3600L + tzM * 60L)
                    }
                    else -> return 0L
                }
            }
        }

        val days = daysFromCivil(year, month, day)
        val totalSec = days * 86_400L + hour * 3600L + minute * 60L + second - tzOffsetSec
        return totalSec * 1_000L + millis
    }

    fun parseLikedArtists(rawText: String, json: Json): List<YandexLikedArtist>? {
        val array = extractCollectionArray(rawText, json, "artists") ?: return null
        val byId = LinkedHashMap<Long, YandexLikedArtist>(array.size)
        for (entry in array) {
            val item = entry as? JsonObject ?: continue
            val artist = (item["artist"] as? JsonObject) ?: item.takeUnless { "artist" in it } ?: continue
            val id = (artist["id"] as? JsonPrimitive)?.longOrNull ?: continue
            if (id <= 0L) continue
            val name = (artist["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) continue
            val available = (artist["available"] as? JsonPrimitive)?.booleanOrNull ?: true
            val genres = (artist["genres"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { g -> g.isNotEmpty() } }
                .orEmpty()
            val tsRaw = (item["timestamp"] as? JsonPrimitive)?.contentOrNull
                ?: (artist["timestamp"] as? JsonPrimitive)?.contentOrNull
            val likedAtMs = parseIso8601EpochMs(tsRaw)
            val parsed = YandexLikedArtist(
                id = id,
                name = name,
                genres = genres,
                available = available,
                likedAtMs = likedAtMs,
            )
            val prev = byId[id]
            if (prev == null || parsed.likedAtMs > prev.likedAtMs || (prev.genres.isEmpty() && parsed.genres.isNotEmpty())) {
                byId[id] = parsed
            }
        }
        return byId.values.toList()
    }

    fun parseLikedAlbums(rawText: String, json: Json): List<YandexLikedAlbum>? {
        val array = extractCollectionArray(rawText, json, "albums") ?: return null
        val byId = LinkedHashMap<Long, YandexLikedAlbum>(array.size)
        for (entry in array) {
            val item = entry as? JsonObject ?: continue
            val album = (item["album"] as? JsonObject) ?: item.takeUnless { "album" in it } ?: continue
            val id = (album["id"] as? JsonPrimitive)?.longOrNull
                ?: (item["id"] as? JsonPrimitive)?.longOrNull
                ?: continue
            if (id <= 0L) continue
            val title = (album["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val genre = (album["genre"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val year = (album["year"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 1900..2100 }
            val trackCount = (album["trackCount"] as? JsonPrimitive)?.intOrNull ?: 0
            val metaType = (album["metaType"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
            val type = (album["type"] as? JsonPrimitive)?.contentOrNull?.lowercase().orEmpty()
            val rawArtists = album["artists"] as? JsonArray
            var hasVariousFlag = false
            val artists = buildList {
                if (rawArtists != null) {
                    for (artistElem in rawArtists) {
                        val artistObj = artistElem as? JsonObject ?: continue
                        if ((artistObj["various"] as? JsonPrimitive)?.booleanOrNull == true) {
                            hasVariousFlag = true
                            continue
                        }
                        val aName = (artistObj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                        if (aName.isEmpty()) continue
                        if (aName.lowercase() in COMPILATION_ARTIST_NAMES) {
                            hasVariousFlag = true
                            continue
                        }
                        val aId = (artistObj["id"] as? JsonPrimitive)?.longOrNull ?: 0L
                        val available = (artistObj["available"] as? JsonPrimitive)?.booleanOrNull ?: true
                        add(FullArtistInfo(id = aId, name = aName, available = available))
                    }
                }
            }
            val isCompilation = hasVariousFlag ||
                artists.isEmpty() ||
                metaType == "compilation" ||
                type == "compilation" ||
                type == "podcast" ||
                metaType == "podcast" ||
                metaType == "audiobook"
            val tsRaw = (item["timestamp"] as? JsonPrimitive)?.contentOrNull
                ?: (album["timestamp"] as? JsonPrimitive)?.contentOrNull
            val likedAtMs = parseIso8601EpochMs(tsRaw)
            val parsed = YandexLikedAlbum(
                id = id,
                title = title,
                artists = artists,
                genre = genre,
                year = year,
                trackCount = trackCount,
                likedAtMs = likedAtMs,
                isCompilation = isCompilation,
            )
            val prev = byId[id]
            if (prev == null || parsed.likedAtMs > prev.likedAtMs || (prev.artists.isEmpty() && parsed.artists.isNotEmpty())) {
                byId[id] = parsed
            }
        }
        return byId.values.toList()
    }

    fun parseDislikedArtists(rawText: String, json: Json): List<FullArtistInfo> {
        val parsed = parseLikedArtists(rawText, json) ?: return emptyList()
        return parsed.map { FullArtistInfo(id = it.id, name = it.name, available = it.available) }
    }

    fun parseRecentHistoryTracks(rawText: String, json: Json, limit: Int = 25): List<FullTrackInfo> {
        if (limit <= 0) return emptyList()
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return emptyList()
        val result = root["result"] as? JsonObject ?: return emptyList()
        val historyTabs = result["historyTabs"] as? JsonArray ?: return emptyList()
        val tracks = ArrayList<FullTrackInfo>(limit)
        val seenIds = HashSet<String>(limit * 2)
        for (tab in historyTabs) {
            val items = (tab as? JsonObject)?.get("items") as? JsonArray ?: continue
            for (item in items) {
                val trackItems = (item as? JsonObject)?.get("tracks") as? JsonArray ?: continue
                for (trackElem in trackItems) {
                    val data = (trackElem as? JsonObject)?.get("data") as? JsonObject ?: continue
                    val fullModel = data["fullModel"] as? JsonObject ?: continue
                    val fallbackId = (data["itemId"] as? JsonObject)
                        ?.get("trackId")
                        ?.let { (it as? JsonPrimitive)?.contentOrNull }
                        ?.trim()
                        .orEmpty()
                    val parsed = runCatching {
                        json.decodeFromJsonElement(FullTrackInfo.serializer(), fullModel)
                    }.getOrNull() ?: continue
                    val effectiveId = parsed.id.ifBlank { fallbackId }
                    if (effectiveId.isBlank() || parsed.title.isBlank() || parsed.artists.isEmpty()) continue
                    if (!seenIds.add(effectiveId)) continue
                    tracks.add(if (parsed.id.isBlank()) parsed.copy(id = effectiveId) else parsed)
                    if (tracks.size >= limit) return tracks
                }
            }
        }
        return tracks
    }

    private fun extractCollectionArray(rawText: String, json: Json, nestedKey: String): JsonArray? {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return null
        val result: JsonElement = root["result"] ?: return null
        if (result is JsonArray) return result
        val resObj = result as? JsonObject ?: return null
        (resObj[nestedKey] as? JsonArray)?.let { return it }
        val library = resObj["library"] as? JsonObject
        (library?.get(nestedKey) as? JsonArray)?.let { return it }
        return null
    }

    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = year.toLong() - if (month <= 2) 1L else 0L
        val era = (if (y >= 0L) y else y - 399L) / 400L
        val yoe = y - era * 400L
        val doy = (153L * (month + if (month > 2) -3 else 9) + 2L) / 5L + day - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146_097L + doe - 719_468L
    }
}
