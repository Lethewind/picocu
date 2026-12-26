package dev.lethewind.picocu.ui

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.lethewind.picocu.CompanionUiState
import dev.lethewind.picocu.ControlState
import dev.lethewind.picocu.CopilotPreviewFormatter
import dev.lethewind.picocu.R
import dev.lethewind.picocu.copilot.CopilotPreset
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.ExtractedItemKind
import dev.lethewind.picocu.copilot.SendPreview

/** User intents raised by the companion HUD; CopilotCompanionActivity owns every side effect. */
interface CompanionActions {
    fun onToggleExpanded()
    fun onOpenConsole()
    fun onClose()
    fun onAskWindow()
    fun onExplainPage()
    fun onExtract()
    fun onOpenPresets()
    /** Returns true when the question was handed to the engine and the draft can be cleared. */
    fun onAskCustom(question: String): Boolean
    fun onToggleBlockTarget()
    fun onStopOrResume()
    fun onStopAnswer()
    fun onClearConversation()
    fun onConfigureBackend()
    fun onPreviewDecision(approved: Boolean, remember: Boolean)
    fun onSelectPreset(preset: CopilotPreset)
    fun onPushItem(item: ExtractedItem)
    fun onCopy(text: String)
    fun onDismissPanel()
}

/**
 * Spatial companion HUD. The window itself is the panel: header, target capsule, one stretching
 * scene, and a bottom dock. The scene always takes the leftover height, so no state leaves a void.
 */
