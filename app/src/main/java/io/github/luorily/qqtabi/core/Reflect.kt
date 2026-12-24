/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.core

import android.app.Activity
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * 带缓存的纯反射工具（零 Xposed API 依赖，双风味共用）。
 */
object Reflect {

    private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Field>()
    private val missingFields = Collections.newSetFromMap(ConcurrentHashMap<Pair<Class<*>, String>, Boolean>())
    private val noArgMethodCache = ConcurrentHashMap<Pair<Class<*>, String>, Method>()
    private val missingNoArgMethods = Collections.newSetFromMap(ConcurrentHashMap<Pair<Class<*>, String>, Boolean>())

    fun hierarchyFields(cls: Class<*>, maxDepth: Int = 8): List<Field> {
        val out = ArrayList<Field>(16)
        var c: Class<*>? = cls
        var depth = 0
        while (c != null && c != Any::class.java && depth < maxDepth) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.isSynthetic) continue
                f.isAccessible = true
                out.add(f)
            }
            c = c.superclass
            depth++
        }
        return out
    }

    fun findHierarchyField(cls: Class<*>, name: String, ignoreCase: Boolean = false): Field? {
        val key = cls to (if (ignoreCase) name.lowercase() else name)
        fieldCache[key]?.let { return it }
        if (key in missingFields) return null
        var c: Class<*>? = cls
        var depth = 0
        var found: Field? = null
        while (c != null && c != Any::class.java && depth < 8) {
            found = c.declaredFields.firstOrNull {
                if (ignoreCase) it.name.equals(name, ignoreCase = true) else it.name == name
            }
            if (found != null) break
            c = c.superclass
            depth++
        }
        if (found != null) {
            found.isAccessible = true
            fieldCache[key] = found
        } else {
            missingFields.add(key)
        }
        return found
    }

    fun findHierarchyMethod(cls: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        if (paramTypes.isEmpty()) {
            val key = cls to name.lowercase()
            noArgMethodCache[key]?.let { return it }
            if (key in missingNoArgMethods) return null
            val m = findMethodUncached(cls, name, emptyArray())
            if (m != null) noArgMethodCache[key] = m else missingNoArgMethods.add(key)
            return m
        }
        return findMethodUncached(cls, name, paramTypes)
    }

    private fun findMethodUncached(cls: Class<*>, name: String, paramTypes: Array<out Class<*>>): Method? {
        var c: Class<*>? = cls
        var depth = 0
        while (c != null && c != Any::class.java && depth < 8) {
            c.declaredMethods.firstOrNull { m ->
                m.name.equals(name, ignoreCase = true) && m.parameterTypes.contentEquals(paramTypes)
            }?.let {
                it.isAccessible = true
                return it
            }
            c = c.superclass
            depth++
        }
        return null
    }

    fun hierarchyMethods(cls: Class<*>): List<Method> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<Method>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (m in c.declaredMethods) {
                if (m.isSynthetic || m.isBridge) continue
                val sig = buildString {
                    append(m.declaringClass.name).append('#').append(m.name).append('(')
                    for (p in m.parameterTypes) append(p.name).append(',')
                    append(')')
                }
                if (seen.add(sig)) out.add(m)
            }
            c = c.superclass
        }
        return out
    }

    fun instanceMethods(cls: Class<*>): List<Method> = hierarchyMethods(cls).filter { m ->
        !Modifier.isStatic(m.modifiers) && !Modifier.isAbstract(m.modifiers)
    }

    fun hierarchyConstructors(cls: Class<*>): List<Constructor<*>> {
        val out = ArrayList<Constructor<*>>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (ctor in c.declaredConstructors) {
                if (!ctor.isSynthetic) out.add(ctor)
            }
            c = c.superclass
        }
        return out
    }

    fun readMember(target: Any, names: List<String>): Any? {
        val cls = target.javaClass
        for (n in names) {
            val cap = n.replaceFirstChar { it.uppercase() }
            findHierarchyMethod(cls, "get$cap")?.let { m ->
                val v = runCatching { m.invoke(target) }.getOrNull()
                if (v != null) return v
            }
            findHierarchyMethod(cls, n)?.let { m ->
                val v = runCatching { m.invoke(target) }.getOrNull()
                if (v != null) return v
            }
            findHierarchyField(cls, n, ignoreCase = true)?.let { f ->
                val v = runCatching { f.get(target) }.getOrNull()
                if (v != null) return v
            }
        }
        return null
    }

    fun readString(target: Any, names: List<String>): String? =
        readMember(target, names) as? String

    fun readInt(target: Any, names: List<String>): Int? =
        (readMember(target, names) as? Number)?.toInt()

    fun readLong(target: Any, names: List<String>): Long? =
        (readMember(target, names) as? Number)?.toLong()

    fun readBoolean(target: Any, names: List<String>): Boolean? =
        readMember(target, names) as? Boolean

    fun writeMember(target: Any, names: List<String>, value: Any?): Boolean {
        val cls = target.javaClass
        for (n in names) {
            val cap = n.replaceFirstChar { it.uppercase() }
            val valueType = value?.javaClass
            if (valueType != null) {
                val setterTypes = candidateParamTypes(valueType)
                for (pt in setterTypes) {
                    val setter = findHierarchyMethod(cls, "set$cap", pt)
                    if (setter != null && runCatching { setter.invoke(target, value) }.isSuccess) {
                        return true
                    }
                }
            }
            val field = findHierarchyField(cls, n, ignoreCase = true)
            if (field != null && runCatching { field.set(target, value) }.isSuccess) {
                return true
            }
        }
        return false
    }

    private fun candidateParamTypes(cls: Class<*>): List<Class<*>> = when (cls) {
        java.lang.Integer::class.java -> listOf(Int::class.javaPrimitiveType!!, java.lang.Integer::class.java)
        java.lang.Long::class.java -> listOf(Long::class.javaPrimitiveType!!, java.lang.Long::class.java)
        java.lang.Boolean::class.java -> listOf(Boolean::class.javaPrimitiveType!!, java.lang.Boolean::class.java)
        else -> listOf(cls)
    }

    fun currentActivity(): Activity? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = atClass.getMethod("currentActivityThread").invoke(null) ?: return null
        val map = atClass.getDeclaredField("mActivities").apply { isAccessible = true }.get(at) as? Map<*, *>
            ?: return null
        for (record in map.values) {
            if (record == null) continue
            val paused = runCatching {
                record.javaClass.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(record)
            }.getOrDefault(true)
            if (paused) continue
            val act = runCatching {
                record.javaClass.getDeclaredField("activity").apply { isAccessible = true }.get(record)
            }.getOrNull()
            if (act is Activity) return act
        }
        null
    }.getOrNull()
}
