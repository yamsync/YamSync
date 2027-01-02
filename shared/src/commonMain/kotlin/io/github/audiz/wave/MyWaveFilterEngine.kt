package io.github.audiz.wave

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedArtistEntry
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.CustomMediaSource
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.microai.ArtistVectorMap

data class MyWavePlaylistOption(
    val key: String,
    val title: String,
    val trackCount: Int,
    val isLocal: Boolean,
)

data class MyWaveDiskSourceOption(
    val id: String,
    val title: String,
    val trackCount: Int,
)

data class MyWaveGenreOption(
    val familyId: Int?,
    val rawGenreKey: String?,
    val title: String,
    val trackCount: Int,
)

data class MyWaveArtistOption(
    val normKey: String,
    val displayName: String,
    val trackCount: Int,
    val isLikedArtist: Boolean,
)

data class MyWaveConfiguratorPreview(
    val isLoading: Boolean = false,
    val likedTracksTotal: Int = 0,
    val likedArtistsTotal: Int = 0,
    val playlistsTotal: Int = 0,
    val diskTracksTotal: Int = 0,
    val playlistOptions: List<MyWavePlaylistOption> = emptyList(),
    val diskSourceOptions: List<MyWaveDiskSourceOption> = emptyList(),
    val genreOptions: List<MyWaveGenreOption> = emptyList(),
    val artistOptions: List<MyWaveArtistOption> = emptyList(),
    val matchedTrackCount: Int = 0,
    val matchedArtistCount: Int = 0,
    val onlineCatalogArtistsCount: Int = 0,
) {
    val hasPlayablePool: Boolean
        get() = matchedTrackCount > 0 || onlineCatalogArtistsCount > 0
}

internal object MyWaveFilterEngine {

    private data class LikedArtistMatcher(
        val normNames: Set<String>,
        val ymIds: Set<Long>,
    ) {
        fun matchesTrack(track: FullTrackInfo): Boolean {
            if (normNames.isEmpty() && ymIds.isEmpty()) return false
            for (artist in track.artists) {
                if (artist.id > 0L && artist.id in ymIds) return true
                val norm = normalizeTrackTastePart(artist.name)
                if (norm.isNotEmpty() && norm in normNames) return true
            }
            return false
        }
    }

    private fun buildLikedArtistMatcher(likedArtists: List<LikedArtistEntry>): LikedArtistMatcher {
        if (likedArtists.isEmpty()) return LikedArtistMatcher(emptySet(), emptySet())
        val names = HashSet<String>(likedArtists.size * 2)
        val ids = HashSet<Long>(likedArtists.size * 2)
        for (entry in likedArtists) {
            if (entry.id > 0L) ids.add(entry.id)
            val norm = normalizeTrackTastePart(entry.name)
            if (norm.isNotEmpty()) names.add(norm)
        }
        return LikedArtistMatcher(names, ids)
    }

    private fun matchesDiskSource(
        prov: LibraryTrackProvenance,
        selectedDiskSourceIds: Set<String>,
    ): Boolean {
        val isOnDisk = prov.inDownloaded || prov.customSourceIds.isNotEmpty()
        if (!isOnDisk) return false
        if (selectedDiskSourceIds.isEmpty()) return true
        if (MyWaveConfig.DOWNLOADED_DISK_SOURCE_ID in selectedDiskSourceIds && prov.inDownloaded) return true
        return prov.customSourceIds.any { it in selectedDiskSourceIds }
    }

    private fun matchesSources(
        track: FullTrackInfo,
        prov: LibraryTrackProvenance,
        config: MyWaveConfig,
        likedArtistMatcher: LikedArtistMatcher,
    ): Boolean {
        if (config.includeLikedTracks && prov.inLikedTracks) return true
        if (config.includeLikedArtists && likedArtistMatcher.matchesTrack(track)) {
            when (config.likedArtistsMode) {
                MyWaveLikedArtistsMode.ALL_TRACKS -> return true
                MyWaveLikedArtistsMode.LIKED_ONLY -> if (prov.inLikedTracks) return true
            }
        }
        if (config.includePlaylists && prov.playlistKeys.isNotEmpty()) {
            if (config.selectedPlaylistKeys.isEmpty() || prov.playlistKeys.any { it in config.selectedPlaylistKeys }) {
                return true
            }
        }
        if (config.includeDisk && matchesDiskSource(prov, config.selectedDiskSourceIds)) {
            return true
        }
        return false
    }

