package io.github.audiz.wave.remote

import io.github.audiz.wave.microai.ArtistNameNormalizer
import io.github.audiz.wave.microai.XxHash64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.sqrt

@Serializable
data class RemoteWaveCredentials(
    val apiBaseUrl: String = "",
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtSec: Long = 0L,
    val deviceId: String = "",
    val devicesUsed: Int = 0,
    val devicesLimit: Int = 3,
    val lastPersonalPackAtMs: Long = 0L,
    val lastFeedbackAtMs: Long = 0L,
    val enabled: Boolean = true,
    val abTestEnabled: Boolean = false,
    val feedbackOptIn: Boolean = true,
    val authInvalidated: Boolean = false,
    val ytExpiresAtSec: Long? = null,
    val ytAutoEnabledApplied: Boolean = false,
    val fallbackAudioMode: Int = 0,
    val isAutoProvisioned: Boolean = false,
    val autoConnectOptOut: Boolean = false,
) {
    val isConnected: Boolean
        get() = apiBaseUrl.isNotBlank() && refreshToken.isNotBlank() && deviceId.isNotBlank()

    fun isManagedYouTubeActive(nowSec: Long): Boolean {
        if (!isConnected || authInvalidated) return false
        val exp = ytExpiresAtSec ?: return false
        return exp == 0L || exp > nowSec
    }

    fun isManagedYouTubeExpired(nowSec: Long): Boolean {
        if (!isConnected || authInvalidated) return false
        val exp = ytExpiresAtSec ?: return false
        return exp > 0L && exp <= nowSec
    }
}

data class RemoteWaveConnectionUiState(
    val isConnected: Boolean = false,
    val isEnabled: Boolean = true,
    val abTestEnabled: Boolean = false,
    val isActivating: Boolean = false,
    val isSyncingPack: Boolean = false,
    val authNeedsReconnect: Boolean = false,
    val devicesUsed: Int = 0,
    val devicesLimit: Int = 3,
    val personalPackTracks: Int = 0,
    val lastPackSyncAtMs: Long = 0L,
    val feedbackOptIn: Boolean = true,
    val isAutoProvisioned: Boolean = false,
    val canAutoConnect: Boolean = false,
    val managedYouTubeActive: Boolean = false,
    val managedYouTubeExpiresAtSec: Long? = null,
    val managedYouTubeExpired: Boolean = false,
    val managedYouTubeRevokedByAbuse: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

internal fun formatUnixDateDdMmYyyy(epochSec: Long): String {
    val z = (epochSec / 86_400L) + 719_468L
    val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1_460L + doe / 36_524L - doe / 146_096L) / 365L
    var y = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val d = doy - (153L * mp + 2L) / 5L + 1L
    val m = mp + if (mp < 10L) 3L else -9L
    if (m <= 2L) y += 1L
    val dd = d.toString().padStart(2, '0')
    val mm = m.toString().padStart(2, '0')
    return "$dd.$mm.$y"
}

@Serializable
internal data class RemoteApiError(
    val error: String = "",
    val message: String? = null,
    @SerialName("server_basis_epoch") val serverBasisEpoch: Int? = null,
    @SerialName("client_basis_epoch") val clientBasisEpoch: Int? = null,
    @SerialName("devices_used") val devicesUsed: Int? = null,
    @SerialName("devices_limit") val devicesLimit: Int? = null,
)

@Serializable
internal data class RemoteActivateRequest(
    @SerialName("one_time_code") val oneTimeCode: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val platform: String,
)

@Serializable
internal data class RemoteAutoRegisterRequest(
    @SerialName("device_id") val deviceId: String,
    @SerialName("device_name") val deviceName: String,
    val platform: String,
)

@Serializable
internal data class RemoteActivateResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("api_base_url") val apiBaseUrl: String,
    @SerialName("expires_at") val expiresAt: Long,
    @SerialName("devices_used") val devicesUsed: Int = 1,
    @SerialName("devices_limit") val devicesLimit: Int = 3,
    @SerialName("yt_expires_at") val ytExpiresAt: Long? = null,
    @SerialName("fallback_audio_mode") val fallbackAudioMode: Int = 0,
)

