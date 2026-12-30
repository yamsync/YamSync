package io.github.audiz.auto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AutoMediaIdTest {

    @Test
    fun roundTripAllNodeTypesIncludingCyrillicAndSpecialChars() {
        val samples: List<AutoMediaId> = listOf(
            AutoMediaId.Root,
            AutoMediaId.RecentRoot,
            AutoMediaId.SuggestedRoot,
            AutoMediaId.TabHome,
            AutoMediaId.TabWaves,
            AutoMediaId.TabLibrary,
            AutoMediaId.TabExplore,
            AutoMediaId.ResumeLastSession,
            AutoMediaId.WaveDefault,
            AutoMediaId.WaveOurPersonal,
            AutoMediaId.WaveOurDiscover,
            AutoMediaId.WaveOurOffline,
            AutoMediaId.WaveOurLibrary,
            AutoMediaId.WaveOurLibraryPlusOne,
            AutoMediaId.WaveTasteScene("scene_42"),
            AutoMediaId.WaveCurrentTrack("local:/storage/emulated/0/Music/Кино - Группа крови.mp3"),
            AutoMediaId.WaveSeeds(listOf("genre:rock", "mood:active"), "Бодрый рок | 90-е %100"),
            AutoMediaId.WaveCategory("mood"),
            AutoMediaId.WaveSuggestedArtists,
            AutoMediaId.Likes,
            AutoMediaId.History,
            AutoMediaId.Downloaded,
            AutoMediaId.ActiveQueue,
            AutoMediaId.PersonalPlaylist("lk.abc-123", 1001L, 3L),
            AutoMediaId.UserPlaylist(500L, 1002L, ""),
            AutoMediaId.EditorialPlaylist(103372440L, 2500L, "uuid:with:colons"),
            AutoMediaId.LocalPlaylistNode("local-pl-1"),
            AutoMediaId.ChartNode("russia"),
            AutoMediaId.NewReleaseAlbumNode(123456L, ""),
            AutoMediaId.NewReleaseAlbumNode(0L, "yt:MPREb_12345"),
            AutoMediaId.ArtistNode("yt:UC_abc123"),
            AutoMediaId.CustomSourceNode("src-uuid-1"),
            AutoMediaId.FolderNode("src-1", "/storage/emulated/0/Music/В дорогу | 2026/Flac%20Mix"),
            AutoMediaId.PlayCollection(AutoMediaId.Likes.encode(), shuffle = false),
            AutoMediaId.PlayCollection(AutoMediaId.FolderNode("src-1", "/music/a|b").encode(), shuffle = true),
            AutoMediaId.TrackInCollection(
                AutoMediaId.UserPlaylist(12L, 34L, "uuid-1").encode(),
                "local:/storage/Music/A | B.flac",
            ),
            AutoMediaId.QueueTrack("yt:dQw4w9WgXcQ"),
            AutoMediaId.HomeFreshTrack("998877"),
            AutoMediaId.SearchTrack("sc:12345"),
        )

        for (sample in samples) {
            val encoded = sample.encode()
            val decoded = AutoMediaId.parse(encoded)
            assertEquals(sample, decoded, "Round-trip mismatch for encoded=$encoded")
        }
    }

    @Test
    fun legacyCurrentTrackMapsToResume() {
        assertEquals(AutoMediaId.ResumeLastSession, AutoMediaId.parse(AutoMediaId.LEGACY_CURRENT_TRACK_ID))
    }

    @Test
    fun malformedOrUnknownIdsReturnNull() {
        assertNull(AutoMediaId.parse(null))
        assertNull(AutoMediaId.parse(""))
        assertNull(AutoMediaId.parse("unknown:foo"))
        assertNull(AutoMediaId.parse("pl:user:notanumber:1:"))
        assertNull(AutoMediaId.parse("album:bad:id"))
        assertNull(AutoMediaId.parse("track:missing_separator"))
        assertNull(AutoMediaId.parse("folder:missing_separator"))
        assertNull(AutoMediaId.parse("wave:seeds:|title"))
    }
}
