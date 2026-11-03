package local.recorder.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer
import kotlin.math.sqrt

/**
 * Speaker embedding via 3D-Speaker CAM++ (ONNX, onnxruntime). Pipeline matches the
 * reference: Kaldi 80-bin log-mel fbank -> global-mean CMN -> model -> 192-d vector,
 * L2-normalized so a dot product is cosine similarity.
 *
 * Validated offline: a speaker's own voice scores ~0.92 against itself and ~0.12–0.15
 * against other voices, so a 0.5 threshold separates owner from non-owner with margin.
 */
class SpeakerEmbedder(context: Context) {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val fbank = KaldiFbank()

    init {
        val model = context.assets.open("campplus.onnx").use { it.readBytes() }
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1); setInterOpNumThreads(1)
        }
        session = env.createSession(model, opts)
    }

    val dim = 192

    /** [samples] PCM float in [-1,1], 16 kHz. Returns an L2-normalized 192-d embedding, or null if too short. */
    fun embed(samples: FloatArray): FloatArray? {
        val feats = fbank.compute(samples)
        if (feats.size < 10) return null                 // need a bit of speech
        val t = feats.size
        // global-mean CMN per mel bin
        val mean = FloatArray(dimBins)
        for (frame in feats) for (b in 0 until dimBins) mean[b] += frame[b]
        for (b in 0 until dimBins) mean[b] /= t
        val flat = FloatArray(t * dimBins)
        var k = 0
        for (frame in feats) for (b in 0 until dimBins) flat[k++] = frame[b] - mean[b]

        val input = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(flat), longArrayOf(1, t.toLong(), dimBins.toLong()),
        )
        input.use {
            session.run(mapOf("x" to it)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val e = (out[0].value as Array<FloatArray>)[0]
                var norm = 0f
                for (v in e) norm += v * v
                norm = sqrt(norm)
                if (norm > 0f) for (i in e.indices) e[i] /= norm
                return e
            }
        }
    }

    fun close() = session.close()

    companion object {
        private const val dimBins = 80

        /** Cosine similarity of two L2-normalized embeddings (plain dot product). */
        fun cosine(a: FloatArray, b: FloatArray): Float {
            var s = 0f
            for (i in a.indices) s += a[i] * b[i]
            return s
        }
    }
}
