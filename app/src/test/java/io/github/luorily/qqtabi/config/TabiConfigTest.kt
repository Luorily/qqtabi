/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TabiConfigTest {

    @Test
    fun roundTripJsonPreservesAllFields() {
        val original = TabiConfig(
            travelModeEnabled = true,
            blockGroupAutoDownload = true,
            applyDownloadBlockToC2c = true,
            allowEmojiAutoDownload = false,
            whitelistGroups = listOf("12345678", "98765432"),
            ticketTtlSeconds = 120,
            injectPickerButton = true,
            autoSelectLowResInTravelMode = false,
            compressMode = CompressMode.QUALITY_SCALE,
            targetSizeKb = 75,
            maxLongEdge = 1080,
            jpegQuality = 45,
            skipGifAndAnimated = false,
            bypassQqRecompress = false,
            enableDownloadProbe = true,
            verboseLog = true,
        )

        val decoded = TabiConfig.decode(original.toJson())
        assertEquals(original, decoded)
    }

    @Test
    fun downloadScopeHonorsTravelModeAndWhitelist() {
        val off = TabiConfig(travelModeEnabled = false, blockGroupAutoDownload = true)
        assertFalse(off.shouldBlockAutoDownload(isGroup = true, peerUid = "10001"))

        val on = TabiConfig(
            travelModeEnabled = true,
            blockGroupAutoDownload = true,
            applyDownloadBlockToC2c = false,
            whitelistGroups = listOf("888888"),
        )
        assertTrue(on.shouldBlockAutoDownload(isGroup = true, peerUid = "10001"))
        assertFalse(on.shouldBlockAutoDownload(isGroup = true, peerUid = "888888"))
        assertFalse(on.shouldBlockAutoDownload(isGroup = false, peerUid = "10001"))
    }

    @Test
    fun clampOutOfRangeCompressionNumbers() {
        val raw = """
            {
              "travelModeEnabled": true,
              "compress": { "targetSizeKb": 3, "maxLongEdge": 50, "jpegQuality": 200 },
              "download": { "ticketTtlSeconds": 1 }
            }
        """.trimIndent()
        val cfg = TabiConfig.decode(raw)
        assertEquals(TabiConfig.MIN_TARGET_KB, cfg.targetSizeKb)
        assertEquals(TabiConfig.MIN_LONG_EDGE, cfg.maxLongEdge)
        assertEquals(TabiConfig.MAX_QUALITY, cfg.jpegQuality)
        assertEquals(10, cfg.ticketTtlSeconds)
    }
}
