package local.recorder.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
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
 * Stage 2 records any speech. The owner-presence gate (speaker verification) plugs into
 * [ownerPresent] without changing this logic.
 */
class AudioCapture(
    context: Context,
    private val outputDir: File,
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

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    /** Stage-2 hook: owner-presence gate. Default allows (filled by speaker verification). */
    @Volatile var ownerPresent: () -> Boolean = { true }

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

        var dbgFrames = 0
        var dbgMaxProb = 0f
        var dbgRms = 0.0

        record.startRecording()
        try {
            while (running.get()) {
                val n = readFully(record, frame)
                if (n <= 0) continue

                val prob = vad.speechProb(frame, n)
                val speech = prob >= 0.5f && ownerPresent()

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
                        if (speechRun >= speechStartFrames) {
                            writer = openSession()
                            preRoll.forEach { writer!!.write(it, it.size) }
                            sessionFrames = preRoll.size.toLong()
                            preRoll.clear()
                            silenceRun = 0
                            listener.onStateChanged(true)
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
