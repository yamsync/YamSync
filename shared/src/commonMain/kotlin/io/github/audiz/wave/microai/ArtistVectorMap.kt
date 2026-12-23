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
    val cosine: Float,
)

/**
 * Compact SoA reader for `artist_vectors.bin` ("YAV\x02", little-endian).
 * Vectors are stored as int8[32] without per-vector scale; decoding always L2-normalizes.
 * Each artist carries a 1-byte log-quantized local scale sigma_u = max(0.002, 1 - r10(u))
 * for Zelnik-Manor & Perona density-invariant similarity across tight and wide scenes.
 */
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

    val ymIndexSize: Int get() = ymIds.size
    val nameIndexSize: Int get() = nameHashes.size

    fun findSlotByYmId(ymArtistId: Long): Int {
        if (ymArtistId <= 0L || ymArtistId > Int.MAX_VALUE) return -1
        val pos = ymIds.binarySearch(ymArtistId.toInt())
        return if (pos >= 0) ymSlots[pos] else -1
    }

    fun findSlotByName(rawName: String): Int {
        val candidates = ArtistNameNormalizer.lookupCandidates(rawName)
        for (key in candidates) {
            val pos = nameHashes.binarySearch(XxHash64.hashUtf8(key))
            if (pos >= 0) return nameSlots[pos]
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

    /**
     * Resolves a track vector from structured artists (without splitting band names on commas).
     * For collaborations with >= 2 known artists, blends norm(0.70 * v(a1) + 0.30 * v(a2)).
     */
    fun resolveTrackVectorInto(
        artists: List<FullArtistInfo>,
        fallbackArtistName: String,
        dest: FloatArray,
        scratch: FloatArray = FloatArray(DIM),
    ): ArtistSlotMeta? {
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
        if (primarySlot < 0) return null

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
            return primaryMeta.copy(localScale = blendedScale)
        }
        return primaryMeta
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

    /**
     * Density-normalized similarity in [0, 1] compensating for anisotropic 32D cone tightness
     * across regional/niche scenes vs sprawling international scenes.
     */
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
        return localScaleScore(
            cosine = cosineNormalized(normalizedQuery, slot),
            scaleA = queryLocalScale,
            scaleB = localScale(slot),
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
        result.sortByDescending { it.cosine }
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

        fun parse(bytes: ByteArray): ArtistVectorMap {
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
            require(sCount >= 0 && mCount >= 0 && hCount >= 0) { "Negative section count in YAV header" }

            var off = HEADER_BYTES
            val expectedFixed = off.toLong() +
                mCount.toLong() * 8L +
                hCount.toLong() * 12L +
                sCount.toLong() * (DIM + META_STRIDE).toLong() +
                8L
            require(expectedFixed <= bytes.size.toLong()) { "Truncated artist_vectors.bin payload" }

            val ymIds = IntArray(mCount) { readIntLe(bytes, off + it * 4) }
            off += mCount * 4
            val ymSlots = IntArray(mCount) {
                val slot = readIntLe(bytes, off + it * 4)
                require(slot in 0 until sCount) { "ymSlot out of bounds: $slot (S=$sCount)" }
                slot
            }
            off += mCount * 4

            val nameHashes = LongArray(hCount) { readLongLe(bytes, off + it * 8) }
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
            require(namesRawLen >= 0 && namesDeflatedLen >= 0 && off.toLong() + namesDeflatedLen.toLong() == bytes.size.toLong()) {
                "Invalid display_name deflate block length"
            }
            val namesDeflated = bytes.copyOfRange(off, off + namesDeflatedLen)

            return ArtistVectorMap(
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
    ArtistVectorMap.parse(Res.readBytes("files/artist_vectors.bin"))
}
