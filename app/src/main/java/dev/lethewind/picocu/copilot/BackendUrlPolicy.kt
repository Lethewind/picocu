package dev.lethewind.picocu.copilot

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.util.Locale

fun interface DnsResolver {
    fun resolve(host: String): List<InetAddress>
}

data class ValidatedEndpoint(
    val url: URL,
    val host: String,
    val port: Int,
    val resolvedAddresses: List<InetAddress>,
    val isHttps: Boolean,
) {
    /** Original validated URL preserving the hostname (used for HTTPS TLS SNI & certificate checks). */
    val originalUrl: URL
        get() = url

    /** Validated IP address pinned for plaintext HTTP outbound TCP connections to prevent DNS rebinding. */
    val pinnedAddress: InetAddress
        get() = resolvedAddresses.first()

    /** URL-safe IP literal (bracketed for IPv6, without scope zone suffix). */
    val pinnedIpLiteral: String
        get() {
            val raw = pinnedAddress.hostAddress?.substringBefore('%') ?: host
            return if (raw.contains(':') && !raw.startsWith("[")) "[$raw]" else raw
        }

    /** Original HTTP Host header value preserved when connecting via pinned IP. */
    val hostHeaderValue: String
        get() {
            val formattedHost = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
            val defaultPort = if (isHttps) 443 else 80
            return if (port == defaultPort) formattedHost else "$formattedHost:$port"
        }

    /**
     * Constructs a plaintext HTTP URL pointing directly at [pinnedAddress] while preserving
     * path and query, eliminating any second OS DNS lookup on connect.
     */
    fun buildPinnedHttpUrl(): URL {
        val filePart = url.file.ifEmpty { "" }
        return URL(url.protocol, pinnedIpLiteral, port, filePart)
    }
}

sealed interface UrlPolicyResult {
    data class Allowed(val endpoint: ValidatedEndpoint) : UrlPolicyResult
    data class Denied(val reason: String, val code: BackendError = BackendError.URL_POLICY_DENIED) : UrlPolicyResult
}

/**
 * Enforces transport & SSRF safety rules for Copilot backend URLs before any socket is opened:
 * 1. Public internet hosts MUST use HTTPS.
 * 2. Plaintext HTTP is ONLY permitted for loopback or RFC1918 private LAN addresses AND requires
 *    explicit user opt-in (`allowPlaintextLan == true`).
 * 3. Validates the *actual resolved IP addresses* via [dnsResolver] to mitigate DNS rebinding / SSRF.
 * 4. Rejects userinfo in URLs and provides cross-host redirect detection.
 */
