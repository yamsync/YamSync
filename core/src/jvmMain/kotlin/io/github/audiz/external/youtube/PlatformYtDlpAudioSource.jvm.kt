package io.github.audiz.external.youtube

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File

actual object PlatformYtDlpAudioSource {
    actual val isSupportedOnPlatform: Boolean = true

    actual fun detectBinaryPath(configuredPath: String): String? {
        val trimmed = configuredPath.trim()
        if (trimmed.isNotEmpty()) {
            val explicit = File(trimmed)
            if (explicit.isFile && explicit.canExecute()) return explicit.absolutePath
            findInPath(trimmed)?.let { return it }
            return null
        }
        val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
        val names = if (isWindows) listOf("yt-dlp.exe", "yt-dlp") else listOf("yt-dlp")
        for (name in names) {
            findInPath(name)?.let { return it }
        }
        val home = System.getProperty("user.home").orEmpty()
        val extraCandidates = buildList {
            if (home.isNotBlank()) {
                add(File(home, ".local/bin/yt-dlp"))
                if (isWindows) add(File(home, "AppData/Local/Microsoft/WinGet/Links/yt-dlp.exe"))
            }
            add(File("/usr/local/bin/yt-dlp"))
            add(File("/opt/homebrew/bin/yt-dlp"))
            add(File("/usr/bin/yt-dlp"))
        }
        return extraCandidates.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
    }

    actual suspend fun resolveAudioStream(
        videoId: String,
        configuredPath: String,
        proxyUrl: String?,
    ): YtDlpResolvedAudio {
        val binary = detectBinaryPath(configuredPath)
            ?: throw IllegalStateException(
                "yt-dlp не найден. Установите yt-dlp в PATH или укажите путь к нему в Настройках → Сеть."
            )

        return withContext(Dispatchers.IO) {
            withTimeout(25_000L) {
                val args = mutableListOf(
                    binary,
                    "--no-playlist",
                    "--no-warnings",
                    "--skip-download",
                    "--dump-single-json",
                    "-f",
                    "bestaudio[ext=m4a][protocol^=http]/bestaudio[acodec^=mp4a][protocol^=http]/bestaudio[protocol^=http]/bestaudio",
                )
                val cleanProxy = proxyUrl?.trim()?.takeIf { it.isNotEmpty() }
                if (cleanProxy != null) {
                    args.add("--proxy")
                    args.add(cleanProxy)
                }
                args.add("https://music.youtube.com/watch?v=$videoId")

                val process = ProcessBuilder(args)
                    .redirectErrorStream(false)
                    .start()
                try {
                    val stdoutBuf = StringBuilder()
                    val stderrBuf = StringBuilder()
                    val outThread = Thread {
                        process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            stdoutBuf.append(reader.readText())
                        }
                    }
                    val errThread = Thread {
                        process.errorStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            stderrBuf.append(reader.readText())
                        }
                    }
                    outThread.start()
                    errThread.start()
                    val exitCode = process.waitFor()
                    outThread.join(3_000L)
                    errThread.join(3_000L)
                    if (exitCode != 0) {
                        val errMsg = stderrBuf.toString().trim().lines().lastOrNull().orEmpty().take(180)
                        throw IllegalStateException("yt-dlp завершился с кодом $exitCode: $errMsg")
                    }
                    val rawJson = stdoutBuf.toString().trim()
                    if (rawJson.isEmpty()) {
                        throw IllegalStateException("yt-dlp вернул пустой ответ для $videoId")
                    }
                    YtDlpOutputParser.parseJson(rawJson)
                } catch (e: CancellationException) {
                    process.destroyForcibly()
                    throw e
                } finally {
                    if (process.isAlive) {
                        process.destroyForcibly()
                    }
                }
            }
        }
    }

    private fun findInPath(binaryName: String): String? {
        val pathEnv = System.getenv("PATH") ?: return null
        for (dir in pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) continue
            val candidate = File(dir, binaryName)
            if (candidate.isFile && candidate.canExecute()) {
                return candidate.absolutePath
            }
        }
        return null
    }
}
