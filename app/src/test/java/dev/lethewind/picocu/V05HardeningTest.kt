package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.lethewind.picocu.copilot.ActionExecutionResult
import dev.lethewind.picocu.copilot.ActionPlanPreview
import dev.lethewind.picocu.copilot.BackendDescriptor
import dev.lethewind.picocu.copilot.BackendError
import dev.lethewind.picocu.copilot.CapturedScreen
import dev.lethewind.picocu.copilot.CopilotActionPerformer
import dev.lethewind.picocu.copilot.CopilotBackend
import dev.lethewind.picocu.copilot.CopilotConfirmationHandler
import dev.lethewind.picocu.copilot.CopilotEvent
import dev.lethewind.picocu.copilot.CopilotGuardChecker
import dev.lethewind.picocu.copilot.CopilotHistorySanitizer
import dev.lethewind.picocu.copilot.CopilotOrchestrator
import dev.lethewind.picocu.copilot.CopilotRequest
import dev.lethewind.picocu.copilot.CopilotScreenProvider
import dev.lethewind.picocu.copilot.PlanConfirmation
import dev.lethewind.picocu.copilot.PlannedActionStep
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.ProbeResult
import dev.lethewind.picocu.copilot.ProposedAction
import dev.lethewind.picocu.copilot.SendPreview
import dev.lethewind.picocu.copilot.Usage
import dev.lethewind.picocu.ui.CompanionTranscript
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Real behavioral regression tests for all PicoCU v0.5.0 Opus audit P1 & P2 hardening fixes:
 * - P1-1: Clipboard SensitiveScreenGuard full per-window check (user.blocklist, window.unknown,
 *         FLAG_SECURE, multi-window shadowing, exception fail-closed -> 403 SENSITIVE_SCREEN_BLOCKED).
 * - P1-2: Session generation guard preventing cleared/cancelled/stopped in-flight Copilot turns
 *         from resurrecting history.
 * - P2-1: Quoted/JSON password redaction, clipboard label redaction, and HTTP forced redaction.
 * - P2-2/P2-3: Background/denied/timeout/URI clipboard read error visibility vs true empty clipboard.
 * - P2-4: Clipboard write via ActionGate + timeout/emergency-stop cancellation prior to setPrimaryClip.
 * - P2-5: wait_stable rejects empty/missing target windows, does not drift RefSnapshotStore on
 *         intermediate polls, and aborts with 423 on stopEpoch change.
 * - P2-6/P2-7: Monotonic snapshot sequence & generation + SendPreview history turn count.
 */
