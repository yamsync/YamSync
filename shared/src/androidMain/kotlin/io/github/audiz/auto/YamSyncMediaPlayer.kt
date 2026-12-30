package io.github.audiz.auto

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.SearchViewModel
import io.github.audiz.external.resolveTrackCoverUri
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackRepeatMode
import io.github.audiz.util.AppLogger

@OptIn(UnstableApi::class)
internal class YamSyncMediaPlayer(
    private val context: Context,
    private val getViewModel: () -> SearchViewModel?,
    private val ensureControllerReady: () -> Unit,
    private val onPlayMediaItem: (MediaItem) -> Unit,
    private val onResumeOrStart: () -> Unit,
) : SimpleBasePlayer(Looper.getMainLooper()) {

    companion object {
        private const val TAG = "YamSyncMediaPlayer"
        private const val SEEK_INCREMENT_MS = 15_000L
        private const val MAX_SEEK_TO_PREV_MS = 5_000L
        private const val MEDIA_ITEM_DISPATCH_PLAY_GUARD_MS = 1_500L

        private val AVAILABLE_COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
            )
            .build()

        private val AUDIO_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var released = false
    private var pendingMediaItemDispatchUntilMs = 0L
    private var pendingPlaceholderItem: MediaItem? = null
    private var lastPlaylistTrackIds: List<String> = emptyList()

    fun notifyStateChanged() {
        if (released) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!released) invalidateState()
        } else {
            mainHandler.post {
                if (!released) invalidateState()
            }
        }
    }

    override fun getState(): State {
        val vm = getViewModel()
        val isPlaying = vm?.let { it.playerIsPlaying && !it.playerIsPaused } ?: MediaPlaybackBridge.isPlaying
        val isPaused = vm?.playerIsPaused ?: (!MediaPlaybackBridge.isPlaying && MediaPlaybackBridge.currentPositionMs > 0L)
        val isBuffering = vm?.let {
            it.isPlayTrackLoading || it.isNextTrackLoading || it.isPrevTrackLoading || it.isWaveLoading
        } ?: false
        val shuffleEnabled = vm?.isShuffleEnabled ?: MediaPlaybackBridge.isShuffleEnabled
        val repeatMode = when (vm?.repeatMode ?: MediaPlaybackBridge.repeatMode) {
            PlaybackRepeatMode.OFF -> Player.REPEAT_MODE_OFF
            PlaybackRepeatMode.ONE -> Player.REPEAT_MODE_ONE
            PlaybackRepeatMode.ALL -> Player.REPEAT_MODE_ALL
        }
        val posMs = (vm?.playerPositionMs ?: MediaPlaybackBridge.currentPositionMs).coerceAtLeast(0L)
        val durationMs = (vm?.playerDurationMs ?: MediaPlaybackBridge.durationMs).coerceAtLeast(0L)
        val isLiked = vm?.isCurrentTrackLiked ?: MediaPlaybackBridge.isLiked
        val withinDispatchWindow = SystemClock.uptimeMillis() < pendingMediaItemDispatchUntilMs

        val (playlistData, currentIdx, trackIds) = buildPlaylistData(
            vm = vm,
            durationMs = durationMs,
            isLiked = isLiked,
            isBuffering = isBuffering || withinDispatchWindow,
            isPlaying = isPlaying,
            isPaused = isPaused,
        )
        lastPlaylistTrackIds = trackIds

        val playbackState = when {
            playlistData.isEmpty() -> Player.STATE_IDLE
            (isBuffering || withinDispatchWindow) && !isPlaying -> Player.STATE_BUFFERING
            isPlaying || isPaused || MediaPlaybackBridge.currentTitle.isNotBlank() || !vm?.playerTrackId.isNullOrBlank() ->
                Player.STATE_READY
            else -> Player.STATE_IDLE
        }

        val playWhenReady = isPlaying || ((isBuffering || withinDispatchWindow) && !isPaused)
        val positionSupplier = if (isPlaying) {
            PositionSupplier.getExtrapolating(posMs, 1f)
        } else {
            PositionSupplier.getConstant(posMs)
        }

        val builder = State.Builder()
            .setAvailableCommands(AVAILABLE_COMMANDS)
            .setAudioAttributes(AUDIO_ATTRIBUTES)
            .setSeekBackIncrementMs(SEEK_INCREMENT_MS)
            .setSeekForwardIncrementMs(SEEK_INCREMENT_MS)
            .setMaxSeekToPreviousPositionMs(MAX_SEEK_TO_PREV_MS)
            .setShuffleModeEnabled(shuffleEnabled)
            .setRepeatMode(repeatMode)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(playbackState)
            .setIsLoading(
                (isBuffering || withinDispatchWindow) &&
                    playbackState != Player.STATE_IDLE &&
                    playbackState != Player.STATE_ENDED
            )
            .setPlaylist(playlistData)
            .setCurrentMediaItemIndex(
                if (playlistData.isEmpty()) C.INDEX_UNSET else currentIdx.coerceIn(0, playlistData.lastIndex)
            )
            .setContentPositionMs(positionSupplier)

        val playlistTitle = vm?.upNextContinuationTitle?.takeIf { it.isNotBlank() }
        if (playlistTitle != null) {
            builder.setPlaylistMetadata(
                MediaMetadata.Builder().setTitle(playlistTitle).build()
            )
        }
        return builder.build()
    }

    private fun buildPlaylistData(
        vm: SearchViewModel?,
        durationMs: Long,
        isLiked: Boolean,
        isBuffering: Boolean,
        isPlaying: Boolean,
        isPaused: Boolean,
    ): Triple<List<MediaItemData>, Int, List<String>> {
        if (vm != null) {
            val (tracks, curIdx) = vm.activeQueueWindow(maxBefore = 5, maxAfter = 30)
            if (tracks.isNotEmpty()) {
                pendingPlaceholderItem = null
                val safeIdx = curIdx.coerceIn(0, tracks.lastIndex)
                val items = ArrayList<MediaItemData>(tracks.size)
                val ids = ArrayList<String>(tracks.size)
                for (i in tracks.indices) {
                    val track = tracks[i]
                    val isCurrent = i == safeIdx
                    ids.add(track.id)
                    items.add(buildTrackItemData(i, track, isCurrent, durationMs, isLiked))
                }
                return Triple(items, safeIdx, ids)
            }
        }

        val bridgeTitle = MediaPlaybackBridge.currentTitle
        if (bridgeTitle.isNotBlank()) {
            val trackId = MediaPlaybackBridge.currentTrackId?.takeIf { it.isNotBlank() }
                ?: AutoMediaId.LEGACY_CURRENT_TRACK_ID
            val artworkUri = if (MediaPlaybackBridge.currentArtworkBitmap != null) {
                AutoArtworkRegistry.currentArtworkUri(context)
            } else {
                AutoArtworkRegistry.registerCoverUri(context, MediaPlaybackBridge.currentCoverUri, trackId)
                    ?: AutoArtworkRegistry.iconUri(context, AutoIcon.ALBUM)
            }
            val metadata = MediaMetadata.Builder()
                .setTitle(bridgeTitle)
                .setDisplayTitle(bridgeTitle)
                .setArtist(MediaPlaybackBridge.currentArtist.ifBlank { "YamSync" })
                .setAlbumTitle("YamSync")
                .setArtworkUri(artworkUri)
                .setUserRating(HeartRating(isLiked))
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
                .apply { if (durationMs > 0L) setDurationMs(durationMs) }
                .build()
            val item = MediaItem.Builder()
                .setMediaId(trackId)
                .setMediaMetadata(metadata)
                .build()
            val data = MediaItemData.Builder("bridge:$trackId")
                .setMediaItem(item)
                .setMediaMetadata(metadata)
                .setDurationUs(if (durationMs > 0L) durationMs * 1_000L else C.TIME_UNSET)
                .setIsSeekable(durationMs > 0L)
                .build()
            return Triple(listOf(data), 0, listOf(trackId))
        }

        if (isBuffering || isPlaying || isPaused) {
            val placeholder = pendingPlaceholderItem ?: MediaItem.Builder()
                .setMediaId(AutoMediaId.WaveDefault.encode())
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("YamSync")
                        .setArtist("Загрузка…")
                        .setArtworkUri(AutoArtworkRegistry.iconUri(context, AutoIcon.WAVES))
                        .setIsPlayable(true)
                        .setIsBrowsable(false)
                        .build()
                )
                .build()
            val data = MediaItemData.Builder("placeholder:${placeholder.mediaId}")
                .setMediaItem(placeholder)
                .setMediaMetadata(placeholder.mediaMetadata)
                .setDurationUs(C.TIME_UNSET)
                .setIsSeekable(false)
                .build()
            return Triple(listOf(data), 0, listOf(placeholder.mediaId))
        }

        return Triple(emptyList(), C.INDEX_UNSET, emptyList())
    }

    private fun buildTrackItemData(
        index: Int,
        track: FullTrackInfo,
        isCurrent: Boolean,
        currentDurationMs: Long,
        isCurrentLiked: Boolean,
    ): MediaItemData {
        val title = if (isCurrent && MediaPlaybackBridge.currentTitle.isNotBlank()) {
            MediaPlaybackBridge.currentTitle
        } else {
            track.title.ifBlank { "Трек" }
        }
        val artist = if (isCurrent && MediaPlaybackBridge.currentArtist.isNotBlank()) {
            MediaPlaybackBridge.currentArtist
        } else {
            track.artists.joinToString(", ") { it.name }.ifBlank { "YamSync" }
        }
        val album = track.albums.firstOrNull()?.title?.takeIf { it.isNotBlank() } ?: "YamSync"
        val resolvedDurMs = when {
            isCurrent && currentDurationMs > 0L -> currentDurationMs
            track.durationMs > 0L -> track.durationMs
            else -> 0L
        }
        val artworkUri = if (isCurrent && MediaPlaybackBridge.currentArtworkBitmap != null) {
            AutoArtworkRegistry.currentArtworkUri(context)
        } else {
            val cover = resolveTrackCoverUri(track.coverUri, track.id)
            AutoArtworkRegistry.registerCoverUri(context, cover, track.id)
                ?: AutoArtworkRegistry.iconUri(context, AutoIcon.ALBUM)
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setArtworkUri(artworkUri)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .apply {
                if (resolvedDurMs > 0L) setDurationMs(resolvedDurMs)
                if (isCurrent) setUserRating(HeartRating(isCurrentLiked))
            }
            .build()
        val item = MediaItem.Builder()
            .setMediaId(AutoMediaId.QueueTrack(track.id).encode())
            .setMediaMetadata(metadata)
            .build()
        return MediaItemData.Builder("$index:${track.id}")
            .setMediaItem(item)
            .setMediaMetadata(metadata)
            .setDurationUs(if (resolvedDurMs > 0L) resolvedDurMs * 1_000L else C.TIME_UNSET)
            .setIsSeekable(resolvedDurMs > 0L)
            .build()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        ensureControllerReady()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        AppLogger.d(TAG, "handleSetPlayWhenReady($playWhenReady)")
        if (playWhenReady) {
            // Media3 sends setMediaItems() followed immediately by play(); skip redundant onPlay()
            // so a freshly selected wave/playlist item isn't raced by resuming the previous track.
            if (SystemClock.uptimeMillis() < pendingMediaItemDispatchUntilMs) {
                return Futures.immediateVoidFuture()
            }
            ensureControllerReady()
            val onPlay = MediaPlaybackBridge.onPlay
            if (onPlay != null && (MediaPlaybackBridge.currentTitle.isNotBlank() || getViewModel()?.playerTrackId != null)) {
                onPlay.invoke()
            } else {
                onResumeOrStart()
            }
        } else {
            pendingMediaItemDispatchUntilMs = 0L
            MediaPlaybackBridge.onPause?.invoke()
        }
        notifyStateChanged()
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        // Автомагнитолы часто шлют STOP при смене источника: ставим на паузу, не сбрасывая очередь.
        AppLogger.d(TAG, "handleStop() -> pause")
        pendingMediaItemDispatchUntilMs = 0L
        MediaPlaybackBridge.onPause?.invoke()
        notifyStateChanged()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        ensureControllerReady()
        getViewModel()?.setShuffleEnabled(shuffleModeEnabled)
            ?: MediaPlaybackBridge.onShuffleChanged?.invoke(shuffleModeEnabled)
        notifyStateChanged()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        ensureControllerReady()
        val target = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> PlaybackRepeatMode.ONE
            Player.REPEAT_MODE_ALL -> PlaybackRepeatMode.ALL
            else -> PlaybackRepeatMode.OFF
        }
        getViewModel()?.setRepeatMode(target) ?: MediaPlaybackBridge.onRepeatModeChanged?.invoke(target)
        notifyStateChanged()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        AppLogger.d(TAG, "handleSeek(index=$mediaItemIndex, pos=$positionMs, cmd=$seekCommand)")
        ensureControllerReady()
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                pendingMediaItemDispatchUntilMs = 0L
                MediaPlaybackBridge.onNext?.invoke()
            }
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                pendingMediaItemDispatchUntilMs = 0L
                MediaPlaybackBridge.onPrev?.invoke()
            }
            Player.COMMAND_SEEK_TO_MEDIA_ITEM -> {
                val trackId = lastPlaylistTrackIds.getOrNull(mediaItemIndex)
                if (!trackId.isNullOrBlank()) {
                    pendingMediaItemDispatchUntilMs = 0L
                    getViewModel()?.playActiveQueueTrack(trackId)
                }
            }
            Player.COMMAND_SEEK_BACK -> {
                val base = getViewModel()?.playerPositionMs ?: MediaPlaybackBridge.currentPositionMs
                MediaPlaybackBridge.onSeek?.invoke((base - SEEK_INCREMENT_MS).coerceAtLeast(0L))
            }
            Player.COMMAND_SEEK_FORWARD -> {
                val base = getViewModel()?.playerPositionMs ?: MediaPlaybackBridge.currentPositionMs
                MediaPlaybackBridge.onSeek?.invoke(base + SEEK_INCREMENT_MS)
            }
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION -> {
                val target = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
                MediaPlaybackBridge.onSeek?.invoke(target)
            }
        }
        notifyStateChanged()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
        if (target != null) {
            AppLogger.d(TAG, "handleSetMediaItems(id=${target.mediaId}, query=${target.requestMetadata.searchQuery})")
            pendingPlaceholderItem = target
            pendingMediaItemDispatchUntilMs = SystemClock.uptimeMillis() + MEDIA_ITEM_DISPATCH_PLAY_GUARD_MS
            ensureControllerReady()
            onPlayMediaItem(target)
            notifyStateChanged()
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(
        index: Int,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<*> {
        val first = mediaItems.firstOrNull() ?: return Futures.immediateVoidFuture()
        return handleSetMediaItems(listOf(first), 0, C.TIME_UNSET)
    }

    override fun handleRelease(): ListenableFuture<*> {
        released = true
        pendingPlaceholderItem = null
        return Futures.immediateVoidFuture()
    }
}
