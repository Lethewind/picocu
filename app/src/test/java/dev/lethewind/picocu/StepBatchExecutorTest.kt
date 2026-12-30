package dev.lethewind.picocu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepBatchExecutorTest {
    private val normal = WindowFacts(windowId = 1, packageName = "com.example", bounds = BoundsDto(0, 0, 1000, 1000))
    private val payment = WindowFacts(windowId = 2, packageName = "com.eg.android.alipaygphone", bounds = BoundsDto(0, 0, 1000, 1000))

    private inner class Rig(
        val onPerform: suspend Rig.(ActionRequest) -> ActionResponse = { ActionResponse(true, it.type) },
    ) : StepBatchExecutor.Host {
        val stop = EmergencyStopManager(lingerMs = 0)
        var visible = listOf(normal)
        val performed = ArrayList<String>()
        var present = true
        var observedSince: Long? = null
        val executor = StepBatchExecutor(ActionGate(stop, SensitiveScreenGuard()), stop, this, settleMs = 0)

        override fun windows() = visible
        override fun device() = DeviceFacts()
        override fun resolveGuard(request: ActionRequest) = ActionGuardResolver.resolve(request) { _, _ -> null }
        override suspend fun perform(request: ActionRequest, observe: Boolean): ActionResponse {
            performed.add(request.type)
            return onPerform(request)
        }

        override suspend fun isPresent(query: NodeQuery) = present
        override suspend fun observeTree(sinceSnapshot: Long): JsonElement {
            observedSince = sinceSnapshot
            return JsonPrimitive("tree")
        }

        suspend fun run(json: String) = executor.run(Json.decodeFromString<RunStepsRequest>(json), "TEST")
    }

    private val click = """{"action":"click","query":{"text":"A"}}"""

    @Test
    fun runsAllSixVerbsAndAttachesTreeOnlyWhenAsked() = runBlocking {
        val rig = Rig()
        val (status, r) = rig.run(
            """{"observe":true,"sinceSnapshot":5,"steps":[$click,{"action":"set_text","text":"hi"},
              {"action":"scroll","viewId":"list","direction":"down"},{"action":"swipe","x1":1,"y1":1,"x2":5,"y2":5},
              {"action":"wait","durationMs":1},{"action":"wait","query":{"text":"B"}},{"action":"global","globalAction":"back"}]}""",
        )
        assertEquals(200, status)
        assertTrue(r.ok)
        assertEquals(7, r.completedSteps)
        assertEquals(listOf("click_node", "set_text", "scroll_forward", "swipe", "global"), rig.performed)
        assertEquals(5L, rig.observedSince)
        assertNull(Rig().run("""{"steps":[$click]}""").second.tree)
    }

    @Test
    fun windowIdBindsCoordinatesInsteadOfClickingTheWindowRoot() = runBlocking {
        val seen = ArrayList<ActionRequest>()
        val rig = Rig { seen.add(it); ActionResponse(true, it.type) }
        val (status, _) = rig.run(
            """{"steps":[{"action":"click","windowId":7,"x":1,"y":2},{"action":"click","windowId":7},
              {"action":"click","windowId":7,"viewId":"ok","x":1,"y":2},
              {"action":"swipe","windowId":7,"x1":1,"y1":1,"x2":5,"y2":5}]}""",
        )
        assertEquals(200, status)
        assertEquals(listOf("tap", "click_node", "click_node", "swipe"), seen.map { it.type })
        assertEquals(listOf(7, null, null, 7), seen.map { it.windowId })
    }

    @Test
    fun invalidOrForbiddenStepRejectsWholeBatchBeforeAnythingRuns() = runBlocking {
        val bad = mapOf(
            """{"action":"install"}""" to "ACTION_NOT_ALLOWED",
            """{"action":"launch"}""" to "ACTION_NOT_ALLOWED",
            """{"action":"click_node","query":{"text":"A"}}""" to "ACTION_NOT_ALLOWED",
            """{"action":"global","globalAction":"take_screenshot"}""" to "INVALID_STEP",
            """{"action":"click"}""" to "INVALID_STEP",
            """{"action":"click","ref":"@3"}""" to "INVALID_STEP",
            """{"action":"scroll","direction":"down"}""" to "INVALID_STEP",
            """{"action":"swipe","x1":1,"y1":1}""" to "INVALID_STEP",
        )
        for ((step, code) in bad) {
            val rig = Rig()
            val (status, r) = rig.run("""{"steps":[$click,$step]}""")
            assertEquals(step, 400, status)
            assertEquals(step, code, r.errorCode)
            assertEquals(1, r.failedStep)
            assertTrue(rig.performed.isEmpty())
        }
        assertEquals("TOO_MANY_STEPS", Rig().run("""{"steps":[${List(21) { click }.joinToString(",")}]}""").second.errorCode)
        assertEquals("EMPTY_BATCH", Rig().run("""{"steps":[]}""").second.errorCode)
    }

    @Test
    fun sensitiveScreenAppearingMidBatchAbortsWith403EvenIfErrorsAreTolerated() = runBlocking {
        val rig = Rig { ActionResponse(true, it.type).also { visible = listOf(payment) } }
        val (status, r) = rig.run("""{"stopOnError":false,"steps":[$click,$click,$click]}""")
        assertEquals(403, status)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_PACKAGE, r.ruleId)
        assertEquals(1, r.completedSteps)
        assertEquals(1, r.failedStep)
        assertEquals(1, rig.performed.size)

        // Refusal raised inside the action (password node, overlay hit) is a refusal too, not a failed step
        val inner = Rig { ActionResponse(false, it.type, blockedRuleId = "self.window") }
        val (s2, r2) = inner.run("""{"stopOnError":false,"steps":[$click,$click]}""")
        assertEquals(403, s2)
        assertEquals("self.window", r2.ruleId)
        assertEquals(1, inner.performed.size)
    }

    @Test
    fun emergencyStopAbortsWith423AndResumeDoesNotReviveTheBatch() = runBlocking {
        val stopped = Rig().apply { stop.emergencyStop(StopReason.HARDWARE_KEY) }
        assertEquals(423, stopped.run("""{"steps":[$click]}""").first)
        assertTrue(stopped.performed.isEmpty())

        val rig = Rig()
        val batch = async(Dispatchers.Default) { rig.run("""{"steps":[$click,{"action":"wait","durationMs":10000},$click]}""") }
        while (rig.performed.isEmpty()) delay(5)
        delay(100)
        val t0 = System.currentTimeMillis()
        rig.stop.emergencyStop(StopReason.OVERLAY_BUTTON)
        rig.stop.resume()
        val (status, r) = batch.await()
        assertTrue("wait must be interrupted promptly", System.currentTimeMillis() - t0 < 2_000)
        assertEquals(423, status)
        assertEquals("EMERGENCY_STOPPED", r.errorCode)
        assertEquals(1, r.completedSteps)
        assertEquals(1, rig.performed.size)
    }

    @Test
    fun stopOnErrorControlsOrdinaryFailuresOnly() = runBlocking {
        val body: suspend Rig.(ActionRequest) -> ActionResponse = {
            if (performed.size == 1) ActionResponse(false, it.type, "nope", errorCode = "STALE_REF") else ActionResponse(true, it.type)
        }
        val (s1, strict) = Rig(body).run("""{"steps":[$click,$click]}""")
        assertEquals(200, s1)
        assertFalse(strict.ok)
        assertEquals("STALE_REF", strict.errorCode)
        assertEquals(1, strict.results.size)

        val (_, lenient) = Rig(body).run("""{"stopOnError":false,"steps":[$click,$click]}""")
        assertFalse(lenient.ok)
        assertEquals(2, lenient.results.size)
        assertEquals(1, lenient.completedSteps)
        assertEquals(0, lenient.failedStep)

        val waiting = Rig().apply { present = false }
        assertEquals("WAIT_TIMEOUT", waiting.run("""{"steps":[{"action":"wait","viewId":"x","timeoutMs":100}]}""").second.errorCode)
        val crash = Rig { error("boom") }.run("""{"steps":[$click]}""").second
        assertEquals("STEP_ERROR", crash.errorCode)
    }
}
