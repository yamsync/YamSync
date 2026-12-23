package io.github.audiz.wave.microai

import io.github.audiz.synchronized
import kotlin.math.pow

internal data class RepulsionEntry(
    val slot: Int,
    val artistKey: String,
    val strength: Float,
    val addedStep: Int,
)

internal data class RepulsionSignals(
    val twinHit: Float,       // 0f or 1f
    val subgenreRamp: Float,  // 0f..1f
)

internal class SessionRepulsionRing(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val lock = Any()
    private val entries = ArrayDeque<RepulsionEntry>(maxEntries + 1)
    private val familiarFirstSkips = HashSet<String>()
    private var stepCounter: Int = 0

    fun reset() = synchronized(lock) {
        entries.clear()
        familiarFirstSkips.clear()
        stepCounter = 0
    }

    fun onSessionStep() = synchronized(lock) {
        stepCounter++
    }

    fun recordSkip(
        artistKey: String,
        artistSlot: Int,
        artistAffinity: Float,
        explicitNotInMood: Boolean = false,
    ): Boolean = synchronized(lock) {
        val normKey = artistKey.trim().lowercase()
        if (normKey.isEmpty() && artistSlot < 0) return@synchronized false

        // Protect familiar liked artists on 1st accidental skip unless explicitly marked not-in-mood.
        if (!explicitNotInMood && artistAffinity > FAMILIAR_AFFINITY_GUARD && normKey.isNotEmpty()) {
            if (familiarFirstSkips.add(normKey)) {
                return@synchronized false
            }
        }

        stepCounter++
        entries.removeAll { (artistSlot >= 0 && it.slot == artistSlot) || (normKey.isNotEmpty() && it.artistKey == normKey) }
        if (entries.size >= maxEntries) {
            entries.removeFirst()
        }
        entries.addLast(
            RepulsionEntry(
                slot = artistSlot,
                artistKey = normKey,
                strength = if (explicitNotInMood) 1.0f else 0.85f,
                addedStep = stepCounter,
            )
        )
        true
    }

    fun snapshot(): Pair<List<RepulsionEntry>, Int> = synchronized(lock) {
        entries.toList() to stepCounter
    }

    fun evaluate(
        map: ArtistVectorMap?,
        candSlots: TrackSlotMatch?,
        candArtistKey: String,
    ): RepulsionSignals {
        val (snap, currentStep) = snapshot()
        if (snap.isEmpty()) return RepulsionSignals(0f, 0f)
        val normCand = candArtistKey.trim().lowercase()
        var twinHit = 0f
        var maxSubgenre = 0f

        for (entry in snap) {
            val age = (currentStep - entry.addedStep).coerceAtLeast(0)
            val decay = DECAY_BASE.pow(age) * entry.strength
            if (decay < 0.05f) continue

            val sim = when {
                normCand.isNotEmpty() && normCand == entry.artistKey -> 1.0f
                map != null && candSlots != null && entry.slot >= 0 -> map.trackToAnchorLocalSimilarity(candSlots, entry.slot)
                else -> 0f
            }
            if (sim >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) {
                twinHit = 1f
            }
            if (sim > ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) {
                val ramp = ((sim - ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) /
                    (1f - ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD)).coerceIn(0f, 1f)
                val weighted = decay * ramp
                if (weighted > maxSubgenre) maxSubgenre = weighted
            }
        }
        return RepulsionSignals(twinHit = twinHit, subgenreRamp = maxSubgenre)
    }

    fun isImmediateTwinOf(
        map: ArtistVectorMap,
        skippedSlot: Int,
        skippedArtistKey: String,
        candidateSlots: TrackSlotMatch?,
        candidateArtistKey: String,
    ): Boolean {
        val normSkip = skippedArtistKey.trim().lowercase()
        val normCand = candidateArtistKey.trim().lowercase()
        if (normSkip.isNotEmpty() && normSkip == normCand) return true
        if (skippedSlot < 0 || candidateSlots == null) return false
        return map.trackToAnchorLocalSimilarity(candidateSlots, skippedSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 12
        const val FAMILIAR_AFFINITY_GUARD: Float = 0.25f
        private const val DECAY_BASE: Float = 0.85f
    }
}
