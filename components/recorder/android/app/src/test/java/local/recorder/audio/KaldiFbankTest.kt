package local.recorder.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/**
 * Checks KaldiFbank against golden values produced by kaldi-native-fbank (the reference
 * the CAM++ model was trained against), on a fixed 1 s tone so the input is reproducible.
 */
class KaldiFbankTest {

    @Test fun matchesKaldiNativeFbank() {
        val n = 16_000
        val x = FloatArray(n) { i ->
            val t = i / 16_000.0
            (0.2 * sin(2 * Math.PI * 220 * t) + 0.1 * sin(2 * Math.PI * 440 * t)).toFloat()
        }
        val feats = KaldiFbank().compute(x)

        assertEquals("frame count", 98, feats.size)
        assertEquals("mel bins", 80, feats[0].size)

        // golden frame[0][:8] from kaldi-native-fbank
        val golden = floatArrayOf(-6.9671f, -9.6251f, -7.9423f, -6.1540f, -4.5463f, -1.2378f, 0.3137f, 1.2174f)
        for (i in golden.indices) {
            val d = kotlin.math.abs(feats[0][i] - golden[i])
            assertTrue("mel[$i]=${feats[0][i]} vs ${golden[i]} (|d|=$d)", d < 0.05f)
        }
    }
}
