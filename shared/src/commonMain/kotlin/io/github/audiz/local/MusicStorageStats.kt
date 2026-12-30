package io.github.audiz.local

import kotlin.math.roundToLong

enum class MusicStorageCategory(val label: String) {
    YANDEX_LQ("Яндекс (оптим.)"),
    YANDEX_HQ("Яндекс (макс.)"),
    YAMSYNC("YamSync"),
    YOUTUBE("YouTube"),
    SOUNDCLOUD("SoundCloud"),
    OTHER("Прочее"),
}

data class MusicStorageCategoryStat(
    val category: MusicStorageCategory,
    val bytes: Long,
    val trackCount: Int,
    val share: Float,
)

data class MusicStorageStats(
    val totalMusicBytes: Long = 0L,
    val totalTrackCount: Int = 0,
    val cacheAndLogsBytes: Long = 0L,
    val freeDiskBytes: Long? = null,
    val categories: List<MusicStorageCategoryStat> = emptyList(),
) {
    val averageTrackBytes: Long
        get() = if (totalTrackCount > 0) totalMusicBytes / totalTrackCount else 0L
}

class MusicStorageStatsAccumulator {
    private val categoryBytes = LongArray(MusicStorageCategory.entries.size)
    private val categoryCounts = IntArray(MusicStorageCategory.entries.size)
    private var totalMusicBytes = 0L
    private var totalTrackCount = 0
    private var cacheAndLogsBytes = 0L

    fun addFile(relativePath: String, sizeBytes: Long) {
        if (sizeBytes < 0L) return
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        if (normalized.isEmpty()) return

        val slashIndex = normalized.indexOf('/')
        val topDir = if (slashIndex >= 0) normalized.substring(0, slashIndex).lowercase() else ""
        if (topDir in SERVICE_DIRECTORIES) {
            cacheAndLogsBytes += sizeBytes
            return
        }

        val fileName = if (slashIndex >= 0) normalized.substringAfterLast('/') else normalized
        val ext = fileName.substringAfterLast('.', "").lowercase()
        if (ext !in AUDIO_EXTENSIONS) {
            cacheAndLogsBytes += sizeBytes
            return
        }

        val category = when (topDir) {
            "lq" -> MusicStorageCategory.YANDEX_LQ
            "hq" -> MusicStorageCategory.YANDEX_HQ
            "yamsync" -> MusicStorageCategory.YAMSYNC
            "youtube" -> MusicStorageCategory.YOUTUBE
            "soundcloud" -> MusicStorageCategory.SOUNDCLOUD
            else -> MusicStorageCategory.OTHER
        }
        val idx = category.ordinal
        categoryBytes[idx] += sizeBytes
        categoryCounts[idx] += 1
        totalMusicBytes += sizeBytes
        totalTrackCount += 1
    }

    fun build(freeDiskBytes: Long? = null): MusicStorageStats {
        val categories = MusicStorageCategory.entries
            .mapNotNull { cat ->
                val bytes = categoryBytes[cat.ordinal]
                val count = categoryCounts[cat.ordinal]
                if (bytes <= 0L && count <= 0) {
                    null
                } else {
                    val share = if (totalMusicBytes > 0L) {
                        bytes.toFloat() / totalMusicBytes.toFloat()
                    } else {
                        0f
                    }
                    MusicStorageCategoryStat(
                        category = cat,
                        bytes = bytes,
                        trackCount = count,
                        share = share,
                    )
                }
            }
            .sortedWith(compareByDescending<MusicStorageCategoryStat> { it.bytes }.thenBy { it.category.ordinal })

        return MusicStorageStats(
            totalMusicBytes = totalMusicBytes,
            totalTrackCount = totalTrackCount,
            cacheAndLogsBytes = cacheAndLogsBytes,
            freeDiskBytes = freeDiskBytes?.takeIf { it >= 0L },
            categories = categories,
        )
    }

    companion object {
        private val AUDIO_EXTENSIONS = LocalMediaManager.SUPPORTED_AUDIO_EXTENSIONS
        private val SERVICE_DIRECTORIES = setOf(
            "playlists_cache",
            "playlists",
            ".covers_cache",
            "addons",
            "_service_mirror",
            "_logs",
        )
    }
}

private const val BYTES_PER_KB = 1024L
private const val BYTES_PER_MB = BYTES_PER_KB * 1024L
private const val BYTES_PER_GB = BYTES_PER_MB * 1024L
private const val BYTES_PER_TB = BYTES_PER_GB * 1024L

fun formatStorageBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    if (safe < BYTES_PER_KB) return "$safe Б"

    if (safe < BYTES_PER_MB) {
        val kb = (safe.toDouble() / BYTES_PER_KB).roundToLong()
        return if (kb >= 1024L) "1 МБ" else "$kb КБ"
    }

    if (safe < BYTES_PER_GB) {
        val mb = safe.toDouble() / BYTES_PER_MB
        if (mb < 10.0) {
            val tenths = (mb * 10.0).roundToLong()
            return if (tenths >= 100L) "10 МБ" else formatOneDecimal(tenths, "МБ")
        }
        val roundedMb = mb.roundToLong()
        return if (roundedMb >= 1024L) "1 ГБ" else "$roundedMb МБ"
    }

    if (safe < BYTES_PER_TB) {
        val gb = safe.toDouble() / BYTES_PER_GB
        if (gb < 100.0) {
            val tenths = (gb * 10.0).roundToLong()
            return if (tenths >= 1000L) "100 ГБ" else formatOneDecimal(tenths, "ГБ")
        }
        val roundedGb = gb.roundToLong()
        return if (roundedGb >= 1024L) "1 ТБ" else "$roundedGb ГБ"
    }

    val tbTenths = (safe.toDouble() / BYTES_PER_TB * 10.0).roundToLong()
    return formatOneDecimal(tbTenths, "ТБ")
}

fun formatTracksCount(count: Int): String {
    val abs = if (count < 0) -count else count
    val mod100 = abs % 100
    val mod10 = abs % 10
    val word = when {
        mod100 in 11..14 -> "треков"
        mod10 == 1 -> "трек"
        mod10 in 2..4 -> "трека"
        else -> "треков"
    }
    return "$count $word"
}

private fun formatOneDecimal(tenths: Long, unit: String): String {
    val whole = tenths / 10L
    val frac = tenths % 10L
    return if (frac == 0L) "$whole $unit" else "$whole,$frac $unit"
}
