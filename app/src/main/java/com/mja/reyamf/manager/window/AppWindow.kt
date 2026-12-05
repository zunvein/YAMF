package com.mja.reyamf.manager.window

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Context.DISPLAY_SERVICE
import android.content.Context.WINDOW_SERVICE
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.graphics.drawable.BitmapDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.appcompat.view.ContextThemeWrapper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.dynamicanimation.animation.FlingAnimation
import androidx.dynamicanimation.animation.flingAnimationOf
import com.mja.reyamf.R
import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.Config
import com.mja.reyamf.manager.services.YAMFManagerProxy
import com.mja.reyamf.manager.sidebar.SidebarService
import com.mja.reyamf.manager.ui.theme.ReyamfTheme
import com.mja.reyamf.manager.ui.window.AppWindowScreen
import com.mja.reyamf.manager.utils.OverlayLifecycleOwner
import com.mja.reyamf.manager.utils.TipUtil
import com.mja.reyamf.xposed.utils.dpToPx
import com.mja.reyamf.xposed.utils.vibratePhone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sqrt

@SuppressLint("ClickableViewAccessibility")
class AppWindow(
    val context: Context,
    val displayId: Int,
    val configBundle: Bundle,
    private val onDestroyCallback: (Int) -> Unit
) : TextureView.SurfaceTextureListener, SurfaceHolder.Callback {

    companion object {
        const val TAG = "reYAMF_AppWindow"
        const val ACTION_RESET_ALL_WINDOW = "com.mja.reyamf.ui.window.action.ACTION_RESET_ALL_WINDOW"

        // Fallback (API < 31 or SurfaceView): CPU box blur on a small snapshot. The box radius
        // is derived from GPU_BLUR_RADIUS_DP so both paths look about the same.
        private const val LIVE_BLUR_MAX_EDGE = 120   
        private const val LIVE_BLUR_PASSES = 3     
        private const val LIVE_BLUR_INTERVAL_MS = 16L

        // GPU path (API 31+ and TextureView): RenderEffect on the live surface view.
        private const val GPU_BLUR_RADIUS_DP = 12      
        private const val GPU_BLUR_ANIM_IN_MS = 300L
        private const val GPU_BLUR_ANIM_OUT_MS = 300L
        private const val GPU_BLUR_DIM = 1f           

        // Window states reported to system_server for the sidebar badge.
        const val WINDOW_STATE_VISIBLE = 0
        const val WINDOW_STATE_MINIMIZED = 1
        const val WINDOW_STATE_BACKGROUND = 2
        private const val MIN_DPI = 96
        /** Square at each screen corner (dp) where a dropped window turns Small. */
        private const val CORNER_ZONE_DP = 72f
        /** Height of the window's title bar, matching TITLE_BAR_HEIGHT in AppWindowScreen. */
        private const val TITLE_BAR_HEIGHT_DP = 34f
    }

    private val themedContext = ContextThemeWrapper(context, R.style.Theme_Reyamf)
    private val windowManager = context.getSystemService(WINDOW_SERVICE) as WindowManager
    val config: Config = configBundle.getString("configJson")?.let {
        runCatching { gson.fromJson(it, Config::class.java) }.getOrNull()
    } ?: runCatching {
        gson.fromJson(YAMFManagerProxy.getConfigJson(), Config::class.java)
    }.getOrNull() ?: Config()

    lateinit var surfaceView: View
    private lateinit var composeView: ComposeView

    private val surfaceOnTouchListener = SurfaceOnTouchListener()
    private val surfaceOnGenericMotionListener = SurfaceOnGenericMotionListener()

    private var isMini by mutableStateOf(false)
    private var isHidden by mutableStateOf(false)
    /** True while the app task is parked in the background; restoring resumes it in place. */
    private var isBackgrounded = false
    /** True while the Small toggle is on: the window and its dpi are scaled together. */
    private var smallMode by mutableStateOf(false)
    /** Scales used when Small was entered; leaving Small divides by the same values. */
    private var smallScaleWidth = 0.65f
    private var smallScaleHeight = 0.65f
    private var smallBaseDpi = 0
    private var smallBaseWidthPx = 0
    private var isCollapsed by mutableStateOf(false)
    /** True while a title-bar drag hovers a screen corner and releasing would turn Small. */
    private var snapArmed by mutableStateOf(false)
    /** Corner the current drag points at, [WindowGeometry.CORNER_NONE] when it points nowhere. */
    private var snapCorner = WindowGeometry.CORNER_NONE
    /** Corner to return to once the Small shrink animation has finished. */
    private var pendingCorner = WindowGeometry.CORNER_NONE
    /** Pinned windows stay above the other windows until they are unpinned. */
    var isPinned by mutableStateOf(false)
    /** Window offset saved on collapse; the icon drags freely, un-collapsing returns here. */
    private var collapsedWindowX = 0
    private var collapsedWindowY = 0
    /** Last place the user put the collapsed icon: a screen side plus a vertical offset. */
    private var hasIconPosition = false
    private var iconOnRight = false
    private var iconY = 0
    private var isSuperShown by mutableStateOf(false)
    private var isClosing by mutableStateOf(false)
    private var blurBitmap by mutableStateOf<Bitmap?>(null)
    private var blurJob: Job? = null
    private var blurEpoch = 0
    private var captureBitmap: Bitmap? = null
    private val blurBuffers = arrayOfNulls<Bitmap>(3)
    private var blurBufferIndex = 0
    private var blurPxA: IntArray? = null
    private var blurPxB: IntArray? = null
    @Volatile private var liveBlurRadius = 1

    // GPU blur state.
    private var gpuBlurAnimator: ValueAnimator? = null
    private var gpuBlurRadiusPx = 0f

    private var taskIcon by mutableStateOf<Bitmap?>(null)
    private var taskLabel by mutableStateOf("")
    private var windowWidthDp by mutableStateOf(config.defaultWindowWidth.dp)
    private var windowHeightDp by mutableStateOf(config.defaultWindowHeight.dp)
    private var previewWidthDp by mutableStateOf(config.defaultWindowWidth.dp)
    private var previewHeightDp by mutableStateOf(config.defaultWindowHeight.dp)
    private var isResizingLayout = false
    private var orientation by mutableIntStateOf(0)
    /** Size this window last had in each orientation; rotating restores the matching one. */
    private var portraitWidthDp = 0f
    private var portraitHeightDp = 0f
    private var landscapeWidthDp = 0f
    private var landscapeHeightDp = 0f

    private var halfWidth = 0
    private var halfHeight = 0
    private var newDpi = calculateDpi(
        config.defaultWindowWidth, config.defaultWindowHeight,
        calculateScreenInches(config.defaultWindowWidth, config.defaultWindowHeight)
    ) - reduceDpiFor(orientation)
    private var originalWidthPx: Int = 0
    private var originalHeightPx: Int = 0
    private var isResize: Boolean = true
    private var params = WindowManager.LayoutParams()
    private var lastClickTime = 0L
    private val DOUBLE_CLICK_TIME_DELTA: Long = 300
    private var isDestroyed = false
    private var isTop = true
    private var isReordering = false
    private var isAnimatingSize = false
    private var sizeAnimationJob: Job? = null
    /**
     * Set from [rotate] until the new orientation's size has landed. While it is on the Compose
     * size animation snaps and surface-driven VirtualDisplay resizes are ignored: a rotation is
     * one hard cut. Tweening it made the window pass through "old width + new height" frames and
     * resize the virtual display on every one of them, which on this phone turned a 90-degree
     * flip into a several-second fat window.
     */
    private var rotationSettling by mutableStateOf(false)
    /** Last rotation whose "already in this orientation" outcome was logged (touches re-check). */
    private var loggedRotation = -1
    private var windowSurface: Surface? = null
    private var savedSurfaceTexture: SurfaceTexture? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var windowRecomposer: Recomposer? = null
    private var recomposeJob: Job? = null
    private var reorderScheduled = false

    // Off-main-thread touch injection.
    private val injectionChannel = Channel<MotionEvent>(Channel.UNLIMITED)
    private var injectionJob: Job? = null

    private val broadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == ACTION_RESET_ALL_WINDOW) {
                resetWindow()
            }
        }
    }

    init {
        runCatching {
            doInit()
        }.onFailure { e ->
            Log.e(TAG, "Failed to create new window view", e)
            TipUtil.showToast("Failed to create new window view")
        }
    }

    private fun doInit() {
        injectionJob = CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            for (event in injectionChannel) {
                runCatching {
                    YAMFManagerProxy.injectMotionEvent(displayId, event)
                }.onFailure { e ->
                    Log.e(TAG, "Failed to inject motion event", e)
                }
                event.recycle()
            }
        }

        surfaceView = when (config.surfaceView) {
            0 -> SurfaceView(themedContext).apply {
                holder.addCallback(this@AppWindow)
            }
            1 -> TextureView(themedContext).apply {
                surfaceTextureListener = this@AppWindow
            }
            else -> SurfaceView(themedContext).apply {
                holder.addCallback(this@AppWindow)
            }
        }

        surfaceView.setOnTouchListener(surfaceOnTouchListener)
        surfaceView.setOnGenericMotionListener(surfaceOnGenericMotionListener)

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            PixelFormat.TRANSLUCENT
        )

        val displayManager = context.getSystemService(DISPLAY_SERVICE) as DisplayManager
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = display?.rotation ?: Surface.ROTATION_0
        refreshScreenSize()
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
        }

        params.apply {
            // Gravity stays CENTER; landscape placement below sets params.x as an offset.
            gravity = Gravity.CENTER
            x = 0
            y = 0
        }

        val wantedW = if (orientation == 1) config.defaultWindowWidthLandscape else config.defaultWindowWidth
        val wantedH = if (orientation == 1) config.defaultWindowHeightLandscape else config.defaultWindowHeight
        // A landscape default (or a size remembered from the other orientation) can be taller
        // than the screen it opens on; never create a window that does not fit.
        val (defaultW, defaultH) = clampSizeToScreen(wantedW.toFloat(), wantedH.toFloat())
        windowWidthDp = defaultW.dp
        windowHeightDp = defaultH.dp
        previewWidthDp = defaultW.dp
        previewHeightDp = defaultH.dp
        newDpi = calculateDpi(
            defaultW.toInt(), defaultH.toInt(),
            calculateScreenInches(defaultW.toInt(), defaultH.toInt())
        ) - reduceDpiFor(orientation)
        originalWidthPx = defaultW.dpToPx().toInt()
        originalHeightPx = defaultH.dpToPx().toInt()
        if (orientation == 1) {
            landscapeWidthDp = defaultW
            landscapeHeightDp = defaultH
        } else {
            portraitWidthDp = defaultW
            portraitHeightDp = defaultH
        }
        applyLandscapePlacement()

        val owner = OverlayLifecycleOwner()
        lifecycleOwner = owner
        
        val recomposer = Recomposer(AndroidUiDispatcher.Main)
        windowRecomposer = recomposer
        recomposeJob = CoroutineScope(AndroidUiDispatcher.Main).launch {
            recomposer.runRecomposeAndApplyChanges()
        }
        composeView = ComposeView(themedContext).apply {
            owner.attachTo(this)
            setParentCompositionContext(recomposer)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
            setContent {
                ReyamfTheme {
                    AppWindowScreen(
                        surfaceView = surfaceView,
                        isCollapsed = isCollapsed,
                        isMini = isMini,
                        isSmall = smallMode,
                        isRotating = rotationSettling,
                        isClosing = isClosing,
                        taskIcon = taskIcon,
                        taskLabel = taskLabel,
                        windowWidthDp = previewWidthDp,
                        windowHeightDp = previewHeightDp,
                        cornerRadiusDp = config.windowRoundedCorner.dp,
                        showTitleLabel = !config.hideTitleLabel,
                        isSnapArmed = snapArmed,
                        isPinned = isPinned,
                        onTogglePin = {
                            togglePin()
                        },
                        onShowKeyboard = {
                            YAMFManagerProxy.showKeyboard(displayId)
                        },
                        onBack = {
                            YAMFManagerProxy.injectKeyEvent(displayId, KeyEvent.KEYCODE_BACK)
                        },
                        onMinimize = {
                            hideWindow()
                        },
                        onMinimizeBackground = {
                            backgroundWindow()
                        },
                        onToggleSmall = {
                            toggleSmall()
                        },
                        onFullscreen = {
                            YAMFManagerProxy.moveToFullscreen(displayId)
                            performClose()
                        },
                        onCollapse = {
                            collapsedWindowX = params.x
                            collapsedWindowY = params.y
                            isCollapsed = true
                            updateWindowLayoutSize()
                            placeCollapsedIcon()
                        },
                        onClose = {
                            performClose()
                        },
                        onResizeStart = {
                            isResizingLayout = true
                        },
                        onResizeDelta = { dx, dy ->
                            val density = themedContext.resources.displayMetrics.density
                            if (smallMode) {
                                // Small keeps the dp viewport fixed, so both axes scale together.
                                val w = previewWidthDp.value
                                val h = previewHeightDp.value
                                val scale = 1f + ((dx / density) / w + (dy / density) / h) / 2f
                                previewWidthDp = (w * scale).coerceAtLeast(120f).dp
                                previewHeightDp = (h * scale).coerceAtLeast(160f).dp
                            } else {
                                val newW = (previewWidthDp.value + dx / density).coerceAtLeast(120f)
                                val newH = (previewHeightDp.value + dy / density).coerceAtLeast(160f)
                                previewWidthDp = newW.dp
                                previewHeightDp = newH.dp
                            }
                            updateWindowLayoutSize()
                        },
                        onResizeEnd = {
                            isResizingLayout = false
                            windowWidthDp = previewWidthDp
                            windowHeightDp = previewHeightDp
                            rememberSizeForOrientation()
                            updateWindowLayoutSize()
                            applyVirtualDisplaySize()
                            // The layout listener skips the resize gesture, so the last size can
                            // still be hanging off the screen when the finger lifts.
                            clampToScreen()
                            runCatching { windowManager.updateViewLayout(composeView, params) }
                        },
                        onBarTouch = { event ->
                            handleBarTouch(event)
                            moveToTopIfNeed(event)
                            true
                        }
                    )
                }
            }
        }

        params.width = computeTargetWindowWidthPx()
        windowManager.addView(composeView, params)
        // Safety net: whatever changed the view's size (rotation, Small, a resize), the window is
        // put back inside the screen as soon as the new size is laid out. Without this the clamp
        // only ran on rotate() and on a drag, so a size change could leave the window off screen.
        composeView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (isDestroyed || isCollapsed || isMini || isResizingLayout) return@addOnLayoutChangeListener
            val sameSize = (right - left == oldRight - oldLeft) && (bottom - top == oldBottom - oldTop)
            if (sameSize) return@addOnLayoutChangeListener
            composeView.post {
                if (!isDestroyed && clampToScreen()) {
                    runCatching { windowManager.updateViewLayout(composeView, params) }
                }
            }
        }
        // A pinned window that already exists must stay above this new one.
        WindowService.raisePinnedWindows(displayId)
        SidebarService.bringToFront()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(broadcastReceiver, IntentFilter(ACTION_RESET_ALL_WINDOW), Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(broadcastReceiver, IntentFilter(ACTION_RESET_ALL_WINDOW))
        }
    }

    /**
     * Plain tap on the three-dot button. A single tap opens the window menu; a double tap
     * closes the window. Taps on the rest of the bar never reach this.
     */
    private fun handleMenuTap() {
        val clickTime = System.currentTimeMillis()
        if (clickTime - lastClickTime < DOUBLE_CLICK_TIME_DELTA) {
            lastClickTime = 0L
            performClose()
        } else if (!isSuperShown) {
            lastClickTime = clickTime
            showSuperLayout()
        } else {
            lastClickTime = clickTime
        }
    }

    /**
     * Plain tap on the expanded window bar, outside the three-dot button. The bar is a
     * drag handle: a single tap does nothing, a double tap closes the window.
     */
    private fun handleBarTap() {
        val clickTime = System.currentTimeMillis()
        if (clickTime - lastClickTime < DOUBLE_CLICK_TIME_DELTA) {
            lastClickTime = 0L
            performClose()
        } else {
            lastClickTime = clickTime
        }
    }

    private fun showSuperLayout() {
        isSuperShown = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && surfaceView is TextureView) {
            animateGpuBlurTo(gpuBlurTargetPx())
        } else {
            startLiveBlur()
        }
    }

    private fun hideSuperLayout(onEnd: (() -> Unit)? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && surfaceView is TextureView) {
            animateGpuBlurTo(0f)
        } else {
            stopLiveBlur()
        }
        isSuperShown = false
        onEnd?.invoke()
    }

    private fun gpuBlurTargetPx(): Float = GPU_BLUR_RADIUS_DP.dpToPx().toFloat()

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyGpuBlur(radiusPx: Float) {
        gpuBlurRadiusPx = radiusPx
        if (radiusPx < 0.5f) {
            surfaceView.setRenderEffect(null)
            return
        }
        // CLAMP keeps the edges from fading to transparent/dark.
        val blur = RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
        val effect = if (GPU_BLUR_DIM < 1f) {
            val progress = (radiusPx / gpuBlurTargetPx()).coerceIn(0f, 1f)
            val s = 1f - (1f - GPU_BLUR_DIM) * progress
            val dim = RenderEffect.createColorFilterEffect(
                ColorMatrixColorFilter(ColorMatrix().apply { setScale(s, s, s, 1f) })
            )
            // Inner effect (blur) runs first, then the outer (dim).
            RenderEffect.createChainEffect(dim, blur)
        } else {
            blur
        }
        surfaceView.setRenderEffect(effect)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun animateGpuBlurTo(target: Float) {
        gpuBlurAnimator?.cancel()
        gpuBlurAnimator = null
        if (isDestroyed) return
        gpuBlurAnimator = ValueAnimator.ofFloat(gpuBlurRadiusPx, target).apply {
            duration = if (target > 0f) GPU_BLUR_ANIM_IN_MS else GPU_BLUR_ANIM_OUT_MS
            addUpdateListener {
                if (!isDestroyed) applyGpuBlur(it.animatedValue as Float)
            }
            start()
        }
    }

    private fun startLiveBlur() {
        blurJob?.cancel()
        val epoch = ++blurEpoch
        blurJob = CoroutineScope(Dispatchers.Default).launch {
            while (isActive && epoch == blurEpoch) {
                val shot = withContext(Dispatchers.Main) {
                    if (epoch != blurEpoch || !isSuperShown || isDestroyed) null
                    else captureWindowFrame()
                }
                if (shot == null) {
                    if (surfaceView !is TextureView) break
                    delay(LIVE_BLUR_INTERVAL_MS)
                    continue
                }
                val blurred = runCatching { boxBlur(shot, liveBlurRadius) }.getOrNull()
                val published = withContext(Dispatchers.Main) {
                    if (epoch != blurEpoch || !isSuperShown || isDestroyed || blurred == null) {
                        false
                    } else {
                        blurBitmap = blurred
                        true
                    }
                }
                if (!published && (epoch != blurEpoch || !isSuperShown || isDestroyed)) break
                delay(LIVE_BLUR_INTERVAL_MS)
            }
        }
    }

    private fun stopLiveBlur(recycleNow: Boolean = false) {
        blurEpoch++
        blurJob?.cancel()
        blurJob = null
        blurBitmap = null
        val pending = ArrayList<Bitmap>(6)
        captureBitmap?.let { pending.add(it) }
        blurBuffers.forEach { it?.let(pending::add) }
        captureBitmap = null
        blurBuffers.fill(null)
        blurBufferIndex = 0
        blurPxA = null
        blurPxB = null
        val recycle = {
            pending.forEach { bmp ->
                if (!bmp.isRecycled) runCatching { bmp.recycle() }
            }
        }
        if (recycleNow || !::composeView.isInitialized) {
            recycle()
        } else {
            composeView.postDelayed(recycle, 400)
        }
    }

    private fun captureWindowFrame(): Bitmap? {
        val tv = surfaceView as? TextureView ?: return null
        if (!tv.isAvailable) return null
        val w = tv.width
        val h = tv.height
        if (w <= 0 || h <= 0) return null
        val scale = LIVE_BLUR_MAX_EDGE.toFloat() / maxOf(w, h)
        val bw = (w * scale).toInt().coerceAtLeast(1)
        val bh = (h * scale).toInt().coerceAtLeast(1)
        val sigma = gpuBlurTargetPx() * scale
        val rr = 3f * sigma * sigma / LIVE_BLUR_PASSES
        liveBlurRadius = ((sqrt(1f + 4f * rr) - 1f) / 2f).roundToInt()
            .coerceIn(1, maxOf(1, minOf(bw, bh) / 2))
        var bmp = captureBitmap
        if (bmp == null || bmp.width != bw || bmp.height != bh || bmp.isRecycled) {
            bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            captureBitmap = bmp
        }
        return tv.getBitmap(bmp)
    }

    /**
     * Separable box blur, [LIVE_BLUR_PASSES] passes per axis (close to a Gaussian), with
     * edge clamping like the GPU path. All integer running sums, so nothing drifts from
     * frame to frame. Writes the buffer Compose is not showing. Runs on the blur coroutine.
     */
    private fun boxBlur(src: Bitmap, radius: Int): Bitmap? {
        val w = src.width
        val h = src.height
        if (w <= 1 || h <= 1) return src

        val n = w * h
        val a = blurPxA?.takeIf { it.size == n } ?: IntArray(n).also { blurPxA = it }
        val b = blurPxB?.takeIf { it.size == n } ?: IntArray(n).also { blurPxB = it }
        src.getPixels(a, 0, w, 0, 0, w, h)

        repeat(LIVE_BLUR_PASSES) {
            boxBlurAxis(a, b, w, h, radius, horizontal = true)
            boxBlurAxis(b, a, w, h, radius, horizontal = false)
        }

        val index = (blurBufferIndex + 1) % blurBuffers.size
        var dst = blurBuffers[index]
        if (dst == null || dst.width != w || dst.height != h || dst.isRecycled) {
            dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            blurBuffers[index] = dst
        }
        dst.setPixels(a, 0, w, 0, 0, w, h)
        blurBufferIndex = index
        return dst
    }

    /** One box-blur pass along one axis. Blurs RGB only; the output is always opaque. */
    private fun boxBlurAxis(
        src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean
    ) {
        val len = if (horizontal) w else h    
        val lines = if (horizontal) h else w     
        val step = if (horizontal) 1 else w   
        val lineStep = if (horizontal) w else 1 
        val div = 2 * r + 1
        val half = div / 2
        val last = len - 1

        for (line in 0 until lines) {
            val base = line * lineStep

            val first = src[base]
            var sr = ((first shr 16) and 0xFF) * r
            var sg = ((first shr 8) and 0xFF) * r
            var sb = (first and 0xFF) * r
            for (k in 0..r) {
                val p = src[base + minOf(k, last) * step]
                sr += (p shr 16) and 0xFF
                sg += (p shr 8) and 0xFF
                sb += p and 0xFF
            }

            var o = base
            for (i in 0 until len) {
                dst[o] = (0xFF shl 24) or
                        (((sr + half) / div) shl 16) or
                        (((sg + half) / div) shl 8) or
                        ((sb + half) / div)

                // Slide the window: add pixel i + r + 1, drop pixel i - r (both clamped).
                val add = src[base + minOf(i + r + 1, last) * step]
                val sub = src[base + maxOf(i - r, 0) * step]
                sr += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                sg += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                sb += (add and 0xFF) - (sub and 0xFF)
                o += step
            }
        }
    }

    private fun startMinimize() {
        if (isMini || isDestroyed) return
        sizeAnimationJob?.cancel()
        isAnimatingSize = true
        isMini = true
        updateWindowLayoutSize()

        sizeAnimationJob = CoroutineScope(Dispatchers.Main).launch {
            delay(240)
            isAnimatingSize = false
            if (!isDestroyed && isMini) {
                val wPx = (previewWidthDp.value / 2).dpToPx().toInt()
                val hPx = (previewHeightDp.value / 2).dpToPx().toInt()
//                val dpi = calculateDpi(wPx, hPx, calculateScreenInches(wPx, hPx)) - reduceDpiFor(orientation)
//                if (surfaceView is TextureView) {
//                    (surfaceView as TextureView).surfaceTexture?.setDefaultBufferSize(wPx, hPx)
//                }
//                YAMFManagerProxy.resizeVirtualDisplay(displayId, wPx, hPx, dpi)
            }
        }
    }

    private fun restoreMini() {
        if (!isMini || isDestroyed) return
        sizeAnimationJob?.cancel()
        isAnimatingSize = true
        isMini = false
        updateWindowLayoutSize()

        sizeAnimationJob = CoroutineScope(Dispatchers.Main).launch {
            delay(240)
            isAnimatingSize = false
            if (!isDestroyed && !isMini) {
                val wPx = previewWidthDp.value.dpToPx().toInt()
                val hPx = previewHeightDp.value.dpToPx().toInt()
//                val dpi = calculateDpi(wPx, hPx, calculateScreenInches(wPx, hPx)) - reduceDpiFor(orientation)
//                if (surfaceView is TextureView) {
//                    (surfaceView as TextureView).surfaceTexture?.setDefaultBufferSize(wPx, hPx)
//                }
//                YAMFManagerProxy.resizeVirtualDisplay(displayId, wPx, hPx, dpi)
            }
        }
    }

    private fun performClose() {
        sizeAnimationJob?.cancel()
        sizeAnimationJob = null
        if (config.animationSpeed <= 0f) {
            onDestroy()
        } else {
            isClosing = true
            CoroutineScope(Dispatchers.Main).launch {
                delay(200)
                onDestroy()
            }
        }
    }

    fun onDestroy() {
        if (isDestroyed) return
        isDestroyed = true
        Log.d(TAG, "onDestroy: displayId=$displayId")

        gpuBlurAnimator?.cancel()
        gpuBlurAnimator = null
        stopLiveBlur(recycleNow = true)
        sizeAnimationJob?.cancel()
        sizeAnimationJob = null
        xAnimation?.cancel()
        yAnimation?.cancel()
        velocityTracker?.recycle()
        velocityTracker = null
        injectionJob?.cancel()
        injectionChannel.close()

        runCatching { context.unregisterReceiver(broadcastReceiver) }
        runCatching { windowManager.removeView(composeView) }
        YAMFManagerProxy.destroyWindow(displayId)
        lifecycleOwner?.destroy()
        lifecycleOwner = null
        recomposeJob?.cancel()
        recomposeJob = null
        windowRecomposer?.cancel()
        windowRecomposer = null
        windowSurface?.release()
        windowSurface = null
        savedSurfaceTexture?.release()
        savedSurfaceTexture = null
        onDestroyCallback(displayId)
    }

    private fun computeTargetWindowWidthPx(): Int {
        return when {
            isCollapsed || isMini -> WindowManager.LayoutParams.WRAP_CONTENT
            else -> (previewWidthDp.value + 4f).dpToPx().toInt()
        }
    }

    private fun updateWindowLayoutSize() {
        if (!::composeView.isInitialized || isDestroyed) return
        val targetWidth = computeTargetWindowWidthPx()
        if (params.width != targetWidth) {
            params.width = targetWidth
            runCatching { windowManager.updateViewLayout(composeView, params) }
        }
    }

    /** DPI reduction for the current orientation. Landscape games usually want a different one. */
    private fun reduceDpiFor(orientation: Int): Int =
        if (orientation == 1) config.reduceDpiLandscape else config.reduceDPI

    /**
     * DPI for a window of [wPx] pixels. While Small is on the window keeps the dp viewport it
     * had when Small was entered, so the app lays out the same UI and only the pixels shrink.
     */
    private fun dpiFor(wPx: Int, hPx: Int): Int {
        if (smallMode && smallBaseWidthPx > 0) {
            val scaled = smallBaseDpi.toFloat() * wPx / smallBaseWidthPx
            return (scaled + 0.5f).toInt().coerceAtLeast(MIN_DPI)
        }
        return calculateDpi(wPx, hPx, calculateScreenInches(wPx, hPx)) - reduceDpiFor(orientation)
    }

    /** Applies the current content size + dpi to the VirtualDisplay. */
    private fun applyVirtualDisplaySize() {
        val wPx = previewWidthDp.value.dpToPx().toInt()
        val hPx = previewHeightDp.value.dpToPx().toInt()
        val dpi = dpiFor(wPx, hPx)
        newDpi = dpi
        if (surfaceView is TextureView) {
            (surfaceView as TextureView).surfaceTexture?.setDefaultBufferSize(wPx, hPx)
        }
        YAMFManagerProxy.resizeVirtualDisplay(displayId, wPx, hPx, dpi)
    }

    /**
     * Small toggle: the window and its dpi shrink by the same factor, so the app keeps the same
     * dp viewport and does not re-lay out. Tap again (menu or title bar) to return.
     */
    private fun toggleSmall() {
        if (isDestroyed) return
        pendingCorner = WindowGeometry.CORNER_NONE
        if (smallMode) exitSmall() else enterSmall()
    }

    private fun enterSmall() {
        if (smallMode || isDestroyed) return
        // Older configs deserialize the per-axis fields as 0; fall back to the single scale
        // that shipped before them, then to the default.
        val legacy = config.smallWindowScale.takeIf { it in 0.4f..0.9f } ?: 0.65f
        val scaleWidth = config.smallWindowWidthScale.takeIf { it in 0.4f..0.9f } ?: legacy
        val scaleHeight = config.smallWindowHeightScale.takeIf { it in 0.4f..0.9f } ?: legacy
        val wPx = previewWidthDp.value.dpToPx().toInt()
        val hPx = previewHeightDp.value.dpToPx().toInt()
        smallScaleWidth = scaleWidth
        smallScaleHeight = scaleHeight
        smallBaseDpi = dpiFor(wPx, hPx)
        smallBaseWidthPx = wPx
        smallMode = true
        windowWidthDp = previewWidthDp * scaleWidth
        windowHeightDp = previewHeightDp * scaleHeight
        previewWidthDp = windowWidthDp
        previewHeightDp = windowHeightDp
        updateWindowLayoutSize()
        sizeAnimationJob?.cancel()
        isAnimatingSize = true
        sizeAnimationJob = CoroutineScope(Dispatchers.Main).launch {
            delay(260)
            isAnimatingSize = false
            if (!isDestroyed && smallMode) {
                clampToScreen()
                // Shrinking happens around the window centre; a corner drop must stay flush.
                if (pendingCorner != WindowGeometry.CORNER_NONE) snapToCorner(pendingCorner)
                runCatching { windowManager.updateViewLayout(composeView, params) }
                applyVirtualDisplaySize()
            }
        }
    }

    private fun exitSmall() {
        if (!smallMode || isDestroyed) return
        smallMode = false
        windowWidthDp = previewWidthDp / smallScaleWidth
        windowHeightDp = previewHeightDp / smallScaleHeight
        previewWidthDp = windowWidthDp
        previewHeightDp = windowHeightDp
        updateWindowLayoutSize()
        sizeAnimationJob?.cancel()
        isAnimatingSize = true
        sizeAnimationJob = CoroutineScope(Dispatchers.Main).launch {
            delay(260)
            isAnimatingSize = false
            if (!isDestroyed && !smallMode) {
                clampToScreen()
                runCatching { windowManager.updateViewLayout(composeView, params) }
                applyVirtualDisplaySize()
            }
        }
    }

    /** Screen off: a minimized window that is still rendering can stop for the night. */
    fun onScreenOff() {
        if (!isHidden || isDestroyed || isBackgrounded) return
        backgroundWindow()
    }

    /** Screen-space size of the phone in px; the corner-zone test needs the real screen. */
    @Suppress("DEPRECATION")
    private fun screenSize(): Point {
        val size = Point()
        (context.getSystemService(DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.getSize(size)
        if (size.x <= 0 || size.y <= 0) {
            size.x = context.resources.displayMetrics.widthPixels
            size.y = context.resources.displayMetrics.heightPixels
        }
        return size
    }

    /**
     * This ROM keeps no logcat lines for the app uid (the buffer has zero of them), so the
     * rotation path also goes through the module's file log in system_server.
     */
    private fun wlog(message: String) {
        Log.d(TAG, message)
        runCatching { YAMFManagerProxy.logLine(message) }
    }

    /**
     * The phone's rotation as this process sees it. The Display object can still report the old
     * rotation for a moment after a flip, which made a portrait→landscape flip get skipped.
     */
    private fun currentPhoneRotation(): Int =
        if (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            Surface.ROTATION_90
        } else {
            Surface.ROTATION_0
        }

    /**
     * Arms the corner snap while the finger sits in a screen corner. Only the expanded window
     * may shrink: a collapsed icon or a mini window dragged into a corner stays what it is.
     */
    private fun updateSnapArm(event: MotionEvent) {
        val corner = if (isCollapsed || isMini || smallMode || isDestroyed) {
            WindowGeometry.CORNER_NONE
        } else {
            WindowGeometry.cornerTarget(
                event.rawX, event.rawY, dragScreen.x, dragScreen.y, (CORNER_ZONE_DP.dpToPx()).toInt()
            )
        }
        if (corner != WindowGeometry.CORNER_NONE && !snapArmed) vibratePhone(context)
        snapArmed = corner != WindowGeometry.CORNER_NONE
        snapCorner = corner
    }

    private fun clearSnapArm() {
        snapArmed = false
        snapCorner = WindowGeometry.CORNER_NONE
    }

    /** Puts the window flush in [corner] and remembers it for after the Small shrink. */
    private fun snapToCorner(corner: Int) {
        val maxX = horizontalRange()
        val maxY = verticalRange()
        params.x = WindowGeometry.cornerOffsetX(corner, maxX)
        params.y = WindowGeometry.cornerOffsetY(corner, maxY)
        runCatching { windowManager.updateViewLayout(composeView, params) }
        if (isCollapsed) rememberIconPosition()
    }

    /**
     * Pin on top. Every window is its own overlay, so "in front" means "added last". A pinned
     * window re-adds itself above the others and is re-raised whenever another one comes up.
     */
    private fun togglePin() {
        if (isDestroyed) return
        isPinned = !isPinned
        if (isPinned) {
            bringViewsToFront()
            TipUtil.showToast("Pinned on top")
        }
        Log.d(TAG, "togglePin: displayId=$displayId pinned=$isPinned")
    }

    /** Called by WindowService when another window came to the front. */
    fun raiseOverlay() {
        if (isDestroyed) return
        bringViewsToFront()
    }

    fun resetWindow() {
        showWindow()
        smallMode = false
        params.x = 0
        params.y = 0
        windowWidthDp = 200.dp
        windowHeightDp = 300.dp
        previewWidthDp = 200.dp
        previewHeightDp = 300.dp
        params.width = computeTargetWindowWidthPx()
        windowManager.updateViewLayout(composeView, params)
        applyVirtualDisplaySize()
    }

    private fun scheduleBringViewsToFront() {
        if (reorderScheduled || isDestroyed) return
        reorderScheduled = true
        composeView.post {
            reorderScheduled = false
            if (!isDestroyed) bringViewsToFront()
        }
    }

    private fun bringViewsToFront() {
        if (isDestroyed) return
        runCatching {
            isReordering = true
            try {
                windowManager.removeViewImmediate(composeView)
                windowManager.addView(composeView, params)
                val textureView = surfaceView as? TextureView
                val preserved = savedSurfaceTexture
                if (textureView != null && preserved != null && textureView.surfaceTexture == null) {
                    runCatching { textureView.setSurfaceTexture(preserved) }
                    savedSurfaceTexture = null
                }
            } finally {
                isReordering = false
            }
            SidebarService.bringToFront()
        }
    }

    private fun moveToTop() {
        isTop = true
        scheduleBringViewsToFront()
        YAMFManagerProxy.windowMovedToTop(displayId)
        // Pinned windows stay above everything that is not pinned.
        WindowService.raisePinnedWindows(displayId)
    }

    private fun moveToTopIfNeed(event: MotionEvent) {
        if (event.action == MotionEvent.ACTION_UP && !isTop) {
            moveToTop()
        }
    }

    fun updateTask(taskData: Bundle) {
        val packageName = taskData.getString("packageName")
        val iconBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            taskData.getParcelable("icon", Bitmap::class.java)
        } else {
            @Suppress("DEPRECATION")
            taskData.getParcelable("icon")
        }

        if (iconBitmap != null) {
            taskIcon = iconBitmap
        } else if (packageName != null) {
            val drawable = runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
            if (drawable is BitmapDrawable) {
                taskIcon = drawable.bitmap
            }
        }
        if (packageName != null) {
            taskLabel = runCatching {
                context.packageManager.getApplicationLabel(
                    context.packageManager.getApplicationInfo(packageName, 0)
                ).toString()
            }.getOrDefault(taskLabel)
        }
    }

    fun onTopDisplayChanged(topDisplayId: Int) {
        val wasTop = isTop
        isTop = (topDisplayId == displayId)
        if (!wasTop && isTop) {
            scheduleBringViewsToFront()
        }
    }

    /**
     * True minimize: the window becomes invisible and untouchable, but the VirtualDisplay,
     * the surface and the app process keep running at full size. Position is untouched, so
     * restoring puts the window back exactly where it was. Use [backgroundWindow] when the app
     * should stop drawing instead.
     */
    fun hideWindow() {
        if (isHidden || isDestroyed || !::composeView.isInitialized) return
        isHidden = true
        YAMFManagerProxy.setWindowState(displayId, WINDOW_STATE_MINIMIZED)
        params.alpha = 0f
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { windowManager.updateViewLayout(composeView, params) }
    }

    /**
     * Background minimize: parks the app task behind the display's home task, so the activity
     * stops drawing while its process and any media service keep running. Restoring brings the
     * same task back instead of relaunching it.
     */
    private fun backgroundWindow() {
        if (isDestroyed) return
        isBackgrounded = true
        YAMFManagerProxy.backgroundTask(displayId)
        hideWindow()
        YAMFManagerProxy.setWindowState(displayId, WINDOW_STATE_BACKGROUND)
    }

    fun showWindow() {
        if (!isHidden || isDestroyed || !::composeView.isInitialized) return
        if (isBackgrounded) {
            isBackgrounded = false
            YAMFManagerProxy.restoreTask(displayId)
            // The activity needs a moment to reach the front and draw. Revealing immediately
            // would flash the display's home task, which is on top while the app is parked.
            composeView.postDelayed({ revealWindow() }, 150)
            return
        }
        revealWindow()
    }

    private fun revealWindow() {
        if (!isHidden || isDestroyed) return
        isHidden = false
        YAMFManagerProxy.setWindowState(displayId, WINDOW_STATE_VISIBLE)
        // The phone may have rotated while this window was hidden; catch up before revealing it.
        rotate(currentPhoneRotation())
        // A window hidden in landscape can land half off the portrait screen.
        clampToScreen()
        params.alpha = 1f
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        runCatching { windowManager.updateViewLayout(composeView, params) }
    }

    /**
     * The phone flipped. Each window keeps its own size per orientation: remember what it had
     * in the orientation we are leaving, then restore what it had in the new one (or that
     * orientation's default the first time). The surface change resizes the VirtualDisplay,
     * so the app inside re-lays itself out.
     */
    fun rotate(rotation: Int) {
        if (isDestroyed) return
        val newOrientation = if (rotation == 1 || rotation == 3) 1 else 0
        // The default display reports a change for every configuration change, including the IME
        // opening for the sidebar search. Bail out before touching Small, otherwise the window
        // jumps back to full size every time the keyboard appears.
        if (newOrientation == orientation) {
            if (loggedRotation != rotation) {
                loggedRotation = rotation
                wlog("rotate[$displayId]: skip rotation=$rotation current=$orientation")
            }
            return
        }
        loggedRotation = rotation
        wlog("rotate[$displayId]: call rotation=$rotation current=$orientation")
        // Small is a zoom of the size the window had; leave it before swapping orientations so
        // the stored size is the normal one, not the shrunken one.
        if (smallMode) exitSmall()
        rememberSizeForOrientation()
        orientation = newOrientation
        refreshScreenSize()
        if (isCollapsed) {
            // A collapsed icon is not a window: keep it on its side of the new screen instead of
            // running the window size and landscape placement logic below.
            placeCollapsedIcon()
            wlog(
                "rotate[$displayId]: icon ->$newOrientation x=${params.x} y=${params.y} " +
                    "screen=${screenW}x$screenH"
            )
            return
        }
        val w = if (newOrientation == 1) {
            if (landscapeWidthDp > 0f) landscapeWidthDp else config.defaultWindowWidthLandscape.toFloat()
        } else {
            if (portraitWidthDp > 0f) portraitWidthDp else config.defaultWindowWidth.toFloat()
        }
        val h = if (newOrientation == 1) {
            if (landscapeHeightDp > 0f) landscapeHeightDp else config.defaultWindowHeightLandscape.toFloat()
        } else {
            if (portraitHeightDp > 0f) portraitHeightDp else config.defaultWindowHeight.toFloat()
        }
        val (clampedW, clampedH) = clampSizeToScreen(w, h)
        // Snap the Compose size before the new dp values land, so the view jumps from the old
        // shape to the new one instead of tweening through "old width + new height" frames.
        rotationSettling = true
        previewWidthDp = clampedW.dp
        previewHeightDp = clampedH.dp
        windowWidthDp = clampedW.dp
        windowHeightDp = clampedH.dp
        updateWindowLayoutSize()
        applyLandscapePlacement()
        // Clamp and resize against the target size, not the view that still holds the old
        // orientation's size. A window placed for the old orientation would sit half off the
        // screen until something else moved it.
        clampToScreen()
        runCatching { windowManager.updateViewLayout(composeView, params) }
        applyVirtualDisplaySize()
        wlog(
            "rotate[$displayId]: ->$newOrientation size=${clampedW.toInt()}x${clampedH.toInt()} " +
                "x=${params.x} y=${params.y} screen=${screenW}x$screenH"
        )

        // The surface catches up within a frame or two because the size animation snaps. This
        // job only lifts the settling guard and runs one last clamp with the real view size.
        sizeAnimationJob?.cancel()
        isAnimatingSize = true
        sizeAnimationJob = CoroutineScope(Dispatchers.Main).launch {
            delay(300)
            isAnimatingSize = false
            if (!isDestroyed) {
                rotationSettling = false
                clampToScreen()
                runCatching { windowManager.updateViewLayout(composeView, params) }
                // Safety net: the surface may have changed size while settling was on.
                applyVirtualDisplaySize()
            }
        }
    }

    /**
     * Landscape placement setting. Gravity stays CENTER, so params.x is an offset from the
     * middle of the screen. Portrait always returns to the centre.
     */
    private fun applyLandscapePlacement() {
        if (orientation != 1) {
            params.x = 0
            return
        }
        val placeRight = when (config.landscapeWindowPlacement) {
            1 -> false
            2 -> true
            3 -> config.sidebarPosition
            else -> {
                params.x = 0
                return
            }
        }
        val screen = if (screenW > 0) screenW else context.resources.displayMetrics.widthPixels
        val windowW = (previewWidthDp.value + 4f).dpToPx().toInt()
        val marginPx = config.landscapeEdgeMargin.dpToPx().toInt()
        val range = ((screen - windowW) / 2).coerceAtLeast(0)
        val offset = (range - marginPx).coerceAtLeast(0)
        params.x = if (placeRight) offset else -offset
    }

    private fun rememberSizeForOrientation() {
        if (isCollapsed || isMini) return
        if (orientation == 1) {
            landscapeWidthDp = previewWidthDp.value
            landscapeHeightDp = previewHeightDp.value
        } else {
            portraitWidthDp = previewWidthDp.value
            portraitHeightDp = previewHeightDp.value
        }
    }

    /** The collapsed icon is a 42dp box plus a 2dp border and 2dp padding on each side. */
    private val collapsedIconPx: Int get() = 46.dpToPx().toInt()

    /**
     * Range (centre-relative) that keeps the 46dp icon inside the screen. It cannot use
     * [horizontalRange]: that one measures the compose view, and when the icon is placed the
     * view is still the full window, which put the icon near the middle of the screen.
     */
    private fun iconRangeX(): Int {
        val screen = if (screenW > 0) screenW else context.resources.displayMetrics.widthPixels
        return ((screen - collapsedIconPx) / 2).coerceAtLeast(0)
    }

    private fun iconRangeY(): Int {
        val screen = if (screenH > 0) screenH else context.resources.displayMetrics.heightPixels
        return ((screen - collapsedIconPx) / 2).coerceAtLeast(0)
    }

    /**
     * Collapsed icon placement: the side and height the user last put it on, or, the first
     * time, the side the window was on. It never lands in the middle of the screen.
     */
    private fun placeCollapsedIcon() {
        val right = if (hasIconPosition) iconOnRight else params.x > 0
        val vertical = iconRangeY()
        params.x = if (right) iconRangeX() else -iconRangeX()
        params.y = (if (hasIconPosition) iconY else params.y).coerceIn(-vertical, vertical)
        iconOnRight = right
        iconY = params.y
        hasIconPosition = true
        runCatching { windowManager.updateViewLayout(composeView, params) }
    }

    /** Snaps the collapsed icon to the nearest screen side after a drag. */
    private fun snapCollapsedIcon() {
        val right = params.x > 0
        params.x = if (right) iconRangeX() else -iconRangeX()
        params.y = params.y.coerceIn(-iconRangeY(), iconRangeY())
        iconOnRight = right
        iconY = params.y
        hasIconPosition = true
        runCatching { windowManager.updateViewLayout(composeView, params) }
    }

    private fun rememberIconPosition() {
        iconOnRight = params.x > 0
        iconY = params.y
        hasIconPosition = true
    }

    /** Keep the whole window on screen; restore and rotation can leave it half off. */
    private fun clampToScreen(): Boolean {
        if (!::composeView.isInitialized) return false
        val hRange = horizontalRange()
        val vRange = verticalRange()
        val newX = params.x.coerceIn(-hRange, hRange)
        val newY = params.y.coerceIn(-vRange, vRange)
        val moved = newX != params.x || newY != params.y
        if (moved) {
            wlog(
                "clampToScreen[$displayId]: (${params.x},${params.y})->($newX,$newY) " +
                    "range=${hRange}x$vRange size=${rangeWidthPx()}x${rangeHeightPx()} " +
                    "screen=${screenW}x$screenH settling=$rotationSettling"
            )
        }
        params.x = newX
        params.y = newY
        if (isCollapsed) rememberIconPosition()
        return moved
    }

    /**
     * Largest content size (dp) that still fits on the current screen. The title bar sits on
     * top of this height, so a landscape window sized in portrait can be taller than the
     * landscape screen if it is not clamped.
     */
    @Suppress("DEPRECATION")
    private fun clampSizeToScreen(widthDp: Float, heightDp: Float): Pair<Float, Float> {
        val density = context.resources.displayMetrics.density
        // The Display size follows the rotation immediately; the app's own resources can still
        // report the old orientation while rotate() is running.
        val size = Point()
        val display = (context.getSystemService(DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        display?.getSize(size)
        val widthPx = if (size.x > 0) size.x else context.resources.displayMetrics.widthPixels
        val heightPx = if (size.y > 0) size.y else context.resources.displayMetrics.heightPixels
        val maxWidth = (widthPx / density - 8f).coerceAtLeast(120f)
        val maxHeight = (heightPx / density - TITLE_BAR_HEIGHT_DP - 12f)
            .coerceAtLeast(160f)
        return widthDp.coerceAtMost(maxWidth) to heightDp.coerceAtMost(maxHeight)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (!isMini && !isCollapsed) {
            newDpi = dpiFor(width, height)
            YAMFManagerProxy.resizeVirtualDisplay(displayId, width, height, newDpi)
            surface.setDefaultBufferSize(width, height)
            halfWidth = width % 2
            halfHeight = height % 2
        } else {
            newDpi = dpiFor(width * 2 + halfWidth, height * 2 + halfHeight)
            YAMFManagerProxy.resizeVirtualDisplay(displayId, width * 2 + halfWidth, height * 2 + halfHeight, newDpi)
            surface.setDefaultBufferSize(width * 2 + halfWidth, height * 2 + halfHeight)
        }
        windowSurface?.release()
        windowSurface = Surface(surface)
        YAMFManagerProxy.setWindowSurface(displayId, windowSurface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (isResizingLayout || isAnimatingSize || rotationSettling || isCollapsed || isMini) return
        if (isResize) {
            newDpi = dpiFor(width, height)
            YAMFManagerProxy.resizeVirtualDisplay(displayId, width, height, newDpi)
            surface.setDefaultBufferSize(width, height)
            halfWidth = width % 2
            halfHeight = height % 2
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (isReordering) {
            savedSurfaceTexture = surface
            return false
        }
        YAMFManagerProxy.setWindowSurface(displayId, null)
        windowSurface?.release()
        windowSurface = null
        savedSurfaceTexture = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    private fun calculateScreenInches(width: Int, height: Int): Float {
        val x = (width / context.resources.displayMetrics.xdpi).pow(2)
        val y = (height / context.resources.displayMetrics.ydpi).pow(2)
        return sqrt(x + y)
    }

    private fun calculateDpi(width: Int, height: Int, screenSizeInInches: Float): Int {
        val widthSqr = width.toFloat().pow(2)
        val heightSqr = height.toFloat().pow(2)
        val diagonalPixels = sqrt(widthSqr + heightSqr)
        return floor(diagonalPixels / screenSizeInInches).toInt()
    }

    fun forwardMotionEvent(event: MotionEvent) {
        if (!isSuperShown) {
            val eventCopy = MotionEvent.obtain(event)
            if (!injectionChannel.trySend(eventCopy).isSuccess) {
                eventCopy.recycle()
            }
        }
    }

    inner class SurfaceOnTouchListener : View.OnTouchListener {
        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (isMini) {
                handleBarTouch(event)
                moveToTopIfNeed(event)
                return true
            }
            forwardMotionEvent(event)
            moveToTopIfNeed(event)
            return true
        }
    }

    inner class SurfaceOnGenericMotionListener : View.OnGenericMotionListener {
        override fun onGenericMotion(v: View, event: MotionEvent): Boolean {
            if (isMini) return true
            forwardMotionEvent(event)
            return true
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        YAMFManagerProxy.setWindowSurface(displayId, holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (isResizingLayout || isAnimatingSize || rotationSettling || isCollapsed || isMini) return
        newDpi = dpiFor(width, height)
        YAMFManagerProxy.resizeVirtualDisplay(displayId, width, height, newDpi)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (isReordering) return
        YAMFManagerProxy.setWindowSurface(displayId, null)
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var dragStartX = 0
    private var dragStartY = 0
    private var downRawX = 0f
    private var downRawY = 0f
    private var isDraggingBar = false
    /** Screen size sampled once per drag; the corner test must not query the display per move. */
    private val dragScreen = Point()
    /** True when this gesture started on the three-dot button, not the rest of the bar. */
    private var menuGesture = false
    private var xAnimation: FlingAnimation? = null
    private var yAnimation: FlingAnimation? = null
    private var velocityTracker: VelocityTracker? = null

    /** Drag and fling from the title bar. The bar's own buttons handle taps. */
    private fun handleBarTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                xAnimation?.cancel()
                yAnimation?.cancel()
                // A rotation that landed while the process was asleep must not leave the window
                // in the old orientation; the first touch is the cheapest place to notice it.
                rotate(currentPhoneRotation())
                dragStartX = params.x
                dragStartY = params.y
                downRawX = event.rawX
                downRawY = event.rawY
                isDraggingBar = false
                clearSnapArm()
                val screen = screenSize()
                dragScreen.set(screen.x, screen.y)
                screenW = screen.x
                screenH = screen.y
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()?.apply {
                    addScreenEvent(event)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!isDraggingBar && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
                    isDraggingBar = true
                }
                if (isDraggingBar) {
                    params.x = (dragStartX + dx).toInt().coerceIn(-horizontalRange(), horizontalRange())
                    params.y = (dragStartY + dy).toInt().coerceIn(-verticalRange(), verticalRange())
                    runCatching { windowManager.updateViewLayout(composeView, params) }
                    if (isCollapsed) rememberIconPosition()
                    updateSnapArm(event)
                }
                velocityTracker?.addScreenEvent(event)
            }
            MotionEvent.ACTION_UP -> {
                val tracker = velocityTracker
                velocityTracker = null
                if (isDraggingBar) {
                    isDraggingBar = false
                    val corner = snapCorner
                    clearSnapArm()
                    if (corner != WindowGeometry.CORNER_NONE) {
                        // Only the expanded window shrinks: a collapsed icon or a mini window
                        // dropped in a corner keeps its size and just stays there.
                        pendingCorner = corner
                        snapToCorner(corner)
                        enterSmall()
                    } else if (isCollapsed) {
                        // The icon lives on a screen side, never in the middle.
                        snapCollapsedIcon()
                    } else if (tracker != null && event.source != InputDevice.SOURCE_MOUSE) {
                        tracker.addScreenEvent(event)
                        tracker.computeCurrentVelocity(1000)
                        startFling(tracker.xVelocity, tracker.yVelocity)
                    }
                } else {
                    // Double tap on the expanded title bar closes the window. A tap that
                    // changes state (expand, leave Small, restore) resets the timer, so a quick
                    // second tap cannot close a window the first tap just restored.
                    val now = System.currentTimeMillis()
                    if (!isCollapsed && !isMini && now - lastClickTime < DOUBLE_CLICK_TIME_DELTA) {
                        lastClickTime = 0L
                        performClose()
                    } else {
                        lastClickTime = now
                        when {
                            isCollapsed -> {
                                isCollapsed = false
                                // The collapsed icon is its own handle: dragging it must not
                                // relocate the app window, so un-collapsing returns to the
                                // offset the window had before it was collapsed.
                                params.x = collapsedWindowX
                                params.y = collapsedWindowY
                                updateWindowLayoutSize()
                                runCatching { windowManager.updateViewLayout(composeView, params) }
                                // The window grows over ~220ms; clamp once it has its real size
                                // so a rotation while collapsed cannot leave it half off.
                                composeView.postDelayed({
                                    if (!isCollapsed && !isDestroyed) {
                                        clampToScreen()
                                        runCatching {
                                            windowManager.updateViewLayout(composeView, params)
                                        }
                                    }
                                }, 260)
                                lastClickTime = 0L
                            }
                            smallMode -> {
                                exitSmall()
                                lastClickTime = 0L
                            }
                            isMini -> {
                                restoreMini()
                                lastClickTime = 0L
                            }
                        }
                    }
                }
                tracker?.recycle()
            }
            MotionEvent.ACTION_CANCEL -> {
                isDraggingBar = false
                clearSnapArm()
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
    }

    private fun VelocityTracker.addScreenEvent(event: MotionEvent) {
        val copy = MotionEvent.obtain(event)
        copy.setLocation(event.rawX, event.rawY)
        addMovement(copy)
        copy.recycle()
    }

    /**
     * Screen size in px, cached when the window is created, when the phone rotates and when a
     * drag starts. The app's own resources lag behind a rotation, and clamping against the old
     * screen left a window half off the new one until the next drag.
     */
    private var screenW = 0
    private var screenH = 0

    private fun refreshScreenSize() {
        val size = screenSize()
        screenW = size.x
        screenH = size.y
    }

    /**
     * Size the clamp has to respect. While a rotation is settling the view still holds the old
     * orientation's size, so use the size the window is about to have; otherwise a clamp (or a
     * drag) in that window would judge the window by a shape it no longer has.
     */
    private fun rangeWidthPx(): Int = when {
        rotationSettling && !isCollapsed && !isMini -> computeTargetWindowWidthPx()
        ::composeView.isInitialized -> composeView.width
        else -> 0
    }

    private fun rangeHeightPx(): Int = when {
        rotationSettling && !isCollapsed && !isMini -> targetWindowHeightPx()
        ::composeView.isInitialized -> composeView.height
        else -> 0
    }

    /** Title bar plus the 2dp border and 2dp padding around the window card. */
    private fun targetWindowHeightPx(): Int =
        (previewHeightDp.value + TITLE_BAR_HEIGHT_DP + 4f).dpToPx().toInt()

    /**
     * Window gravity is CENTER, so params.x/y are offsets from the middle of the screen.
     * These are the offsets that keep the whole window on screen; without them a drag can
     * push the title bar off the top edge and there is no way to grab it again.
     */
    private fun horizontalRange(): Int {
        val screen = if (screenW > 0) screenW else context.resources.displayMetrics.widthPixels
        return ((screen - rangeWidthPx()) / 2).coerceAtLeast(0)
    }

    private fun verticalRange(): Int {
        val screen = if (screenH > 0) screenH else context.resources.displayMetrics.heightPixels
        return ((screen - rangeHeightPx()) / 2).coerceAtLeast(0)
    }

    private fun startFling(velocityX: Float, velocityY: Float) {
        val minVelocity = ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat()
        if (kotlin.math.abs(velocityX) > minVelocity) {
            runCatching {
                xAnimation = flingAnimationOf({
                    params.x = it.toInt()
                    runCatching { windowManager.updateViewLayout(composeView, params) }
                    if (isCollapsed) rememberIconPosition()
                }, {
                    params.x.toFloat()
                })
                    .setStartVelocity(velocityX)
                    .setMinValue(-horizontalRange().toFloat())
                    .setMaxValue(horizontalRange().toFloat())
                xAnimation?.start()
            }
        }
        if (kotlin.math.abs(velocityY) > minVelocity) {
            runCatching {
                yAnimation = flingAnimationOf({
                    params.y = it.toInt()
                    runCatching { windowManager.updateViewLayout(composeView, params) }
                    if (isCollapsed) rememberIconPosition()
                }, {
                    params.y.toFloat()
                })
                    .setStartVelocity(velocityY)
                    .setMinValue(-verticalRange().toFloat())
                    .setMaxValue(verticalRange().toFloat())
                yAnimation?.start()
            }
        }
    }
}