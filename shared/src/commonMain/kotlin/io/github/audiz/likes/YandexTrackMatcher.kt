package io.github.audiz.likes

import io.github.audiz.external.isExternalTrackId
import io.github.audiz.external.youtube.YouTubeTrackMetadataNormalizer
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.TrackInfo
import kotlin.math.abs

internal object YandexTrackMatcher {
    private enum class VariantFlag {
        COVER,
        KARAOKE,
        INSTRUMENTAL,
        REMIX,
        LIVE,
        ACOUSTIC,
        SPEED,
        DEMO,
        ORCHESTRAL,
    }

    private data class NormalizedTrack(
        val rawTitle: String,
        val baseTitleWords: String,
        val baseTitleCompact: String,
        val versionWords: String,
        val primaryArtistWords: String,
        val primaryArtistCompact: String,
        val artistsWords: List<String>,
        val artistsCompact: List<String>,
        val strictVariants: Set<VariantFlag>,
        val remixQualifierTokens: Set<String>,
        val isRemaster: Boolean,
        val hasTributeArtist: Boolean,
        val durationMs: Long,
    )

    private val ARTIST_SPLIT_REGEX = Regex("""\s*(?:,|&|\bfeat\.?\b|\bft\.?\b|\bwith\b|\bx\b|×|\bvs\.?\b|\band\b)\s*""", RegexOption.IGNORE_CASE)
    private val FEAT_BRACKET_REGEX = Regex("""\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring|with|при\s+уч\.?)\s+[^\)\]]+[\)\]]""", RegexOption.IGNORE_CASE)
    private val FEAT_TAIL_REGEX = Regex("""\s+(?:feat\.?|ft\.?|featuring|при\s+уч\.?)\s+.+$""", RegexOption.IGNORE_CASE)
    private val BRACKET_CONTENT_REGEX = Regex("""[\(\[]([^\)\]]+)[\)\]]""")
    private val TRAILING_VERSION_DASH_REGEX = Regex(
        """\s+[-–—]\s+(?:\d{4}\s+)?(?:remaster(?:ed)?(?:\s+\d{4})?|radio\s+edit|single\s+edit|single\s+version|album\s+version|explicit|clean|deluxe|bonus\s+track|live|acoustic|instrumental|remix|extended(?:\s+mix|\s+version)?).*$""",
        RegexOption.IGNORE_CASE,
    )
    private val STRIPPABLE_BRACKET_REGEX = Regex(
        """\b(remaster(?:ed)?|deluxe|explicit|clean|single(?:\s+version|\s+edit)?|radio\s+edit|album\s+version|bonus\s+track|original\s+mix|mono|stereo|anniversary|edition|remix|ремикс|mix|flip|bootleg|rework|live|лайв|unplugged|acoustic|акустика|acústico|cover|кавер|karaoke|караоке|tribute|трибьют|instrumental|инструментал|slowed|sped\s*up|speed\s*up|nightcore|reverb|demo|демо|extended|orchestral|symphonic|8-?bit|lullaby|version)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val COVER_REGEX = Regex("""\b(cover|кавер|tribute|трибьют|in\s+the\s+style\s+of|made\s+famous\s+by|originally\s+performed)\b""", RegexOption.IGNORE_CASE)
    private val KARAOKE_REGEX = Regex("""\b(karaoke|караоке|backing\s+track|минус(?:овка)?)\b""", RegexOption.IGNORE_CASE)
    private val INSTRUMENTAL_REGEX = Regex("""\b(instrumental|инструментал|piano\s+version|lullaby|music\s+box|8-?bit|chiptune)\b""", RegexOption.IGNORE_CASE)
    private val REMIX_REGEX = Regex("""\b(remix|ремикс|bootleg|rework|flip|club\s+mix|dub\s+mix|vip\s+mix|mashup)\b""", RegexOption.IGNORE_CASE)
    private val LIVE_REGEX = Regex("""\b(live|лайв|концерт|unplugged|audiotree|tiny\s+desk)\b""", RegexOption.IGNORE_CASE)
    private val ACOUSTIC_REGEX = Regex("""\b(acoustic|акустика|acústico)\b""", RegexOption.IGNORE_CASE)
    private val SPEED_REGEX = Regex("""\b(slowed|sped\s*up|speed\s*up|nightcore|8d|432\s*hz)\b""", RegexOption.IGNORE_CASE)
    private val DEMO_REGEX = Regex("""\b(demo|демо)\b""", RegexOption.IGNORE_CASE)
    private val ORCHESTRAL_REGEX = Regex("""\b(orchestral|symphonic|симфоническ\w*)\b""", RegexOption.IGNORE_CASE)
    private val REMASTER_REGEX = Regex("""\b(remaster(?:ed)?)\b""", RegexOption.IGNORE_CASE)
    private val TRIBUTE_ARTIST_REGEX = Regex("""\b(karaoke|караоке|tribute|трибьют|lullaby|8-?bit|cover\s+band|made\s+famous|backing\s+tracks?)\b""", RegexOption.IGNORE_CASE)
    private val REMIX_STOPWORDS = setOf(
        "remix", "ремикс", "mix", "edit", "version", "extended", "radio", "club", "dub",
        "vip", "bootleg", "rework", "flip", "official", "the", "a", "an", "and",
    )

    fun buildSearchQuery(source: FullTrackInfo): String {
        val cleaned = normalizeSourceMeta(source)
        val artist = cleaned.artists.firstOrNull()?.trim().orEmpty()
        val title = cleaned.title.trim()
        val version = source.version?.trim()?.takeIf { it.isNotBlank() && !title.contains(it, ignoreCase = true) }
        return listOfNotNull(
            artist.takeIf { it.isNotEmpty() },
            title.takeIf { it.isNotEmpty() },
            version,
        ).joinToString(" ").trim()
    }

    fun selectCandidateIds(
        source: FullTrackInfo,
        searchTracks: List<TrackInfo>,
        maxCandidates: Int = 4,
    ): List<String> {
        if (searchTracks.isEmpty() || maxCandidates <= 0) return emptyList()
        val src = normalizeTrack(source, isExternalSource = isExternalLike(source.id))
        if (src.baseTitleWords.isBlank() || src.primaryArtistWords.isBlank()) return emptyList()

        return searchTracks.asSequence()
            .filter { it.available }
            .mapNotNull { candidate ->
                val ref = parseProviderTrackRef(candidate.id)
                if (ref?.provider != PROVIDER_YANDEX) return@mapNotNull null
                val full = candidate.toFullTrackInfo().copy(albums = candidate.albums)
                val score = scoreCandidate(src, normalizeTrack(full, isExternalSource = false))
                if (score == null) null else ref.id to score
            }
            .sortedByDescending { it.second }
            .map { it.first }
            .distinct()
            .take(maxCandidates)
            .toList()
    }

    fun selectBestMatch(
        source: FullTrackInfo,
        candidates: List<FullTrackInfo>,
    ): FullTrackInfo? {
        if (candidates.isEmpty()) return null
        val src = normalizeTrack(source, isExternalSource = isExternalLike(source.id))
        if (src.baseTitleWords.isBlank() || src.primaryArtistWords.isBlank()) return null

        var bestTrack: FullTrackInfo? = null
        var bestScore = Int.MIN_VALUE
        for (candidate in candidates) {
            if (!candidate.available) continue
            val ref = parseProviderTrackRef(candidate.id)
            if (ref?.provider != PROVIDER_YANDEX) continue
            val score = scoreCandidate(src, normalizeTrack(candidate, isExternalSource = false)) ?: continue
            if (score > bestScore) {
                bestScore = score
                bestTrack = candidate
            }
        }
        return bestTrack
    }

    private fun isExternalLike(trackId: String): Boolean =
        isExternalTrackId(trackId) || trackId.startsWith("liked:")

    private fun normalizeSourceMeta(source: FullTrackInfo): Pair<String, List<String>> {
        val rawArtists = source.artists.map { it.name }.filter { it.isNotBlank() }
        val normalized = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = source.title,
            rawArtists = rawArtists,
            isTrustedArtist = !isExternalLike(source.id),
            wasTopic = false,
            hasAlbum = source.albums.isNotEmpty(),
        )
        return normalized.title to normalized.artists
    }

    private val Pair<String, List<String>>.title: String get() = first
    private val Pair<String, List<String>>.artists: List<String> get() = second

    private fun normalizeTrack(track: FullTrackInfo, isExternalSource: Boolean): NormalizedTrack {
        val rawArtists = track.artists.map { it.name }.filter { it.isNotBlank() }
        val (cleanTitle, cleanArtists) = if (isExternalSource) {
            normalizeSourceMeta(track)
        } else {
            track.title.trim() to rawArtists
        }

        val combinedVersionText = buildString {
            append(cleanTitle)
            if (!track.version.isNullOrBlank()) {
                append(' ')
                append(track.version)
            }
        }
        val albumTitle = track.albums.firstOrNull()?.title.orEmpty()
        val fullArtistText = cleanArtists.joinToString(" ")

        val strictVariants = detectStrictVariants(combinedVersionText, albumTitle)
        val remixQualifiers = if (VariantFlag.REMIX in strictVariants) {
            extractRemixQualifierTokens(cleanTitle, track.version)
        } else {
            emptySet()
        }

        val baseTitle = stripTitleVariants(cleanTitle)
        val baseTitleWords = normalizeWords(baseTitle)
        val baseTitleCompact = normalizeCompact(baseTitle)
        val versionWords = normalizeWords(track.version.orEmpty())

        val artistTokens = LinkedHashSet<String>()
        val artistCompacts = LinkedHashSet<String>()
        for (artist in cleanArtists) {
            val wholeW = normalizeWords(artist)
            val wholeC = normalizeCompact(artist)
            if (wholeW.isNotEmpty()) artistTokens.add(wholeW)
            if (wholeC.isNotEmpty()) artistCompacts.add(wholeC)
            for (part in ARTIST_SPLIT_REGEX.split(artist)) {
                val w = normalizeWords(part)
                val c = normalizeCompact(part)
                if (w.isNotEmpty()) artistTokens.add(w)
                if (c.isNotEmpty()) artistCompacts.add(c)
            }
        }
        val primaryRaw = cleanArtists.firstOrNull()?.let { first ->
            ARTIST_SPLIT_REGEX.split(first).firstOrNull { it.isNotBlank() } ?: first
        }.orEmpty()

        return NormalizedTrack(
            rawTitle = cleanTitle,
            baseTitleWords = baseTitleWords,
            baseTitleCompact = baseTitleCompact,
            versionWords = versionWords,
            primaryArtistWords = normalizeWords(primaryRaw),
            primaryArtistCompact = normalizeCompact(primaryRaw),
            artistsWords = artistTokens.toList(),
            artistsCompact = artistCompacts.toList(),
            strictVariants = strictVariants,
            remixQualifierTokens = remixQualifiers,
            isRemaster = REMASTER_REGEX.containsMatchIn(combinedVersionText),
            hasTributeArtist = TRIBUTE_ARTIST_REGEX.containsMatchIn(fullArtistText),
            durationMs = track.durationMs.coerceAtLeast(0L),
        )
    }

    private fun scoreCandidate(src: NormalizedTrack, cand: NormalizedTrack): Int? {
        if (cand.baseTitleWords.isBlank() || cand.artistsWords.isEmpty()) return null
        if (cand.hasTributeArtist && !src.hasTributeArtist) return null
        if (src.strictVariants != cand.strictVariants) return null

        if (VariantFlag.REMIX in src.strictVariants &&
            src.remixQualifierTokens.isNotEmpty() &&
            cand.remixQualifierTokens.isNotEmpty() &&
            src.remixQualifierTokens.none { it in cand.remixQualifierTokens }
        ) {
            return null
        }

        if (!titlesMatch(src, cand)) return null
        val artistMatchScore = matchArtists(src, cand) ?: return null

        val durationPenalty = if (src.durationMs > 0L && cand.durationMs > 0L) {
            val delta = abs(src.durationMs - cand.durationMs)
            val maxAllowedDelta = maxOf(7_000L, (src.durationMs * 8L) / 100L).coerceAtMost(15_000L)
            if (delta > maxAllowedDelta) return null
            (delta / 1_000L).toInt()
        } else {
            0
        }

        var score = 100 + artistMatchScore - durationPenalty
        if (src.versionWords.isNotEmpty() && src.versionWords == cand.versionWords) {
            score += 40
        }
        if (src.isRemaster == cand.isRemaster) {
            score += 8
        } else if (!cand.isRemaster) {
            score += 5
        }
        return score
    }

    private fun titlesMatch(src: NormalizedTrack, cand: NormalizedTrack): Boolean {
        if (src.baseTitleWords == cand.baseTitleWords) return true
        if (src.baseTitleCompact.length >= 3 && src.baseTitleCompact == cand.baseTitleCompact) return true
        return false
    }

    private fun matchArtists(src: NormalizedTrack, cand: NormalizedTrack): Int? {
        val primaryMatchesPrimary = artistTokenMatches(
            src.primaryArtistWords,
            src.primaryArtistCompact,
            cand.primaryArtistWords,
            cand.primaryArtistCompact,
        )
        if (primaryMatchesPrimary) {
            val exactCountBonus = if (src.artistsWords.size == cand.artistsWords.size) 10 else 0
            return 25 + exactCountBonus
        }

        val primaryInCand = cand.artistsWords.indices.any { i ->
            artistTokenMatches(
                src.primaryArtistWords,
                src.primaryArtistCompact,
                cand.artistsWords[i],
                cand.artistsCompact.getOrElse(i) { "" },
            )
        }
        if (primaryInCand) return 15

        // Handles collaborations where source and candidate list featured/primary artists in reverse order.
        val candPrimaryInSrc = src.artistsWords.indices.any { i ->
            artistTokenMatches(
                src.artistsWords[i],
                src.artistsCompact.getOrElse(i) { "" },
                cand.primaryArtistWords,
                cand.primaryArtistCompact,
            )
        }
        return if (candPrimaryInSrc) 10 else null
    }

    private fun artistTokenMatches(
        aWords: String,
        aCompact: String,
        bWords: String,
        bCompact: String,
    ): Boolean {
        if (aWords.isEmpty() || bWords.isEmpty()) return false
        if (aWords == bWords) return true
        if (aCompact.length >= 2 && aCompact == bCompact) return true
        val aNoThe = aWords.removePrefix("the ").trim()
        val bNoThe = bWords.removePrefix("the ").trim()
        return aNoThe.isNotEmpty() && aNoThe == bNoThe
    }

    private fun detectStrictVariants(titleAndVersion: String, albumTitle: String): Set<VariantFlag> {
        val flags = LinkedHashSet<VariantFlag>()
        val combined = "$titleAndVersion $albumTitle"
        if (COVER_REGEX.containsMatchIn(combined)) flags.add(VariantFlag.COVER)
        if (KARAOKE_REGEX.containsMatchIn(combined)) flags.add(VariantFlag.KARAOKE)
        if (INSTRUMENTAL_REGEX.containsMatchIn(titleAndVersion)) flags.add(VariantFlag.INSTRUMENTAL)
        if (REMIX_REGEX.containsMatchIn(titleAndVersion)) flags.add(VariantFlag.REMIX)
        if (LIVE_REGEX.containsMatchIn(titleAndVersion)) flags.add(VariantFlag.LIVE)
        if (ACOUSTIC_REGEX.containsMatchIn(titleAndVersion)) flags.add(VariantFlag.ACOUSTIC)
        if (SPEED_REGEX.containsMatchIn(titleAndVersion)) flags.add(VariantFlag.SPEED)
        if (DEMO_REGEX.containsMatchIn(titleAndVersion)) flags.add(VariantFlag.DEMO)
        if (ORCHESTRAL_REGEX.containsMatchIn(titleAndVersion)) flags.add(VariantFlag.ORCHESTRAL)
        return flags
    }

    private fun extractRemixQualifierTokens(title: String, version: String?): Set<String> {
        val tokens = LinkedHashSet<String>()
        fun collectFrom(segment: String) {
            if (!REMIX_REGEX.containsMatchIn(segment)) return
            for (word in normalizeWords(segment).split(' ')) {
                if (word.length >= 3 && word !in REMIX_STOPWORDS) {
                    tokens.add(word)
                }
            }
        }
        for (match in BRACKET_CONTENT_REGEX.findAll(title)) {
            collectFrom(match.groupValues[1])
        }
        if (!version.isNullOrBlank()) {
            collectFrom(version)
        }
        return tokens
    }

    private fun stripTitleVariants(title: String): String {
        var result = FEAT_BRACKET_REGEX.replace(title, " ")
        result = BRACKET_CONTENT_REGEX.replace(result) { match ->
            val inner = match.groupValues[1]
            if (STRIPPABLE_BRACKET_REGEX.containsMatchIn(inner)) " " else match.value
        }
        result = TRAILING_VERSION_DASH_REGEX.replace(result, "")
        result = FEAT_TAIL_REGEX.replace(result, "")
        return result.trim().ifBlank { title.trim() }
    }

    private fun normalizeWords(value: String): String {
        if (value.isBlank()) return ""
        val sb = StringBuilder(value.length)
        var prevSpace = true
        for (ch in value) {
            val normalized = when (ch) {
                'ё', 'Ё' -> 'е'
                '&' -> {
                    if (!prevSpace) sb.append(' ')
                    sb.append("and ")
                    prevSpace = true
                    continue
                }
                else -> ch.lowercaseChar()
            }
            if (normalized.isLetterOrDigit()) {
                sb.append(normalized)
                prevSpace = false
            } else if (!prevSpace) {
                sb.append(' ')
                prevSpace = true
            }
        }
        return sb.toString().trim()
    }

    private fun normalizeCompact(value: String): String {
        if (value.isBlank()) return ""
        val sb = StringBuilder(value.length)
        for (ch in value) {
            val normalized = when (ch) {
                'ё', 'Ё' -> 'е'
                else -> ch.lowercaseChar()
            }
            if (normalized.isLetterOrDigit()) {
                sb.append(normalized)
            }
        }
        return sb.toString()
    }
}
