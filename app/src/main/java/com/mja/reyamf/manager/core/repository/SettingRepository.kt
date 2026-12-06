package com.mja.reyamf.manager.core.repository

import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.Config
import com.mja.reyamf.common.model.LiveConfig
import com.mja.reyamf.manager.core.data.source.local.ConfigDataSource
import com.mja.reyamf.manager.core.data.source.local.deepCopy
import com.mja.reyamf.manager.core.domain.repository.ISettingRepository
import com.mja.reyamf.manager.services.YAMFManagerProxy
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SettingRepository @Inject constructor(
    private val dataSource: ConfigDataSource
) : ISettingRepository {
    override val config: StateFlow<Config> = dataSource.config

    override val useAppList: StateFlow<Boolean> = dataSource.useAppList

    private var hasLocalEdits = false

    init {
        YAMFManagerProxy.addServiceConnectedListener { reload() }
    }

    override fun updateConfig(transform: (Config) -> Config) {
        hasLocalEdits = true
        val updated = transform(config.value.deepCopy())
        dataSource.updateConfig(updated)
        val json = gson.toJson(updated)
        // Same-process readers (pill, dock) take this copy: the binder one is re-serialized by
        // the module class loaded at boot and drops fields a newer APK added.
        LiveConfig.json = json
        dataSource.rememberJson(json)
        YAMFManagerProxy.updateConfig(json)
    }

    override fun setUseAppList(enabled: Boolean) {
        dataSource.setUseAppList(enabled)
    }

    private fun reload() {
        if (hasLocalEdits) return
        dataSource.reload()
    }
}
