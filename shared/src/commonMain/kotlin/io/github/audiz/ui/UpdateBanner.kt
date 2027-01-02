package io.github.audiz.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.update.InAppUpdateState
import io.github.audiz.update.UpdateInfo

@Composable
fun UpdateBanner(
    update: UpdateInfo,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    canInstallInApp: Boolean = false,
    inAppUpdateState: InAppUpdateState = InAppUpdateState.Idle,
    onStartInAppUpdate: () -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current
    val actionLabel = if (canInstallInApp) {
        when (inAppUpdateState) {
            is InAppUpdateState.Checking,
            is InAppUpdateState.Downloading,
            is InAppUpdateState.Verifying -> "Загрузка…"
            is InAppUpdateState.Installing -> "Установка…"
            is InAppUpdateState.ReadyToInstall -> "Установить"
            is InAppUpdateState.RestartRequired -> "Перезапустить"
            else -> "Обновить"
        }
    } else {
        "Открыть"
    }

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f), RoundedCornerShape(12.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Filled.SystemUpdateAlt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Обновление",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                // Версия в капсуле никогда не обрезается: сжимается только заголовок
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 8.dp)
                ) {
                    Text(
                        text = update.version,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 1.dp)
                    )
                }
            }
            TextButton(
                onClick = {
                    if (canInstallInApp) {
                        onStartInAppUpdate()
                    } else {
                        runCatching { uriHandler.openUri(update.url) }
                    }
                },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Text(actionLabel, maxLines = 1, softWrap = false)
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(40.dp).pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "Скрыть",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        if (canInstallInApp && inAppUpdateState is InAppUpdateState.Downloading) {
            LinearProgressIndicator(
                progress = { (inAppUpdateState.percent / 100f).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp)
                    .height(3.dp),
            )
        } else if (canInstallInApp && inAppUpdateState is InAppUpdateState.Installing) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 8.dp)
                    .height(3.dp),
            )
        }
    }
}
