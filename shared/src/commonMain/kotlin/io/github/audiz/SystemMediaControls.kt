package io.github.audiz

import io.github.audiz.player.PlaybackRepeatMode

/**
 * 🎵 Кросс-платформенная интеграция с системным медиаплеером / виджетом звука ОС
 * (MPRIS на Linux, SMTC на Windows, MediaSession на Android, NowPlaying на iOS)
 */
expect class SystemMediaControls() {
    fun initialize(
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onTogglePlayPause: () -> Unit,
        onNext: () -> Unit,
        onPrev: () -> Unit,
        onSeek: (Long) -> Unit,
        onRepeatModeChanged: ((PlaybackRepeatMode) -> Unit)? = null,
        onShuffleChanged: ((Boolean) -> Unit)? = null,
    )

    fun setCustomActions(
        onToggleLike: (() -> Unit)? = null,
        onDislike: (() -> Unit)? = null
    )

    fun updateMetadata(
        title: String,
        artist: String,
        album: String,
        durationMs: Long,
        trackId: String? = null,
        coverUri: String? = null,
        isLiked: Boolean = false
    )

    fun updateLikedState(isLiked: Boolean)

    fun updateRepeatMode(mode: PlaybackRepeatMode)

    fun updateShuffleState(enabled: Boolean)

    fun updatePlaybackState(
        isPlaying: Boolean,
        isPaused: Boolean,
        positionMs: Long
    )

    fun clear()

    fun release()
}
