package local.recorder

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Auto-delete old sessions. The retention period is set by the user (Prefs.retentionDays;
 * 0 = never). A session marked protected (a .keep marker) is never auto-deleted.
 */
object Retention {

    /** Delete non-protected sessions older than the retention period. Returns how many. */
    fun purge(context: Context): Int {
        val days = Prefs.retentionDays(context)
        if (days <= 0) return 0
        val cutoff = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        var n = 0
        SessionStore.dir(context).listFiles { f -> f.isFile && f.name.endsWith(".m4a") }?.forEach { f ->
            if (f.lastModified() < cutoff && !SessionStore.isProtected(f)) {
                SessionStore.deleteSession(f); n++
            }
        }
        if (n > 0) Log.i("Retention", "auto-deleted $n sessions older than $days days")
        return n
    }

    /** Keep a daily background sweep enqueued (in addition to on-open/on-save purges). */
    fun scheduleDaily(context: Context) {
        val req = PeriodicWorkRequestBuilder<Worker>(1, TimeUnit.DAYS).build()
        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork("retention", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    class Worker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
        override suspend fun doWork(): Result {
            purge(applicationContext)
            return Result.success()
        }
    }
}
