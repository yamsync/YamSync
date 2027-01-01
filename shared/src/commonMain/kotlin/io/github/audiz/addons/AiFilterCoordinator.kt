package io.github.audiz.addons

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.AppConfigKeys
import io.github.audiz.DispatcherIO
import io.github.audiz.loadAppConfig
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.saveAppConfig
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AiFilterCoordinator(
    private val scope: CoroutineScope,
    private val getLikedArtistIds: () -> Set<Long>?,
    private val onSyncRequested: () -> Unit,
) {
    var aiFilterMode by mutableStateOf(
        loadAppConfig(AppConfigKeys.AI_FILTER_MODE)?.let { saved ->
            AiFilterMode.entries.firstOrNull { it.name == saved }
        } ?: AiFilterMode.LABELS
    )
        private set

    internal var aiBlacklist by mutableStateOf<AiBlacklist?>(null)
        private set

    private val settingsLock = Mutex()

    fun loadBundledBlacklist() {
        scope.launch {
            try {
                aiBlacklist = loadBundledAiBlacklist()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("AiBlacklist", "Не удалось загрузить встроенную базу фильтра", e)
            }
        }
    }

    fun saveMode(mode: AiFilterMode) {
        aiFilterMode = mode
        onSyncRequested()
        scope.launch {
            settingsLock.withLock {
                withContext(DispatcherIO) { saveAppConfig(AppConfigKeys.AI_FILTER_MODE, mode.name) }
            }
        }
    }

    fun isArtistIdLiked(artists: List<FullArtistInfo>): Boolean {
        val ids = getLikedArtistIds() ?: return false
        return artists.any { it.id > 0L && it.id in ids }
    }

    fun isArtistFlaggedOrSuspect(artistId: Long): Boolean =
        artistId > 0L && aiBlacklist?.matchArtist(artistId) != null

    fun shouldSkipInWave(track: FullTrackInfo, isTrackLiked: () -> Boolean): Boolean =
        aiFilterMode == AiFilterMode.SKIP_IN_WAVE &&
            aiBlacklist?.shouldSkipInWave(track, getLikedArtistIds(), isTrackLiked) == true
}
