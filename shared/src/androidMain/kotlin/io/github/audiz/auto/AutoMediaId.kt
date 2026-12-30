package io.github.audiz.auto

sealed interface AutoMediaId {
    fun encode(): String

    data object Root : AutoMediaId {
        override fun encode(): String = ROOT_ID
    }

    data object RecentRoot : AutoMediaId {
        override fun encode(): String = RECENT_ROOT_ID
    }

    data object SuggestedRoot : AutoMediaId {
        override fun encode(): String = SUGGESTED_ROOT_ID
    }

    data object TabHome : AutoMediaId {
        override fun encode(): String = "tab:home"
    }

    data object TabWaves : AutoMediaId {
        override fun encode(): String = "tab:waves"
    }

    data object TabLibrary : AutoMediaId {
        override fun encode(): String = "tab:library"
    }

    data object TabExplore : AutoMediaId {
        override fun encode(): String = "tab:explore"
    }

    data object ResumeLastSession : AutoMediaId {
        override fun encode(): String = "play:resume"
    }

    data object WaveDefault : AutoMediaId {
        override fun encode(): String = "wave:default"
    }

    data object WaveOurPersonal : AutoMediaId {
        override fun encode(): String = "wave:our:personal"
    }

    data object WaveOurDiscover : AutoMediaId {
        override fun encode(): String = "wave:our:discover"
    }

    data object WaveOurOffline : AutoMediaId {
        override fun encode(): String = "wave:our:offline"
    }

    data object WaveOurLibrary : AutoMediaId {
        override fun encode(): String = "wave:our:library"
    }

    data object WaveOurLibraryPlusOne : AutoMediaId {
        override fun encode(): String = "wave:our:library_plus_one"
    }

    data class WaveTasteScene(val sceneId: String) : AutoMediaId {
        override fun encode(): String = "wave:scene:${encodePart(sceneId)}"
    }

    data class WaveCurrentTrack(val trackId: String) : AutoMediaId {
        override fun encode(): String = "wave:track:${encodePart(trackId)}"
    }

    data class WaveSeeds(val seeds: List<String>, val title: String) : AutoMediaId {
        override fun encode(): String =
            "wave:seeds:${encodePart(seeds.joinToString(","))}|${encodePart(title)}"
    }

    data class WaveCategory(val categoryId: String) : AutoMediaId {
        override fun encode(): String = "cat:wave:${encodePart(categoryId)}"
    }

    data object WaveSuggestedArtists : AutoMediaId {
        override fun encode(): String = "cat:wave_artists"
    }

    data object Likes : AutoMediaId {
        override fun encode(): String = "lib:likes"
    }

    data object History : AutoMediaId {
        override fun encode(): String = "lib:history"
    }

    data object Downloaded : AutoMediaId {
        override fun encode(): String = "lib:downloaded"
    }

    data object ActiveQueue : AutoMediaId {
        override fun encode(): String = "lib:queue"
    }

    data class PersonalPlaylist(val uuid: String, val uid: Long, val kind: Long) : AutoMediaId {
        override fun encode(): String = "pl:personal:$uid:$kind:${encodePart(uuid)}"
    }

    data class UserPlaylist(val uid: Long, val kind: Long, val uuid: String) : AutoMediaId {
        override fun encode(): String = "pl:user:$uid:$kind:${encodePart(uuid)}"
    }

    data class EditorialPlaylist(val uid: Long, val kind: Long, val uuid: String) : AutoMediaId {
        override fun encode(): String = "pl:editorial:$uid:$kind:${encodePart(uuid)}"
    }

    data class LocalPlaylistNode(val playlistId: String) : AutoMediaId {
        override fun encode(): String = "pl:local:${encodePart(playlistId)}"
    }

    data class ChartNode(val chartId: String) : AutoMediaId {
        override fun encode(): String = "chart:${encodePart(chartId)}"
    }

    data class NewReleaseAlbumNode(val albumId: Long, val externalBrowseId: String = "") : AutoMediaId {
        override fun encode(): String = "album:$albumId:${encodePart(externalBrowseId)}"
    }

    data class ArtistNode(val artistId: String) : AutoMediaId {
        override fun encode(): String = "artist:${encodePart(artistId)}"
    }

