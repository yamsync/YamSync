package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.PROVIDER_YOUTUBE
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlin.random.Random

enum class OurWaveMode {
    PERSONAL,
    DISCOVER,
    OFFLINE,
    TRACK,
}

object OurWaveSeeds {
    const val PREFIX = "our:"
    const val PERSONAL = "our:personal"
    const val DISCOVER = "our:discover"
    const val OFFLINE = "our:offline"
    const val TRACK_PREFIX = "our:track:"

    val PRESETS: List<ThematicWavePreset> = listOf(
        ThematicWavePreset("Наша Волна", listOf(PERSONAL), "По лайкам, истории и библиотеке"),
        ThematicWavePreset("Открытия", listOf(DISCOVER), "Свежие похожие треки без повторов"),
        ThematicWavePreset("Офлайн-волна", listOf(OFFLINE), "Умный поток с диска без интернета"),
    )

    fun isOurWaveSeeds(seeds: List<String>): Boolean =
        seeds.any { it.startsWith(PREFIX) }

    fun trackSeed(trackId: String): String = "$TRACK_PREFIX$trackId"

    fun extractAnchorTrackId(seeds: List<String>): String? =
        seeds.firstOrNull { it.startsWith(TRACK_PREFIX) }?.removePrefix(TRACK_PREFIX)?.takeIf { it.isNotBlank() }

    fun modeForSeeds(seeds: List<String>): OurWaveMode {
        val first = seeds.firstOrNull { it.startsWith(PREFIX) }.orEmpty()
        return when {
            first == OFFLINE -> OurWaveMode.OFFLINE
            first == DISCOVER -> OurWaveMode.DISCOVER
            first.startsWith(TRACK_PREFIX) -> OurWaveMode.TRACK
            else -> OurWaveMode.PERSONAL
        }
    }
}

internal data class OurWaveTasteProfile(
    val artistWeights: Map<String, Float>,
    val genreWeights: Map<String, Float>,
    val likedKeys: Set<String>,
)

internal object OurWaveRanker {

    fun buildTasteProfile(
        likes: List<LikedTrackEntry>,
        implicitArtistScores: Map<String, Float>,
        nowMs: Long,
    ): OurWaveTasteProfile {
        val artistWeights = HashMap<String, Float>()
        val genreWeights = HashMap<String, Float>()
        val likedKeys = HashSet<String>(likes.size * 2)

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

        for ((artist, score) in implicitArtistScores) {
            if (artist.isNotBlank()) {
                artistWeights[artist] = (artistWeights[artist] ?: 0f) + score
            }
        }

        return OurWaveTasteProfile(
            artistWeights = artistWeights,
            genreWeights = genreWeights,
            likedKeys = likedKeys,
        )
    }

    fun selectDiverseSeeds(
        likes: List<LikedTrackEntry>,
        historyFallback: List<FullTrackInfo>,
        maxSeeds: Int = 3,
        nowMs: Long,
        random: Random = Random.Default,
    ): List<FullTrackInfo> {
        val pool = if (likes.isNotEmpty()) {
            likes.map { entry ->
                val ageDays = ((nowMs - entry.likedAt).coerceAtLeast(0L) / 86_400_000f)
                val baseWeight = if (entry.likedAt > 0L) 1f / (1f + ageDays / 30f) else 0.5f
                entry to (baseWeight + random.nextFloat() * 0.85f)
            }
                .sortedByDescending { it.second }
                .map { it.first.toPlaybackTrackInfo() }
        } else {
            historyFallback.shuffled(random)
        }

        val chosen = mutableListOf<FullTrackInfo>()
        val usedArtists = HashSet<String>()
        for (track in pool) {
            if (chosen.size >= maxSeeds) break
            val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            if (primaryArtist.isBlank() || usedArtists.add(primaryArtist)) {
                chosen.add(track)
            }
        }
        if (chosen.size < maxSeeds) {
            for (track in pool) {
                if (chosen.size >= maxSeeds) break
                if (chosen.none { it.id == track.id }) {
                    chosen.add(track)
                }
            }
        }
        return chosen
    }

