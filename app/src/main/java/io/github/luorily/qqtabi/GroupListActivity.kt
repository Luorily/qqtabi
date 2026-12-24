/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.config.TabiConfig
import io.github.luorily.qqtabi.ui.SettingsUi

/**
 * 群聊白名单管理页（通过 [ActProxy] 在 QQ 进程内运行，QUI 风格）。
 * 白名单内的群聊在旅行模式下仍正常自动下载图片。
 */
class GroupListActivity : Activity() {

    private lateinit var current: TabiConfig
    private lateinit var listCard: LinearLayout
    private lateinit var emptyNote: TextView

    private fun dp(v: Int): Int = SettingsUi.dp(this, v)
    private fun col(resId: Int): Int = SettingsUi.color(this, resId)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Tabi)
        super.onCreate(savedInstanceState)
        val load = ConfigBridge.load(ConfigBridge.appFile(this))
        current = (load as? ConfigBridge.Load.Ok)?.cfg ?: TabiConfig.DEFAULT

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(col(R.color.bg))
        }
        val topBar = SettingsUi.buildQuiTopBar(
            activity = this,
            initialTitle = "群聊白名单",
            actionText = "添加",
            onAction = { showAddGroupDialog() },
        )
        root.addView(topBar.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(28))
        }
        val fullLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

        content.addView(SettingsUi.sectionHeader(this, "白名单群号（点击可移出）"), fullLp)
        listCard = SettingsUi.quiGroupCard(this)
        content.addView(listCard, fullLp)

        emptyNote = SettingsUi.groupFooterNote(this, "当前暂无白名单群聊。点击右上角「添加」或下方按钮输入群号。")
        content.addView(emptyNote, fullLp)

        content.addView(
            SettingsUi.actionButton(this, "添加白名单群号", filled = true) { showAddGroupDialog() },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) },
        )

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(content, fullLp)
        }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(root)
        renderList()
    }

    private fun renderList() {
        listCard.removeAllViews()
        val groups = current.whitelistGroups
        emptyNote.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
        listCard.visibility = if (groups.isEmpty()) View.GONE else View.VISIBLE

        groups.forEachIndexed { idx, groupId ->
            if (idx > 0) listCard.addView(SettingsUi.quiIndentedDivider(this))
            val (row, _) = SettingsUi.quiNavRow(
                ctx = this,
                title = groupId,
                rightValue = "移出",
                showChevron = false,
            ) {
                current = current.copy(whitelistGroups = current.whitelistGroups.filter { it != groupId })
                ConfigBridge.writeFromApp(this, current)
                renderList()
            }
            listCard.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun showAddGroupDialog() {
        val input = SettingsUi.styledInput(
            this,
            inputTypeFlags = InputType.TYPE_CLASS_TEXT,
            hintText = "输入群号或 peerUid（支持逗号/换行分隔多个）",
        )
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        AlertDialog.Builder(this)
            .setTitle("添加白名单群")
            .setView(box)
            .setPositiveButton("添加") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val added = raw.split(',', '，', '\n', ' ', ';', '；')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (added.isEmpty()) {
                    Toast.makeText(this, "请输入有效群号", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val merged = (current.whitelistGroups + added).distinct()
                current = current.copy(whitelistGroups = merged)
                ConfigBridge.writeFromApp(this, current)
                renderList()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
