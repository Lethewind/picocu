package dev.lethewind.picocu.copilot

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Storage abstraction for Copilot backend credentials (API keys / Webhook HMAC secrets).
 * Configurations reference secrets exclusively via opaque [secretRef] handles.
 */
interface SecretStore {
    fun put(secretRef: String, secret: CharArray)
    fun put(secretRef: String, secret: String) {
        val chars = secret.toCharArray()
        try {
            put(secretRef, chars)
        } finally {
            chars.fill('\u0000')
        }
    }

    fun get(secretRef: String): String?
    fun remove(secretRef: String)
    fun contains(secretRef: String): Boolean
    fun listRefs(): Set<String>
}

/**
 * Pure-JCA AES-256-GCM encryption helper shared by [AndroidKeystoreSecretStore] and JVM tests.
 */
object AesGcmEnvelope {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12

    fun encrypt(key: SecretKey, plaintext: ByteArray, explicitIv: ByteArray? = null): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        if (explicitIv != null) {
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, explicitIv))
        } else {
            cipher.init(Cipher.ENCRYPT_MODE, key)
        }
        val iv = cipher.iv
        require(iv.size == GCM_IV_BYTES) { "Unexpected GCM IV length: ${iv.size}" }
        val ciphertext = cipher.doFinal(plaintext)
        val combined = ByteBuffer.allocate(1 + iv.size + ciphertext.size)
            .put(iv.size.toByte())
            .put(iv)
            .put(ciphertext)
            .array()
        return Base64.getEncoder().encodeToString(combined)
    }

    fun decrypt(key: SecretKey, encoded: String): ByteArray {
        val raw = Base64.getDecoder().decode(encoded)
        require(raw.size > 1 + GCM_IV_BYTES) { "Corrupted secret envelope" }
        val ivLen = raw[0].toInt() and 0xFF
        require(ivLen == GCM_IV_BYTES && raw.size > 1 + ivLen) { "Invalid GCM IV length: $ivLen" }
        val iv = raw.copyOfRange(1, 1 + ivLen)
        val ciphertext = raw.copyOfRange(1 + ivLen, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext)
    }

    fun generateLocalKeyForTesting(): SecretKey {
        val gen = KeyGenerator.getInstance("AES")
        gen.init(256, SecureRandom())
        return gen.generateKey()
    }
}

/**
 * In-memory [SecretStore] for JVM unit tests and ephemeral sessions.
 */
class InMemorySecretStore : SecretStore {
    private val entries = ConcurrentHashMap<String, CharArray>()

    override fun put(secretRef: String, secret: CharArray) {
        val ref = validateRef(secretRef)
        val copy = secret.copyOf()
        val prev = entries.put(ref, copy)
        prev?.fill('\u0000')
    }

    override fun get(secretRef: String): String? {
        val ref = secretRef.trim()
        if (ref.isEmpty()) return null
        val chars = entries[ref] ?: return null
        return String(chars)
    }

    override fun remove(secretRef: String) {
        val prev = entries.remove(secretRef.trim())
        prev?.fill('\u0000')
    }

    override fun contains(secretRef: String): Boolean = entries.containsKey(secretRef.trim())

    override fun listRefs(): Set<String> = entries.keys.toSet()

    fun clear() {
        for ((_, arr) in entries) {
            arr.fill('\u0000')
        }
        entries.clear()
    }

    companion object {
        private val REF_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")

        fun validateRef(secretRef: String): String {
            val trimmed = secretRef.trim()
            require(REF_REGEX.matches(trimmed)) {
                "Invalid secretRef format (allowed: 1..128 chars of [A-Za-z0-9._-])"
            }
            return trimmed
        }
    }
}

/**
 * Android Keystore backed AES-256-GCM encrypted [SecretStore].
 * Stores only authenticated ciphertext in app-private SharedPreferences;
 * the wrapping key never leaves AndroidKeyStore hardware/TEE boundary.
 */
class AndroidKeystoreSecretStore(
    context: Context,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
    prefsName: String = DEFAULT_PREFS_NAME,
) : SecretStore {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val lock = Any()

    override fun put(secretRef: String, secret: CharArray) {
        val ref = InMemorySecretStore.validateRef(secretRef)
        val plainBytes = String(secret).toByteArray(StandardCharsets.UTF_8)
        try {
            synchronized(lock) {
                val key = getOrCreateKey()
                val encoded = AesGcmEnvelope.encrypt(key, plainBytes)
                prefs.edit().putString(KEY_PREFIX + ref, encoded).apply()
            }
        } finally {
            plainBytes.fill(0)
        }
    }

    override fun get(secretRef: String): String? {
        val ref = secretRef.trim()
        if (ref.isEmpty()) return null
        val encoded = prefs.getString(KEY_PREFIX + ref, null) ?: return null
        return synchronized(lock) {
            runCatching {
                val key = getOrCreateKey()
                val plainBytes = AesGcmEnvelope.decrypt(key, encoded)
                try {
                    String(plainBytes, StandardCharsets.UTF_8)
                } finally {
                    plainBytes.fill(0)
                }
            }.getOrNull()
        }
    }

    override fun remove(secretRef: String) {
        val ref = secretRef.trim()
        if (ref.isEmpty()) return
        synchronized(lock) {
            prefs.edit().remove(KEY_PREFIX + ref).apply()
        }
    }

    override fun contains(secretRef: String): Boolean {
        val ref = secretRef.trim()
        if (ref.isEmpty()) return false
        return prefs.contains(KEY_PREFIX + ref)
    }

    override fun listRefs(): Set<String> = synchronized(lock) {
        prefs.all.keys
            .filter { it.startsWith(KEY_PREFIX) }
            .map { it.removePrefix(KEY_PREFIX) }
            .toSet()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_KEY_ALIAS = "picocu_copilot_secret_key_v1"
        private const val DEFAULT_PREFS_NAME = "picocu_copilot_secrets"
        private const val KEY_PREFIX = "sec_"
    }
}