    /**
     * Ранжирует кандидатов по профилю вкуса и применяет анти-кластеризацию,
     * чтобы треки одного артиста не шли подряд.
     */
    fun rankAndDiversify(
        candidates: List<FullTrackInfo>,
        profile: OurWaveTasteProfile,
        mode: OurWaveMode,
        limit: Int,
        recentArtistNames: List<String> = emptyList(),
        random: Random = Random.Default,
    ): List<FullTrackInfo> {
        if (candidates.isEmpty() || limit <= 0) return emptyList()

        val scored = candidates.map { track ->
            val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            val artistScore = profile.artistWeights[primaryArtist] ?: 0f
            val genreScore = track.albums.firstOrNull()?.genre
                ?.let(::normalizeTrackTastePart)
                ?.let { profile.genreWeights[it] ?: 0f }
                ?: 0f
            val tasteKeys = trackTasteKeys(track)
            val isLiked = tasteKeys.any { it in profile.likedKeys }
            val modeAdjustment = when (mode) {
                OurWaveMode.DISCOVER -> if (isLiked) -3.5f else 0.6f
                OurWaveMode.OFFLINE -> if (isLiked) 1.4f else 0.2f
                OurWaveMode.PERSONAL -> if (isLiked) 0.5f else 0.35f
                OurWaveMode.TRACK -> 0.2f
            }
            val jitter = random.nextFloat() * 0.45f
            val baseScore = artistScore * 0.8f + genreScore * 0.4f + modeAdjustment + jitter
            Triple(track, primaryArtist, baseScore)
        }.toMutableList()

        val selected = ArrayList<FullTrackInfo>(minOf(limit, scored.size))
        val recentWindow = ArrayDeque<String>()
        for (name in recentArtistNames.takeLast(ARTIST_WINDOW)) {
            val norm = normalizeTrackTastePart(name)
            if (norm.isNotEmpty()) recentWindow.addLast(norm)
        }

        while (selected.size < limit && scored.isNotEmpty()) {
            var bestIdx = 0
            var bestEffectiveScore = Float.NEGATIVE_INFINITY
            for (i in scored.indices) {
                val (_, artist, base) = scored[i]
                val occurrences = if (artist.isEmpty()) 0 else recentWindow.count { it == artist }
                val penalty = occurrences * 3.2f
                val effective = base - penalty
                if (effective > bestEffectiveScore) {
                    bestEffectiveScore = effective
                    bestIdx = i
                }
            }
            val (pickedTrack, pickedArtist, _) = scored.removeAt(bestIdx)
            selected.add(pickedTrack)
            if (pickedArtist.isNotEmpty()) {
                if (recentWindow.size >= ARTIST_WINDOW) recentWindow.removeFirst()
                recentWindow.addLast(pickedArtist)
            }
        }
        return selected
    }

    fun trackTasteKeys(track: FullTrackInfo): List<String> {
        val artists = track.artists.map { it.name }
        return buildTrackTasteLookupKeys(artists.joinToString(", "), track.title, artists, track.version)
    }

    private const val ARTIST_WINDOW = 5
}

