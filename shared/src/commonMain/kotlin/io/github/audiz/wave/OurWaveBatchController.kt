package io.github.audiz.wave

import io.github.audiz.TrackPlaySource
import io.github.audiz.currentTimeMillis
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.NETWORK_ERROR_MESSAGE
import io.github.audiz.player.looksLikeNetworkError
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal class OurWaveBatchController(
    private val engineProvider: () -> OurWaveEngine?,
    private val feedbackCoordinator: OurWaveFeedbackCoordinator,
    private val presetHistoryStore: WavePresetHistoryStore,
    private val onResetYouTubeAvailability: (() -> Unit)?,
    private val host: WaveSessionHost,
) {
    var anchorTrack: FullTrackInfo? = null
        private set
    var activeTailRebuildPhase: WaveMoodPhase? = null
        private set
    private var tailRebuildToken: Long = 0L
    private var lastProxyRecoveryAtMs: Long = 0L
    private var lastQuietLockedRefreshAtMs: Long = 0L

    fun canRunQuietLockedRefresh(nowMs: Long = currentTimeMillis()): Boolean {
        if (activeTailRebuildPhase == WaveMoodPhase.LOCKED) return false
        return lastQuietLockedRefreshAtMs == 0L || nowMs - lastQuietLockedRefreshAtMs >= QUIET_LOCKED_REFRESH_COOLDOWN_MS
    }

    fun markQuietLockedRefresh(nowMs: Long = currentTimeMillis()) {
        lastQuietLockedRefreshAtMs = nowMs
    }

    fun shouldReplaceQueueImmediatelyOnSkip(moodAction: SessionMoodAction): Boolean =
        shouldReplaceQueueImmediately(
            shouldRebuildTail = moodAction.shouldRebuildTail,
            triggeredSkipStreak = moodAction.triggeredSkipStreak,
            hasEngine = engineProvider() != null,
            exploringRebuildInFlight = isExploringRebuildInFlightNow(),
        )

    fun handlePostSkipTail(
        oldTrack: FullTrackInfo?,
        nextTrack: FullTrackInfo,
        moodAction: SessionMoodAction,
        remainingAhead: Int,
        replenishThreshold: Int,
    ) {
        val action = resolvePostSkipTailAction(
            shouldRebuildTail = moodAction.shouldRebuildTail,
            exploringRebuildInFlight = isExploringRebuildInFlightNow(),
            phase = feedbackCoordinator.sessionMood.phase,
            consecutiveMoodSkips = feedbackCoordinator.sessionMood.consecutiveMoodSkips,
            canRunQuietLockedRefresh = canRunQuietLockedRefresh(),
            remainingAhead = remainingAhead,
            replenishThreshold = replenishThreshold,
        )
        when (action) {
            PostSkipTailAction.REBUILD_TAIL -> rebuildTail(
                triggerTrack = oldTrack,
                currentPlayingTrack = nextTrack,
                reason = moodAction.reason,
            )
            PostSkipTailAction.QUIET_LOCKED_REFRESH -> {
                markQuietLockedRefresh()
                rebuildTail(
                    triggerTrack = oldTrack,
                    currentPlayingTrack = nextTrack,
                    reason = "освежение хвоста после скипов",
                )
            }
            PostSkipTailAction.REPLENISH_AHEAD -> replenishAhead(oldTrack, nextTrack)
            PostSkipTailAction.NONE -> Unit
        }
    }

    private fun isExploringRebuildInFlightNow(): Boolean =
        activeTailRebuildPhase == WaveMoodPhase.EXPLORING &&
            host.isReplenishmentActive &&
            feedbackCoordinator.sessionMood.phase == WaveMoodPhase.EXPLORING

    fun clearAnchor() {
        anchorTrack = null
    }

    fun clearActiveTailRebuildPhase() {
        activeTailRebuildPhase = null
    }

    fun onNetworkOrProxyChanged(forceRebuildTail: Boolean = false) {
        engineProvider()?.clearYouTubeFailureCaches()
        feedbackCoordinator.deps.remoteWaveCoordinator?.resetCircuitBreaker()
        if (forceRebuildTail) {
            onResetYouTubeAvailability?.invoke()
        }
        if (!host.isWaveMode || !host.isOurWaveActive) return
        val mode = OurWaveSeeds.modeForSeeds(host.currentWaveSeeds)
        if (mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY) return
        val current = host.currentWaveTrack ?: return
        val now = currentTimeMillis()
        if (!forceRebuildTail) {
            val hasNextRecommended = host.recommendedIndex(host.waveCurrentIndex + 1, current.id) != null
            val source = host.effectiveWaveSource
            val needsYouTubeRecovery = source != WaveEngineSource.OUR_YOUTUBE &&
                source != WaveEngineSource.OUR_MICROAI &&
                source != WaveEngineSource.OUR_SERVER
            if (!needsYouTubeRecovery && hasNextRecommended) return
            if (lastProxyRecoveryAtMs > 0L && now - lastProxyRecoveryAtMs < PROXY_RECOVERY_DEBOUNCE_MS) return
        }
        lastProxyRecoveryAtMs = now
        AppLogger.i(
            "WaveManager",
            if (forceRebuildTail) {
                "🌊 Настройки сети/YouTube обновлены — пересобираем хвост Нашей Волны"
            } else {
                "🌊 Сеть/прокси обновлены — пробуем восстановить Нашу Волну на YouTube"
            },
        )
        rebuildTail(
            triggerTrack = current,
            currentPlayingTrack = current,
            reason = if (forceRebuildTail) {
                "обновление настроек сети/YouTube"
            } else {
                "восстановление YouTube после смены прокси"
            },
            isProxyRecovery = !forceRebuildTail,
        )
    }

    fun onRemoteWaveModeChanged(reason: String) {
        feedbackCoordinator.deps.remoteWaveCoordinator?.resetCircuitBreaker()
        if (!host.isWaveMode || !host.isOurWaveActive) return
        val mode = OurWaveSeeds.modeForSeeds(host.currentWaveSeeds)
        if (mode != OurWaveMode.PERSONAL && mode != OurWaveMode.DISCOVER && mode != OurWaveMode.TRACK) return
        val current = host.currentWaveTrack ?: return
        AppLogger.i("WaveManager", "🌊 Настройки источника волны изменены ($reason) — обновляем хвост очереди")
        rebuildTail(
            triggerTrack = current,
            currentPlayingTrack = current,
            reason = reason,
        )
    }

    fun onWaveDiversityModeChanged(reason: String) {
        if (!host.isWaveMode || !host.isOurWaveActive) return
        val current = host.currentWaveTrack ?: return
        AppLogger.i("WaveManager", "🌊 Настройки разнообразия волны изменены ($reason) — обновляем хвост очереди")
        rebuildTail(
            triggerTrack = current,
            currentPlayingTrack = current,
            reason = reason,
        )
    }

    fun onMyWaveConfigChanged(config: MyWaveConfig) {
        if (!host.isWaveMode || !OurWaveSeeds.isLibrarySeeds(host.currentWaveSeeds)) return
        val safe = config.sanitized()
        val nextSeeds = listOf(if (safe.usesPlusOneMix) OurWaveSeeds.LIBRARY_PLUS_ONE else OurWaveSeeds.LIBRARY)
        if (host.currentWaveSeeds != nextSeeds) {
            host.setWaveHeader(host.currentWaveTitle ?: "Моё", nextSeeds)
        }
        val current = host.currentWaveTrack ?: return
        AppLogger.i("WaveManager", "🌊 Конфигурация волны «Моё» обновлена (${safe.compactSubtitle()}) — пересобираем хвост")
        rebuildTail(
            triggerTrack = current,
            currentPlayingTrack = current,
            reason = "обновление настроек «Моё»",
        )
    }

    fun startBatch(
        title: String?,
        seeds: List<String>,
        autoPlay: Boolean,
        source: TrackPlaySource,
        restoredTrack: FullTrackInfo?,
        anchorTrack: FullTrackInfo? = null,
        sceneAnchorTracks: List<FullTrackInfo> = emptyList(),
        sceneFamilyId: Int = 0,
    ) {
        val engine = engineProvider() ?: return
        val isEphemeralVibe = OurWaveSeeds.isEphemeralVibeSeeds(seeds)
        val cleanTitle = title?.takeIf { it.isNotBlank() } ?: "Наша Волна"
        host.setWaveHeader(cleanTitle, seeds)
        host.setEffectiveWaveSource(null)
        this.anchorTrack = anchorTrack ?: this.anchorTrack?.takeIf {
            OurWaveSeeds.extractAnchorTrackId(seeds) == it.id
        } ?: restoredTrack
        if (!isEphemeralVibe) {
            host.recordThematicWave(cleanTitle, seeds)
            if (OurWaveSeeds.extractAnchorTrackId(seeds).isNullOrBlank()) {
                presetHistoryStore.saveWaveStyle(cleanTitle, seeds, logError = false)
            }
        }

        if (autoPlay) {
            host.clearPendingAdvance()
            if (OurWaveSeeds.modeForSeeds(seeds) != OurWaveMode.OFFLINE) {
                // Re-probe availability immediately on manual start (e.g. after proxy/VPN toggle).
                onResetYouTubeAvailability?.invoke()
                engine.clearYouTubeFailureCaches()
            }
            host.setLoadingFor(source)
        }

        host.cancelReplenishmentJob()
        tailRebuildToken++
        activeTailRebuildPhase = null
        lastProxyRecoveryAtMs = 0L
        lastQuietLockedRefreshAtMs = 0L
        feedbackCoordinator.resetForNewBatchStart(
            seeds = seeds,
            restoredTrack = restoredTrack,
            anchorTrack = this.anchorTrack,
            sceneAnchorTracks = sceneAnchorTracks,
            sceneFamilyId = sceneFamilyId,
        )

        host.replaceReplenishmentJob {
            host.setWaveLoading(true)
            try {
                val resolvedAnchor = this@OurWaveBatchController.anchorTrack ?: restoredTrack
                val result = engine.generateBatchWithMeta(
                    seeds = seeds,
                    anchorTrack = resolvedAnchor,
                    excludedIds = emptySet(),
                    recentPastTracks = host.wavePastTracks.toList(),
                    sessionMood = feedbackCoordinator.sessionMood.snapshot(),
                    allowCalibrationAnchor = restoredTrack == null,
                )
                val generated = result.tracks
                feedbackCoordinator.recordBatchMoodFeedback(result)
                if (generated.isEmpty() && restoredTrack == null) {
                    host.onError(formatEmptyMessage(seeds, result.failureReason))
                    if (autoPlay || host.hasPendingAutoAdvance) {
                        host.clearPendingAdvance()
                        host.resetLoadingFlags()
                    }
                    return@replaceReplenishmentJob
                }
                if (restoredTrack != null && (!host.isWaveMode || host.currentWaveTrack?.id != restoredTrack.id)) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                if (generated.isNotEmpty()) {
                    applySourceState(result)
                }
                host.clearRotorSessionState()
                host.clearTrackSessionState()
                host.installInitialTracks(generated, restoredTrack)
                host.onQueueUpdated()
                AppLogger.i("WaveManager", "🌊 Наша Волна '$cleanTitle' запущена: ${host.waveTracks.size} треков")

                host.finishInitialBatchPlayback(autoPlay = autoPlay, source = source, restoredTrack = restoredTrack)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка запуска Нашей Волны: ${e.message}", e)
                host.onError(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка запуска Нашей Волны: ${e.message}")
                if (autoPlay || host.hasPendingAutoAdvance) {
                    host.clearPendingAdvance()
                    host.resetLoadingFlags()
                }
            } finally {
                host.setWaveLoading(false)
            }
        }
    }

    fun replenishAhead(finishedTrack: FullTrackInfo?, currentPlayingTrack: FullTrackInfo) {
        val engine = engineProvider() ?: return
        if (host.isReplenishmentActive) return
        val seeds = host.currentWaveSeeds
        host.replaceReplenishmentJob {
            val retryDelaysMs = longArrayOf(5_000L, 15_000L)
            for (attempt in 0..retryDelaysMs.size) {
                try {
                    val replaceImmediateNextAtStart =
                        feedbackCoordinator.sessionMood.consecutiveMoodSkips >= LOCKED_REPLENISH_REPLACE_SKIP_THRESHOLD
                    val protectedIdsAtStart = host.waveFutureTracks.mapTo(HashSet()) { it.id }
                    val preKeepCount = computeEffectiveKeepCount(
                        queue = host.waveTracks,
                        currentIndex = host.waveCurrentIndex,
                        preserveImmediateNext = !replaceImmediateNextAtStart,
                        protectedTrackIds = protectedIdsAtStart,
                    )
                    val preservedAheadTracks = extractPreservedAheadTracks(
                        queue = host.waveTracks,
                        currentIndex = host.waveCurrentIndex,
                        keepCount = preKeepCount,
                    )
                    val excluded = buildSet {
                        host.waveTracks.take(preKeepCount).forEach { add(it.id) }
                        addAll(host.wavePastTracks.map { it.id })
                        addAll(protectedIdsAtStart)
                        finishedTrack?.let { add(it.id) }
                        add(currentPlayingTrack.id)
                    }
                    val result = engine.generateBatchWithMeta(
                        seeds = seeds,
                        anchorTrack = anchorTrack ?: currentPlayingTrack,
                        excludedIds = excluded,
                        recentPastTracks = buildReplenishRecentPastTracks(
                            pastTracks = host.wavePastTracks,
                            finishedTrack = finishedTrack,
                            currentPlayingTrack = currentPlayingTrack,
                            preservedAheadTracks = preservedAheadTracks,
                        ),
                        sessionMood = feedbackCoordinator.sessionMood.snapshot(),
                        batchSize = OurWaveEngine.ADAPTIVE_BATCH_SIZE,
                        isBackgroundPrefetch = true,
                    )
                    val batch = result.tracks
                    if (!host.isWaveMode || host.currentWaveSeeds != seeds) return@replaceReplenishmentJob
                    feedbackCoordinator.recordBatchMoodFeedback(result)
                    if (batch.isNotEmpty()) {
                        applySourceState(result)
                        val preserveImmediateNext =
                            feedbackCoordinator.sessionMood.consecutiveMoodSkips < LOCKED_REPLENISH_REPLACE_SKIP_THRESHOLD
                        val updated = mergeReplenishedWaveTail(
                            queue = host.waveTracks,
                            currentIndex = host.waveCurrentIndex,
                            pastTrackIds = host.wavePastTracks.mapTo(HashSet()) { it.id },
                            freshBatch = batch,
                            preserveImmediateNext = preserveImmediateNext,
                            protectedTrackIds = host.waveFutureTracks.mapTo(HashSet()) { it.id },
                        )
                        if (updated) {
                            host.onQueueUpdated()
                        }
                        return@replaceReplenishmentJob
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w("WaveManager", "Ошибка фонового пополнения Нашей Волны: ${e.message}")
                }
                val remainingAhead = host.waveTracks.size - (host.waveCurrentIndex + 1)
                if (!host.isWaveMode || host.currentWaveSeeds != seeds || remainingAhead > 2 || attempt >= retryDelaysMs.size) {
                    return@replaceReplenishmentJob
                }
                val delayMs = retryDelaysMs[attempt]
                AppLogger.d("WaveManager", "🌊 Волна: повторная попытка фонового пополнения через ${delayMs / 1000}с (осталось треков: $remainingAhead)")
                delay(delayMs)
                if (!host.isWaveMode || host.currentWaveSeeds != seeds) return@replaceReplenishmentJob
            }
        }
    }

    fun rebuildTail(
        triggerTrack: FullTrackInfo?,
        currentPlayingTrack: FullTrackInfo,
        reason: String?,
        isProxyRecovery: Boolean = false,
    ) {
        val engine = engineProvider() ?: return
        val seeds = host.currentWaveSeeds
        if (!OurWaveSeeds.isOurWaveSeeds(seeds)) return
        val capturedPositiveGen = feedbackCoordinator.sessionMood.positiveMoodGeneration
        val capturedSnapshot = feedbackCoordinator.sessionMood.snapshot()
        val myToken = ++tailRebuildToken
        activeTailRebuildPhase = capturedSnapshot.phase
        host.replaceReplenishmentJob {
            try {
                val playedSoFar = host.waveTracks.take((host.waveCurrentIndex + 1).coerceAtMost(host.waveTracks.size))
                val excluded = buildSet {
                    addAll(playedSoFar.map { it.id })
                    addAll(host.wavePastTracks.map { it.id })
                    triggerTrack?.let { add(it.id) }
                    add(currentPlayingTrack.id)
                }
                val result = engine.generateBatchWithMeta(
                    seeds = seeds,
                    anchorTrack = anchorTrack ?: currentPlayingTrack,
                    excludedIds = excluded,
                    recentPastTracks = host.wavePastTracks.toList() + listOfNotNull(triggerTrack, currentPlayingTrack),
                    sessionMood = capturedSnapshot,
                    batchSize = OurWaveEngine.ADAPTIVE_BATCH_SIZE,
                )
                if (!host.isWaveMode || host.currentWaveSeeds != seeds) return@replaceReplenishmentJob
                if (feedbackCoordinator.sessionMood.positiveMoodGeneration != capturedPositiveGen ||
                    feedbackCoordinator.sessionMood.phase != capturedSnapshot.phase
                ) {
                    // User reacted or phase changed while request was in flight; keep newer state intact.
                    return@replaceReplenishmentJob
                }
                feedbackCoordinator.recordBatchMoodFeedback(result)
                if (result.tracks.isNotEmpty()) {
                    val keepCount = (host.waveCurrentIndex + 1).coerceIn(0, host.waveTracks.size)
                    val keptAndPastIds = buildSet {
                        host.waveTracks.take(keepCount).forEach { add(it.id) }
                        host.wavePastTracks.forEach { add(it.id) }
                    }
                    val freshTail = result.tracks.filter { it.id !in keptAndPastIds }
                    if (isProxyRecovery && shouldPreserveCurrentTailOverDegradedRecovery(host.waveTracks.drop(keepCount), freshTail)) {
                        AppLogger.i(
                            "WaveManager",
                            "🌊 Наша Волна: сохраняем текущий хвост вместо менее разнообразного восстановления (${freshTail.size} треков)"
                        )
                        return@replaceReplenishmentJob
                    }
                    if (freshTail.isNotEmpty()) {
                        applySourceState(result)
                        while (host.waveTracks.size > keepCount) {
                            host.waveTracks.removeAt(host.waveTracks.lastIndex)
                        }
                        host.waveTracks.addAll(freshTail)
                        // Хвост очереди пересобран заново — прежняя история переходов вперёд больше не актуальна.
                        host.clearWaveFutureTracks()
                        host.onQueueUpdated()
                        AppLogger.i(
                            "WaveManager",
                            "🌊 Наша Волна: хвост обновлён (${freshTail.size} треков, фаза=${capturedSnapshot.phase}${reason?.let { ", $it" }.orEmpty()})"
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w("WaveManager", "Ошибка пересборки хвоста Нашей Волны: ${e.message}")
            } finally {
                if (tailRebuildToken == myToken) {
                    activeTailRebuildPhase = null
                }
            }
        }
    }

    fun loadNextBatch(lastFinishedTrack: FullTrackInfo?, crossfadeMs: Long, source: TrackPlaySource) {
        val engine = engineProvider() ?: run {
            host.resetLoadingFlags()
            return
        }
        // Keep a pending advance instead of dropping Next while startup/restore loading is still running.
        if (host.isWaveLoading && host.isReplenishmentActive) {
            host.queuePendingAdvance(source, crossfadeMs)
            return
        }
        val seeds = host.currentWaveSeeds
        if (source == TrackPlaySource.NEXT && OurWaveSeeds.modeForSeeds(seeds) != OurWaveMode.OFFLINE) {
            onResetYouTubeAvailability?.invoke()
            engine.clearYouTubeFailureCaches()
        }
        host.setWaveLoading(true)
        host.clearPendingAdvance()
        host.setLoadingFor(source)
        host.replaceReplenishmentJob {
            try {
                val excluded = buildSet {
                    lastFinishedTrack?.let { add(it.id) }
                    addAll(host.wavePastTracks.map { it.id })
                }
                val result = engine.generateBatchWithMeta(
                    seeds = seeds,
                    anchorTrack = anchorTrack ?: lastFinishedTrack,
                    excludedIds = excluded,
                    recentPastTracks = host.wavePastTracks.toList() + listOfNotNull(lastFinishedTrack),
                    sessionMood = feedbackCoordinator.sessionMood.snapshot(),
                )
                val batch = result.tracks
                if (host.currentWaveSeeds != seeds) {
                    host.clearPendingAdvanceAndResetLoading()
                    return@replaceReplenishmentJob
                }
                feedbackCoordinator.recordBatchMoodFeedback(result)
                if (batch.isNotEmpty()) {
                    applySourceState(result)
                    host.waveTracks.clear()
                    host.waveTracks.addAll(batch)
                    host.clearWaveFutureTracks()
                    host.setWaveModeAndIndex(mode = true, index = 0)
                } else {
                    AppLogger.w("WaveManager", "Наша Волна вернула пустую пачку — сохраняем режим волны без сброса")
                    val reason = result.failureReason?.takeIf { it.isNotBlank() }
                        ?: "YouTube Music не вернул рекомендации для Нашей Волны"
                    host.onError(reason)
                }
                host.onQueueUpdated()
                val pending = host.consumePendingAdvance()
                val effSource = pending?.first ?: source
                val effCrossfade = pending?.second ?: crossfadeMs
                if (batch.isNotEmpty() && host.waveTracks.isNotEmpty()) {
                    host.playFirstRecommendation(source = effSource, crossfadeMs = effCrossfade)
                } else {
                    host.resetLoadingFlags()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.e("WaveManager", "Ошибка продолжения Нашей Волны: ${e.message}", e)
                host.onError(if (looksLikeNetworkError(e)) NETWORK_ERROR_MESSAGE else "Ошибка продолжения Нашей Волны: ${e.message}")
                host.clearPendingAdvance()
                host.resetLoadingFlags()
            } finally {
                host.setWaveLoading(false)
            }
        }
    }

    fun dropOriginSeedFromTail(originSeedId: String) {
        val tailBefore = captureTailIdsForFutureSync()
        val removed = WaveQueueTailMaintenance.dropOriginSeedFromTail(
            tracks = host.waveTracks,
            currentIndex = host.waveCurrentIndex,
            originSeedId = originSeedId,
            originSeedFor = feedbackCoordinator.sessionMood::originSeedFor,
        )
        if (removed > 0) {
            pruneRemovedFromFutureTracks(tailBefore)
            host.onQueueUpdated()
            AppLogger.d("WaveManager", "🌊 Наша Волна: из хвоста убрано $removed треков кластера $originSeedId")
        }
    }

    fun pruneRejectedTracksFromTail(dropRejectedSeeds: Boolean) {
        val tailBefore = captureTailIdsForFutureSync()
        val snap = feedbackCoordinator.sessionMood.snapshot()
        val removed = WaveQueueTailMaintenance.pruneRejectedTracksFromTail(
            tracks = host.waveTracks,
            currentIndex = host.waveCurrentIndex,
            cooledArtists = snap.cooledArtists,
            rejectedSeeds = if (dropRejectedSeeds) snap.rejectedSeedIds else emptySet(),
            originSeedFor = feedbackCoordinator.sessionMood::originSeedFor,
        )
        if (removed > 0) {
            pruneRemovedFromFutureTracks(tailBefore)
            host.onQueueUpdated()
            AppLogger.d("WaveManager", "🌊 Наша Волна: из хвоста убрано $removed отклонённых треков")
        }
    }

    fun pruneSimilarTracksFromTail(
        skippedSlot: Int,
        skippedArtistKey: String,
        skippedTrackId: String? = null,
    ) {
        val tailBefore = captureTailIdsForFutureSync()
        val deps = feedbackCoordinator.deps
        val removed = WaveQueueTailMaintenance.pruneSimilarTracksFromTail(
            tracks = host.waveTracks,
            currentIndex = host.waveCurrentIndex,
            skippedSlot = skippedSlot,
            skippedArtistKey = skippedArtistKey,
            skippedTrackId = skippedTrackId,
            positiveAnchors = feedbackCoordinator.sessionMood.snapshot().positiveAnchors,
            artistMap = deps.getArtistVectorMap(),
            repulsionRing = feedbackCoordinator.sessionRepulsionRing,
            resolveTrackVector = { id -> deps.remoteWaveCoordinator?.trackVectorFor(id) },
            isTrackCurrentlyLiked = deps.isTrackCurrentlyLiked,
        )
        if (removed > 0) {
            pruneRemovedFromFutureTracks(tailBefore)
            host.onQueueUpdated()
            AppLogger.d("WaveManager", "🌊 Волна: из хвоста убрано $removed близких треков")
        }
    }

    private fun captureTailIdsForFutureSync(): Set<String> {
        if (host.waveFutureTracks.isEmpty()) return emptySet()
        val start = (host.waveCurrentIndex + 1).coerceAtMost(host.waveTracks.size)
        if (start >= host.waveTracks.size) return emptySet()
        return buildSet(host.waveTracks.size - start) {
            for (i in start until host.waveTracks.size) add(host.waveTracks[i].id)
        }
    }

    private fun pruneRemovedFromFutureTracks(tailBefore: Set<String>) {
        if (tailBefore.isEmpty() || host.waveFutureTracks.isEmpty()) return
        val remainingIds = host.waveTracks.mapTo(HashSet(host.waveTracks.size)) { it.id }
        val removedIds = tailBefore.filterTo(HashSet()) { it !in remainingIds }
        if (removedIds.isNotEmpty()) {
            host.waveFutureTracks.removeAll { it.id in removedIds }
        }
    }

    fun boostSimilarTracksInTail(likedTrack: FullTrackInfo) {
        val deps = feedbackCoordinator.deps
        val promoted = WaveQueueTailMaintenance.boostSimilarTracksInTail(
            tracks = host.waveTracks,
            currentIndex = host.waveCurrentIndex,
            likedTrack = likedTrack,
            subgenreThreshold = deps.getArtistVectorMap()?.thresholds?.subgenre ?: 0.72f,
            resolveTrackVector = { id -> deps.remoteWaveCoordinator?.trackVectorFor(id) },
        )
        if (promoted) {
            host.onQueueUpdated()
        }
    }

    fun shouldPreserveCurrentTailOverDegradedRecovery(
        currentTail: List<FullTrackInfo>,
        newTail: List<FullTrackInfo>,
    ): Boolean {
        val currentUnique = currentTail.mapNotNullTo(HashSet()) { track ->
            normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }
        }.size
        if (currentUnique < 6) return false
        val newUnique = newTail.mapNotNullTo(HashSet()) { track ->
            normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty()).takeIf { it.isNotEmpty() }
        }.size
        return newUnique < 4 || newUnique * 2 < currentUnique
    }

    private fun applySourceState(result: OurWaveBatchResult) {
        host.setEffectiveWaveSource(result.effectiveSource)
        val modeTag = when (result.abTestEnabled) {
            true -> "A/B"
            false -> "только ИИ+"
            null -> "локально"
        }
        AppLogger.i(
            "WaveManager",
            "🌊 Источник волны: ${result.effectiveSource.compactBadgeLabel} (${result.effectiveSource.name}, режим=$modeTag, треков=${result.tracks.size})"
        )
    }

    private fun formatEmptyMessage(seeds: List<String>, failureReason: String?): String {
        val mode = OurWaveSeeds.modeForSeeds(seeds)
        return when {
            mode == OurWaveMode.OFFLINE ->
                "Для офлайн-волны нет подходящих треков на диске"
            OurWaveSeeds.isLibraryMode(mode) ->
                failureReason?.takeIf { it.isNotBlank() }
                    ?: "В любимых, плейлистах и на диске нет доступных треков"
            else ->
                failureReason?.takeIf { it.isNotBlank() }?.let {
                    "Не удалось подобрать треки для Нашей Волны: $it"
                } ?: "Не удалось подобрать треки для Нашей Волны"
        }
    }

    internal enum class PostSkipTailAction {
        REBUILD_TAIL,
        QUIET_LOCKED_REFRESH,
        REPLENISH_AHEAD,
        NONE,
    }

    companion object {
        private const val PROXY_RECOVERY_DEBOUNCE_MS = 12_000L
        private const val QUIET_LOCKED_REFRESH_COOLDOWN_MS = 15_000L
        private const val LOCKED_REPLENISH_REPLACE_SKIP_THRESHOLD = 1
        private const val LOCKED_TAIL_REFRESH_SKIP_THRESHOLD = 2

        internal fun shouldReplaceQueueImmediately(
            shouldRebuildTail: Boolean,
            triggeredSkipStreak: Int,
            hasEngine: Boolean,
            exploringRebuildInFlight: Boolean,
        ): Boolean = shouldRebuildTail && triggeredSkipStreak > 0 && hasEngine && !exploringRebuildInFlight

        internal fun resolvePostSkipTailAction(
            shouldRebuildTail: Boolean,
            exploringRebuildInFlight: Boolean,
            phase: WaveMoodPhase,
            consecutiveMoodSkips: Int,
            canRunQuietLockedRefresh: Boolean,
            remainingAhead: Int,
            replenishThreshold: Int,
        ): PostSkipTailAction = when {
            !exploringRebuildInFlight && shouldRebuildTail -> PostSkipTailAction.REBUILD_TAIL
            phase == WaveMoodPhase.LOCKED &&
                consecutiveMoodSkips == LOCKED_TAIL_REFRESH_SKIP_THRESHOLD &&
                canRunQuietLockedRefresh -> PostSkipTailAction.QUIET_LOCKED_REFRESH
            remainingAhead <= replenishThreshold -> PostSkipTailAction.REPLENISH_AHEAD
            else -> PostSkipTailAction.NONE
        }

        internal fun computeKeepCount(
            currentIndex: Int,
            queueSize: Int,
            preserveImmediateNext: Boolean,
        ): Int {
            val extra = if (preserveImmediateNext) 2 else 1
            return (currentIndex + extra).coerceIn(0, queueSize)
        }

        internal fun computeEffectiveKeepCount(
            queue: List<FullTrackInfo>,
            currentIndex: Int,
            preserveImmediateNext: Boolean,
            protectedTrackIds: Set<String> = emptySet(),
        ): Int {
            val baseKeepCount = computeKeepCount(currentIndex, queue.size, preserveImmediateNext)
            val lastProtectedIndex = if (protectedTrackIds.isEmpty()) {
                -1
            } else {
                ((currentIndex + 1) until queue.size).lastOrNull { queue[it].id in protectedTrackIds } ?: -1
            }
            return maxOf(baseKeepCount, lastProtectedIndex + 1).coerceIn(0, queue.size)
        }

        internal fun extractPreservedAheadTracks(
            queue: List<FullTrackInfo>,
            currentIndex: Int,
            keepCount: Int,
        ): List<FullTrackInfo> {
            val start = (currentIndex + 1).coerceAtLeast(0)
            val end = keepCount.coerceIn(0, queue.size)
            if (start >= end) return emptyList()
            return queue.subList(start, end).toList()
        }

        // Preserved ahead tracks sit immediately before the new batch seam, so placing them at the end
        // keeps boundary artist guards aligned with the actual queue order.
        internal fun buildReplenishRecentPastTracks(
            pastTracks: List<FullTrackInfo>,
            finishedTrack: FullTrackInfo?,
            currentPlayingTrack: FullTrackInfo,
            preservedAheadTracks: List<FullTrackInfo>,
        ): List<FullTrackInfo> {
            val tail = ArrayList<FullTrackInfo>(pastTracks.size + preservedAheadTracks.size + 2)
            tail.addAll(pastTracks)
            if (finishedTrack != null && tail.lastOrNull()?.id != finishedTrack.id) {
                tail.add(finishedTrack)
            }
            if (tail.lastOrNull()?.id != currentPlayingTrack.id) {
                tail.add(currentPlayingTrack)
            }
            for (ahead in preservedAheadTracks) {
                if (tail.lastOrNull()?.id != ahead.id) {
                    tail.add(ahead)
                }
            }
            return tail
        }

        // Keeps at most the immediate next track (for gapless preload/crossfade) and replaces
        // the older tail with the freshly scored batch so queue depth stays bounded to one window.
        internal fun mergeReplenishedWaveTail(
            queue: MutableList<FullTrackInfo>,
            currentIndex: Int,
            pastTrackIds: Set<String>,
            freshBatch: List<FullTrackInfo>,
            preserveImmediateNext: Boolean,
            protectedTrackIds: Set<String> = emptySet(),
        ): Boolean {
            if (freshBatch.isEmpty()) return false
            val keepCount = computeEffectiveKeepCount(
                queue = queue,
                currentIndex = currentIndex,
                preserveImmediateNext = preserveImmediateNext,
                protectedTrackIds = protectedTrackIds,
            )
            val keptAhead = (keepCount - (currentIndex + 1)).coerceAtLeast(0)
            val keptAndPastIds = HashSet<String>(keepCount + pastTrackIds.size + 4).apply {
                for (i in 0 until keepCount) add(queue[i].id)
                addAll(pastTrackIds)
            }
            val addBudget = (freshBatch.size - keptAhead).coerceAtLeast(1)
            val freshTail = freshBatch.asSequence()
                .filter { it.id !in keptAndPastIds }
                .take(addBudget)
                .toMutableList()
            if (freshTail.isEmpty()) return false
            if (keepCount > 0 && freshTail.size > 1) {
                val seamArtist = normalizeTrackTastePart(queue[keepCount - 1].artists.firstOrNull()?.name.orEmpty())
                val firstArtist = normalizeTrackTastePart(freshTail.first().artists.firstOrNull()?.name.orEmpty())
                if (seamArtist.isNotEmpty() && seamArtist == firstArtist) {
                    val altIdx = freshTail.indexOfFirst { track ->
                        val art = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                        art.isEmpty() || art != seamArtist
                    }
                    if (altIdx > 0) {
                        val promoted = freshTail.removeAt(altIdx)
                        freshTail.add(0, promoted)
                    }
                }
            }
            while (queue.size > keepCount) {
                queue.removeAt(queue.lastIndex)
            }
            queue.addAll(freshTail)
            return true
        }
    }
}
