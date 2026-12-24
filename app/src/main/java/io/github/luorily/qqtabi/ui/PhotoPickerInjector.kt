/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import io.github.luorily.qqtabi.config.CompressMode
import io.github.luorily.qqtabi.config.CompressPreset
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.core.TabiCore
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * 选图 / 大图预览 / 聊天快捷相册栏 UI 注入器：
 * 在 QQ 原生 `○ 原图` 按钮旁动态插入视觉完全融合的 `○ 低清` 按钮。
 *
 * 交互约定：
 *  - 与「原图」严格互斥：勾选「低清」会自动取消「原图」；勾选「原图」会自动取消「低清」；
 *  - 两者都未选时走 QQ 原生标清；
 *  - 长按「低清」可弹出轻量调参弹窗，快速切换 KB 上限 / 预设档位；
 *  - 勾选状态写入跨进程 mmap [io.github.luorily.qqtabi.core.SharedRuntimeState]，打通 `:peak` / 主进程 / `:MSF`。
 */
object PhotoPickerInjector {

    private const val TAG = "QQTabi.PickerUi"
    private const val LOW_RES_TAG = "io.github.luorily.qqtabi.low_res_toggle"
    private const val WATCHER_TAG = "io.github.luorily.qqtabi.picker_watcher"

    private val attachedWindows = Collections.synchronizedSet(
        Collections.newSetFromMap(WeakHashMap<View, Boolean>()),
    )

    fun onHostActivityResumed(activity: Activity) {
        val cfg = ConfigBridge.getCachedOrDefault()
        if (!cfg.injectPickerButton) return
        val decor = runCatching { activity.window?.decorView as? ViewGroup }.getOrNull() ?: return
        if (!looksLikePhotoOrChatActivity(activity)) return

        installWindowWatcher(activity, decor)
        decor.post {
            if (!activity.isFinishing && !activity.isDestroyed) {
                runCatching { scanAndInject(activity, decor) }
            }
        }
        decor.postDelayed({
            if (!activity.isFinishing && !activity.isDestroyed) {
                runCatching { scanAndInject(activity, decor) }
            }
        }, 250L)
    }

    private fun looksLikePhotoOrChatActivity(activity: Activity): Boolean {
        val name = activity.javaClass.name.lowercase()
        // 覆盖大图预览、相册宫格、QPublicFragmentActivity（NT 相册/预览）及聊天页快捷相册抽屉
        return name.contains("photo") ||
            name.contains("album") ||
            name.contains("media") ||
            name.contains("picker") ||
            name.contains("preview") ||
            name.contains("splash") ||
            name.contains("chat") ||
            name.contains("qpublic")
    }

    private fun installWindowWatcher(activity: Activity, decor: ViewGroup) {
        if (!attachedWindows.add(decor)) return
        if (decor.findViewWithTag<View>(WATCHER_TAG) != null) return
        decor.addView(
            View(activity).apply {
                tag = WATCHER_TAG
                visibility = View.GONE
            },
            0,
            0,
        )
        var lastScanMs = 0L
        decor.viewTreeObserver.addOnGlobalLayoutListener {
            if (activity.isFinishing || activity.isDestroyed) return@addOnGlobalLayoutListener
            val now = SystemClock.uptimeMillis()
            if (now - lastScanMs < 180L) return@addOnGlobalLayoutListener
            lastScanMs = now
            runCatching { scanAndInject(activity, decor) }
        }
    }

    private fun scanAndInject(activity: Activity, root: ViewGroup) {
        val cfg = ConfigBridge.getCachedOrDefault()
        if (!cfg.injectPickerButton) return

        val origTextView = findOriginalButtonTextView(root) ?: return
        val anchorInfo = resolveOriginalAnchor(origTextView) ?: return
        val container = anchorInfo.parentContainer

        val existing = container.findViewWithTag<View>(LOW_RES_TAG)
        if (existing != null) {
            syncExistingButton(activity, existing, anchorInfo)
            return
        }

        // 首次进入选图栏：若开启旅行模式且开启「旅行模式默认勾选低清」，自动激活（原图未选中时）
        val nowMs = SystemClock.elapsedRealtime()
        val origChecked = isOriginalChecked(anchorInfo)
        val state = TabiCore.runtimeState
        var lowResChecked = state.readLowResSelection(nowMs).active
        if (!origChecked && cfg.travelModeEnabled && cfg.autoSelectLowResInTravelMode && !lowResChecked) {
            state.setLowResActive(true, nowMs)
            lowResChecked = true
        } else if (origChecked && lowResChecked) {
            state.setLowResActive(false, nowMs)
            lowResChecked = false
        }

        val btn = buildLowResToggleView(activity, anchorInfo, initialChecked = lowResChecked)
        val attached = attachNextToAnchor(container, anchorInfo.anchorView, btn, activity)
        if (attached) {
            Log.i(
                TAG,
                "injected 低清 button in ${activity.javaClass.simpleName} " +
                    "(parent=${container.javaClass.simpleName}, checked=$lowResChecked)",
            )
        }
    }