    fun resolveTrackFamilyId(track: FullTrackInfo, vectorMap: ArtistVectorMap?): Int {
        if (vectorMap != null) {
            val rawArtist = track.artists.firstOrNull()?.name.orEmpty()
            val slot = vectorMap.resolveTrackSlots(track.artists, rawArtist)?.primarySlot ?: -1
            if (slot >= 0) {
                val fam = vectorMap.familyId(slot)
                if (fam > 0) return fam
            }
        }
        val rawGenre = track.albums.firstOrNull()?.genre.orEmpty()
        return inferFamilyFromRawGenre(rawGenre)
    }

    fun resolveArtistFamilyId(entry: LikedArtistEntry, vectorMap: ArtistVectorMap?): Int {
        if (vectorMap != null) {
            val slot = if (entry.id > 0L) {
                vectorMap.findSlotByYmId(entry.id).takeIf { it >= 0 } ?: vectorMap.findSlotByName(entry.name)
            } else {
                vectorMap.findSlotByName(entry.name)
            }
            if (slot >= 0) {
                val fam = vectorMap.familyId(slot)
                if (fam > 0) return fam
            }
        }
        for (g in entry.genres) {
            val inferred = inferFamilyFromRawGenre(g)
            if (inferred > 0) return inferred
        }
        return 0
    }

    fun matchesGenreFilter(
        track: FullTrackInfo,
        config: MyWaveConfig,
        vectorMap: ArtistVectorMap?,
    ): Boolean {
        if (config.selectedGenreFamilies.isEmpty() && config.selectedRawGenres.isEmpty()) return true
        val fam = resolveTrackFamilyId(track, vectorMap)
        if (fam > 0 && fam in config.selectedGenreFamilies) return true
        if (config.selectedRawGenres.isNotEmpty()) {
            val rawGenre = track.albums.firstOrNull()?.genre?.let(::normalizeTrackTastePart).orEmpty()
            if (rawGenre.isNotEmpty() && rawGenre in config.selectedRawGenres) return true
        }
        return false
    }

    fun matchesArtistFilter(
        track: FullTrackInfo,
        config: MyWaveConfig,
    ): Boolean {
        if (config.artistFilterMode == MyWaveArtistFilterMode.ALL || config.selectedArtistKeys.isEmpty()) {
            return true
        }
        val trackArtistKeys = track.artists.mapNotNull { a ->
            normalizeTrackTastePart(a.name).takeIf { it.isNotEmpty() }
        }
        return when (config.artistFilterMode) {
            MyWaveArtistFilterMode.ALL -> true
            MyWaveArtistFilterMode.INCLUDE_ONLY -> trackArtistKeys.any { it in config.selectedArtistKeys }
            MyWaveArtistFilterMode.EXCLUDE -> trackArtistKeys.none { it in config.selectedArtistKeys }
        }
    }

    fun filterLibraryTracks(
        snapshot: UserLibrarySnapshot,
        config: MyWaveConfig,
        likedArtists: List<LikedArtistEntry>,
        vectorMap: ArtistVectorMap?,
    ): List<FullTrackInfo> {
        val safe = config.sanitized()
        val hasProvenance = snapshot.provenanceByTrackId.isNotEmpty()
        val likedMatcher = buildLikedArtistMatcher(likedArtists)
        val out = ArrayList<FullTrackInfo>(snapshot.tracks.size)
        for (track in snapshot.tracks) {
            val normId = normalizeCanonicalTrackId(track.id)
            val prov = if (hasProvenance) {
                snapshot.provenanceByTrackId[normId] ?: LibraryTrackProvenance()
            } else {
                LibraryTrackProvenance(inDownloaded = true, inLikedTracks = true)
            }
            if (hasProvenance && !matchesSources(track, prov, safe, likedMatcher)) continue
            if (!matchesGenreFilter(track, safe, vectorMap)) continue
            if (!matchesArtistFilter(track, safe)) continue
            out.add(track)
        }
        return out
    }

    fun filterEligibleLikedArtistsForCatalog(
        likedArtists: List<LikedArtistEntry>,
        config: MyWaveConfig,
        hiddenArtists: Set<String>,
        vectorMap: ArtistVectorMap?,
    ): List<LikedArtistEntry> {
        val safe = config.sanitized()
        if (!safe.needsOnlineArtistCatalog || likedArtists.isEmpty()) return emptyList()
        val hiddenNorm = hiddenArtists.mapTo(HashSet(hiddenArtists.size * 2), ::normalizeTrackTastePart)
        return likedArtists.filter { entry ->
            if (!entry.available || entry.name.isBlank()) return@filter false
            val norm = normalizeTrackTastePart(entry.name)
            if (norm.isEmpty() || norm in hiddenNorm) return@filter false
            if (safe.selectedGenreFamilies.isNotEmpty() || safe.selectedRawGenres.isNotEmpty()) {
                val fam = resolveArtistFamilyId(entry, vectorMap)
                val famOk = fam > 0 && fam in safe.selectedGenreFamilies
                val rawOk = safe.selectedRawGenres.isNotEmpty() && entry.genres.any {
                    normalizeTrackTastePart(it) in safe.selectedRawGenres
                }
                if (!famOk && !rawOk) return@filter false
            }
            when (safe.artistFilterMode) {
                MyWaveArtistFilterMode.ALL -> true
                MyWaveArtistFilterMode.INCLUDE_ONLY -> norm in safe.selectedArtistKeys
                MyWaveArtistFilterMode.EXCLUDE -> norm !in safe.selectedArtistKeys
            }
        }
    }

