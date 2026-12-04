package com.mja.reyamf.xposed.compat

import android.app.Application
import android.content.Context
import android.content.res.AssetManager
import android.content.res.Resources
import android.util.Log
import io.github.libxposed.api.XposedInterface

object XpEnv {

    @Volatile
    var module: XposedInterface? = null
        private set

    @Volatile
    var modulePath: String = ""
        private set

    @Volatile
    var classLoader: ClassLoader? = null
        private set

    @Volatile
    var packageName: String = ""
        private set

    private var cachedModuleRes: Resources? = null

    fun initModule(module: XposedInterface) {
        this.module = module
        modulePath = runCatching {
            module.moduleApplicationInfo.sourceDir.orEmpty()
        }.getOrElse { "" }
    }

    fun bindClassLoader(loader: ClassLoader, pkg: String) {
        classLoader = loader
        packageName = pkg
    }

    fun requireClassLoader(): ClassLoader =
        classLoader ?: error("reYAMF: hook class loader has not been bound yet")

    private var cachedApplication: Application? = null

    fun currentApplication(): Application {
        cachedApplication?.let { return it }
        val threadClass = Class.forName("android.app.ActivityThread")
        val thread = threadClass.getMethod("currentActivityThread").invoke(null)
            ?: error("reYAMF: no ActivityThread in this process")
        val application = threadClass.getMethod("getApplication").invoke(thread) as? Application
            ?: error("reYAMF: ActivityThread has no Application yet")
        cachedApplication = application
        return application
    }

    fun currentActivityThread(): Any? = runCatching {
        Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null)
    }.getOrNull()

    fun log(tag: String, message: String) {
        Log.i(tag, message)
        appendLogFile("I/$tag: $message")
        val m = module
        if (m == null) return
        runCatching { m.log(Log.INFO, tag, message) }
    }

    fun log(tag: String, message: String, t: Throwable?) {
        Log.e(tag, message, t)
        appendLogFile("E/$tag: $message ${t?.javaClass?.simpleName ?: ""} ${t?.message ?: ""}")
        val m = module
        if (m == null) return
        runCatching {
            if (t == null) m.log(Log.ERROR, tag, message) else m.log(Log.ERROR, tag, message, t)
        }
    }

    private val logFile = java.io.File("/data/system/reYAMF.log")
    private const val LOG_MAX_BYTES = 512L * 1024

    /**
     * This ROM's logcat keeps only APM_AudioPolicyManager lines: a probe written with
     * `log -t reYAMFManager` never shows up in any buffer. So every module log also goes to a
     * file that root can read after the fact.
     */
    private fun appendLogFile(line: String) {
        runCatching {
            if (logFile.length() > LOG_MAX_BYTES) {
                val old = java.io.File("/data/system/reYAMF.log.1")
                runCatching { old.delete() }
                runCatching { logFile.renameTo(old) }
            }
            val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            logFile.appendText("$stamp $line\n")
        }
    }

    val moduleRes: Resources
        get() {
            cachedModuleRes?.let { return it }
            val res = moduleResourcesFromHost() ?: moduleResourcesFromApk() ?: Resources.getSystem()
            cachedModuleRes = res
            return res
        }

    fun addModuleAssetPath(resources: Resources) {
        runCatching {
            val path = modulePath
            require(path.isNotEmpty()) { "module path is unknown" }
            val am = resources.assets
            val addAssetPath = AssetManager::class.java
                .getDeclaredMethod("addAssetPath", String::class.java)
                .apply { isAccessible = true }
            addAssetPath.invoke(am, path)
        }.onFailure { log("reYAMF", "addModuleAssetPath failed", it) }
    }

    private fun moduleResourcesFromHost(): Resources? {
        val application = runCatching { currentApplication() }.getOrNull() ?: return null
        val pkg = runCatching { module?.moduleApplicationInfo?.packageName }.getOrNull() ?: return null
        return runCatching {
            application.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY).resources
        }.getOrNull()
    }

    private fun moduleResourcesFromApk(): Resources? {
        val path = modulePath.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val addAssetPath = AssetManager::class.java
                .getDeclaredMethod("addAssetPath", String::class.java)
                .apply { isAccessible = true }
            addAssetPath.invoke(am, path)
            val system = Resources.getSystem()
            Resources(am, system.displayMetrics, system.configuration)
        }.getOrNull()
    }
}
