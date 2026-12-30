package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.lethewind.picocu.copilot.ActionExecutionResult
import dev.lethewind.picocu.copilot.ActionPlanPreview
import dev.lethewind.picocu.copilot.CapturedScreen
import dev.lethewind.picocu.copilot.ClipboardOutbox
import dev.lethewind.picocu.copilot.CopilotActionPerformer
import dev.lethewind.picocu.copilot.CopilotAskOptions
import dev.lethewind.picocu.copilot.CopilotConfigRepository
import dev.lethewind.picocu.copilot.CopilotConfirmationHandler
import dev.lethewind.picocu.copilot.CopilotGuardChecker
import dev.lethewind.picocu.copilot.CopilotOrchestrator
import dev.lethewind.picocu.copilot.CopilotPreset
import dev.lethewind.picocu.copilot.CopilotPresets
import dev.lethewind.picocu.copilot.CopilotScreenProvider
import dev.lethewind.picocu.copilot.CopilotSessionEvent
import dev.lethewind.picocu.copilot.EncodedImage
import dev.lethewind.picocu.copilot.EnqueueResult
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.OutboxAckRequest
import dev.lethewind.picocu.copilot.PlanConfirmation
import dev.lethewind.picocu.copilot.PlannedActionStep
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.ProposedAction
import dev.lethewind.picocu.copilot.ProposedActionType
import dev.lethewind.picocu.copilot.ScreenExtractor
import dev.lethewind.picocu.copilot.SendPreview
import dev.lethewind.picocu.copilot.WindowCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight descriptor of a resolved `@ref` target used by [ActionGuardResolver] so
 * window-binding and SystemUI ScreenCapture checks can be directly unit-tested on JVM.
 */
data class ResolvedRefTarget(
    val windowId: Int,
    val packageName: String? = null,
    val viewId: String? = null,
    val contentDescription: String? = null,
)

sealed interface ActionGuardResolution {
    data class Valid(val guardRequest: GuardRequest) : ActionGuardResolution
    data class Reject(val status: Int, val errorCode: String, val message: String) : ActionGuardResolution
}

internal fun screenshotErrorResponse(json: Json, outcome: ScreenshotOutcome.Error): HttpResponse {
    val (status, body) = when (outcome) {
        is ScreenshotOutcome.InvalidRequest -> 400 to ErrorResponse(
            error = outcome.error, code = 400, errorCode = outcome.errorCode, retryable = false,
        )
        is ScreenshotOutcome.SensitiveBlocked -> 403 to ErrorResponse(
            // Guard details can include sensitive window facts. Only expose the fixed platform diagnostic.
            error = when {
                outcome.screenshotCode == ScreenshotCapture.ERROR_SECURE_WINDOW -> outcome.error
                outcome.ruleId == SensitiveScreenGuard.RULE_WINDOW_UNKNOWN ->
                    "Cannot verify screenshot target. Run pico-cu windows and check --window or --display."
                else -> "Blocked by SensitiveScreenGuard (rule=${outcome.ruleId})"
            },
            code = 403, errorCode = "SENSITIVE_SCREEN_BLOCKED", ruleId = outcome.ruleId,
            retryable = false, screenshotCode = outcome.screenshotCode,
        )
        is ScreenshotOutcome.Failure -> {
            val status = when (outcome.issue) {
                ScreenshotIssue.INTERVAL_TIME_SHORT -> 429
                ScreenshotIssue.NO_ACCESSIBILITY_ACCESS, ScreenshotIssue.SECURITY_EXCEPTION -> 403
                ScreenshotIssue.TIMEOUT -> 504
                ScreenshotIssue.INVALID_WINDOW, ScreenshotIssue.INVALID_DISPLAY,
                ScreenshotIssue.WINDOW_REQUIRED, ScreenshotIssue.UNSUPPORTED_API -> 400
                else -> 500
            }
            status to ErrorResponse(
                error = outcome.error, code = outcome.code, errorCode = outcome.errorCode, retryable = outcome.retryable,
            )
        }
    }
    return HttpResponse.json(status, json.encodeToString(body))
}

/**
 * Pure-Kotlin resolver mapping an [ActionRequest] to a [GuardRequest].
 * Enforces P1-ref-window:
 * - Whenever a query specifies `@ref`, the resolved reference's ACTUAL `windowId` is authoritative.
 * - If the request explicitly specifies a conflicting `windowId`, the action is rejected with HTTP 400.
 * - SystemUI ScreenCapture buttons targeted via `@ref` are also caught as `SCREENSHOT_DISPLAY`.
 */
object ActionGuardResolver {
    fun resolve(
        actionReq: ActionRequest,
        refLookup: (ref: String, snapshotId: Long?) -> ResolvedRefTarget?,
    ): ActionGuardResolution {
        val type = actionReq.type.lowercase()
        return when (type) {
            "global" -> {
                val op = GlobalAction.resolve(actionReq)?.guard ?: return ActionGuardResolution.Reject(
                    400, "UNSUPPORTED_GLOBAL_ACTION", "Unsupported global action. Raw hardware keycodes require ADB.",
                )
                ActionGuardResolution.Valid(
                    GuardRequest(
                        operation = op,
                        targetDisplayId = if (op == GuardOperation.SCREENSHOT_DISPLAY) actionReq.displayId else null,
                    ),
                )
            }
            "tap", "double_tap", "long_press" -> {
                val pts = if (actionReq.x != null && actionReq.y != null) {
                    listOf(actionReq.x to actionReq.y)
                } else {
                    emptyList()
                }
                ActionGuardResolution.Valid(
                    GuardRequest(GuardOperation.GESTURE, targetDisplayId = actionReq.displayId, points = pts),
                )
            }
            "swipe", "drag" -> {
                val pts = if (actionReq.x1 != null && actionReq.y1 != null && actionReq.x2 != null && actionReq.y2 != null) {
                    SensitiveScreenGuard.sampleLinePoints(actionReq.x1, actionReq.y1, actionReq.x2, actionReq.y2)
                } else {
                    emptyList()
                }
                ActionGuardResolution.Valid(
                    GuardRequest(GuardOperation.GESTURE, targetDisplayId = actionReq.displayId, points = pts),
                )
            }
            "pinch" -> {
                val pts = if (actionReq.cx != null && actionReq.cy != null) {
                    val r1 = (actionReq.startRadius ?: 150f).coerceAtLeast(10f)
                    val r2 = (actionReq.endRadius ?: 300f).coerceAtLeast(10f)
                    SensitiveScreenGuard.sampleLinePoints(actionReq.cx - r1, actionReq.cy, actionReq.cx - r2, actionReq.cy) +
                        SensitiveScreenGuard.sampleLinePoints(actionReq.cx + r1, actionReq.cy, actionReq.cx + r2, actionReq.cy)
                } else {
                    emptyList()
                }
                ActionGuardResolution.Valid(
                    GuardRequest(GuardOperation.GESTURE, targetDisplayId = actionReq.displayId, points = pts),
                )
            }
            "set_text", "type", "input" -> {
                resolveNodeActionGuard(actionReq.query, GuardOperation.SET_TEXT, refLookup)
            }
            else -> {
                resolveNodeActionGuard(actionReq.query, GuardOperation.CLICK, refLookup)
            }
        }
    }

    private fun resolveNodeActionGuard(
        q: NodeQuery?,
        op: GuardOperation,
        refLookup: (ref: String, snapshotId: Long?) -> ResolvedRefTarget?,
    ): ActionGuardResolution {
        val refStr = q?.ref?.trim()?.takeIf { it.isNotEmpty() }
        val resolvedRef = if (refStr != null) refLookup(refStr, q.snapshotId) else null

        if (refStr != null && resolvedRef != null) {
            if (q.windowId != null && q.windowId != resolvedRef.windowId) {
                return ActionGuardResolution.Reject(
                    status = 400,
                    errorCode = "REF_WINDOW_MISMATCH",
                    message = "Requested windowId=${q.windowId} conflicts with @ref '$refStr' actual windowId=${resolvedRef.windowId}",
                )
            }
        }

        // Guard GRD-10: clicking PICO SystemUI ScreenCapture button (by selector OR @ref) is a display screenshot
        if (op == GuardOperation.CLICK && isSystemUiScreenCaptureTarget(q, resolvedRef)) {
            return ActionGuardResolution.Valid(GuardRequest(GuardOperation.SCREENSHOT_DISPLAY))
        }

        return if (refStr != null) {
            // Authoritative window/package from resolved @ref (NEVER caller-supplied q.windowId)
            ActionGuardResolution.Valid(
                GuardRequest(
                    operation = op,
                    targetWindowId = resolvedRef?.windowId,
                    targetPackage = resolvedRef?.packageName,
                ),
            )
        } else {
            ActionGuardResolution.Valid(
                GuardRequest(
                    operation = op,
                    targetWindowId = q?.windowId,
                    targetPackage = q?.pkg,
                ),
            )
        }
    }

    private fun isSystemUiScreenCaptureTarget(q: NodeQuery?, ref: ResolvedRefTarget?): Boolean {
        val pkg = ref?.packageName ?: q?.pkg
        if (!pkg.equals("com.picoxr.systemui", ignoreCase = true)) return false
        val viewId = ref?.viewId ?: q?.viewId
        val desc = ref?.contentDescription ?: q?.desc
        return viewId?.contains("ScreenCapture", ignoreCase = true) == true ||
            desc?.contains("截屏") == true ||
            q?.descContains?.contains("截屏") == true
    }
}

/**
 * Pure-Kotlin route access policy enforcing loopback-only administrative & safety-resume endpoints.
 * Separated so unit tests can directly verify LAN rejection on /v1/lan/config,
 * /v1/lan/rotate, /v1/lan/enable, /v1/safety/resume, and /v1/safety/copilot
 * without requiring Android AccessibilityService.
 */
object RoutePolicy {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun isLoopbackOnlyEndpoint(method: String, path: String): Boolean {
        val m = method.uppercase()
        return (m == "GET" && path == "/v1/lan/config") ||
            (m == "POST" && path == "/v1/lan/rotate") ||
            (m == "POST" && path == "/v1/lan/enable") ||
            (m == "POST" && path == "/v1/safety/resume") ||
            (m == "POST" && path == "/v1/safety/copilot")
    }

    fun checkAccess(req: HttpRequest): HttpResponse? {
        if (isLoopbackOnlyEndpoint(req.method, req.path)) {
            val nonLoopbackRemote = req.remoteAddress != null && !isLoopbackLiteral(req.remoteAddress)
            if (req.fromLan || nonLoopbackRemote) {
                return HttpResponse.json(
                    403,
                    json.encodeToString(
                        ErrorResponse(
                            error = "${req.method} ${req.path} is restricted to loopback (127.0.0.1:${LocalHttpServer.DEFAULT_PORT})",
                            code = 403,
                            errorCode = "LOOPBACK_ONLY",
                            retryable = false,
                        ),
                    ),
                )
            }
        }
        return null
    }

    private fun isLoopbackLiteral(addr: String): Boolean {
        val clean = addr.trim().lowercase().removePrefix("[").removeSuffix("]")
        return clean == "127.0.0.1" || clean.startsWith("127.") ||
            clean == "::1" || clean == "0:0:0:0:0:0:0:1"
    }
}

/**
 * Pure-Kotlin mapper applying a [ScreenshotOutcome] to a Live Copilot capture.
 * Enforces P1-3: if screenshot capture returned [ScreenshotOutcome.SensitiveBlocked]
 * (e.g. `window.flag_secure`), BOTH image AND window text are blocked from leaving the device.
 * Also marks [CapturedScreen.screenshotFallbackToDisplay] whenever window capture fell back to
 * full-display capture so the preview card explicitly warns the wearer.
 */
internal object CopilotCaptureMapper {
    /**
     * Runs either full screenshot capture (`mode = "auto"`, when [includeImage] is true) or a
     * protected-window `FLAG_SECURE` probe (`mode = "window"`, when [includeImage] is false and
     * [windowId] != null). When [includeImage] is false and the probe succeeds with pixels, the
     * image bytes are zeroized and discarded immediately so text-only backends never receive images.
     */
    suspend fun captureOrProbe(
        windowId: Int?,
        includeImage: Boolean,
        runCapture: suspend (mode: String, windowId: Int?) -> ScreenshotOutcome,
    ): ScreenshotOutcome? {
        val outcome = when {
            includeImage -> runCapture("auto", windowId)
            windowId != null -> runCapture("window", windowId)
            else -> null
        }
        if (!includeImage && outcome is ScreenshotOutcome.Success) {
            outcome.payload.bytes.fill(0)
        }
        return outcome
    }

