/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import io.github.luorily.qqtabi.R
import io.github.luorily.qqtabi.config.ConfigBridge
import kotlin.math.roundToInt

/**
 * 矢量绘制的 QQ 风格细尖括号图标（顶栏左侧返回 `<` 与列表行右侧 `>`）。
 */
class QuiChevronDrawable(
    context: Context,
    private val pointLeft: Boolean,
    strokeColor: Int,
    widthDp: Float = if (pointLeft) 10f else 7f,
    heightDp: Float = if (pointLeft) 18f else 13f,
    strokeDp: Float = if (pointLeft) 1.8f else 1.5f,
) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val wPx = (widthDp * density).roundToInt().coerceAtLeast(6)
    private val hPx = (heightDp * density).roundToInt().coerceAtLeast(10)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = strokeDp * density
        color = strokeColor
    }
    private val path = Path()

    override fun getIntrinsicWidth(): Int = wPx
    override fun getIntrinsicHeight(): Int = hPx

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val pad = paint.strokeWidth * 0.8f
        val left = b.left + pad
        val right = b.right - pad
        val top = b.top + pad
        val bottom = b.bottom - pad
        val midY = (top + bottom) * 0.5f

        path.reset()
        if (pointLeft) {
            path.moveTo(right, top)
            path.lineTo(left, midY)
            path.lineTo(right, bottom)
        } else {
            path.moveTo(left, top)
            path.lineTo(right, midY)
            path.lineTo(left, bottom)
        }
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 矢量绘制的 QQ 风格单选对勾 `✓`。
 */
