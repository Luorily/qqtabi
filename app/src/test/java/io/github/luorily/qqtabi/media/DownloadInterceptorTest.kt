/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.media

import io.github.luorily.qqtabi.config.TabiConfig
import io.github.luorily.qqtabi.core.SharedRuntimeState
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadInterceptorTest {

    @Test
    fun blocksAutoGroupDownloadAndAllowsManualAndTickets() {
        val state = SharedRuntimeState()
        val tickets = DownloadTicketStore { state }
        val cfg = TabiConfig(
            travelModeEnabled = true,
            blockGroupAutoDownload = true,
            allowEmojiAutoDownload = true,
            whitelistGroups = listOf("999999"),
        )

        val autoReq = DownloadInterceptor.RequestMeta(
            chatType = 2,
            isGroup = true,
            peerUid = "123456",
            msgId = 42L,
            elementId = 7L,
            downloadType = 2,
            thumbSize = 720,
            triggerType = 1,
            downSourceType = 1,
            subType = 0,
        )
        assertEquals(
            DownloadInterceptor.Decision.BLOCK,
            DownloadInterceptor.decide(autoReq, cfg, tickets, nowMs = 1_000L).first,
        )

        // 用户手动点击打开大图（triggerType == 0, downSourceType == 2）后放行并颁发短期票据
        val manualReq = autoReq.copy(triggerType = 0, downSourceType = 2)
        assertEquals(
            DownloadInterceptor.Decision.ALLOW,
            DownloadInterceptor.decide(manualReq, cfg, tickets, nowMs = 2_000L).first,
        )
        // 随后同一张图查看原图或返回聊天页刷新气泡（即使 triggerType == 1）也会命中放行票据
        assertEquals(
            DownloadInterceptor.Decision.ALLOW,
            DownloadInterceptor.decide(autoReq, cfg, tickets, nowMs = 3_000L).first,
        )
        assertEquals(
            DownloadInterceptor.Decision.ALLOW,
            DownloadInterceptor.decide(
                manualReq.copy(downloadType = 1, thumbSize = 0),
                cfg,
                tickets,
                nowMs = 3_500L,
            ).first,
        )

        // 白名单群放行
        val wlReq = autoReq.copy(peerUid = "999999", msgId = 99L)
        assertEquals(
            DownloadInterceptor.Decision.ALLOW,
            DownloadInterceptor.decide(wlReq, cfg, tickets, nowMs = 3_000L).first,
        )

        // 表情包放行
        val emojiReq = autoReq.copy(msgId = 100L, subType = 1)
        assertEquals(
            DownloadInterceptor.Decision.ALLOW,
            DownloadInterceptor.decide(emojiReq, cfg, tickets, nowMs = 3_000L).first,
        )
    }
}
