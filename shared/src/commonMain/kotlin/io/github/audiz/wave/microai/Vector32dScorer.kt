package io.github.audiz.wave.microai

import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.OurWaveSessionSnapshot
import io.github.audiz.wave.OurWaveTasteProfile
import io.github.audiz.wave.WaveMoodPhase
import kotlin.math.abs
import kotlin.math.ln

internal data class Vector32dBreakdown(
    val anchorPos: Float = 0f,
    val tastePos: Float = 0f,
    val repulsion: Float = 0f,
    val metaAdj: Float = 0f,
    val matched: Boolean = false,
) {
    val positive: Float get() = anchorPos + tastePos
    val total: Float get() = anchorPos + tastePos + repulsion + metaAdj

    companion object {
        val ZERO = Vector32dBreakdown()
    }
}

/**
 * Precomputed per-batch anchor/taste/repulsion slots in [ArtistVectorMap].
 * All local-scale similarities are evaluated artist-to-concrete-anchor (never against a
 * cross-scene averaged centroid) to avoid density-scale collapse across disparate genres.
 */
internal class Vector32dScoringContext private constructor(
    private val map: ArtistVectorMap,
    private val positiveAnchorSlots: IntArray,
    private val softAnchorSlots: IntArray,
    private val cooledArtistSlots: IntArray,
    private val dislikedArtistSlots: IntArray,
    private val tasteSlots: IntArray,
    private val tasteNormWeights: FloatArray,
    private val dominantFamilyIds: Set<Int>,
    private val anchorYears: IntArray,
) {
    fun score(
        track: FullTrackInfo,
        primaryArtistKey: String,
        rawArtistScore: Float,
        mode: OurWaveMode,
        phase: WaveMoodPhase,
    ): Vector32dBreakdown {
        val fallbackName = track.artists.firstOrNull()?.name ?: primaryArtistKey
        val candSlots = map.resolveTrackSlots(track.artists, fallbackName) ?: return Vector32dBreakdown.ZERO
        val candPrimary = candSlots.primarySlot
        val isOffline = mode == OurWaveMode.OFFLINE

        var maxPosSim = 0f
        for (anchorSlot in positiveAnchorSlots) {
            val sim = map.trackToAnchorLocalSimilarity(candSlots, anchorSlot)
            if (sim > maxPosSim) maxPosSim = sim
        }

        var maxSoftSim = 0f
        for (softSlot in softAnchorSlots) {
            val sim = map.trackToAnchorLocalSimilarity(candSlots, softSlot)
            if (sim > maxSoftSim) maxSoftSim = sim
        }

        val anchorRamp = rampAbove(maxPosSim, ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD)
        val softRamp = rampAbove(maxSoftSim, ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD)
        val anchorWeight = when {
            mode == OurWaveMode.TRACK -> 2.60f
            mode == OurWaveMode.AI_PROMPT -> 2.10f
            phase == WaveMoodPhase.LOCKED -> if (isOffline) 2.50f else 2.15f
            else -> if (isOffline) 0.85f else 0.65f
        }
        val softWeight = if (isOffline) 0.95f else 0.70f
        val anchorPos = anchorRamp * anchorWeight + softRamp * softWeight

        var bestTasteSim = 0f
        for (i in tasteSlots.indices) {
            val sim = map.trackToAnchorLocalSimilarity(candSlots, tasteSlots[i])
            val weighted = rampAbove(sim, ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) * tasteNormWeights[i]
            if (weighted > bestTasteSim) bestTasteSim = weighted
        }
        val tastePos = when {
            mode == OurWaveMode.DISCOVER -> {
                if (rawArtistScore <= 0f) bestTasteSim * 1.15f else 0f
            }
            mode == OurWaveMode.TRACK -> bestTasteSim * 0.25f
            phase == WaveMoodPhase.LOCKED -> bestTasteSim * 0.30f
            else -> bestTasteSim * (if (isOffline) 1.40f else 1.25f)
        }

        var maxCooledSim = 0f
        for (cooledSlot in cooledArtistSlots) {
            val sim = map.trackToAnchorLocalSimilarity(candSlots, cooledSlot)
            if (sim > maxCooledSim) maxCooledSim = sim
        }

        var repulsion = 0f
        if (maxCooledSim >= ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) {
            // Protect tracks that are direct twins of a currently locked positive anchor from one noisy skip.
            val anchorShield = if (maxPosSim >= 0.45f) 0.45f else 1.0f
            val subgenreRange = (ArtistVectorMap.LOCAL_TWIN_THRESHOLD - ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD)
                .coerceAtLeast(0.05f)
            val rawRep = if (maxCooledSim >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) {
                val extra = ((maxCooledSim - ArtistVectorMap.LOCAL_TWIN_THRESHOLD) /
                    (1f - ArtistVectorMap.LOCAL_TWIN_THRESHOLD)).coerceIn(0f, 1f)
                -(2.35f + 0.55f * extra)
            } else {
                val frac = ((maxCooledSim - ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD) / subgenreRange).coerceIn(0f, 1f)
                -1.35f * frac
            }
            repulsion += rawRep * anchorShield
        }

        if (dislikedArtistSlots.isNotEmpty() && maxPosSim < 0.45f) {
            var maxDislikedSim = 0f
            for (dislikedSlot in dislikedArtistSlots) {
                val sim = map.trackToAnchorLocalSimilarity(candSlots, dislikedSlot)
                if (sim > maxDislikedSim) maxDislikedSim = sim
            }
            if (maxDislikedSim >= ArtistVectorMap.LOCAL_TWIN_THRESHOLD) {
                repulsion -= 1.65f * rampAbove(maxDislikedSim, ArtistVectorMap.LOCAL_SUBGENRE_THRESHOLD)
            }
        }

        var metaAdj = 0f
        if (phase == WaveMoodPhase.LOCKED) {
            val candFamily = map.familyId(candPrimary)
            val familyCompatible = candFamily == 0 ||
                dominantFamilyIds.isEmpty() ||
                candFamily in dominantFamilyIds ||
                maxPosSim >= 0.25f
            if (candFamily > 0 && dominantFamilyIds.isNotEmpty()) {
                if (candFamily in dominantFamilyIds) {
                    metaAdj += if (isOffline) 0.70f else 0.45f
                } else if (maxPosSim < 0.30f) {
                    metaAdj -= if (isOffline) 0.65f else 0.50f
                }
            }
            val candYear = track.albums.firstOrNull()?.year?.takeIf { it in 1900..2150 }
                ?: map.canonicalYear(candPrimary).takeIf { it > 0 }
                ?: 0
            if (familyCompatible && candYear > 0 && anchorYears.isNotEmpty()) {
                var minDiff = Int.MAX_VALUE
                for (ay in anchorYears) {
                    val d = abs(candYear - ay)
                    if (d < minDiff) minDiff = d
                }
                val eraProx = (1f - minDiff / 15f).coerceIn(0f, 1f)
                if (eraProx > 0f) {
                    metaAdj += eraProx * (if (isOffline) 0.50f else 0.35f)
                }
            }
        }

        return Vector32dBreakdown(
            anchorPos = anchorPos,
            tastePos = tastePos,
            repulsion = repulsion,
            metaAdj = metaAdj,
            matched = true,
        )
    }

    private fun rampAbove(value: Float, threshold: Float): Float {
        if (value <= threshold) return 0f
        val denom = (1f - threshold).coerceAtLeast(1e-4f)
        return ((value - threshold) / denom).coerceIn(0f, 1f)
    }

    companion object {
        private const val MAX_TASTE_ANCHORS = 30
        private const val MAX_DISLIKED_ANCHORS = 40

        fun build(
            map: ArtistVectorMap,
            profile: OurWaveTasteProfile,
            sessionMood: OurWaveSessionSnapshot,
        ): Vector32dScoringContext {
            val posSlots = LinkedHashSet<Int>()
            val dominantFamilies = HashSet<Int>()
            val years = ArrayList<Int>(sessionMood.positiveAnchors.size + sessionMood.lockedYears.size)
            for (y in sessionMood.lockedYears) {
                if (y in 1900..2150) years.add(y)
            }
            val (soloAnchors, collabAnchors) = sessionMood.positiveAnchors.partition { it.artists.size <= 1 }
            for (anchor in soloAnchors + collabAnchors) {
                val slot = map.resolveAnchorSlotForSession(
                    artists = anchor.artists,
                    fallbackArtistName = anchor.artists.firstOrNull()?.name.orEmpty(),
                    referenceFamilies = dominantFamilies,
                )
                if (slot < 0) continue
                posSlots.add(slot)
                val fam = map.familyId(slot)
                if (fam > 0) dominantFamilies.add(fam)
                val yr = anchor.albums.firstOrNull()?.year?.takeIf { it in 1900..2150 }
                    ?: map.canonicalYear(slot).takeIf { it > 0 }
                if (yr != null) years.add(yr)
            }

            val softSlots = LinkedHashSet<Int>()
            for (anchor in sessionMood.softAttentionAnchors) {
                val slots = map.resolveTrackSlots(anchor.artists, anchor.artists.firstOrNull()?.name.orEmpty())
                    ?: continue
                if (slots.primarySlot !in posSlots) {
                    softSlots.add(slots.primarySlot)
                }
            }

            val cooledSlots = LinkedHashSet<Int>()
            for (cooledName in sessionMood.cooledArtists) {
                val slot = map.findSlotByName(cooledName)
                if (slot >= 0) cooledSlots.add(slot)
            }

            val dislikedSlots = LinkedHashSet<Int>()
            for (artist in profile.highSkipArtists) {
                if (dislikedSlots.size >= MAX_DISLIKED_ANCHORS) break
                val slot = map.findSlotByName(artist)
                if (slot >= 0) dislikedSlots.add(slot)
            }
            if (dislikedSlots.size < MAX_DISLIKED_ANCHORS) {
                val negArtists = profile.artistWeights.entries
                    .filter { it.value <= -0.8f }
                    .sortedBy { it.value }
                for ((artist, _) in negArtists) {
                    if (dislikedSlots.size >= MAX_DISLIKED_ANCHORS) break
                    val slot = map.findSlotByName(artist)
                    if (slot >= 0) dislikedSlots.add(slot)
                }
            }

            val topTaste = profile.artistWeights.entries
                .filter { it.value > 0.2f && normalizeTrackTastePart(it.key) !in sessionMood.cooledArtists }
                .sortedByDescending { it.value }
            val tasteSlotList = ArrayList<Int>(MAX_TASTE_ANCHORS)
            val tasteWeightList = ArrayList<Float>(MAX_TASTE_ANCHORS)
            val seenTasteSlots = HashSet<Int>(MAX_TASTE_ANCHORS * 2)
            for ((artist, rawW) in topTaste) {
                if (tasteSlotList.size >= MAX_TASTE_ANCHORS) break
                val slot = map.findSlotByName(artist)
                if (slot < 0 || !seenTasteSlots.add(slot)) continue
                tasteSlotList.add(slot)
                val normW = (ln(1.0 + rawW.toDouble()).toFloat() / 2.0f).coerceIn(0.25f, 1.0f)
                tasteWeightList.add(normW)
            }

            return Vector32dScoringContext(
                map = map,
                positiveAnchorSlots = posSlots.toIntArray(),
                softAnchorSlots = softSlots.toIntArray(),
                cooledArtistSlots = cooledSlots.toIntArray(),
                dislikedArtistSlots = dislikedSlots.toIntArray(),
                tasteSlots = tasteSlotList.toIntArray(),
                tasteNormWeights = tasteWeightList.toFloatArray(),
                dominantFamilyIds = dominantFamilies,
                anchorYears = years.distinct().toIntArray(),
            )
        }
    }
}
