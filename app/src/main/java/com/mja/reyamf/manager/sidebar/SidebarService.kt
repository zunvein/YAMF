package com.mja.reyamf.manager.sidebar

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.PixelFormat
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.view.ContextThemeWrapper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.mja.reyamf.R
import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.AppInfo
import com.mja.reyamf.common.model.Config
import com.mja.reyamf.manager.core.domain.repository.IReyamfRepository
import com.mja.reyamf.manager.services.YAMFManagerProxy
import com.mja.reyamf.manager.ui.sidebar.SidebarPanel
import com.mja.reyamf.manager.ui.theme.ReyamfTheme
import com.mja.reyamf.manager.utils.OverlayLifecycleOwner
import com.mja.reyamf.xposed.IAppListCallback
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.abs

/**
 * One window, one panel. The window is [panelWidth] wide plus a small grab strip and is
 * parked off-screen while closed, so only the strip sits on the screen edge. Dragging the
 * strip moves the window itself; the panel therefore follows the finger without any
 * relayout, and nothing is ever covered while it is closed.
 */
@AndroidEntryPoint
class SidebarService : LifecycleService() {

    companion object {
        private const val TAG = "reYAMF_Sidebar"
        private const val OPEN_FRACTION = 0.3f
        private const val DRAG_SLOP_PX = 8f

        @Volatile
        private var instance: SidebarService? = null

        fun bringToFront() {
            instance?.bringOverlayToFront()
        }
    }

    @Inject
    lateinit var repository: IReyamfRepository

    private lateinit var windowManager: WindowManager
    private lateinit var composeView: ComposeView
    private lateinit var params: WindowManager.LayoutParams
    private var lifecycleOwner: OverlayLifecycleOwner? = null

    private var config = Config()
    private var panelWidthPx = 0
    private var handleWidthPx = 0
    private var isRight = false
    private var isOpen = false
    private var animator: ValueAnimator? = null

    private var dragStartX = 0
    private var dragStartRawX = 0f
    private var dragging = false

