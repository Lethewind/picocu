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
import dev.lethewind.picocu.copilot.CopilotOrchestrator
import dev.lethewind.picocu.copilot.CopilotRequest
import dev.lethewind.picocu.copilot.CopilotRunSummary
import dev.lethewind.picocu.copilot.CopilotScreenProvider
import dev.lethewind.picocu.copilot.CopilotSessionEvent
import dev.lethewind.picocu.copilot.CopilotSessionStatus
import dev.lethewind.picocu.copilot.InMemorySecretStore
import dev.lethewind.picocu.copilot.McpBridgeBackend
import dev.lethewind.picocu.copilot.PlanConfirmation
import dev.lethewind.picocu.copilot.PlannedActionStep
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.ProbeResult
import dev.lethewind.picocu.copilot.ProposedAction
import dev.lethewind.picocu.copilot.SendPreview
import dev.lethewind.picocu.copilot.Usage
import dev.lethewind.picocu.copilot.WebhookBackend
import dev.lethewind.picocu.ui.Capability
import dev.lethewind.picocu.ui.CompanionPresenter
import dev.lethewind.picocu.ui.CompanionScene
import dev.lethewind.picocu.ui.CompanionTranscript
import dev.lethewind.picocu.ui.ConsoleFacts
import dev.lethewind.picocu.ui.SpatialUiLogic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Integration regression tests for PicoCU v0.5.0 dual-branch convergence:
 * 1. Companion custom free-form ask -> CopilotOrchestrator.askCustom with SendPreview confirmation,
 *    multi-turn history accumulation (capped at 6 turns), and deduplicated CompanionTranscript rendering.
 * 2. FLAG_SECURE / SensitiveScreenGuard block never sends data and NEVER enters orchestrator or
 *    CompanionTranscript history (neither synced nor standalone).
 * 3. Clear conversation synchronously wipes orchestrator & transcript history and asynchronously
 *    notifies Webhook / MCP Bridge `POST /session/reset` on background IO, ignoring network failures.
 * 4. v0.5.0 version bump, zero-truncation Copilot capability labels, and private-IP / token redaction.
 */
class V05IntegrationTest {

