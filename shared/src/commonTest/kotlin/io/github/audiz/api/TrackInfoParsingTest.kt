package io.github.audiz.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackInfoParsingTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parseYandexTrackMetaExtractsRichFieldsAndFiltersInternalDisclaimers() {
        val obj = json.parseToJsonElement(
            """
            {
              "id": "12345",
              "title": "Test Song",
              "version": "Radio Edit",
              "durationMs": 210000,
              "fileSize": 5242880,
              "contentWarning": "explicit",
              "trackSource": "OWN",
              "lyricsAvailable": true,
              "lyricsInfo": {
                "hasAvailableSyncLyrics": true,
                "hasAvailableTextLyrics": true
              },
              "disclaimers": ["explicit", "modal", "foreignAgent"],
              "metaData": {
                "lyricist": "Author One",
                "composer": "Composer Two"
              },
              "major": { "name": "Universal" },
              "artists": [{ "id": 10, "name": "Main Artist" }],
              "albums": [
                {
                  "id": 100,
                  "title": "Main Album",
                  "type": "album",
                  "year": 2024,
                  "releaseDate": "2024-05-10T00:00:00+03:00",
                  "genre": "electronic",
                  "likesCount": 15400,
                  "trackCount": 12,
                  "trackPosition": { "volume": 2, "index": 4 },
                  "labels": [{ "name": "Main Label" }]
                },
                {
                  "id": 200,
                  "title": "Deluxe Edition",
                  "type": "compilation",
                  "year": 2025
                },
                {
                  "id": 100,
                  "title": "Main Album"
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val meta = TrackInfoClient.parseYandexTrackMeta(obj)
        assertEquals("Test Song", meta.title)
        assertEquals("Radio Edit", meta.version)
        assertEquals("album", meta.albumType)
        assertEquals(15400, meta.albumLikesCount)
        assertEquals(2, meta.discNumber)
        assertEquals(4, meta.trackPosition)
        assertEquals(12, meta.albumTrackCount)
        assertTrue(meta.isExplicit)
        assertEquals(true, meta.lyricsAvailable)
        assertEquals(true, meta.hasSyncedLyrics)
        assertEquals("Author One", meta.lyricist)
        assertEquals("Composer Two", meta.composer)
        assertEquals(listOf("Есть пометка закона"), meta.disclaimers)
        assertEquals(1, meta.otherAlbums.size)
        assertEquals(200L, meta.otherAlbums.first().id)
        assertEquals("Deluxe Edition", meta.otherAlbums.first().title)
        assertEquals(listOf("Main Label", "Universal"), meta.labels)
    }

    @Test
    fun parseYandexArtistBriefInfoExtractsLikesListenersCountsAndLinks() {
        val obj = json.parseToJsonElement(
            """
            {
              "artist": {
                "id": 77,
                "name": "Cool Band",
                "genres": ["rock", "indie"]
              },
              "ratings": { "likesCount": 182500 },
              "stats": {
                "lastMonthListeners": 1250000,
                "lastMonthListenersDelta": 14500
              },
              "counts": { "tracks": 142, "directAlbums": 12 },
              "links": [
                { "title": "Telegram", "href": "https://t.me/coolband", "type": "telegram" },
                { "title": "Broken", "href": "javascript:void(0)", "type": "other" }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val brief = TrackInfoClient.parseYandexArtistBriefInfo(obj, 77L, "Fallback")
        val profile = brief.profile
        assertNotNull(profile)
        assertEquals(182500, profile.likesCount)
        assertEquals(1250000L, profile.monthListeners)
        assertEquals(14500L, profile.monthListenersDelta)
        assertEquals(142, profile.tracksCount)
        assertEquals(12, profile.albumsCount)
        assertEquals(listOf("rock", "indie"), profile.genres)
        assertEquals(1, profile.links.size)
        assertEquals("https://t.me/coolband", profile.links.first().url)
    }

    @Test
    fun parseYandexTrackSupplementExtractsDescriptionAndVideos() {
        val obj = json.parseToJsonElement(
            """
            {
              "description": "Recorded live in Berlin.",
              "videos": [
                { "title": "Official Video", "provider": "youtube", "providerVideoId": "dQw4w9WgXcQ" },
                { "title": "Direct", "url": "https://music.yandex.ru/video/1", "provider": "yandex" }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val sup = TrackInfoClient.parseYandexTrackSupplement(obj)
        assertEquals("Recorded live in Berlin.", sup.description)
        assertEquals(2, sup.videos.size)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", sup.videos[0].url)
        assertEquals("https://music.yandex.ru/video/1", sup.videos[1].url)
        assertNull(sup.hasLyrics)
    }
}
