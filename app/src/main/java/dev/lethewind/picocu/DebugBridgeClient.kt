package dev.lethewind.picocu

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-Kotlin whitelist and validation policy for DebugBridge v1.
 */
object DebugBridgePolicy {
    const val DEFAULT_PACKAGE = "dev.lethewind.bilispace"
    const val COMPAT3D_PACKAGE = "dev.lethewind.bilispace.compat3d"
    const val ALLOWED_PACKAGE_PREFIX = "dev.lethewind."
    const val AUTHORITY_SUFFIX = ".diagnostics"
    const val MAX_PAYLOAD_BYTES = 256 * 1024
    const val MAX_UNREDACTED_BUFFER_BYTES = 512 * 1024
    const val QUERY_TIMEOUT_MS = 3_000L
    const val MAX_CONCURRENT_IPC = 4
    const val MAX_CONCURRENT_IPC_PER_PACKAGE = 2

    val ALLOWED_KINDS = setOf("summary", "events", "last_crash")

    private val VALID_PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")

    fun isAllowedPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.trim()
        if (!pkg.startsWith(ALLOWED_PACKAGE_PREFIX)) return false
        if (pkg.length <= ALLOWED_PACKAGE_PREFIX.length) return false
        return VALID_PACKAGE_REGEX.matches(pkg)
    }

    fun isAllowedKind(kind: String?): Boolean {
        if (kind.isNullOrBlank()) return false
        return kind.trim().lowercase() in ALLOWED_KINDS
    }

    fun authorityFor(packageName: String): String = "${packageName.trim()}$AUTHORITY_SUFFIX"

    fun contentUriString(packageName: String, kind: String): String =
        "content://${authorityFor(packageName)}/${kind.trim().lowercase()}"

    /**
     * Defense-in-depth package trust policy layered on top of the `dev.lethewind.*` prefix check:
     * - Must match `dev.lethewind.*` allowlist.
     * - If [trustedCertSha256Allowlist] is non-empty, the target package MUST share PicoCU's
     *   signature OR carry a certificate SHA-256 in the allowlist.
     * - Otherwise (local debug builds), the target package MUST share PicoCU's signature OR
     *   be explicitly flagged `FLAG_DEBUGGABLE`. Release-signed foreign packages squatting on
     *   `dev.lethewind.*` are rejected.
     *
     * Returns null when trusted, or an error description when rejected.
     */
    fun verifyTargetPackageTrust(
        packageName: String,
        isDebuggable: Boolean,
        sameSignatureAsPicoCu: Boolean,
        targetCertSha256s: Set<String> = emptySet(),
        trustedCertSha256Allowlist: Set<String> = emptySet(),
    ): String? {
        if (!isAllowedPackage(packageName)) {
            return "Package '$packageName' is not in the '$ALLOWED_PACKAGE_PREFIX*' allowlist"
        }
        val normAllowlist = trustedCertSha256Allowlist
            .map { normalizeSha256(it) }
            .filterTo(HashSet()) { it.isNotEmpty() }
        val normTarget = targetCertSha256s
            .map { normalizeSha256(it) }
            .filterTo(HashSet()) { it.isNotEmpty() }

        if (normAllowlist.isNotEmpty()) {
            if (sameSignatureAsPicoCu || normTarget.any { it in normAllowlist }) {
                return null
            }
            return "Target package '$packageName' signing certificate is not in the trusted DebugBridge allowlist"
        }

        if (sameSignatureAsPicoCu || isDebuggable) {
            return null
        }
        return "Target package '$packageName' must share PicoCU's signature or be a debuggable build (FLAG_DEBUGGABLE)"
    }

    internal fun normalizeSha256(fingerprint: String): String =
        fingerprint.filterNot { it == ':' || it.isWhitespace() }.lowercase()
}

/**
 * Secondary defense-in-depth redactor applied to ALL diagnostics payloads retrieved via DebugBridge v1.
 * Guarantees Cookies, Bearer/Auth Tokens, Bilibili session keys, JWTs, hyphenated/quoted credentials,
 * and RFC1918 private IP addresses never leak out of the HTTP bridge — including on non-JSON or
 * oversized fallback payloads.
 */
object DiagnosticsRedactor {
    const val REDACTED = "[REDACTED]"
    const val REDACTED_IP = "[REDACTED_PRIVATE_IP]"

    private val SENSITIVE_JSON_KEYS = setOf(
        "cookie",
        "cookies",
        "set_cookie",
        "authorization",
        "auth",
        "token",
        "access_token",
        "refresh_token",
        "id_token",
        "auth_token",
        "csrf_token",
        "session_token",
        "session_id",
        "sessionid",
        "bearer",
        "sessdata",
        "bili_jct",
        "dedeuserid",
        "dedeuserid__ckmd5",
        "buvid3",
        "buvid4",
        "csrf",
        "secret",
        "client_secret",
        "api_key",
        "apikey",
        "x_api_key",
        "x_auth_token",
        "x_csrf_token",
        "access_key",
        "private_key",
        "password",
        "passwd",
        "credential",
        "credentials",
        "private_ip",
        "local_ip",
        "lan_ip",
        "client_ip",
        "remote_ip",
        "device_ip",
    )

