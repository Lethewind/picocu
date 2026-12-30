package dev.lethewind.picocu

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class BoundsDto(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
}

@Serializable
data class WindowSnapshot(
    val id: Int,
    val title: String? = null,
    val packageName: String? = null,
    val type: Int,
    val typeName: String,
    val layer: Int,
    val displayId: Int,
    val active: Boolean,
    val focused: Boolean,
    val accessibilityFocused: Boolean,
    val pictureInPicture: Boolean,
    val hasRoot: Boolean,
    val bounds: BoundsDto,
    /** Same value as [id], under the name used by queries and actions. */
    val windowId: Int = id,
    val parentWindowId: Int? = null,
    /** One of [WindowClassifier.ROLES]. */
    val role: String = WindowClassifier.ROLE_UNKNOWN,
    /** Coordinates of this window and its nodes: screen, window_local or unknown. */
    val coordinateSpace: String = WindowClassifier.SPACE_UNKNOWN,
)

@Serializable
data class WindowsResponse(
    val ok: Boolean = true,
    val count: Int,
    val activeWindowId: Int? = null,
    val windows: List<WindowSnapshot>,
)

@Serializable
data class UiNodeDto(
    val ref: String,
    val windowId: Int,
    val className: String? = null,
    val shortClass: String? = null,
    val packageName: String? = null,
    val viewId: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val hint: String? = null,
    val stateDescription: String? = null,
    val bounds: BoundsDto,
    val center: List<Int>,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val visible: Boolean = true,
    val password: Boolean = false,
    val actions: List<String> = emptyList(),
    val children: List<UiNodeDto> = emptyList(),
)

@Serializable
data class WindowTreeDto(
    val window: WindowSnapshot,
    val nodeCount: Int,
    val root: UiNodeDto? = null,
)

@Serializable
data class TreeSnapshotResponse(
    val ok: Boolean = true,
    val snapshotId: Long,
    val timestampMs: Long,
    val totalNodes: Int,
    val truncated: Boolean = false,
    val windows: List<WindowTreeDto>,
)

@Serializable
data class NodeQuery(
    val ref: String? = null,
    val snapshotId: Long? = null,
    val windowId: Int? = null,
    val pkg: String? = null,
    val text: String? = null,
    val textContains: String? = null,
    val desc: String? = null,
    val descContains: String? = null,
    val viewId: String? = null,
    val className: String? = null,
    val index: Int = 0,
) {
    /**
     * Returns true if at least one explicit target selector field is specified.
     * Used by ActionExecutor.set_text to refuse falling back to the currently focused input
     * whenever the caller explicitly targeted a node that did not match.
     */
    fun hasExplicitSelector(): Boolean =
        !ref.isNullOrBlank() ||
            windowId != null ||
            !pkg.isNullOrBlank() ||
            !text.isNullOrBlank() ||
            !textContains.isNullOrBlank() ||
            !desc.isNullOrBlank() ||
            !descContains.isNullOrBlank() ||
            !viewId.isNullOrBlank() ||
            !className.isNullOrBlank()

    fun describeSelector(): String = buildList {
        if (!ref.isNullOrBlank()) add("ref=$ref")
        if (snapshotId != null) add("snapshotId=$snapshotId")
        if (windowId != null) add("windowId=$windowId")
        if (!pkg.isNullOrBlank()) add("pkg=$pkg")
        if (!text.isNullOrBlank()) add("text=$text")
        if (!textContains.isNullOrBlank()) add("textContains=$textContains")
        if (!desc.isNullOrBlank()) add("desc=$desc")
        if (!descContains.isNullOrBlank()) add("descContains=$descContains")
        if (!viewId.isNullOrBlank()) add("viewId=$viewId")
        if (!className.isNullOrBlank()) add("className=$className")
    }.joinToString(", ")
}

@Serializable
data class ActionRequest(
    val type: String,
    val x: Float? = null,
    val y: Float? = null,
    val x1: Float? = null,
    val y1: Float? = null,
    val x2: Float? = null,
    val y2: Float? = null,
    val cx: Float? = null,
    val cy: Float? = null,
    val startRadius: Float? = null,
    val endRadius: Float? = null,
    val durationMs: Long? = null,
    val displayId: Int = 0,
    /** Binds a coordinate gesture to one window. Node actions use [NodeQuery.windowId]. */
    val windowId: Int? = null,
    val query: NodeQuery? = null,
    val text: String? = null,
    val submit: Boolean = false,
    val fallbackTap: Boolean = true,
    val globalAction: String? = null,
)

