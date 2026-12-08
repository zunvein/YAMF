package com.mja.reyamf.xposed.services

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ITaskStackListenerProxy
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.IPackageManagerHidden
import android.content.pm.PackageManager
import android.content.pm.PackageManagerHidden
import android.content.pm.UserInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Point
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.ServiceManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.IRotationWatcher
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManagerHidden
import com.mja.reyamf.xposed.compat.argTypes
import com.mja.reyamf.xposed.compat.XpEnv
import com.mja.reyamf.xposed.compat.args
import com.mja.reyamf.xposed.compat.callMethod
import com.mja.reyamf.xposed.compat.getIntField
import com.mja.reyamf.xposed.compat.getObject
import com.mja.reyamf.xposed.compat.getObjectAs
import com.mja.reyamf.xposed.compat.getObjectField
import com.mja.reyamf.xposed.compat.invokeMethod
import com.mja.reyamf.xposed.compat.invokeMethodAs
import com.mja.reyamf.xposed.compat.hookBefore
import com.mja.reyamf.xposed.compat.loadClass
import com.mja.reyamf.xposed.compat.XpParam
import kotlinx.coroutines.delay
import com.mja.reyamf.BuildConfig
import com.mja.reyamf.common.gson
import com.mja.reyamf.common.model.AppInfo
import com.mja.reyamf.common.model.Config
import com.mja.reyamf.common.model.StartCmd
import com.mja.reyamf.common.model.WindowOrientation
import com.mja.reyamf.common.runMain
import com.mja.reyamf.xposed.IAppIconCallback
import com.mja.reyamf.xposed.IAppListCallback
import com.mja.reyamf.xposed.IOpenCountListener
import com.mja.reyamf.xposed.IWindowClient
import com.mja.reyamf.xposed.IWindowStateCallback
import com.mja.reyamf.xposed.IYAMFManager
import com.mja.reyamf.xposed.hook.HookLauncher
import com.mja.reyamf.xposed.utils.Instances
import com.mja.reyamf.xposed.utils.Instances.systemContext
import com.mja.reyamf.xposed.utils.RunMainThreadQueue
import com.mja.reyamf.xposed.utils.componentName
import com.mja.reyamf.xposed.utils.getActivityInfoCompat
import com.mja.reyamf.xposed.utils.getTopRootTask
import com.mja.reyamf.xposed.utils.log
import com.mja.reyamf.xposed.utils.registerReceiver
import com.mja.reyamf.xposed.utils.startAuto
import rikka.hidden.compat.ActivityManagerApis
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sqrt

/** One package running as one Android user. User 0 and user 10 are different apps. */
data class DisplayApp(val packageName: String, val userId: Int)

class VirtualDisplaySession(
    val displayId: Int,
    val virtualDisplay: VirtualDisplay,
    val rotationWatcher: IRotationWatcher.Stub,
    val createdAt: Long = System.currentTimeMillis()
) {
    /** Last size/dpi applied to the display; resizing to the same values is skipped. */
    var width: Int = 0
    var height: Int = 0
    var dpi: Int = 0
    /**
     * Task id parked in the background, or -1. Kept so restoring brings the same activity back
     * instead of relaunching the app.
     */
    @Volatile
    var backgroundedTaskId: Int = -1
    /** 0 = visible, 1 = minimized (still rendering), 2 = parked in the background. */
    @Volatile
    var windowState: Int = 0

    fun release() {
        runCatching { Instances.iWindowManager.removeRotationWatcher(rotationWatcher) }
        runCatching { virtualDisplay.surface = null }
        runCatching { virtualDisplay.release() }
    }
}

object YAMFManager : IYAMFManager.Stub() {
    private const val TAG = "reYAMFManager"

    private const val WINDOWING_MODE_FULLSCREEN = 1
    /** ActivityTaskManager activity types; a task of these kinds is not ours to finish. */
    private const val ACTIVITY_TYPE_HOME = 2
    private const val ACTIVITY_TYPE_RECENTS = 3

    /**
     * How long a display may look empty before the window is torn down. An app that switches
     * tasks (reels player, profile, story) removes its old task before the new one appears, so
     * one empty reading is not proof that the app is gone.
     */
    private const val WINDOW_CLOSE_GRACE_MS = 1500L

    const val ACTION_GET_LAUNCHER_CONFIG = "com.mja.reyamf.ACTION_GET_LAUNCHER_CONFIG"
    const val ACTION_OPEN_APP = "com.mja.reyamf.action.OPEN_APP"
    private const val ACTION_CURRENT_TO_WINDOW = "com.mja.reyamf.action.CURRENT_TO_WINDOW"
    private const val ACTION_OPEN_APP_LIST = "com.mja.reyamf.action.OPEN_APP_LIST"
    const val ACTION_OPEN_IN_YAMF = "com.mja.reyamf.ACTION_OPEN_IN_YAMF"
    const val ACTION_RESET_ALL_WINDOW = "com.mja.reyamf.ui.window.action.ACTION_RESET_ALL_WINDOW"

    const val EXTRA_COMPONENT_NAME = "componentName"
    const val EXTRA_USER_ID = "userId"
    const val EXTRA_TASK_ID = "taskId"
    const val EXTRA_SOURCE = "source"

    private const val SOURCE_UNSPECIFIED = 0
    const val SOURCE_RECENT = 1
    const val SOURCE_TASKBAR = 2
    const val SOURCE_POPUP = 3

    private val windowList = mutableListOf<Int>()
    private val sessions = ConcurrentHashMap<Int, VirtualDisplaySession>()
    /** Displays whose window is being torn down; their task callbacks must not re-enter teardown. */
    private val closingDisplays = ConcurrentHashMap.newKeySet<Int>()
    private val windowClients = ConcurrentHashMap<IBinder, IWindowClient>()
    private val pendingWindows = ConcurrentHashMap<Int, Bundle>()
    // StartCmd deferred until the user-space surface is attached (avoids VD mirroring main display)
    private val pendingStartCmds = ConcurrentHashMap<Int, StartCmd>()
    private var sharedTaskStackListener: android.app.ITaskStackListener? = null

    /**
     * Maps displayId → packages currently on that reYAMF virtual display, including the user.
     * ActivityStarterHook redirects a launch only when the same package and the same user
     * are already on a window. User 0 and user 10 of one app stay in separate windows.
     */
    val displayPackages = ConcurrentHashMap<Int, MutableSet<DisplayApp>>()

    /** Never protected from a force stop: blocking these would break the system or the module. */
    private val forceStopDenyList = setOf(
        "android",
        "com.android.systemui",
        "com.mja.reyamf"
    )

    /**
     * Why a force stop of [packageName] must be skipped right now, or null to let it through.
     *
     * The OEM power saver calls `ActivityManagerService.forceStopPackage` from inside
     * system_server even for the app the user is looking at (exit info: reason USER REQUESTED,
     * subreason FORCE STOP, importance 100). It hits two kinds of app: the one living in a
     * window, which then leaves the display showing its home task, and the top app of the
     * default display, which just disappears while the user is using it.
     *
     * With no window open and nothing on screen matching, this returns null and the call passes
     * through untouched, so the user's own force stop from Settings keeps working (Settings is
     * the top activity in that case, not the app being stopped).
     */
    fun forceStopProtection(packageName: String): String? {
        if (!isReady) return null
        if (packageName in forceStopDenyList) return null
        if (displayPackages.values.any { apps -> apps.any { it.packageName == packageName } }) {
            // Only trust the cache while the display still runs the package. A stale entry (the
            // app process died, or the task was removed without the cleanup reaching here) used to
            // block the user's own force stop forever, which is why a stuck app could not be killed.
            val live = displayPackages.any { (displayId, apps) ->
                apps.any { it.packageName == packageName } &&
                    sessions.containsKey(displayId) &&
                    displayHasTask(displayId, packageName, -1)
            }
            if (live) return "window"
        }
        return if (isTopAppOnDefaultDisplay(packageName)) "foreground" else null
    }

