package local.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import local.recorder.audio.AudioCapture
import java.io.File

/**
 * Foreground microphone service. Owns the capture engine and a partial wake-lock so the
 * CPU keeps running the pipeline while the screen is off. On Android 14+ a microphone
 * foreground service cannot be (re)started from the background, so the service is always
 * started from a user action in the UI — not from boot. That is a platform rule, not a
 * design choice, and it is why there is no boot auto-start here.
 */
class RecorderService : Service(), AudioCapture.Listener {

    private var capture: AudioCapture? = null
    private var ownerModel: OwnerModel? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var recording = false

    private val handler = Handler(Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            Watchdog.beat(this@RecorderService)
            handler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            // An explicit stop must stick: clear the user's intent so the watchdog doesn't
            // resurrect a recording they deliberately turned off from the notification.
            ACTION_STOP -> { Prefs.setEnabled(this, false); stopSelf(); return START_NOT_STICKY }
        }
        startForegroundSelf()
        acquireWakeLock()
        if (capture == null) {
            val owner = OwnerModel(this).also { ownerModel = it }
            capture = AudioCapture(this, SessionStore.dir(this), owner, this).also { it.start() }
            Log.i(TAG, "capture started (owner enrolled=${owner.isEnrolled()})")
        }
        running = true
        Watchdog.beat(this)
        handler.removeCallbacks(heartbeat)
        handler.postDelayed(heartbeat, HEARTBEAT_MS)
        Watchdog.schedule(this) // self-heal if HyperOS kills us later
        return START_STICKY
    }

    /** Swiping the app from recents can kill us — ask the watchdog to bring recording back. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (Prefs.enabled(this)) Watchdog.checkSoon(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(heartbeat)
        capture?.stop()
        capture = null
        ownerModel?.close()
        ownerModel = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        running = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---- AudioCapture.Listener ----

    override fun onStateChanged(recording: Boolean) {
        this.recording = recording
        updateNotification()
    }

    override fun onSessionFinished(file: File, durationMs: Long) {
        Log.i(TAG, "session saved: ${file.name} (${durationMs / 1000}s)")
        updateNotification()
        Transcription.schedule(this)   // transcribe it later, while charging
        Retention.purge(this)          // drop sessions past the retention period
    }

    // ---- foreground plumbing ----

    private fun startForegroundSelf() {
        ensureChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val status = if (recording) "Идёт запись разговора" else "Слушаю (ожидание речи)"
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Glass Protokol")
            .setContentText("$status · за сутки: ${SessionStore.countLast24h(this)}")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Стоп", stop).build())
            .build()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Запись", NotificationManager.IMPORTANCE_LOW,
                ).apply { description = "Фоновая запись разговоров" },
            )
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "protokol:capture").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)   // safety cap; released in onDestroy
        }
    }

    companion object {
        private const val TAG = "RecorderService"
        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1
        private const val HEARTBEAT_MS = 60_000L
        const val ACTION_STOP = "local.recorder.STOP"

        /** Whether the capture service is currently running (for the UI toggle state). */
        @Volatile var running = false
            private set

        fun start(context: Context) {
            val i = Intent(context, RecorderService::class.java)
            context.startForegroundService(i)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, RecorderService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
