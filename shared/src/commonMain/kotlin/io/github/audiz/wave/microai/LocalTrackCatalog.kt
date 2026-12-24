package io.github.audiz.wave.microai

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker

/**
 * 3-layer local track catalog (deduplicated top-down, filtered against `dead_track_ids`):
 *   1. Downloaded tracks on disk (+ future `personal_pack.bin`)
 *   2. Personal cache (`liked_tracks.json` + `track_play_stats.json`)
 *   3. Bundled/OTA `seed_catalog.bin` (40k–80k verified dual-ID tracks aligned to `ArtistVectorMap`)
 */
internal class LocalTrackCatalog(
    private val map: ArtistVectorMap,
    private val seedCatalog: SeedCatalog?,
    private val downloadedTracks: List<FullTrackInfo>,
    private val likes: List<LikedTrackEntry>,
    private val trackStats: TrackPlayStatsView,
    private val deadTrackIds: DeadTrackIdsStore? = null,
) {
    private val diskBySlot: Map<Int, List<FullTrackInfo>> by lazy {
        val grouped = HashMap<Int, MutableList<FullTrackInfo>>()
        for (track in downloadedTracks) {
            val slot = map.resolveTrackSlots(track.artists, track.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                ?: continue
            grouped.getOrPut(slot) { ArrayList() }.add(track)
        }
        grouped
    }

    private val personalCacheBySlot: Map<Int, List<FullTrackInfo>> by lazy {
        val grouped = HashMap<Int, MutableList<FullTrackInfo>>()
        val seenIds = HashSet<String>()
        for (entry in likes) {
            val playable = entry.toPlaybackTrackInfo()
            if (playable.id.startsWith("liked:")) continue
            val norm = normalizeCanonicalTrackId(playable.id)
            if (!seenIds.add(norm)) continue
            val slot = map.resolveTrackSlots(playable.artists, entry.artist.substringBefore(","))?.primarySlot
                ?: continue
            grouped.getOrPut(slot) { ArrayList() }.add(playable)
        }
        for (stat in trackStats.softLikedEntries(minCompletions = 1)) {
            if (stat.trackId.isBlank() || stat.trackId.startsWith("liked:")) continue
            val norm = normalizeCanonicalTrackId(stat.trackId)
            if (!seenIds.add(norm)) continue
            val track = stat.toFullTrackInfo()
            val slot = map.resolveTrackSlots(track.artists, stat.artist.substringBefore(","))?.primarySlot
                ?: continue
            grouped.getOrPut(slot) { ArrayList() }.add(track)
        }
        grouped
    }

    fun tracksForArtistSlot(
        artistSlot: Int,
        mode: OurWaveMode,
        preferYandex: Boolean,
        allowYandex: Boolean = true,
        allowYouTube: Boolean = true,
        maxTracks: Int = 10,
    ): List<FullTrackInfo> {
        if (artistSlot < 0 || artistSlot >= map.artistCount || maxTracks <= 0) return emptyList()
        val out = ArrayList<FullTrackInfo>(maxTracks)
        val seenIds = HashSet<String>(maxTracks * 2)
        val seenTaste = HashSet<String>(maxTracks * 2)
        val isDead: (String) -> Boolean = { id -> deadTrackIds?.isDead(id) == true }

        fun isAllowedSource(trackId: String): Boolean {
            if (trackId.startsWith("local:")) return true
            if (trackId.startsWith("yt:")) return allowYouTube
            if (trackId.startsWith("sc:") || trackId.startsWith("dz:")) return true
            return allowYandex
        }

        fun addIfFresh(track: FullTrackInfo): Boolean {
            if (out.size >= maxTracks) return false
            if (!isAllowedSource(track.id)) return false
            if (isDead(track.id)) return false
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isBlank() || !seenIds.add(normId)) return false
            val key = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
            if (!seenTaste.add(key)) return false
            out.add(track)
            return true
        }

        // Layer 1 & Layer 2 are skipped in DISCOVER so fresh seed_catalog discoveries take priority.
        if (mode != OurWaveMode.DISCOVER) {
            for (t in diskBySlot[artistSlot].orEmpty()) {
                addIfFresh(t)
                if (out.size >= maxTracks) return out
            }
            for (t in personalCacheBySlot[artistSlot].orEmpty()) {
                addIfFresh(t)
                if (out.size >= maxTracks) return out
            }
        }

        // Layer 3: bundled/OTA seed_catalog.bin (O(1) CSR lookup with dual-ID failover).
        val catalog = seedCatalog
        if (catalog != null && catalog.basisEpoch == map.basisEpoch && catalog.artistCount == map.artistCount) {
            val seedTracks = catalog.playableTracksForSlot(
                artistSlot = artistSlot,
                map = map,
                preferYandex = preferYandex,
                allowYandex = allowYandex,
                allowYouTube = allowYouTube,
                isDeadTrackId = isDead,
            )
            for (t in seedTracks) {
                addIfFresh(t)
                if (out.size >= maxTracks) return out
            }
        }
        return out
    }
}
