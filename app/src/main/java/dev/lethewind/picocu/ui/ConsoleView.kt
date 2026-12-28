package dev.lethewind.picocu.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.lethewind.picocu.R

/** User intents raised by the console; MainActivity owns every side effect. */
interface ConsoleActions {
    fun onSectionSelected(section: ConsoleSection)
    fun onRefresh()
    fun onOpenAccessibilitySettings()
    fun onOpenInstallSettings()
    fun onToggleEmergencyStop()
    fun onToggleCompanion()
    fun onToggleConsoleSecure()
    fun onToggleLan()
    fun onCopyToken()
    fun onRotateToken()
    fun onRunSelfTest()
    fun onSelectBackend(index: Int)
    fun onTogglePlaintextLan()
    fun onSaveBackend()
    fun onProbeBackend()
    fun onClearBackend()
    fun onAddBlockEntry()
    fun onRemoveBlockEntry(pattern: String)
}

/**
 * Spatial control center shell.
 *
 * Wide (>= 680dp): glass navigation rail with a pinned emergency stop, plus a bento workspace.
 * Narrow: tab strip, single column, and the emergency stop docked at the bottom.
 */
class ConsoleView(
    context: Context,
    val layoutMode: SpatialUiLogic.DashboardLayoutMode,
    versionLine: String,
    private val actions: ConsoleActions,
) : FrameLayout(context) {

    private val wide = layoutMode == SpatialUiLogic.DashboardLayoutMode.DUAL_COLUMN
    private val navItems = linkedMapOf<ConsoleSection, SpatialNavItem>()

    val overview = OverviewPage(context, wide, actions)
    val lan = LanPage(context, wide, actions)
    val copilot = CopilotPage(context, wide, actions)
    val diagnostics = DiagnosticsPage(context, wide, actions)
    val security = SecurityPage(context, wide, actions)
    private val pages: Map<ConsoleSection, ConsolePage> = linkedMapOf(
        ConsoleSection.OVERVIEW to overview,
        ConsoleSection.LAN to lan,
        ConsoleSection.COPILOT to copilot,
        ConsoleSection.DIAGNOSTICS to diagnostics,
        ConsoleSection.SECURITY to security,
    )

    private val titleView = SpatialWidgets.text(context, "", 20f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD)
    private val subtitleView = SpatialWidgets.text(context, "", 12f, SpatialColors.TEXT_MUTED)
    private val servicePill = SpatialStatusPill(context)
    private val emergencyButton = SpatialActionButton(
        context, "一键急停", SpatialButtonTone.DANGER, iconRes = R.drawable.ic_spatial_stop,
    ) { actions.onToggleEmergencyStop() }
    private val pageHost = FrameLayout(context)
    private val scroll = ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(dp(18))
        clipToPadding = false
    }
    private val toastDot = View(context)
    private val toastText = SpatialWidgets.text(context, "", 12.5f, SpatialColors.TEXT_PRIMARY)
    private val toast = LinearLayout(context)
    private val hideToast = Runnable {
        toast.animate().alpha(0f).translationY(dp(8).toFloat()).setDuration(180L)
            .withEndAction { toast.visibility = GONE }.start()
    }

    var section: ConsoleSection = ConsoleSection.OVERVIEW
        private set

    init {
        background = SpatialDrawables.spatialBackdrop()
        for (page in pages.values) {
            page.visibility = GONE
            pageHost.addView(page, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        scroll.addView(pageHost, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(if (wide) buildWideShell(versionLine) else buildNarrowShell(versionLine), LayoutParams(MATCH_PARENT, MATCH_PARENT))
        buildToast()
        select(ConsoleSection.OVERVIEW, animate = false)
    }

    private fun buildWideShell(versionLine: String): View {
        val shell = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(12), dp(6), dp(12))
        }
        val rail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = SpatialDrawables.glassCard(context, SpatialColors.GLASS_RAIL, SpatialColors.BORDER_SUBTLE, 22)
            setPadding(dp(10), dp(14), dp(10), dp(8))
        }
        rail.addView(brand(versionLine), SpatialWidgets.fullWidth(bottomMarginPx = dp(12)).apply { marginStart = dp(8) })
        for (s in ConsoleSection.entries) rail.addView(navItem(s, stacked = false), SpatialWidgets.fullWidth())
        rail.addView(SpatialWidgets.spacer(context))
        rail.addView(emergencyButton, SpatialWidgets.fullWidth())
        shell.addView(rail, LinearLayout.LayoutParams(dp(176), MATCH_PARENT))

        val main = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(6), 0)
        }
        val titles = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(subtitleView)
        }
        header.addView(titles, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(servicePill)
        header.addView(refreshButton(), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(4) })
        main.addView(header, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
        scroll.setPadding(0, 0, dp(6), 0)
        main.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        shell.addView(main, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { marginStart = dp(12) })
        return shell
    }

    private fun buildNarrowShell(versionLine: String): View {
        val shell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(8))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, 0, 0)
        }
        header.addView(brand(versionLine), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(servicePill)
        header.addView(refreshButton())
        shell.addView(header, SpatialWidgets.fullWidth(bottomMarginPx = dp(6)))

        val tabs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = SpatialDrawables.glassCard(context, SpatialColors.GLASS_RAIL, SpatialColors.BORDER_SUBTLE, 18)
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        for (s in ConsoleSection.entries) {
            tabs.addView(navItem(s, stacked = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        shell.addView(tabs, SpatialWidgets.fullWidth(bottomMarginPx = dp(10)))
        shell.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        shell.addView(emergencyButton, SpatialWidgets.fullWidth(topMarginPx = dp(6)))
        return shell
    }

    private fun brand(versionLine: String): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(SpatialWidgets.text(context, "PicoCU", 17f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD))
        addView(SpatialWidgets.text(context, versionLine, 11f, SpatialColors.TEXT_MUTED, tabular = true))
    }

    private fun refreshButton() =
        SpatialIconButton(context, R.drawable.ic_spatial_refresh, "刷新状态") { actions.onRefresh() }

    private fun navItem(s: ConsoleSection, stacked: Boolean): SpatialNavItem {
        val icon = when (s) {
            ConsoleSection.OVERVIEW -> R.drawable.ic_spatial_overview
            ConsoleSection.LAN -> R.drawable.ic_spatial_lan
            ConsoleSection.COPILOT -> R.drawable.ic_spatial_companion
            ConsoleSection.DIAGNOSTICS -> R.drawable.ic_spatial_diagnostics
            ConsoleSection.SECURITY -> R.drawable.ic_spatial_shield
        }
        return SpatialNavItem(context, icon, if (stacked) s.shortTitle else s.title, stacked) {
            select(s)
            actions.onSectionSelected(s)
        }.also { navItems[s] = it }
    }

    fun select(next: ConsoleSection, animate: Boolean = true) {
        val changed = next != section
        section = next
        titleView.text = next.title
        subtitleView.text = next.subtitle
        for ((s, item) in navItems) item.isSelected = s == next
        for ((s, page) in pages) page.visibility = if (s == next) VISIBLE else GONE
        if (!changed) return
        scroll.scrollTo(0, 0)
        val page = pages.getValue(next)
        page.animate().cancel()
        if (animate) {
            page.alpha = 0f
            page.translationY = dp(8).toFloat()
            page.animate().alpha(1f).translationY(0f).setDuration(180L).start()
        } else {
            page.alpha = 1f
            page.translationY = 0f
        }
    }

    fun render(facts: ConsoleFacts) {
        servicePill.setStatus(ConsolePresenter.serviceStatus(facts))
        emergencyButton.update(
            ConsolePresenter.emergencyAction(facts),
            when {
                facts.emergencyStopped -> SpatialButtonTone.SUCCESS
                facts.serviceConnected -> SpatialButtonTone.DANGER
                else -> SpatialButtonTone.SECONDARY
            },
            if (facts.emergencyStopped) R.drawable.ic_spatial_play else R.drawable.ic_spatial_stop,
        )
        navItems[ConsoleSection.SECURITY]?.setNeedsAttention(!facts.serviceConnected)
        navItems[ConsoleSection.LAN]?.setNeedsAttention(ConsolePresenter.lanStatus(facts).tone == StatusTone.DANGER)
        for (page in pages.values) page.render(facts)
    }

    private fun buildToast() {
        toast.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SpatialDrawables.glassCard(context, SpatialColors.GLASS_TOAST, SpatialColors.BORDER_GLASS, 18)
            setPadding(dp(14), dp(10), dp(16), dp(10))
            visibility = GONE
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            addView(toastDot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(9) })
            addView(toastText, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            setOnClickListener { removeCallbacks(hideToast); hideToast.run() }
        }
        // Centered over the workspace, not the rail; the host itself lets rays through.
        val host = FrameLayout(context).apply {
            setPadding(dp(if (wide) 200 else 14), 0, dp(14), dp(if (wide) 18 else 66))
            addView(toast, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        }
        addView(host, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    fun showToast(message: String, tone: StatusTone) {
        toastDot.background = SpatialDrawables.statusDot(context, SpatialToneColors.of(tone).main)
        toastText.text = message
        toast.removeCallbacks(hideToast)
        toast.animate().cancel()
        if (toast.visibility != VISIBLE) {
            toast.visibility = VISIBLE
            toast.alpha = 0f
            toast.translationY = dp(8).toFloat()
        }
        toast.animate().alpha(1f).translationY(0f).setDuration(180L).withEndAction(null).start()
        toast.postDelayed(hideToast, 5_000L)
    }

    private fun dp(v: Int): Int = SpatialDrawables.dp(context, v)
}

/** Base for one console section: a column of cards, paired side by side when wide. */
abstract class ConsolePage(
    context: Context,
    protected val wide: Boolean,
) : LinearLayout(context) {

    init {
        orientation = VERTICAL
    }

    abstract fun render(facts: ConsoleFacts)

    protected fun card(elevated: Boolean = false, build: SpatialGlassCard.() -> Unit): SpatialGlassCard =
        SpatialGlassCard(context, elevated).apply(build)

    /** Two equal-height cards when wide, stacked when narrow. [grow] lets the row absorb spare height. */
    protected fun addPair(a: View, b: View, ratioA: Float = 1f, ratioB: Float = 1f, grow: Boolean = false, last: Boolean = grow) {
        val gap = dp(SpatialDimens.SECTION_GAP_DP)
        if (!wide) {
            addView(a, SpatialWidgets.fullWidth(bottomMarginPx = gap))
            addView(b, SpatialWidgets.fullWidth(bottomMarginPx = gap))
            return
        }
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            isBaselineAligned = false
            addView(a, LayoutParams(0, MATCH_PARENT, ratioA).apply { marginEnd = gap })
            addView(b, LayoutParams(0, MATCH_PARENT, ratioB))
        }
        addRow(row, grow, last)
    }

    protected fun addRow(row: View, grow: Boolean = false, last: Boolean = grow) {
        addView(row, LayoutParams(MATCH_PARENT, WRAP_CONTENT, if (grow && wide) 1f else 0f).apply {
            bottomMargin = if (last && wide) 0 else dp(SpatialDimens.SECTION_GAP_DP)
        })
    }

    protected fun stretchRow(vararg views: View, gapDp: Int = 8): SpatialFlowLayout =
        SpatialFlowLayout(context, gapDp = gapDp, rowGapDp = if (gapDp >= 8) 8 else 0, stretch = true).apply {
            views.forEach(::addView)
        }

    /** Buttons already carry 4dp of invisible target above and below, so rows need no extra gap. */
    protected fun buttonRow(vararg views: View): SpatialFlowLayout =
        SpatialFlowLayout(context, gapDp = 8, rowGapDp = 0, stretch = true).apply { views.forEach(::addView) }

    protected fun note(value: String, sizeSp: Float = 12f, color: Int = SpatialColors.TEXT_SECONDARY) =
        SpatialWidgets.text(context, value, sizeSp, color).apply { setLineSpacing(dp(2).toFloat(), 1f) }

    protected fun resultWell(value: String) = note(value).apply {
        background = SpatialDrawables.glassSubsurface(context)
        setPadding(dp(12), dp(9), dp(12), dp(9))
    }

    protected fun gap(heightDp: Int): View = View(context).apply { layoutParams = LayoutParams(1, dp(heightDp)) }

    protected fun toneColor(tone: StatusTone): Int = SpatialToneColors.of(tone).main

    protected fun dp(v: Int): Int = SpatialDrawables.dp(context, v)
}

/** Masked credential readout shared by the overview and LAN pages. */
class TokenWell(context: Context) : LinearLayout(context) {
    private val preview = SpatialWidgets.text(
        context, "••••••", 17f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD, tabular = true,
    )

    init {
        orientation = VERTICAL
        background = SpatialDrawables.glassSubsurface(context)
        setPadding(SpatialDrawables.dp(context, 12), SpatialDrawables.dp(context, 9), SpatialDrawables.dp(context, 12), SpatialDrawables.dp(context, 9))
        addView(SpatialWidgets.text(context, "访问凭据（已脱敏）", 11.5f, SpatialColors.TEXT_MUTED))
        addView(preview)
    }

    fun setMasked(masked: String) {
        preview.text = masked
        preview.contentDescription = "访问凭据，已脱敏"
    }
}

class OverviewPage(context: Context, wide: Boolean, actions: ConsoleActions) : ConsolePage(context, wide) {
    private val pulse = SpatialPulseDotView(context, SpatialColors.WARNING)
    private val headline = SpatialWidgets.text(context, "", 21f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD)
    private val summary = note("", 12.5f)
    private val enableButton = SpatialActionButton(context, "开启无障碍", SpatialButtonTone.PRIMARY) {
        actions.onOpenAccessibilitySettings()
    }
    private val signals = SpatialFlowLayout(context, gapDp = 6)
    private val hero = card(elevated = true) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(pulse, LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(10) })
            addView(headline, LayoutParams(0, WRAP_CONTENT, 1f))
        }
        addView(row, SpatialWidgets.fullWidth(bottomMarginPx = dp(6)))
        addView(summary)
        addView(SpatialWidgets.spacer(context))
        addView(signals, SpatialWidgets.fullWidth(topMarginPx = dp(8)))
        addView(enableButton, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    private val companionPill = SpatialStatusPill(context)
    private val companionButton = SpatialActionButton(
        context, "打开伴随窗", SpatialButtonTone.PRIMARY, iconRes = R.drawable.ic_spatial_companion,
    ) { actions.onToggleCompanion() }
    private val companionCard = card {
        addView(SpatialWidgets.sectionHeader(context, "随行助手", null, companionPill))
        addView(note("悬停在应用旁，读屏问答与提取链接。"))
        addView(SpatialWidgets.spacer(context))
        addView(companionButton, SpatialWidgets.fullWidth(topMarginPx = dp(8)))
    }

    private val loopbackTile = SpatialMetricTile(context, "本机通道")
    private val lanTile = SpatialMetricTile(context, "局域网端口")
    private val windowTile = SpatialMetricTile(context, "可见窗口")
    private val epochTile = SpatialMetricTile(context, "安全代际")

    private val lanPill = SpatialStatusPill(context)
    private val token = TokenWell(context)
    private val lanButton = SpatialActionButton(context, "开启直连", SpatialButtonTone.SECONDARY) { actions.onToggleLan() }
    private val lanCard = card {
        addView(SpatialWidgets.sectionHeader(context, "局域网直连", null, lanPill))
        addView(token, SpatialWidgets.fullWidth())
        addView(SpatialWidgets.spacer(context))
        addView(
            buttonRow(
                SpatialActionButton(context, "复制凭据", SpatialButtonTone.SECONDARY, iconRes = R.drawable.ic_spatial_copy) {
                    actions.onCopyToken()
                },
                lanButton,
            ),
            SpatialWidgets.fullWidth(topMarginPx = dp(6)),
        )
    }

    private val focusTitle = SpatialWidgets.text(context, "", 14f, SpatialColors.TEXT_PRIMARY, SpatialType.MEDIUM).apply {
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    private val focusMeta = SpatialWidgets.text(context, "", 11.5f, SpatialColors.TEXT_MUTED, tabular = true)
    private val shotResult = SpatialWidgets.text(context, "尚未自测", 12f, SpatialColors.TEXT_SECONDARY, tabular = true)
    private val focusCard = card {
        addView(SpatialWidgets.sectionHeader(context, "当前窗口"))
        val well = LinearLayout(context).apply {
            orientation = VERTICAL
            background = SpatialDrawables.glassSubsurface(context)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            addView(focusTitle)
            addView(focusMeta)
        }
        addView(well, SpatialWidgets.fullWidth())
        addView(shotResult, SpatialWidgets.fullWidth(topMarginPx = dp(8)))
        addView(SpatialWidgets.spacer(context))
        addView(
            SpatialActionButton(context, "截屏自测", SpatialButtonTone.SECONDARY, iconRes = R.drawable.ic_spatial_camera) {
                actions.onRunSelfTest()
            },
            SpatialWidgets.fullWidth(topMarginPx = dp(6)),
        )
    }

    init {
        addPair(hero, companionCard, 1.25f, 1f, grow = true, last = false)
        addRow(stretchRow(loopbackTile, lanTile, windowTile, epochTile, gapDp = SpatialDimens.SECTION_GAP_DP))
        addPair(lanCard, focusCard, 1.25f, 1f, grow = true)
    }

    override fun render(facts: ConsoleFacts) {
        val tone = ConsolePresenter.controlStateTone(facts)
        val color = toneColor(tone)
        hero.setAccentBorder(if (tone == StatusTone.ACTIVE) null else SpatialToneColors.of(tone).border)
        pulse.setStatusColor(color, enablePulse = true)
        headline.text = ConsolePresenter.heroHeadline(facts)
        summary.text = ConsolePresenter.heroSummary(facts)
        enableButton.visibility = if (facts.serviceConnected) GONE else VISIBLE
        signals.visibility = if (facts.serviceConnected) VISIBLE else GONE
        signals.removeAllViews()
        for (s in ConsolePresenter.heroSignals(facts)) signals.addView(SpatialStatusPill(context).apply { setStatus(s) })

        companionPill.setStatus(
            if (facts.companionOpen) StatusLabel("已打开", StatusTone.ACTIVE) else StatusLabel("未打开", StatusTone.NEUTRAL),
        )
        companionButton.update(
            ConsolePresenter.companionAction(facts),
            if (facts.companionOpen || !facts.serviceConnected) SpatialButtonTone.SECONDARY else SpatialButtonTone.PRIMARY,
        )

        val off = SpatialColors.TEXT_MUTED
        loopbackTile.setValue(":$LOOPBACK_PORT", if (facts.serviceConnected) SpatialColors.TEXT_PRIMARY else off)
        lanTile.setValue(":$LAN_PORT", if (facts.lanRunning) SpatialColors.TEXT_PRIMARY else off)
        windowTile.setValue(if (facts.serviceConnected) "${facts.visibleWindowCount}" else "--")
        epochTile.setValue("#${facts.epoch}")

        lanPill.setStatus(ConsolePresenter.lanStatus(facts))
        token.setMasked(facts.maskedToken)
        lanButton.update(if (facts.lanEnabled) "关闭直连" else "开启直连")

        val focus = facts.windows.firstOrNull { row -> row.badges.any { it.text == "FOCUSED" } }
            ?: facts.windows.firstOrNull { row -> row.badges.any { it.text == "ACTIVE" } }
        focusTitle.text = focus?.title ?: if (facts.serviceConnected) "没有聚焦窗口" else "服务未连接"
        focusMeta.text = focus?.let { "${it.packageName}\n${it.size}" } ?: "连接后显示窗口与尺寸"
    }

    fun setSelfTestSummary(text: String) {
        shotResult.text = text
    }

    private companion object {
        const val LOOPBACK_PORT = dev.lethewind.picocu.LocalHttpServer.DEFAULT_PORT
        const val LAN_PORT = dev.lethewind.picocu.LanAuthManager.LAN_PORT
    }
}

class LanPage(context: Context, wide: Boolean, actions: ConsoleActions) : ConsolePage(context, wide) {
    private val pill = SpatialStatusPill(context)
    private val enableRow = SpatialSwitchRow(context, "允许局域网直连") { actions.onToggleLan() }
    private val httpTile = SpatialMetricTile(context, "HTTP 桥接", ":${dev.lethewind.picocu.LanAuthManager.LAN_PORT}")
    private val udpTile = SpatialMetricTile(context, "UDP 发现", ":${dev.lethewind.picocu.LanAuthManager.DISCOVERY_PORT}")
    private val netTile = SpatialMetricTile(context, "私网接口")
    private val summary = note("", 12f, SpatialColors.TEXT_MUTED)
    private val token = TokenWell(context)

    init {
        val channel = card(elevated = true) {
            addView(SpatialWidgets.sectionHeader(context, "直连通道", "电脑与头显在同一私网即可连接", pill))
            addView(enableRow, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(stretchRow(httpTile, udpTile, netTile), SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(summary)
        }
        val credential = card {
            addView(SpatialWidgets.sectionHeader(context, "访问凭据", "仅显示 SHA-256 摘要前 8 位"))
            addView(token, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(note("复制时标记为敏感内容，剪贴板预览不会显示原文。轮换后旧凭据立即失效。", 12f, SpatialColors.TEXT_MUTED))
            addView(SpatialWidgets.spacer(context))
            addView(
                buttonRow(
                    SpatialActionButton(context, "安全复制", SpatialButtonTone.PRIMARY, iconRes = R.drawable.ic_spatial_copy) {
                        actions.onCopyToken()
                    },
                    SpatialActionButton(context, "轮换凭据", SpatialButtonTone.WARNING, iconRes = R.drawable.ic_spatial_key) {
                        actions.onRotateToken()
                    },
                ),
                SpatialWidgets.fullWidth(topMarginPx = dp(8)),
            )
        }
        addPair(channel, credential, 1.15f, 1f)
        addRow(card {
            addView(SpatialWidgets.sectionHeader(context, "连接边界"))
            addView(note("只接受 RFC1918 私网来源，且每个请求都要通过 Bearer Token 校验。\n关闭直连后仅保留本机回环通道 :${dev.lethewind.picocu.LocalHttpServer.DEFAULT_PORT}。\n急停锁定期间，局域网与本机的外部操作都会被拒绝。"))
        })
    }

    override fun render(facts: ConsoleFacts) {
        val status = ConsolePresenter.lanStatus(facts)
        pill.setStatus(status)
        enableRow.setState(
            facts.lanEnabled,
            if (facts.lanEnabled) "已开启，凭据校验生效" else "已关闭，仅本机可访问",
            if (status.tone == StatusTone.NEUTRAL) StatusTone.ACTIVE else status.tone,
        )
        val ready = facts.privateInterfaceCount > 0
        netTile.setValue(if (ready) "${facts.privateInterfaceCount} 个" else "未检测到", if (ready) SpatialColors.TEXT_PRIMARY else SpatialColors.WARNING)
        summary.text = SpatialUiLogic.formatLanInterfaceSummary(facts.privateInterfaceCount)
        token.setMasked(facts.maskedToken)
    }
}

class CopilotPage(context: Context, wide: Boolean, actions: ConsoleActions) : ConsolePage(context, wide) {
    private val pill = SpatialStatusPill(context)
    private val typeButtons = listOf("OpenAI 兼容", "Webhook", "MCP HTTP").mapIndexed { i, label ->
        SpatialActionButton(context, label, SpatialButtonTone.GHOST, radiusDp = 11) { actions.onSelectBackend(i) }
    }
    val baseUrlInput = SpatialWidgets.glassInput(context, "Base URL")
    val modelInput = SpatialWidgets.glassInput(context, "Model 名称")
    val secretInput = SpatialWidgets.glassInput(context, "密钥，留空则保留已存")
    private val plaintextRow = SpatialSwitchRow(context, "允许局域网明文 HTTP") { actions.onTogglePlaintextLan() }
    private val typeTile = SpatialMetricTile(context, "当前后端")
    private val historyTile = SpatialMetricTile(context, "多轮历史")
    private val secretTile = SpatialMetricTile(context, "密钥")
    private val outboxTile = SpatialMetricTile(context, "待发到电脑")
    private val capabilityFlow = SpatialFlowLayout(context, gapDp = 6)
    private val resultText = resultWell("默认不连接任何外部后端。保存配置后可测试连通性。")
    private val companionButton = SpatialActionButton(
        context, "打开伴随窗", SpatialButtonTone.SECONDARY, iconRes = R.drawable.ic_spatial_companion,
    ) { actions.onToggleCompanion() }

    init {
        val form = card(elevated = true) {
            addView(SpatialWidgets.sectionHeader(context, "后端配置", null, pill))
            val segment = SpatialFlowLayout(context, gapDp = 2, rowGapDp = 0, stretch = true).apply {
                background = SpatialDrawables.glassSubsurface(context)
                setPadding(dp(3), 0, dp(3), 0)
                typeButtons.forEach(::addView)
            }
            addView(segment, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            for (input in listOf(baseUrlInput, modelInput, secretInput)) {
                addView(input, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            }
            addView(plaintextRow, SpatialWidgets.fullWidth(bottomMarginPx = dp(6)))
            addView(
                buttonRow(
                    SpatialActionButton(context, "加密保存", SpatialButtonTone.PRIMARY) { actions.onSaveBackend() },
                    SpatialActionButton(context, "测试连通", SpatialButtonTone.SECONDARY) { actions.onProbeBackend() },
                ),
                SpatialWidgets.fullWidth(),
            )
        }
        val state = card {
            addView(SpatialWidgets.sectionHeader(context, "当前状态"))
            addView(stretchRow(typeTile, historyTile), SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(stretchRow(secretTile, outboxTile), SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(capabilityFlow, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(resultText, SpatialWidgets.fullWidth())
            addView(SpatialWidgets.spacer(context))
            addView(
                buttonRow(
                    companionButton,
                    SpatialActionButton(context, "清空配置", SpatialButtonTone.DANGER) { actions.onClearBackend() },
                ),
                SpatialWidgets.fullWidth(topMarginPx = dp(8)),
            )
        }
        addPair(form, state, 1.3f, 1f)
    }

    override fun render(facts: ConsoleFacts) {
        pill.setStatus(ConsolePresenter.copilotStatus(facts))
        val configured = facts.backendTypeLabel != null
        typeTile.setValue(facts.backendTypeLabel ?: "未配置", if (configured) SpatialColors.TEXT_PRIMARY else SpatialColors.TEXT_MUTED)
        historyTile.setValue(
            "${facts.copilotHistoryTurns}/${facts.copilotMaxHistoryTurns} 轮",
            if (facts.copilotHistoryTurns > 0) SpatialColors.ONLINE else SpatialColors.TEXT_SECONDARY,
        )
        secretTile.setValue(
            if (facts.hasSecret) "已加密" else "未设置",
            when {
                facts.hasSecret -> SpatialColors.ONLINE
                configured -> SpatialColors.WARNING
                else -> SpatialColors.TEXT_MUTED
            },
        )
        outboxTile.setValue("${facts.outboxCount} 条")
        capabilityFlow.removeAllViews()
        capabilityFlow.visibility = if (facts.copilotCapabilities.isNotEmpty()) VISIBLE else GONE
        for (cap in facts.copilotCapabilities) {
            capabilityFlow.addView(SpatialWidgets.capabilityChip(context, cap.label, cap.available))
        }
        companionButton.update(ConsolePresenter.companionAction(facts))
    }

    fun setBackendSelection(index: Int, modelHint: String) {
        typeButtons.forEachIndexed { i, b ->
            b.update(b.text.toString(), if (i == index) SpatialButtonTone.SECONDARY else SpatialButtonTone.GHOST)
            b.isSelected = i == index
        }
        modelInput.hint = modelHint
    }

    fun setPlaintextLan(allowed: Boolean) = plaintextRow.setState(
        allowed,
        if (allowed) "已允许，仅限私网与本机地址" else "已禁止，推荐使用 HTTPS",
        StatusTone.WARNING,
    )

    fun setResult(text: String) {
        resultText.text = SpatialUiLogic.redactPrivateHosts(text)
    }
}

data class SelfTestResult(
    val mode: String,
    val detail: String,
    val summary: String,
    val tone: StatusTone,
    val resolution: String = "--",
    val duration: String = "--",
    val bytes: String = "--",
)

class DiagnosticsPage(context: Context, wide: Boolean, private val actions: ConsoleActions) : ConsolePage(context, wide) {
    private val modeTile = SpatialMetricTile(context, "截屏模式")
    private val resolutionTile = SpatialMetricTile(context, "分辨率")
    private val timeTile = SpatialMetricTile(context, "耗时")
    private val sizeTile = SpatialMetricTile(context, "体积")
    private val resultText = resultWell("").apply { visibility = GONE }
    private val capabilityFlow = SpatialFlowLayout(context, gapDp = 6)
    private val windowCount = SpatialWidgets.text(context, "", 13f, SpatialColors.TEXT_MUTED, SpatialType.MEDIUM, tabular = true)
    private val windowList = LinearLayout(context).apply { orientation = VERTICAL }

    init {
        val test = card(elevated = true) {
            addView(SpatialWidgets.sectionHeader(context, "截屏自测"))
            addView(tilePair(modeTile, resolutionTile))
            addView(tilePair(timeTile, sizeTile))
            addView(resultText, SpatialWidgets.fullWidth(bottomMarginPx = dp(6)))
            addView(
                SpatialActionButton(context, "开始自测", SpatialButtonTone.PRIMARY, iconRes = R.drawable.ic_spatial_camera) {
                    actions.onRunSelfTest()
                },
                SpatialWidgets.fullWidth(bottomMarginPx = dp(8)),
            )
            addView(SpatialWidgets.text(context, "运行能力", 13f, SpatialColors.TEXT_PRIMARY, SpatialType.MEDIUM), SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(capabilityFlow, SpatialWidgets.fullWidth())
        }
        val stack = card {
            addView(SpatialWidgets.sectionHeader(context, "空间窗口栈", "由前到后排列", windowCount))
            addView(windowList, SpatialWidgets.fullWidth())
        }
        addPair(test, stack, 1f, 1.25f)
    }

    private fun tilePair(a: View, b: View): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        layoutParams = SpatialWidgets.fullWidth(bottomMarginPx = dp(8))
        addView(a, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        addView(b, LayoutParams(0, WRAP_CONTENT, 1f))
    }

    override fun render(facts: ConsoleFacts) {
        capabilityFlow.removeAllViews()
        for (c in facts.capabilities) capabilityFlow.addView(SpatialWidgets.capabilityChip(context, c.label, c.available))

        windowList.removeAllViews()
        windowCount.text = if (facts.serviceConnected) "${facts.windows.size + facts.foldedWindowCount} 个" else ""
        if (facts.windows.isEmpty()) {
            windowList.addView(resultWell(if (facts.serviceConnected) "暂无可见应用窗口。" else "开启无障碍服务后显示空间窗口。"))
            return
        }
        for (w in facts.windows) windowList.addView(windowRow(w))
        if (facts.foldedWindowCount > 0) {
            windowList.addView(note("另有 ${facts.foldedWindowCount} 个窗口未展开", 11.5f, SpatialColors.TEXT_MUTED).apply { setPadding(dp(4), dp(2), 0, 0) })
        }
    }

    private fun windowRow(w: WindowRow): View {
        val lit = w.badges.any { it.tone == StatusTone.ACTIVE || it.tone == StatusTone.INFO }
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SpatialDrawables.glassSubsurface(
                context,
                fillColor = if (lit) SpatialColors.ONLINE_SOFT else SpatialColors.GLASS_SUBSURFACE,
                strokeColor = if (lit) SpatialColors.BORDER_ONLINE else SpatialColors.BORDER_SUBTLE,
            )
            setPadding(dp(10), dp(8), dp(12), dp(8))
            layoutParams = SpatialWidgets.fullWidth(bottomMarginPx = dp(6))
            contentDescription = "${w.title}，${w.packageName}，${w.size}，层级 ${w.layer}" +
                w.badges.joinToString("") { "，${it.text}" }

            val layerText = SpatialWidgets.text(context, "L${w.layer}", 11.5f, if (lit) SpatialColors.ONLINE else SpatialColors.TEXT_MUTED, SpatialType.SEMIBOLD, tabular = true).apply {
                gravity = Gravity.CENTER
            }
            addView(layerText, LayoutParams(dp(26), WRAP_CONTENT).apply { marginEnd = dp(8) })

            val info = LinearLayout(context).apply {
                orientation = VERTICAL
                val top = SpatialFlowLayout(context, gapDp = 5, rowGapDp = 3)
                top.addView(SpatialWidgets.text(context, w.title, 13f, SpatialColors.TEXT_PRIMARY, SpatialType.MEDIUM).apply {
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                for (b in w.badges) top.addView(SpatialWidgets.badge(context, b.text, b.tone))
                if (w.isOwn) top.addView(SpatialWidgets.badge(context, "本应用", StatusTone.NEUTRAL))
                addView(top)
                val meta = SpatialFlowLayout(context, gapDp = 8, rowGapDp = 0)
                meta.addView(SpatialWidgets.text(context, w.packageName, 11f, SpatialColors.TEXT_MUTED))
                meta.addView(SpatialWidgets.text(context, "${w.size}  #${w.id}", 11f, SpatialColors.TEXT_SECONDARY, tabular = true))
                addView(meta, SpatialWidgets.fullWidth(topMarginPx = dp(1)))
            }
            addView(info, LayoutParams(0, WRAP_CONTENT, 1f))
        }
    }

    fun setSelfTest(result: SelfTestResult) {
        modeTile.setValue(result.mode, toneColor(result.tone))
        resolutionTile.setValue(result.resolution)
        timeTile.setValue(result.duration)
        sizeTile.setValue(result.bytes)
        resultText.text = result.detail
        resultText.visibility = VISIBLE
    }
}

class SecurityPage(context: Context, wide: Boolean, private val actions: ConsoleActions) : ConsolePage(context, wide) {
    private val accessibilityPill = SpatialStatusPill(context)
    private val installPill = SpatialStatusPill(context)
    private val guide = note(
        "首次使用：在「已下载的应用」中找到「PicoCU 空间测试助手」，开启服务并允许权限，返回后自动连接。",
    ).apply {
        background = SpatialDrawables.glassSubsurface(context, SpatialColors.WARNING_SOFT, SpatialColors.BORDER_WARNING)
        setPadding(dp(12), dp(9), dp(12), dp(9))
    }
    private val secureRow = SpatialSwitchRow(context, "控制台防截屏") { actions.onToggleConsoleSecure() }
    private val guardPill = SpatialStatusPill(context)
    private val guardText = note("")
    val blocklistInput = SpatialWidgets.glassInput(context, "如 com.bank.*")
    private val blocklist = LinearLayout(context).apply { orientation = VERTICAL }

    init {
        val permissions = card(elevated = true) {
            addView(SpatialWidgets.sectionHeader(context, "系统权限"))
            addView(permissionRow("无障碍服务", "读取窗口、手势与截屏", accessibilityPill) { actions.onOpenAccessibilitySettings() })
            addView(permissionRow("安装未知应用", "白名单内无线装包", installPill) { actions.onOpenInstallSettings() })
            addView(guide, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(secureRow, SpatialWidgets.fullWidth())
        }
        val guard = card {
            addView(SpatialWidgets.sectionHeader(context, "安全护栏", null, guardPill))
            addView(guardText)
            addView(note("AI 操作期间，按任意音量键或 600 毫秒内双击返回键可立即急停。", 12f, SpatialColors.TEXT_MUTED), SpatialWidgets.fullWidth(topMarginPx = dp(6)))
        }
        val blocked = card {
            addView(SpatialWidgets.sectionHeader(context, "应用屏蔽名单", "名单内应用不会被读取或截屏"))
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(blocklistInput, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
                addView(SpatialActionButton(context, "添加", SpatialButtonTone.PRIMARY) { actions.onAddBlockEntry() })
            }
            addView(row, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
            addView(blocklist, SpatialWidgets.fullWidth())
        }
        val right = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(guard, SpatialWidgets.fullWidth(bottomMarginPx = dp(SpatialDimens.SECTION_GAP_DP)))
            addView(blocked, LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f))
        }
        addPair(permissions, right)
    }

    private fun permissionRow(title: String, desc: String, pill: SpatialStatusPill, onClick: () -> Unit): View =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(12), dp(8), dp(10), dp(8))
            isClickable = true
            isFocusable = true
            fun bg(hovered: Boolean) = SpatialDrawables.interactiveButton(
                context,
                if (hovered) SpatialColors.GHOST_BUTTON_HOVER else SpatialColors.GLASS_SUBSURFACE,
                radiusDp = SpatialDimens.SUBCARD_RADIUS_DP,
            )
            background = bg(false)
            SpatialInteractions.attachHoverBackground(this, { bg(false) }, { bg(true) })
            setOnClickListener { onClick() }
            contentDescription = "$title，前往系统设置"
            layoutParams = SpatialWidgets.fullWidth(bottomMarginPx = dp(8))
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(SpatialWidgets.text(context, title, 13f, SpatialColors.TEXT_PRIMARY, SpatialType.MEDIUM))
                addView(SpatialWidgets.text(context, desc, 11.5f, SpatialColors.TEXT_MUTED))
            }
            addView(col, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(pill)
        }

    override fun render(facts: ConsoleFacts) {
        accessibilityPill.setStatus(
            if (facts.serviceConnected) StatusLabel("已连接", StatusTone.ACTIVE) else StatusLabel("去开启", StatusTone.WARNING),
        )
        installPill.setStatus(
            if (facts.canInstallPackages) StatusLabel("已授权", StatusTone.ACTIVE) else StatusLabel("去授权", StatusTone.WARNING),
        )
        guide.visibility = if (facts.serviceConnected) GONE else VISIBLE
        secureRow.setState(
            facts.consoleSecure,
            if (facts.consoleSecure) "已开启，录屏与投屏看不到控制台" else "已关闭，允许录屏与投屏",
        )
        guardPill.setStatus(ConsolePresenter.safetyStatus(facts))
        guardText.text = when {
            !facts.serviceConnected -> "开启无障碍服务后，敏感页防护与硬件急停自动生效。"
            facts.sensitiveRuleId != null -> "已拦截敏感内容，触发规则：${facts.sensitiveRuleId}"
            else -> "状态：${ConsolePresenter.controlStateLabel(facts.controlState)}，安全代际 #${facts.epoch}"
        }
        blocklist.removeAllViews()
        if (facts.blockedPatterns.isEmpty()) {
            blocklist.addView(note("暂无自定义条目。支付、密码、验证码与锁屏页面默认受保护。", 12f, SpatialColors.TEXT_MUTED))
        }
        for (p in facts.blockedPatterns) {
            blocklist.addView(SpatialWidgets.blocklistEntryRow(context, p) { actions.onRemoveBlockEntry(p) })
        }
    }
}
