package io.github.audiz.player

import io.github.audiz.models.ArtistInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.fail

class PlayerArtistResolverTest {
    @Test
    fun localTrackWithZeroArtistIdResolvesByName() = runBlocking {
        val track = FullTrackInfo(
            id = "local:/music/Lana Del Rey — West Coast.m4a",
            artists = listOf(FullArtistInfo(id = 0, name = "Lana Del Rey"))
        )
        val artist = resolvePlayerArtist(
            track = track,
            fallbackName = "Lana Del Rey",
            getTrackDetails = { fail("Local paths must not be sent as track IDs") },
            searchArtists = { query ->
                assertEquals("Lana Del Rey", query)
                listOf(ArtistInfo("9", "Unrelated artist"), ArtistInfo("111", "Lana Del Rey"))
            },
        )
        assertEquals(111L, artist?.id)
        assertEquals("Lana Del Rey", artist?.name)
    }

    @Test
    fun knownArtistDoesNotRequireNetworkLookup() = runBlocking {
        val expected = FullArtistInfo(id = 111, name = "Artist")
        val artist = resolvePlayerArtist(
            FullTrackInfo(id = "1", artists = listOf(expected)), "Artist",
            { fail("Metadata already contains artist ID") }, { fail("Metadata already contains artist ID") }
        )
        assertEquals(expected, artist)
    }

    @Test
    fun remoteTrackCanRecoverArtistFromTrackDetails() = runBlocking {
        val expected = FullArtistInfo(id = 222, name = "Artist")
        val artist = resolvePlayerArtist(FullTrackInfo(id = "123"), "Artist", { id ->
            assertEquals("123", id)
            FullTrackInfo(id = id, artists = listOf(expected))
        }, { fail("Track details should resolve the artist") })
        assertEquals(expected, artist)
    }

    @Test
    fun unrelatedSearchResultDoesNotOpenAnotherArtist() = runBlocking {
        val artist = resolvePlayerArtist(
            FullTrackInfo(id = "local:/music/song.m4a", artists = listOf(FullArtistInfo(name = "Artist"))),
            "Artist", { fail("Local track") }, { listOf(ArtistInfo("111", "Other Artist")) }
        )
        assertNull(artist)
    }

    @Test
    fun missingArtistNameUsesPlayerMetadataAndIgnoresCase() = runBlocking {
        val artist = resolvePlayerArtist(
            track = FullTrackInfo(id = "local:/music/song.m4a"),
            fallbackName = " Artist ",
            getTrackDetails = { fail("Local track") },
            searchArtists = {
                assertEquals("Artist", it)
                listOf(ArtistInfo("111", "ARTIST"))
            },
        )
        assertEquals(111L, artist?.id)
    }

    @Test
    fun preferredSecondArtistReturnsExactArtistWithoutFallbackToFirst() = runBlocking {
        val first = FullArtistInfo(id = 10, name = "First Artist")
        val second = FullArtistInfo(id = 20, name = "Second Artist")
        val track = FullTrackInfo(id = "100", artists = listOf(first, second))

        val resolved = resolvePlayerArtist(
            track = track,
            fallbackName = "First Artist, Second Artist",
            getTrackDetails = { fail("Known ID does not need details") },
            searchArtists = { fail("Known ID does not need search") },
            preferredArtist = second,
        )
        assertEquals(second, resolved)
    }

    @Test
    fun preferredLocalSecondArtistResolvesByItsOwnName() = runBlocking {
        val track = FullTrackInfo(
            id = "local:/music/collab.mp3",
            artists = listOf(FullArtistInfo(id = 0, name = "Artist A, Artist B")),
        )
        val resolved = resolvePlayerArtist(
            track = track,
            fallbackName = "Artist A, Artist B",
            getTrackDetails = { fail("Local track") },
            searchArtists = { query ->
                assertEquals("Artist B", query)
                listOf(ArtistInfo("222", "Artist B"))
            },
            preferredArtist = FullArtistInfo(id = 0, name = "Artist B"),
        )
        assertEquals(222L, resolved?.id)
        assertEquals("Artist B", resolved?.name)
    }

    @Test
    fun resolveDisplayArtistsPreservesStructuredArtistsAndSplitsLocalCommaList() {
        val structured = listOf(FullArtistInfo(1, "A"), FullArtistInfo(2, "B"))
        assertEquals(structured, resolveDisplayArtists(structured, "A, B"))

        // Известный артист с запятой в имени и валидным ID не разбивается
        val commaName = listOf(FullArtistInfo(55, "Tyler, The Creator"))
        assertEquals(commaName, resolveDisplayArtists(commaName, "Tyler, The Creator"))

        // Локальный трек с id=0 и запятыми разбивается на кликабельных артистов
        val localSplit = resolveDisplayArtists(emptyList(), "Artist One, Artist Two")
        assertEquals(
            listOf(FullArtistInfo(0, "Artist One"), FullArtistInfo(0, "Artist Two")),
            localSplit,
        )
    }
}
