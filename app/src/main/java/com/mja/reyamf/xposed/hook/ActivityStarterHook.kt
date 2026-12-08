package com.mja.reyamf.xposed.hook

import android.app.ActivityManager
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.IPackageManagerHidden
import android.content.pm.PackageManager
import android.content.pm.PackageManagerHidden
import android.os.Binder
import android.os.Bundle
import android.os.UserHandle
import android.view.Display
import com.mja.reyamf.common.runMain
import com.mja.reyamf.xposed.compat.XpParam
import com.mja.reyamf.xposed.compat.argTypes
import com.mja.reyamf.xposed.compat.args
import com.mja.reyamf.xposed.compat.callMethod
import com.mja.reyamf.xposed.compat.getIntField
import com.mja.reyamf.xposed.compat.getObjectField
import com.mja.reyamf.xposed.compat.hookBefore
import com.mja.reyamf.xposed.compat.invokeMethod
import com.mja.reyamf.xposed.compat.loadClass
import com.mja.reyamf.xposed.compat.newInstance
import com.mja.reyamf.xposed.services.YAMFManager
import com.mja.reyamf.xposed.utils.Instances
import com.mja.reyamf.xposed.utils.getActivityInfoCompat
import com.mja.reyamf.xposed.utils.log

/**
 * Intercepts activity launches BEFORE they execute and redirects them to an active
 * reYAMF freeform window if — and ONLY if — the target package is already running on one
 * of reYAMF's virtual displays.
 *
 * Strategy: hookBefore ActivityStarter.execute():
 *   • Inspects mRequest BEFORE execution (note: afterHookedMethod cannot be used reliably
 *     because ActivityStarter.finally { onExecutionComplete() } resets mRequest to nulls).
 *   • When the target package AND user match an active reYAMF virtual display and the launch
 *     isn't already targeting that display, ABORTS/KILLS the original launch (`param.result = START_ABORTED`)
 *     and relaunches the cloned Intent directly targeting `launchDisplayId = targetDisplayId`.
 *   • Never touches a launch whose source activity already lives on that same display: in-app
 *     navigation (a story tag opening a profile) must keep its caller task, its
 *     startActivityForResult contract and its ActivityOptions. The framework keeps such a
 *     launch on the source display by itself.
 *   • Uses a ThreadLocal [relaunching] flag so our synchronous relaunch passes through untouched.
 */
object ActivityStarterHook {
    private const val TAG = "reYAMF_IntentRedirect"

    /** Intent.CATEGORY_SECONDARY_HOME; the constant is hidden in the public SDK. */
    private const val CATEGORY_SECONDARY_HOME = "android.intent.category.SECONDARY_HOME"

    /** YAMF's empty home, used instead of com.android.launcher3 on every virtual display. */
    private const val HOME_PACKAGE = "com.mja.reyamf"
    private const val HOME_ACTIVITY = "com.mja.reyamf.manager.window.DisplayHomeActivity"

    /**
     * ActivityManager.START_ABORTED (positive 102 in AOSP, fallback 102).
     * Returning a non-negative START_* code aborts the ActivityStarter without causing
     * Instrumentation.checkStartActivityResult() in the caller to throw an exception.
     */
    private val startAbortedCode: Int by lazy {
        runCatching {
            ActivityManager::class.java.getField("START_ABORTED").getInt(null)
        }.getOrElse {
            102
        }
    }

    /**
     * Set while we synchronously re-launch an intercepted intent from systemContext,
     * so the relaunched call passes straight through this hook untouched.
     */
    private val relaunching = ThreadLocal<Boolean>()

