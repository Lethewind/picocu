package dev.lethewind.picocu

import dev.lethewind.picocu.ui.ConsoleFacts
import dev.lethewind.picocu.ui.ConsolePresenter
import dev.lethewind.picocu.ui.StatusTone
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceLifecycleTest {
    private var clock = 100L
    private val tracker = ServiceLifecycleTracker { clock++ }
    private val json = Json { encodeDefaults = true }

    private fun health(binding: Int, count: Int?) = HealthResponse(
        version = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE,
        sdkInt = 35,
        serviceLifecycle = tracker.recordWindows(binding, count),
        listenAddress = "127.0.0.1:18765",
        lanEnabled = false,
        lanPort = 18768,
        discoveryPort = 18769,
        canRequestPackageInstalls = false,
        uptimeMs = 20L,
        windowCount = count ?: 0,
        canTakeWindowScreenshot = true,
        canTakeDisplayScreenshot = true,
        canPerformGestures = true,
    )

    @Test
    fun connectedWithoutWindowsIsDegradedOnTheWireAndRecoversOnNextRead() {
        val binding = tracker.onServiceConnected()
        val empty = health(binding, 0)
        val body = json.parseToJsonElement(json.encodeToString(empty)).jsonObject
        assertEquals("true", body.getValue("serviceConnected").jsonPrimitive.content)
        assertEquals("false", body.getValue("ok").jsonPrimitive.content)
        assertEquals("degraded", body.getValue("healthStatus").jsonPrimitive.content)
        assertEquals("ACCESSIBILITY_WINDOWS_EMPTY", body.getValue("errorCode").jsonPrimitive.content)
        assertTrue(body.getValue("hint").jsonPrimitive.content.contains("无障碍"))
        val lifecycle = body.getValue("serviceLifecycle").jsonObject
        assertEquals("0", lifecycle.getValue("lastWindowCount").jsonPrimitive.content)
        assertEquals("100", lifecycle.getValue("lastServiceConnectedAtMs").jsonPrimitive.content)

        val recovered = health(binding, 3)
        assertTrue(recovered.ok)
        assertEquals("healthy", recovered.healthStatus)
        assertNull(recovered.errorCode)
        assertNull(recovered.hint)
        assertEquals(3, recovered.serviceLifecycle.lastWindowCount)
        assertEquals(empty.errorCode, recovered.serviceLifecycle.lastAnomalyReason)
    }

    @Test
    fun failedWindowQueryKeepsLastCountAndReportsOnlyAFixedCode() {
        val binding = tracker.onServiceConnected()
        health(binding, 4)
        val failed = health(binding, null)
        assertEquals("degraded", failed.healthStatus)
        assertEquals("WINDOW_QUERY_FAILED", failed.errorCode)
        assertEquals(4, failed.serviceLifecycle.lastWindowCount)
        assertEquals("ACCESSIBILITY_WINDOWS_EMPTY", health(binding, 0).errorCode)
    }

    @Test
    fun interruptUnbindDestroyAndRebindRetainHistoryWithoutStaleHealth() {
        val first = tracker.onServiceConnected()
        tracker.onInterrupt(first)
        assertTrue(health(first, 2).ok)
        tracker.onUnbind(first)
        val unbound = health(first, 8)
        assertFalse(unbound.serviceConnected)
        assertTrue(unbound.serviceLifecycle.bindingAbnormal)
        assertEquals("unhealthy", unbound.healthStatus)
        assertEquals("ACCESSIBILITY_SERVICE_UNBOUND", unbound.errorCode)
        assertEquals("SERVICE_UNBOUND", unbound.serviceLifecycle.lastAnomalyReason)
        assertEquals(2, unbound.serviceLifecycle.lastWindowCount)
        assertTrue(unbound.hint!!.contains("无障碍"))
        tracker.onDestroy(first)
        val next = tracker.onServiceConnected()
        tracker.onDestroy(first)
        assertFalse(health(first, 7).ok)
        val restored = health(next, 1)
        assertTrue(restored.ok)
        with(restored.serviceLifecycle) {
            assertEquals(2, bindCount)
            assertEquals(101L, lastInterruptAtMs)
            assertEquals(102L, lastUnbindAtMs)
            assertEquals(103L, lastDestroyAtMs)
            assertEquals(104L, lastServiceConnectedAtMs)
            assertEquals("SERVICE_DESTROYED", lastAnomalyReason)
            assertEquals(1, lastWindowCount)
            assertFalse(bindingAbnormal)
        }
    }

    @Test
    fun consoleWarnsAboutEmptyWindowsAndPrioritizesEmergencyStop() {
        val facts = ConsoleFacts(serviceConnected = true, windowReadDegraded = true)
        assertEquals(StatusTone.WARNING, ConsolePresenter.serviceStatus(facts).tone)
        assertTrue(ConsolePresenter.heroSummary(facts).contains("无障碍"))
        assertEquals(StatusTone.WARNING, ConsolePresenter.heroSignals(facts).first().tone)
        assertEquals(StatusTone.DANGER, ConsolePresenter.serviceStatus(facts.copy(emergencyStopped = true)).tone)
    }
}
