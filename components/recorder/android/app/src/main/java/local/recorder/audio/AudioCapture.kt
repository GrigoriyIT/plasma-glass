package local.recorder.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import local.recorder.OwnerModel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Continuous microphone capture with speech-gated session recording.
 *
 * Loop: read 512-sample PCM16 frames (32 ms @ 16 kHz) → [SileroVad] → a state machine
 * that opens a session when speech starts (prepending a pre-roll so the first word is
 * not clipped) and closes it after a stretch of silence (the hangover). A session is
 * thus one conversation, not raw continuous audio.
 *
 * The owner-presence gate runs once, on the pre-roll, when a session is about to open:
 * the owner's voice enables the session, and then everyone in it is recorded. Speech
 * without the owner does not open a session.
 */
class AudioCapture(
    context: Context,
    private val outputDir: File,
    private val ownerModel: OwnerModel,
    private val listener: Listener,
) {
    interface Listener {
        fun onStateChanged(recording: Boolean)
        fun onSessionFinished(file: File, durationMs: Long)
    }

    private val sampleRate = 16_000
    private val frameSamples = SileroVad.FRAME            // 512 samples = 32 ms
    private val frameMs = frameSamples * 1000 / sampleRate
    private val vad = SileroVad(context)

    // Open a session only after this much continuous speech (debounces clicks).
    private val speechStartFrames = 6                     // ~192 ms
    // Close a session after this much continuous silence (the "stepped out" hangover).
    private val silenceCloseMs = 12_000L
    private val silenceCloseFrames = (silenceCloseMs / frameMs).toInt()
    // Pre-roll kept before a session opens, so the first word survives.
    private val preRollFrames = 3_000 / frameMs           // 3 s

    // After a speech burst that is not the owner, wait before re-running the costly
    // embedding check, so a room full of other voices does not spin it every 200 ms.
    private val ownerRecheckFrames = 47                   // ~1.5 s

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    fun start() {
        if (running.getAndSet(true)) return
        thread = Thread({ loop() }, "audio-capture").also { it.start() }
    }

    fun stop() {
        running.set(false)
        thread?.join(2_000)
        thread = null
        vad.close()
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked before the service starts
    private fun loop() {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufBytes = maxOf(minBuf, frameSamples * 2 * 4)
        val record = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufBytes,
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize")
            running.set(false)
            return
        }

        val frame = ShortArray(frameSamples)
        val preRoll = ArrayDeque<ShortArray>(preRollFrames)
        var writer: AacSessionWriter? = null
        var sessionFrames = 0L
        var speechRun = 0
        var silenceRun = 0
        var ownerCooldown = 0

        var dbgFrames = 0
        var dbgMaxProb = 0f
        var dbgRms = 0.0

        record.startRecording()
        try {
            while (running.get()) {
                val n = readFully(record, frame)
                if (n <= 0) continue

                val prob = vad.speechProb(frame, n)
                val speech = prob >= 0.5f
                if (ownerCooldown > 0) ownerCooldown--

                if (DEBUG) {
                    if (prob > dbgMaxProb) dbgMaxProb = prob
                    var sq = 0.0
                    for (i in 0 until n) sq += frame[i].toDouble() * frame[i]
                    val rms = Math.sqrt(sq / n)
                    if (rms > dbgRms) dbgRms = rms
                    if (++dbgFrames >= 31) {   // ~1 s
                        Log.d(TAG, "vad maxProb=%.2f rms=%.0f recording=%b".format(dbgMaxProb, dbgRms, writer != null))
                        dbgFrames = 0; dbgMaxProb = 0f; dbgRms = 0.0
                    }
                }

                if (writer == null) {
                    // Not recording: keep a rolling pre-roll, wait for speech to start.
                    preRoll.addLast(frame.copyOf(n))
                    while (preRoll.size > preRollFrames) preRoll.removeFirst()
                    if (speech) {
                        speechRun++
                        if (speechRun >= speechStartFrames && ownerCooldown == 0) {
                            // Owner gate: open only if the owner's voice is in the pre-roll.
                            val sim = ownerModel.similarity(preRollToFloat(preRoll))
                            val ownerOk = sim.isNaN() || sim >= ownerModel.threshold
                            if (DEBUG) Log.d(TAG, "owner gate sim=%.2f ok=%b".format(sim, ownerOk))
                            if (ownerOk) {
                                val w = openSession()
                                preRoll.forEach { w.write(it, it.size) }
                                sessionFrames = preRoll.size.toLong()
                                preRoll.clear()
                                writer = w
                                silenceRun = 0
                                listener.onStateChanged(true)
                            } else {
                                // speech, but not the owner — don't open; back off a bit
                                speechRun = 0
                                ownerCooldown = ownerRecheckFrames
                            }
                        }
                    } else {
                        speechRun = 0
                    }
                } else {
                    // Recording: keep writing; close after a long enough silence.
                    writer.write(frame, n)
                    sessionFrames++
                    if (speech) {
                        silenceRun = 0
                    } else {
                        silenceRun++
                        if (silenceRun >= silenceCloseFrames) {
                            finishSession(writer, sessionFrames)
                            writer = null
                            speechRun = 0
                            vad.reset()
                            listener.onStateChanged(false)
                        }
                    }
                }
            }
        } finally {
            writer?.let { finishSession(it, sessionFrames) }
            record.stop()
            record.release()
        }
    }

    /** AudioRecord may return short reads; fill a whole frame before handing it to the VAD. */
    private fun readFully(record: AudioRecord, frame: ShortArray): Int {
        var off = 0
        while (off < frame.size && running.get()) {
            val r = record.read(frame, off, frame.size - off)
            if (r <= 0) break
            off += r
        }
        return off
    }

    /** Flatten the pre-roll frames into one normalized [-1,1] buffer for the owner check. */
    private fun preRollToFloat(preRoll: ArrayDeque<ShortArray>): FloatArray {
        var total = 0
        for (f in preRoll) total += f.size
        val out = FloatArray(total)
        var k = 0
        for (f in preRoll) for (s in f) out[k++] = s / 32768f
        return out
    }

    private fun openSession(): AacSessionWriter {
        val name = "session-${System.currentTimeMillis()}.m4a"
        return AacSessionWriter(File(outputDir, name), sampleRate)
    }

    private fun finishSession(writer: AacSessionWriter, frames: Long) {
        writer.close()
        val durationMs = frames * frameMs
        listener.onSessionFinished(File(writer.path), durationMs)
    }

    companion object {
        private const val TAG = "AudioCapture"
        private const val DEBUG = false  // per-second VAD probability logging (tuning aid)
    }
}