    /**
     * Guards "提取代码 / 链接" extraction with both [SensitiveScreenGuard] and a `mode = "window"`
     * protected-window probe whenever [windowId] != null:
     * - [ScreenshotOutcome.SensitiveBlocked] (e.g. `window.flag_secure`) blocks extraction completely.
     * - [ScreenshotOutcome.Success] zeroizes and discards probe bytes, then proceeds to extract.
     * - Non-sensitive failures (e.g. PICO XR spatial panel `INTERNAL_ERROR` or API < 34) do not
     *   false-block extraction.
     */
    suspend fun extractWithProtectedWindowProbe(
        windowId: Int?,
        guardVerdict: GuardVerdict,
        runWindowProbe: suspend (windowId: Int) -> ScreenshotOutcome,
        extractItems: suspend () -> List<ExtractedItem>,
    ): CopilotExtractOutcome {
        if (guardVerdict is GuardVerdict.Deny) {
            return CopilotExtractOutcome.GuardDenied(guardVerdict.ruleId, guardVerdict.reason)
        }
        if (windowId != null) {
            when (val probeOutcome = runWindowProbe(windowId)) {
                is ScreenshotOutcome.SensitiveBlocked ->
                    return CopilotExtractOutcome.GuardDenied(probeOutcome.ruleId, probeOutcome.error)
                is ScreenshotOutcome.Success -> probeOutcome.payload.bytes.fill(0)
                is ScreenshotOutcome.Failure,
                is ScreenshotOutcome.InvalidRequest,
                -> Unit
            }
        }
        return CopilotExtractOutcome.Extracted(extractItems())
    }

    fun buildCapturedScreen(
        windowId: Int?,
        packageName: String?,
        appLabel: String?,
        compactText: String?,
        sanitizedTree: TreeSnapshotResponse?,
        candidateWindows: List<WindowCandidate>,
        screenshotOutcome: ScreenshotOutcome?,
        includeImage: Boolean = true,
    ): CapturedScreen {
        if (screenshotOutcome is ScreenshotOutcome.SensitiveBlocked) {
            return CapturedScreen(
                windowId = windowId,
                packageName = packageName,
                appLabel = appLabel,
                sanitizedText = null,
                tree = null,
                image = null,
                candidateWindows = candidateWindows,
                blockedByRuleId = screenshotOutcome.ruleId,
                blockedReason = screenshotOutcome.error,
                screenshotFallbackToDisplay = false,
            )
        }

        var encodedImage: EncodedImage? = null
        var fallbackToDisplay = false
        if (screenshotOutcome is ScreenshotOutcome.Success) {
            val p = screenshotOutcome.payload
            if (includeImage) {
                fallbackToDisplay = p.modeUsed == "display" && (p.fallbackNote != null || windowId != null)
                if (p.bytes.size <= EncodedImage.MAX_BYTES) {
                    encodedImage = EncodedImage(
                        mimeType = p.contentType,
                        bytes = p.bytes,
                        width = p.width,
                        height = p.height,
                    )
                }
            } else {
                p.bytes.fill(0)
            }
        }

        return CapturedScreen(
            windowId = windowId,
            packageName = packageName,
            appLabel = appLabel,
            sanitizedText = compactText,
            tree = sanitizedTree,
            image = encodedImage,
            candidateWindows = candidateWindows,
            screenshotFallbackToDisplay = fallbackToDisplay,
        )
    }
}

internal sealed interface CopilotExtractOutcome {
    data class GuardDenied(val ruleId: String, val reason: String) : CopilotExtractOutcome
    data class Extracted(val items: List<ExtractedItem>) : CopilotExtractOutcome
}

/**
 * Pure-Kotlin cancellable background runner for "提取代码 / 链接" (P1-4) so UI tree traversal
 * never blocks the Android main thread and can be cancelled immediately on emergency stop or close.
 */
