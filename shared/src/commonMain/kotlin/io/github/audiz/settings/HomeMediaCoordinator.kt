package io.github.audiz.settings

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.external.isExternalTrackId
import io.github.audiz.external.isSoundCloudMediaUrl
import io.github.audiz.external.isYouTubeMediaUrl
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.loadPlaylistTracksCache
import io.github.audiz.localFileExists
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocalTrackId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

class HomeMediaCoordinator(
    private val repository: MusicRepository,
    private val settingsManager: SettingsManager,
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val getAccessToken: () -> String,
    private val getPlayerCoverUri: () -> String?,
    private val isCurrentTrackLiked: () -> Boolean,
    private val getFirstLikedTrackId: () -> String?,
    private val getLatestHistoryCoverUri: () -> String?,
) {
    private var pinHomeRowCoversJob: Job? = null

    fun toggleHomeHeroCoverPinned(pinned: Boolean, currentCoverUri: String?) {
        if (!pinned) {
            settingsManager.savePinnedHomeHeroCover(null)
        } else {
            currentCoverUri?.takeIf { it.isNotBlank() }?.let { uri ->
                settingsManager.savePinnedHomeHeroCover(uri)
            }
        }
    }

    fun toggleHomeRowCoversPinned(pinned: Boolean) {
        pinHomeRowCoversJob?.cancel()
        if (!pinned) {
            settingsManager.savePinnedHomeRowCovers(false, null, null)
            return
        }
        pinHomeRowCoversJob = launchSafe {
            val (quickCover, secondaryCover) = withContext(DispatcherIO) {
                val likesCover = resolveCurrentLikesCoverUri()
                val historyCover = resolveCurrentHistoryCoverUri()
                likesCover to historyCover
            }
            settingsManager.savePinnedHomeRowCovers(true, quickCover, secondaryCover)
        }
    }

    private fun isCoverUriAllowed(uri: String): Boolean {
        val trimmed = uri.trim()
        if (trimmed.isEmpty()) return false
        if (isLocalTrackId(trimmed)) return true
        if (isYouTubeMediaUrl(trimmed) && !settingsManager.isYouTubeEnabled) return false
        if (isSoundCloudMediaUrl(trimmed) && !settingsManager.isSoundCloudEnabled) return false
        return true
    }

    private fun preferredTrackCoverUri(track: FullTrackInfo): String? {
        val remote = resolveTrackCoverUri(track.coverUri, track.id)?.takeIf(::isCoverUriAllowed)
        if (remote != null) return remote
        val localRaw = track.realId?.takeIf(::isLocalTrackId) ?: track.id.takeIf(::isLocalTrackId) ?: return null
        val filePath = localRaw.removePrefix("local:")
        if (!localRaw.startsWith("file:") && !localFileExists(filePath)) return null
        return if (localRaw.startsWith("local:") || localRaw.startsWith("file:")) localRaw else "local:$filePath"
    }

    suspend fun resolveCurrentLikesCoverUri(): String? {
        val storagePath = settingsManager.musicStoragePath
        val activeLikedCover = getPlayerCoverUri()?.takeIf { it.isNotBlank() && isCurrentTrackLiked() && isCoverUriAllowed(it) }
        val accessToken = getAccessToken()
        val firstLikedId = getFirstLikedTrackId()?.takeIf { it.isNotBlank() && !isExternalTrackId(it) }
        return withContext(DispatcherIO) {
            val cached = try {
                loadPlaylistTracksCache(storagePath, "likes")
                    .firstNotNullOfOrNull(::preferredTrackCoverUri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (cached != null) return@withContext cached
            if (activeLikedCover != null) return@withContext activeLikedCover
            if (accessToken.isBlank()) return@withContext null
            if (firstLikedId != null) {
                try {
                    repository.getTracksDetails(listOf(firstLikedId)).result
                        .firstNotNullOfOrNull(::preferredTrackCoverUri)
                        ?.let { return@withContext it }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}
            }
            try {
                val uuid = repository.getLikesPlaylistUuid()
                repository.getPlaylistWithTracksByUuid(uuid).second
                    .firstNotNullOfOrNull(::preferredTrackCoverUri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun resolveCachedHistoryCoverUri(): String? {
        val storagePath = settingsManager.musicStoragePath
        if (storagePath.isBlank()) return null
        return withContext(DispatcherIO) {
            try {
                loadPlaylistTracksCache(storagePath, "history")
                    .firstNotNullOfOrNull(::preferredTrackCoverUri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private suspend fun resolveCurrentHistoryCoverUri(): String? {
        getLatestHistoryCoverUri()?.takeIf { it.isNotBlank() && isCoverUriAllowed(it) }?.let { return it }
        resolveCachedHistoryCoverUri()?.let { return it }
        if (getAccessToken().isBlank()) return null
        return try {
            repository.getLatestHistoryCoverUri()?.takeIf { it.isNotBlank() && isCoverUriAllowed(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchPlaylistTracksForHome(
        uuid: String?,
        uid: Long,
        kind: Long,
        limit: Int = 3,
    ): List<FullTrackInfo> = withContext(DispatcherIO) {
        val (allIds, richTracks) = when {
            uid > 0L && kind > 0L -> try {
                repository.getPlaylistWithTracksByUidKind(uid, kind)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!uuid.isNullOrBlank()) repository.getPlaylistWithTracksByUuid(uuid) else throw e
            }
            !uuid.isNullOrBlank() -> try {
                repository.getPlaylistWithTracksByUuid(uuid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (uid > 0L) repository.getPlaylistWithTracksByUidKind(uid, kind) else throw e
            }
            else -> return@withContext emptyList()
        }
        if (allIds.isEmpty()) return@withContext richTracks.take(limit)
        val targetIds = allIds.take(limit)
        val byId = HashMap<String, FullTrackInfo>(richTracks.size * 2)
        for (t in richTracks) indexTrackByFullAndRawId(byId, t)
        val missingIds = targetIds.filter { id ->
            id !in byId && id.substringBefore(":") !in byId
        }
        if (missingIds.isNotEmpty()) {
            for (t in repository.getTracksDetails(missingIds).result) {
                indexTrackByFullAndRawId(byId, t)
            }
        }
        targetIds.mapNotNull { id -> byId[id] ?: byId[id.substringBefore(":")] }
            .ifEmpty { richTracks.take(limit) }
    }

    private fun indexTrackByFullAndRawId(target: MutableMap<String, FullTrackInfo>, track: FullTrackInfo) {
        target[track.id] = track
        target.getOrPut(track.id.substringBefore(":")) { track }
    }
}
