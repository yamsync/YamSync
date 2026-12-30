package io.github.audiz.update

import io.github.audiz.ui.formatMegabytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UpdateReleaseAssetTest {

    private val validSha = "a".repeat(64)
    private val otherSha = "0123456789abcdef".repeat(4)

    private fun trustedUrl(name: String) =
        "${ALLOWED_DOWNLOAD_URL_PREFIX}v1.2.10/$name"

    @Test
    fun selectsUniversalApkAndIgnoresOtherPlatformAssets() {
        val assets = listOf(
            UpdateAssetInfo("yamsync-1.2.10.exe", trustedUrl("yamsync-1.2.10.exe"), 45_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10.deb", trustedUrl("yamsync-1.2.10.deb"), 40_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10.ipa", trustedUrl("yamsync-1.2.10.ipa"), 20_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10.zip", trustedUrl("yamsync-1.2.10.zip"), 30_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10-debug.apk", trustedUrl("yamsync-1.2.10-debug.apk"), 15_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10.apk", trustedUrl("yamsync-1.2.10.apk"), 13_400_000L, validSha),
        )

        val selected = selectAndroidApkAsset(assets, supportedAbis = listOf("arm64-v8a", "armeabi-v7a"))
        assertEquals("yamsync-1.2.10.apk", selected?.name)
    }

    @Test
    fun rejectsUntrustedDownloadUrls() {
        val assets = listOf(
            UpdateAssetInfo("yamsync-1.2.10.apk", "https://evil.example/yamsync-1.2.10.apk", 13_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10.apk", "http://github.com/yamsync/YamSync/releases/download/v1.2.10/yamsync-1.2.10.apk", 13_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10.apk", "https://github.com/other/YamSync/releases/download/v1.2.10/yamsync-1.2.10.apk", 13_000_000L, validSha),
            UpdateAssetInfo("yamsync-1.2.10.apk", "${ALLOWED_DOWNLOAD_URL_PREFIX}../evil/yamsync-1.2.10.apk", 13_000_000L, validSha),
        )

        assertNull(selectAndroidApkAsset(assets, supportedAbis = listOf("arm64-v8a")))
    }

    @Test
    fun rejectsMissingOrInvalidDigestAndInvalidSize() {
        val assets = listOf(
            UpdateAssetInfo("yamsync-no-hash.apk", trustedUrl("yamsync-no-hash.apk"), 13_000_000L, null),
            UpdateAssetInfo("yamsync-short-hash.apk", trustedUrl("yamsync-short-hash.apk"), 13_000_000L, "deadbeef"),
            UpdateAssetInfo("yamsync-bad-hex.apk", trustedUrl("yamsync-bad-hex.apk"), 13_000_000L, "z".repeat(64)),
            UpdateAssetInfo("yamsync-zero.apk", trustedUrl("yamsync-zero.apk"), 0L, validSha),
            UpdateAssetInfo("yamsync-negative.apk", trustedUrl("yamsync-negative.apk"), -5L, validSha),
            UpdateAssetInfo("yamsync-huge.apk", trustedUrl("yamsync-huge.apk"), MAX_APK_SIZE_BYTES + 1L, validSha),
        )

        assertNull(selectAndroidApkAsset(assets, supportedAbis = listOf("arm64-v8a")))
    }

    @Test
    fun selectsBestMatchingAbiAndFallsBackToUniversal() {
        val universal = UpdateAssetInfo("yamsync-1.2.10.apk", trustedUrl("yamsync-1.2.10.apk"), 13_000_000L, validSha)
        val arm64 = UpdateAssetInfo("yamsync-1.2.10-arm64-v8a.apk", trustedUrl("yamsync-1.2.10-arm64-v8a.apk"), 9_000_000L, otherSha)
        val armv7 = UpdateAssetInfo("yamsync-1.2.10-armeabi-v7a.apk", trustedUrl("yamsync-1.2.10-armeabi-v7a.apk"), 8_500_000L, otherSha)
        val x8664 = UpdateAssetInfo("yamsync-1.2.10-x86_64.apk", trustedUrl("yamsync-1.2.10-x86_64.apk"), 9_500_000L, otherSha)

        val all = listOf(universal, armv7, arm64, x8664)
        assertEquals(arm64, selectAndroidApkAsset(all, supportedAbis = listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals(armv7, selectAndroidApkAsset(all, supportedAbis = listOf("armeabi-v7a")))
        assertEquals(x8664, selectAndroidApkAsset(all, supportedAbis = listOf("x86_64", "x86")))
        assertEquals(universal, selectAndroidApkAsset(all, supportedAbis = listOf("x86")))
        assertNull(selectAndroidApkAsset(listOf(x8664), supportedAbis = listOf("arm64-v8a")))
    }

    @Test
    fun parsesGitHubReleaseJsonIncludingNullAndValidDigests() {
        val raw = """
            {
              "tag_name": "v1.2.10",
              "html_url": "https://github.com/yamsync/YamSync/releases/tag/v1.2.10",
              "assets": [
                {
                  "name": "yamsync-1.2.10.exe",
                  "browser_download_url": "${trustedUrl("yamsync-1.2.10.exe")}",
                  "size": 50000000,
                  "digest": null
                },
                {
                  "name": "yamsync-1.2.10.apk",
                  "browser_download_url": "${trustedUrl("yamsync-1.2.10.apk")}",
                  "size": 13526630,
                  "digest": "sha256:$otherSha"
                }
              ]
            }
        """.trimIndent()

        val details = parseGitHubReleaseDetails(raw)
        assertEquals("1.2.10", details?.version)
        assertEquals("https://github.com/yamsync/YamSync/releases/tag/v1.2.10", details?.releasePageUrl)
        assertEquals(2, details?.assets?.size)
        assertNull(details?.assets?.get(0)?.sha256Hex)
        assertEquals(otherSha, details?.assets?.get(1)?.sha256Hex)

        val selected = selectAndroidApkAsset(details!!.assets, supportedAbis = listOf("arm64-v8a"))
        assertEquals("yamsync-1.2.10.apk", selected?.name)
    }

    @Test
    fun formatsMegabytesWithRussianCommaSeparator() {
        assertEquals("0,0", formatMegabytes(0L))
        assertEquals("5,4", formatMegabytes(5_662_310L))
        assertEquals("12,9", formatMegabytes(13_526_630L))
    }
}
