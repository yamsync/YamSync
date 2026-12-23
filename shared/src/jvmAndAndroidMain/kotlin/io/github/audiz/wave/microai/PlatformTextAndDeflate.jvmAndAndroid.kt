package io.github.audiz.wave.microai

import java.text.Normalizer
import java.util.zip.Inflater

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
