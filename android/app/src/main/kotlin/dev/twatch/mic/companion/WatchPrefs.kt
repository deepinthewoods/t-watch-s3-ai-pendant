package dev.twatch.mic.companion

import android.content.Context

/** Remembers the associated watch (CompanionDeviceManager keeps the real association; this is a convenience copy). */
class WatchPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("watch", Context.MODE_PRIVATE)

    var macAddress: String?
        get() = prefs.getString("mac", null)
        set(value) = prefs.edit().putString("mac", value).apply()

    var associationId: Int
        get() = prefs.getInt("assoc_id", -1)
        set(value) = prefs.edit().putInt("assoc_id", value).apply()
}
