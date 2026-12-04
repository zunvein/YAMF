package com.mja.reyamf.xposed.hook

import android.content.Intent
import android.content.pm.IPackageManager
import android.os.IBinder
import android.os.SystemClock
import com.mja.reyamf.BuildConfig
import com.mja.reyamf.xposed.compat.findAllMethods
import com.mja.reyamf.xposed.compat.findMethod
import com.mja.reyamf.xposed.compat.getIntField
import com.mja.reyamf.xposed.compat.hookAfter
import com.mja.reyamf.xposed.compat.hookBefore
import com.mja.reyamf.xposed.compat.loadClass
import com.mja.reyamf.xposed.services.UserService
import com.mja.reyamf.xposed.services.YAMFManager
import com.mja.reyamf.xposed.utils.log
import com.qauxv.util.Initiator
import io.github.libxposed.api.XposedInterface
import kotlin.concurrent.thread


object HookSystem {
    private const val TAG = "reYAMF_HookSystem"

    fun install(classLoader: ClassLoader) {
        log(TAG, "xposed init")
        log(TAG, "buildtype: ${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}) ${BuildConfig.BUILD_TYPE}")
        Initiator.init(classLoader)
        ActivityStarterHook.install(classLoader)

        var serviceManagerHook: XposedInterface.HookHandle? = null
        serviceManagerHook = loadClass("android.os.ServiceManager", classLoader).findMethod {
            name == "addService"
        }.hookBefore { param ->
            if (param.args[0] == "package") {
                serviceManagerHook?.unhook()
                val pms = param.args[1] as IPackageManager
                log(TAG, "Got pms: $pms")
                thread {
                    runCatching {
                        UserService.register(pms)
                        log(TAG, "UserService started")
                    }.onFailure {
                        log(TAG, "UserService failed to start", it)
                    }
                }
            }
        }

        var activityManagerServiceSystemReadyHook: XposedInterface.HookHandle? = null
        activityManagerServiceSystemReadyHook =
            loadClass("com.android.server.am.ActivityManagerService", classLoader)
                .findMethod { name == "systemReady" }
                .hookAfter {
                    activityManagerServiceSystemReadyHook?.unhook()
                    YAMFManager.activityManagerService = it.thisObject!!
                    YAMFManager.systemReady()
                    log(TAG, "system ready")
                }

        runCatching {
            loadClass("com.android.server.am.ActivityManagerService", classLoader)
                .findMethod { name == "checkBroadcastFromSystem" }
                .hookBefore {
                    val intent = it.args[0] as Intent
                    if (intent.action == HookLauncher.ACTION_RECEIVE_LAUNCHER_CONFIG)
                        it.result = Unit
                }
        }.onFailure {
            log(TAG, "ActivityManagerService checkBroadcastFromSystem fail")
        }

        runCatching {
            loadClass("com.android.server.am.BroadcastController", classLoader)
                .findMethod { name == "checkBroadcastFromSystem" }
                .hookBefore {
                    val intent = it.args[0] as Intent
                    if (intent.action == HookLauncher.ACTION_RECEIVE_LAUNCHER_CONFIG)
                        it.result = Unit
                }
        }.onFailure {
            log(TAG, "BroadcastController checkBroadcastFromSystem fail")
        }

        try {
            loadClass("com.android.server.wm.InputMonitor", classLoader)
                .findAllMethods {
                    name == "requestFocus" &&
                        parameterTypes[0] == IBinder::class.java &&
                        parameterTypes[1] == String::class.java
                }
                .hookBefore { param ->
                    val displayId = getIntField(param.thisObject, "mDisplayId")
                    YAMFManager.currentDisplayId = displayId
                }
        } catch (e: Throwable) {
            log(TAG, "Error hooking requestFocus: ${e.message}", e)
        }

        installInsetsControlGuard(classLoader)
    }

    private var droppedControls = 0
    private var lastControlLog = 0L

    /**
     * Android 14's InsetsStateController can hand out control arrays that contain null
     * entries. Its empty IME control target dereferences every element, and
     * [InsetsStateController.notifyPendingInsetsControlChanged] runs that loop inline on the
     * calling thread when no surface transaction is being prepared. The NPE therefore escapes
     * through IWindowSession.relayout / remove (killing SystemUI and our window) and, when the
     * crash dialog is added on the UI thread, takes system_server down: the phone soft-reboots.
     *
     * A null element means "this provider has no control for this target", so dropping it is
     * what the callers want; the array type has to be preserved for the caller's cast.
     */
    private fun installInsetsControlGuard(classLoader: ClassLoader) {
        runCatching {
            loadClass("com.android.server.wm.InsetsStateController", classLoader)
                .findMethod { name == "getControlsForDispatch" }
                .hookAfter { param ->
                    val controls = param.result as? Array<*> ?: return@hookAfter
                    if (controls.none { it == null }) return@hookAfter
                    val kept = controls.filterNotNull()
                    val typed = java.lang.reflect.Array.newInstance(
                        controls.javaClass.componentType,
                        kept.size
                    )
                    kept.forEachIndexed { index, control ->
                        java.lang.reflect.Array.set(typed, index, control)
                    }
                    param.result = typed
                    reportDroppedControls(controls.size - kept.size)
                }
            log(TAG, "InsetsStateController guard installed")
        }.onFailure {
            log(TAG, "InsetsStateController guard not installed", it)
        }
    }

    private fun reportDroppedControls(count: Int) {
        droppedControls += count
        val now = SystemClock.elapsedRealtime()
        if (now - lastControlLog < 10_000L) return
        lastControlLog = now
        log(TAG, "insets: dropped $droppedControls null control(s)")
        droppedControls = 0
    }
}
