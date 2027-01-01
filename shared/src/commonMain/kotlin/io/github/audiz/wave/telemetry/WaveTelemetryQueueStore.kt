package io.github.audiz.wave.telemetry

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.core.BuildInfo
import io.github.audiz.currentTimeMillis
import io.github.audiz.deleteRegularFile
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.getPlatform
import io.github.audiz.localTimezoneOffsetMs
import io.github.audiz.readTextFile
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.XxHash64
import io.github.audiz.wave.microai.generateRandomHex128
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
import kotlin.math.roundToInt

@Serializable
internal data class WaveTelemetryQueuedSession(
    val sid: String,
    val localDay: Long,
    val dayBucket: Int,
    val weekend: Boolean,
    val basisEpoch: Int = 0,
    val weightsEpoch: Int = 0,
    val modelVer: Int = 0,
    val libraryBucket: Int? = null,
    val sourceMask: Int? = null,
    val events: List<WaveTelemetryEventDto> = emptyList(),
    val impressions: List<WaveTelemetryImpressionDto> = emptyList(),
)

@Serializable
internal data class WaveTelemetryQueueFile(
    val version: Int = 1,
    val activeSid: String = "",
    val activeLocalDay: Long = 0L,
    val activeDayBucket: Int = 0,
    val activeWeekend: Boolean = false,
    val activeBasisEpoch: Int = 0,
    val activeWeightsEpoch: Int = 0,
    val activeNextSeq: Int = 0,
    val activeLastEventAtMs: Long = 0L,
    val lastModelDeltaSentAtMs: Long = 0L,
    val redirectBaseUrl: String = "",
    val sessions: List<WaveTelemetryQueuedSession> = emptyList(),
)

internal data class WaveTelemetryBatchLease(
    val sid: String,
    val eventSeqs: Set<Int>,
    val batch: WaveTelemetryBatchRequest,
    val includesModelDelta: Boolean,
)

