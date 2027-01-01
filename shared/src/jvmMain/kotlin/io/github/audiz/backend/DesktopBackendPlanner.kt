package io.github.audiz.backend

import io.github.audiz.util.AudioHeaderParser
import java.io.File

internal enum class DesktopBackendKind {
    FFMPEG,
    JAVAFX,
    JLAYER,
    SYSTEM_PROCESS,
}

internal data class LocalFileFormat(
    val isMp3: Boolean,
    val isRawFlac: Boolean,
    val isFlacMp4: Boolean,
    val isWav: Boolean,
    val isOggOrOpus: Boolean,
)

internal object DesktopBackendPlanner {

    fun detectLocalFileFormat(file: File): LocalFileFormat {
        val isMp4 = AudioHeaderParser.isMp4Container(file)
        val isFlac = AudioHeaderParser.isFlacFile(file)
        return LocalFileFormat(
            isMp3 = !isMp4 && AudioHeaderParser.isMp3File(file),
            isRawFlac = isFlac && !isMp4,
            isFlacMp4 = isFlac && isMp4,
            isWav = AudioHeaderParser.isWavFile(file),
            isOggOrOpus = AudioHeaderParser.isOggFile(file),
        )
    }

    fun candidateOrderForUrl(url: String): List<DesktopBackendKind> {
        val isFlacUrl = url.contains(".flac", ignoreCase = true)
        val isOggOrOpusUrl = url.contains(".ogg", ignoreCase = true) || url.contains(".opus", ignoreCase = true)
        return buildList {
            add(DesktopBackendKind.FFMPEG)
            if (!isFlacUrl && !isOggOrOpusUrl) {
                add(DesktopBackendKind.JAVAFX)
            }
            add(DesktopBackendKind.SYSTEM_PROCESS)
        }
    }

    fun candidateOrderForFile(format: LocalFileFormat): List<DesktopBackendKind> = buildList {
        add(DesktopBackendKind.FFMPEG)
        // jflac декодирует только сырой fLaC, а JavaFX не принимает .flac/.ogg/.opus.
        if (!format.isRawFlac && !format.isFlacMp4 && !format.isOggOrOpus) {
            add(DesktopBackendKind.JAVAFX)
        }
        if (format.isMp3 || format.isRawFlac || format.isWav) {
            add(DesktopBackendKind.JLAYER)
        }
        add(DesktopBackendKind.SYSTEM_PROCESS)
    }
}