    private val allApps = mutableStateListOf<AppInfo>()
    private val pinnedApps = mutableStateListOf<AppInfo>()
    private var loading by mutableStateOf(true)
    private var panelWidthDp by mutableStateOf(300.dp)
    private var handleWidthDp by mutableStateOf(14.dp)
    private var showLabels by mutableStateOf(false)

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        initSidebar()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!::composeView.isInitialized) initSidebar()
        return START_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initSidebar() {
        loadConfig()

        val density = resources.displayMetrics.density
        panelWidthPx = (config.sidebarWidth * density).toInt()
        handleWidthPx = (config.sidebarHandleWidth * density).toInt()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        params = WindowManager.LayoutParams(
            panelWidthPx + handleWidthPx,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            gravity = if (isRight) Gravity.END or Gravity.TOP else Gravity.START or Gravity.TOP
            x = closedX()
            y = 0
        }

        val owner = OverlayLifecycleOwner()
        lifecycleOwner = owner
        val themedContext = ContextThemeWrapper(this, R.style.Theme_Reyamf)
        composeView = ComposeView(themedContext).apply {
            owner.attachTo(this)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
            isFocusableInTouchMode = true
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    setOpen(false)
                    true
                } else {
                    false
                }
            }
            setContent {
                ReyamfTheme {
                    SidebarPanel(
                        apps = allApps,
                        pinned = pinnedApps,
                        isLoading = loading,
                        isRightSide = isRight,
                        panelWidth = panelWidthDp,
                        handleWidth = handleWidthDp,
                        showLabels = showLabels,
                        onAppClick = { openFloating(it) },
                        onPin = { pin(it) },
                        onUnpin = { unpin(it) },
                        onClose = { setOpen(false) },
                        onHandleTouch = { handleHandleTouch(it) }
                    )
                }
            }
        }

        windowManager.addView(composeView, params)
        observePinned()
        loadAllApps()
    }

    private fun loadConfig() {
        config = runCatching {
            gson.fromJson(YAMFManagerProxy.configJson, Config::class.java)
        }.getOrNull() ?: Config()
        isRight = config.sidebarPosition
        panelWidthDp = config.sidebarWidth.dp
        handleWidthDp = config.sidebarHandleWidth.dp
        showLabels = config.sidebarShowLabels
    }

    /** Re-read the config so width/label changes apply the next time the panel opens. */
    private fun refreshGeometry() {
        loadConfig()
        val density = resources.displayMetrics.density
        val panel = (config.sidebarWidth * density).toInt().coerceAtLeast((120 * density).toInt())
        val handle = (config.sidebarHandleWidth * density).toInt().coerceAtLeast((6 * density).toInt())
        if (panel != panelWidthPx || handle != handleWidthPx) {
            panelWidthPx = panel
            handleWidthPx = handle
            params.width = panelWidthPx + handleWidthPx
            if (!isOpen) params.x = closedX()
            runCatching { windowManager.updateViewLayout(composeView, params) }
        }
    }

    private fun observePinned() {
        lifecycleScope.launch {
            runCatching {
                repository.getAppInfoList().collect { list ->
                    pinnedApps.clear()
                    pinnedApps.addAll(list)
                }
            }.onFailure { Log.w(TAG, "pinned apps flow failed", it) }
        }
    }

    private fun loadAllApps() {
        loading = true
        runCatching {
            YAMFManagerProxy.getAppListAsync(object : IAppListCallback.Stub() {
                override fun onAppListReceived(appList: MutableList<AppInfo>) {
                    lifecycleScope.launch(Dispatchers.Main) { allApps.addAll(appList) }
                }

                override fun onAppListFinished() {
                    lifecycleScope.launch(Dispatchers.Main) { loading = false }
                }
            })
        }.onFailure {
            Log.w(TAG, "app list failed", it)
            loading = false
        }
    }

    private fun openFloating(app: AppInfo) {
        YAMFManagerProxy.createWindowUserspace(app)
        setOpen(false)
    }

    private fun pin(app: AppInfo) {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { repository.insertAppInfo(app) }
                .onFailure { Log.w(TAG, "pin failed", it) }
        }
    }

    private fun unpin(app: AppInfo) {
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { repository.deleteAppInfo(app) }
                .onFailure { Log.w(TAG, "unpin failed", it) }
        }
    }

    private fun closedX(): Int = if (isRight) panelWidthPx else -panelWidthPx

    private fun setOpen(open: Boolean, animate: Boolean = true) {
        if (!::params.isInitialized || !::composeView.isInitialized) return
        if (open) refreshGeometry()
        isOpen = open
        animator?.cancel()

        // Focus only while open: the search field needs the IME, and a closed panel must
        // never hold the input focus of the app underneath.
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        params.flags = if (open) baseFlags
        else baseFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED

        if (open) composeView.requestFocus()

        val target = if (open) 0 else closedX()
        if (!animate) {
            params.x = target
            runCatching { windowManager.updateViewLayout(composeView, params) }
            return
        }
        animator = ValueAnimator.ofInt(params.x, target).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { animation ->
                params.x = animation.animatedValue as Int
                runCatching { windowManager.updateViewLayout(composeView, params) }
            }
            start()
        }
    }

    private fun handleHandleTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                animator?.cancel()
                dragStartX = params.x
                dragStartRawX = event.rawX
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - dragStartRawX
                if (!dragging && abs(dx) > DRAG_SLOP_PX) dragging = true
                if (dragging) {
                    val next = dragStartX + if (isRight) -dx.toInt() else dx.toInt()
                    params.x = if (isRight) next.coerceIn(0, panelWidthPx)
                    else next.coerceIn(-panelWidthPx, 0)
                    runCatching { windowManager.updateViewLayout(composeView, params) }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!dragging) {
                    setOpen(!isOpen)
                } else {
                    val progress = 1f - abs(params.x).toFloat() / panelWidthPx
                    setOpen(progress > OPEN_FRACTION)
                }
                dragging = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                return true
            }
        }
        return false
    }

    private fun bringOverlayToFront() {
        if (!::composeView.isInitialized || !composeView.isAttachedToWindow) return
        runCatching {
            windowManager.removeViewImmediate(composeView)
            windowManager.addView(composeView, params)
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        animator?.cancel()
        animator = null
        runCatching { windowManager.removeView(composeView) }
        lifecycleOwner?.destroy()
        lifecycleOwner = null
        super.onDestroy()
    }
}
