/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.ui.QqTabiIconDrawable
import io.github.luorily.qqtabi.ui.SettingsUi

/**
 * 桌面图标或 LSPosed「模块设置」入口打开时的引导页：与姊妹模块 `qqkuchiguse` 保持完全一致的 QUI 风格，
 * 提供跨进程一键唤起 QQ 内「轻旅设置」的防失联保底按钮。
 */
class DebugActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private fun dp(v: Int): Int = SettingsUi.dp(this, v)
    private fun col(resId: Int): Int = SettingsUi.color(this, resId)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Tabi)
        super.onCreate(savedInstanceState)
        title = getString(R.string.debug_title)

        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(col(R.color.bg))
        }
        screen.addView(
            SettingsUi.buildQuiTopBar(this, initialTitle = getString(R.string.debug_title)).view,
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(28))
        }
        val fullLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

        content.addView(SettingsUi.sectionHeader(this, "快捷入口（防失联保底）"), fullLp)
        val jumpCard = SettingsUi.groupCard(this)

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        headerRow.addView(
            ImageView(this).apply { setImageDrawable(QqTabiIconDrawable(this@DebugActivity, 24)) },
            LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(10) },
        )
        val headerCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        headerCol.addView(TextView(this).apply {
            text = "在 QQ 中打开轻旅设置"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(col(R.color.text_primary))
        })
        headerCol.addView(TextView(this).apply {
            text = "自动拉起 QQ 并在宿主进程中直接弹出「轻旅设置」页（前提：已在 LSPosed 启用模块并重启过 QQ）"
            textSize = 12.5f
            setTextColor(col(R.color.text_secondary))
            setPadding(0, dp(2), 0, 0)
        })
        headerRow.addView(headerCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        jumpCard.addView(headerRow, fullLp)

        jumpCard.addView(
            SettingsUi.actionButton(this, "立即跳转打开轻旅设置", filled = true) {
                launchSettingsInQq()
            },
            fullLp,
        )
        content.addView(jumpCard, fullLp)

        content.addView(SettingsUi.sectionHeader(this, "使用说明"), fullLp)
        val guideCard = SettingsUi.groupCard(this)
        guideCard.addView(TextView(this).apply {
            text = getString(R.string.debug_body)
            textSize = 14.5f
            setLineSpacing(dp(4).toFloat(), 1f)
            setTextColor(col(R.color.text_primary))
            setTextIsSelectable(true)
        })
        content.addView(guideCard, fullLp)

        content.addView(SettingsUi.sectionHeader(this, "环境信息"), fullLp)
        val envCard = SettingsUi.groupCard(this)
        envCard.addView(TextView(this).apply {
            text = buildString {
                append(getString(R.string.debug_version_line, "${versionName()} (${BuildConfig.VERSION_CODE})"))
                val qq = qqVersion()
                if (qq != null) {
                    append('\n')
                    append(getString(R.string.debug_qq_line, qq))
                }
            }
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            setTextColor(col(R.color.text_secondary))
        })
        content.addView(envCard, fullLp)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content, fullLp)
        }
        screen.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(screen)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun launchSettingsInQq() {
        val launch = packageManager.getLaunchIntentForPackage(ConfigBridge.HOST_PACKAGE)
        if (launch == null) {
            Toast.makeText(this, "未检测到已安装的 QQ（com.tencent.mobileqq）", Toast.LENGTH_LONG).show()
            return
        }
        try {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            launch.putExtra(ActProxy.EXTRA_OPEN_SETTINGS, true)
            startActivity(launch)

            for (delayMs in longArrayOf(320L, 750L)) {
                handler.postDelayed({
                    runCatching {
                        sendBroadcast(
                            Intent(ActProxy.ACTION_OPEN_SETTINGS)
                                .setPackage(ConfigBridge.HOST_PACKAGE)
                                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                        )
                    }
                }, delayMs)
            }
        } catch (t: Throwable) {
            Toast.makeText(this, "拉起 QQ 失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun versionName(): String = BuildConfig.VERSION_NAME.ifEmpty { "0.1.0" }

    private fun qqVersion(): String? = runCatching {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(ConfigBridge.HOST_PACKAGE, 0).versionName
    }.getOrNull()
}
