package com.mja.reyamf.common.model

/**
 * Raw config JSON last written by the manager process, or null before the first write.
 *
 * The Xposed module runs in system_server and is loaded at boot. A freshly installed APK's new
 * `Config` fields are therefore unknown to that old class until the next reboot, and
 * `YAMFManager.getConfigJson()` used to re-serialize the old shape, silently dropping them.
 * The pill and the dock run in the manager process, so they read this copy first and only fall
 * back to the binder when it is missing (for example after a reboot, before the first write).
 */
object LiveConfig {
    @Volatile
    var json: String? = null
}
