package dev.lethewind.picocu

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class LocalHttpServerTest {

    private fun pickFreePort(): Int = ServerSocket(0).use { it.localPort }

    private fun sha256Hex(bytes: ByteArray): String =
        LocalHttpServer.bytesToHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun sendRawHttp(port: Int, rawRequest: String, readTimeoutMs: Int = 3000): String {
        Socket("127.0.0.1", port).use { s ->
            s.soTimeout = readTimeoutMs
            s.getOutputStream().write(rawRequest.toByteArray(StandardCharsets.UTF_8))
            s.getOutputStream().flush()
            return s.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
        }
    }

    @Test
    fun parsesQueryStringWithUtf8() {
        val q = LocalHttpServer.parseQueryString("pkg=dev.lethewind.bilispace&text=%E6%90%9C%E7%B4%A2&all=true")
        assertEquals("dev.lethewind.bilispace", q["pkg"])
        assertEquals("搜索", q["text"])
        assertEquals("true", q["all"])
    }

    @Test
    fun servesGetJsonAndPostUtf8AndBinary() = runBlocking {
        val port = pickFreePort()
        val pngStub = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val server = LocalHttpServer(port) { req ->
            when (req.path) {
                "/v1/echo" -> HttpResponse.json(200, """{"method":"${req.method}","q":"${req.query["q"]}","body":"${req.bodyText()}"}""")
                "/v1/bin" -> HttpResponse.binary(200, "image/png", pngStub, mapOf("X-PicoCU-Mode" to "window"))
                else -> HttpResponse.json(404, """{"ok":false}""")
            }
        }
        server.start()
        try {
            val conn1 = (URL("http://127.0.0.1:$port/v1/echo?q=%E6%B5%8B%E8%AF%95").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                outputStream.use { it.write("你好世界".toByteArray(StandardCharsets.UTF_8)) }
            }
            assertEquals(200, conn1.responseCode)
            val body1 = conn1.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(body1.contains("\"q\":\"测试\""))
            assertTrue(body1.contains("\"body\":\"你好世界\""))

            val conn2 = URL("http://127.0.0.1:$port/v1/bin").openConnection() as HttpURLConnection
            assertEquals(200, conn2.responseCode)
            assertEquals("window", conn2.getHeaderField("X-PicoCU-Mode"))
            assertArrayEquals(pngStub, conn2.inputStream.readBytes())
        } finally {
            server.stop()
        }
    }

    @Test
    fun survivesPrematureClientDisconnectAndResetWithoutCrashing() = runBlocking {
        val port = pickFreePort()
        val largeBody = "X".repeat(256 * 1024)
        val server = LocalHttpServer(port = port, allowLan = false) { req ->
            if (req.path == "/v1/slow-big") {
                delay(120L)
                HttpResponse.text(200, largeBody)
            } else {
                HttpResponse.json(200, """{"ok":true}""")
            }
        }
        server.start()
        try {
            // 1. Client sends half a request and immediately disconnects
            Socket("127.0.0.1", port).use { s ->
                s.getOutputStream().write("GET /v1/health HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n".toByteArray())
                s.getOutputStream().flush()
            }

            // 2. Client sends full request then aborts with TCP RST while server writes large response
            Socket("127.0.0.1", port).use { s ->
                s.setSoLinger(true, 0)
                s.getOutputStream().write("GET /v1/slow-big HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
                s.getOutputStream().flush()
            }

            // Wait for server handler to finish attempting writeResponse to reset socket
            Thread.sleep(250)

            // Server must still be alive and serve subsequent requests cleanly with 200
            assertTrue("Server must stay running after premature client disconnects", server.isRunning)
            val conn = URL("http://127.0.0.1:$port/v1/health").openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(body.contains("\"ok\":true"))
            assertTrue(server.isRunning)
        } finally {
            server.stop()
        }
    }

    @Test
    fun enforcesBearerAuthOnLoopbackExceptPing() = runBlocking {
        val port = pickFreePort()
        val authMgr = LanAuthManager(InMemoryLanStore())
        val validToken = authMgr.getOrCreateToken()

        val server = LocalHttpServer(
            port = port,
            allowLan = false,
            authValidator = { authMgr.verifyAuthorizationHeader(it) },
            serviceVersion = "0.2.1",
        ) { req ->
            HttpResponse.json(200, """{"ok":true,"path":"${req.path}","fromLan":${req.fromLan}}""")
        }
        server.start()
        try {
            // Ping allowed without token, advertises authRequired=true
            val pingConn = URL("http://127.0.0.1:$port/v1/ping").openConnection() as HttpURLConnection
            assertEquals(200, pingConn.responseCode)
            val pingBody = pingConn.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(pingBody.contains("\"authRequired\":true"))

            // Loopback /v1/lan/config & /v1/health without token -> 401
            val noAuthCfg = URL("http://127.0.0.1:$port/v1/lan/config").openConnection() as HttpURLConnection
            assertEquals(401, noAuthCfg.responseCode)

            val noAuthHealth = URL("http://127.0.0.1:$port/v1/health").openConnection() as HttpURLConnection
            assertEquals(401, noAuthHealth.responseCode)

            // Valid Bearer token -> 200
            val okConn = (URL("http://127.0.0.1:$port/v1/lan/config").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer $validToken")
            }
            assertEquals(200, okConn.responseCode)
            assertTrue(okConn.inputStream.readBytes().toString(StandardCharsets.UTF_8).contains("\"fromLan\":false"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun authFailureWindowExpiresAndIsolatesPeers() {
        val limit = AuthFailureLimit()
        repeat(10) { limit.record("one", it.toLong()) }
        assertTrue(limit.blocked("one", 60_008L))
        assertFalse(limit.blocked("two", 60_008L))
        assertFalse(limit.blocked("one", 60_009L))
        repeat(9) { limit.record("one", 61_000L) }
        limit.record("one", 121_001L)
        assertFalse(limit.blocked("one", 121_002L))
    }

    @Test
    fun checksAuthBudgetAndJsonContentTypeBeforeDispatch() {
        val port = pickFreePort()
        val server = LocalHttpServer(port, authValidator = { it == "Bearer demo" }) {
            HttpResponse.json(200, """{"ok":true}""")
        }
        server.start()
        try {
            val headers = "POST /v1/action HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer demo\r\n"
            for (mediaType in listOf("", "Content-Type: text/plain\r\n")) {
                val response = sendRawHttp(port, headers + mediaType + "Content-Length: 2\r\n\r\n")
                assertTrue(response.startsWith("HTTP/1.1 415 "))
            }
            val duplicate = headers + "Content-Length: 0\r\nContent-Length: 0\r\n\r\n"
            assertTrue(sendRawHttp(port, duplicate).startsWith("HTTP/1.1 400 "))
            val request = "GET /v1/health HTTP/1.1\r\nHost: localhost\r\n\r\n"
            repeat(10) { assertTrue(sendRawHttp(port, request).startsWith("HTTP/1.1 401 ")) }
            assertTrue(sendRawHttp(port, request).startsWith("HTTP/1.1 429 "))
            assertTrue(sendRawHttp(port, request.replace("health", "ping")).startsWith("HTTP/1.1 200 "))
        } finally {
            server.stop()
        }
    }

    @Test
    fun rejectsDnsRebindingHostAndCrossSiteOriginOrRefererWith403() = runBlocking {
        val port = pickFreePort()
        val server = LocalHttpServer(port = port, allowLan = false) { _ ->
            HttpResponse.json(200, """{"ok":true}""")
        }
        server.start()
        try {
            // Rebinding Host on loopback
            val badHost = sendRawHttp(port, "GET /v1/ping HTTP/1.1\r\nHost: attacker.evil.com:$port\r\n\r\n")
            assertTrue(badHost.startsWith("HTTP/1.1 403 "))

            // RFC1918 Host on loopback-only listener must be rejected
            val lanHostOnLoopback = sendRawHttp(port, "GET /v1/ping HTTP/1.1\r\nHost: 192.168.0.0:$port\r\n\r\n")
            assertTrue(lanHostOnLoopback.startsWith("HTTP/1.1 403 "))

            // Missing Host header -> 403
            val missingHost = sendRawHttp(port, "GET /v1/ping HTTP/1.1\r\n\r\n")
            assertTrue(missingHost.startsWith("HTTP/1.1 403 "))

            // Browser Origin header -> 403
            val withOrigin = sendRawHttp(
                port,
                "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nOrigin: https://evil.example\r\n\r\n",
            )
            assertTrue(withOrigin.startsWith("HTTP/1.1 403 "))

            // Cross-site Referer -> 403
            val withReferer = sendRawHttp(
                port,
                "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nReferer: https://evil.example/pwn.html\r\n\r\n",
            )
            assertTrue(withReferer.startsWith("HTTP/1.1 403 "))

            // Cross-port Referer -> 403
            val crossPortRef = sendRawHttp(
                port,
                "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nReferer: http://127.0.0.1:9999/page\r\n\r\n",
            )
            assertTrue(crossPortRef.startsWith("HTTP/1.1 403 "))

            // Valid localhost Host without Origin/Referer -> 200
            val validResp = sendRawHttp(port, "GET /v1/ping HTTP/1.1\r\nHost: localhost:$port\r\n\r\n")
            assertTrue(validResp.startsWith("HTTP/1.1 200 "))
        } finally {
            server.stop()
        }

        // Static validation checks for LAN Host literals
        assertNull(LocalHttpServer.validateRequestSecurityHeaders(mapOf("host" to "192.168.0.0:18768"), allowLan = true))
        assertNotNull(LocalHttpServer.validateRequestSecurityHeaders(mapOf("host" to "203.0.113.8:18768"), allowLan = true))
        assertNotNull(LocalHttpServer.validateRequestSecurityHeaders(mapOf("host" to "rebind.test:18768"), allowLan = true))
    }

    @Test
    fun enforcesMaxConcurrentConnectionsAndHeaderReadTimeout() = runBlocking {
        val port = pickFreePort()
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)

        val server = LocalHttpServer(
            port = port,
            allowLan = false,
            maxConcurrentConnections = 2,
            headerReadTimeoutMs = 400L,
        ) { req ->
            if (req.path == "/v1/hold") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            HttpResponse.json(200, """{"ok":true}""")
        }
        server.start()
        try {
            // 1. Occupy both connection slots
            val t1 = Thread { runCatching { sendRawHttp(port, "GET /v1/hold HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n") } }
            val t2 = Thread { runCatching { sendRawHttp(port, "GET /v1/hold HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n") } }
            t1.start()
            t2.start()
            assertTrue("Expected 2 active connections", entered.await(2, TimeUnit.SECONDS))

            // 3rd connection must be rejected immediately with 503
            val busyResp = sendRawHttp(port, "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
            assertTrue("Expected 503 when saturated, got: $busyResp", busyResp.startsWith("HTTP/1.1 503 "))

            release.countDown()
            t1.join(2000)
            t2.join(2000)
            Thread.sleep(50)

            // 2. Slowloris header timeout -> 408
            Socket("127.0.0.1", port).use { slow ->
                slow.soTimeout = 2000
                slow.getOutputStream().write("GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n".toByteArray())
                slow.getOutputStream().flush()
                val timeoutResp = slow.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                assertTrue("Expected 408 on slow headers, got: $timeoutResp", timeoutResp.startsWith("HTTP/1.1 408 "))
            }

            // Server still healthy afterward
            val okResp = sendRawHttp(port, "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
            assertTrue(okResp.startsWith("HTTP/1.1 200 "))
        } finally {
            release.countDown()
            server.stop()
        }
    }

    @Test
    fun responseWriteWatchdogClosesStalledReaderAndFreesConcurrencySlot() = runBlocking {
        val port = pickFreePort()
        // 16 MiB payload easily fills kernel loopback send+recv socket buffers when client refuses to read
        val hugeBody = ByteArray(16 * 1024 * 1024) { 'Z'.code.toByte() }
        val server = LocalHttpServer(
            port = port,
            allowLan = false,
            maxConcurrentConnections = 1,
            responseWriteTimeoutMs = 250L,
        ) { req ->
            if (req.path == "/v1/huge") {
                HttpResponse.binary(200, "application/octet-stream", hugeBody)
            } else {
                HttpResponse.json(200, """{"ok":true}""")
            }
        }
        server.start()
        try {
            // Connect a stalled client with small receive buffer that sends request and NEVER reads
            val stalledClient = Socket("127.0.0.1", port)
            try {
                stalledClient.receiveBufferSize = 4096
                stalledClient.getOutputStream().write("GET /v1/huge HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
                stalledClient.getOutputStream().flush()

                // Wait past responseWriteTimeoutMs (250ms) so watchdog forcibly closes the slow socket
                Thread.sleep(600L)

                // The single concurrency slot MUST now be free and serve a fresh request cleanly
                val okResp = sendRawHttp(port, "GET /v1/ping HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n")
                assertTrue("Expected server to recover after write watchdog closed slow client, got: $okResp", okResp.startsWith("HTTP/1.1 200 "))
            } finally {
                runCatching { stalledClient.close() }
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun routePolicyRestrictsLanAdminEndpointsToLoopbackOnly() {
        val adminEndpoints = listOf(
            "GET" to "/v1/lan/config",
            "POST" to "/v1/lan/rotate",
            "POST" to "/v1/lan/enable",
            "POST" to "/v1/safety/resume",
            "POST" to "/v1/safety/copilot",
        )
        for ((method, path) in adminEndpoints) {
            assertTrue(RoutePolicy.isLoopbackOnlyEndpoint(method, path))
            val lanReq = HttpRequest(method, path, emptyMap(), emptyMap(), ByteArray(0), fromLan = true)
            val blocked = RoutePolicy.checkAccess(lanReq)
            assertNotNull("Expected 403 for LAN $method $path", blocked)
            assertEquals(403, blocked!!.status)
            assertTrue(blocked.body.toString(StandardCharsets.UTF_8).contains("LOOPBACK_ONLY"))

            val loopbackReq = HttpRequest(method, path, emptyMap(), emptyMap(), ByteArray(0), fromLan = false, remoteAddress = "127.0.0.1")
            assertNull("Expected loopback allowed for $method $path", RoutePolicy.checkAccess(loopbackReq))

            // Non-loopback remoteAddress must also be rejected even if fromLan is false
            val spoofedRemote = HttpRequest(method, path, emptyMap(), emptyMap(), ByteArray(0), fromLan = false, remoteAddress = "192.168.0.0")
            val blockedSpoofed = RoutePolicy.checkAccess(spoofedRemote)
            assertNotNull("Expected 403 for non-loopback remoteAddress on $method $path", blockedSpoofed)
            assertEquals(403, blockedSpoofed!!.status)
        }

        // Normal & safety-stop/status/diagnostics routes remain accessible on LAN
        for ((method, path) in listOf(
            "GET" to "/v1/health",
            "GET" to "/v1/safety/status",
            "POST" to "/v1/safety/stop",
            "GET" to "/v1/debug/diagnostics",
        )) {
            val lanReq = HttpRequest(method, path, emptyMap(), emptyMap(), ByteArray(0), fromLan = true)
            assertNull("Expected LAN allowed for $method $path", RoutePolicy.checkAccess(lanReq))
        }

        // Verify 423 Locked reason phrase
        val lockedResp = HttpResponse.json(423, """{"ok":false,"errorCode":"EMERGENCY_STOPPED"}""")
        assertEquals(423, lockedResp.status)
        assertEquals("Locked", lockedResp.reason)
    }

    @Test
    fun lanServerEnforcesBearerAuthAndAllowsUnauthenticatedPing() = runBlocking {
        val port = pickFreePort()
        val authMgr = LanAuthManager(InMemoryLanStore())
        val validToken = authMgr.getOrCreateToken()

        val server = LocalHttpServer(
            port = port,
            allowLan = true,
            authValidator = { authMgr.verifyAuthorizationHeader(it) },
            serviceVersion = "0.2.1",
        ) { req ->
            HttpResponse.json(200, """{"ok":true,"path":"${req.path}","fromLan":${req.fromLan}}""")
        }
        server.start()
        try {
            // 1. GET /v1/ping allowed without token
            val pingConn = URL("http://127.0.0.1:$port/v1/ping").openConnection() as HttpURLConnection
            assertEquals(200, pingConn.responseCode)
            val pingBody = pingConn.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(pingBody.contains("\"service\":\"picocu\""))
            assertTrue(pingBody.contains("\"version\":\"0.2.1\""))
            assertTrue(pingBody.contains("\"authRequired\":true"))

            // 2. GET /v1/health without Authorization -> 401
            val noAuthConn = URL("http://127.0.0.1:$port/v1/health").openConnection() as HttpURLConnection
            assertEquals(401, noAuthConn.responseCode)
            assertTrue(noAuthConn.getHeaderField("WWW-Authenticate")?.contains("Bearer") == true)

            // 3. GET /v1/health with wrong token -> 401
            val badAuthConn = (URL("http://127.0.0.1:$port/v1/health").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer " + "0".repeat(64))
            }
            assertEquals(401, badAuthConn.responseCode)

            // 4. GET /v1/health with valid token -> 200
            val okConn = (URL("http://127.0.0.1:$port/v1/health").openConnection() as HttpURLConnection).apply {
                setRequestProperty("Authorization", "Bearer $validToken")
            }
            assertEquals(200, okConn.responseCode)
            val okBody = okConn.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(okBody.contains("\"fromLan\":true"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun lanServerRejectsDisallowedPeerIpWith403() = runBlocking {
        val port = pickFreePort()
        val server = LocalHttpServer(
            port = port,
            allowLan = true,
            authValidator = { true },
            peerValidator = { false }, // simulates public non-RFC1918 peer
        ) { _ ->
            HttpResponse.json(200, """{"ok":true}""")
        }
        server.start()
        try {
            val conn = URL("http://127.0.0.1:$port/v1/ping").openConnection() as HttpURLConnection
            assertEquals(403, conn.responseCode)
        } finally {
            server.stop()
        }
    }

    @Test
    fun streamingInstallVerifiesSha256EnforcesLimitAndCleansTempFile() = runBlocking {
        val port = pickFreePort()
        val authMgr = LanAuthManager(InMemoryLanStore())
        val validToken = authMgr.getOrCreateToken()
        val tempRoot = File(System.getProperty("java.io.tmpdir"), "picocu_test_${System.nanoTime()}").apply { mkdirs() }
        val capturedFile = AtomicReference<File?>()
        val handlerInvoked = AtomicBoolean(false)

        val server = LocalHttpServer(
            port = port,
            allowLan = true,
            authValidator = { authMgr.verifyAuthorizationHeader(it) },
            maxStreamingBodyBytes = 512 * 1024L, // 512 KiB test limit
            tempDirProvider = { tempRoot },
        ) { req ->
            handlerInvoked.set(true)
            capturedFile.set(req.bodyFile)
            assertEquals(0, req.body.size) // must NOT buffer in memory
            val f = req.bodyFile
            assertNotNull(f)
            assertTrue(f!!.exists())
            assertEquals(req.bodyFileSize, f.length())
            HttpResponse.json(200, """{"ok":true,"sha256":"${req.bodyFileSha256}","size":${req.bodyFileSize}}""")
        }
        server.start()
        try {
            val payload = ByteArray(180 * 1024) { idx -> (idx % 251).toByte() }
            val expectedSha = sha256Hex(payload)

            // 1. Valid streaming upload with matching X-Sha256
            val connOk = (URL("http://127.0.0.1:$port/v1/install?expectedPkg=dev.lethewind.bilispace").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Authorization", "Bearer $validToken")
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("X-Sha256", expectedSha)
                outputStream.use { it.write(payload) }
            }
            assertEquals(200, connOk.responseCode)
            val bodyOk = connOk.inputStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(bodyOk.contains("\"sha256\":\"$expectedSha\""))
            assertTrue(bodyOk.contains("\"size\":${payload.size}"))
            assertTrue(handlerInvoked.get())
            Thread.sleep(50)
            assertFalse("Temp upload file must be deleted after handler completes", capturedFile.get()!!.exists())

            // 2. Mismatched X-Sha256 -> 400 and handler NOT invoked and no temp files left behind
            handlerInvoked.set(false)
            val wrongSha = "a".repeat(64)
            val connBadSha = (URL("http://127.0.0.1:$port/v1/install").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Authorization", "Bearer $validToken")
                setRequestProperty("X-Sha256", wrongSha)
                outputStream.use { it.write(payload) }
            }
            assertEquals(400, connBadSha.responseCode)
            val errBody = connBadSha.errorStream.readBytes().toString(StandardCharsets.UTF_8)
            assertTrue(errBody.contains("SHA256_MISMATCH"))
            assertFalse(handlerInvoked.get())
            val remainingFiles = File(tempRoot, "picocu_uploads").listFiles().orEmpty()
            assertEquals("Mismatched SHA upload file must be deleted", 0, remainingFiles.size)

            // 3. Exceeding maxStreamingBodyBytes -> 413
            val oversized = ByteArray(600 * 1024)
            val connBig = (URL("http://127.0.0.1:$port/v1/install").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(oversized.size)
                setRequestProperty("Authorization", "Bearer $validToken")
                runCatching { outputStream.use { it.write(oversized) } }
            }
            assertEquals(413, connBig.responseCode)
            assertFalse(handlerInvoked.get())

            // 4. Startup cleanup removes stale files in picocu_uploads
            val staleFile = File(File(tempRoot, LocalHttpServer.UPLOAD_TEMP_DIR_NAME).apply { mkdirs() }, "stale.apk")
            staleFile.writeText("leftover")
            assertTrue(staleFile.exists())
            assertEquals(1, LocalHttpServer.cleanUploadTempDir(tempRoot))
            assertFalse(staleFile.exists())
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }
}
