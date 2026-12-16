package io.github.audiz.wave

import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.normalizeTrackTastePart
import io.github.audiz.player.TrackPlayStatEntry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

data class TasteGenreStat(
    val name: String,
    val share: Float,
    val count: Int,
)

data class TasteArtistStat(
    val name: String,
    val score: Float,
    val share: Float,
    val likesCount: Int,
    val completedCount: Int,
    val topNeighbors: List<String>,
)

data class TasteTrackStat(
    val artist: String,
    val title: String,
    val completedCount: Int,
    val isLiked: Boolean,
    val softLikeLevel: Float,
)

data class TasteStatisticsSnapshot(
    val totalTrackedTracks: Int = 0,
    val totalCompletedPlays: Int = 0,
    val estimatedListeningMinutes: Long = 0L,
    val likesCount: Int = 0,
    val softLikesCount: Int = 0,
    val graphArtistCount: Int = 0,
    val graphEdgeCount: Int = 0,
    val likedArtistsCovered: Int = 0,
    val likedArtistsTotal: Int = 0,
    val waveLockedHitRatePercent: Int? = null,
    val waveEvaluatedTracks: Int = 0,
    val topGenres: List<TasteGenreStat> = emptyList(),
    val topArtists: List<TasteArtistStat> = emptyList(),
    val topTracks: List<TasteTrackStat> = emptyList(),
    val topSoftLikedTracks: List<TasteTrackStat> = emptyList(),
)

@Serializable
data class OurWaveDiagnosticSummary(
    val exportedAtMs: Long,
    val totalTrackedTracks: Int,
    val totalCompletedPlays: Int,
    val estimatedListeningMinutes: Long,
    val likesCount: Int,
    val softLikesCount: Int,
    val graphArtistCount: Int,
    val graphEdgeCount: Int,
    val likedArtistsCovered: Int,
    val likedArtistsTotal: Int,
    val waveLockedHitRatePercent: Int? = null,
    val waveEvaluatedTracks: Int = 0,
)

@Serializable
data class OurWaveSanitizedTrackStat(
    val key: String,
    val source: String,
    val artist: String = "",
    val title: String = "",
    val year: Int? = null,
    val genre: String? = null,
    val durationMs: Long = 0L,
    val playCount: Int = 0,
    val completedCount: Int = 0,
    val skipCount: Int = 0,
    val recentSkips: Int = 0,
    val decayedRecentPlays: Float = 0f,
    val lastPlayedAt: Long = 0L,
    val lastCompletedAt: Long = 0L,
    val lastSkippedAt: Long = 0L,
)

@Serializable
data class OurWaveDiagnosticExport(
    val version: Int = 1,
    val summary: OurWaveDiagnosticSummary,
    val similarityEdges: Map<String, Map<String, Float>> = emptyMap(),
    val trackStats: List<OurWaveSanitizedTrackStat> = emptyList(),
    val traceEvents: List<String> = emptyList(),
)

