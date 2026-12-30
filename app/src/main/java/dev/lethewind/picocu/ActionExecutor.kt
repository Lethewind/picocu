package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Resolve aliases identically before the safety check and before dispatch. */
internal enum class GlobalAction(val id: Int, val guard: GuardOperation = GuardOperation.GLOBAL_OTHER) {
    BACK(AccessibilityService.GLOBAL_ACTION_BACK, GuardOperation.GLOBAL_BACK_HOME),
    HOME(AccessibilityService.GLOBAL_ACTION_HOME, GuardOperation.GLOBAL_BACK_HOME),
    RECENTS(AccessibilityService.GLOBAL_ACTION_RECENTS),
    NOTIFICATIONS(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS),
    QUICK_SETTINGS(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS),
    TAKE_SCREENSHOT(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, GuardOperation.SCREENSHOT_DISPLAY),
    DISMISS_NOTIFICATION_SHADE(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);

    companion object {
        fun resolve(request: ActionRequest): GlobalAction? {
            val raw = (request.globalAction ?: request.text)?.trim()?.lowercase()?.replace('-', '_') ?: return null
            val name = raw.removePrefix("keycode_")
            // KEYCODE_3 and KEYCODE_4 are digit keys. Only bare numbers denote keycode values.
            if (raw != name && name.toIntOrNull() != null) return null
            return when (name) {
                "back", "4" -> BACK
                "home", "3" -> HOME
                "recents", "recent", "recent_apps", "app_switch", "appswitch", "187", "312" -> RECENTS
                "notification", "notifications", "83" -> NOTIFICATIONS
                "quick_settings", "quicksettings", "qs" -> QUICK_SETTINGS
                "take_screenshot" -> TAKE_SCREENSHOT
                "dismiss_notification_shade" -> DISMISS_NOTIFICATION_SHADE
                else -> null
            }
        }
    }
}

sealed class SetTextTargetResolution<out T> {
    data class Matched<T>(val target: T, val matchedRef: String?) : SetTextTargetResolution<T>()
    data class Failed(val detail: String, val errorCode: String? = null) : SetTextTargetResolution<Nothing>()
}

/**
 * Pure-Kotlin selector-guarded target resolver for set_text / type / input actions.
 * Rule:
 * - If [query] has ANY explicit selector (ref/text/textContains/desc/descContains/viewId/className/pkg/windowId),
 *   failing to match a node MUST immediately fail with ok=false and NEVER fall back to the focused input.
 * - Fallback to the currently focused editable node is ONLY permitted when [query] is null
 *   or contains no explicit selector fields.
 */
object SetTextTargetResolver {
    fun <T> resolve(
        query: NodeQuery?,
        resolveByRef: (ref: String, snapshotId: Long?) -> RefLookupResult<Pair<String, T>>,
        findBySelector: (NodeQuery) -> Pair<String?, T>?,
        findFocusedInput: () -> T?,
    ): SetTextTargetResolution<T> {
        if (query != null && query.hasExplicitSelector()) {
            val refSelector = query.ref?.takeIf { it.isNotBlank() }
            if (refSelector != null) {
                if (query.snapshotId == null) {
                    return SetTextTargetResolution.Failed(
                        "Ref '$refSelector' requires 'snapshotId' to prevent writing into stale/shifted UI nodes; re-run tree and pass snapshotId",
                    )
                }
                return when (val res = resolveByRef(refSelector, query.snapshotId)) {
                    is RefLookupResult.Found -> SetTextTargetResolution.Matched(
                        target = res.entry.second,
                        matchedRef = res.entry.first,
                    )
                    is RefLookupResult.StaleSnapshot -> SetTextTargetResolution.Failed(
                        "Ref '${res.ref}' expired: requested snapshotId=${res.requestedSnapshotId}, current snapshotId=${res.currentSnapshotId}",
                        errorCode = ActionResponse.ERROR_STALE_REF,
                    )
                    is RefLookupResult.NotFound -> SetTextTargetResolution.Failed(
                        "Ref '${res.ref}' not found in current snapshot (snapshotId=${res.currentSnapshotId}); refusing to fall back to focused input",
                        errorCode = ActionResponse.ERROR_STALE_REF,
                    )
                    is RefLookupResult.NodeExpired -> SetTextTargetResolution.Failed(
                        "Ref '${res.ref}' is stale/expired (snapshotId=${res.currentSnapshotId}); refusing to fall back to focused input",
                        errorCode = ActionResponse.ERROR_STALE_REF,
                    )
                }
            }

            val found = findBySelector(query)
                ?: return SetTextTargetResolution.Failed(
                    "No matching target node found for selector (${query.describeSelector()}); refusing to fall back to focused input",
                )
            return SetTextTargetResolution.Matched(
                target = found.second,
                matchedRef = found.first?.takeIf { it.isNotBlank() },
            )
        }

        val focused = findFocusedInput()
            ?: return SetTextTargetResolution.Failed("No focused editable node found")
        return SetTextTargetResolution.Matched(target = focused, matchedRef = null)
    }
}

