package io.github.audiz.likes

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LikedTracksStoreTest {

    @Test
    fun parsesExistingAndFutureProviderIdsOpenly() {
        assertEquals(ProviderTrackRef("ym", "51990337"), parseProviderTrackRef("51990337:25442"))
        assertEquals(ProviderTrackRef("yt", "dQw4w9WgXcQ"), parseProviderTrackRef("yt:dQw4w9WgXcQ"))
        assertEquals(ProviderTrackRef("sc", "123456"), parseProviderTrackRef("sc:123456"))
        assertEquals(ProviderTrackRef("vk", "100500_777"), parseProviderTrackRef("vk:100500_777"))
        assertEquals(
            ProviderTrackRef("ym", "51990337"),
            parseProviderTrackRef("local:/home/nout/Music/Artist — Song [51990337].mp3"),
        )
        assertNull(parseProviderTrackRef("local:/home/nout/Music/YouTube/Band/Band — Song.m4a"))
    }

    @Test
    fun crossServiceLikeMatchesLocalYouTubeYandexAndFutureVkTracks() = runBlocking {
        var persistedJson: String? = null
        val store = LikedTracksStore(
            scope = this,
            getMusicStoragePath = { "/virtual/music" },
            readStorage = { persistedJson },
            writeStorage = { _, content ->
                persistedJson = content
                true
            },
            nowMs = { 1_765_000_000L },
        )
        try {
            store.loadFromDisk()

            // 1. Пользователь лайкает локальный файл без внешнего ID
            val localTrack = FullTrackInfo(
                id = "local:/home/nout/Music/YouTube/Keep Shelly in Athens/Keep Shelly in Athens — I Love You.m4a",
                title = "I Love You",
                artists = listOf(FullArtistInfo(0L, "Keep Shelly in Athens")),
            )
            store.like(localTrack)
            store.flushNow()

            assertTrue(store.isLiked(localTrack))

            // 2. Этот же трек из поиска YouTube ("- Topic", иной источник) сразу определяется как лайкнутый
            val ytTrack = FullTrackInfo(
                id = "yt:abcXYZ_01",
                title = "I Love You",
                artists = listOf(FullArtistInfo(0L, "Keep Shelly in Athens - Topic")),
                durationMs = 240_000L,
            )
            assertTrue(store.isLiked(ytTrack))
            assertTrue(store.linkProviderIdsIfMatched(ytTrack))

            // 3. В будущем добавляется условный сервис VK — трек совпадает по метаданным и дописывает vk ID без дубля
            val futureVkTrack = FullTrackInfo(
                id = "vk:12345_67890",
                title = "I Love You",
                artists = listOf(FullArtistInfo(0L, "Keep Shelly in Athens")),
            )
            assertTrue(store.isLiked(futureVkTrack))
            assertTrue(store.linkProviderIdsIfMatched(futureVkTrack))
            assertEquals(1, store.count)

            val stored = store.findEntry(trackId = "vk:12345_67890")
            assertNotNull(stored)
            assertEquals("abcXYZ_01", stored.sourceIds["yt"])
            assertEquals("12345_67890", stored.sourceIds["vk"])

            // 4. Чтение после перезапуска полностью восстанавливает компактный реестр и все привязки
            store.flushNow()
            assertNotNull(persistedJson)
            val restoredStore = LikedTracksStore(
                scope = this,
                getMusicStoragePath = { "/virtual/music" },
                readStorage = { persistedJson },
                writeStorage = { _, _ -> true },
            )
            try {
                restoredStore.loadFromDisk()
                assertEquals(1, restoredStore.count)
                assertTrue(restoredStore.isLiked(localTrack))
                assertTrue(restoredStore.isLiked(ytTrack))
                assertTrue(restoredStore.isLiked(futureVkTrack))
                assertFalse(
                    restoredStore.isLiked(
                        FullTrackInfo(
                            id = "yt:other",
                            title = "I Love You",
                            version = "Remix",
                            artists = listOf(FullArtistInfo(0L, "Keep Shelly in Athens")),
                        )
                    )
                )
            } finally {
                restoredStore.close()
            }
        } finally {
            store.close()
        }
    }

    @Test
    fun syncMergePreservesExistingSourceIdsAndTimestamps() = runBlocking {
        val store = LikedTracksStore(
            scope = this,
            getMusicStoragePath = { "/virtual/music" },
            readStorage = { null },
            writeStorage = { _, _ -> true },
            nowMs = { 5_000L },
        )
        try {
            store.loadFromDisk()

            store.like(
                FullTrackInfo(
                    id = "yt:vid1",
                    title = "Track One",
                    artists = listOf(FullArtistInfo(0L, "Artist A")),
                )
            )
            val ymSynced = FullTrackInfo(
                id = "999888",
                title = "Track One",
                artists = listOf(FullArtistInfo(1L, "Artist A")),
                albums = listOf(FullAlbumInfo(10L, "Album X", year = 2021, genre = "indie")),
                durationMs = 215_000L,
            ).toLikedTrackEntry(likedAt = 9_000L)

            store.mergeSyncedEntries(listOf(ymSynced))
            assertEquals(1, store.count)

            val entry = store.findEntry(trackId = "999888")
            assertNotNull(entry)
            assertEquals("vid1", entry.sourceIds["yt"])
            assertEquals("999888", entry.sourceIds["ym"])
            assertEquals("indie", entry.genre)
            assertEquals(2021, entry.year)
            assertEquals(5_000L, entry.likedAt)
        } finally {
            store.close()
        }
    }
}
