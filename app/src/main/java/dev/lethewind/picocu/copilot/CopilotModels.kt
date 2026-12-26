package dev.lethewind.picocu.copilot

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Locale

@Serializable
enum class BackendType {
    OPENAI_COMPATIBLE,
    WEBHOOK,
    MCP_HTTP,
}

/**
 * User-configured Copilot backend definition.
 *
 * Security invariants:
 * - Zero hardcoded URLs, keys, models, or assistant names.
 * - Credentials are stored exclusively in [SecretStore] and referenced only by [secretRef].
 * - Plaintext HTTP is disabled by default and requires explicit [allowPlaintextLan] confirmation
 *   for loopback / RFC1918 addresses only.
 */
@Serializable
data class BackendConfig(
    val id: String,
    val type: BackendType,
    val displayName: String,
    val baseUrl: String,
    val model: String? = null,
    val toolName: String? = null,
    val secretRef: String? = null,
    val allowPlaintextLan: Boolean = false,
    val supportsImage: Boolean = true,
    val supportsStreaming: Boolean = true,
    val supportsActions: Boolean = false,
    val supportsTranscription: Boolean = false,
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    val totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
) {
    fun toDescriptor(): BackendDescriptor = BackendDescriptor(
        id = id,
        displayName = displayName,
        supportsImage = supportsImage,
        supportsStreaming = supportsStreaming,
        supportsActions = supportsActions,
        supportsTranscription = supportsTranscription,
    )

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 10_000L
        const val DEFAULT_TOTAL_TIMEOUT_MS: Long = 60_000L
    }
}

@Serializable
data class CopilotPreset(
    val id: String,
    val title: String,
    val prompt: String,
    val attachWindow: Boolean = true,
    val allowActions: Boolean = false,
)

object CopilotPresets {
    val EXPLAIN_PAGE = CopilotPreset(
        id = "explain_page",
        title = "解释当前页面",
        prompt = "请用简洁清晰的中文解释当前页面展示的内容、核心功能以及值得注意的状态信息。",
        attachWindow = true,
        allowActions = false,
    )

    val TRANSLATE_SCREEN = CopilotPreset(
        id = "translate_screen",
        title = "翻译眼前内容",
        prompt = "请将当前页面中的主要外文内容准确翻译为自然流畅的简体中文，保留专有名词与关键操作标签。",
        attachWindow = true,
        allowActions = false,
    )

    val EXTRACT_CODE_LINKS = CopilotPreset(
        id = "extract_code_links",
        title = "提取代码与链接",
        prompt = "请提取当前页面中的所有 HTTP/HTTPS 链接、代码片段、命令以及报错堆栈，按类别整理输出。",
        attachWindow = true,
        allowActions = false,
    )

    val SUMMARIZE_KEY_POINTS = CopilotPreset(
        id = "summarize_key_points",
        title = "总结核心要点",
        prompt = "请提炼当前页面的核心要点，以 3 到 5 条简洁清单呈现，并指出需要关注的下一步事项。",
        attachWindow = true,
        allowActions = false,
    )

    val DEFAULTS: List<CopilotPreset> = listOf(
        EXPLAIN_PAGE,
        TRANSLATE_SCREEN,
        EXTRACT_CODE_LINKS,
        SUMMARIZE_KEY_POINTS,
    )
}

/**
 * Top-level persisted user configuration.
 * Starts completely empty (no preconfigured backend URL or secret).
 */
@Serializable
data class CopilotUserConfig(
    val schema: Int = 1,
    val backends: List<BackendConfig> = emptyList(),
    val activeBackendId: String? = null,
    val presets: List<CopilotPreset> = CopilotPresets.DEFAULTS,
) {
    fun activeBackend(): BackendConfig? {
        if (backends.isEmpty()) return null
        val targetId = activeBackendId ?: return backends.firstOrNull()
        return backends.firstOrNull { it.id == targetId }
    }

    /**
     * Exports configuration JSON strictly containing [BackendConfig.secretRef] references
     * and never any plaintext secret values.
     */
    fun exportJson(pretty: Boolean = true): String {
        val formatter = Json {
            encodeDefaults = true
            prettyPrint = pretty
        }
        return formatter.encodeToString(this)
    }

    companion object {
        val EMPTY: CopilotUserConfig = CopilotUserConfig()
    }
}

data class BackendDescriptor(
    val id: String,
    val displayName: String,
    val supportsImage: Boolean,
    val supportsStreaming: Boolean,
    val supportsActions: Boolean,
    val supportsTranscription: Boolean,
)

/**
 * In-memory encoded screenshot payload.
 * Never written to disk, album, cache, or logs; zeroized via [clear] when request finishes.
 */