    private data class OriginalAnchor(
        val textView: TextView,
        val anchorView: View,
        val parentContainer: ViewGroup,
        val checkable: CompoundButton?,
        val clickTarget: View,
    )

    private fun findOriginalButtonTextView(view: View): TextView? {
        if (view.visibility != View.VISIBLE) return null
        if (view is TextView && view.tag != LOW_RES_TAG) {
            val txt = view.text?.toString()?.trim().orEmpty()
            if (isOriginalLabel(txt)) return view
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findOriginalButtonTextView(view.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    internal fun isOriginalLabel(text: String): Boolean {
        if (text == "原图" || text.equals("Original", ignoreCase = true)) return true
        return text.startsWith("原图(") || text.startsWith("原图（") || text.startsWith("原图 ")
    }

    /**
     * 定位「原图」所在的可点击整体及其直接父栏位容器（兼容 `CheckBox` 单控件与 `LinearLayout(圆圈 + 文字)` 组合控件）。
     */
    private fun resolveOriginalAnchor(tv: TextView): OriginalAnchor? {
        val directCheckable = tv as? CompoundButton
        val p1 = tv.parent as? ViewGroup
        // 若父容器本身是一个只包裹了「圆圈 + 原图文字」的紧凑小容器，则以该小容器为锚点，插到它的父容器（底部栏）里
        if (p1 != null && p1.childCount <= 3 && !containsSendButton(p1)) {
            val p2 = p1.parent as? ViewGroup
            if (p2 != null) {
                val siblingCheck = directCheckable ?: findCompoundButton(p1)
                val clickable = if (p1.isClickable) p1 else (siblingCheck ?: tv)
                return OriginalAnchor(
                    textView = tv,
                    anchorView = p1,
                    parentContainer = p2,
                    checkable = siblingCheck,
                    clickTarget = clickable,
                )
            }
        }
        val parent = p1 ?: (tv.rootView as? ViewGroup) ?: return null
        return OriginalAnchor(
            textView = tv,
            anchorView = tv,
            parentContainer = parent,
            checkable = directCheckable,
            clickTarget = tv,
        )
    }

    private fun containsSendButton(group: ViewGroup): Boolean {
        for (i in 0 until group.childCount) {
            val c = group.getChildAt(i)
            if (c is TextView) {
                val t = c.text?.toString().orEmpty()
                if (t.startsWith("发送") || t.equals("Send", ignoreCase = true)) return true
            } else if (c is ViewGroup && containsSendButton(c)) {
                return true
            }
        }
        return false
    }

    private fun findCompoundButton(group: ViewGroup): CompoundButton? {
        for (i in 0 until group.childCount) {
            val c = group.getChildAt(i)
            if (c is CompoundButton) return c
            if (c is ViewGroup) findCompoundButton(c)?.let { return it }
        }
        return null
    }

    private fun isOriginalChecked(anchor: OriginalAnchor): Boolean {
        anchor.checkable?.let { return it.isChecked }
        if (anchor.anchorView.isSelected || anchor.textView.isSelected) return true
        // 部分 QQ 版本在「原图」旁放了一个带 selected 态的 ImageView
        val grp = anchor.anchorView as? ViewGroup
        if (grp != null) {
            for (i in 0 until grp.childCount) {
                val c = grp.getChildAt(i)
                if (c is CompoundButton && c.isChecked) return true
                if (c is ImageView && c.isSelected) return true
            }
        }
        return false
    }

    private fun turnOffOriginal(anchor: OriginalAnchor) {
        if (!isOriginalChecked(anchor)) return
        // 优先走原生点击以触发 QQ 内部 ViewModel / Intent 状态同步，再补一层 isChecked 兜底
        runCatching { anchor.clickTarget.performClick() }
        if (isOriginalChecked(anchor)) {
            anchor.checkable?.isChecked = false
            anchor.anchorView.isSelected = false
            anchor.textView.isSelected = false
        }
    }

    private fun buildLowResToggleView(
        activity: Activity,
        anchor: OriginalAnchor,
        initialChecked: Boolean,
    ): LinearLayout {
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        val textColor = anchor.textView.currentTextColor.let {
            if (Color.alpha(it) < 100) Color.WHITE else it
        }
        val textSizePx = anchor.textView.textSize.takeIf { it > 10f } ?: (14f * density)
        val accent = SettingsUi.accentColor(activity)

        val circleDrawable = LowResCircleDrawable(activity, ringColor = textColor, fillColor = accent).apply {
            checked = initialChecked
        }
        val iconView = ImageView(activity).apply {
            tag = "circle"
            setImageDrawable(circleDrawable)
        }
        val labelView = TextView(activity).apply {
            tag = "label"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx)
            isSingleLine = true
            text = formatLabel(initialChecked)
        }

        return LinearLayout(activity).apply {
            tag = LOW_RES_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            isClickable = true
            isLongClickable = true

            addView(iconView, LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(5) })
            addView(labelView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            setOnClickListener {
                val nowMs = SystemClock.elapsedRealtime()
                val next = !circleDrawable.checked
                if (next) {
                    turnOffOriginal(anchor)
                }
                TabiCore.runtimeState.setLowResActive(next, nowMs)
                circleDrawable.checked = next
                labelView.text = formatLabel(next)
            }

            setOnLongClickListener {
                showQuickAdjustDialog(activity) {
                    val nowMs = SystemClock.elapsedRealtime()
                    turnOffOriginal(anchor)
                    circleDrawable.checked = true
                    labelView.text = formatLabel(true)
                    TabiCore.runtimeState.setLowResActive(true, nowMs)
                }
                true
            }
        }
    }

    private fun syncExistingButton(activity: Activity, btn: View, anchor: OriginalAnchor) {
        val nowMs = SystemClock.elapsedRealtime()
        val state = TabiCore.runtimeState
        val origChecked = isOriginalChecked(anchor)
        var lowResChecked = state.readLowResSelection(nowMs).active

        // 若用户刚点了「原图」，立刻取消「低清」实现双向互斥
        if (origChecked && lowResChecked) {
            state.setLowResActive(false, nowMs)
            lowResChecked = false
        }

        val iconView = btn.findViewWithTag<ImageView>("circle")
        val labelView = btn.findViewWithTag<TextView>("label")
        val drawable = iconView?.drawable as? LowResCircleDrawable
        if (drawable != null && drawable.checked != lowResChecked) {
            drawable.checked = lowResChecked
        }
        val expectedText = formatLabel(lowResChecked)
        if (labelView != null && labelView.text?.toString() != expectedText) {
            labelView.text = expectedText
        }

        // 若是相对绝对坐标挂载（ConstraintLayout/FrameLayout 兜底），随布局动态对齐到原图右侧
        if (btn.getTag(POSITION_FOLLOW_TAG_KEY) == true) {
            alignOverlayNextToAnchor(btn, anchor.anchorView, activity)
        }
    }

    private fun formatLabel(checked: Boolean): String {
        if (!checked) return "低清"
        val cfg = ConfigBridge.getCachedOrDefault()
        val sel = TabiCore.runtimeState.readLowResSelection(SystemClock.elapsedRealtime())
        val spec = sel.effectiveSpec(cfg)
        return "低清·${spec.shortTag()}"
    }

    private fun attachNextToAnchor(
        parent: ViewGroup,
        anchorView: View,
        btn: View,
        activity: Activity,
    ): Boolean {
        val density = activity.resources.displayMetrics.density
        val gapPx = (10 * density).roundToInt()

        return runCatching {
            when (parent) {
                is LinearLayout -> {
                    val idx = parent.indexOfChild(anchorView)
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        leftMargin = gapPx
                    }
                    if (idx >= 0) parent.addView(btn, idx + 1, lp) else parent.addView(btn, lp)
                    true
                }
                is RelativeLayout -> {
                    if (anchorView.id == View.NO_ID) {
                        anchorView.id = View.generateViewId()
                    }
                    val lp = RelativeLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        addRule(RelativeLayout.RIGHT_OF, anchorView.id)
                        addRule(RelativeLayout.CENTER_VERTICAL)
                        leftMargin = gapPx
                    }
                    parent.addView(btn, lp)
                    true
                }
                else -> {
                    // ConstraintLayout / FrameLayout / 自定义底部栏：添加为同级子 View 并紧贴原图右侧对齐
                    val lp = ViewGroup.MarginLayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    btn.setTag(POSITION_FOLLOW_TAG_KEY, true)
                    parent.addView(btn, lp)
                    parent.post { alignOverlayNextToAnchor(btn, anchorView, activity) }
                    true
                }
            }
        }.onFailure {
            Log.w(TAG, "attachNextToAnchor failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun alignOverlayNextToAnchor(btn: View, anchorView: View, context: Context) {
        if (anchorView.width <= 0 || btn.width <= 0) return
        val gap = (10 * context.resources.displayMetrics.density).roundToInt()
        val targetX = anchorView.x + anchorView.width + gap
        val targetY = anchorView.y + (anchorView.height - btn.height) * 0.5f
        btn.x = targetX
        btn.y = targetY
    }

    private fun showQuickAdjustDialog(activity: Activity, onUpdated: () -> Unit) {
        val cfg = ConfigBridge.getCachedOrDefault()
        val items = arrayOf(
            "极省 · ≤ 50 KB（960px）",
            "轻旅 · ≤ 100 KB（1280px）",
            "清晰省流 · ≤ 250 KB（1600px）",
            "固定画质 · 55%（1280px）",
            "自定义目标 KB 上限...",
            "恢复默认配置（${cfg.compressSpec().shortTag()}）",
        )
        runCatching {
            AlertDialog.Builder(activity)
                .setTitle("低清发送档位（本次生效）")
                .setItems(items) { _, which ->
                    val now = SystemClock.elapsedRealtime()
                    val state = TabiCore.runtimeState
                    when (which) {
                        0 -> state.setTempOverride(CompressPreset.ULTRA_LITE.mode, 50, 960, 50, now)
                        1 -> state.setTempOverride(CompressPreset.TRAVEL.mode, 100, 1280, 60, now)
                        2 -> state.setTempOverride(CompressPreset.CLEAR.mode, 250, 1600, 75, now)
                        3 -> state.setTempOverride(CompressMode.QUALITY_SCALE, 100, 1280, 55, now)
                        4 -> {
                            showCustomKbInput(activity, onUpdated)
                            return@setItems
                        }
                        5 -> state.clearTempOverride(now)
                    }
                    onUpdated()
                }
                .show()
        }
    }

    private fun showCustomKbInput(activity: Activity, onUpdated: () -> Unit) {
        val input = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "例如 80（单位 KB，范围 15~2048）"
            val cur = ConfigBridge.getCachedOrDefault().targetSizeKb
            setText(cur.toString())
            setSelection(text.length)
        }
        AlertDialog.Builder(activity)
            .setTitle("自定义目标体积（KB）")
            .setView(input)
            .setPositiveButton("确定") { _, _ ->
                val kb = input.text?.toString()?.trim()?.toIntOrNull()
                if (kb == null || kb < 15 || kb > 2048) {
                    Toast.makeText(activity, "请输入 15 ~ 2048 之间的整数 KB", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val edge = ConfigBridge.getCachedOrDefault().maxLongEdge
                TabiCore.runtimeState.setTempOverride(
                    CompressMode.TARGET_SIZE,
                    kb,
                    edge,
                    60,
                    SystemClock.elapsedRealtime(),
                )
                onUpdated()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private const val POSITION_FOLLOW_TAG_KEY = 0x71544101

    /**
     * 与 QQ 选图栏 `○ 原图` 视觉一致的圆圈勾选图标：未选中为细空心圆，选中为实心主题色圆 + 白色对勾。
     */
    private class LowResCircleDrawable(
        context: Context,
        private val ringColor: Int,
        private val fillColor: Int,
    ) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val sizePx = (18 * density).roundToInt()

        var checked: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    invalidateSelf()
                }
            }

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
            color = ringColor
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.8f * density
            color = Color.WHITE
        }
        private val checkPath = Path()

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = (minOf(b.width(), b.height()) * 0.5f) - ringPaint.strokeWidth
            if (!checked) {
                canvas.drawCircle(cx, cy, r, ringPaint)
            } else {
                canvas.drawCircle(cx, cy, r + ringPaint.strokeWidth * 0.4f, fillPaint)
                checkPath.reset()
                checkPath.moveTo(cx - r * 0.48f, cy + r * 0.02f)
                checkPath.lineTo(cx - r * 0.12f, cy + r * 0.38f)
                checkPath.lineTo(cx + r * 0.50f, cy - r * 0.34f)
                canvas.drawPath(checkPath, checkPaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            ringPaint.alpha = alpha
            fillPaint.alpha = alpha
            checkPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            ringPaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
            checkPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
