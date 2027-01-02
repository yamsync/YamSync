package io.github.audiz.ui

import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.MonitorHeart
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PersonOutline
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import io.github.audiz.addons.AiFilterMode
import io.github.audiz.addons.TrackOverrideUiState
import io.github.audiz.api.PlusStatus
import io.github.audiz.download.AutoSaveToDiskMode
import io.github.audiz.network.ProxyScope
import io.github.audiz.network.ProxySettings
import io.github.audiz.network.ProxyTestResult
import io.github.audiz.network.ProxyType
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.player.VolumeNormalization
import androidx.compose.ui.unit.dp

data class SettingsState(
    val autoSaveToDiskMode: AutoSaveToDiskMode = AutoSaveToDiskMode.OFF,
    val isRecordToDiskActive: Boolean = false,
    val isRecordOnlyListenedActive: Boolean = false,
    val selectedQuality: String = "1",
    val appTheme: String = defaultAppTheme(),
    val accentColor: String = "purple",
    val accentShade: Float = 0f,
    val accentTone: Float = 0f,
    val musicStoragePath: String = "",
    val currentAccessToken: String = "",
    val authStatusMessage: String? = null,
    val isFetchingYnison: Boolean = false,
    val ynisonWaveSessionId: String? = null,
    val ynisonHost: String? = null,
    val ynisonError: String? = null,
    val storageStatusMessage: String? = null,
    val uiMode: String = "mobile",
    val crossfadeSeconds: Int = 3,
    val isYouTubeVolumeNormalizationEnabled: Boolean = true,
    val isYandexVolumeNormalizationEnabled: Boolean = false,
    val youtubeLoudnessOffsetDb: Float = VolumeNormalization.DEFAULT_YOUTUBE_OFFSET_DB.toFloat(),
    val yandexLoudnessOffsetDb: Float = VolumeNormalization.DEFAULT_YANDEX_OFFSET_DB.toFloat(),
    val isUiWatchdogActive: Boolean = false,
    val plusStatus: PlusStatus? = null,
    val aiFilterMode: AiFilterMode = AiFilterMode.LABELS,
    val aiBlacklistVersion: Int? = null,
    val trackOverrideState: TrackOverrideUiState = TrackOverrideUiState(),
    val waveLoopProtectionEnabled: Boolean = false,
    val waveLoopHistoryLimit: Int = RecentPlaybackHistory.DEFAULT_LOOP_PROTECTION_TRACKS,
    val backgroundPattern: BackgroundPattern = BackgroundPattern.Plain,
    val customWallpaper: ImageBitmap? = null,
    val isWallpaperImporting: Boolean = false,
    val wallpaperImportError: String? = null,
    val isSpectrumVisualizerEnabled: Boolean = true,
    val isLyricsTranslationEnabled: Boolean = true,
    val trackTitleMarqueeMode: TrackTitleMarqueeMode = TrackTitleMarqueeMode.BOUNCE,
    val isHomeHeroBackdropEnabled: Boolean = true,
    val isHomeHeroCoverPinned: Boolean = false,
    val canPinHomeHeroCover: Boolean = false,
    val isHomeRowCoversEnabled: Boolean = true,
    val isHomeRowCoversPinned: Boolean = false,
    val homeLayout: HomeLayout = HomeLayout(),
    val isYouTubeEnabled: Boolean = false,
    val isSoundCloudEnabled: Boolean = false,
    val proxySettings: ProxySettings = ProxySettings(),
    val isTestingProxy: Boolean = false,
    val proxyTestResult: ProxyTestResult? = null,
    val isTestingGateway: Boolean = false,
    val gatewayTestResult: ProxyTestResult? = null,
    val tasteStatistics: io.github.audiz.wave.TasteStatisticsSnapshot? = null,
    val isTasteStatisticsLoading: Boolean = false,
    val isTasteExporting: Boolean = false,
    val tasteExportPath: String? = null,
    val tasteExportMessage: String? = null,
    val remoteWaveState: io.github.audiz.wave.remote.RemoteWaveConnectionUiState =
        io.github.audiz.wave.remote.RemoteWaveConnectionUiState(),
    val waveDiversityMode: io.github.audiz.wave.WaveDiversityMode = io.github.audiz.wave.WaveDiversityMode.AUTO,
    val waveTelemetryOptIn: Boolean = false,
    val waveTelemetryQueuedCount: Int = 0,
    val appVersion: String = io.github.audiz.core.BuildInfo.APP_VERSION,
    val latestUpdate: io.github.audiz.update.UpdateInfo? = null,
    val isCheckingUpdate: Boolean = false,
    val updateCheckMessage: String? = null,
    val canInstallInAppUpdate: Boolean = false,
)

