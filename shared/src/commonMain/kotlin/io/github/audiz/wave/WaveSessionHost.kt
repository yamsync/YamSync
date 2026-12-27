package io.github.audiz.wave

import androidx.compose.runtime.snapshots.SnapshotStateList
import io.github.audiz.TrackPlaySource
import io.github.audiz.models.FullTrackInfo
import kotlinx.coroutines.CoroutineScope

internal interface WaveSessionHost {
    val isWaveMode: Boolean
    val isWaveLoading: Boolean
    val currentWaveSeeds: List<String>
    val currentWaveTitle: String?
    val currentWaveTrack: FullTrackInfo?
    val effectiveWaveSource: WaveEngineSource?
    val waveTracks: SnapshotStateList<FullTrackInfo>
    val wavePastTracks: SnapshotStateList<FullTrackInfo>
    val waveCurrentIndex: Int
    val hasPendingAutoAdvance: Boolean
    val isReplenishmentActive: Boolean
    val isOurWaveActive: Boolean

    fun setWaveLoading(loading: Boolean)
    fun setWaveModeAndIndex(mode: Boolean, index: Int)
    fun setWaveHeader(title: String?, seeds: List<String>)
    fun setEffectiveWaveSource(source: WaveEngineSource?)
    fun replaceReplenishmentJob(block: suspend CoroutineScope.() -> Unit)
    fun cancelReplenishmentJob()
    fun setLoadingFor(source: TrackPlaySource)
    fun setLoadingPlayFlag()
    fun resetLoadingFlags()
    fun clearPendingAdvance()
    fun clearPendingAdvanceAndResetLoading()
    fun consumePendingAdvance(): Pair<TrackPlaySource, Long>?
    fun queuePendingAdvance(source: TrackPlaySource, crossfadeMs: Long)
    fun clearTrackSessionState()
    fun clearRotorSessionState()
    fun installInitialTracks(tracks: List<FullTrackInfo>, restoredTrack: FullTrackInfo?)
    fun finishInitialBatchPlayback(autoPlay: Boolean, source: TrackPlaySource, restoredTrack: FullTrackInfo?)
    fun playFirstRecommendation(source: TrackPlaySource, crossfadeMs: Long = 0L)
    fun recommendedIndex(start: Int, currentId: String? = null): Int?
    fun recordThematicWave(title: String?, seeds: List<String>)
    fun onQueueUpdated()
    fun onError(message: String)
    fun onTrackLiked(trackId: String)
    fun onStationArtistsLoaded(artists: List<String>)
    fun onFallbackToPersonalWave(autoPlay: Boolean, source: TrackPlaySource, restoredTrack: FullTrackInfo?)
    fun onRestartCurrentWave(autoPlay: Boolean, source: TrackPlaySource)
    fun getTrackStartTimestamp(trackId: String): String?
    fun getTrackPlayId(trackId: String): String?
    fun getPlaybackPositionMs(): Long
    fun getPlaybackDurationMs(): Long
}
