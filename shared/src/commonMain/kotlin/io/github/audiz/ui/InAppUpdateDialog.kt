@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.audiz.update.InAppUpdateState

@Composable
internal fun InAppUpdateDialog(
    state: InAppUpdateState,
    targetVersion: String?,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onInstallReady: () -> Unit,
    onRestartApp: () -> Unit,
    onRequestInstallPermission: () -> Unit,
    onOpenReleasePage: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (state is InAppUpdateState.Idle) return

    val versionSuffix = targetVersion?.takeIf { it.isNotBlank() }?.let { " до v$it" }.orEmpty()
    val isInProgress = state is InAppUpdateState.Checking ||
        state is InAppUpdateState.Downloading ||
        state is InAppUpdateState.Verifying ||
        state is InAppUpdateState.Installing

    AlertDialog(
        onDismissRequest = { if (!isInProgress) onDismiss() },
        icon = {
            val (icon, tint) = when (state) {
                is InAppUpdateState.Error -> Icons.Filled.ErrorOutline to MaterialTheme.colorScheme.error
                is InAppUpdateState.PermissionRequired -> Icons.Filled.Security to MaterialTheme.colorScheme.primary
                is InAppUpdateState.RestartRequired -> Icons.Filled.CheckCircleOutline to MaterialTheme.colorScheme.primary
                else -> Icons.Filled.SystemUpdateAlt to MaterialTheme.colorScheme.primary
            }
            Icon(imageVector = icon, contentDescription = null, tint = tint)
        },
        title = {
            val titleText = when (state) {
                is InAppUpdateState.ReadyToInstall -> "Обновление v${state.version} готово"
                is InAppUpdateState.RestartRequired -> "Обновление v${state.version} установлено"
                is InAppUpdateState.PermissionRequired -> "Разрешение на установку"
                is InAppUpdateState.Error -> "Не удалось обновить"
                else -> "Обновление$versionSuffix"
            }
            Text(
                text = titleText,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (state) {
                    is InAppUpdateState.Idle -> Unit
                    is InAppUpdateState.Checking -> {
                        Text(
                            text = "Проверка релиза…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    is InAppUpdateState.Downloading -> {
                        Text(
                            text = "Загрузка — ${state.percent}% (${formatMegabytes(state.bytesDownloaded)} / ${formatMegabytes(state.totalBytes)} МБ)",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        LinearProgressIndicator(
                            progress = { (state.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is InAppUpdateState.Verifying -> {
                        Text(
                            text = "Проверка файла…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    is InAppUpdateState.Installing -> {
                        Text(
                            text = state.message ?: "Установка обновления…",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    is InAppUpdateState.ReadyToInstall -> {
                        Text(
                            text = "Файл проверен. Нажмите «Установить», если окно установщика не открылось автоматически.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    is InAppUpdateState.RestartRequired -> {
                        Text(
                            text = "Перезапустите YamSync, чтобы начать использовать версию v${state.version}.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    is InAppUpdateState.PermissionRequired -> {
                        Text(
                            text = "Чтобы установить обновление внутри приложения, разрешите установку из неизвестных источников для YamSync в системных настройках.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    is InAppUpdateState.Error -> {
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        },
        confirmButton = {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (state) {
                    is InAppUpdateState.Idle -> Unit
                    is InAppUpdateState.Checking,
                    is InAppUpdateState.Downloading,
                    is InAppUpdateState.Verifying -> {
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Отмена", maxLines = 1, softWrap = false)
                        }
                    }
                    is InAppUpdateState.Installing -> {
                        if (state.cancellable) {
                            TextButton(
                                onClick = onCancel,
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Text("Отмена", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                    is InAppUpdateState.ReadyToInstall -> {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Закрыть", maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = onInstallReady,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Установить", maxLines = 1, softWrap = false)
                        }
                    }
                    is InAppUpdateState.RestartRequired -> {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Позже", maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = onRestartApp,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Перезапустить", maxLines = 1, softWrap = false)
                        }
                    }
                    is InAppUpdateState.PermissionRequired -> {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Отмена", maxLines = 1, softWrap = false)
                        }
                        OutlinedButton(
                            onClick = onOpenReleasePage,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Открыть на GitHub", maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = onRequestInstallPermission,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Открыть настройки", maxLines = 1, softWrap = false)
                        }
                    }
                    is InAppUpdateState.Error -> {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Закрыть", maxLines = 1, softWrap = false)
                        }
                        if (state.fallbackToBrowser) {
                            if (state.canRetry) {
                                OutlinedButton(
                                    onClick = onOpenReleasePage,
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                ) {
                                    Text("Открыть на GitHub", maxLines = 1, softWrap = false)
                                }
                            } else {
                                Button(
                                    onClick = onOpenReleasePage,
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                ) {
                                    Text("Открыть на GitHub", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                        if (state.canRetry) {
                            Button(
                                onClick = onRetry,
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Text("Повторить", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        },
    )
}

internal fun formatMegabytes(bytes: Long): String {
    val clamped = bytes.coerceAtLeast(0L)
    val tenths = (clamped * 10L + 524_288L) / 1_048_576L
    val whole = tenths / 10L
    val frac = tenths % 10L
    return "$whole,$frac"
}
