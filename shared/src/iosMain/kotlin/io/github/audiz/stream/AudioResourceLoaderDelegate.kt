package io.github.audiz.stream

import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.decryptAesCtrChunk
import io.github.audiz.core.CoreLogger
import io.github.audiz.models.TrackStreamMeta
import kotlin.concurrent.Volatile
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.AVFoundation.*
import platform.Foundation.*
import platform.darwin.NSObject

@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class AudioResourceLoaderDelegate(
    private val repository: MusicRepository,
    private val trackId: String,
    private val quality: String,
    private val onStreamReadFailed: () -> Unit,
    private val onStreamInitFailed: ((String?) -> Unit)? = null,
    private val onMetaLoaded: ((TrackStreamMeta) -> Unit)? = null,
    private val preloadedMeta: TrackStreamMeta? = null,
) : NSObject(), AVAssetResourceLoaderDelegateProtocol {

    private val scope = CoroutineScope(DispatcherIO + SupervisorJob())
    private val jobsLock = NSLock()
    private val activeJobs = mutableMapOf<AVAssetResourceLoadingRequest, Job>()
    private val metaMutex = Mutex()
    @Volatile private var cachedMeta: TrackStreamMeta? = null
    @Volatile private var metaFetchFailed: Boolean = false
    @Volatile private var cancelled: Boolean = false

    private suspend fun getOrFetchMeta(): TrackStreamMeta? {
        cachedMeta?.let { return it }
        if (cancelled || metaFetchFailed) return null
        // Объединяем параллельные запросы AVFoundation (contentInfo + dataRequest) в один запрос метаданных.
        return metaMutex.withLock {
            cachedMeta?.let { return@withLock it }
            if (cancelled || metaFetchFailed) return@withLock null
            preloadedMeta?.let { preloaded ->
                cachedMeta = preloaded
                onMetaLoaded?.invoke(preloaded)
                return@withLock preloaded
            }
            try {
                val meta = repository.getTrackStreamMeta(trackId, quality)
                cachedMeta = meta
                if (meta != null && !cancelled) {
                    onMetaLoaded?.invoke(meta)
                }
                meta
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                if (!cancelled) {
                    metaFetchFailed = true
                    CoreLogger.e("ResourceLoader", "Ошибка получения метаданных трека $trackId: ${e.message}")
                    onStreamInitFailed?.invoke(e.message)
                }
                null
            }
        }
    }

    private fun getUTI(codec: String): String {
        val raw = codec.substringBefore("-").lowercase()
        return when (raw) {
            "aac", "m4a" -> "com.apple.m4a-audio"
            "flac" -> "org.xiph.flac"
            "mp3" -> "public.mp3"
            else -> "com.apple.m4a-audio"
        }
    }

    @kotlinx.cinterop.ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource: AVAssetResourceLoadingRequest
    ): Boolean {
        if (cancelled) return false
        val contentInfo = shouldWaitForLoadingOfRequestedResource.contentInformationRequest
        val dataRequest = shouldWaitForLoadingOfRequestedResource.dataRequest

        CoreLogger.d("ResourceLoader", "Запрос ресурса: contentInfo=${contentInfo != null}, dataRequest=${dataRequest != null} (offset=${dataRequest?.requestedOffset}, len=${dataRequest?.requestedLength})")

        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val meta = getOrFetchMeta() ?: run {
                    if (isActive && !cancelled) {
                        onStreamReadFailed()
                        shouldWaitForLoadingOfRequestedResource.finishLoadingWithError(
                            NSError.errorWithDomain("io.github.audiz.stream", -1, null)
                        )
                    }
                    return@launch
                }

                if (!isActive || cancelled) return@launch

                contentInfo?.let { info ->
                    info.contentType = getUTI(meta.codec)
                    info.contentLength = meta.totalSizeBytes
                    info.byteRangeAccessSupported = true
                    CoreLogger.d("ResourceLoader", "Отправлен contentInfo: totalSize=${meta.totalSizeBytes}, uti=${info.contentType}")
                }

                if (dataRequest != null) {
                    val totalSize = meta.totalSizeBytes
                    val reqOffset = dataRequest.requestedOffset
                    val reqLength = dataRequest.requestedLength

                    if (dataRequest.currentOffset >= totalSize) {
                        if (isActive && !cancelled) {
                            shouldWaitForLoadingOfRequestedResource.finishLoading()
                        }
                        return@launch
                    }

                    val targetEnd = if (dataRequest.requestsAllDataToEndOfResource) {
                        totalSize - 1L
                    } else {
                        minOf(reqOffset + reqLength - 1L, totalSize - 1L)
                    }

                    var pos = dataRequest.currentOffset
                    val chunkSize = 256 * 1024L

                    while (pos <= targetEnd && isActive && !cancelled) {
                        val chunkEnd = minOf(pos + chunkSize - 1L, targetEnd)
                        val enc = try {
                            repository.fetchEncryptedRange(meta.directUrl, pos, chunkEnd).also {
                                check(it.isNotEmpty()) { "Пустой ответ при загрузке аудио" }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (isActive && !cancelled) onStreamReadFailed()
                            throw e
                        }
                        if (!isActive || cancelled) return@launch
                        val dec = decryptAesCtrChunk(enc, meta.aesKey, pos)

                        dec.usePinned { pinned ->
                            val nsData = NSData.create(bytes = pinned.addressOf(0), length = dec.size.toULong())
                            dataRequest.respondWithData(nsData)
                        }

                        pos = chunkEnd + 1L
                    }

                    if (isActive && !cancelled) {
                        shouldWaitForLoadingOfRequestedResource.finishLoading()
                    }
                } else if (isActive && !cancelled) {
                    shouldWaitForLoadingOfRequestedResource.finishLoading()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!cancelled) {
                    CoreLogger.e("ResourceLoader", "Ошибка обработки loadingRequest: ${e.message}")
                    runCatching {
                        shouldWaitForLoadingOfRequestedResource.finishLoadingWithError(
                            NSError.errorWithDomain("io.github.audiz.stream", -2, null)
                        )
                    }
                }
            } finally {
                jobsLock.lock()
                try {
                    activeJobs.remove(shouldWaitForLoadingOfRequestedResource)
                } finally {
                    jobsLock.unlock()
                }
            }
        }

        jobsLock.lock()
        val shouldStart = try {
            if (cancelled) {
                false
            } else {
                activeJobs[shouldWaitForLoadingOfRequestedResource] = job
                true
            }
        } finally {
            jobsLock.unlock()
        }
        if (shouldStart) {
            job.start()
            return true
        }
        job.cancel()
        return false
    }

    @kotlinx.cinterop.ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        didCancelLoadingRequest: AVAssetResourceLoadingRequest
    ) {
        CoreLogger.d("ResourceLoader", "Отмена запроса AVFoundation: offset=${didCancelLoadingRequest.dataRequest?.requestedOffset}")
        jobsLock.lock()
        val job = try {
            activeJobs.remove(didCancelLoadingRequest)
        } finally {
            jobsLock.unlock()
        }
        job?.cancel()
    }

    fun cancelAll() {
        cancelled = true
        val jobsToCancel: List<Job>
        jobsLock.lock()
        try {
            jobsToCancel = activeJobs.values.toList()
            activeJobs.clear()
        } finally {
            jobsLock.unlock()
        }
        jobsToCancel.forEach { it.cancel() }
        scope.cancel()
    }
}
