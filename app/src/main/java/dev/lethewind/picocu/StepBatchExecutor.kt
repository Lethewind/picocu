package dev.lethewind.picocu

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement

/** What a [BatchStep] compiles to. Compilation happens for the whole batch before anything runs. */
sealed interface CompiledStep {
    val label: String

    data class Act(override val label: String, val request: ActionRequest) : CompiledStep
    data class Sleep(override val label: String, val durationMs: Long) : CompiledStep
    data class WaitFor(
        override val label: String,
        val query: NodeQuery,
        val gone: Boolean,
        val timeoutMs: Long,
    ) : CompiledStep
}

/**
 * Validates and compiles `POST /v1/run_steps` batches. Strict allowlist: anything that is not one of the
 * six interaction verbs (install, launch, safety, screenshots, raw action types...) rejects the WHOLE batch.
 */
object StepBatchCompiler {
    const val MAX_STEPS = 20
    const val MAX_WAIT_MS = 10_000L

    private val ALLOWED_GLOBALS = setOf(
        "back", "home", "recents", "notifications", "quick_settings", "dismiss_notification_shade",
    )
    private val FORWARD = setOf("down", "right", "forward")
    private val BACKWARD = setOf("up", "left", "backward")

    data class Rejection(val stepIndex: Int?, val errorCode: String, val message: String)

    sealed interface Result {
        data class Ok(val steps: List<CompiledStep>) : Result
        data class Rejected(val rejection: Rejection) : Result
    }

    private class InvalidStep(val errorCode: String, message: String) : Exception(message)

    fun compile(request: RunStepsRequest): Result {
        if (request.steps.isEmpty()) return Result.Rejected(Rejection(null, "EMPTY_BATCH", "steps must not be empty"))
        if (request.steps.size > MAX_STEPS) {
            return Result.Rejected(
                Rejection(null, "TOO_MANY_STEPS", "At most $MAX_STEPS steps per batch, got ${request.steps.size}"),
            )
        }
        val compiled = ArrayList<CompiledStep>(request.steps.size)
        for ((i, step) in request.steps.withIndex()) {
            try {
                compiled.add(compileStep(step))
            } catch (e: InvalidStep) {
                return Result.Rejected(Rejection(i, e.errorCode, "steps[$i]: ${e.message}"))
            }
        }
        return Result.Ok(compiled)
    }

    private fun invalid(message: String): Nothing = throw InvalidStep("INVALID_STEP", message)

    private fun compileStep(step: BatchStep): CompiledStep {
        val rawAction = step.action.trim()
        val rawOp = step.op?.trim().orEmpty()
        if (rawAction.isNotEmpty() && rawOp.isNotEmpty() && !rawAction.equals(rawOp, ignoreCase = true)) {
            invalid("action '$rawAction' conflicts with op '$rawOp'")
        }
        val action = (if (rawAction.isNotEmpty()) rawAction else rawOp).lowercase()
        val query = targetOf(step)
        // With coordinates, a lone windowId binds the gesture to that window instead of selecting its root node.
        val windowOnly = query?.windowId != null && query == NodeQuery(windowId = query.windowId)
        return when (action) {
            "click" -> CompiledStep.Act(
                action,
                when {
                    query != null && !(windowOnly && step.x != null && step.y != null) -> ActionRequest(
                        type = "click_node", query = query, displayId = step.displayId, fallbackTap = step.fallbackTap,
                    )
                    step.x != null && step.y != null -> {
                        requireFinite(step.x, step.y)
                        ActionRequest(
                            type = "tap", x = step.x, y = step.y, displayId = step.displayId, windowId = query?.windowId,
                        )
                    }
                    else -> invalid("click needs a target (query / ref / viewId) or x and y")
                },
            )
            "set_text" -> CompiledStep.Act(
                action,
                ActionRequest(
                    type = "set_text",
                    query = query,
                    text = step.text ?: invalid("set_text needs text"),
                    submit = step.submit,
                ),
            )
            "scroll" -> {
                val type = when (step.direction?.trim()?.lowercase()) {
                    in FORWARD -> "scroll_forward"
                    in BACKWARD -> "scroll_backward"
                    else -> invalid("scroll needs direction: ${(FORWARD + BACKWARD).joinToString("/")}")
                }
                CompiledStep.Act(
                    action,
                    ActionRequest(type = type, query = query ?: invalid("scroll needs a target (query / ref / viewId)")),
                )
            }
            "swipe" -> {
                val x1 = step.x1 ?: invalid("swipe needs x1")
                val y1 = step.y1 ?: invalid("swipe needs y1")
                val x2 = step.x2 ?: invalid("swipe needs x2")
                val y2 = step.y2 ?: invalid("swipe needs y2")
                requireFinite(x1, y1, x2, y2)
                CompiledStep.Act(
                    action,
                    ActionRequest(
                        type = "swipe", x1 = x1, y1 = y1, x2 = x2, y2 = y2,
                        durationMs = step.durationMs, displayId = step.displayId, windowId = query?.windowId,
                    ),
                )
            }
            "wait" -> if (query != null) {
                CompiledStep.WaitFor(action, query, step.gone, (step.timeoutMs ?: 5_000L).coerceIn(100L, MAX_WAIT_MS))
            } else {
                val ms = step.durationMs ?: step.timeoutMs ?: invalid("wait needs durationMs or a target")
                CompiledStep.Sleep(action, ms.coerceIn(0L, MAX_WAIT_MS))
            }
            "global" -> {
                val name = step.globalAction?.trim()?.lowercase()
                if (name !in ALLOWED_GLOBALS) invalid("globalAction must be one of ${ALLOWED_GLOBALS.joinToString("/")}")
                CompiledStep.Act(action, ActionRequest(type = "global", globalAction = name))
            }
            else -> throw InvalidStep(
                "ACTION_NOT_ALLOWED",
                "action '${step.action.take(40)}' is not allowed; use click/set_text/scroll/swipe/wait/global",
            )
        }
    }

