package io.github.audiz.wave.telemetry

import io.github.audiz.wave.microai.deflateRaw

internal object WaveTelemetryGzip {
    private val CRC32_TABLE: UIntArray = UIntArray(256) { index ->
        var c = index.toUInt()
        repeat(8) {
            c = if ((c and 1u) != 0u) {
                (c shr 1) xor 0xEDB88320u
            } else {
                c shr 1
            }
        }
        c
    }

    fun compress(input: ByteArray): ByteArray {
        val deflated = deflateRaw(input)
        val crc = crc32(input)
        val isize = input.size.toUInt()
        val out = ByteArray(10 + deflated.size + 8)
        out[0] = 0x1F.toByte()
        out[1] = 0x8B.toByte()
        out[2] = 0x08.toByte()
        out[3] = 0x00.toByte()
        out[4] = 0x00.toByte()
        out[5] = 0x00.toByte()
        out[6] = 0x00.toByte()
        out[7] = 0x00.toByte()
        out[8] = 0x00.toByte()
        out[9] = 0xFF.toByte()
        deflated.copyInto(out, destinationOffset = 10)
        val trailerOffset = 10 + deflated.size
        writeUInt32Le(out, trailerOffset, crc)
        writeUInt32Le(out, trailerOffset + 4, isize)
        return out
    }

    internal fun crc32(input: ByteArray): UInt {
        var crc = 0xFFFFFFFFu
        for (b in input) {
            val idx = ((crc xor (b.toUInt() and 0xFFu)) and 0xFFu).toInt()
            crc = (crc shr 8) xor CRC32_TABLE[idx]
        }
        return crc xor 0xFFFFFFFFu
    }

    private fun writeUInt32Le(dst: ByteArray, offset: Int, value: UInt) {
        dst[offset] = (value and 0xFFu).toByte()
        dst[offset + 1] = ((value shr 8) and 0xFFu).toByte()
        dst[offset + 2] = ((value shr 16) and 0xFFu).toByte()
        dst[offset + 3] = ((value shr 24) and 0xFFu).toByte()
    }
}
