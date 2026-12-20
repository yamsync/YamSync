package io.github.audiz.external.youtube

import io.ktor.client.HttpClient
import kotlin.test.Test
import kotlin.test.assertEquals

class YouTubeTrackMetadataNormalizerTest {

    @Test
    fun stripsDuplicateArtistPrefixAndVideoNoise() {
        val r1 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "2 Unlimited - No Limit (Rap Version) (Official Music Video)",
            rawArtists = listOf("2 Unlimited"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("2 Unlimited"), r1.artists)
        assertEquals("No Limit (Rap Version)", r1.title)

        val r2 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Mr.Kitty - After Dark",
            rawArtists = listOf("Mr.Kitty Official"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("Mr.Kitty"), r2.artists)
        assertEquals("After Dark", r2.title)

        val r3 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Taylor Dayne - Tell It to My Heart",
            rawArtists = listOf("taylordayne"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("Taylor Dayne"), r3.artists)
        assertEquals("Tell It to My Heart", r3.title)

        val r4 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Evanescence – Who Will You Follow (Official Music Video)",
            rawArtists = listOf("Evanescence"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("Evanescence"), r4.artists)
        assertEquals("Who Will You Follow", r4.title)

        val r5 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Apocalyptica - 'Until It Sleeps'",
            rawArtists = listOf("Apocalyptica"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("Apocalyptica"), r5.artists)
        assertEquals("Until It Sleeps", r5.title)

        val r6 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Daughtry - Separate Ways (Worlds Apart) (Official Music Video) ft. Lzzy Hale ft. Lzzy Hale",
            rawArtists = listOf("Daughtry"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("Daughtry"), r6.artists)
        assertEquals("Separate Ways (Worlds Apart) ft. Lzzy Hale", r6.title)

        val r7 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Robert Parker - Running Wild",
            rawArtists = listOf("Robert Parker (Official)"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("Robert Parker"), r7.artists)
        assertEquals("Running Wild", r7.title)
    }

    @Test
    fun extractsRealArtistFromLabelAndUnofficialChannels() {
        val cases = listOf(
            Triple("Better Noise Music", "DIAMANTE - Had Enough (Official Video)", "DIAMANTE" to "Had Enough"),
            Triple("SUMERIAN", "Nita Strauss - The Wolf You Feed ft. Alissa White-Gluz (Official Music Video)", "Nita Strauss" to "The Wolf You Feed ft. Alissa White-Gluz"),
            Triple("CascineLabel", "Keep Shelly In Athens - Bendable", "Keep Shelly In Athens" to "Bendable"),
            Triple("Athenian Aura Recordings", "Keep Shelly in Athens - Seattle", "Keep Shelly in Athens" to "Seattle"),
            Triple("Friends of Friends Music", "Keep Shelly In Athens - Fractals", "Keep Shelly In Athens" to "Fractals"),
            Triple("sourc0r", "Chicane feat. Moya Brennan - Saltwater (Original Radio Edit)", "Chicane feat. Moya Brennan" to "Saltwater (Original Radio Edit)"),
            Triple("TiGiDi", "ATB - Dedicated [HD]", "ATB" to "Dedicated"),
            Triple("aramis-schultz", "Tears For Fears -  Everybody Wants To Rule The World", "Tears For Fears" to "Everybody Wants To Rule The World"),
            Triple("SmilaxPublishing", "Robert Miles - Dreamland - In The Dawn", "Robert Miles" to "Dreamland - In The Dawn"),
            Triple("Lazerdiscs Records", "02 - Volt Age feat. Jakob Betke - Black Ice", "Volt Age feat. Jakob Betke" to "Black Ice"),
            Triple("Audiotree", "New Constellations - Hot Blooded | Audiotree Live", "New Constellations" to "Hot Blooded | Audiotree Live"),
        )

        for ((channel, rawTitle, expected) in cases) {
            val result = YouTubeTrackMetadataNormalizer.normalize(
                rawTitle = rawTitle,
                rawArtists = listOf(channel),
                isTrustedArtist = false,
                wasTopic = false,
                hasAlbum = false,
            )
            assertEquals(listOf(expected.first), result.artists, "artist mismatch for $channel | $rawTitle")
            assertEquals(expected.second, result.title, "title mismatch for $channel | $rawTitle")
        }
    }

