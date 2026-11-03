package local.recorder

import android.content.Context
import local.recorder.audio.SpeakerEmbedder
import java.io.File
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The owner's voice references and the "is the owner speaking" check.
 *
 * Per the agreed design the owner's voice is the session *enable* gate: a session opens
 * only when the owner is heard in the recent audio, and then captures everyone. If nothing
 * is enrolled yet, [similarity] returns NaN and the caller treats that as an open gate.
 *
 * Several references can be stored (e.g. held in hand and in a pocket); a sample matches on
 * the *best* of them, which covers muffled conditions without lowering the threshold.
 */
class OwnerModel(context: Context) {
    private val embedder = SpeakerEmbedder(context)
    private val file = File(context.filesDir, "owner.emb")
    val threshold = 0.5f

    private val references: MutableList<FloatArray> = load().toMutableList()

    fun isEnrolled(): Boolean = references.isNotEmpty()
    fun count(): Int = references.size

    /** Forget all enrolled references (used before a fresh enrollment). */
    fun clear() {
        references.clear()
        file.delete()
    }

    /** Add a reference from an enrollment recording and persist. Oldest dropped past [MAX]. */
    fun enroll(samples: FloatArray): Boolean {
        val e = embedder.embed(samples) ?: return false
        references.add(e)
        while (references.size > MAX) references.removeAt(0)
        save()
        return true
    }

    /**
     * Best cosine similarity of [samples] across the stored references.
     * NaN when not enrolled (caller treats as "open gate"); -1 when the audio was too short.
     */
    fun similarity(samples: FloatArray): Float {
        if (references.isEmpty()) return Float.NaN
        val e = embedder.embed(samples) ?: return -1f
        var best = -1f
        for (ref in references) {
            val c = SpeakerEmbedder.cosine(e, ref)
            if (c > best) best = c
        }
        return best
    }

    fun close() = embedder.close()

    private fun load(): List<FloatArray> = runCatching {
        if (!file.exists()) return emptyList()
        DataInputStream(file.inputStream()).use { s ->
            val first = s.readInt()
            if (first == EMB_DIM) {
                // legacy format: a single [EMB_DIM]-float reference
                listOf(FloatArray(EMB_DIM) { s.readFloat() })
            } else {
                // current format: count, dim, then count*dim floats
                val numRefs = first
                val dim = s.readInt()
                List(numRefs) { FloatArray(dim) { s.readFloat() } }
            }
        }
    }.getOrDefault(emptyList())

    private fun save() = runCatching {
        DataOutputStream(file.outputStream()).use { s ->
            s.writeInt(references.size)
            s.writeInt(EMB_DIM)
            for (ref in references) for (v in ref) s.writeFloat(v)
        }
    }

    companion object {
        private const val MAX = 5
        private const val EMB_DIM = 192

        /** Cheap check (no model load): is any owner reference stored? */
        fun isEnrolled(context: Context): Boolean =
            File(context.filesDir, "owner.emb").exists()

        /** Cheap read of how many references are stored (0 if none). */
        fun count(context: Context): Int = runCatching {
            val f = File(context.filesDir, "owner.emb")
            if (!f.exists()) return 0
            DataInputStream(f.inputStream()).use { s ->
                val first = s.readInt()
                if (first == EMB_DIM) 1 else first
            }
        }.getOrDefault(0)
    }
}
