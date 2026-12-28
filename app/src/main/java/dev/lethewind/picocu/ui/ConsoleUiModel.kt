package dev.lethewind.picocu.ui

import dev.lethewind.picocu.ControlState
import dev.lethewind.picocu.WindowSnapshot

enum class StatusTone { ACTIVE, INFO, NEUTRAL, WARNING, DANGER }

data class StatusLabel(val text: String, val tone: StatusTone)

enum class ConsoleSection(val title: String, val shortTitle: String, val subtitle: String) {
    OVERVIEW("运行概览", "概览", "核心服务、直连与伴随助手"),
    LAN("局域网直连", "直连", "免 ADB，仅限私网并校验凭据"),
    COPILOT("随行助手", "助手", "自带后端，密钥加密保存"),
    DIAGNOSTICS("诊断与窗口", "诊断", "截屏自测、运行能力与窗口栈"),
    SECURITY("权限安全", "安全", "系统权限、防截屏与屏蔽名单"),
    ;

    companion object {
        fun fromName(name: String?): ConsoleSection = entries.firstOrNull { it.name == name } ?: OVERVIEW
    }
}

/** One structured row in the spatial window stack. */
data class WindowRow(
    val id: Int,
    val title: String,
    val packageName: String,
    val size: String,
    val layer: Int,
    val badges: List<StatusLabel>,
    val isOwn: Boolean,
)

data class Capability(val label: String, val available: Boolean)

/** Everything the console renders. Holds only a pre-masked token and an interface count, never raw values. */
data class ConsoleFacts(
    val serviceConnected: Boolean = false,
    val controlState: String = ControlState.IDLE.name,
    val emergencyStopped: Boolean = false,
    val epoch: Long = 0L,
    val sensitiveRuleId: String? = null,
    val lanEnabled: Boolean = false,
    val lanRunning: Boolean = false,
    val privateInterfaceCount: Int = 0,
    val maskedToken: String = "••••••",
    val visibleWindowCount: Int = 0,
    val windowReadDegraded: Boolean = false,
    val windows: List<WindowRow> = emptyList(),
    val foldedWindowCount: Int = 0,
    val capabilities: List<Capability> = emptyList(),
    val canInstallPackages: Boolean = false,
    val backendTypeLabel: String? = null,
    val hasSecret: Boolean = false,
    val outboxCount: Int = 0,
    val copilotHistoryTurns: Int = 0,
    val copilotMaxHistoryTurns: Int = 6,
    val copilotCapabilities: List<Capability> = emptyList(),
    val consoleSecure: Boolean = false,
    val blockedPatterns: List<String> = emptyList(),
    val spatialMode: Boolean = true,
    val companionOpen: Boolean = false,
)

/** Pure facts-to-copy mapping for the console. Every string here is short enough to render whole. */
object ConsolePresenter {

    const val MAX_WINDOW_ROWS = 8

    fun serviceStatus(f: ConsoleFacts): StatusLabel = when {
        !f.serviceConnected -> StatusLabel("等待授权", StatusTone.WARNING)
        f.emergencyStopped -> StatusLabel("急停已锁定", StatusTone.DANGER)
        f.windowReadDegraded -> StatusLabel("读窗异常", StatusTone.WARNING)
        else -> StatusLabel("在线运行中", StatusTone.ACTIVE)
    }

    fun heroHeadline(f: ConsoleFacts): String = when {
        !f.serviceConnected -> "等待开启无障碍服务"
        f.emergencyStopped -> "远控已锁定"
        f.windowReadDegraded -> "已连接，未读到窗口"
        else -> controlStateLabel(f.controlState)
    }

    fun heroSummary(f: ConsoleFacts): String = when {
        !f.serviceConnected -> "开启「PicoCU 空间测试助手」后自动连接。"
        f.emergencyStopped -> "外部请求已阻断，可随时恢复遥控。"
        f.windowReadDegraded -> "打开应用窗口后重试。若仍无窗口，请重启无障碍服务。"
        f.sensitiveRuleId != null -> "敏感页防护生效中，相关窗口不会被读取或截屏。"
        else -> "本机通道与安全护栏运行正常。"
    }

