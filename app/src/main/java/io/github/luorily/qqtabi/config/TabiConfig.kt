/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.config

import org.json.JSONArray
import org.json.JSONObject

enum class CompressMode(val wire: String) {
    TARGET_SIZE("TARGET_SIZE"),
    QUALITY_SCALE("QUALITY_SCALE"),
    ;

    companion object {
        fun fromWire(value: String?): CompressMode =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: TARGET_SIZE
    }
}

enum class CompressPreset(
    val label: String,
    val subtitle: String,
    val mode: CompressMode,
    val targetSizeKb: Int,
    val maxLongEdge: Int,
    val jpegQuality: Int,
) {
    ULTRA_LITE("极省（高铁/机上）", "限制 ≤ 50 KB · 长边 ≤ 960px", CompressMode.TARGET_SIZE, 50, 960, 50),
    TRAVEL("轻旅（推荐）", "限制 ≤ 100 KB · 长边 ≤ 1280px", CompressMode.TARGET_SIZE, 100, 1280, 60),
    CLEAR("清晰省流", "限制 ≤ 250 KB · 长边 ≤ 1600px", CompressMode.TARGET_SIZE, 250, 1600, 75),
    CUSTOM_SCALE("固定压缩率", "按长边分辨率 + 固定 JPEG 画质压缩", CompressMode.QUALITY_SCALE, 100, 1280, 55),
}

data class CompressSpec(
    val mode: CompressMode,
    val targetSizeKb: Int,
    val maxLongEdge: Int,
    val jpegQuality: Int,
    val skipGifAndAnimated: Boolean,
    val bypassQqRecompress: Boolean,
) {
    fun shortTag(): String = when (mode) {
        CompressMode.TARGET_SIZE -> "${targetSizeKb}K"
        CompressMode.QUALITY_SCALE -> "${jpegQuality}%"
    }
}

