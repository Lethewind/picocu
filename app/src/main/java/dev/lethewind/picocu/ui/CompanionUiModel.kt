package dev.lethewind.picocu.ui

import dev.lethewind.picocu.CompanionPanelMode
import dev.lethewind.picocu.CompanionUiState
import dev.lethewind.picocu.ControlState
import dev.lethewind.picocu.copilot.CopilotHistorySanitizer
import dev.lethewind.picocu.copilot.CopilotSessionSnapshot
import dev.lethewind.picocu.copilot.CopilotSessionStatus
import dev.lethewind.picocu.copilot.CopilotTurnRecord

/** Which regions the companion HUD shows for a given window size. One region always absorbs spare height. */
data class CompanionLayoutSpec(
    val showTargetRow: Boolean,
    /** False in short windows, where answers and previews need the chip row's height. */
    val showChipsWithContent: Boolean,
    val showActionTiles: Boolean,
    val showChipIcons: Boolean,
    val horizontalPaddingDp: Int,
) {
    companion object {
        fun resolve(widthDp: Int, heightDp: Int): CompanionLayoutSpec = CompanionLayoutSpec(
            showTargetRow = heightDp >= 330,
            showChipsWithContent = heightDp >= 330,
            showActionTiles = heightDp >= 380,
            showChipIcons = widthDp >= 400,
            horizontalPaddingDp = if (widthDp >= 320) 14 else 10,
        )
    }
}

/** What fills the HUD between the header and the bottom dock. */
enum class CompanionScene {
    /** Collapsed: large target card plus action tiles, sized to fill the whole window. */
    QUICK_PANEL,
    WELCOME,
    CONVERSATION,
    PREVIEW,
    EXTRACT,
    PRESETS,
}

data class CompanionTurn(
    val question: String,
    val status: String,
    val body: String,
    val inProgress: Boolean,
    val showOpenConsole: Boolean = false,
)

sealed interface AnswerSegment {
    data class Text(val text: String) : AnswerSegment
    data class Code(val language: String, val code: String) : AnswerSegment
}

data class TargetInfo(
    val name: String?,
    val packageName: String?,
    val size: String?,
    val blocked: Boolean,
)

object CompanionPresenter {

    fun scene(state: CompanionUiState, hasTurns: Boolean): CompanionScene = when {
        !state.expanded -> CompanionScene.QUICK_PANEL
        state.panelMode == CompanionPanelMode.PREVIEW_CONFIRM -> CompanionScene.PREVIEW
        state.panelMode == CompanionPanelMode.EXTRACT_ITEMS -> CompanionScene.EXTRACT
        state.panelMode == CompanionPanelMode.PRESETS -> CompanionScene.PRESETS
        state.panelMode == CompanionPanelMode.STREAMING_RESULT || hasTurns -> CompanionScene.CONVERSATION
        else -> CompanionScene.WELCOME
    }

    /** Short enough for the header even in the narrowest supported window. */
    fun safetyLabel(state: ControlState?): StatusLabel = when (state) {
        null -> StatusLabel("未连接", StatusTone.WARNING)
        ControlState.EMERGENCY_STOPPED -> StatusLabel("已急停", StatusTone.DANGER)
        ControlState.CONTROLLING -> StatusLabel("操作中", StatusTone.WARNING)
        ControlState.OBSERVING -> StatusLabel("查看中", StatusTone.INFO)
        else -> StatusLabel("就绪", StatusTone.ACTIVE)
    }

    fun privacyLabel(blocked: Boolean): StatusLabel =
        if (blocked) StatusLabel("已屏蔽", StatusTone.WARNING) else StatusLabel("隐私保护", StatusTone.ACTIVE)

    /** The store's own summary describes the old tap-to-push list; feedback after a push passes through. */
    fun extractStatus(state: CompanionUiState): String = when {
        state.extractedItems.isEmpty() -> "没有找到链接、代码或报错"
        state.statusText.startsWith("共提取") -> "共 ${state.extractedItems.size} 条，可复制或发到电脑"
        else -> state.statusText
    }

