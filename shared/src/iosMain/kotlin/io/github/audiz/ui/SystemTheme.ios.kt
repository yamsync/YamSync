package io.github.audiz.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable

@Composable
actual fun rememberSystemInDarkTheme(): Boolean = isSystemInDarkTheme()
