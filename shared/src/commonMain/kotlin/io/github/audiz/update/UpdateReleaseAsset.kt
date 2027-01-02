package io.github.audiz.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

enum class DesktopOs {
    WINDOWS,
    MACOS,
    LINUX,
}

enum class DesktopArch {
    X64,
    ARM64,
}

data class UpdateAssetInfo(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256Hex: String?,
)

data class UpdateReleaseDetails(
    val version: String,
    val releasePageUrl: String,
    val assets: List<UpdateAssetInfo>,
)

internal const val ALLOWED_DOWNLOAD_URL_PREFIX =
    "https://github.com/yamsync/YamSync/releases/download/"
internal const val MAX_APK_SIZE_BYTES = 250_000_000L
internal const val MAX_DESKTOP_PACKAGE_SIZE_BYTES = 500_000_000L

// x86_64 must precede x86 so the longer ABI token matches first.
private val KNOWN_ANDROID_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
private val ARM64_TOKENS = listOf("aarch64", "arm64")
private val X64_TOKENS = listOf("x86_64", "amd64", "x64")
private val OTHER_ARCH_TOKENS = listOf("i386", "i686", "x86", "armv7", "armhf", "ppc64", "riscv64", "s390x")

fun parseGitHubReleaseDetails(rawJson: String): UpdateReleaseDetails? {
    val root = runCatching { Json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
        ?: return null
    val tag = (root["tag_name"] as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: return null
    val releasePageUrl = (root["html_url"] as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: UpdateManager.RELEASES_PAGE
    val assets = (root["assets"] as? JsonArray)?.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        val downloadUrl = (obj["browser_download_url"] as? JsonPrimitive)?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        val sizeBytes = (obj["size"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
        val digest = (obj["digest"] as? JsonPrimitive)?.contentOrNull
        UpdateAssetInfo(
            name = name,
            downloadUrl = downloadUrl,
            sizeBytes = sizeBytes,
            sha256Hex = extractSha256Hex(digest),
        )
    }.orEmpty()

    return UpdateReleaseDetails(
        version = tag.removePrefix("v").removePrefix("V"),
        releasePageUrl = releasePageUrl,
        assets = assets,
    )
}

fun selectAndroidApkAsset(
    assets: List<UpdateAssetInfo>,
    supportedAbis: List<String> = emptyList(),
): UpdateAssetInfo? {
    val validApks = assets.filter(::isValidAndroidApkAsset)
    if (validApks.isEmpty()) return null

    val byAbi = validApks.groupBy { detectApkAbi(it.name) }
    val normalizedAbis = supportedAbis.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    for (abi in normalizedAbis) {
        val matched = byAbi[abi]?.firstOrNull()
        if (matched != null) return matched
    }

    val universalCandidates = byAbi[null].orEmpty()
    if (universalCandidates.isEmpty()) return null

    return universalCandidates.firstOrNull { it.name.lowercase().contains("universal") }
        ?: universalCandidates.firstOrNull { it.name.lowercase().startsWith("yamsync") }
        ?: universalCandidates.first()
}

fun selectDesktopPackageAsset(
    assets: List<UpdateAssetInfo>,
    os: DesktopOs,
    arch: DesktopArch,
): UpdateAssetInfo? = when (os) {
    DesktopOs.WINDOWS -> selectWindowsAsset(assets, arch)
    DesktopOs.MACOS -> selectMacOsAsset(assets, arch)
    DesktopOs.LINUX -> selectLinuxDebAsset(assets, arch)
}

fun parseDesktopOs(osName: String): DesktopOs? {
    val lower = osName.trim().lowercase()
    return when {
        "win" in lower -> DesktopOs.WINDOWS
        "mac" in lower || "darwin" in lower -> DesktopOs.MACOS
        "linux" in lower -> DesktopOs.LINUX
        else -> null
    }
}

fun parseDesktopArch(osArch: String): DesktopArch? {
    val lower = osArch.trim().lowercase()
    return when (lower) {
        "amd64", "x86_64", "x64" -> DesktopArch.X64
        "aarch64", "arm64" -> DesktopArch.ARM64
        else -> null
    }
}

internal fun extractSha256Hex(digest: String?): String? {
    val trimmed = digest?.trim() ?: return null
    if (!trimmed.startsWith("sha256:", ignoreCase = true)) return null
    val hex = trimmed.substring(7).trim().lowercase()
    return hex.takeIf(::isValidSha256Hex)
}

internal fun isValidSha256Hex(value: String): Boolean {
    if (value.length != 64) return false
    return value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }
}

internal fun detectApkAbi(fileName: String): String? {
    val stem = fileName.lowercase().removeSuffix(".apk")
    return KNOWN_ANDROID_ABIS.firstOrNull { abi -> containsToken(stem, abi) }
}

internal fun detectDesktopArch(fileName: String): DesktopArch? {
    val stem = fileName.lowercase().substringBeforeLast('.')
    if (ARM64_TOKENS.any { containsToken(stem, it) }) return DesktopArch.ARM64
    if (X64_TOKENS.any { containsToken(stem, it) }) return DesktopArch.X64
    return null
}

internal fun extractVersionFromPackageName(fileName: String): String? {
    val match = Regex("""(?:^|[^0-9])(\d+\.\d+(?:\.\d+)?)(?:[^0-9]|$)""").find(fileName)
    return match?.groupValues?.getOrNull(1)
}

private fun selectWindowsAsset(assets: List<UpdateAssetInfo>, arch: DesktopArch): UpdateAssetInfo? {
    val candidates = assets.filter { asset ->
        val lower = asset.name.lowercase()
        (lower.endsWith(".msi") || lower.endsWith(".exe")) &&
            !isDebugPackageName(lower) &&
            !hasUnsupportedDesktopArch(lower) &&
            isTrustedDesktopAsset(asset)
    }
    if (candidates.isEmpty()) return null

    val exactArch = candidates.filter { detectDesktopArch(it.name) == arch }
    val neutral = candidates.filter { detectDesktopArch(it.name) == null }
    val pool = exactArch.ifEmpty { neutral }
    if (pool.isEmpty()) return null

    // MSI uses Windows Installer directly without requiring UAC elevation in CreateProcess.
    return pool.sortedWith(
        compareBy<UpdateAssetInfo>(
            { if (it.name.lowercase().endsWith(".msi")) 0 else 1 },
            { if (it.name.lowercase().startsWith("yamsync")) 0 else 1 },
            { it.name.lowercase() },
        )
    ).firstOrNull()
}

private fun selectMacOsAsset(assets: List<UpdateAssetInfo>, arch: DesktopArch): UpdateAssetInfo? {
    val candidates = assets.filter { asset ->
        val lower = asset.name.lowercase()
        lower.endsWith(".zip") &&
            !isDebugPackageName(lower) &&
            !hasNonMacOsToken(lower) &&
            !hasUnsupportedDesktopArch(lower) &&
            isTrustedDesktopAsset(asset)
    }
    if (candidates.isEmpty()) return null

    val exactArch = candidates.filter { detectDesktopArch(it.name) == arch }
    val universal = candidates.filter {
        detectDesktopArch(it.name) == null && containsToken(it.name.lowercase().removeSuffix(".zip"), "universal")
    }
    val pool = exactArch.ifEmpty { universal }
    if (pool.isEmpty()) return null

    return pool.sortedWith(
        compareBy<UpdateAssetInfo>(
            { if (containsToken(it.name.lowercase().removeSuffix(".zip"), "mac") || containsToken(it.name.lowercase().removeSuffix(".zip"), "macos")) 0 else 1 },
            { if (it.name.lowercase().startsWith("yamsync")) 0 else 1 },
            { it.name.lowercase() },
        )
    ).firstOrNull()
}

private fun selectLinuxDebAsset(assets: List<UpdateAssetInfo>, arch: DesktopArch): UpdateAssetInfo? {
    val candidates = assets.filter { asset ->
        val lower = asset.name.lowercase()
        lower.endsWith(".deb") &&
            !isDebugPackageName(lower) &&
            !hasUnsupportedDesktopArch(lower) &&
            isTrustedDesktopAsset(asset)
    }
    if (candidates.isEmpty()) return null

    val exactArch = candidates.filter { detectDesktopArch(it.name) == arch }
    val archAll = candidates.filter {
        detectDesktopArch(it.name) == null && containsToken(it.name.lowercase().removeSuffix(".deb"), "all")
    }
    val pool = exactArch.ifEmpty { archAll }
    if (pool.isEmpty()) return null

    return pool.sortedWith(
        compareBy<UpdateAssetInfo>(
            { if (it.name.lowercase().startsWith("yamsync")) 0 else 1 },
            { it.name.lowercase() },
        )
    ).firstOrNull()
}

private fun isValidAndroidApkAsset(asset: UpdateAssetInfo): Boolean {
    val lowerName = asset.name.lowercase()
    if (!lowerName.endsWith(".apk")) return false
    if (isDebugPackageName(lowerName)) return false
    return isTrustedAsset(asset, MAX_APK_SIZE_BYTES)
}

private fun isTrustedDesktopAsset(asset: UpdateAssetInfo): Boolean =
    isTrustedAsset(asset, MAX_DESKTOP_PACKAGE_SIZE_BYTES)

private fun isTrustedAsset(asset: UpdateAssetInfo, maxSizeBytes: Long): Boolean {
    if (!isTrustedDownloadUrl(asset.downloadUrl)) return false
    if (asset.sizeBytes !in 1L..maxSizeBytes) return false
    val normalizedHash = asset.sha256Hex?.trim()?.lowercase() ?: return false
    return isValidSha256Hex(normalizedHash)
}

private fun isTrustedDownloadUrl(url: String): Boolean {
    if (!url.startsWith(ALLOWED_DOWNLOAD_URL_PREFIX)) return false
    val tail = url.removePrefix(ALLOWED_DOWNLOAD_URL_PREFIX)
    if (tail.isBlank()) return false
    if (tail.any { it.isWhitespace() || it.code < 0x20 }) return false
    if (".." in tail || "\\" in tail) return false
    return true
}

private fun isDebugPackageName(lowerName: String): Boolean {
    val stem = lowerName.substringBeforeLast('.')
    return containsToken(stem, "debug")
}

private fun hasUnsupportedDesktopArch(lowerName: String): Boolean {
    val stem = lowerName.substringBeforeLast('.')
    if (detectDesktopArch(lowerName) != null) return false
    return OTHER_ARCH_TOKENS.any { containsToken(stem, it) }
}

private fun hasNonMacOsToken(lowerName: String): Boolean {
    val stem = lowerName.substringBeforeLast('.')
    return listOf("windows", "win", "win64", "win32", "linux", "android", "ios").any { containsToken(stem, it) }
}

private fun containsToken(text: String, token: String): Boolean {
    var start = 0
    while (start <= text.length - token.length) {
        val idx = text.indexOf(token, startIndex = start)
        if (idx < 0) return false
        val beforeOk = idx == 0 || !text[idx - 1].isLetterOrDigit()
        val afterIdx = idx + token.length
        val afterOk = afterIdx == text.length || !text[afterIdx].isLetterOrDigit()
        if (beforeOk && afterOk) return true
        start = idx + 1
    }
    return false
}
