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

    /** How many sessions were recorded in the last 24 hours (for the notification). */
    fun countLast24h(context: Context): Int {
        val since = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        return dir(context).listFiles { f ->
            f.isFile && (f.name.endsWith(".m4a") || f.name.endsWith(".wav")) && f.lastModified() >= since
        }?.size ?: 0
    }
}