    /** The service marks unfinished work by ending its status with an ellipsis. */
    fun isInProgress(status: String): Boolean = status.trimEnd().endsWith("…")

    private val FENCE = Regex("```([^\\n`]*)\\n([\\s\\S]*?)(?:```|\\z)")
    private val LINK = Regex("https?://[^\\s<>\"'`，。；、（）()\\[\\]]+")

    /** Splits fenced code out of an answer so each block gets its own copy control. */
    fun segments(body: String): List<AnswerSegment> {
        val out = mutableListOf<AnswerSegment>()
        var last = 0
        for (m in FENCE.findAll(body)) {
            body.substring(last, m.range.first).trim().takeIf { it.isNotEmpty() }?.let { out += AnswerSegment.Text(it) }
            val code = m.groupValues[2].trimEnd()
            if (code.isNotEmpty()) out += AnswerSegment.Code(m.groupValues[1].trim(), code)
            last = m.range.last + 1
        }
        body.substring(last).trim().takeIf { it.isNotEmpty() }?.let { out += AnswerSegment.Text(it) }
        return out
    }

    fun links(body: String, max: Int = 4): List<String> =
        LINK.findAll(body).map { it.value.trimEnd('.', ',', ';', ':', '!', '?') }.distinct().take(max).toList()

    fun linkLabel(url: String): String =
        SpatialUiLogic.redactPrivateHosts(url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@'))
}

/**
 * In-memory conversation shown by the HUD. Lives only as long as the companion window and is never
 * persisted. The store exposes just the current card, so finished cards are kept here.
 */
class CompanionTranscript(private val maxTurns: Int = 6) {
    private val sealed = ArrayDeque<CompanionTurn>()
    private var live: CompanionTurn? = null
    private var liveTitle: String? = null
    private var syncedFromSession: Boolean = false
    private var lastSyncedTurnIds: List<String> = emptyList()
    private var lastAppliedGeneration: Long = -1L
    private var lastAppliedSequence: Long = -1L
    private val displayTitleOverrides = LinkedHashMap<String, String>()
    private val statusOverrides = LinkedHashMap<String, String>()

    val turns: List<CompanionTurn> get() = sealed.toList() + listOfNotNull(live)

    /**
     * Synchronizes bounded multi-turn history from [CopilotOrchestrator]'s sanitized snapshot.
     * Enforces monotonic `(generation, sequence)` ordering so stale snapshots delivered late on the
     * UI thread can NEVER overwrite a newer/cleared conversation.
     * Turns blocked by FLAG_SECURE or SensitiveScreenGuard never appear in [snapshot.turns]
     * and therefore never enter [sealed] history.
     */
    fun onSessionSnapshot(snapshot: CopilotSessionSnapshot) {
        if (lastAppliedGeneration >= 0L) {
            if (snapshot.generation < lastAppliedGeneration) {
                return
            }
            if (snapshot.generation == lastAppliedGeneration &&
                snapshot.sequence > 0L &&
                snapshot.sequence < lastAppliedSequence
            ) {
                return
            }
        }
        val generationChanged = lastAppliedGeneration >= 0L && snapshot.generation > lastAppliedGeneration
        lastAppliedGeneration = maxOf(lastAppliedGeneration, snapshot.generation)
        if (generationChanged) {
            lastAppliedSequence = snapshot.sequence
            live = null
            liveTitle = null
            displayTitleOverrides.clear()
            statusOverrides.clear()
        } else {
            lastAppliedSequence = maxOf(lastAppliedSequence, snapshot.sequence)
        }

        syncedFromSession = true
        val records = snapshot.turns.takeLast(maxTurns)
        val newIds = records.map { it.turnId }

        val currentLive = live
        val newest = records.lastOrNull()
        if (
            newest != null &&
            currentLive != null &&
            !currentLive.showOpenConsole &&
            !isBlockedOrGuardNotice(currentLive) &&
            (!currentLive.inProgress || snapshot.status == CopilotSessionStatus.IDLE) &&
            matchesRecordedTurn(currentLive, newest)
        ) {
            displayTitleOverrides[newest.turnId] = currentLive.question
            if (!currentLive.inProgress) {
                statusOverrides[newest.turnId] = currentLive.status
            }
            live = null
            liveTitle = null
        }

        if (displayTitleOverrides.isNotEmpty() || statusOverrides.isNotEmpty()) {
            val activeIds = newIds.toHashSet()
            displayTitleOverrides.keys.retainAll(activeIds)
            statusOverrides.keys.retainAll(activeIds)
        }

        sealed.clear()
        for (record in records) {
            sealed.addLast(toCompanionTurn(record))
        }
        lastSyncedTurnIds = newIds
    }

