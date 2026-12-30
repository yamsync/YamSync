package io.github.audiz.player

import io.github.audiz.AppConfigKeys
import io.github.audiz.TrackPlaySource
import io.github.audiz.api.MusicRepository
import io.github.audiz.loadAppConfig
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.saveAppConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackRepeatModeTest {
    private class DeferredDispatcher : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
    }

    private val a = FullTrackInfo(id = "a", title = "Track A")
    private val b = FullTrackInfo(id = "b", title = "Track B")
    private val c = FullTrackInfo(id = "c", title = "Track C")
    private val queued = FullTrackInfo(id = "local:/queued.wav", title = "Queued")

    private fun withConfigBackup(block: () -> Unit) {
        val prevShuffle = loadAppConfig(AppConfigKeys.PLAYER_SHUFFLE)
        val prevRepeat = loadAppConfig(AppConfigKeys.PLAYER_REPEAT_MODE)
        try {
            block()
        } finally {
            saveAppConfig(AppConfigKeys.PLAYER_SHUFFLE, prevShuffle.orEmpty())
            saveAppConfig(AppConfigKeys.PLAYER_REPEAT_MODE, prevRepeat.orEmpty())
        }
    }

    private fun fixture(
        tracks: List<FullTrackInfo> = listOf(a, b, c),
        canLoadMore: Boolean = false,
        loadMoreResult: Boolean = false,
        dispatcher: CoroutineDispatcher = DeferredDispatcher(),
        repeatMode: PlaybackRepeatMode = PlaybackRepeatMode.ALL,
        block: (PlaybackManager) -> Unit,
    ) = withConfigBackup {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val manager = PlaybackManager(
            scope = scope,
            repository = MusicRepository(),
            localTrackResolver = LocalTrackResolver { "" },
            queueSource = object : PlaybackQueueSource {
                override fun getLoadedTracks(): List<FullTrackInfo> = tracks
                override fun canLoadMoreTracks(): Boolean = canLoadMore
                override suspend fun loadMoreTracks(): Boolean = loadMoreResult
            },
            getSelectedQuality = { "1" },
            isRecordToDisk = { false },
        )
        try {
            manager.setShuffleEnabled(false)
            manager.setRepeatMode(repeatMode)
            manager.setInitialTrack(a)
            block(manager)
        } finally {
            manager.release()
            scope.cancel()
        }
    }

    @Test
    fun defaultRepeatModeIsAllAndCyclesAllOneOffAll() {
        assertEquals(PlaybackRepeatMode.ALL, PlaybackRepeatMode.DEFAULT)
        assertEquals(PlaybackRepeatMode.ALL, PlaybackRepeatMode.fromConfigValue(null))
        assertEquals(PlaybackRepeatMode.ALL, PlaybackRepeatMode.fromConfigValue("invalid"))
        assertEquals(PlaybackRepeatMode.ONE, PlaybackRepeatMode.ALL.next())
        assertEquals(PlaybackRepeatMode.OFF, PlaybackRepeatMode.ONE.next())
        assertEquals(PlaybackRepeatMode.ALL, PlaybackRepeatMode.OFF.next())
    }

    @Test
    fun repeatModePersistsAcrossQueueManagerInstances() = withConfigBackup {
        saveAppConfig(AppConfigKeys.PLAYER_REPEAT_MODE, "")
        val qm1 = PlaybackQueueManager()
        assertEquals(PlaybackRepeatMode.ALL, qm1.repeatMode)

        assertEquals(PlaybackRepeatMode.ONE, qm1.cycleRepeatMode())
        assertEquals(PlaybackRepeatMode.ONE, PlaybackQueueManager().repeatMode)

        assertEquals(PlaybackRepeatMode.OFF, qm1.cycleRepeatMode())
        assertEquals(PlaybackRepeatMode.OFF, PlaybackQueueManager().repeatMode)

        assertEquals(PlaybackRepeatMode.ALL, qm1.cycleRepeatMode())
        assertEquals(PlaybackRepeatMode.ALL, PlaybackQueueManager().repeatMode)
    }

    @Test
    fun repeatOneRestartsCurrentTrackOnNaturalEndAndSkipsEarlyAutoAdvance() = fixture(
        repeatMode = PlaybackRepeatMode.ONE,
    ) { manager ->
        assertTrue(manager.shouldSkipEarlyAutoAdvance())

        manager.advanceAfterTrackEnd(a.id, crossfadeMs = 3000L, finished = true)
        assertEquals(a.id, manager.trackId)
        assertEquals(a.title, manager.trackTitle)
    }

    @Test
    fun repeatOneAdvancesOnManualNextAndOnStreamError() = fixture(
        repeatMode = PlaybackRepeatMode.ONE,
    ) { manager ->
        manager.playNextTrack(source = TrackPlaySource.NEXT)
        assertEquals(b.id, manager.trackId)

        manager.advanceAfterTrackEnd(b.id, crossfadeMs = 0L, finished = false)
        assertEquals(c.id, manager.trackId)
    }

    @Test
    fun repeatOneKeepsInsertedUpNextTrackAndPreservesPendingQueue() = fixture(
        repeatMode = PlaybackRepeatMode.ONE,
    ) { manager ->
        manager.addToUpNext(queued)
        manager.addToUpNext(c)
        manager.playNextTrack()
        assertEquals(queued, manager.upNextQueue.state.current?.track)
        assertEquals(listOf(c), manager.upNextQueue.state.pending.map { it.track })

        manager.advanceAfterTrackEnd(queued.id, crossfadeMs = 0L, finished = true)
        assertEquals(queued.id, manager.trackId)
        assertEquals(queued, manager.upNextQueue.state.current?.track)
        assertEquals(listOf(c), manager.upNextQueue.state.pending.map { it.track })
    }

    @Test
    fun repeatOneInWaveModeRepeatsTrackWithoutAdvancingWave() = withConfigBackup {
        val w1 = FullTrackInfo(id = "w1", title = "W1")
        val w2 = FullTrackInfo(id = "w2", title = "W2")
        var waveFinishedCalls = 0
        val scope = CoroutineScope(SupervisorJob() + DeferredDispatcher())
        val manager = PlaybackManager(
            scope = scope,
            repository = MusicRepository(),
            getMusicStoragePath = { "" },
            getSelectedQuality = { "1" },
            isRecordToDisk = { false },
            getLoadedTracks = { emptyList() },
            isWaveMode = { true },
            onWaveTrackFinished = { waveFinishedCalls++ },
            getWaveTracks = { listOf(w1, w2) },
            getWaveCurrentIndex = { 0 },
            getNextWaveTrack = { w2 },
        )
        try {
            manager.setRepeatMode(PlaybackRepeatMode.ONE)
            manager.setInitialTrack(w1)

            manager.advanceAfterTrackEnd(w1.id, crossfadeMs = 0L, finished = true)
            assertEquals(w1.id, manager.trackId)
            assertEquals(0, waveFinishedCalls)
        } finally {
            manager.release()
            scope.cancel()
        }
    }

    @Test
    fun repeatOffStopsAtEndOfSequentialPlaylistAndDisablesWrapSwipe() = fixture(
        tracks = listOf(a, b, c),
        canLoadMore = false,
        repeatMode = PlaybackRepeatMode.OFF,
    ) { manager ->
        assertNull(manager.planSwipe(previous = true))
        assertFalse(manager.shouldSkipEarlyAutoAdvance())

        manager.setInitialTrack(c)
        assertNull(manager.calculateNextTrackCandidate())
        assertNull(manager.planSwipe(previous = false))
        assertTrue(manager.shouldSkipEarlyAutoAdvance())

        manager.advanceAfterTrackEnd(c.id, crossfadeMs = 0L, finished = true)
        assertEquals(c.id, manager.trackId)
        assertFalse(manager.isPlaying)
        assertFalse(manager.isPaused)
        assertEquals(0L, manager.positionMs)
    }

    @Test
    fun repeatOffStopsAtEndOfShuffleCycle() = fixture(
        tracks = listOf(a, b),
        canLoadMore = false,
        repeatMode = PlaybackRepeatMode.OFF,
    ) { manager ->
        manager.setShuffleEnabled(true)
        manager.queueManager.recordPlayedInCycle(a.id)
        manager.setInitialTrack(b)

        assertNull(manager.calculateNextTrackCandidate())
        assertTrue(manager.shouldSkipEarlyAutoAdvance())

        manager.advanceAfterTrackEnd(b.id, crossfadeMs = 0L, finished = true)
        assertEquals(b.id, manager.trackId)
        assertFalse(manager.isPlaying)
    }

    @Test
    fun repeatOffManualNextAtEndWithNoMorePagesDoesNotWrap() = fixture(
        tracks = listOf(a, b),
        canLoadMore = true,
        loadMoreResult = false,
        dispatcher = Dispatchers.Unconfined,
        repeatMode = PlaybackRepeatMode.OFF,
    ) { manager ->
        manager.setInitialTrack(b)
        manager.playNextTrack(source = TrackPlaySource.NEXT)
        assertEquals(b.id, manager.trackId)
        assertFalse(manager.isNextLoading)
    }

    @Test
    fun repeatAllWrapsToFirstTrackWhenNoMorePagesCanLoad() = fixture(
        tracks = listOf(a, b, c),
        canLoadMore = false,
        repeatMode = PlaybackRepeatMode.ALL,
    ) { manager ->
        manager.setInitialTrack(c)
        assertEquals(a, manager.calculateNextTrackCandidate())
        assertFalse(manager.shouldSkipEarlyAutoAdvance())
        val swipe = assertNotNull(manager.planSwipe(previous = false))
        assertEquals(a, swipe.track)
    }

    @Test
    fun listenTrackerMarksCompletedWhenSkippedAfterRepeatOneCycle() {
        var now = 1_000L
        val tracker = PlaybackListenTracker(nowMs = { now })
        tracker.startConfirmedPlay("t1", null, "Artist", "Title", durationMs = 120_000L)

        now += 1_000L
        tracker.onProgressTick("t1", 120_000L, isPlaying = true, isPaused = false, isWaveEligible = false, isRecordThresholdEligible = false)
        repeat(60) {
            now += 2_000L
            tracker.onProgressTick("t1", 120_000L, isPlaying = true, isPaused = false, isWaveEligible = false, isRecordThresholdEligible = false)
        }
        tracker.recordRepeatCycleCompletion()

        val flushed = assertNotNull(
            tracker.flush(
                completed = false,
                endReason = PlaybackEndReason.USER_SKIP,
                fallbackDurationMs = 120_000L,
                isPlaying = true,
                isPaused = false,
                isForeground = true,
            )
        )
        assertTrue(flushed.details.completed)
        assertTrue(flushed.details.isValidCompletion)
        assertEquals(PlaybackEndReason.NATURAL_END, flushed.details.endReason)
        assertEquals(1, flushed.details.replayCount)
    }
}
