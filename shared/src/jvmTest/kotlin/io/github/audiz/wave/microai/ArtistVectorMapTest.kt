package io.github.audiz.wave.microai

import io.github.audiz.models.FullArtistInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ArtistVectorMapTest {
    @Serializable
    private data class SanityVector(
        val utf8: String,
        @SerialName("signed_i64") val signedI64: Long,
    )

    @Serializable
    private data class NormCase(
        val raw: String,
        @SerialName("display_nfc") val displayNfc: String,
        @SerialName("unicode_key") val unicodeKey: String,
        @SerialName("match_key") val matchKey: String,
        @SerialName("match_xxh64_signed") val matchXxh64Signed: Long,
    )

    @Serializable
    private data class NormVectorsFile(
        @SerialName("xxh64_sanity") val xxh64Sanity: List<SanityVector>,
        val cases: List<NormCase>,
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `matches all Python cross-language normalization and xxHash64 vectors`() {
        val stream = javaClass.classLoader.getResourceAsStream("norm_test_vectors.json")
        assertNotNull(stream, "norm_test_vectors.json missing from test resources")
        val file = json.decodeFromString<NormVectorsFile>(stream.bufferedReader().readText())

        for (sv in file.xxh64Sanity) {
            assertEquals(
                sv.signedI64,
                XxHash64.hashUtf8(sv.utf8),
                "xxHash64 mismatch for '${sv.utf8}'",
            )
        }

        assertTrue(file.cases.size >= 60)
        for (c in file.cases) {
            assertEquals(
                c.displayNfc,
                ArtistNameNormalizer.cleanArtistDisplay(c.raw),
                "display_nfc mismatch for '${c.raw}'",
            )
            assertEquals(
                c.unicodeKey,
                ArtistNameNormalizer.normalizeUnicodeKey(c.raw),
                "unicode_key mismatch for '${c.raw}'",
            )
            val actualKey = ArtistNameNormalizer.normalizeArtistMatchKey(c.raw)
            assertEquals(c.matchKey, actualKey, "match_key mismatch for '${c.raw}'")
            assertEquals(
                c.matchXxh64Signed,
                XxHash64.hashUtf8(actualKey),
                "match_xxh64_signed mismatch for '${c.raw}' -> '$actualKey'",
            )
        }
    }

    @Test
    fun `parses YAV v1 binary, L2-normalizes int8 vectors, blends collaborations and filters AI`() {
        val bytes = buildSyntheticYav()
        val map = ArtistVectorMap.parse(bytes)

        assertEquals(1, map.version)
        assertEquals(1, map.basisEpoch)
        assertEquals(3, map.artistCount)
        assertEquals(0.75f, map.thresholds.twin, 1e-5f)

        val enigmaSlot = map.findSlotByYmId(89677L)
        assertEquals(0, enigmaSlot)
        assertEquals(0, map.findSlotByName("Enigma - Topic"))
        assertEquals(1, map.findSlotByName("Tyler, The Creator"))
        assertEquals(2, map.findSlotByName("AI Synth Bot"))

        assertEquals("Enigma", map.displayName(0))
        assertEquals("Tyler, The Creator", map.displayName(1))
        assertEquals(7, map.familyId(0))
        assertEquals(0, map.aiLevel(0))
        assertEquals(3, map.popularityBucket(0))
        assertEquals(1990, map.canonicalYear(0))
        assertEquals(2, map.aiLevel(2))

        val v0 = map.decodeVector(0)!!
        val norm0 = sqrt(v0.fold(0f) { acc, x -> acc + x * x })
        assertTrue(abs(norm0 - 1f) < 1e-5f)

        // Collaboration blending: 0.70 * e0 + 0.30 * e1 normalized.
        val blended = FloatArray(ArtistVectorMap.DIM)
        val meta = map.resolveTrackVectorInto(
            artists = listOf(
                FullArtistInfo(id = 89677L, name = "Enigma"),
                FullArtistInfo(id = 0L, name = "Tyler, The Creator"),
            ),
            fallbackArtistName = "",
            dest = blended,
        )
        assertNotNull(meta)
        assertEquals(0, meta.slot)
        val expectedNorm = sqrt(0.70f * 0.70f + 0.30f * 0.30f)
        assertEquals(0.70f / expectedNorm, blended[0], 1e-4f)
        assertEquals(0.30f / expectedNorm, blended[1], 1e-4f)

        // Confirmed AI (slot 2) has vector identical to slot 0, so it must be excluded when excludeConfirmedAi=true.
        val cleanNeighbors = map.topKNeighbors(v0, k = 2, excludeSlot = 0, excludeConfirmedAi = true)
        assertEquals(listOf(1), cleanNeighbors.map { it.slot })

        val allNeighbors = map.topKNeighbors(v0, k = 2, excludeSlot = 0, excludeConfirmedAi = false)
        assertEquals(listOf(2, 1), allNeighbors.map { it.slot })

        // Verify localScale decode accuracy and Cyrillic "&" <-> "и" lookup symmetry.
        assertEquals(0.05f, map.localScale(0), 0.002f)
        val cyrAnd = ArtistNameNormalizer.lookupCandidates("Король и Шут")
        assertTrue("король & шут" in cyrAnd, "Expected Cyrillic и -> & alias: $cyrAnd")
        val cyrAmp = ArtistNameNormalizer.lookupCandidates("Miyagi & Эндшпиль")
        assertTrue("miyagi и эндшпиль" in cyrAmp, "Expected Cyrillic & -> и alias: $cyrAmp")

        // Collaboration with confirmed AI must keep max(aiLevel) = 2.
        val aiCollabMeta = map.resolveTrackVectorInto(
            artists = listOf(
                FullArtistInfo(id = 89677L, name = "Enigma"),
                FullArtistInfo(id = 25000000L, name = "AI Synth Bot"),
            ),
            fallbackArtistName = "",
            dest = blended,
        )
        assertNotNull(aiCollabMeta)
        assertEquals(2, aiCollabMeta.aiLevel)
    }

    @Test
    fun `rejects malformed OTA binary payloads with bad slots, NaN thresholds, unsorted IDs or huge raw size`() {
        val valid = buildSyntheticYav()
        // Corrupt ymSlot[0] (offset 44 + M*4 = 56) to point past artistCount (3).
        val badSlot = valid.copyOf()
        ByteBuffer.wrap(badSlot).order(ByteOrder.LITTLE_ENDIAN).putInt(44 + 3 * 4, 999)
        assertFailsWith<IllegalArgumentException> { ArtistVectorMap.parse(badSlot) }

        // NaN threshold in drift (offset 36) must be rejected.
        val nanDrift = valid.copyOf()
        ByteBuffer.wrap(nanDrift).order(ByteOrder.LITTLE_ENDIAN).putFloat(36, Float.NaN)
        assertFailsWith<IllegalArgumentException> { ArtistVectorMap.parse(nanDrift) }

        // Unsorted ymIds (swap ymIds[0] and ymIds[1] at offset 44).
        val unsortedYm = valid.copyOf()
        val uBuf = ByteBuffer.wrap(unsortedYm).order(ByteOrder.LITTLE_ENDIAN)
        val a = uBuf.getInt(44)
        val b = uBuf.getInt(48)
        uBuf.putInt(44, b)
        uBuf.putInt(48, a)
        assertFailsWith<IllegalArgumentException> { ArtistVectorMap.parse(unsortedYm) }

        // Truncate trailing byte of deflate payload.
        assertFailsWith<IllegalArgumentException> {
            ArtistVectorMap.parse(valid.copyOf(valid.size - 1))
        }
    }

    @Test
    fun `parses real bundled 60k artist_vectors_bin and verifies Golden lookups, localScale and AI isolation`() {
        val candidates = listOf(
            File("src/commonMain/composeResources/files/artist_vectors.bin"),
            File("shared/src/commonMain/composeResources/files/artist_vectors.bin"),
        )
        val binFile = candidates.firstOrNull { it.exists() }
        assertNotNull(binFile, "Bundled artist_vectors.bin not found in ${candidates.map { it.absolutePath }}")

        val t0 = System.nanoTime()
        val map = ArtistVectorMap.parse(binFile.readBytes(), validateNames = true)
        val parseMs = (System.nanoTime() - t0) / 1_000_000.0

        assertEquals(60_000, map.artistCount)
        assertTrue(map.ymIndexSize > 50_000)
        assertTrue(map.nameIndexSize >= 60_000)
        assertTrue(map.thresholds.twin > map.thresholds.subgenre)
        assertTrue(map.thresholds.subgenre > map.thresholds.related)
        assertTrue(map.thresholds.related > map.thresholds.drift)
        assertTrue(map.thresholds.drift > 0f)

        // Exact YM ID <-> name lookup agreement on live artists.
        val expectedMatches = listOf(
            89677L to "Enigma",
            73216L to "Within Temptation",
            41075L to "Кино",
            11818L to "Hans Zimmer",
            36810L to "Depeche Mode",
            10563L to "ERA",
            13905L to "Daft Punk",
            358612L to "ДДТ",
            3246342L to "Скриптонит",
        )
        for ((ymId, name) in expectedMatches) {
            val byId = map.findSlotByYmId(ymId)
            val byName = map.findSlotByName(name)
            assertTrue(byId >= 0, "Missing YM ID $ymId ($name)")
            assertEquals(byId, byName, "Slot mismatch for $name")
            assertEquals(0, map.aiLevel(byId), "$name must have aiLevel=0")
        }

        // Traps must never appear in the exported map.
        assertEquals(-1, map.findSlotByName("Various Artists"))
        assertEquals(-1, map.findSlotByName("KIRA WEST"))
        assertEquals(-1, map.findSlotByName("The Mosh Pit"))

        // Bundled local map excludes confirmed AI artists completely.
        assertEquals(-1, map.findSlotByYmId(24218269L))
        for (slot in 0 until map.artistCount) {
            assertTrue(map.aiLevel(slot) < 2, "Confirmed AI slot $slot (${map.displayName(slot)}) must not be bundled")
        }

        // Density-normalized localScale must equalize tight regional cones (ДДТ, Скриптонит)
        // and wide international scenes (Daft Punk, Enigma).
        fun countLocalTwins(slot: Int): Int {
            val v = map.decodeVector(slot)!!
            val s = map.localScale(slot)
            var count = 0
            for (i in 0 until map.artistCount) {
                if (i == slot || map.aiLevel(i) >= 2) continue
                if (map.localSimilarityNormalized(v, s, i) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) count++
            }
            return count
        }

        val daftSlot = map.findSlotByYmId(13905L)
        val ddtSlot = map.findSlotByYmId(358612L)
        val skripSlot = map.findSlotByYmId(3246342L)
        val daftTwins = countLocalTwins(daftSlot)
        val ddtTwins = countLocalTwins(ddtSlot)
        val skripTwins = countLocalTwins(skripSlot)
        assertTrue(daftTwins in 1..20, "Daft Punk local twins out of range: $daftTwins")
        assertTrue(ddtTwins in 1..25, "ДДТ local twins should not explode: $ddtTwins")
        assertTrue(skripTwins in 1..25, "Скриптонит local twins should not explode: $skripTwins")

        // Cross-scene collaboration (Кино + Daft Punk) must keep full local similarity to Кино via slot evaluation.
        val kinoSlot = map.findSlotByYmId(41075L)
        val crossCollabSlots = map.resolveTrackSlots(
            artists = listOf(
                FullArtistInfo(id = 41075L, name = "Кино"),
                FullArtistInfo(id = 13905L, name = "Daft Punk"),
            ),
            fallbackArtistName = "",
        )
        assertNotNull(crossCollabSlots)
        assertTrue(map.trackToAnchorLocalSimilarity(crossCollabSlots, kinoSlot) >= 0.99f)

        // Neighbor quality + scan latency check.
        val enigmaSlot = map.findSlotByYmId(89677L)
        val enigmaVec = map.decodeVector(enigmaSlot)!!
        val tScan = System.nanoTime()
        val enigmaTop = map.topKLocalNeighbors(
            enigmaVec,
            map.localScale(enigmaSlot),
            k = 10,
            excludeSlot = enigmaSlot,
            excludeConfirmedAi = true,
        )
        val scanMs = (System.nanoTime() - tScan) / 1_000_000.0
        assertEquals(10, enigmaTop.size)
        assertTrue(enigmaTop.all { map.aiLevel(it.slot) < 2 })
        val enigmaTopNames = enigmaTop.map { map.displayName(it.slot) }.toSet()
        assertTrue("Deep Forest" in enigmaTopNames, "Expected Deep Forest in Enigma top-10: $enigmaTopNames")

        val wtSlot = map.findSlotByYmId(73216L)
        val wtTopNames = map.topKLocalNeighbors(map.decodeVector(wtSlot)!!, map.localScale(wtSlot), k = 10, excludeSlot = wtSlot)
            .map { map.displayName(it.slot) }
            .toSet()
        assertTrue("Charlotte Wessels" in wtTopNames || "Delain" in wtTopNames || "Krypteria" in wtTopNames, "WT top-10: $wtTopNames")

        val hzSlot = map.findSlotByYmId(11818L)
        val hzTopNames = map.topKLocalNeighbors(map.decodeVector(hzSlot)!!, map.localScale(hzSlot), k = 10, excludeSlot = hzSlot)
            .map { map.displayName(it.slot) }
            .toSet()
        assertTrue("Ramin Djawadi" in hzTopNames && "Lorne Balfe" in hzTopNames, "HZ top-10: $hzTopNames")

        println(
            "Real YAV v2 parsed in ${"%.1f".format(parseMs)} ms, 60k localTopK scan in ${"%.2f".format(scanMs)} ms " +
                "(twins: DaftPunk=$daftTwins, DDT=$ddtTwins, Skrip=$skripTwins)",
        )
    }

    private fun buildSyntheticYav(): ByteArray {
        val names = listOf("Enigma", "Tyler, The Creator", "AI Synth Bot")
        val ymPairs = listOf(89677 to 0, 100001 to 1, 25000000 to 2).sortedBy { it.first }
        val hashPairs = names.mapIndexed { slot, n ->
            XxHash64.hashUtf8(ArtistNameNormalizer.normalizeArtistMatchKey(n)) to slot
        }.sortedBy { it.first }

        val rawNames = names.joinToString("\n").encodeToByteArray()
        val deflater = Deflater(Deflater.BEST_COMPRESSION, /* nowrap = */ true)
        deflater.setInput(rawNames)
        deflater.finish()
        val outDef = ByteArrayOutputStream()
        val tmp = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(tmp)
            outDef.write(tmp, 0, n)
        }
        deflater.end()
        val deflated = outDef.toByteArray()

        val totalSize = 44 + ymPairs.size * 8 + hashPairs.size * 12 + 3 * 32 + 3 * ArtistVectorMap.META_STRIDE + 8 + deflated.size
        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('Y'.code.toByte()).put('A'.code.toByte()).put('V'.code.toByte()).put(2.toByte())
        buf.putInt(1) // version
        buf.putInt(1) // basis_epoch
        buf.putInt(3) // S
        buf.putInt(ymPairs.size) // M
        buf.putInt(hashPairs.size) // H
        buf.putFloat(0.75f)
        buf.putFloat(0.55f)
        buf.putFloat(0.35f)
        buf.putFloat(0.15f)
        buf.putInt(0) // flags

        for ((id, _) in ymPairs) buf.putInt(id)
        for ((_, slot) in ymPairs) buf.putInt(slot)
        for ((h, _) in hashPairs) buf.putLong(h)
        for ((_, slot) in hashPairs) buf.putInt(slot)

        // Slot 0: e_0; Slot 1: e_1; Slot 2 (AI): e_0.
        val vecs = ByteArray(3 * 32)
        vecs[0] = 127
        vecs[32 + 1] = 127
        vecs[64] = 127
        buf.put(vecs)

        // Meta bytes: [family | ai<<4 | pop<<6, yearCode, localScaleU8]
        val scale0 = ArtistVectorMap.encodeLocalScale(0.05f)
        val scale1 = ArtistVectorMap.encodeLocalScale(0.10f)
        val scale2 = ArtistVectorMap.encodeLocalScale(0.05f)
        buf.put((7 or (0 shl 4) or (3 shl 6)).toByte()).put(90.toByte()).put(scale0)
        buf.put((3 or (0 shl 4) or (2 shl 6)).toByte()).put(111.toByte()).put(scale1)
        buf.put((1 or (2 shl 4) or (1 shl 6)).toByte()).put(126.toByte()).put(scale2)

        buf.putInt(rawNames.size)
        buf.putInt(deflated.size)
        buf.put(deflated)
        return buf.array()
    }
}