class EncodedImage(
    val mimeType: String = MIME_JPEG,
    val bytes: ByteArray,
    val width: Int = 0,
    val height: Int = 0,
) {
    init {
        require(bytes.size <= MAX_BYTES) {
            "EncodedImage size (${bytes.size} bytes) exceeds limit of $MAX_BYTES bytes"
        }
        require(mimeType.startsWith("image/")) {
            "EncodedImage mimeType must start with 'image/'"
        }
    }

    val sizeBytes: Int get() = bytes.size

    fun summary(): String = "$mimeType (${width}x${height}, ${bytes.size} bytes)"

    fun clear() {
        bytes.fill(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedImage) return false
        return mimeType == other.mimeType &&
            width == other.width &&
            height == other.height &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = mimeType.hashCode()
        result = 31 * result + bytes.contentHashCode()
        result = 31 * result + width
        result = 31 * result + height
        return result
    }

    override fun toString(): String = "EncodedImage(summary=${summary()})"

    companion object {
        const val MIME_JPEG = "image/jpeg"
        const val MAX_LONG_EDGE_PX = 1280
        const val JPEG_QUALITY = 80
        const val MAX_BYTES = 1_572_864 // 1.5 MiB
    }
}

@Serializable
data class CopilotMessage(
    val role: String,
    val content: String,
)

enum class CopilotSessionStatus {
    IDLE,
    ASKING,
    STREAMING,
    BLOCKED,
    ERROR,
    STOPPED,
}

/**
 * Sanitized single Q&A turn stored in bounded in-memory multi-turn session history.
 * Never holds raw screenshot bytes, unredacted credentials, or FLAG_SECURE window content.
 */
@Serializable
data class CopilotTurnRecord(
    val turnId: String,
    val sessionId: String,
    val question: String,
    val answer: String,
    val packageName: String? = null,
    val appLabel: String? = null,
    val screenSummary: String? = null,
    val includedScreenshot: Boolean = false,
    val timestampMs: Long = 0L,
)

/**
 * Read-only snapshot exposed by [CopilotOrchestrator] for UI subscription (zero coupling to Activity/View).
 */
data class CopilotSessionSnapshot(
    val sessionId: String = DEFAULT_SESSION_ID,
    val status: CopilotSessionStatus = CopilotSessionStatus.IDLE,
    val activePackageName: String? = null,
    val activeAppLabel: String? = null,
    val turns: List<CopilotTurnRecord> = emptyList(),
    val streamingText: String = "",
    val lastErrorCode: BackendError? = null,
    val lastErrorMessage: String? = null,
    val blockedRuleId: String? = null,
    val emergencyStopped: Boolean = false,
    val maxTurns: Int = DEFAULT_MAX_HISTORY_TURNS,
    val updatedAtMs: Long = 0L,
    val generation: Long = 0L,
    val sequence: Long = 0L,
) {
    companion object {
        const val DEFAULT_SESSION_ID: String = "default"
        const val DEFAULT_MAX_HISTORY_TURNS: Int = 6
    }
}

/**
 * Sanitizes text before storing into in-memory multi-turn history so credentials or oversized blobs
 * never persist in session turns.
 */
object CopilotHistorySanitizer {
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

    const val MAX_FIELD_CHARS: Int = 2000
    const val MAX_SUMMARY_CHARS: Int = 400

    fun sanitize(raw: String?, maxChars: Int = MAX_FIELD_CHARS): String {
        if (raw.isNullOrBlank()) return ""
        var out = ctrlRegex.replace(raw, "").trim()
        out = bearerRegex.replace(out, "$1[REDACTED]")
        out = kvEscapedDoubleQuotedSecretRegex.replace(out, "$1[REDACTED]$4")
        out = kvDoubleQuotedSecretRegex.replace(out, "$1[REDACTED]$3")
        out = kvSingleQuotedSecretRegex.replace(out, "$1[REDACTED]$3")
        out = kvSecretRegex.replace(out, "$1[REDACTED]")
        out = keyTokenRegex.replace(out, "[REDACTED]")
        out = jwtRegex.replace(out, "[REDACTED]")
        if (out.length > maxChars) {
            out = out.take((maxChars - 1).coerceAtLeast(1)) + "…"
        }
        return out
    }

    fun summarizeScreen(appLabel: String?, sanitizedScreenText: String?): String? {
        val cleanText = sanitize(sanitizedScreenText, MAX_SUMMARY_CHARS)
        val cleanApp = sanitize(appLabel, 80)
        return when {
            cleanApp.isNotEmpty() && cleanText.isNotEmpty() -> "[$cleanApp] $cleanText"
            cleanApp.isNotEmpty() -> "[$cleanApp]"
            cleanText.isNotEmpty() -> cleanText
            else -> null
        }
    }
}

