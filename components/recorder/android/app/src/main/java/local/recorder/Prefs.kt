package local.recorder

import android.content.Context

/** Tiny persisted settings. `enabled` is the user's intent that recording should be on. */
object Prefs {
    private fun sp(context: Context) = context.getSharedPreferences("protokol", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = sp(context).getBoolean("enabled", true)
    fun setEnabled(context: Context, value: Boolean) =
        sp(context).edit().putBoolean("enabled", value).apply()

    // Autostart can't be queried on MIUI, so the user marks it done to dismiss the hint.
    fun autostartDone(context: Context): Boolean = sp(context).getBoolean("autostart_done", false)
    fun setAutostartDone(context: Context, value: Boolean) =
        sp(context).edit().putBoolean("autostart_done", value).apply()
}
