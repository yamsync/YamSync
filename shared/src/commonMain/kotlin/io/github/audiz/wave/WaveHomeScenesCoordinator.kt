package io.github.audiz.wave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.currentTimeMillis
import io.github.audiz.likes.HiddenRecommendationsStore
import io.github.audiz.likes.LikedArtistEntry
import io.github.audiz.likes.LikedTracksStore
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.models.isLocal
import io.github.audiz.hasDownloadedTracks
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.TasteModelStore
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteTasteArtist
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.withContext

internal class WaveHomeScenesCoordinator(
    private val launchSafe: (suspend () -> Unit) -> Unit,
    private val awaitLikedStoreLoaded: suspend () -> Unit,
    private val awaitCollectionStoreLoaded: suspend () -> Unit = {},
    private val likedTracksStore: LikedTracksStore,
    private val hiddenRecommendationsStore: HiddenRecommendationsStore,
    private val tasteModelStore: TasteModelStore,
    private val remoteWaveCoordinator: RemoteWaveCoordinator,
    private val getArtistVectorMap: () -> ArtistVectorMap?,
    private val getCollectionVersion: () -> Long = { 0L },
    private val getCollectionSignals: () -> UserCollectionTasteBundle = { UserCollectionTasteBundle.EMPTY },
    private val getPrioritizedAllowedAiArtistIds: () -> List<Int> = { emptyList() },
    private val getMusicStoragePath: () -> String,
    private val getLocalPlaylists: () -> List<LocalPlaylist>,
    private val getUserPlaylists: () -> List<PlaylistInfo>,
    private val getCustomMediaSources: () -> List<CustomMediaSource>,
    private val getMyWaveConfig: () -> MyWaveConfig = { MyWaveConfig.DEFAULT },
    private val getLikedArtists: () -> List<LikedArtistEntry> = { emptyList() },
) {
    var dailyTasteScenes by mutableStateOf<List<TasteSceneWave>>(emptyList())
        private set

    fun refreshDailyTasteScenes() {
        launchSafe {
            awaitLikedStoreLoaded()
            awaitCollectionStoreLoaded()
            val map = getArtistVectorMap()
            val localPlaylistsSnap = getLocalPlaylists()
            val userPlaylistsSnap = getUserPlaylists()
            val customSourcesSnap = getCustomMediaSources()
            val storagePath = getMusicStoragePath()
            val collectionVer = getCollectionVersion()
            val collectionSignals = getCollectionSignals()
            val myWaveConfig = getMyWaveConfig()
            val likedArtistsSnap = getLikedArtists()
            val scenes = withContext(DispatcherIO) {
                val likes = likedTracksStore.allEntriesUnorderedSnapshot().second
                val hasLibraryTracks = likes.isNotEmpty() ||
                    likedArtistsSnap.isNotEmpty() ||
                    localPlaylistsSnap.any { !it.sourceKey.equals("history", ignoreCase = true) && it.trackPaths.isNotEmpty() } ||
                    userPlaylistsSnap.any { it.trackCount > 0 } ||
                    customSourcesSnap.any { it.trackCount > 0 } ||
                    (storagePath.isNotBlank() && hasDownloadedTracks(storagePath))
                val libraryVibes = TasteSceneCatalog.buildLibraryVibes(hasLibraryTracks, myWaveConfig)
                val dynamicScenes = if (map != null) {
                    val hidden = hiddenRecommendationsStore.allHiddenArtists().mapTo(HashSet()) { it.name }.apply {
                        addAll(collectionSignals.dislikedArtistNames)
                    }
                    val clusters = tasteModelStore.clustersFor(
                        map = map,
                        likesVersion = likedTracksStore.currentMutationVersion,
                        getLikes = { likes },
                        hiddenVersion = hiddenRecommendationsStore.revision + collectionVer * 31L,
                        getHiddenArtists = { hidden },
                        collectionVersion = collectionVer,
                        getCollectionSignals = { collectionSignals },
                    )
                    val timeCtx = LocalTimeContext.fromEpochMs(
                        currentTimeMillis(),
                        localTimezoneOffsetMs(),
                    )
                    TasteSceneCatalog.buildDailyScenes(
                        map = map,
                        clusters = clusters,
                        timeContext = timeCtx,
                        limit = 4,
                    )
                } else {
                    emptyList()
                }
                libraryVibes + dynamicScenes
            }
            dailyTasteScenes = scenes
        }
    }

    suspend fun resolveSceneAnchors(scene: TasteSceneWave): List<FullTrackInfo> {
        awaitLikedStoreLoaded()
        awaitCollectionStoreLoaded()
        val collectionSignals = getCollectionSignals()
        return withContext(DispatcherIO) {
            val targetArtists = scene.anchorArtistNames.mapTo(HashSet()) { it.lowercase() }
            val likes = likedTracksStore.allEntriesSortedNewestFirst()
            val matched = ArrayList<FullTrackInfo>(2)
            val usedArtists = HashSet<String>()
            for (entry in likes) {
                val primary = entry.artist.substringBefore(",").trim().lowercase()
                if (primary in targetArtists && usedArtists.add(primary)) {
                    val track = entry.toPlaybackTrackInfo()
                    if (!OurWaveRanker.isLivePerformanceTrack(track)) {
                        matched.add(track)
                        if (matched.size >= 2) break
                    }
                }
            }
            if (matched.size < 2 && collectionSignals.fallbackSeedTracks.isNotEmpty()) {
                for (track in collectionSignals.fallbackSeedTracks) {
                    val primary = track.artists.firstOrNull()?.name?.trim()?.lowercase().orEmpty()
                    if (primary in targetArtists && usedArtists.add(primary) && !OurWaveRanker.isLivePerformanceTrack(track)) {
                        matched.add(track)
                        if (matched.size >= 2) break
                    }
                }
            }
            if (matched.isEmpty()) {
                val map = getArtistVectorMap()
                val medoidName = if (map != null && scene.medoidSlot in 0 until map.artistCount) {
                    map.displayName(scene.medoidSlot)
                } else {
                    scene.anchorArtistNames.firstOrNull().orEmpty()
                }
                val ymArtistId = if (map != null && scene.medoidSlot in 0 until map.artistCount) {
                    map.ymArtistId(scene.medoidSlot)
                } else {
                    0L
                }
                if (medoidName.isNotBlank()) {
                    matched.add(
                        FullTrackInfo(
                            id = "scene:${scene.medoidSlot}",
                            title = scene.title,
                            artists = listOf(FullArtistInfo(id = ymArtistId, name = medoidName)),
                            available = true,
                        )
                    )
                }
            }
            matched
        }
    }

    fun refreshRemotePersonalPack(
        force: Boolean,
        allowYandex: Boolean,
        allowYouTube: Boolean,
        aiFilterMode: AiFilterMode,
        likedArtists: List<FullArtistInfo>,
    ) {
        val map = getArtistVectorMap()
        val allowedSources = buildList {
            if (allowYandex) add("yandex")
            if (allowYouTube) add("youtube")
        }
        if (allowedSources.isEmpty()) return
        val now = currentTimeMillis()
        val likes = likedTracksStore.allEntriesSortedNewestFirst()
        val collectionVer = getCollectionVersion()
        val collectionSignals = getCollectionSignals()
        val aggTaste = tasteModelStore.snapshotAggregated()
        val explicitPositive = aggTaste.artistTaste.entries
            .asSequence()
            .filter { it.key.isNotBlank() && it.value.posW >= 0.45f && it.value.posW > it.value.negW * 1.5f }
            .associate { it.key to it.value.posW.coerceAtMost(3.0f) }
        val profile = OurWaveRanker.buildTasteProfile(
            likes = likes,
            implicitArtistScores = emptyMap(),
            nowMs = now,
            explicitPositiveArtists = explicitPositive,
            collectionSignals = collectionSignals,
        )
        val hidden = LinkedHashSet<String>().apply {
            hiddenRecommendationsStore.allHiddenArtists().forEach { add(it.name) }
            addAll(collectionSignals.dislikedArtistNames)
        }
        val clusters = tasteModelStore.clustersFor(
            map = map,
            likesVersion = likedTracksStore.currentMutationVersion,
            getLikes = { likes },
            hiddenVersion = hiddenRecommendationsStore.revision + collectionVer * 31L,
            getHiddenArtists = { hidden },
            collectionVersion = collectionVer,
            getCollectionSignals = { collectionSignals },
        )
        val tasteArtists = RemoteWaveRequestBuilder.buildRemoteTasteArtists(
            profile = profile,
            likes = likes,
            aggTaste = aggTaste,
            sessionMood = OurWaveSessionSnapshot.EMPTY,
            vectorMap = map,
            limit = RecSysWaveClient.MAX_TASTE_ARTISTS,
            clusters = clusters,
            collectionSignals = collectionSignals,
        )
        val clusterAnchors = RemoteWaveRequestBuilder().buildClusterAnchors(map, clusters)
        val allowedAiIds = getPrioritizedAllowedAiArtistIds()
            .ifEmpty {
                likedArtists.mapNotNull {
                    it.id.takeIf { id -> id > 0L && id <= Int.MAX_VALUE }?.toInt()
                }
            }
            .take(100)
        remoteWaveCoordinator.scheduleBackgroundMaintenance(
            vectorMap = map,
            tasteArtists = tasteArtists,
            clusterAnchors = clusterAnchors,
            dislikedArtists = hidden.toList(),
            allowedSources = allowedSources,
            aiFilterMode = aiFilterMode,
            allowedAiArtistIds = allowedAiIds,
            forcePersonalPack = force,
        )
    }

    fun buildCurrentTrackWaveCandidate(
        track: FullTrackInfo?,
        hasYandexAccessToken: Boolean,
    ): WaveThemeOption? {
        if (track == null) return null
        val artist = track.artists.joinToString(", ") { it.name }.takeIf { it.isNotBlank() }
        val cleanId = track.id.substringBefore(':').trim()
        val isYandexNumeric = !track.isLocal && cleanId.isNotBlank() && cleanId.toLongOrNull() != null
        val seed = if (isYandexNumeric && hasYandexAccessToken) {
            "track:$cleanId"
        } else {
            OurWaveSeeds.trackSeed(track.id)
        }
        return WaveThemeOption(
            id = seed,
            title = "Похожее на «${track.title}»",
            seeds = listOf(seed),
            categoryId = "track",
            subtitle = artist,
            isPersonal = true,
        )
    }

    fun buildSuggestedWaveArtists(
        likedArtists: List<FullArtistInfo>,
        wavePastTracks: List<FullTrackInfo>,
        loadedTracks: List<FullTrackInfo>,
    ): List<WaveThemeOption> {
        val result = mutableListOf<WaveThemeOption>()
        val seenIds = mutableSetOf<Long>()
        fun tryAdd(artist: FullArtistInfo) {
            if (artist.id <= 0L || artist.name.isBlank() || !seenIds.add(artist.id)) return
            result.add(
                WaveThemeOption(
                    id = "artist:${artist.id}",
                    title = artist.name,
                    seeds = listOf("artist:${artist.id}"),
                    categoryId = "artist",
                    subtitle = "Похожее на артиста",
                    isPersonal = true,
                )
            )
        }
        likedArtists.forEach(::tryAdd)
        wavePastTracks.asReversed().forEach { it.artists.forEach(::tryAdd) }
        loadedTracks.take(20).forEach { it.artists.forEach(::tryAdd) }
        return result.take(6)
    }

    fun collectGenreAffinityWeights(
        recentThematicWaves: List<ThematicWavePreset>,
        personalWaveStations: List<WaveThemeOption>,
        currentTrack: FullTrackInfo?,
        wavePastTracks: List<FullTrackInfo>,
        loadedTracks: List<FullTrackInfo>,
        likedTrackIds: Set<String>,
    ): Map<String, Int> {
        val weights = mutableMapOf<String, Int>()
        fun addTag(rawTag: String?, weight: Int) {
            val clean = rawTag?.trim()?.lowercase()?.removePrefix("genre:")?.takeIf { it.isNotBlank() } ?: return
            weights[clean] = (weights[clean] ?: 0) + weight
        }

        recentThematicWaves.forEach { preset ->
            preset.seeds.filter { it.startsWith("genre:", ignoreCase = true) }.forEach { addTag(it, 8) }
        }
        personalWaveStations.filter { it.categoryId == "genre" }.forEach { station ->
            station.seeds.filter { it.startsWith("genre:", ignoreCase = true) }.forEach { addTag(it, 5) }
        }
        currentTrack?.albums?.forEach { addTag(it.genre, 3) }
        (wavePastTracks + loadedTracks.take(40)).forEach { track ->
            val boost = if (track.id in likedTrackIds || track.realId?.let { it in likedTrackIds } == true) 3 else 1
            track.albums.forEach { addTag(it.genre, boost) }
        }
        return weights
    }
}
