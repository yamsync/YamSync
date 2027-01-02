package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.normalizeCanonicalTrackId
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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

internal data class CatalogArtistRef(
    val displayName: String,
    val ymArtistId: Long,
)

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

internal class VectorCatalogPoolCollector(
    private val gateway: ArtistCatalogGateway,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val interYtRequestDelayMs: Long = INTER_YT_REQUEST_DELAY_MS,
) {
    private data class CachedArtistTracks(
        val tracks: List<FullTrackInfo>,
        val cachedAtMs: Long,
    )

    private data class FetchedTargetTracks(
        val tracksBySlot: LinkedHashMap<Int, List<FullTrackInfo>>,
        val cacheHits: Int,
        val networkFetches: Int,
        val lastError: String?,
    )

    private data class AssembledCandidates(
        val candidates: List<Pair<String, FullTrackInfo>>,
        val ymTracks: Int,
        val ytTracks: Int,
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
            return emptyCollectionResult(
                anchorOriginSeedKeys = plan.anchorOriginSeedKeys,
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
        val selectionContext = buildTrackSelectionContext(sessionMood, mode, anchorTrack, map)
        val assembled = assembleCandidates(
            targets = plan.targets,
            tracksBySlot = fetched.tracksBySlot,
            map = map,
            selectionContext = selectionContext,
            profile = profile,
            trackStats = trackStats,
            excludedNormalizedIds = excludedNormalizedIds,
            excludedTasteKeys = excludedTasteKeys,
            libraryTrackIds = emptySet(),
            libraryTasteKeys = emptySet(),
            deadTrackIds = deadTrackIds,
            isTrackDisliked = isTrackDisliked,
            shouldSkipTrack = shouldSkipTrack,
            isRecentRepeat = isRecentRepeat,
            excludeLikedTracks = mode == OurWaveMode.DISCOVER,
            allowLikedQualityBypass = true,
            perArtistLimitFor = { target ->
                if (target.isDirectAnchor && sessionMood.phase != WaveMoodPhase.EXPLORING && mode == OurWaveMode.PERSONAL) {
                    LOCKED_ANCHOR_TRACK_LIMIT
                } else {
                    DEFAULT_PER_ARTIST_LIMIT
                }
            },
            now = now,
            random = random,
        )

        AppLogger.i(
            TAG,
            "Каталог рекомендаций (${mode.name}/${sessionMood.phase.name}): " +
                "артистов=${plan.targets.size} (cache=${fetched.cacheHits}, net=${fetched.networkFetches}), " +
                "кандидатов=${assembled.candidates.size} (YM=${assembled.ymTracks}, YT=${assembled.ytTracks})",
        )
        return VectorCatalogCollectionResult(
            candidates = assembled.candidates,
            anchorOriginSeedKeys = plan.anchorOriginSeedKeys,
            selectedArtists = plan.targets,
            yandexTrackCount = assembled.ymTracks,
            youtubeTrackCount = assembled.ytTracks,
            cacheHitArtists = fetched.cacheHits,
            networkFetchedArtists = fetched.networkFetches,
            exploredClusterKeys = plan.exploredClusterKeys,
            failureReason = if (assembled.candidates.isEmpty()) fetched.lastError else null,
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
            return emptyCollectionResult()
        }
        val plan = VectorTargetArtistSelector.selectPlusOneTargetArtists(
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
            return emptyCollectionResult(anchorOriginSeedKeys = plan.anchorOriginSeedKeys)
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
        val selectionContext = buildTrackSelectionContext(sessionMood, OurWaveMode.DISCOVER, referenceTracks.firstOrNull(), map)
        val assembled = assembleCandidates(
            targets = plan.targets,
            tracksBySlot = fetched.tracksBySlot,
            map = map,
            selectionContext = selectionContext,
            profile = profile,
            trackStats = trackStats,
            excludedNormalizedIds = excludedNormalizedIds,
            excludedTasteKeys = excludedTasteKeys,
            libraryTrackIds = libraryTrackIds,
            libraryTasteKeys = libraryTasteKeys,
            deadTrackIds = deadTrackIds,
            isTrackDisliked = isTrackDisliked,
            shouldSkipTrack = shouldSkipTrack,
            isRecentRepeat = isRecentRepeat,
            excludeLikedTracks = false,
            allowLikedQualityBypass = false,
            perArtistLimitFor = { DEFAULT_PER_ARTIST_LIMIT },
            now = now,
            random = random,
        )

        return VectorCatalogCollectionResult(
            candidates = assembled.candidates,
            anchorOriginSeedKeys = plan.anchorOriginSeedKeys,
            selectedArtists = plan.targets,
            yandexTrackCount = assembled.ymTracks,
            youtubeTrackCount = assembled.ytTracks,
            cacheHitArtists = fetched.cacheHits,
            networkFetchedArtists = fetched.networkFetches,
            failureReason = if (assembled.candidates.isEmpty()) fetched.lastError else null,
        )
    }

    internal suspend fun fetchCatalogTracksForArtists(
        artists: List<CatalogArtistRef>,
        map: ArtistVectorMap?,
        localCatalog: LocalTrackCatalog? = null,
        mode: OurWaveMode = OurWaveMode.LIBRARY,
        hasYandexAccessToken: Boolean,
        allowYouTube: Boolean = false,
        perArtistLimit: Int = 8,
    ): List<Pair<String, FullTrackInfo>> {
        if (artists.isEmpty() || (!hasYandexAccessToken && !allowYouTube)) return emptyList()
        val now = nowMs()
        val targets = ArrayList<CatalogTargetArtist>(artists.size)
        val seenKeys = HashSet<String>(artists.size * 2)
        var syntheticSlot = -1000
        for (ref in artists) {
            val cleanName = ref.displayName.trim()
            val norm = io.github.audiz.likes.normalizeTrackTastePart(cleanName)
            if (norm.isEmpty() || !seenKeys.add(norm)) continue
            val resolvedSlot = when {
                map == null -> -1
                ref.ymArtistId > 0L -> map.findSlotByYmId(ref.ymArtistId).takeIf { it >= 0 } ?: map.findSlotByName(norm)
                else -> map.findSlotByName(norm)
            }
            val ymId = when {
                ref.ymArtistId > 0L -> ref.ymArtistId
                resolvedSlot >= 0 && map != null -> map.ymArtistId(resolvedSlot)
                else -> 0L
            }
            val slotKey = if (resolvedSlot >= 0) resolvedSlot else syntheticSlot--
            targets.add(
                CatalogTargetArtist(
                    slot = slotKey,
                    displayName = cleanName,
                    matchKey = norm,
                    ymArtistId = ymId,
                    originSeed = "liked_artist:$norm",
                    similarity = 1f,
                    isDirectAnchor = true,
                ),
            )
        }
        if (targets.isEmpty()) return emptyList()

        val tracksBySlot = LinkedHashMap<Int, List<FullTrackInfo>>(targets.size)
        val needYandexFetch = ArrayList<CatalogTargetArtist>()
        val needYouTubeCheck = ArrayList<CatalogTargetArtist>()
        if (hasYandexAccessToken) {
            for (target in targets) {
                if (target.ymArtistId > 0L) {
                    val cached = getCachedYandex(target.ymArtistId, now)
                    if (cached != null) {
                        tracksBySlot[target.slot] = cached
                    } else if (!isYandexTemporarilyUnavailable(target.ymArtistId, now)) {
                        needYandexFetch.add(target)
                    } else if (allowYouTube) {
                        needYouTubeCheck.add(target)
                    }
                } else if (allowYouTube) {
                    needYouTubeCheck.add(target)
                }
            }
        } else if (allowYouTube) {
            needYouTubeCheck.addAll(targets)
        }

        if (needYandexFetch.isNotEmpty()) {
            fetchYandexTargets(
                map = map,
                needYandexFetch = needYandexFetch,
                tracksBySlot = tracksBySlot,
                needYouTubeCheck = needYouTubeCheck,
                now = now,
            )
        }
        if (localCatalog != null && map != null) {
            val realSlotTargets = targets.filter { it.slot >= 0 }
            if (realSlotTargets.isNotEmpty()) {
                mergeLocalCatalogTracks(
                    targets = realSlotTargets,
                    localCatalog = localCatalog,
                    mode = mode,
                    hasYandexAccessToken = hasYandexAccessToken,
                    allowYouTube = allowYouTube,
                    tracksBySlot = tracksBySlot,
                )
            }
        }
        if (allowYouTube && needYouTubeCheck.isNotEmpty()) {
            val missing = needYouTubeCheck.filter { (tracksBySlot[it.slot]?.size ?: 0) < MIN_USABLE_TRACKS_PER_ARTIST }
            if (missing.isNotEmpty()) {
                fetchYouTubeTargets(missing, tracksBySlot, now)
            }
        }

        val out = ArrayList<Pair<String, FullTrackInfo>>(targets.size * perArtistLimit)
        val seenIds = HashSet<String>(targets.size * perArtistLimit * 2)
        for (target in targets) {
            val raw = tracksBySlot[target.slot].orEmpty()
            var taken = 0
            for (track in raw) {
                if (taken >= perArtistLimit) break
                val normId = normalizeCanonicalTrackId(track.id)
                if (normId.isNotEmpty() && seenIds.add(normId)) {
                    out.add(target.originSeed to track)
                    taken++
                }
            }
        }
        return out
    }

    private fun assembleCandidates(
        targets: List<CatalogTargetArtist>,
        tracksBySlot: Map<Int, List<FullTrackInfo>>,
        map: ArtistVectorMap,
        selectionContext: ArtistTrackSelectionContext,
        profile: OurWaveTasteProfile,
        trackStats: TrackPlayStatsView?,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        libraryTrackIds: Set<String>,
        libraryTasteKeys: Set<String>,
        deadTrackIds: DeadTrackIdsStore?,
        isTrackDisliked: (FullTrackInfo) -> Boolean,
        shouldSkipTrack: (FullTrackInfo) -> Boolean,
        isRecentRepeat: (FullTrackInfo) -> Boolean,
        excludeLikedTracks: Boolean,
        allowLikedQualityBypass: Boolean,
        perArtistLimitFor: (CatalogTargetArtist) -> Int,
        now: Long,
        random: Random,
    ): AssembledCandidates {
        val candidates = ArrayList<Pair<String, FullTrackInfo>>(targets.size * DEFAULT_PER_ARTIST_LIMIT + 4)
        val seenIds = HashSet<String>(excludedNormalizedIds.size + 48)
        val seenTaste = HashSet<String>(excludedTasteKeys.size + 48)
        val seenArtistBaseSongs = HashSet<String>(targets.size * DEFAULT_PER_ARTIST_LIMIT + 16)
        var ymTracks = 0
        var ytTracks = 0

        for (target in targets) {
            val rawList = tracksBySlot[target.slot].orEmpty()
            if (rawList.isEmpty()) continue
            val usable = rawList.filter { track ->
                val normId = normalizeCanonicalTrackId(track.id)
                if (normId.isBlank() || normId in excludedNormalizedIds || normId in seenIds || normId in libraryTrackIds) {
                    return@filter false
                }
                if (libraryTrackIds.isNotEmpty()) {
                    val realNorm = track.realId?.let(::normalizeCanonicalTrackId).orEmpty()
                    if (realNorm.isNotEmpty() && realNorm in libraryTrackIds) return@filter false
                }
                if (deadTrackIds?.isDead(track.id) == true) return@filter false
                val keys = OurWaveRanker.trackTasteKeys(track)
                if (keys.any { it in excludedTasteKeys || it in seenTaste || it in libraryTasteKeys }) return@filter false
                val artistSongKey = ArtistTrackVersionSelector.artistBaseSongKey(track)
                if (artistSongKey.isNotEmpty() && artistSongKey in seenArtistBaseSongs) return@filter false
                if (isTrackDisliked(track) || shouldSkipTrack(track) || isRecentRepeat(track)) return@filter false
                val isLikedTrack = keys.any { it in profile.likedKeys }
                if (excludeLikedTracks && isLikedTrack) return@filter false
                val checkQuality = !allowLikedQualityBypass || !isLikedTrack
                if (checkQuality &&
                    (OurWaveRanker.isShortNonMusicClip(track) ||
                        OurWaveRanker.isLowQualityUpload(track) ||
                        OurWaveRanker.isLivePerformanceTrack(track) ||
                        MicroAiTextClassifier.isWinterHolidayTrack(track))
                ) {
                    return@filter false
                }
                if (checkQuality && hasMismatchedCollaboration(track, target.slot, map)) return@filter false
                true
            }
            if (usable.isEmpty()) continue

            val picked = selectTracksForArtist(
                usable = usable,
                perArtistLimit = perArtistLimitFor(target),
                context = selectionContext,
                profile = profile,
                trackStats = trackStats,
                nowMs = now,
                random = random,
            )
            for (track in picked) {
                val normId = normalizeCanonicalTrackId(track.id)
                val primaryKey = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
                val artistSongKey = ArtistTrackVersionSelector.artistBaseSongKey(track)
                if (seenIds.add(normId) && seenTaste.add(primaryKey)) {
                    if (artistSongKey.isNotEmpty()) seenArtistBaseSongs.add(artistSongKey)
                    candidates.add(target.originSeed to track)
                    if (track.id.startsWith("yt:")) ytTracks++ else ymTracks++
                }
            }
        }
        return AssembledCandidates(candidates, ymTracks, ytTracks)
    }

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
            val ymResult = fetchYandexTargets(map, needYandexFetch, tracksBySlot, needYouTubeCheck, now)
            networkFetches += ymResult.first
            ymResult.second?.let { lastError = it }
        }

        // Enrich Yandex-backed targets from local YM/library sources only (never mixing external video tracks).
        if (hasYandexAccessToken && localCatalog != null) {
            val ymEnrichTargets = targets.filter { target ->
                target.isDirectAnchor || (tracksBySlot[target.slot]?.size ?: 0) < TARGET_YM_POOL_PER_ARTIST
            }
            if (ymEnrichTargets.isNotEmpty()) {
                cacheHits += mergeLocalCatalogTracks(
                    targets = ymEnrichTargets,
                    localCatalog = localCatalog,
                    mode = mode,
                    hasYandexAccessToken = true,
                    allowYouTube = false,
                    tracksBySlot = tracksBySlot,
                )
            }
        }

        val missingAfterYm = needYouTubeCheck.filter { (tracksBySlot[it.slot]?.size ?: 0) < MIN_USABLE_TRACKS_PER_ARTIST }
        if (missingAfterYm.isNotEmpty() && localCatalog != null) {
            cacheHits += mergeLocalCatalogTracks(
                targets = missingAfterYm,
                localCatalog = localCatalog,
                mode = mode,
                hasYandexAccessToken = hasYandexAccessToken,
                allowYouTube = allowYouTube,
                tracksBySlot = tracksBySlot,
            )
        }

        val missingForYt = needYouTubeCheck.filter { (tracksBySlot[it.slot]?.size ?: 0) < MIN_USABLE_TRACKS_PER_ARTIST }
        if (allowYouTube && missingForYt.isNotEmpty()) {
            val ytRes = fetchYouTubeTargets(missingForYt, tracksBySlot, now)
            cacheHits += ytRes.cacheHits
            networkFetches += ytRes.networkFetches
            ytRes.lastError?.let { lastError = it }
        }

        if (localCatalog != null) {
            val stillMissing = targets.filter { (tracksBySlot[it.slot]?.size ?: 0) < MIN_USABLE_TRACKS_PER_ARTIST }
            if (stillMissing.isNotEmpty()) {
                mergeLocalCatalogTracks(
                    targets = stillMissing,
                    localCatalog = localCatalog,
                    mode = mode,
                    hasYandexAccessToken = hasYandexAccessToken,
                    allowYouTube = allowYouTube,
                    tracksBySlot = tracksBySlot,
                )
            }
        }

        return FetchedTargetTracks(tracksBySlot, cacheHits, networkFetches, lastError)
    }

    private suspend fun fetchYandexTargets(
        map: ArtistVectorMap?,
        needYandexFetch: List<CatalogTargetArtist>,
        tracksBySlot: MutableMap<Int, List<FullTrackInfo>>,
        needYouTubeCheck: MutableList<CatalogTargetArtist>,
        now: Long,
    ): Pair<Int, String?> {
        var lastError: String? = null
        val semaphore = Semaphore(YANDEX_FETCH_CONCURRENCY)
        val idLists = coroutineScope {
            needYandexFetch.map { target ->
                async(DispatcherIO) {
                    semaphore.withPermit {
                        try {
                            val idLimit = if (target.isDirectAnchor) YANDEX_IDS_PER_ANCHOR_ARTIST else YANDEX_IDS_PER_ARTIST
                            target to gateway.fetchYandexArtistTrackIds(target.ymArtistId).take(idLimit)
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
                ownerByNumericId.getOrPut(clean.substringBefore(':')) { ArrayList(1) }.add(target)
            }
        }

        if (allTrackIds.isNotEmpty()) {
            val grouped = HashMap<Long, MutableList<FullTrackInfo>>()
            for (chunk in allTrackIds.toList().chunked(YANDEX_DETAILS_BATCH_SIZE)) {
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
                    val owners = ownerByNumericId[track.id.substringBefore(':')] ?: continue
                    for (owner in owners) {
                        if (map != null && owner.slot >= 0 && hasMismatchedCollaboration(track, owner.slot, map)) continue
                        grouped.getOrPut(owner.ymArtistId) { ArrayList() }.add(track)
                    }
                }
            }
            for ((target, ids) in idLists) {
                if (ids.isEmpty()) continue
                val cacheLimit = if (target.isDirectAnchor) ANCHOR_TOP_TRACKS_CACHE_PER_ARTIST else TOP_TRACKS_CACHE_PER_ARTIST
                val tracks = grouped[target.ymArtistId].orEmpty()
                    .distinctBy { normalizeCanonicalTrackId(it.id) }
                    .take(cacheLimit)
                if (tracks.size >= MIN_USABLE_TRACKS_PER_ARTIST) {
                    putCachedYandex(target.ymArtistId, tracks, now)
                    tracksBySlot[target.slot] = tracks
                } else {
                    if (tracks.isNotEmpty()) tracksBySlot[target.slot] = tracks
                    markYandexUnavailable(target.ymArtistId, now)
                    needYouTubeCheck.add(target)
                }
            }
        }
        return needYandexFetch.size to lastError
    }

    private fun mergeLocalCatalogTracks(
        targets: List<CatalogTargetArtist>,
        localCatalog: LocalTrackCatalog,
        mode: OurWaveMode,
        hasYandexAccessToken: Boolean,
        allowYouTube: Boolean,
        tracksBySlot: MutableMap<Int, List<FullTrackInfo>>,
    ): Int {
        var hits = 0
        for (target in targets) {
            val maxForTarget = if (target.isDirectAnchor) ANCHOR_TOP_TRACKS_CACHE_PER_ARTIST else TOP_TRACKS_CACHE_PER_ARTIST
            val localTracks = localCatalog.tracksForArtistSlot(
                artistSlot = target.slot,
                mode = mode,
                preferYandex = hasYandexAccessToken,
                allowYandex = hasYandexAccessToken,
                allowYouTube = allowYouTube,
                maxTracks = maxForTarget,
            )
            if (localTracks.isNotEmpty()) {
                val existing = tracksBySlot[target.slot].orEmpty()
                tracksBySlot[target.slot] = (existing + localTracks)
                    .distinctBy { normalizeCanonicalTrackId(it.id) }
                    .take(maxForTarget)
                hits++
            }
        }
        return hits
    }

    private data class YouTubeFetchStats(
        val cacheHits: Int,
        val networkFetches: Int,
        val lastError: String?,
    )

    private suspend fun fetchYouTubeTargets(
        missingForYt: List<CatalogTargetArtist>,
        tracksBySlot: MutableMap<Int, List<FullTrackInfo>>,
        now: Long,
    ): YouTubeFetchStats {
        var cacheHits = 0
        var networkFetches = 0
        var lastError: String? = null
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
                if (ytCalls > 0 && interYtRequestDelayMs > 0L) delay(interYtRequestDelayMs)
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
        return YouTubeFetchStats(cacheHits, networkFetches, lastError)
    }

    private fun emptyCollectionResult(
        anchorOriginSeedKeys: Set<String> = emptySet(),
        failureReason: String? = null,
    ) = VectorCatalogCollectionResult(
        candidates = emptyList(),
        anchorOriginSeedKeys = anchorOriginSeedKeys,
        selectedArtists = emptyList(),
        yandexTrackCount = 0,
        youtubeTrackCount = 0,
        cacheHitArtists = 0,
        networkFetchedArtists = 0,
        failureReason = failureReason,
    )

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
        private const val ANCHOR_TOP_TRACKS_CACHE_PER_ARTIST = 28
        private const val YANDEX_IDS_PER_ARTIST = 16
        private const val YANDEX_IDS_PER_ANCHOR_ARTIST = 30
        private const val TARGET_YM_POOL_PER_ARTIST = 10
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
        private const val DEFAULT_PER_ARTIST_LIMIT = 2
        private const val LOCKED_ANCHOR_TRACK_LIMIT = 6

        internal fun hasHardFamilyConflict(candFam: Int, anchorFamilies: Set<Int>): Boolean =
            VectorTargetArtistSelector.hasHardFamilyConflict(candFam, anchorFamilies)

        internal fun hasMismatchedCollaboration(track: FullTrackInfo, targetSlot: Int, map: ArtistVectorMap): Boolean =
            VectorTargetArtistSelector.hasMismatchedCollaboration(track, targetSlot, map)

        internal fun artistMatchesCatalogTarget(
            track: FullTrackInfo,
            targetDisplayName: String,
            targetMatchKey: String,
        ): Boolean = VectorTargetArtistSelector.artistMatchesCatalogTarget(track, targetDisplayName, targetMatchKey)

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
            maxArtists: Int = VectorTargetArtistSelector.DEFAULT_TARGET_ARTISTS,
            tasteVector: FloatArray = FloatArray(0),
            tasteVectorEpoch: Int = 0,
            random: Random = Random.Default,
        ): SelectedArtistsPlan = VectorTargetArtistSelector.selectTargetArtists(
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
            preferYandexIds = preferYandexIds,
            requireYandexId = requireYandexId,
            maxArtists = maxArtists,
            tasteVector = tasteVector,
            tasteVectorEpoch = tasteVectorEpoch,
            random = random,
        )

        internal fun canonicalSongBaseKey(title: String): String =
            ArtistTrackVersionSelector.canonicalSongBaseKey(title)

        internal fun isAlternateEdition(track: FullTrackInfo): Boolean =
            ArtistTrackVersionSelector.isAlternateEdition(track)

        internal fun buildTrackSelectionContext(
            sessionMood: OurWaveSessionSnapshot,
            mode: OurWaveMode,
            anchorTrack: FullTrackInfo?,
            map: ArtistVectorMap,
        ): ArtistTrackSelectionContext = ArtistTrackVersionSelector.buildTrackSelectionContext(
            sessionMood = sessionMood,
            mode = mode,
            anchorTrack = anchorTrack,
            map = map,
        )

        internal fun selectTracksForArtist(
            usable: List<FullTrackInfo>,
            perArtistLimit: Int,
            context: ArtistTrackSelectionContext,
            profile: OurWaveTasteProfile,
            trackStats: TrackPlayStatsView?,
            nowMs: Long,
            random: Random,
        ): List<FullTrackInfo> = ArtistTrackVersionSelector.selectTracksForArtist(
            usable = usable,
            perArtistLimit = perArtistLimit,
            context = context,
            profile = profile,
            trackStats = trackStats,
            nowMs = nowMs,
            random = random,
        )

        internal fun clusterOriginKey(medoidSlot: Int): String =
            VectorTargetArtistSelector.clusterOriginKey(medoidSlot)

        internal fun parseMedoidSlotKey(key: String): Int? =
            VectorTargetArtistSelector.parseMedoidSlotKey(key)
    }
}
