package io.github.audiz.auto

import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Rating
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.MediaSession.ControllerInfo
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.MediaPlaybackService
import io.github.audiz.MediaSessionHost
import io.github.audiz.SearchViewModel
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
internal class AutoMediaLibraryCallback(
    private val scope: CoroutineScope,
    private val ensureViewModel: () -> SearchViewModel?,
    private val getViewModel: () -> SearchViewModel?,
    private val libraryRepository: AutoMediaLibraryRepository,
    private val playbackController: AutoPlaybackController,
    private val onCustomButtonsChanged: () -> Unit,
    private val onClientConnected: () -> Unit,
) : MediaLibrarySession.Callback {

    companion object {
        private const val TAG = "AutoLibraryCallback"
    }

    internal fun isAutomotiveLike(session: MediaSession, controller: ControllerInfo): Boolean {
        if (session.isAutomotiveController(controller) || session.isAutoCompanionController(controller)) {
            return true
        }
        val pkg = controller.packageName.lowercase()
        return pkg.contains("gearhead") ||
            pkg.contains("automotive") ||
            pkg.contains(".car.") ||
            pkg.startsWith("com.google.android.projection")
    }

    override fun onConnect(
        session: MediaSession,
        controller: ControllerInfo,
    ): ConnectionResult {
        AppLogger.d(TAG, "onConnect: pkg=${controller.packageName}, auto=${isAutomotiveLike(session, controller)}")
        onClientConnected()

        val base = super.onConnect(session, controller)
        val sessionCommands = base.availableSessionCommands.buildUpon()
            .add(AutoCustomCommands.CMD_TOGGLE_LIKE)
            .add(AutoCustomCommands.CMD_DISLIKE)
            .add(AutoCustomCommands.CMD_TOGGLE_SHUFFLE)
            .add(AutoCustomCommands.CMD_CYCLE_REPEAT)
            .add(AutoCustomCommands.CMD_CLOSE_APP)
            .build()

        val sessionExtras = Bundle().apply {
            putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
            putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
        }

        val vm = getViewModel()
        val isLiked = vm?.isCurrentTrackLiked ?: MediaPlaybackBridge.isLiked
        val isShuffle = vm?.isShuffleEnabled ?: MediaPlaybackBridge.isShuffleEnabled
        val repeatMode = vm?.repeatMode ?: MediaPlaybackBridge.repeatMode
        val isWave = vm?.isWaveMode == true
        val buttons = if (isAutomotiveLike(session, controller)) {
            AutoCustomCommands.buildAutomotiveButtons(isLiked, isShuffle, repeatMode, isWave)
        } else {
            AutoCustomCommands.buildPhoneButtons(isLiked)
        }

        return ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(sessionCommands)
            .setAvailablePlayerCommands(base.availablePlayerCommands)
            .setCustomLayout(buttons)
            .setMediaButtonPreferences(buttons)
            .setSessionExtras(sessionExtras)
            .build()
    }

    override fun onGetLibraryRoot(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        AppLogger.d(
            TAG,
            "onGetLibraryRoot: pkg=${browser.packageName}, recent=${params?.isRecent}, " +
                "suggested=${params?.isSuggested}, offline=${params?.isOffline}",
        )
        scope.launch(Dispatchers.Main.immediate) {
            try {
                ensureViewModel()
                onClientConnected()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLogger.e(TAG, "Ошибка инициализации в onGetLibraryRoot: ${t.message}", t)
            }
        }
        val rootItem = libraryRepository.getLibraryRootItem(params)
        val rootParams = libraryRepository.buildRootParams()
        return Futures.immediateFuture(LibraryResult.ofItem(rootItem, rootParams))
    }

    override fun onGetChildren(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        parentId: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        AppLogger.d(TAG, "onGetChildren: parentId=$parentId, page=$page, pageSize=$pageSize")
        return launchFuture(
            onError = { LibraryResult.ofItemList(ImmutableList.of(), params) },
        ) {
            ensureViewModel()
            onClientConnected()
            val items = libraryRepository.getChildren(parentId, page, pageSize)
            LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
        }
    }

    override fun onGetItem(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> {
        return launchFuture(
            onError = { LibraryResult.ofError(SessionError(SessionError.ERROR_BAD_VALUE, "Item not found")) },
        ) {
            ensureViewModel()
            val item = libraryRepository.getItem(mediaId)
            if (item != null) {
                LibraryResult.ofItem(item, null)
            } else {
                LibraryResult.ofError(SessionError(SessionError.ERROR_BAD_VALUE, "Unknown mediaId: $mediaId"))
            }
        }
    }

    override fun onSearch(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        query: String,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
        AppLogger.d(TAG, "onSearch: query='$query'")
        scope.launch {
            try {
                ensureViewModel()
                val count = libraryRepository.search(query)
                session.notifySearchResultChanged(browser, query, count, params)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLogger.e(TAG, "Ошибка поиска '$query': ${t.message}", t)
                session.notifySearchResultChanged(browser, query, 0, params)
            }
        }
        return Futures.immediateFuture(LibraryResult.ofVoid(params))
    }

    override fun onGetSearchResult(
        session: MediaLibrarySession,
        browser: ControllerInfo,
        query: String,
        page: Int,
        pageSize: Int,
        params: LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        return launchFuture(
            onError = { LibraryResult.ofItemList(ImmutableList.of(), params) },
        ) {
            ensureViewModel()
            val items = libraryRepository.getSearchResult(query, page, pageSize)
            LibraryResult.ofItemList(ImmutableList.copyOf(items), params)
        }
    }

    override fun onAddMediaItems(
        mediaSession: MediaSession,
        controller: ControllerInfo,
        mediaItems: List<MediaItem>,
    ): ListenableFuture<List<MediaItem>> {
        return launchFuture(onError = { mediaItems }) {
            ensureViewModel()
            mediaItems.map { incoming ->
                if (incoming.requestMetadata.searchQuery != null) {
                    incoming
                } else {
                    libraryRepository.getItem(incoming.mediaId) ?: incoming
                }
            }
        }
    }

    override fun onSetMediaItems(
        mediaSession: MediaSession,
        controller: ControllerInfo,
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        return launchFuture(
            onError = { MediaItemsWithStartPosition(mediaItems, startIndex.coerceAtLeast(0), startPositionMs) },
        ) {
            ensureViewModel()
            val resolved = mediaItems.map { incoming ->
                if (incoming.requestMetadata.searchQuery != null) {
                    incoming
                } else {
                    libraryRepository.getItem(incoming.mediaId) ?: incoming
                }
            }
            val safeIndex = if (resolved.isEmpty()) 0 else startIndex.coerceIn(0, resolved.lastIndex)
            MediaItemsWithStartPosition(resolved, safeIndex, startPositionMs)
        }
    }

    override fun onPlaybackResumption(
        mediaSession: MediaSession,
        controller: ControllerInfo,
    ): ListenableFuture<MediaItemsWithStartPosition> {
        AppLogger.d(TAG, "onPlaybackResumption: pkg=${controller.packageName}")
        return launchFuture(
            onError = {
                MediaItemsWithStartPosition(
                    listOf(
                        MediaItem.Builder()
                            .setMediaId(AutoMediaId.ResumeLastSession.encode())
                            .build()
                    ),
                    0,
                    0L,
                )
            },
        ) {
            playbackController.buildResumptionItems()
        }
    }

    override fun onSetRating(
        session: MediaSession,
        controller: ControllerInfo,
        mediaId: String,
        rating: Rating,
    ): ListenableFuture<SessionResult> = handleToggleLikeCommand()

    override fun onSetRating(
        session: MediaSession,
        controller: ControllerInfo,
        rating: Rating,
    ): ListenableFuture<SessionResult> = handleToggleLikeCommand()

    override fun onCustomCommand(
        session: MediaSession,
        controller: ControllerInfo,
        customCommand: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult> {
        AppLogger.d(TAG, "onCustomCommand: ${customCommand.customAction} from ${controller.packageName}")
        return when (customCommand.customAction) {
            MediaPlaybackService.ACTION_TOGGLE_LIKE -> handleToggleLikeCommand()
            MediaPlaybackService.ACTION_DISLIKE -> {
                scope.launch(Dispatchers.Main.immediate) {
                    ensureViewModel()
                    MediaPlaybackBridge.onDislike?.invoke()
                    onCustomButtonsChanged()
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            MediaPlaybackService.ACTION_TOGGLE_SHUFFLE -> {
                scope.launch(Dispatchers.Main.immediate) {
                    ensureViewModel()?.toggleShuffle()
                    onCustomButtonsChanged()
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            MediaPlaybackService.ACTION_CYCLE_REPEAT -> {
                scope.launch(Dispatchers.Main.immediate) {
                    ensureViewModel()?.cycleRepeatMode()
                    onCustomButtonsChanged()
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            MediaPlaybackService.ACTION_CLOSE_APP -> {
                scope.launch(Dispatchers.Main.immediate) {
                    MediaPlaybackBridge.onCloseApp?.invoke()
                }
                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            else -> super.onCustomCommand(session, controller, customCommand, args)
        }
    }

    override fun onMediaButtonEvent(
        session: MediaSession,
        controllerInfo: ControllerInfo,
        intent: Intent,
    ): Boolean {
        val keyEvent = MediaSessionHost.extractKeyEvent(intent)
            ?: return super.onMediaButtonEvent(session, controllerInfo, intent)
        return MediaSessionHost.handleKeyEvent(keyEvent, "Media3Session.onMediaButtonEvent") ||
            super.onMediaButtonEvent(session, controllerInfo, intent)
    }

    private fun handleToggleLikeCommand(): ListenableFuture<SessionResult> {
        scope.launch(Dispatchers.Main.immediate) {
            ensureViewModel()
            MediaPlaybackBridge.onToggleLike?.invoke()
            onCustomButtonsChanged()
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun <T> launchFuture(
        onError: () -> T,
        block: suspend () -> T,
    ): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        val job = scope.launch {
            try {
                future.set(block())
            } catch (e: CancellationException) {
                future.cancel(false)
                throw e
            } catch (t: Throwable) {
                AppLogger.e(TAG, "Ошибка асинхронного колбэка MediaLibrary: ${t.message}", t)
                future.set(onError())
            }
        }
        future.addListener(
            { if (future.isCancelled) job.cancel() },
            MoreExecutors.directExecutor(),
        )
        return future
    }
}
