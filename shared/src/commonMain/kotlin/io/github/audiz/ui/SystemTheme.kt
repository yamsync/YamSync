package io.github.audiz.ui

import androidx.compose.runtime.Composable

/** Возвращает true, если в системе сейчас активна тёмная тема, и реагирует на её смену. */
@Composable
expect fun rememberSystemInDarkTheme(): Boolean
