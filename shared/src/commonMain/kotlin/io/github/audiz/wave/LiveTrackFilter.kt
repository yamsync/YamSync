package io.github.audiz.wave

import io.github.audiz.models.FullTrackInfo

internal object LiveTrackFilter {
    fun isLivePerformanceTrack(track: FullTrackInfo, foldText: (String) -> String): Boolean {
        val versionNorm = track.version?.let(foldText)?.trim().orEmpty()
        if (versionNorm.isNotEmpty() && isLiveTagText(versionNorm)) return true

        val titleNorm = foldText(track.title)
        for (match in LIVE_PAREN_REGEX.findAll(titleNorm)) {
            val inner = match.groupValues[1].ifEmpty { match.groupValues[2] }
            if (isLiveTagText(inner)) return true
        }
        var trimmedTitle = titleNorm.trim()
        for (step in 0 until 2) {
            val suffixMatch = LIVE_TRAILING_SUFFIX_REGEX.find(trimmedTitle) ?: break
            val suffix = suffixMatch.groupValues[1]
            if (isLiveSuffixText(suffix)) return true
            trimmedTitle = trimmedTitle.substring(0, suffixMatch.range.first).trimEnd()
        }

        for (album in track.albums) {
            if (isLiveAlbum(album.title, album.year, album.genre, foldText)) return true
        }
        return false
    }

    private fun isLiveTagText(segment: String): Boolean {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return false
        if (NON_LIVE_PHRASE_REGEX.containsMatchIn(trimmed)) return false
        if (LIVE_TAG_REGEX.containsMatchIn(trimmed)) return true
        val lower = trimmed.lowercase()
        return LIVE_CYRILLIC_MARKERS.any { it in lower }
    }

    private fun isLiveSuffixText(segment: String): Boolean {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return false
        if (NON_LIVE_PHRASE_REGEX.containsMatchIn(trimmed)) return false
        if (LIVE_EXPLICIT_SUFFIX_REGEX.containsMatchIn(trimmed)) return true
        val lower = trimmed.lowercase()
        return LIVE_CYRILLIC_MARKERS.any { it in lower }
    }

    private fun isLiveAlbum(
        rawTitle: String,
        albumYear: Int?,
        albumGenre: String?,
        foldText: (String) -> String,
    ): Boolean {
        val title = foldText(rawTitle).trim()
        if (title.isEmpty()) return false
        // Studio albums bundled with a bonus live disc (e.g. "Album & Live from Wacken")
        // keep studio tracks clean; actual live bonus tracks are caught via title/version.
        if (DELUXE_BONUS_LIVE_ALBUM_REGEX.containsMatchIn(title)) return false
        if (!NON_LIVE_PHRASE_REGEX.containsMatchIn(title)) {
            if (LIVE_ALBUM_REGEX.containsMatchIn(title)) return true
            val lower = title.lowercase()
            if (LIVE_CYRILLIC_MARKERS.any { it in lower }) return true
        }
        if (albumYear != null && albumYear in 1960..2035 && !albumGenre.equals("soundtrack", ignoreCase = true)) {
            val match = BOOTLEG_PLACE_YEAR_ALBUM_REGEX.matchEntire(title)
            if (match != null) {
                val prefix = match.groupValues[1].trim()
                val titleYear = match.groupValues[2].toIntOrNull() ?: return false
                if (albumYear - titleYear >= BOOTLEG_ARCHIVE_MIN_YEAR_GAP &&
                    prefix.none(Char::isDigit) &&
                    !NON_BOOTLEG_ALBUM_WORDS_REGEX.containsMatchIn(prefix)
                ) {
                    val wordCount = prefix.split(BOOTLEG_WORD_SEP_REGEX).count { it.isNotBlank() }
                    if (wordCount in 1..3) return true
                }
            }
        }
        return false
    }