    @Test
    fun extractsOriginalArtistWhenRemixerChannelUploadsRemix() {
        val cases = listOf(
            Triple("Gravagerz", "Tom Odell - best day of my life (Gravagerz REMIX)", "Tom Odell" to "best day of my life (Gravagerz REMIX)"),
            Triple("The Midnight", "SYML - Clean Eyes (The Midnight Remix)", "SYML" to "Clean Eyes (The Midnight Remix)"),
            Triple("Black Coffee", "Billie Eilish - CHIHIRO (Black Coffee Remix)", "Billie Eilish" to "CHIHIRO (Black Coffee Remix)"),
            Triple("Kalax✨", "Frankmusik - Closer (Kalax Remix)", "Frankmusik" to "Closer (Kalax Remix)"),
            Triple("SRY4U", "Linkin Park - Numb (SRY4U FLIP)", "Linkin Park" to "Numb (SRY4U FLIP)"),
        )

        for ((channel, rawTitle, expected) in cases) {
            val result = YouTubeTrackMetadataNormalizer.normalize(
                rawTitle = rawTitle,
                rawArtists = listOf(channel),
                isTrustedArtist = false,
                wasTopic = false,
                hasAlbum = false,
            )
            assertEquals(listOf(expected.first), result.artists, "artist mismatch for $channel | $rawTitle")
            assertEquals(expected.second, result.title, "title mismatch for $channel | $rawTitle")
        }
    }

