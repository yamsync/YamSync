package io.github.audiz

import androidx.compose.runtime.Composable

expect val isPlatformPickerSupported: Boolean

expect fun pickDirectory(): String?

expect fun pickAudioOrPlaylistFile(): String?

expect fun pickSaveFile(defaultFileName: String, title: String = "Сохранить трек"): String?

expect fun launchDirectoryPicker(onResult: (String?) -> Unit)

expect fun launchAudioOrPlaylistFilePicker(onResult: (String?) -> Unit)

expect fun getPlatformPresetDirectories(): List<Pair<String, String>>

@Composable
internal expect fun rememberWallpaperPicker(onResult: (String) -> Unit, onUnavailable: () -> Unit): () -> Unit
