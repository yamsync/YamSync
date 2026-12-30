package io.github.audiz.update

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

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

// x86_64 must precede x86 so the longer ABI token matches first.
private val KNOWN_ANDROID_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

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
    return KNOWN_ANDROID_ABIS.firstOrNull { abi ->
        val idx = stem.indexOf(abi)
        if (idx < 0) return@firstOrNull false
        val beforeOk = idx == 0 || !stem[idx - 1].isLetterOrDigit()
        val afterIdx = idx + abi.length
        val afterOk = afterIdx == stem.length || !stem[afterIdx].isLetterOrDigit()
        beforeOk && afterOk
    }
}

private fun isValidAndroidApkAsset(asset: UpdateAssetInfo): Boolean {
    val lowerName = asset.name.lowercase()
    if (!lowerName.endsWith(".apk")) return false
    if (lowerName.endsWith("-debug.apk") || lowerName.contains("-debug-")) return false
    if (!isTrustedDownloadUrl(asset.downloadUrl)) return false
    if (asset.sizeBytes !in 1L..MAX_APK_SIZE_BYTES) return false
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
