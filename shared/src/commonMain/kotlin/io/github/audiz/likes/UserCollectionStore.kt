package io.github.audiz.likes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.loadPlaylistTracksCache
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.readTextFile
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.UserLibraryPoolCollector
import io.github.audiz.writeTextFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

internal class UserCollectionStore(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val getMusicStoragePath: () -> String,
    private val getAccessToken: () -> String,
    private val getUserPlaylists: () -> List<PlaylistInfo> = { emptyList() },
    private val getLikedTracksCount: () -> Int = { 0 },
    private val hydrateUserPlaylists: (suspend (List<PlaylistInfo>) -> Int)? = null,
    private val onCollectionUpdated: () -> Unit = {},
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val loadPlaylistCache: (basePath: String, cacheKey: String) -> List<FullTrackInfo> = ::loadPlaylistTracksCache,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private data class CachedBundleKey(
        val mutationVersion: Long,
        val playlistCacheEpoch: Long,
        val likedTracksCountBucket: Int,
        val dayBucket: Long,
    )

    private val lock = Any()
    private val loadedSignal = CompletableDeferred<Unit>()
    private val pendingWrites = Channel<Unit>(Channel.CONFLATED)

    private var writerStarted = false
    private var loadedFromPath: String? = null
    private var snapshot: UserCollectionSnapshot = UserCollectionSnapshot()
    private var likedArtistIdsCache: Set<Long>? = null
    private var dislikedArtistNormsCache: Set<String> = emptySet()
    private var cachedPlaylistTracks: List<List<FullTrackInfo>> = emptyList()
    private var mutationVersion: Long = 0L
    private var playlistCacheEpoch: Long = 0L
    private var cachedBundleKey: CachedBundleKey? = null
    private var cachedBundle: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY
    private var syncJob: Job? = null
    private var playlistHydrationJob: Job? = null
    private var lastSyncAttemptAtMs: Long = 0L

    var revision by mutableStateOf(0L)
        private set

    val currentMutationVersion: Long
        get() = synchronized(lock) { mutationVersion + playlistCacheEpoch * 1_000_003L }

    val likedArtists: List<LikedArtistEntry>
        get() {
            revision
            return synchronized(lock) { snapshot.likedArtists }
        }

    val likedArtistFullInfos: List<FullArtistInfo>
        get() {
            revision
            return synchronized(lock) { snapshot.likedArtists.map { it.toFullArtistInfo() } }
        }

    val likedAlbums: List<LikedAlbumEntry>
        get() {
            revision
            return synchronized(lock) { snapshot.likedAlbums }
        }

    val dislikedArtists: List<DislikedArtistEntry>
        get() {
            revision
            return synchronized(lock) { snapshot.dislikedArtists }
        }

    val recentHistoryTracks: List<YandexHistoryTrackEntry>
        get() {
            revision
            return synchronized(lock) { snapshot.recentHistoryTracks }
        }

    fun preload() {
        startWriterIfNeeded()
        scope.launch {
            loadFromDisk()
        }
    }

    suspend fun awaitLoaded() = loadedSignal.await()

    fun close() {
        syncJob?.cancel()
        playlistHydrationJob?.cancel()
        pendingWrites.close()
    }

    fun likedArtistIdsOrNull(): Set<Long>? = synchronized(lock) { likedArtistIdsCache }

    fun isArtistDisliked(artistName: String?): Boolean {
        val norm = artistName?.let(::normalizeTrackTastePart).orEmpty()
        if (norm.isEmpty()) return false
        return synchronized(lock) { norm in dislikedArtistNormsCache }
    }

    fun hasDislikedArtist(track: FullTrackInfo): Boolean = synchronized(lock) {
        if (dislikedArtistNormsCache.isEmpty()) return@synchronized false
        track.artists.any { artist ->
            artist.name.split(",").any { part ->
                val norm = normalizeTrackTastePart(part)
                norm.isNotEmpty() && norm in dislikedArtistNormsCache
            }
        }
    }

    fun dislikedArtistNamesSnapshot(): Set<String> = synchronized(lock) {
        snapshot.dislikedArtists.mapNotNullTo(LinkedHashSet()) { it.name.trim().takeIf { n -> n.isNotEmpty() } }
    }

    fun tasteBundle(
        likedTracksCount: Int = getLikedTracksCount(),
        localFallbackTracks: List<FullTrackInfo> = emptyList(),
    ): UserCollectionTasteBundle {
        val now = nowMs()
        val dayBucket = if (now > 0L) now / 86_400_000L else 0L
        val countBucket = if (likedTracksCount >= 10) 10 else likedTracksCount.coerceAtLeast(0)
        if (localFallbackTracks.isEmpty()) {
            val (snap, playlists, key, hit) = synchronized(lock) {
                val k = CachedBundleKey(
                    mutationVersion = mutationVersion,
                    playlistCacheEpoch = playlistCacheEpoch,
                    likedTracksCountBucket = countBucket,
                    dayBucket = dayBucket,
                )
                val cachedHit = if (cachedBundleKey == k) cachedBundle else null
                Quad(snapshot, cachedPlaylistTracks, k, cachedHit)
            }
            if (hit != null) return hit
            val built = UserCollectionTasteBuilder.build(
                snapshot = snap,
                cachedUserPlaylistTracks = playlists,
                localFallbackTracks = emptyList(),
                likedTracksCount = likedTracksCount,
                nowMs = now,
            )
            synchronized(lock) {
                if (key.mutationVersion == mutationVersion && key.playlistCacheEpoch == playlistCacheEpoch) {
                    cachedBundleKey = key
                    cachedBundle = built
                }
            }
            return built
        }
        val (snap, playlists) = synchronized(lock) { snapshot to cachedPlaylistTracks }
        return UserCollectionTasteBuilder.build(
            snapshot = snap,
            cachedUserPlaylistTracks = playlists,
            localFallbackTracks = localFallbackTracks,
            likedTracksCount = likedTracksCount,
            nowMs = now,
        )
    }

    suspend fun loadFromDisk(force: Boolean = false) {
        startWriterIfNeeded()
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) {
            if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
            return
        }
        val targetPath = storagePath(basePath)
        synchronized(lock) {
            if (!force && loadedFromPath == targetPath) {
                if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
                return
            }
        }

        val parsed = withContext(DispatcherIO) {
            try {
                readStorage(targetPath)?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    compactJson.decodeFromString(UserCollectionSnapshot.serializer(), raw)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось прочитать $FILE_NAME: ${e.message}")
                null
            }
        }
        val cachedPlaylists = withContext(DispatcherIO) { readCachedUserPlaylistsIo(basePath) }

        var notify = false
        synchronized(lock) {
            loadedFromPath = targetPath
            if (parsed != null && snapshot.syncedAtMs == 0L) {
                applySnapshotLocked(parsed)
                notify = true
            }
            if (cachedPlaylists.isNotEmpty()) {
                cachedPlaylistTracks = cachedPlaylists
                playlistCacheEpoch++
                cachedBundleKey = null
                notify = true
            }
        }
        if (notify) {
            revision++
        }
        if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
    }

    fun refreshCachedPlaylistsSnapshot() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        scope.launch {
            val loaded = withContext(DispatcherIO) { readCachedUserPlaylistsIo(basePath) }
            var shouldHydrateSparse = false
            val changed = synchronized(lock) {
                val prevSig = cachedPlaylistTracks.map { list -> Triple(list.size, list.firstOrNull()?.id, list.lastOrNull()?.id) }
                val nextSig = loaded.map { list -> Triple(list.size, list.firstOrNull()?.id, list.lastOrNull()?.id) }
                shouldHydrateSparse =
                    snapshot.syncedAtMs > 0L &&
                        getLikedTracksCount() == 0 &&
                        snapshot.likedArtists.size < SPARSE_ARTISTS_THRESHOLD &&
                        snapshot.likedAlbums.size < SPARSE_ALBUMS_THRESHOLD
                if (prevSig == nextSig) {
                    false
                } else {
                    cachedPlaylistTracks = loaded
                    playlistCacheEpoch++
                    cachedBundleKey = null
                    true
                }
            }
            if (changed) {
                revision++
                onCollectionUpdated()
            }
            if (shouldHydrateSparse) {
                scheduleSparsePlaylistHydrationIfNeeded()
            }
        }
    }

    fun clearForAccountChange() {
        startWriterIfNeeded()
        synchronized(lock) {
            syncJob?.cancel()
            syncJob = null
            playlistHydrationJob?.cancel()
            playlistHydrationJob = null
            lastSyncAttemptAtMs = 0L
            snapshot = UserCollectionSnapshot()
            likedArtistIdsCache = null
            dislikedArtistNormsCache = emptySet()
            cachedPlaylistTracks = emptyList()
            mutationVersion++
            playlistCacheEpoch++
            cachedBundleKey = null
            cachedBundle = UserCollectionTasteBundle.EMPTY
        }
        revision++
        pendingWrites.trySend(Unit)
    }

    fun syncFromYandex(force: Boolean = false) {
        val token = getAccessToken()
        if (token.isBlank()) return
        val now = nowMs()
        synchronized(lock) {
            if (syncJob?.isActive == true) return
            val hasSynced = snapshot.syncedAtMs > 0L
            if (!force && hasSynced && (now - lastSyncAttemptAtMs) in 0L..SYNC_TTL_MS) {
                return
            }
            lastSyncAttemptAtMs = now
        }
        startWriterIfNeeded()
        val job = scope.launch {
            try {
                loadFromDisk()
                val fetched = withContext(DispatcherIO) { fetchYandexCollectionIo() }
                if (getAccessToken() != token) return@launch
                val basePath = getMusicStoragePath().trim()
                val cachedPlaylists = if (basePath.isNotBlank()) {
                    withContext(DispatcherIO) { readCachedUserPlaylistsIo(basePath) }
                } else {
                    emptyList()
                }
                var updated = false
                var shouldHydrateSparsePlaylists = false
                synchronized(lock) {
                    val current = snapshot
                    val nextArtists = fetched.likedArtists
                        ?.sortedWith(
                            compareByDescending<LikedArtistEntry> { it.likedAtMs }
                                .thenBy { it.name.lowercase() },
                        )
                        ?: current.likedArtists
                    val nextAlbums = fetched.likedAlbums
                        ?.sortedWith(
                            compareByDescending<LikedAlbumEntry> { it.likedAtMs }
                                .thenBy { it.title.lowercase() },
                        )
                        ?: current.likedAlbums
                    val nextDislikes = fetched.dislikedArtists ?: current.dislikedArtists
                    val nextHistory = fetched.recentHistoryTracks ?: current.recentHistoryTracks
                    val anySucceeded = fetched.likedArtists != null ||
                        fetched.likedAlbums != null ||
                        fetched.dislikedArtists != null ||
                        fetched.recentHistoryTracks != null
                    if (anySucceeded) {
                        val nextSnapshot = UserCollectionSnapshot(
                            version = SNAPSHOT_VERSION,
                            syncedAtMs = if (fetched.likedArtists != null || current.syncedAtMs > 0L) nowMs() else 0L,
                            likedArtists = nextArtists,
                            likedAlbums = nextAlbums,
                            dislikedArtists = nextDislikes,
                            recentHistoryTracks = nextHistory,
                        )
                        applySnapshotLocked(nextSnapshot)
                        updated = true
                    }
                    if (cachedPlaylists.isNotEmpty() || cachedPlaylistTracks.isNotEmpty()) {
                        cachedPlaylistTracks = cachedPlaylists
                        playlistCacheEpoch++
                        cachedBundleKey = null
                    }
                    shouldHydrateSparsePlaylists =
                        getLikedTracksCount() == 0 &&
                            snapshot.likedArtists.size < SPARSE_ARTISTS_THRESHOLD &&
                            snapshot.likedAlbums.size < SPARSE_ALBUMS_THRESHOLD
                }
                if (updated) {
                    revision++
                    pendingWrites.trySend(Unit)
                    AppLogger.d(
                        TAG,
                        "Синхронизирована коллекция: артистов=${snapshot.likedArtists.size}, " +
                            "альбомов=${snapshot.likedAlbums.size}, скрытых=${snapshot.dislikedArtists.size}, " +
                            "история=${snapshot.recentHistoryTracks.size}",
                    )
                    onCollectionUpdated()
                }
                if (shouldHydrateSparsePlaylists) {
                    scheduleSparsePlaylistHydrationIfNeeded()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Ошибка синхронизации коллекции пользователя: ${e.message}")
            }
        }
        synchronized(lock) {
            syncJob = job
        }
    }

    suspend fun awaitInitialSyncIfNeeded(timeoutMs: Long = INITIAL_SYNC_WAIT_MS) {
        awaitLoaded()
        if (getAccessToken().isBlank()) return
        val needsSync = synchronized(lock) { snapshot.syncedAtMs == 0L }
        if (!needsSync) return
        syncFromYandex(force = false)
        val activeJob = synchronized(lock) { syncJob } ?: return
        withTimeoutOrNull(timeoutMs) {
            activeJob.join()
        }
    }

    private fun scheduleSparsePlaylistHydrationIfNeeded() {
        val hydrate = hydrateUserPlaylists ?: return
        val candidates = try {
            getUserPlaylists()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
            .filter { pl ->
                pl.kind != YANDEX_LIKES_PLAYLIST_KIND &&
                    pl.trackCount > 0 &&
                    !UserLibraryPoolCollector.userPlaylistCacheKey(pl).equals("history", ignoreCase = true)
            }
            .sortedByDescending { it.trackCount }
            .take(MAX_SPARSE_HYDRATE_PLAYLISTS)
        if (candidates.isEmpty()) return
        synchronized(lock) {
            if (playlistHydrationJob?.isActive == true) return
            playlistHydrationJob = scope.launch(DispatcherIO) {
                try {
                    val count = hydrate(candidates)
                    if (count > 0) {
                        refreshCachedPlaylistsSnapshot()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w(TAG, "Не удалось дозагрузить плейлисты для профиля: ${e.message}")
                }
            }
        }
    }

    private data class FetchedCollection(
        val likedArtists: List<LikedArtistEntry>?,
        val likedAlbums: List<LikedAlbumEntry>?,
        val dislikedArtists: List<DislikedArtistEntry>?,
        val recentHistoryTracks: List<YandexHistoryTrackEntry>?,
    )

    private suspend fun fetchYandexCollectionIo(): FetchedCollection = coroutineScope {
        val artistsDeferred = async {
            try {
                repository.getLikedArtistsWithMeta().map { it.toEntry() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось загрузить любимых артистов: ${e.message}")
                null
            }
        }
        val albumsDeferred = async {
            try {
                repository.getLikedAlbums().map { it.toEntry() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось загрузить любимые альбомы: ${e.message}")
                null
            }
        }
        val dislikesDeferred = async {
            try {
                repository.getDislikedArtists().mapNotNull { a ->
                    val clean = a.name.trim()
                    if (clean.isEmpty()) null else DislikedArtistEntry(id = a.id, name = clean)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.d(TAG, "Не удалось загрузить скрытых артистов: ${e.message}")
                null
            }
        }
        val historyDeferred = async {
            try {
                repository.getRecentHistoryTracks(RECENT_HISTORY_LIMIT).mapNotNull { it.toYandexHistoryTrackEntry() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.d(TAG, "Не удалось загрузить недавнюю историю: ${e.message}")
                null
            }
        }
        FetchedCollection(
            likedArtists = artistsDeferred.await(),
            likedAlbums = albumsDeferred.await(),
            dislikedArtists = dislikesDeferred.await(),
            recentHistoryTracks = historyDeferred.await(),
        )
    }

    private fun readCachedUserPlaylistsIo(basePath: String): List<List<FullTrackInfo>> {
        if (basePath.isBlank()) return emptyList()
        val playlists = try {
            getUserPlaylists()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyList()
        }
        if (playlists.isEmpty()) return emptyList()
        val out = ArrayList<List<FullTrackInfo>>()
        for (pl in playlists) {
            if (pl.kind == YANDEX_LIKES_PLAYLIST_KIND) continue
            val cacheKey = UserLibraryPoolCollector.userPlaylistCacheKey(pl)
            if (cacheKey.isBlank() || cacheKey.equals("history", ignoreCase = true)) continue
            val tracks = try {
                loadPlaylistCache(basePath, cacheKey)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                emptyList()
            }
            if (tracks.isNotEmpty()) out.add(tracks)
        }
        return out
    }

    private fun applySnapshotLocked(next: UserCollectionSnapshot) {
        snapshot = next
        likedArtistIdsCache = if (next.syncedAtMs > 0L) {
            next.likedArtists.mapTo(LinkedHashSet(next.likedArtists.size)) { it.id }
        } else {
            null
        }
        dislikedArtistNormsCache = next.dislikedArtists.mapNotNullTo(HashSet()) { entry ->
            normalizeTrackTastePart(entry.name).takeIf { it.isNotEmpty() }
        }
        mutationVersion++
        cachedBundleKey = null
    }

    private fun startWriterIfNeeded() {
        synchronized(lock) {
            if (writerStarted) return
            writerStarted = true
        }
        scope.launch(DispatcherIO) {
            for (@Suppress("UNUSED_VARIABLE") signal in pendingWrites) {
                flushNow()
            }
        }
    }

    private fun flushNow() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val snap = synchronized(lock) { snapshot }
        try {
            val serialized = compactJson.encodeToString(UserCollectionSnapshot.serializer(), snap)
            writeStorage(storagePath(basePath), serialized)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $FILE_NAME: ${e.message}")
        }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    companion object {
        private const val TAG = "UserCollectionStore"
        private const val FILE_NAME = "user_collection.json"
        private const val SNAPSHOT_VERSION = 1
        private const val SYNC_TTL_MS = 15L * 60_000L
        private const val INITIAL_SYNC_WAIT_MS = 2_500L
        private const val RECENT_HISTORY_LIMIT = 25
        private const val YANDEX_LIKES_PLAYLIST_KIND = 3L
        private const val SPARSE_ARTISTS_THRESHOLD = 10
        private const val SPARSE_ALBUMS_THRESHOLD = 5
        private const val MAX_SPARSE_HYDRATE_PLAYLISTS = 5

        private val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        internal fun storagePath(basePath: String): String =
            "${basePath.trimEnd('/', '\\')}/$FILE_NAME"
    }
}
