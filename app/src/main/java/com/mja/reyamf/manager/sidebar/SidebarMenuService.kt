package com.mja.reyamf.manager.sidebar

import android.content.Intent
import android.content.res.Resources
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.juanarton.batterysense.batterymonitorservice.ServiceState
import com.juanarton.batterysense.batterymonitorservice.setServiceState
import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.AppInfo
import com.mja.reyamf.common.runMain
import com.mja.reyamf.manager.applist.AppListWindow
import com.mja.reyamf.manager.core.domain.repository.IReyamfRepository
import com.mja.reyamf.manager.services.YAMFManagerProxy
import com.mja.reyamf.manager.ui.sidebar.SidebarMenuScreen
import com.mja.reyamf.manager.ui.theme.ReyamfTheme
import com.mja.reyamf.manager.utils.OverlayLifecycleOwner
import com.mja.reyamf.manager.window.WindowGeometry
import com.mja.reyamf.manager.window.WindowService
import com.mja.reyamf.xposed.IAppListCallback
import com.mja.reyamf.xposed.IWindowStateCallback
import com.mja.reyamf.xposed.utils.componentName
import com.mja.reyamf.xposed.utils.vibratePhone
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.mja.reyamf.common.model.Config as YAMFConfig
import com.mja.reyamf.common.model.LiveConfig

@AndroidEntryPoint
class SidebarMenuService : LifecycleService() {
    companion object {
        const val TAG = "reYAMF_SideBar"
        const val SERVICE_NOTIFICATION_ID = 1
        const val SERVICE_NOTIF_CHANNEL_ID = "BatteryMonitorChannel"
    }

    @Inject
    lateinit var iReyamfRepository: IReyamfRepository

    private lateinit var config: YAMFConfig
    private lateinit var windowManager: WindowManager
    private lateinit var composeView: ComposeView

    private val sidebarApps = mutableStateListOf<AppInfo>()
    private val allApps = mutableStateListOf<AppInfo>()
    /** package -> 0 visible, 1 minimized, 2 parked in the background. */
    private val windowStates = mutableStateMapOf<String, Int>()
    private var isLoading by mutableStateOf(true)
    private var isLoadingAllApps by mutableStateOf(true)
    private var yOffsetPx by mutableIntStateOf(0)
    private var edgeMarginPx by mutableIntStateOf(0)
    private var isRightSide by mutableStateOf(false)
    /** Coalesces the dock-order writes while an icon is being dragged. */
    private var reorderJob: Job? = null

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onCreate() {
        super.onCreate()
        config = gson.fromJson(LiveConfig.stored(this) ?: YAMFManagerProxy.configJson, YAMFConfig::class.java)
        isRightSide = config.sidebarPosition
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        updatePosition()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // Focusable so the picker's search field can raise the IME; the full-screen scrim
            // already consumes every touch, so the app behind gains nothing from holding focus.
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.START or Gravity.TOP
            x = 0
            y = 0
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        composeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            OverlayLifecycleOwner.attachToView(this)
            setContent {
                ReyamfTheme {
                    SidebarMenuScreen(
                        apps = sidebarApps,
                        isLoading = isLoading,
                        isRightSide = isRightSide,
                        yOffsetPx = yOffsetPx,
                        edgeMarginPx = edgeMarginPx,
                        panelWidthDp = config.sidebarWidth,
                        panelHeightDp = config.sidebarHeight,
                        allApps = allApps,
                        isLoadingAllApps = isLoadingAllApps,
                        windowStates = windowStates,
                        onPin = { appInfo ->
                            iReyamfRepository.insertAppInfo(appInfo)
                        },
                        onAppClick = { appInfo ->
                            handleAppClick(appInfo)
                        },
                        onAppLongClick = { appInfo ->
                            handleAppLongClick(appInfo)
                        },
                        onKillWindow = { appInfo ->
                            handleKillWindow(appInfo)
                        },
                        onReorder = { from, to ->
                            handleReorder(from, to)
                        },
                        onOpenAppList = {
                            runMain {
                                startService(Intent(this@SidebarMenuService, AppListWindow::class.java))
                            }
                            hideMenu()
                        },
                        onCurrentToWindow = {
                            YAMFManagerProxy.currentToWindow()
                            hideMenu()
                        },
                        onKillSidebar = {
                            killSidebar()
                        },
                        onDismiss = {
                            hideMenu()
                        }
                    )
                }
            }
        }

