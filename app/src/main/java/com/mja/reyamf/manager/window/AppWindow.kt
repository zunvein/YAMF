package com.mja.reyamf.manager.window

import android.annotation.SuppressLint
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Context.DISPLAY_SERVICE
import android.content.Context.WINDOW_SERVICE
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.provider.MediaStore
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.PathInterpolator
import androidx.annotation.RequiresApi
import androidx.appcompat.view.ContextThemeWrapper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.dp
import androidx.dynamicanimation.animation.FlingAnimation
import androidx.dynamicanimation.animation.flingAnimationOf
import com.mja.reyamf.R
import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.Config
import com.mja.reyamf.common.model.WindowOrientation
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



        // Window states reported to system_server for the sidebar badge.
        const val WINDOW_STATE_VISIBLE = 0
        const val WINDOW_STATE_MINIMIZED = 1
        const val WINDOW_STATE_BACKGROUND = 2
        /** Collapsed to its icon: on screen, but only as a handle. */
        const val WINDOW_STATE_COLLAPSED = 3
        private const val MIN_DPI = 96
        /** Two raises inside this window collapse into one: a burst of re-adds is what broke. */
        private const val RAISE_DEBOUNCE_MS = 300L
        /** A re-add that has not been laid out by now never will be. */
        private const val REORDER_VERIFY_MS = 200L

        /** Content width of the collapsed icon (the 42dp box inside the 46dp window). */
        private const val COLLAPSED_ICON_CONTENT_DP = 42f
        /** Chrome around the app area: title bar 34dp + bottom strip 12dp + border 4dp. */
        private const val CARD_CHROME_HEIGHT_DP = 50f
        /** Card -> icon crossfade after the morph, and how long the card keeps its size. */
        private const val COLLAPSE_SETTLE_MS = 160L
        /** Minimize and restore fade the window where it is; the app surface follows. */
        private const val MINIMIZE_FADE_MS = 160L
        /** Collapse / expand / close tween is 200ms; leave it alone for longer than that. */
        private const val RAISE_QUIET_MS = 400L

        /** Square at each screen corner (dp) where a dropped window turns Small. */
        private const val CORNER_ZONE_DP = 72f
        /** A stored window size below these is a broken state, not a user choice. */
        private const val MIN_WINDOW_WIDTH_DP = 120f
        private const val MIN_WINDOW_HEIGHT_DP = 160f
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
    /** Action the armed corner runs on release, resolved from the per-corner config. */
    private var snapAction by mutableIntStateOf(WindowGeometry.ACTION_SMALL)
    /** Corner to return to once the Small shrink animation has finished. */
    private var pendingCorner = WindowGeometry.CORNER_NONE
    /** Pinned windows stay above the other windows until they are unpinned. */
    var isPinned by mutableStateOf(false)
    /** Window offset saved on collapse; the icon drags freely, un-collapsing returns here. */
    private var collapsedWindowX = 0
    private var collapsedWindowY = 0
    /** Orientation the window was collapsed in; a mismatch means the phone rotated meanwhile. */
    private var collapsedOrientation = 0
    /** Last place the user put the collapsed icon: a screen side plus a vertical offset. */
    private var hasIconPosition = false
    private var iconOnRight = false
    private var iconY = 0
    private var isClosing by mutableStateOf(false)
    /** True while the collapse morph runs and while its card→icon crossfade settles. */
    private var isCollapsing by mutableStateOf(false)
    /** Opacity of the card; 0 once it has landed on the icon, so the icon is not covered. */
    private var cardAlpha by mutableFloatStateOf(1f)
    /** Animates the card into the icon and back; the window rect stays fixed meanwhile. */
    private var collapseAnimation: ValueAnimator? = null
    /** Bumped on every cancel so an interrupted morph never lands. */
    private var collapseToken = 0
    /** Animates params.alpha, the only alpha that also reaches the app's surface layer. */
    private var alphaAnimation: ValueAnimator? = null
    /** Bumped on every cancel so an interrupted fade's continuation never runs. */
    private var alphaAnimationToken = 0

    private var taskIcon by mutableStateOf<Bitmap?>(null)
    private var taskLabel by mutableStateOf("")

    /** Package this window runs, so the dock can find and close it by name. */
    var packageName: String? = null
        private set
    private var windowWidthDp by mutableStateOf(config.defaultWindowWidth.dp)
    private var windowHeightDp by mutableStateOf(config.defaultWindowHeight.dp)
    private var previewWidthDp by mutableStateOf(config.defaultWindowWidth.dp)
    private var previewHeightDp by mutableStateOf(config.defaultWindowHeight.dp)
    private var isResizingLayout = false
    private var orientation by mutableIntStateOf(0)
    /**
     * 0 = follow the phone, 1 = landscape, 2 = portrait. Set from the app's declared
     * screenOrientation when the window is created and by the Rotate menu item; a locked shape
     * survives a phone rotation.
     */
    private var orientationLock by mutableIntStateOf(WindowOrientation.AUTO)
    /** True when the launched activity declared a fixed orientation; Rotate would fight it. */
    private var appOrientationFixed = false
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

    /** The SurfaceTexture [windowSurface] wraps; the VirtualDisplay is bound to exactly this one. */
    private var windowSurfaceTexture: SurfaceTexture? = null
    private var savedSurfaceTexture: SurfaceTexture? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var windowRecomposer: Recomposer? = null
    private var recomposeJob: Job? = null
    private var lastRaiseAt = 0L

    /**
     * Last time the window changed state in a way that runs an animation (collapse, expand,
     * close, Small). Raising re-adds the view, which detaches the ComposeView and freezes
     * whatever animation is running, so a raise is not allowed to interrupt one.
     */
    private var lastStateChangeAt = 0L

    /** Window re-adds go through the queue, never through the touch dispatch that asked for one. */
    private val mainHandler = Handler(Looper.getMainLooper())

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
            // The module log is the only channel on this ROM; without this the failure is
            // invisible and the window object keeps running with no view attached.
            wlog("init[$displayId]: FAILED ${e.message}")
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
        val phoneLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
        orientationLock = configBundle.getInt("orientationLock", WindowOrientation.AUTO)
        appOrientationFixed = configBundle.getBoolean("appOrientationFixed", false)
        orientation = WindowOrientation.shapeFor(orientationLock, phoneLandscape)
        refreshScreenSize()
        // The vertical offset is a preference per phone orientation, not per window shape: a
        // landscape window on a portrait phone still sits where portrait windows sit.
        params.y = if (phoneLandscape) config.landscapeY else config.portraitY

        params.apply {
            // Overlay windows must not be re-fitted when the system bars change: pulling the
            // notification shade down changed the insets and the window visibly stretched.
            // The edge pill already opts out; the window needs the same.
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            // Gravity stays CENTER; landscape placement below sets params.x as an offset.
            gravity = Gravity.CENTER
            x = 0
            y = 0
        }

        // The manager already picked and fitted this size when it created the VirtualDisplay.
        // Recomputing it here would let the two disagree for one layout pass, and an app that
        // caches its DisplayMetrics at boot (React Native) would stay at the wrong scale.
        val bundleW = configBundle.getInt("width", 0)
        val bundleH = configBundle.getInt("height", 0)
        val density = context.resources.displayMetrics.density
        val (defaultW, defaultH) = if (bundleW > 0 && bundleH > 0) {
            clampSizeToScreen(bundleW / density, bundleH / density)
        } else {
            val wantedW = if (orientation == 1) config.defaultWindowWidthLandscape else config.defaultWindowWidth
            val wantedH = if (orientation == 1) config.defaultWindowHeightLandscape else config.defaultWindowHeight
            // A landscape default (or a size remembered from the other orientation) can be
            // taller than the screen it opens on; never create a window that does not fit.
            clampSizeToScreen(wantedW.toFloat(), wantedH.toFloat())
        }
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
                        isCollapsing = isCollapsing,
                        cardAlpha = cardAlpha,
                        taskIcon = taskIcon,
                        taskLabel = taskLabel,
                        windowWidthDp = previewWidthDp,
                        windowHeightDp = previewHeightDp,
                        cornerRadiusDp = config.windowRoundedCorner.dp,
                        showTitleLabel = !config.hideTitleLabel,
                        isSnapArmed = snapArmed,
                        snapAction = snapAction,
                        isPinned = isPinned,
                        canRotate = !appOrientationFixed,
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
                        onRotate = {
                            rotateShape()
                        },
                        onScreenshot = {
                            captureScreenshot()
                        },
                        onFullscreen = {
                            YAMFManagerProxy.moveToFullscreen(displayId)
                            performClose()
                        },
                        onCollapse = {
                            collapse()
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
        wlog("attach[$displayId]: added w=${params.width} h=${params.height}")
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
            }
        }
    }

    fun performClose() {
        if (isClosing || isDestroyed) return
        lastStateChangeAt = SystemClock.uptimeMillis()
        // A running collapse/minimize animation must not resize or hide the window after this.
        cancelWindowFade()
        cancelCollapseAnimation()
        sizeAnimationJob?.cancel()
        sizeAnimationJob = null
        val durationMs = animDurationMs()
        if (durationMs <= 0L) {
            onDestroy()
            return
        }
        isClosing = true
        // Fade the window itself: a View/Compose alpha does not reach the app's SurfaceView
        // layer, so the chrome faded while the app content stayed fully visible until the
        // window was removed. params.alpha fades both.
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        fadeWindow(0f, durationMs) { onDestroy() }
    }

    /**
     * Fades the whole window by animating params.alpha. A Compose or View alpha does not reach
     * the SurfaceView's own layer, so fading the view left the app's content fully visible until
     * the composable was disposed — the collapse looked like the window kept its content and then
     * vanished in one frame. Window alpha is inherited by the surface's child layer (that is why
     * [hideWindow] really hides the app), so this is the only knob that fades chrome and app
     * together.
     */
    private fun fadeWindow(to: Float, durationMs: Long, onEnd: (() -> Unit)? = null) {
        cancelWindowFade()
        val token = alphaAnimationToken
        if (isDestroyed || !::composeView.isInitialized ||
            durationMs <= 0L || config.animationSpeed <= 0f
        ) {
            applyWindowAlpha(to)
            onEnd?.invoke()
            return
        }
        val animator = ValueAnimator.ofFloat(params.alpha, to).apply {
            duration = durationMs
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { applyWindowAlpha(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    // A cancelled fade must not run its continuation: it would shrink a window
                    // the user has already expanded again, or hide a restored one.
                    if (token != alphaAnimationToken) return
                    alphaAnimation = null
                    applyWindowAlpha(to)
                    onEnd?.invoke()
                }
            })
        }
        alphaAnimation = animator
        animator.start()
    }

    private fun cancelWindowFade() {
        alphaAnimationToken++
        alphaAnimation?.cancel()
        alphaAnimation = null
    }

    private fun cancelCollapseAnimation() {
        collapseToken++
        collapseAnimation?.cancel()
        collapseAnimation = null
    }

    private fun applyWindowAlpha(alpha: Float) {
        if (isDestroyed || !::composeView.isInitialized) return
        params.alpha = alpha.coerceIn(0f, 1f)
        runCatching { windowManager.updateViewLayout(composeView, params) }
    }

    fun onDestroy() {
        if (isDestroyed) return
        isDestroyed = true
        Log.d(TAG, "onDestroy: displayId=$displayId")
        // Remove the overlay first: a window that survives a failed close stays on screen
        // invisible but still touchable, so it swallows every tap over its area.
        runCatching { windowManager.removeViewImmediate(composeView) }
        WindowService.noteWindowShown(displayId)
        runCatching {
            sizeAnimationJob?.cancel()
            sizeAnimationJob = null
            cancelWindowFade()
            cancelCollapseAnimation()
            xAnimation?.cancel()
            yAnimation?.cancel()
            velocityTracker?.recycle()
            velocityTracker = null
            injectionJob?.cancel()
            injectionChannel.close()
            context.unregisterReceiver(broadcastReceiver)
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
        }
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
        // DisplayManagerService throws on a non-positive size, and that throw happens on the
        // system_server main thread. A zero frame must never leave this process.
        if (wPx <= 0 || hPx <= 0 || dpi <= 0) {
            wlog("vd[$displayId]: skip resize ${wPx}x${hPx}@$dpi")
            return
        }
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
        lastStateChangeAt = SystemClock.uptimeMillis()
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

    /** Physical display size (nav bar and cutout included); corners are tested against this. */
    @Suppress("DEPRECATION")
    private fun realScreenSize(): Point {
        val size = Point()
        (context.getSystemService(DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(size)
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
            // The finger moves in full-screen coordinates while the window is clamped to the
            // app area. Testing against the app area made the bottom and right zones start
            // 155 px early (nav bar + cutout), which is the "corner fires too soon" report.
            WindowGeometry.cornerTarget(
                event.rawX, event.rawY, dragRealScreen.x, dragRealScreen.y, (CORNER_ZONE_DP.dpToPx()).toInt()
            )
        }
        if (corner != WindowGeometry.CORNER_NONE && !snapArmed) vibratePhone(context)
        if (corner != WindowGeometry.CORNER_NONE) {
            snapAction = WindowGeometry.cornerAction(cornerActionFor(corner), corner)
        }
        snapArmed = corner != WindowGeometry.CORNER_NONE
        snapCorner = corner
    }

    private fun cornerActionFor(corner: Int): Int = when (corner) {
        WindowGeometry.CORNER_TOP_LEFT -> config.cornerTopLeftAction
        WindowGeometry.CORNER_TOP_RIGHT -> config.cornerTopRightAction
        WindowGeometry.CORNER_BOTTOM_LEFT -> config.cornerBottomLeftAction
        WindowGeometry.CORNER_BOTTOM_RIGHT -> config.cornerBottomRightAction
        else -> WindowGeometry.ACTION_DEFAULT
    }

    private fun clearSnapArm() {
        snapArmed = false
        snapCorner = WindowGeometry.CORNER_NONE
    }

    /**
     * A corner drop that hides the window is a command, not a new home for it. Put the params
     * back where the drag started so the pill or the collapsed icon brings the window back to
     * its old spot instead of the corner the drag only passed through.
     */
    private fun restorePreDragPosition() {
        if (params.x == dragStartX && params.y == dragStartY) return
        params.x = dragStartX
        params.y = dragStartY
        runCatching { windowManager.updateViewLayout(composeView, params) }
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

    /**
     * Raises the window above the other overlays. Z-order is add order, so this is a re-add.
     *
     * A re-add is the only thing on this ROM that has ever produced the invisible window: a window
     * WindowManager keeps with the right attrs but never lays out again (`mRelayoutCalled=false`,
     * `mHasSurface=false`), so it draws nothing and still eats every tap over its area. Three rules
     * keep that from happening again: never run it inside the touch dispatch that asked for it,
     * never run two of them back to back, and verify every attempt — an attempt that produced no
     * traversal is dropped instead of being left on screen.
     */
    private fun bringViewsToFront() {
        if (isDestroyed || !::composeView.isInitialized) return
        val now = SystemClock.uptimeMillis()
        if (!canRaiseNow(now)) return
        lastRaiseAt = now
        Choreographer.getInstance().postFrameCallback {
            if (!isDestroyed) reorderWindow(attempt = 1)
        }
    }

    /**
     * A raise re-adds the view, which detaches the ComposeView and freezes any tween that is
     * running, so it is not allowed while the window is animating or just about to.
     */
    private fun canRaiseNow(now: Long = SystemClock.uptimeMillis()): Boolean =
        !isClosing && !isAnimatingSize && !isCollapsing &&
            now - lastStateChangeAt >= RAISE_QUIET_MS &&
            now - lastRaiseAt >= RAISE_DEBOUNCE_MS

    private fun reorderWindow(attempt: Int) {
        if (isDestroyed || !::composeView.isInitialized) return
        isReordering = true
        try {
            // Never gate the remove on isAttachedToWindow. A view whose teardown was interrupted
            // is detached but still registered in WindowManagerGlobal; the old guard skipped the
            // remove, every addView after that threw "has already been added", and the window
            // could never be shown again for the rest of the process' life.
            runCatching { windowManager.removeViewImmediate(composeView) }
            val added = runCatching { windowManager.addView(composeView, params) }
            if (added.isFailure) {
                wlog("front[$displayId]: add failed try=$attempt ${added.exceptionOrNull()?.message}")
                runCatching { windowManager.removeViewImmediate(composeView) }
                runCatching { windowManager.addView(composeView, params) }
                    .onFailure { wlog("front[$displayId]: add failed twice ${it.message}") }
            }
            val textureView = surfaceView as? TextureView
            val preserved = savedSurfaceTexture
            if (textureView != null && preserved != null && textureView.surfaceTexture == null) {
                runCatching { textureView.setSurfaceTexture(preserved) }
                savedSurfaceTexture = null
            }
        } finally {
            isReordering = false
        }
        runCatching { SidebarService.bringToFront() }
        // isAttachedToWindow is set by the first traversal of the new ViewRootImpl, so it is the
        // exact probe for "this window will never draw".
        mainHandler.postDelayed({
            if (isDestroyed) return@postDelayed
            if (composeView.isAttachedToWindow) {
                wlog("front[$displayId]: raised try=$attempt")
            } else {
                wlog("front[$displayId]: no traversal try=$attempt, dropping it")
                runCatching { windowManager.removeViewImmediate(composeView) }
                if (attempt < 2) {
                    reorderWindow(attempt + 1)
                } else {
                    wlog("front[$displayId]: DEAD after two re-adds")
                }
            }
        }, REORDER_VERIFY_MS)
    }

    /**
     * Collapse to the floating icon. The card is not hidden and swapped: it shrinks and flies to
     * the icon's spot, its app surface shrinking with it, and only when it has landed does the
     * content crossfade to the icon.
     *
     * The window rect is pinned for the whole morph. Resizing the window on every frame makes
     * WindowManager reallocate its buffer on every frame, and that is the stutter this used to
     * have; the position-only update below is the same call a title-bar drag already makes.
     */
    private fun collapse(
        restoreX: Int = params.x,
        restoreY: Int = params.y,
        source: String = "menu"
    ) {
        if (isCollapsed || isCollapsing || isClosing || isDestroyed) return
        if (!::composeView.isInitialized) return
        lastStateChangeAt = SystemClock.uptimeMillis()
        collapsedWindowX = restoreX
        collapsedWindowY = restoreY
        collapsedOrientation = orientation
        val startX = params.x
        val startY = params.y
        val startW = previewWidthDp.value
        val startH = previewHeightDp.value
        val (endX, endY) = collapsedIconSpot()
        wlog(
            "collapse[$displayId]: $source x=$startX y=$startY -> $endX,$endY " +
                "size=${startW.toInt()}x${startH.toInt()} anim=${animDurationMs()}"
        )
        isCollapsing = true
        // A size animation owns the window: the surface callbacks must not resize the virtual
        // display on every frame, and the layout listener must not clamp mid-flight.
        isResizingLayout = true
        isAnimatingSize = true
        cardAlpha = 1f
        // The window is bigger than the card while it shrinks; a tap on the empty part must
        // go through, not be eaten by the window.
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        pinWindowRect(startW, startH, composeView.height)
        cancelCollapseAnimation()
        val token = collapseToken
        val durationMs = animDurationMs()
        if (durationMs <= 0L) {
            finishCollapse(endX, endY)
            return
        }
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            // Emphasized decelerate: leaves immediately, lands softly on the icon.
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                if (isDestroyed || !::composeView.isInitialized) return@addUpdateListener
                val p = it.animatedValue as Float
                cardAlpha = if (p <= 0.7f) 1f else (1f - (p - 0.7f) / 0.3f).coerceIn(0f, 1f)
                previewWidthDp = (startW + (COLLAPSED_ICON_CONTENT_DP - startW) * p).dp
                previewHeightDp = (startH * (1f - p)).dp
                params.x = (startX + (endX - startX) * p).roundToInt()
                params.y = (startY + (endY - startY) * p).roundToInt()
                runCatching { windowManager.updateViewLayout(composeView, params) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (token != collapseToken) return
                    collapseAnimation = null
                    finishCollapse(endX, endY)
                }
            })
        }
        collapseAnimation = animator
        animator.start()
    }

    /**
     * Fixes the window to the card's current rect for a morph. The card inside it shrinks or
     * grows; the window itself must not change size until the morph lands, or every frame pays
     * for a new window buffer.
     */
    private fun pinWindowRect(contentWidthDp: Float, contentHeightDp: Float, exactHeightPx: Int = 0) {
        params.width = (contentWidthDp + 4f).dpToPx().toInt()
        params.height = if (exactHeightPx > 0) exactHeightPx
        else (contentHeightDp + CARD_CHROME_HEIGHT_DP).dpToPx().toInt()
        runCatching { windowManager.updateViewLayout(composeView, params) }
    }

    /** Animation length from the setting; 0 disables animations. */
    private fun animDurationMs(): Long =
        if (config.animationSpeed <= 0f) 0L
        else config.animationSpeed.coerceIn(100f, 600f).toLong()

    /** Lands the morph on the icon: swap the content, keep the spot, then let go. */
    private fun finishCollapse(endX: Int, endY: Int) {
        if (isDestroyed) return
        cardAlpha = 0f
        params.x = endX
        params.y = endY
        // Back to wrapping: the window is now exactly the icon, and it must be tappable.
        params.width = WindowManager.LayoutParams.WRAP_CONTENT
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        isCollapsed = true
        YAMFManagerProxy.setWindowState(displayId, WINDOW_STATE_COLLAPSED)
        // Use the spot the morph landed on. Recomputing it here would measure the icon-sized
        // view instead of the card it started from and could snap the icon elsewhere.
        iconOnRight = endX > 0
        iconY = endY
        hasIconPosition = true
        wlog("icon[$displayId]: x=$endX y=$endY right=${endX > 0}")
        runCatching { windowManager.updateViewLayout(composeView, params) }
        // isCollapsed already gates the surface callbacks; the size flags can go now.
        isResizingLayout = false
        isAnimatingSize = false
        mainHandler.postDelayed({ isCollapsing = false }, COLLAPSE_SETTLE_MS)
    }

    /**
     * Brings a collapsed window back to its expanded form. Shared by the icon tap and the dock,
     * which is the only way back for a window whose floating icon is covered by another one.
     */
    fun expandFromCollapsed() {
        if (!isCollapsed || isCollapsing || isDestroyed) return
        // A collapse morph may still be settling when the icon is tapped again; its continuation
        // must not shrink the window back down after this expand.
        cancelWindowFade()
        cancelCollapseAnimation()
        // The icon skips the orientation size swap on purpose, so a phone that rotated while
        // collapsed leaves the window with the old shape and the virtual display with the old
        // size.
        val rotatedWhileCollapsed = orientation != collapsedOrientation
        wlog(
            "expand[$displayId]: rotated=$rotatedWhileCollapsed " +
                "hidden=$isHidden x=${params.x} y=${params.y}"
        )
        isCollapsed = false
        lastStateChangeAt = SystemClock.uptimeMillis()
        YAMFManagerProxy.setWindowState(displayId, WINDOW_STATE_VISIBLE)
        // A window left mid-close or hidden must come back visible and touchable. Without this
        // the expanded window can sit invisible while still eating taps.
        isClosing = false
        params.alpha = 1f
        if (rotatedWhileCollapsed) {
            // A real orientation change is a hard cut: the stored size for this orientation is
            // not the size this morph would start from.
            previewWidthDp = windowWidthDp
            previewHeightDp = windowHeightDp
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            isCollapsing = false
            applyOrientationSize(place = true)
            return
        }
        if (smallMode) {
            // Small keeps the dp viewport it had; grow back in place without the morph.
            previewWidthDp = windowWidthDp
            previewHeightDp = windowHeightDp
            params.x = collapsedWindowX
            params.y = collapsedWindowY
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            updateWindowLayoutSize()
            runCatching { windowManager.updateViewLayout(composeView, params) }
            isCollapsing = false
            composeView.postDelayed({
                if (!isCollapsed && !isDestroyed) {
                    clampToScreen()
                    runCatching { windowManager.updateViewLayout(composeView, params) }
                }
            }, 260)
            return
        }
        // Same orientation: the card grows out of the icon and flies back to where the window
        // was. This is the reverse of the collapse morph, so opening and closing match.
        val startX = params.x
        val startY = params.y
        val endX = collapsedWindowX
        val endY = collapsedWindowY
        val endW = windowWidthDp.value
        val endH = windowHeightDp.value
        isCollapsing = true
        isResizingLayout = true
        isAnimatingSize = true
        cardAlpha = 0f
        previewWidthDp = COLLAPSED_ICON_CONTENT_DP.dp
        previewHeightDp = 0.dp
        // The window is bigger than the card while it grows; taps must go through meanwhile.
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        // The window is pinned to the size the card will have: one resize now, none per frame.
        pinWindowRect(endW, endH)
        val token = collapseToken
        val durationMs = animDurationMs()
        if (durationMs <= 0L) {
            finishExpand(endX, endY, endW, endH)
            return
        }
        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
            addUpdateListener {
                if (isDestroyed || !::composeView.isInitialized) return@addUpdateListener
                val p = it.animatedValue as Float
                cardAlpha = (p / 0.3f).coerceIn(0f, 1f)
                previewWidthDp =
                    (COLLAPSED_ICON_CONTENT_DP + (endW - COLLAPSED_ICON_CONTENT_DP) * p).dp
                previewHeightDp = (endH * p).dp
                params.x = (startX + (endX - startX) * p).roundToInt()
                params.y = (startY + (endY - startY) * p).roundToInt()
                runCatching { windowManager.updateViewLayout(composeView, params) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (token != collapseToken) return
                    collapseAnimation = null
                    finishExpand(endX, endY, endW, endH)
                }
            })
        }
        collapseAnimation = animator
        animator.start()
    }

    private fun finishExpand(endX: Int, endY: Int, endW: Float, endH: Float) {
        if (isDestroyed) return
        cardAlpha = 1f
        previewWidthDp = endW.dp
        previewHeightDp = endH.dp
        params.x = endX
        params.y = endY
        params.width = (endW + 4f).dpToPx().toInt()
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        runCatching { windowManager.updateViewLayout(composeView, params) }
        clampToScreen()
        runCatching { windowManager.updateViewLayout(composeView, params) }
        applyVirtualDisplaySize()
        isResizingLayout = false
        isAnimatingSize = false
        isCollapsing = false
    }

    /** Dock entry point: bring this window back however it is currently tucked away. */
    fun revealForDock() {
        if (isDestroyed) return
        when {
            isCollapsed -> expandFromCollapsed()
            isHidden -> showWindow()
            else -> bringViewsToFront()
        }
    }

    private fun moveToTop() {
        val raise = raiseOnTapEnabled()
        // Never claim the top spot for a raise that is not going to happen. isTop used to be set
        // while the re-add was suppressed (right after an expand), so the window believed it was
        // in front while it was still behind and every later tap on it was ignored.
        if (raise && !canRaiseNow()) return
        isTop = true
        YAMFManagerProxy.windowMovedToTop(displayId)
        // The tap is the only thing that raises a window now. It is debounced and verified.
        if (raise) {
            bringViewsToFront()
        } else {
            wlog("front[$displayId]: raise skipped (setting off)")
        }
        // Pinned windows stay above everything that is not pinned.
        WindowService.raisePinnedWindows(displayId)
    }

    /** Read live: the setting has to apply to windows that are already open. */
    private fun raiseOnTapEnabled(): Boolean {
        val live = runCatching {
            gson.fromJson(YAMFManagerProxy.getConfigJson(), Config::class.java)?.disableRaiseOnTap
        }.getOrNull()
        return live?.let { !it } ?: !config.disableRaiseOnTap
    }

    private fun moveToTopIfNeed(event: MotionEvent) {
        if (event.action == MotionEvent.ACTION_UP && !isTop) {
            moveToTop()
        }
    }

    fun updateTask(taskData: Bundle) {
        val packageName = taskData.getString("packageName")
        if (packageName != null) this.packageName = packageName
        val iconBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            taskData.getParcelable("icon", Bitmap::class.java)
        } else {
            @Suppress("DEPRECATION")
            taskData.getParcelable("icon")
        }

        if (iconBitmap != null) {
            taskIcon = iconBitmap
        } else if (!packageName.isNullOrBlank()) {
            // Most apps ship an adaptive icon, which is not a BitmapDrawable. Rasterise whatever
            // the package manager returns so the collapsed icon is never blank.
            val iconSizePx = 48.dpToPx().toInt().coerceAtLeast(1)
            val drawable = runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull()
            if (drawable != null) {
                taskIcon = drawable.toBitmap(iconSizePx, iconSizePx)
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
        isTop = (topDisplayId == displayId)
        // Do not re-add the window here. Every re-add on this ROM is a chance to leave the view
        // registered in WindowManagerGlobal but never laid out again (dumpsys: mRelayoutCalled=false,
        // mHasSurface=false), which is the invisible-but-touchable window. The top flag only feeds
        // the bar's visual state.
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
        WindowService.noteWindowHidden(displayId)
        YAMFManagerProxy.setWindowState(displayId, WINDOW_STATE_MINIMIZED)
        // Untouchable right away: the fade is visual only, and an already-hidden window must
        // never eat a tap while it plays.
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { windowManager.updateViewLayout(composeView, params) }
        fadeWindow(0f, MINIMIZE_FADE_MS) {
            // A restore during the fade cancels this continuation; only a still-hidden window
            // may finish disappearing.
            if (!isHidden || isDestroyed) return@fadeWindow
            applyWindowAlpha(0f)
        }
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

    /** Brings a hidden window back; false when it is already visible. */
    fun revealIfHidden(): Boolean {
        if (!isHidden || isDestroyed) return false
        showWindow()
        return true
    }

    private fun revealWindow() {
        if (!isHidden || isDestroyed) return
        isHidden = false
        WindowService.noteWindowShown(displayId)
        YAMFManagerProxy.setWindowState(displayId, WINDOW_STATE_VISIBLE)
        // The phone may have rotated while this window was hidden; catch up before revealing it.
        rotate(currentPhoneRotation())
        // A window hidden in landscape can land half off the portrait screen.
        clampToScreen()
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        runCatching { windowManager.updateViewLayout(composeView, params) }
        // Fade in from whatever alpha the minimize fade left behind, so a quick restore never
        // flashes the window at full opacity.
        if (params.alpha < 1f) fadeWindow(1f, MINIMIZE_FADE_MS) else applyWindowAlpha(1f)
        // A restored window must also come to the front; otherwise it stays under the window
        // the user opened last and looks invisible.
        bringViewsToFront()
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
        if (orientationLock != WindowOrientation.AUTO) {
            // A pinned shape ignores the phone rotation: swapping to the other orientation's
            // remembered size would undo the pin. Nothing else may run here either — this is
            // called on every rotation callback and on every title-bar touch, and clamping in
            // it fed the window's own size back into the VirtualDisplay.
            if (rotation == loggedRotation) return
            loggedRotation = rotation
            refreshScreenSize()
            if (isCollapsed) placeCollapsedIcon()
            return
        }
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
        applyOrientationSize(place = true)
    }

    /**
     * Menu "Rotate": swaps the window's shape and pins it. The new size is the current one with
     * the axes swapped and fitted back on screen, not the other orientation's remembered size:
     * the user is rotating this window, not restoring a phone rotation.
     */
    fun rotateShape() {
        if (isDestroyed) return
        if (appOrientationFixed) {
            // The app declares portrait/landscape: resizing its display makes the app rotate
            // the display instead, and the view and the touch coordinates stop matching.
            wlog("rotateShape[$displayId]: app has a fixed orientation, ignored")
            return
        }
        lastStateChangeAt = SystemClock.uptimeMillis()
        // The target is the opposite of the window's own shape, never the other phone
        // orientation's shape: this phone's landscape slot is 210x400 (portrait-shaped), so
        // keying this off `orientation` made the first tap in landscape a no-op that re-centred
        // the window and re-flowed the app at the other dpi; only the second tap rotated it.
        val target = WindowOrientation.oppositeShape(previewWidthDp.value, previewHeightDp.value)
        wlog("rotateShape[$displayId]: shape=${1 - target} -> $target orientation=$orientation")
        reshapeTo(target)
    }

    /**
     * The app asked for this orientation through setRequestedOrientation (a video going
     * fullscreen). The request was swallowed so the display does not rotate; the window is
     * reshaped instead, which keeps the surface and the injected touches in the same space.
     */
    fun applyRequestedShape(shape: Int) {
        if (isDestroyed) return
        if (shape != 0 && shape != 1) return
        if (shape == currentShape()) return
        lastStateChangeAt = SystemClock.uptimeMillis()
        wlog("requestedShape[$displayId]: app -> $shape")
        reshapeTo(shape)
    }

    /** Swaps the window to [target] (0 portrait, 1 landscape), fitted to the screen. */
    private fun reshapeTo(target: Int) {
        // Small scales both axes by the same factor, so the shape is unchanged by leaving it.
        if (target == currentShape()) return
        if (smallMode) exitSmall()
        val currentW = previewWidthDp.value
        val currentH = previewHeightDp.value
        val from = WindowOrientation.shapeOf(currentW, currentH)
        // Remember what the shape we are leaving had, so a later phone rotation in auto mode
        // (or a second Rotate) restores a sane size instead of the pre-rotate one. The shape,
        // not `orientation`: a landscape phone opens this window portrait-shaped.
        if (from == 1) {
            landscapeWidthDp = currentW
            landscapeHeightDp = currentH
        } else {
            portraitWidthDp = currentW
            portraitHeightDp = currentH
        }
        val targetW = if (target == 1) maxOf(currentW, currentH) else minOf(currentW, currentH)
        val targetH = if (target == 1) minOf(currentW, currentH) else maxOf(currentW, currentH)
        val (fittedW, fittedH) = fitSizeToScreen(targetW, targetH)
        orientation = target
        orientationLock = if (target == 1) {
            WindowOrientation.LANDSCAPE
        } else {
            WindowOrientation.PORTRAIT
        }
        if (target == 1) {
            landscapeWidthDp = fittedW
            landscapeHeightDp = fittedH
        } else {
            portraitWidthDp = fittedW
            portraitHeightDp = fittedH
        }
        rotationSettling = true
        previewWidthDp = fittedW.dp
        previewHeightDp = fittedH.dp
        windowWidthDp = fittedW.dp
        windowHeightDp = fittedH.dp
        updateWindowLayoutSize()
        if (target == 1) {
            applyLandscapePlacement()
        } else {
            params.x = 0
        }
        clampToScreen()
        runCatching { windowManager.updateViewLayout(composeView, params) }
        applyVirtualDisplaySize()
        wlog(
            "reshape[$displayId]: ->$target lock=$orientationLock " +
                "size=${fittedW.toInt()}x${fittedH.toInt()}"
        )
        // Same settle guard as a phone rotation: the surface catches up within a frame or two.
        sizeAnimationJob?.cancel()
        isAnimatingSize = true
        sizeAnimationJob = CoroutineScope(Dispatchers.Main).launch {
            delay(300)
            isAnimatingSize = false
            if (!isDestroyed) {
                rotationSettling = false
                clampToScreen()
                runCatching { windowManager.updateViewLayout(composeView, params) }
                applyVirtualDisplaySize()
            }
        }
    }

    /** The window's own shape (0 portrait, 1 landscape), independent of the phone rotation. */
    private fun currentShape(): Int =
        WindowOrientation.shapeOf(previewWidthDp.value, previewHeightDp.value)

    /** Fits a dp size on the current screen, keeping the aspect ratio. */
    private fun fitSizeToScreen(widthDp: Float, heightDp: Float): Pair<Float, Float> {
        val density = context.resources.displayMetrics.density
        val size = screenSize()
        val maxWidth = (size.x / density - 8f).coerceAtLeast(120f)
        val maxHeight = (size.y / density - TITLE_BAR_HEIGHT_DP - 12f).coerceAtLeast(160f)
        val (w, h) = WindowOrientation.fitInto(widthDp, heightDp, maxWidth, maxHeight)
        return w.coerceAtLeast(MIN_WINDOW_WIDTH_DP) to h.coerceAtLeast(MIN_WINDOW_HEIGHT_DP)
    }

    /**
     * Saves the app's current frame to Pictures/YAMF. A SurfaceView's content is not part of the
     * view hierarchy, so it is read back with PixelCopy; a TextureView exposes getBitmap. The
     * bitmap is the window's pixel size, which is the resolution the app actually renders at.
     */
    private fun captureScreenshot() {
        if (isDestroyed || isCollapsed || isMini) return
        val view = surfaceView
        val width = view.width
        val height = view.height
        if (width <= 0 || height <= 0) {
            wlog("shot[$displayId]: view not laid out ${width}x$height")
            TipUtil.showToast("Screenshot failed")
            return
        }
        when (view) {
            is TextureView -> {
                val bitmap = view.bitmap
                if (bitmap == null) {
                    wlog("shot[$displayId]: texture bitmap null")
                    TipUtil.showToast("Screenshot failed")
                } else {
                    saveScreenshot(bitmap)
                }
            }
            is SurfaceView -> {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                PixelCopy.request(
                    view,
                    bitmap,
                    { result ->
                        if (result == PixelCopy.SUCCESS) {
                            saveScreenshot(bitmap)
                        } else {
                            wlog("shot[$displayId]: pixel copy result=$result")
                            TipUtil.showToast("Screenshot failed")
                        }
                    },
                    Handler(Looper.getMainLooper())
                )
            }
            else -> TipUtil.showToast("Screenshot failed")
        }
    }

    private fun saveScreenshot(bitmap: Bitmap) {
        CoroutineScope(Dispatchers.IO).launch {
            val name = "yamf_${System.currentTimeMillis()}.png"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/YAMF"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = runCatching {
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            }.getOrNull()
            if (uri == null) {
                wlog("shot[$displayId]: insert failed")
                TipUtil.showToast("Screenshot failed")
                return@launch
            }
            val ok = runCatching {
                resolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                } ?: false
            }.getOrDefault(false)
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            runCatching { resolver.update(uri, values, null, null) }
            wlog("shot[$displayId]: saved=$ok uri=$uri")
            TipUtil.showToast(if (ok) "Screenshot saved" else "Screenshot failed")
        }
    }

    /**
     * Applies the stored size for the current [orientation] to the window and the virtual
     * display. Both a rotation and an un-collapse need it: a collapsed icon deliberately skips
     * the size swap, so expanding after a rotation would otherwise come back with the old
     * orientation's shape and a stale virtual display.
     *
     * [place] re-runs the landscape placement. Keep it off when the window is returning to a
     * position it already had, otherwise portrait would be forced back to the centre.
     */
    private fun applyOrientationSize(place: Boolean) {
        val storedW = if (orientation == 1) landscapeWidthDp else portraitWidthDp
        val storedH = if (orientation == 1) landscapeHeightDp else portraitHeightDp
        val defaultW = if (orientation == 1) {
            config.defaultWindowWidthLandscape.toFloat()
        } else {
            config.defaultWindowWidth.toFloat()
        }
        val defaultH = if (orientation == 1) {
            config.defaultWindowHeightLandscape.toFloat()
        } else {
            config.defaultWindowHeight.toFloat()
        }
        // A stored size below the minimum is a broken state (a half-applied resize or Small
        // toggle), not a user choice. Reusing it ratcheted the window down to a sliver that was
        // nearly invisible on screen, and every rotation kept it there.
        val w = if (storedW >= MIN_WINDOW_WIDTH_DP) storedW else defaultW
        val h = if (storedH >= MIN_WINDOW_HEIGHT_DP) storedH else defaultH
        if (w != storedW || h != storedH) {
            wlog("size[$displayId]: stored=${storedW}x$storedH too small, using ${w}x$h")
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
        if (place) applyLandscapePlacement()
        // Clamp and resize against the target size, not the view that still holds the old
        // orientation's size. A window placed for the old orientation would sit half off the
        // screen until something else moved it.
        clampToScreen()
        runCatching { windowManager.updateViewLayout(composeView, params) }
        applyVirtualDisplaySize()
        wlog(
            "rotate[$displayId]: ->$orientation size=${clampedW.toInt()}x${clampedH.toInt()} " +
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
        if (isCollapsed || isMini || isCollapsing) return
        // Never store a broken size: it would be restored on the next rotation and the window
        // would stay a sliver.
        if (previewWidthDp.value < MIN_WINDOW_WIDTH_DP ||
            previewHeightDp.value < MIN_WINDOW_HEIGHT_DP
        ) return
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

    /** Height of the collapsed icon's window; the measured view is exact once it exists. */
    private val collapsedIconHeightPx: Int
        get() = if (::composeView.isInitialized && composeView.height > 0) {
            composeView.height
        } else {
            collapsedIconPx
        }

    /**
     * Screen-space y range of this window's collapsed icon, or null when it is not collapsed
     * or sits on the other side. WindowService uses it to keep two icons from stacking.
     */
    fun collapsedIconRange(onRight: Boolean): IntRange? {
        if (!isCollapsed || isDestroyed) return null
        if ((params.x > 0) != onRight) return null
        val height = collapsedIconHeightPx
        val top = screenH / 2 + params.y - height / 2
        return top..(top + height)
    }

    /**
     * Two windows collapsed from the same default spot would put their icons exactly on top of
     * each other: the lower icon is invisible and every tap lands on the upper window. Walk
     * down (and wrap to the top) until the icon no longer overlaps another one on this side.
     */
    private fun freeIconY(start: Int, onRight: Boolean, vertical: Int): Int {
        val taken = WindowService.collapsedIconRanges(displayId, onRight)
        if (taken.isEmpty()) return start
        val height = collapsedIconHeightPx
        val step = height + 8.dpToPx().toInt()
        val maxSteps = ((2 * vertical) / step).coerceAtLeast(1) + 2
        var y = start
        repeat(maxSteps) {
            val top = screenH / 2 + y - height / 2
            val range = top..(top + height)
            if (taken.none { it.first <= range.last && it.last >= range.first }) return y
            y += step
            if (y > vertical) y = -vertical
        }
        return start
    }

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
    private fun collapsedIconSpot(): Pair<Int, Int> {
        val right = if (hasIconPosition) iconOnRight else params.x > 0
        val vertical = iconRangeY()
        val y = freeIconY(
            (if (hasIconPosition) iconY else params.y).coerceIn(-vertical, vertical),
            right,
            vertical
        )
        return (if (right) iconRangeX() else -iconRangeX()) to y
    }

    private fun placeCollapsedIcon() {
        val (x, y) = collapsedIconSpot()
        params.x = x
        params.y = y
        iconOnRight = x > 0
        iconY = y
        hasIconPosition = true
        wlog("icon[$displayId]: x=$x y=$y right=${x > 0}")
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
        // This runs inside the framework's attach/detach path. Anything that escapes here aborts
        // ViewRootImpl.doDie() before WindowManagerGlobal.doRemoveView(), and the view stays
        // registered forever: every later addView throws "has already been added", so the window
        // is left in WindowManager but never laid out (mRelayoutCalled=false, mHasSurface=false).
        // That is the invisible window that still eats every tap over its area.
        runCatching {
            if (!isAnimatingSize) {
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
            }
            if (windowSurface != null && windowSurfaceTexture === surface) {
                // Re-attached with the SurfaceTexture the VirtualDisplay is already bound to (a
                // raise keeps it alive on purpose). Re-binding it would blank the display for a
                // frame or two, which is the flash seen when a window is raised.
                return@runCatching
            }
            releaseWindowSurface()
            windowSurface = Surface(surface)
            windowSurfaceTexture = surface
            YAMFManagerProxy.setWindowSurface(displayId, windowSurface)
        }.onFailure { wlog("surf[$displayId]: available failed ${it.message}") }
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
        // See onSurfaceTextureAvailable: a throw here poisons WindowManagerGlobal for good.
        runCatching {
            YAMFManagerProxy.setWindowSurface(displayId, null)
            releaseWindowSurface()
            savedSurfaceTexture = null
        }.onFailure { wlog("surf[$displayId]: destroyed failed ${it.message}") }
        return true
    }

    /** Surface.release() throws when the surface is already gone; that must never escape. */
    private fun releaseWindowSurface() {
        runCatching { windowSurface?.release() }
        windowSurface = null
        windowSurfaceTexture = null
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
        val eventCopy = MotionEvent.obtain(event)
        if (!injectionChannel.trySend(eventCopy).isSuccess) {
            eventCopy.recycle()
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
        runCatching { YAMFManagerProxy.setWindowSurface(displayId, holder.surface) }
            .onFailure { wlog("surf[$displayId]: created failed ${it.message}") }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (isResizingLayout || isAnimatingSize || rotationSettling || isCollapsed || isMini) return
        newDpi = dpiFor(width, height)
        YAMFManagerProxy.resizeVirtualDisplay(displayId, width, height, newDpi)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (isReordering) return
        runCatching { YAMFManagerProxy.setWindowSurface(displayId, null) }
            .onFailure { wlog("surf[$displayId]: surfaceDestroyed failed ${it.message}") }
    }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var dragStartX = 0
    private var dragStartY = 0
    private var downRawX = 0f
    private var downRawY = 0f
    private var isDraggingBar = false
    /** Physical screen size; the finger reaches the real edges, the window only the app area. */
    private val dragRealScreen = Point()
    /** True when this gesture started on the three-dot button, not the rest of the bar. */
    private var menuGesture = false
    private var xAnimation: FlingAnimation? = null
    private var yAnimation: FlingAnimation? = null
    private var velocityTracker: VelocityTracker? = null

    /** Drag and fling from the title bar. The bar's own buttons handle taps. */
    private fun handleBarTouch(event: MotionEvent) {
        // The collapse morph owns the window: a touch mid-flight would drag it away from the
        // icon it is flying to.
        if (isCollapsing) return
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
                val real = realScreenSize()
                dragRealScreen.set(real.x, real.y)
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
                    val action = snapAction
                    clearSnapArm()
                    if (corner != WindowGeometry.CORNER_NONE) {
                        when (action) {
                            WindowGeometry.ACTION_SMALL -> {
                                // Only the expanded window shrinks: a collapsed icon or a mini
                                // window dropped in a corner keeps its size and just stays there.
                                pendingCorner = corner
                                snapToCorner(corner)
                                enterSmall()
                            }
                            WindowGeometry.ACTION_FULLSCREEN -> {
                                YAMFManagerProxy.moveToFullscreen(displayId)
                                performClose()
                            }
                            WindowGeometry.ACTION_MINIMIZE -> {
                                hideWindow()
                                restorePreDragPosition()
                            }
                            WindowGeometry.ACTION_BACKGROUND -> {
                                backgroundWindow()
                                restorePreDragPosition()
                            }
                            WindowGeometry.ACTION_PIN -> togglePin()
                            WindowGeometry.ACTION_KEYBOARD ->
                                YAMFManagerProxy.showKeyboard(displayId)
                            WindowGeometry.ACTION_COLLAPSE -> {
                                // Same rule: the corner was the trigger, not the destination, so
                                // un-collapsing goes back to where the drag started.
                                collapse(dragStartX, dragStartY, "corner=$corner")
                            }
                            WindowGeometry.ACTION_CLOSE -> performClose()
                            // ACTION_NONE (and any unknown value): leave it where it landed.
                            else -> Unit
                        }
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
                                expandFromCollapsed()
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
