package io.github.audiz

import com.sun.jna.Function
import com.sun.jna.Callback
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import io.github.audiz.player.PlaybackRepeatMode
import io.github.audiz.util.AppLogger

/**
 * 🍎 Интеграция с системным Now Playing macOS (MediaPlayer.framework).
 * Регистрирует обработчики MPRemoteCommandCenter, через которые macOS доставляет события
 * мультимедиа-клавиш (F7/F8/F9), Пункта управления и наушников, и публикует MPNowPlayingInfoCenter.
 * Вызовы Objective-C выполняются через JNA и libobjc без нативных зависимостей.
 */
class MacMediaControls(
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onTogglePlayPause: () -> Unit,
    private val onNext: () -> Unit,
    private val onPrev: () -> Unit,
    private val onSeek: (Long) -> Unit,
    private val onRepeatModeChanged: ((PlaybackRepeatMode) -> Unit)? = null,
    private val onShuffleChanged: ((Boolean) -> Unit)? = null,
) {
    private companion object {
        const val TAG = "MacMediaControls"
        const val BLOCK_IS_GLOBAL = 0x10000000
        const val STATUS_SUCCESS = 0L
        const val STATE_PLAYING = 1L
        const val STATE_PAUSED = 2L
        const val STATE_STOPPED = 3L
        const val REPEAT_OFF = 0L
        const val REPEAT_ONE = 1L
        const val REPEAT_ALL = 2L
        const val SHUFFLE_OFF = 0L
        const val SHUFFLE_ITEMS = 1L
    }

    /** Сигнатура блока-обработчика: NSInteger (^)(MPRemoteCommandEvent *event) */
    fun interface BlockInvoke : Callback {
        fun invoke(block: Pointer?, event: Pointer?): Long
    }

    @Structure.FieldOrder("reserved", "size")
    class BlockDescriptor : Structure() {
        @JvmField var reserved: Long = 0
        @JvmField var size: Long = 0
    }

    @Structure.FieldOrder("isa", "flags", "reserved", "invoke", "descriptor")
    class BlockLiteral : Structure() {
        @JvmField var isa: Pointer? = null
        @JvmField var flags: Int = 0
        @JvmField var reserved: Int = 0
        @JvmField var invoke: Pointer? = null
        @JvmField var descriptor: Pointer? = null
    }

    private val lock = Any()
    private var started = false

    private lateinit var objc: NativeLibrary
    private lateinit var mediaPlayer: NativeLibrary
    private lateinit var msgSend: Function
    private lateinit var selRegister: Function
    private lateinit var getClass: Function
    private lateinit var poolPush: Function
    private lateinit var poolPop: Function

    // Ссылки на нативные блоки и колбэки нельзя отдавать сборщику мусора
    private val keepAlive = mutableListOf<Any>()
    private val selCache = HashMap<String, Pointer>()

    private var commandCenter: Pointer? = null
    private var infoCenter: Pointer? = null

    private var title = ""
    private var artist = ""
    private var album = ""
    private var durationSec = 0.0
    private var positionSec = 0.0
    private var rate = 0.0
    private var hasTrack = false
    private var repeatMode: PlaybackRepeatMode = PlaybackRepeatMode.DEFAULT
    private var shuffleEnabled = false

    fun start() {
        synchronized(lock) {
            if (started) return
            val isMac = System.getProperty("os.name")?.lowercase()?.contains("mac") == true
            if (!isMac) return

            objc = NativeLibrary.getInstance("objc")
            mediaPlayer = NativeLibrary.getInstance("/System/Library/Frameworks/MediaPlayer.framework/MediaPlayer")
            NativeLibrary.getInstance("/System/Library/Frameworks/Foundation.framework/Foundation")
            msgSend = objc.getFunction("objc_msgSend")
            selRegister = objc.getFunction("sel_registerName")
            getClass = objc.getFunction("objc_getClass")
            poolPush = objc.getFunction("objc_autoreleasePoolPush")
            poolPop = objc.getFunction("objc_autoreleasePoolPop")

            withPool {
                commandCenter = send(cls("MPRemoteCommandCenter"), "sharedCommandCenter")
                infoCenter = send(cls("MPNowPlayingInfoCenter"), "defaultCenter")

                registerCommand("playCommand") { onPlay(); STATUS_SUCCESS }
                registerCommand("pauseCommand") { onPause(); STATUS_SUCCESS }
                registerCommand("togglePlayPauseCommand") { onTogglePlayPause(); STATUS_SUCCESS }
                registerCommand("nextTrackCommand") { onNext(); STATUS_SUCCESS }
                registerCommand("previousTrackCommand") { onPrev(); STATUS_SUCCESS }
                registerCommand("changePlaybackPositionCommand") { event ->
                    if (event != null) {
                        val seconds = sendDouble(event, "positionTime")
                        onSeek((seconds * 1000.0).toLong())
                    }
                    STATUS_SUCCESS
                }
                registerCommand("changeRepeatModeCommand") { event ->
                    val mode = if (event != null) {
                        when (sendLong(event, "repeatType")) {
                            REPEAT_OFF -> PlaybackRepeatMode.OFF
                            REPEAT_ONE -> PlaybackRepeatMode.ONE
                            REPEAT_ALL -> PlaybackRepeatMode.ALL
                            else -> repeatMode.next()
                        }
                    } else {
                        repeatMode.next()
                    }
                    repeatMode = mode
                    onRepeatModeChanged?.invoke(mode)
                    STATUS_SUCCESS
                }
                registerCommand("changeShuffleModeCommand") { event ->
                    val enabled = if (event != null) {
                        sendLong(event, "shuffleType") != SHUFFLE_OFF
                    } else {
                        !shuffleEnabled
                    }
                    shuffleEnabled = enabled
                    onShuffleChanged?.invoke(enabled)
                    STATUS_SUCCESS
                }
                applyRepeatModeLocked()
                applyShuffleStateLocked()
                // Метка «Playing/Paused» нужна, чтобы macOS считала приложение активным Now Playing
                send(infoCenter!!, "setPlaybackState:", STATE_STOPPED)
            }
            started = true
            AppLogger.i(TAG, "🍎 MPRemoteCommandCenter зарегистрирован")
        }
    }

    fun updateMetadata(title: String, artist: String, album: String, durationMs: Long) {
        synchronized(lock) {
            if (!started) return
            this.title = title
            this.artist = artist
            this.album = album
            this.durationSec = durationMs / 1000.0
            this.hasTrack = true
            publishInfo()
        }
    }

    fun updatePlaybackState(isPlaying: Boolean, isPaused: Boolean, positionMs: Long) {
        synchronized(lock) {
            if (!started) return
            positionSec = positionMs / 1000.0
            rate = if (isPlaying) 1.0 else 0.0
            val state = when {
                isPlaying -> STATE_PLAYING
                isPaused -> STATE_PAUSED
                else -> STATE_STOPPED
            }
            withPool {
                send(infoCenter!!, "setPlaybackState:", state)
            }
            publishInfo()
        }
    }

    fun updateRepeatMode(mode: PlaybackRepeatMode) {
        synchronized(lock) {
            repeatMode = mode
            if (!started) return
            withPool { applyRepeatModeLocked() }
        }
    }

    fun updateShuffleState(enabled: Boolean) {
        synchronized(lock) {
            shuffleEnabled = enabled
            if (!started) return
            withPool { applyShuffleStateLocked() }
        }
    }

    private fun applyRepeatModeLocked() {
        val center = commandCenter ?: return
        val cmd = send(center, "changeRepeatModeCommand") ?: return
        val value = when (repeatMode) {
            PlaybackRepeatMode.OFF -> REPEAT_OFF
            PlaybackRepeatMode.ONE -> REPEAT_ONE
            PlaybackRepeatMode.ALL -> REPEAT_ALL
        }
        send(cmd, "setCurrentRepeatType:", value)
    }

    private fun applyShuffleStateLocked() {
        val center = commandCenter ?: return
        val cmd = send(center, "changeShuffleModeCommand") ?: return
        send(cmd, "setCurrentShuffleType:", if (shuffleEnabled) SHUFFLE_ITEMS else SHUFFLE_OFF)
    }

    fun clear() {
        synchronized(lock) {
            if (!started) return
            hasTrack = false
            rate = 0.0
            positionSec = 0.0
            withPool {
                send(infoCenter!!, "setNowPlayingInfo:", Pointer.NULL)
                send(infoCenter!!, "setPlaybackState:", STATE_STOPPED)
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
            try {
                withPool {
                    val center = commandCenter
                    if (center != null) {
                        for (name in COMMANDS) {
                            val cmd = send(center, name) ?: continue
                            send(cmd, "removeTarget:", Pointer.NULL)
                            send(cmd, "setEnabled:", false)
                        }
                    }
                    send(infoCenter!!, "setNowPlayingInfo:", Pointer.NULL)
                    send(infoCenter!!, "setPlaybackState:", STATE_STOPPED)
                }
            } catch (e: Throwable) {
                AppLogger.e(TAG, "Ошибка остановки Now Playing: ${e.message}", e)
            }
            keepAlive.clear()
        }
    }

    private val COMMANDS = listOf(
        "playCommand", "pauseCommand", "togglePlayPauseCommand",
        "nextTrackCommand", "previousTrackCommand", "changePlaybackPositionCommand",
        "changeRepeatModeCommand", "changeShuffleModeCommand"
    )

    // region Now Playing info

    private fun publishInfo() {
        if (!hasTrack) return
        withPool {
            val dict = send(cls("NSMutableDictionary"), "dictionary") ?: return@withPool
            fun put(key: String, value: Pointer?) {
                val k = mediaPlayer.getGlobalVariableAddress(key).getPointer(0)
                send(dict, "setObject:forKey:", value, k)
            }
            put("MPMediaItemPropertyTitle", nsString(title))
            put("MPMediaItemPropertyArtist", nsString(artist))
            put("MPMediaItemPropertyAlbumTitle", nsString(album))
            put("MPMediaItemPropertyPlaybackDuration", nsNumber(durationSec))
            put("MPNowPlayingInfoPropertyElapsedPlaybackTime", nsNumber(positionSec))
            put("MPNowPlayingInfoPropertyPlaybackRate", nsNumber(rate))
            send(infoCenter!!, "setNowPlayingInfo:", dict)
        }
    }

    // endregion

    // region Objective-C helpers

    private fun registerCommand(name: String, handler: (Pointer?) -> Long) {
        val center = commandCenter ?: return
        val command = send(center, name) ?: return
        val invoke = BlockInvoke { _, event ->
            try {
                handler(event)
            } catch (e: Throwable) {
                AppLogger.e(TAG, "Ошибка обработчика $name: ${e.message}", e)
                STATUS_SUCCESS
            }
        }
        val descriptor = BlockDescriptor().apply {
            reserved = 0
            size = 32L // sizeof(Block_literal) на 64-битных платформах
            write()
        }
        val block = BlockLiteral().apply {
            isa = NativeLibrary.getInstance("System").getGlobalVariableAddress("_NSConcreteGlobalBlock")
            flags = BLOCK_IS_GLOBAL
            this.invoke = com.sun.jna.CallbackReference.getFunctionPointer(invoke)
            this.descriptor = descriptor.pointer
            write()
        }
        keepAlive += invoke
        keepAlive += descriptor
        keepAlive += block
        send(command, "setEnabled:", true)
        send(command, "addTargetWithHandler:", block.pointer)
    }

    private inline fun <T> withPool(block: () -> T): T {
        val pool = poolPush.invokePointer(emptyArray())
        try {
            return block()
        } finally {
            poolPop.invoke(Void.TYPE, arrayOf<Any?>(pool))
        }
    }

    private fun cls(name: String): Pointer = getClass.invokePointer(arrayOf<Any?>(name))

    private fun sel(name: String): Pointer =
        selCache.getOrPut(name) { selRegister.invokePointer(arrayOf<Any?>(name)) }

    private fun send(target: Pointer, selector: String, vararg args: Any?): Pointer? {
        val all = arrayOf<Any?>(target, sel(selector), *args)
        return msgSend.invokePointer(all)
    }

    private fun sendDouble(target: Pointer, selector: String): Double =
        msgSend.invokeDouble(arrayOf<Any?>(target, sel(selector)))

    private fun sendLong(target: Pointer, selector: String): Long =
        msgSend.invokeLong(arrayOf<Any?>(target, sel(selector)))

    private fun nsString(value: String): Pointer? =
        send(cls("NSString"), "stringWithUTF8String:", value)

    private fun nsNumber(value: Double): Pointer? =
        send(cls("NSNumber"), "numberWithDouble:", value)

    // endregion
}
