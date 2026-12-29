package io.github.audiz.download

enum class AutoSaveToDiskMode(val key: String) {
    OFF("off"),
    EXTERNAL_LIKES_ONLY("external_likes_only"),
    LISTENED_80("listened_80"),
    ALL("all");

    val savesPlaybackStream: Boolean
        get() = this == LISTENED_80 || this == ALL

    val savesListenedPlayback: Boolean
        get() = this == LISTENED_80

    val savesExternalExclusiveLikes: Boolean
        get() = this != OFF

    companion object {
        fun fromConfig(
            rawMode: String?,
            legacyRecordToDisk: Boolean?,
            legacyOnlyListened: Boolean?,
        ): AutoSaveToDiskMode {
            val normalized = rawMode?.trim()?.lowercase()
            if (!normalized.isNullOrEmpty()) {
                entries.firstOrNull { it.key == normalized }?.let { return it }
            }
            return when {
                legacyRecordToDisk == true && legacyOnlyListened == true -> LISTENED_80
                legacyRecordToDisk == true -> ALL
                else -> OFF
            }
        }
    }
}
