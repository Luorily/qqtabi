/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.media

import io.github.luorily.qqtabi.core.SharedRuntimeState
import java.util.Collections

/**
 * 用户主动点击图片后颁发的按需下载放行票据：
 *  - 跨进程短期票据写入 [SharedRuntimeState]（支持主进程点击、:MSF 进程拉取）；
 *  - 同进程内对已手动打开过的图片维护轻量 LRU，避免滑走再滑回后被二次拦截。
 */
class DownloadTicketStore(
    private val stateProvider: () -> SharedRuntimeState,
) {
    private val approvedLru: MutableSet<String> = Collections.synchronizedSet(
        Collections.newSetFromMap(
            object : LinkedHashMap<String, Boolean>(128, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
                    size > MAX_LRU
            },
        ),
    )

    fun grantForElement(
        peerUid: String?,
        msgId: Long,
        elementId: Long,
        nowMs: Long,
        ttlMs: Long,
    ) {
        val state = stateProvider()
        if (!peerUid.isNullOrBlank() && msgId != 0L && elementId != 0L) {
            val exact = exactKey(peerUid, msgId, elementId)
            approvedLru.add(exact)
            state.grantDownloadTicket(exact, nowMs, ttlMs)
        }
        if (!peerUid.isNullOrBlank() && msgId != 0L) {
            val msgKey = msgKey(peerUid, msgId)
            approvedLru.add(msgKey)
            state.grantDownloadTicket(msgKey, nowMs, ttlMs)
        }
    }

    fun isAllowed(peerUid: String?, msgId: Long, elementId: Long, nowMs: Long): Boolean {
        if (peerUid.isNullOrBlank() || msgId == 0L) return false
        val state = stateProvider()
        if (elementId != 0L) {
            val exact = exactKey(peerUid, msgId, elementId)
            if (exact in approvedLru || state.hasValidDownloadTicket(exact, nowMs)) {
                approvedLru.add(exact)
                return true
            }
        }
        val mKey = msgKey(peerUid, msgId)
        if (mKey in approvedLru || state.hasValidDownloadTicket(mKey, nowMs)) {
            approvedLru.add(mKey)
            return true
        }
        return false
    }

    fun clearLocal() {
        approvedLru.clear()
    }

    companion object {
        private const val MAX_LRU = 512

        fun exactKey(peerUid: String, msgId: Long, elementId: Long): String =
            "e:$peerUid/$msgId/$elementId"

        fun msgKey(peerUid: String, msgId: Long): String =
            "m:$peerUid/$msgId"
    }
}
