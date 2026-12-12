package io.github.audiz.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.Structure
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.skiko.SystemTheme
import org.jetbrains.skiko.currentSystemTheme
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import java.awt.event.WindowEvent

@Composable
actual fun rememberSystemInDarkTheme(): Boolean = SystemThemeMonitor.isDark.collectAsState().value

actual fun defaultAppTheme(): String =
    if (System.getProperty("os.name")?.lowercase()?.contains("mac") == true) "System" else "Dark"

/**
 * Отслеживает системную тему на Desktop без polling:
 * — на macOS подписывается на NSDistributedNotificationCenter (AppleInterfaceThemeChangedNotification)
 *   и читает актуальный AppleInterfaceStyle через CoreFoundation;
 * — на всех ОС обновляет значение при активации/фокусе окна.
 */
internal object SystemThemeMonitor {
    private const val TAG = "SystemThemeMonitor"
    private const val BLOCK_IS_GLOBAL = 0x10000000
    private const val CF_STRING_ENCODING_UTF8 = 0x08000100

    private val isMacOs: Boolean =
        System.getProperty("os.name")?.lowercase()?.contains("mac") == true

    private var macBridge: MacThemeBridge? = null
    private val _isDark = MutableStateFlow(false)
    val isDark: StateFlow<Boolean> = _isDark.asStateFlow()

    init {
        if (isMacOs) {
            macBridge = runCatching { MacThemeBridge(::refresh) }.getOrNull()
        }
        _isDark.value = querySystemDarkTheme()
        registerAwtActivationListener()
    }

    fun refresh() {
        val next = querySystemDarkTheme()
        if (_isDark.value != next) {
            _isDark.value = next
        }
    }

    private fun querySystemDarkTheme(): Boolean {
        if (isMacOs) {
            macBridge?.readDarkAppearance()?.let { return it }
        }
        return runCatching { currentSystemTheme == SystemTheme.DARK }.getOrDefault(false)
    }

    private fun registerAwtActivationListener() {
        try {
            val listener = AWTEventListener { event ->
                if (event is WindowEvent &&
                    (event.id == WindowEvent.WINDOW_ACTIVATED || event.id == WindowEvent.WINDOW_GAINED_FOCUS)
                ) {
                    refresh()
                }
            }
            Toolkit.getDefaultToolkit().addAWTEventListener(listener, AWTEvent.WINDOW_EVENT_MASK)
        } catch (_: Throwable) {
            // Headless-окружение (например, юнит-тесты) — игнорируем
        }
    }

    fun interface BlockInvoke : Callback {
        fun invoke(block: Pointer?, notification: Pointer?)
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

    private class MacThemeBridge(private val onChanged: () -> Unit) {
        private val objc: NativeLibrary = NativeLibrary.getInstance("objc")
        private val coreFoundation: NativeLibrary =
            NativeLibrary.getInstance("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")

        private val msgSend: Function = objc.getFunction("objc_msgSend")
        private val selRegister: Function = objc.getFunction("sel_registerName")
        private val getClass: Function = objc.getFunction("objc_getClass")
        private val poolPush: Function = objc.getFunction("objc_autoreleasePoolPush")
        private val poolPop: Function = objc.getFunction("objc_autoreleasePoolPop")

        private val cfAppSync: Function = coreFoundation.getFunction("CFPreferencesAppSynchronize")
        private val cfCopyAppValue: Function = coreFoundation.getFunction("CFPreferencesCopyAppValue")
        private val cfStringCreate: Function = coreFoundation.getFunction("CFStringCreateWithCString")
        private val cfRelease: Function = coreFoundation.getFunction("CFRelease")
        private val kAnyApplication: Pointer =
            coreFoundation.getGlobalVariableAddress("kCFPreferencesAnyApplication").getPointer(0)

        private val keepAlive = mutableListOf<Any>()

        init {
            NativeLibrary.getInstance("/System/Library/Frameworks/Foundation.framework/Foundation")
            registerObserver()
        }

        fun readDarkAppearance(): Boolean? = try {
            withPool {
                // Синхронизируем с cfprefsd, чтобы автоматическая смена дня/ночи в macOS была видна сразу.
                cfAppSync.invokeInt(arrayOf<Any?>(kAnyApplication))
                val key = cfStringCreate.invokePointer(
                    arrayOf<Any?>(Pointer.NULL, "AppleInterfaceStyle", CF_STRING_ENCODING_UTF8)
                ) ?: return@withPool null
                try {
                    val value = cfCopyAppValue.invokePointer(arrayOf<Any?>(key, kAnyApplication))
                        ?: return@withPool false
                    try {
                        val utf8 = send(value, "UTF8String")?.getString(0, "UTF-8")
                        utf8.equals("Dark", ignoreCase = true)
                    } finally {
                        cfRelease.invoke(Void.TYPE, arrayOf<Any?>(value))
                    }
                } finally {
                    cfRelease.invoke(Void.TYPE, arrayOf<Any?>(key))
                }
            }
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось прочитать AppleInterfaceStyle: ${e.message}")
            null
        }

        private fun registerObserver() {
            try {
                withPool {
                    val center = send(cls("NSDistributedNotificationCenter"), "defaultCenter") ?: return@withPool
                    val name = nsString("AppleInterfaceThemeChangedNotification") ?: return@withPool
                    val callback = BlockInvoke { _, _ ->
                        try {
                            onChanged()
                        } catch (_: Throwable) {}
                    }
                    val descriptor = BlockDescriptor().apply {
                        reserved = 0
                        size = 32L
                        write()
                    }
                    val block = BlockLiteral().apply {
                        isa = NativeLibrary.getInstance("System").getGlobalVariableAddress("_NSConcreteGlobalBlock")
                        flags = BLOCK_IS_GLOBAL
                        this.invoke = CallbackReference.getFunctionPointer(callback)
                        this.descriptor = descriptor.pointer
                        write()
                    }
                    val observerToken = send(
                        center,
                        "addObserverForName:object:queue:usingBlock:",
                        name,
                        Pointer.NULL,
                        Pointer.NULL,
                        block.pointer,
                    )
                    keepAlive += callback
                    keepAlive += descriptor
                    keepAlive += block
                    if (observerToken != null) keepAlive += observerToken
                }
            } catch (e: Throwable) {
                AppLogger.w(TAG, "Не удалось подписаться на смену темы macOS: ${e.message}")
            }
        }

        private inline fun <T> withPool(block: () -> T): T {
            val pool = poolPush.invokePointer(emptyArray())
            return try {
                block()
            } finally {
                poolPop.invoke(Void.TYPE, arrayOf<Any?>(pool))
            }
        }

        private fun cls(name: String): Pointer = getClass.invokePointer(arrayOf<Any?>(name))

        private fun sel(name: String): Pointer = selRegister.invokePointer(arrayOf<Any?>(name))

        private fun send(target: Pointer, selector: String, vararg args: Any?): Pointer? =
            msgSend.invokePointer(arrayOf<Any?>(target, sel(selector), *args))

        private fun nsString(value: String): Pointer? =
            send(cls("NSString"), "stringWithUTF8String:", value)
    }
}
