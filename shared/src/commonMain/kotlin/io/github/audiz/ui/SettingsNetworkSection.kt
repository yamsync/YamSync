@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.DispatcherIO
import io.github.audiz.external.youtube.PlatformYtDlpAudioSource
import io.github.audiz.network.ProxyScope
import io.github.audiz.network.ProxySettings
import io.github.audiz.network.ProxyTestResult
import io.github.audiz.network.ProxyType
import io.github.audiz.network.parseProxyInput
import io.github.audiz.wave.remote.formatUnixDateDdMmYyyy
import kotlinx.coroutines.withContext

@Composable
internal fun ProxyNetworkSettings(state: SettingsState, actions: SettingsActions) {
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val saved = state.proxySettings
    var enabled by remember(saved) { mutableStateOf(saved.enabled) }
    var type by remember(saved) { mutableStateOf(saved.type) }
    var scope by remember(saved) { mutableStateOf(saved.scope) }
    var host by remember(saved) { mutableStateOf(saved.host) }
    var portText by remember(saved) { mutableStateOf(saved.port.toString()) }
    var username by remember(saved) { mutableStateOf(saved.username) }
    var password by remember(saved) { mutableStateOf(saved.password) }
    var gatewayUrl by remember(saved) { mutableStateOf(saved.youtubeGatewayUrl) }
    var gatewayToken by remember(saved) { mutableStateOf(saved.youtubeGatewayToken) }
    var ytDlpEnabled by remember(saved) { mutableStateOf(saved.ytDlpEnabled) }
    var ytDlpPath by remember(saved) { mutableStateOf(saved.ytDlpPath) }
    var showPassword by remember { mutableStateOf(false) }
    var showGatewayToken by remember { mutableStateOf(false) }
    var detectedYtDlp by remember { mutableStateOf<String?>(null) }
    var proxyPasteError by remember { mutableStateOf<String?>(null) }

    val supportsYtDlp = PlatformYtDlpAudioSource.isSupportedOnPlatform
    LaunchedEffect(supportsYtDlp, ytDlpEnabled, ytDlpPath) {
        detectedYtDlp = if (supportsYtDlp && ytDlpEnabled) {
            withContext(DispatcherIO) { PlatformYtDlpAudioSource.detectBinaryPath(ytDlpPath) }
        } else {
            null
        }
    }

    val parsedPort = portText.trim().toIntOrNull()
    val isPortValid = parsedPort != null && parsedPort in 1..65535
    val isHostValid = !enabled || host.isNotBlank()

    fun buildDraft(): ProxySettings = ProxySettings(
        enabled = enabled,
        type = type,
        host = host.trim(),
        port = parsedPort?.coerceIn(1, 65535) ?: when (type) {
            ProxyType.HTTP -> ProxySettings.DEFAULT_HTTP_PORT
            ProxyType.SOCKS5 -> ProxySettings.DEFAULT_SOCKS_PORT
        },
        username = username.trim(),
        password = password,
        scope = scope,
        youtubeGatewayUrl = gatewayUrl,
        youtubeGatewayToken = gatewayToken,
        ytDlpEnabled = ytDlpEnabled,
        ytDlpPath = ytDlpPath,
    )

    val draft = buildDraft()
    val draftNorm = draft.normalized()
    val savedNorm = saved.normalized()
    val remote = state.remoteWaveState
    val isManagedGatewayActive = remote.managedYouTubeActive && !savedNorm.hasYouTubeGateway
    val isManagedGatewayExpired = remote.managedYouTubeExpired && !savedNorm.hasYouTubeGateway
    val isManagedGatewayRevoked = remote.managedYouTubeRevokedByAbuse && !savedNorm.hasYouTubeGateway
    var showManualGateway by remember(savedNorm.hasYouTubeGateway) { mutableStateOf(savedNorm.hasYouTubeGateway) }
    val hasYouTubeChanges = draftNorm.youtubeGatewayUrl != savedNorm.youtubeGatewayUrl ||
        draftNorm.youtubeGatewayToken != savedNorm.youtubeGatewayToken ||
        draftNorm.ytDlpEnabled != savedNorm.ytDlpEnabled ||
        draftNorm.ytDlpPath != savedNorm.ytDlpPath
    val hasChanges = draftNorm != savedNorm ||
        (enabled && !isPortValid)

    ExternalSourceToggleRow(
        title = "YouTube Music",
        subtitle = if (isManagedGatewayActive) {
            "Поиск, Наша Волна, новые релизы и свежие треки. Доступ к шлюзу активен через подключённый аккаунт."
        } else {
            "Поиск, Наша Волна, новые релизы и свежие треки. Воспроизведение работает через YouTube Gateway (proxy-pool)${if (supportsYtDlp) " или локальный yt-dlp." else "."}"
        },
        checked = state.isYouTubeEnabled,
        onCheckedChange = actions.onToggleYouTube,
    )

    if (state.isYouTubeEnabled) {
        if (isManagedGatewayActive) {
            Spacer(Modifier.height(8.dp))
            val expSec = remote.managedYouTubeExpiresAtSec
            val titleText = if (expSec != null && expSec > 0L) {
                "Тестовый доступ к YouTube до ${formatUnixDateDdMmYyyy(expSec)}"
            } else {
                "Доступ к YouTube активен через аккаунт"
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = titleText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "Подключение настроено автоматически. При желании ниже можно указать собственный шлюз.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = { showManualGateway = !showManualGateway },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    text = if (showManualGateway) "Скрыть ручную настройку шлюза" else "Настроить свой шлюз вручную",
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (isManagedGatewayExpired || isManagedGatewayRevoked) {
            Spacer(Modifier.height(8.dp))
            val noticeTitle = if (isManagedGatewayRevoked) {
                "Доступ к YouTube приостановлен"
            } else {
                "Тестовый доступ к YouTube истёк"
            }
            val noticeBody = if (isManagedGatewayRevoked) {
                "Сработала автоматическая защита шлюза. Рекомендации ИИ+ продолжают работать."
            } else {
                "Рекомендации ИИ+ продолжают работать. Для YouTube можно продлить доступ через бота или указать свой шлюз."
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = noticeTitle,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = noticeBody,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (!isManagedGatewayActive || showManualGateway || draft.hasYouTubeGateway) {
        Spacer(Modifier.height(10.dp))
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 400.dp
            val gatewayUrlTrailing: @Composable () -> Unit = {
                IconButton(
                    onClick = {
                        val clip = clipboardManager.readTrimmedText()
                        if (clip.isNotEmpty()) gatewayUrl = clip
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = "Вставить адрес шлюза")
                }
            }
            val tokenTrailing: @Composable () -> Unit = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            val clip = clipboardManager.readTrimmedText()
                            if (clip.isNotEmpty()) gatewayToken = clip
                        },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(Icons.Filled.ContentPaste, contentDescription = "Вставить токен")
                    }
                    IconButton(
                        onClick = { showGatewayToken = !showGatewayToken },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(
                            imageVector = if (showGatewayToken) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                            contentDescription = if (showGatewayToken) "Скрыть токен" else "Показать токен",
                        )
                    }
                }
            }
            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = gatewayUrl,
                        onValueChange = { gatewayUrl = it },
                        label = { Text("YouTube Gateway (proxy-pool)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text("http://127.0.0.1:20810", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        trailingIcon = gatewayUrlTrailing,
                        modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                    )
                    OutlinedTextField(
                        value = gatewayToken,
                        onValueChange = { gatewayToken = it },
                        label = { Text("Токен доступа (необязательно)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        visualTransformation = if (showGatewayToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = tokenTrailing,
                        modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = gatewayUrl,
                        onValueChange = { gatewayUrl = it },
                        label = { Text("YouTube Gateway (proxy-pool)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text("http://127.0.0.1:20810", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        trailingIcon = gatewayUrlTrailing,
                        modifier = Modifier.weight(0.58f).focusOnlyOnTap(),
                    )
                    OutlinedTextField(
                        value = gatewayToken,
                        onValueChange = { gatewayToken = it },
                        label = { Text("Токен (опц.)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        visualTransformation = if (showGatewayToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = tokenTrailing,
                        modifier = Modifier.weight(0.42f).focusOnlyOnTap(),
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Локальный proxy-pool (http://127.0.0.1:20810) или удалённый шлюз: все запросы, обложки и потоковое аудио с авто-переключением прокси идут через него.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (draft.hasYouTubeGateway || hasYouTubeChanges) {
            Spacer(Modifier.height(8.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (hasYouTubeChanges) {
                    Button(
                        onClick = { actions.onSaveProxySettings(draft) },
                        enabled = !enabled || (isHostValid && isPortValid),
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Сохранить", maxLines = 1, softWrap = false)
                    }
                }
                if (draft.hasYouTubeGateway) {
                    OutlinedButton(
                        onClick = { actions.onTestYouTubeGateway(draft) },
                        enabled = !state.isTestingGateway,
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        if (state.isTestingGateway) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (state.isTestingGateway) "Проверка..." else "Проверить шлюз",
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }

        state.gatewayTestResult?.let { result ->
            Spacer(Modifier.height(8.dp))
            ProxyTestStatusRow(
                result = result,
                serviceName = "YouTube Gateway",
            )
        }
        }

        if (supportsYtDlp) {
            Spacer(Modifier.height(10.dp))
            ExternalSourceToggleRow(
                title = "Локальный yt-dlp (резерв без шлюза)",
                subtitle = "Используется на ПК, только если URL шлюза пуст. Бинарник yt-dlp устанавливается отдельно.",
                checked = ytDlpEnabled,
                onCheckedChange = { ytDlpEnabled = it },
            )
            if (ytDlpEnabled) {
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = ytDlpPath,
                    onValueChange = { ytDlpPath = it },
                    label = { Text("Путь к yt-dlp (пусто = поиск в PATH)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    placeholder = { Text("yt-dlp", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = detectedYtDlp?.let { "Найден: $it" }
                        ?: "Бинарник yt-dlp не найден — установите его в PATH или укажите путь вручную.",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (detectedYtDlp != null) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    Spacer(Modifier.height(6.dp))
    ExternalSourceToggleRow(
        title = "SoundCloud",
        subtitle = "Поиск треков в SoundCloud",
        checked = state.isSoundCloudEnabled,
        onCheckedChange = actions.onToggleSoundCloud,
    )

    HorizontalDivider(
        modifier = Modifier.padding(vertical = 10.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
    )

    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = "Прокси для внешних источников",
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Если выключено, используется системная сеть и VPN устройства",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = { checked ->
                enabled = checked
                if (!checked) {
                    actions.onSaveProxySettings(buildDraft().copy(enabled = false))
                } else if (host.isNotBlank() && isPortValid) {
                    actions.onSaveProxySettings(buildDraft().copy(enabled = true))
                }
            },
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        )
    }

    if (enabled) {
        Spacer(Modifier.height(12.dp))

        Text("Область действия", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = scope == ProxyScope.EXTERNAL_ONLY,
                onClick = { scope = ProxyScope.EXTERNAL_ONLY },
                label = { Text("Только внешние источники", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            )
            FilterChip(
                selected = scope == ProxyScope.ALL,
                onClick = { scope = ProxyScope.ALL },
                label = { Text("Весь трафик", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (scope == ProxyScope.EXTERNAL_ONLY) {
                "Яндекс Музыка продолжает работать напрямую, через прокси идут только внешние источники."
            } else {
                "Через прокси пойдут и внешние источники, и запросы к Яндекс Музыке."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Spacer(Modifier.height(12.dp))
        Text("Протокол", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(
                selected = type == ProxyType.HTTP,
                onClick = {
                    val prevDefault = type == ProxyType.SOCKS5 && portText == ProxySettings.DEFAULT_SOCKS_PORT.toString()
                    type = ProxyType.HTTP
                    if (prevDefault) portText = ProxySettings.DEFAULT_HTTP_PORT.toString()
                },
                label = { Text("HTTP / HTTPS", maxLines = 1, softWrap = false) },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            )
            FilterChip(
                selected = type == ProxyType.SOCKS5,
                onClick = {
                    val prevDefault = type == ProxyType.HTTP && portText == ProxySettings.DEFAULT_HTTP_PORT.toString()
                    type = ProxyType.SOCKS5
                    if (prevDefault) portText = ProxySettings.DEFAULT_SOCKS_PORT.toString()
                },
                label = { Text("SOCKS5", maxLines = 1, softWrap = false) },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            )
        }

        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = {
                focusManager.clearFocus()
                keyboardController?.hide()
                val clip = clipboardManager.readTrimmedText()
                if (clip.isEmpty()) {
                    proxyPasteError = "Буфер обмена пуст"
                } else {
                    val parsed = parseProxyInput(clip)
                    if (parsed != null && parsed.host.isNotBlank()) {
                        parsed.type?.let { type = it }
                        host = parsed.host
                        parsed.port?.let { portText = it.toString() }
                        parsed.username?.let { username = it }
                        parsed.password?.let { password = it }
                        proxyPasteError = null
                    } else {
                        proxyPasteError = "Не удалось распознать адрес прокси (например socks5://host:1080)"
                    }
                }
            },
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Вставить прокси из буфера", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
        if (!proxyPasteError.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = proxyPasteError.orEmpty(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(Modifier.height(10.dp))
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 380.dp
            val onHostChange: (String) -> Unit = { input ->
                proxyPasteError = null
                val hasSchemeOrAtOrPort = input.contains("://") || input.contains('@') ||
                    (input.contains(':') && !input.startsWith('['))
                val parsed = if (hasSchemeOrAtOrPort) parseProxyInput(input) else null
                if (parsed != null && (parsed.type != null || parsed.port != null || parsed.username != null)) {
                    parsed.type?.let { type = it }
                    host = parsed.host
                    parsed.port?.let { portText = it.toString() }
                    parsed.username?.let { username = it }
                    parsed.password?.let { password = it }
                } else {
                    host = input
                }
            }

            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = onHostChange,
                        label = { Text("Хост (или URL прокси)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text("127.0.0.1 или socks5://host:1080", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        isError = !isHostValid,
                        modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { value -> portText = value.filter { it.isDigit() }.take(5) },
                        label = { Text("Порт", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        isError = !isPortValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = onHostChange,
                        label = { Text("Хост (или URL прокси)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        placeholder = { Text("127.0.0.1 или socks5://host:1080", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        isError = !isHostValid,
                        modifier = Modifier.weight(0.72f).focusOnlyOnTap(),
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { value -> portText = value.filter { it.isDigit() }.take(5) },
                        label = { Text("Порт", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        isError = !isPortValid,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.28f).focusOnlyOnTap(),
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 380.dp
            val passwordTrailing: @Composable () -> Unit = {
                IconButton(
                    onClick = { showPassword = !showPassword },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(
                        imageVector = if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (showPassword) "Скрыть пароль" else "Показать пароль",
                    )
                }
            }

            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Логин (необязательно)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Пароль (необязательно)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = passwordTrailing,
                        modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Логин (необязательно)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        modifier = Modifier.weight(1f).focusOnlyOnTap(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = { password = it },
                        label = { Text("Пароль (необязательно)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        singleLine = true,
                        visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = passwordTrailing,
                        modifier = Modifier.weight(1f).focusOnlyOnTap(),
                    )
                }
            }
        }
    }

    if (enabled || hasChanges || state.isSoundCloudEnabled) {
        Spacer(Modifier.height(12.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (enabled || hasChanges) {
                Button(
                    onClick = { actions.onSaveProxySettings(buildDraft()) },
                    enabled = hasChanges && isHostValid && (!enabled || isPortValid),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Сохранить", maxLines = 1, softWrap = false)
                }
            }
            if (state.isSoundCloudEnabled) {
                OutlinedButton(
                    onClick = { actions.onTestProxyConnection(buildDraft()) },
                    enabled = !state.isTestingProxy && (!enabled || (isHostValid && isPortValid)),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    if (state.isTestingProxy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(Icons.Filled.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (state.isTestingProxy) "Проверка..." else "Проверить SoundCloud",
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    state.proxyTestResult?.let { result ->
        Spacer(Modifier.height(10.dp))
        ProxyTestStatusRow(
            result = result,
            serviceName = "SoundCloud",
        )
    }
}

@Composable
private fun ProxyTestStatusRow(
    result: ProxyTestResult,
    serviceName: String,
) {
    val (isOk, text) = when (result) {
        is ProxyTestResult.Success -> {
            val route = if (result.viaProxy) "через прокси" else "напрямую"
            val suffix = result.detail?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            true to "$serviceName доступен $route · ${result.latencyMs} мс$suffix"
        }
        is ProxyTestResult.Failure -> false to result.message
    }
    val tint = if (isOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Icon(
            imageVector = if (isOk) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = tint,
        )
    }
}

@Composable
private fun ExternalSourceToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        )
    }
}