    private val LIVE_PAREN_REGEX = Regex("""\(([^()]*)\)|\[([^\[\]]*)\]""")
    private val LIVE_TRAILING_SUFFIX_REGEX = Regex("""\s+(?:[-–—|]|//)\s+([^-–—|]+)$""")
    private val NON_LIVE_PHRASE_REGEX = Regex(
        """\b(?:to\s+live|wanna\s+live|want\s+to\s+live|born\s+to\s+live|die\s+to\s+live|hard\s+to\s+live|how\s+to\s+live|way\s+to\s+live|place\s+to\s+live|reason\s+to\s+live|never\s+live|can'?t\s+live|don'?t\s+live|doesn'?t\s+live|still\s+live|will\s+live|let\s+me\s+live|live\s+(?:forever|your|my|our|their|the|this|a|again|and\s+let|and\s+learn|it\s+up|to\s+tell|for\s+today|for\s+you|with\s+you|without\s+you|by\s+the|like\s+a|free|fast|young|large|well|alone|together|here|there)|live\s+in\s+(?:you|me|us|my|our|your|his|her|their|a|the|love|peace|fear|sin|harmony|hope|darkness|shadows|hell|heaven|dreams|vain|silence|time)|live\s+on\s+(?:forever|my|your|the|a|love))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LIVE_TAG_REGEX = Regex(
        """\blive\b|\bin\s+concert\b|\bconcert\s+(?:version|recording|film|tour)\b|\bmtv\s+unplugged\b|\bunplugged\s+(?:in|at|from|live|concert|session)\b|\baudiotree\b|\btiny\s+desk\b|\bbbc\s+(?:live|radio\s+1\s+live|session)\b|\b(?:fm|radio|tv)\s+broadcast\b|\bsoundboard\b|\bbootleg\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LIVE_EXPLICIT_SUFFIX_REGEX = Regex(
        """^\s*live(?:\s*!|\s+(?:in|at|from|on|à|en|im|am|zu|version|recording|session|mix|tour|concert|show|(?:19|20)\d{2})\b|\s*$)|\blive(?:\s*!|\s+(?:19|20)\d{2})?\s*$|\bin\s+concert\b|\bmtv\s+unplugged\b|\bunplugged\s+(?:in|at|from|live|concert|session)\b|\baudiotree\b|\btiny\s+desk\b|\bbbc\s+(?:live|radio\s+1\s+live|session)\b|\b(?:fm|radio|tv)\s+broadcast\b|\bsoundboard\b|\bbootleg\b""",
        RegexOption.IGNORE_CASE,
    )
    private val DELUXE_BONUS_LIVE_ALBUM_REGEX = Regex(
        """(?:&|\+|\band\b|/)\s*(?:bonus\s+)?live\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LIVE_ALBUM_REGEX = Regex(
        """\blive\s+(?:in|at|from|on|à|en|im|am|zu|stadi|wacken|wembley|concert|album|sessions?|tour|show|recording|broadcast|(?:19|20)\d{2})\b|(?:^|[:\-–—(\[]\s*)live(?:\s*!|\s*(?:$|[)\]]))|^\s*\d+\s+live\b|\bin\s+concert\b|\bmtv\s+unplugged\b|\bunplugged\s+(?:in|at|from|live|concert|session)\b|\b(?:fm|radio|tv)\s+broadcast\b|\bsoundboard\b|\bbootleg\b|\baudiotree\b|\btiny\s+desk\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LIVE_CYRILLIC_MARKERS = listOf(
        "концертн",
        "концерт в ",
        "на концерте",
        "с концерта",
        "живой звук",
        "живое выступ",
        "лайв",
    )
    private val BOOTLEG_PLACE_YEAR_ALBUM_REGEX = Regex(
        """^\s*([A-Za-zÀ-ÿА-Яа-яЁё][A-Za-zÀ-ÿА-Яа-яЁё.' ,-]{1,32}?)\s*,?\s+(19[5-9]\d|20[0-2]\d)\s*$""",
    )
    private val BOOTLEG_WORD_SEP_REGEX = Regex("""[\s,]+""")
    private val NON_BOOTLEG_ALBUM_WORDS_REGEX = Regex(
        """\b(?:best|hits?|collection|anthology|remaster(?:ed)?|edition|anniversary|greatest|classic|classics|vol\.?|volume|part|pt\.?|chapter|episode|season|summer|winter|spring|autumn|fall|year|years|decade|mix|remix|trance|dance|rock|pop|metal|club|party|chill|lounge|music|sound|songs?|singles?|albums?|demos?|vault|archive|rarities|sessions?|tribute|presents?|super|mega|ultra|top|chart|award|eurovision|ost|soundtrack|score|symphony|opus|no\.?|number|wonder|woman|space|blade|runner|future|love|life|world|dreams?|memories|story|days?|nights?|return|project)\b""",
        RegexOption.IGNORE_CASE,
    )
    private const val BOOTLEG_ARCHIVE_MIN_YEAR_GAP = 5
}
