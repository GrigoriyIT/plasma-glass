package local.recorder

import android.content.Context
import local.recorder.audio.SpeakerEmbedder
import java.io.File
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The owner's voice reference and the "is the owner speaking" check.
 *
 * Per the agreed design the owner's voice is the session *enable* gate: a session opens
 * only when the owner is heard in the recent audio, and then captures everyone. If no
 * reference is enrolled yet, [matches] returns true so the app still records (open gate).
 */
class OwnerModel(context: Context) {
    private val embedder = SpeakerEmbedder(context)
    private val file = File(context.filesDir, "owner.emb")
    val threshold = 0.5f

    @Volatile private var reference: FloatArray? = load()

    fun isEnrolled(): Boolean = reference != null

    /** Build and persist the owner reference from an enrollment recording. */
    fun enroll(samples: FloatArray): Boolean {
        val e = embedder.embed(samples) ?: return false
        reference = e
        save(e)
        return true
    }

    /**
     * Cosine similarity of [samples] to the owner reference.
     * Returns NaN when not enrolled (caller treats that as "open gate"), and -1 when the
     * audio was too short to embed (treated as not the owner).
     */
    fun similarity(samples: FloatArray): Float {
        val ref = reference ?: return Float.NaN
        val e = embedder.embed(samples) ?: return -1f
        return SpeakerEmbedder.cosine(e, ref)
    }

    fun close() = embedder.close()

    private fun load(): FloatArray? = runCatching {
        if (!file.exists()) return null
        DataInputStream(file.inputStream()).use { s ->
            val n = s.readInt()
            FloatArray(n) { s.readFloat() }
        }
    }.getOrNull()

    private fun save(e: FloatArray) = runCatching {
        DataOutputStream(file.outputStream()).use { s ->
            s.writeInt(e.size)
            for (v in e) s.writeFloat(v)
        }
    }

    companion object {
        /** Cheap check (no model load): is an owner reference stored? */
        fun isEnrolled(context: Context): Boolean =
            File(context.filesDir, "owner.emb").exists()
    }
}
