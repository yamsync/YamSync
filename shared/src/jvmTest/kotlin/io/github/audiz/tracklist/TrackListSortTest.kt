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
    fun defaultAndReversePreserveAndInvertOriginalOrder() {
        val defaultSort = TrackListSort()
        assertEquals(listOf("1", "2", "3", "4"), defaultSort.applyTo(sampleTracks).map { it.id })
        assertNull(defaultSort.shortBadge())

        val reverseSort = defaultSort.selectField(TrackListSortField.REVERSE)
        assertEquals(listOf("4", "3", "2", "1"), reverseSort.applyTo(sampleTracks).map { it.id })
        assertEquals("Обратный", reverseSort.shortBadge())

        val backToDefault = reverseSort.selectField(TrackListSortField.DEFAULT)
        assertEquals(listOf("1", "2", "3", "4"), backToDefault.applyTo(sampleTracks).map { it.id })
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
        assertEquals(listOf("1", "2", "3"), desc.applyTo(tracks).map { it.id })
        assertEquals("Исполнитель ↓", desc.shortBadge())
    }
}
