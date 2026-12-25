/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.media

import android.content.Context
import android.util.Log
import io.github.luorily.qqtabi.core.Reflect
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 真机富媒体下载探针：把 QQNT 下载请求对象的所有关键字段与上层调用栈摘要同时写到
 * Logcat（`QQTabi.Probe`）和 QQ externalFilesDir 下的滚动日志文件，便于在手机端设置页
 * 直接查看或复制，快速确认不同 QQ 版本自动下载与手动点击的精确区分字段。
 */
object DownloadProbe {

    private const val TAG = "QQTabi.Probe"
    private const val DIR_NAME = "qqtabi"
    private const val LOG_FILE = "download_probe.log"
    private const val MAX_LOG_BYTES = 180 * 1024L

    private val fileLock = Any()

    fun logFile(ctx: Context): File? {
        val root = ctx.getExternalFilesDir(null) ?: return null
        return File(File(root, DIR_NAME), LOG_FILE)
    }

    fun record(
        ctx: Context?,
        processName: String,
        methodName: String,
        args: List<Any?>,
        decision: String,
    ) {
        val reqSummary = args.mapIndexed { idx, arg ->
            if (arg == null) "arg$idx=null" else "arg$idx=${describeArg(arg)}"
        }.joinToString(" | ")
        val stackHint = Throwable().stackTrace
            .asSequence()
            .filter { it.className.startsWith("com.tencent.") }
            .take(5)
            .joinToString(" <- ") { frame ->
                val parts = frame.className.split('.')
                val shortCls = if (parts.size >= 2) "${parts[parts.size - 2]}.${parts.last()}" else frame.className
                "$shortCls.${frame.methodName}:${frame.lineNumber}"
            }

        val line = "[$processName][$decision] $methodName($reqSummary) stack=[$stackHint]"
        Log.i(TAG, line)

        if (ctx != null) {
            appendToDisk(ctx, line)
        }
    }

    fun recordSendEvent(
        ctx: Context?,
        processName: String,
        stage: String,
        pic: Any,
        detail: String,
    ) {
        val picSummary = describeArg(pic, maxFields = 48, maxStrLen = 300, maxNestedDepth = 1)
        val line = "[$processName][$stage] $detail | $picSummary"
        Log.i(TAG, line)
        if (ctx != null) {
            appendToDisk(ctx, line)
        }
    }

    fun recordSendContext(
        ctx: Context?,
        processName: String,
        stage: String,
        msgId: Long,
        peerUid: String?,
        chatType: Int?,
        msgElement: Any?,
        pic: Any?,
        msgAttrs: Any?,
    ) {
        val elemStr = msgElement?.let { describeArg(it, maxFields = 24, maxStrLen = 120, maxNestedDepth = 0) } ?: "null"
        val attrsStr = describeMapOrObj(msgAttrs, maxEntries = 12, maxStrLen = 160)
        val nullFields = pic?.let { listNullFieldNames(it) }.orEmpty()
        val line = "[$processName][$stage] msgId=$msgId peer=$peerUid chatType=$chatType " +
            "attrs=$attrsStr elem=$elemStr picNulls=[${nullFields.joinToString(",")}]"
        Log.i(TAG, line)
        if (ctx != null) {
            appendToDisk(ctx, line)
        }
    }

    fun recordLine(
        ctx: Context?,
        processName: String,
        stage: String,
        detail: String,
    ) {
        val line = "[$processName][$stage] $detail"
        Log.i(TAG, line)
        if (ctx != null) {
            appendToDisk(ctx, line)
        }
    }

    fun recordKernelEvent(
        ctx: Context?,
        processName: String,
        stage: String,
        args: Array<out Any?>?,
    ) {
        val summary = args?.mapIndexed { idx, arg ->
            if (arg == null) "arg$idx=null" else "arg$idx=${describeArg(arg, maxFields = 36, maxStrLen = 240, maxNestedDepth = 2)}"
        }?.joinToString(" | ").orEmpty()
        recordLine(ctx, processName, stage, summary)
    }

    fun readRecentLogs(ctx: Context, maxChars: Int = 16_000): String {
        val f = logFile(ctx) ?: return ""
        if (!f.isFile) return ""
        return synchronized(fileLock) {
            runCatching {
                val text = f.readText()
                if (text.length <= maxChars) text else text.takeLast(maxChars)
            }.getOrDefault("")
        }
    }

    fun clearLogs(ctx: Context): Boolean {
        val f = logFile(ctx) ?: return false
        return synchronized(fileLock) {
            runCatching { !f.exists() || f.delete() }.getOrDefault(false)
        }
    }

