package dev.lethewind.picocu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

class LanDiscoveryServerTest {

    private fun pickFreeUdpPort(): Int = DatagramSocket(0).use { it.localPort }

    @Test
    fun discoveryV2ProtocolChallengeResponseAndHmacWithoutPlaintextToken() {
        val nonce = "0123456789abcdef0123456789abcdef"
        val validProbe = "${DiscoveryProtocol.PROBE_V2_PREFIX}$nonce"
        assertEquals(nonce, DiscoveryProtocol.parseProbeNonce(validProbe.toByteArray(), validProbe.length))
        assertEquals(
            nonce,
            DiscoveryProtocol.parseProbeNonce("  ${DiscoveryProtocol.PROBE_V2_PREFIX}${nonce.uppercase()}\n".toByteArray(), validProbe.length + 3),
        )

        // V1 probes, short nonces, and non-hex nonces must be rejected
        assertNull(DiscoveryProtocol.parseProbeNonce("PICOCU_DISCOVER_V1".toByteArray(), 18))
        assertNull(DiscoveryProtocol.parseProbeNonce("PICOCU_DISCOVER_V2:1234".toByteArray(), 23))
        assertNull(DiscoveryProtocol.parseProbeNonce("PICOCU_DISCOVER_V2:zzzzzzzzzzzzzzzz".toByteArray(), 35))
        assertNull(DiscoveryProtocol.parseProbeNonce("OTHER_PROBE".toByteArray(), 11))
        assertNull(DiscoveryProtocol.parseProbeNonce(ByteArray(0), 0))

        val secretToken = "deadbeef".repeat(8)
        val deviceIp = "192.0.2.22"
        val mac = DiscoveryProtocol.computeDiscoveryHmac(secretToken, nonce, 18768, deviceIp)
        assertTrue(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, nonce, 18768, deviceIp, mac))
        // Different token / nonce / port / relayed source IP must all fail verification
        assertFalse(DiscoveryProtocol.verifyDiscoveryHmac("0".repeat(64), nonce, 18768, deviceIp, mac))
        assertFalse(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, "fedcba9876543210fedcba9876543210", 18768, deviceIp, mac))
        assertFalse(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, nonce, 18769, deviceIp, mac))
        assertFalse(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, nonce, 18768, "192.0.2.99", mac))
        assertFalse(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, nonce, 18768, null, mac))

        val payload = DiscoveryPayload(
            ok = true,
            service = "picocu",
            version = "0.3.0",
            port = 18768,
            model = "PICO Example",
            sdkInt = 34,
            serviceConnected = true,
            deviceIp = deviceIp,
            challengeEcho = nonce,
            hmac = mac,
        )
        val encoded = DiscoveryProtocol.encodeResponse(payload)
        val rawJson = String(encoded, StandardCharsets.UTF_8)
        assertFalse("Discovery payload must never contain plaintext token", rawJson.contains(secretToken, ignoreCase = true))
        assertFalse("Discovery payload must never contain token field", rawJson.contains("\"token\"", ignoreCase = true))
        assertFalse("Discovery payload must never contain serial", rawJson.contains("serial", ignoreCase = true))

        val decoded = DiscoveryProtocol.decodeResponse(encoded)
        assertNotNull(decoded)
        assertEquals(payload, decoded)
        assertEquals("PicoCU-PICOExample", DiscoveryProtocol.sanitizeNsdServiceName("PICO Example!@#"))
    }

    @Test
    fun rateLimiterEnforcesTwoProbesPerSecondPerIp() {
        val now = AtomicLong(10_000L)
        val limiter = DiscoveryRateLimiter(maxPerWindow = 2, windowMs = 1_000L, clockMs = { now.get() })

        assertTrue(limiter.allow("192.0.2.10"))
        now.addAndGet(200L)
        assertTrue(limiter.allow("192.0.2.10"))
        now.addAndGet(200L)
        // 3rd probe within 1 second from same IP -> blocked
        assertFalse(limiter.allow("192.0.2.10"))
        // Different IP is unaffected
        assertTrue(limiter.allow("192.0.2.11"))

        // Advance past first probe window -> allowed again
        now.addAndGet(700L)
        assertTrue(limiter.allow("192.0.2.10"))
    }

    @Test
    fun udpServerRepliesWithChallengeHmacRateLimitsAndDropsUnauthorizedPeers() {
        val port = pickFreeUdpPort()
        val secretToken = "abcdef0123456789".repeat(4)
        val server = LanDiscoveryServer(
            udpPort = port,
            lanHttpPort = 18768,
            tokenProvider = { secretToken },
            payloadProvider = {
                DiscoveryPayload(
                    ok = true,
                    service = "picocu",
                    version = "0.2.1",
                    port = 18768,
                    model = "PICO Example",
                    sdkInt = 34,
                    serviceConnected = true,
                )
            },
        )
        server.start(context = null)
        try {
            DatagramSocket().use { client ->
                client.soTimeout = 1500
                val nonce1 = "11112222333344445555666677778888"
                val probe1 = "${DiscoveryProtocol.PROBE_V2_PREFIX}$nonce1".toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(probe1, probe1.size, InetAddress.getByName("127.0.0.1"), port))

                val replyBuf = ByteArray(1024)
                val replyPacket = DatagramPacket(replyBuf, replyBuf.size)
                client.receive(replyPacket)

                val decoded = DiscoveryProtocol.decodeResponse(replyPacket.data, replyPacket.length)
                assertNotNull(decoded)
                assertEquals("picocu", decoded!!.service)
                assertEquals("0.2.1", decoded.version)
                assertEquals(18768, decoded.port)
                assertEquals(nonce1, decoded.challengeEcho)
                assertEquals("127.0.0.1", decoded.deviceIp)
                assertTrue(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, nonce1, 18768, "127.0.0.1", decoded.hmac))
                assertFalse(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, nonce1, 18768, "192.0.2.99", decoded.hmac))

                // 2nd probe within same second succeeds
                val nonce2 = "aaaa222233334444555566667777bbbb"
                val probe2 = "${DiscoveryProtocol.PROBE_V2_PREFIX}$nonce2".toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(probe2, probe2.size, InetAddress.getByName("127.0.0.1"), port))
                val replyPacket2 = DatagramPacket(replyBuf, replyBuf.size)
                client.receive(replyPacket2)
                val decoded2 = DiscoveryProtocol.decodeResponse(replyPacket2.data, replyPacket2.length)
                assertNotNull(decoded2)
                assertEquals(nonce2, decoded2!!.challengeEcho)
                assertEquals("127.0.0.1", decoded2.deviceIp)
                assertTrue(DiscoveryProtocol.verifyDiscoveryHmac(secretToken, nonce2, 18768, "127.0.0.1", decoded2.hmac))

                // 3rd rapid probe within same second -> rate-limited (dropped)
                client.soTimeout = 300
                val nonce3 = "cccc222233334444555566667777dddd"
                val probe3 = "${DiscoveryProtocol.PROBE_V2_PREFIX}$nonce3".toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(probe3, probe3.size, InetAddress.getByName("127.0.0.1"), port))
                try {
                    client.receive(DatagramPacket(replyBuf, replyBuf.size))
                    fail("Expected 3rd rapid probe within 1s to be rate-limited")
                } catch (_: SocketTimeoutException) {
                    // expected
                }
            }
        } finally {
            server.stop()
        }

        // Peer validator rejection test (simulating public IP)
        val port2 = pickFreeUdpPort()
        val blockedServer = LanDiscoveryServer(
            udpPort = port2,
            peerValidator = { false },
            tokenProvider = { secretToken },
            payloadProvider = {
                DiscoveryPayload(version = "0.2.1", port = 18768, model = "PICO", sdkInt = 34, serviceConnected = true)
            },
        )
        blockedServer.start(context = null)
        try {
            DatagramSocket().use { client ->
                client.soTimeout = 300
                val probe = "${DiscoveryProtocol.PROBE_V2_PREFIX}0123456789abcdef0123456789abcdef".toByteArray(StandardCharsets.UTF_8)
                client.send(DatagramPacket(probe, probe.size, InetAddress.getByName("127.0.0.1"), port2))
                try {
                    client.receive(DatagramPacket(ByteArray(512), 512))
                    fail("Expected timeout when peer is rejected")
                } catch (_: SocketTimeoutException) {
                    // expected
                }
            }
        } finally {
            blockedServer.stop()
        }
    }
}
