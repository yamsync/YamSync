package io.github.audiz.wave

import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.PROVIDER_YOUTUBE
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiWeightSpec
import io.github.audiz.wave.microai.TeamDraftInterleaver
import io.github.audiz.wave.microai.Vector32dBreakdown
import io.github.audiz.wave.microai.Vector32dScoringContext
import io.github.audiz.wave.microai.WaveHookSource
import io.github.audiz.wave.microai.WaveRankerExperimentMode
import kotlin.math.abs
import kotlin.math.ln
import kotlin.random.Random

enum class OurWaveMode {
    PERSONAL,
    DISCOVER,
    OFFLINE,
    TRACK,
    AI_PROMPT,
}

object OurWaveSeeds {
    const val PREFIX = "our:"
    const val PERSONAL = "our:personal"
    const val DISCOVER = "our:discover"
    const val OFFLINE = "our:offline"
    const val TRACK_PREFIX = "our:track:"
    const val SCENE_PREFIX = "our:scene:"
    const val AI_PREFIX = "our:ai:"

    val PRESETS: List<ThematicWavePreset> = listOf(
        ThematicWavePreset("Наша Волна", listOf(PERSONAL), "По лайкам, истории и библиотеке"),
        ThematicWavePreset("Открытия", listOf(DISCOVER), "Свежие похожие треки без повторов"),
        ThematicWavePreset("Офлайн-волна", listOf(OFFLINE), "Умный поток с диска без интернета"),
    )

    fun isOurWaveSeeds(seeds: List<String>): Boolean =
        seeds.any { it.startsWith(PREFIX) }

    fun isAiWaveSeeds(seeds: List<String>): Boolean =
        seeds.any { it.startsWith(AI_PREFIX) }

    fun trackSeed(trackId: String): String = "$TRACK_PREFIX$trackId"

    fun sceneSeed(medoidSlot: Int): String = "$SCENE_PREFIX$medoidSlot"

    fun aiSeed(slug: String): String = "$AI_PREFIX$slug"

    fun extractAnchorTrackId(seeds: List<String>): String? =
        seeds.firstOrNull { it.startsWith(TRACK_PREFIX) }?.removePrefix(TRACK_PREFIX)?.takeIf { it.isNotBlank() }

    fun extractSceneMedoidSlot(seeds: List<String>): Int? =
        seeds.firstOrNull { it.startsWith(SCENE_PREFIX) }?.removePrefix(SCENE_PREFIX)?.toIntOrNull()

    fun modeForSeeds(seeds: List<String>): OurWaveMode {
        val first = seeds.firstOrNull { it.startsWith(PREFIX) }.orEmpty()
        return when {
            first == OFFLINE -> OurWaveMode.OFFLINE
            first == DISCOVER -> OurWaveMode.DISCOVER
            first.startsWith(TRACK_PREFIX) -> OurWaveMode.TRACK
            first.startsWith(AI_PREFIX) -> OurWaveMode.AI_PROMPT
            else -> OurWaveMode.PERSONAL
        }
    }
}

internal data class OurWaveTasteProfile(
    val artistWeights: Map<String, Float>,
    val genreWeights: Map<String, Float>,
    val likedKeys: Set<String>,
    val softLikedKeys: Set<String> = emptySet(),
    val highSkipArtists: Set<String> = emptySet(),
)

internal object OurWaveRanker {

    fun buildTasteProfile(
        likes: List<LikedTrackEntry>,
        implicitArtistScores: Map<String, Float>,
        nowMs: Long,
        softLikedEntries: List<TrackPlayStatEntry> = emptyList(),
        recentHighSkipArtists: Map<String, Float> = emptyMap(),
    ): OurWaveTasteProfile {
        val artistWeights = HashMap<String, Float>()
        val genreWeights = HashMap<String, Float>()
        val likedKeys = HashSet<String>(likes.size * 2)
        val softLikedKeys = HashSet<String>(softLikedEntries.size * 2)

        for (entry in likes) {
            likedKeys.add(entry.key)
            val ageDays = ((nowMs - entry.likedAt).coerceAtLeast(0L) / 86_400_000f)
            val freshness = if (entry.likedAt > 0L) 0.7f + 1.3f / (1f + ageDays / 45f) else 1.0f
            for (rawArtist in entry.artist.split(",")) {
                val norm = normalizeTrackTastePart(rawArtist)
                if (norm.isNotEmpty()) {
                    artistWeights[norm] = (artistWeights[norm] ?: 0f) + freshness
                }
            }
            val normGenre = entry.genre?.let(::normalizeTrackTastePart).orEmpty()
            if (normGenre.isNotEmpty()) {
                genreWeights[normGenre] = (genreWeights[normGenre] ?: 0f) + freshness
            }
        }

        // Потенциально нравящиеся нелайкнутые треки (многократные дослушивания) дают мягкий долгосрочный вклад.
        for (entry in softLikedEntries) {
            if (entry.key in likedKeys) continue
            softLikedKeys.add(entry.key)
            val softWeight = 0.45f * (minOf(entry.completedCount, 5) / 2f)
            for (rawArtist in entry.artist.split(",")) {
                val norm = normalizeTrackTastePart(rawArtist)
                if (norm.isNotEmpty()) {
                    artistWeights[norm] = (artistWeights[norm] ?: 0f) + softWeight
                }
            }
            val normGenre = entry.genre?.let(::normalizeTrackTastePart).orEmpty()
            if (normGenre.isNotEmpty()) {
                genreWeights[normGenre] = (genreWeights[normGenre] ?: 0f) + 0.4f
            }
        }

        val likedArtistWeights = HashMap(artistWeights)
        for ((artist, score) in implicitArtistScores) {
            if (artist.isNotBlank()) {
                val likedBase = likedArtistWeights[artist]
                val updated = (artistWeights[artist] ?: 0f) + score
                // Лайкнутый артист не должен уходить в долгосрочный минус из-за скипов под другое настроение;
                // для отказа «прямо сейчас» работает сессионный cooledArtists + similarityGraph.
                artistWeights[artist] = if (likedBase != null && likedBase > 0f) {
                    maxOf(likedBase * 0.35f, updated)
                } else {
                    updated
                }
            }
        }
        // Систематический отказ (>=75% скипов за 2 недели) приглушает даже лайкнутого артиста,
        // чтобы старые лайки не перебивали текущий вкус, но не уводит вес в глубокий минус.
        for ((artist, skipRatio) in recentHighSkipArtists) {
            val current = artistWeights[artist] ?: continue
            if (current > 0f) {
                val excess = ((skipRatio - 0.75f) / 0.25f).coerceIn(0f, 1f)
                val cap = 0.45f - excess * 0.35f
                artistWeights[artist] = minOf(current, cap)
            }
        }

        return OurWaveTasteProfile(
            artistWeights = artistWeights,
            genreWeights = genreWeights,
            likedKeys = likedKeys,
            softLikedKeys = softLikedKeys,
            highSkipArtists = recentHighSkipArtists.keys.toSet(),
        )
    }

    internal val BROAD_UMBRELLA_GENRES: Set<String> = setOf(
        "pop", "rock", "electronics", "electronic", "indie", "alternative", "dance", "metal",
    )

    internal fun eraBucketFor(year: Int?): String? {
        if (year == null || year <= 1900) return null
        return when {
            year < 2000 -> "retro"
            year <= 2013 -> "2000s"
            else -> "modern"
        }
    }

    internal fun clusterKeyFor(genre: String?, year: Int?): String {
        val normGenre = genre?.let(::normalizeTrackTastePart).orEmpty()
        if (normGenre.isEmpty()) return ""
        if (normGenre in BROAD_UMBRELLA_GENRES) {
            val era = eraBucketFor(year)
            if (era != null) return "$normGenre:$era"
        }
        return normGenre
    }

    internal fun containsCyrillic(text: String): Boolean {
        for (ch in text) {
            if (ch in '\u0400'..'\u04FF') return true
        }
        return false
    }

    internal fun hasCyrillicText(track: FullTrackInfo): Boolean =
        containsCyrillic(track.title) || track.artists.any { containsCyrillic(it.name) }

