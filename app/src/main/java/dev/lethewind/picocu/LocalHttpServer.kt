package dev.lethewind.picocu

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

data class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
    val bodyFile: File? = null,
    val bodyFileSha256: String? = null,
    val bodyFileSize: Long = 0L,
    val fromLan: Boolean = false,
    val remoteAddress: String? = null,
) {
    fun bodyText(): String = body.toString(StandardCharsets.UTF_8)
}

data class HttpResponse(
    val status: Int,
    val reason: String,
    val contentType: String,
    val body: ByteArray,
    val extraHeaders: Map<String, String> = emptyMap(),
) {
    companion object {
        fun json(status: Int, body: String, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(
                status = status,
                reason = reasonPhrase(status),
                contentType = "application/json; charset=utf-8",
                body = body.toByteArray(StandardCharsets.UTF_8),
                extraHeaders = extraHeaders,
            )

        fun text(status: Int, body: String, extraHeaders: Map<String, String> = emptyMap()): HttpResponse =
            HttpResponse(
                status = status,
                reason = reasonPhrase(status),
                contentType = "text/plain; charset=utf-8",
                body = body.toByteArray(StandardCharsets.UTF_8),
                extraHeaders = extraHeaders,
            )

        fun binary(
            status: Int,
            contentType: String,
            body: ByteArray,
            extraHeaders: Map<String, String> = emptyMap(),
        ): HttpResponse = HttpResponse(
            status = status,
            reason = reasonPhrase(status),
            contentType = contentType,
            body = body,
            extraHeaders = extraHeaders,
        )

        private fun reasonPhrase(status: Int): String = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            408 -> "Request Timeout"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"
            423 -> "Locked"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Status $status"
        }
    }
}

/** Bound failure tracking per listener. Use monotonic time and never retain a credential. */
internal class AuthFailureLimit {
    private data class Window(var failures: Int, var expiresAt: Long)
    private val windows = LinkedHashMap<String, Window>()

    @Synchronized
    fun blocked(peer: String, now: Long): Boolean {
        val window = windows[peer] ?: return false
        if (now >= window.expiresAt) {
            windows.remove(peer)
            return false
        }
        return window.failures >= MAX_FAILURES
    }

    @Synchronized
    fun record(peer: String, now: Long) {
        val window = windows[peer]
        if (window == null || now >= window.expiresAt) {
            if (windows.size >= 256) windows.remove(windows.keys.first())
            windows[peer] = Window(1, now + MINUTE_MS)
        } else if (++window.failures == MAX_FAILURES) {
            window.expiresAt = now + MINUTE_MS
        }
    }

    private companion object {
        const val MAX_FAILURES = 10
        const val MINUTE_MS = 60_000L
    }
}

/**
 * Pure-Kotlin HTTP/1.1 server supporting:
 * 1. Loopback-only mode (allowLan = false): binds 127.0.0.1 and rejects non-loopback peers.
 * 2. Authenticated LAN mode (allowLan = true): binds 0.0.0.0 and restricts peers to RFC1918/loopback.
 * 3. DNS-rebinding & CSRF protection on ALL listeners: strict Host validation + Origin / cross-site Referer rejection.
 * 4. Bearer token authentication on ALL routes except GET /v1/ping whenever allowLan or authValidator is set.
 * 5. Per-connection SupervisorJob + Throwable isolation, concurrency cap semaphore, and header read deadline.
 * 6. Streaming file upload (up to 200 MiB) with on-the-fly SHA-256 verification for /v1/install.
 */
