package io.github.audiz.wave

import io.github.audiz.likes.LikedTrackEntry
import io.github.audiz.likes.normalizeTrackTastePart
import kotlin.math.min

internal fun normalizeGraphArtist(raw: String): String {
    var s = normalizeTrackTastePart(raw)
    if (s.isEmpty()) return ""
    for (sep in GRAPH_COLLAB_SEPARATORS) {
        val idx = s.indexOf(sep)
        if (idx >= 2) {
            s = s.substring(0, idx).trim()
        }
    }
    var stripped = true
    while (stripped) {
        stripped = false
        for (suffix in GRAPH_CHANNEL_SUFFIXES) {
            if (s.endsWith(suffix) && s.length - suffix.length >= 2) {
                s = s.substring(0, s.length - suffix.length).trim()
                stripped = true
            }
        }
    }
    return s
}

internal fun waveGenreFamily(normGenre: String): String = when {
    "metal" in normGenre -> "metal"
    "rock" in normGenre || normGenre in setOf("alternative", "indie", "punk", "grunge", "postpunk", "shoegaze", "britpop") -> "rock"
    normGenre in setOf("newage", "ambient", "chillout", "relax", "classical", "soundtrack", "neoclassical", "lounge") -> "ambient_newage"
    "edm" in normGenre || "trance" in normGenre || "house" in normGenre || "techno" in normGenre ||
        "synth" in normGenre || "electro" in normGenre || "dance" in normGenre ||
        normGenre in setOf("retrowave", "darkwave", "dnb", "dubstep", "idm", "downtempo", "triphop", "eurodance") -> "electronic"
    "pop" in normGenre || normGenre in setOf("disco", "estrada", "rnb", "soul", "funk") -> "pop"
    "rap" in normGenre || "hiphop" in normGenre -> "hiphop"
    else -> normGenre
}

internal fun buildDominantGenreFamilyByArtist(likes: Iterable<LikedTrackEntry>): Map<String, String> {
    val genreCountsByArtist = HashMap<String, MutableMap<String, Int>>()
    for (like in likes) {
        val g = like.genre?.let(::normalizeTrackTastePart)?.takeIf { it.isNotEmpty() } ?: continue
        val family = waveGenreFamily(g)
        val artist = normalizeGraphArtist(like.artist.substringBefore(","))
        if (artist.isEmpty()) continue
        val counts = genreCountsByArtist.getOrPut(artist) { HashMap() }
        counts[family] = (counts[family] ?: 0) + 1
    }
    if (genreCountsByArtist.isEmpty()) return emptyMap()
    val dominantFamilyByArtist = HashMap<String, String>(genreCountsByArtist.size)
    for ((artist, counts) in genreCountsByArtist) {
        counts.maxByOrNull { it.value }?.key?.let { dominantFamilyByArtist[artist] = it }
    }
    return dominantFamilyByArtist
}

private val GRAPH_COLLAB_SEPARATORS = listOf(" featuring ", " feat. ", " feat ", " ft. ", " ft ", " with ")
private val GRAPH_CHANNEL_SUFFIXES = listOf(" - topic", " topic", " official", " vevo")
private val EMPTY_INT_ARRAY = IntArray(0)
private val EMPTY_FLOAT_ARRAY = FloatArray(0)