@Serializable
data class ActionResponse(
    val ok: Boolean,
    val action: String,
    val detail: String? = null,
    val matchedRef: String? = null,
    val matchedBounds: BoundsDto? = null,
    val usedFallbackTap: Boolean = false,
    val durationMs: Long = 0,
    /** Machine-readable failure code, e.g. [ERROR_STALE_REF]. */
    val errorCode: String? = null,
    /** Sensitive-screen rule that blocked the action, if any. */
    val blockedRuleId: String? = null,
    /** True when an expired `@ref` was silently re-bound to its unique exact match in the same window. */
    val refRefreshed: Boolean = false,
    /** Only set when the caller asked to observe: whether the accessibility tree proves the effect. */
    val axVerified: Boolean? = null,
    val axEvidence: String? = null,
) {
    companion object {
        const val ERROR_STALE_REF = "STALE_REF"
        const val ERROR_SENSITIVE_BLOCKED = "SENSITIVE_SCREEN_BLOCKED"
    }
}

/**
 * One step of `POST /v1/run_steps`. The target is either a nested [query] or the flat shorthand
 * ([ref] + [snapshotId], [viewId], [windowId]); `click` also accepts plain [x]/[y].
 */
@Serializable
data class BatchStep(
    val action: String = "",
    /** Optional alias for [action] accepted for cross-client compatibility. */
    val op: String? = null,
    val query: NodeQuery? = null,
    val ref: String? = null,
    val snapshotId: Long? = null,
    val viewId: String? = null,
    val windowId: Int? = null,
    val text: String? = null,
    val submit: Boolean = false,
    val x: Float? = null,
    val y: Float? = null,
    val x1: Float? = null,
    val y1: Float? = null,
    val x2: Float? = null,
    val y2: Float? = null,
    val displayId: Int = 0,
    /** scroll: down/right/forward or up/left/backward */
    val direction: String? = null,
    val durationMs: Long? = null,
    val fallbackTap: Boolean = true,
    val globalAction: String? = null,
    /** wait with a target: wait for it to disappear instead of appear */
    val gone: Boolean = false,
    val timeoutMs: Long? = null,
)

@Serializable
data class RunStepsRequest(
    val steps: List<BatchStep>,
    val stopOnError: Boolean = true,
    val observe: Boolean = false,
    /** Optional alias for [observe] so clients passing `axVerified: true` also collect semantic proofs. */
    val axVerified: Boolean? = null,
    val sinceSnapshot: Long? = null,
) {
    val effectiveObserve: Boolean get() = observe || axVerified == true
}

@Serializable
data class StepResult(
    val index: Int,
    val action: String,
    val ok: Boolean,
    val detail: String? = null,
    val errorCode: String? = null,
    val ruleId: String? = null,
    val matchedRef: String? = null,
    val refRefreshed: Boolean = false,
    val usedFallbackTap: Boolean = false,
    val axVerified: Boolean? = null,
    val axEvidence: String? = null,
    val durationMs: Long = 0,
)

/**
 * HTTP 200 when every step was attempted under the rules ([ok] tells whether all succeeded),
 * 423 on emergency stop, 403 when the sensitive-screen guard refused a step, 400 for an invalid batch.
 */
@Serializable
data class RunStepsResponse(
    val ok: Boolean,
    val totalSteps: Int,
    /** Number of steps that finished successfully before the batch ended. */
    val completedSteps: Int,
    val results: List<StepResult> = emptyList(),
    /** Index of the first step that failed, was refused, or was interrupted. */
    val failedStep: Int? = null,
    val code: Int? = null,
    val errorCode: String? = null,
    val error: String? = null,
    val ruleId: String? = null,
    val retryable: Boolean? = null,
    /** Present when `sinceSnapshot` was given: a tree diff, or a full tree if that baseline expired. */
    val tree: JsonElement? = null,
    val durationMs: Long = 0,
)

/** A [UiNodeDto] without nested children, positioned by refs so a client can patch its cached tree. */
@Serializable
data class NodeDeltaDto(
    val ref: String,
    val parentRef: String? = null,
    val childRefs: List<String> = emptyList(),
    val windowId: Int,
    val className: String? = null,
    val shortClass: String? = null,
    val packageName: String? = null,
    val viewId: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val hint: String? = null,
    val stateDescription: String? = null,
    val bounds: BoundsDto,
    val center: List<Int>,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val visible: Boolean = true,
    val password: Boolean = false,
    val actions: List<String> = emptyList(),
) {
    fun toNode(): UiNodeDto = UiNodeDto(
        ref, windowId, className, shortClass, packageName, viewId, text, contentDescription, hint, stateDescription,
        bounds, center, clickable, longClickable, scrollable, editable, checkable, checked, selected, focused, enabled,
        visible, password, actions,
    )

    companion object {
        fun from(node: UiNodeDto, ref: String, parentRef: String?, childRefs: List<String>) = NodeDeltaDto(
            ref, parentRef, childRefs, node.windowId, node.className, node.shortClass, node.packageName, node.viewId,
            node.text, node.contentDescription, node.hint, node.stateDescription, node.bounds, node.center,
            node.clickable, node.longClickable, node.scrollable, node.editable, node.checkable, node.checked,
            node.selected, node.focused, node.enabled, node.visible, node.password, node.actions,
        )
    }
}

