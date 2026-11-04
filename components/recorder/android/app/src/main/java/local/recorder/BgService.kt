package local.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Heavy transcription + LLM work, isolated in its own `:bg` process (see the manifest).
 *
 * Why a separate process: whisper (190 MB) and Qwen (~2 GB) briefly make their host process
 * a ~2.5 GB RAM giant — the first thing HyperOS/LMK kills under pressure. Keeping that out of
 * the always-on recorder process means a kill (or OOM) here never takes recording down with it.
 *
 * Started by [Transcription.Worker] once WorkManager's charging constraint is met; runs the
 * batch on a background thread, stops itself when done or when the charger is unplugged.
 */
class BgService : Service() {

    @Volatile private var running = false
    @Volatile private var stopRequested = false
    private var unplugReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSelf()
        val notesOnly = intent?.getBooleanExtra(EXTRA_NOTES_ONLY, false) ?: false
        if (!running) {
            running = true
            stopRequested = false
            registerUnplugWatch(notesOnly)
            Thread {
                try {
                    val n = if (notesOnly) {
                        Transcription.runNotes(applicationContext) { stopRequested }
                    } else {
                        Transcription.runPending(applicationContext) { stopRequested }
                    }
                    Log.i(TAG, "batch done: $n item(s)")
                } catch (t: Throwable) {
                    Log.w(TAG, "batch failed: ${t.message}")
                } finally {
                    running = false
                    stopSelf(startId)
                }
            }.start()
        }
        // Don't let the OS auto-restart heavy work — the Worker re-triggers it on the next charge.
        return START_NOT_STICKY
    }

    /** Stop the batch early if the charger is pulled, so we never grind through 2 GB off-battery. */
    private fun registerUnplugWatch(notesOnly: Boolean) {
        if (notesOnly) return // manual/debug notes pass: let it finish
        unplugReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                Log.i(TAG, "charger unplugged — stopping batch")
                stopRequested = true
            }
        }
        registerReceiver(unplugReceiver, IntentFilter(Intent.ACTION_POWER_DISCONNECTED))
    }

    override fun onDestroy() {
        stopRequested = true
        unplugReceiver?.let { runCatching { unregisterReceiver(it) } }
        unplugReceiver = null
        super.onDestroy()
    }

    private fun startForegroundSelf() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL, "Расшифровка", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val notif: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Glass Protokol")
            .setContentText("Расшифровка и заметки…")
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val TAG = "BgService"
        private const val CHANNEL = "transcribe"
        private const val NOTIF_ID = 2
        const val EXTRA_NOTES_ONLY = "notes_only"

        /** Start the batch in the :bg process. Safe to call repeatedly (coalesced by `running`). */
        fun start(context: Context, notesOnly: Boolean = false) {
            val i = Intent(context, BgService::class.java).putExtra(EXTRA_NOTES_ONLY, notesOnly)
            context.startForegroundService(i)
        }
    }
}
