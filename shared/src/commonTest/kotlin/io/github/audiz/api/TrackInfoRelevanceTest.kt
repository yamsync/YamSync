package io.github.audiz.api

import io.github.audiz.models.TrackWikiSummary
import io.github.audiz.models.WikiSubject
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrackInfoRelevanceTest {
    @Test
    fun rejectsUnrelatedMusicianForUnknownArtist() {
        val stingSummary = TrackWikiSummary(
            title = "Стинг",
            extract = "Стинг (англ. Sting) — британский музыкант, певец и автор песен, лидер рок-группы The Police.",
            sourceName = "Википедия",
            subject = WikiSubject.ARTIST,
        )
        assertFalse(
            TrackInfoClient.isWikiSummaryRelevant(
                summary = stingSummary,
                expectedTitle = "Isier",
                artistHint = "Isier",
                subject = WikiSubject.ARTIST,
            )
        )
    }

    @Test
    fun rejectsSameTitleSongOrAlbumByDifferentArtist() {
        val milesDavisKindOfBlue = TrackWikiSummary(
            title = "Kind of Blue",
            extract = "Kind of Blue — студийный альбом американского джазового музыканта Майлза Дэвиса, вышедший в 1959 году.",
            sourceName = "Википедия",
            subject = WikiSubject.SONG,
        )
        assertFalse(
            TrackInfoClient.isWikiSummaryRelevant(
                summary = milesDavisKindOfBlue,
                expectedTitle = "Kind of Blue",
                artistHint = "Isier",
                subject = WikiSubject.SONG,
            )
        )
    }

    @Test
    fun acceptsTransliteratedRussianArtistAndSongArticles() {
        val stingSummary = TrackWikiSummary(
            title = "Стинг",
            extract = "Стинг (англ. Sting) — британский музыкант, певец и автор песен, лидер рок-группы The Police.",
            sourceName = "Википедия",
            subject = WikiSubject.ARTIST,
        )
        assertTrue(
            TrackInfoClient.isWikiSummaryRelevant(
                summary = stingSummary,
                expectedTitle = "Sting",
                artistHint = "Sting",
                subject = WikiSubject.ARTIST,
            )
        )

        val queenSong = TrackWikiSummary(
            title = "Богемская рапсодия",
            extract = "«Богемская рапсодия» (англ. Bohemian Rhapsody) — песня британской рок-группы Queen из альбома A Night at the Opera.",
            sourceName = "Википедия",
            subject = WikiSubject.SONG,
        )
        assertTrue(
            TrackInfoClient.isWikiSummaryRelevant(
                summary = queenSong,
                expectedTitle = "Bohemian Rhapsody",
                artistHint = "Queen",
                subject = WikiSubject.SONG,
            )
        )
    }

    @Test
    fun wholeTermMatchingPreventsSubstringFalsePositives() {
        assertFalse(TrackInfoClient.containsWholeTerm("A fair chair in the room", "Air"))
        assertTrue(TrackInfoClient.containsWholeTerm("French duo Air released Moon Safari", "Air"))
    }
}
