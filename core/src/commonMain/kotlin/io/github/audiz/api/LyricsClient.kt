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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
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
    private val amalgamaClient: AmalgamaClient = AmalgamaClient(context),
) {
    private val client get() = context.client
    private val json get() = context.json

    private fun HttpRequestBuilder.applyAuthHeaders() {
        with(context) { applyAuthHeaders() }
    }

    /**
     * Загружает текст песни из сетевых источников (возвращает лучший вариант).
     */
    suspend fun fetchOnlineLyrics(
        yandexTrackId: String?,
        title: String,
        artist: String,
        album: String? = null,
        durationMs: Long = 0L,
    ): TrackLyrics? = fetchOnlineLyricsVariants(
        yandexTrackId = yandexTrackId,
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
    ).firstOrNull()

    /**
     * Загружает варианты текста песни из сетевых источников:
     * 1) LRCLIB (до 6 вариантов с разными таймкодами) + Яндекс Музыка параллельно,
     * 2) если не найдено — Amalgama (сразу с литературным переводом) и lyrics.ovh.
     */
    suspend fun fetchOnlineLyricsVariants(
        yandexTrackId: String?,
        title: String,
        artist: String,
        album: String? = null,
        durationMs: Long = 0L,
    ): List<TrackLyrics> = coroutineScope {
        val cleanYandexId = yandexTrackId
            ?.takeIf { it.isNotBlank() && !it.startsWith("local:") }
            ?.substringBefore(":")
            ?.takeIf { it.all(Char::isDigit) }

        val lrcLibDeferred = async {
            if (title.isNotBlank()) {
                fetchVariantsFromLrcLib(title = title, artist = artist, album = album, durationMs = durationMs)
            } else emptyList()
        }
        val yandexDeferred = async {
            if (cleanYandexId != null && context.getAuthHeader() != null) {
                fetchFromYandexSupplement(cleanYandexId)
            } else null
        }

        val lrcLibVariants = lrcLibDeferred.await()
        if (lrcLibVariants.any { it.isSynced }) {
            yandexDeferred.cancel()
            return@coroutineScope lrcLibVariants
        }

        val yandexResult = yandexDeferred.await()
        if (yandexResult != null) {
            return@coroutineScope listOf(yandexResult) + lrcLibVariants
        }

        if (lrcLibVariants.isNotEmpty()) {
            return@coroutineScope lrcLibVariants
        }

        // Запасные источники: Amalgama + lyrics.ovh параллельно
        if (title.isBlank() || artist.isBlank()) return@coroutineScope emptyList()
        val amalgamaDeferred = async { fetchFromAmalgama(artist, title) }
        val lyricsOvhDeferred = async { fetchFromLyricsOvh(artist, title) }

        val amalgamaResult = amalgamaDeferred.await()
        if (amalgamaResult != null) {
            lyricsOvhDeferred.cancel()
            return@coroutineScope listOf(amalgamaResult)
        }
        listOfNotNull(lyricsOvhDeferred.await())
    }

    private suspend fun fetchFromAmalgama(artist: String, title: String): TrackLyrics? {
        val pairs = amalgamaClient.fetchTranslationPairs(artist, title) ?: return null
        val plain = pairs.joinToString("\n") { it.first }.trim()
        if (plain.isBlank()) return null
        val translated = pairs.joinToString("\n") { it.second }.trim().takeIf { it.isNotBlank() }
        return TrackLyrics(
            lines = emptyList(),
            plainText = plain,
            isSynced = false,
            source = LyricsSource.AMALGAMA,
            translatedPlainText = translated,
            translationSource = if (translated != null) "Amalgama" else null,
        )
    }

    private suspend fun fetchFromLyricsOvh(artist: String, title: String): TrackLyrics? {
        return withTimeoutOrNull(LYRICS_OVH_TIMEOUT_MS) {
            try {
                val primaryArtist = artist.substringBefore(",").substringBefore(" feat.").trim()
                val cleanTitle = title.substringBefore("(").substringBefore("[").trim().ifBlank { title.trim() }
                val encodedArtist = primaryArtist.encodeURLPathPart()
                val encodedTitle = cleanTitle.encodeURLPathPart()
                val response: HttpResponse = client.get("$LYRICS_OVH_URL/$encodedArtist/$encodedTitle") {
                    header(HttpHeaders.UserAgent, LRCLIB_USER_AGENT)
                }
                if (response.status != HttpStatusCode.OK) return@withTimeoutOrNull null
                val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
                val text = root["lyrics"]?.jsonPrimitive?.content?.trim()
                    ?.replace("\r\n", "\n")
                    ?.takeIf { it.isNotBlank() }
                    ?: return@withTimeoutOrNull null
                TrackLyrics(
                    lines = emptyList(),
                    plainText = text,
                    isSynced = false,
                    source = LyricsSource.LYRICS_OVH,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CoreLogger.d("LyricsClient", "lyrics.ovh ошибка: ${e.message}")
                null
            }
        }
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

    private suspend fun fetchVariantsFromLrcLib(
        title: String,
        artist: String,
        album: String?,
        durationMs: Long,
    ): List<TrackLyrics> {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        val durationSec = (durationMs / 1000L).takeIf { it > 0L }
        val primaryArtist = cleanArtist.substringBefore(",").substringBefore(" feat.").substringBefore(" ft.").trim()

        // Запрашиваем /api/search, чтобы сразу получить все версии таймкодов одним запросом
        val searchVariants = queryLrcLibSearchVariants(cleanTitle, primaryArtist, album?.trim(), durationSec)
        if (searchVariants.isNotEmpty()) return searchVariants

        // Fallback на точный /api/get, если /api/search ничего не вернул
        if (cleanArtist.isNotBlank()) {
            val exact = queryLrcLibGet(cleanTitle, cleanArtist, album?.trim(), durationSec)
            if (exact != null) return listOf(exact)
        }
        return emptyList()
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
            val allowSynced = isDurationCloseForSync(entry.duration, durationSec)
            entry.toTrackLyrics(allowSynced = allowSynced)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("LyricsClient", "LRCLIB /api/get ошибка: ${e.message}")
            null
        }
    }

    private suspend fun queryLrcLibSearchVariants(
        title: String,
        artist: String,
        album: String?,
        durationSec: Long?,
    ): List<TrackLyrics> {
        return try {
            val response: HttpResponse = client.get(LRCLIB_SEARCH_URL) {
                header(HttpHeaders.UserAgent, LRCLIB_USER_AGENT)
                parameter("track_name", title)
                if (artist.isNotBlank()) parameter("artist_name", artist)
            }
            if (response.status != HttpStatusCode.OK) return emptyList()
            val entries = json.decodeFromString<List<LrcLibEntry>>(response.bodyAsText())
            if (entries.isEmpty()) return emptyList()

            val candidates = entries.filter { !it.instrumental && (!it.syncedLyrics.isNullOrBlank() || !it.plainLyrics.isNullOrBlank()) }
            if (candidates.isEmpty()) return emptyList()

            // Приоритет: совпадение альбома → валидный синхронизированный текст (в пределах ±10 сек) → ближайшая длительность
            val sorted = candidates.sortedWith(
                compareByDescending<LrcLibEntry> { albumMatchScore(it.albumName, album) }
                    .thenByDescending { !it.syncedLyrics.isNullOrBlank() && isDurationCloseForSync(it.duration, durationSec) }
                    .thenBy { entry ->
                        if (durationSec != null && entry.duration != null) abs(entry.duration - durationSec) else 0.0
                    }
            )

            // Собираем до 6 синхронизированных вариантов с заметно разным стартом вокала (шаг >= 2 сек):
            // сначала записи с близкой длительностью (±10 сек), затем остальные (пользователь может
            // переключить вариант или привязать строку долгим нажатием).
            val syncedVariants = mutableListOf<TrackLyrics>()
            val seenStartBuckets = mutableSetOf<Long>()

            fun collectSynced(requireCloseDuration: Boolean) {
                for (entry in sorted) {
                    if (syncedVariants.size >= MAX_LRCLIB_VARIANTS) break
                    if (entry.syncedLyrics.isNullOrBlank()) continue
                    val isClose = isDurationCloseForSync(entry.duration, durationSec)
                    if (requireCloseDuration != isClose) continue
                    val parsed = entry.toTrackLyrics(allowSynced = true) ?: continue
                    if (!parsed.isSynced || parsed.lines.isEmpty()) continue
                    val firstStartMs = parsed.lines.firstOrNull { it.text.isNotBlank() }?.timeMs ?: parsed.lines.first().timeMs
                    val bucket = firstStartMs / 2_000L
                    if (seenStartBuckets.add(bucket)) {
                        val startLabel = formatShortTimestamp(firstStartMs)
                        val albumHint = entry.albumName?.trim()?.takeIf { it.isNotBlank() }?.take(28)
                        val label = if (albumHint != null) "$startLabel • $albumHint" else "старт $startLabel"
                        syncedVariants.add(parsed.copy(variantLabel = label))
                    }
                }
            }

            collectSynced(requireCloseDuration = true)
            collectSynced(requireCloseDuration = false)

            if (syncedVariants.isNotEmpty()) return syncedVariants

            // Если синхронизированных вариантов нет вообще — отдаём обычный текст
            val bestPlain = sorted.firstOrNull()?.toTrackLyrics(allowSynced = false)
            listOfNotNull(bestPlain)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("LyricsClient", "LRCLIB /api/search ошибка: ${e.message}")
            emptyList()
        }
    }

    private fun formatShortTimestamp(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val min = totalSec / 60L
        val sec = totalSec % 60L
        val minStr = min.toString().padStart(2, '0')
        val secStr = sec.toString().padStart(2, '0')
        return "$minStr:$secStr"
    }

    private fun isDurationCloseForSync(entryDurationSec: Double?, trackDurationSec: Long?): Boolean {
        if (entryDurationSec == null || trackDurationSec == null || trackDurationSec <= 0L) return true
        return abs(entryDurationSec - trackDurationSec) <= MAX_SYNC_DURATION_DIFF_SEC
    }

    private fun albumMatchScore(entryAlbum: String?, expectedAlbum: String?): Int {
        val cleanExpected = expectedAlbum?.trim()?.takeIf { it.isNotBlank() } ?: return 0
        val cleanEntry = entryAlbum?.trim()?.takeIf { it.isNotBlank() } ?: return 0
        if (cleanEntry.equals(cleanExpected, ignoreCase = true)) return 2
        if (cleanEntry.contains(cleanExpected, ignoreCase = true) || cleanExpected.contains(cleanEntry, ignoreCase = true)) return 1
        return 0
    }

    private fun LrcLibEntry.toTrackLyrics(allowSynced: Boolean = true): TrackLyrics? {
        if (instrumental) return null
        val synced = syncedLyrics?.trim()?.takeIf { it.isNotBlank() }
        if (allowSynced && synced != null) {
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
        val plain = plainLyrics?.trim()?.takeIf { it.isNotBlank() }
            ?: synced?.let { LrcParser.toPlainText(LrcParser.parse(it)).takeIf(String::isNotBlank) }
            ?: return null
        return TrackLyrics(
            lines = emptyList(),
            plainText = plain,
            isSynced = false,
            source = LyricsSource.LRCLIB,
        )
    }

    /**
     * Переводит произвольный короткий текст (например, выдержку из Википедии) на [targetLang].
     */
    suspend fun translateText(
        text: String,
        targetLang: String = "ru",
    ): String? {
        val clean = text.trim()
        if (clean.isBlank()) return null
        val paragraphs = clean.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (paragraphs.isEmpty()) return null
        val translatedMap = translateUniqueLines(paragraphs.distinct(), targetLang)
        if (translatedMap.isEmpty()) return null
        val joined = paragraphs.map { translatedMap[it] ?: it }.joinToString("\n\n")
        return joined.takeIf { !it.equals(clean, ignoreCase = true) }
    }

    /**
     * Построчно переводит текст песни на [targetLang] с сохранением 1-в-1 соответствия таймкодам.
     * Приоритет для русского: литературный перевод с Amalgama (с допереводом несовпавших строк) → автоперевод.
     */
    suspend fun translateLyrics(
        lyrics: TrackLyrics,
        artist: String = "",
        title: String = "",
        targetLang: String = "ru",
    ): TrackLyrics? {
        if (lyrics.hasTranslation) return lyrics

        val rawLines = if (lyrics.isSynced) {
            lyrics.lines.map { it.text }
        } else {
            lyrics.plainText.lines()
        }
        val uniqueLines = rawLines.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (uniqueLines.isEmpty()) return null

        // 1. Пробуем литературный перевод с Amalgama (если переводим на русский и известны артист/трек)
        val amalgamaMap = if (targetLang == "ru" && artist.isNotBlank() && title.isNotBlank()) {
            val pairs = amalgamaClient.fetchTranslationPairs(artist, title)
            if (!pairs.isNullOrEmpty()) {
                val map = HashMap<String, String>(pairs.size)
                for ((orig, trans) in pairs) {
                    val norm = AmalgamaClient.normalizeLineForMatch(orig)
                    if (norm.isNotEmpty() && trans.isNotBlank() && norm !in map) {
                        map[norm] = trans
                    }
                }
                map
            } else emptyMap()
        } else emptyMap()

        val translatedMap = HashMap<String, String>(uniqueLines.size)
        var amalgamaMatchedCount = 0
        val unmatchedLines = mutableListOf<String>()

        for (line in uniqueLines) {
            val norm = AmalgamaClient.normalizeLineForMatch(line)
            val fromAmalgama = amalgamaMap[norm]
            if (fromAmalgama != null) {
                translatedMap[line] = fromAmalgama
                amalgamaMatchedCount++
            } else {
                unmatchedLines.add(line)
            }
        }

        val usedAmalgama = amalgamaMatchedCount >= minOf(uniqueLines.size, maxOf(2, (uniqueLines.size * 35) / 100))
        val linesToAutoTranslate = if (usedAmalgama) {
            unmatchedLines
        } else {
            // Если совпадений с Amalgama слишком мало (другая версия песни), переводим целиком автопереводом
            translatedMap.clear()
            uniqueLines
        }

        if (linesToAutoTranslate.isNotEmpty()) {
            val autoMap = translateUniqueLines(linesToAutoTranslate, targetLang)
            translatedMap.putAll(autoMap)
        }

        if (translatedMap.isEmpty()) return null
        val sourceLabel = if (usedAmalgama) "Amalgama" else "Автоперевод"

        return if (lyrics.isSynced) {
            val newLines = lyrics.lines.map { line ->
                val key = line.text.trim()
                val tr = translatedMap[key]?.takeIf { !it.equals(key, ignoreCase = true) }
                line.copy(translation = tr)
            }
            if (newLines.none { !it.translation.isNullOrBlank() }) return null
            lyrics.copy(
                lines = newLines,
                translatedPlainText = newLines.mapNotNull { it.translation?.takeIf(String::isNotBlank) }.joinToString("\n"),
                translationSource = sourceLabel,
            )
        } else {
            val translatedLines = rawLines.map { line ->
                val key = line.trim()
                if (key.isBlank()) "" else translatedMap[key] ?: line
            }
            val translatedPlain = translatedLines.joinToString("\n")
            if (translatedPlain.equals(lyrics.plainText, ignoreCase = true)) return null
            lyrics.copy(
                translatedPlainText = translatedPlain,
                translationSource = sourceLabel,
            )
        }
    }

    private suspend fun translateUniqueLines(
        uniqueLines: List<String>,
        targetLang: String,
    ): Map<String, String> {
        val result = HashMap<String, String>(uniqueLines.size)
        val chunks = chunkLinesByCharLimit(uniqueLines, maxChars = 1100)

        for (chunk in chunks) {
            val googleTranslated = withTimeoutOrNull(TRANSLATE_TIMEOUT_MS) {
                translateChunkGoogle(chunk, targetLang)
            }
            if (googleTranslated != null && googleTranslated.size == chunk.size) {
                for (i in chunk.indices) {
                    val tr = googleTranslated[i].trim()
                    if (tr.isNotBlank()) result[chunk[i]] = tr
                }
                continue
            }

            // Fallback на MyMemory меньшими чанками
            val subChunks = chunkLinesByCharLimit(chunk, maxChars = 420)
            for (sub in subChunks) {
                val myMemoryTranslated = withTimeoutOrNull(TRANSLATE_TIMEOUT_MS) {
                    translateChunkMyMemory(sub, targetLang)
                }
                if (myMemoryTranslated != null && myMemoryTranslated.size == sub.size) {
                    for (i in sub.indices) {
                        val tr = myMemoryTranslated[i].trim()
                        if (tr.isNotBlank()) result[sub[i]] = tr
                    }
                }
            }
        }
        return result
    }

    private fun chunkLinesByCharLimit(lines: List<String>, maxChars: Int): List<List<String>> {
        val chunks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        var currentLen = 0
        for (line in lines) {
            if (current.isNotEmpty() && currentLen + line.length + 1 > maxChars) {
                chunks.add(current)
                current = mutableListOf()
                currentLen = 0
            }
            current.add(line)
            currentLen += line.length + 1
        }
        if (current.isNotEmpty()) chunks.add(current)
        return chunks
    }

    private suspend fun translateChunkGoogle(lines: List<String>, targetLang: String): List<String>? {
        return try {
            val joined = lines.joinToString("\n")
            val response: HttpResponse = client.get(GOOGLE_TRANSLATE_URL) {
                header(HttpHeaders.UserAgent, LRCLIB_USER_AGENT)
                parameter("client", "gtx")
                parameter("sl", "auto")
                parameter("tl", targetLang)
                parameter("dt", "t")
                parameter("q", joined)
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonArray
            val sentences = root.firstOrNull() as? JsonArray ?: return null
            val fullTranslated = buildString {
                for (seg in sentences) {
                    val segArr = seg as? JsonArray ?: continue
                    val piece = segArr.firstOrNull()?.jsonPrimitive?.content ?: continue
                    append(piece)
                }
            }
            val split = fullTranslated.split("\n")
            if (split.size == lines.size) split else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("LyricsClient", "Google Translate ошибка: ${e.message}")
            null
        }
    }

    private suspend fun translateChunkMyMemory(lines: List<String>, targetLang: String): List<String>? {
        return try {
            val joined = lines.joinToString("\n")
            val response: HttpResponse = client.get(MYMEMORY_TRANSLATE_URL) {
                header(HttpHeaders.UserAgent, LRCLIB_USER_AGENT)
                parameter("q", joined)
                parameter("langpair", "en|$targetLang")
            }
            if (response.status != HttpStatusCode.OK) return null
            val root = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val translatedText = (root["responseData"] as? JsonObject)
                ?.get("translatedText")?.jsonPrimitive?.content ?: return null
            val split = translatedText.split("\n")
            if (split.size == lines.size) split else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CoreLogger.d("LyricsClient", "MyMemory Translate ошибка: ${e.message}")
            null
        }
    }

    companion object {
        private const val LRCLIB_GET_URL = "https://lrclib.net/api/get"
        private const val LRCLIB_SEARCH_URL = "https://lrclib.net/api/search"
        private const val MAX_SYNC_DURATION_DIFF_SEC = 10.0
        private const val MAX_LRCLIB_VARIANTS = 6
        private const val LYRICS_OVH_URL = "https://api.lyrics.ovh/v1"
        private const val LYRICS_OVH_TIMEOUT_MS = 4_000L
        private const val GOOGLE_TRANSLATE_URL = "https://translate.googleapis.com/translate_a/single"
        private const val MYMEMORY_TRANSLATE_URL = "https://api.mymemory.translated.net/get"
        private const val TRANSLATE_TIMEOUT_MS = 6_000L
        private const val LRCLIB_USER_AGENT = "YamSync/1.1.3 (https://github.com/yamsync/YamSync)"
    }
}
