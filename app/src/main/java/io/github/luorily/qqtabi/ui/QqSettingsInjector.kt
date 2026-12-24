/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.luorily.qqtabi.ActProxy
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.core.Reflect
import io.github.luorily.qqtabi.core.TabiCore
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * 将「轻旅设置」原生嵌入 QQ「设置 → 功能 → 通用 / 口癖设置」正下方，并挂载 QUI 单色线稿图标。
 *
 * 与姊妹模块 `qqkuchiguse` 协同定位规则：
 *  - 若分组中已存在「口癖设置」，优先插在「口癖设置」正下方；
 *  - 若尚未注入或未安装 `qqkuchiguse`，则插在「通用」正下方（当 `qqkuchiguse` 随后插在「通用」后时，
 *    两者仍自然形成「通用 → 口癖设置 → 轻旅设置」顺序）。
 */
object QqSettingsInjector {

    private const val TAG = "QQTabi.SettingHook"

    private const val MAIN_SETTINGS_FRAGMENT = "com.tencent.mobileqq.setting.main.MainSettingFragment"
    private const val SETTINGS_PROVIDER_BASE = "com.tencent.mobileqq.setting.processor.SettingConfigProvider"
    private val CONFIG_PROVIDERS = arrayOf(
        "com.tencent.mobileqq.setting.main.NewSettingConfigProvider",
        "com.tencent.mobileqq.setting.main.MainSettingConfigProvider",
        MAIN_SETTINGS_FRAGMENT,
    )
    private const val QUI_LIST_ADAPTER = "com.tencent.mobileqq.widget.listitem.QUIListItemAdapter"
    private const val QQ_SETTING_ACTIVITY = "com.tencent.mobileqq.activity.QQSettingSettingActivity"

    const val ENTRY_TITLE = "轻旅设置"
    private const val SIBLING_TITLE = "口癖设置"
    private const val ENTRY_ID = 0x71544142 // "qTAB"
    private const val FALLBACK_VIEW_TAG = "io.github.luorily.qqtabi.fallback_entry_view"
    private const val DECOR_WATCHER_TAG = "io.github.luorily.qqtabi.decor_watcher_installed"

