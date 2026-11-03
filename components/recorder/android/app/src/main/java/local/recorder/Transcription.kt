package local.recorder

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Background transcription: pending sessions are transcribed while the phone is charging,
 * one model load per batch, each result written next to its audio as <name>.m4a.txt.
 */
object Transcription {
    private const val TAG = "Transcription"
    private const val WORK = "transcribe"

    /** Enqueue a charging-gated pass over all pending sessions (coalesced). */
    fun schedule(context: Context) {
        if (!Transcriber.modelReady(context)) return
        val req = OneTimeWorkRequestBuilder<Worker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiresBatteryNotLow(true)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, req)
    }

    /** Transcribe every pending session now (shared by the worker and manual runs). */
    fun runPending(context: Context, shouldStop: () -> Boolean = { false }): Int {
        if (!Transcriber.modelReady(context)) return 0
        val pending = SessionStore.pendingTranscription(context)
        if (pending.isEmpty()) return 0
        var done = 0
        val tr = Transcriber(Transcriber.modelFile(context).absolutePath)
        try {
            for (f in pending) {
                if (shouldStop()) break
                if (!f.exists()) continue
                val text = runCatching { tr.transcribe(f) }.getOrElse {
                    Log.w(TAG, "transcribe failed for ${f.name}: ${it.message}"); null
                } ?: continue
                runCatching { SessionStore.transcriptFile(f).writeText(text.trim()) }
                done++
                Log.i(TAG, "transcribed ${f.name} (${text.length} chars)")
            }
        } finally {
            tr.close()
        }
        return done
    }

    class Worker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
            if (!Transcriber.modelReady(applicationContext)) return@withContext Result.success()
            runPending(applicationContext) { isStopped }
            // If more showed up or we were stopped, another enqueue will pick them up.
            Result.success()
        }
    }
}
