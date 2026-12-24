/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.core.Reflect
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * 宿主进程内 Activity 接管代理：让 QQ 进程能直接启动本模块的 [SettingsActivity] 与
 * [GroupListActivity]，共享 QQ 的文件目录权限与 QUI 主题资源。
 */
object ActProxy {
    private var sResourcesLoader: Any? = null

    private const val TAG = "QQTabi.ActProxy"

    private val SHELL_CANDIDATES = arrayOf(
        "com.tencent.mobileqq.activity.QQSettingSettingActivity",
        "com.tencent.mobileqq.activity.QPublicFragmentActivity",
    )

    const val SETTINGS_ACTIVITY = ConfigBridge.SETTINGS_ACTIVITY
    const val GROUP_LIST_ACTIVITY = ConfigBridge.GROUP_LIST_ACTIVITY

    const val ACTION_OPEN_SETTINGS = "io.github.luorily.qqtabi.ACTION_OPEN_SETTINGS"
    const val EXTRA_OPEN_SETTINGS = "io.github.luorily.qqtabi.EXTRA_OPEN_SETTINGS"

    private const val STUB_ACTIVITY = "com.tencent.mobileqq.activity.photo.CameraPreviewActivity"
    private const val MODULE_PKG = ConfigBridge.MODULE_PACKAGE
    private val APK_IN_PATH = Regex("(/[^\\s\\[\\]]*\\.apk)")
    private const val EXTRA_REAL_INTENT = "io.github.luorily.qqtabi.ActProxy.REAL_INTENT"

    @Volatile
    private var installed = false

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var lastExternalTriggerUptime = 0L

    fun isProxyActivity(className: String?): Boolean =
        className == SETTINGS_ACTIVITY || className == GROUP_LIST_ACTIVITY

    fun launchSettings(context: Context) {
        val intent = Intent().setClassName(ConfigBridge.HOST_PACKAGE, SETTINGS_ACTIVITY)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun launchGroupList(context: Context) {
        val intent = Intent().setClassName(ConfigBridge.HOST_PACKAGE, GROUP_LIST_ACTIVITY)
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    @Synchronized
    fun registerOpenSettingsReceiver(app: Application) {
        if (receiverRegistered) return
        runCatching {
            val filter = IntentFilter(ACTION_OPEN_SETTINGS)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    triggerExternalOpenSettings(app)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            Log.i(TAG, "registered ACTION_OPEN_SETTINGS receiver in host")
        }.onFailure {
            Log.w(TAG, "registerOpenSettingsReceiver failed: ${it.message}")
        }
    }

    fun checkExternalOpenSettingsIntent(activity: Activity, incomingIntent: Intent? = activity.intent) {
        val shouldOpen = runCatching {
            val i = incomingIntent ?: return@runCatching false
            val flag = i.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)
            if (flag) {
                i.removeExtra(EXTRA_OPEN_SETTINGS)
                activity.intent?.removeExtra(EXTRA_OPEN_SETTINGS)
            }
            flag
        }.getOrDefault(false)
        if (shouldOpen) {
            val appCtx = activity.applicationContext ?: activity
            Handler(Looper.getMainLooper()).postDelayed({
                triggerExternalOpenSettings(appCtx)
            }, 300L)
        }
    }

    private fun triggerExternalOpenSettings(fallbackCtx: Context) {
        val now = SystemClock.uptimeMillis()
        if (now - lastExternalTriggerUptime < 1500L) return
        val active = Reflect.currentActivity()
        if (active != null && isProxyActivity(active.javaClass.name) && !active.isFinishing) {
            lastExternalTriggerUptime = now
            return
        }
        lastExternalTriggerUptime = now
        val targetCtx: Context = active?.takeIf { !it.isFinishing && !it.isDestroyed } ?: fallbackCtx
        runCatching { launchSettings(targetCtx) }
            .onFailure { Log.e(TAG, "triggerExternalOpenSettings failed", it) }
    }

    fun install(app: Application, hostLoader: ClassLoader) {
        if (installed) return
        installed = true
        try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getDeclaredMethod("currentActivityThread").invoke(null) ?: return
            val spmField = activityThreadClass.getDeclaredField("sPackageManager").apply { isAccessible = true }
            val spm = spmField.get(activityThread) ?: return

            val iPmInterface = Class.forName("android.content.pm.IPackageManager")
            val pmField = app.packageManager.javaClass.getDeclaredField("mPM").apply { isAccessible = true }

            val proxy = Proxy.newProxyInstance(
                iPmInterface.classLoader,
                arrayOf(iPmInterface),
                PackageManagerInvocationHandler(spm, app, hostLoader),
            )
            spmField.set(activityThread, proxy)
            pmField.set(app.packageManager, proxy)
            Log.i(TAG, "install: IPackageManager proxied")

            installActivityManagerProxy()
            installLaunchMessageHook()
        } catch (t: Throwable) {
            Log.w(TAG, "install failed: ${t.message}", t)
        }
    }

