package io.github.audiz.player

import io.github.audiz.DispatcherIO
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.likes.buildTrackTasteLookupKeys
import io.github.audiz.models.TrackR128Info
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
import kotlin.math.roundToInt

@Serializable
private data class TrackLoudnessSnapshot(
    val version: Int = 1,
    val byPath: Map<String, Double> = emptyMap(),
    val byTaste: Map<String, Double> = emptyMap(),
    val featuresByPath: Map<String, TrackAudioFeatures> = emptyMap(),
    val featuresByTaste: Map<String, TrackAudioFeatures> = emptyMap(),
)

internal class TrackLoudnessStore(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
) {
    private val lock = Any()
    private val byPath = LinkedHashMap<String, Double>()
    private val byTaste = LinkedHashMap<String, Double>()
    private val featuresByPath = LinkedHashMap<String, TrackAudioFeatures>()
    private val featuresByTaste = LinkedHashMap<String, TrackAudioFeatures>()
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
                    compactJson.decodeFromString(TrackLoudnessSnapshot.serializer(), raw)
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
                for ((rawPath, db) in parsed.byPath) {
                    val norm = normalizePath(rawPath)
                    if (norm.isNotEmpty() && db.isFinite()) byPath[norm] = db
                }
                for ((key, db) in parsed.byTaste) {
                    if (key.isNotBlank() && db.isFinite()) byTaste[key] = db
                }
                for ((rawPath, features) in parsed.featuresByPath) {
                    val norm = normalizePath(rawPath)
                    if (norm.isNotEmpty() && features.isValid()) featuresByPath[norm] = features
                }
                for ((key, features) in parsed.featuresByTaste) {
                    if (key.isNotBlank() && features.isValid()) featuresByTaste[key] = features
                }
            }
        }
        if (!loadedSignal.isCompleted) loadedSignal.complete(Unit)
    }

    fun recordSavedTrack(
        filePath: String?,
        artist: String,
        title: String,
        loudnessDb: Double?,
        r128: TrackR128Info? = null,
    ) {
        val relativeDb = resolveRelativeLoudnessDb(loudnessDb, r128) ?: return
        val rounded = (relativeDb * 100.0).roundToInt() / 100.0
        val normPath = filePath?.let(::normalizePath).orEmpty()
        val tasteKey = primaryTasteKey(artist, title)
        if (normPath.isEmpty() && tasteKey == null) return

        var changed = false
        synchronized(lock) {
            if (normPath.isNotEmpty() && byPath[normPath] != rounded) {
                byPath[normPath] = rounded
                changed = true
            }
            if (tasteKey != null && byTaste[tasteKey] != rounded) {
                byTaste[tasteKey] = rounded
                changed = true
            }
        }
        if (changed) scheduleFlush()
    }

    fun findLoudnessDb(
        filePath: String?,
        artist: String = "",
        title: String = "",
    ): Double? = synchronized(lock) {
        val normPath = filePath?.let(::normalizePath).orEmpty()
        if (normPath.isNotEmpty()) {
            byPath[normPath]?.let { return@synchronized it }
        }
        if (title.isNotBlank()) {
            for (key in buildTrackTasteLookupKeys(artist, title, emptyList(), null)) {
                byTaste[key]?.let { return@synchronized it }
            }
        }
        null
    }

    fun recordAudioFeatures(
        filePath: String?,
        artist: String,
        title: String,
        features: TrackAudioFeatures,
    ) {
        if (!features.isValid()) return
        val normPath = filePath?.let(::normalizePath).orEmpty()
        val tasteKey = primaryTasteKey(artist, title)
        if (normPath.isEmpty() && tasteKey == null) return

        var changed = false
        synchronized(lock) {
            if (normPath.isNotEmpty()) {
                val prev = featuresByPath[normPath]
                if (shouldReplaceFeatures(prev, features)) {
                    featuresByPath[normPath] = features
                    changed = true
                }
            }
            if (tasteKey != null) {
                val prev = featuresByTaste[tasteKey]
                if (shouldReplaceFeatures(prev, features)) {
                    featuresByTaste[tasteKey] = features
                    changed = true
                }
            }
        }
        if (changed) scheduleFlush()
    }

    fun findAudioFeatures(
        filePath: String?,
        artist: String = "",
        title: String = "",
    ): TrackAudioFeatures? = synchronized(lock) {
        val normPath = filePath?.let(::normalizePath).orEmpty()
        if (normPath.isNotEmpty()) {
            featuresByPath[normPath]?.let { return@synchronized it }
        }
        if (title.isNotBlank()) {
            for (key in buildTrackTasteLookupKeys(artist, title, emptyList(), null)) {
                featuresByTaste[key]?.let { return@synchronized it }
            }
        }
        null
    }

    fun featuresByTasteSnapshot(): Map<String, TrackAudioFeatures> = synchronized(lock) {
        if (featuresByTaste.isEmpty()) emptyMap() else LinkedHashMap(featuresByTaste)
    }

    fun removeTrack(
        filePath: String?,
        artist: String = "",
        title: String = "",
    ) {
        val normPath = filePath?.let(::normalizePath).orEmpty()
        val tasteKeys = if (title.isNotBlank()) {
            buildTrackTasteLookupKeys(artist, title, emptyList(), null)
        } else {
            emptyList()
        }
        var changed = false
        synchronized(lock) {
            if (normPath.isNotEmpty() && byPath.remove(normPath) != null) {
                changed = true
            }
            if (normPath.isNotEmpty() && featuresByPath.remove(normPath) != null) {
                changed = true
            }
            for (key in tasteKeys) {
                if (byTaste.remove(key) != null) {
                    changed = true
                }
                if (featuresByTaste.remove(key) != null) {
                    changed = true
                }
            }
        }
        if (changed) scheduleFlush()
    }

    private fun scheduleFlush() {
        startWriterIfNeeded()
        pendingWrites.trySend(Unit)
    }

    private fun flushNow() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val snapshot = synchronized(lock) {
            TrackLoudnessSnapshot(
                version = 1,
                byPath = LinkedHashMap(byPath),
                byTaste = LinkedHashMap(byTaste),
                featuresByPath = LinkedHashMap(featuresByPath),
                featuresByTaste = LinkedHashMap(featuresByTaste),
            )
        }
        val filePath = storagePath(basePath)
        try {
            val encoded = compactJson.encodeToString(TrackLoudnessSnapshot.serializer(), snapshot)
            writeStorage(filePath, encoded)
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $filePath: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "TrackLoudnessStore"
        private const val FILE_NAME = "track_loudness.json"

        private val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

        fun storagePath(basePath: String): String {
            val trimmed = basePath.trimEnd('/', '\\')
            return "$trimmed/playlists/$FILE_NAME"
        }

        internal fun resolveRelativeLoudnessDb(loudnessDb: Double?, r128: TrackR128Info?): Double? {
            if (loudnessDb != null && loudnessDb.isFinite()) return loudnessDb
            if (r128 != null && r128.integratedLoudness.isFinite()) {
                return r128.integratedLoudness - VolumeNormalization.TARGET_LUFS
            }
            return null
        }

        private fun normalizePath(path: String): String =
            path.removePrefix("local:").trim().replace('\\', '/')

        private fun primaryTasteKey(artist: String, title: String): String? {
            if (title.isBlank()) return null
            return buildTrackTasteLookupKeys(artist, title, emptyList(), null).firstOrNull()
        }

        // Preserve fuller measurements so a brief skip doesn't overwrite a full-track pass.
        private fun shouldReplaceFeatures(prev: TrackAudioFeatures?, next: TrackAudioFeatures): Boolean {
            if (prev == null) return true
            if (prev == next) return false
            return next.analyzedSeconds >= prev.analyzedSeconds * 0.85f || next.analyzedSeconds >= 45f
        }
    }
}
