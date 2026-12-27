package io.github.audiz.wave.microai

import io.github.audiz.models.FullTrackInfo
import io.github.audiz.wave.OurWaveMode
import io.github.audiz.wave.WaveMoodPhase

internal enum class ScriptClass {
    LATIN,
    CYRILLIC,
    OTHER_NON_LATIN,
}

internal data class LocalTimeContext(
    val month: Int,
    val dayOfMonth: Int,
    val isWeekend: Boolean,
    val dayBucket: Int, // 0=night(00..05), 1=morning(06..11), 2=day(12..17), 3=evening(18..23)
) {
    val hourHistIndex: Int get() = (if (isWeekend) 4 else 0) + dayBucket.coerceIn(0, 3)

    val isWinterHolidaySeason: Boolean
        get() = (month == 12 && dayOfMonth >= 15) || (month == 1 && dayOfMonth <= 14)

    companion object {
        // Howard Hinnant civil calendar conversion avoids JVM/iOS date dependencies in commonMain.
        fun fromEpochMs(epochMs: Long, tzOffsetMs: Long): LocalTimeContext {
            val localSec = floorDiv(epochMs + tzOffsetMs, 1_000L)
            val daysSinceEpoch = floorDiv(localSec, 86_400L)
            val secOfDay = (localSec - daysSinceEpoch * 86_400L).toInt().coerceIn(0, 86_399)
            val hour = secOfDay / 3_600
            val dayBucket = (hour / 6).coerceIn(0, 3)

            // 1970-01-01 was Thursday (day index 4 where Sunday=0, Saturday=6).
            val dow = (((daysSinceEpoch + 4L) % 7L) + 7L).toInt() % 7
            val isWeekend = dow == 0 || dow == 6

            val z = daysSinceEpoch + 719_468L
            val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
            val doe = (z - era * 146_097L).toInt()
            val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val day = doy - (153 * mp + 2) / 5 + 1
            val month = mp + if (mp < 10) 3 else -9
            return LocalTimeContext(
                month = month,
                dayOfMonth = day,
                isWeekend = isWeekend,
                dayBucket = dayBucket,
            )
        }

        private fun floorDiv(x: Long, y: Long): Long {
            var r = x / y
            if ((x xor y) < 0L && r * y != x) r--
            return r
        }
    }
}

internal object MicroAiTextClassifier {
    private val HOLIDAY_REGEX = Regex(
        """\b(?:jingle\s+bells|merry\s+christmas|silent\s+night|feliz\s+navidad|last\s+christmas|santa\s+claus|sleigh\s+ride|winter\s+wonderland|white\s+christmas|all\s+i\s+want\s+for\s+christmas|we\s+wish\s+you\s+a\s+merry|deck\s+the\s+halls|frosty\s+the\s+snowman|rudolph\s+the\s+red|happy\s+new\s+year|let\s+it\s+snow|rockin'?\s+around\s+the\s+christmas\s+tree|carol\s+of\s+the\s+bells|holly\s+jolly\s+christmas|it'?s\s+beginning\s+to\s+look\s+a\s+lot\s+like\s+christmas|driving\s+home\s+for\s+christmas|wonderful\s+christmastime|do\s+they\s+know\s+it'?s\s+christmas|christmas|x-?mas)\b|новый\s+год|новогодн|рождеств|в\s+лесу\s+родилась\s+елочк|дед\s+мороз|снегурочк|с\s+новым\s+годом""",
        RegexOption.IGNORE_CASE,
    )

    fun detectScript(text: String): ScriptClass {
        var latin = 0
        var cyrillic = 0
        var other = 0
        for (ch in text) {
            when {
                ch in 'A'..'Z' || ch in 'a'..'z' || ch in '\u00C0'..'\u024F' -> latin++
                ch in '\u0400'..'\u04FF' -> cyrillic++
                ch.isLetter() -> other++
            }
        }
        return when {
            cyrillic > 0 && cyrillic >= latin && cyrillic >= other -> ScriptClass.CYRILLIC
            other > 0 && other > latin -> ScriptClass.OTHER_NON_LATIN
            else -> ScriptClass.LATIN
        }
    }

