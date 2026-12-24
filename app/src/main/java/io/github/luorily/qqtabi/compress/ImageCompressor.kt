/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.compress

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import io.github.luorily.qqtabi.config.CompressMode
import io.github.luorily.qqtabi.config.CompressSpec
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 纯 Android Framework 低清图片压缩引擎（零第三方依赖）：
 *  - 自动检测并跳过 GIF / 动图 WebP / APNG，防止动图发成静态图；
 *  - 读取 EXIF Orientation 矫正拍摄旋转与镜像方向；
 *  - 支持「目标文件大小（KB 上限二分搜索 + 分辨率阶梯收敛）」与「固定长边 + 画质比例」双模式。
 */
object ImageCompressor {

    private const val MIN_SEARCH_QUALITY = 18
    private const val MAX_SEARCH_QUALITY = 86
    private const val MIN_FALLBACK_LONG_EDGE = 320

    sealed interface Result {
        data class Compressed(
            val outputFile: File,
            val width: Int,
            val height: Int,
            val sizeBytes: Long,
            val md5HexLower: String,
            val originalBytes: Long,
        ) : Result

        data class Skipped(val reason: String) : Result
        data class Failed(val cause: String) : Result
    }

    fun compress(srcFile: File, cacheBaseDir: File, spec: CompressSpec): Result {
        if (!srcFile.isFile || !srcFile.canRead()) {
            return Result.Failed("source unreadable: ${srcFile.absolutePath}")
        }
        val origSize = srcFile.length()
        if (origSize <= 0L) return Result.Failed("empty file")

        if (spec.skipGifAndAnimated && isAnimatedImage(srcFile)) {
            return Result.Skipped("animated_image")
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(srcFile.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) {
            return Result.Failed("not decodable bitmap")
        }

        val orientation = readExifOrientation(srcFile)
        val swapDims = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE
        val orientedW = if (swapDims) rawH else rawW
        val orientedH = if (swapDims) rawW else rawH

        val targetBytes = spec.targetSizeKb.toLong() * 1024L
        if (spec.mode == CompressMode.TARGET_SIZE &&
            origSize <= targetBytes &&
            max(orientedW, orientedH) <= spec.maxLongEdge
        ) {
            return Result.Skipped("already_within_target")
        }

        val (targetW, targetH) = computeTargetDimensions(orientedW, orientedH, spec.maxLongEdge)
        val sampleSize = computeInSampleSize(rawW, rawH, max(targetW, targetH))

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bitmap = BitmapFactory.decodeFile(srcFile.absolutePath, decodeOpts)
            ?: return Result.Failed("decode returned null")

        try {
            bitmap = applyOrientationAndScale(bitmap, orientation, spec.maxLongEdge)
            val encoded = when (spec.mode) {
                CompressMode.QUALITY_SCALE -> encodeFixedQuality(bitmap, spec.jpegQuality)
                CompressMode.TARGET_SIZE -> encodeToTargetSize(bitmap, targetBytes)
            }
            val finalBitmap = encoded.bitmap
            val bytes = encoded.bytes
            val outFile = TempCacheCleaner.newOutputFile(cacheBaseDir, "jpg")
            outFile.writeBytes(bytes)
            val result = Result.Compressed(
                outputFile = outFile,
                width = finalBitmap.width,
                height = finalBitmap.height,
                sizeBytes = bytes.size.toLong(),
                md5HexLower = md5HexLower(bytes),
                originalBytes = origSize,
            )
            if (finalBitmap !== bitmap) finalBitmap.recycle()
            return result
        } catch (t: Throwable) {
            return Result.Failed(t.message ?: t.javaClass.simpleName)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private class EncodedBitmap(val bitmap: Bitmap, val bytes: ByteArray)

    private fun encodeFixedQuality(bitmap: Bitmap, quality: Int): EncodedBitmap {
        val baos = ByteArrayOutputStream(32 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(15, 95), baos)
        return EncodedBitmap(bitmap, baos.toByteArray())
    }

    private fun encodeToTargetSize(initial: Bitmap, targetBytes: Long): EncodedBitmap {
        var working = initial
        var bestBytes = compressJpeg(working, MAX_SEARCH_QUALITY)
        if (bestBytes.size <= targetBytes) {
            return EncodedBitmap(working, bestBytes)
        }

        // 先尝试在当前分辨率下对 JPEG 质量二分搜索，若最低质量仍超标则按 0.75x 阶梯缩小分辨率
        for (scaleStep in 0 until 6) {
            val minBytes = compressJpeg(working, MIN_SEARCH_QUALITY)
            if (minBytes.size <= targetBytes) {
                val chosen = binarySearchQuality(working, targetBytes, minBytes)
                return EncodedBitmap(working, chosen)
            }
            bestBytes = minBytes
            val curLong = max(working.width, working.height)
            if (curLong <= MIN_FALLBACK_LONG_EDGE) break
            val nextLong = (curLong * 0.75f).roundToInt().coerceAtLeast(MIN_FALLBACK_LONG_EDGE)
            val (nw, nh) = computeTargetDimensions(working.width, working.height, nextLong)
            if (nw == working.width && nh == working.height) break
            val scaled = Bitmap.createScaledBitmap(working, nw, nh, true)
            if (working !== initial) working.recycle()
            working = scaled
        }
        return EncodedBitmap(working, bestBytes)
    }

    private fun binarySearchQuality(bitmap: Bitmap, targetBytes: Long, floorBytes: ByteArray): ByteArray {
        var lo = MIN_SEARCH_QUALITY
        var hi = MAX_SEARCH_QUALITY
        var best = floorBytes
        // 5 次迭代即可把质量收敛到 ~2 步长精度，兼顾速度与体积利用率
        repeat(5) {
            val mid = (lo + hi + 1) / 2
            val candidate = compressJpeg(bitmap, mid)
            if (candidate.size <= targetBytes) {
                best = candidate
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val baos = ByteArrayOutputStream(32 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        return baos.toByteArray()
    }

    private fun applyOrientationAndScale(src: Bitmap, orientation: Int, maxLongEdge: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> Unit
        }

        val rotated = if (!matrix.isIdentity) {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true).also {
                if (it !== src) src.recycle()
            }
        } else {
            src
        }

        val (tw, th) = computeTargetDimensions(rotated.width, rotated.height, maxLongEdge)
        if (tw == rotated.width && th == rotated.height) return rotated
        return Bitmap.createScaledBitmap(rotated, tw, th, true).also {
            if (it !== rotated) rotated.recycle()
        }
    }

    private fun readExifOrientation(file: File): Int = runCatching {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    // -------------------------------------------------------------------------
    // Pure Algorithmic Helpers (Covered by JVM Unit Tests)
    // -------------------------------------------------------------------------

    internal fun computeTargetDimensions(srcW: Int, srcH: Int, maxLongEdge: Int): Pair<Int, Int> {
        val limit = maxLongEdge.coerceAtLeast(1)
        val longEdge = max(srcW, srcH)
        if (longEdge <= limit) return srcW to srcH
        val ratio = limit.toDouble() / longEdge.toDouble()
        val w = (srcW * ratio).roundToInt().coerceAtLeast(1)
        val h = (srcH * ratio).roundToInt().coerceAtLeast(1)
        return w to h
    }

    internal fun computeInSampleSize(srcW: Int, srcH: Int, maxLongEdge: Int): Int {
        var sample = 1
        val longEdge = max(srcW, srcH)
        val limit = maxLongEdge.coerceAtLeast(1)
        while ((longEdge / (sample * 2)) >= limit) {
            sample *= 2
        }
        return sample
    }

    /**
     * 通过文件头魔数检测 GIF / 动图 WebP / APNG，不依赖扩展名。
     */
    internal fun isAnimatedImage(file: File): Boolean = runCatching {
        val header = ByteArray(min(file.length(), 4096L).toInt())
        if (header.size < 12) return false
        FileInputStream(file).use { fis ->
            var offset = 0
            while (offset < header.size) {
                val n = fis.read(header, offset, header.size - offset)
                if (n <= 0) break
                offset += n
            }
        }
        isAnimatedBytes(header)
    }.getOrDefault(false)

    internal fun isAnimatedBytes(header: ByteArray): Boolean {
        if (header.size < 12) return false
        // 1) GIF87a / GIF89a
        if (header[0] == 'G'.code.toByte() && header[1] == 'I'.code.toByte() && header[2] == 'F'.code.toByte() &&
            header[3] == '8'.code.toByte() && (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
            header[5] == 'a'.code.toByte()
        ) {
            return true
        }
        // 2) WebP (RIFF....WEBP + VP8X animation bit 或 ANIM chunk)
        if (header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() && header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() && header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() && header[11] == 'P'.code.toByte()
        ) {
            if (header.size >= 21 &&
                header[12] == 'V'.code.toByte() && header[13] == 'P'.code.toByte() &&
                header[14] == '8'.code.toByte() && header[15] == 'X'.code.toByte()
            ) {
                if ((header[20].toInt() and 0x02) != 0) return true
            }
            if (containsAscii(header, "ANIM")) return true
        }
        // 3) APNG (PNG 魔数 + IDAT 前存在 acTL chunk)
        if (header[0] == 0x89.toByte() && header[1] == 0x50.toByte() && header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() && header[4] == 0x0D.toByte() && header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() && header[7] == 0x0A.toByte()
        ) {
            val idatIdx = indexOfAscii(header, "IDAT")
            val actlIdx = indexOfAscii(header, "acTL")
            if (actlIdx in 8 until (if (idatIdx > 0) idatIdx else header.size)) return true
        }
        return false
    }

    private fun containsAscii(bytes: ByteArray, token: String): Boolean = indexOfAscii(bytes, token) >= 0

    private fun indexOfAscii(bytes: ByteArray, token: String): Int {
        val needle = token.toByteArray(Charsets.US_ASCII)
        val limit = bytes.size - needle.size
        outer@ for (i in 0..limit) {
            for (j in needle.indices) {
                if (bytes[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    internal fun md5HexLower(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(bytes)
        val chars = CharArray(digest.size * 2)
        val hex = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}
