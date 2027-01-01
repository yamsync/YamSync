@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import io.github.audiz.isPlatformPickerSupported
import io.github.audiz.launchDirectoryPicker
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.audiz.YandexCookieService
import io.github.audiz.api.PlusStatus
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.wave.telemetry.WaveTelemetryPreview
import kotlin.math.roundToInt


@Composable
internal fun DownloadFolderSettings(state: SettingsState, actions: SettingsActions) {
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    Text(
        text = "Папка загрузки",
        style = MaterialTheme.typography.labelLarge
    )
    Spacer(modifier = Modifier.height(6.dp))

    var pathInput by remember(state.musicStoragePath) {
        mutableStateOf(state.musicStoragePath)
    }
    var showManualInput by remember { mutableStateOf(!isPlatformPickerSupported) }
    var pathSaved by remember { mutableStateOf(false) }

    if (isPlatformPickerSupported) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.FolderOpen,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = state.musicStoragePath.ifBlank { "Папка не выбрана" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
    }

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (isPlatformPickerSupported) {
            FilledTonalButton(
                onClick = {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                    launchDirectoryPicker { picked ->
                        if (!picked.isNullOrBlank()) {
                            pathInput = picked
                            actions.onSaveMusicPath(picked)
                            pathSaved = true
                            showManualInput = false
                        }
                    }
                },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Выбрать папку", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            TextButton(
                onClick = { showManualInput = !showManualInput },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (showManualInput) "Скрыть ввод" else "Ввести путь вручную",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (pathSaved) {
            Text(
                text = "✅ Сохранено!",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.align(Alignment.CenterVertically)
            )
        }
    }

    if (showManualInput) {
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = pathInput,
            onValueChange = { pathInput = it; pathSaved = false },
            label = { Text("Путь", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            singleLine = true,
            trailingIcon = {
                IconButton(
                    onClick = {
                        val clip = clipboardManager.readTrimmedText()
                        if (clip.isNotEmpty()) {
                            pathInput = clip
                            pathSaved = false
                        }
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                ) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = "Вставить из буфера")
                }
            },
            modifier = Modifier.fillMaxWidth().focusOnlyOnTap()
        )
        Spacer(modifier = Modifier.height(6.dp))
        Button(
            onClick = {
                focusManager.clearFocus()
                keyboardController?.hide()
                actions.onSaveMusicPath(pathInput.trim())
                pathSaved = true
                if (isPlatformPickerSupported) showManualInput = false
            },
            enabled = pathInput.isNotBlank() && pathInput.trim() != state.musicStoragePath,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
        ) {
            Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Сохранить путь", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun YandexAccountSettings(state: SettingsState, actions: SettingsActions) {
    val uriHandler = LocalUriHandler.current
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val hasToken = state.currentAccessToken.isNotBlank()
    val maskedToken = remember(state.currentAccessToken) {
        YandexCookieService.maskAccessToken(state.currentAccessToken)
    }

    var showManualInput by remember { mutableStateOf(false) }
    var tokenInput by remember { mutableStateOf("") }
    var showRawToken by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }

    Text(
        text = "Авторизация в Яндекс Музыке (OAuth)",
        style = MaterialTheme.typography.labelLarge
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = if (hasToken) {
            "Для обновления токена откройте авторизацию в браузере, скопируйте ссылку из адресной строки и нажмите «Вставить новый токен»."
        } else {
            "1. Откройте страницу авторизации Яндекса в браузере и подтвердите доступ.\n2. Скопируйте ссылку из адресной строки (или access_token) и нажмите «Вставить из буфера»."
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    if (hasToken) {
        Spacer(modifier = Modifier.height(8.dp))
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = "Токен сохранён",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = maskedToken,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }

    Spacer(modifier = Modifier.height(10.dp))

    val pasteAndSaveToken: () -> Unit = {
        focusManager.clearFocus()
        keyboardController?.hide()
        localError = null
        actions.onClearAuthStatus()
        val clip = clipboardManager.readTrimmedText()
        if (clip.isEmpty()) {
            localError = "Буфер обмена пуст — сначала скопируйте ссылку или токен"
        } else {
            actions.onSaveToken(clip) { success ->
                if (success) {
                    tokenInput = ""
                    showManualInput = false
                }
            }
        }
    }

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (!hasToken) {
            FilledTonalButton(
                onClick = { uriHandler.openUri(YandexCookieService.OAUTH_AUTH_URL) },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("1. Получить в браузере", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            Button(
                onClick = pasteAndSaveToken,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("2. Вставить из буфера", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        } else {
            Button(
                onClick = pasteAndSaveToken,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Вставить новый токен", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            OutlinedButton(
                onClick = { uriHandler.openUri(YandexCookieService.OAUTH_AUTH_URL) },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
            ) {
                Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Получить в браузере", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }

        TextButton(
            onClick = {
                showManualInput = !showManualInput
                if (!showManualInput) {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                }
            },
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
        ) {
            Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (showManualInput) "Скрыть ввод" else "Ввести вручную",
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    val statusText = localError ?: state.authStatusMessage
    if (!statusText.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = statusText,
            color = if (statusText.startsWith("✅")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall
        )
    }

    if (showManualInput) {
        Spacer(modifier = Modifier.height(8.dp))
        OutlinedTextField(
            value = tokenInput,
            onValueChange = {
                tokenInput = it
                localError = null
                actions.onClearAuthStatus()
            },
            label = { Text("Токен или ссылка из браузера", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            placeholder = {
                Text(
                    "https://music.yandex.ru/#access_token=... или y0_...",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            singleLine = true,
            visualTransformation = if (showRawToken) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            val clip = clipboardManager.readTrimmedText()
                            if (clip.isEmpty()) {
                                localError = "Буфер обмена пуст"
                            } else {
                                tokenInput = clip
                                localError = null
                                actions.onClearAuthStatus()
                            }
                        },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Icon(Icons.Filled.ContentPaste, contentDescription = "Вставить из буфера")
                    }
                    IconButton(
                        onClick = { showRawToken = !showRawToken },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                    ) {
                        Icon(
                            imageVector = if (showRawToken) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (showRawToken) "Скрыть токен" else "Показать токен"
                        )
                    }
                }
            },
            modifier = Modifier.fillMaxWidth().focusOnlyOnTap()
        )
        Spacer(modifier = Modifier.height(6.dp))
        FilledTonalButton(
            onClick = {
                focusManager.clearFocus()
                keyboardController?.hide()
                localError = null
                actions.onSaveToken(tokenInput) { success ->
                    if (success) {
                        tokenInput = ""
                        showManualInput = false
                    }
                }
            },
            enabled = tokenInput.isNotBlank(),
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
        ) {
            Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text("Сохранить токен", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }

    if (state.currentAccessToken.isNotBlank()) {
        Spacer(modifier = Modifier.height(8.dp))
        val badgeColor = when (state.plusStatus) {
            PlusStatus.ACTIVE -> Color(0xFF4CAF50)
            PlusStatus.INACTIVE -> Color(0xFFFFA000)
            PlusStatus.FULL_TRACKS -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        val badgeIcon = when (state.plusStatus) {
            PlusStatus.ACTIVE -> "👑"
            PlusStatus.INACTIVE -> "⚠️"
            PlusStatus.FULL_TRACKS -> "✓"
            null -> "⏳"
            else -> "ℹ️"
        }
        val badgeTitle = when (state.plusStatus) {
            PlusStatus.ACTIVE -> "Подписка Яндекс Плюс активна"
            PlusStatus.INACTIVE -> "Подписка Яндекс Плюс не активна"
            PlusStatus.FULL_TRACKS -> "Доступны полные треки"
            PlusStatus.UNKNOWN -> "Статус Плюса неизвестен"
            PlusStatus.SIGN_IN_REQUIRED -> "Нужен повторный вход"
            PlusStatus.UNAVAILABLE -> "Не удалось проверить Плюс"
            null -> "Проверка подписки Яндекс Плюс..."
        }
        val badgeSubtitle = when (state.plusStatus) {
            PlusStatus.ACTIVE -> "Доступны персональные рекомендации и все стили Волны"
            PlusStatus.INACTIVE -> "Базовый режим: доступны чарты и стандартная Моя Волна"
            PlusStatus.FULL_TRACKS -> "Яндекс не подтвердил статус Плюса."
            PlusStatus.UNKNOWN -> "Яндекс не вернул данные о подписке."
            PlusStatus.SIGN_IN_REQUIRED -> "Войдите в Яндекс Музыку ещё раз."
            PlusStatus.UNAVAILABLE -> "Повторите проверку позже."
            null -> "Запрашиваем статус аккаунта в Яндекс Музыке..."
        }

        Card(
            shape = RoundedCornerShape(8.dp),
            colors = CardDefaults.cardColors(
                containerColor = badgeColor.copy(alpha = 0.12f)
            ),
            border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth().wrapContentHeight()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = badgeIcon,
                    style = MaterialTheme.typography.titleMedium
                )
                Column(
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = badgeTitle,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = badgeColor
                    )
                    Text(
                        text = badgeSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = { actions.onRefreshPlusSubscription() },
                    enabled = state.plusStatus != null,
                    modifier = Modifier
                        .size(32.dp)
                        .pointerHoverIcon(PointerIcon.Hand)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Обновить статус подписки",
                        tint = badgeColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
internal fun WaveConnectionSettings(state: SettingsState, actions: SettingsActions) {
    RemoteWaveServerSettingsCard(
        remote = state.remoteWaveState,
        onActivate = actions.onActivateRemoteWaveTicket,
        onAutoConnect = actions.onAutoConnectRemoteWave,
        onToggleEnabled = actions.onToggleRemoteWaveEnabled,
        onToggleAbTestEnabled = actions.onToggleRemoteWaveAbTestEnabled,
        onRefreshPack = actions.onRefreshRemoteWavePack,
        onDisconnect = actions.onDisconnectRemoteWave,
        onStartMyWave = actions.onStartWaveFromSettings,
    )

    Spacer(modifier = Modifier.height(14.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
    Spacer(modifier = Modifier.height(14.dp))

    WaveTelemetryOptInCard(
        optInEnabled = state.waveTelemetryOptIn,
        queuedEventsCount = state.waveTelemetryQueuedCount,
        onToggleOptIn = actions.onToggleWaveTelemetryOptIn,
        onLoadPreview = actions.onLoadWaveTelemetryPreview,
    )

    Spacer(modifier = Modifier.height(14.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
    Spacer(modifier = Modifier.height(14.dp))

    Text(
        text = "🌊 Ynison WebSocket (Моя Волна)",
        style = MaterialTheme.typography.labelLarge
    )
    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = "Служба реального времени для синхронизации очереди и управления устройствами.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(8.dp))

    FlowRow(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        FilledTonalButton(
            onClick = { actions.onFetchYnisonSession() },
            enabled = !state.isFetchingYnison && state.currentAccessToken.isNotBlank(),
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
        ) {
            Text(if (state.isFetchingYnison) "⏳ Подключение..." else "🔄 Запросить Ynison Session")
        }

        if (state.ynisonWaveSessionId != null) {
            SelectionContainer(modifier = Modifier.align(Alignment.CenterVertically)) {
                Text(
                    text = "ID: ${state.ynisonWaveSessionId}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }

    if (!state.ynisonError.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(8.dp))
        Card(
            shape = RoundedCornerShape(8.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth().wrapContentHeight()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("⚠️", style = MaterialTheme.typography.labelMedium)
                    Text(
                        text = "Сбой соединения с сервером Ynison",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                SelectionContainer {
                    Text(
                        text = state.ynisonError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "🛡️ Активирован резервный режим Rotor (Моя Волна продолжает играть без сбоев)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    } else if (state.ynisonWaveSessionId != null && !state.ynisonHost.isNullOrBlank()) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Подключено к хосту: ${state.ynisonHost}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun RemoteWaveServerSettingsCard(
    remote: io.github.audiz.wave.remote.RemoteWaveConnectionUiState,
    onActivate: (String) -> Unit,
    onAutoConnect: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleAbTestEnabled: (Boolean) -> Unit,
    onRefreshPack: () -> Unit,
    onDisconnect: () -> Unit,
    onStartMyWave: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var ticketInput by remember { mutableStateOf("") }
    var showManualInput by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(remote.isConnected, remote.isAutoProvisioned, remote.statusMessage, remote.errorMessage) {
        if (remote.isConnected && !remote.isAutoProvisioned && !remote.isActivating) {
            ticketInput = ""
            showManualInput = false
            localError = null
        } else if (!remote.errorMessage.isNullOrBlank()) {
            localError = null
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "Сервер рекомендаций (Наша Волна)",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val subtitle = when {
                    remote.authNeedsReconnect ->
                        "Сессия истекла или устройство отвязано — вставьте новый одноразовый код из Telegram-бота."
                    remote.isConnected && remote.isAutoProvisioned -> buildString {
                        append("Подключено автоматически · ИИ+ активен")
                        if (remote.personalPackTracks > 0) append(" · кэш: ${remote.personalPackTracks} тр.")
                    }
                    remote.isConnected -> buildString {
                        append("Подключено · устройств: ${remote.devicesUsed}/${remote.devicesLimit}")
                        if (remote.personalPackTracks > 0) append(" · кэш: ${remote.personalPackTracks} тр.")
                        val ytExp = remote.managedYouTubeExpiresAtSec
                        when {
                            remote.managedYouTubeActive && ytExp != null && ytExp > 0L ->
                                append(" · YouTube до ${io.github.audiz.wave.remote.formatUnixDateDdMmYyyy(ytExp)}")
                            remote.managedYouTubeActive ->
                                append(" · YouTube активен")
                            remote.managedYouTubeExpired ->
                                append(" · YouTube истёк")
                        }
                    }
                    else ->
                        "Подключается автоматически или по коду из Telegram-бота. При недоступности работает локальный подбор."
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (remote.authNeedsReconnect) colors.error else colors.onSurfaceVariant,
                )
            }
            if (remote.isConnected && !remote.authNeedsReconnect) {
                Switch(
                    checked = remote.isEnabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                )
            }
        }

        val showCodeControls = !remote.isConnected || remote.authNeedsReconnect || remote.isAutoProvisioned
        if (remote.isConnected && !remote.authNeedsReconnect) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (remote.statusMessage?.startsWith("Подключено") == true) {
                    Button(
                        onClick = onStartMyWave,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Запустить Мою Волну", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
                FilledTonalButton(
                    onClick = onRefreshPack,
                    enabled = !remote.isSyncingPack,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text(
                        text = if (remote.isSyncingPack) "Обновление кэша..." else "Обновить персональный кэш",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = onDisconnect,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Отключить", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "A/B-тест волны (опционально)",
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (remote.abTestEnabled) {
                            "Включён: волна чередует серверную (ИИ+) и локальную (ИИ) модели для сравнения."
                        } else {
                            "Выключен по умолчанию: всегда играет ИИ+ (локальная модель включается лишь при сбое связи)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = remote.abTestEnabled,
                    onCheckedChange = onToggleAbTestEnabled,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                )
            }
        }

        if (showCodeControls) {
            if (remote.isConnected && !remote.authNeedsReconnect && remote.isAutoProvisioned) {
                Text(
                    text = "Есть код из @YamSync_bot (для доступа к YouTube и привязки устройств)?",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!remote.isConnected && remote.canAutoConnect) {
                    Button(
                        onClick = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            localError = null
                            onAutoConnect()
                        },
                        enabled = !remote.isActivating,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text(
                            text = if (remote.isActivating) "Подключение..." else "Подключить автоматически",
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                val pasteButtonContent: @Composable RowScope.() -> Unit = {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (remote.isActivating) "Подключение..." else "Вставить код из буфера",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val onPasteCode: () -> Unit = {
                    focusManager.clearFocus()
                    keyboardController?.hide()
                    val clip = clipboardManager.readTrimmedText()
                    if (clip.isEmpty()) {
                        localError = "Буфер обмена пуст — сначала скопируйте ссылку или код из Telegram-бота"
                    } else {
                        localError = null
                        onActivate(clip)
                    }
                }
                if (remote.isConnected || remote.canAutoConnect) {
                    FilledTonalButton(
                        onClick = onPasteCode,
                        enabled = !remote.isActivating,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        content = pasteButtonContent,
                    )
                } else {
                    Button(
                        onClick = onPasteCode,
                        enabled = !remote.isActivating,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        content = pasteButtonContent,
                    )
                }
                OutlinedButton(
                    onClick = { uriHandler.openUri(YAMSYNC_TELEGRAM_BOT_URL) },
                    enabled = !remote.isActivating,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Открыть @YamSync_bot", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = {
                        showManualInput = !showManualInput
                        if (!showManualInput) {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                        }
                    },
                    enabled = !remote.isActivating,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (showManualInput) "Скрыть ввод" else "Ввести вручную",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (remote.authNeedsReconnect) {
                    OutlinedButton(
                        onClick = onDisconnect,
                        enabled = !remote.isActivating,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text("Отключить", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            if (showManualInput) {
                OutlinedTextField(
                    value = ticketInput,
                    onValueChange = {
                        ticketInput = it
                        localError = null
                    },
                    label = { Text("Ссылка yamsync://recsys?t=... или код активации", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    enabled = !remote.isActivating,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                val clip = clipboardManager.readTrimmedText()
                                if (clip.isEmpty()) {
                                    localError = "Буфер обмена пуст"
                                } else {
                                    ticketInput = clip
                                    localError = null
                                }
                            },
                            enabled = !remote.isActivating,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Icon(Icons.Filled.ContentPaste, contentDescription = "Вставить из буфера")
                        }
                    },
                    modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                )
                FilledTonalButton(
                    onClick = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        localError = null
                        onActivate(ticketInput.trim())
                    },
                    enabled = !remote.isActivating && ticketInput.trim().isNotEmpty(),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text(
                        text = if (remote.isActivating) "Подключение..." else "Подключить",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        (localError ?: remote.errorMessage)?.takeIf { it.isNotBlank() }?.let { err ->
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
            )
        }
        remote.statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = colors.primary,
            )
        }
    }
}

@Composable
private fun WaveTelemetryOptInCard(
    optInEnabled: Boolean,
    queuedEventsCount: Int,
    onToggleOptIn: (Boolean) -> Unit,
    onLoadPreview: (suspend () -> WaveTelemetryPreview)?,
) {
    val colors = MaterialTheme.colorScheme
    var showPreviewDialog by remember { mutableStateOf(false) }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val isCompact = maxWidth < 400.dp
        val cardPadding = if (isCompact) 10.dp else 12.dp

        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(
                containerColor = colors.surfaceVariant.copy(alpha = 0.25f),
            ),
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.4f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(cardPadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(
                            text = "Анонимная статистика подбора",
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Помогает улучшать качество «Нашей Волны». Передаются только числовые оценки, длительность прослушивания и каталожные хеши — без названий треков, артистов, аккаунта и ID устройства.",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = optInEnabled,
                        onCheckedChange = onToggleOptIn,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = { showPreviewDialog = true },
                        enabled = onLoadPreview != null,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Description,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Посмотреть пример данных",
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    if (optInEnabled && queuedEventsCount > 0) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.primary.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.3f)),
                            modifier = Modifier.align(Alignment.CenterVertically),
                        ) {
                            Text(
                                text = "В очереди: $queuedEventsCount",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }

                Text(
                    text = if (optInEnabled) {
                        "Включено по умолчанию (можно отключить в любой момент). Локальная очередь хранится ограниченно на устройстве и немедленно удаляется при выключении переключателя."
                    } else {
                        "Отключено: данные не собираются и не отправляются."
                    },
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }

    if (showPreviewDialog && onLoadPreview != null) {
        WaveTelemetryPreviewDialog(
            onLoadPreview = onLoadPreview,
            onDismiss = { showPreviewDialog = false },
        )
    }
}

@Composable
private fun WaveTelemetryPreviewDialog(
    onLoadPreview: suspend () -> WaveTelemetryPreview,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val clipboardManager = LocalClipboardManager.current
    var preview by remember { mutableStateOf<WaveTelemetryPreview?>(null) }
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        preview = onLoadPreview()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Пример отправляемых данных",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            val current = preview
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = when {
                        current == null -> "Подготовка предпросмотра..."
                        current.isLiveQueueData ->
                            "Реальный следующий пакет из локальной очереди (всего событий в очереди: ${current.queuedEventsCount})."
                        else ->
                            "Локальная очередь пуста — показан пример структуры пакета. Названия треков, артисты и личные идентификаторы никогда не передаются."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 320.dp),
                ) {
                    val vScroll = rememberScrollState()
                    val hScroll = rememberScrollState()
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(vScroll)
                            .horizontalScroll(hScroll)
                            .padding(10.dp),
                    ) {
                        SelectionContainer {
                            Text(
                                text = current?.json ?: "{}",
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                ),
                                color = colors.onSurface,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text("Закрыть", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = {
                    val jsonText = preview?.json ?: return@OutlinedButton
                    clipboardManager.setText(AnnotatedString(jsonText))
                    copied = true
                },
                enabled = preview != null,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(
                    imageVector = if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (copied) "Скопировано" else "Копировать JSON",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
    )
}

@Composable
internal fun StorageSettings(state: SettingsState, actions: SettingsActions) {
    Text(
        text = "Управление хранилищем и кешем",
        style = MaterialTheme.typography.labelLarge
    )
    Spacer(modifier = Modifier.height(6.dp))

    var showDeleteAllConfirmation by remember { mutableStateOf(false) }

    FlowRow(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedButton(
            onClick = { actions.onClearPlaylistsCache() },
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
        ) {
            Icon(
                imageVector = Icons.Filled.DeleteSweep,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("Очистить кеш плейлистов")
        }

        OutlinedButton(
            onClick = { showDeleteAllConfirmation = true },
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
        ) {
            Icon(
                imageVector = Icons.Filled.DeleteForever,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("Удалить все скачанные треки")
        }
    }

    if (state.storageStatusMessage != null) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = state.storageStatusMessage,
            color = if (state.storageStatusMessage.startsWith("✅")) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.error
            },
            style = MaterialTheme.typography.bodySmall
        )
    }

    if (showDeleteAllConfirmation) {
        AlertDialog(
            onDismissRequest = { showDeleteAllConfirmation = false },
            title = { Text("Удаление всей музыки") },
            text = {
                Text("Вы действительно хотите удалить все скачанные аудиофайлы из папки хранения музыки? Это действие нельзя отменить.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteAllConfirmation = false
                        actions.onClearAllDownloadedMusic()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("Удалить всё")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showDeleteAllConfirmation = false }) {
                    Text("Отмена")
                }
            }
        )
    }
}

@Composable
internal fun SupportSettings(actions: SettingsActions) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Поддержать проект",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Звезда на GitHub помогает развитию YamSync",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            SupportLinkRow(
                label = "Поставить звезду",
                url = io.github.audiz.support.PROJECT_GITHUB_URL,
                icon = Icons.Filled.StarBorder,
                iconTint = Color(0xFFFF922B),
                onOpened = actions.onProjectOpened,
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = "Донаты",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Для тех, кто хочет поддержать проект. При переходе по ссылке откроется страница оплаты (pay.cloudtips.ru).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            SupportLinkRow(
                label = "Поддержать донатом",
                url = io.github.audiz.support.PROJECT_DONATE_URL,
                icon = Icons.Filled.Favorite,
                iconTint = Color(0xFFE64980),
            )
        }
    }
}

@Composable
private fun SupportLinkRow(
    label: String,
    url: String,
    icon: ImageVector,
    iconTint: Color,
    onOpened: () -> Unit = {},
) {
    val uriHandler = LocalUriHandler.current
    val clipboardManager = LocalClipboardManager.current
    var copiedLink by remember(url) { mutableStateOf(false) }
    var openFailed by remember(url) { mutableStateOf(false) }

    if (openFailed) {
        Text(
            text = "Не удалось открыть браузер. Попробуйте ещё раз.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        Spacer(modifier = Modifier.height(4.dp))
    }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    try {
                        uriHandler.openUri(url)
                        openFailed = false
                        onOpened()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        openFailed = true
                    }
                },
                modifier = Modifier.weight(1f).height(40.dp).pointerHoverIcon(PointerIcon.Hand),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 9.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = label,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
            }

            OutlinedIconButton(
                onClick = {
                    clipboardManager.setText(AnnotatedString(url))
                    copiedLink = true
                },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.size(40.dp).pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(
                    imageVector = if (copiedLink) Icons.Filled.Check else Icons.Filled.ContentCopy,
                    contentDescription = "Скопировать ссылку",
                    tint = if (copiedLink) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun LogsSettings(state: SettingsState, actions: SettingsActions) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Отладка и логи",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "Просмотр и копирование журнала работы приложения",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        FilledTonalButton(
            onClick = { actions.onOpenLogs?.invoke() },
            modifier = Modifier.fillMaxWidth().pointerHoverIcon(PointerIcon.Hand),
            shape = RoundedCornerShape(8.dp),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Description,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text("Открыть журнал логов", maxLines = 1)
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "Детектор лагов UI (Watchdog)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Записывать в лог стек вызовов потоков при зависаниях интерфейса (>100мс)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = state.isUiWatchdogActive,
                onCheckedChange = actions.onToggleUiWatchdog,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.primary,
                    checkedTrackColor = MaterialTheme.colorScheme.primaryContainer,
                    uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant
                )
            )
        }
    }
}

@Composable
internal fun AppAboutSettings(state: SettingsState, actions: SettingsActions) {
    val uriHandler = LocalUriHandler.current
    val latest = state.latestUpdate

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "YamSync",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Текущая версия: v${state.appVersion}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (latest != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.SystemUpdateAlt,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Доступно обновление v${latest.version}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (state.canInstallInAppUpdate) {
                                "Можно загрузить и установить прямо из приложения"
                            } else {
                                "Релиз доступен на странице GitHub"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        } else if (!state.updateCheckMessage.isNullOrBlank()) {
            Text(
                text = state.updateCheckMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (latest != null) {
                Button(
                    onClick = {
                        if (state.canInstallInAppUpdate) {
                            actions.onStartInAppUpdate()
                        } else {
                            runCatching { uriHandler.openUri(latest.url) }
                        }
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(
                        imageVector = if (state.canInstallInAppUpdate) Icons.Filled.SystemUpdateAlt else Icons.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (state.canInstallInAppUpdate) {
                            "Обновить до v${latest.version}"
                        } else {
                            "Открыть v${latest.version}"
                        },
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            OutlinedButton(
                onClick = actions.onCheckForUpdates,
                enabled = !state.isCheckingUpdate,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                if (state.isCheckingUpdate) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (state.isCheckingUpdate) "Проверка…" else "Проверить обновления",
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
