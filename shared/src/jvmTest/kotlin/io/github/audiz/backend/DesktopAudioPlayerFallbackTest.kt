package io.github.audiz.backend

import io.github.audiz.AudioPlayer
import io.github.audiz.DesktopBackends
import io.github.audiz.dsp.EqualizerEngine
import io.github.audiz.dsp.TrackAudioFeatures
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DesktopAudioPlayerFallbackTest {

    private class FakeBackend(
        override val name: String,
        private val callback: AudioBackendCallback,
        private val available: Boolean = true,
        private val onPlayBehavior: (FakeBackend, PlaybackSource, Long, Long, Boolean) -> Unit = { backend, _, sessionId, _, startPaused ->
            backend.playing = !startPaused
            if (!startPaused) {
                callback.onPlaybackStarted(sessionId)
            }
        },
    ) : AudioBackend {
        val playCalls = mutableListOf<PlaybackSource>()
        val seekCalls = mutableListOf<Long>()
        var playing: Boolean = false
        var posMs: Long = 0L

        override fun isAvailable(): Boolean = available

        override fun play(
            source: PlaybackSource,
            sessionId: Long,
            seekPosMs: Long,
            crossfadeMs: Long,
            startPaused: Boolean,
        ) {
            playCalls.add(source)
            posMs = seekPosMs
            onPlayBehavior(this, source, sessionId, seekPosMs, startPaused)
        }

        override fun pause() {
            playing = false
        }

        override fun resume(resumePosMs: Long) {
            posMs = resumePosMs
            playing = true
        }

        override fun stop() {
            playing = false
        }

        override fun seekTo(positionMs: Long) {
            posMs = positionMs
            seekCalls.add(positionMs)
        }

        override fun setVolume(volume: Float) {}
        override fun getDurationMs(): Long = 180_000L
        override fun getCurrentPositionMs(): Long = posMs
        override fun isPlaying(): Boolean = playing
        override fun snapshotAudioFeatures(): TrackAudioFeatures? = null
        override fun release() {
            playing = false
        }
    }

    @AfterTest
    fun tearDown() {
        if (EqualizerEngine.isEnabled) {
            EqualizerEngine.setEnabled(false)
        }
    }

    @Test
    fun urlPlaybackWithoutFfmpegDoesNotLoopWhenJavaFxFails() {
        lateinit var javaFx: FakeBackend
        lateinit var ffmpeg: FakeBackend
        lateinit var jlayer: FakeBackend
        lateinit var sysProc: FakeBackend

        val player = AudioPlayer(
            backendFactory = { cb ->
                javaFx = FakeBackend("JavaFX Media", cb) { _, _, sid, _, _ ->
                    cb.onError(sid, "MEDIA_UNSUPPORTED: format error", canFallback = true)
                }
                ffmpeg = FakeBackend("FFmpeg + JavaSound AudioPump", cb, available = false) { _, _, sid, _, _ ->
                    cb.onError(sid, "ffmpeg not found", canFallback = true)
                }
                jlayer = FakeBackend("JLayer + JavaSound", cb)
                sysProc = FakeBackend("System Process", cb, available = false)
                DesktopBackends(javaFx, ffmpeg, jlayer, sysProc)
            },
            hasFfmpegProvider = { false },
            hasSystemPlayerProvider = { false },
            isJavaFxAvailableProvider = { true },
        )

        val errors = mutableListOf<String>()
        player.setOnErrorListener { errors.add(it) }

        try {
            player.playFromUrl("http://127.0.0.1:12345/stream/1001.m4a?quality=2")

            assertEquals(1, javaFx.playCalls.size)
            assertEquals(0, ffmpeg.playCalls.size)
            assertEquals(1, errors.size)
            assertFalse(player.isPlaying())
        } finally {
            player.release()
        }
    }

    @Test
    fun urlPlaybackWithoutFfmpegWithFlacOrEqualizerDoesNotLoopIntoFfmpeg() {
        lateinit var javaFx: FakeBackend
        lateinit var ffmpeg: FakeBackend

        val player = AudioPlayer(
            backendFactory = { cb ->
                javaFx = FakeBackend("JavaFX Media", cb)
                ffmpeg = FakeBackend("FFmpeg + JavaSound AudioPump", cb, available = false) { _, _, sid, _, _ ->
                    cb.onError(sid, "ffmpeg not found", canFallback = true)
                }
                DesktopBackends(
                    javaFx = javaFx,
                    ffmpegPump = ffmpeg,
                    jlayer = FakeBackend("JLayer + JavaSound", cb),
                    systemProcess = FakeBackend("System Process", cb, available = false),
                )
            },
            hasFfmpegProvider = { false },
            hasSystemPlayerProvider = { false },
            isJavaFxAvailableProvider = { true },
        )

        val errors = mutableListOf<String>()
        player.setOnErrorListener { errors.add(it) }

        try {
            player.playFromUrl("http://127.0.0.1:12345/stream/1001.flac?quality=2")
            assertEquals(0, ffmpeg.playCalls.size)
            assertEquals(0, javaFx.playCalls.size)
            assertEquals(1, errors.size)
            assertFalse(player.isPlaying())

            EqualizerEngine.setEnabled(true)
            player.playFromUrl("http://127.0.0.1:12345/stream/1002.m4a?quality=1")
            assertEquals(0, ffmpeg.playCalls.size)
            assertEquals(1, javaFx.playCalls.size)
            assertEquals(1, errors.size)
        } finally {
            player.release()
        }
    }

    @Test
    fun localFlacFailureWithoutFfmpegDoesNotLoopAndDoesNotPoisonSubsequentM4aPlayback() {
        val rawFlac = Files.createTempFile("raw_flac_", ".flac").toFile().apply {
            writeBytes(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(), 0, 0, 0, 0))
        }
        val m4aFile = Files.createTempFile("sample_", ".m4a").toFile().apply {
            writeBytes(byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'M'.code.toByte(), '4'.code.toByte(), 'A'.code.toByte(), ' '.code.toByte()))
        }

        lateinit var javaFx: FakeBackend
        lateinit var ffmpeg: FakeBackend
        lateinit var jlayer: FakeBackend

        val player = AudioPlayer(
            backendFactory = { cb ->
                javaFx = FakeBackend("JavaFX Media", cb)
                ffmpeg = FakeBackend("FFmpeg + JavaSound AudioPump", cb, available = false) { _, _, sid, _, _ ->
                    cb.onError(sid, "ffmpeg not found", canFallback = true)
                }
                jlayer = FakeBackend("JLayer + JavaSound", cb) { _, _, sid, _, _ ->
                    cb.onError(sid, "UnsupportedAudioFileException", canFallback = true)
                }
                DesktopBackends(
                    javaFx = javaFx,
                    ffmpegPump = ffmpeg,
                    jlayer = jlayer,
                    systemProcess = FakeBackend("System Process", cb, available = false),
                )
            },
            hasFfmpegProvider = { false },
            hasSystemPlayerProvider = { false },
            isJavaFxAvailableProvider = { true },
        )

        val errors = mutableListOf<String>()
        player.setOnErrorListener { errors.add(it) }

        try {
            player.playFromFile(rawFlac.absolutePath)
            assertEquals(1, jlayer.playCalls.size)
            assertEquals(0, ffmpeg.playCalls.size)
            assertEquals(1, errors.size)

            player.playFromFile(m4aFile.absolutePath)
            assertEquals(1, javaFx.playCalls.size)
            assertEquals(1, jlayer.playCalls.size)
            assertEquals(0, ffmpeg.playCalls.size)
            assertEquals(1, errors.size)
        } finally {
            player.release()
            rawFlac.delete()
            m4aFile.delete()
        }
    }

    @Test
    fun localFlacMp4WithoutFfmpegSkipsJLayerAndFailsCleanly() {
        val flacMp4 = Files.createTempFile("hq_mp4_", ".flac").toFile().apply {
            writeBytes(byteArrayOf(0, 0, 0, 16, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'M'.code.toByte(), '4'.code.toByte(), 'A'.code.toByte(), ' '.code.toByte()))
        }

        lateinit var javaFx: FakeBackend
        lateinit var ffmpeg: FakeBackend
        lateinit var jlayer: FakeBackend

        val player = AudioPlayer(
            backendFactory = { cb ->
                javaFx = FakeBackend("JavaFX Media", cb)
                ffmpeg = FakeBackend("FFmpeg + JavaSound AudioPump", cb, available = false)
                jlayer = FakeBackend("JLayer + JavaSound", cb)
                DesktopBackends(
                    javaFx = javaFx,
                    ffmpegPump = ffmpeg,
                    jlayer = jlayer,
                    systemProcess = FakeBackend("System Process", cb, available = false),
                )
            },
            hasFfmpegProvider = { false },
            hasSystemPlayerProvider = { false },
            isJavaFxAvailableProvider = { true },
        )

        val errors = mutableListOf<String>()
        player.setOnErrorListener { errors.add(it) }

        try {
            player.playFromFile(flacMp4.absolutePath)
            assertEquals(0, jlayer.playCalls.size)
            assertEquals(0, javaFx.playCalls.size)
            assertEquals(0, ffmpeg.playCalls.size)
            assertEquals(1, errors.size)
            assertFalse(player.isPlaying())
        } finally {
            player.release()
            flacMp4.delete()
        }
    }

    @Test
    fun seekWhilePausedOnJavaFxStreamWithoutFfmpegSeeksInPlaceWithoutFfmpeg() {
        lateinit var javaFx: FakeBackend
        lateinit var ffmpeg: FakeBackend

        val player = AudioPlayer(
            backendFactory = { cb ->
                javaFx = FakeBackend("JavaFX Media", cb)
                ffmpeg = FakeBackend("FFmpeg + JavaSound AudioPump", cb, available = false) { _, _, sid, _, _ ->
                    cb.onError(sid, "ffmpeg not found", canFallback = true)
                }
                DesktopBackends(
                    javaFx = javaFx,
                    ffmpegPump = ffmpeg,
                    jlayer = FakeBackend("JLayer + JavaSound", cb),
                    systemProcess = FakeBackend("System Process", cb, available = false),
                )
            },
            hasFfmpegProvider = { false },
            hasSystemPlayerProvider = { false },
            isJavaFxAvailableProvider = { true },
        )

        val errors = mutableListOf<String>()
        player.setOnErrorListener { errors.add(it) }

        try {
            player.playFromUrl("http://127.0.0.1:12345/stream/1003.m4a?quality=1")
            player.pause()
            player.seekTo(42_000L)

            assertEquals(listOf(42_000L), javaFx.seekCalls)
            assertEquals(0, ffmpeg.playCalls.size)
            assertEquals(0, errors.size)
            assertFalse(player.isPlaying())
            assertEquals(42_000L, player.getCurrentPositionMs())
        } finally {
            player.release()
        }
    }

    @Test
    fun ffmpegFallbackErrorAdvancesOnceToJavaFxAndThenStops() {
        lateinit var javaFx: FakeBackend
        lateinit var ffmpeg: FakeBackend

        val player = AudioPlayer(
            backendFactory = { cb ->
                javaFx = FakeBackend("JavaFX Media", cb) { _, _, sid, _, _ ->
                    cb.onError(sid, "JavaFX decode failed", canFallback = true)
                }
                ffmpeg = FakeBackend("FFmpeg + JavaSound AudioPump", cb) { _, _, sid, _, _ ->
                    cb.onError(sid, "ffmpeg not found", canFallback = true)
                }
                DesktopBackends(
                    javaFx = javaFx,
                    ffmpegPump = ffmpeg,
                    jlayer = FakeBackend("JLayer + JavaSound", cb),
                    systemProcess = FakeBackend("System Process", cb, available = false),
                )
            },
            hasFfmpegProvider = { true },
            hasSystemPlayerProvider = { false },
            isJavaFxAvailableProvider = { true },
        )

        val errors = mutableListOf<String>()
        player.setOnErrorListener { errors.add(it) }

        try {
            player.playFromUrl("http://127.0.0.1:12345/stream/1004.m4a?quality=1")

            assertEquals(1, ffmpeg.playCalls.size)
            assertEquals(1, javaFx.playCalls.size)
            assertEquals(1, errors.size)
            assertFalse(player.isPlaying())
        } finally {
            player.release()
        }
    }
}