        windowManager.addView(composeView, params)
        observePinned()
        loadAllApps()
        loadWindowStates()
    }

    /** The sidebar is recreated on every open, so this is always fresh. */
    private fun loadWindowStates() {
        runCatching {
            YAMFManagerProxy.getWindowStates(object : IWindowStateCallback.Stub() {
                override fun onWindowState(packageName: String, state: Int) {
                    runMain { windowStates[packageName] = state }
                }

                override fun onFinished() {}
            })
        }.onFailure {
            Log.w(TAG, "window states failed", it)
        }
    }

    private fun updatePosition() {
        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = display?.rotation ?: Surface.ROTATION_0
        val isLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        val density = resources.displayMetrics.density
        val screenHeight = Resources.getSystem().displayMetrics.heightPixels
        if (isLandscape) {
            val cutout = display?.cutout
            val nav = windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
            val sideInset = if (isRightSide) {
                maxOf(cutout?.safeInsetRight ?: 0, nav.right)
            } else {
                maxOf(cutout?.safeInsetLeft ?: 0, nav.left)
            }
            edgeMarginPx = maxOf((config.landscapeEdgeMargin * density).toInt(), sideInset)
        } else {
            edgeMarginPx = 0
        }
        yOffsetPx = if (isLandscape) {
            // Landscape has little height to spare: centre the panel instead of following the
            // pill, which would push a bottom-anchored panel off the bottom edge. The side
            // (left/right) still follows the pill.
            val panelHeight = (config.sidebarHeight * density).toInt()
            WindowGeometry.dockOffsetY(
                screenH = screenHeight,
                panelH = panelHeight,
                anchorPx = (screenHeight - panelHeight) / 2,
                shiftPx = (config.sidebarDockOffset * density).toInt()
            )
        } else {
            val panelHeight = (config.sidebarHeight * density).toInt()
            WindowGeometry.dockOffsetY(
                screenH = screenHeight,
                panelH = panelHeight,
                anchorPx = (screenHeight / 2 + config.portraitY) -
                        (config.sidebarPillHeight * density).toInt(),
                shiftPx = (config.sidebarDockOffset * density).toInt()
            )
        }
    }

    /**
     * Collect the Room flow instead of taking one snapshot. Pinning an app anywhere (the
     * picker, the app list) now shows up in the panel immediately, in pin order.
     */
    private fun observePinned() {
        lifecycleScope.launch {
            runCatching {
                iReyamfRepository.getAppInfoList().collect { list ->
                    sidebarApps.clear()
                    sidebarApps.addAll(list)
                    isLoading = false
                }
            }.onFailure {
                Log.w(TAG, "pinned apps flow failed", it)
                isLoading = false
            }
        }
    }

    private fun loadAllApps() {
        isLoadingAllApps = true
        runCatching {
            YAMFManagerProxy.getAppListAsync(object : IAppListCallback.Stub() {
                override fun onAppListReceived(appList: MutableList<AppInfo>) {
                    lifecycleScope.launch(Dispatchers.Main) { allApps.addAll(appList) }
                }

                override fun onAppListFinished() {
                    lifecycleScope.launch(Dispatchers.Main) { isLoadingAllApps = false }
                }
            })
        }.onFailure {
            Log.w(TAG, "app list failed", it)
            isLoadingAllApps = false
        }
    }

    private fun handleAppClick(appInfo: AppInfo) {
        YAMFManagerProxy.createWindowUserspace(appInfo)
        hideMenu()
    }

    /**
     * Escape hatch for an app stuck on a dead display: close the window and let its teardown free
     * the package, so it can be opened normally from the launcher again.
     */
    private fun handleKillWindow(appInfo: AppInfo) {
        val closed = WindowService.closeWindowForPackage(appInfo.activityInfo.packageName)
        Log.d(TAG, "handleKillWindow ${appInfo.activityInfo.packageName} closed=$closed")
        hideMenu()
    }

    private fun handleAppLongClick(appInfo: AppInfo) {
        lifecycleScope.launch(Dispatchers.IO) {
            iReyamfRepository.deleteAppInfo(appInfo)
            lifecycleScope.launch(Dispatchers.Main) {
                sidebarApps.remove(appInfo)
            }
        }
    }

    /**
     * Drag-to-reorder in the dock. The move itself is instant; the write is debounced so a drag
     * that swaps several slots does not rewrite the table on every frame.
     */
    private fun handleReorder(from: Int, to: Int) {
        if (from !in sidebarApps.indices || to !in sidebarApps.indices || from == to) return
        val moved = sidebarApps.removeAt(from)
        sidebarApps.add(to, moved)
        reorderJob?.cancel()
        reorderJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(400)
            iReyamfRepository.reorderAppInfo(sidebarApps.toList())
        }
    }

    private fun hideMenu() {
        vibratePhone(this)
        try {
            windowManager.removeView(composeView)
            stopSelf()
            startService(Intent(this, SidebarService::class.java))
        } catch (e: Exception) {
            Log.d("reYAMF", "Sidebar killed: ${e.message}")
        }
        setServiceState(this, ServiceState.STOPPED)
    }

    private fun killSidebar() {
        try {
            windowManager.removeView(composeView)
            stopSelf()
        } catch (e: Exception) {
            Log.d("reYAMF", "Sidebar killed: ${e.message}")
        }
        setServiceState(this, ServiceState.STOPPED)
    }

    override fun onDestroy() {
        try {
            windowManager.removeView(composeView)
        } catch (_: Exception) {}
        super.onDestroy()
    }
}
