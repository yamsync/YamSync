package io.github.audiz.dsp

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PcmAudioFeatureExtractorTest {

    private fun makeStereoSinePcm16(
        freqHz: Double,
        seconds: Double,
        amplitude: Double = 0.5,
        sampleRate: Int = 44100,
    ): ByteArray {
        val frames = (sampleRate * seconds).roundToInt()
        val buf = ByteArray(frames * 4)
        var off = 0
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRate) * amplitude * 32767.0)
                .roundToInt()
                .coerceIn(-32768, 32767)
            val lo = (s and 0xFF).toByte()
            val hi = ((s shr 8) and 0xFF).toByte()
            buf[off++] = lo
            buf[off++] = hi
            buf[off++] = lo
            buf[off++] = hi
        }
        return buf
    }

    @Test
    fun `separates low, mid, and high frequency sine waves across three bands`() {
        val lowExt = PcmAudioFeatureExtractor(44100, 2)
        lowExt.feedPcm16(makeStereoSinePcm16(100.0, 16.0), 44100 * 16 * 4)
        val lowFeat = assertNotNull(lowExt.snapshotIfReady())
        assertTrue(lowFeat.bassRatio > 0.70f, "Expected dominant bassRatio for 100 Hz, got $lowFeat")

        val midExt = PcmAudioFeatureExtractor(44100, 2)
        midExt.feedPcm16(makeStereoSinePcm16(1000.0, 16.0), 44100 * 16 * 4)
        val midFeat = assertNotNull(midExt.snapshotIfReady())
        assertTrue(midFeat.midRatio > 0.55f, "Expected dominant midRatio for 1 kHz, got $midFeat")

        val highExt = PcmAudioFeatureExtractor(44100, 2)
        highExt.feedPcm16(makeStereoSinePcm16(8000.0, 16.0), 44100 * 16 * 4)
        val highFeat = assertNotNull(highExt.snapshotIfReady())
        assertTrue(highFeat.highRatio > 0.75f, "Expected dominant highRatio for 8 kHz, got $highFeat")
    }

    @Test
    fun `distinguishes dense compressed drive from sparse dynamic acoustic signal`() {
        val sampleRate = 44100
        val frames = sampleRate * 16

        // Dense loud square-like signal: low crest factor, high RMS -> high energy.
        val denseShorts = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val v: Short = if (sin(2.0 * PI * 180.0 * i / sampleRate) >= 0.0) 24000 else -24000
            denseShorts[i * 2] = v
            denseShorts[i * 2 + 1] = v
        }
        val denseExt = PcmAudioFeatureExtractor(sampleRate, 2)
        denseExt.feedPcm16Shorts(denseShorts, denseShorts.size)
        val dense = assertNotNull(denseExt.snapshotIfReady())

        // Sparse plucked impulse every 200 ms with fast exponential decay -> high crest factor, low energy.
        val sparseShorts = ShortArray(frames * 2)
        val period = sampleRate / 5
        for (i in 0 until frames) {
            val posInPeriod = i % period
            val env = kotlin.math.exp(-posInPeriod / 180.0)
            val s = (sin(2.0 * PI * 660.0 * i / sampleRate) * env * 12000.0)
                .roundToInt()
                .coerceIn(-32768, 32767)
                .toShort()
            sparseShorts[i * 2] = s
            sparseShorts[i * 2 + 1] = s
        }
        val sparseExt = PcmAudioFeatureExtractor(sampleRate, 2)
        sparseExt.feedPcm16Shorts(sparseShorts, sparseShorts.size)
        val sparse = assertNotNull(sparseExt.snapshotIfReady())

        assertTrue(dense.crestDb < 4.0f, "Dense signal should have very low crest dB, got $dense")
        assertTrue(sparse.crestDb > 12.0f, "Sparse plucked signal should have high crest dB, got $sparse")
        assertTrue(
            dense.energy > sparse.energy + 0.35f,
            "Dense energy (${dense.energy}) must exceed sparse energy (${sparse.energy}) by >0.35",
        )
    }

    @Test
    fun `requires minimum duration and clears state on reset`() {
        val ext = PcmAudioFeatureExtractor(44100, 2)
        val shortPcm = makeStereoSinePcm16(440.0, 5.0)
        ext.feedPcm16(shortPcm, shortPcm.size)
        assertNull(ext.snapshotIfReady(), "5s sample must be below default 15s threshold")

        val longPcm = makeStereoSinePcm16(440.0, 12.0)
        ext.feedPcm16(longPcm, longPcm.size)
        assertNotNull(ext.snapshotIfReady(), "5s + 12s = 17s must produce snapshot")

        ext.reset()
        assertNull(ext.snapshotIfReady(), "Reset extractor must return null until re-fed")
    }
}
