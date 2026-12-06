package com.mja.reyamf.manager.core.repository

import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.Config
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
        // Start from the freshest JSON: the pill saves its position straight to the system, so
        // the cached config can be older than what is already on disk.
        val base = dataSource.latestConfig() ?: config.value.deepCopy()
        val updated = transform(base)
        dataSource.updateConfig(updated)
        val json = gson.toJson(updated)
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
