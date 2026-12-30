package io.github.audiz.player

import io.github.audiz.localFileExists
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.resolveLocalPath
import io.github.audiz.scanDownloadedTrackPaths
import io.github.audiz.synchronized

/**
 * 🔍 Резолвер локальных аудиотреков на диске с мгновенным O(1) in-memory кэшированием.
 * Отвечает за:
 * - Разрешение прямых путей локальных файлов ("local:/path/to/audio").
 * - Мгновенную проверку наличия скачанных треков без обращения к файловой системе во время скролла.
 */
class LocalTrackResolver(
    val getMusicStoragePath: () -> String
) {
    companion object {
        private val TRACK_ID_SUFFIX_REGEX = Regex("""\[(\d+)]\s*$""")

        fun sanitizeKeepSpaces(input: String): String = io.github.audiz.sanitizeKeepSpaces(input)

        /**
         * Формирует полное отображаемое/файловое название трека с учётом версии (например, "Just Be (Radio Edit)").
         * Если [version] пустой или уже присутствует в [title], возвращает [title] без изменений.
         */
        fun formatTrackTitle(title: String, version: String? = null): String {
            val cleanTitle = title.trim()
            val cleanVersion = version?.trim()?.takeIf { it.isNotBlank() } ?: return cleanTitle
            if (cleanTitle.contains("($cleanVersion)", ignoreCase = true) ||
                cleanTitle.endsWith(cleanVersion, ignoreCase = true)
            ) {
                return cleanTitle
            }
            return "$cleanTitle ($cleanVersion)"
        }

        /**
         * Извлекает цифровой идентификатор трека из суффикса вида `... [123456]` в конце имени файла (без расширения).
         */
        fun extractTrackIdSuffix(rawName: String): String? {
            return TRACK_ID_SUFFIX_REGEX.find(rawName.trim())?.groupValues?.getOrNull(1)
        }

        private val versionLock = Any()

        @kotlin.concurrent.Volatile
        var globalCacheVersion: Long = 0L
            private set

        fun invalidateAllCaches() {
            synchronized(versionLock) {
                globalCacheVersion++
            }
        }
    }

    private var localCacheVersion: Long = -1L
    private val downloadedPathCache = mutableMapOf<String, String>()
    private val downloadedIndex = mutableMapOf<String, String>()
    private val downloadedByTrackId = mutableMapOf<String, String>()
    private val cacheLock = Any()

    fun invalidateCache() {
        synchronized(cacheLock) {
            downloadedPathCache.clear()
            downloadedIndex.clear()
            downloadedByTrackId.clear()
            localCacheVersion = -1L
        }
    }

    /**
     * Быстрая загрузка карты всех локальных аудиофайлов в память (занимает ~1мс для сотен треков).
     * Предотвращает системные вызовы stat/access во время анимации скролла списка.
     */
    private fun ensureIndexLoaded() {
        synchronized(cacheLock) {
            if (localCacheVersion == globalCacheVersion) return
            downloadedPathCache.clear()
            downloadedIndex.clear()
            downloadedByTrackId.clear()
            localCacheVersion = globalCacheVersion

            val storagePath = getMusicStoragePath().trim()
            if (storagePath.isBlank()) return

            try {
                val paths = scanDownloadedTrackPaths(storagePath)
                val delimiters = listOf(" — ", " – ", " - ", "_—_", "_-_")
                for (p in paths) {
                    val fileName = p.substringAfterLast('/')
                    val rawName = fileName.substringBeforeLast('.')

                    extractTrackIdSuffix(rawName)?.let { suffixTrackId ->
                        downloadedByTrackId[suffixTrackId] = p
                    }

                    var artist = ""
                    var title = rawName
                    for (delim in delimiters) {
                        if (rawName.contains(delim)) {
                            val parts = rawName.split(delim, limit = 2)
                            artist = parts[0].trim()
                            title = parts[1].trim()
                            break
                        }
                    }

                    if (artist.isBlank()) {
                        val parent = p.substringBeforeLast('/').substringAfterLast('/')
                        val ignoreParents = setOf("hq", "lq", "youtube", "soundcloud", "yamsync", "music", "yandexdownloader", "download", "downloads")
                        if (parent.lowercase() !in ignoreParents) {
                            artist = parent
                        }
                    }

                    val cleanTitle = title.trim().lowercase()
                    val cleanArtist = artist.trim().lowercase()
                    val cleanRaw = rawName.trim().lowercase()

                    if (cleanTitle.isNotBlank()) {
                        downloadedIndex["$cleanArtist::$cleanTitle"] = p
                        downloadedIndex["file:$cleanRaw"] = p
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    /**
     * Быстрый O(1) поиск скачанного файла по суффиксу `[trackId]` в имени файла.
     */
    fun getDownloadedTrackPathById(trackId: String): String? {
        val cleanId = trackId.trim().removePrefix("local:").substringBefore(":")
        if (cleanId.isBlank() || !cleanId.all(Char::isDigit)) return null
        synchronized(cacheLock) {
            if (localCacheVersion != globalCacheVersion) {
                ensureIndexLoaded()
            }
            val found = downloadedByTrackId[cleanId] ?: return null
            return if (localFileExists(found)) found else null
        }
    }

    /**
     * Поиск существующего пути файла трека на диске.
     * Проверяет явный путь `local:/...`, затем точное совпадение по `[trackId]`, затем по `(artist, title)`.
     */
    fun findLocalTrackFile(
        trackId: String,
        artist: String,
        title: String,
        selectedQuality: String = "1",
        version: String? = null
    ): String? {
        if (isLocalTrackId(trackId) || trackId.contains('/') || trackId.contains('\\')) {
            val candidate = trackId.removePrefix("local:")
            val resolved = resolveLocalPath(candidate)
            if (localFileExists(resolved)) {
                return resolved
            }
        }

        getDownloadedTrackPathById(trackId)?.let { return it }

        val effectiveTitle = formatTrackTitle(title, version)
        return getDownloadedTrackPath(artist, effectiveTitle)
    }

    fun isTrackDownloaded(artist: String, title: String): Boolean {
        return getDownloadedTrackPath(artist, title) != null
    }

    fun getDownloadedTrackPath(
        artist: String,
        title: String,
        version: String?,
        trackId: String? = null
    ): String? {
        if (!trackId.isNullOrBlank()) {
            getDownloadedTrackPathById(trackId)?.let { return it }
        }
        return getDownloadedTrackPath(artist, formatTrackTitle(title, version))
    }

    fun getDownloadedTrackPath(artist: String, title: String): String? =
        resolveDownloadedTrackPath(artist = artist, title = title, allowCommaPrimaryFallback = true)

    fun getDownloadedTrackPathExact(artist: String, title: String): String? =
        resolveDownloadedTrackPath(artist = artist, title = title, allowCommaPrimaryFallback = false)

    fun getDownloadedTrackPathForArtists(
        artists: List<String>,
        title: String,
        allowPrimaryArtistFallback: Boolean = true,
    ): String? {
        val cleanedArtists = artists.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
        if (cleanedArtists.isEmpty()) return getDownloadedTrackPathExact("", title)
        val joined = cleanedArtists.joinToString(", ")
        getDownloadedTrackPathExact(joined, title)?.let { return it }
        val primary = cleanedArtists.first()
        if (allowPrimaryArtistFallback && primary != joined) {
            getDownloadedTrackPathExact(primary, title)?.let { return it }
        }
        return null
    }

    private fun resolveDownloadedTrackPath(
        artist: String,
        title: String,
        allowCommaPrimaryFallback: Boolean,
    ): String? {
        val cleanArtist = artist.trim()
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return null
        val cacheKey = if (allowCommaPrimaryFallback) {
            "$cleanArtist::$cleanTitle"
        } else {
            "exact::$cleanArtist::$cleanTitle"
        }

        synchronized(cacheLock) {
            if (localCacheVersion != globalCacheVersion) {
                ensureIndexLoaded()
            }
            downloadedPathCache[cacheKey]?.let { cached ->
                return if (cached.isEmpty()) null else cached
            }

            val lowerArtist = cleanArtist.lowercase()
            val lowerTitle = cleanTitle.lowercase()

            val fileArtist = sanitizeKeepSpaces(lowerArtist)
            val fileTitle = sanitizeKeepSpaces(lowerTitle)
            var found = lookupInIndex(lowerArtist, fileArtist, lowerTitle, fileTitle)
            if (found == null && allowCommaPrimaryFallback && ',' in lowerArtist) {
                val primaryLower = lowerArtist.substringBefore(',').trim()
                if (primaryLower.isNotEmpty() && primaryLower != lowerArtist) {
                    found = lookupInIndex(primaryLower, sanitizeKeepSpaces(primaryLower), lowerTitle, fileTitle)
                }
            }

            val result = if (found != null && localFileExists(found)) {
                found
            } else {
                null
            }

            downloadedPathCache[cacheKey] = result ?: ""
            return result
        }
    }

    private fun lookupInIndex(
        lowerArtist: String,
        fileArtist: String,
        lowerTitle: String,
        fileTitle: String,
    ): String? = downloadedIndex["$lowerArtist::$lowerTitle"]
        ?: downloadedIndex["$fileArtist::$fileTitle"]
        ?: if (lowerArtist.isBlank()) {
            downloadedIndex["unknown artist::$fileTitle"]
        } else {
            downloadedIndex["file:$fileArtist — $fileTitle"]
                ?: downloadedIndex["file:$fileArtist - $fileTitle"]
        }
}
