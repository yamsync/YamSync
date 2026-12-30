package io.github.audiz.update

import androidx.compose.runtime.Composable

@Composable
internal expect fun rememberInstallPermissionRequester(
    onResult: () -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit
