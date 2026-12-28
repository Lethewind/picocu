package dev.lethewind.picocu

import com.sun.net.httpserver.HttpServer
import dev.lethewind.picocu.copilot.ActionExecutionResult
import dev.lethewind.picocu.copilot.ActionPlanPreview
import dev.lethewind.picocu.copilot.BackendConfig
import dev.lethewind.picocu.copilot.BackendDescriptor
import dev.lethewind.picocu.copilot.BackendError
import dev.lethewind.picocu.copilot.BackendType
import dev.lethewind.picocu.copilot.CapturedScreen
import dev.lethewind.picocu.copilot.CopilotActionPerformer
import dev.lethewind.picocu.copilot.CopilotBackend
import dev.lethewind.picocu.copilot.CopilotConfirmationHandler
import dev.lethewind.picocu.copilot.CopilotEvent
import dev.lethewind.picocu.copilot.CopilotGuardChecker
import dev.lethewind.picocu.copilot.CopilotMessage
import dev.lethewind.picocu.copilot.CopilotOrchestrator
import dev.lethewind.picocu.copilot.CopilotRequest
import dev.lethewind.picocu.copilot.CopilotSessionEvent
import dev.lethewind.picocu.copilot.CopilotSessionSnapshot
import dev.lethewind.picocu.copilot.CopilotSessionStatus
import dev.lethewind.picocu.copilot.InMemorySecretStore
import dev.lethewind.picocu.copilot.McpBridgeBackend
import dev.lethewind.picocu.copilot.PlanConfirmation
import dev.lethewind.picocu.copilot.PlannedActionStep
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.ProbeResult
import dev.lethewind.picocu.copilot.ProposedAction
import dev.lethewind.picocu.copilot.Usage
import dev.lethewind.picocu.copilot.WebhookBackend
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * JVM unit & local-HTTP contract tests for v0.5 core features:
 * 1. CopilotOrchestrator.askCustom, bounded multi-turn history, clearHistory, FLAG_SECURE isolation,
 *    and CopilotSessionSnapshot subscription.
 * 2. WebhookBackend & McpBridgeBackend sessionId/history propagation + remote reset/capabilities.
 * 3. TreeDiffEngine.computeTreeFingerprint + WaitStableEngine + POST /v1/wait_stable over LocalHttpServer.
 * 4. ClipboardSyncPolicy + GET/POST /v1/clipboard over LocalHttpServer with Bearer auth & EXTRA_IS_SENSITIVE.
 */
