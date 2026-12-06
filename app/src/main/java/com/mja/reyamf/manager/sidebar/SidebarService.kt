package com.mja.reyamf.manager.sidebar

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.appcompat.view.ContextThemeWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import com.mja.reyamf.xposed.utils.dpToPx
import kotlin.math.abs
import com.juanarton.batterysense.batterymonitorservice.ServiceState
import com.juanarton.batterysense.batterymonitorservice.setServiceState
import com.mja.reyamf.R
import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.LiveConfig
import com.mja.reyamf.common.runMain
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.mja.reyamf.manager.services.YAMFManagerProxy
import com.mja.reyamf.manager.window.WindowGeometry
import com.mja.reyamf.manager.sidebar.SidebarMenuService.Companion.SERVICE_NOTIFICATION_ID
import com.mja.reyamf.manager.sidebar.SidebarMenuService.Companion.SERVICE_NOTIF_CHANNEL_ID
import com.mja.reyamf.manager.utils.OverlayLifecycleOwner
import com.mja.reyamf.manager.utils.TipUtil
import com.mja.reyamf.manager.window.WindowService
import com.mja.reyamf.xposed.utils.vibratePhone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.mja.reyamf.common.model.Config as YAMFConfig

class SidebarService : Service() {

    companion object {
        @Volatile
        private var instance: SidebarService? = null

        /** How long the pill has to be held before it can be dragged to a new position. */
        private const val HOLD_MS = 400L
        /** Finger travel allowed during the hold; more than this is a swipe, not a hold. */
        private const val HOLD_SLOP_DP = 24

        /** Keeps the sidebar pill above AppWindow's edge back-gesture overlays. */
        fun bringToFront() {
            val service = instance ?: return
            runMain {
                service.bringOverlayToFront()
            }
        }
    }

    lateinit var config: YAMFConfig
    private lateinit var composeView: ComposeView
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var windowManager: WindowManager
    private var isServiceRunning = false

    private var initialX: Int = 0
    private var initialY: Int = 0
    private var initialTouchX: Float = 0f
    private var initialTouchY: Float = 0f
    private var job: Job? = null
    private var movable = false
    private var swipeX = 0

    /** True while the pill has been held long enough to be dragged: shows the move preview. */
    private var moving by mutableStateOf(false)
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    /** Delayed single-tap action, so a second tap can restore a window instead. */
    private var pendingTapJob: Job? = null
    private var lastTapUpTime = 0L
    private val DOUBLE_TAP_MS = 300L

    private var orientation = 0
    /** Width of the pill window in px; its x depends on this and on the phone's width. */
    private var pillWidthPx = 0
    /** Vertical travel range sampled when a drag starts, so a move never queries the display. */
    private var dragYRange = 0

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onCreate() {
        super.onCreate()

        if (!isServiceRunning) {
            isServiceRunning = true
            initSidebar()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isServiceRunning) {
            isServiceRunning = true
            initSidebar()
        }
        return START_STICKY
    }

