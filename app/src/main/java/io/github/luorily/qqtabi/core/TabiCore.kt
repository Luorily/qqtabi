/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.core

import android.app.Activity
import android.app.Application
import android.os.SystemClock
import android.util.Log
import io.github.luorily.qqtabi.ActProxy
import io.github.luorily.qqtabi.compress.PicElementRewriter
import io.github.luorily.qqtabi.compress.TempCacheCleaner
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.media.DownloadInterceptor
import io.github.luorily.qqtabi.media.DownloadProbe
import io.github.luorily.qqtabi.media.DownloadTicketStore
import io.github.luorily.qqtabi.media.KernelMsgProbeListener
import io.github.luorily.qqtabi.ui.PhotoPickerInjector
import io.github.luorily.qqtabi.ui.QqSettingsInjector
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * 双风味（legacy / modern）共用的业务逻辑核心，零 Xposed API 依赖。
 */
object TabiCore {

    const val TAG = "QQTabi"

    @Volatile
    var hostApp: Application? = null
        private set

    @Volatile
    var processName: String = "unknown"
        private set

    @Volatile
    var runtimeState: SharedRuntimeState = SharedRuntimeState()
        private set

    val ticketStore: DownloadTicketStore = DownloadTicketStore { runtimeState }

    @Volatile
    var sendHookInstalled: Boolean? = null
        internal set

    @Volatile
    var richMediaHookCount: Int = 0
        internal set

    private val hookedCallbackClasses: MutableSet<Class<*>> = Collections.newSetFromMap(ConcurrentHashMap())

    @Volatile
    private var lastPicSendElapsedMs: Long = 0L

    fun shouldProbeSend(): Boolean = ConfigBridge.getCachedOrDefault().enableDownloadProbe

    fun markCallbackClassHooked(cls: Class<*>): Boolean = hookedCallbackClasses.add(cls)