class LocalHttpServer(
    val port: Int = DEFAULT_PORT,
    val allowLan: Boolean = false,
    private val authValidator: ((String?) -> Boolean)? = null,
    private val peerValidator: ((InetAddress?) -> Boolean)? = null,
    private val streamingPaths: Set<String> = setOf("/v1/install"),
    private val maxStreamingBodyBytes: Long = MAX_STREAMING_BODY_BYTES,
    private val maxConcurrentConnections: Int = DEFAULT_MAX_CONCURRENT_CONNECTIONS,
    private val headerReadTimeoutMs: Long = HEADER_READ_TIMEOUT_MS,
    private val responseWriteTimeoutMs: Long = RESPONSE_WRITE_TIMEOUT_MS,
    private val tempDirProvider: () -> File = { File(System.getProperty("java.io.tmpdir") ?: "/tmp") },
    private val serviceVersion: String = BuildConfig.VERSION_NAME,
    private val acceptBackoffMs: Long = ACCEPT_RETRY_BACKOFF_MS,
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
    private val builtInRouteFallback: (suspend (HttpRequest) -> HttpResponse?)? = null,
    private val handler: suspend (HttpRequest) -> HttpResponse,
) {
    private var scope: CoroutineScope? = null
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val connectionSemaphore = Semaphore(maxConcurrentConnections.coerceAtLeast(1), true)
    private val peerConnections = mutableMapOf<InetAddress, Int>()
    private val authLimit = AuthFailureLimit()

    private fun acquireConnection(peer: InetAddress): Boolean = synchronized(peerConnections) {
        val count = peerConnections[peer] ?: 0
        if (count >= 8 || !connectionSemaphore.tryAcquire()) return false
        peerConnections[peer] = count + 1
        true
    }

    private fun releaseConnection(peer: InetAddress) = synchronized(peerConnections) {
        val remaining = peerConnections.getValue(peer) - 1
        if (remaining == 0) peerConnections.remove(peer) else peerConnections[peer] = remaining
        connectionSemaphore.release()
    }

    private val enforceAuth: Boolean
        get() = allowLan || authValidator != null

    @Volatile
    private var stopping: Boolean = false

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start() {
        if (isRunning) return
        val bindAddr = if (allowLan) {
            InetAddress.getByName("0.0.0.0")
        } else {
            InetAddress.getByName("127.0.0.1")
        }
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(bindAddr, port), 32)
        } catch (t: Throwable) {
            runCatching { ss.close() }
            throw t
        }
        serverSocket = ss
        stopping = false
        val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
            logger("Uncaught HTTP server coroutine error", throwable)
        }
        val srvScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
        scope = srvScope
        isRunning = true

        acceptJob = srvScope.launch {
            try {
                supervisorScope {
                    while (isActive && !stopping && !ss.isClosed) {
                        val client = try {
                            ss.accept()
                        } catch (e: SocketException) {
                            if (stopping || ss.isClosed) {
                                break
                            }
                            logger("ServerSocket accept SocketException; backing off", e)
                            delay(acceptBackoffMs)
                            continue
                        } catch (e: IOException) {
                            if (stopping || ss.isClosed) {
                                break
                            }
                            logger("ServerSocket accept IOException; backing off", e)
                            delay(acceptBackoffMs)
                            continue
                        } catch (t: Throwable) {
                            if (stopping || ss.isClosed) {
                                break
                            }
                            logger("ServerSocket accept unexpected error; backing off", t)
                            delay(acceptBackoffMs)
                            continue
                        }

                        val peer = client.inetAddress
                        if (!acquireConnection(peer)) {
                            // Reject immediately when at max concurrency without spawning unbounded coroutines
                            runCatching {
                                client.soTimeout = REJECT_SOCKET_TIMEOUT_MS
                                writeResponse(
                                    client.getOutputStream(),
                                    HttpResponse.json(
                                        503,
                                        """{"ok":false,"error":"Too many concurrent connections","errorCode":"SERVER_BUSY"}""",
                                    ),
                                )
                            }
                            runCatching { client.close() }
                            continue
                        }

                        try {
                            // Inside supervisorScope: each client coroutine is supervised and isolated
                            launch {
                                try {
                                    handleClient(client)
                                } catch (t: Throwable) {
                                    logger("Client handler error", t)
                                }
                            }.invokeOnCompletion {
                                runCatching { client.close() }
                                releaseConnection(peer)
                            }
                        } catch (t: Throwable) {
                            releaseConnection(peer)
                            runCatching { client.close() }
                            logger("Failed to launch client coroutine", t)
                        }
                    }
                }
            } finally {
                isRunning = false
            }
        }
    }

    fun stop() {
        stopping = true
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        scope?.cancel()
        scope = null
    }

    private fun isPeerAllowed(remote: InetAddress?): Boolean {
        if (peerValidator != null) return peerValidator.invoke(remote)
        return if (allowLan) {
            LanAuthManager.isRfc1918OrLoopback(remote)
        } else {
            remote != null && remote.isLoopbackAddress
        }
    }

    private suspend fun handleClient(socket: Socket) {
        var streamedFile: File? = null
        try {
            socket.use { s ->
                s.soTimeout = SOCKET_TIMEOUT_MS
                val remote = s.inetAddress
                val output = s.getOutputStream()
                if (!isPeerAllowed(remote)) {
                    val msg = if (allowLan) "RFC1918 private LAN only" else "Loopback only"
                    writeResponse(
                        output,
                        HttpResponse.json(403, """{"ok":false,"error":"$msg"}"""),
                    )
                    return
                }

                val input = BufferedInputStream(s.getInputStream(), STREAM_BUFFER_BYTES)
                val parsedHead = try {
                    parseRequestHead(s, input, headerReadTimeoutMs)
                } catch (e: RequestTimeoutException) {
                    writeResponse(
                        output,
                        HttpResponse.json(408, """{"ok":false,"error":"${escapeJson(e.message ?: "Request header timeout")}","errorCode":"HEADER_TIMEOUT"}"""),
                    )
                    return
                } catch (e: BadRequestException) {
                    writeResponse(output, HttpResponse.json(400, """{"ok":false,"error":"${escapeJson(e.message ?: "Bad request")}"}"""))
                    return
                } catch (_: Throwable) {
                    return
                } ?: return

                // Restore standard socket timeout after headers finish
                runCatching { s.soTimeout = SOCKET_TIMEOUT_MS }

                // Enforce DNS-rebinding & CSRF protection on ALL listeners (loopback and LAN)
                val securityError = validateRequestSecurityHeaders(parsedHead.headers, allowLan)
                if (securityError != null) {
                    writeResponse(
                        output,
                        HttpResponse.json(
                            403,
                            """{"ok":false,"error":"${escapeJson(securityError.second)}","errorCode":"${escapeJson(securityError.first)}"}""",
                        ),
                    )
                    return
                }

                // Unauthenticated health probe on GET /v1/ping
                if (parsedHead.method == "GET" && parsedHead.path == "/v1/ping") {
                    val body = """{"ok":true,"service":"picocu","version":"${escapeJson(serviceVersion)}","authRequired":$enforceAuth}"""
                    writeResponse(output, HttpResponse.json(200, body))
                    return
                }

                // Enforce Bearer token authentication BEFORE reading any request body
                if (enforceAuth) {
                    val peer = remote.hostAddress.orEmpty()
                    if (authLimit.blocked(peer, System.nanoTime() / 1_000_000)) {
                        writeResponse(output, HttpResponse.json(
                            429,
                            """{"ok":false,"errorCode":"AUTH_RATE_LIMITED","error":"Too many authentication failures"}""",
                            extraHeaders = mapOf("Retry-After" to "60"),
                        ))
                        return
                    }
                    val authorized = authValidator?.invoke(parsedHead.headers["authorization"]) == true
                    if (!authorized) {
                        authLimit.record(peer, System.nanoTime() / 1_000_000)
                        writeResponse(
                            output,
                            HttpResponse.json(
                                401,
                                """{"ok":false,"error":"Unauthorized"}""",
                                extraHeaders = mapOf("WWW-Authenticate" to """Bearer realm="picocu""""),
                            ),
                        )
                        return
                    }
                }

                val isStreaming = parsedHead.method in setOf("POST", "PUT") && parsedHead.path in streamingPaths
                if (!isStreaming && (parsedHead.headers["content-length"]?.toLongOrNull() ?: 0L) > 0L) {
                    val mediaType = parsedHead.headers["content-type"]?.substringBefore(';')?.trim()
                    if (!mediaType.equals("application/json", ignoreCase = true)) {
                        writeResponse(output, HttpResponse.json(
                            415, """{"ok":false,"errorCode":"UNSUPPORTED_MEDIA_TYPE","error":"Expected application/json"}""",
                        ))
                        return
                    }
                }
                val req = try {
                    if (isStreaming) {
                        s.soTimeout = STREAM_SOCKET_TIMEOUT_MS
                        readStreamingRequest(parsedHead, input, output, remote?.hostAddress)
                    } else {
                        readBufferedRequest(parsedHead, input, output, remote?.hostAddress)
                    }
                } catch (e: PayloadTooLargeException) {
                    writeResponse(output, HttpResponse.json(413, """{"ok":false,"error":"${escapeJson(e.message ?: "Payload too large")}"}"""))
                    return
                } catch (e: Sha256MismatchException) {
                    writeResponse(
                        output,
                        HttpResponse.json(
                            400,
                            """{"ok":false,"error":"SHA-256 mismatch","errorCode":"SHA256_MISMATCH","expectedSha256":"${escapeJson(e.expected)}","actualSha256":"${escapeJson(e.actual)}"}""",
                        ),
                    )
                    return
                } catch (e: BadRequestException) {
                    writeResponse(output, HttpResponse.json(400, """{"ok":false,"error":"${escapeJson(e.message ?: "Bad request")}"}"""))
                    return
                } catch (_: Throwable) {
                    return
                }
                streamedFile = req.bodyFile

                val resp = try {
                    val primary = handler(req)
                    if (primary.status == 404 && BuiltInWirelessRoutes.isSupportedPath(req.path)) {
                        builtInRouteFallback?.invoke(req)
                            ?: BuiltInWirelessRoutes.handleWithActiveService(req)
                            ?: primary
                    } else {
                        primary
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    HttpResponse.json(
                        500,
                        """{"ok":false,"error":"${escapeJson("${t.javaClass.simpleName}: ${t.message}")}"}""",
                    )
                }
                writeResponseWithWatchdog(s, output, resp)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            logger("Client connection terminated with error", t)
        } finally {
            val fileToClean = streamedFile
            if (fileToClean != null && fileToClean.exists()) {
                runCatching { fileToClean.delete() }
            }
        }
    }

    private data class RequestHead(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
    )

    private fun parseRequestHead(socket: Socket, input: BufferedInputStream, totalTimeoutMs: Long): RequestHead? {
        val deadlineMs = System.currentTimeMillis() + totalTimeoutMs.coerceAtLeast(100L)
        val requestLine = readLineCrlf(socket, input, deadlineMs) ?: return null
        if (requestLine.isEmpty()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw BadRequestException("Malformed request line")
        val method = parts[0].uppercase()
        val rawTarget = parts[1]

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        var headerBytes = requestLine.toByteArray().size + 2
        while (true) {
            val line = readLineCrlf(socket, input, deadlineMs) ?: break
            if (line.isEmpty()) break
            headerBytes += line.toByteArray().size + 2
            if (headerBytes > 32 * 1024) throw BadRequestException("Headers too large")
            if (++headerCount > MAX_HEADERS) throw BadRequestException("Too many headers")
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                if (key in headers && key in setOf("host", "authorization", "content-type", "content-length")) {
                    throw BadRequestException("Duplicate request header")
                }
                headers[key] = value
            }
        }

        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryStr = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""
        val query = parseQueryString(queryStr)

        return RequestHead(
            method = method,
            path = path,
            query = query,
            headers = headers,
        )
    }

    private fun maybeSend100Continue(headers: Map<String, String>, output: OutputStream) {
        if (headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            try {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            } catch (_: IOException) {
                // Client closed early; subsequent read will fail cleanly
            }
        }
    }

    private fun readBufferedRequest(
        head: RequestHead,
        input: BufferedInputStream,
        output: OutputStream,
        remoteAddress: String?,
    ): HttpRequest {
        val contentLengthRaw = head.headers["content-length"]
        val contentLength = if (contentLengthRaw == null) {
            0
        } else {
            val parsed = contentLengthRaw.toLongOrNull()
                ?: throw BadRequestException("Invalid Content-Length")
            if (parsed < 0) throw BadRequestException("Negative Content-Length")
            if (parsed > MAX_BODY_BYTES) throw PayloadTooLargeException("Body exceeds $MAX_BODY_BYTES bytes")
            parsed.toInt()
        }

        if (contentLength > 0) {
            maybeSend100Continue(head.headers, output)
        }

        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(buf, offset, contentLength - offset)
                if (read <= 0) throw BadRequestException("Unexpected EOF while reading body")
                offset += read
            }
            buf
        } else {
            ByteArray(0)
        }

        return HttpRequest(
            method = head.method,
            path = head.path,
            query = head.query,
            headers = head.headers,
            body = body,
            fromLan = allowLan,
            remoteAddress = remoteAddress,
        )
    }

    private fun readStreamingRequest(
        head: RequestHead,
        input: BufferedInputStream,
        output: OutputStream,
        remoteAddress: String?,
    ): HttpRequest {
        val contentLengthStr = head.headers["content-length"]
            ?: throw BadRequestException("Content-Length header is required for streaming upload")
        val contentLength = contentLengthStr.toLongOrNull()
            ?: throw BadRequestException("Invalid Content-Length")
        if (contentLength <= 0L) throw BadRequestException("Empty upload body")
        if (contentLength > maxStreamingBodyBytes) {
            throw PayloadTooLargeException("Upload exceeds $maxStreamingBodyBytes bytes")
        }

        val expectedSha = head.headers["x-sha256"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (expectedSha != null && !isHexSha256(expectedSha)) {
            throw BadRequestException("Invalid X-Sha256 header format")
        }

        val uploadDir = File(tempDirProvider(), UPLOAD_TEMP_DIR_NAME).apply { mkdirs() }
        val tempFile = File(uploadDir, "upload_${UUID.randomUUID()}.apk")

        maybeSend100Continue(head.headers, output)

        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = contentLength
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        try {
            FileOutputStream(tempFile).use { fos ->
                while (remaining > 0L) {
                    val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                    val n = input.read(buffer, 0, toRead)
                    if (n <= 0) throw BadRequestException("Unexpected EOF while streaming upload")
                    fos.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    remaining -= n.toLong()
                }
                fos.flush()
            }
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }

        val actualSha = bytesToHex(digest.digest())
        if (expectedSha != null && !MessageDigest.isEqual(
                expectedSha.toByteArray(StandardCharsets.US_ASCII),
                actualSha.toByteArray(StandardCharsets.US_ASCII),
            )
        ) {
            runCatching { tempFile.delete() }
            throw Sha256MismatchException(expectedSha, actualSha)
        }

        return HttpRequest(
            method = head.method,
            path = head.path,
            query = head.query,
            headers = head.headers,
            body = ByteArray(0),
            bodyFile = tempFile,
            bodyFileSha256 = actualSha,
            bodyFileSize = contentLength,
            fromLan = allowLan,
            remoteAddress = remoteAddress,
        )
    }

    private fun readLineCrlf(socket: Socket, input: BufferedInputStream, deadlineMs: Long): String? {
        val baos = ByteArrayOutputStream(128)
        var gotAny = false
        while (true) {
            val remainingMs = deadlineMs - System.currentTimeMillis()
            if (remainingMs <= 0L) {
                throw RequestTimeoutException("Timed out reading HTTP request headers")
            }
            socket.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val b = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                throw RequestTimeoutException("Timed out reading HTTP request headers")
            }
            if (b == -1) {
                return if (gotAny) baos.toString(StandardCharsets.UTF_8.name()) else null
            }
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (baos.size() >= MAX_LINE_BYTES) throw BadRequestException("Header line too long")
                baos.write(b)
            }
        }
        return baos.toString(StandardCharsets.UTF_8.name())
    }

    private fun writeResponseWithWatchdog(socket: Socket, out: OutputStream, response: HttpResponse): Boolean {
        val writeDone = AtomicBoolean(false)
        val timeoutMs = responseWriteTimeoutMs.coerceAtLeast(50L)
        val watchdog = scope?.launch(Dispatchers.Default) {
            delay(timeoutMs)
            if (!writeDone.get()) {
                logger("Response write watchdog fired after ${timeoutMs}ms; closing slow client socket", null)
                runCatching { socket.close() }
            }
        }
        return try {
            writeResponse(out, response)
        } finally {
            writeDone.set(true)
            watchdog?.cancel()
        }
    }

    private fun writeResponse(out: OutputStream, response: HttpResponse): Boolean {
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason).append("\r\n")
        sb.append("Content-Type: ").append(response.contentType).append("\r\n")
        sb.append("Content-Length: ").append(response.body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in response.extraHeaders) {
            val safeKey = k.replace("\r", "").replace("\n", "")
            val safeVal = v.replace("\r", "").replace("\n", "")
            sb.append(safeKey).append(": ").append(safeVal).append("\r\n")
        }
        sb.append("\r\n")
        return try {
            out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
            out.write(response.body)
            out.flush()
            true
        } catch (_: SocketException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    private class BadRequestException(msg: String) : Exception(msg)
    private class RequestTimeoutException(msg: String) : Exception(msg)
    private class PayloadTooLargeException(msg: String) : Exception(msg)
    private class Sha256MismatchException(val expected: String, val actual: String) : Exception("SHA-256 mismatch")

    companion object {
        const val DEFAULT_PORT = 18765
        const val MAX_STREAMING_BODY_BYTES = 200L * 1024L * 1024L
        const val DEFAULT_MAX_CONCURRENT_CONNECTIONS = 16
        const val HEADER_READ_TIMEOUT_MS = 5_000L
        const val RESPONSE_WRITE_TIMEOUT_MS = 15_000L
        const val ACCEPT_RETRY_BACKOFF_MS = 200L
        const val UPLOAD_TEMP_DIR_NAME = "picocu_uploads"
        private const val SOCKET_TIMEOUT_MS = 30_000
        private const val REJECT_SOCKET_TIMEOUT_MS = 500
        private const val STREAM_SOCKET_TIMEOUT_MS = 120_000
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MAX_HEADERS = 64
        private const val MAX_LINE_BYTES = 8192
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024

        /**
         * Cleans leftover temporary upload files on startup.
         */
        fun cleanUploadTempDir(baseDir: File): Int {
            val dir = File(baseDir, UPLOAD_TEMP_DIR_NAME)
            if (!dir.isDirectory) return 0
            var deleted = 0
            dir.listFiles()?.forEach { f ->
                if (runCatching { f.deleteRecursively() }.getOrDefault(false)) {
                    deleted++
                }
            }
            return deleted
        }

        /**
         * Validates Host, Origin, Referer, and Sec-Fetch-Site headers against
         * DNS rebinding and cross-site browser requests.
         * Returns null when valid, or (errorCode, message) when rejected (403).
         */
        fun validateRequestSecurityHeaders(
            headers: Map<String, String>,
            allowLan: Boolean,
        ): Pair<String, String>? {
            val origin = headers["origin"]?.trim()
            if (!origin.isNullOrEmpty()) {
                return "FORBIDDEN_ORIGIN" to "Browser cross-origin requests (Origin header) are forbidden"
            }

            val fetchSite = headers["sec-fetch-site"]?.trim()?.lowercase()
            if (fetchSite == "cross-site") {
                return "FORBIDDEN_CROSS_SITE" to "Cross-site requests are forbidden"
            }

            val hostHeader = headers["host"]?.trim()
            if (hostHeader.isNullOrEmpty()) {
                return "INVALID_HOST" to "Missing Host header"
            }
            val parsedHost = parseHostHeader(hostHeader)
                ?: return "INVALID_HOST" to "Malformed Host header"
            if (!isAllowedHostLiteral(parsedHost.first, allowLan)) {
                return "FORBIDDEN_HOST" to "Disallowed Host header"
            }

            val referer = headers["referer"]?.trim()
            if (!referer.isNullOrEmpty()) {
                val uri = runCatching { URI(referer) }.getOrNull()
                    ?: return "FORBIDDEN_REFERER" to "Invalid Referer header"
                val scheme = uri.scheme?.lowercase()
                val refHost = uri.host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]")
                if ((scheme != "http" && scheme != "https") || refHost.isNullOrEmpty()) {
                    return "FORBIDDEN_REFERER" to "Invalid Referer origin"
                }
                if (!isAllowedHostLiteral(refHost, allowLan) || refHost != parsedHost.first) {
                    return "FORBIDDEN_REFERER" to "Cross-site Referer is forbidden"
                }
                val refPort = if (uri.port > 0) uri.port else null
                if (parsedHost.second != null && refPort != null && parsedHost.second != refPort) {
                    return "FORBIDDEN_REFERER" to "Cross-port Referer is forbidden"
                }
            }

            return null
        }

        /**
         * Parses an HTTP Host header into (normalizedHost, optionalPort) without DNS lookups.
         */
        fun parseHostHeader(raw: String): Pair<String, Int?>? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it == '/' || it == '\\' || it == '@' }) {
                return null
            }
            val hostPart: String
            val portStr: String?
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close <= 1) return null
                hostPart = trimmed.substring(1, close).lowercase()
                val rest = trimmed.substring(close + 1)
                portStr = when {
                    rest.isEmpty() -> null
                    rest.startsWith(":") -> rest.substring(1)
                    else -> return null
                }
            } else {
                val firstColon = trimmed.indexOf(':')
                val lastColon = trimmed.lastIndexOf(':')
                if (firstColon != lastColon) {
                    // Unbracketed IPv6 is invalid in HTTP Host header
                    return null
                }
                if (firstColon > 0) {
                    hostPart = trimmed.substring(0, firstColon).lowercase()
                    portStr = trimmed.substring(firstColon + 1)
                } else if (firstColon == 0) {
                    return null
                } else {
                    hostPart = trimmed.lowercase()
                    portStr = null
                }
            }

            val port = if (portStr != null) {
                val p = portStr.toIntOrNull() ?: return null
                if (p !in 1..65535) return null
                p
            } else {
                null
            }
            return hostPart to port
        }

        /**
         * Strictly checks literal host string without performing DNS lookups.
         */
        fun isAllowedHostLiteral(host: String, allowLan: Boolean): Boolean {
            val lower = host.lowercase()
            if (lower == "localhost" || lower == "::1" || lower == "0:0:0:0:0:0:0:1") {
                return true
            }
            val ipv4 = parseIpv4Literal(lower) ?: return false
            val b0 = ipv4[0].toInt() and 0xFF
            return if (allowLan) {
                LanAuthManager.isRfc1918OrLoopbackIpv4(ipv4)
            } else {
                b0 == 127
            }
        }

        private fun parseIpv4Literal(s: String): ByteArray? {
            val parts = s.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v.toByte()
            }
            return out
        }

        fun parseQueryString(queryStr: String): Map<String, String> {
            if (queryStr.isBlank()) return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (pair in queryStr.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
                val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
                val key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8.name())
                val value = URLDecoder.decode(rawVal, StandardCharsets.UTF_8.name())
                out[key] = value
            }
            return out
        }

        fun bytesToHex(bytes: ByteArray): String {
            val hex = "0123456789abcdef"
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = hex[v ushr 4]
                out[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(out)
        }

        private fun isHexSha256(s: String): Boolean {
            if (s.length != 64) return false
            return s.all { (it in '0'..'9') || (it in 'a'..'f') }
        }

        private fun escapeJson(s: String): String = buildString(s.length + 8) {
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
        }
    }
}

