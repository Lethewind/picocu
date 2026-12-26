package dev.lethewind.picocu.copilot

import android.content.Context
import dev.lethewind.picocu.InMemorySafetyStore
import dev.lethewind.picocu.SafetyPrefsStore
import dev.lethewind.picocu.SharedPreferencesSafetyStore
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI

/**
 * Persistence and factory repository for Live Screen Copilot user configuration.
 *
 * Security invariants:
 * - Only non-sensitive metadata ([CopilotUserConfig]) is persisted to SharedPreferences.
 * - API keys and Webhook HMAC secrets are stored exclusively in [SecretStore]
 *   ([AndroidKeystoreSecretStore] on Android) and referenced solely by opaque [BackendConfig.secretRef].
 * - Zero hardcoded URLs, keys, models, or private IP addresses.
 */
class CopilotConfigRepository(
    private val prefsStore: SafetyPrefsStore = InMemorySafetyStore(),
    private val secretStore: SecretStore = InMemorySecretStore(),
    private val urlPolicy: BackendUrlPolicy = BackendUrlPolicy(),
) {
    sealed interface SaveResult {
        data class Saved(
            val config: BackendConfig,
            val secretUpdated: Boolean,
            val secretCleared: Boolean = false,
        ) : SaveResult

        data class Invalid(val reason: String) : SaveResult
    }

    private val lock = Any()

    fun loadConfig(): CopilotUserConfig = synchronized(lock) {
        val raw = prefsStore.getString(KEY_USER_CONFIG_JSON)
        if (raw.isNullOrBlank()) {
            CopilotUserConfig.EMPTY
        } else {
            runCatching { json.decodeFromString<CopilotUserConfig>(raw) }
                .getOrDefault(CopilotUserConfig.EMPTY)
        }
    }

    fun activeBackendConfig(): BackendConfig? = loadConfig().activeBackend()

    fun hasStoredSecret(): Boolean {
        val ref = activeBackendConfig()?.secretRef?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return runCatching { secretStore.contains(ref) }.getOrDefault(false)
    }

    fun saveBackend(
        type: BackendType,
        baseUrl: String,
        modelOrToolName: String?,
        allowPlaintextLan: Boolean,
        secretPlaintext: String? = null,
        displayName: String? = null,
    ): SaveResult {
        val cleanUrl = baseUrl.trim()
        if (cleanUrl.isEmpty()) {
            return SaveResult.Invalid("请填写后端 Base URL")
        }

        // Validate URL transport policy before persisting (skip DNS resolution only? No, enforce policy)
        when (val check = urlPolicy.validate(cleanUrl, allowPlaintextLan = allowPlaintextLan)) {
            is UrlPolicyResult.Denied -> return SaveResult.Invalid(check.reason)
            is UrlPolicyResult.Allowed -> Unit
        }

        val cleanModelOrTool = modelOrToolName?.trim()?.takeIf { it.isNotEmpty() }
        if (type == BackendType.OPENAI_COMPATIBLE && cleanModelOrTool == null) {
            return SaveResult.Invalid("OpenAI 兼容后端需要填写 Model 名称")
        }

        val current = loadConfig()
        val existingPrimary = current.activeBackend()
        val sameEndpoint = isSameEndpointTarget(existingPrimary, type, cleanUrl)
        val secretChars = secretPlaintext?.trim()?.takeIf { it.isNotEmpty() }?.toCharArray()
        var secretUpdated = false
        var secretCleared = false
        val secretRef: String? = try {
            when {
                secretChars != null -> {
                    secretStore.put(PRIMARY_SECRET_REF, secretChars)
                    secretUpdated = true
                    PRIMARY_SECRET_REF
                }
                !sameEndpoint -> {
                    // Endpoint/host/type changed while secret input was left blank:
                    // NEVER reuse old credentials against a different backend target!
                    val hadOldSecret = existingPrimary?.secretRef != null ||
                        runCatching { secretStore.contains(PRIMARY_SECRET_REF) }.getOrDefault(false)
                    existingPrimary?.secretRef?.let { oldRef ->
                        runCatching { secretStore.remove(oldRef) }
                    }
                    runCatching { secretStore.remove(PRIMARY_SECRET_REF) }
                    secretCleared = hadOldSecret
                    null
                }
                existingPrimary?.secretRef != null && secretStore.contains(existingPrimary.secretRef) -> {
                    existingPrimary.secretRef
                }
                else -> null
            }
        } catch (t: Throwable) {
            return SaveResult.Invalid("密钥库读写失败，配置未保存 (${t.javaClass.simpleName})")
        } finally {
            secretChars?.fill('\u0000')
        }

        val hostLabel = runCatching { URI(cleanUrl).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "custom"
        val resolvedDisplayName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "${typeLabel(type)} ($hostLabel)"

        val backendConfig = BackendConfig(
            id = PRIMARY_BACKEND_ID,
            type = type,
            displayName = resolvedDisplayName,
            baseUrl = cleanUrl,
            model = if (type == BackendType.OPENAI_COMPATIBLE) cleanModelOrTool else null,
            toolName = if (type == BackendType.MCP_HTTP) cleanModelOrTool else null,
            secretRef = secretRef,
            allowPlaintextLan = allowPlaintextLan,
            supportsImage = type != BackendType.MCP_HTTP,
            supportsStreaming = true,
            supportsActions = false,
            supportsTranscription = false,
        )

        val updated = current.copy(
            backends = listOf(backendConfig),
            activeBackendId = PRIMARY_BACKEND_ID,
            presets = current.presets.ifEmpty { CopilotPresets.DEFAULTS },
        )
        synchronized(lock) {
            prefsStore.putString(KEY_USER_CONFIG_JSON, json.encodeToString(updated))
        }
        return SaveResult.Saved(backendConfig, secretUpdated, secretCleared)
    }

    fun clearConfig() {
        synchronized(lock) {
            val current = loadConfig()
            for (b in current.backends) {
                b.secretRef?.let { runCatching { secretStore.remove(it) } }
            }
            runCatching { secretStore.remove(PRIMARY_SECRET_REF) }
            prefsStore.putString(KEY_USER_CONFIG_JSON, null)
        }
    }

    fun createActiveBackend(): CopilotBackend? {
        val cfg = activeBackendConfig() ?: return null
        return CopilotBackendFactory.create(
            config = cfg,
            secretStore = secretStore,
            urlPolicy = urlPolicy,
        )
    }

    suspend fun probeActiveBackend(): ProbeResult {
        val backend = createActiveBackend()
            ?: return ProbeResult(
                ok = false,
                errorCode = BackendError.NOT_CONFIGURED,
                detail = "尚未配置随行助手后端",
            )
        return backend.probe()
    }

    companion object {
        const val PREFS_NAME = "picocu_copilot_config"
        const val KEY_USER_CONFIG_JSON = "copilot_user_config_json"
        const val PRIMARY_BACKEND_ID = "primary"
        const val PRIMARY_SECRET_REF = "copilot_primary_secret"

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun isSameEndpointTarget(existing: BackendConfig?, newType: BackendType, newBaseUrl: String): Boolean {
            if (existing == null || existing.type != newType) return false
            val oldUri = runCatching { URI(existing.baseUrl.trim()) }.getOrNull() ?: return false
            val newUri = runCatching { URI(newBaseUrl.trim()) }.getOrNull() ?: return false
            val oldScheme = oldUri.scheme?.lowercase() ?: return false
            val newScheme = newUri.scheme?.lowercase() ?: return false
            if (oldScheme != newScheme) return false
            val oldHost = oldUri.host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
            val newHost = newUri.host?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
            if (oldHost != newHost) return false
            val oldPort = if (oldUri.port != -1) oldUri.port else if (oldScheme == "https") 443 else 80
            val newPort = if (newUri.port != -1) newUri.port else if (newScheme == "https") 443 else 80
            if (oldPort != newPort) return false
            val oldPath = oldUri.path?.trimEnd('/') ?: ""
            val newPath = newUri.path?.trimEnd('/') ?: ""
            return oldPath == newPath
        }

        fun typeLabel(type: BackendType): String = when (type) {
            BackendType.OPENAI_COMPATIBLE -> "OpenAI 兼容"
            BackendType.WEBHOOK -> "Webhook"
            BackendType.MCP_HTTP -> "MCP HTTP"
        }

        fun fromContext(
            context: Context,
            urlPolicy: BackendUrlPolicy = BackendUrlPolicy(),
        ): CopilotConfigRepository {
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return CopilotConfigRepository(
                prefsStore = SharedPreferencesSafetyStore(prefs),
                secretStore = AndroidKeystoreSecretStore(appCtx),
                urlPolicy = urlPolicy,
            )
        }
    }
}
