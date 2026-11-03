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
            // Run as a foreground service so the OS doesn't kill a long batch (model is ~190 MB).
            runCatching { setForeground(foregroundInfo()) }
            runPending(applicationContext) { isStopped }
            // If more showed up or we were stopped, another enqueue will pick them up.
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
