package com.mja.reyamf.manager.ui.main

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mja.reyamf.BuildConfig
import com.mja.reyamf.manager.core.domain.usecase.SettingUseCase
import com.mja.reyamf.manager.services.YAMFManagerProxy
import com.mja.reyamf.manager.sidebar.SidebarService
import com.mja.reyamf.xposed.IOpenCountListener
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

private data class Activation(val status: ActivationStatus, val versionText: String)

@HiltViewModel
class MainViewModel @Inject constructor(
    private val settingUseCase: SettingUseCase,
    @ApplicationContext private val context: Context
) : ViewModel() {
    private val openCount = MutableStateFlow(0)
    private val activation = MutableStateFlow(loadActivation())

    private val openCountListener = object : IOpenCountListener.Stub() {
        override fun onUpdate(count: Int) {
            openCount.value = count
        }
    }

    val uiState: StateFlow<MainUiState> = combine(
        settingUseCase.config,
        openCount,
        activation
    ) { config, count, act ->
        MainUiState(
            status = act.status,
            versionText = act.versionText,
            openCount = count,
            config = config
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = currentUiState()
    )

    init {
        YAMFManagerProxy.registerOpenCountListener(openCountListener)

        YAMFManagerProxy.addServiceConnectedListener { activation.value = loadActivation() }
    }

    override fun onCleared() {
        super.onCleared()
        YAMFManagerProxy.unregisterOpenCountListener(openCountListener)
    }

    fun createWindow() = YAMFManagerProxy.createWindow()

    fun currentToWindow() = YAMFManagerProxy.currentToWindow()

    fun setEnableSidebar(enabled: Boolean) =
        settingUseCase.updateConfig { it.copy(enableSidebar = enabled) }

    fun setLaunchSidebarAtBoot(enabled: Boolean) =
        settingUseCase.updateConfig { it.copy(launchSideBarAtBoot = enabled) }

    fun setSidebarPosition(right: Boolean) {
        settingUseCase.updateConfig { it.copy(sidebarPosition = right) }
        restartSidebar(delayMillis = 1000)
    }

    fun setSidebarTransparency(percent: Int) {
        settingUseCase.updateConfig { it.copy(sidebarTransparency = percent) }
        restartSidebar(delayMillis = 500)
    }

    fun setPillTapEnabled(enabled: Boolean) {
        settingUseCase.updateConfig { it.copy(disablePillTap = !enabled) }
        // The pill reads its config when it starts, and the live read can race the service
        // connection, so restart it like every other sidebar setting does.
        restartSidebar(delayMillis = 300)
    }

    fun setSidebarWidth(width: Int) {
        settingUseCase.updateConfig { it.copy(sidebarWidth = width) }
        restartSidebar(delayMillis = 500)
    }

    fun setSidebarHeight(height: Int) {
        settingUseCase.updateConfig { it.copy(sidebarHeight = height) }
        restartSidebar(delayMillis = 500)
    }

    fun setSidebarPillWidth(width: Int) {
        settingUseCase.updateConfig { it.copy(sidebarPillWidth = width) }
        restartSidebar(delayMillis = 500)
    }

    fun setSidebarPillHeight(height: Int) {
        settingUseCase.updateConfig { it.copy(sidebarPillHeight = height) }
        restartSidebar(delayMillis = 500)
    }

    fun setSidebarPillThickness(thickness: Float) {
        settingUseCase.updateConfig { it.copy(sidebarPillThickness = thickness) }
        restartSidebar(delayMillis = 500)
    }

    fun setSidebarPillEdge(edge: Int) {
        settingUseCase.updateConfig {
            it.copy(
                sidebarPillMargin = edge.coerceAtLeast(0),
                sidebarPillOverhang = (-edge).coerceAtLeast(0)
            )
        }
        restartSidebar(delayMillis = 500)
    }

    fun setSidebarDockOffset(offset: Int) {
        settingUseCase.updateConfig { it.copy(sidebarDockOffset = offset) }
        restartSidebar(delayMillis = 500)
    }

    fun launchSidebar() = startSidebarService()

    private fun restartSidebar(delayMillis: Long) {
        viewModelScope.launch {
            // startService on a running service only re-delivers onStartCommand, and that
            // returns early while isServiceRunning is true: the pill kept the old config and
            // every slider looked dead until the dock was opened. Stop it for real.
            context.stopService(Intent(context, SidebarService::class.java))
            delay(delayMillis)
            startSidebarService()
        }
    }

    private fun startSidebarService() {
        context.startService(Intent(context, SidebarService::class.java))
    }

    private fun currentUiState() = MainUiState(
        status = activation.value.status,
        versionText = activation.value.versionText,
        openCount = openCount.value,
        config = settingUseCase.config.value
    )

    private fun loadActivation(): Activation {
        val status = when (YAMFManagerProxy.buildTime) {
            0L -> ActivationStatus.NOT_ACTIVATED
            BuildConfig.BUILD_TIME -> ActivationStatus.ACTIVATED
            else -> ActivationStatus.NEED_REBOOT
        }
        val versionText = when (status) {
            ActivationStatus.ACTIVATED -> buildString {
                append(YAMFManagerProxy.versionName)
                append(" (${YAMFManagerProxy.versionCode})")
            }
            ActivationStatus.NEED_REBOOT -> buildString {
                append("system: ${YAMFManagerProxy.versionName} (${YAMFManagerProxy.versionCode})\n")
                append("module: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            }
            ActivationStatus.NOT_ACTIVATED -> ""
        }
        return Activation(status, versionText)
    }
}