    fun install(classLoader: ClassLoader) {
        log(TAG, "Installing ActivityStarterHook (START_ABORTED=$startAbortedCode)")

        installRecentsHook(classLoader)

        // Preferred: ActivityStarter.execute() — covers every launch path
        val installedStarter = runCatching {
            val starterClass = loadClass("com.android.server.wm.ActivityStarter", classLoader)
            val executeMethod = starterClass.declaredMethods.firstOrNull { m ->
                m.name == "execute" && m.parameterTypes.isEmpty()
            }
            if (executeMethod != null) {
                executeMethod.hookBefore { param ->
                    runCatching { onExecuteBefore(param) }.onFailure {
                        log(TAG, "hook error in onExecuteBefore: ${it.message}", it)
                    }
                }
                log(TAG, "Hooked ActivityStarter.execute() [before]")
                true
            } else {
                log(TAG, "ActivityStarter.execute() not found, will try fallback")
                false
            }
        }.getOrDefault(false)

        if (installedStarter) return

        // Fallback: hook startActivityAsUser on ATMS
        runCatching {
            val atmsClass = loadClass("com.android.server.wm.ActivityTaskManagerService", classLoader)
            val method = atmsClass.declaredMethods.firstOrNull { m ->
                m.name == "startActivityAsUser" &&
                        m.parameterTypes.any { it == Intent::class.java }
            }
            if (method != null) {
                method.hookBefore { param ->
                    runCatching { onStartActivityAsUserBefore(param) }.onFailure {
                        log(TAG, "fallback hook error: ${it.message}", it)
                    }
                }
                log(TAG, "Hooked ATMS.startActivityAsUser() [before, fallback]")
            } else {
                log(TAG, "No suitable ATMS.startActivityAsUser overload found")
            }
        }.onFailure {
            log(TAG, "Failed to install fallback hook", it)
        }
    }

    // -------------------------------------------------------------------------
    // Before-hook for ActivityStarter.execute()
    // -------------------------------------------------------------------------

    private fun onExecuteBefore(param: XpParam) {
        if (!YAMFManager.isReady) return

        val starter = param.thisObject ?: return
        val request = runCatching {
            getObjectField(starter, "mRequest")
        }.getOrNull() ?: return

        val intent = runCatching {
            getObjectField(request, "intent") as? Intent
        }.getOrNull() ?: return

        val callingPackage = runCatching {
            getObjectField(request, "callingPackage") as? String
        }.getOrNull()

        val userId = runCatching {
            getIntField(request, "userId")
        }.getOrDefault(0)

        val requestActivityInfo = runCatching {
            getObjectField(request, "activityInfo") as? ActivityInfo
        }.getOrNull()

        val safeOptions = runCatching {
            getObjectField(request, "activityOptions")
        }.getOrNull()

        val existingLaunchDisplayId = extractLaunchDisplayId(safeOptions)

        handleLaunch(
            param = param,
            intent = intent,
            callingPackage = callingPackage,
            userId = userId,
            requestActivityInfo = requestActivityInfo,
            existingLaunchDisplayId = existingLaunchDisplayId,
            sourceTag = "execute",
            sourceStarter = starter
        )
    }

    // -------------------------------------------------------------------------
    // Before-hook for ATMS.startActivityAsUser() fallback
    // -------------------------------------------------------------------------

    private fun onStartActivityAsUserBefore(param: XpParam) {
        if (!YAMFManager.isReady) return
        val intent = param.args.firstOrNull { it is Intent } as? Intent ?: return
        val callingPackage = param.args.getOrNull(1) as? String
        handleLaunch(
            param = param,
            intent = intent,
            callingPackage = callingPackage,
            userId = 0,
            requestActivityInfo = null,
            existingLaunchDisplayId = null,
            sourceTag = "atms",
            sourceStarter = null
        )
    }

    // -------------------------------------------------------------------------
    // Core decision, kill, and relaunch logic
    // -------------------------------------------------------------------------

