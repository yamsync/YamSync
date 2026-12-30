package io.github.audiz.android

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import io.github.audiz.AppContextHolder
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.SearchViewModel
import io.github.audiz.util.AppLogger
import java.io.File
import java.util.Date

class YamSyncApplication : Application(), ViewModelStoreOwner {

    override val viewModelStore: ViewModelStore = ViewModelStore()
    private val viewModelLock = Any()
    @Volatile private var activeSearchViewModel: SearchViewModel? = null

    private val viewModelFactory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(SearchViewModel::class.java)) {
                return SearchViewModel() as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }

    override fun onCreate() {
        super.onCreate()
        AppContextHolder.appContext = applicationContext
        installCrashHandler()

        // Привязываем контроллер плеера к процессу Application, а не к MainActivity,
        // чтобы закрытие/сворачивание Activity на автомагнитоле не вызывало onCleared() и не обрывало звук.
        MediaPlaybackBridge.getViewModel = { activeSearchViewModel }
        MediaPlaybackBridge.ensureViewModel = { ensureSearchViewModel() }
        MediaPlaybackBridge.ensureControllerInitialized = { ensureSearchViewModel() }
        MediaPlaybackBridge.releaseControllerHandler = { releaseSearchViewModel() }
    }

    fun ensureSearchViewModel(): SearchViewModel = synchronized(viewModelLock) {
        ViewModelProvider(this, viewModelFactory)[SearchViewModel::class.java].also {
            activeSearchViewModel = it
        }
    }

    private fun releaseSearchViewModel() = synchronized(viewModelLock) {
        activeSearchViewModel = null
        viewModelStore.clear()
    }

    private fun installCrashHandler() {
        val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
        val crashFile = File(applicationContext.filesDir, "crash_log.txt")
        if (crashFile.exists()) {
            try {
                val prevCrash = crashFile.readText()
                if (prevCrash.isNotBlank()) {
                    AppLogger.e("CrashHandler", "Предыдущее аварийное завершение:\n$prevCrash")
                }
            } catch (_: Throwable) {}
        }

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val stackTrace = throwable.stackTraceToString()
                System.err.println("CRITICAL UNCAUGHT EXCEPTION on thread ${thread.name}: $stackTrace")
                AppLogger.e("CrashHandler", "Критическая ошибка на потоке ${thread.name}", throwable)
                crashFile.writeText("Time: ${Date()}\nThread: ${thread.name}\n$stackTrace\n")
            } catch (_: Throwable) {}
            originalHandler?.uncaughtException(thread, throwable)
        }
    }
}