data class TabiConfig(
    val version: Int = CURRENT_VERSION,
    val travelModeEnabled: Boolean = false,
    // 群聊图片按需下载策略
    val blockGroupAutoDownload: Boolean = true,
    val applyDownloadBlockToC2c: Boolean = false,
    val allowEmojiAutoDownload: Boolean = true,
    val whitelistGroups: List<String> = emptyList(),
    val ticketTtlSeconds: Int = 60,
    // 低清压缩发图策略
    val injectPickerButton: Boolean = true,
    val autoSelectLowResInTravelMode: Boolean = true,
    val compressMode: CompressMode = CompressMode.TARGET_SIZE,
    val targetSizeKb: Int = 100,
    val maxLongEdge: Int = 1280,
    val jpegQuality: Int = 60,
    val skipGifAndAnimated: Boolean = true,
    val bypassQqRecompress: Boolean = true,
    // 调试与真机探针
    val enableDownloadProbe: Boolean = false,
    val verboseLog: Boolean = false,
) {
    fun compressSpec(): CompressSpec = CompressSpec(
        mode = compressMode,
        targetSizeKb = targetSizeKb.coerceIn(MIN_TARGET_KB, MAX_TARGET_KB),
        maxLongEdge = maxLongEdge.coerceIn(MIN_LONG_EDGE, MAX_LONG_EDGE),
        jpegQuality = jpegQuality.coerceIn(MIN_QUALITY, MAX_QUALITY),
        skipGifAndAnimated = skipGifAndAnimated,
        bypassQqRecompress = bypassQqRecompress,
    )

    fun isGroupWhitelisted(peerUid: String?): Boolean {
        if (peerUid.isNullOrBlank()) return false
        val trimmed = peerUid.trim()
        return whitelistGroups.any { it.trim() == trimmed }
    }

    fun shouldBlockAutoDownload(isGroup: Boolean, peerUid: String?): Boolean {
        if (!travelModeEnabled) return false
        if (isGroup) {
            if (!blockGroupAutoDownload) return false
            return !isGroupWhitelisted(peerUid)
        }
        return applyDownloadBlockToC2c
    }

    fun matchingPresetIndex(): Int {
        if (compressMode == CompressMode.QUALITY_SCALE) return CompressPreset.CUSTOM_SCALE.ordinal
        return CompressPreset.entries.indexOfFirst {
            it.mode == CompressMode.TARGET_SIZE &&
                it.targetSizeKb == targetSizeKb &&
                it.maxLongEdge == maxLongEdge
        }
    }

    fun withPreset(preset: CompressPreset): TabiConfig = copy(
        compressMode = preset.mode,
        targetSizeKb = preset.targetSizeKb,
        maxLongEdge = preset.maxLongEdge,
        jpegQuality = preset.jpegQuality,
    )

    fun toJson(): String {
        val root = JSONObject()
        root.put("version", version)
        root.put("travelModeEnabled", travelModeEnabled)

        val dl = JSONObject()
        dl.put("blockGroupAutoDownload", blockGroupAutoDownload)
        dl.put("applyDownloadBlockToC2c", applyDownloadBlockToC2c)
        dl.put("allowEmojiAutoDownload", allowEmojiAutoDownload)
        dl.put("whitelistGroups", JSONArray(whitelistGroups.map { it.trim() }.filter { it.isNotEmpty() }.distinct()))
        dl.put("ticketTtlSeconds", ticketTtlSeconds.coerceIn(10, 600))
        root.put("download", dl)

        val cp = JSONObject()
        cp.put("injectPickerButton", injectPickerButton)
        cp.put("autoSelectLowResInTravelMode", autoSelectLowResInTravelMode)
        cp.put("mode", compressMode.wire)
        cp.put("targetSizeKb", targetSizeKb.coerceIn(MIN_TARGET_KB, MAX_TARGET_KB))
        cp.put("maxLongEdge", maxLongEdge.coerceIn(MIN_LONG_EDGE, MAX_LONG_EDGE))
        cp.put("jpegQuality", jpegQuality.coerceIn(MIN_QUALITY, MAX_QUALITY))
        cp.put("skipGifAndAnimated", skipGifAndAnimated)
        cp.put("bypassQqRecompress", bypassQqRecompress)
        root.put("compress", cp)

        val dbg = JSONObject()
        dbg.put("enableDownloadProbe", enableDownloadProbe)
        dbg.put("verboseLog", verboseLog)
        root.put("debug", dbg)
        return root.toString(2)
    }

    companion object {
        const val CURRENT_VERSION = 1
        const val MIN_TARGET_KB = 15
        const val MAX_TARGET_KB = 2048
        const val MIN_LONG_EDGE = 320
        const val MAX_LONG_EDGE = 4096
        const val MIN_QUALITY = 15
        const val MAX_QUALITY = 95

        val DEFAULT = TabiConfig()

        fun decode(text: String): TabiConfig {
            val root = JSONObject(text)
            val dl = root.optJSONObject("download") ?: JSONObject()
            val cp = root.optJSONObject("compress") ?: JSONObject()
            val dbg = root.optJSONObject("debug") ?: JSONObject()

            val groups = ArrayList<String>()
            val arr = dl.optJSONArray("whitelistGroups")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i, "").trim()
                    if (item.isNotEmpty() && item !in groups) groups.add(item)
                }
            }

            return TabiConfig(
                version = root.optInt("version", CURRENT_VERSION),
                travelModeEnabled = root.optBoolean("travelModeEnabled", false),
                blockGroupAutoDownload = dl.optBoolean("blockGroupAutoDownload", true),
                applyDownloadBlockToC2c = dl.optBoolean("applyDownloadBlockToC2c", false),
                allowEmojiAutoDownload = dl.optBoolean("allowEmojiAutoDownload", true),
                whitelistGroups = groups,
                ticketTtlSeconds = dl.optInt("ticketTtlSeconds", 60).coerceIn(10, 600),
                injectPickerButton = cp.optBoolean("injectPickerButton", true),
                autoSelectLowResInTravelMode = cp.optBoolean("autoSelectLowResInTravelMode", true),
                compressMode = CompressMode.fromWire(cp.optString("mode", CompressMode.TARGET_SIZE.wire)),
                targetSizeKb = cp.optInt("targetSizeKb", 100).coerceIn(MIN_TARGET_KB, MAX_TARGET_KB),
                maxLongEdge = cp.optInt("maxLongEdge", 1280).coerceIn(MIN_LONG_EDGE, MAX_LONG_EDGE),
                jpegQuality = cp.optInt("jpegQuality", 60).coerceIn(MIN_QUALITY, MAX_QUALITY),
                skipGifAndAnimated = cp.optBoolean("skipGifAndAnimated", true),
                bypassQqRecompress = cp.optBoolean("bypassQqRecompress", true),
                enableDownloadProbe = dbg.optBoolean("enableDownloadProbe", false),
                verboseLog = dbg.optBoolean("verboseLog", false),
            )
        }

        fun fromJson(text: String?): TabiConfig {
            if (text.isNullOrBlank()) return DEFAULT
            return runCatching { decode(text) }.getOrDefault(DEFAULT)
        }
    }
}
