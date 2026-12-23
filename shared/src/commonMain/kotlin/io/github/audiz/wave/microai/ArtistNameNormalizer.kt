package io.github.audiz.wave.microai

internal object ArtistNameNormalizer {
    private val ARTIST_SUFFIXES = arrayOf(
        " - Topic",
        " — Topic",
        " – Topic",
        " - topic",
        " VEVO",
        "VEVO",
    )

    private val FEAT_CUT_MARKERS = arrayOf(
        " feat. ",
        " feat ",
        " ft. ",
        " ft ",
        " featuring ",
        " with ",
        "; ",
        " / ",
    )

    fun collapseSpaces(input: String): String {
        val sb = StringBuilder(input.length)
        var inSpace = true
        for (ch in input) {
            if (ch.isWhitespace()) {
                if (!inSpace) {
                    sb.append(' ')
                    inSpace = true
                }
            } else {
                sb.append(ch)
                inSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    fun cleanArtistDisplay(raw: String): String {
        var s = normalizeUnicodeNfc(raw.trim())
        for (suffix in ARTIST_SUFFIXES) {
            if (s.endsWith(suffix)) {
                val stripped = s.substring(0, s.length - suffix.length).trim()
                if (stripped.isNotEmpty()) {
                    s = stripped
                }
            }
        }
        return collapseSpaces(s)
    }

    fun normalizeUnicodeKey(raw: String): String {
        var isAscii = true
        for (ch in raw) {
            if (ch.code >= 128) {
                isAscii = false
                break
            }
        }
        if (isAscii) {
            return collapseSpaces(raw.lowercase())
        }
        val nfkc = normalizeUnicodeNfkc(raw)
        val sb = StringBuilder(nfkc.length + 4)
        for (ch in nfkc) {
            when (ch) {
                'ß', 'ẞ' -> sb.append("ss")
                'ς' -> sb.append('σ')
                'İ' -> sb.append('i')
                'Ё', 'ё' -> sb.append('е')
                else -> {
                    val lowered = ch.lowercase()
                    for (lc in lowered) {
                        when {
                            lc == 'ё' -> sb.append('е')
                            lc == '\u0307' && sb.isNotEmpty() && sb[sb.length - 1] == 'i' -> {
                                // Drop combining dot left over from Turkish dotted I casefold.
                            }
                            else -> sb.append(lc)
                        }
                    }
                }
            }
        }
        return collapseSpaces(sb.toString())
    }

    fun normalizeArtistMatchKey(raw: String): String {
        val cleaned = cleanArtistDisplay(raw)
        val uni = normalizeUnicodeKey(cleaned)
        val sb = StringBuilder(uni.length)
        for (ch in uni) {
            when (ch) {
                '\u2018', '\u2019', '\u201B', '\u02BC', '\u2032', '`', '´' -> sb.append('\'')
                '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> sb.append('-')
                else -> sb.append(ch)
            }
        }
        val trimmed = sb.toString().trim(':', '-', '\'', '"', ' ')
        return collapseSpaces(trimmed)
    }

    fun primaryArtistHead(raw: String): String {
        val cleaned = cleanArtistDisplay(raw)
        val lower = cleaned.lowercase()
        var cut = cleaned.length
        for (marker in FEAT_CUT_MARKERS) {
            val idx = lower.indexOf(marker)
            if (idx in 1 until cut) {
                cut = idx
            }
        }
        val head = cleaned.substring(0, cut).trim().trimEnd(',').trim()
        return head.ifEmpty { cleaned }
    }

    fun lookupCandidates(raw: String): List<String> {
        val primary = normalizeArtistMatchKey(raw)
        if (primary.isEmpty()) return emptyList()
        val out = ArrayList<String>(4)
        out.add(primary)

        val head = normalizeArtistMatchKey(primaryArtistHead(raw))
        if (head.isNotEmpty() && head !in out) {
            out.add(head)
        }
        if (" & " in primary) {
            out.add(primary.replace(" & ", " and "))
            if (hasCyrillic(primary)) {
                out.add(primary.replace(" & ", " и "))
            }
        } else if (" and " in primary) {
            out.add(primary.replace(" and ", " & "))
        } else if (" и " in primary && hasCyrillic(primary)) {
            out.add(primary.replace(" и ", " & "))
        }
        if (primary.startsWith("the ") && primary.length > 6) {
            val stripped = primary.substring(4)
            if (stripped !in out) out.add(stripped)
        }
        return out
    }

    private fun hasCyrillic(text: String): Boolean {
        for (ch in text) {
            if (ch in '\u0400'..'\u04FF') return true
        }
        return false
    }
}
