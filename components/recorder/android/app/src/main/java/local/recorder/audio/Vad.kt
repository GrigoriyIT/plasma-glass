package local.recorder.audio

/**
 * Stage-1 voice-activity detector: energy + zero-crossing gate over short frames,
 * with hangover so a session does not snap shut on a breath between phrases.
 *
 * This is deliberately simple and runs for ~nothing on the CPU. It only answers
 * "is there speech right now?" — the owner-presence gate and a learned model
 * (Silero) come in stage 2 and replace [isSpeech] without touching the session logic.
 */
class Vad(
    private val sampleRate: Int = 16_000,
    /** Frame length in ms; 20–30 ms is the usual VAD granularity. */
    frameMs: Int = 20,
) {
    val frameSamples: Int = sampleRate * frameMs / 1000

    // Speech vs. noise thresholds. Tuned conservatively; refined on-device later.
    private val rmsThreshold = 500.0          // PCM16 RMS floor for "something is here"
    private val zcrLow = 0.02                 // voiced speech has moderate zero-crossing rate
    private val zcrHigh = 0.25                // above this it is more like hiss/noise

    /** True when the frame looks like speech. [frame] is PCM16, [frameSamples] long. */
    fun isSpeech(frame: ShortArray, length: Int = frame.size): Boolean {
        if (length <= 0) return false
        var sumSq = 0.0
        var crossings = 0
        var prev = 0
        for (i in 0 until length) {
            val s = frame[i].toInt()
            sumSq += (s.toDouble() * s)
            if (i > 0 && (s xor prev) < 0) crossings++
            prev = s
        }
        val rms = Math.sqrt(sumSq / length)
        val zcr = crossings.toDouble() / length
        return rms >= rmsThreshold && zcr in zcrLow..zcrHigh
    }
}
