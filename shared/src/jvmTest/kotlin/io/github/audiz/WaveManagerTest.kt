package io.github.audiz

import io.github.audiz.api.MusicRepository
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.NavigationTarget
import io.github.audiz.player.PlaybackNavigator
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.player.PlaybackQueueSource
import io.github.audiz.player.UpNextQueue
import io.github.audiz.wave.WaveManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaveManagerTest {

    private fun createDummyTrack(id: String, title: String) = FullTrackInfo(
        id = id,
        title = title,
        durationMs = 180000L,
        artists = listOf(FullArtistInfo(id = 1, name = "Artist"))
    )

    @Test
    fun waveFinishesAReplayedTrackBeforeReturningToHistoryAndFilteringRecommendations() {
        val played = (1..8).map(Int::toString).toMutableSet()
        val wave = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
            isRecentRepeat = { it.id in played },
        )
        wave.installInitialTracks((1..10).map { createDummyTrack(it.toString(), "Track $it") })
        wave.playWaveTrack(0)

        assertEquals("9", wave.getNextWaveTrackCandidate()?.id)
        wave.playNextWaveTrack()
        assertEquals("9", wave.currentWaveTrack?.id)
        played.add("9")
        wave.playPrevWaveTrack()
        assertEquals("1", wave.currentWaveTrack?.id)

        assertEquals("9", wave.getNextWaveTrackCandidate()?.id)
        wave.onWaveTrackFinished()
        assertEquals("9", wave.currentWaveTrack?.id)
        wave.onWaveTrackFinished()
        assertEquals("10", wave.currentWaveTrack?.id)
    }

    @Test
    fun nextAfterPreviousReturnsToTheAlreadyPlayedTrack() {
        val played = mutableSetOf("1", "3")
        val wave = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
            isRecentRepeat = { it.id in played },
        )
        wave.installInitialTracks((1..4).map { createDummyTrack(it.toString(), "Track $it") })
        wave.playWaveTrack(0)
        wave.playNextWaveTrack()
        assertEquals("2", wave.currentWaveTrack?.id)
        played.add("2")

        wave.playPrevWaveTrack()
        assertEquals("1", wave.currentWaveTrack?.id)
        assertEquals("2", wave.getNextWaveTrackCandidate()?.id)
        wave.playNextWaveTrack()
        assertEquals("2", wave.currentWaveTrack?.id)

        wave.playNextWaveTrack()
        assertEquals("4", wave.currentWaveTrack?.id)
    }

    @Test
    fun wavePreviewRespectsForwardHistoryAndAnExplicitNextTrack() {
        val tracks = (1..10).map { createDummyTrack(it.toString(), "Track $it") }
        val wave = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
        )
        wave.installInitialTracks(tracks)
        wave.playWaveTrack(0)
        wave.playNextWaveTrack()
        wave.playPrevWaveTrack()

        val queue = UpNextQueue()
        val navigator = PlaybackNavigator(queue, PlaybackQueueManager(), object : PlaybackQueueSource {
            override fun getLoadedTracks() = tracks
        }, wave) { id -> tracks.firstOrNull { it.id == id } }
        val regular = createDummyTrack("regular", "Regular queue item")
        val urgent = createDummyTrack("urgent", "Play next")
        queue.add(regular)
        assertEquals(NavigationTarget.Wave(tracks[1]), navigator.planNext("1"))
        assertEquals(NavigationTarget.Wave(tracks[1]), navigator.resolveNext("1"))
        assertEquals(listOf(regular), queue.state.pending.map { it.track })

        queue.add(urgent, first = true)
        assertEquals(NavigationTarget.UpNext(urgent), navigator.planNext("1"))
        assertEquals(NavigationTarget.UpNext(urgent), navigator.resolveNext("1"))
        queue.clearPending()
        assertEquals(NavigationTarget.UpNext(tracks[1]), navigator.planNext("urgent"))
    }

    @Test
    fun waveDoesNotFallBackToRepeatsWhenEntireBufferWasPlayed() {
        val wave = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
            shouldSkipRecommendedTrack = { true },
            isRecentRepeat = { true },
        )
        wave.installInitialTracks(listOf(createDummyTrack("1", "First"), createDummyTrack("2", "Second")))
        wave.playWaveTrack(0)

        assertNull(wave.getNextWaveTrackCandidate())
        wave.onWaveTrackFinished()
        assertEquals("1", wave.currentWaveTrack?.id)
    }

    @Test
    fun testInitialState() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        assertFalse(waveManager.isWaveMode)
        assertFalse(waveManager.isWaveLoading)
        assertNull(waveManager.currentWaveTrack)
        assertEquals(0, waveManager.waveTracks.size)
        assertEquals(0, waveManager.wavePastTracks.size)
        assertEquals(0, waveManager.waveFutureTracks.size)
    }

    @Test
    fun testCurrentWaveTrackResolution() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        val track1 = createDummyTrack("1", "Song 1")
        val track2 = createDummyTrack("2", "Song 2")

        waveManager.waveTracks.addAll(listOf(track1, track2))

        assertEquals(track1.id, waveManager.currentWaveTrack?.id)

        waveManager.resetWaveMode()
        assertFalse(waveManager.isWaveMode)
    }

    @Test
    fun testResetWaveMode() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        waveManager.resetWaveMode()
        assertFalse(waveManager.isWaveMode)
    }

    @Test
    fun testInstantSkipToNextTrackInQueue() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        val track1 = createDummyTrack("1", "Song 1")
        val track2 = createDummyTrack("2", "Song 2")
        val track3 = createDummyTrack("3", "Song 3")

        waveManager.waveTracks.addAll(listOf(track1, track2, track3))
        waveManager.playWaveTrack(0)

        assertEquals("1", waveManager.currentWaveTrack?.id)
        assertEquals(0, waveManager.waveCurrentIndex)

        waveManager.playNextWaveTrack()

        assertEquals(1, waveManager.waveCurrentIndex)
        assertEquals("2", waveManager.currentWaveTrack?.id)
        assertEquals(1, waveManager.wavePastTracks.size)
        assertEquals("1", waveManager.wavePastTracks.first().id)

        waveManager.playNextWaveTrack()

        assertEquals(2, waveManager.waveCurrentIndex)
        assertEquals("3", waveManager.currentWaveTrack?.id)
        assertEquals(2, waveManager.wavePastTracks.size)
        assertEquals("2", waveManager.wavePastTracks.last().id)
    }

    @Test
    fun testNaturalCompletionAdvancesIndex() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        val track1 = createDummyTrack("1", "Song 1")
        val track2 = createDummyTrack("2", "Song 2")

        waveManager.waveTracks.addAll(listOf(track1, track2))
        waveManager.playWaveTrack(0)

        assertEquals("1", waveManager.currentWaveTrack?.id)
        assertEquals(0, waveManager.waveCurrentIndex)

        waveManager.onWaveTrackFinished()

        assertEquals(1, waveManager.waveCurrentIndex)
        assertEquals("2", waveManager.currentWaveTrack?.id)
        assertEquals(1, waveManager.wavePastTracks.size)
        assertEquals("1", waveManager.wavePastTracks.first().id)
    }

    @Test
    fun testGetNextWaveTrackCandidate() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        val track1 = createDummyTrack("1", "Song 1")
        val track2 = createDummyTrack("2", "Song 2")
        val track3 = createDummyTrack("3", "Song 3")

        waveManager.waveTracks.addAll(listOf(track1, track2, track3))
        waveManager.playWaveTrack(0)

        val candidate1 = waveManager.getNextWaveTrackCandidate()
        assertEquals("2", candidate1?.id)

        // If waveFutureTracks is populated (user pressed Prev)
        waveManager.waveFutureTracks.add(track3)
        val candidateFuture = waveManager.getNextWaveTrackCandidate()
        assertEquals("3", candidateFuture?.id)
        waveManager.waveFutureTracks.clear()

        waveManager.playWaveTrack(2)
        val candidateEnd = waveManager.getNextWaveTrackCandidate()
        assertEquals(null, candidateEnd)
    }

    @Test
    fun testThematicWaveAndReset() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        assertNull(waveManager.currentWaveTitle)
        assertTrue(waveManager.currentWaveSeeds.isEmpty())

        waveManager.startThematicWave("Метал", listOf("genre:metal"))
        assertEquals("Метал", waveManager.currentWaveTitle)
        assertEquals(listOf("genre:metal"), waveManager.currentWaveSeeds)

        waveManager.resetToDefaultWave(autoPlay = false)
        assertNull(waveManager.currentWaveTitle)
        assertTrue(waveManager.currentWaveSeeds.isEmpty())
    }

    @Test
    fun testNoDuplicateOrPreviousTrackAfterSkip() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        val track1 = createDummyTrack("1", "Song 1")
        val track2 = createDummyTrack("2", "Song 2")

        waveManager.waveTracks.addAll(listOf(track1, track2))
        waveManager.playWaveTrack(0)

        assertEquals("1", waveManager.currentWaveTrack?.id)

        waveManager.playNextWaveTrack()
        assertEquals("2", waveManager.currentWaveTrack?.id)
        assertEquals(1, waveManager.wavePastTracks.size)
        assertEquals("1", waveManager.wavePastTracks.first().id)

        val nextCandidate = waveManager.getNextWaveTrackCandidate()
        assertFalse(nextCandidate?.id == "1")
        assertFalse(nextCandidate?.id == "2")
    }

    @Test
    fun testRecentThematicWavesManagement() {
        val waveManager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )

        waveManager.recentThematicWaves.clear()

        assertEquals(3, waveManager.defaultThematicWaves.size)
        assertEquals(3, waveManager.defaultThematicWaves.map { it.title }.distinct().size)
        assertTrue(waveManager.defaultThematicWaves.all { preset ->
            WaveManager.ALL_STYLE_PRESETS.any { it.title == preset.title && it.seeds == preset.seeds }
        })

        waveManager.refreshDefaultThematicWaves()
        assertEquals(3, waveManager.defaultThematicWaves.size)
        assertEquals(3, waveManager.defaultThematicWaves.map { it.title }.distinct().size)

        // 2. Start 4 different thematic waves to check FIFO limit of 3
        waveManager.startThematicWave("Поп", listOf("genre:pop"))
        waveManager.startThematicWave("Джаз", listOf("genre:jazz"))
        waveManager.startThematicWave("Метал", listOf("genre:metal"))

        assertEquals(3, waveManager.recentThematicWaves.size)
        assertEquals("Метал", waveManager.recentThematicWaves[0].title)
        assertEquals("Джаз", waveManager.recentThematicWaves[1].title)
        assertEquals("Поп", waveManager.recentThematicWaves[2].title)

        // Add 4th - should push out "Поп"
        waveManager.startThematicWave("Классика", listOf("genre:classical"))
        assertEquals(3, waveManager.recentThematicWaves.size)
        assertEquals("Классика", waveManager.recentThematicWaves[0].title)
        assertEquals("Метал", waveManager.recentThematicWaves[1].title)
        assertEquals("Джаз", waveManager.recentThematicWaves[2].title)

        // Duplicate start should move to top without duplicating
        waveManager.startThematicWave("Метал", listOf("genre:metal"))
        assertEquals(3, waveManager.recentThematicWaves.size)
        assertEquals("Метал", waveManager.recentThematicWaves[0].title)
        assertEquals("Классика", waveManager.recentThematicWaves[1].title)
        assertEquals("Джаз", waveManager.recentThematicWaves[2].title)
    }

    @Test
    fun testSerializationAndAppConfigPersistence() {
        val original = loadAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES)
        val list = listOf(
            io.github.audiz.models.ThematicWavePreset("Поп-рок", listOf("genre:pop-rock")),
            io.github.audiz.models.ThematicWavePreset("Метал", listOf("genre:metal"))
        )
        val json = Json.encodeToString(list)
        try {
            saveAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES, json)
            val loaded = loadAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES)
            assertEquals(json, loaded)
            val decoded = Json { ignoreUnknownKeys = true }
                .decodeFromString<List<io.github.audiz.models.ThematicWavePreset>>(loaded!!)
            assertEquals(list, decoded)
        } finally {
            saveAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES, original ?: "")
        }
    }

    @Test
    fun testWaveStylePersistenceAcrossRestarts() {
        val originalStyle = loadAppConfig(AppConfigKeys.LAST_WAVE_STYLE)
        try {
            val popRockPreset = WaveManager.ALL_STYLE_PRESETS.firstOrNull { it.title == "Поп-рок" }
            assertNotNull(popRockPreset)
            assertEquals(listOf("genre:pop-rock"), popRockPreset.seeds)

            val manager1 = WaveManager(
                scope = CoroutineScope(Dispatchers.Unconfined),
                repository = MusicRepository(),
                getAccessToken = { "" }
            )

            manager1.startThematicWave("Поп-рок", listOf("genre:pop-rock"))
            assertEquals("Поп-рок", manager1.currentWaveTitle)
            assertEquals(listOf("genre:pop-rock"), manager1.currentWaveSeeds)

            val saved = manager1.loadSavedWaveStyle()
            assertNotNull(saved)
            assertEquals("Поп-рок", saved.title)
            assertEquals(listOf("genre:pop-rock"), saved.seeds)

            // 2. Имитируем перезапуск приложения: создаем новый менеджер
            val manager2 = WaveManager(
                scope = CoroutineScope(Dispatchers.Unconfined),
                repository = MusicRepository(),
                getAccessToken = { "" }
            )
            assertNull(manager2.currentWaveTitle)
            assertFalse(manager2.isWaveMode)

            val restored = manager2.restoreWaveStyleFromConfig()
            assertNotNull(restored)
            assertEquals("Поп-рок", manager2.currentWaveTitle)
            assertEquals(listOf("genre:pop-rock"), manager2.currentWaveSeeds)
            assertTrue(manager2.isWaveMode)

            manager2.resetToDefaultWave(autoPlay = false)
            assertNull(manager2.currentWaveTitle)
            assertTrue(manager2.currentWaveSeeds.isEmpty())
            assertNull(manager2.loadSavedWaveStyle())
        } finally {
            saveAppConfig(AppConfigKeys.LAST_WAVE_STYLE, originalStyle ?: "")
        }
    }

    @Test
    fun testStructuredCategoriesAndDiverseQuickWaveChips() {
        val manager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" }
        )
        manager.recentThematicWaves.clear()

        assertEquals(listOf("diversity", "mood", "language", "genre"), manager.waveCategories.map { it.id })
        assertTrue(manager.waveCategories.all { it.items.isNotEmpty() })

        val artistWave = io.github.audiz.models.WaveThemeOption(
            id = "artist:42",
            title = "Любимый артист",
            seeds = listOf("artist:42"),
            categoryId = "artist",
            isPersonal = true
        )
        val chips = manager.buildQuickWaveChips(artistWaves = listOf(artistWave), limit = 4)
        assertEquals(4, chips.size)
        assertEquals(4, chips.map { it.seeds }.distinct().size)
        assertTrue(chips.any { it.seeds == listOf("diversity:discover") })
        assertTrue(chips.any { it.seeds == listOf("artist:42") })
    }

    @Test
    fun testRemoveTrackFromQueueStaysInWaveModeAndAdvancesPastRecentRepeat() {
        val recentIds = setOf("yt:recent_carnival")
        val manager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
            isRecentRepeat = { it.id in recentIds },
        )
        manager.installInitialTracks(
            listOf(
                FullTrackInfo(id = "yt:old0", title = "Old Track"),
                FullTrackInfo(id = "yt:current", title = "Can't Escape"),
                FullTrackInfo(id = "yt:recent_carnival", title = "Carnival"),
                FullTrackInfo(id = "yt:fresh_next", title = "Fresh Next"),
            )
        )
        manager.playWaveTrack(1)

        manager.removeTrackFromQueue("yt:current", playNextIfCurrent = true)

        assertTrue(manager.isWaveMode)
        assertEquals(listOf("yt:old0", "yt:recent_carnival", "yt:fresh_next"), manager.waveTracks.map { it.id })
        assertEquals(2, manager.waveCurrentIndex)
        assertEquals("yt:fresh_next", manager.currentWaveTrack?.id)
    }

    @Test
    fun ourWaveReinforcesPositiveVibeAtMostOncePerTrackInSession() {
        val positiveCalls = mutableListOf<Pair<String, Boolean>>()
        val manager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
            onWaveAnchorPositive = { _, targetTrack, liked ->
                positiveCalls.add(targetTrack.id to liked)
            },
        )
        val anchorTrack = FullTrackInfo(
            id = "yt:anchor1",
            title = "Sadeness",
            durationMs = 240_000L,
            artists = listOf(FullArtistInfo(1, "Enigma")),
        )
        val likedAndCompletedTrack = FullTrackInfo(
            id = "yt:cand2",
            title = "So Sad",
            durationMs = 220_000L,
            artists = listOf(FullArtistInfo(2, "Gregorian")),
        )
        val completedOnlyTrack = FullTrackInfo(
            id = "yt:cand3",
            title = "Ameno",
            durationMs = 210_000L,
            artists = listOf(FullArtistInfo(3, "Era")),
        )
        val fillerTrack = FullTrackInfo(
            id = "yt:cand4",
            title = "Silence",
            durationMs = 230_000L,
            artists = listOf(FullArtistInfo(4, "Delerium")),
        )
        manager.installInitialTracks(
            tracks = listOf(anchorTrack, likedAndCompletedTrack, completedOnlyTrack, fillerTrack),
            seeds = listOf(io.github.audiz.wave.OurWaveSeeds.PERSONAL),
        )
        manager.playWaveTrack(0)

        // Первый лайк в фазе EXPLORING переводит сессию в LOCKED и фиксирует якорь, ещё не усиливая связи.
        manager.onOurWaveTrackLiked(anchorTrack)
        assertTrue(positiveCalls.isEmpty())

        manager.onWaveTrackFinished()
        assertEquals("yt:cand2", manager.currentWaveTrack?.id)

        // В фазе LOCKED лайк усиливает связь один раз; повторный лайк/анлайк и последующее доигрывание игнорируются.
        manager.onOurWaveTrackLiked(likedAndCompletedTrack)
        manager.onOurWaveTrackLiked(likedAndCompletedTrack)
        manager.onWaveTrackFinished()
        assertEquals(listOf("yt:cand2" to true), positiveCalls)

        // Следующий новый трек при дослушивании штатно получает однократное усиление.
        assertEquals("yt:cand3", manager.currentWaveTrack?.id)
        manager.onWaveTrackFinished()
        assertEquals(listOf("yt:cand2" to true, "yt:cand3" to false), positiveCalls)
    }

    @Test
    fun testPreservesDiverseTailOverDegradedProxyRecovery() {
        val manager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
        )
        val diverseTail = (1..10).map { i ->
            FullTrackInfo(
                id = "yt:prev$i",
                title = "Song $i",
                artists = listOf(FullArtistInfo(i.toLong(), "Artist $i")),
            )
        }
        val degradedMonoTail = (1..6).map { i ->
            FullTrackInfo(
                id = "yt:$i",
                title = "Mono $i",
                artists = listOf(FullArtistInfo(99L, "Same Band")),
            )
        }
        val healthyRecoveryTail = (1..8).map { i ->
            FullTrackInfo(
                id = "yt:ok$i",
                title = "Good $i",
                artists = listOf(FullArtistInfo(100L + i, "New Artist $i")),
            )
        }

        assertTrue(manager.shouldPreserveCurrentTailOverDegradedRecovery(diverseTail, degradedMonoTail))
        assertFalse(manager.shouldPreserveCurrentTailOverDegradedRecovery(diverseTail, healthyRecoveryTail))
    }

    @Test
    fun testOurWaveOnlineDoesNotFallbackToOfflineWhenYouTubeUnavailable() {
        kotlinx.coroutines.runBlocking {
            val scope = CoroutineScope(Dispatchers.Unconfined)
            val likesStore = io.github.audiz.likes.LikedTracksStore(
                scope = scope,
                getMusicStoragePath = { "" },
                readStorage = { null },
                writeStorage = { _, _ -> true },
            )
            likesStore.loadFromDisk()
            val history = io.github.audiz.player.RecentPlaybackHistory(
                scope = scope,
                read = { null },
                write = {},
            )
            try {
                val engine = io.github.audiz.wave.OurWaveEngine(
                    repository = MusicRepository(),
                    likedTracksStore = likesStore,
                    recentPlaybackHistory = history,
                    getDownloadedTracks = {
                        listOf(
                            FullTrackInfo(
                                id = "local:/music/offline.m4a",
                                title = "Offline Song",
                                artists = listOf(FullArtistInfo(1L, "Offline Band")),
                            )
                        )
                    },
                    isTrackDisliked = { false },
                    shouldSkipTrack = { false },
                    isRecentRepeat = { false },
                    checkYouTubeAvailable = { false },
                )

                val result = engine.generateBatchWithMeta(seeds = listOf(io.github.audiz.wave.OurWaveSeeds.PERSONAL))
                assertTrue(result.tracks.isEmpty())
                assertEquals(io.github.audiz.wave.WaveEngineSource.OUR_YOUTUBE, result.effectiveSource)
                assertNotNull(result.failureReason)
            } finally {
                likesStore.close()
                history.close()
            }
        }
    }

    @Test
    fun forwardHistoryTracksMissingFromQueueInsertAfterCurrentWhilePrevInsertsBefore() {
        val manager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
        )
        val prevMissing = createDummyTrack("prev0", "Before Current")
        val current = createDummyTrack("t0", "My Heart Will Go On")
        val future1 = createDummyTrack("f1", "Sarai Qui")
        val future2 = createDummyTrack("f2", "Benedicto")
        val future3 = createDummyTrack("f3", "Evacuee")
        val tail = createDummyTrack("tail1", "Orinoco Flow")

        manager.installInitialTracks(listOf(current, tail))
        manager.playWaveTrack(0)
        manager.wavePastTracks.add(prevMissing)
        manager.waveFutureTracks.addAll(listOf(future1, future2, future3))

        manager.onWaveTrackFinished()
        assertEquals("f1", manager.currentWaveTrack?.id)
        assertEquals(1, manager.waveCurrentIndex)
        assertEquals(listOf("t0", "f1", "tail1"), manager.waveTracks.map { it.id })

        manager.playNextWaveTrack()
        assertEquals("f2", manager.currentWaveTrack?.id)
        assertEquals(2, manager.waveCurrentIndex)
        assertEquals(listOf("t0", "f1", "f2", "tail1"), manager.waveTracks.map { it.id })

        manager.playNextWaveTrack()
        assertEquals("f3", manager.currentWaveTrack?.id)
        assertEquals(3, manager.waveCurrentIndex)
        assertEquals(listOf("t0", "f1", "f2", "f3", "tail1"), manager.waveTracks.map { it.id })

        // Шаг назад до трека, которого нет в waveTracks, вставляет его выше текущего.
        manager.playPrevWaveTrack()
        manager.playPrevWaveTrack()
        manager.playPrevWaveTrack()
        assertEquals("t0", manager.currentWaveTrack?.id)
        assertEquals(0, manager.waveCurrentIndex)
        manager.playPrevWaveTrack()
        assertEquals("prev0", manager.currentWaveTrack?.id)
        assertEquals(0, manager.waveCurrentIndex)
        assertEquals(listOf("prev0", "t0", "f1", "f2", "f3", "tail1"), manager.waveTracks.map { it.id })
    }

    @Test
    fun tailRebuildAfterReturningViaPrevClearsStaleForwardHistory() {
        kotlinx.coroutines.runBlocking {
            val scope = CoroutineScope(Dispatchers.Unconfined)
            val likesStore = io.github.audiz.likes.LikedTracksStore(
                scope = scope,
                getMusicStoragePath = { "" },
                readStorage = { null },
                writeStorage = { _, _ -> true },
            )
            likesStore.loadFromDisk()
            val history = io.github.audiz.player.RecentPlaybackHistory(
                scope = scope,
                read = { null },
                write = {},
            )
            try {
                val downloaded = (1..10).map { i ->
                    FullTrackInfo(
                        id = "local:/music/track_$i.m4a",
                        title = "Track $i",
                        durationMs = 200_000L,
                        artists = listOf(FullArtistInfo(i.toLong(), "Artist $i")),
                    )
                }
                val engine = io.github.audiz.wave.OurWaveEngine(
                    repository = MusicRepository(),
                    likedTracksStore = likesStore,
                    recentPlaybackHistory = history,
                    getDownloadedTracks = { downloaded },
                    isTrackDisliked = { false },
                    shouldSkipTrack = { false },
                    isRecentRepeat = { false },
                    checkYouTubeAvailable = { false },
                )
                val manager = WaveManager(
                    scope = scope,
                    repository = MusicRepository(),
                    getAccessToken = { "" },
                    ourWaveEngineProvider = { engine },
                )
                val anchor = downloaded[0]
                val stale1 = downloaded[1]
                val stale2 = downloaded[2]
                manager.installInitialTracks(
                    tracks = listOf(anchor, stale1, stale2),
                    seeds = listOf(io.github.audiz.wave.OurWaveSeeds.OFFLINE),
                )
                manager.playWaveTrack(0)
                manager.waveFutureTracks.addAll(listOf(stale1, stale2))

                // Лайк в стартовой фазе пересобирает хвост очереди новыми треками после anchor.
                manager.onOurWaveTrackLiked(anchor)
                kotlinx.coroutines.withTimeout(5_000L) {
                    while (manager.waveTracks.drop(1).map { it.id } == listOf(stale1.id, stale2.id)) {
                        kotlinx.coroutines.delay(10L)
                    }
                }

                assertTrue(manager.waveTracks.size > 1)
                assertEquals(anchor.id, manager.waveTracks[0].id)
                assertTrue(manager.waveFutureTracks.isEmpty(), "Stale forward history must be cleared after tail rebuild")
                val expectedNext = manager.waveTracks[1]
                assertEquals(expectedNext.id, manager.getNextWaveTrackCandidate()?.id)

                manager.onWaveTrackFinished()
                assertEquals(expectedNext.id, manager.currentWaveTrack?.id)
                assertEquals(1, manager.waveCurrentIndex)
            } finally {
                likesStore.close()
                history.close()
            }
        }
    }

    @Test
    fun hidingRecommendationAlsoRemovesTrackAndArtistFromForwardHistory() {
        val manager = WaveManager(
            scope = CoroutineScope(Dispatchers.Unconfined),
            repository = MusicRepository(),
            getAccessToken = { "" },
        )
        val current = FullTrackInfo(id = "t0", title = "Current", artists = listOf(FullArtistInfo(1, "Keep Artist")))
        val hiddenTrack = FullTrackInfo(id = "t1", title = "Hidden Song", artists = listOf(FullArtistInfo(2, "Bad Band")))
        val sameArtist = FullTrackInfo(id = "t2", title = "Other Song", artists = listOf(FullArtistInfo(2, "Bad Band")))
        val goodTrack = FullTrackInfo(id = "t3", title = "Good Song", artists = listOf(FullArtistInfo(3, "Good Band")))

        manager.installInitialTracks(listOf(current, hiddenTrack, sameArtist, goodTrack))
        manager.playWaveTrack(0)
        manager.waveFutureTracks.addAll(listOf(hiddenTrack, sameArtist, goodTrack))

        manager.onRecommendationHidden(hiddenTrack, hiddenArtistName = "Bad Band")

        assertEquals(listOf("t0", "t3"), manager.waveTracks.map { it.id })
        assertEquals(listOf("t3"), manager.waveFutureTracks.map { it.id })
    }
}

