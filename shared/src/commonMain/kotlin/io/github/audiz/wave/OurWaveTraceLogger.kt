package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.appendTextFileWithRotation
import io.github.audiz.currentTimeMillis
import io.github.audiz.readTextFile
import io.github.audiz.synchronized
import io.github.audiz.util.AppLogger
import io.github.audiz.writeTextFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

@Serializable
internal data class WaveScoreTraceItem(
    val id: String,
    val artist: String,
    val title: String,
    val genre: String? = null,
    val year: Int? = null,
    val originSeed: String? = null,
    val isLiked: Boolean = false,
    val score: Float,
    val artistW: Float = 0f,
    val genreW: Float = 0f,
    val moodW: Float = 0f,
    val graphPos: Float = 0f,
    val graphCool: Float = 0f,
    val modeW: Float = 0f,
    val freshW: Float = 0f,
    val cooldownW: Float = 0f,
    val vecW: Float = 0f,
    val vecPos: Float = 0f,
    val vecRep: Float = 0f,
    val vecMeta: Float = 0f,
    val jitter: Float = 0f,
    val propensity: Float = 1f,
    val explored: Boolean = false,
    val tdiTeam: String? = null,
    val tdiRankA: Int = -1,
    val tdiRankB: Int = -1,
    val hookSource: String? = null,
    @Transient val frozenFeatures: List<Float>? = null,
    @Transient val priorScore: Float? = null,
    @Transient val personalOffset: Float? = null,
    @Transient val acousticOffset: Float? = null,
    @Transient val reasonCode: String? = null,
    @Transient val itemVerifyToken: ULong? = null,
)

@Serializable
internal data class WaveMlPoolItem(
    val id: String,
    val artist: String,
    val score: Float,
    val propensity: Float = 0f,
    val pickedPos: Int = -1,
    val explored: Boolean = false,
    val artistW: Float = 0f,
    val genreW: Float = 0f,
    val moodW: Float = 0f,
    val graphPos: Float = 0f,
    val graphCool: Float = 0f,
    val modeW: Float = 0f,
    val freshW: Float = 0f,
    val cooldownW: Float = 0f,
    val vecW: Float = 0f,
    val vecPos: Float = 0f,
    val vecRep: Float = 0f,
    val vecMeta: Float = 0f,
    val tdiTeam: String? = null,
    val tdiRankA: Int = -1,
    val tdiRankB: Int = -1,
    val hookSource: String? = null,
)

@Serializable
internal data class WaveMlPoolTrace(
    val event: String = "ml_pool",
    val ts: Long,
    val batchId: String,
    val mode: String,
    val source: String,
    val phase: String,
    val moodConfidence: Float,
    val poolSize: Int,
    val epsilon: Float = 0f,
    val experiment: String? = null,
    val abTest: Boolean? = null,
    val switchbackExp: String? = null,
    val switchbackArm: String? = null,
    val switchbackBlockId: String? = null,
    val shiftRatio: Float = 0f,
    val topCandidates: List<WaveMlPoolItem> = emptyList(),
)

@Serializable
internal data class WaveMlOutcomeTrace(
    val event: String = "ml_outcome",
    val ts: Long,
    val batchId: String? = null,
    val source: String? = null,
    val abTest: Boolean? = null,
    val trackId: String,
    val artist: String,
    val title: String,
    val queuePos: Int = -1,
    val listenedMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val validCompletion: Boolean,
    val liked: Boolean = false,
    val endReason: String,
    val verdict: String,
    val isForeground: Boolean = true,
    val seekBack: Int = 0,
    val seekForward: Int = 0,
    val replays: Int = 0,
    val phaseAtStart: String,
    val confidenceAtStart: Float,
    val propensity: Float = 1f,
    val explored: Boolean = false,
    val scoreAtPick: Float? = null,
    val freshBeforePlay: Float? = null,
    val artistWeightBeforePlay: Float? = null,
    val isLikedBeforePlay: Boolean = false,
    val isSoftLikedBeforePlay: Boolean = false,
    val sessionArtistCooldownBeforePlay: Boolean = false,
    val tdiTeam: String? = null,
    val tdiRankA: Int = -1,
    val tdiRankB: Int = -1,
    val switchbackExp: String? = null,
    val switchbackArm: String? = null,
    val switchbackBlockId: String? = null,
    val scoreBreakdown: WaveScoreTraceItem? = null,
    val microAiLogit: Float? = null,
    val microAiFeatures: List<Float>? = null,
)

@Serializable
internal data class WaveSessionStartTrace(
    val event: String = "session_start",
    val ts: Long,
    val mode: String,
    val seeds: List<String>,
    val anchor: String? = null,
)

