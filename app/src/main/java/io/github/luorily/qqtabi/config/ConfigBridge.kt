/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.config

import android.content.Context
import android.os.FileObserver
import android.system.Os
import android.util.Log
import java.io.File

/**
 * 跨进程配置通道：基于 QQ 宿主 externalFilesDir 下的原子替换 JSON 文件。
 * 主进程写完即更新缓存；子进程（:peak / :MSF）通过 FileObserver 自动重载。
 */
object ConfigBridge {

    private const val TAG = "QQTabi.Config"

    const val HOST_PACKAGE = "com.tencent.mobileqq"
    const val MODULE_PACKAGE = "io.github.luorily.qqtabi"
    const val SETTINGS_ACTIVITY = "io.github.luorily.qqtabi.SettingsActivity"
    const val GROUP_LIST_ACTIVITY = "io.github.luorily.qqtabi.GroupListActivity"

    private const val DIR_NAME = "qqtabi"
    private const val FILE_NAME = "config.json"

    @Volatile
    private var cached: TabiConfig? = null

    private var observer: FileObserver? = null

    @Suppress("DEPRECATION")
    @Synchronized
    internal fun watchHostChanges(ctx: Context) {
        if (observer != null) return
        val dir = hostFile(ctx)?.parentFile ?: return
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return
        val app = ctx.applicationContext
        observer = object : FileObserver(
            dir.absolutePath,
            FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE or FileObserver.DELETE,
        ) {
            override fun onEvent(event: Int, path: String?) {
                if (path == FILE_NAME) runCatching { reloadResult(app) }
            }
        }.also { it.startWatching() }
    }

    fun inHostProcess(ctx: Context): Boolean =
        runCatching { ctx.packageName == HOST_PACKAGE }.getOrDefault(false)

    fun hostFile(hostContext: Context): File? {
        val root = hostContext.getExternalFilesDir(null) ?: return null
        return File(File(root, DIR_NAME), FILE_NAME)
    }

    fun appFile(ctx: Context): File =
        hostFile(ctx) ?: throw IllegalStateException("not in the QQ process: ${ctx.packageName}")

    sealed interface Load {
        data class Ok(val cfg: TabiConfig) : Load
        data object Missing : Load
        data class Unreadable(val path: String, val cause: String) : Load
    }

    fun load(file: File?): Load {
        if (file == null) return Load.Missing
        val exists = runCatching { file.exists() }.getOrDefault(false)
        if (exists) {
            return try {
                Load.Ok(TabiConfig.decode(file.readText()))
            } catch (t: Throwable) {
                Log.w(TAG, "read failed: ${file.absolutePath}", t)
                Load.Unreadable(file.absolutePath, t.toString())
            }
        }
        val parentReadable = runCatching {
            val parent = file.absoluteFile.parentFile
            val existing = if (parent?.exists() == true) parent else parent?.parentFile
            existing != null && existing.isDirectory && existing.canRead() && existing.canExecute()
        }.getOrDefault(false)
        return if (parentReadable) {
            Load.Missing
        } else {
            Log.w(TAG, "config dir not readable: ${file.absolutePath}")
            Load.Unreadable(file.absolutePath, "config dir not readable")
        }
    }

    fun write(file: File?, cfg: TabiConfig): Boolean {
        if (file == null) return false
        return try {
            file.parentFile?.mkdirs()
            val tmp = File.createTempFile("cfg-", ".tmp", file.absoluteFile.parentFile)
            try {
                tmp.writeText(cfg.toJson())
                Os.rename(tmp.absolutePath, file.absolutePath)
            } catch (failure: Throwable) {
                tmp.delete()
                throw failure
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "write failed: ${file.absolutePath}", t)
            false
        }
    }

    fun loadIntoCache(hostContext: Context): TabiConfig {
        reloadResult(hostContext)
        return getCachedOrDefault()
    }

    internal fun reloadResult(ctx: Context): Load {
        val result = load(hostFile(ctx))
        when (result) {
            is Load.Ok -> cached = result.cfg
            Load.Missing -> cached = TabiConfig.DEFAULT
            is Load.Unreadable -> Unit
        }
        return result
    }

    fun reload(hostContext: Context): TabiConfig = loadIntoCache(hostContext)

    fun current(hostContext: Context): TabiConfig = cached ?: loadIntoCache(hostContext)

    fun getCachedOrDefault(): TabiConfig = cached ?: TabiConfig.DEFAULT

    fun writeFromHost(hostContext: Context, cfg: TabiConfig): Boolean {
        val ok = write(hostFile(hostContext), cfg)
        if (ok) cached = cfg
        return ok
    }

    fun writeFromApp(ctx: Context, cfg: TabiConfig): Boolean {
        val ok = write(appFile(ctx), cfg)
        if (ok && inHostProcess(ctx)) cached = cfg
        return ok
    }

    fun delete(ctx: Context): Boolean = runCatching {
        val file = appFile(ctx)
        val deleted = file.delete() || load(file) == Load.Missing
        if (deleted) cached = null
        deleted
    }.getOrDefault(false)
}