    fun isWinterHolidayTrack(track: FullTrackInfo): Boolean {
        val title = track.title.replace('ё', 'е').replace('Ё', 'Е')
        if (HOLIDAY_REGEX.containsMatchIn(title)) return true
        val rawAlbum = track.albums.firstOrNull()?.title?.trim().orEmpty()
        if (rawAlbum.isEmpty()) return false
        // Avoid false-positive "-3.0" penalty on self-titled albums of bands like «Рождество».
        val isSelfTitledArtistAlbum = track.artists.any { artist ->
            artist.name.trim().equals(rawAlbum, ignoreCase = true)
        }
        if (isSelfTitledArtistAlbum) return false
        val album = rawAlbum.replace('ё', 'е').replace('Ё', 'Е')
        return HOLIDAY_REGEX.containsMatchIn(album)
    }

    fun seasonalAdjustment(track: FullTrackInfo, @Suppress("UNUSED_PARAMETER") timeContext: LocalTimeContext): Float {
        if (!isWinterHolidayTrack(track)) return 0f
        return -3.00f
    }
}

internal object MicroAiWeightSpec {
    const val FEATURE_COUNT: Int = 16
    const val MAX_DELTA_WEIGHT: Float = 1.50f
    const val MAX_BIAS: Float = 2.50f
    // Centers base log-odds near empirical listen rates so online updates do not over-penalize positive features on skips.
    const val PRIOR_BIAS: Float = -1.80f

    const val IDX_COS_ACTIVE = 0
    const val IDX_BEST_CLUSTER_SIM = 1
    const val IDX_REPULSION_TWIN = 2
    const val IDX_REPULSION_SUBGENRE = 3
    const val IDX_DISLIKE_SIM = 4
    const val IDX_DIRECT_GRAPH_POS = 5
    const val IDX_ANCHOR_ORIGIN = 6
    const val IDX_FAMILY_MATCH = 7
    const val IDX_ERA_PROXIMITY = 8
    const val IDX_SCRIPT_COMFORT = 9
    const val IDX_ARTIST_AFFINITY = 10
    const val IDX_TRACK_FRESHNESS = 11
    const val IDX_SESSION_COOLDOWN = 12
    const val IDX_IS_FAMILIAR_LIKE = 13
    const val IDX_AI_LEVEL_NORM = 14
    const val IDX_TIME_OF_DAY_AFFINITY = 15

    fun isFeatureActive(
        index: Int,
        mode: OurWaveMode,
        phase: WaveMoodPhase,
        isFocusedArtist: Boolean,
    ): Boolean = when (index) {
        IDX_COS_ACTIVE -> phase != WaveMoodPhase.EXPLORING || mode == OurWaveMode.TRACK
        IDX_ANCHOR_ORIGIN -> phase != WaveMoodPhase.EXPLORING && mode != OurWaveMode.OFFLINE && mode != OurWaveMode.LIBRARY
        IDX_SESSION_COOLDOWN -> !isFocusedArtist
        else -> true
    }

    fun priorWeight(
        index: Int,
        mode: OurWaveMode,
        phase: WaveMoodPhase,
        featureValue: Float = 0f,
    ): Float = when (index) {
        IDX_COS_ACTIVE -> when {
            mode == OurWaveMode.TRACK -> 3.10f
            phase == WaveMoodPhase.EXPLORING -> 0f
            else -> 2.60f
        }
        IDX_BEST_CLUSTER_SIM -> when {
            mode == OurWaveMode.TRACK || phase == WaveMoodPhase.LOCKED -> 0.25f
            phase == WaveMoodPhase.SHIFTING -> 0.65f
            else -> 1.15f
        }
        IDX_REPULSION_TWIN -> -3.40f
        IDX_REPULSION_SUBGENRE -> -2.30f
        IDX_DISLIKE_SIM -> -2.80f
        IDX_DIRECT_GRAPH_POS -> 1.40f
        IDX_ANCHOR_ORIGIN -> if (phase != WaveMoodPhase.EXPLORING && mode != OurWaveMode.OFFLINE && mode != OurWaveMode.LIBRARY) 0.65f else 0f
        IDX_FAMILY_MATCH -> if (mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY) 1.10f else 0.75f
        IDX_ERA_PROXIMITY -> 0.55f
        IDX_SCRIPT_COMFORT -> 0.85f
        IDX_ARTIST_AFFINITY -> if (mode == OurWaveMode.DISCOVER && featureValue > 0f) -0.85f else 1.25f
        IDX_TRACK_FRESHNESS -> 1.80f
        IDX_SESSION_COOLDOWN -> -2.20f
        IDX_IS_FAMILIAR_LIKE -> when (mode) {
            OurWaveMode.DISCOVER -> -4.50f
            OurWaveMode.OFFLINE, OurWaveMode.LIBRARY -> 1.20f
            else -> 0.45f
        }
        IDX_AI_LEVEL_NORM -> -0.85f
        IDX_TIME_OF_DAY_AFFINITY -> 0.30f
        else -> 0f
    }

