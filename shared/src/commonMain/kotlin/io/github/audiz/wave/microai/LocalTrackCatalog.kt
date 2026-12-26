package io.github.audiz.wave.microai

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.toPlaybackTrackInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveRanker

internal class LocalTrackCatalog(
    private val map: ArtistVectorMap,
    private val seedCatalog: SeedCatalog?,
    private val downloadedTracks: List<FullTrackInfo>,
    private val likes: List<LikedTrackEntry>,
    private val trackStats: TrackPlayStatsView,
    private val deadTrackIds: DeadTrackIdsStore? = null,
    private val personalPack: PersonalPack? = null,
    private val recentRemoteTracks: List<FullTrackInfo> = emptyList(),
) {
    private val personalPackIndicesBySlot: Map<Int, IntArray> by lazy {
        val pack = personalPack ?: return@lazy emptyMap()
        if (pack.basisEpoch != map.basisEpoch) return@lazy emptyMap()
        pack.groupTrackIndicesByArtistSlot(map)
    }

    private val recentRemoteBySlot: Map<Int, List<FullTrackInfo>> by lazy {
        if (recentRemoteTracks.isEmpty()) return@lazy emptyMap()
        val grouped = HashMap<Int, MutableList<FullTrackInfo>>()
        for (track in recentRemoteTracks) {
            val slot = map.resolveTrackSlots(track.artists, track.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                ?: continue
            grouped.getOrPut(slot) { ArrayList(2) }.add(track)
        }
        grouped
    }

    private val diskBySlot: Map<Int, List<FullTrackInfo>> by lazy {
        val grouped = HashMap<Int, MutableList<FullTrackInfo>>()
        for (track in downloadedTracks) {
            val slot = map.resolveTrackSlots(track.artists, track.artists.firstOrNull()?.name.orEmpty())?.primarySlot
                ?: continue
            grouped.getOrPut(slot) { ArrayList() }.add(track)
        }
        grouped
    }

    private val likesBySlot: Map<Int, List<LikedTrackEntry>> by lazy {
        val grouped = HashMap<Int, MutableList<LikedTrackEntry>>()
        for (entry in likes) {
            if (entry.sourceIds.isEmpty()) continue
            val slot = resolveArtistSlotForText(entry.artist)
            if (slot >= 0) {
                grouped.getOrPut(slot) { ArrayList() }.add(entry)
            }
        }
        grouped
    }

    private val softLikesBySlot: Map<Int, List<FullTrackInfo>> by lazy {
        val grouped = HashMap<Int, MutableList<FullTrackInfo>>()
        val seenIds = HashSet<String>()
        for (stat in trackStats.softLikedEntries(minCompletions = 1)) {
            if (stat.trackId.isBlank() || stat.trackId.startsWith("liked:")) continue
            val norm = normalizeCanonicalTrackId(stat.trackId)
            if (!seenIds.add(norm)) continue
            val track = stat.toFullTrackInfo()
            val slot = resolveArtistSlotForText(stat.artist, track.artists)
            if (slot >= 0) {
                grouped.getOrPut(slot) { ArrayList() }.add(track)
            }
        }
        grouped
    }

    private fun resolveArtistSlotForText(
        rawArtist: String,
        parsedArtists: List<io.github.audiz.models.FullArtistInfo> = emptyList(),
    ): Int {
        val wholeSlot = map.findSlotByName(rawArtist)
        if (wholeSlot >= 0) return wholeSlot
        return map.resolveTrackSlots(parsedArtists, rawArtist.substringBefore(","))?.primarySlot ?: -1
    }

    fun tracksForArtistSlot(
        artistSlot: Int,
        mode: OurWaveMode,
        preferYandex: Boolean,
        allowYandex: Boolean = true,
        allowYouTube: Boolean = true,
        allowFallbackSources: Boolean = false,
        maxTracks: Int = 10,
    ): List<FullTrackInfo> {
        if (artistSlot < 0 || artistSlot >= map.artistCount || maxTracks <= 0) return emptyList()
        val out = ArrayList<FullTrackInfo>(maxTracks)
        val seenIds = HashSet<String>(maxTracks * 2)
        val seenTaste = HashSet<String>(maxTracks * 2)
        val isDead: (String) -> Boolean = { id -> deadTrackIds?.isDead(id) == true }

        fun isAllowedSource(trackId: String): Boolean {
            if (trackId.isBlank() || trackId.startsWith("liked:")) return false
            if (trackId.startsWith("local:")) return true
            if (trackId.startsWith("yt:")) return allowYouTube
            if (trackId.startsWith("sc:")) return allowFallbackSources
            if (trackId.startsWith("dz:")) return allowFallbackSources && (allowYouTube || allowYandex)
            return allowYandex
        }

        fun addIfFresh(rawTrack: FullTrackInfo): Boolean {
            if (out.size >= maxTracks) return false
            if (!isAllowedSource(rawTrack.id)) return false
            if (isDead(rawTrack.id)) return false
            val backupId = rawTrack.realId
            val track = if (
                backupId != null &&
                !rawTrack.id.startsWith("local:") &&
                (!isAllowedSource(backupId) || isDead(backupId))
            ) {
                rawTrack.copy(realId = null)
            } else {
                rawTrack
            }
            val normId = normalizeCanonicalTrackId(track.id)
            if (normId.isBlank() || !seenIds.add(normId)) return false
            val key = OurWaveRanker.trackTasteKeys(track).firstOrNull() ?: normId
            if (!seenTaste.add(key)) return false
            out.add(track)
            return true
        }

        if (mode != OurWaveMode.DISCOVER) {
            for (t in diskBySlot[artistSlot].orEmpty()) {
                addIfFresh(t)
                if (out.size >= maxTracks) return out
            }
        }

        val pack = personalPack
        val packIndices = personalPackIndicesBySlot[artistSlot]
        if (pack != null && packIndices != null && packIndices.isNotEmpty()) {
            for (tIdx in packIndices) {
                val track = pack.buildPlayableTrack(
                    trackIndex = tIdx,
                    preferYandex = preferYandex,
                    allowYandex = allowYandex,
                    allowYouTube = allowYouTube,
                    isDeadTrackId = isDead,
                ) ?: continue
                addIfFresh(track)
                if (out.size >= maxTracks) return out
            }
        }

        if (mode != OurWaveMode.DISCOVER) {
            for (t in recentRemoteBySlot[artistSlot].orEmpty()) {
                addIfFresh(t)
                if (out.size >= maxTracks) return out
            }
            for (entry in likesBySlot[artistSlot].orEmpty()) {
                val playable = entry.toPlaybackTrackInfo(
                    allowYandex = allowYandex,
                    allowYouTube = allowYouTube,
                    allowFallbackSources = allowFallbackSources,
                    preferYandex = preferYandex,
                )
                addIfFresh(playable)
                if (out.size >= maxTracks) return out
            }
            for (t in softLikesBySlot[artistSlot].orEmpty()) {
                addIfFresh(t)
                if (out.size >= maxTracks) return out
            }
        }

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
