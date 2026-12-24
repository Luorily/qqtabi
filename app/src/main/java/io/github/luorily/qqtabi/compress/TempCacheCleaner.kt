/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.compress

import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 低清压缩产物的临时缓存管理。
 *
 * `MsgService.sendMsg` 返回不代表图片已经上传完毕（弱网下 NTKernel 可能异步重试几十秒），
 * 因此绝不在发送瞬间删除文件，而是按「保留窗口 + 总容量配额」延迟回收。
 */
object TempCacheCleaner {

    private const val TAG = "QQTabi.Cache"
    private const val DIR_NAME = "qqtabi_tmp"
    private const val RETENTION_MS = 30 * 60_000L
    private const val MIN_PROTECT_MS = 90_000L
    private const val MAX_CACHE_BYTES = 30L * 1024L * 1024L

    private val seq = AtomicInteger(0)

    fun cacheDir(baseCacheDir: File): File = File(baseCacheDir, DIR_NAME).apply {
        if (!exists()) mkdirs()
    }

    fun newOutputFile(baseCacheDir: File, ext: String = "jpg"): File {
        val dir = cacheDir(baseCacheDir)
        val name = "tabi_${System.currentTimeMillis()}_${seq.incrementAndGet()}.$ext"
        return File(dir, name)
    }

    fun cacheSizeBytes(baseCacheDir: File): Long {
        val dir = File(baseCacheDir, DIR_NAME)
        if (!dir.isDirectory) return 0L
        return dir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    fun clearAll(baseCacheDir: File): Int {
        val dir = File(baseCacheDir, DIR_NAME)
        if (!dir.isDirectory) return 0
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) removed++
        }
        return removed
    }

    fun pruneExpired(baseCacheDir: File, nowWallMs: Long = System.currentTimeMillis()): Int {
        val dir = File(baseCacheDir, DIR_NAME)
        if (!dir.isDirectory) return 0
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return 0
        var removed = 0
        var remainingBytes = 0L
        val kept = ArrayList<File>(files.size)

        for (f in files) {
            val age = nowWallMs - f.lastModified()
            if (age > RETENTION_MS) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            } else {
                kept.add(f)
                remainingBytes += f.length()
            }
        }

        // 若仍超出配额，按最旧优先淘汰，但绝不删除刚生成 90 秒内的文件
        for (f in kept) {
            if (remainingBytes <= MAX_CACHE_BYTES) break
            val age = nowWallMs - f.lastModified()
            if (age < MIN_PROTECT_MS) continue
            val len = f.length()
            if (runCatching { f.delete() }.getOrDefault(false)) {
                remainingBytes -= len
                removed++
            }
        }
        if (removed > 0) {
            Log.i(TAG, "pruned $removed temp image(s), remaining=${remainingBytes / 1024}KB")
        }
        return removed
    }
}