class OurWaveEngine internal constructor(
    private val repository: MusicRepository,
    private val likedTracksStore: LikedTracksStore,
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val getDownloadedTracks: suspend () -> List<FullTrackInfo>,
    private val isTrackDisliked: (FullTrackInfo) -> Boolean,
    private val shouldSkipTrack: (FullTrackInfo) -> Boolean,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    suspend fun generateBatch(
        seeds: List<String>,
        anchorTrack: FullTrackInfo? = null,
        excludedIds: Set<String> = emptySet(),
        recentPastTracks: List<FullTrackInfo> = emptyList(),
        batchSize: Int = 18,
    ): List<FullTrackInfo> {
        likedTracksStore.awaitLoaded()
        recentPlaybackHistory.awaitLoaded()

        val mode = OurWaveSeeds.modeForSeeds(seeds)
        val now = nowMs()
        val likes = likedTracksStore.allEntriesSortedNewestFirst()
        val implicitScores = recentPlaybackHistory.artistImplicitScores(currentNowMs = now)
        val profile = OurWaveRanker.buildTasteProfile(likes, implicitScores, now)
        val downloaded = withContext(DispatcherIO) {
            try {
                getDownloadedTracks()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось просканировать офлайн-библиотеку: ${e.message}")
                emptyList()
            }
        }
        val excludedNormalized = excludedIds.mapTo(HashSet()) { normalizeCanonicalTrackId(it) }
        val excludedTasteKeys = HashSet<String>(recentPastTracks.size * 2)
        for (past in recentPastTracks) {
            excludedNormalized.add(normalizeCanonicalTrackId(past.id))
            excludedTasteKeys.addAll(OurWaveRanker.trackTasteKeys(past))
        }

        if (mode == OurWaveMode.OFFLINE) {
            val filtered = filterCandidates(downloaded, excludedNormalized, excludedTasteKeys)
            val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }
            return OurWaveRanker.rankAndDiversify(filtered, profile, mode, batchSize, recentArtists)
        }

        val seedTracks = when (mode) {
            OurWaveMode.TRACK -> listOfNotNull(anchorTrack)
            else -> {
                val historyTracks = recentPlaybackHistory.toUniqueTracksNewestFirst()
                val diverse = OurWaveRanker.selectDiverseSeeds(likes, historyTracks, maxSeeds = 3, nowMs = now)
                diverse.ifEmpty {
                    downloaded.shuffled().take(2)
                }
            }
        }

        val onlineCandidates = collectYouTubeRadioCandidates(seedTracks)
        val combinedPool = LinkedHashMap<String, FullTrackInfo>()
        val seenIds = HashSet<String>()

        fun addCandidate(track: FullTrackInfo) {
            val normId = normalizeCanonicalTrackId(track.id)
            if (!seenIds.add(normId)) return
            val tasteKey = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
            if (!combinedPool.containsKey(tasteKey)) {
                combinedPool[tasteKey] = track
            }
        }

        for (candidate in onlineCandidates) {
            addCandidate(candidate)
        }

        if (mode == OurWaveMode.PERSONAL) {
            val familiarLimit = (batchSize / 4).coerceAtLeast(3)
            val familiarPool = (likes.map { it.toPlaybackTrackInfo() } + downloaded).shuffled()
            var addedFamiliar = 0
            for (fam in familiarPool) {
                if (addedFamiliar >= familiarLimit) break
                if (fam.id.startsWith("liked:")) continue
                if (normalizeCanonicalTrackId(fam.id) !in excludedNormalized &&
                    !isTrackDisliked(fam) && !shouldSkipTrack(fam) && !isRecentRepeat(fam)
                ) {
                    addCandidate(fam)
                    addedFamiliar++
                }
            }
        }

        // Если сеть недоступна — мягко откатываемся на офлайн-треки с диска.
        if (combinedPool.isEmpty() && downloaded.isNotEmpty()) {
            for (track in downloaded) {
                addCandidate(track)
            }
        }

        val filtered = filterCandidates(combinedPool.values.toList(), excludedNormalized, excludedTasteKeys)
        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }
        return OurWaveRanker.rankAndDiversify(filtered, profile, mode, batchSize, recentArtists)
    }

    private suspend fun collectYouTubeRadioCandidates(seedTracks: List<FullTrackInfo>): List<FullTrackInfo> {
        val resolvedVideoIds = mutableListOf<String>()
        val seenSeeds = HashSet<String>()

        for (seed in seedTracks) {
            val vid = resolveSeedVideoId(seed)
            if (vid != null && seenSeeds.add(vid)) {
                resolvedVideoIds.add(vid)
            }
        }

        if (resolvedVideoIds.isEmpty()) {
            val coldStartTrack = withContext(DispatcherIO) {
                try {
                    repository.searchYouTubeTracks("electronic indie music", limit = 3).firstOrNull()?.toFullTrackInfo()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
            coldStartTrack?.let { extractYouTubeVideoId(it.id) }?.let { resolvedVideoIds.add(it) }
        }

        if (resolvedVideoIds.isEmpty()) return emptyList()

        return coroutineScope {
            resolvedVideoIds.map { vid ->
                async(DispatcherIO) {
                    try {
                        repository.getYouTubeRadioTracks(vid, limit = 25)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.w(TAG, "Ошибка YouTube Radio для $vid: ${e.message}")
                        emptyList()
                    }
                }
            }.flatMap { it.await() }
        }
    }

    private suspend fun resolveSeedVideoId(seed: FullTrackInfo): String? {
        extractYouTubeVideoId(seed.id)?.let { return it }
        seed.realId?.let(::extractYouTubeVideoId)?.let { return it }

        val artists = seed.artists.map { it.name }
        val existingEntry = likedTracksStore.findEntry(
            trackId = seed.id,
            realId = seed.realId,
            title = seed.title,
            artist = artists.joinToString(", "),
            artists = artists,
            version = seed.version,
        )
        existingEntry?.sourceIds?.get(PROVIDER_YOUTUBE)?.takeIf { it.isNotBlank() }?.let { return it }

        val artistPrefix = artists.firstOrNull()?.takeIf { it.isNotBlank() }?.let { "$it " }.orEmpty()
        val query = "$artistPrefix${seed.title}".trim()
        if (query.isBlank()) return null

        val match = withContext(DispatcherIO) {
            try {
                repository.searchYouTubeTracks(query, limit = 3).firstOrNull()?.toFullTrackInfo()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        } ?: return null

        val vid = extractYouTubeVideoId(match.id) ?: return null
        if (existingEntry != null) {
            likedTracksStore.linkProviderIdsIfMatched(seed.copy(id = match.id))
        }
        return vid
    }

    private fun filterCandidates(
        candidates: List<FullTrackInfo>,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
    ): List<FullTrackInfo> {
        val deduped = ArrayList<FullTrackInfo>(candidates.size)
        val seenIds = HashSet<String>(candidates.size)
        val seenTaste = HashSet<String>(candidates.size)
        for (track in candidates) {
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isBlank() || normId in excludedNormalizedIds) continue
            val keys = OurWaveRanker.trackTasteKeys(track)
            if (keys.any { it in excludedTasteKeys }) continue
            if (isTrackDisliked(track) || shouldSkipTrack(track) || isRecentRepeat(track)) continue
            if (!seenIds.add(normId)) continue
            val primaryKey = keys.firstOrNull() ?: normId
            if (!seenTaste.add(primaryKey)) continue
            deduped.add(track)
        }
        return deduped
    }

    companion object {
        private const val TAG = "OurWaveEngine"
    }
}
