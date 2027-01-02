package io.github.audiz.wave

import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo

internal object WaveTrackQualityFilter {
    private const val MIN_ONLINE_TRACK_DURATION_MS = 85_000L
    private val TITLE_ARTIST_SEPARATORS = listOf(" - ", " — ", " – ", " / ")

    private val KIDS_DEFAULT_RADIO_ARTISTS = listOf(
        "cocomelon",
        "pinkfong",
        "super simple songs",
        "el payaso plim plim",
        "little baby bum",
        "babybus",
        "chuchu tv",
        "nunu tv",
        "liachacha",
        "blippi",
        "dave and ava",
        "nursery rhymes",
        "baby shark",
        "синий трактор",
        "малышарики",
        "фиксики",
        "барбоскины",
        "три кота",
    )

    private val LOW_QUALITY_TITLE_REGEX = Regex(
        """\b(?:over\s*slowed|slowed|sped\s*up|speed\s*up|nightcore|8d\s*audio|16d\s*audio|bootleg|mashup|mash\s*up|free\s*download|1\s*hour|10\s*hours?|karaoke|sound[- ]?a[- ]?like|remix\s+this\s+short|youtube\s+shorts?|audio\s+commentary|track[- ]by[- ]track|spoken\s+word|q\s*&\s*a\s+session|album\s+(?:sampler|preview|teaser)|official\s+(?:album\s+)?teaser|track\s+(?:sampler|preview))\b|(?:the\s+story\s+of|la\s+historia\s+de|l'histoire\s+de)\s+['"«]|\{[^}]*(?:slow|reverb)[^}]*\}|\bslowed\s*(?:\+|&|and)\s*reverb\b|\b(?:128|192|256|320)kbit|\b(?:10|174|285|396|417|432|528|639|741|852|963)\s*hz\b|\b(?:binaural|brainwave|solfeggio|white\s+noise|brown\s+noise|pink\s+noise|rain\s+sounds?|sleep\s+sounds?|meditation\s+music|asmr|audiobook)\b|\b(?:asot|abgt|fyh|fsoe|tatw|gdjb)\s*\d+\b|[\(\[]\s*(?:lyrics?|outro|intro|interlude|skit|beats\s+intro|service\s+for\s+dreamers|classic\s+selection|mix\s+cut|mixed)\s*[\)\]]|[\(\[][^\)\]]*\bdub(?:\s+mix)?\s*[\)\]]|^\s*intro(?:\s*\d+)?\s*$|(?:-\s*|\[\s*|\(\s*)(?:official\s+)?(?:music|lyric)s?\s+video\b|\blyrics?\s+video\b|\b(?:outro|interlude|skit)\s*$|\|\s*(?:female\s+|male\s+|acoustic\s+)?cover\b|#(?:shorts?|findamelody)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val LOW_QUALITY_ARTIST_REGEX = Regex(
        """\b(?:7clouds|tribute\s+band|studio\s+group|greatest\s+hits|the\s+big\s+80s\s+guys|classic\s+sounds|movie\s+sounds\s+unlimited|karaoke|cover\s+band|(?:80|90)'?s\s+hits|relax\s+bgm|best\s+music\s+relax|healing\s+frequencies|solfeggio|miracle\s+tones|body\s*&\s*spirit|binaural\s+beats|white\s+noise|sleep\s+music|study\s+music|meditation\s+music|nature\s+sounds?|lofi\s+sleep|lo-?fi\s+beats|jazzy\s+coffee)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun containsCyrillic(text: String): Boolean {
        for (ch in text) {
            if (ch in '\u0400'..'\u04FF') return true
        }
        return false
    }

    fun hasCyrillicText(track: FullTrackInfo): Boolean =
        containsCyrillic(track.title) || track.artists.any { containsCyrillic(it.name) }

    fun containsOtherNonLatinScript(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            val isOtherScript = code in 0x0590..0x08FF ||
                code in 0x0900..0x0EFF ||
                code in 0x3040..0x30FF ||
                code in 0x3400..0x4DBF ||
                code in 0x4E00..0x9FFF ||
                code in 0xAC00..0xD7AF
            if (isOtherScript) return true
        }
        return false
    }

    fun hasOtherNonLatinScript(track: FullTrackInfo): Boolean =
        containsOtherNonLatinScript(track.title) || track.artists.any { containsOtherNonLatinScript(it.name) }

    fun computeScriptRatios(
        likes: List<LikedTrackEntry>,
        fallbackArtistNames: Collection<String> = emptyList(),
    ): Pair<Float, Float> {
        val useFallback = likes.size < 10 && fallbackArtistNames.isNotEmpty()
        if (likes.isEmpty() && !useFallback) return 0f to 0f
        var cyrillic = 0
        var other = 0
        var total = 0
        for (entry in likes) {
            if (containsCyrillic(entry.artist) || containsCyrillic(entry.title)) cyrillic++
            if (containsOtherNonLatinScript(entry.artist) || containsOtherNonLatinScript(entry.title)) other++
            total++
        }
        if (useFallback) {
            for (name in fallbackArtistNames) {
                if (name.isBlank()) continue
                if (containsCyrillic(name)) cyrillic++
                if (containsOtherNonLatinScript(name)) other++
                total++
            }
        }
        if (total == 0) return 0f to 0f
        return (cyrillic.toFloat() / total.toFloat()) to (other.toFloat() / total.toFloat())
    }

