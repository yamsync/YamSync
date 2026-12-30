package io.github.audiz.download

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.clearAllDownloadedMusic
import io.github.audiz.clearPlaylistsCache
import io.github.audiz.copyFileToDirectPath
import io.github.audiz.copyFileToFolder
import io.github.audiz.deleteTrackFile
import io.github.audiz.external.extractSoundCloudTrackId
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.isExternalTrackId
import io.github.audiz.external.isSoundCloudTrackId
import io.github.audiz.external.isYouTubeTrackId
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.loadAppConfig
import io.github.audiz.localFileExists
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.saveAppConfig
import io.github.audiz.saveFileToDirectPath
import io.github.audiz.saveTrackFile
import io.github.audiz.saveTrackToFolder
import io.github.audiz.models.BatchTrackDownloadInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.sanitizeDirName
import io.github.audiz.trackFileExists
import io.github.audiz.ui.CoverImageLoader
import io.github.audiz.util.AudioMetadataTagger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.audiz.player.TrackLoudnessStore
import io.github.audiz.util.AppLogger

sealed class TrackDownloadOutcome {
    data class Success(val path: String, val alreadyExisted: Boolean) : TrackDownloadOutcome()
    data class Failed(val reason: String, val isPermanent: Boolean) : TrackDownloadOutcome()
}