    data class CustomSourceNode(val sourceId: String) : AutoMediaId {
        override fun encode(): String = "src:${encodePart(sourceId)}"
    }

    data class FolderNode(val sourceId: String, val path: String) : AutoMediaId {
        override fun encode(): String = "folder:${encodePart(sourceId)}|${encodePart(path)}"
    }

    data class PlayCollection(val containerId: String, val shuffle: Boolean) : AutoMediaId {
        override fun encode(): String {
            val mode = if (shuffle) "shuffle" else "play"
            return "action:$mode:${encodePart(containerId)}"
        }
    }

    data class TrackInCollection(val containerId: String, val trackId: String) : AutoMediaId {
        override fun encode(): String = "track:${encodePart(containerId)}|${encodePart(trackId)}"
    }

    data class QueueTrack(val trackId: String) : AutoMediaId {
        override fun encode(): String = "qtrack:${encodePart(trackId)}"
    }

    data class HomeFreshTrack(val trackId: String) : AutoMediaId {
        override fun encode(): String = "fresh:${encodePart(trackId)}"
    }

    data class SearchTrack(val trackId: String) : AutoMediaId {
        override fun encode(): String = "strack:${encodePart(trackId)}"
    }

    companion object {
        const val ROOT_ID = "yamsync_root"
        const val RECENT_ROOT_ID = "yamsync_recent"
        const val SUGGESTED_ROOT_ID = "yamsync_suggested"
        const val LEGACY_CURRENT_TRACK_ID = "yamsync_current"

        fun parse(raw: String?): AutoMediaId? {
            if (raw.isNullOrBlank()) return null
            return when (raw) {
                ROOT_ID -> Root
                RECENT_ROOT_ID -> RecentRoot
                SUGGESTED_ROOT_ID -> SuggestedRoot
                "tab:home" -> TabHome
                "tab:waves" -> TabWaves
                "tab:library" -> TabLibrary
                "tab:explore" -> TabExplore
                "play:resume", LEGACY_CURRENT_TRACK_ID -> ResumeLastSession
                "wave:default" -> WaveDefault
                "wave:our:personal" -> WaveOurPersonal
                "wave:our:discover" -> WaveOurDiscover
                "wave:our:offline" -> WaveOurOffline
                "wave:our:library" -> WaveOurLibrary
                "wave:our:library_plus_one" -> WaveOurLibraryPlusOne
                "cat:wave_artists" -> WaveSuggestedArtists
                "lib:likes" -> Likes
                "lib:history" -> History
                "lib:downloaded" -> Downloaded
                "lib:queue" -> ActiveQueue
                else -> parseParameterized(raw)
            }
        }

        private fun parseParameterized(raw: String): AutoMediaId? = when {
            raw.startsWith("wave:scene:") ->
                WaveTasteScene(decodePart(raw.removePrefix("wave:scene:")))
            raw.startsWith("wave:track:") ->
                WaveCurrentTrack(decodePart(raw.removePrefix("wave:track:")))
            raw.startsWith("wave:seeds:") -> {
                val payload = raw.removePrefix("wave:seeds:")
                val sep = payload.indexOf('|')
                val rawSeeds = if (sep >= 0) payload.substring(0, sep) else payload
                val rawTitle = if (sep >= 0) payload.substring(sep + 1) else ""
                val seeds = decodePart(rawSeeds).split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (seeds.isEmpty()) null else WaveSeeds(seeds, decodePart(rawTitle))
            }
            raw.startsWith("cat:wave:") ->
                WaveCategory(decodePart(raw.removePrefix("cat:wave:")))
            raw.startsWith("pl:personal:") ->
                parsePlaylistTriplet(raw.removePrefix("pl:personal:")) { uid, kind, uuid ->
                    PersonalPlaylist(uuid = uuid, uid = uid, kind = kind)
                }
            raw.startsWith("pl:user:") ->
                parsePlaylistTriplet(raw.removePrefix("pl:user:")) { uid, kind, uuid ->
                    UserPlaylist(uid = uid, kind = kind, uuid = uuid)
                }
            raw.startsWith("pl:editorial:") ->
                parsePlaylistTriplet(raw.removePrefix("pl:editorial:")) { uid, kind, uuid ->
                    EditorialPlaylist(uid = uid, kind = kind, uuid = uuid)
                }
            raw.startsWith("pl:local:") ->
                LocalPlaylistNode(decodePart(raw.removePrefix("pl:local:")))
            raw.startsWith("chart:") ->
                ChartNode(decodePart(raw.removePrefix("chart:")))
            raw.startsWith("album:") -> {
                val rest = raw.removePrefix("album:")
                val colon = rest.indexOf(':')
                if (colon <= 0) null else {
                    val albumId = rest.substring(0, colon).toLongOrNull() ?: return null
                    val browseId = decodePart(rest.substring(colon + 1))
                    NewReleaseAlbumNode(albumId, browseId)
                }
            }
            raw.startsWith("artist:") ->
                ArtistNode(decodePart(raw.removePrefix("artist:")))
            raw.startsWith("src:") ->
                CustomSourceNode(decodePart(raw.removePrefix("src:")))
            raw.startsWith("folder:") -> {
                val payload = raw.removePrefix("folder:")
                val sep = payload.indexOf('|')
                if (sep < 0) null else {
                    FolderNode(
                        sourceId = decodePart(payload.substring(0, sep)),
                        path = decodePart(payload.substring(sep + 1)),
                    )
                }
            }
            raw.startsWith("action:play:") ->
                PlayCollection(decodePart(raw.removePrefix("action:play:")), shuffle = false)
            raw.startsWith("action:shuffle:") ->
                PlayCollection(decodePart(raw.removePrefix("action:shuffle:")), shuffle = true)
            raw.startsWith("track:") -> {
                val payload = raw.removePrefix("track:")
                val sep = payload.indexOf('|')
                if (sep <= 0) null else {
                    TrackInCollection(
                        containerId = decodePart(payload.substring(0, sep)),
                        trackId = decodePart(payload.substring(sep + 1)),
                    )
                }
            }
            raw.startsWith("qtrack:") ->
                QueueTrack(decodePart(raw.removePrefix("qtrack:")))
            raw.startsWith("fresh:") ->
                HomeFreshTrack(decodePart(raw.removePrefix("fresh:")))
            raw.startsWith("strack:") ->
                SearchTrack(decodePart(raw.removePrefix("strack:")))
            else -> null
        }

        private inline fun <T : AutoMediaId> parsePlaylistTriplet(
            rest: String,
            build: (uid: Long, kind: Long, uuid: String) -> T,
        ): T? {
            val first = rest.indexOf(':')
            if (first <= 0) return null
            val second = rest.indexOf(':', first + 1)
            if (second <= first + 1) return null
            val uid = rest.substring(0, first).toLongOrNull() ?: return null
            val kind = rest.substring(first + 1, second).toLongOrNull() ?: return null
            val uuid = decodePart(rest.substring(second + 1))
            return build(uid, kind, uuid)
        }

        internal fun encodePart(value: String): String {
            if (value.isEmpty()) return ""
            val bytes = value.encodeToByteArray()
            val out = StringBuilder(bytes.size)
            for (b in bytes) {
                val c = b.toInt() and 0xFF
                val unreserved = (c in 'a'.code..'z'.code) ||
                    (c in 'A'.code..'Z'.code) ||
                    (c in '0'.code..'9'.code) ||
                    c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                if (unreserved) {
                    out.append(c.toChar())
                } else {
                    out.append('%')
                    out.append(HEX[c ushr 4])
                    out.append(HEX[c and 0x0F])
                }
            }
            return out.toString()
        }

        internal fun decodePart(encoded: String): String {
            if (encoded.isEmpty() || !encoded.contains('%')) return encoded
            val out = ByteArray(encoded.length * 4)
            var outLen = 0
            var i = 0
            while (i < encoded.length) {
                val ch = encoded[i]
                if (ch == '%' && i + 2 < encoded.length) {
                    val hi = hexDigit(encoded[i + 1])
                    val lo = hexDigit(encoded[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        out[outLen++] = ((hi shl 4) or lo).toByte()
                        i += 3
                        continue
                    }
                }
                val chBytes = ch.toString().encodeToByteArray()
                for (b in chBytes) {
                    out[outLen++] = b
                }
                i++
            }
            return out.decodeToString(0, outLen)
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private val HEX = charArrayOf(
            '0', '1', '2', '3', '4', '5', '6', '7',
            '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
        )
    }
}
