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
import io.github.audiz.likes.isUnavailableLikedTrackId
import io.github.audiz.localFileExists
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.isLocalTrackId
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
    val alreadyOnDiskCount: Int = 0,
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

internal fun playlistDownloadSourceKey(playlist: PlaylistInfo): String = when {
    !playlist.playlistUuid.isNullOrBlank() -> "playlist_${playlist.playlistUuid}"
    playlist.kind != null -> "playlist_${playlist.uid}_${playlist.kind}"
    else -> playlist.title
}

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
        downloadTrackListToLocal(
            title = playlist.title,
            trackIds = emptyList(),
            knownTracks = emptyList(),
            description = playlist.description ?: "",
            sourceKey = playlistDownloadSourceKey(playlist),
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

    private data class PendingTrackDownload(
        val index: Int,
        val rawId: String,
        val track: FullTrackInfo,
        val saveArtist: String,
        val artistNames: List<String>,
        val allowPrimaryArtistFallback: Boolean,
        val needsIdSuffix: Boolean,
    )

    private data class PreCheckResult(
        val resolvedPaths: Array<String?>,
        val pendingToDownload: List<PendingTrackDownload>,
        val claimedPathsInRun: MutableSet<String>,
        val supersededLegacyPaths: MutableSet<String>,
        val alreadyOnDiskCount: Int,
        val failedTracks: MutableList<FailedDownloadTrack>,
    )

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
            alreadyOnDiskCount = 0,
            isIndeterminate = true
        )

        activeDownloadJob = scope.launch(coroutineExceptionHandler) {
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
                val knownTracksMap = mutableMapOf<String, FullTrackInfo>()
                for (track in knownTracks) {
                    val baseId = normalizeCanonicalTrackId(track.id)
                    if (baseId.isNotEmpty() && !knownTracksMap.containsKey(baseId)) knownTracksMap[baseId] = track
                    track.realId?.let(::normalizeCanonicalTrackId)?.takeIf { it.isNotEmpty() }?.let { realBase ->
                        if (!knownTracksMap.containsKey(realBase)) knownTracksMap[realBase] = track
                    }
                }

                val missingDetailIds = cleanTrackIdList.filter { rawId ->
                    !rawId.startsWith("local:") &&
                        !isExternalTrackId(rawId) &&
                        !isUnavailableLikedTrackId(rawId) &&
                        !knownTracksMap.containsKey(normalizeCanonicalTrackId(rawId))
                }
                val detailsFetchErrors = mutableMapOf<String, String>()
                if (missingDetailIds.isNotEmpty()) {
                    var fetchedCount = 0
                    for (batch in missingDetailIds.chunked(50)) {
                        ensureActive()
                        activeDownloadProgress = activeDownloadProgress?.copy(
                            currentTrackTitle = "Загрузка списка ($fetchedCount/${missingDetailIds.size})...",
                            isIndeterminate = true,
                        )
                        var batchError: String? = null
                        for (attempt in 1..2) {
                            try {
                                val detailsResp = withContext(DispatcherIO) {
                                    repository.getTracksDetails(batch)
                                }
                                for (track in detailsResp.result) {
                                    val baseId = normalizeCanonicalTrackId(track.id)
                                    knownTracksMap[baseId] = track
                                    track.realId?.let(::normalizeCanonicalTrackId)?.takeIf { it.isNotEmpty() }?.let {
                                        knownTracksMap[it] = track
                                    }
                                }
                                batchError = null
                                break
                            } catch (e: Throwable) {
                                if (e is CancellationException) throw e
                                batchError = downloadManager.classifyDownloadError(e).first
                                AppLogger.e("PlaylistDownloader", "Ошибка getTracksDetails (попытка $attempt/2): ${e.message}")
                                if (attempt < 2) delay(600L)
                            }
                        }
                        if (batchError != null) {
                            for (rawId in batch) {
                                detailsFetchErrors[normalizeCanonicalTrackId(rawId)] = batchError
                            }
                        }
                        fetchedCount += batch.size
                    }
                }

                activeDownloadProgress = activeDownloadProgress?.copy(
                    currentTrackTitle = "Проверка треков на диске...",
                    isIndeterminate = true,
                )

                val preCheck = withContext(DispatcherIO) {
                    preCheckTracksOnDisk(
                        cleanTrackIdList = cleanTrackIdList,
                        knownTracksMap = knownTracksMap,
                        detailsFetchErrors = detailsFetchErrors,
                    )
                }

                val resolvedPaths = preCheck.resolvedPaths
                val claimedPathsInRun = preCheck.claimedPathsInRun
                val supersededLegacyPaths = preCheck.supersededLegacyPaths
                alreadyOnDiskCount = preCheck.alreadyOnDiskCount
                failedTracks.addAll(preCheck.failedTracks)
                skippedCount = failedTracks.size

                fun syncResolvedIntoLocalPlaylist() {
                    if (localPl == null) return
                    val orderedResolvedPaths = resolvedPaths.filterNotNull()
                    if (orderedResolvedPaths.isEmpty()) return
                    val idx = localPlaylists.indexOfFirst { it.id == localPl.id }
                    if (idx < 0) return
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

                syncResolvedIntoLocalPlaylist()

                val pendingToDownload = preCheck.pendingToDownload
                if (pendingToDownload.isNotEmpty()) {
                    val toDownloadTotal = pendingToDownload.size
                    var processedPending = 0
                    var failedInDownload = 0
                    activeDownloadProgress = PlaylistDownloadProgress(
                        playlistId = resolvedSourceKey,
                        playlistTitle = cleanTitle,
                        downloadedCount = 0,
                        totalCount = toDownloadTotal,
                        currentTrackTitle = "",
                        skippedCount = 0,
                        alreadyOnDiskCount = alreadyOnDiskCount,
                        isIndeterminate = false,
                    )
                    val startMessage = if (alreadyOnDiskCount > 0) {
                        "📥 Скачивание '$cleanTitle': $toDownloadTotal новых (уже на диске: $alreadyOnDiskCount)"
                    } else {
                        "📥 Скачивание '$cleanTitle': 0/$toDownloadTotal"
                    }
                    onStatusMessage(startMessage)

                    for (downloadBatch in pendingToDownload.chunked(10)) {
                        ensureActive()
                        val batchEligibleIds = downloadBatch
                            .map { it.rawId }
                            .filter { !isExternalTrackId(it) && !it.startsWith("local:") }
                        val batchInfoMap = if (batchEligibleIds.isNotEmpty()) {
                            try {
                                withContext(DispatcherIO) {
                                    downloadManager.getBatchTrackDownloadInfo(batchEligibleIds)
                                }
                            } catch (e: Throwable) {
                                if (e is CancellationException) throw e
                                AppLogger.e("PlaylistDownloader", "Ошибка пачки метаданных загрузки: ${e.message}")
                                emptyMap()
                            }
                        } else {
                            emptyMap()
                        }

                        var batchHadResolved = false
                        for (item in downloadBatch) {
                            ensureActive()
                            val baseId = normalizeCanonicalTrackId(item.rawId)
                            val track = item.track
                            val displayArtist = item.artistNames.firstOrNull() ?: item.saveArtist
                            val displayTitle = LocalTrackResolver.formatTrackTitle(track.title, track.version)
                            activeDownloadProgress = activeDownloadProgress?.copy(
                                currentTrackTitle = "$displayArtist — $displayTitle",
                            )

                            val batchInfo = batchInfoMap[baseId] ?: batchInfoMap[item.rawId] ?: batchInfoMap[track.id]
                            val outcome = withContext(DispatcherIO) {
                                downloadManager.ensureTrackFileDetailed(
                                    trackId = track.id,
                                    trackTitle = track.title,
                                    artistName = item.saveArtist,
                                    batchInfo = batchInfo,
                                    albumTitle = track.albums.firstOrNull()?.title,
                                    year = track.albums.firstOrNull()?.year?.toString(),
                                    coverUri = track.coverUri,
                                    version = track.version,
                                    appendTrackIdSuffix = item.needsIdSuffix,
                                    allArtistNames = item.artistNames,
                                    allowPrimaryArtistFallback = item.allowPrimaryArtistFallback,
                                )
                            }

                            when (outcome) {
                                is TrackDownloadOutcome.Success -> {
                                    claimedPathsInRun.add(outcome.path)
                                    supersededLegacyPaths.remove(outcome.path)
                                    resolvedPaths[item.index] = outcome.path
                                    batchHadResolved = true
                                    if (outcome.alreadyExisted) {
                                        alreadyOnDiskCount++
                                    } else {
                                        newlyDownloadedCount++
                                    }
                                }
                                is TrackDownloadOutcome.Failed -> {
                                    skippedCount++
                                    failedInDownload++
                                    failedTracks.add(
                                        FailedDownloadTrack(
                                            trackId = baseId,
                                            artist = displayArtist,
                                            title = displayTitle,
                                            reason = outcome.reason,
                                            isPermanent = outcome.isPermanent
                                        )
                                    )
                                }
                            }
                            processedPending++

                            activeDownloadProgress = activeDownloadProgress?.copy(
                                downloadedCount = processedPending,
                                skippedCount = failedInDownload,
                                alreadyOnDiskCount = alreadyOnDiskCount,
                            )
                            onStatusMessage("📥 Скачивание: $processedPending/$toDownloadTotal ($displayArtist — $displayTitle)")
                        }

                        if (batchHadResolved) {
                            syncResolvedIntoLocalPlaylist()
                        }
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

    private suspend fun preCheckTracksOnDisk(
        cleanTrackIdList: List<String>,
        knownTracksMap: Map<String, FullTrackInfo>,
        detailsFetchErrors: Map<String, String>,
    ): PreCheckResult {
        val resolver = downloadManager.localTrackResolver
        val resolvedPaths = arrayOfNulls<String>(cleanTrackIdList.size)
        val pendingToDownload = mutableListOf<PendingTrackDownload>()
        val claimedPathsInRun = mutableSetOf<String>()
        val claimedNameKeysInRun = mutableSetOf<String>()
        val supersededLegacyPaths = mutableSetOf<String>()
        val failedTracks = mutableListOf<FailedDownloadTrack>()
        var alreadyOnDiskCount = 0

        // Предварительно резервируем ключи треков без version и сольных треков по всему списку,
        // чтобы треки с version или фиты не забирали чужие файлы раньше их владельца.
        val unversionedNameKeys = mutableSetOf<String>()
        val soloDisplayNameKeys = mutableSetOf<String>()
        val soloPlainNameKeys = mutableSetOf<String>()
        for (rawId in cleanTrackIdList) {
            val track = knownTracksMap[normalizeCanonicalTrackId(rawId)] ?: continue
            val cleanedArtists = track.artists.mapNotNull { it.name.trim().takeIf(String::isNotEmpty) }
            val primaryArtist = cleanedArtists.firstOrNull() ?: "Unknown Artist"
            val joinedArtists = cleanedArtists.joinToString(", ").ifBlank { primaryArtist }
            val plainTitle = track.title.trim()
            val displayTitle = LocalTrackResolver.formatTrackTitle(plainTitle, track.version)
            val primaryPlainKey = "${primaryArtist.lowercase()}::${plainTitle.lowercase()}"
            val primaryDisplayKey = "${primaryArtist.lowercase()}::${displayTitle.lowercase()}"
            if (track.version.isNullOrBlank()) {
                unversionedNameKeys.add(primaryPlainKey)
                unversionedNameKeys.add("${joinedArtists.lowercase()}::${plainTitle.lowercase()}")
            }
            if (cleanedArtists.size <= 1) {
                soloDisplayNameKeys.add(primaryDisplayKey)
                soloPlainNameKeys.add(primaryPlainKey)
            }
        }

        for ((index, rawId) in cleanTrackIdList.withIndex()) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val baseId = normalizeCanonicalTrackId(rawId)

            if (rawId.startsWith("local:")) {
                val localPath = rawId.removePrefix("local:")
                if (localFileExists(localPath)) {
                    claimedPathsInRun.add(localPath)
                    resolvedPaths[index] = localPath
                    alreadyOnDiskCount++
                } else {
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
                continue
            }

            val track = knownTracksMap[baseId]
            if (track == null) {
                failedTracks.add(
                    FailedDownloadTrack(
                        trackId = baseId,
                        artist = "",
                        title = "Трек #$baseId",
                        reason = detailsFetchErrors[baseId] ?: "Не удалось получить метаданные трека",
                        isPermanent = false
                    )
                )
                continue
            }

            val cleanedArtists = track.artists.mapNotNull { it.name.trim().takeIf(String::isNotEmpty) }
            val primaryArtist = cleanedArtists.firstOrNull() ?: "Unknown Artist"
            val joinedArtists = cleanedArtists.joinToString(", ").ifBlank { primaryArtist }
            val effectiveArtistNames = cleanedArtists.ifEmpty { listOf(primaryArtist) }
            val hasMultipleArtists = joinedArtists != primaryArtist
            val plainTitle = track.title.trim()
            val displayTitle = LocalTrackResolver.formatTrackTitle(plainTitle, track.version)
            val hasDistinctVersionTitle = !displayTitle.equals(plainTitle, ignoreCase = true)

            val primaryDisplayKey = "${primaryArtist.lowercase()}::${displayTitle.lowercase()}"
            val primaryPlainKey = "${primaryArtist.lowercase()}::${plainTitle.lowercase()}"
            val joinedPlainKey = "${joinedArtists.lowercase()}::${plainTitle.lowercase()}"
            val allowPrimaryFallback = !hasMultipleArtists || primaryDisplayKey !in soloDisplayNameKeys

            val existingByRealPath = track.realId
                ?.takeIf { isLocalTrackId(it) || it.contains('/') || it.contains('\\') }
                ?.removePrefix("local:")
                ?.takeIf { localFileExists(it) }

            val existingById = if (existingByRealPath == null) {
                resolver.getDownloadedTrackPathById(baseId)
            } else null

            val existingByName = if (existingByRealPath == null && existingById == null) {
                resolver.getDownloadedTrackPathForArtists(
                    artists = effectiveArtistNames,
                    title = displayTitle,
                    allowPrimaryArtistFallback = allowPrimaryFallback,
                )
            } else null

            val legacyPlainFile = if (hasDistinctVersionTitle) {
                val joinedLegacy = if (hasMultipleArtists && joinedPlainKey !in unversionedNameKeys) {
                    resolver.getDownloadedTrackPathExact(joinedArtists, plainTitle)
                } else null
                joinedLegacy ?: if (
                    primaryPlainKey !in unversionedNameKeys &&
                    (!hasMultipleArtists || primaryPlainKey !in soloPlainNameKeys)
                ) {
                    resolver.getDownloadedTrackPathExact(primaryArtist, plainTitle)
                } else null
            } else null

            val preferredExisting = existingByRealPath ?: existingById ?: existingByName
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
                if (existingById == null && existingByRealPath == null) {
                    val claimedArtist = if (hasMultipleArtists && !allowPrimaryFallback) joinedArtists else primaryArtist
                    claimedNameKeysInRun.add("${claimedArtist.lowercase()}::${displayTitle.lowercase()}")
                    if (existingFile == legacyPlainFile) {
                        claimedNameKeysInRun.add(primaryPlainKey)
                    }
                }
                resolvedPaths[index] = existingFile
                alreadyOnDiskCount++
            } else if (isUnavailableLikedTrackId(rawId)) {
                failedTracks.add(
                    FailedDownloadTrack(
                        trackId = baseId,
                        artist = primaryArtist,
                        title = displayTitle,
                        reason = "Источник трека недоступен",
                        isPermanent = true,
                    )
                )
            } else {
                val saveArtist = if (hasMultipleArtists && !allowPrimaryFallback) joinedArtists else primaryArtist
                val saveNameKey = "${saveArtist.lowercase()}::${displayTitle.lowercase()}"
                val needsIdSuffix = (existingFile != null && existingFile in claimedPathsInRun) ||
                    !claimedNameKeysInRun.add(saveNameKey)
                pendingToDownload.add(
                    PendingTrackDownload(
                        index = index,
                        rawId = rawId,
                        track = track,
                        saveArtist = saveArtist,
                        artistNames = effectiveArtistNames,
                        allowPrimaryArtistFallback = allowPrimaryFallback,
                        needsIdSuffix = needsIdSuffix,
                    )
                )
            }
        }

        return PreCheckResult(
            resolvedPaths = resolvedPaths,
            pendingToDownload = pendingToDownload,
            claimedPathsInRun = claimedPathsInRun,
            supersededLegacyPaths = supersededLegacyPaths,
            alreadyOnDiskCount = alreadyOnDiskCount,
            failedTracks = failedTracks,
        )
    }
}
