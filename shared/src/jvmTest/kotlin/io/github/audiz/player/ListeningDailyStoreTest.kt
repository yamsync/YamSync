package io.github.audiz.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ListeningDailyStoreTest {

    @Test
    fun formatLocalDateIsoHandlesLeapYearsAndTimezoneShift() {
        // 2024-02-29T12:00:00Z = 1709208000000 ms
        assertEquals("2024-02-29", formatLocalDateIso(1_709_208_000_000L, 0L))
        // 2024-03-01T00:00:00Z = 1709251200000 ms
        assertEquals("2024-03-01", formatLocalDateIso(1_709_251_200_000L, 0L))
        // 2026-12-31T22:00:00Z = 1798754400000 ms; with UTC+5 shifts to 2027-01-01
        val dec31LateUtc = 1_798_754_400_000L
        assertEquals("2026-12-31", formatLocalDateIso(dec31LateUtc, 0L))
        assertEquals("2027-01-01", formatLocalDateIso(dec31LateUtc, 5 * 3_600_000L))
    }

    @Test
    fun aggregatesListeningSecondsAndPersistsAcrossReload() = runBlocking {
        val storage = HashMap<String, String>()
        val scope = CoroutineScope(coroutineContext + Job())
        var now = 1_709_208_000_000L // 2024-02-29T12:00:00Z
        val store = ListeningDailyStore(
            scope = scope,
            getMusicStoragePath = { "/tmp/music" },
            readStorage = { storage[it] },
            writeStorage = { path, raw ->
                storage[path] = raw
                true
            },
            nowMs = { now },
            tzOffsetMs = { 0L },
        )
        try {
            store.loadFromDisk()
            store.recordListening("Garbage", listenedMs = 10_000L) // below 15s threshold
            store.recordListening("Garbage", listenedMs = 120_000L)
            store.recordListening("Garbage", listenedMs = 95_000L)
            store.recordListening("Enigma", listenedMs = 180_000L)

            now += 86_400_000L // 2024-03-01
            store.recordListening("Enigma", listenedMs = 200_000L)

            val snap = store.snapshot()
            assertEquals(215L, snap.days["2024-02-29"]?.get("Garbage"))
            assertEquals(180L, snap.days["2024-02-29"]?.get("Enigma"))
            assertEquals(200L, snap.days["2024-03-01"]?.get("Enigma"))

            val path = ListeningDailyStore.storagePath("/tmp/music")
            repeat(50) {
                if (storage[path]?.contains("2024-03-01") == true) return@repeat
                delay(20)
            }
            assertTrue(storage[path]?.contains("Garbage") == true)

            val reloaded = ListeningDailyStore(
                scope = scope,
                getMusicStoragePath = { "/tmp/music" },
                readStorage = { storage[it] },
                writeStorage = { _, _ -> true },
                nowMs = { now },
                tzOffsetMs = { 0L },
            )
            try {
                reloaded.loadFromDisk()
                val loadedSnap = reloaded.snapshot()
                assertEquals(215L, loadedSnap.days["2024-02-29"]?.get("Garbage"))
                assertEquals(200L, loadedSnap.days["2024-03-01"]?.get("Enigma"))
                assertFalse(loadedSnap.days["2024-02-29"]?.containsKey("") == true)
            } finally {
                reloaded.close()
            }
        } finally {
            store.close()
            scope.cancel()
        }
    }
}