    fun isKidsDefaultRadioTrack(track: FullTrackInfo): Boolean {
        val haystack = normalizeTrackTastePart(
            track.artists.joinToString(" ") { it.name } + " " + track.title
        )
        return KIDS_DEFAULT_RADIO_ARTISTS.any { it in haystack }
    }

    fun filterPoisonedRadioTracks(
        seed: FullTrackInfo?,
        tracks: List<FullTrackInfo>,
        userLikesCyrillicRatio: Float,
    ): List<FullTrackInfo> {
        if (tracks.isEmpty()) return tracks
        // When WEB_REMIX lacks radio data for a videoId, it returns a cold global default mix
        // containing kids channels alongside random spam.
        val seedIsKids = seed != null && isKidsDefaultRadioTrack(seed)
        if (!seedIsKids && tracks.any(::isKidsDefaultRadioTrack)) {
            return emptyList()
        }
        if (userLikesCyrillicRatio >= 0.20f) return tracks
        if (seed != null && hasCyrillicText(seed)) return tracks
        var cyrillicCount = 0
        for (t in tracks) {
            if (hasCyrillicText(t)) cyrillicCount++
        }
        val ratio = cyrillicCount.toFloat() / tracks.size.toFloat()
        if (ratio < 0.40f) return tracks
        val clean = tracks.filterNot(::hasCyrillicText)
        // If almost the entire response is regional backfill, discard the polluted response.
        return if (clean.size >= 3) clean else emptyList()
    }

    fun extractTitleArtistPrefix(title: String): String {
        for (sep in TITLE_ARTIST_SEPARATORS) {
            val idx = title.indexOf(sep)
            if (idx >= 3) {
                val candidate = normalizeTrackTastePart(title.substring(0, idx))
                if (candidate.length >= 3) return candidate
            }
        }
        return ""
    }

    fun effectiveArtistKey(track: FullTrackInfo, knownArtists: Set<String> = emptySet()): String {
        val primary = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
        if (knownArtists.isNotEmpty()) {
            val titlePrefix = extractTitleArtistPrefix(track.title)
            if (titlePrefix.isNotEmpty() && titlePrefix != primary && titlePrefix in knownArtists) {
                return titlePrefix
            }
        }
        return primary
    }

    fun capSameArtistPerSeed(tracks: List<FullTrackInfo>, maxPerArtist: Int = 3): List<FullTrackInfo> {
        if (tracks.size <= maxPerArtist || maxPerArtist <= 0) return tracks
        val knownArtists = tracks.mapNotNullTo(HashSet()) { t ->
            normalizeTrackTastePart(t.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }
        }
        val counts = HashMap<String, Int>(tracks.size)
        val result = ArrayList<FullTrackInfo>(tracks.size)
        for (track in tracks) {
            val artist = effectiveArtistKey(track, knownArtists)
            if (artist.isNotEmpty()) {
                val next = (counts[artist] ?: 0) + 1
                if (next > maxPerArtist) continue
                counts[artist] = next
            }
            result.add(track)
        }
        return result
    }

    fun isLowQualityArtistName(rawName: String): Boolean =
        LOW_QUALITY_ARTIST_REGEX.containsMatchIn(foldFancyLatin(rawName))

    fun isLowQualityUpload(track: FullTrackInfo): Boolean {
        val titleNorm = foldFancyLatin(track.title)
        val artistNorm = foldFancyLatin(track.artists.joinToString(" ") { it.name })
        return LOW_QUALITY_TITLE_REGEX.containsMatchIn(titleNorm) ||
            LOW_QUALITY_ARTIST_REGEX.containsMatchIn(artistNorm) ||
            isKidsDefaultRadioTrack(track)
    }

    fun isLivePerformanceTrack(track: FullTrackInfo): Boolean =
        LiveTrackFilter.isLivePerformanceTrack(track, ::foldFancyLatin)

    fun isShortNonMusicClip(track: FullTrackInfo): Boolean =
        track.durationMs in 1L until MIN_ONLINE_TRACK_DURATION_MS

    fun trackTasteKeys(track: FullTrackInfo): List<String> {
        val artists = track.artists.map { it.name }
        return buildTrackTasteLookupKeys(artists.joinToString(", "), track.title, artists, track.version)
    }

    private fun foldFancyLatin(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c in '\uD800'..'\uDBFF' && i + 1 < raw.length && raw[i + 1] in '\uDC00'..'\uDFFF') {
                val cp = 0x10000 + ((c.code - 0xD800) shl 10) + (raw[i + 1].code - 0xDC00)
                if (cp in 0x1D400..0x1D6A3) {
                    val idx = (cp - 0x1D400) % 52
                    sb.append(if (idx < 26) ('A'.code + idx).toChar() else ('a'.code + idx - 26).toChar())
                } else {
                    sb.append(c).append(raw[i + 1])
                }
                i += 2
                continue
            }
            when (c.code) {
                in 0xFF21..0xFF3A -> sb.append(('A'.code + (c.code - 0xFF21)).toChar())
                in 0xFF41..0xFF5A -> sb.append(('a'.code + (c.code - 0xFF41)).toChar())
                else -> sb.append(c)
            }
            i++
        }
        return sb.toString()
    }
}
