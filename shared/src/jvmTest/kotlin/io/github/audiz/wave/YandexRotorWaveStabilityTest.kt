package io.github.audiz.wave

import io.github.audiz.AppConfigKeys
import io.github.audiz.TrackPlaySource
import io.github.audiz.api.ApiSessionContext
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.YnisonService
import io.github.audiz.loadAppConfig
import io.github.audiz.models.LastPlaybackSession
import io.github.audiz.models.LastPlaybackType
import io.github.audiz.saveAppConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YandexRotorWaveStabilityTest {

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    private fun rotorResponseJson(
        sessionId: String,
        batchId: String,
        trackIds: List<String>,
        terminated: Boolean = false,
    ): String {
        val sequence = trackIds.joinToString(",") { id ->
            """{"track":{"id":"$id","title":"Track $id","durationMs":180000,"available":true,"artists":[{"id":1,"name":"Artist $id"}],"albums":[{"id":10,"title":"Album $id"}]},"liked":false}"""
        }
        return """{"result":{"radioSessionId":"$sessionId","batchId":"$batchId","terminated":$terminated,"sequence":[$sequence]}}"""
    }

    private fun HttpRequestData.bodyText(): String = (body as? TextContent)?.text.orEmpty()

    private fun extractSeeds(request: HttpRequestData): List<String> =
        Json.parseToJsonElement(request.bodyText())
            .jsonObject["seeds"]
            ?.jsonArray
            ?.map { it.jsonPrimitive.content }
            .orEmpty()

    private fun createMockRepository(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): MusicRepository {
        val client = HttpClient(MockEngine(handler))
        val context = ApiSessionContext(initialClient = client).apply {
            updateAccessToken("test-token")
        }
        val ynison = YnisonService { client }
        return MusicRepository(context = context, ynisonService = ynison)
    }

    private fun withSavedWaveConfigCleanup(block: () -> Unit) {
        val originalStyle = loadAppConfig(AppConfigKeys.LAST_WAVE_STYLE)
        val originalRecent = loadAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES)
        try {
            saveAppConfig(AppConfigKeys.LAST_WAVE_STYLE, "")
            block()
        } finally {
            saveAppConfig(AppConfigKeys.LAST_WAVE_STYLE, originalStyle.orEmpty())
            saveAppConfig(AppConfigKeys.RECENT_THEMATIC_WAVES, originalRecent.orEmpty())
        }
    }

    private suspend fun awaitWaveIdle(wave: WaveManager) {
        withTimeout(5_000L) {
            while (wave.isWaveLoading) delay(10L)
        }
    }

    private val restoredSession = LastPlaybackSession(
        type = LastPlaybackType.WAVE,
        lastTrackId = "saved-1",
        lastTrackTitle = "Saved Song",
        lastArtistName = "Saved Artist",
        lastDurationMs = 180_000L,
    )

    @Test
    fun offlineStartupRestorePreservesGenreAndSavedStyleWithoutPersonalFallback() = withSavedWaveConfigCleanup {
        runBlocking {
            val requestedSeeds = mutableListOf<List<String>>()
            val errors = mutableListOf<String>()
            val repo = createMockRepository { request ->
                if (request.url.encodedPath == "/rotor/session/new") {
                    requestedSeeds += extractSeeds(request)
                }
                throw IOException("Unable to resolve host api.music.yandex.ru")
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
                onError = { errors += it },
            )
            try {
                wave.restoreSession(restoredSession.copy(waveTitle = "Рок", waveSeeds = listOf("genre:rock")))
                awaitWaveIdle(wave)

                assertEquals("Рок", wave.currentWaveTitle)
                assertEquals(listOf("genre:rock"), wave.currentWaveSeeds)
                assertEquals("saved-1", wave.currentWaveTrack?.id)
                assertTrue(wave.isWaveMode)
                assertNull(wave.waveRadioSessionId)

                val saved = wave.loadSavedWaveStyle()
                assertNotNull(saved)
                assertEquals("Рок", saved.title)
                assertEquals(listOf("genre:rock"), saved.seeds)

                assertTrue(requestedSeeds.isNotEmpty())
                assertTrue(requestedSeeds.all { it == listOf("genre:rock") }, "Must never fall back to user:onyourwave: $requestedSeeds")
                assertTrue(errors.isEmpty(), "Background restore should not spam error toasts: $errors")
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun forbiddenErrorOnThematicWaveReportsErrorWithoutResettingToPersonalWave() = withSavedWaveConfigCleanup {
        runBlocking {
            val requestedSeeds = mutableListOf<List<String>>()
            val errors = mutableListOf<String>()
            val repo = createMockRepository { request ->
                if (request.url.encodedPath == "/rotor/session/new") {
                    requestedSeeds += extractSeeds(request)
                    respond(
                        content = """{"error":{"message":"Требуется Яндекс Плюс"}}""",
                        status = HttpStatusCode.Forbidden,
                        headers = jsonHeaders,
                    )
                } else {
                    respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
                onError = { errors += it },
            )
            try {
                wave.startThematicWave("Джаз", listOf("genre:jazz"), autoPlay = true)
                awaitWaveIdle(wave)

                assertEquals("Джаз", wave.currentWaveTitle)
                assertEquals(listOf("genre:jazz"), wave.currentWaveSeeds)
                assertEquals(listOf("genre:jazz"), wave.loadSavedWaveStyle()?.seeds)
                assertTrue(requestedSeeds.all { it == listOf("genre:jazz") })
                assertEquals(1, errors.size)
                assertFalse(errors.single().contains("Включаем Мою Волну"))
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun naturalCompletionAfterOfflineRestoreRestartsSameGenreNotPersonalWave() = withSavedWaveConfigCleanup {
        runBlocking {
            var online = false
            val requestedSeeds = mutableListOf<List<String>>()
            val repo = createMockRepository { request ->
                when (request.url.encodedPath) {
                    "/rotor/session/new" -> {
                        val seeds = extractSeeds(request)
                        requestedSeeds += seeds
                        if (!online) throw IOException("Network unreachable")
                        respond(
                            content = rotorResponseJson("metal-sid-1", "batch-1", listOf("m1", "m2")),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders,
                        )
                    }
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
            )
            try {
                wave.restoreSession(restoredSession.copy(waveTitle = "Метал", waveSeeds = listOf("genre:metal")))
                awaitWaveIdle(wave)
                assertNull(wave.waveRadioSessionId)
                assertEquals(listOf("genre:metal"), wave.currentWaveSeeds)

                online = true
                wave.onWaveTrackFinished()
                awaitWaveIdle(wave)

                assertEquals("Метал", wave.currentWaveTitle)
                assertEquals(listOf("genre:metal"), wave.currentWaveSeeds)
                assertEquals("metal-sid-1", wave.waveRadioSessionId)
                assertEquals(listOf("m1", "m2"), wave.waveTracks.map { it.id })
                assertTrue(requestedSeeds.all { it == listOf("genre:metal") }, "Unexpected seeds requested: $requestedSeeds")
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun playingRestoredTrackAfterOfflineBootReplenishesThematicWave() = withSavedWaveConfigCleanup {
        runBlocking {
            var online = false
            val requestedSeeds = mutableListOf<List<String>>()
            val repo = createMockRepository { request ->
                when (request.url.encodedPath) {
                    "/rotor/session/new" -> {
                        val seeds = extractSeeds(request)
                        requestedSeeds += seeds
                        if (!online) throw IOException("Offline")
                        respond(
                            content = rotorResponseJson("elec-sid-1", "batch-1", listOf("e1", "e2", "e3")),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders,
                        )
                    }
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
            )
            try {
                wave.restoreSession(restoredSession.copy(waveTitle = "Электроника", waveSeeds = listOf("genre:electronic")))
                awaitWaveIdle(wave)
                assertEquals(listOf("saved-1"), wave.waveTracks.map { it.id })
                assertNull(wave.waveRadioSessionId)

                online = true
                wave.playWaveTrack(0, TrackPlaySource.PLAY)
                withTimeout(5_000L) {
                    while (wave.waveTracks.size < 2) delay(10L)
                }

                assertEquals("Электроника", wave.currentWaveTitle)
                assertEquals(listOf("genre:electronic"), wave.currentWaveSeeds)
                assertEquals("elec-sid-1", wave.waveRadioSessionId)
                assertEquals(listOf("saved-1", "e1", "e2", "e3"), wave.waveTracks.map { it.id })
                assertTrue(requestedSeeds.all { it == listOf("genre:electronic") })
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun expiredRotorSessionRecreatesSameGenreOnNaturalCompletion() = withSavedWaveConfigCleanup {
        runBlocking {
            var sessionCounter = 0
            val requestedSeeds = mutableListOf<List<String>>()
            val repo = createMockRepository { request ->
                when (request.url.encodedPath) {
                    "/rotor/session/new" -> {
                        val seeds = extractSeeds(request)
                        requestedSeeds += seeds
                        sessionCounter++
                        val tracks = if (sessionCounter == 1) listOf("r1") else listOf("r2", "r3")
                        respond(
                            content = rotorResponseJson("rock-sid-$sessionCounter", "b-$sessionCounter", tracks),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders,
                        )
                    }
                    "/rotor/session/rock-sid-1/tracks" -> respond(
                        content = """{"error":{"message":"Session expired"}}""",
                        status = HttpStatusCode.NotFound,
                        headers = jsonHeaders,
                    )
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
            )
            try {
                wave.startThematicWave("Рок", listOf("genre:rock"), autoPlay = false)
                awaitWaveIdle(wave)
                assertEquals("rock-sid-1", wave.waveRadioSessionId)
                assertEquals(listOf("r1"), wave.waveTracks.map { it.id })

                wave.onWaveTrackFinished()
                awaitWaveIdle(wave)

                assertEquals("Рок", wave.currentWaveTitle)
                assertEquals(listOf("genre:rock"), wave.currentWaveSeeds)
                assertEquals("rock-sid-2", wave.waveRadioSessionId)
                assertEquals(listOf("r2", "r3"), wave.waveTracks.map { it.id })
                assertEquals(listOf(listOf("genre:rock"), listOf("genre:rock")), requestedSeeds)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun terminatedRotorSessionRecreatesSameGenreInsteadOfDroppingQueue() = withSavedWaveConfigCleanup {
        runBlocking {
            var sessionCounter = 0
            val requestedSeeds = mutableListOf<List<String>>()
            val repo = createMockRepository { request ->
                when (request.url.encodedPath) {
                    "/rotor/session/new" -> {
                        val seeds = extractSeeds(request)
                        requestedSeeds += seeds
                        sessionCounter++
                        val tracks = if (sessionCounter == 1) listOf("i1") else listOf("i2", "i3")
                        respond(
                            content = rotorResponseJson("indie-sid-$sessionCounter", "b-$sessionCounter", tracks),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders,
                        )
                    }
                    "/rotor/session/indie-sid-1/tracks" -> respond(
                        content = rotorResponseJson("indie-sid-1", "b-end", emptyList(), terminated = true),
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
            )
            try {
                wave.startThematicWave("Инди", listOf("genre:indie"), autoPlay = false)
                awaitWaveIdle(wave)
                assertEquals("indie-sid-1", wave.waveRadioSessionId)

                wave.skipWaveTrack()
                awaitWaveIdle(wave)

                assertEquals("Инди", wave.currentWaveTitle)
                assertEquals(listOf("genre:indie"), wave.currentWaveSeeds)
                assertEquals("indie-sid-2", wave.waveRadioSessionId)
                assertEquals(listOf("i2", "i3"), wave.waveTracks.map { it.id })
                assertEquals(listOf(listOf("genre:indie"), listOf("genre:indie")), requestedSeeds)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun switchingFromPersonalToFailedThematicWaveClearsPersonalSessionId() = withSavedWaveConfigCleanup {
        runBlocking {
            var allowRock = false
            val tracksPaths = mutableListOf<String>()
            val requestedSeeds = mutableListOf<List<String>>()
            val repo = createMockRepository { request ->
                when (request.url.encodedPath) {
                    "/rotor/session/new" -> {
                        val seeds = extractSeeds(request)
                        requestedSeeds += seeds
                        if (seeds == listOf("user:onyourwave")) {
                            respond(
                                content = rotorResponseJson("personal-sid", "b-p", listOf("p1", "p2")),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )
                        } else if (!allowRock) {
                            throw IOException("Temporary disconnect")
                        } else {
                            respond(
                                content = rotorResponseJson("rock-sid", "b-r", listOf("r1", "r2")),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )
                        }
                    }
                    else -> {
                        if (request.url.encodedPath.endsWith("/tracks")) {
                            tracksPaths += request.url.encodedPath
                        }
                        respond("{}", HttpStatusCode.OK, jsonHeaders)
                    }
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
            )
            try {
                wave.loadInitialWave(autoPlay = false)
                awaitWaveIdle(wave)
                assertEquals("personal-sid", wave.waveRadioSessionId)

                wave.startThematicWave("Рок", listOf("genre:rock"), autoPlay = false)
                awaitWaveIdle(wave)
                assertNull(wave.waveRadioSessionId, "Stale personal session ID must be cleared when switching to thematic wave")
                assertEquals(listOf("genre:rock"), wave.currentWaveSeeds)

                allowRock = true
                wave.loadNextWaveBatchAfterNaturalCompletion()
                awaitWaveIdle(wave)

                assertTrue(tracksPaths.none { it.contains("personal-sid") }, "Personal session leaked into thematic wave: $tracksPaths")
                assertEquals("rock-sid", wave.waveRadioSessionId)
                assertEquals(listOf("genre:rock"), wave.currentWaveSeeds)
                assertEquals(listOf("r1", "r2"), wave.waveTracks.map { it.id })
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun refreshYnisonSessionPreservesActiveThematicWave() = withSavedWaveConfigCleanup {
        runBlocking {
            val repo = createMockRepository { request ->
                when (request.url.encodedPath) {
                    "/rotor/session/new" -> respond(
                        content = rotorResponseJson("rock-sid", "b-r", listOf("r1", "r2")),
                        status = HttpStatusCode.OK,
                        headers = jsonHeaders,
                    )
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
            )
            try {
                wave.startThematicWave("Рок", listOf("genre:rock"), autoPlay = false)
                awaitWaveIdle(wave)
                assertEquals("rock-sid", wave.waveRadioSessionId)

                wave.refreshYnisonSession()
                withTimeout(5_000L) {
                    while (wave.isFetchingYnison) delay(10L)
                }

                assertEquals("Рок", wave.currentWaveTitle)
                assertEquals(listOf("genre:rock"), wave.currentWaveSeeds)
                assertEquals("rock-sid", wave.waveRadioSessionId)
                assertEquals(listOf("r1", "r2"), wave.waveTracks.map { it.id })
                assertEquals(listOf("genre:rock"), wave.loadSavedWaveStyle()?.seeds)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun restoreWaveHeaderPreventsEarlyPlayFromResettingToPersonalWave() = withSavedWaveConfigCleanup {
        runBlocking {
            val requestedSeeds = mutableListOf<List<String>>()
            val repo = createMockRepository { request ->
                when (request.url.encodedPath) {
                    "/rotor/session/new" -> {
                        requestedSeeds += extractSeeds(request)
                        respond(
                            content = rotorResponseJson("poprock-sid", "b-1", listOf("pr1", "pr2")),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders,
                        )
                    }
                    else -> respond("{}", HttpStatusCode.OK, jsonHeaders)
                }
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val wave = WaveManager(
                scope = scope,
                repository = repo,
                getAccessToken = { "test-token" },
            )
            try {
                wave.restoreWaveHeader("Поп-рок", listOf("genre:pop-rock"))
                assertFalse(wave.isWaveMode, "Header-only restore must not force wave mode during playlist restore")

                wave.resumeOrLoadWave(autoPlay = true, source = TrackPlaySource.PLAY)
                awaitWaveIdle(wave)

                assertEquals("Поп-рок", wave.currentWaveTitle)
                assertEquals(listOf("genre:pop-rock"), wave.currentWaveSeeds)
                assertEquals(listOf(listOf("genre:pop-rock")), requestedSeeds)
                assertEquals(listOf("pr1", "pr2"), wave.waveTracks.map { it.id })
            } finally {
                scope.cancel()
            }
        }
    }
}
