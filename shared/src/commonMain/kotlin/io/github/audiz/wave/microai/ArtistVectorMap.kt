package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.models.FullArtistInfo
import kotlinx.coroutines.withContext
import yandexmusicdownloader.shared.generated.resources.Res
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

internal data class VectorThresholds32d(
    val twin: Float,
    val subgenre: Float,
    val related: Float,
    val drift: Float,
)

internal data class ArtistSlotMeta(
    val slot: Int,
    val familyId: Int,
    val aiLevel: Int,
    val popularityBucket: Int,
    val canonicalYear: Int,
    val localScale: Float,
)

internal data class NeighborMatch(
    val slot: Int,
    val score: Float,
)

internal data class TrackSlotMatch(
    val primarySlot: Int,
    val secondarySlot: Int = -1,
)

internal class ArtistVectorMap private constructor(
    val version: Int,
    val basisEpoch: Int,
    val artistCount: Int,
    val thresholds: VectorThresholds32d,
    private val ymIds: IntArray,
    private val ymSlots: IntArray,
    private val nameHashes: LongArray,
    private val nameSlots: IntArray,
    private val vectorsInt8: ByteArray,
    private val metaBytes: ByteArray,
    private val namesRawLen: Int,
    private val namesDeflated: ByteArray,
) {
    private val decodedDisplayNames: List<String> by lazy {
        if (artistCount == 0) return@lazy emptyList()
        val raw = inflateRawDeflate(namesDeflated, namesRawLen)
        val lines = raw.decodeToString().split('\n')
        require(lines.size == artistCount) {
            "Display name count mismatch: ${lines.size} != $artistCount"
        }
        lines
    }

    private val slotToYmId: IntArray by lazy {
        val arr = IntArray(artistCount)
        for (i in ymIds.indices) {
            val slot = ymSlots[i]
            if (slot in 0 until artistCount && arr[slot] == 0) {
                arr[slot] = ymIds[i]
            }
        }
        arr
    }

    val ymIndexSize: Int get() = ymIds.size
    val nameIndexSize: Int get() = nameHashes.size

    fun ymArtistId(slot: Int): Long =
        if (slot in 0 until artistCount) slotToYmId[slot].toLong() else 0L

    fun findSlotByYmId(ymArtistId: Long): Int {
        if (ymArtistId <= 0L || ymArtistId > Int.MAX_VALUE) return -1
        val pos = binarySearchInt(ymIds, ymArtistId.toInt())
        return if (pos >= 0) ymSlots[pos] else -1
    }

    fun findSlotByName(rawName: String): Int {
        val candidates = ArtistNameNormalizer.lookupCandidates(rawName)
        for (key in candidates) {
            val pos = binarySearchLong(nameHashes, XxHash64.hashUtf8(key))
            if (pos >= 0) return nameSlots[pos]
        }
        return -1
    }

    private fun binarySearchInt(array: IntArray, target: Int): Int {
        var lo = 0
        var hi = array.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val value = array[mid]
            when {
                value < target -> lo = mid + 1
                value > target -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun binarySearchLong(array: LongArray, target: Long): Int {
        var lo = 0
        var hi = array.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val value = array[mid]
            when {
                value < target -> lo = mid + 1
                value > target -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    fun findSlot(artist: FullArtistInfo): Int {
        if (artist.id > 0L) {
            val byId = findSlotByYmId(artist.id)
            if (byId >= 0) return byId
        }
        return findSlotByName(artist.name)
    }

    fun familyId(slot: Int): Int = metaBytes[slot * META_STRIDE].toInt() and 0x0F

    fun aiLevel(slot: Int): Int = (metaBytes[slot * META_STRIDE].toInt() ushr 4) and 0x03

    fun popularityBucket(slot: Int): Int = (metaBytes[slot * META_STRIDE].toInt() ushr 6) and 0x03

    fun canonicalYear(slot: Int): Int {
        val code = metaBytes[slot * META_STRIDE + 1].toInt() and 0xFF
        return if (code == 0) 0 else 1900 + code
    }

    fun localScale(slot: Int): Float =
        SIGMA_TABLE[metaBytes[slot * META_STRIDE + 2].toInt() and 0xFF]

    fun meta(slot: Int): ArtistSlotMeta = ArtistSlotMeta(
        slot = slot,
        familyId = familyId(slot),
        aiLevel = aiLevel(slot),
        popularityBucket = popularityBucket(slot),
        canonicalYear = canonicalYear(slot),
        localScale = localScale(slot),
    )

    fun displayName(slot: Int): String = decodedDisplayNames[slot]

    fun searchArtistsByName(query: String, limit: Int = 24): List<String> {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || artistCount == 0 || limit <= 0) return emptyList()
        val needle = trimmed.lowercase()
        val exact = ArrayList<Pair<Int, String>>(4)
        val prefix = ArrayList<Pair<Int, String>>(limit * 2)
        val contains = ArrayList<Pair<Int, String>>(limit * 2)
        val names = decodedDisplayNames
        for (slot in 0 until artistCount) {
            if (aiLevel(slot) >= 2) continue
            val name = names[slot]
            if (name.isBlank()) continue
            val lower = name.lowercase()
            when {
                lower == needle -> exact.add(slot to name)
                lower.startsWith(needle) -> prefix.add(slot to name)
                needle.length >= 2 && lower.contains(needle) -> contains.add(slot to name)
            }
        }
        val order = compareByDescending<Pair<Int, String>> { popularityBucket(it.first) }
            .thenBy { it.second.length }
            .thenBy { it.second.lowercase() }
        exact.sortWith(order)
        prefix.sortWith(order)
        contains.sortWith(order)

        val seen = HashSet<String>(limit * 2)
        val out = ArrayList<String>(limit)
        for (bucket in listOf(exact, prefix, contains)) {
            for ((_, name) in bucket) {
                if (seen.add(name.lowercase())) {
                    out.add(name)
                    if (out.size >= limit) return out
                }
            }
        }
        return out
    }

    fun starterOnboardingArtists(preferredNames: List<String>, limit: Int = 20): List<String> {
        if (artistCount == 0 || limit <= 0) return emptyList()
        val seen = HashSet<String>(limit * 2)
        val out = ArrayList<String>(limit)
        for (candidate in preferredNames) {
            val slot = findSlotByName(candidate)
            if (slot < 0 || aiLevel(slot) >= 2) continue
            val display = displayName(slot)
            if (display.isNotBlank() && seen.add(display.lowercase())) {
                out.add(display)
                if (out.size >= limit) return out
            }
        }
        if (out.size < limit) {
            val familyCount = HashMap<Int, Int>()
            for (slot in 0 until artistCount) {
                if (aiLevel(slot) >= 2 || popularityBucket(slot) < 2) continue
                val fam = familyId(slot)
                if ((familyCount[fam] ?: 0) >= 3) continue
                val display = displayName(slot)
                if (display.isNotBlank() && seen.add(display.lowercase())) {
                    out.add(display)
                    familyCount[fam] = (familyCount[fam] ?: 0) + 1
                    if (out.size >= limit) break
                }
            }
        }
        return out
    }

    fun decodeVectorInto(slot: Int, dest: FloatArray): Boolean {
        if (slot < 0 || slot >= artistCount || dest.size < DIM) return false
        val base = slot * DIM
        var sumSq = 0f
        for (i in 0 until DIM) {
            val v = vectorsInt8[base + i].toFloat()
            dest[i] = v
            sumSq += v * v
        }
        if (sumSq <= 1e-12f) return false
        val invNorm = 1f / sqrt(sumSq)
        for (i in 0 until DIM) {
            dest[i] *= invNorm
        }
        return true
    }

    fun decodeVector(slot: Int): FloatArray? {
        val out = FloatArray(DIM)
        return if (decodeVectorInto(slot, out)) out else null
    }

    fun resolveTrackSlots(
        artists: List<FullArtistInfo>,
        fallbackArtistName: String,
    ): TrackSlotMatch? {
        var primarySlot = -1
        var secondarySlot = -1
        for (artist in artists) {
            val slot = findSlot(artist)
            if (slot < 0) continue
            if (primarySlot < 0) {
                primarySlot = slot
            } else if (slot != primarySlot && secondarySlot < 0) {
                secondarySlot = slot
                break
            }
        }
        if (primarySlot < 0 && fallbackArtistName.isNotBlank()) {
            primarySlot = findSlotByName(fallbackArtistName)
        }
        return if (primarySlot >= 0) TrackSlotMatch(primarySlot, secondarySlot) else null
    }

    /**
     * Resolves a track vector from structured artists (without splitting band names on commas).
     * For collaborations with >= 2 known artists, blends norm(0.70 * v(a1) + 0.30 * v(a2))
     * and preserves max(aiLevel) across both participants.
     */
    fun resolveTrackVectorInto(
        artists: List<FullArtistInfo>,
        fallbackArtistName: String,
        dest: FloatArray,
        scratch: FloatArray = FloatArray(DIM),
    ): ArtistSlotMeta? {
        val slots = resolveTrackSlots(artists, fallbackArtistName) ?: return null
        val primarySlot = slots.primarySlot
        val secondarySlot = slots.secondarySlot

        if (!decodeVectorInto(primarySlot, dest)) return null
        val primaryMeta = meta(primarySlot)
        if (secondarySlot >= 0 && decodeVectorInto(secondarySlot, scratch)) {
            var sumSq = 0f
            for (i in 0 until DIM) {
                val blended = COLLAB_PRIMARY_WEIGHT * dest[i] + COLLAB_SECONDARY_WEIGHT * scratch[i]
                dest[i] = blended
                sumSq += blended * blended
            }
            if (sumSq > 1e-12f) {
                val invNorm = 1f / sqrt(sumSq)
                for (i in 0 until DIM) dest[i] *= invNorm
            }
            val blendedScale = COLLAB_PRIMARY_WEIGHT * primaryMeta.localScale +
                COLLAB_SECONDARY_WEIGHT * localScale(secondarySlot)
            val combinedAiLevel = maxOf(primaryMeta.aiLevel, aiLevel(secondarySlot))
            return primaryMeta.copy(aiLevel = combinedAiLevel, localScale = blendedScale)
        }
        return primaryMeta
    }

    fun resolveAnchorSlotForSession(
        artists: List<FullArtistInfo>,
        fallbackArtistName: String,
        referenceFamilies: Set<Int>,
    ): Int {
        val slots = resolveTrackSlots(artists, fallbackArtistName) ?: return -1
        if (slots.secondarySlot >= 0 && artists.size > 1 && referenceFamilies.isNotEmpty()) {
            val primaryFam = familyId(slots.primarySlot)
            val secondaryFam = familyId(slots.secondarySlot)
            if (primaryFam !in referenceFamilies && secondaryFam in referenceFamilies) {
                return slots.secondarySlot
            }
        }
        return slots.primarySlot
    }

    /**
     * Evaluates anchor-scaled similarity between a track's resolved artist slots and a
     * concrete anchor artist slot (avoids scale collapse on cross-genre collaborations).
     */
    fun trackToAnchorLocalSimilarity(trackSlots: TrackSlotMatch, anchorSlot: Int): Float {
        val s1 = localSimilarityToAnchor(trackSlots.primarySlot, anchorSlot)
        if (trackSlots.secondarySlot < 0) return s1
        val s2 = localSimilarityToAnchor(trackSlots.secondarySlot, anchorSlot)
        return maxOf(s1, COLLAB_PRIMARY_WEIGHT * s1 + COLLAB_SECONDARY_WEIGHT * s2)
    }

    /**
     * Unattenuated max similarity across primary and featured artist slots for repulsion/dislike checks,
     * so collaborations featuring a rejected artist are not diluted to 0.30 below LOCAL_TWIN_THRESHOLD (0.35).
     */
    fun trackToAnchorMaxLocalSimilarity(trackSlots: TrackSlotMatch, anchorSlot: Int): Float {
        val s1 = localSimilarityToAnchor(trackSlots.primarySlot, anchorSlot)
        if (trackSlots.secondarySlot < 0) return s1
        return maxOf(s1, localSimilarityToAnchor(trackSlots.secondarySlot, anchorSlot))
    }

    fun cosineNormalized(normalizedQuery: FloatArray, slot: Int): Float {
        if (slot < 0 || slot >= artistCount) return 0f
        val base = slot * DIM
        var dot = 0f
        var sumSq = 0f
        for (i in 0 until DIM) {
            val v = vectorsInt8[base + i].toFloat()
            dot += normalizedQuery[i] * v
            sumSq += v * v
        }
        return if (sumSq <= 1e-12f) 0f else dot / sqrt(sumSq)
    }

    fun cosine(slotA: Int, slotB: Int): Float {
        if (slotA < 0 || slotA >= artistCount || slotB < 0 || slotB >= artistCount) return 0f
        val baseA = slotA * DIM
        val baseB = slotB * DIM
        var dot = 0f
        var normA = 0f
        var normB = 0f
        for (i in 0 until DIM) {
            val a = vectorsInt8[baseA + i].toFloat()
            val b = vectorsInt8[baseB + i].toFloat()
            dot += a * b
            normA += a * a
            normB += b * b
        }
        val denom = sqrt(normA * normB)
        return if (denom <= 1e-12f) 0f else dot / denom
    }

    // Scales distance solely by the anchor cone so broad/compilation candidates cannot inflate past closer cosine peers.
    fun anchorScaleScore(cosine: Float, anchorScale: Float): Float {
        if (cosine <= thresholds.drift) return 0f
        val dist = (1f - cosine).coerceAtLeast(0f)
        val denom = anchorScale.coerceAtLeast(SIGMA_MIN)
        return exp(-dist / denom)
    }

    fun localSimilarityToAnchor(candidateSlot: Int, anchorSlot: Int): Float {
        if (candidateSlot < 0 || candidateSlot >= artistCount || anchorSlot < 0 || anchorSlot >= artistCount) return 0f
        return anchorScaleScore(cosine(candidateSlot, anchorSlot), localScale(anchorSlot))
    }

    fun localScaleScore(cosine: Float, scaleA: Float, scaleB: Float): Float {
        if (cosine <= thresholds.drift) return 0f
        val dist = (1f - cosine).coerceAtLeast(0f)
        val denom = sqrt(scaleA * scaleB).coerceAtLeast(SIGMA_MIN)
        return exp(-dist / denom)
    }

    fun localSimilarity(slotA: Int, slotB: Int): Float {
        if (slotA < 0 || slotA >= artistCount || slotB < 0 || slotB >= artistCount) return 0f
        return localScaleScore(cosine(slotA, slotB), localScale(slotA), localScale(slotB))
    }

    fun localSimilarityNormalized(
        normalizedQuery: FloatArray,
        queryLocalScale: Float,
        slot: Int,
    ): Float {
        if (slot < 0 || slot >= artistCount) return 0f
        return anchorScaleScore(
            cosine = cosineNormalized(normalizedQuery, slot),
            anchorScale = queryLocalScale,
        )
    }

    fun topKNeighbors(
        normalizedQuery: FloatArray,
        k: Int,
        excludeSlot: Int = -1,
        excludeConfirmedAi: Boolean = true,
    ): List<NeighborMatch> = topKByScore(k, excludeSlot, excludeConfirmedAi) { slot ->
        cosineNormalized(normalizedQuery, slot)
    }

    fun topKLocalNeighbors(
        normalizedQuery: FloatArray,
        queryLocalScale: Float,
        k: Int,
        excludeSlot: Int = -1,
        excludeConfirmedAi: Boolean = true,
    ): List<NeighborMatch> = topKByScore(k, excludeSlot, excludeConfirmedAi) { slot ->
        localSimilarityNormalized(normalizedQuery, queryLocalScale, slot)
    }

    fun topKLocalNeighborsOfSlot(
        anchorSlot: Int,
        k: Int,
        excludeConfirmedAi: Boolean = true,
    ): List<NeighborMatch> {
        if (anchorSlot < 0 || anchorSlot >= artistCount || k <= 0) return emptyList()
        val vec = decodeVector(anchorSlot) ?: return emptyList()
        return topKLocalNeighbors(
            normalizedQuery = vec,
            queryLocalScale = localScale(anchorSlot),
            k = k,
            excludeSlot = anchorSlot,
            excludeConfirmedAi = excludeConfirmedAi,
        )
    }

    private inline fun topKByScore(
        k: Int,
        excludeSlot: Int,
        excludeConfirmedAi: Boolean,
        scorer: (Int) -> Float,
    ): List<NeighborMatch> {
        if (k <= 0 || artistCount == 0) return emptyList()
        val topSlots = IntArray(k) { -1 }
        val topScores = FloatArray(k) { Float.NEGATIVE_INFINITY }
        var filled = 0
        var minIdx = 0
        var minScore = Float.NEGATIVE_INFINITY

        for (slot in 0 until artistCount) {
            if (slot == excludeSlot) continue
            if (excludeConfirmedAi && aiLevel(slot) >= 2) continue
            val score = scorer(slot)
            if (filled < k) {
                topSlots[filled] = slot
                topScores[filled] = score
                filled++
                if (filled == k) {
                    minIdx = findMinIndex(topScores, k)
                    minScore = topScores[minIdx]
                }
            } else if (score > minScore) {
                topSlots[minIdx] = slot
                topScores[minIdx] = score
                minIdx = findMinIndex(topScores, k)
                minScore = topScores[minIdx]
            }
        }
        val result = ArrayList<NeighborMatch>(filled)
        for (i in 0 until filled) {
            result.add(NeighborMatch(topSlots[i], topScores[i]))
        }
        result.sortByDescending { it.score }
        return result
    }

    private fun findMinIndex(arr: FloatArray, len: Int): Int {
        var idx = 0
        var best = arr[0]
        for (i in 1 until len) {
            if (arr[i] < best) {
                best = arr[i]
                idx = i
            }
        }
        return idx
    }

    companion object {
        const val DIM: Int = 32
        const val HEADER_BYTES: Int = 44
        const val META_STRIDE: Int = 3
        const val SIGMA_MIN: Float = 0.002f
        const val SIGMA_MAX: Float = 0.60f
        const val LOCAL_TWIN_THRESHOLD: Float = 0.35f
        const val LOCAL_SUBGENRE_THRESHOLD: Float = 0.15f
        private const val MAX_NAMES_RAW_BYTES: Int = 16 * 1024 * 1024
        private const val FORMAT_VERSION: Byte = 2
        private const val COLLAB_PRIMARY_WEIGHT: Float = 0.70f
        private const val COLLAB_SECONDARY_WEIGHT: Float = 0.30f

        private val SIGMA_TABLE: FloatArray = FloatArray(256) { code ->
            val ratio = (SIGMA_MAX / SIGMA_MIN).toDouble()
            (SIGMA_MIN.toDouble() * exp(code.toDouble() * ln(ratio) / 255.0)).toFloat()
        }

        fun encodeLocalScale(sigma: Float): Byte {
            val clamped = sigma.coerceIn(SIGMA_MIN, SIGMA_MAX).toDouble()
            val ratio = (SIGMA_MAX / SIGMA_MIN).toDouble()
            val code = (255.0 * ln(clamped / SIGMA_MIN.toDouble()) / ln(ratio) + 0.5).toInt().coerceIn(0, 255)
            return code.toByte()
        }

        fun parse(bytes: ByteArray, validateNames: Boolean = false): ArtistVectorMap {
            require(
                bytes.size >= HEADER_BYTES &&
                    bytes[0] == 'Y'.code.toByte() &&
                    bytes[1] == 'A'.code.toByte() &&
                    bytes[2] == 'V'.code.toByte() &&
                    bytes[3] == FORMAT_VERSION,
            ) { "Unsupported artist_vectors.bin format" }

            val version = readIntLe(bytes, 4)
            val basisEpoch = readIntLe(bytes, 8)
            val sCount = readIntLe(bytes, 12)
            val mCount = readIntLe(bytes, 16)
            val hCount = readIntLe(bytes, 20)
            val thresholds = VectorThresholds32d(
                twin = Float.fromBits(readIntLe(bytes, 24)),
                subgenre = Float.fromBits(readIntLe(bytes, 28)),
                related = Float.fromBits(readIntLe(bytes, 32)),
                drift = Float.fromBits(readIntLe(bytes, 36)),
            )
            require(
                thresholds.twin.isFinite() &&
                    thresholds.subgenre.isFinite() &&
                    thresholds.related.isFinite() &&
                    thresholds.drift.isFinite() &&
                    thresholds.twin > thresholds.subgenre &&
                    thresholds.subgenre > thresholds.related &&
                    thresholds.related > thresholds.drift &&
                    thresholds.drift > 0f,
            ) { "Invalid thresholds in YAV header: $thresholds" }
            require(sCount >= 0 && mCount >= 0 && hCount >= 0) { "Negative section count in YAV header" }

            var off = HEADER_BYTES
            val expectedFixed = off.toLong() +
                mCount.toLong() * 8L +
                hCount.toLong() * 12L +
                sCount.toLong() * (DIM + META_STRIDE).toLong() +
                8L
            require(expectedFixed <= bytes.size.toLong()) { "Truncated artist_vectors.bin payload" }

            val ymIds = IntArray(mCount) { i ->
                val v = readIntLe(bytes, off + i * 4)
                if (i > 0) require(v > readIntLe(bytes, off + (i - 1) * 4)) { "ymIds not strictly ascending at $i" }
                v
            }
            off += mCount * 4
            val ymSlots = IntArray(mCount) {
                val slot = readIntLe(bytes, off + it * 4)
                require(slot in 0 until sCount) { "ymSlot out of bounds: $slot (S=$sCount)" }
                slot
            }
            off += mCount * 4

            val nameHashes = LongArray(hCount) { i ->
                val v = readLongLe(bytes, off + i * 8)
                if (i > 0) require(v > readLongLe(bytes, off + (i - 1) * 8)) { "nameHashes not strictly ascending at $i" }
                v
            }
            off += hCount * 8
            val nameSlots = IntArray(hCount) {
                val slot = readIntLe(bytes, off + it * 4)
                require(slot in 0 until sCount) { "nameSlot out of bounds: $slot (S=$sCount)" }
                slot
            }
            off += hCount * 4

            val vecBytesLen = sCount * DIM
            val vectorsInt8 = bytes.copyOfRange(off, off + vecBytesLen)
            off += vecBytesLen

            val metaBytesLen = sCount * META_STRIDE
            val metaBytes = bytes.copyOfRange(off, off + metaBytesLen)
            off += metaBytesLen

            val namesRawLen = readIntLe(bytes, off)
            val namesDeflatedLen = readIntLe(bytes, off + 4)
            off += 8
            require(
                namesRawLen in 0..MAX_NAMES_RAW_BYTES &&
                    namesDeflatedLen >= 0 &&
                    off.toLong() + namesDeflatedLen.toLong() == bytes.size.toLong(),
            ) {
                "Invalid display_name deflate block length"
            }
            val namesDeflated = bytes.copyOfRange(off, off + namesDeflatedLen)

            val map = ArtistVectorMap(
                version = version,
                basisEpoch = basisEpoch,
                artistCount = sCount,
                thresholds = thresholds,
                ymIds = ymIds,
                ymSlots = ymSlots,
                nameHashes = nameHashes,
                nameSlots = nameSlots,
                vectorsInt8 = vectorsInt8,
                metaBytes = metaBytes,
                namesRawLen = namesRawLen,
                namesDeflated = namesDeflated,
            )
            if (validateNames && sCount > 0) {
                map.displayName(0)
            }
            return map
        }

        private fun readIntLe(b: ByteArray, i: Int): Int =
            (b[i].toInt() and 0xFF) or
                ((b[i + 1].toInt() and 0xFF) shl 8) or
                ((b[i + 2].toInt() and 0xFF) shl 16) or
                ((b[i + 3].toInt() and 0xFF) shl 24)

        private fun readLongLe(b: ByteArray, i: Int): Long =
            (b[i].toLong() and 0xFFL) or
                ((b[i + 1].toLong() and 0xFFL) shl 8) or
                ((b[i + 2].toLong() and 0xFFL) shl 16) or
                ((b[i + 3].toLong() and 0xFFL) shl 24) or
                ((b[i + 4].toLong() and 0xFFL) shl 32) or
                ((b[i + 5].toLong() and 0xFFL) shl 40) or
                ((b[i + 6].toLong() and 0xFFL) shl 48) or
                ((b[i + 7].toLong() and 0xFFL) shl 56)
    }
}

internal suspend fun loadBundledArtistVectorMap(): ArtistVectorMap = withContext(DispatcherIO) {
    ArtistVectorMap.parse(Res.readBytes("files/artist_vectors.bin"), validateNames = true)
}
