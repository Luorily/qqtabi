/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.core

import io.github.luorily.qqtabi.config.CompressMode
import io.github.luorily.qqtabi.config.TabiConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedRuntimeStateTest {

    @Test
    fun lowResToggleAndTempOverrideAndTicketsWork() {
        val state = SharedRuntimeState()

        state.setLowResActive(true, nowMs = 10_000L)
        assertTrue(state.readLowResSelection(nowMs = 11_000L).active)
        // 超时自动失效防残留
        assertFalse(state.readLowResSelection(nowMs = 10_000L + SharedRuntimeState.LOW_RES_STALE_MS + 1L).active)

        state.setTempOverride(CompressMode.TARGET_SIZE, 60, 960, 50, nowMs = 20_000L)
        val sel = state.readLowResSelection(nowMs = 21_000L)
        assertTrue(sel.active)
        assertTrue(sel.hasOverride)
        val spec = sel.effectiveSpec(TabiConfig.DEFAULT)
        assertEquals(60, spec.targetSizeKb)
        assertEquals(960, spec.maxLongEdge)

        state.grantDownloadTicket("e:123/45/6", nowMs = 20_000L, ttlMs = 30_000L)
        assertTrue(state.hasValidDownloadTicket("e:123/45/6", nowMs = 45_000L))
        assertFalse(state.hasValidDownloadTicket("e:123/45/6", nowMs = 55_000L))

        state.recordCompression(500_000L)
        state.recordBlockedDownload()
        val stats = state.readStats()
        assertEquals(1L, stats.compressedImages)
        assertEquals(500_000L, stats.savedBytes)
        assertEquals(1L, stats.blockedDownloads)
    }
}
