package dev.lethewind.picocu

import dev.lethewind.picocu.ui.SpatialUiLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SpatialUiTest {

    @Test
    fun tokenMaskingShowsOnlyFirst4AndLast4WithoutLeakingPlaintext() {
        val raw = "a1b2c3d4e5f60718293a4b5c6d7e8f9011223344556677889900aabbccdd9f0e"
        val masked = SpatialUiLogic.maskTokenPreview(raw)

        assertEquals("a1b2••••9f0e", masked)
        assertFalse("Masked token must never contain middle characters", masked.contains("c3d4"))
        assertFalse("Masked token must never equal raw token", masked == raw)

        // Short or empty inputs stay fully redacted
        assertEquals("未生成", SpatialUiLogic.maskTokenPreview(null))
        assertEquals("未生成", SpatialUiLogic.maskTokenPreview(""))
        assertEquals("未生成", SpatialUiLogic.maskTokenPreview("   "))
        assertEquals("••••••", SpatialUiLogic.maskTokenPreview("12345678"))
        assertEquals("abcd••••efgh", SpatialUiLogic.maskTokenPreview("abcdXefgh"))
    }

    @Test
    fun lanInterfaceSummaryNeverLeaksRawIpAddresses() {
        val none = SpatialUiLogic.formatLanInterfaceSummary(0)
        val ready = SpatialUiLogic.formatLanInterfaceSummary(2)

        assertTrue(none.contains("未检测到"))
        assertTrue(ready.contains("2 个接口"))
        val ipv4Regex = Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b")
        assertFalse(ipv4Regex.containsMatchIn(none))
        assertFalse(ipv4Regex.containsMatchIn(ready))
    }

    @Test
    fun responsiveBreakpointKeepsDefaultSpatialWindowInDualColumn() {
        for (narrow in listOf(0, 336, 432, 600, 679)) {
            assertEquals(SpatialUiLogic.DashboardLayoutMode.SINGLE_COLUMN, SpatialUiLogic.resolveLayoutMode(narrow))
        }
        for (wide in listOf(680, 760, 980, 1280, 1600)) {
            assertEquals(SpatialUiLogic.DashboardLayoutMode.DUAL_COLUMN, SpatialUiLogic.resolveLayoutMode(wide))
        }
        // PICO OS allocates 2px per nominal dp while the app renders at density 2.5
        val effectiveDefaultWidth = (980 * 2 / 2.5f).toInt()
        assertEquals(784, effectiveDefaultWidth)
        assertEquals(
            SpatialUiLogic.DashboardLayoutMode.DUAL_COLUMN,
            SpatialUiLogic.resolveLayoutMode(effectiveDefaultWidth),
        )
    }

    @Test
    fun blocklistValidationAndFormattingHandlesExactWildcardAndInvalidRules() {
        val exact = SpatialUiLogic.validateBlocklistPattern("  Com.Example.Vault  ")
        assertTrue(exact is SpatialUiLogic.BlocklistValidation.Valid)
        assertEquals("com.example.vault", (exact as SpatialUiLogic.BlocklistValidation.Valid).normalized)
        assertEquals("精确包名", SpatialUiLogic.formatBlocklistEntryType(exact.normalized))

        val prefix = SpatialUiLogic.validateBlocklistPattern("com.example.secret.*")
        assertTrue(prefix is SpatialUiLogic.BlocklistValidation.Valid)
        assertEquals("com.example.secret.*", (prefix as SpatialUiLogic.BlocklistValidation.Valid).normalized)
        assertEquals("前缀通配", SpatialUiLogic.formatBlocklistEntryType(prefix.normalized))

        val topPrefix = SpatialUiLogic.validateBlocklistPattern("com.*")
        assertTrue(topPrefix is SpatialUiLogic.BlocklistValidation.Valid)

        // Invalid rules must be rejected
        assertTrue(SpatialUiLogic.validateBlocklistPattern("") is SpatialUiLogic.BlocklistValidation.Invalid)
        assertTrue(SpatialUiLogic.validateBlocklistPattern("   ") is SpatialUiLogic.BlocklistValidation.Invalid)
        assertTrue(SpatialUiLogic.validateBlocklistPattern("*") is SpatialUiLogic.BlocklistValidation.Invalid)
        assertTrue(SpatialUiLogic.validateBlocklistPattern(".*") is SpatialUiLogic.BlocklistValidation.Invalid)
        assertTrue(SpatialUiLogic.validateBlocklistPattern("singleword") is SpatialUiLogic.BlocklistValidation.Invalid)
        assertTrue(SpatialUiLogic.validateBlocklistPattern("com.has space.app") is SpatialUiLogic.BlocklistValidation.Invalid)
        assertTrue(SpatialUiLogic.validateBlocklistPattern("com.bad/char") is SpatialUiLogic.BlocklistValidation.Invalid)
        assertTrue(
            SpatialUiLogic.validateBlocklistPattern(SpatialUiLogic.DEFAULT_OWN_PACKAGE)
                is SpatialUiLogic.BlocklistValidation.Invalid,
        )

        // Sorting & dedup
        assertEquals(
            listOf("com.alpha.app", "com.bank.*", "dev.lethewind.demo"),
            SpatialUiLogic.sortBlocklist(listOf("dev.lethewind.demo", "com.bank.*", "com.alpha.app", "com.bank.*", "  ")),
        )
    }

    @Test
    fun blocklistIntegratesCleanlyWithExistingSensitiveScreenGuardApi() {
        val guard = SensitiveScreenGuard(store = InMemorySafetyStore())
        val valid1 = SpatialUiLogic.validateBlocklistPattern("com.private.wallet") as SpatialUiLogic.BlocklistValidation.Valid
        val valid2 = SpatialUiLogic.validateBlocklistPattern("com.secret.*") as SpatialUiLogic.BlocklistValidation.Valid

        guard.addUserBlockedPackage(valid1.normalized)
        guard.addUserBlockedPackage(valid2.normalized)
        assertEquals(
            listOf("com.private.wallet", "com.secret.*"),
            SpatialUiLogic.sortBlocklist(guard.getUserConfig().blockedPackages),
        )

        guard.removeUserBlockedPackage(valid1.normalized)
        assertEquals(
            listOf("com.secret.*"),
            SpatialUiLogic.sortBlocklist(guard.getUserConfig().blockedPackages),
        )
    }

    @Test
    fun copilotBallSnapAndMenuGeometryStayWithinViewport() {
        // Left half snaps to LEFT edge
        val leftSnap = SpatialUiLogic.computeSnapTarget(
            ballLeftX = 240,
            ballTopY = 10, // above topMarginPx
            screenWidthPx = 2400,
            screenHeightPx = 1400,
            ballSizePx = 112,
            edgeMarginPx = 28,
            topMarginPx = 96,
            bottomMarginPx = 48,
        )
        assertEquals(SpatialUiLogic.SnapEdge.LEFT, leftSnap.edge)
        assertEquals(28, leftSnap.targetX)
        assertEquals(96, leftSnap.targetY)

        // Right half snaps to RIGHT edge and clamps bottom Y
        val rightSnap = SpatialUiLogic.computeSnapTarget(
            ballLeftX = 1600,
            ballTopY = 2000,
            screenWidthPx = 2400,
            screenHeightPx = 1400,
            ballSizePx = 112,
            edgeMarginPx = 28,
            topMarginPx = 96,
            bottomMarginPx = 48,
        )
        assertEquals(SpatialUiLogic.SnapEdge.RIGHT, rightSnap.edge)
        assertEquals(2400 - 112 - 28, rightSnap.targetX)
        assertEquals(1400 - 112 - 48, rightSnap.targetY)

        // Menu opens to the left of a right-docked ball, and to the right of a left-docked ball
        val menuForRightBall = SpatialUiLogic.computeMenuPosition(
            ballLeftX = rightSnap.targetX,
            ballTopY = 300,
            ballSizePx = 112,
            menuWidthPx = 608,
            estimatedMenuHeightPx = 900,
            screenWidthPx = 2400,
            screenHeightPx = 1400,
            gapPx = 24,
            edgeMarginPx = 28,
            topMarginPx = 96,
        )
        assertTrue("Menu must appear left of right-docked ball", menuForRightBall.x < rightSnap.targetX)
        assertTrue(menuForRightBall.x >= 28)

        val menuForLeftBall = SpatialUiLogic.computeMenuPosition(
            ballLeftX = leftSnap.targetX,
            ballTopY = 300,
            ballSizePx = 112,
            menuWidthPx = 608,
            estimatedMenuHeightPx = 900,
            screenWidthPx = 2400,
            screenHeightPx = 1400,
            gapPx = 24,
            edgeMarginPx = 28,
            topMarginPx = 96,
        )
        assertEquals(leftSnap.targetX + 112 + 24, menuForLeftBall.x)
    }

    @Test
    fun copilotBallCallbacksDefaultNullShowsUnconfiguredNoticeAndClosesMenu() {
        for (action in CopilotMenuAction.entries) {
            val res = CopilotBallActionDispatcher.dispatch(action, callbacks = null)
            assertFalse("Unconfigured callback must report handled=false", res.handled)
            assertTrue("Menu must close safely when backend is unconfigured", res.shouldCloseMenu)
            assertEquals(SpatialUiLogic.UNCONFIGURED_COPILOT_NOTICE, res.noticeMessage)
        }
    }

    @Test
    fun copilotBallCallbacksCustomImplementationDispatchesAllThreeSlotsSafely() {
        val askCount = AtomicInteger(0)
        val extractCount = AtomicInteger(0)
        val presetsCount = AtomicInteger(0)

        val callbacks = object : CopilotBallCallbacks {
            override fun onAskCurrentWindow() {
                askCount.incrementAndGet()
            }

            override fun onExtractToHost() {
                extractCount.incrementAndGet()
            }

            override fun onOpenPresets() {
                presetsCount.incrementAndGet()
            }
        }

        val r1 = CopilotBallActionDispatcher.dispatch(CopilotMenuAction.ASK_CURRENT_WINDOW, callbacks)
        val r2 = CopilotBallActionDispatcher.dispatch(CopilotMenuAction.EXTRACT_TO_HOST, callbacks)
        val r3 = CopilotBallActionDispatcher.dispatch(CopilotMenuAction.OPEN_PRESETS, callbacks)

        assertTrue(r1.handled && r1.shouldCloseMenu)
        assertNull(r1.noticeMessage)
        assertTrue(r2.handled && r2.shouldCloseMenu)
        assertNull(r2.noticeMessage)
        assertTrue(r3.handled && r3.shouldCloseMenu)
        assertNull(r3.noticeMessage)
        assertEquals(1, askCount.get())
        assertEquals(1, extractCount.get())
        assertEquals(1, presetsCount.get())

        // Exception inside custom callback must not crash overlay dispatch
        val throwingCallbacks = object : CopilotBallCallbacks {
            override fun onAskCurrentWindow() = error("boom")
            override fun onExtractToHost() = error("boom")
            override fun onOpenPresets() = error("boom")
        }
        val safeResult = CopilotBallActionDispatcher.dispatch(CopilotMenuAction.ASK_CURRENT_WINDOW, throwingCallbacks)
        assertTrue(safeResult.handled)
        assertTrue(safeResult.shouldCloseMenu)
    }

    @Test
    fun overlayLifecycleGateRegressionSyncTeardownAcrossThreadsAndIdempotency() {
        val fakeMainExecutor = Executors.newSingleThreadExecutor()
        try {
            var fakeMainThread: Thread? = null
            fakeMainExecutor.submit { fakeMainThread = Thread.currentThread() }.get(2, TimeUnit.SECONDS)
            assertNotNull(fakeMainThread)

            val cancelled = AtomicInteger(0)
            val detached = AtomicInteger(0)
            val lateActionRuns = AtomicInteger(0)

            val gate = OverlayLifecycleGate(
                isMainThread = { Thread.currentThread() === fakeMainThread },
                postToMain = { r -> fakeMainExecutor.execute(r) },
                cancelPendingMainCallbacks = { cancelled.incrementAndGet() },
            )

            // Off-main-thread destroy waits synchronously for detach on fakeMainThread
            val first = gate.destroyAndDetachSync(awaitTimeoutMs = 2_000L) {
                assertEquals(fakeMainThread, Thread.currentThread())
                detached.incrementAndGet()
            }
            assertTrue(first)
            assertTrue(gate.isDestroyed)
            assertEquals(1, detached.get())
            assertEquals(1, cancelled.get())

            // Second destroy returns false (idempotent) and still never allows postIfAlive
            val second = gate.destroyAndDetachSync(awaitTimeoutMs = 2_000L) {
                detached.incrementAndGet()
            }
            assertFalse(second)
            assertFalse(gate.postIfAlive { lateActionRuns.incrementAndGet() })
            assertEquals(0, lateActionRuns.get())
        } finally {
            fakeMainExecutor.shutdownNow()
        }
    }
}
