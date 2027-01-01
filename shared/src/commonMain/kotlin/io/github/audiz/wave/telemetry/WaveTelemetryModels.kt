package io.github.audiz.wave.telemetry

import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.WaveEngineSource
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.round

data class WaveTelemetryPreview(
    val json: String,
    val isLiveQueueData: Boolean,
    val queuedEventsCount: Int,
)

@Serializable
internal data class WaveTelemetryBatchRequest(
    val v: Int = WaveTelemetrySchema.VERSION,
    val plat: String,
    @SerialName("app_ver") val appVer: String,
    @SerialName("basis_epoch") val basisEpoch: Int = 0,
    @SerialName("weights_epoch") val weightsEpoch: Int = 0,
    @SerialName("model_ver") val modelVer: Int = 0,
    val sid: String,
    @SerialName("day_bucket") val dayBucket: Int,
    val weekend: Boolean,
    @SerialName("lib_b") val libraryBucket: Int? = null,
    @SerialName("src_mask") val sourceMask: Int? = null,
    val events: List<WaveTelemetryEventDto>,
    val impressions: List<WaveTelemetryImpressionDto> = emptyList(),
    @SerialName("model_delta") val modelDelta: WaveTelemetryModelDeltaDto? = null,
)

@Serializable
internal data class WaveTelemetryEventDto(
    val seq: Int,
    val dt: Int,
    @SerialName("ym_tid") val ymTid: UInt? = null,
    @SerialName("yt_vid") val ytVid: String? = null,
    @SerialName("ym_aid") val ymAid: Int? = null,
    @SerialName("art_h64") val artH64: Long? = null,
    @SerialName("song_h64") val songH64: ULong? = null,
    val mode: String,
    val src: String,
    val phase: String,
    @SerialName("shift_q") val shiftQ: Int = 0,
    val reason: String? = null,
    val ms: Long,
    @SerialName("dur_ms") val durMs: Long,
    val end: String,
    val verdict: String,
    val flags: Int = 0,
    val sb: Int = 0,
    val sf: Int = 0,
    val rep: Int = 0,
    val audio: List<Float>? = null,
    val vtag: ULong? = null,
)

@Serializable
internal data class WaveTelemetryImpressionDto(
    val seq: Int,
    val x: List<Float>,
    @SerialName("prior_logit") val priorLogit: Float,
    @SerialName("personal_adj") val personalAdj: Float,
    val prop: Float,
    val exp: Boolean = false,
    val qpos: Int = 0,
    @SerialName("ac_adj") val acAdj: Float? = null,
    @SerialName("ab_exp") val abExp: String? = null,
    @SerialName("ab_arm") val abArm: String? = null,
)

@Serializable
internal data class WaveTelemetryModelDeltaDto(
    val dw: List<Float>,
    val db: Float,
    @SerialName("step_bucket") val stepBucket: Int,
)

@Serializable
internal data class WaveTelemetryChallengeResponse(
    @SerialName("ts_hour") val tsHour: Long = 0L,
    val bits: Int = 16,
    val token: String = "",
)

internal data class WaveTelemetryOutcomeInput(
    val track: FullTrackInfo,
    val mode: String,
    val source: String,
    val phase: String,
    val shiftRatio: Float,
    val reasonCode: String? = null,
    val listenedMs: Long,
    val durationMs: Long,
    val endReason: String,
    val verdict: String,
    val liked: Boolean = false,
    val disliked: Boolean = false,
    val notInMood: Boolean = false,
    val isForeground: Boolean = true,
    val likedBefore: Boolean = false,
    val softLikedBefore: Boolean = false,
    val activeAnchorArtist: Boolean = false,
    val skippedBeforeAudio: Boolean = false,
    val seekBack: Int = 0,
    val seekForward: Int = 0,
    val replays: Int = 0,
    val audioFeatures: TrackAudioFeatures? = null,
    val itemVerifyToken: ULong? = null,
    val frozenFeatures: List<Float>? = null,
    val priorScore: Float? = null,
    val personalOffset: Float? = null,
    val propensity: Float = 1f,
    val explored: Boolean = false,
    val queuePos: Int = 0,
    val acousticOffset: Float? = null,
    val experimentName: String? = null,
    val experimentArm: String? = null,
    val basisEpoch: Int = 0,
    val weightsEpoch: Int = 0,
    val modelVer: Int = 0,
)

internal data class WaveTelemetryModelDeltaInput(
    val weightsEpoch: Int,
    val deltaWeights: List<Float>,
    val deltaBias: Float,
    val totalSteps: Long,
)

internal object WaveTelemetrySchema {
    const val VERSION: Int = 1
    const val FEATURE_DIM: Int = 16
    const val MAX_EVENTS_PER_BATCH: Int = 40
    const val MAX_EVENTS_PER_SESSION: Int = 60
    const val MIN_DURATION_MS: Long = 30_000L
    const val MAX_DURATION_MS: Long = 1_200_000L
    const val MAX_DELTA_SEC: Int = 7_200
    const val MAX_INTERACTION_COUNT: Int = 32
    const val MAX_QUEUE_POS: Int = 50