@Serializable
internal data class RemoteRefreshRequest(
    @SerialName("refresh_token") val refreshToken: String,
    @SerialName("device_id") val deviceId: String,
)

@Serializable
internal data class RemoteRefreshResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("expires_at") val expiresAt: Long,
    @SerialName("yt_expires_at") val ytExpiresAt: Long? = null,
    @SerialName("fallback_audio_mode") val fallbackAudioMode: Int = 0,
)

@Serializable
internal data class RemoteNextFilters(
    val language: String? = null,
    @SerialName("popularity_bias") val popularityBias: Float = 0f,
    @SerialName("diversity_mode") val diversityMode: String? = null,
    @SerialName("diversity_pref") val diversityPref: Float? = null,
)

@Serializable
internal data class RemoteAnchorTrack(
    @SerialName("track_id") val trackId: String? = null,
    @SerialName("yandex_track_id") val yandexTrackId: Long? = null,
    @SerialName("yt_video_id") val ytVideoId: String? = null,
    val artist: String? = null,
    @SerialName("yandex_artist_id") val yandexArtistId: Int? = null,
    val title: String? = null,
)

@Serializable
internal data class RemoteTasteArtist(
    val artist: String,
    @SerialName("yandex_artist_id") val yandexArtistId: Int? = null,
    val weight: Float = 1f,
)

@Serializable
internal data class RemotePlaybackEvent(
    @SerialName("track_id") val trackId: String? = null,
    @SerialName("yandex_track_id") val yandexTrackId: Long? = null,
    @SerialName("yt_video_id") val ytVideoId: String? = null,
    val artist: String? = null,
    @SerialName("yandex_artist_id") val yandexArtistId: Int? = null,
    val title: String? = null,
    @SerialName("end_reason") val endReason: String = "",
    @SerialName("is_foreground") val isForeground: Boolean = true,
    @SerialName("actual_listened_ms") val actualListenedMs: Long = 0L,
    @SerialName("duration_ms") val durationMs: Long = 0L,
    val replays: Int = 0,
    @SerialName("seek_back") val seekBack: Int = 0,
    @SerialName("seek_forward") val seekForward: Int = 0,
    val liked: Boolean = false,
    val disliked: Boolean = false,
    @SerialName("not_in_mood") val notInMood: Boolean = false,
    @SerialName("manual_pick") val manualPick: Boolean = false,
    val phase: String? = null,
    @SerialName("ts_ago_sec") val tsAgoSec: Long = 0L,
)

@Serializable
internal data class RemoteNextRequest(
    @SerialName("session_id") val sessionId: String,
    @SerialName("request_id") val requestId: String,
    @SerialName("client_basis_epoch") val clientBasisEpoch: Int? = null,
    val mode: String = "PERSONAL",
    @SerialName("anchor_track") val anchorTrack: RemoteAnchorTrack? = null,
    val filters: RemoteNextFilters = RemoteNextFilters(),
    @SerialName("allowed_sources") val allowedSources: List<String> = listOf("yandex", "youtube"),
    @SerialName("prefer_source") val preferSource: String? = null,
    @SerialName("ai_policy") val aiPolicy: String = "exclude",
    @SerialName("allowed_ai_artist_ids") val allowedAiArtistIds: List<Int> = emptyList(),
    val temperature: Float = 0.35f,
    val limit: Int = 20,
    val events: List<RemotePlaybackEvent> = emptyList(),
    @SerialName("user_skip_rate") val userSkipRate: Float = 0.35f,
    @SerialName("taste_artists") val tasteArtists: List<RemoteTasteArtist> = emptyList(),
    @SerialName("disliked_artists") val dislikedArtists: List<String> = emptyList(),
    @SerialName("cooled_artists") val cooledArtists: List<String> = emptyList(),
    @SerialName("recent_artists") val recentArtists: List<String> = emptyList(),
    @SerialName("exclude_track_ids") val excludeTrackIds: List<String> = emptyList(),
    @SerialName("exclude_bloom_b64") val excludeBloomB64: String? = null,
    @SerialName("unplayable_track_ids") val unplayableTrackIds: List<String> = emptyList(),
    @SerialName("session_phase") val sessionPhase: String? = null,
    @SerialName("shift_ratio") val shiftRatio: Float = 0f,
)

