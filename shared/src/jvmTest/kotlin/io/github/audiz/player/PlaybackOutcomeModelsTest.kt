package io.github.audiz.player

import io.github.audiz.wave.TrackListenVerdict
import io.github.audiz.wave.classifyTrackListen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackOutcomeModelsTest {

    @Test
    fun seekForwardIntoOutroDoesNotCountAsValidCompletion() {
        assertFalse(
            isValidTrackCompletion(
                listenedMs = 5_000L,
                durationMs = 240_000L,
                completed = true,
                seekForwardCount = 1,
            )
        )
        assertEquals(
            TrackListenVerdict.SKIP_NOT_IN_MOOD,
            classifyTrackListen(
                listenedMs = 5_000L,
                durationMs = 240_000L,
                completed = true,
                seekForwardCount = 1,
            )
        )
    }

    @Test
    fun realListeningCountsAsCompletionEvenAfterSeeks() {
        assertTrue(
            isValidTrackCompletion(
                listenedMs = 170_000L,
                durationMs = 240_000L,
                completed = true,
                seekForwardCount = 2,
            )
        )
        assertEquals(
            TrackListenVerdict.POSITIVE_VIBE,
            classifyTrackListen(
                listenedMs = 170_000L,
                durationMs = 240_000L,
                completed = true,
                seekForwardCount = 2,
            )
        )
    }

    @Test
    fun naturalShortListenWithoutSeekForwardCountsIfAboveSkipCutoff() {
        assertTrue(
            isValidTrackCompletion(
                listenedMs = 70_000L,
                durationMs = 240_000L,
                completed = true,
                seekForwardCount = 0,
            )
        )
        assertFalse(
            isValidTrackCompletion(
                listenedMs = 10_000L,
                durationMs = 240_000L,
                completed = true,
                seekForwardCount = 0,
            )
        )
    }

    @Test
    fun trackPlayStatsIgnoresNonUserSkipEndReasons() = runBlocking {
        val scope = CoroutineScope(coroutineContext + Job())
        var now = 1_700_000_000_000L
        val store = TrackPlayStatsStore(
            scope = scope,
            getMusicStoragePath = { "" },
            readStorage = { null },
            writeStorage = { _, _ -> true },
            nowMs = { now },
        )
        try {
            val ignoredReasons = listOf(
                PlaybackEndReason.STREAM_ERROR,
                PlaybackEndReason.STOPPED_OR_CLOSED,
                PlaybackEndReason.FOCUS_LOSS,
                PlaybackEndReason.USER_PICKED_OTHER,
                PlaybackEndReason.NOT_IN_MOOD,
            )
            ignoredReasons.forEachIndexed { idx, reason ->
                val id = "yt:err$idx"
                store.recordPlay(id, title = "Track $idx", artist = "Artist", durationMs = 200_000L)
                store.recordOutcome(id, listenedMs = 5_000L, durationMs = 200_000L, completed = false, endReason = reason)
                now += 10_000L
            }
            val ignoredEntries = store.exportEntries()
            assertEquals(5, ignoredEntries.size)
            assertTrue(ignoredEntries.all { it.skipCount == 0 && it.completedCount == 0 })

            store.recordPlay("yt:skip", title = "Skipped", artist = "Artist", durationMs = 200_000L)
            store.recordOutcome(
                trackId = "yt:skip",
                listenedMs = 5_000L,
                durationMs = 200_000L,
                completed = false,
                endReason = PlaybackEndReason.USER_SKIP,
            )
            val skipped = store.exportEntries().first { it.trackId == "yt:skip" }
            assertEquals(1, skipped.skipCount)
            assertEquals(0, skipped.completedCount)

            store.recordPlay("yt:seekoutro", title = "OutroSeek", artist = "Artist", durationMs = 200_000L)
            store.recordOutcome(
                trackId = "yt:seekoutro",
                listenedMs = 5_000L,
                durationMs = 200_000L,
                completed = true,
                endReason = PlaybackEndReason.NATURAL_END,
                seekForwardCount = 1,
            )
            val outroSeek = store.exportEntries().first { it.trackId == "yt:seekoutro" }
            assertEquals(0, outroSeek.completedCount)
            assertEquals(0, outroSeek.skipCount)
        } finally {
            store.close()
            scope.cancel()
        }
    }
}