    private fun targetOf(step: BatchStep): NodeQuery? {
        val flat = NodeQuery(
            ref = step.ref, snapshotId = step.snapshotId, windowId = step.windowId, viewId = step.viewId,
        )
        if (step.query != null) {
            if (flat.hasExplicitSelector()) invalid("use either query or ref/viewId/windowId, not both")
            if (!step.query.hasExplicitSelector()) invalid("query has no selector")
        }
        val target = step.query ?: flat.takeIf { it.hasExplicitSelector() } ?: return null
        if (!target.ref.isNullOrBlank() && target.snapshotId == null) invalid("ref needs snapshotId")
        return target
    }

    private fun requireFinite(vararg values: Float) {
        if (values.any { it.isNaN() || it.isInfinite() }) invalid("coordinates must be finite")
    }
}

/**
 * Runs a compiled batch on-device in one HTTP round trip.
 *
 * Every step goes through [ActionGate] on its own, so emergency stop and the sensitive-screen guard are
 * evaluated against the LIVE screen immediately before each step. A stop or a guard refusal always ends
 * the batch, whatever `stopOnError` says; it is never recorded as a skipped step.
 */
class StepBatchExecutor(
    private val gate: ActionGate,
    private val emergencyStopManager: EmergencyStopManager,
    private val host: Host,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    interface Host {
        fun windows(): List<WindowFacts>
        fun device(): DeviceFacts
        fun resolveGuard(request: ActionRequest): ActionGuardResolution
        suspend fun perform(request: ActionRequest, observe: Boolean): ActionResponse
        suspend fun isPresent(query: NodeQuery): Boolean

        /** Runs inside the gate; returns the tree diff (or full tree) relative to [sinceSnapshot]. */
        suspend fun observeTree(sinceSnapshot: Long): JsonElement
    }

    private sealed interface StepOutcome {
        data class Finished(val result: StepResult) : StepOutcome
        data class Refused(val ruleId: String) : StepOutcome
        data class Stopped(val epoch: Long, val reason: String?) : StepOutcome
    }

    suspend fun run(request: RunStepsRequest, source: String): Pair<Int, RunStepsResponse> {
        val start = nowMs()
        val total = request.steps.size
        val steps = when (val c = StepBatchCompiler.compile(request)) {
            is StepBatchCompiler.Result.Ok -> c.steps
            is StepBatchCompiler.Result.Rejected -> return 400 to RunStepsResponse(
                ok = false,
                totalSteps = total,
                completedSteps = 0,
                failedStep = c.rejection.stepIndex,
                code = 400,
                errorCode = c.rejection.errorCode,
                error = c.rejection.message,
                retryable = false,
            )
        }

        // One epoch for the whole batch: a stop that is resumed mid-batch must not let the rest run
        val epoch = emergencyStopManager.currentEpoch
        val results = ArrayList<StepResult>(steps.size)

        fun response(
            ok: Boolean,
            failedStep: Int? = null,
            code: Int? = null,
            errorCode: String? = null,
            error: String? = null,
            ruleId: String? = null,
            tree: JsonElement? = null,
        ) = RunStepsResponse(
            ok = ok,
            totalSteps = total,
            completedSteps = results.count { it.ok },
            results = results.toList(),
            failedStep = failedStep,
            code = code,
            errorCode = errorCode,
            error = error,
            ruleId = ruleId,
            retryable = if (code != null) false else null,
            tree = tree,
            durationMs = nowMs() - start,
        )

        fun stopped(at: Int?, o: StepOutcome.Stopped) = 423 to response(
            ok = false,
            failedStep = at,
            code = 423,
            errorCode = "EMERGENCY_STOPPED",
            error = "Batch aborted by emergency stop (epoch=${o.epoch}, reason=${o.reason ?: "STOPPED"}); resume locally on headset",
        )

        fun refused(at: Int?, ruleId: String) = 403 to response(
            ok = false,
            failedStep = at,
            code = 403,
            errorCode = ActionResponse.ERROR_SENSITIVE_BLOCKED,
            error = "Batch aborted: blocked by SensitiveScreenGuard (rule=$ruleId)",
            ruleId = ruleId,
        )

        for ((i, step) in steps.withIndex()) {
            if (nowMs() - start > MAX_BATCH_MS) {
                return 200 to response(
                    ok = false,
                    failedStep = i,
                    errorCode = "BATCH_TIMEOUT",
                    error = "Batch exceeded ${MAX_BATCH_MS}ms before steps[$i]",
                )
            }
            // Let the previous step's window transition surface before judging the screen for this one
            if (i > 0 && steps[i - 1] is CompiledStep.Act) {
                interruptibleDelay(settleMs, epoch)?.let { return stopped(i, it) }
            }
            when (val outcome = runStep(i, step, request.effectiveObserve, source, epoch)) {
                is StepOutcome.Stopped -> return stopped(i, outcome)
                is StepOutcome.Refused -> return refused(i, outcome.ruleId)
                is StepOutcome.Finished -> {
                    results.add(outcome.result)
                    if (!outcome.result.ok && request.stopOnError) break
                }
            }
        }

        val firstFailure = results.firstOrNull { !it.ok }
        var tree: JsonElement? = null
        if (request.sinceSnapshot != null) {
            interruptibleDelay(settleMs, epoch)?.let { return stopped(null, it) }
            when (
                val observed = gated("run_steps:observe", false, source, GuardRequest(GuardOperation.READ_TREE), epoch) {
                    host.observeTree(request.sinceSnapshot)
                }
            ) {
                is GateResult.Done -> tree = observed.value
                is GateResult.Stopped -> return stopped(null, StepOutcome.Stopped(observed.epoch, observed.reason))
                is GateResult.Denied -> return refused(null, observed.ruleId)
            }
        }
        return 200 to response(
            ok = firstFailure == null,
            failedStep = firstFailure?.index,
            errorCode = firstFailure?.let { it.errorCode ?: "STEP_FAILED" },
            error = firstFailure?.let { "steps[${it.index}] ${it.action} failed: ${it.detail ?: "unknown"}" },
            tree = tree,
        )
    }

    private suspend fun runStep(
        index: Int,
        step: CompiledStep,
        observe: Boolean,
        source: String,
        epoch: Long,
    ): StepOutcome {
        val start = nowMs()
        fun finished(ok: Boolean, detail: String, errorCode: String? = null) = StepOutcome.Finished(
            StepResult(index, step.label, ok, detail, errorCode, durationMs = nowMs() - start),
        )
        return when (step) {
            is CompiledStep.Sleep -> {
                // Same live check as any other step, then sleep outside the gate so nothing else is blocked
                when (val g = gated("run_steps:wait", false, source, GuardRequest(GuardOperation.READ_TREE), epoch) {}) {
                    is GateResult.Stopped -> StepOutcome.Stopped(g.epoch, g.reason)
                    is GateResult.Denied -> StepOutcome.Refused(g.ruleId)
                    is GateResult.Done -> interruptibleDelay(step.durationMs, epoch)
                        ?: finished(true, "waited ${step.durationMs}ms")
                }
            }
            is CompiledStep.WaitFor -> waitFor(step, source, epoch, start, ::finished)
            is CompiledStep.Act -> act(index, step, observe, source, epoch, start, ::finished)
        }
    }

    private suspend fun waitFor(
        step: CompiledStep.WaitFor,
        source: String,
        epoch: Long,
        start: Long,
        finished: (Boolean, String, String?) -> StepOutcome,
    ): StepOutcome {
        val guard = GuardRequest(
            GuardOperation.READ_TREE, targetWindowId = step.query.windowId, targetPackage = step.query.pkg,
        )
        while (true) {
            when (val g = gated("run_steps:wait", false, source, guard, epoch) { host.isPresent(step.query) }) {
                is GateResult.Stopped -> return StepOutcome.Stopped(g.epoch, g.reason)
                is GateResult.Denied -> return StepOutcome.Refused(g.ruleId)
                is GateResult.Done -> if (g.value != step.gone) {
                    return finished(true, if (step.gone) "target disappeared" else "target appeared", null)
                }
            }
            if (nowMs() - start >= step.timeoutMs) {
                return finished(false, "timed out after ${step.timeoutMs}ms", "WAIT_TIMEOUT")
            }
            interruptibleDelay(WAIT_POLL_MS, epoch)?.let { return it }
        }
    }

    private suspend fun act(
        index: Int,
        step: CompiledStep.Act,
        observe: Boolean,
        source: String,
        epoch: Long,
        start: Long,
        finished: (Boolean, String, String?) -> StepOutcome,
    ): StepOutcome {
        val guard = when (val r = host.resolveGuard(step.request)) {
            is ActionGuardResolution.Valid -> r.guardRequest
            is ActionGuardResolution.Reject -> return finished(false, r.message, r.errorCode)
        }
        val gateResult = try {
            gated("run_steps:${step.request.type}", true, source, guard, epoch) { host.perform(step.request, observe) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return finished(false, "Step error: ${t.javaClass.simpleName}", "STEP_ERROR")
        }
        return when (gateResult) {
            is GateResult.Stopped -> StepOutcome.Stopped(gateResult.epoch, gateResult.reason)
            is GateResult.Denied -> StepOutcome.Refused(gateResult.ruleId)
            is GateResult.Done -> {
                val r = gateResult.value
                if (r.blockedRuleId != null) {
                    StepOutcome.Refused(r.blockedRuleId)
                } else {
                    StepOutcome.Finished(
                        StepResult(
                            index = index,
                            action = step.label,
                            ok = r.ok,
                            detail = r.detail,
                            errorCode = r.errorCode,
                            matchedRef = r.matchedRef,
                            refRefreshed = r.refRefreshed,
                            usedFallbackTap = r.usedFallbackTap,
                            axVerified = r.axVerified,
                            axEvidence = r.axEvidence,
                            durationMs = nowMs() - start,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun <T> gated(
        name: String,
        isWrite: Boolean,
        source: String,
        guard: GuardRequest,
        epoch: Long,
        block: suspend () -> T,
    ): GateResult<T> = gate.run(
        operationName = name,
        isWriteControl = isWrite,
        source = source,
        guardRequest = guard,
        windowsProvider = { host.windows() },
        deviceProvider = { host.device() },
        requiredEpoch = epoch,
        block = block,
    )

    /** Sleeps in short slices; returns non-null as soon as an emergency stop happened. */
    private suspend fun interruptibleDelay(durationMs: Long, epoch: Long): StepOutcome.Stopped? {
        var remaining = durationMs
        while (true) {
            if (emergencyStopManager.isStopped || emergencyStopManager.currentEpoch != epoch) {
                val s = emergencyStopManager.snapshot()
                return StepOutcome.Stopped(s.epoch, s.stopReason)
            }
            if (remaining <= 0L) return null
            val slice = minOf(remaining, STOP_POLL_MS)
            delay(slice)
            remaining -= slice
        }
    }

    companion object {
        const val DEFAULT_SETTLE_MS = 120L
        const val MAX_BATCH_MS = 60_000L
        private const val WAIT_POLL_MS = 150L
        private const val STOP_POLL_MS = 50L
    }
}
