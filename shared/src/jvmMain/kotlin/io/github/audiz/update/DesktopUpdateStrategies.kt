package io.github.audiz.update

import io.github.audiz.DesktopAppLifecycle
import io.github.audiz.DispatcherIO
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

internal sealed interface DesktopUpdateStrategy {
    val target: DesktopUpdateTarget
    val installingHint: String?
    val isInstallCancellable: Boolean

    suspend fun preflightCheck(): Result<Unit> = Result.success(Unit)

    suspend fun verifyPackage(
        file: File,
        release: UpdateReleaseDetails,
        asset: UpdateAssetInfo,
        currentVersion: String,
        updatesDir: File,
    ): Result<Unit>

    suspend fun installPackage(
        update: DownloadedUpdate,
        updatesDir: File,
    ): Result<UpdateInstallResult>

    fun restartApplication(): Result<Unit> = Result.failure(
        InAppUpdateException(
            message = "Перезапуск не поддерживается на этой платформе.",
            canRetry = false,
            fallbackToBrowser = false,
        )
    )
}

internal class WindowsUpdateStrategy(
    override val target: DesktopUpdateTarget.Windows,
) : DesktopUpdateStrategy {
    override val installingHint: String = "Запуск установщика Windows…"
    override val isInstallCancellable: Boolean = false

    override suspend fun verifyPackage(
        file: File,
        release: UpdateReleaseDetails,
        asset: UpdateAssetInfo,
        currentVersion: String,
        updatesDir: File,
    ): Result<Unit> = DesktopPackageVerifiers.verifyWindowsPackage(file, asset.name)

    override suspend fun installPackage(
        update: DownloadedUpdate,
        updatesDir: File,
    ): Result<UpdateInstallResult> = withContext(DispatcherIO) {
        val packageFile = File(update.filePath)
        DesktopPackageVerifiers.verifyWindowsPackage(packageFile, packageFile.name).getOrElse { error ->
            return@withContext Result.failure(error)
        }

        val launched = runCatching {
            if (packageFile.name.lowercase().endsWith(".msi")) {
                launchMsi(packageFile)
            } else {
                launchExe(packageFile)
            }
        }
        launched.fold(
            onSuccess = {
                DesktopAppLifecycle.scheduleExit(EXIT_DELAY_MS)
                Result.success(UpdateInstallResult.ExitingForUpdate)
            },
            onFailure = { error ->
                AppLogger.e(TAG, "Не удалось запустить установщик Windows: ${error.message}", error)
                Result.failure(
                    InAppUpdateException(
                        message = "Не удалось запустить установщик Windows: ${error.message ?: "неизвестная ошибка"}",
                        canRetry = true,
                        fallbackToBrowser = true,
                        cause = error,
                    )
                )
            },
        )
    }

    private fun launchMsi(msiFile: File) {
        val systemRoot = System.getenv("SystemRoot")?.takeIf { it.isNotBlank() } ?: "C:\\Windows"
        val msiexec = File(systemRoot, "System32\\msiexec.exe")
        val msiexecCommand = if (msiexec.isFile) msiexec.absolutePath else "msiexec.exe"
        try {
            ProcessBuilder(msiexecCommand, "/i", msiFile.absolutePath)
                .redirectInput(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (e: Exception) {
            if (!openViaDesktopShell(msiFile)) throw e
        }
    }

    private fun launchExe(exeFile: File) {
        // ShellExecute (Desktop.open) handles UAC elevation manifests without hitting CreateProcess error 740.
        if (openViaDesktopShell(exeFile)) return
        ProcessBuilder(exeFile.absolutePath)
            .redirectInput(ProcessBuilder.Redirect.DISCARD)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    }

    private fun openViaDesktopShell(file: File): Boolean = runCatching {
        if (!Desktop.isDesktopSupported()) return false
        val desktop = Desktop.getDesktop()
        if (!desktop.isSupported(Desktop.Action.OPEN)) return false
        desktop.open(file)
        true
    }.getOrDefault(false)

    private companion object {
        const val TAG = "WindowsUpdateStrategy"
        const val EXIT_DELAY_MS = 250L
    }
}

internal class MacOsUpdateStrategy(
    override val target: DesktopUpdateTarget.MacOs,
) : DesktopUpdateStrategy {
    override val installingHint: String = "Применение обновления и перезапуск…"
    override val isInstallCancellable: Boolean = false

    override suspend fun preflightCheck(): Result<Unit> {
        if (DesktopUpdateEnvironment.isMacAppTranslocatedOrReadOnlyVolume(target.appBundlePath)) {
            return Result.failure(
                InAppUpdateException(
                    message = "Переместите YamSync в папку «Программы» (/Applications), чтобы обновляться внутри приложения, или скачайте обновление с GitHub.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        val targetApp = File(target.appBundlePath)
        val parentDir = targetApp.parentFile
        if (!targetApp.isDirectory || parentDir == null || !parentDir.canWrite() || !targetApp.canWrite()) {
            return Result.failure(
                InAppUpdateException(
                    message = "Нет прав на обновление ${targetApp.absolutePath}. Переместите приложение в доступную папку или скачайте обновление с GitHub.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        if (findDitto() == null) {
            return Result.failure(
                InAppUpdateException(
                    message = "Системная утилита ditto недоступна. Скачайте обновление с GitHub вручную.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(Unit)
    }

    override suspend fun verifyPackage(
        file: File,
        release: UpdateReleaseDetails,
        asset: UpdateAssetInfo,
        currentVersion: String,
        updatesDir: File,
    ): Result<Unit> {
        DesktopPackageVerifiers.verifyZipHeader(file).getOrElse { return Result.failure(it) }
        val ditto = findDitto()
            ?: return Result.failure(
                InAppUpdateException(
                    message = "Системная утилита ditto недоступна.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )

        val stagingDir = stagingDirFor(updatesDir, release.version)
        pruneStagingDirs(updatesDir, keepDirName = null)

        return try {
            if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
                return Result.failure(InAppUpdateException("Не удалось создать временную папку для распаковки обновления."))
            }
            val extractOutcome = runProcessCapturingOutput(
                listOf(ditto, "-xk", file.absolutePath, stagingDir.absolutePath)
            )
            if (extractOutcome.exitCode != 0) {
                return Result.failure(
                    InAppUpdateException(
                        message = "Не удалось распаковать архив обновления macOS.",
                        canRetry = true,
                        fallbackToBrowser = true,
                    )
                )
            }

            val stagedApp = findStagedAppBundle(stagingDir)
                ?: return Result.failure(
                    InAppUpdateException(
                        message = "В архиве обновления не найден пакет приложения (.app).",
                        canRetry = false,
                        fallbackToBrowser = true,
                    )
                )
            verifyExtractedAppBundle(stagedApp, currentVersion).getOrElse { error ->
                stagingDir.deleteRecursively()
                return Result.failure(error)
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            runCatching { stagingDir.deleteRecursively() }
            throw e
        } catch (e: Exception) {
            runCatching { stagingDir.deleteRecursively() }
            Result.failure(
                InAppUpdateException(
                    message = "Ошибка проверки архива обновления macOS: ${e.message ?: "неизвестная ошибка"}",
                    canRetry = true,
                    fallbackToBrowser = true,
                    cause = e,
                )
            )
        }
    }

    override suspend fun installPackage(
        update: DownloadedUpdate,
        updatesDir: File,
    ): Result<UpdateInstallResult> = withContext(DispatcherIO) {
        preflightCheck().getOrElse { return@withContext Result.failure(it) }

        val stagingDir = stagingDirFor(updatesDir, update.version)
        var stagedApp = findStagedAppBundle(stagingDir)
        if (stagedApp == null) {
            val zipFile = File(update.filePath)
            if (!zipFile.isFile) {
                return@withContext Result.failure(
                    InAppUpdateException("Архив обновления не найден. Попробуйте скачать ещё раз.")
                )
            }
            val ditto = findDitto()
                ?: return@withContext Result.failure(
                    InAppUpdateException("Системная утилита ditto недоступна.", canRetry = false)
                )
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            val extractOutcome = runProcessCapturingOutput(
                listOf(ditto, "-xk", zipFile.absolutePath, stagingDir.absolutePath)
            )
            if (extractOutcome.exitCode != 0) {
                stagingDir.deleteRecursively()
                return@withContext Result.failure(InAppUpdateException("Не удалось распаковать архив обновления."))
            }
            stagedApp = findStagedAppBundle(stagingDir)
        }

        if (stagedApp == null) {
            stagingDir.deleteRecursively()
            return@withContext Result.failure(
                InAppUpdateException("Не найден распакованный пакет .app. Попробуйте скачать обновление снова.")
            )
        }

        verifyBundleIdentity(stagedApp).getOrElse { error ->
            stagingDir.deleteRecursively()
            return@withContext Result.failure(error)
        }

        return@withContext try {
            val scriptFile = File(updatesDir, APPLY_SCRIPT_NAME)
            scriptFile.writeText(MAC_APPLY_SCRIPT, Charsets.UTF_8)
            scriptFile.setReadable(false, false)
            scriptFile.setWritable(false, false)
            scriptFile.setExecutable(false, false)
            scriptFile.setReadable(true, true)
            scriptFile.setWritable(true, true)
            scriptFile.setExecutable(true, true)

            val currentPid = ProcessHandle.current().pid().toString()
            ProcessBuilder(
                "/bin/sh",
                scriptFile.absolutePath,
                currentPid,
                stagedApp.absolutePath,
                target.appBundlePath,
                stagingDir.absolutePath,
            )
                .redirectInput(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()

            DesktopAppLifecycle.scheduleExit(EXIT_DELAY_MS)
            Result.success(UpdateInstallResult.ExitingForUpdate)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Не удалось запустить обновление macOS: ${e.message}", e)
            Result.failure(
                InAppUpdateException(
                    message = "Не удалось запустить замену приложения: ${e.message ?: "неизвестная ошибка"}",
                    canRetry = true,
                    fallbackToBrowser = true,
                    cause = e,
                )
            )
        }
    }

    private suspend fun verifyBundleIdentity(appDir: File): Result<File> {
        val infoPlist = File(appDir, "Contents/Info.plist")
        val macOsDir = File(appDir, "Contents/MacOS")
        val hasExecutable = macOsDir.isDirectory && macOsDir.listFiles().orEmpty().any { it.isFile && it.canExecute() }
        if (!infoPlist.isFile || !hasExecutable) {
            return Result.failure(
                InAppUpdateException(
                    message = "Распакованное приложение повреждено (отсутствует Info.plist или исполняемый файл).",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )
        }

        val bundleId = readPlistString(infoPlist, "CFBundleIdentifier")
        if (bundleId != DesktopPackageVerifiers.EXPECTED_MAC_BUNDLE_ID) {
            return Result.failure(
                InAppUpdateException(
                    message = "Обновление предназначено для другого приложения ($bundleId).",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(infoPlist)
    }

    private suspend fun verifyExtractedAppBundle(appDir: File, currentVersion: String): Result<Unit> {
        val infoPlist = verifyBundleIdentity(appDir).getOrElse { return Result.failure(it) }

        val archiveVersion = readPlistString(infoPlist, "CFBundleShortVersionString")
            ?: readPlistString(infoPlist, "CFBundleVersion")
            ?: return Result.failure(
                InAppUpdateException(
                    message = "Не удалось прочитать версию из Info.plist обновления.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )

        if (!UpdateManager.isNewer(archiveVersion, currentVersion)) {
            return Result.failure(
                InAppUpdateException(
                    message = "Скачанный пакет macOS (v$archiveVersion) не новее текущей версии.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(Unit)
    }

    private suspend fun readPlistString(plistFile: File, key: String): String? {
        val xml = runCatching { plistFile.readText(Charsets.UTF_8) }.getOrNull()
        if (xml != null && !xml.startsWith("bplist")) {
            val parsed = DesktopPackageVerifiers.parseXmlPlistString(xml, key)
            if (parsed != null) return parsed
        }
        val plistBuddy = File("/usr/libexec/PlistBuddy")
        if (!plistBuddy.isFile || !plistBuddy.canExecute()) return null
        val outcome = runProcessCapturingOutput(
            listOf(plistBuddy.absolutePath, "-c", "Print :$key", plistFile.absolutePath)
        )
        return if (outcome.exitCode == 0) outcome.output.trim().takeIf { it.isNotEmpty() } else null
    }

    private fun findStagedAppBundle(stagingDir: File): File? {
        if (!stagingDir.isDirectory) return null
        val topLevel = stagingDir.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.endsWith(".app", ignoreCase = true) }
        if (topLevel.size == 1) return topLevel.single()
        val nested = stagingDir.listFiles().orEmpty()
            .filter { it.isDirectory && !it.name.equals("__MACOSX", ignoreCase = true) }
            .flatMap { dir ->
                dir.listFiles().orEmpty().filter { it.isDirectory && it.name.endsWith(".app", ignoreCase = true) }
            }
        return nested.singleOrNull()
    }

    private fun stagingDirFor(updatesDir: File, version: String): File {
        val sanitized = version.replace(Regex("[^0-9A-Za-z._-]"), "_")
        return File(updatesDir, "$STAGING_DIR_PREFIX$sanitized")
    }

    private fun pruneStagingDirs(updatesDir: File, keepDirName: String?) {
        updatesDir.listFiles().orEmpty().forEach { entry ->
            if (entry.isDirectory && entry.name.startsWith(STAGING_DIR_PREFIX) && entry.name != keepDirName) {
                runCatching { entry.deleteRecursively() }
            }
        }
    }

    private fun findDitto(): String? =
        DesktopUpdateEnvironment.findExecutable("ditto", listOf("/usr/bin/ditto"))

    internal companion object {
        const val STAGING_DIR_PREFIX = "staging-"
        const val APPLY_SCRIPT_NAME = "apply-update.sh"
        private const val TAG = "MacOsUpdateStrategy"
        private const val EXIT_DELAY_MS = 250L

        private val MAC_APPLY_SCRIPT = """
            #!/bin/sh
            set -eu
            trap '' HUP

            PID="${'$'}1"
            STAGED_APP="${'$'}2"
            TARGET_APP="${'$'}3"
            STAGING_ROOT="${'$'}4"
            BACKUP_APP="${'$'}{TARGET_APP}.backup.${'$'}${'$'}"

            i=0
            while kill -0 "${'$'}PID" 2>/dev/null; do
              i=${'$'}((i + 1))
              if [ "${'$'}i" -ge 150 ]; then
                exit 1
              fi
              sleep 0.2
            done

            xattr -dr com.apple.quarantine "${'$'}STAGED_APP" 2>/dev/null || true
            mv "${'$'}TARGET_APP" "${'$'}BACKUP_APP"
            if ! mv "${'$'}STAGED_APP" "${'$'}TARGET_APP"; then
              mv "${'$'}BACKUP_APP" "${'$'}TARGET_APP" 2>/dev/null || true
              exit 1
            fi
            rm -rf "${'$'}BACKUP_APP" "${'$'}STAGING_ROOT" 2>/dev/null || true
            open -n "${'$'}TARGET_APP" 2>/dev/null || open "${'$'}TARGET_APP" 2>/dev/null || true
            rm -f "${'$'}0" 2>/dev/null || true
        """.trimIndent() + "\n"
    }
}

internal class LinuxDebUpdateStrategy(
    override val target: DesktopUpdateTarget.LinuxDeb,
) : DesktopUpdateStrategy {
    override val installingHint: String = "Подтвердите установку обновления в системном окне…"
    override val isInstallCancellable: Boolean = true

    override suspend fun preflightCheck(): Result<Unit> {
        if (findPkexec() == null) {
            return Result.failure(
                InAppUpdateException(
                    message = "Для установки .deb-пакета требуется утилита pkexec (PolicyKit). Скачайте обновление с GitHub вручную.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        if (findDpkgDeb() == null || (findAptGet() == null && findDpkg() == null)) {
            return Result.failure(
                InAppUpdateException(
                    message = "На системе недоступны утилиты установки пакетов Debian (dpkg/apt). Скачайте обновление с GitHub вручную.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(Unit)
    }

    override suspend fun verifyPackage(
        file: File,
        release: UpdateReleaseDetails,
        asset: UpdateAssetInfo,
        currentVersion: String,
        updatesDir: File,
    ): Result<Unit> {
        DesktopPackageVerifiers.verifyDebHeader(file).getOrElse { return Result.failure(it) }
        val dpkgDeb = findDpkgDeb()
            ?: return Result.failure(
                InAppUpdateException("Утилита dpkg-deb недоступна.", canRetry = false, fallbackToBrowser = true)
            )

        val outcome = runProcessCapturingOutput(
            listOf(dpkgDeb, "-f", file.absolutePath, "Package", "Version", "Architecture")
        )
        if (outcome.exitCode != 0) {
            return Result.failure(
                InAppUpdateException(
                    message = "Не удалось проверить метаданные .deb-пакета.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )
        }

        val fields = DesktopPackageVerifiers.parseDpkgDebFields(outcome.output)
        val pkgName = fields["Package"]
        if (pkgName != DesktopPackageVerifiers.EXPECTED_LINUX_PACKAGE_NAME) {
            return Result.failure(
                InAppUpdateException(
                    message = "Пакет предназначен для другого приложения (${pkgName ?: "неизвестно"}).",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }

        val pkgArch = fields["Architecture"].orEmpty()
        if (!DesktopPackageVerifiers.matchesLinuxArchitecture(pkgArch, target.arch)) {
            return Result.failure(
                InAppUpdateException(
                    message = "Архитектура пакета ($pkgArch) не подходит для этого компьютера.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }

        val rawVersion = fields["Version"]
            ?: return Result.failure(
                InAppUpdateException(
                    message = "В метаданных .deb-пакета отсутствует номер версии.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        val normalizedVersion = DesktopPackageVerifiers.normalizeDebianVersion(rawVersion)
        if (!UpdateManager.isNewer(normalizedVersion, currentVersion)) {
            return Result.failure(
                InAppUpdateException(
                    message = "Скачанный .deb-пакет (v$normalizedVersion) не новее текущей версии.",
                    canRetry = false,
                    fallbackToBrowser = true,
                )
            )
        }
        return Result.success(Unit)
    }

    override suspend fun installPackage(
        update: DownloadedUpdate,
        updatesDir: File,
    ): Result<UpdateInstallResult> = withContext(DispatcherIO) {
        preflightCheck().getOrElse { return@withContext Result.failure(it) }
        val debFile = File(update.filePath)
        if (!debFile.isFile) {
            return@withContext Result.failure(
                InAppUpdateException("Файл .deb не найден. Попробуйте загрузить обновление ещё раз.")
            )
        }

        val pkexec = findPkexec()
            ?: return@withContext Result.failure(
                InAppUpdateException("Утилита pkexec недоступна.", canRetry = false, fallbackToBrowser = true)
            )
        val aptGet = findAptGet()
        val dpkg = findDpkg()
        val command = if (aptGet != null) {
            listOf(
                pkexec,
                aptGet,
                "-o", "Dpkg::Options::=--force-confdef",
                "-o", "Dpkg::Options::=--force-confold",
                "install",
                "-y",
                debFile.absolutePath,
            )
        } else if (dpkg != null) {
            listOf(pkexec, dpkg, "-i", debFile.absolutePath)
        } else {
            return@withContext Result.failure(
                InAppUpdateException("Утилиты apt-get/dpkg недоступны.", canRetry = false, fallbackToBrowser = true)
            )
        }

        val outcome = try {
            runProcessCapturingOutput(command)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Ошибка запуска установки .deb: ${e.message}", e)
            return@withContext Result.failure(
                InAppUpdateException(
                    message = "Не удалось запустить установку пакета: ${e.message ?: "неизвестная ошибка"}",
                    canRetry = true,
                    fallbackToBrowser = true,
                    cause = e,
                )
            )
        }

        when (outcome.exitCode) {
            0 -> Result.success(UpdateInstallResult.RestartRequired)
            PKEXEC_CANCELLED_EXIT_CODE -> Result.success(UpdateInstallResult.CancelledByUser)
            PKEXEC_AUTH_FAILED_EXIT_CODE -> Result.failure(
                InAppUpdateException(
                    message = "Не удалось подтвердить права администратора для установки пакета.",
                    canRetry = true,
                    fallbackToBrowser = true,
                )
            )
            else -> {
                AppLogger.w(TAG, "Установка .deb завершилась с кодом ${outcome.exitCode}: ${outcome.output.takeLast(500)}")
                val lowerOut = outcome.output.lowercase()
                val msg = if ("lock" in lowerOut && ("dpkg" in lowerOut || "apt" in lowerOut)) {
                    "Другой менеджер пакетов сейчас занят. Подождите немного и попробуйте снова."
                } else {
                    "Ошибка установки .deb-пакета (код ${outcome.exitCode}). Можно повторить или скачать пакет с GitHub."
                }
                Result.failure(
                    InAppUpdateException(
                        message = msg,
                        canRetry = true,
                        fallbackToBrowser = true,
                    )
                )
            }
        }
    }

    override fun restartApplication(): Result<Unit> {
        val executable = File(target.executablePath)
        if (!executable.isFile || !executable.canExecute()) {
            return Result.failure(
                InAppUpdateException(
                    message = "Не найден исполняемый файл ${executable.absolutePath}. Перезапустите YamSync вручную.",
                    canRetry = false,
                    fallbackToBrowser = false,
                )
            )
        }
        return try {
            val pid = ProcessHandle.current().pid().toString()
            ProcessBuilder(
                "/bin/sh",
                "-c",
                LINUX_RESTART_SCRIPT,
                "yamsync-restart",
                pid,
                executable.absolutePath,
            )
                .redirectInput(ProcessBuilder.Redirect.DISCARD)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            DesktopAppLifecycle.scheduleExit(EXIT_DELAY_MS)
            Result.success(Unit)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Не удалось перезапустить YamSync на Linux: ${e.message}", e)
            Result.failure(
                InAppUpdateException(
                    message = "Обновление установлено, но не удалось перезапустить приложение автоматически. Перезапустите YamSync вручную.",
                    canRetry = false,
                    fallbackToBrowser = false,
                    cause = e,
                )
            )
        }
    }

    private fun findPkexec(): String? = DesktopUpdateEnvironment.findExecutable("pkexec", listOf("/usr/bin/pkexec"))
    private fun findDpkgDeb(): String? = DesktopUpdateEnvironment.findExecutable("dpkg-deb", listOf("/usr/bin/dpkg-deb"))
    private fun findAptGet(): String? = DesktopUpdateEnvironment.findExecutable("apt-get", listOf("/usr/bin/apt-get"))
    private fun findDpkg(): String? = DesktopUpdateEnvironment.findExecutable("dpkg", listOf("/usr/bin/dpkg"))

    private companion object {
        const val TAG = "LinuxDebUpdateStrategy"
        const val PKEXEC_CANCELLED_EXIT_CODE = 126
        const val PKEXEC_AUTH_FAILED_EXIT_CODE = 127
        const val EXIT_DELAY_MS = 150L

        private val LINUX_RESTART_SCRIPT = """
            trap '' HUP
            PID="${'$'}1"
            APP="${'$'}2"
            i=0
            while kill -0 "${'$'}PID" 2>/dev/null; do
              i=${'$'}((i + 1))
              if [ "${'$'}i" -ge 150 ]; then
                break
              fi
              sleep 0.2
            done
            exec "${'$'}APP" >/dev/null 2>&1
        """.trimIndent()
    }
}

private data class ProcessOutcome(
    val exitCode: Int,
    val output: String,
)

private suspend fun runProcessCapturingOutput(command: List<String>): ProcessOutcome = withContext(DispatcherIO) {
    val process = ProcessBuilder(command)
        .redirectErrorStream(true)
        .start()
    val outputBuilder = StringBuilder()
    val readerThread = Thread({
        runCatching {
            process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(2048)
                while (true) {
                    val count = reader.read(buf)
                    if (count < 0) break
                    if (outputBuilder.length < MAX_CAPTURED_OUTPUT_CHARS) {
                        val toAppend = minOf(count, MAX_CAPTURED_OUTPUT_CHARS - outputBuilder.length)
                        outputBuilder.append(buf, 0, toAppend)
                    }
                }
            }
        }
    }, "yamsync-updater-proc-reader").apply {
        isDaemon = true
        start()
    }

    try {
        while (!process.waitFor(100L, TimeUnit.MILLISECONDS)) {
            coroutineContext.ensureActive()
        }
        readerThread.join(1_000L)
        ProcessOutcome(exitCode = process.exitValue(), output = outputBuilder.toString())
    } catch (e: CancellationException) {
        runCatching { process.destroy() }
        runCatching {
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
        }
        throw e
    }
}

private const val MAX_CAPTURED_OUTPUT_CHARS = 16_384