@Serializable
internal data class RemoteTrackDto(
    val artist: String = "",
    @SerialName("yandex_artist_id") val yandexArtistId: Long? = null,
    val title: String = "",
    @SerialName("duration_ms") val durationMs: Long = 0L,
    val genre: String = "",
    val family: String = "",
    val year: Int = 0,
    @SerialName("yt_video_id") val ytVideoId: String? = null,
    @SerialName("yandex_track_id") val yandexTrackId: Long? = null,
    @SerialName("yandex_album_id") val yandexAlbumId: Long? = null,
    @SerialName("ai_flag") val aiFlag: Int = 0,
    @SerialName("popularity_bucket") val popularityBucket: Int = 0,
    @SerialName("reason_code") val reasonCode: String = "session_vibe",
    @SerialName("v32_b64") val trackVecB64: String? = null,
    @SerialName("item_verify_token") val itemVerifyToken: ULong? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
)

@Serializable
internal data class RemoteNextResponse(
    @SerialName("model_version") val modelVersion: Int = 0,
    @SerialName("server_basis_epoch") val serverBasisEpoch: Int = 0,
    @SerialName("ota_update_available") val updateAvailable: Boolean = false,
    @SerialName("cold_start") val coldStart: Boolean = false,
    val tracks: List<RemoteTrackDto> = emptyList(),
    @SerialName("batch_nonce") val batchNonce: ULong? = null,
    @SerialName("yt_expires_at") val ytExpiresAt: Long? = null,
    @SerialName("fallback_audio_mode") val fallbackAudioMode: Int = 0,
)

@Serializable
internal data class RemotePersonalPackRequest(
    @SerialName("client_basis_epoch") val clientBasisEpoch: Int,
    @SerialName("taste_artists") val tasteArtists: List<RemoteTasteArtist> = emptyList(),
    @SerialName("cluster_anchors") val clusterAnchors: List<RemoteTasteArtist> = emptyList(),
    @SerialName("disliked_artists") val dislikedArtists: List<String> = emptyList(),
    @SerialName("allowed_sources") val allowedSources: List<String> = listOf("yandex", "youtube"),
    @SerialName("ai_policy") val aiPolicy: String = "exclude",
    @SerialName("allowed_ai_artist_ids") val allowedAiArtistIds: List<Int> = emptyList(),
    val limit: Int = 4_000,
)

@Serializable
internal data class RemoteFeedbackReasonStat(
    @SerialName("reason_code") val reasonCode: String,
    val shown: Int,
    val positive: Int,
    @SerialName("user_skip") val userSkip: Int,
)

@Serializable
internal data class RemoteFeedbackRequest(
    @SerialName("model_version") val modelVersion: Int,
    @SerialName("stats_by_reason") val statsByReason: List<RemoteFeedbackReasonStat>,
)

@Serializable
internal data class RemoteAssetFileMeta(
    val filename: String,
    @SerialName("size_bytes") val sizeBytes: Long = 0L,
    val sha256: String = "",
)

@Serializable
internal data class RemoteAssetsManifest(
    val version: Int = 0,
    @SerialName("basis_epoch") val basisEpoch: Int = 0,
    val files: List<RemoteAssetFileMeta> = emptyList(),
)

@Serializable
internal data class RemoteResolveStreamRequest(
    @SerialName("yt_video_id") val ytVideoId: String? = null,
    @SerialName("track_id") val trackId: String? = null,
    val artist: String? = null,
    val title: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("force_refresh") val forceRefresh: Boolean = false,
)

@Serializable
internal data class RemoteResolveStreamResponse(
    val status: String = "not_found",
    @SerialName("stream_url") val streamUrl: String? = null,
    @SerialName("cover_url") val coverUrl: String? = null,
    val codec: String? = null,
    @SerialName("bitrate_kbps") val bitrateKbps: Int? = null,
    @SerialName("content_length") val contentLength: Long? = null,
    @SerialName("expires_at") val expiresAt: Long? = null,
    val provider: String? = null,
    val cached: Boolean = false,
)

@Serializable
internal data class RemoteReportDeadStreamRequest(
    @SerialName("yt_video_id") val ytVideoId: String? = null,
    @SerialName("track_id") val trackId: String? = null,
    @SerialName("stream_url") val streamUrl: String? = null,
)