@Serializable
internal data class WaveBatchTrace(
    val event: String = "batch",
    val ts: Long,
    val batchId: String? = null,
    val mode: String,
    val source: String,
    val isFallback: Boolean = false,
    val fallbackReason: String? = null,
    val phase: String,
    val moodConfidence: Float,
    val seedTracks: List<String> = emptyList(),
    val positiveAnchors: List<String> = emptyList(),
    val cooledArtists: List<String> = emptyList(),
    val lockedGenres: List<String> = emptyList(),
    val cooledGenres: List<String> = emptyList(),
    val poolSize: Int = 0,
    val abTest: Boolean? = null,
    val switchbackExp: String? = null,
    val switchbackArm: String? = null,
    val switchbackBlockId: String? = null,
    val shiftRatio: Float = 0f,
    val picked: List<WaveScoreTraceItem> = emptyList(),
)

@Serializable
internal data class WaveOutcomeTrace(
    val event: String = "outcome",
    val ts: Long,
    val batchId: String? = null,
    val source: String? = null,
    val abTest: Boolean? = null,
    val trackId: String,
    val artist: String,
    val title: String,
    val queuePos: Int = -1,
    val originSeed: String? = null,
    val listenedMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val liked: Boolean = false,
    val verdict: String,
    val endReason: String = "",
    val isForeground: Boolean = true,
    val seekBack: Int = 0,
    val seekForward: Int = 0,
    val replays: Int = 0,
    val propensity: Float = 1f,
    val explored: Boolean = false,
    val freshBefore: Float? = null,
    val artistWeightBefore: Float? = null,
    val phaseBefore: String,
    val phaseAfter: String,
    val confidenceBefore: Float,
    val confidenceAfter: Float,
    val action: String = "none",
    val reason: String? = null,
    val tdiTeam: String? = null,
    val switchbackExp: String? = null,
    val switchbackArm: String? = null,
    val switchbackBlockId: String? = null,
    val shiftRatio: Float = 0f,
    val cooledArtists: List<String> = emptyList(),
)

@Serializable
internal data class AiPlanTrace(
    val event: String = "ai_plan",
    val ts: Long,
    val source: String,
    val prompt: String,
    val title: String,
    val provider: String,
    val model: String = "",
    val latencyMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val fallbackAttempts: Int = 0,
    val historyWindow: String? = null,
    val historyResolvedCount: Int = 0,
    val vibeNote: String? = null,
    val seedQueries: List<String> = emptyList(),
    val resolvedSeeds: List<String> = emptyList(),
    val avoidGenres: List<String> = emptyList(),
)

@Serializable
internal data class AiSanitizeTrace(
    val event: String = "ai_sanitize",
    val ts: Long,
    val mode: String,
    val phase: String,
    val provider: String,
    val model: String = "",
    val latencyMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val fallbackAttempts: Int = 0,
    val inputCount: Int = 0,
    val pickedCount: Int = 0,
    val droppedCount: Int = 0,
    val vibe: String? = null,
    val picked: List<String> = emptyList(),
    val dropped: List<String> = emptyList(),
)

@Serializable
internal data class AiRecoveryTrace(
    val event: String = "ai_recovery",
    val ts: Long,
    val provider: String,
    val model: String = "",
    val latencyMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val fallbackAttempts: Int = 0,
    val strategy: String,
    val diagnosis: String = "",
    val targetVibe: String? = null,
    val pivotSeeds: List<String> = emptyList(),
    val resolvedSeeds: List<String> = emptyList(),
    val avoidGenres: List<String> = emptyList(),
)

@Serializable
internal data class AiDailyWavesTrace(
    val event: String = "ai_daily",
    val ts: Long,
    val provider: String,
    val model: String = "",
    val latencyMs: Long = 0L,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val fallbackAttempts: Int = 0,
    val cardTitles: List<String> = emptyList(),
)

@Serializable
internal data class AiErrorTrace(
    val event: String = "ai_error",
    val ts: Long,
    val task: String,
    val provider: String,
    val model: String = "",
    val httpStatus: Int? = null,
    val reason: String,
)