    private fun makeTree(snapshotId: Long, text: String): TreeSnapshotResponse {
        val win = WindowSnapshot(
            id = 42,
            title = "BiliSpace",
            packageName = "dev.lethewind.bilispace",
            type = 1,
            typeName = "APPLICATION",
            layer = 3,
            displayId = 0,
            active = true,
            focused = true,
            accessibilityFocused = false,
            pictureInPicture = false,
            hasRoot = true,
            bounds = BoundsDto(0, 0, 1920, 1080),
        )
        val root = UiNodeDto(
            ref = "@1",
            windowId = 42,
            className = "android.widget.TextView",
            shortClass = "TextView",
            packageName = "dev.lethewind.bilispace",
            text = text,
            bounds = BoundsDto(0, 0, 600, 120),
            center = listOf(300, 60),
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

    @Test
    fun customAskFlowsThroughPreviewMultiTurnRenderingAndNeverRecordsFlagSecure() = runBlocking {
        val store = CopilotCompanionStore().apply { markCompanionAttached(true) }
        val transcript = CompanionTranscript(maxTurns = 6)
        store.addListener { transcript.onState(it) }

        val previewCalls = AtomicInteger(0)
        val previewFlagSecureChecks = CopyOnWriteArrayList<Boolean>()
        val outboundRequests = CopyOnWriteArrayList<CopilotRequest>()

        val backend = object : CopilotBackend {
            override val descriptor = BackendDescriptor(
                id = "bridge-v05",
                displayName = "Bridge",
                supportsImage = true,
                supportsStreaming = true,
                supportsActions = false,
                supportsTranscription = false,
            )

            override fun ask(request: CopilotRequest) = flow {
                outboundRequests.add(request)
                emit(CopilotEvent.TextDelta("答："))
                emit(CopilotEvent.TextDelta("收到「${request.prompt}」"))
                emit(CopilotEvent.Completed(Usage(10, 12, 22)))
            }

            override suspend fun probe() = ProbeResult(ok = true)
        }

        var flagSecureNext = false
        val clock = AtomicLong(1_760_000_000_000L)
        val orchestrator = CopilotOrchestrator(
            backendProvider = { backend },
            screenProvider = object : CopilotScreenProvider {
                override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean): CapturedScreen {
                    if (flagSecureNext) {
                        return CapturedScreen(
                            windowId = 99,
                            packageName = "com.bank.vault",
                            appLabel = "Vault",
                            sanitizedText = null,
                            blockedByRuleId = "window.flag_secure",
                            blockedReason = "Protected FLAG_SECURE window",
                        )
                    }
                    return CapturedScreen(
                        windowId = 42,
                        packageName = "dev.lethewind.bilispace",
                        appLabel = "BiliSpace",
                        sanitizedText = "当前视频页",
                        tree = makeTree(1L, "当前视频页"),
                    )
                }

                override suspend fun captureTreeSnapshot(windowId: Int?): TreeSnapshotResponse = makeTree(1L, "当前视频页")
                override suspend fun getCurrentForegroundPackage(): String = "dev.lethewind.bilispace"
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
                override suspend fun confirmSendPreview(preview: SendPreview): PreviewConfirmation {
                    previewCalls.incrementAndGet()
                    val deferred = store.beginPreviewConfirmation(preview)
                    // Preview card MUST enforce FLAG_SECURE even when consoleFlagSecureEnabled=false
                    previewFlagSecureChecks.add(
                        CompanionSecureFlagPolicy.shouldApplyFlagSecure(store.snapshot(), consoleFlagSecureEnabled = false),
                    )
                    store.submitPreviewDecision(PreviewConfirmation.Approved(rememberForSession = false))
                    return deferred.await()
                }

                override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
            },
            nowMs = { clock.addAndGet(1000L) },
        )

        orchestrator.addSnapshotListener { transcript.onSessionSnapshot(it) }
        transcript.onSessionSnapshot(orchestrator.currentSessionSnapshot())

        suspend fun runCustomTurn(question: String): CopilotRunSummary {
            val buf = StringBuilder()
            var shown = false
            return orchestrator.askCustom(
                question = question,
                includeScreenshot = true,
                attachWindow = true,
                allowActions = false,
            ) { event ->
                when (event) {
                    is CopilotSessionEvent.BlockedByGuard -> {
                        store.showResult(
                            title = question,
                            status = "敏感页护栏已拦截 (${event.ruleId})",
                            body = "为保护隐私，当前页面禁止外发：${event.reason}",
                        )
                    }
                    is CopilotSessionEvent.AnswerDelta -> {
                        buf.append(event.text)
                        if (!shown) {
                            shown = true
                            store.showResult(question, "流式回答中…", buf.toString())
                        } else {
                            store.updateResult("流式回答中…", buf.toString())
                        }
                    }
                    is CopilotSessionEvent.AnswerCompleted -> {
                        val usageNote = event.usage?.totalTokens?.let { " · ${it} tokens" } ?: ""
                        if (!shown) {
                            shown = true
                            store.showResult(question, "回答完成$usageNote", event.fullText)
                        } else {
                            store.updateResult("回答完成$usageNote", event.fullText)
                        }
                    }
                    else -> Unit
                }
            }
        }

        // Ask 7 custom questions -> preview confirmation runs every turn, history bounded at 6, zero duplicates
        for (i in 1..7) {
            val summary = runCustomTurn("自由提问 $i")
            assertTrue("Turn $i should succeed", summary.ok)
            assertEquals(i.coerceAtMost(6), transcript.turns.size)
            assertEquals("自由提问 $i", transcript.turns.last().question)
            assertEquals("答：收到「自由提问 $i」", transcript.turns.last().body)
            assertTrue(transcript.turns.last().status.contains("22 tokens"))
            assertFalse(transcript.turns.last().inProgress)
        }
        assertEquals(7, previewCalls.get())
        assertTrue("Every preview must enforce FLAG_SECURE", previewFlagSecureChecks.all { it })
        assertEquals(7, outboundRequests.size)
        // Turn 7 carries 6 previous turns (12 messages)
        assertEquals(12, outboundRequests[6].history.size)
        assertEquals(listOf("自由提问 2", "自由提问 3", "自由提问 4", "自由提问 5", "自由提问 6", "自由提问 7"), transcript.turns.map { it.question })

        // Hit FLAG_SECURE on turn 8 -> zero outbound call, transient notice shown while active, NEVER enters history
        flagSecureNext = true
        val blocked = runCustomTurn("读取银行验证码")
        assertFalse(blocked.ok)
        assertEquals(BackendError.SENSITIVE_SCREEN_DENIED, blocked.errorCode)
        assertEquals(7, outboundRequests.size)
        assertEquals(CopilotSessionStatus.BLOCKED, orchestrator.currentSessionSnapshot().status)
        assertEquals("window.flag_secure", orchestrator.currentSessionSnapshot().blockedRuleId)
        assertTrue(orchestrator.getHistory("pkg:com.bank.vault").isEmpty())
        assertEquals(6, orchestrator.getHistory("pkg:dev.lethewind.bilispace").size)
        assertFalse(orchestrator.getHistory("pkg:dev.lethewind.bilispace").any { it.question.contains("银行验证码") })

        // Dismissing the transient block notice leaves ONLY the 6 allowed turns (blocked turn NEVER sealed)
        store.invokeClosePanel()
        assertEquals(6, transcript.turns.size)
        assertFalse(transcript.turns.any { it.question.contains("银行验证码") || it.status.contains("flag_secure", ignoreCase = true) })
        assertEquals(CompanionScene.CONVERSATION, CompanionPresenter.scene(store.snapshot(), transcript.turns.isNotEmpty()))

        // Standalone CompanionTranscript also refuses to seal FLAG_SECURE / guard-blocked notices
        val standalone = CompanionTranscript(maxTurns = 6)
        standalone.onState(
            CompanionUiState(
                panelMode = CompanionPanelMode.STREAMING_RESULT,
                expanded = true,
                title = "查看敏感页",
                statusText = "敏感页护栏已拦截 (window.flag_secure)",
                bodyText = "为保护隐私，当前页面禁止外发",
            ),
        )
        standalone.onState(CompanionUiState(panelMode = CompanionPanelMode.IDLE, expanded = true))
        assertTrue("Blocked notice must never seal into standalone transcript", standalone.turns.isEmpty())
    }

    @Test
    fun clearConversationResetsLocalHistoryAndAsynchronouslyNotifiesWebhookAndMcpResetIgnoringNetworkFailure() = runBlocking {
        val resetHits = CopyOnWriteArrayList<Triple<String, String, String?>>()
        val secretStore = InMemorySecretStore().apply { put("sec-1", "test-bridge-secret") }

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val sig = ex.requestHeaders.getFirst(WebhookBackend.HEADER_SIGNATURE)
            val auth = ex.requestHeaders.getFirst("Authorization")
            if (path == "/session/reset") {
                resetHits.add(Triple(path, body, sig ?: auth))
            }
            val resp = when (path) {
                "/session/reset" -> """{"ok":true,"clearedSessions":["pkg:demo"],"remainingSessions":0}"""
                "/mcp" -> {
                    if (body.contains("\"initialize\"")) {
                        """{"jsonrpc":"2.0","id":"1","result":{"protocolVersion":"2024-11-05","capabilities":{}}}"""
                    } else {
                        """{"jsonrpc":"2.0","id":"2","result":{"content":[{"type":"text","text":"mcp-reply"}]}}"""
                    }
                }
                else -> """{"schema":1,"text":"webhook-reply","actions":[]}"""
            }.toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()
        val port = server.address.port
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            fun makeOrchestrator(backend: CopilotBackend): CopilotOrchestrator = CopilotOrchestrator(
                backendProvider = { backend },
                screenProvider = object : CopilotScreenProvider {
                    override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean) =
                        CapturedScreen(42, "dev.lethewind.demo", "Demo", "Hello", makeTree(1L, "Hello"))
                    override suspend fun captureTreeSnapshot(windowId: Int?) = makeTree(1L, "Hello")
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
                    override suspend fun confirmSendPreview(preview: SendPreview) = PreviewConfirmation.Approved(true)
                    override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                    override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                    override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
                },
            )

            // 1. Webhook backend: clearHistoryWithRemoteReset clears local history immediately & hits signed /session/reset
            val whBackend = WebhookBackend(
                config = BackendConfig(
                    id = "wh-test",
                    type = BackendType.WEBHOOK,
                    displayName = "Webhook",
                    baseUrl = "http://127.0.0.1:$port",
                    secretRef = "sec-1",
                    allowPlaintextLan = true,
                ),
                secretStore = secretStore,
            )
            val whOrch = makeOrchestrator(whBackend)
            val whTranscript = CompanionTranscript()
            whOrch.addSnapshotListener { whTranscript.onSessionSnapshot(it) }
            assertTrue(whOrch.askCustom("第一问", includeScreenshot = false).ok)
            assertEquals(1, whTranscript.turns.size)

            val whResetJob = whOrch.clearHistoryWithRemoteReset(scope = scope, clearAll = true)
            assertNotNull(whResetJob)
            // Synchronously cleared before background HTTP completes
            assertTrue(whOrch.getHistory("pkg:dev.lethewind.demo").isEmpty())
            assertTrue(whOrch.currentSessionSnapshot().turns.isEmpty())
            assertTrue(whTranscript.turns.isEmpty())
            whResetJob!!.join()
            assertEquals(1, resetHits.size)
            assertEquals("/session/reset", resetHits[0].first)
            assertEquals("""{"all":true}""", resetHits[0].second)
            assertTrue(resetHits[0].third?.startsWith("sha256=") == true)

            // 2. MCP Bridge backend: clearHistoryWithRemoteReset resets local MCP session & posts /session/reset
            val mcpBackend = McpBridgeBackend(
                config = BackendConfig(
                    id = "mcp-test",
                    type = BackendType.MCP_HTTP,
                    displayName = "MCP",
                    baseUrl = "http://127.0.0.1:$port/mcp",
                    secretRef = "sec-1",
                    allowPlaintextLan = true,
                ),
                secretStore = secretStore,
            )
            val mcpOrch = makeOrchestrator(mcpBackend)
            assertTrue(mcpOrch.askCustom("MCP 追问", includeScreenshot = false).ok)
            assertEquals(1, mcpOrch.getHistory("pkg:dev.lethewind.demo").size)

            val mcpResetJob = mcpOrch.clearHistoryWithRemoteReset(scope = scope, clearAll = true)
            assertNotNull(mcpResetJob)
            assertTrue(mcpOrch.getHistory("pkg:dev.lethewind.demo").isEmpty())
            mcpResetJob!!.join()
            assertEquals(2, resetHits.size)
            assertEquals("/session/reset", resetHits[1].first)
            assertEquals("""{"all":true}""", resetHits[1].second)
            assertTrue(resetHits[1].third?.startsWith("Bearer ") == true)

            // 3. Unreachable server: network failure is ignored cleanly without throwing or blocking
            val closedPort = ServerSocket(0).use { it.localPort }
            val deadWebhook = WebhookBackend(
                config = BackendConfig(
                    id = "wh-dead",
                    type = BackendType.WEBHOOK,
                    displayName = "Dead",
                    baseUrl = "http://127.0.0.1:$closedPort",
                    allowPlaintextLan = true,
                    connectTimeoutMs = 1_000L,
                ),
                secretStore = secretStore,
            )
            val deadOrch = makeOrchestrator(deadWebhook)
            val deadJob = deadOrch.clearHistoryWithRemoteReset(scope = scope, clearAll = true)
            assertNotNull(deadJob)
            deadJob!!.join()
            assertFalse("Background reset failure must be swallowed cleanly", deadJob.isCancelled)
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }

