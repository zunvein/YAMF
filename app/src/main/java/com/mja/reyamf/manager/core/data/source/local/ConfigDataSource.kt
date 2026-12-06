package com.mja.reyamf.manager.core.data.source.local

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.Config
import com.mja.reyamf.common.model.LiveConfig
import com.mja.reyamf.manager.services.YAMFManagerProxy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ConfigDataSource @Inject constructor(
    @ApplicationContext context: Context
) {
    private companion object {
        const val KEY_USE_APP_LIST = "useAppList"
        const val KEY_CONFIG_JSON = "configJson"
    }

    private val preferences: SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)

    private val _config = MutableStateFlow(loadConfig())
    val config: StateFlow<Config> = _config.asStateFlow()

    private val _useAppList = MutableStateFlow(preferences.getBoolean(KEY_USE_APP_LIST, true))
    val useAppList: StateFlow<Boolean> = _useAppList.asStateFlow()

    fun setUseAppList(enabled: Boolean): Boolean {
        if (_useAppList.value == enabled) return false
        _useAppList.value = enabled
        preferences.edit().putBoolean(KEY_USE_APP_LIST, enabled).apply()
        return true
    }

    /** Last config JSON this app wrote; the binder copy may be an older shape until a reboot. */
    fun rememberJson(json: String) {
        preferences.edit().putString(KEY_CONFIG_JSON, json).apply()
    }

    private fun loadConfig(): Config {
        val json = LiveConfig.json
            ?: preferences.getString(KEY_CONFIG_JSON, null)
            ?: YAMFManagerProxy.configJson
        if (json.isBlank()) return Config()

        return runCatching {
            gson.fromJson(json, Config::class.java)?.deepCopy()
        }.getOrNull() ?: Config()
    }

    fun updateConfig(updated: Config) {
        _config.value = updated
    }

    fun reload() {
        _config.value = loadConfig()
    }
}

internal fun Config.deepCopy(): Config = copy(
    hookLauncher = hookLauncher.copy(),
    favApps = favApps.toMutableList()
)
