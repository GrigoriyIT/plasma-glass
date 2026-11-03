package local.recorder

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * One-off owner-voice enrollment: records a fixed span of the owner speaking and stores
 * their reference embedding. Runs on its own thread; the continuous recorder must be
 * stopped first, since only one AudioRecord can hold the mic.
 */
object Enroller {

    @SuppressLint("MissingPermission") // caller ensures RECORD_AUDIO is granted
    fun enroll(context: Context, seconds: Int = 15, replace: Boolean = false, onResult: (Boolean) -> Unit) {
        Thread {
            val sampleRate = 16_000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, sampleRate * 2),
            )
            val owner = OwnerModel(context)
            if (replace) owner.clear()
            val ok = try {
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    false
                } else {
                    val total = sampleRate * seconds
                    val samples = FloatArray(total)
                    val chunk = ShortArray(sampleRate / 2)
                    var got = 0
                    record.startRecording()
                    while (got < total) {
                        val r = record.read(chunk, 0, chunk.size)
                        if (r <= 0) break
                        var i = 0
                        while (i < r && got < total) { samples[got++] = chunk[i] / 32768f; i++ }
                    }
                    record.stop()
                    got > sampleRate && owner.enroll(samples.copyOf(got))
                }
            } catch (t: Throwable) {
                false
            } finally {
                record.release()
                owner.close()
            }
            onResult(ok)
        }.start()
    }
}