    fun onSendCallbackResult(args: List<Any?>) {
        val cfg = ConfigBridge.getCachedOrDefault()
        if (!cfg.enableDownloadProbe) return
        val result = (args.getOrNull(0) as? Number)?.toInt() ?: return
        val errMsg = args.getOrNull(1) as? String
        val now = SystemClock.elapsedRealtime()
        val nearPicSend = now - lastPicSendElapsedMs in 0L..8_000L
        if (result != 0 || !errMsg.isNullOrEmpty() || nearPicSend) {
            DownloadProbe.recordLine(
                ctx = hostApp,
                processName = processName,
                stage = "SEND:callback",
                detail = "result=$result errMsg=${errMsg?.let { "\"$it\"" } ?: "null"} nearPic=$nearPicSend",
            )
        }
    }

    fun setProcessName(name: String) {
        processName = name
    }

    fun isMainProcess(): Boolean = processName == ConfigBridge.HOST_PACKAGE

    fun isPickerProcess(): Boolean = isMainProcess() || processName.endsWith(":peak")

    fun app(): Application? = hostApp

    fun bind(app: Application, process: String) {
        hostApp = app
        processName = process
        runCatching {
            SharedRuntimeState.shared(
                path = File(app.cacheDir, "qqtabi-runtime-v1"),
                resetEphemeral = isMainProcess(),
            )
        }
            .onSuccess { runtimeState = it }
            .onFailure { Log.w(TAG, "fallback to process-local runtime state: ${it.message}") }

        if (isMainProcess()) {
            ActProxy.registerOpenSettingsReceiver(app)
            thread(name = "qqtabi-cache-prune", isDaemon = true) {
                runCatching { TempCacheCleaner.pruneExpired(app.cacheDir) }
            }
        }
    }

    /**
     * `MsgService.sendMsg` 前置钩子：当用户在选图栏勾选「低清」时，对普通图片执行重压缩并改写 `PicElement`。
     */
    fun onSendMsgBefore(args: List<Any?>, msgService: Any? = null) {
        if (args.size < 3) return
        val elements = args[2] as? ArrayList<*> ?: return
        if (elements.isEmpty()) return

        val nowMs = SystemClock.elapsedRealtime()
        val cfg = ConfigBridge.getCachedOrDefault()

        val msgId = (args.getOrNull(0) as? Number)?.toLong() ?: 0L
        val contact = args.getOrNull(1)
        val peerUid = contact?.let { ContactResolver.peerUidOf(it) }
        val chatType = contact?.let { ContactResolver.chatTypeOf(it) }
        val msgAttrs = args.getOrNull(3)

        // 自己发出的消息提前颁发放行票据，防止旅行模式下刚发的图被下载拦截器误挡
        if (cfg.travelModeEnabled && msgId != 0L && !peerUid.isNullOrBlank()) {
            ticketStore.grantForElement(
                peerUid = peerUid,
                msgId = msgId,
                elementId = 0L,
                nowMs = nowMs,
                ttlMs = cfg.ticketTtlSeconds * 1000L,
            )
        }

        val firstPicElem = elements.firstOrNull { e ->
            e != null && Reflect.readMember(e, listOf("picElement", "PicElement")) != null
        }
        val firstPic = firstPicElem?.let { Reflect.readMember(it, listOf("picElement", "PicElement")) }
        val sel = runtimeState.readLowResSelection(nowMs)

        if (cfg.enableDownloadProbe && firstPic != null) {
            lastPicSendElapsedMs = nowMs
            KernelMsgProbeListener.trackSentMsgId(msgId)
            KernelMsgProbeListener.ensureAttached(msgService, hostApp, processName)
            DownloadProbe.recordSendContext(
                ctx = hostApp,
                processName = processName,
                stage = if (sel.active) "SEND:ctx_lowres" else "SEND:ctx_normal",
                msgId = msgId,
                peerUid = peerUid,
                chatType = chatType,
                msgElement = firstPicElem,
                pic = firstPic,
                msgAttrs = msgAttrs,
            )
            if (!sel.active) {
                DownloadProbe.recordSendEvent(
                    ctx = hostApp,
                    processName = processName,
                    stage = "SEND:normal_pic",
                    pic = firstPic,
                    detail = "lowRes=false",
                )
            }
        }

        if (!sel.active) return

        val app = hostApp ?: return
        val spec = sel.effectiveSpec(cfg)

        val probeLogger: ((String, Any, String) -> Unit)? = if (cfg.enableDownloadProbe) {
            { stage, pic, detail ->
                DownloadProbe.recordSendEvent(app, processName, stage, pic, detail)
            }
        } else {
            null
        }

        runCatching {
            val summary = PicElementRewriter.rewriteElements(
                elements = elements,
                cacheBaseDir = app.cacheDir,
                spec = spec,
                verboseLog = cfg.verboseLog,
                probeLogger = probeLogger,
            )
            if (summary.rewrittenCount > 0) {
                runtimeState.recordCompression(summary.savedBytes)
                thread(name = "qqtabi-cache-prune", isDaemon = true) {
                    runCatching { TempCacheCleaner.pruneExpired(app.cacheDir) }
                }
            }
        }.onFailure {
            Log.w(TAG, "onSendMsgBefore error: ${it.message}", it)
        }
    }

    /**
     * QQNT 富媒体下载前置钩子：返回 true 表示拦截本次自动下载，返回 false 表示正常放行。
     */
    fun shouldBlockRichMediaDownload(methodName: String, args: List<Any?>): Boolean {
        val cfg = ConfigBridge.getCachedOrDefault()
        if (!cfg.travelModeEnabled && !cfg.enableDownloadProbe) return false
        return runCatching {
            DownloadInterceptor.shouldBlockCall(
                ctx = hostApp,
                processName = processName,
                methodName = methodName,
                args = args,
                config = cfg,
                tickets = ticketStore,
                state = runtimeState,
            )
        }.onFailure {
            Log.w(TAG, "rich media download check error: ${it.message}")
        }.getOrDefault(false)
    }

    fun onHostActivityResumed(activity: Activity) {
        if (isMainProcess()) {
            QqSettingsInjector.onHostActivityResumed(activity)
            ActProxy.checkExternalOpenSettingsIntent(activity)
        }
        if (isPickerProcess()) {
            PhotoPickerInjector.onHostActivityResumed(activity)
        }
    }
}
