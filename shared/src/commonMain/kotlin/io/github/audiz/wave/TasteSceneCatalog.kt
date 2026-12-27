package io.github.audiz.wave

import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.LocalTimeContext
import io.github.audiz.wave.microai.MicroAiCrdt
import io.github.audiz.wave.microai.TasteCluster
import io.github.audiz.wave.microai.TasteClusterSnapshot
import kotlin.math.roundToInt

enum class TasteSceneKind {
    TASTE_SCENE,
    LIBRARY_ONLY,
    LIBRARY_PLUS_ONE,
}

data class TasteSceneWave(
    val id: String,
    val title: String,
    val subtitle: String,
    val seed: String,
    val familyId: Int,
    val medoidSlot: Int,
    val anchorArtistNames: List<String>,
    val timeMatchBoost: Float = 0f,
    val kind: TasteSceneKind = TasteSceneKind.TASTE_SCENE,
)

internal object TasteSceneCatalog {
    private const val MIN_CLUSTER_WEIGHT = 1.0f
    private const val MAX_SCENE_PAIR_COSINE = 0.72f
    private const val UNIFORM_HOUR_SHARE = 1f / MicroAiCrdt.HOUR_HIST_BUCKETS.toFloat()

    fun buildLibraryVibes(hasLibraryTracks: Boolean): List<TasteSceneWave> {
        if (!hasLibraryTracks) return emptyList()
        return listOf(
            TasteSceneWave(
                id = "library_only",
                title = "Только моё",
                subtitle = "Любимые, плейлисты и диск",
                seed = OurWaveSeeds.LIBRARY,
                familyId = 0,
                medoidSlot = -1,
                anchorArtistNames = emptyList(),
                kind = TasteSceneKind.LIBRARY_ONLY,
            ),
            TasteSceneWave(
                id = "library_plus_one",
                title = "Моё +1",
                subtitle = "Моя музыка и близкие треки",
                seed = OurWaveSeeds.LIBRARY_PLUS_ONE,
                familyId = 0,
                medoidSlot = -1,
                anchorArtistNames = emptyList(),
                kind = TasteSceneKind.LIBRARY_PLUS_ONE,
            ),
        )
    }

    fun buildDailyScenes(
        map: ArtistVectorMap,
        clusters: TasteClusterSnapshot,
        timeContext: LocalTimeContext,
        limit: Int = 4,
    ): List<TasteSceneWave> {
        if (limit <= 0 || clusters.clusters.isEmpty() || map.artistCount == 0) return emptyList()

        val timeBucket = ((if (timeContext.isWeekend) 4 else 0) + timeContext.dayBucket.coerceIn(0, 3))
            .coerceIn(0, MicroAiCrdt.HOUR_HIST_BUCKETS - 1)

        data class RankedCluster(
            val cluster: TasteCluster,
            val familyId: Int,
            val rankScore: Float,
            val timeBoost: Float,
        )

        val candidates = clusters.clusters.mapNotNull { cluster ->
            val medoid = cluster.medoidSlot
            if (medoid !in 0 until map.artistCount || cluster.weight < MIN_CLUSTER_WEIGHT) return@mapNotNull null
            val familyId = cluster.familyId.takeIf { it > 0 } ?: map.familyId(medoid)
            val timeShare = cluster.hourHist.getOrNull(timeBucket) ?: UNIFORM_HOUR_SHARE
            val timeBoost = ((timeShare - UNIFORM_HOUR_SHARE) * 3.0f).coerceIn(0f, 0.75f)
            val prefFactor = 0.65f + 0.55f * cluster.meanPreference.coerceIn(0.1f, 1f)
            val rankScore = cluster.weight * prefFactor * (1f + timeBoost)
            RankedCluster(cluster, familyId, rankScore, timeBoost)
        }.sortedByDescending { it.rankScore }

        if (candidates.isEmpty()) return emptyList()

        val picked = ArrayList<RankedCluster>(limit)
        val usedFamilies = HashSet<Int>(limit * 2)

        fun isDistinctFromPicked(slot: Int): Boolean =
            picked.none { existing ->
                existing.cluster.medoidSlot == slot ||
                    map.cosine(existing.cluster.medoidSlot, slot) >= MAX_SCENE_PAIR_COSINE
            }

        // First pass: cover distinct macro-families first so cards represent genuinely different moods.
        for (cand in candidates) {
            if (picked.size >= limit) break
            if (!isDistinctFromPicked(cand.cluster.medoidSlot)) continue
            if (cand.familyId > 0 && !usedFamilies.add(cand.familyId)) continue
            picked.add(cand)
        }
        // Second pass: fill remaining slots with distant sub-scenes if user has fewer distinct families.
        if (picked.size < limit) {
            for (cand in candidates) {
                if (picked.size >= limit) break
                if (cand in picked) continue
                if (!isDistinctFromPicked(cand.cluster.medoidSlot)) continue
                picked.add(cand)
            }
        }

        val usedTitles = HashSet<String>(picked.size * 2)
        return picked.map { entry ->
            val cluster = entry.cluster
            val anchorNames = resolveAnchorArtistNames(map, cluster)
            val medianYear = resolveClusterMedianYear(map, cluster)
            val rawTitle = formatSceneTitle(
                familyId = entry.familyId,
                medianYear = medianYear,
                dayBucket = timeContext.dayBucket,
                timeBoost = entry.timeBoost,
                leadArtist = anchorNames.firstOrNull().orEmpty(),
            )
            val uniqueTitle = if (usedTitles.add(rawTitle.lowercase())) {
                rawTitle
            } else {
                val lead = anchorNames.firstOrNull().orEmpty()
                if (lead.isNotEmpty()) "$lead и близкие" else rawTitle
            }
            TasteSceneWave(
                id = "scene_${cluster.medoidSlot}",
                title = uniqueTitle,
                subtitle = anchorNames.take(3).joinToString(", "),
                seed = OurWaveSeeds.sceneSeed(cluster.medoidSlot),
                familyId = entry.familyId,
                medoidSlot = cluster.medoidSlot,
                anchorArtistNames = anchorNames,
                timeMatchBoost = (entry.timeBoost * 100f).roundToInt() / 100f,
            )
        }
    }

