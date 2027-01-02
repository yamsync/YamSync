package io.github.audiz.wave

import io.github.audiz.likes.normalizeTrackTastePart
import kotlinx.serialization.Serializable

@Serializable
enum class MyWaveLikedArtistsMode(val key: String, val title: String) {
    ALL_TRACKS("all_tracks", "Все треки артистов"),
    LIKED_ONLY("liked_only", "Только лайкнутые"),
}

@Serializable
enum class MyWaveArtistFilterMode(val key: String, val title: String) {
    ALL("all", "Все"),
    INCLUDE_ONLY("include_only", "Только выбранные"),
    EXCLUDE("exclude", "Исключить"),
}

@Serializable
enum class MyWaveMixSource(val key: String, val title: String) {
    SIMILAR_ARTISTS("similar_artists", "Похожие артисты"),
    SAME_ARTISTS("same_artists", "Другие треки тех же артистов"),
}

@Serializable
enum class MyWaveRotationMode(val key: String, val title: String) {
    BALANCED("balanced", "Баланс"),
    FORGOTTEN("forgotten", "Забытое"),
    FAVORITES("favorites", "Хиты"),
}

@Serializable
data class MyWaveConfig(
    val includeLikedTracks: Boolean = true,
    val includeLikedArtists: Boolean = false,
    val likedArtistsMode: MyWaveLikedArtistsMode = MyWaveLikedArtistsMode.ALL_TRACKS,
    val includePlaylists: Boolean = true,
    val selectedPlaylistKeys: Set<String> = emptySet(),
    val includeDisk: Boolean = true,
    val selectedDiskSourceIds: Set<String> = emptySet(),
    val similarMixPercent: Int = 0,
    val mixSource: MyWaveMixSource = MyWaveMixSource.SIMILAR_ARTISTS,
    val selectedGenreFamilies: Set<Int> = emptySet(),
    val selectedRawGenres: Set<String> = emptySet(),
    val artistFilterMode: MyWaveArtistFilterMode = MyWaveArtistFilterMode.ALL,
    val selectedArtistKeys: Set<String> = emptySet(),
    val rotationMode: MyWaveRotationMode = MyWaveRotationMode.BALANCED,
) {
    val hasAnySource: Boolean
        get() = includeLikedTracks || includeLikedArtists || includePlaylists || includeDisk

    val similarMixRatio: Float
        get() = (snapMixPercent(similarMixPercent) / 100f)

    val usesPlusOneMix: Boolean
        get() = snapMixPercent(similarMixPercent) > 0

    val needsOnlineArtistCatalog: Boolean
        get() = includeLikedArtists && likedArtistsMode == MyWaveLikedArtistsMode.ALL_TRACKS

    fun sanitized(): MyWaveConfig {
        val snappedMix = snapMixPercent(similarMixPercent)
        val cleanArtists = selectedArtistKeys
            .asSequence()
            .map(::normalizeTrackTastePart)
            .filter { it.isNotEmpty() }
            .toSet()
        val cleanGenres = selectedRawGenres
            .asSequence()
            .map(::normalizeTrackTastePart)
            .filter { it.isNotEmpty() }
            .toSet()
        val cleanFamilies = selectedGenreFamilies.filterTo(HashSet()) { it in 1..15 }
        val cleanFilterMode = if (artistFilterMode != MyWaveArtistFilterMode.ALL && cleanArtists.isEmpty()) {
            MyWaveArtistFilterMode.ALL
        } else {
            artistFilterMode
        }
        val cleanPlaylists = if (includePlaylists) {
            selectedPlaylistKeys.filterTo(HashSet()) { it.isNotBlank() }
        } else {
            emptySet()
        }
        val cleanDisk = if (includeDisk) {
            selectedDiskSourceIds.filterTo(HashSet()) { it.isNotBlank() }
        } else {
            emptySet()
        }
        val normalized = copy(
            similarMixPercent = snappedMix,
            selectedPlaylistKeys = cleanPlaylists,
            selectedDiskSourceIds = cleanDisk,
            selectedGenreFamilies = cleanFamilies,
            selectedRawGenres = cleanGenres,
            artistFilterMode = cleanFilterMode,
            selectedArtistKeys = if (cleanFilterMode == MyWaveArtistFilterMode.ALL) emptySet() else cleanArtists,
        )
        return if (normalized.hasAnySource) {
            normalized
        } else {
            normalized.copy(
                includeLikedTracks = true,
                includePlaylists = true,
                includeDisk = true,
            )
        }
    }

    fun compactSubtitle(): String {
        val safe = sanitized()
        val sources = buildList {
            if (safe.includeLikedTracks && !safe.includeLikedArtists && safe.includePlaylists && safe.includeDisk &&
                safe.selectedPlaylistKeys.isEmpty() && safe.selectedDiskSourceIds.isEmpty()
            ) {
                add(if (safe.usesPlusOneMix) "Моя музыка" else "Любимые, плейлисты и диск")
            } else {
                if (safe.includeLikedTracks) add("Любимые")
                if (safe.includeLikedArtists) {
                    val label = if (safe.likedArtistsMode == MyWaveLikedArtistsMode.LIKED_ONLY) {
                        "Артисты (лайки)"
                    } else {
                        "Любимые артисты"
                    }
                    add(label)
                }
                if (safe.includePlaylists) {
                    add(
                        if (safe.selectedPlaylistKeys.isNotEmpty()) {
                            "Плейлисты (${safe.selectedPlaylistKeys.size})"
                        } else {
                            "Плейлисты"
                        },
                    )
                }
                if (safe.includeDisk) {
                    add(
                        if (safe.selectedDiskSourceIds.isNotEmpty()) {
                            "Папки (${safe.selectedDiskSourceIds.size})"
                        } else {
                            "Диск"
                        },
                    )
                }
            }
        }

        val parts = ArrayList<String>(4)
        parts.add(sources.joinToString(" + "))

        val genreCount = safe.selectedGenreFamilies.size + safe.selectedRawGenres.size
        if (genreCount > 0) {
            parts.add(
                if (genreCount == 1 && safe.selectedGenreFamilies.size == 1) {
                    myWaveFamilyTitle(safe.selectedGenreFamilies.first())
                } else {
                    "$genreCount жанр."
                },
            )
        }
        when (safe.artistFilterMode) {
            MyWaveArtistFilterMode.INCLUDE_ONLY -> parts.add("${safe.selectedArtistKeys.size} арт.")
            MyWaveArtistFilterMode.EXCLUDE -> parts.add("без ${safe.selectedArtistKeys.size} арт.")
            MyWaveArtistFilterMode.ALL -> Unit
        }
        if (safe.rotationMode != MyWaveRotationMode.BALANCED) {
            parts.add(safe.rotationMode.title.lowercase())
        }
        if (safe.usesPlusOneMix) {
            val suffix = if (safe.mixSource == MyWaveMixSource.SAME_ARTISTS) "тех же арт." else "близких"
            parts.add("+${safe.similarMixPercent}% $suffix")
        }
        return parts.joinToString(" · ")
    }

    companion object {
        const val DOWNLOADED_DISK_SOURCE_ID = "__downloaded__"
        val ALLOWED_MIX_PERCENTS: List<Int> = listOf(0, 15, 30, 50)
        val DEFAULT: MyWaveConfig = MyWaveConfig()

        fun snapMixPercent(raw: Int): Int =
            ALLOWED_MIX_PERCENTS.minByOrNull { kotlin.math.abs(it - raw) } ?: 0
    }
}