/**
 * Pure-Kotlin snapshot of system clipboard contents, decoupled from Android framework for JVM unit testing.
 */
data class ClipboardEntrySnapshot(
    val hasText: Boolean,
    val text: String = "",
    val label: String? = null,
    val isSensitive: Boolean = false,
    val ok: Boolean = true,
    val errorCode: String? = null,
    val detail: String? = null,
    /** Lightweight non-sensitive boolean diagnostics (never holds clipboard content). */
    val hasPrimaryClip: Boolean? = null,
    val descriptionPresent: Boolean? = null,
    val windowFocused: Boolean? = null,
)

/**
 * Abstraction over system clipboard read/write so `GET/POST /v1/clipboard` can be unit-tested on JVM
 * and safely executed on Android's main Looper on device.
 */
interface ClipboardGateway {
    suspend fun readPrimaryText(): ClipboardEntrySnapshot
    suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean): Boolean
    suspend fun writePrimaryText(
        text: String,
        label: String,
        sensitive: Boolean,
        canCommit: () -> Boolean,
    ): Boolean = if (canCommit()) writePrimaryText(text, label, sensitive) else false
}

/**
 * Security & redaction policy for controlled wireless clipboard sync (`GET/POST /v1/clipboard`).
 *
 * Guarantees:
 * - Reads obey a bounded length limit (default 4096 chars, hard max 16384 chars).
 * - Clipboard items flagged with `EXTRA_IS_SENSITIVE` are strictly masked (`[REDACTED_SENSITIVE]`).
 * - Sensitive token/credential patterns (Bearer, API keys, unquoted/quoted/JSON password=/secret=, JWTs)
 *   are redacted in BOTH text and label.
 * - Writes enforce a 64 KiB UTF-8 byte cap, strip NUL bytes, and attach `EXTRA_IS_SENSITIVE` when `sensitive=true`.
 */
