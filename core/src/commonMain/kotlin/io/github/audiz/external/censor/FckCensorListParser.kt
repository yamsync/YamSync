package io.github.audiz.external.censor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

object FckCensorListParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parse(rawJson: String): TrackOverrideCatalog {
        if (rawJson.isBlank()) return TrackOverrideCatalog.EMPTY
        val root = json.parseToJsonElement(rawJson) as? JsonObject ?: return TrackOverrideCatalog.EMPTY

        val audioUrls = linkedMapOf<String, String>()
        val trackMeta = linkedMapOf<String, TrackOverrideMeta>()
        val storageDurations = linkedMapOf<String, Long>()

        val sources = root["sources"] as? JsonArray
        if (sources != null) {
            for (element in sources) {
                val sourceObj = element as? JsonObject ?: continue
                parseSourceObject(sourceObj, audioUrls, trackMeta, storageDurations)
            }
        } else {
            parseSourceObject(root, audioUrls, trackMeta, storageDurations)
        }

        for ((id, durationMs) in storageDurations) {
            val existing = trackMeta[id]
            if (existing == null) {
                trackMeta[id] = TrackOverrideMeta(durationMs = durationMs)
            } else if (existing.durationMs == null || existing.durationMs <= 0L) {
                trackMeta[id] = existing.copy(durationMs = durationMs)
            }
        }

        return TrackOverrideCatalog(
            audioUrls = audioUrls,
            trackMeta = trackMeta,
        )
    }

    fun merge(catalogs: List<TrackOverrideCatalog>): TrackOverrideCatalog {
        if (catalogs.isEmpty()) return TrackOverrideCatalog.EMPTY
        if (catalogs.size == 1) return catalogs.first()

        val audioUrls = linkedMapOf<String, String>()
        val trackMeta = linkedMapOf<String, TrackOverrideMeta>()
        for (catalog in catalogs) {
            for ((id, url) in catalog.audioUrls) {
                if (id !in audioUrls) audioUrls[id] = url
            }
            for ((id, meta) in catalog.trackMeta) {
                if (id !in trackMeta) trackMeta[id] = meta
            }
        }
        return TrackOverrideCatalog(audioUrls = audioUrls, trackMeta = trackMeta)
    }

    /**
     * Разрешает только внешние HTTPS-ссылки, отбрасывая локальные/приватные адреса и прочие схемы.
     */
    fun sanitizeExternalHttpsUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.code < 0x20 }) return null

        val normalized = when {
            trimmed.startsWith("https://", ignoreCase = true) -> "https://" + trimmed.substring(8)
            trimmed.contains("://") -> return null
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> "https://$trimmed"
        }

        val afterScheme = normalized.substring(8)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return null

        val host = extractHost(authority)?.lowercase() ?: return null
        if (host.isEmpty() || isDisallowedHost(host)) return null
        if ('.' !in host) return null
        return normalized
    }

    private fun parseSourceObject(
        source: JsonObject,
        audioUrls: MutableMap<String, String>,
        trackMeta: MutableMap<String, TrackOverrideMeta>,
        storageDurations: MutableMap<String, Long>,
    ) {
        (source["tracks"] as? JsonObject)?.forEach { (rawId, element) ->
            val id = normalizeId(rawId) ?: return@forEach
            when (element) {
                is JsonPrimitive -> {
                    val rawUrl = element.contentOrNull ?: return@forEach
                    if (id !in audioUrls) {
                        sanitizeExternalHttpsUrl(rawUrl)?.let { audioUrls[id] = it }
                    }
                }
                is JsonObject -> {
                    if (id !in trackMeta) {
                        val parsed = parseTrackMeta(element)
                        if (parsed != null) trackMeta[id] = parsed
                    }
                    val directUrl = element.nonBlankString("url")
                    if (directUrl != null && id !in audioUrls) {
                        sanitizeExternalHttpsUrl(directUrl)?.let { audioUrls[id] = it }
                    }
                }
                else -> Unit
            }
        }

        (source["tracksStorages"] as? JsonArray)?.forEach { storageElement ->
            val storage = storageElement as? JsonObject ?: return@forEach
            parseStorage(storage, audioUrls, storageDurations)
        }
    }

    private fun parseStorage(
        storage: JsonObject,
        audioUrls: MutableMap<String, String>,
        storageDurations: MutableMap<String, Long>,
    ) {
        val template = storage.nonBlankString("urlTemplate")

        (storage["tracks"] as? JsonObject)?.forEach { (rawId, value) ->
            val id = normalizeId(rawId) ?: return@forEach
            if (id in audioUrls) return@forEach
            when (value) {
                is JsonPrimitive -> {
                    val raw = value.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
                    resolveTemplateUrl(template, raw)?.let { audioUrls[id] = it }
                }
                is JsonObject -> {
                    val raw = value.nonBlankString("url") ?: id
                    val resolved = resolveTemplateUrl(template, raw) ?: return@forEach
                    audioUrls[id] = appendVersion(resolved, value["v"])
                    value.positiveLong("durationMs")?.let { ms ->
                        if (id !in storageDurations) storageDurations[id] = ms
                    }
                }
                else -> Unit
            }
        }

        (storage["trackIds"] as? JsonArray)?.forEach { element ->
            val id = extractId(element) ?: return@forEach
            if (id in audioUrls) return@forEach
            val obj = element as? JsonObject
            val raw = obj?.nonBlankString("url") ?: id
            val resolved = resolveTemplateUrl(template, raw) ?: return@forEach
            audioUrls[id] = appendVersion(resolved, obj?.get("v"))
            obj?.positiveLong("durationMs")?.let { ms ->
                if (id !in storageDurations) storageDurations[id] = ms
            }
        }
    }

    private fun parseTrackMeta(obj: JsonObject): TrackOverrideMeta? {
        val title = obj.nonBlankString("title")
        val version = obj.nonBlankString("version")
        val artists = parseArtists(obj["artists"])
        val coverUri = obj.nonBlankString("coverUri")?.let(::sanitizeCoverUri)
        val durationMs = obj.positiveLong("durationMs")
        if (title == null && version == null && artists.isEmpty() && coverUri == null && durationMs == null) {
            return null
        }
        return TrackOverrideMeta(
            title = title,
            version = version,
            artists = artists,
            coverUri = coverUri,
            durationMs = durationMs,
        )
    }

    private fun sanitizeCoverUri(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.contains("://")) {
            sanitizeExternalHttpsUrl(trimmed)
        } else {
            // Yandex cover templates look like "avatars.yandex.net/get-music-content/.../%%"
            val host = trimmed.substringBefore('/').lowercase()
            if ('.' in host && !isDisallowedHost(host)) trimmed else null
        }
    }

    private fun parseArtists(element: JsonElement?): List<TrackOverrideArtist> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val name = obj.nonBlankString("name") ?: return@mapNotNull null
            TrackOverrideArtist(
                id = obj.longValue("id") ?: 0L,
                name = name,
            )
        }
    }

    private fun resolveTemplateUrl(template: String?, raw: String): String? {
        val combined = if (raw.contains("://")) {
            raw
        } else {
            template?.replace("%%", raw) ?: return null
        }
        return sanitizeExternalHttpsUrl(combined)
    }

    private fun appendVersion(url: String, versionElement: JsonElement?): String {
        val version = (versionElement as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return url
        return if ('?' in url) "$url&v=$version" else "$url?v=$version"
    }

    private fun extractId(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull?.let(::normalizeId)
        is JsonObject -> extractId(element["id"])
        else -> null
    }

    private fun normalizeId(raw: String): String? =
        raw.trim().substringBefore(':').takeIf { it.isNotEmpty() }

    private fun JsonObject.nonBlankString(key: String): String? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.longValue(key: String): Long? =
        (get(key) as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }

    private fun JsonObject.positiveLong(key: String): Long? =
        longValue(key)?.takeIf { it > 0L }

    private fun extractHost(authority: String): String? {
        if (authority.startsWith('[')) {
            val end = authority.indexOf(']')
            if (end <= 1) return null
            return authority.substring(1, end)
        }
        return authority.substringBefore(':')
    }

    private fun isDisallowedHost(host: String): Boolean {
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        if (':' in host) return true // IPv6 literals are not expected for public audio CDN hosts
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            return a == 0 || a == 10 || a == 127 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127)
        }
        return false
    }
}

