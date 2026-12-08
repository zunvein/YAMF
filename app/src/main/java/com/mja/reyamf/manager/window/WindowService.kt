package com.mja.reyamf.manager.window

import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.mja.reyamf.manager.services.YAMFManagerProxy
import com.mja.reyamf.xposed.IWindowClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedDeque

class WindowService : LifecycleService() {

    companion object {
        const val TAG = "reYAMF_WindowService"

        @Volatile
        private var instance: WindowService? = null

        /**
         * Display ids of hidden windows, oldest first. A double-tap on the edge pill restores
         * the most recent one, so hide/show must keep this list in order.
         */
        private val hiddenOrder = ConcurrentLinkedDeque<Int>()

        fun noteWindowHidden(displayId: Int) {
            hiddenOrder.remove(displayId)
            hiddenOrder.addLast(displayId)
        }

        fun noteWindowShown(displayId: Int) {
            hiddenOrder.remove(displayId)
        }

        /** Brings back the last minimized/backgrounded window; false when none is hidden. */
        fun revealLastHidden(): Boolean {
            val service = instance ?: return false
            while (true) {
                val displayId = hiddenOrder.pollLast() ?: return false
                val window = service.activeWindows[displayId] ?: continue
                if (window.revealIfHidden()) return true
            }
        }

        /** Screen y ranges of the collapsed icons on [onRight], excluding [exceptDisplayId]. */
        fun collapsedIconRanges(exceptDisplayId: Int, onRight: Boolean): List<IntRange> {
            val service = instance ?: return emptyList()
            return service.activeWindows.values
                .filter { it.displayId != exceptDisplayId }
                .mapNotNull { it.collapsedIconRange(onRight) }
        }

        /**
         * Puts every pinned window back on top. A window is its own overlay and only changes
         * its z-order by being re-added, so a pinned window has to be re-raised every time
         * another window comes to the front.
         */
        fun raisePinnedWindows(exceptDisplayId: Int) {
            val service = instance ?: return
            val pinned = service.activeWindows.values
                .filter { it.displayId != exceptDisplayId && it.isPinned }
            if (pinned.isEmpty()) return
            Handler(Looper.getMainLooper()).post {
                pinned.forEach { it.raiseOverlay() }
            }
        }
        /**
         * Closes the window running [packageName] and runs its normal teardown, so an app that got
         * stuck on a dead display can be opened from the launcher again. False when none runs it.
         */
        fun closeWindowForPackage(packageName: String): Boolean {
            val service = instance ?: return false
            val window = service.activeWindows.values
                .firstOrNull { it.packageName == packageName } ?: return false
            Handler(Looper.getMainLooper()).post { window.performClose() }
            return true
        }
    }

    private val activeWindows = mutableMapOf<Int, AppWindow>()

    private val displayManager by lazy { getSystemService(DISPLAY_SERVICE) as DisplayManager }