class V05HardeningTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun makeTree(
        snapshotId: Long,
        windowId: Int = 10,
        pkg: String = "dev.lethewind.demo",
        text: String = "Ready",
    ): TreeSnapshotResponse {
        val win = WindowSnapshot(
            id = windowId,
            title = "DemoApp",
            packageName = pkg,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            typeName = "APPLICATION",
            layer = 5,
            displayId = 0,
            active = true,
            focused = true,
            accessibilityFocused = false,
            pictureInPicture = false,
            hasRoot = true,
            bounds = BoundsDto(0, 0, 1280, 720),
        )
        val root = UiNodeDto(
            ref = "@1",
            windowId = windowId,
            className = "android.widget.TextView",
            shortClass = "TextView",
            packageName = pkg,
            text = text,
            bounds = BoundsDto(10, 10, 400, 100),
            center = listOf(205, 55),
        )
        return TreeSnapshotResponse(
            ok = true,
            snapshotId = snapshotId,
            timestampMs = 1_760_000_000_000L + snapshotId,
            totalNodes = 1,
            truncated = false,
            windows = listOf(WindowTreeDto(window = win, nodeCount = 1, root = root)),
        )
    }

    private fun httpReq(
        method: String,
        path: String,
        query: Map<String, String> = emptyMap(),
        body: String = "",
    ): HttpRequest = HttpRequest(
        method = method,
        path = path,
        query = query,
        headers = emptyMap(),
        body = body.toByteArray(StandardCharsets.UTF_8),
    )

    // ---------- P1-1: Clipboard SensitiveScreenGuard fail-closed across all windows ----------

    @Test
    fun clipboardGuardBlocksUserBlocklistUnknownFlagSecureMultiWindowShadowingAndExceptions() = runBlocking {
        val guard = SensitiveScreenGuard(
            initialConfig = GuardUserConfig(blockedPackages = setOf("com.private.vault")),
        )
        val emergencyMgr = EmergencyStopManager()
        val actionGate = ActionGate(emergencyMgr, guard)
        val gateway = object : ClipboardGateway {
            override suspend fun readPrimaryText() = ClipboardEntrySnapshot(hasText = true, text = "safe-text", label = "Demo")
            override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean) = true
        }
        val device = DeviceFacts(keyguardLocked = false, ownPackage = DeviceFacts.DEFAULT_OWN_PACKAGE)

        suspend fun runGet(windowsProvider: () -> List<WindowFacts>): HttpResponse =
            BuiltInWirelessRoutes.handleClipboard(
                req = httpReq("GET", "/v1/clipboard"),
                gateway = gateway,
                emergencyStopManager = emergencyMgr,
                actionGate = actionGate,
                windowsProvider = windowsProvider,
                deviceProvider = { device },
                sensitiveScreenGuard = guard,
            )

        // 1. Own window alone -> allowed (200)
        val ownWin = WindowFacts(windowId = 1, packageName = DeviceFacts.DEFAULT_OWN_PACKAGE)
        val okOwn = runGet { listOf(ownWin) }
        assertEquals(200, okOwn.status)

        // 2. user.blocklist -> 403 SENSITIVE_SCREEN_BLOCKED
        val blockedWin = WindowFacts(windowId = 2, packageName = "com.private.vault")
        val blocklistResp = runGet { listOf(ownWin, blockedWin) }
        assertEquals(403, blocklistResp.status)
        val blocklistErr = json.decodeFromString<ErrorResponse>(blocklistResp.body.toString(StandardCharsets.UTF_8))
        assertEquals("SENSITIVE_SCREEN_BLOCKED", blocklistErr.errorCode)
        assertEquals(SensitiveScreenGuard.RULE_USER_BLOCKLIST, blocklistErr.ruleId)

        // 3. window.unknown (null packageName OR truncated traversal) -> 403
        val unknownNullPkg = WindowFacts(windowId = 3, packageName = null)
        val unknownResp1 = runGet { listOf(unknownNullPkg) }
        assertEquals(403, unknownResp1.status)
        assertEquals(
            SensitiveScreenGuard.RULE_WINDOW_UNKNOWN,
            json.decodeFromString<ErrorResponse>(unknownResp1.body.toString(StandardCharsets.UTF_8)).ruleId,
        )

        val unknownTruncated = WindowFacts(windowId = 4, packageName = "com.normal.app", truncated = true)
        val unknownResp2 = runGet { listOf(unknownTruncated) }
        assertEquals(403, unknownResp2.status)
        assertEquals(
            SensitiveScreenGuard.RULE_WINDOW_UNKNOWN,
            json.decodeFromString<ErrorResponse>(unknownResp2.body.toString(StandardCharsets.UTF_8)).ruleId,
        )

        // 4. FLAG_SECURE window (direct flag OR sticky marked via screenshot probe) -> 403
        val secureWin = WindowFacts(windowId = 5, packageName = "com.normal.viewer", flagSecure = true)
        val secureResp = runGet { listOf(secureWin) }
        assertEquals(403, secureResp.status)
        assertEquals(
            SensitiveScreenGuard.RULE_FLAG_SECURE,
            json.decodeFromString<ErrorResponse>(secureResp.body.toString(StandardCharsets.UTF_8)).ruleId,
        )

        guard.markWindowFlagSecure(66)
        val stickySecureWin = WindowFacts(windowId = 66, packageName = "com.normal.drm", flagSecure = false)
        val stickyResp = runGet { listOf(stickySecureWin) }
        assertEquals(403, stickyResp.status)
        assertEquals(
            SensitiveScreenGuard.RULE_FLAG_SECURE,
            json.decodeFromString<ErrorResponse>(stickyResp.body.toString(StandardCharsets.UTF_8)).ruleId,
        )

        // 5. Multi-window shadowing: Window 0 is system settings (non-blocking), Window 1 is payment -> MUST block 403!
        val settingsWin = WindowFacts(
            windowId = 7,
            packageName = "com.android.settings",
            title = "Accessibility Settings",
        )
        val paymentWin = WindowFacts(
            windowId = 8,
            packageName = "com.eg.android.AlipayGphone",
        )
        val shadowResp = runGet { listOf(settingsWin, paymentWin) }
        assertEquals(403, shadowResp.status)
        val shadowErr = json.decodeFromString<ErrorResponse>(shadowResp.body.toString(StandardCharsets.UTF_8))
        assertEquals("SENSITIVE_SCREEN_BLOCKED", shadowErr.errorCode)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_PACKAGE, shadowErr.ruleId)

        // Multi-window shadowing: Window 0 is benign, Window 1 has password node -> MUST block 403!
        val benignWin = WindowFacts(windowId = 9, packageName = "com.example.reader")
        val pwdWin = WindowFacts(
            windowId = 10,
            packageName = "com.example.login",
            nodes = listOf(NodeFacts(bounds = BoundsDto(0, 0, 200, 50), isPassword = true, editable = true)),
        )
        val pwdResp = runGet { listOf(benignWin, pwdWin) }
        assertEquals(403, pwdResp.status)
        assertEquals(
            SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD,
            json.decodeFromString<ErrorResponse>(pwdResp.body.toString(StandardCharsets.UTF_8)).ruleId,
        )

        // 6. Exception during window fact collection -> fail-closed 403 SENSITIVE_SCREEN_BLOCKED (never 200 or 500)
        val excResp = runGet { throw IllegalStateException("Accessibility IPC crashed") }
        assertEquals(403, excResp.status)
        val excErr = json.decodeFromString<ErrorResponse>(excResp.body.toString(StandardCharsets.UTF_8))
        assertEquals("SENSITIVE_SCREEN_BLOCKED", excErr.errorCode)
        assertEquals(SensitiveScreenGuard.RULE_INTERNAL_ERROR, excErr.ruleId)

        // 7. POST /v1/clipboard is equally blocked when sensitive window is visible
        val postBlocked = BuiltInWirelessRoutes.handleClipboard(
            req = httpReq("POST", "/v1/clipboard", body = """{"text":"hello"}"""),
            gateway = gateway,
            emergencyStopManager = emergencyMgr,
            actionGate = actionGate,
            windowsProvider = { listOf(benignWin, blockedWin) },
            deviceProvider = { device },
            sensitiveScreenGuard = guard,
        )
        assertEquals(403, postBlocked.status)
    }

    // ---------- P2-1: Quoted passwords, JSON secrets, label redaction, and HTTP forced redaction ----------

    @Test
    fun clipboardAndHistoryRedactionCoverQuotedPasswordsJsonSecretsLabelsAndForcedHttpRedaction() = runBlocking {
        val rawText = """password="DoubleSecret1" pwd='SingleSecret2' {"password": "JsonSecret3", "api_key": "KeySecret4"}"""
        val rawLabel = """label password="LabelSecret5" Bearer LabelBearerToken98765"""

        val readResp = ClipboardSyncPolicy.sanitizeForRead(
            ClipboardEntrySnapshot(hasText = true, text = rawText, label = rawLabel, isSensitive = false),
            redactSensitive = true,
        )
        assertTrue(readResp.redacted)
        for (secret in listOf("DoubleSecret1", "SingleSecret2", "JsonSecret3", "KeySecret4")) {
            assertFalse("Must redact $secret from text", readResp.text.contains(secret))
        }
        val readLabel = readResp.label ?: ""
        assertFalse("Must redact password from label", readLabel.contains("LabelSecret5"))
        assertFalse("Must redact Bearer token from label", readLabel.contains("LabelBearerToken98765"))
        assertTrue(readLabel.contains("[REDACTED]"))

        // Even when EXTRA_IS_SENSITIVE is true, label is ALSO redacted
        val sensitiveClip = ClipboardSyncPolicy.sanitizeForRead(
            ClipboardEntrySnapshot(hasText = true, text = "999999", label = """{"token": "SensitiveLblTok"}""", isSensitive = true),
            redactSensitive = false,
        )
        assertEquals(ClipboardSyncPolicy.REDACTED_SENSITIVE_CLIP, sensitiveClip.text)
        assertFalse(sensitiveClip.label!!.contains("SensitiveLblTok"))

        // CopilotHistorySanitizer also redacts quoted & JSON passwords
        val histSanitized = CopilotHistorySanitizer.sanitize(rawText)
        for (secret in listOf("DoubleSecret1", "SingleSecret2", "JsonSecret3", "KeySecret4")) {
            assertFalse("CopilotHistorySanitizer must redact $secret", histSanitized.contains(secret))
        }

        // HTTP GET /v1/clipboard?redact=false MUST still enforce redaction
        val emergencyMgr = EmergencyStopManager()
        val gateway = object : ClipboardGateway {
            override suspend fun readPrimaryText() = ClipboardEntrySnapshot(
                hasText = true,
                text = """{"password": "HttpBypassAttempt99"}""",
                label = """password='HttpLabelSecret88'""",
            )
            override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean) = true
        }
        val httpResp = BuiltInWirelessRoutes.handleClipboard(
            req = httpReq("GET", "/v1/clipboard", query = mapOf("redact" to "false")),
            gateway = gateway,
            emergencyStopManager = emergencyMgr,
        )
        assertEquals(200, httpResp.status)
        val parsed = json.decodeFromString<ClipboardReadResponse>(httpResp.body.toString(StandardCharsets.UTF_8))
        assertTrue(parsed.redacted)
        assertFalse(parsed.text.contains("HttpBypassAttempt99"))
        assertFalse(parsed.label!!.contains("HttpLabelSecret88"))
    }

    // ---------- P2-2 & P2-3: Background read error visibility vs true empty clipboard ----------

    @Test
    fun clipboardReadDistinguishesTrueEmptyFromBackgroundRestrictionAccessDeniedTimeoutAndUriItem() = runBlocking {
        val emergencyMgr = EmergencyStopManager()
        var nextSnap = ClipboardEntrySnapshot(hasText = false, ok = true, detail = "Clipboard is empty")
        val gateway = object : ClipboardGateway {
            override suspend fun readPrimaryText() = nextSnap
            override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean) = true
        }

        // 1. Truly empty clipboard -> HTTP 200, ok=true, hasText=false, errorCode=null
        val emptyResp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), gateway, emergencyMgr)
        assertEquals(200, emptyResp.status)
        val emptyBody = json.decodeFromString<ClipboardReadResponse>(emptyResp.body.toString(StandardCharsets.UTF_8))
        assertTrue(emptyBody.ok)
        assertFalse(emptyBody.hasText)
        assertNull(emptyBody.errorCode)

        // 2. Background focus restriction -> HTTP 503, ok=false, errorCode=CLIPBOARD_BACKGROUND_RESTRICTED
        nextSnap = ClipboardEntrySnapshot(
            hasText = false,
            ok = false,
            errorCode = "CLIPBOARD_BACKGROUND_RESTRICTED",
            detail = "Clipboard has content but primaryClip returned null",
        )
        val bgResp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), gateway, emergencyMgr)
        assertEquals(503, bgResp.status)
        val bgBody = json.decodeFromString<ClipboardReadResponse>(bgResp.body.toString(StandardCharsets.UTF_8))
        assertFalse(bgBody.ok)
        assertEquals("CLIPBOARD_BACKGROUND_RESTRICTED", bgBody.errorCode)
        assertTrue(bgBody.detail!!.contains("primaryClip"))

        // 3. System SecurityException -> HTTP 403, errorCode=CLIPBOARD_ACCESS_DENIED
        nextSnap = ClipboardEntrySnapshot(hasText = false, ok = false, errorCode = "CLIPBOARD_ACCESS_DENIED", detail = "denied")
        val deniedResp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), gateway, emergencyMgr)
        assertEquals(403, deniedResp.status)
        assertEquals(
            "CLIPBOARD_ACCESS_DENIED",
            json.decodeFromString<ClipboardReadResponse>(deniedResp.body.toString(StandardCharsets.UTF_8)).errorCode,
        )

        // 4. Main-thread read timeout -> HTTP 504, errorCode=CLIPBOARD_READ_TIMEOUT
        nextSnap = ClipboardEntrySnapshot(hasText = false, ok = false, errorCode = "CLIPBOARD_READ_TIMEOUT", detail = "timeout")
        val toResp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), gateway, emergencyMgr)
        assertEquals(504, toResp.status)

        // 5. URI-only clip skipped on main thread -> HTTP 422, errorCode=CLIPBOARD_UNSUPPORTED_URI_ITEM
        nextSnap = ClipboardEntrySnapshot(hasText = false, ok = false, errorCode = "CLIPBOARD_UNSUPPORTED_URI_ITEM", detail = "uri skipped")
        val uriResp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), gateway, emergencyMgr)
        assertEquals(422, uriResp.status)
    }

    // ---------- P2-4: Clipboard write ActionGate + timeout/emergency-stop cancellation before setPrimaryClip ----------

    @Test
    fun clipboardWriteCancelsQueuedMainThreadCommitOnTimeoutAndEmergencyStop() = runBlocking {
        // 1. Timeout race: queued Runnable runs AFTER executor timed out -> setPrimaryClip MUST NOT run
        val queuedRunnables = CopyOnWriteArrayList<Runnable>()
        val executor = MainThreadClipboardExecutor(
            isMainThread = { false },
            postToMain = { r -> queuedRunnables.add(r); true },
            timeoutMs = 50L,
        )
        val setClipCalled = AtomicBoolean(false)
        val writeRes = executor.run(
            onTimeout = { false },
            onPostFailed = { false },
            onError = { false },
        ) { cancelled ->
            if (!cancelled.get()) {
                setClipCalled.set(true)
                true
            } else {
                false
            }
        }
        assertFalse("Timed-out clipboard write must return false", writeRes)
        assertEquals(1, queuedRunnables.size)
        // Simulate main Looper finally draining the delayed Runnable after timeout
        queuedRunnables[0].run()
        assertFalse("Cancelled runnable MUST NOT call setPrimaryClip after timeout", setClipCalled.get())

        // 2. Emergency-stop race via ActionGate: stop fires while write is queued -> setPrimaryClip NOT called & HTTP 423
        val emergencyMgr = EmergencyStopManager()
        val guard = SensitiveScreenGuard()
        val actionGate = ActionGate(emergencyMgr, guard)
        val setClipOnStop = AtomicBoolean(false)
        val cleanWindow = listOf(WindowFacts(windowId = 1, packageName = "com.example.notes"))

        val stopRacingGateway = object : ClipboardGateway {
            override suspend fun readPrimaryText() = ClipboardEntrySnapshot(hasText = false)
            override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean) =
                writePrimaryText(text, label, sensitive) { true }
            override suspend fun writePrimaryText(
                text: String,
                label: String,
                sensitive: Boolean,
                canCommit: () -> Boolean,
            ): Boolean {
                // Simulate emergency stop arriving right before main-thread setPrimaryClip executes
                emergencyMgr.emergencyStop(StopReason.REMOTE_REQUEST, "race stop before setPrimaryClip")
                if (!canCommit()) {
                    return false
                }
                setClipOnStop.set(true)
                return true
            }
        }

        val resp = BuiltInWirelessRoutes.handleClipboard(
            req = httpReq("POST", "/v1/clipboard", body = """{"text":"must-not-write"}"""),
            gateway = stopRacingGateway,
            emergencyStopManager = emergencyMgr,
            actionGate = actionGate,
            windowsProvider = { cleanWindow },
            deviceProvider = { DeviceFacts() },
            sensitiveScreenGuard = guard,
        )
        assertEquals(423, resp.status)
        assertFalse("setPrimaryClip MUST NOT execute when emergency stop fired", setClipOnStop.get())
    }

    // ---------- P1-2: Concurrent clear / config switch / cancel / emergency stop never resurrect history ----------

    @Test
    fun inFlightAskDoesNotResurrectHistoryAfterClearConfigSwitchCancelOrEmergencyStop() = runBlocking {
        val streamEntered = CompletableDeferred<Unit>()
        val releaseStream = CompletableDeferred<Unit>()

        val slowBackend = object : CopilotBackend {
            override val descriptor = BackendDescriptor("slow", "SlowBackend", false, true, false, false)
            override fun ask(request: CopilotRequest) = flow {
                emit(CopilotEvent.TextDelta("部分回复"))
                streamEntered.complete(Unit)
                releaseStream.await()
                emit(CopilotEvent.TextDelta("完整回复"))
                emit(CopilotEvent.Completed(Usage(5, 5, 10)))
            }
            override suspend fun probe() = ProbeResult(ok = true)
        }

        fun makeOrch(backend: CopilotBackend) = CopilotOrchestrator(
            backendProvider = { backend },
            screenProvider = object : CopilotScreenProvider {
                override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean) =
                    CapturedScreen(42, "dev.lethewind.demo", "Demo", "Hello", makeTree(1L))
                override suspend fun captureTreeSnapshot(windowId: Int?) = makeTree(1L)
                override suspend fun getCurrentForegroundPackage() = "dev.lethewind.demo"
            },
            guardChecker = object : CopilotGuardChecker {
                override fun checkScreenCapture(windowId: Int?, packageName: String?) = GuardVerdict.Allow
                override fun checkAction(action: ProposedAction, targetNode: UiNodeDto?, packageName: String?) = GuardVerdict.Allow
            },
            actionPerformer = object : CopilotActionPerformer {
                override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
            },
            confirmationHandler = object : CopilotConfirmationHandler {
                override suspend fun confirmSendPreview(preview: SendPreview) = PreviewConfirmation.Approved(false)
                override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
            },
        )

        // Case A: Non-cancellable backend completes right as clearHistory() runs -> generation mismatch drops turn
        val clearEntered = CompletableDeferred<Unit>()
        val clearRelease = CompletableDeferred<Unit>()
        val unstoppableBackend = object : CopilotBackend {
            override val descriptor = BackendDescriptor("b", "B", false, true, false, false)
            override fun ask(request: CopilotRequest) = flow {
                emit(CopilotEvent.TextDelta("第一段"))
                clearEntered.complete(Unit)
                // Wait non-cancellably so we specifically test the post-stream locked generation check
                while (!clearRelease.isCompleted) {
                    Thread.sleep(5)
                }
                emit(CopilotEvent.Completed(Usage(1, 1, 2)))
            }
            override suspend fun probe() = ProbeResult(ok = true)
        }
        val orchA = makeOrch(unstoppableBackend)
        val transcriptA = CompanionTranscript()
        orchA.addSnapshotListener { transcriptA.onSessionSnapshot(it) }

        val jobA = async(Dispatchers.Default) { orchA.askCustom("清空前的提问", includeScreenshot = false) }
        clearEntered.await()
        val genBefore = orchA.currentSessionGeneration()
        orchA.clearHistory()
        assertEquals(genBefore + 1L, orchA.currentSessionGeneration())
        clearRelease.complete(Unit)
        val summaryA = jobA.await()
        assertFalse("Cleared in-flight ask must not report ok=true", summaryA.ok)
        assertEquals(BackendError.CANCELLED, summaryA.errorCode)
        assertTrue("Cleared history MUST remain empty", orchA.getHistory("pkg:dev.lethewind.demo").isEmpty())
        assertTrue("Current snapshot turns MUST remain empty", orchA.currentSessionSnapshot().turns.isEmpty())
        assertTrue("Transcript MUST remain empty", transcriptA.turns.isEmpty())

        // Case B: Config switch during in-flight ask increments generation, rotates sessionId, and never resurrects
        val orchB = makeOrch(slowBackend)
        val prevSessionId = orchB.currentSessionSnapshot().sessionId
        val jobB = async(Dispatchers.Default) { orchB.askCustom("切配置前提问", includeScreenshot = false) }
        streamEntered.await()
        orchB.resetForConfigChange()
        releaseStream.complete(Unit)
        val summaryB = jobB.await()
        assertFalse(summaryB.ok)
        assertNotEquals(prevSessionId, orchB.currentSessionSnapshot().sessionId)
        assertTrue(orchB.currentSessionSnapshot().turns.isEmpty())

        // Case C: External coroutine cancellation mid-stream NEVER writes partial turn into history
        val cEntered = CompletableDeferred<Unit>()
        val cGate = CompletableDeferred<Unit>()
        val orchC = makeOrch(
            object : CopilotBackend {
                override val descriptor = BackendDescriptor("c", "C", false, true, false, false)
                override fun ask(request: CopilotRequest) = flow {
                    emit(CopilotEvent.TextDelta("被取消的部分回答"))
                    cEntered.complete(Unit)
                    cGate.await()
                    emit(CopilotEvent.Completed(null))
                }
                override suspend fun probe() = ProbeResult(ok = true)
            },
        )
        val jobC = launch(Dispatchers.Default) {
            try {
                orchC.askCustom("取消提问", includeScreenshot = false)
            } catch (_: CancellationException) {
                // expected
            }
        }
        cEntered.await()
        jobC.cancel()
        jobC.join()
        assertTrue("Cancelled turn must never be recorded", orchC.getHistory("pkg:dev.lethewind.demo").isEmpty())
        assertTrue(orchC.currentSessionSnapshot().turns.isEmpty())

        // Case D: Emergency stop mid-stream NEVER writes partial turn into history
        val dEntered = CompletableDeferred<Unit>()
        val dGate = CompletableDeferred<Unit>()
        val orchD = makeOrch(
            object : CopilotBackend {
                override val descriptor = BackendDescriptor("d", "D", false, true, false, false)
                override fun ask(request: CopilotRequest) = flow {
                    emit(CopilotEvent.TextDelta("急停前的回答"))
                    dEntered.complete(Unit)
                    dGate.await()
                    emit(CopilotEvent.Completed(null))
                }
                override suspend fun probe() = ProbeResult(ok = true)
            },
        )
        val jobD = async(Dispatchers.Default) { orchD.askCustom("急停提问", includeScreenshot = false) }
        dEntered.await()
        orchD.emergencyStop()
        val summaryD = jobD.await()
        assertFalse(summaryD.ok)
        assertTrue("Emergency-stopped turn must never be recorded", orchD.getHistory("pkg:dev.lethewind.demo").isEmpty())
        assertTrue(orchD.currentSessionSnapshot().turns.isEmpty())
    }

    // ---------- P2-5: wait_stable empty/missing window, zero ref drift during polling, stopEpoch 423 ----------

    @Test
    fun waitStableRejectsEmptyOrMissingTargetWindowAvoidsIntermediateRefDriftAndAbortsOnStopEpochChange() = runBlocking {
        // 1. Empty windows list MUST NEVER stabilize -> HTTP 408 WAIT_STABLE_TIMEOUT
        val emptyClock = AtomicLong(0L)
        val emptyTree = TreeSnapshotResponse(
            ok = true,
            snapshotId = 1L,
            timestampMs = 1_000L,
            totalNodes = 0,
            truncated = false,
            windows = emptyList(),
        )
        val emptyRes = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 200L, timeoutMs = 500L, pollMs = 100L),
            pollTree = { WaitStablePollOutcome.Snapshot(emptyTree) },
            nowMs = { emptyClock.get() },
            sleepFn = { ms -> emptyClock.addAndGet(ms) },
        ) as WaitStableResult.Done
        assertEquals(408, emptyRes.httpStatus)
        assertFalse(emptyRes.response.stable)
        assertEquals("WAIT_STABLE_TIMEOUT", emptyRes.response.errorCode)

        // 2. Specified windowId / pkg missing from returned tree -> MUST NEVER stabilize -> HTTP 408
        val missClock = AtomicLong(0L)
        val wrongWinTree = makeTree(snapshotId = 2L, windowId = 10, pkg = "com.other.app")
        val missRes = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 200L, timeoutMs = 500L, pollMs = 100L, windowId = 99),
            pollTree = { WaitStablePollOutcome.Snapshot(wrongWinTree) },
            nowMs = { missClock.get() },
            sleepFn = { ms -> missClock.addAndGet(ms) },
        ) as WaitStableResult.Done
        assertEquals(408, missRes.httpStatus)
        assertFalse(missRes.response.stable)

        val missPkgClock = AtomicLong(0L)
        val missPkgRes = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 200L, timeoutMs = 500L, pollMs = 100L, pkg = "com.wanted.app"),
            pollTree = { WaitStablePollOutcome.Snapshot(wrongWinTree) },
            nowMs = { missPkgClock.get() },
            sleepFn = { ms -> missPkgClock.addAndGet(ms) },
        ) as WaitStableResult.Done
        assertEquals(408, missPkgRes.httpStatus)
        assertFalse(missPkgRes.response.stable)

        // 3. Intermediate polls MUST NOT commit to RefSnapshotStore; commits EXACTLY ONCE on final stabilization
        val refStore = RefSnapshotStore<String>()
        val initialSnapId = refStore.nextSnapshotId()
        refStore.commit(initialSnapId, mapOf("@1" to "existing-client-ref"))
        val commitCount = AtomicInteger(0)
        val pollClock = AtomicLong(0L)
        val observedSnapIdsDuringPolling = CopyOnWriteArrayList<Long>()

        val stableRes = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 300L, timeoutMs = 2000L, pollMs = 100L),
            pollTree = {
                // Intermediate poll does NOT commit to refStore -> existing client ref remains valid!
                observedSnapIdsDuringPolling.add(refStore.lastSnapshotId)
                assertTrue(refStore.resolve("@1", expectedSnapshotId = initialSnapId) is RefLookupResult.Found)
                WaitStablePollOutcome.Snapshot(makeTree(snapshotId = refStore.lastSnapshotId, text = "Stable"))
            },
            nowMs = { pollClock.get() },
            sleepFn = { ms -> pollClock.addAndGet(ms) },
            onCommitFinal = {
                commitCount.incrementAndGet()
                val newSnapId = refStore.nextSnapshotId()
                refStore.commit(newSnapId, mapOf("@1" to "final-stable-ref"))
                WaitStablePollOutcome.Snapshot(makeTree(snapshotId = newSnapId, text = "Stable"))
            },
        ) as WaitStableResult.Done
        assertEquals(200, stableRes.httpStatus)
        assertTrue(stableRes.response.stable)
        assertTrue("Expected multiple intermediate polls", observedSnapIdsDuringPolling.size >= 4)
        assertTrue("RefStore snapshotId must not drift during intermediate polls", observedSnapIdsDuringPolling.all { it == initialSnapId })
        assertEquals("RefStore must be committed exactly once on stabilization", 1, commitCount.get())
        assertEquals(initialSnapId + 1L, refStore.lastSnapshotId)
        assertEquals(refStore.lastSnapshotId, stableRes.response.snapshotId)

        // 4. stopEpoch changes mid-wait (even after stop + immediate resume) -> immediately returns HTTP 423
        val emergencyMgr = EmergencyStopManager()
        val epochClock = AtomicLong(0L)
        val pollCount = AtomicInteger(0)
        val httpEpochResp = BuiltInWirelessRoutes.handleWaitStable(
            req = httpReq("POST", "/v1/wait_stable", body = """{"stableMs":400,"timeoutMs":3000,"pollMs":100}"""),
            pollTree = {
                val n = pollCount.incrementAndGet()
                if (n == 2) {
                    // Stop and immediately resume so isStopped == false again, but epoch incremented!
                    emergencyMgr.emergencyStop(StopReason.REMOTE_REQUEST, "brief stop")
                    emergencyMgr.resume("USER", "LOCAL")
                }
                WaitStablePollOutcome.Snapshot(makeTree(snapshotId = n.toLong(), text = "Frame-$n"))
            },
            nowMs = { epochClock.get() },
            sleepFn = { ms -> epochClock.addAndGet(ms) },
            stopEpochProvider = { emergencyMgr.currentEpoch },
        )
        assertEquals(423, httpEpochResp.status)
        val epochErr = json.decodeFromString<ErrorResponse>(httpEpochResp.body.toString(StandardCharsets.UTF_8))
        assertEquals("EMERGENCY_STOPPED", epochErr.errorCode)
    }

    // ---------- Round 2 P1-1: Real-path wait_stable timeout ref consistency & final-commit hash drift ----------

    private class RealFakeNode(
        val label: String?,
        val pkg: String = "dev.lethewind.demo",
        val winId: Int = 55,
        val id: String? = null,
        val kids: MutableList<RealFakeNode> = mutableListOf(),
    ) : AccessibilityNodeInfo() {
        override fun refresh() = true
        override fun getPackageName(): CharSequence = pkg
        override fun getClassName(): CharSequence = "android.widget.Button"
        override fun getText(): CharSequence? = label
        override fun getContentDescription(): CharSequence? = null
        override fun getHintText(): CharSequence? = null
        override fun getViewIdResourceName(): String? = id
        override fun getChildCount() = kids.size
        override fun getChild(index: Int): AccessibilityNodeInfo = kids[index]
        override fun getParent(): AccessibilityNodeInfo? = null
        override fun getWindowId() = winId
        override fun getInputType() = 0
        override fun getActionList(): List<AccessibilityAction> = emptyList()
        override fun getBoundsInScreen(outBounds: Rect) {
            outBounds.left = 0; outBounds.top = 0; outBounds.right = 200; outBounds.bottom = 80
        }
        override fun isVisibleToUser() = true
        override fun isPassword() = false
        override fun isEditable() = false
        override fun isClickable() = true
        override fun isLongClickable() = false
        override fun isScrollable() = false
        override fun isCheckable() = false
        @Suppress("OVERRIDE_DEPRECATION")
        override fun isChecked() = false
        override fun isSelected() = false
        override fun isFocused() = false
        override fun isEnabled() = true
    }

    private class RealFakeAccessibilityService(
        var activeRoot: RealFakeNode? = null,
        var throwOnWindows: Boolean = false,
    ) : AccessibilityService() {
        override fun getWindows(): List<AccessibilityWindowInfo> {
            if (throwOnWindows) throw IllegalStateException("Accessibility IPC failed")
            return emptyList()
        }
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? = activeRoot
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    @Test
    fun realPathWaitStableTimeoutCommitsConsistentRefsAndFinalHashDriftRetries() = runBlocking {
        val extractor = UiTreeExtractor()
        val allow55 = mapOf<Int, GuardVerdict>(55 to GuardVerdict.Allow)
        val service = RealFakeAccessibilityService(
            activeRoot = RealFakeNode("RootOld", kids = mutableListOf(RealFakeNode("OldButton", id = "id/old"))),
        )

        // 1. Seed initial committed snapshot in real UiTreeExtractor
        val initialDump = extractor.dumpTree(service, windowVerdicts = allow55, commitToRefStore = true)
        val initialSnapId = initialDump.snapshotId
        assertEquals(1L, initialSnapId)
        assertEquals("OldButton", extractor.resolveRef("@1", initialSnapId)?.dto?.text)

        // 2. Intermediate non-committed dump MUST strip refs & snapshotId and NOT mutate RefStore
        service.activeRoot = RealFakeNode("RootMid", kids = mutableListOf(RealFakeNode("MidButton", id = "id/mid")))
        val nonCommitted = extractor.dumpTree(service, windowVerdicts = allow55, commitToRefStore = false)
        assertEquals(0L, nonCommitted.snapshotId)
        assertEquals("", nonCommitted.windows.single().root!!.ref)
        assertEquals("", nonCommitted.windows.single().root!!.children.single().ref)
        assertEquals(initialSnapId, extractor.lastSnapshotId)
        assertEquals("OldButton", extractor.resolveRef("@1", initialSnapId)?.dto?.text)

        // 3. Real-path wait_stable 408 timeout executes a committed capture so returned @ref & snapshotId match RefStore 100%
        val timeoutClock = AtomicLong(0L)
        val frameCounter = AtomicInteger(0)
        val timeoutRes = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 300L, timeoutMs = 400L, pollMs = 100L, format = "json"),
            pollTree = {
                val n = frameCounter.incrementAndGet()
                service.activeRoot = RealFakeNode("Root-$n", kids = mutableListOf(RealFakeNode("Btn-$n", id = "id/btn_$n")))
                val polled = extractor.dumpTree(service, windowVerdicts = allow55, commitToRefStore = false)
                assertEquals("Intermediate poll must never expose uncommitted refs", "", polled.windows.single().root!!.ref)
                assertEquals("Intermediate poll must not advance RefStore", initialSnapId, extractor.lastSnapshotId)
                WaitStablePollOutcome.Snapshot(polled)
            },
            nowMs = { timeoutClock.get() },
            sleepFn = { ms -> timeoutClock.addAndGet(ms) },
            onCommitFinal = {
                service.activeRoot = RealFakeNode("RootFinalTimeout", kids = mutableListOf(RealFakeNode("FinalTimeoutBtn", id = "id/final")))
                val committed = extractor.dumpTree(service, windowVerdicts = allow55, commitToRefStore = true)
                WaitStablePollOutcome.Snapshot(committed)
            },
        ) as WaitStableResult.Done
        assertEquals(408, timeoutRes.httpStatus)
        assertFalse(timeoutRes.response.stable)
        assertEquals("WAIT_STABLE_TIMEOUT", timeoutRes.response.errorCode)
        assertEquals(extractor.lastSnapshotId, timeoutRes.response.snapshotId)
        val returnedTree = timeoutRes.response.tree!!
        val returnedChild = returnedTree.windows.single().root!!.children.single()
        assertEquals("@1", returnedChild.ref)
        assertEquals("FinalTimeoutBtn", returnedChild.text)
        // Resolving returned @ref + snapshotId hits the REAL new node, NEVER the stale OldButton!
        val resolved = extractor.resolveRef(returnedChild.ref, timeoutRes.response.snapshotId)
        assertEquals("FinalTimeoutBtn", resolved?.dto?.text)
        assertTrue(extractor.resolveRefDetailed("@1", initialSnapId) is RefLookupResult.StaleSnapshot)

        // 4. 408 timeout branch intercepted by emergency stop during final commit -> returns Stopped (HTTP 423)
        val stopMgr = EmergencyStopManager()
        val stopClock = AtomicLong(0L)
        val stopFrame = AtomicInteger(0)
        val stoppedOnTimeout = BuiltInWirelessRoutes.handleWaitStable(
            req = httpReq("POST", "/v1/wait_stable", body = """{"stableMs":300,"timeoutMs":300,"pollMs":100}"""),
            pollTree = {
                val n = stopFrame.incrementAndGet()
                WaitStablePollOutcome.Snapshot(makeTree(snapshotId = 0L, text = "Changing-$n"))
            },
            nowMs = { stopClock.get() },
            sleepFn = { ms -> stopClock.addAndGet(ms) },
            stopEpochProvider = { stopMgr.currentEpoch },
            onCommitFinal = {
                stopMgr.emergencyStop(StopReason.REMOTE_REQUEST, "stop during 408 final commit")
                WaitStablePollOutcome.Stopped(stopMgr.currentEpoch, "stopped")
            },
        )
        assertEquals(423, stoppedOnTimeout.status)

        // 5. When onCommitFinal is absent (cannot commit), 408 timeout strips all @refs and sets snapshotId=null
        val noCommitClock = AtomicLong(0L)
        val noCommitIdx = AtomicInteger(0)
        val strippedTimeout = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 300L, timeoutMs = 300L, pollMs = 100L, format = "json"),
            pollTree = {
                val n = noCommitIdx.incrementAndGet()
                WaitStablePollOutcome.Snapshot(makeTree(snapshotId = 99L, text = "Drift-$n"))
            },
            nowMs = { noCommitClock.get() },
            sleepFn = { ms -> noCommitClock.addAndGet(ms) },
            onCommitFinal = null,
        ) as WaitStableResult.Done
        assertEquals(408, strippedTimeout.httpStatus)
        assertNull("Uncommittable 408 timeout MUST strip snapshotId", strippedTimeout.response.snapshotId)
        val strippedTree = strippedTimeout.response.tree!!
        assertEquals(0L, strippedTree.snapshotId)
        assertEquals("", strippedTree.windows.single().root!!.ref)

        // 6. Final-commit hash drift MUST NOT falsely report stable; continues waiting until truly stable
        val driftClock = AtomicLong(0L)
        val commitCalls = AtomicInteger(0)
        val phase = AtomicReference("PhaseA")
        val driftRes = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 200L, timeoutMs = 2000L, pollMs = 100L, format = "json"),
            pollTree = {
                service.activeRoot = RealFakeNode("Root", kids = mutableListOf(RealFakeNode(phase.get())))
                WaitStablePollOutcome.Snapshot(extractor.dumpTree(service, windowVerdicts = allow55, commitToRefStore = false))
            },
            nowMs = { driftClock.get() },
            sleepFn = { ms -> driftClock.addAndGet(ms) },
            onCommitFinal = {
                val call = commitCalls.incrementAndGet()
                if (call == 1) {
                    // UI changes right at first final commit! Must NOT report stable on PhaseA!
                    phase.set("PhaseB")
                }
                service.activeRoot = RealFakeNode("Root", kids = mutableListOf(RealFakeNode(phase.get())))
                WaitStablePollOutcome.Snapshot(extractor.dumpTree(service, windowVerdicts = allow55, commitToRefStore = true))
            },
        ) as WaitStableResult.Done
        assertEquals(200, driftRes.httpStatus)
        assertTrue(driftRes.response.stable)
        assertEquals("Expected retry after first final-commit hash drift", 2, commitCalls.get())
        val stableFinalChild = driftRes.response.tree!!.windows.single().root!!.children.single()
        assertEquals("PhaseB", stableFinalChild.text)
        assertEquals(extractor.lastSnapshotId, driftRes.response.snapshotId)
        assertEquals("PhaseB", extractor.resolveRef(stableFinalChild.ref, driftRes.response.snapshotId)?.dto?.text)
    }

    // ---------- Round 2 P1-2: Real WindowFactsCollector degradation / synthesized root / truncated settings -> 403 ----------

    @Test
    fun realWindowCollectorDegradationSynthesizedRootAndTruncatedSettingsFailClosedForClipboard() = runBlocking {
        val guard = SensitiveScreenGuard()
        val emergencyMgr = EmergencyStopManager()
        val actionGate = ActionGate(emergencyMgr, guard)
        val gateway = object : ClipboardGateway {
            override suspend fun readPrimaryText() = ClipboardEntrySnapshot(hasText = true, text = "should-not-leak")
            override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean) = true
        }
        val device = DeviceFacts(keyguardLocked = false, ownPackage = DeviceFacts.DEFAULT_OWN_PACKAGE)

        suspend fun runClip(method: String, windowsProvider: () -> List<WindowFacts>): HttpResponse =
            BuiltInWirelessRoutes.handleClipboard(
                req = httpReq(method, "/v1/clipboard", body = if (method == "POST") """{"text":"hi"}""" else ""),
                gateway = gateway,
                emergencyStopManager = emergencyMgr,
                actionGate = actionGate,
                windowsProvider = windowsProvider,
                deviceProvider = { device },
                sensitiveScreenGuard = guard,
            )

        // 1. Real WindowFactsCollector throws inside getWindows() AND rootInActiveWindow == null -> emptyList() -> 403 window.unknown
        val brokenEmptySvc = RealFakeAccessibilityService(activeRoot = null, throwOnWindows = true)
        val emptyFacts = WindowFactsCollector.collectWindows(brokenEmptySvc)
        assertTrue(emptyFacts.isEmpty())
        for (method in listOf("GET", "POST")) {
            val resp = runClip(method) { WindowFactsCollector.collectWindows(brokenEmptySvc) }
            assertEquals("Empty collected windows must fail-closed 403 on $method", 403, resp.status)
            val err = json.decodeFromString<ErrorResponse>(resp.body.toString(StandardCharsets.UTF_8))
            assertEquals("SENSITIVE_SCREEN_BLOCKED", err.errorCode)
            assertEquals(SensitiveScreenGuard.RULE_WINDOW_UNKNOWN, err.ruleId)
        }

        // 2. Real WindowFactsCollector degrades to synthesized-only root window -> 403 window.unknown (aligned with screenshot path)
        val synthesizedSvc = RealFakeAccessibilityService(
            activeRoot = RealFakeNode("HarmlessLabel", pkg = "com.example.reader"),
            throwOnWindows = true,
        )
        val synthFacts = WindowFactsCollector.collectWindows(synthesizedSvc)
        assertEquals(1, synthFacts.size)
        assertTrue(synthFacts.single().synthesized)
        for (method in listOf("GET", "POST")) {
            val resp = runClip(method) { WindowFactsCollector.collectWindows(synthesizedSvc) }
            assertEquals("Synthesized-only root window must fail-closed 403 on $method", 403, resp.status)
            val err = json.decodeFromString<ErrorResponse>(resp.body.toString(StandardCharsets.UTF_8))
            assertEquals("SENSITIVE_SCREEN_BLOCKED", err.errorCode)
            assertEquals(SensitiveScreenGuard.RULE_WINDOW_UNKNOWN, err.ruleId)
        }

        // 3. Truncated restricted settings window MUST NOT shadow unknown/truncated check and pass through!
        val truncatedSettings = WindowFacts(
            windowId = 77,
            packageName = "com.android.settings",
            title = "无障碍设置",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 500, 100), text = "无障碍")),
            truncated = true,
            synthesized = false,
        )
        assertEquals(SensitiveScreenGuard.RULE_SYSTEM_SETTINGS, guard.classifyWindow(truncatedSettings, device))
        val truncSettingsResp = runClip("GET") { listOf(truncatedSettings) }
        assertEquals(403, truncSettingsResp.status)
        val truncSettingsErr = json.decodeFromString<ErrorResponse>(truncSettingsResp.body.toString(StandardCharsets.UTF_8))
        assertEquals("SENSITIVE_SCREEN_BLOCKED", truncSettingsErr.errorCode)
        assertEquals(SensitiveScreenGuard.RULE_WINDOW_UNKNOWN, truncSettingsErr.ruleId)

        // 4. Truncated installer window likewise fails closed as window.unknown
        val truncatedInstaller = WindowFacts(
            windowId = 78,
            packageName = "com.android.packageinstaller",
            truncated = true,
            synthesized = false,
        )
        val truncInstallerResp = runClip("GET") { listOf(truncatedInstaller) }
        assertEquals(403, truncInstallerResp.status)
        assertEquals(
            SensitiveScreenGuard.RULE_WINDOW_UNKNOWN,
            json.decodeFromString<ErrorResponse>(truncInstallerResp.body.toString(StandardCharsets.UTF_8)).ruleId,
        )
    }

    // ---------- Round 2 P3: stop generation bump, per-session clear isolation, and commit-lock race hook ----------

    @Test
    fun commitLockSecondCheckBlocksResurrectionAfterGlobalClearPerSessionClearStopResumeAndCancel() = runBlocking {
        fun makeFastOrch(pkg: String = "com.example.appA"): CopilotOrchestrator {
            val fastBackend = object : CopilotBackend {
                override val descriptor = BackendDescriptor("fast", "Fast", false, true, false, false)
                override fun ask(request: CopilotRequest) = flow {
                    emit(CopilotEvent.TextDelta("完整回复-${request.prompt}"))
                    emit(CopilotEvent.Completed(Usage(2, 2, 4)))
                }
                override suspend fun probe() = ProbeResult(ok = true)
            }
            return CopilotOrchestrator(
                backendProvider = { fastBackend },
                screenProvider = object : CopilotScreenProvider {
                    override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean) =
                        CapturedScreen(10, pkg, pkg, "Screen", makeTree(1L, pkg = pkg))
                    override suspend fun captureTreeSnapshot(windowId: Int?) = makeTree(1L, pkg = pkg)
                    override suspend fun getCurrentForegroundPackage() = pkg
                },
                guardChecker = object : CopilotGuardChecker {
                    override fun checkScreenCapture(windowId: Int?, packageName: String?) = GuardVerdict.Allow
                    override fun checkAction(action: ProposedAction, targetNode: UiNodeDto?, packageName: String?) = GuardVerdict.Allow
                },
                actionPerformer = object : CopilotActionPerformer {
                    override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
                },
                confirmationHandler = object : CopilotConfirmationHandler {
                    override suspend fun confirmSendPreview(preview: SendPreview) = PreviewConfirmation.Approved(false)
                    override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                    override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                    override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
                },
            )
        }

        // Case 1: Request passes ALL in-stream and post-stream checks, pauses RIGHT BEFORE historyLock,
        // then clearHistory() increments generation -> locked secondary check MUST reject commit!
        run {
            val orch = makeFastOrch("com.example.race1")
            val reachedLock = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            orch.onBeforeCommitLockForTest = {
                reachedLock.countDown()
                assertTrue(releaseLock.await(5, TimeUnit.SECONDS))
            }
            val deferred = async(Dispatchers.IO) { orch.askCustom("越过流内检查的提问", includeScreenshot = false) }
            assertTrue("Must reach pre-commit-lock hook", reachedLock.await(5, TimeUnit.SECONDS))
            val genBefore = orch.currentSessionGeneration()
            orch.clearHistory()
            assertEquals(genBefore + 1L, orch.currentSessionGeneration())
            releaseLock.countDown()
            val summary = deferred.await()
            assertFalse("Commit lock must drop stale turn after clearHistory", summary.ok)
            assertEquals(BackendError.CANCELLED, summary.errorCode)
            assertTrue(orch.getHistory("pkg:com.example.race1").isEmpty())
            assertTrue(orch.currentSessionSnapshot().turns.isEmpty())
        }

        // Case 2 (stop-no-generation-bump): Pause right before commit lock, trigger emergencyStop() AND
        // immediately resetEmergencyStop() so stopped==false again -> bumped generation MUST still reject commit!
        run {
            val orch = makeFastOrch("com.example.race2")
            val reachedLock = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            orch.onBeforeCommitLockForTest = {
                reachedLock.countDown()
                assertTrue(releaseLock.await(5, TimeUnit.SECONDS))
            }
            val deferred = async(Dispatchers.IO) { orch.askCustom("急停后迅速恢复的提问", includeScreenshot = false) }
            assertTrue(reachedLock.await(5, TimeUnit.SECONDS))
            val genBefore = orch.currentSessionGeneration()
            orch.emergencyStop()
            assertEquals("emergencyStop MUST increment session generation", genBefore + 1L, orch.currentSessionGeneration())
            orch.resetEmergencyStop()
            assertFalse(orch.isEmergencyStopped())
            releaseLock.countDown()
            val summary = deferred.await()
            assertFalse("Bumped generation from emergencyStop must prevent resurrection after fast resume", summary.ok)
            assertEquals(BackendError.CANCELLED, summary.errorCode)
            assertTrue(orch.getHistory("pkg:com.example.race2").isEmpty())
        }

        // Case 3: Pause right before commit lock, cancel coroutine -> inside-lock isStillActive() MUST reject commit!
        run {
            val orch = makeFastOrch("com.example.race3")
            val reachedLock = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            orch.onBeforeCommitLockForTest = {
                reachedLock.countDown()
                assertTrue(releaseLock.await(5, TimeUnit.SECONDS))
            }
            val job = launch(Dispatchers.IO) { orch.askCustom("锁前取消提问", includeScreenshot = false) }
            assertTrue(reachedLock.await(5, TimeUnit.SECONDS))
            job.cancel()
            releaseLock.countDown()
            job.join()
            assertTrue("Cancelled coroutine must be rejected by in-lock isStillActive()", orch.getHistory("pkg:com.example.race3").isEmpty())
        }

        // Case 4 (per-session-clear-orphans): Clearing session A increments only session A's generation
        // and NEVER orphans session B's history or cancels session B's follow-up turn.
        run {
            val recordedHistories = CopyOnWriteArrayList<Pair<String, Int>>()
            val activePkg = AtomicReference("com.example.appA")
            val multiBackend = object : CopilotBackend {
                override val descriptor = BackendDescriptor("m", "Multi", false, true, false, false)
                override fun ask(request: CopilotRequest) = flow {
                    recordedHistories.add((request.sessionId ?: "") to request.history.size)
                    emit(CopilotEvent.TextDelta("答复:${request.prompt}"))
                    emit(CopilotEvent.Completed(Usage(1, 1, 2)))
                }
                override suspend fun probe() = ProbeResult(ok = true)
            }
            val orch = CopilotOrchestrator(
                backendProvider = { multiBackend },
                screenProvider = object : CopilotScreenProvider {
                    override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean): CapturedScreen {
                        val p = activePkg.get()
                        return CapturedScreen(11, p, p, "Screen-$p", makeTree(1L, pkg = p))
                    }
                    override suspend fun captureTreeSnapshot(windowId: Int?) = makeTree(1L, pkg = activePkg.get())
                    override suspend fun getCurrentForegroundPackage() = activePkg.get()
                },
                guardChecker = object : CopilotGuardChecker {
                    override fun checkScreenCapture(windowId: Int?, packageName: String?) = GuardVerdict.Allow
                    override fun checkAction(action: ProposedAction, targetNode: UiNodeDto?, packageName: String?) = GuardVerdict.Allow
                },
                actionPerformer = object : CopilotActionPerformer {
                    override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
                },
                confirmationHandler = object : CopilotConfirmationHandler {
                    override suspend fun confirmSendPreview(preview: SendPreview) = PreviewConfirmation.Approved(false)
                    override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                    override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                    override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
                },
            )

            // Turn 1 on appA and Turn 1 on appB
            assertTrue(orch.askCustom("A1", includeScreenshot = false).ok)
            activePkg.set("com.example.appB")
            assertTrue(orch.askCustom("B1", includeScreenshot = false).ok)
            assertEquals(1, orch.getHistory("pkg:com.example.appA").size)
            assertEquals(1, orch.getHistory("pkg:com.example.appB").size)

            // Clear ONLY appA -> globalGeneration unchanged, appA sessionGen++ , appB intact!
            val globalBefore = orch.currentSessionGeneration()
            val aGenBefore = orch.currentSessionGeneration("pkg:com.example.appA")
            val bGenBefore = orch.currentSessionGeneration("pkg:com.example.appB")
            orch.clearHistory("pkg:com.example.appA")
            assertEquals("Per-session clear must NOT bump globalGeneration", globalBefore, orch.currentSessionGeneration())
            assertEquals(aGenBefore + 1L, orch.currentSessionGeneration("pkg:com.example.appA"))
            assertEquals(bGenBefore, orch.currentSessionGeneration("pkg:com.example.appB"))
            assertTrue("appA history must be cleared", orch.getHistory("pkg:com.example.appA").isEmpty())
            assertEquals("appB history must NOT be orphaned", 1, orch.getHistory("pkg:com.example.appB").size)

            // Follow-up Turn 2 on appB still sees B1 history (2 messages: user + assistant)
            activePkg.set("com.example.appB")
            assertTrue(orch.askCustom("B2", includeScreenshot = false).ok)
            assertEquals(2, orch.getHistory("pkg:com.example.appB").size)
            assertEquals("pkg:com.example.appB", recordedHistories.last().first)
            assertEquals(2, recordedHistories.last().second)

            // Follow-up on appA starts clean with rotated per-session key and 0 history
            activePkg.set("com.example.appA")
            assertTrue(orch.askCustom("A2", includeScreenshot = false).ok)
            assertEquals(1, orch.getHistory("pkg:com.example.appA").size)
            assertEquals(0, recordedHistories.last().second)
            assertTrue(recordedHistories.last().first.startsWith("pkg:com.example.appA#s"))

            // Case 4b: Concurrent commit-lock test for per-session clear:
            // Clearing appA while appB is paused at commit lock does NOT block appB,
            // while clearing appA while appA is paused at commit lock DOES drop appA.
            val bReached = CountDownLatch(1)
            val bRelease = CountDownLatch(1)
            orch.onBeforeCommitLockForTest = {
                bReached.countDown()
                assertTrue(bRelease.await(5, TimeUnit.SECONDS))
            }
            activePkg.set("com.example.appB")
            val bJob = async(Dispatchers.IO) { orch.askCustom("B3-concurrent", includeScreenshot = false) }
            assertTrue(bReached.await(5, TimeUnit.SECONDS))
            orch.clearHistory("pkg:com.example.appA")
            bRelease.countDown()
            val bSummary = bJob.await()
            assertTrue("Clearing appA must NOT cancel or drop concurrent appB commit", bSummary.ok)
            assertEquals(3, orch.getHistory("pkg:com.example.appB").size)

            val aReached = CountDownLatch(1)
            val aRelease = CountDownLatch(1)
            orch.onBeforeCommitLockForTest = {
                aReached.countDown()
                assertTrue(aRelease.await(5, TimeUnit.SECONDS))
            }
            activePkg.set("com.example.appA")
            val aJob = async(Dispatchers.IO) { orch.askCustom("A3-cleared-at-lock", includeScreenshot = false) }
            assertTrue(aReached.await(5, TimeUnit.SECONDS))
            orch.clearHistory("pkg:com.example.appA")
            aRelease.countDown()
            val aSummary = aJob.await()
            assertFalse("Clearing appA at commit lock MUST drop appA turn", aSummary.ok)
            assertEquals(BackendError.CANCELLED, aSummary.errorCode)
            assertTrue(orch.getHistory("pkg:com.example.appA").isEmpty())
            assertEquals(3, orch.getHistory("pkg:com.example.appB").size)
            orch.onBeforeCommitLockForTest = null
        }
    }

    // ---------- Round 2 P3 & P2: Escaped JSON / short unquoted redaction & non-sensitive clipboard diagnostics ----------

    @Test
    fun redactionCoversEscapedJsonAndShortUnquotedSecretsAndClipboardExposesNonSensitiveDiagnostics() = runBlocking {
        // 1. Escaped JSON passwords & tokens (single-escaped, internal escaped quote, double-escaped)
        //    and short (<4 char) unquoted secrets
        val trickyPayload = """{\"password\":\"EscPass123\",\"token\":\"EscTok456\",\"pin\":\"12\"} """ +
            """{\"password\":\"p\\\"w99\"} {\\\"password\\\":\\\"DoubleEsc77\\\"} """ +
            """pwd=ab pin=123 password=1 otp:99 {"pin": 12}"""

        val clipRead = ClipboardSyncPolicy.sanitizeForRead(
            ClipboardEntrySnapshot(
                hasText = true,
                text = trickyPayload,
                label = """{\"password\":\"LblEsc9\"} pwd=xy""",
                hasPrimaryClip = true,
                descriptionPresent = true,
                windowFocused = false,
            ),
            redactSensitive = true,
        )
        assertTrue(clipRead.redacted)
        for (leak in listOf("EscPass123", "EscTok456", "DoubleEsc77", "p\\\"w99", "pwd=ab", "pin=123", "password=1", "otp:99", "\"12\"", ": 12")) {
            assertFalse("Must redact '$leak' in clipboard text; got: ${clipRead.text}", clipRead.text.contains(leak))
        }
        val clipLabel = clipRead.label!!
        assertFalse(clipLabel.contains("LblEsc9"))
        assertFalse(clipLabel.contains("pwd=xy"))

        // CopilotHistorySanitizer must match the exact same redaction coverage
        val histClean = CopilotHistorySanitizer.sanitize(trickyPayload)
        for (leak in listOf("EscPass123", "EscTok456", "DoubleEsc77", "pwd=ab", "pin=123", "password=1", "otp:99")) {
            assertFalse("CopilotHistorySanitizer must redact '$leak'; got: $histClean", histClean.contains(leak))
        }

        // Benign text without key=value must not be falsely redacted
        val benign = ClipboardSyncPolicy.sanitizeForRead(
            ClipboardEntrySnapshot(hasText = true, text = "Please enter your password on screen", label = "Hint"),
            redactSensitive = true,
        )
        assertFalse(benign.redacted)
        assertEquals("Please enter your password on screen", benign.text)

        // 2. Non-sensitive clipboard read diagnostics (hasPrimaryClip, descriptionPresent, windowFocused)
        //    distinguish true empty vs background restriction without ever leaking clipboard content
        val emergencyMgr = EmergencyStopManager()
        var nextSnap = ClipboardEntrySnapshot(
            hasText = false,
            ok = true,
            detail = "Clipboard is empty",
            hasPrimaryClip = false,
            descriptionPresent = false,
            windowFocused = false,
        )
        val diagGateway = object : ClipboardGateway {
            override suspend fun readPrimaryText() = nextSnap
            override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean) = true
        }

        val emptyHttp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), diagGateway, emergencyMgr)
        assertEquals(200, emptyHttp.status)
        val emptyParsed = json.decodeFromString<ClipboardReadResponse>(emptyHttp.body.toString(StandardCharsets.UTF_8))
        assertEquals(false, emptyParsed.hasPrimaryClip)
        assertEquals(false, emptyParsed.descriptionPresent)
        assertEquals(false, emptyParsed.windowFocused)

        nextSnap = ClipboardEntrySnapshot(
            hasText = false,
            ok = false,
            errorCode = "CLIPBOARD_BACKGROUND_RESTRICTED",
            detail = "Clipboard has content but primaryClip returned null",
            hasPrimaryClip = true,
            descriptionPresent = true,
            windowFocused = false,
        )
        val bgHttp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), diagGateway, emergencyMgr)
        assertEquals(503, bgHttp.status)
        val bgParsed = json.decodeFromString<ClipboardReadResponse>(bgHttp.body.toString(StandardCharsets.UTF_8))
        assertEquals(true, bgParsed.hasPrimaryClip)
        assertEquals(true, bgParsed.descriptionPresent)
        assertEquals(false, bgParsed.windowFocused)
        assertEquals("", bgParsed.text)

        // Sensitive clip masks text AND preserves non-sensitive boolean diagnostics only
        nextSnap = ClipboardEntrySnapshot(
            hasText = true,
            text = "TopSecretOTP-998877",
            isSensitive = true,
            ok = true,
            hasPrimaryClip = true,
            descriptionPresent = true,
            windowFocused = true,
        )
        val sensHttp = BuiltInWirelessRoutes.handleClipboard(httpReq("GET", "/v1/clipboard"), diagGateway, emergencyMgr)
        assertEquals(200, sensHttp.status)
        val sensBodyStr = sensHttp.body.toString(StandardCharsets.UTF_8)
        assertFalse(sensBodyStr.contains("TopSecretOTP-998877"))
        val sensParsed = json.decodeFromString<ClipboardReadResponse>(sensBodyStr)
        assertEquals(ClipboardSyncPolicy.REDACTED_SENSITIVE_CLIP, sensParsed.text)
        assertEquals(true, sensParsed.hasPrimaryClip)
        assertEquals(true, sensParsed.descriptionPresent)
        assertEquals(true, sensParsed.windowFocused)
    }
}
