package io.github.audiz.wave

import io.github.audiz.DispatcherIO
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.util.AppLogger
import io.github.audiz.wave.microai.ArtistCatalogGateway
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.remote.RemoteWaveCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

internal class RemoteTrackMetadataEnricher(
    private val catalogGateway: ArtistCatalogGateway,
    private val deadTrackIdsStore: DeadTrackIdsStore? = null,
) {
    suspend fun enrich(
        rawTracks: List<FullTrackInfo>,
        allowYandex: Boolean,
        allowYouTube: Boolean,
    ): List<FullTrackInfo> {
        if (rawTracks.isEmpty() || !allowYandex) return rawTracks
        val ymIds = ArrayList<String>(rawTracks.size)
        for (track in rawTracks) {
            val ymId = RemoteWaveCoordinator.parseYandexTrackId(track.id) ?: continue
            ymIds.add(ymId.toString())
        }
        if (ymIds.isEmpty()) return rawTracks

        val details = try {
            withContext(DispatcherIO) {
                catalogGateway.fetchYandexTracksDetails(ymIds.distinct())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Не удалось обогатить метаданные пачки (${ymIds.size} шт): ${e.message}")
            return rawTracks
        }
        if (details.isEmpty()) return rawTracks

        val detailsByNumericId = HashMap<String, FullTrackInfo>(details.size * 2)
        for (item in details) {
            val num = item.id.substringBefore(':').trim()
            if (num.isNotEmpty()) detailsByNumericId[num] = item
        }

        val enriched = ArrayList<FullTrackInfo>(rawTracks.size)
        for (raw in rawTracks) {
            val ymId = RemoteWaveCoordinator.parseYandexTrackId(raw.id)?.toString()
            if (ymId == null) {
                enriched.add(raw)
                continue
            }
            val detail = detailsByNumericId[ymId]
            if (detail != null && detail.available) {
                val backup = raw.realId?.takeIf { allowYouTube && it.startsWith("yt:") }
                val mergedAlbums = if (detail.albums.isNotEmpty()) {
                    val primary = detail.albums.first()
                    val fallbackAlb = raw.albums.firstOrNull()
                    val mergedPrimary = primary.copy(
                        year = primary.year ?: fallbackAlb?.year,
                        genre = primary.genre?.takeIf { it.isNotBlank() } ?: fallbackAlb?.genre,
                    )
                    listOf(mergedPrimary) + detail.albums.drop(1)
                } else {
                    raw.albums
                }
                enriched.add(
                    detail.copy(
                        realId = backup ?: detail.realId,
                        albums = mergedAlbums,
                        durationMs = detail.durationMs.takeIf { it > 0L } ?: raw.durationMs,
                    )
                )
            } else {
                // Region-locked or removed on Yandex: mark dead and fall back to YouTube backup if enabled.
                deadTrackIdsStore?.markDead(ymId, reason = "region_unavailable")
                val ytBackup = raw.realId?.takeIf { allowYouTube && it.startsWith("yt:") }
                if (ytBackup != null) {
                    enriched.add(raw.copy(id = ytBackup, realId = null))
                }
            }
        }
        return enriched
    }

    companion object {
        private const val TAG = "OurWaveRemote"
    }
}
