package io.github.audiz.wave

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.PROVIDER_YOUTUBE
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatEntry
import kotlin.math.abs
import kotlin.math.ln
import kotlin.random.Random

internal object OurWaveSeedSelector {
    val BROAD_UMBRELLA_GENRES: Set<String> = setOf(
        "pop", "rock", "electronics", "electronic", "indie", "alternative", "dance", "metal",
    )
    private val BRIDGEABLE_LOCKED_FAMILIES = setOf("electronic", "metal", "ambient_newage")

    fun buildTasteProfile(
        likes: List<LikedTrackEntry>,
        implicitArtistScores: Map<String, Float>,
        nowMs: Long,
        softLikedEntries: List<TrackPlayStatEntry> = emptyList(),
        recentHighSkipArtists: Map<String, Float> = emptyMap(),
        explicitPositiveArtists: Map<String, Float> = emptyMap(),
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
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

        for (sig in collectionSignals.artistSignals) {
            if (!sig.isExplicitlyLiked || sig.normKey.isEmpty() || sig.weight <= 0f) continue
            val existing = artistWeights[sig.normKey] ?: 0f
            artistWeights[sig.normKey] = if (existing > 0f) {
                maxOf(existing, sig.weight) + 0.5f
            } else {
                sig.weight
            }
        }
        for ((normGenre, weight) in collectionSignals.genreWeights) {
            if (normGenre.isNotEmpty() && weight > 0f) {
                genreWeights[normGenre] = (genreWeights[normGenre] ?: 0f) + weight
            }
        }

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

        for ((rawArtist, explicitWeight) in explicitPositiveArtists) {
            if (explicitWeight <= 0f) continue
            val norm = normalizeTrackTastePart(rawArtist)
            if (norm.isNotEmpty()) {
                val existing = artistWeights[norm] ?: 0f
                if (explicitWeight > existing) {
                    artistWeights[norm] = explicitWeight
                }
            }
        }

        val likedArtistWeights = HashMap(artistWeights)

        for (sig in collectionSignals.artistSignals) {
            if (sig.isExplicitlyLiked || sig.normKey.isEmpty() || sig.weight <= 0f) continue
            val existing = artistWeights[sig.normKey] ?: 0f
            artistWeights[sig.normKey] = if (existing > 0f) {
                existing + minOf(0.6f, sig.weight * 0.35f)
            } else {
                sig.weight
            }
        }

        for ((artist, score) in implicitArtistScores) {
            if (artist.isNotBlank()) {
                val likedBase = likedArtistWeights[artist]
                val updated = (artistWeights[artist] ?: 0f) + score
                // Keep liked artists out of long-term negative weights; in-session cooldown handles temporary mood shifts.
                artistWeights[artist] = if (likedBase != null && likedBase > 0f) {
                    maxOf(likedBase * 0.35f, updated)
                } else {
                    updated
                }
            }
        }
        // Dampen chronically skipped artists (>=75% skips over 2 weeks) without pushing liked artists deeply negative.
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

    fun eraBucketFor(year: Int?): String? {
        if (year == null || year <= 1900) return null
        return when {
            year < 2000 -> "retro"
            year <= 2013 -> "2000s"
            else -> "modern"
        }
    }

    fun clusterKeyFor(genre: String?, year: Int?): String {
        val normGenre = genre?.let(::normalizeTrackTastePart).orEmpty()
        if (normGenre.isEmpty()) return ""
        if (normGenre in BROAD_UMBRELLA_GENRES) {
            val era = eraBucketFor(year)
            if (era != null) return "$normGenre:$era"
        }
        return normGenre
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

    fun isCompatibleLockedExtraSeed(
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

    fun isCompatibleLockedSoftAnchor(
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

    fun isVibeMatchedLike(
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
                // Soften recency bias in exploring mode so long-time favorites keep surfacing.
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
            if (seed.id.startsWith("artist_seed:") || seed.title.isBlank()) continue
            val resolvedVid = resolvedVideoIdsBySeedId[seed.id]
            val playable = if (seed.id.startsWith("liked:")) {
                if (resolvedVid.isNullOrBlank()) continue
                seed.copy(id = "yt:$resolvedVid")
            } else {
                seed
            }
            val normId = normalizeCanonicalTrackId(playable.id)
            if (normId.isBlank() || normId in excludedNormalizedIds) continue
            val keys = WaveTrackQualityFilter.trackTasteKeys(playable)
            if (keys.any { it in excludedTasteKeys }) continue
            if (isDisliked(playable)) continue
            val originSeedKey = resolvedVid?.let { "yt:$it" } ?: normId
            return listOf(originSeedKey to playable)
        }
        return emptyList()
    }
}
