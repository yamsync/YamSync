package io.github.audiz.addons

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.AppConfigKeys
import io.github.audiz.DispatcherIO
import io.github.audiz.currentTimeMillis
import io.github.audiz.deleteRegularFile
import io.github.audiz.external.censor.FckCensorListParser
import io.github.audiz.external.censor.TrackOverrideCatalog
import io.github.audiz.external.censor.TrackOverrideMeta
import io.github.audiz.external.censor.TrackOverrideProvider
import io.github.audiz.loadAppConfig
import io.github.audiz.readTextFile
import io.github.audiz.saveAppConfig
import io.github.audiz.util.AppLogger
import io.github.audiz.writeTextFileAtomic
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

enum class TrackOverridePreset(
    val id: String,
    val title: String,
    val description: String,
    val url: String,
) {
    FCENSOR_DATA(
        id = "fcensor_data",
        title = "FkCensorData (расширенная база)",
        description = "Зеркало сообщества (fcensor-data/FkCensorData)",
        url = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/list_v2.json",
    ),
    HAZZZ_ORIGINAL(
        id = "hazzz_original",
        title = "FckCensorData (оригинал Hazzz895)",
        description = "Основной репозиторий (Hazzz895/FckCensorData)",
        url = "https://raw.githubusercontent.com/Hazzz895/FckCensorData/main/list_v2.json",
    ),
}

@Serializable
data class TrackOverrideSettings(
    val enabled: Boolean = false,
    val selectedPresetIds: List<String> = listOf(TrackOverridePreset.FCENSOR_DATA.id),
    val customUrlsText: String = "",
) {
    fun activeListUrls(): List<String> = buildList {
        selectedPresetIds.forEach { presetId ->
            TrackOverridePreset.entries.firstOrNull { it.id == presetId }?.url?.let(::add)
        }
        customUrlsText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !isInlineTrackRule(it) }
            .mapNotNull(FckCensorListParser::sanitizeExternalHttpsUrl)
            .forEach(::add)
    }.distinct()

    fun inlineAudioOverrides(): Map<String, String> {
        val result = linkedMapOf<String, String>()
        customUrlsText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .forEach { line ->
                val eqIndex = line.indexOf('=')
                if (eqIndex <= 0) return@forEach
                val rawId = line.substring(0, eqIndex).trim().substringBefore(':')
                if (rawId.isEmpty() || !rawId.all { it.isDigit() }) return@forEach
                val rawUrl = line.substring(eqIndex + 1).trim()
                val safeUrl = FckCensorListParser.sanitizeExternalHttpsUrl(rawUrl) ?: return@forEach
                if (rawId !in result) result[rawId] = safeUrl
            }
        return result
    }

    fun sourceFingerprint(): String = buildString {
        append(activeListUrls().joinToString("\n"))
        val inline = inlineAudioOverrides()
        if (inline.isNotEmpty()) {
            append("\n--inline--\n")
            inline.forEach { (id, url) -> append(id).append('=').append(url).append('\n') }
        }
    }

    companion object {
        private fun isInlineTrackRule(line: String): Boolean {
            val eqIndex = line.indexOf('=')
            if (eqIndex <= 0) return false
            val prefix = line.substring(0, eqIndex).trim().substringBefore(':')
            return prefix.isNotEmpty() && prefix.all { it.isDigit() }
        }
    }
}

data class TrackOverrideUiState(
    val settings: TrackOverrideSettings = TrackOverrideSettings(),
    val audioCount: Int = 0,
    val metaCount: Int = 0,
    val isLoading: Boolean = false,
    val lastUpdatedAtMs: Long = 0L,
    val lastError: String? = null,
    val loadedSourcesCount: Int = 0,
    val failedSourcesCount: Int = 0,
)

@Serializable
private data class CachedTrackOverrideBundle(
    val fingerprint: String,
    val updatedAtMs: Long,
    val loadedSourcesCount: Int = 0,
    val catalog: TrackOverrideCatalog,
)

