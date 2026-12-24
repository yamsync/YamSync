package io.github.audiz.wave.microai

import io.github.audiz.DispatcherIO
import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import kotlinx.coroutines.withContext
import yandexmusicdownloader.shared.generated.resources.Res

internal data class SeedCatalogEntry(
    val artistSlot: Int,
    val ymTrackId: Long,
    val ytVideoId: String?,
    val durationSec: Int,
    val year: Int,
    val artistRank: Int,
    val flags: Int,
    val title: String,
) {
    val hasYm: Boolean get() = ymTrackId > 0L && (flags and SeedCatalog.FLAG_HAS_YM) != 0
    val ymAvailable: Boolean get() = hasYm && (flags and SeedCatalog.FLAG_YM_AVAILABLE) != 0
    val hasYt: Boolean get() = !ytVideoId.isNullOrEmpty() && (flags and SeedCatalog.FLAG_HAS_YT) != 0
}

// Compact CSR binary reader for `seed_catalog.bin` ("YSC\x01"), aligned 1:1 with `ArtistVectorMap` slots.
internal class SeedCatalog private constructor(
    val version: Int,
    val basisEpoch: Int,
    val artistCount: Int,
    val trackCount: Int,
    private val artistOffsets: IntArray,
    private val ymTrackIds: IntArray,
    private val ytPacked9B: ByteArray,
    private val durationSec: ShortArray,
    private val yearCodes: ByteArray,
    private val artistRanks: ByteArray,
    private val trackFlags: ByteArray,
    private val titlesRawLen: Int,
    private val titlesDeflated: ByteArray,
) {
    private val decodedTitles: List<String> by lazy {
        if (trackCount == 0) return@lazy emptyList()
        val raw = inflateRawDeflate(titlesDeflated, titlesRawLen)
        val lines = raw.decodeToString().split('\n')
        require(lines.size == trackCount) {
            "SeedCatalog title count mismatch: ${lines.size} != $trackCount"
        }
        lines
    }

    fun validateTitles() {
        decodedTitles
    }

    fun trackCountForSlot(artistSlot: Int): Int {
        if (artistSlot < 0 || artistSlot >= artistCount) return 0
        return artistOffsets[artistSlot + 1] - artistOffsets[artistSlot]
    }

    fun entriesForSlot(artistSlot: Int): List<SeedCatalogEntry> {
        if (artistSlot < 0 || artistSlot >= artistCount) return emptyList()
        val lo = artistOffsets[artistSlot]
        val hi = artistOffsets[artistSlot + 1]
        if (hi <= lo) return emptyList()
        val titles = decodedTitles
        val out = ArrayList<SeedCatalogEntry>(hi - lo)
        for (idx in lo until hi) {
            val ym = ymTrackIds[idx].toLong() and 0xFFFFFFFFL
            val yt = unpackYtVideoId9b(ytPacked9B, idx * YT_PACKED_BYTES)
            val dur = durationSec[idx].toInt() and 0xFFFF
            val yc = yearCodes[idx].toInt() and 0xFF
            val yr = if (yc == 0) 0 else 1900 + yc
            val rank = artistRanks[idx].toInt() and 0xFF
            val fl = trackFlags[idx].toInt() and 0xFF
            out.add(
                SeedCatalogEntry(
                    artistSlot = artistSlot,
                    ymTrackId = ym,
                    ytVideoId = yt,
                    durationSec = dur,
                    year = yr,
                    artistRank = rank,
                    flags = fl,
                    title = titles[idx],
                )
            )
        }
        return out
    }

    /**
     * Builds playable [FullTrackInfo] tracks for [artistSlot] with dual-ID failover:
     * prefers Yandex ID when [preferYandex] && ymAvailable && not dead; falls back to YouTube ID when dead/unavailable.
     */
    fun playableTracksForSlot(
        artistSlot: Int,
        map: ArtistVectorMap,
        preferYandex: Boolean,
        allowYandex: Boolean = true,
        allowYouTube: Boolean = true,
        isDeadTrackId: (String) -> Boolean = { false },
    ): List<FullTrackInfo> {
        if (!allowYandex && !allowYouTube) return emptyList()
        val entries = entriesForSlot(artistSlot)
        if (entries.isEmpty()) return emptyList()
        val artistName = map.displayName(artistSlot)
        val ymArtistId = map.ymArtistId(artistSlot)
        val artistInfo = listOf(FullArtistInfo(id = ymArtistId, name = artistName))
        val out = ArrayList<FullTrackInfo>(entries.size)
        for (entry in entries) {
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
                else -> continue
            }
            val albums = if (entry.year > 0) {
                listOf(FullAlbumInfo(id = 0L, title = "", year = entry.year))
            } else {
                emptyList()
            }
            out.add(
                FullTrackInfo(
                    id = primaryId,
                    realId = backupId,
                    title = entry.title,
                    artists = artistInfo,
                    albums = albums,
                    durationMs = entry.durationSec * 1_000L,
                    available = true,
                )
            )
        }
        return out
    }

    companion object {
        private const val HEADER_BYTES = 32
        private const val YT_PACKED_BYTES = 9
        private const val MAX_TRACKS_ALLOWED = 500_000
        private const val MAX_ARTISTS_ALLOWED = 500_000
        private const val MAX_TITLES_RAW_BYTES = 32 * 1024 * 1024

        const val FLAG_HAS_YM: Int = 1 shl 0
        const val FLAG_HAS_YT: Int = 1 shl 1
        const val FLAG_YM_AVAILABLE: Int = 1 shl 2

        private const val B64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

        internal fun packYtVideoId9b(vid: String?): ByteArray {
            val out = ByteArray(YT_PACKED_BYTES)
            if (vid == null || vid.length != 11) return out
            var low64 = 0L
            var high8 = 0
            var bitPos = 60
            // Big-endian 6-bit symbols packed into 66 bits, bit 71 = present flag.
            for (i in 0 until 11) {
                val idx = B64URL.indexOf(vid[i])
                if (idx < 0) return ByteArray(YT_PACKED_BYTES)
                val shift = (10 - i) * 6
                if (shift < 64) {
                    low64 = low64 or (idx.toLong() shl shift)
                }
                if (shift + 6 > 64) {
                    val spillShift = 64 - shift
                    high8 = high8 or (idx ushr spillShift)
                }
                bitPos -= 6
            }
            high8 = high8 or 0x80
            for (b in 0 until 8) {
                out[b] = ((low64 ushr (b * 8)) and 0xFFL).toByte()
            }
            out[8] = (high8 and 0xFF).toByte()
            return out
        }

        internal fun unpackYtVideoId9b(bytes: ByteArray, offset: Int): String? {
            if (offset < 0 || offset + YT_PACKED_BYTES > bytes.size) return null
            val b8 = bytes[offset + 8].toInt() and 0xFF
            if ((b8 and 0x80) == 0) return null
            var low64 = 0L
            for (b in 0 until 8) {
                low64 = low64 or ((bytes[offset + b].toLong() and 0xFFL) shl (b * 8))
            }
            val high2 = (b8 and 0x03).toLong()
            val chars = CharArray(11)
            for (i in 0 until 11) {
                val shift = (10 - i) * 6
                val sym = when {
                    shift >= 64 -> (high2 ushr (shift - 64)).toInt() and 0x3F
                    shift + 6 > 64 -> {
                        val lowPart = (low64 ushr shift)
                        val highPart = high2 shl (64 - shift)
                        (lowPart or highPart).toInt() and 0x3F
                    }
                    else -> (low64 ushr shift).toInt() and 0x3F
                }
                chars[i] = B64URL[sym]
            }
            return chars.concatToString()
        }

        fun parse(bytes: ByteArray): SeedCatalog {
            require(bytes.size >= HEADER_BYTES) { "seed_catalog.bin too short: ${bytes.size}" }
            require(
                bytes[0] == 'Y'.code.toByte() &&
                    bytes[1] == 'S'.code.toByte() &&
                    bytes[2] == 'C'.code.toByte() &&
                    bytes[3] == 1.toByte()
            ) { "Invalid seed_catalog.bin magic" }

            var off = 4
            fun readI32(): Int {
                val v = (bytes[off].toInt() and 0xFF) or
                    ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[off + 2].toInt() and 0xFF) shl 16) or
                    ((bytes[off + 3].toInt() and 0xFF) shl 24)
                off += 4
                return v
            }

            val version = readI32()
            val basisEpoch = readI32()
            val artistCount = readI32()
            val trackCount = readI32()
            val flags = readI32()
            val titlesRawLen = readI32()
            val titlesDeflatedLen = readI32()

            require(version > 0 && basisEpoch > 0) { "Invalid version/epoch: $version/$basisEpoch" }
            require(artistCount in 1..MAX_ARTISTS_ALLOWED) { "Invalid artistCount: $artistCount" }
            require(trackCount in 0..MAX_TRACKS_ALLOWED) { "Invalid trackCount: $trackCount" }
            require(flags == 0) { "Unsupported SeedCatalog flags: $flags" }
            require(titlesRawLen in 0..MAX_TITLES_RAW_BYTES) { "Invalid titlesRawLen: $titlesRawLen" }
            require(titlesDeflatedLen >= 0) { "Negative titlesDeflatedLen: $titlesDeflatedLen" }

            val expectedSize = HEADER_BYTES.toLong() +
                (artistCount.toLong() + 1L) * 4L +
                trackCount.toLong() * (4L + 9L + 2L + 1L + 1L + 1L) +
                titlesDeflatedLen.toLong()
            require(bytes.size.toLong() == expectedSize) {
                "seed_catalog.bin size mismatch: actual=${bytes.size}, expected=$expectedSize"
            }

            val offsets = IntArray(artistCount + 1)
            for (i in 0..artistCount) {
                val v = readI32()
                require(v in 0..trackCount) { "CSR offset out of range at $i: $v" }
                if (i > 0) require(v >= offsets[i - 1]) { "CSR offsets not non-decreasing at $i" }
                offsets[i] = v
            }
            require(offsets[0] == 0 && offsets[artistCount] == trackCount) {
                "Invalid CSR boundary offsets: [0]=${offsets[0]}, [$artistCount]=${offsets[artistCount]} != $trackCount"
            }

            val ymIds = IntArray(trackCount) { readI32() }
            val ytLen = trackCount * YT_PACKED_BYTES
            val ytPacked = bytes.copyOfRange(off, off + ytLen)
            off += ytLen

            val durSec = ShortArray(trackCount) {
                val lo = bytes[off].toInt() and 0xFF
                val hi = bytes[off + 1].toInt() and 0xFF
                off += 2
                ((hi shl 8) or lo).toShort()
            }
            val yearCodes = bytes.copyOfRange(off, off + trackCount)
            off += trackCount
            val artistRanks = bytes.copyOfRange(off, off + trackCount)
            off += trackCount
            val trackFlags = bytes.copyOfRange(off, off + trackCount)
            off += trackCount
            val titlesDeflated = bytes.copyOfRange(off, off + titlesDeflatedLen)

            val catalog = SeedCatalog(
                version = version,
                basisEpoch = basisEpoch,
                artistCount = artistCount,
                trackCount = trackCount,
                artistOffsets = offsets,
                ymTrackIds = ymIds,
                ytPacked9B = ytPacked,
                durationSec = durSec,
                yearCodes = yearCodes,
                artistRanks = artistRanks,
                trackFlags = trackFlags,
                titlesRawLen = titlesRawLen,
                titlesDeflated = titlesDeflated,
            )
            // Validate DEFLATE stream eagerly so corrupted OTA files fail immediately and roll back.
            catalog.validateTitles()
            return catalog
        }
    }
}

