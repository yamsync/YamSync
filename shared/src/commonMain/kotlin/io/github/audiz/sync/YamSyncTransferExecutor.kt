package io.github.audiz.sync

import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.getFileSize
import io.github.audiz.loadLocalPlaylists
import io.github.audiz.localFileExists
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.YamSyncPlaylist
import io.github.audiz.models.YamSyncTrack
import io.github.audiz.models.YamSyncTransferProgress
import io.github.audiz.openTrackFileWriter
import io.github.audiz.player.TrackLoudnessStore
import io.github.audiz.resolveLocalPath
import io.github.audiz.sanitizeDirName
import io.github.audiz.sanitizeKeepSpaces
import io.github.audiz.saveLocalPlaylists
import io.github.audiz.scanDownloadedTracks
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class YamSyncDownloadResult(
    val total: Int,
    val success: Int,
    val failed: Int,
    val errors: List<String>,
)

internal class YamSyncTransferExecutor(
    private val scope: CoroutineScope,
    private val client: YamSyncClient,
    private val getMusicStoragePath: () -> String,
    private val getTrackLoudnessStore: () -> TrackLoudnessStore?,
    private val onTransferProgress: (matchKey: String, progress: YamSyncTransferProgress) -> Unit,
) {
    suspend fun downloadTracks(
        pair: YamSyncPairInfo,
        toDownload: List<YamSyncTrack>,
        shouldSkip: (YamSyncTrack) -> Boolean = { false },
        onTrackStart: (index: Int, total: Int, track: YamSyncTrack) -> Unit,
    ): YamSyncDownloadResult {
        val totalCount = toDownload.size
        var successCount = 0
        var failCount = 0
        val errorDetails = mutableListOf<String>()
        val basePath = getMusicStoragePath()
        val loudnessStore = getTrackLoudnessStore()
        val downloadedFilePathsByFileName = mutableMapOf<String, String>()
        val batchId = currentTimeMillis()
        YamSyncDiagnostics.record("download_batch_start", "batchId" to batchId, "files" to totalCount, "storagePath" to basePath)

        toDownload.forEachIndexed { i, track ->
            if (shouldSkip(track)) {
                YamSyncDiagnostics.record("file_download_skipped", "batchId" to batchId, "file" to track.fileName, "reason" to "removed_from_queue")
                return@forEachIndexed
            }
            onTrackStart(i + 1, totalCount, track)
            val cleanArtist = sanitizeDirName(track.artist.ifBlank { "Unknown Artist" })
            val cleanFileName = sanitizeKeepSpaces(track.fileName)
            val targetFolder = YamSyncManifestBuilder.resolveTargetSyncFolder(track.sourceFolder)
            val sep = if (basePath.contains('\\')) "\\" else "/"
            val syncBasePath = "${basePath.trimEnd('/', '\\')}$sep$targetFolder"
            val savedFilePath = "$syncBasePath$sep$cleanArtist$sep$cleanFileName"

            YamSyncDiagnostics.record(
                "file_save_start", "batchId" to batchId, "index" to (i + 1), "total" to totalCount,
                "file" to track.fileName, "expectedBytes" to track.fileSize, "targetPath" to savedFilePath,
            )
            val res = withContext(DispatcherIO) {
                runCatching { openTrackFileWriter(syncBasePath, cleanArtist, cleanFileName) }.mapCatching { writer ->
                    client.downloadTrackToFile(pair.ip, pair.port, pair.token, track, writer) { progress ->
                        scope.launch(Dispatchers.Main) {
                            onTransferProgress(track.matchKey, progress)
                        }
                    }.getOrThrow()
                }
            }

            withContext(DispatcherIO) {
                YamSyncDiagnostics.record(
                    "file_save_result", "batchId" to batchId, "file" to track.fileName,
                    "targetPath" to savedFilePath, "success" to res.isSuccess,
                    "receivedBytes" to res.getOrNull(), "exists" to localFileExists(savedFilePath),
                    "storedBytes" to getFileSize(savedFilePath),
                    "errorType" to res.exceptionOrNull()?.let { it::class.simpleName },
                )
            }
            res.fold(
                onSuccess = { size ->
                    downloadedFilePathsByFileName[cleanFileName.lowercase()] = savedFilePath
                    downloadedFilePathsByFileName[track.fileName.lowercase()] = savedFilePath
                    track.loudnessDb?.let { db ->
                        loudnessStore?.recordSavedTrack(savedFilePath, track.artist, track.title, db)
                    }
                    successCount++
                    onTransferProgress(
                        track.matchKey,
                        YamSyncTransferProgress(
                            fileName = track.fileName,
                            trackTitle = "${track.artist} — ${track.title}",
                            bytesTransferred = size,
                            totalBytes = size,
                            isCompleted = true,
                        ),
                    )
                },
                onFailure = { err ->
                    if (err is CancellationException) throw err
                    failCount++
                    val msg = err.message ?: err.toString()
                    errorDetails.add("${track.title}: $msg")
                    AppLogger.e(TAG, "YamSync: ❌ Ошибка скачивания файла ${track.fileName}: $msg", err)
                    onTransferProgress(
                        track.matchKey,
                        YamSyncTransferProgress(
                            fileName = track.fileName,
                            trackTitle = "${track.artist} — ${track.title}",
                            error = msg,
                            isCompleted = true,
                        ),
                    )
                },
            )
        }

        if (successCount > 0) {
            withContext(DispatcherIO) {
                val freshDownloaded = scanDownloadedTracks(basePath)
                val freshPathByFileName = HashMap<String, String>(freshDownloaded.size * 2)
                for (item in freshDownloaded) {
                    val p = item.realId?.ifBlank { item.id.removePrefix("local:") } ?: item.id.removePrefix("local:")
                    val fn = p.substringAfterLast('/').substringAfterLast('\\')
                    freshPathByFileName[fn.lowercase()] = p
                    freshPathByFileName[sanitizeKeepSpaces(fn).lowercase()] = p
                }
                val allLocal = loadLocalPlaylists(basePath)
                val updatedLocal = allLocal.map { pl ->
                    val updatedPaths = pl.trackPaths.map { originalPath ->
                        val fileName = originalPath.substringAfterLast('/').substringAfterLast('\\')
                        val cleanFileName = sanitizeKeepSpaces(fileName)
                        val directSaved = downloadedFilePathsByFileName[cleanFileName.lowercase()]
                            ?: downloadedFilePathsByFileName[fileName.lowercase()]
                        val matchedPath = freshPathByFileName[fileName.lowercase()]
                            ?: freshPathByFileName[cleanFileName.lowercase()]

                        directSaved
                            ?: matchedPath
                            ?: resolveLocalPath(originalPath).takeIf { localFileExists(it) }
                            ?: originalPath
                    }.distinctBy { it.substringAfterLast('/').substringAfterLast('\\').lowercase() }
                    pl.copy(trackPaths = updatedPaths)
                }
                saveLocalPlaylists(basePath, updatedLocal)
                val indexedPaths = freshDownloaded.mapTo(HashSet()) { it.realId ?: it.id.removePrefix("local:") }
                for (playlist in updatedLocal) {
                    val notIndexed = playlist.trackPaths.filter { it !in indexedPaths }
                    YamSyncDiagnostics.record(
                        "playlist_paths_written", "batchId" to batchId, "title" to playlist.title,
                        "tracks" to playlist.trackPaths.size, "pathsNotInStorageIndex" to notIndexed.size,
                    )
                    if (notIndexed.isNotEmpty()) {
                        YamSyncDiagnostics.record(
                            "playlist_paths_not_indexed", "batchId" to batchId, "title" to playlist.title,
                            "paths" to notIndexed.joinToString(" | "),
                        )
                    }
                }
            }
        }
        YamSyncDiagnostics.record(
            "download_batch_finished", "batchId" to batchId,
            "total" to totalCount, "success" to successCount, "failed" to failCount,
        )

        return YamSyncDownloadResult(totalCount, successCount, failCount, errorDetails)
    }

    fun applyRemoteMergedPlaylists(remotePlaylists: List<YamSyncPlaylist>) {
        val basePath = getMusicStoragePath()
        val loudnessStore = getTrackLoudnessStore()
        val currentLocal = loadLocalPlaylists(basePath)
        val downloadedTracks = scanDownloadedTracks(basePath)
        val downloadedPathByFileName = HashMap<String, String>(downloadedTracks.size * 2)
        val downloadedPathByTitle = HashMap<String, String>(downloadedTracks.size)
        for (item in downloadedTracks) {
            val p = item.realId?.ifBlank { item.id.removePrefix("local:") } ?: item.id.removePrefix("local:")
            val fn = p.substringAfterLast('/').substringAfterLast('\\')
            val fnLower = fn.lowercase()
            if (fnLower !in downloadedPathByFileName) downloadedPathByFileName[fnLower] = p
            val cleanFnLower = sanitizeKeepSpaces(fn).lowercase()
            if (cleanFnLower !in downloadedPathByFileName) downloadedPathByFileName[cleanFnLower] = p
            val t = item.title.trim().lowercase()
            if (t.isNotEmpty() && t !in downloadedPathByTitle) downloadedPathByTitle[t] = p
        }

        val updatedList = remotePlaylists.map { syncPl ->
            val trackPaths = syncPl.tracks.mapNotNull { syncTrack ->
                val cleanArtist = sanitizeDirName(syncTrack.artist.ifBlank { "Unknown Artist" })
                val cleanFileName = sanitizeKeepSpaces(syncTrack.fileName)
                val targetFolder = YamSyncManifestBuilder.resolveTargetSyncFolder(syncTrack.sourceFolder)
                val sep = if (basePath.contains('\\')) "\\" else "/"
                val fallbackCandidate = "${basePath.trimEnd('/', '\\')}$sep$targetFolder$sep$cleanArtist$sep$cleanFileName"
                val legacyCandidate = "${basePath.trimEnd('/', '\\')}${sep}YamSync$sep$cleanArtist$sep$cleanFileName"

                val existingOnDisk = resolveLocalPath(syncTrack.fileName).takeIf { localFileExists(it) }
                    ?: resolveLocalPath(fallbackCandidate).takeIf { localFileExists(it) }
                    ?: resolveLocalPath(legacyCandidate).takeIf { localFileExists(it) }
                if (existingOnDisk != null) {
                    syncTrack.loudnessDb?.let { db ->
                        loudnessStore?.recordSavedTrack(existingOnDisk, syncTrack.artist, syncTrack.title, db)
                    }
                    return@mapNotNull existingOnDisk
                }

                downloadedPathByFileName[syncTrack.fileName.lowercase()]
                    ?: downloadedPathByFileName[cleanFileName.lowercase()]
                    ?: downloadedPathByTitle[syncTrack.title.trim().lowercase()]
                    ?: fallbackCandidate
            }.distinctBy { it.substringAfterLast('/').substringAfterLast('\\').lowercase() }

            LocalPlaylist(
                id = syncPl.id,
                title = syncPl.title,
                description = syncPl.description,
                createdAt = syncPl.createdAt,
                updatedAt = syncPl.updatedAt,
                trackPaths = trackPaths,
            )
        }

        val updatedIds = updatedList.map { it.id }.toSet()
        val untouchedLocal = currentLocal.filter { it.id !in updatedIds }
        val combinedPlaylists = updatedList + untouchedLocal

        saveLocalPlaylists(basePath, combinedPlaylists)
    }

    private companion object {
        const val TAG = "YamSyncManager"
    }
}
