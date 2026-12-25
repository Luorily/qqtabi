/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.util.Log
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import io.github.luorily.qqtabi.compress.QqSendMsg
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.core.QqHostStartup
import io.github.luorily.qqtabi.core.Reflect
import io.github.luorily.qqtabi.core.TabiCore
import io.github.luorily.qqtabi.media.RichMediaHookResolver
import io.github.luorily.qqtabi.ui.QqSettingsInjector
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * legacy 风味入口：经典 Xposed API 82（`IXposedHookLoadPackage`）。
 * 仅做 Hook 装配，所有业务逻辑均在 [TabiCore]。
 */
class TabiModuleEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != ConfigBridge.HOST_PACKAGE) return
        TabiCore.setProcessName(lpparam.processName)
        Log.i(TabiCore.TAG, "legacy loaded in ${lpparam.processName}")

        val dispatch = Instrumentation::class.java.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
        XposedBridge.hookMethod(dispatch, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.hasThrowable()) return
                val app = param.args[0] as Application
                QqHostStartup.afterApplicationCreate(
                    created = app,
                    installActivityHooks = ::hookActivityTakeover,
                    installSendHook = ::hookSendMsg,
                    installRichMediaHooks = ::hookRichMediaDownload,
                    installSettingsHooks = ::hookQqSettingsEntry,
                )
            }
        })
    }

    private fun hookSendMsg(loader: ClassLoader) {
        val sendMsg = QqSendMsg.resolve(loader)
        XposedBridge.hookMethod(sendMsg, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args?.toList().orEmpty()
                if (TabiCore.shouldProbeSend()) {
                    args.getOrNull(4)?.let(::maybeHookSendCallback)
                }
                TabiCore.onSendMsgBefore(args, param.thisObject)
            }
        })
        Log.i(TabiCore.TAG, "sendMsg hooked in ${TabiCore.processName}")
    }

    private fun maybeHookSendCallback(cb: Any) {
        val cls = cb.javaClass
        if (!TabiCore.markCallbackClassHooked(cls)) return
        val onResult = Reflect.findHierarchyMethod(
            cls,
            "onResult",
            Int::class.javaPrimitiveType!!,
            String::class.java,
        ) ?: return
        if (Modifier.isAbstract(onResult.modifiers)) return
        runCatching {
            XposedBridge.hookMethod(onResult, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    TabiCore.onSendCallbackResult(param.args?.toList().orEmpty())
                }
            })
        }
    }

    private fun hookRichMediaDownload(loader: ClassLoader): Int {
        val methods = RichMediaHookResolver.resolveDownloadMethods(loader)
        for (m in methods) {
            val defaultRet = defaultBlockedReturn(m.returnType)
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val blocked = TabiCore.shouldBlockRichMediaDownload(
                        methodName = "${m.declaringClass.simpleName}.${m.name}",
                        args = param.args?.toList().orEmpty(),
                    )
                    if (blocked) {
                        param.result = defaultRet
                    }
                }
            })
            Log.i(TabiCore.TAG, "richMedia hooked: ${m.declaringClass.name}.${m.name}")
        }
        return methods.size
    }

    private fun hookActivityTakeover() {
        runCatching {
            val m = Instrumentation::class.java.getDeclaredMethod(
                "newActivity",
                ClassLoader::class.java,
                String::class.java,
                Intent::class.java,
            )
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val className = param.args.getOrNull(1) as? String
                    if (ActProxy.isProxyActivity(className)) {
                        ActProxy.takeOverActivity(className)?.let { param.result = it }
                    }
                }
            })
        }
        runCatching {
            val m = Instrumentation::class.java.getDeclaredMethod(
                "callActivityOnCreate",
                Activity::class.java,
                Bundle::class.java,
            )
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    (param.args.getOrNull(0) as? Activity)?.let { ActProxy.onProxyActivityCreating(it) }
                }
            })
        }
        runCatching {
            val m = Instrumentation::class.java.getDeclaredMethod(
                "callActivityOnNewIntent",
                Activity::class.java,
                Intent::class.java,
            )
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.args.getOrNull(0) as? Activity ?: return
                    val intent = param.args.getOrNull(1) as? Intent
                    ActProxy.checkExternalOpenSettingsIntent(activity, intent)
                }
            })
        }
    }

    private fun hookQqSettingsEntry(loader: ClassLoader) {
        val clickInstaller: (Method, (Any?) -> Boolean) -> Unit = { clickMethod, handler ->
            XposedBridge.hookMethod(clickMethod, object : XC_MethodHook() {
                override fun beforeHookedMethod(clickParam: MethodHookParam) {
                    if (handler(clickParam.thisObject)) clickParam.result = null
                }
            })
        }
        for (m in QqSettingsInjector.findConfigProviderMethods(loader)) {
            XposedBridge.hookMethod(m, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    param.result = QqSettingsInjector.onConfigProviderBuilt(
                        thisObj = param.thisObject,
                        args = param.args ?: emptyArray(),
                        originalResult = param.result,
                        loader = loader,
                        installClickHook = clickInstaller,
                    )
                }
            })
        }
        for (target in QqSettingsInjector.findQuiAdapterTargets(loader)) {
            XposedBridge.hookMethod(target, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    QqSettingsInjector.onQuiAdapterGroupsPassed(
                        args = param.args ?: emptyArray(),
                        loader = loader,
                        installClickHook = clickInstaller,
                    )
                }
            })
        }
    }

    private fun defaultBlockedReturn(returnType: Class<*>): Any? = when (returnType) {
        Void.TYPE -> null
        java.lang.Long.TYPE -> 0L
        java.lang.Integer.TYPE -> 0
        java.lang.Boolean.TYPE -> false
        else -> null
    }
}
