package io.github.audiz.wave.microai

import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.OurWaveRanker
import kotlin.random.Random

internal enum class WaveHookSource(val traceKey: String) {
    LIKE("like"),
    SOFT_LIKE("soft_like"),
    PLAYLIST("playlist"),
    POPULAR_FLAGSHIP("popular_flagship"),
    ANCHOR("anchor"),
    NEIGHBOR("neighbor"),
}

internal data class HookCandidate(
    val track: FullTrackInfo,
    val source: WaveHookSource,
    val familyId: Int,
    val artistKey: String,
)

internal object ExploreHookQuotaSelector {
    private const val UNKNOWN_FAMILY_BUCKET = 0
    private val TIER_ORDER = listOf(
        WaveHookSource.LIKE,
        WaveHookSource.SOFT_LIKE,
        WaveHookSource.PLAYLIST,
        WaveHookSource.POPULAR_FLAGSHIP,
    )

    fun selectHooks(
        likes: List<FullTrackInfo>,
        softLikes: List<FullTrackInfo>,
        playlistTracks: List<FullTrackInfo>,
        popularFlagshipTracks: List<FullTrackInfo>,
        limit: Int,
        familyResolver: (FullTrackInfo) -> Int,
        cooledArtists: Set<String> = emptySet(),
        cooledFamilies: Set<Int> = emptySet(),
        excludedNormalizedIds: Set<String> = emptySet(),
        excludedTasteKeys: Set<String> = emptySet(),
        allowYandex: Boolean = true,
        allowYouTube: Boolean = true,
        isBlocked: (FullTrackInfo) -> Boolean = { false },
        random: Random = Random.Default,
    ): List<HookCandidate> {
        if (limit <= 0) return emptyList()

        fun isAllowedSourceId(id: String): Boolean {
            if (id.isBlank() || id.startsWith("liked:")) return false
            if (id.startsWith("local:")) return true
            if (id.startsWith("yt:")) return allowYouTube
            if (id.startsWith("sc:") || id.startsWith("dz:")) return false
            return allowYandex
        }

        fun prepareTier(raw: List<FullTrackInfo>, source: WaveHookSource): ArrayDeque<HookCandidate> {
            val shuffled = raw.shuffled(random)
            val queue = ArrayDeque<HookCandidate>()
            for (rawTrack in shuffled) {
                if (!isAllowedSourceId(rawTrack.id)) continue
                val backupId = rawTrack.realId
                val track = if (
                    backupId != null &&
                    !rawTrack.id.startsWith("local:") &&
                    !isAllowedSourceId(backupId)
                ) {
                    rawTrack.copy(realId = null)
                } else {
                    rawTrack
                }
                val normId = normalizeCanonicalTrackId(track.id)
                if (normId.isBlank() || normId in excludedNormalizedIds) continue
                val tasteKeys = OurWaveRanker.trackTasteKeys(track)
                if (tasteKeys.any { it in excludedTasteKeys }) continue
                val artistKey = normalizeTrackTastePart(track.artists.firstOrNull()?.name.orEmpty())
                if (artistKey.isNotEmpty() && artistKey in cooledArtists) continue
                if (MicroAiTextClassifier.isWinterHolidayTrack(track)) continue
                if (OurWaveRanker.isShortNonMusicClip(track) || OurWaveRanker.isLowQualityUpload(track)) continue
                if (source != WaveHookSource.LIKE && OurWaveRanker.isLivePerformanceTrack(track)) continue
                if (isBlocked(track)) continue
                val fam = familyResolver(track)
                if (fam > 0 && fam in cooledFamilies) continue
                queue.addLast(HookCandidate(track, source, fam, artistKey))
            }
            return queue
        }

        val pools = mapOf(
            WaveHookSource.LIKE to prepareTier(likes, WaveHookSource.LIKE),
            WaveHookSource.SOFT_LIKE to prepareTier(softLikes, WaveHookSource.SOFT_LIKE),
            WaveHookSource.PLAYLIST to prepareTier(playlistTracks, WaveHookSource.PLAYLIST),
            WaveHookSource.POPULAR_FLAGSHIP to prepareTier(popularFlagshipTracks, WaveHookSource.POPULAR_FLAGSHIP),
        )

        val picked = ArrayList<HookCandidate>(limit)
        val usedIds = HashSet<String>(limit * 2)
        val usedTasteKeys = HashSet<String>(limit * 2)
        val usedArtists = HashSet<String>(limit * 2)
        val usedFamilies = HashSet<Int>(limit * 2)

        fun pollEligible(tier: WaveHookSource, requireDistinctFamily: Boolean): HookCandidate? {
            val queue = pools[tier] ?: return null
            val skipped = ArrayList<HookCandidate>()
            var found: HookCandidate? = null
            while (queue.isNotEmpty()) {
                val cand = queue.removeFirst()
                val normId = normalizeCanonicalTrackId(cand.track.id)
                val keys = OurWaveRanker.trackTasteKeys(cand.track)
                val dupTrack = normId in usedIds || keys.any { it in usedTasteKeys }
                val dupArtist = cand.artistKey.isNotEmpty() && cand.artistKey in usedArtists
                if (dupTrack || dupArtist) continue
                // Group unknown-family (0) candidates into a single bucket so OOV likes do not sweep every distinct-family slot.
                val famBucket = if (cand.familyId > 0) cand.familyId else UNKNOWN_FAMILY_BUCKET
                if (requireDistinctFamily && famBucket in usedFamilies) {
                    skipped.add(cand)
                    continue
                }
                found = cand
                usedIds.add(normId)
                usedTasteKeys.addAll(keys)
                if (cand.artistKey.isNotEmpty()) usedArtists.add(cand.artistKey)
                usedFamilies.add(famBucket)
                break
            }
            for (i in skipped.lastIndex downTo 0) {
                queue.addFirst(skipped[i])
            }
            return found
        }

        // Keep a proven liked track first, then rotate the remaining 3 tiers randomly so popular_flagship
        // reaches front slots as often as soft_like and playlist tracks.
        val nonLikeTiers = TIER_ORDER.filter { it != WaveHookSource.LIKE }.shuffled(random)
        val tierOrder = ArrayList<WaveHookSource>(TIER_ORDER.size).apply {
            add(WaveHookSource.LIKE)
            addAll(nonLikeTiers)
        }
        var cursor = 0
        for (requireDistinctFamily in listOf(true, false)) {
            while (picked.size < limit) {
                var addedInRound = false
                for (offset in tierOrder.indices) {
                    if (picked.size >= limit) break
                    val tier = tierOrder[(cursor + offset) % tierOrder.size]
                    val next = pollEligible(tier, requireDistinctFamily)
                    if (next != null) {
                        picked.add(next)
                        cursor = (cursor + offset + 1) % tierOrder.size
                        addedInRound = true
                        break
                    }
                }
                if (!addedInRound) break
            }
        }
        return picked
    }
}
