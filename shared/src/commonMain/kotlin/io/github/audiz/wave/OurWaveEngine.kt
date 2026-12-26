package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.generateRandomSessionToken
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.synchronized
import io.github.audiz.external.extractSoundCloudTrackId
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
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.TrackPlayStatEntry
import io.github.audiz.player.TrackPlayStatsStore
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.ai.AiTimelineEntry
import io.github.audiz.wave.ai.AiWaveCoordinator
import io.github.audiz.wave.ai.AiWaveSessionContext
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.ExploreHookQuotaSelector
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.LocalTrackCatalog
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.MicroAiRanker
import io.github.audiz.wave.microai.MicroAiRankingContext
import io.github.audiz.wave.microai.MicroAiWeightSpec
import io.github.audiz.wave.microai.OfflineWaveEngine32d
import io.github.audiz.wave.microai.RepositoryArtistCatalogGateway
import io.github.audiz.wave.microai.SeedCatalog
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.microai.TeamDraftInterleaver
import io.github.audiz.wave.microai.Vector32dBreakdown
import io.github.audiz.wave.microai.WaveHookSource
import io.github.audiz.wave.microai.Vector32dScoringContext
import io.github.audiz.wave.microai.VectorCatalogPoolCollector
import io.github.audiz.wave.microai.WavePoolArm
import io.github.audiz.wave.microai.WaveRankerExperimentMode
import io.github.audiz.wave.microai.WaveSwitchbackController
import io.github.audiz.wave.remote.ExcludeBloomEncoder
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteAnchorTrack
import io.github.audiz.wave.remote.RemoteNextFilters
import io.github.audiz.wave.remote.RemoteNextRequest
import io.github.audiz.wave.remote.RemoteTasteArtist
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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

    fun aiSeed(slug: String): String = "$AI_PREFIX$slug"

    fun extractAnchorTrackId(seeds: List<String>): String? =
        seeds.firstOrNull { it.startsWith(TRACK_PREFIX) }?.removePrefix(TRACK_PREFIX)?.takeIf { it.isNotBlank() }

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
        random: Random = Random.Default,
    ): RankedWaveResult {
        if (candidates.isEmpty() || limit <= 0) return RankedWaveResult(emptyList(), emptyList())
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
            val jitter = random.nextFloat() * 0.65f
            val baseScore = artistContribution + genreContribution + moodBreakdown.total + modeAdjustment +
                freshnessAdjustment + sessionCooldown + jitter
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
        random: Random = Random.Default,
    ): RankedWaveResult {
        if (candidates.isEmpty() || limit <= 0) return RankedWaveResult(emptyList(), emptyList())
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
            val jitter = random.nextFloat() * 0.45f
            val c = breakdown.contributions
            val vecPos = c[MicroAiWeightSpec.IDX_COS_ACTIVE] + c[MicroAiWeightSpec.IDX_BEST_CLUSTER_SIM]
            val vecRep = c[MicroAiWeightSpec.IDX_REPULSION_TWIN] + c[MicroAiWeightSpec.IDX_REPULSION_SUBGENRE]
            val vecMeta = c[MicroAiWeightSpec.IDX_ERA_PROXIMITY] +
                c[MicroAiWeightSpec.IDX_SCRIPT_COMFORT] +
                c[MicroAiWeightSpec.IDX_TIME_OF_DAY_AFFINITY] +
                breakdown.seasonalAdj
            RankedCandidate(
                track = track,
                primaryArtist = primaryArtist,
                originSeed = originSeed,
                isFamiliar = isLiked,
                baseScore = breakdown.logit,
                vecScore = breakdown.logit + jitter,
                artistW = c[MicroAiWeightSpec.IDX_ARTIST_AFFINITY],
                genreW = c[MicroAiWeightSpec.IDX_FAMILY_MATCH],
                moodW = c[MicroAiWeightSpec.IDX_ANCHOR_ORIGIN],
                graphPos = c[MicroAiWeightSpec.IDX_DIRECT_GRAPH_POS],
                graphCool = c[MicroAiWeightSpec.IDX_DISLIKE_SIM],
                modeW = c[MicroAiWeightSpec.IDX_IS_FAMILIAR_LIKE],
                freshW = c[MicroAiWeightSpec.IDX_TRACK_FRESHNESS],
                cooldownW = c[MicroAiWeightSpec.IDX_SESSION_COOLDOWN],
                vecW = breakdown.logit,
                vecPos = vecPos,
                vecRep = vecRep,
                vecMeta = vecMeta,
                jitter = jitter,
                isHook = isLiked || explicitHookSource != null,
                hookSource = resolvedHookSource,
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
            var bestFallbackRawBase = Float.NEGATIVE_INFINITY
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
                if (isAdjacentSameArtist) {
                    if (fallbackScore > bestAdjacentFallbackScore) {
                        bestAdjacentFallbackScore = fallbackScore
                        bestAdjacentFallbackIdx = i
                    }
                } else {
                    fallbackEligible?.add(i to fallbackScore)
                    if (fallbackScore > bestFallbackScore) {
                        bestFallbackScore = fallbackScore
                        bestFallbackRawBase = effectiveBase
                        bestFallbackIdx = i
                    }
                }
            }

            // Avoid letting weak off-vibe tracks jump ahead of much stronger non-adjacent candidates.
            val preferStrongFallback = bestStrictIdx >= 0 &&
                bestFallbackIdx >= 0 &&
                bestStrictScore < 1.25f &&
                bestFallbackRawBase >= bestStrictScore + 2.0f
            val greedyIdx = when {
                preferStrongFallback -> bestFallbackIdx
                bestStrictIdx >= 0 -> bestStrictIdx
                bestFallbackIdx >= 0 -> bestFallbackIdx
                pickedList.isEmpty() && bestAdjacentFallbackIdx >= 0 -> bestAdjacentFallbackIdx
                else -> break
            }

            var chosenIdx = greedyIdx
            var propensity = 1f
            var explored = false
            if (canExplore) {
                val activePool = when {
                    !preferStrongFallback && bestStrictIdx >= 0 -> strictEligible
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

data class OurWaveBatchResult internal constructor(
    val tracks: List<FullTrackInfo>,
    val trackOriginSeeds: Map<String, String> = emptyMap(),
    val effectiveSource: WaveEngineSource = WaveEngineSource.OUR_YOUTUBE,
    val isFallback: Boolean = false,
    val fallbackReason: String? = null,
    val exploredClusterKeys: Set<String> = emptySet(),
    val totalAvailableClusters: Int = 0,
    val batchId: String? = null,
    internal val traceItemsByTrackId: Map<String, WaveScoreTraceItem> = emptyMap(),
    val switchbackExp: String? = null,
    val switchbackArm: String? = null,
    val switchbackBlockId: String? = null,
    val anchorOriginSeedKeys: Set<String> = emptySet(),
)

class OurWaveEngine internal constructor(
    private val repository: MusicRepository,
    private val likedTracksStore: LikedTracksStore,
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val getDownloadedTracks: suspend () -> List<FullTrackInfo>,
    private val isTrackDisliked: (FullTrackInfo) -> Boolean,
    private val shouldSkipTrack: (FullTrackInfo) -> Boolean,
    private val isRecentRepeat: (FullTrackInfo) -> Boolean,
    private val awaitHiddenStoreLoaded: suspend () -> Unit = {},
    private val artistSimilarityStore: ArtistSimilarityStore? = null,
    private val getLocalPlaylists: () -> List<LocalPlaylist> = { emptyList() },
    private val checkYouTubeAvailable: suspend () -> Boolean = { true },
    private val isFallbackSourcesEnabled: () -> Boolean = { false },
    private val isSoundCloudWaveEnabled: () -> Boolean = { false },
    private val traceLogger: OurWaveTraceLogger? = null,
    private val trackPlayStatsStore: TrackPlayStatsStore? = null,
    private val aiWaveCoordinator: AiWaveCoordinator? = null,
    private val getArtistVectorMap: () -> ArtistVectorMap? = { null },
    private val getSeedCatalog: () -> SeedCatalog? = { null },
    private val deadTrackIdsStore: DeadTrackIdsStore? = null,
    private val tasteModelStore: TasteModelStore? = null,
    private val getSessionRepulsionRing: () -> SessionRepulsionRing? = { null },
    private val getLikedTracksVersion: () -> Long = { -1L },
    private val getHiddenArtistsVersion: () -> Long = { -1L },
    private val getHiddenArtists: () -> Set<String> = { emptySet() },
    private val getAiFilterMode: () -> AiFilterMode = { AiFilterMode.LABELS },
    private val hasYandexAccessToken: () -> Boolean = { repository.getAccessToken().isNotBlank() },
    private val switchbackController: WaveSwitchbackController? = null,
    private val remoteWaveCoordinator: RemoteWaveCoordinator? = null,
    private val getAllowedAiArtistIds: () -> List<Int> = { emptyList() },
    private val catalogGateway: ArtistCatalogGateway = RepositoryArtistCatalogGateway(repository),
    private val rankerExperimentMode: () -> WaveRankerExperimentMode = { WaveRankerExperimentMode.TEAM_DRAFT_INTERLEAVING },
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

    private val vectorCatalogCollector = VectorCatalogPoolCollector(
        gateway = catalogGateway,
        nowMs = nowMs,
    )
    private val radioCache = LinkedHashMap<String, CachedRadioEntry>()
    private val deezerRadioCache = LinkedHashMap<String, CachedRadioEntry>()
    private val soundCloudRadioCache = LinkedHashMap<String, CachedRadioEntry>()
    private val soundCloudSeedCache = LinkedHashMap<String, CachedSeedResolution>()
    private val seedSearchCache = LinkedHashMap<String, CachedSeedResolution>()
    private val hookHistoryLock = Any()
    private val recentShownHookIds = LinkedHashSet<String>()
    private var rateLimitedUntilMs: Long = 0L
    private var lastRateLimitReason: String? = null

    fun clearYouTubeFailureCaches() {
        rateLimitedUntilMs = 0L
        lastRateLimitReason = null
        seedSearchCache.entries.removeAll { it.value.videoId == null }
        radioCache.entries.removeAll { it.value.tracks.isEmpty() }
        vectorCatalogCollector.clearFailureCaches()
    }

    suspend fun generateBatch(
        seeds: List<String>,
        anchorTrack: FullTrackInfo? = null,
        excludedIds: Set<String> = emptySet(),
        recentPastTracks: List<FullTrackInfo> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        batchSize: Int = 18,
    ): List<FullTrackInfo> = generateBatchWithMeta(
        seeds = seeds,
        anchorTrack = anchorTrack,
        excludedIds = excludedIds,
        recentPastTracks = recentPastTracks,
        sessionMood = sessionMood,
        batchSize = batchSize,
    ).tracks

    suspend fun generateBatchWithMeta(
        seeds: List<String>,
        anchorTrack: FullTrackInfo? = null,
        excludedIds: Set<String> = emptySet(),
        recentPastTracks: List<FullTrackInfo> = emptyList(),
        sessionMood: OurWaveSessionSnapshot = OurWaveSessionSnapshot.EMPTY,
        allowCalibrationAnchor: Boolean = false,
        batchSize: Int = 18,
        aiContext: AiWaveSessionContext? = null,
        aiRecoverySeeds: List<FullTrackInfo> = emptyList(),
        recentOutcomeTimeline: List<AiTimelineEntry> = emptyList(),
        isBackgroundPrefetch: Boolean = false,
    ): OurWaveBatchResult {
        likedTracksStore.awaitLoaded()
        recentPlaybackHistory.awaitLoaded()
        awaitHiddenStoreLoaded()
        artistSimilarityStore?.awaitLoaded()
        trackPlayStatsStore?.awaitLoaded()

        val mode = OurWaveSeeds.modeForSeeds(seeds)
        val now = nowMs()
        val statsView = trackPlayStatsStore?.snapshot() ?: TrackPlayStatsView.EMPTY
        val fatiguedKeys = statsView.fatiguedKeys(now)
        val softLikedEntries = statsView.softLikedEntries(minCompletions = 2)
        val likes = likedTracksStore.allEntriesSortedNewestFirst()
        val implicitScores = recentPlaybackHistory.artistImplicitScores(
            currentNowMs = now,
            fatiguedTrackKeys = fatiguedKeys,
        )
        val recentHighSkipArtists = recentPlaybackHistory.artistRecentSkipRatios(
            currentNowMs = now,
            fatiguedTrackKeys = fatiguedKeys,
        )
        val profile = OurWaveRanker.buildTasteProfile(
            likes = likes,
            implicitArtistScores = implicitScores,
            nowMs = now,
            softLikedEntries = softLikedEntries,
            recentHighSkipArtists = recentHighSkipArtists,
        )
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
            return generateOfflineBatch(
                downloaded = downloaded,
                likes = likes,
                profile = profile,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                batchSize = batchSize,
                now = now,
            )
        }

        val effectiveSessionMood = if (aiContext != null) {
            val aiAvoid = aiContext.plan.avoidGenres.map(::normalizeTrackTastePart).filter { it.isNotEmpty() }.toSet()
            val aiPrefer = aiContext.plan.preferGenres.map(::normalizeTrackTastePart).filter { it.isNotEmpty() }.toSet()
            sessionMood.copy(
                cooledGenres = sessionMood.cooledGenres + aiAvoid,
                lockedGenres = sessionMood.lockedGenres + aiPrefer,
            )
        } else {
            sessionMood
        }

        val (userLikesCyrillicRatio, userLikesOtherScriptRatio) = OurWaveRanker.computeScriptRatios(likes)
        val isExploringRotation = effectiveSessionMood.phase == WaveMoodPhase.EXPLORING &&
            mode != OurWaveMode.TRACK &&
            mode != OurWaveMode.AI_PROMPT &&
            aiRecoverySeeds.isEmpty()

        val seedTracks = when {
            aiRecoverySeeds.isNotEmpty() -> {
                aiRecoverySeeds.take(5)
            }
            mode == OurWaveMode.TRACK -> listOfNotNull(anchorTrack)
            mode == OurWaveMode.AI_PROMPT && aiContext != null && aiContext.resolvedSeeds.isNotEmpty() -> {
                val baseAiSeeds = aiContext.resolvedSeeds
                val liveAnchors = if (effectiveSessionMood.phase == WaveMoodPhase.LOCKED) {
                    effectiveSessionMood.positiveAnchors.take(2)
                } else {
                    emptyList()
                }
                (liveAnchors + baseAiSeeds).distinctBy { normalizeCanonicalTrackId(it.id) }.take(5)
            }
            mode == OurWaveMode.AI_PROMPT && anchorTrack != null -> {
                // Если AI-сессия восстановилась без сохранённого контекста (старый формат),
                // держимся за восстановленный якорный трек вместо сваливания в общую персональную волну.
                listOf(anchorTrack)
            }
            else -> {
                val historyTracks = recentPlaybackHistory.toUniqueTracksNewestFirst(onlyMeaningfulListens = true)
                val avoidArtists = recentPastTracks
                    .takeLast(12)
                    .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                    .filterTo(HashSet()) { it.isNotEmpty() }
                    .apply { addAll(sessionMood.cooledArtists) }

                val softLikeSeeds = softLikedEntries
                    .filter { it.completedCount >= 3 && it.key !in profile.likedKeys && it.trackId.isNotBlank() && !it.trackId.startsWith("liked:") }
                    .map { it.toFullTrackInfo() }
                    .filterNot { isTrackDisliked(it) }
                val similarityGraph = artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY

                val lockedAnchors = if (sessionMood.phase != WaveMoodPhase.EXPLORING) {
                    sessionMood.positiveAnchors.ifEmpty { sessionMood.softAttentionAnchors.take(2) }
                } else {
                    emptyList()
                }
                val moodSeeds = if (lockedAnchors.isNotEmpty()) {
                    val anchors = lockedAnchors.take(3)
                    val anchorIds = anchors.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
                    val primaryAnchorArtists = anchors
                        .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart) }
                        .filterTo(HashSet()) { it.isNotEmpty() }
                    val primaryAnchorGenres = HashSet<String>(sessionMood.lockedGenres).apply {
                        for (anchor in anchors) {
                            anchor.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in primaryAnchorArtists) {
                                entry.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                    val primaryAnchorYears = HashSet<Int>(sessionMood.lockedYears).apply {
                        for (anchor in anchors) {
                            anchor.albums.firstOrNull()?.year?.takeIf { it > 1900 }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in primaryAnchorArtists) {
                                entry.year?.takeIf { it > 1900 }?.let(::add)
                            }
                        }
                    }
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
                    // У YouTube-якорей часто нет тега жанра и года — восстанавливаем их по лайкам того же артиста.
                    val inferredAnchorGenres = HashSet<String>(primaryAnchorGenres).apply {
                        for (anchor in softExtra) {
                            anchor.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in anchorArtists && primary !in primaryAnchorArtists) {
                                entry.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                    val inferredAnchorYears = HashSet<Int>(primaryAnchorYears).apply {
                        for (anchor in softExtra) {
                            anchor.albums.firstOrNull()?.year?.takeIf { it > 1900 }?.let(::add)
                        }
                        for (entry in likes) {
                            val primary = normalizeTrackTastePart(entry.artist.substringBefore(","))
                            if (primary in anchorArtists && primary !in primaryAnchorArtists) {
                                entry.year?.takeIf { it > 1900 }?.let(::add)
                            }
                        }
                    }
                    val extraCount = (MAX_RADIO_SEEDS_PER_BATCH - combinedAnchors.size).coerceIn(0, 2)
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
                    combinedAnchors + extra
                } else {
                    val softProbe = sessionMood.softAttentionAnchors.take(1)
                    val softIds = softProbe.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
                    // Как только пользователь начал скипать в EXPLORING, не занимаем первый слот «мягкими лайками».
                    val allowSoftLike = sessionMood.cooledArtists.isEmpty() && sessionMood.rejectedSeedIds.isEmpty()
                    val exploreSeeds = OurWaveRanker.selectDiverseSeeds(
                        likes = likes,
                        historyFallback = historyTracks,
                        maxSeeds = (EXPLORE_RADIO_SEEDS_PER_BATCH - softProbe.size).coerceAtLeast(1),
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
                    softProbe + exploreSeeds
                }

                moodSeeds.ifEmpty {
                    downloaded.shuffled().take(2)
                }
            }
        }

        val onlineSimilarityGraph = artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY
        val fallbacksEnabled = isFallbackSourcesEnabled()
        val vectorMap = getArtistVectorMap()
        val youtubeAvailable = checkYouTubeAvailable()
        val allowYmNow = hasYandexAccessToken()
        val remoteCoordinator = remoteWaveCoordinator
        val remoteEligibleMode = mode == OurWaveMode.PERSONAL || mode == OurWaveMode.DISCOVER || mode == OurWaveMode.TRACK
        val remoteAvailable = remoteCoordinator != null &&
            remoteCoordinator.isAvailableForRequests &&
            remoteEligibleMode &&
            aiRecoverySeeds.isEmpty() &&
            (allowYmNow || youtubeAvailable)
        val forceYandexLocalOnly = !youtubeAvailable && allowYmNow && !remoteAvailable && mode != OurWaveMode.AI_PROMPT
        val sbAssignment = if (forceYandexLocalOnly) {
            null
        } else {
            switchbackController?.currentAssignment(
                mode = mode,
                mapAvailable = vectorMap != null,
                remoteServerAvailable = remoteAvailable,
            )
        }
        val wantRemoteServer = remoteAvailable && (sbAssignment == null || sbAssignment.arm == WavePoolArm.REMOTE_SERVER)
        var remoteServerFailedFallback = false

        if (wantRemoteServer && remoteCoordinator != null) {
            val remoteResult = tryGenerateRemoteServerBatch(
                coordinator = remoteCoordinator,
                mode = mode,
                anchorTrack = anchorTrack,
                likes = likes,
                profile = profile,
                statsView = statsView,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = effectiveSessionMood,
                batchSize = batchSize,
                now = now,
                vectorMap = vectorMap,
                onlineSimilarityGraph = onlineSimilarityGraph,
                allowYm = allowYmNow,
                youtubeAvailable = youtubeAvailable,
                isBackgroundPrefetch = isBackgroundPrefetch,
                sbAssignment = sbAssignment,
            )
            if (remoteResult != null) {
                return remoteResult
            }
            remoteServerFailedFallback = true
        }

        val wantVectorCatalog = vectorMap != null &&
            aiRecoverySeeds.isEmpty() &&
            (forceYandexLocalOnly || remoteServerFailedFallback || sbAssignment?.arm == WavePoolArm.VECTOR_CATALOG)

        var usingVectorCatalogPool = false
        var vectorAnchorOriginKeys: Set<String> = emptySet()
        var vectorExploredClusterKeys: Set<String> = emptySet()
        var vectorSelectedArtistNames: List<String> = emptyList()
        var vectorClustersSnapshot: io.github.audiz.wave.microai.TasteClusterSnapshot? = null
        var vectorAggTaste: io.github.audiz.wave.microai.AggregatedTasteModel? = null
        var vectorRepulsionRing: SessionRepulsionRing? = null
        var vectorLocalCatalog: LocalTrackCatalog? = null

        var usingDeezerFallback = false
        var usingSoundCloudFallback = false
        var preCollectedResult: RadioCollectionResult? = null

        if (wantVectorCatalog && vectorMap != null) {
            val hidden = getHiddenArtists()
            val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
            val clusters = tasteModelStore?.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = { likes },
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = { hidden },
            ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hidden, now)
            val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
            val recentNamesForSelect = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }
            val localCatalog = LocalTrackCatalog(
                map = vectorMap,
                seedCatalog = getSeedCatalog(),
                downloadedTracks = downloaded,
                likes = likes,
                trackStats = statsView,
                deadTrackIds = deadTrackIdsStore,
                personalPack = remoteCoordinator?.currentPersonalPack(),
                recentRemoteTracks = remoteCoordinator?.recentTracksSnapshot().orEmpty(),
            )
            vectorLocalCatalog = localCatalog
            val vecResult = vectorCatalogCollector.collect(
                map = vectorMap,
                clusters = clusters,
                repulsionRing = repulsionRing,
                sessionMood = effectiveSessionMood,
                profile = profile,
                mode = mode,
                anchorTrack = anchorTrack,
                seedTracks = seedTracks,
                recentArtistNames = recentNamesForSelect,
                hiddenArtists = hidden,
                excludedNormalizedIds = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                isTrackDisliked = isTrackDisliked,
                shouldSkipTrack = shouldSkipTrack,
                isRecentRepeat = isRecentRepeat,
                hasYandexAccessToken = hasYandexAccessToken(),
                isYouTubeAvailable = { youtubeAvailable },
                aiFilterMode = getAiFilterMode(),
                similarityGraph = onlineSimilarityGraph,
                localCatalog = localCatalog,
                deadTrackIds = deadTrackIdsStore,
                trackStats = statsView,
            )
            if (vecResult.candidates.size >= MIN_VECTOR_CATALOG_CANDIDATES) {
                usingVectorCatalogPool = true
                vectorAnchorOriginKeys = vecResult.anchorOriginSeedKeys
                vectorExploredClusterKeys = vecResult.exploredClusterKeys.toCollection(LinkedHashSet())
                vectorSelectedArtistNames = vecResult.selectedArtists.map { "vec: ${it.displayName}" }
                vectorClustersSnapshot = clusters
                vectorAggTaste = aggTaste
                vectorRepulsionRing = repulsionRing
                preCollectedResult = RadioCollectionResult(
                    candidates = vecResult.candidates,
                    resolvedVideoIdsBySeedId = emptyMap(),
                    failureReason = vecResult.failureReason,
                )
            } else {
                AppLogger.w(
                    TAG,
                    "Каталог рекомендаций вернул мало кандидатов (${vecResult.candidates.size}) — резервный откат на радио",
                )
            }
        }

        val effectiveSwitchbackExp = if (remoteServerFailedFallback || (wantVectorCatalog && !usingVectorCatalogPool)) null else sbAssignment?.experimentName
        val effectiveSwitchbackArm = if (remoteServerFailedFallback || (wantVectorCatalog && !usingVectorCatalogPool)) null else sbAssignment?.arm?.id
        val effectiveSwitchbackBlockId = if (remoteServerFailedFallback || (wantVectorCatalog && !usingVectorCatalogPool)) null else sbAssignment?.blockId

        val radioResult: RadioCollectionResult = if (preCollectedResult != null) {
            preCollectedResult
        } else {
            val ytRadioResult = if (youtubeAvailable) {
                collectYouTubeRadioCandidates(
                    seedTracks = seedTracks,
                    userLikesCyrillicRatio = userLikesCyrillicRatio,
                    maxSeeds = if (isExploringRotation) EXPLORE_RADIO_SEEDS_PER_BATCH else MAX_RADIO_SEEDS_PER_BATCH,
                    limitPerSeed = if (isExploringRotation) EXPLORE_CANDIDATES_PER_SEED else RADIO_FETCH_LIMIT,
                    targetCandidates = if (isExploringRotation) EXPLORE_TARGET_RADIO_CANDIDATES else TARGET_RADIO_CANDIDATES,
                    maxPerArtistPerSeed = if (mode == OurWaveMode.AI_PROMPT) Int.MAX_VALUE else MAX_TRACKS_PER_ARTIST_PER_SEED,
                )
            } else {
                AppLogger.w(
                    TAG,
                    if (fallbacksEnabled) {
                        "YouTube недоступен — пропускаем YouTube Radio и пробуем резервные источники"
                    } else {
                        "YouTube недоступен — резервные источники отключены в настройках"
                    },
                )
                RadioCollectionResult(
                    candidates = emptyList(),
                    resolvedVideoIdsBySeedId = emptyMap(),
                    failureReason = "YouTube Music недоступен (проверьте сеть или прокси)",
                )
            }
            val baseRadioResult: RadioCollectionResult = if (ytRadioResult.candidates.isNotEmpty()) {
                usingDeezerFallback = false
                val ytOrigins = ytRadioResult.candidates.mapTo(HashSet()) { it.first }
                val ytUniqueArtistSet = ytRadioResult.candidates.mapNotNullTo(HashSet()) { (_, track) ->
                    normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }
                }
                val ytUniqueArtists = ytUniqueArtistSet.size
                val needsDiversitySupplement = mode != OurWaveMode.AI_PROMPT &&
                    (ytUniqueArtists < MIN_HEALTHY_YT_UNIQUE_ARTISTS ||
                        (isExploringRotation && seedTracks.size >= 2 && ytOrigins.size < 2))
                if (needsDiversitySupplement && fallbacksEnabled) {
                    val failedYtSeeds = seedTracks.filter { seed ->
                        val vid = ytRadioResult.resolvedVideoIdsBySeedId[seed.id] ?: extractYouTubeVideoId(seed.id)
                        vid == null || "yt:$vid" !in ytOrigins
                    }
                    val supplementSeeds = if (isExploringRotation && failedYtSeeds.isNotEmpty()) {
                        failedYtSeeds + seedTracks.filter { it !in failedYtSeeds }
                    } else {
                        seedTracks
                    }
                    val deezerSupplement = collectDeezerRadioCandidates(supplementSeeds)
                    if (deezerSupplement.candidates.isNotEmpty()) {
                        AppLogger.i(
                            TAG,
                            "Дополнили YouTube-пул ($ytUniqueArtists уник. артистов, ${ytOrigins.size} сидов) через Deezer Radio (+${deezerSupplement.candidates.size} кандидатов)",
                        )
                        ytRadioResult.copy(
                            candidates = ytRadioResult.candidates + deezerSupplement.candidates,
                            freshOriginKeys = ytRadioResult.freshOriginKeys + deezerSupplement.freshOriginKeys,
                        )
                    } else {
                        ytRadioResult
                    }
                } else if (needsDiversitySupplement) {
                    val ytSupplement = supplementYouTubeDiversity(
                        seedTracks = seedTracks,
                        existingArtists = ytUniqueArtistSet,
                        cooledArtists = effectiveSessionMood.cooledArtists,
                    )
                    if (ytSupplement.isNotEmpty()) {
                        AppLogger.i(
                            TAG,
                            "Дополнили YouTube-пул ($ytUniqueArtists уник. артистов) похожими артистами YouTube (+${ytSupplement.size} кандидатов)",
                        )
                        ytRadioResult.copy(candidates = ytRadioResult.candidates + ytSupplement)
                    } else {
                        ytRadioResult
                    }
                } else {
                    ytRadioResult
                }
            } else if (fallbacksEnabled && (youtubeAvailable || isSoundCloudWaveEnabled())) {
                val deezerResult = collectDeezerRadioCandidates(seedTracks)
                if (deezerResult.candidates.isNotEmpty()) {
                    usingDeezerFallback = true
                    AppLogger.i(TAG, "Переключились на Deezer Radio (${deezerResult.candidates.size} кандидатов)")
                    deezerResult.copy(failureReason = ytRadioResult.failureReason)
                } else {
                    usingDeezerFallback = false
                    ytRadioResult
                }
            } else {
                usingDeezerFallback = false
                ytRadioResult
            }
            if (fallbacksEnabled && isSoundCloudWaveEnabled() && baseRadioResult.candidates.isEmpty()) {
                val scFallback = collectSoundCloudRelatedCandidates(seedTracks, maxSeeds = 2, maxCandidates = 24)
                if (scFallback.candidates.isNotEmpty()) {
                    usingSoundCloudFallback = true
                    AppLogger.i(TAG, "Переключились на SoundCloud Related (${scFallback.candidates.size} кандидатов)")
                    scFallback.copy(failureReason = baseRadioResult.failureReason)
                } else {
                    usingSoundCloudFallback = false
                    baseRadioResult
                }
            } else {
                usingSoundCloudFallback = false
                baseRadioResult
            }
        }
        if (radioResult.candidates.isEmpty() && fallbacksEnabled && downloaded.isNotEmpty()) {
            return generateOfflineBatch(
                downloaded = downloaded,
                likes = likes,
                profile = profile,
                excludedNormalized = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                recentPastTracks = recentPastTracks,
                sessionMood = sessionMood,
                batchSize = batchSize,
                now = now,
                isFallback = true,
                fallbackReason = radioResult.failureReason ?: "YouTube Music и Deezer не вернули рекомендации",
            )
        }
        if (radioResult.candidates.isEmpty() && !fallbacksEnabled && mode != OurWaveMode.AI_PROMPT) {
            val reason = radioResult.failureReason ?: "YouTube Music не вернул рекомендации"
            traceLogger?.recordBatch(
                WaveBatchTrace(
                    ts = now,
                    mode = mode.name,
                    source = WaveEngineSource.OUR_YOUTUBE.name,
                    isFallback = false,
                    fallbackReason = reason,
                    phase = sessionMood.phase.name,
                    moodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f,
                    seedTracks = seedTracks.map { formatTraceTrack(it) },
                    positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                    cooledArtists = sessionMood.cooledArtists.toList(),
                    lockedGenres = sessionMood.lockedGenres.toList(),
                    cooledGenres = sessionMood.cooledGenres.toList(),
                    poolSize = 0,
                    picked = emptyList(),
                )
            )
            return OurWaveBatchResult(
                tracks = emptyList(),
                effectiveSource = WaveEngineSource.OUR_YOUTUBE,
                isFallback = false,
                fallbackReason = reason,
            )
        }
        if (!usingVectorCatalogPool) {
            recordRadioSimilarityEdges(seedTracks, radioResult, likes)
        }
        val calibrationAnchors = if (allowCalibrationAnchor && !usingVectorCatalogPool) {
            OurWaveRanker.buildCalibrationAnchors(
                seedTracks = seedTracks,
                resolvedVideoIdsBySeedId = radioResult.resolvedVideoIdsBySeedId,
                mode = mode,
                sessionMood = sessionMood,
                excludedNormalizedIds = excludedNormalized,
                excludedTasteKeys = excludedTasteKeys,
                isDisliked = isTrackDisliked,
            )
        } else {
            emptyList()
        }
        val combinedPool = LinkedHashMap<String, FullTrackInfo>()
        val originByTrackId = HashMap<String, String>()
        val seenIds = HashSet<String>()

        for ((originSeed, anchor) in calibrationAnchors) {
            val normId = normalizeCanonicalTrackId(anchor.id)
            excludedNormalized.add(normId)
            excludedTasteKeys.addAll(OurWaveRanker.trackTasteKeys(anchor))
            originByTrackId[normId] = originSeed
        }

        fun addCandidate(track: FullTrackInfo, originSeed: String? = null) {
            val normId = normalizeCanonicalTrackId(track.id)
            if (!seenIds.add(normId)) return
            val tasteKey = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
            if (!combinedPool.containsKey(tasteKey)) {
                combinedPool[tasteKey] = track
                if (!originSeed.isNullOrBlank()) {
                    originByTrackId[normId] = originSeed
                }
            }
        }

        for ((originSeed, candidate) in radioResult.candidates) {
            addCandidate(candidate, originSeed = originSeed)
        }

        val allowYm = hasYandexAccessToken()
        val allowSc = fallbacksEnabled && isSoundCloudWaveEnabled()
        val allowDz = fallbacksEnabled && (youtubeAvailable || allowSc)

        fun sanitizeForOnlineSources(rawTrack: FullTrackInfo): FullTrackInfo? =
            sanitizeTrackForAllowedSources(
                track = rawTrack,
                allowYandex = allowYm,
                allowYouTube = youtubeAvailable,
                allowSoundCloud = allowSc,
                allowDeezer = allowDz,
            )

        val hookSourcesByTrackId = HashMap<String, String>()
        val shiftHookIds = LinkedHashSet<String>()
        if (mode == OurWaveMode.PERSONAL && radioResult.candidates.isNotEmpty()) {
            val isVectorExploring = usingVectorCatalogPool && sessionMood.phase == WaveMoodPhase.EXPLORING
            val isVectorShifting = usingVectorCatalogPool &&
                sessionMood.phase == WaveMoodPhase.SHIFTING &&
                sessionMood.shiftRatio > 0f
            val familiarLimit = when {
                isVectorExploring -> 5
                calibrationAnchors.isNotEmpty() -> 2
                else -> 3
            }
            val radioArtists = radioResult.candidates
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
                val hookCooledArtists = HashSet<String>(sessionMood.cooledArtists.size + anchorArtistSet.size + chronicallySkippedArtists.size).apply {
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
                val likesTier = statsView.rediscoveryTracks(now, limit = 24).mapNotNull(::sanitizeForOnlineSources) +
                    eligibleLikes.mapNotNull { entry ->
                        sanitizeForOnlineSources(
                            entry.toPlaybackTrackInfo(
                                allowYandex = allowYm,
                                allowYouTube = youtubeAvailable,
                                allowFallbackSources = allowSc || allowDz,
                                preferYandex = allowYm,
                            )
                        )
                    }
                val softLikesTier = softLikedEntries
                    .filter { it.key !in profile.likedKeys && it.trackId.isNotBlank() && !it.trackId.startsWith("liked:") }
                    .mapNotNull { sanitizeForOnlineSources(it.toFullTrackInfo()) }
                    .filter { track -> OurWaveRanker.trackTasteKeys(track).none { it in profile.likedKeys } }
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
                        if (OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys }) continue
                        playlistTier.add(track)
                    }
                }
                val popularFlagshipTier = ArrayList<FullTrackInfo>()
                for (cand in radioResult.candidates.map { it.second }) {
                    val safeCand = sanitizeForOnlineSources(cand) ?: continue
                    val keys = OurWaveRanker.trackTasteKeys(safeCand)
                    if (keys.any { it in profile.likedKeys }) continue
                    val slot = vectorMap.resolveTrackSlots(safeCand.artists, safeCand.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                        ?: continue
                    if (vectorMap.popularityBucket(slot) == 3 && vectorMap.aiLevel(slot) == 0) {
                        popularFlagshipTier.add(safeCand)
                    }
                }
                val catalogForHooks = vectorLocalCatalog
                val clustersForHooks = vectorClustersSnapshot?.clusters.orEmpty()
                if (catalogForHooks != null && clustersForHooks.isNotEmpty()) {
                    for (cluster in clustersForHooks.shuffled()) {
                        if (popularFlagshipTier.size >= 40) break
                        val slot = cluster.medoidSlot
                        if (vectorMap.aiLevel(slot) != 0 || vectorMap.popularityBucket(slot) < 2) continue
                        if (cluster.familyId > 0 && cluster.familyId in hookCooledFamilies) continue
                        val localTracks = catalogForHooks.tracksForArtistSlot(
                            artistSlot = slot,
                            mode = mode,
                            preferYandex = allowYm,
                            allowYandex = allowYm,
                            allowYouTube = youtubeAvailable,
                            allowFallbackSources = allowSc || allowDz,
                            maxTracks = 3,
                        )
                        for (lt in localTracks) {
                            if (OurWaveRanker.trackTasteKeys(lt).none { it in profile.likedKeys }) {
                                popularFlagshipTier.add(lt)
                            }
                        }
                    }
                }
                val hookLimit = if (isVectorShifting) {
                    maxOf(2, kotlin.math.round(batchSize * sessionMood.shiftRatio).toInt())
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
                    allowYandex = allowYm,
                    allowYouTube = youtubeAvailable,
                    allowFallbackSources = allowSc || allowDz,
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
                        allowYandex = allowYm,
                        allowYouTube = youtubeAvailable,
                        allowFallbackSources = allowSc || allowDz,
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
                    while (recentShownHookIds.size > 24) {
                        val first = recentShownHookIds.firstOrNull() ?: break
                        recentShownHookIds.remove(first)
                    }
                }
                for (hc in selectedHooks) {
                    val normId = normalizeCanonicalTrackId(hc.track.id)
                    hookSourcesByTrackId[normId] = hc.source.traceKey
                    if (isVectorShifting) {
                        shiftHookIds.add(normId)
                    }
                    addCandidate(hc.track)
                }
            } else {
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
                    .mapNotNull(::sanitizeForOnlineSources)
                    .filter { track ->
                        val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                        if (primaryArtist.isEmpty() || primaryArtist in sessionMood.cooledArtists) return@filter false
                        primaryArtist in radioArtists || sessionMood.positiveAnchors.any { anchor ->
                            val anchorArtist = normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                            anchorArtist.isNotEmpty() && onlineSimilarityGraph.similarity(anchorArtist, primaryArtist) >= 0.35f
                        }
                    }
                fun toAllowedFamiliar(entry: LikedTrackEntry): FullTrackInfo? =
                    sanitizeForOnlineSources(
                        entry.toPlaybackTrackInfo(
                            allowYandex = allowYm,
                            allowYouTube = youtubeAvailable,
                            allowFallbackSources = allowSc || allowDz,
                            preferYandex = allowYm,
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
        }

        val dominantSeedArtistPair: Pair<String, String>? = if (mode == OurWaveMode.AI_PROMPT) {
            val counts = LinkedHashMap<String, Pair<String, Int>>()
            for (seed in seedTracks) {
                val rawName = seed.artists.firstOrNull()?.name?.trim().orEmpty()
                val norm = normalizeTrackTastePart(rawName)
                if (norm.isNotEmpty()) {
                    val prev = counts[norm]
                    counts[norm] = (prev?.first ?: rawName) to ((prev?.second ?: 0) + 1)
                }
            }
            val top = counts.entries.maxByOrNull { it.value.second }
            if (top != null && (seedTracks.size == 1 || top.value.second * 2 >= seedTracks.size)) {
                top.key to top.value.first
            } else {
                null
            }
        } else {
            null
        }
        val exclusiveArtist: String? = if (
            mode == OurWaveMode.AI_PROMPT &&
            dominantSeedArtistPair != null &&
            io.github.audiz.wave.ai.AiWavePromptBuilder.isStrictSingleArtistPrompt(aiContext?.prompt)
        ) {
            dominantSeedArtistPair.first
        } else {
            null
        }

        // Для строгого запроса одного артиста или истощённого пула AI-волны добираем треки прямым поиском.
        if (mode == OurWaveMode.AI_PROMPT &&
            youtubeAvailable &&
            dominantSeedArtistPair != null &&
            (exclusiveArtist != null || combinedPool.size < batchSize)
        ) {
            try {
                val extraTracks = repository.searchYouTubeTracks(dominantSeedArtistPair.second, limit = 30)
                    .map { it.toFullTrackInfo() }
                for (track in extraTracks) {
                    addCandidate(track)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }

        // Если сеть недоступна — откатываемся на офлайн-треки с диска только при включённых резервных источниках.
        if (fallbacksEnabled && combinedPool.isEmpty() && downloaded.isNotEmpty()) {
            for (track in downloaded) {
                addCandidate(track)
            }
        }

        val anchorTracks = calibrationAnchors.map { it.second }
        val tailLimit = (batchSize - anchorTracks.size).coerceAtLeast(0)
        val allowLowQualityUploads = mode == OurWaveMode.OFFLINE ||
            (mode == OurWaveMode.AI_PROMPT && OurWaveRanker.promptAllowsEdits(aiContext?.prompt))
        val filterHolidayTracks = mode != OurWaveMode.OFFLINE &&
            !(mode == OurWaveMode.AI_PROMPT && OurWaveRanker.promptAllowsHoliday(aiContext?.prompt))
        val initialFiltered = filterCandidates(
            candidates = combinedPool.values.toList(),
            excludedNormalizedIds = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = profile.likedKeys,
            filterLowQualityUploads = !allowLowQualityUploads,
            filterHolidayTracks = filterHolidayTracks,
            enforceOnlineSources = true,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
            allowSoundCloud = allowSc,
            allowDeezer = allowDz,
        )
        // Если AI-волна исчерпала все неслушанные треки из пула, ослабляем исключения до последних 3 треков,
        // чтобы волна не обрывалась с pool=0.
        val rawFiltered = if (mode == OurWaveMode.AI_PROMPT && initialFiltered.isEmpty() && combinedPool.isNotEmpty()) {
            val minimalExcludedIds = recentPastTracks.takeLast(3).mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
            val minimalExcludedKeys = recentPastTracks.takeLast(3).flatMapTo(HashSet()) { OurWaveRanker.trackTasteKeys(it) }
            filterCandidates(
                candidates = combinedPool.values.toList(),
                excludedNormalizedIds = minimalExcludedIds,
                excludedTasteKeys = minimalExcludedKeys,
                likedKeys = profile.likedKeys,
                filterLowQualityUploads = !allowLowQualityUploads,
                filterHolidayTracks = filterHolidayTracks,
                enforceOnlineSources = true,
                allowYandex = allowYm,
                allowYouTube = youtubeAvailable,
                allowSoundCloud = allowSc,
                allowDeezer = allowDz,
            )
        } else {
            initialFiltered
        }
        val modeFiltered = when {
            exclusiveArtist != null -> {
                val exactArtist = rawFiltered.filter { track ->
                    val primary = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                    primary == exclusiveArtist
                }
                if (exactArtist.size >= 3) {
                    exactArtist
                } else {
                    val looseArtist = rawFiltered.filter { track ->
                        track.artists.any { a ->
                            val norm = normalizeTrackTastePart(a.name)
                            norm == exclusiveArtist || (exclusiveArtist.length >= 4 && exclusiveArtist in norm)
                        }
                    }
                    looseArtist.ifEmpty { rawFiltered }
                }
            }
            mode == OurWaveMode.DISCOVER -> {
                val nonLiked = rawFiltered.filterNot { track ->
                    OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys }
                }
                nonLiked.ifEmpty { rawFiltered }
            }
            aiContext?.plan?.yearRange?.size == 2 -> {
                val minYear = aiContext.plan.yearRange[0]
                val maxYear = aiContext.plan.yearRange[1]
                val byYear = rawFiltered.filter { track ->
                    val y = track.albums.firstOrNull()?.year
                    y == null || y <= 0 || y in minOf(minYear, maxYear)..maxOf(minYear, maxYear)
                }
                byYear.ifEmpty { rawFiltered }
            }
            else -> rawFiltered
        }
        val seedHasCyrillic = seedTracks.any(OurWaveRanker::hasCyrillicText)
        val seedHasOtherScript = seedTracks.any(OurWaveRanker::hasOtherNonLatinScript)
        val sanitizeOutcome = if (usingVectorCatalogPool && (mode == OurWaveMode.PERSONAL || mode == OurWaveMode.DISCOVER)) {
            null
        } else {
            aiWaveCoordinator?.sanitizeBatch(
                candidates = modeFiltered,
                timeline = recentOutcomeTimeline,
                sessionMood = effectiveSessionMood,
                aiContext = aiContext,
                mode = mode,
                preferLatinScript = !seedHasCyrillic && userLikesCyrillicRatio < 0.20f,
                allowOtherScripts = seedHasOtherScript || userLikesOtherScriptRatio >= 0.05f,
                likedKeys = profile.likedKeys,
            )
        }
        val filtered = sanitizeOutcome?.tracks?.takeIf { it.isNotEmpty() } ?: modeFiltered
        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name } +
            anchorTracks.mapNotNull { it.artists.firstOrNull()?.name }
        val keepLeadHookInExplore = usingVectorCatalogPool &&
            mode == OurWaveMode.PERSONAL &&
            effectiveSessionMood.phase == WaveMoodPhase.EXPLORING
        val delayFamiliarAtFront = anchorTracks.isNotEmpty() || (!allowCalibrationAnchor && !keepLeadHookInExplore)
        val anchorOriginSeedKeys = if (effectiveSessionMood.phase != WaveMoodPhase.EXPLORING) {
            val activeAnchors = effectiveSessionMood.positiveAnchors.ifEmpty { effectiveSessionMood.softAttentionAnchors.take(2) }
            val keys = activeAnchors.flatMapTo(HashSet()) { anchor ->
                buildList {
                    val vid = radioResult.resolvedVideoIdsBySeedId[anchor.id] ?: extractYouTubeVideoId(anchor.id)
                    vid?.let { add("yt:$it") }
                    val normId = normalizeCanonicalTrackId(anchor.id)
                    if (normId.isNotBlank()) add(normId)
                    val artist = anchor.artists.firstOrNull()?.name?.trim().orEmpty()
                    if (artist.isNotEmpty()) add("$DEEZER_ORIGIN_PREFIX$artist")
                }
            }
            keys.addAll(vectorAnchorOriginKeys)
            keys
        } else {
            emptySet()
        }
        val tailResult = if (
            usingVectorCatalogPool &&
            vectorMap != null &&
            vectorClustersSnapshot != null &&
            vectorAggTaste != null &&
            vectorRepulsionRing != null
        ) {
            val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
            val seedAnchorTracks = if (mode == OurWaveMode.TRACK) listOfNotNull(anchorTrack) else emptyList()
            val microAiCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = vectorAggTaste,
                clusters = vectorClustersSnapshot,
                sessionMood = effectiveSessionMood,
                repulsionRing = vectorRepulsionRing,
                similarityGraph = onlineSimilarityGraph,
                mode = mode,
                focusedArtist = exclusiveArtist,
                recentArtistNames = recentArtists,
                timeContext = timeCtx,
                seedAnchorTracks = seedAnchorTracks,
            )
            OurWaveRanker.rankAndDiversifyWithMicroAi(
                candidates = filtered,
                profile = profile,
                rankingContext = microAiCtx,
                mode = mode,
                limit = tailLimit,
                recentArtistNames = recentArtists,
                sessionMood = effectiveSessionMood,
                originSeedsByTrackId = originByTrackId,
                anchorOriginSeedKeys = anchorOriginSeedKeys,
                startsAfterFamiliar = delayFamiliarAtFront,
                trackStats = statsView,
                focusedArtist = exclusiveArtist,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                experimentLabel = effectiveSwitchbackExp ?: "microai_v1",
                hookSourcesByTrackId = hookSourcesByTrackId,
                shiftHookIds = shiftHookIds,
            )
        } else {
            OurWaveRanker.rankAndDiversifyDetailed(
                candidates = filtered,
                profile = profile,
                mode = mode,
                limit = tailLimit,
                recentArtistNames = recentArtists,
                sessionMood = effectiveSessionMood,
                originSeedsByTrackId = originByTrackId,
                anchorOriginSeedKeys = anchorOriginSeedKeys,
                startsAfterFamiliar = delayFamiliarAtFront,
                similarityGraph = onlineSimilarityGraph,
                trackStats = statsView,
                aiPickedTrackIds = sanitizeOutcome?.pickedTrackIds.orEmpty(),
                focusedArtist = exclusiveArtist,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                artistVectorMap = vectorMap,
                experimentMode = if (effectiveSwitchbackExp != null) {
                    WaveRankerExperimentMode.VECTOR32D_ONLY
                } else {
                    rankerExperimentMode()
                },
            )
        }
        val batchId = newBatchId(now)
        val finalTracks = anchorTracks + tailResult.tracks
        val rankedOrigins = buildMap {
            for (track in finalTracks) {
                val normId = normalizeCanonicalTrackId(track.id)
                originByTrackId[normId]?.let { put(normId, it) }
            }
        }
        val effectiveSource = when {
            usingVectorCatalogPool -> WaveEngineSource.OUR_MICROAI
            usingDeezerFallback -> WaveEngineSource.OUR_DEEZER
            usingSoundCloudFallback -> WaveEngineSource.OUR_SOUNDCLOUD
            mode == OurWaveMode.AI_PROMPT -> WaveEngineSource.OUR_AI
            else -> WaveEngineSource.OUR_YOUTUBE
        }
        val isOnlineFallback = usingDeezerFallback || usingSoundCloudFallback
        val effectiveFallbackReason = if (isOnlineFallback) radioResult.failureReason else null
        val pickedTraceItems = anchorTracks.map { anchor ->
            WaveScoreTraceItem(
                id = anchor.id,
                artist = anchor.artists.joinToString(", ") { it.name },
                title = anchor.title,
                genre = anchor.albums.firstOrNull()?.genre,
                year = anchor.albums.firstOrNull()?.year,
                originSeed = originByTrackId[normalizeCanonicalTrackId(anchor.id)] ?: "calibration_anchor",
                isLiked = true,
                score = 99f,
            )
        } + tailResult.traceItems
        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(pickedTraceItems.size * 2).apply {
            for (item in pickedTraceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        val roundedMoodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = mode.name,
                source = effectiveSource.name,
                isFallback = isOnlineFallback,
                fallbackReason = effectiveFallbackReason,
                phase = sessionMood.phase.name,
                moodConfidence = roundedMoodConfidence,
                seedTracks = if (usingVectorCatalogPool && vectorSelectedArtistNames.isNotEmpty()) {
                    vectorSelectedArtistNames
                } else {
                    seedTracks.map { formatTraceTrack(it) }
                },
                positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = filtered.size,
                switchbackExp = effectiveSwitchbackExp,
                switchbackArm = effectiveSwitchbackArm,
                switchbackBlockId = effectiveSwitchbackBlockId,
                shiftRatio = kotlin.math.round(sessionMood.shiftRatio * 100f) / 100f,
                picked = pickedTraceItems,
            )
        )
        if (tailResult.topPoolCandidates.isNotEmpty()) {
            traceLogger?.recordMlPool(
                WaveMlPoolTrace(
                    ts = now,
                    batchId = batchId,
                    mode = mode.name,
                    source = effectiveSource.name,
                    phase = sessionMood.phase.name,
                    moodConfidence = roundedMoodConfidence,
                    poolSize = filtered.size,
                    epsilon = tailResult.explorationEpsilon,
                    experiment = tailResult.experimentName,
                    switchbackExp = effectiveSwitchbackExp,
                    switchbackArm = effectiveSwitchbackArm,
                    switchbackBlockId = effectiveSwitchbackBlockId,
                    shiftRatio = kotlin.math.round(sessionMood.shiftRatio * 100f) / 100f,
                    topCandidates = tailResult.topPoolCandidates,
                )
            )
        }
        val exploredClusterKeys: Set<String>
        val totalAvailableClusters: Int
        if (isExploringRotation && usingVectorCatalogPool) {
            exploredClusterKeys = vectorExploredClusterKeys
            totalAvailableClusters = vectorClustersSnapshot?.clusters?.size ?: 0
        } else if (isExploringRotation) {
            val activeOrigins = radioResult.candidates.mapTo(HashSet()) { it.first }
            val clusterByLikeKey = HashMap<String, String>(likes.size)
            val allClusters = HashSet<String>()
            for (entry in likes) {
                val ck = OurWaveRanker.clusterKeyFor(entry.genre, entry.year)
                if (ck.isNotEmpty()) {
                    allClusters.add(ck)
                    clusterByLikeKey[entry.key] = ck
                }
            }
            totalAvailableClusters = allClusters.size
            exploredClusterKeys = LinkedHashSet<String>().apply {
                for (seed in seedTracks) {
                    val artist = seed.artists.firstOrNull()?.name?.trim().orEmpty()
                    val vid = radioResult.resolvedVideoIdsBySeedId[seed.id] ?: extractYouTubeVideoId(seed.id)
                    val scId = extractSoundCloudTrackId(seed.id)
                    val seedActive = (vid != null && "yt:$vid" in activeOrigins) ||
                        (artist.isNotEmpty() && "$DEEZER_ORIGIN_PREFIX$artist" in activeOrigins) ||
                        (scId != null && "$SOUNDCLOUD_ORIGIN_PREFIX$scId" in activeOrigins)
                    if (!seedActive) continue
                    val directCluster = OurWaveRanker.clusterKeyFor(
                        genre = seed.albums.firstOrNull()?.genre,
                        year = seed.albums.firstOrNull()?.year,
                    )
                    val resolvedCluster = directCluster.ifEmpty {
                        OurWaveRanker.trackTasteKeys(seed).firstNotNullOfOrNull { clusterByLikeKey[it] }.orEmpty()
                    }
                    if (resolvedCluster.isNotEmpty()) add(resolvedCluster)
                }
            }
        } else {
            exploredClusterKeys = emptySet()
            totalAvailableClusters = 0
        }
        return OurWaveBatchResult(
            tracks = finalTracks,
            trackOriginSeeds = rankedOrigins,
            effectiveSource = effectiveSource,
            isFallback = isOnlineFallback,
            fallbackReason = effectiveFallbackReason,
            exploredClusterKeys = exploredClusterKeys,
            totalAvailableClusters = totalAvailableClusters,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            switchbackExp = effectiveSwitchbackExp,
            switchbackArm = effectiveSwitchbackArm,
            switchbackBlockId = effectiveSwitchbackBlockId,
            anchorOriginSeedKeys = anchorOriginSeedKeys,
        )
    }

    private fun generateOfflineBatch(
        downloaded: List<FullTrackInfo>,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        batchSize: Int,
        now: Long,
        isFallback: Boolean = false,
        fallbackReason: String? = null,
    ): OurWaveBatchResult {
        val historyTracks = recentPlaybackHistory.toUniqueTracksNewestFirst()
        val enrichedDownloaded = OfflineWaveMetadataTools.enrichLocalTracksMetadata(
            tracks = downloaded,
            likes = likes,
            historyTracks = historyTracks,
        )
        val playlistEdges = OfflineWaveMetadataTools.buildPlaylistCoOccurrenceEdges(
            playlists = getLocalPlaylists(),
            downloadedTracks = enrichedDownloaded,
        )
        val historyEdges = OfflineWaveMetadataTools.buildHistoryCoListeningEdges(
            pairs = recentPlaybackHistory.coListenedArtistPairs(),
        )
        val combinedGraph = (artistSimilarityStore?.snapshotGraph() ?: ArtistSimilarityGraph.EMPTY)
            .mergedWith(playlistEdges)
            .mergedWith(historyEdges)
        val lastPlayedAt = recentPlaybackHistory.lastPlayedAtByTasteKey()
        val statsView = trackPlayStatsStore?.snapshot() ?: TrackPlayStatsView.EMPTY
        val filtered = filterCandidates(enrichedDownloaded, excludedNormalized, excludedTasteKeys)
        val recentArtists = recentPastTracks.mapNotNull { it.artists.firstOrNull()?.name }
        val vectorMap = getArtistVectorMap()
        val offlineOrigins: Map<String, String>
        var offlineAnchorOriginKeys: Set<String> = emptySet()
        val rankedResult = if (vectorMap != null) {
            val hidden = getHiddenArtists()
            val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
            val baseClusters = tasteModelStore?.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = { likes },
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = { hidden },
            ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hidden, now)
            val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
            val offlinePlan = OfflineWaveEngine32d.buildOfflinePlan(
                eligibleTracks = filtered,
                localPlaylists = getLocalPlaylists(),
                map = vectorMap,
                clusters = baseClusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
            )
            offlineOrigins = offlinePlan.originSeedsByTrackId
            offlineAnchorOriginKeys = offlinePlan.anchorOriginSeedKeys
            val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
            val microAiCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = aggTaste,
                clusters = offlinePlan.effectiveClusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
                similarityGraph = combinedGraph,
                mode = OurWaveMode.OFFLINE,
                focusedArtist = null,
                recentArtistNames = recentArtists,
                timeContext = timeCtx,
            )
            OurWaveRanker.rankAndDiversifyWithMicroAi(
                candidates = offlinePlan.candidates,
                profile = profile,
                rankingContext = microAiCtx,
                mode = OurWaveMode.OFFLINE,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                originSeedsByTrackId = offlinePlan.originSeedsByTrackId,
                anchorOriginSeedKeys = offlinePlan.anchorOriginSeedKeys,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                experimentLabel = "microai_offline_32d",
                minArtistSpacingOverride = offlinePlan.dynamicMinArtistSpacing,
            )
        } else {
            offlineOrigins = emptyMap()
            OurWaveRanker.rankAndDiversifyDetailed(
                candidates = filtered,
                profile = profile,
                mode = OurWaveMode.OFFLINE,
                limit = batchSize,
                recentArtistNames = recentArtists,
                sessionMood = sessionMood,
                similarityGraph = combinedGraph,
                lastPlayedAtByTasteKey = lastPlayedAt,
                trackStats = statsView,
                nowMs = now,
                explorationEpsilon = DEFAULT_EXPLORATION_EPSILON,
                artistVectorMap = null,
                experimentMode = rankerExperimentMode(),
            )
        }
        val batchId = newBatchId(now)
        val roundedMoodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = OurWaveMode.OFFLINE.name,
                source = WaveEngineSource.OUR_OFFLINE.name,
                isFallback = isFallback,
                fallbackReason = fallbackReason,
                phase = sessionMood.phase.name,
                moodConfidence = roundedMoodConfidence,
                positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = filtered.size,
                picked = rankedResult.traceItems,
            )
        )
        if (rankedResult.topPoolCandidates.isNotEmpty()) {
            traceLogger?.recordMlPool(
                WaveMlPoolTrace(
                    ts = now,
                    batchId = batchId,
                    mode = OurWaveMode.OFFLINE.name,
                    source = WaveEngineSource.OUR_OFFLINE.name,
                    phase = sessionMood.phase.name,
                    moodConfidence = roundedMoodConfidence,
                    poolSize = filtered.size,
                    epsilon = rankedResult.explorationEpsilon,
                    experiment = rankedResult.experimentName,
                    topCandidates = rankedResult.topPoolCandidates,
                )
            )
        }
        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(rankedResult.traceItems.size * 2).apply {
            for (item in rankedResult.traceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        return OurWaveBatchResult(
            tracks = rankedResult.tracks,
            trackOriginSeeds = offlineOrigins,
            effectiveSource = WaveEngineSource.OUR_OFFLINE,
            isFallback = isFallback,
            fallbackReason = fallbackReason,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            anchorOriginSeedKeys = offlineAnchorOriginKeys,
        )
    }

    private fun formatTraceTrack(track: FullTrackInfo): String {
        val artist = track.artists.firstOrNull()?.name?.trim().orEmpty()
        return if (artist.isNotEmpty()) "$artist — ${track.title}" else track.title
    }

    private data class RadioCollectionResult(
        val candidates: List<Pair<String, FullTrackInfo>>,
        val resolvedVideoIdsBySeedId: Map<String, String>,
        val failureReason: String? = null,
        val freshOriginKeys: Set<String> = emptySet(),
    )

    private suspend fun collectYouTubeRadioCandidates(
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

    private suspend fun supplementYouTubeDiversity(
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

    private suspend fun collectDeezerRadioCandidates(seedTracks: List<FullTrackInfo>): RadioCollectionResult {
        val uniqueArtists = ArrayList<String>(MAX_RADIO_SEEDS_PER_BATCH)
        val seenArtists = HashSet<String>()
        for (seed in seedTracks) {
            if (uniqueArtists.size >= MAX_RADIO_SEEDS_PER_BATCH) break
            val artist = seed.artists.firstOrNull()?.name?.trim().orEmpty()
            val norm = artist.lowercase()
            if (artist.isNotEmpty() && norm != "unknown artist" && seenArtists.add(norm)) {
                uniqueArtists.add(artist)
            }
        }
        if (uniqueArtists.isEmpty()) {
            return RadioCollectionResult(emptyList(), emptyMap())
        }

        val candidates = ArrayList<Pair<String, FullTrackInfo>>()
        val freshOrigins = HashSet<String>()
        var networkCalls = 0
        for (artist in uniqueArtists) {
            val cacheKey = artist.lowercase()
            val seedKey = "$DEEZER_ORIGIN_PREFIX$artist"
            val cached = getCachedDeezerRadio(cacheKey)
            if (cached != null) {
                for (t in cached) candidates.add(seedKey to t)
                if (candidates.size >= TARGET_RADIO_CANDIDATES) break
                continue
            }

            if (networkCalls > 0) delay(INTER_REQUEST_DELAY_MS)
            networkCalls++

            val tracks = try {
                withContext(DispatcherIO) {
                    repository.getDeezerRadioTracks(artist, limit = 20)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Ошибка Deezer Radio для '$artist': ${e.message}")
                emptyList()
            }

            if (tracks.isNotEmpty()) {
                putCachedDeezerRadio(cacheKey, tracks)
                freshOrigins.add(seedKey)
                for (t in tracks) candidates.add(seedKey to t)
                if (candidates.size >= TARGET_RADIO_CANDIDATES) break
            }
        }
        return RadioCollectionResult(
            candidates = candidates,
            resolvedVideoIdsBySeedId = emptyMap(),
            freshOriginKeys = freshOrigins,
        )
    }

    private fun getCachedDeezerRadio(artistKey: String): List<FullTrackInfo>? {
        val entry = deezerRadioCache[artistKey] ?: return null
        if (nowMs() - entry.cachedAtMs > RADIO_CACHE_TTL_MS) {
            deezerRadioCache.remove(artistKey)
            return null
        }
        return entry.tracks
    }

    private fun putCachedDeezerRadio(artistKey: String, tracks: List<FullTrackInfo>) {
        if (deezerRadioCache.size >= RADIO_CACHE_MAX_SIZE && artistKey !in deezerRadioCache) {
            deezerRadioCache.keys.firstOrNull()?.let { deezerRadioCache.remove(it) }
        }
        deezerRadioCache[artistKey] = CachedRadioEntry(tracks = tracks, cachedAtMs = nowMs())
    }

    private suspend fun collectSoundCloudRelatedCandidates(
        seedTracks: List<FullTrackInfo>,
        maxSeeds: Int,
        maxCandidates: Int,
    ): RadioCollectionResult {
        if (seedTracks.isEmpty() || maxSeeds <= 0 || maxCandidates <= 0) {
            return RadioCollectionResult(emptyList(), emptyMap())
        }
        val candidates = ArrayList<Pair<String, FullTrackInfo>>()
        val freshOrigins = HashSet<String>()
        var processedSeeds = 0
        for (seed in seedTracks) {
            if (processedSeeds >= maxSeeds || candidates.size >= maxCandidates) break
            val scId = resolveSoundCloudSeedId(seed) ?: continue
            processedSeeds++
            val seedKey = "$SOUNDCLOUD_ORIGIN_PREFIX$scId"
            val cached = getCachedSoundCloudRadio(scId)
            val tracks = if (cached != null) {
                cached
            } else {
                try {
                    withContext(DispatcherIO) {
                        repository.getSoundCloudRelatedTracks(scId, limit = maxCandidates)
                    }.also {
                        if (it.isNotEmpty()) {
                            putCachedSoundCloudRadio(scId, it)
                            freshOrigins.add(seedKey)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w(TAG, "Ошибка SoundCloud Related для $scId: ${e.message}")
                    emptyList()
                }
            }
            for (t in tracks) {
                if (candidates.size >= maxCandidates) break
                candidates.add(seedKey to t)
            }
        }
        return RadioCollectionResult(
            candidates = candidates,
            resolvedVideoIdsBySeedId = emptyMap(),
            freshOriginKeys = freshOrigins,
        )
    }

    private suspend fun resolveSoundCloudSeedId(seed: FullTrackInfo): String? {
        extractSoundCloudTrackId(seed.id)?.let { return it }
        seed.realId?.let(::extractSoundCloudTrackId)?.let { return it }
        val artist = seed.artists.firstOrNull()?.name?.trim().orEmpty()
        val query = "$artist ${seed.title}".trim()
        if (query.isBlank()) return null
        val key = query.lowercase()
        val cached = soundCloudSeedCache[key]
        if (cached != null) {
            if (nowMs() - cached.cachedAtMs <= SEED_SEARCH_CACHE_TTL_MS) return cached.videoId
            soundCloudSeedCache.remove(key)
        }
        val match = withContext(DispatcherIO) {
            try {
                repository.searchSoundCloudTracks(query, limit = 5)
                    .map { it.toFullTrackInfo() }
                    .firstOrNull { cand ->
                        !cand.title.endsWith("(превью)") &&
                            cand.durationMs >= 90_000L &&
                            OurWaveRanker.isSoundCloudSeedMatch(seed, cand)
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
        val scId = match?.id?.let(::extractSoundCloudTrackId)
        if (soundCloudSeedCache.size >= SEED_SEARCH_CACHE_MAX_SIZE && key !in soundCloudSeedCache) {
            soundCloudSeedCache.keys.firstOrNull()?.let { soundCloudSeedCache.remove(it) }
        }
        soundCloudSeedCache[key] = CachedSeedResolution(videoId = scId, cachedAtMs = nowMs())
        return scId
    }

    private fun getCachedSoundCloudRadio(scId: String): List<FullTrackInfo>? {
        val entry = soundCloudRadioCache[scId] ?: return null
        if (nowMs() - entry.cachedAtMs > RADIO_CACHE_TTL_MS) {
            soundCloudRadioCache.remove(scId)
            return null
        }
        return entry.tracks
    }

    private fun putCachedSoundCloudRadio(scId: String, tracks: List<FullTrackInfo>) {
        if (soundCloudRadioCache.size >= RADIO_CACHE_MAX_SIZE && scId !in soundCloudRadioCache) {
            soundCloudRadioCache.keys.firstOrNull()?.let { soundCloudRadioCache.remove(it) }
        }
        soundCloudRadioCache[scId] = CachedRadioEntry(tracks = tracks, cachedAtMs = nowMs())
    }

    private fun recordRadioSimilarityEdges(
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
            seedArtistByOriginKey["$DEEZER_ORIGIN_PREFIX$artist"] = artist
            val scId = extractSoundCloudTrackId(seed.id) ?: soundCloudSeedCache["$artist ${seed.title}".trim().lowercase()]?.videoId
            if (scId != null) {
                seedArtistByOriginKey["$SOUNDCLOUD_ORIGIN_PREFIX$scId"] = artist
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

    private fun filterCandidates(
        candidates: List<FullTrackInfo>,
        excludedNormalizedIds: Set<String>,
        excludedTasteKeys: Set<String>,
        likedKeys: Set<String> = emptySet(),
        filterLowQualityUploads: Boolean = false,
        filterHolidayTracks: Boolean = false,
        enforceOnlineSources: Boolean = false,
        allowYandex: Boolean = true,
        allowYouTube: Boolean = true,
        allowSoundCloud: Boolean = true,
        allowDeezer: Boolean = true,
    ): List<FullTrackInfo> {
        val deduped = ArrayList<FullTrackInfo>(candidates.size)
        val seenIds = HashSet<String>(candidates.size)
        val seenTaste = HashSet<String>(candidates.size)
        for (rawTrack in candidates) {
            val track = if (enforceOnlineSources) {
                sanitizeTrackForAllowedSources(
                    track = rawTrack,
                    allowYandex = allowYandex,
                    allowYouTube = allowYouTube,
                    allowSoundCloud = allowSoundCloud,
                    allowDeezer = allowDeezer,
                ) ?: continue
            } else {
                rawTrack
            }
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isBlank() || normId in excludedNormalizedIds) continue
            if (deadTrackIdsStore?.isDead(track.id) == true) continue
            val keys = OurWaveRanker.trackTasteKeys(track)
            if (keys.any { it in excludedTasteKeys }) continue
            if (isTrackDisliked(track) || shouldSkipTrack(track) || isRecentRepeat(track)) continue
            val isLikedTrack = keys.any { it in likedKeys }
            if (filterLowQualityUploads &&
                !isLikedTrack &&
                (OurWaveRanker.isLowQualityUpload(track) ||
                    OurWaveRanker.isLivePerformanceTrack(track) ||
                    OurWaveRanker.isShortNonMusicClip(track))
            ) continue
            if (filterHolidayTracks &&
                !isLikedTrack &&
                io.github.audiz.wave.microai.MicroAiTextClassifier.isWinterHolidayTrack(track)
            ) continue
            if (!seenIds.add(normId)) continue
            val primaryKey = keys.firstOrNull() ?: normId
            if (!seenTaste.add(primaryKey)) continue
            deduped.add(track)
        }
        return deduped
    }

    private suspend fun tryGenerateRemoteServerBatch(
        coordinator: RemoteWaveCoordinator,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        likes: List<LikedTrackEntry>,
        profile: OurWaveTasteProfile,
        statsView: TrackPlayStatsView,
        excludedNormalized: Set<String>,
        excludedTasteKeys: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        batchSize: Int,
        now: Long,
        vectorMap: ArtistVectorMap?,
        onlineSimilarityGraph: ArtistSimilarityGraph,
        allowYm: Boolean,
        youtubeAvailable: Boolean,
        isBackgroundPrefetch: Boolean,
        sbAssignment: io.github.audiz.wave.microai.SwitchbackAssignment?,
    ): OurWaveBatchResult? {
        val allowedSources = buildList {
            if (allowYm) add("yandex")
            if (youtubeAvailable) add("youtube")
        }
        if (allowedSources.isEmpty()) return null

        val preferSource = if (allowYm) "yandex" else "youtube"
        val hiddenArtists = getHiddenArtists()
        val aggTaste = tasteModelStore?.snapshotAggregated() ?: MicroAiCrdt.aggregate(emptyMap())
        val clusters = if (vectorMap != null) {
            tasteModelStore?.clustersFor(
                map = vectorMap,
                likesVersion = getLikedTracksVersion(),
                getLikes = { likes },
                hiddenVersion = getHiddenArtistsVersion(),
                getHiddenArtists = { hiddenArtists },
            ) ?: MicroAiCrdt.rebuildClusters(vectorMap, aggTaste, likes, hiddenArtists, now)
        } else {
            io.github.audiz.wave.microai.TasteClusterSnapshot.EMPTY
        }

        val tasteArtists = buildRemoteTasteArtists(profile, vectorMap, RecSysWaveClient.MAX_TASTE_ARTISTS)
        val clusterAnchors = if (vectorMap != null) {
            clusters.clusters.take(12).map { cl ->
                val ymAid = vectorMap.ymArtistId(cl.medoidSlot).takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
                RemoteTasteArtist(
                    artist = vectorMap.displayName(cl.medoidSlot),
                    yandexArtistId = ymAid,
                    weight = cl.weight.coerceIn(0.5f, 10f),
                )
            }
        } else {
            emptyList()
        }
        val dislikedList = hiddenArtists.filter { it.isNotBlank() }.take(RecSysWaveClient.MAX_DISLIKED_ARTISTS)
        val recentArtists = recentPastTracks
            .takeLast(20)
            .mapNotNull { it.artists.firstOrNull()?.name?.trim()?.takeIf { n -> n.isNotEmpty() } }
            .distinct()
        val excludeIds = excludedNormalized
            .asSequence()
            .filter { it.isNotBlank() && !it.startsWith("local:") && !it.startsWith("liked:") }
            .take(RecSysWaveClient.MAX_EXCLUDE_TRACK_IDS)
            .toList()
        val unplayableIds = deadTrackIdsStore
            ?.exportUnplayableIds(RecSysWaveClient.MAX_UNPLAYABLE_TRACK_IDS)
            .orEmpty()
            .mapNotNull { raw ->
                when {
                    raw.startsWith("yt:") -> raw
                    raw.all { it.isDigit() } && raw.isNotEmpty() -> "ym:$raw"
                    else -> null
                }
            }

        val bloomB64 = if (mode == OurWaveMode.DISCOVER) {
            val bloom = ExcludeBloomEncoder()
            for (entry in likes.take(1_500)) {
                bloom.insertSong(entry.artist.substringBefore(","), entry.title)
                for (sid in entry.sourceIds.values) {
                    bloom.insertTrackId(sid)
                }
            }
            for (past in recentPastTracks.takeLast(300)) {
                bloom.insertTrackId(normalizeCanonicalTrackId(past.id))
                bloom.insertSong(past.artists.firstOrNull()?.name.orEmpty(), past.title)
            }
            for (ex in excludeIds) {
                bloom.insertTrackId(ex)
            }
            if (bloom.insertedKeys > 0) bloom.toBase64Url() else null
        } else {
            null
        }

        val remoteAnchor = if (mode == OurWaveMode.TRACK && anchorTrack != null) {
            val primaryArt = anchorTrack.artists.firstOrNull()
            RemoteAnchorTrack(
                trackId = normalizeCanonicalTrackId(anchorTrack.id).takeIf { it.isNotBlank() },
                yandexTrackId = RemoteWaveCoordinator.parseYandexTrackId(anchorTrack.id)
                    ?: anchorTrack.realId?.let(RemoteWaveCoordinator::parseYandexTrackId),
                ytVideoId = extractYouTubeVideoId(anchorTrack.id)
                    ?: anchorTrack.realId?.let(::extractYouTubeVideoId),
                artist = primaryArt?.name?.trim()?.takeIf { it.isNotEmpty() },
                yandexArtistId = primaryArt?.id?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt(),
                title = anchorTrack.title.trim().takeIf { it.isNotEmpty() },
            )
        } else {
            null
        }

        val batchId = newBatchId(now)
        val aiFilterMode = getAiFilterMode()
        val allowedAiIds = getAllowedAiArtistIds().take(100)
        val req = RemoteNextRequest(
            sessionId = "w_${now / 3_600_000L}",
            requestId = batchId,
            clientBasisEpoch = vectorMap?.basisEpoch,
            mode = mode.name,
            anchorTrack = remoteAnchor,
            filters = RemoteNextFilters(),
            allowedSources = allowedSources,
            preferSource = preferSource,
            aiPolicy = RemoteWaveCoordinator.aiPolicyFor(aiFilterMode),
            allowedAiArtistIds = allowedAiIds,
            temperature = if (sessionMood.phase == WaveMoodPhase.EXPLORING) 0.45f else 0.30f,
            limit = (batchSize + REMOTE_ENRICH_HEADROOM).coerceIn(1, RecSysWaveClient.MAX_NEXT_LIMIT),
            events = coordinator.exportSessionEvents(now),
            userSkipRate = aggTaste.userSkipRate,
            tasteArtists = tasteArtists,
            dislikedArtists = dislikedList,
            recentArtists = recentArtists,
            excludeTrackIds = excludeIds,
            excludeBloomB64 = bloomB64,
            unplayableTrackIds = unplayableIds,
        )

        var triggerAssetUpdate = false
        val isDead: (String) -> Boolean = { id -> deadTrackIdsStore?.isDead(id) == true }
        val responsePair = coordinator.requestNextBatch(
            request = req,
            isBackgroundPrefetch = isBackgroundPrefetch,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
            preferYandex = allowYm,
            isDeadTrackId = isDead,
            clientBasisEpoch = vectorMap?.basisEpoch,
            onUpdateAvailable = { triggerAssetUpdate = true },
        ) ?: return null

        val rawTracks = enrichRemoteServerTracks(
            rawTracks = responsePair.first,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
        )
        val filteredBase = filterCandidates(
            candidates = rawTracks,
            excludedNormalizedIds = excludedNormalized,
            excludedTasteKeys = excludedTasteKeys,
            likedKeys = profile.likedKeys,
            filterLowQualityUploads = true,
            filterHolidayTracks = true,
            enforceOnlineSources = true,
            allowYandex = allowYm,
            allowYouTube = youtubeAvailable,
            allowSoundCloud = false,
            allowDeezer = false,
        )
        val filtered = if (mode == OurWaveMode.DISCOVER) {
            filteredBase.filterNot { track ->
                OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys }
            }.ifEmpty { filteredBase }
        } else {
            filteredBase
        }
        if (filtered.isEmpty()) return null

        val orderedTracks: List<FullTrackInfo>
        val traceItems: List<WaveScoreTraceItem>
        if (vectorMap != null) {
            val repulsionRing = getSessionRepulsionRing() ?: SessionRepulsionRing()
            val timeCtx = LocalTimeContext.fromEpochMs(now, localTimezoneOffsetMs())
            val microAiCtx = MicroAiRankingContext.build(
                map = vectorMap,
                aggregated = aggTaste,
                clusters = clusters,
                sessionMood = sessionMood,
                repulsionRing = repulsionRing,
                similarityGraph = onlineSimilarityGraph,
                mode = mode,
                focusedArtist = null,
                recentArtistNames = recentArtists,
                timeContext = timeCtx,
                seedAnchorTracks = if (mode == OurWaveMode.TRACK) listOfNotNull(anchorTrack) else emptyList(),
            )
            val n = filtered.size
            val meanRank = (n - 1) / 2f
            val stdRank = if (n > 1) {
                var sumSq = 0f
                for (i in 0 until n) {
                    val d = i - meanRank
                    sumSq += d * d
                }
                kotlin.math.sqrt(sumSq / n).coerceAtLeast(1e-3f)
            } else {
                1f
            }
            val scored = filtered.mapIndexed { idx, track ->
                val rawArt = track.artists.firstOrNull()?.name.orEmpty()
                val normArt = normalizeTrackTastePart(rawArt)
                val rawArtW = profile.artistWeights[normArt] ?: 0f
                val keys = OurWaveRanker.trackTasteKeys(track)
                val freshAdj = statsView.freshnessAdjustment(keys, now, isOffline = false)
                val isLiked = keys.any { it in profile.likedKeys }
                val isSoft = keys.any { it in profile.softLikedKeys }
                val bd = MicroAiRanker.scoreCandidate(
                    track = track,
                    context = microAiCtx,
                    rawArtistWeight = rawArtW,
                    freshnessAdjustment = freshAdj,
                    isAnchorOrigin = false,
                    isLiked = isLiked,
                    isSoftLiked = isSoft,
                )
                var deltaDot = 0f
                for (k in 0 until MicroAiWeightSpec.FEATURE_COUNT) {
                    deltaDot += aggTaste.deltaWeights[k] * bd.features[k]
                }
                val zRank = (meanRank - idx) / stdRank
                val clientScore = zRank + 0.35f * deltaDot.coerceIn(-4f, 4f)
                Triple(track, clientScore, isLiked)
            }.sortedByDescending { it.second }.take(batchSize)

            orderedTracks = scored.map { it.first }
            traceItems = scored.map { (track, sc, isLiked) ->
                WaveScoreTraceItem(
                    id = track.id,
                    artist = track.artists.joinToString(", ") { it.name },
                    title = track.title,
                    genre = track.albums.firstOrNull()?.genre,
                    year = track.albums.firstOrNull()?.year,
                    originSeed = "remote_server",
                    isLiked = isLiked,
                    score = sc,
                )
            }
        } else {
            orderedTracks = filtered.take(batchSize)
            traceItems = orderedTracks.mapIndexed { idx, track ->
                WaveScoreTraceItem(
                    id = track.id,
                    artist = track.artists.joinToString(", ") { it.name },
                    title = track.title,
                    genre = track.albums.firstOrNull()?.genre,
                    year = track.albums.firstOrNull()?.year,
                    originSeed = "remote_server",
                    isLiked = OurWaveRanker.trackTasteKeys(track).any { it in profile.likedKeys },
                    score = (orderedTracks.size - idx).toFloat(),
                )
            }
        }

        val traceItemsByTrackId = HashMap<String, WaveScoreTraceItem>(traceItems.size * 2).apply {
            for (item in traceItems) {
                put(normalizeCanonicalTrackId(item.id), item)
            }
        }
        val origins = HashMap<String, String>(orderedTracks.size * 2).apply {
            for (t in orderedTracks) {
                put(normalizeCanonicalTrackId(t.id), "remote_server")
            }
        }
        traceLogger?.recordBatch(
            WaveBatchTrace(
                ts = now,
                batchId = batchId,
                mode = mode.name,
                source = WaveEngineSource.OUR_SERVER.name,
                isFallback = false,
                fallbackReason = null,
                phase = sessionMood.phase.name,
                moodConfidence = kotlin.math.round(sessionMood.moodConfidence * 100f) / 100f,
                seedTracks = listOf("remote_v${responsePair.second.modelVersion}"),
                positiveAnchors = sessionMood.positiveAnchors.map { formatTraceTrack(it) },
                cooledArtists = sessionMood.cooledArtists.toList(),
                lockedGenres = sessionMood.lockedGenres.toList(),
                cooledGenres = sessionMood.cooledGenres.toList(),
                poolSize = rawTracks.size,
                switchbackExp = sbAssignment?.experimentName,
                switchbackArm = sbAssignment?.arm?.id,
                switchbackBlockId = sbAssignment?.blockId,
                shiftRatio = kotlin.math.round(sessionMood.shiftRatio * 100f) / 100f,
                picked = traceItems,
            )
        )

        coordinator.scheduleBackgroundMaintenance(
            vectorMap = vectorMap,
            tasteArtists = tasteArtists,
            clusterAnchors = clusterAnchors,
            dislikedArtists = dislikedList,
            allowedSources = allowedSources,
            aiFilterMode = aiFilterMode,
            allowedAiArtistIds = allowedAiIds,
            forceAssetUpdate = triggerAssetUpdate,
        )

        return OurWaveBatchResult(
            tracks = orderedTracks,
            trackOriginSeeds = origins,
            effectiveSource = WaveEngineSource.OUR_SERVER,
            isFallback = false,
            fallbackReason = null,
            batchId = batchId,
            traceItemsByTrackId = traceItemsByTrackId,
            switchbackExp = sbAssignment?.experimentName,
            switchbackArm = sbAssignment?.arm?.id,
            switchbackBlockId = sbAssignment?.blockId,
        )
    }

    private fun buildRemoteTasteArtists(
        profile: OurWaveTasteProfile,
        vectorMap: ArtistVectorMap?,
        limit: Int,
    ): List<RemoteTasteArtist> {
        return profile.artistWeights.entries
            .asSequence()
            .filter { it.key.isNotBlank() && it.value > 0f }
            .sortedByDescending { it.value }
            .take(limit)
            .map { (normName, w) ->
                val slot = vectorMap?.findSlotByName(normName) ?: -1
                val displayName = if (slot >= 0 && vectorMap != null) vectorMap.displayName(slot) else normName
                val ymAid = if (slot >= 0 && vectorMap != null) {
                    vectorMap.ymArtistId(slot).takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
                } else {
                    null
                }
                RemoteTasteArtist(
                    artist = displayName,
                    yandexArtistId = ymAid,
                    weight = w.coerceIn(0.1f, 10f),
                )
            }
            .toList()
    }

    internal suspend fun enrichRemoteServerTracks(
        rawTracks: List<FullTrackInfo>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ): List<FullTrackInfo> {
        if (rawTracks.isEmpty() || !allowYandex) return rawTracks
        val ymIds = ArrayList<String>(rawTracks.size)
        for (track in rawTracks) {
            val ymId = RemoteWaveCoordinator.parseYandexTrackId(track.id) ?: continue
            ymIds.add(ymId.toString())
        }
        if (ymIds.isEmpty()) return rawTracks

        val details = try {
            withContext(DispatcherIO) {
                catalogGateway.fetchYandexTracksDetails(ymIds.distinct())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось обогатить метаданные пачки (${ymIds.size} шт): ${e.message}")
            return rawTracks
        }
        if (details.isEmpty()) return rawTracks

        val detailsByNumericId = HashMap<String, FullTrackInfo>(details.size * 2)
        for (item in details) {
            val num = item.id.substringBefore(':').trim()
            if (num.isNotEmpty()) detailsByNumericId[num] = item
        }

        val enriched = ArrayList<FullTrackInfo>(rawTracks.size)
        for (raw in rawTracks) {
            val ymId = RemoteWaveCoordinator.parseYandexTrackId(raw.id)?.toString()
            if (ymId == null) {
                enriched.add(raw)
                continue
            }
            val detail = detailsByNumericId[ymId]
            if (detail != null && detail.available) {
                val backup = raw.realId?.takeIf { allowYouTube && it.startsWith("yt:") }
                val mergedAlbums = if (detail.albums.isNotEmpty()) {
                    val primary = detail.albums.first()
                    val fallbackAlb = raw.albums.firstOrNull()
                    val mergedPrimary = primary.copy(
                        year = primary.year ?: fallbackAlb?.year,
                        genre = primary.genre?.takeIf { it.isNotBlank() } ?: fallbackAlb?.genre,
                    )
                    listOf(mergedPrimary) + detail.albums.drop(1)
                } else {
                    raw.albums
                }
                enriched.add(
                    detail.copy(
                        realId = backup ?: detail.realId,
                        albums = mergedAlbums,
                        durationMs = detail.durationMs.takeIf { it > 0L } ?: raw.durationMs,
                    )
                )
            } else {
                // Region-locked or removed on Yandex: mark dead and fall back to YouTube backup if enabled.
                deadTrackIdsStore?.markDead(ymId, reason = "region_unavailable")
                val ytBackup = raw.realId?.takeIf { allowYouTube && it.startsWith("yt:") }
                if (ytBackup != null) {
                    enriched.add(raw.copy(id = ytBackup, realId = null))
                }
            }
        }
        return enriched
    }

    private fun newBatchId(now: Long): String = "b_${now}_${generateRandomSessionToken().take(6)}"

    companion object {
        private const val TAG = "OurWaveEngine"
        private const val REMOTE_ENRICH_HEADROOM = 8
        private const val DEFAULT_EXPLORATION_EPSILON = 0.05f
        private const val DEEZER_ORIGIN_PREFIX = "dz_artist:"
        private const val SOUNDCLOUD_ORIGIN_PREFIX = "sc_seed:"
        private const val RADIO_CACHE_TTL_MS = 20 * 60_000L
        private const val RADIO_CACHE_MAX_SIZE = 64
        private const val SEED_SEARCH_CACHE_TTL_MS = 30 * 60_000L
        private const val SEED_SEARCH_CACHE_MAX_SIZE = 128
        private const val MAX_RADIO_SEEDS_PER_BATCH = 3
        private const val EXPLORE_RADIO_SEEDS_PER_BATCH = 4
        private const val RADIO_FETCH_LIMIT = 18
        private const val EXPLORE_CANDIDATES_PER_SEED = 10
        private const val TARGET_RADIO_CANDIDATES = 28
        private const val EXPLORE_TARGET_RADIO_CANDIDATES = 36
        private const val MIN_VECTOR_CATALOG_CANDIDATES = 4
        private const val MIN_HEALTHY_YT_UNIQUE_ARTISTS = 6
        private const val MAX_TRACKS_PER_ARTIST_PER_SEED = 3
        private const val INTER_REQUEST_DELAY_MS = 250L
        private const val RATE_LIMIT_COOLDOWN_MS = 60_000L

        internal fun sanitizeTrackForAllowedSources(
            track: FullTrackInfo,
            allowYandex: Boolean,
            allowYouTube: Boolean,
            allowSoundCloud: Boolean = false,
            allowDeezer: Boolean = false,
        ): FullTrackInfo? {
            fun isIdAllowed(id: String): Boolean {
                if (id.isBlank() || id.startsWith("liked:")) return false
                if (id.startsWith("local:")) return true
                if (id.startsWith("yt:")) return allowYouTube
                if (id.startsWith("sc:")) return allowSoundCloud
                if (id.startsWith("dz:")) return allowDeezer
                return allowYandex
            }
            if (!isIdAllowed(track.id)) return null
            val backup = track.realId
            if (!backup.isNullOrBlank() && !track.id.startsWith("local:") && !isIdAllowed(backup)) {
                return track.copy(realId = null)
            }
            return track
        }
    }
}
