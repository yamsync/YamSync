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
    private val familiarSkipCounts = HashMap<String, Int>()
    private var stepCounter: Int = 0

    fun reset() = synchronized(lock) {
        entries.clear()
        familiarSkipCounts.clear()
        stepCounter = 0
    }

    fun onSessionStep(positiveArtistKey: String = "") = synchronized(lock) {
        stepCounter++
        val normPos = ArtistNameNormalizer.normalizeArtistMatchKey(positiveArtistKey)
        if (normPos.isNotEmpty()) {
            familiarSkipCounts.remove(normPos)
            entries.removeAll { it.artistKey == normPos }
        }
    }

    fun recordSkip(
        artistKey: String,
        artistSlot: Int,
        artistAffinity: Float,
        explicitNotInMood: Boolean = false,
        isActiveAnchor: Boolean = false,
    ): Boolean = synchronized(lock) {
        val normKey = ArtistNameNormalizer.normalizeArtistMatchKey(artistKey)
        if (normKey.isEmpty() && artistSlot < 0) return@synchronized false

        // Protect active anchor artists on 1st-2nd track skip and familiar liked artists on 1st skip
        // unless explicitly marked not-in-mood, so skipping one track never kicks the artist out of its own wave.
        val skipGrace = when {
            explicitNotInMood || normKey.isEmpty() -> 0
            isActiveAnchor -> 2
            artistAffinity > FAMILIAR_AFFINITY_GUARD -> 1
            else -> 0
        }
        if (skipGrace > 0) {
            val count = (familiarSkipCounts[normKey] ?: 0) + 1
            familiarSkipCounts[normKey] = count
            if (count <= skipGrace) {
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

    fun activeEntriesNewestFirst(minDecay: Float = 0.10f): List<RepulsionEntry> = synchronized(lock) {
        if (entries.isEmpty()) return@synchronized emptyList()
        val out = ArrayList<RepulsionEntry>(entries.size)
        for (idx in entries.lastIndex downTo 0) {
            val entry = entries[idx]
            val age = (stepCounter - entry.addedStep).coerceAtLeast(0)
            val decay = DECAY_BASE.pow(age) * entry.strength
            if (decay >= minDecay) {
                out.add(entry)
            }
        }
        out
    }

    fun evaluate(
        map: ArtistVectorMap?,
        candSlots: TrackSlotMatch?,
        candArtistKey: String,
        candAllArtistKeys: List<String> = emptyList(),
        protectedSlots: Set<Int> = emptySet(),
        protectedArtistKeys: Set<String> = emptySet(),
    ): RepulsionSignals {
        val (snap, currentStep) = snapshot()
        if (snap.isEmpty()) return RepulsionSignals(0f, 0f)
        val normCand = ArtistNameNormalizer.normalizeArtistMatchKey(candArtistKey)
        val normExtras = if (candAllArtistKeys.size > 1) {
            candAllArtistKeys.map(ArtistNameNormalizer::normalizeArtistMatchKey).filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
        val isProtected = (candSlots != null && candSlots.primarySlot in protectedSlots) ||
            (normCand.isNotEmpty() && normCand in protectedArtistKeys)
        var twinHit = 0f
        var maxSubgenre = 0f

        for (entry in snap) {
            val age = (currentStep - entry.addedStep).coerceAtLeast(0)
            val decay = DECAY_BASE.pow(age) * entry.strength
            if (decay < 0.05f) continue

            val exactNameMatch = entry.artistKey.isNotEmpty() && (
                normCand == entry.artistKey || normExtras.any { it == entry.artistKey }
            )
            // Never let skipping a neighbor poison an active anchor or positively-rated artist via reverse vector similarity.
            if (!exactNameMatch && isProtected) continue
            val sim = when {
                exactNameMatch -> 1.0f
                map != null && candSlots != null && entry.slot >= 0 ->
                    map.trackToAnchorMaxLocalSimilarity(candSlots, entry.slot)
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
        map: ArtistVectorMap?,
        skippedSlot: Int,
        skippedArtistKey: String,
        candidateSlots: TrackSlotMatch?,
        candidateArtistKey: String,
        candidateAllArtistKeys: List<String> = emptyList(),
        protectedSlots: Set<Int> = emptySet(),
        protectedArtistKeys: Set<String> = emptySet(),
    ): Boolean {
        val normSkip = ArtistNameNormalizer.normalizeArtistMatchKey(skippedArtistKey)
        val normCand = ArtistNameNormalizer.normalizeArtistMatchKey(candidateArtistKey)
        if (normSkip.isNotEmpty()) {
            if (normSkip == normCand) return true
            if (candidateAllArtistKeys.size > 1 &&
                candidateAllArtistKeys.any { ArtistNameNormalizer.normalizeArtistMatchKey(it) == normSkip }
            ) {
                return true
            }
        }
        if ((candidateSlots != null && candidateSlots.primarySlot in protectedSlots) ||
            (normCand.isNotEmpty() && normCand in protectedArtistKeys)
        ) {
            return false
        }
        if (map == null || skippedSlot < 0 || candidateSlots == null) return false
        return map.trackToAnchorMaxLocalSimilarity(candidateSlots, skippedSlot) >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 12
        const val FAMILIAR_AFFINITY_GUARD: Float = 0.25f
        private const val DECAY_BASE: Float = 0.85f
    }
}
