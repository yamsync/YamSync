package io.github.audiz.update

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberInstallPermissionRequester(
    onResult: () -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit = onUnavailable
