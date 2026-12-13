package io.github.audiz.external.youtube

import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.isExternalMediaUrl
import io.github.audiz.external.isYouTubeTrackId
import io.ktor.client.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YouTubeMusicClientTest {

    @Test
    fun parsesYouTubeMusicSearchResponse() {
        val sampleJson = """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "content": {
                          "sectionListRenderer": {
                            "contents": [
                              {
                                "musicShelfRenderer": {
                                  "contents": [
                                    {
                                      "musicResponsiveListItemRenderer": {
                                        "playlistItemData": { "videoId": "dQw4w9WgXcQ" },
                                        "thumbnail": {
                                          "musicThumbnailRenderer": {
                                            "thumbnail": {
                                              "thumbnails": [
                                                { "url": "https://lh3.googleusercontent.com/abc=w60-h60-l90-rj" },
                                                { "url": "https://lh3.googleusercontent.com/abc=w120-h120-l90-rj" }
                                              ]
                                            }
                                          }
                                        },
                                        "flexColumns": [
                                          {
                                            "musicResponsiveListItemFlexColumnRenderer": {
                                              "text": { "runs": [ { "text": "Nobody" } ] }
                                            }
                                          },
                                          {
                                            "musicResponsiveListItemFlexColumnRenderer": {
                                              "text": {
                                                "runs": [
                                                  { "text": "Песня" },
                                                  { "text": " • " },
                                                  {
                                                    "text": "Kip Shelley & Athens",
                                                    "navigationEndpoint": {
                                                      "browseEndpoint": {
                                                        "browseId": "UC123",
                                                        "browseEndpointContextSupportedData": {
                                                          "browseEndpointContextMusicConfig": {
                                                            "pageType": "MUSIC_PAGE_TYPE_ARTIST"
                                                          }
                                                        }
                                                      }
                                                    }
                                                  },
                                                  { "text": " • " },
                                                  { "text": "3:42" }
                                                ]
                                              }
                                            }
                                          }
                                        ]
                                      }
                                    }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val client = YouTubeMusicClient(getHttpClient = { HttpClient() })
        val tracks = client.parseSearchResponse(sampleJson)

        assertEquals(1, tracks.size)
        val track = tracks.first()
        assertEquals("yt:dQw4w9WgXcQ", track.id)
        assertEquals("Nobody", track.title)
        assertEquals("Kip Shelley & Athens", track.artists.first().name)
        assertEquals(222_000L, track.durationMs)
        assertEquals("https://lh3.googleusercontent.com/abc=w600-h600-l90-rj", track.coverUri)
    }

    @Test
    fun ignoresRussianCompositionLabelAndExtractsArtistAndAlbum() {
        val sampleJson = """
            {
              "contents": {
                "tabbedSearchResultsRenderer": {
                  "tabs": [
                    {
                      "tabRenderer": {
                        "content": {
                          "sectionListRenderer": {
                            "contents": [
                              {
                                "musicShelfRenderer": {
                                  "contents": [
                                    {
                                      "musicResponsiveListItemRenderer": {
                                        "playlistItemData": { "videoId": "abc123XYZ00" },
                                        "flexColumns": [
                                          {
                                            "musicResponsiveListItemFlexColumnRenderer": {
                                              "text": { "runs": [ { "text": "Nobody" } ] }
                                            }
                                          },
                                          {
                                            "musicResponsiveListItemFlexColumnRenderer": {
                                              "text": {
                                                "runs": [
                                                  { "text": "Композиция" },
                                                  { "text": " • " },
                                                  { "text": "Keep Shelly in Athens" },
                                                  { "text": " • " },
                                                  { "text": "Now I'm Ready" },
                                                  { "text": " • " },
                                                  { "text": "5:21" }
                                                ]
                                              }
                                            }
                                          }
                                        ]
                                      }
                                    }
                                  ]
                                }
                              }
                            ]
                          }
                        }
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val client = YouTubeMusicClient(getHttpClient = { HttpClient() })
        val track = client.parseSearchResponse(sampleJson).single()
        assertEquals("Nobody", track.title)
        assertEquals("Keep Shelly in Athens", track.artists.first().name)
        assertEquals("Now I'm Ready", track.albums.firstOrNull()?.title)
        assertEquals(321_000L, track.durationMs)
    }

    @Test
    fun parsesDurationsAndExternalIds() {
        assertEquals(222_000L, YouTubeMusicClient.parseDurationMs("3:42"))
        assertEquals(3_735_000L, YouTubeMusicClient.parseDurationMs("1:02:15"))
        assertEquals(0L, YouTubeMusicClient.parseDurationMs("invalid"))

        assertTrue(isYouTubeTrackId("yt:abc123"))
        assertFalse(isYouTubeTrackId("123456"))
        assertEquals("abc123", extractYouTubeVideoId("yt:abc123"))
        assertNull(extractYouTubeVideoId("123456"))

        assertTrue(isExternalMediaUrl("https://rr1---sn-abc.googlevideo.com/videoplayback?id=1"))
        assertTrue(isExternalMediaUrl("https://lh3.googleusercontent.com/xyz=w600-h600"))
        assertFalse(isExternalMediaUrl("https://avatars.yandex.net/get-music-content/1/2/400x400"))
    }
}