    @Test
    fun releaseVersionPreviewHistoryCountAndStaleSnapshotProtectionHold() = runBlocking {
        // Compiled build constants (real BuildConfig values, not source string grep)
        assertEquals("0.6.4", BuildConfig.VERSION_NAME)
        assertEquals(12, BuildConfig.VERSION_CODE)

        // New version string passes redaction untouched, while private IPs & tokens stay redacted
        val versionLabel = "v${BuildConfig.VERSION_NAME} · API 35"
        assertEquals(versionLabel, SpatialUiLogic.redactPrivateHosts(versionLabel))
        assertFalse(SpatialUiLogic.redactPrivateHosts("http://192.168.0.0:8787").contains("192.168.0.0"))
        assertEquals("SHA256-b0d3131d", SpatialUiLogic.maskTokenPreview("abcd1234567890wxyz"))

        // P2-7: SendPreview explicitly discloses attached history turns in formatted preview text
        val observedPreviews = CopyOnWriteArrayList<SendPreview>()
        val backend = object : CopilotBackend {
            override val descriptor = BackendDescriptor("b1", "TestBackend", true, true, false, false)
            override fun ask(request: CopilotRequest) = flow {
                emit(CopilotEvent.TextDelta("回复：${request.prompt}"))
                emit(CopilotEvent.Completed(Usage(4, 6, 10)))
            }
            override suspend fun probe() = ProbeResult(ok = true)
        }
        val orch = CopilotOrchestrator(
            backendProvider = { backend },
            screenProvider = object : CopilotScreenProvider {
                override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean) =
                    CapturedScreen(42, "dev.lethewind.demo", "Demo", "正文", makeTree(1L, "正文"))
                override suspend fun captureTreeSnapshot(windowId: Int?) = makeTree(1L, "正文")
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
                override suspend fun confirmSendPreview(preview: SendPreview): PreviewConfirmation {
                    observedPreviews.add(preview)
                    return PreviewConfirmation.Approved(rememberForSession = false)
                }
                override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
            },
        )