class TrackOverrideCoordinator(
    private val scope: CoroutineScope,
    private val getHttpClient: () -> HttpClient,
    private val getStorageBasePath: () -> String,
    private val onCatalogChanged: () -> Unit = {},
    private val loadRawConfig: () -> String? = { loadAppConfig(AppConfigKeys.TRACK_OVERRIDE_SETTINGS) },
    private val saveRawConfig: (String) -> Unit = { saveAppConfig(AppConfigKeys.TRACK_OVERRIDE_SETTINGS, it) },
) : TrackOverrideProvider {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        isLenient = true
    }

    private val settingsMutex = Mutex()
    private var refreshJob: Job? = null

    @Volatile
    private var enabledFlag: Boolean = false

    @Volatile
    private var activeCatalog: TrackOverrideCatalog = TrackOverrideCatalog.EMPTY

    @Volatile
    private var knownOverrideUrls: Set<String> = emptySet()

    var uiState by mutableStateOf(TrackOverrideUiState())
        private set

    var catalogForUi by mutableStateOf<TrackOverrideCatalog?>(null)
        private set

    override val isEnabled: Boolean
        get() = enabledFlag

    override fun resolveAudioUrl(trackId: String): String? {
        if (!enabledFlag) return null
        return activeCatalog.audioUrlFor(trackId)
    }

    override fun resolveTrackMeta(trackId: String): TrackOverrideMeta? {
        if (!enabledFlag) return null
        return activeCatalog.metaFor(trackId)
    }

    override fun isKnownOverrideUrl(url: String): Boolean =
        enabledFlag && url in knownOverrideUrls

    fun initialize() {
        val loaded = loadSavedSettings()
        enabledFlag = loaded.enabled
        uiState = uiState.copy(settings = loaded)
        if (!loaded.enabled) return

        scope.launch {
            val cached = withContext(DispatcherIO) { loadCacheFromDisk(loaded.sourceFingerprint()) }
            if (cached != null) {
                applyLoadedCatalog(
                    catalog = cached.catalog,
                    updatedAtMs = cached.updatedAtMs,
                    loadedSourcesCount = cached.loadedSourcesCount,
                    failedSourcesCount = 0,
                    error = null,
                    notifyChange = false,
                )
            }
            val now = currentTimeMillis()
            if (cached == null || now - cached.updatedAtMs >= CACHE_TTL_MS) {
                refresh(force = false)
            }
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (uiState.settings.enabled == enabled) return
        val updated = uiState.settings.copy(enabled = enabled)
        enabledFlag = enabled
        uiState = uiState.copy(settings = updated, lastError = if (enabled) uiState.lastError else null)
        persistSettingsAsync()

        if (!enabled) {
            refreshJob?.cancel()
            refreshJob = null
            activeCatalog = TrackOverrideCatalog.EMPTY
            knownOverrideUrls = emptySet()
            catalogForUi = null
            uiState = uiState.copy(isLoading = false, audioCount = 0, metaCount = 0)
            onCatalogChanged()
            return
        }

        onCatalogChanged()
        scope.launch {
            val cached = withContext(DispatcherIO) { loadCacheFromDisk(updated.sourceFingerprint()) }
            if (cached != null) {
                applyLoadedCatalog(
                    catalog = cached.catalog,
                    updatedAtMs = cached.updatedAtMs,
                    loadedSourcesCount = cached.loadedSourcesCount,
                    failedSourcesCount = 0,
                    error = null,
                    notifyChange = true,
                )
            }
            val now = currentTimeMillis()
            if (cached == null || now - cached.updatedAtMs >= CACHE_TTL_MS) {
                refresh(force = true)
            }
        }
    }

    fun togglePreset(presetId: String, selected: Boolean) {
        val current = uiState.settings
        val nextIds = if (selected) {
            (current.selectedPresetIds + presetId).distinct()
        } else {
            current.selectedPresetIds.filterNot { it == presetId }
        }
        if (nextIds == current.selectedPresetIds) return
        updateSources(current.copy(selectedPresetIds = nextIds))
    }

    fun saveCustomUrls(customUrlsText: String) {
        val normalized = customUrlsText.trim()
        val current = uiState.settings
        if (normalized == current.customUrlsText) return
        updateSources(current.copy(customUrlsText = normalized))
    }

    fun refresh(force: Boolean = true) {
        val settings = uiState.settings
        if (!settings.enabled) return
        if (!force && refreshJob?.isActive == true) return

        refreshJob?.cancel()
        refreshJob = scope.launch {
            val urls = settings.activeListUrls()
            val inlineOverrides = settings.inlineAudioOverrides()
            if (urls.isEmpty() && inlineOverrides.isEmpty()) {
                applyLoadedCatalog(
                    catalog = TrackOverrideCatalog.EMPTY,
                    updatedAtMs = currentTimeMillis(),
                    loadedSourcesCount = 0,
                    failedSourcesCount = 0,
                    error = "Не выбран ни один источник списка",
                    notifyChange = true,
                )
                return@launch
            }

            uiState = uiState.copy(isLoading = true, lastError = null)

            val fetchResult = withContext(DispatcherIO) {
                fetchAndMergeCatalogs(urls, inlineOverrides)
            }

            if (!enabledFlag) return@launch

            if (fetchResult.loadedSourcesCount == 0 && inlineOverrides.isEmpty()) {
                uiState = uiState.copy(
                    isLoading = false,
                    failedSourcesCount = fetchResult.failedSourcesCount,
                    lastError = fetchResult.firstError ?: "Не удалось загрузить список замен",
                )
                return@launch
            }

            val now = currentTimeMillis()
            val warning = if (fetchResult.failedSourcesCount > 0) {
                "Загружено ${fetchResult.loadedSourcesCount} из ${urls.size} списков"
            } else {
                null
            }
            applyLoadedCatalog(
                catalog = fetchResult.catalog,
                updatedAtMs = now,
                loadedSourcesCount = fetchResult.loadedSourcesCount + if (inlineOverrides.isNotEmpty()) 1 else 0,
                failedSourcesCount = fetchResult.failedSourcesCount,
                error = warning,
                notifyChange = true,
            )

            withContext(DispatcherIO) {
                saveCacheToDisk(
                    CachedTrackOverrideBundle(
                        fingerprint = settings.sourceFingerprint(),
                        updatedAtMs = now,
                        loadedSourcesCount = fetchResult.loadedSourcesCount + if (inlineOverrides.isNotEmpty()) 1 else 0,
                        catalog = fetchResult.catalog,
                    )
                )
            }
        }
    }

    fun clearCache() {
        scope.launch {
            withContext(DispatcherIO) {
                cacheFilePath()?.let(::deleteRegularFile)
            }
            if (enabledFlag) {
                refresh(force = true)
            }
        }
    }

    private fun updateSources(updated: TrackOverrideSettings) {
        uiState = uiState.copy(settings = updated)
        persistSettingsAsync()
        if (updated.enabled) {
            refresh(force = true)
        }
    }

    private fun applyLoadedCatalog(
        catalog: TrackOverrideCatalog,
        updatedAtMs: Long,
        loadedSourcesCount: Int,
        failedSourcesCount: Int,
        error: String?,
        notifyChange: Boolean,
    ) {
        activeCatalog = catalog
        knownOverrideUrls = catalog.audioUrls.values.toHashSet()
        catalogForUi = if (enabledFlag && catalog.audioCount + catalog.metaCount > 0) catalog else null
        uiState = uiState.copy(
            audioCount = catalog.audioCount,
            metaCount = catalog.metaCount,
            isLoading = false,
            lastUpdatedAtMs = updatedAtMs,
            loadedSourcesCount = loadedSourcesCount,
            failedSourcesCount = failedSourcesCount,
            lastError = error,
        )
        if (notifyChange) onCatalogChanged()
    }

    private data class FetchBatchResult(
        val catalog: TrackOverrideCatalog,
        val loadedSourcesCount: Int,
        val failedSourcesCount: Int,
        val firstError: String?,
    )

    private suspend fun fetchAndMergeCatalogs(
        urls: List<String>,
        inlineOverrides: Map<String, String>,
    ): FetchBatchResult {
        val catalogs = mutableListOf<TrackOverrideCatalog>()
        if (inlineOverrides.isNotEmpty()) {
            catalogs.add(TrackOverrideCatalog(audioUrls = inlineOverrides))
        }

        var loadedCount = 0
        var failedCount = 0
        var firstError: String? = null
        val client = getHttpClient()

        for (url in urls) {
            try {
                val response = client.get(url) {
                    timeout {
                        requestTimeoutMillis = 20_000
                        connectTimeoutMillis = 10_000
                        socketTimeoutMillis = 20_000
                    }
                }
                if (!response.status.isSuccess()) {
                    failedCount++
                    if (firstError == null) firstError = "HTTP ${response.status.value} ($url)"
                    AppLogger.w(TAG, "Список недоступен: HTTP ${response.status.value} ($url)")
                    continue
                }
                val bytes = response.bodyAsBytes()
                if (bytes.size > MAX_LIST_BYTES) {
                    failedCount++
                    if (firstError == null) firstError = "Список превышает лимит 8 МБ"
                    AppLogger.w(TAG, "Список слишком большой (${bytes.size} байт): $url")
                    continue
                }
                val parsed = FckCensorListParser.parse(bytes.decodeToString())
                catalogs.add(parsed)
                loadedCount++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedCount++
                if (firstError == null) firstError = e.message ?: "Ошибка сети"
                AppLogger.w(TAG, "Не удалось загрузить список $url: ${e.message}")
            }
        }

        val merged = FckCensorListParser.merge(catalogs)
        AppLogger.i(TAG, "Загружено аудиозамен: ${merged.audioCount}, метаданных: ${merged.metaCount} (источников: $loadedCount/${urls.size})")
        return FetchBatchResult(
            catalog = merged,
            loadedSourcesCount = loadedCount,
            failedSourcesCount = failedCount,
            firstError = firstError,
        )
    }

    private fun loadSavedSettings(): TrackOverrideSettings {
        val raw = loadRawConfig() ?: return TrackOverrideSettings()
        return try {
            json.decodeFromString<TrackOverrideSettings>(raw)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Не удалось прочитать настройки дополнения: ${e.message}")
            TrackOverrideSettings()
        }
    }

    private fun persistSettingsAsync() {
        scope.launch {
            settingsMutex.withLock {
                val latest = uiState.settings
                withContext(DispatcherIO) {
                    try {
                        saveRawConfig(
                            json.encodeToString(TrackOverrideSettings.serializer(), latest),
                        )
                    } catch (e: Exception) {
                        AppLogger.e(TAG, "Не удалось сохранить настройки дополнения: ${e.message}", e)
                    }
                }
            }
        }
    }

    private fun cacheFilePath(): String? {
        val base = getStorageBasePath().trim()
        if (base.isEmpty()) return null
        return "$base/$CACHE_SUBDIR/$CACHE_FILE"
    }

    private fun loadCacheFromDisk(expectedFingerprint: String): CachedTrackOverrideBundle? {
        val path = cacheFilePath() ?: return null
        val text = readTextFile(path)?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val bundle = json.decodeFromString<CachedTrackOverrideBundle>(text)
            if (bundle.fingerprint == expectedFingerprint) bundle else null
        } catch (e: Exception) {
            AppLogger.w(TAG, "Не удалось прочитать кеш списка замен: ${e.message}")
            null
        }
    }

    private fun saveCacheToDisk(bundle: CachedTrackOverrideBundle) {
        val path = cacheFilePath() ?: return
        try {
            writeTextFileAtomic(path, json.encodeToString(CachedTrackOverrideBundle.serializer(), bundle))
        } catch (e: Exception) {
            AppLogger.w(TAG, "Не удалось сохранить кеш списка замен: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "FckCensor"
        private const val CACHE_SUBDIR = "addons"
        private const val CACHE_FILE = "fckcensor_cache.json"
        private const val CACHE_TTL_MS = 60L * 60L * 1000L
        private const val MAX_LIST_BYTES = 8 * 1024 * 1024
    }
}
