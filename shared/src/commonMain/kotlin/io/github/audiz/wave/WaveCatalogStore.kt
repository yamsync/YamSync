package io.github.audiz.wave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.WaveCatalogParser
import io.github.audiz.loadWaveCatalogCache
import io.github.audiz.models.WavePersonalCatalog
import io.github.audiz.models.WaveThemeCategory
import io.github.audiz.models.WaveThemeOption
import io.github.audiz.saveWaveCatalogCache
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WaveCatalogStore(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    private val getAccessToken: () -> String,
    private val getMusicStoragePath: () -> String,
) {
    val personalWaveStations: SnapshotStateList<WaveThemeOption> = mutableStateListOf()
    val waveCategories: SnapshotStateList<WaveThemeCategory> = mutableStateListOf<WaveThemeCategory>().apply {
        addAll(WavePresetHistoryStore.LOCAL_FALLBACK_CATEGORIES)
    }
    var isWaveCatalogLoading by mutableStateOf(false)
        private set
    private var waveCatalogJob: Job? = null

    fun loadCatalog(forceRefresh: Boolean = false) {
        if (!forceRefresh && waveCatalogJob?.isActive == true) return
        waveCatalogJob?.cancel()
        waveCatalogJob = scope.launch {
            isWaveCatalogLoading = true
            try {
                val storagePath = getMusicStoragePath()
                if (personalWaveStations.isEmpty() && storagePath.isNotBlank()) {
                    val cached = try {
                        withContext(DispatcherIO) { loadWaveCatalogCache(storagePath) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        null
                    }
                    if (cached != null && !cached.isEmpty) {
                        applyCatalog(cached)
                    }
                }

                if (getAccessToken().isNotBlank()) {
                    try {
                        val catalog = withContext(DispatcherIO) {
                            repository.getWavePersonalCatalog()
                        }
                        if (!catalog.isEmpty) {
                            applyCatalog(catalog)
                            if (storagePath.isNotBlank()) {
                                withContext(DispatcherIO) {
                                    saveWaveCatalogCache(storagePath, catalog)
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        AppLogger.e("WaveManager", "Ошибка загрузки каталога тем Волны: ${e.message}", e)
                    }
                }
            } finally {
                isWaveCatalogLoading = false
            }
        }
    }

    private fun applyCatalog(catalog: WavePersonalCatalog) {
        if (catalog.personalStations.isNotEmpty()) {
            personalWaveStations.clear()
            personalWaveStations.addAll(catalog.personalStations)
        }
        val merged = WaveCatalogParser.mergeCategories(
            catalog.categories + WavePresetHistoryStore.LOCAL_FALLBACK_CATEGORIES
        )
        if (merged.isNotEmpty()) {
            waveCategories.clear()
            waveCategories.addAll(merged)
        }
    }
}
