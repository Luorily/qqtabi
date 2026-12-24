/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.media

import android.content.Context
import android.os.SystemClock
import android.util.Log
import io.github.luorily.qqtabi.config.TabiConfig
import io.github.luorily.qqtabi.core.ContactResolver
import io.github.luorily.qqtabi.core.Reflect
import io.github.luorily.qqtabi.core.SharedRuntimeState

/**
 * QQNT 群聊图片自动下载拦截器。
 *
 * 原则：宁可漏拦一次，绝不误伤用户主动点击的图片、私聊（默认）与白名单群。
 */
object DownloadInterceptor {

    private const val TAG = "QQTabi.Download"

    data class RequestMeta(
        val chatType: Int?,
        val isGroup: Boolean,
        val peerUid: String?,
        val msgId: Long,
        val elementId: Long,
        val downloadType: Int?,
        val thumbSize: Int?,
        val triggerType: Int?,
        val downSourceType: Int?,
        val subType: Int?,
    )

    enum class Decision {
        ALLOW,
        BLOCK,
    }

    /**
     * 解析 `RichMediaElementGetReq` 或兼容参数对象中的元数据。
     */
    fun extractMeta(args: List<Any?>): RequestMeta? {
        val req = args.firstOrNull { it != null && it.javaClass.name.startsWith("com.tencent.") } ?: return null
        val chatType = ContactResolver.chatTypeOf(req)
        val isGroup = ContactResolver.isGroupChat(req)
        val peerUid = ContactResolver.peerUidOf(req)
        val msgId = Reflect.readLong(req, listOf("msgId", "msgSeq")) ?: 0L
        val elementId = Reflect.readLong(req, listOf("elementId", "elemId")) ?: 0L
        val downloadType = Reflect.readInt(req, listOf("downloadType", "fileModelId"))
        val thumbSize = Reflect.readInt(req, listOf("thumbSize"))
        val triggerType = Reflect.readInt(req, listOf("triggerType"))
        val downSourceType = Reflect.readInt(req, listOf("downSourceType"))
        val subType = Reflect.readInt(req, listOf("picSubType", "subType"))
        return RequestMeta(
            chatType = chatType,
            isGroup = isGroup,
            peerUid = peerUid,
            msgId = msgId,
            elementId = elementId,
            downloadType = downloadType,
            thumbSize = thumbSize,
            triggerType = triggerType,
            downSourceType = downSourceType,
            subType = subType,
        )
    }

    /**
     * 纯判定函数（供生产拦截和 JVM 单测共用）。
     */
    fun decide(
        meta: RequestMeta,
        config: TabiConfig,
        tickets: DownloadTicketStore,
        nowMs: Long,
    ): Pair<Decision, String> {
        if (!config.shouldBlockAutoDownload(meta.isGroup, meta.peerUid)) {
            return Decision.ALLOW to "scope_allow"
        }

        // 1) 表情包豁免
        if (config.allowEmojiAutoDownload && meta.subType != null && meta.subType != 0) {
            return Decision.ALLOW to "emoji_exempt"
        }

        // 2) 持有点击放行票据（点开大图后再查看原图或返回聊天页刷新气泡均直接放行）
        if (tickets.isAllowed(meta.peerUid, meta.msgId, meta.elementId, nowMs)) {
            return Decision.ALLOW to "ticket_allow"
        }

        // 3) QQNT 真机校准：
        //    - triggerType == 1（通常伴随 downSourceType == 1）：进群 AIO 自动预拉缩略图 -> 拦截
        //    - triggerType == 0（通常伴随 downSourceType == 2）：用户主动点击打开大图 / 查看原图 -> 放行并颁发短期票据
        val isManual = when {
            meta.triggerType != null -> meta.triggerType == 0
            meta.downSourceType != null -> meta.downSourceType == 2
            else -> false
        }
        if (isManual) {
            if (!meta.peerUid.isNullOrBlank() && meta.msgId != 0L) {
                tickets.grantForElement(
                    peerUid = meta.peerUid,
                    msgId = meta.msgId,
                    elementId = meta.elementId,
                    nowMs = nowMs,
                    ttlMs = config.ticketTtlSeconds * 1000L,
                )
            }
            return Decision.ALLOW to "manual_trigger"
        }

        // 4) 拦截自动拉取（triggerType == 1 等后台/气泡自动预拉）
        return Decision.BLOCK to "auto_download_blocked"
    }

    fun shouldBlockCall(
        ctx: Context?,
        processName: String,
        methodName: String,
        args: List<Any?>,
        config: TabiConfig,
        tickets: DownloadTicketStore,
        state: SharedRuntimeState,
    ): Boolean {
        val meta = extractMeta(args)
        if (meta == null) {
            if (config.enableDownloadProbe) {
                DownloadProbe.record(ctx, processName, methodName, args, "ALLOW:no_meta")
            }
            return false
        }
        val nowMs = SystemClock.elapsedRealtime()
        val (decision, reason) = decide(meta, config, tickets, nowMs)
        if (config.enableDownloadProbe) {
            DownloadProbe.record(ctx, processName, methodName, args, "${decision.name}:$reason")
        }
        if (decision == Decision.BLOCK) {
            state.recordBlockedDownload()
            if (config.verboseLog) {
                Log.i(
                    TAG,
                    "blocked auto download peer=${meta.peerUid} msg=${meta.msgId} " +
                        "dlType=${meta.downloadType} thumb=${meta.thumbSize} trigger=${meta.triggerType}",
                )
            }
            return true
        }
        return false
    }
}
