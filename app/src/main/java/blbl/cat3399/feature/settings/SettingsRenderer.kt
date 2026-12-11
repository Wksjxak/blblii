package blbl.cat3399.feature.settings

import android.os.Build
import android.view.KeyEvent
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import blbl.cat3399.BuildConfig
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.prefs.AppPrefs
import blbl.cat3399.core.ui.FocusTreeUtils
import blbl.cat3399.core.ui.requestFocusAdapterPositionReliable
import blbl.cat3399.databinding.ActivitySettingsBinding
import blbl.cat3399.feature.dynamic.PinyinSearch
import blbl.cat3399.feature.player.AudioBalanceLevel
import blbl.cat3399.feature.player.PlaybackSettingChoices
import blbl.cat3399.feature.player.engine.IjkPlayerPlugin

class SettingsRenderer(
    private val activity: SettingsActivity,
    private val binding: ActivitySettingsBinding,
    private val state: SettingsState,
    private val sections: List<String>,
    private val leftAdapter: SettingsLeftAdapter,
    private val rightAdapter: SettingsEntryAdapter,
    private val onSectionShown: (String) -> Unit,
) {
    private var focusListener: android.view.ViewTreeObserver.OnGlobalFocusChangeListener? = null
    private val deviceCodecSupportValue: String by lazy { SettingsText.hardDecoderSupportText() }
    private var searchQuery: String? = null

    fun installFocusListener() {
        if (focusListener != null) return
        focusListener =
            android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
                if (newFocus == null) return@OnGlobalFocusChangeListener
                when {
                    newFocus == binding.btnBack -> {
                        state.focusRequestToken++
                        state.pendingRestoreRightId = null
                        state.pendingRestoreBack = false
                    }

                    FocusTreeUtils.isDescendantOf(newFocus, binding.recyclerLeft) -> {
                        state.focusRequestToken++
                        state.pendingRestoreRightId = null
                        val holder = binding.recyclerLeft.findContainingViewHolder(newFocus) ?: return@OnGlobalFocusChangeListener
                        val pos =
                            holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }
                                ?: return@OnGlobalFocusChangeListener
                        state.lastFocusedLeftIndex = pos
                        if (state.pendingRestoreLeftIndex == pos) state.pendingRestoreLeftIndex = null
                    }

                    FocusTreeUtils.isDescendantOf(newFocus, binding.recyclerRight) -> {
                        val itemView = binding.recyclerRight.findContainingItemView(newFocus) ?: newFocus
                        val id = itemView.tag as? SettingId
                        if (id != null && rightAdapter.indexOfId(id) != RecyclerView.NO_POSITION) {
                            state.focusRequestToken++
                            state.rememberFocusedRightId(id)
                            state.pendingRestoreRightId = null
                        }
                    }
                }
            }.also { binding.root.viewTreeObserver.addOnGlobalFocusChangeListener(it) }
    }

    fun uninstallFocusListener() {
        focusListener?.let { binding.root.viewTreeObserver.removeOnGlobalFocusChangeListener(it) }
        focusListener = null
    }

    fun showSection(index: Int, keepScroll: Boolean = index == state.currentSectionIndex, focusId: SettingId? = null) {
        state.focusRequestToken++
        val lm = binding.recyclerRight.layoutManager as? LinearLayoutManager
        val scrollAnchor =
            if (keepScroll && lm != null) {
                val firstVisible = lm.findFirstVisibleItemPosition()
                if (firstVisible != RecyclerView.NO_POSITION) {
                    val anchorView = lm.findViewByPosition(firstVisible) ?: binding.recyclerRight.getChildAt(0)
                    if (anchorView != null) {
                        val anchorPos =
                            binding.recyclerRight.getChildAdapterPosition(anchorView).takeIf { it != RecyclerView.NO_POSITION }
                                ?: firstVisible
                        val anchorOffset = lm.getDecoratedTop(anchorView) - binding.recyclerRight.paddingTop
                        anchorPos to anchorOffset
                    } else {
                        null
                    }
                } else {
                    null
                }
            } else {
                null
            }

        state.currentSectionIndex = index
        if (index in 0 until leftAdapter.itemCount) {
            state.lastFocusedLeftIndex = index
            leftAdapter.setSelected(index)
        }
        val sectionName = sections.getOrNull(index)
        searchQuery = null
        binding.tvTitle.text = "设置"
        val entries = buildEntriesForSection(sectionName).map { it.copy(sectionIndex = index) }
        rightAdapter.submit(entries)
        onSectionShown(sectionName.orEmpty())

        state.pendingRestoreRightId = focusId
        val token = ++state.sectionRenderToken
        binding.recyclerRight.post {
            if (token != state.sectionRenderToken) return@post
            if (keepScroll && lm != null) {
                scrollAnchor?.let { (position, offset) ->
                    lm.scrollToPositionWithOffset(position, offset)
                }
            }
            restorePendingFocus()
        }
    }

    fun refreshSection(focusId: SettingId? = null) {
        showSection(state.currentSectionIndex, focusId = focusId)
    }

    fun isSearching(): Boolean = searchQuery != null

    fun exitSearch() {
        if (searchQuery == null) return
        showSection(state.currentSectionIndex.coerceAtLeast(0))
    }

    /** 在全部设置分组里按标题/说明/当前值搜索；返回命中条数，0 表示没有结果。 */
    fun showSearchResults(rawQuery: String): Int {
        val query = rawQuery.trim()
        if (query.isBlank()) return 0
        val tokens = query.split(Regex("\\s+")).filter { it.isNotBlank() }
        // 单关键词支持拼音/首字母，和动态页搜 UP 主一致；多关键词退回逐词包含。
        val pinyinMatcher = if (query.none { it.isWhitespace() }) PinyinSearch.matcher(query) else null
        val results = ArrayList<SettingEntry>()
        sections.forEachIndexed { index, section ->
            for (entry in buildEntriesForSection(section)) {
                val haystack = buildString {
                    append(entry.title)
                    entry.desc?.let { append(' ').append(it) }
                    append(' ').append(entry.value)
                }
                val hit = pinyinMatcher?.invoke(entry.title) == true || tokens.all { haystack.contains(it, ignoreCase = true) }
                if (hit) {
                    results.add(
                        entry.copy(
                            sectionIndex = index,
                            // 搜索结果混了所有分组，条目上标出所属分组，避免同名/相近项分不清。
                            desc =
                                listOfNotNull(section, entry.desc?.takeIf { it.isNotBlank() })
                                    .joinToString(" · "),
                            // 搜索结果只用来跳转，置灰项也应能点进去（点进去后再看为什么不可改）。
                            enabled = true,
                        ),
                    )
                }
            }
        }
        searchQuery = query
        state.focusRequestToken++
        binding.tvTitle.text = "搜索：$query"
        if (results.isEmpty()) {
            state.pendingRestoreRightId = null
            rightAdapter.submit(emptyList())
            return 0
        }
        rightAdapter.submit(results)
        state.pendingRestoreRightId = results.first().id
        binding.recyclerRight.post { restorePendingFocus() }
        return results.size
    }

    fun refreshAboutSectionKeepPosition() {
        if (sections.getOrNull(state.currentSectionIndex) != "关于应用") return
        showSection(
            state.currentSectionIndex,
            keepScroll = true,
            focusId = state.lastFocusedRightIdForCurrentSection(),
        )
    }

    private fun updateCheckValue(): String =
        when (val st = state.testUpdateCheckState) {
            TestUpdateCheckState.Idle -> "点击检查"
            TestUpdateCheckState.Checking -> "检查中…"
            is TestUpdateCheckState.Latest -> "已是最新 ${st.latestVersion}"
            is TestUpdateCheckState.UpdateAvailable -> "发现新版本 ${st.update.versionName}"
            is TestUpdateCheckState.Error -> "检查失败"
        }

    fun ensureInitialFocus() {
        if (activity.currentFocus != null) return
        if (restorePendingFocus()) return
        focusLeftAt(state.lastFocusedLeftIndex.coerceAtLeast(0))
    }

    fun restorePendingFocus(): Boolean {
        if (state.pendingRestoreBack) {
            state.pendingRestoreBack = false
            binding.btnBack.requestFocus()
            return true
        }

        state.pendingRestoreRightId?.let { pendingRightId ->
            if (focusRightById(pendingRightId)) return true
            state.pendingRestoreRightId = null
        }

        val currentFocus = activity.currentFocus
        if (currentFocus?.isAttachedToWindow == true) {
            when {
                currentFocus == binding.btnBack -> return true
                currentFocus == binding.btnSearch -> return true
                FocusTreeUtils.isDescendantOf(currentFocus, binding.recyclerLeft) -> return true
                FocusTreeUtils.isDescendantOf(currentFocus, binding.recyclerRight) -> return true
            }
        }

        val rightId = state.lastFocusedRightIdForCurrentSection()
        if (rightId != null) {
            if (focusRightById(rightId)) return true
        }

        val leftIndex = state.pendingRestoreLeftIndex ?: state.lastFocusedLeftIndex
        if (focusLeftAt(leftIndex)) {
            return true
        }

        binding.btnBack.requestFocus()
        return true
    }

    fun focusActiveSectionTab(): Boolean {
        val count = leftAdapter.itemCount
        if (count <= 0) return false
        val safeIndex =
            state.currentSectionIndex.takeIf { it in 0 until count }
                ?: state.lastFocusedLeftIndex.takeIf { it in 0 until count }
                ?: 0
        return focusLeftAt(safeIndex)
    }

    fun focusLastSectionTab(): Boolean {
        val count = leftAdapter.itemCount
        if (count <= 0) return false
        val safeIndex =
            state.lastFocusedLeftIndex.takeIf { it in 0 until count }
                ?: state.currentSectionIndex.takeIf { it in 0 until count }
                ?: 0
        return focusLeftAt(safeIndex)
    }

    fun focusActiveSectionContent(): Boolean {
        if (state.currentSectionIndex !in 0 until leftAdapter.itemCount) return false
        if (rightAdapter.itemCount <= 0) return false

        val rememberedId = state.lastFocusedRightIdForCurrentSection()
        val targetPosition =
            rememberedId
                ?.let(rightAdapter::indexOfId)
                ?.takeIf { it != RecyclerView.NO_POSITION }
                ?: 0
        val targetId = rightAdapter.idAt(targetPosition) ?: return false
        state.pendingRestoreRightId = targetId
        return focusRightById(targetId)
    }

    fun isNavKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_TAB,
            -> true

            else -> false
        }
    }

    private fun buildEntriesForSection(sectionName: String?): List<SettingEntry> {
        val prefs = BiliClient.prefs
        return when (sectionName) {
            "通用设置" ->
                listOf(
                    SettingEntry(SettingId.ImageQuality, "图片质量", prefs.imageQuality, null),
                    SettingEntry(SettingId.ThemePreset, "主题", SettingsText.themePresetText(prefs.themePreset), null),
                    SettingEntry(SettingId.ApiSource, "接口类别", SettingsText.apiSourceText(prefs.apiSource), null),
                    SettingEntry(SettingId.UserAgent, "User-Agent", prefs.userAgent.take(60), null),
                    SettingEntry(SettingId.Ipv4OnlyEnabled, "是否只允许使用IPV4", if (prefs.ipv4OnlyEnabled) "开" else "关", null),
                    SettingEntry(SettingId.GaiaVgate, "风控验证", gaiaVgateStatusText(), "播放被拦截后可在此手动完成人机验证"),
                    SettingEntry(SettingId.ClearCache, "清理缓存", cacheSizeText(), null),
                    SettingEntry(SettingId.ConfigTransfer, "导出/入配置", "打开", null),
                    SettingEntry(SettingId.ClearLogin, "清除登录", loginStatusText(), null),
                )

            "页面设置" ->
                listOf(
                    SettingEntry(SettingId.StartupPage, "启动默认页", SettingsText.startupPageText(activity, prefs.startupPage), null),
                    SettingEntry(
                        SettingId.ResumeOnLaunchEnabled,
                        "启动时提示继续上次观看",
                        if (prefs.resumeOnLaunchEnabled) "开" else "关",
                        "打开 App 时弹窗提示接着看上次的视频",
                    ),
                    SettingEntry(
                        SettingId.ResumeOnLaunchAutoDismiss,
                        "提示自动消失",
                        if (prefs.resumeOnLaunchAutoDismiss) "3 秒后自动关闭" else "需手动取消",
                        "仅在上面开关开启时生效",
                    ),
                    SettingEntry(SettingId.GridSpanCount, "每行卡片数量", SettingsText.gridSpanText(prefs.gridSpanCount), null),
                    SettingEntry(
                        SettingId.DynamicGridSpanCount,
                        "动态页每行卡片数量",
                        SettingsText.gridSpanText(prefs.dynamicGridSpanCount),
                        null,
                    ),
                    SettingEntry(SettingId.PgcGridSpanCount, "番剧/电视剧每行卡片数量", SettingsText.gridSpanText(prefs.pgcGridSpanCount), null),
                    SettingEntry(
                        SettingId.RecommendFollowAccount,
                        "默认推荐跟随账号",
                        if (prefs.recommendFollowAccount) "开" else "关",
                        "开=按账号兴趣个性化推荐；关=未登录默认推荐",
                    ),
                    SettingEntry(
                        SettingId.PopularFollowAccount,
                        "热门推荐跟随账号",
                        if (prefs.popularFollowAccount) "开" else "关",
                        "热门榜也会按账号个性化；关=未登录默认热门",
                    ),
                    SettingEntry(SettingId.UiScaleFactor, "界面大小", SettingsText.uiScaleFactorText(prefs.uiScaleFactor), null),
                    SettingEntry(
                        SettingId.UiFontScale,
                        "界面字体",
                        SettingsText.uiFontScaleText(prefs.uiFontScale),
                        "独立于界面放大；当前上限 ${SettingsText.uiFontScaleText(PlaybackSettingChoices.uiFontScalesFor(prefs.uiScaleFactor).last())}",
                    ),
                    SettingEntry(SettingId.FullscreenEnabled, "以全屏模式运行", if (prefs.fullscreenEnabled) "开" else "关", null),
                    SettingEntry(SettingId.AvoidDisplayCutout, "避开挖孔/圆角区域", if (prefs.avoidDisplayCutout) "开" else "关", null),
                    SettingEntry(SettingId.TabSwitchFollowsFocus, "tab跟随焦点切换", if (prefs.tabSwitchFollowsFocus) "开" else "关", null),
                    SettingEntry(
                        SettingId.MainAutoHideSidebarOnEnterContent,
                        "进入内容区后关闭侧边栏",
                        if (prefs.mainAutoHideSidebarOnEnterContent) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.MainBackFocusScheme,
                        "返回键焦点策略",
                        SettingsText.mainBackFocusSchemeText(prefs.mainBackFocusScheme),
                        null,
                    ),
                    SettingEntry(
                        SettingId.VideoCardLongPressAction,
                        "长按视频卡片",
                        SettingsText.videoCardLongPressActionText(prefs.videoCardLongPressAction),
                        null,
                    ),
                    SettingEntry(
                        SettingId.StoryCardTextSize,
                        "短视频卡片字号",
                        SettingsText.storyCardTextSizeText(prefs.storyCardTextSize),
                        "作用于首页短视频卡片的标题、UP 主名、数据行、时长和点赞数",
                    ),
                    SettingEntry(SettingId.CustomPageEnabled, "自定义页", if (prefs.customPageConfig.enabled) "开" else "关", null),
                    SettingEntry(
                        SettingId.CustomPageContent,
                        "自定义页内容",
                        SettingsText.customPageContentText(prefs.customPageConfig),
                        null,
                    ),
                    SettingEntry(
                        SettingId.DynamicFollowingRecentUpdateDotEnabled,
                        "动态页小红点",
                        if (prefs.dynamicFollowingRecentUpdateDotEnabled) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.FollowingListOrder,
                        "关注列表排序",
                        SettingsText.followingListOrderText(prefs.followingListOrder),
                        null,
                    ),
                    SettingEntry(
                        SettingId.MainHomeVisibleTabs,
                        "主页显示页面",
                        SettingsText.mainHomeVisibleTabsText(activity, prefs.mainHomeVisibleTabs),
                        null,
                    ),
                    SettingEntry(
                        SettingId.MainCategoryVisibleTabs,
                        "分类页显示页面",
                        SettingsText.mainCategoryVisibleTabsText(prefs.mainCategoryVisibleTabs),
                        null,
                    ),
                    SettingEntry(
                        SettingId.MainLiveVisibleTabs,
                        "直播页显示页面",
                        SettingsText.mainLiveVisibleTabsText(prefs.mainLiveVisibleTabs),
                        null,
                    ),
                    SettingEntry(
                        SettingId.MainMyVisibleTabs,
                        "我的页显示页面",
                        SettingsText.mainMyVisibleTabsText(activity, prefs.mainMyVisibleTabs),
                        null,
                    ),
                )

            "播放设置" ->
                listOf(
                    SettingEntry(SettingId.PlayerPreferredQn, "默认画质", SettingsText.qnText(prefs.playerPreferredQn), null),
                    SettingEntry(
                        SettingId.PlayerPreferredQnPortrait,
                        "默认画质（竖屏）",
                        SettingsText.qnText(prefs.playerPreferredQnPortrait),
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerPreferredQnPgc,
                        "PGC 默认画质",
                        SettingsText.qnText(prefs.playerPreferredQnPgc),
                        null,
                    ),
                    SettingEntry(SettingId.PlayerPreferredAudioId, "默认音轨", SettingsText.audioText(prefs.playerPreferredAudioId), null),
                    SettingEntry(
                        SettingId.PlayerSeamlessQualitySwitchEnabled,
                        "无缝切换清晰度",
                        if (prefs.playerSeamlessQualitySwitchEnabled) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerLowDataQualityEnabled,
                        "移动数据降清晰度",
                        if (prefs.playerLowDataQualityEnabled) "开" else "关",
                        "用手机流量时自动降到720P，Wi-Fi保持设置",
                    ),
                    SettingEntry(SettingId.PlayerSpeed, "默认播放速度", String.format(java.util.Locale.US, "%.2fx", prefs.playerSpeed), "档位随下方播放速度模式"),
                    SettingEntry(
                        SettingId.PlaybackSpeedMode,
                        "播放速度模式",
                        SettingsText.playbackSpeedModeText(prefs.playbackSpeedMode),
                        "细致=0.01 步进；简单=0.25 步进",
                    ),
                    SettingEntry(SettingId.PlayerSeekSensitivity, "进度手势灵敏度", String.format(java.util.Locale.US, "%.1fx", prefs.playerSeekSensitivity), "触摸拖动时越大越灵敏"),
                    SettingEntry(
                        SettingId.PlayerShortSeekStepSeconds,
                        "点按快进秒数",
                        SettingsText.seekStepSecondsText(prefs.playerShortSeekStepSeconds),
                        null,
                    ),
                    SettingEntry(SettingId.PlayerHoldSeekMode, "长按快进方式", SettingsText.holdSeekModeText(prefs.playerHoldSeekMode), null),
                    SettingEntry(
                        SettingId.PlayerHoldSeekSpeed,
                        "长按倍速档位",
                        String.format(java.util.Locale.US, "%.2fx", prefs.playerHoldSeekSpeed),
                        // 倍率只在「倍速」方式下参与计算，拖动/固定步进用的是下面的时长与步长
                        if (prefs.playerHoldSeekMode == AppPrefs.PLAYER_HOLD_SEEK_MODE_SPEED) {
                            "仅在「倍速」方式生效"
                        } else {
                            "当前方式是「${SettingsText.holdSeekModeText(prefs.playerHoldSeekMode)}」，此项不生效"
                        },
                    ),
                    SettingEntry(
                        SettingId.PlayerHoldSeekSpeedMode,
                        "长按倍速档位模式",
                        if (prefs.playerHoldSeekSpeedMode == AppPrefs.PLAYER_HOLD_SEEK_SPEED_MODE_FINE) {
                            "细致（0.1 步进）"
                        } else {
                            "简单（0.5 步进）"
                        },
                        if (prefs.playerHoldSeekMode == AppPrefs.PLAYER_HOLD_SEEK_MODE_SPEED) {
                            "仅在「倍速」方式生效"
                        } else {
                            "当前方式是「${SettingsText.holdSeekModeText(prefs.playerHoldSeekMode)}」，此项不生效"
                        },
                    ),
                    SettingEntry(
                        SettingId.PlayerProgressDisplayMode,
                        "进度条显示样式",
                        if (prefs.progressDisplayMode == AppPrefs.PROGRESS_DISPLAY_MODE_PERCENT) "百分比" else "时间",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerProgressPercentDecimals,
                        "百分比小数位",
                        "${prefs.progressPercentDecimals} 位",
                        "仅百分比样式下生效",
                    ),
                    SettingEntry(
                        SettingId.PlayerHoldScrubTraverseSeconds,
                        "拖完整个视频所需时间",
                        SettingsText.seekStepSecondsText(prefs.playerHoldScrubTraverseSeconds),
                        if (prefs.playerHoldSeekMode == AppPrefs.PLAYER_HOLD_SEEK_MODE_SCRUB) {
                            "仅「拖动」方式生效"
                        } else {
                            "当前方式是「${SettingsText.holdSeekModeText(prefs.playerHoldSeekMode)}」，此项不生效"
                        },
                    ),
                    SettingEntry(
                        SettingId.PlayerHoldScrubFixedStepSeconds,
                        "固定时间拖动进度条间隔",
                        SettingsText.seekStepSecondsText(prefs.playerHoldScrubFixedStepSeconds),
                        if (prefs.playerHoldSeekMode == AppPrefs.PLAYER_HOLD_SEEK_MODE_SCRUB_FIXED_TIME) {
                            "仅「固定步进」方式生效"
                        } else {
                            "当前方式是「${SettingsText.holdSeekModeText(prefs.playerHoldSeekMode)}」，此项不生效"
                        },
                    ),
                    SettingEntry(SettingId.PlayerAutoResumeEnabled, "自动跳到上次播放位置", if (prefs.playerAutoResumeEnabled) "开" else "关", null),
                    SettingEntry(
                        SettingId.PlayerAutoSkipSegmentsEnabled,
                        "自动跳过片段（空降助手）",
                        if (prefs.playerAutoSkipSegmentsEnabled) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerAutoSkipDelaySeconds,
                        "跳过倒计时",
                        "${prefs.playerAutoSkipDelaySeconds} 秒",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerAutoSkipSegmentCategories,
                        "自动跳过片段类型",
                        SettingsText.playerAutoSkipSegmentCategoriesText(prefs.playerAutoSkipSegmentCategories),
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerAutoSkipServerBaseUrl,
                        "空降助手服务器地址",
                        prefs.playerAutoSkipServerBaseUrl,
                        null,
                    ),
                    SettingEntry(SettingId.PlayerOpenDetailBeforePlay, "播放前打开详情页", if (prefs.playerOpenDetailBeforePlay) "开" else "关", null),
                    SettingEntry(
                        SettingId.UpDynamicShowVideo,
                        "动态栏显示视频类动态",
                        if (prefs.upDynamicShowVideo) "开" else "关",
                        "视频类动态总开关；关闭后归档/合集/附加分享等所有视频卡片都不显示，只留图文动态",
                    ),
                    SettingEntry(
                        SettingId.UpDynamicHideArchiveVideo,
                        "动态栏隐藏本人投稿视频",
                        when {
                            !prefs.upDynamicShowVideo -> "不可改"
                            prefs.upDynamicHideArchiveVideo -> "开"
                            else -> "关"
                        },
                        if (!prefs.upDynamicShowVideo) {
                            "需先开启「动态栏显示视频类动态」"
                        } else {
                            "仅隐藏与投稿 Tab 重复的本人投稿视频；动态视频、合集、附加分享、转发他人视频不受影响"
                        },
                        enabled = prefs.upDynamicShowVideo,
                    ),
                    SettingEntry(
                        SettingId.UpDynamicHideDynamicVideo,
                        "动态栏隐藏动态视频",
                        when {
                            !prefs.upDynamicShowVideo -> "不可改"
                            prefs.upDynamicHideDynamicVideo -> "开"
                            else -> "关"
                        },
                        if (!prefs.upDynamicShowVideo) {
                            "需先开启「动态栏显示视频类动态」"
                        } else {
                            "仅隐藏本人动态视频（发布了动态视频）；投稿视频、合集、附加分享、转发他人视频不受影响"
                        },
                        enabled = prefs.upDynamicShowVideo,
                    ),
                    SettingEntry(SettingId.DynamicDetailTextSize, "动态详情字号", prefs.dynamicDetailTextSize.toInt().toString() + "sp", null),
                    SettingEntry(
                        SettingId.DynamicCommentTextSize,
                        "动态评论字号",
                        prefs.dynamicCommentTextSizeSp.toInt().toString() + "sp",
                        "只作用于动态评论区，不影响视频评论区字号",
                    ),
                    SettingEntry(
                        SettingId.DynamicDetailFocusGroup,
                        "正文焦点分块段数",
                        "${prefs.dynamicDetailFocusGroup} 段 / 块",
                        "TV 遥控器上下键每跳一个焦点块；1 段即逐段聚焦",
                    ),
                    SettingEntry(SettingId.PlayerPlaybackMode, "播放模式", SettingsText.playbackModeText(prefs.playerPlaybackMode), null),
                    SettingEntry(SettingId.SubtitlePreferredLang, "字幕语言", SettingsText.subtitleLangText(prefs.subtitlePreferredLang), null),
                    SettingEntry(SettingId.SubtitleTextSizeSp, "字幕字体大小", prefs.subtitleTextSizeSp.toInt().toString(), null),
                    SettingEntry(
                        SettingId.SubtitleBottomPaddingFraction,
                        "字幕底部间距",
                        SettingsText.subtitleBottomPaddingText(prefs.subtitleBottomPaddingFraction),
                        null,
                    ),
                    SettingEntry(
                        SettingId.SubtitleBackgroundOpacity,
                        "字幕背景透明度",
                        SettingsText.subtitleBackgroundOpacityText(prefs.subtitleBackgroundOpacity),
                        null,
                    ),
                    SettingEntry(SettingId.SubtitleEnabledDefault, "默认开启字幕", if (prefs.subtitleEnabledDefault) "开" else "关", null),
                    SettingEntry(SettingId.PlayerPreferredCodec, "视频编码", prefs.playerPreferredCodec, null),
                    SettingEntry(SettingId.PlayerOsdButtons, "OSD按钮显示", SettingsText.playerOsdButtonsText(prefs.playerOsdButtons), null),
                    SettingEntry(SettingId.PlayerUpQuickCardEnabled, "UP关注卡片", if (prefs.playerUpQuickCardEnabled) "开" else "关", null),
                    SettingEntry(SettingId.PlayerDoubleBackToExit, "按两次退出键才退出播放器", if (prefs.playerDoubleBackToExit) "开" else "关", null),
                    SettingEntry(
                        SettingId.PlayerDownKeyOsdFocusTarget,
                        "下键呼出OSD后焦点",
                        SettingsText.downKeyOsdFocusTargetText(prefs.playerDownKeyOsdFocusTarget),
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerTogglePlayStateShowOsd,
                        "全屏下切换播放状态是否弹出OSD",
                        if (prefs.playerTogglePlayStateShowOsd) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerPersistentBottomProgressEnabled,
                        "底部常驻进度条",
                        if (prefs.playerPersistentBottomProgressEnabled) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerPersistentClockEnabled,
                        "常驻时间显示",
                        if (prefs.playerPersistentClockEnabled) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerTouchGesturesEnabled,
                        "触摸手势",
                        if (prefs.playerTouchGesturesEnabled) "开" else "关",
                        null,
                    ),
                    SettingEntry(
                        SettingId.PlayerVideoShotPreviewSize,
                        "缩略图显示",
                        SettingsText.videoShotPreviewSizeText(prefs.playerVideoShotPreviewSize),
                        null,
                    ),
                )

            "其他设置" ->
                listOf(
                    SettingEntry(SettingId.PlayerRenderView, "渲染视图", SettingsText.renderViewText(prefs.playerRenderViewType), null),
                    SettingEntry(SettingId.PlayerEngineKind, "播放器内核", SettingsText.playerEngineText(prefs.playerEngineKind), null),
                    SettingEntry(
                        SettingId.PlayerCustomShortcuts,
                        "自定义播放快捷键",
                        prefs.playerCustomShortcuts.let { if (it.isEmpty()) "未设置" else "已设置 ${it.size} 个" },
                        "播放时按指定按键执行动作或切换播放设置（再按一次切回上次值）",
                    ),
                    SettingEntry(
                        SettingId.PlayerAudioBalance,
                        "音频平衡",
                        AudioBalanceLevel.fromPrefValue(prefs.playerAudioBalanceLevel).label,
                        null,
                    ),
                    SettingEntry(SettingId.PlayerCdnPreference, "CDN线路", SettingsText.cdnText(prefs.playerCdnPreference), null),
                    SettingEntry(
                        SettingId.LiveHighBitrateEnabled,
                        "提高直播码率",
                        if (prefs.liveHighBitrateEnabled) "开" else "关",
                        "如果直播遇到问题,请关闭此功能",
                    ),
                    SettingEntry(SettingId.PlayerDebugEnabled, "显示视频调试信息", if (prefs.playerDebugEnabled) "开" else "关", null),
                )

            "弹幕设置" ->
                listOf(
                    SettingEntry(SettingId.DanmakuEnabled, "弹幕开关", if (prefs.danmakuEnabled) "开" else "关", null),
                    SettingEntry(
                        SettingId.DanmakuOpacity,
                        "弹幕透明度",
                        String.format(java.util.Locale.US, "%.2f", prefs.danmakuOpacity),
                        null,
                    ),
                    SettingEntry(SettingId.DanmakuTextSizeSp, "弹幕字体大小", prefs.danmakuTextSizeSp.toInt().toString(), "当前上限 ${PlaybackSettingChoices.danmakuTextSizesFor(prefs.uiScaleFactor).last()}（随界面放大变化）"),
                    SettingEntry(SettingId.CommentTextSize, "评论字号", prefs.commentTextSizeSp.toInt().toString(), "当前上限 ${PlaybackSettingChoices.commentTextSizesFor(prefs.uiScaleFactor).last()}（随界面放大变化）"),
                    SettingEntry(
                        SettingId.CommentAiFilter,
                        "AI 评论",
                        SettingsText.commentAiFilterText(prefs.commentAiFilterMode),
                        "视频评论区里疑似 AI 生成 / 人格账号的评论，可折叠成一行或直接隐藏；本地文本规则，不改变数据",
                    ),
                    SettingEntry(SettingId.DanmakuFontWeight, "字体粗细", SettingsText.danmakuFontWeightText(prefs.danmakuFontWeight), null),
                    SettingEntry(SettingId.DanmakuStrokeWidthPx, "弹幕文字描边粗细", prefs.danmakuStrokeWidthPx.toString(), null),
                    SettingEntry(SettingId.DanmakuArea, "弹幕占屏比", SettingsText.areaText(prefs.danmakuArea), null),
                    SettingEntry(SettingId.DanmakuLaneDensity, "轨道密度", SettingsText.danmakuLaneDensityText(prefs.danmakuLaneDensity), null),
                    SettingEntry(SettingId.DanmakuSpeed, "弹幕速度", prefs.danmakuSpeed.toString(), null),
                    SettingEntry(SettingId.DanmakuFollowBiliShield, "跟随B站弹幕屏蔽", if (prefs.danmakuFollowBiliShield) "开" else "关", null),
                    SettingEntry(SettingId.DanmakuShowHighLikeIcon, "显示高赞弹幕图标", if (prefs.danmakuShowHighLikeIcon) "开" else "关", null),
                    SettingEntry(SettingId.DanmakuAiShieldEnabled, "智能云屏蔽", if (prefs.danmakuAiShieldEnabled) "开" else "关", null),
                    SettingEntry(SettingId.DanmakuAiShieldLevel, "智能云屏蔽等级", SettingsText.aiLevelText(prefs.danmakuAiShieldLevel), null),
                    SettingEntry(SettingId.DanmakuAllowScroll, "允许滚动弹幕", if (prefs.danmakuAllowScroll) "开" else "关", null),
                    SettingEntry(SettingId.DanmakuAllowTop, "允许顶部悬停弹幕", if (prefs.danmakuAllowTop) "开" else "关", null),
                    SettingEntry(SettingId.DanmakuAllowBottom, "允许底部悬停弹幕", if (prefs.danmakuAllowBottom) "开" else "关", null),
                    SettingEntry(SettingId.DanmakuAllowColor, "允许彩色弹幕", if (prefs.danmakuAllowColor) "开" else "关", null),
                    SettingEntry(SettingId.DanmakuMergeDuplicate, "重复弹幕整合", if (prefs.danmakuMergeDuplicate) "开" else "关", "关闭后不再合并同文本弹幕"),
                    SettingEntry(
                        SettingId.DanmakuMergeStrength,
                        "弹幕整合强度",
                        SettingsText.danmakuMergeStrengthText(prefs.danmakuMergeStrength),
                        "同文本弹幕达到阈值条数后才合并，越高越容易合并",
                    ),
                )

            "关于应用" ->
                listOf(
                    SettingEntry(SettingId.AppVersion, "版本", BuildConfig.VERSION_NAME, null),
                    SettingEntry(
                        SettingId.AutoUpdateCheckEnabled,
                        "自动检查更新",
                        if (prefs.autoUpdateCheckEnabled) "开" else "关",
                        "启动时检查 GitHub 上的新版本，默认每 12 小时最多查一次",
                    ),
                    SettingEntry(SettingId.CheckUpdate, "检查更新", updateCheckValue(), "从 GitHub Releases 获取最新正式包"),
                    SettingEntry(SettingId.ProjectUrl, "项目地址", SettingsConstants.PROJECT_URL, null),
                    SettingEntry(SettingId.LogTag, "日志标签", "BLBL", "用于 Logcat 过滤"),
                    SettingEntry(SettingId.ExportLogs, "导出日志", "保存文件", null),
                    playerKernelEntry(),
                )

            "设备信息" ->
                listOf(
                    SettingEntry(SettingId.DeviceCpu, "CPU", Build.SUPPORTED_ABIS.firstOrNull().orEmpty(), null),
                    SettingEntry(SettingId.DeviceModel, "设备", "${Build.MANUFACTURER} ${Build.MODEL}", null),
                    SettingEntry(SettingId.DeviceSystem, "系统", "Android ${Build.VERSION.RELEASE} API${Build.VERSION.SDK_INT}", null),
                    SettingEntry(SettingId.DeviceScreen, "屏幕", SettingsText.screenText(activity.resources), null),
                    SettingEntry(SettingId.DeviceRam, "RAM", SettingsText.ramText(activity), null),
                    SettingEntry(SettingId.DeviceDecoder, "硬件解码器", deviceCodecSupportValue, null),
                )

            else -> emptyList()
        }
    }

    private fun playerKernelEntry(): SettingEntry {
        return when (IjkPlayerPlugin.status(activity)) {
            IjkPlayerPlugin.InstallStatus.Unsupported ->
                SettingEntry(SettingId.PlayerKernelCheck, "播放器内核检测", "不支持", null)

            IjkPlayerPlugin.InstallStatus.NotInstalled ->
                SettingEntry(SettingId.PlayerKernelCheck, "播放器内核检测", "未安装", null)

            IjkPlayerPlugin.InstallStatus.NeedsUpdate ->
                SettingEntry(SettingId.PlayerKernelCheck, "播放器内核检测", "需要更新", null)

            IjkPlayerPlugin.InstallStatus.Installed ->
                SettingEntry(SettingId.PlayerKernelCheck, "播放器内核检测", "已就绪", null)
        }
    }

    private fun gaiaVgateStatusText(): String {
        val now = System.currentTimeMillis()
        val tokenCookie = BiliClient.cookies.getCookie("x-bili-gaia-vtoken")
        val tokenOk = tokenCookie != null && tokenCookie.expiresAt > now
        val voucherOk = !BiliClient.prefs.gaiaVgateVVoucher.isNullOrBlank()
        return when {
            tokenOk -> "已通过"
            voucherOk -> "待验证"
            else -> "无"
        }
    }

    private fun loginStatusText(): String {
        val count = BiliClient.accounts.accounts().size
        return when {
            count > 1 -> "已登录 ${count} 个帐号"
            BiliClient.cookies.hasSessData() -> "已登录"
            else -> "未登录"
        }
    }

    private fun cacheSizeText(): String {
        val size = state.cacheSizeBytes ?: return "-"
        return SettingsText.formatBytes(size)
    }

    private fun focusRightById(id: SettingId): Boolean {
        val pos = rightAdapter.indexOfId(id)
        if (pos == RecyclerView.NO_POSITION) return false
        return focusRightAt(pos, id)
    }

    private fun focusRightAt(position: Int, expectedId: SettingId): Boolean {
        if (position < 0 || position >= rightAdapter.itemCount) return false
        return focusRecyclerItemAt(
            recyclerView = binding.recyclerRight,
            position = position,
            onFocused = {
                if (rightAdapter.idAt(position) == expectedId) {
                    state.rememberFocusedRightId(expectedId)
                    state.pendingRestoreRightId = null
                }
            },
        )
    }

    private fun focusLeftAt(position: Int): Boolean {
        if (position < 0 || position >= leftAdapter.itemCount) return false
        return focusRecyclerItemAt(
            recyclerView = binding.recyclerLeft,
            position = position,
            onFocused = {},
        )
    }

    private fun focusRecyclerItemAt(
        recyclerView: RecyclerView,
        position: Int,
        onFocused: () -> Unit,
    ): Boolean {
        val token = ++state.focusRequestToken
        return recyclerView.requestFocusAdapterPositionReliable(
            position = position,
            smoothScroll = false,
            isAlive = {
                token == state.focusRequestToken &&
                    !activity.isFinishing &&
                    !activity.isDestroyed
            },
            onFocused = onFocused,
        )
    }
}
