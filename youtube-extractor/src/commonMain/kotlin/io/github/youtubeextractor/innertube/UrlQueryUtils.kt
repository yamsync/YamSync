package io.github.youtubeextractor.innertube

import io.ktor.http.decodeURLPart
import io.ktor.http.encodeURLParameter

internal object UrlQueryUtils {

    private val MANIFEST_N_REGEX = Regex("""/n/([^/?#]+)""")

    fun parseFormUrlEncoded(raw: String): Map<String, List<String>> {
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, MutableList<String>>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val rawVal = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            val key = decodeFormComponent(rawKey)
            val value = decodeFormComponent(rawVal)
            result.getOrPut(key) { mutableListOf() }.add(value)
        }
        return result
    }

    fun extractQueryParam(url: String, param: String): String? {
        val qIdx = url.indexOf('?')
        if (qIdx < 0) return null
        val fragmentIdx = url.indexOf('#', startIndex = qIdx)
        val query = if (fragmentIdx >= 0) {
            url.substring(qIdx + 1, fragmentIdx)
        } else {
            url.substring(qIdx + 1)
        }
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            if (decodeFormComponent(rawKey) == param) {
                val rawVal = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
                return decodeFormComponent(rawVal)
            }
        }
        return null
    }

    fun upsertQueryParam(url: String, key: String, value: String): String {
        val fragmentIdx = url.indexOf('#')
        val baseAndQuery = if (fragmentIdx >= 0) url.substring(0, fragmentIdx) else url
        val fragment = if (fragmentIdx >= 0) url.substring(fragmentIdx) else ""

        val qIdx = baseAndQuery.indexOf('?')
        val encodedKey = key.encodeURLParameter()
        val encodedValue = value.encodeURLParameter()
        if (qIdx < 0) {
            return "$baseAndQuery?$encodedKey=$encodedValue$fragment"
        }

        val base = baseAndQuery.substring(0, qIdx)
        val query = baseAndQuery.substring(qIdx + 1)
        val updatedPairs = mutableListOf<String>()
        var replaced = false
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            if (decodeFormComponent(rawKey) == key) {
                if (!replaced) {
                    updatedPairs.add("$encodedKey=$encodedValue")
                    replaced = true
                }
            } else {
                updatedPairs.add(pair)
            }
        }
        if (!replaced) {
            updatedPairs.add("$encodedKey=$encodedValue")
        }
        return "$base?${updatedPairs.joinToString("&")}$fragment"
    }

    fun extractManifestNChallenge(manifestUrl: String): String? =
        MANIFEST_N_REGEX.find(manifestUrl)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }

    fun replaceManifestNChallenge(manifestUrl: String, newValue: String): String {
        val encoded = newValue.encodeURLParameter()
        return MANIFEST_N_REGEX.replace(manifestUrl, "/n/$encoded")
    }

    private fun decodeFormComponent(raw: String): String {
        val plusReplaced = raw.replace('+', ' ')
        return runCatching { plusReplaced.decodeURLPart() }.getOrDefault(plusReplaced)
    }
}
