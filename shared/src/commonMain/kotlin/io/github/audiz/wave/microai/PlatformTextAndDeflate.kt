package io.github.audiz.wave.microai

internal expect fun normalizeUnicodeNfkc(input: String): String

internal expect fun normalizeUnicodeNfc(input: String): String

internal expect fun inflateRawDeflate(compressed: ByteArray, expectedUncompressedSize: Int): ByteArray

internal expect fun deflateRaw(input: ByteArray): ByteArray

internal expect fun generateRandomHex128(): String
