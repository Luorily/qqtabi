/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.core

import io.github.luorily.qqtabi.config.CompressMode
import io.github.luorily.qqtabi.config.CompressSpec
import io.github.luorily.qqtabi.config.TabiConfig
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * 跨进程共享瞬时运行状态（位于 QQ 私有缓存的固定大小 mmap 文件）：
 *  1. 选图栏「低清」勾选态与长按快捷调参的临时覆盖（打通主进程 / :peak / :MSF）；
 *  2. 用户点击群聊图片后颁发的按需下载放行票据（带 TTL）；
 *  3. 轻量累计省流计数（压缩次数、节省字节数、拦截自动拉图次数）。
 */
class SharedRuntimeState private constructor(
    private val buf: ByteBuffer,
    private val channel: FileChannel?,
) : Closeable {

    constructor() : this(ByteBuffer.allocate(TOTAL_SIZE), null)

    data class LowResSelection(
        val active: Boolean,
        val hasOverride: Boolean,
        val overrideMode: CompressMode,
        val overrideTargetKb: Int,
        val overrideMaxEdge: Int,
        val overrideQuality: Int,
        val updatedAtMs: Long,
    ) {
        fun effectiveSpec(base: TabiConfig): CompressSpec {
            if (!hasOverride) return base.compressSpec()
            return CompressSpec(
                mode = overrideMode,
                targetSizeKb = overrideTargetKb.coerceIn(TabiConfig.MIN_TARGET_KB, TabiConfig.MAX_TARGET_KB),
                maxLongEdge = overrideMaxEdge.coerceIn(TabiConfig.MIN_LONG_EDGE, TabiConfig.MAX_LONG_EDGE),
                jpegQuality = overrideQuality.coerceIn(TabiConfig.MIN_QUALITY, TabiConfig.MAX_QUALITY),
                skipGifAndAnimated = base.skipGifAndAnimated,
                bypassQqRecompress = base.bypassQqRecompress,
            )
        }
    }

    data class RuntimeStats(
        val compressedImages: Long,
        val savedBytes: Long,
        val blockedDownloads: Long,
    )

    private inline fun <T> locked(block: () -> T): T = synchronized(SharedRuntimeState::class.java) {
        if (channel == null) block() else channel.lock().use { block() }
    }

    override fun close() {
        channel?.close()
    }

    fun resetEphemeral() = locked {
        buf.putLong(OFF_MAGIC, MAGIC)
        buf.putLong(OFF_FLAGS, 0L)
        buf.putLong(OFF_UPDATED_AT, 0L)
        buf.putInt(OFF_OVERRIDE_KB, 0)
        buf.putInt(OFF_OVERRIDE_EDGE, 0)
        buf.putInt(OFF_OVERRIDE_QUALITY, 0)
        for (i in 0 until TICKET_SLOTS) {
            val base = OFF_TICKETS + i * TICKET_ROW
            buf.putLong(base, 0L)
            buf.putLong(base + 8, 0L)
        }
    }

    private fun ensureMagicLocked() {
        if (buf.getLong(OFF_MAGIC) != MAGIC) {
            for (i in 0 until TOTAL_SIZE step 8) buf.putLong(i, 0L)
            buf.putLong(OFF_MAGIC, MAGIC)
        }
    }

    fun setLowResActive(active: Boolean, nowMs: Long) = locked {
        ensureMagicLocked()
        val cur = buf.getLong(OFF_FLAGS)
        val next = if (active) cur or FLAG_LOW_RES_ACTIVE else cur and FLAG_LOW_RES_ACTIVE.inv()
        buf.putLong(OFF_FLAGS, next)
        buf.putLong(OFF_UPDATED_AT, nowMs)
    }

    fun setTempOverride(
        mode: CompressMode,
        targetKb: Int,
        maxEdge: Int,
        quality: Int,
        nowMs: Long,
    ) = locked {
        ensureMagicLocked()
        var flags = buf.getLong(OFF_FLAGS) or FLAG_HAS_OVERRIDE or FLAG_LOW_RES_ACTIVE
        flags = if (mode == CompressMode.QUALITY_SCALE) {
            flags or FLAG_OVERRIDE_QUALITY_SCALE
        } else {
            flags and FLAG_OVERRIDE_QUALITY_SCALE.inv()
        }
        buf.putLong(OFF_FLAGS, flags)
        buf.putInt(OFF_OVERRIDE_KB, targetKb)
        buf.putInt(OFF_OVERRIDE_EDGE, maxEdge)
        buf.putInt(OFF_OVERRIDE_QUALITY, quality)
        buf.putLong(OFF_UPDATED_AT, nowMs)
    }

    fun clearTempOverride(nowMs: Long) = locked {
        ensureMagicLocked()
        val cur = buf.getLong(OFF_FLAGS)
        val next = cur and FLAG_HAS_OVERRIDE.inv() and FLAG_OVERRIDE_QUALITY_SCALE.inv()
        buf.putLong(OFF_FLAGS, next)
        buf.putLong(OFF_UPDATED_AT, nowMs)
    }

    fun readLowResSelection(nowMs: Long, staleTimeoutMs: Long = LOW_RES_STALE_MS): LowResSelection = locked {
        ensureMagicLocked()
        val flags = buf.getLong(OFF_FLAGS)
        val updated = buf.getLong(OFF_UPDATED_AT)
        val active = (flags and FLAG_LOW_RES_ACTIVE) != 0L &&
            (updated == 0L || nowMs - updated in 0L..staleTimeoutMs)
        val hasOverride = (flags and FLAG_HAS_OVERRIDE) != 0L
        val mode = if ((flags and FLAG_OVERRIDE_QUALITY_SCALE) != 0L) {
            CompressMode.QUALITY_SCALE
        } else {
            CompressMode.TARGET_SIZE
        }
        LowResSelection(
            active = active,
            hasOverride = hasOverride,
            overrideMode = mode,
            overrideTargetKb = buf.getInt(OFF_OVERRIDE_KB),
            overrideMaxEdge = buf.getInt(OFF_OVERRIDE_EDGE),
            overrideQuality = buf.getInt(OFF_OVERRIDE_QUALITY),
            updatedAtMs = updated,
        )
    }

    fun grantDownloadTicket(ticketKey: String, nowMs: Long, ttlMs: Long) = locked {
        ensureMagicLocked()
        val hash = hash64(ticketKey)
        val expireAt = nowMs + ttlMs.coerceAtLeast(1_000L)
        var target = 0
        var oldestExpire = Long.MAX_VALUE
        for (i in 0 until TICKET_SLOTS) {
            val base = OFF_TICKETS + i * TICKET_ROW
            val stored = buf.getLong(base)
            val exp = buf.getLong(base + 8)
            if (stored == hash) {
                buf.putLong(base + 8, expireAt)
                return@locked
            }
            if (stored == 0L || exp < nowMs) {
                target = i
                break
            }
            if (exp < oldestExpire) {
                oldestExpire = exp
                target = i
            }
        }
        val base = OFF_TICKETS + target * TICKET_ROW
        buf.putLong(base, hash)
        buf.putLong(base + 8, expireAt)
    }

    fun hasValidDownloadTicket(ticketKey: String, nowMs: Long): Boolean = locked {
        ensureMagicLocked()
        val hash = hash64(ticketKey)
        for (i in 0 until TICKET_SLOTS) {
            val base = OFF_TICKETS + i * TICKET_ROW
            if (buf.getLong(base) == hash) {
                val exp = buf.getLong(base + 8)
                return@locked exp >= nowMs
            }
        }
        false
    }

    fun recordCompression(savedBytes: Long) = locked {
        ensureMagicLocked()
        buf.putLong(OFF_STAT_COMPRESSED, buf.getLong(OFF_STAT_COMPRESSED) + 1L)
        if (savedBytes > 0L) {
            buf.putLong(OFF_STAT_SAVED_BYTES, buf.getLong(OFF_STAT_SAVED_BYTES) + savedBytes)
        }
    }

    fun recordBlockedDownload() = locked {
        ensureMagicLocked()
        buf.putLong(OFF_STAT_BLOCKED, buf.getLong(OFF_STAT_BLOCKED) + 1L)
    }

    fun readStats(): RuntimeStats = locked {
        ensureMagicLocked()
        RuntimeStats(
            compressedImages = buf.getLong(OFF_STAT_COMPRESSED),
            savedBytes = buf.getLong(OFF_STAT_SAVED_BYTES),
            blockedDownloads = buf.getLong(OFF_STAT_BLOCKED),
        )
    }

    companion object {
        private const val MAGIC = 0x5154414249000001L // "QTABI\0\0\1"
        private const val OFF_MAGIC = 0
        private const val OFF_FLAGS = 8
        private const val OFF_UPDATED_AT = 16
        private const val OFF_OVERRIDE_KB = 24
        private const val OFF_OVERRIDE_EDGE = 28
        private const val OFF_OVERRIDE_QUALITY = 32
        private const val OFF_STAT_COMPRESSED = 40
        private const val OFF_STAT_SAVED_BYTES = 48
        private const val OFF_STAT_BLOCKED = 56
        private const val OFF_TICKETS = 64

        private const val TICKET_SLOTS = 128
        private const val TICKET_ROW = 16
        private const val TOTAL_SIZE = OFF_TICKETS + TICKET_SLOTS * TICKET_ROW

        private const val FLAG_LOW_RES_ACTIVE = 1L shl 0
        private const val FLAG_HAS_OVERRIDE = 1L shl 1
        private const val FLAG_OVERRIDE_QUALITY_SCALE = 1L shl 2

        const val LOW_RES_STALE_MS = 10 * 60_000L

        fun shared(path: File, resetEphemeral: Boolean): SharedRuntimeState {
            path.parentFile?.mkdirs()
            val raf = RandomAccessFile(path, "rw")
            try {
                if (raf.length() < TOTAL_SIZE) raf.setLength(TOTAL_SIZE.toLong())
                val ch = raf.channel
                val mapped = ch.map(FileChannel.MapMode.READ_WRITE, 0, TOTAL_SIZE.toLong())
                return SharedRuntimeState(mapped, ch).also { if (resetEphemeral) it.resetEphemeral() }
            } catch (t: Throwable) {
                raf.close()
                throw t
            }
        }

        private fun hash64(text: String): Long {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            val h = ByteBuffer.wrap(digest).long
            return if (h == 0L) 1L else h
        }
    }
}
