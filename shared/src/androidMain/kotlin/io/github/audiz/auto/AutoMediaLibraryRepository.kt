package io.github.audiz.auto

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import io.github.audiz.DispatcherIO
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.SearchViewModel
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.getTracksFromLocalPaths
import io.github.audiz.likes.toLikedTrackEntry
import io.github.audiz.loadEditorialShowcaseCache
import io.github.audiz.loadLocalPlaylists
import io.github.audiz.loadPersonalPlaylistsCache
import io.github.audiz.loadPlaylistTracksCache
import io.github.audiz.loadUserPlaylistsCache
import io.github.audiz.loadWaveCatalogCache
import io.github.audiz.models.ChartCollection
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.LocalSourceType
import io.github.audiz.models.NewReleaseAlbum
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.ThematicWavePreset
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.models.isLocal
import io.github.audiz.savePlaylistTracksCache
import io.github.audiz.scanDownloadedTracks
import io.github.audiz.shared.R
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.OurWaveSeeds
import io.github.audiz.wave.TasteSceneKind
import io.github.audiz.wave.TasteSceneWave
import io.github.audiz.wave.WaveManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ResolvedAutoCollection(
    val title: String,
    val tracks: List<FullTrackInfo>,
    val allTrackIds: List<String> = tracks.map { it.id },
    val cacheKey: String? = null,
    val isDownloaded: Boolean = false,
    val userPlaylist: PlaylistInfo? = null,
    val queueSource: CustomMediaSource? = null,
    val queueFolderPath: String? = null,
    val session: LastPlaybackSession? = null,
    val fetchedAtMs: Long = System.currentTimeMillis(),
)

