package io.github.audiz.stream

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.decryptAesCtrChunk
import io.github.audiz.core.CoreLogger
import io.github.audiz.currentTimeMillis
import io.github.audiz.localFileExists
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.models.TrackStreamMeta
import io.github.audiz.sanitizeKeepSpaces
import io.github.audiz.saveTrackFile
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.*
import kotlin.concurrent.Volatile
import platform.Foundation.*

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
actual object LocalStreamProxy {
    private val stateLock = NSLock()
    @Volatile private var isStarted: Boolean = false
    @Volatile private var repository: MusicRepository? = null
    @Volatile private var getMusicStoragePathFunc: (() -> String)? = null
    @Volatile private var isRecordToDiskFunc: (() -> Boolean)? = null
    @Volatile private var isRecordOnlyListenedFunc: (() -> Boolean)? = null
    @Volatile private var onTrackSavedCallback: ((trackId: String, filePath: String) -> Unit)? = null
    @Volatile private var onStreamReadFailedCallback: ((trackId: String) -> Unit)? = null
    @Volatile private var onStreamInitFailedCallback: ((trackId: String, errorMessage: String?) -> Unit)? = null
    @Volatile private var onStreamMetaResolvedCallback: ((trackId: String, meta: TrackStreamMeta) -> Unit)? = null

    private data class PendingSaveMeta(
        val meta: TrackStreamMeta,
        val title: String,
        val artist: String,
    )

    private data class PreloadedMetaEntry(
        val meta: TrackStreamMeta,
        val cachedAtMs: Long,
    )

    private const val MAX_EXPORT_AUDIO_BYTES = 40L * 1024L * 1024L
    private const val PRELOADED_META_TTL_MS = 120_000L
    private const val MAX_PRELOADED_META_ENTRIES = 8
    private val proxyScope = CoroutineScope(DispatcherIO + SupervisorJob())
    private val activeDownloadJobs = mutableMapOf<String, Job>()
    private val recentMetaByKey = mutableMapOf<String, PendingSaveMeta>()
    private val preloadedMetaByKey = mutableMapOf<String, PreloadedMetaEntry>()

    actual fun start(
        repository: MusicRepository,
        getMusicStoragePath: () -> String,
        isRecordToDisk: () -> Boolean,
        isRecordOnlyListened: () -> Boolean,
        onTrackSaved: ((trackId: String, filePath: String) -> Unit)?,
        onStreamReadFailed: ((trackId: String) -> Unit)?,
        onStreamInitFailed: ((trackId: String, errorMessage: String?) -> Unit)?,
        onStreamMetaResolved: ((trackId: String, meta: TrackStreamMeta) -> Unit)?,
    ) {
        stateLock.lock()
        try {
            this.repository = repository
            this.getMusicStoragePathFunc = getMusicStoragePath
            this.isRecordToDiskFunc = isRecordToDisk
            this.isRecordOnlyListenedFunc = isRecordOnlyListened
            this.onTrackSavedCallback = onTrackSaved
            this.onStreamReadFailedCallback = onStreamReadFailed
            this.onStreamInitFailedCallback = onStreamInitFailed
            this.onStreamMetaResolvedCallback = onStreamMetaResolved
            this.isStarted = true
            CoreLogger.i("LocalStreamProxy", "iOS LocalStreamProxy активирован (AVAssetResourceLoaderDelegate)")
        } finally {
            stateLock.unlock()
        }
    }

    actual fun stop() {
        val jobsToCancel: List<Job>
        stateLock.lock()
        try {
            isStarted = false
            repository = null
            isRecordOnlyListenedFunc = null
            onStreamReadFailedCallback = null
            onStreamInitFailedCallback = null
            onStreamMetaResolvedCallback = null
            jobsToCancel = activeDownloadJobs.values.toList()
            activeDownloadJobs.clear()
            recentMetaByKey.clear()
            preloadedMetaByKey.clear()
            CoreLogger.d("LocalStreamProxy", "iOS LocalStreamProxy остановлен")
        } finally {
            stateLock.unlock()
        }
        jobsToCancel.forEach { it.cancel() }
    }

    actual fun isRunning(): Boolean = isStarted && repository != null

    actual suspend fun preloadTrack(trackId: String, quality: String): String {
        val repo = repository ?: return ""
        return try {
            val meta = repo.getTrackStreamMeta(trackId, quality)
            val cleanTrackId = trackId.removePrefix("local:")
            val cacheKey = "$cleanTrackId:$quality"
            val now = currentTimeMillis()
            stateLock.lock()
            try {
                if (isStarted) {
                    preloadedMetaByKey.entries.removeAll { now - it.value.cachedAtMs > PRELOADED_META_TTL_MS }
                    if (preloadedMetaByKey.size >= MAX_PRELOADED_META_ENTRIES) {
                        preloadedMetaByKey.minByOrNull { it.value.cachedAtMs }?.key?.let { preloadedMetaByKey.remove(it) }
                    }
                    preloadedMetaByKey[cacheKey] = PreloadedMetaEntry(meta, now)
                }
            } finally {
                stateLock.unlock()
            }
            onStreamMetaResolvedCallback?.invoke(cleanTrackId, meta)
            val rawExt = meta.codec.substringBefore("-")
            val ext = if (rawExt.equals("aac", ignoreCase = true)) "m4a" else rawExt
            "yamusic-stream://stream/$cleanTrackId.$ext?quality=$quality"
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            ""
        }
    }

    private fun consumePreloadedMeta(trackId: String, quality: String): TrackStreamMeta? {
        val cleanTrackId = trackId.removePrefix("local:")
        val cacheKey = "$cleanTrackId:$quality"
        val now = currentTimeMillis()
        stateLock.lock()
        return try {
            val entry = preloadedMetaByKey.remove(cacheKey) ?: return null
            if (now - entry.cachedAtMs <= PRELOADED_META_TTL_MS) entry.meta else null
        } finally {
            stateLock.unlock()
        }
    }

    actual fun onTrackCompleted(trackId: String, quality: String) {
        if (isRecordToDiskFunc?.invoke() != true) return
        val cleanTrackId = trackId.removePrefix("local:")
        val pending = stateLock.let { lock ->
            lock.lock()
            try {
                recentMetaByKey["$cleanTrackId:$quality"]
                    ?: recentMetaByKey.entries.firstOrNull { it.key.startsWith("$cleanTrackId:") }?.value
            } finally {
                lock.unlock()
            }
        } ?: return
        triggerBackgroundSave(pending.meta, cleanTrackId, quality, pending.title, pending.artist)
    }

    actual suspend fun exportSessionAudio(trackId: String, quality: String): DownloadedTrackAudio? {
        val repo = repository ?: return null
        val cleanTrackId = trackId.removePrefix("local:")
        val pending = stateLock.let { lock ->
            lock.lock()
            try {
                recentMetaByKey["$cleanTrackId:$quality"]
                    ?: recentMetaByKey.entries.firstOrNull { it.key.startsWith("$cleanTrackId:") }?.value
            } finally {
                lock.unlock()
            }
        } ?: return null
        val meta = pending.meta
        val totalSize = meta.totalSizeBytes
        if (totalSize <= 0L || totalSize > MAX_EXPORT_AUDIO_BYTES) return null

        return withContext(DispatcherIO) {
            try {
                val result = ByteArray(totalSize.toInt())
                val chunkSize = 256 * 1024L
                var pos = 0L
                while (pos < totalSize) {
                    ensureActive()
                    val end = minOf(pos + chunkSize - 1L, totalSize - 1L)
                    val enc = repo.fetchEncryptedRange(meta.directUrl, pos, end)
                    val expectedLen = (end - pos + 1L).toInt()
                    if (enc.isEmpty()) return@withContext null
                    val dec = decryptAesCtrChunk(enc, meta.aesKey, pos)
                    val copyLen = minOf(dec.size, (totalSize - pos).toInt())
                    if (copyLen <= 0) return@withContext null
                    dec.copyInto(result, destinationOffset = pos.toInt(), startIndex = 0, endIndex = copyLen)
                    pos += copyLen
                    if (copyLen < expectedLen && pos < totalSize) return@withContext null
                }
                DownloadedTrackAudio(
                    result = result,
                    type = meta.codec,
                    bitrate = meta.bitrate,
                    loudnessDb = meta.loudnessDb,
                    isExternalOverride = meta.isExternalOverride,
                    isRemoteAudioFallback = meta.isRemoteAudioFallback,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                CoreLogger.w("LocalStreamProxy", "Ошибка экспорта сессии $cleanTrackId: ${e.message}")
                null
            }
        }
    }

    actual fun invalidateSession(trackId: String) {
        val prefix = "${trackId.removePrefix("local:")}:"
        stateLock.lock()
        try {
            recentMetaByKey.keys.filter { it.startsWith(prefix) }.forEach { recentMetaByKey.remove(it) }
            preloadedMetaByKey.keys.filter { it.startsWith(prefix) }.forEach { preloadedMetaByKey.remove(it) }
        } finally {
            stateLock.unlock()
        }
    }

    actual fun invalidateAllSessions() {
        stateLock.lock()
        try {
            recentMetaByKey.clear()
            preloadedMetaByKey.clear()
        } finally {
            stateLock.unlock()
        }
    }

    actual fun getStreamUrl(trackId: String, quality: String, title: String, artist: String): String {
        val cleanTrackId = trackId.removePrefix("local:")
        val ext = when {
            repository?.hasTrackOverride(cleanTrackId) == true -> "mp3"
            quality == "2" && !io.github.audiz.external.isExternalTrackId(cleanTrackId) -> "flac"
            else -> "m4a"
        }
        val encTitle = encodeQueryParam(title)
        val encArtist = encodeQueryParam(artist)
        return "yamusic-stream://stream/$cleanTrackId.$ext?quality=$quality&title=$encTitle&artist=$encArtist"
    }

    fun createResourceLoaderDelegate(
        trackId: String,
        quality: String,
        title: String,
        artist: String
    ): AudioResourceLoaderDelegate? {
        val repo = repository ?: return null
        val preloaded = consumePreloadedMeta(trackId, quality)
        return AudioResourceLoaderDelegate(
            repository = repo,
            trackId = trackId,
            quality = quality,
            onStreamReadFailed = { onStreamReadFailedCallback?.invoke(trackId) },
            onStreamInitFailed = { msg -> onStreamInitFailedCallback?.invoke(trackId, msg) },
            onMetaLoaded = { meta ->
                onStreamMetaResolvedCallback?.invoke(trackId, meta)
                val cleanTrackId = trackId.removePrefix("local:")
                stateLock.lock()
                try {
                    if (recentMetaByKey.size >= 8) recentMetaByKey.clear()
                    recentMetaByKey["$cleanTrackId:$quality"] = PendingSaveMeta(meta, title, artist)
                } finally {
                    stateLock.unlock()
                }
                if (isRecordToDiskFunc?.invoke() == true && isRecordOnlyListenedFunc?.invoke() != true) {
                    triggerBackgroundSave(meta, trackId, quality, title, artist)
                }
            },
            preloadedMeta = preloaded,
        )
    }

    private fun encodeQueryParam(param: String): String {
        return (param as platform.Foundation.NSString).stringByAddingPercentEncodingWithAllowedCharacters(
            NSCharacterSet.URLQueryAllowedCharacterSet
        ) ?: param
    }

    private fun triggerBackgroundSave(
        meta: TrackStreamMeta,
        trackId: String,
        quality: String,
        title: String,
        artist: String
    ) {
        val saveKey = "save:$trackId:$quality"
        val jobsToCancel = mutableListOf<Job>()
        stateLock.lock()
        try {
            if (activeDownloadJobs.containsKey(saveKey)) return
            val it = activeDownloadJobs.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key != saveKey) {
                    jobsToCancel.add(entry.value)
                    it.remove()
                }
            }
        } finally {
            stateLock.unlock()
        }
        jobsToCancel.forEach { it.cancel() }

        val job = proxyScope.launch {
            try {
                val storagePath = getMusicStoragePathFunc?.invoke() ?: return@launch
                val qualityFolder = when {
                    io.github.audiz.external.isSoundCloudTrackId(trackId) -> "SoundCloud"
                    io.github.audiz.external.isYouTubeTrackId(trackId) -> "YouTube"
                    quality == "2" -> "HQ"
                    else -> "LQ"
                }
                val basePath = "$storagePath/$qualityFolder"
                val rawExt = meta.codec.substringBefore("-")
                val ext = if (rawExt.equals("aac", ignoreCase = true)) "m4a" else rawExt
                val cleanArtist = artist.trim()
                val cleanTitle = title.trim()
                val fullFileName = sanitizeKeepSpaces(if (cleanArtist.isNotEmpty()) {
                    "$cleanArtist — $cleanTitle.$ext"
                } else {
                    "$cleanTitle.$ext"
                })

                val finalPath = "$basePath/$cleanArtist/$fullFileName"
                if (localFileExists(finalPath)) {
                    CoreLogger.d("LocalStreamProxy", "Трек уже сохранен на диске: $finalPath")
                    onTrackSavedCallback?.invoke(trackId, finalPath)
                    return@launch
                }
                val resolvedElsewhere = io.github.audiz.resolveLocalPath(finalPath)
                if (resolvedElsewhere != finalPath && localFileExists(resolvedElsewhere)) {
                    val isHqUpgrade = qualityFolder == "HQ" && !resolvedElsewhere.replace('\\', '/').contains("/HQ/", ignoreCase = true)
                    if (!isHqUpgrade) {
                        CoreLogger.d("LocalStreamProxy", "Дубликат пропущен: $resolvedElsewhere")
                        onTrackSavedCallback?.invoke(trackId, resolvedElsewhere)
                        return@launch
                    }
                }

                val repo = repository ?: return@launch
                val totalSize = meta.totalSizeBytes
                if (totalSize <= 0L) return@launch

                CoreLogger.i("LocalStreamProxy", "Старт фоновой загрузки трека: $fullFileName")
                val chunkSize = 512 * 1024L
                var pos = 0L

                val mutableData = NSMutableData.create(length = totalSize.toULong()) ?: return@launch

                while (pos < totalSize && isActive) {
                    val end = minOf(pos + chunkSize - 1L, totalSize - 1L)
                    val enc = repo.fetchEncryptedRange(meta.directUrl, pos, end)
                    val dec = decryptAesCtrChunk(enc, meta.aesKey, pos)

                    dec.usePinned { pinned ->
                        val chunkData = NSData.create(bytes = pinned.addressOf(0), length = dec.size.toULong())
                        mutableData.appendData(chunkData)
                    }
                    pos = end + 1L
                }

                if (isActive && mutableData.length.toLong() == totalSize) {
                    val bytes = ByteArray(totalSize.toInt())
                    bytes.usePinned { pinned ->
                        mutableData.getBytes(pinned.addressOf(0), length = totalSize.toULong())
                    }
                    saveTrackFile(basePath, cleanArtist, fullFileName, bytes)
                    CoreLogger.i("LocalStreamProxy", "Трек успешно сохранен на диск в фоне: $finalPath")
                    onTrackSavedCallback?.invoke(trackId, finalPath)
                }
            } catch (_: CancellationException) {
            } catch (e: Throwable) {
                CoreLogger.e("LocalStreamProxy", "Ошибка фонового сохранения трека: ${e.message}")
            } finally {
                stateLock.lock()
                try {
                    activeDownloadJobs.remove(saveKey)
                } finally {
                    stateLock.unlock()
                }
            }
        }
        stateLock.lock()
        try {
            if (isStarted) {
                activeDownloadJobs[saveKey] = job
            } else {
                job.cancel()
            }
        } finally {
            stateLock.unlock()
        }
    }
}
