package io.github.audiz.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.models.FullTrackInfo
import kotlin.random.Random

internal sealed interface NavigationTarget {
    val preview: FullTrackInfo? get() = null

    data class UpNext(override val preview: FullTrackInfo) : NavigationTarget

    data class Track(
        override val preview: FullTrackInfo,
        val albumId: Long?,
        val shuffled: Boolean = false,
    ) : NavigationTarget

    data class LoadMoreAfter(val currentIndex: Int) : NavigationTarget
    data class Wave(override val preview: FullTrackInfo?) : NavigationTarget
    data object WaveFallback : NavigationTarget
    data object None : NavigationTarget
}

internal data class PlayerSwipePlan(
    val currentId: String,
    val previous: Boolean,
    val target: NavigationTarget,
) {
    val track: FullTrackInfo? get() = target.preview
}

/** Выбор цели не меняет очереди. История и перемешивание продвигаются при подтверждении перехода. */
internal class PlaybackNavigator(
    private val upNextQueue: UpNextQueue,
    private val queueManager: PlaybackQueueManager,
    private val queueSource: PlaybackQueueSource,
    private val waveBridge: WavePlaybackBridge?,
    private val isTrackPlayable: (FullTrackInfo) -> Boolean = { true },
    private val findTrackInfo: (String) -> FullTrackInfo?,
) {
    private val isWaveMode: Boolean get() = waveBridge?.isWaveMode == true
    private var shuffleSeed by mutableIntStateOf(Random.nextInt())

    val hasUpNextTransition: Boolean get() = upNextQueue.state.let {
        it.pending.isNotEmpty() || it.forward.isNotEmpty() || it.suspended || it.current?.inserted == true
    }

    val isPlayingUpNextTrack: Boolean get() = upNextQueue.state.current?.inserted == true

    fun planNext(currentId: String?): NavigationTarget {
        val queue = upNextQueue.state
        if (queue.pending.firstOrNull()?.playNext != true) {
            if (isWaveMode && queue.forward.isEmpty() && !queue.suspended && queue.current?.inserted != true) {
                waveBridge?.getForwardWaveTrackCandidate()?.let { return NavigationTarget.Wave(it) }
            }
            if (!isWaveMode && !queue.started && queue.pending.isNotEmpty()) {
                peekForward(currentId)?.let { return NavigationTarget.UpNext(it) }
            }
        }
        upNextQueue.peek(::canResumeRecommendedTrack)?.let { return NavigationTarget.UpNext(it) }
        return planOriginalNext(originalAnchor(currentId), includeForward = !queue.started)
    }

    fun planPrevious(activeId: String?): NavigationTarget {
        upNextQueue.peekPrevious()?.let { return NavigationTarget.UpNext(it) }
        if (upNextQueue.state.started) return NavigationTarget.None
        if (isWaveMode) return NavigationTarget.Wave(waveBridge?.getPreviousWaveTrackCandidate())
        val loaded = queueSource.getLoadedTracks()
        val search = queueSource.getSearchTracks()
        queueManager.peekHistoryTrack(queueManager.playbackHistory, activeId, loaded, search, queueSource::findLoadedTrack)
            ?.takeIf(isTrackPlayable)
            ?.let { return it.asTarget() }
        findPrevPlayable(activeId, loaded, useLoadedIndex = true)?.let { return it.asTarget() }
        findPrevPlayable(activeId, search, useLoadedIndex = false)?.let { return NavigationTarget.Track(it, null) }
        return waveFallback(activeId)
    }

    fun resolveNext(currentId: String?, target: NavigationTarget = planNext(currentId)): NavigationTarget {
        val queue = upNextQueue.state
        if (target is NavigationTarget.UpNext || queue.suspended) {
            val initialForward = if (queue.started || isWaveMode) emptyList() else
                historyTracks(queueManager.forwardHistory).filterNot { PlaybackQueueManager.isSameTrack(it, currentId) }
            upNextQueue.next(
                current = currentId?.let(findTrackInfo),
                resume = { calculateResumeTrack(currentId) },
                shuffleCycle = { queueManager.playedInCycleTrackIds },
                past = if (queue.started) emptyList() else historyBeforeUpNext(),
                canResumeTrack = ::canResumeRecommendedTrack,
                initialForward = initialForward,
            )?.let { return NavigationTarget.UpNext(it) }
        }

        if (target == NavigationTarget.None) return target

        if (!isWaveMode && !queue.started) {
            val fromForward = queueManager.popNextFromForwardHistory(
                currentId, queueSource.getLoadedTracks(), queueSource.getSearchTracks(), queueSource::findLoadedTrack,
            )
            if (fromForward == null && currentId != null) queueManager.recordPlayed(currentId)
        }
        if (target is NavigationTarget.Track && target.shuffled) {
            val rawTracks = queueSource.getLoadedTracks().ifEmpty { queueSource.getSearchTracks() }
            val playableTracks = rawTracks.filter(isTrackPlayable).ifEmpty { rawTracks }
            queueManager.getShuffleCandidates(
                activeId = currentId,
                tracks = playableTracks,
                allowWrap = queueManager.repeatMode != PlaybackRepeatMode.OFF,
            )
            shuffleSeed = Random.nextInt()
        }
        return target
    }

    fun resolvePrevious(activeId: String?, target: NavigationTarget = planPrevious(activeId)): NavigationTarget {
        when (target) {
            is NavigationTarget.UpNext -> upNextQueue.previous()
            is NavigationTarget.Track -> {
                val fromHistory = queueManager.popPrevFromPlaybackHistory(
                    activeId, queueSource.getLoadedTracks(), queueSource.getSearchTracks(), queueSource::findLoadedTrack,
                )
                if (fromHistory == null && activeId != null) queueManager.recordForward(activeId)
            }
            else -> Unit
        }
        return target
    }

    /** Возврат к исходному источнику после вставок использует тот же план перехода. */
    fun calculateResumeTrack(activeId: String?): FullTrackInfo? =
        planOriginalNext(activeId, includeForward = false).preview

    private fun originalAnchor(currentId: String?): String? = upNextQueue.state.let {
        if (it.suspended && it.pending.isEmpty() && it.forward.isEmpty()) it.anchorId ?: currentId else currentId
    }

    private fun planOriginalNext(activeId: String?, includeForward: Boolean): NavigationTarget {
        if (isWaveMode) return NavigationTarget.Wave(waveBridge?.getNextWaveTrackCandidate())
        if (includeForward) peekForward(activeId)?.let { return it.asTarget() }
        val loaded = queueSource.getLoadedTracks()
        val usingLoaded = loaded.isNotEmpty()
        val tracks = if (usingLoaded) loaded else queueSource.getSearchTracks()
        if (tracks.isEmpty()) return waveFallback(activeId)
        val allowWrap = queueManager.repeatMode != PlaybackRepeatMode.OFF

        if (queueManager.isShuffleEnabled) {
            val planned = queueManager.plannedNextTrack?.takeIf(isTrackPlayable)
            if (usingLoaded &&
                tracks.size > 1 &&
                planned != null &&
                !PlaybackQueueManager.isSameTrack(planned, activeId) &&
                !queueManager.isTrackPlayedInCycle(planned)
            ) {
                val matched = queueSource.findLoadedTrack(planned.id)
                if (matched != null && isTrackPlayable(matched)) {
                    return NavigationTarget.Track(matched, matched.albums.firstOrNull()?.id, shuffled = true)
                }
            }
            val playableTracks = tracks.filter(isTrackPlayable).ifEmpty { tracks }
            val candidates = queueManager.previewShuffleCandidates(activeId, playableTracks, allowWrap = allowWrap)
            if (candidates.isEmpty()) return NavigationTarget.None
            val track = candidates.firstOrNull { PlaybackQueueManager.isSameTrack(it, planned?.id) }
                ?: candidates[Random(shuffleSeed xor (activeId?.hashCode() ?: 0)).nextInt(candidates.size)]
            return NavigationTarget.Track(track, track.albums.firstOrNull()?.id.takeUnless { !usingLoaded }, shuffled = true)
        }

        val index = when {
            activeId == null -> -1
            usingLoaded -> queueSource.findLoadedTrackIndex(activeId)
            else -> tracks.indexOfFirst { PlaybackQueueManager.isSameTrack(it, activeId) }
        }
        val canLoadMore = usingLoaded && queueSource.canLoadMoreTracks()
        if (canLoadMore && index == loaded.lastIndex) return NavigationTarget.LoadMoreAfter(index)
        val nextAfter = ((index + 1)..tracks.lastIndex).firstOrNull { isTrackPlayable(tracks[it]) }
        if (nextAfter != null) {
            val track = tracks[nextAfter]
            return NavigationTarget.Track(track, track.albums.firstOrNull()?.id.takeUnless { !usingLoaded })
        }
        if (canLoadMore && index >= 0) return NavigationTarget.LoadMoreAfter(loaded.lastIndex)
        if (!allowWrap && index >= 0) return NavigationTarget.None
        val track = tracks.firstOrNull(isTrackPlayable) ?: tracks.first()
        return NavigationTarget.Track(track, track.albums.firstOrNull()?.id.takeUnless { !usingLoaded })
    }

    private fun findPrevPlayable(activeId: String?, tracks: List<FullTrackInfo>, useLoadedIndex: Boolean): FullTrackInfo? {
        if (tracks.isEmpty()) return null
        val index = when {
            activeId == null -> -1
            useLoadedIndex -> queueSource.findLoadedTrackIndex(activeId)
            else -> tracks.indexOfFirst { PlaybackQueueManager.isSameTrack(it, activeId) }
        }
        if (index > 0) {
            for (i in (index - 1) downTo 0) {
                if (isTrackPlayable(tracks[i])) return tracks[i]
            }
        }
        if (queueManager.repeatMode == PlaybackRepeatMode.OFF && index >= 0) {
            return null
        }
        for (i in tracks.lastIndex downTo 0) {
            if (isTrackPlayable(tracks[i])) return tracks[i]
        }
        return queueManager.getPrevFromList(activeId, tracks)
    }

    private fun peekForward(activeId: String?): FullTrackInfo? =
        queueManager.peekHistoryTrack(
            queueManager.forwardHistory,
            activeId,
            queueSource.getLoadedTracks(),
            queueSource.getSearchTracks(),
            queueSource::findLoadedTrack,
        )

    private fun historyBeforeUpNext(): List<FullTrackInfo> =
        if (isWaveMode) waveBridge?.getWavePlaybackHistory().orEmpty() else historyTracks(queueManager.playbackHistory)

    private fun historyTracks(history: List<String>): List<FullTrackInfo> =
        queueManager.tracksFromHistory(history, queueSource.getLoadedTracks(), queueSource.getSearchTracks(), queueSource::findLoadedTrack)

    private fun waveFallback(activeId: String?): NavigationTarget =
        if (activeId == null && waveBridge?.waveTracks.orEmpty().isNotEmpty()) NavigationTarget.WaveFallback else NavigationTarget.None

    private fun canResumeRecommendedTrack(track: FullTrackInfo): Boolean =
        waveBridge?.let {
            !it.isWaveMode || PlaybackQueueManager.isSameTrack(track, it.getForwardWaveTrackCandidate()?.id) ||
                !it.isRecentWaveRepeat(track)
        } ?: true

    private fun FullTrackInfo.asTarget() = NavigationTarget.Track(this, albums.firstOrNull()?.id)
}
