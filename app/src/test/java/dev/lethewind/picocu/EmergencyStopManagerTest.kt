package dev.lethewind.picocu

import android.view.KeyEvent
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class EmergencyStopManagerTest {

    @Test
    fun transitionsLifecycleStatesAndPersistsStopAcrossRestarts() = runBlocking {
        val store = InMemorySafetyStore()
        val mgr = EmergencyStopManager(store = store, lingerMs = 80L)

        assertEquals(ControlState.IDLE, mgr.snapshot().state)
        assertFalse(mgr.isStopped)
        assertFalse(mgr.isEngaged)

        // Begin remote write control
        val epoch = mgr.beginOperation("action:tap", isWriteControl = true, source = "LAN")
        assertNotNull(epoch)
        assertEquals(ControlState.CONTROLLING, mgr.snapshot().state)
        assertTrue(mgr.isEngaged)

        // Finish -> enters LINGERING -> then returns to IDLE
        mgr.finishOperation(epoch!!)
        assertEquals(ControlState.LINGERING, mgr.snapshot().state)
        assertTrue(mgr.isEngaged)
        delay(150L)
        assertEquals(ControlState.IDLE, mgr.snapshot().state)
        assertFalse(mgr.isEngaged)

        // Emergency stop -> persists across simulated service restart (CTL-07)
        val stoppedSnap = mgr.emergencyStop(StopReason.OVERLAY_BUTTON, "User clicked stop")
        assertEquals(ControlState.EMERGENCY_STOPPED, stoppedSnap.state)
        assertTrue(stoppedSnap.emergencyStopped)
        assertEquals(1L, stoppedSnap.epoch)
        assertNull(mgr.beginOperation("action:click", isWriteControl = true, source = "LAN"))

        val restartedMgr = EmergencyStopManager(store = store, lingerMs = 80L)
        assertTrue("Restarted service must remain EMERGENCY_STOPPED", restartedMgr.isStopped)
        assertEquals(ControlState.EMERGENCY_STOPPED, restartedMgr.snapshot().state)
        assertEquals(1L, restartedMgr.currentEpoch)
        assertEquals(StopReason.OVERLAY_BUTTON.name, restartedMgr.snapshot().stopReason)

        // Explicit local resume clears persisted lock
        val resumed = restartedMgr.resume("MAIN_ACTIVITY")
        assertFalse(resumed.emergencyStopped)
        assertEquals(ControlState.IDLE, resumed.state)

        val afterResumeRestart = EmergencyStopManager(store = store, lingerMs = 80L)
        assertFalse(afterResumeRestart.isStopped)
    }

    @Test
    fun actionGateCancelsInFlightOperationAndBlocksQueuedRequestsOnStop() = runBlocking {
        val cancelledFlag = AtomicBoolean(false)
        val mgr = EmergencyStopManager(
            store = InMemorySafetyStore(),
            lingerMs = 0L,
            onCancelInFlight = { cancelledFlag.set(true) },
        )
        val guard = SensitiveScreenGuard()
        val gate = ActionGate(mgr, guard)
        val cleanWindows = listOf(
            WindowFacts(
                windowId = 1,
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                packageName = "dev.lethewind.bilispace",
                bounds = BoundsDto(0, 0, 1200, 900),
            ),
        )
        val device = DeviceFacts()

        val entered = CompletableDeferred<Unit>()
        val queuedExecuted = AtomicInteger(0)

        // Launch a long-running operation inside ActionGate
        val inFlight = async {
            gate.run(
                operationName = "action:swipe",
                isWriteControl = true,
                source = "LAN",
                guardRequest = GuardRequest(GuardOperation.GESTURE),
                windowsProvider = { cleanWindows },
                deviceProvider = { device },
            ) {
                entered.complete(Unit)
                delay(5_000L)
                "should_not_complete"
            }
        }
        entered.await()

        // Queue 5 more operations behind the mutex (CTL-04)
        val queued = (1..5).map { idx ->
            async {
                gate.run(
                    operationName = "action:tap_$idx",
                    isWriteControl = true,
                    source = "LAN",
                    guardRequest = GuardRequest(GuardOperation.CLICK),
                    windowsProvider = { cleanWindows },
                    deviceProvider = { device },
                ) {
                    queuedExecuted.incrementAndGet()
                    "queued_$idx"
                }
            }
        }
        delay(30L)

        // Trigger emergency stop!
        mgr.emergencyStop(StopReason.HARDWARE_KEY, "Volume key pressed")

        val inFlightRes = inFlight.await()
        assertTrue("In-flight action must resolve to Stopped", inFlightRes is GateResult.Stopped)
        assertTrue("onCancelInFlight callback must be invoked", cancelledFlag.get())

        for (q in queued) {
            val r = q.await()
            assertTrue("Queued action must be Stopped", r is GateResult.Stopped)
        }
        assertEquals("Zero queued actions may execute after stop", 0, queuedExecuted.get())

        // Subsequent requests also return Stopped until local resume
        val afterStop = gate.run(
            operationName = "action:tap_after",
            isWriteControl = true,
            source = "LAN",
            guardRequest = GuardRequest(GuardOperation.CLICK),
            windowsProvider = { cleanWindows },
            deviceProvider = { device },
        ) { "nope" }
        assertTrue(afterStop is GateResult.Stopped)

        // Resume restores normal execution
        mgr.resume("OVERLAY_BUTTON")
        val afterResume = gate.run(
            operationName = "action:tap_resumed",
            isWriteControl = true,
            source = "LAN",
            guardRequest = GuardRequest(GuardOperation.CLICK),
            windowsProvider = { cleanWindows },
            deviceProvider = { device },
        ) { "ok_resumed" }
        assertTrue(afterResume is GateResult.Done)
        assertEquals("ok_resumed", (afterResume as GateResult.Done).value)
    }

    @Test
    fun actionGateRechecksSensitiveScreenAfterScreenshotCapture() = runBlocking {
        val mgr = EmergencyStopManager(store = InMemorySafetyStore(), lingerMs = 0L)
        val guard = SensitiveScreenGuard()
        val gate = ActionGate(mgr, guard)
        val cleanWin = WindowFacts(1, type = AccessibilityWindowInfo.TYPE_APPLICATION, packageName = "dev.lethewind.bilispace")
        val pwdWin = WindowFacts(
            2,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            packageName = "com.example.login",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 200, 60), isPassword = true, editable = true)),
        )

        var currentWindows = listOf(cleanWin)
        val res = gate.run(
            operationName = "screenshot",
            isWriteControl = false,
            source = "LAN",
            guardRequest = GuardRequest(GuardOperation.SCREENSHOT_DISPLAY),
            windowsProvider = { currentWindows },
            deviceProvider = { DeviceFacts() },
            recheckGuardAfter = true,
        ) {
            // Simulate screen switching to a password page while screenshot was in flight (GRD-08)
            currentWindows = listOf(pwdWin)
            "raw_bitmap_bytes"
        }

        assertTrue("Post-capture sensitive switch must discard bitmap and return Denied", res is GateResult.Denied)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, (res as GateResult.Denied).ruleId)
    }

    @Test
    fun hardwareKeyDetectorHandlesVolumeStopDoubleBackAndIdlePassthrough() {
        val detector = EmergencyKeyDetector(doubleBackWindowMs = 600L, programmaticBackSuppressMs = 400L)

        // Idle -> passes volume and back keys untouched (CTL-06)
        assertEquals(
            KeyDecision.PASS,
            detector.onKey(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, 1000L, 0, isEngaged = false),
        )
        assertEquals(
            KeyDecision.PASS,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 1100L, 0, isEngaged = false),
        )

        // Engaged -> volume key immediately stops and consumes DOWN + matching UP
        assertEquals(
            KeyDecision.STOP_AND_CONSUME,
            detector.onKey(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_DOWN, 2000L, 0, isEngaged = true),
        )
        assertEquals(
            KeyDecision.CONSUME,
            detector.onKey(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.ACTION_UP, 2050L, 0, isEngaged = false),
        )

        // Engaged -> double-press BACK within 600ms stops; first press passes (CTL-05)
        assertEquals(
            KeyDecision.PASS,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 3000L, 0, isEngaged = true),
        )
        assertEquals(
            KeyDecision.STOP_AND_CONSUME,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 3450L, 0, isEngaged = true),
        )

        // Programmatic `global back` is suppressed so automation never stops itself
        detector.recordProgrammaticBack(nowMs = 5000L)
        assertEquals(
            KeyDecision.PASS,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 5100L, 0, isEngaged = true),
        )
        assertEquals(
            KeyDecision.PASS,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 5200L, 0, isEngaged = true),
        )

        // P1-back-clock: Once the 400ms uptime suppression window expires, double-press BACK works again!
        assertEquals(
            KeyDecision.PASS,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 5500L, 0, isEngaged = true),
        )
        assertEquals(
            KeyDecision.STOP_AND_CONSUME,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 5750L, 0, isEngaged = true),
        )

        // Even if a mismatched wall-clock timestamp were ever supplied, uptime-clock double-back is NOT bricked
        detector.recordProgrammaticBack(nowMs = 1_790_000_000_000L)
        assertEquals(
            KeyDecision.PASS,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 12_000L, 0, isEngaged = true),
        )
        assertEquals(
            KeyDecision.STOP_AND_CONSUME,
            detector.onKey(KeyEvent.KEYCODE_BACK, KeyEvent.ACTION_DOWN, 12_250L, 0, isEngaged = true),
        )
    }

    @Test
    fun p2StopInflightRegistersJobLazilyBeforeExecutionAndRecordsResumeAudit() = runBlocking {
        val store = InMemorySafetyStore()
        var fakeClock = 10_000L
        val mgr = EmergencyStopManager(store = store, lingerMs = 0L, nowMs = { fakeClock })
        val guard = SensitiveScreenGuard()
        val gate = ActionGate(mgr, guard)
        val cleanWindows = listOf(
            WindowFacts(1, type = AccessibilityWindowInfo.TYPE_APPLICATION, packageName = "dev.lethewind.bilispace"),
        )

        // Attach a listener that fires emergencyStop() the instant beginOperation notifies CONTROLLING
        // With CoroutineStart.LAZY, block() must NEVER execute even a single instruction if stopped right at registration!
        val blockRuns = AtomicInteger(0)
        val listener: (SafetySnapshot) -> Unit = { snap ->
            if (snap.state == ControlState.CONTROLLING) {
                mgr.emergencyStop(StopReason.OVERLAY_BUTTON, "Immediate race stop")
            }
        }
        mgr.addListener(listener)
        val res = gate.run(
            operationName = "diagnostics:reset",
            isWriteControl = true,
            source = "LAN",
            guardRequest = GuardRequest(GuardOperation.RESET_DIAGNOSTICS, targetPackage = "dev.lethewind.bilispace"),
            windowsProvider = { cleanWindows },
            deviceProvider = { DeviceFacts() },
        ) {
            blockRuns.incrementAndGet()
            "must_not_run"
        }
        mgr.removeListener(listener)

        assertTrue("Expected GateResult.Stopped on race stop", res is GateResult.Stopped)
        assertEquals("Lazy-registered block must NOT run when stopped during registration", 0, blockRuns.get())

        // Diagnostics reset remains blocked with Stopped while emergency stopped
        val blockedReset = gate.run(
            operationName = "diagnostics:reset",
            isWriteControl = true,
            source = "LOOPBACK",
            guardRequest = GuardRequest(GuardOperation.RESET_DIAGNOSTICS, targetPackage = "dev.lethewind.bilispace"),
            windowsProvider = { cleanWindows },
            deviceProvider = { DeviceFacts() },
        ) { "no" }
        assertTrue(blockedReset is GateResult.Stopped)

        // P2-resume-adb: Resume records explicit audit metadata and persists it
        fakeClock = 25_000L
        val resumed = mgr.resume(resumedBy = "LOOPBACK_ADB", resumeChannel = "LOOPBACK_127_0_0_1")
        assertFalse(resumed.emergencyStopped)
        assertEquals("LOOPBACK_ADB", resumed.resumedBy)
        assertEquals("LOOPBACK_127_0_0_1", resumed.resumeChannel)
        assertEquals(25_000L, resumed.resumedAtMs)

        val reloaded = EmergencyStopManager(store = store, lingerMs = 0L)
        assertEquals("LOOPBACK_ADB", reloaded.snapshot().resumedBy)
        assertEquals("LOOPBACK_127_0_0_1", reloaded.snapshot().resumeChannel)
        assertEquals(25_000L, reloaded.snapshot().resumedAtMs)
    }

    @Test
    fun p2OverlayLifecycleGateDetachesSynchronouslyAndSuppressesLateCallbacks() {
        val pending = ArrayList<Runnable>()
        var cancelledCount = 0
        val mainThread = Thread.currentThread()
        val gate = OverlayLifecycleGate(
            isMainThread = { Thread.currentThread() === mainThread },
            postToMain = { r -> synchronized(pending) { pending.add(r) } },
            cancelPendingMainCallbacks = {
                cancelledCount++
                synchronized(pending) { pending.clear() }
            },
        )

        val attachCalls = AtomicInteger(0)
        val detachCalls = AtomicInteger(0)

        // Queue a pending render callback before stop()
        assertTrue(gate.postIfAlive { attachCalls.incrementAndGet() })
        val staleCallback = synchronized(pending) { pending.first() }

        // Destroy synchronously on main thread
        assertTrue(gate.destroyAndDetachSync { detachCalls.incrementAndGet() })
        assertTrue(gate.isDestroyed)
        assertEquals(1, detachCalls.get())
        assertEquals(1, cancelledCount)
        assertTrue(synchronized(pending) { pending.isEmpty() })

        // Even if a previously grabbed Runnable still fires late, destroyed guard prevents re-attach!
        staleCallback.run()
        assertEquals(0, attachCalls.get())

        // New postIfAlive calls after destroy are rejected immediately
        assertFalse(gate.postIfAlive { attachCalls.incrementAndGet() })
        assertEquals(0, attachCalls.get())
    }

    /** Records whether writes went through commit() or apply(). */
    private class RecordingPrefs(var commitResult: Boolean = true) : android.content.SharedPreferences {
        val data = HashMap<String, Any?>()
        var commits = 0
        var applies = 0

        override fun getAll(): MutableMap<String, *> = data
        override fun getString(key: String?, defValue: String?) = data[key] as String? ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = defValue
        override fun getLong(key: String?, defValue: Long) = data[key] as Long? ?: defValue
        override fun getFloat(key: String?, defValue: Float) = defValue
        override fun getBoolean(key: String?, defValue: Boolean) = data[key] as Boolean? ?: defValue
        override fun contains(key: String?) = key in data
        override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit() = object : android.content.SharedPreferences.Editor {
            private val pending = HashMap<String, Any?>()
            private fun put(k: String?, v: Any?) = apply { pending[k!!] = v }
            override fun putString(key: String?, value: String?) = put(key, value)
            override fun putStringSet(key: String?, values: MutableSet<String>?) = put(key, values)
            override fun putInt(key: String?, value: Int) = put(key, value)
            override fun putLong(key: String?, value: Long) = put(key, value)
            override fun putFloat(key: String?, value: Float) = put(key, value)
            override fun putBoolean(key: String?, value: Boolean) = put(key, value)
            override fun remove(key: String?) = put(key, null)
            override fun clear() = this
            override fun commit(): Boolean {
                commits++
                if (commitResult) data.putAll(pending)
                return commitResult
            }

            override fun apply() {
                applies++
                data.putAll(pending)
            }
        }
    }

    @Test
    fun emergencyStopIsCommittedSynchronouslyInOneBatch() {
        val prefs = RecordingPrefs()
        val manager = EmergencyStopManager(store = SharedPreferencesSafetyStore(prefs))
        manager.emergencyStop(StopReason.HARDWARE_KEY, "k")
        assertEquals(1, prefs.commits)
        assertEquals(0, prefs.applies)
        assertTrue("a new process must come up locked", EmergencyStopManager(store = SharedPreferencesSafetyStore(prefs)).isStopped)

        manager.resume()
        assertEquals(0, prefs.applies)
        assertFalse(EmergencyStopManager(store = SharedPreferencesSafetyStore(prefs)).isStopped)

        val broken = EmergencyStopManager(store = SharedPreferencesSafetyStore(RecordingPrefs(commitResult = false)))
        broken.emergencyStop(StopReason.HARDWARE_KEY)
        assertTrue("disk failure must not release the in-memory lock", broken.isStopped)
    }
}