    @Test
    fun stripsVideoNoiseWhilePreservingMusicalModifiers() {
        val r1 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "(I Just) Died In Your Arms (Official Music Video)",
            rawArtists = listOf("Cutting Crew"),
            isTrustedArtist = true,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals("(I Just) Died In Your Arms", r1.title)

        val r2 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Children (Guitar Mix) (Audio)",
            rawArtists = listOf("Robert Miles"),
            isTrustedArtist = true,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals("Children (Guitar Mix)", r2.title)

        val r3 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Nothing Breaks Like a Heart (Official Video) (feat. Miley Cyrus)",
            rawArtists = listOf("Mark Ronson"),
            isTrustedArtist = true,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals("Nothing Breaks Like a Heart (feat. Miley Cyrus)", r3.title)

        val r4 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Dreams (Dir: Peter Scammell) (Official Music Video)",
            rawArtists = listOf("The Cranberries"),
            isTrustedArtist = true,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals("Dreams", r4.title)

        val r5 = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "02 - Running In The Night (feat. Ollie Wride) **Album OUT NOW**",
            rawArtists = listOf("FM-84"),
            isTrustedArtist = false,
            wasTopic = false,
            hasAlbum = false,
        )
        assertEquals(listOf("FM-84"), r5.artists)
        assertEquals("Running In The Night (feat. Ollie Wride)", r5.title)
    }

    @Test
    fun doesNotBreakLegitimateTitlesWithDashes() {
        val untrustedSafeCases = listOf(
            Triple("Solar Fields", "Phase 09 - Sombrero (2021 Remaster)", "Solar Fields" to "Phase 09 - Sombrero (2021 Remaster)"),
            Triple("Miracle of Sound", "Valhalla Calling - War Chant", "Miracle of Sound" to "Valhalla Calling - War Chant"),
            Triple("John Murphy", "In the House - In a Heartbeat", "John Murphy" to "In the House - In a Heartbeat"),
            Triple("Roxette", "Listen to Your Heart - Swedish Single Edit", "Roxette" to "Listen to Your Heart - Swedish Single Edit"),
            Triple("Sade", "No Ordinary Love - Official - 1992", "Sade" to "No Ordinary Love - Official - 1992"),
            Triple("Enigma", "Sadeness - Part i (Official Video)", "Enigma" to "Sadeness - Part i"),
            Triple("Savage Garden", "Truly Madly Deeply (Official Video - Australian Version)", "Savage Garden" to "Truly Madly Deeply (Official Video - Australian Version)"),
            Triple("Schola Gregoriana Mediolanensis", "Da pacem, Domine - III modo", "Schola Gregoriana Mediolanensis" to "Da pacem, Domine - III modo"),
            Triple("SoulHikers", "Now We Are Free - Gladiator / SoulHikers Cover", "SoulHikers" to "Now We Are Free - Gladiator / SoulHikers Cover"),
            Triple("@ClubColdplayer", "Always In My Head - Coldplay Live", "@ClubColdplayer" to "Always In My Head - Coldplay Live"),
            Triple("I LOVE TRANCE", "Goodbye Robert... Robert Miles — In My Dreams (R. Driversky RemiX)", "I LOVE TRANCE" to "Goodbye Robert... Robert Miles — In My Dreams (R. Driversky RemiX)"),
        )

        for ((artist, rawTitle, expected) in untrustedSafeCases) {
            val result = YouTubeTrackMetadataNormalizer.normalize(
                rawTitle = rawTitle,
                rawArtists = listOf(artist),
                isTrustedArtist = false,
                wasTopic = false,
                hasAlbum = false,
            )
            assertEquals(listOf(expected.first), result.artists, "must not break artist for $artist | $rawTitle")
            assertEquals(expected.second, result.title, "must not break title for $artist | $rawTitle")
        }

        // Trusted artist / Topic / Album must never have artist overwritten by a non-matching dash prefix.
        val trusted = YouTubeTrackMetadataNormalizer.normalize(
            rawTitle = "Leben - I Feel You (feat. Peter Heppner)",
            rawArtists = listOf("Schiller - Topic"),
            isTrustedArtist = true,
            wasTopic = true,
            hasAlbum = true,
        )
        assertEquals(listOf("Schiller"), trusted.artists)
        assertEquals("Leben - I Feel You (feat. Peter Heppner)", trusted.title)
    }

    @Test
    fun parseRadioResponseNormalizesWebChannelUploadAndPreservesTrustedTopicTrack() {
        val webNextJson = """
            {
              "contents": {
                "twoColumnWatchNextResults": {
                  "playlist": {
                    "playlist": {
                      "contents": [
                        {
                          "playlistPanelVideoRenderer": {
                            "videoId": "RvXkYUxKVrE",
                            "title": { "simpleText": "DIAMANTE - Had Enough (Official Video)" },
                            "longBylineText": {
                              "runs": [
                                { "text": "Better Noise Music", "navigationEndpoint": { "browseEndpoint": { "browseId": "UC123" } } }
                              ]
                            },
                            "lengthText": { "simpleText": "3:40" }
                          }
                        },
                        {
                          "playlistPanelVideoRenderer": {
                            "videoId": "PFTO4lQwdnY",
                            "title": { "simpleText": "Leben - I Feel You (feat. Peter Heppner)" },
                            "longBylineText": {
                              "runs": [
                                { "text": "Schiller - Topic", "navigationEndpoint": { "browseEndpoint": { "browseId": "UC456" } } }
                              ]
                            },
                            "lengthText": { "simpleText": "4:08" }
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val client = YouTubeMusicClient(getHttpClient = { HttpClient() })
        val tracks = client.parseRadioResponse(webNextJson, limit = 10)

        assertEquals(2, tracks.size)
        assertEquals("DIAMANTE", tracks[0].artists.first().name)
        assertEquals("Had Enough", tracks[0].title)
        assertEquals("Schiller", tracks[1].artists.first().name)
        assertEquals("Leben - I Feel You (feat. Peter Heppner)", tracks[1].title)
    }
}
