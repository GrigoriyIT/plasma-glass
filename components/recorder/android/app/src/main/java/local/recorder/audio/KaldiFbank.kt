package local.recorder.audio

import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow

/**
 * Kaldi-compatible 80-bin log-mel filterbank, matching kaldi-native-fbank's defaults
 * (the features the CAM++ speaker model was trained on):
 * 25 ms / 10 ms frames, dither 0, DC removal, pre-emphasis 0.97, Povey window,
 * FFT padded to 512, 80 mel bins over 20..8000 Hz, natural log with an epsilon floor.
 *
 * Getting any of these wrong shifts the embedding; the output is checked numerically
 * against golden values from kaldi-native-fbank in KaldiFbankTest.
 */
class KaldiFbank(
    private val sampleRate: Int = 16_000,
    private val numBins: Int = 80,
) {
    private val frameLength = (sampleRate * 25) / 1000      // 400
    private val frameShift = (sampleRate * 10) / 1000       // 160
    private val fftSize = roundUpToPow2(frameLength)        // 512
    private val preemph = 0.97f
    private val epsilon = 1.1920929e-7f                     // FLT_EPSILON (kaldi mel floor)

    private val window = FloatArray(frameLength) { i ->
        // Povey window: (0.5 - 0.5 cos(2πi/(N-1)))^0.85
        (0.5 - 0.5 * cos(2.0 * Math.PI * i / (frameLength - 1))).pow(0.85).toFloat()
    }
    private val melBanks = buildMelBanks()                  // [numBins] of (firstBin, weights)

    /** Raw PCM float in [-1,1] → [numFrames][numBins] log-mel features (snip_edges). */
    fun compute(samples: FloatArray): Array<FloatArray> {
        if (samples.size < frameLength) return emptyArray()
        val numFrames = 1 + (samples.size - frameLength) / frameShift
        val out = Array(numFrames) { FloatArray(numBins) }
        val buf = FloatArray(fftSize)
        val re = FloatArray(fftSize)
        val im = FloatArray(fftSize)
        for (f in 0 until numFrames) {
            val start = f * frameShift
            // copy frame
            for (i in 0 until frameLength) buf[i] = samples[start + i]
            // remove DC offset
            var mean = 0f
            for (i in 0 until frameLength) mean += buf[i]
            mean /= frameLength
            for (i in 0 until frameLength) buf[i] -= mean
            // pre-emphasis (kaldi: from the end; first sample uses itself)
            for (i in frameLength - 1 downTo 1) buf[i] -= preemph * buf[i - 1]
            buf[0] -= preemph * buf[0]
            // window, then zero-pad to fftSize
            for (i in 0 until frameLength) re[i] = buf[i] * window[i]
            for (i in frameLength until fftSize) re[i] = 0f
            java.util.Arrays.fill(im, 0f)
            // FFT
            fft(re, im)
            // power spectrum + mel filterbank + log
            val frame = out[f]
            for (m in 0 until numBins) {
                val mb = melBanks[m]
                var energy = 0f
                for (j in mb.weights.indices) {
                    val k = mb.firstBin + j
                    val p = re[k] * re[k] + im[k] * im[k]
                    energy += mb.weights[j] * p
                }
                frame[m] = ln(if (energy < epsilon) epsilon else energy)
            }
        }
        return out
    }

    private class MelBank(val firstBin: Int, val weights: FloatArray)

    private fun melScale(freq: Float): Float = 1127f * ln(1f + freq / 700f)

    private fun buildMelBanks(): Array<MelBank> {
        val numFftBins = fftSize / 2 + 1                    // 257
        val binWidth = sampleRate.toFloat() / fftSize       // 31.25 Hz
        val lowFreq = 20f
        val highFreq = sampleRate / 2f                      // 8000 (high_freq=0 => nyquist)
        val melLow = melScale(lowFreq)
        val melHigh = melScale(highFreq)
        val delta = (melHigh - melLow) / (numBins + 1)
        return Array(numBins) { m ->
            val leftMel = melLow + m * delta
            val centerMel = melLow + (m + 1) * delta
            val rightMel = melLow + (m + 2) * delta
            var first = -1
            val w = ArrayList<Float>()
            for (k in 0 until numFftBins) {
                val mel = melScale(k * binWidth)
                if (mel <= leftMel || mel >= rightMel) {
                    if (first >= 0) break else continue
                }
                val weight = if (mel <= centerMel) {
                    (mel - leftMel) / (centerMel - leftMel)
                } else {
                    (rightMel - mel) / (rightMel - centerMel)
                }
                if (first < 0) first = k
                w.add(weight)
            }
            MelBank(if (first < 0) 0 else first, w.toFloatArray())
        }
    }

    /** In-place iterative radix-2 FFT; size must be a power of two. */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) { val tr = re[i]; re[i] = re[j]; re[j] = tr; val ti = im[i]; im[i] = im[j]; im[j] = ti }
        }
        var len = 2
        while (len <= n) {
            val ang = -2.0 * Math.PI / len
            val wr = cos(ang).toFloat()
            val wi = kotlin.math.sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var curR = 1f; var curI = 0f
                for (k in 0 until len / 2) {
                    val uR = re[i + k]; val uI = im[i + k]
                    val vR = re[i + k + len / 2] * curR - im[i + k + len / 2] * curI
                    val vI = re[i + k + len / 2] * curI + im[i + k + len / 2] * curR
                    re[i + k] = uR + vR; im[i + k] = uI + vI
                    re[i + k + len / 2] = uR - vR; im[i + k + len / 2] = uI - vI
                    val nR = curR * wr - curI * wi; curI = curR * wi + curI * wr; curR = nR
                }
                i += len
            }
            len = len shl 1
        }
    }

    private fun roundUpToPow2(x: Int): Int { var n = 1; while (n < x) n = n shl 1; return n }
}
