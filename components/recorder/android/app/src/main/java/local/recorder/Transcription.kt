package local.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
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

    /** Debug/manual: run a pass right now via the foreground worker (no charging needed). */
    fun runNowForeground(context: Context, notesOnly: Boolean) {
        val req = OneTimeWorkRequestBuilder<Worker>()
            .setInputData(androidx.work.workDataOf("notes_only" to notesOnly))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, req)
    }

    /** Transcribe, then (if the LLM model is present) summarize — both shared by the worker. */
    fun runPending(context: Context, shouldStop: () -> Boolean = { false }): Int {
        var done = transcribePending(context, shouldStop)
        done += summarizePending(context, shouldStop)
        return done
    }

    private fun transcribePending(context: Context, shouldStop: () -> Boolean): Int {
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

    /** Notes pass only (debug / manual): skip transcription, just summarize what has a .txt. */
    fun runNotes(context: Context, shouldStop: () -> Boolean = { false }): Int =
        summarizePending(context, shouldStop)

    /** Separate pass so whisper (190 MB) is freed before the LLM (~2 GB) loads. */
    private fun summarizePending(context: Context, shouldStop: () -> Boolean): Int {
        if (!Summarizer.modelReady(context)) return 0
        val pending = SessionStore.pendingNotes(context)
        if (pending.isEmpty()) return 0
        var done = 0
        val sum = Summarizer(Summarizer.modelFile(context).absolutePath)
        try {
            if (!sum.ready()) return 0
            for (f in pending) {
                if (shouldStop()) break
                val transcript = SessionStore.readTranscript(f) ?: continue
                val note = runCatching { sum.summarize(transcript) }.getOrElse {
                    Log.w(TAG, "summarize failed for ${f.name}: ${it.message}"); null
                } ?: continue
                runCatching { SessionStore.noteFile(f).writeText(note) }
                done++
                Log.i(TAG, "note for ${f.name} (${note.length} chars)")
            }
        } finally {
            sum.close()
        }
        return done
    }

    class Worker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result = withContext(Dispatchers.Default) {
            // Run as a foreground service so the OS doesn't kill a long batch (models are large).
            runCatching { setForeground(foregroundInfo()) }
            if (inputData.getBoolean("notes_only", false)) {
                runNotes(applicationContext) { isStopped }
            } else {
                if (Transcriber.modelReady(applicationContext)) runPending(applicationContext) { isStopped }
            }
            Result.success()
        }

        private fun foregroundInfo(): ForegroundInfo {
            val ctx = applicationContext
            val mgr = ctx.getSystemService(NotificationManager::class.java)
            if (mgr.getNotificationChannel(CHANNEL) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Расшифровка", NotificationManager.IMPORTANCE_LOW),
                )
            }
            val notif: Notification = Notification.Builder(ctx, CHANNEL)
                .setContentTitle("Glass Protokol")
                .setContentText("Расшифровка записей…")
                .setSmallIcon(android.R.drawable.ic_menu_edit)
                .setOngoing(true)
                .build()
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ForegroundInfo(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                ForegroundInfo(NOTIF_ID, notif)
            }
        }
    }

    private const val CHANNEL = "transcribe"
    private const val NOTIF_ID = 2
}
