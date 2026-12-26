package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.PROVIDER_YOUTUBE
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal data class RadioCollectionResult(
    val candidates: List<Pair<String, FullTrackInfo>>,
    val resolvedVideoIdsBySeedId: Map<String, String>,
    val failureReason: String? = null,
    val freshOriginKeys: Set<String> = emptySet(),
)

internal class OurWaveRadioCollector(
    private val repository: MusicRepository,
    private val likedTracksStore: LikedTracksStore,
    private val artistSimilarityStore: ArtistSimilarityStore? = null,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private data class CachedRadioEntry(
        val tracks: List<FullTrackInfo>,
        val cachedAtMs: Long,
    )

    private data class CachedSeedResolution(
        val videoId: String?,
        val cachedAtMs: Long,
    )

    private val radioCache = LinkedHashMap<String, CachedRadioEntry>()
    private val seedSearchCache = LinkedHashMap<String, CachedSeedResolution>()
    private var rateLimitedUntilMs: Long = 0L
    private var lastRateLimitReason: String? = null

    fun clearYouTubeFailureCaches() {
        rateLimitedUntilMs = 0L
        lastRateLimitReason = null
        seedSearchCache.entries.removeAll { it.value.videoId == null }
        radioCache.entries.removeAll { it.value.tracks.isEmpty() }
    }

    suspend fun collectYouTubeRadioCandidates(
        seedTracks: List<FullTrackInfo>,
        userLikesCyrillicRatio: Float = 0f,
        maxSeeds: Int = MAX_RADIO_SEEDS_PER_BATCH,
        limitPerSeed: Int = RADIO_FETCH_LIMIT,
        targetCandidates: Int = TARGET_RADIO_CANDIDATES,
        maxPerArtistPerSeed: Int = MAX_TRACKS_PER_ARTIST_PER_SEED,
    ): RadioCollectionResult {
        val now = nowMs()
        if (now < rateLimitedUntilMs) {
            return RadioCollectionResult(
                candidates = emptyList(),
                resolvedVideoIdsBySeedId = emptyMap(),
                failureReason = lastRateLimitReason ?: "YouTube Music временно ограничил запросы",
            )
        }

        val resolvedVideoIds = mutableListOf<String>()
        val resolvedBySeedId = LinkedHashMap<String, String>()
        val seedByVideoId = HashMap<String, FullTrackInfo>()
        val seenSeeds = HashSet<String>()
        var rateLimitFailure: String? = null
        var networkCallsMade = 0

        for (seed in seedTracks) {
            if (resolvedVideoIds.size >= maxSeeds) break
            val res = resolveSeedVideoId(seed, hasPriorNetworkCall = networkCallsMade > 0)
            if (res.madeNetworkCall) networkCallsMade++
            if (res.rateLimitReason != null) {
                rateLimitFailure = res.rateLimitReason
                break
            }
            val vid = res.videoId
            if (vid != null) {
                resolvedBySeedId[seed.id] = vid
                if (seenSeeds.add(vid)) {
                    resolvedVideoIds.add(vid)
                    seedByVideoId[vid] = seed
                }
            }
        }

        if (rateLimitFailure != null && resolvedVideoIds.isEmpty()) {
            return RadioCollectionResult(
                candidates = emptyList(),
                resolvedVideoIdsBySeedId = resolvedBySeedId,
                failureReason = rateLimitFailure,
            )
        }

        if (resolvedVideoIds.isEmpty()) {
            val coldStartTrack = withContext(DispatcherIO) {
                try {
                    if (networkCallsMade > 0) delay(INTER_REQUEST_DELAY_MS)
                    networkCallsMade++
                    repository.searchYouTubeTracks("electronic indie music", limit = 3).firstOrNull()?.toFullTrackInfo()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (isRateLimitError(e)) {
                        rateLimitFailure = recordRateLimit(e)
                    }
                    null
                }
            }
            coldStartTrack?.let { track ->
                extractYouTubeVideoId(track.id)?.let { vid ->
                    resolvedVideoIds.add(vid)
                    seedByVideoId[vid] = track
                }
            }
        }

        if (resolvedVideoIds.isEmpty()) {
            return RadioCollectionResult(
                candidates = emptyList(),
                resolvedVideoIdsBySeedId = resolvedBySeedId,
                failureReason = rateLimitFailure,
            )
        }

        val candidates = ArrayList<Pair<String, FullTrackInfo>>()
        val freshOrigins = HashSet<String>()
        var firstErrorReason: String? = rateLimitFailure
        var rateLimitError: Throwable? = null

        // Последовательные запросы с кэшем и ранним выходом: не шлём залп параллельных POST.
        for (vid in resolvedVideoIds) {
            val seedKey = "yt:$vid"
            val seedTrack = seedByVideoId[vid]
            val cached = getCachedRadio(vid)
            if (cached != null) {
                val cleanCached = OurWaveRanker.filterPoisonedRadioTracks(seedTrack, cached, userLikesCyrillicRatio)
                val cappedCached = if (maxPerArtistPerSeed < Int.MAX_VALUE) {
                    OurWaveRanker.capSameArtistPerSeed(cleanCached, maxPerArtist = maxPerArtistPerSeed)
                } else {
                    cleanCached
                }
                AppLogger.d(TAG, "Кэш YouTube Radio для $vid: ${cappedCached.size} треков")
                for (t in cappedCached.take(limitPerSeed)) candidates.add(seedKey to t)
                if (candidates.size >= targetCandidates) break
                continue
            }

            if (rateLimitError != null) continue

            if (networkCallsMade > 0) {
                delay(INTER_REQUEST_DELAY_MS)
            }
            networkCallsMade++

            val rawTracks = try {
                withContext(DispatcherIO) {
                    repository.getYouTubeRadioTracks(vid, limit = RADIO_FETCH_LIMIT)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Ошибка YouTube Radio для $vid: ${e.message}")
                val reason = formatRadioErrorReason(e)
                if (firstErrorReason == null) firstErrorReason = reason
                if (isRateLimitError(e)) {
                    rateLimitError = e
                }
                emptyList()
            }

            val tracks = OurWaveRanker.filterPoisonedRadioTracks(seedTrack, rawTracks, userLikesCyrillicRatio)
            if (tracks.isNotEmpty()) {
                putCachedRadio(vid, tracks)
                freshOrigins.add(seedKey)
                val capped = if (maxPerArtistPerSeed < Int.MAX_VALUE) {
                    OurWaveRanker.capSameArtistPerSeed(tracks, maxPerArtist = maxPerArtistPerSeed)
                } else {
                    tracks
                }
                for (t in capped.take(limitPerSeed)) candidates.add(seedKey to t)
                if (candidates.size >= targetCandidates) break
            }
        }

        if (candidates.isEmpty() && rateLimitError != null) {
            recordRateLimit(rateLimitError)
        }

        return RadioCollectionResult(
            candidates = candidates,
            resolvedVideoIdsBySeedId = resolvedBySeedId,
            failureReason = if (candidates.isEmpty()) firstErrorReason else null,
            freshOriginKeys = freshOrigins,
        )
    }

    private fun getCachedRadio(videoId: String): List<FullTrackInfo>? {
        val entry = radioCache[videoId] ?: return null
        if (nowMs() - entry.cachedAtMs > RADIO_CACHE_TTL_MS) {
            radioCache.remove(videoId)
            return null
        }
        return entry.tracks
    }

    private fun putCachedRadio(videoId: String, tracks: List<FullTrackInfo>) {
        if (radioCache.size >= RADIO_CACHE_MAX_SIZE && videoId !in radioCache) {
            val oldest = radioCache.keys.firstOrNull()
            if (oldest != null) radioCache.remove(oldest)
        }
        radioCache[videoId] = CachedRadioEntry(tracks = tracks, cachedAtMs = nowMs())
    }

    private fun isRateLimitError(error: Throwable): Boolean {
        val raw = error.message.orEmpty()
        return "403" in raw || "429" in raw
    }

    private fun recordRateLimit(error: Throwable): String {
        val reason = formatRadioErrorReason(error)
        rateLimitedUntilMs = nowMs() + RATE_LIMIT_COOLDOWN_MS
        lastRateLimitReason = reason
        return reason
    }

    private fun formatRadioErrorReason(error: Throwable): String {
        val raw = error.message?.trim().orEmpty()
        val lower = raw.lowercase()
        return when {
            "failed to connect" in lower || "connection refused" in lower ->
                "Не удалось подключиться к прокси или YouTube ($raw)"
            "403" in raw && "sorry" in lower ->
                "YouTube временно ограничил запросы с этого прокси (HTTP 403 Sorry)"
            "403" in raw -> "YouTube Music вернул HTTP 403 (ограничение сети или прокси)"
            "429" in raw -> "YouTube Music вернул HTTP 429 (слишком много запросов)"
            raw.isNotEmpty() -> raw
            else -> "YouTube Music недоступен (проверьте сеть или прокси)"
        }
    }

    suspend fun supplementYouTubeDiversity(
        seedTracks: List<FullTrackInfo>,
        existingArtists: Set<String>,
        cooledArtists: Set<String>,
    ): List<Pair<String, FullTrackInfo>> {
        if (nowMs() < rateLimitedUntilMs) return emptyList()
        val graph = artistSimilarityStore?.snapshotGraph() ?: return emptyList()
        if (graph.isEmpty()) return emptyList()
        val chosenArtists = LinkedHashSet<String>()
        for (seed in seedTracks) {
            val seedArtist = seed.artists.firstOrNull()?.name?.trim().orEmpty()
            if (seedArtist.isEmpty()) continue
            for (nbr in graph.topSimilarArtists(seedArtist, limit = 6, minWeight = 0.22f)) {
                val norm = normalizeTrackTastePart(nbr)
                if (norm.isNotEmpty() && norm !in existingArtists && norm !in cooledArtists) {
                    chosenArtists.add(nbr)
                    if (chosenArtists.size >= 3) break
                }
            }
            if (chosenArtists.size >= 3) break
        }
        if (chosenArtists.isEmpty()) return emptyList()

        val result = ArrayList<Pair<String, FullTrackInfo>>()
        var calls = 0
        for (artist in chosenArtists) {
            if (calls > 0) delay(INTER_REQUEST_DELAY_MS)
            calls++
            val found = try {
                withContext(DispatcherIO) {
                    repository.searchYouTubeTracks(artist, limit = 4).map { it.toFullTrackInfo() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (isRateLimitError(e)) break
                emptyList()
            }
            val originKey = "yt_sim:$artist"
            for (track in OurWaveRanker.capSameArtistPerSeed(found, maxPerArtist = 2).take(3)) {
                result.add(originKey to track)
            }
        }
        return result
    }

    fun recordRadioSimilarityEdges(
        seedTracks: List<FullTrackInfo>,
        radioResult: RadioCollectionResult,
        likes: List<LikedTrackEntry>,
    ) {
        val store = artistSimilarityStore ?: return
        if (radioResult.candidates.isEmpty() || radioResult.freshOriginKeys.isEmpty()) return

        val dominantFamilyByArtist = buildDominantGenreFamilyByArtist(likes)

        val seedArtistByOriginKey = HashMap<String, String>(seedTracks.size)
        for (seed in seedTracks) {
            val artist = seed.artists.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: continue
            val vid = radioResult.resolvedVideoIdsBySeedId[seed.id] ?: extractYouTubeVideoId(seed.id)
            if (vid != null) {
                seedArtistByOriginKey["yt:$vid"] = artist
            }
        }
        val candidatesByOrigin = HashMap<String, MutableList<String>>()
        for ((originKey, candidate) in radioResult.candidates) {
            if (originKey !in radioResult.freshOriginKeys) continue
            val candArtist = candidate.artists.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: continue
            candidatesByOrigin.getOrPut(originKey) { ArrayList() }.add(candArtist)
        }
        for ((originKey, candArtists) in candidatesByOrigin) {
            val seedArtist = seedArtistByOriginKey[originKey] ?: continue
            val seedFamily = dominantFamilyByArtist[normalizeGraphArtist(seedArtist)]
            store.recordRadioBatch(
                seedArtist = seedArtist,
                candidateArtists = candArtists,
                weightScaleForCandidate = if (seedFamily != null) {
                    { candNorm ->
                        val candFamily = dominantFamilyByArtist[candNorm]
                        if (candFamily != null && candFamily != seedFamily) 0.45f else 1f
                    }
                } else {
                    null
                },
            )
        }
    }

    private data class SeedResolutionOutcome(
        val videoId: String?,
        val madeNetworkCall: Boolean = false,
        val rateLimitReason: String? = null,
    )

    private suspend fun resolveSeedVideoId(
        seed: FullTrackInfo,
        hasPriorNetworkCall: Boolean,
    ): SeedResolutionOutcome {
        extractYouTubeVideoId(seed.id)?.let { return SeedResolutionOutcome(it) }
        seed.realId?.let(::extractYouTubeVideoId)?.let { return SeedResolutionOutcome(it) }

        val artists = seed.artists.map { it.name }
        val existingEntry = likedTracksStore.findEntry(
            trackId = seed.id,
            realId = seed.realId,
            title = seed.title,
            artist = artists.joinToString(", "),
            artists = artists,
            version = seed.version,
        )
        existingEntry?.sourceIds?.get(PROVIDER_YOUTUBE)?.takeIf { it.isNotBlank() }?.let {
            return SeedResolutionOutcome(it)
        }

        val artistPrefix = artists.firstOrNull()?.takeIf { it.isNotBlank() }?.let { "$it " }.orEmpty()
        val query = "$artistPrefix${seed.title}".trim()
        if (query.isBlank()) return SeedResolutionOutcome(null)

        val cacheKey = query.lowercase()
        val cached = seedSearchCache[cacheKey]
        if (cached != null) {
            if (nowMs() - cached.cachedAtMs <= SEED_SEARCH_CACHE_TTL_MS) {
                return SeedResolutionOutcome(cached.videoId)
            }
            seedSearchCache.remove(cacheKey)
        }

        if (hasPriorNetworkCall) {
            delay(INTER_REQUEST_DELAY_MS)
        }

        var rateLimitReason: String? = null
        val match = withContext(DispatcherIO) {
            try {
                repository.searchYouTubeTracks(query, limit = 3).firstOrNull()?.toFullTrackInfo()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (isRateLimitError(e)) {
                    rateLimitReason = recordRateLimit(e)
                }
                null
            }
        }
        if (rateLimitReason != null) {
            return SeedResolutionOutcome(null, madeNetworkCall = true, rateLimitReason = rateLimitReason)
        }

        val vid = match?.id?.let(::extractYouTubeVideoId)
        if (seedSearchCache.size >= SEED_SEARCH_CACHE_MAX_SIZE && cacheKey !in seedSearchCache) {
            val oldest = seedSearchCache.keys.firstOrNull()
            if (oldest != null) seedSearchCache.remove(oldest)
        }
        seedSearchCache[cacheKey] = CachedSeedResolution(videoId = vid, cachedAtMs = nowMs())

        if (vid != null && existingEntry != null) {
            likedTracksStore.linkProviderIdsIfMatched(seed.copy(id = match.id))
        }
        return SeedResolutionOutcome(vid, madeNetworkCall = true)
    }


    companion object {
        private const val TAG = "OurWaveRadio"
        private const val RADIO_CACHE_TTL_MS = 20 * 60_000L
        private const val RADIO_CACHE_MAX_SIZE = 64
        private const val SEED_SEARCH_CACHE_TTL_MS = 30 * 60_000L
        private const val SEED_SEARCH_CACHE_MAX_SIZE = 128
        const val MAX_RADIO_SEEDS_PER_BATCH = 3
        const val EXPLORE_RADIO_SEEDS_PER_BATCH = 4
        const val RADIO_FETCH_LIMIT = 18
        const val EXPLORE_CANDIDATES_PER_SEED = 10
        const val TARGET_RADIO_CANDIDATES = 28
        const val EXPLORE_TARGET_RADIO_CANDIDATES = 36
        const val MIN_HEALTHY_YT_UNIQUE_ARTISTS = 6
        const val MAX_TRACKS_PER_ARTIST_PER_SEED = 3
        private const val INTER_REQUEST_DELAY_MS = 250L
        private const val RATE_LIMIT_COOLDOWN_MS = 60_000L
    }
}
