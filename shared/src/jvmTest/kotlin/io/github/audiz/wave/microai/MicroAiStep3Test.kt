package io.github.audiz.wave.microai

import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.LocalPlaylist
import io.github.audiz.player.TrackPlayStatsView
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.WaveMoodPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MicroAiStep3Test {

    private fun resolveResourceFile(name: String): File {
        val candidates = listOf(
            File("src/commonMain/composeResources/files/$name"),
            File("shared/src/commonMain/composeResources/files/$name"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("$name not found in ${candidates.map { it.absolutePath }}")
    }

    private fun loadBundledMap(): ArtistVectorMap =
        ArtistVectorMap.parse(resolveResourceFile("artist_vectors.bin").readBytes())

    private fun loadBundledCatalog(): SeedCatalog =
        SeedCatalog.parse(resolveResourceFile("seed_catalog.bin").readBytes())

    private fun localTrack(path: String, artist: String, title: String): FullTrackInfo = FullTrackInfo(
        id = "local:$path",
        title = title,
        artists = listOf(FullArtistInfo(id = 0L, name = artist)),
        durationMs = 210_000L,
        available = true,
    )

    @Test
    fun `YT 9-byte base64url packing round-trips exact 11-char IDs and handles empty`() {
        val samples = listOf("dQw4w9WgXcQ", "32uTT424Nx4", "Z4jQ4hZfk00", "h-Ak041nWos", "AAAAAAAAAAA", "___________", "a_B-09zZ123")
        for (id in samples) {
            val packed = SeedCatalog.packYtVideoId9b(id)
            assertEquals(9, packed.size)
            assertEquals(id, SeedCatalog.unpackYtVideoId9b(packed, 0), "Round-trip failed for $id")
        }
        assertNull(SeedCatalog.unpackYtVideoId9b(SeedCatalog.packYtVideoId9b(null), 0))
        assertNull(SeedCatalog.unpackYtVideoId9b(SeedCatalog.packYtVideoId9b(""), 0))
        assertNull(SeedCatalog.unpackYtVideoId9b(SeedCatalog.packYtVideoId9b("short"), 0))
    }

    @Test
    fun `bundled seed_catalog_bin parses cleanly, aligns 1-to-1 with 60k vector map and supports dual-ID failover`() {
        val map = loadBundledMap()
        val catalog = loadBundledCatalog()

        assertEquals(map.basisEpoch, catalog.basisEpoch)
        assertEquals(map.artistCount, catalog.artistCount)
        assertEquals(75_000, catalog.trackCount)

        var coveredSlots = 0
        for (slot in 0 until map.artistCount) {
            val cnt = catalog.trackCountForSlot(slot)
            if (map.aiLevel(slot) > 0) {
                assertEquals(0, cnt, "Flagged slot $slot must have 0 catalog tracks")
            } else if (cnt > 0) {
                coveredSlots++
            }
        }
        assertTrue(coveredSlots >= 57_000, "Expected >=57,000 covered clean live slots across 0..59,999, got $coveredSlots")
        val sheewtonSlot = map.findSlotByName("Sheewton")
        assertTrue(sheewtonSlot > 50_000, "Expected Sheewton in tail >50k, got $sheewtonSlot")
        assertTrue(
            catalog.playableTracksForSlot(sheewtonSlot, map, preferYandex = true, allowYandex = true, allowYouTube = false).isNotEmpty(),
            "Tail slot $sheewtonSlot (Sheewton) must have playable Yandex tracks without slot truncation",
        )

        // Spot-check Enigma dual-ID failover.
        val enigmaSlot = map.findSlotByName("Enigma")
        assertTrue(enigmaSlot >= 0)
        val entries = catalog.entriesForSlot(enigmaSlot)
        assertTrue(entries.size >= 3, "Expected >=3 Enigma seed tracks, got ${entries.size}")
        val firstDual = entries.first { it.ymAvailable && it.hasYt }

        val preferYm = catalog.playableTracksForSlot(enigmaSlot, map, preferYandex = true)
        assertEquals(firstDual.ymTrackId.toString(), preferYm.first().id)
        assertEquals("yt:${firstDual.ytVideoId}", preferYm.first().realId)

        // When Yandex ID is dead, automatically fail over to YouTube ID of the exact same entry!
        val deadYm = setOf(firstDual.ymTrackId.toString())
        val afterYmDead = catalog.playableTracksForSlot(enigmaSlot, map, preferYandex = true) { it in deadYm }
        assertEquals("yt:${firstDual.ytVideoId}", afterYmDead.first().id)

        // When both Yandex and YouTube IDs are dead, that entry is skipped.
        val bothDead = setOf(firstDual.ymTrackId.toString(), "yt:${firstDual.ytVideoId}")
        val afterBothDead = catalog.playableTracksForSlot(enigmaSlot, map, preferYandex = true) { it in bothDead }
        assertTrue(afterBothDead.none { it.title == firstDual.title })

        // Strict Yandex-only mode (allowYouTube = false): zero yt: tracks and no yt: backupId, even if YM is dead.
        val ymOnly = catalog.playableTracksForSlot(
            artistSlot = enigmaSlot,
            map = map,
            preferYandex = true,
            allowYandex = true,
            allowYouTube = false,
            isDeadTrackId = { it in deadYm },
        )
        assertTrue(ymOnly.all { !it.id.startsWith("yt:") && it.realId == null })
        assertTrue(ymOnly.none { it.title == firstDual.title })

        // Strict YouTube-only mode (allowYandex = false): zero numeric YM track IDs.
        val ytOnly = catalog.playableTracksForSlot(
            artistSlot = enigmaSlot,
            map = map,
            preferYandex = false,
            allowYandex = false,
            allowYouTube = true,
        )
        assertTrue(ytOnly.isNotEmpty() && ytOnly.all { it.id.startsWith("yt:") && it.realId == null })
    }

    @Test
    fun `DeadTrackIdsStore persists, expires by TTL and exports unplayable IDs`(): Unit = runBlocking {
        val storage = HashMap<String, String>()
        var now = 1_700_000_000_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = DeadTrackIdsStore(
                scope = scope,
                getMusicStoragePath = { "/mem" },
                readStorage = { storage[it] },
                writeStorage = { p, content -> storage[p] = content; true },
                nowMs = { now },
                ttlMs = 1_000L,
                debounceMs = 0L,
            )
            store.awaitLoaded()
            store.markDead("yt:abc12345678")
            store.markDead("123456:99")
            store.markDead("local:/music/a.mp3") // Local files must never enter dead online IDs.

            assertTrue(store.isDead("yt:abc12345678"))
            assertTrue(store.isDead("123456"))
            assertFalse(store.isDead("local:/music/a.mp3"))
            assertEquals(2, store.exportUnplayableIds(30).size)

            store.flushNowForTest()
            assertTrue(storage.containsKey("/mem/playlists/dead_track_ids.json"))

            // Reload and check persistence.
            val reloaded = DeadTrackIdsStore(
                scope = scope,
                getMusicStoragePath = { "/mem" },
                readStorage = { storage[it] },
                writeStorage = { p, content -> storage[p] = content; true },
                nowMs = { now },
                ttlMs = 1_000L,
                debounceMs = 0L,
            )
            reloaded.awaitLoaded()
            assertTrue(reloaded.isDead("yt:abc12345678"))

            // Advance beyond TTL -> expired automatically.
            now += 2_000L
            assertFalse(reloaded.isDead("yt:abc12345678"))
            assertTrue(reloaded.exportUnplayableIds(30).isEmpty())

            store.close()
            reloaded.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `MicroAiAssetLoader verifies SHA-256, installs OTA atomically and rolls back to bundle on corruption`(): Unit = runBlocking {
        val vecBytes = resolveResourceFile("artist_vectors.bin").readBytes()
        val catBytes = resolveResourceFile("seed_catalog.bin").readBytes()
        val vecSha = Sha256.hex(vecBytes)
        val catSha = Sha256.hex(catBytes)
        assertEquals(64, vecSha.length)
        assertEquals(64, catSha.length)

        val binFiles = HashMap<String, ByteArray>()
        val textFiles = HashMap<String, String>()
        val loader = MicroAiAssetLoader(
            getMusicStoragePath = { "/mem" },
            readBytes = { binFiles[it] },
            writeBytes = { p, b -> binFiles[p] = b; true },
            readText = { textFiles[it] },
            writeText = { p, t -> textFiles[p] = t; true },
            loadBundledVectors = { ArtistVectorMap.parse(vecBytes) },
            loadBundledCatalog = { SeedCatalog.parse(catBytes) },
        )

        val initial = loader.loadAssets()
        assertFalse(initial.vectorsFromOta)
        assertFalse(initial.catalogFromOta)
        assertNotNull(initial.seedCatalog)

        val badInstall = loader.installOtaBundle(vecBytes, expectedVectorsSha256 = "0".repeat(64))
        assertTrue(badInstall.isFailure)
        assertTrue(binFiles.isEmpty())

        val okInstall = loader.installOtaBundle(vecBytes, vecSha, catBytes, catSha)
        assertTrue(okInstall.isSuccess)
        val fromOta = loader.loadAssets()
        assertTrue(fromOta.vectorsFromOta)
        assertTrue(fromOta.catalogFromOta)

        val catPath = MicroAiAssetLoader.otaCatalogPath("/mem")
        binFiles[catPath] = byteArrayOf(1, 2, 3, 4)
        val rolledBack = loader.loadAssets()
        assertTrue(rolledBack.vectorsFromOta)
        assertFalse(rolledBack.catalogFromOta)
        assertNotNull(rolledBack.seedCatalog)
    }

    @Test
    fun `LocalTrackCatalog resolves 3 layers top-down and skips disk and likes in DISCOVER`() {
        val map = loadBundledMap()
        val catalog = loadBundledCatalog()
        val enigmaSlot = map.findSlotByName("Enigma")
        val diskTrack = localTrack("/music/Enigma/Sadeness.mp3", "Enigma", "Sadeness")
        val ytOnlyLike = LikedTrackEntry(
            key = "enigma::gravity of love",
            artist = "Enigma",
            title = "Gravity of Love",
            sourceIds = mapOf("yt" to "a4e3f2g1h0j"),
        )
        val dualLike = LikedTrackEntry(
            key = "enigma::return to innocence",
            artist = "Enigma",
            title = "Return to Innocence",
            sourceIds = mapOf("ym" to "450105", "yt" to "Rk_sAHh9s08"),
        )
        val localCat = LocalTrackCatalog(
            map = map,
            seedCatalog = catalog,
            downloadedTracks = listOf(diskTrack),
            likes = listOf(ytOnlyLike, dualLike),
            trackStats = TrackPlayStatsView.EMPTY,
        )

        val personalTracks = localCat.tracksForArtistSlot(enigmaSlot, OurWaveMode.PERSONAL, preferYandex = true, maxTracks = 6)
        assertEquals(diskTrack.id, personalTracks.first().id, "Layer 1 disk track must come first in PERSONAL")
        assertTrue(personalTracks.any { it.title == "Gravity of Love" }, "Layer 2 liked track must be included")
        assertTrue(personalTracks.size >= 5, "Layer 3 catalog must fill remaining slots")

        val discoverTracks = localCat.tracksForArtistSlot(enigmaSlot, OurWaveMode.DISCOVER, preferYandex = true, maxTracks = 4)
        assertTrue(discoverTracks.none { it.id == diskTrack.id }, "DISCOVER must skip Layer 1 disk tracks")
        assertTrue(discoverTracks.size >= 3, "DISCOVER must still yield catalog tracks")

        val ymOnlyTracks = localCat.tracksForArtistSlot(
            artistSlot = enigmaSlot,
            mode = OurWaveMode.PERSONAL,
            preferYandex = true,
            allowYandex = true,
            allowYouTube = false,
            maxTracks = 6,
        )
        assertTrue(ymOnlyTracks.none { it.id.startsWith("yt:") }, "Yandex-only mode must filter out yt: likes and catalog tracks")
        assertTrue(ymOnlyTracks.any { it.id == "450105" }, "Yandex-only mode must preserve YM ID of dual likes")

        val ytOnlyTracks = localCat.tracksForArtistSlot(
            artistSlot = enigmaSlot,
            mode = OurWaveMode.PERSONAL,
            preferYandex = false,
            allowYandex = false,
            allowYouTube = true,
            maxTracks = 6,
        )
        assertTrue(
            ytOnlyTracks.filterNot { it.id.startsWith("local:") }.all { it.id.startsWith("yt:") },
            "YouTube-only mode must resolve dual likes to yt: IDs without unplayable YM IDs: ${ytOnlyTracks.map { it.id }}",
        )
        assertTrue(ytOnlyTracks.any { it.id == "yt:Rk_sAHh9s08" }, "Dual like must switch to yt: ID when allowYandex = false")
    }

    @Test
    fun `OfflineWaveEngine32d induces OOV artists from playlists, expands LOCKED cones adaptively and scales spacing`() {
        val map = loadBundledMap()
        val tracks = listOf(
            localTrack("/music/rock/kino1.mp3", "Кино", "Группа крови"),
            localTrack("/music/rock/kino2.mp3", "Кино", "Кукушка"),
            localTrack("/music/rock/agata1.mp3", "Агата Кристи", "Как на войне"),
            localTrack("/music/rock/oov1.mp3", "MyGarageOovBand2099", "Tape Demo 1"),
            localTrack("/music/elec/daft1.mp3", "Daft Punk", "Around the World"),
            localTrack("/music/elec/daft2.mp3", "Daft Punk", "One More Time"),
            localTrack("/music/ambient/enigma1.mp3", "Enigma", "Sadeness"),
            localTrack("/music/ambient/enigma2.mp3", "Enigma", "Return to Innocence"),
            localTrack("/music/ambient/df1.mp3", "Deep Forest", "Sweet Lullaby"),
        )
        val playlist = LocalPlaylist(
            id = "pl1",
            title = "Russian Rock Tape",
            trackPaths = listOf("/music/rock/kino1.mp3", "/music/rock/agata1.mp3", "/music/rock/oov1.mp3"),
        )

        // 1. OOV artist MyGarageOovBand2099 is induced into the Russian Rock proxy slot!
        val index = OfflineWaveEngine32d.indexLocalLibrary(tracks, listOf(playlist), map)
        val oovProxy = index.inducedProxySlotByArtistKey[ArtistNameNormalizer.normalizeArtistMatchKey("MyGarageOovBand2099")]
        assertNotNull(oovProxy, "OOV artist in LocalPlaylist must receive an induced proxy slot")
        val kinoSlot = map.findSlotByName("Кино")
        assertTrue(
            oovProxy == kinoSlot || map.localSimilarity(oovProxy, kinoSlot) >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD,
            "Induced OOV proxy slot must lie in the Russian Rock neighborhood",
        )

        // 2. EXPLORING synthesizes disk-backed clusters and tags offline_cluster origins.
        val exploringPlan = OfflineWaveEngine32d.buildOfflinePlan(
            eligibleTracks = tracks,
            localPlaylists = listOf(playlist),
            map = map,
            clusters = TasteClusterSnapshot.EMPTY,
            sessionMood = OurWaveSessionSnapshot(phase = WaveMoodPhase.EXPLORING),
            repulsionRing = SessionRepulsionRing(),
            random = Random(42),
        )
        assertTrue(exploringPlan.effectiveClusters.clusters.size >= 3)
        assertTrue(exploringPlan.candidates.isNotEmpty())
        assertTrue(exploringPlan.dynamicMinArtistSpacing in 1..6)

        // 3. LOCKED on Enigma builds tight ambient cone & sets dynamic minArtistSpacing = min(6, max(1, uniqueArtists - 1)).
        val lockedPlan = OfflineWaveEngine32d.buildOfflinePlan(
            eligibleTracks = tracks,
            localPlaylists = listOf(playlist),
            map = map,
            clusters = exploringPlan.effectiveClusters,
            sessionMood = OurWaveSessionSnapshot(
                phase = WaveMoodPhase.LOCKED,
                positiveAnchors = listOf(tracks[6]), // Enigma
            ),
            repulsionRing = SessionRepulsionRing(),
            random = Random(42),
        )
        val enigmaSlot = map.findSlotByName("Enigma")
        assertTrue("anchor:$enigmaSlot" in lockedPlan.anchorOriginSeedKeys)
        assertTrue(lockedPlan.candidates.any { it.artists.first().name == "Deep Forest" })
        assertTrue(lockedPlan.dynamicMinArtistSpacing in 1..6)
    }
}