internal object RemoteBase64 {
    private const val URL_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encodeUrlNoPad(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i + 3 <= bytes.size) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            sb.append(URL_ALPHABET[(n ushr 18) and 0x3F])
            sb.append(URL_ALPHABET[(n ushr 12) and 0x3F])
            sb.append(URL_ALPHABET[(n ushr 6) and 0x3F])
            sb.append(URL_ALPHABET[n and 0x3F])
            i += 3
        }
        val rem = bytes.size - i
        if (rem == 1) {
            val n = (bytes[i].toInt() and 0xFF) shl 16
            sb.append(URL_ALPHABET[(n ushr 18) and 0x3F])
            sb.append(URL_ALPHABET[(n ushr 12) and 0x3F])
        } else if (rem == 2) {
            val n = ((bytes[i].toInt() and 0xFF) shl 16) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
            sb.append(URL_ALPHABET[(n ushr 18) and 0x3F])
            sb.append(URL_ALPHABET[(n ushr 12) and 0x3F])
            sb.append(URL_ALPHABET[(n ushr 6) and 0x3F])
        }
        return sb.toString()
    }

    fun decode(input: String): ByteArray? {
        val clean = input.trim().trimEnd('=')
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArray((clean.length * 3) / 4 + 1)
        var outIdx = 0
        var acc = 0
        var bits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in 'a'..'z' -> ch.code - 'a'.code + 26
                in '0'..'9' -> ch.code - '0'.code + 52
                '-', '+' -> 62
                '_', '/' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[outIdx++] = ((acc ushr bits) and 0xFF).toByte()
            }
        }
        return out.copyOf(outIdx)
    }

    fun decodeNormalizedTrackVector(b64: String?, expectedDim: Int = 32): FloatArray? {
        if (b64.isNullOrBlank()) return null
        val bytes = decode(b64) ?: return null
        if (bytes.size != expectedDim) return null
        val out = FloatArray(expectedDim)
        var sumSq = 0f
        for (i in 0 until expectedDim) {
            val v = bytes[i].toFloat()
            out[i] = v
            sumSq += v * v
        }
        if (sumSq <= 1e-12f) return null
        val inv = 1f / sqrt(sumSq)
        for (i in 0 until expectedDim) {
            out[i] *= inv
        }
        return out
    }
}

internal class ExcludeBloomEncoder(
    byteSize: Int = BYTES_64K,
) {
    private val bytes = ByteArray(byteSize)
    private val bitMask = byteSize * 8 - 1
    var insertedKeys: Int = 0
        private set

    fun insertKey(utf8Key: String) {
        if (utf8Key.isEmpty()) return
        val h32 = (XxHash64.hashUtf8(utf8Key, 0L) and 0xFFFF_FFFFL).toInt()
        insertHash32(h32)
        insertedKeys++
    }

    fun insertSong(artist: String, title: String) {
        val normArtist = ArtistNameNormalizer.normalizeArtistMatchKey(artist)
        val normTitle = ArtistNameNormalizer.normalizeArtistMatchKey(title)
        if (normArtist.isEmpty() || normTitle.isEmpty()) return
        insertKey("$normArtist::$normTitle")
    }

    fun insertTrackId(rawId: String) {
        val trimmed = rawId.trim()
        if (trimmed.isEmpty()) return
        when {
            trimmed.startsWith("yt:") && trimmed.length == 14 -> insertKey(trimmed)
            trimmed.startsWith("ym:") -> insertKey(trimmed)
            trimmed.all { it.isDigit() } && trimmed.length in 1..10 -> insertKey("ym:$trimmed")
        }
    }

    private fun insertHash32(h32: Int) {
        val hA = h32 and bitMask
        val hB = ((h32 ushr 16) or 1) and bitMask
        for (i in 0 until K_HASHES) {
            val pos = (hA + i * hB) and bitMask
            bytes[pos ushr 3] = (bytes[pos ushr 3].toInt() or (1 shl (pos and 7))).toByte()
        }
    }

    fun toBase64Url(): String = RemoteBase64.encodeUrlNoPad(bytes)

    companion object {
        const val BYTES_64K: Int = 8_192
        const val BYTES_32K: Int = 4_096
        const val K_HASHES: Int = 5
    }
}
