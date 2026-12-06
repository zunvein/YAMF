package com.mja.reyamf.common.model

import android.content.Context
import androidx.preference.PreferenceManager

/**
 * Raw config JSON last written by this app, kept in memory and in the app's preferences.
 *
 * The Xposed module runs in system_server and is loaded at boot. A freshly installed APK's new
 * `Config` fields are therefore unknown to that old class until the next reboot, and
 * `YAMFManager.getConfigJson()` used to re-serialize the old shape, silently dropping them.
 * Every writer in the manager process (settings UI and the pill's own position save) updates
 * this copy, and the pill and the dock read it before the binder.
 */
object LiveConfig {
    private const val KEY = "configJson"

    @Volatile
    var json: String? = null

    fun store(context: Context, value: String) {
        json = value
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit().putString(KEY, value).apply()
    }

    fun stored(context: Context): String? =
        json ?: PreferenceManager.getDefaultSharedPreferences(context).getString(KEY, null)
}
