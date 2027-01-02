package io.github.audiz.tracklist

import io.github.audiz.models.FullTrackInfo

enum class TrackListSortField {
    DEFAULT,
    TITLE,
    ARTIST
}

data class TrackListSort(
    val field: TrackListSortField = TrackListSortField.DEFAULT,
    val ascending: Boolean = true
) {
    val isDefault: Boolean
        get() = this.field == TrackListSortField.DEFAULT && ascending

    fun label(): String = when (field) {
        TrackListSortField.DEFAULT -> if (ascending) "По умолчанию" else "По умолчанию (обратный)"
        TrackListSortField.TITLE -> if (ascending) "По названию (А → Я)" else "По названию (Я → А)"
        TrackListSortField.ARTIST -> if (ascending) "По исполнителю (А → Я)" else "По исполнителю (Я → А)"
    }

    fun shortBadge(): String? = when (field) {
        TrackListSortField.DEFAULT -> if (ascending) null else "Обратный"
        TrackListSortField.TITLE -> if (ascending) "Название ↑" else "Название ↓"
        TrackListSortField.ARTIST -> if (ascending) "Исполнитель ↑" else "Исполнитель ↓"
    }

    /**
     * Переключает выбранный критерий сортировки:
     * повторный выбор любого активного режима инвертирует направление (прямой / обратный).
     */
    fun selectField(target: TrackListSortField): TrackListSort {
        return if (field == target) {
            copy(ascending = !ascending)
        } else {
            TrackListSort(target, ascending = true)
        }
    }

    fun applyTo(originalTracks: List<FullTrackInfo>): List<FullTrackInfo> {
        if (originalTracks.size <= 1) return originalTracks
        return when (field) {
            TrackListSortField.DEFAULT -> if (ascending) originalTracks else originalTracks.asReversed()
            TrackListSortField.TITLE -> sortWithPrecomputedKeys(originalTracks, byArtistFirst = false, ascending = ascending)
            TrackListSortField.ARTIST -> sortWithPrecomputedKeys(originalTracks, byArtistFirst = true, ascending = ascending)
        }
    }
}

private class SortKeyEntry(
    val track: FullTrackInfo,
    val titleNorm: String,
    val titleLower: String,
    val artistNorm: String,
    val artistLower: String,
)

private fun sortWithPrecomputedKeys(
    tracks: List<FullTrackInfo>,
    byArtistFirst: Boolean,
    ascending: Boolean,
): List<FullTrackInfo> {
    val entries = Array(tracks.size) { i ->
        val t = tracks[i]
        val titleLower = t.title.trim().lowercase()
        val artistLower = t.artists.firstOrNull()?.name.orEmpty().trim().lowercase()
        SortKeyEntry(
            track = t,
            titleNorm = normalizeSortKeyFromLower(titleLower),
            titleLower = titleLower,
            artistNorm = normalizeSortKeyFromLower(artistLower),
            artistLower = artistLower,
        )
    }
    val dir = if (ascending) 1 else -1
    entries.sortWith { a, b ->
        if (byArtistFirst) {
            val primary = comparePrecomputed(a.artistNorm, a.artistLower, b.artistNorm, b.artistLower)
            if (primary != 0) return@sortWith primary * dir
            val secondary = comparePrecomputed(a.titleNorm, a.titleLower, b.titleNorm, b.titleLower)
            if (secondary != 0) return@sortWith secondary
            compareTrackSortKeys(a.track.version.orEmpty(), b.track.version.orEmpty())
        } else {
            val primary = comparePrecomputed(a.titleNorm, a.titleLower, b.titleNorm, b.titleLower)
            if (primary != 0) return@sortWith primary * dir
            val secondary = compareTrackSortKeys(a.track.version.orEmpty(), b.track.version.orEmpty())
            if (secondary != 0) return@sortWith secondary
            comparePrecomputed(a.artistNorm, a.artistLower, b.artistNorm, b.artistLower)
        }
    }
    return List(entries.size) { entries[it].track }
}

