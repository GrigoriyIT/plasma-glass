package local.recorder

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Keeps recording alive against HyperOS/MIUI, which kills even a foreground mic service after
 * a while and does not honour START_STICKY. The recorder writes a heartbeat file every minute;
 * this worker checks it on a 15-minute cadence (the WorkManager periodic minimum) and:
 *   - if recording should be on but the heartbeat is stale (or the service flag is down),
 *     tries to restart the mic service (allowed from the background because the app is
 *     battery-optimisation exempt);
 *   - if it still can't bring recording back, raises a loud notification so the stop is never
 *     silent — the user taps it to reopen the app, which always restarts recording.
 */
object Watchdog {
    private const val TAG = "Watchdog"
    private const val PERIODIC = "watchdog"
    private const val ONESHOT = "watchdog-now"
    private const val HEARTBEAT_FILE = "recorder.heartbeat"
    private const val STALE_MS = 3 * 60 * 1000L
    private const val ALERT_CHANNEL = "recorder_alert"
    private const val ALERT_NOTIF_ID = 3

    private fun heartbeatFile(context: Context) = File(context.filesDir, HEARTBEAT_FILE)

    /** Called from the live capture process to prove recording is alive. */
    fun beat(context: Context) {
        runCatching { heartbeatFile(context).writeText(System.currentTimeMillis().toString()) }
    }

    private fun lastBeat(context: Context): Long =
        runCatching { heartbeatFile(context).readText().trim().toLong() }.getOrDefault(0L)

    /** Keep the periodic liveness check enqueued (idempotent). */
    fun schedule(context: Context) {
        val req = PeriodicWorkRequestBuilder<Worker>(15, TimeUnit.MINUTES).build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** Fire a one-off check soon (e.g. right after the task is swiped away). */
    fun checkSoon(context: Context) {
        val req = OneTimeWorkRequestBuilder<Worker>()
            .setInitialDelay(10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(ONESHOT, ExistingWorkPolicy.REPLACE, req)
    }

    private fun micGranted(context: Context) = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    private fun alive(context: Context): Boolean =
        RecorderService.running && System.currentTimeMillis() - lastBeat(context) < STALE_MS

    class Worker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result {
            val ctx = applicationContext
            if (!Prefs.enabled(ctx) || !micGranted(ctx)) {
                clearAlert(ctx)
                return Result.success()
            }
            if (alive(ctx)) {
                clearAlert(ctx)
                return Result.success()
            }
            Log.i(TAG, "recording down — attempting restart")
            runCatching { RecorderService.start(ctx) }
                .onFailure { Log.w(TAG, "restart blocked: ${it.message}") }
            delay(5000)
            if (alive(ctx)) {
                clearAlert(ctx)
                Log.i(TAG, "recording restored")
            } else {
                Log.w(TAG, "restart did not take — alerting user")
                raiseAlert(ctx)
            }
            return Result.success()
        }
    }

    private fun ensureAlertChannel(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(ALERT_CHANNEL) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL, "Запись остановлена", NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "Предупреждение, когда запись не удаётся возобновить" },
            )
        }
    }

    private fun raiseAlert(context: Context) {
        ensureAlertChannel(context)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(context, ALERT_CHANNEL)
            .setContentTitle("⚠️ Запись остановлена")
            .setContentText("Система выгрузила приложение. Откройте Glass Protokol, чтобы возобновить запись.")
            .setStyle(
                Notification.BigTextStyle().bigText(
                    "Система выгрузила приложение, и запись не удалось возобновить в фоне. " +
                        "Откройте Glass Protokol — запись включится снова.",
                ),
            )
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(ALERT_NOTIF_ID, notif)
    }

    private fun clearAlert(context: Context) {
        context.getSystemService(NotificationManager::class.java).cancel(ALERT_NOTIF_ID)
    }
}
