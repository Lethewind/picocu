package dev.lethewind.picocu

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.ArrayDeque
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin Challenge-Response UDP discovery protocol codec (V2).
 * Never emits plaintext Bearer token or device serial numbers.
 */
object DiscoveryProtocol {
    const val PROBE_V2_PREFIX = "PICOCU_DISCOVER_V2:"
    const val NSD_SERVICE_TYPE = "_picocu._tcp."
    const val MAX_PROBE_BYTES = 256
    const val MIN_NONCE_HEX_LEN = 16
    const val MAX_NONCE_HEX_LEN = 64

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    /**
     * Parses a V2 probe ("PICOCU_DISCOVER_V2:<random_nonce_hex>") and returns
     * the normalized lowercase hex nonce, or null if invalid.
     */
    fun parseProbeNonce(bytes: ByteArray, length: Int): String? {
        if (length <= 0 || length > MAX_PROBE_BYTES) return null
        val text = String(bytes, 0, length, StandardCharsets.UTF_8).trim()
        if (!text.startsWith(PROBE_V2_PREFIX)) return null
        val nonce = text.substring(PROBE_V2_PREFIX.length).trim()
        if (nonce.length !in MIN_NONCE_HEX_LEN..MAX_NONCE_HEX_LEN) return null
        for (ch in nonce) {
            val isHex = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
            if (!isHex) return null
        }
        return nonce.lowercase()
    }

    fun isValidProbe(bytes: ByteArray, length: Int): Boolean = parseProbeNonce(bytes, length) != null

    /**
     * Computes HMAC-SHA256(token, "picocu-discover:<nonce>:<deviceIp>:<port>") as lowercase hex.
     * Binding the device's own LAN IP into the signed plaintext prevents same-LAN relay spoofing.
     */
    fun computeDiscoveryHmac(token: String, nonce: String, port: Int, deviceIp: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val normIp = deviceIp.trim().lowercase()
        val msg = "picocu-discover:${nonce.lowercase()}:$normIp:$port".toByteArray(StandardCharsets.UTF_8)
        return LocalHttpServer.bytesToHex(mac.doFinal(msg))
    }

    fun verifyDiscoveryHmac(
        token: String,
        nonce: String,
        port: Int,
        deviceIp: String?,
        candidateHmac: String?,
    ): Boolean {
        if (candidateHmac.isNullOrBlank() || deviceIp.isNullOrBlank()) return false
        val expected = computeDiscoveryHmac(token, nonce, port, deviceIp)
        return MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.US_ASCII),
            candidateHmac.trim().lowercase().toByteArray(StandardCharsets.US_ASCII),
        )
    }

    fun encodeResponse(payload: DiscoveryPayload): ByteArray {
        return json.encodeToString(payload).toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeResponse(bytes: ByteArray, length: Int = bytes.size): DiscoveryPayload? {
        if (length <= 0) return null
        val text = String(bytes, 0, length, StandardCharsets.UTF_8).trim()
        return runCatching { json.decodeFromString<DiscoveryPayload>(text) }.getOrNull()
    }

    fun sanitizeNsdServiceName(model: String): String {
        val cleaned = model.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)
        return if (cleaned.isEmpty()) "PicoCU" else "PicoCU-$cleaned"
    }
}

/**
 * Simple per-IP sliding-window rate limiter (default: max 2 probes per second per IP).
 */
class DiscoveryRateLimiter(
    private val maxPerWindow: Int = MAX_PROBES_PER_IP_PER_SEC,
    private val windowMs: Long = 1_000L,
    private val maxTrackedIps: Int = 256,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val history = LinkedHashMap<String, ArrayDeque<Long>>(16, 0.75f, true)

    fun allow(ip: String?): Boolean {
        if (ip.isNullOrBlank()) return false
        val now = clockMs()
        synchronized(lock) {
            val deque = history.getOrPut(ip) { ArrayDeque<Long>() }
            while (true) {
                val oldest = deque.peekFirst() ?: break
                if (now - oldest >= windowMs) {
                    deque.removeFirst()
                } else {
                    break
                }
            }
            if (deque.size >= maxPerWindow) {
                return false
            }
            deque.addLast(now)
            if (history.size > maxTrackedIps) {
                val eldestKey = history.entries.firstOrNull()?.key
                if (eldestKey != null && eldestKey != ip) {
                    history.remove(eldestKey)
                }
            }
            return true
        }
    }

    companion object {
        const val MAX_PROBES_PER_IP_PER_SEC = 2
    }
}

/**
 * Dual-mechanism LAN discovery responder:
 * 1. Challenge-Response UDP discovery server on 0.0.0.0:18769
 *    (strictly RFC1918 / loopback peers only, per-IP rate limited, HMAC-SHA256 authenticated).
 * 2. Optional Android NsdManager registration (_picocu._tcp. on port 18768) with retryable failure handling.
 */
