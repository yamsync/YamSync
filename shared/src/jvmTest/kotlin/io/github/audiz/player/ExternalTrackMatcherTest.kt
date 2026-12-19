package io.github.audiz.player

import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExternalTrackMatcherTest {

    private fun track(id: String, title: String, artist: String, durationSec: Long) = TrackInfo(
        id = id,
        title = title,
        durationMs = durationSec * 1000L,
        artists = listOf(TrackArtistInfo(id = 0L, name = artist)),
    )

    @Test
    fun rejectsUnrelatedOrLongMixCandidatesOnSoundCloud() {
        val candidates = listOf(
            track("sc:1343800375", "Dark Gothic Metal Mix 2024", "DJ Random", durationSec = 5700),
            track("sc:999", "Proud and Strong (превью)", "Scarlet Dorn", durationSec = 30),
        )

        val match = selectBestExternalTrackMatch(
            candidates = candidates,
            targetArtist = "Scarlet Dorn",
            targetTitle = "Proud and Strong",
            targetDurationMs = 240_000L,
            titleOf = { it.title },
            artistsOf = { t -> t.artists.map { it.name } },
            durationOf = { it.durationMs },
        )

        assertNull(match)
    }

    @Test
    fun picksExactArtistAndTitleWithMatchingDurationOverFirstWrongHit() {
        val candidates = listOf(
            track("sc:1", "Random Track About Proud Hearts", "Other Band", durationSec = 240),
            track("sc:2", "Scarlet Dorn - Proud and Strong (Live)", "UploaderChannel", durationSec = 250),
            track("sc:3", "Proud and Strong", "Scarlet Dorn", durationSec = 242),
        )

        val match = selectBestExternalTrackMatch(
            candidates = candidates,
            targetArtist = "Scarlet Dorn",
            targetTitle = "Proud and Strong",
            targetDurationMs = 240_000L,
            titleOf = { it.title },
            artistsOf = { t -> t.artists.map { it.name } },
            durationOf = { it.durationMs },
        )

        assertEquals("sc:3", match?.id)
    }

    @Test
    fun rejectsOneHourMixEvenWhenTargetDurationIsUnknown() {
        val candidates = listOf(
            track("sc:1", "Scarlet Dorn - Proud and Strong", "Uploader", durationSec = 3600),
        )

        val match = selectBestExternalTrackMatch(
            candidates = candidates,
            targetArtist = "Scarlet Dorn",
            targetTitle = "Proud and Strong",
            targetDurationMs = 0L,
            titleOf = { it.title },
            artistsOf = { t -> t.artists.map { it.name } },
            durationOf = { it.durationMs },
        )

        assertNull(match)
    }
}