    private fun resolveAnchorArtistNames(map: ArtistVectorMap, cluster: TasteCluster): List<String> {
        val names = ArrayList<String>(4)
        val seen = HashSet<String>(6)
        fun addSlot(slot: Int) {
            if (slot !in 0 until map.artistCount) return
            val name = map.displayName(slot).trim()
            if (name.isNotEmpty() && seen.add(name.lowercase())) {
                names.add(name)
            }
        }
        addSlot(cluster.medoidSlot)
        for (slot in cluster.anchorSlots) {
            if (names.size >= 4) break
            addSlot(slot)
        }
        return names
    }

    private fun resolveClusterMedianYear(map: ArtistVectorMap, cluster: TasteCluster): Int? {
        val years = ArrayList<Int>(cluster.anchorSlots.size + 1)
        val medoidYear = map.canonicalYear(cluster.medoidSlot)
        if (medoidYear in 1950..2035) years.add(medoidYear)
        for (slot in cluster.anchorSlots) {
            if (slot in 0 until map.artistCount) {
                val yr = map.canonicalYear(slot)
                if (yr in 1950..2035) years.add(yr)
            }
        }
        if (years.isEmpty()) return null
        years.sort()
        return years[years.size / 2]
    }

    private fun formatSceneTitle(
        familyId: Int,
        medianYear: Int?,
        dayBucket: Int,
        timeBoost: Float,
        leadArtist: String,
    ): String {
        val isNightOrEvening = dayBucket == 0 || dayBucket == 3
        val isClassicEra = medianYear != null && medianYear in 1975..1999
        return when (familyId) {
            1 -> when {
                isNightOrEvening && timeBoost >= 0.16f -> "Ночная электроника"
                isClassicEra -> "Синт и электроника"
                else -> "Электронная сцена"
            }
            2 -> if (isClassicEra) "Поп-хиты 80–90-х" else "Поп-волна"
            3 -> "Хип-хоп и рэп"
            4 -> when {
                isClassicEra -> "Рок 80–90-х"
                medianYear != null && medianYear >= 2000 -> "Альтернативный рок"
                else -> "Рок-сцена"
            }
            5 -> "Метал и готика"
            6 -> "Неоклассика и фолк"
            7 -> if (isNightOrEvening && timeBoost >= 0.16f) "Спокойный вечер" else "Эмбиент и нью-эйдж"
            8 -> "Джаз и блюз"
            9 -> "Латина и регги"
            10 -> "Кантри и акустика"
            12 -> "Саундтреки"
            else -> if (leadArtist.isNotEmpty()) "$leadArtist и близкие" else "Волна дня"
        }
    }
}