    fun lanStatus(f: ConsoleFacts): StatusLabel = when {
        !f.lanEnabled -> StatusLabel("已关闭", StatusTone.NEUTRAL)
        !f.serviceConnected -> StatusLabel("待服务启动", StatusTone.WARNING)
        f.lanRunning -> StatusLabel("监听中", StatusTone.ACTIVE)
        else -> StatusLabel("启动异常", StatusTone.DANGER)
    }

    fun safetyStatus(f: ConsoleFacts): StatusLabel = when {
        !f.serviceConnected -> StatusLabel("未连接", StatusTone.NEUTRAL)
        f.emergencyStopped -> StatusLabel("急停锁定", StatusTone.DANGER)
        f.sensitiveRuleId != null -> StatusLabel("敏感页防护中", StatusTone.WARNING)
        else -> StatusLabel("护栏正常", StatusTone.ACTIVE)
    }

    fun copilotStatus(f: ConsoleFacts): StatusLabel =
        if (f.backendTypeLabel == null) StatusLabel("未配置", StatusTone.NEUTRAL) else StatusLabel("已配置", StatusTone.ACTIVE)

    /** Three at-a-glance signals under the hero headline. */
    fun heroSignals(f: ConsoleFacts): List<StatusLabel> = if (!f.serviceConnected) emptyList() else listOf(
        when {
            f.emergencyStopped -> StatusLabel("通道阻断", StatusTone.DANGER)
            f.windowReadDegraded -> StatusLabel("无可读窗口", StatusTone.WARNING)
            else -> StatusLabel("通道就绪", StatusTone.ACTIVE)
        },
        safetyStatus(f),
        if (f.backendTypeLabel == null) StatusLabel("后端未配", StatusTone.NEUTRAL) else StatusLabel("后端就绪", StatusTone.ACTIVE),
    )

    fun companionAction(f: ConsoleFacts): String = when {
        f.spatialMode && f.companionOpen -> "关闭伴随窗"
        f.spatialMode -> "打开伴随窗"
        f.companionOpen -> "隐藏悬浮球"
        else -> "显示悬浮球"
    }

    fun emergencyAction(f: ConsoleFacts): String = if (f.emergencyStopped) "恢复遥控" else "一键急停"

    fun controlStateLabel(stateName: String): String = when (stateName) {
        ControlState.IDLE.name -> "待机就绪"
        ControlState.OBSERVING.name -> "AI 查看中"
        ControlState.CONTROLLING.name -> "AI 操作中"
        ControlState.LINGERING.name -> "刚完成"
        ControlState.EMERGENCY_STOPPED.name -> "已急停锁定"
        else -> stateName
    }

    fun controlStateTone(f: ConsoleFacts): StatusTone = when {
        !f.serviceConnected -> StatusTone.WARNING
        f.emergencyStopped -> StatusTone.DANGER
        f.windowReadDegraded -> StatusTone.WARNING
        f.controlState == ControlState.CONTROLLING.name -> StatusTone.WARNING
        f.controlState == ControlState.OBSERVING.name -> StatusTone.INFO
        else -> StatusTone.ACTIVE
    }

    /** Topmost window first, titles redacted, everything past [MAX_WINDOW_ROWS] folded into a count. */
    fun windowRows(windows: List<WindowSnapshot>, ownPackage: String): Pair<List<WindowRow>, Int> {
        val rows = windows.sortedByDescending { it.layer }.take(MAX_WINDOW_ROWS).map { w ->
            val pkg = w.packageName?.takeIf { it.isNotBlank() } ?: "未知包名"
            WindowRow(
                id = w.id,
                title = SpatialUiLogic.redactPrivateHosts(w.title?.takeIf { it.isNotBlank() } ?: pkg.substringAfterLast('.')),
                packageName = pkg,
                size = "${w.bounds.width}×${w.bounds.height}",
                layer = w.layer,
                badges = buildList {
                    if (w.active) add(StatusLabel("ACTIVE", StatusTone.ACTIVE))
                    if (w.focused) add(StatusLabel("FOCUSED", StatusTone.INFO))
                    if (!w.hasRoot) add(StatusLabel("不可读", StatusTone.NEUTRAL))
                },
                isOwn = pkg == ownPackage,
            )
        }
        return rows to (windows.size - rows.size)
    }
}
