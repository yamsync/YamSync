package io.github.audiz.ui

import androidx.compose.runtime.Composable

/** Возвращает true, если в системе сейчас активна тёмная тема, и реагирует на её смену. */
@Composable
expect fun rememberSystemInDarkTheme(): Boolean

/** Тема по умолчанию при первом запуске: "System" на macOS, "Dark" на остальных платформах. */
expect fun defaultAppTheme(): String