    fun onState(state: CompanionUiState) {
        if (state.panelMode != CompanionPanelMode.STREAMING_RESULT) {
            val finished = live
            live = null
            liveTitle = null
            if (!syncedFromSession) {
                // A scan that turned into a result list or a guard/FLAG_SECURE block has no answer worth keeping.
                if (
                    finished != null &&
                    !isBlockedOrGuardNotice(finished) &&
                    !(state.panelMode == CompanionPanelMode.EXTRACT_ITEMS && finished.inProgress)
                ) {
                    push(if (finished.inProgress) finished.copy(status = "已停止", inProgress = false) else finished)
                }
            }
            return
        }

        val candidate = CompanionTurn(
            question = state.title,
            status = state.statusText,
            body = state.bodyText,
            inProgress = CompanionPresenter.isInProgress(state.statusText),
            showOpenConsole = state.showOpenConsole,
        )

        if (syncedFromSession) {
            if (
                !candidate.inProgress &&
                !candidate.showOpenConsole &&
                !isBlockedOrGuardNotice(candidate) &&
                lastSyncedTurnIds.isNotEmpty() &&
                sealed.isNotEmpty()
            ) {
                val lastTurn = sealed.last()
                val lastId = lastSyncedTurnIds.last()
                if (CopilotHistorySanitizer.sanitize(candidate.body) == lastTurn.body) {
                    displayTitleOverrides[lastId] = candidate.question
                    statusOverrides[lastId] = candidate.status
                    sealed.removeLast()
                    sealed.addLast(lastTurn.copy(question = candidate.question, status = candidate.status))
                    live = null
                    liveTitle = null
                    return
                }
            }
            liveTitle = state.title
            live = candidate
            return
        }

        val current = live
        val sameCard = current != null && liveTitle == state.title
        if (!sameCard) {
            current?.takeIf { !isBlockedOrGuardNotice(it) }?.let { push(it.copy(inProgress = false)) }
            liveTitle = state.title
        }
        live = candidate
    }

    fun clear() {
        sealed.clear()
        live = null
        liveTitle = null
        lastSyncedTurnIds = emptyList()
        displayTitleOverrides.clear()
        statusOverrides.clear()
    }

    private fun toCompanionTurn(record: CopilotTurnRecord): CompanionTurn {
        val app = record.appLabel?.trim()?.takeIf { it.isNotEmpty() }
        val defaultStatus = if (app != null) "回答完成 · $app" else "回答完成"
        return CompanionTurn(
            question = displayTitleOverrides[record.turnId] ?: record.question,
            status = statusOverrides[record.turnId] ?: defaultStatus,
            body = record.answer,
            inProgress = false,
            showOpenConsole = false,
        )
    }

    private fun matchesRecordedTurn(turn: CompanionTurn, record: CopilotTurnRecord): Boolean =
        CopilotHistorySanitizer.sanitize(turn.body) == record.answer

    private fun push(turn: CompanionTurn) {
        if (isBlockedOrGuardNotice(turn)) return
        sealed.addLast(turn)
        while (sealed.size > maxTurns) sealed.removeFirst()
    }

    companion object {
        fun isBlockedOrGuardNotice(turn: CompanionTurn): Boolean {
            val s = turn.status
            return s.contains("敏感页护栏") ||
                s.contains("flag_secure", ignoreCase = true) ||
                s.contains("SENSITIVE_SCREEN_DENIED", ignoreCase = true) ||
                s.contains("已拦截")
        }
    }
}
