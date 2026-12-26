package io.github.audiz.wave.microai

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.text.Normalizer
import java.util.zip.Deflater
import java.util.zip.Inflater

private val secureRandom = SecureRandom()
private const val HEX_DIGITS = "0123456789abcdef"

internal actual fun normalizeUnicodeNfkc(input: String): String =
    Normalizer.normalize(input, Normalizer.Form.NFKC)

internal actual fun normalizeUnicodeNfc(input: String): String =
    Normalizer.normalize(input, Normalizer.Form.NFC)

internal actual fun inflateRawDeflate(compressed: ByteArray, expectedUncompressedSize: Int): ByteArray {
    require(expectedUncompressedSize >= 0) { "Negative uncompressed size: $expectedUncompressedSize" }
    if (expectedUncompressedSize == 0) return ByteArray(0)
    val inflater = Inflater(/* nowrap = */ true)
    try {
        inflater.setInput(compressed)
        val out = ByteArray(expectedUncompressedSize)
        var offset = 0
        while (offset < expectedUncompressedSize && !inflater.finished()) {
            val n = inflater.inflate(out, offset, expectedUncompressedSize - offset)
            if (n == 0) {
                require(!inflater.needsInput() && !inflater.needsDictionary()) {
                    "Truncated raw DEFLATE stream at $offset/$expectedUncompressedSize bytes"
                }
                break
            }
            offset += n
        }
        require(offset == expectedUncompressedSize) {
            "Unexpected DEFLATE output length: $offset != $expectedUncompressedSize"
        }
        return out
    } finally {
        inflater.end()
    }
}

internal actual fun deflateRaw(input: ByteArray): ByteArray {
    if (input.isEmpty()) return byteArrayOf(0x03, 0x00)
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap = */ true)
    try {
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream(minOf(input.size, 4096).coerceAtLeast(64))
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) {
                out.write(buf, 0, n)
            } else if (deflater.needsInput()) {
                break
            }
        }
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

internal actual fun generateRandomHex128(): String {
    val bytes = ByteArray(16)
    secureRandom.nextBytes(bytes)
    val chars = CharArray(32)
    for (i in bytes.indices) {
        val v = bytes[i].toInt() and 0xFF
        chars[i * 2] = HEX_DIGITS[v ushr 4]
        chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
    }
    return chars.concatToString()
}
