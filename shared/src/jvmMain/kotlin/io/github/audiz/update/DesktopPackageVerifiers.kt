package io.github.audiz.update

import java.io.File
import java.io.FileInputStream

internal object DesktopPackageVerifiers {
    const val EXPECTED_LINUX_PACKAGE_NAME = "yamsync"
    const val EXPECTED_MAC_BUNDLE_ID = "io.github.audiz.yamsync"

    private val MSI_OLE2_MAGIC = byteArrayOf(
        0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(),
        0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte(),
    )
    private val EXE_MZ_MAGIC = byteArrayOf(0x4D, 0x5A)
    private val ZIP_LOCAL_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
    private val ZIP_EMPTY_MAGIC = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
    private val DEB_AR_MAGIC = "!<arch>\n".encodeToByteArray()

    fun verifyWindowsPackage(file: File, fileName: String): Result<Unit> {
        if (!file.isFile || file.length() <= 0L) {
            return Result.failure(InAppUpdateException("Файл установщика недоступен для проверки."))
        }
        val lower = fileName.lowercase()
        val ok = when {
            lower.endsWith(".msi") -> hasPrefixBytes(file, MSI_OLE2_MAGIC)
            lower.endsWith(".exe") -> hasPrefixBytes(file, EXE_MZ_MAGIC)
            else -> false
        }
        if (!ok) {
            return Result.failure(
                InAppUpdateException(
                    message = "Скачанный установщик Windows повреждён или имеет неверный формат.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(Unit)
    }

    fun verifyZipHeader(file: File): Result<Unit> {
        if (!file.isFile || file.length() <= 0L) {
            return Result.failure(InAppUpdateException("Архив обновления недоступен для проверки."))
        }
        if (!hasPrefixBytes(file, ZIP_LOCAL_MAGIC) && !hasPrefixBytes(file, ZIP_EMPTY_MAGIC)) {
            return Result.failure(
                InAppUpdateException(
                    message = "Скачанный ZIP-архив обновления повреждён.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(Unit)
    }

    fun verifyDebHeader(file: File): Result<Unit> {
        if (!file.isFile || file.length() <= 0L) {
            return Result.failure(InAppUpdateException("Файл .deb недоступен для проверки."))
        }
        if (!hasPrefixBytes(file, DEB_AR_MAGIC)) {
            return Result.failure(
                InAppUpdateException(
                    message = "Скачанный пакет .deb повреждён или имеет неверный формат.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(Unit)
    }

    fun parseXmlPlistString(plistXml: String, key: String): String? {
        val pattern = Regex(
            """<key>\s*${Regex.escape(key)}\s*</key>\s*<string>(.*?)</string>""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        val raw = pattern.find(plistXml)?.groupValues?.getOrNull(1)?.trim() ?: return null
        return raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .takeIf { it.isNotEmpty() }
    }

    fun parseDpkgDebFields(output: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (line in output.lineSequence()) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    fun normalizeDebianVersion(rawVersion: String): String =
        rawVersion.trim()
            .substringAfter(':')
            .substringBefore('-')
            .substringBefore('~')
            .removePrefix("v")
            .removePrefix("V")

    fun matchesLinuxArchitecture(debArch: String, hostArch: DesktopArch): Boolean {
        val normalized = debArch.trim().lowercase()
        if (normalized == "all") return true
        return when (hostArch) {
            DesktopArch.X64 -> normalized == "amd64" || normalized == "x86_64"
            DesktopArch.ARM64 -> normalized == "arm64" || normalized == "aarch64"
        }
    }

    private fun hasPrefixBytes(file: File, expected: ByteArray): Boolean {
        val header = ByteArray(expected.size)
        val read = runCatching {
            FileInputStream(file).use { input ->
                var total = 0
                while (total < expected.size) {
                    val count = input.read(header, total, expected.size - total)
                    if (count <= 0) break
                    total += count
                }
                total
            }
        }.getOrDefault(0)
        return read == expected.size && header.contentEquals(expected)
    }
}
