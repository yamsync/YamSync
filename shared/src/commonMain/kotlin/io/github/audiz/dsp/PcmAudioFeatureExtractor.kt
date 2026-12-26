package io.github.audiz.dsp

import io.github.audiz.synchronized
import kotlinx.serialization.Serializable
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Serializable
data class TrackAudioFeatures(
    val energy: Float,
    val crestDb: Float,
    val bassRatio: Float,
    val midRatio: Float,
    val highRatio: Float,
    val analyzedSeconds: Float,
) {
    fun isValid(): Boolean =
        energy.isFinite() && energy in 0f..1f &&
            crestDb.isFinite() && crestDb in 0f..36f &&
            bassRatio.isFinite() && bassRatio in 0f..1f &&
            midRatio.isFinite() && midRatio in 0f..1f &&
            highRatio.isFinite() && highRatio in 0f..1f &&
            analyzedSeconds.isFinite() && analyzedSeconds > 0f
}

/**
 * Streaming single-pass acoustic feature extractor for raw 16-bit PCM before EQ/volume scaling.
 * Computes 3-band spectral balance (low < 250 Hz, mid 250..2500 Hz, high > 2500 Hz),
 * active-window crest factor, and a normalized energy estimate with zero per-chunk allocations.
 */
class PcmAudioFeatureExtractor(
    sampleRateHz: Int = 44100,
    channels: Int = 2,
) {
    private val lock = Any()

    private var sampleRate: Int = sampleRateHz.coerceIn(8000, 192000)
    private var channelCount: Int = channels.coerceIn(1, 2)
    private var alphaLow: Double = computeAlpha(LOW_CUTOFF_HZ, sampleRate)
    private var alphaMid: Double = computeAlpha(MID_CUTOFF_HZ, sampleRate)
    private var windowSizeSamples: Int = (sampleRate / WINDOWS_PER_SECOND).coerceAtLeast(128)

    private var lpLow: Double = 0.0
    private var lpMid: Double = 0.0

    private var totalSamples: Long = 0L
    private var sumSqLow: Double = 0.0
    private var sumSqMid: Double = 0.0
    private var sumSqHigh: Double = 0.0

    private var winSamples: Int = 0
    private var winSumSq: Double = 0.0
    private var winPeak: Double = 0.0

    private var activeWindows: Long = 0L
    private var sumWinCrestDb: Double = 0.0
    private var sumWinRmsDb: Double = 0.0

    fun reset(sampleRateHz: Int = sampleRate, channels: Int = channelCount) {
        synchronized(lock) {
            sampleRate = sampleRateHz.coerceIn(8000, 192000)
            channelCount = channels.coerceIn(1, 2)
            alphaLow = computeAlpha(LOW_CUTOFF_HZ, sampleRate)
            alphaMid = computeAlpha(MID_CUTOFF_HZ, sampleRate)
            windowSizeSamples = (sampleRate / WINDOWS_PER_SECOND).coerceAtLeast(128)
            lpLow = 0.0
            lpMid = 0.0
            totalSamples = 0L
            sumSqLow = 0.0
            sumSqMid = 0.0
            sumSqHigh = 0.0
            winSamples = 0
            winSumSq = 0.0
            winPeak = 0.0
            activeWindows = 0L
            sumWinCrestDb = 0.0
            sumWinRmsDb = 0.0
        }
    }

    fun feedPcm16(buffer: ByteArray, bytesRead: Int) {
        if (bytesRead <= 0) return
        val safeLen = bytesRead.coerceAtMost(buffer.size)
        synchronized(lock) {
            if (channelCount == 2) {
                val limit = safeLen - (safeLen % 4)
                var i = 0
                while (i < limit) {
                    val left = (buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)
                    val right = (buffer[i + 3].toInt() shl 8) or (buffer[i + 2].toInt() and 0xFF)
                    processMonoSample((left + right) * INV_STEREO_INT16)
                    i += 4
                }
            } else {
                val limit = safeLen - (safeLen % 2)
                var i = 0
                while (i < limit) {
                    val sample = (buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)
                    processMonoSample(sample * INV_MONO_INT16)
                    i += 2
                }
            }
        }
    }

    fun feedPcm16Shorts(samples: ShortArray, sampleCount: Int) {
        if (sampleCount <= 0) return
        val safeLen = sampleCount.coerceAtMost(samples.size)
        synchronized(lock) {
            if (channelCount == 2) {
                val limit = safeLen - (safeLen % 2)
                var i = 0
                while (i < limit) {
                    val mono = (samples[i].toInt() + samples[i + 1].toInt()) * INV_STEREO_INT16
                    processMonoSample(mono)
                    i += 2
                }
            } else {
                var i = 0
                while (i < safeLen) {
                    processMonoSample(samples[i].toInt() * INV_MONO_INT16)
                    i += 1
                }
            }
        }
    }

    fun snapshotIfReady(minSeconds: Float = DEFAULT_MIN_ANALYZED_SECONDS): TrackAudioFeatures? {
        synchronized(lock) {
            if (sampleRate <= 0) return null
            val seconds = totalSamples.toDouble() / sampleRate.toDouble()
            if (seconds < minSeconds.toDouble()) return null

            var effActiveWindows = activeWindows
            var effSumCrest = sumWinCrestDb
            var effSumRms = sumWinRmsDb
            if (winSamples >= windowSizeSamples / 2) {
                val meanSq = winSumSq / winSamples.toDouble()
                if (meanSq >= ACTIVE_WINDOW_MIN_MEAN_SQ && winPeak > 0.0) {
                    val rms = sqrt(meanSq)
                    effActiveWindows += 1L
                    effSumCrest += (20.0 * log10(winPeak / rms)).coerceIn(0.0, MAX_CREST_DB)
                    effSumRms += (20.0 * log10(rms)).coerceIn(MIN_RMS_DB, 0.0)
                }
            }
            if (effActiveWindows <= 0L) return null

            val totalBandSq = sumSqLow + sumSqMid + sumSqHigh
            if (totalBandSq <= 1e-12) return null

            val bass = (sumSqLow / totalBandSq).coerceIn(0.0, 1.0)
            val mid = (sumSqMid / totalBandSq).coerceIn(0.0, 1.0)
            val high = (sumSqHigh / totalBandSq).coerceIn(0.0, 1.0)

            val meanCrestDb = (effSumCrest / effActiveWindows.toDouble()).coerceIn(0.0, MAX_CREST_DB)
            val meanRmsDb = (effSumRms / effActiveWindows.toDouble()).coerceIn(MIN_RMS_DB, 0.0)

            val densityFromCrest = ((20.0 - meanCrestDb) / 14.0).coerceIn(0.0, 1.0)
            val loudnessDrive = ((meanRmsDb + 32.0) / 24.0).coerceIn(0.0, 1.0)
            val spectralDrive = (bass * 0.55 + high * 0.45).coerceIn(0.0, 1.0)
            val energy = (0.50 * densityFromCrest + 0.35 * loudnessDrive + 0.15 * spectralDrive).coerceIn(0.0, 1.0)

            return TrackAudioFeatures(
                energy = round3(energy),
                crestDb = round2(meanCrestDb),
                bassRatio = round3(bass),
                midRatio = round3(mid),
                highRatio = round3(high),
                analyzedSeconds = round1(seconds),
            )
        }
    }

    private fun processMonoSample(m: Double) {
        lpLow += alphaLow * (m - lpLow)
        lpMid += alphaMid * (m - lpMid)
        val low = lpLow
        val mid = lpMid - lpLow
        val high = m - lpMid

        sumSqLow += low * low
        sumSqMid += mid * mid
        sumSqHigh += high * high

        val absM = abs(m)
        if (absM > winPeak) winPeak = absM
        winSumSq += m * m
        winSamples += 1
        totalSamples += 1L

        if (winSamples >= windowSizeSamples) {
            flushActiveWindow()
        }
    }

    private fun flushActiveWindow() {
        val meanSq = winSumSq / winSamples.toDouble()
        if (meanSq >= ACTIVE_WINDOW_MIN_MEAN_SQ && winPeak > 0.0) {
            val rms = sqrt(meanSq)
            val crest = (20.0 * log10(winPeak / rms)).coerceIn(0.0, MAX_CREST_DB)
            val rmsDb = (20.0 * log10(rms)).coerceIn(MIN_RMS_DB, 0.0)
            activeWindows += 1L
            sumWinCrestDb += crest
            sumWinRmsDb += rmsDb
        }
        winSamples = 0
        winSumSq = 0.0
        winPeak = 0.0
    }

    companion object {
        const val DEFAULT_MIN_ANALYZED_SECONDS = 15f
        private const val LOW_CUTOFF_HZ = 250.0
        private const val MID_CUTOFF_HZ = 2500.0
        private const val WINDOWS_PER_SECOND = 5
        private const val INV_MONO_INT16 = 1.0 / 32768.0
        private const val INV_STEREO_INT16 = 1.0 / 65536.0
        // -55 dBFS threshold skips silence intros/outros so active crest factor reflects musical content.
        private const val ACTIVE_WINDOW_MIN_MEAN_SQ = 3.16227766e-6
        private const val MIN_RMS_DB = -55.0
        private const val MAX_CREST_DB = 30.0

        private fun computeAlpha(cutoffHz: Double, sampleRateHz: Int): Double =
            1.0 - exp(-2.0 * PI * cutoffHz / sampleRateHz.toDouble())

        private fun round1(v: Double): Float = ((v * 10.0).roundToInt() / 10.0).toFloat()
        private fun round2(v: Double): Float = ((v * 100.0).roundToInt() / 100.0).toFloat()
        private fun round3(v: Double): Float = ((v * 1000.0).roundToInt() / 1000.0).toFloat()
    }
}