class ArtistSimilarityGraph private constructor(
    private val artistToId: Map<String, Int>,
    private val idToArtist: Array<String>,
    // Массивы соседей каждого узла отсортированы по убыванию веса — это избавляет от боксинга Float
    // и позволяет мгновенно обрывать 2-hop поиск на пороге TWO_HOP_MIN_EDGE.
    private val neighborIds: Array<IntArray>,
    private val neighborWeights: Array<FloatArray>,
) {
    constructor(adjacency: Map<String, Map<String, Float>>) : this(buildFlatPayload(adjacency))

    private constructor(payload: FlatPayload) : this(
        artistToId = payload.artistToId,
        idToArtist = payload.idToArtist,
        neighborIds = payload.neighborIds,
        neighborWeights = payload.neighborWeights,
    )

    fun directSimilarity(artistA: String, artistB: String): Float {
        val a = normalizeGraphArtist(artistA)
        val b = normalizeGraphArtist(artistB)
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f
        val idA = artistToId[a] ?: return 0f
        val idB = artistToId[b] ?: return 0f
        return maxOf(findDirectWeight(idA, idB), findDirectWeight(idB, idA))
    }

    fun similarity(artistA: String, artistB: String): Float {
        val a = normalizeGraphArtist(artistA)
        val b = normalizeGraphArtist(artistB)
        if (a.isEmpty() || b.isEmpty()) return 0f
        if (a == b) return 1f
        val idA = artistToId[a] ?: return 0f
        val idB = artistToId[b] ?: return 0f
        val direct = maxOf(findDirectWeight(idA, idB), findDirectWeight(idB, idA))
        if (direct > 0f) return direct
        return computeBoundedTwoHop(idA, idB)
    }

    fun isEmpty(): Boolean = artistToId.isEmpty()

    fun topSimilarArtists(artist: String, limit: Int = 5, minWeight: Float = 0.22f): List<String> {
        if (limit <= 0) return emptyList()
        val norm = normalizeGraphArtist(artist)
        if (norm.isEmpty()) return emptyList()
        val id = artistToId[norm] ?: return emptyList()
        val ids = neighborIds[id]
        val weights = neighborWeights[id]
        val result = ArrayList<String>(minOf(limit, ids.size))
        for (i in ids.indices) {
            if (weights[i] < minWeight) break
            val nbr = idToArtist[ids[i]]
            if (nbr.isNotEmpty() && nbr != norm) {
                result.add(nbr)
                if (result.size >= limit) break
            }
        }
        return result
    }

    fun mergedWith(extraEdges: Map<String, Map<String, Float>>): ArtistSimilarityGraph {
        if (extraEdges.isEmpty()) return this
        val merged = HashMap<String, MutableMap<String, Float>>(idToArtist.size + extraEdges.size)
        for (i in idToArtist.indices) {
            val ids = neighborIds[i]
            if (ids.isEmpty()) continue
            val weights = neighborWeights[i]
            val map = HashMap<String, Float>(ids.size * 4 / 3 + 1)
            for (k in ids.indices) {
                map[idToArtist[ids[k]]] = weights[k]
            }
            merged[idToArtist[i]] = map
        }
        for ((rawArtist, neighbors) in extraEdges) {
            val artist = normalizeGraphArtist(rawArtist)
            if (artist.isEmpty()) continue
            val target = merged.getOrPut(artist) { HashMap() }
            for ((rawNeighbor, weight) in neighbors) {
                val neighbor = normalizeGraphArtist(rawNeighbor)
                if (neighbor.isEmpty() || neighbor == artist || !weight.isFinite() || weight <= 0f) continue
                val combined = (target[neighbor] ?: 0f) + weight
                target[neighbor] = min(1f, combined)
            }
        }
        return ArtistSimilarityGraph(merged)
    }

    private fun findDirectWeight(fromId: Int, toId: Int): Float {
        val ids = neighborIds[fromId]
        val weights = neighborWeights[fromId]
        for (i in ids.indices) {
            if (ids[i] == toId) return weights[i]
        }
        return 0f
    }

    // Ограниченный 2-hop только по сильным рёбрам: потолок 0.24f не пробивает строгие жанровые гейты (>= 0.30f),
    // исключая протечку чужих жанров через мультижанровых артистов-хабов, но мягко помогает ранжированию орбиты.
    private fun computeBoundedTwoHop(idA: Int, idB: Int): Float {
        var bestProduct = 0f
        val idsA = neighborIds[idA]
        val weightsA = neighborWeights[idA]
        for (i in idsA.indices) {
            val w1 = weightsA[i]
            if (w1 < TWO_HOP_MIN_EDGE) break
            val mid = idsA[i]
            val w2 = maxOf(findDirectWeight(mid, idB), findDirectWeight(idB, mid))
            if (w2 >= TWO_HOP_MIN_EDGE) {
                val prod = w1 * w2
                if (prod > bestProduct) bestProduct = prod
            }
        }
        val idsB = neighborIds[idB]
        val weightsB = neighborWeights[idB]
        for (j in idsB.indices) {
            val w2 = weightsB[j]
            if (w2 < TWO_HOP_MIN_EDGE) break
            val mid = idsB[j]
            val w1 = maxOf(findDirectWeight(idA, mid), findDirectWeight(mid, idA))
            if (w1 >= TWO_HOP_MIN_EDGE) {
                val prod = w1 * w2
                if (prod > bestProduct) bestProduct = prod
            }
        }
        if (bestProduct <= 0f) return 0f
        return min(TWO_HOP_MAX_SIMILARITY, bestProduct * TWO_HOP_DECAY)
    }

    private class FlatPayload(
        val artistToId: Map<String, Int>,
        val idToArtist: Array<String>,
        val neighborIds: Array<IntArray>,
        val neighborWeights: Array<FloatArray>,
    )

    companion object {
        private const val TWO_HOP_MIN_EDGE = 0.35f
        private const val TWO_HOP_DECAY = 0.35f
        private const val TWO_HOP_MAX_SIMILARITY = 0.24f

        val EMPTY = ArtistSimilarityGraph(
            artistToId = emptyMap(),
            idToArtist = emptyArray(),
            neighborIds = emptyArray(),
            neighborWeights = emptyArray(),
        )

        internal fun fromNormalizedNodes(
            artistToId: Map<String, Int>,
            idToArtist: Array<String>,
            neighborIds: Array<IntArray>,
            neighborWeights: Array<FloatArray>,
        ): ArtistSimilarityGraph = if (artistToId.isEmpty()) {
            EMPTY
        } else {
            ArtistSimilarityGraph(artistToId, idToArtist, neighborIds, neighborWeights)
        }

        private fun buildFlatPayload(adjacency: Map<String, Map<String, Float>>): FlatPayload {
            if (adjacency.isEmpty()) {
                return FlatPayload(emptyMap(), emptyArray(), emptyArray(), emptyArray())
            }
            val normalized = HashMap<String, MutableMap<String, Float>>(adjacency.size)
            val indexMap = HashMap<String, Int>(adjacency.size * 2)
            val artists = ArrayList<String>(adjacency.size)

            fun register(name: String): String {
                val existingIdx = indexMap[name]
                if (existingIdx != null) return artists[existingIdx]
                indexMap[name] = artists.size
                artists.add(name)
                return name
            }

            for ((rawA, rawNeighbors) in adjacency) {
                val a = normalizeGraphArtist(rawA)
                if (a.isEmpty()) continue
                val canonA = register(a)
                val target = normalized.getOrPut(canonA) { HashMap() }
                for ((rawB, w) in rawNeighbors) {
                    if (!w.isFinite() || w <= 0f) continue
                    val b = normalizeGraphArtist(rawB)
                    if (b.isEmpty() || b == canonA) continue
                    val canonB = register(b)
                    val clamped = w.coerceIn(0f, 1f)
                    val prev = target[canonB] ?: 0f
                    if (clamped > prev) target[canonB] = clamped
                }
            }
            if (artists.isEmpty()) {
                return FlatPayload(emptyMap(), emptyArray(), emptyArray(), emptyArray())
            }
            val idToArtist = artists.toTypedArray()
            val allIds = Array(idToArtist.size) { EMPTY_INT_ARRAY }
            val allWeights = Array(idToArtist.size) { EMPTY_FLOAT_ARRAY }

            for (i in idToArtist.indices) {
                val map = normalized[idToArtist[i]]
                if (map.isNullOrEmpty()) continue
                val packed = packSortedNeighbors(map, indexMap)
                allIds[i] = packed.first
                allWeights[i] = packed.second
            }
            return FlatPayload(indexMap, idToArtist, allIds, allWeights)
        }

        internal fun packSortedNeighbors(
            neighbors: Map<String, Float>,
            indexMap: Map<String, Int>,
        ): Pair<IntArray, FloatArray> {
            val size = neighbors.size
            if (size == 0) return EMPTY_INT_ARRAY to EMPTY_FLOAT_ARRAY
            val ids = IntArray(size)
            val weights = FloatArray(size)
            var count = 0
            for ((nbr, w) in neighbors) {
                val idx = indexMap[nbr] ?: continue
                ids[count] = idx
                weights[count] = w
                count++
            }
            if (count == 0) return EMPTY_INT_ARRAY to EMPTY_FLOAT_ARRAY
            val finalIds = if (count == size) ids else ids.copyOf(count)
            val finalWeights = if (count == size) weights else weights.copyOf(count)
            // Insertion sort на коротких массивах (<= 30 соседей) работает без единой аллокации объектов Pair/List.
            for (i in 1 until count) {
                val keyW = finalWeights[i]
                val keyId = finalIds[i]
                var j = i - 1
                while (j >= 0 && finalWeights[j] < keyW) {
                    finalWeights[j + 1] = finalWeights[j]
                    finalIds[j + 1] = finalIds[j]
                    j--
                }
                finalWeights[j + 1] = keyW
                finalIds[j + 1] = keyId
            }
            return finalIds to finalWeights
        }
    }
}