    internal fun containsOtherNonLatinScript(text: String): Boolean {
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

    internal fun hasOtherNonLatinScript(track: FullTrackInfo): Boolean =
        containsOtherNonLatinScript(track.title) || track.artists.any { containsOtherNonLatinScript(it.name) }

    internal fun computeScriptRatios(likes: List<LikedTrackEntry>): Pair<Float, Float> {
        if (likes.isEmpty()) return 0f to 0f
        var cyrillic = 0
        var other = 0
        for (entry in likes) {
            if (containsCyrillic(entry.artist) || containsCyrillic(entry.title)) cyrillic++
            if (containsOtherNonLatinScript(entry.artist) || containsOtherNonLatinScript(entry.title)) other++
        }
        val total = likes.size.toFloat()
        return (cyrillic / total) to (other / total)
    }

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

    internal fun isKidsDefaultRadioTrack(track: FullTrackInfo): Boolean {
        val haystack = normalizeTrackTastePart(
            track.artists.joinToString(" ") { it.name } + " " + track.title
        )
        return KIDS_DEFAULT_RADIO_ARTISTS.any { it in haystack }
    }

    internal fun filterPoisonedRadioTracks(
        seed: FullTrackInfo?,
        tracks: List<FullTrackInfo>,
        userLikesCyrillicRatio: Float,
    ): List<FullTrackInfo> {
        if (tracks.isEmpty()) return tracks
        // When WEB_REMIX lacks radio data for a videoId, it returns a cold global default mix
        // containing kids channels (CoComelon, El Payaso Plim Plim, Pinkfong) alongside random spam.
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
        // If almost the entire radio response is regional backfill, the few remaining non-Cyrillic
        // tracks are usually regional Latin chart spam too — discard the polluted response.
        return if (clean.size >= 3) clean else emptyList()
    }

    private fun isGenreFamilyConflict(normGenre: String, referenceGenres: Set<String>): Boolean {
        if (normGenre.isEmpty() || referenceGenres.isEmpty()) return false
        val entryFamily = waveGenreFamily(normGenre)
        if (entryFamily.isEmpty()) return false
        val refFamilies = referenceGenres.mapNotNullTo(HashSet()) { g ->
            waveGenreFamily(g).takeIf { it.isNotEmpty() }
        }
        return refFamilies.isNotEmpty() && entryFamily !in refFamilies
    }

    internal fun extractTitleArtistPrefix(title: String): String {
        for (sep in TITLE_ARTIST_SEPARATORS) {
            val idx = title.indexOf(sep)
            if (idx >= 3) {
                val candidate = normalizeTrackTastePart(title.substring(0, idx))
                if (candidate.length >= 3) return candidate
            }
        }
        return ""
    }

    internal fun effectiveArtistKey(track: FullTrackInfo, knownArtists: Set<String> = emptySet()): String {
        val primary = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
        if (knownArtists.isNotEmpty()) {
            val titlePrefix = extractTitleArtistPrefix(track.title)
            if (titlePrefix.isNotEmpty() && titlePrefix != primary && titlePrefix in knownArtists) {
                return titlePrefix
            }
        }
        return primary
    }

    internal fun capSameArtistPerSeed(tracks: List<FullTrackInfo>, maxPerArtist: Int = 3): List<FullTrackInfo> {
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

    internal fun isSoundCloudSeedMatch(seed: FullTrackInfo, candidate: FullTrackInfo): Boolean {
        val seedArtist = normalizeTrackTastePart(seed.artists.firstOrNull()?.name.orEmpty())
        val candArtist = normalizeTrackTastePart(candidate.artists.firstOrNull()?.name.orEmpty())
        val candTitle = normalizeTrackTastePart(candidate.title)
        if (seedArtist.length >= 3 && (seedArtist in candArtist || seedArtist in candTitle)) {
            return true
        }
        val seedTitleTokens = normalizeTrackTastePart(seed.title)
            .split(' ')
            .filter { it.length >= 3 }
            .toSet()
        if (seedTitleTokens.isEmpty()) return false
        val candTokens = ("$candArtist $candTitle")
            .split(' ')
            .filter { it.length >= 3 }
            .toSet()
        val matched = seedTitleTokens.count { it in candTokens }
        return matched > 0 && matched * 2 >= seedTitleTokens.size
    }

    internal fun isCompatibleLockedExtraSeed(
        entry: LikedTrackEntry,
        anchorArtists: Set<String>,
        anchorGenres: Set<String>,
        anchorYears: Set<Int>,
        avoidArtists: Set<String>,
        cooledGenres: Set<String>,
        similarityGraph: ArtistSimilarityGraph,
    ): Boolean {
        val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
        if (primary.isNotEmpty() && primary in avoidArtists) return false
        val g = entry.genre?.let(::normalizeTrackTastePart).orEmpty()
        if (g.isNotEmpty() && g in cooledGenres) return false
        val familyConflict = isGenreFamilyConflict(g, anchorGenres)
        val similarArtist = !familyConflict && primary.isNotEmpty() && !similarityGraph.isEmpty() && anchorArtists.any { a ->
            a != primary && similarityGraph.similarity(a, primary) >= 0.25f
        }
        if (similarArtist) return true
        val sameGenre = g.isNotEmpty() && g in anchorGenres
        if (sameGenre) {
            if (g in BROAD_UMBRELLA_GENRES) {
                val entryYear = entry.year?.takeIf { it > 1900 } ?: return false
                return anchorYears.isNotEmpty() && anchorYears.any { abs(it - entryYear) <= 10 }
            }
            return true
        }
        if (g.isEmpty() || anchorGenres.isEmpty()) return false
        val entryFamily = waveGenreFamily(g)
        if (entryFamily !in BRIDGEABLE_LOCKED_FAMILIES) return false
        val anchorFamilies = anchorGenres.mapNotNullTo(HashSet()) { waveGenreFamily(it).takeIf { f -> f.isNotEmpty() } }
        if (entryFamily !in anchorFamilies) return false
        if (entryFamily == "electronic") {
            val entryYear = entry.year?.takeIf { it > 1900 } ?: return false
            return anchorYears.isNotEmpty() && anchorYears.any { abs(it - entryYear) <= 10 }
        }
        return true
    }

    internal fun isCompatibleLockedSoftAnchor(
        candidate: FullTrackInfo,
        anchorArtists: Set<String>,
        anchorGenres: Set<String>,
        anchorYears: Set<Int>,
        cooledArtists: Set<String>,
        cooledGenres: Set<String>,
        similarityGraph: ArtistSimilarityGraph,
    ): Boolean {
        val primary = normalizeTrackTastePart(candidate.artists.firstOrNull()?.name.orEmpty())
        if (primary.isNotEmpty() && primary in cooledArtists) return false
        if (primary.isNotEmpty() && primary in anchorArtists) return true
        val g = candidate.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
        if (g.isNotEmpty() && g in cooledGenres) return false
        if (anchorArtists.isEmpty()) return true
        val familyConflict = isGenreFamilyConflict(g, anchorGenres)
        if (!familyConflict && primary.isNotEmpty() && !similarityGraph.isEmpty() && anchorArtists.any { a ->
                a != primary && similarityGraph.similarity(a, primary) >= 0.25f
            }
        ) {
            return true
        }
        if (g.isNotEmpty() && g in anchorGenres) {
            if (g in BROAD_UMBRELLA_GENRES) {
                val candYear = candidate.albums.firstOrNull()?.year?.takeIf { it > 1900 } ?: return false
                return anchorYears.isNotEmpty() && anchorYears.any { abs(it - candYear) <= 10 }
            }
            return true
        }
        return false
    }

    internal fun isVibeMatchedLike(
        entry: LikedTrackEntry,
        radioArtists: Set<String>,
        anchorArtists: Set<String>,
        lockedGenres: Set<String>,
        lockedYears: Collection<Int>,
        similarityGraph: ArtistSimilarityGraph,
    ): Boolean {
        val primaryArtist = normalizeTrackTastePart(entry.artist.substringBefore(","))
        if (primaryArtist.isNotEmpty() && primaryArtist in radioArtists) return true
        val g = entry.genre?.let(::normalizeTrackTastePart).orEmpty()
        val familyConflict = isGenreFamilyConflict(g, lockedGenres)
        if (!familyConflict && primaryArtist.isNotEmpty() && !similarityGraph.isEmpty() && anchorArtists.any { a ->
                a != primaryArtist && similarityGraph.similarity(a, primaryArtist) >= 0.30f
            }
        ) {
            return true
        }
        if (g.isEmpty() || g !in lockedGenres) return false
        if (g in BROAD_UMBRELLA_GENRES) {
            val entryYear = entry.year?.takeIf { it > 1900 } ?: return false
            return lockedYears.isNotEmpty() && lockedYears.any { abs(it - entryYear) <= 7 }
        }
        return true
    }

    fun selectDiverseSeeds(
        likes: List<LikedTrackEntry>,
        historyFallback: List<FullTrackInfo>,
        maxSeeds: Int = 5,
        nowMs: Long,
        avoidArtists: Set<String> = emptySet(),
        cooledArtists: Set<String> = emptySet(),
        preferredGenres: Set<String> = emptySet(),
        avoidGenres: Set<String> = emptySet(),
        avoidSeedIds: Set<String> = emptySet(),
        avoidClusters: Set<String> = emptySet(),
        artistWeights: Map<String, Float> = emptyMap(),
        highSkipArtists: Set<String> = emptySet(),
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        preferDistinctGenres: Boolean = false,
        softLikeSeeds: List<FullTrackInfo> = emptyList(),
        allowSoftLikeSeed: Boolean = true,
        allowDuplicateArtists: Boolean = true,
        random: Random = Random.Default,
    ): List<FullTrackInfo> {
        val jitterScale = if (preferDistinctGenres) 0.85f else 0.95f
        val artistLikeCounts = HashMap<String, Int>(likes.size)
        for (entry in likes) {
            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
            if (primary.isNotEmpty()) {
                artistLikeCounts[primary] = (artistLikeCounts[primary] ?: 0) + 1
            }
        }
        fun maxCooledSimilarity(artist: String): Float {
            if (artist.isEmpty() || cooledArtists.isEmpty() || similarityGraph.isEmpty()) return 0f
            if (artist in cooledArtists) return 1f
            var maxSim = 0f
            for (cooled in cooledArtists) {
                val sim = similarityGraph.directSimilarity(cooled, artist)
                if (sim > maxSim) maxSim = sim
            }
            return maxSim
        }
        data class SeedPoolEntry(
            val track: FullTrackInfo,
            val primaryArtist: String,
            val genre: String,
            val clusterKey: String,
            val isGraphCooled: Boolean,
            val score: Float,
        )
        val pool: List<SeedPoolEntry> = if (likes.isNotEmpty()) {
            likes.map { entry ->
                val ageDays = ((nowMs - entry.likedAt).coerceAtLeast(0L) / 86_400_000f)
                // В фазе исследования мягко сглаживаем преимущество свежих лайков, чтобы давние любимые группы не вытеснялись.
                val baseWeight = if (entry.likedAt > 0L) {
                    if (preferDistinctGenres) {
                        0.55f + 0.35f / (1f + ageDays / 120f)
                    } else {
                        0.35f + 0.65f / (1f + ageDays / 90f)
                    }
                } else {
                    0.55f
                }
                val primaryArtist = normalizeTrackTastePart(entry.artist.substringBefore(","))
                val genre = entry.genre?.let(::normalizeTrackTastePart).orEmpty()
                val clusterKey = clusterKeyFor(entry.genre, entry.year)
                val playback = entry.toPlaybackTrackInfo()
                val normId = normalizeCanonicalTrackId(playback.id)
                val ytSeed = entry.sourceIds[PROVIDER_YOUTUBE]?.let { "yt:$it" }
                val isHighSkip = primaryArtist.isNotEmpty() && primaryArtist in highSkipArtists
                // Flagship liked artists with cached YouTube IDs produce cleaner radio graphs than 1-track obscurities.
                val flagshipBoost = if (preferDistinctGenres) {
                    val likeCount = artistLikeCounts[primaryArtist] ?: 1
                    val artistWeight = artistWeights[primaryArtist] ?: 0f
                    val baseBoost = if (isHighSkip) 0f else minOf(0.55f, ln(likeCount.toDouble()).toFloat() * 0.30f)
                    baseBoost +
                        (if (ytSeed != null) 0.25f else 0f) +
                        (if (artistWeight < -0.5f) -0.8f else 0f) +
                        (if (isHighSkip) -0.9f else 0f)
                } else if (isHighSkip) {
                    -0.7f
                } else {
                    0f
                }
                val artistPenalty = if (primaryArtist.isNotEmpty() && primaryArtist in avoidArtists) -2.2f else 0f
                val cooledSim = if (primaryArtist !in avoidArtists) maxCooledSimilarity(primaryArtist) else 0f
                val isGraphCooled = cooledSim >= 0.45f
                val graphCoolPenalty = if (isGraphCooled) -2.2f * cooledSim else 0f
                val seedPenalty = if (normId in avoidSeedIds || (ytSeed != null && ytSeed in avoidSeedIds)) -2.4f else 0f
                val clusterPenalty = if (clusterKey.isNotEmpty() && clusterKey in avoidClusters) -2.5f else 0f
                val genreBoost = when {
                    genre.isNotEmpty() && genre in preferredGenres -> 1.1f
                    genre.isNotEmpty() && genre in avoidGenres -> -1.2f
                    else -> 0f
                }
                SeedPoolEntry(
                    track = playback,
                    primaryArtist = primaryArtist,
                    genre = genre,
                    clusterKey = clusterKey,
                    isGraphCooled = isGraphCooled,
                    score = baseWeight + flagshipBoost + artistPenalty + graphCoolPenalty + seedPenalty + clusterPenalty + genreBoost + random.nextFloat() * jitterScale,
                )
            }.sortedByDescending { it.score }
        } else {
            historyFallback.shuffled(random).map { track ->
                val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                val album = track.albums.firstOrNull()
                val genre = album?.genre?.let(::normalizeTrackTastePart).orEmpty()
                val isGraphCooled = primaryArtist !in avoidArtists && maxCooledSimilarity(primaryArtist) >= 0.45f
                SeedPoolEntry(
                    track = track,
                    primaryArtist = primaryArtist,
                    genre = genre,
                    clusterKey = clusterKeyFor(album?.genre, album?.year),
                    isGraphCooled = isGraphCooled,
                    score = if (isGraphCooled) -2.0f else 0f,
                )
            }.sortedByDescending { it.score }
        }

        val chosen = mutableListOf<FullTrackInfo>()
        val usedArtists = HashSet<String>()
        val usedClusters = HashSet<String>()

        if (allowSoftLikeSeed && maxSeeds >= 3 && softLikeSeeds.isNotEmpty()) {
            val softCandidate = softLikeSeeds.shuffled(random).firstOrNull { track ->
                val artist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                val normId = normalizeCanonicalTrackId(track.id)
                normId.isNotBlank() &&
                    normId !in avoidSeedIds &&
                    (artist.isEmpty() || (artist !in avoidArtists && artist !in highSkipArtists && maxCooledSimilarity(artist) < 0.45f))
            }
            if (softCandidate != null) {
                chosen.add(softCandidate)
                val artist = normalizeTrackTastePart(softCandidate.artists.firstOrNull()?.name.orEmpty())
                val album = softCandidate.albums.firstOrNull()
                val cluster = clusterKeyFor(album?.genre, album?.year)
                if (artist.isNotBlank()) usedArtists.add(artist)
                if (cluster.isNotBlank()) usedClusters.add(cluster)
            }
        }
        if (preferDistinctGenres) {
            // Pass 1: prioritize genuinely unvisited taste clusters with non-cooled artists/genres.
            for (item in pool) {
                if (chosen.size >= maxSeeds) break
                val artistOk = item.primaryArtist.isBlank() ||
                    (item.primaryArtist !in usedArtists && item.primaryArtist !in avoidArtists && !item.isGraphCooled)
                val genreOk = item.genre.isBlank() || item.genre !in avoidGenres
                val clusterOk = item.clusterKey.isNotEmpty() &&
                    item.clusterKey !in avoidClusters &&
                    item.clusterKey !in usedClusters
                if (artistOk && genreOk && clusterOk) {
                    if (item.primaryArtist.isNotBlank()) usedArtists.add(item.primaryArtist)
                    usedClusters.add(item.clusterKey)
                    chosen.add(item.track)
                }
            }
            // Pass 2: wrap around cleanly when fewer than maxSeeds unvisited clusters remain.
            for (item in pool) {
                if (chosen.size >= maxSeeds) break
                if (chosen.any { it.id == item.track.id }) continue
                val artistOk = item.primaryArtist.isBlank() ||
                    (item.primaryArtist !in usedArtists && item.primaryArtist !in avoidArtists && !item.isGraphCooled)
                val clusterOk = item.clusterKey.isBlank() || item.clusterKey !in usedClusters
                if (artistOk && clusterOk) {
                    if (item.primaryArtist.isNotBlank()) usedArtists.add(item.primaryArtist)
                    if (item.clusterKey.isNotBlank()) usedClusters.add(item.clusterKey)
                    chosen.add(item.track)
                }
            }
        }
        for (item in pool) {
            if (chosen.size >= maxSeeds) break
            if (chosen.none { it.id == item.track.id } &&
                (item.primaryArtist.isBlank() || usedArtists.add(item.primaryArtist))
            ) {
                chosen.add(item.track)
            }
        }
        if (allowDuplicateArtists && chosen.size < maxSeeds) {
            for (item in pool) {
                if (chosen.size >= maxSeeds) break
                if (chosen.none { it.id == item.track.id }) {
                    chosen.add(item.track)
                }
            }
        }
        return chosen
    }

    internal data class RankedWaveResult(
        val tracks: List<FullTrackInfo>,
        val traceItems: List<WaveScoreTraceItem>,
        val topPoolCandidates: List<WaveMlPoolItem> = emptyList(),
        val explorationEpsilon: Float = 0f,
        val experimentName: String? = null,
    )

    private data class DiversifiedPick(
        val candidate: RankedCandidate,
        val effectiveScore: Float,
        val propensity: Float,
        val explored: Boolean,
    )

    private data class MoodBreakdown(
        val moodOther: Float,
        val graphPos: Float,
        val graphCool: Float,
    ) {
        val total: Float get() = moodOther + graphPos + graphCool
    }

    fun rankAndDiversify(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        originSeedsByTrackId: Map<String, String> = emptyMap(),
        anchorOriginSeedKeys: Set<String> = emptySet(),
        startsAfterFamiliar: Boolean = false,
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        lastPlayedAtByTasteKey: Map<String, Long> = emptyMap(),
        trackStats: TrackPlayStatsView = TrackPlayStatsView.EMPTY,
        aiPickedTrackIds: Set<String> = emptySet(),
        nowMs: Long = 0L,
        random: Random = Random.Default,
    ): List<FullTrackInfo> = rankAndDiversifyDetailed(
        candidates = candidates,
        profile = profile,
        mode = mode,
        limit = limit,
        recentArtistNames = recentArtistNames,
        sessionMood = sessionMood,
        originSeedsByTrackId = originSeedsByTrackId,
        anchorOriginSeedKeys = anchorOriginSeedKeys,
        startsAfterFamiliar = startsAfterFamiliar,
        similarityGraph = similarityGraph,
        lastPlayedAtByTasteKey = lastPlayedAtByTasteKey,
        trackStats = trackStats,
        aiPickedTrackIds = aiPickedTrackIds,
        nowMs = nowMs,
        random = random,
    ).tracks

    internal fun rankAndDiversifyDetailed(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        originSeedsByTrackId: Map<String, String> = emptyMap(),
        anchorOriginSeedKeys: Set<String> = emptySet(),
        startsAfterFamiliar: Boolean = false,
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        lastPlayedAtByTasteKey: Map<String, Long> = emptyMap(),
        trackStats: TrackPlayStatsView = TrackPlayStatsView.EMPTY,
        aiPickedTrackIds: Set<String> = emptySet(),
        focusedArtist: String? = null,
        nowMs: Long = 0L,
        explorationEpsilon: Float = 0f,
        artistVectorMap: ArtistVectorMap? = null,
        experimentMode: WaveRankerExperimentMode = WaveRankerExperimentMode.BASELINE_ONLY,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures> = emptyMap(),
        random: Random = Random.Default,
    ): RankedWaveResult {
        if (candidates.isEmpty() || limit <= 0) return RankedWaveResult(emptyList(), emptyList())
        val acousticTarget = buildAcousticTarget(sessionMood, audioFeaturesByTaste)
        val safeEpsilon = explorationEpsilon.coerceIn(0f, 0.5f)
        val effectiveExperiment = when {
            artistVectorMap == null -> WaveRankerExperimentMode.BASELINE_ONLY
            experimentMode == WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING && focusedArtist != null ->
                WaveRankerExperimentMode.VECTOR32D_ONLY
            else -> experimentMode
        }
        val vectorContext = if (artistVectorMap != null && effectiveExperiment != WaveRankerExperimentMode.BASELINE_ONLY) {
            Vector32dScoringContext.build(artistVectorMap, profile, sessionMood)
        } else {
            null
        }

        val maxPerArtistInBatch = when (mode) {
            OurWaveMode.DISCOVER -> 1
            OurWaveMode.PERSONAL, OurWaveMode.OFFLINE, OurWaveMode.TRACK, OurWaveMode.AI_PROMPT -> 2
        }
        val hardMaxPerArtist: Int? = if (focusedArtist != null || mode == OurWaveMode.OFFLINE) {
            null
        } else {
            when (mode) {
                OurWaveMode.DISCOVER -> 1
                OurWaveMode.PERSONAL, OurWaveMode.TRACK, OurWaveMode.AI_PROMPT -> 2
                OurWaveMode.OFFLINE -> null
            }
        }
        val minArtistSpacing = when (mode) {
            OurWaveMode.DISCOVER -> 10
            OurWaveMode.PERSONAL, OurWaveMode.OFFLINE, OurWaveMode.TRACK, OurWaveMode.AI_PROMPT -> 6
        }
        val sessionCooldownArtists = recentArtistNames
            .takeLast(SESSION_COOLDOWN_WINDOW)
            .map(::normalizeTrackTastePart)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val knownBatchArtists = HashSet<String>(candidates.size + recentArtistNames.size).apply {
            for (c in candidates) {
                normalizeTrackTastePart(c.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }?.let(::add)
            }
            for (name in recentArtistNames) {
                normalizeTrackTastePart(name).takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        val effectiveCandidates = if (focusedArtist == null && sessionMood.cooledArtists.isNotEmpty()) {
            val nonCooled = candidates.filter { track ->
                val artist = effectiveArtistKey(track, knownBatchArtists)
                artist.isEmpty() || artist !in sessionMood.cooledArtists
            }
            if (nonCooled.size >= 4) nonCooled else candidates
        } else {
            candidates
        }

        val scored = effectiveCandidates.map { track ->
            val primaryArtist = effectiveArtistKey(track, knownBatchArtists)
            val rawArtistScore = profile.artistWeights[primaryArtist] ?: 0f
            val normTrackId = normalizeCanonicalTrackId(track.id)
            val originSeed = originSeedsByTrackId[normTrackId]
            val anchorOriginBoost = if (sessionMood.phase == WaveMoodPhase.LOCKED &&
                originSeed != null &&
                originSeed in anchorOriginSeedKeys
            ) {
                2.4f
            } else {
                0f
            }
            val isNonAnchorInLocked = sessionMood.phase == WaveMoodPhase.LOCKED &&
                anchorOriginSeedKeys.isNotEmpty() &&
                anchorOriginBoost == 0f
            val normGenre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
            val rawGenreScore = if (normGenre.isNotEmpty()) profile.genreWeights[normGenre] ?: 0f else 0f
            // В онлайн-режиме YouTube-кандидаты почти не имеют тега жанра: уменьшаем вес жанра,
            // чтобы подмешанные знакомые лайки с жанром не получали несправедливый перекос.
            val genreMultiplier = if (mode == OurWaveMode.OFFLINE) 0.45f else 0.15f
            val genreContribution = if (rawGenreScore > 0f) ln(1.0 + rawGenreScore.toDouble()).toFloat() * genreMultiplier else 0f
            val moodBreakdown = computeMoodAdjustment(
                track = track,
                primaryArtist = primaryArtist,
                normGenre = normGenre,
                mode = mode,
                sessionMood = sessionMood,
                similarityGraph = similarityGraph,
            ).let { base ->
                if (anchorOriginBoost > 0f) base.copy(moodOther = base.moodOther + anchorOriginBoost) else base
            }
            val baseArtistContribution = when (mode) {
                OurWaveMode.DISCOVER -> when {
                    rawArtistScore < 0f -> rawArtistScore * 1.3f
                    rawArtistScore == 0f -> 0.9f
                    else -> 0.25f * minOf(rawArtistScore, 2.0f)
                }
                OurWaveMode.AI_PROMPT -> {
                    if (rawArtistScore > 0f) ln(1.0 + rawArtistScore.toDouble()).toFloat() * 0.55f
                    else rawArtistScore * 1.1f
                }
                OurWaveMode.PERSONAL, OurWaveMode.OFFLINE, OurWaveMode.TRACK -> {
                    val posMult = if (isNonAnchorInLocked) 0.7f else 1.1f
                    if (rawArtistScore > 0f) ln(1.0 + rawArtistScore.toDouble()).toFloat() * posMult
                    else rawArtistScore * 1.2f
                }
            }
            val artistContribution = if (moodBreakdown.graphCool <= -0.6f && baseArtistContribution > 0f) {
                baseArtistContribution * 0.30f
            } else {
                baseArtistContribution
            }
            val tasteKeys = trackTasteKeys(track)
            val isLiked = tasteKeys.any { it in profile.likedKeys }
            val isSoftLiked = !isLiked && tasteKeys.any { it in profile.softLikedKeys }
            val isVibeMatchedLike = isLiked && originSeed != null
            val isAiPicked = normTrackId in aiPickedTrackIds
            val aiPickBoost = if (isAiPicked) {
                if (mode == OurWaveMode.AI_PROMPT) 2.2f else 0.45f
            } else {
                0f
            }
            val modeAdjustment = when (mode) {
                OurWaveMode.DISCOVER -> when {
                    isLiked -> -4.5f
                    isSoftLiked -> -2.0f
                    else -> 0.5f
                }
                OurWaveMode.OFFLINE -> if (isLiked) 1.2f else 0.2f
                OurWaveMode.PERSONAL -> when {
                    isVibeMatchedLike -> 0.85f
                    isLiked -> 0.35f
                    else -> 0.4f
                }
                OurWaveMode.TRACK -> 0.2f
                OurWaveMode.AI_PROMPT -> if (isLiked) 0.25f else 0.45f
            } + aiPickBoost
            val freshnessAdjustment = when {
                nowMs > 0L && !trackStats.isEmpty() -> {
                    trackStats.freshnessAdjustment(tasteKeys, nowMs, isOffline = mode == OurWaveMode.OFFLINE)
                }
                mode == OurWaveMode.OFFLINE && nowMs > 0L && lastPlayedAtByTasteKey.isNotEmpty() -> {
                    computeOfflineFreshness(tasteKeys, lastPlayedAtByTasteKey, nowMs)
                }
                else -> 0f
            }
            val isFocusedArtist = focusedArtist != null && primaryArtist == focusedArtist
            val sessionCooldown = if (!isFocusedArtist && primaryArtist.isNotEmpty() && primaryArtist in sessionCooldownArtists) {
                if (mode == OurWaveMode.AI_PROMPT && isAiPicked) -0.8f else -1.8f
            } else {
                0f
            }
            val acousticOffset = if (acousticTarget != null) {
                scoreAcousticAlignmentOrNull(tasteKeys, acousticTarget, audioFeaturesByTaste)
            } else {
                null
            }
            val acousticAdjustment = acousticOffset ?: 0f
            val jitter = random.nextFloat() * 0.65f
            val baseScore = artistContribution + genreContribution + moodBreakdown.total + modeAdjustment +
                freshnessAdjustment + sessionCooldown + acousticAdjustment + jitter
            val vecBreakdown = vectorContext?.score(
                track = track,
                primaryArtistKey = primaryArtist,
                rawArtistScore = rawArtistScore,
                mode = mode,
                phase = sessionMood.phase,
            ) ?: Vector32dBreakdown.ZERO
            RankedCandidate(
                track = track,
                primaryArtist = primaryArtist,
                originSeed = originSeed,
                isFamiliar = isLiked,
                baseScore = baseScore,
                vecScore = baseScore + vecBreakdown.total,
                artistW = artistContribution,
                genreW = genreContribution,
                moodW = moodBreakdown.moodOther,
                graphPos = moodBreakdown.graphPos,
                graphCool = moodBreakdown.graphCool,
                modeW = modeAdjustment,
                freshW = freshnessAdjustment,
                cooldownW = sessionCooldown,
                vecW = vecBreakdown.total,
                vecPos = vecBreakdown.positive,
                vecRep = vecBreakdown.repulsion,
                vecMeta = vecBreakdown.metaAdj,
                jitter = jitter,
                acousticOffset = acousticOffset?.let { round4(it.coerceIn(-0.5f, 0.5f)) },
            )
        }

        val interleaveClusters = sessionMood.phase == WaveMoodPhase.EXPLORING && originSeedsByTrackId.isNotEmpty()
        val canExplore = safeEpsilon > 0f && focusedArtist == null

        fun runSelect(useVectorScore: Boolean): List<DiversifiedPick> = selectDiversified(
            candidates = scored,
            useVectorScore = useVectorScore,
            limit = limit,
            mode = mode,
            focusedArtist = focusedArtist,
            maxPerArtistInBatch = maxPerArtistInBatch,
            hardMaxPerArtist = hardMaxPerArtist,
            minArtistSpacing = minArtistSpacing,
            recentArtistNames = recentArtistNames,
            startsAfterFamiliar = startsAfterFamiliar,
            interleaveClusters = interleaveClusters,
            canExplore = canExplore,
            safeEpsilon = safeEpsilon,
            random = random,
        )

        val selected = ArrayList<FullTrackInfo>(minOf(limit, scored.size))
        val traceItems = ArrayList<WaveScoreTraceItem>(minOf(limit, scored.size))
        data class PickedLogMeta(
            val pos: Int,
            val propensity: Float,
            val explored: Boolean,
            val tdiTeam: String?,
            val tdiRankA: Int,
            val tdiRankB: Int,
        )
        val pickedMetaByTrackId = HashMap<String, PickedLogMeta>(minOf(limit, scored.size) * 2)

        val experimentName: String?
        val topPoolSnapshot: List<RankedCandidate>
        val poolUsesVectorScore: Boolean

        when (effectiveExperiment) {
            WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING -> {
                experimentName = EXPERIMENT_TDI_V1_VEC32D
                poolUsesVectorScore = true
                val picksA = runSelect(useVectorScore = false)
                val picksB = runSelect(useVectorScore = true)
                val interleaved = TeamDraftInterleaver.interleave(
                    listA = picksA,
                    listB = picksB,
                    limit = limit,
                    idOf = { it.candidate.track.id },
                    artistKeyOf = { it.candidate.primaryArtist },
                    allowAdjacentSameArtist = focusedArtist != null,
                    random = random,
                )
                interleaved.forEachIndexed { pos, pick ->
                    val dp = pick.item
                    selected.add(dp.candidate.track)
                    traceItems.add(
                        dp.candidate.toTraceItem(
                            scoreOverride = dp.effectiveScore,
                            propensity = dp.propensity,
                            explored = dp.explored,
                            tdiTeam = pick.team,
                            tdiRankA = pick.rankA,
                            tdiRankB = pick.rankB,
                        )
                    )
                    pickedMetaByTrackId[dp.candidate.track.id] = PickedLogMeta(
                        pos = pos,
                        propensity = dp.propensity,
                        explored = dp.explored,
                        tdiTeam = pick.team,
                        tdiRankA = pick.rankA,
                        tdiRankB = pick.rankB,
                    )
                }
                val topA = scored.sortedByDescending { it.baseScore }.take(ML_POOL_LOG_LIMIT)
                val topB = scored.sortedByDescending { it.vecScore }.take(ML_POOL_LOG_LIMIT)
                val merged = LinkedHashMap<String, RankedCandidate>(ML_POOL_LOG_LIMIT * 2)
                for (c in topB) {
                    if (merged.size < ML_POOL_LOG_LIMIT) merged[c.track.id] = c
                }
                for (c in topA) {
                    if (merged.size < ML_POOL_LOG_LIMIT && c.track.id !in merged) merged[c.track.id] = c
                }
                topPoolSnapshot = merged.values.toList()
            }
            WaveRankerExperimentMode.VECTOR32D_ONLY -> {
                experimentName = EXPERIMENT_VEC32D_V1
                poolUsesVectorScore = true
                val picks = runSelect(useVectorScore = true)
                picks.forEachIndexed { pos, dp ->
                    selected.add(dp.candidate.track)
                    traceItems.add(
                        dp.candidate.toTraceItem(
                            scoreOverride = dp.effectiveScore,
                            propensity = dp.propensity,
                            explored = dp.explored,
                        )
                    )
                    pickedMetaByTrackId[dp.candidate.track.id] = PickedLogMeta(
                        pos = pos,
                        propensity = dp.propensity,
                        explored = dp.explored,
                        tdiTeam = null,
                        tdiRankA = -1,
                        tdiRankB = pos,
                    )
                }
                topPoolSnapshot = scored.sortedByDescending { it.vecScore }.take(ML_POOL_LOG_LIMIT)
            }
            WaveRankerExperimentMode.BASELINE_ONLY -> {
                experimentName = null
                poolUsesVectorScore = false
                val picks = runSelect(useVectorScore = false)
                picks.forEachIndexed { pos, dp ->
                    selected.add(dp.candidate.track)
                    traceItems.add(
                        dp.candidate.toTraceItem(
                            scoreOverride = dp.effectiveScore,
                            propensity = dp.propensity,
                            explored = dp.explored,
                        )
                    )
                    pickedMetaByTrackId[dp.candidate.track.id] = PickedLogMeta(
                        pos = pos,
                        propensity = dp.propensity,
                        explored = dp.explored,
                        tdiTeam = null,
                        tdiRankA = pos,
                        tdiRankB = -1,
                    )
                }
                topPoolSnapshot = scored.sortedByDescending { it.baseScore }.take(ML_POOL_LOG_LIMIT)
            }
        }

        val topPoolCandidates = topPoolSnapshot.map { cand ->
            val pickedMeta = pickedMetaByTrackId[cand.track.id]
            cand.toMlPoolItem(
                scoreOverride = if (poolUsesVectorScore) cand.vecScore else cand.baseScore,
                pickedPos = pickedMeta?.pos ?: -1,
                propensity = pickedMeta?.propensity ?: 0f,
                explored = pickedMeta?.explored ?: false,
                tdiTeam = pickedMeta?.tdiTeam,
                tdiRankA = pickedMeta?.tdiRankA ?: -1,
                tdiRankB = pickedMeta?.tdiRankB ?: -1,
            )
        }
        return RankedWaveResult(
            tracks = selected,
            traceItems = traceItems,
            topPoolCandidates = topPoolCandidates,
            explorationEpsilon = safeEpsilon,
            experimentName = experimentName,
        )
    }

    internal fun rankAndDiversifyWithMicroAi(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        rankingContext: MicroAiRankingContext,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String>,
        sessionMood: OurWaveSessionSnapshot,
        originSeedsByTrackId: Map<String, String> = emptyMap(),
        anchorOriginSeedKeys: Set<String> = emptySet(),
        startsAfterFamiliar: Boolean = false,
        lastPlayedAtByTasteKey: Map<String, Long> = emptyMap(),
        trackStats: TrackPlayStatsView = TrackPlayStatsView.EMPTY,
        focusedArtist: String? = null,
        nowMs: Long = 0L,
        explorationEpsilon: Float = 0f,
        experimentLabel: String? = EXPERIMENT_MICROAI_V1,
        minArtistSpacingOverride: Int? = null,
        hookSourcesByTrackId: Map<String, String> = emptyMap(),
        shiftHookIds: Set<String> = emptySet(),
        audioFeaturesByTaste: Map<String, TrackAudioFeatures> = emptyMap(),
        random: Random = Random.Default,
    ): RankedWaveResult {
        if (candidates.isEmpty() || limit <= 0) return RankedWaveResult(emptyList(), emptyList())
        val sceneAnchorArtistKeys = collectSceneAcousticArtistKeys(rankingContext)
        val acousticTarget = buildAcousticTarget(sessionMood, audioFeaturesByTaste, sceneAnchorArtistKeys)
        val safeEpsilon = explorationEpsilon.coerceIn(0f, 0.5f)
        val maxPerArtistInBatch = when (mode) {
            OurWaveMode.DISCOVER -> 1
            OurWaveMode.PERSONAL, OurWaveMode.OFFLINE, OurWaveMode.TRACK, OurWaveMode.AI_PROMPT -> 2
        }
        val hardMaxPerArtist: Int? = if (focusedArtist != null || mode == OurWaveMode.OFFLINE) {
            null
        } else {
            when (mode) {
                OurWaveMode.DISCOVER -> 1
                OurWaveMode.PERSONAL, OurWaveMode.TRACK, OurWaveMode.AI_PROMPT -> 2
                OurWaveMode.OFFLINE -> null
            }
        }
        val minArtistSpacing = minArtistSpacingOverride ?: when (mode) {
            OurWaveMode.DISCOVER -> 10
            OurWaveMode.PERSONAL, OurWaveMode.OFFLINE, OurWaveMode.TRACK, OurWaveMode.AI_PROMPT -> 6
        }
        val knownBatchArtists = HashSet<String>(candidates.size + recentArtistNames.size).apply {
            for (c in candidates) {
                normalizeTrackTastePart(c.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }?.let(::add)
            }
            for (name in recentArtistNames) {
                normalizeTrackTastePart(name).takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        val effectiveCandidates = if (focusedArtist == null && sessionMood.cooledArtists.isNotEmpty()) {
            val nonCooled = candidates.filter { track ->
                val artist = effectiveArtistKey(track, knownBatchArtists)
                artist.isEmpty() || artist !in sessionMood.cooledArtists
            }
            if (nonCooled.size >= 4) nonCooled else candidates
        } else {
            candidates
        }

        val scored = effectiveCandidates.map { track ->
            val primaryArtist = effectiveArtistKey(track, knownBatchArtists)
            val rawArtistScore = profile.artistWeights[primaryArtist] ?: 0f
            val normTrackId = normalizeCanonicalTrackId(track.id)
            val originSeed = originSeedsByTrackId[normTrackId]
            val isAnchorOrigin = sessionMood.phase != WaveMoodPhase.EXPLORING &&
                originSeed != null &&
                originSeed in anchorOriginSeedKeys
            val tasteKeys = trackTasteKeys(track)
            val isLiked = tasteKeys.any { it in profile.likedKeys }
            val isSoftLiked = !isLiked && tasteKeys.any { it in profile.softLikedKeys }
            val explicitHookSource = hookSourcesByTrackId[normTrackId]
            val resolvedHookSource = explicitHookSource ?: when {
                isAnchorOrigin -> WaveHookSource.ANCHOR.traceKey
                sessionMood.phase != WaveMoodPhase.EXPLORING -> WaveHookSource.NEIGHBOR.traceKey
                else -> null
            }
            val freshnessAdjustment = when {
                nowMs > 0L && !trackStats.isEmpty() ->
                    trackStats.freshnessAdjustment(tasteKeys, nowMs, isOffline = mode == OurWaveMode.OFFLINE)
                mode == OurWaveMode.OFFLINE && nowMs > 0L && lastPlayedAtByTasteKey.isNotEmpty() ->
                    computeOfflineFreshness(tasteKeys, lastPlayedAtByTasteKey, nowMs)
                else -> 0f
            }
            val breakdown = MicroAiRanker.scoreCandidate(
                track = track,
                context = rankingContext,
                rawArtistWeight = rawArtistScore,
                freshnessAdjustment = freshnessAdjustment,
                isAnchorOrigin = isAnchorOrigin,
                isLiked = isLiked,
                isSoftLiked = isSoftLiked,
            )
            val acousticOffset = if (acousticTarget != null) {
                scoreAcousticAlignmentOrNull(tasteKeys, acousticTarget, audioFeaturesByTaste)
            } else {
                null
            }
            val acousticAdjustment = acousticOffset ?: 0f
            val jitter = random.nextFloat() * 0.45f
            val c = breakdown.contributions
            val vecPos = c[MicroAiWeightSpec.IDX_COS_ACTIVE] + c[MicroAiWeightSpec.IDX_BEST_CLUSTER_SIM]
            val vecRep = c[MicroAiWeightSpec.IDX_REPULSION_TWIN] + c[MicroAiWeightSpec.IDX_REPULSION_SUBGENRE]
            val vecMeta = c[MicroAiWeightSpec.IDX_ERA_PROXIMITY] +
                c[MicroAiWeightSpec.IDX_SCRIPT_COMFORT] +
                c[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY] +
                breakdown.seasonalAdj +
                acousticAdjustment
            val adjustedLogit = breakdown.logit + acousticAdjustment
            val frozenFeatures = breakdown.features.map { v ->
                val clean = if (v.isFinite()) v.coerceIn(-10f, 10f) else 0f
                round4(clean)
            }
            val reasonCode = mapHookSourceToReasonCode(resolvedHookSource)
            RankedCandidate(
                track = track,
                primaryArtist = primaryArtist,
                originSeed = originSeed,
                isFamiliar = isLiked,
                baseScore = adjustedLogit,
                vecScore = adjustedLogit + jitter,
                artistW = c[MicroAiWeightSpec.IDX_ARTIST_AFFINITY],
                genreW = c[MicroAiWeightSpec.IDX_FAMILY_MATCH],
                moodW = c[MicroAiWeightSpec.IDX_ANCHOR_ORIGIN],
                graphPos = c[MicroAiWeightSpec.IDX_DIRECT_GRAPH_POS],
                graphCool = c[MicroAiWeightSpec.IDX_DISLIKE_SIM],
                modeW = c[MicroAiWeightSpec.IDX_IS_FAMILIAR_LIKE],
                freshW = c[MicroAiWeightSpec.IDX_TRACK_FRESHNESS],
                cooldownW = c[MicroAiWeightSpec.IDX_SESSION_COOLDOWN],
                vecW = adjustedLogit,
                vecPos = vecPos,
                vecRep = vecRep,
                vecMeta = vecMeta,
                jitter = jitter,
                isHook = isLiked || explicitHookSource != null,
                hookSource = resolvedHookSource,
                frozenFeatures = frozenFeatures,
                priorScore = round4(breakdown.priorScore.coerceIn(-25f, 25f)),
                personalOffset = round4(breakdown.personalOffset.coerceIn(-25f, 25f)),
                acousticOffset = acousticOffset?.let { round4(it.coerceIn(-0.5f, 0.5f)) },
                reasonCode = reasonCode,
            )
        }

        val interleaveClusters = sessionMood.phase == WaveMoodPhase.EXPLORING && originSeedsByTrackId.isNotEmpty()
        val primaryAnchorArtistNorm = if (
            sessionMood.phase != WaveMoodPhase.EXPLORING &&
            mode == OurWaveMode.PERSONAL &&
            focusedArtist == null
        ) {
            rankingContext.positiveAnchorArtists.firstOrNull()?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val canExplore = safeEpsilon > 0f && focusedArtist == null
        val picks = if (
            sessionMood.phase == WaveMoodPhase.SHIFTING &&
            shiftHookIds.isNotEmpty() &&
            sessionMood.shiftRatio > 0f
        ) {
            val anchorScored = scored.filter { normalizeCanonicalTrackId(it.track.id) !in shiftHookIds }
            val hookOrder = shiftHookIds.withIndex().associate { (idx, id) -> id to idx }
            val hookPicks = scored
                .filter { normalizeCanonicalTrackId(it.track.id) in shiftHookIds }
                .sortedBy { hookOrder[normalizeCanonicalTrackId(it.track.id)] ?: Int.MAX_VALUE }
                .map { DiversifiedPick(it, it.vecScore, 1f, explored = false) }
            val anchorPicks = selectDiversified(
                candidates = anchorScored,
                useVectorScore = true,
                limit = limit,
                mode = mode,
                focusedArtist = focusedArtist,
                maxPerArtistInBatch = maxPerArtistInBatch,
                hardMaxPerArtist = hardMaxPerArtist,
                minArtistSpacing = minArtistSpacing,
                recentArtistNames = recentArtistNames,
                startsAfterFamiliar = startsAfterFamiliar,
                interleaveClusters = false,
                canExplore = canExplore,
                safeEpsilon = safeEpsilon,
                random = random,
                primaryAnchorArtistNorm = primaryAnchorArtistNorm,
            )
            // Proportional cross-fade accumulator blends fading anchor picks with curated 4-tier alternative hooks.
            val merged = ArrayList<DiversifiedPick>(limit)
            var aIdx = 0
            var hIdx = 0
            var acc = if (sessionMood.shiftRatio >= 0.60f) 1.0f else 0.65f
            while (merged.size < limit && (aIdx < anchorPicks.size || hIdx < hookPicks.size)) {
                val wantHook = acc >= 1.0f
                if ((wantHook && hIdx < hookPicks.size) || aIdx >= anchorPicks.size) {
                    merged.add(hookPicks[hIdx++])
                    if (wantHook) acc -= 1.0f
                } else {
                    merged.add(anchorPicks[aIdx++])
                }
                acc += sessionMood.shiftRatio
            }
            merged
        } else {
            selectDiversified(
                candidates = scored,
                useVectorScore = true,
                limit = limit,
                mode = mode,
                focusedArtist = focusedArtist,
                maxPerArtistInBatch = maxPerArtistInBatch,
                hardMaxPerArtist = hardMaxPerArtist,
                minArtistSpacing = minArtistSpacing,
                recentArtistNames = recentArtistNames,
                startsAfterFamiliar = startsAfterFamiliar,
                interleaveClusters = interleaveClusters,
                canExplore = canExplore,
                safeEpsilon = safeEpsilon,
                random = random,
                primaryAnchorArtistNorm = primaryAnchorArtistNorm,
            )
        }

        val selected = ArrayList<FullTrackInfo>(picks.size)
        val traceItems = ArrayList<WaveScoreTraceItem>(picks.size)
        val pickedMetaByTrackId = HashMap<String, Triple<Int, Float, Boolean>>(picks.size * 2)
        picks.forEachIndexed { pos, dp ->
            selected.add(dp.candidate.track)
            traceItems.add(
                dp.candidate.toTraceItem(
                    scoreOverride = dp.effectiveScore,
                    propensity = dp.propensity,
                    explored = dp.explored,
                )
            )
            pickedMetaByTrackId[dp.candidate.track.id] = Triple(pos, dp.propensity, dp.explored)
        }
        val topPoolCandidates = scored
            .sortedByDescending { it.vecScore }
            .take(ML_POOL_LOG_LIMIT)
            .map { cand ->
                val pickedMeta = pickedMetaByTrackId[cand.track.id]
                cand.toMlPoolItem(
                    scoreOverride = cand.vecScore,
                    pickedPos = pickedMeta?.first ?: -1,
                    propensity = pickedMeta?.second ?: 0f,
                    explored = pickedMeta?.third ?: false,
                )
            }
        return RankedWaveResult(
            tracks = selected,
            traceItems = traceItems,
            topPoolCandidates = topPoolCandidates,
            explorationEpsilon = safeEpsilon,
            experimentName = experimentLabel,
        )
    }

    private fun selectDiversified(
        candidates: List<RankedCandidate>,
        useVectorScore: Boolean,
        limit: Int,
        mode: OurWaveMode,
        focusedArtist: String?,
        maxPerArtistInBatch: Int,
        hardMaxPerArtist: Int?,
        minArtistSpacing: Int,
        recentArtistNames: List<String>,
        startsAfterFamiliar: Boolean,
        interleaveClusters: Boolean,
        canExplore: Boolean,
        safeEpsilon: Float,
        random: Random,
        primaryAnchorArtistNorm: String? = null,
    ): List<DiversifiedPick> {
        val pool = candidates.toMutableList()
        val pickedList = ArrayList<DiversifiedPick>(minOf(limit, pool.size))
        val recentWindow = ArrayDeque<String>()
        for (name in recentArtistNames.takeLast(minArtistSpacing)) {
            val norm = normalizeTrackTastePart(name)
            if (norm.isNotEmpty()) recentWindow.addLast(norm)
        }
        val artistCountsInBatch = HashMap<String, Int>()
        val originCountsInBatch = HashMap<String, Int>()
        var lastOriginSeed: String? = null
        var lastSelectedArtist: String? = null
        val immediatePrevPlayedArtist = recentArtistNames.lastOrNull()?.let(::normalizeTrackTastePart).orEmpty()
        val effectiveFamiliarSpacing = if (interleaveClusters && mode == OurWaveMode.PERSONAL) {
            EXPLORING_FAMILIAR_MIN_SPACING
        } else {
            FAMILIAR_MIN_SPACING
        }
        var tracksSinceLastFamiliar = if (startsAfterFamiliar) 0 else effectiveFamiliarSpacing
        val strictEligible = if (canExplore) ArrayList<Pair<Int, Float>>(pool.size) else null
        val fallbackEligible = if (canExplore) ArrayList<Pair<Int, Float>>(pool.size) else null

        while (pickedList.size < limit && pool.isNotEmpty()) {
            var bestStrictIdx = -1
            var bestStrictScore = Float.NEGATIVE_INFINITY
            var bestFallbackIdx = -1
            var bestFallbackScore = Float.NEGATIVE_INFINITY
            var bestSpacedStrongIdx = -1
            var bestSpacedStrongBase = Float.NEGATIVE_INFINITY
            var bestAdjacentFallbackIdx = -1
            var bestAdjacentFallbackScore = Float.NEGATIVE_INFINITY
            strictEligible?.clear()
            fallbackEligible?.clear()

            for (i in pool.indices) {
                val cand = pool[i]
                val artist = cand.primaryArtist
                val isFocused = focusedArtist != null && artist == focusedArtist
                val isPrimaryAnchor = primaryAnchorArtistNorm != null && artist == primaryAnchorArtistNorm
                val batchCount = if (artist.isEmpty()) 0 else artistCountsInBatch[artist] ?: 0
                val effectiveHardMax = if (isPrimaryAnchor) LOCKED_ANCHOR_MAX_IN_BATCH else hardMaxPerArtist
                val effectiveMaxInBatch = if (isPrimaryAnchor) LOCKED_ANCHOR_MAX_IN_BATCH else maxPerArtistInBatch
                if (!isFocused && effectiveHardMax != null && artist.isNotEmpty() && batchCount >= effectiveHardMax) {
                    continue
                }
                val recentOccurrences = if (artist.isEmpty()) {
                    0
                } else if (isPrimaryAnchor) {
                    val tailSize = minOf(recentWindow.size, LOCKED_ANCHOR_MIN_SPACING)
                    (recentWindow.size - tailSize until recentWindow.size).count { recentWindow[it] == artist }
                } else {
                    recentWindow.count { it == artist }
                }
                val familiarSpacingOk = isFocused || !(cand.isFamiliar || cand.isHook) || mode == OurWaveMode.OFFLINE || tracksSinceLastFamiliar >= effectiveFamiliarSpacing
                val satisfiesStrict = isFocused || ((artist.isEmpty() || (batchCount < effectiveMaxInBatch && recentOccurrences == 0)) && familiarSpacingOk)
                val clusterBonus = if (interleaveClusters && cand.originSeed != null) {
                    val originCount = originCountsInBatch[cand.originSeed] ?: 0
                    val coverageBoost = when (originCount) {
                        0 -> 1.4f
                        1 -> 0.4f
                        else -> 0f
                    }
                    val alternateBoost = if (lastOriginSeed != null && cand.originSeed != lastOriginSeed) 0.55f else 0f
                    coverageBoost + alternateBoost
                } else {
                    0f
                }
                val hookBonus = if (interleaveClusters && mode == OurWaveMode.PERSONAL && (cand.isFamiliar || cand.isHook) && familiarSpacingOk) {
                    val originParity = if (cand.originSeed == null) 1.4f else 0f
                    val leadHook = if (pickedList.isEmpty()) 0.55f else 0f
                    originParity + leadHook
                } else {
                    0f
                }
                val candScore = if (useVectorScore) cand.vecScore else cand.baseScore
                val effectiveBase = candScore + clusterBonus + hookBonus

                if (satisfiesStrict) {
                    strictEligible?.add(i to effectiveBase)
                    if (effectiveBase > bestStrictScore) {
                        bestStrictScore = effectiveBase
                        bestStrictIdx = i
                    }
                }

                val familiarPenalty = if (!familiarSpacingOk) 5.0f else 0f
                val fallbackScore = effectiveBase - recentOccurrences * 8.0f - batchCount * 6.0f - familiarPenalty
                val isAdjacentSameArtist = !isFocused &&
                    hardMaxPerArtist != null &&
                    artist.isNotEmpty() &&
                    artist == lastSelectedArtist
                val isImmediateBoundaryRepeat = !isFocused &&
                    pickedList.isEmpty() &&
                    artist.isNotEmpty() &&
                    artist == immediatePrevPlayedArtist
                if (!satisfiesStrict &&
                    !isAdjacentSameArtist &&
                    !isImmediateBoundaryRepeat &&
                    (artist.isEmpty() || batchCount == 0) &&
                    effectiveBase > bestSpacedStrongBase
                ) {
                    bestSpacedStrongBase = effectiveBase
                    bestSpacedStrongIdx = i
                }
                if (isAdjacentSameArtist) {
                    if (fallbackScore > bestAdjacentFallbackScore) {
                        bestAdjacentFallbackScore = fallbackScore
                        bestAdjacentFallbackIdx = i
                    }
                } else {
                    fallbackEligible?.add(i to fallbackScore)
                    if (fallbackScore > bestFallbackScore) {
                        bestFallbackScore = fallbackScore
                        bestFallbackIdx = i
                    }
                }
            }

            // Avoid letting weak off-vibe tracks jump ahead of much stronger non-adjacent candidates held only by spacing.
            val preferStrongFallback = bestStrictIdx >= 0 &&
                bestSpacedStrongIdx >= 0 &&
                bestStrictScore < 1.25f &&
                bestSpacedStrongBase >= bestStrictScore + 1.8f
            val greedyIdx = when {
                preferStrongFallback -> bestSpacedStrongIdx
                bestStrictIdx >= 0 -> bestStrictIdx
                bestFallbackIdx >= 0 -> bestFallbackIdx
                pickedList.isEmpty() && bestAdjacentFallbackIdx >= 0 -> bestAdjacentFallbackIdx
                else -> break
            }

            var chosenIdx = greedyIdx
            var propensity = 1f
            var explored = false
            if (canExplore && !preferStrongFallback) {
                val activePool = when {
                    bestStrictIdx >= 0 -> strictEligible
                    bestFallbackIdx >= 0 -> fallbackEligible
                    else -> null
                }
                if (activePool != null && activePool.size >= 2) {
                    activePool.sortByDescending { it.second }
                    val k = minOf(EXPLORATION_TOP_K, activePool.size)
                    if (random.nextFloat() < safeEpsilon) {
                        val slot = random.nextInt(k)
                        chosenIdx = activePool[slot].first
                        explored = chosenIdx != greedyIdx
                    }
                    propensity = if (chosenIdx == greedyIdx) {
                        (1f - safeEpsilon) + safeEpsilon / k.toFloat()
                    } else {
                        safeEpsilon / k.toFloat()
                    }
                }
            }

            val picked = pool.removeAt(chosenIdx)
            val chosenScore = if (useVectorScore) picked.vecScore else picked.baseScore
            pickedList.add(
                DiversifiedPick(
                    candidate = picked,
                    effectiveScore = chosenScore,
                    propensity = round4(propensity),
                    explored = explored,
                )
            )
            lastOriginSeed = picked.originSeed
            if (picked.originSeed != null) {
                originCountsInBatch[picked.originSeed] = (originCountsInBatch[picked.originSeed] ?: 0) + 1
            }
            tracksSinceLastFamiliar = if (picked.isFamiliar || picked.isHook) 0 else (tracksSinceLastFamiliar + 1)
            if (picked.primaryArtist.isNotEmpty()) {
                lastSelectedArtist = picked.primaryArtist
                artistCountsInBatch[picked.primaryArtist] = (artistCountsInBatch[picked.primaryArtist] ?: 0) + 1
                if (recentWindow.size >= minArtistSpacing) recentWindow.removeFirst()
                recentWindow.addLast(picked.primaryArtist)
            } else {
                lastSelectedArtist = null
            }
        }
        return pickedList
    }

    private fun computeMoodAdjustment(
        track: FullTrackInfo,
        primaryArtist: String,
        normGenre: String,
        mode: OurWaveMode,
        sessionMood: OurWaveSessionSnapshot,
        similarityGraph: ArtistSimilarityGraph,
    ): MoodBreakdown {
        var moodOther = 0f
        var graphPos = 0f
        var graphCool = 0f
        val isOffline = mode == OurWaveMode.OFFLINE
        if (normGenre.isNotEmpty()) {
            if (sessionMood.phase == WaveMoodPhase.LOCKED && normGenre in sessionMood.lockedGenres) {
                moodOther += if (isOffline) 1.5f else 0.7f
            } else if (normGenre in sessionMood.cooledGenres) {
                moodOther -= if (isOffline) 1.3f else 0.75f
            }
        }
        if (sessionMood.phase == WaveMoodPhase.LOCKED && sessionMood.lockedYears.isNotEmpty()) {
            val year = track.albums.firstOrNull()?.year?.takeIf { it > 1900 }
            val genreCompatible = normGenre.isEmpty() ||
                sessionMood.lockedGenres.isEmpty() ||
                normGenre in sessionMood.lockedGenres
            if (year != null && genreCompatible && sessionMood.lockedYears.any { abs(it - year) <= 7 }) {
                moodOther += if (isOffline) 0.65f else 0.4f
            }
        }
        if (primaryArtist.isNotEmpty()) {
            var bestPositiveSim = 0f
            var bestDirectPositiveSim = 0f
            if (!similarityGraph.isEmpty()) {
                for (anchor in sessionMood.positiveAnchors) {
                    val anchorArtist = normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                    if (anchorArtist.isEmpty() || anchorArtist == primaryArtist) continue
                    val sim = similarityGraph.similarity(anchorArtist, primaryArtist)
                    if (sim > bestPositiveSim) bestPositiveSim = sim
                    val directSim = similarityGraph.directSimilarity(anchorArtist, primaryArtist)
                    if (directSim > bestDirectPositiveSim) bestDirectPositiveSim = directSim
                }
                if (bestPositiveSim > 0f) {
                    val lockedMult = if (isOffline) 2.6f else 1.8f
                    val exploringMult = if (isOffline) 1.5f else 1.0f
                    graphPos += bestPositiveSim * if (sessionMood.phase == WaveMoodPhase.LOCKED) lockedMult else exploringMult
                }
                var bestSoftSim = 0f
                for (anchor in sessionMood.softAttentionAnchors) {
                    val anchorArtist = normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                    if (anchorArtist.isEmpty() || anchorArtist == primaryArtist) continue
                    val sim = similarityGraph.similarity(anchorArtist, primaryArtist)
                    if (sim > bestSoftSim) bestSoftSim = sim
                }
                if (bestSoftSim > 0f) {
                    graphPos += bestSoftSim * if (isOffline) 1.1f else 0.75f
                }
            }
            if (primaryArtist in sessionMood.cooledArtists) {
                moodOther -= if (isOffline) 2.2f else 2.6f
            } else if (!similarityGraph.isEmpty() && bestDirectPositiveSim < 0.2f && sessionMood.cooledArtists.isNotEmpty()) {
                var maxCooledSim = 0f
                for (cooled in sessionMood.cooledArtists) {
                    val sim = similarityGraph.directSimilarity(cooled, primaryArtist)
                    if (sim > maxCooledSim) maxCooledSim = sim
                }
                if (maxCooledSim > 0.35f) {
                    graphCool -= maxCooledSim * if (isOffline) 1.3f else 2.2f
                }
            }
        }
        return MoodBreakdown(moodOther = moodOther, graphPos = graphPos, graphCool = graphCool)
    }

    private fun computeOfflineFreshness(
        tasteKeys: List<String>,
        lastPlayedAtByTasteKey: Map<String, Long>,
        nowMs: Long,
    ): Float {
        var latestPlayedAt = 0L
        for (k in tasteKeys) {
            val ts = lastPlayedAtByTasteKey[k] ?: continue
            if (ts > latestPlayedAt) latestPlayedAt = ts
        }
        if (latestPlayedAt <= 0L) return 0.55f
        val ageHours = (nowMs - latestPlayedAt).coerceAtLeast(0L) / 3_600_000.0
        return when {
            ageHours < 12.0 -> -0.95f
            ageHours < 48.0 -> -0.35f
            ageHours > 24.0 * 14 -> 0.45f
            else -> 0f
        }
    }

    private data class RankedCandidate(
        val track: FullTrackInfo,
        val primaryArtist: String,
        val originSeed: String?,
        val isFamiliar: Boolean,
        val baseScore: Float,
        val vecScore: Float,
        val artistW: Float,
        val genreW: Float,
        val moodW: Float,
        val graphPos: Float,
        val graphCool: Float,
        val modeW: Float,
        val freshW: Float,
        val cooldownW: Float,
        val vecW: Float,
        val vecPos: Float,
        val vecRep: Float,
        val vecMeta: Float,
        val jitter: Float,
        val isHook: Boolean = isFamiliar,
        val hookSource: String? = null,
        val frozenFeatures: List<Float>? = null,
        val priorScore: Float? = null,
        val personalOffset: Float? = null,
        val acousticOffset: Float? = null,
        val reasonCode: String? = null,
    ) {
        fun toTraceItem(
            scoreOverride: Float = baseScore,
            propensity: Float = 1f,
            explored: Boolean = false,
            tdiTeam: String? = null,
            tdiRankA: Int = -1,
            tdiRankB: Int = -1,
        ): WaveScoreTraceItem = WaveScoreTraceItem(
            id = track.id,
            artist = track.artists.joinToString(", ") { it.name },
            title = track.title,
            genre = track.albums.firstOrNull()?.genre,
            year = track.albums.firstOrNull()?.year,
            originSeed = originSeed,
            isLiked = isFamiliar,
            score = round2(scoreOverride),
            artistW = round2(artistW),
            genreW = round2(genreW),
            moodW = round2(moodW),
            graphPos = round2(graphPos),
            graphCool = round2(graphCool),
            modeW = round2(modeW),
            freshW = round2(freshW),
            cooldownW = round2(cooldownW),
            vecW = round2(vecW),
            vecPos = round2(vecPos),
            vecRep = round2(vecRep),
            vecMeta = round2(vecMeta),
            jitter = round2(jitter),
            propensity = propensity,
            explored = explored,
            tdiTeam = tdiTeam,
            tdiRankA = tdiRankA,
            tdiRankB = tdiRankB,
            hookSource = hookSource,
            frozenFeatures = frozenFeatures,
            priorScore = priorScore,
            personalOffset = personalOffset,
            acousticOffset = acousticOffset,
            reasonCode = reasonCode,
        )

        fun toMlPoolItem(
            scoreOverride: Float = baseScore,
            pickedPos: Int,
            propensity: Float,
            explored: Boolean,
            tdiTeam: String? = null,
            tdiRankA: Int = -1,
            tdiRankB: Int = -1,
        ): WaveMlPoolItem = WaveMlPoolItem(
            id = track.id,
            artist = track.artists.joinToString(", ") { it.name },
            score = round2(scoreOverride),
            propensity = propensity,
            pickedPos = pickedPos,
            explored = explored,
            artistW = round2(artistW),
            genreW = round2(genreW),
            moodW = round2(moodW),
            graphPos = round2(graphPos),
            graphCool = round2(graphCool),
            modeW = round2(modeW),
            freshW = round2(freshW),
            cooldownW = round2(cooldownW),
            vecW = round2(vecW),
            vecPos = round2(vecPos),
            vecRep = round2(vecRep),
            vecMeta = round2(vecMeta),
            tdiTeam = tdiTeam,
            tdiRankA = tdiRankA,
            tdiRankB = tdiRankB,
            hookSource = hookSource,
        )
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

    internal fun isShortNonMusicClip(track: FullTrackInfo): Boolean =
        track.durationMs in 1L until MIN_ONLINE_TRACK_DURATION_MS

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

    private val LOW_QUALITY_TITLE_REGEX = Regex(
        """\b(?:over\s*slowed|slowed|sped\s*up|speed\s*up|nightcore|8d\s*audio|16d\s*audio|bootleg|mashup|mash\s*up|free\s*download|1\s*hour|10\s*hours?|karaoke|sound[- ]?a[- ]?like|remix\s+this\s+short|youtube\s+shorts?|audio\s+commentary|track[- ]by[- ]track|spoken\s+word|q\s*&\s*a\s+session)\b|(?:the\s+story\s+of|la\s+historia\s+de|l'histoire\s+de)\s+['"«]|\{[^}]*(?:slow|reverb)[^}]*\}|\bslowed\s*(?:\+|&|and)\s*reverb\b|\b(?:128|192|256|320)kbit|\b(?:10|174|285|396|417|432|528|639|741|852|963)\s*hz\b|\b(?:binaural|brainwave|solfeggio|white\s+noise|brown\s+noise|pink\s+noise|rain\s+sounds?|sleep\s+sounds?|meditation\s+music|asmr|audiobook)\b|\b(?:asot|abgt|fyh|fsoe|tatw|gdjb)\s*\d+\b|[\(\[]\s*(?:lyrics?|outro|intro|interlude|skit|beats\s+intro|service\s+for\s+dreamers|classic\s+selection|mix\s+cut|mixed)\s*[\)\]]|[\(\[][^\)\]]*\bdub(?:\s+mix)?\s*[\)\]]|^\s*intro(?:\s*\d+)?\s*$|(?:-\s*|\[\s*|\(\s*)(?:official\s+)?(?:music|lyric)s?\s+video\b|\blyrics?\s+video\b|\b(?:outro|interlude|skit)\s*$|\|\s*(?:female\s+|male\s+|acoustic\s+)?cover\b|#(?:shorts?|findamelody)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val LOW_QUALITY_ARTIST_REGEX = Regex(
        """\b(?:7clouds|tribute\s+band|studio\s+group|greatest\s+hits|the\s+big\s+80s\s+guys|classic\s+sounds|movie\s+sounds\s+unlimited|karaoke|cover\s+band|(?:80|90)'?s\s+hits|relax\s+bgm|best\s+music\s+relax|healing\s+frequencies|solfeggio|miracle\s+tones|body\s*&\s*spirit|binaural\s+beats|white\s+noise|sleep\s+music|study\s+music|meditation\s+music|nature\s+sounds?|lofi\s+sleep|lo-?fi\s+beats|jazzy\s+coffee)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PROMPT_ALLOWS_EDITS_REGEX = Regex(
        """slowed|sped|nightcore|ремикс|remix|лайв|live|концерт|кавер|cover|bootleg|mashup|мешап|мэшап""",
        RegexOption.IGNORE_CASE,
    )
    private val PROMPT_ALLOWS_HOLIDAY_REGEX = Regex(
        """рождеств|новогодн|новый\s+год|christmas|x-?mas|jingle\s+bells|new\s+year""",
        RegexOption.IGNORE_CASE,
    )

    internal fun promptAllowsEdits(prompt: String?): Boolean =
        !prompt.isNullOrBlank() && PROMPT_ALLOWS_EDITS_REGEX.containsMatchIn(prompt)

    internal fun promptAllowsHoliday(prompt: String?): Boolean =
        !prompt.isNullOrBlank() && PROMPT_ALLOWS_HOLIDAY_REGEX.containsMatchIn(prompt)

    private fun round2(value: Float): Float = kotlin.math.round(value * 100f) / 100f

    private fun round4(value: Float): Float = kotlin.math.round(value * 10_000f) / 10_000f

    private const val ML_POOL_LOG_LIMIT = 25
    private const val EXPLORATION_TOP_K = 5
    private const val EXPERIMENT_TDI_V1_VEC32D = "tdi_v1_vec32d"
    private const val EXPERIMENT_VEC32D_V1 = "vec32d_v1"
    private const val EXPERIMENT_MICROAI_V1 = "microai_v1"

    fun buildCalibrationAnchors(
        seedTracks: List<FullTrackInfo>,
        resolvedVideoIdsBySeedId: Map<String, String>,
        mode: OurWaveMode,
        sessionMood: OurWaveSessionSnapshot,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        isDisliked: (FullTrackInfo) -> Boolean = { false },
    ): List<Pair<String, FullTrackInfo>> {
        if (sessionMood.phase != WaveMoodPhase.EXPLORING) return emptyList()
        if (mode != OurWaveMode.PERSONAL) return emptyList()
        for (seed in seedTracks) {
            val resolvedVid = resolvedVideoIdsBySeedId[seed.id]
            val playable = if (seed.id.startsWith("liked:")) {
                if (resolvedVid.isNullOrBlank()) continue
                seed.copy(id = "yt:$resolvedVid")
            } else {
                seed
            }
            val normId = normalizeCanonicalTrackId(playable.id)
            if (normId.isBlank() || normId in excludedNormalizedIds) continue
            val keys = trackTasteKeys(playable)
            if (keys.any { it in excludedTasteKeys }) continue
            if (isDisliked(playable)) continue
            val originSeedKey = resolvedVid?.let { "yt:$it" } ?: normId
            return listOf(originSeedKey to playable)
        }
        return emptyList()
    }

    internal data class AcousticAnchorTarget(
        val energy: Float,
        val crestDb: Float,
        val bassRatio: Float,
        val phaseScale: Float,
    )

    internal fun buildAcousticTarget(
        sessionMood: OurWaveSessionSnapshot,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
        sceneArtistKeys: Set<String> = emptySet(),
    ): AcousticAnchorTarget? {
        if (audioFeaturesByTaste.isEmpty() || sessionMood.positiveAnchors.isEmpty()) return null
        val phaseScale = when (sessionMood.phase) {
            WaveMoodPhase.LOCKED -> 1.0f
            WaveMoodPhase.SHIFTING -> 0.5f
            WaveMoodPhase.EXPLORING -> return null
        }
        var sumW = 0f
        var sumEnergy = 0f
        var sumCrest = 0f
        var sumBass = 0f
        sessionMood.positiveAnchors.forEachIndexed { idx, anchor ->
            val feat = findAudioFeatures(trackTasteKeys(anchor), audioFeaturesByTaste) ?: return@forEachIndexed
            val w = 1f / (idx + 1).toFloat()
            sumW += w
            sumEnergy += feat.energy * w
            sumCrest += feat.crestDb * w
            sumBass += feat.bassRatio * w
        }
        // Fallback to the active scene's measured acoustic centroid when exact anchor tracks haven't been analyzed yet.
        if (sumW <= 0f) {
            val fallbackArtists = HashSet<String>(sceneArtistKeys.size + sessionMood.positiveAnchors.size)
            fallbackArtists.addAll(sceneArtistKeys)
            for (anchor in sessionMood.positiveAnchors) {
                normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                    .takeIf { it.isNotEmpty() }
                    ?.let(fallbackArtists::add)
            }
            if (fallbackArtists.isNotEmpty()) {
                for ((tasteKey, feat) in audioFeaturesByTaste) {
                    val artistPart = tasteKey.substringBefore("::")
                    if (artistPart in fallbackArtists) {
                        val w = (feat.analyzedSeconds / 120f).coerceIn(0.35f, 1.5f)
                        sumW += w
                        sumEnergy += feat.energy * w
                        sumCrest += feat.crestDb * w
                        sumBass += feat.bassRatio * w
                    }
                }
            }
        }
        if (sumW <= 0f) return null
        return AcousticAnchorTarget(
            energy = sumEnergy / sumW,
            crestDb = sumCrest / sumW,
            bassRatio = sumBass / sumW,
            phaseScale = phaseScale,
        )
    }

    private fun collectSceneAcousticArtistKeys(context: MicroAiRankingContext): Set<String> {
        val map = context.map ?: return emptySet()
        val anchorSlots = context.positiveAnchorSlots
        if (anchorSlots.isEmpty() || context.clusters.clusters.isEmpty()) return emptySet()
        var bestCluster = context.clusters.clusters.firstOrNull()
        var bestSim = -1f
        for (cluster in context.clusters.clusters) {
            for (aSlot in anchorSlots) {
                val sim = map.localSimilarityToAnchor(aSlot, cluster.medoidSlot)
                if (sim > bestSim) {
                    bestSim = sim
                    bestCluster = cluster
                }
            }
        }
        if (bestCluster == null || bestSim < 0.25f) return emptySet()
        val keys = HashSet<String>(bestCluster.anchorSlots.size + 2)
        normalizeTrackTastePart(map.displayName(bestCluster.medoidSlot)).takeIf { it.isNotEmpty() }?.let(keys::add)
        for (slot in bestCluster.anchorSlots) {
            if (slot in 0 until map.artistCount) {
                normalizeTrackTastePart(map.displayName(slot)).takeIf { it.isNotEmpty() }?.let(keys::add)
            }
        }
        return keys
    }

    internal fun scoreAcousticAlignment(
        tasteKeys: List<String>,
        target: AcousticAnchorTarget,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): Float = scoreAcousticAlignmentOrNull(tasteKeys, target, audioFeaturesByTaste) ?: 0f

    internal fun scoreAcousticAlignmentOrNull(
        tasteKeys: List<String>,
        target: AcousticAnchorTarget,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): Float? {
        val feat = findAudioFeatures(tasteKeys, audioFeaturesByTaste) ?: return null
        val energyDiff = abs(feat.energy - target.energy)
        val crestDiff = (abs(feat.crestDb - target.crestDb) / 14f).coerceIn(0f, 1f)
        val bassDiff = abs(feat.bassRatio - target.bassRatio)
        val mismatch = 0.55f * energyDiff + 0.30f * crestDiff + 0.15f * bassDiff
        return (((0.35f - mismatch) * 0.90f).coerceIn(-0.25f, 0.25f)) * target.phaseScale
    }

    internal fun mapHookSourceToReasonCode(hookSource: String?): String? = when (hookSource) {
        WaveHookSource.LIKE.traceKey -> "hook_like"
        WaveHookSource.SOFT_LIKE.traceKey -> "hook_soft_like"
        WaveHookSource.PLAYLIST.traceKey -> "hook_playlist"
        WaveHookSource.POPULAR_FLAGSHIP.traceKey -> "hook_flagship"
        WaveHookSource.ANCHOR.traceKey -> "direct_anchor"
        WaveHookSource.NEIGHBOR.traceKey -> "anchor_neighbor"
        else -> null
    }

    private fun findAudioFeatures(
        tasteKeys: List<String>,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): TrackAudioFeatures? {
        for (key in tasteKeys) {
            audioFeaturesByTaste[key]?.let { return it }
        }
        return null
    }

    fun trackTasteKeys(track: FullTrackInfo): List<String> {
        val artists = track.artists.map { it.name }
        return buildTrackTasteLookupKeys(artists.joinToString(", "), track.title, artists, track.version)
    }

    private val TITLE_ARTIST_SEPARATORS = listOf(" - ", " — ", " – ", " / ")
    private val BRIDGEABLE_LOCKED_FAMILIES = setOf("electronic", "metal", "ambient_newage")
    private const val MIN_ONLINE_TRACK_DURATION_MS = 85_000L
    private const val SESSION_COOLDOWN_WINDOW = 14
    private const val FAMILIAR_MIN_SPACING = 5
    private const val EXPLORING_FAMILIAR_MIN_SPACING = 3
    private const val LOCKED_ANCHOR_MAX_IN_BATCH = 5
    private const val LOCKED_ANCHOR_MIN_SPACING = 2
}

