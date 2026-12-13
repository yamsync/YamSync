package io.github.audiz.external.youtube

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.DownloadedTrackAudio
import io.github.audiz.network.ProxySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

actual object PlatformYouTubeExtractor {

    @Volatile
    private var resolvedBinary: String? = null
    @Volatile
    private var binaryChecked: Boolean = false
    @Volatile
    private var resolvedJsRuntime: String? = null
    @Volatile
    private var jsRuntimeChecked: Boolean = false

    private fun findJsRuntimeArg(): String? {
        if (jsRuntimeChecked) return resolvedJsRuntime
        synchronized(this) {
            if (jsRuntimeChecked) return resolvedJsRuntime
            val home = System.getProperty("user.home").orEmpty()
            val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")

            val denoCandidates = buildList {
                if (home.isNotBlank()) add("$home/.deno/bin/${if (isWindows) "deno.exe" else "deno"}")
                if (!isWindows) {
                    add("/usr/local/bin/deno")
                    add("/opt/homebrew/bin/deno")
                    add("/usr/bin/deno")
                }
            }
            denoCandidates.firstOrNull { File(it).let { f -> f.exists() && f.canExecute() } }?.let { path ->
                resolvedJsRuntime = "deno:$path"
                jsRuntimeChecked = true
                return resolvedJsRuntime
            }

            val nodeCandidates = buildList {
                if (home.isNotBlank() && !isWindows) {
                    val nvmDir = File("$home/.nvm/versions/node")
                    nvmDir.listFiles()
                        ?.filter { it.isDirectory }
                        ?.sortedByDescending { it.name }
                        ?.forEach { add(File(it, "bin/node").absolutePath) }
                }
                if (!isWindows) {
                    add("/usr/local/bin/node")
                    add("/opt/homebrew/bin/node")
                    add("/usr/bin/node")
                }
            }
            nodeCandidates.firstOrNull { File(it).let { f -> f.exists() && f.canExecute() } }?.let { path ->
                resolvedJsRuntime = "node:$path"
                jsRuntimeChecked = true
                return resolvedJsRuntime
            }

            jsRuntimeChecked = true
            return null
        }
    }

    private fun findYtDlpBinary(): String? {
        if (binaryChecked) return resolvedBinary
        synchronized(this) {
            if (binaryChecked) return resolvedBinary
            val home = System.getProperty("user.home").orEmpty()
            val isWindows = System.getProperty("os.name").orEmpty().lowercase().contains("win")
            val exe = if (isWindows) "yt-dlp.exe" else "yt-dlp"

            val candidates = buildList {
                if (home.isNotBlank()) {
                    add("$home/.local/bin/$exe")
                    add("$home/bin/$exe")
                }
                if (!isWindows) {
                    add("/usr/local/bin/$exe")
                    add("/opt/homebrew/bin/$exe")
                    add("/usr/bin/$exe")
                }
            }
            val foundFile = candidates.firstOrNull { path ->
                val f = File(path)
                f.exists() && f.isFile && f.canExecute()
            }
            if (foundFile != null) {
                resolvedBinary = foundFile
                binaryChecked = true
                CoreLogger.i("PlatformYouTubeExtractor", "Найден yt-dlp: $foundFile")
                return foundFile
            }

            val inPath = runCatching {
                val proc = ProcessBuilder(exe, "--version").redirectErrorStream(true).start()
                val ok = proc.waitFor(3, TimeUnit.SECONDS) && proc.exitValue() == 0
                if (ok) exe else null
            }.getOrNull()

            resolvedBinary = inPath
            binaryChecked = true
            if (inPath != null) {
                CoreLogger.i("PlatformYouTubeExtractor", "Найден yt-dlp в PATH")
            }
            return inPath
        }
    }

    actual fun isAvailable(): Boolean = findYtDlpBinary() != null

    actual suspend fun downloadAudio(videoId: String, proxy: ProxySettings?): DownloadedTrackAudio? {
        val binary = findYtDlpBinary() ?: return null
        val formatAttempts = listOf(
            "bestaudio[ext=m4a]/bestaudio[ext=mp3]/bestaudio",
            "bestaudio[protocol^=m3u8]/bestaudio",
        )
        for ((index, formatSelector) in formatAttempts.withIndex()) {
            val result = runYtDlpDownload(binary, videoId, proxy, formatSelector)
            if (result != null) return result
            if (index == 0) {
                CoreLogger.i("PlatformYouTubeExtractor", "Пробуем HLS-формат через yt-dlp для $videoId")
            }
        }
        return null
    }

    private suspend fun runYtDlpDownload(
        binary: String,
        videoId: String,
        proxy: ProxySettings?,
        formatSelector: String,
    ): DownloadedTrackAudio? {
        return withContext(Dispatchers.IO) {
            val tempDir = File(
                System.getProperty("java.io.tmpdir"),
                "audiz-ytdlp-$videoId-${System.nanoTime()}"
            )
            tempDir.mkdirs()
            var process: Process? = null
            try {
                val outputTemplate = File(tempDir, "audio.%(ext)s").absolutePath
                val command = buildList {
                    add(binary)
                    add("-f")
                    add(formatSelector)
                    add("--no-playlist")
                    add("--no-warnings")
                    add("--no-part")
                    add("--no-progress")
                    findJsRuntimeArg()?.let { runtimeArg ->
                        add("--js-runtimes")
                        add(runtimeArg)
                    }
                    proxy?.toProxyUrl()?.let { proxyUrl ->
                        add("--proxy")
                        add(proxyUrl)
                    }
                    proxy?.poTokenProviderUrl?.takeIf { it.isNotBlank() }?.let { potUrl ->
                        add("--extractor-args")
                        add("youtubepot-bgutilhttp:base_url=$potUrl")
                    }
                    add("-o")
                    add(outputTemplate)
                    add("https://music.youtube.com/watch?v=$videoId")
                }

                process = ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start()

                val outputLog = process.inputStream.bufferedReader().use { it.readText() }
                val finished = process.waitFor(45, TimeUnit.SECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    CoreLogger.w("PlatformYouTubeExtractor", "yt-dlp превысил таймаут (45с) для $videoId")
                    return@withContext null
                }

                if (process.exitValue() != 0) {
                    val snippet = outputLog.trim().lines().takeLast(3).joinToString(" | ").take(240)
                    CoreLogger.w(
                        "PlatformYouTubeExtractor",
                        "yt-dlp завершился с кодом ${process.exitValue()} для $videoId: $snippet"
                    )
                    return@withContext null
                }

                val audioFile = tempDir.listFiles()
                    ?.firstOrNull { it.isFile && it.length() > 0L }
                    ?: return@withContext null

                val bytes = audioFile.readBytes()
                val ext = audioFile.extension.lowercase()
                val codec = when (ext) {
                    "m4a", "mp4", "aac" -> "aac"
                    "mp3" -> "mp3"
                    "opus", "webm" -> "opus"
                    else -> "aac"
                }

                CoreLogger.i(
                    "PlatformYouTubeExtractor",
                    "yt-dlp загрузил $videoId: codec=$codec, size=${bytes.size} байт"
                )
                DownloadedTrackAudio(
                    result = bytes,
                    type = codec,
                    bitrate = 128,
                )
            } catch (e: CancellationException) {
                process?.destroyForcibly()
                throw e
            } catch (e: Exception) {
                CoreLogger.w("PlatformYouTubeExtractor", "Ошибка yt-dlp для $videoId: ${e.message}")
                null
            } finally {
                tempDir.deleteRecursively()
            }
        }
    }
}
