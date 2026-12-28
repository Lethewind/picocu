package dev.lethewind.picocu

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Persistence abstraction for LAN auth settings so LanAuthManager can be
 * unit-tested directly on JVM without Android framework dependencies.
 */
interface LanPrefsStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getLong(key: String, defaultValue: Long): Long
    fun putLong(key: String, value: Long)
}

class SharedPreferencesLanStore(
    private val prefs: SharedPreferences,
) : LanPrefsStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }
}

class InMemoryLanStore : LanPrefsStore {
    private val strings = HashMap<String, String>()
    private val booleans = HashMap<String, Boolean>()
    private val longs = HashMap<String, Long>()

    override fun getString(key: String): String? = strings[key]
    override fun putString(key: String, value: String) {
        strings[key] = value
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        booleans[key] ?: defaultValue

    override fun putBoolean(key: String, value: Boolean) {
        booleans[key] = value
    }

    override fun getLong(key: String, defaultValue: Long): Long =
        longs[key] ?: defaultValue

    override fun putLong(key: String, value: Long) {
        longs[key] = value
    }
}

/**
 * Manages LAN bridge configuration, RFC1918 private network validation,
 * and constant-time Bearer token authentication.
 */
class LanAuthManager(
    private val store: LanPrefsStore,
    private val random: SecureRandom = SecureRandom(),
    private val onTokenPersisted: ((String) -> Unit)? = null,
) {
    private val lock = Any()

    @Volatile
    private var cachedToken: String? = null

    fun getOrCreateToken(): String {
        cachedToken?.let { if (isValidTokenFormat(it)) return it }
        synchronized(lock) {
            cachedToken?.let { if (isValidTokenFormat(it)) return it }
            val existing = store.getString(KEY_TOKEN)
            if (existing != null && isValidTokenFormat(existing)) {
                cachedToken = existing
                runCatching { onTokenPersisted?.invoke(existing) }
                return existing
            }
            val generated = generateHexToken(random)
            store.putString(KEY_TOKEN, generated)
            store.putLong(KEY_ROTATED_AT_MS, System.currentTimeMillis())
            cachedToken = generated
            runCatching { onTokenPersisted?.invoke(generated) }
            return generated
        }
    }

    fun rotateToken(): String {
        synchronized(lock) {
            val generated = generateHexToken(random)
            store.putString(KEY_TOKEN, generated)
            store.putLong(KEY_ROTATED_AT_MS, System.currentTimeMillis())
            cachedToken = generated
            runCatching { onTokenPersisted?.invoke(generated) }
            return generated
        }
    }

    fun getLastRotatedAtMs(): Long = store.getLong(KEY_ROTATED_AT_MS, 0L)

    fun isLanEnabled(): Boolean = store.getBoolean(KEY_LAN_ENABLED, DEFAULT_LAN_ENABLED)

    fun setLanEnabled(enabled: Boolean) {
        synchronized(lock) {
            store.putBoolean(KEY_LAN_ENABLED, enabled)
        }
    }

    fun getTokenPreview(): String = maskToken(getOrCreateToken())

    fun verifyToken(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        val expected = getOrCreateToken()
        val expectedBytes = expected.toByteArray(StandardCharsets.UTF_8)
        val actualBytes = candidate.toByteArray(StandardCharsets.UTF_8)
        return MessageDigest.isEqual(expectedBytes, actualBytes)
    }

    fun verifyAuthorizationHeader(authHeader: String?): Boolean {
        val token = extractBearerToken(authHeader) ?: return false
        return verifyToken(token)
    }

    companion object {
        const val PREFS_NAME = "picocu_lan_auth"
        const val TOKEN_FILE_NAME = "picocu.token"
        const val LAN_PORT = 18768
        const val DISCOVERY_PORT = 18769
        const val TOKEN_BYTE_LENGTH = 32
        const val TOKEN_HEX_LENGTH = TOKEN_BYTE_LENGTH * 2
        const val DEFAULT_LAN_ENABLED = false

        private const val KEY_TOKEN = "lan_bearer_token"
        private const val KEY_LAN_ENABLED = "lan_enabled"
        private const val KEY_ROTATED_AT_MS = "lan_token_rotated_at_ms"

        fun fromContext(context: Context): LanAuthManager {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val tokenFile = File(appCtx.filesDir, TOKEN_FILE_NAME)
            return LanAuthManager(
                store = SharedPreferencesLanStore(prefs),
                onTokenPersisted = { token -> writePrivateTokenFile(tokenFile, token) },
            )
        }

        internal fun writePrivateTokenFile(file: File, token: String) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.tmp")
                FileOutputStream(tmp).use { fos ->
                    fos.write((token + "\n").toByteArray(StandardCharsets.UTF_8))
                    fos.fd.sync()
                }
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
                tmp.setExecutable(false, false)
                if (!tmp.renameTo(file)) {
                    FileOutputStream(file).use { fos ->
                        fos.write((token + "\n").toByteArray(StandardCharsets.UTF_8))
                        fos.fd.sync()
                    }
                    runCatching { tmp.delete() }
                }
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
                file.setExecutable(false, false)
            }
        }

