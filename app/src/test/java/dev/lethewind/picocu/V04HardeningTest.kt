package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.sun.net.httpserver.HttpServer
import dev.lethewind.picocu.copilot.ActionExecutionResult
import dev.lethewind.picocu.copilot.ActionPlanPreview
import dev.lethewind.picocu.copilot.BackendConfig
import dev.lethewind.picocu.copilot.BackendDescriptor
import dev.lethewind.picocu.copilot.BackendError
import dev.lethewind.picocu.copilot.BackendType
import dev.lethewind.picocu.copilot.BackendUrlPolicy
import dev.lethewind.picocu.copilot.CapturedScreen
import dev.lethewind.picocu.copilot.ClipboardOutbox
import dev.lethewind.picocu.copilot.CopilotActionPerformer
import dev.lethewind.picocu.copilot.CopilotAskOptions
import dev.lethewind.picocu.copilot.CopilotBackend
import dev.lethewind.picocu.copilot.CopilotConfigRepository
import dev.lethewind.picocu.copilot.CopilotConfirmationHandler
import dev.lethewind.picocu.copilot.CopilotConnectionRegistry
import dev.lethewind.picocu.copilot.CopilotEvent
import dev.lethewind.picocu.copilot.CopilotGuardChecker
import dev.lethewind.picocu.copilot.CopilotHttpSupport
import dev.lethewind.picocu.copilot.CopilotOrchestrator
import dev.lethewind.picocu.copilot.CopilotRequest
import dev.lethewind.picocu.copilot.CopilotScreenProvider
import dev.lethewind.picocu.copilot.CopilotSessionEvent
import dev.lethewind.picocu.copilot.DnsResolver
import dev.lethewind.picocu.copilot.EnqueueResult
import dev.lethewind.picocu.copilot.ExecutionHaltReason
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.ExtractedItemKind
import dev.lethewind.picocu.copilot.InMemorySecretStore
import dev.lethewind.picocu.copilot.McpBridgeBackend
import dev.lethewind.picocu.copilot.OpenAiCompatibleBackend
import dev.lethewind.picocu.copilot.OutboxPollResponse
import dev.lethewind.picocu.copilot.PlanConfirmation
import dev.lethewind.picocu.copilot.PlannedActionStep
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.ProbeResult
import dev.lethewind.picocu.copilot.ProposedAction
import dev.lethewind.picocu.copilot.ProposedActionType
import dev.lethewind.picocu.copilot.SecretStore
import dev.lethewind.picocu.copilot.SendPreview
import dev.lethewind.picocu.copilot.UrlPolicyResult
import dev.lethewind.picocu.copilot.WebhookBackend
import dev.lethewind.picocu.ui.SpatialUiLogic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/**
 * Regression test suite for all 4 P1 fixes and critical P2 hardening items from the
 * PicoCU v0.4.0 cross-model final review.
 */