    const val FLAG_LIKED: Int = 1 shl 0
    const val FLAG_DISLIKED: Int = 1 shl 1
    const val FLAG_NOT_IN_MOOD: Int = 1 shl 2
    const val FLAG_IS_FOREGROUND: Int = 1 shl 3
    const val FLAG_LIKED_BEFORE: Int = 1 shl 4
    const val FLAG_SOFT_LIKED_BEFORE: Int = 1 shl 5
    const val FLAG_ACTIVE_ANCHOR_ARTIST: Int = 1 shl 6
    const val FLAG_SKIP_BEFORE_AUDIO: Int = 1 shl 7

    const val SOURCE_MASK_YANDEX: Int = 1 shl 0
    const val SOURCE_MASK_YOUTUBE: Int = 1 shl 1
    const val SOURCE_MASK_LOCAL: Int = 1 shl 2

    fun libraryBucketForCount(likedCount: Int): Int = when {
        likedCount <= 0 -> 0
        likedCount <= 20 -> 1
        likedCount <= 100 -> 2
        likedCount <= 500 -> 3
        else -> 4
    }

    fun buildSourceMask(hasYandex: Boolean, hasYouTube: Boolean, hasLocal: Boolean): Int {
        var mask = 0
        if (hasYandex) mask = mask or SOURCE_MASK_YANDEX
        if (hasYouTube) mask = mask or SOURCE_MASK_YOUTUBE
        if (hasLocal) mask = mask or SOURCE_MASK_LOCAL
        return mask
    }

    private val YT_VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    private val VERSION_MAJOR_MINOR_REGEX = Regex("""^(\d+)\.(\d+)""")

    private val ALLOWED_MODES: Set<String> = setOf(
        "PERSONAL",
        "DISCOVER",
        "OFFLINE",
        "TRACK",
        "SCENE",
    )

    private val EXCLUDED_SOURCES: Set<String> = setOf(
        WaveEngineSource.YANDEX.name,
    )

    private val ALLOWED_SOURCES: Set<String> = WaveEngineSource.entries
        .mapTo(HashSet()) { it.name }
        .apply { removeAll(EXCLUDED_SOURCES) }

    private val ALLOWED_PHASES: Set<String> = setOf(
        "EXPLORING",
        "LOCKED",
        "SHIFTING",
    )

    private val ALLOWED_END_REASONS: Set<String> = setOf(
        "NATURAL_END",
        "USER_SKIP",
        "NOT_IN_MOOD",
        "USER_PICKED_OTHER",
        "DISLIKE",
    )

    private val ALLOWED_VERDICTS: Set<String> = setOf(
        "POS",
        "SKIP",
        "NEUTRAL",
        "IGN",
    )

    private val ALLOWED_REASONS: Set<String> = setOf(
        "anchor_neighbor",
        "session_vibe",
        "taste_bridge",
        "explore_probe",
        "hook_like",
        "hook_soft_like",
        "hook_playlist",
        "hook_flagship",
        "direct_anchor",
    )

