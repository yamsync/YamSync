package io.github.audiz.wave.microai

/**
 * Pure KMP Cyan4973 xxHash64 returning signed 64-bit Long for direct LongArray.binarySearch.
 */
internal object XxHash64 {
    private const val P1: Long = -7046029288634856825L // 0x9E3779B185EBCA87
    private const val P2: Long = -4417276706812531889L // 0xC2B2AE3D27D4EB4F
    private const val P3: Long = 1609587929392839161L  // 0x165667B19E3779F9
    private const val P4: Long = -8796714831421723037L // 0x85EBCA77C2B2AE63
    private const val P5: Long = 2870177450012600261L  // 0x27D4EB2F165667C5

    fun hashUtf8(text: String, seed: Long = 0L): Long = hash(text.encodeToByteArray(), seed)

    fun hash(data: ByteArray, seed: Long = 0L): Long {
        val len = data.size
        var p = 0
        var h: Long

        if (len >= 32) {
            var v1 = seed + P1 + P2
            var v2 = seed + P2
            var v3 = seed
            var v4 = seed - P1
            val limit = len - 32
            while (p <= limit) {
                v1 = round(v1, readLongLe(data, p))
                v2 = round(v2, readLongLe(data, p + 8))
                v3 = round(v3, readLongLe(data, p + 16))
                v4 = round(v4, readLongLe(data, p + 24))
                p += 32
            }
            h = v1.rotateLeft(1) + v2.rotateLeft(7) + v3.rotateLeft(12) + v4.rotateLeft(18)
            h = mergeRound(h, v1)
            h = mergeRound(h, v2)
            h = mergeRound(h, v3)
            h = mergeRound(h, v4)
        } else {
            h = seed + P5
        }

        h += len.toLong()

        while (p + 8 <= len) {
            val k1 = round(0L, readLongLe(data, p))
            h = h xor k1
            h = h.rotateLeft(27) * P1 + P4
            p += 8
        }

        if (p + 4 <= len) {
            val k1 = readIntLe(data, p).toLong() and 0xFFFFFFFFL
            h = h xor (k1 * P1)
            h = h.rotateLeft(23) * P2 + P3
            p += 4
        }

        while (p < len) {
            val b = data[p].toLong() and 0xFFL
            h = h xor (b * P5)
            h = h.rotateLeft(11) * P1
            p += 1
        }

        h = h xor (h ushr 33)
        h *= P2
        h = h xor (h ushr 29)
        h *= P3
        h = h xor (h ushr 32)
        return h
    }

    private fun round(acc: Long, lane: Long): Long =
        (acc + lane * P2).rotateLeft(31) * P1

    private fun mergeRound(acc: Long, value: Long): Long {
        val merged = acc xor round(0L, value)
        return merged * P1 + P4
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
