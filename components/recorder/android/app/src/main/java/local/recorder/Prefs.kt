package local.recorder

import android.content.Context

/** Tiny persisted settings. `enabled` is the user's intent that recording should be on. */
object Prefs {
    private fun sp(context: Context) = context.getSharedPreferences("protokol", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = sp(context).getBoolean("enabled", true)
    fun setEnabled(context: Context, value: Boolean) =
        sp(context).edit().putBoolean("enabled", value).apply()
}
