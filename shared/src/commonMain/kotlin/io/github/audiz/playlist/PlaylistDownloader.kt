package io.github.audiz.playlist

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.currentTimeMillis
import io.github.audiz.download.DownloadManager
import io.github.audiz.download.TrackDownloadOutcome
import io.github.audiz.external.isExternalTrackId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.localFileExists
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.saveLocalPlaylists
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PlaylistDownloadProgress(
    val playlistId: String,
    val playlistTitle: String,
    val downloadedCount: Int = 0,
    val totalCount: Int = 0,
    val currentTrackTitle: String = "",
    val skippedCount: Int = 0,
    val isIndeterminate: Boolean = false
)

data class FailedDownloadTrack(
    val trackId: String,
    val artist: String,
    val title: String,
    val reason: String,
    val isPermanent: Boolean = false
)

data class PlaylistDownloadReport(
    val playlistTitle: String,
    val sourceKey: String,
    val totalCount: Int,
    val newlyDownloadedCount: Int,
    val alreadyOnDiskCount: Int,
    val failedTracks: List<FailedDownloadTrack>
)

internal class PlaylistDownloader(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val downloadManager: DownloadManager,
    private val localPlaylists: SnapshotStateList<LocalPlaylist>,
    private val getMusicStoragePath: () -> String,
    private val findOrCreateSyncedLocalPlaylist: (title: String, description: String, sourceKey: String) -> LocalPlaylist,
    private val notifyLocalPlaylistsChanged: () -> Unit,
    private val onStatusMessage: (String) -> Unit,
) {
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        AppLogger.e("PlaylistDownloader", "❌ Uncaught coroutine exception: ${throwable.message}")
    }

    var activeDownloadProgress by mutableStateOf<PlaylistDownloadProgress?>(null)
        private set

    var lastDownloadReport by mutableStateOf<PlaylistDownloadReport?>(null)
        private set

    private var activeDownloadJob: Job? = null

    fun dismissDownloadReport() {
        lastDownloadReport = null
    }

    fun cancelPlaylistDownload() {
        val current = activeDownloadProgress
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        activeDownloadProgress = null
        if (current != null) {
            onStatusMessage("⏹️ Скачивание плейлиста '${current.playlistTitle}' отменено")
        }
    }

    fun downloadYandexPlaylistToLocal(playlist: PlaylistInfo) {
        val sourceKey = when {
            !playlist.playlistUuid.isNullOrBlank() -> "playlist_${playlist.playlistUuid}"
            playlist.kind != null -> "playlist_${playlist.uid}_${playlist.kind}"
            else -> playlist.title
        }
        downloadTrackListToLocal(
            title = playlist.title,
            trackIds = emptyList(),
            knownTracks = emptyList(),
            description = playlist.description ?: "",
            sourceKey = sourceKey,
            fetchTrackIds = {
                val uuid = playlist.playlistUuid
                if (!uuid.isNullOrBlank()) {
                    repository.getPlaylistTrackIdsByUuid(uuid)
                } else {
                    val kind = playlist.kind ?: 0L
                    repository.getPlaylistTrackIds(playlist.uid, kind)
                }
            }
        )
    }

    fun downloadTrackListToLocal(
        title: String,
        trackIds: List<String>,
        knownTracks: List<FullTrackInfo> = emptyList(),
        description: String = "",
        sourceKey: String? = null,
        fetchTrackIds: (suspend () -> List<String>)? = null,
        createLocalPlaylist: Boolean = true,
    ) {
        if (activeDownloadJob?.isActive == true) {
            onStatusMessage("⚠️ Уже выполняется скачивание другого плейлиста (${activeDownloadProgress?.playlistTitle})")
            return
        }

        val cleanTitle = title.removeSuffix(" [Офлайн-кеш]").trim().ifBlank { "Мой плейлист" }
        val resolvedSourceKey = sourceKey?.trim()?.takeIf { it.isNotBlank() } ?: cleanTitle
        lastDownloadReport = null

        activeDownloadProgress = PlaylistDownloadProgress(
            playlistId = resolvedSourceKey,
            playlistTitle = cleanTitle,
            downloadedCount = 0,
            totalCount = 0,
            currentTrackTitle = "Получение списка треков...",
            skippedCount = 0,
            isIndeterminate = true
        )

        activeDownloadJob = scope.launch(coroutineExceptionHandler) {
            var processedCount = 0
            var newlyDownloadedCount = 0
            var alreadyOnDiskCount = 0
            var skippedCount = 0
            val failedTracks = mutableListOf<FailedDownloadTrack>()
            try {
                onStatusMessage("⏳ Подготовка скачивания '$cleanTitle'...")
                val localPl = if (createLocalPlaylist) {
                    findOrCreateSyncedLocalPlaylist(cleanTitle, description, resolvedSourceKey)
                } else {
                    null
                }

                val rawTrackIds = try {
                    if (fetchTrackIds != null) {
                        withContext(DispatcherIO) { fetchTrackIds() }
                    } else if (trackIds.isNotEmpty()) {
                        trackIds
                    } else {
                        knownTracks.map { it.id }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    onStatusMessage("❌ Ошибка получения треков плейлиста: ${e.message}")
                    return@launch
                }

                val cleanTrackIdList = mutableListOf<String>()
                val seenTrackIds = mutableSetOf<String>()
                for (raw in rawTrackIds) {
                    val trimmed = raw.trim()
                    if (trimmed.isBlank()) continue
                    val baseId = normalizeCanonicalTrackId(trimmed)
                    if (seenTrackIds.add(baseId)) {
                        cleanTrackIdList.add(trimmed)
                    }
                }

                if (cleanTrackIdList.isEmpty()) {
                    onStatusMessage("ℹ️ В плейлисте нет треков")
                    return@launch
                }

                val totalTracks = cleanTrackIdList.size
                activeDownloadProgress = activeDownloadProgress?.copy(
                    totalCount = totalTracks,
                    isIndeterminate = false,
                    currentTrackTitle = ""
                )
                onStatusMessage("📥 Скачивание '$cleanTitle': 0/$totalTracks")

                val knownTracksMap = mutableMapOf<String, FullTrackInfo>()
                for (track in knownTracks) {
                    val baseId = normalizeCanonicalTrackId(track.id)
                    if (baseId.isNotEmpty() && !knownTracksMap.containsKey(baseId)) knownTracksMap[baseId] = track
                    track.realId?.let(::normalizeCanonicalTrackId)?.takeIf { it.isNotEmpty() }?.let { realBase ->
                        if (!knownTracksMap.containsKey(realBase)) knownTracksMap[realBase] = track
                    }
                }

                val claimedPathsInRun = mutableSetOf<String>()
                val claimedNameKeysInRun = mutableSetOf<String>()
                val orderedResolvedPaths = mutableListOf<String>()
                val supersededLegacyPaths = mutableSetOf<String>()

                // Ключи "artist::plainTitle" треков без version — для них базовое имя файла (без version) зарезервировано.
                val unversionedNameKeys = mutableSetOf<String>()
                fun registerUnversionedKey(track: FullTrackInfo) {
                    if (track.version.isNullOrBlank()) {
                        val artist = track.artists.firstOrNull()?.name ?: "Unknown Artist"
                        val plainKey = "${artist.trim().lowercase()}::${track.title.trim().lowercase()}"
                        unversionedNameKeys.add(plainKey)
                    }
                }
                for (track in knownTracks) {
                    registerUnversionedKey(track)
                }

                data class PendingChunkDownload(
                    val chunkIndex: Int,
                    val rawId: String,
                    val track: FullTrackInfo,
                    val needsIdSuffix: Boolean
                )

                for (chunk in cleanTrackIdList.chunked(10)) {
                    ensureActive()
                    var detailsFetchError: String? = null
                    try {
                        val missingDetailIds = chunk.filter { rawId ->
                            !rawId.startsWith("local:") &&
                                !isExternalTrackId(rawId) &&
                                !knownTracksMap.containsKey(normalizeCanonicalTrackId(rawId))
                        }
                        if (missingDetailIds.isNotEmpty()) {
                            for (attempt in 1..2) {
                                try {
                                    val detailsResp = withContext(DispatcherIO) {
                                        repository.getTracksDetails(missingDetailIds)
                                    }
                                    for (track in detailsResp.result) {
                                        val baseId = normalizeCanonicalTrackId(track.id)
                                        knownTracksMap[baseId] = track
                                        track.realId?.let(::normalizeCanonicalTrackId)?.takeIf { it.isNotEmpty() }?.let {
                                            knownTracksMap[it] = track
                                        }
                                        registerUnversionedKey(track)
                                    }
                                    detailsFetchError = null
                                    break
                                } catch (e: Throwable) {
                                    if (e is CancellationException) throw e
                                    detailsFetchError = downloadManager.classifyDownloadError(e).first
                                    AppLogger.e("PlaylistDownloader", "Ошибка getTracksDetails (попытка $attempt/2): ${e.message}")
                                    if (attempt < 2) delay(600L)
                                }
                            }
                        }

                        val resolvedChunkPaths = arrayOfNulls<String>(chunk.size)
                        val pendingToDownload = mutableListOf<PendingChunkDownload>()

                        for ((chunkIndex, rawId) in chunk.withIndex()) {
                            ensureActive()
                            val baseId = normalizeCanonicalTrackId(rawId)
                            val track = knownTracksMap[baseId]

                            if (rawId.startsWith("local:")) {
                                val localPath = rawId.removePrefix("local:")
                                val exists = withContext(DispatcherIO) { localFileExists(localPath) }
                                if (exists) {
                                    claimedPathsInRun.add(localPath)
                                    resolvedChunkPaths[chunkIndex] = localPath
                                    alreadyOnDiskCount++
                                } else {
                                    skippedCount++
                                    failedTracks.add(
                                        FailedDownloadTrack(
                                            trackId = baseId,
                                            artist = "",
                                            title = localPath.substringAfterLast('/'),
                                            reason = "Локальный файл не найден на диске",
                                            isPermanent = true
                                        )
                                    )
                                }
                                processedCount++
                                activeDownloadProgress = activeDownloadProgress?.copy(
                                    downloadedCount = processedCount,
                                    skippedCount = skippedCount
                                )
                                continue
                            }

                            if (track == null) {
                                skippedCount++
                                processedCount++
                                failedTracks.add(
                                    FailedDownloadTrack(
                                        trackId = baseId,
                                        artist = "",
                                        title = "Трек #$baseId",
                                        reason = detailsFetchError ?: "Не удалось получить метаданные трека",
                                        isPermanent = false
                                    )
                                )
                                activeDownloadProgress = activeDownloadProgress?.copy(
                                    downloadedCount = processedCount,
                                    skippedCount = skippedCount
                                )
                                continue
                            }

                            val artist = track.artists.firstOrNull()?.name ?: "Unknown Artist"
                            val plainTitle = track.title.trim()
                            val displayTitle = LocalTrackResolver.formatTrackTitle(plainTitle, track.version)
                            val hasDistinctVersionTitle = !displayTitle.equals(plainTitle, ignoreCase = true)
                            val nameKey = "${artist.trim().lowercase()}::${displayTitle.lowercase()}"
                            val plainNameKey = "${artist.trim().lowercase()}::${plainTitle.lowercase()}"

                            val existingById = withContext(DispatcherIO) {
                                downloadManager.localTrackResolver.getDownloadedTrackPathById(baseId)
                            }
                            val existingByName = if (existingById == null) {
                                withContext(DispatcherIO) {
                                    downloadManager.getDownloadedTrackPath(artist, displayTitle)
                                }
                            } else null

                            // Обратная совместимость: если трек с version ранее был скачан старым кодом без version в имени,
                            // переиспользуем его (если базовое имя не зарезервировано за треком без version и ещё не занято).
                            val canUseLegacyPlainFile = hasDistinctVersionTitle && plainNameKey !in unversionedNameKeys
                            val legacyPlainFile = if (canUseLegacyPlainFile) {
                                withContext(DispatcherIO) {
                                    downloadManager.getDownloadedTrackPath(artist, plainTitle)
                                }
                            } else null

                            val preferredExisting = existingById ?: existingByName
                            val existingFile = when {
                                preferredExisting != null && preferredExisting !in claimedPathsInRun -> {
                                    if (legacyPlainFile != null && legacyPlainFile != preferredExisting && legacyPlainFile !in claimedPathsInRun) {
                                        supersededLegacyPaths.add(legacyPlainFile)
                                    }
                                    preferredExisting
                                }
                                preferredExisting == null && legacyPlainFile != null && legacyPlainFile !in claimedPathsInRun -> {
                                    legacyPlainFile
                                }
                                else -> preferredExisting ?: legacyPlainFile
                            }

                            if (existingFile != null && existingFile !in claimedPathsInRun) {
                                claimedPathsInRun.add(existingFile)
                                supersededLegacyPaths.remove(existingFile)
                                if (existingById == null) {
                                    claimedNameKeysInRun.add(nameKey)
                                    if (existingFile == legacyPlainFile) {
                                        claimedNameKeysInRun.add(plainNameKey)
                                    }
                                }
                                resolvedChunkPaths[chunkIndex] = existingFile
                                alreadyOnDiskCount++
                                processedCount++
                                activeDownloadProgress = activeDownloadProgress?.copy(
                                    downloadedCount = processedCount,
                                    skippedCount = skippedCount,
                                    currentTrackTitle = "$artist — $displayTitle"
                                )
                            } else {
                                val needsIdSuffix = (existingFile != null && existingFile in claimedPathsInRun) ||
                                    !claimedNameKeysInRun.add(nameKey)
                                pendingToDownload.add(PendingChunkDownload(chunkIndex, rawId, track, needsIdSuffix))
                            }
                        }

                        if (pendingToDownload.isNotEmpty()) {
                            val batchEligibleIds = pendingToDownload
                                .map { it.rawId }
                                .filter { !isExternalTrackId(it) && !it.startsWith("local:") }
                            val batchInfoMap = if (batchEligibleIds.isNotEmpty()) {
                                withContext(DispatcherIO) {
                                    downloadManager.getBatchTrackDownloadInfo(batchEligibleIds)
                                }
                            } else {
                                emptyMap()
                            }
                            for ((chunkIndex, rawId, track, needsIdSuffix) in pendingToDownload) {
                                ensureActive()
                                val baseId = normalizeCanonicalTrackId(rawId)
                                val artist = track.artists.firstOrNull()?.name ?: "Unknown Artist"
                                val displayTitle = LocalTrackResolver.formatTrackTitle(track.title, track.version)
                                activeDownloadProgress = activeDownloadProgress?.copy(
                                    currentTrackTitle = "$artist — $displayTitle"
                                )

                                val batchInfo = batchInfoMap[baseId] ?: batchInfoMap[rawId] ?: batchInfoMap[track.id]
                                val outcome = withContext(DispatcherIO) {
                                    downloadManager.ensureTrackFileDetailed(
                                        trackId = track.id,
                                        trackTitle = track.title,
                                        artistName = artist,
                                        batchInfo = batchInfo,
                                        albumTitle = track.albums.firstOrNull()?.title,
                                        year = track.albums.firstOrNull()?.year?.toString(),
                                        coverUri = track.coverUri,
                                        version = track.version,
                                        appendTrackIdSuffix = needsIdSuffix
                                    )
                                }

                                when (outcome) {
                                    is TrackDownloadOutcome.Success -> {
                                        claimedPathsInRun.add(outcome.path)
                                        supersededLegacyPaths.remove(outcome.path)
                                        resolvedChunkPaths[chunkIndex] = outcome.path
                                        if (outcome.alreadyExisted) {
                                            alreadyOnDiskCount++
                                        } else {
                                            newlyDownloadedCount++
                                        }
                                    }
                                    is TrackDownloadOutcome.Failed -> {
                                        skippedCount++
                                        failedTracks.add(
                                            FailedDownloadTrack(
                                                trackId = baseId,
                                                artist = artist,
                                                title = displayTitle,
                                                reason = outcome.reason,
                                                isPermanent = outcome.isPermanent
                                            )
                                        )
                                    }
                                }
                                processedCount++

                                activeDownloadProgress = activeDownloadProgress?.copy(
                                    downloadedCount = processedCount,
                                    skippedCount = skippedCount
                                )
                                onStatusMessage("📥 Скачивание: $processedCount/$totalTracks ($artist — $displayTitle)")
                            }
                        }

                        var chunkHadResolved = false
                        for (path in resolvedChunkPaths) {
                            if (path != null) {
                                orderedResolvedPaths.add(path)
                                chunkHadResolved = true
                            }
                        }

                        if (chunkHadResolved && localPl != null) {
                            val idx = localPlaylists.indexOfFirst { it.id == localPl.id }
                            if (idx >= 0) {
                                val cur = localPlaylists[idx]
                                val orderedSet = orderedResolvedPaths.toHashSet()
                                val preservedExtra = cur.trackPaths.filter { path ->
                                    path !in orderedSet && (path !in supersededLegacyPaths || path in claimedPathsInRun)
                                }
                                val mergedPaths = (orderedResolvedPaths + preservedExtra).distinct()
                                if (mergedPaths != cur.trackPaths) {
                                    localPlaylists[idx] = cur.copy(
                                        trackPaths = mergedPaths,
                                        updatedAt = currentTimeMillis()
                                    )
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        AppLogger.e("PlaylistDownloader", "Ошибка пачки скачивания: ${e.message}")
                    }
                }

                if (failedTracks.isNotEmpty()) {
                    lastDownloadReport = PlaylistDownloadReport(
                        playlistTitle = cleanTitle,
                        sourceKey = resolvedSourceKey,
                        totalCount = totalTracks,
                        newlyDownloadedCount = newlyDownloadedCount,
                        alreadyOnDiskCount = alreadyOnDiskCount,
                        failedTracks = failedTracks.toList()
                    )
                }

                val singleFailedHint = if (failedTracks.size == 1) {
                    val f = failedTracks.first()
                    val label = if (f.artist.isNotBlank()) "${f.artist} — ${f.title}" else f.title
                    ": $label (${f.reason})"
                } else ""

                val statusText = when {
                    newlyDownloadedCount == 0 && alreadyOnDiskCount > 0 && skippedCount == 0 ->
                        "✅ Все треки '$cleanTitle' уже скачаны ($alreadyOnDiskCount шт.)"
                    alreadyOnDiskCount > 0 && skippedCount > 0 ->
                        "✅ '$cleanTitle' обновлён (новых: $newlyDownloadedCount, уже были: $alreadyOnDiskCount, недоступно: $skippedCount$singleFailedHint)"
                    alreadyOnDiskCount > 0 ->
                        "✅ '$cleanTitle' обновлён (новых: $newlyDownloadedCount, уже были: $alreadyOnDiskCount)"
                    skippedCount > 0 ->
                        "✅ '$cleanTitle' сохранён ($newlyDownloadedCount скачано, $skippedCount недоступно$singleFailedHint)"
                    else ->
                        "✅ '$cleanTitle' полностью сохранён ($newlyDownloadedCount треков)!"
                }
                onStatusMessage(statusText)
            } catch (e: CancellationException) {
                AppLogger.d("PlaylistDownloader", "Скачивание плейлиста '$cleanTitle' прервано")
                throw e
            } catch (e: Throwable) {
                onStatusMessage("❌ Ошибка при скачивании плейлиста: ${e.message}")
            } finally {
                if (createLocalPlaylist) {
                    withContext(NonCancellable) {
                        val storagePath = getMusicStoragePath()
                        withContext(DispatcherIO) {
                            saveLocalPlaylists(storagePath, localPlaylists.toList())
                            notifyLocalPlaylistsChanged()
                        }
                    }
                }
                activeDownloadProgress = null
                activeDownloadJob = null
            }
        }
    }
}