object ClipboardSyncPolicy {
    const val EXTRA_IS_SENSITIVE_KEY: String = "android.content.extra.IS_SENSITIVE"
    const val DEFAULT_READ_MAX_LENGTH: Int = 4096
    const val HARD_READ_MAX_LENGTH: Int = 16_384
    const val MAX_LABEL_LENGTH: Int = 256
    const val MAX_WRITE_BYTES: Int = 64 * 1024
    const val REDACTED_SENSITIVE_CLIP: String = "[REDACTED_SENSITIVE]"
    const val REDACTED_PLACEHOLDER: String = "[REDACTED]"

    private val bearerRegex = Regex("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]{8,}")
    private val kvEscapedDoubleQuotedSecretRegex = Regex(
        "(?i)((?:\\\\+\"|[\"'])?(?:api[_-]?key|x-api-key|secret|token|password|passwd|pwd|otp|pin)(?:\\\\+\"|[\"'])?\\s*[:=]\\s*(\\\\+\"))((?:\\\\{3}\"|\\\\{2}|\\\\[^\"\\r\\n]|[^\"\\\\\\r\\n])+)(\\2)",
    )
    private val kvDoubleQuotedSecretRegex = Regex(
        "(?i)([\"']?(?:api[_-]?key|x-api-key|secret|token|password|passwd|pwd|otp|pin)[\"']?\\s*[:=]\\s*\")((?:\\\\.|[^\"\\r\\n])+)(\")",
    )
    private val kvSingleQuotedSecretRegex = Regex(
        "(?i)([\"']?(?:api[_-]?key|x-api-key|secret|token|password|passwd|pwd|otp|pin)[\"']?\\s*[:=]\\s*')((?:\\\\.|[^'\\r\\n])+)(')",
    )
    private val kvSecretRegex = Regex(
        "(?i)([\"']?(?:api[_-]?key|x-api-key|secret|token|password|passwd|pwd|otp|pin)[\"']?\\s*[:=]\\s*)([^\\s,;\"'\\\\\\}\\]\\)]+)",
    )
    private val keyTokenRegex = Regex("\\b(?:sk-[A-Za-z0-9_-]{12,}|sk-ant-[A-Za-z0-9_-]{12,}|ghp_[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,})\\b")
    private val jwtRegex = Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b")
    private val ctrlRegex = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]")

    fun redactPatterns(raw: String): Pair<String, Boolean> {
        val afterBearer = bearerRegex.replace(raw, "$1$REDACTED_PLACEHOLDER")
        val afterEscapedQ = kvEscapedDoubleQuotedSecretRegex.replace(afterBearer, "$1$REDACTED_PLACEHOLDER$4")
        val afterDoubleQ = kvDoubleQuotedSecretRegex.replace(afterEscapedQ, "$1$REDACTED_PLACEHOLDER$3")
        val afterSingleQ = kvSingleQuotedSecretRegex.replace(afterDoubleQ, "$1$REDACTED_PLACEHOLDER$3")
        val afterKv = kvSecretRegex.replace(afterSingleQ, "$1$REDACTED_PLACEHOLDER")
        val afterKey = keyTokenRegex.replace(afterKv, REDACTED_PLACEHOLDER)
        val afterJwt = jwtRegex.replace(afterKey, REDACTED_PLACEHOLDER)
        return afterJwt to (afterJwt != raw)
    }

    fun sanitizeLabel(label: String?, redact: Boolean = true): Pair<String?, Boolean> {
        if (label == null) return null to false
        val cleaned = ctrlRegex.replace(label, "")
        val (processed, changed) = if (redact) redactPatterns(cleaned) else (cleaned to false)
        val bounded = if (processed.length > MAX_LABEL_LENGTH) processed.take(MAX_LABEL_LENGTH) else processed
        return bounded to changed
    }

    fun sanitizeForRead(
        snapshot: ClipboardEntrySnapshot,
        maxLength: Int = DEFAULT_READ_MAX_LENGTH,
        redactSensitive: Boolean = true,
    ): ClipboardReadResponse {
        val (safeLabel, labelRedacted) = sanitizeLabel(
            snapshot.label,
            redact = redactSensitive || snapshot.isSensitive,
        )

        if (!snapshot.ok) {
            return ClipboardReadResponse(
                ok = false,
                hasText = false,
                text = "",
                originalLength = 0,
                truncated = false,
                redacted = labelRedacted,
                sensitive = snapshot.isSensitive,
                label = safeLabel,
                detail = snapshot.detail,
                errorCode = snapshot.errorCode ?: "CLIPBOARD_READ_FAILED",
                hasPrimaryClip = snapshot.hasPrimaryClip,
                descriptionPresent = snapshot.descriptionPresent,
                windowFocused = snapshot.windowFocused,
            )
        }

        if (!snapshot.hasText) {
            return ClipboardReadResponse(
                ok = true,
                hasText = false,
                text = "",
                originalLength = 0,
                truncated = false,
                redacted = labelRedacted,
                sensitive = snapshot.isSensitive,
                label = safeLabel,
                detail = snapshot.detail,
                errorCode = snapshot.errorCode,
                hasPrimaryClip = snapshot.hasPrimaryClip,
                descriptionPresent = snapshot.descriptionPresent,
                windowFocused = snapshot.windowFocused,
            )
        }

        if (snapshot.isSensitive) {
            return ClipboardReadResponse(
                ok = true,
                hasText = true,
                text = REDACTED_SENSITIVE_CLIP,
                originalLength = snapshot.text.length,
                truncated = false,
                redacted = true,
                sensitive = true,
                label = safeLabel,
                detail = snapshot.detail,
                hasPrimaryClip = snapshot.hasPrimaryClip,
                descriptionPresent = snapshot.descriptionPresent,
                windowFocused = snapshot.windowFocused,
            )
        }

        val cleaned = ctrlRegex.replace(snapshot.text, "")
        val originalLen = cleaned.length
        var processed = cleaned
        var textRedacted = false
        if (redactSensitive) {
            val (redactedText, changed) = redactPatterns(processed)
            if (changed) {
                textRedacted = true
                processed = redactedText
            }
        }

        val effectiveMax = maxLength.coerceIn(1, HARD_READ_MAX_LENGTH)
        val truncated = processed.length > effectiveMax
        val finalText = if (truncated) processed.take(effectiveMax) else processed

        return ClipboardReadResponse(
            ok = true,
            hasText = true,
            text = finalText,
            originalLength = originalLen,
            truncated = truncated,
            redacted = textRedacted || labelRedacted,
            sensitive = false,
            label = safeLabel,
            detail = snapshot.detail,
            hasPrimaryClip = snapshot.hasPrimaryClip,
            descriptionPresent = snapshot.descriptionPresent,
            windowFocused = snapshot.windowFocused,
        )
    }

    fun validateAndSanitizeWrite(req: ClipboardWriteRequest): Pair<String?, String> {
        val cleaned = req.text.replace("\u0000", "")
        val byteLen = cleaned.toByteArray(StandardCharsets.UTF_8).size
        if (byteLen > MAX_WRITE_BYTES) {
            return "Clipboard payload ($byteLen bytes) exceeds $MAX_WRITE_BYTES byte limit" to ""
        }
        return null to cleaned
    }
}

