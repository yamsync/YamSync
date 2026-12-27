package io.github.audiz.addons

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackOverrideCoordinatorTest {

    private fun fakeHttpClient(
        handler: (String) -> Pair<HttpStatusCode, String>,
    ): HttpClient = HttpClient(MockEngine { request ->
        val (status, body) = handler(request.url.toString())
        respond(body, status)
    }) {
        install(HttpTimeout)
    }

    @Test
    fun settingsCombinePresetsCustomUrlsAndInlineRules() {
        val settings = TrackOverrideSettings(
            enabled = true,
            selectedPresetIds = listOf(
                TrackOverridePreset.FCENSOR_DATA.id,
                TrackOverridePreset.HAZZZ_ORIGINAL.id,
            ),
            customUrlsText = """
                # комментарий
                https://mirror.example.org/custom_list.json
                http://insecure.example.org/ignored.json
                123456 = https://cdn.example.org/manual/123456.mp3
                789:42=https://cdn.example.org/manual/789.m4a
            """.trimIndent(),
        )

        val urls = settings.activeListUrls()
        assertEquals(
            listOf(
                TrackOverridePreset.FCENSOR_DATA.url,
                TrackOverridePreset.HAZZZ_ORIGINAL.url,
                "https://mirror.example.org/custom_list.json",
            ),
            urls,
        )

        val inline = settings.inlineAudioOverrides()
        assertEquals(
            mapOf(
                "123456" to "https://cdn.example.org/manual/123456.mp3",
                "789" to "https://cdn.example.org/manual/789.m4a",
            ),
            inline,
        )
    }

    @Test
    fun coordinatorLoadsListCachesToDiskAndRestoresOffline() = runBlocking {
        val tempDir = Files.createTempDirectory("yamsync_override_test").toFile()
        var savedConfig: String? = null
        var catalogChangeCount = 0
        val sampleListJson = """
            {
              "sources": [
                {
                  "tracks": {
                    "101": { "title": "Clean Track", "durationMs": 180000 }
                  },
                  "tracksStorages": [
                    {
                      "urlTemplate": "cdn.example.org/audio/%%",
                      "trackIds": [101, 202]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val onlineClient = fakeHttpClient { url ->
            if (url == "https://lists.example.org/list_v2.json") {
                HttpStatusCode.OK to sampleListJson
            } else {
                HttpStatusCode.NotFound to "not found"
            }
        }
        val offlineClient = fakeHttpClient {
            HttpStatusCode.ServiceUnavailable to "offline"
        }

        try {
            val coordinator = TrackOverrideCoordinator(
                scope = this,
                getHttpClient = { onlineClient },
                getStorageBasePath = { tempDir.absolutePath },
                onCatalogChanged = { catalogChangeCount++ },
                loadRawConfig = { savedConfig },
                saveRawConfig = { savedConfig = it },
            )

            assertFalse(coordinator.isEnabled)
            assertNull(coordinator.resolveAudioUrl("101"))

            coordinator.togglePreset(TrackOverridePreset.FCENSOR_DATA.id, false)
            coordinator.saveCustomUrls(
                """
                https://lists.example.org/list_v2.json
                303=https://manual.example.org/303.mp3
                """.trimIndent()
            )
            coordinator.setEnabled(true)

            val cacheFile = tempDir.resolve("addons/fckcensor_cache.json")
            repeat(60) {
                if (!coordinator.uiState.isLoading &&
                    coordinator.uiState.audioCount == 3 &&
                    cacheFile.exists() &&
                    savedConfig?.contains("\"enabled\":true") == true
                ) {
                    return@repeat
                }
                delay(25)
            }

            assertTrue(coordinator.isEnabled)
            assertEquals(3, coordinator.uiState.audioCount)
            assertEquals("https://cdn.example.org/audio/101", coordinator.resolveAudioUrl("101"))
            assertEquals("https://cdn.example.org/audio/202", coordinator.resolveAudioUrl("202"))
            assertEquals("https://manual.example.org/303.mp3", coordinator.resolveAudioUrl("303"))
            assertEquals("Clean Track", coordinator.resolveTrackMeta("101")?.title)
            assertTrue(coordinator.isKnownOverrideUrl("https://cdn.example.org/audio/101"))
            assertNotNull(coordinator.catalogForUi)
            assertTrue(cacheFile.exists() && cacheFile.length() > 0L)
            assertTrue(catalogChangeCount >= 1)

            // Второй координатор поднимает настройки и кеш с диска даже без сети
            val restored = TrackOverrideCoordinator(
                scope = this,
                getHttpClient = { offlineClient },
                getStorageBasePath = { tempDir.absolutePath },
                loadRawConfig = { savedConfig },
                saveRawConfig = { savedConfig = it },
            )
            restored.initialize()
            repeat(40) {
                if (restored.uiState.audioCount == 3) return@repeat
                delay(25)
            }
            assertTrue(restored.isEnabled)
            assertEquals(3, restored.uiState.audioCount)
            assertEquals("https://cdn.example.org/audio/101", restored.resolveAudioUrl("101"))

            // Выключение мгновенно очищает активные замены
            coordinator.setEnabled(false)
            assertFalse(coordinator.isEnabled)
            assertNull(coordinator.resolveAudioUrl("101"))
            assertNull(coordinator.catalogForUi)
        } finally {
            onlineClient.close()
            offlineClient.close()
            tempDir.deleteRecursively()
        }
    }
}