/**
 * Strict action whitelist for Copilot action proposals.
 *
 * Explicitly forbids coordinate taps/gestures, APK installation, app launching,
 * system settings mutation, and clipboard operations.
 */
@Serializable
enum class ProposedActionType(val wireName: String) {
    @SerialName("click_node")
    CLICK_NODE("click_node"),

    @SerialName("set_text")
    SET_TEXT("set_text"),

    @SerialName("scroll_forward")
    SCROLL_FORWARD("scroll_forward"),

    @SerialName("scroll_backward")
    SCROLL_BACKWARD("scroll_backward"),

    @SerialName("back")
    BACK("back");

    companion object {
        val ALL: Set<ProposedActionType> = entries.toSet()

        fun fromWireName(raw: String?): ProposedActionType? {
            if (raw.isNullOrBlank()) return null
            val norm = raw.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull { it.wireName == norm }
        }
    }
}

@Serializable
data class ProposedAction(
    val type: ProposedActionType,
    val snapshotId: Long? = null,
    val ref: String? = null,
    val text: String? = null,
    val reason: String,
)

enum class ActionRisk {
    LOW,
    MEDIUM,
    HIGH,
    FORBIDDEN,
}

object ActionRiskClassifier {
    val HIGH_RISK_KEYWORDS: Set<String> = setOf(
        // Chinese high-risk action keywords
        "发送",
        "删除",
        "发布",
        "购买",
        "授权",
        "提交",
        "付款",
        "支付",
        "转账",
        "下单",
        "确认付款",
        "注销",
        "卸载",
        // English high-risk action keywords
        "send",
        "delete",
        "remove",
        "publish",
        "buy",
        "purchase",
        "pay",
        "checkout",
        "authorize",
        "grant",
        "submit",
        "transfer",
    )

    fun containsHighRiskKeyword(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase(Locale.ROOT)
        return HIGH_RISK_KEYWORDS.any { kw -> lower.contains(kw) }
    }

    fun classify(
        action: ProposedAction,
        targetLabel: String? = null,
        guardDenied: Boolean = false,
    ): ActionRisk {
        if (guardDenied) return ActionRisk.FORBIDDEN
        return when (action.type) {
            ProposedActionType.SCROLL_FORWARD,
            ProposedActionType.SCROLL_BACKWARD,
            ProposedActionType.BACK,
            -> ActionRisk.LOW

            ProposedActionType.CLICK_NODE,
            ProposedActionType.SET_TEXT,
            -> {
                if (containsHighRiskKeyword(targetLabel) || containsHighRiskKeyword(action.reason)) {
                    ActionRisk.HIGH
                } else {
                    ActionRisk.MEDIUM
                }
            }
        }
    }
}

sealed interface ActionProposalParseResult {
    data class Valid(val actions: List<ProposedAction>) : ActionProposalParseResult
    data class Rejected(val reason: String, val offendingType: String? = null) : ActionProposalParseResult
}

/**
 * Strict fail-closed parser for model-returned action proposals.
 * If ANY item in the proposal uses an unknown/forbidden action type (such as coordinate tap,
 * install, launch, settings, clipboard) or includes coordinate fields, the ENTIRE proposal is rejected.
 */
object ProposedActionParser {
    private val FORBIDDEN_FIELD_KEYS = setOf(
        "x", "y", "x1", "y1", "x2", "y2", "cx", "cy",
        "package", "packageName", "apkPath", "apk", "url", "clipboard",
    )

