package io.github.audiz.likes

import io.github.audiz.download.AutoSaveToDiskMode
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.NavigationTarget
import io.github.audiz.player.PlaybackNavigator
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.player.PlaybackQueueSource
import io.github.audiz.player.UpNextQueue
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YandexTrackMatcherTest {

    private fun track(
        id: String,
        artist: String,
        title: String,
        version: String? = null,
        durationMs: Long = 210_000L,
        available: Boolean = true,
        album: String? = null,
        coverUri: String? = null,
    ): FullTrackInfo = FullTrackInfo(
        id = id,
        title = title,
        version = version,
        available = available,
        durationMs = durationMs,
        artists = artist.split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { FullArtistInfo(0L, it) },
        albums = album?.let { listOf(FullAlbumInfo(1L, it)) }.orEmpty(),
        coverUri = coverUri,
    )

    @Test
    fun matchesCleanStudioOriginalFromYouTubeNoise() {
        val ytSource = track(
            id = "yt:abc12345678",
            artist = "The Weeknd - Topic",
            title = "The Weeknd - Blinding Lights (Official Music Video)",
            durationMs = 203_000L,
        )
        val unavailableOriginal = track(
            id = "1001",
            artist = "The Weeknd",
            title = "Blinding Lights",
            durationMs = 200_000L,
            available = false,
        )
        val karaokeFake = track(
            id = "1002",
            artist = "Karaoke Stars",
            title = "Blinding Lights (Karaoke Version)",
            durationMs = 200_000L,
            available = true,
        )
        val validOriginal = track(
            id = "1003",
            artist = "The Weeknd",
            title = "Blinding Lights",
            durationMs = 200_000L,
            available = true,
        )

        val matched = YandexTrackMatcher.selectBestMatch(
            ytSource,
            listOf(unavailableOriginal, karaokeFake, validOriginal),
        )
        assertNotNull(matched)
        assertEquals("1003", matched.id)
    }

    @Test
    fun rejectsCoversKaraokeRemixesAndLiveWhenOriginalIsAbsent() {
        val ytSource = track(
            id = "yt:vid_orig",
            artist = "Linkin Park",
            title = "Numb",
            durationMs = 187_000L,
        )
        val candidates = listOf(
            track("2001", "Linkin Park", "Numb", version = "Live in Texas", durationMs = 190_000L),
            track("2002", "Linkin Park", "Numb", version = "Club Remix", durationMs = 189_000L),
            track("2003", "Piano Tribute Players", "Numb", durationMs = 187_000L),
            track("2004", "Linkin Park", "Numb (Acoustic Cover)", durationMs = 188_000L),
            track("2005", "Linkin Park", "Numb", version = "Slowed + Reverb", durationMs = 189_000L),
            track("2006", "Linkin Park", "Numb", version = "Instrumental", durationMs = 187_000L),
            track("2007", "Linkin Park", "Numb", durationMs = 187_000L, available = false),
        )

        assertNull(YandexTrackMatcher.selectBestMatch(ytSource, candidates))
    }

    @Test
    fun requiresMatchingRemixerAndDurationTolerance() {
        val ytRemix = track(
            id = "yt:vid_remix",
            artist = "Lana Del Rey",
            title = "Summertime Sadness (Cedric Gervais Remix)",
            durationMs = 215_000L,
        )
        val wrongRemix = track(
            id = "3001",
            artist = "Lana Del Rey",
            title = "Summertime Sadness",
            version = "Tiesto Remix",
            durationMs = 214_000L,
        )
        val tooLongRemix = track(
            id = "3002",
            artist = "Lana Del Rey",
            title = "Summertime Sadness",
            version = "Cedric Gervais Remix",
            durationMs = 390_000L,
        )
        val exactRemix = track(
            id = "3003",
            artist = "Lana Del Rey",
            title = "Summertime Sadness",
            version = "Cedric Gervais Remix",
            durationMs = 214_000L,
        )

        val matched = YandexTrackMatcher.selectBestMatch(ytRemix, listOf(wrongRemix, tooLongRemix, exactRemix))
        assertNotNull(matched)
        assertEquals("3003", matched.id)
    }

    @Test
    fun normalizesCyrillicYoAndAmpersandInTitlesAndArtists() {
        val ytSource = track(
            id = "yt:vid_ru",
            artist = "Кино",
            title = "Звезда по имени Солнце — Ёлка & Рок",
            durationMs = 225_000L,
        )
        val ymCandidate = track(
            id = "4001",
            artist = "Кино",
            title = "Звезда по имени Солнце - Елка and Рок",
            durationMs = 224_000L,
        )

        val matched = YandexTrackMatcher.selectBestMatch(ytSource, listOf(ymCandidate))
        assertNotNull(matched)
        assertEquals("4001", matched.id)
    }

    @Test
    fun autoSaveModeMigratesLegacyFlagsCleanly() {
        assertEquals(AutoSaveToDiskMode.OFF, AutoSaveToDiskMode.fromConfig(null, false, false))
        assertEquals(AutoSaveToDiskMode.ALL, AutoSaveToDiskMode.fromConfig(null, true, false))
        assertEquals(AutoSaveToDiskMode.LISTENED_80, AutoSaveToDiskMode.fromConfig(null, true, true))
        assertEquals(
            AutoSaveToDiskMode.EXTERNAL_LIKES_ONLY,
            AutoSaveToDiskMode.fromConfig("external_likes_only", false, false),
        )
        assertFalse(AutoSaveToDiskMode.EXTERNAL_LIKES_ONLY.savesPlaybackStream)
        assertTrue(AutoSaveToDiskMode.EXTERNAL_LIKES_ONLY.savesExternalExclusiveLikes)
        assertTrue(AutoSaveToDiskMode.LISTENED_80.savesExternalExclusiveLikes)
        assertFalse(AutoSaveToDiskMode.OFF.savesExternalExclusiveLikes)
    }

    @Test
    fun linkedYandexMatchUpgradesExternalCoverAndResolvesUnavailableYouTubeLikes() = runBlocking {
        val store = LikedTracksStore(
            scope = this,
            getMusicStoragePath = { "/virtual/music" },
            readStorage = { null },
            writeStorage = { _, _ -> true },
            nowMs = { 10_000L },
        )
        try {
            store.loadFromDisk()
            val ytOnly = track(
                id = "yt:vid_only",
                artist = "Synth Band",
                title = "Night Drive",
                coverUri = "https://i.ytimg.com/vi/vid_only/hqdefault.jpg",
            )
            val ytDual = track(
                id = "yt:vid_dual",
                artist = "Daft Punk",
                title = "Instant Crush",
                coverUri = "https://i.ytimg.com/vi/vid_dual/hqdefault.jpg",
            )
            store.like(ytOnly)
            store.like(ytDual)

            val ymMatch = track(
                id = "555777",
                artist = "Daft Punk",
                title = "Instant Crush",
                album = "Random Access Memories",
                coverUri = "avatars.yandex.net/get-music-content/123/cover/%%",
            )
            val linked = store.linkMatchedTrack(ytDual, ymMatch)
            assertNotNull(linked)
            assertEquals("555777", linked.sourceIds[PROVIDER_YANDEX])
            assertEquals("vid_dual", linked.sourceIds[PROVIDER_YOUTUBE])
            assertEquals(ymMatch.coverUri, linked.coverUri)

            val unavailableYt = store.findEntry(trackId = "yt:vid_only")!!
                .toPlaybackTrackInfo(localFilePath = null, allowYandex = true, allowYouTube = false)
            assertTrue(unavailableYt.id.startsWith(UNAVAILABLE_LIKED_YOUTUBE_PREFIX))
            assertFalse(unavailableYt.available)
            assertNotNull(store.findEntryByUnavailableId(unavailableYt.id))

            val savedYt = store.findEntry(trackId = "yt:vid_only")!!
                .toPlaybackTrackInfo(localFilePath = "/music/YouTube/Synth Band/Synth Band — Night Drive.m4a", allowYandex = true, allowYouTube = false)
            assertTrue(savedYt.id.startsWith("local:"))
            assertTrue(savedYt.available)

            val resolvedDual = store.findEntry(trackId = "yt:vid_dual")!!
                .toPlaybackTrackInfo(localFilePath = null, allowYandex = true, allowYouTube = false)
            assertEquals("555777", resolvedDual.id)
            assertTrue(resolvedDual.available)
        } finally {
            store.close()
        }
    }

    @Test
    fun playbackNavigatorSkipsUnavailableLikedTracksInSequentialAndShuffleModes() {
        val t1 = track("101", "Artist A", "Track 1")
        val deadYt = track("${UNAVAILABLE_LIKED_YOUTUBE_PREFIX}artist b::track 2", "Artist B", "Track 2", available = false)
        val t3 = track("103", "Artist C", "Track 3")
        val tracks = listOf(t1, deadYt, t3)
        val queueManager = PlaybackQueueManager()
        val navigator = PlaybackNavigator(
            upNextQueue = UpNextQueue(),
            queueManager = queueManager,
            queueSource = object : PlaybackQueueSource {
                override fun getLoadedTracks(): List<FullTrackInfo> = tracks
            },
            waveBridge = null,
            isTrackPlayable = { !isUnavailableLikedTrackId(it.id) },
            findTrackInfo = { id -> tracks.firstOrNull { it.id == id } },
        )

        val next = navigator.planNext("101")
        assertTrue(next is NavigationTarget.Track)
        assertEquals("103", next.preview.id)

        val prev = navigator.planPrevious("103")
        assertTrue(prev is NavigationTarget.Track)
        assertEquals("101", prev.preview.id)

        queueManager.setShuffle(true)
        repeat(10) {
            val shuffled = navigator.planNext("101")
            assertTrue(shuffled is NavigationTarget.Track)
            assertFalse(isUnavailableLikedTrackId(shuffled.preview.id))
        }
    }
}
