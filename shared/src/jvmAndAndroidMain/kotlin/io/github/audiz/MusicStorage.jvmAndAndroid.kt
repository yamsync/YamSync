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
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PersonalPlaylistItemData
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.util.AppLogger
import java.io.File
import java.io.RandomAccessFile

internal expect fun shouldUseNonMediaMirror(file: File): Boolean

internal expect fun mirrorNonMediaFile(file: File): File?

private fun writeAtomicToFile(target: File, text: String): Boolean {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, ".${target.name}.tmp")
    return try {
        tmp.writeText(text)
        // renameTo атомарен в пределах одного раздела; на Windows он не перезаписывает существующий файл
        tmp.renameTo(target) || (target.delete() && tmp.renameTo(target))
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

internal fun writeTextFileAtomicWithMirror(
    path: String,
    text: String,
    mirrorFor: (File) -> File?,
    preferMirror: (File) -> Boolean,
): Boolean {
    val target = File(path)
    val mirror = mirrorFor(target)
    if (mirror != null && preferMirror(target)) {
        return try {
            writeAtomicToFile(mirror, text)
        } catch (e: Exception) {
            AppLogger.e("MusicStorage", "Ошибка записи файла $path: ${e.message}", e)
            false
        }
    }
    return try {
        val ok = writeAtomicToFile(target, text)
        if (ok && mirror != null && mirror.isFile) {
            runCatching { mirror.delete() }
        }
        ok
    } catch (e: Exception) {
        if (mirror != null) {
            try {
                if (writeAtomicToFile(mirror, text)) {
                    return true
                }
            } catch (_: Exception) {
            }
        }
        AppLogger.e("MusicStorage", "Ошибка записи файла $path: ${e.message}", e)
        false
    }
}

internal fun resolveReadableNonMediaFile(
    target: File,
    mirrorFor: (File) -> File?,
    preferMirror: (File) -> Boolean,
): File? {
    val mirror = mirrorFor(target)
    val mirrorExists = mirror != null && mirror.isFile
    val targetExists = target.isFile
    return when {
        mirrorExists && targetExists -> {
            if (preferMirror(target) || mirror.lastModified() >= target.lastModified()) mirror else target
        }
        mirrorExists -> mirror
        targetExists -> target
        else -> null
    }
}

internal fun listFileNamesWithMirror(
    dirPath: String,
    mirrorFor: (File) -> File?,
): List<String> {
    val dir = File(dirPath)
    val direct = runCatching { dir.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty() }.getOrDefault(emptyList())
    val mirrorDir = mirrorFor(dir) ?: return direct
    val mirrored = runCatching { mirrorDir.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty() }.getOrDefault(emptyList())
    if (mirrored.isEmpty()) return direct
    if (direct.isEmpty()) return mirrored
    return (mirrored + direct).distinct()
}

internal fun deleteRegularFileWithMirror(
    path: String,
    mirrorFor: (File) -> File?,
): Boolean {
    val target = File(path)
    val mirror = mirrorFor(target)
    val deletedMirror = mirror != null && mirror.isFile && runCatching { mirror.delete() }.getOrDefault(false)
    val deletedTarget = target.isFile && runCatching { target.delete() }.getOrDefault(false)
    return deletedMirror || deletedTarget
}

private fun writeAtomicBytesToFile(target: File, bytes: ByteArray): Boolean {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, ".${target.name}.tmp")
    return try {
        tmp.writeBytes(bytes)
        tmp.renameTo(target) || (target.delete() && tmp.renameTo(target))
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}

internal actual fun readBinaryFile(path: String): ByteArray? {
    if (path.isBlank()) return null
    return try {
        val f = resolveReadableNonMediaFile(File(path), ::mirrorNonMediaFile, ::shouldUseNonMediaMirror)
        f?.readBytes()
    } catch (e: Exception) {
        AppLogger.w("MusicStorage", "Ошибка чтения бинарного файла $path: ${e.message}")
        null
    }
}

internal actual fun writeBinaryFileAtomic(path: String, bytes: ByteArray): Boolean {
    if (path.isBlank()) return false
    val target = File(path)
    val mirror = mirrorNonMediaFile(target)
    if (mirror != null && shouldUseNonMediaMirror(target)) {
        return try {
            writeAtomicBytesToFile(mirror, bytes)
        } catch (e: Exception) {
            AppLogger.e("MusicStorage", "Ошибка записи бинарного файла $path: ${e.message}", e)
            false
        }
    }
    return try {
        val ok = writeAtomicBytesToFile(target, bytes)
        if (ok && mirror != null && mirror.isFile) {
            runCatching { mirror.delete() }
        }
        ok
    } catch (e: Exception) {
        if (mirror != null) {
            try {
                if (writeAtomicBytesToFile(mirror, bytes)) return true
            } catch (_: Exception) {
            }
        }
        AppLogger.e("MusicStorage", "Ошибка записи бинарного файла $path: ${e.message}", e)
        false
    }
}

internal actual fun writeTextFileAtomic(path: String, text: String): Boolean =
    writeTextFileAtomicWithMirror(path, text, ::mirrorNonMediaFile, ::shouldUseNonMediaMirror)

internal actual fun fileLastModifiedMs(path: String): Long? {
    val file = resolveReadableNonMediaFile(File(path), ::mirrorNonMediaFile, ::shouldUseNonMediaMirror)
    return file?.lastModified()
}

internal actual fun listFileNames(dirPath: String): List<String> =
    listFileNamesWithMirror(dirPath, ::mirrorNonMediaFile)

internal actual fun deleteRegularFile(path: String): Boolean =
    deleteRegularFileWithMirror(path, ::mirrorNonMediaFile)

internal actual fun localPlaylistsFallbackDir(): String? = null

private fun cleanUpEmptyDir(dir: File?, basePath: String) {
    if (dir == null || !dir.isDirectory) return
    val base = File(basePath).canonicalFile
    val hq = File(base, "HQ").canonicalFile
    val lq = File(base, "LQ").canonicalFile
    val yamsync = File(base, "YamSync").canonicalFile
    val playlists = File(base, "playlists").canonicalFile
    val cache = File(base, "playlists_cache").canonicalFile
    val current = dir.canonicalFile

    if (current == base || current == hq || current == lq || current == yamsync || current == playlists || current == cache) return

    val contents = dir.listFiles()
    if (contents != null && contents.isEmpty()) {
        dir.delete()
        println("MusicStorage: Удалена пустая папка: ${dir.absolutePath}")
    }
}

actual fun saveTrackFile(basePath: String, artist: String, fileName: String, bytes: ByteArray) {
    val cleanArtist = sanitizeDirName(artist.ifBlank { "Unknown Artist" })
    val artistDir = File(basePath, cleanArtist)

    if (!artistDir.exists()) {
        artistDir.mkdirs()
    }

    val outputFile = File(artistDir, sanitizeKeepSpaces(fileName))
    outputFile.writeBytes(bytes)
    LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
    io.github.audiz.player.LocalTrackResolver.registerSavedFile(outputFile.absolutePath)
    println("MusicStorage: Сохранён файл: ${outputFile.absolutePath}")
}

actual fun openTrackFileWriter(basePath: String, artist: String, fileName: String): TrackFileWriter {
    val artistDir = File(basePath, sanitizeDirName(artist.ifBlank { "Unknown Artist" }))
    if (!artistDir.exists()) artistDir.mkdirs()
    val outputFile = File(artistDir, sanitizeKeepSpaces(fileName))
    val stream = outputFile.outputStream().buffered(128 * 1024)
    return object : TrackFileWriter {
        override fun write(buffer: ByteArray, length: Int) = stream.write(buffer, 0, length)
        override fun close() {
            stream.close()
            LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
            io.github.audiz.player.LocalTrackResolver.registerSavedFile(outputFile.absolutePath)
        }
        override fun abort() {
            runCatching { stream.close() }
            outputFile.delete()
        }
    }
}

actual fun saveTrackToFolder(targetDir: String, fileName: String, bytes: ByteArray): String? {
    return try {
        val dir = File(targetDir)
        if (!dir.exists()) dir.mkdirs()
        val destFile = File(dir, sanitizeKeepSpaces(fileName))
        destFile.writeBytes(bytes)
        LocalTrackIndexCache.invalidateFolderSnapshots(targetDir)
        io.github.audiz.player.LocalTrackResolver.registerSavedFile(destFile.absolutePath)
        println("MusicStorage: Файл сохранён напрямую в папку: ${destFile.absolutePath}")
        destFile.absolutePath
    } catch (e: Exception) {
        println("MusicStorage: ❌ Ошибка сохранения в папку: ${e.message}")
        null
    }
}

actual fun copyFileToFolder(sourceFilePath: String, targetDir: String, destFileName: String?): String? {
    return try {
        val src = File(sourceFilePath)
        if (!src.exists()) return null
        val dir = File(targetDir)
        if (!dir.exists()) dir.mkdirs()
        val finalName = sanitizeKeepSpaces(destFileName ?: src.name)
        val destFile = File(dir, finalName)
        src.copyTo(destFile, overwrite = true)
        LocalTrackIndexCache.invalidateFolderSnapshots(targetDir)
        io.github.audiz.player.LocalTrackResolver.registerSavedFile(destFile.absolutePath)
        println("MusicStorage: Файл скопирован в папку: ${destFile.absolutePath}")
        destFile.absolutePath
    } catch (e: Exception) {
        println("MusicStorage: ❌ Ошибка копирования в папку: ${e.message}")
        null
    }
}

actual fun saveFileToDirectPath(destFilePath: String, bytes: ByteArray): String? {
    return try {
        val destFile = File(destFilePath)
        destFile.parentFile?.mkdirs()
        destFile.writeBytes(bytes)
        LocalTrackIndexCache.invalidateFolderSnapshots(destFile.parent)
        io.github.audiz.player.LocalTrackResolver.registerSavedFile(destFile.absolutePath)
        println("MusicStorage: Файл сохранён по пути: ${destFile.absolutePath}")
        destFile.absolutePath
    } catch (e: Exception) {
        println("MusicStorage: ❌ Ошибка сохранения по прямому пути: ${e.message}")
        null
    }
}

actual fun copyFileToDirectPath(sourceFilePath: String, destFilePath: String): String? {
    return try {
        val src = File(sourceFilePath)
        if (!src.exists()) return null
        val destFile = File(destFilePath)
        destFile.parentFile?.mkdirs()
        src.copyTo(destFile, overwrite = true)
        LocalTrackIndexCache.invalidateFolderSnapshots(destFile.parent)
        io.github.audiz.player.LocalTrackResolver.registerSavedFile(destFile.absolutePath)
        println("MusicStorage: Файл скопирован по прямому пути: ${destFile.absolutePath}")
        destFile.absolutePath
    } catch (e: Exception) {
        println("MusicStorage: ❌ Ошибка копирования по прямому пути: ${e.message}")
        null
    }
}

actual fun resolveLocalPath(path: String): String {
    val clean = path.trim().removePrefix("local:").removePrefix("file://").removePrefix("file:")
    if (clean.isBlank()) return ""

    return try {
        val rawFile = File(clean)
        if (rawFile.exists() && rawFile.isFile) return rawFile.absolutePath

        val normalized = clean.replace('\\', '/')
        val fileName = normalized.substringAfterLast('/')
        val parentName = normalized.substringBeforeLast('/', "").substringAfterLast('/').takeIf { it.isNotBlank() }
        val baseName = fileName.substringBeforeLast('.')

        val baseMusic = loadMusicStoragePath()?.takeIf { runCatching { File(it).exists() }.getOrDefault(false) } ?: getDefaultMusicDir()
        val baseDir = File(baseMusic)
        if (!baseDir.exists()) return rawFile.absolutePath

        val candidateDirs = mutableListOf<File>()
        candidateDirs.add(baseDir)
        candidateDirs.add(File(baseDir, "YamSync"))
        candidateDirs.add(File(baseDir, "HQ"))
        candidateDirs.add(File(baseDir, "LQ"))
        candidateDirs.add(File(baseDir, "YouTube"))
        candidateDirs.add(File(baseDir, "SoundCloud"))

        if (!parentName.isNullOrBlank() && parentName != "HQ" && parentName != "LQ" && parentName != "YouTube" && parentName != "SoundCloud" && parentName != "YamSync") {
            candidateDirs.add(File(baseDir, parentName))
            candidateDirs.add(File(baseDir, "YamSync/$parentName"))
            candidateDirs.add(File(baseDir, "HQ/$parentName"))
            candidateDirs.add(File(baseDir, "LQ/$parentName"))
            candidateDirs.add(File(baseDir, "YouTube/$parentName"))
            candidateDirs.add(File(baseDir, "SoundCloud/$parentName"))
            val sanitizedParent = sanitizeDirName(parentName)
            if (sanitizedParent != parentName) {
                candidateDirs.add(File(baseDir, sanitizedParent))
                candidateDirs.add(File(baseDir, "YamSync/$sanitizedParent"))
                candidateDirs.add(File(baseDir, "HQ/$sanitizedParent"))
                candidateDirs.add(File(baseDir, "LQ/$sanitizedParent"))
                candidateDirs.add(File(baseDir, "YouTube/$sanitizedParent"))
                candidateDirs.add(File(baseDir, "SoundCloud/$sanitizedParent"))
            }
        }

        // Извлекаем возможного артиста из имени файла вида "Исполнитель — Название.mp3"
        val delimiters = listOf(" — ", " – ", " - ", "_—_", "_-_", "-")
        for (delim in delimiters) {
            if (fileName.contains(delim)) {
                val potentialArtist = fileName.split(delim, limit = 2)[0].trim()
                if (potentialArtist.isNotBlank() && potentialArtist != parentName) {
                    candidateDirs.add(File(baseDir, potentialArtist))
                    candidateDirs.add(File(baseDir, "YamSync/$potentialArtist"))
                    candidateDirs.add(File(baseDir, "HQ/$potentialArtist"))
                    candidateDirs.add(File(baseDir, "LQ/$potentialArtist"))
                    candidateDirs.add(File(baseDir, "YouTube/$potentialArtist"))
                    candidateDirs.add(File(baseDir, "SoundCloud/$potentialArtist"))
                    val sanArtist = sanitizeDirName(potentialArtist)
                    if (sanArtist != potentialArtist) {
                        candidateDirs.add(File(baseDir, sanArtist))
                        candidateDirs.add(File(baseDir, "YamSync/$sanArtist"))
                        candidateDirs.add(File(baseDir, "HQ/$sanArtist"))
                        candidateDirs.add(File(baseDir, "LQ/$sanArtist"))
                        candidateDirs.add(File(baseDir, "YouTube/$sanArtist"))
                        candidateDirs.add(File(baseDir, "SoundCloud/$sanArtist"))
                    }
                }
                break
            }
        }

        val extList = listOf(".m4a", ".mp3", ".flac", ".aac", ".opus", ".wav", ".ogg")
        val candidateFileNames = mutableListOf<String>()
        candidateFileNames.add(fileName)
        for (ext in extList) {
            candidateFileNames.add("$baseName$ext")
        }

        // Проверяем каждого кандидата в подготовленных директориях без рекурсивного сканирования
        for (dir in candidateDirs.distinct()) {
            if (!dir.exists() || !dir.isDirectory) continue
            for (name in candidateFileNames.distinct()) {
                val f = File(dir, name)
                if (f.exists() && f.isFile) return f.absolutePath
            }
        }

        rawFile.absolutePath
    } catch (_: Throwable) {
        clean
    }
}

actual fun trackFileExists(basePath: String, artist: String, fileName: String): Boolean {
    return try {
        val cleanArtist = sanitizeDirName(artist.ifBlank { "Unknown Artist" })
        val file = File(File(basePath, cleanArtist), fileName)
        if (file.exists() && file.isFile) return true
        val direct = File(basePath, fileName)
        if (direct.exists() && direct.isFile) return true
        val resolved = resolveLocalPath(file.absolutePath)
        if (resolved.isNotBlank()) File(resolved).exists() else false
    } catch (_: Throwable) {
        false
    }
}

actual fun localFileExists(filePath: String): Boolean {
    if (filePath.isBlank()) return false
    return try {
        val file = File(filePath)
        if (file.exists() && file.isFile) return true
        val resolved = resolveLocalPath(filePath)
        if (resolved.isNotBlank()) File(resolved).exists() else false
    } catch (_: Throwable) {
        false
    }
}

actual fun isDirectory(path: String): Boolean {
    if (path.isBlank()) return false
    return try {
        val f = File(path)
        f.exists() && f.isDirectory
    } catch (_: Throwable) {
        false
    }
}

actual fun readTextFile(path: String): String? {
    if (path.isBlank()) return null
    return try {
        val f = resolveReadableNonMediaFile(File(path), ::mirrorNonMediaFile, ::shouldUseNonMediaMirror)
        f?.readText()
    } catch (e: Exception) {
        println("MusicStorage: Ошибка чтения файла $path: ${e.message}")
        null
    }
}

private val SUPPORTED_AUDIO_EXTENSIONS = setOf("m4a", "flac", "mp3", "aac", "opus", "wav", "ogg")
private val SKIPPED_SCAN_DIRS = setOf(".track_index_cache", ".covers_cache")

private fun isSupportedAudioFileName(fileName: String): Boolean {
    val dot = fileName.lastIndexOf('.')
    if (dot <= 0 || dot >= fileName.length - 1) return false
    return fileName.substring(dot + 1).lowercase() in SUPPORTED_AUDIO_EXTENSIONS
}

private fun walkAudioFileStats(rootDir: File): List<AudioFileStat> {
    val out = ArrayList<AudioFileStat>()
    try {
        java.nio.file.Files.walkFileTree(
            rootDir.toPath(),
            object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(
                    dir: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = dir.fileName?.toString()
                    if (name != null && name in SKIPPED_SCAN_DIRS) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = file.fileName?.toString() ?: return java.nio.file.FileVisitResult.CONTINUE
                    if (attrs.isRegularFile && isSupportedAudioFileName(name)) {
                        val nativePath = file.toAbsolutePath().toString()
                        out.add(
                            AudioFileStat(
                                nativePath = nativePath,
                                normalizedPath = nativePath.replace('\\', '/'),
                                sizeBytes = attrs.size(),
                                lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                            )
                        )
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: java.nio.file.Path,
                    exc: java.io.IOException?,
                ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
            }
        )
        return out
    } catch (_: LinkageError) {
        // java.nio.file.Files is unavailable on Android 7 (API 24-25)
    } catch (_: Throwable) {
        return out
    }

    return try {
        rootDir.walkTopDown()
            .onEnter { it.name !in SKIPPED_SCAN_DIRS }
            .filter { it.isFile && isSupportedAudioFileName(it.name) }
            .map { file ->
                val nativePath = file.absolutePath
                AudioFileStat(
                    nativePath = nativePath,
                    normalizedPath = nativePath.replace('\\', '/'),
                    sizeBytes = file.length(),
                    lastModifiedMs = file.lastModified(),
                )
            }
            .toList()
    } catch (_: Throwable) {
        emptyList()
    }
}

private fun hasAnyAudioFile(rootDir: File): Boolean {
    var found = false
    try {
        java.nio.file.Files.walkFileTree(
            rootDir.toPath(),
            object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(
                    dir: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = dir.fileName?.toString()
                    if (name != null && name in SKIPPED_SCAN_DIRS) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = file.fileName?.toString() ?: return java.nio.file.FileVisitResult.CONTINUE
                    if (attrs.isRegularFile && isSupportedAudioFileName(name)) {
                        found = true
                        return java.nio.file.FileVisitResult.TERMINATE
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: java.nio.file.Path,
                    exc: java.io.IOException?,
                ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
            }
        )
        return found
    } catch (_: LinkageError) {
        // Fallback for Android API 24-25
    } catch (_: Throwable) {
        return found
    }

    return try {
        rootDir.walkTopDown()
            .onEnter { it.name !in SKIPPED_SCAN_DIRS }
            .any { it.isFile && isSupportedAudioFileName(it.name) }
    } catch (_: Throwable) {
        false
    }
}

private fun countAudioFilesInDir(dir: File, maxDepth: Int): Int {
    var count = 0
    try {
        java.nio.file.Files.walkFileTree(
            dir.toPath(),
            java.util.EnumSet.noneOf(java.nio.file.FileVisitOption::class.java),
            maxDepth,
            object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(
                    d: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = d.fileName?.toString()
                    if (name != null && name in SKIPPED_SCAN_DIRS) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = file.fileName?.toString() ?: return java.nio.file.FileVisitResult.CONTINUE
                    if (attrs.isRegularFile && isSupportedAudioFileName(name)) {
                        count++
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: java.nio.file.Path,
                    exc: java.io.IOException?,
                ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
            }
        )
        return count
    } catch (_: LinkageError) {
        // Fallback for Android API 24-25
    } catch (_: Throwable) {
        return count
    }

    return try {
        dir.walkTopDown()
            .maxDepth(maxDepth)
            .onEnter { it.name !in SKIPPED_SCAN_DIRS }
            .count { it.isFile && isSupportedAudioFileName(it.name) }
    } catch (_: Throwable) {
        0
    }
}

actual fun hasDownloadedTracks(basePath: String): Boolean {
    if (basePath.isBlank()) return false
    LocalTrackIndexCache.getCachedHasTracks(basePath)?.let { return it }
    val rootDir = File(basePath)
    if (!rootDir.exists() || !rootDir.isDirectory) return false
    val found = hasAnyAudioFile(rootDir)
    LocalTrackIndexCache.putCachedHasTracks(basePath, found)
    return found
}

actual fun scanDownloadedTrackPaths(basePath: String): List<String> {
    if (basePath.isBlank()) return emptyList()
    val rootDir = File(basePath)
    if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
    val paths = ArrayList<String>()
    try {
        java.nio.file.Files.walkFileTree(
            rootDir.toPath(),
            object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun preVisitDirectory(
                    dir: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = dir.fileName?.toString()
                    if (name != null && name in SKIPPED_SCAN_DIRS) {
                        return java.nio.file.FileVisitResult.SKIP_SUBTREE
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    val name = file.fileName?.toString() ?: return java.nio.file.FileVisitResult.CONTINUE
                    if (attrs.isRegularFile && isSupportedAudioFileName(name)) {
                        paths.add(file.toAbsolutePath().toString().replace('\\', '/'))
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: java.nio.file.Path,
                    exc: java.io.IOException?,
                ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
            }
        )
        return paths
    } catch (_: LinkageError) {
        // Fallback for Android API 24-25
    } catch (_: Throwable) {
        return paths
    }

    return try {
        rootDir.walkTopDown()
            .onEnter { it.name !in SKIPPED_SCAN_DIRS }
            .filter { it.isFile && isSupportedAudioFileName(it.name) }
            .map { it.absolutePath.replace('\\', '/') }
            .toList()
    } catch (_: Throwable) {
        emptyList()
    }
}

actual fun scanDownloadedTracks(basePath: String): List<FullTrackInfo> {
    if (basePath.isBlank()) return emptyList()
    val rootDir = File(basePath)
    if (!rootDir.exists() || !rootDir.isDirectory) {
        return emptyList()
    }

    LocalTrackIndexCache.getCachedFolderTracks(basePath)?.let { return it }

    val foundTracks = ArrayList<FullTrackInfo>()
    val delimiters = listOf(" — ", " – ", " - ", "_—_", "_-_", "-")
    val ignoreParents = setOf("hq", "lq", "yamsync", "music", "yandexdownloader", "download", "downloads", rootDir.name.lowercase())

    val fileLengths = HashMap<String, Long>()
    val fileModifiedTimes = HashMap<String, Long>()

    try {
        val stats = walkAudioFileStats(rootDir)
        val metadataByPath = LocalTrackIndexCache.resolveBatch(basePath, stats) { stat ->
            val parsed = io.github.audiz.util.AudioHeaderParser.extractAudioMetadata(File(stat.nativePath))
            CachedAudioMeta(
                sizeBytes = stat.sizeBytes,
                lastModifiedMs = stat.lastModifiedMs,
                title = parsed.title.orEmpty(),
                artist = parsed.artist.orEmpty(),
                album = parsed.album.orEmpty(),
                durationMs = parsed.durationMs,
            )
        }

        for (stat in stats) {
            fileLengths[stat.nativePath] = stat.sizeBytes
            fileModifiedTimes[stat.nativePath] = stat.lastModifiedMs
            val meta = metadataByPath[stat.normalizedPath]
            val normalizedPath = stat.normalizedPath
            val fileName = normalizedPath.substringAfterLast('/')
            val dotIdx = fileName.lastIndexOf('.')
            val rawName = if (dotIdx > 0) fileName.substring(0, dotIdx) else fileName
            val ext = if (dotIdx > 0 && dotIdx < fileName.length - 1) fileName.substring(dotIdx + 1) else ""

            var artist = meta?.artist?.takeIf { it.isNotBlank() } ?: ""
            var title = meta?.title?.takeIf { it.isNotBlank() } ?: rawName

            if (artist.isBlank() || title == rawName) {
                for (delim in delimiters) {
                    if (rawName.contains(delim)) {
                        val parts = rawName.split(delim, limit = 2)
                        if (artist.isBlank()) artist = parts[0].trim()
                        if (title == rawName) title = parts[1].trim()
                        break
                    }
                }
            }

            if (artist.isBlank()) {
                val parentPath = normalizedPath.substringBeforeLast('/', "")
                val parent = parentPath.substringAfterLast('/').trim()
                artist = if (parent.isNotBlank() && parent.lowercase() !in ignoreParents) {
                    parent
                } else {
                    "Unknown Artist"
                }
            }

            val isYamSync = normalizedPath.contains("/YamSync/", ignoreCase = true)
            val isHQ = normalizedPath.contains("/HQ/", ignoreCase = true) || normalizedPath.endsWith("/HQ", ignoreCase = true)
            val isLQ = normalizedPath.contains("/LQ/", ignoreCase = true) || normalizedPath.endsWith("/LQ", ignoreCase = true)
            val albumQuality = when {
                isYamSync -> "YamSync (P2P)"
                isHQ -> "Скачано (HQ)"
                isLQ -> "Скачано (LQ)"
                else -> "На диске (${ext.uppercase()})"
            }

            val durationMs = meta?.durationMs ?: 0L

            foundTracks.add(
                FullTrackInfo(
                    id = "local:${stat.nativePath}",
                    realId = stat.nativePath,
                    title = title,
                    available = true,
                    durationMs = durationMs,
                    artists = listOf(FullArtistInfo(id = 0L, name = artist)),
                    albums = listOf(FullAlbumInfo(id = 0L, title = albumQuality)),
                    coverUri = "local:${stat.nativePath}"
                )
            )
        }
    } catch (e: Exception) {
        AppLogger.e("MusicStorage", "Ошибка при сканировании $basePath: ${e.message}", e)
    }

    val deduplicated = foundTracks.groupBy { track ->
        val artistKey = track.artists.firstOrNull()?.name?.trim()?.lowercase() ?: ""
        val titleKey = track.title.trim().lowercase()
        artistKey to titleKey
    }.values.map { group ->
        if (group.size == 1) {
            group.first()
        } else {
            group.maxWithOrNull(
                compareBy<FullTrackInfo> { it.albums.firstOrNull()?.title?.contains("HQ") == true }
                    .thenBy { fileLengths[it.realId ?: ""] ?: 0L }
            ) ?: group.first()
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

private fun extractAudioDuration(file: File): Long {
    return io.github.audiz.util.AudioHeaderParser.extractAudioDuration(file)
}

actual fun exportPlaylistToM3u8(basePath: String, playlist: LocalPlaylist, tracks: List<FullTrackInfo>): String {
    if (basePath.isBlank()) return ""
    val safeName = sanitizePlaylistFileName(playlist.title.ifBlank { "Playlist" })
    val content = buildString {
        append("#EXTM3U\n")
        append("#PLAYLIST:${playlist.title}\n\n")
        for (track in tracks) {
            val durationSec = (track.durationMs / 1000L).coerceAtLeast(0L)
            val artist = track.artists.firstOrNull()?.name ?: "Unknown Artist"
            append("#EXTINF:$durationSec,$artist - ${track.title}\n")
            val path = track.realId?.ifBlank { track.id.removePrefix("local:") } ?: track.id.removePrefix("local:")
            append("$path\n")
        }
    }
    val primary = File(File(basePath, "playlists"), "$safeName.m3u8")
    return try {
        primary.parentFile?.mkdirs()
        primary.writeText(content)
        println("MusicStorage: Экспортирован плейлист M3U8: ${primary.absolutePath}")
        primary.absolutePath
    } catch (e: Exception) {
        val fallbackBase = getDefaultMusicDir()
        if (fallbackBase.isNotBlank() && fallbackBase != basePath) {
            try {
                val fallback = File(File(fallbackBase, "playlists"), "$safeName.m3u8")
                fallback.parentFile?.mkdirs()
                fallback.writeText(content)
                println("MusicStorage: Экспортирован плейлист M3U8 (fallback): ${fallback.absolutePath}")
                return fallback.absolutePath
            } catch (_: Exception) {
            }
        }
        println("MusicStorage: Ошибка экспорта M3U8: ${e.message}")
        ""
    }
}

actual fun getTracksFromLocalPaths(paths: List<String>): List<FullTrackInfo> {
    val results = mutableListOf<FullTrackInfo>()
    val delimiters = listOf(" — ", " – ", " - ", "_—_", "_-_", "-")
    var cachedNameIndex: Map<String, File>? = null

    for (p in paths) {
        val resolved = resolveLocalPath(p)
        var file = File(resolved)
        if (!file.exists() || !file.isFile) {
            val fileName = p.substringAfterLast('/').substringAfterLast('\\')
            if (fileName.isNotBlank()) {
                val fallbackResolved = resolveLocalPath(fileName)
                val fallbackFile = File(fallbackResolved)
                if (fallbackFile.exists() && fallbackFile.isFile) {
                    file = fallbackFile
                } else {
                    if (cachedNameIndex == null) {
                        val baseMusic = loadMusicStoragePath()?.takeIf { File(it).exists() } ?: getDefaultMusicDir()
                        val scannedPaths = scanDownloadedTrackPaths(baseMusic)
                        val index = HashMap<String, File>(scannedPaths.size * 2)
                        for (path in scannedPaths) {
                            val name = path.substringAfterLast('/').substringAfterLast('\\').lowercase()
                            if (!index.containsKey(name)) {
                                index[name] = File(path)
                            }
                        }
                        cachedNameIndex = index
                    }
                    val matchedFile = cachedNameIndex[fileName.lowercase()]
                    if (matchedFile != null) {
                        file = matchedFile
                    }
                }
            }
        }

        if (!file.exists() || !file.isFile) {
            println("MusicStorage: ⚠️ Трек плейлиста не найден на диске: '$p'")
            appendLogToFile("MusicStorage: ⚠️ Трек плейлиста не найден на диске: '$p'")
            continue
        }
        val nativePath = file.absolutePath
        val normalizedPath = nativePath.replace('\\', '/')
        val stat = AudioFileStat(
            nativePath = nativePath,
            normalizedPath = normalizedPath,
            sizeBytes = file.length(),
            lastModifiedMs = file.lastModified(),
        )
        val meta = LocalTrackIndexCache.resolveSingle(stat) {
            val parsed = io.github.audiz.util.AudioHeaderParser.extractAudioMetadata(file)
            CachedAudioMeta(
                sizeBytes = stat.sizeBytes,
                lastModifiedMs = stat.lastModifiedMs,
                title = parsed.title.orEmpty(),
                artist = parsed.artist.orEmpty(),
                album = parsed.album.orEmpty(),
                durationMs = parsed.durationMs,
            )
        }
        val rawName = file.nameWithoutExtension
        var artist = meta.artist.takeIf { it.isNotBlank() } ?: "Unknown Artist"
        var title = meta.title.takeIf { it.isNotBlank() } ?: rawName
        if (meta.title.isBlank() || meta.artist.isBlank()) {
            for (delim in delimiters) {
                if (rawName.contains(delim)) {
                    val parts = rawName.split(delim, limit = 2)
                    if (meta.artist.isBlank()) artist = parts[0].trim()
                    if (meta.title.isBlank()) title = parts[1].trim()
                    break
                }
            }
        }
        val durationMs = meta.durationMs
        val isHQ = normalizedPath.contains("/HQ/", ignoreCase = true) || normalizedPath.endsWith("/HQ", ignoreCase = true)
        val albumQuality = if (isHQ) "Локальный (HQ)" else meta.album.takeIf { it.isNotBlank() } ?: "Локальный"
        results.add(
            FullTrackInfo(
                id = "local:$nativePath",
                realId = nativePath,
                title = title,
                available = true,
                durationMs = durationMs,
                artists = listOf(FullArtistInfo(id = 0L, name = artist)),
                albums = listOf(FullAlbumInfo(id = 0L, title = albumQuality, year = null)),
                coverUri = "local:$nativePath"
            )
        )
    }
    return results
}


/** Удалить аудиофайл трека с диска (и пустую папку артиста, если файлов больше нет) */
actual fun deleteTrackFile(basePath: String, artist: String, trackTitle: String, localFilePath: String?): Boolean {
    try {
        val rawLocal = localFilePath?.trim()
            ?.removePrefix("local:")
            ?.removePrefix("file://")
            ?.removePrefix("file:")
            ?.removeSurrounding("\"")
            ?.removeSurrounding("'")

        val cleanLocal = if (rawLocal != null && rawLocal.startsWith("~/")) {
            System.getProperty("user.home") + rawLocal.substring(1)
        } else if (rawLocal == "~") {
            System.getProperty("user.home")
        } else {
            rawLocal
        }

        if (!cleanLocal.isNullOrBlank()) {
            val resolved = resolveLocalPath(cleanLocal)
            val file = File(resolved)
            if (file.exists() && file.isFile) {
                val parent = file.parentFile
                val deleted = deleteFileSafely(file)
                if (deleted) {
                    println("MusicStorage: Удален локальный файл: ${file.absolutePath}")
                    if (basePath.isNotBlank()) {
                        cleanUpEmptyDir(parent, basePath)
                    }
                    return true
                }
            }

            if (basePath.isNotBlank()) {
                val relFile = File(basePath, cleanLocal)
                if (relFile.exists() && relFile.isFile) {
                    val parent = relFile.parentFile
                    val deleted = deleteFileSafely(relFile)
                    if (deleted) {
                        println("MusicStorage: Удален относительный файл: ${relFile.absolutePath}")
                        cleanUpEmptyDir(parent, basePath)
                        return true
                    }
                }
            }
        }

        if (basePath.isBlank()) return false

        val cleanArtist = artist.trim()
        val cleanTitle = trackTitle.trim()
        val sanitizedArtist = sanitizeDirName(cleanArtist.ifBlank { "Unknown Artist" })
        val knownExtensions = listOf("flac", "m4a", "aac", "mp3", "opus", "wav", "ogg")
        val candidateFolders = listOf(
            File(basePath, "HQ"),
            File(basePath, "LQ"),
            File(basePath, "YouTube"),
            File(basePath, "SoundCloud"),
            File(basePath, "YamSync"),
            File(basePath),
        )

        var wasDeleted = false
        for (folder in candidateFolders) {
            if (!folder.exists()) continue
            val artistDirs = listOfNotNull(
                File(folder, sanitizedArtist),
                if (cleanArtist.isNotBlank()) File(folder, sanitizeKeepSpaces(cleanArtist)) else null,
                if (cleanArtist.isNotBlank()) File(folder, cleanArtist) else null
            ).distinct()

            for (artistDir in artistDirs) {
                if (artistDir.exists() && artistDir.isDirectory) {
                    for (ext in knownExtensions) {
                        val candidateNames = mutableListOf<String>()
                        if (cleanArtist.isNotEmpty()) {
                            candidateNames.add(sanitizeDirName("$cleanArtist — $cleanTitle.$ext"))
                            candidateNames.add(sanitizeDirName("$cleanArtist - $cleanTitle.$ext"))
                            candidateNames.add(sanitizeKeepSpaces("$cleanArtist — $cleanTitle.$ext"))
                            candidateNames.add(sanitizeKeepSpaces("$cleanArtist - $cleanTitle.$ext"))
                            candidateNames.add("$cleanArtist — $cleanTitle.$ext")
                            candidateNames.add("$cleanArtist - $cleanTitle.$ext")
                        }
                        candidateNames.add(sanitizeDirName("$cleanTitle.$ext"))
                        candidateNames.add(sanitizeKeepSpaces("$cleanTitle.$ext"))
                        candidateNames.add("$cleanTitle.$ext")

                        for (name in candidateNames.distinct()) {
                            val fInArtist = File(artistDir, name)
                            if (fInArtist.exists() && fInArtist.isFile) {
                                val deleted = deleteFileSafely(fInArtist)
                                if (deleted) {
                                    println("MusicStorage: Удален файл: ${fInArtist.absolutePath}")
                                    wasDeleted = true
                                    cleanUpEmptyDir(artistDir, basePath)
                                }
                            }
                        }
                    }

                    // Дополнительный поиск в папке артиста по частичному имени, если точное совпадение не сработало
                    if (!wasDeleted && cleanTitle.isNotBlank()) {
                        val files = artistDir.listFiles()
                        if (files != null) {
                            for (f in files) {
                                if (!f.isFile) continue
                                val ext = f.extension.lowercase()
                                if (ext !in knownExtensions) continue
                                val nameWithoutExt = f.nameWithoutExtension
                                val matches = nameWithoutExt.equals(cleanTitle, ignoreCase = true) ||
                                    (cleanArtist.isNotBlank() && (
                                        nameWithoutExt.equals("$cleanArtist — $cleanTitle", ignoreCase = true) ||
                                        nameWithoutExt.equals("$cleanArtist - $cleanTitle", ignoreCase = true)
                                    ))
                                if (matches) {
                                    val deleted = deleteFileSafely(f)
                                    if (deleted) {
                                        println("MusicStorage: Удален файл по сопоставлению: ${f.absolutePath}")
                                        wasDeleted = true
                                        cleanUpEmptyDir(artistDir, basePath)
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }

            for (ext in knownExtensions) {
                val candidateNames = mutableListOf<String>()
                if (cleanArtist.isNotEmpty()) {
                    candidateNames.add(sanitizeDirName("$cleanArtist — $cleanTitle.$ext"))
                    candidateNames.add(sanitizeDirName("$cleanArtist - $cleanTitle.$ext"))
                    candidateNames.add(sanitizeKeepSpaces("$cleanArtist — $cleanTitle.$ext"))
                    candidateNames.add(sanitizeKeepSpaces("$cleanArtist - $cleanTitle.$ext"))
                    candidateNames.add("$cleanArtist — $cleanTitle.$ext")
                    candidateNames.add("$cleanArtist - $cleanTitle.$ext")
                }
                candidateNames.add(sanitizeDirName("$cleanTitle.$ext"))
                candidateNames.add(sanitizeKeepSpaces("$cleanTitle.$ext"))
                candidateNames.add("$cleanTitle.$ext")

                for (name in candidateNames.distinct()) {
                    val fDirect = File(folder, name)
                    if (fDirect.exists() && fDirect.isFile) {
                        val deleted = deleteFileSafely(fDirect)
                        if (deleted) {
                            println("MusicStorage: Удален файл: ${fDirect.absolutePath}")
                            wasDeleted = true
                        }
                    }
                }
            }
        }
        return wasDeleted
    } catch (e: Exception) {
        println("MusicStorage: Ошибка при удалении трека '$artist - $trackTitle': ${e.message}")
        return false
    }
}

private fun deleteFileSafely(file: File): Boolean {
    val deleted = try {
        java.nio.file.Files.deleteIfExists(file.toPath())
    } catch (_: LinkageError) {
        // java.nio.file.Files недоступен на Android 7 (API 24–25)
        file.delete()
    } catch (_: Exception) {
        file.delete()
    }
    if (deleted) {
        LocalTrackIndexCache.invalidateFolderSnapshots(file.parent)
        io.github.audiz.player.LocalTrackResolver.invalidateAllCaches()
    }
    return deleted
}

actual fun clearAllDownloadedMusic(basePath: String): Int {
    if (basePath.isBlank()) return 0
    var count = 0
    val audioExtensions = setOf("flac", "m4a", "aac", "mp3", "opus", "wav", "ogg")
    try {
        val folders = listOf(File(basePath, "YamSync"), File(basePath, "HQ"), File(basePath, "LQ"), File(basePath, "YouTube"), File(basePath, "SoundCloud"), File(basePath))
        for (folder in folders) {
            if (!folder.exists() || !folder.isDirectory) continue
            // Удаляем аудиофайлы рекурсивно (но не заходя в playlists_cache и playlists!)
            folder.walkBottomUp().forEach { file ->
                if (file.isFile && audioExtensions.contains(file.extension.lowercase())) {
                    if (file.delete()) {
                        count++
                    }
                } else if (file.isDirectory && file != folder && file.name != "playlists_cache" && file.name != "playlists") {
                    if (file.listFiles()?.isEmpty() == true) {
                        file.delete()
                    }
                }
            }
        }
        if (count > 0) {
            LocalTrackIndexCache.invalidateFolderSnapshots(basePath)
            io.github.audiz.player.LocalTrackResolver.invalidateAllCaches()
        }
        println("MusicStorage: Удалены все скачанные треки ($count шт.)")
    } catch (e: Exception) {
        println("MusicStorage: Ошибка при удалении скачанной музыки: ${e.message}")
    }
    return count
}

actual fun getLogFilePath(): String {
    val dir = getDefaultMusicDir()
    val file = if (dir.isNotBlank()) File(dir, "yamusic.log") else File("yamusic.log")
    return file.absolutePath
}

private val logFileLock = Any()

private fun rotateLogFilesIfNeeded(
    file: File,
    maxBytes: Long = LOG_MAX_FILE_BYTES,
    maxBackups: Int = LOG_MAX_BACKUPS,
) {
    if (!file.exists() || file.length() < maxBytes) return
    val parent = file.parentFile ?: return
    val oldest = File(parent, "${file.name}.$maxBackups")
    if (oldest.exists()) oldest.delete()
    for (index in maxBackups - 1 downTo 1) {
        val src = File(parent, "${file.name}.$index")
        if (src.exists()) {
            src.renameTo(File(parent, "${file.name}.${index + 1}"))
        }
    }
    val firstBackup = File(parent, "${file.name}.1")
    if (!file.renameTo(firstBackup)) {
        file.writeText("")
    }
}

private fun appendLineToFile(file: File, line: String, maxBytes: Long, maxBackups: Int) {
    file.parentFile?.mkdirs()
    rotateLogFilesIfNeeded(file, maxBytes = maxBytes, maxBackups = maxBackups)
    file.appendText("$line\n")
}

internal actual fun appendTextFileWithRotation(
    path: String,
    line: String,
    maxBytes: Long,
    maxBackups: Int,
): Boolean {
    val target = File(path)
    val mirror = mirrorNonMediaFile(target)
    return kotlin.synchronized(logFileLock) {
        if (mirror != null && shouldUseNonMediaMirror(target)) {
            return@synchronized runCatching {
                appendLineToFile(mirror, line, maxBytes, maxBackups)
                true
            }.getOrDefault(false)
        }
        try {
            appendLineToFile(target, line, maxBytes, maxBackups)
            true
        } catch (_: Throwable) {
            if (mirror != null) {
                runCatching {
                    appendLineToFile(mirror, line, maxBytes, maxBackups)
                    true
                }.getOrDefault(false)
            } else {
                false
            }
        }
    }
}

actual fun appendLogToFile(line: String) {
    try {
        kotlin.synchronized(logFileLock) {
            appendLineToFile(File(getLogFilePath()), line, LOG_MAX_FILE_BYTES, LOG_MAX_BACKUPS)
        }
    } catch (_: Throwable) {}
}

actual fun listFolderContents(folderPath: String, rootPath: String?): FolderListing {
    val dir = File(folderPath)
    if (!dir.exists() || !dir.isDirectory) {
        return FolderListing(folderPath, null, rootPath, emptyList(), emptyList())
    }

    val supportedExtensions = setOf("mp3", "flac", "m4a", "aac", "opus", "wav", "ogg")
    val subfolders = mutableListOf<FolderItem>()
    val audioFilePaths = mutableListOf<String>()

    val files = dir.listFiles() ?: emptyArray()
    for (f in files) {
        if (f.name.startsWith(".")) continue
        if (f.isDirectory) {
            val audioCount = countAudioFilesInDir(f, maxDepth = 10)

            subfolders.add(
                FolderItem(
                    name = f.name,
                    path = f.absolutePath,
                    isDirectory = true,
                    trackCount = audioCount
                )
            )
        } else if (f.isFile && f.extension.lowercase() in supportedExtensions) {
            audioFilePaths.add(f.absolutePath)
        }
    }

    subfolders.sortBy { it.name.lowercase() }
    val tracks = getTracksFromLocalPaths(audioFilePaths).sortedBy { it.title.lowercase() }

    val parent = if (rootPath != null && dir.absolutePath.equals(rootPath, ignoreCase = true)) {
        null
    } else {
        dir.parentFile?.absolutePath
    }

    return FolderListing(
        currentPath = dir.absolutePath,
        parentPath = parent,
        rootPath = rootPath ?: dir.absolutePath,
        subfolders = subfolders,
        tracks = tracks
    )
}

/**
 * Загрузить байты обложки локального аудиофайла (встроенный тег APIC/PICTURE/covr или файл обложки в папке)
 */
actual fun loadLocalCoverBytes(pathOrUri: String): ByteArray? {
    val cleanPath = pathOrUri
        .removePrefix("local:")
        .removePrefix("file://")
        .removePrefix("file:")
    val file = File(cleanPath)
    if (!file.exists()) return null

    val ext = file.extension.lowercase()
    val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif")
    if (ext in imageExtensions) {
        return try {
            file.readBytes()
        } catch (_: Exception) {
            null
        }
    }

    return io.github.audiz.util.AudioHeaderParser.extractCoverArtBytes(file)
}

/**
 * Получить локальный URL/URI к обложке трека (для MPRIS/системных уведомлений)
 */
actual fun getLocalCoverArtUrl(pathOrUri: String): String? {
    val cleanPath = pathOrUri
        .removePrefix("local:")
        .removePrefix("file://")
        .removePrefix("file:")
    val file = File(cleanPath)
    if (!file.exists()) return null

    val ext = file.extension.lowercase()
    val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif")
    if (ext in imageExtensions) {
        return "file://${file.absolutePath}"
    }

    val folderCover = io.github.audiz.util.AudioHeaderParser.findFolderCoverFile(file)
    if (folderCover != null && folderCover.exists() && folderCover.length() > 0L) {
        return "file://${folderCover.absolutePath}"
    }

    val bytes = io.github.audiz.util.AudioHeaderParser.extractCoverArtBytes(file) ?: return null
    return try {
        val baseDir = getDefaultMusicDir().ifBlank { System.getProperty("java.io.tmpdir") ?: "." }
        val cacheDir = File(baseDir, ".covers_cache").canonicalFile
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val hash = (file.absolutePath + file.length() + file.lastModified()).hashCode().toUInt().toString(16)
        val cachedFile = File(cacheDir, "cover_$hash.jpg").canonicalFile
        val basePath = cacheDir.canonicalPath.trimEnd(File.separatorChar) + File.separatorChar
        if (!cachedFile.canonicalPath.startsWith(basePath)) {
            return null
        }
        if (!cachedFile.exists() || cachedFile.length() == 0L) {
            cachedFile.writeBytes(bytes)
        }
        "file://${cachedFile.absolutePath}"
    } catch (_: Exception) {
        null
    }
}

private fun isSameOrChildPath(candidate: File, parent: File): Boolean {
    val candPath = runCatching { candidate.canonicalPath }.getOrElse { candidate.absolutePath }
        .trimEnd(File.separatorChar)
    val parentPath = runCatching { parent.canonicalPath }.getOrElse { parent.absolutePath }
        .trimEnd(File.separatorChar)
    return candPath == parentPath || candPath.startsWith("$parentPath${File.separatorChar}")
}

internal actual fun walkMusicStorageFiles(
    basePath: String,
    onFile: (relativePath: String, sizeBytes: Long) -> Unit,
) {
    if (basePath.isBlank()) return
    val rootDir = File(basePath)
    if (rootDir.exists() && rootDir.isDirectory) {
        try {
            rootDir.walkTopDown()
                .maxDepth(16)
                .onFail { _, _ -> }
                .forEach { file ->
                    if (file.isFile) {
                        val rel = file.relativeToOrNull(rootDir)?.invariantSeparatorsPath ?: file.name
                        onFile(rel, file.length())
                    }
                }
        } catch (_: Throwable) {
        }
    }

    // На Android 11+ без полного доступа к памяти не-медиа файлы пишутся в приватное зеркало
    val mirrorRoot = mirrorNonMediaFile(rootDir)
    if (mirrorRoot != null && mirrorRoot.exists() && mirrorRoot.isDirectory) {
        try {
            mirrorRoot.walkTopDown()
                .maxDepth(16)
                .onFail { _, _ -> }
                .forEach { file ->
                    if (file.isFile) {
                        val rel = file.relativeToOrNull(mirrorRoot)?.invariantSeparatorsPath ?: file.name
                        onFile("_service_mirror/$rel", file.length())
                    }
                }
        } catch (_: Throwable) {
        }
    }

    // Логи и кэш обложек всегда лежат в папке по умолчанию, даже если пользователь сменил папку загрузок
    try {
        val logFile = File(getLogFilePath())
        val logParent = logFile.parentFile
        if (logParent != null && !isSameOrChildPath(logParent, rootDir)) {
            val candidates = buildList {
                add(logFile)
                for (index in 1..LOG_MAX_BACKUPS) {
                    add(File(logParent, "${logFile.name}.$index"))
                }
            }
            for (candidate in candidates) {
                if (candidate.isFile) {
                    onFile("_logs/${candidate.name}", candidate.length())
                }
            }
        }
    } catch (_: Throwable) {
    }

    try {
        val defaultDir = getDefaultMusicDir().takeIf { it.isNotBlank() }?.let(::File)
        if (defaultDir != null && !isSameOrChildPath(defaultDir, rootDir)) {
            val coversDir = File(defaultDir, ".covers_cache")
            if (coversDir.isDirectory) {
                coversDir.walkTopDown()
                    .maxDepth(4)
                    .onFail { _, _ -> }
                    .forEach { file ->
                        if (file.isFile) {
                            onFile(".covers_cache/${file.name}", file.length())
                        }
                    }
            }
        }
    } catch (_: Throwable) {
    }
}

internal actual fun getAvailableDiskSpaceBytes(path: String): Long? {
    if (path.isBlank()) return null
    return try {
        var dir: File? = File(path)
        while (dir != null && !dir.exists()) {
            dir = dir.parentFile
        }
        dir?.usableSpace?.takeIf { it > 0L }
    } catch (_: Throwable) {
        null
    }
}