    // Authorization / Bearer / Basic headers (even if truncated mid-token)
    private val BEARER_REGEX = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{4,}""")

    /**
     * Locates `key <sep>` for sensitive keys, bare or quoted (also backslash-escaped quotes), including any
     * compound prefix such as `user_token`, `db_password`, `auth-secret`, `x_api_key`.
     * The prefix class equals the lookbehind class, so each word is tried from its start only (linear time).
     * Values are consumed by [scanValueEnd], not by regex, to stay linear and stack-safe on large payloads.
     */
    private val SENSITIVE_KEY_REGEX = Regex(
        """(?<![a-z0-9_-])(?:[a-z0-9_-]*?(?:tokens?|passwords?|passwd|pwd|secrets?|keys?|cookies?|auth|authorization|credentials?|csrf|bearer|sessdata|bili[_-]?jct|dedeuserid(?:__ckmd5)?|buvid[34]|session[_-]?id|(?:api|access|private|client)[_-]id|(?:private|local|lan|client|remote|device)[_-]?ip)|sid|sign)(?:\\*["'])?\s*[:=]\s*""",
    )

    private val AUTH_SCHEMES = setOf("bearer", "basic", "digest", "token", "negotiate", "hmac", "apikey")

    // Cookie / Set-Cookie header lines
    private val COOKIE_HEADER_REGEX = Regex("""(?i)(?<![A-Za-z0-9_-])([A-Za-z0-9_-]*?cookies?)\s*[:=]\s*[^\r\n"']+""")

    // JWT tokens (full 3-part or truncated 2+ part header.payload[.signature])
    private val JWT_REGEX = Regex("""\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}(?:\.[A-Za-z0-9_-]*)?""")

    // RFC1918 private IPv4 (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16) and link-local 169.254.0.0/16
    private val PRIVATE_IPV4_REGEX = Regex(
        """(?<![\d.])(?:10(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){3}|172\.(?:1[6-9]|2\d|3[0-1])(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2}|192\.168(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2}|169\.254(?:\.(?:25[0-5]|2[0-4]\d|1?\d?\d)){2})(?![\d.])""",
    )

    fun redactString(input: String): String {
        // Zero-width characters are invisible to a reader but would split keys and values apart
        var out = MatchText.stripInvisible(input)
        out = BEARER_REGEX.replace(out) { m -> "${m.groupValues[1]} $REDACTED" }
        out = COOKIE_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}: $REDACTED" }
        out = redactKeyValues(out)
        out = JWT_REGEX.replace(out, REDACTED)
        out = PRIVATE_IPV4_REGEX.replace(out, REDACTED_IP)
        return out
    }

    private fun redactKeyValues(input: String): String {
        // Same length as input, so offsets found in the folded text (full-width, look-alikes) apply to it
        val folded = MatchText.foldPreservingLength(input)
        val out = StringBuilder(input.length)
        var copied = 0
        var match = SENSITIVE_KEY_REGEX.find(folded)
        while (match != null) {
            val valueStart = match.range.last + 1
            val valueEnd = scanValueEnd(folded, valueStart)
            if (valueEnd > valueStart) {
                val quote = openingQuote(folded, valueStart)
                out.append(input, copied, valueStart).append(quote).append(REDACTED).append(quote)
                copied = valueEnd
            }
            match = SENSITIVE_KEY_REGEX.find(folded, maxOf(valueEnd, valueStart))
        }
        return out.append(input, copied, input.length).toString()
    }

    /** `"`, `'`, or a backslash-escaped form of either at [at]; empty when the value is unquoted. */
    private fun openingQuote(s: String, at: Int): String {
        var i = at
        while (i < s.length && s[i] == '\\') i++
        return if (i < s.length && (s[i] == '"' || s[i] == '\'')) s.substring(at, i + 1) else ""
    }

    private fun scanValueEnd(s: String, start: Int): Int {
        if (start >= s.length) return start
        val quote = openingQuote(s, start)
        if (quote.isNotEmpty()) return scanQuotedEnd(s, start + quote.length, quote)
        if (s[start] == '[' || s[start] == '{') return scanBracketedEnd(s, start)

        var end = scanBareEnd(s, start)
        if (s.substring(start, end) in AUTH_SCHEMES) {
            // "authorization: Digest abc": the credential is the word after the scheme
            var next = end
            while (next < s.length && (s[next] == ' ' || s[next] == '\t')) next++
            if (next > end) end = scanBareEnd(s, next)
        }
        return end
    }

    private fun scanBareEnd(s: String, start: Int): Int {
        var i = start
        while (i < s.length && !s[i].isWhitespace() && s[i] !in "&;,\"'}]") i++
        return i
    }

    /** End (exclusive, including the closing quote) of a quoted value; an unterminated one ends at the line break. */
    private fun scanQuotedEnd(s: String, start: Int, quote: String): Int {
        val quoteChar = quote.last()
        val depth = quote.length - 1
        var i = start
        while (i < s.length) {
            var slashes = 0
            while (i < s.length && s[i] == '\\') {
                slashes++
                i++
            }
            if (i >= s.length) break
            val c = s[i]
            if (c == '\n' || c == '\r') return i
            if (c == quoteChar) {
                // Fewer backslashes than the opening quote closes an OUTER string: leave that quote in place
                if (slashes < depth) return i - slashes
                val extra = slashes - depth
                if (extra % (depth + 1) == 0 && (extra / (depth + 1)) % 2 == 0) return i + 1
            }
            i++
        }
        return s.length
    }

    /** End of a balanced `[...]` / `{...}` value; an unbalanced (truncated) one runs to the end of input. */
    private fun scanBracketedEnd(s: String, start: Int): Int {
        var depth = 0
        var i = start
        while (i < s.length) {
            when (s[i]) {
                '[', '{' -> depth++
                ']', '}' -> if (--depth == 0) return i + 1
                '"' -> {
                    var escaped = false
                    i++
                    while (i < s.length && (escaped || s[i] != '"')) {
                        escaped = !escaped && s[i] == '\\'
                        i++
                    }
                }
            }
            i++
        }
        return s.length
    }

