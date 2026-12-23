@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.audiz.wave.microai

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSDataCompressionAlgorithmZlib
import platform.Foundation.NSString
import platform.Foundation.create
import platform.Foundation.decompressedDataUsingAlgorithm
import platform.Foundation.precomposedStringWithCanonicalMapping
import platform.Foundation.precomposedStringWithCompatibilityMapping
import platform.posix.memcpy

internal actual fun normalizeUnicodeNfkc(input: String): String =
    (input as NSString).precomposedStringWithCompatibilityMapping

internal actual fun normalizeUnicodeNfc(input: String): String =
    (input as NSString).precomposedStringWithCanonicalMapping

internal actual fun inflateRawDeflate(compressed: ByteArray, expectedUncompressedSize: Int): ByteArray {
    require(expectedUncompressedSize >= 0) { "Negative uncompressed size: $expectedUncompressedSize" }
    if (expectedUncompressedSize == 0) return ByteArray(0)
    require(compressed.isNotEmpty()) { "Empty raw DEFLATE payload for expected size $expectedUncompressedSize" }
    // NSDataCompressionAlgorithmZlib decodes raw DEFLATE (RFC 1951, wbits=-15) without zlib headers.
    val nsData = compressed.usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = compressed.size.toULong())
    }
    val decompressed = nsData.decompressedDataUsingAlgorithm(NSDataCompressionAlgorithmZlib, error = null)
        ?: error("Failed to inflate raw DEFLATE payload")
    require(decompressed.length == expectedUncompressedSize.toULong()) {
        "Unexpected DEFLATE output length: ${decompressed.length} != $expectedUncompressedSize"
    }
    val outLen = expectedUncompressedSize
    val out = ByteArray(outLen)
    out.usePinned { pinned ->
        memcpy(pinned.addressOf(0), decompressed.bytes, outLen.toULong())
    }
    return out
}
