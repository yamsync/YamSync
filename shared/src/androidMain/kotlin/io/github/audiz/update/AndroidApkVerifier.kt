package io.github.audiz.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.security.MessageDigest

internal class AndroidApkVerifier(
    private val context: Context,
) {
    fun verify(apkFile: File): Result<Unit> {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return Result.failure(
                InAppUpdateException(
                    message = "Файл обновления недоступен для проверки.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )
        }

        val archiveInfo = readArchivePackageInfo(apkFile, includeCertificates = true)
            ?: return Result.failure(
                InAppUpdateException(
                    message = "Скачанный APK повреждён или несовместим с устройством.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )

        if (archiveInfo.packageName != context.packageName) {
            return Result.failure(
                InAppUpdateException(
                    message = "Скачанный APK предназначен для другого приложения.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }

        val installedInfo = readInstalledPackageInfo(includeCertificates = true)
            ?: return Result.failure(
                InAppUpdateException(
                    message = "Не удалось получить сведения об установленном приложении.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )

        val archiveVersionCode = PackageInfoCompat.getLongVersionCode(archiveInfo)
        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
        if (archiveVersionCode <= installedVersionCode) {
            return Result.failure(
                InAppUpdateException(
                    message = "Скачанный APK не новее установленной версии.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }

        if (!certificatesMatch(installedInfo, archiveInfo, apkFile)) {
            return Result.failure(
                InAppUpdateException(
                    message = "Подпись установленной сборки отличается от релиза (например, debug-сборка). Скачайте APK с GitHub вручную.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }

        return Result.success(Unit)
    }

    fun getInstalledVersionCode(): Long? =
        readInstalledPackageInfo(includeCertificates = false)?.let(PackageInfoCompat::getLongVersionCode)

    fun getArchiveVersionCode(apkFile: File): Long? {
        if (!apkFile.isFile) return null
        return readArchivePackageInfo(apkFile, includeCertificates = false)?.let(PackageInfoCompat::getLongVersionCode)
    }

    private fun readInstalledPackageInfo(includeCertificates: Boolean): PackageInfo? {
        val pm = context.packageManager
        return runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    val flags = if (includeCertificates) PackageManager.GET_SIGNING_CERTIFICATES.toLong() else 0L
                    pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(flags))
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                    val flags = if (includeCertificates) PackageManager.GET_SIGNING_CERTIFICATES else 0
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(context.packageName, flags)
                }
                else -> {
                    @Suppress("DEPRECATION")
                    val flags = if (includeCertificates) PackageManager.GET_SIGNATURES else 0
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(context.packageName, flags)
                }
            }
        }.getOrNull()
    }

    private fun readArchivePackageInfo(apkFile: File, includeCertificates: Boolean): PackageInfo? {
        val pm = context.packageManager
        val path = apkFile.absolutePath
        return runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    val flags = if (includeCertificates) PackageManager.GET_SIGNING_CERTIFICATES.toLong() else 0L
                    pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags))
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> {
                    val flags = if (includeCertificates) PackageManager.GET_SIGNING_CERTIFICATES else 0
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(path, flags)
                }
                else -> {
                    @Suppress("DEPRECATION")
                    val flags = if (includeCertificates) PackageManager.GET_SIGNATURES else 0
                    @Suppress("DEPRECATION")
                    pm.getPackageArchiveInfo(path, flags)
                }
            }
        }.getOrNull()
    }

    private fun certificatesMatch(
        installedInfo: PackageInfo,
        archiveInfo: PackageInfo,
        apkFile: File,
    ): Boolean {
        val installedCerts = extractCertificates(installedInfo)
            ?: readLegacyInstalledCertificates()
            ?: return false
        val archiveCerts = extractCertificates(archiveInfo)
            ?: readLegacyArchiveCertificates(apkFile)
            ?: return false

        if (installedCerts.currentDigests.isEmpty() || archiveCerts.currentDigests.isEmpty()) {
            return false
        }
        if (installedCerts.currentDigests == archiveCerts.currentDigests) {
            return true
        }
        // Android APK v3 key rotation: new APK may be signed with a rotated key whose lineage includes the installed cert.
        if (!installedCerts.hasMultiple && !archiveCerts.hasMultiple && installedCerts.currentDigests.size == 1) {
            val installedSingle = installedCerts.currentDigests.single()
            return installedSingle in archiveCerts.historyDigests
        }
        return false
    }

    private data class CertificateSet(
        val currentDigests: Set<String>,
        val historyDigests: Set<String>,
        val hasMultiple: Boolean,
    )

    private fun extractCertificates(info: PackageInfo): CertificateSet? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return null
            val history = signingInfo.signingCertificateHistory?.toDigestSet().orEmpty()
            val current = signingInfo.apkContentsSigners?.toDigestSet().orEmpty().ifEmpty { history }
            if (current.isEmpty()) return null
            return CertificateSet(
                currentDigests = current,
                historyDigests = history.ifEmpty { current },
                hasMultiple = signingInfo.hasMultipleSigners(),
            )
        }
        @Suppress("DEPRECATION")
        val legacy = info.signatures?.toDigestSet().orEmpty()
        if (legacy.isEmpty()) return null
        return CertificateSet(
            currentDigests = legacy,
            historyDigests = legacy,
            hasMultiple = legacy.size > 1,
        )
    }

    // Some Android 9/10 vendor ROMs return null signingInfo for archive packages unless GET_SIGNATURES is queried.
    private fun readLegacyInstalledCertificates(): CertificateSet? {
        @Suppress("DEPRECATION")
        val info = runCatching {
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }.getOrNull() ?: return null
        @Suppress("DEPRECATION")
        val digests = info.signatures?.toDigestSet().orEmpty()
        if (digests.isEmpty()) return null
        return CertificateSet(digests, digests, hasMultiple = digests.size > 1)
    }

    private fun readLegacyArchiveCertificates(apkFile: File): CertificateSet? {
        @Suppress("DEPRECATION")
        val info = runCatching {
            context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
        }.getOrNull() ?: return null
        @Suppress("DEPRECATION")
        val digests = info.signatures?.toDigestSet().orEmpty()
        if (digests.isEmpty()) return null
        return CertificateSet(digests, digests, hasMultiple = digests.size > 1)
    }

    private fun Array<Signature>.toDigestSet(): Set<String> =
        mapTo(LinkedHashSet(size)) { signature ->
            sha256Hex(signature.toByteArray())
        }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX_CHARS[v ushr 4])
                append(HEX_CHARS[v and 0x0F])
            }
        }
    }

    private companion object {
        const val HEX_CHARS = "0123456789abcdef"
    }
}