object TasteStatisticsBuilder {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    private val compactJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun build(
        likes: List<LikedTrackEntry>,
        trackStats: List<TrackPlayStatEntry>,
        graphEdges: Map<String, Map<String, Float>>,
        traceLines: List<String> = emptyList(),
    ): TasteStatisticsSnapshot {
        val likedKeys = HashSet<String>(likes.size * 2)
        val displayArtistByNorm = HashMap<String, String>()
        val artistLikes = HashMap<String, Int>()
        val artistCompleted = HashMap<String, Int>()
        val genreWeights = HashMap<String, Int>()
        val likedPrimaryArtists = HashSet<String>()

        fun registerDisplayArtist(raw: String): String {
            val clean = raw.trim()
            val norm = normalizeGraphArtist(clean)
            if (norm.isNotEmpty() && norm !in displayArtistByNorm && clean.isNotEmpty()) {
                displayArtistByNorm[norm] = clean
            }
            return norm
        }

        for (like in likes) {
            likedKeys.add(like.key)
            val primaryRaw = like.artist.substringBefore(",").trim()
            val primaryNorm = registerDisplayArtist(primaryRaw)
            if (primaryNorm.isNotEmpty()) {
                likedPrimaryArtists.add(primaryNorm)
                artistLikes[primaryNorm] = (artistLikes[primaryNorm] ?: 0) + 1
            }
            val genre = like.genre?.trim()?.takeIf { it.isNotEmpty() }
            if (genre != null) {
                val gNorm = normalizeTrackTastePart(genre)
                if (gNorm.isNotEmpty()) {
                    genreWeights[gNorm] = (genreWeights[gNorm] ?: 0) + 2
                }
            }
        }

        var totalCompletedPlays = 0
        var estimatedListeningMs = 0L
        var softLikesCount = 0
        val softLikedCandidates = ArrayList<TasteTrackStat>()
        val topTrackCandidates = ArrayList<TasteTrackStat>()

        for (stat in trackStats) {
            totalCompletedPlays += stat.completedCount
            val dur = if (stat.durationMs > 0L) stat.durationMs else 210_000L
            estimatedListeningMs += stat.completedCount.toLong() * dur

            val primaryRaw = stat.artist.substringBefore(",").trim()
            val primaryNorm = registerDisplayArtist(primaryRaw)
            if (primaryNorm.isNotEmpty() && stat.completedCount > 0) {
                artistCompleted[primaryNorm] = (artistCompleted[primaryNorm] ?: 0) + stat.completedCount
            }

            val genre = stat.genre?.trim()?.takeIf { it.isNotEmpty() }
            if (genre != null && stat.completedCount > 0) {
                val gNorm = normalizeTrackTastePart(genre)
                if (gNorm.isNotEmpty()) {
                    genreWeights[gNorm] = (genreWeights[gNorm] ?: 0) + stat.completedCount
                }
            }

            val isLiked = stat.key in likedKeys
            val softLevel = if (isLiked) 0f else stat.softLikeLevel()
            if (softLevel > 0f) {
                softLikesCount++
                if (stat.title.isNotBlank()) {
                    softLikedCandidates.add(
                        TasteTrackStat(
                            artist = stat.artist.ifBlank { "Неизвестный исполнитель" },
                            title = stat.title,
                            completedCount = stat.completedCount,
                            isLiked = false,
                            softLikeLevel = softLevel,
                        )
                    )
                }
            }
            if (stat.completedCount > 0 && stat.title.isNotBlank()) {
                topTrackCandidates.add(
                    TasteTrackStat(
                        artist = stat.artist.ifBlank { "Неизвестный исполнитель" },
                        title = stat.title,
                        completedCount = stat.completedCount,
                        isLiked = isLiked,
                        softLikeLevel = softLevel,
                    )
                )
            }
        }

        // Регистрируем имена из графа, если их ещё нет в displayArtistByNorm
        val totalGraphEdges = graphEdges.values.sumOf { it.size }
        val likedArtistsCovered = likedPrimaryArtists.count { it in graphEdges }

        // Топ жанров
        val totalGenreScore = genreWeights.values.sum().coerceAtLeast(1)
        val topGenres = genreWeights.entries
            .sortedByDescending { it.value }
            .take(6)
            .map { (name, count) ->
                TasteGenreStat(
                    name = formatGenreLabel(name),
                    share = count.toFloat() / totalGenreScore.toFloat(),
                    count = count,
                )
            }

        // Топ артистов + соседи из графа
        val allArtists = HashSet<String>(artistLikes.size + artistCompleted.size)
        allArtists.addAll(artistLikes.keys)
        allArtists.addAll(artistCompleted.keys)
        val scoredArtists = allArtists.map { norm ->
            val l = artistLikes[norm] ?: 0
            val c = artistCompleted[norm] ?: 0
            val score = l * 2.5f + c * 1.0f
            Triple(norm, score, l to c)
        }.sortedByDescending { it.second }.take(8)
        val maxArtistScore = scoredArtists.firstOrNull()?.second?.coerceAtLeast(1f) ?: 1f
        val topArtists = scoredArtists.map { (norm, score, counts) ->
            val neighbors = graphEdges[norm]
                ?.entries
                ?.sortedByDescending { it.value }
                ?.take(3)
                ?.map { (nbrNorm, _) -> displayArtistByNorm[nbrNorm] ?: capitalizeWords(nbrNorm) }
                .orEmpty()
            TasteArtistStat(
                name = displayArtistByNorm[norm] ?: capitalizeWords(norm),
                score = score,
                share = (score / maxArtistScore).coerceIn(0.08f, 1f),
                likesCount = counts.first,
                completedCount = counts.second,
                topNeighbors = neighbors,
            )
        }

        // Точность Нашей Волны в фазе LOCKED из трейса
        var lockedTotal = 0
        var lockedPositive = 0
        var totalOutcomes = 0
        for (line in traceLines) {
            if (!line.contains("\"event\":\"outcome\"")) continue
            try {
                val obj = compactJson.parseToJsonElement(line).jsonObject
                if (obj["event"]?.jsonPrimitive?.content != "outcome") continue
                totalOutcomes++
                val phaseBefore = obj["phaseBefore"]?.jsonPrimitive?.content
                val verdict = obj["verdict"]?.jsonPrimitive?.content
                if (phaseBefore == "LOCKED") {
                    lockedTotal++
                    if (verdict == "POSITIVE_VIBE" || verdict == "LIKED") {
                        lockedPositive++
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val lockedHitRate = if (lockedTotal >= 5) {
            ((lockedPositive.toDouble() / lockedTotal.toDouble()) * 100.0).roundToInt()
        } else {
            null
        }

        return TasteStatisticsSnapshot(
            totalTrackedTracks = trackStats.size,
            totalCompletedPlays = totalCompletedPlays,
            estimatedListeningMinutes = estimatedListeningMs / 60_000L,
            likesCount = likes.size,
            softLikesCount = softLikesCount,
            graphArtistCount = graphEdges.size,
            graphEdgeCount = totalGraphEdges,
            likedArtistsCovered = likedArtistsCovered,
            likedArtistsTotal = likedPrimaryArtists.size,
            waveLockedHitRatePercent = lockedHitRate,
            waveEvaluatedTracks = totalOutcomes,
            topGenres = topGenres,
            topArtists = topArtists,
            topTracks = topTrackCandidates
                .sortedByDescending { it.completedCount }
                .take(5),
            topSoftLikedTracks = softLikedCandidates
                .sortedByDescending { it.completedCount }
                .take(5),
        )
    }

    fun buildExportJson(
        snapshot: TasteStatisticsSnapshot,
        graphEdges: Map<String, Map<String, Float>>,
        trackStats: List<TrackPlayStatEntry>,
        traceLines: List<String>,
        exportedAtMs: Long,
    ): String {
        val sanitizedStats = trackStats.map { s ->
            val src = when {
                s.trackId.startsWith("yt:") -> "yt"
                s.trackId.startsWith("sc:") -> "sc"
                s.trackId.startsWith("dz:") -> "dz"
                s.trackId.startsWith("local:") || s.trackId.contains('/') || s.trackId.contains('\\') -> "local"
                else -> "ym"
            }
            OurWaveSanitizedTrackStat(
                key = s.key,
                source = src,
                artist = s.artist,
                title = s.title,
                year = s.year,
                genre = s.genre,
                durationMs = s.durationMs,
                playCount = s.playCount,
                completedCount = s.completedCount,
                skipCount = s.skipCount,
                recentSkips = s.recentSkips,
                decayedRecentPlays = s.decayedRecentPlays,
                lastPlayedAt = s.lastPlayedAt,
                lastCompletedAt = s.lastCompletedAt,
                lastSkippedAt = s.lastSkippedAt,
            )
        }
        val payload = OurWaveDiagnosticExport(
            version = 1,
            summary = OurWaveDiagnosticSummary(
                exportedAtMs = exportedAtMs,
                totalTrackedTracks = snapshot.totalTrackedTracks,
                totalCompletedPlays = snapshot.totalCompletedPlays,
                estimatedListeningMinutes = snapshot.estimatedListeningMinutes,
                likesCount = snapshot.likesCount,
                softLikesCount = snapshot.softLikesCount,
                graphArtistCount = snapshot.graphArtistCount,
                graphEdgeCount = snapshot.graphEdgeCount,
                likedArtistsCovered = snapshot.likedArtistsCovered,
                likedArtistsTotal = snapshot.likedArtistsTotal,
                waveLockedHitRatePercent = snapshot.waveLockedHitRatePercent,
                waveEvaluatedTracks = snapshot.waveEvaluatedTracks,
            ),
            similarityEdges = graphEdges,
            trackStats = sanitizedStats,
            traceEvents = traceLines.takeLast(500),
        )
        return prettyJson.encodeToString(OurWaveDiagnosticExport.serializer(), payload)
    }

    private fun formatGenreLabel(raw: String): String = when (raw) {
        "electronics" -> "Электроника"
        "newage" -> "Нью-эйдж"
        "pop" -> "Поп"
        "rock" -> "Рок"
        "trance" -> "Транс"
        "epicmetal" -> "Эпик-метал"
        "gothicmetal" -> "Готик-метал"
        "alternativemetal" -> "Альт-метал"
        "classicmetal" -> "Классик-метал"
        "alternative" -> "Альтернатива"
        "dance" -> "Танцевальная"
        "disco" -> "Диско"
        "indie" -> "Инди"
        "estrada" -> "Эстрада"
        "soundtrack" -> "Саундтреки"
        "rusrock" -> "Русский рок"
        "ruspop" -> "Русский поп"
        "metal" -> "Метал"
        "hiphop", "rap" -> "Хип-хоп"
        "jazz" -> "Джаз"
        "classical" -> "Классика"
        else -> capitalizeWords(raw)
    }

    private fun capitalizeWords(text: String): String =
        text.split(" ").filter { it.isNotEmpty() }.joinToString(" ") { w ->
            w.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
}
