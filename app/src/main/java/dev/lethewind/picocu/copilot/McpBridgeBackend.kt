package dev.lethewind.picocu.copilot

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * MCP Streamable HTTP client backend (`BackendType.MCP_HTTP`).
 *
 * Protocol support:
 * - Performs MCP `initialize` handshake (capturing & forwarding `Mcp-Session-Id` header and sending
 *   `notifications/initialized`), with automatic session re-initialization if a server expires a session,
 *   and graceful fallback for simple stateless JSON-RPC endpoints that return `-32601` / 404 / 405 on `initialize`.
 * - Parses both `application/json` and `text/event-stream` (SSE) Streamable HTTP responses.
 * - Security rule (§5.5): invokes ONLY the user-configured [BackendConfig.toolName]
 *   (default `copilot_ask`) via JSON-RPC 2.0 `tools/call`; NEVER enumerates or auto-invokes
 *   arbitrary tools advertised by the remote MCP server.
 */
class McpBridgeBackend(
    private val config: BackendConfig,
    private val secretStore: SecretStore,
    private val urlPolicy: BackendUrlPolicy = BackendUrlPolicy(),
    private val retryDelayMs: Long = CopilotHttpSupport.DEFAULT_RETRY_DELAY_MS,
) : CopilotBackend {

    override val descriptor: BackendDescriptor = config.toDescriptor()

    private val configuredToolName: String
        get() = config.toolName?.trim()?.ifEmpty { null } ?: DEFAULT_TOOL_NAME

    @Volatile
    private var mcpSessionId: String? = null

    @Volatile
    private var initializeAttempted: Boolean = false

    internal fun currentSessionId(): String? = mcpSessionId

    private sealed interface InitOutcome {
        data object Ready : InitOutcome
        data class Failed(val code: BackendError, val message: String, val retryable: Boolean = false) : InitOutcome
    }

    override fun ask(request: CopilotRequest): Flow<CopilotEvent> = flow {
        val endpoint = when (val verdict = urlPolicy.validate(config.baseUrl, allowPlaintextLan = config.allowPlaintextLan)) {
            is UrlPolicyResult.Allowed -> verdict.endpoint
            is UrlPolicyResult.Denied -> {
                emit(CopilotEvent.Failed(verdict.code, verdict.reason, retryable = false))
                return@flow
            }
        }

        val secret = when (val secRes = CopilotHttpSupport.resolveSecretStrict(config, secretStore)) {
            is SecretResolution.NotConfigured -> null
            is SecretResolution.Resolved -> secRes.secret
            is SecretResolution.Failed -> {
                emit(CopilotEvent.Failed(BackendError.AUTH_ERROR, secRes.reason, retryable = false))
                return@flow
            }
        }

        val baseHeaders = buildMap {
            put("Content-Type", "application/json; charset=utf-8")
            put("Accept", "application/json, text/event-stream")
            if (!secret.isNullOrBlank()) {
                put("Authorization", "Bearer $secret")
            }
        }

        // Perform MCP Streamable HTTP initialize handshake once per session
        if (!initializeAttempted) {
            when (val initRes = performInitializeHandshake(endpoint, baseHeaders)) {
                is InitOutcome.Ready -> Unit
                is InitOutcome.Failed -> {
                    emit(CopilotEvent.Failed(initRes.code, initRes.message, retryable = initRes.retryable))
                    return@flow
                }
            }
        }

        val rpcPayload = buildToolCallPayload(request).toByteArray(StandardCharsets.UTF_8)
        var emittedAnyContent = false
        var reinitializedSession = false
        var attempt = 0
        while (attempt <= CopilotHttpSupport.MAX_RETRIES) {
            currentCoroutineContext().ensureActive()
            val reqHeaders = buildMap {
                putAll(baseHeaders)
                mcpSessionId?.let { put(HEADER_MCP_SESSION_ID, it) }
            }
            val conn = CopilotHttpSupport.openSafeConnection(
                endpoint = endpoint,
                method = "POST",
                connectTimeoutMs = config.connectTimeoutMs,
                readTimeoutMs = config.totalTimeoutMs,
                headers = reqHeaders,
            )

            var shouldRetry = false
            try {
                CopilotHttpSupport.withCancellableConnection(conn) { activeConn ->
                    activeConn.doOutput = true
                    activeConn.setFixedLengthStreamingMode(rpcPayload.size)
                    activeConn.outputStream.use { os ->
                        os.write(rpcPayload)
                        os.flush()
                    }

                    val status = activeConn.responseCode
                    if (urlPolicy.isRedirectStatus(status)) {
                        emit(CopilotEvent.Failed(BackendError.REDIRECT_BLOCKED, "Redirect HTTP $status blocked", retryable = false))
                        return@withCancellableConnection
                    }

                    // Capture refreshed Mcp-Session-Id if server sends one
                    extractSessionIdHeader(activeConn)?.let { mcpSessionId = it }

                    // Handle expired MCP session (HTTP 404 when we had an active Mcp-Session-Id)
                    if (status == 404 && mcpSessionId != null && !reinitializedSession && !emittedAnyContent) {
                        runCatching { activeConn.errorStream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
                        mcpSessionId = null
                        initializeAttempted = false
                        reinitializedSession = true
                        when (val reinit = performInitializeHandshake(endpoint, baseHeaders)) {
                            is InitOutcome.Ready -> {
                                shouldRetry = true
                                return@withCancellableConnection
                            }
                            is InitOutcome.Failed -> {
                                emit(CopilotEvent.Failed(reinit.code, reinit.message, retryable = reinit.retryable))
                                return@withCancellableConnection
                            }
                        }
                    }

                    if (status !in 200..299) {
                        runCatching { activeConn.errorStream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
                        if (!emittedAnyContent && CopilotHttpSupport.isRetryableStatus(status) && attempt < CopilotHttpSupport.MAX_RETRIES) {
                            shouldRetry = true
                            return@withCancellableConnection
                        }
                        val (errCode, retryable) = CopilotHttpSupport.mapHttpError(status)
                        emit(CopilotEvent.Failed(errCode, "MCP endpoint returned HTTP $status", retryable = retryable))
                        return@withCancellableConnection
                    }

                    val contentType = (activeConn.contentType ?: "").lowercase()
                    if (contentType.contains("text/event-stream")) {
                        var failed = false
                        activeConn.inputStream.use { input ->
                            val dataBuf = StringBuilder()
                            suspend fun flushSseEvent(): Boolean {
                                val rawData = dataBuf.toString().trim()
                                dataBuf.setLength(0)
                                if (rawData.isEmpty() || rawData == "[DONE]") return rawData != "[DONE]"
                                val obj = runCatching {
                                    CopilotHttpSupport.json.parseToJsonElement(rawData).jsonObject
                                }.getOrNull() ?: return true
                                val ok = handleRpcPayload(
                                    rpcResp = obj,
                                    allowedActions = request.allowedActions,
                                    onContentEmitted = { emittedAnyContent = true },
                                    emitFn = { ev -> emit(ev) },
                                )
                                if (!ok) {
                                    failed = true
                                    return false
                                }
                                return true
                            }

                            CopilotHttpSupport.readBoundedLines(input, CopilotHttpSupport.MAX_RESPONSE_BYTES) { line ->
                                currentCoroutineContext().ensureActive()
                                if (line.isEmpty()) {
                                    return@readBoundedLines flushSseEvent()
                                }
                                if (line.startsWith(":")) return@readBoundedLines true
                                if (line.startsWith("data:")) {
                                    val part = line.removePrefix("data:").trimStart()
                                    if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                                    dataBuf.append(part)
                                }
                                true
                            }
                            if (!failed && dataBuf.isNotEmpty()) {
                                flushSseEvent()
                            }
                        }
                        if (!failed) {
                            emit(CopilotEvent.Completed(null))
                        }
                    } else {
                        val rawBytes = activeConn.inputStream.use {
                            CopilotHttpSupport.readBoundedBytes(it, CopilotHttpSupport.MAX_RESPONSE_BYTES)
                        }
                        val rpcResp = CopilotHttpSupport.json.parseToJsonElement(
                            String(rawBytes, StandardCharsets.UTF_8),
                        ).jsonObject

                        val ok = handleRpcPayload(
                            rpcResp = rpcResp,
                            allowedActions = request.allowedActions,
                            onContentEmitted = { emittedAnyContent = true },
                            emitFn = { ev -> emit(ev) },
                        )
                        if (ok) {
                            emit(CopilotEvent.Completed(null))
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: ResponseTooLargeException) {
                emit(CopilotEvent.Failed(BackendError.RESPONSE_TOO_LARGE, e.message ?: "Response too large", retryable = false))
                return@flow
            } catch (e: SocketTimeoutException) {
                currentCoroutineContext().ensureActive()
                if (!emittedAnyContent && attempt < CopilotHttpSupport.MAX_RETRIES) {
                    shouldRetry = true
                } else {
                    emit(CopilotEvent.Failed(BackendError.TIMEOUT, "MCP request timed out", retryable = !emittedAnyContent))
                    return@flow
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                if (!emittedAnyContent && attempt < CopilotHttpSupport.MAX_RETRIES) {
                    shouldRetry = true
                } else {
                    emit(CopilotEvent.Failed(BackendError.NETWORK_ERROR, "Network error: ${e.javaClass.simpleName}", retryable = !emittedAnyContent))
                    return@flow
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                emit(CopilotEvent.Failed(BackendError.PROTOCOL_ERROR, "Invalid MCP response: ${e.javaClass.simpleName}", retryable = false))
                return@flow
            }

            if (shouldRetry) {
                attempt++
                if (retryDelayMs > 0) delay(retryDelayMs)
                continue
            }
            return@flow
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun probe(): ProbeResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val endpoint = when (val verdict = urlPolicy.validate(config.baseUrl, allowPlaintextLan = config.allowPlaintextLan)) {
            is UrlPolicyResult.Allowed -> verdict.endpoint
            is UrlPolicyResult.Denied -> {
                return@withContext ProbeResult(
                    ok = false,
                    latencyMs = elapsedMs(started),
                    errorCode = verdict.code,
                    detail = verdict.reason,
                )
            }
        }

        val secret = when (val secRes = CopilotHttpSupport.resolveSecretStrict(config, secretStore)) {
            is SecretResolution.NotConfigured -> null
            is SecretResolution.Resolved -> secRes.secret
            is SecretResolution.Failed -> {
                return@withContext ProbeResult(
                    ok = false,
                    latencyMs = elapsedMs(started),
                    errorCode = BackendError.AUTH_ERROR,
                    detail = secRes.reason,
                )
            }
        }

        val baseHeaders = buildMap {
            put("Content-Type", "application/json; charset=utf-8")
            put("Accept", "application/json, text/event-stream")
            if (!secret.isNullOrBlank()) {
                put("Authorization", "Bearer $secret")
            }
        }

        // Attempt initialize handshake first so Streamable HTTP servers that require Mcp-Session-Id pass probe()
        if (!initializeAttempted) {
            when (val initRes = performInitializeHandshake(endpoint, baseHeaders)) {
                is InitOutcome.Ready -> Unit
                is InitOutcome.Failed -> {
                    return@withContext ProbeResult(
                        ok = false,
                        latencyMs = elapsedMs(started),
                        errorCode = initRes.code,
                        detail = initRes.message,
                    )
                }
            }
        }

        val pingPayload = """{"jsonrpc":"2.0","id":"probe-1","method":"ping","params":{}}"""
            .toByteArray(StandardCharsets.UTF_8)
        val headers = buildMap {
            putAll(baseHeaders)
            mcpSessionId?.let { put(HEADER_MCP_SESSION_ID, it) }
        }
        val conn = CopilotHttpSupport.openSafeConnection(
            endpoint = endpoint,
            method = "POST",
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.connectTimeoutMs,
            headers = headers,
        )
        try {
            CopilotHttpSupport.withCancellableConnection(conn) { activeConn ->
                activeConn.doOutput = true
                activeConn.setFixedLengthStreamingMode(pingPayload.size)
                activeConn.outputStream.use { it.write(pingPayload) }
                val status = activeConn.responseCode
                if (urlPolicy.isRedirectStatus(status)) {
                    return@withCancellableConnection ProbeResult(
                        ok = false,
                        latencyMs = elapsedMs(started),
                        statusCode = status,
                        errorCode = BackendError.REDIRECT_BLOCKED,
                        detail = "Probe blocked redirect HTTP $status",
                    )
                }
                extractSessionIdHeader(activeConn)?.let { mcpSessionId = it }
                val ok = status in 200..299
                ProbeResult(
                    ok = ok,
                    latencyMs = elapsedMs(started),
                    statusCode = status,
                    errorCode = if (ok) null else CopilotHttpSupport.mapHttpError(status).first,
                    detail = if (ok) "OK" else "HTTP $status",
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            ProbeResult(ok = false, latencyMs = elapsedMs(started), errorCode = BackendError.TIMEOUT, detail = "Probe timed out")
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            ProbeResult(ok = false, latencyMs = elapsedMs(started), errorCode = BackendError.NETWORK_ERROR, detail = e.javaClass.simpleName)
        }
    }

    private suspend fun performInitializeHandshake(
        endpoint: ValidatedEndpoint,
        baseHeaders: Map<String, String>,
    ): InitOutcome {
        val initPayload = buildInitializePayload().toByteArray(StandardCharsets.UTF_8)
        val conn = CopilotHttpSupport.openSafeConnection(
            endpoint = endpoint,
            method = "POST",
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.connectTimeoutMs,
            headers = baseHeaders,
        )
        var shouldSendInitializedNotification = false
        val outcome: InitOutcome = try {
            CopilotHttpSupport.withCancellableConnection(conn) { activeConn ->
                activeConn.doOutput = true
                activeConn.setFixedLengthStreamingMode(initPayload.size)
                activeConn.outputStream.use { os ->
                    os.write(initPayload)
                    os.flush()
                }
                val status = activeConn.responseCode
                if (urlPolicy.isRedirectStatus(status)) {
                    return@withCancellableConnection InitOutcome.Failed(
                        BackendError.REDIRECT_BLOCKED,
                        "MCP initialize redirect HTTP $status blocked",
                    )
                }
                if (status == 401 || status == 403) {
                    runCatching { activeConn.errorStream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
                    return@withCancellableConnection InitOutcome.Failed(
                        BackendError.AUTH_ERROR,
                        "MCP initialize rejected with HTTP $status",
                    )
                }
                if (status == 404 || status == 405 || status == 501) {
                    // Stateless / legacy endpoint without initialize support -> proceed directly
                    runCatching { activeConn.errorStream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
                    initializeAttempted = true
                    return@withCancellableConnection InitOutcome.Ready
                }
                if (status !in 200..299) {
                    runCatching { activeConn.errorStream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
                    val (errCode, retryable) = CopilotHttpSupport.mapHttpError(status)
                    return@withCancellableConnection InitOutcome.Failed(
                        errCode,
                        "MCP initialize returned HTTP $status",
                        retryable = retryable,
                    )
                }

                extractSessionIdHeader(activeConn)?.let { mcpSessionId = it }
                val rpcObj = readFirstRpcObject(activeConn)
                val rpcError = rpcObj?.get("error") as? JsonObject
                if (rpcError != null) {
                    val errCodeInt = (rpcError["code"] as? JsonPrimitive)?.intOrNull
                    if (errCodeInt == -32601) {
                        // Simple stateless JSON-RPC mock/server without initialize method
                        initializeAttempted = true
                        return@withCancellableConnection InitOutcome.Ready
                    }
                    val msg = (rpcError["message"] as? JsonPrimitive)?.contentOrNull ?: "MCP initialize error"
                    return@withCancellableConnection InitOutcome.Failed(BackendError.PROTOCOL_ERROR, msg)
                }
                initializeAttempted = true
                shouldSendInitializedNotification = true
                InitOutcome.Ready
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: ResponseTooLargeException) {
            InitOutcome.Failed(BackendError.RESPONSE_TOO_LARGE, e.message ?: "MCP initialize response too large")
        } catch (e: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            InitOutcome.Failed(BackendError.TIMEOUT, "MCP initialize timed out", retryable = true)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            InitOutcome.Failed(BackendError.NETWORK_ERROR, "MCP initialize network error: ${e.javaClass.simpleName}", retryable = true)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            InitOutcome.Failed(BackendError.PROTOCOL_ERROR, "MCP initialize failed: ${e.javaClass.simpleName}")
        }

        if (outcome is InitOutcome.Ready && shouldSendInitializedNotification) {
            sendInitializedNotificationBestEffort(endpoint, baseHeaders)
        }
        return outcome
    }

    private suspend fun sendInitializedNotificationBestEffort(
        endpoint: ValidatedEndpoint,
        baseHeaders: Map<String, String>,
    ) {
        val notifPayload = """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}"""
            .toByteArray(StandardCharsets.UTF_8)
        val headers = buildMap {
            putAll(baseHeaders)
            mcpSessionId?.let { put(HEADER_MCP_SESSION_ID, it) }
        }
        val conn = CopilotHttpSupport.openSafeConnection(
            endpoint = endpoint,
            method = "POST",
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.connectTimeoutMs,
            headers = headers,
        )
        try {
            CopilotHttpSupport.withCancellableConnection(conn) { activeConn ->
                activeConn.doOutput = true
                activeConn.setFixedLengthStreamingMode(notifPayload.size)
                activeConn.outputStream.use { os ->
                    os.write(notifPayload)
                    os.flush()
                }
                val status = activeConn.responseCode
                extractSessionIdHeader(activeConn)?.let { mcpSessionId = it }
                val stream = if (status in 200..299) activeConn.inputStream else activeConn.errorStream
                runCatching { stream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Best-effort notification; some stateless servers don't accept notifications
        }
    }

    private suspend fun readFirstRpcObject(activeConn: HttpURLConnection): JsonObject? {
        val contentType = (activeConn.contentType ?: "").lowercase()
        return if (contentType.contains("text/event-stream")) {
            var found: JsonObject? = null
            activeConn.inputStream.use { input ->
                val dataBuf = StringBuilder()
                CopilotHttpSupport.readBoundedLines(input, CopilotHttpSupport.MAX_RESPONSE_BYTES) { line ->
                    currentCoroutineContext().ensureActive()
                    if (line.isEmpty()) {
                        val raw = dataBuf.toString().trim()
                        dataBuf.setLength(0)
                        if (raw.isNotEmpty() && raw != "[DONE]") {
                            val obj = runCatching { CopilotHttpSupport.json.parseToJsonElement(raw).jsonObject }.getOrNull()
                            if (obj != null) {
                                found = obj
                                return@readBoundedLines false
                            }
                        }
                        return@readBoundedLines true
                    }
                    if (line.startsWith("data:")) {
                        val part = line.removePrefix("data:").trimStart()
                        if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                        dataBuf.append(part)
                    }
                    true
                }
                if (found == null && dataBuf.isNotEmpty()) {
                    val raw = dataBuf.toString().trim()
                    if (raw.isNotEmpty() && raw != "[DONE]") {
                        found = runCatching { CopilotHttpSupport.json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    }
                }
            }
            found
        } else {
            val rawBytes = activeConn.inputStream.use {
                CopilotHttpSupport.readBoundedBytes(it, CopilotHttpSupport.MAX_RESPONSE_BYTES)
            }
            val text = String(rawBytes, StandardCharsets.UTF_8).trim()
            if (text.isEmpty()) null else CopilotHttpSupport.json.parseToJsonElement(text).jsonObject
        }
    }

    /**
     * Handles a single JSON-RPC payload (either from JSON response or an SSE event frame).
     * Returns `true` if processing may continue, or `false` if a terminal error was emitted.
     */
    private suspend fun handleRpcPayload(
        rpcResp: JsonObject,
        allowedActions: Set<ProposedActionType>,
        onContentEmitted: () -> Unit,
        emitFn: suspend (CopilotEvent) -> Unit,
    ): Boolean {
        val rpcError = rpcResp["error"] as? JsonObject
        if (rpcError != null) {
            val msg = (rpcError["message"] as? JsonPrimitive)?.contentOrNull ?: "MCP JSON-RPC error"
            emitFn(CopilotEvent.Failed(BackendError.PROTOCOL_ERROR, msg, retryable = false))
            return false
        }

        // Optional incremental text notifications inside SSE stream (e.g., notifications/message or delta)
        val method = (rpcResp["method"] as? JsonPrimitive)?.contentOrNull
        if (method != null) {
            val params = rpcResp["params"] as? JsonObject
            val deltaText = (params?.get("delta") as? JsonPrimitive)?.contentOrNull
                ?: (params?.get("text") as? JsonPrimitive)?.contentOrNull
                ?: ((params?.get("data") as? JsonObject)?.get("delta") as? JsonPrimitive)?.contentOrNull
            if (!deltaText.isNullOrEmpty()) {
                onContentEmitted()
                emitFn(CopilotEvent.TextDelta(deltaText))
            }
            return true
        }

        val result = rpcResp["result"] as? JsonObject ?: return true
        val contentArr = result["content"] as? JsonArray
        if (contentArr != null) {
            for (item in contentArr) {
                val obj = item as? JsonObject ?: continue
                if ((obj["type"] as? JsonPrimitive)?.contentOrNull != "text") continue
                val text = (obj["text"] as? JsonPrimitive)?.contentOrNull ?: continue
                if (text.isNotEmpty()) {
                    onContentEmitted()
                    emitFn(CopilotEvent.TextDelta(text))
                }
            }
        }

        val actionsElem = result["actions"]
            ?: (result["structuredContent"] as? JsonObject)?.get("actions")
        if (actionsElem != null) {
            when (val parsed = ProposedActionParser.parseFromJsonElement(actionsElem, allowedActions)) {
                is ActionProposalParseResult.Valid -> {
                    if (parsed.actions.isNotEmpty()) {
                        emitFn(CopilotEvent.Actions(parsed.actions))
                    }
                }
                is ActionProposalParseResult.Rejected -> {
                    emitFn(CopilotEvent.Failed(BackendError.PROPOSAL_REJECTED, parsed.reason, retryable = false))
                    return false
                }
            }
        }
        return true
    }

    private fun extractSessionIdHeader(conn: HttpURLConnection): String? {
        val direct = conn.getHeaderField(HEADER_MCP_SESSION_ID)?.trim()
        if (!direct.isNullOrEmpty()) return direct
        for ((k, values) in conn.headerFields) {
            if (k != null && k.equals(HEADER_MCP_SESSION_ID, ignoreCase = true)) {
                val v = values?.firstOrNull()?.trim()
                if (!v.isNullOrEmpty()) return v
            }
        }
        return null
    }

    private fun buildInitializePayload(): String {
        val rpc = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "init-${UUID.randomUUID()}")
            put("method", "initialize")
            put(
                "params",
                buildJsonObject {
                    put("protocolVersion", MCP_PROTOCOL_VERSION)
                    put("capabilities", buildJsonObject {})
                    put(
                        "clientInfo",
                        buildJsonObject {
                            put("name", "PicoCU-Copilot")
                            put("version", "0.5.0")
                        },
                    )
                },
            )
        }
        return rpc.toString()
    }

    private fun buildToolCallPayload(request: CopilotRequest): String {
        val args = buildJsonObject {
            put("requestId", request.requestId)
            request.sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("sessionId", it) }
            put("prompt", request.prompt)
            request.appLabel?.let { put("app", it) }
            request.packageName?.let { put("packageName", it) }
            request.screenText?.let { put("screenText", it) }
            val img = request.image
            if (img != null && descriptor.supportsImage) {
                put("imageMime", img.mimeType)
                put("imageBase64", Base64.getEncoder().encodeToString(img.bytes))
            }
            val safeHistory = request.history.filter {
                (it.role == "user" || it.role == "assistant") && it.content.isNotBlank()
            }
            if (safeHistory.isNotEmpty()) {
                put(
                    "history",
                    buildJsonArray {
                        for (msg in safeHistory) {
                            add(
                                buildJsonObject {
                                    put("role", msg.role)
                                    put("content", msg.content)
                                },
                            )
                        }
                    },
                )
            }
            put(
                "allowedActions",
                buildJsonArray {
                    for (action in request.allowedActions) {
                        add(JsonPrimitive(action.wireName))
                    }
                },
            )
        }
        val rpc = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", request.requestId)
            put("method", "tools/call")
            put(
                "params",
                buildJsonObject {
                    put("name", configuredToolName)
                    put("arguments", args)
                },
            )
        }
        return rpc.toString()
    }

    override suspend fun resetRemoteSession(sessionId: String?, clearAll: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val prevMcpSessionId = mcpSessionId
            mcpSessionId = null
            initializeAttempted = false

            val resetUrl = resolveResetUrl(config.baseUrl)
            val endpoint = when (val verdict = urlPolicy.validate(resetUrl, allowPlaintextLan = config.allowPlaintextLan)) {
                is UrlPolicyResult.Allowed -> verdict.endpoint
                is UrlPolicyResult.Denied -> return@withContext false
            }
            val secret = when (val secRes = CopilotHttpSupport.resolveSecretStrict(config, secretStore)) {
                is SecretResolution.NotConfigured -> null
                is SecretResolution.Resolved -> secRes.secret
                is SecretResolution.Failed -> return@withContext false
            }
            val payloadBytes = buildJsonObject {
                sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("sessionId", it) }
                if (clearAll || sessionId.isNullOrBlank()) put("all", true)
            }.toString().toByteArray(StandardCharsets.UTF_8)

            val headers = buildMap {
                put("Content-Type", "application/json; charset=utf-8")
                put("Accept", "application/json")
                if (!secret.isNullOrBlank()) {
                    put("Authorization", "Bearer $secret")
                }
                if (!prevMcpSessionId.isNullOrBlank()) {
                    put(HEADER_MCP_SESSION_ID, prevMcpSessionId)
                }
            }

            val conn = CopilotHttpSupport.openSafeConnection(
                endpoint = endpoint,
                method = "POST",
                connectTimeoutMs = config.connectTimeoutMs,
                readTimeoutMs = config.connectTimeoutMs,
                headers = headers,
            )
            try {
                CopilotHttpSupport.withCancellableConnection(conn) { activeConn ->
                    activeConn.doOutput = true
                    activeConn.setFixedLengthStreamingMode(payloadBytes.size)
                    activeConn.outputStream.use { os ->
                        os.write(payloadBytes)
                        os.flush()
                    }
                    val status = activeConn.responseCode
                    if (urlPolicy.isRedirectStatus(status)) return@withCancellableConnection false
                    status in 200..299
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                false
            }
        }

    private fun elapsedMs(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val DEFAULT_TOOL_NAME = "copilot_ask"
        const val HEADER_MCP_SESSION_ID = "Mcp-Session-Id"
        const val MCP_PROTOCOL_VERSION = "2024-11-05"

        fun resolveResetUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            val root = if (trimmed.endsWith("/mcp")) trimmed.removeSuffix("/mcp") else trimmed
            return WebhookBackend.resolveOriginSubPath(root, "/session/reset")
        }
    }
}
