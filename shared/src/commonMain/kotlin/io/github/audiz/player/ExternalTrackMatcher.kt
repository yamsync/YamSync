package io.github.audiz.player

import kotlin.math.abs

private val MATCH_BRACKETS_REGEX = Regex("""[\(\[\{][^)\]\}]*[\)\]\}]""")
private val MATCH_NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
private val MATCH_WS_REGEX = Regex("""\s+""")

internal fun stripTrackTitleParentheticals(title: String): String =
    title.replace(MATCH_BRACKETS_REGEX, " ").replace(MATCH_WS_REGEX, " ").trim()
private val MATCH_STOP_WORDS = setOf(
    "the", "a", "an", "and", "of", "in", "on", "to", "for", "with", "feat", "ft", "by",
    "official", "audio", "video", "lyrics", "lyric", "hd", "hq", "4k", "music", "mv",
    "и", "в", "на", "с", "для", "от", "из", "клип", "официальное", "видео", "аудио",
)
private val MIX_KEYWORDS = setOf("mix", "set", "dj", "mashup", "megamix", "podcast", "concert", "compilation", "album")

internal fun <T> selectBestExternalTrackMatch(
    candidates: List<T>,
    targetArtist: String,
    targetTitle: String,
    targetDurationMs: Long,
    titleOf: (T) -> String,
    artistsOf: (T) -> List<String>,
    durationOf: (T) -> Long,
): T? {
    if (candidates.isEmpty()) return null

    val normTargetTitle = normalizeForMatch(targetTitle)
    val baseTargetTitle = normalizeForMatch(targetTitle.replace(MATCH_BRACKETS_REGEX, " "))
        .ifBlank { normTargetTitle }
    val targetTitleTokens = tokenizeForMatch(baseTargetTitle)
    if (targetTitleTokens.isEmpty() && normTargetTitle.isBlank()) return null

    val primaryTargetArtist = targetArtist.substringBefore(",").substringBefore("&").trim()
    val normTargetArtist = normalizeForMatch(primaryTargetArtist)
    val targetArtistTokens = tokenizeForMatch(primaryTargetArtist)
    val targetExpectsMix = tokenizeForMatch(normTargetTitle).any { it in MIX_KEYWORDS }

    var bestCandidate: T? = null
    var bestScore = Int.MIN_VALUE

    for (candidate in candidates) {
        val rawTitle = titleOf(candidate).trim()
        if (rawTitle.isBlank() || rawTitle.endsWith("(превью)", ignoreCase = true)) continue

        val candidateDurationMs = durationOf(candidate)
        val normTitle = normalizeForMatch(rawTitle)
        val baseTitle = normalizeForMatch(rawTitle.replace(MATCH_BRACKETS_REGEX, " "))
            .ifBlank { normTitle }
        val candidateArtists = artistsOf(candidate).map { it.trim() }.filter { it.isNotEmpty() }
        val normArtistsCombined = normalizeForMatch(candidateArtists.joinToString(" "))
        val combinedText = "$normArtistsCombined $normTitle"
        val combinedTokens = tokenizeForMatch(combinedText)

        if (!isDurationCompatible(targetDurationMs, candidateDurationMs, targetExpectsMix)) {
            continue
        }

        val titleMatched = if (targetTitleTokens.isNotEmpty()) {
            targetTitleTokens.all { it in combinedTokens } ||
                baseTitle == baseTargetTitle ||
                (baseTargetTitle.length >= 4 && baseTargetTitle in baseTitle)
        } else {
            normTitle == normTargetTitle
        }
        if (!titleMatched) continue

        val artistMatched = if (targetArtistTokens.isEmpty()) {
            true
        } else {
            (normTargetArtist.length >= 3 && normTargetArtist in combinedText) ||
                targetArtistTokens.any { it in combinedTokens }
        }
        if (!artistMatched) continue

        var score = 0
        if (normTitle == normTargetTitle) score += 120
        else if (baseTitle == baseTargetTitle) score += 90
        else if (baseTargetTitle.isNotEmpty() && baseTargetTitle in baseTitle) score += 50

        if (candidateArtists.any { normalizeForMatch(it) == normTargetArtist }) score += 80
        else if (normTargetArtist.isNotEmpty() && normTargetArtist in normArtistsCombined) score += 50
        else score += 20

        if (targetDurationMs > 0L && candidateDurationMs > 0L) {
            val diffMs = abs(candidateDurationMs - targetDurationMs)
            score += when {
                diffMs <= 3_000L -> 50
                diffMs <= 10_000L -> 35
                diffMs <= 25_000L -> 15
                else -> 0
            }
        }
        // Небольшой штраф за слишком длинные лишние подписи (например, ремиксы/перезаливы с мусором).
        score -= (normTitle.length - normTargetTitle.length).coerceIn(0, 40)

        if (score > bestScore) {
            bestScore = score
            bestCandidate = candidate
        }
    }

    return bestCandidate
}

private fun isDurationCompatible(
    targetDurationMs: Long,
    candidateDurationMs: Long,
    targetExpectsMix: Boolean,
): Boolean {
    if (candidateDurationMs <= 0L) return true
    if (targetDurationMs > 0L) {
        val toleranceMs = maxOf(25_000L, (targetDurationMs * 0.35).toLong())
        return abs(candidateDurationMs - targetDurationMs) <= toleranceMs
    }
    if (!targetExpectsMix && candidateDurationMs > 12L * 60_000L) {
        return false
    }
    return true
}

private fun normalizeForMatch(value: String): String =
    value.lowercase()
        .replace('ё', 'е')
        .replace(MATCH_NON_ALNUM_REGEX, " ")
        .trim()

private fun tokenizeForMatch(value: String): Set<String> {
    val norm = normalizeForMatch(value)
    if (norm.isEmpty()) return emptySet()
    val all = norm.split(' ').filter { it.isNotBlank() }
    val filtered = all.filter { it.length >= 2 && it !in MATCH_STOP_WORDS }
    return (if (filtered.isNotEmpty()) filtered else all).toSet()
}