data class SettingsActions(
    val onClose: () -> Unit = {},
    val onSaveAutoSaveToDiskMode: (AutoSaveToDiskMode) -> Unit = {},
    val onToggleRecordToDisk: (Boolean) -> Unit = {},
    val onToggleRecordOnlyListened: (Boolean) -> Unit = {},
    val onSaveQuality: (String) -> Unit = {},
    val onSaveTheme: (String) -> Unit = {},
    val onSaveAccentColor: (String) -> Unit = {},
    val onChangeAccentShade: (shade: Float, persist: Boolean) -> Unit = { _, _ -> },
    val onChangeAccentTone: (tone: Float, persist: Boolean) -> Unit = { _, _ -> },
    val onSaveMusicPath: (String) -> Unit = {},
    val onSaveToken: (token: String, onComplete: (Boolean) -> Unit) -> Unit = { _, _ -> },
    val onClearAuthStatus: () -> Unit = {},
    val onFetchYnisonSession: () -> Unit = {},
    val onClearPlaylistsCache: () -> Unit = {},
    val onClearAllDownloadedMusic: () -> Unit = {},
    val onOpenEqualizer: ((initialTab: Int) -> Unit)? = null,
    val onOpenLogs: (() -> Unit)? = null,
    val onSaveUiMode: (String) -> Unit = {},
    val onSaveCrossfade: (Int) -> Unit = {},
    val onToggleYouTubeVolumeNormalization: (Boolean) -> Unit = {},
    val onToggleYandexVolumeNormalization: (Boolean) -> Unit = {},
    val onSaveYouTubeLoudnessOffsetDb: (Float) -> Unit = {},
    val onSaveYandexLoudnessOffsetDb: (Float) -> Unit = {},
    val onToggleUiWatchdog: (Boolean) -> Unit = {},
    val onRefreshPlusSubscription: () -> Unit = {},
    val onProjectOpened: () -> Unit = {},
    val onSaveAiFilterMode: (AiFilterMode) -> Unit = {},
    val onToggleTrackOverride: (Boolean) -> Unit = {},
    val onToggleTrackOverridePreset: (presetId: String, selected: Boolean) -> Unit = { _, _ -> },
    val onSaveTrackOverrideCustomUrls: (String) -> Unit = {},
    val onRefreshTrackOverride: () -> Unit = {},
    val onToggleWaveLoopProtection: (Boolean) -> Unit = {},
    val onSaveWaveLoopHistoryLimit: (Int) -> Unit = {},
    val onSaveBackgroundPattern: (BackgroundPattern) -> Unit = {},
    val onChooseWallpaper: () -> Unit = {},
    val onToggleSpectrumVisualizer: (Boolean) -> Unit = {},
    val onToggleLyricsTranslation: (Boolean) -> Unit = {},
    val onSaveTrackTitleMarqueeMode: (TrackTitleMarqueeMode) -> Unit = {},
    val onToggleHomeHeroBackdrop: (Boolean) -> Unit = {},
    val onToggleHomeHeroCoverPinned: (Boolean) -> Unit = {},
    val onToggleHomeRowCovers: (Boolean) -> Unit = {},
    val onToggleHomeRowCoversPinned: (Boolean) -> Unit = {},
    val onSaveHomeLayout: (HomeLayout) -> Unit = {},
    val onToggleYouTube: (Boolean) -> Unit = {},
    val onToggleSoundCloud: (Boolean) -> Unit = {},
    val onSaveProxySettings: (ProxySettings) -> Unit = {},
    val onTestProxyConnection: (ProxySettings) -> Unit = {},
    val onTestYouTubeGateway: (ProxySettings) -> Unit = {},
    val onRefreshTasteStatistics: () -> Unit = {},
    val onExportWaveDiagnostics: () -> Unit = {},
    val onPlayTasteTrackList: (tracks: List<io.github.audiz.models.FullTrackInfo>, startTrack: io.github.audiz.models.FullTrackInfo?) -> Unit = { _, _ -> },
    val onToggleTasteTrackLike: (io.github.audiz.models.FullTrackInfo) -> Unit = {},
    val onActivateRemoteWaveTicket: (String) -> Unit = {},
    val onAutoConnectRemoteWave: () -> Unit = {},
    val onToggleRemoteWaveEnabled: (Boolean) -> Unit = {},
    val onToggleRemoteWaveAbTestEnabled: (Boolean) -> Unit = {},
    val onSaveWaveDiversityMode: (io.github.audiz.wave.WaveDiversityMode) -> Unit = {},
    val onToggleWaveTelemetryOptIn: (Boolean) -> Unit = {},
    val onLoadWaveTelemetryPreview: (suspend () -> io.github.audiz.wave.telemetry.WaveTelemetryPreview)? = null,
    val onRefreshRemoteWavePack: () -> Unit = {},
    val onDisconnectRemoteWave: () -> Unit = {},
    val onStartWaveFromSettings: () -> Unit = {},
    val onCheckForUpdates: () -> Unit = {},
    val onStartInAppUpdate: () -> Unit = {},
)

