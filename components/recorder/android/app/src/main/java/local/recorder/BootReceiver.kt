package local.recorder

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Tries to resume recording after boot. On Android 14+ a microphone foreground service
 * usually cannot be started from the background/boot, so this often fails by design —
 * recording then resumes when the app is next opened. On MIUI with Autostart granted it
 * may succeed. Either way the attempt is harmless.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) return
        val micGranted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (Prefs.enabled(context) && micGranted) {
            runCatching { RecorderService.start(context) }
                .onFailure { Log.i("BootReceiver", "boot start blocked: ${it.message}") }
            // Even if the direct mic start was blocked at boot, keep the watchdog running: it
            // retries the restart and, failing that, tells the user recording needs reopening.
            Watchdog.schedule(context)
        }
    }
}