    private val ownedItems = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<Any, Boolean>()),
    )
    private val hookedClickClasses = Collections.synchronizedSet(HashSet<Class<*>>())

    @Volatile
    private var lastLaunchUptime = 0L

    private val unsafeObj: Any? by lazy {
        runCatching {
            val cls = Class.forName("sun.misc.Unsafe")
            cls.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        }.getOrNull()
    }
    private val unsafeAllocMethod: Method? by lazy {
        runCatching {
            Class.forName("sun.misc.Unsafe").getMethod("allocateInstance", Class::class.java)
        }.getOrNull()
    }

    private interface GroupItemsAccessor {
        val elementBaseType: Class<*>
        fun read(group: Any): List<Any?>
        fun write(group: Any, newItems: List<Any?>): Boolean
    }

    fun findConfigProviderMethods(loader: ClassLoader): List<Method> {
        val fragment = runCatching { Class.forName(MAIN_SETTINGS_FRAGMENT, false, loader) }.getOrNull()
        val provider = runCatching { Class.forName(SETTINGS_PROVIDER_BASE, false, loader) }.getOrNull()
        if (fragment != null && provider != null) {
            val builders = runCatching { mainSettingsBuilders(fragment, provider) }.getOrDefault(emptyList())
            if (builders.isNotEmpty()) return builders
        }

        val candidateClasses = LinkedHashSet<Class<*>>()
        for (clsName in CONFIG_PROVIDERS) {
            runCatching { Class.forName(clsName, false, loader) }.getOrNull()?.let { cls ->
                candidateClasses.add(cls)
                var sup: Class<*>? = cls.superclass
                while (sup != null && sup.name.startsWith("com.tencent.mobileqq.setting")) {
                    candidateClasses.add(sup)
                    sup = sup.superclass
                }
                for (f in collectHierarchyFields(cls)) {
                    if (f.type.name.startsWith("com.tencent.mobileqq.setting.")) {
                        candidateClasses.add(f.type)
                    }
                }
            }
        }
        for (ch in 'a'..'z') {
            runCatching { Class.forName("com.tencent.mobileqq.setting.main.$ch", false, loader) }.getOrNull()?.let { cls ->
                if (!View::class.java.isAssignableFrom(cls)) candidateClasses.add(cls)
            }
        }

        val methods = ArrayList<Method>(12)
        val seen = HashSet<Method>()
        for (cls in candidateClasses) {
            for (m in cls.declaredMethods) {
                if (Modifier.isAbstract(m.modifiers) || m.isSynthetic || m.isBridge) continue
                val ret = m.returnType
                val returnsList = List::class.java.isAssignableFrom(ret)
                val returnsArray = ret.isArray && !(ret.componentType?.isPrimitive ?: true) &&
                    ret.componentType != String::class.java
                if ((returnsList || returnsArray) && seen.add(m)) {
                    m.isAccessible = true
                    methods.add(m)
                }
            }
        }
        return methods
    }

    internal fun mainSettingsBuilders(fragment: Class<*>, provider: Class<*>): List<Method> {
        val builder = provider.declaredMethods.singleOrNull {
            Modifier.isAbstract(it.modifiers) &&
                it.parameterTypes.contentEquals(arrayOf(Context::class.java)) &&
                List::class.java.isAssignableFrom(it.returnType)
        } ?: return emptyList()
        return fragment.declaredFields.asSequence()
            .filter { !Modifier.isStatic(it.modifiers) }
            .map { it.type }
            .filter { !Modifier.isAbstract(it.modifiers) && provider.isAssignableFrom(it) }
            .mapNotNull { type ->
                runCatching { type.getMethod(builder.name, Context::class.java) }.getOrNull()?.takeIf {
                    !Modifier.isAbstract(it.modifiers) && List::class.java.isAssignableFrom(it.returnType)
                }
            }
            .distinct()
            .toList()
    }

    fun findQuiAdapterTargets(loader: ClassLoader): List<Member> {
        val out = ArrayList<Member>(12)
        val cls = runCatching { Class.forName(QUI_LIST_ADAPTER, false, loader) }.getOrNull() ?: return out
        for (ctor in cls.declaredConstructors) {
            if (!ctor.isSynthetic && ctor.parameterTypes.any { isGroupCollectionType(it) }) {
                ctor.isAccessible = true
                out.add(ctor)
            }
        }
        val seenMethods = HashSet<Method>()
        var cur: Class<*>? = cls
        while (cur != null && cur != Any::class.java &&
            (cur.name.startsWith("com.tencent.") || cur.name.startsWith("androidx.recyclerview."))
        ) {
            for (m in cur.declaredMethods) {
                if (Modifier.isAbstract(m.modifiers) || m.isSynthetic || m.isBridge) continue
                if (m.parameterTypes.any { isGroupCollectionType(it) } && seenMethods.add(m)) {
                    m.isAccessible = true
                    out.add(m)
                }
            }
            cur = cur.superclass
        }
        return out
    }

    private fun isGroupCollectionType(type: Class<*>): Boolean {
        if (List::class.java.isAssignableFrom(type) || Collection::class.java.isAssignableFrom(type)) return true
        if (type.isArray) {
            val comp = type.componentType ?: return false
            return !comp.isPrimitive && comp != String::class.java && comp != Any::class.java
        }
        return false
    }

    fun onConfigProviderBuilt(
        thisObj: Any?,
        args: Array<out Any?>,
        originalResult: Any?,
        loader: ClassLoader,
        installClickHook: ((Method, (thisObj: Any?) -> Boolean) -> Unit)? = null,
    ): Any? {
        if (originalResult == null) return null
        val ctx = resolveContext(thisObj, args) ?: return originalResult
        return try {
            when (originalResult) {
                is List<*> -> {
                    if (looksLikeMainSettingsGroups(originalResult, ctx)) {
                        injectIntoFunctionalGroup(originalResult, ctx, loader, installClickHook)
                    }
                    originalResult
                }
                is Array<*> -> {
                    val list = originalResult.toList()
                    if (looksLikeMainSettingsGroups(list, ctx)) {
                        injectIntoFunctionalGroup(list, ctx, loader, installClickHook)
                    }
                    originalResult
                }
                else -> originalResult
            }
        } catch (t: Throwable) {
            Log.w(TAG, "onConfigProviderBuilt error: ${t.message}")
            originalResult
        }
    }

    fun onQuiAdapterGroupsPassed(
        args: Array<out Any?>,
        loader: ClassLoader,
        installClickHook: ((Method, (thisObj: Any?) -> Boolean) -> Unit)? = null,
    ) {
        val ctx = resolveContext(null, args) ?: return
        for (arg in args) {
            when (arg) {
                is List<*> -> if (looksLikeMainSettingsGroups(arg, ctx)) {
                    runCatching { injectIntoFunctionalGroup(arg, ctx, loader, installClickHook) }
                }
                is Array<*> -> {
                    val list = arg.toList()
                    if (looksLikeMainSettingsGroups(list, ctx)) {
                        runCatching { injectIntoFunctionalGroup(list, ctx, loader, installClickHook) }
                    }
                }
            }
        }
    }

    fun onHostActivityResumed(activity: Activity) {
        if (!isQqMainSettingsActivity(activity)) return
        val decor = runCatching { activity.window?.decorView as? ViewGroup }.getOrNull() ?: return
        decor.post {
            if (!activity.isFinishing && !activity.isDestroyed) {
                runCatching { syncAndEnhanceSettingsScreen(activity, decor) }
            }
        }
        for (delayMs in longArrayOf(180L, 480L)) {
            decor.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed) {
                    runCatching { syncAndEnhanceSettingsScreen(activity, decor) }
                    runCatching { ensureFallbackIfStillMissing(activity, decor) }
                }
            }, delayMs)
        }
    }

    private fun openSettingsSafely(context: Context?) {
        val now = SystemClock.uptimeMillis()
        if (now - lastLaunchUptime < 350L) return
        lastLaunchUptime = now
        val ctx = context ?: Reflect.currentActivity() ?: TabiCore.app() ?: return
        try {
            ActProxy.launchSettings(ctx)
        } catch (t: Throwable) {
            Log.e(TAG, "openSettingsSafely failed", t)
            runCatching {
                Toast.makeText(ctx, "打开轻旅设置失败: ${t.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun statusShort(ctx: Context): String {
        val cfg = runCatching { ConfigBridge.current(ctx) }.getOrNull() ?: return ""
        return if (cfg.travelModeEnabled) "旅行中" else "已关闭"
    }

    private fun resolveContext(thisObj: Any?, args: Array<out Any?>): Context? {
        for (a in args) {
            if (a is Context) return a
            if (a != null && a.javaClass.name.contains("Fragment")) {
                val m = Reflect.instanceMethods(a.javaClass)
                    .firstOrNull { (it.name == "getContext" || it.name == "getActivity") && it.parameterTypes.isEmpty() }
                val c = m?.let { runCatching { it.apply { isAccessible = true }.invoke(a) as? Context }.getOrNull() }
                if (c != null) return c
            }
        }
        if (thisObj != null) {
            if (thisObj is Context) return thisObj
            for (f in collectHierarchyFields(thisObj.javaClass)) {
                val v = runCatching { f.get(thisObj) }.getOrNull() ?: continue
                if (v is Context) return v
            }
        }
        return Reflect.currentActivity() ?: TabiCore.app()
    }

    private fun findGroupItemsAccessor(groups: List<*>): GroupItemsAccessor? {
        val nonNullGroups = groups.filterNotNull()
        val first = nonNullGroups.firstOrNull() ?: return null
        val fields = collectHierarchyFields(first.javaClass)

        for (f in fields) {
            for (g in nonNullGroups) {
                val v = runCatching { f.get(g) }.getOrNull() ?: continue
                if (v is Array<*>) {
                    val sample = v.firstOrNull { it != null } ?: continue
                    if (isLikelySettingItemObject(sample)) {
                        val compType = f.type.componentType?.takeIf { !it.isPrimitive }
                            ?: sample.javaClass.superclass ?: Any::class.java
                        return object : GroupItemsAccessor {
                            override val elementBaseType: Class<*> = compType
                            override fun read(group: Any): List<Any?> =
                                (runCatching { f.get(group) as? Array<*> }.getOrNull())?.toList() ?: emptyList()

                            override fun write(group: Any, newItems: List<Any?>): Boolean = runCatching {
                                val arr = java.lang.reflect.Array.newInstance(compType, newItems.size)
                                for (i in newItems.indices) java.lang.reflect.Array.set(arr, i, newItems[i])
                                f.set(group, arr)
                                true
                            }.getOrDefault(false)
                        }
                    }
                } else if (v is List<*>) {
                    val sample = v.firstOrNull { it != null } ?: continue
                    if (isLikelySettingItemObject(sample)) {
                        return object : GroupItemsAccessor {
                            override val elementBaseType: Class<*> = Any::class.java
                            override fun read(group: Any): List<Any?> =
                                (runCatching { f.get(group) as? List<*> }.getOrNull()) ?: emptyList()

                            override fun write(group: Any, newItems: List<Any?>): Boolean = runCatching {
                                if (f.type.isAssignableFrom(ArrayList::class.java)) {
                                    f.set(group, ArrayList(newItems))
                                    true
                                } else {
                                    @Suppress("UNCHECKED_CAST")
                                    val mutable = f.get(group) as? MutableList<Any?> ?: return@runCatching false
                                    mutable.clear()
                                    mutable.addAll(newItems)
                                    true
                                }
                            }.getOrElse {
                                runCatching {
                                    @Suppress("UNCHECKED_CAST")
                                    val mutable = f.get(group) as? MutableList<Any?> ?: return@runCatching false
                                    mutable.clear()
                                    mutable.addAll(newItems)
                                    true
                                }.getOrDefault(false)
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun isLikelySettingItemObject(obj: Any): Boolean {
        val name = obj.javaClass.name
        return name.startsWith("com.tencent.") || (!obj.javaClass.isPrimitive && obj !is CharSequence && obj !is Number)
    }

    private fun looksLikeMainSettingsGroups(groups: List<*>, ctx: Context): Boolean {
        if (groups.isEmpty()) return false
        val accessor = findGroupItemsAccessor(groups) ?: return false
        var hasGeneral = false
        var hasCompanion = false
        for (g in groups) {
            if (g == null) continue
            if (hasLabelDeep(g, ctx, "功能", maxDepth = 1) || hasLabelDeep(g, ctx, "隐私", maxDepth = 1)) {
                return true
            }
            for (item in accessor.read(g)) {
                if (item == null) continue
                if (item.javaClass.name.startsWith("com.tencent.mobileqq.setting.main.processor.")) return true
                if (hasLabelDeep(item, ctx, "通用") || hasLabelDeep(item, ctx, "General")) hasGeneral = true
                if (hasLabelDeep(item, ctx, "消息通知") || hasLabelDeep(item, ctx, "隐私设置") ||
                    hasLabelDeep(item, ctx, "账号与安全") || hasLabelDeep(item, ctx, "模式选择")
                ) {
                    hasCompanion = true
                }
                if (hasGeneral && hasCompanion) return true
            }
        }
        return false
    }

    /**
     * 在「功能」分组中定位插入位置：
     *  - 若「口癖设置」已在组中，插在其正下方；
     *  - 否则插在「通用」正下方（或组末尾）。
     */
    private fun findAnchorIndexAndSample(items: List<Any?>, ctx: Context): Pair<Int, Any?> {
        var siblingIdx = -1
        var generalIdx = -1
        var generalSample: Any? = null

        for (i in items.indices) {
            val item = items[i] ?: continue
            val sn = item.javaClass.simpleName
            if (hasLabelDeep(item, ctx, SIBLING_TITLE)) {
                siblingIdx = i
            }
            if (hasLabelDeep(item, ctx, "通用") || hasLabelDeep(item, ctx, "General") ||
                sn.contains("General", ignoreCase = true) || sn.contains("Common", ignoreCase = true)
            ) {
                generalIdx = i
                generalSample = item
            }
        }
        val insertIdx = when {
            siblingIdx >= 0 -> siblingIdx + 1
            generalIdx >= 0 -> generalIdx + 1
            else -> items.size
        }
        val sample = generalSample ?: items.lastOrNull { it != null }
        return insertIdx to sample
    }

    private fun injectIntoFunctionalGroup(
        groups: List<*>,
        ctx: Context,
        loader: ClassLoader,
        installClickHook: ((Method, (thisObj: Any?) -> Boolean) -> Unit)?,
    ): Boolean {
        val accessor = findGroupItemsAccessor(groups) ?: return false

        val allItemsAcrossGroups = ArrayList<Any>(24)
        for (g in groups) {
            if (g == null) continue
            for (item in accessor.read(g)) {
                if (item == null) continue
                allItemsAcrossGroups.add(item)
                if (item in ownedItems || hasLabelDeep(item, ctx, ENTRY_TITLE)) {
                    updateItemStatusText(item, statusShort(ctx))
                    return true
                }
            }
        }

        var targetGroup: Any? = null
        var targetItems: List<Any?>? = null
        var insertIndex = -1
        var templateItem: Any? = null

        for (g in groups) {
            if (g == null) continue
            if (hasLabelDeep(g, ctx, "功能", maxDepth = 1)) {
                val items = accessor.read(g)
                if (items.isNotEmpty()) {
                    targetGroup = g
                    targetItems = items
                    val (idx, sample) = findAnchorIndexAndSample(items, ctx)
                    insertIndex = idx
                    templateItem = sample
                    break
                }
            }
        }

        if (targetGroup == null) {
            for (g in groups) {
                if (g == null) continue
                val items = accessor.read(g)
                val hasAnchor = items.any { item ->
                    item != null && (
                        hasLabelDeep(item, ctx, SIBLING_TITLE) ||
                            hasLabelDeep(item, ctx, "通用") ||
                            hasLabelDeep(item, ctx, "General") ||
                            item.javaClass.simpleName.contains("General", ignoreCase = true)
                        )
                }
                if (hasAnchor) {
                    targetGroup = g
                    targetItems = items
                    val (idx, sample) = findAnchorIndexAndSample(items, ctx)
                    insertIndex = idx
                    templateItem = sample
                    break
                }
            }
        }

        val group = targetGroup ?: return false
        val oldList = targetItems ?: return false
        val sample = templateItem ?: return false

        val createdItem = buildItemFromGeneralSample(
            sample = sample,
            allLiveItems = allItemsAcrossGroups,
            itemBaseType = accessor.elementBaseType,
            ctx = ctx,
            loader = loader,
            installClickHook = installClickHook,
        ) ?: return false

        val newList = ArrayList<Any?>(oldList.size + 1)
        val safeIdx = insertIndex.coerceIn(0, oldList.size)
        newList.addAll(oldList.subList(0, safeIdx))
        newList.add(createdItem)
        newList.addAll(oldList.subList(safeIdx, oldList.size))

        val ok = accessor.write(group, newList)
        if (ok) ownedItems.add(createdItem)
        Log.i(TAG, "inserted '$ENTRY_TITLE' in 功能 group (index=$safeIdx/${oldList.size}, ok=$ok)")
        return ok
    }

    private fun buildItemFromGeneralSample(
        sample: Any,
        allLiveItems: List<Any>,
        itemBaseType: Class<*>,
        ctx: Context,
        loader: ClassLoader,
        installClickHook: ((Method, (thisObj: Any?) -> Boolean) -> Unit)?,
    ): Any? {
        val iconDrawable: Drawable = QqTabiIconDrawable(ctx, sizeDp = 20)
        val iconRes = resolveFallbackIconRes(ctx)
        val status = statusShort(ctx)

        val nativeProcessor = tryBuildNativeSimpleItemProcessor(
            sampleProcessor = sample,
            allLiveItems = allLiveItems,
            itemBaseType = itemBaseType,
            ctx = ctx,
            iconRes = iconRes,
            loader = loader,
            installClickHook = installClickHook,
        )
        if (nativeProcessor != null) return nativeProcessor

        val liveSubClasses = collectLiveSubClasses(allLiveItems)
        val cloned = cloneAndCustomizeSample(
            sample = sample,
            ctx = ctx,
            iconDrawable = iconDrawable,
            iconRes = iconRes,
            status = status,
            liveSubClasses = liveSubClasses,
            loader = loader,
        )
        if (cloned != null && (itemBaseType == Any::class.java || itemBaseType.isAssignableFrom(cloned.javaClass))) {
            bindClickHandlers(cloned, cloned.javaClass, ctx, loader, installClickHook)
            return cloned
        }
        return null
    }

    private fun tryBuildNativeSimpleItemProcessor(
        sampleProcessor: Any,
        allLiveItems: List<Any>,
        itemBaseType: Class<*>,
        ctx: Context,
        iconRes: Int,
        loader: ClassLoader,
        installClickHook: ((Method, (thisObj: Any?) -> Boolean) -> Unit)?,
    ): Any? {
        var abstractBase: Class<*>? = null
        for (known in arrayOf(
            "com.tencent.mobileqq.setting.main.processor.AccountSecurityItemProcessor",
            "com.tencent.mobileqq.setting.main.processor.AboutItemProcessor",
        )) {
            val k = runCatching { Class.forName(known, false, loader) }.getOrNull()
            if (k?.superclass != null && k.superclass != Any::class.java) {
                abstractBase = k.superclass
                break
            }
        }
        if (abstractBase == null) {
            val sup = sampleProcessor.javaClass.superclass
            if (sup != null && sup != Any::class.java && sup.name.startsWith("com.tencent.")) {
                abstractBase = sup
            }
        }
        val baseCls = abstractBase ?: return null
        if (itemBaseType != Any::class.java && !itemBaseType.isAssignableFrom(baseCls)) return null

        val candidateClasses = LinkedHashSet<Class<*>>()
        for (live in allLiveItems) {
            if (live.javaClass.superclass == baseCls) candidateClasses.add(live.javaClass)
        }
        val pkgNames = LinkedHashSet<String>()
        baseCls.name.substringBeforeLast('.', "").takeIf { it.isNotEmpty() }?.let { pkgNames.add(it) }
        pkgNames.add("com.tencent.mobileqq.setting.processor")

        for (pkg in pkgNames) {
            runCatching { Class.forName("$pkg.SimpleItemProcessor", false, loader) }.getOrNull()?.let {
                if (it.superclass == baseCls) candidateClasses.add(it)
            }
            for (ch in 'a'..'z') {
                runCatching { Class.forName("$pkg.$ch", false, loader) }.getOrNull()?.let {
                    if (it.superclass == baseCls) candidateClasses.add(it)
                }
            }
            for (c1 in 'a'..'c') {
                for (c2 in 'a'..'z') {
                    runCatching { Class.forName("$pkg.$c1$c2", false, loader) }.getOrNull()?.let {
                        if (it.superclass == baseCls) candidateClasses.add(it)
                    }
                }
            }
        }

        for (cls in candidateClasses) {
            if (Modifier.isAbstract(cls.modifiers)) continue
            val ctor5 = runCatching {
                cls.getDeclaredConstructor(
                    Context::class.java,
                    Int::class.javaPrimitiveType,
                    CharSequence::class.java,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                )
            }.getOrNull()
            val ctor4 = if (ctor5 == null) {
                runCatching {
                    cls.getDeclaredConstructor(
                        Context::class.java,
                        Int::class.javaPrimitiveType,
                        CharSequence::class.java,
                        Int::class.javaPrimitiveType,
                    )
                }.getOrNull()
            } else null
            if (ctor5 == null && ctor4 == null) continue

            val fn0Methods = cls.declaredMethods.filter { m ->
                m.returnType == Void.TYPE &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0].name == "kotlin.jvm.functions.Function0"
            }.sortedBy { it.name }
            if (fn0Methods.isEmpty()) continue

            val instance = runCatching {
                if (ctor5 != null) {
                    ctor5.isAccessible = true
                    ctor5.newInstance(ctx, ENTRY_ID, ENTRY_TITLE, iconRes, null)
                } else {
                    ctor4!!.isAccessible = true
                    ctor4.newInstance(ctx, ENTRY_ID, ENTRY_TITLE, iconRes)
                }
            }.getOrNull() ?: continue

            val clickSetter = fn0Methods.first().apply { isAccessible = true }
            val fn0Type = clickSetter.parameterTypes[0]
            val fnLoader = fn0Type.classLoader ?: loader
            val unitObj = runCatching { fnLoader.loadClass("kotlin.Unit").getField("INSTANCE").get(null) }.getOrNull()
            val clickProxy = Proxy.newProxyInstance(fnLoader, arrayOf(fn0Type)) { proxy, method, args ->
                when (method.name) {
                    "invoke" -> {
                        openSettingsSafely(ctx)
                        unitObj
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "TabiClickProxy"
                    else -> null
                }
            }
            val bound = runCatching {
                clickSetter.invoke(instance, clickProxy)
                true
            }.getOrDefault(false)
            if (!bound) bindClickHandlers(instance, cls, ctx, loader, installClickHook)
            return instance
        }
        return null
    }

    private fun collectLiveSubClasses(items: List<Any>): Set<Class<*>> {
        val out = LinkedHashSet<Class<*>>()
        for (item in items) {
            out.add(item.javaClass)
            for (f in collectHierarchyFields(item.javaClass)) {
                if (f.type.isPrimitive) continue
                val sub = unwrapLazy(runCatching { f.get(item) }.getOrNull()) ?: continue
                if (sub.javaClass.name.startsWith("com.tencent.")) {
                    out.add(sub.javaClass)
                    for (sf in collectHierarchyFields(sub.javaClass)) {
                        if (sf.type.isPrimitive) continue
                        val ssub = runCatching { sf.get(sub) }.getOrNull() ?: continue
                        if (ssub.javaClass.name.startsWith("com.tencent.")) out.add(ssub.javaClass)
                    }
                }
            }
        }
        return out
    }

    private fun cloneAndCustomizeSample(
        sample: Any,
        ctx: Context,
        iconDrawable: Drawable,
        iconRes: Int,
        status: String,
        liveSubClasses: Set<Class<*>>,
        loader: ClassLoader,
        depth: Int = 0,
    ): Any? {
        if (depth > 3) return null
        val copy = shallowClone(sample) ?: return null
        val fields = collectHierarchyFields(copy.javaClass)

        for (f in fields) {
            val v = runCatching { f.get(copy) }.getOrNull()
            if (v is View || View::class.java.isAssignableFrom(f.type)) {
                runCatching { f.set(copy, null) }
            } else if (v is WeakReference<*> || WeakReference::class.java.isAssignableFrom(f.type)) {
                runCatching { f.set(copy, WeakReference<Any?>(null)) }
            } else if (f.type == Int::class.javaPrimitiveType && f.name.equals("id", ignoreCase = true)) {
                runCatching { f.setInt(copy, ENTRY_ID) }
            }
        }

        var replacedTitle = false
        for (f in fields) {
            val rawVal = runCatching { f.get(sample) }.getOrNull()
            if (rawVal is CharSequence) {
                val s = rawVal.toString()
                if (s == "通用" || s == "General") {
                    runCatching {
                        f.set(copy, ENTRY_TITLE)
                        replacedTitle = true
                    }
                }
            } else if (Drawable::class.java.isAssignableFrom(f.type)) {
                runCatching { f.set(copy, iconDrawable) }
            }
        }

        for (f in fields) {
            if (f.type.isPrimitive) continue
            val rawSub = runCatching { f.get(sample) }.getOrNull() ?: continue
            if (rawSub is CharSequence || rawSub is Number || rawSub is Boolean) continue
            val isLazy = rawSub.javaClass.name.startsWith("kotlin.") && rawSub.javaClass.name.contains("Lazy")
            val sub = if (isLazy) unwrapLazy(rawSub) ?: continue else rawSub
            val subPkg = sub.javaClass.name
            if (!subPkg.startsWith("com.tencent.")) continue

            if (matchesDirectLabel(sub, ctx, "通用") || matchesDirectLabel(sub, ctx, "General")) {
                val candidateLeft = tryCreateCustomLeft(sub, f.type, iconDrawable, iconRes, liveSubClasses)
                val safeLeft = candidateLeft?.takeIf { isCompatibleWithSampleGetters(copy.javaClass, f.type, it) }
                    ?: tryCreateSameClassLeft(sub, iconRes)
                    ?: shallowClone(sub)?.also { mutateLeftInPlace(it, ctx, iconDrawable) }
                if (safeLeft != null) {
                    val toWrite = if (isLazy) wrapInHostLazy(safeLeft, loader) ?: safeLeft else safeLeft
                    if (runCatching { f.set(copy, toWrite) }.isSuccess) replacedTitle = true
                }
            } else if (hasLabelDeep(sub, ctx, "通用", maxDepth = 2) || hasLabelDeep(sub, ctx, "General", maxDepth = 2)) {
                val nested = cloneAndCustomizeSample(sub, ctx, iconDrawable, iconRes, status, liveSubClasses, loader, depth + 1)
                if (nested != null) {
                    val toWrite = if (isLazy) wrapInHostLazy(nested, loader) ?: nested else nested
                    if (runCatching { f.set(copy, toWrite) }.isSuccess) replacedTitle = true
                }
            } else if (subPkg.startsWith("com.tencent.mobileqq.widget.listitem")) {
                val rightCopy = shallowClone(sub)
                if (rightCopy != null) {
                    setFirstCharSequenceField(rightCopy, status)
                    runCatching { f.set(copy, rightCopy) }
                }
            }
        }
        return if (replacedTitle) copy else null
    }

    private fun tryCreateCustomLeft(
        sampleLeft: Any,
        fieldDeclaredType: Class<*>,
        drawable: Drawable,
        fallbackIconRes: Int,
        liveSubClasses: Set<Class<*>>,
    ): Any? {
        val baseType = when {
            fieldDeclaredType != Any::class.java -> fieldDeclaredType
            sampleLeft.javaClass.superclass != null && sampleLeft.javaClass.superclass != Any::class.java ->
                sampleLeft.javaClass.superclass!!
            else -> sampleLeft.javaClass
        }
        val candidates = LinkedHashSet<Class<*>>()
        for (liveCls in liveSubClasses) {
            if (!Modifier.isAbstract(liveCls.modifiers) && baseType.isAssignableFrom(liveCls)) candidates.add(liveCls)
        }
        candidates.add(sampleLeft.javaClass)
        sampleLeft.javaClass.enclosingClass?.declaredClasses?.forEach {
            if (!Modifier.isAbstract(it.modifiers) && baseType.isAssignableFrom(it)) candidates.add(it)
        }
        baseType.declaredClasses.forEach {
            if (!Modifier.isAbstract(it.modifiers) && baseType.isAssignableFrom(it)) candidates.add(it)
        }

        for (cls in candidates) {
            for (ctor in cls.declaredConstructors) {
                ctor.isAccessible = true
                val p = ctor.parameterTypes
                val obj = runCatching {
                    when {
                        p.size == 2 && Drawable::class.java.isAssignableFrom(p[0]) &&
                            CharSequence::class.java.isAssignableFrom(p[1]) ->
                            ctor.newInstance(drawable, ENTRY_TITLE)
                        p.size == 2 && CharSequence::class.java.isAssignableFrom(p[0]) &&
                            Drawable::class.java.isAssignableFrom(p[1]) ->
                            ctor.newInstance(ENTRY_TITLE, drawable)
                        p.size == 3 && Drawable::class.java.isAssignableFrom(p[0]) &&
                            CharSequence::class.java.isAssignableFrom(p[1]) &&
                            p[2] == Int::class.javaPrimitiveType ->
                            ctor.newInstance(drawable, ENTRY_TITLE, 0)
                        else -> null
                    }
                }.getOrNull()
                if (obj != null) return obj
            }
        }
        for (cls in candidates) {
            for (ctor in cls.declaredConstructors) {
                ctor.isAccessible = true
                val p = ctor.parameterTypes
                val obj = runCatching {
                    when {
                        p.size == 2 && p[0] == Int::class.javaPrimitiveType &&
                            CharSequence::class.java.isAssignableFrom(p[1]) ->
                            ctor.newInstance(fallbackIconRes, ENTRY_TITLE)
                        p.size == 2 && CharSequence::class.java.isAssignableFrom(p[0]) &&
                            p[1] == Int::class.javaPrimitiveType ->
                            ctor.newInstance(ENTRY_TITLE, fallbackIconRes)
                        p.size == 1 && CharSequence::class.java.isAssignableFrom(p[0]) ->
                            ctor.newInstance(ENTRY_TITLE)
                        else -> null
                    }
                }.getOrNull()
                if (obj != null) return obj
            }
        }
        return null
    }

    private fun isCompatibleWithSampleGetters(ownerCls: Class<*>, fieldType: Class<*>, candidate: Any): Boolean {
        if (!fieldType.isInstance(candidate)) return false
        if (fieldType == Any::class.java) return true
        for (m in ownerCls.declaredMethods) {
            if (m.parameterTypes.isEmpty() && fieldType.isAssignableFrom(m.returnType) && m.returnType != fieldType) {
                if (!m.returnType.isInstance(candidate)) return false
            }
        }
        return true
    }

    private fun tryCreateSameClassLeft(sampleLeft: Any, fallbackIconRes: Int): Any? {
        for (ctor in sampleLeft.javaClass.declaredConstructors) {
            ctor.isAccessible = true
            val p = ctor.parameterTypes
            val obj = runCatching {
                when {
                    p.size == 2 && p[0] == Int::class.javaPrimitiveType &&
                        CharSequence::class.java.isAssignableFrom(p[1]) ->
                        ctor.newInstance(fallbackIconRes, ENTRY_TITLE)
                    p.size == 2 && CharSequence::class.java.isAssignableFrom(p[0]) &&
                        p[1] == Int::class.javaPrimitiveType ->
                        ctor.newInstance(ENTRY_TITLE, fallbackIconRes)
                    p.size == 1 && CharSequence::class.java.isAssignableFrom(p[0]) ->
                        ctor.newInstance(ENTRY_TITLE)
                    else -> null
                }
            }.getOrNull()
            if (obj != null) return obj
        }
        return null
    }

    private fun mutateLeftInPlace(leftCopy: Any, ctx: Context, drawable: Drawable) {
        for (f in collectHierarchyFields(leftCopy.javaClass)) {
            val v = runCatching { f.get(leftCopy) }.getOrNull()
            if (v is CharSequence) {
                if (v.toString() == "通用" || v.toString() == "General") {
                    runCatching { f.set(leftCopy, ENTRY_TITLE) }
                }
            } else if (Drawable::class.java.isAssignableFrom(f.type)) {
                runCatching { f.set(leftCopy, drawable) }
            } else if (v is Int && isStringResMatching(ctx, v, "通用")) {
                if (f.type.isAssignableFrom(String::class.java)) {
                    runCatching { f.set(leftCopy, ENTRY_TITLE) }
                }
            }
        }
    }

    private fun unwrapLazy(obj: Any?): Any? {
        if (obj == null) return null
        if (obj.javaClass.name.startsWith("kotlin.") && obj.javaClass.name.contains("Lazy")) {
            return runCatching {
                obj.javaClass.getMethod("getValue").apply { isAccessible = true }.invoke(obj)
            }.getOrNull()
        }
        return obj
    }

    private fun wrapInHostLazy(value: Any, loader: ClassLoader): Any? = runCatching {
        val lazyCls = Class.forName("kotlin.Lazy", false, loader)
        Proxy.newProxyInstance(loader, arrayOf(lazyCls)) { _, method, _ ->
            when (method.name) {
                "getValue" -> value
                "isInitialized" -> true
                "toString" -> value.toString()
                else -> null
            }
        }
    }.getOrNull()

    private fun setFirstCharSequenceField(target: Any, text: String) {
        for (f in collectHierarchyFields(target.javaClass)) {
            if (CharSequence::class.java.isAssignableFrom(f.type)) {
                runCatching { f.set(target, text) }
                return
            }
        }
    }

    private fun updateItemStatusText(item: Any, status: String) {
        for (f in collectHierarchyFields(item.javaClass)) {
            if (f.type.isPrimitive) continue
            val sub = unwrapLazy(runCatching { f.get(item) }.getOrNull()) ?: continue
            if (sub is CharSequence) continue
            if (sub.javaClass.name.startsWith("com.tencent.mobileqq.widget.listitem") &&
                !matchesDirectLabel(sub, null, ENTRY_TITLE)
            ) {
                setFirstCharSequenceField(sub, status)
            }
        }
    }

    private fun bindClickHandlers(
        target: Any,
        cls: Class<*>,
        ctx: Context,
        loader: ClassLoader,
        installClickHook: ((Method, (thisObj: Any?) -> Boolean) -> Unit)?,
    ) {
        val fn0Class = runCatching { Class.forName("kotlin.jvm.functions.Function0", false, loader) }.getOrNull()
        val fn1Class = runCatching { Class.forName("kotlin.jvm.functions.Function1", false, loader) }.getOrNull()
        val unitInstance = runCatching {
            Class.forName("kotlin.Unit", false, loader).getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        }.getOrNull()

        val fn0Proxy = fn0Class?.let { fnCls ->
            Proxy.newProxyInstance(loader, arrayOf(fnCls)) { proxy, method, args ->
                when (method.name) {
                    "invoke" -> {
                        openSettingsSafely(ctx)
                        unitInstance
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "TabiFn0Proxy"
                    else -> null
                }
            }
        }
        val fn1Proxy = fn1Class?.let { fnCls ->
            Proxy.newProxyInstance(loader, arrayOf(fnCls)) { proxy, method, args ->
                when (method.name) {
                    "invoke" -> {
                        val vCtx = (args?.firstOrNull() as? View)?.context ?: ctx
                        openSettingsSafely(vCtx)
                        unitInstance
                    }
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "TabiFn1Proxy"
                    else -> null
                }
            }
        }
        val viewClick = View.OnClickListener { v -> openSettingsSafely(v?.context ?: ctx) }

        fun isLikelyUnitClickField(f: Field): Boolean {
            val fname = f.name.lowercase()
            if (fname.contains("expose") || fname.contains("report") || fname.contains("visible") ||
                fname.contains("show") || fname.contains("enable")
            ) return false
            val gen = runCatching { f.genericType.toString() }.getOrDefault("")
            return gen.contains("kotlin.Unit") || fname.contains("click")
        }

        fun overwriteCallbacksOn(obj: Any) {
            for (f in collectHierarchyFields(obj.javaClass)) {
                val cur = runCatching { f.get(obj) }.getOrNull()
                when {
                    View.OnClickListener::class.java.isAssignableFrom(f.type) || cur is View.OnClickListener ->
                        runCatching { f.set(obj, viewClick) }
                    fn0Class != null && f.type == fn0Class && fn0Proxy != null && isLikelyUnitClickField(f) ->
                        runCatching { f.set(obj, fn0Proxy) }
                    fn1Class != null && f.type == fn1Class && fn1Proxy != null && isLikelyUnitClickField(f) ->
                        runCatching { f.set(obj, fn1Proxy) }
                }
            }
            for (m in Reflect.instanceMethods(obj.javaClass)) {
                if (m.parameterTypes.size == 1 && m.returnType == Void.TYPE) {
                    val p0 = m.parameterTypes[0]
                    if (p0 == View.OnClickListener::class.java && !m.name.contains("Right", ignoreCase = true)) {
                        runCatching { m.isAccessible = true; m.invoke(obj, viewClick) }
                    } else if (fn0Class != null && p0 == fn0Class && fn0Proxy != null &&
                        m.name.contains("click", ignoreCase = true)
                    ) {
                        runCatching { m.isAccessible = true; m.invoke(obj, fn0Proxy) }
                    }
                }
            }
        }

        overwriteCallbacksOn(target)
        for (f in collectHierarchyFields(cls)) {
            if (f.type.isPrimitive) continue
            val sub = unwrapLazy(runCatching { f.get(target) }.getOrNull()) ?: continue
            if (sub.javaClass.name.startsWith("com.tencent.mobileqq.widget.listitem")) {
                ownedItems.add(sub)
                overwriteCallbacksOn(sub)
            }
        }

        if (installClickHook != null) {
            var k: Class<*>? = cls
            while (k != null && k != Any::class.java && k.name.startsWith("com.tencent.mobileqq")) {
                if (hookedClickClasses.add(k)) {
                    for (m in k.declaredMethods) {
                        if (Modifier.isStatic(m.modifiers) || Modifier.isAbstract(m.modifiers) || m.isSynthetic) continue
                        val p = m.parameterTypes
                        val mayHandleClick = m.returnType == Void.TYPE && (
                            p.isEmpty() ||
                                (p.size == 1 && (p[0] == View::class.java || Context::class.java.isAssignableFrom(p[0])))
                            ) && !m.name.startsWith("onDestroy") && !m.name.startsWith("onCreate") &&
                            !m.name.startsWith("onResume") && !m.name.startsWith("onPause")
                        if (mayHandleClick) {
                            runCatching {
                                m.isAccessible = true
                                installClickHook(m) { thisObj ->
                                    if (thisObj != null && thisObj in ownedItems) {
                                        openSettingsSafely(null)
                                        true
                                    } else {
                                        false
                                    }
                                }
                            }
                        }
                    }
                }
                k = k.superclass
            }
        }
    }

    private fun isQqMainSettingsActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name
        if (name == QQ_SETTING_ACTIVITY) return true
        if (name.endsWith("QPublicFragmentActivity") || name.endsWith("QPublicTransFragmentActivity")) {
            val frag = runCatching { activity.intent?.getStringExtra("public_fragment_class") }.getOrNull() ?: return false
            return frag.endsWith(".MainSettingFragment") || frag.contains("setting.main.MainSetting")
        }
        return false
    }

    private fun syncAndEnhanceSettingsScreen(activity: Activity, decor: ViewGroup) {
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: decor
        val recycler = findViewByClassHint(content, "RecyclerView") as? ViewGroup ?: return

        tryInjectViaLiveAdapter(recycler, activity)
        enhanceRenderedRowInTree(recycler, activity)

        if (decor.findViewWithTag<View>(DECOR_WATCHER_TAG) == null) {
            decor.addView(
                View(activity).apply {
                    tag = DECOR_WATCHER_TAG
                    visibility = View.GONE
                },
                0,
                0,
            )
            recycler.viewTreeObserver.addOnGlobalLayoutListener {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    enhanceRenderedRowInTree(recycler, activity)
                }
            }
            recycler.viewTreeObserver.addOnScrollChangedListener {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    enhanceRenderedRowInTree(recycler, activity)
                }
            }
        }
    }

    private fun tryInjectViaLiveAdapter(recycler: ViewGroup, activity: Activity) {
        val getAdapter = Reflect.instanceMethods(recycler.javaClass)
            .firstOrNull { it.name == "getAdapter" && it.parameterTypes.isEmpty() } ?: return
        val rootAdapter = runCatching { getAdapter.apply { isAccessible = true }.invoke(recycler) }.getOrNull() ?: return

        val adapters = ArrayList<Any>(4)
        adapters.add(rootAdapter)
        for (m in Reflect.instanceMethods(rootAdapter.javaClass)) {
            if (m.parameterTypes.isEmpty() && List::class.java.isAssignableFrom(m.returnType)) {
                val sub = runCatching { m.apply { isAccessible = true }.invoke(rootAdapter) as? List<*> }.getOrNull()
                sub?.filterNotNull()?.forEach { if (it.javaClass.name.contains("Adapter")) adapters.add(it) }
            }
        }

        val loader = rootAdapter.javaClass.classLoader ?: activity.javaClass.classLoader ?: activity.classLoader ?: return
        for (adapter in adapters) {
            val getCurrentList = Reflect.instanceMethods(adapter.javaClass)
                .firstOrNull { it.name == "getCurrentList" && it.parameterTypes.isEmpty() }
            val submitList = Reflect.instanceMethods(adapter.javaClass)
                .firstOrNull { it.name == "submitList" && it.parameterTypes.size == 1 && List::class.java.isAssignableFrom(it.parameterTypes[0]) }
            if (getCurrentList != null && submitList != null) {
                val curList = runCatching { getCurrentList.apply { isAccessible = true }.invoke(adapter) as? List<*> }.getOrNull()
                if (curList != null && looksLikeFlattenedSettingsItems(curList, activity)) {
                    val rebuilt = buildFlattenedCopyWithEntry(curList, activity, loader)
                    if (rebuilt != null && runCatching { submitList.apply { isAccessible = true }.invoke(adapter, rebuilt) }.isSuccess) {
                        return
                    }
                }
            }

            val holders = ArrayList<Any>(4)
            holders.add(adapter)
            for (f in collectHierarchyFields(adapter.javaClass)) {
                if (f.type.isPrimitive) continue
                val sub = runCatching { f.get(adapter) }.getOrNull() ?: continue
                val n = sub.javaClass.name
                if ((n.startsWith("com.tencent.") || n.contains("Differ")) && sub !is View && sub !is Collection<*>) {
                    holders.add(sub)
                }
            }

            for (holder in holders) {
                for (f in collectHierarchyFields(holder.javaClass)) {
                    val raw = runCatching { f.get(holder) }.getOrNull() ?: continue
                    when (raw) {
                        is List<*> -> {
                            if (looksLikeMainSettingsGroups(raw, activity)) {
                                if (injectIntoFunctionalGroup(raw, activity, loader, null)) {
                                    rebindOrNotifyAdapter(adapter, raw)
                                    return
                                }
                            } else if (looksLikeFlattenedSettingsItems(raw, activity)) {
                                if (injectIntoFlattenedItemsList(holder, f, raw, activity, loader)) {
                                    notifyAdapterChanged(adapter)
                                    return
                                }
                            }
                        }
                        is Array<*> -> {
                            val list = raw.toList()
                            if (looksLikeMainSettingsGroups(list, activity)) {
                                if (injectIntoFunctionalGroup(list, activity, loader, null)) {
                                    rebindOrNotifyAdapter(adapter, raw)
                                    return
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun looksLikeFlattenedSettingsItems(items: List<*>, ctx: Context): Boolean {
        if (items.size < 4) return false
        var hasGeneral = false
        var hasOther = false
        for (item in items) {
            if (item == null) continue
            if (hasLabelDeep(item, ctx, "通用") || hasLabelDeep(item, ctx, "General")) hasGeneral = true
            if (hasLabelDeep(item, ctx, "消息通知") || hasLabelDeep(item, ctx, "隐私设置") || hasLabelDeep(item, ctx, "模式选择")) {
                hasOther = true
            }
            if (hasGeneral && hasOther) return true
        }
        return false
    }

    private fun buildFlattenedCopyWithEntry(items: List<*>, ctx: Context, loader: ClassLoader): ArrayList<Any?>? {
        val nonNull = items.filterNotNull()
        for (item in nonNull) {
            if (item in ownedItems || hasLabelDeep(item, ctx, ENTRY_TITLE)) {
                updateItemStatusText(item, statusShort(ctx))
                return null
            }
        }
        val (insertIdx, sample) = findAnchorIndexAndSample(items, ctx)
        if (sample == null) return null
        val created = buildItemFromGeneralSample(sample, nonNull, Any::class.java, ctx, loader, null) ?: return null
        ownedItems.add(created)
        val copy = ArrayList<Any?>(items.size + 1)
        val safeIdx = insertIdx.coerceIn(0, items.size)
        copy.addAll(items.subList(0, safeIdx))
        copy.add(created)
        copy.addAll(items.subList(safeIdx, items.size))
        return copy
    }

    private fun injectIntoFlattenedItemsList(
        holder: Any,
        listField: Field,
        items: List<*>,
        ctx: Context,
        loader: ClassLoader,
    ): Boolean {
        val nonNull = items.filterNotNull()
        for (item in nonNull) {
            if (item in ownedItems || hasLabelDeep(item, ctx, ENTRY_TITLE)) {
                updateItemStatusText(item, statusShort(ctx))
                return true
            }
        }
        val (insertIdx, sample) = findAnchorIndexAndSample(items, ctx)
        if (sample == null) return false
        val created = buildItemFromGeneralSample(sample, nonNull, Any::class.java, ctx, loader, null) ?: return false
        val safeIdx = insertIdx.coerceIn(0, items.size)

        val ok = runCatching {
            val copy = ArrayList<Any?>(items.size + 1)
            copy.addAll(items.subList(0, safeIdx))
            copy.add(created)
            copy.addAll(items.subList(safeIdx, items.size))
            if (listField.type.isAssignableFrom(ArrayList::class.java)) {
                listField.set(holder, copy)
                true
            } else {
                @Suppress("UNCHECKED_CAST")
                val mut = listField.get(holder) as? MutableList<Any?> ?: return@runCatching false
                mut.add(safeIdx, created)
                true
            }
        }.getOrDefault(false)
        if (ok) ownedItems.add(created)
        return ok
    }

    private fun rebindOrNotifyAdapter(adapter: Any, groupsSource: Any) {
        for (m in Reflect.instanceMethods(adapter.javaClass)) {
            if (m.parameterTypes.size == 1 && m.returnType == Void.TYPE && m.parameterTypes[0].isInstance(groupsSource)) {
                if (runCatching { m.isAccessible = true; m.invoke(adapter, groupsSource) }.isSuccess) {
                    notifyAdapterChanged(adapter)
                    return
                }
            }
        }
        notifyAdapterChanged(adapter)
    }

    private fun notifyAdapterChanged(adapter: Any) {
        Reflect.instanceMethods(adapter.javaClass)
            .firstOrNull { it.name == "notifyDataSetChanged" && it.parameterTypes.isEmpty() }
            ?.let { runCatching { it.apply { isAccessible = true }.invoke(adapter) } }
    }

    private fun ensureFallbackIfStillMissing(activity: Activity, decor: ViewGroup) {
        val existingFallback = decor.findViewWithTag<View>(FALLBACK_VIEW_TAG)
        if (existingFallback != null) {
            existingFallback.findViewWithTag<TextView>("status")?.text = statusShort(activity)
            return
        }
        val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: decor
        if (findExactTextView(content, ENTRY_TITLE) != null || ownedItems.isNotEmpty()) return

        val anchorTv = findExactTextView(content, SIBLING_TITLE) ?: findExactTextView(content, "通用")
        if (anchorTv != null) {
            var p = anchorTv.parent
            var childUnderGroup: View = anchorTv
            while (p is ViewGroup && p !== content && !p.javaClass.name.contains("RecyclerView")) {
                if (p is LinearLayout && p.orientation == LinearLayout.VERTICAL && p.childCount >= 2 &&
                    hasTextInView(p, "消息通知")
                ) {
                    val idx = p.indexOfChild(childUnderGroup).let { if (it >= 0) it + 1 else p.childCount }
                    p.addView(buildQuiDividerView(activity), idx)
                    p.addView(buildQuiFallbackRow(activity, standaloneCard = false), idx + 1)
                    return
                }
                childUnderGroup = p
                p = p.parent
            }
        }

        val scrollLinear = findScrollLinearContainer(content)
        if (scrollLinear != null) {
            var insertAt = scrollLinear.childCount
            for (i in 0 until scrollLinear.childCount) {
                val child = scrollLinear.getChildAt(i)
                if (hasTextInView(child, SIBLING_TITLE)) {
                    insertAt = i + 1
                    break
                }
                if (hasTextInView(child, "通用")) {
                    insertAt = i + 1
                }
            }
            scrollLinear.addView(buildQuiFallbackRow(activity, standaloneCard = true), insertAt)
        }
    }

    private fun enhanceRenderedRowInTree(root: View, activity: Activity) {
        val titleTv = findExactTextView(root, ENTRY_TITLE) ?: return
        if (titleTv.rootView?.findViewWithTag<View>(FALLBACK_VIEW_TAG)?.let { hasTextInView(it, ENTRY_TITLE) } == true &&
            ownedItems.isEmpty()
        ) return

        var rowView: ViewGroup? = null
        var p = titleTv.parent
        var depth = 0
        while (p is ViewGroup && p !== root && depth < 5) {
            if (p.isClickable || p.javaClass.name.contains("ListItem", ignoreCase = true)) {
                rowView = p
                break
            }
            if (rowView == null && p.childCount >= 2) rowView = p
            p = p.parent
            depth++
        }
        val row = rowView ?: (titleTv.parent as? ViewGroup) ?: return

        val leftIv = findFirstImageViewBeforeText(row, titleTv)
        if (leftIv != null && leftIv.drawable !is QqTabiIconDrawable) {
            leftIv.visibility = View.VISIBLE
            leftIv.setImageDrawable(QqTabiIconDrawable(activity, sizeDp = 20))
        }
        updateStatusTextViewInRow(row, titleTv, statusShort(activity))
        row.isClickable = true
        row.setOnClickListener { openSettingsSafely(activity) }
    }

    private fun findExactTextView(v: View, text: String): TextView? {
        if (v is TextView && v.text?.toString() == text) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findExactTextView(v.getChildAt(i), text)?.let { return it }
        }
        return null
    }

    private fun findFirstImageViewBeforeText(row: ViewGroup, titleTv: TextView): ImageView? {
        val allImages = ArrayList<ImageView>(3)
        fun collect(v: View) {
            if (v is ImageView) allImages.add(v)
            else if (v is ViewGroup) {
                for (i in 0 until v.childCount) collect(v.getChildAt(i))
            }
        }
        collect(row)
        return allImages.firstOrNull { iv ->
            iv.width <= (36 * row.resources.displayMetrics.density).toInt() || iv.left <= titleTv.left
        }
    }

    private fun updateStatusTextViewInRow(row: ViewGroup, titleTv: TextView, status: String) {
        fun walk(v: View) {
            if (v is TextView && v !== titleTv) {
                val cur = v.text?.toString().orEmpty()
                if (cur == "旅行中" || cur == "已关闭" || cur.isEmpty()) {
                    if (cur != status) v.text = status
                }
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(row)
    }

    private fun hasLabelDeep(obj: Any?, ctx: Context?, target: String, maxDepth: Int = 3, depth: Int = 0): Boolean {
        val unwrapped = unwrapLazy(obj) ?: return false
        if (depth > maxDepth) return false
        if (matchesDirectLabel(unwrapped, ctx, target)) return true
        for (f in collectHierarchyFields(unwrapped.javaClass)) {
            if (f.type.isPrimitive) continue
            val sub = unwrapLazy(runCatching { f.get(unwrapped) }.getOrNull()) ?: continue
            if (sub is CharSequence || sub is Number || sub is Boolean) continue
            if (sub.javaClass.name.startsWith("com.tencent.")) {
                if (hasLabelDeep(sub, ctx, target, maxDepth, depth + 1)) return true
            }
        }
        return false
    }

    private fun matchesDirectLabel(obj: Any, ctx: Context?, target: String): Boolean {
        if (obj is CharSequence) return obj.toString() == target
        for (f in collectHierarchyFields(obj.javaClass)) {
            val v = runCatching { f.get(obj) }.getOrNull() ?: continue
            if (v is CharSequence && v.toString() == target) return true
            if (ctx != null && v is Int && isStringResMatching(ctx, v, target)) return true
        }
        return false
    }

    private fun isStringResMatching(ctx: Context, resId: Int, target: String): Boolean {
        if ((resId ushr 24) != 0x7f) return false
        return runCatching { ctx.resources.getString(resId) }.getOrNull() == target
    }

    private fun collectHierarchyFields(startClass: Class<*>): List<Field> {
        val out = ArrayList<Field>(12)
        var c: Class<*>? = startClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers)) continue
                f.isAccessible = true
                out.add(f)
            }
            c = c.superclass
        }
        return out
    }

    private fun shallowClone(src: Any): Any? {
        val u = unsafeObj ?: return null
        val alloc = unsafeAllocMethod ?: return null
        return runCatching {
            val copy = alloc.invoke(u, src.javaClass) ?: return null
            for (f in collectHierarchyFields(src.javaClass)) f.set(copy, f.get(src))
            copy
        }.getOrNull()
    }

    private fun resolveFallbackIconRes(ctx: Context): Int {
        for (name in arrayOf("qui_tuning", "qui_setting", "skin_setting_icon")) {
            val id = runCatching {
                ctx.resources.getIdentifier(name, "drawable", ConfigBridge.HOST_PACKAGE)
            }.getOrDefault(0)
            if (id != 0) return id
        }
        return android.R.drawable.ic_menu_manage
    }

    private fun hasTextInView(v: View, target: String): Boolean {
        if (v is TextView && v.text?.toString() == target) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) if (hasTextInView(v.getChildAt(i), target)) return true
        }
        return false
    }

    private fun findScrollLinearContainer(v: View): LinearLayout? {
        if (v is ScrollView && v.childCount > 0) {
            val child = v.getChildAt(0)
            if (child is LinearLayout && child.orientation == LinearLayout.VERTICAL) return child
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findScrollLinearContainer(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun findViewByClassHint(v: View, hint: String): View? {
        if (v.javaClass.name.contains(hint, ignoreCase = true)) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findViewByClassHint(v.getChildAt(i), hint)?.let { return it }
        }
        return null
    }

    private fun buildQuiDividerView(context: Context): View {
        val density = context.resources.displayMetrics.density
        val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val h = (0.6f * density).roundToInt().coerceAtLeast(1)
        return View(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h).apply {
                leftMargin = (48 * density).roundToInt()
            }
            setBackgroundColor(if (isNight) 0xFF2C2C2E.toInt() else 0xFFEBEBF0.toInt())
        }
    }

    private fun buildQuiFallbackRow(context: Context, standaloneCard: Boolean): View {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()
        val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        val cardBg = if (isNight) 0xFF1C1C1E.toInt() else Color.WHITE
        val pressedBg = if (isNight) 0xFF28282C.toInt() else 0xFFECEEF2.toInt()
        val fg = if (isNight) 0xFFF0F0F2.toInt() else 0xFF1A1A1A.toInt()
        val sub = if (isNight) 0xFF8E8E93.toInt() else 0xFF8C8C93.toInt()
        val chevronCol = if (isNight) 0xFF636368.toInt() else 0xFFC2C2C7.toInt()
        val radius = if (standaloneCard) dp(10).toFloat() else 0f

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = StateListDrawable().apply {
                addState(
                    intArrayOf(android.R.attr.state_pressed),
                    GradientDrawable().apply { cornerRadius = radius; setColor(pressedBg) },
                )
                addState(
                    intArrayOf(),
                    GradientDrawable().apply { cornerRadius = radius; setColor(cardBg) },
                )
            }
            setOnClickListener { openSettingsSafely(context) }

            addView(
                ImageView(context).apply { setImageDrawable(QqTabiIconDrawable(context, 20)) },
                LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(12) },
            )
            addView(
                TextView(context).apply {
                    text = ENTRY_TITLE
                    textSize = 16f
                    setTextColor(fg)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                TextView(context).apply {
                    tag = "status"
                    text = statusShort(context)
                    textSize = 14f
                    setTextColor(sub)
                    setPadding(0, 0, dp(8), 0)
                },
            )
            addView(ImageView(context).apply {
                setImageDrawable(QuiChevronDrawable(context, pointLeft = false, strokeColor = chevronCol))
            })
        }

        if (!standaloneCard) {
            row.tag = FALLBACK_VIEW_TAG
            return row
        }
        return FrameLayout(context).apply {
            tag = FALLBACK_VIEW_TAG
            setPadding(dp(16), dp(8), dp(16), dp(4))
            addView(
                row,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }
}