class CompanionHudView(
    context: Context,
    val spec: CompanionLayoutSpec,
    private val actions: CompanionActions,
) : LinearLayout(context) {

    private val pulse = SpatialPulseDotView(context, SpatialColors.ONLINE)
    private val stateText = SpatialWidgets.text(context, "", 11.5f, SpatialColors.ONLINE, SpatialType.MEDIUM).apply { isSingleLine = true }
    private val expandButton = SpatialIconButton(context, R.drawable.ic_spatial_expand, "展开对话") { actions.onToggleExpanded() }

    private val targetRow = LinearLayout(context)
    private val targetName = SpatialWidgets.text(context, "", 13f, SpatialColors.TEXT_PRIMARY, SpatialType.MEDIUM).apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }
    private val privacyPill = SpatialStatusPill(context)
    private val blockButton = SpatialIconButton(context, R.drawable.ic_spatial_block, "屏蔽目标应用") { actions.onToggleBlockTarget() }

    private val stage = LinearLayout(context).apply { orientation = VERTICAL }
    private val chipRow = SpatialFlowLayout(context, gapDp = 6, rowGapDp = 0, stretch = true)
    private val dock = LinearLayout(context)
    private val input = SpatialWidgets.glassInput(context, "问问眼前窗口").apply {
        imeOptions = EditorInfo.IME_ACTION_SEND
        setOnEditorActionListener { _, id, _ ->
            (id == EditorInfo.IME_ACTION_SEND).also { if (it) submitQuestion() }
        }
    }
    private val dockStop = stopButton()

    private var safety: ControlState? = null
    private var target: TargetInfo = TargetInfo(null, null, null, false)
    private var scene: CompanionScene? = null
    private var sceneKey: Any? = null

    // Live references for in-place updates, so streaming never resets the scroll position
    private var liveBody: TextView? = null
    private var liveStatus: TextView? = null
    private var stageScroll: ScrollView? = null
    private var heroName: TextView? = null
    private var heroMeta: TextView? = null
    private var heroPill: SpatialStatusPill? = null
    private var heroBlock: SpatialActionButton? = null
    private var heroConnect: SpatialActionButton? = null
    private val sceneStops = mutableListOf<SpatialActionButton>()

    init {
        orientation = VERTICAL
        background = SpatialDrawables.spatialBackdrop()
        val h = dp(spec.horizontalPaddingDp)
        setPadding(h, dp(8), h, dp(8))
        isFocusableInTouchMode = true // keeps the input from grabbing focus when the window opens
        buildHeader()
        buildTargetRow()
        addView(stage, LayoutParams(MATCH_PARENT, 0, 1f))
        buildChips()
        buildDock()
        renderSafety(null)
        renderTarget(target)
    }

    var draft: String
        get() = input.text?.toString().orEmpty()
        set(value) = input.setText(value)

    private fun buildHeader() {
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, 0, 0)
        }
        header.addView(pulse, LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(7) })
        val titles = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(SpatialWidgets.text(context, "随行助手", 14.5f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD).apply { isSingleLine = true })
            addView(stateText)
        }
        header.addView(titles, LayoutParams(0, WRAP_CONTENT, 1f))
        header.addView(expandButton)
        header.addView(SpatialIconButton(context, R.drawable.ic_spatial_console, "打开控制台") { actions.onOpenConsole() })
        header.addView(SpatialIconButton(context, R.drawable.ic_spatial_close, "关闭伴随窗") { actions.onClose() })
        addView(header, SpatialWidgets.fullWidth(bottomMarginPx = dp(2)))
    }

    private fun buildTargetRow() {
        targetRow.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SpatialDrawables.glassCard(context, radiusDp = 16)
            setPadding(dp(11), 0, dp(2), 0)
            val icon = android.widget.ImageView(context).apply {
                setImageDrawable(SpatialDrawables.icon(context, R.drawable.ic_spatial_window, SpatialColors.ACCENT_PRIMARY, 18))
            }
            addView(icon, LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(targetName, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            addView(privacyPill)
            addView(blockButton)
        }
        addView(targetRow, SpatialWidgets.fullWidth(bottomMarginPx = dp(8)))
    }

    private fun buildChips() {
        fun chip(label: String, icon: Int, onClick: () -> Unit) = SpatialActionButton(
            context, label, SpatialButtonTone.SECONDARY, radiusDp = 20,
            iconRes = icon.takeIf { spec.showChipIcons }, onClick = onClick,
        ).apply {
            textSize = 12.5f
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        chipRow.addView(chip("看窗口", R.drawable.ic_spatial_eye) { actions.onAskWindow() })
        chipRow.addView(chip("解释页面", R.drawable.ic_spatial_chat) { actions.onExplainPage() })
        chipRow.addView(chip("提取", R.drawable.ic_spatial_link) { actions.onExtract() })
        chipRow.addView(chip("预设", R.drawable.ic_spatial_companion) { actions.onOpenPresets() })
        addView(chipRow, SpatialWidgets.fullWidth(topMarginPx = dp(4)))
    }

    private fun buildDock() {
        dock.apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val field = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val inset = SpatialDimens.BUTTON_VISUAL_INSET_DP
                background = SpatialDrawables.inputField(context, insetDp = inset)
                input.background = null
                input.setPadding(dp(13), dp(8), dp(2), dp(8))
                input.setOnFocusChangeListener { _, focused -> background = SpatialDrawables.inputField(context, focused, inset) }
                addView(input, LayoutParams(0, WRAP_CONTENT, 1f))
                addView(SpatialIconButton(context, R.drawable.ic_spatial_send, "发送提问") { submitQuestion() }.apply {
                    update(R.drawable.ic_spatial_send, "发送提问", SpatialColors.ACCENT_PRIMARY)
                })
            }
            addView(field, LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            addView(dockStop)
        }
        addView(dock, SpatialWidgets.fullWidth())
    }

    private fun stopButton() = SpatialActionButton(
        context, "急停", SpatialButtonTone.DANGER, iconRes = R.drawable.ic_spatial_stop,
    ) { actions.onStopOrResume() }

    private fun submitQuestion() {
        val question = draft.trim()
        if (question.isEmpty()) {
            input.requestFocus()
            return
        }
        if (actions.onAskCustom(question)) draft = ""
    }

    fun renderSafety(state: ControlState?) {
        safety = state
        val label = CompanionPresenter.safetyLabel(state)
        val color = SpatialToneColors.of(label.tone).main
        pulse.setStatusColor(color, enablePulse = true)
        stateText.text = label.text
        stateText.setTextColor(color)
        styleStop(dockStop)
        sceneStops.forEach(::styleStop)
    }

    private fun styleStop(button: SpatialActionButton) {
        if (safety == ControlState.EMERGENCY_STOPPED) {
            button.update("恢复", SpatialButtonTone.SUCCESS, R.drawable.ic_spatial_play)
        } else {
            button.update("急停", SpatialButtonTone.DANGER, R.drawable.ic_spatial_stop)
        }
    }

    fun renderTarget(info: TargetInfo) {
        target = info
        val name = info.name?.let(SpatialUiLogic::redactPrivateHosts)
        val shown = name ?: if (safety == null) "无障碍服务未连接" else "未发现旁侧应用"
        targetName.text = shown
        val privacy = CompanionPresenter.privacyLabel(info.blocked)
        privacyPill.setStatus(privacy)
        privacyPill.visibility = if (name != null) VISIBLE else GONE
        blockButton.visibility = privacyPill.visibility
        blockButton.update(
            R.drawable.ic_spatial_block,
            if (info.blocked) "解除屏蔽" else "屏蔽目标应用",
            if (info.blocked) SpatialColors.WARNING else SpatialColors.TEXT_SECONDARY,
        )
        heroName?.text = shown
        heroMeta?.text = when {
            name != null -> listOfNotNull(info.packageName, info.size).joinToString("\n")
            safety == null -> "请在控制台开启「PicoCU 空间测试助手」"
            else -> "先在旁边打开一个应用，再点下方操作"
        }
        heroPill?.setStatus(privacy)
        heroPill?.visibility = privacyPill.visibility
        heroBlock?.visibility = privacyPill.visibility
        heroConnect?.visibility = if (safety == null) VISIBLE else GONE
        heroBlock?.update(if (info.blocked) "解除屏蔽" else "屏蔽此应用")
    }

    fun render(state: CompanionUiState, turns: List<CompanionTurn>) {
        expandButton.update(
            if (state.expanded) R.drawable.ic_spatial_collapse else R.drawable.ic_spatial_expand,
            if (state.expanded) "收起对话" else "展开对话",
        )
        val next = CompanionPresenter.scene(state, turns.isNotEmpty())
        val quick = next == CompanionScene.QUICK_PANEL
        targetRow.visibility = if (spec.showTargetRow && !(quick && spec.showActionTiles)) VISIBLE else GONE
        chipRow.visibility = when {
            next == CompanionScene.PREVIEW -> GONE
            quick && spec.showActionTiles -> GONE
            !quick && next != CompanionScene.WELCOME && !spec.showChipsWithContent -> GONE
            else -> VISIBLE
        }
        dock.visibility = if (next == CompanionScene.PREVIEW) GONE else VISIBLE

        val key: Any = when (next) {
            CompanionScene.QUICK_PANEL -> state.panelMode
            CompanionScene.WELCOME -> state.statusText
            CompanionScene.CONVERSATION -> turns.map { if (it.inProgress) it.question to it.body.isBlank() else it }
            CompanionScene.PREVIEW -> state.preview ?: Unit
            CompanionScene.EXTRACT -> state.extractedItems to state.statusText
            CompanionScene.PRESETS -> state.presets
        }
        val live = turns.lastOrNull()?.takeIf { it.inProgress }
        if (next == scene && key == sceneKey) {
            if (live != null) updateLive(live)
            return
        }
        val sceneChanged = next != scene
        val scrollY = stageScroll?.scrollY ?: 0
        scene = next
        sceneKey = key
        clearStage()
        when (next) {
            CompanionScene.QUICK_PANEL -> buildQuickPanel(state)
            CompanionScene.WELCOME -> buildWelcome(state)
            CompanionScene.CONVERSATION -> buildConversation(turns)
            CompanionScene.PREVIEW -> state.preview?.let(::buildPreview)
            CompanionScene.EXTRACT -> buildExtract(state)
            CompanionScene.PRESETS -> buildPresets(state)
        }
        if (sceneChanged) {
            stage.animate().cancel()
            stage.alpha = 0f
            stage.animate().alpha(1f).setDuration(150L).start()
        }
        stageScroll?.let { s ->
            if (next == CompanionScene.CONVERSATION) {
                s.post { s.scrollTo(0, latestTurnTop(s)) }
            } else if (!sceneChanged) {
                s.post { s.scrollTo(0, scrollY) }
            }
        }
    }

    private fun clearStage() {
        stage.removeAllViews()
        liveBody = null
        liveStatus = null
        stageScroll = null
        heroName = null
        heroMeta = null
        heroPill = null
        heroBlock = null
        heroConnect = null
        sceneStops.clear()
    }

    private fun updateLive(turn: CompanionTurn) {
        val scroll = stageScroll
        val body = liveBody ?: return
        val pinned = scroll == null || scroll.scrollY + scroll.height >= (scroll.getChildAt(0)?.height ?: 0) - dp(24)
        body.text = turn.body
        liveStatus?.text = turn.status
        if (pinned) scroll?.post { scroll.scrollTo(0, scroll.getChildAt(0)?.height ?: 0) }
    }

    private fun latestTurnTop(scroll: ScrollView): Int {
        val column = scroll.getChildAt(0) as? LinearLayout ?: return 0
        return column.getChildAt(column.childCount - 1)?.top ?: 0
    }

    // Scenes

    private fun buildQuickPanel(state: CompanionUiState) {
        if (!spec.showActionTiles) {
            // Short windows: the chips stay visible and this line explains them.
            stage.addView(centeredHint("点选下方操作，或直接提问"), LayoutParams(MATCH_PARENT, 0, 1f))
            return
        }
        val hero = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = SpatialDrawables.glassCard(context, SpatialColors.GLASS_CARD_ELEVATED)
            setPadding(dp(16), dp(8), dp(16), dp(6))
        }
        heroName = SpatialWidgets.text(context, "", 20f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        heroMeta = SpatialWidgets.text(context, "", 11.5f, SpatialColors.TEXT_MUTED, tabular = true).apply { gravity = Gravity.CENTER }
        heroPill = SpatialStatusPill(context)
        heroBlock = SpatialActionButton(context, "屏蔽此应用", SpatialButtonTone.GHOST) { actions.onToggleBlockTarget() }
        hero.addView(SpatialWidgets.text(context, "眼前目标", 11.5f, SpatialColors.ACCENT_PRIMARY, SpatialType.MEDIUM), LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        hero.addView(heroName)
        hero.addView(heroMeta, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(2) })
        val controls = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(heroPill)
            addView(heroBlock)
        }
        hero.addView(controls, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        heroConnect = SpatialActionButton(context, "打开控制台", SpatialButtonTone.PRIMARY) { actions.onOpenConsole() }
        hero.addView(heroConnect, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(6) })
        stage.addView(hero, LayoutParams(MATCH_PARENT, 0, 1f))

        if (state.panelMode != dev.lethewind.picocu.CompanionPanelMode.IDLE) {
            val label = if (state.panelMode == dev.lethewind.picocu.CompanionPanelMode.PREVIEW_CONFIRM) "有待确认的发送，点此查看" else "查看当前结果"
            stage.addView(
                SpatialActionButton(context, label, SpatialButtonTone.PRIMARY) { actions.onToggleExpanded() },
                SpatialWidgets.fullWidth(topMarginPx = dp(4)),
            )
        }
        val tiles = listOf(
            tile("看眼前窗口", R.drawable.ic_spatial_eye) { actions.onAskWindow() } to
                tile("解释当前页", R.drawable.ic_spatial_chat) { actions.onExplainPage() },
            tile("提取代码链接", R.drawable.ic_spatial_link) { actions.onExtract() } to
                tile("预设提问", R.drawable.ic_spatial_companion) { actions.onOpenPresets() },
        )
        for ((a, b) in tiles) {
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                addView(a, LayoutParams(0, dp(52), 1f).apply { marginEnd = dp(8) })
                addView(b, LayoutParams(0, dp(52), 1f))
            }
            stage.addView(row, SpatialWidgets.fullWidth(topMarginPx = dp(4)))
        }
        stage.addView(gap(4))
        renderTarget(target)
    }

    private fun tile(label: String, icon: Int, onClick: () -> Unit) =
        SpatialActionButton(context, label, SpatialButtonTone.SECONDARY, radiusDp = 16, iconRes = icon, onClick = onClick).apply {
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }

    private fun buildWelcome(state: CompanionUiState) {
        val waiting = CompanionPresenter.isInProgress(state.statusText)
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            background = SpatialDrawables.glassSubsurface(context, radiusDp = 18)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            addView(SpatialWidgets.text(context, if (waiting) state.statusText else "想了解旁边的窗口？", 15f, SpatialColors.TEXT_PRIMARY, SpatialType.MEDIUM).apply { gravity = Gravity.CENTER })
            if (spec.showTargetRow) {
                addView(
                    SpatialWidgets.text(context, "点选下方快捷指令，或输入自己的问题。发送前会先让你确认脱敏内容。", 12.5f, SpatialColors.TEXT_MUTED).apply {
                        gravity = Gravity.CENTER
                        setLineSpacing(dp(3).toFloat(), 1f)
                    },
                    SpatialWidgets.fullWidth(topMarginPx = dp(6)),
                )
            }
        }
        stage.addView(card, LayoutParams(MATCH_PARENT, 0, 1f))
    }

    private fun buildConversation(turns: List<CompanionTurn>) {
        val column = scrollingColumn()
        if (turns.isEmpty()) column.addView(centeredHint("等待响应…"))
        turns.forEachIndexed { i, turn -> column.addView(turnCard(turn, isLast = i == turns.lastIndex)) }
    }

    private fun turnCard(turn: CompanionTurn, isLast: Boolean): View = LinearLayout(context).apply {
        orientation = VERTICAL
        // The newest card absorbs spare height, so a short answer still fills the panel.
        layoutParams = LayoutParams(MATCH_PARENT, WRAP_CONTENT, if (isLast) 1f else 0f).apply { bottomMargin = dp(if (isLast) 0 else 8) }
        background = SpatialDrawables.glassCard(context, radiusDp = 18)
        setPadding(dp(14), dp(11), dp(14), dp(if (isLast) 4 else 11))

        addView(SpatialWidgets.text(context, turn.question, 13.5f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD))
        val statusView = SpatialWidgets.text(
            context, SpatialUiLogic.redactPrivateHosts(turn.status), 11.5f,
            if (turn.inProgress) SpatialColors.ACCENT_PRIMARY else SpatialColors.TEXT_MUTED,
        )
        addView(statusView, SpatialWidgets.fullWidth(bottomMarginPx = dp(6)))

        if (turn.inProgress) {
            val bodyView = answerText(turn.body)
            addView(bodyView)
            liveBody = bodyView
            liveStatus = statusView
        } else {
            for (segment in CompanionPresenter.segments(turn.body)) {
                when (segment) {
                    is AnswerSegment.Text -> addView(answerText(segment.text), SpatialWidgets.fullWidth(bottomMarginPx = dp(4)))
                    is AnswerSegment.Code -> addView(codeBlock(segment))
                }
            }
            val links = CompanionPresenter.links(turn.body)
            if (links.isNotEmpty()) {
                addView(
                    SpatialFlowLayout(context, gapDp = 6, rowGapDp = 0).apply {
                        for (url in links) addView(copyChip(CompanionPresenter.linkLabel(url), R.drawable.ic_spatial_link, url))
                    },
                    SpatialWidgets.fullWidth(),
                )
            }
        }
        if (isLast) addView(SpatialWidgets.spacer(context))
        if (isLast) addView(turnActions(turn), SpatialWidgets.fullWidth(topMarginPx = dp(2)))
    }

    private fun turnActions(turn: CompanionTurn): View = actionRow(
        listOfNotNull(
            if (turn.showOpenConsole) smallButton("去控制台配置", SpatialButtonTone.PRIMARY) { actions.onConfigureBackend() } else null,
            when {
                turn.inProgress -> smallButton("停止生成", SpatialButtonTone.SECONDARY) { actions.onStopAnswer() }
                turn.body.isNotBlank() && !turn.showOpenConsole ->
                    smallButton("复制全文", SpatialButtonTone.SECONDARY, R.drawable.ic_spatial_copy) { actions.onCopy(turn.body) }
                else -> null
            },
            if (turn.inProgress) null else smallButton("清空", SpatialButtonTone.GHOST) { actions.onClearConversation() },
        ),
    )

    private fun answerText(value: String) = SpatialWidgets.text(context, value, 13.5f, SpatialColors.TEXT_SECONDARY).apply {
        setLineSpacing(dp(4).toFloat(), 1f)
    }

    private fun codeBlock(segment: AnswerSegment.Code): View = LinearLayout(context).apply {
        orientation = VERTICAL
        layoutParams = SpatialWidgets.fullWidth(bottomMarginPx = dp(6))
        background = SpatialDrawables.glassSubsurface(context)
        setPadding(dp(12), 0, dp(2), dp(10))
        val head = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(SpatialWidgets.text(context, segment.language.ifBlank { "代码" }, 11f, SpatialColors.TEXT_MUTED), LayoutParams(0, WRAP_CONTENT, 1f))
            addView(SpatialIconButton(context, R.drawable.ic_spatial_copy, "复制代码") { actions.onCopy(segment.code) })
        }
        addView(head)
        addView(SpatialWidgets.text(context, segment.code, 12f, SpatialColors.TEXT_PRIMARY, android.graphics.Typeface.MONOSPACE).apply {
            setPadding(0, 0, dp(10), 0)
        })
    }

    private fun copyChip(label: String, icon: Int, payload: String) =
        smallButton(label, SpatialButtonTone.SECONDARY, icon) { actions.onCopy(payload) }.apply {
            contentDescription = "复制 $label"
        }

    private fun buildPreview(preview: SendPreview) {
        val title = sceneTitle("发送前确认", "目标后端：${preview.backendDisplayName}")
        // Short windows scroll everything except the decision row, which must stay on screen.
        val compact = !spec.showChipsWithContent
        if (!compact) stage.addView(title)
        val column = scrollingColumn(framed = !compact)
        if (compact) column.addView(title)
        column.addView(SpatialWidgets.text(
            context, SpatialUiLogic.redactPrivateHosts(CopilotPreviewFormatter.formatPreviewInfo(preview)), 12.5f, SpatialColors.TEXT_SECONDARY,
        ).apply { setLineSpacing(dp(3).toFloat(), 1f) })
        if (!preview.packageName.isNullOrBlank()) {
            (if (compact) column else stage).addView(
                smallButton("发送，且本应用 5 分钟内免确认", SpatialButtonTone.SECONDARY) { actions.onPreviewDecision(approved = true, remember = true) },
                SpatialWidgets.fullWidth(topMarginPx = dp(6)),
            )
        }
        val stop = stopButton().also { sceneStops += it; styleStop(it) }
        stage.addView(
            actionRow(
                listOf(
                    stop,
                    smallButton("取消", SpatialButtonTone.SECONDARY) { actions.onPreviewDecision(approved = false, remember = false) },
                    smallButton("确认发送", SpatialButtonTone.PRIMARY) { actions.onPreviewDecision(approved = true, remember = false) },
                ),
            ),
            SpatialWidgets.fullWidth(),
        )
    }

    private fun buildExtract(state: CompanionUiState) {
        stage.addView(sceneTitle("提取结果", CompanionPresenter.extractStatus(state)) { actions.onDismissPanel() })
        if (state.extractedItems.isEmpty()) {
            stage.addView(
                centeredHint("换个页面，或滚动到包含链接、代码的位置后再试").apply {
                    background = SpatialDrawables.glassSubsurface(context, radiusDp = 18)
                },
                LayoutParams(MATCH_PARENT, 0, 1f),
            )
            return
        }
        val column = scrollingColumn()
        for (item in state.extractedItems.take(MAX_EXTRACT_ITEMS)) column.addView(extractCard(item))
        val folded = state.extractedItems.size - MAX_EXTRACT_ITEMS
        if (folded > 0) column.addView(SpatialWidgets.text(context, "另有 $folded 条未展开", 11.5f, SpatialColors.TEXT_MUTED))
    }

    private fun extractCard(item: ExtractedItem): View = LinearLayout(context).apply {
        orientation = VERTICAL
        layoutParams = SpatialWidgets.fullWidth(bottomMarginPx = dp(8))
        background = SpatialDrawables.glassCard(context, radiusDp = 16)
        setPadding(dp(12), dp(10), dp(12), dp(2))
        val (kind, tone) = when (item.kind) {
            ExtractedItemKind.URL -> "链接" to StatusTone.INFO
            ExtractedItemKind.ERROR_TRACE -> "报错" to StatusTone.WARNING
            ExtractedItemKind.CODE -> "代码" to StatusTone.ACTIVE
        }
        addView(SpatialFlowLayout(context, gapDp = 6, rowGapDp = 2).apply {
            addView(SpatialWidgets.badge(context, kind, tone))
            item.host?.takeIf { it.isNotBlank() }?.let {
                addView(SpatialWidgets.text(context, SpatialUiLogic.redactPrivateHosts(it), 11.5f, SpatialColors.TEXT_MUTED))
            }
            item.disclaimer?.let { addView(SpatialWidgets.badge(context, it, StatusTone.NEUTRAL)) }
        })
        addView(
            SpatialWidgets.text(
                context, SpatialUiLogic.redactPrivateHosts(item.text.trim()), 12.5f, SpatialColors.TEXT_PRIMARY,
                if (item.kind == ExtractedItemKind.URL) SpatialType.REGULAR else android.graphics.Typeface.MONOSPACE,
            ).apply {
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.END
            },
            SpatialWidgets.fullWidth(topMarginPx = dp(5)),
        )
        addView(
            actionRow(
                listOf(
                    smallButton("发到电脑", SpatialButtonTone.SECONDARY, R.drawable.ic_spatial_push) { actions.onPushItem(item) },
                    smallButton("复制", SpatialButtonTone.SECONDARY, R.drawable.ic_spatial_copy) { actions.onCopy(item.text) },
                ),
            ),
            SpatialWidgets.fullWidth(topMarginPx = dp(2)),
        )
    }

    private fun buildPresets(state: CompanionUiState) {
        stage.addView(sceneTitle("预设提问", "选一项，对旁边窗口提问") { actions.onDismissPanel() })
        val column = scrollingColumn()
        for (preset in state.presets.take(8)) {
            column.addView(
                SpatialActionButton(context, preset.title, SpatialButtonTone.SECONDARY) { actions.onSelectPreset(preset) }.apply {
                    maxLines = 2
                },
                SpatialWidgets.fullWidth(),
            )
        }
    }

    // Building blocks

    private fun sceneTitle(title: String, detail: String, onDismiss: (() -> Unit)? = null): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, 0, dp(6))
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(SpatialWidgets.text(context, title, 14f, SpatialColors.TEXT_PRIMARY, SpatialType.SEMIBOLD))
            addView(SpatialWidgets.text(context, SpatialUiLogic.redactPrivateHosts(detail), 11.5f, SpatialColors.TEXT_MUTED))
        }
        addView(col, LayoutParams(0, WRAP_CONTENT, 1f))
        if (onDismiss != null) addView(smallButton("完成", SpatialButtonTone.GHOST, onClick = onDismiss))
    }

    private fun scrollingColumn(framed: Boolean = false): LinearLayout {
        val column = LinearLayout(context).apply { orientation = VERTICAL }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(14))
            if (framed) {
                background = SpatialDrawables.glassSubsurface(context, strokeColor = SpatialColors.BORDER_WARNING)
                setPadding(dp(12), dp(9), dp(12), dp(9))
            }
            addView(column, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        stage.addView(scroll, LayoutParams(MATCH_PARENT, 0, 1f))
        stageScroll = scroll
        return column
    }

    private fun centeredHint(value: String) = SpatialWidgets.text(context, value, 12.5f, SpatialColors.TEXT_MUTED).apply {
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(8), dp(16), dp(8))
    }

    private fun smallButton(label: String, tone: SpatialButtonTone, icon: Int? = null, onClick: () -> Unit) =
        SpatialActionButton(context, label, tone, radiusDp = 12, iconRes = icon, onClick = onClick).apply { textSize = 12.5f }

    private fun actionRow(buttons: List<View>) =
        SpatialFlowLayout(context, gapDp = 6, rowGapDp = 0, stretch = true).apply { buttons.forEach(::addView) }

    private fun gap(heightDp: Int): View = View(context).apply { layoutParams = LayoutParams(1, dp(heightDp)) }

    private fun dp(v: Int): Int = SpatialDrawables.dp(context, v)

    private companion object {
        const val MAX_EXTRACT_ITEMS = 12
    }
}
