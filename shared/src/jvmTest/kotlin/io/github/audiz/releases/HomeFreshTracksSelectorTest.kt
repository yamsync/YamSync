package io.github.audiz.releases

import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.PlaylistInfo
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HomeFreshTracksSelectorTest {

    private fun track(id: String, artist: String, title: String) = FullTrackInfo(
        id = id,
        title = title,
        available = true,
        durationMs = 200_000L,
        artists = listOf(FullArtistInfo(0L, artist)),
    )

    @Test
    fun picksOnlyNoveltiesOrPremiereEditorialPlaylists() {
        val playlists = listOf(
            PlaylistInfo(uid = 1, kind = 1, title = "Чарт России", trackCount = 30),
            PlaylistInfo(uid = 1, kind = 2, title = "Громкие новинки месяца", trackCount = 30),
            PlaylistInfo(uid = 1, kind = 3, title = "Вечерний чилл", trackCount = 30),
        )
        val picked = HomeFreshTracksSelector.pickNoveltiesEditorialPlaylist(playlists, Random(1))
        assertNotNull(picked)
        assertEquals("Громкие новинки месяца", picked.title)

        val noNovelties = listOf(PlaylistInfo(uid = 1, kind = 1, title = "Чарт России", trackCount = 30))
        assertNull(HomeFreshTracksSelector.pickNoveltiesEditorialPlaylist(noNovelties, Random(1)))
    }

    @Test
    fun mixesTwoYouTubeAndOneYandexWithDeduplicationAndFallback() {
        val yt = listOf(
            track("yt:a", "Roxette", "Neverending Love"),
            track("yt:b", "Timecop1983", "Into the Light"),
            track("yt:c", "NINA", "To See You"),
        )
        val ya = listOf(
            track("101", "Roxette", "Neverending Love"),
            track("102", "Moby", "Future Quiet"),
            track("103", "Enigma", "Hidden Track"),
        )

        val trio = HomeFreshTracksSelector.selectFreshTrio(
            yandexPool = ya,
            youtubePool = yt,
            isExcluded = { it.id == "103" },
            random = Random(7),
        )
        assertEquals(3, trio.size)
        assertEquals(2, trio.count { it.id.startsWith("yt:") })
        assertEquals(1, trio.count { !it.id.startsWith("yt:") })
        assertTrue(trio.none { it.id == "103" })

        val onlyYandex = HomeFreshTracksSelector.selectFreshTrio(
            yandexPool = ya,
            youtubePool = emptyList(),
            isExcluded = { it.id == "103" },
            random = Random(7),
        )
        assertEquals(2, onlyYandex.size)
    }
}
