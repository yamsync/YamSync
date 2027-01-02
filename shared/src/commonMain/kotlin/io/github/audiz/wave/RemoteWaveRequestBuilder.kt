package io.github.audiz.wave

import io.github.audiz.addons.AiFilterMode
import io.github.audiz.external.extractYouTubeVideoId
import io.github.audiz.external.normalizeCanonicalTrackId
import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.UserCollectionTasteBundle
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackHistoryEntry
import io.github.audiz.wave.microai.AggregatedTasteModel
import io.github.audiz.wave.microai.ArtistVectorMap
import io.github.audiz.wave.microai.DeadTrackIdsStore
import io.github.audiz.wave.microai.SessionRepulsionRing
import io.github.audiz.wave.microai.TasteClusterSnapshot
import io.github.audiz.wave.remote.ExcludeBloomEncoder
import io.github.audiz.wave.remote.RecSysWaveClient
import io.github.audiz.wave.remote.RemoteAnchorTrack
import io.github.audiz.wave.remote.RemoteNextFilters
import io.github.audiz.wave.remote.RemoteNextRequest
import io.github.audiz.wave.remote.RemotePlaybackEvent
import io.github.audiz.wave.remote.RemoteTasteArtist
import io.github.audiz.wave.remote.RemoteWaveCoordinator

internal data class RemoteSuppressionLists(
    val dislikedArtists: List<String>,
    val cooledArtists: List<String>,
)

