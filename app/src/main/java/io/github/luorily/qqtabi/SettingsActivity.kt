/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package io.github.luorily.qqtabi

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import io.github.luorily.qqtabi.compress.TempCacheCleaner
import io.github.luorily.qqtabi.config.CompressMode
import io.github.luorily.qqtabi.config.CompressPreset
import io.github.luorily.qqtabi.config.ConfigBridge
import io.github.luorily.qqtabi.config.TabiConfig
import io.github.luorily.qqtabi.core.TabiCore
import io.github.luorily.qqtabi.media.DownloadProbe
import io.github.luorily.qqtabi.ui.QqTabiIconDrawable
import io.github.luorily.qqtabi.ui.SettingsUi
import java.util.Locale

/**
 * 仿 QQ 原生设置页（QUI）风格的分层轻旅设置界面，与姊妹模块 `qqkuchiguse` 保持完全一致的视觉与交互体验。
 */
class SettingsActivity : Activity() {

    private enum class SubPage(val title: String) {
        HOME("轻旅设置"),
        DOWNLOAD("群聊图片按需下载"),
        COMPRESS("低清压缩发送"),
        PROBE("富媒体下载探针"),
    }

    private lateinit var current: TabiConfig
    private lateinit var saved: TabiConfig
    private var isBindingUi = false
    private var resumedOnce = false

    private val saveHandler = Handler(Looper.getMainLooper())
    private val saveTask = Runnable { persistConfig() }

    private lateinit var topBar: SettingsUi.QuiTopBarHolder
    private lateinit var pageScroll: ScrollView
    private lateinit var pageContainer: LinearLayout
    private val screenViews = LinkedHashMap<SubPage, View>()
    private var activeScreen: SubPage = SubPage.HOME

    // Home widgets
    private lateinit var homeTravelSwitch: Switch
    private lateinit var homeStatsNote: TextView
    private lateinit var homeDownloadSummary: TextView
    private lateinit var homeCompressSummary: TextView
    private lateinit var homeProbeSummary: TextView
    private lateinit var homeCacheSummary: TextView

    // Download subpage widgets
    private lateinit var blockGroupSwitch: Switch
    private lateinit var applyC2cSwitch: Switch
    private lateinit var allowEmojiSwitch: Switch
    private lateinit var whitelistCountTv: TextView
    private lateinit var ticketTtlEdit: EditText

    // Compress subpage widgets
    private lateinit var injectPickerSwitch: Switch
    private lateinit var autoSelectTravelSwitch: Switch
    private lateinit var selectPresetCheck: (Int) -> Unit
    private lateinit var targetKbEdit: EditText
    private lateinit var maxEdgeEdit: EditText
    private lateinit var jpegQualityEdit: EditText
    private lateinit var skipGifSwitch: Switch
    private lateinit var bypassRecompressSwitch: Switch

    // Probe subpage widgets
    private lateinit var probeSwitch: Switch
    private lateinit var verboseLogSwitch: Switch
    private lateinit var probeLogView: TextView