internal suspend fun loadBundledSeedCatalog(): SeedCatalog = withContext(DispatcherIO) {
    val bytes = Res.readBytes("files/seed_catalog.bin")
    SeedCatalog.parse(bytes)
}

internal object Sha256 {
    private val K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt(),
    )

    fun hex(data: ByteArray): String {
        val digest = digest(data)
        val hexChars = "0123456789abcdef"
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return out.concatToString()
    }

    fun digest(data: ByteArray): ByteArray {
        var h0 = 0x6a09e667
        var h1 = 0xbb67ae85.toInt()
        var h2 = 0x3c6ef372
        var h3 = 0xa54ff53a.toInt()
        var h4 = 0x510e527f
        var h5 = 0x9b05688c.toInt()
        var h6 = 0x1f83d9ab
        var h7 = 0x5be0cd19

        val bitLen = data.size.toLong() * 8L
        val padZeroLen = (55 - (data.size % 64) + 64) % 64
        val totalLen = data.size + 1 + padZeroLen + 8
        val padded = ByteArray(totalLen)
        data.copyInto(padded)
        padded[data.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[totalLen - 8 + i] = ((bitLen ushr (56 - i * 8)) and 0xFFL).toByte()
        }

        val w = IntArray(64)
        var chunk = 0
        while (chunk < totalLen) {
            for (i in 0 until 16) {
                val base = chunk + i * 4
                w[i] = ((padded[base].toInt() and 0xFF) shl 24) or
                    ((padded[base + 1].toInt() and 0xFF) shl 16) or
                    ((padded[base + 2].toInt() and 0xFF) shl 8) or
                    (padded[base + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = h0; var b = h1; var c = h2; var d = h3
            var e = h4; var f = h5; var g = h6; var h = h7
            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = h + s1 + ch + K[i] + w[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj
                h = g; g = f; f = e; e = d + temp1
                d = c; c = b; b = a; a = temp1 + temp2
            }
            h0 += a; h1 += b; h2 += c; h3 += d
            h4 += e; h5 += f; h6 += g; h7 += h
            chunk += 64
        }

        val out = ByteArray(32)
        val hs = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
        for (i in 0 until 8) {
            val v = hs[i]
            out[i * 4] = ((v ushr 24) and 0xFF).toByte()
            out[i * 4 + 1] = ((v ushr 16) and 0xFF).toByte()
            out[i * 4 + 2] = ((v ushr 8) and 0xFF).toByte()
            out[i * 4 + 3] = (v and 0xFF).toByte()
        }
        return out
    }
}
