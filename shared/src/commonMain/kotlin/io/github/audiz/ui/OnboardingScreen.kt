@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.audiz.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.DispatcherIO
import io.github.audiz.YandexCookieService
import io.github.audiz.wave.remote.RemoteWaveConnectionUiState
import io.github.audiz.wave.remote.formatUnixDateDdMmYyyy
import kotlinx.coroutines.withContext

internal const val YAMSYNC_TELEGRAM_BOT_URL = "https://t.me/YamSync_bot"

internal data class OnboardingUiState(
    val hasYandexToken: Boolean = false,
    val authStatusMessage: String? = null,
    val remoteWaveState: RemoteWaveConnectionUiState = RemoteWaveConnectionUiState(),
    val artistCatalogRevision: Int = 0,
)

internal data class OnboardingActions(
    val onSaveYandexToken: (tokenOrUrl: String, onComplete: (Boolean) -> Unit) -> Unit,
    val onClearAuthStatus: () -> Unit,
    val onActivateRemoteWaveTicket: (String) -> Unit,
    val onDefaultStarterArtists: () -> List<String>,
    val onSearchArtists: suspend (String) -> List<String>,
    val onApplyStarterArtists: (List<String>) -> Unit,
    val onFinish: (startWave: Boolean) -> Unit,
)

private enum class OnboardingStep {
    CONNECT,
    TASTE_PICKER,
    READY,
}

