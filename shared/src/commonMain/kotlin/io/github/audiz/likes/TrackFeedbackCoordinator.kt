package io.github.audiz.likes

import androidx.compose.runtime.mutableStateSetOf
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.download.DownloadManager
import io.github.audiz.external.isExternalTrackId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class TrackFeedbackCoordinator(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val getMusicStoragePath: () -> String,
    private val getAccessToken: () -> String,
    private val downloadManager: DownloadManager,
    private val launchSafe: (suspend CoroutineScope.() -> Unit) -> Job,
    private val isYouTubeEnabled: () -> Boolean,
    private val isSoundCloudEnabled: () -> Boolean,
) {
    var onExternalTrackLiked: ((FullTrackInfo) -> Unit)? = null

    val likedTrackIds = mutableStateSetOf<String>()
    val dislikedTrackIds = mutableStateSetOf<String>()

    val likedTracksStore = LikedTracksStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
    )

    val hiddenRecommendationsStore = HiddenRecommendationsStore(
        scope = scope,
        getMusicStoragePath = getMusicStoragePath,
    )

    val likesRevision: Long
        get() = likedTracksStore.revision

    val totalLikedCount: Int
        get() {
            likedTracksStore.revision
            val storeCount = likedTracksStore.count
            val extraYmCount = likedTrackIds.count { id ->
                parseProviderTrackRef(id)?.provider == PROVIDER_YANDEX && likedTracksStore.findEntry(trackId = id) == null
            }
            return storeCount + extraYmCount
        }

    init {
        scope.launch {
            likedTracksStore.loadFromDisk()
            val storedYmIds = likedTracksStore.allProviderIds(PROVIDER_YANDEX)
            if (storedYmIds.isNotEmpty()) {
                likedTrackIds.addAll(storedYmIds)
            }
        }
        scope.launch {
            hiddenRecommendationsStore.loadFromDisk()
        }
    }

    suspend fun awaitLikedStoreLoaded() = likedTracksStore.awaitLoaded()

    suspend fun awaitHiddenStoreLoaded() = hiddenRecommendationsStore.awaitLoaded()

    fun isTrackHiddenLocally(track: FullTrackInfo): Boolean =
        hiddenRecommendationsStore.isTrackHidden(track)

    fun isArtistHiddenFromRecommendations(artistName: String?): Boolean =
        hiddenRecommendationsStore.isArtistHidden(artistName)

    fun isTrackOrArtistHidden(track: FullTrackInfo): Boolean =
        isTrackDisliked(track.id) || hiddenRecommendationsStore.isHiddenFromRecommendations(track)

    fun toggleHiddenTrack(track: FullTrackInfo, yandexTrackId: String? = null): Boolean {
        val nowHidden = hiddenRecommendationsStore.toggleHiddenTrack(track)
        val ymId = yandexTrackId ?: sequenceOf(track.id, track.realId)
            .filterNotNull()
            .firstOrNull { it.substringBefore(':').toLongOrNull()?.let { id -> id > 0 } == true }
        if (ymId != null && getAccessToken().isNotBlank() && isTrackDisliked(ymId) != nowHidden) {
            toggleDislike(ymId, track.albums.firstOrNull()?.id)
        }
        return nowHidden
    }

    fun toggleHiddenArtist(artistName: String): Boolean =
        hiddenRecommendationsStore.toggleHiddenArtist(artistName)

    fun getLikedTracksForList(): List<FullTrackInfo> {
        val allowYandex = getAccessToken().isNotBlank()
        val allowYouTube = isYouTubeEnabled()
        val allowSoundCloud = isSoundCloudEnabled()
        return likedTracksStore.allEntriesSortedNewestFirst().map { entry ->
            val artistForPath = entry.artist.split(",").firstOrNull()?.trim().orEmpty()
            val formattedTitle = LocalTrackResolver.formatTrackTitle(entry.title, entry.version)
            val localPath = downloadManager.getDownloadedTrackPath(artistForPath, formattedTitle)
                ?: downloadManager.getDownloadedTrackPath(entry.artist, formattedTitle)
                ?: downloadManager.getDownloadedTrackPath(entry.artist, entry.title)
            entry.toPlaybackTrackInfo(
                localFilePath = localPath,
                allowYandex = allowYandex,
                allowYouTube = allowYouTube,
                allowSoundCloud = allowSoundCloud,
                preferYandex = true,
            )
        }
    }

    fun isTrackLiked(track: FullTrackInfo): Boolean {
        likedTracksStore.revision
        if (likedTracksStore.isLiked(track)) return true
        return isIdInSet(likedTrackIds, track.id) || (track.realId != null && isIdInSet(likedTrackIds, track.realId!!))
    }

    fun isTrackLiked(
        trackId: String?,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        version: String? = null,
    ): Boolean {
        likedTracksStore.revision
        if (likedTracksStore.isLiked(trackId = trackId, title = title, artist = artist, artists = artists, version = version)) {
            return true
        }
        if (trackId.isNullOrBlank()) return false
        return isIdInSet(likedTrackIds, trackId)
    }

    fun isTrackDisliked(trackId: String?): Boolean {
        if (trackId.isNullOrBlank()) return false
        return isIdInSet(dislikedTrackIds, trackId)
    }

    fun syncLikedTrackIds() {
        if (getAccessToken().isBlank()) return
        launchSafe {
            try {
                likedTracksStore.loadFromDisk()
                val ids = withContext(DispatcherIO) {
                    val uuid = repository.getLikesPlaylistUuid()
                    repository.getPlaylistTrackIdsByUuid(uuid)
                }
                val cleanYmIds = ids.map { normalizeCanonicalTrackId(it) }.filter { it.isNotBlank() }
                val nonYandexLiked = likedTrackIds.filter { id ->
                    parseProviderTrackRef(id)?.let { it.provider != PROVIDER_YANDEX } == true
                }
                likedTrackIds.clear()
                likedTrackIds.addAll(cleanYmIds)
                likedTrackIds.addAll(nonYandexLiked)

                val missingForStore = cleanYmIds.filter { ymId ->
                    likedTracksStore.findEntry(trackId = ymId) == null
                }
                if (missingForStore.isNotEmpty()) {
                    val fetchedEntries = withContext(DispatcherIO) {
                        val collected = mutableListOf<LikedTrackEntry>()
                        for (chunk in missingForStore.chunked(50)) {
                            ensureActive()
                            try {
                                val resp = repository.getTracksDetails(chunk)
                                resp.result.mapTo(collected) { it.toLikedTrackEntry() }
                            } catch (e: Throwable) {
                                if (e is CancellationException) throw e
                                AppLogger.w(TAG, "Не удалось дозагрузить детали лайков (${chunk.size}): ${e.message}")
                            }
                        }
                        collected
                    }
                    if (fetchedEntries.isNotEmpty()) {
                        likedTracksStore.mergeSyncedEntries(fetchedEntries)
                    }
                }
                AppLogger.d(TAG, "Синхронизировано ${likedTrackIds.size} лайков (реестр: ${likedTracksStore.count})")
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                AppLogger.e(TAG, "Ошибка синхронизации лайкнутых треков: ${e.message}", e)
            }
        }
    }

    fun toggleLikeTrack(track: FullTrackInfo) {
        val targetId = track.realId?.takeIf { it.isNotBlank() && !isLocalTrackId(it) }
            ?: track.id.takeIf { it.isNotBlank() }
            ?: return
        val albumId = track.albums.firstOrNull()?.id
        val candidateEntry = track.toLikedTrackEntry(likedAt = currentTimeMillis())
        toggleLikeInternal(
            trackId = targetId,
            albumId = albumId,
            rawTrack = track,
            candidateEntry = candidateEntry,
        )
    }

    fun toggleLike(
        trackId: String,
        albumId: Long? = null,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        coverUri: String? = null,
        durationMs: Long = 0L,
        version: String? = null,
    ) {
        val cleanTitle = title?.trim().orEmpty()
        val candidateEntry = if (cleanTitle.isNotEmpty()) {
            val allArtists = if (artists.isNotEmpty()) artists else listOfNotNull(artist?.trim()?.takeIf { it.isNotEmpty() })
            val track = FullTrackInfo(
                id = trackId,
                title = cleanTitle,
                version = version,
                durationMs = durationMs,
                artists = allArtists.map { FullArtistInfo(0L, it) },
                coverUri = coverUri,
            )
            track.toLikedTrackEntry(likedAt = currentTimeMillis())
        } else null
        toggleLikeInternal(
            trackId = trackId,
            albumId = albumId,
            rawTrack = null,
            candidateEntry = candidateEntry,
            lookupTitle = cleanTitle.takeIf { it.isNotEmpty() },
            lookupArtist = artist,
            lookupArtists = artists,
            lookupVersion = version,
        )
    }

    fun toggleDislike(trackId: String, albumId: Long? = null, onDisliked: (() -> Unit)? = null) {
        val cleanTrackId = extractNumericFallbackId(trackId) ?: normalizeCanonicalTrackId(trackId)
        val trackKey = buildTrackKey(trackId, cleanTrackId, albumId)

        val wasDisliked = isTrackDisliked(trackId)
        if (wasDisliked) {
            removeIdFromSet(dislikedTrackIds, trackId)
            AppLogger.d(TAG, "Трек $cleanTrackId удален из дизлайков (локально)")
            if (!isLocalTrackId(trackId) && !isExternalTrackId(trackId) && getAccessToken().isNotBlank()) {
                launchSafe {
                    val success = repository.undislikeTrack(trackKey)
                    if (!success) {
                        restoreIdToSet(dislikedTrackIds, trackId)
                        AppLogger.e(TAG, "❌ Ошибка снятия дизлайка на сервере для $trackKey, состояние откатано")
                    } else {
                        AppLogger.i(TAG, "✅ Статус дизлайка для $trackKey успешно обновлен на сервере (снят)")
                    }
                }
            }
            return
        }

        applyDislikeLocallyAndSync(trackId, cleanTrackId, trackKey)
        onDisliked?.invoke()
    }

    fun dislikeTrack(trackId: String, albumId: Long? = null, onDisliked: (() -> Unit)? = null) {
        val cleanTrackId = extractNumericFallbackId(trackId) ?: normalizeCanonicalTrackId(trackId)
        val trackKey = buildTrackKey(trackId, cleanTrackId, albumId)

        if (!isTrackDisliked(trackId)) {
            applyDislikeLocallyAndSync(trackId, cleanTrackId, trackKey)
        }
        onDisliked?.invoke()
    }

    private fun applyDislikeLocallyAndSync(trackId: String, cleanTrackId: String, trackKey: String) {
        val wasLiked = isTrackLiked(trackId)
        var removedLikeEntry: LikedTrackEntry? = null

        restoreIdToSet(dislikedTrackIds, trackId)
        AppLogger.d(TAG, "Трек $cleanTrackId добавлен в дизлайки")
        if (wasLiked) {
            removeIdFromSet(likedTrackIds, trackId)
            removedLikeEntry = likedTracksStore.unlike(trackId = trackId)
            AppLogger.d(TAG, "Трек $cleanTrackId удален из лайков из-за дизлайка")
        }

        if (!isLocalTrackId(trackId) && !isExternalTrackId(trackId) && getAccessToken().isNotBlank()) {
            launchSafe {
                if (wasLiked) {
                    repository.unlikeTrack(trackKey)
                }
                val success = repository.dislikeTrack(trackKey)
                if (!success) {
                    removeIdFromSet(dislikedTrackIds, trackId)
                    if (wasLiked) {
                        restoreIdToSet(likedTrackIds, trackId)
                        if (removedLikeEntry != null) likedTracksStore.likeEntry(removedLikeEntry)
                    }
                    AppLogger.e(TAG, "❌ Ошибка добавления дизлайка на сервере для $trackKey, состояние откатано")
                } else {
                    AppLogger.i(TAG, "✅ Дизлайк для $trackKey успешно отправлен на сервер")
                }
            }
        }
    }

    private fun toggleLikeInternal(
        trackId: String,
        albumId: Long?,
        rawTrack: FullTrackInfo?,
        candidateEntry: LikedTrackEntry?,
        lookupTitle: String? = rawTrack?.title,
        lookupArtist: String? = rawTrack?.artists?.joinToString(", ") { it.name },
        lookupArtists: List<String> = rawTrack?.artists?.map { it.name }.orEmpty(),
        lookupVersion: String? = rawTrack?.version,
    ) {
        val cleanTrackId = extractNumericFallbackId(trackId) ?: normalizeCanonicalTrackId(trackId)
        val trackKey = buildTrackKey(trackId, cleanTrackId, albumId)

        val wasLiked = if (rawTrack != null) {
            isTrackLiked(rawTrack)
        } else {
            isTrackLiked(trackId, lookupTitle, lookupArtist, lookupArtists, lookupVersion)
        }
        val wasDisliked = isTrackDisliked(trackId)
        var removedStoreEntry: LikedTrackEntry? = null
        var addedStoreEntry: LikedTrackEntry? = null

        if (wasLiked) {
            removeIdFromSet(likedTrackIds, trackId)
            removedStoreEntry = likedTracksStore.unlike(
                trackId = trackId,
                realId = rawTrack?.realId,
                title = lookupTitle,
                artist = lookupArtist,
                artists = lookupArtists,
                version = lookupVersion,
            )
            removeStoreEntryIdsFromLiked(removedStoreEntry)
            AppLogger.d(TAG, "Трек $cleanTrackId удалён из лайков")
        } else {
            restoreIdToSet(likedTrackIds, trackId)
            if (candidateEntry != null) {
                addedStoreEntry = likedTracksStore.likeEntry(candidateEntry)
            }
            AppLogger.d(TAG, "Трек $cleanTrackId добавлен в лайки")
            if (wasDisliked) {
                removeIdFromSet(dislikedTrackIds, trackId)
                AppLogger.d(TAG, "Трек $cleanTrackId удалён из дизлайков из-за лайка")
            }
        }

        if (!wasLiked && isExternalTrackId(trackId)) {
            val externalTrack = rawTrack ?: candidateEntry?.toPlaybackTrackInfo(
                allowYandex = false,
                allowYouTube = true,
                allowSoundCloud = true,
                preferYandex = false,
            )?.copy(id = trackId)
            if (externalTrack != null && externalTrack.title.isNotBlank()) {
                onExternalTrackLiked?.invoke(externalTrack)
            }
            return
        }

        if (getAccessToken().isBlank()) return

        val ymRef = if (isLocalTrackId(trackId) || isExternalTrackId(trackId)) {
            null
        } else {
            parseProviderTrackRef(trackId)?.takeIf { it.provider == PROVIDER_YANDEX }
        }
        val linkedYmId = if (wasLiked) {
            ymRef?.id ?: removedStoreEntry?.sourceIds?.get(PROVIDER_YANDEX)?.takeIf { it.isNotBlank() }
        } else {
            ymRef?.id
        }
        if (linkedYmId.isNullOrBlank()) return

        val effectiveTrackKey = if (ymRef != null) trackKey else linkedYmId

        launchSafe {
            if (wasLiked) {
                val success = repository.unlikeTrack(effectiveTrackKey)
                if (!success) {
                    restoreIdToSet(likedTrackIds, trackId)
                    restoreIdToSet(likedTrackIds, linkedYmId)
                    if (removedStoreEntry != null) {
                        likedTracksStore.likeEntry(removedStoreEntry)
                    }
                    AppLogger.e(TAG, "❌ Ошибка изменения статуса лайка на сервере для $effectiveTrackKey, состояние откатано")
                } else {
                    AppLogger.i(TAG, "✅ Статус лайка для $effectiveTrackKey успешно обновлен на сервере")
                }
            } else {
                if (wasDisliked) {
                    repository.undislikeTrack(effectiveTrackKey)
                }
                val success = repository.likeTrack(effectiveTrackKey)
                if (!success) {
                    removeIdFromSet(likedTrackIds, trackId)
                    if (addedStoreEntry != null) {
                        likedTracksStore.unlike(
                            trackId = trackId,
                            title = addedStoreEntry.title,
                            artist = addedStoreEntry.artist,
                            version = addedStoreEntry.version,
                        )
                    }
                    if (wasDisliked) {
                        restoreIdToSet(dislikedTrackIds, trackId)
                    }
                    AppLogger.e(TAG, "❌ Ошибка изменения статуса лайка на сервере для $effectiveTrackKey, состояние откатано")
                } else {
                    AppLogger.i(TAG, "✅ Статус лайка для $effectiveTrackKey успешно обновлен на сервере")
                    if (addedStoreEntry == null && likedTracksStore.findEntry(trackId = linkedYmId) == null) {
                        val fetched = withContext(DispatcherIO) {
                            try {
                                repository.getTracksDetails(listOf(linkedYmId)).result.firstOrNull()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        if (fetched != null) {
                            likedTracksStore.like(fetched)
                        }
                    }
                }
            }
        }
    }

    private fun buildTrackKey(rawTrackId: String, cleanTrackId: String, albumId: Long?): String {
        val parsedAlbumId = rawTrackId.removePrefix("local:").substringAfter(":", "").toLongOrNull()
        val finalAlbumId = albumId ?: parsedAlbumId
        return if (finalAlbumId != null && finalAlbumId > 0) "$cleanTrackId:$finalAlbumId" else cleanTrackId
    }

    private fun extractNumericFallbackId(rawId: String): String? {
        val candidate = rawId.trim().removePrefix("local:").substringBefore(":")
        return candidate.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun isIdInSet(set: MutableSet<String>, rawId: String): Boolean {
        val canonical = normalizeCanonicalTrackId(rawId)
        val numeric = extractNumericFallbackId(rawId)
        if (set.contains(rawId) || (canonical.isNotEmpty() && set.contains(canonical)) || (numeric != null && set.contains(numeric))) {
            return true
        }
        val matched = set.firstOrNull { entry ->
            val entryCanonical = normalizeCanonicalTrackId(entry)
            (canonical.isNotEmpty() && entryCanonical == canonical) ||
                (numeric != null && extractNumericFallbackId(entry) == numeric)
        }
        if (matched != null) {
            if (numeric != null) set.add(numeric) else if (canonical.isNotEmpty()) set.add(canonical)
            return true
        }
        return false
    }

    private fun removeIdFromSet(set: MutableSet<String>, rawId: String) {
        val canonical = normalizeCanonicalTrackId(rawId)
        val numeric = extractNumericFallbackId(rawId)
        set.remove(rawId)
        if (canonical.isNotEmpty()) set.remove(canonical)
        if (numeric != null) set.remove(numeric)
        val legacy = set.filter { entry ->
            val entryCanonical = normalizeCanonicalTrackId(entry)
            (canonical.isNotEmpty() && entryCanonical == canonical) ||
                (numeric != null && extractNumericFallbackId(entry) == numeric)
        }
        if (legacy.isNotEmpty()) {
            set.removeAll(legacy)
        }
    }

    private fun restoreIdToSet(set: MutableSet<String>, rawId: String) {
        val clean = extractNumericFallbackId(rawId) ?: normalizeCanonicalTrackId(rawId)
        if (clean.isNotEmpty()) set.add(clean)
    }

    private fun removeStoreEntryIdsFromLiked(entry: LikedTrackEntry?) {
        if (entry == null) return
        for ((provider, id) in entry.sourceIds) {
            removeIdFromSet(likedTrackIds, if (provider == PROVIDER_YANDEX) id else "$provider:$id")
        }
    }

    private companion object {
        const val TAG = "PlaylistManager"
    }
}
