package io.github.audiz.likes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.isExternalMediaUrl
import io.github.audiz.models.FullTrackInfo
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
import kotlinx.serialization.json.Json

internal class LikedTracksStore(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private val lock = Any()
    private val entriesByKey = LinkedHashMap<String, LikedTrackEntry>()
    private val keyBySourceRef = HashMap<String, String>()
    private val keyByLookupTaste = HashMap<String, String>()
    private val loadedSignal = CompletableDeferred<Unit>()
    private val pendingWrites = Channel<Unit>(Channel.CONFLATED)

    private var loadedFromPath: String? = null
    private var writerStarted = false
    private var mutationVersion = 0L

    var revision by mutableStateOf(0L)
        private set

    val count: Int
        get() {
            revision
            return synchronized(lock) { entriesByKey.size }
        }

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
        synchronized(lock) {
            if (!force && loadedFromPath == basePath) {
                if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
                return
            }
        }

        val targetFile = likesFilePath(basePath)
        val parsed = withContext(DispatcherIO) {
            try {
                readStorage(targetFile)
                    ?.takeIf { it.isNotBlank() }
                    ?.let { compactJson.decodeFromString(LikedTracksSnapshot.serializer(), it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e(TAG, "Ошибка чтения $LIKES_FILE_NAME: ${e.message}", e)
                null
            }
        }

        val hadPendingEarlyWrites = synchronized(lock) {
            val existingBeforeLoad = entriesByKey.values.toList()
            entriesByKey.clear()
            keyBySourceRef.clear()
            keyByLookupTaste.clear()
            mutationVersion++
            loadedFromPath = basePath

            parsed?.entries?.forEach { entry ->
                putEntryLocked(entry)
            }
            existingBeforeLoad.forEach { early ->
                putEntryLocked(mergeEntries(entriesByKey[early.key], early))
            }
            existingBeforeLoad.isNotEmpty()
        }

        revision++
        if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
        if (hadPendingEarlyWrites) {
            pendingWrites.trySend(Unit)
        }
    }

    fun isLiked(track: FullTrackInfo): Boolean {
        revision
        val artistNames = track.artists.map { it.name }
        return synchronized(lock) {
            findEntryLocked(
                trackId = track.id,
                realId = track.realId,
                title = track.title,
                artist = artistNames.joinToString(", "),
                artists = artistNames,
                version = track.version,
            ) != null
        }
    }

    fun isLiked(
        trackId: String?,
        realId: String? = null,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        version: String? = null,
    ): Boolean {
        revision
        return synchronized(lock) {
            findEntryLocked(trackId, realId, title, artist, artists, version) != null
        }
    }

    fun findEntryByUnavailableId(trackId: String?): LikedTrackEntry? {
        val key = extractLikedKeyFromUnavailableId(trackId) ?: return null
        return synchronized(lock) { entriesByKey[key] }
    }

    fun linkMatchedTrack(existingTrack: FullTrackInfo, matchedTrack: FullTrackInfo): LikedTrackEntry? {
        val refs = listOfNotNull(parseProviderTrackRef(matchedTrack.id), parseProviderTrackRef(matchedTrack.realId))
        if (refs.isEmpty()) return null
        startWriterIfNeeded()
        val artistNames = existingTrack.artists.map { it.name }
        val updatedEntry = synchronized(lock) {
            val existing = findEntryLocked(
                trackId = existingTrack.id,
                realId = existingTrack.realId,
                title = existingTrack.title,
                artist = artistNames.joinToString(", "),
                artists = artistNames,
                version = existingTrack.version,
            ) ?: extractLikedKeyFromUnavailableId(existingTrack.id)?.let { entriesByKey[it] }
                ?: return@synchronized null

            val newIds = LinkedHashMap(existing.sourceIds)
            var changed = false
            for (ref in refs) {
                if (newIds[ref.provider] != ref.id) {
                    newIds[ref.provider] = ref.id
                    changed = true
                }
            }
            val matchedAlbum = matchedTrack.albums.firstOrNull()
            val incomingCover = matchedTrack.coverUri?.trim()?.takeIf { it.isNotEmpty() }
            // Prefer Yandex cover over external URLs so thumbnails keep rendering when external sources are disabled.
            val nextCover = when {
                incomingCover != null && !isExternalMediaUrl(incomingCover) &&
                    (existing.coverUri.isNullOrBlank() || isExternalMediaUrl(existing.coverUri)) -> incomingCover
                else -> existing.coverUri
            }
            val nextEntry = existing.copy(
                album = existing.album ?: matchedAlbum?.title?.trim()?.takeIf { it.isNotEmpty() },
                year = existing.year ?: matchedAlbum?.year?.takeIf { it > 0 },
                genre = existing.genre ?: matchedAlbum?.genre?.trim()?.takeIf { it.isNotEmpty() },
                durationMs = if (existing.durationMs > 0L) existing.durationMs else matchedTrack.durationMs.coerceAtLeast(0L),
                coverUri = nextCover,
                sourceIds = newIds,
            )
            if (!changed && nextEntry == existing) return@synchronized existing
            removeEntryLocked(existing)
            putEntryLocked(nextEntry)
            nextEntry
        }
        if (updatedEntry != null) {
            notifyChanged()
        }
        return updatedEntry
    }

    fun findEntry(
        trackId: String?,
        realId: String? = null,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        version: String? = null,
    ): LikedTrackEntry? = synchronized(lock) {
        findEntryLocked(trackId, realId, title, artist, artists, version)
    }

    fun like(track: FullTrackInfo): LikedTrackEntry {
        val raw = track.toLikedTrackEntry(likedAt = nowMs())
        return likeEntry(raw)
    }

    fun likeEntry(candidate: LikedTrackEntry): LikedTrackEntry {
        startWriterIfNeeded()
        val stored = synchronized(lock) {
            val matched = findExistingForEntryLocked(candidate)
            val effectiveEntry = if (matched != null) {
                removeEntryLocked(matched)
                mergeEntries(matched, candidate).copy(
                    likedAt = if (matched.likedAt > 0L) matched.likedAt else candidate.likedAt
                )
            } else {
                candidate.copy(likedAt = if (candidate.likedAt > 0L) candidate.likedAt else nowMs())
            }
            putEntryLocked(effectiveEntry)
            effectiveEntry
        }
        notifyChanged()
        return stored
    }

    fun unlike(track: FullTrackInfo): LikedTrackEntry? {
        val artistNames = track.artists.map { it.name }
        return unlike(
            trackId = track.id,
            realId = track.realId,
            title = track.title,
            artist = artistNames.joinToString(", "),
            artists = artistNames,
            version = track.version,
        )
    }

    fun unlike(
        trackId: String?,
        realId: String? = null,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        version: String? = null,
    ): LikedTrackEntry? {
        startWriterIfNeeded()
        val removed = synchronized(lock) {
            val existing = findEntryLocked(trackId, realId, title, artist, artists, version) ?: return@synchronized null
            removeEntryLocked(existing)
            existing
        }
        if (removed != null) {
            notifyChanged()
        }
        return removed
    }

    fun mergeSyncedEntries(entries: List<LikedTrackEntry>): Int {
        if (entries.isEmpty()) return 0
        startWriterIfNeeded()
        var changedCount = 0
        val defaultNow = nowMs()
        synchronized(lock) {
            for (candidate in entries) {
                if (candidate.title.isBlank() && candidate.sourceIds.isEmpty()) continue
                val existing = findExistingForEntryLocked(candidate)
                if (existing == null) {
                    putEntryLocked(
                        candidate.copy(likedAt = if (candidate.likedAt > 0L) candidate.likedAt else defaultNow)
                    )
                    changedCount++
                } else {
                    val merged = mergeEntries(existing, candidate)
                    if (merged != existing) {
                        removeEntryLocked(existing)
                        putEntryLocked(merged)
                        changedCount++
                    }
                }
            }
        }
        if (changedCount > 0) {
            notifyChanged()
        }
        return changedCount
    }

    /**
     * Если трек уже лайкнут в другом сервисе или локально (совпадает по названию/исполнителю),
     * дописывает ID текущего провайдера (например `vk:...`, `yt:...`, `ym:...`) к существующей записи.
     */
    fun linkProviderIdsIfMatched(track: FullTrackInfo): Boolean {
        val refs = listOfNotNull(parseProviderTrackRef(track.id), parseProviderTrackRef(track.realId))
        if (refs.isEmpty()) return false
        startWriterIfNeeded()
        val artistNames = track.artists.map { it.name }
        val updated = synchronized(lock) {
            val existing = findEntryLocked(
                trackId = track.id,
                realId = track.realId,
                title = track.title,
                artist = artistNames.joinToString(", "),
                artists = artistNames,
                version = track.version,
            ) ?: return@synchronized false
            val newIds = LinkedHashMap(existing.sourceIds)
            var added = false
            for (ref in refs) {
                if (newIds[ref.provider] != ref.id) {
                    newIds[ref.provider] = ref.id
                    added = true
                }
            }
            if (!added) return@synchronized false
            removeEntryLocked(existing)
            putEntryLocked(existing.copy(sourceIds = newIds))
            true
        }
        if (updated) {
            notifyChanged()
        }
        return updated
    }

    fun allEntriesSortedNewestFirst(): List<LikedTrackEntry> {
        revision
        return synchronized(lock) {
            entriesByKey.values.sortedByDescending { it.likedAt }
        }
    }

    val currentMutationVersion: Long
        get() = synchronized(lock) { mutationVersion }

    fun allEntriesUnorderedSnapshot(): Pair<Long, List<LikedTrackEntry>> = synchronized(lock) {
        mutationVersion to entriesByKey.values.toList()
    }

    fun allProviderIds(provider: String): List<String> = synchronized(lock) {
        entriesByKey.values.mapNotNull { it.sourceIds[provider] }
    }

    fun resolveProviderId(
        provider: String,
        trackId: String?,
        realId: String? = null,
        title: String? = null,
        artist: String? = null,
        artists: List<String> = emptyList(),
        version: String? = null,
    ): String? = synchronized(lock) {
        findEntryLocked(trackId, realId, title, artist, artists, version)?.sourceIds?.get(provider)
    }

    suspend fun flushNow() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val snapshot = synchronized(lock) {
            LikedTracksSnapshot(entries = entriesByKey.values.toList())
        }
        val encoded = compactJson.encodeToString(LikedTracksSnapshot.serializer(), snapshot)
        if (!writeStorage(likesFilePath(basePath), encoded)) {
            AppLogger.w(TAG, "Не удалось сохранить $LIKES_FILE_NAME")
        }
    }

    private fun notifyChanged() {
        pendingWrites.trySend(Unit)
        revision++
    }

    private fun findExistingForEntryLocked(candidate: LikedTrackEntry): LikedTrackEntry? {
        for ((provider, id) in candidate.sourceIds) {
            val foundKey = keyBySourceRef["$provider:$id"]
            if (foundKey != null) {
                entriesByKey[foundKey]?.let { return it }
            }
        }
        entriesByKey[candidate.key]?.let { return it }
        val artistParts = candidate.artist.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        for (lookupKey in buildTrackTasteLookupKeys(candidate.artist, candidate.title, artistParts, candidate.version)) {
            val foundKey = keyByLookupTaste[lookupKey]
            if (foundKey != null) {
                entriesByKey[foundKey]?.let { return it }
            }
        }
        return null
    }

    private fun findEntryLocked(
        trackId: String?,
        realId: String?,
        title: String?,
        artist: String?,
        artists: List<String>,
        version: String?,
    ): LikedTrackEntry? {
        extractLikedKeyFromUnavailableId(trackId)?.let { key ->
            entriesByKey[key]?.let { return it }
        }
        parseProviderTrackRef(trackId)?.let { ref ->
            keyBySourceRef[ref.qualified]?.let { key ->
                entriesByKey[key]?.let { return it }
            }
        }
        parseProviderTrackRef(realId)?.let { ref ->
            keyBySourceRef[ref.qualified]?.let { key ->
                entriesByKey[key]?.let { return it }
            }
        }
        val safeTitle = title?.trim().orEmpty()
        if (safeTitle.isNotEmpty()) {
            val safeArtist = artist?.trim().orEmpty()
            for (lookupKey in buildTrackTasteLookupKeys(safeArtist, safeTitle, artists, version)) {
                keyByLookupTaste[lookupKey]?.let { key ->
                    entriesByKey[key]?.let { return it }
                }
            }
        }
        return null
    }

    private fun putEntryLocked(entry: LikedTrackEntry) {
        val safeKey = entry.key.ifBlank {
            buildCanonicalTrackTasteKey(entry.artist, entry.title, entry.version)
        }
        val normalized = if (entry.key == safeKey) entry else entry.copy(key = safeKey)
        entriesByKey[normalized.key] = normalized
        mutationVersion++
        for ((provider, id) in normalized.sourceIds) {
            if (id.isNotBlank()) {
                keyBySourceRef["$provider:$id"] = normalized.key
            }
        }
        if (normalized.title.isNotBlank()) {
            val artistParts = normalized.artist.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            for (lookupKey in buildTrackTasteLookupKeys(normalized.artist, normalized.title, artistParts, normalized.version)) {
                if (!keyByLookupTaste.containsKey(lookupKey)) {
                    keyByLookupTaste[lookupKey] = normalized.key
                }
            }
        }
    }

    private fun removeEntryLocked(entry: LikedTrackEntry) {
        entriesByKey.remove(entry.key)
        mutationVersion++
        for ((provider, id) in entry.sourceIds) {
            val ref = "$provider:$id"
            if (keyBySourceRef[ref] == entry.key) {
                keyBySourceRef.remove(ref)
            }
        }
        val artistParts = entry.artist.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        for (lookupKey in buildTrackTasteLookupKeys(entry.artist, entry.title, artistParts, entry.version)) {
            if (keyByLookupTaste[lookupKey] == entry.key) {
                keyByLookupTaste.remove(lookupKey)
            }
        }
    }

    private fun mergeEntries(existing: LikedTrackEntry?, incoming: LikedTrackEntry): LikedTrackEntry {
        if (existing == null) return incoming
        val mergedSources = LinkedHashMap<String, String>(existing.sourceIds.size + incoming.sourceIds.size)
        mergedSources.putAll(existing.sourceIds)
        for ((provider, id) in incoming.sourceIds) {
            if (id.isNotBlank() && !mergedSources.containsKey(provider)) {
                mergedSources[provider] = id
            }
        }
        return existing.copy(
            artist = existing.artist.ifBlank { incoming.artist },
            title = existing.title.ifBlank { incoming.title },
            version = existing.version ?: incoming.version,
            album = existing.album ?: incoming.album,
            year = existing.year ?: incoming.year,
            genre = existing.genre ?: incoming.genre,
            durationMs = if (existing.durationMs > 0L) existing.durationMs else incoming.durationMs,
            coverUri = existing.coverUri ?: incoming.coverUri,
            sourceIds = mergedSources,
            likedAt = when {
                existing.likedAt > 0L && incoming.likedAt > 0L -> minOf(existing.likedAt, incoming.likedAt)
                existing.likedAt > 0L -> existing.likedAt
                else -> incoming.likedAt
            },
        )
    }

    companion object {
        private const val TAG = "LikedTracksStore"
        private const val LIKES_FILE_NAME = "liked_tracks.json"

        internal val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            prettyPrint = false
            isLenient = true
        }

        private fun likesFilePath(basePath: String): String = "$basePath/playlists/$LIKES_FILE_NAME"
    }
}
