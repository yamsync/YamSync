package io.github.audiz.player

enum class PlaybackEndReason {
    USER_SKIP,
    NATURAL_END,
    USER_PICKED_OTHER,
    NOT_IN_MOOD,
    STREAM_ERROR,
    STOPPED_OR_CLOSED,
    FOCUS_LOSS,
}

data class PlaybackInteractionSnapshot(
    val trackId: String? = null,
    val listenedMs: Long = 0L,
    val durationMs: Long = 0L,
    val seekBackCount: Int = 0,
    val seekForwardCount: Int = 0,
    val replayCount: Int = 0,
    val isForeground: Boolean = true,
    val playbackConfirmed: Boolean = true,
)

data class PlaybackOutcomeDetails(
    val trackId: String,
    val listenedMs: Long,
    val durationMs: Long,
    val completed: Boolean,
    val endReason: PlaybackEndReason,
    val seekBackCount: Int = 0,
    val seekForwardCount: Int = 0,
    val replayCount: Int = 0,
    val isForeground: Boolean = true,
) {
    val isValidCompletion: Boolean
        get() = isValidTrackCompletion(
            listenedMs = listenedMs,
            durationMs = durationMs,
            completed = completed,
            seekForwardCount = seekForwardCount,
        )
}

/**
 * Защищает флаг [completed] от перемотки в концовку трека (`seek_forward`):
 * естественное завершение засчитывается только при реальном прослушивании >= 65%
 * или при отсутствии перемоток вперёд и наборе >= skipCutoff.
 */
fun isValidTrackCompletion(
    listenedMs: Long,
    durationMs: Long,
    completed: Boolean,
    seekForwardCount: Int = 0,
): Boolean {
    if (!completed) return false
    val safeListened = listenedMs.coerceAtLeast(0L)
    if (durationMs <= 0L) {
        return safeListened >= 60_000L || seekForwardCount == 0
    }
    if (safeListened >= (durationMs * 0.65).toLong()) return true
    val skipCutoffMs = minOf(65_000L, (durationMs * 0.40).toLong().coerceAtLeast(15_000L))
    return seekForwardCount == 0 && safeListened >= skipCutoffMs
}
