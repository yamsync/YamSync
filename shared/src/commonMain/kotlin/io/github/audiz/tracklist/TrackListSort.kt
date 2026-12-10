package io.github.audiz.tracklist

import io.github.audiz.models.FullTrackInfo

enum class TrackListSortField {
    DEFAULT,
    TITLE,
    ARTIST,
    REVERSE
}

data class TrackListSort(
    val field: TrackListSortField = TrackListSortField.DEFAULT,
    val ascending: Boolean = true
) {
    val isDefault: Boolean
        get() = this.field == TrackListSortField.DEFAULT

    fun label(): String = when (field) {
        TrackListSortField.DEFAULT -> "По умолчанию"
        TrackListSortField.TITLE -> if (ascending) "По названию (А → Я)" else "По названию (Я → А)"
        TrackListSortField.ARTIST -> if (ascending) "По исполнителю (А → Я)" else "По исполнителю (Я → А)"
        TrackListSortField.REVERSE -> "Обратный порядок"
    }

    fun shortBadge(): String? = when (field) {
        TrackListSortField.DEFAULT -> null
        TrackListSortField.TITLE -> if (ascending) "Название ↑" else "Название ↓"
        TrackListSortField.ARTIST -> if (ascending) "Исполнитель ↑" else "Исполнитель ↓"
        TrackListSortField.REVERSE -> "Обратный"
    }

    /**
     * Переключает выбранный критерий сортировки:
     * повторный выбор TITLE или ARTIST инвертирует направление (А → Я / Я → А).
     */
    fun selectField(target: TrackListSortField): TrackListSort {
        return when (target) {
            TrackListSortField.DEFAULT -> TrackListSort(TrackListSortField.DEFAULT, ascending = true)
            TrackListSortField.REVERSE -> TrackListSort(TrackListSortField.REVERSE, ascending = true)
            TrackListSortField.TITLE, TrackListSortField.ARTIST -> {
                if (field == target) {
                    copy(ascending = !ascending)
                } else {
                    TrackListSort(target, ascending = true)
                }
            }
        }
    }

    fun applyTo(originalTracks: List<FullTrackInfo>): List<FullTrackInfo> {
        if (originalTracks.size <= 1) return originalTracks
        return when (field) {
            TrackListSortField.DEFAULT -> originalTracks
            TrackListSortField.REVERSE -> originalTracks.asReversed()
            TrackListSortField.TITLE -> {
                val cmp = compareBy<FullTrackInfo>(
                    { it.title.trim().lowercase() },
                    { it.version?.trim()?.lowercase().orEmpty() },
                    { it.artists.firstOrNull()?.name?.trim()?.lowercase().orEmpty() }
                )
                originalTracks.sortedWith(if (ascending) cmp else cmp.reversed())
            }
            TrackListSortField.ARTIST -> {
                val cmp = compareBy<FullTrackInfo>(
                    { it.artists.firstOrNull()?.name?.trim()?.lowercase().orEmpty() },
                    { it.title.trim().lowercase() },
                    { it.version?.trim()?.lowercase().orEmpty() }
                )
                originalTracks.sortedWith(if (ascending) cmp else cmp.reversed())
            }
        }
    }
}
