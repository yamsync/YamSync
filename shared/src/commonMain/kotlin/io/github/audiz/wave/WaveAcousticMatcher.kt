package io.github.audiz.wave

import io.github.audiz.dsp.TrackAudioFeatures
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.wave.microai.MicroAiRankingContext
import kotlin.math.abs

internal data class AcousticAnchorTarget(
    val energy: Float,
    val crestDb: Float,
    val bassRatio: Float,
    val phaseScale: Float,
)

internal object WaveAcousticMatcher {
    fun buildAcousticTarget(
        sessionMood: OurWaveSessionSnapshot,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
        sceneArtistKeys: Set<String> = emptySet(),
    ): AcousticAnchorTarget? {
        if (audioFeaturesByTaste.isEmpty() || sessionMood.positiveAnchors.isEmpty()) return null
        val phaseScale = when (sessionMood.phase) {
            WaveMoodPhase.LOCKED -> 1.0f
            WaveMoodPhase.SHIFTING -> 0.5f
            WaveMoodPhase.EXPLORING -> return null
        }
        var sumW = 0f
        var sumEnergy = 0f
        var sumCrest = 0f
        var sumBass = 0f
        sessionMood.positiveAnchors.forEachIndexed { idx, anchor ->
            val feat = findAudioFeatures(WaveTrackQualityFilter.trackTasteKeys(anchor), audioFeaturesByTaste)
                ?: return@forEachIndexed
            val w = 1f / (idx + 1).toFloat()
            sumW += w
            sumEnergy += feat.energy * w
            sumCrest += feat.crestDb * w
            sumBass += feat.bassRatio * w
        }
        // Fallback to the active scene's acoustic centroid when exact anchor tracks have not been analyzed yet.
        if (sumW <= 0f) {
            val fallbackArtists = HashSet<String>(sceneArtistKeys.size + sessionMood.positiveAnchors.size)
            fallbackArtists.addAll(sceneArtistKeys)
            for (anchor in sessionMood.positiveAnchors) {
                normalizeTrackTastePart(anchor.artists.firstOrNull()?.name.orEmpty())
                    .takeIf { it.isNotEmpty() }
                    ?.let(fallbackArtists::add)
            }
            if (fallbackArtists.isNotEmpty()) {
                for ((tasteKey, feat) in audioFeaturesByTaste) {
                    val artistPart = tasteKey.substringBefore("::")
                    if (artistPart in fallbackArtists) {
                        val w = (feat.analyzedSeconds / 120f).coerceIn(0.35f, 1.5f)
                        sumW += w
                        sumEnergy += feat.energy * w
                        sumCrest += feat.crestDb * w
                        sumBass += feat.bassRatio * w
                    }
                }
            }
        }
        if (sumW <= 0f) return null
        return AcousticAnchorTarget(
            energy = sumEnergy / sumW,
            crestDb = sumCrest / sumW,
            bassRatio = sumBass / sumW,
            phaseScale = phaseScale,
        )
    }

    fun collectSceneAcousticArtistKeys(context: MicroAiRankingContext): Set<String> {
        val map = context.map ?: return emptySet()
        val anchorSlots = context.positiveAnchorSlots
        if (anchorSlots.isEmpty() || context.clusters.clusters.isEmpty()) return emptySet()
        var bestCluster = context.clusters.clusters.firstOrNull()
        var bestSim = -1f
        for (cluster in context.clusters.clusters) {
            for (aSlot in anchorSlots) {
                val sim = map.localSimilarityToAnchor(aSlot, cluster.medoidSlot)
                if (sim > bestSim) {
                    bestSim = sim
                    bestCluster = cluster
                }
            }
        }
        if (bestCluster == null || bestSim < 0.25f) return emptySet()
        val keys = HashSet<String>(bestCluster.anchorSlots.size + 2)
        normalizeTrackTastePart(map.displayName(bestCluster.medoidSlot)).takeIf { it.isNotEmpty() }?.let(keys::add)
        for (slot in bestCluster.anchorSlots) {
            if (slot in 0 until map.artistCount) {
                normalizeTrackTastePart(map.displayName(slot)).takeIf { it.isNotEmpty() }?.let(keys::add)
            }
        }
        return keys
    }

    fun scoreAcousticAlignment(
        tasteKeys: List<String>,
        target: AcousticAnchorTarget,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): Float = scoreAcousticAlignmentOrNull(tasteKeys, target, audioFeaturesByTaste) ?: 0f

    fun scoreAcousticAlignmentOrNull(
        tasteKeys: List<String>,
        target: AcousticAnchorTarget,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): Float? {
        val feat = findAudioFeatures(tasteKeys, audioFeaturesByTaste) ?: return null
        val energyDiff = abs(feat.energy - target.energy)
        val crestDiff = (abs(feat.crestDb - target.crestDb) / 14f).coerceIn(0f, 1f)
        val bassDiff = abs(feat.bassRatio - target.bassRatio)
        val mismatch = 0.55f * energyDiff + 0.30f * crestDiff + 0.15f * bassDiff
        return (((0.35f - mismatch) * 0.90f).coerceIn(-0.25f, 0.25f)) * target.phaseScale
    }

    private fun findAudioFeatures(
        tasteKeys: List<String>,
        audioFeaturesByTaste: Map<String, TrackAudioFeatures>,
    ): TrackAudioFeatures? {
        for (key in tasteKeys) {
            audioFeaturesByTaste[key]?.let { return it }
        }
        return null
    }
}
