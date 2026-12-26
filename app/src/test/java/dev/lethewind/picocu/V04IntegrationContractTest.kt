package dev.lethewind.picocu

import com.sun.net.httpserver.HttpServer
import dev.lethewind.picocu.copilot.ActionExecutionResult
import dev.lethewind.picocu.copilot.ActionPlanPreview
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
import dev.lethewind.picocu.copilot.CopilotEvent
import dev.lethewind.picocu.copilot.CopilotGuardChecker
import dev.lethewind.picocu.copilot.CopilotOrchestrator
import dev.lethewind.picocu.copilot.CopilotRequest
import dev.lethewind.picocu.copilot.CopilotScreenProvider
import dev.lethewind.picocu.copilot.EnqueueResult
import dev.lethewind.picocu.copilot.ExecutionHaltReason
import dev.lethewind.picocu.copilot.InMemorySecretStore
import dev.lethewind.picocu.copilot.OutboxAckResponse
import dev.lethewind.picocu.copilot.OutboxDeliveryState
import dev.lethewind.picocu.copilot.OutboxPollResponse
import dev.lethewind.picocu.copilot.PlanConfirmation
import dev.lethewind.picocu.copilot.PlannedActionStep
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.ProbeResult
import dev.lethewind.picocu.copilot.ProposedAction
import dev.lethewind.picocu.copilot.SendPreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class V04IntegrationContractTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun copilotConfigRepositoryStoresOnlyMetadataInPrefsAndEncryptsSecretsInStore() = runBlocking {
        val prefs = InMemorySafetyStore()
        val secrets = InMemorySecretStore()
        val loopbackPolicy = BackendUrlPolicy { listOf(InetAddress.getByName("127.0.0.1")) }
        val repo = CopilotConfigRepository(prefsStore = prefs, secretStore = secrets, urlPolicy = loopbackPolicy)

        // Starts completely empty
        assertNull(repo.activeBackendConfig())
        assertNull(repo.createActiveBackend())
        assertFalse(repo.hasStoredSecret())

        // Plaintext HTTP rejected when allowPlaintextLan=false
        val denied = repo.saveBackend(
            type = BackendType.WEBHOOK,
            baseUrl = "http://127.0.0.1:18780",
            modelOrToolName = null,
            allowPlaintextLan = false,
            secretPlaintext = "super-secret-hmac-key",
        )
        assertTrue(denied is CopilotConfigRepository.SaveResult.Invalid)
        assertNull(repo.activeBackendConfig())

        // Start a tiny local HTTP server to verify probe() transmits zero screen content
        val probeCalled = AtomicBoolean(false)
        val probeServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        probeServer.createContext("/health") { exchange ->
            probeCalled.set(true)
            val body = """{"ok":true,"service":"test-webhook"}""".toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        probeServer.start()
        try {
            val port = probeServer.address.port
            val saved = repo.saveBackend(
                type = BackendType.WEBHOOK,
                baseUrl = "http://127.0.0.1:$port",
                modelOrToolName = null,
                allowPlaintextLan = true,
                secretPlaintext = "super-secret-hmac-key",
            )
            assertTrue(saved is CopilotConfigRepository.SaveResult.Saved)
            assertTrue(repo.hasStoredSecret())

            // Verify raw SharedPreferences JSON NEVER contains plaintext secret!
            val rawPrefsJson = prefs.getString(CopilotConfigRepository.KEY_USER_CONFIG_JSON).orEmpty()
            assertFalse("Plaintext secret must NEVER appear in SharedPreferences", rawPrefsJson.contains("super-secret-hmac-key"))
            assertTrue("Metadata must reference secretRef only", rawPrefsJson.contains(CopilotConfigRepository.PRIMARY_SECRET_REF))
            assertEquals("super-secret-hmac-key", secrets.get(CopilotConfigRepository.PRIMARY_SECRET_REF))

            // Probe succeeds cleanly
            val probeRes = repo.probeActiveBackend()
            assertTrue("Expected probe to succeed: $probeRes", probeRes.ok)
            assertTrue(probeCalled.get())

            // Clear removes both prefs metadata and Keystore secret
            repo.clearConfig()
            assertNull(repo.activeBackendConfig())
            assertFalse(repo.hasStoredSecret())
            assertNull(secrets.get(CopilotConfigRepository.PRIMARY_SECRET_REF))
        } finally {
            probeServer.stop(0)
        }
    }

    @Test
    fun clipboardOutboxRoutesEnforceAuthSecurityHeadersClientIsolationAndEmergencyStop423() = runBlocking {
        val token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val outbox = ClipboardOutbox()
        val stopMgr = EmergencyStopManager(lingerMs = 0L)
        val port = ServerSocket(0).use { it.localPort }

        val server = LocalHttpServer(
            port = port,
            allowLan = false,
            authValidator = { hdr -> hdr == "Bearer $token" },
            serviceVersion = "0.4.0",
        ) { req ->
            when {
                req.method == "GET" && req.path == "/v1/clipboard/outbox" ->
                    ClipboardOutboxRouteHandler.handlePoll(req, outbox, stopMgr)
                req.method == "POST" && req.path == "/v1/clipboard/ack" ->
                    ClipboardOutboxRouteHandler.handleAck(req, outbox, stopMgr)
                else -> HttpResponse.json(404, """{"ok":false,"error":"Not found"}""")
            }
        }
        server.start()
        try {
            // 1. Unauthenticated request rejected with 401
            val unauth = httpCall("GET", "http://127.0.0.1:$port/v1/clipboard/outbox?after=0&waitMs=0", token = null)
            assertEquals(401, unauth.first)

            // 2. Cross-origin browser request & DNS-rebinding Host rejected with 403 (using raw Socket so JVM HttpURLConnection does not strip restricted headers)
            val crossOrigin = rawHttpCall(
                port = port,
                requestLines = listOf(
                    "GET /v1/clipboard/outbox?after=0&waitMs=0 HTTP/1.1",
                    "Host: 127.0.0.1:$port",
                    "Authorization: Bearer $token",
                    "Origin: https://evil.example",
                    "Connection: close",
                ),
            )
            assertEquals(403, crossOrigin.first)
            assertTrue(crossOrigin.second.contains("FORBIDDEN_ORIGIN"))

            val badHost = rawHttpCall(
                port = port,
                requestLines = listOf(
                    "GET /v1/clipboard/outbox?after=0&waitMs=0 HTTP/1.1",
                    "Host: evil.example:$port",
                    "Authorization: Bearer $token",
                    "Connection: close",
                ),
            )
            assertEquals(403, badHost.first)
            assertTrue(badHost.second.contains("FORBIDDEN_HOST"))

            // 3. Enqueue for mac-a, verify mac-b is isolated, mac-a receives & acks
            val queued = outbox.enqueue(
                targetClientId = "mac-a",
                kind = "url",
                text = "https://example.com/docs/v04",
            ) as EnqueueResult.Queued
            assertEquals("example.com", queued.item.host)
            assertEquals(OutboxDeliveryState.QUEUED, outbox.getDeliveryState(queued.item.id))

            val pollB = httpCall("GET", "http://127.0.0.1:$port/v1/clipboard/outbox?after=0&waitMs=0&clientId=mac-b", token)
            assertEquals(200, pollB.first)
            val parsedB = json.decodeFromString<OutboxPollResponse>(pollB.second)
            assertTrue(parsedB.ok)
            assertTrue(parsedB.items.isEmpty())

            val pollA = httpCall("GET", "http://127.0.0.1:$port/v1/clipboard/outbox?after=0&waitMs=99999&clientId=mac-a", token)
            assertEquals(200, pollA.first)
            val parsedA = json.decodeFromString<OutboxPollResponse>(pollA.second)
            assertTrue(parsedA.ok)
            assertEquals(1, parsedA.items.size)
            assertEquals(queued.item.id, parsedA.items[0].id)
            assertEquals("url", parsedA.items[0].kind)
            assertEquals("example.com", parsedA.items[0].host)
            assertEquals(queued.item.seq, parsedA.next)

            val ackA = httpCall(
                "POST",
                "http://127.0.0.1:$port/v1/clipboard/ack",
                token = token,
                jsonBody = """{"ids":["${queued.item.id}"],"clientId":"mac-a"}""",
            )
            assertEquals(200, ackA.first)
            val parsedAck = json.decodeFromString<OutboxAckResponse>(ackA.second)
            assertTrue(parsedAck.ok)
            assertEquals(listOf(queued.item.id), parsedAck.ackedIds)
            assertEquals(0, parsedAck.remaining)
            assertEquals(OutboxDeliveryState.DELIVERED, outbox.getDeliveryState(queued.item.id))

            // 4. Mid-long-poll Emergency Stop immediately interrupts poll with HTTP 423!
            val t0 = System.currentTimeMillis()
            val longPollFuture = async(Dispatchers.IO) {
                httpCall("GET", "http://127.0.0.1:$port/v1/clipboard/outbox?after=1&waitMs=25000&clientId=mac-a", token)
            }
            delay(150)
            stopMgr.emergencyStop(StopReason.HARDWARE_KEY, "Test mid-poll emergency stop")
            val (stopStatus, stopBody) = longPollFuture.await()
            assertTrue("Emergency stop must wake long-poll promptly", System.currentTimeMillis() - t0 < 5_000)
            assertEquals(423, stopStatus)
            assertTrue(stopBody.contains("EMERGENCY_STOPPED"))

            // 5. Ack while emergency-stopped also returns 423
            val ackStopped = httpCall(
                "POST",
                "http://127.0.0.1:$port/v1/clipboard/ack",
                token = token,
                jsonBody = """{"ids":["any"],"clientId":"mac-a"}""",
            )
            assertEquals(423, ackStopped.first)
            assertTrue(ackStopped.second.contains("EMERGENCY_STOPPED"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun emergencyStopImmediatelyCancelsInFlightCopilotStream() = runBlocking {
        val streamStarted = CountDownLatch(1)
        val slowBackend = object : CopilotBackend {
            override val descriptor = BackendDescriptor("slow", "SlowMock", false, true, false, false)
            override fun ask(request: CopilotRequest): Flow<CopilotEvent> = flow {
                emit(CopilotEvent.TextDelta("chunk-1 "))
                streamStarted.countDown()
                delay(15_000)
                emit(CopilotEvent.TextDelta("should-never-arrive"))
                emit(CopilotEvent.Completed())
            }
            override suspend fun probe(): ProbeResult = ProbeResult(ok = true)
        }

        lateinit var orchestrator: CopilotOrchestrator
        val stopMgr = EmergencyStopManager(
            lingerMs = 0L,
            onCancelInFlight = { orchestrator.emergencyStop() },
        )
        orchestrator = CopilotOrchestrator(
            backendProvider = { slowBackend },
            screenProvider = object : CopilotScreenProvider {
                override suspend fun captureTargetScreen(preferredWindowId: Int?, includeImage: Boolean) =
                    CapturedScreen(windowId = 1, packageName = "com.example.reader", appLabel = "Reader", sanitizedText = "Hello")
                override suspend fun captureTreeSnapshot(windowId: Int?) =
                    TreeSnapshotResponse(snapshotId = 1, timestampMs = 1L, totalNodes = 0, windows = emptyList())
                override suspend fun getCurrentForegroundPackage() = "com.example.reader"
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

        val askJob = async(Dispatchers.Default) {
            orchestrator.ask(CopilotAskOptions(prompt = "Explain", includeImage = false))
        }
        assertTrue("Stream should start promptly", streamStarted.await(3, TimeUnit.SECONDS))

        val t0 = System.currentTimeMillis()
        stopMgr.emergencyStop(StopReason.OVERLAY_BUTTON, "User tapped stop")
        val summary = askJob.await()
        assertTrue("Copilot stream must abort promptly on emergency stop", System.currentTimeMillis() - t0 < 3_000)
        assertFalse(summary.ok)
        assertEquals(ExecutionHaltReason.EMERGENCY_STOPPED, summary.haltReason)
        assertEquals(BackendError.CANCELLED, summary.errorCode)
        assertFalse(summary.fullAnswer.contains("should-never-arrive"))
    }

    @Test
    fun skydiveCrossSideJsonContractMatchesPythonCliAndMcpExpectations() = runBlocking {
        // 1. POST /v1/run_steps accepts both canonical `action` + `observe` + `sinceSnapshot` AND `op` / `axVerified` aliases
        val reqFromPython = """
            {
              "steps": [
                {"action": "click", "query": {"text": "OK"}},
                {"op": "scroll", "viewId": "list", "direction": "down"}
              ],
              "stopOnError": true,
              "observe": true,
              "sinceSnapshot": 12
            }
        """.trimIndent()
        val decodedReq = json.decodeFromString<RunStepsRequest>(reqFromPython)
        assertTrue(decodedReq.effectiveObserve)
        assertEquals(12L, decodedReq.sinceSnapshot)

        val stop = EmergencyStopManager(lingerMs = 0)
        var observeSeen = false
        val host = object : StepBatchExecutor.Host {
            override fun windows() = listOf(WindowFacts(windowId = 1, packageName = "com.example", bounds = BoundsDto(0, 0, 1000, 1000)))
            override fun device() = DeviceFacts()
            override fun resolveGuard(request: ActionRequest) = ActionGuardResolver.resolve(request) { _, _ -> null }
            override suspend fun perform(request: ActionRequest, observe: Boolean): ActionResponse {
                observeSeen = observeSeen || observe
                return ActionResponse(ok = true, action = request.type, axVerified = observe, axEvidence = "verified")
            }
            override suspend fun isPresent(query: NodeQuery) = true
            override suspend fun observeTree(sinceSnapshot: Long): JsonElement =
                json.parseToJsonElement("""{"ok":true,"snapshotId":13,"baseSnapshotId":12,"diffMode":"delta","unchanged":false,"added":[],"removed":[],"changed":[]}""")
        }
        val executor = StepBatchExecutor(ActionGate(stop, SensitiveScreenGuard()), stop, host, settleMs = 0)
        val (status, resp) = executor.run(decodedReq, "LAN")
        assertEquals(200, status)
        assertTrue(observeSeen)

        val respJsonObj = json.parseToJsonElement(json.encodeToString(resp)).jsonObject
        assertTrue(respJsonObj["ok"]!!.jsonPrimitive.boolean)
        assertEquals(2, respJsonObj["totalSteps"]!!.jsonPrimitive.int)
        assertEquals(2, respJsonObj["completedSteps"]!!.jsonPrimitive.int)
        assertEquals(true, respJsonObj["results"]!!.jsonArray[0].jsonObject["axVerified"]!!.jsonPrimitive.boolean)
        assertEquals(13L, respJsonObj["tree"]!!.jsonObject["snapshotId"]!!.jsonPrimitive.long)

        // 2. Legacy `axVerified: true` alias in RunStepsRequest also sets effectiveObserve=true
        val aliasReq = json.decodeFromString<RunStepsRequest>("""{"steps":[{"action":"wait","durationMs":1}],"axVerified":true}""")
        assertTrue(aliasReq.effectiveObserve)

        // 3. Conflicting `action` and `op` rejected cleanly with 400 INVALID_STEP
        val conflict = StepBatchCompiler.compile(
            json.decodeFromString<RunStepsRequest>("""{"steps":[{"action":"click","op":"scroll","query":{"text":"A"}}]}"""),
        )
        assertTrue(conflict is StepBatchCompiler.Result.Rejected)

        // 4. TreeDiffResponse JSON contract fields expected by Python client/MCP
        val diffResp = TreeDiffResponse(
            snapshotId = 43L,
            baseSnapshotId = 42L,
            timestampMs = 1760000000000L,
            totalNodes = 5,
            diffMode = TreeDiffEngine.MODE_DELTA,
            unchanged = false,
            added = emptyList(),
            removed = listOf("@9"),
            changed = emptyList(),
        )
        val diffObj = json.parseToJsonElement(json.encodeToString(diffResp)).jsonObject
        assertEquals("delta", diffObj["diffMode"]!!.jsonPrimitive.content)
        assertEquals(false, diffObj["unchanged"]!!.jsonPrimitive.boolean)
        assertEquals(43L, diffObj["snapshotId"]!!.jsonPrimitive.long)
        assertEquals("@9", diffObj["removed"]!!.jsonArray[0].jsonPrimitive.content)

        // 5. ScreenshotUnchangedResponse JSON contract fields expected by Python client/MCP
        val unchangedJson = json.parseToJsonElement(
            json.encodeToString(ScreenshotUnchangedResponse(width = 1280, height = 720)),
        ).jsonObject
        assertEquals(true, unchangedJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals(true, unchangedJson["unchanged"]!!.jsonPrimitive.boolean)
        assertEquals("unchanged", unchangedJson["diffMode"]!!.jsonPrimitive.content)
        assertEquals(1280, unchangedJson["width"]!!.jsonPrimitive.int)
        assertEquals(720, unchangedJson["height"]!!.jsonPrimitive.int)
        assertEquals("none", unchangedJson["format"]!!.jsonPrimitive.content)
    }

    private fun httpCall(
        method: String,
        urlStr: String,
        token: String?,
        jsonBody: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Pair<Int, String> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 10_000
            if (token != null) {
                setRequestProperty("Authorization", "Bearer $token")
            }
            for ((k, v) in extraHeaders) {
                setRequestProperty(k, v)
            }
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                OutputStreamWriter(outputStream, StandardCharsets.UTF_8).use { it.write(jsonBody) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
        conn.disconnect()
        return code to body
    }

    private fun rawHttpCall(port: Int, requestLines: List<String>): Pair<Int, String> {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 5_000
            val out = sock.getOutputStream()
            val rawReq = requestLines.joinToString("\r\n") + "\r\n\r\n"
            out.write(rawReq.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            val responseText = sock.getInputStream().bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val statusLine = responseText.lineSequence().firstOrNull().orEmpty()
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
            return statusCode to responseText
        }
    }
}
