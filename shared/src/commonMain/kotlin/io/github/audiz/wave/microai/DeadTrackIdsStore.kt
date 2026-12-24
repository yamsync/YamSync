package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.readTextFile
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.writeTextFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class DeadTrackEntry(
    val id: String,
    val failedAtMs: Long,
    val failCount: Int = 1,
    val reason: String = "stream_error",
)

@Serializable
internal data class DeadTrackIdsFile(
    val version: Int = 1,
    val entries: List<DeadTrackEntry> = emptyList(),
)

internal class DeadTrackIdsStore(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
) {
    private val lock = Any()
    private val ioMutex = Mutex()
    private val loadedSignal = CompletableDeferred<Unit>()
    private val pendingSaves = Channel<Unit>(Channel.CONFLATED)

    private val entriesById = LinkedHashMap<String, DeadTrackEntry>()
    private var loadedFromPath: String? = null
    private var writerStarted = false

    fun preload() {
        startWriterIfNeeded()
        scope.launch(DispatcherIO) { loadIfNeeded() }
    }

    suspend fun awaitLoaded() {
        loadIfNeeded()
        loadedSignal.await()
    }

    fun markDead(trackId: String, reason: String = "stream_error") {
        if (trackId.isBlank() || isLocalTrackId(trackId)) return
        val norm = normalizeCanonicalTrackId(trackId)
        if (norm.isBlank()) return
        startWriterIfNeeded()
        val now = nowMs()
        synchronized(lock) {
            pruneExpiredLocked(now)
            val prev = entriesById[norm]
            entriesById[norm] = DeadTrackEntry(
                id = norm,
                failedAtMs = now,
                failCount = (prev?.failCount ?: 0) + 1,
                reason = reason,
            )
            trimToCapacityLocked()
        }
        pendingSaves.trySend(Unit)
    }

    fun markAlive(trackId: String) {
        if (trackId.isBlank()) return
        val norm = normalizeCanonicalTrackId(trackId)
        val removed = synchronized(lock) { entriesById.remove(norm) != null }
        if (removed) {
            startWriterIfNeeded()
            pendingSaves.trySend(Unit)
        }
    }

    fun isDead(trackId: String): Boolean {
        if (trackId.isBlank() || isLocalTrackId(trackId)) return false
        val norm = normalizeCanonicalTrackId(trackId)
        if (norm.isBlank()) return false
        val now = nowMs()
        return synchronized(lock) {
            val entry = entriesById[norm] ?: return@synchronized false
            if (now - entry.failedAtMs > ttlMs) {
                entriesById.remove(norm)
                false
            } else {
                true
            }
        }
    }

    fun exportUnplayableIds(limit: Int = MAX_REPORT_BATCH): List<String> {
        val now = nowMs()
        return synchronized(lock) {
            pruneExpiredLocked(now)
            entriesById.values
                .sortedByDescending { it.failedAtMs }
                .take(limit.coerceAtLeast(0))
                .map { it.id }
        }
    }

    suspend fun flushNowForTest() {
        saveNow()
    }

    fun close() {
        pendingSaves.close()
    }

    private fun pruneExpiredLocked(now: Long) {
        val it = entriesById.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.failedAtMs > ttlMs) {
                it.remove()
            }
        }
    }

    private fun trimToCapacityLocked() {
        while (entriesById.size > MAX_ENTRIES) {
            val oldest = entriesById.entries.minByOrNull { it.value.failedAtMs }?.key ?: break
            entriesById.remove(oldest)
        }
    }

    private fun startWriterIfNeeded() {
        synchronized(lock) {
            if (writerStarted) return
            writerStarted = true
        }
        scope.launch(DispatcherIO) {
            loadIfNeeded()
            for (signal in pendingSaves) {
                if (debounceMs > 0L) delay(debounceMs)
                saveNow()
            }
        }
    }

    private suspend fun loadIfNeeded() = ioMutex.withLock {
        loadIfNeededHoldingIoMutex()
    }

    private suspend fun loadIfNeededHoldingIoMutex() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) {
            loadedSignal.complete(Unit)
            return
        }
        val filePath = storagePath(basePath)
        synchronized(lock) {
            if (loadedFromPath == filePath) {
                loadedSignal.complete(Unit)
                return
            }
        }
        try {
            val raw = withContext(DispatcherIO) { readStorage(filePath) }
            val now = nowMs()
            if (!raw.isNullOrBlank()) {
                val parsed = json.decodeFromString(DeadTrackIdsFile.serializer(), raw)
                synchronized(lock) {
                    for (entry in parsed.entries) {
                        if (entry.id.isBlank() || now - entry.failedAtMs > ttlMs) continue
                        val existing = entriesById[entry.id]
                        if (existing == null || entry.failedAtMs > existing.failedAtMs) {
                            entriesById[entry.id] = entry
                        }
                    }
                    trimToCapacityLocked()
                    loadedFromPath = filePath
                }
            } else {
                synchronized(lock) { loadedFromPath = filePath }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось загрузить $filePath: ${e.message}")
            synchronized(lock) { loadedFromPath = filePath }
        } finally {
            loadedSignal.complete(Unit)
        }
    }

    private suspend fun saveNow() = ioMutex.withLock {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return@withLock
        loadIfNeededHoldingIoMutex()
        val filePath = storagePath(basePath)
        val payload = synchronized(lock) {
            if (loadedFromPath != filePath) return@synchronized null
            pruneExpiredLocked(nowMs())
            DeadTrackIdsFile(version = 1, entries = entriesById.values.toList())
        } ?: return@withLock
        try {
            val encoded = json.encodeToString(DeadTrackIdsFile.serializer(), payload)
            withContext(DispatcherIO) { writeStorage(filePath, encoded) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $filePath: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "DeadTrackIdsStore"
        private const val DEFAULT_TTL_MS = 14L * 24 * 60 * 60 * 1_000L
        private const val DEFAULT_DEBOUNCE_MS = 2_000L
        private const val MAX_ENTRIES = 2_000
        private const val MAX_REPORT_BATCH = 30
        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        internal fun storagePath(musicStoragePath: String): String {
            val trimmed = musicStoragePath.trimEnd('/', '\\')
            return "$trimmed/playlists/dead_track_ids.json"
        }
    }
}
