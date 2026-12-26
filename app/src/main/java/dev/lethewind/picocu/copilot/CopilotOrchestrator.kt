package dev.lethewind.picocu.copilot

import dev.lethewind.picocu.GuardVerdict
import dev.lethewind.picocu.TreeSnapshotResponse
import dev.lethewind.picocu.UiNodeDto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class WindowCandidate(
    val windowId: Int,
    val packageName: String?,
    val title: String?,
    val active: Boolean = false,
)

data class CapturedScreen(
    val windowId: Int?,
    val packageName: String?,
    val appLabel: String?,
    val sanitizedText: String?,
    val tree: TreeSnapshotResponse? = null,
    val image: EncodedImage? = null,
    val candidateWindows: List<WindowCandidate> = emptyList(),
    val blockedByRuleId: String? = null,
    val blockedReason: String? = null,
    val screenshotFallbackToDisplay: Boolean = false,
)

/**
 * Abstraction over AccessibilityService window capture and tree snapshot extraction.
 * Keeps `dev.lethewind.picocu.copilot` 100% decoupled from root-package Android services.
 */
interface CopilotScreenProvider {
    suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean): CapturedScreen
    suspend fun captureTreeSnapshot(windowId: Int?): TreeSnapshotResponse
    suspend fun getCurrentForegroundPackage(): String?
}

/**
 * Abstraction over SensitiveScreenGuard for pre-capture, post-capture, and per-action checks.
 */
interface CopilotGuardChecker {
    fun checkScreenCapture(windowId: Int?, packageName: String?): GuardVerdict
    fun checkAction(action: ProposedAction, targetNode: UiNodeDto?, packageName: String?): GuardVerdict
}

data class ActionExecutionResult(
    val ok: Boolean,
    val detail: String? = null,
)

/**
 * Abstraction over ActionExecutor for whitelisted Copilot node/scroll/back actions.
 */
interface CopilotActionPerformer {
    suspend fun execute(action: ProposedAction, snapshotId: Long): ActionExecutionResult
}

data class SendPreview(
    val windowId: Int?,
    val packageName: String?,
    val appLabel: String?,
    val backendId: String,
    val backendDisplayName: String,
    val sanitizedText: String?,
    val imageSummary: String?,
    val prompt: String,
    val screenshotFallbackToDisplay: Boolean = false,
    val historyTurnCount: Int = 0,
)

sealed interface PreviewConfirmation {
    data class Approved(val rememberForSession: Boolean = false) : PreviewConfirmation
    data object Cancelled : PreviewConfirmation
}

data class PlannedActionStep(
    val index: Int,
    val action: ProposedAction,
    val risk: ActionRisk,
    val targetLabel: String?,
)

data class ActionPlanPreview(
    val steps: List<PlannedActionStep>,
    val packageName: String?,
)

sealed interface PlanConfirmation {
    data object Approved : PlanConfirmation
    data class Rejected(val reason: String = "User rejected action plan") : PlanConfirmation
}

interface CopilotConfirmationHandler {
    suspend fun confirmSendPreview(preview: SendPreview): PreviewConfirmation
    suspend fun confirmActionPlan(plan: ActionPlanPreview): PlanConfirmation
    suspend fun confirmHighRiskStep(step: PlannedActionStep): Boolean
    suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String): Boolean
}

sealed interface CopilotSessionEvent {
    data class SetupRequired(val message: String) : CopilotSessionEvent
    data class BlockedByGuard(val ruleId: String, val reason: String) : CopilotSessionEvent
    data object PreviewCancelled : CopilotSessionEvent
    data class AnswerDelta(val text: String) : CopilotSessionEvent
    data class AnswerCompleted(val fullText: String, val usage: Usage?) : CopilotSessionEvent
    data class ProposalRejected(val reason: String) : CopilotSessionEvent
    data class StepExecuted(val stepIndex: Int, val action: ProposedAction, val result: ActionExecutionResult) : CopilotSessionEvent
    data class PausedForPackageSwitch(val originalPkg: String, val currentPkg: String) : CopilotSessionEvent
    data class ExecutionHalted(val reason: ExecutionHaltReason, val detail: String) : CopilotSessionEvent
    data class Failed(val code: BackendError, val message: String, val retryable: Boolean = false) : CopilotSessionEvent
}

enum class ExecutionHaltReason {
    COMPLETED,
    ACTIONS_NOT_ALLOWED,
    PLAN_REJECTED,
    FORBIDDEN_BY_GUARD,
    HIGH_RISK_DECLINED,
    PACKAGE_SWITCH_DECLINED,
    STALE_REF,
    NO_PROGRESS,
    CONSECUTIVE_FAILURES,
    MAX_STEPS_EXCEEDED,
    TIMEOUT_EXCEEDED,
    EMERGENCY_STOPPED,
}

data class CopilotAskOptions(
    val prompt: String,
    val preferredWindowId: Int? = null,
    val attachWindow: Boolean = true,
    val includeImage: Boolean = true,
    val allowActions: Boolean = false,
    val history: List<CopilotMessage> = emptyList(),
    val sessionId: String? = null,
    val recordInHistory: Boolean = true,
)

data class CopilotRunSummary(
    val ok: Boolean,
    val fullAnswer: String = "",
    val stepsExecuted: Int = 0,
    val haltReason: ExecutionHaltReason? = null,
    val errorCode: BackendError? = null,
)

/**
 * Full end-to-end orchestrator for the Live Screen Copilot (§5.4 - §5.8):
 * 1. Backend configuration check (zero network/capture if unconfigured -> COP-01).
 * 2. Pre-capture & post-capture SensitiveScreenGuard checks (`Deny` aborts without sending).
 * 3. Send preview confirmation with 5-minute idle session exemption scoped strictly to `(packageName, backendId)`.
 * 4. Streaming [CopilotBackend.ask] with immediate image memory wipe and emergency-stop cancellation.
 * 5. Action proposal whitelist, Guard, risk classification (LOW/MEDIUM/HIGH/FORBIDDEN), plan/step confirmation,
 *    and bounded execution loop (max 12 steps, 120s, max 5 actions/turn, package switch pause,
 *    2 consecutive no-change or failure stops, emergency stop disconnect).
 */
