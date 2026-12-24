/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.compress

import java.lang.reflect.Method

/**
 * 解析 QQNT `MsgService.sendMsg(long, Contact, ArrayList, HashMap, IOperateCallback)`。
 */
internal object QqSendMsg {
    fun resolve(loader: ClassLoader): Method {
        val service = loader.loadClass("com.tencent.qqnt.kernel.api.impl.MsgService")
        val callback = loader.loadClass("com.tencent.qqnt.kernel.nativeinterface.IOperateCallback")
        for (pkg in listOf("kernelpublic", "kernel")) {
            val contact = try {
                loader.loadClass("com.tencent.qqnt.$pkg.nativeinterface.Contact")
            } catch (_: ClassNotFoundException) {
                continue
            }
            try {
                return service.getDeclaredMethod(
                    "sendMsg",
                    java.lang.Long.TYPE,
                    contact,
                    ArrayList::class.java,
                    HashMap::class.java,
                    callback,
                )
            } catch (_: NoSuchMethodException) {
                continue
            }
        }
        throw NoSuchMethodException("No matching QQ MsgService.sendMsg(long, Contact, ArrayList, HashMap, IOperateCallback)")
    }
}