class QuiCheckmarkDrawable(context: Context, strokeColor: Int) : Drawable() {
    private val density = context.resources.displayMetrics.density
    private val sizePx = (18 * density).roundToInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.0f * density
        color = strokeColor
    }
    private val path = Path()

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        path.reset()
        path.moveTo(b.left + w * 0.16f, b.top + h * 0.52f)
        path.lineTo(b.left + w * 0.41f, b.top + h * 0.76f)
        path.lineTo(b.left + w * 0.84f, b.top + h * 0.26f)
        canvas.drawPath(path, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 与姊妹模块 `qqkuchiguse` 完全一致的仿 QQ 原生设置界面（QUI Design）组件库。
 */
object SettingsUi {

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).roundToInt()

    fun color(ctx: Context, resId: Int): Int = ctx.resources.getColor(resId, ctx.theme)

    fun isNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    internal fun foregroundOn(color: Int): Int =
        if (299 * Color.red(color) + 587 * Color.green(color) + 114 * Color.blue(color) > 154000) {
            0xFF17171B.toInt()
        } else {
            Color.WHITE
        }

    /** 动态解析宿主 QQ 当前装扮主题（简洁模式多彩主题 / 经典蓝 / 夜间模式）的主操作强调色。 */
    fun accentColor(ctx: Context): Int {
        val fallback = color(ctx, R.color.accent)
        if (ctx.packageName != ConfigBridge.HOST_PACKAGE) return fallback

        val night = isNight(ctx)
        val res = ctx.resources
        var tokenColor: Int? = null
        for (name in arrayOf("qui_common_brand_standard", "qui_button_bg_primary_default", "skin_color_button_blue")) {
            val id = runCatching { res.getIdentifier(name, "color", ConfigBridge.HOST_PACKAGE) }.getOrDefault(0)
            if (id != 0) {
                val c = runCatching {
                    @Suppress("DEPRECATION")
                    res.getColorStateList(id)?.defaultColor
                }.getOrNull()
                if (c != null && Color.alpha(c) >= 200) {
                    tokenColor = c
                    if (!isDefaultStaticBlue(c) && isChromatic(c, minSat = 0.15f)) {
                        return normalizeBrandColor(c)
                    }
                    break
                }
            }
        }
        val headerSample = resolveHostHeaderStyle(ctx, night).statusBarColor
        if (isChromatic(headerSample, minSat = 0.18f)) {
            return normalizeBrandColor(headerSample)
        }
        return tokenColor?.let { normalizeBrandColor(it) } ?: fallback
    }

    fun accentWashColor(ctx: Context): Int {
        val c = accentColor(ctx)
        val alpha = if (isNight(ctx)) 0x2E else 0x1A
        return Color.argb(alpha, Color.red(c), Color.green(c), Color.blue(c))
    }

    private fun isDefaultStaticBlue(c: Int): Boolean {
        val rgb = c and 0x00FFFFFF
        return rgb == 0x0099FF || rgb == 0x0066CC || rgb == 0x12B7F5
    }

    private fun isChromatic(c: Int, minSat: Float): Boolean {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        return hsv[1] >= minSat && hsv[2] >= 0.22f
    }

    private fun normalizeBrandColor(c: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        if (hsv[1] >= 0.15f) {
            hsv[2] = hsv[2].coerceIn(0.52f, 0.88f)
        }
        return Color.HSVToColor(0xFF, hsv)
    }

    class QuiTopBarHolder(
        val view: View,
        val titleView: TextView,
        val actionView: TextView,
        var onBackClick: () -> Unit,
    )

    fun buildQuiTopBar(
        activity: Activity,
        initialTitle: String,
        actionText: String? = null,
        onAction: (() -> Unit)? = null,
        onBack: () -> Unit = { activity.finish() },
    ): QuiTopBarHolder {
        val night = isNight(activity)
        val headerStyle = resolveHostHeaderStyle(activity, night)

        syncWindowStatusBar(activity, headerStyle.statusBarColor, headerStyle.useDarkIcons)

        val outer = FrameLayout(activity).apply {
            if (headerStyle.bgDrawable != null) {
                background = headerStyle.bgDrawable
            } else {
                setBackgroundColor(headerStyle.statusBarColor)
            }
        }
        applyStatusBarPadding(activity, outer)

        val navRow = FrameLayout(activity).apply {
            minimumHeight = dp(activity, 42)
            setPadding(dp(activity, 2), 0, dp(activity, 12), 0)
        }

        lateinit var holder: QuiTopBarHolder

        val backBox = FrameLayout(activity).apply {
            val iv = ImageView(activity).apply {
                setImageDrawable(
                    QuiChevronDrawable(
                        context = activity,
                        pointLeft = true,
                        strokeColor = headerStyle.fgColor,
                        widthDp = 9f,
                        heightDp = 16.5f,
                        strokeDp = 1.6f,
                    ),
                )
            }
            addView(
                iv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
            background = pressableBg(
                normalColor = Color.TRANSPARENT,
                pressedColor = if (headerStyle.useDarkIcons) 0x14000000 else 0x22FFFFFF,
                radiusPx = dp(activity, 19).toFloat(),
            )
            contentDescription = "返回"
            setOnClickListener { holder.onBackClick() }
        }
        navRow.addView(
            backBox,
            FrameLayout.LayoutParams(dp(activity, 38), dp(activity, 38), Gravity.START or Gravity.CENTER_VERTICAL),
        )

        val titleTv = TextView(activity).apply {
            text = initialTitle
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(headerStyle.fgColor)
            setPadding(dp(activity, 48), 0, dp(activity, 48), 0)
            isSingleLine = true
        }
        navRow.addView(
            titleTv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        val actionTv = TextView(activity).apply {
            text = actionText.orEmpty()
            textSize = 15f
            setTextColor(headerStyle.fgColor)
            setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 6), dp(activity, 4))
            visibility = if (actionText.isNullOrEmpty()) View.GONE else View.VISIBLE
            if (onAction != null) setOnClickListener { onAction() }
        }
        navRow.addView(
            actionTv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ),
        )

        outer.addView(navRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 42)))

        holder = QuiTopBarHolder(outer, titleTv, actionTv, onBack)
        return holder
    }

    private class HostHeaderStyle(
        val bgDrawable: Drawable?,
        val statusBarColor: Int,
        val fgColor: Int,
        val useDarkIcons: Boolean,
    )

    private fun resolveHostHeaderStyle(ctx: Context, night: Boolean): HostHeaderStyle {
        val fallbackBg = if (night) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt()
        val fallbackFg = if (night) 0xFFF0F0F2.toInt() else 0xFF1A1A1A.toInt()
        if (ctx.packageName != ConfigBridge.HOST_PACKAGE) {
            return HostHeaderStyle(null, fallbackBg, fallbackFg, !night)
        }
        return runCatching {
            val res = ctx.resources
            val bgId = res.getIdentifier("skin_header_bar_bg", "drawable", ConfigBridge.HOST_PACKAGE)
            if (bgId == 0) return@runCatching HostHeaderStyle(null, fallbackBg, fallbackFg, !night)
            val d = res.getDrawable(bgId, ctx.theme)?.mutate()
                ?: return@runCatching HostHeaderStyle(null, fallbackBg, fallbackFg, !night)
            val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(fallbackBg)
            d.setBounds(0, 0, 8, 8)
            d.draw(canvas)
            val sampled = bmp.getPixel(4, 4)
            bmp.recycle()
            val lum = (0.299 * Color.red(sampled) + 0.587 * Color.green(sampled) + 0.114 * Color.blue(sampled)) / 255.0
            val darkIcons = lum > 0.65
            val fg = if (darkIcons) 0xFF1A1A1A.toInt() else Color.WHITE
            HostHeaderStyle(d, sampled, fg, darkIcons)
        }.getOrElse {
            HostHeaderStyle(null, fallbackBg, fallbackFg, !night)
        }
    }

    private fun syncWindowStatusBar(activity: Activity, barColor: Int, darkIcons: Boolean) {
        runCatching {
            val w = activity.window ?: return
            @Suppress("DEPRECATION")
            w.statusBarColor = barColor
            if (Build.VERSION.SDK_INT >= 30) {
                w.insetsController?.setSystemBarsAppearance(
                    if (darkIcons) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                )
            } else if (Build.VERSION.SDK_INT >= 23) {
                @Suppress("DEPRECATION")
                val vis = w.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                w.decorView.systemUiVisibility = if (darkIcons) {
                    vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                } else {
                    vis and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
                }
            }
        }
    }

    private fun topOffsetInDecor(view: View, decor: View?): Int {
        var offset = 0
        var cur: View? = view
        while (cur != null && cur !== decor) {
            offset += cur.top
            cur = cur.parent as? View
        }
        return offset
    }

    fun applyStatusBarPadding(activity: Activity, topBar: View) {
        val decor = runCatching { activity.window?.decorView }.getOrNull()
        topBar.setPadding(topBar.paddingLeft, 0, topBar.paddingRight, topBar.paddingBottom)
        var unconsumedTopInset = 0

        fun syncTopPad() {
            val offset = topOffsetInDecor(topBar, decor)
            val needed = if (offset > 0) 0 else unconsumedTopInset
            if (topBar.paddingTop != needed) {
                topBar.setPadding(topBar.paddingLeft, needed, topBar.paddingRight, topBar.paddingBottom)
            }
        }

        topBar.setOnApplyWindowInsetsListener { _, insets ->
            @Suppress("DEPRECATION")
            val sysTop = insets.systemWindowInsetTop
            unconsumedTopInset = if (sysTop > 0) {
                sysTop
            } else if (Build.VERSION.SDK_INT >= 30 && decor?.fitsSystemWindows == false) {
                val raw = insets.getInsets(WindowInsets.Type.statusBars()).top
                if (topOffsetInDecor(topBar, decor) > 0) 0 else raw
            } else {
                0
            }
            syncTopPad()
            insets
        }

        topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val offset = topOffsetInDecor(topBar, decor)
            val needed = if (offset > 0) 0 else unconsumedTopInset
            if (topBar.paddingTop != needed) {
                topBar.post { syncTopPad() }
            }
        }
    }

    fun sectionHeader(ctx: Context, title: String): TextView = TextView(ctx).apply {
        text = title
        textSize = 13f
        setTextColor(color(ctx, R.color.text_secondary))
        setPadding(dp(ctx, 12), dp(ctx, 14), dp(ctx, 12), dp(ctx, 6))
    }

    fun quiGroupCard(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 10).toFloat()
            setColor(color(ctx, R.color.card))
        }
        outlineProvider = ViewOutlineProvider.BACKGROUND
        clipToOutline = true
    }

    fun groupCard(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 10).toFloat()
            setColor(color(ctx, R.color.card))
        }
    }

    fun quiIndentedDivider(ctx: Context, leftIndentDp: Int = 16): View = View(ctx).apply {
        val h = (0.6f * ctx.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h).apply {
            leftMargin = dp(ctx, leftIndentDp)
        }
        setBackgroundColor(color(ctx, R.color.divider))
    }

    fun rowPressedColor(ctx: Context): Int =
        if (isNight(ctx)) 0xFF28282C.toInt() else 0xFFECEEF2.toInt()

    fun pillSwitch(ctx: Context, checked: Boolean = false, onColor: Int = accentColor(ctx)): Switch {
        val offTrack = if (isNight(ctx)) 0xFF39393D.toInt() else 0xFFE3E5EB.toInt()
        val circlePx = dp(ctx, 20)
        val insetPx = dp(ctx, 2)
        val trackW = dp(ctx, 46)
        val trackH = dp(ctx, 24)

        fun thumb(): Drawable {
            val circle = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setSize(circlePx, circlePx)
            }
            return LayerDrawable(arrayOf(circle)).apply {
                setLayerInset(0, insetPx, insetPx, insetPx, insetPx)
            }
        }

        fun track(isOn: Boolean) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = (trackH / 2f)
            setColor(if (isOn) onColor else offTrack)
            setSize(trackW, trackH)
        }

        return Switch(ctx).apply {
            text = ""
            textOn = ""
            textOff = ""
            showText = false
            splitTrack = false
            thumbTextPadding = 0
            switchMinWidth = trackW
            minWidth = 0
            minimumWidth = 0
            thumbDrawable = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked), thumb())
                addState(intArrayOf(), thumb())
            }
            trackDrawable = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked), track(true))
                addState(intArrayOf(), track(false))
            }
            isChecked = checked
            refreshDrawableState()
        }
    }

    fun quiSwitchRow(
        ctx: Context,
        title: String,
        subtitle: String? = null,
        leftIcon: Drawable? = null,
        initial: Boolean = false,
        onToggle: ((Boolean) -> Unit)? = null,
    ): Pair<LinearLayout, Switch> {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 16), dp(ctx, 13))
            background = pressableBg(Color.TRANSPARENT, rowPressedColor(ctx), 0f)
        }
        if (leftIcon != null) {
            row.addView(
                ImageView(ctx).apply { setImageDrawable(leftIcon) },
                LinearLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20)).apply { rightMargin = dp(ctx, 12) },
            )
        }
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(ctx, 12), 0)
        }
        textCol.addView(TextView(ctx).apply {
            text = title
            textSize = 16f
            setTextColor(color(ctx, R.color.text_primary))
        })
        if (!subtitle.isNullOrEmpty()) {
            textCol.addView(TextView(ctx).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(color(ctx, R.color.text_secondary))
                setPadding(0, dp(ctx, 3), 0, 0)
            })
        }
        val sw = pillSwitch(ctx, initial)
        if (onToggle != null) {
            sw.setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        row.setOnClickListener { sw.isChecked = !sw.isChecked }
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        return row to sw
    }

    fun quiNavRow(
        ctx: Context,
        title: String,
        subtitle: String? = null,
        rightValue: String = "",
        danger: Boolean = false,
        showChevron: Boolean = true,
        valueBelowTitle: Boolean = false,
        onClick: () -> Unit,
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14))
            background = pressableBg(Color.TRANSPARENT, rowPressedColor(ctx), 0f)
            setOnClickListener { onClick() }
        }
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(ctx, 12), 0)
        }
        col.addView(TextView(ctx).apply {
            text = title
            textSize = 16f
            setTextColor(color(ctx, if (danger) R.color.danger else R.color.text_primary))
        })
        if (!subtitle.isNullOrEmpty()) {
            col.addView(TextView(ctx).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(color(ctx, R.color.text_secondary))
                setPadding(0, dp(ctx, 3), 0, 0)
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val valueTv = TextView(ctx).apply {
            text = rightValue
            textSize = if (valueBelowTitle) 12.5f else 14f
            setTextColor(color(ctx, R.color.text_secondary))
            setPadding(0, 0, dp(ctx, if (showChevron) 8 else 0), 0)
        }
        if (valueBelowTitle) {
            valueTv.setPadding(0, dp(ctx, 3), dp(ctx, 8), 0)
            col.addView(valueTv)
        } else {
            row.addView(valueTv)
        }

        if (showChevron) {
            val chevronColor = if (isNight(ctx)) 0xFF636368.toInt() else 0xFFC2C2C7.toInt()
            row.addView(ImageView(ctx).apply {
                setImageDrawable(QuiChevronDrawable(ctx, pointLeft = false, strokeColor = chevronColor))
            })
        }
        return row to valueTv
    }

    fun quiCheckGroupCard(
        ctx: Context,
        items: List<Pair<String, String?>>,
        initialIndex: Int,
        allowReselect: Boolean = false,
        onSelect: (Int) -> Unit,
    ): Pair<LinearLayout, (Int) -> Unit> {
        val card = quiGroupCard(ctx)
        val checkViews = ArrayList<ImageView>(items.size)
        var selected = initialIndex.coerceIn(-1, items.size - 1)

        fun applySelection(idx: Int) {
            selected = idx
            for (i in checkViews.indices) {
                checkViews[i].visibility = if (i == idx) View.VISIBLE else View.INVISIBLE
            }
        }

        val checkColor = accentColor(ctx)
        for (i in items.indices) {
            if (i > 0) card.addView(quiIndentedDivider(ctx))
            val (title, sub) = items[i]
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 16), dp(ctx, 13), dp(ctx, 16), dp(ctx, 13))
                background = pressableBg(Color.TRANSPARENT, rowPressedColor(ctx), 0f)
                setOnClickListener {
                    if (selected != i || allowReselect) {
                        applySelection(i)
                        onSelect(i)
                    }
                }
            }
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, dp(ctx, 12), 0)
            }
            col.addView(TextView(ctx).apply {
                text = title
                textSize = 16f
                setTextColor(color(ctx, R.color.text_primary))
            })
            if (!sub.isNullOrEmpty()) {
                col.addView(TextView(ctx).apply {
                    text = sub
                    textSize = 12.5f
                    setTextColor(color(ctx, R.color.text_secondary))
                    setPadding(0, dp(ctx, 3), 0, 0)
                })
            }
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val checkIv = ImageView(ctx).apply {
                setImageDrawable(QuiCheckmarkDrawable(ctx, checkColor))
            }
            checkViews.add(checkIv)
            row.addView(checkIv, LinearLayout.LayoutParams(dp(ctx, 18), dp(ctx, 18)))
            card.addView(row)
        }
        applySelection(selected)
        return card to ::applySelection
    }

    fun groupFooterNote(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 12.5f
        setTextColor(color(ctx, R.color.text_secondary))
        setPadding(dp(ctx, 12), dp(ctx, 6), dp(ctx, 12), dp(ctx, 4))
    }

    fun styledInput(
        ctx: Context,
        singleLine: Boolean = true,
        inputTypeFlags: Int = android.text.InputType.TYPE_CLASS_TEXT,
        hintText: String? = null,
    ): EditText = EditText(ctx).apply {
        textSize = 15f
        setTextColor(color(ctx, R.color.text_primary))
        setHintTextColor(color(ctx, R.color.text_secondary))
        if (hintText != null) hint = hintText
        if (singleLine) {
            isSingleLine = true
            inputType = inputTypeFlags
        } else {
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, 8).toFloat()
            setColor(color(ctx, R.color.surface_subtle))
        }
    }

    fun actionButton(
        ctx: Context,
        label: String,
        filled: Boolean = true,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val brand = accentColor(ctx)
        val brandWash = accentWashColor(ctx)
        val bgNormal = when {
            danger -> color(ctx, R.color.danger_wash)
            filled -> brand
            else -> brandWash
        }
        val fgColor = when {
            danger -> color(ctx, R.color.danger)
            filled -> foregroundOn(brand)
            else -> brand
        }
        return TextView(ctx).apply {
            text = label
            textSize = 15f
            if (filled) typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(fgColor)
            setPadding(dp(ctx, 14), dp(ctx, 11), dp(ctx, 14), dp(ctx, 11))
            background = pressableBg(
                normalColor = bgNormal,
                pressedColor = blendAlpha(bgNormal, 0.78f),
                radiusPx = dp(ctx, 8).toFloat(),
            )
            setOnClickListener { onClick() }
        }
    }

    fun roundedBg(fillColor: Int, radiusPx: Float, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            if (strokeColor != 0) setStroke(1, strokeColor)
        }

    fun pressableBg(
        normalColor: Int,
        pressedColor: Int,
        radiusPx: Float,
        strokeColor: Int = 0,
    ): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), roundedBg(pressedColor, radiusPx, strokeColor))
        addState(intArrayOf(), roundedBg(normalColor, radiusPx, strokeColor))
    }

    private fun blendAlpha(c: Int, factor: Float): Int {
        val a = ((Color.alpha(c) * factor).roundToInt()).coerceIn(0, 255)
        return Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))
    }
}
