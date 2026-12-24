/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.compress

import android.util.Log
import io.github.luorily.qqtabi.config.CompressSpec
import io.github.luorily.qqtabi.core.Reflect
import java.io.File

/**
 * 在 `MsgService.sendMsg` 前置钩子中重写普通图片 `PicElement` 的本地路径与元数据字段。
 */
object PicElementRewriter {

    private const val TAG = "QQTabi.PicRewrite"

    private val PIC_ELEM_NAMES = listOf("picElement", "PicElement")
    private val PIC_SUB_TYPE_NAMES = listOf("picSubType")
    private val SOURCE_PATH_NAMES = listOf("sourcePath")
    private val PIC_WIDTH_NAMES = listOf("picWidth")
    private val PIC_HEIGHT_NAMES = listOf("picHeight")
    private val FILE_SIZE_NAMES = listOf("fileSize")
    private val MD5_NAMES = listOf("md5HexStr", "md5")
    private val FILE_NAME_NAMES = listOf("fileName")
    private val ORIGINAL_NAMES = listOf("original", "isOriginal")
    private val THUMB_PATH_NAMES = listOf("thumbPath")

    data class RewriteSummary(
        val rewrittenCount: Int,
        val savedBytes: Long,
    )

    fun rewriteElements(
        elements: List<*>,
        cacheBaseDir: File,
        spec: CompressSpec,
        verboseLog: Boolean = false,
        compressor: (File, File, CompressSpec) -> ImageCompressor.Result = ImageCompressor::compress,
    ): RewriteSummary {
        var rewritten = 0
        var savedBytes = 0L

        for (element in elements) {
            if (element == null) continue
            val pic = Reflect.readMember(element, PIC_ELEM_NAMES) ?: continue

            // 跳过收藏表情/贴纸（picSubType != 0）
            val subType = Reflect.readInt(pic, PIC_SUB_TYPE_NAMES)
            if (subType != null && subType != 0) {
                if (verboseLog) Log.d(TAG, "skip non-photo picSubType=$subType")
                continue
            }

            val sourcePath = Reflect.readString(pic, SOURCE_PATH_NAMES)
            if (sourcePath.isNullOrBlank()) continue
            val srcFile = File(sourcePath)

            when (val res = compressor(srcFile, cacheBaseDir, spec)) {
                is ImageCompressor.Result.Compressed -> {
                    if (applyCompressedMetadata(pic, res, spec.bypassQqRecompress)) {
                        rewritten++
                        val diff = (res.originalBytes - res.sizeBytes).coerceAtLeast(0L)
                        savedBytes += diff
                        Log.i(
                            TAG,
                            "compressed ${res.originalBytes / 1024}KB -> ${res.sizeBytes / 1024}KB " +
                                "(${res.width}x${res.height}, bypass=${spec.bypassQqRecompress})",
                        )
                    }
                }
                is ImageCompressor.Result.Skipped -> {
                    if (verboseLog) Log.d(TAG, "skipped $sourcePath: ${res.reason}")
                }
                is ImageCompressor.Result.Failed -> {
                    Log.w(TAG, "compress failed for $sourcePath: ${res.cause}")
                }
            }
        }
        return RewriteSummary(rewritten, savedBytes)
    }

    internal fun applyCompressedMetadata(
        pic: Any,
        compressed: ImageCompressor.Result.Compressed,
        bypassQqRecompress: Boolean,
    ): Boolean {
        val pathWritten = Reflect.writeMember(pic, SOURCE_PATH_NAMES, compressed.outputFile.absolutePath)
        if (!pathWritten) {
            Log.w(TAG, "failed to write sourcePath on ${pic.javaClass.name}")
            return false
        }
        Reflect.writeMember(pic, PIC_WIDTH_NAMES, compressed.width)
        Reflect.writeMember(pic, PIC_HEIGHT_NAMES, compressed.height)
        Reflect.writeMember(pic, FILE_SIZE_NAMES, compressed.sizeBytes)

        val oldMd5 = Reflect.readString(pic, MD5_NAMES)
        val md5 = if (!oldMd5.isNullOrEmpty() && oldMd5.all { !it.isLetter() || it.isUpperCase() }) {
            compressed.md5HexLower.uppercase()
        } else {
            compressed.md5HexLower
        }
        Reflect.writeMember(pic, MD5_NAMES, md5)

        val oldFileName = Reflect.readString(pic, FILE_NAME_NAMES)
        val newFileName = normalizeJpgFileName(oldFileName, compressed.outputFile.name)
        Reflect.writeMember(pic, FILE_NAME_NAMES, newFileName)

        // 若开启「避免 QQ 二次重压」，将 original 置 true 让 QQ 直接透传已压好的低清 JPEG
        Reflect.writeMember(pic, ORIGINAL_NAMES, bypassQqRecompress)

        // 清理旧缩略图路径映射，避免 NTKernel 复用原图缓存缩略图
        val thumbMap = Reflect.readMember(pic, THUMB_PATH_NAMES)
        if (thumbMap is MutableMap<*, *>) {
            runCatching { thumbMap.clear() }
        }
        return true
    }

    internal fun normalizeJpgFileName(oldName: String?, fallback: String): String {
        if (oldName.isNullOrBlank()) return fallback
        val dot = oldName.lastIndexOf('.')
        return if (dot > 0) oldName.substring(0, dot) + ".jpg" else "$oldName.jpg"
    }
}
