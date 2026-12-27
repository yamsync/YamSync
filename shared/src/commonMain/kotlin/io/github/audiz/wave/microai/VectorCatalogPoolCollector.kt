package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.ArtistSimilarityGraph
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import io.github.audiz.wave.WaveMoodPhase
import io.github.audiz.wave.normalizeGraphArtist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.tanh
import kotlin.random.Random

internal interface ArtistCatalogGateway {
    suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String>
    suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo>
    suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo>
}

internal class RepositoryArtistCatalogGateway(
    private val repository: MusicRepository,
) : ArtistCatalogGateway {
    override suspend fun fetchYandexArtistTrackIds(ymArtistId: Long): List<String> =
        repository.getTrackIds(ymArtistId.toString()).result

    override suspend fun fetchYandexTracksDetails(trackIds: List<String>): List<FullTrackInfo> =
        repository.getTracksDetails(trackIds).result

    override suspend fun searchYouTubeArtistTracks(artistName: String, limit: Int): List<FullTrackInfo> =
        repository.searchYouTubeTracks(artistName, limit = limit).map { it.toFullTrackInfo() }
}

internal data class CatalogTargetArtist(
    val slot: Int,
    val displayName: String,
    val matchKey: String,
    val ymArtistId: Long,
    val originSeed: String,
    val similarity: Float,
    val isDirectAnchor: Boolean = false,
)

internal data class SelectedArtistsPlan(
    val targets: List<CatalogTargetArtist>,
    val anchorOriginSeedKeys: Set<String>,
    val exploredClusterKeys: List<String>,
    val thompsonPropensity: Float = 1.0f,
)

internal data class VectorCatalogCollectionResult(
    val candidates: List<Pair<String, FullTrackInfo>>,
    val anchorOriginSeedKeys: Set<String>,
    val selectedArtists: List<CatalogTargetArtist>,
    val yandexTrackCount: Int,
    val youtubeTrackCount: Int,
    val cacheHitArtists: Int,
    val networkFetchedArtists: Int,
    val exploredClusterKeys: List<String> = emptyList(),
    val failureReason: String? = null,
)

internal data class ArtistTrackSelectionContext(
    val anchorGenres: Set<String> = emptySet(),
    val cooledGenres: Set<String> = emptySet(),
    val anchorYears: List<Int> = emptyList(),
    val preferFamiliarTracks: Boolean = true,
)