/**
 * Pure-Kotlin route handlers for `POST /v1/wait_stable` and `GET/POST /v1/clipboard`.
 * Enforces EmergencyStop (423) and fail-closed SensitiveScreenGuard (403) on every operation.
 */
object BuiltInWirelessRoutes {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun isSupportedPath(path: String): Boolean = path == "/v1/wait_stable" ||
        path == "/wait_stable" ||
        path == "/v1/clipboard" ||
        path == "/clipboard"

    private fun emergencyStoppedResponse(epoch: Long, reason: String?): HttpResponse =
        HttpResponse.json(
            423,
            json.encodeToString(
                ErrorResponse(
                    error = "Remote control locked by emergency stop (epoch=$epoch, reason=${reason ?: "STOPPED"}); resume locally on headset",
                    code = 423,
                    errorCode = "EMERGENCY_STOPPED",
                    retryable = false,
                ),
            ),
        )

    private fun sensitiveBlockedResponse(ruleId: String): HttpResponse =
        HttpResponse.json(
            403,
            json.encodeToString(
                ErrorResponse(
                    error = "Blocked by SensitiveScreenGuard (rule=$ruleId)",
                    code = 403,
                    errorCode = "SENSITIVE_SCREEN_BLOCKED",
                    ruleId = ruleId,
                    retryable = false,
                ),
            ),
        )