@Composable
fun SettingsDialog(
    visible: Boolean,
    state: SettingsState,
    actions: SettingsActions,
    openWaveSectionOnShow: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var selectedSection by remember { mutableStateOf<SettingsSection?>(null) }
    val currentSection = selectedSection
    var selectedAddon by remember { mutableStateOf<SettingsAddon?>(null) }
    val currentAddon = selectedAddon.takeIf { currentSection == SettingsSection.Addons }

    fun clearFocus() {
        focusManager.clearFocus()
        keyboardController?.hide()
    }

    fun goBack() {
        clearFocus()
        when {
            currentAddon != null -> selectedAddon = null
            currentSection != null -> selectedSection = null
            else -> actions.onClose()
        }
    }

    LaunchedEffect(visible, openWaveSectionOnShow) {
        if (visible) {
            clearFocus()
            if (openWaveSectionOnShow) {
                selectedSection = SettingsSection.MyWave
                selectedAddon = null
            }
        } else {
            selectedSection = null
            selectedAddon = null
        }
    }
    LaunchedEffect(currentSection, currentAddon) {
        if (visible) clearFocus()
    }
    BackHandler(enabled = visible, onBack = ::goBack)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.fillMaxSize()
    ) {
        val settingsScrollState = key(currentSection, currentAddon) { rememberScrollState() }

        Surface(modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(
                modifier = Modifier.fillMaxSize().appWallpaper()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
            ) {
                val horizontalPadding = if (maxWidth < 450.dp) 12.dp else 16.dp
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = horizontalPadding, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (currentSection != null) {
                            TopBarIconButton(
                                icon = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = if (currentAddon != null) "К дополнениям" else "К разделам настроек",
                                size = 40.dp,
                                onClick = ::goBack,
                            )
                        }
                        Text(
                            text = currentAddon?.title ?: currentSection?.title ?: "Настройки",
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TopBarIconButton(
                            icon = Icons.Filled.Close,
                            contentDescription = "Закрыть настройки",
                            size = 40.dp,
                            outlined = true,
                            onClick = {
                                clearFocus()
                                actions.onClose()
                            },
                        )
                    }
                    HorizontalDivider()

                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .verticalScroll(settingsScrollState)
                                .padding(start = horizontalPadding, end = horizontalPadding + 8.dp)
                                .padding(vertical = if (currentSection == null) 0.dp else 12.dp)
                        ) {
                            if (currentSection == null) {
                                SettingsSectionMenu(state, onOpen = { selectedSection = it })
                            } else if (currentSection == SettingsSection.Addons && currentAddon == null) {
                                SettingsAddon.entries.forEach { addon ->
                                    SettingsMenuRow(addon.title, addon.icon, addon.summary(state)) {
                                        selectedAddon = addon
                                    }
                                }
                            } else {
                                val blocks = currentAddon?.let { listOf(it.block) } ?: currentSection.blocks
                                blocks.forEachIndexed { index, block ->
                                    if (index > 0) {
                                        Spacer(Modifier.height(12.dp))
                                        HorizontalDivider()
                                        Spacer(Modifier.height(8.dp))
                                    }
                                    block.Content(state, actions)
                                }
                            }
                        }

                        PlatformScrollbar(
                            state = settingsScrollState,
                            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

private enum class SettingsAddon(val title: String, val icon: ImageVector, val block: SettingsBlock) {
    AiFilter("Фильтр ИИ-музыки", Icons.Filled.GraphicEq, SettingsBlock.AiFilter),
    TrackOverride("FckCensor", Icons.Filled.SwapHoriz, SettingsBlock.TrackOverride);

    fun summary(state: SettingsState): String = when (this) {
        AiFilter -> state.aiFilterMode.title
        TrackOverride -> formatTrackOverrideStatus(state.trackOverrideState)
    }
}

private enum class SettingsSection(
    val title: String,
    val icon: ImageVector,
    val blocks: List<SettingsBlock>
) {
    Sound("Звук", Icons.Filled.GraphicEq, listOf(SettingsBlock.VolumeNormalization, SettingsBlock.Crossfade, SettingsBlock.Equalizer)),
    Downloads(
        "Загрузки", Icons.Filled.Download,
        listOf(SettingsBlock.DownloadQuality, SettingsBlock.RecordToDisk, SettingsBlock.DownloadFolder, SettingsBlock.Storage)
    ),
    Appearance(
        "Оформление",
        Icons.Filled.Palette,
        listOf(
            SettingsBlock.Theme,
            SettingsBlock.Background,
            SettingsBlock.InterfaceMode,
            SettingsBlock.SpectrumVisualizer,
            SettingsBlock.TrackTitleMarquee,
            SettingsBlock.LyricsTranslation,
        )
    ),
    Home(
        "Главная", Icons.Filled.Home,
        listOf(SettingsBlock.HomeBackgrounds, SettingsBlock.HomeSections)
    ),
    Account("Аккаунт Яндекса", Icons.Filled.PersonOutline, listOf(SettingsBlock.YandexAccount)),
    Network("Внешние источники", Icons.Filled.Public, listOf(SettingsBlock.Proxy)),
    MyWave(
        "Настройки волны",
        Icons.Filled.Waves,
        listOf(
            SettingsBlock.WaveDiversity,
            SettingsBlock.WaveLoopProtection,
            SettingsBlock.WaveConnection,
        )
    ),
    Statistics("Статистика и вкус", Icons.Filled.Insights, listOf(SettingsBlock.TasteStatistics)),
    Addons("Дополнения", Icons.Filled.Extension, emptyList()),
    Diagnostics("Диагностика", Icons.Filled.MonitorHeart, listOf(SettingsBlock.Logs)),
    Support("Поддержать проект", Icons.Filled.FavoriteBorder, listOf(SettingsBlock.Support)),
    About("О приложении", Icons.Filled.Info, listOf(SettingsBlock.AppAbout));

    fun summary(state: SettingsState): String? = when (this) {
        Sound -> {
            val crossfade = if (state.crossfadeSeconds == 0) "Стык" else "Переход ${state.crossfadeSeconds}с"
            val norm = when {
                state.isYouTubeVolumeNormalizationEnabled && state.isYandexVolumeNormalizationEnabled ->
                    "Выравнивание: YT + Яндекс"
                state.isYouTubeVolumeNormalizationEnabled -> "Выравнивание: YT"
                state.isYandexVolumeNormalizationEnabled -> "Выравнивание: Яндекс"
                else -> "Выравнивание выкл"
            }
            "$norm · $crossfade"
        }
        Downloads -> {
            val quality = if (state.selectedQuality == "1") "Оптимальное качество" else "Максимальное качество"
            val autoSave = when (state.autoSaveToDiskMode) {
                AutoSaveToDiskMode.OFF -> null
                AutoSaveToDiskMode.EXTERNAL_LIKES_ONLY -> "Автосохранение YT/SC"
                AutoSaveToDiskMode.LISTENED_80 -> "Автосохранение 80%"
                AutoSaveToDiskMode.ALL -> "Автосохранение всех"
            }
            if (autoSave != null) "$quality · $autoSave" else quality
        }
        Appearance -> {
            val theme = when (state.appTheme) {
                "Light" -> "Светлая"
                "Dark" -> "Тёмная"
                else -> "Как в системе"
            }
            "$theme · ${AppAccentColor.fromKey(state.accentColor).title}"
        }
        Home -> "${state.homeLayout.visibleSections.size} из ${HomeSection.entries.size} блоков на главной"
        Network -> {
            val enabledSources = buildList {
                if (state.isYouTubeEnabled) add("YouTube")
                if (state.isSoundCloudEnabled) add("SoundCloud")
            }
            val tags = buildList {
                add(if (enabledSources.isEmpty()) "Отключены" else enabledSources.joinToString(", "))
                if (state.proxySettings.hasYouTubeGateway) add("Шлюз")
                else if (state.remoteWaveState.managedYouTubeActive) add("Шлюз (аккаунт)")
                else if (state.proxySettings.ytDlpEnabled) add("yt-dlp")
                if (state.proxySettings.isConfigured) add("Прокси")
            }
            tags.joinToString(" · ")
        }
        MyWave -> buildList {
            val remoteActive = state.remoteWaveState.isConnected && state.remoteWaveState.isEnabled
            if (remoteActive) {
                add(if (state.remoteWaveState.abTestEnabled) "ИИ+ (A/B)" else "ИИ+")
                if (state.waveDiversityMode != io.github.audiz.wave.WaveDiversityMode.AUTO) {
                    add(state.waveDiversityMode.title)
                }
            }
            if (state.waveLoopProtectionEnabled) add("Анти-повтор")
        }.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: "Защита от повторов и настройки волны"
        Statistics -> state.tasteStatistics?.let { s ->
            "Граф: ${s.graphArtistCount} артистов · дослушиваний: ${s.totalCompletedPlays}"
        } ?: "Граф вкуса, топ артистов и экспорт"
        Addons -> buildList {
            add("ИИ-фильтр: ${state.aiFilterMode.title}")
            if (state.trackOverrideState.settings.enabled) {
                add("FckCensor: ${formatTrackOverrideStatus(state.trackOverrideState)}")
            }
        }.joinToString(" · ")
        Support -> "GitHub и донаты"
        About -> state.latestUpdate?.let { "Версия ${state.appVersion} · Доступна ${it.version}" }
            ?: "Версия ${state.appVersion}"
        Account -> when {
            state.currentAccessToken.isBlank() -> "Не подключён"
            state.plusStatus == PlusStatus.ACTIVE -> "Подключён · Яндекс Плюс"
            state.plusStatus == PlusStatus.INACTIVE -> "Подключён · без Плюса"
            state.plusStatus == PlusStatus.SIGN_IN_REQUIRED -> "Нужен повторный вход"
            else -> "Подключён"
        }
        Diagnostics -> null
    }
}

@Composable
private fun SettingsSectionMenu(state: SettingsState, onOpen: (SettingsSection) -> Unit) {
    SettingsSection.entries.forEach { section ->
        SettingsMenuRow(section.title, section.icon, section.summary(state)) { onOpen(section) }
    }
}

@Composable
private fun SettingsMenuRow(title: String, icon: ImageVector, summary: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            summary?.let {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Icon(
            Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}
