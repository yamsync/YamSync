package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.getTracksFromLocalPaths
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.PROVIDER_YANDEX
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.likes.parseProviderTrackRef
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.loadPlaylistTracksCache
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.savePlaylistTracksCache
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min

internal data class LibraryTrackProvenance(
    val inDownloaded: Boolean = false,
    val customSourceIds: Set<String> = emptySet(),
    val inLikedTracks: Boolean = false,
    val playlistKeys: Set<String> = emptySet(),
) {
    fun mergedWith(other: LibraryTrackProvenance): LibraryTrackProvenance = LibraryTrackProvenance(
        inDownloaded = inDownloaded || other.inDownloaded,
        customSourceIds = when {
            customSourceIds.isEmpty() -> other.customSourceIds
            other.customSourceIds.isEmpty() -> customSourceIds
            else -> customSourceIds + other.customSourceIds
        },
        inLikedTracks = inLikedTracks || other.inLikedTracks,
        playlistKeys = when {
            playlistKeys.isEmpty() -> other.playlistKeys
            other.playlistKeys.isEmpty() -> playlistKeys
            else -> playlistKeys + other.playlistKeys
        },
    )
}

internal data class UserLibrarySnapshot(
    val tracks: List<FullTrackInfo>,
    val allLibraryTrackIds: Set<String>,
    val allLibraryTasteKeys: Set<String>,
    val libraryArtistKeys: Set<String>,
    val playlistCoOccurrenceEdges: Map<String, Map<String, Float>>,
    val hasPendingRemotePlaylists: Boolean = false,
    val provenanceByTrackId: Map<String, LibraryTrackProvenance> = emptyMap(),
)

