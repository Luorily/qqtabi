/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.core

/**
 * 解析 QQNT 各类会话对象（`kernelpublic.nativeinterface.Contact`、`kernel.nativeinterface.Contact`、
 * `RichMediaElementGetReq`、`AIOContact`）中的会话类型与 peerUid。
 */
object ContactResolver {

    // kernelpublic.Contact: 1=C2C, 2=Group, 4=Guild, 100=TempC2C
    // AIOContact:           1=C2C, 2/100=Group, 4/200=Guild
    private val GROUP_CHAT_TYPES = setOf(2, 4, 100, 200)

    private val CHAT_TYPE_NAMES = listOf("chatType", "peerChatType", "type")
    private val PEER_UID_NAMES = listOf("peerUid", "peerUin", "groupUin", "uid", "uin")

    fun chatTypeOf(obj: Any?): Int? {
        if (obj == null) return null
        Reflect.readInt(obj, CHAT_TYPE_NAMES)?.let { return it }
        // 若传入的是包装请求对象（内含 Contact 字段），向下一层查找
        val nested = Reflect.readMember(obj, listOf("contact", "peer", "aioContact"))
        if (nested != null && nested !== obj) {
            return Reflect.readInt(nested, CHAT_TYPE_NAMES)
        }
        return null
    }

    fun isGroupChat(obj: Any?): Boolean {
        val t = chatTypeOf(obj) ?: return false
        return t in GROUP_CHAT_TYPES
    }

    fun peerUidOf(obj: Any?): String? {
        if (obj == null) return null
        if (obj is CharSequence) return obj.toString().trim().takeIf { it.isNotEmpty() }
        val direct = Reflect.readMember(obj, PEER_UID_NAMES)
        when (direct) {
            is CharSequence -> direct.toString().trim().takeIf { it.isNotEmpty() }?.let { return it }
            is Number -> direct.toLong().takeIf { it >= 10_000L }?.toString()?.let { return it }
        }
        val nested = Reflect.readMember(obj, listOf("contact", "peer", "aioContact"))
        if (nested != null && nested !== obj) {
            return peerUidOf(nested)
        }
        return null
    }
}