data class MyWaveQuickPreset(
    val id: String,
    val title: String,
    val config: MyWaveConfig,
)

object MyWavePresets {
    val ALL: List<MyWaveQuickPreset> = listOf(
        MyWaveQuickPreset(
            id = "only_mine",
            title = "Только моё",
            config = MyWaveConfig(
                includeLikedTracks = true,
                includeLikedArtists = false,
                includePlaylists = true,
                includeDisk = true,
                similarMixPercent = 0,
                rotationMode = MyWaveRotationMode.BALANCED,
            ),
        ),
        MyWaveQuickPreset(
            id = "mine_plus_30",
            title = "Моё +30%",
            config = MyWaveConfig(
                includeLikedTracks = true,
                includeLikedArtists = false,
                includePlaylists = true,
                includeDisk = true,
                similarMixPercent = 30,
                mixSource = MyWaveMixSource.SIMILAR_ARTISTS,
                rotationMode = MyWaveRotationMode.BALANCED,
            ),
        ),
        MyWaveQuickPreset(
            id = "liked_artists_all",
            title = "Любимые артисты",
            config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = true,
                likedArtistsMode = MyWaveLikedArtistsMode.ALL_TRACKS,
                includePlaylists = false,
                includeDisk = false,
                similarMixPercent = 0,
                rotationMode = MyWaveRotationMode.BALANCED,
            ),
        ),
        MyWaveQuickPreset(
            id = "disk_only",
            title = "Только диск",
            config = MyWaveConfig(
                includeLikedTracks = false,
                includeLikedArtists = false,
                includePlaylists = false,
                includeDisk = true,
                similarMixPercent = 0,
                rotationMode = MyWaveRotationMode.BALANCED,
            ),
        ),
        MyWaveQuickPreset(
            id = "forgotten_likes",
            title = "Забытые любимые",
            config = MyWaveConfig(
                includeLikedTracks = true,
                includeLikedArtists = false,
                includePlaylists = false,
                includeDisk = false,
                similarMixPercent = 0,
                rotationMode = MyWaveRotationMode.FORGOTTEN,
            ),
        ),
    )
}

fun myWaveFamilyTitle(familyId: Int): String = when (familyId) {
    1 -> "Электроника"
    2 -> "Поп"
    3 -> "Хип-хоп и рэп"
    4 -> "Рок"
    5 -> "Метал и готика"
    6 -> "Классика и фолк"
    7 -> "Нью-эйдж и эмбиент"
    8 -> "Джаз и блюз"
    9 -> "Латина и регги"
    10 -> "Кантри и акустика"
    11 -> "Духовная"
    12 -> "Саундтреки"
    else -> "Другое"
}
