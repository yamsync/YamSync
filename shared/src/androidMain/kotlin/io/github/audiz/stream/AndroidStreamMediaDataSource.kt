package io.github.audiz.stream

import android.media.MediaDataSource
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.decryptAesCtrChunk
import io.github.audiz.models.TrackStreamMeta
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import io.github.audiz.util.AppLogger

/**
 * 🎵 Нативный Android MediaDataSource для потокового воспроизведения аудио чанками.
 *
 * Преимущества:
 * - Прямое взаимодействие с MediaPlayer без локального HTTP-сервера
 * - Мгновенный запуск воспроизведения по мере готовности первого чанка (256 КБ)
 * - Экономия мобильного трафика: при быстром перелистывании треков загружаются
 *   только фактически запрошенные плером байты, а не весь файл целиком
 * - Поддержка произвольной перемотки (seek) без ожидания выкачивания всего трека
 */
class AndroidStreamMediaDataSource(
    private val repository: MusicRepository,
    private val trackId: String,
    private val quality: String,
    private val onStreamReadFailed: () -> Unit,
    private val onMetaLoaded: ((TrackStreamMeta) -> Unit)? = null
) : MediaDataSource() {

    private val isClosed = AtomicBoolean(false)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var meta: TrackStreamMeta? = null
    private val metaLock = Any()

    private val chunkSize = 256 * 1024L
    private val chunkCache = ConcurrentHashMap<Long, ByteArray>()
    private val prefetchJobs = ConcurrentHashMap<Long, Job>()

    private fun getOrFetchMeta(): TrackStreamMeta? {
        meta?.let { return it }
        if (isClosed.get()) return null

        synchronized(metaLock) {
            meta?.let { return it }
            if (isClosed.get()) return null

            return try {
                runBlocking(Dispatchers.IO) {
                    val fetched = repository.getTrackStreamMeta(trackId, quality)
                    meta = fetched
                    onMetaLoaded?.invoke(fetched)
                    fetched
                }
            } catch (e: Exception) {
                AppLogger.e("AndroidStreamMediaDataSource", "Ошибка получения метаданных для $trackId: ${e.message}", e)
                null
            }
        }
    }

    override fun getSize(): Long {
        if (isClosed.get()) return -1L
        return try {
            val m = getOrFetchMeta() ?: return -1L
            m.totalSizeBytes
        } catch (e: IOException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("AndroidStreamMediaDataSource", "Ошибка getSize: ${t.message}", t)
            -1L
        }
    }

    override fun readAt(position: Long, buffer: ByteArray?, offset: Int, size: Int): Int {
        if (isClosed.get() || buffer == null) return -1
        if (size <= 0 || position < 0L || offset < 0 || offset >= buffer.size) return 0

        return try {
            val m = getOrFetchMeta() ?: return -1
            val totalSize = m.totalSizeBytes
            if (totalSize <= 0L || position >= totalSize) return -1

            val bytesToRead = minOf(size.toLong(), totalSize - position).toInt()
            if (bytesToRead <= 0) return 0

            var totalCopied = 0
            var currentPos = position
            var currentOffset = offset
            var remaining = bytesToRead

            while (remaining > 0 && !isClosed.get()) {
                val chunkIndex = currentPos / chunkSize
                val offsetInChunk = (currentPos % chunkSize).toInt()
                val chunkData = getOrFetchChunk(m, chunkIndex)
                if (chunkData == null || chunkData.size <= offsetInChunk) {
                    if (!isClosed.get()) onStreamReadFailed()
                    break
                }

                val available = chunkData.size - offsetInChunk

                val maxBufferCanHold = buffer.size - currentOffset
                if (maxBufferCanHold <= 0) break

                val toCopy = minOf(remaining, minOf(available, maxBufferCanHold))
                if (toCopy <= 0) break

                System.arraycopy(chunkData, offsetInChunk, buffer, currentOffset, toCopy)

                totalCopied += toCopy
                currentPos += toCopy
                currentOffset += toCopy
                remaining -= toCopy

                val nextChunkIndex = chunkIndex + 1L
                val nextStart = nextChunkIndex * chunkSize
                if (nextStart < totalSize && !chunkCache.containsKey(nextChunkIndex) && !prefetchJobs.containsKey(nextChunkIndex)) {
                    prefetchNextChunk(m, nextChunkIndex)
                }
            }

            if (totalCopied > 0) totalCopied else -1
        } catch (e: IOException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("AndroidStreamMediaDataSource", "Ошибка readAt (pos=$position, size=$size): ${t.message}", t)
            -1
        }
    }

    private fun getOrFetchChunk(m: TrackStreamMeta, chunkIndex: Long): ByteArray? {
        chunkCache[chunkIndex]?.let { return it }
        if (isClosed.get()) return null

        val activeJob = prefetchJobs[chunkIndex]
        if (activeJob != null && activeJob.isActive) {
            try {
                runBlocking(Dispatchers.IO) {
                    activeJob.join()
                }
            } catch (_: Exception) {}
            chunkCache[chunkIndex]?.let { return it }
        }

        if (isClosed.get()) return null

        return synchronized(this) {
            chunkCache[chunkIndex]?.let { return it }
            if (isClosed.get()) return null

            try {
                runBlocking(Dispatchers.IO) {
                    val startByte = chunkIndex * chunkSize
                    val endByte = minOf(startByte + chunkSize - 1L, m.totalSizeBytes - 1L)
                    val enc = repository.fetchEncryptedRange(m.directUrl, startByte, endByte)
                    val dec = decryptAesCtrChunk(enc, m.aesKey, startByte)
                    chunkCache[chunkIndex] = dec
                    dec
                }
            } catch (e: Exception) {
                if (!isClosed.get()) {
                    AppLogger.e("AndroidStreamMediaDataSource", "Ошибка загрузки чанка $chunkIndex: ${e.message}", e)
                }
                null
            }
        }
    }

    private fun prefetchNextChunk(m: TrackStreamMeta, chunkIndex: Long) {
        if (isClosed.get()) return
        val job = scope.launch {
            try {
                val startByte = chunkIndex * chunkSize
                val endByte = minOf(startByte + chunkSize - 1L, m.totalSizeBytes - 1L)
                val enc = repository.fetchEncryptedRange(m.directUrl, startByte, endByte)
                if (isActive && !isClosed.get()) {
                    val dec = decryptAesCtrChunk(enc, m.aesKey, startByte)
                    chunkCache[chunkIndex] = dec
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                prefetchJobs.remove(chunkIndex)
            }
        }
        prefetchJobs[chunkIndex] = job
    }

    override fun close() {
        if (isClosed.compareAndSet(false, true)) {
            scope.cancel()
            prefetchJobs.values.forEach { it.cancel() }
            prefetchJobs.clear()
            chunkCache.clear()
        }
    }
}
