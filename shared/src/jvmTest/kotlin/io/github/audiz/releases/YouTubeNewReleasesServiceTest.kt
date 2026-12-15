package io.github.audiz.releases

import io.github.audiz.models.NewReleaseAlbum
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class YouTubeNewReleasesServiceTest {

    @Test
    fun availabilityMonitorCachesFailureAndResetsOnInvalidate() = runBlocking {
        var now = 1_000_000L
        var calls = 0
        var reachable = false
        val monitor = YouTubeAvailabilityMonitor(
            probe = {
                calls++
                reachable
            },
            nowMs = { now },
            availableTtlMs = 60_000L,
            unavailableCooldownMs = 300_000L,
        )

        assertFalse(monitor.checkAvailability())
        assertEquals(1, calls)
        assertEquals(YouTubeAvailabilityStatus.UNAVAILABLE, monitor.status)

        // В пределах cooldown повторный probe не делается.
        now += 60_000L
        assertFalse(monitor.checkAvailability())
        assertEquals(1, calls)

        // После смены прокси invalidate() немедленно сбрасывает cooldown.
        reachable = true
        monitor.invalidate()
        assertTrue(monitor.checkAvailability())
        assertEquals(2, calls)
        assertEquals(YouTubeAvailabilityStatus.AVAILABLE, monitor.status)
    }

    @Test
    fun availabilityMonitorRetriesOnceOnTransientFailureAfterAvailableAndHonorsMarkAvailable() = runBlocking {
        var now = 1_000_000L
        var calls = 0
        val responses = ArrayDeque(listOf(true, false, true))
        val monitor = YouTubeAvailabilityMonitor(
            probe = {
                calls++
                responses.removeFirst()
            },
            nowMs = { now },
            availableTtlMs = 60_000L,
            unavailableCooldownMs = 300_000L,
        )

        assertTrue(monitor.checkAvailability())
        assertEquals(1, calls)

        // Успешный стриминг продлевает окно доступности без нового probe.
        now += 50_000L
        monitor.markAvailable()
        now += 50_000L
        assertTrue(monitor.checkAvailability())
        assertEquals(1, calls)

        // После истечения TTL разовый сбой probe перепроверяется один раз и не роняет сессию.
        now += 70_000L
        assertTrue(monitor.checkAvailability())
        assertEquals(3, calls)
        assertEquals(YouTubeAvailabilityStatus.AVAILABLE, monitor.status)
    }

    @Test
    fun mergeNewReleasesDeduplicatesAndInterleavesYouTubeWithYandex() {
        val ya = listOf(
            NewReleaseAlbum(id = 1L, title = "Future Quiet", artists = listOf("Moby"), year = 2026),
            NewReleaseAlbum(id = 2L, title = "Yandex Album", artists = listOf("Artist B"), year = 2026),
        )
        val yt = listOf(
            NewReleaseAlbum(
                id = -10L,
                title = "Future Quiet",
                artists = listOf("Moby"),
                year = 2026,
                externalBrowseId = "yt:browse:MPREb_1",
            ),
            NewReleaseAlbum(
                id = -11L,
                title = "New Single",
                artists = listOf("Enigma"),
                year = 2026,
                externalBrowseId = "yt:browse:MPREb_2",
            ),
        )

        val merged = mergeNewReleases(ya, yt)
        assertEquals(3, merged.size)
        assertEquals("Future Quiet", merged[0].title)
        assertEquals("Yandex Album", merged[1].title)
        assertEquals("New Single", merged[2].title)
    }
}
