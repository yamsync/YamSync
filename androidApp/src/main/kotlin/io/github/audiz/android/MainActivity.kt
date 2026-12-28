package io.github.audiz.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import io.github.audiz.AndroidFilePickerBridge
import io.github.audiz.App
import io.github.audiz.AppContextHolder
import io.github.audiz.DeepLinkHandler
import io.github.audiz.MediaPlaybackBridge
import io.github.audiz.MediaSessionHost
import io.github.audiz.util.AppLogger

class MainActivity : ComponentActivity() {

    companion object {
        @Volatile private var hasRequestedStartupPermissions = false
    }

    private var pendingDirectoryCallback: ((String?) -> Unit)? = null
    private var pendingFileCallback: ((String?) -> Unit)? = null

    private var closeAppCallback: (() -> Unit)? = null
    private var directoryPickerCallback: (((String?) -> Unit) -> Unit)? = null
    private var filePickerCallback: (((String?) -> Unit) -> Unit)? = null

    private val openDocumentTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val path = uri?.let { AndroidFilePickerBridge.resolveTreeUriToPath(applicationContext, it) }
        pendingDirectoryCallback?.invoke(path)
        pendingDirectoryCallback = null
    }

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val path = uri?.let { AndroidFilePickerBridge.resolveDocUriToPath(applicationContext, it) }
        pendingFileCallback?.invoke(path)
        pendingFileCallback = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContextHolder.appContext = applicationContext
        volumeControlStream = AudioManager.STREAM_MUSIC

        val closeHandler: () -> Unit = {
            try {
                finishAndRemoveTask()
            } catch (_: Throwable) {
                finishAffinity()
            }
        }
        closeAppCallback = closeHandler
        MediaPlaybackBridge.closeAppHandler = closeHandler

        val dirLauncher: ((String?) -> Unit) -> Unit = { callback ->
            pendingDirectoryCallback = callback
            try {
                openDocumentTreeLauncher.launch(null)
            } catch (t: Throwable) {
                println("MainActivity: Ошибка launch OpenDocumentTree: ${t.message}")
                pendingDirectoryCallback = null
                callback(null)
            }
        }
        directoryPickerCallback = dirLauncher
        AndroidFilePickerBridge.directoryPickerLauncher = dirLauncher

        val fileLauncher: ((String?) -> Unit) -> Unit = { callback ->
            pendingFileCallback = callback
            try {
                openDocumentLauncher.launch(arrayOf("audio/*", "application/ogg", "application/x-mpegurl", "audio/x-scpls"))
            } catch (t: Throwable) {
                println("MainActivity: Ошибка launch OpenDocument: ${t.message}")
                pendingFileCallback = null
                callback(null)
            }
        }
        filePickerCallback = fileLauncher
        AndroidFilePickerBridge.filePickerLauncher = fileLauncher

        // Безопасная обработка «Назад» на корневом экране: сворачиваем задачу в фон,
        // сохраняя воспроизведение в фоновом сервисе.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                try {
                    if (!moveTaskToBack(false)) {
                        finish()
                    }
                } catch (e: Throwable) {
                    println("MainActivity: Ошибка при moveTaskToBack: ${e.message}")
                    try { finish() } catch (_: Throwable) {}
                }
            }
        })

        intent?.dataString?.let { url ->
            DeepLinkHandler.handleUrl(url)
        }

        requestStartupPermissionsOnce()

        val searchViewModel = (application as YamSyncApplication).ensureSearchViewModel()
        setContent {
            App(searchViewModel = searchViewModel)
        }
    }

    private fun requestStartupPermissionsOnce() {
        if (hasRequestedStartupPermissions) return
        hasRequestedStartupPermissions = true

        val permissionsToRequest = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
        } else {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q) {
                if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    permissionsToRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionsToRequest.add(Manifest.permission.RECORD_AUDIO)
        }
        if (permissionsToRequest.isNotEmpty()) {
            requestPermissions(permissionsToRequest.toTypedArray(), 101)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.dataString?.let { url ->
            DeepLinkHandler.handleUrl(url)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (MediaSessionHost.isMediaKeyCode(event.keyCode)) {
            if (MediaSessionHost.handleKeyEvent(event, "MainActivity.dispatchKeyEvent")) {
                return true
            }
        } else if (shouldLogDiagnosticKeyEvent(event)) {
            val actionName = if (event.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP"
            AppLogger.d(
                "MainActivity",
                "KeyEvent: action=$actionName code=${event.keyCode}(${KeyEvent.keyCodeToString(event.keyCode)}) " +
                    "scan=${event.scanCode} source=0x${event.source.toString(16)}"
            )
        }
        return super.dispatchKeyEvent(event)
    }

    private fun shouldLogDiagnosticKeyEvent(event: KeyEvent): Boolean {
        if ((event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) || event.repeatCount > 0) {
            return false
        }
        if (event.unicodeChar != 0) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_APP_SWITCH,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_SHIFT_LEFT,
            KeyEvent.KEYCODE_SHIFT_RIGHT -> false
            else -> true
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (MediaPlaybackBridge.closeAppHandler === closeAppCallback) {
            MediaPlaybackBridge.closeAppHandler = null
        }
        if (AndroidFilePickerBridge.directoryPickerLauncher === directoryPickerCallback) {
            AndroidFilePickerBridge.directoryPickerLauncher = null
        }
        if (AndroidFilePickerBridge.filePickerLauncher === filePickerCallback) {
            AndroidFilePickerBridge.filePickerLauncher = null
        }
    }
}