@Composable
internal fun OnboardingOverlay(
    visible: Boolean,
    state: OnboardingUiState,
    actions: OnboardingActions,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var step by remember { mutableStateOf(OnboardingStep.CONNECT) }
    var selectedArtists by remember { mutableStateOf<List<String>>(emptyList()) }

    fun clearFocus() {
        focusManager.clearFocus()
        keyboardController?.hide()
    }

    fun goBack() {
        clearFocus()
        when (step) {
            OnboardingStep.CONNECT -> actions.onFinish(false)
            OnboardingStep.TASTE_PICKER -> step = OnboardingStep.CONNECT
            OnboardingStep.READY -> step = if (state.hasYandexToken) OnboardingStep.CONNECT else OnboardingStep.TASTE_PICKER
        }
    }

    LaunchedEffect(visible) {
        if (visible) {
            step = OnboardingStep.CONNECT
            selectedArtists = emptyList()
        }
    }

    BackHandler(enabled = visible, onBack = ::goBack)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.fillMaxSize(),
    ) {
        val scrollState = rememberScrollState()
        Surface(modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .appWallpaper()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                val horizontalPadding = if (maxWidth < 460.dp) 14.dp else 24.dp
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 620.dp)
                            .padding(horizontal = horizontalPadding, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (step != OnboardingStep.CONNECT) {
                                IconButton(
                                    onClick = ::goBack,
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                        contentDescription = "Назад",
                                    )
                                }
                            }
                            OnboardingStepIndicator(
                                currentStep = step,
                                skipTasteStep = state.hasYandexToken,
                            )
                        }
                        TextButton(
                            onClick = {
                                clearFocus()
                                actions.onFinish(false)
                            },
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                        ) {
                            Text("Пропустить", maxLines = 1, softWrap = false)
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(scrollState)
                            .padding(horizontal = horizontalPadding, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().widthIn(max = 560.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            when (step) {
                                OnboardingStep.CONNECT -> OnboardingConnectStep(
                                    state = state,
                                    actions = actions,
                                    onContinue = {
                                        clearFocus()
                                        step = if (state.hasYandexToken) {
                                            OnboardingStep.READY
                                        } else {
                                            OnboardingStep.TASTE_PICKER
                                        }
                                    },
                                    onLocalOnly = {
                                        clearFocus()
                                        actions.onFinish(false)
                                    },
                                )

                                OnboardingStep.TASTE_PICKER -> OnboardingTasteStep(
                                    catalogRevision = state.artistCatalogRevision,
                                    selectedArtists = selectedArtists,
                                    onToggleArtist = { artist ->
                                        selectedArtists = if (selectedArtists.any { it.equals(artist, ignoreCase = true) }) {
                                            selectedArtists.filterNot { it.equals(artist, ignoreCase = true) }
                                        } else if (selectedArtists.size < MAX_STARTER_ARTISTS) {
                                            selectedArtists + artist
                                        } else {
                                            selectedArtists
                                        }
                                    },
                                    onDefaultStarterArtists = actions.onDefaultStarterArtists,
                                    onSearchArtists = actions.onSearchArtists,
                                    onContinue = {
                                        clearFocus()
                                        if (selectedArtists.isNotEmpty()) {
                                            actions.onApplyStarterArtists(selectedArtists)
                                        }
                                        step = OnboardingStep.READY
                                    },
                                    onSkipTaste = {
                                        clearFocus()
                                        step = OnboardingStep.READY
                                    },
                                )

                                OnboardingStep.READY -> OnboardingReadyStep(
                                    state = state,
                                    selectedArtistsCount = selectedArtists.size,
                                    onStartWave = {
                                        clearFocus()
                                        actions.onFinish(true)
                                    },
                                    onOpenHome = {
                                        clearFocus()
                                        actions.onFinish(false)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnboardingStepIndicator(
    currentStep: OnboardingStep,
    skipTasteStep: Boolean,
) {
    val steps = if (skipTasteStep) {
        listOf(OnboardingStep.CONNECT, OnboardingStep.READY)
    } else {
        listOf(OnboardingStep.CONNECT, OnboardingStep.TASTE_PICKER, OnboardingStep.READY)
    }
    val activeIdx = steps.indexOf(currentStep).coerceAtLeast(0)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        steps.forEachIndexed { idx, _ ->
            val isActive = idx == activeIdx
            val isDone = idx < activeIdx
            Box(
                modifier = Modifier
                    .height(7.dp)
                    .width(if (isActive) 22.dp else 7.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            isActive -> MaterialTheme.colorScheme.primary
                            isDone -> MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            else -> MaterialTheme.colorScheme.outlineVariant
                        }
                    )
            )
        }
    }
}

@Composable
private fun OnboardingConnectStep(
    state: OnboardingUiState,
    actions: OnboardingActions,
    onContinue: () -> Unit,
    onLocalOnly: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme

    var showYandexManual by remember { mutableStateOf(false) }
    var yandexInput by remember { mutableStateOf("") }
    var showRawYandexToken by remember { mutableStateOf(false) }
    var yandexLocalError by remember { mutableStateOf<String?>(null) }

    var showCodeManual by remember { mutableStateOf(false) }
    var codeInput by remember { mutableStateOf("") }
    var codeLocalError by remember { mutableStateOf<String?>(null) }

    val remote = state.remoteWaveState
    val isRemoteConnected = remote.isConnected && !remote.authNeedsReconnect
    val isManualRemoteConnected = isRemoteConnected && !remote.isAutoProvisioned

    LaunchedEffect(isManualRemoteConnected) {
        if (isManualRemoteConnected) {
            codeInput = ""
            showCodeManual = false
            codeLocalError = null
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Добро пожаловать в YamSync",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Подключите музыкальный аккаунт или умную волну — всё можно изменить позже в настройках.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
        )
    }

    // 1. Primary card: Yandex Music
    OnboardingOptionCard(
        icon = Icons.Filled.MusicNote,
        title = "Яндекс Музыка",
        subtitle = "Ваши лайки, плейлисты, альбомы и сохранение треков на устройство.",
        connected = state.hasYandexToken,
    ) {
        if (state.hasYandexToken) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Яндекс Музыка подключена — лайки и плейлисты готовы",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = colors.primary,
                )
            }
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = { uriHandler.openUri(YandexCookieService.OAUTH_AUTH_URL) },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("1. Войти в браузере", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        yandexLocalError = null
                        actions.onClearAuthStatus()
                        val clip = clipboardManager.readTrimmedText()
                        if (clip.isEmpty()) {
                            yandexLocalError = "Буфер обмена пуст — сначала скопируйте ссылку после входа в браузере"
                        } else {
                            actions.onSaveYandexToken(clip) { ok ->
                                if (ok) {
                                    yandexInput = ""
                                    showYandexManual = false
                                }
                            }
                        }
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("2. Вставить токен", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = { showYandexManual = !showYandexManual },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (showYandexManual) "Скрыть ввод" else "Ввести вручную",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (showYandexManual) {
                OutlinedTextField(
                    value = yandexInput,
                    onValueChange = {
                        yandexInput = it
                        yandexLocalError = null
                        actions.onClearAuthStatus()
                    },
                    label = { Text("Ссылка из браузера или access_token", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    visualTransformation = if (showRawYandexToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = {
                                    val clip = clipboardManager.readTrimmedText()
                                    if (clip.isNotEmpty()) {
                                        yandexInput = clip
                                        yandexLocalError = null
                                    }
                                },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Icon(Icons.Filled.ContentPaste, contentDescription = "Вставить из буфера")
                            }
                            IconButton(
                                onClick = { showRawYandexToken = !showRawYandexToken },
                                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                            ) {
                                Icon(
                                    imageVector = if (showRawYandexToken) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (showRawYandexToken) "Скрыть" else "Показать",
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
                )
                FilledTonalButton(
                    onClick = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        yandexLocalError = null
                        actions.onSaveYandexToken(yandexInput.trim()) { ok ->
                            if (ok) {
                                yandexInput = ""
                                showYandexManual = false
                            }
                        }
                    },
                    enabled = yandexInput.trim().isNotEmpty(),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Сохранить токен", maxLines = 1, softWrap = false)
                }
            }

            val yandexStatus = yandexLocalError ?: state.authStatusMessage
            if (!yandexStatus.isNullOrBlank()) {
                Text(
                    text = yandexStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (yandexStatus.startsWith("✅")) colors.primary else colors.error,
                )
            }
        }
    }

    // 2. Smart Wave (ИИ+) & optional managed YouTube code via Telegram bot
    OnboardingOptionCard(
        icon = Icons.Filled.Waves,
        title = if (isRemoteConnected) "Умная волна «ИИ+»" else "Умная волна «ИИ+» (необязательно)",
        subtitle = if (isRemoteConnected && remote.isAutoProvisioned) {
            "Персональные рекомендации уже активны. Если у вас есть пригласительный код для YouTube — введите его ниже."
        } else {
            "Персональные рекомендации и тестовый доступ к YouTube. Подключается автоматически или через @YamSync_bot."
        },
        connected = isRemoteConnected,
    ) {
        if (isRemoteConnected) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = if (remote.isAutoProvisioned) {
                            "ИИ+ подключён автоматически"
                        } else {
                            "ИИ+ подключён · устройств: ${remote.devicesUsed}/${remote.devicesLimit}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = colors.primary,
                    )
                }
                if (remote.managedYouTubeActive) {
                    val exp = remote.managedYouTubeExpiresAtSec
                    val ytText = if (exp != null && exp > 0L) {
                        "YouTube Music включён автоматически до ${formatUnixDateDdMmYyyy(exp)}"
                    } else {
                        "YouTube Music включён автоматически"
                    }
                    Text(
                        text = ytText,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
        if (!isManualRemoteConnected) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = {
                        focusManager.clearFocus()
                        keyboardController?.hide()
                        val clip = clipboardManager.readTrimmedText()
                        if (clip.isEmpty()) {
                            showCodeManual = true
                            codeLocalError = "Буфер обмена пуст — скопируйте код в @YamSync_bot или вставьте его ниже"
                        } else {
                            codeLocalError = null
                            actions.onActivateRemoteWaveTicket(clip)
                        }
                    },
                    enabled = !remote.isActivating,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    if (remote.isActivating) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(17.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (remote.isActivating) "Подключение..." else "У меня есть код",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = { uriHandler.openUri(YAMSYNC_TELEGRAM_BOT_URL) },
                    enabled = !remote.isActivating,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Открыть @YamSync_bot", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                TextButton(
                    onClick = { showCodeManual = !showCodeManual },
                    enabled = !remote.isActivating,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (showCodeManual) "Скрыть поле" else "Ввести вручную",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (showCodeManual) {
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = {
                        codeInput = it
                        codeLocalError = null
                    },
                    label = { Text("Код активации из @YamSync_bot", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    singleLine = true,
                    enabled = !remote.isActivating,
                    trailingIcon = {
                        IconButton(
                            onClick = {
                                val clip = clipboardManager.readTrimmedText()
                                if (clip.isNotEmpty()) {
                                    codeInput = clip
                                    codeLocalError = null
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
                        codeLocalError = null
                        actions.onActivateRemoteWaveTicket(codeInput.trim())
                    },
                    enabled = !remote.isActivating && codeInput.trim().isNotEmpty(),
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text(
                        text = if (remote.isActivating) "Подключение..." else "Подключить",
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            val codeErr = codeLocalError ?: remote.errorMessage
            if (!codeErr.isNullOrBlank()) {
                Text(
                    text = codeErr,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                )
            }
        }
    }

    Spacer(Modifier.height(2.dp))

    val canContinue = state.hasYandexToken || isRemoteConnected
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = onContinue,
            enabled = canContinue,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Text("Далее", maxLines = 1, softWrap = false)
            Spacer(Modifier.width(6.dp))
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        TextButton(
            onClick = onLocalOnly,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Text(
                text = "Слушать только локальную музыку",
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun OnboardingTasteStep(
    catalogRevision: Int,
    selectedArtists: List<String>,
    onToggleArtist: (String) -> Unit,
    onDefaultStarterArtists: () -> List<String>,
    onSearchArtists: suspend (String) -> List<String>,
    onContinue: () -> Unit,
    onSkipTaste: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }

    LaunchedEffect(query, catalogRevision) {
        suggestions = withContext(DispatcherIO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                onDefaultStarterArtists()
            } else {
                onSearchArtists(trimmed)
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Выберите 3–5 любимых артистов",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Яндекс Музыка не подключена — эти артисты помогут Моей Волне с первого трека попасть в ваш вкус.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
        )
    }

    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text("Поиск артиста (например, Linkin Park или Кино)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(
                    onClick = { query = "" },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Icon(Icons.Filled.Close, contentDescription = "Очистить поиск")
                }
            }
        } else null,
        modifier = Modifier.fillMaxWidth().focusOnlyOnTap(),
    )

    if (selectedArtists.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "Выбрано: ${selectedArtists.size} (нажмите, чтобы убрать)",
                style = MaterialTheme.typography.labelMedium,
                color = colors.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                selectedArtists.forEach { artist ->
                    FilterChip(
                        selected = true,
                        onClick = { onToggleArtist(artist) },
                        leadingIcon = {
                            Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = {
                            Text(artist, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    )
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = if (query.isBlank()) "Популярные исполнители" else "Результаты поиска",
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (suggestions.isEmpty()) {
            Text(
                text = if (query.isBlank()) "Загрузка каталога артистов..." else "Никого не нашлось — попробуйте другое написание.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                suggestions.forEach { artist ->
                    val isSelected = selectedArtists.any { it.equals(artist, ignoreCase = true) }
                    FilterChip(
                        selected = isSelected,
                        onClick = { onToggleArtist(artist) },
                        leadingIcon = if (isSelected) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else null,
                        label = {
                            Text(artist, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    )
                }
            }
        }
    }

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = onContinue,
            enabled = selectedArtists.isNotEmpty(),
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Text("Далее", maxLines = 1, softWrap = false)
            Spacer(Modifier.width(6.dp))
            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        TextButton(
            onClick = onSkipTaste,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Text("Пропустить этот шаг", maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun OnboardingReadyStep(
    state: OnboardingUiState,
    selectedArtistsCount: Int,
    onStartWave: () -> Unit,
    onOpenHome: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val remote = state.remoteWaveState

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "Всё готово!",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "YamSync настроен и готов к прослушиванию.",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
        )
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Что активно",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (state.hasYandexToken) {
                OnboardingSummaryLine("Яндекс Музыка — лайки, плейлисты и треки")
            }
            if (remote.isConnected && !remote.authNeedsReconnect) {
                OnboardingSummaryLine("Умная волна «ИИ+» — персональные рекомендации")
            }
            if (remote.managedYouTubeActive) {
                val exp = remote.managedYouTubeExpiresAtSec
                val ytLabel = if (exp != null && exp > 0L) {
                    "YouTube Music — тестовый доступ до ${formatUnixDateDdMmYyyy(exp)}"
                } else {
                    "YouTube Music — доступ активен через аккаунт"
                }
                OnboardingSummaryLine(ytLabel)
            }
            if (selectedArtistsCount > 0) {
                OnboardingSummaryLine("Стартовые артисты для настройки вкуса: $selectedArtistsCount")
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OnboardingTipRow(
            icon = Icons.Filled.FavoriteBorder,
            text = "Лайкайте удачные треки — волна быстро подстраивается под вкус.",
        )
        OnboardingTipRow(
            icon = Icons.Filled.SkipNext,
            text = "Пропускайте лишнее — нелюбимые артисты и жанры уйдут из ленты.",
        )
        OnboardingTipRow(
            icon = Icons.Filled.Download,
            text = "Любые треки можно сохранить на устройство для прослушивания офлайн.",
        )
        Text(
            text = "Анонимная статистика подбора включена по умолчанию для улучшения рекомендаций (без названий треков, артистов и личных данных) — её можно отключить в «Настройки → Настройки волны».",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
    }

    Spacer(Modifier.height(4.dp))

    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Button(
            onClick = onStartWave,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
            Text("Запустить Мою Волну", maxLines = 1, softWrap = false)
        }
        OutlinedButton(
            onClick = onOpenHome,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Text("Открыть главную", maxLines = 1, softWrap = false)
        }
    }
}

@Composable
private fun OnboardingOptionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    connected: Boolean,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (connected) {
                colors.primaryContainer.copy(alpha = 0.28f)
            } else {
                colors.surfaceVariant.copy(alpha = 0.35f)
            }
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (connected) colors.primary.copy(alpha = 0.55f) else colors.outlineVariant.copy(alpha = 0.6f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (connected) colors.primary else colors.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            content()
        }
    }
}

@Composable
private fun OnboardingSummaryLine(text: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun OnboardingTipRow(
    icon: ImageVector,
    text: String,
) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 1.dp).size(18.dp),
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private const val MAX_STARTER_ARTISTS = 10
