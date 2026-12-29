package io.github.audiz.sync

import io.github.audiz.currentTimeMillis
import io.github.audiz.getDeviceName
import io.github.audiz.getFileSize
import io.github.audiz.getLocalIpAddress
import io.github.audiz.getPlatform
import io.github.audiz.getTracksFromLocalPaths
import io.github.audiz.loadLocalPlaylists
import io.github.audiz.localFileExists
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.YamSyncDevice
import io.github.audiz.models.YamSyncManifest
import io.github.audiz.models.YamSyncPlaylist
import io.github.audiz.models.YamSyncTrack
import io.github.audiz.player.TrackLoudnessStore
import io.github.audiz.resolveLocalPath
import io.github.audiz.sanitizeDirName
import io.github.audiz.sanitizeKeepSpaces
import io.github.audiz.scanDownloadedTracks

internal class YamSyncManifestBuilder(
    private val getMusicStoragePath: () -> String,
    private val getTrackLoudnessStore: () -> TrackLoudnessStore?,
    private val getLocalAccountFingerprint: () -> String?,
) {
    data class BuiltManifest(
        val manifest: YamSyncManifest,
        val pathsByMatchKey: Map<String, String>,
    )

    fun buildLocalManifest(serverPort: Int): BuiltManifest {
        val basePath = getMusicStoragePath()
        val localPls = loadLocalPlaylists(basePath)
        val downloadedTracks = scanDownloadedTracks(basePath)
        val loudnessStore = getTrackLoudnessStore()

        val localDevice = YamSyncDevice(
            id = "device_${currentTimeMillis()}",
            name = getDeviceName(),
            platform = getPlatform().name,
            ip = getLocalIpAddress(),
            port = serverPort,
            accountFingerprint = getLocalAccountFingerprint(),
        )

        val availableFiles = mutableListOf<YamSyncTrack>()
        val seenAvailablePaths = mutableSetOf<String>()
        val seenAvailableFileNames = mutableSetOf<String>()
        val availableByFileNameLower = HashMap<String, YamSyncTrack>()
        val newPathsByMatchKey = HashMap<String, String>()

        fun registerPath(key: String?, targetPath: String) {
            if (key.isNullOrBlank()) return
            newPathsByMatchKey[key.trim().lowercase()] = targetPath
        }

        fun registerTrackPath(track: YamSyncTrack, targetPath: String) {
            val fn = track.fileName
            registerPath(fn, targetPath)
            registerPath(sanitizeKeepSpaces(fn), targetPath)
            registerPath(track.checksum, targetPath)
            registerPath(track.matchKey, targetPath)
        }

        fun addTrackIfNew(cleanPath: String, track: FullTrackInfo) {
            val fn = cleanPath.substringAfterLast('/').substringAfterLast('\\')
            if (fn.isBlank()) return
            val fnLower = fn.lowercase()
            val pathLower = cleanPath.lowercase()
            if (pathLower in seenAvailablePaths || fnLower in seenAvailableFileNames) return

            val artistName = track.artists.firstOrNull()?.name?.trim()?.ifBlank { "Unknown Artist" } ?: "Unknown Artist"
            val titleName = track.title.trim().ifBlank { fn.substringBeforeLast('.') }
            val syncTrack = YamSyncTrack(
                fileName = fn,
                artist = artistName,
                title = titleName,
                album = track.albums.firstOrNull()?.title ?: "",
                durationMs = track.durationMs,
                fileSize = getFileSize(cleanPath),
                checksum = "${artistName.lowercase()}_${titleName.lowercase()}",
                sourceFolder = detectSourceFolder(cleanPath),
                loudnessDb = loudnessStore?.findLoudnessDb(cleanPath, artistName, titleName),
            )
            availableFiles.add(syncTrack)
            seenAvailablePaths.add(pathLower)
            seenAvailableFileNames.add(fnLower)
            availableByFileNameLower[fnLower] = syncTrack
            availableByFileNameLower[sanitizeKeepSpaces(fn).lowercase()] = syncTrack
            registerTrackPath(syncTrack, cleanPath)
        }

        for (track in downloadedTracks) {
            val cleanPath = track.realId?.ifBlank { track.id.removePrefix("local:") } ?: track.id.removePrefix("local:")
            addTrackIfNew(cleanPath, track)
        }

        val allPlaylistPaths = localPls.flatMap { it.trackPaths }.distinct()
        val playlistTracksInfo = getTracksFromLocalPaths(allPlaylistPaths)
        for (track in playlistTracksInfo) {
            val cleanPath = track.realId?.ifBlank { track.id.removePrefix("local:") } ?: track.id.removePrefix("local:")
            addTrackIfNew(cleanPath, track)
        }

        // Подхватываем файлы плейлистов, существующие на диске, но отсутствующие в результате getTracksFromLocalPaths.
        for (pl in localPls) {
            for (path in pl.trackPaths) {
                val clean = path.removePrefix("local:").removePrefix("file://").removePrefix("file:")
                val fn = clean.substringAfterLast('/').substringAfterLast('\\')
                if (fn.isBlank()) continue
                val fnLower = fn.lowercase()
                val cleanFnLower = sanitizeKeepSpaces(fn).lowercase()
                if (fnLower in seenAvailableFileNames || cleanFnLower in availableByFileNameLower) continue

                val existing = when {
                    localFileExists(clean) -> clean
                    localFileExists(path) -> path
                    else -> resolveLocalPath(clean).takeIf { localFileExists(it) }
                }
                if (existing != null) {
                    val (artist, title) = parseArtistAndTitleFromFileName(fn)
                    val syncTrack = YamSyncTrack(
                        fileName = fn,
                        artist = artist,
                        title = title,
                        durationMs = 0L,
                        fileSize = getFileSize(existing),
                        checksum = "${artist.lowercase()}_${title.lowercase()}",
                        sourceFolder = detectSourceFolder(existing),
                        loudnessDb = loudnessStore?.findLoudnessDb(existing, artist, title),
                    )
                    availableFiles.add(syncTrack)
                    seenAvailablePaths.add(existing.lowercase())
                    seenAvailableFileNames.add(fnLower)
                    availableByFileNameLower[fnLower] = syncTrack
                    availableByFileNameLower[cleanFnLower] = syncTrack
                    registerTrackPath(syncTrack, existing)
                }
            }
        }

        val availableIndex by lazy(LazyThreadSafetyMode.NONE) {
            YamSyncDiffEngine.TrackLookupIndex(availableFiles)
        }

        val syncPlaylists = localPls.map { pl ->
            val plTracks = pl.trackPaths.mapNotNull { path ->
                val fileName = path.substringAfterLast('/').substringAfterLast('\\')
                val cleanFileName = sanitizeKeepSpaces(fileName)
                availableByFileNameLower[fileName.lowercase()]
                    ?: availableByFileNameLower[cleanFileName.lowercase()]
                    ?: availableIndex.findFirstMatch(YamSyncTrack(fileName = fileName, artist = "", title = ""))
                    ?: run {
                        val (artist, title) = parseArtistAndTitleFromFileName(fileName)
                        YamSyncTrack(
                            fileName = fileName,
                            artist = artist,
                            title = title,
                            durationMs = 0L,
                            fileSize = 0L,
                            checksum = "${artist.lowercase()}_${title.lowercase()}",
                        )
                    }
            }.distinctBy { it.matchKey }

            YamSyncPlaylist(
                id = pl.id,
                title = pl.title,
                description = pl.description,
                createdAt = pl.createdAt,
                updatedAt = pl.updatedAt,
                tracks = plTracks,
            )
        }

        val manifest = YamSyncManifest(
            device = localDevice,
            playlists = syncPlaylists,
            availableFiles = availableFiles,
            generatedAt = currentTimeMillis(),
        )
        return BuiltManifest(manifest = manifest, pathsByMatchKey = newPathsByMatchKey)
    }

    fun resolveFilePath(
        fileName: String,
        checksum: String,
        cachedManifest: YamSyncManifest?,
        pathsByMatchKey: Map<String, String>,
    ): String? {
        val rawName = fileName.trim()
        if (rawName.isBlank() || rawName.contains("..") || rawName.startsWith("/") || rawName.startsWith("\\") || (rawName.length >= 2 && rawName[1] == ':')) {
            return null
        }
        val safeName = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
        if (safeName.isBlank()) return null

        val cleanFn = sanitizeKeepSpaces(safeName).trim()
        val base = getMusicStoragePath().trim()

        fun verify(candidate: String?): String? {
            if (candidate.isNullOrBlank()) return null
            val clean = candidate.trim().removePrefix("local:").removePrefix("file://").removePrefix("file:")
            val res = resolveLocalPath(clean)
            if (res.isNotBlank() && localFileExists(res)) return res
            if (localFileExists(clean)) return clean
            return null
        }

        val direct = pathsByMatchKey[cleanFn.lowercase()]
            ?: pathsByMatchKey[safeName.lowercase()]
            ?: if (checksum.isNotBlank()) pathsByMatchKey[checksum.trim().lowercase()] else null
        verify(direct)?.let { return it }

        if (base.isNotBlank()) {
            verify("$base/$cleanFn")?.let { return it }
            verify("$base/$safeName")?.let { return it }
        }

        val cachedTrack = cachedManifest?.availableFiles?.firstOrNull {
            it.fileName.equals(safeName, ignoreCase = true) ||
                it.fileName.equals(cleanFn, ignoreCase = true) ||
                (checksum.isNotBlank() && it.checksum.equals(checksum, ignoreCase = true)) ||
                (checksum.isNotBlank() && it.matchKey.equals(checksum, ignoreCase = true)) ||
                YamSyncDiffEngine.areTracksMatching(
                    it,
                    YamSyncTrack(fileName = safeName, artist = "", title = "", checksum = checksum),
                )
        }
        if (cachedTrack != null) {
            val directCached = pathsByMatchKey[cachedTrack.matchKey] ?: pathsByMatchKey[cachedTrack.fileName.lowercase()]
            verify(directCached)?.let { return it }

            if (base.isNotBlank()) {
                val cleanArt = sanitizeDirName(cachedTrack.artist.ifBlank { "Unknown Artist" })
                val fn = sanitizeKeepSpaces(cachedTrack.fileName)
                val candidates = listOf(
                    "$base/YamSync/$cleanArt/$fn",
                    "$base/$cleanArt/$fn",
                    "$base/HQ/$cleanArt/$fn",
                    "$base/LQ/$cleanArt/$fn",
                    "$base/YamSync/$fn",
                    "$base/$fn",
                    "$base/HQ/$fn",
                    "$base/LQ/$fn",
                )
                for (cand in candidates) {
                    verify(cand)?.let { return it }
                }
            }
        }

        if (base.isNotBlank()) {
            val downloaded = scanDownloadedTracks(base)
            val byName = downloaded.firstOrNull {
                val p = it.realId ?: it.id.removePrefix("local:")
                val fn = p.substringAfterLast('/').substringAfterLast('\\')
                fn.equals(safeName, ignoreCase = true) || fn.equals(cleanFn, ignoreCase = true) ||
                    YamSyncDiffEngine.areTracksMatching(
                        YamSyncTrack(fileName = fn, artist = it.artists.firstOrNull()?.name ?: "", title = it.title),
                        YamSyncTrack(fileName = safeName, artist = "", title = "", checksum = checksum),
                    )
            }
            if (byName != null) {
                val p = byName.realId ?: byName.id.removePrefix("local:")
                verify(p)?.let { return it }
            }

            if (checksum.isNotBlank()) {
                val cleanCheck = checksum.trim().lowercase()
                val byChecksum = downloaded.firstOrNull {
                    val artist = it.artists.firstOrNull()?.name?.trim()?.lowercase() ?: ""
                    val title = it.title.trim().lowercase()
                    "${artist}_${title}" == cleanCheck
                }
                if (byChecksum != null) {
                    val p = byChecksum.realId ?: byChecksum.id.removePrefix("local:")
                    verify(p)?.let { return it }
                }
            }
        }

        return null
    }

    private fun parseArtistAndTitleFromFileName(fileName: String): Pair<String, String> {
        val rawName = fileName.substringBeforeLast('.')
        val delimiters = listOf(" — ", " – ", " - ", "_—_", "_-_")
        for (delim in delimiters) {
            if (rawName.contains(delim)) {
                val parts = rawName.split(delim, limit = 2)
                val artist = parts[0].trim()
                val title = parts[1].trim()
                if (artist.isNotBlank() && title.isNotBlank()) {
                    return artist to title
                }
            }
        }

        val slugDelimiters = listOf("---", "--")
        for (delim in slugDelimiters) {
            if (rawName.contains(delim)) {
                val parts = rawName.split(delim, limit = 2)
                val artist = parts[0].replace('-', ' ').replace('_', ' ').trim()
                val title = parts[1].replace('-', ' ').replace('_', ' ').trim()
                if (artist.isNotBlank() && title.isNotBlank()) {
                    return artist to title
                }
            }
        }

        if (rawName.count { it == '-' } == 1) {
            val parts = rawName.split('-', limit = 2)
            val artist = parts[0].trim()
            val title = parts[1].trim()
            if (artist.length >= 2 && title.length >= 2) {
                return artist to title
            }
        }

        val cleanTitle = if (rawName.contains('-') && !rawName.contains(' ')) {
            rawName.replace('-', ' ').trim()
        } else {
            rawName.trim()
        }

        return "Unknown Artist" to cleanTitle.ifBlank { "Track" }
    }

    companion object {
        private val ALLOWED_SOURCE_FOLDERS = listOf("YouTube", "SoundCloud", "HQ", "LQ")

        fun detectSourceFolder(path: String): String? {
            val normalized = path.replace('\\', '/')
            for (folder in ALLOWED_SOURCE_FOLDERS) {
                if (normalized.contains("/$folder/", ignoreCase = true) ||
                    normalized.startsWith("$folder/", ignoreCase = true)
                ) {
                    return folder
                }
            }
            return null
        }

        fun resolveTargetSyncFolder(sourceFolder: String?): String {
            val trimmed = sourceFolder?.trim().orEmpty()
            return ALLOWED_SOURCE_FOLDERS.firstOrNull { it.equals(trimmed, ignoreCase = true) } ?: "YamSync"
        }
    }
}
