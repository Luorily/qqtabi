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
import io.github.luorily.qqtabi.ui.PhotoPickerInjector
import io.github.luorily.qqtabi.ui.QqSettingsInjector
import java.io.File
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
    fun onSendMsgBefore(args: List<Any?>) {
        if (args.size < 3) return
        val elements = args[2] as? ArrayList<*> ?: return
        if (elements.isEmpty()) return

        val nowMs = SystemClock.elapsedRealtime()
        val cfg = ConfigBridge.getCachedOrDefault()

        // 自己发出的消息提前颁发放行票据，防止旅行模式下刚发的图被下载拦截器误挡
        val msgId = (args.getOrNull(0) as? Number)?.toLong() ?: 0L
        val peerUid = args.getOrNull(1)?.let { ContactResolver.peerUidOf(it) }
        if (cfg.travelModeEnabled && msgId != 0L && !peerUid.isNullOrBlank()) {
            ticketStore.grantForElement(
                peerUid = peerUid,
                msgId = msgId,
                elementId = 0L,
                nowMs = nowMs,
                ttlMs = cfg.ticketTtlSeconds * 1000L,
            )
        }

        val sel = runtimeState.readLowResSelection(nowMs)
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
