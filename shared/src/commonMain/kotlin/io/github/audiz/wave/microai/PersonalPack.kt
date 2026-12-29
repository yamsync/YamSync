package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.external.defaultYouTubeCoverUrl
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.readBinaryFile
import io.github.audiz.util.AppLogger
import io.github.audiz.writeBinaryFileAtomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

internal data class PersonalPackEntry(
    val trackIndex: Int,
    val artistIndex: Int,
    val artistName: String,
    val ymArtistId: Long,
    val title: String,
    val ymTrackId: Long,
    val ytVideoId: String?,
    val durationSec: Int,
    val year: Int,
    val flags: Int,
    val aiLevel: Int,
    val familyId: Int,
) {
    val hasYm: Boolean get() = ymTrackId > 0L && (flags and PersonalPack.FLAG_HAS_YM) != 0
    val ymAvailable: Boolean get() = hasYm && (flags and PersonalPack.FLAG_YM_AVAILABLE) != 0
    val hasYt: Boolean get() = !ytVideoId.isNullOrEmpty() && (flags and PersonalPack.FLAG_HAS_YT) != 0
}

internal class PersonalPack private constructor(
    val version: Int,
    val basisEpoch: Int,
    val trackCount: Int,
    val artistCount: Int,
    private val artistYmIds: IntArray,
    private val artistMeta2B: ByteArray,
    private val trkArtistIdx: ShortArray,
    private val trkYmIds: IntArray,
    private val trkYtPacked9B: ByteArray,
    private val trkDurSec: ShortArray,
    private val trkYearCodes: ByteArray,
    private val trkFlags: ByteArray,
    private val trkVecsInt8: ByteArray,
    private val stringsRawLen: Int,
    private val stringsDeflated: ByteArray,
) {
    private val decodedStrings: List<String> by lazy {
        if (artistCount == 0 && trackCount == 0) return@lazy emptyList()
        val raw = inflateRawDeflate(stringsDeflated, stringsRawLen)
        val lines = raw.decodeToString().split('\n')
        require(lines.size == artistCount + trackCount) {
            "PersonalPack string count mismatch: ${lines.size} != ${artistCount + trackCount}"
        }
        lines
    }

    private val trackIndexByCanonicalId: Map<String, Int> by lazy {
        val map = HashMap<String, Int>(trackCount * 3)
        for (idx in 0 until trackCount) {
            val ym = trkYmIds[idx].toLong() and 0xFFFFFFFFL
            if (ym > 0L) {
                map[ym.toString()] = idx
            }
            val yt = SeedCatalog.unpackYtVideoId9b(trkYtPacked9B, idx * YT_PACKED_BYTES)
            if (!yt.isNullOrEmpty()) {
                map["yt:$yt"] = idx
            }
        }
        map
    }

    fun validateStrings() {
        decodedStrings
    }

    fun artistDisplayName(artistIndex: Int): String = decodedStrings[artistIndex]

    fun trackTitle(trackIndex: Int): String = decodedStrings[artistCount + trackIndex]

    fun artistYmId(artistIndex: Int): Long = artistYmIds[artistIndex].toLong()

    fun artistFamilyId(artistIndex: Int): Int = artistMeta2B[artistIndex * 2].toInt() and 0x0F

    fun artistAiLevel(artistIndex: Int): Int = (artistMeta2B[artistIndex * 2].toInt() ushr 4) and 0x03

    fun entryAt(trackIndex: Int): PersonalPackEntry {
        val aIdx = trkArtistIdx[trackIndex].toInt() and 0xFFFF
        val ym = trkYmIds[trackIndex].toLong() and 0xFFFFFFFFL
        val yt = SeedCatalog.unpackYtVideoId9b(trkYtPacked9B, trackIndex * YT_PACKED_BYTES)
        val dur = trkDurSec[trackIndex].toInt() and 0xFFFF
        val yc = trkYearCodes[trackIndex].toInt() and 0xFF
        val yr = if (yc == 0) 0 else 1900 + yc
        val fl = trkFlags[trackIndex].toInt() and 0xFF
        return PersonalPackEntry(
            trackIndex = trackIndex,
            artistIndex = aIdx,
            artistName = artistDisplayName(aIdx),
            ymArtistId = artistYmId(aIdx),
            title = trackTitle(trackIndex),
            ymTrackId = ym,
            ytVideoId = yt,
            durationSec = dur,
            year = yr,
            flags = fl,
            aiLevel = artistAiLevel(aIdx),
            familyId = artistFamilyId(aIdx),
        )
    }

    fun decodeTrackVector(trackIndex: Int): FloatArray? {
        if (trackIndex < 0 || trackIndex >= trackCount) return null
        val out = FloatArray(VECTOR_DIM)
        val base = trackIndex * VECTOR_DIM
        var sumSq = 0f
        for (i in 0 until VECTOR_DIM) {
            val v = trkVecsInt8[base + i].toFloat()
            out[i] = v
            sumSq += v * v
        }
        if (sumSq <= 1e-12f) return null
        val invNorm = 1f / sqrt(sumSq)
        for (i in 0 until VECTOR_DIM) {
            out[i] *= invNorm
        }
        return out
    }

    fun decodeTrackVectorById(trackId: String): FloatArray? {
        val norm = normalizeCanonicalTrackId(trackId)
        val idx = trackIndexByCanonicalId[norm] ?: return null
        return decodeTrackVector(idx)
    }

    fun groupTrackIndicesByArtistSlot(map: ArtistVectorMap): Map<Int, IntArray> {
        if (trackCount == 0 || map.basisEpoch != basisEpoch) return emptyMap()
        val packArtistToSlot = IntArray(artistCount) { aIdx ->
            val ymAid = artistYmId(aIdx)
            val byId = if (ymAid > 0L) map.findSlotByYmId(ymAid) else -1
            if (byId >= 0) byId else map.findSlotByName(artistDisplayName(aIdx))
        }
        val buckets = HashMap<Int, MutableList<Int>>()
        for (idx in 0 until trackCount) {
            val aIdx = trkArtistIdx[idx].toInt() and 0xFFFF
            val slot = packArtistToSlot[aIdx]
            if (slot >= 0) {
                buckets.getOrPut(slot) { ArrayList(4) }.add(idx)
            }
        }
        val out = HashMap<Int, IntArray>(buckets.size * 2)
        for ((slot, list) in buckets) {
            out[slot] = list.toIntArray()
        }
        return out
    }

    fun buildPlayableTrack(
        trackIndex: Int,
        preferYandex: Boolean,
        allowYandex: Boolean,
        allowYouTube: Boolean,
        isDeadTrackId: (String) -> Boolean = { false },
    ): FullTrackInfo? {
        if (!allowYandex && !allowYouTube) return null
        if (trackIndex < 0 || trackIndex >= trackCount) return null
        val entry = entryAt(trackIndex)
        val ymIdStr = if (allowYandex && entry.ymAvailable) entry.ymTrackId.toString() else null
        val ytIdStr = if (allowYouTube) entry.ytVideoId?.let { "yt:$it" } else null
        val ymUsable = ymIdStr != null && !isDeadTrackId(ymIdStr)
        val ytUsable = ytIdStr != null && !isDeadTrackId(ytIdStr)
        val primaryId: String
        val backupId: String?
        when {
            preferYandex && ymUsable -> {
                primaryId = ymIdStr!!
                backupId = if (ytUsable) ytIdStr else null
            }
            ytUsable -> {
                primaryId = ytIdStr!!
                backupId = if (ymUsable) ymIdStr else null
            }
            ymUsable -> {
                primaryId = ymIdStr!!
                backupId = null
            }
            else -> return null
        }
        val albums = if (entry.year > 0) {
            listOf(FullAlbumInfo(id = 0L, title = "", year = entry.year))
        } else {
            emptyList()
        }
        return FullTrackInfo(
            id = primaryId,
            realId = backupId,
            title = entry.title,
            artists = listOf(FullArtistInfo(id = entry.ymArtistId, name = entry.artistName)),
            albums = albums,
            coverUri = defaultYouTubeCoverUrl(primaryId),
            durationMs = entry.durationSec * 1_000L,
            available = true,
        )
    }

    companion object {
        private const val HEADER_BYTES = 36
        private const val YT_PACKED_BYTES = 9
        const val VECTOR_DIM: Int = ArtistVectorMap.DIM
        private const val MAX_TRACKS_ALLOWED = 20_000
        private const val MAX_ARTISTS_ALLOWED = 20_000
        private const val MAX_STRINGS_RAW_BYTES = 8 * 1024 * 1024

        const val FLAG_HAS_YM: Int = 1 shl 0
        const val FLAG_HAS_YT: Int = 1 shl 1
        const val FLAG_YM_AVAILABLE: Int = 1 shl 2

        fun parse(bytes: ByteArray): PersonalPack {
            require(bytes.size >= HEADER_BYTES) { "personal_pack.bin too short: ${bytes.size}" }
            require(
                bytes[0] == 'Y'.code.toByte() &&
                    bytes[1] == 'P'.code.toByte() &&
                    bytes[2] == 'P'.code.toByte() &&
                    bytes[3] == 1.toByte(),
            ) { "Invalid personal_pack.bin magic" }

            var off = 4
            fun readI32(): Int {
                val v = (bytes[off].toInt() and 0xFF) or
                    ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[off + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[off + 3].toInt() and 0xFF) shl 24)
                off += 4
                return v
            }
            fun readU16(): Short {
                val lo = bytes[off].toInt() and 0xFF
                val hi = bytes[off + 1].toInt() and 0xFF
                off += 2
                return ((hi shl 8) or lo).toShort()
            }

            val version = readI32()
            val basisEpoch = readI32()
            val trackCount = readI32()
            val artistCount = readI32()
            val flags = readI32()
            val stringsRawLen = readI32()
            val stringsDeflatedLen = readI32()
            val reserved = readI32()

            require(version > 0 && basisEpoch > 0) { "Invalid version/epoch: $version/$basisEpoch" }
            require(trackCount in 0..MAX_TRACKS_ALLOWED) { "Invalid trackCount: $trackCount" }
            require(artistCount in 0..MAX_ARTISTS_ALLOWED) { "Invalid artistCount: $artistCount" }
            require(flags == 0 && reserved == 0) { "Unsupported PersonalPack header flags" }
            require(stringsRawLen in 0..MAX_STRINGS_RAW_BYTES) { "Invalid stringsRawLen: $stringsRawLen" }
            require(stringsDeflatedLen >= 0) { "Negative stringsDeflatedLen: $stringsDeflatedLen" }

            val expectedSize = HEADER_BYTES.toLong() +
                artistCount.toLong() * 6L +
                trackCount.toLong() * (2L + 4L + YT_PACKED_BYTES.toLong() + 2L + 1L + 1L + VECTOR_DIM.toLong()) +
                stringsDeflatedLen.toLong()
            require(bytes.size.toLong() == expectedSize) {
                "personal_pack.bin size mismatch: actual=${bytes.size}, expected=$expectedSize"
            }

            val artistYmIds = IntArray(artistCount) { readI32() }
            val artistMeta2B = bytes.copyOfRange(off, off + artistCount * 2)
            off += artistCount * 2

            val trkArtistIdx = ShortArray(trackCount) {
                val idx = readU16()
                require((idx.toInt() and 0xFFFF) < artistCount) { "Track artist index out of bounds" }
                idx
            }
            val trkYmIds = IntArray(trackCount) { readI32() }
            val ytLen = trackCount * YT_PACKED_BYTES
            val trkYtPacked9B = bytes.copyOfRange(off, off + ytLen)
            off += ytLen
            val trkDurSec = ShortArray(trackCount) { readU16() }
            val trkYearCodes = bytes.copyOfRange(off, off + trackCount)
            off += trackCount
            val trkFlags = bytes.copyOfRange(off, off + trackCount)
            off += trackCount
            val vecLen = trackCount * VECTOR_DIM
            val trkVecsInt8 = bytes.copyOfRange(off, off + vecLen)
            off += vecLen
            val stringsDeflated = bytes.copyOfRange(off, off + stringsDeflatedLen)

            val pack = PersonalPack(
                version = version,
                basisEpoch = basisEpoch,
                trackCount = trackCount,
                artistCount = artistCount,
                artistYmIds = artistYmIds,
                artistMeta2B = artistMeta2B,
                trkArtistIdx = trkArtistIdx,
                trkYmIds = trkYmIds,
                trkYtPacked9B = trkYtPacked9B,
                trkDurSec = trkDurSec,
                trkYearCodes = trkYearCodes,
                trkFlags = trkFlags,
                trkVecsInt8 = trkVecsInt8,
                stringsRawLen = stringsRawLen,
                stringsDeflated = stringsDeflated,
            )
            pack.validateStrings()
            return pack
        }
    }
}

