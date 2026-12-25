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
    private val PIC_TYPE_NAMES = listOf("picType")
    private val SOURCE_PATH_NAMES = listOf("sourcePath")
    private val PIC_WIDTH_NAMES = listOf("picWidth")
    private val PIC_HEIGHT_NAMES = listOf("picHeight")
    private val FILE_SIZE_NAMES = listOf("fileSize")
    private val THUMB_FILE_SIZE_NAMES = listOf("thumbFileSize")
    private val MD5_NAMES = listOf("md5HexStr", "md5")
    private val ORIGIN_MD5_NAMES = listOf("originImageMd5")
    private val FILE_NAME_NAMES = listOf("fileName")
    private val ORIGINAL_NAMES = listOf("original", "isOriginal")
    private val THUMB_PATH_NAMES = listOf("thumbPath")

    /** QQNT `PicElement.picType` 中 JPEG 的标准常量值（1000=JPG, 1001=PNG, 1002=WEBP, 2000=GIF）。 */
    private const val PIC_TYPE_JPEG = 1000

    data class RewriteSummary(
        val rewrittenCount: Int,
        val savedBytes: Long,
    )

    fun rewriteElements(
        elements: List<*>,
        cacheBaseDir: File,
        spec: CompressSpec,
        verboseLog: Boolean = false,
        probeLogger: ((tag: String, pic: Any, detail: String) -> Unit)? = null,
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
                probeLogger?.invoke("SEND:skip_emoji", pic, "picSubType=$subType")
                continue
            }

            val sourcePath = Reflect.readString(pic, SOURCE_PATH_NAMES)
            if (sourcePath.isNullOrBlank()) {
                probeLogger?.invoke("SEND:skip_no_path", pic, "sourcePath is blank")
                continue
            }
            val srcFile = File(sourcePath)
            probeLogger?.invoke(
                "SEND:before",
                pic,
                "srcExists=${srcFile.isFile} srcLen=${if (srcFile.isFile) srcFile.length() else -1} " +
                    "spec=${spec.shortTag()}/${spec.maxLongEdge}px/bypass=${spec.bypassQqRecompress}",
            )

            when (val res = compressor(srcFile, cacheBaseDir, spec)) {
                is ImageCompressor.Result.Compressed -> {
                    val finalFile = placeCanonicalOutputIfQqOwned(srcFile, res.outputFile, res.md5HexLower)
                    val adjusted = if (finalFile == res.outputFile) res else res.copy(outputFile = finalFile)
                    if (applyCompressedMetadata(pic, adjusted, spec.bypassQqRecompress)) {
                        rewritten++
                        val diff = (adjusted.originalBytes - adjusted.sizeBytes).coerceAtLeast(0L)
                        savedBytes += diff
                        val summaryMsg = "compressed ${adjusted.originalBytes / 1024}KB -> ${adjusted.sizeBytes / 1024}KB " +
                            "(${adjusted.width}x${adjusted.height}, bypass=${spec.bypassQqRecompress}, " +
                            "outExists=${finalFile.isFile}, outLen=${finalFile.length()})"
                        Log.i(TAG, summaryMsg)
                        probeLogger?.invoke("SEND:after", pic, summaryMsg)
                    } else {
                        probeLogger?.invoke("SEND:meta_failed", pic, "applyCompressedMetadata returned false")
                    }
                }
                is ImageCompressor.Result.Skipped -> {
                    if (verboseLog) Log.d(TAG, "skipped $sourcePath: ${res.reason}")
                    probeLogger?.invoke("SEND:skipped", pic, "reason=${res.reason}")
                }
                is ImageCompressor.Result.Failed -> {
                    Log.w(TAG, "compress failed for $sourcePath: ${res.cause}")
                    probeLogger?.invoke("SEND:failed", pic, "cause=${res.cause}")
                }
            }
        }
        return RewriteSummary(rewritten, savedBytes)
    }

    /**
     * 若 QQ 在调用 `sendMsg` 前已把原图拷贝到自己的 `nt_data/Pic/.../Ori/` 目录，
     * 则将压缩后的低清 JPEG 直接落盘到同目录下的 `<md5>.jpg`（严格贴合 NTKernel 预期路径）；
     * 若原图来自用户相册目录（如 `/DCIM/`），绝不污染相册，继续使用模块私有缓存目录。
     */
    internal fun placeCanonicalOutputIfQqOwned(srcFile: File, compressedFile: File, md5Lower: String): File {
        val srcPath = srcFile.absolutePath.replace('\\', '/')
        if (!isQqOwnedStoragePath(srcPath)) return compressedFile
        val parent = srcFile.parentFile ?: return compressedFile
        if (!parent.isDirectory || !parent.canWrite()) return compressedFile
        val target = File(parent, "$md5Lower.jpg")
        if (target.absolutePath == compressedFile.absolutePath) return compressedFile
        return runCatching {
            compressedFile.copyTo(target, overwrite = true)
            if (target.isFile && target.length() == compressedFile.length()) {
                target
            } else {
                compressedFile
            }
        }.getOrDefault(compressedFile)
    }

    internal fun isQqOwnedStoragePath(path: String): Boolean {
        val norm = path.replace('\\', '/').lowercase()
        return norm.contains("/com.tencent.mobileqq/") ||
            norm.contains("/nt_data/") ||
            norm.contains("/nt_qq/")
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
        // 压缩产物固定为 JPEG，同步修正 picType=1000（避免 PNG 截图保留 picType=1001 导致内核/服务端校验失败）
        Reflect.writeMember(pic, PIC_TYPE_NAMES, PIC_TYPE_JPEG)

        val oldMd5 = Reflect.readString(pic, MD5_NAMES)
        val md5 = matchCase(compressed.md5HexLower, oldMd5)
        Reflect.writeMember(pic, MD5_NAMES, md5)

        // 仅在「直传压缩图（original=true）」时同步更新 originImageMd5，并保持原有大小写格式；
        // 非原图通道保留原始 originImageMd5，贴合 QQ 原生 sendMsg 行为。
        if (bypassQqRecompress) {
            val oldOriginMd5 = Reflect.readString(pic, ORIGIN_MD5_NAMES)
            if (!oldOriginMd5.isNullOrBlank()) {
                Reflect.writeMember(pic, ORIGIN_MD5_NAMES, matchCase(compressed.md5HexLower, oldOriginMd5))
            }
        }

        // QQNT 将 fileName 设为 `<md5>.jpg`，与 md5HexStr 保持严格一致
        val newFileName = "$md5.jpg"
        Reflect.writeMember(pic, FILE_NAME_NAMES, newFileName)

        // 若开启「避免 QQ 二次重压」，将 original 置 true 让 QQ 直接透传已压好的低清 JPEG
        Reflect.writeMember(pic, ORIGINAL_NAMES, bypassQqRecompress)

        // 仅当原对象已填入有效 thumbFileSize（> 0）时才同步改写，避免 QQ 传 0 时被篡改为非零
        val oldThumbSize = Reflect.readInt(pic, THUMB_FILE_SIZE_NAMES)
        if (oldThumbSize != null && oldThumbSize > 0) {
            Reflect.writeMember(pic, THUMB_FILE_SIZE_NAMES, compressed.sizeBytes.toInt())
        }

        // 保留并更新已有 thumbPath 映射到新的压缩小图（不可 clear，否则发送气泡可能提示「加载失败」）
        @Suppress("UNCHECKED_CAST")
        val thumbMap = Reflect.readMember(pic, THUMB_PATH_NAMES) as? MutableMap<Any?, Any?>
        if (thumbMap != null && thumbMap.isNotEmpty()) {
            val outPath = compressed.outputFile.absolutePath
            for (k in thumbMap.keys.toList()) {
                runCatching { thumbMap[k] = outPath }
            }
        }
        return true
    }

    private fun matchCase(lowerHex: String, sample: String?): String =
        if (!sample.isNullOrEmpty() && sample.all { !it.isLetter() || it.isUpperCase() }) {
            lowerHex.uppercase()
        } else {
            lowerHex
        }

    internal fun normalizeJpgFileName(oldName: String?, fallback: String): String {
        if (oldName.isNullOrBlank()) return fallback
        val dot = oldName.lastIndexOf('.')
        return if (dot > 0) oldName.substring(0, dot) + ".jpg" else "$oldName.jpg"
    }
}