class BackendUrlPolicy(
    private val dnsResolver: DnsResolver = DnsResolver { host ->
        InetAddress.getAllByName(host).toList()
    },
) {
    fun validate(rawUrl: String, allowPlaintextLan: Boolean = false): UrlPolicyResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            return UrlPolicyResult.Denied("Backend URL must not be empty")
        }
        if (trimmed.any { it.isISOControl() || it.isWhitespace() }) {
            return UrlPolicyResult.Denied("Backend URL contains illegal whitespace or control characters")
        }

        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            return UrlPolicyResult.Denied("Malformed backend URL: ${e.message ?: "parse error"}")
        }

        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") {
            return UrlPolicyResult.Denied("Unsupported URL scheme '${scheme ?: ""}'; only https:// or LAN http:// allowed")
        }

        if (!uri.rawUserInfo.isNullOrEmpty()) {
            return UrlPolicyResult.Denied("Embedded credentials (userinfo) in backend URL are forbidden")
        }

        val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")
        if (host.isNullOrEmpty()) {
            return UrlPolicyResult.Denied("Backend URL must specify a host")
        }

        val port = when {
            uri.port in 1..65535 -> uri.port
            uri.port == -1 -> if (scheme == "https") 443 else 80
            else -> return UrlPolicyResult.Denied("Invalid port in backend URL: ${uri.port}")
        }

        val url = try {
            uri.toURL()
        } catch (e: Exception) {
            return UrlPolicyResult.Denied("Invalid backend URL: ${e.message ?: "conversion error"}")
        }

        val resolved = try {
            dnsResolver.resolve(host)
        } catch (e: Exception) {
            return UrlPolicyResult.Denied("Failed to resolve host '$host': ${e.message ?: "DNS error"}")
        }

        if (resolved.isEmpty()) {
            return UrlPolicyResult.Denied("Host '$host' resolved to no IP addresses")
        }

        for (addr in resolved) {
            if (isDisallowedSpecialAddress(addr)) {
                return UrlPolicyResult.Denied("Host '$host' resolved to forbidden address category (${addr.hostAddress})")
            }
        }

        val isHttps = scheme == "https"
        if (!isHttps) {
            if (!allowPlaintextLan) {
                return UrlPolicyResult.Denied(
                    "Plaintext http:// requires explicit user confirmation (allowPlaintextLan=true) and is limited to loopback/RFC1918 LAN",
                )
            }
            val nonPrivate = resolved.firstOrNull { !isLoopbackOrRfc1918(it) }
            if (nonPrivate != null) {
                return UrlPolicyResult.Denied(
                    "Plaintext http:// is forbidden for non-RFC1918/public address (${nonPrivate.hostAddress}); use https://",
                )
            }
        } else if (!allowPlaintextLan) {
            val privateAddr = resolved.firstOrNull { isLoopbackOrRfc1918(it) }
            if (privateAddr != null) {
                return UrlPolicyResult.Denied(
                    "HTTPS host '$host' resolved to loopback/RFC1918 private address (${privateAddr.hostAddress}); enable LAN opt-in explicitly if intended",
                )
            }
        }

        return UrlPolicyResult.Allowed(
            ValidatedEndpoint(
                url = url,
                host = host,
                port = port,
                resolvedAddresses = resolved,
                isHttps = isHttps,
            ),
        )
    }

    fun isRedirectStatus(statusCode: Int): Boolean =
        statusCode == 301 || statusCode == 302 || statusCode == 303 || statusCode == 307 || statusCode == 308

    fun isCrossHostRedirect(original: URL, locationHeader: String?): Boolean {
        if (locationHeader.isNullOrBlank()) return true
        val target = try {
            URL(original, locationHeader.trim())
        } catch (_: Exception) {
            return true
        }
        val origPort = if (original.port != -1) original.port else original.defaultPort
        val targetPort = if (target.port != -1) target.port else target.defaultPort
        return !original.protocol.equals(target.protocol, ignoreCase = true) ||
            !original.host.equals(target.host, ignoreCase = true) ||
            origPort != targetPort
    }

    companion object {
        fun isDisallowedSpecialAddress(addr: InetAddress): Boolean {
            if (addr.isAnyLocalAddress || addr.isMulticastAddress || addr.isLinkLocalAddress) {
                return true
            }
            if (addr is Inet4Address) {
                val b = addr.address
                val b0 = b[0].toInt() and 0xFF
                val b1 = b[1].toInt() and 0xFF
                val b2 = b[2].toInt() and 0xFF
                val b3 = b[3].toInt() and 0xFF
                // 0.0.0.0/8 ("this" network)
                if (b0 == 0) return true
                // 169.254.0.0/16 (link-local / cloud metadata)
                if (b0 == 169 && b1 == 254) return true
                // 255.255.255.255 (limited broadcast)
                if (b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255) return true
            }
            return false
        }

        fun isLoopbackOrRfc1918(addr: InetAddress): Boolean {
            if (addr.isLoopbackAddress) return true
            if (addr is Inet4Address) {
                return isRfc1918Ipv4Bytes(addr.address)
            }
            if (addr is Inet6Address) {
                val b = addr.address
                // Check IPv4-mapped IPv6 (::ffff:0:0/96)
                if (isIpv4MappedIpv6(b)) {
                    val v4 = byteArrayOf(b[12], b[13], b[14], b[15])
                    return (v4[0].toInt() and 0xFF) == 127 || isRfc1918Ipv4Bytes(v4)
                }
                // IPv6 loopback ::1 already caught by isLoopbackAddress.
                // Strictly reject public IPv6; allow ULA fc00::/7 only? No — keep strictly loopback or RFC1918 IPv4.
                return false
            }
            return false
        }

        private fun isRfc1918Ipv4Bytes(b: ByteArray): Boolean {
            if (b.size != 4) return false
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            return b0 == 10 ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168)
        }

        private fun isIpv4MappedIpv6(b: ByteArray): Boolean {
            if (b.size != 16) return false
            for (i in 0 until 10) {
                if (b[i].toInt() != 0) return false
            }
            return (b[10].toInt() and 0xFF) == 0xFF && (b[11].toInt() and 0xFF) == 0xFF
        }
    }
}
