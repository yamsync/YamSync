package io.github.audiz

import io.github.audiz.models.*
import io.github.audiz.sync.YamSyncDiffEngine
import kotlin.test.*

class YamSyncDiffEngineStemTest {
    private fun t(file: String, artist: String, title: String) =
        YamSyncTrack(fileName = file, artist = artist, title = title, durationMs = 200_000,
            checksum = "${artist.lowercase()}_${title.lowercase()}")

    private fun pl(id: String, vararg tr: YamSyncTrack) = YamSyncPlaylist(id = id, title = "P", tracks = tr.toList())
    private fun man(p: YamSyncPlaylist, avail: List<YamSyncTrack>) =
        YamSyncManifest(device = YamSyncDevice("d", "d", "x"), playlists = listOf(p), availableFiles = avail)

    @Test
    fun prScenario_bothSongsStayAndOnlyFlacIsMissing() {
        val pcToxicity = t("01.mp3", "System of a Down", "Toxicity")
        val phoneToxicity = t("Toxicity.mp3", "System Of A Down", "Toxicity ")
            .copy(checksum = "other_hash")
        val phoneSober = t("01.flac", "Tool", "Sober")
        val local = man(pl("l", pcToxicity), listOf(pcToxicity))
        val remote = man(pl("r", phoneToxicity, phoneSober), listOf(phoneToxicity, phoneSober))
        val diffs = YamSyncDiffEngine.calculateDiff(local, remote)
        val merged = YamSyncDiffEngine.mergePlaylists(diffs)
        assertEquals(2, merged[0].tracks.size, "both songs must stay")
        val missing = YamSyncDiffEngine.findMissingFiles(merged, listOf(pcToxicity), listOf(phoneToxicity, phoneSober))
        assertEquals(listOf("01.flac"), missing.map { it.fileName })
    }

    @Test
    fun missingCheck_pc01mp3IsNotTakenFor01flac() {
        val pc = t("01.mp3", "System of a Down", "Toxicity")
        val sober = t("01.flac", "Tool", "Sober")
        val m = YamSyncDiffEngine.findMissingFiles(listOf(pl("m", sober)), listOf(pc), listOf(sober))
        assertEquals(listOf("01.flac"), m.map { it.fileName })
    }

    @Test
    fun regression_sameStemDifferentExt_sameTags() {
        val a = t("Numb.mp3", "Linkin Park", "Numb")
        val b = t("Numb.flac", "Linkin Park", "Numb")
        assertTrue(YamSyncDiffEngine.areTracksMatching(a, b))
    }

    @Test
    fun regression_sameStemDifferentExt_tagsSpelledDifferently() {
        val a = t("Linkin Park - Numb.mp3", "Linkin Park", "Numb")
        val b = t("Linkin Park - Numb.flac", "Linkin Park feat. Jay-Z", "Numb (Remastered)")
        val m = YamSyncDiffEngine.calculateDiff(
            man(pl("l", a), listOf(a)), man(pl("r", b), listOf(b))
        )
        assertEquals(YamSyncDiffState.IDENTICAL, m[0].state)
    }

    @Test
    fun regression_sameStemDifferentExt_oneSideUntagged() {
        val a = t("Numb.mp3", "Linkin Park", "Numb")
        val b = YamSyncTrack(fileName = "Numb.flac", artist = "Unknown Artist", title = "Numb", checksum = "unknown artist_numb")
        assertTrue(YamSyncDiffEngine.areTracksMatching(a, b))
    }

    @Test
    fun mergeReplaceKeepsIndexConsistent() {
        val a = t("01.mp3", "A", "One").copy(durationMs = 0, fileSize = 0)
        val aBetter = t("One.mp3", "A", "One").copy(checksum = "")
        val c = t("01.flac", "C", "Three")
        val merged = YamSyncDiffEngine.mergePlaylists(listOf(YamSyncPlaylistDiff(
            playlistId = "x", title = "P", state = YamSyncDiffState.MODIFIED,
            localPlaylist = pl("l", a), remotePlaylist = pl("r", aBetter, c),
            localOnlyTracks = emptyList(), remoteOnlyTracks = emptyList(), commonTracks = emptyList(),
            resolution = YamSyncResolution.MERGE_ALL)))
        assertEquals(2, merged[0].tracks.size)
    }

    @Test
    fun sameStemDifferentExt_shortConflictingTagsDoNotFalseMatch() {
        val a = t("01.mp3", "X", "A")
        val b = t("01.flac", "Y", "B")
        assertFalse(YamSyncDiffEngine.areTracksMatching(a, b))
        val missing = YamSyncDiffEngine.findMissingFiles(listOf(pl("m", b)), listOf(a), listOf(b))
        assertEquals(listOf("01.flac"), missing.map { it.fileName })
    }

    @Test
    fun sameLongStemDifferentExt_conflictingTagsDoNotFalseMatch() {
        val a = t("greatest_hits_2024_disc1_bonus_01.mp3", "Muse", "Time")
        val b = t("greatest_hits_2024_disc1_bonus_01.flac", "Queen", "Love")
        assertFalse(YamSyncDiffEngine.areTracksMatching(a, b))
        val missing = YamSyncDiffEngine.findMissingFiles(listOf(pl("m", b)), listOf(a), listOf(b))
        assertEquals(listOf("greatest_hits_2024_disc1_bonus_01.flac"), missing.map { it.fileName })
    }

    @Test
    fun sameStemDifferentExt_sameLongArtistDifferentTitlesDoNotFalseMatch() {
        val a = t("01.mp3", "King Gizzard Wizard Lizard Band", "Rattlesnake")
        val b = t("01.flac", "King Gizzard Wizard Lizard Band", "Nuclear")
        assertFalse(YamSyncDiffEngine.areTracksMatching(a, b))
    }
}