/**
 * Decides whether re-read accessibility state PROVES an action took effect, so the model can skip a
 * follow-up screenshot. Evidence strings never contain node text.
 */
object AxProof {
    data class Proof(val verified: Boolean, val evidence: String)

    data class ToggleState(val checkable: Boolean, val checked: Boolean, val selected: Boolean)

    fun forSetText(requested: String, observed: String?, isSensitive: Boolean, isShowingHint: Boolean): Proof {
        if (isSensitive) return Proof(false, "sensitive field: content not inspected")
        val actual = if (isShowingHint) "" else observed.orEmpty()
        return if (actual == requested) {
            Proof(true, "field text equals requested text (${requested.length} chars)")
        } else {
            Proof(false, "field text differs from requested text (${actual.length} vs ${requested.length} chars)")
        }
    }

    fun forClick(before: ToggleState, after: ToggleState): Proof? = when {
        before.checkable && after.checkable && before.checked != after.checked ->
            Proof(true, "checked ${before.checked} -> ${after.checked}")
        before.selected != after.selected -> Proof(true, "selected ${before.selected} -> ${after.selected}")
        else -> null
    }
}

/**
 * @param windowVerdictsProvider live per-window verdicts for selector lookups. The default (empty) hides
 *   every window, so forgetting to wire it fails closed.
 * @param tapGuard returns the blocking rule for a coordinate tap (own overlay or a sensitive window on top).
 * @param reboundTargetGuard returns the blocking rule for a node that an expired `@ref` was re-bound to.
 */