    /**
     * Physical display size. `resources.displayMetrics` is the *app* area, which in landscape
     * is 1445 px wide on this phone (camera cutout 80 px + navigation bar 75 px), so placing
     * the pill from it leaves a gap after the notch. The real size is the whole screen.
     */
    @Suppress("DEPRECATION")
    private fun realDisplaySize(): Point {
        val size = Point()
        (getSystemService(DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(size)
        if (size.x <= 0 || size.y <= 0) {
            size.x = resources.displayMetrics.widthPixels
            size.y = resources.displayMetrics.heightPixels
        }
        return size
    }

    /**
     * Offset from the screen centre: gravity NO_GRAVITY centres the window at x = 0, so the
     * edge is (screen - width) / 2 away from the middle. The old ±100000 only looked like an
     * edge because WindowManager clamped it back into the display; NO_LIMITS removed that.
     */
    private fun pillX(): Int {
        val range = ((realDisplaySize().x - pillWidthPx) / 2).coerceAtLeast(0)
        return if (config.sidebarPosition) range else -range
    }

    /** Same, vertically: how far the pill may travel from the middle of the screen. */
    private fun pillYRange(): Int {
        val pillHeightPx = (config.sidebarPillHeight * resources.displayMetrics.density).toInt()
        return ((realDisplaySize().y - pillHeightPx) / 2).coerceAtLeast(0)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun initSidebar() {
        val themedContext = ContextThemeWrapper(this, R.style.Theme_Reyamf)
        config = gson.fromJson(LiveConfig.stored(this) ?: YAMFManagerProxy.configJson, YAMFConfig::class.java)
        pillWidthPx = (config.sidebarPillWidth * resources.displayMetrics.density)
            .toInt().coerceAtLeast(1)

        params = WindowManager.LayoutParams(
            pillWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            // NO_LIMITS + no fit insets: the IME opening must never re-fit this window and
            // shift the pill, and SOFT_INPUT_ADJUST_NOTHING keeps it out of the resize path.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            fitInsetsTypes = 0
            gravity = Gravity.NO_GRAVITY
            // With NO_LIMITS the old off-screen x is no longer clamped into the display, so
            // the pill is placed at the edge it belongs to instead of relying on that.
            x = pillX()
        }

        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = display?.rotation ?: Surface.ROTATION_0
        params.y = when (rotation) {
            Surface.ROTATION_0, Surface.ROTATION_180 -> {
                orientation = 0
                config.portraitY
            }
            Surface.ROTATION_90, Surface.ROTATION_270 -> {
                orientation = 1
                config.landscapeY
            }
            else -> 0
        }.coerceIn(-pillYRange(), pillYRange())

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val pillAlpha = if (config.sidebarTransparency == 100) 0xFF else
            (config.sidebarTransparency * 255 / 100)
        val pillColor = android.graphics.Color.argb(pillAlpha, 0xAA, 0xAA, 0xAA)

        val isRight = config.sidebarPosition
        // Old configs deserialize the new fields as 0; 0 thickness is not a valid bar, and
        // -1 is the "unset" marker for the gap, so both fall back to the shipped look.
        val pillBar = WindowGeometry.pillBar(
            pillWidthDp = config.sidebarPillWidth,
            thicknessDp = config.sidebarPillThickness.takeIf { it in 1f..16f } ?: 3.5f,
            marginDp = config.sidebarPillMargin.takeIf { it >= 0 } ?: 5,
            overhangDp = config.sidebarPillOverhang
        )
        val owner = OverlayLifecycleOwner()
        lifecycleOwner = owner
        composeView = ComposeView(themedContext).apply {
            owner.attachTo(this)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
            setOnTouchListener { _, event ->
                handleTouchEvent(event)
            }
            setContent {
                // Only the part of the bar that stays on screen is drawn. The wrapper clips it,
                // so a negative margin reads as a flat cut against the bezel. The bar is square
                // on the outside (a rounded cap can never sit flush) and rounded on the inside.
                val barWidth = pillBar.thicknessDp + if (moving) 2.5f else 0f
                val barVisible = (barWidth - pillBar.overhangDp).coerceAtLeast(0f)
                val barShape = if (isRight) {
                    RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp)
                } else {
                    RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp)
                }
                Box(
                    modifier = Modifier.size(width = config.sidebarPillWidth.dp, height = config.sidebarPillHeight.dp),
                    contentAlignment = if (isRight) Alignment.CenterEnd else Alignment.CenterStart
                ) {
                    Box(
                        modifier = Modifier
                            .padding(
                                start = if (!isRight) pillBar.marginDp.dp else 0.dp,
                                end = if (isRight) pillBar.marginDp.dp else 0.dp
                            )
                            .size(width = barVisible.dp, height = config.sidebarPillHeight.dp)
                            .clipToBounds(),
                        contentAlignment = if (isRight) Alignment.CenterStart else Alignment.CenterEnd
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = barWidth.dp, height = config.sidebarPillHeight.dp)
                                .clip(barShape)
                                // Held: the bar turns solid and thickens, so it is obvious that the
                                // pill is now in move mode and the finger is repositioning it.
                                .background(if (moving) Color(0xFF5B8DEF) else Color(pillColor))
                        )
                    }
                }
            }
        }