    val wireJson: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }

    val previewJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    fun isAllowedMode(mode: String): Boolean = mode in ALLOWED_MODES

    fun isAllowedSource(source: String): Boolean = source in ALLOWED_SOURCES

    fun isAllowedPhase(phase: String): Boolean = phase in ALLOWED_PHASES

    fun isAllowedEndReason(endReason: String): Boolean = endReason in ALLOWED_END_REASONS

    fun isAllowedVerdict(verdict: String): Boolean = verdict in ALLOWED_VERDICTS

    fun sanitizeReason(reason: String?): String? =
        reason?.trim()?.takeIf { it in ALLOWED_REASONS }

    fun sanitizeYtVideoId(raw: String?): String? =
        raw?.trim()?.takeIf { YT_VIDEO_ID_REGEX.matches(it) }

    fun parseStrictYandexTrackId(rawId: String?): UInt? {
        if (rawId.isNullOrBlank()) return null
        val trimmed = rawId.trim()
        if (trimmed.startsWith("local:") ||
            trimmed.startsWith("liked:") ||
            trimmed.startsWith("yt:") ||
            trimmed.startsWith("sc:") ||
            trimmed.startsWith("dz:") ||
            trimmed.startsWith("scene:")
        ) {
            return null
        }
        val numStr = trimmed.removePrefix("ym:").substringBefore(':').trim()
        if (numStr.isEmpty() || !numStr.all { it.isDigit() }) return null
        val parsed = numStr.toLongOrNull() ?: return null
        return if (parsed in 1L..0xFFFF_FFFFL) parsed.toUInt() else null
    }

    fun normalizePlatform(rawPlatformName: String): String = when {
        rawPlatformName.startsWith("Android", ignoreCase = true) -> "android"
        rawPlatformName.startsWith("iOS", ignoreCase = true) -> "ios"
        else -> "desktop"
    }

    fun normalizeAppVersion(rawVersion: String): String {
        val cleaned = rawVersion.trim().removePrefix("v")
        val match = VERSION_MAJOR_MINOR_REGEX.find(cleaned)
        if (match != null) {
            return "${match.groupValues[1]}.${match.groupValues[2]}"
        }
        val digitsOnly = cleaned.takeWhile { it.isDigit() }
        return if (digitsOnly.isNotEmpty()) "$digitsOnly.0" else "1.0"
    }

    fun round4Finite(value: Float, min: Float, max: Float): Float? {
        if (!value.isFinite()) return null
        val clamped = value.coerceIn(min, max)
        val rounded = round(clamped * 10_000f) / 10_000f
        return if (rounded == -0.0f) 0.0f else rounded
    }

    fun encodeAudioVector(features: TrackAudioFeatures?): List<Float>? {
        if (features == null || !features.isValid()) return null
        val e = round4Finite(features.energy, 0f, 1f) ?: return null
        val c = round4Finite(features.crestDb, 0f, 36f) ?: return null
        val b = round4Finite(features.bassRatio, 0f, 1f) ?: return null
        val m = round4Finite(features.midRatio, 0f, 1f) ?: return null
        val h = round4Finite(features.highRatio, 0f, 1f) ?: return null
        return listOf(e, c, b, m, h)
    }

    fun quantizeStepBucket(totalSteps: Long): Int? = when {
        totalSteps >= 500L -> 500
        totalSteps >= 250L -> 250
        totalSteps >= 100L -> 100
        totalSteps >= 50L -> 50
        else -> null
    }

    fun sanitizeModelDelta(
        input: WaveTelemetryModelDeltaInput?,
        expectedWeightsEpoch: Int,
    ): WaveTelemetryModelDeltaDto? {
        if (input == null) return null
        if (expectedWeightsEpoch > 0 && input.weightsEpoch != expectedWeightsEpoch) return null
        if (input.deltaWeights.size != FEATURE_DIM) return null
        val bucket = quantizeStepBucket(input.totalSteps) ?: return null
        val db = round4Finite(input.deltaBias, -2.5f, 2.5f) ?: return null
        val dw = ArrayList<Float>(FEATURE_DIM)
        for (v in input.deltaWeights) {
            val rounded = round4Finite(v, -1.5f, 1.5f) ?: return null
            dw.add(rounded)
        }
        return WaveTelemetryModelDeltaDto(
            dw = dw,
            db = db,
            stepBucket = bucket,
        )
    }

    fun formatBatchForPreview(batch: WaveTelemetryBatchRequest): String =
        previewJson.encodeToString(WaveTelemetryBatchRequest.serializer(), batch)

    fun buildSyntheticExampleBatch(
        platformName: String,
        appVersion: String,
        basisEpoch: Int,
        weightsEpoch: Int,
        modelVer: Int,
    ): WaveTelemetryBatchRequest = WaveTelemetryBatchRequest(
        v = VERSION,
        plat = normalizePlatform(platformName),
        appVer = normalizeAppVersion(appVersion),
        basisEpoch = basisEpoch.coerceAtLeast(1),
        weightsEpoch = weightsEpoch.coerceAtLeast(1),
        modelVer = modelVer.coerceAtLeast(1),
        sid = "a9f3c18e4b207d5291e6f04a3c8b7d12",
        dayBucket = 3,
        weekend = false,
        events = listOf(
            WaveTelemetryEventDto(
                seq = 0,
                dt = 0,
                ymTid = 102483912u,
                ymAid = 41114,
                artH64 = 528910443182910421L,
                songH64 = 9841203348192041122uL,
                mode = "PERSONAL",
                src = WaveEngineSource.OUR_OFFLINE.name,
                phase = "LOCKED",
                shiftQ = 0,
                reason = "anchor_neighbor",
                ms = 198_000L,
                durMs = 212_000L,
                end = "NATURAL_END",
                verdict = "POS",
                flags = FLAG_IS_FOREGROUND or FLAG_LIKED_BEFORE,
                sb = 0,
                sf = 0,
                rep = 0,
                audio = listOf(0.642f, 11.45f, 0.341f, 0.438f, 0.221f),
            )
        ),
        impressions = listOf(
            WaveTelemetryImpressionDto(
                seq = 0,
                x = listOf(
                    0.72f, 0.61f, 0f, 0f, 0f, 0.45f, 1f, 1f,
                    0.8f, 1f, 0.38f, 0.65f, 0f, 0f, 0f, 0.24f,
                ),
                priorLogit = 1.842f,
                personalAdj = 0.215f,
                prop = 0.96f,
                exp = false,
                qpos = 1,
                acAdj = 0.112f,
            )
        ),
        modelDelta = null,
    )
}
