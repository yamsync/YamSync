package io.github.audiz.wave

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatEntry

internal object OurWaveSeedPlanner {
    fun selectSeedTracks(
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        likes: List<LikedTrackEntry>,
        historyTracks: List<FullTrackInfo>,
        downloaded: List<FullTrackInfo>,
        softLikedEntries: List<TrackPlayStatEntry>,
        profile: OurWaveTasteProfile,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        similarityGraph: ArtistSimilarityGraph,
        isTrackDisliked: (FullTrackInfo) -> Boolean,
        now: Long,
        collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
    ): List<FullTrackInfo> {
        if (mode == OurWaveMode.TRACK) return listOfNotNull(anchorTrack)

        val avoidArtists = recentPastTracks
            .takeLast(12)
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
            .filterTo(HashSet()) { it.isNotEmpty() }
            .apply { addAll(sessionMood.cooledArtists) }

        val effectiveHistoryFallback = if (likes.isEmpty() && collectionSignals.fallbackSeedTracks.isNotEmpty()) {
            val seenIds = HashSet<String>(historyTracks.size + collectionSignals.fallbackSeedTracks.size)
            buildList {
                for (t in historyTracks) {
                    if (seenIds.add(normalizeCanonicalTrackId(t.id))) add(t)
                }
                for (t in collectionSignals.fallbackSeedTracks) {
                    if (!isTrackDisliked(t) && seenIds.add(normalizeCanonicalTrackId(t.id))) add(t)
                }
            }
        } else {
            historyTracks
        }

        val softLikeSeeds = softLikedEntries
            .filter {
                it.completedCount >= 3 &&
                    it.key !in profile.likedKeys &&
                    it.trackId.isNotBlank() &&
                    !it.trackId.startsWith("liked:")
            }
            .map { it.toFullTrackInfo() }
            .filterNot(isTrackDisliked)

        val lockedAnchors = if (sessionMood.phase != WaveMoodPhase.EXPLORING) {
            sessionMood.positiveAnchors.ifEmpty { sessionMood.softAttentionAnchors.take(2) }
        } else {
            emptyList()
        }

        val moodSeeds = if (lockedAnchors.isNotEmpty()) {
            selectLockedModeSeeds(
                lockedAnchors = lockedAnchors,
                likes = likes,
                profile = profile,
                avoidArtists = avoidArtists,
                sessionMood = sessionMood,
                similarityGraph = similarityGraph,
                now = now,
            )
        } else {
            selectExploringModeSeeds(
                likes = likes,
                historyTracks = effectiveHistoryFallback,
                softLikeSeeds = softLikeSeeds,
                profile = profile,
                avoidArtists = avoidArtists,
                sessionMood = sessionMood,
                similarityGraph = similarityGraph,
                now = now,
            )
        }

        if (moodSeeds.isNotEmpty()) return moodSeeds
        val downloadedFallback = pickRandomTracks(downloaded, 2)
        if (downloadedFallback.isNotEmpty()) return downloadedFallback
        return buildSyntheticCollectionArtistSeeds(collectionSignals, avoidArtists)
    }

    private fun pickRandomTracks(source: List<FullTrackInfo>, count: Int): List<FullTrackInfo> {
        if (source.isEmpty() || count <= 0) return emptyList()
        if (source.size <= count) return source.shuffled()
        val pickedIndices = HashSet<Int>(count * 2)
        val out = ArrayList<FullTrackInfo>(count)
        while (out.size < count) {
            val idx = kotlin.random.Random.nextInt(source.size)
            if (pickedIndices.add(idx)) out.add(source[idx])
        }
        return out
    }

    private fun buildSyntheticCollectionArtistSeeds(
        collectionSignals: UserCollectionTasteBundle,
        avoidArtists: Set<String>,
    ): List<FullTrackInfo> {
        if (collectionSignals.artistSignals.isEmpty()) return emptyList()
        val pool = collectionSignals.artistSignals
            .filter { it.normKey !in avoidArtists && it.displayName.isNotBlank() }
            .take(40)
            .shuffled()
        return pool.take(5).map { sig ->
            val seedSuffix = if (sig.yandexArtistId > 0L) sig.yandexArtistId.toString() else sig.normKey
            FullTrackInfo(
                id = "artist_seed:$seedSuffix",
                title = "",
                artists = listOf(FullArtistInfo(id = sig.yandexArtistId, name = sig.displayName, available = true)),
                available = true,
            )
        }
    }