    private fun clipboardReadFailureStatus(errorCode: String?): Int = when (errorCode) {
        "CLIPBOARD_ACCESS_DENIED" -> 403
        "CLIPBOARD_UNSUPPORTED_URI_ITEM" -> 422
        "CLIPBOARD_READ_TIMEOUT" -> 504
        "CLIPBOARD_BACKGROUND_RESTRICTED",
        "CLIPBOARD_SERVICE_UNAVAILABLE",
        "CLIPBOARD_MAIN_THREAD_UNAVAILABLE",
        -> 503
        else -> 500
    }

    suspend fun handleWaitStable(
        req: HttpRequest,
        pollTree: suspend (WaitStableRequest) -> WaitStablePollOutcome,
        nowMs: () -> Long = { WaitStableEngine.monotonicNowMs() },
        sleepFn: (suspend (Long) -> Unit)? = null,
        stopEpochProvider: (() -> Long)? = null,
        onCommitFinal: (suspend (WaitStableRequest) -> WaitStablePollOutcome)? = null,
    ): HttpResponse {
        if (req.method != "POST") {
            return HttpResponse.json(405, json.encodeToString(ErrorResponse(error = "Method not allowed; use POST", code = 405)))
        }
        val rawBody = req.bodyText().trim()
        val parsedReq = if (rawBody.isEmpty()) {
            WaitStableRequest()
        } else {
            try {
                json.decodeFromString<WaitStableRequest>(rawBody)
            } catch (t: Throwable) {
                return HttpResponse.json(
                    400,
                    json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}", code = 400, errorCode = "INVALID_JSON")),
                )
            }
        }
        return when (
            val res = WaitStableEngine.awaitStable(
                req = parsedReq,
                pollTree = { pollTree(parsedReq) },
                nowMs = nowMs,
                sleepFn = sleepFn,
                stopEpochProvider = stopEpochProvider,
                onCommitFinal = onCommitFinal?.let { cb -> { cb(parsedReq) } },
            )
        ) {
            is WaitStableResult.Stopped -> emergencyStoppedResponse(res.epoch, res.reason)
            is WaitStableResult.Denied -> sensitiveBlockedResponse(res.ruleId)
            is WaitStableResult.Done -> HttpResponse.json(res.httpStatus, json.encodeToString(res.response))
        }
    }

    suspend fun handleClipboard(
        req: HttpRequest,
        gateway: ClipboardGateway,
        emergencyStopManager: EmergencyStopManager,
        sensitiveGuardCheck: (() -> GuardVerdict)? = null,
        actionGate: ActionGate? = null,
        source: String = if (req.fromLan) "LAN" else "LOOPBACK",
        windowsProvider: (() -> List<WindowFacts>)? = null,
        deviceProvider: (() -> DeviceFacts)? = null,
        sensitiveScreenGuard: SensitiveScreenGuard? = null,
    ): HttpResponse {
        fun evaluateFailClosedGuard(): GuardVerdict = try {
            when {
                sensitiveGuardCheck != null -> sensitiveGuardCheck()
                sensitiveScreenGuard != null && windowsProvider != null && deviceProvider != null ->
                    sensitiveScreenGuard.evaluateClipboardAccess(windowsProvider, deviceProvider)
                else -> GuardVerdict.Allow
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            GuardVerdict.Deny(SensitiveScreenGuard.RULE_INTERNAL_ERROR, "Clipboard guard evaluation error (fail-closed)")
        }

        return when (req.method) {
            "GET" -> {
                val maxLen = req.query["maxLength"]?.toIntOrNull()
                    ?: req.query["max_length"]?.toIntOrNull()
                    ?: ClipboardSyncPolicy.DEFAULT_READ_MAX_LENGTH
                // Always enforce sensitive pattern redaction over HTTP (never allow ?redact=false bypass)
                val executeRead: suspend () -> ClipboardReadResponse = {
                    val snap = gateway.readPrimaryText()
                    ClipboardSyncPolicy.sanitizeForRead(snap, maxLength = maxLen, redactSensitive = true)
                }
                val resp = if (actionGate != null && windowsProvider != null && deviceProvider != null) {
                    when (
                        val gate = actionGate.run(
                            operationName = "clipboard:read",
                            isWriteControl = false,
                            source = source,
                            guardRequest = GuardRequest(GuardOperation.CLIPBOARD_READ),
                            windowsProvider = windowsProvider,
                            deviceProvider = deviceProvider,
                        ) {
                            executeRead()
                        }
                    ) {
                        is GateResult.Stopped -> return emergencyStoppedResponse(gate.epoch, gate.reason)
                        is GateResult.Denied -> return sensitiveBlockedResponse(gate.ruleId)
                        is GateResult.Done -> gate.value
                    }
                } else {
                    val stopSnap = emergencyStopManager.snapshot()
                    if (stopSnap.emergencyStopped) {
                        return emergencyStoppedResponse(stopSnap.epoch, stopSnap.stopReason)
                    }
                    val verdict = evaluateFailClosedGuard()
                    if (verdict is GuardVerdict.Deny) {
                        return sensitiveBlockedResponse(verdict.ruleId)
                    }
                    executeRead()
                }
                val httpStatus = if (resp.ok) 200 else clipboardReadFailureStatus(resp.errorCode)
                HttpResponse.json(httpStatus, json.encodeToString(resp))
            }
            "POST" -> {
                val writeReq = try {
                    json.decodeFromString<ClipboardWriteRequest>(req.bodyText())
                } catch (t: Throwable) {
                    return HttpResponse.json(
                        400,
                        json.encodeToString(ErrorResponse(error = "Invalid JSON: ${t.message}", code = 400, errorCode = "INVALID_JSON")),
                    )
                }
                val (errMsg, cleaned) = ClipboardSyncPolicy.validateAndSanitizeWrite(writeReq)
                if (errMsg != null) {
                    return HttpResponse.json(
                        413,
                        json.encodeToString(ErrorResponse(error = errMsg, code = 413, errorCode = "CLIPBOARD_TOO_LARGE")),
                    )
                }
                val label = writeReq.label?.trim()?.takeIf { it.isNotEmpty() } ?: "PicoCU"

                if (actionGate != null && windowsProvider != null && deviceProvider != null) {
                    val startEpoch = emergencyStopManager.currentEpoch
                    when (
                        val gate = actionGate.run(
                            operationName = "clipboard:write",
                            isWriteControl = true,
                            source = source,
                            guardRequest = GuardRequest(GuardOperation.CLIPBOARD_WRITE),
                            windowsProvider = windowsProvider,
                            deviceProvider = deviceProvider,
                            requiredEpoch = startEpoch,
                        ) {
                            gateway.writePrimaryText(
                                text = cleaned,
                                label = label,
                                sensitive = writeReq.sensitive,
                                canCommit = {
                                    !emergencyStopManager.isStopped && emergencyStopManager.currentEpoch == startEpoch
                                },
                            )
                        }
                    ) {
                        is GateResult.Stopped -> emergencyStoppedResponse(gate.epoch, gate.reason)
                        is GateResult.Denied -> sensitiveBlockedResponse(gate.ruleId)
                        is GateResult.Done -> {
                            val ok = gate.value
                            val resp = ClipboardWriteResponse(
                                ok = ok,
                                length = cleaned.length,
                                sensitive = writeReq.sensitive,
                                detail = if (ok) "clipboard updated (${cleaned.length} chars, sensitive=${writeReq.sensitive})" else "failed to write system clipboard",
                                errorCode = if (ok) null else "CLIPBOARD_WRITE_FAILED",
                            )
                            HttpResponse.json(if (ok) 200 else 500, json.encodeToString(resp))
                        }
                    }
                } else {
                    val stopSnap = emergencyStopManager.snapshot()
                    if (stopSnap.emergencyStopped) {
                        return emergencyStoppedResponse(stopSnap.epoch, stopSnap.stopReason)
                    }
                    val startEpoch = stopSnap.epoch
                    val verdict = evaluateFailClosedGuard()
                    if (verdict is GuardVerdict.Deny) {
                        return sensitiveBlockedResponse(verdict.ruleId)
                    }
                    val ok = gateway.writePrimaryText(
                        text = cleaned,
                        label = label,
                        sensitive = writeReq.sensitive,
                        canCommit = {
                            !emergencyStopManager.isStopped && emergencyStopManager.currentEpoch == startEpoch
                        },
                    )
                    val postSnap = emergencyStopManager.snapshot()
                    if (postSnap.emergencyStopped || postSnap.epoch != startEpoch) {
                        return emergencyStoppedResponse(postSnap.epoch, postSnap.stopReason)
                    }
                    val resp = ClipboardWriteResponse(
                        ok = ok,
                        length = cleaned.length,
                        sensitive = writeReq.sensitive,
                        detail = if (ok) "clipboard updated (${cleaned.length} chars, sensitive=${writeReq.sensitive})" else "failed to write system clipboard",
                        errorCode = if (ok) null else "CLIPBOARD_WRITE_FAILED",
                    )
                    HttpResponse.json(if (ok) 200 else 500, json.encodeToString(resp))
                }
            }
            else -> HttpResponse.json(
                405,
                json.encodeToString(ErrorResponse(error = "Method not allowed; use GET or POST", code = 405)),
            )
        }
    }

    internal suspend fun pollServiceTreeForWaitStable(
        svc: PicoAccessibilityService,
        wsReq: WaitStableRequest,
        source: String,
        requiredEpoch: Long,
        commitToRefStore: Boolean,
        windowsProvider: () -> List<WindowFacts>,
        deviceProvider: () -> DeviceFacts,
    ): WaitStablePollOutcome {
        val gate = svc.actionGate.run(
            operationName = "wait_stable",
            isWriteControl = false,
            source = source,
            guardRequest = GuardRequest(
                operation = GuardOperation.READ_TREE,
                targetWindowId = wsReq.windowId,
                targetPackage = wsReq.pkg,
            ),
            windowsProvider = windowsProvider,
            deviceProvider = deviceProvider,
            requiredEpoch = requiredEpoch,
        ) {
            val windows = windowsProvider()
            val device = deviceProvider()
            val verdicts = svc.sensitiveScreenGuard.evaluateWindowsForRead(windows, device)
            val rawTree = svc.treeExtractor.dumpTree(
                service = svc,
                windowId = wsReq.windowId,
                pkg = wsReq.pkg,
                allWindows = wsReq.all,
                maxDepth = wsReq.maxDepth.coerceIn(1, 80),
                maxNodes = wsReq.maxNodes.coerceIn(10, 5000),
                visibleOnly = wsReq.visibleOnly,
                interactiveOnly = wsReq.interactiveOnly,
                windowVerdicts = verdicts,
                commitToRefStore = commitToRefStore,
            )
            TreeSanitizer.sanitizeTree(rawTree, verdicts)
        }
        return when (gate) {
            is GateResult.Done -> WaitStablePollOutcome.Snapshot(gate.value)
            is GateResult.Stopped -> WaitStablePollOutcome.Stopped(gate.epoch, gate.reason)
            is GateResult.Denied -> WaitStablePollOutcome.Denied(gate.ruleId)
        }
    }

    internal suspend fun handleWithActiveService(req: HttpRequest): HttpResponse? {
        val svc = PicoAccessibilityService.activeInstance ?: return null
        val source = if (req.fromLan) "LAN" else "LOOPBACK"
        val windowsProvider: () -> List<WindowFacts> = { svc.collectCurrentWindowFacts() }
        val deviceProvider: () -> DeviceFacts = { svc.collectCurrentDeviceFacts() }
        return when (req.path) {
            "/v1/wait_stable", "/wait_stable" -> {
                val initialSnap = svc.emergencyStopManager.snapshot()
                if (initialSnap.emergencyStopped) {
                    return emergencyStoppedResponse(initialSnap.epoch, initialSnap.stopReason)
                }
                val initialEpoch = initialSnap.epoch
                handleWaitStable(
                    req = req,
                    pollTree = { wsReq ->
                        pollServiceTreeForWaitStable(
                            svc = svc,
                            wsReq = wsReq,
                            source = source,
                            requiredEpoch = initialEpoch,
                            commitToRefStore = false,
                            windowsProvider = windowsProvider,
                            deviceProvider = deviceProvider,
                        )
                    },
                    stopEpochProvider = { svc.emergencyStopManager.currentEpoch },
                    onCommitFinal = { wsReq ->
                        pollServiceTreeForWaitStable(
                            svc = svc,
                            wsReq = wsReq,
                            source = source,
                            requiredEpoch = initialEpoch,
                            commitToRefStore = true,
                            windowsProvider = windowsProvider,
                            deviceProvider = deviceProvider,
                        )
                    },
                )
            }
            "/v1/clipboard", "/clipboard" -> handleClipboard(
                req = req,
                gateway = AndroidClipboardGateway(svc),
                emergencyStopManager = svc.emergencyStopManager,
                actionGate = svc.actionGate,
                source = source,
                windowsProvider = windowsProvider,
                deviceProvider = deviceProvider,
                sensitiveScreenGuard = svc.sensitiveScreenGuard,
            )
            else -> null
        }
    }
}