    fun redactJsonElement(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> buildJsonObject {
            for ((k, v) in element) {
                val lowerKey = k.trim().lowercase()
                if (isSensitiveKey(lowerKey)) {
                    put(k, JsonPrimitive(REDACTED))
                } else {
                    put(k, redactJsonElement(v))
                }
            }
        }
        is JsonArray -> buildJsonArray {
            for (item in element) {
                add(redactJsonElement(item))
            }
        }
        is JsonPrimitive -> {
            if (element.isString) {
                JsonPrimitive(redactString(element.content))
            } else {
                element
            }
        }
    }

    /**
     * Truncates an ALREADY-REDACTED string to at most [maxBytes] UTF-8 bytes without splitting
     * multi-byte code points or UTF-16 surrogate pairs.
     */
    fun truncateUtf8(input: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val bytes = input.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) return input
        var usedBytes = 0
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            val cpBytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (usedBytes + cpBytes > maxBytes) break
            usedBytes += cpBytes
            i += charCount
        }
        return input.substring(0, i)
    }

    internal fun isSensitiveKey(lowerKey: String): Boolean {
        val norm = MatchText.fold(lowerKey).replace('-', '_')
        if (norm in SENSITIVE_JSON_KEYS) return true
        if (norm.endsWith("token") || norm.endsWith("tokens")) return true
        if (norm.endsWith("_auth") || norm.endsWith("authorization") || norm.endsWith("passwd") || norm.endsWith("pwd")) return true
        if (norm.endsWith("key") && (
                norm.contains("api") || norm.contains("access") || norm.contains("secret") ||
                    norm.contains("private") || norm.contains("auth") || norm.contains("session")
                )
        ) return true
        if (norm.contains("cookie") || norm.contains("password") || norm.contains("secret") || norm.contains("credential")) {
            return true
        }
        return false
    }
}

sealed interface TimedExecutionResult<out T> {
    data class Completed<T>(val value: T) : TimedExecutionResult<T>
    data class TimedOut(val timeoutMs: Long) : TimedExecutionResult<Nothing>
    data class Busy(val message: String) : TimedExecutionResult<Nothing>
    data class Failed(val throwable: Throwable) : TimedExecutionResult<Nothing>
}

/**
 * Pure-Kotlin bounded timed executor for blocking cross-process diagnostics IPC.
 * Guarantees:
 * - A hung target app NEVER blocks `Dispatchers.IO` or occupies HTTP connection slots beyond [timeoutMs].
 * - On timeout or coroutine cancellation, immediately invokes [onCancel] (e.g. `CancellationSignal.cancel()`)
 *   and interrupts the dedicated worker thread via `Future.cancel(true)`.
 * - Hard concurrency cap ([maxConcurrent]) prevents unbounded thread growth when target apps hang.
 * - Per-key cap ([maxPerKey], keyed by target package) so one hung app cannot take every slot. A slot is
 *   held until the worker really returns, not merely until the caller timed out: a binder call that
 *   ignores interruption still occupies a thread.
 */
class BoundedTimeoutRunner(
    maxConcurrent: Int = DebugBridgePolicy.MAX_CONCURRENT_IPC,
    threadNamePrefix: String = "PicoCU-DebugBridge",
    private val maxPerKey: Int = DebugBridgePolicy.MAX_CONCURRENT_IPC_PER_PACKAGE,
) {
    private val inFlightByKey = HashMap<String, Int>()

    private fun tryAcquire(key: String): Boolean = synchronized(inFlightByKey) {
        val current = inFlightByKey[key] ?: 0
        if (current >= maxPerKey.coerceAtLeast(1)) return false
        inFlightByKey[key] = current + 1
        true
    }

    private fun release(key: String) {
        synchronized(inFlightByKey) {
            val left = (inFlightByKey[key] ?: 0) - 1
            if (left > 0) inFlightByKey[key] = left else inFlightByKey.remove(key)
        }
    }

    private val threadCounter = AtomicInteger(0)
    private val executor = ThreadPoolExecutor(
        0,
        maxConcurrent.coerceAtLeast(1),
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r ->
            Thread(r, "$threadNamePrefix-${threadCounter.incrementAndGet()}").apply {
                isDaemon = true
            }
        },
    )

    suspend fun <T> run(
        timeoutMs: Long,
        onCancel: () -> Unit = {},
        key: String? = null,
        block: () -> T,
    ): TimedExecutionResult<T> {
        if (key != null && !tryAcquire(key)) {
            return TimedExecutionResult.Busy("Diagnostics bridge busy: '$key' already has $maxPerKey requests in flight")
        }
        // Whoever claims first (the worker starting, or a cancel that prevents it) decides who frees the slot
        val claimed = AtomicBoolean(false)
        val deferred = CompletableDeferred<TimedExecutionResult<T>>()
        val future = try {
            executor.submit {
                if (!claimed.compareAndSet(false, true)) return@submit
                val result = try {
                    TimedExecutionResult.Completed(block())
                } catch (t: Throwable) {
                    TimedExecutionResult.Failed(t)
                }
                if (key != null) release(key)
                deferred.complete(result)
            }
        } catch (_: RejectedExecutionException) {
            if (key != null) release(key)
            return TimedExecutionResult.Busy("Diagnostics bridge busy: max concurrent IPC slots saturated")
        }

        val outcome = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } catch (ce: CancellationException) {
            runCatching { onCancel() }
            future.cancel(true)
            if (claimed.compareAndSet(false, true) && key != null) release(key)
            throw ce
        }

        if (outcome == null) {
            runCatching { onCancel() }
            future.cancel(true)
            if (claimed.compareAndSet(false, true) && key != null) release(key)
            return TimedExecutionResult.TimedOut(timeoutMs)
        }
        return outcome
    }

    fun shutdownNow() {
        executor.shutdownNow()
    }
}