class CopilotOrchestrator(
    private val backendProvider: () -> CopilotBackend?,
    private val screenProvider: CopilotScreenProvider,
    private val guardChecker: CopilotGuardChecker,
    private val actionPerformer: CopilotActionPerformer,
    private val confirmationHandler: CopilotConfirmationHandler,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val requestIdGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private data class SessionGrant(
        val packageName: String,
        val backendId: String,
        var lastUsedMs: Long,
    )

    private val sessionLock = Any()
    private var sessionGrant: SessionGrant? = null

    private data class ActiveRun(
        val sessionBaseKey: String,
        val job: Job,
    )

    private val historyLock = Any()
    private var globalGeneration: Long = 0L
    private var globalClearGeneration: Long = 0L
    private val perSessionGenerations = HashMap<String, Long>()
    private var snapshotGeneration: Long = 0L
    private var snapshotSequence: Long = 0L
    private val sessionHistories = LinkedHashMap<String, ArrayDeque<CopilotTurnRecord>>()
    private val _sessionState = MutableStateFlow(
        CopilotSessionSnapshot(
            sessionId = CopilotSessionSnapshot.DEFAULT_SESSION_ID,
            status = CopilotSessionStatus.IDLE,
            maxTurns = MAX_HISTORY_TURNS,
            updatedAtMs = nowMs(),
            generation = 0L,
            sequence = 0L,
        ),
    )
    private val snapshotListeners = CopyOnWriteArrayList<(CopilotSessionSnapshot) -> Unit>()

    /**
     * Test-only synchronization hook invoked after in-stream and post-stream checks pass,
     * immediately before acquiring [historyLock] in [commitTurnAndSnapshotIfCurrent].
     */
    @Volatile
    internal var onBeforeCommitLockForTest: (() -> Unit)? = null

    /** Read-only observable state & bounded history snapshot for UI wiring. */
    val sessionState: StateFlow<CopilotSessionSnapshot> = _sessionState.asStateFlow()

    fun currentSessionSnapshot(): CopilotSessionSnapshot = _sessionState.value

    fun currentSessionGeneration(): Long = synchronized(historyLock) { globalGeneration }

    fun currentSessionGeneration(sessionId: String): Long = synchronized(historyLock) {
        perSessionGenerations[baseSessionKey(sessionId)] ?: 0L
    }

    fun addSnapshotListener(listener: (CopilotSessionSnapshot) -> Unit) {
        snapshotListeners.addIfAbsent(listener)
    }

    fun removeSnapshotListener(listener: (CopilotSessionSnapshot) -> Unit) {
        snapshotListeners.remove(listener)
    }

    fun getHistory(sessionId: String? = null): List<CopilotTurnRecord> = synchronized(historyLock) {
        val raw = sessionId ?: _sessionState.value.sessionId
        val sid = normalizeSessionKey(raw)
        sessionHistories[sid]?.toList()?.let { return@synchronized it }
        val base = baseSessionKey(sid)
        val expectedKey = formatSessionKey(base, globalClearGeneration, perSessionGenerations[base] ?: 0L)
        sessionHistories[expectedKey]?.toList().orEmpty()
    }

    /**
     * Clears bounded multi-turn history for [sessionId], or all sessions when [sessionId] is null.
     * - When [sessionId] is null (global clear / config switch): increments [globalGeneration] and
     *   [snapshotGeneration], clears all sessions, rotates the active session ID, and cancels any
     *   in-flight request.
     * - When [sessionId] is specified: increments only that session's monotonic generation under
     *   [perSessionGenerations], removes only that session's history, and cancels an in-flight
     *   request only if it belongs to that session—never orphaning or cancelling other sessions.
     */
    fun clearHistory(sessionId: String? = null) {
        var cancelAll = false
        var cancelBaseKey: String? = null
        val nextSnapshot: CopilotSessionSnapshot? = synchronized(historyLock) {
            val current = _sessionState.value
            if (sessionId.isNullOrBlank()) {
                cancelAll = true
                ++globalGeneration
                val newClearGen = ++globalClearGeneration
                perSessionGenerations.clear()
                val newSnapGen = ++snapshotGeneration
                val newSeq = ++snapshotSequence
                sessionHistories.clear()
                val rotatedSessionId = "${CopilotSessionSnapshot.DEFAULT_SESSION_ID}#g$newClearGen"
                val updated = current.copy(
                    sessionId = rotatedSessionId,
                    turns = emptyList(),
                    streamingText = "",
                    lastErrorCode = null,
                    lastErrorMessage = null,
                    blockedRuleId = null,
                    status = if (stopped.get()) CopilotSessionStatus.STOPPED else CopilotSessionStatus.IDLE,
                    emergencyStopped = stopped.get(),
                    maxTurns = MAX_HISTORY_TURNS,
                    updatedAtMs = nowMs(),
                    generation = newSnapGen,
                    sequence = newSeq,
                )
                _sessionState.value = updated
                updated
            } else {
                val sid = normalizeSessionKey(sessionId)
                val baseSid = baseSessionKey(sid)
                cancelBaseKey = baseSid
                val newSessionGen = (perSessionGenerations[baseSid] ?: 0L) + 1L
                perSessionGenerations[baseSid] = newSessionGen
                val keysToRemove = sessionHistories.keys.filter { it == sid || baseSessionKey(it) == baseSid }
                for (k in keysToRemove) {
                    sessionHistories.remove(k)
                }
                val isCurrentSession = current.sessionId == sid || baseSessionKey(current.sessionId) == baseSid
                if (isCurrentSession) {
                    val newSnapGen = ++snapshotGeneration
                    val newSeq = ++snapshotSequence
                    val rotatedSessionId = formatSessionKey(baseSid, globalClearGeneration, newSessionGen)
                    val updated = current.copy(
                        sessionId = rotatedSessionId,
                        turns = emptyList(),
                        streamingText = "",
                        emergencyStopped = stopped.get(),
                        maxTurns = MAX_HISTORY_TURNS,
                        updatedAtMs = nowMs(),
                        generation = newSnapGen,
                        sequence = newSeq,
                    )
                    _sessionState.value = updated
                    updated
                } else {
                    null
                }
            }
        }
        if (cancelAll) {
            activeRun.getAndSet(null)?.job?.cancel(CancellationException("Copilot session cleared"))
        } else if (cancelBaseKey != null) {
            val running = activeRun.get()
            if (running != null && running.sessionBaseKey == cancelBaseKey && activeRun.compareAndSet(running, null)) {
                running.job.cancel(CancellationException("Copilot session '$cancelBaseKey' cleared"))
            }
        }
        if (nextSnapshot != null) {
            notifySnapshotListeners(nextSnapshot)
        }
    }

    /**
     * Invalidates any 5-minute session grant and resets conversation history/generation when the
     * user switches or clears the backend configuration.
     */
    fun resetForConfigChange() {
        clearSessionGrant()
        clearHistory(sessionId = null)
    }

    /**
     * Clears bounded local multi-turn history immediately and, when the active backend is a
     * [WebhookBackend] or [McpBridgeBackend], fires a best-effort background `POST /session/reset`
     * on [scope] without blocking the caller or propagating network errors.
     */
    fun clearHistoryWithRemoteReset(
        scope: CoroutineScope,
        sessionId: String? = null,
        clearAll: Boolean = sessionId.isNullOrBlank(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Job? {
        val activeSid = sessionId ?: _sessionState.value.sessionId
        clearHistory(sessionId)
        val backend = runCatching { backendProvider() }.getOrNull() ?: return null
        if (backend !is WebhookBackend && backend !is McpBridgeBackend) return null
        return scope.launch(ioDispatcher) {
            runCatching {
                backend.resetRemoteSession(sessionId = activeSid, clearAll = clearAll)
            }
        }
    }

    private fun normalizeSessionKey(raw: String?): String {
        val clean = raw?.trim().orEmpty()
        return if (clean.isEmpty()) CopilotSessionSnapshot.DEFAULT_SESSION_ID else clean
    }

    private fun baseSessionKey(raw: String?): String =
        normalizeSessionKey(raw).substringBefore("#g").substringBefore("#s")

    private fun formatSessionKey(baseKey: String, clearGen: Long, sessionGen: Long): String = when {
        clearGen <= 0L && sessionGen <= 0L -> baseKey
        sessionGen <= 0L -> "$baseKey#g$clearGen"
        clearGen <= 0L -> "$baseKey#s$sessionGen"
        else -> "$baseKey#g$clearGen.s$sessionGen"
    }

    private fun resolveSessionKey(
        explicitSessionId: String?,
        packageName: String?,
        clearGen: Long,
        sessionGen: Long,
    ): String {
        val explicit = explicitSessionId?.trim()?.takeIf { it.isNotEmpty() }
        if (explicit != null) return explicit
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() }
        val base = if (pkg != null) "pkg:$pkg" else CopilotSessionSnapshot.DEFAULT_SESSION_ID
        return formatSessionKey(base, clearGen, sessionGen)
    }

    private fun buildHistoryMessagesLocked(sessionId: String): List<CopilotMessage> {
        val turns = sessionHistories[sessionId] ?: return emptyList()
        val out = ArrayList<CopilotMessage>(turns.size * 2)
        for (t in turns) {
            val userContent = if (!t.screenSummary.isNullOrBlank()) {
                "${t.question}\n(context: ${t.screenSummary})"
            } else {
                t.question
            }
            out.add(CopilotMessage(role = "user", content = userContent))
            out.add(CopilotMessage(role = "assistant", content = t.answer))
        }
        return out
    }

    /**
     * Atomically verifies [expectedGlobalGen], [expectedSessionGen], emergency-stop state, and
     * coroutine active state ([isStillActive]) strictly INSIDE [historyLock] before appending a
     * completed turn and publishing the new snapshot. Returns null if the session was cleared,
     * reset, cancelled, or emergency-stopped in flight (dropping the stale turn completely).
     */
    private fun commitTurnAndSnapshotIfCurrent(
        expectedGlobalGen: Long,
        sessionBaseKey: String,
        expectedSessionGen: Long,
        sessionId: String,
        question: String,
        answer: String,
        packageName: String?,
        appLabel: String?,
        sanitizedScreenText: String?,
        includedScreenshot: Boolean,
        recordInHistory: Boolean,
        isStillActive: () -> Boolean,
    ): CopilotSessionSnapshot? {
        val cleanQ = if (recordInHistory) CopilotHistorySanitizer.sanitize(question) else ""
        val cleanA = if (recordInHistory) CopilotHistorySanitizer.sanitize(answer) else ""
        val summary = if (recordInHistory) CopilotHistorySanitizer.summarizeScreen(appLabel, sanitizedScreenText) else null
        val record = if (recordInHistory && cleanQ.isNotEmpty() && cleanA.isNotEmpty()) {
            CopilotTurnRecord(
                turnId = requestIdGenerator(),
                sessionId = sessionId,
                question = cleanQ,
                answer = cleanA,
                packageName = packageName,
                appLabel = appLabel,
                screenSummary = summary,
                includedScreenshot = includedScreenshot,
                timestampMs = nowMs(),
            )
        } else {
            null
        }
        onBeforeCommitLockForTest?.invoke()
        val next = synchronized(historyLock) {
            val currentSessionGen = perSessionGenerations[sessionBaseKey] ?: 0L
            if (
                stopped.get() ||
                !isStillActive() ||
                globalGeneration != expectedGlobalGen ||
                currentSessionGen != expectedSessionGen
            ) {
                return@synchronized null
            }
            val updatedTurns = if (record != null) {
                val deque = sessionHistories.remove(sessionId) ?: ArrayDeque()
                deque.addLast(record)
                while (deque.size > MAX_HISTORY_TURNS) {
                    deque.removeFirst()
                }
                sessionHistories[sessionId] = deque
                while (sessionHistories.size > MAX_HISTORY_SESSIONS) {
                    val oldestKey = sessionHistories.keys.firstOrNull() ?: break
                    sessionHistories.remove(oldestKey)
                }
                deque.toList()
            } else {
                sessionHistories[sessionId]?.toList().orEmpty()
            }
            val snap = _sessionState.value.copy(
                sessionId = sessionId,
                status = CopilotSessionStatus.IDLE,
                activePackageName = packageName,
                activeAppLabel = appLabel,
                turns = updatedTurns,
                streamingText = "",
                lastErrorCode = null,
                lastErrorMessage = null,
                blockedRuleId = null,
                emergencyStopped = stopped.get(),
                maxTurns = MAX_HISTORY_TURNS,
                updatedAtMs = nowMs(),
                generation = snapshotGeneration,
                sequence = ++snapshotSequence,
            )
            _sessionState.value = snap
            snap
        }
        if (next != null) {
            notifySnapshotListeners(next)
        }
        return next
    }

    private fun notifySnapshotListeners(snapshot: CopilotSessionSnapshot) {
        for (listener in snapshotListeners) {
            runCatching { listener(snapshot) }
        }
    }

    private fun updateSnapshot(transform: (CopilotSessionSnapshot) -> CopilotSessionSnapshot) {
        val next = synchronized(historyLock) {
            val updated = transform(_sessionState.value).copy(
                emergencyStopped = stopped.get(),
                maxTurns = MAX_HISTORY_TURNS,
                updatedAtMs = nowMs(),
                generation = snapshotGeneration,
                sequence = ++snapshotSequence,
            )
            _sessionState.value = updated
            updated
        }
        notifySnapshotListeners(next)
    }

    private fun updateSnapshotIfGeneration(
        expectedGlobalGen: Long,
        sessionBaseKey: String,
        expectedSessionGen: Long,
        transform: (CopilotSessionSnapshot) -> CopilotSessionSnapshot,
    ): Boolean {
        val next = synchronized(historyLock) {
            val currentSessionGen = perSessionGenerations[sessionBaseKey] ?: 0L
            if (
                stopped.get() ||
                globalGeneration != expectedGlobalGen ||
                currentSessionGen != expectedSessionGen
            ) {
                return@synchronized null
            }
            val updated = transform(_sessionState.value).copy(
                emergencyStopped = stopped.get(),
                maxTurns = MAX_HISTORY_TURNS,
                updatedAtMs = nowMs(),
                generation = snapshotGeneration,
                sequence = ++snapshotSequence,
            )
            _sessionState.value = updated
            updated
        } ?: return false
        notifySnapshotListeners(next)
        return true
    }

    private val stopped = AtomicBoolean(false)
    private val activeRun = AtomicReference<ActiveRun?>(null)

    fun isEmergencyStopped(): Boolean = stopped.get()

    /**
     * Immediately halts any active backend stream (closing its HTTP socket), bumps the global
     * session generation so no pre-stop in-flight turn can resurrect even after a fast resume,
     * clears any 5-minute session exemption grant, and aborts any in-flight action loop (COP-10).
     */
    fun emergencyStop() {
        stopped.set(true)
        clearSessionGrant()
        CopilotConnectionRegistry.disconnectAll()
        val nextSnapshot = synchronized(historyLock) {
            ++globalGeneration
            val newSnapGen = ++snapshotGeneration
            val newSeq = ++snapshotSequence
            val updated = _sessionState.value.copy(
                status = CopilotSessionStatus.STOPPED,
                streamingText = "",
                emergencyStopped = true,
                maxTurns = MAX_HISTORY_TURNS,
                updatedAtMs = nowMs(),
                generation = newSnapGen,
                sequence = newSeq,
            )
            _sessionState.value = updated
            updated
        }
        activeRun.getAndSet(null)?.job?.cancel(CancellationException("Emergency stopped by wearer"))
        notifySnapshotListeners(nextSnapshot)
    }

    /** Clears the emergency-stop flag after the wearer explicitly resumes on the headset. */
    fun resetEmergencyStop() {
        stopped.set(false)
        updateSnapshot {
            if (it.status == CopilotSessionStatus.STOPPED) {
                it.copy(status = CopilotSessionStatus.IDLE)
            } else {
                it
            }
        }
    }

    fun clearSessionGrant() {
        synchronized(sessionLock) {
            sessionGrant = null
        }
    }

    /**
     * Free-form user question entry point with automatic bounded multi-turn history attachment
     * and strict FLAG_SECURE / SensitiveScreenGuard isolation (blocked screens are never sent
     * and never recorded in history).
     */
    suspend fun askCustom(
        question: String,
        includeScreenshot: Boolean = true,
        preferredWindowId: Int? = null,
        attachWindow: Boolean = true,
        allowActions: Boolean = false,
        sessionId: String? = null,
        onEvent: suspend (CopilotSessionEvent) -> Unit = {},
    ): CopilotRunSummary {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) {
            val msg = "提问内容不能为空"
            onEvent(CopilotSessionEvent.Failed(BackendError.INVALID_CONFIG, msg, retryable = false))
            updateSnapshot {
                it.copy(
                    status = CopilotSessionStatus.ERROR,
                    lastErrorCode = BackendError.INVALID_CONFIG,
                    lastErrorMessage = msg,
                )
            }
            return CopilotRunSummary(ok = false, errorCode = BackendError.INVALID_CONFIG)
        }
        return ask(
            options = CopilotAskOptions(
                prompt = trimmed,
                preferredWindowId = preferredWindowId,
                attachWindow = attachWindow,
                includeImage = includeScreenshot,
                allowActions = allowActions,
                sessionId = sessionId,
                recordInHistory = true,
            ),
            onEvent = onEvent,
        )
    }

    suspend fun ask(
        options: CopilotAskOptions,
        onEvent: suspend (CopilotSessionEvent) -> Unit = {},
    ): CopilotRunSummary {
        if (stopped.get()) {
            onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.EMERGENCY_STOPPED, "Stopped by wearer"))
            updateSnapshot { it.copy(status = CopilotSessionStatus.STOPPED, streamingText = "") }
            return CopilotRunSummary(ok = false, haltReason = ExecutionHaltReason.EMERGENCY_STOPPED, errorCode = BackendError.CANCELLED)
        }

        val explicitBaseKey = options.sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { baseSessionKey(it) }
        val (requestGlobalGen, initialExplicitSessionGen) = synchronized(historyLock) {
            globalGeneration to (explicitBaseKey?.let { perSessionGenerations[it] ?: 0L } ?: 0L)
        }
        var activeSessionBaseKey: String = explicitBaseKey ?: CopilotSessionSnapshot.DEFAULT_SESSION_ID
        var requestSessionGen: Long = initialExplicitSessionGen
        var sessionBound = explicitBaseKey != null
        fun isGenerationStale(): Boolean = synchronized(historyLock) {
            if (globalGeneration != requestGlobalGen) return@synchronized true
            if (sessionBound && (perSessionGenerations[activeSessionBaseKey] ?: 0L) != requestSessionGen) {
                return@synchronized true
            }
            false
        }

        // 1. Check backend configuration FIRST (COP-01: zero network, zero capture)
        val backend = backendProvider()
        if (backend == null) {
            val msg = "尚未配置随行助手后端，请先在设置中配置 OpenAI 兼容、Webhook 或 MCP 后端。"
            onEvent(CopilotSessionEvent.SetupRequired(msg))
            updateSnapshot {
                it.copy(
                    status = CopilotSessionStatus.ERROR,
                    lastErrorCode = BackendError.NOT_CONFIGURED,
                    lastErrorMessage = msg,
                )
            }
            return CopilotRunSummary(ok = false, errorCode = BackendError.NOT_CONFIGURED)
        }

        // 2. Pre-capture guard check (blocked screens MUST NOT be sent or written to history)
        val preVerdict = guardChecker.checkScreenCapture(options.preferredWindowId, null)
        if (preVerdict is GuardVerdict.Deny) {
            onEvent(CopilotSessionEvent.BlockedByGuard(preVerdict.ruleId, preVerdict.reason))
            updateSnapshot {
                it.copy(
                    status = CopilotSessionStatus.BLOCKED,
                    blockedRuleId = preVerdict.ruleId,
                    lastErrorCode = BackendError.SENSITIVE_SCREEN_DENIED,
                    lastErrorMessage = preVerdict.reason,
                    streamingText = "",
                )
            }
            return CopilotRunSummary(ok = false, errorCode = BackendError.SENSITIVE_SCREEN_DENIED)
        }

        // 3. Capture target screen (if requested)
        val captured: CapturedScreen? = if (options.attachWindow) {
            screenProvider.captureTargetScreen(
                preferredWindowId = options.preferredWindowId,
                includeImage = options.includeImage && backend.descriptor.supportsImage,
            )
        } else {
            null
        }

        try {
            if (stopped.get()) {
                onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.EMERGENCY_STOPPED, "Stopped by wearer"))
                updateSnapshot { it.copy(status = CopilotSessionStatus.STOPPED, streamingText = "") }
                return CopilotRunSummary(ok = false, haltReason = ExecutionHaltReason.EMERGENCY_STOPPED, errorCode = BackendError.CANCELLED)
            }

            // 4. Post-capture guard check on actual captured window & package (including FLAG_SECURE block)
            //    Strictly abort without sending AND without writing anything to session history.
            if (captured != null) {
                if (!captured.blockedByRuleId.isNullOrBlank()) {
                    val reason = captured.blockedReason ?: "Sensitive window blocked (${captured.blockedByRuleId})"
                    onEvent(
                        CopilotSessionEvent.BlockedByGuard(
                            ruleId = captured.blockedByRuleId,
                            reason = reason,
                        ),
                    )
                    updateSnapshot {
                        it.copy(
                            status = CopilotSessionStatus.BLOCKED,
                            blockedRuleId = captured.blockedByRuleId,
                            lastErrorCode = BackendError.SENSITIVE_SCREEN_DENIED,
                            lastErrorMessage = reason,
                            streamingText = "",
                        )
                    }
                    return CopilotRunSummary(ok = false, errorCode = BackendError.SENSITIVE_SCREEN_DENIED)
                }
                val postVerdict = guardChecker.checkScreenCapture(captured.windowId, captured.packageName)
                if (postVerdict is GuardVerdict.Deny) {
                    onEvent(CopilotSessionEvent.BlockedByGuard(postVerdict.ruleId, postVerdict.reason))
                    updateSnapshot {
                        it.copy(
                            status = CopilotSessionStatus.BLOCKED,
                            blockedRuleId = postVerdict.ruleId,
                            lastErrorCode = BackendError.SENSITIVE_SCREEN_DENIED,
                            lastErrorMessage = postVerdict.reason,
                            streamingText = "",
                        )
                    }
                    return CopilotRunSummary(ok = false, errorCode = BackendError.SENSITIVE_SCREEN_DENIED)
                }
            }

            // 5. Compute session key & bounded history BEFORE send preview so preview explicitly
            //    discloses attached history turn count (P2-7)
            val pkg = captured?.packageName
            val resolvedBaseKey = explicitBaseKey
                ?: if (!pkg.isNullOrBlank()) "pkg:${pkg.trim()}" else CopilotSessionSnapshot.DEFAULT_SESSION_ID
            var effectiveSessionId = resolvedBaseKey
            var effectiveHistory: List<CopilotMessage> = emptyList()
            var existingTurns: List<CopilotTurnRecord> = emptyList()
            val generationInvalidBeforePreview = synchronized(historyLock) {
                if (globalGeneration != requestGlobalGen) {
                    return@synchronized true
                }
                val currentSessionGen = perSessionGenerations[resolvedBaseKey] ?: 0L
                if (explicitBaseKey != null && currentSessionGen != initialExplicitSessionGen) {
                    return@synchronized true
                }
                activeSessionBaseKey = resolvedBaseKey
                requestSessionGen = currentSessionGen
                sessionBound = true
                effectiveSessionId = resolveSessionKey(options.sessionId, pkg, globalClearGeneration, currentSessionGen)
                effectiveHistory = if (options.history.isNotEmpty()) {
                    options.history.takeLast(MAX_HISTORY_TURNS * 2)
                } else if (options.recordInHistory) {
                    buildHistoryMessagesLocked(effectiveSessionId)
                } else {
                    emptyList()
                }
                existingTurns = sessionHistories[effectiveSessionId]?.toList().orEmpty()
                false
            }
            if (stopped.get() || generationInvalidBeforePreview || isGenerationStale()) {
                return CopilotRunSummary(ok = false, errorCode = BackendError.CANCELLED)
            }
            val historyTurnCount = if (effectiveHistory.isEmpty()) 0 else maxOf(1, effectiveHistory.size / 2)

            // Preview confirmation (unless valid 5-min session exemption for exact same pkg + backend
            // and NOT falling back to full-display capture which may include surrounding windows)
            val fallbackToDisplay = captured?.screenshotFallbackToDisplay == true
            val bypassConfirmation = pkg != null && !fallbackToDisplay && hasValidSessionGrant(pkg, backend.descriptor.id)
            if (!bypassConfirmation) {
                val preview = SendPreview(
                    windowId = captured?.windowId,
                    packageName = pkg,
                    appLabel = captured?.appLabel,
                    backendId = backend.descriptor.id,
                    backendDisplayName = backend.descriptor.displayName,
                    sanitizedText = captured?.sanitizedText,
                    imageSummary = captured?.image?.summary(),
                    prompt = options.prompt,
                    screenshotFallbackToDisplay = fallbackToDisplay,
                    historyTurnCount = historyTurnCount,
                )
                when (val conf = confirmationHandler.confirmSendPreview(preview)) {
                    is PreviewConfirmation.Cancelled -> {
                        onEvent(CopilotSessionEvent.PreviewCancelled)
                        updateSnapshotIfGeneration(requestGlobalGen, activeSessionBaseKey, requestSessionGen) {
                            it.copy(status = CopilotSessionStatus.IDLE, streamingText = "")
                        }
                        return CopilotRunSummary(ok = false, errorCode = BackendError.CANCELLED)
                    }
                    is PreviewConfirmation.Approved -> {
                        if (stopped.get() || isGenerationStale()) {
                            return CopilotRunSummary(ok = false, errorCode = BackendError.CANCELLED)
                        }
                        if (conf.rememberForSession && pkg != null) {
                            recordSessionGrant(pkg, backend.descriptor.id)
                        }
                    }
                }
            }

            if (stopped.get() || isGenerationStale()) {
                return CopilotRunSummary(ok = false, errorCode = BackendError.CANCELLED)
            }

            val allowedActions = if (options.allowActions && backend.descriptor.supportsActions) {
                ProposedActionType.ALL
            } else {
                emptySet()
            }

            updateSnapshotIfGeneration(requestGlobalGen, activeSessionBaseKey, requestSessionGen) {
                it.copy(
                    sessionId = effectiveSessionId,
                    status = CopilotSessionStatus.ASKING,
                    activePackageName = pkg,
                    activeAppLabel = captured?.appLabel,
                    turns = existingTurns,
                    streamingText = "",
                    lastErrorCode = null,
                    lastErrorMessage = null,
                    blockedRuleId = null,
                )
            }

            val request = CopilotRequest(
                requestId = requestIdGenerator(),
                prompt = options.prompt,
                image = captured?.image,
                screenText = captured?.sanitizedText,
                appLabel = captured?.appLabel,
                packageName = pkg,
                history = effectiveHistory,
                allowedActions = allowedActions,
                sessionId = effectiveSessionId,
            )

            // 6. Stream backend response under cancellable activeRun for instant emergency stop (COP-10)
            val answerBuilder = StringBuilder()
            var proposedActions: List<ProposedAction> = emptyList()
            var failedEvent: CopilotEvent.Failed? = null
            var completedUsage: Usage? = null

            try {
                coroutineScope {
                    val streamJob = launch(start = CoroutineStart.LAZY) {
                        backend.ask(request).collect { event ->
                            if (stopped.get()) {
                                throw CancellationException("Emergency stopped during stream")
                            }
                            if (isGenerationStale()) {
                                throw CancellationException("Copilot session cleared during stream")
                            }
                            when (event) {
                                is CopilotEvent.TextDelta -> {
                                    answerBuilder.append(event.text)
                                    val partial = answerBuilder.toString()
                                    if (updateSnapshotIfGeneration(requestGlobalGen, activeSessionBaseKey, requestSessionGen) {
                                            it.copy(
                                                status = CopilotSessionStatus.STREAMING,
                                                streamingText = partial,
                                            )
                                        }
                                    ) {
                                        onEvent(CopilotSessionEvent.AnswerDelta(event.text))
                                    }
                                }
                                is CopilotEvent.Actions -> {
                                    if (event.items.size > MAX_ACTIONS_PER_TURN) {
                                        failedEvent = CopilotEvent.Failed(
                                            BackendError.PROPOSAL_REJECTED,
                                            "Model proposed ${event.items.size} actions, exceeding max $MAX_ACTIONS_PER_TURN per turn",
                                        )
                                        onEvent(CopilotSessionEvent.ProposalRejected(failedEvent!!.message))
                                    } else {
                                        proposedActions = event.items
                                    }
                                }
                                is CopilotEvent.Completed -> {
                                    completedUsage = event.usage
                                }
                                is CopilotEvent.Failed -> {
                                    failedEvent = event
                                    if (event.code == BackendError.PROPOSAL_REJECTED) {
                                        onEvent(CopilotSessionEvent.ProposalRejected(event.message))
                                    } else {
                                        onEvent(CopilotSessionEvent.Failed(event.code, event.message, event.retryable))
                                    }
                                }
                            }
                        }
                    }
                    val runHandle = ActiveRun(activeSessionBaseKey, streamJob)
                    activeRun.set(runHandle)
                    try {
                        if (stopped.get() || isGenerationStale()) {
                            streamJob.cancel(CancellationException("Cancelled before stream start"))
                        } else {
                            streamJob.start()
                        }
                        streamJob.join()
                    } finally {
                        activeRun.compareAndSet(runHandle, null)
                    }
                }
            } catch (ce: CancellationException) {
                if (stopped.get()) {
                    onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.EMERGENCY_STOPPED, "Stopped during streaming"))
                    updateSnapshot { it.copy(status = CopilotSessionStatus.STOPPED, streamingText = "") }
                    return CopilotRunSummary(
                        ok = false,
                        fullAnswer = answerBuilder.toString(),
                        haltReason = ExecutionHaltReason.EMERGENCY_STOPPED,
                        errorCode = BackendError.CANCELLED,
                    )
                }
                if (isGenerationStale()) {
                    // Cleared or config-switched mid-stream: never write to history or overwrite cleared state
                    return CopilotRunSummary(
                        ok = false,
                        fullAnswer = "",
                        errorCode = BackendError.CANCELLED,
                    )
                }
                // External cancellation: clear streaming text without writing partial turn to history
                updateSnapshotIfGeneration(requestGlobalGen, activeSessionBaseKey, requestSessionGen) {
                    it.copy(status = CopilotSessionStatus.IDLE, streamingText = "")
                }
                throw ce
            }

            if (stopped.get()) {
                onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.EMERGENCY_STOPPED, "Stopped by wearer"))
                updateSnapshot { it.copy(status = CopilotSessionStatus.STOPPED, streamingText = "") }
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = answerBuilder.toString(),
                    haltReason = ExecutionHaltReason.EMERGENCY_STOPPED,
                    errorCode = BackendError.CANCELLED,
                )
            }

            if (isGenerationStale()) {
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = "",
                    errorCode = BackendError.CANCELLED,
                )
            }

            val err = failedEvent
            if (err != null) {
                updateSnapshotIfGeneration(requestGlobalGen, activeSessionBaseKey, requestSessionGen) {
                    it.copy(
                        status = CopilotSessionStatus.ERROR,
                        lastErrorCode = err.code,
                        lastErrorMessage = err.message,
                        streamingText = "",
                    )
                }
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = answerBuilder.toString(),
                    errorCode = err.code,
                )
            }

            val fullAnswer = answerBuilder.toString()
            val callContext = currentCoroutineContext()
            val committed = commitTurnAndSnapshotIfCurrent(
                expectedGlobalGen = requestGlobalGen,
                sessionBaseKey = activeSessionBaseKey,
                expectedSessionGen = requestSessionGen,
                sessionId = effectiveSessionId,
                question = options.prompt,
                answer = fullAnswer,
                packageName = pkg,
                appLabel = captured?.appLabel,
                sanitizedScreenText = captured?.sanitizedText,
                includedScreenshot = captured?.image != null,
                recordInHistory = options.recordInHistory && fullAnswer.isNotBlank(),
                isStillActive = { callContext.isActive },
            )
            if (committed == null) {
                // Generation changed, cancelled, or emergency stopped before commit -> discard without resurrecting
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = "",
                    errorCode = BackendError.CANCELLED,
                )
            }
            onEvent(CopilotSessionEvent.AnswerCompleted(fullAnswer, completedUsage))

            if (proposedActions.isEmpty()) {
                return CopilotRunSummary(ok = true, fullAnswer = fullAnswer, haltReason = ExecutionHaltReason.COMPLETED)
            }

            // 7. Execute proposed actions with full guardrails
            if (!options.allowActions) {
                onEvent(
                    CopilotSessionEvent.ExecutionHalted(
                        ExecutionHaltReason.ACTIONS_NOT_ALLOWED,
                        "Actions are disabled for this prompt; proposed actions were not executed",
                    ),
                )
                return CopilotRunSummary(
                    ok = true,
                    fullAnswer = fullAnswer,
                    stepsExecuted = 0,
                    haltReason = ExecutionHaltReason.ACTIONS_NOT_ALLOWED,
                )
            }

            return executeActionPlan(
                actions = proposedActions,
                originPackage = pkg,
                windowId = captured?.windowId,
                initialTree = captured?.tree,
                fullAnswer = fullAnswer,
                onEvent = onEvent,
            )
        } finally {
            // Always zeroize screenshot bytes in memory as soon as request completes or fails
            captured?.image?.clear()
        }
    }

    /**
     * Executes a single or multi-turn batch of proposed actions under strict §5.8 guardrails.
     */
    suspend fun executeActionPlan(
        actions: List<ProposedAction>,
        originPackage: String?,
        windowId: Int?,
        initialTree: TreeSnapshotResponse? = null,
        fullAnswer: String = "",
        alreadyExecutedSteps: Int = 0,
        taskStartedMs: Long = nowMs(),
        onEvent: suspend (CopilotSessionEvent) -> Unit = {},
    ): CopilotRunSummary {
        if (actions.size > MAX_ACTIONS_PER_TURN) {
            val msg = "Action batch size (${actions.size}) exceeds max $MAX_ACTIONS_PER_TURN per turn"
            onEvent(CopilotSessionEvent.ProposalRejected(msg))
            return CopilotRunSummary(ok = false, fullAnswer = fullAnswer, errorCode = BackendError.PROPOSAL_REJECTED)
        }

        var currentTree = initialTree ?: screenProvider.captureTreeSnapshot(windowId)
        val plannedSteps = ArrayList<PlannedActionStep>(actions.size)

        for ((idx, action) in actions.withIndex()) {
            val targetNode = action.ref?.let { findNodeByRef(currentTree, it) }
            val targetLabel = describeNodeLabel(targetNode)
            val guardVerdict = guardChecker.checkAction(action, targetNode, originPackage)
            val risk = ActionRiskClassifier.classify(
                action = action,
                targetLabel = targetLabel,
                guardDenied = guardVerdict is GuardVerdict.Deny,
            )
            plannedSteps.add(PlannedActionStep(idx, action, risk, targetLabel))
        }

        // Guard Deny (FORBIDDEN) cannot be overridden by user confirmation
        val forbidden = plannedSteps.firstOrNull { it.risk == ActionRisk.FORBIDDEN }
        if (forbidden != null) {
            onEvent(
                CopilotSessionEvent.ExecutionHalted(
                    ExecutionHaltReason.FORBIDDEN_BY_GUARD,
                    "Step ${forbidden.index} (${forbidden.action.type.wireName}) forbidden by SensitiveScreenGuard",
                ),
            )
            return CopilotRunSummary(
                ok = false,
                fullAnswer = fullAnswer,
                stepsExecuted = 0,
                haltReason = ExecutionHaltReason.FORBIDDEN_BY_GUARD,
                errorCode = BackendError.SENSITIVE_SCREEN_DENIED,
            )
        }

        // Require explicit plan approval before executing ANY action (COP-07)
        val planConfirmation = confirmationHandler.confirmActionPlan(
            ActionPlanPreview(steps = plannedSteps, packageName = originPackage),
        )
        if (planConfirmation is PlanConfirmation.Rejected) {
            onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.PLAN_REJECTED, planConfirmation.reason))
            return CopilotRunSummary(
                ok = false,
                fullAnswer = fullAnswer,
                stepsExecuted = 0,
                haltReason = ExecutionHaltReason.PLAN_REJECTED,
            )
        }

        var executedCount = 0
        var totalSteps = alreadyExecutedSteps
        var consecutiveNoChange = 0
        var consecutiveFailures = 0
        var prevFingerprint = fingerprintTree(currentTree)
        var activeOriginPkg = originPackage

        for (step in plannedSteps) {
            if (stopped.get()) {
                onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.EMERGENCY_STOPPED, "Emergency stopped before step ${step.index}"))
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = fullAnswer,
                    stepsExecuted = executedCount,
                    haltReason = ExecutionHaltReason.EMERGENCY_STOPPED,
                    errorCode = BackendError.CANCELLED,
                )
            }

            if (totalSteps >= MAX_STEPS_PER_TASK) {
                onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.MAX_STEPS_EXCEEDED, "Reached max $MAX_STEPS_PER_TASK steps per task"))
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = fullAnswer,
                    stepsExecuted = executedCount,
                    haltReason = ExecutionHaltReason.MAX_STEPS_EXCEEDED,
                )
            }

            if (nowMs() - taskStartedMs > MAX_TASK_DURATION_MS) {
                onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.TIMEOUT_EXCEEDED, "Exceeded ${MAX_TASK_DURATION_MS / 1000}s task time limit"))
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = fullAnswer,
                    stepsExecuted = executedCount,
                    haltReason = ExecutionHaltReason.TIMEOUT_EXCEEDED,
                    errorCode = BackendError.TIMEOUT,
                )
            }

            // Package binding check (COP-09)
            val foregroundPkg = screenProvider.getCurrentForegroundPackage()
            if (activeOriginPkg != null && foregroundPkg != null && foregroundPkg != activeOriginPkg) {
                onEvent(CopilotSessionEvent.PausedForPackageSwitch(activeOriginPkg, foregroundPkg))
                val allowContinue = confirmationHandler.confirmPackageSwitch(activeOriginPkg, foregroundPkg)
                if (!allowContinue) {
                    onEvent(
                        CopilotSessionEvent.ExecutionHalted(
                            ExecutionHaltReason.PACKAGE_SWITCH_DECLINED,
                            "Foreground package switched from $activeOriginPkg to $foregroundPkg",
                        ),
                    )
                    return CopilotRunSummary(
                        ok = false,
                        fullAnswer = fullAnswer,
                        stepsExecuted = executedCount,
                        haltReason = ExecutionHaltReason.PACKAGE_SWITCH_DECLINED,
                    )
                }
                activeOriginPkg = foregroundPkg
            }

            // Re-validate ref against current snapshot & re-check guard
            val action = step.action
            val currentTargetNode = if (action.ref != null) {
                if (action.snapshotId != null && action.snapshotId != currentTree.snapshotId) {
                    onEvent(
                        CopilotSessionEvent.ExecutionHalted(
                            ExecutionHaltReason.STALE_REF,
                            "Step ${step.index} snapshotId=${action.snapshotId} does not match current snapshot ${currentTree.snapshotId}",
                        ),
                    )
                    return CopilotRunSummary(
                        ok = false,
                        fullAnswer = fullAnswer,
                        stepsExecuted = executedCount,
                        haltReason = ExecutionHaltReason.STALE_REF,
                    )
                }
                findNodeByRef(currentTree, action.ref)
                    ?: run {
                        onEvent(
                            CopilotSessionEvent.ExecutionHalted(
                                ExecutionHaltReason.STALE_REF,
                                "Step ${step.index} ref '${action.ref}' not found in current snapshot ${currentTree.snapshotId}",
                            ),
                        )
                        return CopilotRunSummary(
                            ok = false,
                            fullAnswer = fullAnswer,
                            stepsExecuted = executedCount,
                            haltReason = ExecutionHaltReason.STALE_REF,
                        )
                    }
            } else {
                null
            }

            val liveGuard = guardChecker.checkAction(action, currentTargetNode, activeOriginPkg)
            if (liveGuard is GuardVerdict.Deny) {
                onEvent(
                    CopilotSessionEvent.ExecutionHalted(
                        ExecutionHaltReason.FORBIDDEN_BY_GUARD,
                        "Guard denied step ${step.index}: ${liveGuard.ruleId}",
                    ),
                )
                return CopilotRunSummary(
                    ok = false,
                    fullAnswer = fullAnswer,
                    stepsExecuted = executedCount,
                    haltReason = ExecutionHaltReason.FORBIDDEN_BY_GUARD,
                    errorCode = BackendError.SENSITIVE_SCREEN_DENIED,
                )
            }

            val liveRisk = ActionRiskClassifier.classify(
                action = action,
                targetLabel = describeNodeLabel(currentTargetNode) ?: step.targetLabel,
                guardDenied = false,
            )
            if (liveRisk == ActionRisk.HIGH) {
                val confirmed = confirmationHandler.confirmHighRiskStep(step.copy(risk = liveRisk))
                if (!confirmed) {
                    onEvent(
                        CopilotSessionEvent.ExecutionHalted(
                            ExecutionHaltReason.HIGH_RISK_DECLINED,
                            "User declined high-risk step ${step.index}",
                        ),
                    )
                    return CopilotRunSummary(
                        ok = false,
                        fullAnswer = fullAnswer,
                        stepsExecuted = executedCount,
                        haltReason = ExecutionHaltReason.HIGH_RISK_DECLINED,
                    )
                }
            }

            val execResult = actionPerformer.execute(action, currentTree.snapshotId)
            executedCount++
            totalSteps++
            onEvent(CopilotSessionEvent.StepExecuted(step.index, action, execResult))

            if (!execResult.ok) {
                consecutiveFailures++
                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                    onEvent(
                        CopilotSessionEvent.ExecutionHalted(
                            ExecutionHaltReason.CONSECUTIVE_FAILURES,
                            "Stopped after $consecutiveFailures consecutive action failures",
                        ),
                    )
                    return CopilotRunSummary(
                        ok = false,
                        fullAnswer = fullAnswer,
                        stepsExecuted = executedCount,
                        haltReason = ExecutionHaltReason.CONSECUTIVE_FAILURES,
                    )
                }
            } else {
                consecutiveFailures = 0
            }

            // Re-fetch tree after each step to check progress and update snapshotId
            currentTree = screenProvider.captureTreeSnapshot(windowId)
            val nextFingerprint = fingerprintTree(currentTree)
            if (nextFingerprint == prevFingerprint) {
                consecutiveNoChange++
                if (consecutiveNoChange >= MAX_CONSECUTIVE_NO_CHANGE) {
                    onEvent(
                        CopilotSessionEvent.ExecutionHalted(
                            ExecutionHaltReason.NO_PROGRESS,
                            "Stopped after $consecutiveNoChange consecutive steps with no UI change",
                        ),
                    )
                    return CopilotRunSummary(
                        ok = false,
                        fullAnswer = fullAnswer,
                        stepsExecuted = executedCount,
                        haltReason = ExecutionHaltReason.NO_PROGRESS,
                    )
                }
            } else {
                consecutiveNoChange = 0
                prevFingerprint = nextFingerprint
            }
        }

        onEvent(CopilotSessionEvent.ExecutionHalted(ExecutionHaltReason.COMPLETED, "Executed $executedCount steps"))
        return CopilotRunSummary(
            ok = true,
            fullAnswer = fullAnswer,
            stepsExecuted = executedCount,
            haltReason = ExecutionHaltReason.COMPLETED,
        )
    }

    private fun hasValidSessionGrant(packageName: String, backendId: String): Boolean {
        synchronized(sessionLock) {
            val grant = sessionGrant ?: return false
            val now = nowMs()
            if (now - grant.lastUsedMs > SESSION_CONFIRM_TTL_MS) {
                sessionGrant = null
                return false
            }
            if (grant.packageName == packageName && grant.backendId == backendId) {
                grant.lastUsedMs = now
                return true
            }
            return false
        }
    }

    private fun recordSessionGrant(packageName: String, backendId: String) {
        synchronized(sessionLock) {
            sessionGrant = SessionGrant(packageName = packageName, backendId = backendId, lastUsedMs = nowMs())
        }
    }

    private fun findNodeByRef(tree: TreeSnapshotResponse, ref: String): UiNodeDto? {
        val norm = if (ref.startsWith("@")) ref else "@$ref"
        fun walk(node: UiNodeDto): UiNodeDto? {
            if (node.ref == norm) return node
            for (c in node.children) {
                val found = walk(c)
                if (found != null) return found
            }
            return null
        }
        for (win in tree.windows) {
            val root = win.root ?: continue
            val found = walk(root)
            if (found != null) return found
        }
        return null
    }

    private fun describeNodeLabel(node: UiNodeDto?): String? {
        if (node == null) return null
        return listOfNotNull(node.text, node.contentDescription, node.hint, node.viewId)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" | ")
            .ifEmpty { null }
    }

    private fun fingerprintTree(tree: TreeSnapshotResponse): String {
        val sb = StringBuilder()
        fun walk(node: UiNodeDto) {
            sb.append(node.ref)
                .append('|').append(node.packageName.orEmpty())
                .append('|').append(node.text.orEmpty())
                .append('|').append(node.contentDescription.orEmpty())
                .append('|').append(node.bounds.left).append(',').append(node.bounds.top)
                .append(',').append(node.bounds.right).append(',').append(node.bounds.bottom)
                .append('|').append(node.checked).append('|').append(node.selected)
                .append('\n')
            for (child in node.children) walk(child)
        }
        for (w in tree.windows) {
            sb.append("W:").append(w.window.id).append(':').append(w.window.packageName.orEmpty()).append('\n')
            w.root?.let { walk(it) }
        }
        return sb.toString()
    }

    companion object {
        const val SESSION_CONFIRM_TTL_MS: Long = 5 * 60 * 1000L // 5 minutes
        const val MAX_STEPS_PER_TASK: Int = 12
        const val MAX_TASK_DURATION_MS: Long = 120_000L
        const val MAX_ACTIONS_PER_TURN: Int = ProposedActionParser.MAX_ACTIONS_PER_TURN
        const val MAX_CONSECUTIVE_NO_CHANGE: Int = 2
        const val MAX_CONSECUTIVE_FAILURES: Int = 2
        const val MAX_HISTORY_TURNS: Int = CopilotSessionSnapshot.DEFAULT_MAX_HISTORY_TURNS
        const val MAX_HISTORY_SESSIONS: Int = 32
    }
}
