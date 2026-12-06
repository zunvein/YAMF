package com.mja.reyamf.manager.ui.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mja.reyamf.common.model.Config
import com.mja.reyamf.manager.core.domain.usecase.SettingUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class SettingViewModel @Inject constructor(
    private val settingUseCase: SettingUseCase
) : ViewModel() {
    val uiState: StateFlow<SettingUiState> = combine(
        settingUseCase.config,
        settingUseCase.useAppList
    ) { config, useAppList ->
        SettingUiState(config = config, useAppList = useAppList)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingUiState(
            config = settingUseCase.config.value,
            useAppList = settingUseCase.useAppList.value
        )
    )

    fun setWindowRoundedCorner(value: Int) = updateConfig { it.copy(windowRoundedCorner = value) }

    fun setAnimationSpeed(value: Float) = updateConfig { it.copy(animationSpeed = value) }

    fun setSmallWindowScale(value: Float) = updateConfig { it.copy(smallWindowScale = value) }

    fun setSmallWindowWidthScale(value: Float) =
        updateConfig { it.copy(smallWindowWidthScale = value) }

    fun setSmallWindowHeightScale(value: Float) =
        updateConfig { it.copy(smallWindowHeightScale = value) }

    fun setHideTitleLabel(enabled: Boolean) =
        updateConfig { it.copy(hideTitleLabel = enabled) }

    fun setRaiseOnTap(enabled: Boolean) =
        updateConfig { it.copy(disableRaiseOnTap = !enabled) }

    fun setColoredController(enabled: Boolean) = updateConfig { it.copy(coloredController = enabled) }

    fun setSurfaceView(index: Int) = updateConfig { it.copy(surfaceView = index) }

    fun setDefaultWindowWidth(width: Int) = updateConfig { it.copy(defaultWindowWidth = width) }

    fun setDefaultWindowHeight(height: Int) = updateConfig { it.copy(defaultWindowHeight = height) }

    fun setDefaultWindowWidthLandscape(width: Int) =
        updateConfig { it.copy(defaultWindowWidthLandscape = width) }

    fun setDefaultWindowHeightLandscape(height: Int) =
        updateConfig { it.copy(defaultWindowHeightLandscape = height) }

    fun setReduceDpiLandscape(dpi: Int) = updateConfig { it.copy(reduceDpiLandscape = dpi) }

    fun setLandscapeWindowPlacement(index: Int) =
        updateConfig { it.copy(landscapeWindowPlacement = index) }

    fun setLandscapeEdgeMargin(dp: Int) =
        updateConfig { it.copy(landscapeEdgeMargin = dp) }

    fun setCornerTopLeftAction(action: Int) =
        updateConfig { it.copy(cornerTopLeftAction = action) }

    fun setCornerTopRightAction(action: Int) =
        updateConfig { it.copy(cornerTopRightAction = action) }

    fun setCornerBottomLeftAction(action: Int) =
        updateConfig { it.copy(cornerBottomLeftAction = action) }

    fun setCornerBottomRightAction(action: Int) =
        updateConfig { it.copy(cornerBottomRightAction = action) }

    fun setReduceDpi(dpi: Int) = updateConfig { it.copy(reduceDPI = dpi) }

    fun setLaunchMethod(index: Int) = updateConfig { it.copy(windowfy = index) }

    fun setFlags(flags: Int) = updateConfig { it.copy(flags = flags) }

    fun setShowImeInWindow(enabled: Boolean) = updateConfig { it.copy(showImeInWindow = enabled) }

    fun setShowForceShowIme(enabled: Boolean) = updateConfig { it.copy(showForceShowIME = enabled) }

    fun setRecentBackHome(enabled: Boolean) = updateConfig { it.copy(recentBackHome = enabled) }

    fun setRedirectIntentToFreeform(enabled: Boolean) =
        updateConfig { it.copy(redirectIntentToFreeform = enabled) }

    fun setHookRecents(enabled: Boolean) =
        updateConfig { it.copy(hookLauncher = it.hookLauncher.copy(hookRecents = enabled)) }

    fun setHookTaskbar(enabled: Boolean) =
        updateConfig { it.copy(hookLauncher = it.hookLauncher.copy(hookTaskbar = enabled)) }

    fun setHookPopup(enabled: Boolean) =
        updateConfig { it.copy(hookLauncher = it.hookLauncher.copy(hookPopup = enabled)) }

    fun setHookTransientTaskbar(enabled: Boolean) =
        updateConfig { it.copy(hookLauncher = it.hookLauncher.copy(hookTransientTaskbar = enabled)) }

    fun setUseAppList(enabled: Boolean) = settingUseCase.setUseAppList(enabled)

    private fun updateConfig(transform: (Config) -> Config) =
        settingUseCase.updateConfig(transform)
}