        windowManager.addView(composeView, params)
        instance = this

        composeView.post {
            windowManager.updateViewLayout(composeView, params)
        }

        composeView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val currentDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
            val currentRotation = currentDisplay?.rotation ?: Surface.ROTATION_0
            val newOrientation = when (currentRotation) {
                Surface.ROTATION_90, Surface.ROTATION_270 -> 1
                else -> 0
            }
            val targetY = (if (newOrientation == 0) config.portraitY else config.landscapeY)
                .coerceIn(-pillYRange(), pillYRange())
            val targetX = pillX()
            if (orientation != newOrientation || params.y != targetY || params.x != targetX) {
                orientation = newOrientation
                params.y = targetY
                params.x = targetX
                runCatching { windowManager.updateViewLayout(composeView, params) }
            }
        }
    }

    private fun handleTouchEvent(event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                storeTouchs(event)
                true
            }
            MotionEvent.ACTION_MOVE -> {
                moveSidebar(event)
                true
            }
            MotionEvent.ACTION_UP -> {
                openApp(event)
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                job?.cancel()
                movable = false
                moving = false
                true
            }
            else -> false
        }
    }

    private fun openApp(event: MotionEvent): Boolean {
        job?.cancel()
        val wasMovable = movable
        movable = false
        moving = false
        if (wasMovable) {
            // The pill was held and dragged: releasing ends the move. It is neither a swipe-in nor
            // a tap, so the dock must not open just because the finger travelled inward.
            savePillPosition()
            lastTapUpTime = 0L
            return true
        }
        val isRight = config.sidebarPosition
        val deltaY = abs(event.rawY - initialTouchY)
        val deltaX = if (isRight) (initialTouchX - event.rawX) else (event.rawX - initialTouchX)
        val totalDelta = abs(event.rawX - initialTouchX) + deltaY
        val isTap = (!wasMovable && deltaY < 20.dpToPx()) || totalDelta < 15.dpToPx()
        val isSwipeIn = deltaX > 30.dpToPx()
        if (isSwipeIn) {
            vibratePhone(this)
            openMenu()
            return true
        }
        if (!isTap) {
            // A drag is not half of a double tap.
            lastTapUpTime = 0L
            return true
        }
        val now = System.currentTimeMillis()
        if (now - lastTapUpTime < DOUBLE_TAP_MS) {
            // Second tap: bring back the last minimized window instead of opening the menu. This
            // works even when tap-to-open is disabled: it never opens the dock.
            lastTapUpTime = 0L
            pendingTapJob?.cancel()
            pendingTapJob = null
            vibratePhone(this)
            if (!WindowService.revealLastHidden()) {
                TipUtil.showToast(R.string.no_minimized_window)
            }
            return true
        }
        lastTapUpTime = now
        if (!pillTapEnabled()) {
            // Games: a single tap does nothing and never opens the dock. The timestamp above is
            // kept so a double tap can still restore a minimized window.
            return true
        }
        pendingTapJob?.cancel()
        // The menu waits one double-tap window so a second tap can restore a window instead.
        pendingTapJob = CoroutineScope(Dispatchers.Main).launch {
            delay(DOUBLE_TAP_MS)
            pendingTapJob = null
            if (!isServiceRunning) return@launch
            vibratePhone(this@SidebarService)
            openMenu()
        }
        return true
    }

    /** Read live so the switch applies without restarting the pill. */
    private fun pillTapEnabled(): Boolean {
        val live = runCatching {
            gson.fromJson(LiveConfig.stored(this) ?: YAMFManagerProxy.configJson, YAMFConfig::class.java)?.disablePillTap
        }.getOrNull()
        return live?.let { !it } ?: !config.disablePillTap
    }

    private fun openMenu() {
        startService(Intent(this, SidebarMenuService::class.java))
        stopService()
        swipeX = 0
    }

    private fun moveSidebar(event: MotionEvent): Boolean {
        lastTouchX = event.rawX
        lastTouchY = event.rawY
        // A plain swipe must never move the pill: only a held pill follows the finger. That is
        // what stopped a swipe-to-open from changing the pill's vertical position by accident.
        if (!movable) return true
        // y is an offset from the middle of the screen, and NO_LIMITS means WindowManager no
        // longer pulls the pill back, so the reachable range is enforced here.
        val range = dragYRange.coerceAtLeast(0)
        params.y = (initialY + (event.rawY - initialTouchY).toInt()).coerceIn(-range, range)

        windowManager.updateViewLayout(composeView, params)
        return true
    }

    /** Persist the dragged position once, on release; a move event used to write the file. */
    private fun savePillPosition() {
        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        display?.let {
            when (it.rotation) {
                Surface.ROTATION_0, Surface.ROTATION_180 -> config.portraitY = params.y
                Surface.ROTATION_90, Surface.ROTATION_270 -> config.landscapeY = params.y
            }
        }
        val json = gson.toJson(config)
        // The pill is a config writer too: keep the shared copy in sync or the next restart
        // reads the manager's older JSON and the pill jumps back to its previous spot.
        LiveConfig.store(this, json)
        YAMFManagerProxy.updateConfig(json)
    }

    private fun storeTouchs(event: MotionEvent): Boolean {
        // A new touch invalidates a pending menu open from the previous tap.
        pendingTapJob?.cancel()
        pendingTapJob = null
        startCounter()
        initialX = params.x
        initialY = params.y
        initialTouchX = event.rawX
        initialTouchY = event.rawY
        lastTouchX = event.rawX
        lastTouchY = event.rawY
        dragYRange = pillYRange()
        return true
    }

    /**
     * Hold to move. The pill only becomes draggable after the finger has stayed put for
     * [HOLD_MS]; a swipe never reaches it, so opening the dock cannot nudge the position.
     */
    private fun startCounter() {
        job = CoroutineScope(Dispatchers.IO).launch {
            delay(HOLD_MS)
            val travelled = abs(lastTouchX - initialTouchX) + abs(lastTouchY - initialTouchY)
            if (travelled > HOLD_SLOP_DP.dpToPx()) return@launch
            movable = true
            runMain { moving = true }
            vibratePhone(this@SidebarService)
        }
    }

    private fun createNotification(): Notification {
        val channelId = SERVICE_NOTIF_CHANNEL_ID
        val channel = NotificationChannel(
            channelId,
            "reYAMF Sidebar Service",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Sidebar Service Running")
            .setContentText("reYAMF Sidebar Service")
            .build()
    }

    private fun bringOverlayToFront() {
        if (!isServiceRunning || !::composeView.isInitialized || !composeView.isAttachedToWindow) return
        runCatching {
            windowManager.removeViewImmediate(composeView)
            windowManager.addView(composeView, params)
        }
    }

    private fun stopService() {
        if (instance === this) instance = null
        isServiceRunning = false
        try {
            windowManager.removeView(composeView)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } catch (e: Exception) {
            Log.d("reYAMF", "Sidebar killed: ${e.message}")
        }
        lifecycleOwner?.destroy()
        lifecycleOwner = null
        setServiceState(this, ServiceState.STOPPED)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        isServiceRunning = false
        pendingTapJob?.cancel()
        pendingTapJob = null
        try {
            windowManager.removeView(composeView)
        } catch (_: Exception) {}
        lifecycleOwner?.destroy()
        lifecycleOwner = null
        super.onDestroy()
    }
}
