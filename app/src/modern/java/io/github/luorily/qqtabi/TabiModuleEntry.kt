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
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import io.github.luorily.qqtabi.compress.QqSendMsg
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.core.QqHostStartup
import io.github.luorily.qqtabi.core.Reflect
import io.github.luorily.qqtabi.core.TabiCore
import io.github.luorily.qqtabi.media.RichMediaHookResolver
import io.github.luorily.qqtabi.ui.QqSettingsInjector
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * modern 风味入口：官方 libxposed API 101（`XposedModule`）。
 * 仅做 Hook 装配，所有业务逻辑均在 [TabiCore]。
 */
class TabiModuleEntry : XposedModule() {

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        TabiCore.setProcessName(param.processName)
        Log.i(TabiCore.TAG, "modern loaded in ${param.processName}")
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != ConfigBridge.HOST_PACKAGE) return
        val dispatch = Instrumentation::class.java.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
        hook(dispatch).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val result = chain.proceed()
                    val app = chain.args[0] as Application
                    QqHostStartup.afterApplicationCreate(
                        created = app,
                        installActivityHooks = ::hookActivityTakeover,
                        installSendHook = ::hookSendMsg,
                        installRichMediaHooks = ::hookRichMediaDownload,
                        installSettingsHooks = ::hookQqSettingsEntry,
                    )
                    return result
                }
            })
    }

    private fun hookSendMsg(loader: ClassLoader) {
        val sendMsg = QqSendMsg.resolve(loader)
        hook(sendMsg).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    if (TabiCore.shouldProbeSend()) {
                        chain.args.getOrNull(4)?.let(::maybeHookSendCallback)
                    }
                    TabiCore.onSendMsgBefore(chain.args, chain.thisObject)
                    return chain.proceed()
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
            hook(onResult).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        TabiCore.onSendCallbackResult(chain.args)
                        return chain.proceed()
                    }
                })
        }
    }

    private fun hookRichMediaDownload(loader: ClassLoader): Int {
        val methods = RichMediaHookResolver.resolveDownloadMethods(loader)
        for (m in methods) {
            val defaultRet = defaultBlockedReturn(m.returnType)
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val blocked = TabiCore.shouldBlockRichMediaDownload(
                            methodName = "${m.declaringClass.simpleName}.${m.name}",
                            args = chain.args,
                        )
                        if (blocked) return defaultRet
                        return chain.proceed()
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
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val className = chain.args.getOrNull(1) as? String
                        if (ActProxy.isProxyActivity(className)) {
                            ActProxy.takeOverActivity(className)?.let { return it }
                        }
                        return chain.proceed()
                    }
                })
        }
        runCatching {
            val m = Instrumentation::class.java.getDeclaredMethod(
                "callActivityOnCreate",
                Activity::class.java,
                Bundle::class.java,
            )
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        (chain.args.getOrNull(0) as? Activity)?.let { ActProxy.onProxyActivityCreating(it) }
                        return chain.proceed()
                    }
                })
        }
        runCatching {
            val m = Instrumentation::class.java.getDeclaredMethod(
                "callActivityOnNewIntent",
                Activity::class.java,
                Intent::class.java,
            )
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(object : XposedInterface.Hooker {
                    override fun intercept(chain: XposedInterface.Chain): Any? {
                        val res = chain.proceed()
                        val activity = chain.args.getOrNull(0) as? Activity
                        val intent = chain.args.getOrNull(1) as? Intent
                        if (activity != null) ActProxy.checkExternalOpenSettingsIntent(activity, intent)
                        return res
                    }
                })
        }
    }

    private fun hookQqSettingsEntry(loader: ClassLoader) {
        val clickInstaller: (Method, (Any?) -> Boolean) -> Unit = { clickMethod, handler ->
            installHook(clickMethod, object : XposedInterface.Hooker {
                override fun intercept(clickChain: XposedInterface.Chain): Any? {
                    if (handler(clickChain.thisObject)) return null
                    return clickChain.proceed()
                }
            })
        }
        for (m in QqSettingsInjector.findConfigProviderMethods(loader)) {
            installHook(m, object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val original = chain.proceed()
                    return QqSettingsInjector.onConfigProviderBuilt(
                        thisObj = chain.thisObject,
                        args = chain.args.toTypedArray(),
                        originalResult = original,
                        loader = loader,
                        installClickHook = clickInstaller,
                    )
                }
            })
        }
        for (target in QqSettingsInjector.findQuiAdapterTargets(loader)) {
            val exec = target as? Executable ?: continue
            installHook(exec, object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    QqSettingsInjector.onQuiAdapterGroupsPassed(
                        args = chain.args.toTypedArray(),
                        loader = loader,
                        installClickHook = clickInstaller,
                    )
                    return chain.proceed()
                }
            })
        }
    }

    private fun installHook(target: Executable, hooker: XposedInterface.Hooker) {
        hook(target).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(hooker)
    }

    private fun defaultBlockedReturn(returnType: Class<*>): Any? = when (returnType) {
        Void.TYPE -> null
        java.lang.Long.TYPE -> 0L
        java.lang.Integer.TYPE -> 0
        java.lang.Boolean.TYPE -> false
        else -> null
    }
}
