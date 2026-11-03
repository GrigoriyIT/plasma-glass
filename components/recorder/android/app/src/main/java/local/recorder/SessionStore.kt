package local.recorder

import android.content.Context
import java.io.File

/** Where sessions live and how to list them. Stage 1: plain files in app-private storage. */
object SessionStore {
    fun dir(context: Context): File =
        File(context.filesDir, "sessions").apply { mkdirs() }

    data class Session(val file: File, val startedAt: Long, val sizeBytes: Long)

    fun list(context: Context): List<Session> =
        dir(context).listFiles { f -> f.isFile && (f.name.endsWith(".m4a") || f.name.endsWith(".wav")) }
            ?.map { Session(it, it.lastModified(), it.length()) }
            ?.sortedByDescending { it.startedAt }
            ?: emptyList()

    /** The transcript file for a session (…m4a.txt), whether or not it exists yet. */
    fun transcriptFile(session: File): File = File(session.parentFile, session.name + ".txt")

    fun hasTranscript(session: File): Boolean = transcriptFile(session).exists()

    fun readTranscript(session: File): String? =
        transcriptFile(session).takeIf { it.exists() }?.runCatching { readText() }?.getOrNull()

    /** Sessions still awaiting a transcript (audio file present, no .txt yet). */
    fun pendingTranscription(context: Context): List<File> =
        dir(context).listFiles { f -> f.isFile && f.name.endsWith(".m4a") && !File(f.parentFile, f.name + ".txt").exists() }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()

    /** The AI note file for a session (…m4a.note.txt). */
    fun noteFile(session: File): File = File(session.parentFile, session.name + ".note.txt")
    fun readNote(session: File): String? =
        noteFile(session).takeIf { it.exists() }?.runCatching { readText() }?.getOrNull()

    /** Sessions that have a transcript but no AI note yet. */
    fun pendingNotes(context: Context): List<File> =
        dir(context).listFiles { f ->
            f.isFile && f.name.endsWith(".m4a") &&
                File(f.parentFile, f.name + ".txt").exists() &&
                !File(f.parentFile, f.name + ".note.txt").exists()
        }?.sortedBy { it.lastModified() } ?: emptyList()

    /** How many sessions were recorded in the last 24 hours (for the notification). */
    fun countLast24h(context: Context): Int {
        val since = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        return dir(context).listFiles { f ->
            f.isFile && (f.name.endsWith(".m4a") || f.name.endsWith(".wav")) && f.lastModified() >= since
        }?.size ?: 0
    }

    // ---- protection from auto-delete (a .keep marker next to the session) ----

    private fun keepFile(session: File): File = File(session.parentFile, session.name + ".keep")
    fun isProtected(session: File): Boolean = keepFile(session).exists()
    fun setProtected(session: File, value: Boolean) {
        val k = keepFile(session)
        if (value) runCatching { k.createNewFile() } else k.delete()
    }

    /** Delete a session and its sidecar files (transcript, note, keep marker). */
    fun deleteSession(session: File) {
        session.delete()
        transcriptFile(session).delete()
        noteFile(session).delete()
        keepFile(session).delete()
    }
}