internal class WaveTelemetryQueueStore(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val isOptInEnabled: () -> Boolean,
    private val getArtistVectorMap: () -> ArtistVectorMap? = { null },
    private val platformNameProvider: () -> String = { getPlatform().name },
    private val appVersionProvider: () -> String = { BuildInfo.APP_VERSION },
    private val libraryBucketProvider: () -> Int? = { null },
    private val sourceMaskProvider: () -> Int? = { null },
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val deleteStorage: (String) -> Boolean = ::deleteRegularFile,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val tzOffsetMs: () -> Long = ::localTimezoneOffsetMs,
    private val generateSid: () -> String = ::generateRandomHex128,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val onEventRecorded: ((queuedEventsCount: Int) -> Unit)? = null,
) {
    private class MutableSession(
        val sid: String,
        val localDay: Long,
        val dayBucket: Int,
        val weekend: Boolean,
        var basisEpoch: Int,
        var weightsEpoch: Int,
        var modelVer: Int,
        var libraryBucket: Int? = null,
        var sourceMask: Int? = null,
        val events: ArrayDeque<WaveTelemetryEventDto> = ArrayDeque(),
        val impressions: ArrayDeque<WaveTelemetryImpressionDto> = ArrayDeque(),
    ) {
        fun toSerializable(): WaveTelemetryQueuedSession = WaveTelemetryQueuedSession(
            sid = sid,
            localDay = localDay,
            dayBucket = dayBucket,
            weekend = weekend,
            basisEpoch = basisEpoch,
            weightsEpoch = weightsEpoch,
            modelVer = modelVer,
            libraryBucket = libraryBucket,
            sourceMask = sourceMask,
            events = events.toList(),
            impressions = impressions.toList(),
        )
    }

    private val lock = Any()
    private val ioMutex = Mutex()
    private val loadedSignal = CompletableDeferred<Unit>()
    private val pendingSaves = Channel<Unit>(Channel.CONFLATED)

    private val sessions = ArrayDeque<MutableSession>()
    private var activeSid: String = ""
    private var activeLocalDay: Long = 0L
    private var activeDayBucket: Int = 0
    private var activeWeekend: Boolean = false
    private var activeBasisEpoch: Int = 0
    private var activeWeightsEpoch: Int = 0
    private var activeNextSeq: Int = 0
    private var activeLastEventAtMs: Long = 0L
    private var lastModelDeltaSentAtMs: Long = 0L
    private var redirectBaseUrl: String = ""
    private var loadedFromPath: String? = null
    private var writerStarted: Boolean = false
    private var clearGeneration: Long = 0L

    var queuedEventsCount by mutableIntStateOf(0)
        private set

    fun preload() {
        startWriterIfNeeded()
        scope.launch(DispatcherIO) {
            loadIfNeeded()
        }
    }

    suspend fun awaitLoaded() {
        loadIfNeeded()
        loadedSignal.await()
    }

    fun startNewSession() {
        synchronized(lock) {
            activeSid = ""
            activeLocalDay = 0L
            activeNextSeq = 0
            activeLastEventAtMs = 0L
        }
    }

    fun currentRedirectBaseUrl(): String = synchronized(lock) { redirectBaseUrl }

    fun setRedirectBaseUrl(url: String) {
        val clean = url.trim().trimEnd('/')
        if (clean.isEmpty()) return
        val changed = synchronized(lock) {
            if (redirectBaseUrl == clean) {
                false
            } else {
                redirectBaseUrl = clean
                true
            }
        }
        if (changed && isOptInEnabled()) {
            startWriterIfNeeded()
            pendingSaves.trySend(Unit)
        }
    }

    fun recordOutcome(input: WaveTelemetryOutcomeInput): Boolean {
        if (!isOptInEnabled()) return false
        if (!WaveTelemetrySchema.isAllowedMode(input.mode)) return false
        if (!WaveTelemetrySchema.isAllowedSource(input.source)) return false
        if (!WaveTelemetrySchema.isAllowedPhase(input.phase)) return false
        if (!WaveTelemetrySchema.isAllowedEndReason(input.endReason)) return false
        if (!WaveTelemetrySchema.isAllowedVerdict(input.verdict)) return false
        if (input.durationMs !in WaveTelemetrySchema.MIN_DURATION_MS..WaveTelemetrySchema.MAX_DURATION_MS) return false

        val track = input.track
        val ymTid = WaveTelemetrySchema.parseStrictYandexTrackId(track.id)
            ?: WaveTelemetrySchema.parseStrictYandexTrackId(track.realId)
        val ytVid = WaveTelemetrySchema.sanitizeYtVideoId(
            extractYouTubeVideoId(track.id) ?: track.realId?.let(::extractYouTubeVideoId),
        )
        val primaryArtistRaw = track.artists.firstOrNull()?.name?.trim().orEmpty()
        val vectorMap = getArtistVectorMap()
        val artistSlot = if (vectorMap != null) {
            vectorMap.resolveTrackSlots(track.artists, primaryArtistRaw)?.primarySlot ?: -1
        } else {
            -1
        }
        if (track.id.startsWith("local:") && ymTid == null && ytVid == null && artistSlot < 0) {
            return false
        }

        val ymAid = track.artists.firstOrNull()?.id?.takeIf { it in 1L..Int.MAX_VALUE }?.toInt()
            ?: if (vectorMap != null && artistSlot >= 0) {
                vectorMap.ymArtistId(artistSlot).takeIf { it in 1L..Int.MAX_VALUE }?.toInt()
            } else {
                null
            }
        val canonArtist = if (vectorMap != null && artistSlot >= 0) {
            ArtistNameNormalizer.normalizeArtistMatchKey(vectorMap.displayName(artistSlot))
        } else {
            ArtistNameNormalizer.normalizeArtistMatchKey(primaryArtistRaw)
        }
        val artH64 = canonArtist.takeIf { it.isNotEmpty() }?.let { XxHash64.hashUtf8(it, 0L) }
        val normTitle = ArtistNameNormalizer.normalizeArtistMatchKey(track.title)
        val songH64 = if (canonArtist.isNotEmpty() && normTitle.isNotEmpty()) {
            XxHash64.hashUtf8("$canonArtist::$normTitle", 0L).toULong()
        } else {
            null
        }
        if (ymTid == null && ytVid == null && ymAid == null && artH64 == null) {
            return false
        }

        val shiftQ = if (input.shiftRatio.isFinite()) {
            (input.shiftRatio.coerceIn(0f, 1f) * 100f).roundToInt().coerceIn(0, 100)
        } else {
            0
        }
        val listenedMs = input.listenedMs.coerceIn(0L, input.durationMs * 3L)
        var flags = 0
        if (input.liked) flags = flags or WaveTelemetrySchema.FLAG_LIKED
        if (input.disliked) flags = flags or WaveTelemetrySchema.FLAG_DISLIKED
        if (input.notInMood) flags = flags or WaveTelemetrySchema.FLAG_NOT_IN_MOOD
        if (input.isForeground) flags = flags or WaveTelemetrySchema.FLAG_IS_FOREGROUND
        if (input.likedBefore) flags = flags or WaveTelemetrySchema.FLAG_LIKED_BEFORE
        if (input.softLikedBefore) flags = flags or WaveTelemetrySchema.FLAG_SOFT_LIKED_BEFORE
        if (input.activeAnchorArtist) flags = flags or WaveTelemetrySchema.FLAG_ACTIVE_ANCHOR_ARTIST
        if (input.skippedBeforeAudio) flags = flags or WaveTelemetrySchema.FLAG_SKIP_BEFORE_AUDIO

        val sanitizedAudio = WaveTelemetrySchema.encodeAudioVector(input.audioFeatures)
        val sanitizedReason = WaveTelemetrySchema.sanitizeReason(input.reasonCode)
        val resolvedLibBucket = libraryBucketProvider()?.coerceIn(0, 4)
        val resolvedSrcMask = sourceMaskProvider()?.and(0x07)

        val now = nowMs()
        val tzOffset = tzOffsetMs()
        val localDay = floorDiv(now + tzOffset, DAY_MS)
        val timeCtx = LocalTimeContext.fromEpochMs(now, tzOffset)
        val resolvedBasisEpoch = input.basisEpoch.takeIf { it > 0 } ?: (vectorMap?.basisEpoch ?: 0)
        val resolvedModelVer = input.modelVer.takeIf { it > 0 } ?: (vectorMap?.version ?: 0)

        val totalAfter = synchronized(lock) {
            if (!isOptInEnabled()) return@synchronized -1
            val epochChanged = activeSid.isNotEmpty() && (
                (resolvedBasisEpoch > 0 && activeBasisEpoch > 0 && resolvedBasisEpoch != activeBasisEpoch) ||
                    (input.weightsEpoch > 0 && activeWeightsEpoch > 0 && input.weightsEpoch != activeWeightsEpoch)
                )
            val idleExpired = activeLastEventAtMs > 0L && (now - activeLastEventAtMs) > MAX_SESSION_IDLE_MS
            if (activeSid.isEmpty() ||
                activeLocalDay != localDay ||
                activeNextSeq >= WaveTelemetrySchema.MAX_EVENTS_PER_SESSION ||
                epochChanged ||
                idleExpired
            ) {
                activeSid = generateSid()
                activeLocalDay = localDay
                activeDayBucket = timeCtx.dayBucket
                activeWeekend = timeCtx.isWeekend
                activeBasisEpoch = resolvedBasisEpoch
                activeWeightsEpoch = input.weightsEpoch
                activeNextSeq = 0
                activeLastEventAtMs = 0L
            } else {
                if (activeBasisEpoch == 0 && resolvedBasisEpoch > 0) activeBasisEpoch = resolvedBasisEpoch
                if (activeWeightsEpoch == 0 && input.weightsEpoch > 0) activeWeightsEpoch = input.weightsEpoch
            }

            val seq = activeNextSeq
            val dtSec = if (activeLastEventAtMs > 0L) {
                ((now - activeLastEventAtMs).coerceAtLeast(0L) / 1_000L)
                    .toInt()
                    .coerceIn(0, WaveTelemetrySchema.MAX_DELTA_SEC)
            } else {
                0
            }

            val eventDto = WaveTelemetryEventDto(
                seq = seq,
                dt = dtSec,
                ymTid = ymTid,
                ytVid = ytVid,
                ymAid = ymAid,
                artH64 = artH64,
                songH64 = songH64,
                mode = input.mode,
                src = input.source,
                phase = input.phase,
                shiftQ = shiftQ,
                reason = sanitizedReason,
                ms = listenedMs,
                durMs = input.durationMs,
                end = input.endReason,
                verdict = input.verdict,
                flags = flags,
                sb = input.seekBack.coerceIn(0, WaveTelemetrySchema.MAX_INTERACTION_COUNT),
                sf = input.seekForward.coerceIn(0, WaveTelemetrySchema.MAX_INTERACTION_COUNT),
                rep = input.replays.coerceIn(0, WaveTelemetrySchema.MAX_INTERACTION_COUNT),
                audio = sanitizedAudio,
                vtag = input.itemVerifyToken,
            )

            val impressionDto = buildImpressionDto(seq, input)

            val session = sessions.lastOrNull { it.sid == activeSid } ?: MutableSession(
                sid = activeSid,
                localDay = activeLocalDay,
                dayBucket = activeDayBucket,
                weekend = activeWeekend,
                basisEpoch = activeBasisEpoch,
                weightsEpoch = activeWeightsEpoch,
                modelVer = resolvedModelVer,
                libraryBucket = resolvedLibBucket,
                sourceMask = resolvedSrcMask,
            ).also { sessions.addLast(it) }
            if (resolvedModelVer > 0) {
                session.modelVer = resolvedModelVer
            }
            if (resolvedLibBucket != null) {
                session.libraryBucket = resolvedLibBucket
            }
            if (resolvedSrcMask != null) {
                session.sourceMask = resolvedSrcMask
            }
            session.events.addLast(eventDto)
            if (impressionDto != null) {
                session.impressions.addLast(impressionDto)
            }
            activeNextSeq = seq + 1
            activeLastEventAtMs = now

            trimToMaxEventsLocked(MAX_QUEUED_EVENTS)
            val count = countTotalEventsLocked()
            queuedEventsCount = count
            count
        }
        if (totalAfter < 0) return false

        startWriterIfNeeded()
        pendingSaves.trySend(Unit)
        onEventRecorded?.invoke(totalAfter)
        return true
    }

    fun peekNextBatch(
        maxEvents: Int = WaveTelemetrySchema.MAX_EVENTS_PER_BATCH,
        modelDeltaInput: WaveTelemetryModelDeltaInput? = null,
    ): WaveTelemetryBatchLease? {
        if (!isOptInEnabled()) return null
        val boundedMax = maxEvents.coerceIn(1, WaveTelemetrySchema.MAX_EVENTS_PER_BATCH)
        val plat = WaveTelemetrySchema.normalizePlatform(platformNameProvider())
        val appVer = WaveTelemetrySchema.normalizeAppVersion(appVersionProvider())
        val now = nowMs()
        return synchronized(lock) {
            val session = sessions.firstOrNull { it.events.isNotEmpty() } ?: return@synchronized null
            val pickedEvents = session.events.take(boundedMax)
            val seqSet = pickedEvents.mapTo(HashSet(pickedEvents.size * 2)) { it.seq }
            val pickedImpressions = session.impressions.filter { it.seq in seqSet }
            val deltaDue = lastModelDeltaSentAtMs <= 0L || (now - lastModelDeltaSentAtMs >= MODEL_DELTA_INTERVAL_MS)
            val modelDelta = if (deltaDue) {
                WaveTelemetrySchema.sanitizeModelDelta(modelDeltaInput, session.weightsEpoch)
            } else {
                null
            }
            val batch = WaveTelemetryBatchRequest(
                v = WaveTelemetrySchema.VERSION,
                plat = plat,
                appVer = appVer,
                basisEpoch = session.basisEpoch,
                weightsEpoch = session.weightsEpoch,
                modelVer = session.modelVer,
                sid = session.sid,
                dayBucket = session.dayBucket,
                weekend = session.weekend,
                libraryBucket = session.libraryBucket,
                sourceMask = session.sourceMask,
                events = pickedEvents,
                impressions = pickedImpressions,
                modelDelta = modelDelta,
            )
            WaveTelemetryBatchLease(
                sid = session.sid,
                eventSeqs = seqSet,
                batch = batch,
                includesModelDelta = modelDelta != null,
            )
        }
    }

    fun acknowledgeBatch(
        lease: WaveTelemetryBatchLease,
        markModelDeltaSent: Boolean = lease.includesModelDelta,
    ) {
        val now = nowMs()
        var changed = false
        synchronized(lock) {
            val idx = sessions.indexOfFirst { it.sid == lease.sid }
            if (idx >= 0) {
                val session = sessions[idx]
                val beforeSize = session.events.size
                removeMatchingSeqs(session.events, lease.eventSeqs) { it.seq }
                removeMatchingSeqs(session.impressions, lease.eventSeqs) { it.seq }
                if (session.events.size != beforeSize) {
                    changed = true
                }
                if (session.events.isEmpty()) {
                    sessions.removeAt(idx)
                }
            }
            if (markModelDeltaSent) {
                lastModelDeltaSentAtMs = now
                changed = true
            }
            queuedEventsCount = countTotalEventsLocked()
        }
        if (changed && isOptInEnabled()) {
            startWriterIfNeeded()
            pendingSaves.trySend(Unit)
        }
    }

    fun buildPreview(
        basisEpoch: Int,
        weightsEpoch: Int,
        modelVer: Int,
        modelDelta: WaveTelemetryModelDeltaInput? = null,
    ): WaveTelemetryPreview {
        val liveLease = peekNextBatchForPreview(modelDelta)
        if (liveLease != null) {
            return WaveTelemetryPreview(
                json = WaveTelemetrySchema.formatBatchForPreview(liveLease.batch),
                isLiveQueueData = true,
                queuedEventsCount = synchronized(lock) { countTotalEventsLocked() },
            )
        }
        val synthetic = WaveTelemetrySchema.buildSyntheticExampleBatch(
            platformName = platformNameProvider(),
            appVersion = appVersionProvider(),
            basisEpoch = basisEpoch,
            weightsEpoch = weightsEpoch,
            modelVer = modelVer,
        )
        return WaveTelemetryPreview(
            json = WaveTelemetrySchema.formatBatchForPreview(synthetic),
            isLiveQueueData = false,
            queuedEventsCount = 0,
        )
    }

    fun clearImmediately() {
        resetMemoryState()
        scope.launch(DispatcherIO) {
            deletePersistedFile()
        }
    }

    internal suspend fun clearImmediatelyAndAwait() {
        resetMemoryState()
        deletePersistedFile()
    }

    internal suspend fun flushNowForTest() {
        loadIfNeeded()
        saveNow()
    }

    fun close() {
        pendingSaves.close()
    }

    private fun peekNextBatchForPreview(
        modelDeltaInput: WaveTelemetryModelDeltaInput?,
    ): WaveTelemetryBatchLease? {
        val plat = WaveTelemetrySchema.normalizePlatform(platformNameProvider())
        val appVer = WaveTelemetrySchema.normalizeAppVersion(appVersionProvider())
        val now = nowMs()
        return synchronized(lock) {
            val session = sessions.firstOrNull { it.events.isNotEmpty() } ?: return@synchronized null
            val pickedEvents = session.events.take(WaveTelemetrySchema.MAX_EVENTS_PER_BATCH)
            val seqSet = pickedEvents.mapTo(HashSet(pickedEvents.size * 2)) { it.seq }
            val pickedImpressions = session.impressions.filter { it.seq in seqSet }
            val deltaDue = lastModelDeltaSentAtMs <= 0L || (now - lastModelDeltaSentAtMs >= MODEL_DELTA_INTERVAL_MS)
            val modelDelta = if (deltaDue) {
                WaveTelemetrySchema.sanitizeModelDelta(modelDeltaInput, session.weightsEpoch)
            } else {
                null
            }
            WaveTelemetryBatchLease(
                sid = session.sid,
                eventSeqs = seqSet,
                batch = WaveTelemetryBatchRequest(
                    v = WaveTelemetrySchema.VERSION,
                    plat = plat,
                    appVer = appVer,
                    basisEpoch = session.basisEpoch,
                    weightsEpoch = session.weightsEpoch,
                    modelVer = session.modelVer,
                    sid = session.sid,
                    dayBucket = session.dayBucket,
                    weekend = session.weekend,
                    libraryBucket = session.libraryBucket,
                    sourceMask = session.sourceMask,
                    events = pickedEvents,
                    impressions = pickedImpressions,
                    modelDelta = modelDelta,
                ),
                includesModelDelta = modelDelta != null,
            )
        }
    }

    private fun resetMemoryState() {
        synchronized(lock) {
            clearGeneration++
            sessions.clear()
            activeSid = ""
            activeLocalDay = 0L
            activeDayBucket = 0
            activeWeekend = false
            activeBasisEpoch = 0
            activeWeightsEpoch = 0
            activeNextSeq = 0
            activeLastEventAtMs = 0L
            lastModelDeltaSentAtMs = 0L
            redirectBaseUrl = ""
            queuedEventsCount = 0
        }
    }

    private suspend fun deletePersistedFile() = ioMutex.withLock {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) {
            loadedSignal.complete(Unit)
            return@withLock
        }
        val filePath = storagePath(basePath)
        try {
            withContext(DispatcherIO) { deleteStorage(filePath) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось удалить $filePath: ${e.message}")
        } finally {
            synchronized(lock) {
                loadedFromPath = filePath
            }
            loadedSignal.complete(Unit)
        }
    }

    private fun buildImpressionDto(seq: Int, input: WaveTelemetryOutcomeInput): WaveTelemetryImpressionDto? {
        val rawFeatures = input.frozenFeatures ?: return null
        if (rawFeatures.size != WaveTelemetrySchema.FEATURE_DIM) return null
        val rawPrior = input.priorScore ?: return null
        val rawPersonal = input.personalOffset ?: return null
        val prior = WaveTelemetrySchema.round4Finite(rawPrior, -25f, 25f) ?: return null
        val personal = WaveTelemetrySchema.round4Finite(rawPersonal, -25f, 25f) ?: return null
        val prop = WaveTelemetrySchema.round4Finite(input.propensity, 0.0001f, 1.0f) ?: return null
        val features = ArrayList<Float>(WaveTelemetrySchema.FEATURE_DIM)
        for (v in rawFeatures) {
            val rounded = WaveTelemetrySchema.round4Finite(v, -10f, 10f) ?: return null
            features.add(rounded)
        }
        val acAdj = input.acousticOffset?.let { WaveTelemetrySchema.round4Finite(it, -0.5f, 0.5f) }
        val abExp = input.experimentName?.trim()?.takeIf { it.isNotEmpty() }
        val abArm = if (abExp != null) input.experimentArm?.trim()?.takeIf { it.isNotEmpty() } else null
        return WaveTelemetryImpressionDto(
            seq = seq,
            x = features,
            priorLogit = prior,
            personalAdj = personal,
            prop = prop,
            exp = input.explored,
            qpos = input.queuePos.coerceIn(0, WaveTelemetrySchema.MAX_QUEUE_POS),
            acAdj = acAdj,
            abExp = abExp,
            abArm = abArm,
        )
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
                loadIfNeeded()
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
        val genBefore = synchronized(lock) {
            if (loadedFromPath == filePath) {
                loadedSignal.complete(Unit)
                return
            }
            clearGeneration
        }
        if (!isOptInEnabled()) {
            try {
                withContext(DispatcherIO) { deleteStorage(filePath) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
            synchronized(lock) {
                loadedFromPath = filePath
            }
            loadedSignal.complete(Unit)
            return
        }
        try {
            val raw = withContext(DispatcherIO) { readStorage(filePath) }
            if (!raw.isNullOrBlank()) {
                val parsed = WaveTelemetrySchema.wireJson.decodeFromString(WaveTelemetryQueueFile.serializer(), raw)
                synchronized(lock) {
                    if (clearGeneration != genBefore || !isOptInEnabled()) {
                        loadedFromPath = filePath
                        return@synchronized
                    }
                    val existingInMemory = sessions.toList()
                    sessions.clear()
                    val loadedSids = HashSet<String>(parsed.sessions.size * 2)
                    for (s in parsed.sessions) {
                        if (s.sid.isBlank() || s.events.isEmpty()) continue
                        loadedSids.add(s.sid)
                        val m = MutableSession(
                            sid = s.sid,
                            localDay = s.localDay,
                            dayBucket = s.dayBucket,
                            weekend = s.weekend,
                            basisEpoch = s.basisEpoch,
                            weightsEpoch = s.weightsEpoch,
                            modelVer = s.modelVer,
                            libraryBucket = s.libraryBucket,
                            sourceMask = s.sourceMask,
                        )
                        s.events.forEach(m.events::addLast)
                        s.impressions.forEach(m.impressions::addLast)
                        sessions.addLast(m)
                    }
                    for (mem in existingInMemory) {
                        if (mem.sid !in loadedSids && mem.events.isNotEmpty()) {
                            sessions.addLast(mem)
                        }
                    }
                    if (lastModelDeltaSentAtMs == 0L && parsed.lastModelDeltaSentAtMs > 0L) {
                        lastModelDeltaSentAtMs = parsed.lastModelDeltaSentAtMs
                    }
                    if (redirectBaseUrl.isEmpty() && parsed.redirectBaseUrl.isNotBlank()) {
                        redirectBaseUrl = parsed.redirectBaseUrl
                    }
                    trimToMaxEventsLocked(MAX_QUEUED_EVENTS)
                    queuedEventsCount = countTotalEventsLocked()
                    loadedFromPath = filePath
                }
            } else {
                synchronized(lock) {
                    loadedFromPath = filePath
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось загрузить $filePath: ${e.message}")
            synchronized(lock) {
                loadedFromPath = filePath
            }
        } finally {
            loadedSignal.complete(Unit)
        }
    }

    private suspend fun saveNow() = ioMutex.withLock {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return@withLock
        loadIfNeededHoldingIoMutex()
        if (!isOptInEnabled()) return@withLock
        val filePath = storagePath(basePath)
        val (gen, encoded) = synchronized(lock) {
            if (loadedFromPath != filePath || !isOptInEnabled()) return@synchronized (clearGeneration to null)
            trimToMaxEventsLocked(MAX_QUEUED_EVENTS)
            var serialized = encodeFileLocked()
            while (serialized.encodeToByteArray().size > MAX_QUEUE_BYTES && evictOldestEventLocked()) {
                serialized = encodeFileLocked()
            }
            queuedEventsCount = countTotalEventsLocked()
            clearGeneration to serialized
        }
        if (encoded == null) return@withLock
        val stillValid = synchronized(lock) { clearGeneration == gen && isOptInEnabled() }
        if (!stillValid) return@withLock
        try {
            withContext(DispatcherIO) { writeStorage(filePath, encoded) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $filePath: ${e.message}")
        }
    }

    private fun encodeFileLocked(): String {
        val file = WaveTelemetryQueueFile(
            version = 1,
            lastModelDeltaSentAtMs = lastModelDeltaSentAtMs,
            redirectBaseUrl = redirectBaseUrl,
            sessions = sessions.map { it.toSerializable() },
        )
        return WaveTelemetrySchema.wireJson.encodeToString(WaveTelemetryQueueFile.serializer(), file)
    }

    private fun trimToMaxEventsLocked(limit: Int) {
        var total = countTotalEventsLocked()
        while (total > limit && evictOldestEventLocked()) {
            total--
        }
    }

    private fun evictOldestEventLocked(): Boolean {
        while (sessions.isNotEmpty()) {
            val oldest = sessions.first()
            if (oldest.events.isEmpty()) {
                sessions.removeFirst()
                continue
            }
            val removed = oldest.events.removeFirst()
            removeMatchingSeqs(oldest.impressions, setOf(removed.seq)) { it.seq }
            if (oldest.events.isEmpty()) {
                sessions.removeFirst()
            }
            return true
        }
        return false
    }

    private fun countTotalEventsLocked(): Int {
        var sum = 0
        for (s in sessions) {
            sum += s.events.size
        }
        return sum
    }

    private fun <T> removeMatchingSeqs(
        deque: ArrayDeque<T>,
        seqs: Set<Int>,
        seqOf: (T) -> Int,
    ) {
        if (deque.isEmpty() || seqs.isEmpty()) return
        val kept = ArrayList<T>(deque.size)
        for (item in deque) {
            if (seqOf(item) !in seqs) kept.add(item)
        }
        deque.clear()
        for (item in kept) deque.addLast(item)
    }

    private fun floorDiv(x: Long, y: Long): Long {
        var r = x / y
        if ((x xor y) < 0L && r * y != x) r--
        return r
    }

    companion object {
        private const val TAG = "WaveTelemetryQueue"
        private const val FILE_NAME = "wave_telemetry_queue.json"
        internal const val MAX_QUEUED_EVENTS: Int = 200
        internal const val MAX_QUEUE_BYTES: Int = 256 * 1024
        private const val DEFAULT_DEBOUNCE_MS: Long = 4_000L
        private const val DAY_MS: Long = 86_400_000L
        internal const val MAX_SESSION_IDLE_MS: Long = WaveTelemetrySchema.MAX_DELTA_SEC * 1_000L
        internal const val MODEL_DELTA_INTERVAL_MS: Long = 7L * DAY_MS

        internal fun storagePath(musicStoragePath: String): String {
            val trimmed = musicStoragePath.trimEnd('/', '\\')
            return "$trimmed/playlists/$FILE_NAME"
        }
    }
}