sealed interface DebugProviderOutcome {
    data class RawJson(val rawJson: String, val truncated: Boolean = false) : DebugProviderOutcome
    data class NotInstalled(val packageName: String) : DebugProviderOutcome
    data class ProviderMissing(val authority: String) : DebugProviderOutcome
    data class SecurityDenied(val message: String) : DebugProviderOutcome
    data class Timeout(val timeoutMs: Long) : DebugProviderOutcome
    data class Unavailable(val message: String) : DebugProviderOutcome
}

/**
 * Abstract transport seam so [DebugBridgeClient] can be thoroughly unit-tested on JVM
 * without requiring an Android ContentResolver or target APK installed.
 */
interface DebugDiagnosticsTransport {
    suspend fun queryDiagnostics(
        packageName: String,
        kind: String,
        limit: Int?,
        sinceMs: Long?,
    ): DebugProviderOutcome

    suspend fun resetDiagnostics(packageName: String): DebugProviderOutcome
}

/**
 * Android ContentResolver transport querying `content://<pkg>.diagnostics`
 * via `acquireUnstableContentProviderClient` (so target process crashes never kill PicoCU)
 * inside a dedicated [BoundedTimeoutRunner] with `CancellationSignal` support.
 *
 * Strictly aligned with BiliSpace `DebugDiagnosticsProvider`:
 * 1. Primary: `call(method = "summary"|"events"|"last_crash"|"reset")` -> `bundle.getString("json")`
 *    (a null `"json"` for `last_crash` represents "no crash recorded" and succeeds with JSON `null`).
 * 2. Fallback: `query(content://<pkg>.diagnostics/<kind>, ..., cancellationSignal)` ->
 *    single-column `MatrixCursor("json")` read with streaming byte bounds.
 */