internal class UserLibraryPoolCollector(
    private val getMusicStoragePath: () -> String = { "" },
    private val getDownloadedTracks: suspend () -> List<FullTrackInfo>,
    private val getLocalPlaylists: () -> List<LocalPlaylist> = { emptyList() },
    private val getLocalPlaylistTracks: (List<String>) -> List<FullTrackInfo> = ::getTracksFromLocalPaths,
    private val getCustomMediaSources: () -> List<CustomMediaSource> = { emptyList() },
    private val getCustomSourceTracks: (CustomMediaSource) -> List<FullTrackInfo> = { emptyList() },
    private val getUserPlaylists: () -> List<PlaylistInfo> = { emptyList() },
    private val getUserPlaylistTrackIds: () -> Map<Long, Set<String>> = { emptyMap() },
    private val loadPlaylistCache: (basePath: String, cacheKey: String) -> List<FullTrackInfo> = ::loadPlaylistTracksCache,
    private val savePlaylistCache: (basePath: String, cacheKey: String, tracks: List<FullTrackInfo>) -> Unit = ::savePlaylistTracksCache,
    private val fetchPlaylistWithTracks: (suspend (uid: Long, kind: Long) -> Pair<List<String>, List<FullTrackInfo>>)? = null,
    private val fetchPlaylistTrackIdsByUuid: (suspend (uuid: String) -> List<String>)? = null,
    private val fetchTracksDetails: (suspend (trackIds: List<String>) -> List<FullTrackInfo>)? = null,
    private val getLibraryVersionSignature: () -> String = { "" },
    private val getLocalLibraryVersionSignature: () -> String = { "" },
    private val backgroundScope: CoroutineScope? = null,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    constructor(
        repository: MusicRepository,
        getMusicStoragePath: () -> String,
        getDownloadedTracks: suspend () -> List<FullTrackInfo>,
        getLocalPlaylists: () -> List<LocalPlaylist>,
        getCustomMediaSources: () -> List<CustomMediaSource> = { emptyList() },
        getCustomSourceTracks: (CustomMediaSource) -> List<FullTrackInfo> = { emptyList() },
        getUserPlaylists: () -> List<PlaylistInfo> = { emptyList() },
        getUserPlaylistTrackIds: () -> Map<Long, Set<String>> = { emptyMap() },
        getLibraryVersionSignature: () -> String = { "" },
        getLocalLibraryVersionSignature: () -> String = { "" },
        backgroundScope: CoroutineScope? = null,
        nowMs: () -> Long = ::currentTimeMillis,
    ) : this(
        getMusicStoragePath = getMusicStoragePath,
        getDownloadedTracks = getDownloadedTracks,
        getLocalPlaylists = getLocalPlaylists,
        getLocalPlaylistTracks = ::getTracksFromLocalPaths,
        getCustomMediaSources = getCustomMediaSources,
        getCustomSourceTracks = getCustomSourceTracks,
        getUserPlaylists = getUserPlaylists,
        getUserPlaylistTrackIds = getUserPlaylistTrackIds,
        loadPlaylistCache = ::loadPlaylistTracksCache,
        savePlaylistCache = ::savePlaylistTracksCache,
        fetchPlaylistWithTracks = { uid, kind -> repository.getPlaylistWithTracksByUidKind(uid, kind) },
        fetchPlaylistTrackIdsByUuid = { uuid -> repository.getPlaylistTrackIdsByUuid(uuid) },
        fetchTracksDetails = { ids -> repository.getTracksDetails(ids).result },
        getLibraryVersionSignature = getLibraryVersionSignature,
        getLocalLibraryVersionSignature = getLocalLibraryVersionSignature,
        backgroundScope = backgroundScope,
        nowMs = nowMs,
    )

    private data class SnapshotCacheKey(
        val signature: String,
        val hydrationEpoch: Long,
        val allowYandex: Boolean,
        val allowYouTube: Boolean,
    )

    private data class CachedSnapshot(
        val key: SnapshotCacheKey,
        val builtAtMs: Long,
        val snapshot: UserLibrarySnapshot,
        val uncachedPlaylists: List<PlaylistInfo>,
    )

    private data class CachedLocalTracks(
        val signature: String,
        val builtAtMs: Long,
        val tracksByPath: Map<String, FullTrackInfo>,
        val provenanceByPath: Map<String, LibraryTrackProvenance>,
    )

    private val lock = Any()
    private var cached: CachedSnapshot? = null
    private var cachedLocal: CachedLocalTracks? = null
    private var hydrationEpoch: Long = 0L
    private var hydrationJob: Job? = null
    private val failedPlaylistUntil = HashMap<String, Long>()

    fun invalidate() = synchronized(lock) {
        cached = null
        cachedLocal = null
    }

    suspend fun collectSnapshot(
        likes: List<LikedTrackEntry>,
        historyTracks: List<FullTrackInfo>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ): UserLibrarySnapshot {
        val now = nowMs()
        val key = synchronized(lock) {
            SnapshotCacheKey(
                signature = getLibraryVersionSignature(),
                hydrationEpoch = hydrationEpoch,
                allowYandex = allowYandex,
                allowYouTube = allowYouTube,
            )
        }
        val hit = synchronized(lock) {
            cached?.takeIf {
                it.key == key && (now - it.builtAtMs) in 0L..SNAPSHOT_CACHE_TTL_MS
            }
        }
        if (hit != null) {
            if (allowYandex && hit.uncachedPlaylists.isNotEmpty()) {
                scheduleBackgroundHydration(hit.uncachedPlaylists)
            }
            return hit.snapshot
        }

        val (snapshot, uncachedPlaylists) = withContext(DispatcherIO) {
            buildSnapshotIo(
                likes = likes,
                historyTracks = historyTracks,
                allowYandex = allowYandex,
                allowYouTube = allowYouTube,
                now = now,
            )
        }

        synchronized(lock) {
            cached = CachedSnapshot(
                key = key,
                builtAtMs = now,
                snapshot = snapshot,
                uncachedPlaylists = uncachedPlaylists,
            )
        }
        if (allowYandex && uncachedPlaylists.isNotEmpty()) {
            scheduleBackgroundHydration(uncachedPlaylists)
        }
        return snapshot
    }

    private suspend fun buildSnapshotIo(
        likes: List<LikedTrackEntry>,
        historyTracks: List<FullTrackInfo>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
        now: Long,
    ): Pair<UserLibrarySnapshot, List<PlaylistInfo>> {
        val basePath = getMusicStoragePath()
        val localPlaylists = safeGetList(getLocalPlaylists)
            .filterNot { it.sourceKey.equals("history", ignoreCase = true) }
        val customSources = safeGetList(getCustomMediaSources)
        val userPlaylists = safeGetList(getUserPlaylists)
            .filterNot { userPlaylistCacheKey(it).equals("history", ignoreCase = true) }
        val userPlaylistTrackIds = try {
            getUserPlaylistTrackIds()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyMap()
        }

        val localSig = getLocalLibraryVersionSignature()
        val cachedLocalHit = if (localSig.isNotEmpty()) {
            synchronized(lock) {
                cachedLocal?.takeIf {
                    it.signature == localSig && (now - it.builtAtMs) in 0L..SNAPSHOT_CACHE_TTL_MS
                }
            }
        } else {
            null
        }

        val localTracksByPath: Map<String, FullTrackInfo>
        val localProvenanceByPath: Map<String, LibraryTrackProvenance>
        if (cachedLocalHit != null) {
            localTracksByPath = cachedLocalHit.tracksByPath
            localProvenanceByPath = cachedLocalHit.provenanceByPath
        } else {
            val collectedLocals = LinkedHashMap<String, FullTrackInfo>()
            val collectedProv = HashMap<String, LibraryTrackProvenance>()
            fun addLocalTrack(track: FullTrackInfo, prov: LibraryTrackProvenance) {
                val pathKey = normalizedLocalPath(track.id)
                if (pathKey.isEmpty()) return
                if (pathKey !in collectedLocals) {
                    collectedLocals[pathKey] = track
                }
                val prev = collectedProv[pathKey]
                collectedProv[pathKey] = if (prev == null) prov else prev.mergedWith(prov)
            }

            val downloaded = try {
                getDownloadedTracks()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось просканировать загруженные треки: ${e.message}")
                emptyList()
            }
            for (track in downloaded) {
                addLocalTrack(track, LibraryTrackProvenance(inDownloaded = true))
            }

            for (source in customSources) {
                val sourceTracks = try {
                    getCustomSourceTracks(source)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w(TAG, "Не удалось просканировать источник '${source.name}': ${e.message}")
                    emptyList()
                }
                val srcProv = LibraryTrackProvenance(customSourceIds = setOf(source.id))
                for (track in sourceTracks) {
                    addLocalTrack(track, srcProv)
                }
            }

            // Record local playlist membership for both existing local tracks and paths outside storage.
            val missingLocalPaths = LinkedHashSet<String>()
            val playlistKeysByPath = HashMap<String, MutableSet<String>>()
            for (playlist in localPlaylists) {
                val plKey = localPlaylistSourceKey(playlist.id)
                for (path in playlist.trackPaths) {
                    val pathKey = normalizedLocalPath(path)
                    if (pathKey.isEmpty()) continue
                    playlistKeysByPath.getOrPut(pathKey) { LinkedHashSet(2) }.add(plKey)
                    if (pathKey !in collectedLocals) {
                        missingLocalPaths.add(path)
                    }
                }
            }
            if (missingLocalPaths.isNotEmpty()) {
                val resolvedExtra = try {
                    getLocalPlaylistTracks(missingLocalPaths.toList())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w(TAG, "Не удалось прочитать треки из локальных плейлистов: ${e.message}")
                    emptyList()
                }
                for (track in resolvedExtra) {
                    val pathKey = normalizedLocalPath(track.id)
                    val plKeys = playlistKeysByPath[pathKey]?.toSet().orEmpty()
                    addLocalTrack(track, LibraryTrackProvenance(playlistKeys = plKeys))
                }
            }
            for ((pathKey, plKeys) in playlistKeysByPath) {
                if (pathKey in collectedLocals && plKeys.isNotEmpty()) {
                    val prev = collectedProv[pathKey]
                    val plProv = LibraryTrackProvenance(playlistKeys = plKeys.toSet())
                    collectedProv[pathKey] = if (prev == null) plProv else prev.mergedWith(plProv)
                }
            }

            if (localSig.isNotEmpty()) {
                synchronized(lock) {
                    cachedLocal = CachedLocalTracks(
                        signature = localSig,
                        builtAtMs = now,
                        tracksByPath = collectedLocals,
                        provenanceByPath = collectedProv,
                    )
                }
            }
            localTracksByPath = collectedLocals
            localProvenanceByPath = collectedProv
        }

        val enrichedLocals = OfflineWaveMetadataTools.enrichLocalTracksMetadata(
            tracks = localTracksByPath.values.toList(),
            likes = likes,
            historyTracks = historyTracks,
        )

        val tracks = ArrayList<FullTrackInfo>(enrichedLocals.size + likes.size)
        val trackProvenances = ArrayList<LibraryTrackProvenance>(enrichedLocals.size + likes.size)
        val trackIndexById = HashMap<String, Int>(enrichedLocals.size * 2 + likes.size)
        val trackIndexByTaste = HashMap<String, Int>(enrichedLocals.size * 2 + likes.size)
        val allLibraryTrackIds = HashSet<String>(enrichedLocals.size * 2 + likes.size * 2)
        val allLibraryTasteKeys = HashSet<String>(enrichedLocals.size * 2 + likes.size * 2)
        val libraryArtistKeys = HashSet<String>()

        fun recordTrackMembership(track: FullTrackInfo) {
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isNotEmpty()) allLibraryTrackIds.add(normId)
            track.realId?.let(::normalizeCanonicalTrackId)?.takeIf { it.isNotEmpty() }?.let(allLibraryTrackIds::add)
            parseProviderTrackRef(track.id)?.let { ref ->
                val qualified = if (ref.provider == PROVIDER_YANDEX) ref.id else ref.qualified
                val refNorm = normalizeCanonicalTrackId(qualified)
                if (refNorm.isNotEmpty()) allLibraryTrackIds.add(refNorm)
            }
            for (k in OurWaveRanker.trackTasteKeys(track)) {
                allLibraryTasteKeys.add(k)
            }
            val artistKey = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            if (artistKey.isNotEmpty()) libraryArtistKeys.add(artistKey)
        }

        fun findExistingIndex(track: FullTrackInfo): Int? {
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isNotEmpty()) {
                trackIndexById[normId]?.let { return it }
            }
            track.realId?.let(::normalizeCanonicalTrackId)?.takeIf { it.isNotEmpty() }?.let { realNorm ->
                trackIndexById[realNorm]?.let { return it }
            }
            parseProviderTrackRef(track.id)?.let { ref ->
                val qualified = if (ref.provider == PROVIDER_YANDEX) ref.id else ref.qualified
                val refNorm = normalizeCanonicalTrackId(qualified)
                if (refNorm.isNotEmpty()) trackIndexById[refNorm]?.let { return it }
            }
            for (k in OurWaveRanker.trackTasteKeys(track)) {
                trackIndexByTaste[k]?.let { return it }
            }
            return null
        }

        fun mergeMetadataIntoExisting(index: Int, donor: FullTrackInfo) {
            val existing = tracks[index]
            val existingAlbum = existing.albums.firstOrNull()
            val donorAlbum = donor.albums.firstOrNull()
            val needGenre = existingAlbum?.genre.isNullOrBlank() && !donorAlbum?.genre.isNullOrBlank()
            val needYear = (existingAlbum?.year ?: 0) <= 1900 && (donorAlbum?.year ?: 0) > 1900
            val needCover = existing.coverUri.isNullOrBlank() && !donor.coverUri.isNullOrBlank()
            if (!needGenre && !needYear && !needCover) return
            val updatedAlbums = if ((needGenre || needYear) && donorAlbum != null) {
                val base = existingAlbum ?: FullAlbumInfo(id = donorAlbum.id, title = donorAlbum.title)
                val mergedAlbum = base.copy(
                    genre = if (needGenre) donorAlbum.genre else base.genre,
                    year = if (needYear) donorAlbum.year else base.year,
                )
                if (existing.albums.isEmpty()) listOf(mergedAlbum) else listOf(mergedAlbum) + existing.albums.drop(1)
            } else {
                existing.albums
            }
            tracks[index] = existing.copy(
                albums = updatedAlbums,
                coverUri = if (needCover) donor.coverUri else existing.coverUri,
            )
        }

        fun addPlayableToPool(track: FullTrackInfo, provenance: LibraryTrackProvenance) {
            val existingIdx = findExistingIndex(track)
            if (existingIdx != null) {
                mergeMetadataIntoExisting(existingIdx, track)
                trackProvenances[existingIdx] = trackProvenances[existingIdx].mergedWith(provenance)
                return
            }
            val idx = tracks.size
            tracks.add(track)
            trackProvenances.add(provenance)
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isNotEmpty()) trackIndexById[normId] = idx
            track.realId?.let(::normalizeCanonicalTrackId)?.takeIf { it.isNotEmpty() }?.let { realNorm ->
                if (realNorm !in trackIndexById) trackIndexById[realNorm] = idx
            }
            parseProviderTrackRef(track.id)?.let { ref ->
                val qualified = if (ref.provider == PROVIDER_YANDEX) ref.id else ref.qualified
                val refNorm = normalizeCanonicalTrackId(qualified)
                if (refNorm.isNotEmpty() && refNorm !in trackIndexById) trackIndexById[refNorm] = idx
            }
            for (k in OurWaveRanker.trackTasteKeys(track)) {
                if (k !in trackIndexByTaste) trackIndexByTaste[k] = idx
            }
        }

        // 1. Local files come first so offline files always win over online duplicates.
        for (local in enrichedLocals) {
            recordTrackMembership(local)
            val prov = localProvenanceByPath[normalizedLocalPath(local.id)]
                ?: LibraryTrackProvenance(inDownloaded = true)
            addPlayableToPool(local, prov)
        }

        // 2. Liked tracks (always recorded in membership indices, playable when source is allowed).
        val likedProvenance = LibraryTrackProvenance(inLikedTracks = true)
        for (entry in likes) {
            for ((provider, rawId) in entry.sourceIds) {
                val clean = rawId.trim()
                if (clean.isEmpty()) continue
                val qualified = if (provider == PROVIDER_YANDEX) clean else "$provider:$clean"
                val norm = normalizeCanonicalTrackId(qualified)
                if (norm.isNotEmpty()) allLibraryTrackIds.add(norm)
            }
            val tasteKeys = buildTrackTasteLookupKeys(entry.artist, entry.title, emptyList(), entry.version)
            allLibraryTasteKeys.addAll(tasteKeys)
            val primaryArtist = normalizeTrackTastePart(entry.artist.substringBefore(","))
            if (primaryArtist.isNotEmpty()) libraryArtistKeys.add(primaryArtist)

            val playable = entry.toPlaybackTrackInfo(
                allowYandex = allowYandex,
                allowYouTube = allowYouTube,
                allowSoundCloud = false,
                preferYandex = allowYandex,
            )
            val safe = OurWaveEngine.sanitizeTrackForAllowedSources(
                track = playable,
                allowYandex = allowYandex,
                allowYouTube = allowYouTube,
            )
            if (safe != null) {
                addPlayableToPool(safe, likedProvenance)
            } else {
                // Even if offline/unplayable online, propagate liked status onto an existing local copy.
                val existingIdx = findExistingIndex(playable)
                if (existingIdx != null) {
                    trackProvenances[existingIdx] = trackProvenances[existingIdx].mergedWith(likedProvenance)
                }
            }
        }

        // 3. Cached user Yandex playlists (uncached playlists are queued for background batch hydration).
        val uncachedPlaylists = ArrayList<PlaylistInfo>()
        val remotePlaylistArtistGroups = ArrayList<Set<String>>()
        for (playlist in userPlaylists) {
            val kind = playlist.kind
            if (kind != null) {
                for (rawId in userPlaylistTrackIds[kind].orEmpty()) {
                    val norm = normalizeCanonicalTrackId(rawId)
                    if (norm.isNotEmpty()) allLibraryTrackIds.add(norm)
                }
            }
            val cacheKey = userPlaylistCacheKey(playlist)
            val cachedTracks = if (basePath.isNotBlank() && cacheKey.isNotBlank()) {
                try {
                    loadPlaylistCache(basePath, cacheKey)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                }
            } else {
                emptyList()
            }
            if (cachedTracks.isEmpty()) {
                if (playlist.trackCount > 0 || (kind != null && !userPlaylistTrackIds[kind].isNullOrEmpty())) {
                    val cooldownUntil = synchronized(lock) { failedPlaylistUntil[cacheKey] ?: 0L }
                    if (now >= cooldownUntil) {
                        uncachedPlaylists.add(playlist)
                    }
                }
                continue
            }
            val plProv = if (kind == YANDEX_LIKES_PLAYLIST_KIND) {
                likedProvenance
            } else {
                LibraryTrackProvenance(playlistKeys = setOf(remotePlaylistSourceKey(cacheKey)))
            }
            val playlistArtists = LinkedHashSet<String>()
            for (track in cachedTracks) {
                recordTrackMembership(track)
                val graphArtist = normalizeGraphArtist(track.artists.firstOrNull()?.name.orEmpty())
                if (graphArtist.isNotEmpty()) playlistArtists.add(graphArtist)
                if (!track.available) continue
                val safe = OurWaveEngine.sanitizeTrackForAllowedSources(
                    track = track,
                    allowYandex = allowYandex,
                    allowYouTube = allowYouTube,
                )
                if (safe != null) {
                    addPlayableToPool(safe, plProv)
                } else {
                    val existingIdx = findExistingIndex(track)
                    if (existingIdx != null) {
                        trackProvenances[existingIdx] = trackProvenances[existingIdx].mergedWith(plProv)
                    }
                }
            }
            if (kind != YANDEX_LIKES_PLAYLIST_KIND && playlistArtists.size in 2..60) {
                remotePlaylistArtistGroups.add(playlistArtists)
            }
        }

        val coOccurrenceEdges = buildCombinedPlaylistEdges(
            localPlaylists = localPlaylists,
            localTracks = enrichedLocals,
            remotePlaylistArtistGroups = remotePlaylistArtistGroups,
        )

        val provenanceByTrackId = HashMap<String, LibraryTrackProvenance>(tracks.size * 2)
        for (i in tracks.indices) {
            val normId = normalizeCanonicalTrackId(tracks[i].id)
            if (normId.isNotEmpty()) {
                provenanceByTrackId[normId] = trackProvenances[i]
            }
        }

        val snapshot = UserLibrarySnapshot(
            tracks = tracks,
            allLibraryTrackIds = allLibraryTrackIds,
            allLibraryTasteKeys = allLibraryTasteKeys,
            libraryArtistKeys = libraryArtistKeys,
            playlistCoOccurrenceEdges = coOccurrenceEdges,
            hasPendingRemotePlaylists = uncachedPlaylists.isNotEmpty(),
            provenanceByTrackId = provenanceByTrackId,
        )
        return snapshot to uncachedPlaylists
    }

    private fun scheduleBackgroundHydration(playlists: List<PlaylistInfo>) {
        val scope = backgroundScope ?: return
        if (fetchPlaylistWithTracks == null && fetchTracksDetails == null) return
        synchronized(lock) {
            if (hydrationJob?.isActive == true) return
            hydrationJob = scope.launch(DispatcherIO) {
                hydrateUncachedPlaylists(playlists)
            }
        }
    }

    internal suspend fun hydrateUncachedPlaylists(playlists: List<PlaylistInfo>): Int {
        val basePath = getMusicStoragePath()
        if (basePath.isBlank() || playlists.isEmpty()) return 0
        val trackIdsSnapshot = try {
            getUserPlaylistTrackIds()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            emptyMap()
        }

        var hydratedCount = 0
        for (playlist in playlists) {
            val cacheKey = userPlaylistCacheKey(playlist)
            if (cacheKey.isBlank() || cacheKey.equals("history", ignoreCase = true)) continue
            val alreadyCached = try {
                loadPlaylistCache(basePath, cacheKey).isNotEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                false
            }
            if (alreadyCached) continue

            try {
                val loaded = fetchFullPlaylistTracks(playlist, trackIdsSnapshot)
                if (loaded.isNotEmpty()) {
                    savePlaylistCache(basePath, cacheKey, loaded)
                    hydratedCount++
                    synchronized(lock) {
                        hydrationEpoch++
                        cached = null
                        failedPlaylistUntil.remove(cacheKey)
                    }
                    AppLogger.d(TAG, "Догружен и закеширован плейлист '${playlist.title}' (${loaded.size} треков)")
                } else {
                    synchronized(lock) {
                        failedPlaylistUntil[cacheKey] = nowMs() + FAILED_HYDRATION_COOLDOWN_MS
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось догрузить плейлист '${playlist.title}': ${e.message}")
                synchronized(lock) {
                    failedPlaylistUntil[cacheKey] = nowMs() + FAILED_HYDRATION_COOLDOWN_MS
                }
            }
            delay(INTER_PLAYLIST_HYDRATION_DELAY_MS)
        }
        return hydratedCount
    }

    private suspend fun fetchFullPlaylistTracks(
        playlist: PlaylistInfo,
        knownTrackIdsByKind: Map<Long, Set<String>>,
    ): List<FullTrackInfo> {
        val kind = playlist.kind
        val uid = playlist.uid
        val uuid = playlist.playlistUuid

        val collected = LinkedHashMap<String, FullTrackInfo>()
        var allIds: List<String> = emptyList()

        if (kind != null && kind > 0L && uid > 0L && fetchPlaylistWithTracks != null) {
            val (ids, richTracks) = fetchPlaylistWithTracks.invoke(uid, kind)
            allIds = ids
            for (t in richTracks) {
                val key = t.id.substringBefore(':').trim()
                if (key.isNotEmpty() && key !in collected) {
                    collected[key] = t
                }
            }
        } else if (!uuid.isNullOrBlank() && fetchPlaylistTrackIdsByUuid != null) {
            allIds = fetchPlaylistTrackIdsByUuid.invoke(uuid)
        } else if (kind != null) {
            allIds = knownTrackIdsByKind[kind].orEmpty().toList()
        }

        if (allIds.isEmpty() && kind != null) {
            allIds = knownTrackIdsByKind[kind].orEmpty().toList()
        }

        val missingIds = allIds.filter { rawId ->
            val key = rawId.substringBefore(':').trim()
            key.isNotEmpty() && key !in collected
        }.distinct()

        if (missingIds.isNotEmpty() && fetchTracksDetails != null) {
            val chunks = missingIds.chunked(DETAILS_BATCH_SIZE)
            for ((idx, chunk) in chunks.withIndex()) {
                if (idx > 0) delay(INTER_CHUNK_HYDRATION_DELAY_MS)
                val details = fetchTracksDetails.invoke(chunk)
                for (t in details) {
                    val key = t.id.substringBefore(':').trim()
                    if (key.isNotEmpty() && key !in collected) {
                        collected[key] = t
                    }
                }
            }
        }
        return collected.values.toList()
    }

    private fun buildCombinedPlaylistEdges(
        localPlaylists: List<LocalPlaylist>,
        localTracks: List<FullTrackInfo>,
        remotePlaylistArtistGroups: List<Set<String>>,
    ): Map<String, Map<String, Float>> {
        val baseEdges = OfflineWaveMetadataTools.buildPlaylistCoOccurrenceEdges(localPlaylists, localTracks)
        if (remotePlaylistArtistGroups.isEmpty()) return baseEdges

        val merged = HashMap<String, MutableMap<String, Float>>(baseEdges.size + remotePlaylistArtistGroups.size * 4)
        for ((a, neighbors) in baseEdges) {
            merged[a] = HashMap(neighbors)
        }
        for (group in remotePlaylistArtistGroups) {
            val edgeWeight = (1.6f / group.size.toFloat()).coerceIn(0.12f, 0.45f)
            val list = group.toList()
            for (i in list.indices) {
                val a = list[i]
                val na = merged.getOrPut(a) { HashMap() }
                for (j in i + 1 until list.size) {
                    val b = list[j]
                    na[b] = min(1f, (na[b] ?: 0f) + edgeWeight)
                    val nb = merged.getOrPut(b) { HashMap() }
                    nb[a] = min(1f, (nb[a] ?: 0f) + edgeWeight)
                }
            }
        }
        return merged
    }

    private inline fun <T> safeGetList(block: () -> List<T>): List<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        emptyList()
    }

    private fun normalizedLocalPath(idOrPath: String): String =
        idOrPath.removePrefix("local:").replace('\\', '/').trim().lowercase()

    companion object {
        private const val TAG = "UserLibraryPool"
        private const val SNAPSHOT_CACHE_TTL_MS = 5 * 60_000L
        private const val FAILED_HYDRATION_COOLDOWN_MS = 5 * 60_000L
        private const val DETAILS_BATCH_SIZE = 50
        private const val INTER_CHUNK_HYDRATION_DELAY_MS = 120L
        private const val INTER_PLAYLIST_HYDRATION_DELAY_MS = 200L
        internal const val YANDEX_LIKES_PLAYLIST_KIND = 3L

        internal fun localPlaylistSourceKey(playlistId: String): String = "local:$playlistId"

        internal fun remotePlaylistSourceKey(cacheKey: String): String = "ym:$cacheKey"

        internal fun userPlaylistCacheKey(playlist: PlaylistInfo): String {
            val kind = playlist.kind
            val uuid = playlist.playlistUuid
            return when {
                kind != null && kind > 0L && playlist.uid > 0L -> "playlist_${playlist.uid}_$kind"
                !uuid.isNullOrBlank() -> "playlist_$uuid"
                else -> "playlist_${playlist.title}"
            }
        }
    }
}
