package io.github.audiz.player

import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.models.TrackR128Info
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrackLoudnessStoreTest {

    @Test
    fun recordsFindsAndRemovesSavedTrackLoudnessByPathAndTaste() = runBlocking {
        val storage = HashMap<String, String>()
        val scope = CoroutineScope(coroutineContext + Job())
        val store = TrackLoudnessStore(
            scope = scope,
            getMusicStoragePath = { "/tmp/music" },
            readStorage = { storage[it] },
            writeStorage = { path, content ->
                storage[path] = content
                true
            },
        )
        try {
            store.loadFromDisk()
            store.recordSavedTrack(
                filePath = "/tmp/music/YouTube/Enigma/Enigma — Mea Culpa.m4a",
                artist = "Enigma",
                title = "Mea Culpa",
                loudnessDb = -11.200001,
            )
            store.recordSavedTrack(
                filePath = "/tmp/music/LQ/Roxette/Roxette — It Must Have Been Love.m4a",
                artist = "Roxette",
                title = "It Must Have Been Love",
                loudnessDb = null,
                r128 = TrackR128Info(integratedLoudness = -10.8, truePeak = -0.5),
            )

            assertEquals(
                -11.2,
                store.findLoudnessDb("local:/tmp/music/YouTube/Enigma/Enigma — Mea Culpa.m4a"),
            )
            assertEquals(
                -11.2,
                store.findLoudnessDb(null, artist = "Enigma", title = "Mea Culpa"),
            )
            assertEquals(
                3.2,
                store.findLoudnessDb(null, artist = "Roxette", title = "It Must Have Been Love"),
            )

            store.removeTrack("/tmp/music/YouTube/Enigma/Enigma — Mea Culpa.m4a", "Enigma", "Mea Culpa")
            assertNull(store.findLoudnessDb("/tmp/music/YouTube/Enigma/Enigma — Mea Culpa.m4a"))
            assertNull(store.findLoudnessDb(null, artist = "Enigma", title = "Mea Culpa"))
        } finally {
            store.close()
            scope.cancel()
        }
    }

    @Test
    fun persistsAudioFeaturesBackwardsCompatiblyAndProtectsLongerMeasurements() = runBlocking {
        val path = TrackLoudnessStore.storagePath("/tmp/music")
        // Legacy v1 payload without feature maps must still load cleanly.
        val storage = HashMap<String, String>().apply {
            this[path] = """{"version":1,"byTaste":{"enigma::mea culpa":-10.5}}"""
        }
        val written = CompletableDeferred<Unit>()
        val scope = CoroutineScope(coroutineContext + Job())
        val store = TrackLoudnessStore(
            scope = scope,
            getMusicStoragePath = { "/tmp/music" },
            readStorage = { storage[it] },
            writeStorage = { p, content ->
                storage[p] = content
                written.complete(Unit)
                true
            },
        )
        try {
            store.loadFromDisk()
            assertEquals(-10.5, store.findLoudnessDb(null, artist = "Enigma", title = "Mea Culpa"))

            val fullPass = TrackAudioFeatures(
                energy = 0.82f,
                crestDb = 7.4f,
                bassRatio = 0.42f,
                midRatio = 0.36f,
                highRatio = 0.22f,
                analyzedSeconds = 185f,
            )
            store.recordAudioFeatures(
                filePath = "/tmp/music/Lazerpunk — Covenant.mp3",
                artist = "Lazerpunk",
                title = "Covenant",
                features = fullPass,
            )

            // Shorter skip measurement must not overwrite full-track measurement.
            val shortSkip = fullPass.copy(energy = 0.20f, analyzedSeconds = 18f)
            store.recordAudioFeatures(
                filePath = "/tmp/music/Lazerpunk — Covenant.mp3",
                artist = "Lazerpunk",
                title = "Covenant",
                features = shortSkip,
            )
            assertEquals(fullPass, store.findAudioFeatures(null, artist = "Lazerpunk", title = "Covenant"))

            withTimeout(2_000L) { written.await() }
            val reloaded = TrackLoudnessStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/music" },
                readStorage = { storage[it] },
                writeStorage = { p, content ->
                    storage[p] = content
                    true
                },
            )
            try {
                reloaded.loadFromDisk()
                assertEquals(fullPass, reloaded.findAudioFeatures("/tmp/music/Lazerpunk — Covenant.mp3"))
                assertEquals(fullPass, reloaded.findAudioFeatures(null, artist = "Lazerpunk", title = "Covenant"))
                assertTrue(reloaded.featuresByTasteSnapshot().isNotEmpty())

                reloaded.removeTrack("/tmp/music/Lazerpunk — Covenant.mp3", "Lazerpunk", "Covenant")
                assertNull(reloaded.findAudioFeatures("/tmp/music/Lazerpunk — Covenant.mp3"))
                assertNull(reloaded.findAudioFeatures(null, artist = "Lazerpunk", title = "Covenant"))
            } finally {
                reloaded.close()
            }
        } finally {
            store.close()
            scope.cancel()
        }
    }
}
