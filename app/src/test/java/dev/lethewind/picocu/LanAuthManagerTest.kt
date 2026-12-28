package dev.lethewind.picocu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class LanAuthManagerTest {

    @Test
    fun validatesRfc1918AndLoopbackAddressesStrictly() {
        val allowed = listOf(
            "127.0.0.1",
            "127.10.20.30",
            "::1",
            "10.0.0.0",
            "10.255.255.255",
            "172.16.0.0",
            InetAddress.getByAddress(byteArrayOf(172.toByte(), 24, 0, 1)).hostAddress,
            "172.31.255.255",
            "192.168.0.0",
            "192.168.255.255",
            "::ffff:192.168.0.0",
        )
        for (ip in allowed) {
            assertTrue("Expected allowed: $ip", LanAuthManager.isRfc1918OrLoopback(InetAddress.getByName(ip)))
        }

        val rejected = listOf(
            "203.0.113.8",
            "192.0.2.1",
            "9.255.255.255",
            "11.0.0.1",
            "100.64.0.1",
            "169.254.1.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.167.1.1",
            "192.169.1.1",
            "2001:4860:4860::8888",
            "fe80::1",
        )
        for (ip in rejected) {
            assertFalse("Expected rejected: $ip", LanAuthManager.isRfc1918OrLoopback(InetAddress.getByName(ip)))
        }
        assertFalse(LanAuthManager.isRfc1918OrLoopback(null))
    }

    @Test
    fun defaultsLanDisabledAndGeneratesPersistsVerifiesAndRotatesBearerToken() {
        val store = InMemoryLanStore()
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "picocu_tok_test_${System.nanoTime()}").apply { mkdirs() }
        val tokenFile = File(tmpDir, LanAuthManager.TOKEN_FILE_NAME)
        try {
            val mgr = LanAuthManager(
                store = store,
                onTokenPersisted = { LanAuthManager.writePrivateTokenFile(tokenFile, it) },
            )

            // P2-1: LAN must be disabled by default until explicitly enabled
            assertFalse(LanAuthManager.DEFAULT_LAN_ENABLED)
            assertFalse(mgr.isLanEnabled())
            mgr.setLanEnabled(true)
            assertTrue(mgr.isLanEnabled())
            mgr.setLanEnabled(false)
            assertFalse(mgr.isLanEnabled())

            val tok1 = mgr.getOrCreateToken()
            assertEquals(64, tok1.length)
            assertTrue(LanAuthManager.isValidTokenFormat(tok1))
            assertEquals(tok1, mgr.getOrCreateToken())
            assertEquals(tok1, tokenFile.readText().trim())

            // Re-creating manager against same store loads identical token
            val mgr2 = LanAuthManager(store)
            assertEquals(tok1, mgr2.getOrCreateToken())

            // Constant-time token and header checks
            assertTrue(mgr.verifyToken(tok1))
            assertTrue(mgr.verifyAuthorizationHeader("Bearer $tok1"))
            assertTrue(mgr.verifyAuthorizationHeader("bearer $tok1"))
            assertFalse(mgr.verifyToken(null))
            assertFalse(mgr.verifyToken(""))
            assertFalse(mgr.verifyToken(tok1.dropLast(1) + if (tok1.endsWith("0")) "1" else "0"))
            assertFalse(mgr.verifyAuthorizationHeader(null))
            assertFalse(mgr.verifyAuthorizationHeader("Basic $tok1"))
            assertFalse(mgr.verifyAuthorizationHeader(tok1))
            assertFalse(mgr.verifyAuthorizationHeader("Bearer $tok1 extra"))

            assertNull(LanAuthManager.extractBearerToken("Basic abc"))
            assertEquals(tok1, LanAuthManager.extractBearerToken("Bearer $tok1"))

            val masked = LanAuthManager.maskToken(tok1)
            assertTrue(masked.matches(Regex("SHA256-[0-9a-f]{8}")))
            assertEquals(masked, mgr.getTokenPreview())
            assertFalse(masked.contains(tok1.substring(10, 20)))

            // Rotation invalidates old token and updates private token file
            val tok2 = mgr.rotateToken()
            assertEquals(64, tok2.length)
            assertNotEquals(tok1, tok2)
            assertFalse(mgr.verifyToken(tok1))
            assertTrue(mgr.verifyToken(tok2))
            assertEquals(tok2, tokenFile.readText().trim())
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
