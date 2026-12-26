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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signed JSON Webhook backend 100% interoperable with host `bin/pico-copilot-bridge`.
 *
 * Signature protocol:
 * - Header `X-PicoCU-Timestamp`: Unix epoch seconds (decimal string)
 * - Header `X-PicoCU-Signature`: `sha256=<lowercase hex HMAC-SHA256(secret, "$timestamp." + rawBody)>`
 */
class WebhookBackend(
    private val config: BackendConfig,
    private val secretStore: SecretStore,
    private val urlPolicy: BackendUrlPolicy = BackendUrlPolicy(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val retryDelayMs: Long = CopilotHttpSupport.DEFAULT_RETRY_DELAY_MS,
) : CopilotBackend {

    override val descriptor: BackendDescriptor = config.toDescriptor()

    override fun ask(request: CopilotRequest): Flow<CopilotEvent> = flow {
        val targetUrl = resolveAskUrl(config.baseUrl)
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
        val payloadBytes = buildRequestPayload(request).toByteArray(StandardCharsets.UTF_8)

        var emittedAnyContent = false
        var attempt = 0
        while (attempt <= CopilotHttpSupport.MAX_RETRIES) {
            currentCoroutineContext().ensureActive()
            val timestampSec = (nowMs() / 1000L).toString()
            val headers = buildMap {
                put("Content-Type", "application/json; charset=utf-8")
                put("Accept", "application/json, text/event-stream")
                put(HEADER_TIMESTAMP, timestampSec)
                if (!secret.isNullOrBlank()) {
                    put(HEADER_SIGNATURE, computeSignature(secret, timestampSec, payloadBytes))
                }
            }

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
                                message = "Redirect (HTTP $status) is blocked to prevent HMAC secret/signature leakage",
                                retryable = false,
                            ),
                        )
                        return@withCancellableConnection
                    }

                    if (status !in 200..299) {
                        runCatching { activeConn.errorStream?.use { CopilotHttpSupport.readBoundedBytes(it, 8192) } }
                        if (!emittedAnyContent && CopilotHttpSupport.isRetryableStatus(status) && attempt < CopilotHttpSupport.MAX_RETRIES) {
                            shouldRetry = true
                            return@withCancellableConnection
                        }
                        val (errCode, retryable) = CopilotHttpSupport.mapHttpError(status)
                        emit(CopilotEvent.Failed(errCode, "Webhook returned HTTP $status", retryable = retryable))
                        return@withCancellableConnection
                    }

                    val contentType = (activeConn.contentType ?: "").lowercase()
                    if (contentType.contains("text/event-stream")) {
                        var usage: Usage? = null
                        activeConn.inputStream.use { input ->
                            CopilotHttpSupport.readBoundedLines(input, CopilotHttpSupport.MAX_RESPONSE_BYTES) { line ->
                                currentCoroutineContext().ensureActive()
                                if (!line.startsWith("data:")) return@readBoundedLines true
                                val data = line.removePrefix("data:").trim()
                                if (data == "[DONE]") return@readBoundedLines false
                                val obj = runCatching {
                                    CopilotHttpSupport.json.parseToJsonElement(data).jsonObject
                                }.getOrNull() ?: return@readBoundedLines true
                                val delta = (obj["delta"] as? JsonPrimitive)?.contentOrNull
                                    ?: (obj["text"] as? JsonPrimitive)?.contentOrNull
                                if (!delta.isNullOrEmpty()) {
                                    emittedAnyContent = true
                                    emit(CopilotEvent.TextDelta(delta))
                                }
                                parseUsage(obj["usage"])?.let { usage = it }
                                true
                            }
                        }
                        emit(CopilotEvent.Completed(usage))
                    } else {
                        val rawBytes = activeConn.inputStream.use {
                            CopilotHttpSupport.readBoundedBytes(it, CopilotHttpSupport.MAX_RESPONSE_BYTES)
                        }
                        val respObj = CopilotHttpSupport.json.parseToJsonElement(
                            String(rawBytes, StandardCharsets.UTF_8),
                        ).jsonObject

                        val text = (respObj["text"] as? JsonPrimitive)?.contentOrNull
                        if (!text.isNullOrEmpty()) {
                            emittedAnyContent = true
                            emit(CopilotEvent.TextDelta(text))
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

                        emit(CopilotEvent.Completed(parseUsage(respObj["usage"])))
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
                    emit(CopilotEvent.Failed(BackendError.TIMEOUT, "Webhook timed out", retryable = !emittedAnyContent))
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
                emit(CopilotEvent.Failed(BackendError.PROTOCOL_ERROR, "Invalid webhook response: ${e.javaClass.simpleName}", retryable = false))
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
        val healthUrl = CopilotHttpSupport.parseOriginHealthUrl(config.baseUrl)
        val endpoint = when (val verdict = urlPolicy.validate(healthUrl, allowPlaintextLan = config.allowPlaintextLan)) {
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
        val timestampSec = (nowMs() / 1000L).toString()
        val headers = buildMap {
            put("Accept", "application/json")
            put(HEADER_TIMESTAMP, timestampSec)
            if (!secret.isNullOrBlank()) {
                put(HEADER_SIGNATURE, computeSignature(secret, timestampSec, ByteArray(0)))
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

    private fun buildRequestPayload(request: CopilotRequest): String {
        val root = buildJsonObject {
            put("schema", 1)
            put("requestId", request.requestId)
            request.sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("sessionId", it) }
            put("prompt", request.prompt)
            put(
                "screen",
                buildJsonObject {
                    request.appLabel?.let { put("app", it) }
                    request.packageName?.let { put("packageName", it) }
                    request.screenText?.let { put("text", it) }
                    val img = request.image
                    if (img != null && descriptor.supportsImage) {
                        put("imageMime", img.mimeType)
                        put("imageBase64", Base64.getEncoder().encodeToString(img.bytes))
                    }
                },
            )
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
        return root.toString()
    }

    /**
     * Calls signed `POST /session/reset` on the configured webhook bridge to clear server-side
     * multi-turn session memory. Returns true on HTTP 2xx, false otherwise.
     */
    override suspend fun resetRemoteSession(sessionId: String?, clearAll: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val resetUrl = resolveOriginSubPath(config.baseUrl, "/session/reset")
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
            val timestampSec = (nowMs() / 1000L).toString()
            val headers = buildMap {
                put("Content-Type", "application/json; charset=utf-8")
                put("Accept", "application/json")
                put(HEADER_TIMESTAMP, timestampSec)
                if (!secret.isNullOrBlank()) {
                    put(HEADER_SIGNATURE, computeSignature(secret, timestampSec, payloadBytes))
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

    /**
     * Fetches sanitized `GET /capabilities` from the configured webhook bridge without sending screen data.
     */
    suspend fun fetchCapabilities(): JsonObject? = withContext(Dispatchers.IO) {
        val capUrl = resolveOriginSubPath(config.baseUrl, "/capabilities")
        val endpoint = when (val verdict = urlPolicy.validate(capUrl, allowPlaintextLan = config.allowPlaintextLan)) {
            is UrlPolicyResult.Allowed -> verdict.endpoint
            is UrlPolicyResult.Denied -> return@withContext null
        }
        val secret = when (val secRes = CopilotHttpSupport.resolveSecretStrict(config, secretStore)) {
            is SecretResolution.NotConfigured -> null
            is SecretResolution.Resolved -> secRes.secret
            is SecretResolution.Failed -> return@withContext null
        }
        val timestampSec = (nowMs() / 1000L).toString()
        val headers = buildMap {
            put("Accept", "application/json")
            put(HEADER_TIMESTAMP, timestampSec)
            if (!secret.isNullOrBlank()) {
                put(HEADER_SIGNATURE, computeSignature(secret, timestampSec, ByteArray(0)))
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
                if (urlPolicy.isRedirectStatus(status) || status !in 200..299) {
                    return@withCancellableConnection null
                }
                val raw = activeConn.inputStream.use {
                    CopilotHttpSupport.readBoundedBytes(it, 65_536)
                }
                CopilotHttpSupport.json.parseToJsonElement(String(raw, StandardCharsets.UTF_8)).jsonObject
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private fun parseUsage(elem: JsonElement?): Usage? {
        val obj = elem as? JsonObject ?: return null
        val prompt = (obj["promptTokens"] as? JsonPrimitive)?.intOrNull
            ?: (obj["prompt_tokens"] as? JsonPrimitive)?.intOrNull
        val completion = (obj["completionTokens"] as? JsonPrimitive)?.intOrNull
            ?: (obj["completion_tokens"] as? JsonPrimitive)?.intOrNull
        val total = (obj["totalTokens"] as? JsonPrimitive)?.intOrNull
            ?: (obj["total_tokens"] as? JsonPrimitive)?.intOrNull
        if (prompt == null && completion == null && total == null) return null
        return Usage(promptTokens = prompt, completionTokens = completion, totalTokens = total)
    }

    private fun elapsedMs(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val HEADER_TIMESTAMP = "X-PicoCU-Timestamp"
        const val HEADER_SIGNATURE = "X-PicoCU-Signature"

        fun resolveAskUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return trimmed
            return if (parsed.path.isNullOrEmpty() || parsed.path == "/") {
                "$trimmed/ask"
            } else {
                trimmed
            }
        }

        fun resolveOriginSubPath(baseUrl: String, subPath: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            val cleanSub = "/" + subPath.trimStart('/')
            val root = if (trimmed.endsWith("/ask")) trimmed.removeSuffix("/ask") else trimmed
            val parsed = runCatching { URL(root) }.getOrNull() ?: return "$root$cleanSub"
            val portPart = if (parsed.port != -1) ":${parsed.port}" else ""
            val basePath = parsed.path.trimEnd('/')
            return "${parsed.protocol}://${parsed.host}$portPart$basePath$cleanSub"
        }

        fun computeSignature(secret: String, timestampSec: String, bodyBytes: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            mac.update("$timestampSec.".toByteArray(StandardCharsets.UTF_8))
            mac.update(bodyBytes)
            val digest = mac.doFinal()
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                hex.append(String.format("%02x", b.toInt() and 0xFF))
            }
            return "sha256=$hex"
        }
    }
}