        fun generateHexToken(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(TOKEN_BYTE_LENGTH)
            random.nextBytes(bytes)
            val chars = CharArray(bytes.size * 2)
            val hex = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = hex[v ushr 4]
                chars[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(chars)
        }

        fun isValidTokenFormat(token: String): Boolean {
            if (token.length != TOKEN_HEX_LENGTH) return false
            for (ch in token) {
                val ok = (ch in '0'..'9') || (ch in 'a'..'f')
                if (!ok) return false
            }
            return true
        }

        fun maskToken(token: String): String {
            if (token.length <= 12) return "••••••"
            val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(StandardCharsets.UTF_8))
            return digest.take(4).joinToString("", prefix = "SHA256-") { "%02x".format(it) }
        }

        fun extractBearerToken(authHeader: String?): String? {
            if (authHeader.isNullOrBlank()) return null
            val trimmed = authHeader.trim()
            val spaceIdx = trimmed.indexOf(' ')
            if (spaceIdx <= 0) return null
            val scheme = trimmed.substring(0, spaceIdx)
            if (!scheme.equals("Bearer", ignoreCase = true)) return null
            val token = trimmed.substring(spaceIdx + 1).trim()
            return token.takeIf { it.isNotEmpty() && !it.contains(' ') }
        }

        /**
         * Returns true ONLY if [address] is loopback (127.0.0.0/8, ::1) or
         * RFC1918 private IPv4 (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16),
         * including IPv4-mapped IPv6 addresses (::ffff:a.b.c.d).
         */
        fun isRfc1918OrLoopback(address: InetAddress?): Boolean {
            if (address == null) return false
            if (address.isLoopbackAddress) return true
            val raw = address.address ?: return false
            return when {
                address is Inet4Address && raw.size == 4 -> isRfc1918OrLoopbackIpv4(raw)
                address is Inet6Address && raw.size == 16 -> {
                    // Check IPv4-mapped IPv6 ::ffff:a.b.c.d
                    val isIpv4Mapped = (0 until 10).all { raw[it].toInt() == 0 } &&
                        (raw[10].toInt() and 0xFF) == 0xFF &&
                        (raw[11].toInt() and 0xFF) == 0xFF
                    if (isIpv4Mapped) {
                        val v4 = byteArrayOf(raw[12], raw[13], raw[14], raw[15])
                        isRfc1918OrLoopbackIpv4(v4)
                    } else {
                        false
                    }
                }
                else -> false
            }
        }

        fun isRfc1918OrLoopbackIpv4(bytes: ByteArray): Boolean {
            if (bytes.size != 4) return false
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            return when {
                b0 == 127 -> true // 127.0.0.0/8 loopback
                b0 == 10 -> true // 10.0.0.0/8
                b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12
                b0 == 192 && b1 == 168 -> true // 192.168.0.0/16
                else -> false
            }
        }

        fun getLocalRfc1918Addresses(): List<String> {
            val result = ArrayList<String>()
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && isRfc1918OrLoopback(addr)) {
                            addr.hostAddress?.let { result.add(it) }
                        }
                    }
                }
            }
            return result.distinct()
        }
    }
}
