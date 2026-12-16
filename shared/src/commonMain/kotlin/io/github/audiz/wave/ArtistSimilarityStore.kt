package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.readTextFile
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.writeTextFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.min

internal fun normalizeGraphArtist(raw: String): String {
    var s = normalizeTrackTastePart(raw)
    if (s.isEmpty()) return ""
    for (sep in GRAPH_COLLAB_SEPARATORS) {
        val idx = s.indexOf(sep)
        if (idx >= 2) {
            s = s.substring(0, idx).trim()
        }
    }
    var stripped = true
    while (stripped) {
        stripped = false
        for (suffix in GRAPH_CHANNEL_SUFFIXES) {
            if (s.endsWith(suffix) && s.length - suffix.length >= 2) {
                s = s.substring(0, s.length - suffix.length).trim()
                stripped = true
            }
        }
    }
    return s
}

private val GRAPH_COLLAB_SEPARATORS = listOf(" featuring ", " feat. ", " feat ", " ft. ", " ft ", " with ")
private val GRAPH_CHANNEL_SUFFIXES = listOf(" - topic", " topic", " official", " vevo")

class ArtistSimilarityGraph(
    private val adjacency: Map<String, Map<String, Float>>,
) {
    fun similarity(artistA: String, artistB: String): Float {
        val a = normalizeGraphArtist(artistA)
        val b = normalizeGraphArtist(artistB)
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f
        return adjacency[a]?.get(b) ?: adjacency[b]?.get(a) ?: 0f
    }

    fun isEmpty(): Boolean = adjacency.isEmpty()

    fun mergedWith(extraEdges: Map<String, Map<String, Float>>): ArtistSimilarityGraph {
        if (extraEdges.isEmpty()) return this
        val merged = HashMap<String, MutableMap<String, Float>>(adjacency.size + extraEdges.size)
        for ((artist, neighbors) in adjacency) {
            merged[artist] = HashMap(neighbors)
        }
        for ((artist, neighbors) in extraEdges) {
            val target = merged.getOrPut(artist) { HashMap() }
            for ((neighbor, weight) in neighbors) {
                if (neighbor == artist || weight <= 0f) continue
                val combined = (target[neighbor] ?: 0f) + weight
                target[neighbor] = min(1f, combined)
            }
        }
        return ArtistSimilarityGraph(merged)
    }

    companion object {
        val EMPTY = ArtistSimilarityGraph(emptyMap())
    }
}

internal object OfflineWaveMetadataTools {

    fun buildPlaylistCoOccurrenceEdges(
        playlists: List<LocalPlaylist>,
        downloadedTracks: List<FullTrackInfo>,
    ): Map<String, Map<String, Float>> {
        if (playlists.isEmpty() || downloadedTracks.isEmpty()) return emptyMap()
        val artistByPath = HashMap<String, String>(downloadedTracks.size * 2)
        for (track in downloadedTracks) {
            val primaryArtist = normalizeGraphArtist(track.artists.firstOrNull()?.name.orEmpty())
            if (primaryArtist.isEmpty()) continue
            val pathFromId = track.id.removePrefix("local:")
            if (pathFromId.isNotBlank()) artistByPath[pathFromId] = primaryArtist
            track.realId?.removePrefix("local:")?.takeIf { it.isNotBlank() }?.let {
                artistByPath[it] = primaryArtist
            }
        }
        if (artistByPath.isEmpty()) return emptyMap()

        val raw = HashMap<String, MutableMap<String, Float>>()
        for (playlist in playlists) {
            if (playlist.sourceKey == "likes" || playlist.sourceKey == "history") continue
            val uniqueArtists = LinkedHashSet<String>()
            for (path in playlist.trackPaths) {
                val clean = path.removePrefix("local:")
                val artist = artistByPath[clean] ?: continue
                uniqueArtists.add(artist)
            }
            if (uniqueArtists.size !in 2..60) continue
            val edgeWeight = (1.6f / uniqueArtists.size.toFloat()).coerceIn(0.12f, 0.45f)
            val list = uniqueArtists.toList()
            for (i in list.indices) {
                val a = list[i]
                val neighborsA = raw.getOrPut(a) { HashMap() }
                for (j in i + 1 until list.size) {
                    val b = list[j]
                    neighborsA[b] = min(1f, (neighborsA[b] ?: 0f) + edgeWeight)
                    val neighborsB = raw.getOrPut(b) { HashMap() }
                    neighborsB[a] = min(1f, (neighborsB[a] ?: 0f) + edgeWeight)
                }
            }
        }
        return raw
    }