    fun parseJsonArray(
        array: JsonArray,
        allowedActions: Set<ProposedActionType> = ProposedActionType.ALL,
        maxActionsPerTurn: Int = MAX_ACTIONS_PER_TURN,
    ): ActionProposalParseResult {
        if (array.size > maxActionsPerTurn) {
            return ActionProposalParseResult.Rejected(
                reason = "Proposal has ${array.size} actions, exceeding per-turn limit of $maxActionsPerTurn",
            )
        }
        val parsed = ArrayList<ProposedAction>(array.size)
        for ((idx, elem) in array.withIndex()) {
            val obj = elem as? JsonObject
                ?: return ActionProposalParseResult.Rejected("Action at index $idx is not a JSON object")

            for (forbiddenKey in FORBIDDEN_FIELD_KEYS) {
                if (obj.containsKey(forbiddenKey)) {
                    val rawType = (obj["type"] as? JsonPrimitive)?.contentOrNull
                    return ActionProposalParseResult.Rejected(
                        reason = "Action at index $idx contains forbidden field '$forbiddenKey'",
                        offendingType = rawType,
                    )
                }
            }

            val rawType = (obj["type"] as? JsonPrimitive)?.contentOrNull
                ?: return ActionProposalParseResult.Rejected("Action at index $idx is missing 'type'")

            val actionType = ProposedActionType.fromWireName(rawType)
                ?: return ActionProposalParseResult.Rejected(
                    reason = "Disallowed or unknown action type '$rawType' at index $idx",
                    offendingType = rawType,
                )

            if (actionType !in allowedActions) {
                return ActionProposalParseResult.Rejected(
                    reason = "Action type '${actionType.wireName}' is not permitted for this request",
                    offendingType = rawType,
                )
            }

            val snapshotId = obj["snapshotId"]?.let { el ->
                val p = el as? JsonPrimitive
                if (p == null || p.isString) {
                    return ActionProposalParseResult.Rejected("Invalid snapshotId at index $idx")
                }
                p.longOrNull ?: return ActionProposalParseResult.Rejected("Invalid snapshotId at index $idx")
            }

            val ref = obj["ref"]?.let { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?: return ActionProposalParseResult.Rejected("Invalid ref at index $idx")
            }

            val text = obj["text"]?.let { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                    ?: return ActionProposalParseResult.Rejected("Invalid text at index $idx")
            }

            val reason = (obj["reason"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
                ?: ""

            if ((actionType == ProposedActionType.CLICK_NODE || actionType == ProposedActionType.SET_TEXT) && ref.isNullOrBlank()) {
                return ActionProposalParseResult.Rejected(
                    reason = "Action '${actionType.wireName}' at index $idx requires a node 'ref'",
                    offendingType = rawType,
                )
            }
            if (actionType == ProposedActionType.SET_TEXT && text == null) {
                return ActionProposalParseResult.Rejected(
                    reason = "Action 'set_text' at index $idx requires 'text'",
                    offendingType = rawType,
                )
            }

            parsed.add(
                ProposedAction(
                    type = actionType,
                    snapshotId = snapshotId,
                    ref = ref,
                    text = text,
                    reason = reason.ifEmpty { actionType.wireName },
                ),
            )
        }
        return ActionProposalParseResult.Valid(parsed)
    }

    fun parseFromJsonElement(
        element: JsonElement?,
        allowedActions: Set<ProposedActionType> = ProposedActionType.ALL,
        maxActionsPerTurn: Int = MAX_ACTIONS_PER_TURN,
    ): ActionProposalParseResult {
        if (element == null) return ActionProposalParseResult.Valid(emptyList())
        val array = element as? JsonArray
            ?: return ActionProposalParseResult.Rejected("Expected 'actions' to be a JSON array")
        return parseJsonArray(array, allowedActions, maxActionsPerTurn)
    }

    const val MAX_ACTIONS_PER_TURN = 5
}

data class CopilotRequest(
    val requestId: String,
    val prompt: String,
    val image: EncodedImage? = null,
    val screenText: String? = null,
    val appLabel: String? = null,
    val packageName: String? = null,
    val history: List<CopilotMessage> = emptyList(),
    val allowedActions: Set<ProposedActionType> = emptySet(),
    val sessionId: String? = null,
) {
    /** Never leak prompt, screen text, or image data via toString(). */
    override fun toString(): String =
        "CopilotRequest(requestId=$requestId, sessionId=${sessionId ?: "default"}, hasImage=${image != null}, " +
            "screenTextLen=${screenText?.length ?: 0}, historySize=${history.size}, " +
            "allowedActions=${allowedActions.size})"
}

@Serializable
data class Usage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val totalTokens: Int? = null,
)

enum class BackendError {
    NOT_CONFIGURED,
    URL_POLICY_DENIED,
    REDIRECT_BLOCKED,
    AUTH_ERROR,
    RATE_LIMITED,
    SERVER_ERROR,
    NETWORK_ERROR,
    TIMEOUT,
    RESPONSE_TOO_LARGE,
    PROTOCOL_ERROR,
    PROPOSAL_REJECTED,
    SENSITIVE_SCREEN_DENIED,
    INVALID_CONFIG,
    CANCELLED,
}

sealed interface CopilotEvent {
    data class TextDelta(val text: String) : CopilotEvent
    data class Actions(val items: List<ProposedAction>) : CopilotEvent
    data class Completed(val usage: Usage? = null) : CopilotEvent
    data class Failed(
        val code: BackendError,
        val message: String = "",
        val retryable: Boolean = false,
    ) : CopilotEvent
}

data class ProbeResult(
    val ok: Boolean,
    val latencyMs: Long = 0L,
    val statusCode: Int? = null,
    val errorCode: BackendError? = null,
    val detail: String? = null,
)
