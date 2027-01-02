package io.github.audiz.tracklist

import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrackListSortTest {

    private val sampleTracks = listOf(
        FullTrackInfo(id = "1", title = "Wicked Game", artists = listOf(FullArtistInfo(1, "Chris Isaak"))),
        FullTrackInfo(id = "2", title = "Animal Instinct", artists = listOf(FullArtistInfo(2, "The Cranberries"))),
        FullTrackInfo(id = "3", title = "Ohne Dich", artists = listOf(FullArtistInfo(3, "Rammstein"))),
        FullTrackInfo(id = "4", title = "Animal", artists = listOf(FullArtistInfo(4, "Def Leppard")))
    )

    @Test
    fun defaultTogglesBetweenOriginalAndReversedOrder() {
        val defaultSort = TrackListSort()
        assertEquals(listOf("1", "2", "3", "4"), defaultSort.applyTo(sampleTracks).map { it.id })
        assertNull(defaultSort.shortBadge())

        // Повторный клик по «По умолчанию» включает обратный порядок
        val reverseSort = defaultSort.selectField(TrackListSortField.DEFAULT)
        assertEquals(listOf("4", "3", "2", "1"), reverseSort.applyTo(sampleTracks).map { it.id })
        assertEquals("Обратный", reverseSort.shortBadge())

        // Ещё один клик возвращает исходный порядок
        val backToDefault = reverseSort.selectField(TrackListSortField.DEFAULT)
        assertEquals(listOf("1", "2", "3", "4"), backToDefault.applyTo(sampleTracks).map { it.id })
        assertNull(backToDefault.shortBadge())

        // Переход с другого режима на «По умолчанию» всегда начинает с исходного порядка
        val fromArtist = TrackListSort().selectField(TrackListSortField.ARTIST).selectField(TrackListSortField.DEFAULT)
        assertEquals(listOf("1", "2", "3", "4"), fromArtist.applyTo(sampleTracks).map { it.id })
        assertNull(fromArtist.shortBadge())
    }

    @Test
    fun titleSortSupportsAscendingAndDescendingToggle() {
        val asc = TrackListSort().selectField(TrackListSortField.TITLE)
        assertEquals(listOf("4", "2", "3", "1"), asc.applyTo(sampleTracks).map { it.id })
        assertEquals("Название ↑", asc.shortBadge())

        val desc = asc.selectField(TrackListSortField.TITLE)
        assertEquals(listOf("1", "3", "2", "4"), desc.applyTo(sampleTracks).map { it.id })
        assertEquals("Название ↓", desc.shortBadge())
    }

    @Test
    fun artistSortOrdersByArtistThenTitleAndTogglesDirection() {
        val tracks = listOf(
            FullTrackInfo(id = "1", title = "Zebra", artists = listOf(FullArtistInfo(1, "Beta"))),
            FullTrackInfo(id = "2", title = "Beta Song", artists = listOf(FullArtistInfo(2, "Alpha"))),
            FullTrackInfo(id = "3", title = "Alpha Song", artists = listOf(FullArtistInfo(2, "Alpha")))
        )
        val asc = TrackListSort().selectField(TrackListSortField.ARTIST)
        assertEquals(listOf("3", "2", "1"), asc.applyTo(tracks).map { it.id })
        assertEquals("Исполнитель ↑", asc.shortBadge())

        val desc = asc.selectField(TrackListSortField.ARTIST)
        // Артисты идут Я → А (Beta, затем Alpha), но треки внутри одного артиста остаются А → Я (Alpha Song, затем Beta Song)
        assertEquals(listOf("1", "3", "2"), desc.applyTo(tracks).map { it.id })
        assertEquals("Исполнитель ↓", desc.shortBadge())
    }

    @Test
    fun cyrillicYoSortsNearYeNotAfterYa() {
        val tracks = listOf(
            FullTrackInfo(id = "ya", title = "Яблоко", artists = listOf(FullArtistInfo(1, "Яна"))),
            FullTrackInfo(id = "yo", title = "Ёлка", artists = listOf(FullArtistInfo(2, "Ёлка"))),
            FullTrackInfo(id = "d", title = "Дом", artists = listOf(FullArtistInfo(3, "ДДТ"))),
            FullTrackInfo(id = "zh", title = "Жизнь", artists = listOf(FullArtistInfo(4, "Жуки")))
        )
        val asc = TrackListSort().selectField(TrackListSortField.TITLE)
        assertEquals(listOf("d", "yo", "zh", "ya"), asc.applyTo(tracks).map { it.id })

        val desc = asc.selectField(TrackListSortField.TITLE)
        assertEquals(listOf("ya", "zh", "yo", "d"), desc.applyTo(tracks).map { it.id })
    }

    @Test
    fun diacriticsLeadingPunctuationAndNaturalNumbersSortProperly() {
        val tracks = listOf(
            FullTrackInfo(id = "paren", title = "(Don't Fear) the Reaper", artists = listOf(FullArtistInfo(1, "_Of The Wand & The Moon_"))),
            FullTrackInfo(id = "num10", title = "Track 10", artists = listOf(FullArtistInfo(2, "Röyksopp"))),
            FullTrackInfo(id = "num2", title = "Track 2", artists = listOf(FullArtistInfo(3, "Rammstein"))),
            FullTrackInfo(id = "mylene", title = "California", artists = listOf(FullArtistInfo(4, "Mylène Farmer"))),
            FullTrackInfo(id = "nfd", title = "Just Be", artists = listOf(FullArtistInfo(5, "Tie\u0308sto"))),
            FullTrackInfo(id = "rz", title = "Zeta", artists = listOf(FullArtistInfo(6, "Rz Band")))
        )

        val byTitle = TrackListSort().selectField(TrackListSortField.TITLE)
        assertEquals(
            listOf("mylene", "paren", "nfd", "num2", "num10", "rz"),
            byTitle.applyTo(tracks).map { it.id }
        )

        val byArtist = TrackListSort().selectField(TrackListSortField.ARTIST)
        // Mylène (mylene) -> _Of The Wand... (of...) -> Rammstein -> Röyksopp (royksopp) -> Rz Band -> Tiësto (tiesto)
        assertEquals(
            listOf("mylene", "paren", "num2", "num10", "rz", "nfd"),
            byArtist.applyTo(tracks).map { it.id }
        )
    }

    @Test
    fun largeLibraryPrecomputedSortMatchesExpectedOrdering() {
        val tracks = List(5_000) { i ->
            FullTrackInfo(
                id = "id_$i",
                title = "Song ${(5_000 - i) % 100}",
                version = if (i % 3 == 0) "Remix" else null,
                artists = listOf(FullArtistInfo(i.toLong(), "Artist ${(i * 37) % 250}")),
            )
        }
        val byTitle = TrackListSort(TrackListSortField.TITLE, ascending = true).applyTo(tracks)
        assertEquals(5_000, byTitle.size)
        for (i in 1 until byTitle.size) {
            val prev = byTitle[i - 1]
            val cur = byTitle[i]
            val titleCmp = compareTrackSortKeys(prev.title, cur.title)
            if (titleCmp == 0) {
                val verCmp = compareTrackSortKeys(prev.version.orEmpty(), cur.version.orEmpty())
                if (verCmp == 0) {
                    val artCmp = compareTrackSortKeys(
                        prev.artists.firstOrNull()?.name.orEmpty(),
                        cur.artists.firstOrNull()?.name.orEmpty()
                    )
                    kotlin.test.assertTrue(artCmp <= 0)
                } else {
                    kotlin.test.assertTrue(verCmp <= 0)
                }
            } else {
                kotlin.test.assertTrue(titleCmp < 0)
            }
        }
    }
}
