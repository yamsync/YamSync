package io.github.audiz.external.youtube

data class NormalizedYouTubeTrackMeta(
    val title: String,
    val artists: List<String>,
)

object YouTubeTrackMetadataNormalizer {
    private val TOPIC_SUFFIX_REGEX = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)
    private val OFFICIAL_ARTIST_SUFFIX_REGEX = Regex(
        """\s*(?:\(official\)|\[official\]|official)$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_DECOR_REGEX = Regex("""[\u2728\uD83D\uDD25\u2B50\uD83C\uDFB5\uD83C\uDFB6]+$""")
    private val WHITESPACE_REGEX = Regex("""\s+""")

    private val PAREN_BRACKET_REGEX = Regex("""\(([^()]*)\)""")
    private val SQUARE_BRACKET_REGEX = Regex("""\[([^\[\]]*)\]""")

    private val KEEP_MUSIC_TAG_REGEX = Regex(
        """\b(remix|mix|flip|edit|re-?edit|version|live|acoustic|cover|remaster|remastered|""" +
            """instrumental|slowed|reverb|demo|unplugged|extended|radio|club|dub|feat|ft|""" +
            """part|pt|from|bonus|session|sessions|symphonic|orchestra|tribute|mashup|karaoke|""" +
            """rework|vip|deluxe|explicit|clean|single|album|soundtrack|ost|intro|outro|""" +
            """anniversary|acústico|spanish|french|russian|japanese|english|italian|german|""" +
            """rap|guitar|piano|vocal|bootleg|sped\s*up|nightcore|432\s*hz|8d)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val VIDEO_BRACKET_EXACT_REGEX = Regex(
        """^(?:official(?:\s+(?:music|lyric|lyrics|hd|4k|uhd|audio|visuali[sz]er))*\s*(?:video|audio|visuali[sz]er|mv|m/v)|""" +
            """(?:4k|hd|hq|uhd)\s+official(?:\s+music)?\s*(?:video|audio)|""" +
            """official(?:\s+music)?\s*(?:video|audio)\s*(?:4k|hd|hq|uhd)?|""" +
            """(?:music|lyric|lyrics|full|retrowave\s+music|synthwave\s+music)\s*video|""" +
            """clip\s+officiel|official\s+clip|""" +
            """audio|official\s+audio|full\s+audio|hd|hq|4k|8k|uhd|mv|m/v|vod|visuali[sz]er|""" +
            """128kbit_aac|no\s+ads|closed\s+captioned|dir\s*:.*|directed\s+by\s+.*)$""",
        RegexOption.IGNORE_CASE,
    )

    private val VIDEO_BRACKET_CONTAINS_REGEX = Regex(
        """\b(official\s*(?:music\s*)?(?:video|audio)|lyric\s*video|music\s*video|clip\s+officiel|128kbit|no\s+ads|closed\s+captioned)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val TRAILING_SLASH_NOISE_REGEX = Regex(
        """\s*//\s*(?:copyright\s+safe.*|royalty\s+free.*|no\s+copyright.*|hd\s+asmr.*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_PROMO_STARS_REGEX = Regex("""\s*\*\*[^*]+\*\*\s*$""")
    private val TRAILING_PIPE_OR_DASH_VIDEO_REGEX = Regex(
        """\s*(?:\|+|\s+[-–—])\s*(?:official(?:\s+music)?\s*(?:video|audio)|music\s*video|lyric\s*video|audio\s*edit)\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_BARE_OFFICIAL_REGEX = Regex(
        """\s+official(?:\s+music)?\s*(?:video|audio)\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val DUPLICATE_FEAT_TAIL_REGEX = Regex(
        """(\b(?:ft\.?|feat\.?)\s+[^(\[]+?)\s+\1\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_TRACK_NUMBER_REGEX = Regex("""^\d{2}\s*[-–—]\s+""")

    private val COLLAB_START_REGEX = Regex("""^(?:feat|ft|and|x|vs|pres|with)\b""", RegexOption.IGNORE_CASE)
    private val ARTIST_SPLIT_REGEX = Regex("""\s*(?:,|&|\bfeat\.?\b|\bft\.?\b|\band\b|\bpres\.?\b|\bx\b)\s*""", RegexOption.IGNORE_CASE)
    private val LEFT_COLLAB_MARKER_REGEX = Regex("""\b(?:feat\.?|ft\.?|vs\.?|pres\.?)\b|&""", RegexOption.IGNORE_CASE)
    private val REMIX_MARKER_REGEX = Regex(
        """\b(remix|flip|edit|re-?edit|bootleg|rework|cover|mix)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val CHANNEL_KEYWORD_REGEX = Regex(
        """\b(records|recordings|music|label|publishing|soundtracks|media|tv|studio|studios|""" +
            """channel|remake|beatz|editz|official|vevo|audiotree|gems|audio|productions|""" +
            """entertainment|group|network|promo|uploads|mixes|vibes|trance|rock|klassik|""" +
            """chanting|fossils)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CAMEL_CASE_REGEX = Regex("""[a-z][A-Z]""")
    private val ALT_CASE_REGEX = Regex("""[a-z][A-Z][a-z][A-Z]""")
    private val LOWER_NICK_SEP_REGEX = Regex("""^[a-z0-9]+[-_][a-z0-9]+$""")
    private val DIGIT_IN_WORD_REGEX = Regex("""[a-zA-Z]\d|\d[a-zA-Z]""")

    private val VERSION_RIGHT_EXACT_REGEX = Regex(
        """^(?:swedish\s+single\s+edit|single\s+edit|radio\s+edit|extended\s+(?:mix|version)|""" +
            """official(?:\s*-\s*\d{4})?|remaster(?:ed)?(?:\s*\d{4})?|\d{4}\s+remaster(?:ed)?|""" +
            """bonus\s+track|acoustic(?:\s+version)?|live|demo|instrumental|war\s+chant|""" +
            """(?:i|ii|iii|iv|v)\s+modo|part\s*(?:\d+|[ivx]+)|pt\.?\s*(?:\d+|[ivx]+)|""" +
            """best\s+part\b.*|original\s+mix|club\s+mix|dub\s+mix)$""",
        RegexOption.IGNORE_CASE,
    )
    private val VERSION_RIGHT_PREFIX_REGEX = Regex(
        """^(?:official|remaster|single\s+edit|version|edit|live|cover|bonus|\d{4}\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val TRAILING_LIVE_OR_COVER_REGEX = Regex("""\b(?:live|cover)\s*$""", RegexOption.IGNORE_CASE)

    private val BAD_LEFT_PREFIX_REGEX = Regex(
        """^(?:phase\s+\d+|part\s+(?:\d+|[ivx]+)|pt\.?\s*(?:\d+|[ivx]+)|track\s+\d+|""" +
            """chapter\s+\d+|act\s+\d+|royalty\s+free\b|no\s+copyright\b|80s\s+|90s\s+)""",
        RegexOption.IGNORE_CASE,
    )

    fun normalize(
        rawTitle: String,
        rawArtists: List<String>,
        isTrustedArtist: Boolean,
        wasTopic: Boolean,
        hasAlbum: Boolean,
    ): NormalizedYouTubeTrackMeta {
        val originalTitle = rawTitle.replace('\u00A0', ' ').trim()
        if (originalTitle.isEmpty()) {
            return NormalizedYouTubeTrackMeta(title = originalTitle, artists = rawArtists)
        }

        val detectedTopic = wasTopic || rawArtists.any { TOPIC_SUFFIX_REGEX.containsMatchIn(it) }
        val cleanedArtists = cleanArtists(rawArtists)
        val (titleWithoutNoise, hadVideoNoise) = stripVideoNoise(originalTitle)
        val workingTitle = stripLeadingTrackNumber(titleWithoutNoise)

        val split = splitTopLevelDash(workingTitle)
        if (split != null) {
            val (left, right) = split
            if (right.length >= 2) {
                // Scenario A: title repeats the artist ("Artist - Song").
                if (matchesAnyArtist(left, cleanedArtists)) {
                    val finalTitle = stripSurroundingQuotes(right).ifEmpty { right }
                    val finalArtists = chooseBetterArtistsOnDuplicate(left, cleanedArtists)
                    return NormalizedYouTubeTrackMeta(title = finalTitle, artists = finalArtists)
                }

                // Scenario B: remixer channel uploaded "Original Artist - Song (Channel Remix)".
                if (!detectedTopic && !hasAlbum && cleanedArtists.size == 1 && !isBadLeftPrefix(left)) {
                    if (isArtistMentionedAsRemixerInBrackets(cleanedArtists.first(), right)) {
                        val finalTitle = stripSurroundingQuotes(right).ifEmpty { right }
                        return NormalizedYouTubeTrackMeta(title = finalTitle, artists = listOf(left))
                    }
                }

                // Scenario C: untrusted channel/label uploaded "Real Artist - Song".
                if (!detectedTopic && !hasAlbum && !isTrustedArtist &&
                    canSafelySplitChannelTitle(left, right, rawArtists, cleanedArtists, hadVideoNoise)
                ) {
                    val finalTitle = stripSurroundingQuotes(right).ifEmpty { right }
                    return NormalizedYouTubeTrackMeta(title = finalTitle, artists = listOf(left))
                }
            }
        }

        val finalTitle = if (workingTitle != titleWithoutNoise && split == null) {
            workingTitle
        } else {
            titleWithoutNoise
        }
        return NormalizedYouTubeTrackMeta(
            title = finalTitle.ifEmpty { originalTitle },
            artists = cleanedArtists,
        )
    }

    private fun cleanArtists(rawArtists: List<String>): List<String> {
        val result = ArrayList<String>(rawArtists.size)
        for (raw in rawArtists) {
            val trimmed = raw.replace('\u00A0', ' ').trim()
            if (trimmed.isEmpty()) continue
            var cleaned = TOPIC_SUFFIX_REGEX.replace(trimmed, "")
            cleaned = OFFICIAL_ARTIST_SUFFIX_REGEX.replace(cleaned, "")
            cleaned = TRAILING_DECOR_REGEX.replace(cleaned, "")
            cleaned = WHITESPACE_REGEX.replace(cleaned, " ").trim()
            result.add(cleaned.ifEmpty { trimmed })
        }
        return result
    }

    private fun stripVideoNoise(title: String): Pair<String, Boolean> {
        var hadNoise = false

        fun cleanBracket(match: MatchResult): String {
            val inner = match.groupValues[1].trim()
            if (inner.isEmpty()) return match.value
            if (VIDEO_BRACKET_EXACT_REGEX.matches(inner)) {
                hadNoise = true
                return " "
            }
            if (!KEEP_MUSIC_TAG_REGEX.containsMatchIn(inner) && VIDEO_BRACKET_CONTAINS_REGEX.containsMatchIn(inner)) {
                hadNoise = true
                return " "
            }
            return match.value
        }

        var result = PAREN_BRACKET_REGEX.replace(title, ::cleanBracket)
        result = SQUARE_BRACKET_REGEX.replace(result, ::cleanBracket)

        fun applyTailRegex(regex: Regex) {
            val updated = regex.replace(result, "")
            if (updated != result) {
                hadNoise = true
                result = updated
            }
        }

        applyTailRegex(TRAILING_SLASH_NOISE_REGEX)
        applyTailRegex(TRAILING_PROMO_STARS_REGEX)
        applyTailRegex(TRAILING_PIPE_OR_DASH_VIDEO_REGEX)
        applyTailRegex(TRAILING_BARE_OFFICIAL_REGEX)

        result = DUPLICATE_FEAT_TAIL_REGEX.replace(result, "$1")
        result = WHITESPACE_REGEX.replace(result, " ").trim()
        return (result.ifEmpty { title }) to hadNoise
    }

    private fun stripLeadingTrackNumber(title: String): String {
        val stripped = LEADING_TRACK_NUMBER_REGEX.replaceFirst(title, "").trim()
        return if (stripped.length >= 3) stripped else title
    }

    private fun splitTopLevelDash(title: String): Pair<String, String>? {
        var depth = 0
        var i = 0
        val n = title.length
        while (i < n) {
            val ch = title[i]
            when {
                ch == '(' || ch == '[' -> depth++
                (ch == ')' || ch == ']') && depth > 0 -> depth--
                depth == 0 && (ch == '-' || ch == '–' || ch == '—') &&
                    i > 0 && i + 1 < n && title[i - 1] == ' ' && title[i + 1] == ' ' -> {
                    val left = title.substring(0, i).trim()
                    val right = title.substring(i + 1).trim()
                    if (left.isNotEmpty() && right.isNotEmpty()) {
                        return left to right
                    }
                }
            }
            i++
        }
        return null
    }

    private fun matchesAnyArtist(left: String, artists: List<String>): Boolean {
        if (artists.isEmpty()) return false
        val normLeft = normalizeWords(left)
        val compactLeft = normalizeCompact(left)
        if (normLeft.isEmpty()) return false

        val joinedArtists = artists.joinToString(" ")
        val normJoined = normalizeWords(joinedArtists)
        val compactJoined = normalizeCompact(joinedArtists)
        if (normLeft == normJoined || compactLeft == compactJoined) return true

        val leftParts = ARTIST_SPLIT_REGEX.split(left).map(::normalizeWords).filter { it.isNotEmpty() }
        val artistParts = artists
            .flatMap { ARTIST_SPLIT_REGEX.split(it) }
            .map(::normalizeWords)
            .filter { it.isNotEmpty() }

        if (artistParts.size >= 2 && artistParts.all { ap ->
                leftParts.any { lp -> lp == ap || (ap.length >= 4 && ap in lp) }
            }
        ) {
            return true
        }

        for (artist in artists) {
            val normArtist = normalizeWords(artist)
            val compactArtist = normalizeCompact(artist)
            if (normArtist.isEmpty()) continue
            if (normLeft == normArtist || compactLeft == compactArtist) return true
            if (normLeft.startsWith("$normArtist ")) {
                val rest = normLeft.substring(normArtist.length + 1)
                if (COLLAB_START_REGEX.containsMatchIn(rest)) return true
            }
            if (normArtist.length >= 3 && normArtist in leftParts) return true
        }
        return false
    }

    private fun chooseBetterArtistsOnDuplicate(left: String, cleanedArtists: List<String>): List<String> {
        if (cleanedArtists.size == 1) {
            val single = cleanedArtists.first()
            // Prefer cleanly spaced/cased artist from title prefix over squashed handle (e.g. "taylordayne" -> "Taylor Dayne").
            if (' ' !in single && ' ' in left && normalizeCompact(single) == normalizeCompact(left)) {
                return listOf(left)
            }
        }
        return cleanedArtists
    }

    private fun isArtistMentionedAsRemixerInBrackets(artist: String, right: String): Boolean {
        val normArtist = normalizeWords(artist)
        if (normArtist.length < 3) return false
        val brackets = PAREN_BRACKET_REGEX.findAll(right).map { it.groupValues[1] } +
            SQUARE_BRACKET_REGEX.findAll(right).map { it.groupValues[1] }
        return brackets.any { inside ->
            normArtist in normalizeWords(inside) && REMIX_MARKER_REGEX.containsMatchIn(inside)
        }
    }

    private fun canSafelySplitChannelTitle(
        left: String,
        right: String,
        rawArtists: List<String>,
        cleanedArtists: List<String>,
        hadVideoNoise: Boolean,
    ): Boolean {
        if (left.length > 55 || "..." in left || isBadLeftPrefix(left)) return false
        val rightMain = right.substringBefore('|').trim().ifEmpty { right }
        if (VERSION_RIGHT_EXACT_REGEX.matches(rightMain)) return false
        if (VERSION_RIGHT_PREFIX_REGEX.containsMatchIn(rightMain)) return false
        if (TRAILING_LIVE_OR_COVER_REGEX.containsMatchIn(rightMain)) return false

        // Do not replace artist with Left when the channel name itself is credited in the track segment (e.g. cover attribution),
        // while still allowing live session tails after "|" such as "New Constellations - Hot Blooded | Audiotree Live".
        val normRightMain = normalizeWords(rightMain)
        if (cleanedArtists.any { a ->
                val na = normalizeWords(a)
                na.length >= 3 && na in normRightMain
            }
        ) {
            return false
        }

        val hasCollabInLeft = LEFT_COLLAB_MARKER_REGEX.containsMatchIn(left)
        val channelLike = rawArtists.any(::looksLikeChannelOrLabel)
        return channelLike || hadVideoNoise || hasCollabInLeft
    }

    private fun isBadLeftPrefix(left: String): Boolean {
        if (BAD_LEFT_PREFIX_REGEX.containsMatchIn(left)) return true
        return left.none { it.isLetter() }
    }

    private fun looksLikeChannelOrLabel(rawArtist: String): Boolean {
        val trimmed = rawArtist.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.equals("YouTube Music", ignoreCase = true) ||
            trimmed.equals("Various Artists", ignoreCase = true)
        ) {
            return true
        }
        if (CHANNEL_KEYWORD_REGEX.containsMatchIn(trimmed)) return true
        if (' ' !in trimmed && CAMEL_CASE_REGEX.containsMatchIn(trimmed)) return true
        if (ALT_CASE_REGEX.containsMatchIn(trimmed)) return true
        if (LOWER_NICK_SEP_REGEX.matches(trimmed)) return true
        if (DIGIT_IN_WORD_REGEX.containsMatchIn(trimmed) && ('_' in trimmed || '-' in trimmed || trimmed == trimmed.uppercase() || trimmed == trimmed.lowercase())) {
            return true
        }
        if (' ' !in trimmed && trimmed.length >= 2 && trimmed.all { it.isUpperCase() || !it.isLetter() } && trimmed.any { it.isLetter() }) {
            return true
        }
        return false
    }

    private fun stripSurroundingQuotes(text: String): String {
        val t = text.trim()
        if (t.length >= 2) {
            val first = t.first()
            val last = t.last()
            if ((first == '\'' && last == '\'') ||
                (first == '"' && last == '"') ||
                (first == '“' && last == '”')
            ) {
                return t.substring(1, t.length - 1).trim()
            }
        }
        return t
    }

    private fun normalizeWords(value: String): String {
        val sb = StringBuilder(value.length)
        var prevSpace = true
        for (ch in value) {
            val lower = ch.lowercaseChar().let { if (it == 'ё') 'е' else it }
            if (lower.isLetterOrDigit()) {
                sb.append(lower)
                prevSpace = false
            } else if (!prevSpace) {
                sb.append(' ')
                prevSpace = true
            }
        }
        return sb.toString().trim()
    }

    private fun normalizeCompact(value: String): String {
        val sb = StringBuilder(value.length)
        for (ch in value) {
            val lower = ch.lowercaseChar().let { if (it == 'ё') 'е' else it }
            if (lower.isLetterOrDigit()) {
                sb.append(lower)
            }
        }
        return sb.toString()
    }
}
