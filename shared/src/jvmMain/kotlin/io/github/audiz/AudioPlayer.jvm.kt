package io.github.audiz

import io.github.audiz.backend.*
import io.github.audiz.dsp.AudioVisualizer
import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.util.AppLogger
import io.github.audiz.util.AudioHeaderParser
import java.io.File
import java.util.Collections

internal data class DesktopBackends(
    val javaFx: AudioBackend,
    val ffmpegPump: AudioBackend,
    val jlayer: AudioBackend,
    val systemProcess: AudioBackend,
)

actual class AudioPlayer internal constructor(
    backendFactory: (AudioBackendCallback) -> DesktopBackends,
    private val hasFfmpegProvider: () -> Boolean,
    private val hasSystemPlayerProvider: () -> Boolean,
    private val isJavaFxAvailableProvider: () -> Boolean,
) {
    actual constructor() : this(
        backendFactory = { cb ->
            DesktopBackends(
                javaFx = JavaFxAudioBackend(cb),
                ffmpegPump = FfmpegAudioPumpBackend(cb),
                jlayer = JLayerAudioBackend(cb),
                systemProcess = SystemProcessAudioBackend(cb),
            )
        },
        hasFfmpegProvider = FfmpegUtils::hasFfmpeg,
        hasSystemPlayerProvider = { FfmpegUtils.findSystemPlayer() != null },
        isJavaFxAvailableProvider = JavaFxAudioBackend.JavaFxInitializer::isAvailable,
    )

    private data class FallbackSessionState(
        val sessionId: Long,
        val source: PlaybackSource,
        val seekPosMs: Long,
        val startPaused: Boolean,
        val remaining: ArrayDeque<DesktopBackendKind>,
    )

    private val sessionLock = Any()
    private var fallbackSession: FallbackSessionState? = null

    private val callback: AudioBackendCallback = object : AudioBackendCallback {
        override fun onPlaybackStarted(sessionId: Long) {
            // Игнорируем коллбэк на паузе (например, при seek на паузе), иначе PlaybackManager
            // синхронно снимет паузу через Main.immediate при остановленном бэкенде.
            if (sessionId == currentSessionId && !isPausedState) {
                isPlayingState = true
                isPausedState = false
                onPlaybackStartedListener?.invoke()
            }
        }

        override fun onCompletion(sessionId: Long) {
            if (sessionId == currentSessionId) {
                isPlayingState = false
                isPausedState = false
                currentPositionMs = durationMs
                onCompletionListener?.invoke()
            }
        }

        override fun onError(sessionId: Long, error: String, canFallback: Boolean) {
            val stateToFallback: Pair<String, FallbackSessionState>? = synchronized(sessionLock) {
                if (sessionId != currentSessionId) return
                val failedName = activeBackend?.name ?: "AudioBackend"
                val state = if (canFallback) {
                    fallbackSession?.takeIf { it.sessionId == sessionId }
                } else {
                    null
                }
                if (state != null && state.remaining.isNotEmpty()) {
                    failedName to state
                } else {
                    fallbackSession = null
                    activeBackend = null
                    isPlayingState = false
                    null
                }
            }

            if (stateToFallback != null) {
                val (failedName, state) = stateToFallback
                launchNextBackend(
                    sessionId = sessionId,
                    source = state.source,
                    seekPosMs = state.seekPosMs,
                    crossfadeMs = 0L,
                    startPaused = state.startPaused,
                    previousFailure = "$failedName: $error",
                )
            } else {
                onErrorListener?.invoke(error)
            }
        }

        override fun onNearEnd(sessionId: Long) {
            if (sessionId == currentSessionId) {
                AppLogger.d("AudioPlayer", "📻 Достигнут порог конца трека, вызываем onNearEndListener")
                try {
                    onNearEndListener?.invoke()
                } catch (_: Exception) {}
            }
        }
    }

    private val backends: DesktopBackends = backendFactory(callback)
    private val javaFxBackend: AudioBackend = backends.javaFx
    private val ffmpegPumpBackend: AudioBackend = backends.ffmpegPump
    private val jlayerBackend: AudioBackend = backends.jlayer
    private val systemProcessBackend: AudioBackend = backends.systemProcess

    @Volatile private var activeBackend: AudioBackend? = null

    @Volatile private var currentSessionId: Long = 0L
    @Volatile private var durationMs: Long = 0L
    @Volatile private var currentPositionMs: Long = 0L
    @Volatile private var isPlayingState: Boolean = false
    @Volatile private var isPausedState: Boolean = false
    @Volatile private var isSeekingFlag: Boolean = false

    @Volatile private var currentVolume: Float = 1f
    @Volatile private var currentTrackGain: Float = 1f
    private var currentFile: File? = null
    @Volatile private var currentStreamUrl: String? = null
    private val tempPlaybackFiles = Collections.synchronizedList(mutableListOf<File>())

    @Volatile private var onCompletionListener: (() -> Unit)? = null
    @Volatile private var onInterruptionListener: ((shouldPause: Boolean, canResume: Boolean) -> Unit)? = null
    @Volatile private var onNearEndListener: (() -> Unit)? = null
    @Volatile private var onErrorListener: ((String) -> Unit)? = null
    @Volatile private var onPlaybackStartedListener: (() -> Unit)? = null

    private fun backendFor(kind: DesktopBackendKind): AudioBackend = when (kind) {
        DesktopBackendKind.FFMPEG -> ffmpegPumpBackend
        DesktopBackendKind.JAVAFX -> javaFxBackend
        DesktopBackendKind.JLAYER -> jlayerBackend
        DesktopBackendKind.SYSTEM_PROCESS -> systemProcessBackend
    }

    private fun isBackendAvailable(kind: DesktopBackendKind): Boolean = when (kind) {
        DesktopBackendKind.FFMPEG -> hasFfmpegProvider()
        DesktopBackendKind.JAVAFX -> isJavaFxAvailableProvider()
        DesktopBackendKind.JLAYER -> jlayerBackend.isAvailable()
        DesktopBackendKind.SYSTEM_PROCESS -> hasSystemPlayerProvider()
    }

    private fun missingCodecMessage(source: PlaybackSource): String = when (source) {
        is PlaybackSource.Url ->
            "Не удалось воспроизвести аудиопоток: отсутствуют необходимые кодеки (установите ffmpeg)"
        is PlaybackSource.LocalFile ->
            "Не удалось воспроизвести файл: отсутствуют необходимые кодеки"
    }

    private fun startSession(
        sessionId: Long,
        source: PlaybackSource,
        candidates: List<DesktopBackendKind>,
        seekPosMs: Long,
        crossfadeMs: Long,
        startPaused: Boolean,
    ) {
        synchronized(sessionLock) {
            if (sessionId != currentSessionId) return
            fallbackSession = FallbackSessionState(
                sessionId = sessionId,
                source = source,
                seekPosMs = seekPosMs,
                startPaused = startPaused,
                remaining = ArrayDeque(candidates),
            )
        }
        launchNextBackend(
            sessionId = sessionId,
            source = source,
            seekPosMs = seekPosMs,
            crossfadeMs = crossfadeMs,
            startPaused = startPaused,
            previousFailure = null,
        )
    }

    private fun launchNextBackend(
        sessionId: Long,
        source: PlaybackSource,
        seekPosMs: Long,
        crossfadeMs: Long,
        startPaused: Boolean,
        previousFailure: String?,
    ) {
        while (true) {
            val nextKind = synchronized(sessionLock) {
                if (sessionId != currentSessionId) return
                val state = fallbackSession?.takeIf { it.sessionId == sessionId } ?: return
                state.remaining.removeFirstOrNull()
            } ?: break

            if (!isBackendAvailable(nextKind)) continue

            val nextBackend = backendFor(nextKind)
            val stillCurrent = synchronized(sessionLock) {
                if (sessionId != currentSessionId) {
                    false
                } else {
                    activeBackend = nextBackend
                    true
                }
            }
            if (!stillCurrent) return

            if (previousFailure != null) {
                AppLogger.e("AudioPlayer", "Ошибка в $previousFailure, переключаемся на ${nextBackend.name}...")
            } else {
                AppLogger.d("AudioPlayer", "Воспроизведение через ${nextBackend.name} (crossfade=${crossfadeMs}ms)")
            }
            nextBackend.setExpectedDurationMs(durationMs)
            nextBackend.setVolume(currentVolume)
            nextBackend.setTrackGain(currentTrackGain)
            nextBackend.play(source, sessionId, seekPosMs, crossfadeMs, startPaused = startPaused)
            if (startPaused && nextKind != DesktopBackendKind.FFMPEG && nextKind != DesktopBackendKind.JAVAFX) {
                pause()
            }
            return
        }

        val shouldNotifyError = synchronized(sessionLock) {
            if (sessionId != currentSessionId) {
                false
            } else {
                fallbackSession = null
                activeBackend = null
                isPlayingState = false
                true
            }
        }
        if (shouldNotifyError) {
            val errorMessage = previousFailure ?: missingCodecMessage(source)
            AppLogger.e("AudioPlayer", "Не удалось воспроизвести источник: $errorMessage")
            onErrorListener?.invoke(errorMessage)
        }
    }

    private fun createSecureTempFile(prefix: String, suffix: String): File {
        return try {
            java.nio.file.Files.createTempFile(prefix, suffix).toFile().apply {
                setReadable(true, true)
                setWritable(true, true)
            }
        } catch (_: Throwable) {
            File.createTempFile(prefix, suffix).apply {
                setReadable(true, true)
                setWritable(true, true)
            }
        }
    }

    private fun registerTempFile(file: File): File {
        tempPlaybackFiles.add(file)
        return file
    }

    private fun prepareForNewPlayback(crossfadeMs: Long) {
        if (crossfadeMs <= 0L) {
            stop()
        } else {
            durationMs = 0L
            currentPositionMs = 0L
        }
    }

    actual fun playFromBytes(bytes: ByteArray) = playFromBytes(bytes, 0L)

    actual fun playFromBytes(bytes: ByteArray, crossfadeMs: Long) {
        prepareForNewPlayback(crossfadeMs)
        val ext = when {
            bytes.size >= 8 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
                    bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte() -> ".m4a"
            bytes.size >= 4 && bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() &&
                    bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte() -> ".flac"
            else -> ".mp3"
        }
        try {
            val tmp = createSecureTempFile("ya_stream_", ext)
            tmp.deleteOnExit()
            tmp.writeBytes(bytes)
            registerTempFile(tmp)
            playFileInternal(tmp, crossfadeMs)
        } catch (e: Exception) {
            AppLogger.e("AudioPlayer", "Ошибка сохранения потока во временный файл: ${e.message}", e)
            isPlayingState = false
            onErrorListener?.invoke("Ошибка подготовки временного аудиофайла: ${e.message}")
        }
    }

    actual fun playFromFile(filePath: String) = playFromFile(filePath, 0L)

    actual fun playFromFile(filePath: String, crossfadeMs: Long) {
        prepareForNewPlayback(crossfadeMs)
        val cleanPath = filePath.trim().removePrefix("local:").removePrefix("file://").removePrefix("file:")
        val resolvedPath = resolveLocalPath(cleanPath)
        var file = File(resolvedPath)
        if (!file.exists()) {
            file = File(cleanPath)
        }
        if (!file.exists()) {
            file = File(filePath)
        }
        if (!file.exists()) {
            AppLogger.w("AudioPlayer", "Файл не найден: $filePath (разрешенный: $resolvedPath)")
            isPlayingState = false
            onErrorListener?.invoke("Локальный файл не найден: $resolvedPath")
            return
        }
        playFileInternal(file, crossfadeMs)
    }

    actual fun playFromUrl(url: String) = playFromUrl(url, 0L)

    actual fun playFromUrl(url: String, crossfadeMs: Long) {
        prepareForNewPlayback(crossfadeMs)
        val sessionId = ++currentSessionId
        isPlayingState = true
        isPausedState = false
        currentFile = null
        currentStreamUrl = url
        currentPositionMs = 0L
        durationMs = 0L

        startSession(
            sessionId = sessionId,
            source = PlaybackSource.Url(url),
            candidates = DesktopBackendPlanner.candidateOrderForUrl(url),
            seekPosMs = 0L,
            crossfadeMs = crossfadeMs,
            startPaused = false,
        )
    }

    private fun playFileInternal(file: File, crossfadeMs: Long = 0L) {
        val sessionId = ++currentSessionId
        isPlayingState = true
        isPausedState = false
        currentFile = file
        currentStreamUrl = null
        currentPositionMs = 0L
        durationMs = AudioHeaderParser.extractAudioDuration(file)

        val playFile = FfmpegUtils.preparePlayableFile(file, ::createSecureTempFile)
        if (playFile != file) {
            registerTempFile(playFile)
        }

        val format = DesktopBackendPlanner.detectLocalFileFormat(playFile)
        startSession(
            sessionId = sessionId,
            source = PlaybackSource.LocalFile(playFile),
            candidates = DesktopBackendPlanner.candidateOrderForFile(format),
            seekPosMs = 0L,
            crossfadeMs = crossfadeMs,
            startPaused = false,
        )
    }

    actual fun pause() {
        val pausedPos = getCurrentPositionMs()
        currentPositionMs = pausedPos
        isPausedState = true
        isPlayingState = false
        AudioVisualizer.reset()
        activeBackend?.pause()
    }

    actual fun resume(): Boolean {
        val resumePos = currentPositionMs
        isPlayingState = true
        isPausedState = false
        activeBackend?.resume(resumePos)
        return true
    }

    actual fun stop() {
        synchronized(sessionLock) {
            currentSessionId++
            fallbackSession = null
        }
        AudioVisualizer.reset()

        val filesToDelete = if (isSeekingFlag) {
            emptyList()
        } else {
            synchronized(tempPlaybackFiles) {
                val list = tempPlaybackFiles.toList()
                tempPlaybackFiles.clear()
                list
            }
        }

        activeBackend?.stop()
        javaFxBackend.stop()
        ffmpegPumpBackend.stop()
        jlayerBackend.stop()
        systemProcessBackend.stop()
        activeBackend = null

        for (f in filesToDelete) {
            try {
                if (f.exists()) f.delete()
            } catch (_: Exception) {}
        }

        isPlayingState = false
        isPausedState = false
        currentPositionMs = 0L
        if (!isSeekingFlag) {
            durationMs = 0L
            currentStreamUrl = null
            currentFile = null
        }
    }

    actual fun isPlaying(): Boolean = activeBackend?.isPlaying() ?: (isPlayingState && !isPausedState)

    actual fun getDurationMs(): Long {
        val backendDur = activeBackend?.getDurationMs() ?: 0L
        if (backendDur > 0L) return backendDur
        return durationMs
    }

    actual fun getCurrentPositionMs(): Long {
        if (isPausedState) return currentPositionMs
        val backendPos = activeBackend?.getCurrentPositionMs() ?: 0L
        if (backendPos > 0L) {
            currentPositionMs = backendPos
            return backendPos
        }
        return currentPositionMs
    }

    actual fun seekTo(positionMs: Long) {
        val targetMs = positionMs.coerceAtLeast(0L)
        currentPositionMs = targetMs
        AudioVisualizer.clearDelayQueue()

        val backend = activeBackend
        if (backend == javaFxBackend) {
            javaFxBackend.seekTo(targetMs)
            return
        }

        val url = currentStreamUrl
        if (url != null) {
            val wasPaused = isPausedState
            isSeekingFlag = true
            try {
                stop()
                val sessionId = ++currentSessionId
                currentStreamUrl = url
                isPlayingState = !wasPaused
                isPausedState = wasPaused
                currentPositionMs = targetMs
                startSession(
                    sessionId = sessionId,
                    source = PlaybackSource.Url(url),
                    candidates = DesktopBackendPlanner.candidateOrderForUrl(url),
                    seekPosMs = targetMs,
                    crossfadeMs = 0L,
                    startPaused = wasPaused,
                )
            } finally {
                isSeekingFlag = false
            }
            return
        }

        val file = currentFile
        if (file != null && file.exists()) {
            val wasPaused = isPausedState
            isSeekingFlag = true
            try {
                stop()
                val sessionId = ++currentSessionId
                currentFile = file
                isPlayingState = !wasPaused
                isPausedState = wasPaused
                currentPositionMs = targetMs

                val playFile = FfmpegUtils.preparePlayableFile(file, ::createSecureTempFile)
                if (playFile != file) {
                    registerTempFile(playFile)
                }
                val format = DesktopBackendPlanner.detectLocalFileFormat(playFile)
                startSession(
                    sessionId = sessionId,
                    source = PlaybackSource.LocalFile(playFile),
                    candidates = DesktopBackendPlanner.candidateOrderForFile(format),
                    seekPosMs = targetMs,
                    crossfadeMs = 0L,
                    startPaused = wasPaused,
                )
            } finally {
                isSeekingFlag = false
            }
        }
    }

    actual fun setVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 1f)
        javaFxBackend.setVolume(currentVolume)
        ffmpegPumpBackend.setVolume(currentVolume)
        jlayerBackend.setVolume(currentVolume)
        systemProcessBackend.setVolume(currentVolume)
    }

    actual fun setTrackGain(gain: Float) {
        currentTrackGain = gain.coerceIn(0.1f, 3.0f)
        javaFxBackend.setTrackGain(currentTrackGain)
        ffmpegPumpBackend.setTrackGain(currentTrackGain)
        jlayerBackend.setTrackGain(currentTrackGain)
        systemProcessBackend.setTrackGain(currentTrackGain)
    }

    actual fun setOnCompletionListener(listener: (() -> Unit)?) {
        onCompletionListener = listener
    }

    actual fun setOnInterruptionListener(listener: ((shouldPause: Boolean, canResume: Boolean) -> Unit)?) {
        onInterruptionListener = listener
    }

    actual fun setOnNearEndListener(listener: (() -> Unit)?) {
        onNearEndListener = listener
    }

    actual fun setOnErrorListener(listener: ((error: String) -> Unit)?) {
        onErrorListener = listener
    }

    actual fun setOnPlaybackStartedListener(listener: (() -> Unit)?) {
        onPlaybackStartedListener = listener
    }

    actual fun updateNearEndThreshold(thresholdMs: Long, expectedDurationMs: Long) {
        ffmpegPumpBackend.updateNearEndThreshold(thresholdMs, expectedDurationMs)
        javaFxBackend.updateNearEndThreshold(thresholdMs, expectedDurationMs)
    }

    actual fun snapshotAudioFeatures(): TrackAudioFeatures? = activeBackend?.snapshotAudioFeatures()

    actual fun release() {
        stop()
        javaFxBackend.release()
        ffmpegPumpBackend.release()
        jlayerBackend.release()
        systemProcessBackend.release()
        activeBackend = null
    }
}