@Serializable
data class TreeDiffResponse(
    val ok: Boolean = true,
    /** Use this id with every ref still held, including refs from the base snapshot. */
    val snapshotId: Long,
    val baseSnapshotId: Long,
    val timestampMs: Long,
    val totalNodes: Int,
    val truncated: Boolean = false,
    val diffMode: String,
    val unchanged: Boolean,
    val nodes: List<UiNodeDto> = emptyList(),
    val added: List<NodeDeltaDto> = emptyList(),
    val removed: List<String> = emptyList(),
    val changed: List<NodeDeltaDto> = emptyList(),
    val windowStates: List<WindowSnapshot> = emptyList(),
)

@Serializable
data class ScreenshotUnchangedResponse(
    val ok: Boolean = true,
    val unchanged: Boolean = true,
    val diffMode: String = "unchanged",
    val width: Int,
    val height: Int,
    val format: String = "none",
)

@Serializable
data class EventDto(
    val seq: Long,
    val timestampMs: Long,
    val eventType: String,
    val packageName: String? = null,
    val className: String? = null,
    val windowId: Int = -1,
    val text: String? = null,
    val direction: String? = null,
)

@Serializable
data class EventsResponse(
    val ok: Boolean = true,
    val count: Int,
    val events: List<EventDto>,
)

@Serializable
data class WaitRequest(
    val query: NodeQuery,
    val gone: Boolean = false,
    val timeoutMs: Long = 5000,
    val pollMs: Long = 150,
    /** Set false to probe for a hidden selector match without returning its contents. */
    val visibleOnly: Boolean = true,
)

@Serializable
data class WaitResponse(
    val ok: Boolean,
    val matched: Boolean,
    val elapsedMs: Long,
    val node: UiNodeDto? = null,
    val detail: String? = null,
)

@Serializable
data class WaitStableRequest(
    val stableMs: Long = 400L,
    val timeoutMs: Long = 5000L,
    val pollMs: Long = 100L,
    val windowId: Int? = null,
    val pkg: String? = null,
    val all: Boolean = false,
    val maxDepth: Int = 30,
    val maxNodes: Int = 800,
    val visibleOnly: Boolean = true,
    val interactiveOnly: Boolean = false,
    val includeTree: Boolean = true,
    val format: String = "compact",
)

@Serializable
data class WaitStableResponse(
    val ok: Boolean,
    val stable: Boolean,
    val elapsedMs: Long,
    val stableMs: Long,
    val polls: Int,
    val treeHash: String? = null,
    val snapshotId: Long? = null,
    val totalNodes: Int = 0,
    val compactTree: String? = null,
    val tree: TreeSnapshotResponse? = null,
    val detail: String? = null,
    val errorCode: String? = null,
)

@Serializable
data class ClipboardReadResponse(
    val ok: Boolean = true,
    val hasText: Boolean = false,
    val text: String = "",
    val originalLength: Int = 0,
    val truncated: Boolean = false,
    val redacted: Boolean = false,
    val sensitive: Boolean = false,
    val label: String? = null,
    val detail: String? = null,
    val errorCode: String? = null,
    /** Lightweight non-sensitive read diagnostics for PICO device verification (never contains clipboard text). */
    val hasPrimaryClip: Boolean? = null,
    val descriptionPresent: Boolean? = null,
    val windowFocused: Boolean? = null,
)

@Serializable
data class ClipboardWriteRequest(
    val text: String,
    val label: String? = null,
    val sensitive: Boolean = false,
)

@Serializable
data class ClipboardWriteResponse(
    val ok: Boolean = true,
    val length: Int = 0,
    val sensitive: Boolean = false,
    val detail: String? = null,
    val errorCode: String? = null,
)

