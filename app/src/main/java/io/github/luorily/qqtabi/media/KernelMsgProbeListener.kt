/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.media

import android.content.Context
import android.util.Log
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.core.Reflect
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 仅在开启「富媒体下载探针」时挂接的只读 `IKernelMsgListener` 代理：
 * 捕获发图/传图在 NTKernel 层的真实回调（`onSendMsgError`、`onRichMediaUploadComplete`、
 * `onAddSendMsg`、`onMsgInfoListUpdate`、`onRichMediaDownloadComplete`）。
 */
internal object KernelMsgProbeListener {

    private const val TAG = "QQTabi.KernelProbe"
    private const val LISTENER_CLASS = "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgListener"

    private val attached = AtomicBoolean(false)
    private val trackedMsgIds: MutableSet<Long> = Collections.synchronizedSet(
        Collections.newSetFromMap(
            object : LinkedHashMap<Long, Boolean>(32, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?): Boolean =
                    size > 32
            },
        ),
    )

    fun trackSentMsgId(msgId: Long) {
        if (msgId != 0L) trackedMsgIds.add(msgId)
    }

    fun isTracked(msgId: Long): Boolean = msgId != 0L && msgId in trackedMsgIds

    fun ensureAttached(msgService: Any?, ctx: Context?, processName: String) {
        if (msgService == null) return
        if (!attached.compareAndSet(false, true)) return

        val loader = msgService.javaClass.classLoader ?: return
        runCatching {
            val listenerCls = Class.forName(LISTENER_CLASS, false, loader)
            if (!listenerCls.isInterface) {
                attached.set(false)
                DownloadProbe.recordLine(ctx, processName, "KERNEL:listener_skip", "IKernelMsgListener is not interface")
                return
            }

            val directMethod = findAddListenerMethod(msgService, listenerCls)
            val pair = if (directMethod != null) {
                msgService to directMethod
            } else {
                findNestedKernelServiceWithAddListener(msgService, listenerCls)
            }
            if (pair == null) {
                attached.set(false)
                DownloadProbe.recordLine(ctx, processName, "KERNEL:listener_miss", "addListener method not found on ${msgService.javaClass.name}")
                return@runCatching
            }
            registerProxy(pair.first, pair.second, listenerCls, ctx, processName)
        }.onFailure { err ->
            attached.set(false)
            Log.w(TAG, "attach kernel listener failed: ${err.message}")
            DownloadProbe.recordLine(ctx, processName, "KERNEL:listener_fail", err.message ?: err.javaClass.simpleName)
        }
    }

    private fun registerProxy(
        owner: Any,
        method: java.lang.reflect.Method,
        listenerCls: Class<*>,
        ctx: Context?,
        processName: String,
    ) {
        val proxy = Proxy.newProxyInstance(
            listenerCls.classLoader,
            arrayOf(listenerCls),
        ) { instance, m, args ->
            when (m.name) {
                "equals" -> return@newProxyInstance instance === args?.firstOrNull()
                "hashCode" -> return@newProxyInstance System.identityHashCode(instance)
                "toString" -> return@newProxyInstance "QQTabiKernelProbeListener"
            }
            runCatching {
                if (ConfigBridge.getCachedOrDefault().enableDownloadProbe) {
                    handleCallback(ctx, processName, m.name, args)
                }
            }
            defaultReturn(m.returnType)
        }
        method.isAccessible = true
        val ret = method.invoke(owner, proxy)
        DownloadProbe.recordLine(
            ctx,
            processName,
            "KERNEL:listener_ok",
            "attached via ${owner.javaClass.simpleName}.${method.name} ret=$ret",
        )
    }

    private fun handleCallback(ctx: Context?, processName: String, methodName: String, args: Array<out Any?>?) {
        when (methodName) {
            "onSendMsgError" -> {
                DownloadProbe.recordKernelEvent(ctx, processName, "KERNEL:send_err", args)
            }
            "onRichMediaUploadComplete" -> {
                DownloadProbe.recordKernelEvent(ctx, processName, "KERNEL:upload_done", args)
            }
            "onRichMediaDownloadComplete" -> {
                val info = args?.firstOrNull() ?: return
                val msgId = Reflect.readLong(info, listOf("msgId")) ?: 0L
                val errCode = Reflect.readInt(info, listOf("errCode", "result", "retCode")) ?: 0
                if (isTracked(msgId) || errCode != 0) {
                    DownloadProbe.recordKernelEvent(ctx, processName, "KERNEL:dl_done", args)
                }
            }
            "onAddSendMsg" -> {
                val rec = args?.firstOrNull() ?: return
                val msgId = Reflect.readLong(rec, listOf("msgId")) ?: 0L
                if (isTracked(msgId) || hasPicElement(rec)) {
                    if (msgId != 0L) trackSentMsgId(msgId)
                    DownloadProbe.recordKernelEvent(ctx, processName, "KERNEL:add_send", args)
                }
            }
            "onMsgInfoListUpdate" -> {
                val list = args?.firstOrNull() as? Iterable<*> ?: return
                for (rec in list) {
                    if (rec == null) continue
                    val msgId = Reflect.readLong(rec, listOf("msgId")) ?: 0L
                    if (isTracked(msgId)) {
                        DownloadProbe.recordKernelEvent(ctx, processName, "KERNEL:msg_update", arrayOf(rec))
                    }
                }
            }
        }
    }

    private fun hasPicElement(msgRecord: Any): Boolean {
        val elems = Reflect.readMember(msgRecord, listOf("elements", "msgElements")) as? Iterable<*> ?: return false
        return elems.any { e -> e != null && Reflect.readMember(e, listOf("picElement", "PicElement")) != null }
    }

    private fun findAddListenerMethod(target: Any, listenerCls: Class<*>): java.lang.reflect.Method? {
        return Reflect.hierarchyMethods(target.javaClass).firstOrNull { m ->
            !Modifier.isStatic(m.modifiers) &&
                !Modifier.isAbstract(m.modifiers) &&
                m.parameterTypes.size == 1 &&
                m.parameterTypes[0].isAssignableFrom(listenerCls) &&
                m.name.contains("add", ignoreCase = true) &&
                m.name.contains("Listener", ignoreCase = true)
        }
    }

    private fun findNestedKernelServiceWithAddListener(
        msgService: Any,
        listenerCls: Class<*>,
    ): Pair<Any, java.lang.reflect.Method>? {
        for (f in Reflect.hierarchyFields(msgService.javaClass, maxDepth = 4)) {
            val v = runCatching { f.get(msgService) }.getOrNull() ?: continue
            if (!v.javaClass.name.startsWith("com.tencent.")) continue
            val m = findAddListenerMethod(v, listenerCls)
            if (m != null) return v to m
        }
        return null
    }

    private fun defaultReturn(returnType: Class<*>): Any? = when (returnType) {
        Void.TYPE -> null
        java.lang.Boolean.TYPE -> false
        java.lang.Integer.TYPE -> 0
        java.lang.Long.TYPE -> 0L
        java.lang.Short.TYPE -> 0.toShort()
        java.lang.Byte.TYPE -> 0.toByte()
        java.lang.Float.TYPE -> 0f
        java.lang.Double.TYPE -> 0.0
        java.lang.Character.TYPE -> '\u0000'
        else -> null
    }
}
