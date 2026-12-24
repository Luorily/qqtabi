/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.core

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import io.github.luorily.qqtabi.ActProxy
import io.github.luorily.qqtabi.config.ConfigBridge
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * 延迟装配器：在 `Instrumentation.callApplicationOnCreate` 返回后再拿真正的 Application 与 ClassLoader，
 * 兼容 QQ 9.x RFix 热更壳，并把繁重的类查找/Hook 挪到后台线程以避免拖慢冷启动。
 */
internal object QqHostStartup : Application.ActivityLifecycleCallbacks {

    private val started = AtomicBoolean()

    fun afterApplicationCreate(
        created: Application,
        installActivityHooks: () -> Unit,
        installSendHook: (ClassLoader) -> Unit,
        installRichMediaHooks: (ClassLoader) -> Int,
        installSettingsHooks: (ClassLoader) -> Unit,
    ) {
        val app = created.applicationContext as? Application ?: created
        if (app.packageName != ConfigBridge.HOST_PACKAGE || !started.compareAndSet(false, true)) return
        val loader = app.classLoader
        TabiCore.bind(app, TabiCore.processName)

        val isMain = TabiCore.isMainProcess()
        if (isMain) {
            ActProxy.install(app, loader)
            runCatching { installActivityHooks() }
                .onFailure { Log.e(TabiCore.TAG, "activity takeover hook failed", it) }
        } else {
            runCatching { ConfigBridge.watchHostChanges(app) }
                .onFailure { Log.w(TabiCore.TAG, "config file observer unavailable", it) }
        }

        runCatching { ConfigBridge.loadIntoCache(app) }
            .onSuccess {
                Log.i(
                    TabiCore.TAG,
                    "config loaded in ${TabiCore.processName}: travel=${it.travelModeEnabled} " +
                        "mode=${it.compressMode} kb=${it.targetSizeKb} probe=${it.enableDownloadProbe}",
                )
            }
            .onFailure { Log.w(TabiCore.TAG, "config preload failed", it) }

        if (TabiCore.isPickerProcess()) {
            runCatching { app.registerActivityLifecycleCallbacks(this) }
                .onFailure { Log.w(TabiCore.TAG, "registerActivityLifecycleCallbacks failed", it) }
        }

        thread(name = "qqtabi-install", isDaemon = true) {
            runCatching { installSendHook(loader) }
                .onSuccess { TabiCore.sendHookInstalled = true }
                .onFailure {
                    TabiCore.sendHookInstalled = false
                    Log.w(TabiCore.TAG, "sendMsg hook unavailable in ${TabiCore.processName}: ${it.message}")
                }

            runCatching { installRichMediaHooks(loader) }
                .onSuccess { TabiCore.richMediaHookCount = it }
                .onFailure { Log.w(TabiCore.TAG, "richMedia hook failed in ${TabiCore.processName}: ${it.message}") }

            if (isMain) {
                runCatching { installSettingsHooks(loader) }
                    .onFailure { Log.e(TabiCore.TAG, "settings hook failed", it) }
            }
        }
    }

    override fun onActivityResumed(activity: Activity) = TabiCore.onHostActivityResumed(activity)
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
