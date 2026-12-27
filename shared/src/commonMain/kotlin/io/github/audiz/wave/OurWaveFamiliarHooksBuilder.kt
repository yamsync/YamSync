package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.synchronized
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.ExploreHookQuotaSelector
import io.github.audiz.wave.microai.LocalTrackCatalog
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.microai.TasteModelStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.math.round

internal data class FamiliarHooksInjectionResult(
    val hookSourcesByTrackId: Map<String, String>,
    val shiftHookIds: Set<String>,
)

internal class OurWaveFamiliarHooksBuilder(
    private val tasteModelStore: TasteModelStore?,
    private val getLocalPlaylists: () -> List<LocalPlaylist>,
    private val isTrackDisliked: (FullTrackInfo) -> Boolean,
    private val shouldSkipTrack: (FullTrackInfo) -> Boolean,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
) {
    private val hookHistoryLock = Any()
    private val recentShownHookIds = LinkedHashSet<String>()

    suspend fun injectHooksAndFamiliar(
        mode: OurWaveMode,
        usingVectorCatalogPool: Boolean,
        calibrationAnchorCount: Int,
        radioCandidates: List<Pair<String, FullTrackInfo>>,
        likes: List<LikedTrackEntry>,
        softLikedEntries: List<TrackPlayStatEntry>,
        downloaded: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        fatiguedKeys: Set<String>,
        sessionMood: OurWaveSessionSnapshot,
        onlineSimilarityGraph: ArtistSimilarityGraph,
        vectorMap: ArtistVectorMap?,
        vectorLocalCatalog: LocalTrackCatalog?,
        vectorClustersSnapshot: TasteClusterSnapshot?,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        allowYandex: Boolean,
        youtubeAvailable: Boolean,
        batchSize: Int,
        now: Long,
        combinedPool: MutableMap<String, FullTrackInfo>,
        addCandidate: (FullTrackInfo) -> Unit,
    ): FamiliarHooksInjectionResult {
        if (mode != OurWaveMode.PERSONAL || radioCandidates.isEmpty()) {
            return FamiliarHooksInjectionResult(emptyMap(), emptySet())
        }

        val isVectorExploring = usingVectorCatalogPool && sessionMood.phase == WaveMoodPhase.EXPLORING
        val isVectorShifting = usingVectorCatalogPool &&
            sessionMood.phase == WaveMoodPhase.SHIFTING &&
            sessionMood.shiftRatio > 0f
        val familiarLimit = when {
            isVectorExploring -> 5
            calibrationAnchorCount > 0 -> 2
            else -> 3
        }
        val radioArtists = radioCandidates
            .mapNotNull { (_, track) -> track.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
            .filterTo(HashSet()) { it.isNotEmpty() }
        val eligibleLikes = likes.filter { entry ->
            val primaryArtist = normalizeTrackTastePart(entry.artist.substringBefore(","))
            if (primaryArtist in sessionMood.cooledArtists || entry.key in fatiguedKeys) return@filter false
            if ((isVectorExploring || isVectorShifting) && vectorMap != null && sessionMood.cooledFamilies.isNotEmpty()) {
                val slot = vectorMap.findSlotByName(primaryArtist)
                val fam = if (slot >= 0) vectorMap.familyId(slot) else 0
                if (fam > 0 && fam in sessionMood.cooledFamilies) return@filter false
            }
            true
        }

        if ((isVectorExploring || isVectorShifting) && vectorMap != null) {
            return injectVectorExploreOrShiftHooks(
                mode = mode,
                isVectorShifting = isVectorShifting,
                familiarLimit = familiarLimit,
                radioCandidates = radioCandidates,
                eligibleLikes = eligibleLikes,
                softLikedEntries = softLikedEntries,
                downloaded = downloaded,
                profile = profile,
                statsView = statsView,
                sessionMood = sessionMood,
                vectorMap = vectorMap,
                vectorLocalCatalog = vectorLocalCatalog,
                vectorClustersSnapshot = vectorClustersSnapshot,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                allowYandex = allowYandex,
                youtubeAvailable = youtubeAvailable,
                batchSize = batchSize,
                now = now,
                addCandidate = addCandidate,
            )
        }

        injectLockedOrFallbackFamiliar(
            usingVectorCatalogPool = usingVectorCatalogPool,
            familiarLimit = familiarLimit,
            radioArtists = radioArtists,
            likes = likes,
            eligibleLikes = eligibleLikes,
            statsView = statsView,
            sessionMood = sessionMood,
            onlineSimilarityGraph = onlineSimilarityGraph,
            vectorMap = vectorMap,
            excludedNormalized = excludedNormalized,
            allowYandex = allowYandex,
            youtubeAvailable = youtubeAvailable,
            now = now,
            combinedPool = combinedPool,
            addCandidate = addCandidate,
        )
        return FamiliarHooksInjectionResult(emptyMap(), emptySet())
    }

    private suspend fun injectVectorExploreOrShiftHooks(
        mode: OurWaveMode,
        isVectorShifting: Boolean,
        familiarLimit: Int,
        radioCandidates: List<Pair<String, FullTrackInfo>>,
        eligibleLikes: List<LikedTrackEntry>,
        softLikedEntries: List<TrackPlayStatEntry>,
        downloaded: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        sessionMood: OurWaveSessionSnapshot,
        vectorMap: ArtistVectorMap,
        vectorLocalCatalog: LocalTrackCatalog?,
        vectorClustersSnapshot: TasteClusterSnapshot?,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        allowYandex: Boolean,
        youtubeAvailable: Boolean,
        batchSize: Int,
        now: Long,
        addCandidate: (FullTrackInfo) -> Unit,
    ): FamiliarHooksInjectionResult {
        fun sanitize(raw: FullTrackInfo): FullTrackInfo? =
            OurWaveEngine.sanitizeTrackForAllowedSources(raw, allowYandex = allowYandex, allowYouTube = youtubeAvailable)

        val anchorArtistSet = sessionMood.positiveAnchors
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
            .filterTo(HashSet()) { it.isNotEmpty() }
        val chronicallySkippedArtists = HashSet<String>().apply {
            addAll(profile.highSkipArtists)
            val aggregatedTaste = tasteModelStore?.snapshotAggregated()?.artistTaste.orEmpty()
            for ((artistKey, stat) in aggregatedTaste) {
                if (stat.negW >= 2.0f && stat.negW > stat.posW * 2.0f) {
                    val norm = normalizeTrackTastePart(artistKey)
                    if (norm.isNotEmpty()) add(norm)
                }
            }
            removeAll(anchorArtistSet)
        }
        val hookCooledArtists = HashSet<String>(
            sessionMood.cooledArtists.size + anchorArtistSet.size + chronicallySkippedArtists.size
        ).apply {
            addAll(sessionMood.cooledArtists)
            addAll(chronicallySkippedArtists)
            if (isVectorShifting) addAll(anchorArtistSet)
        }
        val hookCooledFamilies = HashSet<Int>(sessionMood.cooledFamilies)
        if (isVectorShifting) {
            for (ancArt in anchorArtistSet) {
                val sl = vectorMap.findSlotByName(ancArt)
                if (sl >= 0) {
                    val fam = vectorMap.familyId(sl)
                    if (fam > 0) hookCooledFamilies.add(fam)
                }
            }
        }

        val likesTier = statsView.rediscoveryTracks(now, limit = 24).mapNotNull(::sanitize) +
            eligibleLikes.mapNotNull { entry ->
                sanitize(
                    entry.toPlaybackTrackInfo(
                        allowYandex = allowYandex,
                        allowYouTube = youtubeAvailable,
                        allowSoundCloud = false,
                        preferYandex = allowYandex,
                    )
                )
            }
        val softLikesTier = softLikedEntries
            .filter { it.key !in profile.likedKeys && it.trackId.isNotBlank() && !it.trackId.startsWith("liked:") }
            .mapNotNull { sanitize(it.toFullTrackInfo()) }
            .filter { track -> OurWaveRanker.trackTasteKeys(track).none { it in profile.likedKeys } }
        val playlistTier = collectUnlikedPlaylistTracks(downloaded, profile.likedKeys)
        val popularFlagshipTier = collectPopularFlagshipTracks(
            mode = mode,
            radioCandidates = radioCandidates,
            likedKeys = profile.likedKeys,
            vectorMap = vectorMap,
            vectorLocalCatalog = vectorLocalCatalog,
            vectorClustersSnapshot = vectorClustersSnapshot,
            hookCooledFamilies = hookCooledFamilies,
            allowYandex = allowYandex,
            youtubeAvailable = youtubeAvailable,
            sanitize = ::sanitize,
        )

        val hookLimit = if (isVectorShifting) {
            maxOf(2, round(batchSize * sessionMood.shiftRatio).toInt())
        } else {
            familiarLimit
        }
        val recentHookSnapshot = synchronized(hookHistoryLock) { recentShownHookIds.toSet() }
        val hookFamilyResolver: (FullTrackInfo) -> Int = { t ->
            val sl = vectorMap.resolveTrackSlots(t.artists, t.artists.firstOrNull()?.name.orEmpty())?.primarySlot ?: -1
            if (sl >= 0) vectorMap.familyId(sl) else 0
        }
        val hookBlockCheck: (FullTrackInfo) -> Boolean = { t ->
            isTrackDisliked(t) || shouldSkipTrack(t) || isRecentRepeat(t)
        }
        val freshHooks = ExploreHookQuotaSelector.selectHooks(
            likes = likesTier,
            softLikes = softLikesTier,
            playlistTracks = playlistTier,
            popularFlagshipTracks = popularFlagshipTier,
            limit = hookLimit,
            familyResolver = hookFamilyResolver,
            cooledArtists = hookCooledArtists,
            cooledFamilies = hookCooledFamilies,
            excludedNormalizedIds = excludedNormalized + recentHookSnapshot,
            excludedTasteKeys = excludedTasteKeys,
            allowYandex = allowYandex,
            allowYouTube = youtubeAvailable,
            isBlocked = hookBlockCheck,
        )
        val selectedHooks = if (freshHooks.size < hookLimit && recentHookSnapshot.isNotEmpty()) {
            val alreadyPickedIds = freshHooks.mapTo(HashSet()) { normalizeCanonicalTrackId(it.track.id) }
            val alreadyPickedArtists = freshHooks.mapNotNullTo(HashSet()) { it.artistKey.takeIf(String::isNotEmpty) }
            val topUp = ExploreHookQuotaSelector.selectHooks(
                likes = likesTier,
                softLikes = softLikesTier,
                playlistTracks = playlistTier,
                popularFlagshipTracks = popularFlagshipTier,
                limit = hookLimit - freshHooks.size,
                familyResolver = hookFamilyResolver,
                cooledArtists = hookCooledArtists + alreadyPickedArtists,
                cooledFamilies = hookCooledFamilies,
                excludedNormalizedIds = excludedNormalized + alreadyPickedIds,
                excludedTasteKeys = excludedTasteKeys,
                allowYandex = allowYandex,
                allowYouTube = youtubeAvailable,
                isBlocked = hookBlockCheck,
            )
            freshHooks + topUp
        } else {
            freshHooks
        }

        synchronized(hookHistoryLock) {
            for (hc in selectedHooks) {
                val normId = normalizeCanonicalTrackId(hc.track.id)
                if (normId.isNotEmpty()) {
                    recentShownHookIds.remove(normId)
                    recentShownHookIds.add(normId)
                }
            }
            while (recentShownHookIds.size > MAX_RECENT_SHOWN_HOOKS) {
                val first = recentShownHookIds.firstOrNull() ?: break
                recentShownHookIds.remove(first)
            }
        }

        val hookSourcesByTrackId = HashMap<String, String>(selectedHooks.size * 2)
        val shiftHookIds = LinkedHashSet<String>()
        for (hc in selectedHooks) {
            val normId = normalizeCanonicalTrackId(hc.track.id)
            hookSourcesByTrackId[normId] = hc.source.traceKey
            if (isVectorShifting) {
                shiftHookIds.add(normId)
            }
            addCandidate(hc.track)
        }
        return FamiliarHooksInjectionResult(
            hookSourcesByTrackId = hookSourcesByTrackId,
            shiftHookIds = shiftHookIds,
        )
    }

    private suspend fun collectUnlikedPlaylistTracks(
        downloaded: List<FullTrackInfo>,
        likedKeys: Set<String>,
    ): List<FullTrackInfo> {
        val playlistsSnapshot = withContext(DispatcherIO) {
            try {
                getLocalPlaylists()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
        }
        val downloadedByPath = HashMap<String, FullTrackInfo>(downloaded.size * 2)
        for (t in downloaded) {
            val normPath = t.id.removePrefix("local:").replace('\\', '/').trim().lowercase()
            if (normPath.isNotEmpty()) downloadedByPath[normPath] = t
        }
        val playlistTier = ArrayList<FullTrackInfo>()
        for (playlist in playlistsSnapshot) {
            if (playlist.sourceKey == "likes" || playlist.sourceKey == "history") continue
            for (path in playlist.trackPaths) {
                val track = downloadedByPath[path.removePrefix("local:").replace('\\', '/').trim().lowercase()]
                    ?: continue
                if (OurWaveRanker.trackTasteKeys(track).any { it in likedKeys }) continue
                playlistTier.add(track)
            }
        }
        return playlistTier
    }

    private fun collectPopularFlagshipTracks(
        mode: OurWaveMode,
        radioCandidates: List<Pair<String, FullTrackInfo>>,
        likedKeys: Set<String>,
        vectorMap: ArtistVectorMap,
        vectorLocalCatalog: LocalTrackCatalog?,
        vectorClustersSnapshot: TasteClusterSnapshot?,
        hookCooledFamilies: Set<Int>,
        allowYandex: Boolean,
        youtubeAvailable: Boolean,
        sanitize: (FullTrackInfo) -> FullTrackInfo?,
    ): List<FullTrackInfo> {
        val popularFlagshipTier = ArrayList<FullTrackInfo>()
        for ((_, cand) in radioCandidates) {
            val safeCand = sanitize(cand) ?: continue
            if (OurWaveRanker.trackTasteKeys(safeCand).any { it in likedKeys }) continue
            val slot = vectorMap.resolveTrackSlots(safeCand.artists, safeCand.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                ?: continue
            if (vectorMap.popularityBucket(slot) == 3 && vectorMap.aiLevel(slot) == 0) {
                popularFlagshipTier.add(safeCand)
            }
        }
        val clustersForHooks = vectorClustersSnapshot?.clusters.orEmpty()
        if (vectorLocalCatalog != null && clustersForHooks.isNotEmpty()) {
            for (cluster in clustersForHooks.shuffled()) {
                if (popularFlagshipTier.size >= 40) break
                val slot = cluster.medoidSlot
                if (vectorMap.aiLevel(slot) != 0 || vectorMap.popularityBucket(slot) < 2) continue
                if (cluster.familyId > 0 && cluster.familyId in hookCooledFamilies) continue
                val localTracks = vectorLocalCatalog.tracksForArtistSlot(
                    artistSlot = slot,
                    mode = mode,
                    preferYandex = allowYandex,
                    allowYandex = allowYandex,
                    allowYouTube = youtubeAvailable,
                    maxTracks = 3,
                )
                for (lt in localTracks) {
                    if (OurWaveRanker.trackTasteKeys(lt).none { it in likedKeys }) {
                        popularFlagshipTier.add(lt)
                    }
                }
            }
        }
        return popularFlagshipTier
    }

    private fun injectLockedOrFallbackFamiliar(
        usingVectorCatalogPool: Boolean,
        familiarLimit: Int,
        radioArtists: Set<String>,
        likes: List<LikedTrackEntry>,
        eligibleLikes: List<LikedTrackEntry>,
        statsView: TrackPlayStatsView,
        sessionMood: OurWaveSessionSnapshot,
        onlineSimilarityGraph: ArtistSimilarityGraph,
        vectorMap: ArtistVectorMap?,
        excludedNormalized: Set<String>,
        allowYandex: Boolean,
        youtubeAvailable: Boolean,
        now: Long,
        combinedPool: Map<String, FullTrackInfo>,
        addCandidate: (FullTrackInfo) -> Unit,
    ) {
        fun sanitize(raw: FullTrackInfo): FullTrackInfo? =
            OurWaveEngine.sanitizeTrackForAllowedSources(raw, allowYandex = allowYandex, allowYouTube = youtubeAvailable)

        val anchorArtistsForMix = sessionMood.positiveAnchors
            .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
            .filterTo(HashSet()) { it.isNotEmpty() }
        val effectiveLockedGenres = HashSet<String>(sessionMood.lockedGenres).apply {
            for (anchor in sessionMood.positiveAnchors) {
                anchor.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
            }
            if (anchorArtistsForMix.isNotEmpty()) {
                for (entry in likes) {
                    val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                    if (primary in anchorArtistsForMix) {
                        entry.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
        }
        val effectiveLockedYears = HashSet<Int>(sessionMood.lockedYears).apply {
            for (anchor in sessionMood.positiveAnchors) {
                anchor.albums.firstOrNull()?.year?.takeIf { it > 1900 }?.let(::add)
            }
            if (anchorArtistsForMix.isNotEmpty()) {
                for (entry in likes) {
                    val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                    if (primary in anchorArtistsForMix) {
                        entry.year?.takeIf { it > 1900 }?.let(::add)
                    }
                }
            }
        }

        val (vibeMatchedEntries, otherEntries) = if (
            usingVectorCatalogPool &&
            sessionMood.phase == WaveMoodPhase.LOCKED &&
            vectorMap != null &&
            sessionMood.positiveAnchors.isNotEmpty()
        ) {
            val domAnchorFams = HashSet<Int>()
            val activeAnchorSlots = LinkedHashSet<Int>()
            val (soloAnchors, collabAnchors) = sessionMood.positiveAnchors.partition { it.artists.size <= 1 }
            for (anc in soloAnchors + collabAnchors) {
                val slot = vectorMap.resolveAnchorSlotForSession(
                    artists = anc.artists,
                    fallbackArtistName = anc.artists.firstOrNull()?.name.orEmpty(),
                    referenceFamilies = domAnchorFams,
                )
                if (slot < 0) continue
                activeAnchorSlots.add(slot)
                val fam = vectorMap.familyId(slot)
                if (fam > 0) domAnchorFams.add(fam)
            }
            eligibleLikes.partition { entry ->
                val primaryArtist = normalizeTrackTastePart(entry.artist.substringBefore(","))
                if (primaryArtist.isNotEmpty() && primaryArtist in radioArtists) return@partition true
                val likeSlot = vectorMap.findSlotByName(primaryArtist)
                val vecMatch = likeSlot >= 0 && activeAnchorSlots.any { ancSlot ->
                    vectorMap.localSimilarityToAnchor(likeSlot, ancSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD
                }
                if (vecMatch) return@partition true
                val likeFam = if (likeSlot >= 0) vectorMap.familyId(likeSlot) else 0
                val famConflict = likeFam > 0 && domAnchorFams.isNotEmpty() && likeFam !in domAnchorFams
                !famConflict &&
                    !onlineSimilarityGraph.isEmpty() &&
                    anchorArtistsForMix.any { a ->
                        a != primaryArtist && onlineSimilarityGraph.directSimilarity(a, primaryArtist) >= 0.35f
                    }
            }
        } else {
            eligibleLikes.partition { entry ->
                OurWaveRanker.isVibeMatchedLike(
                    entry = entry,
                    radioArtists = radioArtists,
                    anchorArtists = anchorArtistsForMix,
                    lockedGenres = effectiveLockedGenres,
                    lockedYears = effectiveLockedYears,
                    similarityGraph = onlineSimilarityGraph,
                )
            }
        }

        val rediscovery = statsView.rediscoveryTracks(now, limit = 16)
            .mapNotNull(::sanitize)
            .filter { track ->
                val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                if (primaryArtist.isEmpty() || primaryArtist in sessionMood.cooledArtists) return@filter false
                primaryArtist in radioArtists || sessionMood.positiveAnchors.any { anchor ->
                    val anchorArtist = normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                    anchorArtist.isNotEmpty() && onlineSimilarityGraph.similarity(anchorArtist, primaryArtist) >= 0.35f
                }
            }
        fun toAllowedFamiliar(entry: LikedTrackEntry): FullTrackInfo? =
            sanitize(
                entry.toPlaybackTrackInfo(
                    allowYandex = allowYandex,
                    allowYouTube = youtubeAvailable,
                    allowSoundCloud = false,
                    preferYandex = allowYandex,
                )
            )
        val prioritizedFamiliar = if (sessionMood.phase == WaveMoodPhase.LOCKED) {
            rediscovery.shuffled() + vibeMatchedEntries.shuffled().mapNotNull(::toAllowedFamiliar)
        } else {
            rediscovery.shuffled() +
                vibeMatchedEntries.shuffled().mapNotNull(::toAllowedFamiliar) +
                otherEntries.shuffled().mapNotNull(::toAllowedFamiliar)
        }
        val poolArtistCounts = HashMap<String, Int>(combinedPool.size)
        for (existing in combinedPool.values) {
            val art = normalizeTrackTastePart(existing.artists.firstOrNull()?.name.orEmpty())
            if (art.isNotEmpty()) {
                poolArtistCounts[art] = (poolArtistCounts[art] ?: 0) + 1
            }
        }
        var addedFamiliar = 0
        for (fam in prioritizedFamiliar) {
            if (addedFamiliar >= familiarLimit) break
            if (fam.id.startsWith("liked:")) continue
            val famArtist = normalizeTrackTastePart(fam.artists.firstOrNull()?.name.orEmpty())
            if (famArtist.isNotEmpty() && (poolArtistCounts[famArtist] ?: 0) >= 2) continue
            if (normalizeCanonicalTrackId(fam.id) !in excludedNormalized &&
                !isTrackDisliked(fam) && !shouldSkipTrack(fam) && !isRecentRepeat(fam)
            ) {
                val prevSize = combinedPool.size
                addCandidate(fam)
                if (combinedPool.size > prevSize) {
                    if (famArtist.isNotEmpty()) {
                        poolArtistCounts[famArtist] = (poolArtistCounts[famArtist] ?: 0) + 1
                    }
                    addedFamiliar++
                }
            }
        }
    }

    companion object {
        private const val MAX_RECENT_SHOWN_HOOKS = 24
    }
}