internal class RemoteWaveRequestBuilder(
    private val deadTrackIdsStore: DeadTrackIdsStore? = null,
    private val getLoopProtectionExcludedEntries: () -> List<PlaybackHistoryEntry> = { emptyList() },
) {
    fun buildClusterAnchors(
        vectorMap: ArtistVectorMap?,
        clusters: TasteClusterSnapshot,
    ): List<RemoteTasteArtist> {
        if (vectorMap == null) return emptyList()
        return clusters.clusters.take(12).map { cl ->
            val ymAid = vectorMap.ymArtistId(cl.medoidSlot).takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
            RemoteTasteArtist(
                artist = vectorMap.displayName(cl.medoidSlot),
                yandexArtistId = ymAid,
                weight = cl.weight.coerceIn(0.5f, 10f),
            )
        }
    }

    fun buildNextRequest(
        coordinator: RemoteWaveCoordinator,
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        likes: List<LikedTrackEntry>,
        excludedNormalized: Set<String>,
        recentPastTracks: List<FullTrackInfo>,
        sessionMood: OurWaveSessionSnapshot,
        batchSize: Int,
        now: Long,
        vectorMap: ArtistVectorMap?,
        aggTaste: AggregatedTasteModel,
        tasteArtists: List<RemoteTasteArtist>,
        suppression: RemoteSuppressionLists,
        recentArtists: List<String>,
        allowedSources: List<String>,
        preferSource: String,
        aiFilterMode: AiFilterMode,
        allowedAiIds: List<Int>,
        batchId: String,
        diversityMode: WaveDiversityMode = WaveDiversityMode.AUTO,
    ): RemoteNextRequest {
        val excludeIds = excludedNormalized
            .asSequence()
            .filter { it.isNotBlank() && !it.startsWith("local:") && !it.startsWith("liked:") }
            .take(RecSysWaveClient.MAX_EXCLUDE_TRACK_IDS)
            .toList()
        val unplayableIds = deadTrackIdsStore
            ?.exportUnplayableIds(RecSysWaveClient.MAX_UNPLAYABLE_TRACK_IDS)
            .orEmpty()
            .mapNotNull { raw ->
                when {
                    raw.startsWith("yt:") -> raw
                    raw.all { it.isDigit() } && raw.isNotEmpty() -> "ym:$raw"
                    else -> null
                }
            }
        val bloomB64 = buildExcludeBloom(mode, likes, recentPastTracks, excludeIds)
        val remoteAnchor = if (mode == OurWaveMode.TRACK && anchorTrack != null) {
            val primaryArt = anchorTrack.artists.firstOrNull()
            RemoteAnchorTrack(
                trackId = normalizeCanonicalTrackId(anchorTrack.id).takeIf { it.isNotBlank() },
                yandexTrackId = RemoteWaveCoordinator.parseYandexTrackId(anchorTrack.id)
                    ?: anchorTrack.realId?.let(RemoteWaveCoordinator::parseYandexTrackId),
                ytVideoId = extractYouTubeVideoId(anchorTrack.id)
                    ?: anchorTrack.realId?.let(::extractYouTubeVideoId),
                artist = primaryArt?.name?.trim()?.takeIf { it.isNotEmpty() },
                yandexArtistId = primaryArt?.id?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt(),
                title = anchorTrack.title.trim().takeIf { it.isNotEmpty() },
            )
        } else {
            null
        }
        val effectiveEvents = syncActiveAnchorEvents(
            exportedEvents = coordinator.exportSessionEvents(now),
            sessionMood = sessionMood,
        )
        val activeFamilyId = resolveActiveSceneFamilyId(mode, anchorTrack, sessionMood, vectorMap)
        val learnedDiversityPref = aggTaste.resolvedDiversityPreference(activeFamilyId)
        val requestTemperature = when (diversityMode) {
            WaveDiversityMode.FOCUSED -> if (sessionMood.phase == WaveMoodPhase.EXPLORING) 0.35f else 0.22f
            WaveDiversityMode.WIDE -> if (sessionMood.phase == WaveMoodPhase.EXPLORING) 0.55f else 0.48f
            WaveDiversityMode.AUTO -> if (sessionMood.phase == WaveMoodPhase.EXPLORING) 0.45f else 0.30f
        }
        return RemoteNextRequest(
            sessionId = "w_${now / 3_600_000L}",
            requestId = batchId,
            clientBasisEpoch = vectorMap?.basisEpoch,
            mode = mode.name,
            anchorTrack = remoteAnchor,
            filters = RemoteNextFilters(
                diversityMode = diversityMode.key,
                diversityPref = learnedDiversityPref,
            ),
            allowedSources = allowedSources,
            preferSource = preferSource,
            aiPolicy = RemoteWaveCoordinator.aiPolicyFor(aiFilterMode),
            allowedAiArtistIds = allowedAiIds,
            temperature = requestTemperature,
            limit = maxOf(batchSize + REMOTE_ENRICH_HEADROOM, MIN_REMOTE_REQUEST_LIMIT)
                .coerceIn(1, RecSysWaveClient.MAX_NEXT_LIMIT),
            events = effectiveEvents,
            userSkipRate = aggTaste.userSkipRate,
            tasteArtists = tasteArtists,
            dislikedArtists = suppression.dislikedArtists,
            cooledArtists = suppression.cooledArtists,
            recentArtists = recentArtists,
            excludeTrackIds = excludeIds,
            excludeBloomB64 = bloomB64,
            unplayableTrackIds = unplayableIds,
            sessionPhase = sessionMood.phase.name,
            shiftRatio = sessionMood.shiftRatio,
        )
    }

    private fun buildExcludeBloom(
        mode: OurWaveMode,
        likes: List<LikedTrackEntry>,
        recentPastTracks: List<FullTrackInfo>,
        excludeIds: List<String>,
    ): String? {
        val loopExcludedEntries = getLoopProtectionExcludedEntries()
        if (mode != OurWaveMode.DISCOVER && loopExcludedEntries.isEmpty()) return null
        val bloomBytes = if (mode == OurWaveMode.DISCOVER) {
            ExcludeBloomEncoder.BYTES_64K
        } else {
            ExcludeBloomEncoder.BYTES_32K
        }
        val bloom = ExcludeBloomEncoder(byteSize = bloomBytes)
        if (mode == OurWaveMode.DISCOVER) {
            for (entry in likes.take(1_500)) {
                bloom.insertSong(entry.artist.substringBefore(","), entry.title)
                for (sid in entry.sourceIds.values) {
                    bloom.insertTrackId(sid)
                }
            }
        }
        for (entry in loopExcludedEntries) {
            bloom.insertTrackId(normalizeCanonicalTrackId(entry.trackId))
            if (entry.artist.isNotBlank() && entry.title.isNotBlank()) {
                bloom.insertSong(entry.artist.substringBefore(","), entry.title)
            }
        }
        for (past in recentPastTracks.takeLast(300)) {
            bloom.insertTrackId(normalizeCanonicalTrackId(past.id))
            bloom.insertSong(past.artists.firstOrNull()?.name.orEmpty(), past.title)
        }
        for (ex in excludeIds) {
            bloom.insertTrackId(ex)
        }
        return if (bloom.insertedKeys > 0) bloom.toBase64Url() else null
    }

    private fun resolveActiveSceneFamilyId(
        mode: OurWaveMode,
        anchorTrack: FullTrackInfo?,
        sessionMood: OurWaveSessionSnapshot,
        vectorMap: ArtistVectorMap?,
    ): Int {
        if (vectorMap == null) return 0
        val seedTrack = if (mode == OurWaveMode.TRACK && anchorTrack != null) {
            anchorTrack
        } else {
            sessionMood.positiveAnchors.firstOrNull()
        } ?: return 0
        val rawArtist = seedTrack.artists.firstOrNull()?.name.orEmpty()
        val slot = vectorMap.resolveTrackSlots(seedTrack.artists, rawArtist)?.primarySlot ?: -1
        return if (slot >= 0) vectorMap.familyId(slot) else 0
    }

    companion object {
        private const val REMOTE_ENRICH_HEADROOM = 10
        private const val MIN_REMOTE_REQUEST_LIMIT = 19
        internal const val EXPLORING_SESSION_COOLED_CAP = 28
        internal const val EXPLORING_TOTAL_COOLED_CAP = 76

        internal fun isPersistentlyRejectedArtist(
            negW: Float,
            posW: Float,
            isLikedArtist: Boolean,
        ): Boolean {
            if (isLikedArtist) {
                return negW >= 3.0f && negW > posW * 2.5f
            }
            val persistentRejection = negW >= 2.0f && negW > posW * 1.5f
            val strictZeroListenSkip = negW >= 1.5f && posW <= 0.01f
            return strictZeroListenSkip || persistentRejection
        }

        internal fun buildRemoteTasteArtists(
            profile: OurWaveTasteProfile,
            likes: List<LikedTrackEntry>,
            aggTaste: AggregatedTasteModel,
            sessionMood: OurWaveSessionSnapshot,
            vectorMap: ArtistVectorMap?,
            limit: Int,
            clusters: TasteClusterSnapshot = TasteClusterSnapshot.EMPTY,
            collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
        ): List<RemoteTasteArtist> {
            val positiveAnchorArtistKeys = extractPositiveAnchorArtistKeys(sessionMood)
            val likedArtistKeys = extractLikedArtistKeys(likes, collectionSignals.protectedArtistKeys)
            val eligible = profile.artistWeights.entries
                .asSequence()
                .filter { (normName, w) ->
                    if (normName.isBlank() || w <= 0f) return@filter false
                    if (normName in positiveAnchorArtistKeys) return@filter true
                    val at = aggTaste.artistTaste[normName] ?: return@filter true
                    !isPersistentlyRejectedArtist(at.negW, at.posW, isLikedArtist = normName in likedArtistKeys)
                }
                .sortedByDescending { it.value }
                .toList()
            if (eligible.isEmpty() || limit <= 0) return emptyList()

            fun toRemoteArtist(normName: String, rawWeight: Float): RemoteTasteArtist {
                val collectionSig = collectionSignals.artistSignalByNorm[normName]
                val slot = when {
                    vectorMap == null -> -1
                    collectionSig != null && collectionSig.yandexArtistId > 0L ->
                        vectorMap.findSlotByYmId(collectionSig.yandexArtistId).takeIf { it >= 0 }
                            ?: vectorMap.findSlotByName(normName)
                    else -> vectorMap.findSlotByName(normName)
                }
                val displayName = when {
                    slot >= 0 && vectorMap != null -> vectorMap.displayName(slot)
                    collectionSig != null && collectionSig.displayName.isNotBlank() -> collectionSig.displayName
                    else -> normName
                }
                val ymAid = when {
                    slot >= 0 && vectorMap != null ->
                        vectorMap.ymArtistId(slot).takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
                            ?: collectionSignals.yandexArtistIdByNorm[normName]
                                ?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
                    else ->
                        collectionSignals.yandexArtistIdByNorm[normName]
                            ?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
                }
                return RemoteTasteArtist(
                    artist = displayName,
                    yandexArtistId = ymAid,
                    weight = rawWeight.coerceIn(0.1f, 10f),
                )
            }

            if (eligible.size <= limit || vectorMap == null || clusters.clusters.isEmpty()) {
                return eligible.take(limit).map { (normName, w) -> toRemoteArtist(normName, w) }
            }

            val eligibleWeightByNorm = HashMap<String, Float>(eligible.size * 2)
            for ((normName, w) in eligible) eligibleWeightByNorm[normName] = w

            val selected = ArrayList<RemoteTasteArtist>(limit)
            val chosenNorms = HashSet<String>(limit * 2)

            fun tryPickNorm(normName: String): Boolean {
                if (selected.size >= limit) return false
                val w = eligibleWeightByNorm[normName] ?: return false
                if (!chosenNorms.add(normName)) return false
                selected.add(toRemoteArtist(normName, w))
                return true
            }

            // Guarantee broad scene coverage when a user has hundreds of liked artists across many clusters.
            val diversityCap = minOf(limit / 2, 24)
            val sortedClusters = clusters.clusters.sortedByDescending { it.weight }
            for (cluster in sortedClusters) {
                if (selected.size >= diversityCap) break
                var pickedInCluster = 0
                val clusterSlots = ArrayList<Int>(cluster.anchorSlots.size + 1).apply {
                    add(cluster.medoidSlot)
                    for (s in cluster.anchorSlots) {
                        if (s != cluster.medoidSlot) add(s)
                    }
                }
                for (slot in clusterSlots) {
                    if (pickedInCluster >= 2 || selected.size >= diversityCap) break
                    if (slot !in 0 until vectorMap.artistCount) continue
                    val norm = normalizeTrackTastePart(vectorMap.displayName(slot))
                    if (norm.isNotEmpty() && tryPickNorm(norm)) {
                        pickedInCluster++
                    }
                }
            }

            for ((normName, _) in eligible) {
                if (selected.size >= limit) break
                tryPickNorm(normName)
            }
            return selected
        }

        internal fun buildSuppressionLists(
            hiddenArtists: Set<String>,
            likes: List<LikedTrackEntry>,
            profile: OurWaveTasteProfile,
            aggTaste: AggregatedTasteModel,
            sessionMood: OurWaveSessionSnapshot,
            vectorMap: ArtistVectorMap?,
            repulsionRing: SessionRepulsionRing? = null,
            collectionSignals: UserCollectionTasteBundle = UserCollectionTasteBundle.EMPTY,
        ): RemoteSuppressionLists {
            val positiveAnchorArtistKeys = extractPositiveAnchorArtistKeys(sessionMood)
            val likedArtistKeys = extractLikedArtistKeys(likes, collectionSignals.protectedArtistKeys)

            val dislikedSet = LinkedHashSet<String>(RecSysWaveClient.MAX_DISLIKED_ARTISTS)
            val dislikedLower = HashSet<String>(RecSysWaveClient.MAX_DISLIKED_ARTISTS * 2)
            fun addDislikedArtist(rawName: String, allowProtected: Boolean = false) {
                val trimmed = rawName.trim()
                if (trimmed.isEmpty() || dislikedSet.size >= RecSysWaveClient.MAX_DISLIKED_ARTISTS) return
                val norm = normalizeTrackTastePart(trimmed)
                if (!allowProtected && norm in positiveAnchorArtistKeys) return
                if (dislikedLower.add(trimmed.lowercase())) {
                    dislikedSet.add(trimmed)
                }
            }

            // Reserve disliked_artists for explicit hides and severe zero-listen rejections so
            // ordinary skips never suppress nearby scenes the user still wants.
            for (h in hiddenArtists) addDislikedArtist(h, allowProtected = true)
            val sortedArtistTasteNeg = aggTaste.artistTaste.entries
                .asSequence()
                .filter { it.key.isNotBlank() && it.value.negW >= 1.5f }
                .sortedByDescending { it.value.negW }
                .toList()
            for ((normName, at) in sortedArtistTasteNeg) {
                if (normName in likedArtistKeys) continue
                if (at.negW >= 4.0f && at.posW <= 0.01f) {
                    val display = vectorMap?.findSlotByName(normName)?.takeIf { it >= 0 }?.let { vectorMap.displayName(it) } ?: normName
                    addDislikedArtist(display)
                }
            }

            val sessionCooledCap = if (sessionMood.phase == WaveMoodPhase.EXPLORING) EXPLORING_SESSION_COOLED_CAP else 24
            val totalCooledCap = if (sessionMood.phase == WaveMoodPhase.EXPLORING) EXPLORING_TOTAL_COOLED_CAP else RecSysWaveClient.MAX_COOLED_ARTISTS
            val cooledSet = LinkedHashSet<String>(totalCooledCap)
            val cooledLower = HashSet<String>(totalCooledCap * 2)
            fun addCooledArtist(rawName: String, cap: Int = totalCooledCap) {
                if (cooledSet.size >= cap) return
                val trimmed = rawName.trim()
                val norm = normalizeTrackTastePart(trimmed)
                if (norm.isEmpty() || norm in positiveAnchorArtistKeys) return
                val display = vectorMap?.findSlotByName(norm)?.takeIf { it >= 0 }?.let { vectorMap.displayName(it) } ?: trimmed
                val key = display.lowercase()
                if (key !in dislikedLower && cooledLower.add(key)) {
                    cooledSet.add(display)
                }
            }
            for (cooled in sessionMood.cooledArtists) {
                addCooledArtist(cooled, cap = sessionCooledCap)
            }
            if (repulsionRing != null) {
                for (entry in repulsionRing.activeEntriesNewestFirst()) {
                    val name = when {
                        entry.slot >= 0 && vectorMap != null -> vectorMap.displayName(entry.slot)
                        else -> entry.artistKey
                    }
                    addCooledArtist(name, cap = sessionCooledCap)
                }
            }
            for ((normName, at) in sortedArtistTasteNeg) {
                if (cooledSet.size >= totalCooledCap) break
                val isLiked = normName in likedArtistKeys
                if (isPersistentlyRejectedArtist(at.negW, at.posW, isLikedArtist = isLiked)) {
                    addCooledArtist(normName)
                }
            }
            profile.artistWeights.entries
                .asSequence()
                .filter { it.key.isNotBlank() && it.value <= -1.2f }
                .sortedBy { it.value }
                .forEach { (normName, _) ->
                    if (cooledSet.size >= totalCooledCap) return@forEach
                    if (normName in likedArtistKeys) return@forEach
                    val existingPos = aggTaste.artistTaste[normName]?.posW ?: 0f
                    if (existingPos <= 0.05f) {
                        addCooledArtist(normName)
                    }
                }
            return RemoteSuppressionLists(
                dislikedArtists = dislikedSet.toList(),
                cooledArtists = cooledSet.toList(),
            )
        }

        internal fun syncActiveAnchorEvents(
            exportedEvents: List<RemotePlaybackEvent>,
            sessionMood: OurWaveSessionSnapshot,
        ): List<RemotePlaybackEvent> {
            if (sessionMood.phase == WaveMoodPhase.EXPLORING || sessionMood.positiveAnchors.isEmpty()) {
                return exportedEvents
            }
            val primaryAnchor = sessionMood.positiveAnchors.first()

            fun isPositiveEvent(ev: RemotePlaybackEvent): Boolean =
                !ev.disliked && !ev.notInMood && (ev.manualPick || ev.endReason == "NATURAL_END" || ev.liked)

            fun matchesAnchor(ev: RemotePlaybackEvent, anc: FullTrackInfo): Boolean {
                val ancId = normalizeCanonicalTrackId(anc.id)
                val ancArtist = anc.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart).orEmpty()
                val evId = ev.trackId?.let(::normalizeCanonicalTrackId).orEmpty()
                val evYm = ev.yandexTrackId?.takeIf { it > 0L }?.toString().orEmpty()
                if (ancId.isNotEmpty() && !ancId.startsWith("scene:")) {
                    if (evId == ancId || (evYm.isNotEmpty() && (ancId == evYm || ancId == "ym:$evYm"))) {
                        return true
                    }
                    if (evId.isNotEmpty() || evYm.isNotEmpty()) return false
                }
                val evArtist = ev.artist?.let(::normalizeTrackTastePart).orEmpty()
                return ancArtist.isNotEmpty() && evArtist == ancArtist
            }

            fun toSyntheticEvent(anc: FullTrackInfo, tsAgoSec: Long): RemotePlaybackEvent {
                val primaryArt = anc.artists.firstOrNull()
                return RemotePlaybackEvent(
                    trackId = normalizeCanonicalTrackId(anc.id).takeIf { it.isNotBlank() && !it.startsWith("scene:") },
                    yandexTrackId = RemoteWaveCoordinator.parseYandexTrackId(anc.id)
                        ?: anc.realId?.let(RemoteWaveCoordinator::parseYandexTrackId),
                    ytVideoId = extractYouTubeVideoId(anc.id)
                        ?: anc.realId?.let(::extractYouTubeVideoId),
                    artist = primaryArt?.name?.trim()?.takeIf { it.isNotEmpty() },
                    yandexArtistId = primaryArt?.id?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt(),
                    title = anc.title.trim().takeIf { it.isNotEmpty() && !anc.id.startsWith("scene:") },
                    endReason = "NATURAL_END",
                    isForeground = true,
                    actualListenedMs = anc.durationMs.takeIf { it > 0L } ?: 210_000L,
                    durationMs = anc.durationMs.takeIf { it > 0L } ?: 210_000L,
                    manualPick = true,
                    phase = sessionMood.phase.name,
                    tsAgoSec = tsAgoSec,
                )
            }

            if (sessionMood.phase == WaveMoodPhase.LOCKED) {
                val primaryPresent = exportedEvents.any { ev ->
                    isPositiveEvent(ev) && matchesAnchor(ev, primaryAnchor)
                }
                val lastPositive = exportedEvents.lastOrNull(::isPositiveEvent)
                val lastMatchesActiveAnchor = lastPositive != null &&
                    sessionMood.positiveAnchors.any { anc -> matchesAnchor(lastPositive, anc) }
                if (primaryPresent && lastMatchesActiveAnchor) {
                    return exportedEvents
                }
                // Append newly locked or mid-track anchor at the tail so the latest positive event
                // matches the current active mood instead of an older completed track.
                val synth = toSyntheticEvent(primaryAnchor, tsAgoSec = 0L)
                return (exportedEvents + synth).takeLast(RecSysWaveClient.MAX_EVENTS)
            }

            val anchorKeys = extractPositiveAnchorArtistKeys(sessionMood)
            val hasAnyPositiveAnchor = exportedEvents.any { ev ->
                isPositiveEvent(ev) && ev.artist?.let(::normalizeTrackTastePart).orEmpty() in anchorKeys
            }
            if (hasAnyPositiveAnchor) return exportedEvents
            val oldestTs = exportedEvents.firstOrNull()?.tsAgoSec ?: 0L
            val syntheticAnchors = sessionMood.positiveAnchors.take(2).mapIndexed { idx, anc ->
                toSyntheticEvent(anc, tsAgoSec = oldestTs + (idx + 1) * 30L)
            }
            return (syntheticAnchors + exportedEvents).takeLast(RecSysWaveClient.MAX_EVENTS)
        }

        private fun extractPositiveAnchorArtistKeys(sessionMood: OurWaveSessionSnapshot): HashSet<String> =
            sessionMood.positiveAnchors
                .mapNotNull { it.artists.firstOrNull()?.name?.let(::normalizeTrackTastePart)?.takeIf { n -> n.isNotEmpty() } }
                .toHashSet()

        private fun extractLikedArtistKeys(
            likes: List<LikedTrackEntry>,
            extraProtectedKeys: Set<String> = emptySet(),
        ): HashSet<String> =
            HashSet<String>(likes.size * 2 + extraProtectedKeys.size).apply {
                for (entry in likes) {
                    for (rawArt in entry.artist.split(",")) {
                        val norm = normalizeTrackTastePart(rawArt)
                        if (norm.isNotEmpty()) add(norm)
                    }
                }
                for (key in extraProtectedKeys) {
                    if (key.isNotEmpty()) add(key)
                }
            }
    }
}