internal class VectorCatalogPoolCollector(
    private val gateway: ArtistCatalogGateway,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val interYtRequestDelayMs: Long = INTER_YT_REQUEST_DELAY_MS,
) {
    private data class CachedArtistTracks(
        val tracks: List<FullTrackInfo>,
        val cachedAtMs: Long,
    )

    private val cacheLock = Any()
    private val yandexCache = LinkedHashMap<Long, CachedArtistTracks>()
    private val yandexUnavailableUntil = HashMap<Long, Long>()
    private val youtubeCache = LinkedHashMap<String, CachedArtistTracks>()
    private var ytRateLimitedUntilMs: Long = 0L

    fun clearFailureCaches() = synchronized(cacheLock) {
        ytRateLimitedUntilMs = 0L
        yandexUnavailableUntil.clear()
        youtubeCache.entries.removeAll { it.value.tracks.isEmpty() }
        yandexCache.entries.removeAll { it.value.tracks.isEmpty() }
    }

    suspend fun collect(
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        repulsionRing: SessionRepulsionRing,
        sessionMood: OurWaveSessionSnapshot,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        seedTracks: List<FullTrackInfo>,
        recentArtistNames: List<String>,
        hiddenArtists: Set<String>,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        isTrackDisliked: (FullTrackInfo) -> Boolean,
        shouldSkipTrack: (FullTrackInfo) -> Boolean,
        isRecentRepeat: (FullTrackInfo) -> Boolean,
        hasYandexAccessToken: Boolean,
        isYouTubeAvailable: suspend () -> Boolean,
        aiFilterMode: AiFilterMode,
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        localCatalog: LocalTrackCatalog? = null,
        deadTrackIds: DeadTrackIdsStore? = null,
        trackStats: TrackPlayStatsView? = null,
        tasteVector: FloatArray = FloatArray(0),
        tasteVectorEpoch: Int = 0,
        random: Random = Random.Default,
    ): VectorCatalogCollectionResult {
        val allowYouTube = isYouTubeAvailable()
        val plan = selectTargetArtists(
            map = map,
            clusters = clusters,
            repulsionRing = repulsionRing,
            sessionMood = sessionMood,
            profile = profile,
            mode = mode,
            anchorTrack = anchorTrack,
            seedTracks = seedTracks,
            recentArtistNames = recentArtistNames,
            hiddenArtists = hiddenArtists,
            aiFilterMode = aiFilterMode,
            similarityGraph = similarityGraph,
            preferYandexIds = hasYandexAccessToken,
            requireYandexId = hasYandexAccessToken && !allowYouTube,
            tasteVector = tasteVector,
            tasteVectorEpoch = tasteVectorEpoch,
            random = random,
        )
        if (plan.targets.isEmpty()) {
            return VectorCatalogCollectionResult(
                candidates = emptyList(),
                anchorOriginSeedKeys = plan.anchorOriginSeedKeys,
                selectedArtists = emptyList(),
                yandexTrackCount = 0,
                youtubeTrackCount = 0,
                cacheHitArtists = 0,
                networkFetchedArtists = 0,
                failureReason = "Локальный индекс не нашёл подходящих артистов для текущей сессии",
            )
        }

        val now = nowMs()
        val fetched = fetchTracksForTargets(
            map = map,
            targets = plan.targets,
            mode = mode,
            hasYandexAccessToken = hasYandexAccessToken,
            allowYouTube = allowYouTube,
            localCatalog = localCatalog,
            now = now,
        )
        val tracksBySlot = fetched.tracksBySlot
        val cacheHits = fetched.cacheHits
        val networkFetches = fetched.networkFetches
        val lastError = fetched.lastError

        val selectionContext = buildTrackSelectionContext(
            sessionMood = sessionMood,
            mode = mode,
            anchorTrack = anchorTrack,
            map = map,
        )
        val candidates = ArrayList<Pair<String, FullTrackInfo>>(plan.targets.size * DEFAULT_PER_ARTIST_LIMIT + 4)
        val seenIds = HashSet<String>(excludedNormalizedIds.size + 48)
        val seenTaste = HashSet<String>(excludedTasteKeys.size + 48)
        val seenArtistBaseSongs = HashSet<String>(plan.targets.size * DEFAULT_PER_ARTIST_LIMIT + 16)
        var ymTracks = 0
        var ytTracks = 0

        for (target in plan.targets) {
            val perArtistLimit = if (
                target.isDirectAnchor &&
                sessionMood.phase != WaveMoodPhase.EXPLORING &&
                mode == OurWaveMode.PERSONAL
            ) {
                LOCKED_ANCHOR_TRACK_LIMIT
            } else {
                DEFAULT_PER_ARTIST_LIMIT
            }
            val rawList = tracksBySlot[target.slot].orEmpty()
            if (rawList.isEmpty()) continue
            val usable = rawList.filter { track ->
                val normId = normalizeCanonicalTrackId(track.id)
                if (normId.isBlank() || normId in excludedNormalizedIds || normId in seenIds) return@filter false
                if (deadTrackIds?.isDead(track.id) == true) return@filter false
                val keys = OurWaveRanker.trackTasteKeys(track)
                if (keys.any { it in excludedTasteKeys || it in seenTaste }) return@filter false
                val artistSongKey = artistBaseSongKey(track)
                if (artistSongKey.isNotEmpty() && artistSongKey in seenArtistBaseSongs) return@filter false
                if (isTrackDisliked(track) || shouldSkipTrack(track) || isRecentRepeat(track)) return@filter false
                val isLikedTrack = keys.any { it in profile.likedKeys }
                if (mode == OurWaveMode.DISCOVER && isLikedTrack) return@filter false
                if (!isLikedTrack &&
                    (OurWaveRanker.isShortNonMusicClip(track) ||
                        OurWaveRanker.isLowQualityUpload(track) ||
                        OurWaveRanker.isLivePerformanceTrack(track) ||
                        MicroAiTextClassifier.isWinterHolidayTrack(track))
                ) {
                    return@filter false
                }
                if (!isLikedTrack && hasMismatchedCollaboration(track, target.slot, map)) return@filter false
                true
            }
            if (usable.isEmpty()) continue

            val picked = selectTracksForArtist(
                usable = usable,
                perArtistLimit = perArtistLimit,
                context = selectionContext,
                profile = profile,
                trackStats = trackStats,
                nowMs = now,
                random = random,
            )

            for (track in picked) {
                val normId = normalizeCanonicalTrackId(track.id)
                val primaryKey = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
                val artistSongKey = artistBaseSongKey(track)
                if (seenIds.add(normId) && seenTaste.add(primaryKey)) {
                    if (artistSongKey.isNotEmpty()) seenArtistBaseSongs.add(artistSongKey)
                    candidates.add(target.originSeed to track)
                    if (track.id.startsWith("yt:")) ytTracks++ else ymTracks++
                }
            }
        }

        AppLogger.i(
            TAG,
            "Каталог рекомендаций (${mode.name}/${sessionMood.phase.name}): " +
                "артистов=${plan.targets.size} (cache=$cacheHits, net=$networkFetches), " +
                "кандидатов=${candidates.size} (YM=$ymTracks, YT=$ytTracks)",
        )
        return VectorCatalogCollectionResult(
            candidates = candidates,
            anchorOriginSeedKeys = plan.anchorOriginSeedKeys,
            selectedArtists = plan.targets,
            yandexTrackCount = ymTracks,
            youtubeTrackCount = ytTracks,
            cacheHitArtists = cacheHits,
            networkFetchedArtists = networkFetches,
            exploredClusterKeys = plan.exploredClusterKeys,
            failureReason = if (candidates.isEmpty()) lastError else null,
        )
    }

    internal suspend fun collectPlusOneForLibrary(
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        repulsionRing: SessionRepulsionRing,
        sessionMood: OurWaveSessionSnapshot,
        profile: OurWaveTasteProfile,
        referenceTracks: List<FullTrackInfo>,
        libraryTrackIds: Set<String>,
        libraryTasteKeys: Set<String>,
        recentArtistNames: List<String>,
        hiddenArtists: Set<String>,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        isTrackDisliked: (FullTrackInfo) -> Boolean,
        shouldSkipTrack: (FullTrackInfo) -> Boolean,
        isRecentRepeat: (FullTrackInfo) -> Boolean,
        hasYandexAccessToken: Boolean,
        isYouTubeAvailable: suspend () -> Boolean,
        aiFilterMode: AiFilterMode,
        similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
        localCatalog: LocalTrackCatalog? = null,
        deadTrackIds: DeadTrackIdsStore? = null,
        trackStats: TrackPlayStatsView? = null,
        maxArtists: Int = 10,
        random: Random = Random.Default,
    ): VectorCatalogCollectionResult {
        val allowYouTube = isYouTubeAvailable()
        if (!hasYandexAccessToken && !allowYouTube) {
            return VectorCatalogCollectionResult(
                candidates = emptyList(),
                anchorOriginSeedKeys = emptySet(),
                selectedArtists = emptyList(),
                yandexTrackCount = 0,
                youtubeTrackCount = 0,
                cacheHitArtists = 0,
                networkFetchedArtists = 0,
            )
        }
        val plan = selectPlusOneTargetArtists(
            map = map,
            clusters = clusters,
            repulsionRing = repulsionRing,
            sessionMood = sessionMood,
            profile = profile,
            referenceTracks = referenceTracks,
            recentArtistNames = recentArtistNames,
            hiddenArtists = hiddenArtists,
            aiFilterMode = aiFilterMode,
            similarityGraph = similarityGraph,
            requireYandexId = hasYandexAccessToken && !allowYouTube,
            maxArtists = maxArtists,
        )
        if (plan.targets.isEmpty()) {
            return VectorCatalogCollectionResult(
                candidates = emptyList(),
                anchorOriginSeedKeys = plan.anchorOriginSeedKeys,
                selectedArtists = emptyList(),
                yandexTrackCount = 0,
                youtubeTrackCount = 0,
                cacheHitArtists = 0,
                networkFetchedArtists = 0,
            )
        }

        val now = nowMs()
        val fetched = fetchTracksForTargets(
            map = map,
            targets = plan.targets,
            // Pass DISCOVER to localCatalog so it skips disk/likes already present in the user's library.
            mode = OurWaveMode.DISCOVER,
            hasYandexAccessToken = hasYandexAccessToken,
            allowYouTube = allowYouTube,
            localCatalog = localCatalog,
            now = now,
        )

        val selectionContext = buildTrackSelectionContext(
            sessionMood = sessionMood,
            mode = OurWaveMode.DISCOVER,
            anchorTrack = referenceTracks.firstOrNull(),
            map = map,
        )
        val candidates = ArrayList<Pair<String, FullTrackInfo>>(plan.targets.size * DEFAULT_PER_ARTIST_LIMIT + 4)
        val seenIds = HashSet<String>(excludedNormalizedIds.size + 48)
        val seenTaste = HashSet<String>(excludedTasteKeys.size + 48)
        val seenArtistBaseSongs = HashSet<String>(plan.targets.size * DEFAULT_PER_ARTIST_LIMIT + 16)
        var ymTracks = 0
        var ytTracks = 0

        for (target in plan.targets) {
            val rawList = fetched.tracksBySlot[target.slot].orEmpty()
            if (rawList.isEmpty()) continue
            val usable = rawList.filter { track ->
                val normId = normalizeCanonicalTrackId(track.id)
                if (normId.isBlank() || normId in excludedNormalizedIds || normId in seenIds || normId in libraryTrackIds) {
                    return@filter false
                }
                val realNorm = track.realId?.let(::normalizeCanonicalTrackId).orEmpty()
                if (realNorm.isNotEmpty() && realNorm in libraryTrackIds) return@filter false
                if (deadTrackIds?.isDead(track.id) == true) return@filter false
                val keys = OurWaveRanker.trackTasteKeys(track)
                if (keys.any { it in excludedTasteKeys || it in seenTaste || it in libraryTasteKeys }) return@filter false
                val artistSongKey = artistBaseSongKey(track)
                if (artistSongKey.isNotEmpty() && artistSongKey in seenArtistBaseSongs) return@filter false
                if (isTrackDisliked(track) || shouldSkipTrack(track) || isRecentRepeat(track)) return@filter false
                if (OurWaveRanker.isShortNonMusicClip(track) ||
                    OurWaveRanker.isLowQualityUpload(track) ||
                    OurWaveRanker.isLivePerformanceTrack(track) ||
                    MicroAiTextClassifier.isWinterHolidayTrack(track)
                ) {
                    return@filter false
                }
                if (hasMismatchedCollaboration(track, target.slot, map)) return@filter false
                true
            }
            if (usable.isEmpty()) continue

            val picked = selectTracksForArtist(
                usable = usable,
                perArtistLimit = DEFAULT_PER_ARTIST_LIMIT,
                context = selectionContext,
                profile = profile,
                trackStats = trackStats,
                nowMs = now,
                random = random,
            )

            for (track in picked) {
                val normId = normalizeCanonicalTrackId(track.id)
                val primaryKey = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
                val artistSongKey = artistBaseSongKey(track)
                if (seenIds.add(normId) && seenTaste.add(primaryKey)) {
                    if (artistSongKey.isNotEmpty()) seenArtistBaseSongs.add(artistSongKey)
                    candidates.add(target.originSeed to track)
                    if (track.id.startsWith("yt:")) ytTracks++ else ymTracks++
                }
            }
        }

        return VectorCatalogCollectionResult(
            candidates = candidates,
            anchorOriginSeedKeys = plan.anchorOriginSeedKeys,
            selectedArtists = plan.targets,
            yandexTrackCount = ymTracks,
            youtubeTrackCount = ytTracks,
            cacheHitArtists = fetched.cacheHits,
            networkFetchedArtists = fetched.networkFetches,
            failureReason = if (candidates.isEmpty()) fetched.lastError else null,
        )
    }

    private fun selectPlusOneTargetArtists(
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        repulsionRing: SessionRepulsionRing,
        sessionMood: OurWaveSessionSnapshot,
        profile: OurWaveTasteProfile,
        referenceTracks: List<FullTrackInfo>,
        recentArtistNames: List<String>,
        hiddenArtists: Set<String>,
        aiFilterMode: AiFilterMode,
        similarityGraph: ArtistSimilarityGraph,
        requireYandexId: Boolean,
        maxArtists: Int,
    ): SelectedArtistsPlan {
        val excludeConfirmedAi = aiFilterMode == AiFilterMode.SKIP_IN_WAVE
        val hiddenKeys = hiddenArtists.mapTo(HashSet()) { ArtistNameNormalizer.normalizeArtistMatchKey(it) }
        val cooledTaste = sessionMood.cooledArtists
        val recentCooldownTaste = recentArtistNames
            .takeLast(6)
            .map(::normalizeTrackTastePart)
            .filterTo(HashSet()) { it.isNotEmpty() }
        val dislikedSlotSet = clusters.dislikedSlots.toHashSet()

        val anchorSlots = LinkedHashSet<Int>(6)
        val anchorFamilies = HashSet<Int>(6)
        val orderedRefs = if (sessionMood.phase != WaveMoodPhase.EXPLORING && sessionMood.positiveAnchors.isNotEmpty()) {
            sessionMood.positiveAnchors.take(3) + referenceTracks
        } else {
            referenceTracks
        }
        for (track in orderedRefs) {
            if (anchorSlots.size >= 6) break
            val rawName = track.artists.firstOrNull()?.name.orEmpty()
            val slot = map.resolveAnchorSlotForSession(track.artists, rawName, anchorFamilies)
            if (slot < 0) continue
            if (anchorSlots.add(slot)) {
                val fam = map.familyId(slot)
                if (fam > 0) anchorFamilies.add(fam)
            }
        }
        if (anchorSlots.isEmpty()) {
            return SelectedArtistsPlan(emptyList(), emptySet(), emptyList())
        }

        fun isBlocked(slot: Int, isSameLibraryArtist: Boolean): Boolean {
            if (slot < 0 || slot >= map.artistCount) return true
            if (excludeConfirmedAi && map.aiLevel(slot) >= 2) return true
            if (requireYandexId && map.ymArtistId(slot) <= 0L) return true
            val display = map.displayName(slot)
            if (display.isBlank()) return true
            if (!isSameLibraryArtist && OurWaveRanker.isLowQualityArtistName(display)) return true
            val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(display)
            val tasteKey = normalizeTrackTastePart(display)
            if (matchKey in hiddenKeys || tasteKey in cooledTaste || tasteKey in profile.highSkipArtists) return true
            if (!isSameLibraryArtist && tasteKey in recentCooldownTaste) return true
            if (slot in dislikedSlotSet) return true
            val rep = repulsionRing.evaluate(
                map = map,
                candSlots = TrackSlotMatch(slot),
                candArtistKey = matchKey,
                protectedSlots = if (isSameLibraryArtist) setOf(slot) else emptySet(),
                protectedArtistKeys = if (isSameLibraryArtist) setOf(matchKey) else emptySet(),
            )
            if (rep.twinHit > 0f) return true
            if (!isSameLibraryArtist) {
                for (dSlot in clusters.dislikedSlots) {
                    if (map.localSimilarityToAnchor(slot, dSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) return true
                }
            }
            return false
        }

        fun makeTarget(slot: Int, originSeed: String, similarity: Float, isDirectAnchor: Boolean): CatalogTargetArtist {
            val display = map.displayName(slot)
            return CatalogTargetArtist(
                slot = slot,
                displayName = display,
                matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(display),
                ymArtistId = map.ymArtistId(slot),
                originSeed = originSeed,
                similarity = similarity,
                isDirectAnchor = isDirectAnchor,
            )
        }

        val anchorOriginKeys = LinkedHashSet<String>(anchorSlots.size)
        val level1Targets = ArrayList<CatalogTargetArtist>(4)
        val selectedAliases = ArrayList<Pair<Int, String>>(maxArtists)
        val usedSlots = HashSet<Int>(maxArtists * 2)

        data class NeighborAgg(
            val slot: Int,
            var bestSim: Float,
            var bestGraphWeight: Float,
            var bestOrigin: String,
        )
        val neighborsBySlot = LinkedHashMap<Int, NeighborAgg>()

        for (aSlot in anchorSlots) {
            val origin = "anchor:$aSlot"
            anchorOriginKeys.add(origin)
            val anchorFam = map.familyId(aSlot)
            val anchorFamSet = if (anchorFam > 0) setOf(anchorFam) else emptySet()

            // Level 1: other unsaved tracks by active artists from the user's library.
            if (level1Targets.size < 4 && !isBlocked(aSlot, isSameLibraryArtist = true) && usedSlots.add(aSlot)) {
                val target = makeTarget(aSlot, origin, DIRECT_ANCHOR_SCORE, isDirectAnchor = true)
                level1Targets.add(target)
                selectedAliases.add(aSlot to target.matchKey)
            }

            // Level 2: closest 1-hop neighbor artists within the same subgenre radius.
            val topNeighbors = map.topKLocalNeighborsOfSlot(aSlot, k = 16, excludeConfirmedAi = excludeConfirmedAi)
            for (nbr in topNeighbors) {
                if (nbr.slot in anchorSlots) continue
                if (nbr.score < ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) continue
                if (nbr.score < ArtistVectorMap.LOCAL_TWIN_THRESHOLD &&
                    hasHardFamilyConflict(map.familyId(nbr.slot), anchorFamSet)
                ) {
                    continue
                }
                if (isBlocked(nbr.slot, isSameLibraryArtist = false)) continue
                val prev = neighborsBySlot[nbr.slot]
                if (prev == null || nbr.score > prev.bestSim) {
                    neighborsBySlot[nbr.slot] = NeighborAgg(
                        slot = nbr.slot,
                        bestSim = nbr.score,
                        bestGraphWeight = prev?.bestGraphWeight ?: 0f,
                        bestOrigin = origin,
                    )
                }
            }

            if (!similarityGraph.isEmpty()) {
                val anchorName = map.displayName(aSlot)
                val graphNeighbors = similarityGraph.topSimilarArtists(
                    artist = anchorName,
                    limit = 6,
                    minWeight = 0.45f,
                )
                for (gName in graphNeighbors) {
                    val gSlot = map.findSlotByName(gName)
                    if (gSlot < 0 || gSlot in anchorSlots || isBlocked(gSlot, isSameLibraryArtist = false)) continue
                    val gWeight = similarityGraph.directSimilarity(anchorName, gName)
                    val localSim = map.localSimilarityToAnchor(gSlot, aSlot)
                    val gFam = map.familyId(gSlot)
                    if (hasHardFamilyConflict(gFam, anchorFamSet)) continue
                    val sameFam = anchorFam > 0 && gFam == anchorFam
                    if (localSim < ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD &&
                        !(sameFam && localSim >= MIN_SAME_FAMILY_GRAPH_LOCAL_SIM)
                    ) {
                        continue
                    }
                    val prev = neighborsBySlot[gSlot]
                    if (prev == null) {
                        neighborsBySlot[gSlot] = NeighborAgg(
                            slot = gSlot,
                            bestSim = localSim,
                            bestGraphWeight = gWeight,
                            bestOrigin = origin,
                        )
                    } else if (gWeight > prev.bestGraphWeight) {
                        prev.bestGraphWeight = gWeight
                    }
                }
            }
        }

        val sortedNeighbors = neighborsBySlot.values.sortedByDescending {
            it.bestSim + it.bestGraphWeight * GRAPH_NEIGHBOR_BONUS_SCALE
        }
        val combined = ArrayList<CatalogTargetArtist>(maxArtists)
        combined.addAll(level1Targets)
        for (cand in sortedNeighbors) {
            if (combined.size >= maxArtists) break
            if (cand.slot in usedSlots) continue
            val canonName = ArtistNameNormalizer.normalizeArtistMatchKey(map.displayName(cand.slot))
            if (isAliasOfSelected(cand.slot, canonName, selectedAliases, map)) continue
            usedSlots.add(cand.slot)
            selectedAliases.add(cand.slot to canonName)
            combined.add(makeTarget(cand.slot, cand.bestOrigin, cand.bestSim, isDirectAnchor = false))
        }
        return SelectedArtistsPlan(combined, anchorOriginKeys, emptyList())
    }

    private data class FetchedTargetTracks(
        val tracksBySlot: LinkedHashMap<Int, List<FullTrackInfo>>,
        val cacheHits: Int,
        val networkFetches: Int,
        val lastError: String?,
    )

    private suspend fun fetchTracksForTargets(
        map: ArtistVectorMap,
        targets: List<CatalogTargetArtist>,
        mode: OurWaveMode,
        hasYandexAccessToken: Boolean,
        allowYouTube: Boolean,
        localCatalog: LocalTrackCatalog?,
        now: Long,
    ): FetchedTargetTracks {
        val tracksBySlot = LinkedHashMap<Int, List<FullTrackInfo>>(targets.size)
        var cacheHits = 0
        var networkFetches = 0
        var lastError: String? = null

        val needYandexFetch = ArrayList<CatalogTargetArtist>()
        val needYouTubeCheck = ArrayList<CatalogTargetArtist>()

        if (hasYandexAccessToken) {
            for (target in targets) {
                if (target.ymArtistId > 0L) {
                    val cached = getCachedYandex(target.ymArtistId, now)
                    if (cached != null) {
                        tracksBySlot[target.slot] = cached
                        cacheHits++
                    } else if (!isYandexTemporarilyUnavailable(target.ymArtistId, now)) {
                        needYandexFetch.add(target)
                    } else {
                        needYouTubeCheck.add(target)
                    }
                } else {
                    needYouTubeCheck.add(target)
                }
            }
        } else {
            needYouTubeCheck.addAll(targets)
        }

        if (needYandexFetch.isNotEmpty()) {
            val semaphore = Semaphore(YANDEX_FETCH_CONCURRENCY)
            val idLists = coroutineScope {
                needYandexFetch.map { target ->
                    async(DispatcherIO) {
                        semaphore.withPermit {
                            try {
                                target to gateway.fetchYandexArtistTrackIds(target.ymArtistId)
                                    .take(YANDEX_IDS_PER_ARTIST)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                AppLogger.w(TAG, "YM track-ids ошибка для ${target.displayName} (${target.ymArtistId}): ${e.message}")
                                lastError = e.message
                                target to emptyList()
                            }
                        }
                    }
                }.awaitAll()
            }
            networkFetches += needYandexFetch.size

            val allTrackIds = LinkedHashSet<String>()
            val ownerByNumericId = HashMap<String, MutableList<CatalogTargetArtist>>()
            for ((target, ids) in idLists) {
                if (ids.isEmpty()) {
                    markYandexUnavailable(target.ymArtistId, now)
                    needYouTubeCheck.add(target)
                    continue
                }
                for (rawId in ids) {
                    val clean = rawId.trim()
                    if (clean.isEmpty()) continue
                    allTrackIds.add(clean)
                    val numeric = clean.substringBefore(':')
                    ownerByNumericId.getOrPut(numeric) { ArrayList(1) }.add(target)
                }
            }

            if (allTrackIds.isNotEmpty()) {
                val grouped = HashMap<Long, MutableList<FullTrackInfo>>()
                val chunks = allTrackIds.toList().chunked(YANDEX_DETAILS_BATCH_SIZE)
                for (chunk in chunks) {
                    val details = try {
                        withContext(DispatcherIO) { gateway.fetchYandexTracksDetails(chunk) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.w(TAG, "YM tracks details ошибка (${chunk.size} шт): ${e.message}")
                        lastError = e.message
                        emptyList()
                    }
                    for (track in details) {
                        if (!track.available) continue
                        if (OurWaveRanker.isShortNonMusicClip(track) ||
                            OurWaveRanker.isLowQualityUpload(track) ||
                            OurWaveRanker.isLivePerformanceTrack(track) ||
                            MicroAiTextClassifier.isWinterHolidayTrack(track)
                        ) continue
                        val numeric = track.id.substringBefore(':')
                        val owners = ownerByNumericId[numeric] ?: continue
                        for (owner in owners) {
                            if (hasMismatchedCollaboration(track, owner.slot, map)) continue
                            grouped.getOrPut(owner.ymArtistId) { ArrayList() }.add(track)
                        }
                    }
                }
                for ((target, ids) in idLists) {
                    if (ids.isEmpty()) continue
                    val tracks = grouped[target.ymArtistId].orEmpty()
                        .distinctBy { normalizeCanonicalTrackId(it.id) }
                        .take(TOP_TRACKS_CACHE_PER_ARTIST)
                    if (tracks.size >= MIN_USABLE_TRACKS_PER_ARTIST) {
                        putCachedYandex(target.ymArtistId, tracks, now)
                        tracksBySlot[target.slot] = tracks
                    } else {
                        if (tracks.isNotEmpty()) {
                            tracksBySlot[target.slot] = tracks
                        }
                        markYandexUnavailable(target.ymArtistId, now)
                        needYouTubeCheck.add(target)
                    }
                }
            }
        }

        val missingAfterYm = needYouTubeCheck.filter { target ->
            (tracksBySlot[target.slot]?.size ?: 0) < MIN_USABLE_TRACKS_PER_ARTIST
        }
        if (missingAfterYm.isNotEmpty() && localCatalog != null) {
            for (target in missingAfterYm) {
                val localTracks = localCatalog.tracksForArtistSlot(
                    artistSlot = target.slot,
                    mode = mode,
                    preferYandex = hasYandexAccessToken,
                    allowYandex = hasYandexAccessToken,
                    allowYouTube = allowYouTube,
                    maxTracks = TOP_TRACKS_CACHE_PER_ARTIST,
                )
                if (localTracks.isNotEmpty()) {
                    val existing = tracksBySlot[target.slot].orEmpty()
                    tracksBySlot[target.slot] = (existing + localTracks)
                        .distinctBy { normalizeCanonicalTrackId(it.id) }
                        .take(TOP_TRACKS_CACHE_PER_ARTIST)
                    cacheHits++
                }
            }
        }
        val missingForYt = needYouTubeCheck.filter { target ->
            (tracksBySlot[target.slot]?.size ?: 0) < MIN_USABLE_TRACKS_PER_ARTIST
        }
        if (allowYouTube && missingForYt.isNotEmpty()) {
            val ytFetchQueue = ArrayList<CatalogTargetArtist>()
            for (target in missingForYt) {
                val cached = getCachedYouTube(target.matchKey, now)
                if (cached != null) {
                    if (cached.isNotEmpty()) {
                        val existing = tracksBySlot[target.slot].orEmpty()
                        tracksBySlot[target.slot] = (existing + cached)
                            .distinctBy { normalizeCanonicalTrackId(it.id) }
                            .take(TOP_TRACKS_CACHE_PER_ARTIST)
                    }
                    cacheHits++
                } else {
                    ytFetchQueue.add(target)
                }
            }
            if (ytFetchQueue.isNotEmpty() && !isYtRateLimited(now)) {
                var ytCalls = 0
                for (target in ytFetchQueue) {
                    if (ytCalls >= MAX_YT_ARTIST_FETCHES_PER_BATCH) break
                    if (ytCalls > 0 && interYtRequestDelayMs > 0L) {
                        delay(interYtRequestDelayMs)
                    }
                    ytCalls++
                    networkFetches++
                    val rawTracks = try {
                        withContext(DispatcherIO) {
                            gateway.searchYouTubeArtistTracks(target.displayName, limit = YOUTUBE_SEARCH_LIMIT)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.w(TAG, "YT catalog поиск ошибка для '${target.displayName}': ${e.message}")
                        lastError = e.message
                        val msg = e.message.orEmpty()
                        if ("403" in msg || "429" in msg) {
                            synchronized(cacheLock) { ytRateLimitedUntilMs = nowMs() + YT_RATE_LIMIT_COOLDOWN_MS }
                            break
                        }
                        emptyList()
                    }
                    val verified = rawTracks.filter { track ->
                        !OurWaveRanker.isLowQualityUpload(track) &&
                            !OurWaveRanker.isLivePerformanceTrack(track) &&
                            !OurWaveRanker.isShortNonMusicClip(track) &&
                            !MicroAiTextClassifier.isWinterHolidayTrack(track) &&
                            artistMatchesCatalogTarget(track, target.displayName, target.matchKey)
                    }.distinctBy { normalizeCanonicalTrackId(it.id) }
                        .take(TOP_TRACKS_CACHE_PER_ARTIST)
                    putCachedYouTube(target.matchKey, verified, now)
                    if (verified.isNotEmpty()) {
                        val existing = tracksBySlot[target.slot].orEmpty()
                        tracksBySlot[target.slot] = (existing + verified)
                            .distinctBy { normalizeCanonicalTrackId(it.id) }
                            .take(TOP_TRACKS_CACHE_PER_ARTIST)
                    }
                }
            }
        }
        if (localCatalog != null) {
            for (target in targets) {
                if ((tracksBySlot[target.slot]?.size ?: 0) >= MIN_USABLE_TRACKS_PER_ARTIST) continue
                val localTracks = localCatalog.tracksForArtistSlot(
                    artistSlot = target.slot,
                    mode = mode,
                    preferYandex = hasYandexAccessToken,
                    allowYandex = hasYandexAccessToken,
                    allowYouTube = allowYouTube,
                    maxTracks = TOP_TRACKS_CACHE_PER_ARTIST,
                )
                if (localTracks.isNotEmpty()) {
                    val existing = tracksBySlot[target.slot].orEmpty()
                    tracksBySlot[target.slot] = (existing + localTracks)
                        .distinctBy { normalizeCanonicalTrackId(it.id) }
                        .take(TOP_TRACKS_CACHE_PER_ARTIST)
                }
            }
        }
        return FetchedTargetTracks(
            tracksBySlot = tracksBySlot,
            cacheHits = cacheHits,
            networkFetches = networkFetches,
            lastError = lastError,
        )
    }

    private fun getCachedYandex(ymId: Long, now: Long): List<FullTrackInfo>? = synchronized(cacheLock) {
        val entry = yandexCache[ymId] ?: return@synchronized null
        if (now - entry.cachedAtMs > CATALOG_CACHE_TTL_MS) {
            yandexCache.remove(ymId)
            return@synchronized null
        }
        entry.tracks
    }

    private fun putCachedYandex(ymId: Long, tracks: List<FullTrackInfo>, now: Long) = synchronized(cacheLock) {
        if (yandexCache.size >= MAX_CACHE_ENTRIES && ymId !in yandexCache) {
            yandexCache.keys.firstOrNull()?.let { yandexCache.remove(it) }
        }
        yandexCache[ymId] = CachedArtistTracks(tracks, now)
    }

    private fun isYandexTemporarilyUnavailable(ymId: Long, now: Long): Boolean = synchronized(cacheLock) {
        val until = yandexUnavailableUntil[ymId] ?: return@synchronized false
        if (now >= until) {
            yandexUnavailableUntil.remove(ymId)
            false
        } else {
            true
        }
    }

    private fun markYandexUnavailable(ymId: Long, now: Long) = synchronized(cacheLock) {
        if (yandexUnavailableUntil.size >= MAX_CACHE_ENTRIES) {
            yandexUnavailableUntil.clear()
        }
        yandexUnavailableUntil[ymId] = now + YANDEX_UNAVAILABLE_TTL_MS
    }

    private fun getCachedYouTube(matchKey: String, now: Long): List<FullTrackInfo>? = synchronized(cacheLock) {
        val entry = youtubeCache[matchKey] ?: return@synchronized null
        if (now - entry.cachedAtMs > CATALOG_CACHE_TTL_MS) {
            youtubeCache.remove(matchKey)
            return@synchronized null
        }
        entry.tracks
    }

    private fun putCachedYouTube(matchKey: String, tracks: List<FullTrackInfo>, now: Long) = synchronized(cacheLock) {
        if (youtubeCache.size >= MAX_CACHE_ENTRIES && matchKey !in youtubeCache) {
            youtubeCache.keys.firstOrNull()?.let { youtubeCache.remove(it) }
        }
        youtubeCache[matchKey] = CachedArtistTracks(tracks, now)
    }

    private fun isYtRateLimited(now: Long): Boolean = synchronized(cacheLock) {
        now < ytRateLimitedUntilMs
    }

    companion object {
        private const val TAG = "VectorCatalogPool"
        private const val TOP_TRACKS_CACHE_PER_ARTIST = 14
        private const val YANDEX_IDS_PER_ARTIST = 16
        private const val YANDEX_DETAILS_BATCH_SIZE = 50
        private const val YANDEX_FETCH_CONCURRENCY = 3
        private const val YOUTUBE_SEARCH_LIMIT = 12
        private const val MAX_YT_ARTIST_FETCHES_PER_BATCH = 6
        private const val MIN_USABLE_TRACKS_PER_ARTIST = 2
        private const val MAX_CACHE_ENTRIES = 256
        private const val CATALOG_CACHE_TTL_MS = 60 * 60_000L
        private const val YANDEX_UNAVAILABLE_TTL_MS = 30 * 60_000L
        private const val YT_RATE_LIMIT_COOLDOWN_MS = 60_000L
        private const val INTER_YT_REQUEST_DELAY_MS = 180L
        private const val DEFAULT_TARGET_ARTISTS = 12
        private const val DEFAULT_PER_ARTIST_LIMIT = 2
        private const val LOCKED_ANCHOR_TRACK_LIMIT = 6
        private const val MIN_NEIGHBOR_LOCAL_SIM = 0.10f
        private const val MIN_COLLAB_LOCAL_SIM = 0.08f
        private const val MIN_ALIAS_DEDUP_LOCAL_SIM = 0.25f
        private const val DIRECT_ANCHOR_SCORE = 0.34f
        private const val GRAPH_NEIGHBOR_MIN_WEIGHT = 0.28f
        private const val GRAPH_NEIGHBOR_STANDALONE_WEIGHT = 0.35f
        private const val GRAPH_NEIGHBOR_BONUS_SCALE = 0.28f
        private const val MIN_SAME_FAMILY_GRAPH_LOCAL_SIM = 0.03f

        private const val FAMILY_POP = 2
        private const val FAMILY_HIPHOP = 3
        private const val FAMILY_ROCK = 4
        private const val FAMILY_METAL = 5
        private const val FAMILY_FOLK_CLASSICAL = 6
        private const val FAMILY_AMBIENT_NEWAGE = 7
        private const val FAMILY_JAZZ_BLUES = 8

        private val SOFT_NON_HEAVY_FAMILIES = setOf(
            FAMILY_POP,
            FAMILY_FOLK_CLASSICAL,
            FAMILY_AMBIENT_NEWAGE,
            FAMILY_JAZZ_BLUES,
            9, 10, 11, 13,
        )

        internal fun hasHardFamilyConflict(candFam: Int, anchorFamilies: Set<Int>): Boolean {
            if (candFam <= 0 || anchorFamilies.isEmpty() || candFam in anchorFamilies) return false
            if (candFam == FAMILY_METAL && anchorFamilies.all { it in SOFT_NON_HEAVY_FAMILIES }) return true
            if (candFam == FAMILY_HIPHOP && anchorFamilies.all { it in setOf(FAMILY_METAL, FAMILY_FOLK_CLASSICAL, FAMILY_AMBIENT_NEWAGE, FAMILY_JAZZ_BLUES) }) {
                return true
            }
            return false
        }

        internal fun hasMismatchedCollaboration(
            track: FullTrackInfo,
            targetSlot: Int,
            map: ArtistVectorMap,
        ): Boolean {
            if (track.artists.size <= 1 || targetSlot < 0 || targetSlot >= map.artistCount) return false
            val targetFam = map.familyId(targetSlot)
            if (targetFam <= 0) return false
            for (artist in track.artists) {
                val coSlot = map.findSlot(artist)
                if (coSlot < 0 || coSlot == targetSlot) continue
                val coFam = map.familyId(coSlot)
                if (coFam > 0 && coFam != targetFam &&
                    map.localSimilarityToAnchor(coSlot, targetSlot) < MIN_COLLAB_LOCAL_SIM
                ) {
                    return true
                }
            }
            return false
        }

        private fun isAliasOfSelected(
            slot: Int,
            canonicalName: String,
            selectedAliases: List<Pair<Int, String>>,
            map: ArtistVectorMap,
        ): Boolean {
            if (canonicalName.isEmpty()) return false
            for ((existingSlot, existingName) in selectedAliases) {
                if (existingName == canonicalName) return true
                val short = if (existingName.length <= canonicalName.length) existingName else canonicalName
                val long = if (existingName.length <= canonicalName.length) canonicalName else existingName
                if (short.length >= 4 &&
                    (long.startsWith("$short ") || long.endsWith(" $short")) &&
                    map.localSimilarityToAnchor(slot, existingSlot) >= MIN_ALIAS_DEDUP_LOCAL_SIM
                ) {
                    return true
                }
            }
            return false
        }

        internal fun artistMatchesCatalogTarget(
            track: FullTrackInfo,
            targetDisplayName: String,
            targetMatchKey: String,
        ): Boolean {
            if (targetMatchKey.isBlank()) return false
            val targetKeys = ArtistNameNormalizer.lookupCandidates(targetDisplayName).toHashSet().apply {
                add(targetMatchKey)
            }
            val targetTaste = normalizeTrackTastePart(targetDisplayName)
            for (artist in track.artists) {
                val candKeys = ArtistNameNormalizer.lookupCandidates(artist.name)
                if (candKeys.any { it in targetKeys }) return true
                val candTaste = normalizeTrackTastePart(artist.name)
                if (targetTaste.isNotEmpty() && candTaste == targetTaste) return true
            }
            return false
        }

        internal fun selectTargetArtists(
            map: ArtistVectorMap,
            clusters: TasteClusterSnapshot,
            repulsionRing: SessionRepulsionRing,
            sessionMood: OurWaveSessionSnapshot,
            profile: OurWaveTasteProfile,
            mode: OurWaveMode,
            anchorTrack: FullTrackInfo?,
            seedTracks: List<FullTrackInfo>,
            recentArtistNames: List<String>,
            hiddenArtists: Set<String>,
            aiFilterMode: AiFilterMode,
            similarityGraph: ArtistSimilarityGraph = ArtistSimilarityGraph.EMPTY,
            preferYandexIds: Boolean = true,
            requireYandexId: Boolean = false,
            maxArtists: Int = DEFAULT_TARGET_ARTISTS,
            tasteVector: FloatArray = FloatArray(0),
            tasteVectorEpoch: Int = 0,
            random: Random = Random.Default,
        ): SelectedArtistsPlan {
            val excludeConfirmedAi = aiFilterMode == AiFilterMode.SKIP_IN_WAVE
            val hiddenKeys = hiddenArtists.mapTo(HashSet()) { ArtistNameNormalizer.normalizeArtistMatchKey(it) }
            val cooledTaste = sessionMood.cooledArtists
            val recentCooldownTaste = recentArtistNames
                .takeLast(8)
                .map(::normalizeTrackTastePart)
                .filterTo(HashSet()) { it.isNotEmpty() }
            val veryRecentTaste = recentArtistNames
                .takeLast(4)
                .map(::normalizeTrackTastePart)
                .filterTo(HashSet()) { it.isNotEmpty() }
            val protectedSlots = HashSet<Int>()
            val protectedKeys = HashSet<String>()
            val (initSolo, initCollab) = sessionMood.positiveAnchors.partition { it.artists.size <= 1 }
            val initFams = HashSet<Int>()
            for (anc in initSolo + initCollab) {
                val rawName = anc.artists.firstOrNull()?.name.orEmpty()
                val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(rawName)
                if (matchKey.isNotEmpty()) protectedKeys.add(matchKey)
                val slot = map.resolveAnchorSlotForSession(anc.artists, rawName, initFams)
                if (slot >= 0) {
                    protectedSlots.add(slot)
                    val fam = map.familyId(slot)
                    if (fam > 0) initFams.add(fam)
                }
            }
            for ((artistTaste, weight) in profile.artistWeights) {
                if (weight > 0.35f) {
                    val mk = ArtistNameNormalizer.normalizeArtistMatchKey(artistTaste)
                    if (mk.isNotEmpty()) protectedKeys.add(mk)
                }
            }
            val dislikedSlotSet = clusters.dislikedSlots.toHashSet()

            fun isSlotBlocked(slot: Int, allowRecentAnchor: Boolean = false): Boolean {
                if (slot < 0 || slot >= map.artistCount) return true
                if (excludeConfirmedAi && map.aiLevel(slot) >= 2) return true
                if (requireYandexId && map.ymArtistId(slot) <= 0L) return true
                val display = map.displayName(slot)
                if (display.isBlank()) return true
                if (!allowRecentAnchor && OurWaveRanker.isLowQualityArtistName(display)) return true
                val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(display)
                val tasteKey = normalizeTrackTastePart(display)
                if (matchKey in hiddenKeys || tasteKey in cooledTaste || tasteKey in profile.highSkipArtists) {
                    return true
                }
                val skipRecentForLockedAnchor = allowRecentAnchor &&
                    sessionMood.phase != WaveMoodPhase.EXPLORING &&
                    mode == OurWaveMode.PERSONAL
                if (!skipRecentForLockedAnchor) {
                    if (allowRecentAnchor) {
                        if (tasteKey in veryRecentTaste) return true
                    } else {
                        if (tasteKey in recentCooldownTaste) return true
                    }
                }
                if (mode == OurWaveMode.DISCOVER) {
                    val knownW = profile.artistWeights[tasteKey] ?: 0f
                    if (knownW > 0.35f) return true
                }
                val isProtected = slot in protectedSlots || matchKey in protectedKeys || (profile.artistWeights[tasteKey] ?: 0f) > 0.35f
                val rep = repulsionRing.evaluate(
                    map = map,
                    candSlots = TrackSlotMatch(slot),
                    candArtistKey = matchKey,
                    protectedSlots = if (isProtected) setOf(slot) else emptySet(),
                    protectedArtistKeys = if (isProtected) setOf(matchKey) else emptySet(),
                )
                if (rep.twinHit > 0f) return true
                if (slot in dislikedSlotSet) return true
                if (!isProtected) {
                    for (dSlot in clusters.dislikedSlots) {
                        if (map.localSimilarityToAnchor(slot, dSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) return true
                    }
                }
                return false
            }

            fun makeTarget(slot: Int, originSeed: String, similarity: Float, isDirectAnchor: Boolean): CatalogTargetArtist {
                val display = map.displayName(slot)
                return CatalogTargetArtist(
                    slot = slot,
                    displayName = display,
                    matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(display),
                    ymArtistId = map.ymArtistId(slot),
                    originSeed = originSeed,
                    similarity = similarity,
                    isDirectAnchor = isDirectAnchor,
                )
            }

            val isLockedOrTrack = mode == OurWaveMode.TRACK || sessionMood.phase != WaveMoodPhase.EXPLORING
            if (isLockedOrTrack) {
                val anchors = if (mode == OurWaveMode.TRACK) {
                    (listOfNotNull(anchorTrack) + sessionMood.positiveAnchors).distinctBy { it.id }.take(3)
                } else {
                    sessionMood.positiveAnchors.ifEmpty { sessionMood.softAttentionAnchors.take(2) }.take(3)
                }
                val anchorSlots = LinkedHashSet<Int>()
                val anchorFamilies = HashSet<Int>()
                val anchorYears = ArrayList<Int>()
                val (soloAnchors, collabAnchors) = anchors.partition { it.artists.size <= 1 }
                for (anc in soloAnchors + collabAnchors) {
                    val slot = map.resolveAnchorSlotForSession(
                        artists = anc.artists,
                        fallbackArtistName = anc.artists.firstOrNull()?.name.orEmpty(),
                        referenceFamilies = anchorFamilies,
                    )
                    if (slot < 0) continue
                    anchorSlots.add(slot)
                    val fam = map.familyId(slot)
                    if (fam > 0) anchorFamilies.add(fam)
                    val yr = anc.albums.firstOrNull()?.year?.takeIf { it in 1900..2150 }
                        ?: map.canonicalYear(slot).takeIf { it > 0 }
                    if (yr != null) anchorYears.add(yr)
                }
                if (anchorSlots.isNotEmpty()) {
                    val anchorOriginKeys = LinkedHashSet<String>(anchorSlots.size)
                    data class CandidateAgg(
                        val slot: Int,
                        var bestSim: Float,
                        var bestGraphWeight: Float,
                        var bestOrigin: String,
                        var isDirectAnchor: Boolean,
                    )
                    val bySlot = LinkedHashMap<Int, CandidateAgg>()
                    for (aSlot in anchorSlots) {
                        val origin = "anchor:$aSlot"
                        anchorOriginKeys.add(origin)
                        if (mode != OurWaveMode.DISCOVER && !isSlotBlocked(aSlot, allowRecentAnchor = true)) {
                            bySlot[aSlot] = CandidateAgg(aSlot, DIRECT_ANCHOR_SCORE, 0f, origin, isDirectAnchor = true)
                        }
                        val neighbors = map.topKLocalNeighborsOfSlot(aSlot, k = 40, excludeConfirmedAi = excludeConfirmedAi)
                        for (nbr in neighbors) {
                            if (nbr.score < MIN_NEIGHBOR_LOCAL_SIM) continue
                            if (nbr.score < ArtistVectorMap.LOCAL_TWIN_THRESHOLD &&
                                hasHardFamilyConflict(map.familyId(nbr.slot), anchorFamilies)
                            ) {
                                continue
                            }
                            if (isSlotBlocked(nbr.slot)) continue
                            val prev = bySlot[nbr.slot]
                            if (prev == null || nbr.score > prev.bestSim) {
                                bySlot[nbr.slot] = CandidateAgg(
                                    slot = nbr.slot,
                                    bestSim = nbr.score,
                                    bestGraphWeight = prev?.bestGraphWeight ?: 0f,
                                    bestOrigin = origin,
                                    isDirectAnchor = false,
                                )
                            }
                        }
                        if (!similarityGraph.isEmpty()) {
                            val anchorName = map.displayName(aSlot)
                            val graphNeighbors = similarityGraph.topSimilarArtists(
                                artist = anchorName,
                                limit = 16,
                                minWeight = GRAPH_NEIGHBOR_MIN_WEIGHT,
                            )
                            for (nbrName in graphNeighbors) {
                                val gWeight = similarityGraph.directSimilarity(anchorName, nbrName)
                                if (gWeight < GRAPH_NEIGHBOR_MIN_WEIGHT) continue
                                val gSlot = map.findSlotByName(nbrName)
                                if (gSlot < 0 || gSlot == aSlot || isSlotBlocked(gSlot)) continue
                                val vecSim = map.localSimilarityToAnchor(gSlot, aSlot)
                                val gFam = map.familyId(gSlot)
                                val famConflict = gFam > 0 && anchorFamilies.isNotEmpty() && gFam !in anchorFamilies
                                val sameFam = gFam > 0 && anchorFamilies.isNotEmpty() && gFam in anchorFamilies
                                if (vecSim < ArtistVectorMap.LOCAL_TWIN_THRESHOLD &&
                                    hasHardFamilyConflict(gFam, anchorFamilies)
                                ) {
                                    continue
                                }
                                // Prevent noisy historical co-occurrence edges (e.g. pop crossovers or homonyms)
                                // from bypassing macro-family conflicts unless vector similarity confirms subgenre proximity.
                                if (famConflict && vecSim < ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) {
                                    continue
                                }
                                val passesGraphGate = vecSim >= MIN_NEIGHBOR_LOCAL_SIM ||
                                    (sameFam && vecSim >= MIN_SAME_FAMILY_GRAPH_LOCAL_SIM) ||
                                    (!famConflict && gWeight >= GRAPH_NEIGHBOR_STANDALONE_WEIGHT && vecSim >= MIN_SAME_FAMILY_GRAPH_LOCAL_SIM)
                                if (!passesGraphGate) {
                                    continue
                                }
                                val prev = bySlot[gSlot]
                                if (prev == null) {
                                    bySlot[gSlot] = CandidateAgg(gSlot, vecSim, gWeight, origin, isDirectAnchor = false)
                                } else {
                                    if (gWeight > prev.bestGraphWeight) prev.bestGraphWeight = gWeight
                                    if (vecSim > prev.bestSim) {
                                        prev.bestSim = vecSim
                                        prev.bestOrigin = origin
                                    }
                                }
                            }
                        }
                    }
                    val ranked = bySlot.values
                        .map { agg ->
                            val famBonus = if (anchorFamilies.isNotEmpty() && map.familyId(agg.slot) in anchorFamilies) 0.06f else 0f
                            val yr = map.canonicalYear(agg.slot)
                            val eraBonus = if (yr > 0 && anchorYears.isNotEmpty()) {
                                val minDiff = anchorYears.minOf { abs(it - yr) }
                                (1f - minDiff / 15f).coerceIn(0f, 1f) * 0.04f
                            } else {
                                0f
                            }
                            val ymBonus = if (preferYandexIds && map.ymArtistId(agg.slot) > 0L) 0.04f else 0f
                            val graphBonus = agg.bestGraphWeight * GRAPH_NEIGHBOR_BONUS_SCALE
                            val displayName = map.displayName(agg.slot)
                            val matchKey = ArtistNameNormalizer.normalizeArtistMatchKey(displayName)
                            val tasteKey = normalizeTrackTastePart(displayName)
                            val affinityBonus = if (mode == OurWaveMode.DISCOVER) {
                                0f
                            } else {
                                val rawW = profile.artistWeights[tasteKey] ?: 0f
                                (tanh((rawW / 3.0).toDouble()).toFloat() * 0.14f).coerceIn(-0.18f, 0.14f)
                            }
                            val suspectPenalty = if (map.aiLevel(agg.slot) == 1 && (profile.artistWeights[tasteKey] ?: 0f) <= 0.35f) {
                                0.15f
                            } else {
                                0f
                            }
                            val subRep = repulsionRing.evaluate(map, TrackSlotMatch(agg.slot), matchKey).subgenreRamp
                            val tasteDirBonus = if (
                                !agg.isDirectAnchor &&
                                tasteVector.size == ArtistVectorMap.DIM &&
                                tasteVectorEpoch == map.basisEpoch
                            ) {
                                val slotVec = map.decodeVector(agg.slot)
                                if (slotVec != null) {
                                    var dot = 0f
                                    for (i in 0 until ArtistVectorMap.DIM) dot += tasteVector[i] * slotVec[i]
                                    (dot * 0.20f).coerceIn(-0.20f, 0.20f)
                                } else {
                                    0f
                                }
                            } else {
                                0f
                            }
                            val score = agg.bestSim + graphBonus + famBonus + eraBonus + ymBonus + affinityBonus + tasteDirBonus - suspectPenalty - subRep * 0.35f + random.nextFloat() * 0.06f
                            agg to score
                        }
                        .sortedWith(
                            compareByDescending<Pair<CandidateAgg, Float>> { it.first.isDirectAnchor }
                                .thenByDescending { it.second }
                        )
                        .map { it.first }
                    val targets = ArrayList<CatalogTargetArtist>(maxArtists)
                    val selectedAliases = ArrayList<Pair<Int, String>>(maxArtists)
                    for (agg in ranked) {
                        if (targets.size >= maxArtists) break
                        val display = map.displayName(agg.slot)
                        val canon = normalizeGraphArtist(display)
                        if (isAliasOfSelected(agg.slot, canon, selectedAliases, map)) continue
                        selectedAliases.add(agg.slot to canon)
                        targets.add(makeTarget(agg.slot, agg.bestOrigin, agg.bestSim, agg.isDirectAnchor))
                    }
                    return SelectedArtistsPlan(
                        targets = targets,
                        anchorOriginSeedKeys = anchorOriginKeys,
                        exploredClusterKeys = emptyList(),
                    )
                }
            }

            // Key rotation and rejection by stable medoidSlot rather than list index so rebuilds never renumber history.
            val rejectedMedoidSlots = HashSet<Int>()
            for (rej in sessionMood.rejectedSeedIds) {
                parseMedoidSlotKey(rej)?.let { rejectedMedoidSlots.add(it) }
            }
            val triedMedoidSlots = HashSet<Int>()
            for (tried in sessionMood.triedExploreClusters) {
                parseMedoidSlotKey(tried)?.let { triedMedoidSlots.add(it) }
            }
            val targetClusterCount = minOf(3, clusters.clusters.size)
            val pickedClusters = ArrayList<TasteCluster>(targetClusterCount)
            val pickedMedoidSlots = HashSet<Int>(targetClusterCount)
            val pickedFamilies = HashSet<Int>(targetClusterCount)
            val unvisitedExcluded = HashSet<Int>(rejectedMedoidSlots.size + triedMedoidSlots.size).apply {
                addAll(rejectedMedoidSlots)
                addAll(triedMedoidSlots)
            }
            val cooledAndPickedFamilies = HashSet<Int>(sessionMood.cooledFamilies.size + targetClusterCount).apply {
                addAll(sessionMood.cooledFamilies)
            }
            var primaryPropensity = 1.0f

            fun tryPick(
                excludedMedoids: Set<Int>,
                excludedFamilies: Set<Int>,
                coreOnly: Boolean,
            ): ThompsonClusterPick? = MicroAiCrdt.sampleExploreCluster(
                clusters = clusters.clusters,
                excludedMedoidSlots = excludedMedoids,
                excludedFamilies = excludedFamilies,
                coreOnly = coreOnly,
                random = random,
            )

            repeat(targetClusterCount) { slotIdx ->
                val preferCore = slotIdx < 2
                val relaxedExcluded = HashSet<Int>(rejectedMedoidSlots).apply { addAll(pickedMedoidSlots) }
                val pick = (if (preferCore) tryPick(unvisitedExcluded, cooledAndPickedFamilies, coreOnly = true) else null)
                    ?: tryPick(unvisitedExcluded, cooledAndPickedFamilies, coreOnly = false)
                    ?: tryPick(unvisitedExcluded, pickedFamilies, coreOnly = false)
                    ?: tryPick(unvisitedExcluded, sessionMood.cooledFamilies, coreOnly = false)
                    ?: tryPick(unvisitedExcluded, emptySet(), coreOnly = false)
                    ?: (if (preferCore) tryPick(relaxedExcluded, cooledAndPickedFamilies, coreOnly = true) else null)
                    ?: tryPick(relaxedExcluded, cooledAndPickedFamilies, coreOnly = false)
                    ?: tryPick(relaxedExcluded, pickedFamilies, coreOnly = false)
                    ?: tryPick(relaxedExcluded, sessionMood.cooledFamilies, coreOnly = false)
                    ?: tryPick(pickedMedoidSlots, pickedFamilies, coreOnly = false)
                    ?: tryPick(pickedMedoidSlots, emptySet(), coreOnly = false)
                    ?: return@repeat
                if (slotIdx == 0) primaryPropensity = pick.propensity
                pickedClusters.add(pick.cluster)
                pickedMedoidSlots.add(pick.cluster.medoidSlot)
                unvisitedExcluded.add(pick.cluster.medoidSlot)
                if (pick.cluster.familyId > 0) {
                    pickedFamilies.add(pick.cluster.familyId)
                    cooledAndPickedFamilies.add(pick.cluster.familyId)
                }
            }

            val perClusterBuckets = ArrayList<List<CatalogTargetArtist>>()
            val usedSlots = HashSet<Int>()
            val exploreSelectedAliases = ArrayList<Pair<Int, String>>(maxArtists)
            for (cluster in pickedClusters) {
                val origin = clusterOriginKey(cluster.medoidSlot)
                val bucket = ArrayList<CatalogTargetArtist>()
                if (mode != OurWaveMode.DISCOVER && !isSlotBlocked(cluster.medoidSlot, allowRecentAnchor = true)) {
                    val medoidCanon = normalizeGraphArtist(map.displayName(cluster.medoidSlot))
                    if (!isAliasOfSelected(cluster.medoidSlot, medoidCanon, exploreSelectedAliases, map) &&
                        usedSlots.add(cluster.medoidSlot)
                    ) {
                        exploreSelectedAliases.add(cluster.medoidSlot to medoidCanon)
                        bucket.add(makeTarget(cluster.medoidSlot, origin, 1.0f, isDirectAnchor = true))
                    }
                }
                // Include one distinct liked anchor inside the cluster so secondary favorites (e.g. inside broad clusters) surface reliably.
                if (mode != OurWaveMode.DISCOVER && bucket.size < 4) {
                    for (anchorSlot in cluster.anchorSlots) {
                        if (anchorSlot == cluster.medoidSlot || anchorSlot in usedSlots || isSlotBlocked(anchorSlot)) continue
                        val ancCanon = normalizeGraphArtist(map.displayName(anchorSlot))
                        if (isAliasOfSelected(anchorSlot, ancCanon, exploreSelectedAliases, map)) continue
                        if (usedSlots.add(anchorSlot)) {
                            exploreSelectedAliases.add(anchorSlot to ancCanon)
                            val sim = map.localSimilarityToAnchor(anchorSlot, cluster.medoidSlot)
                            bucket.add(makeTarget(anchorSlot, origin, sim, isDirectAnchor = true))
                            break
                        }
                    }
                }
                val neighbors = map.topKLocalNeighborsOfSlot(cluster.medoidSlot, k = 36, excludeConfirmedAi = excludeConfirmedAi)
                    .filter { nbr ->
                        nbr.score >= MIN_NEIGHBOR_LOCAL_SIM &&
                            nbr.slot !in usedSlots &&
                            !isSlotBlocked(nbr.slot) &&
                            (mode != OurWaveMode.DISCOVER || nbr.score <= 0.88f)
                    }
                    .map { nbr ->
                        val ymBonus = if (preferYandexIds && map.ymArtistId(nbr.slot) > 0L) 0.05f else 0f
                        nbr to (nbr.score + ymBonus + random.nextFloat() * 0.14f)
                    }
                    .sortedByDescending { it.second }
                    .map { it.first }
                for (nbr in neighbors) {
                    if (bucket.size >= 4) break
                    val nbrCanon = normalizeGraphArtist(map.displayName(nbr.slot))
                    if (isAliasOfSelected(nbr.slot, nbrCanon, exploreSelectedAliases, map)) continue
                    if (usedSlots.add(nbr.slot)) {
                        exploreSelectedAliases.add(nbr.slot to nbrCanon)
                        bucket.add(makeTarget(nbr.slot, origin, nbr.score, isDirectAnchor = false))
                    }
                }
                if (bucket.isNotEmpty()) {
                    perClusterBuckets.add(bucket)
                }
            }

            val interleaved = ArrayList<CatalogTargetArtist>(maxArtists)
            if (perClusterBuckets.isNotEmpty()) {
                var depth = 0
                while (interleaved.size < maxArtists) {
                    var added = false
                    for (bucket in perClusterBuckets) {
                        if (depth < bucket.size && interleaved.size < maxArtists) {
                            interleaved.add(bucket[depth])
                            added = true
                        }
                    }
                    if (!added) break
                    depth++
                }
            }

            if (interleaved.size < 3 && seedTracks.isNotEmpty()) {
                for (seed in seedTracks.take(3)) {
                    val slot = map.resolveTrackSlots(seed.artists, seed.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                        ?: continue
                    val origin = "seed_slot:$slot"
                    if (mode != OurWaveMode.DISCOVER && !isSlotBlocked(slot) && usedSlots.add(slot)) {
                        interleaved.add(makeTarget(slot, origin, 1.0f, isDirectAnchor = true))
                    }
                    val nbrs = map.topKLocalNeighborsOfSlot(slot, k = 20, excludeConfirmedAi = excludeConfirmedAi)
                    for (nbr in nbrs) {
                        if (interleaved.size >= maxArtists) break
                        if (nbr.score < MIN_NEIGHBOR_LOCAL_SIM || nbr.slot in usedSlots || isSlotBlocked(nbr.slot)) continue
                        if (usedSlots.add(nbr.slot)) {
                            interleaved.add(makeTarget(nbr.slot, origin, nbr.score, isDirectAnchor = false))
                        }
                    }
                }
            }

            return SelectedArtistsPlan(
                targets = interleaved.take(maxArtists),
                anchorOriginSeedKeys = emptySet(),
                exploredClusterKeys = pickedClusters.map { clusterOriginKey(it.medoidSlot) },
                thompsonPropensity = primaryPropensity,
            )
        }

        private const val MEDOID_KEY_PREFIX = "medoid:"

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

        internal fun canonicalSongBaseKey(title: String): String {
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

        internal fun isAlternateEdition(track: FullTrackInfo): Boolean {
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

        private fun artistBaseSongKey(track: FullTrackInfo): String {
            val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            val baseSong = canonicalSongBaseKey(track.title)
            return if (primaryArtist.isNotEmpty() && baseSong.isNotEmpty()) "$primaryArtist::$baseSong" else ""
        }

        internal fun buildTrackSelectionContext(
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

        internal fun selectTracksForArtist(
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

        internal fun clusterOriginKey(medoidSlot: Int): String = "$MEDOID_KEY_PREFIX$medoidSlot"

        internal fun parseMedoidSlotKey(key: String): Int? = when {
            key.startsWith(MEDOID_KEY_PREFIX) -> key.removePrefix(MEDOID_KEY_PREFIX).substringBefore(':').toIntOrNull()
            key.startsWith("cluster:") -> {
                val rest = key.removePrefix("cluster:")
                if (':' in rest) rest.substringAfter(':').substringBefore(':').toIntOrNull() else null
            }
            else -> null
        }
    }
}
