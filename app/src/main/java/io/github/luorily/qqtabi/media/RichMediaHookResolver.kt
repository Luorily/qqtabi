/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.media

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 定位 QQNT 富媒体（图片）下载的候选 Hook 方法。
 *
 * 优先挂在 `MsgService` 封装层；若不同 QQ 版本方法迁移或仅暴露在 Native 桥接层，
 * 则回退到 `IKernelMsgService$CppProxy`。
 */
object RichMediaHookResolver {

    private const val MSG_SERVICE = "com.tencent.qqnt.kernel.api.impl.MsgService"
    private const val CPP_PROXY = "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService\$CppProxy"

    private val TARGET_METHOD_NAMES = setOf(
        "getRichMediaElement",
        "downloadRichMedia",
        "getRichMediaFile",
    )

    fun resolveDownloadMethods(loader: ClassLoader): List<Method> {
        val fromService = findMethodsOn(loader, MSG_SERVICE)
        if (fromService.isNotEmpty()) return fromService
        return findMethodsOn(loader, CPP_PROXY)
    }

    private fun findMethodsOn(loader: ClassLoader, className: String): List<Method> {
        val cls = runCatching { Class.forName(className, false, loader) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Method>(4)
        for (m in cls.declaredMethods) {
            if (Modifier.isAbstract(m.modifiers) || m.isSynthetic || m.isBridge) continue
            if (m.name in TARGET_METHOD_NAMES && m.parameterTypes.isNotEmpty()) {
                m.isAccessible = true
                out.add(m)
            }
        }
        return out
    }
}
