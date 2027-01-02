@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.audiz

import io.github.audiz.local.AudioFileStat
import io.github.audiz.local.CachedAudioMeta
import io.github.audiz.local.LocalTrackIndexCache
import io.github.audiz.models.EditorialShowcaseData
import io.github.audiz.models.FolderItem
import io.github.audiz.models.WavePersonalCatalog
import io.github.audiz.models.FolderListing
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.util.readIosAudioDurationMs
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.AVFoundation.*
import platform.Foundation.*
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.posix.memcpy

private const val STORAGE_PATH_KEY = "music_storage_path"

actual fun getDefaultMusicDir(): String {
    val paths = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
    val docs = paths.firstOrNull() as? String ?: ""
    return if (docs.isNotEmpty()) "$docs/Music" else docs
}

actual fun saveMusicStoragePath(path: String) {
    NSUserDefaults.standardUserDefaults.setObject(path, forKey = STORAGE_PATH_KEY)
}

actual fun loadMusicStoragePath(): String? {
    val saved = NSUserDefaults.standardUserDefaults.stringForKey(STORAGE_PATH_KEY)
    if (saved.isNullOrBlank()) return null
    val fileManager = NSFileManager.defaultManager
    if (fileManager.fileExistsAtPath(saved)) return saved

    val currentDocs = (NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).firstOrNull() as? String) ?: ""
    if (currentDocs.isNotBlank() && saved.contains("/Documents/")) {
        val rel = saved.substringAfter("/Documents/")
        val remapped = "$currentDocs/$rel"
        if (fileManager.fileExistsAtPath(remapped)) {
            saveMusicStoragePath(remapped)
            return remapped
        }
    }
    return getDefaultMusicDir()
}

/**
 * 🔄 Разрешить локальный путь на iOS с поддержкой миграции UUID контейнера песочницы.
 * В iOS при каждом обновлении/переустановке приложения меняется <UUID> в
 * /var/mobile/Containers/Data/Application/<UUID>/Documents/...
 * Данная функция динамически сопоставляет сохраненный устаревший путь с актуальной папкой Documents.
 */
@OptIn(BetaInteropApi::class)
fun resolveIosLocalPath(path: String): String {
    val clean = path.trim().removePrefix("local:").removePrefix("file://")
    if (clean.isBlank()) return clean
    val fileManager = NSFileManager.defaultManager
    if (fileManager.fileExistsAtPath(clean)) return clean

    val currentDocs = (NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).firstOrNull() as? String) ?: ""
    val currentMusic = getDefaultMusicDir()

    val docMarker = "/Documents/"
    if (clean.contains(docMarker) && currentDocs.isNotBlank()) {
        val relPath = clean.substringAfter(docMarker)
        val remapped = "$currentDocs/$relPath"
        if (fileManager.fileExistsAtPath(remapped)) {
            return remapped
        }
    }

    val musicMarker = "/Music/"
    if (clean.contains(musicMarker) && currentMusic.isNotBlank()) {
        val relPath = clean.substringAfter(musicMarker)
        val remapped = "$currentMusic/$relPath"
        if (fileManager.fileExistsAtPath(remapped)) {
            return remapped
        }
    }

    return clean
}

actual fun resolveLocalPath(path: String): String = resolveIosLocalPath(path)

internal actual fun writeTextFileAtomic(path: String, text: String): Boolean {
    val dir = path.substringBeforeLast('/', "")
    val fileManager = NSFileManager.defaultManager
    if (dir.isNotEmpty() && !fileManager.fileExistsAtPath(dir)) {
        fileManager.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
    }
    return NSString.create(string = text).writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
}

internal actual fun readBinaryFile(path: String): ByteArray? {
    if (path.isBlank()) return null
    val data = NSData.dataWithContentsOfFile(path) ?: return null
    val len = data.length
    if (len == 0UL) return ByteArray(0)
    if (len > Int.MAX_VALUE.toULong()) return null
    val out = ByteArray(len.toInt())
    out.usePinned { pinned ->
        memcpy(pinned.addressOf(0), data.bytes, len)
    }
    return out
}

internal actual fun writeBinaryFileAtomic(path: String, bytes: ByteArray): Boolean {
    if (path.isBlank()) return false
    val dir = path.substringBeforeLast('/', "")
    val fileManager = NSFileManager.defaultManager
    if (dir.isNotEmpty() && !fileManager.fileExistsAtPath(dir)) {
        fileManager.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
    }
    val nsData = if (bytes.isEmpty()) {
        NSData()
    } else {
        bytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
        }
    }
    return nsData.writeToFile(path, atomically = true)
}

internal actual fun fileLastModifiedMs(path: String): Long? {
    val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null) ?: return null
    if (attrs[NSFileType] != NSFileTypeRegular) return null
    val modDate = attrs[NSFileModificationDate] as? NSDate ?: return null
    return (modDate.timeIntervalSince1970 * 1000.0).toLong()
}