class V05FeaturesTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun pickFreePort(): Int = ServerSocket(0).use { it.localPort }

    private fun makeTree(snapshotId: Long, label: String): TreeSnapshotResponse {
        val win = WindowSnapshot(
            id = 10,
            title = "DemoApp",
            packageName = "dev.lethewind.demo",
            type = 1,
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
            windowId = 10,
            className = "android.widget.TextView",
            shortClass = "TextView",
            packageName = "dev.lethewind.demo",
            text = label,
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

    // ---------- 1. Copilot askCustom, bounded multi-turn history, FLAG_SECURE isolation, Snapshot ----------

    @Test
    fun copilotAskCustomMaintainsBoundedSanitizedHistoryAndExcludesFlagSecure() = runBlocking {
        val capturedRequests = mutableListOf<CopilotRequest>()
        val backend = object : CopilotBackend {
            override val descriptor = BackendDescriptor(
                id = "bridge-1",
                displayName = "Bridge",
                supportsImage = true,
                supportsStreaming = true,
                supportsActions = false,
                supportsTranscription = false,
            )

            override fun ask(request: CopilotRequest) = flow {
                capturedRequests.add(request)
                emit(CopilotEvent.TextDelta("回答：${request.prompt} (Bearer mockBearer1234)"))
                emit(CopilotEvent.Completed(Usage(5, 5, 10)))
            }

            override suspend fun probe() = ProbeResult(ok = true)
        }

        var blockNextWithFlagSecure = false
        val clock = AtomicLong(1_760_000_000_000L)
        val observedSnapshots = mutableListOf<CopilotSessionSnapshot>()

        val orchestrator = CopilotOrchestrator(
            backendProvider = { backend },
            screenProvider = object : dev.lethewind.picocu.copilot.CopilotScreenProvider {
                override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean): CapturedScreen {
                    if (blockNextWithFlagSecure) {
                        return CapturedScreen(
                            windowId = 20,
                            packageName = "com.bank.secure",
                            appLabel = "BankSecure",
                            sanitizedText = null,
                            blockedByRuleId = "window.flag_secure",
                            blockedReason = "Protected FLAG_SECURE window",
                        )
                    }
                    return CapturedScreen(
                        windowId = 10,
                        packageName = "dev.lethewind.reader",
                        appLabel = "Reader",
                        sanitizedText = "Page text sk-sample123456789",
                        tree = makeTree(1L, "Hello"),
                    )
                }

                override suspend fun captureTreeSnapshot(windowId: Int?): TreeSnapshotResponse = makeTree(1L, "Hello")
                override suspend fun getCurrentForegroundPackage(): String = "dev.lethewind.reader"
            },
            guardChecker = object : CopilotGuardChecker {
                override fun checkScreenCapture(windowId: Int?, packageName: String?): GuardVerdict = GuardVerdict.Allow
                override fun checkAction(action: ProposedAction, targetNode: UiNodeDto?, packageName: String?): GuardVerdict =
                    GuardVerdict.Allow
            },
            actionPerformer = object : CopilotActionPerformer {
                override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
            },
            confirmationHandler = object : CopilotConfirmationHandler {
                override suspend fun confirmSendPreview(preview: dev.lethewind.picocu.copilot.SendPreview) =
                    PreviewConfirmation.Approved(rememberForSession = true)

                override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
            },
            nowMs = { clock.addAndGet(1000L) },
        )

        orchestrator.addSnapshotListener { observedSnapshots.add(it) }

        // Blank question rejected without calling backend
        val blankSummary = orchestrator.askCustom("   ", includeScreenshot = false)
        assertFalse(blankSummary.ok)
        assertEquals(BackendError.INVALID_CONFIG, blankSummary.errorCode)
        assertEquals(0, capturedRequests.size)

        // Run 8 turns -> history bounded to MAX_HISTORY_TURNS (6) and credentials sanitized
        for (i in 1..8) {
            val res = orchestrator.askCustom("第 $i 问", includeScreenshot = false)
            assertTrue(res.ok)
        }
        assertEquals(8, capturedRequests.size)
        // Turn 2 received turn 1 history; turn 8 received 6 previous turns (12 messages)
        assertEquals(2, capturedRequests[1].history.size)
        assertEquals(CopilotOrchestrator.MAX_HISTORY_TURNS * 2, capturedRequests[7].history.size)
        assertEquals("pkg:dev.lethewind.reader", capturedRequests[7].sessionId)

        val history = orchestrator.getHistory("pkg:dev.lethewind.reader")
        assertEquals(CopilotOrchestrator.MAX_HISTORY_TURNS, history.size)
        assertEquals("第 3 问", history.first().question)
        assertEquals("第 8 问", history.last().question)
        assertFalse(history.last().answer.contains("mockBearer1234"))
        assertTrue(history.last().answer.contains("[REDACTED]"))
        assertFalse((history.last().screenSummary ?: "").contains("sk-sample123456789"))

        // FLAG_SECURE window hit -> MUST NOT send to backend and MUST NOT add to history
        blockNextWithFlagSecure = true
        val blockedEvents = mutableListOf<CopilotSessionEvent>()
        val blockedRes = orchestrator.askCustom("查看密码页", includeScreenshot = true) { blockedEvents.add(it) }
        assertFalse(blockedRes.ok)
        assertEquals(BackendError.SENSITIVE_SCREEN_DENIED, blockedRes.errorCode)
        assertEquals(8, capturedRequests.size) // zero outbound network call
        assertEquals(CopilotOrchestrator.MAX_HISTORY_TURNS, orchestrator.getHistory("pkg:dev.lethewind.reader").size)
        assertTrue(orchestrator.getHistory("pkg:com.bank.secure").isEmpty())
        assertEquals(CopilotSessionStatus.BLOCKED, orchestrator.currentSessionSnapshot().status)
        assertEquals("window.flag_secure", orchestrator.currentSessionSnapshot().blockedRuleId)
        assertTrue(blockedEvents.any { it is CopilotSessionEvent.BlockedByGuard && it.ruleId == "window.flag_secure" })

        // clearHistory wipes stored turns and updates snapshot
        orchestrator.clearHistory()
        assertTrue(orchestrator.getHistory("pkg:dev.lethewind.reader").isEmpty())
        assertTrue(orchestrator.sessionState.value.turns.isEmpty())
        assertTrue(observedSnapshots.isNotEmpty())
    }

    @Test
    fun webhookAndMcpBackendsPropagateSessionIdHistoryAndSupportResetCapabilities() = runBlocking {
        val capturedWebhookPaths = mutableListOf<Pair<String, String>>()
        val secretStore = InMemorySecretStore().apply { put("wh-sec", "shared-hmac-secret") }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            capturedWebhookPaths.add(path to body)
            val respBytes = when (path) {
                "/capabilities" -> """{"ok":true,"mode":"openai","visionSupported":true,"model":"demo"}"""
                "/session/reset" -> """{"ok":true,"clearedSessions":["s1"],"remainingSessions":0}"""
                "/mcp" -> {
                    if (body.contains("\"initialize\"")) {
                        """{"jsonrpc":"2.0","id":"1","result":{"protocolVersion":"2024-11-05","capabilities":{}}}"""
                    } else {
                        """{"jsonrpc":"2.0","id":"r1","result":{"content":[{"type":"text","text":"mcp-ok"}]}}"""
                    }
                }
                else -> """{"schema":1,"text":"webhook-ok","actions":[]}"""
            }.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, respBytes.size.toLong())
            ex.responseBody.use { it.write(respBytes) }
        }
        server.start()
        val port = server.address.port

        try {
            val whCfg = BackendConfig(
                id = "wh1",
                type = BackendType.WEBHOOK,
                displayName = "Bridge",
                baseUrl = "http://127.0.0.1:$port",
                secretRef = "wh-sec",
                allowPlaintextLan = true,
            )
            val wh = WebhookBackend(whCfg, secretStore)
            val whEvents = wh.ask(
                CopilotRequest(
                    requestId = "req-1",
                    prompt = "继续解释",
                    sessionId = "pkg:demo",
                    history = listOf(
                        CopilotMessage("user", "上一步"),
                        CopilotMessage("assistant", "上一步回答"),
                    ),
                ),
            ).toList()
            assertTrue(whEvents.any { it is CopilotEvent.TextDelta && it.text == "webhook-ok" })
            val askBody = capturedWebhookPaths.first { it.first == "/ask" }.second
            assertTrue(askBody.contains("\"sessionId\":\"pkg:demo\""))
            assertTrue(askBody.contains("\"上一步回答\""))

            val caps = wh.fetchCapabilities()
            assertNotNull(caps)
            assertTrue(wh.resetRemoteSession("pkg:demo"))
            assertEquals("""{"sessionId":"pkg:demo"}""", capturedWebhookPaths.last().second)
            assertFalse(wh.resetRemoteSession(" "))
            assertEquals(1, capturedWebhookPaths.count { it.first == "/session/reset" })

            val mcpCfg = BackendConfig(
                id = "mcp1",
                type = BackendType.MCP_HTTP,
                displayName = "MCP",
                baseUrl = "http://127.0.0.1:$port/mcp",
                allowPlaintextLan = true,
            )
            val mcp = McpBridgeBackend(mcpCfg, secretStore)
            val mcpEvents = mcp.ask(
                CopilotRequest(
                    requestId = "req-2",
                    prompt = "追问",
                    sessionId = "pkg:demo",
                    history = listOf(CopilotMessage("user", "hi"), CopilotMessage("assistant", "hello")),
                ),
            ).toList()
            assertTrue(mcpEvents.any { it is CopilotEvent.TextDelta && it.text == "mcp-ok" })
            val mcpToolBody = capturedWebhookPaths.last { it.first == "/mcp" }.second
            assertTrue(mcpToolBody.contains("\"sessionId\":\"pkg:demo\""))
            assertTrue(mcpToolBody.contains("\"history\""))
        } finally {
            server.stop(0)
        }
    }

    // ---------- 2. Tree fingerprint + WaitStableEngine + HTTP /v1/wait_stable ----------

    @Test
    fun waitStableEngineStabilizesAfterChangesAndTimesOutWhenUnstable() = runBlocking {
        // Same structure with different snapshotId / timestampMs MUST produce identical hash
        val h1 = TreeDiffEngine.computeTreeFingerprint(makeTree(1L, "Loading"))
        val h2 = TreeDiffEngine.computeTreeFingerprint(makeTree(99L, "Loading"))
        val h3 = TreeDiffEngine.computeTreeFingerprint(makeTree(100L, "Ready"))
        assertEquals(h1, h2)
        assertNotEquals(h1, h3)

        // Transitions from Loading -> Ready, then stays Ready for >= 400ms
        val fakeNow = AtomicLong(0L)
        val pollIdx = AtomicInteger(0)
        val sequence = listOf("Loading", "Ready", "Ready", "Ready", "Ready", "Ready", "Ready")

        val res = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 400L, timeoutMs = 3000L, pollMs = 100L, format = "compact"),
            pollTree = {
                val i = pollIdx.getAndIncrement()
                val label = sequence[i.coerceAtMost(sequence.lastIndex)]
                WaitStablePollOutcome.Snapshot(makeTree((i + 1).toLong(), label))
            },
            nowMs = { fakeNow.get() },
            sleepFn = { ms -> fakeNow.addAndGet(ms) },
        )
        assertTrue(res is WaitStableResult.Done)
        val done = res as WaitStableResult.Done
        assertEquals(200, done.httpStatus)
        assertTrue(done.response.ok)
        assertTrue(done.response.stable)
        assertEquals(h3, done.response.treeHash)
        assertTrue(done.response.stableMs >= 400L)
        assertTrue(done.response.polls >= 5)
        assertTrue(done.response.compactTree?.contains("Ready") == true)

        // Always changing -> HTTP 408 timeout
        val timeoutNow = AtomicLong(0L)
        val changingIdx = AtomicInteger(0)
        val timeoutRes = WaitStableEngine.awaitStable(
            req = WaitStableRequest(stableMs = 300L, timeoutMs = 500L, pollMs = 100L),
            pollTree = {
                val i = changingIdx.incrementAndGet()
                WaitStablePollOutcome.Snapshot(makeTree(i.toLong(), "Frame-$i"))
            },
            nowMs = { timeoutNow.get() },
            sleepFn = { ms -> timeoutNow.addAndGet(ms) },
        ) as WaitStableResult.Done
        assertEquals(408, timeoutRes.httpStatus)
        assertFalse(timeoutRes.response.ok)
        assertFalse(timeoutRes.response.stable)
        assertEquals("WAIT_STABLE_TIMEOUT", timeoutRes.response.errorCode)
    }

    // ---------- 3. ClipboardSyncPolicy + Authenticated HTTP /v1/clipboard & /v1/wait_stable ----------

    @Test
    fun clipboardPolicyAndAuthenticatedHttpRoutesEnforceBearerTokenRedactionAndSensitiveFlag() = runBlocking {
        // Policy unit checks
        val redacted = ClipboardSyncPolicy.sanitizeForRead(
            ClipboardEntrySnapshot(
                hasText = true,
                text = "Header Bearer exampleBearer123 password=MyPass99 sk-abcdefghijklmnop",
                label = "Test",
                isSensitive = false,
            ),
            maxLength = 4096,
            redactSensitive = true,
        )
        assertTrue(redacted.redacted)
        assertFalse(redacted.text.contains("exampleBearer123"))
        assertFalse(redacted.text.contains("MyPass99"))
        assertFalse(redacted.text.contains("sk-abcdefghijklmnop"))

        val sensitiveMasked = ClipboardSyncPolicy.sanitizeForRead(
            ClipboardEntrySnapshot(hasText = true, text = "123456", label = "OTP", isSensitive = true),
            redactSensitive = false, // EXTRA_IS_SENSITIVE MUST ALWAYS be masked
        )
        assertEquals(ClipboardSyncPolicy.REDACTED_SENSITIVE_CLIP, sensitiveMasked.text)
        assertTrue(sensitiveMasked.sensitive)
        assertTrue(sensitiveMasked.redacted)

        val trunc = ClipboardSyncPolicy.sanitizeForRead(
            ClipboardEntrySnapshot(hasText = true, text = "A".repeat(100)),
            maxLength = 20,
        )
        assertTrue(trunc.truncated)
        assertEquals(20, trunc.text.length)
        assertEquals(100, trunc.originalLength)

        // End-to-end authenticated LocalHttpServer test for /v1/clipboard and /v1/wait_stable
        val authMgr = LanAuthManager(InMemoryLanStore())
        val token = authMgr.getOrCreateToken()
        val emergencyMgr = EmergencyStopManager()
        val clipState = AtomicReference(ClipboardEntrySnapshot(hasText = true, text = "initial-clip", label = "Init", isSensitive = false))
        val fakeGateway = object : ClipboardGateway {
            override suspend fun readPrimaryText(): ClipboardEntrySnapshot = clipState.get()
            override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean): Boolean {
                clipState.set(ClipboardEntrySnapshot(hasText = text.isNotEmpty(), text = text, label = label, isSensitive = sensitive))
                return true
            }
        }
        val fakeNow = AtomicLong(0L)
        val port = pickFreePort()
        val server = LocalHttpServer(
            port = port,
            allowLan = false,
            authValidator = { authMgr.verifyAuthorizationHeader(it) },
            builtInRouteFallback = { req ->
                when (req.path) {
                    "/v1/clipboard", "/clipboard" -> BuiltInWirelessRoutes.handleClipboard(
                        req = req,
                        gateway = fakeGateway,
                        emergencyStopManager = emergencyMgr,
                    )
                    "/v1/wait_stable", "/wait_stable" -> BuiltInWirelessRoutes.handleWaitStable(
                        req = req,
                        pollTree = { WaitStablePollOutcome.Snapshot(makeTree(42L, "StableScreen")) },
                        nowMs = { fakeNow.get() },
                        sleepFn = { ms -> fakeNow.addAndGet(ms) },
                    )
                    else -> null
                }
            },
        ) { _ ->
            HttpResponse.json(404, """{"ok":false,"error":"not found"}""")
        }
        server.start()
        try {
            // 1. Unauthenticated GET /v1/clipboard MUST be rejected with 401
            val unauthConn = URL("http://127.0.0.1:$port/v1/clipboard").openConnection() as HttpURLConnection
            assertEquals(401, unauthConn.responseCode)

            // 2. Authenticated GET /v1/clipboard succeeds
            val getConn = (URL("http://127.0.0.1:$port/v1/clipboard").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer $token")
            }
            assertEquals(200, getConn.responseCode)
            val readResp = json.decodeFromString<ClipboardReadResponse>(
                getConn.inputStream.readBytes().toString(StandardCharsets.UTF_8),
            )
            assertEquals("initial-clip", readResp.text)
            assertFalse(readResp.sensitive)

            // 3. Authenticated POST /v1/clipboard with sensitive=true marks EXTRA_IS_SENSITIVE
            val postConn = (URL("http://127.0.0.1:$port/v1/clipboard").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json")
                outputStream.use {
                    it.write("""{"text":"pin-4321","label":"PIN","sensitive":true}""".toByteArray(StandardCharsets.UTF_8))
                }
            }
            assertEquals(200, postConn.responseCode)
            assertTrue(clipState.get().isSensitive)

            // Subsequent GET MUST return masked placeholder
            val getAfter = (URL("http://127.0.0.1:$port/v1/clipboard").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer $token")
            }
            val readAfter = json.decodeFromString<ClipboardReadResponse>(
                getAfter.inputStream.readBytes().toString(StandardCharsets.UTF_8),
            )
            assertEquals(ClipboardSyncPolicy.REDACTED_SENSITIVE_CLIP, readAfter.text)
            assertTrue(readAfter.sensitive)

            // 4. Authenticated POST /v1/wait_stable returns 200 with hash & compact tree
            val wsConn = (URL("http://127.0.0.1:$port/v1/wait_stable").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json")
                outputStream.use {
                    it.write("""{"stableMs":200,"timeoutMs":1000,"pollMs":50}""".toByteArray(StandardCharsets.UTF_8))
                }
            }
            assertEquals(200, wsConn.responseCode)
            val wsResp = json.decodeFromString<WaitStableResponse>(
                wsConn.inputStream.readBytes().toString(StandardCharsets.UTF_8),
            )
            assertTrue(wsResp.ok)
            assertTrue(wsResp.stable)
            assertEquals(42L, wsResp.snapshotId)
            assertTrue(wsResp.compactTree?.contains("StableScreen") == true)

            // 5. Emergency stop locks clipboard with HTTP 423
            emergencyMgr.emergencyStop(StopReason.REMOTE_REQUEST, "test stop")
            val stopConn = (URL("http://127.0.0.1:$port/v1/clipboard").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer $token")
            }
            assertEquals(423, stopConn.responseCode)
        } finally {
            server.stop()
        }
    }
}