    private fun selectLockedModeSeeds(
        lockedAnchors: List<FullTrackInfo>,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        avoidArtists: Set<String>,
        sessionMood: OurWaveSessionSnapshot,
        similarityGraph: ArtistSimilarityGraph,
        now: Long,
    ): List<FullTrackInfo> {
        val anchors = lockedAnchors.take(3)
        val anchorIds = anchors.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
        val primaryAnchorArtists = anchors
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
            .filterTo(HashSet()) { it.isNotEmpty() }
        val primaryAnchorGenres = collectGenresForAnchors(sessionMood.lockedGenres, anchors, primaryAnchorArtists, likes)
        val primaryAnchorYears = collectYearsForAnchors(sessionMood.lockedYears, anchors, primaryAnchorArtists, likes)

        val softExtra = if (anchors.size < 2) {
            sessionMood.softAttentionAnchors
                .filter { cand ->
                    normalizeCanonicalTrackId(cand.id) !in anchorIds &&
                        OurWaveRanker.isCompatibleLockedSoftAnchor(
                            candidate = cand,
                            anchorArtists = primaryAnchorArtists,
                            anchorGenres = primaryAnchorGenres,
                            anchorYears = primaryAnchorYears,
                            cooledArtists = sessionMood.cooledArtists,
                            cooledGenres = sessionMood.cooledGenres,
                            similarityGraph = similarityGraph,
                        )
                }
                .take(1)
        } else {
            emptyList()
        }

        val combinedAnchors = anchors + softExtra
        val combinedAnchorIds = combinedAnchors.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
        val anchorArtists = combinedAnchors
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
            .filterTo(HashSet()) { it.isNotEmpty() }
        // YouTube anchor tracks often omit genre/year tags; infer them from the user's likes for the same artist.
        val extraArtists = anchorArtists - primaryAnchorArtists
        val inferredAnchorGenres = collectGenresForAnchors(primaryAnchorGenres, softExtra, extraArtists, likes)
        val inferredAnchorYears = collectYearsForAnchors(primaryAnchorYears, softExtra, extraArtists, likes)

        val extraCount = (OurWaveRadioCollector.MAX_RADIO_SEEDS_PER_BATCH - combinedAnchors.size).coerceIn(0, 2)
        val extra = if (extraCount > 0) {
            val extraAvoidArtists = avoidArtists + anchorArtists
            val vibeCompatibleLikes = likes.filter { entry ->
                OurWaveRanker.isCompatibleLockedExtraSeed(
                    entry = entry,
                    anchorArtists = anchorArtists,
                    anchorGenres = inferredAnchorGenres,
                    anchorYears = inferredAnchorYears,
                    avoidArtists = extraAvoidArtists,
                    cooledGenres = sessionMood.cooledGenres,
                    similarityGraph = similarityGraph,
                )
            }
            if (vibeCompatibleLikes.isNotEmpty()) {
                OurWaveRanker.selectDiverseSeeds(
                    likes = vibeCompatibleLikes,
                    historyFallback = emptyList(),
                    maxSeeds = extraCount,
                    nowMs = now,
                    avoidArtists = extraAvoidArtists,
                    cooledArtists = sessionMood.cooledArtists,
                    preferredGenres = inferredAnchorGenres,
                    avoidGenres = sessionMood.cooledGenres,
                    avoidSeedIds = sessionMood.rejectedSeedIds + combinedAnchorIds,
                    highSkipArtists = profile.highSkipArtists,
                    similarityGraph = similarityGraph,
                    softLikeSeeds = emptyList(),
                    allowSoftLikeSeed = false,
                    allowDuplicateArtists = false,
                ).filter { normalizeCanonicalTrackId(it.id) !in combinedAnchorIds }
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        return combinedAnchors + extra
    }

    private fun selectExploringModeSeeds(
        likes: List<LikedTrackEntry>,
        historyTracks: List<FullTrackInfo>,
        softLikeSeeds: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        avoidArtists: Set<String>,
        sessionMood: OurWaveSessionSnapshot,
        similarityGraph: ArtistSimilarityGraph,
        now: Long,
    ): List<FullTrackInfo> {
        val softProbe = sessionMood.softAttentionAnchors.take(1)
        val softIds = softProbe.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
        // Once the user starts skipping in EXPLORING, avoid occupying the first slot with soft-like probes.
        val allowSoftLike = sessionMood.cooledArtists.isEmpty() && sessionMood.rejectedSeedIds.isEmpty()
        val exploreSeeds = OurWaveRanker.selectDiverseSeeds(
            likes = likes,
            historyFallback = historyTracks,
            maxSeeds = (OurWaveRadioCollector.EXPLORE_RADIO_SEEDS_PER_BATCH - softProbe.size).coerceAtLeast(1),
            nowMs = now,
            avoidArtists = avoidArtists,
            cooledArtists = sessionMood.cooledArtists,
            preferredGenres = sessionMood.lockedGenres,
            avoidGenres = sessionMood.cooledGenres,
            avoidSeedIds = sessionMood.rejectedSeedIds + softIds,
            avoidClusters = sessionMood.triedExploreClusters,
            artistWeights = profile.artistWeights,
            highSkipArtists = profile.highSkipArtists,
            similarityGraph = similarityGraph,
            preferDistinctGenres = true,
            softLikeSeeds = softLikeSeeds,
            allowSoftLikeSeed = allowSoftLike,
        ).filter { normalizeCanonicalTrackId(it.id) !in softIds }
        return softProbe + exploreSeeds
    }

    private fun collectGenresForAnchors(
        baseGenres: Collection<String>,
        anchors: List<FullTrackInfo>,
        artistFilter: Set<String>,
        likes: List<LikedTrackEntry>,
    ): HashSet<String> = HashSet<String>(baseGenres).apply {
        for (anchor in anchors) {
            anchor.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
        }
        if (artistFilter.isNotEmpty()) {
            for (entry in likes) {
                val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                if (primary in artistFilter) {
                    entry.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }
    }

    private fun collectYearsForAnchors(
        baseYears: Collection<Int>,
        anchors: List<FullTrackInfo>,
        artistFilter: Set<String>,
        likes: List<LikedTrackEntry>,
    ): HashSet<Int> = HashSet<Int>(baseYears).apply {
        for (anchor in anchors) {
            anchor.albums.firstOrNull()?.year?.takeIf { it > 1900 }?.let(::add)
        }
        if (artistFilter.isNotEmpty()) {
            for (entry in likes) {
                val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                if (primary in artistFilter) {
                    entry.year?.takeIf { it > 1900 }?.let(::add)
                }
            }
        }
    }
}