    fun buildHistoryCoListeningEdges(
        pairs: List<Pair<String, String>>,
    ): Map<String, Map<String, Float>> {
        if (pairs.isEmpty()) return emptyMap()
        val raw = HashMap<String, MutableMap<String, Float>>()
        for ((rawA, rawB) in pairs) {
            val a = normalizeGraphArtist(rawA)
            val b = normalizeGraphArtist(rawB)
            if (a.isEmpty() || b.isEmpty() || a == b) continue
            val na = raw.getOrPut(a) { HashMap() }
            na[b] = min(1f, (na[b] ?: 0f) + 0.25f)
            val nb = raw.getOrPut(b) { HashMap() }
            nb[a] = min(1f, (nb[a] ?: 0f) + 0.25f)
        }
        return raw
    }

    fun enrichLocalTracksMetadata(
        tracks: List<FullTrackInfo>,
        likes: List<LikedTrackEntry>,
        historyTracks: List<FullTrackInfo>,
    ): List<FullTrackInfo> {
        if (tracks.isEmpty() || (likes.isEmpty() && historyTracks.isEmpty())) return tracks

        data class TrackMeta(val genre: String?, val year: Int?)

        val metaByTasteKey = HashMap<String, TrackMeta>(likes.size * 2 + historyTracks.size)
        val genreCountsByArtist = HashMap<String, MutableMap<String, Int>>()

        fun recordArtistGenre(rawArtist: String, rawGenre: String?) {
            val artist = normalizeTrackTastePart(rawArtist)
            val genre = rawGenre?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (artist.isEmpty()) return
            val counts = genreCountsByArtist.getOrPut(artist) { HashMap() }
            counts[genre] = (counts[genre] ?: 0) + 1
        }

        for (entry in likes) {
            val g = entry.genre?.trim()?.takeIf { it.isNotEmpty() }
            val y = entry.year?.takeIf { it > 1900 }
            if (g != null || y != null) {
                val meta = TrackMeta(g, y)
                val keys = buildTrackTasteLookupKeys(entry.artist, entry.title, emptyList(), entry.version)
                for (k in keys) {
                    if (k !in metaByTasteKey) metaByTasteKey[k] = meta
                }
                val primary = entry.artist.substringBefore(",")
                recordArtistGenre(primary, g)
            }
        }

        for (hist in historyTracks) {
            val album = hist.albums.firstOrNull()
            val g = album?.genre?.trim()?.takeIf { it.isNotEmpty() }
            val y = album?.year?.takeIf { it > 1900 }
            if (g != null || y != null) {
                val meta = TrackMeta(g, y)
                for (k in OurWaveRanker.trackTasteKeys(hist)) {
                    if (k !in metaByTasteKey) metaByTasteKey[k] = meta
                }
            }
        }

        val dominantGenreByArtist = HashMap<String, String>(genreCountsByArtist.size)
        for ((artist, counts) in genreCountsByArtist) {
            counts.maxByOrNull { it.value }?.key?.let { dominantGenreByArtist[artist] = it }
        }

        return tracks.map { track ->
            val existingAlbum = track.albums.firstOrNull()
            val hasGenre = !existingAlbum?.genre.isNullOrBlank()
            val hasYear = (existingAlbum?.year ?: 0) > 1900
            if (hasGenre && hasYear) return@map track

            var matchedMeta: TrackMeta? = null
            for (k in OurWaveRanker.trackTasteKeys(track)) {
                val found = metaByTasteKey[k]
                if (found != null) {
                    matchedMeta = found
                    break
                }
            }
            val primaryArtist = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            val resolvedGenre = existingAlbum?.genre?.takeIf { it.isNotBlank() }
                ?: matchedMeta?.genre
                ?: dominantGenreByArtist[primaryArtist]
            val resolvedYear = existingAlbum?.year?.takeIf { it > 1900 }
                ?: matchedMeta?.year

            if (resolvedGenre == null && resolvedYear == null) {
                track
            } else {
                val updatedAlbum = if (existingAlbum != null) {
                    existingAlbum.copy(genre = resolvedGenre, year = resolvedYear)
                } else {
                    FullAlbumInfo(id = 0L, title = "", year = resolvedYear, genre = resolvedGenre)
                }
                val updatedAlbums = if (track.albums.isEmpty()) {
                    listOf(updatedAlbum)
                } else {
                    listOf(updatedAlbum) + track.albums.drop(1)
                }
                track.copy(albums = updatedAlbums)
            }
        }
    }
}

