package io.github.audiz

import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.isYouTubeTrackId
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.player.LocalTrackResolver

expect fun shareTrackFile(
    filePath: String,
    title: String,
    artist: String,
    trackId: String,
    albumId: Long? = null
)

expect suspend fun shareTextAsFile(
    fileName: String,
    content: String,
    chooserTitle: String = "Поделиться файлом"
): Boolean

internal fun sanitizeShareFileName(fileName: String): String {
    val clean = fileName
        .substringAfterLast('/')
        .substringAfterLast('\\')
        .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        .trim('.', '_')
    return clean.ifBlank { "yamsync-logs.txt" }
}

internal fun buildTrackShareCaption(
    title: String,
    artist: String,
    trackId: String,
    includeLocalLink: Boolean = false
): String = buildString {
    val cleanTrackTitle = if (artist.isNotBlank()) "$artist — $title" else title
    append("🎵 ").append(cleanTrackTitle).append("\n")

    val trimmedId = trackId.trim()
    val resolvedYandexId = when {
        trimmedId.isBlank() -> null
        isLocalTrackId(trimmedId) || trimmedId.contains('/') || trimmedId.contains('\\') -> {
            val fileName = trimmedId.removePrefix("local:")
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .substringBeforeLast('.')
            LocalTrackResolver.extractTrackIdSuffix(fileName)
        }
        isYouTubeTrackId(trimmedId) -> null
        else -> trimmedId.substringBefore(":").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }
    val youtubeVideoId = extractYouTubeVideoId(trimmedId)
        ?.substringBefore(":")
        ?.takeIf { it.isNotBlank() }

    when {
        resolvedYandexId != null -> {
            if (includeLocalLink) {
                append("▶️ Открыть в YamSync: http://127.0.0.1:48293/track/$resolvedYandexId\n")
            }
            append("🔗 Открыть в YamSync: yamsync://track/$resolvedYandexId\n")
            append("🌐 Яндекс Музыка: https://music.yandex.ru/track/$resolvedYandexId\n")
        }
        youtubeVideoId != null -> {
            append("🌐 YouTube Music: https://music.youtube.com/watch?v=$youtubeVideoId\n")
        }
    }

    append("\n")
    append("Слушайте вместе с YamSync 🎧\n")
    append("Скачать приложение: https://github.com/yamsync/YamSync/releases/latest")
}