internal actual fun listFileNames(dirPath: String): List<String> {
    val fileManager = NSFileManager.defaultManager
    val items = fileManager.contentsOfDirectoryAtPath(dirPath, error = null) ?: return emptyList()
    return items.filterIsInstance<String>().filter { name ->
        fileManager.attributesOfItemAtPath("$dirPath/$name", error = null)?.get(NSFileType) == NSFileTypeRegular
    }
}

internal actual fun deleteRegularFile(path: String): Boolean =
    fileLastModifiedMs(path) != null && NSFileManager.defaultManager.removeItemAtPath(path, error = null)

/** Контейнер приложения на iOS может смениться, поэтому плейлисты ищутся и в папке по умолчанию. */
internal actual fun localPlaylistsFallbackDir(): String? = getDefaultMusicDir()

@OptIn(ExperimentalForeignApi::class)
actual fun openTrackFileWriter(basePath: String, artist: String, fileName: String): TrackFileWriter {
    val artistDir = "$basePath/${sanitizeDirName(artist.ifBlank { "Unknown Artist" })}"
    val fileManager = NSFileManager.defaultManager
    if (!fileManager.fileExistsAtPath(artistDir)) {
        fileManager.createDirectoryAtPath(artistDir, withIntermediateDirectories = true, attributes = null, error = null)
    }
    val filePath = "$artistDir/${sanitizeKeepSpaces(fileName)}"
    val file = platform.posix.fopen(filePath, "wb") ?: error("Не удалось открыть файл для записи: $filePath")
    return object : TrackFileWriter {
        override fun write(buffer: ByteArray, length: Int) {
            if (length <= 0) return
            val written = buffer.usePinned { pinned ->
                platform.posix.fwrite(pinned.addressOf(0), 1u, length.toULong(), file)
            }
            if (written != length.toULong()) error("Ошибка записи файла: $filePath")
        }
        override fun close() {
            platform.posix.fclose(file)
            LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
            io.github.audiz.player.LocalTrackResolver.registerSavedFile(filePath)
            // Исключаем из резервной копии iCloud, как и при обычном сохранении трека
            try {
                NSURL.fileURLWithPath(filePath).setResourceValue(NSNumber(bool = true), forKey = NSURLIsExcludedFromBackupKey, error = null)
            } catch (_: Throwable) {}
        }
        override fun abort() {
            platform.posix.fclose(file)
            platform.posix.remove(filePath)
        }
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
actual fun saveTrackFile(basePath: String, artist: String, fileName: String, bytes: ByteArray) {
    val cleanArtist = sanitizeDirName(artist.ifBlank { "Unknown Artist" })
    val artistDir = "$basePath/$cleanArtist"
    val fileManager = NSFileManager.defaultManager

    if (!fileManager.fileExistsAtPath(artistDir)) {
        fileManager.createDirectoryAtPath(artistDir, withIntermediateDirectories = true, attributes = null, error = null)
    }

    val cleanFileName = sanitizeKeepSpaces(fileName)
    val filePath = "$artistDir/$cleanFileName"
    bytes.usePinned { pinned ->
        val data = NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
        data.writeToFile(filePath, atomically = true)
    }
    LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
    io.github.audiz.player.LocalTrackResolver.registerSavedFile(filePath)

    // Исключаем из резервной копии iCloud, чтобы не заполнять облачный лимит пользователя
    try {
        val url = NSURL.fileURLWithPath(filePath)
        url.setResourceValue(NSNumber(bool = true), forKey = NSURLIsExcludedFromBackupKey, error = null)
    } catch (_: Throwable) {}

    println("iOS Storage: Сохранён файл: $filePath (${bytes.size} байт)")
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
actual fun saveTrackToFolder(targetDir: String, fileName: String, bytes: ByteArray): String? {
    return try {
        val fileManager = NSFileManager.defaultManager
        if (!fileManager.fileExistsAtPath(targetDir)) {
            fileManager.createDirectoryAtPath(targetDir, withIntermediateDirectories = true, attributes = null, error = null)
        }
        val safeName = sanitizeKeepSpaces(fileName)
        val filePath = "$targetDir/$safeName"
        bytes.usePinned { pinned ->
            val data = NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
            data.writeToFile(filePath, atomically = true)
        }
        LocalTrackIndexCache.invalidateFolderSnapshots(targetDir)
        io.github.audiz.player.LocalTrackResolver.registerSavedFile(filePath)
        filePath
    } catch (_: Throwable) {
        null
    }
}

@OptIn(ExperimentalForeignApi::class)
actual fun copyFileToFolder(sourceFilePath: String, targetDir: String, destFileName: String?): String? {
    return try {
        val fileManager = NSFileManager.defaultManager
        if (!fileManager.fileExistsAtPath(targetDir)) {
            fileManager.createDirectoryAtPath(targetDir, withIntermediateDirectories = true, attributes = null, error = null)
        }
        val safeName = sanitizeKeepSpaces(destFileName ?: sourceFilePath.substringAfterLast('/'))
        val destPath = "$targetDir/$safeName"
        if (fileManager.fileExistsAtPath(destPath)) {
            fileManager.removeItemAtPath(destPath, error = null)
        }
        fileManager.copyItemAtPath(sourceFilePath, toPath = destPath, error = null)
        LocalTrackIndexCache.invalidateFolderSnapshots(targetDir)
        io.github.audiz.player.LocalTrackResolver.registerSavedFile(destPath)
        destPath
    } catch (_: Throwable) {
        null
    }
}

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
actual fun saveFileToDirectPath(destFilePath: String, bytes: ByteArray): String? {
    return try {
        val fileManager = NSFileManager.defaultManager
        val parentDir = destFilePath.substringBeforeLast('/')
        if (!fileManager.fileExistsAtPath(parentDir)) {
            fileManager.createDirectoryAtPath(parentDir, withIntermediateDirectories = true, attributes = null, error = null)
        }
        bytes.usePinned { pinned ->
            val data = NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
            data.writeToFile(destFilePath, atomically = true)
        }
        destFilePath
    } catch (_: Throwable) {
        null
    }
}

@OptIn(ExperimentalForeignApi::class)
actual fun copyFileToDirectPath(sourceFilePath: String, destFilePath: String): String? {
    return try {
        val fileManager = NSFileManager.defaultManager
        val parentDir = destFilePath.substringBeforeLast('/')
        if (!fileManager.fileExistsAtPath(parentDir)) {
            fileManager.createDirectoryAtPath(parentDir, withIntermediateDirectories = true, attributes = null, error = null)
        }
        if (fileManager.fileExistsAtPath(destFilePath)) {
            fileManager.removeItemAtPath(destFilePath, error = null)
        }
        fileManager.copyItemAtPath(sourceFilePath, toPath = destFilePath, error = null)
        destFilePath
    } catch (_: Throwable) {
        null
    }
}

actual fun trackFileExists(basePath: String, artist: String, fileName: String): Boolean {
    val cleanArtist = sanitizeDirName(artist.ifBlank { "Unknown Artist" })
    val filePath = "$basePath/$cleanArtist/$fileName"
    val fileManager = NSFileManager.defaultManager
    if (fileManager.fileExistsAtPath(filePath)) return true
    val directPath = "$basePath/$fileName"
    if (fileManager.fileExistsAtPath(directPath)) return true
    val resolved = resolveIosLocalPath(filePath)
    return if (resolved != filePath && resolved.isNotBlank()) {
        fileManager.fileExistsAtPath(resolved)
    } else {
        false
    }
}

actual fun localFileExists(filePath: String): Boolean {
    val clean = filePath.trim().removePrefix("local:").removePrefix("file://")
    if (clean.isBlank()) return false
    val fileManager = NSFileManager.defaultManager
    if (fileManager.fileExistsAtPath(clean)) return true
    val resolved = resolveIosLocalPath(clean)
    return if (resolved != clean && resolved.isNotBlank()) {
        fileManager.fileExistsAtPath(resolved)
    } else {
        false
    }
}

actual fun isDirectory(path: String): Boolean {
    if (path.isBlank()) return false
    val attrs = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)
    return attrs?.get(NSFileType) == NSFileTypeDirectory
}

actual fun readTextFile(path: String): String? {
    if (path.isBlank()) return null
    return try {
        NSString.stringWithContentsOfFile(path, encoding = NSUTF8StringEncoding, error = null)
    } catch (_: Throwable) {
        null
    }
}

private val IOS_SUPPORTED_AUDIO_EXTENSIONS = setOf("m4a", "flac", "mp3", "aac", "opus", "wav", "ogg")

actual fun hasDownloadedTracks(basePath: String): Boolean {
    if (basePath.isBlank()) return false
    LocalTrackIndexCache.getCachedHasTracks(basePath)?.let { return it }
    val fileManager = NSFileManager.defaultManager
    if (!fileManager.fileExistsAtPath(basePath)) return false
    var found = false
    try {
        val enumerator = fileManager.enumeratorAtPath(basePath)
        while (enumerator != null) {
            val relPath = enumerator.nextObject() as? String ?: break
            if (relPath.startsWith(".track_index_cache/") || relPath.startsWith(".covers_cache/")) continue
            val ext = relPath.substringAfterLast('.', "").lowercase()
            if (ext in IOS_SUPPORTED_AUDIO_EXTENSIONS) {
                found = true
                break
            }
        }
    } catch (_: Throwable) {}
    LocalTrackIndexCache.putCachedHasTracks(basePath, found)
    return found
}

actual fun scanDownloadedTrackPaths(basePath: String): List<String> {
    if (basePath.isBlank()) return emptyList()
    val fileManager = NSFileManager.defaultManager
    if (!fileManager.fileExistsAtPath(basePath)) {
        return emptyList()
    }
    val result = mutableListOf<String>()
    try {
        val subpaths = fileManager.subpathsOfDirectoryAtPath(basePath, error = null) as? List<String> ?: emptyList()
        for (relPath in subpaths) {
            if (relPath.startsWith(".track_index_cache/") || relPath.startsWith(".covers_cache/")) continue
            val ext = relPath.substringAfterLast('.', "").lowercase()
            if (ext in IOS_SUPPORTED_AUDIO_EXTENSIONS) {
                result.add("$basePath/$relPath")
            }
        }
    } catch (_: Throwable) {}
    return result
}

actual fun scanDownloadedTracks(basePath: String): List<FullTrackInfo> {
    if (basePath.isBlank()) return emptyList()
    val fileManager = NSFileManager.defaultManager
    if (!fileManager.fileExistsAtPath(basePath)) {
        return emptyList()
    }

    LocalTrackIndexCache.getCachedFolderTracks(basePath)?.let { return it }

    val foundTracks = ArrayList<FullTrackInfo>()
    val fileModifiedTimes = HashMap<String, Long>()
    val delimiters = listOf(" — ", " – ", " - ", "_—_", "_-_", "-")

    try {
        val subpaths = fileManager.subpathsOfDirectoryAtPath(basePath, error = null) as? List<String> ?: emptyList()
        val stats = ArrayList<AudioFileStat>()
        val relPathByFull = HashMap<String, String>()
        for (relPath in subpaths) {
            if (relPath.startsWith(".track_index_cache/") || relPath.startsWith(".covers_cache/")) continue
            val ext = relPath.substringAfterLast('.', "").lowercase()
            if (ext !in IOS_SUPPORTED_AUDIO_EXTENSIONS) continue

            val fullPath = "$basePath/$relPath"
            val attrs = fileManager.attributesOfItemAtPath(fullPath, error = null)
            val modDate = attrs?.get(NSFileModificationDate) as? NSDate
            val modMs = ((modDate?.timeIntervalSince1970 ?: 0.0) * 1000.0).toLong()
            val sizeBytes = (attrs?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
            fileModifiedTimes[fullPath] = modMs
            relPathByFull[fullPath] = relPath
            stats.add(
                AudioFileStat(
                    nativePath = fullPath,
                    normalizedPath = fullPath,
                    sizeBytes = sizeBytes,
                    lastModifiedMs = modMs,
                )
            )
        }

        val metadataByPath = LocalTrackIndexCache.resolveBatch(basePath, stats) { stat ->
            CachedAudioMeta(
                sizeBytes = stat.sizeBytes,
                lastModifiedMs = stat.lastModifiedMs,
                title = "",
                artist = "",
                album = "",
                durationMs = readIosAudioDurationMs(stat.nativePath),
            )
        }

        for (stat in stats) {
            val fullPath = stat.nativePath
            val relPath = relPathByFull[fullPath] ?: continue
            val ext = relPath.substringAfterLast('.', "").lowercase()
            val fileName = relPath.substringAfterLast('/')
            val rawName = fileName.substringBeforeLast('.')

            var artist = ""
            var title = rawName
            for (delim in delimiters) {
                if (rawName.contains(delim)) {
                    val parts = rawName.split(delim, limit = 2)
                    artist = parts[0].trim()
                    title = parts[1].trim()
                    break
                }
            }

            if (artist.isBlank()) {
                val parts = relPath.split('/')
                if (parts.size >= 2) {
                    val parent = parts[parts.size - 2].trim()
                    val ignoreParents = setOf("hq", "lq", "music", "yandexdownloader", "download", "downloads")
                    if (parent.lowercase() !in ignoreParents) {
                        artist = parent
                    } else {
                        artist = "Unknown Artist"
                    }
                } else {
                    artist = "Unknown Artist"
                }
            }

            val isYamSync = fullPath.contains("/YamSync/", ignoreCase = true)
            val isHQ = fullPath.contains("/HQ/", ignoreCase = true) || fullPath.endsWith("/HQ", ignoreCase = true)
            val isLQ = fullPath.contains("/LQ/", ignoreCase = true) || fullPath.endsWith("/LQ", ignoreCase = true)
            val albumQuality = when {
                isYamSync -> "YamSync (P2P)"
                isHQ -> "Скачано (HQ)"
                isLQ -> "Скачано (LQ)"
                else -> "На диске (${ext.uppercase()})"
            }

            val durationMs = metadataByPath[stat.normalizedPath]?.durationMs ?: 0L

            foundTracks.add(
                FullTrackInfo(
                    id = "local:$fullPath",
                    realId = fullPath,
                    title = title,
                    available = true,
                    durationMs = durationMs,
                    artists = listOf(FullArtistInfo(id = 0L, name = artist)),
                    albums = listOf(FullAlbumInfo(id = 0L, title = albumQuality)),
                    coverUri = "local:$fullPath"
                )
            )
        }
    } catch (e: Throwable) {
        println("iOS Storage: Ошибка при сканировании $basePath: ${e.message}")
    }

    val deduplicated = foundTracks.groupBy { track ->
        val artistKey = track.artists.firstOrNull()?.name?.trim()?.lowercase() ?: ""
        val titleKey = track.title.trim().lowercase()
        artistKey to titleKey
    }.values.map { group ->
        if (group.size == 1) {
            group.first()
        } else {
            group.maxByOrNull { it.albums.firstOrNull()?.title?.contains("HQ") == true } ?: group.first()
        }
    }

    val result = deduplicated.sortedWith(
        compareByDescending<FullTrackInfo> { fileModifiedTimes[it.realId ?: ""] ?: 0L }
            .thenBy { it.artists.firstOrNull()?.name?.trim()?.lowercase() ?: "" }
            .thenBy { it.title.trim().lowercase() }
    )
    LocalTrackIndexCache.putCachedFolderTracks(basePath, result)
    return result
}

@OptIn(BetaInteropApi::class)
actual fun exportPlaylistToM3u8(basePath: String, playlist: LocalPlaylist, tracks: List<FullTrackInfo>): String {
    if (basePath.isBlank()) return ""
    try {
        val dir = "$basePath/playlists"
        val fileManager = NSFileManager.defaultManager
        if (!fileManager.fileExistsAtPath(dir)) {
            fileManager.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null)
        }
        val safeName = sanitizeDirName(playlist.title.ifBlank { "Playlist" })
        val filePath = "$dir/$safeName.m3u8"
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#PLAYLIST:${playlist.title}\n\n")
        for (track in tracks) {
            val durationSec = (track.durationMs / 1000L).coerceAtLeast(0L)
            val artist = track.artists.firstOrNull()?.name ?: "Unknown Artist"
            sb.append("#EXTINF:$durationSec,$artist - ${track.title}\n")
            val path = track.realId?.ifBlank { track.id.removePrefix("local:") } ?: track.id.removePrefix("local:")
            sb.append("$path\n")
        }
        val nsStr = sb.toString() as NSString
        nsStr.writeToFile(filePath, atomically = true, encoding = NSUTF8StringEncoding, error = null)
        return filePath
    } catch (e: Throwable) {
        println("iOS Storage: Ошибка экспорта M3U8: ${e.message}")
        return ""
    }
}

actual fun getTracksFromLocalPaths(paths: List<String>): List<FullTrackInfo> {
    val fileManager = NSFileManager.defaultManager
    val foundTracks = mutableListOf<FullTrackInfo>()
    val delimiters = listOf(" — ", " – ", " - ", "_—_", "_-_", "-")
    var cachedNameIndex: Map<String, String>? = null

    for (rawPath in paths) {
        var fullPath = resolveIosLocalPath(rawPath)
        if (!fileManager.fileExistsAtPath(fullPath)) {
            val fileName = rawPath.substringAfterLast('/').substringAfterLast('\\')
            if (fileName.isNotBlank()) {
                val fallbackResolved = resolveIosLocalPath(fileName)
                if (fileManager.fileExistsAtPath(fallbackResolved)) {
                    fullPath = fallbackResolved
                } else {
                    if (cachedNameIndex == null) {
                        val baseMusic = loadMusicStoragePath() ?: getDefaultMusicDir()
                        val scannedPaths = scanDownloadedTrackPaths(baseMusic)
                        val index = HashMap<String, String>(scannedPaths.size * 2)
                        for (path in scannedPaths) {
                            val name = path.substringAfterLast('/').substringAfterLast('\\').lowercase()
                            if (!index.containsKey(name)) {
                                index[name] = path
                            }
                        }
                        cachedNameIndex = index
                    }
                    val matchedPath = cachedNameIndex[fileName.lowercase()]
                    if (matchedPath != null) {
                        fullPath = matchedPath
                    }
                }
            }
        }

        if (!fileManager.fileExistsAtPath(fullPath)) {
            println("MusicStorage: ⚠️ Трек плейлиста не найден на диске: '$rawPath'")
            appendLogToFile("MusicStorage: ⚠️ Трек плейлиста не найден на диске: '$rawPath'")
            continue
        }
        val fileName = fullPath.substringAfterLast('/')
        val rawName = fileName.substringBeforeLast('.')
        var artist = "Unknown Artist"
        var title = rawName
        for (delim in delimiters) {
            if (rawName.contains(delim)) {
                val parts = rawName.split(delim, limit = 2)
                artist = parts[0].trim()
                title = parts[1].trim()
                break
            }
        }
        val isHQ = fullPath.contains("/HQ/", ignoreCase = true) || fullPath.endsWith("/HQ", ignoreCase = true)
        val albumQuality = if (isHQ) "Локальный (HQ)" else "Локальный"
        val attrs = fileManager.attributesOfItemAtPath(fullPath, error = null)
        val modMs = (((attrs?.get(NSFileModificationDate) as? NSDate)?.timeIntervalSince1970 ?: 0.0) * 1000.0).toLong()
        val sizeBytes = (attrs?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
        val stat = AudioFileStat(
            nativePath = fullPath,
            normalizedPath = fullPath,
            sizeBytes = sizeBytes,
            lastModifiedMs = modMs,
        )
        val durationMs = LocalTrackIndexCache.resolveSingle(stat) {
            CachedAudioMeta(
                sizeBytes = stat.sizeBytes,
                lastModifiedMs = stat.lastModifiedMs,
                title = "",
                artist = "",
                album = "",
                durationMs = readIosAudioDurationMs(fullPath),
            )
        }.durationMs
        foundTracks.add(
            FullTrackInfo(
                id = "local:$fullPath",
                realId = fullPath,
                title = title,
                available = true,
                durationMs = durationMs,
                artists = listOf(FullArtistInfo(id = 0L, name = artist)),
                albums = listOf(FullAlbumInfo(id = 0L, title = albumQuality, year = null)),
                coverUri = "local:$fullPath"
            )
        )
    }
    return foundTracks
}

actual fun deleteTrackFile(basePath: String, artist: String, trackTitle: String, localFilePath: String?): Boolean {
    val fileManager = NSFileManager.defaultManager
    try {
        val cleanLocal = localFilePath?.trim()
            ?.removePrefix("local:")
            ?.removePrefix("file://")
            ?.removePrefix("file:")
            ?.removeSurrounding("\"")
            ?.removeSurrounding("'")
        if (!cleanLocal.isNullOrBlank()) {
            val resolved = resolveIosLocalPath(cleanLocal)
            if (fileManager.fileExistsAtPath(resolved)) {
                val removed = fileManager.removeItemAtPath(resolved, error = null)
                if (removed) {
                    LocalTrackIndexCache.invalidateFolderSnapshots()
                    io.github.audiz.player.LocalTrackResolver.invalidateAllCaches()
                }
                return removed
            }
            if (basePath.isNotBlank()) {
                val relPath = "$basePath/$cleanLocal"
                val resolvedRel = resolveIosLocalPath(relPath)
                if (fileManager.fileExistsAtPath(resolvedRel)) {
                    val removed = fileManager.removeItemAtPath(resolvedRel, error = null)
                    if (removed) {
                        LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
                        io.github.audiz.player.LocalTrackResolver.invalidateAllCaches()
                    }
                    return removed
                }
            }
        }

        if (basePath.isBlank()) return false

        val artistDirNames = listOfNotNull(
            sanitizeDirName(artist.ifBlank { "Unknown Artist" }),
            if (artist.isNotBlank()) sanitizeKeepSpaces(artist) else null
        ).distinct()

        for (sub in listOf("YamSync", "HQ", "LQ", "YouTube", "SoundCloud", "")) {
            for (cleanArtist in artistDirNames) {
                val artistDir = if (sub.isNotEmpty()) "$basePath/$sub/$cleanArtist" else "$basePath/$cleanArtist"
                if (!fileManager.fileExistsAtPath(artistDir)) continue

                val items = fileManager.contentsOfDirectoryAtPath(artistDir, error = null) as? List<String> ?: continue
                for (item in items) {
                    if (item.contains(trackTitle, ignoreCase = true)) {
                        val target = "$artistDir/$item"
                        val deleted = fileManager.removeItemAtPath(target, error = null)
                        val remaining = fileManager.contentsOfDirectoryAtPath(artistDir, error = null) as? List<String>
                        if (remaining.isNullOrEmpty()) {
                            fileManager.removeItemAtPath(artistDir, error = null)
                        }
                        if (deleted) {
                            LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
                            io.github.audiz.player.LocalTrackResolver.invalidateAllCaches()
                            return true
                        }
                    }
                }
            }
        }
    } catch (e: Throwable) {
        println("iOS Storage: Ошибка при удалении файла: ${e.message}")
    }
    return false
}

actual fun clearAllDownloadedMusic(basePath: String): Int {
    if (basePath.isBlank()) return 0
    val fileManager = NSFileManager.defaultManager
    var count = 0
    val supportedExts = setOf("m4a", "flac", "mp3", "aac", "opus", "wav", "ogg")
    for (sub in listOf("YamSync", "HQ", "LQ", "YouTube", "SoundCloud")) {
        val dir = "$basePath/$sub"
        if (!fileManager.fileExistsAtPath(dir)) continue
        val subpaths = fileManager.subpathsOfDirectoryAtPath(dir, error = null) as? List<String> ?: continue
        for (p in subpaths) {
            val ext = p.substringAfterLast('.', "").lowercase()
            if (ext in supportedExts) {
                count++
            }
        }
        fileManager.removeItemAtPath(dir, error = null)
    }
    if (count > 0) {
        LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
        io.github.audiz.player.LocalTrackResolver.invalidateAllCaches()
    }
    return count
}

actual fun getLogFilePath(): String {
    val paths = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true)
    val docs = paths.firstOrNull() as? String ?: ""
    return "$docs/yamusic.log"
}

private val iosLogFileLock = NSLock()
private val iosLogWriteQueue = dispatch_queue_create("io.github.audiz.logfile", null)
private val iosLogFilePath: String by lazy { getLogFilePath() }

private fun rotateIosLogFilesIfNeeded(
    fileManager: NSFileManager,
    path: String,
    maxBytes: Long = LOG_MAX_FILE_BYTES,
    maxBackups: Int = LOG_MAX_BACKUPS,
) {
    val sizeNumber = fileManager.attributesOfItemAtPath(path, error = null)?.get(NSFileSize) as? NSNumber ?: return
    if (sizeNumber.longLongValue < maxBytes) return
    val oldest = "$path.$maxBackups"
    if (fileManager.fileExistsAtPath(oldest)) {
        fileManager.removeItemAtPath(oldest, error = null)
    }
    for (index in maxBackups - 1 downTo 1) {
        val src = "$path.$index"
        if (fileManager.fileExistsAtPath(src)) {
            fileManager.moveItemAtPath(src, toPath = "$path.${index + 1}", error = null)
        }
    }
    if (!fileManager.moveItemAtPath(path, toPath = "$path.1", error = null)) {
        fileManager.removeItemAtPath(path, error = null)
    }
}

@OptIn(BetaInteropApi::class)
internal actual fun appendTextFileWithRotation(
    path: String,
    line: String,
    maxBytes: Long,
    maxBackups: Int,
): Boolean {
    return try {
        iosLogFileLock.lock()
        try {
            val fileManager = NSFileManager.defaultManager
            val parentDir = path.substringBeforeLast('/', "")
            if (parentDir.isNotEmpty() && !fileManager.fileExistsAtPath(parentDir)) {
                fileManager.createDirectoryAtPath(parentDir, withIntermediateDirectories = true, attributes = null, error = null)
            }
            if (fileManager.fileExistsAtPath(path)) {
                rotateIosLogFilesIfNeeded(fileManager, path, maxBytes = maxBytes, maxBackups = maxBackups)
            }
            if (!fileManager.fileExistsAtPath(path)) {
                fileManager.createFileAtPath(path, contents = null, attributes = null)
            }
            val fileHandle = NSFileHandle.fileHandleForWritingAtPath(path) ?: return false
            try {
                fileHandle.seekToEndOfFile()
                val nsStr = "$line\n" as NSString
                val data = nsStr.dataUsingEncoding(NSUTF8StringEncoding)
                if (data != null) {
                    fileHandle.writeData(data)
                }
            } finally {
                fileHandle.closeFile()
            }
            true
        } finally {
            iosLogFileLock.unlock()
        }
    } catch (_: Throwable) {
        false
    }
}

actual fun appendLogToFile(line: String) {
    dispatch_async(iosLogWriteQueue) {
        appendTextFileWithRotation(iosLogFilePath, line, LOG_MAX_FILE_BYTES, LOG_MAX_BACKUPS)
    }
}

actual fun listFolderContents(folderPath: String, rootPath: String?): FolderListing {
    val fileManager = NSFileManager.defaultManager
    val exists = fileManager.fileExistsAtPath(folderPath)
    if (!exists) {
        return FolderListing(folderPath, null, rootPath, emptyList(), emptyList())
    }

    val supportedExtensions = setOf("mp3", "flac", "m4a", "aac", "opus", "wav", "ogg")
    val subfolders = mutableListOf<FolderItem>()
    val audioFilePaths = mutableListOf<String>()

    val items = fileManager.contentsOfDirectoryAtPath(folderPath, null) as? List<*> ?: emptyList<Any>()
    for (item in items) {
        val itemName = item as? String ?: continue
        if (itemName.startsWith(".")) continue
        val fullPath = "$folderPath/$itemName"

        val isDirectoryItem = isDirectory(fullPath)
        if (isDirectoryItem) {
            val audioCount = try {
                scanDownloadedTrackPaths(fullPath).size
            } catch (_: Exception) { 0 }

            subfolders.add(
                FolderItem(
                    name = itemName,
                    path = fullPath,
                    isDirectory = true,
                    trackCount = audioCount
                )
            )
        } else {
            val ext = itemName.substringAfterLast('.', "").lowercase()
            if (ext in supportedExtensions) {
                audioFilePaths.add(fullPath)
            }
        }
    }

    subfolders.sortBy { it.name.lowercase() }
    val tracks = getTracksFromLocalPaths(audioFilePaths).sortedBy { it.title.lowercase() }

    val parent = if (rootPath != null && folderPath.equals(rootPath, ignoreCase = true)) {
        null
    } else {
        folderPath.substringBeforeLast('/', "").ifBlank { null }
    }

    return FolderListing(
        currentPath = folderPath,
        parentPath = parent,
        rootPath = rootPath ?: folderPath,
        subfolders = subfolders,
        tracks = tracks
    )
}

internal fun NSData.toByteArray(): ByteArray {
    val len = this.length.toInt()
    if (len <= 0) return ByteArray(0)
    val bytes = ByteArray(len)
    bytes.usePinned { pinned ->
        memcpy(pinned.addressOf(0), this.bytes, this.length)
    }
    return bytes
}

actual fun loadLocalCoverBytes(pathOrUri: String): ByteArray? {
    val cleanPath = pathOrUri
        .removePrefix("local:")
        .removePrefix("file://")
        .removePrefix("file:")
    val fileManager = NSFileManager.defaultManager
    if (!fileManager.fileExistsAtPath(cleanPath)) return null

    val ext = cleanPath.substringAfterLast('.', "").lowercase()
    if (ext in listOf("jpg", "jpeg", "png", "webp", "gif")) {
        val data = NSData.dataWithContentsOfFile(cleanPath) ?: return null
        return data.toByteArray()
    }

    try {
        val asset = AVURLAsset(uRL = NSURL.fileURLWithPath(cleanPath), options = null)
        val metadata = asset.commonMetadata
        for (item in metadata) {
            val metaItem = item as? AVMetadataItem ?: continue
            if (metaItem.commonKey == AVMetadataCommonKeyArtwork) {
                val data = metaItem.dataValue ?: (metaItem.value as? NSData)
                if (data != null) {
                    return data.toByteArray()
                }
            }
        }
    } catch (_: Throwable) {}

    val parentDir = cleanPath.substringBeforeLast('/', "")
    if (parentDir.isNotBlank()) {
        val candidates = listOf("cover.jpg", "cover.png", "folder.jpg", "folder.png", "front.jpg", "album.jpg")
        for (cand in candidates) {
            val candPath = "$parentDir/$cand"
            if (fileManager.fileExistsAtPath(candPath)) {
                val data = NSData.dataWithContentsOfFile(candPath)
                if (data != null) return data.toByteArray()
            }
        }
    }

    return null
}

actual fun getLocalCoverArtUrl(pathOrUri: String): String? {
    val cleanPath = pathOrUri
        .removePrefix("local:")
        .removePrefix("file://")
        .removePrefix("file:")
    val fileManager = NSFileManager.defaultManager
    if (!fileManager.fileExistsAtPath(cleanPath)) return null

    val ext = cleanPath.substringAfterLast('.', "").lowercase()
    if (ext in listOf("jpg", "jpeg", "png", "webp", "gif")) {
        return "file://$cleanPath"
    }

    val parentDir = cleanPath.substringBeforeLast('/', "")
    if (parentDir.isNotBlank()) {
        val candidates = listOf("cover.jpg", "cover.png", "folder.jpg", "folder.png", "front.jpg", "album.jpg")
        for (cand in candidates) {
            val candPath = "$parentDir/$cand"
            if (fileManager.fileExistsAtPath(candPath)) {
                return "file://$candPath"
            }
        }
    }
    return "file://$cleanPath"
}

internal actual fun walkMusicStorageFiles(
    basePath: String,
    onFile: (relativePath: String, sizeBytes: Long) -> Unit,
) {
    if (basePath.isBlank()) return
    val fileManager = NSFileManager.defaultManager
    val normalizedBase = basePath.trimEnd('/')
    if (fileManager.fileExistsAtPath(normalizedBase)) {
        try {
            val subpaths = fileManager.subpathsOfDirectoryAtPath(normalizedBase, error = null) as? List<*>
                ?: emptyList<Any>()
            for (item in subpaths) {
                val relPath = item as? String ?: continue
                val fullPath = "$normalizedBase/$relPath"
                val attrs = fileManager.attributesOfItemAtPath(fullPath, error = null) ?: continue
                if (attrs[NSFileType] != NSFileTypeRegular) continue
                val size = (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: continue
                onFile(relPath, size)
            }
        } catch (_: Throwable) {
        }
    }

    // На iOS логи пишутся в Documents/yamusic.log вне подпапки Documents/Music
    try {
        val logPath = getLogFilePath()
        if (logPath.isNotBlank() && !logPath.startsWith("$normalizedBase/")) {
            val candidates = buildList {
                add(logPath)
                for (index in 1..LOG_MAX_BACKUPS) {
                    add("$logPath.$index")
                }
            }
            for (candidate in candidates) {
                val attrs = fileManager.attributesOfItemAtPath(candidate, error = null) ?: continue
                if (attrs[NSFileType] != NSFileTypeRegular) continue
                val size = (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: continue
                onFile("_logs/${candidate.substringAfterLast('/')}", size)
            }
        }
    } catch (_: Throwable) {
    }
}

internal actual fun getAvailableDiskSpaceBytes(path: String): Long? {
    val fileManager = NSFileManager.defaultManager
    var candidate = path.trimEnd('/')
    while (candidate.isNotEmpty() && !fileManager.fileExistsAtPath(candidate)) {
        val parent = candidate.substringBeforeLast('/', "")
        if (parent == candidate) break
        candidate = parent
    }
    val target = candidate.ifBlank {
        (NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).firstOrNull() as? String)
            ?: return null
    }
    return try {
        val attrs = fileManager.attributesOfFileSystemForPath(target, error = null)
        (attrs?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue?.takeIf { it > 0L }
    } catch (_: Throwable) {
        null
    }
}