    /** True when [packageName] is the visible top activity of the default display. */
    private fun isTopAppOnDefaultDisplay(packageName: String): Boolean {
        val token = Binder.clearCallingIdentity()
        return try {
            Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(Display.DEFAULT_DISPLAY)
                .any { task -> task.visible && task.topActivity?.packageName == packageName }
        } catch (t: Throwable) {
            log(TAG, "isTopAppOnDefaultDisplay failed", t)
            false
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /** Maps taskId → virtual displayId so onTaskRemoved(int taskId) can clean up dead sessions. */
    private val taskDisplayMap = ConcurrentHashMap<Int, Int>()

    lateinit var config: Config
    /** Raw JSON as written by the manager; survives fields this boot's class does not know. */
    private var configJson: String = ""
    val isReady: Boolean
        get() = ::config.isInitialized
    val configFile = File("/data/system/reYAMF.json")
    private var openWindowCount = 0
    private val iOpenCountListenerSet = mutableSetOf<IOpenCountListener>()
    lateinit var activityManagerService: Any
    var currentDisplayId = 0

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun systemReady() {
        Instances.init(activityManagerService)
        systemContext.registerReceiver(ACTION_OPEN_IN_YAMF, OpenInYAMFBroadcastReceiver)
        systemContext.registerReceiver(ACTION_CURRENT_TO_WINDOW) { _, _ ->
            currentToWindow()
        }
        systemContext.registerReceiver(ACTION_OPEN_APP_LIST) { _, _ ->
            val componentName = ComponentName("com.mja.reyamf", "com.mja.reyamf.manager.applist.AppListWindow")
            val intent = Intent().setComponent(componentName)
            XpEnv.currentApplication().startService(intent)
        }
        systemContext.registerReceiver(ACTION_OPEN_APP) { _, intent ->
            val componentName = intent.getParcelableExtra<ComponentName>(EXTRA_COMPONENT_NAME)
                ?: return@registerReceiver
            val userId = intent.getIntExtra(EXTRA_USER_ID, 0)
            createWindow(StartCmd(componentName = componentName, userId = userId))
        }
        systemContext.registerReceiver(ACTION_GET_LAUNCHER_CONFIG) { _, intent ->
            ActivityManagerApis.broadcastIntent(Intent(HookLauncher.ACTION_RECEIVE_LAUNCHER_CONFIG).apply {
                log(TAG, "send config: ${config.hookLauncher}")
                putExtra(HookLauncher.EXTRA_HOOK_RECENT, config.hookLauncher.hookRecents)
                putExtra(HookLauncher.EXTRA_HOOK_TASKBAR, config.hookLauncher.hookTaskbar)
                putExtra(HookLauncher.EXTRA_HOOK_POPUP, config.hookLauncher.hookPopup)
                putExtra(HookLauncher.EXTRA_HOOK_TRANSIENT_TASKBAR, config.hookLauncher.hookTransientTaskbar)
                `package` = intent.getStringExtra("sender")
            }, 0)
        }

        configFile.createNewFile()
        val raw = runCatching { configFile.readText() }.getOrNull().orEmpty()
        configJson = raw
        config = runCatching {
            gson.fromJson(raw, Config::class.java)
        }.getOrNull() ?: Config()
        log(TAG, "config: $config")
        ensureSharedTaskStackListener()
    }

    private fun getTaskDisplayId(taskInfo: ActivityManager.RunningTaskInfo?): Int? {
        if (taskInfo == null) return null
        return runCatching {
            getIntField(taskInfo, "displayId")
        }.getOrNull()
    }

    private fun ensureSharedTaskStackListener() {
        if (sharedTaskStackListener != null) return
        runCatching {
            val listener = ITaskStackListenerProxy.newInstance(Instances.systemUiContext.classLoader) { args, method ->
                when (method.name) {
                    "onTaskMovedToFront" -> {
                        val taskInfo = args.getOrNull(0) as? ActivityManager.RunningTaskInfo
                        val taskDisplayId = getTaskDisplayId(taskInfo)
                        if (taskInfo != null && taskDisplayId != null && sessions.containsKey(taskDisplayId)) {
                            log(
                                TAG,
                                "task moved to front display=$taskDisplayId task=${taskInfo.taskId} " +
                                    "top=${taskInfo.topActivity?.packageName}"
                            )
                            notifyTaskUpdated(taskDisplayId, taskInfo)
                        }
                    }
                    "onTaskDescriptionChanged" -> {
                        val taskInfo = args.getOrNull(0) as? ActivityManager.RunningTaskInfo
                        val taskDisplayId = getTaskDisplayId(taskInfo)
                        if (taskInfo != null && taskDisplayId != null && sessions.containsKey(taskDisplayId) && taskInfo.isVisible) {
                            notifyTaskUpdated(taskDisplayId, taskInfo)
                        }
                    }
                    "onTaskRemovalStarted" -> {
                        val taskInfo = args.getOrNull(0) as? ActivityManager.RunningTaskInfo
                        val taskDisplayId = getTaskDisplayId(taskInfo)
                        if (taskDisplayId != null && sessions.containsKey(taskDisplayId)) {
                            log(
                                TAG,
                                "task removal started display=$taskDisplayId task=${taskInfo?.taskId} " +
                                    "top=${taskInfo?.topActivity?.packageName}"
                            )
                            handleTaskEnded(taskDisplayId, taskInfo?.taskId ?: -1, "onTaskRemovalStarted")
                        }
                    }
                    "onTaskRemoved" -> {
                        val removedTaskId = args.getOrNull(0) as? Int
                        val taskDisplayId = removedTaskId?.let { taskDisplayMap.remove(it) }
                        if (taskDisplayId != null && sessions.containsKey(taskDisplayId)) {
                            handleTaskEnded(taskDisplayId, removedTaskId, "onTaskRemoved")
                        }
                    }
                }
            }
            Instances.activityTaskManager.registerTaskStackListener(listener)
            sharedTaskStackListener = listener
            log(TAG, "Registered shared TaskStackListener")
        }.onFailure {
            log(TAG, "Failed to register shared TaskStackListener", it)
        }
    }

    private fun handleTaskEnded(displayId: Int, endedTaskId: Int, source: String) {
        if (closingDisplays.contains(displayId)) {
            log(TAG, "$source display=$displayId taskId=$endedTaskId ignored (closing)")
            return
        }
        if (endedTaskId >= 0) taskDisplayMap.remove(endedTaskId)
        val session = sessions[displayId]
        if (pendingStartCmds.containsKey(displayId) || (session != null && System.currentTimeMillis() - session.createdAt < 2500L)) {
            log(TAG, "$source display=$displayId taskId=$endedTaskId ignored (startup in progress)")
            return
        }
        val remaining = countTasksOnDisplay(displayId, endedTaskId)
        if (remaining == null) {
            log(TAG, "$source display=$displayId taskId=$endedTaskId count failed, keeping window")
            return
        }
        if (remaining > 0) {
            log(TAG, "$source display=$displayId taskId=$endedTaskId remaining=$remaining, keeping window")
            return
        }
        // Closing the window destroys the app, so never trust a single empty reading.
        log(TAG, "$source display=$displayId taskId=$endedTaskId remaining=0, re-checking")
        runMain {
            delay(WINDOW_CLOSE_GRACE_MS)
            if (closingDisplays.contains(displayId) || !sessions.containsKey(displayId)) return@runMain
            val stillEmpty = countTasksOnDisplay(displayId, -1)
            if (stillEmpty == 0) {
                log(TAG, "$source display=$displayId still empty after ${WINDOW_CLOSE_GRACE_MS}ms, removing window")
                notifyTaskRemoved(displayId)
            } else {
                log(TAG, "$source display=$displayId task came back (remaining=$stillEmpty), keeping window")
            }
        }
    }

    /** Root tasks on [displayId] other than [excludeTaskId], or null when the query failed. */
    private fun countTasksOnDisplay(displayId: Int, excludeTaskId: Int): Int? {
        // Every virtual display gets a home task from the system. Counting it would keep a dead
        // window alive forever as a floating launcher, so only real app tasks count. The task
        // type is used instead of the home package name: this phone has two home apps, so
        // resolveActivity(CATEGORY_HOME) answers with the resolver and the package never
        // matches, which counted the launcher as a live app task.
        val token = Binder.clearCallingIdentity()
        return try {
            runCatching {
                Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(displayId)
                    .count { task ->
                        task.taskId != excludeTaskId && !isSystemTask(taskActivityType(task.taskId))
                    }
            }.onFailure {
                log(TAG, "countTasksOnDisplay: query failed for display=$displayId", it)
            }.getOrNull()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun addWindow(id: Int) {
        windowList.add(0, id)
        currentDisplayId = id
        openWindowCount++
        notifyTopDisplayChanged(id)

        val toRemove = mutableSetOf<IOpenCountListener>()
        iOpenCountListenerSet.forEach {
            runCatching {
                it.onUpdate(openWindowCount)
            }.onFailure { _ ->
                toRemove.add(it)
            }
        }
        iOpenCountListenerSet.removeAll(toRemove)
    }

    fun removeWindow(id: Int) {
        windowList.remove(id)
        displayPackages.remove(id)
        taskDisplayMap.entries.removeIf { it.value == id }
        currentDisplayId = if (windowList.isNotEmpty()) windowList[0] else 0
        notifyTopDisplayChanged(currentDisplayId)
    }

    fun hasActiveSessions(): Boolean = sessions.isNotEmpty()

    /** True when [displayId] is one of our virtual displays. */
    fun hasSession(displayId: Int): Boolean = sessions.containsKey(displayId)

    /** Tells the window process that the app asked for [shape] (0 portrait, 1 landscape). */
    fun notifyRequestedShape(displayId: Int, shape: Int) {
        runMain {
            forEachWindowClient { client ->
                runCatching { client.onRequestedOrientation(displayId, shape) }
            }
        }
    }

    /**
     * Virtual display a task belongs to, or null. The task map is fed by task updates; a task
     * that never reported one (opened before the window client connected) is looked up by
     * scanning the sessions.
     */
    fun displayIdForTask(taskId: Int): Int? {
        taskDisplayMap[taskId]?.let { if (sessions.containsKey(it)) return it }
        val token = Binder.clearCallingIdentity()
        try {
            for (displayId in sessions.keys) {
                val found = runCatching {
                    Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(displayId)
                        .any { it.taskId == taskId }
                }.getOrDefault(false)
                if (found) {
                    taskDisplayMap[taskId] = displayId
                    return displayId
                }
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        return null
    }

    /**
     * Brings the window that owns [displayId] back, as if its dock entry was tapped. Used when
     * the user picks the app's card in the system recents: that call would otherwise move the
     * task to display 0 and leave the window showing the display's home.
     */
    fun restoreWindow(displayId: Int) {
        runMain {
            val session = sessions[displayId] ?: return@runMain
            forEachWindowClient { client ->
                runCatching { client.onRestoreRequested(displayId) }
            }
            // A parked task is neither hidden nor collapsed, so the client alone would leave
            // it at the back of its display.
            if (session.backgroundedTaskId >= 0) restoreTask(displayId)
            moveToTop(displayId)
        }
    }

    fun debugActiveDisplays(): String {
        return "sessions=${sessions.keys}, displayPackages=$displayPackages"
    }

    /**
     * Returns the reYAMF virtual display where [packageName] is running as [userId],
     * or null when that user does not already have the package in a window.
     *
     * First checks the in-memory [displayPackages] cache (populated by notifyTaskUpdated).
     * If not found there, falls back to scanning all root tasks on each active display via ATMS.
     */
    fun findDisplayIdForPackage(packageName: String, userId: Int): Int? {
        val wanted = DisplayApp(packageName, userId)
        for ((displayId, packages) in displayPackages) {
            if (wanted !in packages) continue
            // The cache is only a hint. A session whose task is gone is what made a launch get
            // redirected into a display that no longer runs the app, so the app could never be
            // opened again (floating or from the launcher).
            if (sessions.containsKey(displayId) && displayHasTask(displayId, packageName, userId)) {
                return displayId
            }
            packages.remove(wanted)
        }
        val token = Binder.clearCallingIdentity()
        try {
            for (displayId in sessions.keys) {
                runCatching {
                    Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(displayId).forEach { task ->
                        if (task.getObjectAs<Int>("userId") != userId) return@forEach
                        val topPkg = task.topActivity?.packageName
                        val basePkg = task.baseActivity?.packageName
                        if (topPkg == packageName || basePkg == packageName) {
                            displayPackages.getOrPut(displayId) { ConcurrentHashMap.newKeySet() }.add(wanted)
                            return displayId
                        }
                    }
                }.onFailure {
                    log(TAG, "findDisplayIdForPackage scan failed for display $displayId", it)
                }
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
        return null
    }

    /** True when [displayId] still has a root task running [packageName]. [userId] < 0 = any. */
    private fun displayHasTask(displayId: Int, packageName: String, userId: Int): Boolean {
        val token = Binder.clearCallingIdentity()
        return try {
            Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(displayId).any { task ->
                (userId < 0 || task.getObjectAs<Int>("userId") == userId) &&
                    (task.topActivity?.packageName == packageName ||
                        task.baseActivity?.packageName == packageName)
            }
        } catch (t: Throwable) {
            // A failed query must not drop a live window.
            log(TAG, "displayHasTask failed for display $displayId", t)
            true
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    fun isTop(id: Int) = if (windowList.isNotEmpty()) windowList[0] == id else true

    fun moveToTop(id: Int) {
        windowList.remove(id)
        windowList.add(0, id)
        currentDisplayId = id
        notifyTopDisplayChanged(id)
    }

    fun ensureWindowService() {
        val intent = Intent().setComponent(
            ComponentName("com.mja.reyamf", "com.mja.reyamf.manager.window.WindowService")
        )
        try {
            systemContext.startService(intent)
        } catch (e: Throwable) {
            log(TAG, "Failed to start WindowService", e)
        }
    }

    private fun calculateScreenInches(width: Int, height: Int): Float {
        val dm = systemContext.resources.displayMetrics
        val x = (width.toFloat() / dm.xdpi).pow(2)
        val y = (height.toFloat() / dm.ydpi).pow(2)
        return sqrt(x + y)
    }

    private fun calculateDpi(width: Int, height: Int, screenSizeInInches: Float): Int {
        val widthSqr = width.toFloat().pow(2)
        val heightSqr = height.toFloat().pow(2)
        val diagonalPixels = sqrt(widthSqr + heightSqr)
        return floor(diagonalPixels / screenSizeInInches).toInt()
    }

    private inline fun forEachWindowClient(action: (IWindowClient) -> Unit) {
        val iterator = windowClients.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            runCatching {
                action(entry.value)
            }.onFailure {
                iterator.remove()
            }
        }
    }

    private fun dispatchWindowCreated(displayId: Int, bundle: Bundle) {
        if (windowClients.isEmpty()) {
            pendingWindows[displayId] = bundle
            ensureWindowService()
            UserService.sendBinderToApp()
        } else {
            forEachWindowClient { client ->
                client.onWindowCreated(displayId, bundle)
            }
            if (windowClients.isEmpty()) {
                pendingWindows[displayId] = bundle
                ensureWindowService()
                UserService.sendBinderToApp()
            }
        }
    }

    fun notifyTopDisplayChanged(topDisplayId: Int) {
        forEachWindowClient { it.onTopDisplayChanged(topDisplayId) }
    }

    fun notifyRotationChanged(displayId: Int, rotation: Int) {
        log(TAG, "rotation changed display=$displayId rotation=$rotation")
        forEachWindowClient { it.onRotationChanged(displayId, rotation) }
    }

    fun notifyTaskRemoved(displayId: Int) {
        runMain {
            // Telling the window process is best effort. It used to wrap the cleanup too, so one
            // dead client left the session and its packages behind for the rest of the boot:
            // every later launch of that app was redirected to a display that no longer ran it.
            runCatching {
                forEachWindowClient { it.onTaskRemoved(displayId) }
            }.onFailure {
                log(TAG, "notifyTaskRemoved: client call failed for display $displayId", it)
            }
            runCatching {
                pendingStartCmds.remove(displayId)
                displayPackages.remove(displayId)
                sessions.remove(displayId)?.release()
                removeWindow(displayId)
            }.onFailure {
                log(TAG, "notifyTaskRemoved failed for display $displayId", it)
            }
        }
    }

    fun notifyTaskUpdated(displayId: Int, taskInfo: ActivityManager.RunningTaskInfo) {
        // A parked window has the display's home task in front; do not retitle the window with
        // it. restoreTask clears the flag before moving the app back to the front.
        if ((sessions[displayId]?.backgroundedTaskId ?: -1) >= 0) {
            log(TAG, "notifyTaskUpdated display=$displayId ignored (parked)")
            return
        }
        RunMainThreadQueue.add {
            runCatching {
                var backgroundColor = 0
                var statusBarColor = 0
                var navigationBarColor = 0
                var iconBitmap: Bitmap? = null
                var packageName: String? = null

                if (Build.VERSION.SDK_INT < 35) {
                    val topActivity = taskInfo.topActivity
                    val taskDescription = runCatching {
                        Instances.activityTaskManager.getTaskDescription(taskInfo.taskId)
                    }.getOrNull()
                    if (taskDescription != null) {
                        backgroundColor = taskDescription.backgroundColor
                        statusBarColor = taskDescription.backgroundColor
                        navigationBarColor = taskDescription.backgroundColor
                        iconBitmap = runCatching { taskDescription.icon }.getOrNull()
                    }
                    if (topActivity != null) {
                        packageName = topActivity.packageName
                        if (iconBitmap == null) {
                            runCatching {
                                val activityInfo = (Instances.iPackageManager as IPackageManagerHidden)
                                    .getActivityInfoCompat(topActivity, 0, taskInfo.getObjectAs("userId"))
                                val drawable = activityInfo.loadIcon(Instances.packageManager)
                                iconBitmap = drawableToBitmap(drawable)
                            }
                        }
                    }
                } else {
                    val activityManager = systemContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    val runningTasks = activityManager.getRunningTasks(5)
                    for (task in runningTasks) {
                        if (task.taskId == taskInfo.taskId) {
                            packageName = task.baseActivity?.packageName
                            task.taskDescription?.let { td ->
                                backgroundColor = td.backgroundColor
                                statusBarColor = td.backgroundColor
                                navigationBarColor = td.backgroundColor
                            }
                        }
                    }
                }

                // Track which packages & taskIds are active on this virtual display
                taskDisplayMap[taskInfo.taskId] = displayId
                val pkgsOnDisplay = displayPackages.getOrPut(displayId) {
                    ConcurrentHashMap.newKeySet()
                }
                val taskUserId = taskInfo.getObjectAs<Int>("userId")
                val added = listOfNotNull(
                    packageName,
                    taskInfo.topActivity?.packageName,
                    taskInfo.baseActivity?.packageName
                ).map { DisplayApp(it, taskUserId) }
                added.forEach { pkgsOnDisplay.add(it) }
                log(TAG, "notifyTaskUpdated display=$displayId taskId=${taskInfo.taskId} added=$added tracked=$pkgsOnDisplay")

                val bundle = Bundle().apply {
                    putInt("taskId", taskInfo.taskId)
                    putString("packageName", packageName)
                    putParcelable("icon", iconBitmap)
                    putInt("backgroundColor", backgroundColor)
                    putInt("statusBarColor", statusBarColor)
                    putInt("navigationBarColor", navigationBarColor)
                }

                forEachWindowClient { it.onTaskUpdated(displayId, bundle) }
            }.onFailure {
                log(TAG, "notifyTaskUpdated failed for display $displayId", it)
            }
        }
    }

    fun createWindow(startCmd: StartCmd?) {
        runCatching { Instances.iStatusBarService.collapsePanels() }
        runMain {
            runCatching {
                ensureSharedTaskStackListener()
                // Create the display at its final pixel size. This used to pass the dp values
                // as pixels, so every app booted on a ~2.75x smaller display and was resized
                // a moment later; React Native (Discord) keeps the DisplayMetrics it booted
                // with and drew its whole UI tiny in the top-left corner.
                val density = systemContext.resources.displayMetrics.density
                val rotation = runCatching {
                    Instances.displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
                }.getOrNull() ?: Surface.ROTATION_0
                val phoneLandscape = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
                // A game that only runs landscape must not get a portrait-shaped display: the
                // app would draw its landscape layout rotated inside the portrait surface. Pin
                // the window's shape to the app's declared orientation and fit it on screen.
                val orientationLock = windowLockFor(startCmd)
                val landscape = WindowOrientation.shapeFor(orientationLock, phoneLandscape) == 1
                var wantedWidthDp = if (landscape) config.defaultWindowWidthLandscape.toFloat() else config.defaultWindowWidth.toFloat()
                var wantedHeightDp = if (landscape) config.defaultWindowHeightLandscape.toFloat() else config.defaultWindowHeight.toFloat()
                // Only a declared orientation forces the shape. AUTO/LOCKED use the configured
                // slot as-is: this phone's landscape slot is 210x400 (portrait-shaped) on
                // purpose, and swapping it made every app open horizontal in landscape.
                if (orientationLock == WindowOrientation.LANDSCAPE && wantedWidthDp <= wantedHeightDp) {
                    val swap = wantedWidthDp
                    wantedWidthDp = wantedHeightDp
                    wantedHeightDp = swap
                } else if (orientationLock == WindowOrientation.PORTRAIT && wantedWidthDp >= wantedHeightDp) {
                    val swap = wantedWidthDp
                    wantedWidthDp = wantedHeightDp
                    wantedHeightDp = swap
                }
                val (widthDp, heightDp) = fitToScreen(wantedWidthDp, wantedHeightDp, density)
                val reduceDpi = if (landscape) config.reduceDpiLandscape else config.reduceDPI
                val width = (widthDp * density).toInt()
                val height = (heightDp * density).toInt()
                val screenInches = calculateScreenInches(width, height)
                val newDpi = calculateDpi(width, height, screenInches) - reduceDpi
                if (width <= 0 || height <= 0 || newDpi <= 0) {
                    log(TAG, "createWindow: refusing ${width}x$height@$newDpi")
                    return@runMain
                }

                val virtualDisplay = Instances.displayManager.createVirtualDisplay(
                    "yamf${System.currentTimeMillis()}",
                    width,
                    height,
                    newDpi,
                    null,
                    config.flags or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                )
                val displayId = virtualDisplay.display.displayId
                log(TAG, "createWindow: display=$displayId ${width}x$height dpi=$newDpi lock=$orientationLock cmd=$startCmd")
                (Instances.windowManager as WindowManagerHidden).setDisplayImePolicy(
                    displayId,
                    if (config.showImeInWindow) WindowManagerHidden.DISPLAY_IME_POLICY_LOCAL
                    else WindowManagerHidden.DISPLAY_IME_POLICY_FALLBACK_DISPLAY
                )

                val rotationWatcher = object : IRotationWatcher.Stub() {
                    override fun onRotationChanged(rotation: Int) {
                        runMain {
                            notifyRotationChanged(displayId, rotation)
                        }
                    }
                }

                for (attempt in 1..3) {
                    val ok = runCatching {
                        Instances.iWindowManager.watchRotation(rotationWatcher, displayId)
                    }.isSuccess
                    if (ok) break
                }

                val session = VirtualDisplaySession(displayId, virtualDisplay, rotationWatcher)
                session.width = width
                session.height = height
                session.dpi = newDpi
                sessions[displayId] = session
                addWindow(displayId)
                // Don't start the app yet — wait until the user-space surface is attached
                // (a VirtualDisplay with no surface and without OWN_CONTENT_ONLY mirrors the main
                // display, which causes the "duplicated screen" and duplicate-touch launcher crash)
                startCmd?.let { pendingStartCmds[displayId] = it }

                val bundle = Bundle().apply {
                    putString("configJson", configJson.ifBlank { gson.toJson(config) })
                    putInt("width", width)
                    putInt("height", height)
                    putInt("dpi", newDpi)
                    putInt("orientationLock", orientationLock)
                    putBoolean("appOrientationFixed", orientationLock != WindowOrientation.AUTO)
                }
                dispatchWindowCreated(displayId, bundle)
            }.onFailure {
                log(TAG, "createWindow failed", it)
            }
        }
    }

    /**
     * Orientation lock implied by the app [startCmd] launches. Unknown apps (an empty window,
     * a task we cannot resolve) keep following the phone.
     */
    private fun windowLockFor(startCmd: StartCmd?): Int {
        val info = activityInfoFor(startCmd) ?: return WindowOrientation.AUTO
        return WindowOrientation.lockForScreenOrientation(info.screenOrientation)
    }

    private fun activityInfoFor(startCmd: StartCmd?): ActivityInfo? {
        if (startCmd == null) return null
        val userId = startCmd.userId ?: 0
        val token = Binder.clearCallingIdentity()
        try {
            val component = startCmd.componentName ?: startCmd.taskId?.let { taskId ->
                runCatching {
                    Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(Display.DEFAULT_DISPLAY)
                        .firstOrNull { it.taskId == taskId }
                        ?.topActivity
                }.getOrNull()
            } ?: return null
            return runCatching {
                (Instances.iPackageManager as IPackageManagerHidden)
                    .getActivityInfoCompat(component, 0, userId)
            }.getOrNull()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /**
     * Largest size that fits the phone screen, keeping the aspect ratio. The window process
     * clamps the same way; both must agree or the app boots at the wrong size.
     */
    private fun fitToScreen(widthDp: Float, heightDp: Float, density: Float): Pair<Float, Float> {
        val size = Point()
        runCatching {
            Instances.displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.getSize(size)
        }
        val widthPx = if (size.x > 0) size.x else systemContext.resources.displayMetrics.widthPixels
        val heightPx = if (size.y > 0) size.y else systemContext.resources.displayMetrics.heightPixels
        val maxWidth = (widthPx / density - 8f).coerceAtLeast(120f)
        // Title bar (34dp) + border/padding (12dp), the same reserve AppWindow uses.
        val maxHeight = (heightPx / density - 34f - 12f).coerceAtLeast(160f)
        return WindowOrientation.fitInto(widthDp, heightDp, maxWidth, maxHeight)
    }

    /**
     * `ActivityRecord.setRequestedOrientation` is how an app asks for landscape/portrait at
     * runtime (a video going fullscreen). Letting it through rotates the VirtualDisplay: the
     * content is then rotated inside the surface while the injected touches stay in the old
     * space. Swallow the fixed requests and reshape the window instead; the display rotation
     * stays 0, so the surface and the touch coordinates agree.
     */
    fun installOrientationHook(classLoader: ClassLoader) {
        runCatching {
            val recordClass = loadClass("com.android.server.wm.ActivityRecord", classLoader)
            val methods = recordClass.declaredMethods.filter { m ->
                m.name == "setRequestedOrientation" &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType
            }
            if (methods.isEmpty()) {
                log(TAG, "ActivityRecord.setRequestedOrientation not found; runtime rotation unhandled")
                return
            }
            methods.forEach { method ->
                method.hookBefore { param ->
                    runCatching { onSetRequestedOrientation(param) }.onFailure {
                        log(TAG, "setRequestedOrientation hook error", it)
                    }
                }
            }
            log(TAG, "Hooked ActivityRecord.setRequestedOrientation (${methods.size})")
        }.onFailure { log(TAG, "Failed to install the orientation hook", it) }
    }

    private fun onSetRequestedOrientation(param: XpParam) {
        val record = param.thisObject ?: return
        val requested = param.args.getOrNull(0) as? Int ?: return
        val displayId = runCatching { callMethod(record, "getDisplayId") as? Int }.getOrNull()
            ?: runCatching { getIntField(record, "mDisplayId") }.getOrNull()
            ?: return
        if (!sessions.containsKey(displayId)) return
        val shape = WindowOrientation.shapeForRequest(requested)
        if (shape < 0) return
        // Swallow: the display must not rotate; the window is reshaped instead.
        param.result = null
        log(
            TAG,
            "setRequestedOrientation display=$displayId requested=$requested -> shape=$shape (swallowed)"
        )
        notifyRequestedShape(displayId, shape)
    }

    init {
        log(TAG, "reYAMF service initialized v${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TIME})")
    }

    override fun getVersionName(): String {
        return BuildConfig.VERSION_NAME
    }

    override fun getVersionCode(): Int {
        return BuildConfig.VERSION_CODE
    }

    override fun getUid(): Int {
        return Process.myUid()
    }

    override fun createWindow() {
        runMain {
            createWindow(null)
        }
    }

    override fun getBuildTime(): Long {
        return BuildConfig.BUILD_TIME
    }

    override fun getConfigJson(): String {
        return configJson.ifBlank { gson.toJson(config) }
    }

    override fun updateConfig(newConfig: String) {
        configJson = newConfig
        config = gson.fromJson(newConfig, Config::class.java)
        runMain {
            configFile.writeText(newConfig)
            Log.d(TAG, "updateConfig: $config")
        }
    }

    override fun registerOpenCountListener(iOpenCountListener: IOpenCountListener) {
        iOpenCountListenerSet.add(iOpenCountListener)
        iOpenCountListener.onUpdate(openWindowCount)
    }

    override fun unregisterOpenCountListener(iOpenCountListener: IOpenCountListener?) {
        iOpenCountListenerSet.remove(iOpenCountListener)
    }

    override fun currentToWindow() {
        runMain {
            val task = getTopRootTask(0) ?: return@runMain

            if (task.baseActivity?.packageName != "com.android.launcher3") {
                createWindow(StartCmd(taskId = task.taskId))
            }
        }
    }

    override fun resetAllWindow() {
        runMain {
            runCatching { Instances.iStatusBarService.collapsePanels() }
            forEachWindowClient { it.onResetAllWindow() }
            systemContext.sendBroadcast(Intent(ACTION_RESET_ALL_WINDOW))
        }
    }

    override fun getAppList(): List<AppInfo?>? {
        return listOf()
    }

    override fun createWindowUserspace(appInfo: AppInfo?) {
        runMain {
            appInfo?.let {
                val pkg = it.activityInfo.packageName
                val existingDisplayId = findDisplayIdForPackage(pkg, it.userId)
                if (existingDisplayId != null && sessions.containsKey(existingDisplayId)) {
                    log(TAG, "createWindowUserspace: $pkg user=${it.userId} already active on display $existingDisplayId, bringing to front")
                    // Ask the window to un-hide first: a minimized window is still alive but
                    // invisible, and simply raising it would keep it invisible.
                    forEachWindowClient { client ->
                        runCatching { client.onRestoreRequested(existingDisplayId) }
                    }
                    moveToTop(existingDisplayId)
                    return@runMain
                }
                createWindow(StartCmd(it.activityInfo.componentName, it.userId))
            }
        }
    }

    override fun getAppListAsync(callback: IAppListCallback) {
        runMain {
            var apps: List<ActivityInfo>
            val showApps: MutableList<AppInfo> = mutableListOf()
            val users = mutableMapOf<Int, String>()
            Instances.userManager.invokeMethodAs<List<UserInfo>>(
                "getUsers",
                args(true, true, true),
                argTypes(java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
            )!!
                .filter { it.isProfile || it.isPrimary }
                .forEach {
                    users[it.id] = it.name
                }

            users.forEach { (userId, userName) ->
                apps = (Instances.packageManager as PackageManagerHidden).queryIntentActivitiesAsUser(
                    Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                    }, 0, userId
                ).map { resolveInfo ->
                    // PackageManager reuses one ActivityInfo per component and rewrites it
                    // for the next user. Snapshot now so user 0 does not later look like user 10.
                    snapshotActivityInfo(
                        (Instances.iPackageManager as IPackageManagerHidden).getActivityInfoCompat(
                            ComponentName(
                                resolveInfo.activityInfo.packageName,
                                resolveInfo.activityInfo.name
                            ),
                            0,
                            userId
                        )
                    )
                }

                apps.forEach { activityInfo ->
                    showApps.add(AppInfo(activityInfo, userId, userName))
                }
            }

            showApps.chunked(5).forEach { chunk ->
                callback.onAppListReceived(chunk.toMutableList())
            }

            callback.onAppListFinished()
        }
    }

    private fun snapshotActivityInfo(activityInfo: ActivityInfo): ActivityInfo {
        val parcel = Parcel.obtain()
        return try {
            activityInfo.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ActivityInfo.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap? {
        return when (drawable) {
            is BitmapDrawable -> drawable.bitmap
            is AdaptiveIconDrawable -> {
                val size = 108
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bitmap
            }
            else -> {
                val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: 1
                val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: 1
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bitmap
            }
        }
    }

    override fun getAppIcon(callback: IAppIconCallback, appInfo: AppInfo) {
        runMain {
            val drawable = appInfo.activityInfo.loadIcon(Instances.packageManager)
            val bitmap = drawableToBitmap(drawable) ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            val byteArray = stream.toByteArray()
            callback.onResult(byteArray)
        }
    }

    override fun collapseStatusBarPanel() {
        runMain {
            Instances.iStatusBarService.collapsePanels()
        }
    }

    override fun registerWindowClient(client: IWindowClient) {
        runMain {
            val binder = client.asBinder()
            windowClients[binder] = client
            runCatching {
                binder.linkToDeath({
                    runMain { windowClients.remove(binder) }
                }, 0)
            }

            if (pendingWindows.isNotEmpty()) {
                val iterator = pendingWindows.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    runCatching {
                        client.onWindowCreated(entry.key, entry.value)
                        iterator.remove()
                    }
                }
            }
            if (currentDisplayId != 0) {
                runCatching { client.onTopDisplayChanged(currentDisplayId) }
            }
        }
    }

    override fun unregisterWindowClient(client: IWindowClient?) {
        runMain {
            client?.let { windowClients.remove(it.asBinder()) }
        }
    }

    override fun setWindowSurface(displayId: Int, surface: Surface?) {
        log(TAG, "setWindowSurface display=$displayId surface=${surface != null}")
        runMain {
            sessions[displayId]?.let { session ->
                session.virtualDisplay.surface = surface
            }
            // Now that the surface is attached, it is safe to start/move the app onto the
            // VirtualDisplay.  Doing this earlier would leave the VD surface-less which causes it
            // to mirror Display 0 — producing the "duplicated screen" and duplicate-touch crashes.
            if (surface != null) {
                pendingStartCmds.remove(displayId)?.also { cmd ->
                    cmd.startAuto(displayId)
                    // Eagerly seed displayPackages with the starting package or tasks on displayId
                    val pkgs = displayPackages.getOrPut(displayId) { ConcurrentHashMap.newKeySet() }
                    val cmdUserId = cmd.userId
                    if (cmdUserId != null) {
                        cmd.componentName?.packageName?.let { pkgs.add(DisplayApp(it, cmdUserId)) }
                    }
                    runCatching {
                        Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(displayId).forEach { task ->
                            taskDisplayMap[task.taskId] = displayId
                            task.topActivity?.packageName?.let { pkgs.add(DisplayApp(it, task.getObjectAs("userId"))) }
                            task.baseActivity?.packageName?.let { pkgs.add(DisplayApp(it, task.getObjectAs("userId"))) }
                        }
                    }
                    log(TAG, "setWindowSurface display=$displayId seeded packages=$pkgs (cmd=$cmd)")
                }
            }
        }
    }

    override fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, dpi: Int) {
        runMain {
            val session = sessions[displayId] ?: return@runMain
            // DisplayManagerService throws IllegalArgumentException for a non-positive size, and
            // the throw happens on the system_server main thread: one bad frame from the window
            // process soft-rebooted the phone. Never pass it on.
            if (width <= 0 || height <= 0 || dpi <= 0) {
                log(TAG, "resizeVirtualDisplay display=$displayId rejected ${width}x$height@$dpi")
                return@runMain
            }
            if (session.width == width && session.height == height && session.dpi == dpi) {
                log(TAG, "resizeVirtualDisplay display=$displayId unchanged ${width}x$height@$dpi")
                return@runMain
            }
            log(
                TAG,
                "resizeVirtualDisplay display=$displayId " +
                    "${session.width}x${session.height}@${session.dpi} -> ${width}x$height@$dpi"
            )
            session.width = width
            session.height = height
            session.dpi = dpi
            runCatching { session.virtualDisplay.resize(width, height, dpi) }
                .onFailure { log(TAG, "resizeVirtualDisplay display=$displayId failed", it) }
        }
    }

    override fun injectMotionEvent(displayId: Int, event: MotionEvent) {
        if (displayId <= 0) return
        val token = Binder.clearCallingIdentity()
        try {
            val newEvent = MotionEvent.obtain(event)
            newEvent.invokeMethod("setDisplayId", args(displayId), argTypes(Integer.TYPE))
            Instances.inputManager.injectInputEvent(newEvent, 0)
            newEvent.recycle()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun injectKeyEvent(displayId: Int, keyCode: Int) {
        if (displayId <= 0) return
        val token = Binder.clearCallingIdentity()
        try {
            val now = SystemClock.uptimeMillis()
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                val event = KeyEvent(now, now, action, keyCode, 0).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                    invokeMethod("setDisplayId", args(displayId), argTypes(Integer.TYPE))
                }
                Instances.inputManager.injectInputEvent(event, 0)
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun moveToFullscreen(displayId: Int) {
        val token = Binder.clearCallingIdentity()
        try {
            runMain {
                getTopRootTask(displayId)?.let { task ->
                    moveTaskToMainDisplay(task.taskId)
                }
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /**
     * Parks the app task on [displayId] at the back of its display. The activity stops drawing
     * while its process and any media service keep running: the real background minimize, as
     * opposed to hiding the overlay, which leaves the app rendering. The task id is remembered
     * so [restoreTask] can resume the same activity instead of relaunching it.
     */
    override fun backgroundTask(displayId: Int) {
        runMain {
            val session = sessions[displayId] ?: return@runMain
            if (session.backgroundedTaskId >= 0) {
                log(TAG, "backgroundTask display=$displayId already parked task=${session.backgroundedTaskId}")
                return@runMain
            }
            var parked = false
            val token = Binder.clearCallingIdentity()
            try {
                val taskInfo = getTopRootTask(displayId)
                if (taskInfo == null) {
                    log(TAG, "backgroundTask display=$displayId no visible task")
                    return@runMain
                }
                val task = windowTask(taskInfo.taskId)
                if (task == null) {
                    log(TAG, "backgroundTask display=$displayId task=${taskInfo.taskId} not found")
                    return@runMain
                }
                // Park before the move: the home task reaches the front as a result of it and
                // notifyTaskUpdated must ignore that event instead of retitling the window.
                session.backgroundedTaskId = taskInfo.taskId
                val moved = runCatching {
                    callMethod(task, "moveToBack", "yamf-background", null)
                }.onFailure {
                    log(TAG, "backgroundTask display=$displayId moveToBack failed", it)
                }.isSuccess
                if (!moved) session.backgroundedTaskId = -1
                parked = moved
                log(
                    TAG,
                    "backgroundTask display=$displayId task=${taskInfo.taskId} " +
                        "top=${taskInfo.topActivity?.packageName} moveToBack=$moved"
                )
            } finally {
                Binder.restoreCallingIdentity(token)
            }
            if (parked) {
                delay(600)
                dumpDisplayTasks(displayId, "after background")
            }
        }
    }

    /** Brings the parked task back to the front so its activity resumes where it left off. */
    override fun restoreTask(displayId: Int) {
        runMain {
            val session = sessions[displayId] ?: return@runMain
            val taskId = session.backgroundedTaskId
            if (taskId < 0) return@runMain
            // Clear before the move so the app's own task-moved-to-front event updates the
            // window title/icon again.
            session.backgroundedTaskId = -1
            val token = Binder.clearCallingIdentity()
            try {
                val task = windowTask(taskId)
                var moved = false
                if (task != null) {
                    // Task.moveToFront(String) is package-private and the two-argument overload
                    // is stripped by R8 on this ROM, so pass exactly one argument.
                    moved = runCatching {
                        callMethod(task, "moveToFront", "yamf-restore")
                    }.onFailure {
                        log(TAG, "restoreTask display=$displayId moveToFront failed", it)
                    }.isSuccess
                }
                if (!moved) {
                    moved = runCatching {
                        Instances.activityManager.moveTaskToFront(taskId, 0)
                        true
                    }.onFailure {
                        log(TAG, "restoreTask display=$displayId activityManager fallback failed", it)
                    }.getOrDefault(false)
                }
                if (!moved) {
                    // Last resort: re-adding the task to its own display puts it back on top.
                    moved = runCatching {
                        Instances.activityTaskManager.moveRootTaskToDisplay(taskId, displayId)
                        true
                    }.onFailure {
                        log(TAG, "restoreTask display=$displayId fallback failed", it)
                    }.getOrDefault(false)
                }
                log(TAG, "restoreTask display=$displayId task=$taskId moved=$moved")
            } finally {
                Binder.restoreCallingIdentity(token)
            }
            delay(400)
            dumpDisplayTasks(displayId, "after restore")
        }
    }

    /** The system's Task object for [taskId], or null when it is gone. */
    private fun windowTask(taskId: Int): Any? = runCatching {
        val windowManagerService = getObjectField(activityManagerService, "mWindowManager")
        val root = getObjectField(windowManagerService, "mRoot")
        callMethod(root, "anyTaskForId", taskId)
    }.onFailure {
        log(TAG, "windowTask: lookup failed for task=$taskId", it)
    }.getOrNull()

    /**
     * Activity type of a task, or null when this ROM hides the accessor. A display's home task
     * has no base intent: ATMS.removeTask() throws an NPE on it and the half-finished removal
     * leaves the display's insets state inconsistent. Never finish one by hand.
     */
    private fun taskActivityType(taskId: Int): Int? {
        val task = windowTask(taskId) ?: return null
        runCatching { callMethod(task, "getActivityType") as? Int }.getOrNull()?.let { return it }
        val isHome = runCatching { callMethod(task, "isActivityTypeHome") as? Boolean }.getOrNull()
        return if (isHome == true) ACTIVITY_TYPE_HOME else null
    }

    private fun isSystemTask(activityType: Int?): Boolean =
        activityType == ACTIVITY_TYPE_HOME || activityType == ACTIVITY_TYPE_RECENTS

    /** Logs every root task on [displayId] so background/restore effects are verifiable. */
    private fun dumpDisplayTasks(displayId: Int, reason: String) {
        val token = Binder.clearCallingIdentity()
        try {
            Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(displayId).forEach { task ->
                log(
                    TAG,
                    "tasks $reason display=$displayId task=${task.taskId} " +
                        "visible=${task.visible} top=${task.topActivity?.packageName}"
                )
            }
        } catch (t: Throwable) {
            log(TAG, "tasks $reason display=$displayId dump failed", t)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun setWindowState(displayId: Int, state: Int) {
        sessions[displayId]?.windowState = state
    }

    /**
     * Sends every window's package + state to the sidebar. The manager app cannot see the
     * VirtualDisplay sessions, so this is how it knows which apps are running, minimized or
     * parked in the background.
     */
    override fun getWindowStates(callback: IWindowStateCallback) {
        runMain {
            runCatching {
                sessions.forEach { (displayId, session) ->
                    val state = session.windowState
                    displayPackages[displayId]?.forEach { app ->
                        callback.onWindowState(app.packageName, state)
                    }
                }
            }.onFailure {
                log(TAG, "getWindowStates failed", it)
            }
            runCatching { callback.onFinished() }
                .onFailure { log(TAG, "getWindowStates: onFinished failed", it) }
        }
    }

    /**
     * Moves a task that is leaving a virtual display onto the main display and puts it back in
     * fullscreen mode.
     *
     * moveRootTaskToDisplay alone keeps the task's freeform windowing mode, so the app is left
     * on the home screen at its floating-window size with no chrome. The launcher then reuses
     * that task instead of opening the app normally, and the app looks broken until the task is
     * cleared. WindowManagerService.setWindowingMode is the call ATMS used to expose as
     * setTaskWindowingMode; it reparents the task into the display's fullscreen root task.
     */
    private fun moveTaskToMainDisplay(taskId: Int) {
        val token = Binder.clearCallingIdentity()
        try {
            runCatching {
                Instances.activityTaskManager.moveRootTaskToDisplay(taskId, 0)
            }.onFailure {
                log(TAG, "moveTaskToMainDisplay: move failed for task=$taskId", it)
            }
            val mode = runCatching {
                val windowManagerService = getObjectField(activityManagerService, "mWindowManager")
                val root = getObjectField(windowManagerService, "mRoot")
                val task = callMethod(root, "anyTaskForId", taskId)
                callMethod(task, "setWindowingMode", WINDOWING_MODE_FULLSCREEN)
                callMethod(task, "getWindowingMode") as? Int
            }.onFailure {
                log(TAG, "moveTaskToMainDisplay: could not restore fullscreen for task=$taskId", it)
            }.getOrNull()
            log(TAG, "moveTaskToMainDisplay: task=$taskId -> display 0, windowingMode=$mode")
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun destroyWindow(displayId: Int) {
        // Display 0 is the phone. Tearing it down would finish every task the user has open.
        if (displayId <= 0) {
            log(TAG, "destroyWindow: refusing display=$displayId")
            return
        }
        runMain {
            // The task-removal callback can run while this teardown is in progress.
            // Ignore it here: this method owns the release of the session and window.
            if (!closingDisplays.add(displayId)) {
                log(TAG, "destroyWindow: display=$displayId already closing")
                return@runMain
            }
            try {
                runCatching {
                    pendingStartCmds.remove(displayId)
                    displayPackages.remove(displayId)
                    // Closing a window means closing the app: finish the root tasks that
                    // were created for it. If Android refuses to finish one, move it back
                    // to the main display instead of releasing the VirtualDisplay with a
                    // live task on it; an orphaned task blocks later windows.
                    val token = Binder.clearCallingIdentity()
                    try {
                        Instances.activityTaskManager.getAllRootTaskInfosOnDisplay(displayId)
                            .forEach { task ->
                                val activityType = taskActivityType(task.taskId)
                                if (isSystemTask(activityType)) {
                                    // The display's own home/recents task. Finishing it by hand
                                    // throws inside ATMS and corrupts the insets state; the
                                    // display teardown below finishes it instead.
                                    log(
                                        TAG,
                                        "destroyWindow: display=$displayId task=${task.taskId} " +
                                            "activityType=$activityType is home/recents, leaving it"
                                    )
                                    return@forEach
                                }
                                val removed = runCatching {
                                    Instances.activityTaskManager.removeTask(task.taskId)
                                }.getOrElse { e ->
                                    log(TAG, "destroyWindow: removeTask failed for task=${task.taskId}", e)
                                    false
                                }
                                log(
                                    TAG,
                                    "destroyWindow: display=$displayId task=${task.taskId} " +
                                        "activityType=$activityType removed=$removed"
                                )
                                if (!removed) {
                                    log(TAG, "destroyWindow: task=${task.taskId} not removed, moving to display 0")
                                    runCatching {
                                        moveTaskToMainDisplay(task.taskId)
                                    }.onFailure {
                                        log(TAG, "destroyWindow: fallback move failed for task=${task.taskId}", it)
                                    }
                                }
                            }
                    } finally {
                        Binder.restoreCallingIdentity(token)
                    }
                }.onFailure {
                    log(TAG, "destroyWindow: failed to finish tasks", it)
                }
            } finally {
                runCatching { sessions.remove(displayId)?.release() }
                    .onFailure { log(TAG, "destroyWindow: failed to release display=$displayId", it) }
                runCatching { removeWindow(displayId) }
                    .onFailure { log(TAG, "destroyWindow: failed to remove window=$displayId", it) }
                closingDisplays.remove(displayId)
            }
        }
    }

    override fun windowMovedToTop(displayId: Int) {
        runMain {
            moveToTop(displayId)
        }
    }

    /**
     * Shows the keyboard inside the window on [displayId].
     *
     * Apps in a virtual display only get an IME when the display's policy is LOCAL, and some
     * of them never ask for it even then. Flip the policy for this window, then ask
     * InputMethodManagerService (in-process, so no permission or uid check) to show the input
     * for the display's focused window.
     */
    override fun showKeyboard(displayId: Int) {
        runCatching {
            (Instances.windowManager as WindowManagerHidden)
                .setDisplayImePolicy(displayId, WindowManagerHidden.DISPLAY_IME_POLICY_LOCAL)
        }.onFailure { log(TAG, "showKeyboard: ime policy failed for display=$displayId", it) }

        runCatching {
            val binder = ServiceManager.getService("input_method") ?: return@runCatching
            val descriptor = binder.interfaceDescriptor ?: return@runCatching
            val imms = binder.queryLocalInterface(descriptor) ?: return@runCatching
            val token = focusedWindowToken(displayId) ?: run {
                val curClient = getObjectField(imms, "mCurClient") ?: return@runCatching
                (getObjectField(curClient, "client") as? android.os.IInterface)?.asBinder()
            } ?: return@runCatching
            callMethod(imms, "showCurrentInputLocked", token, null, 0, 0, null, 0)
            log(TAG, "showKeyboard: asked IMMS on display=$displayId")
        }.onFailure { log(TAG, "showKeyboard failed for display=$displayId", it) }
    }

    /** Window token of the window that currently has input focus on [displayId]. */
    private fun focusedWindowToken(displayId: Int): IBinder? = runCatching {
        val windowManagerService = getObjectField(activityManagerService, "mWindowManager")
        val root = getObjectField(windowManagerService, "mRoot")
        val displayContent = callMethod(root, "getDisplayContent", displayId)
        val focus = getObjectField(displayContent, "mCurrentFocus")
        (getObjectField(focus, "mClient") as? android.os.IInterface)?.asBinder()
    }.getOrNull()

    private val OpenInYAMFBroadcastReceiver: BroadcastReceiver.(Context, Intent) -> Unit =
        { _: Context, intent: Intent ->
            val taskId = intent.getIntExtra(EXTRA_TASK_ID, 0)
            val componentName =
                intent.getParcelableExtra(EXTRA_COMPONENT_NAME, ComponentName::class.java)
            val userId = intent.getIntExtra(EXTRA_USER_ID, 0)
            val source = intent.getIntExtra(EXTRA_SOURCE, SOURCE_UNSPECIFIED)
            createWindow(StartCmd(componentName, userId, taskId))

            if (source == SOURCE_RECENT && config.recentBackHome) {
                val down = KeyEvent(
                    SystemClock.uptimeMillis(),
                    SystemClock.uptimeMillis(),
                    KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_HOME,
                    0
                ).apply {
                    this.source = InputDevice.SOURCE_KEYBOARD
                    this.invokeMethod("setDisplayId", args(0), argTypes(Integer.TYPE))
                }
                Instances.inputManager.injectInputEvent(down, 0)
                val up = KeyEvent(
                    SystemClock.uptimeMillis(),
                    SystemClock.uptimeMillis(),
                    KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_HOME,
                    0
                ).apply {
                    this.source = InputDevice.SOURCE_KEYBOARD
                    this.invokeMethod("setDisplayId", args(0), argTypes(Integer.TYPE))
                }
                Instances.inputManager.injectInputEvent(up, 0)
            }
        }

    /** Window-process lines (that uid keeps no logcat on this ROM) go to the module log file. */
    override fun logLine(line: String) {
        log("reYAMF_Window", line)
    }
}
