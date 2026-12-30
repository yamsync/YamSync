package io.github.audiz.player

import io.github.audiz.AudioPlayer
import io.github.audiz.api.MusicRepository
import io.github.audiz.models.FullTrackInfo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PausedSeekRegressionTest {

    // Имитирует Dispatchers.Main.immediate: запуск на текущем потоке выполняется синхронно,
    // что воспроизводит гонку seekTo() -> onPlaybackStarted -> pause() на Desktop.
    private class ImmediateDispatcher : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = false
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    private fun createSilentWav(durationSeconds: Int = 10): File {
        val sampleRate = 8000
        val channels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val dataSize = byteRate * durationSeconds
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(byteRate)
            putShort((channels * bitsPerSample / 8).toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray())
            putInt(dataSize)
        }.array()

        val file = Files.createTempFile("paused_seek_test_", ".wav").toFile()
        file.outputStream().use { out ->
            out.write(header)
            out.write(ByteArray(dataSize))
        }
        return file
    }

    @Test
    fun audioPlayerSeekWhilePausedDoesNotTriggerPlaybackStartedOrUnpause() {
        val wavFile = createSilentWav()
        val player = AudioPlayer()
        var startedCount = 0
        try {
            player.playFromFile(wavFile.absolutePath)
            player.pause()
            assertFalse(player.isPlaying())

            player.setOnPlaybackStartedListener { startedCount++ }

            player.seekTo(0L)
            assertEquals(0, startedCount, "seekTo on pause must not fire onPlaybackStarted")
            assertFalse(player.isPlaying(), "AudioPlayer must stay paused after seekTo(0)")
            assertEquals(0L, player.getCurrentPositionMs())

            player.seekTo(3_000L)
            assertEquals(0, startedCount, "Repeated seekTo on pause must not fire onPlaybackStarted")
            assertFalse(player.isPlaying(), "AudioPlayer must stay paused after seekTo(3000)")
            assertEquals(3_000L, player.getCurrentPositionMs())

            assertTrue(player.resume())
            assertTrue(player.isPlaying(), "AudioPlayer must resume after paused seek")
        } finally {
            player.release()
            wavFile.delete()
        }
    }

    @Test
    fun playbackManagerPrevAndSeekWhilePausedKeepPauseWithoutSplitBrain() {
        val wavFile = createSilentWav()
        val track = FullTrackInfo(id = "local:${wavFile.absolutePath}", title = "Test", durationMs = 10_000L)
        val nextTrack = FullTrackInfo(id = "next", title = "Next", durationMs = 10_000L)
        val scope = CoroutineScope(SupervisorJob() + ImmediateDispatcher())
        val manager = PlaybackManager(
            scope = scope,
            repository = MusicRepository(),
            getMusicStoragePath = { "" },
            getSelectedQuality = { "1" },
            isRecordToDisk = { false },
            getLoadedTracks = { listOf(track, nextTrack) },
        )
        try {
            manager.setInitialTrack(track)
            manager.audioPlayer.playFromFile(wavFile.absolutePath)
            assertTrue(manager.isPlaying)
            assertFalse(manager.isPaused)

            manager.pause()
            assertTrue(manager.isPaused)
            assertFalse(manager.audioPlayer.isPlaying())

            manager.updatePolledPosition(8_000L)
            manager.playPrevTrack()

            assertEquals(track.id, manager.trackId)
            assertEquals(0L, manager.positionMs)
            assertTrue(manager.isPaused, "Rewinding via Prev while paused must keep PlaybackManager paused")
            assertFalse(manager.audioPlayer.isPlaying(), "AudioPlayer must stay paused after Prev rewind")

            manager.seekTo(4_000L)
            assertEquals(4_000L, manager.positionMs)
            assertTrue(manager.isPaused, "Seeking while paused must keep PlaybackManager paused")
            assertFalse(manager.audioPlayer.isPlaying(), "AudioPlayer must stay paused after seekTo")
        } finally {
            manager.release()
            scope.cancel()
            wavFile.delete()
        }
    }
}