class ActionExecutor(
    private val treeExtractor: UiTreeExtractor,
    private val nodeSafetyChecker: ((AccessibilityNodeInfo) -> String?)? = null,
    private val onGlobalBackDispatched: (() -> Unit)? = null,
    private val windowVerdictsProvider: () -> Map<Int, GuardVerdict> = { emptyMap() },
    private val tapGuard: (x: Float, y: Float, displayId: Int) -> String?,
    private val reboundTargetGuard: (op: GuardOperation, windowId: Int, node: AccessibilityNodeInfo) -> String?,
) {
    suspend fun execute(service: AccessibilityService, req: ActionRequest, observe: Boolean = false): ActionResponse {
        val start = System.currentTimeMillis()
        val type = req.type.lowercase()
        windowGestureError(service, req, type)?.let { return it }
        val resp = when (type) {
            "tap" -> handleTap(service, req)
            "double_tap" -> handleDoubleTap(service, req)
            "long_press" -> handleLongPress(service, req)
            "swipe", "drag" -> handleSwipe(service, req)
            "pinch" -> handlePinch(service, req)
            "click_node" -> handleNodeAction(service, req, AccessibilityNodeInfo.ACTION_CLICK, allowTapFallback = req.fallbackTap, observe = observe)
            "long_click_node" -> handleNodeAction(service, req, AccessibilityNodeInfo.ACTION_LONG_CLICK, allowTapFallback = false)
            "focus_node" -> handleNodeAction(service, req, AccessibilityNodeInfo.ACTION_FOCUS, allowTapFallback = false)
            "scroll_forward" -> handleNodeAction(service, req, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, allowTapFallback = false)
            "scroll_backward" -> handleNodeAction(service, req, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, allowTapFallback = false)
            "set_text", "type", "input" -> handleSetText(service, req, observe)
            "global" -> handleGlobal(service, req)
            else -> ActionResponse(ok = false, action = type, detail = "Unknown action type: $type")
        }
        return resp.copy(durationMs = System.currentTimeMillis() - start)
    }

    /** Checks window-bound gestures against live windows, so stale or local coordinates never reach another window. */
    private fun windowGestureError(service: AccessibilityService, req: ActionRequest, type: String): ActionResponse? {
        val windowId = req.windowId ?: return null
        val radius = maxOf(req.startRadius ?: 150f, req.endRadius ?: 300f, 10f)
        val points = when (type) {
            "tap", "double_tap", "long_press" -> listOf(req.x to req.y)
            "swipe", "drag" -> listOf(req.x1 to req.y1, req.x2 to req.y2)
            "pinch" -> listOf(req.cx?.minus(radius) to req.cy, req.cx?.plus(radius) to req.cy)
            else -> return null
        }.map { (x, y) -> if (x == null || y == null) return null else x to y }
        val error = WindowClassifier.gestureError(treeExtractor.getWindows(service), windowId, req.displayId, points)
            ?: return null
        return ActionResponse(ok = false, action = type, detail = error.message, errorCode = error.code)
    }

    private suspend fun handleTap(service: AccessibilityService, req: ActionRequest): ActionResponse {
        val x = req.x ?: return ActionResponse(ok = false, action = "tap", detail = "Missing x")
        val y = req.y ?: return ActionResponse(ok = false, action = "tap", detail = "Missing y")
        val duration = (req.durationMs ?: 50L).coerceIn(10L, 2000L)
        val ok = dispatchTap(service, x, y, duration, req.displayId)
        return ActionResponse(ok = ok, action = "tap", detail = if (ok) "tapped ($x, $y)" else "dispatchGesture cancelled or timed out")
    }

    private suspend fun handleDoubleTap(service: AccessibilityService, req: ActionRequest): ActionResponse {
        val x = req.x ?: return ActionResponse(ok = false, action = "double_tap", detail = "Missing x")
        val y = req.y ?: return ActionResponse(ok = false, action = "double_tap", detail = "Missing y")
        val ok1 = dispatchTap(service, x, y, 40L, req.displayId)
        delay(80L)
        val ok2 = dispatchTap(service, x, y, 40L, req.displayId)
        return ActionResponse(ok = ok1 && ok2, action = "double_tap", detail = "double tapped ($x, $y)")
    }

    private suspend fun handleLongPress(service: AccessibilityService, req: ActionRequest): ActionResponse {
        val x = req.x ?: return ActionResponse(ok = false, action = "long_press", detail = "Missing x")
        val y = req.y ?: return ActionResponse(ok = false, action = "long_press", detail = "Missing y")
        val duration = (req.durationMs ?: 650L).coerceIn(200L, 5000L)
        val ok = dispatchTap(service, x, y, duration, req.displayId)
        return ActionResponse(ok = ok, action = "long_press", detail = "long pressed ($x, $y) ${duration}ms")
    }

    private suspend fun handleSwipe(service: AccessibilityService, req: ActionRequest): ActionResponse {
        val x1 = req.x1 ?: return ActionResponse(ok = false, action = req.type, detail = "Missing x1")
        val y1 = req.y1 ?: return ActionResponse(ok = false, action = req.type, detail = "Missing y1")
        val x2 = req.x2 ?: return ActionResponse(ok = false, action = req.type, detail = "Missing x2")
        val y2 = req.y2 ?: return ActionResponse(ok = false, action = req.type, detail = "Missing y2")
        val duration = (req.durationMs ?: 300L).coerceIn(50L, 5000L)
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val builder = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setDisplayId(req.displayId)
        }
        val ok = dispatchGestureSuspend(service, builder.build())
        return ActionResponse(
            ok = ok,
            action = req.type,
            detail = "swiped ($x1,$y1)->($x2,$y2) in ${duration}ms",
        )
    }

    private suspend fun handlePinch(service: AccessibilityService, req: ActionRequest): ActionResponse {
        val cx = req.cx ?: return ActionResponse(ok = false, action = "pinch", detail = "Missing cx")
        val cy = req.cy ?: return ActionResponse(ok = false, action = "pinch", detail = "Missing cy")
        val r1 = (req.startRadius ?: 150f).coerceAtLeast(10f)
        val r2 = (req.endRadius ?: 300f).coerceAtLeast(10f)
        val duration = (req.durationMs ?: 350L).coerceIn(80L, 3000L)

        val p1 = Path().apply {
            moveTo(cx - r1, cy)
            lineTo(cx - r2, cy)
        }
        val p2 = Path().apply {
            moveTo(cx + r1, cy)
            lineTo(cx + r2, cy)
        }
        val builder = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, duration))
            .addStroke(GestureDescription.StrokeDescription(p2, 0L, duration))
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setDisplayId(req.displayId)
        }
        val ok = dispatchGestureSuspend(service, builder.build())
        return ActionResponse(
            ok = ok,
            action = "pinch",
            detail = "pinch center=($cx,$cy) r=$r1->$r2 in ${duration}ms",
        )
    }

    private suspend fun handleNodeAction(
        service: AccessibilityService,
        req: ActionRequest,
        nodeActionId: Int,
        allowTapFallback: Boolean,
        observe: Boolean = false,
    ): ActionResponse {
        val query = req.query ?: return ActionResponse(ok = false, action = req.type, detail = "Missing query")
        val refSelector = query.ref?.takeIf { it.isNotBlank() }
        val isRefQuery = refSelector != null
        var refRefreshed = false
        val entry: RefEntry = if (refSelector != null) {
            if (query.snapshotId == null) {
                return ActionResponse(
                    ok = false,
                    action = req.type,
                    detail = "Ref '$refSelector' requires 'snapshotId' to prevent clicking stale/shifted UI nodes; re-run tree and pass snapshotId",
                )
            }
            when (val res = treeExtractor.resolveRefDetailed(refSelector, query.snapshotId)) {
                is RefLookupResult.Found -> {
                    if (query.windowId != null && query.windowId != res.entry.windowId) {
                        return ActionResponse(
                            ok = false,
                            action = req.type,
                            detail = "Ref '${res.entry.ref}' belongs to windowId=${res.entry.windowId}, which conflicts with requested windowId=${query.windowId}",
                        )
                    }
                    res.entry
                }
                is RefLookupResult.StaleSnapshot -> return ActionResponse(
                    ok = false,
                    action = req.type,
                    detail = "Ref '${res.ref}' expired: requested snapshotId=${res.requestedSnapshotId}, current snapshotId=${res.currentSnapshotId}",
                    errorCode = ActionResponse.ERROR_STALE_REF,
                )
                is RefLookupResult.NotFound -> return ActionResponse(
                    ok = false,
                    action = req.type,
                    detail = "Ref '${res.ref}' not found in current snapshot (snapshotId=${res.currentSnapshotId})",
                    errorCode = ActionResponse.ERROR_STALE_REF,
                )
                is RefLookupResult.NodeExpired -> {
                    val rebound = relocate(service, GuardOperation.CLICK, query)
                        ?: return ActionResponse(
                            ok = false,
                            action = req.type,
                            detail = "Ref '${res.ref}' is stale/expired and has no unique exact match in its window (snapshotId=${res.currentSnapshotId})",
                            errorCode = ActionResponse.ERROR_STALE_REF,
                        )
                    refRefreshed = true
                    rebound
                }
            }
        } else {
            treeExtractor.findNode(service, query, windowVerdictsProvider())
                ?: return ActionResponse(ok = false, action = req.type, detail = "No matching node found")
        }

        val rect = Rect()
        entry.node.getBoundsInScreen(rect)
        val bounds = BoundsDto(rect.left, rect.top, rect.right, rect.bottom)

        val publicRef = entry.ref.takeIf { it.isNotBlank() }
        val entryBefore = if (observe) toggleStateOf(entry.node) else null
        var targetBefore = entryBefore
        // Try target node first; for click, walk up to nearest clickable ancestor if needed
        var target: AccessibilityNodeInfo? = entry.node
        var performed = false
        var hops = 0
        while (target != null && hops < 4) {
            val blockedRule = nodeSafetyChecker?.invoke(target)
            if (blockedRule != null) {
                return ActionResponse(
                    ok = false,
                    action = req.type,
                    detail = "Blocked by SensitiveScreenGuard (rule=$blockedRule)",
                    matchedRef = publicRef,
                    matchedBounds = bounds,
                    errorCode = ActionResponse.ERROR_SENSITIVE_BLOCKED,
                    blockedRuleId = blockedRule,
                    refRefreshed = refRefreshed,
                )
            }
            if (observe && hops > 0) targetBefore = toggleStateOf(target)
            if (target.performAction(nodeActionId)) {
                performed = true
                break
            }
            if (nodeActionId != AccessibilityNodeInfo.ACTION_CLICK) break
            target = target.parent
            hops++
        }

        if (performed) {
            val targetLabel = publicRef ?: "selector"
            val proof = if (entryBefore != null) {
                proveClick(listOf(entry.node to entryBefore, target!! to targetBefore!!))
            } else {
                null
            }
            return ActionResponse(
                ok = true,
                action = req.type,
                detail = "performed action on $targetLabel (snapshot=${entry.snapshotId})" + if (hops > 0) " (ancestor+$hops)" else "",
                matchedRef = publicRef,
                matchedBounds = bounds,
                refRefreshed = refRefreshed,
                axVerified = proof?.verified,
                axEvidence = proof?.evidence,
            )
        }

        // Never fall back to blind coordinate tap for @ref queries (prevents mis-clicking stale/shifted UI)
        val effectiveTapFallback = allowTapFallback && !isRefQuery
        if (effectiveTapFallback && bounds.width > 0 && bounds.height > 0) {
            val windowError = WindowClassifier.gestureError(
                treeExtractor.getWindows(service),
                entry.windowId,
                req.displayId,
                listOf(bounds.centerX.toFloat() to bounds.centerY.toFloat()),
            )
            if (windowError != null) {
                return ActionResponse(
                    ok = false,
                    action = req.type,
                    detail = "Node action failed and fallback tap was refused: ${windowError.message}",
                    matchedRef = publicRef,
                    matchedBounds = bounds,
                    errorCode = windowError.code,
                )
            }
            // The gate only vetted the node's window; a coordinate tap lands on whatever is on top right now
            val tapBlockedRule = tapGuard(bounds.centerX.toFloat(), bounds.centerY.toFloat(), req.displayId)
            if (tapBlockedRule != null) {
                return ActionResponse(
                    ok = false,
                    action = req.type,
                    detail = "Fallback tap blocked by SensitiveScreenGuard (rule=$tapBlockedRule)",
                    matchedRef = publicRef,
                    matchedBounds = bounds,
                    errorCode = ActionResponse.ERROR_SENSITIVE_BLOCKED,
                    blockedRuleId = tapBlockedRule,
                )
            }
            val tapOk = dispatchTap(service, bounds.centerX.toFloat(), bounds.centerY.toFloat(), 50L, req.displayId)
            val proof = if (tapOk && entryBefore != null) proveClick(listOf(entry.node to entryBefore)) else null
            return ActionResponse(
                ok = tapOk,
                action = req.type,
                detail = if (tapOk) "fallback tapped ${publicRef ?: "selector"} center (${bounds.centerX}, ${bounds.centerY})" else "action and fallback tap failed",
                matchedRef = publicRef,
                matchedBounds = bounds,
                usedFallbackTap = true,
                axVerified = proof?.verified,
                axEvidence = proof?.evidence,
            )
        }

        return ActionResponse(
            ok = false,
            action = req.type,
            detail = if (isRefQuery) {
                "performAction returned false for ${entry.ref} (coordinate fallback disabled for @ref)"
            } else {
                "performAction returned false for ${publicRef ?: "selector"}"
            },
            matchedRef = publicRef,
            matchedBounds = bounds,
            refRefreshed = refRefreshed,
        )
    }

    private fun relocate(service: AccessibilityService, op: GuardOperation, query: NodeQuery): RefEntry? {
        val ref = query.ref ?: return null
        val snapshotId = query.snapshotId ?: return null
        return treeExtractor.relocateExpiredRef(service, ref, snapshotId) { windowId, node ->
            (query.windowId == null || query.windowId == windowId) &&
                nodeSafetyChecker?.invoke(node) == null &&
                reboundTargetGuard(op, windowId, node) == null
        }
    }

    private fun toggleStateOf(node: AccessibilityNodeInfo) =
        AxProof.ToggleState(checkable = node.isCheckable, checked = node.isChecked, selected = node.isSelected)

    /** Polls briefly for a checked / selected flip on the matched node or the ancestor that took the click. */
    private suspend fun proveClick(before: List<Pair<AccessibilityNodeInfo, AxProof.ToggleState>>): AxProof.Proof {
        // Plain buttons rarely prove anything; do not make them pay the full polling window
        val attempts = if (before.any { it.second.checkable }) PROOF_ATTEMPTS else 1
        repeat(attempts) {
            delay(PROOF_POLL_MS)
            for ((node, state) in before) {
                if (!runCatching { node.refresh() }.getOrDefault(false)) continue
                AxProof.forClick(state, toggleStateOf(node))?.let { return it }
            }
        }
        return AxProof.Proof(false, "no checked/selected change observed")
    }

    private suspend fun proveSetText(node: AccessibilityNodeInfo, requested: String): AxProof.Proof {
        var last = AxProof.Proof(false, "field no longer readable")
        repeat(PROOF_ATTEMPTS) {
            delay(PROOF_POLL_MS)
            if (!runCatching { node.refresh() }.getOrDefault(false)) return@repeat
            last = AxProof.forSetText(
                requested = requested,
                observed = node.text?.toString(),
                isSensitive = nodeSafetyChecker?.invoke(node) != null || node.isPassword,
                isShowingHint = node.isShowingHintText,
            )
            if (last.verified) return last
        }
        return last
    }

    private suspend fun handleSetText(service: AccessibilityService, req: ActionRequest, observe: Boolean): ActionResponse {
        val text = req.text ?: return ActionResponse(ok = false, action = "set_text", detail = "Missing text")
        var refRefreshed = false
        val resolution = SetTextTargetResolver.resolve(
            query = req.query,
            resolveByRef = { ref, snapshotId ->
                when (val r = treeExtractor.resolveRefDetailed(ref, snapshotId)) {
                    is RefLookupResult.Found -> {
                        if (req.query?.windowId != null && req.query.windowId != r.entry.windowId) {
                            RefLookupResult.NotFound(r.entry.ref, r.snapshotId)
                        } else {
                            RefLookupResult.Found(r.entry.ref to r.entry.node, r.snapshotId)
                        }
                    }
                    is RefLookupResult.NotFound -> RefLookupResult.NotFound(r.ref, r.currentSnapshotId)
                    is RefLookupResult.StaleSnapshot -> RefLookupResult.StaleSnapshot(r.ref, r.requestedSnapshotId, r.currentSnapshotId)
                    is RefLookupResult.NodeExpired -> {
                        val rebound = req.query?.let { relocate(service, GuardOperation.SET_TEXT, it) }
                        if (rebound != null) {
                            refRefreshed = true
                            RefLookupResult.Found(rebound.ref to rebound.node, r.currentSnapshotId)
                        } else {
                            RefLookupResult.NodeExpired(r.ref, r.currentSnapshotId)
                        }
                    }
                }
            },
            findBySelector = { query ->
                treeExtractor.findNode(service, query, windowVerdictsProvider())?.let { it.ref.takeIf { r -> r.isNotBlank() } to it.node }
            },
            findFocusedInput = {
                runCatching { service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
                    ?: runCatching { service.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            },
        )

        val matched = when (resolution) {
            is SetTextTargetResolution.Matched -> resolution
            is SetTextTargetResolution.Failed -> {
                return ActionResponse(ok = false, action = "set_text", detail = resolution.detail, errorCode = resolution.errorCode)
            }
        }

        val targetNode = matched.target
        val blockedRule = nodeSafetyChecker?.invoke(targetNode)
        if (blockedRule != null) {
            return ActionResponse(
                ok = false,
                action = "set_text",
                detail = "Blocked by SensitiveScreenGuard (rule=$blockedRule)",
                matchedRef = matched.matchedRef,
                errorCode = ActionResponse.ERROR_SENSITIVE_BLOCKED,
                blockedRuleId = blockedRule,
                refRefreshed = refRefreshed,
            )
        }

        val rect = Rect()
        targetNode.getBoundsInScreen(rect)
        val bounds = BoundsDto(rect.left, rect.top, rect.right, rect.bottom)

        if (!targetNode.isFocused) {
            targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(80L)
        }

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        // Prove before submitting: submit usually clears the field or leaves the page
        val proof = if (observe && setOk) proveSetText(targetNode, text) else null
        var submitNote = ""
        if (setOk && req.submit && Build.VERSION.SDK_INT >= 30) {
            delay(60L)
            val imeOk = targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            submitNote = " (ime_enter=$imeOk)"
        }
        return ActionResponse(
            ok = setOk,
            action = "set_text",
            detail = if (setOk) "set ${text.length} chars$submitNote" else "ACTION_SET_TEXT returned false",
            matchedRef = matched.matchedRef,
            matchedBounds = bounds,
            refRefreshed = refRefreshed,
            axVerified = proof?.verified,
            axEvidence = proof?.evidence,
        )
    }

    private fun handleGlobal(service: AccessibilityService, req: ActionRequest): ActionResponse {
        val action = GlobalAction.resolve(req) ?: return ActionResponse(
            ok = false, action = "global", errorCode = "UNSUPPORTED_GLOBAL_ACTION",
            detail = "Unsupported global action. Raw hardware keycodes require ADB.",
        )
        if (action == GlobalAction.BACK) {
            onGlobalBackDispatched?.invoke()
        }
        val ok = service.performGlobalAction(action.id)
        return ActionResponse(ok = ok, action = "global", detail = "globalAction=${action.name.lowercase()} ok=$ok")
    }

    private suspend fun dispatchTap(
        service: AccessibilityService,
        x: Float,
        y: Float,
        durationMs: Long,
        displayId: Int,
    ): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val builder = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setDisplayId(displayId)
        }
        return dispatchGestureSuspend(service, builder.build())
    }

    private suspend fun dispatchGestureSuspend(
        service: AccessibilityService,
        gesture: GestureDescription,
    ): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val dispatched = try {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        deferred.complete(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        deferred.complete(false)
                    }
                },
                null,
            )
        } catch (_: Throwable) {
            false
        }
        if (!dispatched) return false
        return withTimeoutOrNull(6_000L) { deferred.await() } ?: false
    }

    private companion object {
        const val PROOF_ATTEMPTS = 4
        const val PROOF_POLL_MS = 60L
    }
}
