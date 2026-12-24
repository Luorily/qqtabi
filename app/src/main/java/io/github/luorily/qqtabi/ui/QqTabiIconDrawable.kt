/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 仿 QQ 原生设置页（QUI）单色圆角线稿风格的「轻旅设置」图标。
 *
 * 与 QQ 原生「通用」及姊妹模块「口癖设置」保持完全一致的视觉参数：
 *  - 默认固有尺寸 `20dp × 20dp`；
 *  - 线宽按 `24 × 24` 视口下 `1.85` 比例缩放，圆头圆角连接；
 *  - 日间 `#1A1A1A`、夜间 `#EBEBF0`，完整响应宿主 QUI 的 `ColorFilter` 着色；
 *  - 造型为轻盈的纸飞机 + 折痕轨迹，呼应「轻旅 / 省流出行」。
 */
class QqTabiIconDrawable(
    context: Context,
    sizeDp: Int = 20,
) : Drawable() {

    private val density = context.resources.displayMetrics.density
    private val intrinsicPx = (sizeDp * density).roundToInt().coerceAtLeast(16)

    private val defaultColor: Int = run {
        val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        if (isNight) 0xFFEBEBF0.toInt() else 0xFF1A1A1A.toInt()
    }

    private val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = defaultColor
    }

    private val detailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = defaultColor
    }

    private val planePath = Path()
    private val foldPath = Path()

    override fun getIntrinsicWidth(): Int = intrinsicPx
    override fun getIntrinsicHeight(): Int = intrinsicPx

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        val side = min(b.width(), b.height()).toFloat()
        val ox = b.left + (b.width() - side) * 0.5f
        val oy = b.top + (b.height() - side) * 0.5f
        fun sx(v: Float): Float = ox + v / 24f * side
        fun sy(v: Float): Float = oy + v / 24f * side

        val stroke = (side * (1.85f / 24f)).coerceAtLeast(1.5f)
        mainPaint.strokeWidth = stroke
        mainPaint.pathEffect = CornerPathEffect(side * (1.1f / 24f))
        detailPaint.strokeWidth = stroke * 0.92f

        // 纸飞机外轮廓（留白比例对齐 24x24 QUI 图标）
        planePath.reset()
        planePath.moveTo(sx(20.2f), sy(4.2f))
        planePath.lineTo(sx(3.6f), sy(10.8f))
        planePath.lineTo(sx(10.2f), sy(13.5f))
        planePath.lineTo(sx(13.8f), sy(20.0f))
        planePath.close()

        // 机身中线折痕 + 左下轻柔轨迹点缀
        foldPath.reset()
        foldPath.moveTo(sx(20.0f), sy(4.4f))
        foldPath.lineTo(sx(10.2f), sy(13.5f))
        foldPath.moveTo(sx(5.4f), sy(18.6f))
        foldPath.quadTo(sx(7.2f), sy(17.4f), sx(8.6f), sy(16.0f))

        canvas.drawPath(planePath, mainPaint)
        canvas.drawPath(foldPath, detailPaint)
    }

    override fun setAlpha(alpha: Int) {
        mainPaint.alpha = alpha
        detailPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        mainPaint.colorFilter = colorFilter
        detailPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