    fun takeOverActivity(className: String?): Activity? {
        if (!isProxyActivity(className)) return null
        return try {
            val c = ActProxy::class.java.classLoader?.loadClass(className) ?: return null
            c.getDeclaredConstructor().newInstance() as Activity
        } catch (t: Throwable) {
            Log.w(TAG, "takeOverActivity failed: ${t.message}", t)
            null
        }
    }

    fun onProxyActivityCreating(activity: Activity) {
        if (!isProxyActivity(activity.javaClass.name)) return
        injectResources(activity)
    }

    private fun injectResources(activity: Activity): Boolean {
        val apk = moduleApkPath() ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 30) {
                injectResourcesAboveApi30(activity.resources, apk)
            } else {
                injectResourcesBelowApi30(activity.resources, apk)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "injectResources failed: ${t.message}", t)
            false
        }
    }

    private fun findDeclaredMethod(start: Class<*>, name: String, vararg params: Class<*>): Method {
        var k: Class<*>? = start
        while (k != null) {
            try {
                return k.getDeclaredMethod(name, *params)
            } catch (_: NoSuchMethodException) {
                k = k.superclass
            }
        }
        throw NoSuchMethodException("$name not found on ${start.name}")
    }

    private fun injectResourcesAboveApi30(res: android.content.res.Resources, apk: String): Boolean {
        val boot = android.content.res.Resources::class.java.classLoader
        val providerClass = Class.forName("android.content.res.loader.ResourcesProvider", true, boot)
        val loaderClass = Class.forName("android.content.res.loader.ResourcesLoader", true, boot)
        if (sResourcesLoader == null) {
            val pfd = android.os.ParcelFileDescriptor.open(
                java.io.File(apk),
                android.os.ParcelFileDescriptor.MODE_READ_ONLY,
            )
            try {
                val provider = providerClass
                    .getDeclaredMethod("loadFromApk", android.os.ParcelFileDescriptor::class.java)
                    .apply { isAccessible = true }
                    .invoke(null, pfd)
                sResourcesLoader = loaderClass.getDeclaredConstructor().newInstance().also { loader ->
                    loaderClass
                        .getDeclaredMethod("addProvider", providerClass)
                        .apply { isAccessible = true }
                        .invoke(loader, provider)
                }
            } finally {
                pfd.close()
            }
        }
        val loader = sResourcesLoader ?: return false
        return try {
            val arr = java.lang.reflect.Array.newInstance(loaderClass, 1)
            java.lang.reflect.Array.set(arr, 0, loader)
            val m = try {
                android.content.res.Resources::class.java.getDeclaredMethod("addLoaders", arr.javaClass)
            } catch (_: NoSuchMethodException) {
                findDeclaredMethod(res.javaClass, "addLoaders", arr.javaClass)
            }
            m.apply { isAccessible = true }.invoke(res, arr)
            true
        } catch (_: IllegalArgumentException) {
            injectResourcesBelowApi30(res, apk)
        } catch (t: Throwable) {
            Log.w(TAG, "addLoaders failed: ${t.message}", t)
            false
        }
    }

    private fun injectResourcesBelowApi30(res: android.content.res.Resources, apk: String): Boolean {
        val add = Class.forName("android.content.res.AssetManager")
            .getDeclaredMethod("addAssetPath", String::class.java)
            .apply { isAccessible = true }
        add.invoke(res.assets, apk)
        return true
    }

    private fun moduleApkPath(): String? {
        val all = mutableListOf<String>()
        var cl: ClassLoader? = ActProxy::class.java.classLoader
        while (cl != null) {
            try {
                val pl = Class.forName("dalvik.system.BaseDexClassLoader")
                    .getDeclaredField("pathList").apply { isAccessible = true }
                    .get(cl) as? List<*>
                if (pl != null) {
                    for (e in pl) {
                        val p = runCatching {
                            e?.javaClass?.getDeclaredField("path")
                                ?.apply { isAccessible = true }?.get(e) as? String
                        }.getOrNull()
                        if (p != null) all.add(p)
                    }
                }
            } catch (_: Throwable) {
            }
            val next = cl.parent
            if (next === cl) break
            cl = next
        }
        all.firstOrNull { it.contains("qqtabi") && it.endsWith(".apk") }?.let { return it }
        all.firstOrNull { it.endsWith(".apk") }?.let { return it }

        findApkInClassLoaders(ActProxy::class.java.classLoader)?.let { return it }

        val mapped = runCatching {
            java.io.FileInputStream("/proc/self/maps").use { fis ->
                fis.bufferedReader().readLines()
            }.mapNotNull { line ->
                line.substringAfterLast(' ').trim().takeIf { it.isNotEmpty() }
            }.filter { it.contains("qqtabi") }
        }.getOrDefault(emptyList())
        mapped.firstOrNull { it.endsWith(".apk") && java.io.File(it).canRead() }?.let { return it }
        mapped.firstOrNull { it.endsWith(".apk") }?.let { return it }

        return runCatching {
            val app = Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentApplication").invoke(null) as? Application
            app?.packageManager?.getApplicationInfo(MODULE_PKG, 0)?.sourceDir
        }.getOrNull()
    }

    private fun findApkInClassLoaders(start: ClassLoader?): String? {
        var cl: ClassLoader? = start
        var depth = 0
        while (cl != null && depth < 8) {
            depth++
            val text = runCatching { cl.toString() }.getOrDefault("")
            APK_IN_PATH.find(text)?.value?.let { return it }
            var k: Class<*>? = cl.javaClass
            var fdepth = 0
            while (k != null && fdepth < 4) {
                fdepth++
                for (f in k.declaredFields) {
                    if (f.type != String::class.java && !ClassLoader::class.java.isAssignableFrom(f.type)) continue
                    val v = runCatching { f.apply { isAccessible = true }.get(cl) }.getOrNull()
                    when (v) {
                        is String -> APK_IN_PATH.find(v)?.value?.let { return it }
                        is ClassLoader -> APK_IN_PATH.find(runCatching { v.toString() }.getOrDefault(""))?.value?.let { return it }
                    }
                }
                k = k.superclass
            }
            val next = cl.parent
            if (next === cl) break
            cl = next
        }
        return null
    }

    private fun installActivityManagerProxy() {
        val singletonClass = runCatching { Class.forName("android.util.Singleton") }.getOrNull() ?: return
        val mInstance = runCatching {
            singletonClass.getDeclaredField("mInstance").apply { isAccessible = true }
        }.getOrNull() ?: return

        val hookedAtm = runCatching {
            val singleton = Class.forName("android.app.ActivityTaskManager")
                .getDeclaredField("IActivityTaskManagerSingleton")
                .apply { isAccessible = true }.get(null) ?: return@runCatching false
            singletonClass.getMethod("get").invoke(singleton)
            val target = mInstance.get(singleton) ?: return@runCatching false
            val iAtm = Class.forName("android.app.IActivityTaskManager")
            val proxy = Proxy.newProxyInstance(
                iAtm.classLoader ?: ActProxy::class.java.classLoader,
                arrayOf(iAtm),
                ActivityManagerInvocationHandler(target),
            )
            mInstance.set(singleton, proxy)
            true
        }.getOrDefault(false)
        if (hookedAtm) return

        runCatching {
            val singleton = try {
                Class.forName("android.app.ActivityManager")
                    .getDeclaredField("IActivityManagerSingleton")
                    .apply { isAccessible = true }.get(null)
            } catch (_: Throwable) {
                Class.forName("android.app.ActivityManagerNative")
                    .getDeclaredField("gDefault")
                    .apply { isAccessible = true }.get(null)
            } ?: return@runCatching
            singletonClass.getMethod("get").invoke(singleton)
            val target = mInstance.get(singleton) ?: return@runCatching
            val iAm = Class.forName("android.app.IActivityManager")
            val proxy = Proxy.newProxyInstance(
                iAm.classLoader ?: ActProxy::class.java.classLoader,
                arrayOf(iAm),
                ActivityManagerInvocationHandler(target),
            )
            mInstance.set(singleton, proxy)
        }
    }

    private class ActivityManagerInvocationHandler(private val target: Any) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            if (method.name == "startActivity") {
                val a = args ?: return method.invoke(target)
                val intent = a.firstOrNull { it is Intent } as? Intent
                val component = intent?.component
                if (component != null &&
                    component.packageName == ConfigBridge.HOST_PACKAGE &&
                    isProxyActivity(component.className)
                ) {
                    val wrapper = Intent().setClassName(ConfigBridge.HOST_PACKAGE, STUB_ACTIVITY)
                    wrapper.putExtra(EXTRA_REAL_INTENT, intent)
                    for (i in a.indices) {
                        if (a[i] === intent) {
                            @Suppress("UNCHECKED_CAST")
                            (a as Array<Any?>)[i] = wrapper
                            break
                        }
                    }
                }
            }
            return method.invoke(target, *(args ?: emptyArray()))
        }
    }

    private fun installLaunchMessageHook() {
        runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentActivityThread").invoke(null) ?: return
            val callbackField = Class.forName("android.os.Handler")
                .getDeclaredField("mCallback").apply { isAccessible = true }
            for (f in activityThread.javaClass.declaredFields) {
                if (!Handler::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val handler = runCatching { f.get(activityThread) as? Handler }.getOrNull() ?: continue
                val current = callbackField.get(handler) as? Handler.Callback
                if (current != null && current.javaClass.name.contains("TabiLaunchCallback")) continue
                val wrapped = Proxy.newProxyInstance(
                    ActProxy::class.java.classLoader,
                    arrayOf(Handler.Callback::class.java),
                    TabiLaunchCallbackHandler(current),
                )
                callbackField.set(handler, wrapped)
            }
        }
    }

    private class TabiLaunchCallbackHandler(private val target: Any?) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val msg = args?.firstOrNull { it is android.os.Message } as? android.os.Message
            if (msg != null && (msg.what == 100 || msg.what == 159)) {
                runCatching {
                    if (msg.what == 100) restoreFromLaunchActivity(msg.obj)
                    else restoreFromExecuteTransaction(msg.obj)
                }
            }
            return if (target != null) {
                method.invoke(target, *(args ?: emptyArray()))
            } else {
                when (method.name) {
                    "handleMessage" -> false
                    else -> null
                }
            }
        }

        private fun intentFieldOf(item: Any): java.lang.reflect.Field? {
            for (name in arrayOf("mIntent", "intent")) {
                val f = runCatching { item.javaClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
                    ?: continue
                if (Intent::class.java.isAssignableFrom(f.type)) return f
            }
            return null
        }

        private fun restoreFromLaunchActivity(record: Any?) {
            if (record == null) return
            val field = intentFieldOf(record) ?: return
            val wrapper = field.get(record) as? Intent ?: return
            restore(wrapper, field, record)
        }

        private fun restoreFromExecuteTransaction(transaction: Any?) {
            if (transaction == null) return
            val getCallbacks = runCatching {
                Class.forName("android.app.servertransaction.ClientTransaction")
                    .getDeclaredMethod("getCallbacks").apply { isAccessible = true }
            }.getOrNull() ?: return
            val items = runCatching { getCallbacks.invoke(transaction) as? List<*> }.getOrNull() ?: return
            for (item in items) {
                if (item == null || !item.javaClass.name.contains("LaunchActivityItem")) continue
                val mIntent = intentFieldOf(item) ?: continue
                val wrapper = mIntent.get(item) as? Intent ?: continue
                restore(wrapper, mIntent, item)
            }
        }

        private fun restore(wrapper: Intent, field: java.lang.reflect.Field, holder: Any) {
            if (wrapper.component?.className != STUB_ACTIVITY) return
            @Suppress("DEPRECATION")
            val real = wrapper.getParcelableExtra<Intent>(EXTRA_REAL_INTENT) ?: return
            val extrasField = Intent::class.java.getDeclaredField("mExtras").apply { isAccessible = true }
            (extrasField.get(wrapper) as? Bundle)?.remove(EXTRA_REAL_INTENT)
            field.set(holder, real)
        }
    }

    private class PackageManagerInvocationHandler(
        private val target: Any,
        private val app: Application,
        private val hostLoader: ClassLoader,
    ) : InvocationHandler {
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? {
            val a = args ?: emptyArray()
            if (method.name == "getActivityInfo") {
                val real = method.invoke(target, *a) as ActivityInfo?
                if (real != null) return real
                val component = a.getOrNull(0) as? ComponentName ?: return null
                if (component.packageName != ConfigBridge.HOST_PACKAGE) return null
                if (!isProxyActivity(component.className)) return null
                return makeProxyActivityInfo(component.className, a.getOrNull(1), app)
            }
            return method.invoke(target, *a)
        }
    }

    private fun makeProxyActivityInfo(className: String, flagsArg: Any?, app: Application): ActivityInfo? = runCatching {
        ActProxy::class.java.classLoader?.loadClass(className) ?: return null
        val flags = ((flagsArg as? Number)?.toLong() ?: 0L).toInt()
        var proto: ActivityInfo? = null
        for (shell in SHELL_CANDIDATES) {
            try {
                proto = app.packageManager.getActivityInfo(ComponentName(ConfigBridge.HOST_PACKAGE, shell), flags)
                break
            } catch (_: PackageManager.NameNotFoundException) {
            }
        }
        val ai = proto ?: return null
        ai.targetActivity = null
        ai.taskAffinity = null
        ai.descriptionRes = 0
        ai.name = className
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ai.splitName = null
        ai
    }.getOrNull()
}
