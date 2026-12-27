package io.github.audiz.wave.microai

import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import kotlin.math.abs
import kotlin.random.Random

internal data class ArtistTrackSelectionContext(
    val anchorGenres: Set<String> = emptySet(),
    val cooledGenres: Set<String> = emptySet(),
    val anchorYears: List<Int> = emptyList(),
    val preferFamiliarTracks: Boolean = true,
)

internal object ArtistTrackVersionSelector {
    private data class ScoredArtistTrack(
        val track: FullTrackInfo,
        val score: Float,
    )

    private val PARENTHETICAL_BLOCK_REGEX = Regex("""\(([^()]*)\)|\[([^\[\]]*)\]""")
    private val TRAILING_DASH_SUFFIX_REGEX = Regex("""\s+[-–—]\s+([^-–—]+)$""")
    private val STANDALONE_YEAR_REGEX = Regex("""^\s*(19|20)\d{2}\s*$""")
    private val EDITION_TAG_REGEX = Regex(
        pattern = """\b(remix|rmx|mix|edit|version|remaster(?:ed|ing)?|live|acoustic|unplugged|demo|reprise|instrumental|karaoke|deluxe|bonus|extended|short|radio|album|single|session|orchestral|symphonic|anniversary|tour|original|clean|explicit|mono|stereo|rework|bootleg|vip|dub|sped\s+up|slowed|reverb|nightcore|a\s*cappella|acapella|feat\.?|ft\.?|featuring)\b""",
        option = RegexOption.IGNORE_CASE,
    )
    private val ALTERNATE_EDITION_REGEX = Regex(
        pattern = """\b(remix|rmx|live|acoustic|unplugged|demo|reprise|instrumental|karaoke|radio\s+edit|radio\s+version|radio\s+mix|radio\s+cut|short\s+edit|short\s+version|single\s+edit|club\s+edit|club\s+mix|dub\s+mix|dub\s+version|dance\s+mix|mix\s+cut|orchestral|symphonic|tour\s+version|session|sped\s+up|slowed|nightcore|a\s*cappella|acapella|rework|bootleg|vip\s+mix|cover|tribute|edit)\b""",
        option = RegexOption.IGNORE_CASE,
    )
    private val CYRILLIC_EDITION_MARKERS = listOf(
        "ремикс",
        "акустик",
        "ремастер",
        "концертн",
        "инструментал",
        "караоке",
        "радиоверси",
        "радиоэдит",
        "радио эдит",
        "оригинал",
        "демо",
        "бонус",
        "версия",
    )
    private val CYRILLIC_ALTERNATE_MARKERS = listOf(
        "ремикс",
        "акустик",
        "концертн",
        "инструментал",
        "караоке",
        "радиоверси",
        "радиоэдит",
        "радио эдит",
        "демо",
    )

    private fun isEditionTagText(segment: String): Boolean {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return false
        if (STANDALONE_YEAR_REGEX.matches(trimmed) || EDITION_TAG_REGEX.containsMatchIn(trimmed)) return true
        val lower = trimmed.lowercase()
        return CYRILLIC_EDITION_MARKERS.any { it in lower }
    }

    private fun isAlternateEditionText(segment: String): Boolean {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return false
        if (ALTERNATE_EDITION_REGEX.containsMatchIn(trimmed)) return true
        val lower = trimmed.lowercase()
        return CYRILLIC_ALTERNATE_MARKERS.any { it in lower }
    }

    fun canonicalSongBaseKey(title: String): String {
        if (title.isBlank()) return ""
        val withoutParens = PARENTHETICAL_BLOCK_REGEX.replace(title) { match ->
            val inner = match.groupValues[1].ifEmpty { match.groupValues[2] }
            if (isEditionTagText(inner)) " " else match.value
        }
        var trimmed = withoutParens.trim()
        while (true) {
            val dashMatch = TRAILING_DASH_SUFFIX_REGEX.find(trimmed) ?: break
            val suffix = dashMatch.groupValues[1]
            if (!isEditionTagText(suffix)) break
            trimmed = trimmed.substring(0, dashMatch.range.first).trimEnd()
        }
        return normalizeTrackTastePart(trimmed).ifEmpty { normalizeTrackTastePart(title) }
    }

    fun isAlternateEdition(track: FullTrackInfo): Boolean {
        // Check only explicit version metadata and edition markers in parens/trailing dash
        // so ordinary titles like "Live Forever" and studio remasters / "Original Mix" stay unpenalized.
        track.version?.let { ver ->
            if (isAlternateEditionText(ver)) return true
        }
        for (match in PARENTHETICAL_BLOCK_REGEX.findAll(track.title)) {
            val inner = match.groupValues[1].ifEmpty { match.groupValues[2] }
            if (isAlternateEditionText(inner)) return true
        }
        var trimmed = track.title.trim()
        while (true) {
            val dashMatch = TRAILING_DASH_SUFFIX_REGEX.find(trimmed) ?: break
            val suffix = dashMatch.groupValues[1]
            if (isAlternateEditionText(suffix)) return true
            if (!isEditionTagText(suffix)) break
            trimmed = trimmed.substring(0, dashMatch.range.first).trimEnd()
        }
        return false
    }

    fun artistBaseSongKey(track: FullTrackInfo): String {
        val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
        val baseSong = canonicalSongBaseKey(track.title)
        return if (primaryArtist.isNotEmpty() && baseSong.isNotEmpty()) "$primaryArtist::$baseSong" else ""
    }