/**
 * Pure-Kotlin main-thread dispatcher with timeout cancellation guard for safe JVM unit testing
 * of timeout / emergency-stop races prior to mutating Android system clipboard.
 */
internal class MainThreadClipboardExecutor(
    private val isMainThread: () -> Boolean,
    private val postToMain: (Runnable) -> Boolean,
    private val timeoutMs: Long = 3_000L,
) {
    suspend fun <T> run(
        onTimeout: () -> T,
        onPostFailed: () -> T,
        onError: (Throwable) -> T,
        block: (cancelled: AtomicBoolean) -> T,
    ): T {
        val cancelled = AtomicBoolean(false)
        if (isMainThread()) {
            return try {
                block(cancelled)
            } catch (ce: CancellationException) {
                cancelled.set(true)
                throw ce
            } catch (t: Throwable) {
                onError(t)
            }
        }
        val deferred = CompletableDeferred<T>()
        val posted = postToMain(
            Runnable {
                if (cancelled.get()) {
                    deferred.complete(onTimeout())
                    return@Runnable
                }
                val result = try {
                    block(cancelled)
                } catch (t: Throwable) {
                    onError(t)
                }
                deferred.complete(result)
            },
        )
        if (!posted) {
            cancelled.set(true)
            return onPostFailed()
        }
        return try {
            val awaited = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (awaited == null) {
                cancelled.set(true)
                onTimeout()
            } else {
                awaited
            }
        } catch (ce: CancellationException) {
            cancelled.set(true)
            throw ce
        }
    }
}

