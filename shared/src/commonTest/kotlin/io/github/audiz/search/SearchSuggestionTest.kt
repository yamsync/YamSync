package io.github.audiz.search

import io.github.audiz.models.ArtistCounts
import io.github.audiz.models.ArtistInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.models.PlaylistInfo
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import io.github.audiz.models.TypedResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchSuggestionTest {
    @Test
    fun preservesResultOrderAndSelectionMetadata() {
        val artist = ArtistInfo("1", "Ария")
        val track = TrackInfo("2", "Беспечный ангел", 240_000)
        val suggestions = buildSearchSuggestions(" ар ", listOf(
            TypedResult("artist", artist = artist),
            TypedResult("track", track = track)
        ))

        assertEquals(listOf("Ария", "Беспечный ангел", "ар"), suggestions.map { it.title })
        assertEquals(artist, suggestions[0].artist)
        assertEquals(track, suggestions[1].track)
        assertEquals(SearchSuggestionType.QUERY, suggestions.last().type)
    }

    @Test
    fun ignoresUnsupportedAndIncompleteResultsAndDeduplicatesByTypeAndId() {
        val artist = ArtistInfo("1", "Same name")
        val track = TrackInfo("1", "Same name", 1)
        val suggestions = buildSearchSuggestions("same", listOf(
            TypedResult("album"),
            TypedResult("artist"),
            TypedResult("artist", artist = ArtistInfo("", "Missing ID")),
            TypedResult("track", track = TrackInfo("2", " ", 1)),
            TypedResult("artist", artist = artist),
            TypedResult("artist", artist = artist),
            TypedResult("track", track = track),
            TypedResult("track", track = track)
        ))

        assertEquals(listOf(SearchSuggestionType.ARTIST, SearchSuggestionType.TRACK, SearchSuggestionType.QUERY),
            suggestions.map { it.type })
    }

    @Test
    fun limitsDropdownToFourMatchesAndOneQuery() {
        val results = (1..20).map { TypedResult("artist", artist = ArtistInfo("$it", "Artist $it")) }
        val suggestions = buildSearchSuggestions("artist", results)

        assertEquals(5, suggestions.size)
        assertEquals("Artist 4", suggestions[3].title)
        assertEquals(SearchSuggestionType.QUERY, suggestions.last().type)
    }

    @Test
    fun formatsSubtitlesForArtistsAndTracks() {
        val artist = ArtistInfo(
            id = "1",
            name = "Garbage",
            genres = listOf("rock", "alternative"),
            counts = ArtistCounts(tracks = 120),
            likesCount = 450_000
        )
        val track = TrackInfo(
            id = "2",
            title = "Cherry Lips",
            durationMs = 190_000,
            artists = listOf(TrackArtistInfo(id = 1L, name = "Garbage"))
        )
        val suggestions = buildSearchSuggestions("gar", listOf(
            TypedResult("artist", artist = artist),
            TypedResult("track", track = track)
        ))

        assertEquals("Rock, alternative • 120 треков • 450K лайков", suggestions[0].subtitle)
        assertEquals("Garbage", suggestions[1].subtitle)
    }

    @Test
    fun prioritizesLocalTracksWithSpecialBadgeAndSubtitle() {
        val localTrack = FullTrackInfo(
            id = "local:/music/Queen - Bohemian Rhapsody.mp3",
            title = "Bohemian Rhapsody",
            artists = listOf(FullArtistInfo(id = 1L, name = "Queen")),
            durationMs = 354_000
        )
        val suggestions = buildSearchSuggestions(
            query = "bohem",
            results = emptyList(),
            localTracks = listOf(localTrack)
        )

        assertEquals(2, suggestions.size)
        assertEquals("Bohemian Rhapsody", suggestions[0].title)
        assertEquals(SearchSuggestionType.LOCAL_TRACK, suggestions[0].type)
        assertEquals("Queen • На диске", suggestions[0].subtitle)
        assertEquals(localTrack, suggestions[0].localTrack)
        assertEquals(SearchSuggestionType.QUERY, suggestions[1].type)
    }

    @Test
    fun findsLocalTrackByArtistNameMultiWordAndFileName() {
        val localTrack = FullTrackInfo(
            id = "local:/home/nout/Music/2dcat-believe.mp3",
            realId = "/home/nout/Music/2dcat-believe.mp3",
            title = "Believe",
            artists = listOf(FullArtistInfo(id = 0L, name = "2DCAT")),
            durationMs = 291_000
        )
        val list = listOf(localTrack)

        val byArtist = buildSearchSuggestions("2dcat", emptyList(), list)
        assertEquals(2, byArtist.size)
        assertEquals("Believe", byArtist[0].title)
        assertEquals(SearchSuggestionType.LOCAL_TRACK, byArtist[0].type)
        assertEquals("2DCAT • На диске", byArtist[0].subtitle)
        assertEquals(localTrack, byArtist[0].localTrack)

        val byMultiWord = buildSearchSuggestions("2dcat believe", emptyList(), list)
        assertEquals(2, byMultiWord.size)
        assertEquals("Believe", byMultiWord[0].title)

        val byFileName = buildSearchSuggestions("2dcat-believe", emptyList(), list)
        assertEquals(2, byFileName.size)
        assertEquals("Believe", byFileName[0].title)
    }

    @Test
    fun keepsSearchAvailableWhenNoMatchesAreReturned() {
        assertEquals(listOf(SearchSuggestion("unknown", SearchSuggestionType.QUERY)),
            buildSearchSuggestions(" unknown ", emptyList()))
        assertTrue(buildSearchSuggestions("  ", emptyList()).isEmpty())
    }

    @Test
    fun annotatesLocalAndOnlineTracksFoundInPlaylists() {
        val localTrack = FullTrackInfo(
            id = "local:/music/road/song.mp3",
            realId = "/music/road/song.mp3",
            title = "Highway Star",
            artists = listOf(FullArtistInfo(id = 0L, name = "Deep Purple")),
            durationMs = 365_000,
        )
        val localPlaylist = LocalPlaylist(
            id = "lp-1",
            title = "В дорогу",
            trackPaths = listOf("/music/road/song.mp3"),
        )
        val yandexPlaylist = PlaylistInfo(
            uid = 100L,
            title = "Рок-хиты",
            trackCount = 15,
            kind = 42L,
        )
        val onlineInPlaylist = TrackInfo(
            id = "777",
            title = "Highway to Hell",
            durationMs = 208_000,
            artists = listOf(TrackArtistInfo(id = 1L, name = "AC/DC")),
        )
        val onlineNotInPlaylist = TrackInfo(
            id = "888",
            title = "Highway Song",
            durationMs = 240_000,
            artists = listOf(TrackArtistInfo(id = 2L, name = "Blackfoot")),
        )

        val index = PlaylistTrackIndex(
            localPlaylists = listOf(localPlaylist),
            userPlaylists = listOf(yandexPlaylist),
            userPlaylistsTrackIds = mapOf(42L to setOf("777")),
        )

        val suggestions = buildSearchSuggestions(
            query = "highway",
            results = listOf(
                TypedResult("track", track = onlineInPlaylist),
                TypedResult("track", track = onlineNotInPlaylist),
            ),
            localTracks = listOf(localTrack),
            playlistIndex = index,
        )

        assertEquals(4, suggestions.size)
        // Local track on disk AND in local playlist
        assertEquals(SearchSuggestionType.LOCAL_TRACK, suggestions[0].type)
        assertEquals(SuggestionPlaylistRef.Local(localPlaylist), suggestions[0].playlist)
        assertEquals("Deep Purple • Плейлист «В дорогу»", suggestions[0].subtitle)

        // Online track in Yandex playlist
        assertEquals(SearchSuggestionType.TRACK, suggestions[1].type)
        assertEquals(SuggestionPlaylistRef.Yandex(yandexPlaylist), suggestions[1].playlist)
        assertEquals("AC/DC • Плейлист «Рок-хиты»", suggestions[1].subtitle)

        // Online track NOT in any playlist
        assertEquals(SearchSuggestionType.TRACK, suggestions[2].type)
        assertNull(suggestions[2].playlist)
        assertEquals("Blackfoot", suggestions[2].subtitle)
    }
}