    fun rotationScoreOffset(
        track: FullTrackInfo,
        rotationMode: MyWaveRotationMode,
        statsView: TrackPlayStatsView,
        lastPlayedAtByTasteKey: Map<String, Long>,
        nowMs: Long,
    ): Float {
        if (rotationMode == MyWaveRotationMode.BALANCED) return 0f
        val keys = OurWaveRanker.trackTasteKeys(track)
        val stat = statsView.find(keys)
        var lastPlayed = stat?.lastPlayedAt ?: 0L
        if (lastPlayed <= 0L && lastPlayedAtByTasteKey.isNotEmpty()) {
            for (k in keys) {
                val ts = lastPlayedAtByTasteKey[k] ?: 0L
                if (ts > lastPlayed) lastPlayed = ts
            }
        }
        return when (rotationMode) {
            MyWaveRotationMode.BALANCED -> 0f
            MyWaveRotationMode.FORGOTTEN -> {
                val playCount = stat?.playCount ?: 0
                val skipCount = stat?.skipCount ?: 0
                val completedCount = stat?.completedCount ?: 0
                if (skipCount >= 2 && completedCount == 0) return -0.80f
                if (playCount == 0 && lastPlayed <= 0L) return 1.15f
                val daysAgo = if (lastPlayed > 0L && nowMs > lastPlayed) {
                    (nowMs - lastPlayed) / 86_400_000.0
                } else {
                    999.0
                }
                val recentPlays = stat?.effectiveRecentPlays(nowMs) ?: 0f
                when {
                    daysAgo >= 30.0 -> 1.00f
                    daysAgo >= 14.0 -> 0.60f
                    daysAgo < 3.0 || recentPlays >= 1.5f -> -1.10f
                    daysAgo < 7.0 -> -0.45f
                    else -> 0.10f
                }
            }
            MyWaveRotationMode.FAVORITES -> {
                val completed = stat?.completedCount ?: 0
                val skips = stat?.skipCount ?: 0
                when {
                    completed >= 2 && completed > skips ->
                        (0.45f + 0.12f * minOf(completed, 8)).coerceAtMost(1.40f)
                    completed == 1 && skips == 0 -> 0.25f
                    skips >= 2 && completed == 0 -> -0.75f
                    else -> -0.35f
                }
            }
        }
    }

