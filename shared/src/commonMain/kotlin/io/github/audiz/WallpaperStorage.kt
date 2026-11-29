package io.github.audiz

internal const val WALLPAPER_MAX_SIDE = 1600

internal expect fun loadCustomWallpaper(): ByteArray?
internal expect fun importCustomWallpaper(source: String): ByteArray?