        assertTrue(orch.askCustom("第一轮", includeScreenshot = false).ok)
        assertTrue(orch.askCustom("第二轮", includeScreenshot = false).ok)
        assertTrue(orch.askCustom("第三轮", includeScreenshot = false).ok)
        assertEquals(3, observedPreviews.size)
        assertEquals(0, observedPreviews[0].historyTurnCount)
        assertEquals(1, observedPreviews[1].historyTurnCount)
        assertEquals(2, observedPreviews[2].historyTurnCount)
        assertTrue(CopilotPreviewFormatter.formatPreviewInfo(observedPreviews[0]).contains("附带历史：0 轮"))
        assertTrue(CopilotPreviewFormatter.formatPreviewInfo(observedPreviews[2]).contains("附带历史：2 轮"))

        // P2-6: Stale snapshot delivered out-of-order after clearHistory MUST NOT flash old turns back
        val stalePreClearSnapshot = orch.currentSessionSnapshot()
        assertEquals(3, stalePreClearSnapshot.turns.size)
        val transcript = CompanionTranscript()
        transcript.onSessionSnapshot(stalePreClearSnapshot)
        assertEquals(3, transcript.turns.size)

        orch.clearHistory()
        val clearedSnapshot = orch.currentSessionSnapshot()
        assertTrue(clearedSnapshot.generation > stalePreClearSnapshot.generation)
        assertTrue(clearedSnapshot.sequence > stalePreClearSnapshot.sequence)
        assertNotEquals(stalePreClearSnapshot.sessionId, clearedSnapshot.sessionId)
        assertTrue(clearedSnapshot.turns.isEmpty())

        transcript.onSessionSnapshot(clearedSnapshot)
        assertTrue(transcript.turns.isEmpty())
        // Replaying the older pre-clear snapshot must be ignored
        transcript.onSessionSnapshot(stalePreClearSnapshot)
        assertTrue("Stale snapshot must never resurrect cleared turns in transcript", transcript.turns.isEmpty())

        // Console CopilotPage capability labels obey zero-truncation short-pill budget (2..6 chars)
        val copilotCaps = listOf(
            Capability("多模态看图", true),
            Capability("流式输出", true),
            Capability("多轮记忆", true),
        )
        val facts = ConsoleFacts(
            serviceConnected = true,
            backendTypeLabel = "Webhook",
            copilotHistoryTurns = 3,
            copilotMaxHistoryTurns = 6,
            copilotCapabilities = copilotCaps,
        )
        assertEquals(3, facts.copilotHistoryTurns)
        assertEquals(6, facts.copilotMaxHistoryTurns)
        assertTrue(facts.copilotCapabilities.all { it.label.length in 2..6 })
    }
}
