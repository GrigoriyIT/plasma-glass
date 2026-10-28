package local.recorder.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Silero VAD v5 (ONNX) speech detector, running on CPU via onnxruntime.
 *
 * The model consumes 512-sample frames at 16 kHz, but each call is fed the 64 trailing
 * samples of the previous frame as context (input = [1, 576]) and carries a recurrent
 * [2,1,128] state between calls — exactly as the reference wrapper does. Getting that
 * wrong returns ~0 on real speech, so it is not optional.
 */
class SileroVad(
    context: Context,
    private val threshold: Float = 0.5f,
) {
    companion object {
        const val FRAME = 512          // samples per call at 16 kHz
        private const val CONTEXT = 64
        private const val SR = 16_000L
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private var state = FloatArray(2 * 128)      // [2,1,128] flattened
    private var ctx = FloatArray(CONTEXT)

    init {
        val model = context.assets.open("silero_vad.onnx").use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
        session = env.createSession(model, opts)
    }

    /** Speech probability in [0,1] for one 512-sample PCM16 frame. */
    fun speechProb(frame: ShortArray, length: Int): Float {
        val input = FloatArray(CONTEXT + FRAME)
        System.arraycopy(ctx, 0, input, 0, CONTEXT)
        for (i in 0 until FRAME) {
            input[CONTEXT + i] = if (i < length) frame[i] / 32768f else 0f
        }

        val inputT = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, (CONTEXT + FRAME).toLong()))
        val stateT = OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128))
        val srT = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(SR)), longArrayOf())
        try {
            val outputs = session.run(mapOf("input" to inputT, "state" to stateT, "sr" to srT))
            outputs.use {
                @Suppress("UNCHECKED_CAST")
                val prob = (it[0].value as Array<FloatArray>)[0][0]
                @Suppress("UNCHECKED_CAST")
                val newState = it[1].value as Array<Array<FloatArray>>   // [2][1][128]
                var k = 0
                for (a in 0 until 2) for (c in 0 until 128) state[k++] = newState[a][0][c]
                // context for the next frame = last 64 samples of this input
                System.arraycopy(input, CONTEXT + FRAME - CONTEXT, ctx, 0, CONTEXT)
                return prob
            }
        } finally {
            inputT.close(); stateT.close(); srT.close()
        }
    }

    fun isSpeech(frame: ShortArray, length: Int): Boolean = speechProb(frame, length) >= threshold

    /** Reset recurrent state between sessions so one conversation does not bleed into the next. */
    fun reset() {
        state = FloatArray(2 * 128)
        ctx = FloatArray(CONTEXT)
    }

    fun close() = session.close()
}