@Serializable
private data class ArtistSimilaritySnapshot(
    val version: Int = 1,
    val edges: Map<String, Map<String, Float>> = emptyMap(),
)

internal class ArtistSimilarityStore(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
) {
    private val lock = Any()
    private val edges = LinkedHashMap<String, MutableMap<String, Float>>()
    private val loadedSignal = CompletableDeferred<Unit>()
    private val pendingWrites = Channel<Unit>(Channel.CONFLATED)

    private var loadedFromPath: String? = null
    private var writerStarted = false

    private fun startWriterIfNeeded() {
        synchronized(lock) {
            if (writerStarted) return
            writerStarted = true
        }
        scope.launch(DispatcherIO) {
            for (signal in pendingWrites) {
                flushNow()
            }
        }
    }

    suspend fun awaitLoaded() = loadedSignal.await()

    fun close() {
        pendingWrites.close()
    }

    suspend fun loadFromDisk(force: Boolean = false) {
        startWriterIfNeeded()
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) {
            if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
            return
        }
        val filePath = storagePath(basePath)
        synchronized(lock) {
            if (!force && loadedFromPath == filePath) {
                if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
                return
            }
        }

        val parsed = withContext(DispatcherIO) {
            try {
                readStorage(filePath)?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    compactJson.decodeFromString(ArtistSimilaritySnapshot.serializer(), raw)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось прочитать $filePath: ${e.message}")
                null
            }
        }

        var migrated = false
        synchronized(lock) {
            loadedFromPath = filePath
            if (parsed != null) {
                val scale = if (parsed.version < CURRENT_VERSION) {
                    migrated = true
                    V1_TO_V2_DEFLATION_SCALE
                } else {
                    1f
                }
                for ((rawA, neighbors) in parsed.edges) {
                    val a = normalizeGraphArtist(rawA)
                    if (a.isEmpty()) continue
                    val target = edges.getOrPut(a) { HashMap() }
                    for ((rawB, w) in neighbors) {
                        val b = normalizeGraphArtist(rawB)
                        if (b.isEmpty() || b == a || !w.isFinite() || w <= 0f) continue
                        val adjusted = (w.coerceIn(0f, 1f) * scale).coerceIn(0f, 1f)
                        if (adjusted >= MIN_EDGE_WEIGHT) {
                            target[b] = maxOf(target[b] ?: 0f, adjusted)
                        }
                    }
                }
                pruneLocked()
            }
        }
        if (migrated) scheduleFlush()
        if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
    }

    fun recordRadioBatch(
        seedArtist: String,
        candidateArtists: Collection<String>,
        weightScaleForCandidate: ((String) -> Float)? = null,
    ) {
        val seed = normalizeGraphArtist(seedArtist)
        if (seed.isEmpty() || candidateArtists.isEmpty()) return
        // Сохраняем первую (наиболее близкую) позицию каждого артиста в ответе радио.
        val firstRankByArtist = LinkedHashMap<String, Int>()
        var idx = 0
        for (raw in candidateArtists) {
            val norm = normalizeGraphArtist(raw)
            if (norm.isNotEmpty() && norm != seed && norm !in firstRankByArtist) {
                firstRankByArtist[norm] = idx
            }
            idx++
        }
        if (firstRankByArtist.isEmpty()) return

        var changed = false
        synchronized(lock) {
            for ((cand, rank) in firstRankByArtist) {
                val rankIncrement = when {
                    rank < 3 -> RADIO_EDGE_TOP_INCREMENT
                    rank < 7 -> RADIO_EDGE_MID_INCREMENT
                    rank < 12 -> RADIO_EDGE_LOW_INCREMENT
                    else -> RADIO_EDGE_TAIL_INCREMENT
                }
                val scale = weightScaleForCandidate?.invoke(cand)?.coerceIn(0.15f, 1f) ?: 1f
                if (addBidirectionalEdgeLocked(seed, cand, rankIncrement * scale)) {
                    changed = true
                }
            }
            if (changed) pruneLocked()
        }
        if (changed) scheduleFlush()
    }

    fun weakenEdge(anchorArtist: String, skippedArtist: String, factor: Float = SKIP_WEAKEN_FACTOR) {
        val a = normalizeGraphArtist(anchorArtist)
        val b = normalizeGraphArtist(skippedArtist)
        if (a.isEmpty() || b.isEmpty() || a == b) return
        val clampedFactor = factor.coerceIn(0.1f, 0.95f)
        var changed = false
        synchronized(lock) {
            if (weakenDirectedLocked(a, b, clampedFactor)) changed = true
            if (weakenDirectedLocked(b, a, clampedFactor)) changed = true
        }
        if (changed) scheduleFlush()
    }

    private fun weakenDirectedLocked(from: String, to: String, factor: Float): Boolean {
        val map = edges[from] ?: return false
        val prev = map[to] ?: return false
        val next = prev * factor
        if (next < MIN_EDGE_WEIGHT) {
            map.remove(to)
        } else {
            map[to] = next
        }
        return prev - next > 0.005f || next < MIN_EDGE_WEIGHT
    }

    fun recordStationBatch(artistsInOrder: List<String>) {
        val cleaned = artistsInOrder
            .map(::normalizeGraphArtist)
            .filter { it.isNotEmpty() }
        if (cleaned.size < 2) return

        var changed = false
        synchronized(lock) {
            for (i in 0 until cleaned.lastIndex) {
                val a = cleaned[i]
                val b = cleaned[i + 1]
                if (a != b && addBidirectionalEdgeLocked(a, b, STATION_EDGE_INCREMENT)) {
                    changed = true
                }
            }
            if (changed) pruneLocked()
        }
        if (changed) scheduleFlush()
    }

    fun snapshotGraph(): ArtistSimilarityGraph = synchronized(lock) {
        if (edges.isEmpty()) return@synchronized ArtistSimilarityGraph.EMPTY
        val copy = HashMap<String, Map<String, Float>>(edges.size)
        for ((artist, neighbors) in edges) {
            copy[artist] = HashMap(neighbors)
        }
        ArtistSimilarityGraph(copy)
    }

    fun artistCount(): Int = synchronized(lock) { edges.size }

    fun exportEdges(): Map<String, Map<String, Float>> = synchronized(lock) {
        val copy = LinkedHashMap<String, Map<String, Float>>(edges.size)
        for ((artist, neighbors) in edges) {
            if (neighbors.isNotEmpty()) copy[artist] = HashMap(neighbors)
        }
        copy
    }

    fun mergeEdges(remoteEdges: Map<String, Map<String, Float>>): Int {
        if (remoteEdges.isEmpty()) return 0
        var updatedCount = 0
        synchronized(lock) {
            for ((rawA, neighbors) in remoteEdges) {
                val a = normalizeGraphArtist(rawA)
                if (a.isEmpty()) continue
                val target = edges.getOrPut(a) { HashMap() }
                for ((rawB, w) in neighbors) {
                    val b = normalizeGraphArtist(rawB)
                    if (b.isEmpty() || b == a || !w.isFinite() || w <= 0f) continue
                    val clamped = w.coerceIn(0f, 1f)
                    val prev = target[b] ?: 0f
                    if (clamped - prev > 0.005f) {
                        target[b] = clamped
                        updatedCount++
                    }
                }
            }
            if (updatedCount > 0) pruneLocked()
        }
        if (updatedCount > 0) scheduleFlush()
        return updatedCount
    }

    private fun addBidirectionalEdgeLocked(a: String, b: String, increment: Float): Boolean {
        val updatedA = updateDirectedLocked(a, b, increment)
        val updatedB = updateDirectedLocked(b, a, increment)
        return updatedA || updatedB
    }

    private fun updateDirectedLocked(from: String, to: String, increment: Float): Boolean {
        val map = edges.remove(from) ?: HashMap()
        val prev = map[to] ?: 0f
        // Асимптотическое приближение к 1.0: повторяющиеся подтверждения усиливают связь плавно.
        val next = (prev + (1f - prev) * increment).coerceIn(0f, 1f)
        val changed = next - prev > 0.005f
        map[to] = next
        edges[from] = map
        return changed
    }

    private fun pruneLocked() {
        if (edges.size > MAX_ARTISTS) {
            val toDropCount = edges.size - MAX_ARTISTS
            // Вытесняем самые слабые периферийные узлы, а не по LRU, чтобы не терять ядро вкуса.
            val weakestKeys = edges.entries
                .map { (k, v) -> k to v.values.sum() }
                .sortedBy { it.second }
                .take(toDropCount)
                .mapTo(HashSet(toDropCount)) { it.first }
            for (k in weakestKeys) {
                edges.remove(k)
            }
            for ((_, neighbors) in edges) {
                for (dropped in weakestKeys) {
                    neighbors.remove(dropped)
                }
            }
        }
        for ((_, neighbors) in edges) {
            if (neighbors.size > MAX_NEIGHBORS_PER_ARTIST) {
                // Материализуем пары до clear(): в Kotlin/Native Map.Entry ссылается на backing map
                // и после clear() падает с ConcurrentModificationException.
                val top = neighbors.entries
                    .map { it.key to it.value }
                    .sortedByDescending { it.second }
                    .take(MAX_NEIGHBORS_PER_ARTIST)
                neighbors.clear()
                for ((k, v) in top) {
                    neighbors[k] = v
                }
            }
        }
    }

    private fun scheduleFlush() {
        startWriterIfNeeded()
        pendingWrites.trySend(Unit)
    }

    private fun flushNow() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val snapshot = synchronized(lock) {
            val copy = LinkedHashMap<String, Map<String, Float>>(edges.size)
            for ((k, v) in edges) {
                if (v.isNotEmpty()) copy[k] = HashMap(v)
            }
            ArtistSimilaritySnapshot(version = CURRENT_VERSION, edges = copy)
        }
        val filePath = storagePath(basePath)
        try {
            val encoded = compactJson.encodeToString(ArtistSimilaritySnapshot.serializer(), snapshot)
            writeStorage(filePath, encoded)
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $filePath: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ArtistSimilarityStore"
        private const val FILE_NAME = "artist_similarity.json"
        private const val CURRENT_VERSION = 2
        private const val V1_TO_V2_DEFLATION_SCALE = 0.65f
        private const val MAX_ARTISTS = 1_800
        private const val MAX_NEIGHBORS_PER_ARTIST = 24
        private const val RADIO_EDGE_TOP_INCREMENT = 0.24f
        private const val RADIO_EDGE_MID_INCREMENT = 0.14f
        private const val RADIO_EDGE_LOW_INCREMENT = 0.08f
        private const val RADIO_EDGE_TAIL_INCREMENT = 0.04f
        private const val STATION_EDGE_INCREMENT = 0.14f
        private const val SKIP_WEAKEN_FACTOR = 0.78f
        private const val MIN_EDGE_WEIGHT = 0.08f

        private val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun storagePath(basePath: String): String {
            val trimmed = basePath.trimEnd('/', '\\')
            return "$trimmed/playlists/$FILE_NAME"
        }
    }
}
