package io.github.audiz.player

import io.github.audiz.external.isSoundCloudTrackId
import io.github.audiz.external.isYouTubeTrackId
import io.github.audiz.likes.UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX
import io.github.audiz.likes.UNAVAILABLE_LIKED_YOUTUBE_PREFIX
import io.github.audiz.likes.isUnavailableLikedTrackId
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlin.concurrent.Volatile
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal sealed interface ExternalSourceResolution {
    data object Proceed : ExternalSourceResolution
    data class UseFallback(val resolvedTrack: FullTrackInfo) : ExternalSourceResolution
    data object AutoSkip : ExternalSourceResolution
    data class Fail(val message: String) : ExternalSourceResolution
}

internal class PlaybackErrorRecovery {
    internal data class StreamInitFailure(
        val trackId: String,
        val errorMessage: String?,
        val recordedAt: TimeMark,
    )

    private val streamReadFailureEvents = Channel<String>(Channel.CONFLATED)
    val streamReadFailures = streamReadFailureEvents.receiveAsFlow()

    var lastStreamWarningTrackId: String? = null
        private set
    private var lastStreamWarningAt: TimeMark? = null

    @Volatile
    private var lastStreamInitFailure: StreamInitFailure? = null

    var isFallbackDownloading: Boolean = false
    var hasAttemptedDirectDownload: Boolean = false
    var hasAttemptedLqFallback: Boolean = false
    var consecutiveUnavailableSkips: Int = 0

    fun recordStreamInitFailure(failedTrackId: String, errorMessage: String?) {
        lastStreamInitFailure = StreamInitFailure(
            trackId = failedTrackId,
            errorMessage = errorMessage,
            recordedAt = TimeSource.Monotonic.markNow(),
        )
    }

    fun recentInitFailureFor(trackId: String?): StreamInitFailure? =
        lastStreamInitFailure?.takeIf {
            it.trackId == trackId && it.recordedAt.elapsedNow() < 15.seconds
        }

    fun reportStreamReadFailure(
        failedTrackId: String,
        currentTrackId: String?,
        currentPlayingFilePath: String?,
        isPlaying: Boolean,
        isPlayLoading: Boolean,
    ) {
        if (failedTrackId != currentTrackId || currentPlayingFilePath != null || (!isPlaying && !isPlayLoading)) return
        if (failedTrackId == lastStreamWarningTrackId && lastStreamWarningAt?.elapsedNow()?.let { it < 15.seconds } == true) return

        lastStreamWarningTrackId = failedTrackId
        lastStreamWarningAt = TimeSource.Monotonic.markNow()
        streamReadFailureEvents.trySend(failedTrackId)
    }

    fun wasInterruptedByRecentStreamFailure(
        isNaturalCompletion: Boolean,
        currentPlayingFilePath: String?,
        prevId: String?,
        prevPositionMs: Long,
        prevDurationMs: Long,
    ): Boolean = isNaturalCompletion &&
        currentPlayingFilePath == null &&
        prevId != null &&
        lastStreamWarningTrackId == prevId &&
        lastStreamWarningAt?.elapsedNow()?.let { it < 20.seconds } == true &&
        prevDurationMs > 15_000L &&
        prevPositionMs < prevDurationMs - 12_000L

    fun resetForNewTrack(isManualSelection: Boolean) {
        if (isManualSelection) consecutiveUnavailableSkips = 0
        isFallbackDownloading = false
        hasAttemptedDirectDownload = false
        hasAttemptedLqFallback = false
        lastStreamInitFailure = null
    }

    fun resetForLqFallback() {
        isFallbackDownloading = false
        hasAttemptedDirectDownload = false
        lastStreamInitFailure = null
    }

    fun resetOnStop() {
        lastStreamInitFailure = null
    }

    fun classifyPlaybackError(errorMsg: String, initFailure: StreamInitFailure?): String {
        val initMsg = initFailure?.errorMessage
        if (isYouTubeGatewayErrorText(initMsg)) {
            return when {
                isGatewayTrackGoneText(initMsg) -> "Трек недоступен на YouTube"
                initMsg?.contains("HTTP 401") == true ->
                    "YouTube Gateway отклонил запрос — проверьте токен доступа в настройках"
                else -> "YouTube Gateway не смог подобрать рабочий прокси — попробуйте ещё раз"
            }
        }
        return when {
            isYouTubeBotCheckText(initMsg) -> YOUTUBE_BOT_CHECK_ERROR_MESSAGE
            looksLikeNetworkText(errorMsg) || looksLikeNetworkText(initMsg) -> NETWORK_ERROR_MESSAGE
            else -> "Ошибка воспроизведения: $errorMsg"
        }
    }

