package dev.lethewind.picocu

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class DebugBridgeTest {

    private class FakeTransport(
        private val onQuery: (String, String, Int?, Long?) -> DebugProviderOutcome,
        private val onReset: (String) -> DebugProviderOutcome = {
            DebugProviderOutcome.RawJson("""{"reset":true}""")
        },
    ) : DebugDiagnosticsTransport {
        var lastPkg: String? = null
        var lastKind: String? = null

        override suspend fun queryDiagnostics(
            packageName: String,
            kind: String,
            limit: Int?,
            sinceMs: Long?,
        ): DebugProviderOutcome {
            lastPkg = packageName
            lastKind = kind
            return onQuery(packageName, kind, limit, sinceMs)
        }

        override suspend fun resetDiagnostics(packageName: String): DebugProviderOutcome {
            lastPkg = packageName
            return onReset(packageName)
        }
    }

    @Test
    fun enforcesStrictPackageWhitelistAndAllowedKinds() = runBlocking {
        val transport = FakeTransport(onQuery = { _, _, _, _ ->
            DebugProviderOutcome.RawJson("""{"status":"ok"}""")
        })
        val client = DebugBridgeClient(transport)

        // Allowed packages & exact BiliSpace DebugDiagnosticsProvider authority contract (<pkg>.diagnostics)
        assertTrue(DebugBridgePolicy.isAllowedPackage("dev.lethewind.bilispace"))
        assertTrue(DebugBridgePolicy.isAllowedPackage("dev.lethewind.bilispace.compat3d"))
        assertTrue(DebugBridgePolicy.isAllowedPackage("dev.lethewind.bilispace.debug"))
        assertEquals(
            "dev.lethewind.bilispace.diagnostics",
            DebugBridgePolicy.authorityFor("dev.lethewind.bilispace"),
        )
        assertEquals(
            "dev.lethewind.bilispace.compat3d.diagnostics",
            DebugBridgePolicy.authorityFor("dev.lethewind.bilispace.compat3d"),
        )
        assertEquals(
            "content://dev.lethewind.bilispace.diagnostics/summary",
            DebugBridgePolicy.contentUriString("dev.lethewind.bilispace", "summary"),
        )
        assertEquals(
            "content://dev.lethewind.bilispace.compat3d.diagnostics/last_crash",
            DebugBridgePolicy.contentUriString("dev.lethewind.bilispace.compat3d", "last_crash"),
        )

        // Rejected non-whitelist packages -> 403 PACKAGE_NOT_ALLOWED
        for (badPkg in listOf("com.android.settings", "com.eg.android.AlipayGphone", "dev.lethewind.", "dev.lethewind.a..b")) {
            val (status, resp) = client.fetchDiagnostics(pkg = badPkg, kind = "summary")
            assertEquals("Expected 403 for $badPkg", 403, status)
            assertFalse(resp.ok)
            assertEquals("PACKAGE_NOT_ALLOWED", resp.errorCode)
        }

        // Rejected unsupported kind -> 400 UNSUPPORTED_DIAGNOSTICS_KIND
        val (badKindStatus, badKindResp) = client.fetchDiagnostics(pkg = "dev.lethewind.bilispace", kind = "logcat")
        assertEquals(400, badKindStatus)
        assertFalse(badKindResp.ok)
        assertEquals("UNSUPPORTED_DIAGNOSTICS_KIND", badKindResp.errorCode)

        // Default pkg & kind -> dev.lethewind.bilispace / summary
        val (okStatus, okResp) = client.fetchDiagnostics()
        assertEquals(200, okStatus)
        assertTrue(okResp.ok)
        assertEquals("dev.lethewind.bilispace", transport.lastPkg)
        assertEquals("summary", transport.lastKind)
        assertTrue(okResp.untrusted)
        assertTrue(okResp.redacted)
    }

    @Test
    fun redactsCookiesTokensJwtsSensitiveKeysAndPrivateIps() = runBlocking {
        val rawPayload = """
            {
              "appVersion": "1.5.0-debug",
              "cookie": "SESSDATA=supersecretcookie123; bili_jct=csrf999",
              "access_token": "tok_secret_value_abc",
              "private_ip": "192.168.50.22",
              "events": [
                {
                  "msg": "HTTP failed to http://192.168.1.88:8080/api?SESSDATA=abc123&token=xyz789 with Authorization: Bearer secretToken12345678 and host 10.0.12.34 or 172.20.5.6",
                  "jwt": "eyJhbGciOiJIUzI1NiJ9.eyJ1aWQiOjEyMzQ1Njc4fQ.signatureValueHere123",
                  "header": "Cookie: SESSDATA=foo123; DedeUserID=987654",
                  "errorCode": "IO_NETWORK_TIMEOUT"
                }
              ]
            }
        """.trimIndent()

        val client = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ -> DebugProviderOutcome.RawJson(rawPayload) }))
        val (status, resp) = client.fetchDiagnostics(pkg = "dev.lethewind.bilispace", kind = "events")

        assertEquals(200, status)
        assertTrue(resp.ok)
        val serialized = resp.data.toString()

        // Secrets & private IPs must NEVER appear in output
        assertFalse(serialized.contains("supersecretcookie123"))
        assertFalse(serialized.contains("csrf999"))
        assertFalse(serialized.contains("tok_secret_value_abc"))
        assertFalse(serialized.contains("192.168.50.22"))
        assertFalse(serialized.contains("192.168.1.88"))
        assertFalse(serialized.contains("10.0.12.34"))
        assertFalse(serialized.contains("172.20.5.6"))
        assertFalse(serialized.contains("secretToken12345678"))
        assertFalse(serialized.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(serialized.contains("foo123"))

        // Benign fields preserved
        val obj = resp.data!!.jsonObject
        assertEquals("1.5.0-debug", obj["appVersion"]!!.jsonPrimitive.content)
        assertEquals(DiagnosticsRedactor.REDACTED, obj["cookie"]!!.jsonPrimitive.content)
        assertEquals(DiagnosticsRedactor.REDACTED, obj["access_token"]!!.jsonPrimitive.content)
        assertTrue(serialized.contains("IO_NETWORK_TIMEOUT"))
        assertTrue(serialized.contains(DiagnosticsRedactor.REDACTED_IP))
    }

    @Test
    fun handlesMissingAppMissingProviderSecurityExceptionTimeoutAndCrashGracefully() = runBlocking {
        // 1. Target app not installed -> 404
        val c1 = DebugBridgeClient(FakeTransport(onQuery = { p, _, _, _ -> DebugProviderOutcome.NotInstalled(p) }))
        val (s1, r1) = c1.fetchDiagnostics("dev.lethewind.bilispace", "summary")
        assertEquals(404, s1)
        assertFalse(r1.ok)
        assertEquals("TARGET_APP_NOT_INSTALLED", r1.errorCode)

        // 2. Provider not exposed -> 404
        val c2 = DebugBridgeClient(FakeTransport(onQuery = { p, _, _, _ ->
            DebugProviderOutcome.ProviderMissing(DebugBridgePolicy.authorityFor(p))
        }))
        val (s2, r2) = c2.fetchDiagnostics("dev.lethewind.bilispace", "last_crash")
        assertEquals(404, s2)
        assertFalse(r2.ok)
        assertEquals("PROVIDER_NOT_FOUND", r2.errorCode)

        // 3. Provider SecurityException -> 403
        val c3 = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ ->
            DebugProviderOutcome.SecurityDenied("Caller UID rejected from 192.168.1.10")
        }))
        val (s3, r3) = c3.fetchDiagnostics("dev.lethewind.bilispace", "summary")
        assertEquals(403, s3)
        assertEquals("CALLER_REJECTED", r3.errorCode)
        assertFalse(r3.error!!.contains("192.168.1.10"))

        // 4. Provider Timeout -> 504
        val c4 = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ -> DebugProviderOutcome.Timeout(3000L) }))
        val (s4, r4) = c4.fetchDiagnostics("dev.lethewind.bilispace", "events")
        assertEquals(504, s4)
        assertEquals("DIAGNOSTICS_TIMEOUT", r4.errorCode)

        // 5. Unexpected runtime exception inside transport -> 503 APP_UNAVAILABLE (never crashes server)
        val c5 = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ -> throw IllegalStateException("DeadObjectException") }))
        val (s5, r5) = c5.fetchDiagnostics("dev.lethewind.bilispace", "summary")
        assertEquals(503, s5)
        assertFalse(r5.ok)
        assertEquals("APP_UNAVAILABLE", r5.errorCode)
    }

    @Test
    fun truncatesOversizedPayloadAndValidatesResetWhitelist() = runBlocking {
        val hugePayload = """{"log":"${"A".repeat(DebugBridgePolicy.MAX_PAYLOAD_BYTES + 4096)}"}"""
        val client = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ -> DebugProviderOutcome.RawJson(hugePayload) }))

        val (status, resp) = client.fetchDiagnostics("dev.lethewind.bilispace", "events")
        assertEquals(200, status)
        assertTrue(resp.ok)
        assertTrue("Oversized diagnostics payload must be marked truncated", resp.truncated)

        // Reset blocked for non-whitelist package
        val (rBadStatus, rBadResp) = client.resetDiagnostics("com.other.app")
        assertEquals(403, rBadStatus)
        assertEquals("PACKAGE_NOT_ALLOWED", rBadResp.errorCode)

        // Reset allowed for whitelisted package
        val (rOkStatus, rOkResp) = client.resetDiagnostics("dev.lethewind.bilispace")
        assertEquals(200, rOkStatus)
        assertTrue(rOkResp.ok)
        assertEquals("reset", rOkResp.kind)
        assertEquals("dev.lethewind.bilispace.diagnostics", rOkResp.authority)

        // Null last_crash JSON payload (BiliSpace contract when no crash recorded) -> 200 OK with JsonNull
        val nullCrashClient = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ -> DebugProviderOutcome.RawJson("null") }))
        val (ncStatus, ncResp) = nullCrashClient.fetchDiagnostics("dev.lethewind.bilispace.compat3d", "last_crash")
        assertEquals(200, ncStatus)
        assertTrue(ncResp.ok)
        assertEquals("dev.lethewind.bilispace.compat3d.diagnostics", ncResp.authority)
        assertEquals("null", ncResp.data.toString())

        // Multi-row MatrixCursor("json") row combiner produces valid JSON array
        val combined = AndroidDebugDiagnosticsTransport.combineJsonRows(
            listOf("""{"id":1,"event":"play"}""", """{"id":2,"event":"pause"}"""),
        )
        assertEquals("""[{"id":1,"event":"play"},{"id":2,"event":"pause"}]""", combined)
    }

    @Test
    fun p1BridgeTimeoutCancelsSignalInterruptsWorkerAndPreventsSlotExhaustion() = runBlocking {
        val runner = BoundedTimeoutRunner(maxConcurrent = 1, threadNamePrefix = "TestBridge")
        try {
            val cancelInvoked = AtomicBoolean(false)
            val interrupted = CountDownLatch(1)
            val started = CountDownLatch(1)

            val t0 = System.currentTimeMillis()
            val res = runner.run(
                timeoutMs = 120L,
                onCancel = { cancelInvoked.set(true) },
            ) {
                started.countDown()
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                }
                "late"
            }
            val elapsed = System.currentTimeMillis() - t0

            assertTrue("Expected TimedOut, got $res", res is TimedExecutionResult.TimedOut)
            assertTrue("Timeout must return promptly without waiting for blocked IPC (elapsed=${elapsed}ms)", elapsed < 1_000L)
            assertTrue("onCancel (CancellationSignal) must be invoked on timeout", cancelInvoked.get())
            assertTrue("Worker thread must be interrupted on timeout", interrupted.await(1, TimeUnit.SECONDS))

            // Verify maxConcurrent=1 fails fast with Busy when the single slot is held
            val holdStarted = CountDownLatch(1)
            val releaseHold = CountDownLatch(1)
            val first = async(Dispatchers.Default) {
                runner.run(timeoutMs = 2_000L) {
                    holdStarted.countDown()
                    releaseHold.await(2, TimeUnit.SECONDS)
                    "first_ok"
                }
            }
            assertTrue("Expected first worker to acquire slot", holdStarted.await(1, TimeUnit.SECONDS))
            val second = runner.run(timeoutMs = 500L) { "second" }
            assertTrue("Second concurrent IPC must fail fast with Busy", second is TimedExecutionResult.Busy)
            releaseHold.countDown()
            val firstRes = first.await()
            assertTrue(firstRes is TimedExecutionResult.Completed)
        } finally {
            runner.shutdownNow()
        }
    }

    @Test
    fun p1RedactFallbackRedactsOversizedAndNonJsonQuotedAndHyphenatedSecretsBeforeBounding() = runBlocking {
        // 1. Oversized valid JSON with secret at the beginning AND after MAX_PAYLOAD_BYTES:
        //    must redact full JSON BEFORE truncating!
        val padding = "A".repeat(DebugBridgePolicy.MAX_PAYLOAD_BYTES + 2048)
        val hugeWithSecrets = """{"token":"TOP_SECRET_HEAD_999","api-key":"HYPHEN_SECRET_KEY","log":"$padding","refresh-token":"TAIL_SECRET_888"}"""
        val client1 = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ -> DebugProviderOutcome.RawJson(hugeWithSecrets) }))
        val (s1, r1) = client1.fetchDiagnostics("dev.lethewind.bilispace", "events")
        assertEquals(200, s1)
        assertTrue(r1.truncated)
        val out1 = r1.data.toString()
        assertFalse(out1.contains("TOP_SECRET_HEAD_999"))
        assertFalse(out1.contains("HYPHEN_SECRET_KEY"))
        assertFalse(out1.contains("TAIL_SECRET_888"))
        assertTrue(out1.contains(DiagnosticsRedactor.REDACTED))

        // 2. Non-JSON / broken truncated JSON fallback with quoted, hyphenated, and EOF-truncated secrets
        val brokenNonJson = """{"token":"quotedTok123", 'api-key':'hyphenKey456', "access-token": "accTok789", "x-api-key":"xKey000", "client-secret":"cSec111", refresh-token=refTok222, "password":"truncated_eof_secret"""
        val client2 = DebugBridgeClient(FakeTransport(onQuery = { _, _, _, _ -> DebugProviderOutcome.RawJson(brokenNonJson) }))
        val (s2, r2) = client2.fetchDiagnostics("dev.lethewind.bilispace", "events")
        assertEquals(200, s2)
        val out2 = r2.data.toString()
        for (leak in listOf("quotedTok123", "hyphenKey456", "accTok789", "xKey000", "cSec111", "refTok222", "truncated_eof_secret")) {
            assertFalse("Secret '$leak' leaked in non-JSON fallback: $out2", out2.contains(leak))
        }

        // 3. UTF-8 safe truncation preserves valid code points without exceeding maxBytes
        val chinese = "测试中文字符".repeat(20)
        val cut = DiagnosticsRedactor.truncateUtf8(chinese, 10)
        assertTrue(cut.toByteArray(StandardCharsets.UTF_8).size <= 10)
        assertEquals("测试中", cut)
    }

    @Test
    fun p2BridgeBoundsEnforcesPackageSignatureTrustAndStreamingCursorByteCap() {
        // 1. Trust policy: debuggable or same-signature dev.lethewind.* allowed; foreign release rejected
        assertNull(
            DebugBridgePolicy.verifyTargetPackageTrust(
                packageName = "dev.lethewind.bilispace",
                isDebuggable = true,
                sameSignatureAsPicoCu = false,
            ),
        )
        assertNull(
            DebugBridgePolicy.verifyTargetPackageTrust(
                packageName = "dev.lethewind.bilispace",
                isDebuggable = false,
                sameSignatureAsPicoCu = true,
            ),
        )
        assertNotNull(
            DebugBridgePolicy.verifyTargetPackageTrust(
                packageName = "dev.lethewind.rogue",
                isDebuggable = false,
                sameSignatureAsPicoCu = false,
            ),
        )
        // Cert pinning allowlist enforcement
        val goodCert = "aa:bb:cc:dd"
        assertNull(
            DebugBridgePolicy.verifyTargetPackageTrust(
                packageName = "dev.lethewind.bilispace",
                isDebuggable = true,
                sameSignatureAsPicoCu = false,
                targetCertSha256s = setOf("AABBCCDD"),
                trustedCertSha256Allowlist = setOf(goodCert),
            ),
        )
        assertNotNull(
            DebugBridgePolicy.verifyTargetPackageTrust(
                packageName = "dev.lethewind.bilispace",
                isDebuggable = true,
                sameSignatureAsPicoCu = false,
                targetCertSha256s = setOf("11223344"),
                trustedCertSha256Allowlist = setOf(goodCert),
            ),
        )

        // 2. Streaming cursor row combiner stops reading early instead of materializing all 10,000 rows
        val rowsConsumed = AtomicInteger(0)
        val hugeSeq = sequence {
            for (i in 1..10_000) {
                rowsConsumed.incrementAndGet()
                yield("""{"seq":$i,"event":"frame_$i","payload":"${"x".repeat(120)}"}""")
            }
        }
        val (boundedJson, truncated) = AndroidDebugDiagnosticsTransport.combineJsonRowsBounded(
            rows = hugeSeq,
            kind = "events",
            maxBytes = 1024,
        )
        assertTrue("Oversized cursor must be marked truncated", truncated)
        assertTrue(boundedJson.toByteArray(StandardCharsets.UTF_8).size <= 1024)
        assertTrue("Cursor must stop early (consumed=${rowsConsumed.get()})", rowsConsumed.get() < 20)
    }

    @Test
    fun p2BiliSpaceCrossContractAlignsAuthorityCallQueryAndJsonSchema() = runBlocking {
        // Mirrors BiliSpace DebugDiagnosticsProvider.kt & DiagnosticsRecorder.kt (Lethewind/bilispace)
        val bilispaceSummary = """
            {
              "schema": 1,
              "time_ms": 1760000001000,
              "app": {"package":"dev.lethewind.bilispace","variant":"spatial","version":"1.5.0","version_code":"15"},
              "page": {"route":"player","tab":"HOME","logged_in":true,"error_banner":false},
              "window": {"activity":"MainActivity","width_px":2640,"height_px":1600,"density":2.0,"width_dp":1320,"height_dp":800},
              "event_count": 2,
              "event_total": 2,
              "errors": [],
              "player_counters": {"first_frame": 1},
              "player_error_codes": {},
              "last_stream": "DASH 1080p",
              "last_crash_time_ms": null
            }
        """.trimIndent()
        val bilispaceEvents = """
            [
              {"seq":1,"time_ms":1760000000100,"thread":"main","event":"DASH 1080p"},
              {"seq":2,"time_ms":1760000000500,"thread":"main","event":"first frame"},
              {"seq":3,"time_ms":1760000000900,"thread":"main","event":"playback stall"}
            ]
        """.trimIndent()
        val bilispaceCrash = """
            {
              "schema": 1,
              "time_ms": 1760000000950,
              "app": {"package":"dev.lethewind.bilispace","variant":"spatial","version":"1.5.0","version_code":"15"},
              "thread": "main",
              "error": {"type":"java.lang.IllegalStateException","message":"decoder failed","causes":[],"at":"Player.kt:42"},
              "stack": "java.lang.IllegalStateException: decoder failed",
              "page": null,
              "window": null,
              "recent_events": []
            }
        """.trimIndent()

        val client = DebugBridgeClient(
            FakeTransport(
                onQuery = { _, kind, _, _ ->
                    when (kind) {
                        "summary" -> DebugProviderOutcome.RawJson(bilispaceSummary)
                        "events" -> DebugProviderOutcome.RawJson(bilispaceEvents)
                        "last_crash" -> DebugProviderOutcome.RawJson(bilispaceCrash)
                        else -> DebugProviderOutcome.Unavailable("unknown")
                    }
                },
                onReset = { DebugProviderOutcome.RawJson("""{"ok":true}""") },
            ),
        )

        // Authority & URI contract for both spatial and compat3d flavors
        assertEquals("dev.lethewind.bilispace.diagnostics", DebugBridgePolicy.authorityFor(DebugBridgePolicy.DEFAULT_PACKAGE))
        assertEquals("dev.lethewind.bilispace.compat3d.diagnostics", DebugBridgePolicy.authorityFor(DebugBridgePolicy.COMPAT3D_PACKAGE))

        // 1. summary
        val (sSum, rSum) = client.fetchDiagnostics(DebugBridgePolicy.DEFAULT_PACKAGE, "summary")
        assertEquals(200, sSum)
        val sumObj = rSum.data!!.jsonObject
        assertEquals("1", sumObj["schema"]!!.jsonPrimitive.content)
        assertEquals("DASH 1080p", sumObj["last_stream"]!!.jsonPrimitive.content)

        // 2. events with sinceMs & limit filtering on BiliSpace's "time_ms" field
        val (sEv, rEv) = client.fetchDiagnostics(DebugBridgePolicy.DEFAULT_PACKAGE, "events", limit = 1, sinceMs = 1760000000400L)
        assertEquals(200, sEv)
        val filteredArr = rEv.data!!.jsonArray
        assertEquals(1, filteredArr.size)
        assertEquals("3", filteredArr[0].jsonObject["seq"]!!.jsonPrimitive.content)

        // 3. 1-row MatrixCursor("json") for events wraps single event object into a 1-element JSON array
        val (oneRowEvents, oneRowTrunc) = AndroidDebugDiagnosticsTransport.combineJsonRowsBounded(
            sequenceOf("""{"seq":1,"time_ms":1760000000100,"thread":"main","event":"first frame"}"""),
            kind = "events",
        )
        assertFalse(oneRowTrunc)
        assertTrue(oneRowEvents.startsWith("[") && oneRowEvents.endsWith("]"))

        // 4. last_crash & reset
        val (sCrash, rCrash) = client.fetchDiagnostics(DebugBridgePolicy.COMPAT3D_PACKAGE, "last_crash")
        assertEquals(200, sCrash)
        assertEquals("dev.lethewind.bilispace.compat3d.diagnostics", rCrash.authority)
        assertEquals("main", rCrash.data!!.jsonObject["thread"]!!.jsonPrimitive.content)

        val (sReset, rReset) = client.resetDiagnostics(DebugBridgePolicy.DEFAULT_PACKAGE)
        assertEquals(200, sReset)
        assertEquals("true", rReset.data!!.jsonObject["ok"]!!.jsonPrimitive.content)
    }

    @Test
    fun perPackageCapKeepsSlotsForOtherAppsWhileOneAppHangs() = runBlocking {
        val runner = BoundedTimeoutRunner(maxConcurrent = 4, threadNamePrefix = "TestCap", maxPerKey = 2)
        val release = CountDownLatch(1)
        try {
            // Uninterruptible hang: the caller times out, but the worker still occupies its thread
            fun hang() {
                while (release.count > 0) runCatching { release.await(5, TimeUnit.SECONDS) }
            }
            repeat(2) { assertTrue(runner.run(50L, key = "a") { hang() } is TimedExecutionResult.TimedOut) }
            assertTrue("third call for the hung app", runner.run(500L, key = "a") { 1 } is TimedExecutionResult.Busy)
            repeat(5) { assertEquals(TimedExecutionResult.Completed(1), runner.run(1_000L, key = "b") { 1 }) }

            release.countDown()
            var last: TimedExecutionResult<Int> = TimedExecutionResult.Busy("")
            for (i in 0 until 100) {
                last = runner.run(1_000L, key = "a") { 1 }
                if (last is TimedExecutionResult.Completed) break
                Thread.sleep(20)
            }
            assertEquals("slots return once the workers do", TimedExecutionResult.Completed(1), last)
        } finally {
            release.countDown()
            runner.shutdownNow()
        }
    }
}