    private fun handleLaunch(
        param: XpParam,
        intent: Intent,
        callingPackage: String?,
        userId: Int,
        requestActivityInfo: ActivityInfo?,
        existingLaunchDisplayId: Int?,
        sourceTag: String,
        sourceStarter: Any?
    ) {
        val activeSessions = YAMFManager.hasActiveSessions()

        if (relaunching.get() == true) {
            if (activeSessions) {
                log(TAG, "[$sourceTag] RELAUNCH pass-through: intent=$intent launchDisplayId=$existingLaunchDisplayId")
            }
            return
        }

        // Every new VirtualDisplay asks for a home activity. Replace the system's choice
        // (com.android.launcher3 here) with YAMF's own empty home before anything else runs.
        // This is checked before hasActiveSessions(): the display-added callback can reach us
        // before createWindow() has registered the session, and the display name is enough
        // proof that the display is ours.
        if (intent.hasCategory(CATEGORY_SECONDARY_HOME)) {
            handleSecondaryHome(param, intent, userId, existingLaunchDisplayId, sourceTag)
            return
        }

        if (!activeSessions) return

        val (resolvedInfo, targetPackage, pkgSource) = resolveTarget(intent, userId, requestActivityInfo)

        log(
            TAG,
            "[$sourceTag] caller=$callingPackage uid=${Binder.getCallingUid()} userId=$userId " +
                "targetPkg=$targetPackage($pkgSource) cmp=${intent.component} act=${intent.action} " +
                "flags=0x${Integer.toHexString(intent.flags)} reqDisplayId=$existingLaunchDisplayId " +
                "enabled=${YAMFManager.config.redirectIntentToFreeform} ${YAMFManager.debugActiveDisplays()}"
        )

        if (!YAMFManager.config.redirectIntentToFreeform) {
            log(TAG, "Skip: redirectIntentToFreeform is disabled")
            return
        }

        if (targetPackage == null) {
            log(TAG, "Skip: targetPackage resolved to null for intent=$intent")
            return
        }

        if (targetPackage == "com.mja.reyamf") {
            return
        }

        // The system starts a home task on every virtual display: CATEGORY_HOME on the default
        // display, CATEGORY_SECONDARY_HOME when a new display appears. The phone's own home is
        // never touched; the secondary home is handled above.
        if (intent.hasCategory(Intent.CATEGORY_HOME)) {
            log(TAG, "Skip: home launch for $targetPackage (${intent.categories})")
            return
        }

        val targetDisplayId = YAMFManager.findDisplayIdForPackage(targetPackage, userId)
        if (targetDisplayId == null) {
            log(TAG, "No match: $targetPackage user=$userId is not active in any reYAMF window")
            return
        }

        if (existingLaunchDisplayId == targetDisplayId) {
            log(TAG, "Skip: $targetPackage is already targeting display $targetDisplayId")
            return
        }

        // An app that launches its own activity is doing in-app navigation. Instagram reloads
        // InstagramMainActivity with NEW_TASK|CLEAR_TASK after a story interaction; aborting
        // that kills the caller task and the story state (the stickers stop reacting). The app
        // already has a task on this display, so the framework keeps the launch there.
        if (callingPackage == targetPackage) {
            log(
                TAG,
                "Skip: $targetPackage launches its own activity ($sourceTag), keeping in-app navigation"
            )
            return
        }

        // In-app navigation inside a window (story tag -> profile, post -> comments) must run
        // untouched: aborting it drops the caller task, the startActivityForResult result and
        // the caller's ActivityOptions, which reads as "the tap does nothing". The framework
        // already keeps a launch from an activity on display N on display N.
        if (sourceDisplayId(sourceStarter)?.let { it == targetDisplayId } == true) {
            log(
                TAG,
                "Skip: $targetPackage starts from display $targetDisplayId, the same window ($sourceTag)"
            )
            return
        }

        // Kill the original launch on display 0 / caller stack
        param.result = startAbortedCode
        log(
            TAG,
            "KILLED original intent ($sourceTag) for $targetPackage with START_ABORTED=$startAbortedCode; " +
                "relaunching to display=$targetDisplayId (launchMode=${resolvedInfo?.launchMode})"
        )

        val relaunchIntent = Intent(intent).apply {
            removeFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // For standard launchMode activities (when not singleTask/singleTop/singleInstance),
            // FLAG_ACTIVITY_NEW_TASK alone on an existing task can trigger START_TASK_TO_FRONT and
            // drop the new share intent instead of delivering it. Adding MULTIPLE_TASK ensures a
            // fresh ShareActivity instance is created on targetDisplayId if needed.
            if (resolvedInfo != null && resolvedInfo.launchMode == ActivityInfo.LAUNCH_MULTIPLE) {
                addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            }
        }

        val options = ActivityOptions.makeBasic().apply {
            launchDisplayId = targetDisplayId
            runCatching {
                invokeMethod("setCallerDisplayId", args(targetDisplayId), argTypes(Integer.TYPE))
            }
        }

        val userHandle = runCatching {
            UserHandle::class.java.newInstance(args(userId), argTypes(Integer.TYPE))
        }.getOrNull()

        relaunching.set(true)
        val token = Binder.clearCallingIdentity()
        try {
            log(
                TAG,
                "Relaunching via systemContext.startActivityAsUser: intent=$relaunchIntent " +
                    "flags=0x${Integer.toHexString(relaunchIntent.flags)} display=$targetDisplayId user=$userId"
            )
            Instances.systemContext.invokeMethod(
                "startActivityAsUser",
                args(relaunchIntent, options.toBundle(), userHandle),
                argTypes(Intent::class.java, android.os.Bundle::class.java, UserHandle::class.java)
            )
            log(TAG, "Relaunch startActivityAsUser succeeded for $targetPackage on display $targetDisplayId")
            runMain {
                YAMFManager.moveToTop(targetDisplayId)
            }
        } catch (t: Throwable) {
            log(TAG, "Relaunch FAILED for $targetPackage on display $targetDisplayId: ${t.message}", t)
        } finally {
            Binder.restoreCallingIdentity(token)
            relaunching.set(false)
        }
    }

