package io.github.audiz.wave.microai

import kotlin.random.Random

internal enum class WaveRankerExperimentMode {
    BASELINE_ONLY,
    VECTOR32D_ONLY,
    TEAM_DRAFT_INTERLEAVING,
}

internal data class InterleavedPick<T>(
    val item: T,
    val team: String,
    val rankA: Int,
    val rankB: Int,
)

/**
 * Unbiased Team-Draft Interleaving (Radlinski et al., CIKM 2008) with symmetric adjacent-artist
 * spacing protection for comparing two rankers on one identical candidate pool.
 */
internal object TeamDraftInterleaver {
    const val TEAM_A_BASELINE = "A"
    const val TEAM_B_VECTOR32D = "B"

    fun <T> interleave(
        listA: List<T>,
        listB: List<T>,
        limit: Int,
        idOf: (T) -> String,
        artistKeyOf: (T) -> String = { "" },
        allowAdjacentSameArtist: Boolean = false,
        random: Random = Random.Default,
    ): List<InterleavedPick<T>> {
        if (limit <= 0 || (listA.isEmpty() && listB.isEmpty())) return emptyList()

        val rankAById = HashMap<String, Int>(listA.size * 2)
        listA.forEachIndexed { idx, item ->
            val key = idOf(item)
            if (key !in rankAById) rankAById[key] = idx
        }
        val rankBById = HashMap<String, Int>(listB.size * 2)
        listB.forEachIndexed { idx, item ->
            val key = idOf(item)
            if (key !in rankBById) rankBById[key] = idx
        }

        val pickedIds = HashSet<String>(limit * 2)
        val result = ArrayList<InterleavedPick<T>>(limit)
        var lastArtist = ""

        fun draftNext(source: List<T>, team: String): Boolean {
            var fallbackIdx = -1
            var chosenIdx = -1
            for (i in source.indices) {
                val item = source[i]
                val id = idOf(item)
                if (id in pickedIds) continue
                if (fallbackIdx < 0) fallbackIdx = i
                val artist = artistKeyOf(item)
                val adjacentSame = !allowAdjacentSameArtist &&
                    lastArtist.isNotEmpty() &&
                    artist.isNotEmpty() &&
                    artist == lastArtist
                if (!adjacentSame) {
                    chosenIdx = i
                    break
                }
            }
            val finalIdx = if (chosenIdx >= 0) chosenIdx else fallbackIdx
            if (finalIdx < 0) return false
            val item = source[finalIdx]
            val id = idOf(item)
            pickedIds.add(id)
            lastArtist = artistKeyOf(item)
            result.add(
                InterleavedPick(
                    item = item,
                    team = team,
                    rankA = rankAById[id] ?: -1,
                    rankB = rankBById[id] ?: -1,
                )
            )
            return true
        }

        while (result.size < limit) {
            val aFirst = random.nextBoolean()
            val firstTeam = if (aFirst) TEAM_A_BASELINE else TEAM_B_VECTOR32D
            val secondTeam = if (aFirst) TEAM_B_VECTOR32D else TEAM_A_BASELINE
            val firstList = if (aFirst) listA else listB
            val secondList = if (aFirst) listB else listA

            val pickedFirst = draftNext(firstList, firstTeam)
            val pickedSecond = if (result.size < limit) draftNext(secondList, secondTeam) else false
            if (!pickedFirst && !pickedSecond) break
        }
        return result
    }
}
