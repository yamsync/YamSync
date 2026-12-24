package io.github.audiz.wave.microai

import io.github.audiz.currentTimeMillis
import io.github.audiz.synchronized
import io.github.audiz.wave.OurWaveMode
import kotlin.random.Random

internal enum class WavePoolArm(val id: String) {
    LEGACY_RADIO("legacy_radio"),
    VECTOR_CATALOG("vector_catalog"),
}

internal enum class WavePoolExperimentMode {
    SWITCHBACK,
    VECTOR_CATALOG_ONLY,
    LEGACY_RADIO_ONLY,
}

internal data class SwitchbackAssignment(
    val experimentName: String?,
    val arm: WavePoolArm,
    val blockId: String?,
    val pairIndex: Int = 0,
)

// Paired mini-block Switchback (10 outcomes or >=6 on session boundary) keeps 50/50 balance across time-of-day.
internal class WaveSwitchbackController(
    private val experimentMode: WavePoolExperimentMode = WavePoolExperimentMode.SWITCHBACK,
    private val blockSize: Int = DEFAULT_BLOCK_SIZE,
    private val minSessionRotateOutcomes: Int = MIN_SESSION_ROTATE_OUTCOMES,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val random: Random = Random.Default,
) {
    private val lock = Any()
    private var pairIndex: Int = 0
    private var slotInPair: Int = 0
    private var pairFirstArm: WavePoolArm = pickInitialArm()
    private var blockIndex: Int = 0
    private var outcomesInBlock: Int = 0
    private var currentBlockId: String = newBlockId(0)

    private fun pickInitialArm(): WavePoolArm =
        if (random.nextBoolean()) WavePoolArm.VECTOR_CATALOG else WavePoolArm.LEGACY_RADIO

    private fun activeArmLocked(): WavePoolArm =
        if (slotInPair == 0) pairFirstArm else opposite(pairFirstArm)

    private fun opposite(arm: WavePoolArm): WavePoolArm =
        if (arm == WavePoolArm.VECTOR_CATALOG) WavePoolArm.LEGACY_RADIO else WavePoolArm.VECTOR_CATALOG

    private fun newBlockId(idx: Int): String = "sb_${nowMs() / 1000L}_$idx"

    private fun advanceBlockLocked() {
        blockIndex++
        outcomesInBlock = 0
        if (slotInPair == 0) {
            slotInPair = 1
        } else {
            slotInPair = 0
            pairIndex++
            pairFirstArm = pickInitialArm()
        }
        currentBlockId = newBlockId(blockIndex)
    }

    fun currentAssignment(
        mode: OurWaveMode,
        mapAvailable: Boolean,
    ): SwitchbackAssignment {
        if (!mapAvailable || mode == OurWaveMode.OFFLINE || mode == OurWaveMode.AI_PROMPT) {
            return SwitchbackAssignment(
                experimentName = null,
                arm = WavePoolArm.LEGACY_RADIO,
                blockId = null,
            )
        }
        return when (experimentMode) {
            WavePoolExperimentMode.VECTOR_CATALOG_ONLY -> SwitchbackAssignment(
                experimentName = null,
                arm = WavePoolArm.VECTOR_CATALOG,
                blockId = null,
            )
            WavePoolExperimentMode.LEGACY_RADIO_ONLY -> SwitchbackAssignment(
                experimentName = null,
                arm = WavePoolArm.LEGACY_RADIO,
                blockId = null,
            )
            WavePoolExperimentMode.SWITCHBACK -> synchronized(lock) {
                SwitchbackAssignment(
                    experimentName = EXPERIMENT_NAME,
                    arm = activeArmLocked(),
                    blockId = currentBlockId,
                    pairIndex = pairIndex,
                )
            }
        }
    }

    fun onEvaluatedOutcome(armId: String?) {
        if (experimentMode != WavePoolExperimentMode.SWITCHBACK || armId.isNullOrBlank()) return
        synchronized(lock) {
            if (armId != activeArmLocked().id) return@synchronized
            outcomesInBlock++
            if (outcomesInBlock >= blockSize) {
                advanceBlockLocked()
            }
        }
    }

    fun onNewSessionStarted() {
        if (experimentMode != WavePoolExperimentMode.SWITCHBACK) return
        synchronized(lock) {
            if (outcomesInBlock >= minSessionRotateOutcomes) {
                advanceBlockLocked()
            }
        }
    }

    companion object {
        const val EXPERIMENT_NAME: String = "sb_v1_vec_catalog_vs_radio"
        const val DEFAULT_BLOCK_SIZE: Int = 10
        const val MIN_SESSION_ROTATE_OUTCOMES: Int = 6
    }
}