@Serializable
data class HealthResponse(
    val version: String,
    val versionCode: Int,
    val sdkInt: Int,
    val serviceLifecycle: ServiceLifecycle,
    val listenAddress: String,
    val lanEnabled: Boolean,
    val lanPort: Int,
    val discoveryPort: Int,
    val canRequestPackageInstalls: Boolean,
    val uptimeMs: Long,
    val windowCount: Int,
    val activeWindow: WindowSnapshot? = null,
    val canTakeWindowScreenshot: Boolean,
    val canTakeDisplayScreenshot: Boolean,
    val canPerformGestures: Boolean,
    val lastScreenshotInfo: String? = null,
    val controlState: String = ControlState.IDLE.name,
    val emergencyStopped: Boolean = false,
    val features: List<String> = emptyList(),
) {
    val serviceConnected: Boolean = !serviceLifecycle.bindingAbnormal
    val ok: Boolean = serviceConnected && windowCount > 0
    val healthStatus: String = when {
        !serviceConnected -> "unhealthy"
        windowCount == 0 -> "degraded"
        else -> "healthy"
    }
    val errorCode: String? = when {
        !serviceConnected -> "ACCESSIBILITY_SERVICE_UNBOUND"
        windowCount == 0 -> serviceLifecycle.lastAnomalyReason ?: "ACCESSIBILITY_WINDOWS_EMPTY"
        else -> null
    }
    val hint: String? = when {
        !serviceConnected -> "请在系统设置中重新开启 PicoCU 无障碍服务，再运行 pico-cu status。"
        windowCount == 0 -> "请唤醒并解锁设备，打开应用窗口后重试 pico-cu status。若仍无窗口，请关闭再开启 PicoCU 无障碍服务。"
        else -> null
    }
}

@Serializable
data class LaunchRequest(
    @SerialName("package")
    val packageName: String,
    val activity: String? = null,
    val clearTask: Boolean = false,
)

@Serializable
data class LaunchResponse(
    val ok: Boolean,
    @SerialName("package")
    val packageName: String,
    val activity: String? = null,
    val clearTask: Boolean = false,
    val detail: String? = null,
)

@Serializable
data class PackageInfoResponse(
    val ok: Boolean = true,
    @SerialName("package")
    val packageName: String,
    val installed: Boolean,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val lastUpdateTime: Long? = null,
)

@Serializable
data class InstallResponse(
    val ok: Boolean,
    @SerialName("package")
    val packageName: String? = null,
    val versionName: String? = null,
    val versionCode: Long? = null,
    val archiveVersionName: String? = null,
    val archiveVersionCode: Long? = null,
    val sha256: String? = null,
    val sizeBytes: Long = 0L,
    val autoConfirmRequested: Boolean = false,
    val autoConfirmClicked: Int = 0,
    val status: String? = null,
    val errorCode: String? = null,
    val error: String? = null,
    val durationMs: Long = 0L,
)

@Serializable
data class LanConfigResponse(
    val ok: Boolean = true,
    val lanEnabled: Boolean,
    val lanRunning: Boolean,
    val lanPort: Int,
    val discoveryPort: Int,
    val token: String,
    val tokenPreview: String,
    val rotatedAtMs: Long,
    val canRequestPackageInstalls: Boolean,
)

@Serializable
data class LanRotateResponse(
    val ok: Boolean = true,
    val token: String,
    val tokenPreview: String,
    val rotatedAtMs: Long,
)

@Serializable
data class LanEnableRequest(
    val enabled: Boolean = true,
)

@Serializable
data class DiscoveryPayload(
    val ok: Boolean = true,
    val service: String = "picocu",
    val version: String,
    val port: Int,
    val model: String,
    val sdkInt: Int,
    val serviceConnected: Boolean,
    val deviceIp: String? = null,
    val challengeEcho: String? = null,
    val hmac: String? = null,
)

@Serializable
data class ErrorResponse(
    val ok: Boolean = false,
    val error: String,
    val code: Int? = null,
    val errorCode: String? = null,
    val ruleId: String? = null,
    val retryable: Boolean? = null,
    /** Original platform code when the public error is a sensitive-screen refusal (403). */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val screenshotCode: Int? = null,
)

@Serializable
data class SafetyStatusResponse(
    val ok: Boolean = true,
    val controlState: String,
    val emergencyStopped: Boolean,
    val epoch: Long,
    val stopReason: String? = null,
    val stopDetail: String? = null,
    val stoppedAtMs: Long = 0L,
    val resumedBy: String? = null,
    val resumeChannel: String? = null,
    val resumedAtMs: Long = 0L,
    val activeOperation: String? = null,
    val lastSource: String? = null,
    val indicatorAttached: Boolean = false,
    val copilotBallVisible: Boolean = false,
    val overlayMode: String = SafetyOverlayController.MODE_UNINITIALIZED,
    val keyguardLocked: Boolean = false,
    val sensitiveBlocked: Boolean = false,
    val sensitiveRuleId: String? = null,
    val userBlockedPackages: List<String> = emptyList(),
)

@Serializable
data class SafetyStopRequest(
    val reason: String? = null,
)

@Serializable
data class CopilotVisibilityRequest(
    val visible: Boolean = true,
)

@Serializable
data class DiagnosticsResponse(
    val ok: Boolean,
    @SerialName("package")
    val packageName: String,
    val kind: String,
    val authority: String? = null,
    val untrusted: Boolean = true,
    val redacted: Boolean = true,
    val truncated: Boolean = false,
    val retrievedAtMs: Long = 0L,
    val data: JsonElement? = null,
    val errorCode: String? = null,
    val error: String? = null,
)