    fun buildTrackSelectionContext(
        sessionMood: OurWaveSessionSnapshot,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        map: ArtistVectorMap,
    ): ArtistTrackSelectionContext {
        val anchorGenres = LinkedHashSet<String>()
        for (g in sessionMood.lockedGenres) {
            val norm = normalizeTrackTastePart(g)
            if (norm.isNotEmpty()) anchorGenres.add(norm)
        }
        val anchorYears = ArrayList<Int>(sessionMood.lockedYears.size + sessionMood.positiveAnchors.size + 1)
        for (yr in sessionMood.lockedYears) {
            if (yr in 1950..2035) anchorYears.add(yr)
        }

        fun absorbTrackMeta(track: FullTrackInfo) {
            track.albums.firstOrNull()?.genre
                ?.let(::normalizeTrackTastePart)
                ?.takeIf { it.isNotEmpty() }
                ?.let { anchorGenres.add(it) }
            val albumYear = track.albums.firstOrNull()?.year
            if (albumYear != null && albumYear in 1950..2035) {
                anchorYears.add(albumYear)
            } else {
                val slot = map.resolveTrackSlots(
                    track.artists,
                    track.artists.firstOrNull()?.name.orEmpty(),
                )?.primarySlot ?: -1
                if (slot >= 0) {
                    val mapYear = map.canonicalYear(slot)
                    if (mapYear in 1950..2035) anchorYears.add(mapYear)
                }
            }
        }

        for (anchor in sessionMood.positiveAnchors) {
            absorbTrackMeta(anchor)
        }
        if (mode == OurWaveMode.TRACK && anchorTrack != null) {
            absorbTrackMeta(anchorTrack)
        }

        val cooledGenres = sessionMood.cooledGenres
            .map(::normalizeTrackTastePart)
            .filterTo(HashSet()) { it.isNotEmpty() && it !in anchorGenres }

        return ArtistTrackSelectionContext(
            anchorGenres = anchorGenres,
            cooledGenres = cooledGenres,
            anchorYears = anchorYears.distinct(),
            preferFamiliarTracks = mode != OurWaveMode.DISCOVER,
        )
    }

    fun selectTracksForArtist(
        usable: List<FullTrackInfo>,
        perArtistLimit: Int,
        context: ArtistTrackSelectionContext,
        profile: OurWaveTasteProfile,
        trackStats: TrackPlayStatsView?,
        nowMs: Long,
        random: Random,
    ): List<FullTrackInfo> {
        if (usable.isEmpty() || perArtistLimit <= 0) return emptyList()
        if (usable.size == 1) return usable

        val total = usable.size.toFloat()
        // Precompute scores including jitter once so sorting maintains strict weak ordering.
        val scored = ArrayList<ScoredArtistTrack>(usable.size)
        for (idx in usable.indices) {
            val track = usable[idx]
            val keys = OurWaveRanker.trackTasteKeys(track)
            val isLiked = keys.any { it in profile.likedKeys }
            val stat = trackStats?.find(keys)
            val isSoftLiked = stat?.isSoftLiked(minCompletions = 2) == true
            val fresh = trackStats?.freshnessAdjustment(keys, nowMs, isOffline = false) ?: 0f

            var score = (1f - idx.toFloat() / total) * 0.45f

            val trackGenre = track.albums.firstOrNull()?.genre
                ?.let(::normalizeTrackTastePart)
                ?.takeIf { it.isNotEmpty() }
            if (trackGenre != null) {
                when {
                    trackGenre in context.anchorGenres -> score += 0.55f
                    trackGenre in context.cooledGenres -> score -= 0.75f
                }
            }

            val trackYear = track.albums.firstOrNull()?.year
            if (trackYear != null && trackYear in 1950..2035 && context.anchorYears.isNotEmpty()) {
                var minDiff = Int.MAX_VALUE
                for (ay in context.anchorYears) {
                    val d = abs(ay - trackYear)
                    if (d < minDiff) minDiff = d
                }
                val eraFit = (1f - minDiff / 15f).coerceIn(0f, 1f)
                score += eraFit * 0.45f
            }

            if (stat != null && !isLiked) {
                when {
                    stat.completedCount == 0 && stat.skipCount >= 2 -> score -= 2.20f
                    stat.completedCount == 0 && stat.skipCount == 1 -> score -= 1.25f
                    stat.skipCount > stat.completedCount && stat.skipCount >= 2 -> score -= 0.85f
                }
            }
            score += fresh * 0.55f

            if (context.preferFamiliarTracks) {
                if (fresh >= -0.35f) {
                    when {
                        isLiked -> score += 0.75f
                        isSoftLiked -> score += 0.60f
                        stat != null && stat.completedCount >= 1 && stat.skipCount == 0 -> score += 0.30f
                    }
                }
            } else if (stat == null) {
                score += 0.25f
            }

            if (!isLiked && !isSoftLiked) {
                score += if (isAlternateEdition(track)) -0.45f else 0.15f
            }

            score += random.nextFloat() * 0.35f
            scored.add(ScoredArtistTrack(track, score))
        }

        scored.sortByDescending { it.score }
        val picked = ArrayList<FullTrackInfo>(perArtistLimit)
        val seenBaseSongs = HashSet<String>(perArtistLimit * 2)
        for (entry in scored) {
            if (picked.size >= perArtistLimit) break
            val baseKey = canonicalSongBaseKey(entry.track.title)
            if (baseKey.isEmpty() || seenBaseSongs.add(baseKey)) {
                picked.add(entry.track)
            }
        }
        return picked
    }
}
