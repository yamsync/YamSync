package io.github.audiz

import android.os.Build
import android.os.Environment
import java.io.File

private fun hasPublicStorageWriteAccess(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

private fun canWriteNonMediaFiles(dir: File): Boolean {
    if (!dir.exists() && !dir.mkdirs()) return false
    if (!dir.isDirectory || !dir.canWrite()) return false
    // На Android 11+ без MANAGE_EXTERNAL_STORAGE FUSE возвращает true для canWrite() в Music/,
    // но отклоняет создание .json/.tmp файлов с EPERM — проверяем реальной записью.
    val probe = File(dir, ".yamsync_write_probe.tmp")
    return try {
        probe.writeText("ok")
        probe.delete()
        true
    } catch (_: Throwable) {
        runCatching { probe.delete() }
        false
    }
}

actual fun getDefaultMusicDir(): String {
    val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
    val publicDir = File(musicDir, "YandexDownloader")
    return try {
        if (hasPublicStorageWriteAccess() && canWriteNonMediaFiles(publicDir)) {
            publicDir.absolutePath
        } else {
            val appExt = AppContextHolder.appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
            val appDir = if (appExt != null) File(appExt, "YandexDownloader") else null
            if (appDir != null && !appDir.exists()) appDir.mkdirs()
            appDir?.absolutePath ?: publicDir.absolutePath
        }
    } catch (_: Exception) {
        publicDir.absolutePath
    }
}

actual fun saveMusicStoragePath(path: String) {
    AppContextHolder.saveStoragePath(path)
}

actual fun loadMusicStoragePath(): String? {
    return AppContextHolder.loadStoragePath()
}