    fun buildConfiguratorPreview(
        snapshot: UserLibrarySnapshot,
        config: MyWaveConfig,
        likedArtists: List<LikedArtistEntry>,
        localPlaylists: List<LocalPlaylist>,
        userPlaylists: List<PlaylistInfo>,
        customSources: List<CustomMediaSource>,
        hiddenArtists: Set<String>,
        vectorMap: ArtistVectorMap?,
        hasOnlineCatalog: Boolean,
    ): MyWaveConfiguratorPreview {
        val safe = config.sanitized()
        val likedMatcher = buildLikedArtistMatcher(likedArtists)
        val hasProvenance = snapshot.provenanceByTrackId.isNotEmpty()

        var likedTracksTotal = 0
        var diskTracksTotal = 0
        var downloadedCount = 0
        val customSourceCounts = HashMap<String, Int>(customSources.size * 2)
        val playlistTrackCounts = HashMap<String, Int>()

        val sourceMatchedTracks = ArrayList<FullTrackInfo>(snapshot.tracks.size)
        for (track in snapshot.tracks) {
            val normId = normalizeCanonicalTrackId(track.id)
            val prov = if (hasProvenance) {
                snapshot.provenanceByTrackId[normId] ?: LibraryTrackProvenance()
            } else {
                LibraryTrackProvenance(inDownloaded = true, inLikedTracks = true)
            }
            if (prov.inLikedTracks) likedTracksTotal++
            if (prov.inDownloaded) {
                downloadedCount++
                diskTracksTotal++
            } else if (prov.customSourceIds.isNotEmpty()) {
                diskTracksTotal++
            }
            for (srcId in prov.customSourceIds) {
                customSourceCounts[srcId] = (customSourceCounts[srcId] ?: 0) + 1
            }
            for (pk in prov.playlistKeys) {
                playlistTrackCounts[pk] = (playlistTrackCounts[pk] ?: 0) + 1
            }
            if (!hasProvenance || matchesSources(track, prov, safe, likedMatcher)) {
                sourceMatchedTracks.add(track)
            }
        }

        val familyCounts = HashMap<Int, Int>()
        val rawGenreCounts = HashMap<String, Pair<String, Int>>()
        for (track in sourceMatchedTracks) {
            val fam = resolveTrackFamilyId(track, vectorMap)
            if (fam > 0) {
                familyCounts[fam] = (familyCounts[fam] ?: 0) + 1
            } else {
                val raw = track.albums.firstOrNull()?.genre?.trim().orEmpty()
                val key = normalizeTrackTastePart(raw)
                if (key.isNotEmpty()) {
                    val prev = rawGenreCounts[key]
                    rawGenreCounts[key] = (prev?.first ?: raw) to ((prev?.second ?: 0) + 1)
                }
            }
        }
        if (safe.needsOnlineArtistCatalog) {
            for (entry in likedArtists) {
                if (!entry.available || entry.name.isBlank()) continue
                val fam = resolveArtistFamilyId(entry, vectorMap)
                if (fam > 0 && fam !in familyCounts) {
                    familyCounts[fam] = 0
                }
            }
        }

        val genreOptions = buildList {
            familyCounts.entries
                .sortedWith(compareByDescending<Map.Entry<Int, Int>> { it.value }.thenBy { myWaveFamilyTitle(it.key) })
                .forEach { (fam, cnt) ->
                    add(MyWaveGenreOption(familyId = fam, rawGenreKey = null, title = myWaveFamilyTitle(fam), trackCount = cnt))
                }
            rawGenreCounts.entries
                .filter { it.value.second >= 2 }
                .sortedByDescending { it.value.second }
                .take(8)
                .forEach { (key, pair) ->
                    add(MyWaveGenreOption(familyId = null, rawGenreKey = key, title = pair.first, trackCount = pair.second))
                }
        }

        val genreMatchedTracks = if (safe.selectedGenreFamilies.isEmpty() && safe.selectedRawGenres.isEmpty()) {
            sourceMatchedTracks
        } else {
            sourceMatchedTracks.filter { matchesGenreFilter(it, safe, vectorMap) }
        }

        val artistCounts = HashMap<String, Pair<String, Int>>()
        for (track in genreMatchedTracks) {
            val rawName = track.artists.firstOrNull()?.name?.trim().orEmpty()
            val norm = normalizeTrackTastePart(rawName)
            if (norm.isNotEmpty()) {
                val prev = artistCounts[norm]
                artistCounts[norm] = (prev?.first ?: rawName) to ((prev?.second ?: 0) + 1)
            }
        }
        if (safe.includeLikedArtists) {
            for (entry in likedArtists) {
                if (!entry.available || entry.name.isBlank()) continue
                val norm = normalizeTrackTastePart(entry.name)
                if (norm.isEmpty()) continue
                if (safe.selectedGenreFamilies.isNotEmpty() || safe.selectedRawGenres.isNotEmpty()) {
                    val fam = resolveArtistFamilyId(entry, vectorMap)
                    val famOk = fam > 0 && fam in safe.selectedGenreFamilies
                    val rawOk = safe.selectedRawGenres.isNotEmpty() && entry.genres.any {
                        normalizeTrackTastePart(it) in safe.selectedRawGenres
                    }
                    if (!famOk && !rawOk) continue
                }
                if (norm !in artistCounts) {
                    artistCounts[norm] = entry.name.trim() to 0
                }
            }
        }
        // Keep already-selected artist keys visible so users can uncheck them even after changing filters.
        for (selKey in safe.selectedArtistKeys) {
            if (selKey !in artistCounts) {
                artistCounts[selKey] = selKey to 0
            }
        }

        val artistOptions = artistCounts.entries
            .map { (norm, pair) ->
                MyWaveArtistOption(
                    normKey = norm,
                    displayName = pair.first,
                    trackCount = pair.second,
                    isLikedArtist = norm in likedMatcher.normNames,
                )
            }
            .sortedWith(
                compareByDescending<MyWaveArtistOption> { it.normKey in safe.selectedArtistKeys }
                    .thenByDescending { it.trackCount }
                    .thenByDescending { it.isLikedArtist }
                    .thenBy { it.displayName.lowercase() },
            )

        val finalMatchedTracks = genreMatchedTracks.filter { matchesArtistFilter(it, safe) }
        val finalMatchedArtists = HashSet<String>(finalMatchedTracks.size)
        for (track in finalMatchedTracks) {
            val norm = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            if (norm.isNotEmpty()) finalMatchedArtists.add(norm)
        }

        val onlineCatalogArtists = if (hasOnlineCatalog && safe.needsOnlineArtistCatalog) {
            filterEligibleLikedArtistsForCatalog(likedArtists, safe, hiddenArtists, vectorMap)
        } else {
            emptyList()
        }
        for (entry in onlineCatalogArtists) {
            val norm = normalizeTrackTastePart(entry.name)
            if (norm.isNotEmpty()) finalMatchedArtists.add(norm)
        }

        val playlistOptions = buildList {
            for (pl in userPlaylists) {
                val cacheKey = UserLibraryPoolCollector.userPlaylistCacheKey(pl)
                if (cacheKey.isBlank() || cacheKey.equals("history", ignoreCase = true)) continue
                if (pl.kind == UserLibraryPoolCollector.YANDEX_LIKES_PLAYLIST_KIND) continue
                val key = UserLibraryPoolCollector.remotePlaylistSourceKey(cacheKey)
                val cnt = playlistTrackCounts[key] ?: pl.trackCount
                add(MyWavePlaylistOption(key = key, title = pl.title, trackCount = cnt, isLocal = false))
            }
            for (lp in localPlaylists) {
                if (lp.sourceKey.equals("history", ignoreCase = true)) continue
                val key = UserLibraryPoolCollector.localPlaylistSourceKey(lp.id)
                val cnt = playlistTrackCounts[key] ?: lp.trackPaths.size
                add(MyWavePlaylistOption(key = key, title = lp.title, trackCount = cnt, isLocal = true))
            }
        }

        val diskSourceOptions = buildList {
            if (downloadedCount > 0 || customSources.isNotEmpty()) {
                add(
                    MyWaveDiskSourceOption(
                        id = MyWaveConfig.DOWNLOADED_DISK_SOURCE_ID,
                        title = "Загруженные треки",
                        trackCount = downloadedCount,
                    ),
                )
            }
            for (src in customSources) {
                add(
                    MyWaveDiskSourceOption(
                        id = src.id,
                        title = src.name,
                        trackCount = customSourceCounts[src.id] ?: src.trackCount,
                    ),
                )
            }
        }

        return MyWaveConfiguratorPreview(
            isLoading = false,
            likedTracksTotal = likedTracksTotal,
            likedArtistsTotal = likedArtists.count { it.available && it.name.isNotBlank() },
            playlistsTotal = playlistOptions.size,
            diskTracksTotal = diskTracksTotal,
            playlistOptions = playlistOptions,
            diskSourceOptions = diskSourceOptions,
            genreOptions = genreOptions,
            artistOptions = artistOptions,
            matchedTrackCount = finalMatchedTracks.size,
            matchedArtistCount = finalMatchedArtists.size,
            onlineCatalogArtistsCount = onlineCatalogArtists.size,
        )
    }

