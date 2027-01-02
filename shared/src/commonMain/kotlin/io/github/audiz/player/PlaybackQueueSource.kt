package io.github.audiz.player

import io.github.audiz.models.FullTrackInfo

interface PlaybackQueueSource {
    fun getLoadedTracks(): List<FullTrackInfo>

    fun findLoadedTrack(trackId: String): FullTrackInfo? {
        val cleanTarget = trackId.removePrefix("local:")
        return getLoadedTracks().firstOrNull {
            it.id == trackId || it.realId == trackId ||
                it.id.removePrefix("local:") == cleanTarget ||
                it.realId?.removePrefix("local:") == cleanTarget
        }
    }

    fun findLoadedTrackIndex(trackId: String): Int {
        val cleanTarget = trackId.removePrefix("local:")
        return getLoadedTracks().indexOfFirst {
            it.id == trackId || it.realId == trackId ||
                it.id.removePrefix("local:") == cleanTarget ||
                it.realId?.removePrefix("local:") == cleanTarget
        }
    }

    fun getSearchTracks(): List<FullTrackInfo> = emptyList()

    fun canLoadMoreTracks(): Boolean = true

    /** Асинхронная дозагрузка следующей страницы плейлиста. Возвращает true, если загружены новые треки */
    suspend fun loadMoreTracks(): Boolean = false
}