    suspend fun resolveBlockedExternalSource(
        effectiveTrackId: String,
        cleanTitle: String,
        cleanArtist: String,
        knownDuration: Long,
        coverUri: String?,
        targetInfo: FullTrackInfo?,
        isManualSelection: Boolean,
        isWave: Boolean,
        isUpNextInserted: Boolean,
        checkYouTubeAvailable: (suspend () -> Boolean)?,
        isYouTubeEnabled: () -> Boolean,
        isSoundCloudEnabled: () -> Boolean,
        resolveUnavailableExternalFallback: (suspend (FullTrackInfo) -> FullTrackInfo?)?,
    ): ExternalSourceResolution {
        val isUnavailableLiked = isUnavailableLikedTrackId(effectiveTrackId)
        val isYouTubeTrack = isYouTubeTrackId(effectiveTrackId)
        val isSoundCloudTrack = isSoundCloudTrackId(effectiveTrackId)
        val externalSourceBlocked = when {
            isUnavailableLiked -> true
            isYouTubeTrack -> !(checkYouTubeAvailable?.invoke() ?: true)
            isSoundCloudTrack -> !isSoundCloudEnabled()
            else -> false
        }
        if (!externalSourceBlocked) {
            consecutiveUnavailableSkips = 0
            return ExternalSourceResolution.Proceed
        }

        val fallbackSource = targetInfo ?: FullTrackInfo(
            id = effectiveTrackId,
            title = cleanTitle,
            durationMs = knownDuration,
            artists = cleanArtist.split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { FullArtistInfo(0L, it) },
            coverUri = coverUri,
        )
        val resolvedFallback = resolveUnavailableExternalFallback?.invoke(fallbackSource)
        if (resolvedFallback != null) {
            AppLogger.i(TAG, "Переключение недоступного трека [$effectiveTrackId] на Яндекс [${resolvedFallback.id}]")
            consecutiveUnavailableSkips = 0
            return ExternalSourceResolution.UseFallback(resolvedFallback)
        }

        val canAutoSkipInPlaylist = !isManualSelection &&
            !isWave &&
            !isUpNextInserted &&
            consecutiveUnavailableSkips < MAX_UNAVAILABLE_AUTO_SKIPS
        if (canAutoSkipInPlaylist) {
            consecutiveUnavailableSkips++
            AppLogger.d(TAG, "Автопропуск недоступного трека [$effectiveTrackId] ($consecutiveUnavailableSkips/$MAX_UNAVAILABLE_AUTO_SKIPS)")
            return ExternalSourceResolution.AutoSkip
        }

        consecutiveUnavailableSkips = 0
        AppLogger.w(TAG, "Остановка воспроизведения [$effectiveTrackId]: источник недоступен и совпадение в Яндексе не найдено")
        val unavailableMessage = when {
            effectiveTrackId.startsWith(UNAVAILABLE_LIKED_YOUTUBE_PREFIX) ||
                (isYouTubeTrack && !isYouTubeEnabled()) ->
                "Трек доступен только на YouTube (отключён в настройках)"
            effectiveTrackId.startsWith(UNAVAILABLE_LIKED_SOUNDCLOUD_PREFIX) ||
                (isSoundCloudTrack && !isSoundCloudEnabled()) ->
                "Трек доступен только на SoundCloud (отключён в настройках)"
            isYouTubeTrack ->
                "YouTube недоступен — проверьте YouTube Gateway или прокси в настройках"
            else ->
                "Трек недоступен без подключения к источнику"
        }
        return ExternalSourceResolution.Fail(unavailableMessage)
    }

    private companion object {
        const val TAG = "PlaybackManager"
        const val MAX_UNAVAILABLE_AUTO_SKIPS = 10
    }
}

internal const val NETWORK_ERROR_MESSAGE = "Нет соединения с интернетом — не удалось загрузить трек"
internal const val YOUTUBE_BOT_CHECK_ERROR_MESSAGE =
    "YouTube запросил проверку «вы не бот» — смените сервер прокси/VPN или настройте PO Token"

private fun isYouTubeGatewayErrorText(text: String?): Boolean {
    val t = text?.lowercase() ?: return false
    return "youtube gateway" in t
}

private fun isGatewayTrackGoneText(text: String?): Boolean {
    val t = text?.lowercase() ?: return false
    return "http 410" in t || "недоступен на youtube" in t
}

private fun isYouTubeBotCheckText(text: String?): Boolean {
    val t = text?.lowercase() ?: return false
    return "login_required" in t || "не бот" in t || "not a bot" in t
}

private val networkErrorMarkers = listOf(
    "unresolvedaddress", "unknownhost", "connectexception", "sockettimeout", "timeout", "timed out",
    "nsurlerror", "offline", "network", "internet", "connection", "connect to", "unreachable",
    "ioexception", "could not connect", "failed to connect", "no route",
)

private fun looksLikeNetworkText(text: String?): Boolean {
    val t = text?.lowercase() ?: return false
    return networkErrorMarkers.any { it in t }
}

internal fun looksLikeNetworkError(e: Throwable): Boolean {
    var cur: Throwable? = e
    var depth = 0
    while (cur != null && depth < 5) {
        if (looksLikeNetworkText(cur::class.simpleName) || looksLikeNetworkText(cur.message)) return true
        cur = cur.cause
        depth++
    }
    return false
}