fun detectAudioContainerFromHeader(head: ByteArray): DetectedAudioFormat {
    if (head.size >= 4) {
        if (head[0] == 'f'.code.toByte() && head[1] == 'L'.code.toByte() &&
            head[2] == 'a'.code.toByte() && head[3] == 'C'.code.toByte()
        ) {
            return DetectedAudioFormat(codec = "flac")
        }
        if (head[0] == 'O'.code.toByte() && head[1] == 'g'.code.toByte() &&
            head[2] == 'g'.code.toByte() && head[3] == 'S'.code.toByte()
        ) {
            return DetectedAudioFormat(codec = "ogg")
        }
        if (head[0] == 's'.code.toByte() && head[1] == 't'.code.toByte() &&
            head[2] == 'y'.code.toByte() && head[3] == 'p'.code.toByte()
        ) {
            return DetectedAudioFormat(codec = "m4a", isFragmentedMp4 = true)
        }
        if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            return DetectedAudioFormat(codec = "mp3")
        }
    }
    if (head.size >= 8 &&
        head[4] == 'f'.code.toByte() && head[5] == 't'.code.toByte() &&
        head[6] == 'y'.code.toByte() && head[7] == 'p'.code.toByte()
    ) {
        val isDash = head.size >= 12 &&
            head[8] == 'd'.code.toByte() && head[9] == 'a'.code.toByte() &&
            head[10] == 's'.code.toByte() && head[11] == 'h'.code.toByte()
        return DetectedAudioFormat(codec = "m4a", isFragmentedMp4 = isDash)
    }
    if (head.size >= 2 && (head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xE0) == 0xE0) {
        return DetectedAudioFormat(codec = "mp3")
    }
    return DetectedAudioFormat(codec = "mp3")
}