internal class AndroidClipboardGateway(
    private val context: Context,
    private val windowFocusedProvider: () -> Boolean? = { detectOwnWindowFocused(context) },
) : ClipboardGateway {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = MainThreadClipboardExecutor(
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        postToMain = { r -> mainHandler.post(r) },
        timeoutMs = 3_000L,
    )

    override suspend fun readPrimaryText(): ClipboardEntrySnapshot =
        executor.run(
            onTimeout = {
                ClipboardEntrySnapshot(
                    hasText = false,
                    ok = false,
                    errorCode = "CLIPBOARD_READ_TIMEOUT",
                    detail = "Timed out reading system clipboard on main thread",
                    windowFocused = runCatching { windowFocusedProvider() }.getOrNull(),
                )
            },
            onPostFailed = {
                ClipboardEntrySnapshot(
                    hasText = false,
                    ok = false,
                    errorCode = "CLIPBOARD_MAIN_THREAD_UNAVAILABLE",
                    detail = "Failed to schedule clipboard read on main thread",
                    windowFocused = runCatching { windowFocusedProvider() }.getOrNull(),
                )
            },
            onError = { err ->
                val focused = runCatching { windowFocusedProvider() }.getOrNull()
                if (err is SecurityException) {
                    ClipboardEntrySnapshot(
                        hasText = false,
                        ok = false,
                        errorCode = "CLIPBOARD_ACCESS_DENIED",
                        detail = "System denied clipboard access: ${err.message ?: "SecurityException"}",
                        windowFocused = focused,
                    )
                } else {
                    ClipboardEntrySnapshot(
                        hasText = false,
                        ok = false,
                        errorCode = "CLIPBOARD_READ_ERROR",
                        detail = "Clipboard read failed (${err.javaClass.simpleName})",
                        windowFocused = focused,
                    )
                }
            },
        ) { _ ->
            val focused = runCatching { windowFocusedProvider() }.getOrNull()
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@run ClipboardEntrySnapshot(
                    hasText = false,
                    ok = false,
                    errorCode = "CLIPBOARD_SERVICE_UNAVAILABLE",
                    detail = "Android ClipboardManager service unavailable",
                    windowFocused = focused,
                )
            val hasClip = runCatching { cm.hasPrimaryClip() }.getOrNull()
            val descPeek = runCatching { cm.primaryClipDescription }.getOrNull()
            val descPresent = descPeek != null
            val clip = cm.primaryClip
            if (clip == null) {
                if (hasClip == true || descPresent) {
                    return@run ClipboardEntrySnapshot(
                        hasText = false,
                        ok = false,
                        errorCode = "CLIPBOARD_BACKGROUND_RESTRICTED",
                        detail = "Clipboard has content but primaryClip returned null (background focus restriction or system denial)",
                        hasPrimaryClip = hasClip,
                        descriptionPresent = descPresent,
                        windowFocused = focused,
                    )
                }
                return@run ClipboardEntrySnapshot(
                    hasText = false,
                    ok = true,
                    detail = "Clipboard is empty",
                    hasPrimaryClip = hasClip,
                    descriptionPresent = descPresent,
                    windowFocused = focused,
                )
            }
            val desc = clip.description
            val isSensitive = desc?.extras?.getBoolean(ClipboardSyncPolicy.EXTRA_IS_SENSITIVE_KEY, false) == true
            val label = desc?.label?.toString()
            if (clip.itemCount <= 0) {
                return@run ClipboardEntrySnapshot(
                    hasText = false,
                    label = label,
                    isSensitive = isSensitive,
                    ok = true,
                    detail = "Clipboard clip has no items",
                    hasPrimaryClip = hasClip,
                    descriptionPresent = descPresent || desc != null,
                    windowFocused = focused,
                )
            }
            // NEVER call item.coerceToText(context) on the main thread (opens ContentProvider for URI clips).
            val item = clip.getItemAt(0)
            val directText = item?.text?.toString()
            val htmlText = if (directText.isNullOrEmpty()) item?.htmlText else null
            val text = when {
                !directText.isNullOrEmpty() -> directText
                !htmlText.isNullOrEmpty() -> htmlText
                else -> ""
            }
            if (text.isEmpty() && item?.uri != null) {
                return@run ClipboardEntrySnapshot(
                    hasText = false,
                    label = label,
                    isSensitive = isSensitive,
                    ok = false,
                    errorCode = "CLIPBOARD_UNSUPPORTED_URI_ITEM",
                    detail = "Clipboard item is a URI without inline text/html; skipped on main thread to avoid ContentProvider blocking",
                    hasPrimaryClip = hasClip,
                    descriptionPresent = descPresent || desc != null,
                    windowFocused = focused,
                )
            }
            ClipboardEntrySnapshot(
                hasText = text.isNotEmpty(),
                text = text,
                label = label,
                isSensitive = isSensitive,
                ok = true,
                detail = if (text.isEmpty()) "Clipboard item text is empty" else null,
                hasPrimaryClip = hasClip,
                descriptionPresent = descPresent || desc != null,
                windowFocused = focused,
            )
        }

    companion object {
        private fun detectOwnWindowFocused(context: Context): Boolean? {
            val svc = context as? android.accessibilityservice.AccessibilityService ?: return null
            val ownPkg = context.packageName ?: DeviceFacts.DEFAULT_OWN_PACKAGE
            return runCatching {
                val raw = WindowFactsCollector.collectAllRawWindows(svc)
                if (raw.isNotEmpty()) {
                    raw.any { (_, w) ->
                        w.isFocused &&
                            runCatching { w.root?.packageName?.toString() }.getOrNull()
                                ?.equals(ownPkg, ignoreCase = true) == true
                    }
                } else {
                    val activePkg = runCatching { svc.rootInActiveWindow?.packageName?.toString() }.getOrNull()
                    if (activePkg != null) activePkg.equals(ownPkg, ignoreCase = true) else null
                }
            }.getOrNull()
        }
    }

    override suspend fun writePrimaryText(text: String, label: String, sensitive: Boolean): Boolean =
        writePrimaryText(text, label, sensitive) { true }

    override suspend fun writePrimaryText(
        text: String,
        label: String,
        sensitive: Boolean,
        canCommit: () -> Boolean,
    ): Boolean {
        if (!canCommit()) return false
        return executor.run(
            onTimeout = { false },
            onPostFailed = { false },
            onError = { false },
        ) { cancelled ->
            if (cancelled.get() || !canCommit()) {
                return@run false
            }
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@run false
            val clip = ClipData.newPlainText(label, text)
            if (sensitive) {
                val extras = PersistableBundle().apply {
                    putBoolean(ClipboardSyncPolicy.EXTRA_IS_SENSITIVE_KEY, true)
                }
                clip.description.extras = extras
            }
            // Final verification right before mutating system clipboard on main thread
            if (cancelled.get() || !canCommit()) {
                return@run false
            }
            cm.setPrimaryClip(clip)
            true
        }
    }
}