    fun effectiveWeight(
        index: Int,
        mode: OurWaveMode,
        phase: WaveMoodPhase,
        isFocusedArtist: Boolean,
        deltaW: Float,
        featureValue: Float = 0f,
    ): Float {
        if (!isFeatureActive(index, mode, phase, isFocusedArtist)) return 0f
        val clampedDelta = deltaW.coerceIn(-MAX_DELTA_WEIGHT, MAX_DELTA_WEIGHT)
        val raw = priorWeight(index, mode, phase, featureValue) + clampedDelta
        return when (index) {
            IDX_COS_ACTIVE -> raw.coerceAtLeast(0.80f)
            IDX_BEST_CLUSTER_SIM -> raw.coerceAtLeast(0.00f)
            IDX_REPULSION_TWIN -> raw.coerceAtMost(-1.50f)
            IDX_REPULSION_SUBGENRE -> raw.coerceAtMost(-0.80f)
            IDX_DISLIKE_SIM -> raw.coerceAtMost(-1.00f)
            IDX_DIRECT_GRAPH_POS -> raw.coerceAtLeast(0.00f)
            IDX_ANCHOR_ORIGIN -> raw.coerceAtLeast(0.00f)
            IDX_FAMILY_MATCH -> raw.coerceAtLeast(0.00f)
            IDX_ERA_PROXIMITY -> raw.coerceAtLeast(0.00f)
            IDX_SCRIPT_COMFORT -> raw.coerceAtLeast(0.20f)
            IDX_ARTIST_AFFINITY -> if (mode == OurWaveMode.DISCOVER && featureValue > 0f) {
                raw.coerceAtMost(-0.20f)
            } else {
                raw.coerceAtLeast(0.20f)
            }
            IDX_TRACK_FRESHNESS -> raw.coerceAtLeast(0.60f)
            IDX_SESSION_COOLDOWN -> raw.coerceAtMost(-0.80f)
            IDX_TIME_OF_DAY_AFFINITY -> raw.coerceAtLeast(0.00f)
            else -> raw
        }
    }

    /**
     * Chain-rule projection for loss gradient steps: stops pushing deltaW deeper into a dead zone
     * once effectiveWeight hits an active mode-aware invariant floor or ceiling.
     */
    fun projectLossStep(
        index: Int,
        mode: OurWaveMode,
        phase: WaveMoodPhase,
        isFocusedArtist: Boolean,
        curDelta: Float,
        lossStep: Float,
        featureValue: Float = 0f,
    ): Float {
        if (!isFeatureActive(index, mode, phase, isFocusedArtist) || lossStep == 0f) return 0f
        val clampedCur = curDelta.coerceIn(-MAX_DELTA_WEIGHT, MAX_DELTA_WEIGHT)
        val prior = priorWeight(index, mode, phase, featureValue)
        val rawCur = prior + clampedCur
        val effCur = effectiveWeight(index, mode, phase, isFocusedArtist, clampedCur, featureValue)
        if (lossStep < 0f && rawCur <= effCur) {
            val effNext = effectiveWeight(index, mode, phase, isFocusedArtist, clampedCur + lossStep, featureValue)
            if (effNext == effCur) return 0f
        }
        if (lossStep > 0f && rawCur >= effCur) {
            val effNext = effectiveWeight(index, mode, phase, isFocusedArtist, clampedCur + lossStep, featureValue)
            if (effNext == effCur) return 0f
        }
        val nextClamped = (clampedCur + lossStep).coerceIn(-MAX_DELTA_WEIGHT, MAX_DELTA_WEIGHT)
        val rawNext = prior + nextClamped
        val effNext = effectiveWeight(index, mode, phase, isFocusedArtist, nextClamped, featureValue)
        return when {
            lossStep < 0f && rawCur >= effCur && rawNext < effNext -> (effNext - prior) - clampedCur
            lossStep > 0f && rawCur <= effCur && rawNext > effNext -> (effNext - prior) - clampedCur
            else -> nextClamped - clampedCur
        }
    }
}

internal data class MicroAiScoreBreakdown(
    val logit: Float,
    val bias: Float,
    val seasonalAdj: Float,
    val features: FloatArray,
    val contributions: FloatArray,
    val aiLevel: Int,
    val bestClusterIndex: Int,
    val isOov: Boolean,
    val tasteDirAdj: Float = 0f,
    val priorScore: Float = logit,
    val personalOffset: Float = 0f,
)