    private fun inferFamilyFromRawGenre(rawGenre: String): Int {
        val g = rawGenre.trim().lowercase()
        if (g.isEmpty()) return 0
        return when {
            "metal" in g || "goth" in g || "метал" in g -> 5
            "newage" in g || "new age" in g || "ambient" in g || "meditat" in g || "relax" in g || "chill" in g -> 7
            "electr" in g || "synth" in g || "techno" in g || "house" in g || "trance" in g ||
                "dnb" in g || "drum" in g || "edm" in g || "dance" in g || "dubstep" in g || "phonk" in g -> 1
            "hip" in g || "rap" in g || "рэп" in g || "хип" in g -> 3
            "rock" in g || "punk" in g || "indie" in g || "alt" in g || "grunge" in g || "рок" in g -> 4
            "classic" in g || "folk" in g || "neoclass" in g || "классик" in g || "фолк" in g -> 6
            "jazz" in g || "blues" in g || "soul" in g || "funk" in g || "джаз" in g || "блюз" in g -> 8
            "latin" in g || "reggae" in g || "ska" in g -> 9
            "country" in g || "acoustic" in g || "bard" in g || "автор" in g -> 10
            "soundtrack" in g || "ost" in g || "score" in g || "саундтрек" in g -> 12
            "pop" in g || "поп" in g || "shanson" in g || "шансон" in g || "estrada" in g || "эстрад" in g -> 2
            else -> 0
        }
    }
}