@OptIn(UnstableApi::class)
internal class AutoMediaLibraryRepository(
    private val context: Context,
    private val getViewModel: () -> SearchViewModel?,
) {
    companion object {
        private const val TAG = "AutoMediaLibrary"
        private const val MAX_COLLECTION_CACHE = 24
        private const val MAX_SEARCH_CACHE = 16
        private const val REMOTE_COLLECTION_TTL_MS = 60_000L
        private const val LOCAL_COLLECTION_TTL_MS = 10_000L
        private const val REMOTE_FETCH_TIMEOUT_MS = 8_000L
        private const val SEARCH_TIMEOUT_MS = 6_000L
        private const val MAX_TRACKS_PER_COLLECTION = 200
        private const val MAX_FRESH_TRACKS_ON_HOME = 15
        private const val EXTRA_SEARCH_SUPPORTED = "android.media.browse.SEARCH_SUPPORTED"
        private const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"
    }

    private val cacheLock = Any()
    private val collectionCache = object : LinkedHashMap<String, ResolvedAutoCollection>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedAutoCollection>?): Boolean =
            size > MAX_COLLECTION_CACHE
    }
    private val searchResultsCache = object : LinkedHashMap<String, List<MediaItem>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MediaItem>>?): Boolean =
            size > MAX_SEARCH_CACHE
    }
    private val searchTracksById = object : LinkedHashMap<String, FullTrackInfo>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FullTrackInfo>?): Boolean =
            size > 256
    }

    fun buildRootParams(): LibraryParams {
        val extras = Bundle().apply {
            putBoolean(EXTRA_SEARCH_SUPPORTED, true)
            putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED, true)
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
            putInt(
                MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
        }
        return LibraryParams.Builder().setExtras(extras).build()
    }

    fun getLibraryRootItem(params: LibraryParams?): MediaItem {
        val rootId = when {
            params?.isRecent == true -> AutoMediaId.RecentRoot
            params?.isSuggested == true -> AutoMediaId.SuggestedRoot
            else -> AutoMediaId.Root
        }
        val title = when (rootId) {
            AutoMediaId.RecentRoot -> "Недавнее"
            AutoMediaId.SuggestedRoot -> "Рекомендации"
            else -> "YamSync"
        }
        return browsableItem(
            id = rootId,
            title = title,
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        )
    }

    suspend fun getChildren(parentId: String, page: Int, pageSize: Int): List<MediaItem> {
        val parsed = AutoMediaId.parse(parentId) ?: return emptyList()
        val allItems = when (parsed) {
            AutoMediaId.Root -> buildRootTabs()
            AutoMediaId.RecentRoot -> buildRecentItems()
            AutoMediaId.SuggestedRoot -> buildSuggestedItems()
            AutoMediaId.TabHome -> buildHomeItems()
            AutoMediaId.TabWaves -> buildWavesItems()
            AutoMediaId.TabLibrary -> buildLibraryItems()
            AutoMediaId.TabExplore -> buildExploreItems()
            is AutoMediaId.WaveCategory -> buildWaveCategoryItems(parsed.categoryId)
            AutoMediaId.WaveSuggestedArtists -> buildSuggestedArtistWaveItems()
            AutoMediaId.ActiveQueue -> buildActiveQueueItems()
            is AutoMediaId.CustomSourceNode -> buildCustomSourceChildren(parsed)
            is AutoMediaId.FolderNode -> buildFolderChildren(parsed)
            AutoMediaId.Likes,
            AutoMediaId.History,
            AutoMediaId.Downloaded,
            is AutoMediaId.PersonalPlaylist,
            is AutoMediaId.UserPlaylist,
            is AutoMediaId.EditorialPlaylist,
            is AutoMediaId.LocalPlaylistNode,
            is AutoMediaId.ChartNode,
            is AutoMediaId.NewReleaseAlbumNode,
            is AutoMediaId.ArtistNode -> buildCollectionTrackItems(parsed)
            else -> emptyList()
        }
        return paginate(allItems, page, pageSize)
    }

    suspend fun getItem(mediaId: String): MediaItem? {
        val parsed = AutoMediaId.parse(mediaId) ?: return null
        return when (parsed) {
            AutoMediaId.Root, AutoMediaId.RecentRoot, AutoMediaId.SuggestedRoot ->
                getLibraryRootItem(
                    LibraryParams.Builder()
                        .setRecent(parsed == AutoMediaId.RecentRoot)
                        .setSuggested(parsed == AutoMediaId.SuggestedRoot)
                        .build()
                )
            AutoMediaId.TabHome -> buildRootTabs()[0]
            AutoMediaId.TabWaves -> buildRootTabs()[1]
            AutoMediaId.TabLibrary -> buildRootTabs()[2]
            AutoMediaId.TabExplore -> buildRootTabs()[3]
            AutoMediaId.ResumeLastSession -> buildRecentItems().firstOrNull()
            AutoMediaId.WaveDefault -> playableWaveItem(AutoMediaId.WaveDefault, "Моя Волна", "Персональный поток", AutoIcon.WAVES)
            AutoMediaId.WaveOurPersonal -> playableWaveItem(AutoMediaId.WaveOurPersonal, "Наша Волна", "По лайкам, истории и библиотеке", AutoIcon.OUR_WAVE)
            AutoMediaId.WaveOurDiscover -> playableWaveItem(AutoMediaId.WaveOurDiscover, "Открытия", "Свежие похожие треки", AutoIcon.DISCOVER)
            AutoMediaId.WaveOurOffline -> playableWaveItem(AutoMediaId.WaveOurOffline, "Офлайн-волна", "Умный поток с диска", AutoIcon.OFFLINE_WAVE)
            AutoMediaId.WaveOurLibrary -> playableWaveItem(AutoMediaId.WaveOurLibrary, "Только моё", "Любимые, плейлисты и диск", AutoIcon.LIKES)
            AutoMediaId.WaveOurLibraryPlusOne -> playableWaveItem(AutoMediaId.WaveOurLibraryPlusOne, "Моё +1", "Моя музыка и близкие треки", AutoIcon.SCENE)
            is AutoMediaId.SearchTrack -> findSearchTrack(parsed.trackId)?.let { trackToMediaItem(parsed, it) }
            is AutoMediaId.TrackInCollection -> {
                val collection = resolveCollection(parsed.containerId)
                val track = collection?.tracks?.firstOrNull { it.id == parsed.trackId || it.realId == parsed.trackId }
                track?.let { trackToMediaItem(parsed, it) }
            }
            else -> null
        }
    }

    suspend fun search(rawQuery: String): Int {
        val query = rawQuery.trim()
        if (query.isEmpty()) return 0
        val normKey = query.lowercase()
        val results = executeSearch(query)
        synchronized(cacheLock) {
            searchResultsCache[normKey] = results
        }
        return results.size
    }

    suspend fun getSearchResult(rawQuery: String, page: Int, pageSize: Int): List<MediaItem> {
        val query = rawQuery.trim()
        if (query.isEmpty()) return emptyList()
        val normKey = query.lowercase()
        val cached = synchronized(cacheLock) { searchResultsCache[normKey] }
        val items = cached ?: executeSearch(query).also { found ->
            synchronized(cacheLock) { searchResultsCache[normKey] = found }
        }
        return paginate(items, page, pageSize)
    }

    fun findSearchTrack(trackId: String): FullTrackInfo? = synchronized(cacheLock) {
        searchTracksById[trackId]
    }

    fun invalidateCollectionCache() {
        synchronized(cacheLock) {
            collectionCache.clear()
        }
    }

    suspend fun resolveCollection(containerId: String): ResolvedAutoCollection? {
        val parsed = AutoMediaId.parse(containerId) ?: return null
        return resolveCollection(parsed)
    }

    suspend fun resolveCollection(node: AutoMediaId): ResolvedAutoCollection? {
        val cacheKey = node.encode()
        val ttl = when (node) {
            AutoMediaId.Downloaded,
            AutoMediaId.Likes,
            AutoMediaId.History,
            is AutoMediaId.LocalPlaylistNode,
            is AutoMediaId.CustomSourceNode,
            is AutoMediaId.FolderNode -> LOCAL_COLLECTION_TTL_MS
            else -> REMOTE_COLLECTION_TTL_MS
        }
        synchronized(cacheLock) {
            val cached = collectionCache[cacheKey]
            if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs <= ttl) {
                return cached
            }
        }
        val vm = getViewModel() ?: return null
        val resolved = fetchCollection(vm, node) ?: return null
        synchronized(cacheLock) {
            collectionCache[cacheKey] = resolved
        }
        return resolved
    }

    private fun buildRootTabs(): List<MediaItem> = listOf(
        browsableItem(
            id = AutoMediaId.TabHome,
            title = "Главная",
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
            artworkUri = AutoArtworkRegistry.tabResourceUri(context, R.drawable.ic_auto_tab_home),
        ),
        browsableItem(
            id = AutoMediaId.TabWaves,
            title = "Волны",
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_RADIO_STATIONS,
            artworkUri = AutoArtworkRegistry.tabResourceUri(context, R.drawable.ic_auto_tab_waves),
        ),
        browsableItem(
            id = AutoMediaId.TabLibrary,
            title = "Медиатека",
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_PLAYLISTS,
            artworkUri = AutoArtworkRegistry.tabResourceUri(context, R.drawable.ic_auto_tab_library),
        ),
        browsableItem(
            id = AutoMediaId.TabExplore,
            title = "Обзор",
            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ALBUMS,
            artworkUri = AutoArtworkRegistry.tabResourceUri(context, R.drawable.ic_auto_tab_explore),
        ),
    )

    private suspend fun buildRecentItems(): List<MediaItem> {
        val snap = captureSnapshot() ?: return fallbackRecentFromBridge()
        if (snap.playerTitle.isNotBlank()) {
            val coverUri = if (MediaPlaybackBridge.currentArtworkBitmap != null) {
                AutoArtworkRegistry.currentArtworkUri(context)
            } else {
                AutoArtworkRegistry.registerCoverUri(context, snap.playerCoverUri, snap.playerTrackId)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.CONTINUE)
            }
            return listOf(
                playableItem(
                    id = AutoMediaId.ResumeLastSession,
                    title = snap.playerTitle,
                    subtitle = snap.playerArtist.ifBlank { "YamSync" },
                    mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                    artworkUri = coverUri,
                )
            )
        }
        val session = snap.lastSession
        if (session != null) {
            val title = session.lastTrackTitle?.takeIf { it.isNotBlank() }
                ?: session.title?.takeIf { it.isNotBlank() }
                ?: session.waveTitle?.takeIf { it.isNotBlank() }
                ?: "Продолжить"
            val subtitle = session.lastArtistName?.takeIf { it.isNotBlank() }
                ?: session.title?.takeIf { it.isNotBlank() && it != title }
                ?: "YamSync"
            val coverUri = AutoArtworkRegistry.registerCoverUri(context, session.lastCoverUri, session.lastTrackId)
                ?: AutoArtworkRegistry.iconUri(context, AutoIcon.CONTINUE)
            return listOf(
                playableItem(
                    id = AutoMediaId.ResumeLastSession,
                    title = title,
                    subtitle = subtitle,
                    mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                    artworkUri = coverUri,
                )
            )
        }
        return listOf(
            playableWaveItem(
                id = if (snap.hasYandexToken) AutoMediaId.WaveDefault else AutoMediaId.WaveOurPersonal,
                title = if (snap.hasYandexToken) "Моя Волна" else "Наша Волна",
                subtitle = "Персональный поток",
                icon = if (snap.hasYandexToken) AutoIcon.WAVES else AutoIcon.OUR_WAVE,
            )
        )
    }

    private fun fallbackRecentFromBridge(): List<MediaItem> {
        val title = MediaPlaybackBridge.currentTitle
        if (title.isBlank()) return emptyList()
        val coverUri = if (MediaPlaybackBridge.currentArtworkBitmap != null) {
            AutoArtworkRegistry.currentArtworkUri(context)
        } else {
            AutoArtworkRegistry.registerCoverUri(context, MediaPlaybackBridge.currentCoverUri, MediaPlaybackBridge.currentTrackId)
                ?: AutoArtworkRegistry.iconUri(context, AutoIcon.CONTINUE)
        }
        return listOf(
            playableItem(
                id = AutoMediaId.ResumeLastSession,
                title = title,
                subtitle = MediaPlaybackBridge.currentArtist.ifBlank { "YamSync" },
                mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                artworkUri = coverUri,
            )
        )
    }

    private suspend fun buildSuggestedItems(): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        val items = mutableListOf<MediaItem>()
        buildContinueItem(snap, group = null)?.let(items::add)
        if (snap.hasYandexToken) {
            items.add(playableWaveItem(AutoMediaId.WaveDefault, "Моя Волна", snap.activeWaveSubtitle ?: "Поток Яндекс Музыки", AutoIcon.WAVES))
        }
        items.add(playableWaveItem(AutoMediaId.WaveOurPersonal, "Наша Волна", "По лайкам, истории и библиотеке", AutoIcon.OUR_WAVE))
        items.add(playableWaveItem(AutoMediaId.WaveOurOffline, "Офлайн-волна", "Умный поток с диска", AutoIcon.OFFLINE_WAVE))
        snap.dailyTasteScenes.take(3).forEach { scene ->
            items.add(tasteSceneToItem(scene, group = null))
        }
        snap.personalPlaylists.take(3).forEach { personal ->
            personalPlaylistToItem(personal, group = null)?.let(items::add)
        }
        return items
    }

    private suspend fun buildHomeItems(): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        val items = mutableListOf<MediaItem>()

        val quickGroup = "Быстрый запуск"
        buildContinueItem(snap, group = quickGroup)?.let(items::add)
        if (snap.hasYandexToken) {
            items.add(
                playableWaveItem(
                    id = AutoMediaId.WaveDefault,
                    title = "Моя Волна",
                    subtitle = snap.activeWaveSubtitle ?: "Персональный поток",
                    icon = AutoIcon.WAVES,
                    group = quickGroup,
                )
            )
        }
        items.add(
            playableWaveItem(
                id = AutoMediaId.WaveOurPersonal,
                title = "Наша Волна",
                subtitle = "По лайкам, истории и библиотеке",
                icon = AutoIcon.OUR_WAVE,
                group = quickGroup,
            )
        )
        items.add(
            playableWaveItem(
                id = AutoMediaId.WaveOurOffline,
                title = "Офлайн-волна",
                subtitle = "Умный поток с диска без интернета",
                icon = AutoIcon.OFFLINE_WAVE,
                group = quickGroup,
            )
        )
        items.add(
            playableWaveItem(
                id = AutoMediaId.WaveOurDiscover,
                title = "Открытия",
                subtitle = "Свежие похожие треки",
                icon = AutoIcon.DISCOVER,
                group = quickGroup,
            )
        )

        if (snap.dailyTasteScenes.isNotEmpty()) {
            val sceneGroup = "Сцены дня"
            for (scene in snap.dailyTasteScenes) {
                items.add(tasteSceneToItem(scene, group = sceneGroup))
            }
        }

        val personalList = snap.personalPlaylists.ifEmpty {
            withContext(DispatcherIO) { loadPersonalPlaylistsCache(snap.storagePath) }
        }
        if (personalList.isNotEmpty()) {
            val personalGroup = "Для вас"
            for (personal in personalList) {
                personalPlaylistToItem(personal, group = personalGroup)?.let(items::add)
            }
        }

        if (snap.recentThematicWaves.isNotEmpty()) {
            val recentGroup = "Недавние волны"
            for (preset in snap.recentThematicWaves) {
                items.add(
                    playableWaveItem(
                        id = AutoMediaId.WaveSeeds(preset.seeds, preset.title),
                        title = preset.title,
                        subtitle = preset.subTitle ?: "Недавняя волна",
                        icon = AutoIcon.WAVES,
                        group = recentGroup,
                    )
                )
            }
        }

        if (snap.homeFreshTracks.isNotEmpty()) {
            val freshGroup = "Свежие треки"
            for (track in snap.homeFreshTracks.take(MAX_FRESH_TRACKS_ON_HOME)) {
                items.add(trackToMediaItem(AutoMediaId.HomeFreshTrack(track.id), track, group = freshGroup))
            }
        }

        return items
    }

    private suspend fun buildWavesItems(): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        val items = mutableListOf<MediaItem>()

        val streamsGroup = "Потоки"
        if (snap.hasYandexToken) {
            items.add(
                playableWaveItem(
                    id = AutoMediaId.WaveDefault,
                    title = "Моя Волна",
                    subtitle = snap.activeWaveSubtitle ?: "Поток Яндекс Музыки",
                    icon = AutoIcon.WAVES,
                    group = streamsGroup,
                )
            )
        }
        items.add(
            playableWaveItem(
                id = AutoMediaId.WaveOurPersonal,
                title = "Наша Волна",
                subtitle = "По лайкам, истории и библиотеке",
                icon = AutoIcon.OUR_WAVE,
                group = streamsGroup,
            )
        )
        items.add(
            playableWaveItem(
                id = AutoMediaId.WaveOurDiscover,
                title = "Открытия",
                subtitle = "Свежие похожие треки без повторов",
                icon = AutoIcon.DISCOVER,
                group = streamsGroup,
            )
        )
        items.add(
            playableWaveItem(
                id = AutoMediaId.WaveOurOffline,
                title = "Офлайн-волна",
                subtitle = "Умный поток с диска без интернета",
                icon = AutoIcon.OFFLINE_WAVE,
                group = streamsGroup,
            )
        )

        val currentTrackCandidate = snap.currentWaveTrackCandidate
        if (currentTrackCandidate != null && !snap.playerTrackId.isNullOrBlank()) {
            items.add(
                playableWaveItem(
                    id = AutoMediaId.WaveCurrentTrack(snap.playerTrackId),
                    title = currentTrackCandidate.title,
                    subtitle = currentTrackCandidate.subtitle ?: "Волна по текущему треку",
                    icon = AutoIcon.SCENE,
                    group = streamsGroup,
                )
            )
        }

        val libraryScenes = snap.dailyTasteScenes.filter {
            it.kind == TasteSceneKind.MY_WAVE ||
                it.kind == TasteSceneKind.LIBRARY_ONLY ||
                it.kind == TasteSceneKind.LIBRARY_PLUS_ONE
        }
        for (scene in libraryScenes) {
            items.add(tasteSceneToItem(scene, group = streamsGroup))
        }

        val tasteScenes = snap.dailyTasteScenes.filter { it.kind == TasteSceneKind.TASTE_SCENE }
        if (tasteScenes.isNotEmpty()) {
            val sceneGroup = "Сцены дня"
            for (scene in tasteScenes) {
                items.add(tasteSceneToItem(scene, group = sceneGroup))
            }
        }

        if (snap.recentThematicWaves.isNotEmpty()) {
            val recentGroup = "Недавние"
            for (preset in snap.recentThematicWaves) {
                items.add(
                    playableWaveItem(
                        id = AutoMediaId.WaveSeeds(preset.seeds, preset.title),
                        title = preset.title,
                        subtitle = preset.subTitle ?: "Недавняя волна",
                        icon = AutoIcon.WAVES,
                        group = recentGroup,
                    )
                )
            }
        }

        val cachedWaveCatalog = if (snap.personalWaveStations.isEmpty() && snap.waveCategories.isEmpty()) {
            withContext(DispatcherIO) { loadWaveCatalogCache(snap.storagePath) }
        } else {
            null
        }
        val personalStations = snap.personalWaveStations.ifEmpty { cachedWaveCatalog?.personalStations.orEmpty() }
        if (personalStations.isNotEmpty()) {
            val stationsGroup = "Мои станции"
            for (station in personalStations) {
                val artUri = AutoArtworkRegistry.registerCoverUri(context, station.imageUri)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.WAVES)
                items.add(
                    playableItem(
                        id = AutoMediaId.WaveSeeds(station.seeds, station.title),
                        title = station.title,
                        subtitle = station.subtitle ?: "Персональная станция",
                        mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION,
                        artworkUri = artUri,
                        group = stationsGroup,
                    )
                )
            }
        }

        val categories = snap.waveCategories
            .ifEmpty { cachedWaveCatalog?.categories.orEmpty() }
            .ifEmpty { WaveManager.LOCAL_FALLBACK_CATEGORIES }
        val categoriesGroup = "Темы и жанры"
        if (snap.suggestedWaveArtists.isNotEmpty()) {
            items.add(
                browsableItem(
                    id = AutoMediaId.WaveSuggestedArtists,
                    title = "По артистам",
                    subtitle = "${snap.suggestedWaveArtists.size} исполнителей",
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_ARTISTS,
                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.ARTIST),
                    group = categoriesGroup,
                )
            )
        }
        for (category in categories) {
            if (category.items.isEmpty()) continue
            val icon = when (category.id) {
                "mood" -> AutoIcon.SCENE
                "diversity" -> AutoIcon.DISCOVER
                else -> AutoIcon.WAVES
            }
            items.add(
                browsableItem(
                    id = AutoMediaId.WaveCategory(category.id),
                    title = category.title,
                    subtitle = "${category.items.size} вариантов",
                    mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_GENRES,
                    artworkUri = AutoArtworkRegistry.iconUri(context, icon),
                    group = categoriesGroup,
                )
            )
        }

        return items
    }

    private suspend fun buildWaveCategoryItems(categoryId: String): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        val categories = snap.waveCategories
            .ifEmpty { withContext(DispatcherIO) { loadWaveCatalogCache(snap.storagePath)?.categories.orEmpty() } }
            .ifEmpty { WaveManager.LOCAL_FALLBACK_CATEGORIES }
        val category = categories.firstOrNull { it.id == categoryId } ?: return emptyList()
        return category.items.map { option ->
            val artUri = AutoArtworkRegistry.registerCoverUri(context, option.imageUri)
                ?: AutoArtworkRegistry.iconUri(context, AutoIcon.WAVES)
            playableItem(
                id = AutoMediaId.WaveSeeds(option.seeds, option.title),
                title = option.title,
                subtitle = option.subtitle ?: category.title,
                mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION,
                artworkUri = artUri,
            )
        }
    }

    private suspend fun buildSuggestedArtistWaveItems(): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        return snap.suggestedWaveArtists.map { artist ->
            val artUri = AutoArtworkRegistry.registerCoverUri(context, artist.imageUri)
                ?: AutoArtworkRegistry.iconUri(context, AutoIcon.ARTIST)
            playableItem(
                id = AutoMediaId.WaveSeeds(artist.seeds, artist.title),
                title = artist.title,
                subtitle = artist.subtitle ?: "Волна по артисту",
                mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION,
                artworkUri = artUri,
            )
        }
    }

    private suspend fun buildLibraryItems(): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        val items = mutableListOf<MediaItem>()

        val mainGroup = "Моя музыка"
        items.add(
            browsableItem(
                id = AutoMediaId.Likes,
                title = "Мне нравится",
                subtitle = if (snap.likedTracksCount > 0) formatTrackCount(snap.likedTracksCount) else "Избранные треки",
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.LIKES),
                group = mainGroup,
            )
        )
        items.add(
            browsableItem(
                id = AutoMediaId.Downloaded,
                title = "Загруженная музыка",
                subtitle = "Офлайн на устройстве",
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.DOWNLOADED),
                group = mainGroup,
            )
        )
        items.add(
            browsableItem(
                id = AutoMediaId.History,
                title = "История прослушиваний",
                subtitle = "Недавно сыгранные треки",
                mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.HISTORY),
                group = mainGroup,
            )
        )
        if (snap.hasPlaybackQueue) {
            items.add(
                browsableItem(
                    id = AutoMediaId.ActiveQueue,
                    title = "Текущая очередь",
                    subtitle = snap.queueTitle.ifBlank { "Сейчас в очереди" },
                    mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.QUEUE),
                    group = mainGroup,
                )
            )
        }

        val userLists = snap.userPlaylists.ifEmpty {
            withContext(DispatcherIO) { loadUserPlaylistsCache(snap.storagePath) }
        }
        if (userLists.isNotEmpty()) {
            val cloudGroup = "Мои плейлисты"
            for (playlist in userLists) {
                val artUri = AutoArtworkRegistry.registerCoverUri(context, playlist.coverUri)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.PLAYLIST)
                items.add(
                    browsableItem(
                        id = AutoMediaId.UserPlaylist(
                            uid = playlist.uid,
                            kind = playlist.kind ?: 0L,
                            uuid = playlist.playlistUuid.orEmpty(),
                        ),
                        title = playlist.title.ifBlank { "Плейлист" },
                        subtitle = if (playlist.trackCount > 0) formatTrackCount(playlist.trackCount) else "Плейлист",
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        artworkUri = artUri,
                        group = cloudGroup,
                    )
                )
            }
        }

        val localLists = snap.localPlaylists.ifEmpty {
            withContext(DispatcherIO) { loadLocalPlaylists(snap.storagePath) }
        }
        if (localLists.isNotEmpty()) {
            val offlineGroup = "Офлайн-плейлисты"
            for (playlist in localLists) {
                val firstTrackPath = playlist.trackPaths.firstOrNull()
                val artUri = firstTrackPath?.let { AutoArtworkRegistry.registerCoverUri(context, "local:$it") }
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.DOWNLOADED)
                items.add(
                    browsableItem(
                        id = AutoMediaId.LocalPlaylistNode(playlist.id),
                        title = playlist.title,
                        subtitle = formatTrackCount(playlist.trackPaths.size),
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        artworkUri = artUri,
                        group = offlineGroup,
                    )
                )
            }
        }

        if (snap.customMediaSources.isNotEmpty()) {
            val foldersGroup = "Папки и файлы"
            for (source in snap.customMediaSources) {
                val subtitle = when (source.type) {
                    LocalSourceType.FOLDER -> if (source.trackCount > 0) formatTrackCount(source.trackCount) else "Папка"
                    LocalSourceType.PLAYLIST_FILE -> "Плейлист M3U"
                    LocalSourceType.SINGLE_FILE -> "Аудиофайл"
                }
                if (source.type == LocalSourceType.SINGLE_FILE) {
                    val containerId = AutoMediaId.CustomSourceNode(source.id).encode()
                    items.add(
                        playableItem(
                            id = AutoMediaId.PlayCollection(containerId, shuffle = false),
                            title = source.name,
                            subtitle = subtitle,
                            mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                            artworkUri = AutoArtworkRegistry.registerCoverUri(context, "local:${source.path}")
                                ?: AutoArtworkRegistry.iconUri(context, AutoIcon.FOLDER),
                            group = foldersGroup,
                            downloaded = true,
                        )
                    )
                } else {
                    items.add(
                        browsableItem(
                            id = AutoMediaId.CustomSourceNode(source.id),
                            title = source.name,
                            subtitle = subtitle,
                            mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                            artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.FOLDER),
                            group = foldersGroup,
                        )
                    )
                }
            }
        }

        return items
    }

    private suspend fun buildExploreItems(): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        val cachedShowcase = if (snap.editorialCharts.isEmpty() && snap.editorialPlaylists.isEmpty() && snap.combinedNewReleases.isEmpty()) {
            withContext(DispatcherIO) { loadEditorialShowcaseCache(snap.storagePath) }
        } else {
            null
        }
        val charts = snap.editorialCharts.ifEmpty { cachedShowcase?.charts.orEmpty() }
        val releases = snap.combinedNewReleases.ifEmpty { cachedShowcase?.newReleases.orEmpty() }
        val playlists = snap.editorialPlaylists.ifEmpty { cachedShowcase?.newPlaylists.orEmpty() }

        val items = mutableListOf<MediaItem>()

        if (charts.isNotEmpty()) {
            val chartsGroup = "Чарты"
            for (chart in charts) {
                val artUri = AutoArtworkRegistry.registerCoverUri(context, chart.coverUri)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.CHART)
                items.add(
                    browsableItem(
                        id = AutoMediaId.ChartNode(chart.chartId),
                        title = chart.title,
                        subtitle = chart.description?.takeIf { it.isNotBlank() }
                            ?: chart.trackCount.takeIf { it > 0 }?.let(::formatTrackCount)
                            ?: "Чарт",
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        artworkUri = artUri,
                        group = chartsGroup,
                    )
                )
            }
        }

        if (releases.isNotEmpty()) {
            val releasesGroup = "Новые релизы"
            for (release in releases.take(25)) {
                val artUri = AutoArtworkRegistry.registerCoverUri(context, release.coverUri)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.ALBUM)
                items.add(
                    browsableItem(
                        id = AutoMediaId.NewReleaseAlbumNode(release.id, release.externalBrowseId.orEmpty()),
                        title = release.title,
                        subtitle = release.artists.joinToString(", ").ifBlank {
                            release.year?.toString() ?: "Новый релиз"
                        },
                        mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                        artworkUri = artUri,
                        group = releasesGroup,
                    )
                )
            }
        }

        if (playlists.isNotEmpty()) {
            val editorialGroup = "Плейлисты редакции"
            for (playlist in playlists.take(25)) {
                val artUri = AutoArtworkRegistry.registerCoverUri(context, playlist.coverUri)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.PLAYLIST)
                items.add(
                    browsableItem(
                        id = AutoMediaId.EditorialPlaylist(
                            uid = playlist.uid,
                            kind = playlist.kind ?: 0L,
                            uuid = playlist.playlistUuid.orEmpty(),
                        ),
                        title = playlist.title.ifBlank { "Подборка" },
                        subtitle = playlist.description?.takeIf { it.isNotBlank() }
                            ?: playlist.trackCount.takeIf { it > 0 }?.let(::formatTrackCount)
                            ?: "Подборка",
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        artworkUri = artUri,
                        group = editorialGroup,
                    )
                )
            }
        }

        return items
    }

    private suspend fun buildActiveQueueItems(): List<MediaItem> {
        val vm = getViewModel() ?: return emptyList()
        val (tracks, currentIdx) = withContext(Dispatchers.Main.immediate) {
            vm.activeQueueWindow(maxBefore = 5, maxAfter = 45)
        }
        if (tracks.isEmpty()) return emptyList()
        return tracks.mapIndexed { idx, track ->
            val group = when {
                idx < currentIdx -> "Предыдущие"
                idx == currentIdx -> "Сейчас играет"
                else -> "Далее"
            }
            trackToMediaItem(AutoMediaId.QueueTrack(track.id), track, group = group)
        }
    }

    private suspend fun buildCustomSourceChildren(node: AutoMediaId.CustomSourceNode): List<MediaItem> {
        val vm = getViewModel() ?: return emptyList()
        val source = withContext(Dispatchers.Main.immediate) {
            vm.customMediaSources.firstOrNull { it.id == node.sourceId }
        } ?: return emptyList()

        if (source.type == LocalSourceType.FOLDER) {
            return buildFolderChildrenInternal(vm, source, source.path, node.encode())
        }
        return buildCollectionTrackItems(node)
    }

    private suspend fun buildFolderChildren(node: AutoMediaId.FolderNode): List<MediaItem> {
        val vm = getViewModel() ?: return emptyList()
        val source = withContext(Dispatchers.Main.immediate) {
            vm.customMediaSources.firstOrNull { it.id == node.sourceId }
        } ?: return emptyList()
        return buildFolderChildrenInternal(vm, source, node.path, node.encode())
    }

    private suspend fun buildFolderChildrenInternal(
        vm: SearchViewModel,
        source: CustomMediaSource,
        folderPath: String,
        containerId: String,
    ): List<MediaItem> {
        val listing = withContext(DispatcherIO) {
            vm.localMediaManager.browseFolderAsync(folderPath, source.path)
        }
        val folderName = listing.currentPath.trimEnd('/').substringAfterLast('/').ifBlank { source.name }
        val items = mutableListOf<MediaItem>()

        if (listing.subfolders.isNotEmpty() || listing.tracks.isNotEmpty()) {
            val actionsGroup = "Воспроизведение"
            items.add(
                playableItem(
                    id = AutoMediaId.PlayCollection(containerId, shuffle = false),
                    title = "Слушать папку",
                    subtitle = folderName,
                    mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.PLAY),
                    group = actionsGroup,
                )
            )
            items.add(
                playableItem(
                    id = AutoMediaId.PlayCollection(containerId, shuffle = true),
                    title = "Перемешать папку",
                    subtitle = folderName,
                    mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.SHUFFLE),
                    group = actionsGroup,
                )
            )
        }

        if (listing.subfolders.isNotEmpty()) {
            val foldersGroup = "Папки"
            for (sub in listing.subfolders) {
                items.add(
                    browsableItem(
                        id = AutoMediaId.FolderNode(source.id, sub.path),
                        title = sub.name,
                        subtitle = if (sub.trackCount > 0) formatTrackCount(sub.trackCount) else "Папка",
                        mediaType = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
                        artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.FOLDER),
                        group = foldersGroup,
                    )
                )
            }
        }

        if (listing.tracks.isNotEmpty()) {
            if (listing.subfolders.isEmpty()) {
                val directCollection = ResolvedAutoCollection(
                    title = folderName,
                    tracks = listing.tracks,
                    isDownloaded = true,
                    queueSource = source,
                    queueFolderPath = folderPath,
                    session = LastPlaybackSession(
                        type = LastPlaybackType.CUSTOM_FOLDER,
                        sourceId = source.id,
                        path = folderPath,
                        title = folderName,
                        isRecursive = false,
                    ),
                )
                synchronized(cacheLock) {
                    collectionCache[containerId] = directCollection
                }
            }
            val tracksGroup = "Треки"
            for (track in listing.tracks.take(MAX_TRACKS_PER_COLLECTION)) {
                items.add(
                    trackToMediaItem(
                        id = AutoMediaId.TrackInCollection(containerId, track.id),
                        track = track,
                        group = tracksGroup,
                    )
                )
            }
        }

        return items
    }

    private suspend fun buildCollectionTrackItems(node: AutoMediaId): List<MediaItem> {
        val collection = resolveCollection(node) ?: return emptyList()
        if (collection.tracks.isEmpty()) return emptyList()
        val containerId = node.encode()
        val items = ArrayList<MediaItem>(collection.tracks.size.coerceAtMost(MAX_TRACKS_PER_COLLECTION) + 2)

        if (collection.tracks.size >= 2) {
            val actionsGroup = "Быстро"
            items.add(
                playableItem(
                    id = AutoMediaId.PlayCollection(containerId, shuffle = false),
                    title = "Слушать всё",
                    subtitle = formatTrackCount(collection.allTrackIds.size.coerceAtLeast(collection.tracks.size)),
                    mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.PLAY),
                    group = actionsGroup,
                )
            )
            items.add(
                playableItem(
                    id = AutoMediaId.PlayCollection(containerId, shuffle = true),
                    title = "Перемешать",
                    subtitle = collection.title,
                    mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.SHUFFLE),
                    group = actionsGroup,
                )
            )
        }

        val tracksGroup = if (collection.tracks.size >= 2) "Треки" else null
        for (track in collection.tracks.take(MAX_TRACKS_PER_COLLECTION)) {
            items.add(
                trackToMediaItem(
                    id = AutoMediaId.TrackInCollection(containerId, track.id),
                    track = track,
                    group = tracksGroup,
                )
            )
        }
        return items
    }

    private suspend fun fetchCollection(vm: SearchViewModel, node: AutoMediaId): ResolvedAutoCollection? {
        val storagePath = withContext(Dispatchers.Main.immediate) { vm.musicStoragePath }
        return when (node) {
            AutoMediaId.Downloaded -> {
                val tracks = withContext(DispatcherIO) { scanDownloadedTracks(storagePath) }
                ResolvedAutoCollection(
                    title = "Загруженная музыка",
                    tracks = tracks,
                    isDownloaded = true,
                    session = LastPlaybackSession(type = LastPlaybackType.DOWNLOADED, title = "Загруженная музыка"),
                )
            }
            AutoMediaId.Likes -> fetchLikesCollection(vm, storagePath)
            AutoMediaId.History -> fetchHistoryCollection(vm, storagePath)
            is AutoMediaId.LocalPlaylistNode -> {
                val playlist = withContext(Dispatchers.Main.immediate) {
                    vm.localPlaylists.firstOrNull { it.id == node.playlistId }
                } ?: withContext(DispatcherIO) {
                    loadLocalPlaylists(storagePath).firstOrNull { it.id == node.playlistId }
                } ?: return null
                val tracks = withContext(DispatcherIO) { getTracksFromLocalPaths(playlist.trackPaths) }
                ResolvedAutoCollection(
                    title = playlist.title,
                    tracks = tracks,
                    isDownloaded = true,
                    session = LastPlaybackSession(
                        type = LastPlaybackType.LOCAL_PLAYLIST,
                        id = playlist.id,
                        title = playlist.title,
                    ),
                )
            }
            is AutoMediaId.CustomSourceNode -> {
                val source = withContext(Dispatchers.Main.immediate) {
                    vm.customMediaSources.firstOrNull { it.id == node.sourceId }
                } ?: return null
                val tracks = withContext(DispatcherIO) { vm.localMediaManager.getTracksForSource(source) }
                ResolvedAutoCollection(
                    title = source.name,
                    tracks = tracks,
                    isDownloaded = true,
                    queueSource = if (source.type == LocalSourceType.FOLDER) source else null,
                    queueFolderPath = if (source.type == LocalSourceType.FOLDER) source.path else null,
                    session = LastPlaybackSession(
                        type = LastPlaybackType.CUSTOM_SOURCE,
                        sourceId = source.id,
                        path = source.path,
                        title = source.name,
                    ),
                )
            }
            is AutoMediaId.FolderNode -> {
                val source = withContext(Dispatchers.Main.immediate) {
                    vm.customMediaSources.firstOrNull { it.id == node.sourceId }
                }
                val folderName = node.path.trimEnd('/').substringAfterLast('/').ifBlank { source?.name ?: "Папка" }
                val tracks = withContext(DispatcherIO) { scanDownloadedTracks(node.path) }
                ResolvedAutoCollection(
                    title = folderName,
                    tracks = tracks,
                    isDownloaded = true,
                    queueSource = source,
                    queueFolderPath = node.path,
                    session = LastPlaybackSession(
                        type = LastPlaybackType.CUSTOM_FOLDER,
                        sourceId = source?.id,
                        path = node.path,
                        title = folderName,
                        isRecursive = true,
                    ),
                )
            }
            is AutoMediaId.PersonalPlaylist -> {
                val info = withContext(Dispatchers.Main.immediate) {
                    vm.personalPlaylists.firstOrNull {
                        (node.uuid.isNotBlank() && it.playlist?.playlistUuid == node.uuid) ||
                            (node.uid > 0L && node.kind > 0L && it.playlist?.uid == node.uid && it.playlist?.kind == node.kind)
                    }
                }
                val title = info?.displayTitle ?: "Подборка"
                fetchRemotePlaylistCollection(
                    vm = vm,
                    storagePath = storagePath,
                    uid = node.uid,
                    kind = node.kind,
                    uuid = node.uuid,
                    title = title,
                    userPlaylist = null,
                )
            }
            is AutoMediaId.UserPlaylist -> {
                val playlist = withContext(Dispatchers.Main.immediate) {
                    vm.userPlaylists.firstOrNull {
                        (node.uid > 0L && node.kind > 0L && it.uid == node.uid && it.kind == node.kind) ||
                            (node.uuid.isNotBlank() && it.playlistUuid == node.uuid)
                    }
                }
                val title = playlist?.title?.ifBlank { "Плейлист" } ?: "Плейлист"
                fetchRemotePlaylistCollection(
                    vm = vm,
                    storagePath = storagePath,
                    uid = node.uid,
                    kind = node.kind,
                    uuid = node.uuid,
                    title = title,
                    userPlaylist = playlist,
                )
            }
            is AutoMediaId.EditorialPlaylist -> {
                val playlist = withContext(Dispatchers.Main.immediate) {
                    vm.editorialPlaylists.firstOrNull {
                        (node.uid > 0L && node.kind > 0L && it.uid == node.uid && it.kind == node.kind) ||
                            (node.uuid.isNotBlank() && it.playlistUuid == node.uuid)
                    }
                }
                val title = playlist?.title?.ifBlank { "Подборка" } ?: "Подборка"
                fetchRemotePlaylistCollection(
                    vm = vm,
                    storagePath = storagePath,
                    uid = node.uid,
                    kind = node.kind,
                    uuid = node.uuid,
                    title = title,
                    userPlaylist = null,
                )
            }
            is AutoMediaId.ChartNode -> fetchChartCollection(vm, storagePath, node.chartId)
            is AutoMediaId.NewReleaseAlbumNode -> fetchAlbumCollection(vm, storagePath, node)
            is AutoMediaId.ArtistNode -> fetchArtistCollection(vm, storagePath, node.artistId)
            else -> null
        }
    }

    private suspend fun fetchLikesCollection(vm: SearchViewModel, storagePath: String): ResolvedAutoCollection {
        vm.playlistManager.awaitLikedStoreLoaded()
        val hasToken = withContext(Dispatchers.Main.immediate) { vm.currentAccessToken.isNotBlank() }
        val (yandexIds, yandexTracks) = if (hasToken) {
            try {
                withTimeoutOrNull(REMOTE_FETCH_TIMEOUT_MS) {
                    withContext(DispatcherIO) {
                        val uuid = vm.musicRepository.getLikesPlaylistUuid()
                        if (uuid.isBlank()) {
                            emptyList<String>() to emptyList()
                        } else {
                            vm.musicRepository.getPlaylistWithTracksByUuid(uuid)
                        }
                    }
                } ?: (emptyList<String>() to emptyList())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Likes fetch fallback to cache: ${e.message}")
                emptyList<String>() to emptyList()
            }
        } else {
            emptyList<String>() to emptyList()
        }

        val resolvedYandexTracks = if (yandexTracks.isNotEmpty()) {
            yandexTracks
        } else if (yandexIds.isNotEmpty()) {
            fetchTrackDetailsSafe(vm, yandexIds.take(100))
        } else {
            withContext(DispatcherIO) { loadPlaylistTracksCache(storagePath, "likes") }
        }

        if (yandexTracks.isNotEmpty()) {
            vm.playlistManager.likedTracksStore.mergeSyncedEntries(yandexTracks.map { it.toLikedTrackEntry() })
            withContext(DispatcherIO) {
                savePlaylistTracksCache(storagePath, "likes", yandexTracks)
            }
        }

        val yandexKeys = resolvedYandexTracks.mapTo(HashSet()) { it.toLikedTrackEntry().key }
        val yandexIdSet = yandexIds.mapTo(HashSet()) { normalizeCanonicalTrackId(it) }
        val localAndExternal = withContext(DispatcherIO) {
            vm.playlistManager.getLikedTracksForList().filter { track ->
                val entryKey = track.toLikedTrackEntry().key
                val normId = normalizeCanonicalTrackId(track.id)
                entryKey !in yandexKeys && normId !in yandexIdSet
            }
        }

        val merged = localAndExternal + resolvedYandexTracks
        val allIds = if (yandexIds.isNotEmpty()) {
            localAndExternal.map { it.id } + yandexIds
        } else {
            merged.map { it.id }
        }
        return ResolvedAutoCollection(
            title = "Мне нравится",
            tracks = merged,
            allTrackIds = allIds,
            cacheKey = "likes",
            session = LastPlaybackSession(type = LastPlaybackType.YANDEX_LIKES, title = "Мне нравится"),
        )
    }

    private suspend fun fetchHistoryCollection(vm: SearchViewModel, storagePath: String): ResolvedAutoCollection {
        val localTracks = vm.getLocalHistoryTracksSnapshot()
        val hasToken = withContext(Dispatchers.Main.immediate) { vm.currentAccessToken.isNotBlank() }
        val yandexIds = if (hasToken) {
            try {
                withTimeoutOrNull(REMOTE_FETCH_TIMEOUT_MS) {
                    withContext(DispatcherIO) { vm.musicRepository.getHistoryTrackIds() }
                }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val localIdSet = localTracks.mapTo(HashSet()) { normalizeCanonicalTrackId(it.id) }
        val extraIds = yandexIds.filter { normalizeCanonicalTrackId(it) !in localIdSet }
        val remoteTracks = if (extraIds.isNotEmpty()) {
            fetchTrackDetailsSafe(vm, extraIds.take(60))
        } else {
            emptyList()
        }
        val merged = (localTracks + remoteTracks).ifEmpty {
            withContext(DispatcherIO) { loadPlaylistTracksCache(storagePath, "history") }
        }
        return ResolvedAutoCollection(
            title = "История прослушиваний",
            tracks = merged,
            allTrackIds = (localTracks.map { it.id } + extraIds).ifEmpty { merged.map { it.id } },
            cacheKey = "history",
            session = LastPlaybackSession(type = LastPlaybackType.YANDEX_HISTORY, title = "История прослушиваний"),
        )
    }

    private suspend fun fetchRemotePlaylistCollection(
        vm: SearchViewModel,
        storagePath: String,
        uid: Long,
        kind: Long,
        uuid: String,
        title: String,
        userPlaylist: PlaylistInfo?,
    ): ResolvedAutoCollection {
        val cacheKey = when {
            uid > 0L && kind > 0L -> "playlist_${uid}_$kind"
            uuid.isNotBlank() -> "playlist_$uuid"
            else -> "playlist_$title"
        }
        val remoteResult = try {
            withTimeoutOrNull(REMOTE_FETCH_TIMEOUT_MS) {
                withContext(DispatcherIO) {
                    when {
                        uid > 0L && kind > 0L -> vm.musicRepository.getPlaylistWithTracksByUidKind(uid, kind)
                        uuid.isNotBlank() -> vm.musicRepository.getPlaylistWithTracksByUuid(uuid)
                        else -> emptyList<String>() to emptyList()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Playlist '$title' remote load failed: ${e.message}")
            null
        }

        val (ids, richTracks) = remoteResult ?: (emptyList<String>() to emptyList())
        val tracks = when {
            richTracks.isNotEmpty() -> {
                withContext(DispatcherIO) { savePlaylistTracksCache(storagePath, cacheKey, richTracks) }
                richTracks
            }
            ids.isNotEmpty() -> {
                val loaded = fetchTrackDetailsSafe(vm, ids.take(100))
                if (loaded.isNotEmpty()) {
                    withContext(DispatcherIO) { savePlaylistTracksCache(storagePath, cacheKey, loaded) }
                }
                loaded
            }
            else -> withContext(DispatcherIO) { loadPlaylistTracksCache(storagePath, cacheKey) }
        }
        val session = if (uid > 0L && kind > 0L) {
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_USER_PLAYLIST,
                uid = uid,
                kind = kind,
                uuid = uuid.ifBlank { null },
                title = title,
            )
        } else {
            LastPlaybackSession(
                type = LastPlaybackType.YANDEX_UUID,
                uuid = uuid.ifBlank { null },
                title = title,
            )
        }
        return ResolvedAutoCollection(
            title = title,
            tracks = tracks,
            allTrackIds = ids.ifEmpty { tracks.map { it.id } },
            cacheKey = cacheKey,
            userPlaylist = userPlaylist,
            session = session,
        )
    }

    private suspend fun fetchChartCollection(
        vm: SearchViewModel,
        storagePath: String,
        chartId: String,
    ): ResolvedAutoCollection {
        val resolvedId = chartId.ifBlank { "russia" }
        val preloaded = withContext(Dispatchers.Main.immediate) {
            vm.editorialCharts.firstOrNull { it.chartId == resolvedId }
        }
        val cacheKey = "chart_$resolvedId"
        val chart = if (preloaded != null && preloaded.tracks.size >= 15) {
            preloaded
        } else {
            try {
                withTimeoutOrNull(REMOTE_FETCH_TIMEOUT_MS) {
                    withContext(DispatcherIO) { vm.musicRepository.getChart(resolvedId) }
                } ?: preloaded
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                preloaded
            }
        }
        val title = chart?.title?.ifBlank { "Чарт" } ?: "Чарт"
        val tracks = chart?.tracks?.map { it.track }?.takeIf { it.isNotEmpty() }?.also { loaded ->
            withContext(DispatcherIO) { savePlaylistTracksCache(storagePath, cacheKey, loaded) }
        } ?: withContext(DispatcherIO) { loadPlaylistTracksCache(storagePath, cacheKey) }

        return ResolvedAutoCollection(
            title = title,
            tracks = tracks,
            cacheKey = cacheKey,
            session = LastPlaybackSession(
                type = LastPlaybackType.YANDEX_CHART,
                chartId = resolvedId,
                title = title,
            ),
        )
    }

    private suspend fun fetchAlbumCollection(
        vm: SearchViewModel,
        storagePath: String,
        node: AutoMediaId.NewReleaseAlbumNode,
    ): ResolvedAutoCollection {
        val release = withContext(Dispatchers.Main.immediate) {
            vm.combinedNewReleases.firstOrNull {
                (node.externalBrowseId.isNotBlank() && it.externalBrowseId == node.externalBrowseId) ||
                    (node.albumId > 0L && it.id == node.albumId)
            }
        }
        val title = release?.title?.ifBlank { "Альбом" } ?: "Альбом"
        val cacheKey = if (node.externalBrowseId.isNotBlank()) {
            "playlist_${node.externalBrowseId}"
        } else {
            "album_${node.albumId}"
        }
        val remote = try {
            withTimeoutOrNull(REMOTE_FETCH_TIMEOUT_MS) {
                withContext(DispatcherIO) {
                    if (node.externalBrowseId.isNotBlank()) {
                        vm.musicRepository.getPlaylistWithTracksByUuid(node.externalBrowseId)
                    } else {
                        vm.musicRepository.getAlbumWithTracks(node.albumId)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val (ids, richTracks) = remote ?: (emptyList<String>() to emptyList())
        val tracks = when {
            richTracks.isNotEmpty() -> {
                withContext(DispatcherIO) { savePlaylistTracksCache(storagePath, cacheKey, richTracks) }
                richTracks
            }
            ids.isNotEmpty() -> fetchTrackDetailsSafe(vm, ids.take(100))
            else -> withContext(DispatcherIO) { loadPlaylistTracksCache(storagePath, cacheKey) }
        }
        val session = if (node.externalBrowseId.isNotBlank()) {
            LastPlaybackSession(type = LastPlaybackType.YANDEX_UUID, uuid = node.externalBrowseId, title = title)
        } else {
            LastPlaybackSession(type = LastPlaybackType.ALBUM, albumId = node.albumId, title = title)
        }
        return ResolvedAutoCollection(
            title = title,
            tracks = tracks,
            allTrackIds = ids.ifEmpty { tracks.map { it.id } },
            cacheKey = cacheKey,
            session = session,
        )
    }

    private suspend fun fetchArtistCollection(
        vm: SearchViewModel,
        storagePath: String,
        artistId: String,
    ): ResolvedAutoCollection {
        val cacheKey = "artist_$artistId"
        val ids = try {
            withTimeoutOrNull(REMOTE_FETCH_TIMEOUT_MS) {
                withContext(DispatcherIO) { vm.musicRepository.getTrackIds(artistId).result }
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        val tracks = if (ids.isNotEmpty()) {
            fetchTrackDetailsSafe(vm, ids.take(80))
        } else {
            withContext(DispatcherIO) { loadPlaylistTracksCache(storagePath, cacheKey) }
        }
        val artistName = tracks.firstOrNull()?.artists?.firstOrNull()?.name ?: "Исполнитель"
        return ResolvedAutoCollection(
            title = "Треки: $artistName",
            tracks = tracks,
            allTrackIds = ids.ifEmpty { tracks.map { it.id } },
            cacheKey = cacheKey,
            session = LastPlaybackSession(
                type = LastPlaybackType.ARTIST,
                artistId = artistId,
                artistName = artistName,
                title = "Треки: $artistName",
            ),
        )
    }

    private suspend fun fetchTrackDetailsSafe(vm: SearchViewModel, ids: List<String>): List<FullTrackInfo> {
        if (ids.isEmpty()) return emptyList()
        return try {
            withTimeoutOrNull(REMOTE_FETCH_TIMEOUT_MS) {
                withContext(DispatcherIO) { vm.musicRepository.getTracksDetails(ids).result }
            }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private suspend fun executeSearch(query: String): List<MediaItem> {
        val snap = captureSnapshot() ?: return emptyList()
        val vm = getViewModel() ?: return emptyList()
        val items = mutableListOf<MediaItem>()
        val normQuery = query.lowercase().replace('ё', 'е')
        val categories = snap.waveCategories.ifEmpty { WaveManager.LOCAL_FALLBACK_CATEGORIES }

        AutoVoiceIntentMatcher.matchBuiltIn(query, categories)?.let { target ->
            val builtInItem = when (target) {
                AutoVoiceTarget.DefaultWave ->
                    playableWaveItem(AutoMediaId.WaveDefault, "Моя Волна", "Персональный поток", AutoIcon.WAVES, group = "Волны и разделы")
                AutoVoiceTarget.OurPersonalWave ->
                    playableWaveItem(AutoMediaId.WaveOurPersonal, "Наша Волна", "По лайкам и библиотеке", AutoIcon.OUR_WAVE, group = "Волны и разделы")
                AutoVoiceTarget.OurDiscoverWave ->
                    playableWaveItem(AutoMediaId.WaveOurDiscover, "Открытия", "Свежие похожие треки", AutoIcon.DISCOVER, group = "Волны и разделы")
                AutoVoiceTarget.OurOfflineWave ->
                    playableWaveItem(AutoMediaId.WaveOurOffline, "Офлайн-волна", "Умный поток с диска", AutoIcon.OFFLINE_WAVE, group = "Волны и разделы")
                AutoVoiceTarget.OurLibraryWave ->
                    playableWaveItem(AutoMediaId.WaveOurLibrary, "Только моё", "Любимые, плейлисты и диск", AutoIcon.LIKES, group = "Волны и разделы")
                AutoVoiceTarget.Likes ->
                    browsableItem(AutoMediaId.Likes, "Мне нравится", "Избранные треки", MediaMetadata.MEDIA_TYPE_PLAYLIST, AutoArtworkRegistry.iconUri(context, AutoIcon.LIKES), group = "Волны и разделы")
                AutoVoiceTarget.History ->
                    browsableItem(AutoMediaId.History, "История прослушиваний", "Недавно сыгранные", MediaMetadata.MEDIA_TYPE_PLAYLIST, AutoArtworkRegistry.iconUri(context, AutoIcon.HISTORY), group = "Волны и разделы")
                AutoVoiceTarget.Downloaded ->
                    browsableItem(AutoMediaId.Downloaded, "Загруженная музыка", "Офлайн на устройстве", MediaMetadata.MEDIA_TYPE_PLAYLIST, AutoArtworkRegistry.iconUri(context, AutoIcon.DOWNLOADED), group = "Волны и разделы")
                is AutoVoiceTarget.WaveOption ->
                    playableWaveItem(
                        AutoMediaId.WaveSeeds(target.option.seeds, target.option.title),
                        target.option.title,
                        "Волна",
                        AutoIcon.WAVES,
                        group = "Волны и разделы",
                    )
            }
            items.add(builtInItem)
        }

        // Matching user & local playlists
        for (playlist in snap.userPlaylists) {
            if (playlist.title.lowercase().replace('ё', 'е').contains(normQuery)) {
                val artUri = AutoArtworkRegistry.registerCoverUri(context, playlist.coverUri)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.PLAYLIST)
                items.add(
                    browsableItem(
                        id = AutoMediaId.UserPlaylist(playlist.uid, playlist.kind ?: 0L, playlist.playlistUuid.orEmpty()),
                        title = playlist.title,
                        subtitle = formatTrackCount(playlist.trackCount),
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        artworkUri = artUri,
                        group = "Плейлисты",
                    )
                )
            }
        }
        for (playlist in snap.localPlaylists) {
            if (playlist.title.lowercase().replace('ё', 'е').contains(normQuery)) {
                items.add(
                    browsableItem(
                        id = AutoMediaId.LocalPlaylistNode(playlist.id),
                        title = playlist.title,
                        subtitle = "${formatTrackCount(playlist.trackPaths.size)} · офлайн",
                        mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
                        artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.DOWNLOADED),
                        group = "Плейлисты",
                    )
                )
            }
        }

        val addedTrackIds = HashSet<String>()
        // Online search (Yandex first, then YouTube if enabled)
        if (snap.hasYandexToken) {
            val yandexResults = try {
                withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                    withContext(DispatcherIO) { vm.musicRepository.searchInstant(query) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (yandexResults != null) {
                for (entry in yandexResults.items) {
                    when (entry.type) {
                        "track" -> {
                            val track = entry.track?.toFullTrackInfo() ?: continue
                            if (addedTrackIds.add(track.id)) {
                                cacheSearchTrack(track)
                                items.add(trackToMediaItem(AutoMediaId.SearchTrack(track.id), track, group = "Треки"))
                            }
                        }
                        "artist" -> {
                            val artist = entry.artist ?: continue
                            items.add(
                                browsableItem(
                                    id = AutoMediaId.ArtistNode(artist.id),
                                    title = artist.name,
                                    subtitle = "Исполнитель",
                                    mediaType = MediaMetadata.MEDIA_TYPE_ARTIST,
                                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.ARTIST),
                                    group = "Исполнители",
                                )
                            )
                        }
                        "album" -> {
                            val album = entry.album ?: continue
                            items.add(
                                browsableItem(
                                    id = AutoMediaId.NewReleaseAlbumNode(album.id),
                                    title = album.title,
                                    subtitle = album.year?.toString() ?: "Альбом",
                                    mediaType = MediaMetadata.MEDIA_TYPE_ALBUM,
                                    artworkUri = AutoArtworkRegistry.iconUri(context, AutoIcon.ALBUM),
                                    group = "Альбомы",
                                )
                            )
                        }
                        "wave" -> {
                            val wave = entry.wave ?: continue
                            if (wave.seeds.isNotEmpty()) {
                                val waveTitle = wave.title?.takeIf { it.isNotBlank() } ?: query
                                items.add(
                                    playableWaveItem(
                                        id = AutoMediaId.WaveSeeds(wave.seeds, waveTitle),
                                        title = waveTitle,
                                        subtitle = wave.subTitle ?: "Волна",
                                        icon = AutoIcon.WAVES,
                                        group = "Волны и разделы",
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        if (snap.isYouTubeEnabled && addedTrackIds.size < 8) {
            val ytTracks = try {
                withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                    withContext(DispatcherIO) { vm.musicRepository.searchYouTubeTracks(query, limit = 12) }
                }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            for (yt in ytTracks) {
                val track = yt.toFullTrackInfo()
                if (addedTrackIds.add(track.id)) {
                    cacheSearchTrack(track)
                    items.add(trackToMediaItem(AutoMediaId.SearchTrack(track.id), track, group = "Треки"))
                }
            }
        }

        // Offline local tracks fallback & supplement
        val localTracks = withContext(DispatcherIO) { vm.getCachedLocalTracks() }
        val localMatches = localTracks.filter { track ->
            val titleMatch = track.title.lowercase().replace('ё', 'е').contains(normQuery)
            val artistMatch = track.artists.any { it.name.lowercase().replace('ё', 'е').contains(normQuery) }
            titleMatch || artistMatch
        }.take(20)
        for (track in localMatches) {
            if (addedTrackIds.add(track.id)) {
                cacheSearchTrack(track)
                items.add(trackToMediaItem(AutoMediaId.SearchTrack(track.id), track, group = "На устройстве"))
            }
        }

        return items
    }

    private fun cacheSearchTrack(track: FullTrackInfo) {
        synchronized(cacheLock) {
            searchTracksById[track.id] = track
        }
    }

    private fun buildContinueItem(snap: LibrarySnapshot, group: String?): MediaItem? {
        if (snap.playerTitle.isNotBlank()) {
            val subtitle = buildString {
                if (snap.playerArtist.isNotBlank()) append(snap.playerArtist)
                if (snap.playerIsPlaying && !snap.playerIsPaused) {
                    if (isNotEmpty()) append(" · ")
                    append("Сейчас играет")
                } else {
                    if (isNotEmpty()) append(" · ")
                    append("Пауза")
                }
            }.ifBlank { "Продолжить" }
            val coverUri = if (MediaPlaybackBridge.currentArtworkBitmap != null) {
                AutoArtworkRegistry.currentArtworkUri(context)
            } else {
                AutoArtworkRegistry.registerCoverUri(context, snap.playerCoverUri, snap.playerTrackId)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.CONTINUE)
            }
            return playableItem(
                id = AutoMediaId.ResumeLastSession,
                title = snap.playerTitle,
                subtitle = subtitle,
                mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
                artworkUri = coverUri,
                group = group,
            )
        }
        val session = snap.lastSession ?: return null
        val title = session.lastTrackTitle?.takeIf { it.isNotBlank() }
            ?: session.title?.takeIf { it.isNotBlank() }
            ?: session.waveTitle?.takeIf { it.isNotBlank() }
            ?: return null
        val subtitle = session.lastArtistName?.takeIf { it.isNotBlank() }
            ?: session.title?.takeIf { it.isNotBlank() && it != title }
            ?: "Продолжить"
        val coverUri = AutoArtworkRegistry.registerCoverUri(context, session.lastCoverUri, session.lastTrackId)
            ?: AutoArtworkRegistry.iconUri(context, AutoIcon.CONTINUE)
        return playableItem(
            id = AutoMediaId.ResumeLastSession,
            title = "Продолжить: $title",
            subtitle = subtitle,
            mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
            artworkUri = coverUri,
            group = group,
        )
    }

    private fun tasteSceneToItem(scene: TasteSceneWave, group: String?): MediaItem {
        val (id, icon) = when (scene.kind) {
            TasteSceneKind.MY_WAVE -> if (scene.seed == OurWaveSeeds.LIBRARY_PLUS_ONE) {
                AutoMediaId.WaveOurLibraryPlusOne to AutoIcon.SCENE
            } else {
                AutoMediaId.WaveOurLibrary to AutoIcon.LIKES
            }
            TasteSceneKind.LIBRARY_ONLY -> AutoMediaId.WaveOurLibrary to AutoIcon.LIKES
            TasteSceneKind.LIBRARY_PLUS_ONE -> AutoMediaId.WaveOurLibraryPlusOne to AutoIcon.SCENE
            TasteSceneKind.TASTE_SCENE -> AutoMediaId.WaveTasteScene(scene.id) to AutoIcon.SCENE
        }
        return playableWaveItem(
            id = id,
            title = scene.title,
            subtitle = scene.subtitle.ifBlank { "Персональная сцена" },
            icon = icon,
            group = group,
        )
    }

    private fun personalPlaylistToItem(personal: PersonalPlaylistItemData, group: String?): MediaItem? {
        val pl = personal.playlist ?: return null
        if (!pl.canOpen) return null
        val artUri = AutoArtworkRegistry.registerCoverUri(context, pl.cover?.uri)
            ?: AutoArtworkRegistry.iconUri(context, AutoIcon.PLAYLIST)
        return browsableItem(
            id = AutoMediaId.PersonalPlaylist(pl.playlistUuid, pl.uid, pl.kind),
            title = personal.displayTitle,
            subtitle = personal.description?.takeIf { it.isNotBlank() } ?: "Для вас",
            mediaType = MediaMetadata.MEDIA_TYPE_PLAYLIST,
            artworkUri = artUri,
            group = group,
        )
    }

    private fun trackToMediaItem(id: AutoMediaId, track: FullTrackInfo, group: String? = null): MediaItem {
        val artist = track.artists.joinToString(", ") { it.name }.ifBlank { "YamSync" }
        val album = track.albums.firstOrNull()?.title?.takeIf { it.isNotBlank() }
        val resolvedCover = resolveTrackCoverUri(track.coverUri, track.id)
        val artUri = AutoArtworkRegistry.registerCoverUri(context, resolvedCover, track.id)
            ?: AutoArtworkRegistry.iconUri(context, AutoIcon.ALBUM)
        return playableItem(
            id = id,
            title = track.title.ifBlank { "Трек" },
            subtitle = artist,
            artist = artist,
            albumTitle = album,
            durationMs = track.durationMs,
            mediaType = MediaMetadata.MEDIA_TYPE_MUSIC,
            artworkUri = artUri,
            group = group,
            downloaded = track.isLocal,
        )
    }

    private fun playableWaveItem(
        id: AutoMediaId,
        title: String,
        subtitle: String,
        icon: AutoIcon,
        group: String? = null,
    ): MediaItem = playableItem(
        id = id,
        title = title,
        subtitle = subtitle,
        mediaType = MediaMetadata.MEDIA_TYPE_RADIO_STATION,
        artworkUri = AutoArtworkRegistry.iconUri(context, icon),
        group = group,
    )

    private fun browsableItem(
        id: AutoMediaId,
        title: String,
        subtitle: String? = null,
        mediaType: Int,
        artworkUri: Uri? = null,
        group: String? = null,
    ): MediaItem {
        val extras = Bundle().apply {
            if (!group.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
            }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .apply {
                if (!subtitle.isNullOrBlank()) setSubtitle(subtitle)
                if (artworkUri != null) setArtworkUri(artworkUri)
            }
            .setMediaType(mediaType)
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setExtras(extras)
            .build()
        return MediaItem.Builder()
            .setMediaId(id.encode())
            .setMediaMetadata(metadata)
            .build()
    }

    private fun playableItem(
        id: AutoMediaId,
        title: String,
        subtitle: String? = null,
        artist: String? = null,
        albumTitle: String? = null,
        durationMs: Long = 0L,
        mediaType: Int,
        artworkUri: Uri? = null,
        group: String? = null,
        downloaded: Boolean = false,
    ): MediaItem {
        val extras = Bundle().apply {
            if (!group.isNullOrBlank()) {
                putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, group)
            }
            if (downloaded) {
                putLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS, MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED)
            }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .apply {
                if (!subtitle.isNullOrBlank()) setSubtitle(subtitle)
                if (!artist.isNullOrBlank()) setArtist(artist)
                if (!albumTitle.isNullOrBlank()) setAlbumTitle(albumTitle)
                if (durationMs > 0L) setDurationMs(durationMs)
                if (artworkUri != null) setArtworkUri(artworkUri)
            }
            .setMediaType(mediaType)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setExtras(extras)
            .build()
        return MediaItem.Builder()
            .setMediaId(id.encode())
            .setMediaMetadata(metadata)
            .build()
    }

    private fun paginate(items: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (items.isEmpty()) return emptyList()
        if (pageSize <= 0 || pageSize == Int.MAX_VALUE) return items
        val safePage = page.coerceAtLeast(0)
        val from = safePage * pageSize
        if (from >= items.size) return emptyList()
        val to = (from + pageSize).coerceAtMost(items.size)
        return items.subList(from, to)
    }

    private fun formatTrackCount(count: Int): String {
        val mod100 = count % 100
        val mod10 = count % 10
        val word = when {
            mod100 in 11..14 -> "треков"
            mod10 == 1 -> "трек"
            mod10 in 2..4 -> "трека"
            else -> "треков"
        }
        return "$count $word"
    }

    private data class LibrarySnapshot(
        val hasYandexToken: Boolean,
        val isYouTubeEnabled: Boolean,
        val storagePath: String,
        val playerTrackId: String?,
        val playerTitle: String,
        val playerArtist: String,
        val playerCoverUri: String?,
        val playerIsPlaying: Boolean,
        val playerIsPaused: Boolean,
        val activeWaveSubtitle: String?,
        val lastSession: LastPlaybackSession?,
        val dailyTasteScenes: List<TasteSceneWave>,
        val personalPlaylists: List<PersonalPlaylistItemData>,
        val homeFreshTracks: List<FullTrackInfo>,
        val recentThematicWaves: List<ThematicWavePreset>,
        val personalWaveStations: List<WaveThemeOption>,
        val waveCategories: List<WaveThemeCategory>,
        val suggestedWaveArtists: List<WaveThemeOption>,
        val currentWaveTrackCandidate: WaveThemeOption?,
        val likedTracksCount: Int,
        val hasPlaybackQueue: Boolean,
        val queueTitle: String,
        val userPlaylists: List<PlaylistInfo>,
        val localPlaylists: List<LocalPlaylist>,
        val customMediaSources: List<CustomMediaSource>,
        val editorialCharts: List<ChartCollection>,
        val combinedNewReleases: List<NewReleaseAlbum>,
        val editorialPlaylists: List<PlaylistInfo>,
    )

    private suspend fun captureSnapshot(): LibrarySnapshot? {
        val vm = getViewModel() ?: return null
        return withContext(Dispatchers.Main.immediate) {
            LibrarySnapshot(
                hasYandexToken = vm.currentAccessToken.isNotBlank(),
                isYouTubeEnabled = vm.isYouTubeEnabled,
                storagePath = vm.musicStoragePath,
                playerTrackId = vm.playerTrackId,
                playerTitle = vm.playerTrackTitle,
                playerArtist = vm.playerArtistName,
                playerCoverUri = vm.playerCoverUri,
                playerIsPlaying = vm.playerIsPlaying,
                playerIsPaused = vm.playerIsPaused,
                activeWaveSubtitle = if (vm.isWaveMode) {
                    vm.currentWaveDisplay?.compactTitle ?: vm.currentWaveTitle
                } else {
                    null
                },
                lastSession = vm.playbackSessionManager.currentSession ?: vm.playbackSessionManager.loadSession(),
                dailyTasteScenes = vm.dailyTasteScenes.toList(),
                personalPlaylists = vm.personalPlaylists.toList(),
                homeFreshTracks = vm.homeFreshTracks.toList(),
                recentThematicWaves = vm.recentThematicWaves.toList(),
                personalWaveStations = vm.personalWaveStations.toList(),
                waveCategories = vm.waveCategories.toList(),
                suggestedWaveArtists = vm.suggestedWaveArtists.toList(),
                currentWaveTrackCandidate = vm.currentWaveTrackCandidate,
                likedTracksCount = vm.likedTracksCount,
                hasPlaybackQueue = vm.hasPlaybackQueue,
                queueTitle = vm.upNextContinuationTitle,
                userPlaylists = vm.userPlaylists.toList(),
                localPlaylists = vm.localPlaylists.toList(),
                customMediaSources = vm.customMediaSources.toList(),
                editorialCharts = vm.editorialCharts.toList(),
                combinedNewReleases = vm.combinedNewReleases.toList(),
                editorialPlaylists = vm.editorialPlaylists.toList(),
            )
        }
    }
}
