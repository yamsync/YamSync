package io.github.audiz.wave.microai

import io.github.audiz.currentTimeMillis
import io.github.audiz.synchronized
import io.github.audiz.wave.OurWaveMode
import kotlin.random.Random

internal enum class WavePoolArm(val id: String) {
    LEGACY_RADIO("legacy_radio"),
    VECTOR_CATALOG("vector_catalog"),
    REMOTE_SERVER("remote_server"),
}

internal enum class WavePoolExperimentMode {
    SWITCHBACK,
    VECTOR_CATALOG_ONLY,
    LEGACY_RADIO_ONLY,
    REMOTE_SERVER_ONLY,
}

internal data class SwitchbackAssignment(
    val experimentName: String?,
    val arm: WavePoolArm,
    val blockId: String?,
    val pairIndex: Int = 0,
)

internal class WaveSwitchbackController(
    private val experimentMode: WavePoolExperimentMode = WavePoolExperimentMode.SWITCHBACK,
    private val blockSize: Int = DEFAULT_BLOCK_SIZE,
    private val minSessionRotateOutcomes: Int = MIN_SESSION_ROTATE_OUTCOMES,
    private val nowMs: () -> Long = ::currentTimeMillis,
    private val random: Random = Random.Default,
) {
    private val lock = Any()
    private var serverPairMode: Boolean = false
    private var pairIndex: Int = 0
    private var slotInPair: Int = 0
    private var pairFirstArm: WavePoolArm = pickInitialArm(remoteEnabled = false)
    private var blockIndex: Int = 0
    private var outcomesInBlock: Int = 0
    private var currentBlockId: String = newBlockId(0)

    private fun pickInitialArm(remoteEnabled: Boolean): WavePoolArm = if (remoteEnabled) {
        if (random.nextBoolean()) WavePoolArm.REMOTE_SERVER else WavePoolArm.VECTOR_CATALOG
    } else {
        if (random.nextBoolean()) WavePoolArm.VECTOR_CATALOG else WavePoolArm.LEGACY_RADIO
    }

    private fun activeArmLocked(): WavePoolArm =
        if (slotInPair == 0) pairFirstArm else opposite(pairFirstArm, serverPairMode)

    private fun opposite(arm: WavePoolArm, remoteEnabled: Boolean): WavePoolArm = if (remoteEnabled) {
        if (arm == WavePoolArm.REMOTE_SERVER) WavePoolArm.VECTOR_CATALOG else WavePoolArm.REMOTE_SERVER
    } else {
        if (arm == WavePoolArm.VECTOR_CATALOG) WavePoolArm.LEGACY_RADIO else WavePoolArm.VECTOR_CATALOG
    }

    private fun newBlockId(idx: Int): String = "sb_${nowMs() / 1000L}_$idx"

    private fun syncPairModeLocked(remoteEnabled: Boolean) {
        if (serverPairMode == remoteEnabled) return
        serverPairMode = remoteEnabled
        pairIndex = 0
        slotInPair = 0
        outcomesInBlock = 0
        blockIndex++
        pairFirstArm = pickInitialArm(remoteEnabled)
        currentBlockId = newBlockId(blockIndex)
    }

    private fun advanceBlockLocked() {
        blockIndex++
        outcomesInBlock = 0
        if (slotInPair == 0) {
            slotInPair = 1
        } else {
            slotInPair = 0
            pairIndex++
            pairFirstArm = pickInitialArm(serverPairMode)
        }
        currentBlockId = newBlockId(blockIndex)
    }

    fun currentAssignment(
        mode: OurWaveMode,
        mapAvailable: Boolean,
        remoteServerAvailable: Boolean = false,
        remoteAbTestEnabled: Boolean = true,
    ): SwitchbackAssignment {
        if (mode == OurWaveMode.OFFLINE || mode == OurWaveMode.LIBRARY || mode == OurWaveMode.LIBRARY_PLUS_ONE) {
            return SwitchbackAssignment(
                experimentName = null,
                arm = WavePoolArm.LEGACY_RADIO,
                blockId = null,
            )
        }
        if (!mapAvailable) {
            return SwitchbackAssignment(
                experimentName = null,
                arm = if (remoteServerAvailable) WavePoolArm.REMOTE_SERVER else WavePoolArm.LEGACY_RADIO,
                blockId = null,
            )
        }
        if (experimentMode == WavePoolExperimentMode.SWITCHBACK && remoteServerAvailable && !remoteAbTestEnabled) {
            return SwitchbackAssignment(
                experimentName = null,
                arm = WavePoolArm.REMOTE_SERVER,
                blockId = null,
            )
        }
        return when (experimentMode) {
            WavePoolExperimentMode.REMOTE_SERVER_ONLY -> SwitchbackAssignment(
                experimentName = null,
                arm = if (remoteServerAvailable) WavePoolArm.REMOTE_SERVER else WavePoolArm.VECTOR_CATALOG,
                blockId = null,
            )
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
                syncPairModeLocked(remoteServerAvailable)
                SwitchbackAssignment(
                    experimentName = if (serverPairMode) SERVER_EXPERIMENT_NAME else EXPERIMENT_NAME,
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
        const val SERVER_EXPERIMENT_NAME: String = "sb_v2_server_vs_local"
        const val DEFAULT_BLOCK_SIZE: Int = 10
        const val MIN_SESSION_ROTATE_OUTCOMES: Int = 6
    }
}
