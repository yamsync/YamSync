package io.github.audiz.local

import io.github.audiz.currentTimeMillis
import io.github.audiz.getDefaultMusicDir
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.readTextFile
import io.github.audiz.synchronized
import io.github.audiz.writeTextFileAtomic

internal data class AudioFileStat(
    val nativePath: String,
    val normalizedPath: String,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
)

internal data class CachedAudioMeta(
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
)

internal class LocalTrackIndexStore(
    private val cacheDirProvider: () -> String,
    private val readText: (String) -> String?,
    private val writeText: (String, String) -> Boolean,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val folderTtlMs: Long = DEFAULT_FOLDER_TTL_MS,
) {
    private data class FolderTracksSnapshot(
        val tracks: List<FullTrackInfo>,
        val cachedAtMs: Long,
        val epoch: Long,
    )

    private data class HasTracksHint(
        val hasTracks: Boolean,
        val cachedAtMs: Long,
        val epoch: Long,
    )

    private val lock = Any()
    private var folderCacheEpoch: Long = 0L
    private val folderCache = HashMap<String, FolderTracksSnapshot>()
    private val hasTracksCache = HashMap<String, HasTracksHint>()
    private val loadedRoots = HashSet<String>()
    private val rootTables = HashMap<String, HashMap<String, CachedAudioMeta>>()
    private val globalMetaByPath = HashMap<String, CachedAudioMeta>()

    fun getCachedFolderTracks(basePath: String): List<FullTrackInfo>? {
        val rootKey = normalizeRootPath(basePath)
        if (rootKey.isEmpty()) return null
        val now = nowMs()
        return synchronized(lock) {
            val snap = folderCache[rootKey] ?: return@synchronized null
            if (snap.epoch == folderCacheEpoch && (now - snap.cachedAtMs) in 0L..folderTtlMs) {
                snap.tracks
            } else {
                null
            }
        }
    }

    fun putCachedFolderTracks(basePath: String, tracks: List<FullTrackInfo>) {
        val rootKey = normalizeRootPath(basePath)
        if (rootKey.isEmpty()) return
        val now = nowMs()
        synchronized(lock) {
            folderCache[rootKey] = FolderTracksSnapshot(tracks, now, folderCacheEpoch)
            hasTracksCache[rootKey] = HasTracksHint(tracks.isNotEmpty(), now, folderCacheEpoch)
        }
    }

    fun getCachedHasTracks(basePath: String): Boolean? {
        val rootKey = normalizeRootPath(basePath)
        if (rootKey.isEmpty()) return null
        val now = nowMs()
        return synchronized(lock) {
            val hint = hasTracksCache[rootKey] ?: return@synchronized null
            if (hint.epoch == folderCacheEpoch && (now - hint.cachedAtMs) in 0L..folderTtlMs) {
                hint.hasTracks
            } else {
                null
            }
        }
    }

    fun putCachedHasTracks(basePath: String, hasTracks: Boolean) {
        val rootKey = normalizeRootPath(basePath)
        if (rootKey.isEmpty()) return
        val now = nowMs()
        synchronized(lock) {
            hasTracksCache[rootKey] = HasTracksHint(hasTracks, now, folderCacheEpoch)
        }
    }

    /** Drops folder-level scan TTLs while keeping per-file parsed metadata intact. */
    fun invalidateFolderSnapshots(basePath: String? = null) {
        synchronized(lock) {
            if (basePath.isNullOrBlank()) {
                folderCacheEpoch++
                folderCache.clear()
                hasTracksCache.clear()
                return
            }
            val target = normalizeRootPath(basePath)
            val prefix = "$target/"
            folderCache.keys.removeAll { key ->
                key == target || key.startsWith(prefix) || target.startsWith("$key/")
            }
            hasTracksCache.keys.removeAll { key ->
                key == target || key.startsWith(prefix) || target.startsWith("$key/")
            }
        }
    }

    fun resolveSingle(
        stat: AudioFileStat,
        parseFile: (AudioFileStat) -> CachedAudioMeta,
    ): CachedAudioMeta {
        synchronized(lock) {
            val existing = globalMetaByPath[stat.normalizedPath]
            if (existing != null &&
                existing.sizeBytes == stat.sizeBytes &&
                existing.lastModifiedMs == stat.lastModifiedMs
            ) {
                return existing
            }
        }
        val parsed = parseFile(stat)
        synchronized(lock) {
            globalMetaByPath[stat.normalizedPath] = parsed
        }
        return parsed
    }

    fun resolveBatch(
        basePath: String,
        stats: List<AudioFileStat>,
        parseFile: (AudioFileStat) -> CachedAudioMeta,
    ): Map<String, CachedAudioMeta> {
        val rootKey = normalizeRootPath(basePath)
        ensureRootLoadedFromDisk(rootKey)

        val resolved = HashMap<String, CachedAudioMeta>(stats.size * 2)
        val misses = ArrayList<AudioFileStat>()
        var rootTableDirty = false

        synchronized(lock) {
            val rootTable = rootTables.getOrPut(rootKey) { HashMap() }
            for (stat in stats) {
                val fromRoot = rootTable[stat.normalizedPath]
                if (fromRoot != null &&
                    fromRoot.sizeBytes == stat.sizeBytes &&
                    fromRoot.lastModifiedMs == stat.lastModifiedMs
                ) {
                    resolved[stat.normalizedPath] = fromRoot
                    continue
                }
                val fromGlobal = globalMetaByPath[stat.normalizedPath]
                if (fromGlobal != null &&
                    fromGlobal.sizeBytes == stat.sizeBytes &&
                    fromGlobal.lastModifiedMs == stat.lastModifiedMs
                ) {
                    resolved[stat.normalizedPath] = fromGlobal
                    rootTable[stat.normalizedPath] = fromGlobal
                    rootTableDirty = true
                    continue
                }
                misses.add(stat)
            }
        }

        if (misses.isNotEmpty()) {
            val newlyParsed = ArrayList<Pair<String, CachedAudioMeta>>(misses.size)
            for (stat in misses) {
                val meta = parseFile(stat)
                newlyParsed.add(stat.normalizedPath to meta)
                resolved[stat.normalizedPath] = meta
            }
            synchronized(lock) {
                val rootTable = rootTables.getOrPut(rootKey) { HashMap() }
                for ((path, meta) in newlyParsed) {
                    rootTable[path] = meta
                    globalMetaByPath[path] = meta
                }
            }
            rootTableDirty = true
        }

        val entriesToPersist: List<Pair<String, CachedAudioMeta>>? = synchronized(lock) {
            val rootTable = rootTables[rootKey] ?: return@synchronized null
            val activePaths = HashSet<String>(stats.size * 2)
            for (stat in stats) activePaths.add(stat.normalizedPath)
            val removedAny = rootTable.keys.removeAll { it !in activePaths }
            if (removedAny) rootTableDirty = true
            if (rootTableDirty && (rootTable.isNotEmpty() || removedAny)) {
                rootTable.entries.map { it.key to it.value }
            } else {
                null
            }
        }

        if (entriesToPersist != null) {
            persistRootTable(rootKey, entriesToPersist)
        }

        return resolved
    }

    private fun ensureRootLoadedFromDisk(rootKey: String) {
        if (rootKey.isEmpty()) return
        val needsLoad = synchronized(lock) { rootKey !in loadedRoots }
        if (!needsLoad) return

        val filePath = indexFilePathForRoot(rootKey)
        val raw = if (filePath != null) runCatching { readText(filePath) }.getOrNull() else null
        val parsed = if (!raw.isNullOrEmpty()) decodeTsv(raw) else emptyMap()

        synchronized(lock) {
            if (loadedRoots.add(rootKey)) {
                val table = rootTables.getOrPut(rootKey) { HashMap(parsed.size * 2) }
                for ((path, meta) in parsed) {
                    if (path !in table) table[path] = meta
                    if (path !in globalMetaByPath) globalMetaByPath[path] = meta
                }
            }
        }
    }

    private fun persistRootTable(rootKey: String, entries: List<Pair<String, CachedAudioMeta>>) {
        val filePath = indexFilePathForRoot(rootKey) ?: return
        runCatching {
            writeText(filePath, encodeTsv(entries))
        }
    }

    private fun indexFilePathForRoot(rootKey: String): String? {
        val dir = cacheDirProvider().trim().replace('\\', '/').trimEnd('/')
        if (dir.isEmpty()) return null
        return "$dir/$CACHE_SUBDIR/meta_${fnv1a64Hex(rootKey)}.tsv"
    }

    companion object {
        internal const val DEFAULT_FOLDER_TTL_MS: Long = 15_000L
        private const val CACHE_SUBDIR = ".track_index_cache"
        private const val FORMAT_HEADER = "V1"

        internal fun normalizeRootPath(path: String): String =
            path.trim().replace('\\', '/').trimEnd('/')

        internal fun fnv1a64Hex(input: String): String {
            var hash = -3750763034362895579L // 0xcbf29ce484222325
            for (i in input.indices) {
                hash = hash xor input[i].code.toLong()
                hash *= 1099511628211L // 0x100000001b3
            }
            return hash.toULong().toString(16).padStart(16, '0')
        }

        internal fun encodeTsv(entries: List<Pair<String, CachedAudioMeta>>): String {
            val sb = StringBuilder(entries.size * 96 + 8)
            sb.append(FORMAT_HEADER).append('\n')
            for ((path, meta) in entries) {
                appendEscaped(sb, path)
                sb.append('\t').append(meta.sizeBytes)
                sb.append('\t').append(meta.lastModifiedMs)
                sb.append('\t').append(meta.durationMs)
                sb.append('\t')
                appendEscaped(sb, meta.artist)
                sb.append('\t')
                appendEscaped(sb, meta.title)
                sb.append('\t')
                appendEscaped(sb, meta.album)
                sb.append('\n')
            }
            return sb.toString()
        }

        internal fun decodeTsv(text: String): Map<String, CachedAudioMeta> {
            val lines = text.lineSequence().iterator()
            if (!lines.hasNext()) return emptyMap()
            val header = lines.next().trim()
            if (header != FORMAT_HEADER) return emptyMap()
            val result = HashMap<String, CachedAudioMeta>()
            while (lines.hasNext()) {
                val line = lines.next()
                if (line.isEmpty()) continue
                val parts = line.split('\t')
                if (parts.size < 7) continue
                val path = unescapeField(parts[0])
                val sizeBytes = parts[1].toLongOrNull() ?: continue
                val lastModifiedMs = parts[2].toLongOrNull() ?: continue
                val durationMs = parts[3].toLongOrNull() ?: continue
                if (path.isEmpty()) continue
                result[path] = CachedAudioMeta(
                    sizeBytes = sizeBytes,
                    lastModifiedMs = lastModifiedMs,
                    artist = unescapeField(parts[4]),
                    title = unescapeField(parts[5]),
                    album = unescapeField(parts[6]),
                    durationMs = durationMs,
                )
            }
            return result
        }

        private fun appendEscaped(sb: StringBuilder, value: String) {
            for (i in value.indices) {
                when (val ch = value[i]) {
                    '\\' -> sb.append("\\\\")
                    '\t' -> sb.append("\\t")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    else -> sb.append(ch)
                }
            }
        }

        private fun unescapeField(raw: String): String {
            if ('\\' !in raw) return raw
            val sb = StringBuilder(raw.length)
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '\\' && i + 1 < raw.length) {
                    when (raw[i + 1]) {
                        't' -> sb.append('\t')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        '\\' -> sb.append('\\')
                        else -> sb.append(raw[i + 1])
                    }
                    i += 2
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
    }
}

internal object LocalTrackIndexCache {
    private val store = LocalTrackIndexStore(
        cacheDirProvider = ::getDefaultMusicDir,
        readText = ::readTextFile,
        writeText = ::writeTextFileAtomic,
    )

    fun getCachedFolderTracks(basePath: String): List<FullTrackInfo>? =
        store.getCachedFolderTracks(basePath)

    fun putCachedFolderTracks(basePath: String, tracks: List<FullTrackInfo>) =
        store.putCachedFolderTracks(basePath, tracks)

    fun getCachedHasTracks(basePath: String): Boolean? =
        store.getCachedHasTracks(basePath)

    fun putCachedHasTracks(basePath: String, hasTracks: Boolean) =
        store.putCachedHasTracks(basePath, hasTracks)

    fun invalidateFolderSnapshots(basePath: String? = null) =
        store.invalidateFolderSnapshots(basePath)

    fun resolveSingle(
        stat: AudioFileStat,
        parseFile: (AudioFileStat) -> CachedAudioMeta,
    ): CachedAudioMeta = store.resolveSingle(stat, parseFile)

    fun resolveBatch(
        basePath: String,
        stats: List<AudioFileStat>,
        parseFile: (AudioFileStat) -> CachedAudioMeta,
    ): Map<String, CachedAudioMeta> = store.resolveBatch(basePath, stats, parseFile)
}
