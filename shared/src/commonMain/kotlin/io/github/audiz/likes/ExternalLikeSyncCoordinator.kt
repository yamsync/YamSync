package io.github.audiz.likes

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.download.DownloadManager
import io.github.audiz.download.TrackDownloadOutcome
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ExternalLikeSyncCoordinator(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val likedTracksStore: LikedTracksStore,
    private val downloadManager: DownloadManager,
    private val getAccessToken: () -> String,
    private val isTrackStillLiked: (FullTrackInfo) -> Boolean,
    private val onYandexLikeSynced: (yandexTrackId: String) -> Unit,
    private val onStatusMessage: (String) -> Unit,
    private val onPromptSaveExternalExclusive: (FullTrackInfo) -> Unit,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private data class CachedYandexMatch(
        val track: FullTrackInfo?,
        val cachedAtMs: Long,
    )

    private val lock = Any()
    private val resolutionCache = LinkedHashMap<String, CachedYandexMatch>()
    private val activeKeys = HashSet<String>()

    fun onExternalTrackLiked(track: FullTrackInfo) {
        val dedupKey = normalizeCanonicalTrackId(track.id).ifBlank { track.toLikedTrackEntry().key }
        val acquired = synchronized(lock) { activeKeys.add(dedupKey) }
        if (!acquired) return

        scope.launch(DispatcherIO) {
            try {
                if (!isTrackStillLiked(track)) return@launch

                val matchedYandex = if (getAccessToken().isNotBlank()) {
                    resolveYandexEquivalent(track)
                } else {
                    null
                }
                if (!isTrackStillLiked(track)) return@launch

                if (matchedYandex != null) {
                    linkAndDuplicateLikeToYandex(track, matchedYandex)
                    return@launch
                }

                if (isAlreadyOnDisk(track)) return@launch

                val withinDurationLimit = track.durationMs <= 0L || track.durationMs <= MAX_AUTO_SAVE_DURATION_MS
                if (downloadManager.autoSaveMode.savesExternalExclusiveLikes) {
                    if (withinDurationLimit) {
                        saveExternalTrackInternal(track, notifyUser = false)
                    } else {
                        AppLogger.d(
                            TAG,
                            "Пропуск автосохранения длинного внешнего трека (${track.durationMs / 1000}с): ${track.title}",
                        )
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        if (isTrackStillLiked(track)) {
                            onPromptSaveExternalExclusive(track)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Ошибка обработки внешнего лайка '${track.title}': ${e.message}")
            } finally {
                synchronized(lock) { activeKeys.remove(dedupKey) }
            }
        }
    }

    fun saveExternalTrackFromPrompt(track: FullTrackInfo) {
        scope.launch(DispatcherIO) {
            try {
                saveExternalTrackInternal(track, notifyUser = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Ошибка сохранения внешнего трека '${track.title}': ${e.message}")
                withContext(Dispatchers.Main) {
                    onStatusMessage("❌ Не удалось сохранить трек на диск")
                }
            }
        }
    }

    suspend fun resolvePlaybackFallback(track: FullTrackInfo): FullTrackInfo? {
        if (getAccessToken().isBlank()) return null
        val enrichedTrack = enrichUnavailableLikedTrack(track)
        val matched = resolveYandexEquivalent(enrichedTrack) ?: return null
        if (isTrackStillLiked(enrichedTrack)) {
            linkAndDuplicateLikeToYandex(enrichedTrack, matched)
        }
        return matched
    }

    internal suspend fun resolveYandexEquivalent(source: FullTrackInfo): FullTrackInfo? {
        if (getAccessToken().isBlank()) return null

        val existingYmId = findLinkedYandexId(source)
        if (!existingYmId.isNullOrBlank()) {
            val fetched = withContext(DispatcherIO) {
                try {
                    repository.getTracksDetails(listOf(existingYmId)).result.firstOrNull()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
            if (fetched != null) {
                return fetched.takeIf { it.available }
            }
            return source.copy(id = existingYmId, realId = null, available = true)
        }

        val query = YandexTrackMatcher.buildSearchQuery(source)
        if (query.isBlank()) return null
        val cacheKey = query.lowercase()
        val now = nowMs()
        synchronized(lock) {
            val cached = resolutionCache[cacheKey]
            if (cached != null) {
                if (now - cached.cachedAtMs <= CACHE_TTL_MS) {
                    return cached.track
                }
                resolutionCache.remove(cacheKey)
            }
        }

        return withContext(DispatcherIO) {
            try {
                val searchResults = repository.searchYandexTracks(query, pageSize = 12)
                val searchTracks = searchResults.items.mapNotNull { item ->
                    item.takeIf { it.type == "track" }?.track
                }
                val candidateIds = YandexTrackMatcher.selectCandidateIds(source, searchTracks, maxCandidates = 4)
                val matched = if (candidateIds.isNotEmpty()) {
                    val details = repository.getTracksDetails(candidateIds).result
                    YandexTrackMatcher.selectBestMatch(source, details)
                } else {
                    null
                }
                putCache(cacheKey, matched)
                matched
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось найти соответствие в Яндекс Музыке для '$query': ${e.message}")
                null
            }
        }
    }

    private suspend fun linkAndDuplicateLikeToYandex(source: FullTrackInfo, matchedYandex: FullTrackInfo) {
        val ymId = parseProviderTrackRef(matchedYandex.id)?.id ?: matchedYandex.id.substringBefore(':')
        if (ymId.isBlank()) return

        likedTracksStore.linkMatchedTrack(source, matchedYandex)
        withContext(Dispatchers.Main) {
            onYandexLikeSynced(ymId)
        }

        val albumId = matchedYandex.albums.firstOrNull()?.id?.takeIf { it > 0L }
        val trackKey = if (albumId != null) "$ymId:$albumId" else ymId
        try {
            val ok = repository.likeTrack(trackKey)
            if (ok) {
                AppLogger.i(TAG, "✅ Внешний лайк '${source.title}' привязан и продублирован в Яндекс ($trackKey)")
            } else {
                AppLogger.w(TAG, "Внешний лайк '${source.title}' привязан локально к $trackKey, но сервер Яндекса не подтвердил лайк")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Ошибка дублирования лайка $trackKey в Яндекс: ${e.message}")
        }
    }

    private suspend fun saveExternalTrackInternal(track: FullTrackInfo, notifyUser: Boolean) {
        if (isAlreadyOnDisk(track)) {
            if (notifyUser) {
                withContext(Dispatchers.Main) {
                    onStatusMessage("✅ Трек уже на диске: ${track.title}")
                }
            }
            return
        }

        val artist = track.artists.firstOrNull()?.name?.trim()?.ifBlank { null } ?: "Unknown Artist"
        val outcome = downloadManager.ensureTrackFileDetailed(
            trackId = track.id,
            trackTitle = track.title,
            artistName = artist,
            albumTitle = track.albums.firstOrNull()?.title,
            year = track.albums.firstOrNull()?.year?.toString(),
            coverUri = track.coverUri,
            version = track.version,
        )
        when (outcome) {
            is TrackDownloadOutcome.Success -> {
                AppLogger.i(TAG, "💾 Внешний лайк сохранён на диск: ${outcome.path}")
                if (notifyUser) {
                    withContext(Dispatchers.Main) {
                        onStatusMessage("✅ Сохранён на диск: ${track.title}")
                    }
                }
            }
            is TrackDownloadOutcome.Failed -> {
                AppLogger.w(TAG, "Не удалось сохранить внешний лайк '${track.title}': ${outcome.reason}")
                if (notifyUser) {
                    withContext(Dispatchers.Main) {
                        onStatusMessage("❌ Не удалось сохранить '${track.title}': ${outcome.reason}")
                    }
                }
            }
        }
    }

    private fun isAlreadyOnDisk(track: FullTrackInfo): Boolean {
        val primaryArtist = track.artists.firstOrNull()?.name?.trim().orEmpty()
        val joinedArtists = track.artists.joinToString(", ") { it.name.trim() }.trim()
        val displayTitle = LocalTrackResolver.formatTrackTitle(track.title, track.version)
        return downloadManager.localTrackResolver.findLocalTrackFile(
            trackId = track.id,
            artist = primaryArtist,
            title = track.title,
            version = track.version,
        ) != null || (joinedArtists != primaryArtist && downloadManager.getDownloadedTrackPath(joinedArtists, displayTitle) != null)
    }

    private fun findLinkedYandexId(track: FullTrackInfo): String? {
        val artists = track.artists.map { it.name }
        val byLookup = likedTracksStore.resolveProviderId(
            provider = PROVIDER_YANDEX,
            trackId = track.id,
            realId = track.realId,
            title = track.title,
            artist = artists.joinToString(", "),
            artists = artists,
            version = track.version,
        )
        if (!byLookup.isNullOrBlank()) return byLookup
        return likedTracksStore.findEntryByUnavailableId(track.id)?.sourceIds?.get(PROVIDER_YANDEX)
    }

    private fun enrichUnavailableLikedTrack(track: FullTrackInfo): FullTrackInfo {
        val entry = likedTracksStore.findEntryByUnavailableId(track.id) ?: return track
        val artists = if (track.artists.isNotEmpty()) {
            track.artists
        } else {
            entry.artist.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { FullArtistInfo(0L, it) }
        }
        return track.copy(
            title = track.title.ifBlank { entry.title },
            version = track.version ?: entry.version,
            durationMs = if (track.durationMs > 0L) track.durationMs else entry.durationMs,
            artists = artists,
            coverUri = track.coverUri ?: entry.coverUri,
        )
    }

    private fun putCache(cacheKey: String, matched: FullTrackInfo?) {
        synchronized(lock) {
            if (resolutionCache.size >= MAX_CACHE_ENTRIES && cacheKey !in resolutionCache) {
                val oldest = resolutionCache.keys.firstOrNull()
                if (oldest != null) resolutionCache.remove(oldest)
            }
            resolutionCache[cacheKey] = CachedYandexMatch(matched, nowMs())
        }
    }

    companion object {
        private const val TAG = "ExternalLikeSync"
        const val MAX_AUTO_SAVE_DURATION_MS = 20L * 60_000L
        private const val CACHE_TTL_MS = 15L * 60_000L
        private const val MAX_CACHE_ENTRIES = 128
    }
}