    /**
     * The system starts a home activity on every new VirtualDisplay. On this phone the resolver
     * picks com.android.launcher3, so a full launcher process runs behind every floating window.
     * Replace that launch with YAMF's own empty home — but only after the replacement actually
     * started: a failed relaunch must leave the system home in place.
     */
    private fun handleSecondaryHome(
        param: XpParam,
        intent: Intent,
        userId: Int,
        launchDisplayId: Int?,
        sourceTag: String
    ) {
        if (launchDisplayId == null || launchDisplayId == Display.DEFAULT_DISPLAY) {
            log(TAG, "[$sourceTag] secondary home without a display id, keeping the system home")
            return
        }
        if (!YAMFManager.hasSession(launchDisplayId)) {
            // The display is created before the session is registered, and the system's
            // display-added callback can race that line. The name is the fallback proof that
            // the display is ours; another app's secondary display must keep its own home.
            val ours = runCatching {
                Instances.displayManager.getDisplay(launchDisplayId)
                    ?.name
                    ?.startsWith("yamf") == true
            }.getOrDefault(false)
            if (!ours) {
                log(TAG, "[$sourceTag] secondary home for display=$launchDisplayId is not a YAMF window")
                return
            }
        }
        if (intent.component?.packageName == HOME_PACKAGE) return

        val relaunchIntent = Intent(intent).apply {
            component = ComponentName(HOME_PACKAGE, HOME_ACTIVITY)
            `package` = HOME_PACKAGE
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val options = ActivityOptions.makeBasic().apply {
            this.launchDisplayId = launchDisplayId
            runCatching {
                invokeMethod("setCallerDisplayId", args(launchDisplayId), argTypes(Integer.TYPE))
            }
        }
        val userHandle = runCatching {
            UserHandle::class.java.newInstance(args(userId), argTypes(Integer.TYPE))
        }.getOrNull()

        relaunching.set(true)
        val token = Binder.clearCallingIdentity()
        try {
            Instances.systemContext.invokeMethod(
                "startActivityAsUser",
                args(relaunchIntent, options.toBundle(), userHandle),
                argTypes(Intent::class.java, Bundle::class.java, UserHandle::class.java)
            )
            param.result = startAbortedCode
            log(
                TAG,
                "[$sourceTag] display=$launchDisplayId home -> $HOME_ACTIVITY " +
                    "(system home ${intent.component} aborted)"
            )
        } catch (t: Throwable) {
            log(TAG, "[$sourceTag] home relaunch failed, keeping the system home", t)
        } finally {
            Binder.restoreCallingIdentity(token)
            relaunching.set(false)
        }
    }

    /**
     * The system recents opens a task with ATMS.startActivityFromRecents, which moves the task
     * to display 0: a windowed app opens fullscreen and the window is left showing its display's
     * home. For a task that belongs to a YAMF window, restore the window instead.
     */
    private fun installRecentsHook(classLoader: ClassLoader) {
        runCatching {
            val atmsClass = loadClass("com.android.server.wm.ActivityTaskManagerService", classLoader)
            val method = atmsClass.declaredMethods.firstOrNull { m ->
                m.name == "startActivityFromRecents" &&
                    m.parameterTypes.isNotEmpty() &&
                    m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    m.returnType == Int::class.javaPrimitiveType
            }
            if (method == null) {
                log(TAG, "startActivityFromRecents not found; recents will open windows fullscreen")
                return
            }
            method.hookBefore { param ->
                runCatching { onStartActivityFromRecents(param) }.onFailure {
                    log(TAG, "recents hook error: ${it.message}", it)
                }
            }
            log(TAG, "Hooked ATMS.startActivityFromRecents() [before]")
        }.onFailure { log(TAG, "Failed to install the recents hook", it) }
    }

    private fun onStartActivityFromRecents(param: XpParam) {
        val taskId = param.args.getOrNull(0) as? Int ?: return
        val displayId = YAMFManager.displayIdForTask(taskId) ?: return
        param.result = startAbortedCode
        log(TAG, "recents: task=$taskId is the window on display=$displayId, restoring the window")
        YAMFManager.restoreWindow(displayId)
    }

    /**
     * Display of the activity that starts the new one, or null when the framework does not
     * expose a source record (service or notification launches) or the field moved.
     * Returning null keeps the previous redirect behaviour.
     */
    private fun sourceDisplayId(starter: Any?): Int? {
        val record = runCatching { getObjectField(starter, "mSourceRecord") }.getOrNull()
            ?: runCatching {
                getObjectField(getObjectField(starter, "mRequest"), "sourceRecord")
            }.getOrNull()
            ?: return null
        runCatching { callMethod(record, "getDisplayId") as? Int }.getOrNull()?.let { return it }
        runCatching {
            callMethod(record, "getTask")?.let { task -> callMethod(task, "getDisplayId") as? Int }
        }.getOrNull()?.let { return it }
        runCatching {
            callMethod(record, "getDisplay")?.let { display -> callMethod(display, "getDisplayId") as? Int }
        }.getOrNull()?.let { return it }
        return runCatching { getIntField(record, "mDisplayId") }.getOrNull()
    }

    private fun resolveTarget(
        intent: Intent,
        userId: Int,
        requestActivityInfo: ActivityInfo?
    ): Triple<ActivityInfo?, String?, String> {
        if (requestActivityInfo != null) {
            return Triple(requestActivityInfo, requestActivityInfo.packageName, "request.activityInfo")
        }

        val token = Binder.clearCallingIdentity()
        try {
            val component = intent.component
            if (component != null) {
                val info = runCatching {
                    (Instances.iPackageManager as IPackageManagerHidden)
                        .getActivityInfoCompat(component, 0, userId)
                }.getOrNull()
                return Triple(info, component.packageName, "intent.component")
            }

            val explicitPkg = intent.`package`
            if (explicitPkg != null) {
                val info = runCatching {
                    (Instances.packageManager as PackageManagerHidden)
                        .queryIntentActivitiesAsUser(intent, PackageManager.MATCH_DEFAULT_ONLY, userId)
                        .firstOrNull()?.activityInfo
                }.getOrNull()
                return Triple(info, info?.packageName ?: explicitPkg, "intent.package")
            }

            val resolved = runCatching {
                (Instances.packageManager as PackageManagerHidden)
                    .queryIntentActivitiesAsUser(intent, PackageManager.MATCH_DEFAULT_ONLY, userId)
                    .firstOrNull()?.activityInfo
            }.getOrNull()

            return Triple(resolved, resolved?.packageName, "pm.query")
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun extractLaunchDisplayId(safeOptions: Any?): Int? {
        if (safeOptions == null) return null
        return runCatching {
            val orig = getObjectField(safeOptions, "mOriginalOptions") as? ActivityOptions
            if (orig != null) return@runCatching orig.launchDisplayId
            val caller = getObjectField(safeOptions, "mCallerOptions") as? ActivityOptions
            caller?.launchDisplayId
        }.getOrNull()
    }
}
