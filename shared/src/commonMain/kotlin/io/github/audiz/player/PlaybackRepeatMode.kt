package io.github.audiz.player

enum class PlaybackRepeatMode {
    OFF,
    ALL,
    ONE;

    fun next(): PlaybackRepeatMode = when (this) {
        OFF -> ALL
        ALL -> ONE
        ONE -> OFF
    }

    companion object {
        val DEFAULT: PlaybackRepeatMode = ALL

        fun fromConfigValue(raw: String?): PlaybackRepeatMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DEFAULT
    }
}
