package io.github.audiz.wave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.AppConfigKeys
import io.github.audiz.DispatcherIO
import io.github.audiz.loadAppConfig
import io.github.audiz.saveAppConfig
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackHistoryEntry
import io.github.audiz.player.RecentPlaybackHistory
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class WaveLoopProtectionStore(
    private val scope: CoroutineScope,
    private val recentPlaybackHistory: RecentPlaybackHistory,
    private val onQueueRefreshNeeded: () -> Unit,
) {
    var enabled by mutableStateOf(false)
        private set

    var historyLimit by mutableIntStateOf(RecentPlaybackHistory.DEFAULT_LOOP_PROTECTION_TRACKS)
        private set

    private val settingsLock = Mutex()
    private val settingLoaded = CompletableDeferred<Unit>()
    private var settingEdited = false
    private var limitEdited = false

    fun loadInitialConfig() {
        scope.launch {
            try {
                var loadedEnabled = false
                var savedLimit: Int? = null
                withContext(DispatcherIO) {
                    loadedEnabled = loadAppConfig(AppConfigKeys.WAVE_LOOP_PROTECTION) == "true"
                    savedLimit = loadAppConfig(AppConfigKeys.WAVE_LOOP_HISTORY_LIMIT)?.toIntOrNull()
                }
                if (!settingEdited) enabled = loadedEnabled
                if (!limitEdited && savedLimit != null) {
                    historyLimit = savedLimit!!.coerceIn(
                        RecentPlaybackHistory.MIN_TRACKS,
                        RecentPlaybackHistory.MAX_TRACKS,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Не удалось загрузить настройку защиты от зацикливания", e)
            } finally {
                settingLoaded.complete(Unit)
            }
        }
    }

    fun updateEnabled(value: Boolean) {
        settingEdited = true
        enabled = value
        onQueueRefreshNeeded()
        saveSetting(AppConfigKeys.WAVE_LOOP_PROTECTION, value.toString())
    }

    fun updateHistoryLimit(limit: Int) {
        limitEdited = true
        val newLimit = limit.coerceIn(RecentPlaybackHistory.MIN_TRACKS, RecentPlaybackHistory.MAX_TRACKS)
        if (historyLimit == newLimit && settingLoaded.isCompleted) return
        historyLimit = newLimit
        if (enabled) onQueueRefreshNeeded()
        saveSetting(AppConfigKeys.WAVE_LOOP_HISTORY_LIMIT, newLimit.toString())
    }

    suspend fun awaitLoaded() {
        settingLoaded.await()
    }

    fun isRecentRepeat(track: FullTrackInfo): Boolean {
        val limit = historyLimit
        return enabled && recentPlaybackHistory.wasTrackPlayedRecently(track, limit)
    }

    fun excludedEntries(): List<PlaybackHistoryEntry> =
        if (enabled) {
            recentPlaybackHistory.recentLoopExclusionEntries(historyLimit)
        } else {
            emptyList()
        }

    private fun saveSetting(key: String, value: String) {
        scope.launch {
            settingsLock.withLock {
                withContext(DispatcherIO) { saveAppConfig(key, value) }
            }
        }
    }

    private companion object {
        const val TAG = "WaveLoopProtectionStore"
    }
}
