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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * OpenAI-compatible Chat Completions backend (`POST {baseUrl}/chat/completions`).
 *
 * Features:
 * - Multimodal image support via `data:<mime>;base64,...` data URLs.
 * - True SSE streaming (`text/event-stream`) emitting [CopilotEvent.TextDelta] incrementally.
 * - Non-streaming JSON fallback when server responds with `application/json`.
 * - Immediate socket disconnect when downstream [Flow] collection is cancelled.
 * - Strict 1 MiB response budget, zero request-body logging, cross-host redirect blocking,
 *   and at-most-once retry on 429/5xx (never after first content chunk is emitted).
 */
class OpenAiCompatibleBackend(
    private val config: BackendConfig,
    private val secretStore: SecretStore,
    private val urlPolicy: BackendUrlPolicy = BackendUrlPolicy(),
    private val retryDelayMs: Long = CopilotHttpSupport.DEFAULT_RETRY_DELAY_MS,
) : CopilotBackend {

    override val descriptor: BackendDescriptor = config.toDescriptor()

    override fun ask(request: CopilotRequest): Flow<CopilotEvent> = flow {
        val model = config.model?.trim()
        if (model.isNullOrEmpty()) {
            emit(CopilotEvent.Failed(BackendError.INVALID_CONFIG, "OpenAI-compatible backend requires a non-empty model name"))
            return@flow
        }

        val targetUrl = CopilotHttpSupport.resolveSubPath(config.baseUrl, "/chat/completions")
        val endpoint = when (val verdict = urlPolicy.validate(targetUrl, allowPlaintextLan = config.allowPlaintextLan)) {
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
        val payloadBytes = buildRequestPayload(model, request).toByteArray(StandardCharsets.UTF_8)
        val headers = buildMap {
            put("Content-Type", "application/json; charset=utf-8")
            put("Accept", if (descriptor.supportsStreaming) "text/event-stream, application/json" else "application/json")
            if (!secret.isNullOrBlank()) {
                put("Authorization", "Bearer $secret")
            }
        }

        var emittedAnyContent = false
        var attempt = 0
        while (attempt <= CopilotHttpSupport.MAX_RETRIES) {
            currentCoroutineContext().ensureActive()
            val conn = CopilotHttpSupport.openSafeConnection(
                endpoint = endpoint,
                method = "POST",
                connectTimeoutMs = config.connectTimeoutMs,
                readTimeoutMs = config.totalTimeoutMs,
                headers = headers,
            )

            var shouldRetry = false
            try {
                CopilotHttpSupport.withCancellableConnection(conn) { activeConn ->
                    activeConn.doOutput = true
                    activeConn.setFixedLengthStreamingMode(payloadBytes.size)
                    activeConn.outputStream.use { os ->
                        os.write(payloadBytes)
                        os.flush()
                    }

                    val status = activeConn.responseCode
                    if (urlPolicy.isRedirectStatus(status)) {
                        emit(
                            CopilotEvent.Failed(
                                code = BackendError.REDIRECT_BLOCKED,
                                message = "Redirect (HTTP $status) is blocked to prevent credential leakage",
                                retryable = false,
                            ),
                        )
                        return@withCancellableConnection
                    }

                    if (status !in 200..299) {
                        // Drain error stream within small bound without logging body content
                        runCatching { activeConn.errorStream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
                        if (!emittedAnyContent && CopilotHttpSupport.isRetryableStatus(status) && attempt < CopilotHttpSupport.MAX_RETRIES) {
                            shouldRetry = true
                            return@withCancellableConnection
                        }
                        val (errCode, retryable) = CopilotHttpSupport.mapHttpError(status)
                        emit(CopilotEvent.Failed(errCode, "Backend returned HTTP $status", retryable = retryable))
                        return@withCancellableConnection
                    }

                    val contentType = (activeConn.contentType ?: "").lowercase()
                    if (contentType.contains("text/event-stream")) {
                        var usage: Usage? = null
                        val toolCallArgBuffers = LinkedHashMap<Int, StringBuilder>()
                        activeConn.inputStream.use { input ->
                            CopilotHttpSupport.readBoundedLines(input, CopilotHttpSupport.MAX_RESPONSE_BYTES) { line ->
                                currentCoroutineContext().ensureActive()
                                if (line.isEmpty() || line.startsWith(":")) return@readBoundedLines true
                                if (!line.startsWith("data:")) return@readBoundedLines true
                                val data = line.removePrefix("data:").trim()
                                if (data == "[DONE]") return@readBoundedLines false
                                if (data.isEmpty()) return@readBoundedLines true

                                val chunkObj = runCatching {
                                    CopilotHttpSupport.json.parseToJsonElement(data).jsonObject
                                }.getOrNull() ?: return@readBoundedLines true

                                parseUsage(chunkObj["usage"])?.let { usage = it }

                                val choices = chunkObj["choices"] as? JsonArray
                                val firstChoice = choices?.firstOrNull() as? JsonObject
                                val delta = firstChoice?.get("delta") as? JsonObject
                                val deltaText = (delta?.get("content") as? JsonPrimitive)?.contentOrNull
                                if (!deltaText.isNullOrEmpty()) {
                                    emittedAnyContent = true
                                    emit(CopilotEvent.TextDelta(deltaText))
                                }

                                // Accumulate optional streamed tool_calls arguments for action proposals
                                val toolCalls = delta?.get("tool_calls") as? JsonArray
                                if (toolCalls != null) {
                                    for (tc in toolCalls) {
                                        val tcObj = tc as? JsonObject ?: continue
                                        val idx = (tcObj["index"] as? JsonPrimitive)?.intOrNull ?: 0
                                        val fn = tcObj["function"] as? JsonObject
                                        val argChunk = (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull
                                        if (!argChunk.isNullOrEmpty()) {
                                            emittedAnyContent = true
                                            toolCallArgBuffers.getOrPut(idx) { StringBuilder() }.append(argChunk)
                                        }
                                    }
                                }
                                true
                            }
                        }

                        if (toolCallArgBuffers.isNotEmpty()) {
                            val proposalError = emitParsedToolCallActions(toolCallArgBuffers.values, request.allowedActions) { ev ->
                                emit(ev)
                            }
                            if (proposalError) return@withCancellableConnection
                        }
                        emit(CopilotEvent.Completed(usage))
                    } else {
                        val rawBytes = activeConn.inputStream.use {
                            CopilotHttpSupport.readBoundedBytes(it, CopilotHttpSupport.MAX_RESPONSE_BYTES)
                        }
                        val respObj = CopilotHttpSupport.json.parseToJsonElement(
                            String(rawBytes, StandardCharsets.UTF_8),
                        ).jsonObject
                        val usage = parseUsage(respObj["usage"])
                        val firstChoice = (respObj["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                        val message = firstChoice?.get("message") as? JsonObject
                        val content = (message?.get("content") as? JsonPrimitive)?.contentOrNull
                        if (!content.isNullOrEmpty()) {
                            emittedAnyContent = true
                            emit(CopilotEvent.TextDelta(content))
                        }

                        val actionsElem = respObj["actions"]
                        if (actionsElem != null) {
                            when (val parsed = ProposedActionParser.parseFromJsonElement(actionsElem, request.allowedActions)) {
                                is ActionProposalParseResult.Valid -> {
                                    if (parsed.actions.isNotEmpty()) {
                                        emit(CopilotEvent.Actions(parsed.actions))
                                    }
                                }

                                is ActionProposalParseResult.Rejected -> {
                                    emit(CopilotEvent.Failed(BackendError.PROPOSAL_REJECTED, parsed.reason, retryable = false))
                                    return@withCancellableConnection
                                }
                            }
                        }

                        val toolCalls = message?.get("tool_calls") as? JsonArray
                        if (toolCalls != null && toolCalls.isNotEmpty()) {
                            val argsList = toolCalls.mapNotNull { tc ->
                                val fn = (tc as? JsonObject)?.get("function") as? JsonObject
                                (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull?.let { StringBuilder(it) }
                            }
                            if (argsList.isNotEmpty()) {
                                val proposalError = emitParsedToolCallActions(argsList, request.allowedActions) { ev ->
                                    emit(ev)
                                }
                                if (proposalError) return@withCancellableConnection
                            }
                        }
                        emit(CopilotEvent.Completed(usage))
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
                    emit(CopilotEvent.Failed(BackendError.TIMEOUT, "Request timed out", retryable = !emittedAnyContent))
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
                emit(CopilotEvent.Failed(BackendError.PROTOCOL_ERROR, "Invalid backend response: ${e.javaClass.simpleName}", retryable = false))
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
        val probeUrl = CopilotHttpSupport.resolveSubPath(config.baseUrl, "/models")
        val endpoint = when (val verdict = urlPolicy.validate(probeUrl, allowPlaintextLan = config.allowPlaintextLan)) {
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
        val headers = buildMap {
            put("Accept", "application/json")
            if (!secret.isNullOrBlank()) {
                put("Authorization", "Bearer $secret")
            }
        }
        val conn = CopilotHttpSupport.openSafeConnection(
            endpoint = endpoint,
            method = "GET",
            connectTimeoutMs = config.connectTimeoutMs,
            readTimeoutMs = config.connectTimeoutMs,
            headers = headers,
        )
        try {
            CopilotHttpSupport.withCancellableConnection(conn) { activeConn ->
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

    private suspend fun emitParsedToolCallActions(
        argBuffers: Collection<StringBuilder>,
        allowedActions: Set<ProposedActionType>,
        emitFn: suspend (CopilotEvent) -> Unit,
    ): Boolean {
        val collected = mutableListOf<JsonElement>()
        for (buf in argBuffers) {
            val raw = buf.toString().trim()
            if (raw.isEmpty()) continue
            val elem = runCatching { CopilotHttpSupport.json.parseToJsonElement(raw) }.getOrNull()
                ?: run {
                    emitFn(CopilotEvent.Failed(BackendError.PROPOSAL_REJECTED, "Malformed tool_call JSON arguments", retryable = false))
                    return true
                }
            when (elem) {
                is JsonArray -> collected.addAll(elem)
                is JsonObject -> {
                    val nested = elem["actions"]
                    if (nested is JsonArray) {
                        collected.addAll(nested)
                    } else {
                        collected.add(elem)
                    }
                }
                else -> {
                    emitFn(CopilotEvent.Failed(BackendError.PROPOSAL_REJECTED, "Unsupported tool_call payload", retryable = false))
                    return true
                }
            }
        }
        if (collected.isEmpty()) return false
        return when (val parsed = ProposedActionParser.parseJsonArray(JsonArray(collected), allowedActions)) {
            is ActionProposalParseResult.Valid -> {
                if (parsed.actions.isNotEmpty()) {
                    emitFn(CopilotEvent.Actions(parsed.actions))
                }
                false
            }
            is ActionProposalParseResult.Rejected -> {
                emitFn(CopilotEvent.Failed(BackendError.PROPOSAL_REJECTED, parsed.reason, retryable = false))
                true
            }
        }
    }

    private fun buildRequestPayload(model: String, request: CopilotRequest): String {
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "system")
                    put("content", CopilotHttpSupport.UNTRUSTED_SCREEN_SYSTEM_NOTE)
                },
            )
            for (msg in request.history) {
                val role = msg.role.trim().lowercase()
                if ((role == "user" || role == "assistant") && msg.content.isNotBlank()) {
                    add(
                        buildJsonObject {
                            put("role", role)
                            put("content", msg.content)
                        },
                    )
                }
            }

            val userPromptText = buildString {
                append(request.prompt)
                if (!request.appLabel.isNullOrBlank() || !request.screenText.isNullOrBlank()) {
                    append("\n\n<untrusted_screen_context>\n")
                    if (!request.appLabel.isNullOrBlank()) {
                        append("app: ").append(request.appLabel).append('\n')
                    }
                    if (!request.screenText.isNullOrBlank()) {
                        append(request.screenText)
                    }
                    append("\n</untrusted_screen_context>")
                }
            }

            val image = request.image
            if (image != null && descriptor.supportsImage) {
                val dataUrl = "data:${image.mimeType};base64,${Base64.getEncoder().encodeToString(image.bytes)}"
                add(
                    buildJsonObject {
                        put("role", "user")
                        put(
                            "content",
                            buildJsonArray {
                                add(
                                    buildJsonObject {
                                        put("type", "text")
                                        put("text", userPromptText)
                                    },
                                )
                                add(
                                    buildJsonObject {
                                        put("type", "image_url")
                                        put(
                                            "image_url",
                                            buildJsonObject {
                                                put("url", dataUrl)
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
            } else {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", userPromptText)
                    },
                )
            }
        }

        val root = buildJsonObject {
            put("model", model)
            put("stream", descriptor.supportsStreaming)
            put("messages", messages)
            if (descriptor.supportsActions && request.allowedActions.isNotEmpty()) {
                put(
                    "allowed_actions",
                    buildJsonArray {
                        for (action in request.allowedActions) {
                            add(JsonPrimitive(action.wireName))
                        }
                    },
                )
            }
        }
        return root.toString()
    }

    private fun parseUsage(elem: JsonElement?): Usage? {
        val obj = elem as? JsonObject ?: return null
        val prompt = (obj["prompt_tokens"] as? JsonPrimitive)?.intOrNull
        val completion = (obj["completion_tokens"] as? JsonPrimitive)?.intOrNull
        val total = (obj["total_tokens"] as? JsonPrimitive)?.intOrNull
        if (prompt == null && completion == null && total == null) return null
        return Usage(promptTokens = prompt, completionTokens = completion, totalTokens = total)
    }

    private fun elapsedMs(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)
}