internal class OurWaveTraceLogger(
    private val scope: CoroutineScope,
    private val getMusicStoragePath: () -> String,
    private val readStorage: (String) -> String? = ::readTextFile,
    private val writeStorage: (String, String) -> Boolean = ::writeTextFileAtomic,
    private val appendMlStorage: (String, String) -> Boolean = { path, line ->
        appendTextFileWithRotation(path, line)
    },
    private val nowMs: () -> Long = ::currentTimeMillis,
) {
    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val pendingWrites = Channel<Unit>(Channel.CONFLATED)
    private val pendingMlLines = Channel<String>(Channel.BUFFERED)

    private var loadedFromPath: String? = null
    private var writerStarted = false
    private var mlWriterStarted = false

    private fun startWriterIfNeeded() {
        synchronized(lock) {
            if (writerStarted) return
            writerStarted = true
        }
        scope.launch(DispatcherIO) {
            loadExistingIfNeeded()
            for (signal in pendingWrites) {
                loadExistingIfNeeded()
                flushNow()
            }
        }
    }

    private fun startMlWriterIfNeeded() {
        synchronized(lock) {
            if (mlWriterStarted) return
            mlWriterStarted = true
        }
        scope.launch(DispatcherIO) {
            for (line in pendingMlLines) {
                val basePath = getMusicStoragePath().trim()
                if (basePath.isBlank()) continue
                val filePath = mlLogPath(basePath)
                try {
                    appendMlStorage(filePath, line)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    AppLogger.w(TAG, "Не удалось записать ML-лог $filePath: ${e.message}")
                }
            }
        }
    }

    fun close() {
        pendingWrites.close()
        pendingMlLines.close()
    }

    fun recordSessionStart(mode: OurWaveMode, seeds: List<String>, anchor: String?) {
        val payload = WaveSessionStartTrace(
            ts = nowMs(),
            mode = mode.name,
            seeds = seeds,
            anchor = anchor,
        )
        enqueueLine(compactJson.encodeToString(WaveSessionStartTrace.serializer(), payload))
    }

    fun recordBatch(trace: WaveBatchTrace) {
        enqueueLine(compactJson.encodeToString(WaveBatchTrace.serializer(), trace))
    }

    fun recordOutcome(trace: WaveOutcomeTrace) {
        enqueueLine(compactJson.encodeToString(WaveOutcomeTrace.serializer(), trace))
    }

    fun recordMlPool(trace: WaveMlPoolTrace) {
        enqueueMlLine(compactJson.encodeToString(WaveMlPoolTrace.serializer(), trace))
    }

    fun recordMlOutcome(trace: WaveMlOutcomeTrace) {
        enqueueMlLine(compactJson.encodeToString(WaveMlOutcomeTrace.serializer(), trace))
    }

    fun recordAiPlan(trace: AiPlanTrace) {
        enqueueLine(compactJson.encodeToString(AiPlanTrace.serializer(), trace))
    }

    fun recordAiSanitize(trace: AiSanitizeTrace) {
        enqueueLine(compactJson.encodeToString(AiSanitizeTrace.serializer(), trace))
    }

    fun recordAiRecovery(trace: AiRecoveryTrace) {
        enqueueLine(compactJson.encodeToString(AiRecoveryTrace.serializer(), trace))
    }

    fun recordAiDailyWaves(trace: AiDailyWavesTrace) {
        enqueueLine(compactJson.encodeToString(AiDailyWavesTrace.serializer(), trace))
    }

    fun recordAiError(trace: AiErrorTrace) {
        enqueueLine(compactJson.encodeToString(AiErrorTrace.serializer(), trace))
    }

    private fun enqueueLine(jsonLine: String) {
        synchronized(lock) {
            if (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(jsonLine)
        }
        startWriterIfNeeded()
        pendingWrites.trySend(Unit)
    }

    private fun enqueueMlLine(jsonLine: String) {
        startMlWriterIfNeeded()
        pendingMlLines.trySend(jsonLine)
    }

    private suspend fun loadExistingIfNeeded() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val filePath = storagePath(basePath)
        synchronized(lock) {
            if (loadedFromPath == filePath) return
        }
        val existingLines = withContext(DispatcherIO) {
            try {
                readStorage(filePath)
                    ?.lineSequence()
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.toList()
                    .orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось прочитать $filePath: ${e.message}")
                emptyList()
            }
        }
        synchronized(lock) {
            loadedFromPath = filePath
            if (existingLines.isNotEmpty()) {
                val buffered = lines.toList()
                lines.clear()
                val combined = (existingLines + buffered).takeLast(MAX_LINES)
                for (line in combined) {
                    lines.addLast(line)
                }
            }
        }
    }

    private fun flushNow() {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return
        val filePath = storagePath(basePath)
        val content = synchronized(lock) {
            if (lines.isEmpty()) return
            lines.joinToString("\n", postfix = "\n")
        }
        try {
            writeStorage(filePath, content)
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось сохранить $filePath: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "OurWaveTraceLogger"
        private const val FILE_NAME = "ourwave_trace.jsonl"
        private const val ML_LOG_FILE_NAME = "ourwave_ml_log.jsonl"
        internal const val MAX_LINES = 10_000

        private val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = false
        }

        fun storagePath(basePath: String): String {
            val trimmed = basePath.trimEnd('/', '\\')
            return "$trimmed/playlists/$FILE_NAME"
        }

        fun mlLogPath(basePath: String): String {
            val trimmed = basePath.trimEnd('/', '\\')
            return "$trimmed/playlists/$ML_LOG_FILE_NAME"
        }
    }
}
