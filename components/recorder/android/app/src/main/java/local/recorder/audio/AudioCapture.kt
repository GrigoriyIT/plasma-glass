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
    // Rolling look-back buffer kept before a session opens.
    private val bufferMaxFrames = 30_000 / frameMs        // 30 s cap
    // A silence at least this long marks a conversation boundary: the look-back stops
    // there, so a reply does not drag in audio from an earlier, separate conversation.
    private val leadInGapFrames = 5_000 / frameMs         // 5 s
    // Owner check runs on the current speaker's utterance: the recent run of speech
    // frames (short pauses skipped). Verify on at least minOwnerFrames, cap at the window.
    private val minOwnerFrames = 1_500 / frameMs          // 1.5 s of speech to verify
    private val ownerWindowFrames = 6_000 / frameMs       // 6 s cap
    private val ownerGapTolFrames = 400 / frameMs         // a gap longer than this ends the utterance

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
        // Rolling pre-session buffer: frames + a per-frame speech flag, capped at bufferMaxFrames.
        val bufFrames = ArrayDeque<ShortArray>()
        val bufSpeech = ArrayDeque<Boolean>()
        var writer: AacSessionWriter? = null
        var writtenFrames = 0L
        // Trailing silence held back while recording: flushed if speech resumes (so natural
        // in-conversation pauses survive), discarded once it grows into the close hangover
        // (so the final silence tail is trimmed off the file).
        val pendingSilence = ArrayDeque<ShortArray>()
        var speechRun = 0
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
                    // Not recording: roll the look-back buffer, wait for the owner to speak.
                    bufFrames.addLast(frame.copyOf(n)); bufSpeech.addLast(speech)
                    while (bufFrames.size > bufferMaxFrames) { bufFrames.removeFirst(); bufSpeech.removeFirst() }
                    if (speech) {
                        speechRun++
                        if (speechRun >= speechStartFrames && ownerCooldown == 0) {
                            // Owner check uses the current speaker's utterance only — the
                            // recent run of speech, not a wall-clock window that would bleed
                            // into the preceding context or the other speaker's voice.
                            val recent = recentSpeech(bufFrames, bufSpeech)
                            if (recent.size >= minOwnerFrames) {
                            val sim = ownerModel.similarity(framesToFloat(recent))
                            val ownerOk = sim.isNaN() || sim >= ownerModel.threshold
                            if (DEBUG) Log.d(TAG, "owner gate sim=%.2f ok=%b (window=%.1fs)".format(sim, ownerOk, recent.size * frameMs / 1000f))
                            if (ownerOk) {
                                val w = openSession()
                                // Lead-in: write back to the start of this conversation burst,
                                // so a reply still captures what prompted it.
                                val frames = bufFrames.toList()
                                val start = leadInStart(bufSpeech)
                                var i = start
                                while (i < frames.size) { val f = frames[i]; w.write(f, f.size); i++ }
                                writtenFrames = (frames.size - start).toLong()
                                bufFrames.clear(); bufSpeech.clear()
                                writer = w
                                listener.onStateChanged(true)
                            } else {
                                // speech, but not the owner — don't open; back off a bit
                                speechRun = 0
                                ownerCooldown = ownerRecheckFrames
                            }
                            }  // enough-speech check
                        }
                    } else {
                        speechRun = 0
                    }
                } else {
                    // Recording: hold trailing silence back; close when it reaches the hangover.
                    if (speech) {
                        for (s in pendingSilence) { writer.write(s, s.size); writtenFrames++ }
                        pendingSilence.clear()
                        writer.write(frame, n); writtenFrames++
                    } else {
                        pendingSilence.addLast(frame.copyOf(n))
                        if (pendingSilence.size >= silenceCloseFrames) {
                            // trailing silence reached the hangover — close without writing it
                            finishSession(writer, writtenFrames)
                            writer = null
                            pendingSilence.clear()
                            speechRun = 0
                            vad.reset()
                            listener.onStateChanged(false)
                        }
                    }
                }
            }
        } finally {
            writer?.let { finishSession(it, writtenFrames) }
            record.stop()
            record.release()
        }
    }

    /**
     * The current speaker's recent utterance: speech frames walked back from newest,
     * skipping pauses up to [ownerGapTolFrames], stopping at a real gap or [ownerWindowFrames]
     * frames of speech. Pure speech (gap frames dropped) gives a clean embedding for the gate.
     */
    private fun recentSpeech(frames: ArrayDeque<ShortArray>, speech: ArrayDeque<Boolean>): List<ShortArray> {
        val fr = frames.toList()
        val sp = speech.toList()
        val out = ArrayDeque<ShortArray>()
        var gap = 0
        var i = fr.size - 1
        while (i >= 0 && out.size < ownerWindowFrames) {
            if (sp[i]) { out.addFirst(fr[i]); gap = 0 }
            else { gap++; if (gap > ownerGapTolFrames) break }
            i--
        }
        return out.toList()
    }

    /**
     * Index to start the lead-in from: just after the most recent silence gap of at least
     * [leadInGapFrames]. Everything newer belongs to the current conversation burst; if no
     * such gap is in the buffer, start at 0 (use the whole look-back, up to its cap).
     */
    private fun leadInStart(speech: ArrayDeque<Boolean>): Int {
        var silRun = 0
        var i = speech.size - 1
        while (i >= 0) {
            if (!speech[i]) {
                silRun++
                if (silRun >= leadInGapFrames) return i + silRun
            } else {
                silRun = 0
            }
            i--
        }
        return 0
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

    /** Flatten frames into one normalized [-1,1] buffer for the owner check. */
    private fun framesToFloat(frames: List<ShortArray>): FloatArray {
        var total = 0
        for (f in frames) total += f.size
        val out = FloatArray(total)
        var k = 0
        for (f in frames) for (s in f) out[k++] = s / 32768f
        return out
    }

    private val nameFmt = java.text.SimpleDateFormat("dd.MM.yyyy_HH-mm-ss", java.util.Locale("ru"))

    private fun openSession(): AacSessionWriter {
        // GL-prtkl_ prefix + Russian date, 24-hour time; colons aren't allowed in filenames.
        val name = "GL-prtkl_${nameFmt.format(java.util.Date())}.m4a"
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