internal class PersonalPackStore(
    private val getMusicStoragePath: () -> String,
    private val readBytes: (String) -> ByteArray? = ::readBinaryFile,
    private val writeBytes: (String, ByteArray) -> Boolean = ::writeBinaryFileAtomic,
) {
    suspend fun load(): PersonalPack? = withContext(DispatcherIO) {
        val basePath = getMusicStoragePath().trim()
        if (basePath.isBlank()) return@withContext null
        val bytes = readBytes(filePath(basePath)) ?: return@withContext null
        try {
            PersonalPack.parse(bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "Персональный кэш повреждён и будет пропущен: ${e.message}")
            null
        }
    }

    suspend fun save(bytes: ByteArray): Result<PersonalPack> = withContext(DispatcherIO) {
        try {
            val basePath = getMusicStoragePath().trim()
            require(basePath.isNotBlank()) { "Music storage path is blank" }
            val parsed = PersonalPack.parse(bytes)
            require(writeBytes(filePath(basePath), bytes)) { "Atomic write failed for personal_pack.bin" }
            Result.success(parsed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    companion object {
        private const val TAG = "PersonalPackStore"

        internal fun filePath(musicStoragePath: String): String =
            "${MicroAiAssetLoader.otaDir(musicStoragePath)}/personal_pack.bin"
    }
}