    private fun dp(v: Int): Int = SettingsUi.dp(this, v)
    private fun col(resId: Int): Int = SettingsUi.color(this, resId)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Tabi)
        super.onCreate(savedInstanceState)
        title = getString(R.string.settings_title)
        val load = ConfigBridge.load(ConfigBridge.appFile(this))
        current = (load as? ConfigBridge.Load.Ok)?.cfg ?: TabiConfig.DEFAULT
        saved = current
        setContentView(buildRootView(load is ConfigBridge.Load.Unreadable))
    }

    override fun onResume() {
        super.onResume()
        if (!resumedOnce) {
            resumedOnce = true
            refreshHomeSummaries()
            return
        }
        val latest = ConfigBridge.load(ConfigBridge.appFile(this))
        if (latest is ConfigBridge.Load.Ok) {
            current = latest.cfg
            saved = latest.cfg
        }
        if (::whitelistCountTv.isInitialized) {
            whitelistCountTv.text = "${current.whitelistGroups.size} 个群"
        }
        refreshHomeSummaries()
    }

    override fun onPause() {
        super.onPause()
        collectTextInputs()
        persistConfig()
    }

    override fun onDestroy() {
        saveHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeScreen != SubPage.HOME) {
            navigateTo(SubPage.HOME)
            return
        }
        collectTextInputs()
        persistConfig()
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun buildRootView(unreadable: Boolean): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(col(R.color.bg))
        }
        topBar = SettingsUi.buildQuiTopBar(
            activity = this,
            initialTitle = SubPage.HOME.title,
            onBack = {
                if (activeScreen != SubPage.HOME) {
                    navigateTo(SubPage.HOME)
                } else {
                    collectTextInputs()
                    persistConfig()
                    finish()
                }
            },
        )
        root.addView(topBar.view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        pageContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(32))
        }

        if (unreadable) {
            val warn = SettingsUi.groupCard(this).apply {
                addView(TextView(this@SettingsActivity).apply {
                    setText(R.string.config_unreadable_title)
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(col(R.color.danger))
                })
                addView(
                    SettingsUi.groupFooterNote(this@SettingsActivity, getString(R.string.config_unreadable_hint)).apply {
                        setPadding(0, dp(4), 0, 0)
                    },
                )
            }
            pageContainer.addView(warn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }

        pageView(SubPage.HOME)

        pageScroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(pageContainer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        root.addView(pageScroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        return root
    }

    private fun pageView(page: SubPage): View = screenViews.getOrPut(page) {
        val v = when (page) {
            SubPage.HOME -> buildHomePage()
            SubPage.DOWNLOAD -> buildDownloadSubPage()
            SubPage.COMPRESS -> buildCompressSubPage()
            SubPage.PROBE -> buildProbeSubPage()
        }
        bindPage(page)
        pageContainer.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        v
    }

    private fun navigateTo(target: SubPage) {
        if (target == activeScreen) return
        collectTextInputs()
        persistConfig()
        screenViews.getValue(activeScreen).visibility = View.GONE
        activeScreen = target
        val targetView = pageView(target)
        targetView.visibility = View.VISIBLE
        bindPage(target)
        topBar.titleView.text = target.title
        if (target == SubPage.HOME) refreshHomeSummaries()
        pageScroll.scrollTo(0, 0)
    }

    // =========================================================================
    // Home Page
    // =========================================================================

    private fun buildHomePage(): View {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val fullLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

        // 分组 1：旅行模式总开关
        page.addView(SettingsUi.sectionHeader(this, "基础"), fullLp)
        val baseGroup = SettingsUi.quiGroupCard(this)
        val (travelRow, travelSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = getString(R.string.travel_mode_title),
            subtitle = getString(R.string.travel_mode_subtitle),
            leftIcon = QqTabiIconDrawable(this, 20),
            initial = current.travelModeEnabled,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(travelModeEnabled = checked)
            persistConfig()
            refreshHomeSummaries()
        }
        homeTravelSwitch = travelSw
        baseGroup.addView(travelRow, fullLp)
        page.addView(baseGroup, fullLp)

        homeStatsNote = SettingsUi.groupFooterNote(this, "")
        page.addView(homeStatsNote, fullLp)

        // 分组 2：省流策略
        page.addView(SettingsUi.sectionHeader(this, "省流策略"), fullLp)
        val strategyGroup = SettingsUi.quiGroupCard(this)

        val (dlRow, dlSummary) = SettingsUi.quiNavRow(
            ctx = this,
            title = SubPage.DOWNLOAD.title,
            subtitle = "开启旅行模式后不自动拉群图，点击图片时按需加载",
            valueBelowTitle = false,
        ) { navigateTo(SubPage.DOWNLOAD) }
        homeDownloadSummary = dlSummary
        strategyGroup.addView(dlRow, fullLp)
        strategyGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (cpRow, cpSummary) = SettingsUi.quiNavRow(
            ctx = this,
            title = SubPage.COMPRESS.title,
            subtitle = "选图「原图」旁新增「低清」按钮（单击切换、长按调参）",
            valueBelowTitle = false,
        ) { navigateTo(SubPage.COMPRESS) }
        homeCompressSummary = cpSummary
        strategyGroup.addView(cpRow, fullLp)
        page.addView(strategyGroup, fullLp)

        // 分组 3：工具与调试
        page.addView(SettingsUi.sectionHeader(this, "调试与工具"), fullLp)
        val toolGroup = SettingsUi.quiGroupCard(this)

        val (probeRow, probeSummary) = SettingsUi.quiNavRow(
            ctx = this,
            title = SubPage.PROBE.title,
            subtitle = "真机抓取 QQNT 富媒体下载字段，便于排查适配",
        ) { navigateTo(SubPage.PROBE) }
        homeProbeSummary = probeSummary
        toolGroup.addView(probeRow, fullLp)
        toolGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (cacheRow, cacheSummary) = SettingsUi.quiNavRow(
            ctx = this,
            title = getString(R.string.clear_cache_label),
            showChevron = false,
        ) {
            val n = TempCacheCleaner.clearAll(cacheDir)
            Toast.makeText(this, "已清理 $n 个临时压缩文件", Toast.LENGTH_SHORT).show()
            refreshHomeSummaries()
        }
        homeCacheSummary = cacheSummary
        toolGroup.addView(cacheRow, fullLp)
        toolGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (reloadRow, _) = SettingsUi.quiNavRow(
            ctx = this,
            title = getString(R.string.reload_config_label),
            showChevron = false,
        ) {
            current = ConfigBridge.reload(this)
            saved = current
            bindPage(SubPage.HOME)
            refreshHomeSummaries()
            Toast.makeText(this, "已从磁盘重载配置", Toast.LENGTH_SHORT).show()
        }
        toolGroup.addView(reloadRow, fullLp)
        toolGroup.addView(SettingsUi.quiIndentedDivider(this))

        val verName = "v" + BuildConfig.VERSION_NAME.ifEmpty { "0.1.0" }
        val (aboutRow, _) = SettingsUi.quiNavRow(
            ctx = this,
            title = getString(R.string.about_label),
            rightValue = verName,
        ) { showAboutDialog() }
        toolGroup.addView(aboutRow, fullLp)
        toolGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (resetRow, _) = SettingsUi.quiNavRow(
            ctx = this,
            title = getString(R.string.reset_config_label),
            danger = true,
            showChevron = false,
        ) { confirmResetConfig() }
        toolGroup.addView(resetRow, fullLp)
        page.addView(toolGroup, fullLp)

        return page
    }

    private fun refreshHomeSummaries() {
        if (!::homeStatsNote.isInitialized) return
        val stats = TabiCore.runtimeState.readStats()
        val savedMb = String.format(Locale.US, "%.2f", stats.savedBytes / (1024.0 * 1024.0))
        homeStatsNote.text = "本次运行统计：已低清压缩 ${stats.compressedImages} 张（约省 $savedMb MB）· 已拦截自动拉图 ${stats.blockedDownloads} 次"

        homeDownloadSummary.text = when {
            !current.blockGroupAutoDownload -> "已关闭"
            current.whitelistGroups.isEmpty() -> "群聊生效"
            else -> "已启用 · 白名单 ${current.whitelistGroups.size}"
        }
        val spec = current.compressSpec()
        homeCompressSummary.text = if (current.injectPickerButton) {
            "${spec.shortTag()} · ≤${spec.maxLongEdge}px"
        } else {
            "按钮已隐藏"
        }
        homeProbeSummary.text = if (current.enableDownloadProbe) "采集中" else "已关闭"
        val cacheKb = TempCacheCleaner.cacheSizeBytes(cacheDir) / 1024L
        homeCacheSummary.text = if (cacheKb < 1024) "$cacheKb KB" else String.format(Locale.US, "%.1f MB", cacheKb / 1024.0)
    }

    // =========================================================================
    // SubPage: 群聊图片按需下载
    // =========================================================================

    private fun buildDownloadSubPage(): View {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val fullLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

        page.addView(SettingsUi.sectionHeader(this, "拦截策略（需开启旅行模式）"), fullLp)
        val mainGroup = SettingsUi.quiGroupCard(this)

        val (blkRow, blkSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "阻止群聊图片自动下载",
            subtitle = "进入群聊或收到群图时不自动拉取，主动点击后再下载",
            initial = current.blockGroupAutoDownload,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(blockGroupAutoDownload = checked)
            persistConfig()
        }
        blockGroupSwitch = blkSw
        mainGroup.addView(blkRow, fullLp)
        mainGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (c2cRow, c2cSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "私聊图片同步生效",
            subtitle = "默认关闭，仅拦截活跃群聊，避免影响重要私聊体验",
            initial = current.applyDownloadBlockToC2c,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(applyDownloadBlockToC2c = checked)
            persistConfig()
        }
        applyC2cSwitch = c2cSw
        mainGroup.addView(c2cRow, fullLp)
        mainGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (emojiRow, emojiSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "放行表情包自动下载",
            subtitle = "尽量避免误拦群内收藏表情/贴纸（以真机字段为准）",
            initial = current.allowEmojiAutoDownload,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(allowEmojiAutoDownload = checked)
            persistConfig()
        }
        allowEmojiSwitch = emojiSw
        mainGroup.addView(emojiRow, fullLp)
        page.addView(mainGroup, fullLp)

        page.addView(SettingsUi.sectionHeader(this, "白名单与放行窗口"), fullLp)
        val wlGroup = SettingsUi.quiGroupCard(this)
        val (wlRow, wlRight) = SettingsUi.quiNavRow(
            ctx = this,
            title = "群聊白名单",
            subtitle = "白名单内的群在旅行模式下仍正常自动下载图片",
            rightValue = "${current.whitelistGroups.size} 个群",
        ) {
            persistConfig()
            ActProxy.launchGroupList(this)
        }
        whitelistCountTv = wlRight
        wlGroup.addView(wlRow, fullLp)
        page.addView(wlGroup, fullLp)

        val ttlCard = SettingsUi.groupCard(this).apply {
            addView(fieldTitle("手动点击放行有效期（秒，默认 60）"))
            ticketTtlEdit = SettingsUi.styledInput(
                this@SettingsActivity,
                inputTypeFlags = InputType.TYPE_CLASS_NUMBER,
                hintText = "10 ~ 600",
            )
            addView(ticketTtlEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        page.addView(ttlCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        attachDebouncedSave(ticketTtlEdit)

        page.addView(
            SettingsUi.groupFooterNote(
                this,
                "提示：QQ 9.x 各版本对富媒体下载的触发字段存在差异。若发现未拦截或点不开图，请前往「富媒体下载探针」开启采集并查看日志。",
            ),
            fullLp,
        )
        return page
    }

    // =========================================================================
    // SubPage: 低清压缩发送
    // =========================================================================

    private fun buildCompressSubPage(): View {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val fullLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

        page.addView(SettingsUi.sectionHeader(this, "选图界面注入"), fullLp)
        val uiGroup = SettingsUi.quiGroupCard(this)

        val (injectRow, injectSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "在「原图」旁显示「低清」按钮",
            subtitle = "与「原图」互斥联动，长按可弹出临时调参弹窗",
            initial = current.injectPickerButton,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(injectPickerButton = checked)
            persistConfig()
        }
        injectPickerSwitch = injectSw
        uiGroup.addView(injectRow, fullLp)
        uiGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (autoRow, autoSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "旅行模式下自动勾选「低清」",
            subtitle = "进入选图界面默认选中低清，仍可单次手动取消或改选原图",
            initial = current.autoSelectLowResInTravelMode,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(autoSelectLowResInTravelMode = checked)
            persistConfig()
        }
        autoSelectTravelSwitch = autoSw
        uiGroup.addView(autoRow, fullLp)
        page.addView(uiGroup, fullLp)

        page.addView(SettingsUi.sectionHeader(this, "压缩档位预设"), fullLp)
        val presetItems = CompressPreset.entries.map { it.label to it.subtitle }
        val (presetCard, applyPreset) = SettingsUi.quiCheckGroupCard(
            ctx = this,
            items = presetItems,
            initialIndex = current.matchingPresetIndex(),
        ) { idx ->
            if (isBindingUi) return@quiCheckGroupCard
            current = current.withPreset(CompressPreset.entries[idx])
            bindCompressFields()
            persistConfig()
        }
        selectPresetCheck = applyPreset
        page.addView(presetCard, fullLp)

        page.addView(SettingsUi.sectionHeader(this, "详细参数（实时生效）"), fullLp)
        val paramCard = SettingsUi.groupCard(this).apply {
            addView(fieldTitle("目标文件大小上限（KB，仅目标大小模式生效，15 ~ 2048）"))
            targetKbEdit = SettingsUi.styledInput(
                this@SettingsActivity,
                inputTypeFlags = InputType.TYPE_CLASS_NUMBER,
                hintText = "推荐 80 ~ 150",
            )
            addView(targetKbEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

            addView(fieldTitle("最大长边分辨率（像素，320 ~ 4096）").apply {
                setPadding(0, dp(12), 0, 0)
            })
            maxEdgeEdit = SettingsUi.styledInput(
                this@SettingsActivity,
                inputTypeFlags = InputType.TYPE_CLASS_NUMBER,
                hintText = "推荐 960 ~ 1600",
            )
            addView(maxEdgeEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })

            addView(fieldTitle("固定 JPEG 画质（%，仅固定压缩率模式生效，15 ~ 95）").apply {
                setPadding(0, dp(12), 0, 0)
            })
            jpegQualityEdit = SettingsUi.styledInput(
                this@SettingsActivity,
                inputTypeFlags = InputType.TYPE_CLASS_NUMBER,
                hintText = "推荐 50 ~ 75",
            )
            addView(jpegQualityEdit, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        page.addView(paramCard, fullLp)
        attachDebouncedSave(targetKbEdit)
        attachDebouncedSave(maxEdgeEdit)
        attachDebouncedSave(jpegQualityEdit)

        page.addView(SettingsUi.sectionHeader(this, "保护与画质选项"), fullLp)
        val advGroup = SettingsUi.quiGroupCard(this)

        val (gifRow, gifSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "自动跳过 GIF 与动图",
            subtitle = "检测 GIF / 动图 WebP / APNG 文件头，避免动图变静态",
            initial = current.skipGifAndAnimated,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(skipGifAndAnimated = checked)
            persistConfig()
        }
        skipGifSwitch = gifSw
        advGroup.addView(gifRow, fullLp)
        advGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (bypassRow, bypassSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "直传压缩图（避免 QQ 二次重压）",
            subtitle = "将重压缩后的小图标记为原图通道直传，精准命中目标 KB 且更清晰",
            initial = current.bypassQqRecompress,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(bypassQqRecompress = checked)
            persistConfig()
        }
        bypassRecompressSwitch = bypassSw
        advGroup.addView(bypassRow, fullLp)
        page.addView(advGroup, fullLp)

        return page
    }

    // =========================================================================
    // SubPage: 真机富媒体下载探针
    // =========================================================================

    private fun buildProbeSubPage(): View {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val fullLp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

        page.addView(SettingsUi.sectionHeader(this, "采集控制"), fullLp)
        val ctlGroup = SettingsUi.quiGroupCard(this)

        val (pRow, pSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "开启富媒体下载探针",
            subtitle = "将下载请求的 chatType / triggerType / downloadType / 调用栈写入日志",
            initial = current.enableDownloadProbe,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(enableDownloadProbe = checked)
            persistConfig()
        }
        probeSwitch = pSw
        ctlGroup.addView(pRow, fullLp)
        ctlGroup.addView(SettingsUi.quiIndentedDivider(this))

        val (vRow, vSw) = SettingsUi.quiSwitchRow(
            ctx = this,
            title = "详细 Logcat 日志",
            subtitle = "额外输出压缩跳过原因与拦截详情（Tag: QQTabi*）",
            initial = current.verboseLog,
        ) { checked ->
            if (isBindingUi) return@quiSwitchRow
            current = current.copy(verboseLog = checked)
            persistConfig()
        }
        verboseLogSwitch = vSw
        ctlGroup.addView(vRow, fullLp)
        page.addView(ctlGroup, fullLp)

        page.addView(SettingsUi.sectionHeader(this, "最近采集日志（支持复制反馈）"), fullLp)
        val logCard = SettingsUi.groupCard(this)
        probeLogView = TextView(this).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(col(R.color.text_secondary))
            setTextIsSelectable(true)
        }
        logCard.addView(probeLogView, fullLp)
        page.addView(logCard, fullLp)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        btnRow.addView(
            SettingsUi.actionButton(this, "刷新日志", filled = false) { refreshProbeLogView() },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
        )
        btnRow.addView(
            SettingsUi.actionButton(this, "复制全部", filled = true) {
                val content = DownloadProbe.readRecentLogs(this)
                if (content.isBlank()) {
                    Toast.makeText(this, "暂无探针日志", Toast.LENGTH_SHORT).show()
                } else {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("qqtabi_probe", content))
                    Toast.makeText(this, "已复制 ${content.length} 字符到剪贴板", Toast.LENGTH_SHORT).show()
                }
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = dp(8) },
        )
        btnRow.addView(
            SettingsUi.actionButton(this, "清空", filled = false, danger = true) {
                DownloadProbe.clearLogs(this)
                refreshProbeLogView()
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 0.7f),
        )
        page.addView(btnRow, fullLp)

        return page
    }

    private fun refreshProbeLogView() {
        if (!::probeLogView.isInitialized) return
        val text = DownloadProbe.readRecentLogs(this)
        probeLogView.text = if (text.isBlank()) {
            "暂无记录。开启上方探针开关后，回到 QQ 进一个群聊看几张图，再回来点「刷新日志」。"
        } else {
            text
        }
    }

    // =========================================================================
    // Binding & Persistence
    // =========================================================================

    private fun bindPage(page: SubPage) {
        isBindingUi = true
        try {
            when (page) {
                SubPage.HOME -> {
                    homeTravelSwitch.isChecked = current.travelModeEnabled
                    refreshHomeSummaries()
                }
                SubPage.DOWNLOAD -> {
                    blockGroupSwitch.isChecked = current.blockGroupAutoDownload
                    applyC2cSwitch.isChecked = current.applyDownloadBlockToC2c
                    allowEmojiSwitch.isChecked = current.allowEmojiAutoDownload
                    whitelistCountTv.text = "${current.whitelistGroups.size} 个群"
                    ticketTtlEdit.setText(current.ticketTtlSeconds.toString())
                }
                SubPage.COMPRESS -> {
                    injectPickerSwitch.isChecked = current.injectPickerButton
                    autoSelectTravelSwitch.isChecked = current.autoSelectLowResInTravelMode
                    selectPresetCheck(current.matchingPresetIndex())
                    bindCompressFields()
                    skipGifSwitch.isChecked = current.skipGifAndAnimated
                    bypassRecompressSwitch.isChecked = current.bypassQqRecompress
                }
                SubPage.PROBE -> {
                    probeSwitch.isChecked = current.enableDownloadProbe
                    verboseLogSwitch.isChecked = current.verboseLog
                    refreshProbeLogView()
                }
            }
        } finally {
            isBindingUi = false
        }
    }

    private fun bindCompressFields() {
        val wasBinding = isBindingUi
        isBindingUi = true
        try {
            targetKbEdit.setText(current.targetSizeKb.toString())
            maxEdgeEdit.setText(current.maxLongEdge.toString())
            jpegQualityEdit.setText(current.jpegQuality.toString())
        } finally {
            isBindingUi = wasBinding
        }
    }

    private fun collectTextInputs() {
        if (::ticketTtlEdit.isInitialized) {
            ticketTtlEdit.text?.toString()?.trim()?.toIntOrNull()?.let { v ->
                current = current.copy(ticketTtlSeconds = v.coerceIn(10, 600))
            }
        }
        if (::targetKbEdit.isInitialized) {
            targetKbEdit.text?.toString()?.trim()?.toIntOrNull()?.let { v ->
                current = current.copy(targetSizeKb = v.coerceIn(TabiConfig.MIN_TARGET_KB, TabiConfig.MAX_TARGET_KB))
            }
        }
        if (::maxEdgeEdit.isInitialized) {
            maxEdgeEdit.text?.toString()?.trim()?.toIntOrNull()?.let { v ->
                current = current.copy(maxLongEdge = v.coerceIn(TabiConfig.MIN_LONG_EDGE, TabiConfig.MAX_LONG_EDGE))
            }
        }
        if (::jpegQualityEdit.isInitialized) {
            jpegQualityEdit.text?.toString()?.trim()?.toIntOrNull()?.let { v ->
                current = current.copy(jpegQuality = v.coerceIn(TabiConfig.MIN_QUALITY, TabiConfig.MAX_QUALITY))
            }
        }
    }

    private fun attachDebouncedSave(edit: EditText) {
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isBindingUi) return
                saveHandler.removeCallbacks(saveTask)
                saveHandler.postDelayed({
                    collectTextInputs()
                    persistConfig()
                }, 400L)
            }
        })
    }

    private fun persistConfig(): Boolean {
        if (current == saved) return true
        val ok = ConfigBridge.writeFromApp(this, current)
        if (ok) saved = current
        return ok
    }

    private fun fieldTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13.5f
        setTextColor(col(R.color.text_secondary))
    }

    private fun showAboutDialog() {
        val sendState = when (TabiCore.sendHookInstalled) {
            true -> "已挂载"
            false -> "未命中"
            null -> "初始化中"
        }
        val msg = buildString {
            append("QQ 轻旅（qqtabi）\n")
            append("包名：io.github.luorily.qqtabi\n")
            append("版本：v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n")
            append("当前进程：${TabiCore.processName}\n")
            append("发图 Hook（sendMsg）：$sendState\n")
            append("富媒体下载 Hook：${TabiCore.richMediaHookCount} 个入口\n")
            append("\n定位：面向旅行/出差/弱网场景的 QQNT 省流辅助模块。")
        }
        AlertDialog.Builder(this)
            .setTitle("关于 QQ 轻旅")
            .setMessage(msg)
            .setPositiveButton("确定", null)
            .show()
    }

    private fun confirmResetConfig() {
        AlertDialog.Builder(this)
            .setTitle("恢复默认配置")
            .setMessage("确定要重置所有轻旅设置（含群聊白名单与自定义压缩参数）吗？")
            .setPositiveButton("恢复默认") { _, _ ->
                ConfigBridge.delete(this)
                current = TabiConfig.DEFAULT
                saved = current
                ConfigBridge.writeFromApp(this, current)
                bindPage(SubPage.HOME)
                Toast.makeText(this, "已恢复默认配置", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