class DownloadManager(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    val localTrackResolver: LocalTrackResolver,
    private val getSelectedQuality: () -> String,
    private val getPlayingTrackId: () -> String?,
    private val getPlayingTrackTitle: () -> String,
    private val getPlayingArtistName: () -> String,
    private val getPlayingFilePath: () -> String?,
    private val onUpdatePlayingFilePath: (String) -> Unit = {},
    private val onStopPlayback: () -> Unit = {},
    private val onTrackDeleted: ((trackId: String, wasPlaying: Boolean, removePlaylistEntries: Boolean) -> Unit)? = null,
    private val onAllTracksCleared: (() -> Unit)? = null,
    private val onError: (String) -> Unit = {},
    private val onStatusMessage: (String) -> Unit = {},
    private val findTrackInfo: ((String) -> FullTrackInfo?)? = null,
    private val getPlayingTrackCoverUrl: (() -> String?)? = null,
    private val onStorageStatusMessage: (String) -> Unit = onStatusMessage
) {
    internal var trackLoudnessStore: TrackLoudnessStore? = null
    /**
     * Вторичный конструктор для 100% обратной совместимости.
     */
    constructor(
        scope: CoroutineScope,
        repository: MusicRepository,
        getMusicStoragePath: () -> String,
        getSelectedQuality: () -> String,
        getPlayingTrackId: () -> String?,
        getPlayingTrackTitle: () -> String,
        getPlayingArtistName: () -> String,
        getPlayingFilePath: () -> String?,
        onUpdatePlayingFilePath: (String) -> Unit = {},
        onStopPlayback: () -> Unit = {},
        onTrackDeleted: ((trackId: String, wasPlaying: Boolean, removePlaylistEntries: Boolean) -> Unit)? = null,
        onAllTracksCleared: (() -> Unit)? = null,
        onError: (String) -> Unit = {},
        onStatusMessage: (String) -> Unit = {},
        findTrackInfo: ((String) -> FullTrackInfo?)? = null,
        getPlayingTrackCoverUrl: (() -> String?)? = null
    ) : this(
        scope = scope,
        repository = repository,
        localTrackResolver = LocalTrackResolver(getMusicStoragePath),
        getSelectedQuality = getSelectedQuality,
        getPlayingTrackId = getPlayingTrackId,
        getPlayingTrackTitle = getPlayingTrackTitle,
        getPlayingArtistName = getPlayingArtistName,
        getPlayingFilePath = getPlayingFilePath,
        onUpdatePlayingFilePath = onUpdatePlayingFilePath,
        onStopPlayback = onStopPlayback,
        onTrackDeleted = onTrackDeleted,
        onAllTracksCleared = onAllTracksCleared,
        onError = onError,
        onStatusMessage = onStatusMessage,
        findTrackInfo = findTrackInfo,
        getPlayingTrackCoverUrl = getPlayingTrackCoverUrl
    )

    private val getMusicStoragePath: () -> String get() = localTrackResolver.getMusicStoragePath
    var downloadingTrackId by mutableStateOf<String?>(null)
        private set

    var isTrackDownloading by mutableStateOf(false)
        private set

    var downloadVersion by mutableStateOf(0)
        private set

    var autoSaveMode by mutableStateOf(
        AutoSaveToDiskMode.fromConfig(
            rawMode = loadAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK_MODE),
            legacyRecordToDisk = loadAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK)?.toBooleanStrictOrNull(),
            legacyOnlyListened = loadAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK_ONLY_LISTENED)?.toBooleanStrictOrNull(),
        )
    )
        private set

    val isRecordToDiskActive: Boolean
        get() = autoSaveMode.savesPlaybackStream

    val isRecordOnlyListenedActive: Boolean
        get() = autoSaveMode.savesListenedPlayback

    fun incrementDownloadVersion() {
        localTrackResolver.invalidateCache()
        downloadVersion++
    }

    fun updateAutoSaveMode(mode: AutoSaveToDiskMode) {
        if (autoSaveMode == mode) return
        autoSaveMode = mode
        saveAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK_MODE, mode.key)
        saveAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK, mode.savesPlaybackStream.toString())
        saveAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK_ONLY_LISTENED, mode.savesListenedPlayback.toString())
        AppLogger.d("DownloadManager", "Auto-save mode установлен в: ${mode.key}")

        val playingId = getPlayingTrackId()
        if (mode == AutoSaveToDiskMode.ALL && getPlayingFilePath() == null && playingId != null) {
            downloadTrack(playingId, getPlayingTrackTitle(), getPlayingArtistName())
        }
    }

    fun toggleRecordToDisk(active: Boolean = !isRecordToDiskActive) {
        val next = when {
            !active -> AutoSaveToDiskMode.OFF
            autoSaveMode.savesListenedPlayback -> AutoSaveToDiskMode.LISTENED_80
            else -> AutoSaveToDiskMode.ALL
        }
        updateAutoSaveMode(next)
    }

    fun toggleRecordOnlyListened(active: Boolean = !isRecordOnlyListenedActive) {
        updateAutoSaveMode(if (active) AutoSaveToDiskMode.LISTENED_80 else AutoSaveToDiskMode.ALL)
    }

    val isCurrentTrackSavingToDisk: Boolean
        get() = isTrackDownloading && downloadingTrackId == getPlayingTrackId()

    /**
     * 🔥 Скачивание трека по клику (с автоматическим встраиванием обложки и метаданных)
     */
    fun downloadTrack(
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null
    ) {
        if (isTrackDownloading) return
        if (isLocalTrackId(trackId)) {
            onError("✅ Файл уже находится на диске: $trackTitle")
            return
        }

        scope.launch {
            isTrackDownloading = true
            downloadingTrackId = trackId
            try {
                val quality = getSelectedQuality()
                val cleanArtist = artistName.trim()
                val cleanTitle = trackTitle.trim()
                val isHqUpgradeTarget = quality == "2" && !io.github.audiz.external.isExternalTrackId(trackId)
                val existingLocal = withContext(DispatcherIO) {
                    localTrackResolver.findLocalTrackFile(trackId, cleanArtist, cleanTitle, quality)
                }
                if (existingLocal != null && (!isHqUpgradeTarget || existingLocal.contains("/HQ/", ignoreCase = true) || existingLocal.contains("\\HQ\\", ignoreCase = true))) {
                    AppLogger.d("DownloadManager", "⏭️ Трек уже существует на диске: $existingLocal")
                    onError("✅ Уже скачан: $cleanTitle")
                    return@launch
                }

                val audioData = io.github.audiz.stream.LocalStreamProxy.exportSessionAudio(trackId, quality)
                    ?: repository.downloadTrackAudio(trackId, quality = quality)

                val rawExtension = audioData.type.substringBefore("-")
                val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension
                val fullFileName = sanitizeKeepSpaces(if (cleanArtist.isNotEmpty()) {
                    "$cleanArtist — $cleanTitle.$extension"
                } else {
                    "$cleanTitle.$extension"
                })

                val qualityFolder = when {
                    io.github.audiz.external.isSoundCloudTrackId(trackId) -> "SoundCloud"
                    io.github.audiz.external.isYouTubeTrackId(trackId) -> "YouTube"
                    quality == "2" -> "HQ"
                    else -> "LQ"
                }
                val storagePath = getMusicStoragePath()
                val basePath = "$storagePath/$qualityFolder"

                if (trackFileExists(basePath, cleanArtist, fullFileName)) {
                    AppLogger.d("DownloadManager", "⏭️ Трек уже существует: $fullFileName")
                    onError("✅ Уже скачан: $fullFileName")
                    return@launch
                }

                val taggedBytes = prepareAndTagAudio(
                    trackId = trackId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    extension = extension,
                    rawAudioBytes = audioData.result,
                    albumTitle = albumTitle,
                    year = year,
                    coverUri = coverUri
                )

                AppLogger.d("DownloadManager", "Saving to: $basePath / $cleanArtist / $fullFileName (size: ${taggedBytes.size} bytes)")
                saveTrackFile(basePath, cleanArtist, fullFileName, taggedBytes)
                val savedPath = "$basePath/${sanitizeKeepSpaces(cleanArtist)}/$fullFileName"
                trackLoudnessStore?.recordSavedTrack(
                    filePath = savedPath,
                    artist = cleanArtist,
                    title = cleanTitle,
                    loudnessDb = audioData.loudnessDb,
                    r128 = findTrackInfo?.invoke(trackId)?.r128,
                )
                localTrackResolver.invalidateCache()
                downloadVersion++

                if (getPlayingTrackId() == trackId) {
                    onUpdatePlayingFilePath(savedPath)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: e.toString()
                val userMsg = if (msg.contains("connect", ignoreCase = true) || msg.contains("host", ignoreCase = true) || msg.contains("socket", ignoreCase = true)) {
                    "Не удалось скачать трек: нет подключения к интернету"
                } else {
                    "Ошибка скачивания трека: $msg"
                }
                onError(userMsg)
            } finally {
                isTrackDownloading = false
                downloadingTrackId = null
            }
        }
    }

    fun deleteTrack(
        trackId: String,
        trackTitle: String,
        artistName: String,
        exactFilePath: String? = null,
        removePlaylistEntries: Boolean = true
    ) {
        scope.launch {
            try {
                val cleanArtist = artistName.trim()
                val cleanTitle = trackTitle.trim()

                val resolvedPath = withContext(DispatcherIO) {
                    when {
                        exactFilePath != null -> exactFilePath
                        trackId.startsWith("local:") -> trackId.removePrefix("local:")
                        isLocalTrackId(trackId) -> trackId
                        localFileExists(trackId) -> trackId
                        else -> {
                            localTrackResolver.findLocalTrackFile(
                                trackId = trackId,
                                artist = cleanArtist,
                                title = cleanTitle,
                                selectedQuality = getSelectedQuality()
                            )
                        }
                    }
                }

                val playingFilePath = getPlayingFilePath()?.removePrefix("local:")
                val localPath = resolvedPath ?: if (
                    (getPlayingTrackId() == trackId || getPlayingTrackId()?.removePrefix("local:") == trackId.removePrefix("local:")) &&
                    playingFilePath != null && withContext(DispatcherIO) { localFileExists(playingFilePath) }
                ) {
                    playingFilePath
                } else null

                val playingId = getPlayingTrackId()
                val isPlayingCurrent = (playingId != null && (
                    playingId == trackId ||
                    playingId.removePrefix("local:") == trackId.removePrefix("local:") ||
                    (localPath != null && (playingId == localPath || playingId.removePrefix("local:") == localPath))
                )) || (playingFilePath != null && (
                    playingFilePath == trackId ||
                    playingFilePath == trackId.removePrefix("local:") ||
                    (localPath != null && playingFilePath == localPath)
                ))

                // Если трек сейчас играет, останавливаем его воспроизведение перед удалением файла с диска
                if (isPlayingCurrent) {
                    onStopPlayback()
                }
                val storagePath = getMusicStoragePath()

                val success = withContext(DispatcherIO) {
                    deleteTrackFile(
                        basePath = if (exactFilePath == null) storagePath else "",
                        artist = cleanArtist,
                        trackTitle = cleanTitle,
                        localFilePath = localPath
                    )
                }

                if (success) {
                    trackLoudnessStore?.removeTrack(localPath, cleanArtist, cleanTitle)
                    LocalTrackResolver.invalidateAllCaches()
                    downloadVersion++
                    onTrackDeleted?.invoke(trackId, isPlayingCurrent, removePlaylistEntries)
                    onError("🗑️ Трек удален с диска: $cleanTitle")
                } else {
                    onError("Не удалось найти или удалить файл на диске: $cleanTitle")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError("Ошибка при удалении трека: ${e.message}")
            }
        }
    }

    fun clearPlaylistsCache() {
        scope.launch {
            try {
                val storagePath = getMusicStoragePath()
                val count = withContext(DispatcherIO) {
                    io.github.audiz.clearPlaylistsCache(storagePath)
                }
                onStorageStatusMessage("✅ Кеш плейлистов очищен ($count файлов удалено)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onStorageStatusMessage("❌ Ошибка очистки кеша: ${e.message}")
            }
        }
    }

    fun clearAllDownloadedMusic() {
        scope.launch {
            try {
                onStopPlayback()
                val storagePath = getMusicStoragePath()
                val count = withContext(DispatcherIO) {
                    io.github.audiz.clearAllDownloadedMusic(storagePath)
                }
                localTrackResolver.invalidateCache()
                downloadVersion++
                onAllTracksCleared?.invoke()
                onStorageStatusMessage("✅ Удалено скачанных треков: $count шт.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onStorageStatusMessage("❌ Ошибка удаления музыки: ${e.message}")
            }
        }
    }

    fun sanitizeKeepSpaces(input: String): String = LocalTrackResolver.sanitizeKeepSpaces(input)

    /**
     * Проверка, скачан ли трек на диск (в HQ или LQ или в корневую папку)
     */
    fun isTrackDownloaded(artistName: String, trackTitle: String): Boolean {
        @Suppress("UNUSED_VARIABLE")
        val version = downloadVersion
        return localTrackResolver.isTrackDownloaded(artistName, trackTitle)
    }

    fun getDownloadedTrackPath(artistName: String, trackTitle: String): String? {
        @Suppress("UNUSED_VARIABLE")
        val version = downloadVersion
        return localTrackResolver.getDownloadedTrackPath(artistName, trackTitle)
    }

    /**
     * Гарантирует наличие файла трека на диске (находит существующий или скачивает его с встраиванием тегов)
     */
    suspend fun ensureTrackFile(
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null,
        version: String? = null,
        allArtistNames: List<String> = emptyList(),
    ): String? = ensureTrackFileWithInfo(
        trackId = trackId,
        trackTitle = trackTitle,
        artistName = artistName,
        batchInfo = null,
        albumTitle = albumTitle,
        year = year,
        coverUri = coverUri,
        version = version,
        allArtistNames = allArtistNames,
    )

    suspend fun ensureTrackFileWithInfo(
        trackId: String,
        trackTitle: String,
        artistName: String,
        batchInfo: BatchTrackDownloadInfo? = null,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null,
        version: String? = null,
        appendTrackIdSuffix: Boolean = false,
        allArtistNames: List<String> = emptyList(),
        allowPrimaryArtistFallback: Boolean = true,
    ): String? {
        return when (
            val outcome = ensureTrackFileDetailed(
                trackId = trackId,
                trackTitle = trackTitle,
                artistName = artistName,
                batchInfo = batchInfo,
                albumTitle = albumTitle,
                year = year,
                coverUri = coverUri,
                version = version,
                appendTrackIdSuffix = appendTrackIdSuffix,
                allArtistNames = allArtistNames,
                allowPrimaryArtistFallback = allowPrimaryArtistFallback,
            )
        ) {
            is TrackDownloadOutcome.Success -> outcome.path
            is TrackDownloadOutcome.Failed -> null
        }
    }

    suspend fun ensureTrackFileDetailed(
        trackId: String,
        trackTitle: String,
        artistName: String,
        batchInfo: BatchTrackDownloadInfo? = null,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null,
        version: String? = null,
        appendTrackIdSuffix: Boolean = false,
        allArtistNames: List<String> = emptyList(),
        allowPrimaryArtistFallback: Boolean = true,
    ): TrackDownloadOutcome {
        if (trackId.startsWith("local:")) {
            val localPath = trackId.removePrefix("local:")
            if (localFileExists(localPath)) {
                return TrackDownloadOutcome.Success(localPath, alreadyExisted = true)
            }
            return TrackDownloadOutcome.Failed("Локальный файл не найден на диске", isPermanent = true)
        }

        val cleanArtist = artistName.trim()
        val displayTitle = LocalTrackResolver.formatTrackTitle(trackTitle, version)
        val suffixId = when {
            isYouTubeTrackId(trackId) -> extractYouTubeVideoId(trackId)
            isSoundCloudTrackId(trackId) -> extractSoundCloudTrackId(trackId)
            else -> trackId.trim().removePrefix("local:").substringBefore(":")
                .takeIf { it.isNotBlank() && it.all(Char::isDigit) }
        }
        val fileTitle = if (appendTrackIdSuffix && !suffixId.isNullOrBlank()) {
            "$displayTitle [$suffixId]"
        } else {
            displayTitle
        }

        localTrackResolver.getDownloadedTrackPathById(trackId)?.let { existingById ->
            return TrackDownloadOutcome.Success(existingById, alreadyExisted = true)
        }

        val existing = if (allArtistNames.isNotEmpty()) {
            localTrackResolver.getDownloadedTrackPathForArtists(
                artists = allArtistNames,
                title = fileTitle,
                allowPrimaryArtistFallback = allowPrimaryArtistFallback,
            ) ?: localTrackResolver.getDownloadedTrackPathExact(cleanArtist, fileTitle)
        } else {
            getDownloadedTrackPath(cleanArtist, fileTitle)
        }
        if (existing != null) {
            return TrackDownloadOutcome.Success(existing, alreadyExisted = true)
        }

        var lastError: Throwable? = null
        val maxAttempts = 2
        for (attempt in 1..maxAttempts) {
            try {
                val quality = getSelectedQuality()
                val audioData = if (attempt == 1 && batchInfo != null) {
                    repository.downloadTrackAudioFromInfo(batchInfo)
                } else {
                    (if (attempt == 1) io.github.audiz.stream.LocalStreamProxy.exportSessionAudio(trackId, quality) else null)
                        ?: repository.downloadTrackAudio(trackId, quality = quality)
                }

                val rawExtension = audioData.type.substringBefore("-")
                val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension
                val fullFileName = sanitizeKeepSpaces(if (cleanArtist.isNotEmpty()) {
                    "$cleanArtist — $fileTitle.$extension"
                } else {
                    "$fileTitle.$extension"
                })

                val qualityFolder = when {
                    io.github.audiz.external.isSoundCloudTrackId(trackId) -> "SoundCloud"
                    io.github.audiz.external.isYouTubeTrackId(trackId) -> "YouTube"
                    quality == "2" -> "HQ"
                    else -> "LQ"
                }
                val storagePath = getMusicStoragePath()
                val basePath = "$storagePath/$qualityFolder"
                val sanitizedArtist = sanitizeDirName(cleanArtist.ifBlank { "Unknown Artist" })
                val targetPath = "$basePath/$sanitizedArtist/$fullFileName"

                val taggedBytes = prepareAndTagAudio(
                    trackId = trackId,
                    cleanTitle = displayTitle,
                    cleanArtist = cleanArtist,
                    extension = extension,
                    rawAudioBytes = audioData.result,
                    albumTitle = albumTitle,
                    year = year,
                    coverUri = coverUri
                )

                saveTrackFile(basePath, cleanArtist, fullFileName, taggedBytes)
                trackLoudnessStore?.recordSavedTrack(
                    filePath = targetPath,
                    artist = cleanArtist,
                    title = displayTitle,
                    loudnessDb = audioData.loudnessDb,
                    r128 = findTrackInfo?.invoke(trackId)?.r128,
                )
                localTrackResolver.invalidateCache()
                downloadVersion++

                if (getPlayingTrackId() == trackId) {
                    onUpdatePlayingFilePath(targetPath)
                }
                return TrackDownloadOutcome.Success(targetPath, alreadyExisted = false)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lastError = e
                val (reason, isPermanent) = classifyDownloadError(e)
                AppLogger.e("DownloadManager", "Ошибка при подготовке файла трека $trackId (попытка $attempt/$maxAttempts): ${e.message}", e)
                if (isPermanent || attempt >= maxAttempts) {
                    return TrackDownloadOutcome.Failed(reason, isPermanent)
                }
                delay(800L)
            }
        }

        val (reason, isPermanent) = classifyDownloadError(lastError)
        return TrackDownloadOutcome.Failed(reason, isPermanent)
    }

    internal fun classifyDownloadError(error: Throwable?): Pair<String, Boolean> {
        val msg = error?.message.orEmpty()
        return when {
            msg.contains("no-rights", ignoreCase = true) || msg.contains("403") ->
                "Нет прав / недоступен в регионе" to true
            msg.contains("404") ->
                "Трек не найден на сервере" to true
            msg.contains("401") ->
                "Требуется авторизация" to true
            msg.contains("timeout", ignoreCase = true) ||
                msg.contains("connect", ignoreCase = true) ||
                msg.contains("host", ignoreCase = true) ||
                msg.contains("socket", ignoreCase = true) ||
                msg.contains("eof", ignoreCase = true) ||
                msg.contains("reset", ignoreCase = true) ||
                msg.contains("500") || msg.contains("502") || msg.contains("503") || msg.contains("504") ->
                "Сетевая ошибка" to false
            msg.isNotBlank() ->
                msg.take(120) to false
            else ->
                "Не удалось загрузить трек" to false
        }
    }

    /**
     * ⚡ Запрос ссылок аудиопотоков батчем (порциями до 10 треков)
     */
    suspend fun getBatchTrackDownloadInfo(trackIds: List<String>): Map<String, BatchTrackDownloadInfo> {
        val quality = getSelectedQuality()
        return repository.getBatchTrackDownloadInfo(trackIds, quality = quality)
    }

    fun saveTrackToCustomFolder(
        track: FullTrackInfo,
        targetDirectory: String,
        customFileName: String? = null,
        onComplete: ((String?) -> Unit)? = null
    ) {
        scope.launch {
            try {
                val cleanArtist = track.artists.joinToString(", ") { it.name }.trim()
                val cleanTitle = track.title.trim()
                val defaultBaseTitle = if (cleanArtist.isNotEmpty()) "$cleanArtist — $cleanTitle" else cleanTitle
                val chosenBaseTitle = customFileName?.trim()?.ifBlank { null } ?: defaultBaseTitle

                onStatusMessage("⏳ Сохранение '$chosenBaseTitle' в папку...")

                var localSrcPath: String? = null
                if (track.id.startsWith("local:")) {
                    val p = track.id.removePrefix("local:")
                    if (localFileExists(p)) localSrcPath = p
                }
                if (localSrcPath == null) {
                    val downloaded = getDownloadedTrackPath(cleanArtist, cleanTitle)
                    if (downloaded != null && localFileExists(downloaded)) {
                        localSrcPath = downloaded
                    }
                }
                if (localSrcPath == null) {
                    val currentPlayPath = getPlayingFilePath()?.removePrefix("local:")
                    if (currentPlayPath != null && (getPlayingTrackId() == track.id || getPlayingTrackId() == track.realId) && localFileExists(currentPlayPath)) {
                        localSrcPath = currentPlayPath
                    }
                }

                if (localSrcPath != null) {
                    val ext = localSrcPath.substringAfterLast('.', "mp3")
                    val rawName = if (chosenBaseTitle.endsWith(".$ext", ignoreCase = true)) {
                        chosenBaseTitle
                    } else {
                        "$chosenBaseTitle.$ext"
                    }
                    val fileName = sanitizeKeepSpaces(rawName)
                    val saved = withContext(DispatcherIO) {
                        copyFileToFolder(localSrcPath, targetDirectory, fileName)
                    }
                    if (saved != null) {
                        onStatusMessage("✅ Файл сохранён: $fileName")
                        onComplete?.invoke(saved)
                    } else {
                        onStatusMessage("❌ Ошибка копирования файла")
                        onComplete?.invoke(null)
                    }
                    return@launch
                }

                val quality = getSelectedQuality()
                val audioData = repository.downloadTrackAudio(track.id, quality = quality)
                val rawExtension = audioData.type.substringBefore("-")
                val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension
                val rawName = if (chosenBaseTitle.endsWith(".$extension", ignoreCase = true)) {
                    chosenBaseTitle
                } else {
                    "$chosenBaseTitle.$extension"
                }
                val fileName = sanitizeKeepSpaces(rawName)

                val taggedBytes = prepareAndTagAudio(
                    trackId = track.id,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    extension = extension,
                    rawAudioBytes = audioData.result,
                    albumTitle = track.albums.firstOrNull()?.title,
                    year = track.albums.firstOrNull()?.year?.toString(),
                    coverUri = track.coverUri
                )

                val saved = withContext(DispatcherIO) {
                    saveTrackToFolder(targetDirectory, fileName, taggedBytes)
                }

                if (saved != null) {
                    onStatusMessage("✅ Трек скачан и сохранён: $fileName")
                    onComplete?.invoke(saved)
                } else {
                    onStatusMessage("❌ Ошибка сохранения трека на диск")
                    onComplete?.invoke(null)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onStatusMessage("❌ Ошибка: ${e.message ?: e.toString()}")
                onComplete?.invoke(null)
            }
        }
    }

    fun saveTrackToFilePath(
        track: FullTrackInfo,
        targetFilePath: String,
        onComplete: ((String?) -> Unit)? = null
    ) {
        scope.launch {
            try {
                val cleanArtist = track.artists.joinToString(", ") { it.name }.trim()
                val cleanTitle = track.title.trim()
                val baseTitle = if (cleanArtist.isNotEmpty()) "$cleanArtist — $cleanTitle" else cleanTitle

                onStatusMessage("⏳ Сохранение '$baseTitle'...")

                var localSrcPath: String? = null
                if (track.id.startsWith("local:")) {
                    val p = track.id.removePrefix("local:")
                    if (localFileExists(p)) localSrcPath = p
                }
                if (localSrcPath == null) {
                    val downloaded = getDownloadedTrackPath(cleanArtist, cleanTitle)
                    if (downloaded != null && localFileExists(downloaded)) {
                        localSrcPath = downloaded
                    }
                }
                if (localSrcPath == null) {
                    val currentPlayPath = getPlayingFilePath()?.removePrefix("local:")
                    if (currentPlayPath != null && (getPlayingTrackId() == track.id || getPlayingTrackId() == track.realId) && localFileExists(currentPlayPath)) {
                        localSrcPath = currentPlayPath
                    }
                }

                if (localSrcPath != null) {
                    val ext = localSrcPath.substringAfterLast('.', "mp3")
                    val normalizedPath = if (targetFilePath.substringAfterLast('/', "").contains('.')) {
                        targetFilePath
                    } else {
                        "$targetFilePath.$ext"
                    }
                    val saved = withContext(DispatcherIO) {
                        copyFileToDirectPath(localSrcPath, normalizedPath)
                    }
                    if (saved != null) {
                        val fileName = saved.substringAfterLast('/', saved.substringAfterLast('\\', saved))
                        onStatusMessage("✅ Файл сохранён: $fileName")
                        onComplete?.invoke(saved)
                    } else {
                        onStatusMessage("❌ Ошибка копирования файла")
                        onComplete?.invoke(null)
                    }
                    return@launch
                }

                val quality = getSelectedQuality()
                val audioData = repository.downloadTrackAudio(track.id, quality = quality)
                val rawExtension = audioData.type.substringBefore("-")
                val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension

                val normalizedPath = if (targetFilePath.substringAfterLast('/', "").contains('.')) {
                    targetFilePath
                } else {
                    "$targetFilePath.$extension"
                }

                val taggedBytes = prepareAndTagAudio(
                    trackId = track.id,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    extension = extension,
                    rawAudioBytes = audioData.result,
                    albumTitle = track.albums.firstOrNull()?.title,
                    year = track.albums.firstOrNull()?.year?.toString(),
                    coverUri = track.coverUri
                )

                val saved = withContext(DispatcherIO) {
                    saveFileToDirectPath(normalizedPath, taggedBytes)
                }

                if (saved != null) {
                    val fileName = saved.substringAfterLast('/', saved.substringAfterLast('\\', saved))
                    onStatusMessage("✅ Трек скачан и сохранён: $fileName")
                    onComplete?.invoke(saved)
                } else {
                    onStatusMessage("❌ Ошибка сохранения трека на диск")
                    onComplete?.invoke(null)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onStatusMessage("❌ Ошибка: ${e.message ?: e.toString()}")
                onComplete?.invoke(null)
            }
        }
    }

    private suspend fun prepareAndTagAudio(
        trackId: String,
        cleanTitle: String,
        cleanArtist: String,
        extension: String,
        rawAudioBytes: ByteArray,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null
    ): ByteArray {
        val info = findTrackInfo?.invoke(trackId)
        var effectiveCoverUri = resolveTrackCoverUri(coverUri ?: info?.coverUri, trackId)
        var effectiveAlbum = albumTitle ?: info?.albums?.firstOrNull()?.title
        var effectiveYear = year ?: info?.albums?.firstOrNull()?.year?.toString()

        if (effectiveCoverUri == null && getPlayingTrackId() == trackId) {
            effectiveCoverUri = getPlayingTrackCoverUrl?.invoke()
        }

        if (effectiveCoverUri == null && !isLocalTrackId(trackId) && !isExternalTrackId(trackId)) {
            try {
                val details = repository.getTracksDetails(listOf(trackId))
                val fetched = details.result.firstOrNull()
                if (fetched != null) {
                    effectiveCoverUri = fetched.coverUri
                    if (effectiveAlbum == null) effectiveAlbum = fetched.albums.firstOrNull()?.title
                    if (effectiveYear == null) effectiveYear = fetched.albums.firstOrNull()?.year?.toString()
                }
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }

        val coverBytes = effectiveCoverUri?.let { uri ->
            val url = CoverImageLoader.formatCoverUrl(uri, 600)
            if (url != null) repository.fetchImageBytes(url) else null
        }

        return AudioMetadataTagger.embedMetadata(
            audioBytes = rawAudioBytes,
            extension = extension,
            title = cleanTitle,
            artist = cleanArtist,
            album = effectiveAlbum,
            year = effectiveYear,
            coverBytes = coverBytes
        )
    }
}
