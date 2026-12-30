package io.github.audiz.player

import io.github.audiz.currentTimeMillis
import io.github.audiz.dsp.AudioVisualizer
import io.github.audiz.getFileSize
import io.github.audiz.stream.LocalStreamProxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class PlaybackProgressMonitor(
    private val scope: CoroutineScope,
    private val manager: PlaybackManager,
    private val listenTracker: PlaybackListenTracker,
    private val transitionLead: TransitionLeadEstimator,
    private val isRecordToDisk: () -> Boolean,
    private val isRecordOnlyListened: () -> Boolean,
) {
    private var progressJob: Job? = null
    private var trackStartSystemTime: Long = 0L

    fun cancel() {
        progressJob?.cancel()
    }

    fun start() {
        progressJob?.cancel()
        trackStartSystemTime = currentTimeMillis()
        progressJob = scope.launch {
            var hasStartedPlaying = false
            var checksWithoutPlaying = 0

            while (true) {
                delay(250)
                val isAudioPlaying = manager.audioPlayer.isPlaying()

                if (isAudioPlaying) {
                    hasStartedPlaying = true
                    checksWithoutPlaying = 0
                    val currentPos = manager.audioPlayer.getCurrentPositionMs()
                    manager.updatePolledPosition(currentPos)
                    if (currentPos > 0L) transitionLead.onAudioAdvancing()
                    val audioDur = manager.audioPlayer.getDurationMs()
                    manager.syncPolledDuration(audioDur)
                    manager.systemMediaControls.updatePlaybackState(true, false, currentPos)
                    manager.onPlaybackProgressTick?.invoke()

                    val totalDur = if (manager.durationMs > 0) manager.durationMs else audioDur
                    val activeId = manager.trackId
                    val milestones = listenTracker.onProgressTick(
                        currentTrackId = activeId,
                        totalDurationMs = totalDur,
                        isPlaying = manager.isPlaying,
                        isPaused = manager.isPaused,
                        isWaveEligible = manager.waveBridge?.isWaveMode == true && !manager.isPlayingUpNextTrack,
                        isRecordThresholdEligible = manager.currentPlayingFilePath == null &&
                            isRecordToDisk() &&
                            isRecordOnlyListened() &&
                            activeId != null &&
                            !activeId.startsWith("local:"),
                    )
                    if (activeId != null) {
                        milestones.manualFocusListenedMs?.let { listened ->
                            manager.waveBridge?.onWaveTrackManualFocusMilestone(activeId, listened, milestones.durationMs)
                        }
                        milestones.preLockListenedMs?.let { listened ->
                            manager.waveBridge?.onWaveTrackListenMilestone(activeId, listened, milestones.durationMs)
                        }
                        if (milestones.shouldSaveStreamAtThreshold && LocalStreamProxy.isRunning()) {
                            LocalStreamProxy.onTrackCompleted(activeId, if (manager.isCurrentTrackHQ) "2" else "1")
                        }
                    }

                    val playedSinceStartMs = currentTimeMillis() - trackStartSystemTime
                    // Сбрасываем флаг автоперехода только когда новый трек уверенно заиграл (> 2.5 сек).
                    if (manager.hasTriggeredAutoAdvance && playedSinceStartMs > 1500L &&
                        (currentPos > 2500L || (totalDur in 1..5000L && currentPos > totalDur / 2))
                    ) {
                        manager.hasTriggeredAutoAdvance = false
                    }

                    backfillBitrateIfMissing()

                    val crossfadeMs = manager.crossfadeSeconds * 1000L
                    val maxAllowedCrossfade = (totalDur * 0.35f).toLong()
                    val effectiveCrossfadeMs = manager.effectiveCrossfadeMs(totalDur)
                    val isNextLocal = manager.isNextTrackLocal()
                    val isNextPreloaded = manager.isNextTrackPreloaded()

                    val leadHeadroomMs = transitionLead.leadMs(
                        hasCrossfade = crossfadeMs > 0L,
                        isNextLocal = isNextLocal,
                        isNextPreloaded = isNextPreloaded,
                    )
                    val triggerThresholdMs = if (crossfadeMs > 0L) {
                        (effectiveCrossfadeMs + leadHeadroomMs)
                            .coerceAtMost(maxAllowedCrossfade + leadHeadroomMs)
                            .coerceAtMost((totalDur * 0.45f).toLong())
                    } else {
                        leadHeadroomMs
                    }
                    val skipEarlyAutoAdvance = manager.shouldSkipEarlyAutoAdvance()
                    manager.audioPlayer.updateNearEndThreshold(if (skipEarlyAutoAdvance) 0L else triggerThresholdMs, totalDur)

                    val isSilenceAtTail = AudioVisualizer.isSilenceDetectedInTail(currentPos, totalDur)
                    val isNearTrackEnd = crossfadeMs > 0L && currentPos >= (totalDur - triggerThresholdMs)

                    if (!skipEarlyAutoAdvance && !manager.hasTriggeredAutoAdvance && !manager.isSeeking && totalDur > 6000L &&
                        playedSinceStartMs > 3000L && (isNearTrackEnd || isSilenceAtTail)
                    ) {
                        manager.hasTriggeredAutoAdvance = true
                        if (effectiveCrossfadeMs > 0L) {
                            transitionLead.onTransitionRequested(isNextLocal, isNextPreloaded)
                        }
                        println("PlaybackManager: 📻 Автопереключение на следующий трек (кроссфейд: ${effectiveCrossfadeMs}мс, позиция: $currentPos / $totalDur мс, тишина: $isSilenceAtTail)")
                        manager.advanceAfterTrackEnd(crossfadeMs = effectiveCrossfadeMs)
                    }
                } else if (!manager.isPaused && manager.isPlaying) {
                    if (manager.isSeeking) continue
                    if (!hasStartedPlaying) {
                        checksWithoutPlaying++
                        if (checksWithoutPlaying < 48) continue
                        println("PlaybackManager: Трек не запустился за 12 секунд -> ошибка запуска")
                        manager.handleTrackFinished(isNaturalCompletion = false)
                        break
                    }

                    val currentPos = manager.audioPlayer.getCurrentPositionMs()
                    val totalDur = if (manager.durationMs > 0) manager.durationMs else manager.audioPlayer.getDurationMs()
                    val nearEndThreshold = if (manager.crossfadeSeconds > 0) {
                        ((manager.crossfadeSeconds * 1000L) + 3000L).coerceAtMost((totalDur * 0.45f).toLong())
                    } else {
                        3500L
                    }
                    val isNearEnd = totalDur > 0 &&
                        (currentPos >= (totalDur - nearEndThreshold) || (totalDur > 10000L && currentPos >= totalDur * 0.95f))

                    val timeSinceStart = currentTimeMillis() - trackStartSystemTime
                    if (isNearEnd && timeSinceStart > 3000L) {
                        println("PlaybackManager: Трек завершился около конца ($currentPos / $totalDur мс)")
                        if (!manager.hasTriggeredAutoAdvance) {
                            manager.handleTrackFinished(isNaturalCompletion = true)
                        }
                        break
                    }

                    checksWithoutPlaying++
                    if (checksWithoutPlaying < 12) continue

                    // Синхронизируем стейт с реальным состоянием аудиоустройства (звонок, отключение BT).
                    if (!manager.audioPlayer.isPlaying()) {
                        println("PlaybackManager: Воспроизведение остановлено в середине трека -> синхронизируем паузу")
                        manager.syncUnexpectedPause(currentPos)
                        break
                    }
                }
            }
        }
    }

    private fun backfillBitrateIfMissing() {
        val currentBitrate = manager.bitrate
        if ((currentBitrate == null || currentBitrate == 0) && manager.durationMs > 0) {
            val sizeBytes = manager.currentPlayingSizeBytes
                ?: manager.currentPlayingFilePath?.let { getFileSize(it) }?.takeIf { it > 0 }
            var resolved = currentBitrate
            if (sizeBytes != null && sizeBytes > 0) {
                val calculated = ((sizeBytes * 8) / manager.durationMs).toInt()
                if (calculated > 0) {
                    resolved = calculated
                }
            }
            if (resolved == null || resolved == 0) {
                resolved = if (manager.isCurrentTrackHQ) 320 else 192
            }
            manager.updateBackfilledBitrate(resolved)
        }
    }
}
