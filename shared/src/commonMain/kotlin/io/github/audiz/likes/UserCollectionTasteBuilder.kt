package io.github.audiz.likes

import io.github.audiz.models.FullTrackInfo
import kotlin.math.ln

internal object UserCollectionTasteBuilder {
    const val SOURCE_LIKED_ARTIST: Int = 1 shl 0
    const val SOURCE_LIKED_ALBUM: Int = 1 shl 1
    const val SOURCE_USER_PLAYLIST: Int = 1 shl 2
    const val SOURCE_YM_HISTORY: Int = 1 shl 3
    const val SOURCE_LOCAL_LIBRARY: Int = 1 shl 4

    private const val DUMP_PLAYLIST_TRACK_LIMIT = 500
    private const val MAX_PLAYLIST_FALLBACK_SEEDS = 30
    private const val MAX_TOTAL_FALLBACK_SEEDS = 50
    private const val SPARSE_LOCAL_FALLBACK_THRESHOLD = 10

    fun build(
        snapshot: UserCollectionSnapshot,
        cachedUserPlaylistTracks: List<List<FullTrackInfo>> = emptyList(),
        localFallbackTracks: List<FullTrackInfo> = emptyList(),
        likedTracksCount: Int = 0,
        nowMs: Long = 0L,
    ): UserCollectionTasteBundle {
        val dislikedNorms = HashSet<String>(snapshot.dislikedArtists.size * 2)
        val dislikedNames = LinkedHashSet<String>(snapshot.dislikedArtists.size)
        for (entry in snapshot.dislikedArtists) {
            val clean = entry.name.trim()
            val norm = normalizeTrackTastePart(clean)
            if (norm.isNotEmpty()) {
                dislikedNorms.add(norm)
                dislikedNames.add(clean)
            }
        }

        class ArtistAcc(
            val normKey: String,
            var displayName: String,
            var yandexArtistId: Long = 0L,
            var likedArtistWeight: Float = 0f,
            var albumWeightSum: Float = 0f,
            var primaryAlbumCount: Int = 0,
            var newestAlbumLikedAtMs: Long = 0L,
            var playlistTrackCount: Int = 0,
            var historyTrackCount: Int = 0,
            var localTrackCount: Int = 0,
            var isExplicitlyLiked: Boolean = false,
            var likedAtMs: Long = 0L,
            var sourceMask: Int = 0,
            val genres: LinkedHashSet<String> = LinkedHashSet(),
            val years: ArrayList<Int> = ArrayList(),
        )

        val byNorm = LinkedHashMap<String, ArtistAcc>(
            snapshot.likedArtists.size + snapshot.likedAlbums.size + 16,
        )
        val genreWeights = HashMap<String, Float>()

        fun getOrCreate(rawName: String, yandexArtistId: Long = 0L): ArtistAcc? {
            val clean = rawName.trim()
            val norm = normalizeTrackTastePart(clean)
            if (norm.isEmpty() || norm in dislikedNorms) return null
            val existing = byNorm[norm]
            if (existing != null) {
                if (existing.yandexArtistId <= 0L && yandexArtistId > 0L) {
                    existing.yandexArtistId = yandexArtistId
                }
                return existing
            }
            val created = ArtistAcc(normKey = norm, displayName = clean, yandexArtistId = yandexArtistId)
            byNorm[norm] = created
            return created
        }

        fun addGenre(rawGenre: String?, weight: Float, acc: ArtistAcc? = null) {
            val clean = rawGenre?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val normG = normalizeTrackTastePart(clean)
            if (normG.isEmpty()) return
            genreWeights[normG] = (genreWeights[normG] ?: 0f) + weight
            acc?.genres?.add(normG)
        }

        for (artist in snapshot.likedArtists) {
            val acc = getOrCreate(artist.name, artist.id) ?: continue
            val w = if (artist.likedAtMs > 0L && nowMs > 0L) {
                val ageDays = ((nowMs - artist.likedAtMs).coerceAtLeast(0L) / 86_400_000f)
                1.4f + 1.0f / (1f + ageDays / 90f)
            } else {
                1.8f
            }
            if (w > acc.likedArtistWeight) acc.likedArtistWeight = w
            if (artist.likedAtMs > acc.likedAtMs) acc.likedAtMs = artist.likedAtMs
            acc.isExplicitlyLiked = true
            acc.sourceMask = acc.sourceMask or SOURCE_LIKED_ARTIST
            for (g in artist.genres) {
                addGenre(g, 0.8f, acc)
            }
        }

        for (album in snapshot.likedAlbums) {
            if (album.isCompilation || album.artists.isEmpty()) continue
            val albumYear = album.year?.takeIf { it in 1900..2100 }
            for ((idx, artistRef) in album.artists.withIndex()) {
                val acc = getOrCreate(artistRef.name, artistRef.id) ?: continue
                if (idx == 0) {
                    acc.primaryAlbumCount++
                    if (album.likedAtMs > acc.newestAlbumLikedAtMs) {
                        acc.newestAlbumLikedAtMs = album.likedAtMs
                    }
                    acc.isExplicitlyLiked = true
                    addGenre(album.genre, 1.2f, acc)
                } else {
                    acc.albumWeightSum += 0.55f
                    addGenre(album.genre, 0.45f, acc)
                }
                if (album.likedAtMs > acc.likedAtMs) acc.likedAtMs = album.likedAtMs
                if (albumYear != null) acc.years.add(albumYear)
                acc.sourceMask = acc.sourceMask or SOURCE_LIKED_ALBUM
            }
        }

        val hasPrimaryOnlineSignals = likedTracksCount > 0 ||
            snapshot.likedArtists.isNotEmpty() ||
            snapshot.likedAlbums.isNotEmpty()

        val fallbackSeeds = ArrayList<FullTrackInfo>(MAX_TOTAL_FALLBACK_SEEDS)
        val seenSeedIds = HashSet<String>(MAX_TOTAL_FALLBACK_SEEDS * 2)
        val seenSeedArtists = HashMap<String, Int>()

        fun tryAddFallbackSeed(track: FullTrackInfo, maxPerArtist: Int, cap: Int) {
            if (fallbackSeeds.size >= cap) return
            val id = track.id.trim()
            if (id.isEmpty() || !seenSeedIds.add(id)) return
            val primaryArt = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
            if (primaryArt.isEmpty() || primaryArt in dislikedNorms) return
            val count = seenSeedArtists[primaryArt] ?: 0
            if (count >= maxPerArtist) return
            seenSeedArtists[primaryArt] = count + 1
            fallbackSeeds.add(track)
        }

        for (histEntry in snapshot.recentHistoryTracks) {
            val primaryRef = histEntry.artists.firstOrNull()
            val rawArtist = primaryRef?.name ?: histEntry.artist.substringBefore(",").trim()
            val acc = getOrCreate(rawArtist, primaryRef?.id ?: 0L)
            if (acc != null) {
                acc.historyTrackCount++
                acc.sourceMask = acc.sourceMask or SOURCE_YM_HISTORY
                addGenre(histEntry.genre, 0.4f, acc)
                histEntry.year?.takeIf { it in 1900..2100 }?.let(acc.years::add)
            }
            tryAddFallbackSeed(
                track = histEntry.toFullTrackInfo(),
                maxPerArtist = 2,
                cap = MAX_TOTAL_FALLBACK_SEEDS,
            )
        }

        var playlistSeedsAdded = 0
        for (playlistTracks in cachedUserPlaylistTracks) {
            if (playlistTracks.isEmpty()) continue
            if (playlistTracks.size > DUMP_PLAYLIST_TRACK_LIMIT && hasPrimaryOnlineSignals) continue
            val slice = if (playlistTracks.size > DUMP_PLAYLIST_TRACK_LIMIT) {
                playlistTracks.take(DUMP_PLAYLIST_TRACK_LIMIT)
            } else {
                playlistTracks
            }
            for (track in slice) {
                val primary = track.artists.firstOrNull() ?: continue
                val acc = getOrCreate(primary.name, primary.id) ?: continue
                acc.playlistTrackCount++
                acc.sourceMask = acc.sourceMask or SOURCE_USER_PLAYLIST
                val album = track.albums.firstOrNull()
                addGenre(album?.genre, 0.35f, acc)
                album?.year?.takeIf { it in 1900..2100 }?.let(acc.years::add)
                if (track.available && playlistSeedsAdded < MAX_PLAYLIST_FALLBACK_SEEDS) {
                    val before = fallbackSeeds.size
                    tryAddFallbackSeed(track = track, maxPerArtist = 2, cap = MAX_TOTAL_FALLBACK_SEEDS)
                    if (fallbackSeeds.size > before) playlistSeedsAdded++
                }
            }
        }

        val explicitOnlineCount = likedTracksCount + snapshot.likedArtists.size + snapshot.likedAlbums.size
        if (explicitOnlineCount < SPARSE_LOCAL_FALLBACK_THRESHOLD && localFallbackTracks.isNotEmpty()) {
            for (track in localFallbackTracks) {
                val primary = track.artists.firstOrNull() ?: continue
                val acc = getOrCreate(primary.name, primary.id) ?: continue
                acc.localTrackCount++
                acc.sourceMask = acc.sourceMask or SOURCE_LOCAL_LIBRARY
                val album = track.albums.firstOrNull()
                addGenre(album?.genre, 0.25f, acc)
                album?.year?.takeIf { it in 1900..2100 }?.let(acc.years::add)
            }
        }

        if (byNorm.isEmpty() && fallbackSeeds.isEmpty() && dislikedNames.isEmpty()) {
            return UserCollectionTasteBundle.EMPTY
        }

        val signals = ArrayList<CollectionArtistSignal>(byNorm.size)
        val byNormOut = HashMap<String, CollectionArtistSignal>(byNorm.size * 2)
        val protectedKeys = HashSet<String>()
        val ymIdByNorm = HashMap<String, Long>(byNorm.size)

        for (acc in byNorm.values) {
            val primaryAlbumW = if (acc.primaryAlbumCount > 0) {
                val freshBoost = if (acc.newestAlbumLikedAtMs > 0L && nowMs > 0L) {
                    val ageDays = ((nowMs - acc.newestAlbumLikedAtMs).coerceAtLeast(0L) / 86_400_000f)
                    0.25f / (1f + ageDays / 90f)
                } else {
                    0f
                }
                minOf(3.2f, 1.2f + 0.55f * ln(acc.primaryAlbumCount.toDouble()).toFloat() + freshBoost)
            } else {
                0f
            }
            val totalAlbumW = minOf(3.2f, primaryAlbumW + minOf(1.1f, acc.albumWeightSum))
            val explicitCore = if (acc.likedArtistWeight > 0f && totalAlbumW > 0f) {
                maxOf(acc.likedArtistWeight, totalAlbumW) + minOf(acc.likedArtistWeight, totalAlbumW) * 0.35f
            } else {
                maxOf(acc.likedArtistWeight, totalAlbumW)
            }
            val playlistW = if (acc.playlistTrackCount > 0) {
                minOf(1.8f, 0.5f * ln(1.0 + acc.playlistTrackCount.toDouble()).toFloat())
            } else {
                0f
            }
            val historyW = if (acc.historyTrackCount > 0) {
                minOf(1.2f, 0.45f * ln(1.0 + acc.historyTrackCount.toDouble()).toFloat())
            } else {
                0f
            }
            val localW = if (acc.localTrackCount > 0) {
                minOf(1.0f, 0.35f * ln(1.0 + acc.localTrackCount.toDouble()).toFloat())
            } else {
                0f
            }
            val softSupplement = minOf(2.2f, playlistW + historyW + localW)
            val totalWeight = (explicitCore + softSupplement).coerceAtMost(4.5f)
            if (totalWeight <= 0f) continue

            val medianYear = if (acc.years.isNotEmpty()) {
                acc.years.sort()
                acc.years[acc.years.size / 2]
            } else {
                null
            }
            val signal = CollectionArtistSignal(
                normKey = acc.normKey,
                displayName = acc.displayName,
                yandexArtistId = acc.yandexArtistId,
                weight = totalWeight,
                isExplicitlyLiked = acc.isExplicitlyLiked,
                likedAtMs = acc.likedAtMs,
                genres = acc.genres.toList(),
                representativeYear = medianYear,
                sourceMask = acc.sourceMask,
            )
            signals.add(signal)
            byNormOut[acc.normKey] = signal
            if (acc.isExplicitlyLiked) protectedKeys.add(acc.normKey)
            if (acc.yandexArtistId > 0L) ymIdByNorm[acc.normKey] = acc.yandexArtistId
        }

        signals.sortWith(
            compareByDescending<CollectionArtistSignal> { it.weight }
                .thenByDescending { it.likedAtMs }
                .thenBy { it.displayName.lowercase() },
        )

        return UserCollectionTasteBundle(
            artistSignals = signals,
            artistSignalByNorm = byNormOut,
            protectedArtistKeys = protectedKeys,
            yandexArtistIdByNorm = ymIdByNorm,
            genreWeights = genreWeights,
            fallbackSeedTracks = fallbackSeeds,
            dislikedArtistNames = dislikedNames,
        )
    }
}