class LanDiscoveryServer(
    val udpPort: Int = LanAuthManager.DISCOVERY_PORT,
    val lanHttpPort: Int = LanAuthManager.LAN_PORT,
    private val peerValidator: (InetAddress?) -> Boolean = LanAuthManager::isRfc1918OrLoopback,
    private val tokenProvider: (() -> String)? = null,
    private val rateLimiter: DiscoveryRateLimiter = DiscoveryRateLimiter(),
    private val localIpResolver: (InetAddress?) -> String? = ::resolveLocalIpForPeer,
    private val payloadProvider: () -> DiscoveryPayload,
) {
    private var scope: CoroutineScope? = null
    private var socket: DatagramSocket? = null
    private var listenJob: Job? = null

    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var isNsdRegistered: Boolean = false
        private set

    fun start(context: Context? = null) {
        if (!isRunning) {
            val ds = DatagramSocket(null)
            try {
                ds.reuseAddress = true
                ds.broadcast = true
                ds.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), udpPort))
            } catch (t: Throwable) {
                runCatching { ds.close() }
                throw t
            }
            socket = ds
            val exceptionHandler = CoroutineExceptionHandler { _, _ -> }
            val srvScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
            scope = srvScope
            isRunning = true

            listenJob = srvScope.launch {
                val buf = ByteArray(512)
                try {
                    while (isActive && !ds.isClosed) {
                        val packet = DatagramPacket(buf, buf.size)
                        try {
                            ds.receive(packet)
                        } catch (_: SocketException) {
                            break
                        } catch (_: Throwable) {
                            continue
                        }

                        val sender = packet.address
                        if (!peerValidator(sender)) {
                            continue
                        }
                        if (!rateLimiter.allow(sender?.hostAddress)) {
                            continue
                        }
                        val nonce = DiscoveryProtocol.parseProbeNonce(packet.data, packet.length)
                            ?: continue

                        runCatching {
                            val base = payloadProvider()
                            val localIp = localIpResolver(sender)?.trim()?.takeIf { it.isNotEmpty() }
                                ?: return@runCatching
                            val hmac = tokenProvider?.invoke()
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { tok -> DiscoveryProtocol.computeDiscoveryHmac(tok, nonce, base.port, localIp) }
                            val signed = base.copy(
                                deviceIp = localIp,
                                challengeEcho = nonce,
                                hmac = hmac,
                            )
                            val replyBytes = DiscoveryProtocol.encodeResponse(signed)
                            val reply = DatagramPacket(replyBytes, replyBytes.size, sender, packet.port)
                            ds.send(reply)
                        }
                    }
                } finally {
                    isRunning = false
                }
            }
        }

        if (context != null) {
            registerNsdGracefully(context)
        }
    }

    fun stop() {
        isRunning = false
        try {
            socket?.close()
        } catch (_: Throwable) {
        }
        socket = null
        listenJob?.cancel()
        listenJob = null
        scope?.cancel()
        scope = null
        unregisterNsdGracefully()
    }

    private fun registerNsdGracefully(context: Context) {
        if (nsdListener != null) return
        runCatching {
            val mgr = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
                ?: return@runCatching
            val info = NsdServiceInfo().apply {
                serviceName = DiscoveryProtocol.sanitizeNsdServiceName(Build.MODEL ?: "Pico")
                serviceType = DiscoveryProtocol.NSD_SERVICE_TYPE
                port = lanHttpPort
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                    isNsdRegistered = true
                    Log.i(TAG, "NSD registered: ${serviceInfo.serviceName} (${serviceInfo.serviceType}) port=${serviceInfo.port}")
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    isNsdRegistered = false
                    nsdListener = null
                    nsdManager = null
                    Log.w(TAG, "NSD registration failed (code=$errorCode), cleared listener for future retry")
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                    isNsdRegistered = false
                    Log.i(TAG, "NSD unregistered: ${serviceInfo.serviceName}")
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    isNsdRegistered = false
                    nsdListener = null
                    nsdManager = null
                    Log.w(TAG, "NSD unregistration failed (code=$errorCode)")
                }
            }
            nsdManager = mgr
            nsdListener = listener
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { t ->
            Log.w(TAG, "NSD unavailable or failed to register; continuing with UDP discovery only", t)
            nsdManager = null
            nsdListener = null
            isNsdRegistered = false
        }
    }

    private fun unregisterNsdGracefully() {
        val mgr = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        isNsdRegistered = false
        if (mgr != null && listener != null) {
            runCatching { mgr.unregisterService(listener) }
                .onFailure { t -> Log.w(TAG, "Failed to unregister NSD cleanly", t) }
        }
    }

    companion object {
        private const val TAG = "PicoCU-Discovery"

        /**
         * Determines the device's own local IP address that routes to [peer] without sending packets.
         */
        fun resolveLocalIpForPeer(peer: InetAddress?): String? {
            if (peer == null) return LanAuthManager.getLocalRfc1918Addresses().firstOrNull()
            if (peer.isLoopbackAddress) return "127.0.0.1"
            val routed = runCatching {
                DatagramSocket().use { probe ->
                    probe.connect(peer, 9)
                    probe.localAddress?.hostAddress
                }
            }.getOrNull()
            if (!routed.isNullOrBlank() && routed != "0.0.0.0" && routed != "::") {
                return routed
            }
            return LanAuthManager.getLocalRfc1918Addresses().firstOrNull()
        }
    }
}
