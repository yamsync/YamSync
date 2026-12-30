package io.github.audiz.player

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class LocalTrackResolverTest {
    @Test
    fun doesNotUseAnotherArtistsDownloadWithTheSameTitle() {
        val directory = createTempDirectory().toFile()
        try {
            val file = directory.resolve("LQ/Roger Sanchez/Roger Sanchez — Lost.m4a")
            file.parentFile.mkdirs()
            file.createNewFile()
            val resolver = LocalTrackResolver { directory.absolutePath }

            assertNull(resolver.findLocalTrackFile("52334482", "The Cranberries", "Lost"))
            assertFalse(resolver.isTrackDownloaded("The Cranberries", "Lost"))
            assertNull(resolver.getDownloadedTrackPath("", "Lost"))
            assertEquals(file.absolutePath, resolver.getDownloadedTrackPath("Roger Sanchez", "Lost"))
            assertEquals(file.absolutePath, resolver.findLocalTrackFile("local:${file.absolutePath}", "", ""))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun matchesNamesAsWrittenByTheDownloader() {
        val directory = createTempDirectory().toFile()
        try {
            val file = directory.resolve("HQ/Artist _ Band, Guest/Artist _ Band, Guest — Why_.flac")
            file.parentFile.mkdirs()
            file.createNewFile()
            val resolver = LocalTrackResolver { directory.absolutePath }

            assertEquals(file.absolutePath, resolver.getDownloadedTrackPath("Artist / Band, Guest", "Why?"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun formatTrackTitleAndTrackIdSuffixResolution() {
        assertEquals("Just Be (Radio Edit)", LocalTrackResolver.formatTrackTitle("Just Be", "Radio Edit"))
        assertEquals("Just Be (Radio Edit)", LocalTrackResolver.formatTrackTitle("Just Be (Radio Edit)", "Radio Edit"))
        assertEquals("Just Be", LocalTrackResolver.formatTrackTitle("Just Be", null))
        assertEquals("55555", LocalTrackResolver.extractTrackIdSuffix("Rammstein — Ohne Dich [55555]"))
        assertNull(LocalTrackResolver.extractTrackIdSuffix("Rammstein — Ohne Dich"))

        val directory = createTempDirectory().toFile()
        try {
            val baseFile = directory.resolve("LQ/Rammstein/Rammstein — Ohne Dich.m4a").apply {
                parentFile.mkdirs()
                createNewFile()
            }
            val suffixedFile = directory.resolve("LQ/Rammstein/Rammstein — Ohne Dich [55555].m4a").apply {
                createNewFile()
            }
            val versionedFile = directory.resolve("LQ/Tiësto/Tiësto — Just Be (Radio Edit).m4a").apply {
                parentFile.mkdirs()
                createNewFile()
            }
            val resolver = LocalTrackResolver { directory.absolutePath }

            assertEquals(suffixedFile.absolutePath, resolver.getDownloadedTrackPathById("55555"))
            assertEquals(suffixedFile.absolutePath, resolver.findLocalTrackFile("55555", "Rammstein", "Ohne Dich"))
            assertEquals(baseFile.absolutePath, resolver.findLocalTrackFile("51400683", "Rammstein", "Ohne Dich"))
            assertEquals(
                versionedFile.absolutePath,
                resolver.getDownloadedTrackPath("Tiësto", "Just Be", version = "Radio Edit")
            )
            assertNull(resolver.getDownloadedTrackPath("Tiësto", "Just Be", version = "Antillas Club Mix"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun matchesMultiArtistFilesInBothDirectionsAndRespectsPrimaryFallback() {
        val directory = createTempDirectory().toFile()
        try {
            val playerSavedCollab = directory.resolve("HQ/ArtistA, ArtistB/ArtistA, ArtistB — Collab.m4a").apply {
                parentFile.mkdirs()
                createNewFile()
            }
            val playlistSavedPrimary = directory.resolve("LQ/ArtistC/ArtistC — Shared Track.m4a").apply {
                parentFile.mkdirs()
                createNewFile()
            }
            val commaArtistCollab = directory.resolve("HQ/Tyler, The Creator, Kali Uchis/Tyler, The Creator, Kali Uchis — See You Again.m4a").apply {
                parentFile.mkdirs()
                createNewFile()
            }
            val resolver = LocalTrackResolver { directory.absolutePath }

            assertEquals(
                playerSavedCollab.absolutePath,
                resolver.getDownloadedTrackPathForArtists(listOf("ArtistA", "ArtistB"), "Collab")
            )
            assertNull(
                resolver.getDownloadedTrackPathForArtists(listOf("ArtistA"), "Collab"),
                "Solo track lookup must not steal a collab file"
            )
            assertEquals(
                playlistSavedPrimary.absolutePath,
                resolver.getDownloadedTrackPathForArtists(
                    listOf("ArtistC", "ArtistD"),
                    "Shared Track",
                    allowPrimaryArtistFallback = true
                )
            )
            assertNull(
                resolver.getDownloadedTrackPathForArtists(
                    listOf("ArtistC", "ArtistD"),
                    "Shared Track",
                    allowPrimaryArtistFallback = false
                )
            )
            assertEquals(
                commaArtistCollab.absolutePath,
                resolver.getDownloadedTrackPathForArtists(listOf("Tyler, The Creator", "Kali Uchis"), "See You Again")
            )
        } finally {
            directory.deleteRecursively()
        }
    }
}