class AndroidDebugDiagnosticsTransport(
    private val context: Context,
    private val trustedCertSha256Allowlist: Set<String> = emptySet(),
    private val runner: BoundedTimeoutRunner = sharedRunner,
) : DebugDiagnosticsTransport {

    private sealed interface VerifiedTarget {
        data class Ok(val authority: String) : VerifiedTarget
        data class Error(val outcome: DebugProviderOutcome) : VerifiedTarget
    }

    private fun verifyAndResolveAuthority(packageName: String): VerifiedTarget {
        val pm = context.packageManager
        val pkgInfo = ApkInstaller.getPackageInfoCompat(pm, packageName, includeSignatures = true)
            ?: return VerifiedTarget.Error(DebugProviderOutcome.NotInstalled(packageName))

        val isDebuggable = ((pkgInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val sameSig = runCatching {
            pm.checkSignatures(context.packageName, pkgInfo.packageName) == PackageManager.SIGNATURE_MATCH
        }.getOrDefault(false)
        val targetCerts = extractSigningCertSha256s(pkgInfo)

        val trustErr = DebugBridgePolicy.verifyTargetPackageTrust(
            packageName = pkgInfo.packageName,
            isDebuggable = isDebuggable,
            sameSignatureAsPicoCu = sameSig,
            targetCertSha256s = targetCerts,
            trustedCertSha256Allowlist = trustedCertSha256Allowlist,
        )
        if (trustErr != null) {
            return VerifiedTarget.Error(DebugProviderOutcome.SecurityDenied(trustErr))
        }

        val authority = DebugBridgePolicy.authorityFor(pkgInfo.packageName)
        val providerInfo = runCatching { pm.resolveContentProvider(authority, 0) }.getOrNull()
        if (providerInfo == null || providerInfo.packageName != pkgInfo.packageName) {
            return VerifiedTarget.Error(DebugProviderOutcome.ProviderMissing(authority))
        }
        return VerifiedTarget.Ok(authority)
    }

    override suspend fun queryDiagnostics(
        packageName: String,
        kind: String,
        limit: Int?,
        sinceMs: Long?,
    ): DebugProviderOutcome {
        val authority = when (val v = verifyAndResolveAuthority(packageName)) {
            is VerifiedTarget.Ok -> v.authority
            is VerifiedTarget.Error -> return v.outcome
        }

        val uriBuilder = Uri.parse(DebugBridgePolicy.contentUriString(packageName, kind)).buildUpon()
        if (limit != null) uriBuilder.appendQueryParameter("limit", limit.toString())
        if (sinceMs != null) uriBuilder.appendQueryParameter("sinceMs", sinceMs.toString())
        val uri = uriBuilder.build()

        val signal = CancellationSignal()
        val timed = runner.run(
            timeoutMs = DebugBridgePolicy.QUERY_TIMEOUT_MS,
            onCancel = { signal.cancel() },
            key = packageName,
        ) {
            val client = context.contentResolver.acquireUnstableContentProviderClient(authority)
                ?: return@run DebugProviderOutcome.Unavailable("Failed to acquire ContentProviderClient for $authority")
            try {
                if (signal.isCanceled) {
                    return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                }

                // 1. Primary path: ContentProvider.call(method = summary|events|last_crash)
                val extras = if (limit != null || sinceMs != null) {
                    Bundle().apply {
                        if (limit != null) putInt("limit", limit)
                        if (sinceMs != null) putLong("sinceMs", sinceMs)
                    }
                } else {
                    null
                }
                val callAttempt = runCatching {
                    client.call(kind, null, extras)
                }
                callAttempt.exceptionOrNull()?.let { err ->
                    if (err is SecurityException) {
                        return@run DebugProviderOutcome.SecurityDenied(err.message ?: "Provider rejected caller")
                    }
                    if (err is OperationCanceledException) {
                        return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                    }
                }
                if (callAttempt.isSuccess) {
                    val bundle = callAttempt.getOrNull()
                    if (bundle != null) {
                        val callJson = bundle.getString("json")
                            ?: bundle.getString("payload")
                            ?: bundle.getString("data")
                        if (callJson != null) {
                            return@run DebugProviderOutcome.RawJson(callJson)
                        }
                        if (kind == "last_crash") {
                            // BiliSpace DebugDiagnosticsProvider returns bundle with json=null when no crash recorded
                            return@run DebugProviderOutcome.RawJson("null")
                        }
                    }
                }

                if (signal.isCanceled) {
                    return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                }

                // 2. Fallback path: ContentProvider.query(..., cancellationSignal) with streaming byte bounds
                val queryAttempt = runCatching {
                    client.query(uri, null, null, null, null, signal)?.use { cursor ->
                        extractJsonFromCursor(cursor, kind, DebugBridgePolicy.MAX_UNREDACTED_BUFFER_BYTES, signal)
                    }
                }
                queryAttempt.exceptionOrNull()?.let { err ->
                    if (err is SecurityException) {
                        return@run DebugProviderOutcome.SecurityDenied(err.message ?: "Provider rejected caller")
                    }
                    if (err is OperationCanceledException) {
                        return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                    }
                }
                val cursorRes = queryAttempt.getOrNull()
                if (cursorRes != null) {
                    return@run DebugProviderOutcome.RawJson(cursorRes.first, truncated = cursorRes.second)
                }

                if (signal.isCanceled) {
                    return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                }

                // 3. Tertiary path: ContentProvider.openFile(uri, "r", cancellationSignal)
                val fileAttempt = runCatching {
                    client.openFile(uri, "r", signal)?.use { pfd ->
                        FileInputStream(pfd.fileDescriptor).use { fis ->
                            val cap = DebugBridgePolicy.MAX_UNREDACTED_BUFFER_BYTES
                            val buf = ByteArray(cap + 1)
                            var total = 0
                            while (total < buf.size && !signal.isCanceled) {
                                val n = fis.read(buf, total, buf.size - total)
                                if (n <= 0) break
                                total += n
                            }
                            val hitCap = total > cap
                            val str = String(buf, 0, minOf(total, cap), StandardCharsets.UTF_8)
                            str to hitCap
                        }
                    }
                }
                fileAttempt.exceptionOrNull()?.let { err ->
                    if (err is SecurityException) {
                        return@run DebugProviderOutcome.SecurityDenied(err.message ?: "Provider rejected caller")
                    }
                    if (err is OperationCanceledException) {
                        return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                    }
                }
                val fileRes = fileAttempt.getOrNull()
                if (fileRes != null) {
                    return@run DebugProviderOutcome.RawJson(fileRes.first, truncated = fileRes.second)
                }

                DebugProviderOutcome.Unavailable("Provider '$authority' returned empty diagnostics for '$kind'")
            } catch (se: SecurityException) {
                DebugProviderOutcome.SecurityDenied(se.message ?: "Provider rejected caller")
            } catch (_: OperationCanceledException) {
                DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
            } catch (t: Throwable) {
                DebugProviderOutcome.Unavailable("Provider error: ${t.javaClass.simpleName}")
            } finally {
                runCatching { client.close() }
            }
        }

        return when (timed) {
            is TimedExecutionResult.Completed -> timed.value
            is TimedExecutionResult.TimedOut -> DebugProviderOutcome.Timeout(timed.timeoutMs)
            is TimedExecutionResult.Busy -> DebugProviderOutcome.Unavailable(timed.message)
            is TimedExecutionResult.Failed -> DebugProviderOutcome.Unavailable("Provider error: ${timed.throwable.javaClass.simpleName}")
        }
    }

    override suspend fun resetDiagnostics(packageName: String): DebugProviderOutcome {
        val authority = when (val v = verifyAndResolveAuthority(packageName)) {
            is VerifiedTarget.Ok -> v.authority
            is VerifiedTarget.Error -> return v.outcome
        }

        val uri = Uri.parse("content://$authority/reset")
        val signal = CancellationSignal()
        val timed = runner.run(
            timeoutMs = DebugBridgePolicy.QUERY_TIMEOUT_MS,
            onCancel = { signal.cancel() },
            key = packageName,
        ) {
            val client = context.contentResolver.acquireUnstableContentProviderClient(authority)
                ?: return@run DebugProviderOutcome.Unavailable("Failed to acquire ContentProviderClient for $authority")
            try {
                if (signal.isCanceled) {
                    return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                }
                // 1. Primary path: ContentProvider.call("reset", null, null)
                val callAttempt = runCatching {
                    client.call("reset", null, null)?.let { b ->
                        b.getString("json") ?: """{"ok":true}"""
                    }
                }
                callAttempt.exceptionOrNull()?.let { err ->
                    if (err is SecurityException) {
                        return@run DebugProviderOutcome.SecurityDenied(err.message ?: "Provider rejected caller")
                    }
                    if (err is OperationCanceledException) {
                        return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                    }
                }
                val callJson = callAttempt.getOrNull()
                if (callJson != null) {
                    return@run DebugProviderOutcome.RawJson(callJson)
                }

                if (signal.isCanceled) {
                    return@run DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
                }

                // 2. Fallback path: ContentProvider.delete(content://<pkg>.diagnostics/reset)
                val delAttempt = runCatching { client.delete(uri, null, null) }
                if (delAttempt.isSuccess) {
                    return@run DebugProviderOutcome.RawJson("""{"reset":true,"deleted":${delAttempt.getOrDefault(0)}}""")
                }
                delAttempt.exceptionOrNull()?.let { err ->
                    if (err is SecurityException) {
                        return@run DebugProviderOutcome.SecurityDenied(err.message ?: "Provider rejected caller")
                    }
                }
                DebugProviderOutcome.Unavailable("Provider '$authority' does not support diagnostics reset")
            } catch (se: SecurityException) {
                DebugProviderOutcome.SecurityDenied(se.message ?: "Provider rejected caller")
            } catch (_: OperationCanceledException) {
                DebugProviderOutcome.Timeout(DebugBridgePolicy.QUERY_TIMEOUT_MS)
            } catch (t: Throwable) {
                DebugProviderOutcome.Unavailable("Provider reset error: ${t.javaClass.simpleName}")
            } finally {
                runCatching { client.close() }
            }
        }

        return when (timed) {
            is TimedExecutionResult.Completed -> timed.value
            is TimedExecutionResult.TimedOut -> DebugProviderOutcome.Timeout(timed.timeoutMs)
            is TimedExecutionResult.Busy -> DebugProviderOutcome.Unavailable(timed.message)
            is TimedExecutionResult.Failed -> DebugProviderOutcome.Unavailable("Provider reset error: ${timed.throwable.javaClass.simpleName}")
        }
    }

    private fun extractJsonFromCursor(
        cursor: Cursor,
        kind: String,
        maxBytes: Int,
        signal: CancellationSignal? = null,
    ): Pair<String, Boolean>? {
        if (!cursor.moveToFirst()) {
            return when (kind) {
                "last_crash" -> "null" to false
                "events" -> "[]" to false
                else -> null
            }
        }
        val cols = cursor.columnNames ?: return null
        if (cols.isEmpty()) return null

        val jsonColIdx = cols.indexOfFirst {
            it.equals("json", ignoreCase = true) ||
                it.equals("payload", ignoreCase = true) ||
                it.equals("data", ignoreCase = true) ||
                it.equals("body", ignoreCase = true) ||
                it.equals("content", ignoreCase = true)
        }

        // Single-column "json" MatrixCursor (BiliSpace contract:
        // 1 row for summary/last_crash, or 0..N rows of JSON event objects for events)
        if (jsonColIdx >= 0) {
            if (cursor.count == 1 && kind != "events") {
                val single = cursor.getString(jsonColIdx)
                    ?: return if (kind == "last_crash") ("null" to false) else null
                val byteLen = single.toByteArray(StandardCharsets.UTF_8).size
                return if (byteLen > maxBytes) {
                    DiagnosticsRedactor.truncateUtf8(single, maxBytes) to true
                } else {
                    single to false
                }
            }
            val rowSeq = sequence {
                do {
                    if (signal?.isCanceled == true) break
                    val rowJson = cursor.getString(jsonColIdx)?.trim()
                    if (!rowJson.isNullOrEmpty()) {
                        yield(rowJson)
                    }
                } while (cursor.moveToNext())
            }
            return combineJsonRowsBounded(rowSeq, kind = kind, maxBytes = maxBytes)
        }

        if (cursor.count == 1 && cols.size == 1 && kind != "events") {
            val singleVal = cursor.getString(0)?.trim()
            if (singleVal != null && (singleVal.startsWith("{") || singleVal.startsWith("["))) {
                val byteLen = singleVal.toByteArray(StandardCharsets.UTF_8).size
                return if (byteLen > maxBytes) {
                    DiagnosticsRedactor.truncateUtf8(singleVal, maxBytes) to true
                } else {
                    singleVal to false
                }
            }
        }

        // Generic tabular cursor -> JSON array of row objects with streaming byte bound
        var bytesUsed = 2 // "[]"
        var truncated = false
        val items = ArrayList<JsonElement>()
        do {
            if (signal?.isCanceled == true) break
            val rowObj = buildJsonObject {
                for (i in cols.indices) {
                    val colName = cols[i]
                    when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> put(colName, JsonNull)
                        Cursor.FIELD_TYPE_INTEGER -> put(colName, cursor.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> put(colName, cursor.getDouble(i))
                        Cursor.FIELD_TYPE_STRING -> put(colName, cursor.getString(i))
                        Cursor.FIELD_TYPE_BLOB -> put(colName, "<blob:${cursor.getBlob(i)?.size ?: 0}B>")
                    }
                }
            }
            val rowBytes = rowObj.toString().toByteArray(StandardCharsets.UTF_8).size + (if (items.isEmpty()) 0 else 1)
            if (items.isNotEmpty() && bytesUsed + rowBytes > maxBytes) {
                truncated = true
                break
            }
            items.add(rowObj)
            bytesUsed += rowBytes
            if (bytesUsed >= maxBytes) {
                if (cursor.moveToNext()) {
                    truncated = true
                }
                break
            }
        } while (cursor.moveToNext())

        return JsonArray(items).toString() to truncated
    }

    companion object {
        private val sharedRunner = BoundedTimeoutRunner(DebugBridgePolicy.MAX_CONCURRENT_IPC)
        private val rowJsonParser = Json { ignoreUnknownKeys = true }

        /**
         * Combines multi-row single-column JSON strings from a MatrixCursor("json")
         * into a single JSON array string.
         */
        fun combineJsonRows(rows: List<String>): String =
            combineJsonRowsBounded(rows.asSequence(), kind = "events", maxBytes = Int.MAX_VALUE).first

        /**
         * Lazily consumes [rows] from a cursor sequence, enforcing [maxBytes] WHILE reading
         * so oversized cursors terminate immediately instead of buffering all rows into RAM.
         * Also ensures 1-row `events` cursors returning a JSON object are consistently wrapped
         * as a JSON array (matching BiliSpace `DebugDiagnosticsProvider.call("events")`).
         */
        fun combineJsonRowsBounded(
            rows: Sequence<String>,
            kind: String = "events",
            maxBytes: Int = DebugBridgePolicy.MAX_PAYLOAD_BYTES,
        ): Pair<String, Boolean> {
            val elements = ArrayList<JsonElement>()
            var bytesUsed = 2 // "[]"
            var truncated = false
            val iter = rows.iterator()
            while (iter.hasNext()) {
                val raw = iter.next().trim()
                if (raw.isEmpty()) continue
                val elem = runCatching { rowJsonParser.parseToJsonElement(raw) }
                    .getOrElse { JsonPrimitive(raw) }

                // If provider returned a single pre-wrapped JSONArray for events in 1 row, unwrap or return directly
                if (kind == "events" && elements.isEmpty() && elem is JsonArray && !iter.hasNext()) {
                    val serialized = elem.toString()
                    val size = serialized.toByteArray(StandardCharsets.UTF_8).size
                    return if (size > maxBytes) {
                        DiagnosticsRedactor.truncateUtf8(serialized, maxBytes) to true
                    } else {
                        serialized to false
                    }
                }

                val elemBytes = elem.toString().toByteArray(StandardCharsets.UTF_8).size + (if (elements.isEmpty()) 0 else 1)
                if (elements.isNotEmpty() && bytesUsed + elemBytes > maxBytes) {
                    truncated = true
                    break
                }
                if (elements.isEmpty() && elemBytes > maxBytes) {
                    // First row alone exceeds budget: stop immediately after bounding this row
                    val bounded = DiagnosticsRedactor.truncateUtf8(raw, maxBytes)
                    elements.add(JsonPrimitive(bounded))
                    truncated = true
                    break
                }
                elements.add(elem)
                bytesUsed += elemBytes
                if (bytesUsed >= maxBytes) {
                    if (iter.hasNext()) {
                        truncated = true
                    }
                    break
                }
            }
            return JsonArray(elements).toString() to truncated
        }

        private fun extractSigningCertSha256s(info: PackageInfo?): Set<String> {
            val signingInfo = info?.signingInfo ?: return emptySet()
            val sigs = if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            } ?: return emptySet()
            val digest = MessageDigest.getInstance("SHA-256")
            return sigs.map { sig ->
                LocalHttpServer.bytesToHex(digest.digest(sig.toByteArray()))
            }.toSet()
        }
    }
}

/**
 * DebugBridge v1 client enforcing package whitelist, kind allowlist, redact-before-bound
 * size limits, secondary redaction, and structured error responses.
 */
class DebugBridgeClient(
    private val transport: DebugDiagnosticsTransport,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun fetchDiagnostics(
        pkg: String? = null,
        kind: String? = null,
        limit: Int? = null,
        sinceMs: Long? = null,
    ): Pair<Int, DiagnosticsResponse> {
        val targetPkg = pkg?.trim()?.takeIf { it.isNotEmpty() } ?: DebugBridgePolicy.DEFAULT_PACKAGE
        val targetKind = kind?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "summary"

        if (!DebugBridgePolicy.isAllowedPackage(targetPkg)) {
            return 403 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = targetKind,
                errorCode = "PACKAGE_NOT_ALLOWED",
                error = "DebugBridge is strictly restricted to packages starting with '${DebugBridgePolicy.ALLOWED_PACKAGE_PREFIX}'",
                retrievedAtMs = nowMs(),
            )
        }

        if (!DebugBridgePolicy.isAllowedKind(targetKind)) {
            return 400 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = targetKind,
                errorCode = "UNSUPPORTED_DIAGNOSTICS_KIND",
                error = "Unsupported diagnostics kind '$targetKind'; expected one of: ${DebugBridgePolicy.ALLOWED_KINDS.sorted().joinToString(", ")}",
                retrievedAtMs = nowMs(),
            )
        }

        val safeLimit = limit?.coerceIn(1, 200)
        val authority = DebugBridgePolicy.authorityFor(targetPkg)
        val outcome = try {
            transport.queryDiagnostics(targetPkg, targetKind, safeLimit, sinceMs)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            DebugProviderOutcome.Unavailable("Bridge transport error: ${t.javaClass.simpleName}")
        }

        return formatOutcome(targetPkg, targetKind, authority, outcome, safeLimit, sinceMs)
    }

    suspend fun resetDiagnostics(pkg: String? = null): Pair<Int, DiagnosticsResponse> {
        val targetPkg = pkg?.trim()?.takeIf { it.isNotEmpty() } ?: DebugBridgePolicy.DEFAULT_PACKAGE
        if (!DebugBridgePolicy.isAllowedPackage(targetPkg)) {
            return 403 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = "reset",
                errorCode = "PACKAGE_NOT_ALLOWED",
                error = "DebugBridge reset is strictly restricted to packages starting with '${DebugBridgePolicy.ALLOWED_PACKAGE_PREFIX}'",
                retrievedAtMs = nowMs(),
            )
        }

        val authority = DebugBridgePolicy.authorityFor(targetPkg)
        val outcome = try {
            transport.resetDiagnostics(targetPkg)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            DebugProviderOutcome.Unavailable("Bridge transport error: ${t.javaClass.simpleName}")
        }

        return formatOutcome(targetPkg, "reset", authority, outcome, limit = null, sinceMs = null)
    }

    private fun filterEventsIfRequested(
        element: JsonElement,
        targetKind: String,
        limit: Int?,
        sinceMs: Long?,
    ): JsonElement {
        if (targetKind != "events" || element !is JsonArray || (limit == null && sinceMs == null)) {
            return element
        }
        var items: List<JsonElement> = element
        if (sinceMs != null) {
            items = items.filter { item ->
                val obj = item as? JsonObject ?: return@filter true
                val ts = (obj["time_ms"] as? JsonPrimitive)?.longOrNull
                    ?: (obj["timestampMs"] as? JsonPrimitive)?.longOrNull
                ts == null || ts >= sinceMs
            }
        }
        if (limit != null && items.size > limit) {
            items = items.takeLast(limit)
        }
        return JsonArray(items)
    }

    private fun formatOutcome(
        targetPkg: String,
        targetKind: String,
        authority: String,
        outcome: DebugProviderOutcome,
        limit: Int?,
        sinceMs: Long?,
    ): Pair<Int, DiagnosticsResponse> {
        val ts = nowMs()
        return when (outcome) {
            is DebugProviderOutcome.RawJson -> {
                // CRITICAL (P1-redact-fallback): ALWAYS redact the FULL payload FIRST
                // (structured JSON redaction if valid JSON, otherwise full-string redaction
                // covering quoted/hyphenated credential keys) BEFORE applying byte-size bounds!
                val parsedAndRedacted: JsonElement? = runCatching {
                    val elem = json.parseToJsonElement(outcome.rawJson)
                    val redacted = DiagnosticsRedactor.redactJsonElement(elem)
                    filterEventsIfRequested(redacted, targetKind, limit, sinceMs)
                }.getOrNull()

                val finalElement: JsonElement
                val finalTruncated: Boolean

                if (parsedAndRedacted != null) {
                    val serializedRedacted = parsedAndRedacted.toString()
                    val redactedBytes = serializedRedacted.toByteArray(StandardCharsets.UTF_8)
                    if (redactedBytes.size > DebugBridgePolicy.MAX_PAYLOAD_BYTES) {
                        val bounded = DiagnosticsRedactor.truncateUtf8(
                            serializedRedacted,
                            DebugBridgePolicy.MAX_PAYLOAD_BYTES,
                        )
                        finalElement = JsonPrimitive(bounded)
                        finalTruncated = true
                    } else {
                        finalElement = parsedAndRedacted
                        finalTruncated = outcome.truncated
                    }
                } else {
                    // Non-JSON or transport-truncated payload: redact FULL text FIRST, then bound size
                    val redactedFull = DiagnosticsRedactor.redactString(outcome.rawJson)
                    val redactedBytes = redactedFull.toByteArray(StandardCharsets.UTF_8)
                    val exceeded = redactedBytes.size > DebugBridgePolicy.MAX_PAYLOAD_BYTES
                    val bounded = if (exceeded) {
                        DiagnosticsRedactor.truncateUtf8(redactedFull, DebugBridgePolicy.MAX_PAYLOAD_BYTES)
                    } else {
                        redactedFull
                    }
                    finalElement = JsonPrimitive(bounded)
                    finalTruncated = outcome.truncated || exceeded
                }

                200 to DiagnosticsResponse(
                    ok = true,
                    packageName = targetPkg,
                    kind = targetKind,
                    authority = authority,
                    untrusted = true,
                    redacted = true,
                    truncated = finalTruncated,
                    retrievedAtMs = ts,
                    data = finalElement,
                )
            }
            is DebugProviderOutcome.NotInstalled -> 404 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = targetKind,
                authority = authority,
                errorCode = "TARGET_APP_NOT_INSTALLED",
                error = "Target debug application '${outcome.packageName}' is not installed",
                retrievedAtMs = ts,
            )
            is DebugProviderOutcome.ProviderMissing -> 404 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = targetKind,
                authority = authority,
                errorCode = "PROVIDER_NOT_FOUND",
                error = "Diagnostics provider '${outcome.authority}' is not exposed by '$targetPkg' (ensure debug build is installed)",
                retrievedAtMs = ts,
            )
            is DebugProviderOutcome.SecurityDenied -> 403 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = targetKind,
                authority = authority,
                errorCode = "CALLER_REJECTED",
                error = DiagnosticsRedactor.redactString(outcome.message),
                retrievedAtMs = ts,
            )
            is DebugProviderOutcome.Timeout -> 504 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = targetKind,
                authority = authority,
                errorCode = "DIAGNOSTICS_TIMEOUT",
                error = "Timed out after ${outcome.timeoutMs}ms querying diagnostics provider '$authority'",
                retrievedAtMs = ts,
            )
            is DebugProviderOutcome.Unavailable -> 503 to DiagnosticsResponse(
                ok = false,
                packageName = targetPkg,
                kind = targetKind,
                authority = authority,
                errorCode = "APP_UNAVAILABLE",
                error = DiagnosticsRedactor.redactString(outcome.message),
                retrievedAtMs = ts,
            )
        }
    }
}
