package local.recorder.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Continuous microphone capture with speech-gated session recording.
 *
 * Loop: read 20 ms PCM16 frames → [Vad] → a small state machine that opens a session
 * when speech starts (prepending a pre-roll so the first word is not clipped) and
 * closes it after a stretch of silence (the hangover). A session is thus one
 * conversation, not raw continuous audio.
 *
 * Stage 1 records any speech. The owner-presence gate (speaker verification) plugs
 * into [ownerPresent] in stage 2 without changing this logic.
 */
class AudioCapture(
    private val outputDir: File,
    private val listener: Listener,
) {
    interface Listener {
        fun onStateChanged(recording: Boolean)
        fun onSessionFinished(file: File, durationMs: Long)
    }

    private val sampleRate = 16_000
    private val vad = Vad(sampleRate)
    private val frameSamples = vad.frameSamples          // 320 samples @ 16 kHz = 20 ms

    // Open a session only after this much continuous speech (debounces coughs/clicks).
    private val speechStartFrames = 10                   // ~200 ms
    // Close a session after this much continuous silence (the "stepped out" hangover).
    private val silenceCloseMs = 12_000L                 // 12 s
    private val silenceCloseFrames = (silenceCloseMs / 20).toInt()
    // Pre-roll kept before a session opens, so the first word survives.
    private val preRollFrames = (3_000 / 20)             // 3 s

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null

    /** Stage-2 hook: owner-presence gate. Stage 1 always allows. */
    @Volatile var ownerPresent: () -> Boolean = { true }

    fun start() {
        if (running.getAndSet(true)) return
        thread = Thread({ loop() }, "audio-capture").also { it.start() }
    }

    fun stop() {
        running.set(false)
        thread?.join(2_000)
        thread = null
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

        record.startRecording()
        try {
            while (running.get()) {
                val n = record.read(frame, 0, frameSamples)
                if (n <= 0) continue

                val speech = vad.isSpeech(frame, n) && ownerPresent()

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

    private fun openSession(): AacSessionWriter {
        val name = "session-${System.currentTimeMillis()}.m4a"
        return AacSessionWriter(File(outputDir, name), sampleRate)
    }

    private fun finishSession(writer: AacSessionWriter, frames: Long) {
        writer.close()
        val durationMs = frames * 20
        listener.onSessionFinished(File(writer.path), durationMs)
    }

    companion object {
        private const val TAG = "AudioCapture"
    }
}