    private fun appendToDisk(ctx: Context, line: String) {
        val f = logFile(ctx) ?: return
        synchronized(fileLock) {
            runCatching {
                f.parentFile?.mkdirs()
                if (f.exists() && f.length() > MAX_LOG_BYTES) {
                    val tail = f.readText().takeLast((MAX_LOG_BYTES / 2).toInt())
                    f.writeText(tail)
                }
                val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
                f.appendText("$ts $line\n")
            }
        }
    }

    private fun listNullFieldNames(obj: Any): List<String> {
        val cls = obj.javaClass
        if (!cls.name.startsWith("com.tencent.")) return emptyList()
        val fields = Reflect.hierarchyFields(cls, maxDepth = 3)
        val out = ArrayList<String>(16)
        for (f in fields) {
            if (runCatching { f.get(obj) }.getOrNull() == null) {
                out.add(f.name)
            }
        }
        return out
    }

    private fun describeMapOrObj(obj: Any?, maxEntries: Int, maxStrLen: Int): String {
        if (obj == null) return "null"
        if (obj is Map<*, *>) {
            val entries = obj.entries.take(maxEntries).joinToString(",") { (k, v) ->
                val valStr = if (v == null) "null" else describeArg(v, maxFields = 16, maxStrLen = maxStrLen, maxNestedDepth = 1)
                "$k=$valStr"
            }
            return "{size=${obj.size}: $entries}"
        }
        return describeArg(obj, maxFields = 16, maxStrLen = maxStrLen, maxNestedDepth = 1)
    }

    private fun describeArg(
        obj: Any,
        maxFields: Int = 18,
        maxStrLen: Int = 48,
        maxNestedDepth: Int = 0,
    ): String {
        if (obj is Number || obj is Boolean || obj is CharSequence) return obj.toString().take(maxStrLen)
        if (obj is Map<*, *>) {
            val entries = obj.entries.take(6).joinToString(",") { (k, mv) ->
                val vStr = when (mv) {
                    null -> "null"
                    is Number, is Boolean -> mv.toString()
                    is CharSequence -> "\"${mv.toString().take(maxStrLen)}\""
                    else -> if (maxNestedDepth > 0 && mv.javaClass.name.startsWith("com.tencent.")) {
                        describeArg(mv, maxFields = 12, maxStrLen = maxStrLen, maxNestedDepth = maxNestedDepth - 1)
                    } else {
                        mv.javaClass.simpleName
                    }
                }
                "$k=$vStr"
            }
            return "{${if (obj.size > 6) "size=${obj.size}," else ""}$entries}"
        }
        if (obj is Collection<*>) {
            val items = obj.take(3).joinToString(",") { item ->
                if (item == null) "null" else describeArg(item, maxFields = 14, maxStrLen = maxStrLen, maxNestedDepth = (maxNestedDepth - 1).coerceAtLeast(0))
            }
            return "[size=${obj.size}:$items]"
        }
        val cls = obj.javaClass
        if (!cls.name.startsWith("com.tencent.")) return cls.simpleName
        val fields = Reflect.hierarchyFields(cls, maxDepth = 3)
        if (fields.isEmpty()) return cls.simpleName
        val parts = ArrayList<String>(minOf(fields.size, maxFields))
        for (f in fields) {
            if (parts.size >= maxFields) break
            val v = runCatching { f.get(obj) }.getOrNull() ?: continue
            val formatted = when (v) {
                is Number, is Boolean -> v.toString()
                is CharSequence -> "\"${v.toString().take(maxStrLen)}\""
                is Map<*, *> -> describeArg(v, maxFields = 8, maxStrLen = maxStrLen, maxNestedDepth = (maxNestedDepth - 1).coerceAtLeast(0))
                is Collection<*> -> if (maxNestedDepth > 0) {
                    describeArg(v, maxFields = 8, maxStrLen = maxStrLen, maxNestedDepth = maxNestedDepth - 1)
                } else {
                    "${v.javaClass.simpleName}(size=${v.size})"
                }
                else -> if (maxNestedDepth > 0 && v.javaClass.name.startsWith("com.tencent.")) {
                    describeArg(v, maxFields = 16, maxStrLen = maxStrLen, maxNestedDepth = maxNestedDepth - 1)
                } else {
                    v.javaClass.simpleName
                }
            }
            parts.add("${f.name}=$formatted")
        }
        return "${cls.simpleName}{${parts.joinToString(",")}}"
    }
}
