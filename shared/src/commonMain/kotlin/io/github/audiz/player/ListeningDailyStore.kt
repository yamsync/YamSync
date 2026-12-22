package io.github.audiz.player

import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.localTimezoneOffsetMs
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

@Serializable
data class ListeningDailySnapshot(
    val version: Int = 1,
    val days: Map<String, Map<String, Long>> = emptyMap(),
)

/** Конвертирует локальный Unix-timestamp в ISO-дату `YYYY-MM-DD` (алгоритм Howard Hinnant, без JVM-зависимостей). */
internal fun formatLocalDateIso(epochMs: Long, tzOffsetMs: Long): String {
    val localSec = floorDiv(epochMs + tzOffsetMs, 1_000L)
    val z = floorDiv(localSec, 86_400L) + 719_468L
    val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
    val doe = (z - era * 146_097L).toInt()
    val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
    val y = yoe.toLong() + era * 400L
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val day = doy - (153 * mp + 2) / 5 + 1
    val month = mp + if (mp < 10) 3 else -9
    val year = y + if (month <= 2) 1L else 0L
    val yStr = year.toString().padStart(4, '0')
    val mStr = month.toString().padStart(2, '0')
    val dStr = day.toString().padStart(2, '0')
    return "$yStr-$mStr-$dStr"
}

private fun floorDiv(x: Long, y: Long): Long {
    var r = x / y
    if ((x xor y) < 0L && r * y != x) r--
    return r
}

internal class ListeningDailyStore(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val tzOffsetMs: () -> Long = ::localTimezoneOffsetMs,
) {
    private val lock = Any()
    private val secondsByDay = LinkedHashMap<String, MutableMap<String, Long>>()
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
                    compactJson.decodeFromString(ListeningDailySnapshot.serializer(), raw)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось прочитать $filePath: ${e.message}")
                null
            }
        }

        synchronized(lock) {
            loadedFromPath = filePath
            if (parsed != null) {
                for ((dateKey, artists) in parsed.days) {
                    if (dateKey.isBlank()) continue
                    val target = secondsByDay.getOrPut(dateKey) { LinkedHashMap() }
                    for ((artist, sec) in artists) {
                        if (artist.isBlank() || sec <= 0L) continue
                        target[artist] = maxOf(target[artist] ?: 0L, sec)
                    }
                }
                pruneLocked()
            }
        }
        if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
    }

    fun recordListening(
        artist: String,
        listenedMs: Long,
        timestampMs: Long = nowMs(),
    ) {
        val cleanArtist = artist.trim()
        if (cleanArtist.isEmpty() || listenedMs < MIN_RECORD_MS) return
        val addedSec = (listenedMs / 1_000L).coerceIn(1L, MAX_SINGLE_TRACK_SECONDS)
        val dateKey = formatLocalDateIso(timestampMs, tzOffsetMs())
        synchronized(lock) {
            val dayMap = secondsByDay.getOrPut(dateKey) { LinkedHashMap() }
            dayMap[cleanArtist] = (dayMap[cleanArtist] ?: 0L) + addedSec
            pruneLocked()
        }
        startWriterIfNeeded()
        pendingWrites.trySend(Unit)
    }

    fun snapshot(): ListeningDailySnapshot = synchronized(lock) {
        ListeningDailySnapshot(
            version = 1,
            days = secondsByDay.mapValues { (_, v) -> v.toMap() },
        )
    }

    private fun pruneLocked() {
        if (secondsByDay.size <= MAX_DAYS) return
        val sortedKeys = secondsByDay.keys.sorted()
        val toRemove = sortedKeys.size - MAX_DAYS
        for (i in 0 until toRemove) {
            secondsByDay.remove(sortedKeys[i])
        }
    }

    private fun flushNow() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val filePath = storagePath(basePath)
        val snap = snapshot()
        if (snap.days.isEmpty()) return
        try {
            val raw = compactJson.encodeToString(ListeningDailySnapshot.serializer(), snap)
            writeStorage(filePath, raw)
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $filePath: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "ListeningDailyStore"
        private const val FILE_NAME = "listening_daily.json"
        internal const val MIN_RECORD_MS = 15_000L
        private const val MAX_SINGLE_TRACK_SECONDS = 3_600L
        internal const val MAX_DAYS = 1_100

        private val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

        fun storagePath(basePath: String): String {
            val trimmed = basePath.trimEnd('/', '\\')
            return "$trimmed/playlists/$FILE_NAME"
        }
    }
}