    /**
     * Screen off: a window the user minimized keeps rendering for nothing. Park those in the
     * background so the activity stops until the window is restored. Visible windows are left
     * alone; the user is still looking at them.
     */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.action != Intent.ACTION_SCREEN_OFF) return
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows.values.forEach { it.onScreenOff() }
            }
        }
    }

    /**
     * The chrome lives on the default display, so its orientation follows the phone, not the
     * virtual display. rotate() ignores repeats, so every display change is safe to forward.
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || isServiceDestroyed) return
            val rotation = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: return
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows.values.forEach { it.rotate(rotation) }
            }
        }
    }
    private var isRegistered = false
    @Volatile
    private var isServiceDestroyed = false

    /**
     * Second rotation trigger. The default display's DisplayListener did not fire on every
     * portrait→landscape flip on the test phone, so a window kept its portrait size in
     * landscape. Every process gets onConfigurationChanged for a rotation, so this catches it.
     */
    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            if (isServiceDestroyed) return
            // Use the configuration that came with the callback: the Display object can still
            // report the old rotation at this point, which is why a flip was silently skipped.
            val rotation = if (newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                Surface.ROTATION_90
            } else {
                Surface.ROTATION_0
            }
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows.values.forEach { it.rotate(rotation) }
            }
        }

        override fun onLowMemory() {}
    }

    private val serviceConnectedListener: () -> Unit = {
        if (!isRegistered && !isServiceDestroyed && YAMFManagerProxy.asBinder() != null) {
            runCatching {
                YAMFManagerProxy.registerWindowClient(windowClient)
                isRegistered = true
                Log.d(TAG, "WindowClient registered successfully")
            }.onFailure { e ->
                Log.e(TAG, "Failed to register WindowClient", e)
            }
        }
    }

    private val windowClient = object : IWindowClient.Stub() {
        override fun onWindowCreated(displayId: Int, windowConfig: Bundle) {
            if (isServiceDestroyed) {
                throw IllegalStateException("WindowService is destroyed")
            }
            lifecycleScope.launch(Dispatchers.Main) {
                if (isServiceDestroyed || activeWindows.containsKey(displayId)) return@launch
                Log.d(TAG, "onWindowCreated: displayId=$displayId")
                val appWindow = AppWindow(
                    context = this@WindowService,
                    displayId = displayId,
                    configBundle = windowConfig,
                    onDestroyCallback = { id ->
                        activeWindows.remove(id)
                        Log.d(TAG, "Window $id removed. Remaining: ${activeWindows.size}")
                    }
                )
                activeWindows[displayId] = appWindow
            }
        }

        override fun onTaskUpdated(displayId: Int, taskData: Bundle) {
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows[displayId]?.updateTask(taskData)
            }
        }

        override fun onTaskRemoved(displayId: Int) {
            Log.d(TAG, "onTaskRemoved: displayId=$displayId")
            lifecycleScope.launch(Dispatchers.Main) {
                // The app's task is gone; let the window fade out instead of vanishing.
                activeWindows[displayId]?.performClose()
            }
        }

        override fun onRotationChanged(displayId: Int, rotation: Int) {
            // This watcher reports the *virtual display's* rotation, and the app inside can flip
            // it whenever it likes. Feeding that back into the window size made the two chase
            // each other (resize -> rotate -> resize ...) forever once a window got close to
            // square. Only the phone's rotation may reshape a window; the default-display
            // listener above already does that.
            val phoneRotation = displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.rotation
            if (phoneRotation == null || phoneRotation != rotation) {
                Log.d(TAG, "ignoring display $displayId rotation=$rotation (phone=$phoneRotation)")
                return
            }
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows[displayId]?.rotate(rotation)
            }
        }

        override fun onTopDisplayChanged(topDisplayId: Int) {
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows.values.forEach { it.onTopDisplayChanged(topDisplayId) }
            }
        }

        override fun onResetAllWindow() {
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows.values.forEach { it.resetWindow() }
            }
        }

        override fun onRestoreRequested(displayId: Int) {
            lifecycleScope.launch(Dispatchers.Main) {
                // Not just showWindow(): a collapsed window is not hidden, and the dock has to be
                // able to bring it back too.
                activeWindows[displayId]?.revealForDock()
            }
        }

        override fun onRequestedOrientation(displayId: Int, shape: Int) {
            lifecycleScope.launch(Dispatchers.Main) {
                activeWindows[displayId]?.applyRequestedShape(shape)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        instance = this
        YAMFManagerProxy.addServiceConnectedListener(serviceConnectedListener)
        runCatching {
            displayManager.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        }.onFailure { Log.w(TAG, "display listener failed", it) }
        runCatching { application.registerComponentCallbacks(configCallbacks) }
            .onFailure { Log.w(TAG, "config callback failed", it) }
        runCatching {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        }.onFailure { Log.w(TAG, "screen off receiver failed", it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!isRegistered) {
            serviceConnectedListener()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        if (instance === this) instance = null
        runCatching { displayManager.unregisterDisplayListener(displayListener) }
        runCatching { application.unregisterComponentCallbacks(configCallbacks) }
        runCatching { unregisterReceiver(screenOffReceiver) }
        YAMFManagerProxy.removeServiceConnectedListener(serviceConnectedListener)
        runCatching {
            if (isRegistered) {
                YAMFManagerProxy.unregisterWindowClient(windowClient)
                isRegistered = false
            }
        }
        val windowsToDestroy = activeWindows.values.toList()
        windowsToDestroy.forEach { it.onDestroy() }
        activeWindows.clear()
        super.onDestroy()
    }
}
