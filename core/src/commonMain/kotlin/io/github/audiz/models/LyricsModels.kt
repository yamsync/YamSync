package io.github.audiz.models

enum class LyricsSource(val displayName: String) {
    LOCAL_LRC("Локальный .lrc"),
    YANDEX_MUSIC("Яндекс Музыка"),
    LRCLIB("LRCLIB"),
    AMALGAMA("Amalgama"),
    LYRICS_OVH("lyrics.ovh"),
}

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
)

data class TrackLyrics(
    val lines: List<LyricLine>,
    val plainText: String,
    val isSynced: Boolean,
    val source: LyricsSource,
    val translatedPlainText: String? = null,
    val translationSource: String? = null,
    val variantLabel: String? = null,
) {
    val hasTranslation: Boolean
        get() = lines.any { !it.translation.isNullOrBlank() } || !translatedPlainText.isNullOrBlank()
}

object LrcParser {
    private val timestampRegex = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val offsetRegex = Regex("""^\[offset:\s*([+-]?\d+)\s*]$""", RegexOption.IGNORE_CASE)
    private val metadataTagRegex = Regex("""^\[[a-zA-Z]+:.*]$""")

    /**
     * Парсит текст в формате LRC в отсортированный список строк с таймкодами.
     * Возвращает пустой список, если в тексте нет валидных таймкодов.
     */
    fun parse(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        var offsetMs = 0L
        val parsed = mutableListOf<LyricLine>()

        for (rawLine in raw.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val offsetMatch = offsetRegex.matchEntire(trimmed)
            if (offsetMatch != null) {
                offsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                continue
            }

            val matches = timestampRegex.findAll(trimmed).toList()
            if (matches.isEmpty()) {
                if (metadataTagRegex.matches(trimmed)) continue
                continue
            }

            val text = timestampRegex.replace(trimmed, "").trim()
            for (m in matches) {
                val minutes = m.groupValues[1].toLongOrNull() ?: continue
                val seconds = m.groupValues[2].toLongOrNull() ?: continue
                val fracRaw = m.groupValues[3]
                val millis = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val totalMs = (minutes * 60_000L + seconds * 1_000L + millis - offsetMs).coerceAtLeast(0L)
                parsed.add(LyricLine(timeMs = totalMs, text = text))
            }
        }

        if (parsed.isEmpty()) return emptyList()
        parsed.sortBy { it.timeMs }

        // Объединяем двуязычные LRC-пары: две непустые строки на одном и том же таймкоде
        // трактуются как оригинал + перевод.
        val merged = ArrayList<LyricLine>(parsed.size)
        var i = 0
        while (i < parsed.size) {
            val current = parsed[i]
            if (i + 1 < parsed.size && parsed[i + 1].timeMs == current.timeMs) {
                val next = parsed[i + 1]
                when {
                    current.text.isNotBlank() && next.text.isNotBlank() -> {
                        merged.add(current.copy(translation = next.text))
                        i += 2
                    }
                    current.text.isBlank() && next.text.isNotBlank() -> {
                        merged.add(next)
                        i += 2
                    }
                    else -> {
                        merged.add(current)
                        i += 2
                    }
                }
            } else {
                merged.add(current)
                i += 1
            }
        }
        return merged
    }

    /**
     * Определяет, написан ли текст преимущественно на русском (кириллицей),
     * чтобы не предлагать перевод для русскоязычных песен.
     */
    fun isMostlyRussian(text: String): Boolean {
        var totalLetters = 0
        var cyrillicLetters = 0
        for (ch in text) {
            if (ch.isLetter()) {
                totalLetters++
                if (ch in '\u0400'..'\u04FF') {
                    cyrillicLetters++
                }
            }
        }
        return totalLetters > 0 && cyrillicLetters.toDouble() / totalLetters >= 0.35
    }

    /**
     * Строит плоский текст из LRC-строк (или возвращает исходный текст без лишних пустых краёв).
     */
    fun toPlainText(lines: List<LyricLine>): String =
        lines.map { it.text }.filter { it.isNotBlank() }.joinToString("\n")

    /**
     * Бинарный поиск индекса активной строки для текущей позиции воспроизведения [positionMs].
     * Возвращает -1, если воспроизведение ещё не дошло до первой строки.
     */
    fun findActiveLineIndex(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty() || positionMs < lines[0].timeMs) return -1
        var low = 0
        var high = lines.lastIndex
        var result = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timeMs <= positionMs) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }
}