internal class AsyncCopilotExtractor(
    private val scope: CoroutineScope,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val lock = Any()
    private var activeJob: Job? = null

    fun start(
        onLoading: () -> Unit,
        collectWork: suspend () -> CopilotExtractOutcome,
        onGuardDenied: (ruleId: String, reason: String) -> Unit,
        onResult: (List<ExtractedItem>) -> Unit,
        onError: (Throwable) -> Unit,
    ): Job {
        cancel()
        onLoading()
        val job = scope.launch(workDispatcher, start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext[Job]
            try {
                ensureActive()
                val outcome = collectWork()
                ensureActive()
                when (outcome) {
                    is CopilotExtractOutcome.GuardDenied -> onGuardDenied(outcome.ruleId, outcome.reason)
                    is CopilotExtractOutcome.Extracted -> onResult(outcome.items)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (currentJob?.isActive == true) {
                    onError(t)
                }
            } finally {
                synchronized(lock) {
                    if (activeJob === coroutineContext[Job]) {
                        activeJob = null
                    }
                }
            }
        }
        synchronized(lock) {
            activeJob = job
        }
        job.start()
        return job
    }

    fun cancel() {
        val prev = synchronized(lock) {
            val j = activeJob
            activeJob = null
            j
        }
        prev?.cancel(CancellationException("Copilot extraction cancelled"))
    }
}

/**
 * Pure-Kotlin HTTP route handler for `GET /v1/clipboard/outbox` and `POST /v1/clipboard/ack`.
 * Enforces emergency-stop rejection (HTTP 423) both pre-request and mid-long-poll, enforces
 * an independent long-poll concurrency cap (HTTP 429) so pollers cannot starve the main HTTP
 * connection pool, forwards `instance_id` for restart cursor recovery, and caps `waitMs` to
 * [ClipboardOutbox.MAX_WAIT_MS] (30000 ms). Separated for direct JVM testing with [LocalHttpServer].
 */
object ClipboardOutboxRouteHandler {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private fun emergencyStoppedResponse(epoch: Long, reason: String?): HttpResponse =
        HttpResponse.json(
            423,
            json.encodeToString(
                ErrorResponse(
                    error = "Remote control locked by emergency stop (epoch=$epoch, reason=${reason ?: "STOPPED"}); resume locally on headset",
                    code = 423,
                    errorCode = "EMERGENCY_STOPPED",
                    retryable = false,
                ),
            ),
        )

    suspend fun handlePoll(
        req: HttpRequest,
        outbox: ClipboardOutbox,
        emergencyStopManager: EmergencyStopManager,
        onClientPolled: ((String) -> Unit)? = null,
    ): HttpResponse {
        val preSnap = emergencyStopManager.snapshot()
        if (preSnap.emergencyStopped) {
            return emergencyStoppedResponse(preSnap.epoch, preSnap.stopReason)
        }
        if (!outbox.tryAcquirePollSlot()) {
            return HttpResponse.json(
                429,
                json.encodeToString(
                    ErrorResponse(
                        error = "Too many concurrent clipboard outbox pollers (max=${outbox.maxConcurrentPolls})",
                        code = 429,
                        errorCode = "TOO_MANY_POLLERS",
                        retryable = true,
                    ),
                ),
                extraHeaders = mapOf("Retry-After" to "2"),
            )
        }

        try {
            val afterSeq = (req.query["after"]?.trim()?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val waitMs = (req.query["waitMs"]?.trim()?.toLongOrNull() ?: ClipboardOutbox.DEFAULT_WAIT_MS)
                .coerceIn(0L, ClipboardOutbox.MAX_WAIT_MS)
            val clientId = req.query["clientId"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: ClipboardOutbox.DEFAULT_CLIENT_ID
            val clientInstanceId = (req.query["instance_id"] ?: req.query["instanceId"])
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            onClientPolled?.invoke(clientId)

            val pollResult = try {
                coroutineScope {
                    val pollDeferred = async {
                        outbox.poll(
                            clientId = clientId,
                            afterSeq = afterSeq,
                            waitMs = waitMs,
                            clientInstanceId = clientInstanceId,
                        )
                    }
                    val stopListener: (SafetySnapshot) -> Unit = { snap ->
                        if (snap.emergencyStopped) {
                            pollDeferred.cancel(CancellationException("Emergency stopped during clipboard outbox poll"))
                        }
                    }
                    emergencyStopManager.addListener(stopListener)
                    try {
                        if (emergencyStopManager.isStopped) {
                            pollDeferred.cancel(CancellationException("Emergency stopped"))
                        }
                        pollDeferred.await()
                    } finally {
                        emergencyStopManager.removeListener(stopListener)
                    }
                }
            } catch (ce: CancellationException) {
                if (emergencyStopManager.isStopped) {
                    val s = emergencyStopManager.snapshot()
                    return emergencyStoppedResponse(s.epoch, s.stopReason)
                }
                throw ce
            }

            if (emergencyStopManager.isStopped) {
                val s = emergencyStopManager.snapshot()
                return emergencyStoppedResponse(s.epoch, s.stopReason)
            }
            return HttpResponse.json(200, json.encodeToString(pollResult))
        } finally {
            outbox.releasePollSlot()
        }
    }

    fun handleAck(
        req: HttpRequest,
        outbox: ClipboardOutbox,
        emergencyStopManager: EmergencyStopManager,
    ): HttpResponse {
        val preSnap = emergencyStopManager.snapshot()
        if (preSnap.emergencyStopped) {
            return emergencyStoppedResponse(preSnap.epoch, preSnap.stopReason)
        }
        val ackReq = try {
            json.decodeFromString<OutboxAckRequest>(req.bodyText())
        } catch (t: Throwable) {
            return HttpResponse.json(
                400,
                json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}", code = 400)),
            )
        }
        val clientId = ackReq.clientId?.trim()?.takeIf { it.isNotEmpty() }
            ?: ClipboardOutbox.DEFAULT_CLIENT_ID
        val ackResp = outbox.ack(clientId = clientId, ids = ackReq.ids)
        return HttpResponse.json(200, json.encodeToString(ackResp))
    }
}

class PicoAccessibilityService : AccessibilityService() {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    val treeExtractor = UiTreeExtractor()
    internal val copilotTreeExtractor = UiTreeExtractor()
    val screenshotCapture = ScreenshotCapture()
    private val treeDiffEngine = TreeDiffEngine()
    private val screenDiffTracker = ScreenDiffTracker()
    val sensitiveScreenGuard = SensitiveScreenGuard()
    val scrollDirectionTracker = ScrollDirectionTracker()
    val emergencyKeyDetector = EmergencyKeyDetector()
    val clipboardOutbox = ClipboardOutbox()

    lateinit var emergencyStopManager: EmergencyStopManager
        private set
    lateinit var actionGate: ActionGate
        private set
    lateinit var overlayController: SafetyOverlayController
        private set
    lateinit var debugBridgeClient: DebugBridgeClient
        private set
    lateinit var lanAuthManager: LanAuthManager
        private set
    lateinit var copilotConfigRepo: CopilotConfigRepository
        private set
    lateinit var copilotOrchestrator: CopilotOrchestrator
        private set

    private lateinit var actionExecutor: ActionExecutor
    private lateinit var copilotActionExecutor: ActionExecutor
    private lateinit var stepBatchExecutor: StepBatchExecutor
    private lateinit var apkInstaller: ApkInstaller

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val copilotJobLock = Any()
    private var activeCopilotJob: Job? = null
    private val asyncCopilotExtractor = AsyncCopilotExtractor(serviceScope, Dispatchers.Default)

    @Volatile
    private var activeClipboardClientId: String = ClipboardOutbox.DEFAULT_CLIENT_ID

    @Volatile
    private var lastThirdPartyTargetWindowId: Int? = null

    @Volatile
    private var lastThirdPartyTargetPackage: String? = null

    private val copilotBallCallbacks by lazy { ServiceCopilotBallCallbacks() }

    private val copilotStopListener: (SafetySnapshot) -> Unit = { snap ->
        if (snap.emergencyStopped) {
            cancelActiveCopilotRun(emergencyStop = true)
        } else if (::copilotOrchestrator.isInitialized) {
            copilotOrchestrator.resetEmergencyStop()
        }
    }

    private val eventSeq = AtomicLong(0)
    private val eventLock = Any()
    private val recentEvents = ArrayDeque<EventDto>(MAX_EVENTS)
    private val latestClassByWindow = ConcurrentHashMap<Int, String>()

    private var loopbackServer: LocalHttpServer? = null
    private var lanServer: LocalHttpServer? = null
    private var discoveryServer: LanDiscoveryServer? = null
    private var startedAtMs: Long = 0L
    @Volatile
    private var bindingId = 0

    val isLanRunning: Boolean
        get() = lanServer?.isRunning == true

    val isDiscoveryRunning: Boolean
        get() = discoveryServer?.isRunning == true

    val isNsdRegistered: Boolean
        get() = discoveryServer?.isNsdRegistered == true

    override fun onServiceConnected() {
        super.onServiceConnected()
        bindingId = lifecycleTracker.onServiceConnected()
        startedAtMs = System.currentTimeMillis()
        LocalHttpServer.cleanUploadTempDir(cacheDir)
        lanAuthManager = LanAuthManager.fromContext(this)
        lanAuthManager.getOrCreateToken()

        emergencyStopManager = EmergencyStopManager.fromContext(
            context = this,
            onCancelInFlight = { cancelActiveCopilotRun(emergencyStop = true) },
        )
        emergencyStopManager.addListener(copilotStopListener)
        sensitiveScreenGuard.attachStore(
            SharedPreferencesSafetyStore(
                applicationContext.getSharedPreferences(SensitiveScreenGuard.PREFS_NAME, MODE_PRIVATE),
            ),
        )
        actionGate = ActionGate(emergencyStopManager, sensitiveScreenGuard)
        overlayController = SafetyOverlayController(
            service = this,
            emergencyStopManager = emergencyStopManager,
            sensitiveScreenGuard = sensitiveScreenGuard,
            currentTargetPackageProvider = {
                selectCopilotTargetWindow()?.packageName
            },
        )
        debugBridgeClient = DebugBridgeClient(AndroidDebugDiagnosticsTransport(this))
        actionExecutor = ActionExecutor(
            treeExtractor = treeExtractor,
            nodeSafetyChecker = { node -> checkNodeSafety(node) },
            onGlobalBackDispatched = {
                // MUST use SystemClock.uptimeMillis() to match KeyEvent.getEventTime()
                emergencyKeyDetector.recordProgrammaticBack(SystemClock.uptimeMillis())
            },
            windowVerdictsProvider = { currentReadVerdicts() },
            tapGuard = { x, y, displayId ->
                blockingRule(GuardRequest(GuardOperation.GESTURE, targetDisplayId = displayId, points = listOf(x to y)))
            },
            reboundTargetGuard = { op, windowId, node ->
                blockingRule(
                    GuardRequest(op, targetWindowId = windowId, targetNode = WindowFactsCollector.extractNodeFacts(node)),
                )
            },
        )
        copilotActionExecutor = ActionExecutor(
            treeExtractor = copilotTreeExtractor,
            nodeSafetyChecker = { node -> checkNodeSafety(node) },
            onGlobalBackDispatched = {
                emergencyKeyDetector.recordProgrammaticBack(SystemClock.uptimeMillis())
            },
            windowVerdictsProvider = { currentReadVerdicts() },
            tapGuard = { x, y, displayId ->
                blockingRule(GuardRequest(GuardOperation.GESTURE, targetDisplayId = displayId, points = listOf(x to y)))
            },
            reboundTargetGuard = { op, windowId, node ->
                blockingRule(
                    GuardRequest(op, targetWindowId = windowId, targetNode = WindowFactsCollector.extractNodeFacts(node)),
                )
            },
        )
        stepBatchExecutor = StepBatchExecutor(actionGate, emergencyStopManager, BatchHost())
        copilotConfigRepo = CopilotConfigRepository.fromContext(this)
        copilotOrchestrator = CopilotOrchestrator(
            backendProvider = { copilotConfigRepo.createActiveBackend() },
            screenProvider = ServiceCopilotScreenProvider(),
            guardChecker = ServiceCopilotGuardChecker(),
            actionPerformer = ServiceCopilotActionPerformer(),
            confirmationHandler = ServiceCopilotConfirmationHandler(),
        )
        if (emergencyStopManager.isStopped) {
            copilotOrchestrator.emergencyStop()
        }
        overlayController.copilotCallbacks = copilotBallCallbacks
        apkInstaller = ApkInstaller(this)
        apkInstaller.abandonStaleSessions()
        activeInstance = this

        overlayController.start()
        startLoopbackServer()
        if (lanAuthManager.isLanEnabled()) {
            startLanStack()
        }

        Log.i(
            TAG,
            "PicoAccessibilityService v${BuildConfig.VERSION_NAME} connected; " +
                "loopback=127.0.0.1:${LocalHttpServer.DEFAULT_PORT}, " +
                "lanEnabled=${lanAuthManager.isLanEnabled()}, lanPort=${LanAuthManager.LAN_PORT}, " +
                "emergencyStopped=${emergencyStopManager.isStopped}",
        )
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || !::emergencyStopManager.isInitialized) return false
        return when (
            emergencyKeyDetector.onKey(
                keyCode = event.keyCode,
                action = event.action,
                eventTimeMs = event.eventTime,
                repeatCount = event.repeatCount,
                isEngaged = emergencyStopManager.isEngaged,
            )
        ) {
            KeyDecision.PASS -> false
            KeyDecision.CONSUME -> true
            KeyDecision.STOP_AND_CONSUME -> {
                emergencyStopManager.emergencyStop(
                    StopReason.HARDWARE_KEY,
                    "Wearer pressed hardware emergency stop key (keyCode=${event.keyCode})",
                )
                true
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkgName = event.packageName?.toString()
        val clsName = event.className?.toString()
        val winId = event.windowId

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && winId >= 0 && !clsName.isNullOrBlank()) {
            latestClassByWindow[winId] = clsName
        }
        if (
            winId >= 0 &&
            TargetWindowSelector.isTrackableThirdPartyPackage(pkgName, packageName) &&
            (
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
                )
        ) {
            lastThirdPartyTargetWindowId = winId
            lastThirdPartyTargetPackage = pkgName
            if (::overlayController.isInitialized && overlayController.isSpatialCompanionMode && overlayController.companionStore.companionAttached) {
                val blocked = pkgName != null && pkgName in sensitiveScreenGuard.getUserConfig().blockedPackages
                overlayController.companionStore.updateTargetInfo(
                    windowId = winId,
                    packageName = pkgName,
                    title = null,
                    blocked = blocked,
                )
            }
        }

        val scrollDirection: String? = if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            val deltaX = if (Build.VERSION.SDK_INT >= 28) event.scrollDeltaX else 0
            val deltaY = if (Build.VERSION.SDK_INT >= 28) event.scrollDeltaY else 0
            scrollDirectionTracker.resolveDirection(
                windowId = winId,
                packageName = pkgName,
                className = clsName,
                scrollDeltaX = deltaX,
                scrollDeltaY = deltaY,
                scrollX = event.scrollX,
                scrollY = event.scrollY,
                fromIndex = event.fromIndex,
                toIndex = event.toIndex,
            )
        } else {
            null
        }

        val rawText = event.text.takeIf { it.isNotEmpty() }?.joinToString(" ")?.take(120)
        val rawDto = EventDto(
            seq = eventSeq.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            eventType = AccessibilityEvent.eventTypeToString(event.eventType),
            packageName = pkgName,
            className = clsName,
            windowId = winId,
            text = rawText,
            direction = scrollDirection,
        )

        // Sanitize sensitive window / password / OTP / keyguard event text BEFORE storing into ring buffer
        val sourceFacts = runCatching { event.source?.let { WindowFactsCollector.extractNodeFacts(it) } }.getOrNull()
        val isSensitiveSource = event.isPassword ||
            (sourceFacts != null && (SensitiveScreenGuard.isPasswordNode(sourceFacts) || SensitiveScreenGuard.isOtpNode(sourceFacts)))
        val eventNodes = buildList {
            if (sourceFacts != null) add(sourceFacts)
            if (!rawText.isNullOrBlank()) {
                add(NodeFacts(bounds = BoundsDto(0, 0, 0, 0), isPassword = event.isPassword, text = rawText))
            }
        }
        val windowFacts = WindowFacts(
            windowId = winId,
            packageName = pkgName,
            className = clsName,
            nodes = eventNodes,
        )
        val devFacts = collectDeviceFacts()
        val winRule = if (devFacts.keyguardLocked) {
            SensitiveScreenGuard.RULE_DEVICE_KEYGUARD
        } else {
            runCatching { sensitiveScreenGuard.classifyWindow(windowFacts, devFacts) }.getOrNull()
        }
        val eventVerdict: GuardVerdict = if (winRule != null) {
            GuardVerdict.Deny(winRule, "Sensitive event redacted")
        } else {
            GuardVerdict.Allow
        }
        val safeDto = TreeSanitizer.sanitizeEvent(
            event = rawDto,
            verdict = eventVerdict,
            isPasswordEvent = isSensitiveSource,
        )

        synchronized(eventLock) {
            if (recentEvents.size >= MAX_EVENTS) {
                recentEvents.removeFirst()
            }
            recentEvents.addLast(safeDto)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlayController.isInitialized) {
            overlayController.onConfigurationChanged()
        }
    }

    override fun onInterrupt() {
        lifecycleTracker.onInterrupt(bindingId)
        Log.w(TAG, "PicoAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        lifecycleTracker.onUnbind(bindingId)
        cancelActiveCopilotRun(emergencyStop = false)
        if (::overlayController.isInitialized) {
            overlayController.stop()
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        lifecycleTracker.onDestroy(bindingId)
        cancelActiveCopilotRun(emergencyStop = false)
        if (::emergencyStopManager.isInitialized) {
            emergencyStopManager.removeListener(copilotStopListener)
        }
        serviceScope.cancel()
        if (::overlayController.isInitialized) {
            overlayController.stop()
        }
        stopLanStack()
        stopLoopbackServer()
        if (activeInstance === this) {
            activeInstance = null
        }
        Log.i(TAG, "PicoAccessibilityService destroyed")
        super.onDestroy()
    }

    fun setLanEnabled(enabled: Boolean) {
        if (!::lanAuthManager.isInitialized) {
            lanAuthManager = LanAuthManager.fromContext(this)
        }
        lanAuthManager.setLanEnabled(enabled)
        if (enabled) {
            startLanStack()
        } else {
            stopLanStack()
        }
    }

    fun rotateLanToken(): String {
        if (!::lanAuthManager.isInitialized) {
            lanAuthManager = LanAuthManager.fromContext(this)
        }
        return lanAuthManager.rotateToken()
    }

    fun canRequestPackageInstalls(): Boolean {
        return runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    }

    fun getSafetyStatus(): SafetyStatusResponse {
        val snap = if (::emergencyStopManager.isInitialized) {
            emergencyStopManager.snapshot()
        } else {
            SafetySnapshot(ControlState.IDLE, false, 0L)
        }
        val windows = collectWindowFacts()
        val device = collectDeviceFacts()
        val sensitiveRule = sensitiveScreenGuard.currentSensitiveRule(windows, device)
        return SafetyStatusResponse(
            ok = true,
            controlState = snap.state.name,
            emergencyStopped = snap.emergencyStopped,
            epoch = snap.epoch,
            stopReason = snap.stopReason,
            stopDetail = snap.stopDetail,
            stoppedAtMs = snap.stoppedAtMs,
            resumedBy = snap.resumedBy,
            resumeChannel = snap.resumeChannel,
            resumedAtMs = snap.resumedAtMs,
            activeOperation = snap.activeOperation,
            lastSource = snap.lastSource,
            indicatorAttached = if (::overlayController.isInitialized) overlayController.indicatorAttached else false,
            copilotBallVisible = if (::overlayController.isInitialized) overlayController.copilotBallVisible else false,
            overlayMode = if (::overlayController.isInitialized) overlayController.overlayMode else SafetyOverlayController.MODE_UNINITIALIZED,
            keyguardLocked = device.keyguardLocked,
            sensitiveBlocked = sensitiveRule != null,
            sensitiveRuleId = sensitiveRule,
            userBlockedPackages = sensitiveScreenGuard.getUserConfig().blockedPackages.sorted(),
        )
    }

    private fun readHealthWindows(): Pair<Int, WindowSnapshot?> {
        val rawWins = treeExtractor.getWindows(this)
        val device = collectDeviceFacts()
        val rawActive = TargetWindowSelector.selectTargetWindow(rawWins, ownPackage = device.ownPackage)
        val verdicts = sensitiveScreenGuard.evaluateWindowsForRead(collectWindowFacts(), device)
        val visibleWins = TreeSanitizer.sanitizeWindows(rawWins, verdicts, device.ownPackage)
        val sanitizedActive = TreeSanitizer.sanitizeActiveWindow(rawActive, verdicts, device)
        return visibleWins.size to sanitizedActive
    }

    fun getHealth(): HealthResponse {
        val binding = bindingId
        val windows = try {
            if (lifecycleTracker.isBound(binding)) readHealthWindows() else null
        } catch (_: RuntimeException) {
            // A failing framework query must still leave /v1/health available for diagnosis.
            null
        }
        val lifecycle = lifecycleTracker.recordWindows(binding, windows?.first)
        val lanEnabled = if (::lanAuthManager.isInitialized) lanAuthManager.isLanEnabled() else LanAuthManager.DEFAULT_LAN_ENABLED
        val safetySnap = if (::emergencyStopManager.isInitialized) {
            emergencyStopManager.snapshot()
        } else {
            SafetySnapshot(ControlState.IDLE, false, 0L)
        }
        return HealthResponse(
            version = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            sdkInt = Build.VERSION.SDK_INT,
            serviceLifecycle = lifecycle,
            listenAddress = "127.0.0.1:${LocalHttpServer.DEFAULT_PORT}",
            lanEnabled = lanEnabled && isLanRunning,
            lanPort = LanAuthManager.LAN_PORT,
            discoveryPort = LanAuthManager.DISCOVERY_PORT,
            canRequestPackageInstalls = canRequestPackageInstalls(),
            uptimeMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
            windowCount = if (lifecycle.bindingAbnormal) 0 else windows?.first ?: 0,
            activeWindow = windows?.second?.takeUnless { lifecycle.bindingAbnormal },
            canTakeWindowScreenshot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            canTakeDisplayScreenshot = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            canPerformGestures = true,
            lastScreenshotInfo = screenshotCapture.lastStatusSummary,
            controlState = safetySnap.state.name,
            emergencyStopped = safetySnap.emergencyStopped,
            features = V030_FEATURES,
        )
    }

    internal fun collectCurrentWindowFacts(): List<WindowFacts> = collectWindowFacts()

    internal fun collectCurrentDeviceFacts(): DeviceFacts = collectDeviceFacts()

    private fun collectWindowFacts(): List<WindowFacts> =
        WindowFactsCollector.collectWindows(this, latestClassByWindow)

    private fun collectDeviceFacts(): DeviceFacts {
        val overlayBounds = if (::overlayController.isInitialized) {
            overlayController.getActiveOverlayBounds()
        } else {
            emptyList()
        }
        return WindowFactsCollector.collectDeviceFacts(this, overlayBounds)
    }

    private fun currentReadVerdicts(): Map<Int, GuardVerdict> =
        sensitiveScreenGuard.evaluateWindowsForRead(collectWindowFacts(), collectDeviceFacts())

    private fun blockingRule(request: GuardRequest): String? =
        (sensitiveScreenGuard.evaluate(request, collectWindowFacts(), collectDeviceFacts()) as? GuardVerdict.Deny)?.ruleId

    private data class TreeParams(
        val windowId: Int? = null,
        val pkg: String? = null,
        val all: Boolean = false,
        val maxDepth: Int = 30,
        val maxNodes: Int = 800,
        val visibleOnly: Boolean = true,
        val interactiveOnly: Boolean = false,
        val role: String? = null,
    )

    /**
     * Dumps, sanitizes, then diffs. Must run inside [ActionGate]. Only the sanitized tree reaches
     * [treeDiffEngine]; refs are published afterwards under the ids the client will actually see.
     */
    private fun dumpTreeWithDiff(params: TreeParams, sinceSnapshot: Long?): TreeDiffEngine.Outcome {
        val verdicts = currentReadVerdicts()
        val captured = treeExtractor.captureTree(
            service = this,
            windowId = params.windowId,
            pkg = params.pkg,
            allWindows = params.all,
            maxDepth = params.maxDepth,
            maxNodes = params.maxNodes,
            visibleOnly = params.visibleOnly,
            interactiveOnly = params.interactiveOnly,
            windowVerdicts = verdicts,
            role = params.role,
        )
        val outcome = treeDiffEngine.process(
            sanitizedTree = TreeSanitizer.sanitizeTree(captured.response, verdicts),
            scope = params.toString(),
            sinceSnapshot = sinceSnapshot,
            currentSnapshotId = treeExtractor.lastSnapshotId,
        )
        treeExtractor.commitTree(captured, outcome.snapshotId, outcome.refMap)
        return outcome
    }

    private inner class BatchHost : StepBatchExecutor.Host {
        private val service get() = this@PicoAccessibilityService

        override fun windows(): List<WindowFacts> = collectWindowFacts()
        override fun device(): DeviceFacts = collectDeviceFacts()
        override fun resolveGuard(request: ActionRequest): ActionGuardResolution = resolveGuardRequestForAction(request)
        override suspend fun perform(request: ActionRequest, observe: Boolean): ActionResponse =
            actionExecutor.execute(service, request, observe)

        override suspend fun isPresent(query: NodeQuery): Boolean =
            treeExtractor.findNode(service, query, windowVerdicts = currentReadVerdicts()) != null

        override suspend fun observeTree(sinceSnapshot: Long): JsonElement =
            when (val outcome = dumpTreeWithDiff(TreeParams(), sinceSnapshot)) {
                is TreeDiffEngine.Outcome.Full -> json.encodeToJsonElement(outcome.tree)
                is TreeDiffEngine.Outcome.Diff -> json.encodeToJsonElement(outcome.response)
            }
    }

    private fun cancelActiveCopilotRun(emergencyStop: Boolean) {
        asyncCopilotExtractor.cancel()
        if (emergencyStop && ::copilotOrchestrator.isInitialized) {
            copilotOrchestrator.emergencyStop()
        }
        synchronized(copilotJobLock) {
            activeCopilotJob?.cancel(CancellationException("Copilot request cancelled"))
            activeCopilotJob = null
        }
        if (::overlayController.isInitialized) {
            overlayController.dismissCopilotPanel()
        }
    }

    fun selectCopilotTargetWindow(preferredWindowId: Int? = null): WindowSnapshot? {
        val selected = treeExtractor.selectTargetWindow(
            service = this,
            windowId = preferredWindowId,
            recentTargetWindowId = lastThirdPartyTargetWindowId,
            recentTargetPackage = lastThirdPartyTargetPackage,
            excludeOwnWindow = true,
        )
        if (selected != null && TargetWindowSelector.isTrackableThirdPartyPackage(selected.packageName, packageName)) {
            lastThirdPartyTargetWindowId = selected.id
            lastThirdPartyTargetPackage = selected.packageName
        }
        return selected
    }

    fun triggerCopilotAskCurrentWindow() {
        copilotBallCallbacks.onAskCurrentWindow()
    }

    fun triggerCopilotAskCustom(question: String): Boolean {
        val trimmed = question.trim()
        if (trimmed.isEmpty()) return false
        return launchCopilotAsk(prompt = trimmed, title = trimmed, useCustomEntry = true)
    }

    fun triggerCopilotClearConversation() {
        cancelActiveCopilotRun(emergencyStop = false)
        if (::copilotOrchestrator.isInitialized) {
            copilotOrchestrator.clearHistoryWithRemoteReset(
                scope = serviceScope,
                sessionId = null,
                clearAll = true,
            )
        }
    }

    fun onCopilotConfigChanged() {
        cancelActiveCopilotRun(emergencyStop = false)
        if (::copilotOrchestrator.isInitialized) {
            copilotOrchestrator.resetForConfigChange()
        }
    }

    fun triggerCopilotExplainPage() {
        launchCopilotAsk(CopilotPresets.EXPLAIN_PAGE.prompt, CopilotPresets.EXPLAIN_PAGE.title)
    }

    fun triggerCopilotExtractToHost() {
        copilotBallCallbacks.onExtractToHost()
    }

    fun triggerCopilotOpenPresets() {
        copilotBallCallbacks.onOpenPresets()
    }

    fun triggerCopilotStopOrResume() {
        if (!::emergencyStopManager.isInitialized) return
        if (emergencyStopManager.isStopped) {
            emergencyStopManager.resume("SPATIAL_COMPANION", "LOCAL_HEADSET_UI")
        } else {
            emergencyStopManager.emergencyStop(
                StopReason.COPILOT_BALL,
                "Triggered from PICO spatial companion window",
            )
        }
    }

    fun triggerCopilotToggleBlockCurrentApp() {
        val pkg = selectCopilotTargetWindow()?.packageName?.trim() ?: return
        if (pkg.isEmpty() || pkg.equals(packageName, ignoreCase = true)) return
        val cfg = sensitiveScreenGuard.getUserConfig()
        if (pkg in cfg.blockedPackages) {
            sensitiveScreenGuard.removeUserBlockedPackage(pkg)
        } else {
            sensitiveScreenGuard.addUserBlockedPackage(pkg)
        }
    }

    private fun openMainConsole() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }

    private fun launchCopilotAsk(prompt: String, title: String, useCustomEntry: Boolean = false): Boolean {
        if (emergencyStopManager.isStopped) {
            overlayController.showCopilotResultCard(
                title = title,
                status = "已急停锁定",
                body = "远控与随行助手当前处于急停锁定状态，请先在头显端恢复后再发起请求。",
                showOpenConsole = true,
                onOpenConsole = { openMainConsole() },
                onEmergencyStop = {
                    emergencyStopManager.emergencyStop(StopReason.COPILOT_BALL, "Copilot overlay stop")
                },
            )
            return false
        }
        if (copilotConfigRepo.createActiveBackend() == null) {
            overlayController.showCopilotResultCard(
                title = title,
                status = "尚未配置随行助手后端",
                body = "请前往控制台「实时读屏随行助手」卡片配置 OpenAI 兼容、Webhook 或 MCP HTTP 后端与凭据后再使用。",
                showOpenConsole = true,
                onOpenConsole = { openMainConsole() },
                onEmergencyStop = {
                    emergencyStopManager.emergencyStop(StopReason.COPILOT_BALL, "Copilot overlay stop")
                },
            )
            return false
        }

        cancelActiveCopilotRun(emergencyStop = false)
        val job = serviceScope.launch {
            val answerBuf = StringBuilder()
            var resultCardShown = false
            fun ensureResultCard(status: String, body: String, showConsole: Boolean = false, immediate: Boolean = true) {
                if (!resultCardShown) {
                    resultCardShown = true
                    overlayController.showCopilotResultCard(
                        title = title,
                        status = status,
                        body = body,
                        showOpenConsole = showConsole,
                        onOpenConsole = { openMainConsole() },
                        onEmergencyStop = {
                            emergencyStopManager.emergencyStop(
                                StopReason.COPILOT_BALL,
                                "Stopped active Copilot request from overlay card",
                            )
                        },
                        onClose = { cancelActiveCopilotRun(emergencyStop = false) },
                    )
                } else {
                    overlayController.updateCopilotResultCard(status, body, showConsole, immediate = immediate)
                }
            }

            val eventHandler: suspend (CopilotSessionEvent) -> Unit = { event ->
                when (event) {
                    is CopilotSessionEvent.SetupRequired -> {
                        ensureResultCard("未配置后端", event.message, showConsole = true, immediate = true)
                    }
                    is CopilotSessionEvent.BlockedByGuard -> {
                        ensureResultCard(
                            "敏感页护栏已拦截 (${event.ruleId})",
                            "为保护隐私，当前页面禁止外发：${event.reason}",
                            immediate = true,
                        )
                    }
                    is CopilotSessionEvent.PreviewCancelled -> {
                        overlayController.dismissCopilotPanel()
                    }
                    is CopilotSessionEvent.AnswerDelta -> {
                        answerBuf.append(event.text)
                        ensureResultCard("流式回答中…", answerBuf.toString(), immediate = false)
                    }
                    is CopilotSessionEvent.AnswerCompleted -> {
                        val text = event.fullText.ifBlank { answerBuf.toString() }.ifBlank { "（后端返回空响应）" }
                        val usageNote = event.usage?.totalTokens?.let { " · ${it} tokens" } ?: ""
                        ensureResultCard("回答完成$usageNote", text, immediate = true)
                    }
                    is CopilotSessionEvent.ProposalRejected -> {
                        ensureResultCard("动作提案已拒绝", event.reason, immediate = true)
                    }
                    is CopilotSessionEvent.ExecutionHalted -> {
                        ensureResultCard("已停止 (${event.reason.name})", event.detail, immediate = true)
                    }
                    is CopilotSessionEvent.Failed -> {
                        ensureResultCard("请求失败 (${event.code.name})", event.message.ifBlank { event.code.name }, immediate = true)
                    }
                    else -> Unit
                }
            }

            try {
                if (useCustomEntry) {
                    copilotOrchestrator.askCustom(
                        question = prompt,
                        includeScreenshot = true,
                        attachWindow = true,
                        allowActions = false,
                        onEvent = eventHandler,
                    )
                } else {
                    copilotOrchestrator.ask(
                        options = CopilotAskOptions(
                            prompt = prompt,
                            attachWindow = true,
                            includeImage = true,
                            allowActions = false,
                        ),
                        onEvent = eventHandler,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ensureResultCard("执行异常", "${t.javaClass.simpleName}: ${t.message ?: "unknown"}", immediate = true)
            }
        }
        synchronized(copilotJobLock) {
            activeCopilotJob = job
        }
        return true
    }

    private inner class ServiceCopilotBallCallbacks : CopilotBallCallbacks {
        override fun onAskCurrentWindow() {
            launchCopilotAsk(CopilotPresets.EXPLAIN_PAGE.prompt, "看眼前窗口")
        }

        override fun onExtractToHost() {
            if (emergencyStopManager.isStopped) {
                overlayController.showCopilotResultCard(
                    title = "提取代码 / 链接",
                    status = "已急停锁定",
                    body = "远控与随行助手当前处于急停锁定状态，请先在头显端恢复后再提取。",
                    onEmergencyStop = {
                        emergencyStopManager.emergencyStop(StopReason.COPILOT_BALL, "Copilot extract stop")
                    },
                )
                return
            }

            asyncCopilotExtractor.start(
                onLoading = {
                    overlayController.showCopilotResultCard(
                        title = "提取代码 / 链接",
                        status = "正在后台扫描窗口内容…",
                        body = "正在只读脱敏导出当前窗口中的链接、代码与报错堆栈，可随时点击关闭或急停取消。",
                        onEmergencyStop = {
                            emergencyStopManager.emergencyStop(StopReason.COPILOT_BALL, "Copilot extract stop")
                        },
                        onClose = { asyncCopilotExtractor.cancel() },
                    )
                },
                collectWork = {
                    val targetWin = selectCopilotTargetWindow()
                    if (targetWin == null) {
                        CopilotExtractOutcome.Extracted(emptyList())
                    } else {
                        val device = collectDeviceFacts()
                        val windows = collectWindowFacts()
                        val guardVerdict = sensitiveScreenGuard.evaluate(
                            GuardRequest(
                                operation = GuardOperation.SCREENSHOT_WINDOW,
                                targetWindowId = targetWin.id,
                                targetPackage = targetWin.packageName,
                            ),
                            windows,
                            device,
                        )
                        CopilotCaptureMapper.extractWithProtectedWindowProbe(
                            windowId = targetWin.id,
                            guardVerdict = guardVerdict,
                            runWindowProbe = { winId ->
                                screenshotCapture.capture(
                                    service = this@PicoAccessibilityService,
                                    mode = "window",
                                    windowId = winId,
                                    displayId = targetWin.displayId,
                                    format = "jpeg",
                                    quality = 50,
                                    maxWidth = 64,
                                    afterCaptureCheck = {
                                        sensitiveScreenGuard.evaluate(
                                            GuardRequest(
                                                operation = GuardOperation.SCREENSHOT_WINDOW,
                                                targetWindowId = winId,
                                                targetPackage = targetWin.packageName,
                                            ),
                                            collectWindowFacts(),
                                            collectDeviceFacts(),
                                        )
                                    },
                                )
                            },
                            extractItems = {
                                val verdicts = sensitiveScreenGuard.evaluateWindowsForRead(windows, device)
                                val rawTree = copilotTreeExtractor.dumpTree(
                                    service = this@PicoAccessibilityService,
                                    windowId = targetWin.id,
                                    allWindows = false,
                                    maxDepth = 30,
                                    maxNodes = 800,
                                    visibleOnly = true,
                                    interactiveOnly = false,
                                    windowVerdicts = verdicts,
                                    commitToRefStore = false,
                                )
                                val sanitized = TreeSanitizer.sanitizeTree(rawTree, verdicts)
                                ScreenExtractor.extractFromTree(sanitized)
                            },
                        )
                    }
                },
                onGuardDenied = { ruleId, _ ->
                    overlayController.showCopilotResultCard(
                        title = "提取代码 / 链接",
                        status = "敏感页护栏已拦截 ($ruleId)",
                        body = "当前页面属于敏感受保护界面，禁止提取或外发剪贴板内容。",
                        onEmergencyStop = {
                            emergencyStopManager.emergencyStop(StopReason.COPILOT_BALL, "Copilot extract stop")
                        },
                    )
                },
                onResult = { extracted ->
                    overlayController.showCopilotExtractCard(
                        items = extracted,
                        onSelectItem = { item ->
                            val targetClient = activeClipboardClientId
                            when (
                                val res = clipboardOutbox.enqueue(
                                    targetClientId = targetClient,
                                    kind = item.kind.wireName,
                                    text = item.text,
                                    host = item.host,
                                )
                            ) {
                                is EnqueueResult.Queued -> {
                                    "已加入外发队列 (#${res.item.seq}，待发 ${clipboardOutbox.pendingCount()} 条)，请使用 pico-cu clipboard watch 接收。"
                                }
                                is EnqueueResult.Rejected -> {
                                    "入队失败：${res.reason}"
                                }
                            }
                        },
                        onClose = { asyncCopilotExtractor.cancel() },
                    )
                },
                onError = { err ->
                    overlayController.showCopilotResultCard(
                        title = "提取代码 / 链接",
                        status = "扫描失败",
                        body = "${err.javaClass.simpleName}: ${err.message ?: "unknown"}",
                        onEmergencyStop = {
                            emergencyStopManager.emergencyStop(StopReason.COPILOT_BALL, "Copilot extract stop")
                        },
                    )
                },
            )
        }

        override fun onOpenPresets() {
            val presets = copilotConfigRepo.loadConfig().presets.ifEmpty { CopilotPresets.DEFAULTS }
            overlayController.showCopilotPresetsCard(
                presets = presets,
                onSelectPreset = { preset: CopilotPreset ->
                    launchCopilotAsk(preset.prompt, preset.title)
                },
            )
        }
    }

    private inner class ServiceCopilotScreenProvider : CopilotScreenProvider {
        override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean): CapturedScreen {
            val device = collectDeviceFacts()
            val windows = collectWindowFacts()
            val verdicts = sensitiveScreenGuard.evaluateWindowsForRead(windows, device)
            val rawWins = treeExtractor.getWindows(this@PicoAccessibilityService)
            val visibleWins = TreeSanitizer.sanitizeWindows(rawWins, verdicts, device.ownPackage)
            val targetWin = selectCopilotTargetWindow(preferredWindowId = preferredWindowId)
            val targetWinId = targetWin?.id
            val candidates = visibleWins.map {
                WindowCandidate(
                    windowId = it.id,
                    packageName = it.packageName,
                    title = it.title,
                    active = it.active,
                )
            }
            if (targetWin == null) {
                return CapturedScreen(
                    windowId = null,
                    packageName = null,
                    appLabel = null,
                    sanitizedText = null,
                    tree = null,
                    image = null,
                    candidateWindows = candidates,
                    blockedByRuleId = "copilot.no_target_window",
                    blockedReason = "未检测到除 PicoCU 之外的旁侧应用窗口，请先打开目标应用（如 BiliSpace）",
                )
            }
            val appLabel = targetWin.title?.takeIf { it.isNotBlank() } ?: targetWin.packageName

            val capOutcome: ScreenshotOutcome? = CopilotCaptureMapper.captureOrProbe(
                windowId = targetWinId,
                includeImage = includeImage,
            ) { mode, winId ->
                screenshotCapture.capture(
                    service = this@PicoAccessibilityService,
                    mode = mode,
                    windowId = winId,
                    displayId = targetWin.displayId,
                    format = "jpeg",
                    quality = if (includeImage) EncodedImage.JPEG_QUALITY else 50,
                    maxWidth = if (includeImage) EncodedImage.MAX_LONG_EDGE_PX else 64,
                    beforeDisplayCapture = {
                        sensitiveScreenGuard.evaluate(
                            GuardRequest(
                                operation = GuardOperation.SCREENSHOT_DISPLAY,
                                targetDisplayId = targetWin.displayId,
                            ),
                            collectWindowFacts(),
                            collectDeviceFacts(),
                        )
                    },
                    afterCaptureCheck = { modeUsed ->
                        val postOp = if (modeUsed == "display") {
                            GuardOperation.SCREENSHOT_DISPLAY
                        } else {
                            GuardOperation.SCREENSHOT_WINDOW
                        }
                        sensitiveScreenGuard.evaluate(
                            GuardRequest(
                                operation = postOp,
                                targetWindowId = if (modeUsed == "window") winId else null,
                                targetPackage = targetWin.packageName,
                                targetDisplayId = if (modeUsed == "display") targetWin.displayId else null,
                            ),
                            collectWindowFacts(),
                            collectDeviceFacts(),
                        )
                    },
                )
            }

            if (capOutcome is ScreenshotOutcome.SensitiveBlocked) {
                return CopilotCaptureMapper.buildCapturedScreen(
                    windowId = targetWinId,
                    packageName = targetWin.packageName,
                    appLabel = appLabel,
                    compactText = null,
                    sanitizedTree = null,
                    candidateWindows = candidates,
                    screenshotOutcome = capOutcome,
                    includeImage = includeImage,
                )
            }

            val rawTree = copilotTreeExtractor.dumpTree(
                service = this@PicoAccessibilityService,
                windowId = targetWinId,
                allWindows = false,
                maxDepth = 30,
                maxNodes = 800,
                visibleOnly = true,
                interactiveOnly = false,
                windowVerdicts = verdicts,
                commitToRefStore = true,
            )
            val sanitizedTree = TreeSanitizer.sanitizeTree(rawTree, verdicts)
            val compactText = UiTreeExtractor.formatCompactTree(sanitizedTree)

            return CopilotCaptureMapper.buildCapturedScreen(
                windowId = targetWinId,
                packageName = targetWin.packageName,
                appLabel = appLabel,
                compactText = compactText,
                sanitizedTree = sanitizedTree,
                candidateWindows = candidates,
                screenshotOutcome = capOutcome,
                includeImage = includeImage,
            )
        }

        override suspend fun captureTreeSnapshot(windowId: Int?): TreeSnapshotResponse {
            val verdicts = currentReadVerdicts()
            val rawTree = copilotTreeExtractor.dumpTree(
                service = this@PicoAccessibilityService,
                windowId = windowId,
                allWindows = false,
                maxDepth = 30,
                maxNodes = 800,
                visibleOnly = true,
                interactiveOnly = false,
                windowVerdicts = verdicts,
                commitToRefStore = true,
            )
            return TreeSanitizer.sanitizeTree(rawTree, verdicts)
        }

        override suspend fun getCurrentForegroundPackage(): String? =
            selectCopilotTargetWindow()?.packageName
    }

    private inner class ServiceCopilotGuardChecker : CopilotGuardChecker {
        override fun checkScreenCapture(windowId: Int?, packageName: String?): GuardVerdict {
            val targetWin = if (windowId == null && packageName == null) {
                selectCopilotTargetWindow()
            } else {
                null
            }
            val effectiveWinId = windowId ?: targetWin?.id
            val effectivePkg = packageName ?: targetWin?.packageName
            val op = if (effectiveWinId != null) GuardOperation.SCREENSHOT_WINDOW else GuardOperation.SCREENSHOT_DISPLAY
            return sensitiveScreenGuard.evaluate(
                GuardRequest(
                    operation = op,
                    targetWindowId = effectiveWinId,
                    targetPackage = effectivePkg,
                    targetDisplayId = if (op == GuardOperation.SCREENSHOT_DISPLAY) Display.DEFAULT_DISPLAY else null,
                ),
                collectWindowFacts(),
                collectDeviceFacts(),
            )
        }

        override fun checkAction(action: ProposedAction, targetNode: UiNodeDto?, packageName: String?): GuardVerdict {
            val op = when (action.type) {
                ProposedActionType.BACK -> GuardOperation.GLOBAL_BACK_HOME
                ProposedActionType.SET_TEXT -> GuardOperation.SET_TEXT
                ProposedActionType.CLICK_NODE,
                ProposedActionType.SCROLL_FORWARD,
                ProposedActionType.SCROLL_BACKWARD,
                -> GuardOperation.CLICK
            }
            val nodeFacts = targetNode?.let {
                NodeFacts(
                    bounds = it.bounds,
                    isPassword = it.password,
                    editable = it.editable,
                    viewId = it.viewId,
                    text = it.text,
                    contentDescription = it.contentDescription,
                    hint = it.hint,
                )
            }
            return sensitiveScreenGuard.evaluate(
                GuardRequest(
                    operation = op,
                    targetWindowId = targetNode?.windowId,
                    targetPackage = targetNode?.packageName ?: packageName,
                    targetNode = nodeFacts,
                ),
                collectWindowFacts(),
                collectDeviceFacts(),
            )
        }
    }

    private inner class ServiceCopilotActionPerformer : CopilotActionPerformer {
        override suspend fun execute(action: ProposedAction, snapshotId: Long): ActionExecutionResult {
            val req = when (action.type) {
                ProposedActionType.CLICK_NODE -> ActionRequest(
                    type = "click_node",
                    query = NodeQuery(ref = action.ref, snapshotId = action.snapshotId ?: snapshotId),
                    fallbackTap = false,
                )
                ProposedActionType.SET_TEXT -> ActionRequest(
                    type = "set_text",
                    query = NodeQuery(ref = action.ref, snapshotId = action.snapshotId ?: snapshotId),
                    text = action.text,
                )
                ProposedActionType.SCROLL_FORWARD -> ActionRequest(
                    type = "scroll_forward",
                    query = NodeQuery(ref = action.ref, snapshotId = action.snapshotId ?: snapshotId),
                )
                ProposedActionType.SCROLL_BACKWARD -> ActionRequest(
                    type = "scroll_backward",
                    query = NodeQuery(ref = action.ref, snapshotId = action.snapshotId ?: snapshotId),
                )
                ProposedActionType.BACK -> ActionRequest(
                    type = "global",
                    globalAction = "back",
                )
            }
            val guardReq = when (val resolved = resolveGuardRequestForAction(req, extractor = copilotTreeExtractor)) {
                is ActionGuardResolution.Valid -> resolved.guardRequest
                is ActionGuardResolution.Reject -> return ActionExecutionResult(ok = false, detail = resolved.message)
            }
            return when (
                val gate = actionGate.run(
                    operationName = "copilot:${action.type.wireName}",
                    isWriteControl = true,
                    source = "COPILOT",
                    guardRequest = guardReq,
                    windowsProvider = { collectWindowFacts() },
                    deviceProvider = { collectDeviceFacts() },
                ) {
                    copilotActionExecutor.execute(this@PicoAccessibilityService, req)
                }
            ) {
                is GateResult.Done -> ActionExecutionResult(ok = gate.value.ok, detail = gate.value.detail)
                is GateResult.Stopped -> ActionExecutionResult(ok = false, detail = "Emergency stopped")
                is GateResult.Denied -> ActionExecutionResult(ok = false, detail = "Blocked by guard (${gate.ruleId})")
            }
        }
    }

    private inner class ServiceCopilotConfirmationHandler : CopilotConfirmationHandler {
        override suspend fun confirmSendPreview(preview: SendPreview): PreviewConfirmation =
            overlayController.requestSendPreviewConfirmation(preview)

        override suspend fun confirmActionPlan(plan: ActionPlanPreview): PlanConfirmation =
            PlanConfirmation.Rejected("Interactive action execution requires explicit plan confirmation")

        override suspend fun confirmHighRiskStep(step: PlannedActionStep): Boolean = false

        override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String): Boolean = false
    }

    private fun checkNodeSafety(node: AccessibilityNodeInfo): String? {
        val facts = WindowFactsCollector.extractNodeFacts(node)
        if (SensitiveScreenGuard.isPasswordNode(facts)) {
            return SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD
        }
        if (SensitiveScreenGuard.isOtpNode(facts)) {
            return SensitiveScreenGuard.RULE_AUTH_OTP_FIELD
        }
        val pkg = node.packageName?.toString()
        if (pkg != null && pkg.equals(packageName, ignoreCase = true)) {
            return SensitiveScreenGuard.RULE_SELF_WINDOW
        }
        if (pkg != null && InstallGuard.isKnownInstallerPackage(pkg)) {
            return SensitiveScreenGuard.RULE_SYSTEM_INSTALLER
        }
        return null
    }

    private fun startLoopbackServer() {
        if (loopbackServer?.isRunning == true) return
        val srv = LocalHttpServer(
            port = LocalHttpServer.DEFAULT_PORT,
            allowLan = false,
            authValidator = { authHeader -> lanAuthManager.verifyAuthorizationHeader(authHeader) },
            tempDirProvider = { cacheDir },
            logger = { msg, err -> Log.w(TAG, msg, err) },
        ) { req -> route(req) }
        try {
            srv.start()
            loopbackServer = srv
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start loopback server on 127.0.0.1:${LocalHttpServer.DEFAULT_PORT}", t)
        }
    }

    private fun stopLoopbackServer() {
        loopbackServer?.stop()
        loopbackServer = null
    }

    private fun startLanStack() {
        if (lanServer?.isRunning != true) {
            val srv = LocalHttpServer(
                port = LanAuthManager.LAN_PORT,
                allowLan = true,
                authValidator = { authHeader -> lanAuthManager.verifyAuthorizationHeader(authHeader) },
                tempDirProvider = { cacheDir },
                logger = { msg, err -> Log.w(TAG, msg, err) },
            ) { req -> route(req) }
            try {
                srv.start()
                lanServer = srv
                Log.i(TAG, "LAN bridge listening on 0.0.0.0:${LanAuthManager.LAN_PORT}")
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start LAN server on 0.0.0.0:${LanAuthManager.LAN_PORT}", t)
            }
        }

        if (discoveryServer?.isRunning != true) {
            val disc = LanDiscoveryServer(
                udpPort = LanAuthManager.DISCOVERY_PORT,
                lanHttpPort = LanAuthManager.LAN_PORT,
                tokenProvider = { lanAuthManager.getOrCreateToken() },
            ) {
                DiscoveryPayload(
                    ok = true,
                    service = "picocu",
                    version = BuildConfig.VERSION_NAME,
                    port = LanAuthManager.LAN_PORT,
                    model = Build.MODEL ?: "Android",
                    sdkInt = Build.VERSION.SDK_INT,
                    serviceConnected = lifecycleTracker.isBound(bindingId),
                )
            }
            try {
                disc.start(this)
                discoveryServer = disc
                Log.i(TAG, "LAN discovery listening on UDP 0.0.0.0:${LanAuthManager.DISCOVERY_PORT}")
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start LAN discovery on UDP ${LanAuthManager.DISCOVERY_PORT}", t)
            }
        }
    }

    private fun stopLanStack() {
        discoveryServer?.stop()
        discoveryServer = null
        lanServer?.stop()
        lanServer = null
    }

    private fun emergencyStoppedResponse(epoch: Long, reason: String?): HttpResponse =
        HttpResponse.json(
            423,
            json.encodeToString(
                ErrorResponse(
                    error = "Remote control locked by emergency stop (epoch=$epoch, reason=${reason ?: "STOPPED"}); resume locally on headset",
                    code = 423,
                    errorCode = "EMERGENCY_STOPPED",
                    retryable = false,
                ),
            ),
        )

    private fun sensitiveBlockedResponse(ruleId: String): HttpResponse =
        HttpResponse.json(
            403,
            json.encodeToString(
                ErrorResponse(
                    error = "Blocked by SensitiveScreenGuard (rule=$ruleId)",
                    code = 403,
                    errorCode = "SENSITIVE_SCREEN_BLOCKED",
                    ruleId = ruleId,
                    retryable = false,
                ),
            ),
        )

    internal suspend fun route(req: HttpRequest): HttpResponse {
        RoutePolicy.checkAccess(req)?.let { return it }
        val source = if (req.fromLan) "LAN" else "LOOPBACK"

        return when {
            req.method == "GET" && req.path == "/v1/health" -> {
                HttpResponse.json(200, json.encodeToString(getHealth()))
            }
            req.method == "GET" && req.path == "/v1/safety/status" -> {
                HttpResponse.json(200, json.encodeToString(getSafetyStatus()))
            }
            req.method == "POST" && (req.path == "/v1/safety/stop" || req.path == "/v1/control/stop") -> {
                val rawBody = req.bodyText().trim()
                val stopDetail = if (rawBody.isEmpty()) {
                    "Stopped via $source ${req.path}"
                } else {
                    runCatching { json.decodeFromString<SafetyStopRequest>(rawBody).reason }.getOrNull()
                        ?: "Stopped via $source ${req.path}"
                }
                emergencyStopManager.emergencyStop(StopReason.REMOTE_REQUEST, stopDetail)
                HttpResponse.json(200, json.encodeToString(getSafetyStatus()))
            }
            req.method == "POST" && req.path == "/v1/safety/resume" -> {
                // Loopback-only (127.0.0.1 / ADB forward) enforced by RoutePolicy above; LAN resume is forbidden.
                emergencyStopManager.resume(
                    resumedBy = "LOOPBACK_ADB",
                    resumeChannel = "LOOPBACK_127_0_0_1",
                )
                HttpResponse.json(200, json.encodeToString(getSafetyStatus()))
            }
            req.method == "POST" && req.path == "/v1/safety/copilot" -> {
                // Loopback-only (enforced by RoutePolicy above)
                val rawBody = req.bodyText().trim()
                val visReq = if (rawBody.isEmpty()) {
                    CopilotVisibilityRequest(visible = true)
                } else {
                    try {
                        json.decodeFromString<CopilotVisibilityRequest>(rawBody)
                    } catch (t: Throwable) {
                        return HttpResponse.json(
                            400,
                            json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}", code = 400)),
                        )
                    }
                }
                overlayController.setCopilotBallVisible(visReq.visible)
                HttpResponse.json(200, json.encodeToString(getSafetyStatus()))
            }
            req.method == "GET" && req.path == "/v1/debug/diagnostics" -> {
                val pkg = req.query["pkg"]
                val targetPkg = pkg?.trim()?.takeIf { it.isNotEmpty() } ?: DebugBridgePolicy.DEFAULT_PACKAGE
                val kind = req.query["kind"]
                val limit = req.query["limit"]?.toIntOrNull()
                val sinceMs = req.query["sinceMs"]?.toLongOrNull()
                when (
                    val gate = actionGate.run(
                        operationName = "diagnostics:${kind ?: "summary"}",
                        isWriteControl = false,
                        source = source,
                        guardRequest = GuardRequest(
                            operation = GuardOperation.READ_DIAGNOSTICS,
                            targetPackage = targetPkg,
                        ),
                        windowsProvider = { collectWindowFacts() },
                        deviceProvider = { collectDeviceFacts() },
                    ) {
                        debugBridgeClient.fetchDiagnostics(
                            pkg = pkg,
                            kind = kind,
                            limit = limit,
                            sinceMs = sinceMs,
                        )
                    }
                ) {
                    is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                    is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
                    is GateResult.Done -> {
                        val (status, resp) = gate.value
                        HttpResponse.json(status, json.encodeToString(resp))
                    }
                }
            }
            req.method == "POST" && req.path == "/v1/debug/diagnostics/reset" -> {
                val pkg = req.query["pkg"]
                val targetPkg = pkg?.trim()?.takeIf { it.isNotEmpty() } ?: DebugBridgePolicy.DEFAULT_PACKAGE
                when (
                    val gate = actionGate.run(
                        operationName = "diagnostics:reset",
                        isWriteControl = true,
                        source = source,
                        guardRequest = GuardRequest(
                            operation = GuardOperation.RESET_DIAGNOSTICS,
                            targetPackage = targetPkg,
                        ),
                        windowsProvider = { collectWindowFacts() },
                        deviceProvider = { collectDeviceFacts() },
                    ) {
                        debugBridgeClient.resetDiagnostics(pkg = pkg)
                    }
                ) {
                    is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                    is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
                    is GateResult.Done -> {
                        val (status, resp) = gate.value
                        HttpResponse.json(status, json.encodeToString(resp))
                    }
                }
            }
            req.method == "GET" && req.path == "/v1/lan/config" -> {
                val token = lanAuthManager.getOrCreateToken()
                val resp = LanConfigResponse(
                    ok = true,
                    lanEnabled = lanAuthManager.isLanEnabled(),
                    lanRunning = isLanRunning,
                    lanPort = LanAuthManager.LAN_PORT,
                    discoveryPort = LanAuthManager.DISCOVERY_PORT,
                    token = token,
                    tokenPreview = LanAuthManager.maskToken(token),
                    rotatedAtMs = lanAuthManager.getLastRotatedAtMs(),
                    canRequestPackageInstalls = canRequestPackageInstalls(),
                )
                HttpResponse.json(200, json.encodeToString(resp))
            }
            req.method == "POST" && req.path == "/v1/lan/enable" -> {
                val rawBody = req.bodyText().trim()
                val enableReq = if (rawBody.isEmpty()) {
                    LanEnableRequest(enabled = true)
                } else {
                    try {
                        json.decodeFromString<LanEnableRequest>(rawBody)
                    } catch (t: Throwable) {
                        return HttpResponse.json(
                            400,
                            json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}", code = 400)),
                        )
                    }
                }
                setLanEnabled(enableReq.enabled)
                val token = lanAuthManager.getOrCreateToken()
                val resp = LanConfigResponse(
                    ok = true,
                    lanEnabled = lanAuthManager.isLanEnabled(),
                    lanRunning = isLanRunning,
                    lanPort = LanAuthManager.LAN_PORT,
                    discoveryPort = LanAuthManager.DISCOVERY_PORT,
                    token = token,
                    tokenPreview = LanAuthManager.maskToken(token),
                    rotatedAtMs = lanAuthManager.getLastRotatedAtMs(),
                    canRequestPackageInstalls = canRequestPackageInstalls(),
                )
                HttpResponse.json(200, json.encodeToString(resp))
            }
            req.method == "POST" && req.path == "/v1/lan/rotate" -> {
                val newToken = rotateLanToken()
                val resp = LanRotateResponse(
                    ok = true,
                    token = newToken,
                    tokenPreview = LanAuthManager.maskToken(newToken),
                    rotatedAtMs = lanAuthManager.getLastRotatedAtMs(),
                )
                HttpResponse.json(200, json.encodeToString(resp))
            }
            req.method == "POST" && req.path == "/v1/launch" -> {
                handleLaunch(req, source)
            }
            req.method == "GET" && req.path == "/v1/package" -> {
                handlePackageQuery(req)
            }
            req.method == "POST" && req.path == "/v1/install" -> {
                handleInstall(req, source)
            }
            req.method == "GET" && req.path == "/v1/windows" -> {
                when (
                    val gate = actionGate.run(
                        operationName = "windows",
                        isWriteControl = false,
                        source = source,
                        guardRequest = GuardRequest(GuardOperation.READ_TREE),
                        windowsProvider = { collectWindowFacts() },
                        deviceProvider = { collectDeviceFacts() },
                    ) {
                        val device = collectDeviceFacts()
                        val verdicts = sensitiveScreenGuard.evaluateWindowsForRead(collectWindowFacts(), device)
                        val wins = TreeSanitizer.sanitizeWindows(
                            treeExtractor.getWindows(this),
                            verdicts,
                            device.ownPackage,
                        )
                        val active = TreeSanitizer.sanitizeActiveWindow(
                            treeExtractor.selectTargetWindow(this),
                            verdicts,
                            device,
                        )
                        lifecycleTracker.recordWindows(bindingId, wins.size)
                        WindowsResponse(
                            ok = true,
                            count = wins.size,
                            activeWindowId = active?.id,
                            windows = wins,
                        )
                    }
                ) {
                    is GateResult.Done -> HttpResponse.json(200, json.encodeToString(gate.value))
                    is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                    is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
                }
            }
            req.method == "GET" && req.path == "/v1/tree" -> {
                // An ignored filter would silently dump the active window instead of the requested one.
                val windowId = req.query["windowId"]?.let {
                    it.toIntOrNull() ?: return HttpResponse.json(
                        400,
                        json.encodeToString(
                            ErrorResponse(error = "windowId must be an integer", code = 400, errorCode = "INVALID_WINDOW_ID"),
                        ),
                    )
                }
                val role = req.query["role"]
                if (role != null && role !in WindowClassifier.ROLES) {
                    return HttpResponse.json(
                        400,
                        json.encodeToString(
                            ErrorResponse(
                                error = "role must be one of ${WindowClassifier.ROLES.joinToString(", ")}",
                                code = 400,
                                errorCode = "INVALID_WINDOW_ROLE",
                            ),
                        ),
                    )
                }
                val params = TreeParams(
                    windowId = windowId,
                    role = role,
                    pkg = req.query["pkg"]?.takeIf { it.isNotBlank() },
                    all = req.query["all"] == "true" || req.query["all"] == "1",
                    maxDepth = (req.query["maxDepth"]?.toIntOrNull() ?: 30).coerceIn(1, 80),
                    maxNodes = (req.query["maxNodes"]?.toIntOrNull() ?: 800).coerceIn(10, 5000),
                    visibleOnly = req.query["visibleOnly"] != "false" && req.query["visibleOnly"] != "0",
                    interactiveOnly = req.query["interactiveOnly"] == "true" || req.query["interactiveOnly"] == "1",
                )
                val sinceSnapshot = req.query["sinceSnapshot"]?.trim()?.toLongOrNull()
                val format = req.query["format"]?.lowercase() ?: "json"

                when (
                    val gate = actionGate.run(
                        operationName = "tree",
                        isWriteControl = false,
                        source = source,
                        guardRequest = GuardRequest(
                            GuardOperation.READ_TREE, targetWindowId = params.windowId, targetPackage = params.pkg,
                        ),
                        windowsProvider = { collectWindowFacts() },
                        deviceProvider = { collectDeviceFacts() },
                    ) {
                        dumpTreeWithDiff(params, sinceSnapshot)
                    }
                ) {
                    is GateResult.Done -> {
                        val compact = format == "compact" || format == "text"
                        when (val outcome = gate.value) {
                            is TreeDiffEngine.Outcome.Full -> if (compact) {
                                HttpResponse.text(200, UiTreeExtractor.formatCompactTree(outcome.tree))
                            } else {
                                HttpResponse.json(200, json.encodeToString(outcome.tree))
                            }
                            is TreeDiffEngine.Outcome.Diff -> if (compact) {
                                HttpResponse.text(200, TreeDiffEngine.formatCompactDiff(outcome.response))
                            } else {
                                HttpResponse.json(200, json.encodeToString(outcome.response))
                            }
                        }
                    }
                    is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                    is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
                }
            }
            req.method == "GET" && req.path == "/v1/screenshot" -> {
                val rawMode = req.query["mode"]
                val mode = ScreenshotCapture.normalizeAndValidateMode(rawMode)
                    ?: return screenshotErrorResponse(
                        json,
                        ScreenshotOutcome.InvalidRequest(
                            "Unsupported screenshot mode. Choose from ${ScreenshotCapture.ALLOWED_MODES.sorted().joinToString(", ")}.",
                        ),
                    )
                val requestedWindowId = req.query["windowId"]?.let {
                    it.toIntOrNull() ?: return screenshotErrorResponse(
                        json, ScreenshotOutcome.InvalidRequest("windowId must be an integer", "INVALID_WINDOW_ID"),
                    )
                }
                val pkg = req.query["pkg"]?.takeIf { it.isNotBlank() }
                val displayId = req.query["displayId"]?.let {
                    it.toIntOrNull() ?: return screenshotErrorResponse(
                        json, ScreenshotOutcome.InvalidRequest("displayId must be an integer", "INVALID_DISPLAY_ID"),
                    )
                } ?: Display.DEFAULT_DISPLAY
                val format = req.query["format"]?.lowercase() ?: "png"
                val quality = req.query["quality"]?.toIntOrNull() ?: 85
                val maxWidth = req.query["maxWidth"]?.toIntOrNull()
                val refinement = when (val parsed = ScreenshotCapture.parseRefinement(req.query, screenDiffTracker)) {
                    is ScreenshotCapture.RefinementParse.Ok -> parsed.refinement
                    is ScreenshotCapture.RefinementParse.Invalid -> return screenshotErrorResponse(
                        json, ScreenshotOutcome.InvalidRequest(parsed.error, parsed.errorCode),
                    )
                }

                val resolvedWindowId = try {
                    when {
                        mode == "display" -> null
                        requestedWindowId != null -> requestedWindowId
                        else -> treeExtractor.selectTargetWindow(this, pkg = pkg)?.id
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    val failure = screenshotCapture.failure("window", RawCaptureResult.Err(ScreenshotIssue.WINDOW_LOOKUP_FAILED, e))
                    return screenshotErrorResponse(json, failure)
                }
                val guardOp = ScreenshotCapture.resolveInitialGuardOperation(
                    validatedMode = mode,
                    sdkInt = Build.VERSION.SDK_INT,
                    resolvedWindowId = resolvedWindowId,
                )

                when (
                    val gate = actionGate.run(
                        operationName = "screenshot",
                        isWriteControl = false,
                        source = source,
                        guardRequest = GuardRequest(
                            operation = guardOp,
                            targetWindowId = resolvedWindowId,
                            targetPackage = pkg,
                            targetDisplayId = if (guardOp == GuardOperation.SCREENSHOT_DISPLAY) displayId else null,
                        ),
                        windowsProvider = { collectWindowFacts() },
                        deviceProvider = { collectDeviceFacts() },
                        recheckGuardAfter = true,
                    ) {
                        screenshotCapture.capture(
                            service = this,
                            mode = mode,
                            windowId = resolvedWindowId,
                            displayId = displayId,
                            format = format,
                            quality = quality,
                            maxWidth = maxWidth,
                            beforeDisplayCapture = {
                                sensitiveScreenGuard.evaluate(
                                    GuardRequest(
                                        operation = GuardOperation.SCREENSHOT_DISPLAY,
                                        targetDisplayId = displayId,
                                    ),
                                    collectWindowFacts(),
                                    collectDeviceFacts(),
                                )
                            },
                            afterCaptureCheck = { modeUsed ->
                                val postOp = if (modeUsed == "display") {
                                    GuardOperation.SCREENSHOT_DISPLAY
                                } else {
                                    GuardOperation.SCREENSHOT_WINDOW
                                }
                                sensitiveScreenGuard.evaluate(
                                    GuardRequest(
                                        operation = postOp,
                                        targetWindowId = if (modeUsed == "window") resolvedWindowId else null,
                                        targetPackage = pkg,
                                        targetDisplayId = if (modeUsed == "display") displayId else null,
                                    ),
                                    collectWindowFacts(),
                                    collectDeviceFacts(),
                                )
                            },
                            refinement = refinement,
                        )
                    }
                ) {
                    is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                    is GateResult.Denied -> screenshotErrorResponse(
                        json, ScreenshotOutcome.SensitiveBlocked(gate.ruleId, gate.reason),
                    )
                    is GateResult.Done -> when (val outcome = gate.value) {
                        // Reached only after the gate's own post-capture re-check, so the frame may now be cached
                        is ScreenshotOutcome.Success -> {
                            val p = outcome.payload
                            p.pendingFrame?.let { screenDiffTracker.commit(it) }
                            if (p.diffMode == ScreenshotCapture.DIFF_MODE_UNCHANGED) {
                                return HttpResponse.json(
                                    200,
                                    json.encodeToString(ScreenshotUnchangedResponse(width = p.width, height = p.height)),
                                    buildMap {
                                        put("X-PicoCU-Mode", p.modeUsed)
                                        put("X-PicoCU-Diff-Mode", ScreenshotCapture.DIFF_MODE_UNCHANGED)
                                        p.fallbackNote?.let { put("X-PicoCU-Fallback", it) }
                                    },
                                )
                            }
                            val headers = buildMap {
                                put("X-PicoCU-Mode", p.modeUsed)
                                put("X-PicoCU-Width", p.width.toString())
                                put("X-PicoCU-Height", p.height.toString())
                                put("X-PicoCU-DurationMs", p.durationMs.toString())
                                put("X-PicoCU-DisplayId", p.displayId.toString())
                                p.windowId?.let { put("X-PicoCU-WindowId", it.toString()) }
                                p.windowId?.let { id -> treeExtractor.getWindows(this@PicoAccessibilityService).firstOrNull { it.id == id } }?.let { w ->
                                    put("X-PicoCU-Window-Role", w.role)
                                    put("X-PicoCU-Window-Type", w.typeName)
                                    put("X-PicoCU-Window-Bounds", w.bounds.run { "$left,$top,$right,$bottom" })
                                    put("X-PicoCU-Window-Focused", w.focused.toString())
                                    put("X-PicoCU-Coordinate-Space", w.coordinateSpace)
                                }
                                p.fallbackNote?.let { put("X-PicoCU-Fallback", it) }
                                p.zoomBounds?.let { put("X-PicoCU-Zoom-Bounds", it.headerValue) }
                                p.diffMode?.let { put("X-PicoCU-Diff-Mode", it) }
                                p.dirtyBounds?.let { put("X-PicoCU-Dirty-Bounds", it.headerValue) }
                                if (p.zoomBounds != null || p.diffMode != null) {
                                    put("X-PicoCU-Full-Size", "${p.fullWidth}x${p.fullHeight}")
                                }
                            }
                            HttpResponse.binary(200, p.contentType, p.bytes, headers)
                        }
                        is ScreenshotOutcome.Error -> {
                            if (outcome is ScreenshotOutcome.SensitiveBlocked &&
                                outcome.ruleId == SensitiveScreenGuard.RULE_FLAG_SECURE && resolvedWindowId != null
                            ) {
                                sensitiveScreenGuard.markWindowFlagSecure(resolvedWindowId)
                            }
                            screenshotErrorResponse(json, outcome)
                        }
                    }
                }
            }
            req.method == "POST" && req.path == "/v1/action" -> {
                val actionReq = try {
                    json.decodeFromString<ActionRequest>(req.bodyText())
                } catch (t: Throwable) {
                    return HttpResponse.json(400, json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}")))
                }
                val guardReq = when (val resolved = resolveGuardRequestForAction(actionReq)) {
                    is ActionGuardResolution.Valid -> resolved.guardRequest
                    is ActionGuardResolution.Reject -> return HttpResponse.json(
                        resolved.status,
                        json.encodeToString(
                            ErrorResponse(
                                error = resolved.message,
                                code = resolved.status,
                                errorCode = resolved.errorCode,
                                retryable = false,
                            ),
                        ),
                    )
                }
                when (
                    val gate = actionGate.run(
                        operationName = "action:${actionReq.type}",
                        isWriteControl = true,
                        source = source,
                        guardRequest = guardReq,
                        windowsProvider = { collectWindowFacts() },
                        deviceProvider = { collectDeviceFacts() },
                    ) {
                        actionExecutor.execute(this, actionReq)
                    }
                ) {
                    is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                    is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
                    is GateResult.Done -> {
                        val actionResp = gate.value
                        HttpResponse.json(if (actionResp.ok) 200 else 400, json.encodeToString(actionResp))
                    }
                }
            }
            req.method == "POST" && req.path == "/v1/run_steps" -> {
                val batch = try {
                    json.decodeFromString<RunStepsRequest>(req.bodyText())
                } catch (t: Throwable) {
                    return HttpResponse.json(
                        400,
                        json.encodeToString(
                            ErrorResponse(error = "Invalid JSON: ${t.message}", code = 400, errorCode = "INVALID_JSON"),
                        ),
                    )
                }
                val (status, resp) = stepBatchExecutor.run(batch, source)
                HttpResponse.json(status, json.encodeToString(resp))
            }
            req.method == "POST" && req.path == "/v1/wait" -> {
                val waitReq = try {
                    json.decodeFromString<WaitRequest>(req.bodyText())
                } catch (t: Throwable) {
                    return HttpResponse.json(400, json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}")))
                }
                handleWait(waitReq, source)
            }
            req.path == "/v1/wait_stable" || req.path == "/wait_stable" -> {
                val initialSnap = emergencyStopManager.snapshot()
                if (initialSnap.emergencyStopped) {
                    return emergencyStoppedResponse(initialSnap.epoch, initialSnap.stopReason)
                }
                val initialEpoch = initialSnap.epoch
                BuiltInWirelessRoutes.handleWaitStable(
                    req = req,
                    pollTree = { wsReq ->
                        BuiltInWirelessRoutes.pollServiceTreeForWaitStable(
                            svc = this,
                            wsReq = wsReq,
                            source = source,
                            requiredEpoch = initialEpoch,
                            commitToRefStore = false,
                            windowsProvider = { collectWindowFacts() },
                            deviceProvider = { collectDeviceFacts() },
                        )
                    },
                    stopEpochProvider = { emergencyStopManager.currentEpoch },
                    onCommitFinal = { wsReq ->
                        BuiltInWirelessRoutes.pollServiceTreeForWaitStable(
                            svc = this,
                            wsReq = wsReq,
                            source = source,
                            requiredEpoch = initialEpoch,
                            commitToRefStore = true,
                            windowsProvider = { collectWindowFacts() },
                            deviceProvider = { collectDeviceFacts() },
                        )
                    },
                )
            }
            req.path == "/v1/clipboard" || req.path == "/clipboard" -> {
                BuiltInWirelessRoutes.handleClipboard(
                    req = req,
                    gateway = AndroidClipboardGateway(this),
                    emergencyStopManager = emergencyStopManager,
                    actionGate = actionGate,
                    source = source,
                    windowsProvider = { collectWindowFacts() },
                    deviceProvider = { collectDeviceFacts() },
                    sensitiveScreenGuard = sensitiveScreenGuard,
                )
            }
            req.method == "GET" && req.path == "/v1/clipboard/outbox" -> {
                ClipboardOutboxRouteHandler.handlePoll(
                    req = req,
                    outbox = clipboardOutbox,
                    emergencyStopManager = emergencyStopManager,
                    onClientPolled = { cid -> activeClipboardClientId = cid },
                )
            }
            req.method == "POST" && req.path == "/v1/clipboard/ack" -> {
                ClipboardOutboxRouteHandler.handleAck(
                    req = req,
                    outbox = clipboardOutbox,
                    emergencyStopManager = emergencyStopManager,
                )
            }
            req.method == "GET" && req.path == "/v1/events" -> {
                val sinceMs = req.query["sinceMs"]?.toLongOrNull() ?: 0L
                val limit = (req.query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, MAX_EVENTS)
                when (
                    val gate = actionGate.run(
                        operationName = "events",
                        isWriteControl = false,
                        source = source,
                        guardRequest = GuardRequest(GuardOperation.READ_EVENTS),
                        windowsProvider = { collectWindowFacts() },
                        deviceProvider = { collectDeviceFacts() },
                    ) {
                        val rawEvents = synchronized(eventLock) {
                            recentEvents.filter { it.timestampMs >= sinceMs }.takeLast(limit)
                        }
                        val device = collectDeviceFacts()
                        val liveVerdicts = sensitiveScreenGuard.evaluateWindowsForRead(collectWindowFacts(), device)
                        TreeSanitizer.sanitizeEventsForRead(rawEvents, sensitiveScreenGuard, liveVerdicts, device)
                    }
                ) {
                    is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                    is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
                    is GateResult.Done -> HttpResponse.json(
                        200,
                        json.encodeToString(EventsResponse(count = gate.value.size, events = gate.value)),
                    )
                }
            }
            else -> {
                HttpResponse.json(404, json.encodeToString(ErrorResponse(error = "Not found: ${req.method} ${req.path}")))
            }
        }
    }

    private fun resolveGuardRequestForAction(
        actionReq: ActionRequest,
        extractor: UiTreeExtractor = treeExtractor,
    ): ActionGuardResolution =
        ActionGuardResolver.resolve(actionReq) { ref, snapshotId ->
            // peekRef: an expired ref may still be re-bound, so its recorded window/identity must be guarded too
            extractor.peekRef(ref, snapshotId)?.let { entry ->
                ResolvedRefTarget(
                    windowId = entry.windowId,
                    packageName = entry.dto.packageName,
                    viewId = entry.dto.viewId,
                    contentDescription = entry.dto.contentDescription,
                )
            }
        }

    private suspend fun handleLaunch(req: HttpRequest, source: String): HttpResponse {
        val launchReq = try {
            json.decodeFromString<LaunchRequest>(req.bodyText())
        } catch (t: Throwable) {
            return HttpResponse.json(400, json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}")))
        }

        val rawPkg = launchReq.packageName.trim()
        if (rawPkg.isEmpty()) {
            return HttpResponse.json(400, json.encodeToString(ErrorResponse(error = "Missing 'package' field")))
        }

        val (pkg, rawAct) = if (launchReq.activity.isNullOrBlank() && rawPkg.contains('/')) {
            val idx = rawPkg.indexOf('/')
            rawPkg.substring(0, idx) to rawPkg.substring(idx + 1)
        } else {
            rawPkg to launchReq.activity?.trim()?.takeIf { it.isNotEmpty() }
        }

        return when (
            val gate = actionGate.run(
                operationName = "launch:$pkg",
                isWriteControl = true,
                source = source,
                guardRequest = GuardRequest(GuardOperation.LAUNCH, targetPackage = pkg),
                windowsProvider = { collectWindowFacts() },
                deviceProvider = { collectDeviceFacts() },
            ) {
                val intent: Intent = if (rawAct != null) {
                    val fullClass = if (rawAct.startsWith(".")) "$pkg$rawAct" else rawAct
                    Intent(Intent.ACTION_MAIN).apply {
                        component = ComponentName(pkg, fullClass)
                    }
                } else {
                    packageManager.getLaunchIntentForPackage(pkg)
                        ?: return@run HttpResponse.json(
                            404,
                            json.encodeToString(
                                ErrorResponse(
                                    error = "No launchable activity found for package '$pkg'",
                                    code = 404,
                                    errorCode = "PACKAGE_NOT_LAUNCHABLE",
                                ),
                            ),
                        )
                }

                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (launchReq.clearTask) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }

                try {
                    startActivity(intent)
                    val resolvedAct = intent.component?.className
                    val resp = LaunchResponse(
                        ok = true,
                        packageName = pkg,
                        activity = resolvedAct,
                        clearTask = launchReq.clearTask,
                        detail = "launched ${intent.component?.flattenToShortString() ?: pkg}",
                    )
                    HttpResponse.json(200, json.encodeToString(resp))
                } catch (t: Throwable) {
                    HttpResponse.json(
                        500,
                        json.encodeToString(
                            ErrorResponse(
                                error = "Failed to launch '$pkg': ${t.javaClass.simpleName}: ${t.message}",
                                code = 500,
                                errorCode = "LAUNCH_FAILED",
                            ),
                        ),
                    )
                }
            }
        ) {
            is GateResult.Done -> gate.value
            is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
            is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
        }
    }

    private fun handlePackageQuery(req: HttpRequest): HttpResponse {
        val name = (req.query["name"] ?: req.query["pkg"])?.trim().orEmpty()
        if (name.isEmpty()) {
            return HttpResponse.json(
                400,
                json.encodeToString(ErrorResponse(error = "Missing required query parameter 'name'", code = 400)),
            )
        }

        val info = ApkInstaller.getPackageInfoCompat(packageManager, name)
        val resp = if (info != null) {
            PackageInfoResponse(
                ok = true,
                packageName = name,
                installed = true,
                versionName = info.versionName,
                versionCode = info.longVersionCode,
                lastUpdateTime = info.lastUpdateTime,
            )
        } else {
            PackageInfoResponse(
                ok = true,
                packageName = name,
                installed = false,
            )
        }
        return HttpResponse.json(200, json.encodeToString(resp))
    }

    private suspend fun handleInstall(req: HttpRequest, source: String): HttpResponse {
        val apkFile = req.bodyFile
            ?: return HttpResponse.json(
                400,
                json.encodeToString(
                    ErrorResponse(
                        error = "No streamed APK body received",
                        code = 400,
                        errorCode = "MISSING_APK_BODY",
                    ),
                ),
            )

        val expectedPkg = req.query["expectedPkg"]?.trim()?.takeIf { it.isNotEmpty() }
        val autoConfirm = req.query["autoConfirm"] == "true" || req.query["autoConfirm"] == "1"
        val timeoutSec = req.query["timeoutSec"]?.toIntOrNull() ?: 45

        return when (
            val gate = actionGate.run(
                operationName = "install:${expectedPkg ?: "apk"}",
                isWriteControl = true,
                source = source,
                guardRequest = GuardRequest(GuardOperation.INSTALL, targetPackage = expectedPkg),
                windowsProvider = { collectWindowFacts() },
                deviceProvider = { collectDeviceFacts() },
            ) {
                apkInstaller.installApk(
                    apkFile = apkFile,
                    sha256 = req.bodyFileSha256,
                    sizeBytes = req.bodyFileSize,
                    expectedPkg = expectedPkg,
                    autoConfirm = autoConfirm,
                    timeoutSec = timeoutSec,
                )
            }
        ) {
            is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
            is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
            is GateResult.Done -> {
                val (status, resp) = gate.value
                HttpResponse.json(status, json.encodeToString(resp))
            }
        }
    }

    /**
     * Polls without holding ActionGate mutex across sleep intervals so a long wait never
     * blocks emergency stop or concurrent operations; checks EmergencyStop & Guard on every poll.
     */
    private suspend fun handleWait(req: WaitRequest, source: String): HttpResponse {
        val timeout = req.timeoutMs.coerceIn(100L, 60_000L)
        val poll = req.pollMs.coerceIn(50L, 2000L)
        val start = System.currentTimeMillis()
        while (true) {
            val pollResult = actionGate.run(
                operationName = "wait",
                isWriteControl = false,
                source = source,
                guardRequest = GuardRequest(
                    operation = GuardOperation.READ_TREE,
                    targetWindowId = req.query.windowId,
                    targetPackage = req.query.pkg,
                ),
                windowsProvider = { collectWindowFacts() },
                deviceProvider = { collectDeviceFacts() },
            ) {
                val verdicts = sensitiveScreenGuard.evaluateWindowsForRead(collectWindowFacts(), collectDeviceFacts())
                treeExtractor.findNode(this, req.query, windowVerdicts = verdicts, visibleOnly = req.visibleOnly)
            }

            when (pollResult) {
                is GateResult.Stopped -> return emergencyStoppedResponse(pollResult.epoch, pollResult.reason)
                is GateResult.Denied -> return sensitiveBlockedResponse(pollResult.ruleId)
                is GateResult.Done -> {
                    val found = pollResult.value
                    val satisfied = if (req.gone) found == null else found != null
                    if (satisfied) {
                        val refTag = found?.ref?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                        val resp = WaitResponse(
                            ok = true,
                            matched = true,
                            elapsedMs = System.currentTimeMillis() - start,
                            node = if (req.visibleOnly) found?.dto else null,
                            detail = if (req.gone) "target disappeared" else "target appeared$refTag",
                        )
                        return HttpResponse.json(200, json.encodeToString(resp))
                    }
                }
            }

            val elapsed = System.currentTimeMillis() - start
            if (elapsed >= timeout) {
                val resp = WaitResponse(
                    ok = false,
                    matched = false,
                    elapsedMs = elapsed,
                    node = null,
                    detail = "timed out after ${elapsed}ms",
                )
                return HttpResponse.json(408, json.encodeToString(resp))
            }
            delay(poll)
        }
    }

    companion object {
        private const val TAG = "PicoCU"
        private const val MAX_EVENTS = 120
        private val lifecycleTracker = ServiceLifecycleTracker()

        val V030_FEATURES = listOf(
            "sensitive-screen-guard",
            "emergency-stop",
            "copilot-ball",
            "debug-bridge-v1",
            "scroll-direction",
            "selector-guarded-set-text",
            "run-steps",
            "tree-diff",
            "ref-drift-recheck",
            "screenshot-diff",
            "screenshot-zoom",
            "live-copilot",
            "clipboard-outbox",
            "wait-stable",
            "clipboard-sync",
            "copilot-multi-turn",
        )

        @Volatile
        var activeInstance: PicoAccessibilityService? = null
            private set
    }
}