class V04HardeningTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ---------- P1-1: Immediate socket disconnect (<1s) on cancellation & emergency stop ----------

    @Test
    fun p1_1_cancelImmediatelyUnblocksHangingServerSocketInUnderOneSecond() = runBlocking {
        val serverAccepted = CountDownLatch(1)
        val serverSawDisconnect = CountDownLatch(1)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverThread = thread(isDaemon = true, name = "hanging-http-server") {
            runCatching {
                server.accept().use { client ->
                    client.soTimeout = 5_000
                    val ins = client.getInputStream()
                    val buf = ByteArray(1024)
                    // Read request headers, then deliberately NEVER respond so client blocks on responseCode
                    ins.read(buf)
                    serverAccepted.countDown()
                    while (ins.read(buf) != -1) {
                        // Drain until client disconnects
                    }
                    serverSawDisconnect.countDown()
                }
            }
        }

        try {
            val secrets = InMemorySecretStore().apply { put("k", "test-key") }
            val cfg = BackendConfig(
                id = "hang-openai",
                type = BackendType.OPENAI_COMPATIBLE,
                displayName = "Hanging OpenAI",
                baseUrl = "http://127.0.0.1:$port/v1",
                model = "gpt-test",
                secretRef = "k",
                allowPlaintextLan = true,
                connectTimeoutMs = 5_000L,
                totalTimeoutMs = 60_000L, // 60s read timeout; cancel MUST unblock in <1s!
            )
            val backend = OpenAiCompatibleBackend(
                config = cfg,
                secretStore = secrets,
                urlPolicy = BackendUrlPolicy { listOf(InetAddress.getByName("127.0.0.1")) },
                retryDelayMs = 0L,
            )

            val job = launch(Dispatchers.Default) {
                backend.ask(CopilotRequest(requestId = "hang-1", prompt = "hello")).collect { }
            }
            assertTrue("Server must accept connection", serverAccepted.await(3, TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            job.cancel(CancellationException("Wearer cancelled"))
            job.join()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            assertTrue("Cancellation must unblock blocking HTTP socket in <1000ms (was ${elapsedMs}ms)", elapsedMs < 1_000L)
            assertTrue("Server must observe socket disconnect promptly", serverSawDisconnect.await(2, TimeUnit.SECONDS))
            assertEquals(0, CopilotConnectionRegistry.activeCount())
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun p1_1_emergencyStopUnblocksHangingWebhookAndClearsSessionGrant() = runBlocking {
        val serverAccepted = CountDownLatch(1)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverThread = thread(isDaemon = true, name = "hanging-webhook-server") {
            runCatching {
                server.accept().use { client ->
                    client.soTimeout = 5_000
                    val buf = ByteArray(1024)
                    client.getInputStream().read(buf)
                    serverAccepted.countDown()
                    while (client.getInputStream().read(buf) != -1) {
                        // Hold open until emergencyStop disconnects socket
                    }
                }
            }
        }

        try {
            val secrets = InMemorySecretStore().apply { put("wh", "hmac-secret-123") }
            val cfg = BackendConfig(
                id = "hang-webhook",
                type = BackendType.WEBHOOK,
                displayName = "Hanging Webhook",
                baseUrl = "http://127.0.0.1:$port",
                secretRef = "wh",
                allowPlaintextLan = true,
                connectTimeoutMs = 5_000L,
                totalTimeoutMs = 60_000L,
            )
            val backend = WebhookBackend(
                config = cfg,
                secretStore = secrets,
                urlPolicy = BackendUrlPolicy { listOf(InetAddress.getByName("127.0.0.1")) },
                retryDelayMs = 0L,
            )

            val previewConfirmCalls = AtomicInteger(0)
            val orchestrator = CopilotOrchestrator(
                backendProvider = { backend },
                screenProvider = object : CopilotScreenProvider {
                    override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean) =
                        CapturedScreen(windowId = 1, packageName = "com.example.app", appLabel = "App", sanitizedText = "text")
                    override suspend fun captureTreeSnapshot(windowId: Int?) =
                        TreeSnapshotResponse(snapshotId = 1, timestampMs = 1L, totalNodes = 0, windows = emptyList())
                    override suspend fun getCurrentForegroundPackage() = "com.example.app"
                },
                guardChecker = allowAllGuard(),
                actionPerformer = object : CopilotActionPerformer {
                    override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
                },
                confirmationHandler = object : CopilotConfirmationHandler {
                    override suspend fun confirmSendPreview(preview: SendPreview): PreviewConfirmation {
                        val n = previewConfirmCalls.incrementAndGet()
                        return if (n == 1) {
                            PreviewConfirmation.Approved(rememberForSession = true)
                        } else {
                            PreviewConfirmation.Cancelled
                        }
                    }
                    override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                    override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                    override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
                },
            )

            val askDeferred = async(Dispatchers.Default) {
                orchestrator.ask(CopilotAskOptions(prompt = "Hang test", includeImage = false))
            }
            assertTrue("Server must accept webhook request", serverAccepted.await(3, TimeUnit.SECONDS))

            val t0 = System.nanoTime()
            orchestrator.emergencyStop()
            val summary = askDeferred.await()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            assertTrue("Emergency stop must unblock hanging socket in <1000ms (was ${elapsedMs}ms)", elapsedMs < 1_000L)
            assertFalse(summary.ok)
            assertEquals(ExecutionHaltReason.EMERGENCY_STOPPED, summary.haltReason)
            assertEquals(BackendError.CANCELLED, summary.errorCode)
            assertEquals(0, CopilotConnectionRegistry.activeCount())

            // P2: Emergency stop MUST have cleared the 5-minute session grant!
            orchestrator.resetEmergencyStop()
            assertEquals(1, previewConfirmCalls.get())
            val secondSummary = orchestrator.ask(CopilotAskOptions(prompt = "After resume", includeImage = false))
            assertEquals("Emergency stop MUST clear 5-minute session grant so next ask prompts again", 2, previewConfirmCalls.get())
            assertEquals(BackendError.CANCELLED, secondSummary.errorCode)
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000)
        }
    }

    // ---------- P1-2: targetSdk 35 cleartext config, HTTP IP pinning & HTTPS original-domain SNI ----------

    @Test
    fun p1_2_manifestConfiguresNetworkSecurityConfigPinsHttpAndUsesOriginalDomainForHttps() = runBlocking {
        // 1. Verify AndroidManifest.xml and res/xml/network_security_config.xml
        val manifestFile = locateProjectFile("app/src/main/AndroidManifest.xml")
        val netSecFile = locateProjectFile("app/src/main/res/xml/network_security_config.xml")
        assertTrue("network_security_config.xml must exist", netSecFile.isFile)
        val manifestText = manifestFile.readText(StandardCharsets.UTF_8)
        val netSecText = netSecFile.readText(StandardCharsets.UTF_8)
        assertTrue("AndroidManifest must declare networkSecurityConfig", manifestText.contains("@xml/network_security_config"))
        assertTrue("network_security_config must permit controlled cleartext", netSecText.contains("""cleartextTrafficPermitted="true""""))

        // 2. Plaintext HTTP IP pinning: domain "rebind-lan.invalid" does NOT exist in OS DNS;
        // DnsResolver returns 127.0.0.1 ONCE and fails on any 2nd lookup -> proves zero DNS re-resolution!
        val seenHostHeader = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/ask") { ex ->
            seenHostHeader.set(ex.requestHeaders.getFirst("Host"))
            val body = """{"schema":1,"text":"Pinned HTTP OK","actions":[]}""".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val port = server.address.port
            val dnsLookups = AtomicInteger(0)
            val rebindingDns = DnsResolver { host ->
                val n = dnsLookups.incrementAndGet()
                assertEquals("rebind-lan.invalid", host)
                if (n == 1) {
                    listOf(InetAddress.getByName("127.0.0.1"))
                } else {
                    // Simulate DNS rebinding to a public/forbidden IP on any second lookup
                    listOf(InetAddress.getByName("198.51.100.8"))
                }
            }
            val policy = BackendUrlPolicy(rebindingDns)
            val cfg = BackendConfig(
                id = "pinned-http",
                type = BackendType.WEBHOOK,
                displayName = "Pinned HTTP",
                baseUrl = "http://rebind-lan.invalid:$port",
                allowPlaintextLan = true,
            )
            val backend = WebhookBackend(cfg, InMemorySecretStore(), urlPolicy = policy, retryDelayMs = 0L)
            val events = backend.ask(CopilotRequest("req-pin", "ping")).toList()
            assertTrue("Expected pinned HTTP request to succeed: $events", events.any { it is CopilotEvent.Completed })
            assertEquals("DNS must be resolved strictly ONCE for plaintext HTTP", 1, dnsLookups.get())
            assertEquals("rebind-lan.invalid:$port", seenHostHeader.get())

            // 3. HTTPS connects via original domain URL (non-IP literal) so Android OkHttp/Conscrypt
            // preserves TLS SNI and system certificate/HostnameVerifier checks, while blocking 3xx & private/metadata IPs.
            val httpsPolicy = BackendUrlPolicy { host ->
                when (host) {
                    "api.copilot.example" -> listOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 51, 100, 34)))
                    "private-lan.example" -> listOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 20)))
                    "loopback-ssrf.example" -> listOf(InetAddress.getByName("127.0.0.1"))
                    "metadata.example" -> listOf(InetAddress.getByAddress(byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
                    else -> listOf(InetAddress.getByAddress(byteArrayOf(198.toByte(), 51, 100, 34)))
                }
            }
            val httpsVerdict = httpsPolicy.validate("https://api.copilot.example:8443/v1/chat/completions", allowPlaintextLan = false)
            assertTrue("Public HTTPS endpoint must be allowed", httpsVerdict is UrlPolicyResult.Allowed)
            val httpsEndpoint = (httpsVerdict as UrlPolicyResult.Allowed).endpoint
            assertEquals("https://api.copilot.example:8443/v1/chat/completions", httpsEndpoint.originalUrl.toString())

            val conn = CopilotHttpSupport.openSafeConnection(
                endpoint = httpsEndpoint,
                method = "POST",
                connectTimeoutMs = 5_000L,
                readTimeoutMs = 5_000L,
            ) as HttpsURLConnection
            assertEquals(
                "HTTPS connection URL must preserve original hostname (never an IP literal) for Android SNI",
                "api.copilot.example",
                conn.url.host,
            )
            assertNotEquals("HTTPS connection URL must NOT rewrite host to IP literal", "198.51.100.34", conn.url.host)
            assertEquals(8443, conn.url.port)
            assertFalse("HTTPS connection MUST disable automatic 3xx redirects", conn.instanceFollowRedirects)
            assertTrue("3xx redirect status must be recognized and blocked", httpsPolicy.isRedirectStatus(302))
            assertEquals(
                "HTTPS must keep default system HostnameVerifier for original domain verification",
                HttpsURLConnection.getDefaultHostnameVerifier(),
                conn.hostnameVerifier,
            )

            // Upfront SSRF checks: HTTPS must reject private LAN, loopback, and metadata addresses when allowPlaintextLan=false
            assertTrue(
                "HTTPS resolving to RFC1918 private IP must be rejected by default",
                httpsPolicy.validate("https://private-lan.example/v1", allowPlaintextLan = false) is UrlPolicyResult.Denied,
            )
            assertTrue(
                "HTTPS resolving to loopback IP must be rejected by default",
                httpsPolicy.validate("https://loopback-ssrf.example/v1", allowPlaintextLan = false) is UrlPolicyResult.Denied,
            )
            assertTrue(
                "HTTPS resolving to link-local metadata IP must ALWAYS be rejected",
                httpsPolicy.validate("https://metadata.example/latest", allowPlaintextLan = false) is UrlPolicyResult.Denied,
            )
            assertTrue(
                "HTTPS resolving to link-local metadata IP must remain rejected even with allowPlaintextLan=true",
                httpsPolicy.validate("https://metadata.example/latest", allowPlaintextLan = true) is UrlPolicyResult.Denied,
            )
        } finally {
            server.stop(0)
        }
    }

    // ---------- P1-3: FLAG_SECURE blocks BOTH screenshot AND window text even during 5-min session grant ----------

    @Test
    fun p1_3_flagSecureBlocksBothImageAndTextEvenDuringSessionGrant() = runBlocking {
        // 1. Unit-test CopilotCaptureMapper directly
        val blockedCapture = CopilotCaptureMapper.buildCapturedScreen(
            windowId = 77,
            packageName = "com.example.vault",
            appLabel = "Vault",
            compactText = "SECRET_ACCOUNT_BALANCE_12345",
            sanitizedTree = TreeSnapshotResponse(snapshotId = 1, timestampMs = 1L, totalNodes = 1, windows = emptyList()),
            candidateWindows = emptyList(),
            screenshotOutcome = ScreenshotOutcome.SensitiveBlocked(
                ruleId = "window.flag_secure",
                error = "window(77) capture blocked: SECURE_WINDOW (FLAG_SECURE)",
            ),
        )
        assertNull("FLAG_SECURE must drop window text", blockedCapture.sanitizedText)
        assertNull("FLAG_SECURE must drop tree", blockedCapture.tree)
        assertNull("FLAG_SECURE must drop image", blockedCapture.image)
        assertEquals("window.flag_secure", blockedCapture.blockedByRuleId)

        // 2. End-to-end through CopilotOrchestrator with active 5-minute session grant!
        val backendCalls = AtomicInteger(0)
        val mockBackend = object : CopilotBackend {
            override val descriptor = BackendDescriptor("b1", "Backend", true, true, false, false)
            override fun ask(request: CopilotRequest): Flow<CopilotEvent> = flow {
                backendCalls.incrementAndGet()
                emit(CopilotEvent.TextDelta("ok"))
                emit(CopilotEvent.Completed())
            }
            override suspend fun probe(): ProbeResult = ProbeResult(ok = true)
        }

        val flagSecureActive = AtomicBoolean(false)
        val orchestrator = CopilotOrchestrator(
            backendProvider = { mockBackend },
            screenProvider = object : CopilotScreenProvider {
                override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean): CapturedScreen {
                    return if (flagSecureActive.get()) {
                        CopilotCaptureMapper.buildCapturedScreen(
                            windowId = 10,
                            packageName = "com.example.bankviewer",
                            appLabel = "Viewer",
                            compactText = "CONFIDENTIAL_TEXT_MUST_NOT_SEND",
                            sanitizedTree = null,
                            candidateWindows = emptyList(),
                            screenshotOutcome = ScreenshotOutcome.SensitiveBlocked(
                                ruleId = "window.flag_secure",
                                error = "window(10) capture blocked: SECURE_WINDOW (FLAG_SECURE)",
                            ),
                        )
                    } else {
                        CapturedScreen(
                            windowId = 10,
                            packageName = "com.example.bankviewer",
                            appLabel = "Viewer",
                            sanitizedText = "Normal public page",
                        )
                    }
                }
                override suspend fun captureTreeSnapshot(windowId: Int?) =
                    TreeSnapshotResponse(snapshotId = 1, timestampMs = 1L, totalNodes = 0, windows = emptyList())
                override suspend fun getCurrentForegroundPackage() = "com.example.bankviewer"
            },
            guardChecker = allowAllGuard(),
            actionPerformer = object : CopilotActionPerformer {
                override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
            },
            confirmationHandler = object : CopilotConfirmationHandler {
                override suspend fun confirmSendPreview(preview: SendPreview) =
                    PreviewConfirmation.Approved(rememberForSession = true)
                override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
            },
        )

        // Turn 1: establishes 5-minute session exemption grant for com.example.bankviewer
        val first = orchestrator.ask(CopilotAskOptions(prompt = "Turn 1"))
        assertTrue(first.ok)
        assertEquals(1, backendCalls.get())

        // Turn 2: same package now has FLAG_SECURE -> MUST block even with active 5-min grant!
        flagSecureActive.set(true)
        val events = mutableListOf<CopilotSessionEvent>()
        val second = orchestrator.ask(CopilotAskOptions(prompt = "Turn 2")) { events.add(it) }
        assertFalse(second.ok)
        assertEquals(BackendError.SENSITIVE_SCREEN_DENIED, second.errorCode)
        assertEquals("FLAG_SECURE must prevent backend call even during 5-min exemption", 1, backendCalls.get())
        val blockedEv = events.filterIsInstance<CopilotSessionEvent.BlockedByGuard>().firstOrNull()
        assertNotNull("Expected BlockedByGuard event", blockedEv)
        assertEquals("window.flag_secure", blockedEv!!.ruleId)
    }

    @Test
    fun p1_3_mcpTextOnlyBackendAndExtractionPathsProbeFlagSecureAndAllowNonSensitiveErrors() = runBlocking {
        val nextWindowResult = AtomicReference<RawCaptureResult>(RawCaptureResult.Ok(fakeBitmap()))
        val lastEncodedBytes = AtomicReference<ByteArray?>(null)
        val observedModes = mutableListOf<String>()
        val displayCalls = AtomicInteger(0)

        val captureBackend = object : ScreenshotCaptureBackend {
            override suspend fun captureWindow(service: AccessibilityService?, windowId: Int): RawCaptureResult =
                nextWindowResult.get()

            override suspend fun captureDisplay(service: AccessibilityService?, displayId: Int): RawCaptureResult {
                displayCalls.incrementAndGet()
                return RawCaptureResult.Err(-99)
            }

            override fun encode(bitmap: Bitmap, format: String, quality: Int, maxWidth: Int?): Triple<ByteArray, String, Pair<Int, Int>> {
                val raw = byteArrayOf(0x11, 0x22, 0x33, 0x44)
                lastEncodedBytes.set(raw)
                return Triple(raw, "image/jpeg", 64 to 36)
            }
        }
        val screenshotCapture = ScreenshotCapture(sdkIntProvider = { 34 }, backend = captureBackend)

        // 1. Real MCP HTTP backend (supportsImage = false!)
        val mcpToolCalls = AtomicInteger(0)
        val mcpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        mcpServer.createContext("/mcp") { ex ->
            val raw = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            when {
                raw.contains("\"method\":\"initialize\"") -> {
                    val body = """{"jsonrpc":"2.0","id":"init","result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"test","version":"1.0"}}}"""
                        .toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                raw.contains("\"method\":\"notifications/initialized\"") -> {
                    ex.sendResponseHeaders(202, -1)
                    ex.close()
                }
                raw.contains("\"method\":\"tools/call\"") -> {
                    mcpToolCalls.incrementAndGet()
                    val body = """{"jsonrpc":"2.0","id":"1","result":{"content":[{"type":"text","text":"MCP text-only ok"}]}}"""
                        .toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                else -> {
                    ex.sendResponseHeaders(400, -1)
                    ex.close()
                }
            }
        }
        mcpServer.start()
        try {
            val port = mcpServer.address.port
            val mcpBackend = McpBridgeBackend(
                config = BackendConfig(
                    id = "mcp-text-only",
                    type = BackendType.MCP_HTTP,
                    displayName = "MCP Text Only",
                    baseUrl = "http://127.0.0.1:$port/mcp",
                    allowPlaintextLan = true,
                    supportsImage = false,
                ),
                secretStore = InMemorySecretStore(),
                urlPolicy = BackendUrlPolicy { listOf(InetAddress.getByName("127.0.0.1")) },
                retryDelayMs = 0L,
            )
            assertFalse("MCP backend must have supportsImage=false", mcpBackend.descriptor.supportsImage)

            val orchestrator = CopilotOrchestrator(
                backendProvider = { mcpBackend },
                screenProvider = object : CopilotScreenProvider {
                    override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean): CapturedScreen {
                        val capOutcome = CopilotCaptureMapper.captureOrProbe(
                            windowId = 42,
                            includeImage = includeImage,
                        ) { mode, winId ->
                            observedModes.add(mode)
                            screenshotCapture.captureInternal(
                                service = null,
                                mode = mode,
                                windowId = winId,
                                format = "jpeg",
                                quality = 50,
                                maxWidth = 64,
                            )
                        }
                        return CopilotCaptureMapper.buildCapturedScreen(
                            windowId = 42,
                            packageName = "com.example.reader",
                            appLabel = "Reader",
                            compactText = "WINDOW_TEXT_CONTENT",
                            sanitizedTree = null,
                            candidateWindows = emptyList(),
                            screenshotOutcome = capOutcome,
                            includeImage = includeImage,
                        )
                    }

                    override suspend fun captureTreeSnapshot(windowId: Int?) =
                        TreeSnapshotResponse(snapshotId = 1, timestampMs = 1L, totalNodes = 0, windows = emptyList())

                    override suspend fun getCurrentForegroundPackage() = "com.example.reader"
                },
                guardChecker = allowAllGuard(),
                actionPerformer = object : CopilotActionPerformer {
                    override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
                },
                confirmationHandler = object : CopilotConfirmationHandler {
                    override suspend fun confirmSendPreview(preview: SendPreview): PreviewConfirmation {
                        assertNull("Text-only MCP backend must never include image in preview", preview.imageSummary)
                        return PreviewConfirmation.Approved(rememberForSession = true)
                    }
                    override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                    override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                    override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
                },
            )

            // Turn 1: Normal window -> mode="window" probe runs, bytes zeroized & discarded, text-only MCP succeeds, 5-min grant recorded
            nextWindowResult.set(RawCaptureResult.Ok(fakeBitmap()))
            val turn1 = orchestrator.ask(CopilotAskOptions(prompt = "Turn 1", includeImage = true))
            assertTrue("Normal MCP ask must succeed: $turn1", turn1.ok)
            assertEquals(listOf("window"), observedModes)
            assertEquals(0, displayCalls.get())
            assertEquals(1, mcpToolCalls.get())
            assertTrue("Probe image bytes must be zeroized immediately for !includeImage", lastEncodedBytes.get()!!.all { it == 0.toByte() })

            // Turn 2: Same package now has FLAG_SECURE (code=6) DURING active 5-minute session grant -> MUST block entire ask!
            nextWindowResult.set(RawCaptureResult.Err(ScreenshotCapture.ERROR_SECURE_WINDOW))
            val blockedEvents = mutableListOf<CopilotSessionEvent>()
            val turn2 = orchestrator.ask(CopilotAskOptions(prompt = "Turn 2", includeImage = true)) { blockedEvents.add(it) }
            assertFalse("MCP backend must block FLAG_SECURE even during 5-min session grant", turn2.ok)
            assertEquals(BackendError.SENSITIVE_SCREEN_DENIED, turn2.errorCode)
            assertEquals("FLAG_SECURE must prevent outbound MCP request", 1, mcpToolCalls.get())
            val blockedEv = blockedEvents.filterIsInstance<CopilotSessionEvent.BlockedByGuard>().firstOrNull()
            assertNotNull("Expected BlockedByGuard event for MCP FLAG_SECURE", blockedEv)
            assertEquals("window.flag_secure", blockedEv!!.ruleId)

            // Turn 3: PICO XR spatial panel returns non-sensitive INTERNAL_ERROR (code=1) -> MUST NOT false-block!
            nextWindowResult.set(RawCaptureResult.Err(1))
            val turn3 = orchestrator.ask(CopilotAskOptions(prompt = "Turn 3", includeImage = true))
            assertTrue("Non-sensitive INTERNAL_ERROR must not false-block text-only MCP ask: $turn3", turn3.ok)
            assertEquals(2, mcpToolCalls.get())
            assertEquals(0, displayCalls.get())
        } finally {
            mcpServer.stop(0)
        }

        // 2. Extraction path ("提取代码 / 链接"): FLAG_SECURE blocks completely; non-sensitive INTERNAL_ERROR still extracts
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val extractor = AsyncCopilotExtractor(scope, Dispatchers.Unconfined)

            // 2a. FLAG_SECURE -> GuardDenied("window.flag_secure"), extractItems & onResult never invoked
            nextWindowResult.set(RawCaptureResult.Err(ScreenshotCapture.ERROR_SECURE_WINDOW))
            val extractCalledOnSecure = AtomicBoolean(false)
            val deniedRule = AtomicReference<String?>(null)
            val resultOnSecure = AtomicBoolean(false)
            extractor.start(
                onLoading = { },
                collectWork = {
                    CopilotCaptureMapper.extractWithProtectedWindowProbe(
                        windowId = 42,
                        guardVerdict = GuardVerdict.Allow,
                        runWindowProbe = { winId ->
                            screenshotCapture.captureInternal(service = null, mode = "window", windowId = winId)
                        },
                        extractItems = {
                            extractCalledOnSecure.set(true)
                            listOf(ExtractedItem(ExtractedItemKind.URL, "https://secret.example"))
                        },
                    )
                },
                onGuardDenied = { rule, _ -> deniedRule.set(rule) },
                onResult = { resultOnSecure.set(true) },
                onError = { throw it },
            ).join()
            assertEquals("window.flag_secure", deniedRule.get())
            assertFalse("FLAG_SECURE must prevent tree extraction", extractCalledOnSecure.get())
            assertFalse("FLAG_SECURE must never deliver extracted items", resultOnSecure.get())

            // 2b. Non-sensitive INTERNAL_ERROR (code=1) -> extraction succeeds normally
            nextWindowResult.set(RawCaptureResult.Err(1))
            val extractedOnInternalErr = AtomicReference<List<ExtractedItem>?>(null)
            extractor.start(
                onLoading = { },
                collectWork = {
                    CopilotCaptureMapper.extractWithProtectedWindowProbe(
                        windowId = 42,
                        guardVerdict = GuardVerdict.Allow,
                        runWindowProbe = { winId ->
                            screenshotCapture.captureInternal(service = null, mode = "window", windowId = winId)
                        },
                        extractItems = {
                            listOf(ExtractedItem(ExtractedItemKind.URL, "https://public.example/docs", host = "public.example"))
                        },
                    )
                },
                onGuardDenied = { r, _ -> throw AssertionError("Must not deny on INTERNAL_ERROR: $r") },
                onResult = { extractedOnInternalErr.set(it) },
                onError = { throw it },
            ).join()
            assertEquals(1, extractedOnInternalErr.get()?.size)
            assertEquals("https://public.example/docs", extractedOnInternalErr.get()!![0].text)
        } finally {
            scope.cancel()
        }
    }

    // ---------- P1-4: Off-main-thread extraction & cancellation ----------

    @Test
    fun p1_4_asyncCopilotExtractorRunsOnWorkerThreadAndCancelsCleanly() = runBlocking {
        val workerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "picocu-extract-worker") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val extractor = AsyncCopilotExtractor(scope, workerExecutor.asCoroutineDispatcher())
            val callerThread = Thread.currentThread().name
            val workThreadName = AtomicReference<String?>()
            val loadingShown = AtomicBoolean(false)
            val resultLatch = CountDownLatch(1)
            val deliveredItems = AtomicReference<List<ExtractedItem>?>(null)

            extractor.start(
                onLoading = { loadingShown.set(true) },
                collectWork = {
                    workThreadName.set(Thread.currentThread().name)
                    CopilotExtractOutcome.Extracted(
                        listOf(ExtractedItem(ExtractedItemKind.URL, "https://example.com", host = "example.com")),
                    )
                },
                onGuardDenied = { _, _ -> },
                onResult = { items ->
                    deliveredItems.set(items)
                    resultLatch.countDown()
                },
                onError = { },
            )
            assertTrue("Loading indicator must fire immediately", loadingShown.get())
            assertTrue("Extraction must finish promptly", resultLatch.await(3, TimeUnit.SECONDS))
            assertTrue(
                "Expected worker thread name to start with 'picocu-extract-worker', got '${workThreadName.get()}'",
                workThreadName.get()?.startsWith("picocu-extract-worker") == true,
            )
            assertNotEquals("Extraction MUST NOT run on caller/main thread", callerThread, workThreadName.get())
            assertEquals(1, deliveredItems.get()?.size)

            // Cancellation path: cancel while background extraction is running -> result callback suppressed
            val started = CountDownLatch(1)
            val staleResultFired = AtomicBoolean(false)
            val cancelJob = extractor.start(
                onLoading = { },
                collectWork = {
                    started.countDown()
                    delay(5_000L)
                    CopilotExtractOutcome.Extracted(emptyList())
                },
                onGuardDenied = { _, _ -> staleResultFired.set(true) },
                onResult = { staleResultFired.set(true) },
                onError = { staleResultFired.set(true) },
            )
            assertTrue(started.await(2, TimeUnit.SECONDS))
            extractor.cancel()
            cancelJob.join()
            assertTrue(cancelJob.isCancelled)
            assertFalse("Cancelled extraction must never deliver stale UI callbacks", staleResultFired.get())

            // Synchronous immediate completion on Dispatchers.Unconfined must have zero lateinit/activeJob race
            val unconfinedExtractor = AsyncCopilotExtractor(scope, Dispatchers.Unconfined)
            val syncItems = AtomicReference<List<ExtractedItem>?>(null)
            val syncJob = unconfinedExtractor.start(
                onLoading = { },
                collectWork = {
                    CopilotExtractOutcome.Extracted(
                        listOf(ExtractedItem(ExtractedItemKind.CODE, "val x = 1")),
                    )
                },
                onGuardDenied = { r, _ -> throw AssertionError("Unexpected deny: $r") },
                onResult = { syncItems.set(it) },
                onError = { throw it },
            )
            syncJob.join()
            assertEquals(1, syncItems.get()?.size)
        } finally {
            scope.cancel()
            workerExecutor.shutdownNow()
        }
    }

    // ---------- P2 Security & Privacy ----------

    @Test
    fun p2_switchingEndpointClearsOldSecretAndKeystoreFailuresFailClosed() = runBlocking {
        val prefs = InMemorySafetyStore()
        val secrets = InMemorySecretStore()
        val policy = BackendUrlPolicy { host ->
            if (host == "127.0.0.1") {
                listOf(InetAddress.getByName("127.0.0.1"))
            } else {
                listOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            }
        }
        val repo = CopilotConfigRepository(prefsStore = prefs, secretStore = secrets, urlPolicy = policy)

        // 1. Save initial OpenAI endpoint with secret
        val s1 = repo.saveBackend(
            type = BackendType.OPENAI_COMPATIBLE,
            baseUrl = "https://host-a.example/v1",
            modelOrToolName = "gpt-4o-mini",
            allowPlaintextLan = false,
            secretPlaintext = "sk-host-a-secret",
        ) as CopilotConfigRepository.SaveResult.Saved
        assertTrue(s1.secretUpdated)
        assertFalse(s1.secretCleared)
        assertTrue(repo.hasStoredSecret())

        // 2. Update ONLY model on SAME endpoint with blank secret -> preserves existing secret
        val s2 = repo.saveBackend(
            type = BackendType.OPENAI_COMPATIBLE,
            baseUrl = "https://host-a.example/v1/",
            modelOrToolName = "gpt-4o",
            allowPlaintextLan = false,
            secretPlaintext = null,
        ) as CopilotConfigRepository.SaveResult.Saved
        assertFalse(s2.secretUpdated)
        assertFalse(s2.secretCleared)
        assertEquals(CopilotConfigRepository.PRIMARY_SECRET_REF, s2.config.secretRef)
        assertEquals("sk-host-a-secret", secrets.get(CopilotConfigRepository.PRIMARY_SECRET_REF))

        // 3. Switch to DIFFERENT host with blank secret -> MUST clear old secret and NOT reuse it!
        val s3 = repo.saveBackend(
            type = BackendType.OPENAI_COMPATIBLE,
            baseUrl = "https://host-b.example/v1",
            modelOrToolName = "gpt-4o",
            allowPlaintextLan = false,
            secretPlaintext = "",
        ) as CopilotConfigRepository.SaveResult.Saved
        assertTrue("Switching endpoint with blank secret must mark secretCleared", s3.secretCleared)
        assertNull("New endpoint must not inherit old secretRef", s3.config.secretRef)
        assertFalse("Old secret must be purged from SecretStore", secrets.contains(CopilotConfigRepository.PRIMARY_SECRET_REF))

        // 4. Keystore write failure returns SaveResult.Invalid cleanly without crashing
        val brokenWriteStore = object : SecretStore {
            override fun put(secretRef: String, secret: CharArray) {
                throw IllegalStateException("Simulated AndroidKeyStore failure")
            }
            override fun get(secretRef: String): String? = throw IllegalStateException("Keystore unreadable")
            override fun remove(secretRef: String) = Unit
            override fun contains(secretRef: String): Boolean = false
            override fun listRefs(): Set<String> = emptySet()
        }
        val brokenRepo = CopilotConfigRepository(prefsStore = InMemorySafetyStore(), secretStore = brokenWriteStore, urlPolicy = policy)
        val writeRes = brokenRepo.saveBackend(
            type = BackendType.WEBHOOK,
            baseUrl = "https://host-a.example",
            modelOrToolName = null,
            allowPlaintextLan = false,
            secretPlaintext = "my-secret",
        )
        assertTrue("Keystore write failure must fail safely as Invalid", writeRes is CopilotConfigRepository.SaveResult.Invalid)

        // 5. Keystore read failure (null OR exception) when secretRef is configured MUST fail-closed on ALL 3 backends!
        val httpHits = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            httpHits.incrementAndGet()
            ex.sendResponseHeaders(200, -1)
            ex.close()
        }
        server.start()
        try {
            val port = server.address.port
            val emptyStore = InMemorySecretStore() // secretRef exists in config, missing in store -> simulates decrypt failure!
            val configs = listOf(
                BackendConfig("o", BackendType.OPENAI_COMPATIBLE, "O", "http://127.0.0.1:$port/v1", model = "m", secretRef = "missing_ref", allowPlaintextLan = true),
                BackendConfig("w", BackendType.WEBHOOK, "W", "http://127.0.0.1:$port", secretRef = "missing_ref", allowPlaintextLan = true),
                BackendConfig("m", BackendType.MCP_HTTP, "M", "http://127.0.0.1:$port/mcp", secretRef = "missing_ref", allowPlaintextLan = true),
            )
            for (store in listOf(emptyStore, brokenWriteStore)) {
                for (cfg in configs) {
                    val b = dev.lethewind.picocu.copilot.CopilotBackendFactory.create(cfg, store, policy, retryDelayMs = 0L)
                    val probe = b.probe()
                    assertFalse("probe() must fail closed for ${cfg.type}", probe.ok)
                    assertEquals(BackendError.AUTH_ERROR, probe.errorCode)

                    val evs = b.ask(CopilotRequest("req-fail-closed", "hi")).toList()
                    val failed = evs.filterIsInstance<CopilotEvent.Failed>().firstOrNull()
                    assertNotNull("ask() must emit Failed for ${cfg.type}", failed)
                    assertEquals(BackendError.AUTH_ERROR, failed!!.code)
                }
            }
            assertEquals("Fail-closed secret errors must send ZERO outbound HTTP requests", 0, httpHits.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun p2_displayFallbackPreviewExplicitWarningAndTruncatedWindowConservativeGuard() = runBlocking {
        // 1. Display fallback preview warning & bypass prohibition
        val fallbackCap = CopilotCaptureMapper.buildCapturedScreen(
            windowId = 15,
            packageName = "com.example.app",
            appLabel = "App",
            compactText = "Window text",
            sanitizedTree = null,
            candidateWindows = emptyList(),
            screenshotOutcome = ScreenshotOutcome.Success(
                ScreenshotResultPayload(
                    bytes = byteArrayOf(1, 2, 3),
                    contentType = "image/jpeg",
                    width = 1280,
                    height = 720,
                    modeUsed = "display",
                    windowId = null,
                    displayId = 0,
                    durationMs = 12L,
                    fallbackNote = "window(15) capture failed: INVALID_WINDOW (code=5)",
                ),
            ),
        )
        assertTrue(fallbackCap.screenshotFallbackToDisplay)
        val preview = SendPreview(
            windowId = 15,
            packageName = "com.example.app",
            appLabel = "App",
            backendId = "b1",
            backendDisplayName = "Backend",
            sanitizedText = "Window text",
            imageSummary = fallbackCap.image?.summary(),
            prompt = "解释",
            screenshotFallbackToDisplay = true,
        )
        val formatted = CopilotPreviewFormatter.formatPreviewInfo(preview)
        assertTrue(
            "Preview must explicitly warn about full-display fallback: $formatted",
            formatted.contains("已回退整屏截图（含周边窗口）"),
        )

        // Even with an active 5-min session grant, display fallback MUST force preview confirmation!
        val confirmCount = AtomicInteger(0)
        val fallbackMode = AtomicBoolean(false)
        val backend = object : CopilotBackend {
            override val descriptor = BackendDescriptor("b1", "Backend", true, true, false, false)
            override fun ask(request: CopilotRequest): Flow<CopilotEvent> = flow {
                emit(CopilotEvent.TextDelta("ok"))
                emit(CopilotEvent.Completed())
            }
            override suspend fun probe() = ProbeResult(ok = true)
        }
        val orch = CopilotOrchestrator(
            backendProvider = { backend },
            screenProvider = object : CopilotScreenProvider {
                override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean) =
                    CapturedScreen(
                        windowId = 15,
                        packageName = "com.example.app",
                        appLabel = "App",
                        sanitizedText = "hi",
                        screenshotFallbackToDisplay = fallbackMode.get(),
                    )
                override suspend fun captureTreeSnapshot(windowId: Int?) =
                    TreeSnapshotResponse(snapshotId = 1, timestampMs = 1L, totalNodes = 0, windows = emptyList())
                override suspend fun getCurrentForegroundPackage() = "com.example.app"
            },
            guardChecker = allowAllGuard(),
            actionPerformer = object : CopilotActionPerformer {
                override suspend fun execute(action: ProposedAction, snapshotId: Long) = ActionExecutionResult(true)
            },
            confirmationHandler = object : CopilotConfirmationHandler {
                override suspend fun confirmSendPreview(preview: SendPreview): PreviewConfirmation {
                    confirmCount.incrementAndGet()
                    return PreviewConfirmation.Approved(rememberForSession = true)
                }
                override suspend fun confirmActionPlan(plan: ActionPlanPreview) = PlanConfirmation.Rejected()
                override suspend fun confirmHighRiskStep(step: PlannedActionStep) = false
                override suspend fun confirmPackageSwitch(originalPkg: String, newPkg: String) = false
            },
        )
        orch.ask(CopilotAskOptions("t1"))
        assertEquals(1, confirmCount.get())
        fallbackMode.set(true)
        orch.ask(CopilotAskOptions("t2"))
        assertEquals("Display fallback must force preview confirmation despite 5-min grant", 2, confirmCount.get())

        // 2. SensitiveScreenGuard raised node/depth budgets & conservative handling on truncated window
        assertEquals(4000, WindowFactsCollector.MAX_NODES_PER_WINDOW)
        assertTrue("MAX_DEPTH must be >= 50", WindowFactsCollector.MAX_DEPTH >= 50)
        val guard = SensitiveScreenGuard()
        val truncatedNonEditable = WindowFacts(
            windowId = 99,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            packageName = "com.example.deepform",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 100, 100), editable = false, text = "Deep tree prefix")),
            truncated = true,
        )
        assertEquals(
            SensitiveScreenGuard.RULE_WINDOW_UNKNOWN,
            guard.classifyWindow(truncatedNonEditable, DeviceFacts()),
        )
        assertTrue(
            "Truncated window must fail-closed on screenshot even if no editable node was seen before truncation",
            guard.evaluate(
                GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 99),
                listOf(truncatedNonEditable),
                DeviceFacts(),
            ).isDenied,
        )
    }

    // ---------- P2 Stability, Overlays & Clipboard Outbox ----------

    @Test
    fun p2_streamThrottlerResizeClampFlagSecureAndClipboardOutboxCapAndInstanceId() = runBlocking {
        // 1. StreamTextThrottler coalesces rapid updates without dropping the tail
        val clock = AtomicLong(1_000L)
        val delivered = mutableListOf<Pair<String, String>>()
        val pendingTask = AtomicReference<Runnable?>(null)
        val throttler = StreamTextThrottler(
            minIntervalMs = 90L,
            nowMs = { clock.get() },
            scheduleDelayed = { _, r -> pendingTask.set(r) },
            cancelScheduled = { pendingTask.set(null) },
            deliver = { st, body, _ -> delivered.add(st to body) },
        )
        throttler.submit("流式回答中…", "A", immediate = false) // first chunk flushes immediately
        for (i in 1..10) {
            clock.addAndGet(5L)
            throttler.submit("流式回答中…", "A+$i", immediate = false)
        }
        assertEquals("Burst deltas within 90ms must coalesce into single initial flush", 1, delivered.size)
        assertNotNull("Trailing flush must be scheduled", pendingTask.get())

        clock.addAndGet(100L)
        pendingTask.getAndSet(null)!!.run()
        assertEquals(2, delivered.size)
        assertEquals("A+10", delivered.last().second)

        // Immediate terminal flush cancels pending delayed flush and delivers synchronously
        clock.addAndGet(10L)
        throttler.submit("流式回答中…", "A+11", immediate = false)
        assertNotNull(pendingTask.get())
        throttler.submit("回答完成", "FINAL", immediate = true)
        assertNull(pendingTask.get())
        assertEquals("FINAL", delivered.last().second)

        // 2. Floating ball resize reclamp prevents off-screen drift on resolution change
        val clamped = SpatialUiLogic.clampBallPositionOnResize(
            ballLeftX = 1850,
            ballTopY = 980,
            newScreenWidthPx = 800,
            newScreenHeightPx = 600,
            ballSizePx = 56,
            edgeMarginPx = 14,
            topMarginPx = 64,
            bottomMarginPx = 24,
        )
        assertTrue("Clamped X must be inside 800px screen", clamped.x in 14..(800 - 56 - 14))
        assertTrue("Clamped Y must be inside 600px screen", clamped.y in 64..(600 - 56 - 24))

        // 3. Copilot floating panel window flags MUST include FLAG_SECURE
        assertTrue(
            "Copilot floating cards must set FLAG_SECURE",
            (SafetyOverlayController.COPILOT_PANEL_WINDOW_FLAGS and WindowManager.LayoutParams.FLAG_SECURE) != 0,
        )

        // 3b. Verify Copilot uses its own isolated copilotTreeExtractor & copilotActionExecutor
        // so it NEVER overwrites remote-control's global refStore or clicks remote-control's @refs
        val serviceSource = locateProjectFile("app/src/main/java/dev/lethewind/picocu/PicoAccessibilityService.kt").readText(StandardCharsets.UTF_8)
        assertTrue(
            "PicoAccessibilityService must maintain an isolated copilotTreeExtractor",
            serviceSource.contains("val copilotTreeExtractor = UiTreeExtractor()"),
        )
        assertTrue(
            "PicoAccessibilityService must bind copilotActionExecutor to copilotTreeExtractor",
            serviceSource.contains("copilotActionExecutor = ActionExecutor(\n            treeExtractor = copilotTreeExtractor,"),
        )
        assertTrue(
            "ServiceCopilotActionPerformer must resolve guard metadata from copilotTreeExtractor",
            serviceSource.contains("resolveGuardRequestForAction(req, extractor = copilotTreeExtractor)"),
        )
        assertTrue(
            "ServiceCopilotActionPerformer must execute via copilotActionExecutor",
            serviceSource.contains("copilotActionExecutor.execute(this@PicoAccessibilityService, req)"),
        )
        assertFalse(
            "Copilot paths must never call global treeExtractor.dumpTree",
            serviceSource.contains("treeExtractor.dumpTree("),
        )
        val mainActivitySource = locateProjectFile("app/src/main/java/dev/lethewind/picocu/MainActivity.kt").readText(StandardCharsets.UTF_8)
        assertTrue("MainActivity must apply FLAG_SECURE on window", mainActivitySource.contains("WindowManager.LayoutParams.FLAG_SECURE"))
        assertTrue("MainActivity MCP hint must reference McpBridgeBackend.DEFAULT_TOOL_NAME", mainActivitySource.contains("McpBridgeBackend.DEFAULT_TOOL_NAME"))
        assertFalse("MainActivity must not contain stale ask_screen default tool hint", mainActivitySource.contains("ask_screen"))

        // 4. ClipboardOutbox instance_id restart recovery & independent 429 long-poll concurrency cap
        val outbox1 = ClipboardOutbox(maxConcurrentPolls = 2)
        val outbox2 = ClipboardOutbox(maxConcurrentPolls = 2)
        assertTrue(outbox1.instanceId.isNotBlank())
        assertNotEquals("Each service start must get a fresh instance_id", outbox1.instanceId, outbox2.instanceId)

        // Restart recovery: client had cursor after=50 from outbox1; outbox2 restarted with seq=1 -> returns seq=1!
        val q2 = outbox2.enqueue("mac-1", "code", "echo hi") as EnqueueResult.Queued
        assertEquals(1L, q2.item.seq)
        val pollAfterRestart = outbox2.poll(
            clientId = "mac-1",
            afterSeq = 50L,
            waitMs = 0L,
            clientInstanceId = outbox1.instanceId,
        )
        assertEquals(outbox2.instanceId, pollAfterRestart.instanceId)
        assertEquals("Restarted outbox must reset stale cursor when instance_id differs", 1, pollAfterRestart.items.size)
        assertEquals("echo hi", pollAfterRestart.items[0].text)

        // Independent long-poll concurrency limit (max=2 -> 3rd concurrent poller gets HTTP 429)
        val token = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        val stopMgr = EmergencyStopManager(lingerMs = 0L)
        val port = ServerSocket(0).use { it.localPort }
        val server = LocalHttpServer(
            port = port,
            allowLan = false,
            authValidator = { hdr -> hdr == "Bearer $token" },
            maxConcurrentConnections = 16,
        ) { req ->
            when {
                req.method == "GET" && req.path == "/v1/clipboard/outbox" ->
                    ClipboardOutboxRouteHandler.handlePoll(req, outbox1, stopMgr)
                req.method == "GET" && req.path == "/v1/health" ->
                    HttpResponse.json(200, """{"ok":true}""")
                else -> HttpResponse.json(404, """{"ok":false}""")
            }
        }
        server.start()
        try {
            val poll1 = async(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/v1/clipboard/outbox?after=0&waitMs=5000&clientId=c1", token)
            }
            val poll2 = async(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/v1/clipboard/outbox?after=0&waitMs=5000&clientId=c2", token)
            }
            delay(200)
            // 3rd concurrent long-poll MUST fail fast with HTTP 429
            val (code3, body3) = httpGet("http://127.0.0.1:$port/v1/clipboard/outbox?after=0&waitMs=5000&clientId=c3", token)
            assertEquals("3rd concurrent clipboard outbox poll must return HTTP 429", 429, code3)
            assertTrue(body3.contains("TOO_MANY_POLLERS"))

            // Meanwhile regular endpoints like /v1/health remain completely unaffected!
            val (healthCode, _) = httpGet("http://127.0.0.1:$port/v1/health", token)
            assertEquals(200, healthCode)

            // Wake poll1 & poll2 cleanly and verify instance_id in JSON response
            outbox1.enqueue("c1", "code", "x=1")
            outbox1.enqueue("c2", "code", "y=2")
            val (c1Code, c1Body) = poll1.await()
            val (c2Code, _) = poll2.await()
            assertEquals(200, c1Code)
            assertEquals(200, c2Code)
            assertTrue("Poll JSON must include snake_case instance_id", c1Body.contains("\"instance_id\":\"${outbox1.instanceId}\""))
            val decoded = json.decodeFromString<OutboxPollResponse>(c1Body)
            assertEquals(outbox1.instanceId, decoded.instanceId)
        } finally {
            server.stop()
        }
    }

    // ---------- P2 MCP Streamable HTTP: default tool name + initialize/Mcp-Session-Id + SSE ----------

    @Test
    fun p2_mcpBridgePerformsInitializeForwardsSessionIdAndParsesSse() = runBlocking {
        assertEquals("copilot_ask", McpBridgeBackend.DEFAULT_TOOL_NAME)

        val seenMethods = mutableListOf<String>()
        val seenSessionOnNotif = AtomicReference<String?>()
        val seenSessionOnCall = AtomicReference<String?>()
        val seenToolName = AtomicReference<String?>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp") { ex ->
            val raw = ex.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val sessHdr = ex.requestHeaders.getFirst("Mcp-Session-Id")
            when {
                raw.contains("\"method\":\"initialize\"") -> {
                    seenMethods.add("initialize")
                    val body = """{"jsonrpc":"2.0","id":"init","result":{"protocolVersion":"2024-11-05","capabilities":{},"serverInfo":{"name":"test-mcp","version":"1.0"}}}"""
                        .toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.responseHeaders.add("Mcp-Session-Id", "mcp-sess-abc-999")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
                raw.contains("\"method\":\"notifications/initialized\"") -> {
                    seenMethods.add("notifications/initialized")
                    seenSessionOnNotif.set(sessHdr)
                    ex.sendResponseHeaders(202, -1)
                    ex.close()
                }
                raw.contains("\"method\":\"tools/call\"") -> {
                    seenMethods.add("tools/call")
                    seenSessionOnCall.set(sessHdr)
                    if (raw.contains("\"name\":\"copilot_ask\"")) {
                        seenToolName.set("copilot_ask")
                    }
                    val sse = buildString {
                        append("event: message\n")
                        append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{\"delta\":\"SSE \"}}\n\n")
                        append("event: message\n")
                        append("data: {\"jsonrpc\":\"2.0\",\"id\":\"req-sse\",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"Stream OK!\"}],\"structuredContent\":{\"actions\":[{\"type\":\"back\",\"reason\":\"return\"}]}}}\n\n")
                    }.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
                    ex.sendResponseHeaders(200, sse.size.toLong())
                    ex.responseBody.use { it.write(sse) }
                }
                else -> {
                    ex.sendResponseHeaders(400, -1)
                    ex.close()
                }
            }
        }
        server.start()
        try {
            val port = server.address.port
            val secrets = InMemorySecretStore().apply { put("mcp_sec", "tok-123") }
            val cfg = BackendConfig(
                id = "mcp-sse",
                type = BackendType.MCP_HTTP,
                displayName = "MCP SSE",
                baseUrl = "http://127.0.0.1:$port/mcp",
                toolName = null, // verify default is copilot_ask!
                secretRef = "mcp_sec",
                allowPlaintextLan = true,
                supportsActions = true,
            )
            val backend = McpBridgeBackend(
                config = cfg,
                secretStore = secrets,
                urlPolicy = BackendUrlPolicy { listOf(InetAddress.getByName("127.0.0.1")) },
                retryDelayMs = 0L,
            )
            val events = backend.ask(
                CopilotRequest(
                    requestId = "req-sse",
                    prompt = "Summarize",
                    allowedActions = setOf(ProposedActionType.BACK),
                ),
            ).toList()

            assertEquals(listOf("initialize", "notifications/initialized", "tools/call"), seenMethods)
            assertEquals("mcp-sess-abc-999", seenSessionOnNotif.get())
            assertEquals("mcp-sess-abc-999", seenSessionOnCall.get())
            assertEquals("mcp-sess-abc-999", backend.currentSessionId())
            assertEquals("copilot_ask", seenToolName.get())

            val fullText = events.filterIsInstance<CopilotEvent.TextDelta>().joinToString("") { it.text }
            assertEquals("SSE Stream OK!", fullText)
            val actions = events.filterIsInstance<CopilotEvent.Actions>().flatMap { it.items }
            assertEquals(1, actions.size)
            assertEquals(ProposedActionType.BACK, actions[0].type)
            assertTrue(events.any { it is CopilotEvent.Completed })
        } finally {
            server.stop(0)
        }
    }

    // ---------- P2 Copilot @ref Store Isolation (picocu-v04-ref-commit) ----------

    @Test
    fun p2_copilotRefStoreIsIsolatedFromRemoteControlGlobalRefStore() {
        val remoteExtractor = UiTreeExtractor()
        val copilotExtractor = UiTreeExtractor()
        val dummyNode = fakeNodeInfo()

        fun sampleEntry(ref: String, snapshotId: Long, windowId: Int, pkg: String, text: String): RefEntry {
            val dto = UiNodeDto(
                ref = ref,
                windowId = windowId,
                packageName = pkg,
                className = "android.widget.Button",
                text = text,
                bounds = BoundsDto(0, 0, 100, 40),
                center = listOf(50, 20),
                clickable = true,
                editable = true,
            )
            return RefEntry(ref = ref, snapshotId = snapshotId, windowId = windowId, node = dummyNode, dto = dto)
        }

        fun commitSingle(extractor: UiTreeExtractor, snapshotId: Long, entry: RefEntry) {
            val resp = TreeSnapshotResponse(
                snapshotId = snapshotId,
                timestampMs = 1L,
                totalNodes = 1,
                windows = listOf(
                    WindowTreeDto(
                        window = WindowSnapshot(
                            id = entry.windowId,
                            title = entry.dto.text,
                            packageName = entry.dto.packageName,
                            type = AccessibilityWindowInfo.TYPE_APPLICATION,
                            typeName = "APPLICATION",
                            layer = 0,
                            displayId = 0,
                            active = true,
                            focused = true,
                            accessibilityFocused = false,
                            pictureInPicture = false,
                            hasRoot = true,
                            bounds = BoundsDto(0, 0, 1000, 1000),
                        ),
                        nodeCount = 1,
                        root = entry.dto,
                    ),
                ),
            )
            extractor.commitTree(
                captured = CapturedTree(resp, mapOf(entry.ref to entry)),
                snapshotId = snapshotId,
                refMap = emptyMap(),
            )
        }

        // 1. Remote-control commits @1 & @2 at snapshotId=1
        val remoteE1 = sampleEntry("@1", 1L, 10, "com.example.remote", "Remote Delete Button")
        val remoteE2 = sampleEntry("@2", 1L, 10, "com.example.remote", "Remote Only Input")
        remoteExtractor.commitTree(
            captured = CapturedTree(
                TreeSnapshotResponse(snapshotId = 1L, timestampMs = 1L, totalNodes = 0, windows = emptyList()),
                mapOf("@1" to remoteE1, "@2" to remoteE2),
            ),
            snapshotId = 1L,
            refMap = emptyMap(),
        )
        assertEquals(1L, remoteExtractor.lastSnapshotId)
        assertEquals("Remote Delete Button", remoteExtractor.peekRef("@1", 1L)?.dto?.text)

        // 2. Before Copilot commits, remote-control's @1 at snapshotId=1 MUST NOT resolve in copilotExtractor
        assertNull("Copilot store must never resolve remote-control @refs", copilotExtractor.peekRef("@1", 1L))
        assertTrue(
            "Copilot SetText must reject remote-only @ref instead of touching remote node",
            SetTextTargetResolver.resolve(
                query = NodeQuery(ref = "@1", snapshotId = 1L),
                resolveByRef = { ref, snap ->
                    when (val r = copilotExtractor.resolveRefDetailed(ref, snap)) {
                        is RefLookupResult.Found -> RefLookupResult.Found(r.entry.ref to r.entry.dto, r.snapshotId)
                        is RefLookupResult.NotFound -> RefLookupResult.NotFound(r.ref, r.currentSnapshotId)
                        is RefLookupResult.StaleSnapshot -> RefLookupResult.StaleSnapshot(r.ref, r.requestedSnapshotId, r.currentSnapshotId)
                        is RefLookupResult.NodeExpired -> RefLookupResult.NodeExpired(r.ref, r.currentSnapshotId)
                    }
                },
                findBySelector = { null },
                findFocusedInput = { null },
            ) is SetTextTargetResolution.Failed,
        )

        // 3. Copilot commits its own @1 at snapshotId=1 and then snapshotId=2 -> remoteExtractor stays untouched!
        commitSingle(copilotExtractor, 1L, sampleEntry("@1", 1L, 20, "com.example.copilot", "Copilot Page 1"))
        commitSingle(copilotExtractor, 2L, sampleEntry("@1", 2L, 20, "com.example.copilot", "Copilot Page 2"))

        assertEquals("Remote snapshotId must stay 1L after Copilot commits", 1L, remoteExtractor.lastSnapshotId)
        assertEquals("Remote @1 must stay intact", "Remote Delete Button", remoteExtractor.peekRef("@1", 1L)?.dto?.text)
        assertEquals("Remote @2 must stay intact", "Remote Only Input", remoteExtractor.peekRef("@2", 1L)?.dto?.text)

        assertEquals(2L, copilotExtractor.lastSnapshotId)
        assertEquals("Copilot Page 2", copilotExtractor.peekRef("@1", 2L)?.dto?.text)
        assertNull("Copilot must never see remote-only @2", copilotExtractor.peekRef("@2", 2L))

        // 4. Guard resolution bound to copilotExtractor resolves Copilot's window/package, NEVER remote's
        val guardRes = ActionGuardResolver.resolve(
            ActionRequest(type = "click_node", query = NodeQuery(ref = "@1", snapshotId = 2L)),
        ) { ref, snap ->
            copilotExtractor.peekRef(ref, snap)?.let { e ->
                ResolvedRefTarget(e.windowId, e.dto.packageName, e.dto.viewId, e.dto.contentDescription)
            }
        }
        assertTrue(guardRes is ActionGuardResolution.Valid)
        val req = (guardRes as ActionGuardResolution.Valid).guardRequest
        assertEquals(20, req.targetWindowId)
        assertEquals("com.example.copilot", req.targetPackage)
    }

    // ---------- Helpers ----------

    private fun fakeNodeInfo(): AccessibilityNodeInfo {
        val cls = Class.forName("sun.misc.Unsafe")
        val unsafe = cls.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return cls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, AccessibilityNodeInfo::class.java) as AccessibilityNodeInfo
    }

    private fun fakeBitmap(): Bitmap {
        val cls = Class.forName("sun.misc.Unsafe")
        val unsafe = cls.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return cls.getMethod("allocateInstance", Class::class.java).invoke(unsafe, Bitmap::class.java) as Bitmap
    }

    private fun allowAllGuard(): CopilotGuardChecker = object : CopilotGuardChecker {
        override fun checkScreenCapture(windowId: Int?, packageName: String?): GuardVerdict = GuardVerdict.Allow
        override fun checkAction(action: ProposedAction, targetNode: UiNodeDto?, packageName: String?): GuardVerdict =
            GuardVerdict.Allow
    }

    private fun httpGet(url: String, token: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 8_000
        conn.requestMethod = "GET"
        conn.setRequestProperty("Authorization", "Bearer $token")
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun locateProjectFile(relPath: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(4) {
            val cur = dir ?: return@repeat
            val cand = File(cur, relPath)
            if (cand.exists()) return cand
            dir = cur.parentFile
        }
        return File(relPath)
    }
}