private fun comparePrecomputed(normA: String, lowerA: String, normB: String, lowerB: String): Int {
    val naturalCmp = compareNaturalStrings(normA, normB)
    if (naturalCmp != 0) return naturalCmp
    return lowerA.compareTo(lowerB)
}

internal fun compareTrackSortKeys(a: String, b: String): Int {
    val lowerA = a.trim().lowercase()
    val lowerB = b.trim().lowercase()
    return comparePrecomputed(normalizeSortKeyFromLower(lowerA), lowerA, normalizeSortKeyFromLower(lowerB), lowerB)
}

internal fun normalizeSortKey(raw: String): String = normalizeSortKeyFromLower(raw.trim().lowercase())

private fun normalizeSortKeyFromLower(trimmed: String): String {
    if (trimmed.isEmpty()) return ""

    // Пропускаем ведущие знаки препинания/скобки/подчёркивания, если после них есть буквы или цифры
    val firstAlnumIdx = trimmed.indexOfFirst { it.isLetterOrDigit() }
    val source = if (firstAlnumIdx > 0) trimmed.substring(firstAlnumIdx) else trimmed

    val sb = StringBuilder(source.length)
    for (ch in source) {
        // Пропускаем комбинирующие диакритические знаки (NFD, например 'e' + U+0308 в Tiësto)
        if (ch in '\u0300'..'\u036F') continue
        when (ch) {
            'ё' -> sb.append('е')
            'à', 'á', 'â', 'ã', 'ä', 'å', 'ā', 'ă', 'ą' -> sb.append('a')
            'ç', 'ć', 'č', 'ĉ', 'ċ' -> sb.append('c')
            'ď', 'đ' -> sb.append('d')
            'è', 'é', 'ê', 'ë', 'ē', 'ĕ', 'ė', 'ę', 'ě' -> sb.append('e')
            'ğ', 'ĝ', 'ġ', 'ģ' -> sb.append('g')
            'ì', 'í', 'î', 'ï', 'ĩ', 'ī', 'ĭ', 'į', 'ı' -> sb.append('i')
            'ł', 'ĺ', 'ļ', 'ľ' -> sb.append('l')
            'ñ', 'ń', 'ņ', 'ň' -> sb.append('n')
            'ò', 'ó', 'ô', 'õ', 'ö', 'ø', 'ō', 'ŏ', 'ő' -> sb.append('o')
            'ŕ', 'ŗ', 'ř' -> sb.append('r')
            'ś', 'ŝ', 'ş', 'š' -> sb.append('s')
            'ţ', 'ť', 'ŧ' -> sb.append('t')
            'ù', 'ú', 'û', 'ü', 'ũ', 'ū', 'ŭ', 'ů', 'ű', 'ų' -> sb.append('u')
            'ý', 'ÿ', 'ŷ' -> sb.append('y')
            'ź', 'ż', 'ž' -> sb.append('z')
            'ß' -> sb.append("ss")
            'æ' -> sb.append("ae")
            'œ' -> sb.append("oe")
            else -> sb.append(ch)
        }
    }
    return sb.toString()
}

private fun compareNaturalStrings(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        val ca = a[i]
        val cb = b[j]
        if (ca in '0'..'9' && cb in '0'..'9') {
            val startA = i
            while (i < a.length && a[i] in '0'..'9') i++
            val startB = j
            while (j < b.length && b[j] in '0'..'9') j++

            var nzA = startA
            while (nzA < i && a[nzA] == '0') nzA++
            var nzB = startB
            while (nzB < j && b[nzB] == '0') nzB++

            val lenA = i - nzA
            val lenB = j - nzB
            if (lenA != lenB) return lenA.compareTo(lenB)

            for (k in 0 until lenA) {
                val cmp = a[nzA + k].compareTo(b[nzB + k])
                if (cmp != 0) return cmp
            }

            val rawLenA = i - startA
            val rawLenB = j - startB
            if (rawLenA != rawLenB) return rawLenA.compareTo(rawLenB)
        } else {
            if (ca != cb) return ca.compareTo(cb)
            i++
            j++
        }
    }
    return a.length.compareTo(b.length)
}
