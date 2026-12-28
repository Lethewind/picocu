package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

data class NodeFacts(
    val bounds: BoundsDto,
    val isPassword: Boolean = false,
    val inputType: Int = 0,
    val editable: Boolean = false,
    val viewId: String? = null,
    val label: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val hint: String? = null,
)

data class WindowFacts(
    val windowId: Int,
    val displayId: Int = 0,
    val layer: Int = 0,
    val type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
    val packageName: String? = null,
    val className: String? = null,
    val title: String? = null,
    val bounds: BoundsDto = BoundsDto(0, 0, 0, 0),
    val nodes: List<NodeFacts> = emptyList(),
    val truncated: Boolean = false,
    /**
     * True when the platform reported NO windows and this entry was derived from the active root only.
     * It still protects clicks / tree reads, but never counts as evidence that a screenshot is safe.
     */
    val synthesized: Boolean = false,
    /**
     * True when the window is known to carry Android FLAG_SECURE (e.g. detected via window capture probe).
     */
    val flagSecure: Boolean = false,
)

data class DeviceFacts(
    val keyguardLocked: Boolean = false,
    val ownPackage: String = DEFAULT_OWN_PACKAGE,
    val overlayBounds: List<BoundsDto> = emptyList(),
) {
    companion object {
        const val DEFAULT_OWN_PACKAGE = "dev.lethewind.picocu"
    }
}

enum class GuardOperation {
    READ_TREE,
    READ_EVENTS,
    READ_DIAGNOSTICS,
    RESET_DIAGNOSTICS,
    CLIPBOARD_READ,
    CLIPBOARD_WRITE,
    SCREENSHOT_WINDOW,
    SCREENSHOT_DISPLAY,
    CLICK,
    GESTURE,
    SET_TEXT,
    GLOBAL_BACK_HOME,
    GLOBAL_OTHER,
    LAUNCH,
    INSTALL,
}

data class GuardRequest(
    val operation: GuardOperation,
    val targetWindowId: Int? = null,
    val targetPackage: String? = null,
    val targetDisplayId: Int? = null,
    val points: List<Pair<Float, Float>> = emptyList(),
    val targetNode: NodeFacts? = null,
)

sealed interface GuardVerdict {
    data object Allow : GuardVerdict
    data class Mask(val ruleIds: Set<String>, val reason: String) : GuardVerdict
    data class Deny(val ruleId: String, val reason: String) : GuardVerdict

    val isDenied: Boolean get() = this is Deny
}

@Serializable
data class GuardUserConfig(
    val schema: Int = 1,
    val blockedPackages: Set<String> = emptySet(),
    val extraStrongKeywords: Set<String> = emptySet(),
    val settingsAutomationUntilMs: Long = 0L,
)

/**
 * Folds text for keyword matching ONLY (never for display): removes zero-width / bidi / filler
 * characters and combining marks, applies NFKC (full-width, ligatures, compatibility forms), maps
 * common Cyrillic / Greek look-alikes to Latin, and lowercases.
 */
object MatchText {
    private const val CONFUSABLE_FROM = "аеорсухіјѕԁһԛԝкмтвнοαερικντυχγ"
    private const val CONFUSABLE_TO = "aeopcyxijsdhqwkmtbhoaepikvtuxy"

    fun isInvisible(ch: Char): Boolean = when (ch.code) {
        0x00AD, 0x034F, 0x061C, 0x115F, 0x1160, 0x17B4, 0x17B5, 0x3164, 0xFEFF, 0xFFA0 -> true
        in 0x180B..0x180F, in 0x200B..0x200F, in 0x202A..0x202E, in 0x2060..0x206F, in 0xFE00..0xFE0F -> true
        else -> false
    }

    fun stripInvisible(s: String): String =
        if (s.any { isInvisible(it) }) s.filterNot { isInvisible(it) } else s

    /** Length-preserving per-char fold, so match offsets stay valid in the source string. */
    fun foldChar(ch: Char): Char {
        val c = if (ch.code in 0xFF01..0xFF5E) (ch.code - 0xFEE0).toChar() else ch
        if (c.code < 0x80) return c.lowercaseChar()
        val lower = c.lowercaseChar()
        val idx = CONFUSABLE_FROM.indexOf(lower)
        return if (idx >= 0) CONFUSABLE_TO[idx] else lower
    }

    fun foldPreservingLength(s: String): String {
        val out = CharArray(s.length)
        for (i in s.indices) out[i] = foldChar(s[i])
        return String(out)
    }

    fun fold(s: String): String {
        if (s.all { it.code < 0x80 }) return s.lowercase()
        val decomposed = Normalizer.normalize(stripInvisible(s), Normalizer.Form.NFKD)
        val bare = decomposed.filterNot { Character.getType(it) == Character.NON_SPACING_MARK.toInt() || isInvisible(it) }
        return foldPreservingLength(Normalizer.normalize(bare, Normalizer.Form.NFKC))
    }
}

/**
 * Pure-Kotlin sensitive screen & window guard.
 * Evaluates password fields (including visible-password inputType), OTP inputs,
 * payment/banking/cashier apps & windows, system credential prompts, keyguard lock,
 * installer/settings automation attempts, PicoCU self-interaction, and user blocklist.
 *
 * Fail-closed: any unexpected internal error produces Deny("guard.internal_error").
 */
class SensitiveScreenGuard(
    initialConfig: GuardUserConfig = GuardUserConfig(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    store: SafetyPrefsStore? = null,
) {
    private val configLock = Any()

    @Volatile
    private var prefsStore: SafetyPrefsStore? = store

    @Volatile
    private var userConfig: GuardUserConfig = loadInitialConfig(store, initialConfig)

    // Remembers windowIds that have exhibited a password field until the window disappears
    private val stickyPasswordWindows = ConcurrentHashMap.newKeySet<Int>()

    // Remembers windowIds known to carry FLAG_SECURE until the window disappears
    private val stickySecureWindows = ConcurrentHashMap.newKeySet<Int>()

    fun attachStore(store: SafetyPrefsStore) {
        synchronized(configLock) {
            prefsStore = store
            val persisted = decodeConfig(store.getString(KEY_USER_CONFIG))
            if (persisted != null) {
                userConfig = persisted
            } else if (userConfig != GuardUserConfig()) {
                persistConfigLocked(userConfig)
            }
        }
    }

    fun getUserConfig(): GuardUserConfig = userConfig

    fun updateUserConfig(config: GuardUserConfig) {
        synchronized(configLock) {
            userConfig = config
            persistConfigLocked(config)
        }
    }

    fun addUserBlockedPackage(packagePattern: String): GuardUserConfig {
        val clean = packagePattern.trim()
        if (clean.isEmpty()) return userConfig
        synchronized(configLock) {
            val updated = userConfig.copy(blockedPackages = userConfig.blockedPackages + clean)
            userConfig = updated
            persistConfigLocked(updated)
            return updated
        }
    }

    fun removeUserBlockedPackage(packagePattern: String): GuardUserConfig {
        val clean = packagePattern.trim()
        synchronized(configLock) {
            val updated = userConfig.copy(blockedPackages = userConfig.blockedPackages - clean)
            userConfig = updated
            persistConfigLocked(updated)
            return updated
        }
    }

    private fun persistConfigLocked(config: GuardUserConfig) {
        val s = prefsStore ?: return
        runCatching {
            s.putString(KEY_USER_CONFIG, configJson.encodeToString(config))
        }
    }

    fun clearStickyPasswordWindows() {
        stickyPasswordWindows.clear()
        stickySecureWindows.clear()
    }

    fun markWindowFlagSecure(windowId: Int) {
        if (windowId > 0) {
            stickySecureWindows.add(windowId)
        }
    }

    /**
     * Classifies a single window into its highest-severity sensitivity rule, or null if ordinary.
     */
    fun classifyWindow(window: WindowFacts, device: DeviceFacts): String? {
        val pkg = window.packageName?.trim()?.lowercase()
        val cls = window.className?.trim()?.let { MatchText.fold(it) }
        val title = window.title?.trim()?.let { MatchText.fold(it) }

        // 1. Own PicoCU window
        if (pkg != null && pkg == device.ownPackage.lowercase()) {
            return RULE_SELF_WINDOW
        }

        // 1b. Known FLAG_SECURE protected window
        if (window.flagSecure || stickySecureWindows.contains(window.windowId)) {
            if (window.flagSecure && window.windowId > 0) {
                stickySecureWindows.add(window.windowId)
            }
            return RULE_FLAG_SECURE
        }

        // 2. User-configured blocklist (exact or prefix.*)
        if (pkg != null && matchesUserBlocklist(pkg, userConfig.blockedPackages)) {
            return RULE_USER_BLOCKLIST
        }

        // 3. System auth / biometric / credential prompts
        if (isSystemAuthWindow(pkg, cls, title)) {
            return RULE_AUTH_SYSTEM_PROMPT
        }

        // 4. Built-in payment / banking / wallet packages
        if (pkg != null && isPaymentPackage(pkg)) {
            return RULE_PAYMENT_PACKAGE
        }

        // 5. Payment / cashier window heuristics (activity class, strong keyword, or >=2 weak keywords)
        if (isPaymentWindow(pkg, cls, title, window.nodes)) {
            return RULE_PAYMENT_WINDOW
        }

        // 6. Password field (isPassword or password inputType or sticky memory for visible-password toggle)
        if (window.nodes.any { isPasswordNode(it) }) {
            stickyPasswordWindows.add(window.windowId)
            return RULE_AUTH_PASSWORD_FIELD
        }
        if (stickyPasswordWindows.contains(window.windowId)) {
            return RULE_AUTH_PASSWORD_FIELD
        }

        // 7. OTP / verification code editable field
        if (window.nodes.any { isOtpNode(it) }) {
            return RULE_AUTH_OTP_FIELD
        }

        // 8. System package installer / permission controller
        if (pkg != null && isInstallerOrPermissionPackage(pkg, cls)) {
            return RULE_SYSTEM_INSTALLER
        }

        // 9. Sensitive system settings (accessibility, unknown sources, developer options)
        if (pkg != null && isRestrictedSettingsWindow(pkg, cls, title, window.nodes)) {
            return RULE_SYSTEM_SETTINGS
        }

        // 10. Application window with unreadable package name or truncated traversal
        // Conservative fail-closed: if the node/depth budget was hit, an unvisited subtree may
        // contain a deep password or OTP field, so classify as RULE_WINDOW_UNKNOWN.
        if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
            if (pkg.isNullOrEmpty() || window.truncated) {
                return RULE_WINDOW_UNKNOWN
            }
        }

        return null
    }

    /**
     * Produces per-window verdicts for tree/event sanitization.
     */
    fun evaluateWindowsForRead(
        windows: List<WindowFacts>,
        device: DeviceFacts,
    ): Map<Int, GuardVerdict> {
        pruneStickyWindows(windows)
        if (device.keyguardLocked) {
            return windows.associate { it.windowId to GuardVerdict.Deny(RULE_DEVICE_KEYGUARD, "Device keyguard is locked") }
        }
        val out = LinkedHashMap<Int, GuardVerdict>(windows.size)
        for (w in windows) {
            val rule = runCatching { classifyWindow(w, device) }
                .getOrElse { return windows.associate { it.windowId to GuardVerdict.Deny(RULE_INTERNAL_ERROR, "Guard evaluation error") } }
            out[w.windowId] = when (rule) {
                null -> GuardVerdict.Allow
                RULE_AUTH_PASSWORD_FIELD, RULE_AUTH_OTP_FIELD ->
                    GuardVerdict.Mask(setOf(rule), "Sensitive input masked")
                RULE_SELF_WINDOW ->
                    GuardVerdict.Deny(RULE_SELF_WINDOW, "Own PicoCU window hidden")
                RULE_PAYMENT_PACKAGE, RULE_PAYMENT_WINDOW, RULE_AUTH_SYSTEM_PROMPT, RULE_USER_BLOCKLIST, RULE_FLAG_SECURE ->
                    GuardVerdict.Deny(rule, "Sensitive window content hidden")
                RULE_WINDOW_UNKNOWN ->
                    GuardVerdict.Mask(setOf(rule), "Unknown window masked")
                else -> GuardVerdict.Allow
            }
        }
        return out
    }

    /**
     * Evaluates an operation request against the current visible windows and device state.
     * Never throws; any internal failure fails closed with Deny("guard.internal_error").
     */
    fun evaluate(
        request: GuardRequest,
        windows: List<WindowFacts>,
        device: DeviceFacts,
    ): GuardVerdict {
        return try {
            evaluateInternal(request, windows, device)
        } catch (_: Throwable) {
            GuardVerdict.Deny(RULE_INTERNAL_ERROR, "Guard internal evaluation error")
        }
    }

    private fun evaluateInternal(
        request: GuardRequest,
        windows: List<WindowFacts>,
        device: DeviceFacts,
    ): GuardVerdict {
        pruneStickyWindows(windows)

        // Keyguard locked blocks EVERY operation (including back/home)
        if (device.keyguardLocked) {
            return GuardVerdict.Deny(RULE_DEVICE_KEYGUARD, "Device keyguard is locked")
        }

        // Launch check against target package blocklist/payment/self
        if (request.operation == GuardOperation.LAUNCH && !request.targetPackage.isNullOrBlank()) {
            val lp = request.targetPackage.trim().lowercase()
            if (lp == device.ownPackage.lowercase()) {
                return GuardVerdict.Deny(RULE_SELF_WINDOW, "Cannot remotely launch PicoCU itself")
            }
            if (matchesUserBlocklist(lp, userConfig.blockedPackages)) {
                return GuardVerdict.Deny(RULE_USER_BLOCKLIST, "Target package is in user blocklist")
            }
            if (isPaymentPackage(lp)) {
                return GuardVerdict.Deny(RULE_PAYMENT_PACKAGE, "Target package is a sensitive payment/banking app")
            }
        }

        // Check explicit target node (e.g. focused editable node on set_text without selector)
        if (request.targetNode != null) {
            if (isPasswordNode(request.targetNode)) {
                return GuardVerdict.Deny(RULE_AUTH_PASSWORD_FIELD, "Target node is a password field")
            }
            if (isOtpNode(request.targetNode)) {
                return GuardVerdict.Deny(RULE_AUTH_OTP_FIELD, "Target node is an OTP/verification field")
            }
        }

        // Classify all visible windows
        val classified = windows.associateWith { classifyWindow(it, device) }

        // Global back/home is allowed to escape sensitive windows (except keyguard checked above)
        if (request.operation == GuardOperation.GLOBAL_BACK_HOME) {
            return GuardVerdict.Allow
        }

        // For READ_TREE / READ_EVENTS, check global hard-block conditions; per-window redaction happens in TreeSanitizer
        if (request.operation == GuardOperation.READ_TREE || request.operation == GuardOperation.READ_EVENTS) {
            return GuardVerdict.Allow
        }

        // For CLIPBOARD_READ / CLIPBOARD_WRITE: fail-closed full per-window check via shared helper
        if (request.operation == GuardOperation.CLIPBOARD_READ || request.operation == GuardOperation.CLIPBOARD_WRITE) {
            return evaluateClipboardAccess(windows, device)
        }

        // For READ_DIAGNOSTICS / RESET_DIAGNOSTICS:
        // Keyguard is already denied above; also block if target package is sensitive/blocked
        // or if any currently visible window is sensitive (password/OTP/payment/system auth/user blocklist).
        if (request.operation == GuardOperation.READ_DIAGNOSTICS || request.operation == GuardOperation.RESET_DIAGNOSTICS) {
            val targetPkg = request.targetPackage?.trim()?.lowercase()
            if (!targetPkg.isNullOrEmpty()) {
                if (targetPkg == device.ownPackage.lowercase()) {
                    return GuardVerdict.Deny(RULE_SELF_WINDOW, "Cannot access diagnostics for PicoCU itself")
                }
                if (matchesUserBlocklist(targetPkg, userConfig.blockedPackages)) {
                    return GuardVerdict.Deny(RULE_USER_BLOCKLIST, "Target diagnostics package is in user blocklist")
                }
                if (isPaymentPackage(targetPkg)) {
                    return GuardVerdict.Deny(RULE_PAYMENT_PACKAGE, "Target diagnostics package is a sensitive payment/banking app")
                }
            }
            for ((_, rule) in classified) {
                if (rule != null && isScreenshotBlockingRule(rule, isDisplayCapture = true)) {
                    return GuardVerdict.Deny(rule, "Diagnostics operation blocked while sensitive screen is visible")
                }
            }
            return GuardVerdict.Allow
        }

        // For SCREENSHOT_DISPLAY:
        // Fail-closed if no windows are reported (overall or for the requested displayId),
        // and block if ANY visible window on the target display (or any display) is sensitive.
        if (request.operation == GuardOperation.SCREENSHOT_DISPLAY) {
            if (windows.none { !it.synthesized }) {
                return GuardVerdict.Deny(
                    RULE_WINDOW_UNKNOWN,
                    "No accessibility windows reported; refusing display screenshot (fail-closed)",
                )
            }
            if (request.targetDisplayId != null) {
                val displayWins = windows.filter { it.displayId == request.targetDisplayId }
                if (displayWins.isEmpty()) {
                    return GuardVerdict.Deny(
                        RULE_WINDOW_UNKNOWN,
                        "No accessibility windows reported on display ${request.targetDisplayId}; refusing display screenshot (fail-closed)",
                    )
                }
                for (w in displayWins) {
                    val rule = classified[w]
                    if (rule != null && isScreenshotBlockingRule(rule, isDisplayCapture = true)) {
                        return GuardVerdict.Deny(rule, "Display screenshot blocked by sensitive screen rule on display ${request.targetDisplayId}")
                    }
                }
            }
            for ((_, rule) in classified) {
                if (rule != null && isScreenshotBlockingRule(rule, isDisplayCapture = true)) {
                    return GuardVerdict.Deny(rule, "Display screenshot blocked by sensitive screen rule")
                }
            }
            return GuardVerdict.Allow
        }

        // For SCREENSHOT_WINDOW: fail-closed when windows list is empty or target window cannot be verified
        if (request.operation == GuardOperation.SCREENSHOT_WINDOW) {
            if (windows.none { !it.synthesized }) {
                return GuardVerdict.Deny(
                    RULE_WINDOW_UNKNOWN,
                    "No accessibility windows reported; refusing window screenshot (fail-closed)",
                )
            }
            val targetWins = selectTargetWindows(request, windows)
            if (targetWins.isEmpty()) {
                for ((_, rule) in classified) {
                    if (rule != null && isScreenshotBlockingRule(rule, isDisplayCapture = true)) {
                        return GuardVerdict.Deny(rule, "Window screenshot blocked by visible sensitive window")
                    }
                }
                return GuardVerdict.Deny(
                    RULE_WINDOW_UNKNOWN,
                    "Target window could not be verified in accessibility windows; refusing window screenshot (fail-closed)",
                )
            }
            for (w in targetWins) {
                val rule = classified[w]
                if (rule != null && isScreenshotBlockingRule(rule, isDisplayCapture = false)) {
                    return GuardVerdict.Deny(rule, "Window screenshot blocked by sensitive screen rule")
                }
            }
            return GuardVerdict.Allow
        }

        // For coordinate-based GESTURE / CLICK: check overlay hit first (prevents AI clicking stop/resume/ball!)
        if (hitsOverlay(request.points, device.overlayBounds)) {
            return GuardVerdict.Deny(RULE_SELF_WINDOW, "Gesture intersects PicoCU safety overlay")
        }

        // For GESTURE with sampled points: resolve top-layer window at each point (scoped to targetDisplayId when present)
        if (request.operation == GuardOperation.GESTURE && request.points.isNotEmpty()) {
            val candidateWins = if (request.targetDisplayId != null) {
                windows.filter { it.displayId == request.targetDisplayId }.ifEmpty { windows }
            } else {
                windows
            }
            val sortedByLayer = candidateWins.sortedByDescending { it.layer }
            for ((x, y) in request.points) {
                val hit = sortedByLayer.firstOrNull { w ->
                    w.bounds.width > 0 && w.bounds.height > 0 &&
                        x >= w.bounds.left && x <= w.bounds.right &&
                        y >= w.bounds.top && y <= w.bounds.bottom
                }
                if (hit != null) {
                    val rule = classified[hit]
                    if (rule != null && isActionBlockingRule(rule)) {
                        return GuardVerdict.Deny(rule, "Gesture path intersects sensitive window")
                    }
                }
            }
            // Also deny if any visible window is hard-sensitive (keyguard/payment/auth prompt)
            for ((_, rule) in classified) {
                if (rule != null && isGlobalHardBlockRule(rule)) {
                    return GuardVerdict.Deny(rule, "Action blocked while sensitive window is visible")
                }
            }
            return GuardVerdict.Allow
        }

        // For CLICK, SET_TEXT, GLOBAL_OTHER, INSTALL, LAUNCH: check target windows + global hard-block rules
        val targetWins = selectTargetWindows(request, windows)
        for (w in targetWins) {
            val rule = classified[w]
            if (rule != null && isActionBlockingRule(rule)) {
                return GuardVerdict.Deny(rule, "Action blocked on sensitive window")
            }
        }
        // If any visible window is a hard-sensitive window (payment, system auth, password, user blocklist)
        // and no specific non-sensitive window was targeted, or it is a global hard block, deny
        for ((_, rule) in classified) {
            if (rule != null && isGlobalHardBlockRule(rule)) {
                return GuardVerdict.Deny(rule, "Action blocked while sensitive window is visible")
            }
            if (targetWins.isEmpty() && rule != null && isActionBlockingRule(rule)) {
                return GuardVerdict.Deny(rule, "Action blocked by sensitive screen guard")
            }
        }

        return GuardVerdict.Allow
    }

    /**
     * Shared fail-closed clipboard guard check across ALL visible windows.
     *
     * Except for PicoCU's own window ([RULE_SELF_WINDOW]), if ANY visible window matches ANY
     * blocking rule (including `user.blocklist`, `window.unknown`, `window.flag_secure`, payment,
     * password, OTP, system auth, keyguard) OR any exception occurs while collecting/classifying
     * windows, returns [GuardVerdict.Deny] (HTTP 403 `SENSITIVE_SCREEN_BLOCKED`).
     */
    fun evaluateClipboardAccess(
        windowsProvider: () -> List<WindowFacts>,
        deviceProvider: () -> DeviceFacts,
    ): GuardVerdict = try {
        evaluateClipboardAccess(windowsProvider(), deviceProvider())
    } catch (_: Throwable) {
        GuardVerdict.Deny(RULE_INTERNAL_ERROR, "Clipboard guard evaluation error (fail-closed)")
    }

    fun evaluateClipboardAccess(
        windows: List<WindowFacts>,
        device: DeviceFacts,
    ): GuardVerdict = try {
        pruneStickyWindows(windows)
        if (device.keyguardLocked) {
            GuardVerdict.Deny(RULE_DEVICE_KEYGUARD, "Device keyguard is locked")
        } else if (windows.isEmpty() || windows.none { !it.synthesized }) {
            // Fail-closed, aligned with screenshot safety path: empty window list,
            // collection degradation, or synthesized-root-only list MUST NEVER authorize clipboard access.
            GuardVerdict.Deny(
                RULE_WINDOW_UNKNOWN,
                "No real accessibility windows reported; refusing clipboard access (fail-closed)",
            )
        } else {
            var denied: GuardVerdict.Deny? = null
            for (w in windows) {
                val pkgLower = w.packageName?.trim()?.lowercase()
                if (pkgLower != null && pkgLower == device.ownPackage.lowercase()) {
                    continue
                }
                val rule = classifyWindow(w, device)
                if (rule == RULE_SELF_WINDOW) continue
                if (rule != null && isClipboardBlockingRule(rule)) {
                    denied = GuardVerdict.Deny(
                        rule,
                        "Clipboard access blocked while sensitive screen is visible ($rule)",
                    )
                    break
                }
                // Check truncated / unknown window BEFORE allowing non-blocking rules (such as
                // RULE_SYSTEM_SETTINGS or RULE_SYSTEM_INSTALLER) to pass through, preventing
                // truncated restricted settings/installer windows from shadowing hidden sensitive fields.
                if (w.truncated || (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && pkgLower.isNullOrEmpty())) {
                    denied = GuardVerdict.Deny(
                        RULE_WINDOW_UNKNOWN,
                        "Clipboard access blocked because window traversal is truncated or package is unknown ($RULE_WINDOW_UNKNOWN)",
                    )
                    break
                }
            }
            denied ?: GuardVerdict.Allow
        }
    } catch (_: Throwable) {
        GuardVerdict.Deny(RULE_INTERNAL_ERROR, "Clipboard guard evaluation error (fail-closed)")
    }

    fun isClipboardBlockingRule(rule: String): Boolean = when (rule) {
        RULE_SELF_WINDOW -> false
        RULE_SYSTEM_INSTALLER,
        RULE_SYSTEM_SETTINGS,
        -> false
        else -> true
    }

    /**
     * Quick summary check for status endpoint: returns the highest-severity sensitive rule currently visible, or null.
     * Never allows a lower-severity window (e.g. settings/installer) to shadow a blocking sensitive window,
     * and fails closed with [RULE_INTERNAL_ERROR] if classification throws.
     */
    fun currentSensitiveRule(windows: List<WindowFacts>, device: DeviceFacts): String? {
        if (device.keyguardLocked) return RULE_DEVICE_KEYGUARD
        var fallbackRule: String? = null
        for (w in windows) {
            val rule = try {
                classifyWindow(w, device)
            } catch (_: Throwable) {
                return RULE_INTERNAL_ERROR
            }
            if (rule == RULE_SELF_WINDOW) continue
            if (rule != null && isClipboardBlockingRule(rule)) {
                return rule
            }
            if (w.truncated || (w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.packageName.isNullOrBlank())) {
                return RULE_WINDOW_UNKNOWN
            }
            if (rule != null && fallbackRule == null) {
                fallbackRule = rule
            }
        }
        return fallbackRule
    }

    private fun selectTargetWindows(request: GuardRequest, windows: List<WindowFacts>): List<WindowFacts> {
        if (request.targetWindowId != null) {
            return windows.filter { it.windowId == request.targetWindowId }
        }
        if (!request.targetPackage.isNullOrBlank()) {
            val pkg = request.targetPackage.trim()
            return windows.filter { it.packageName.equals(pkg, ignoreCase = true) }
        }
        return windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
    }

    private fun pruneStickyWindows(windows: List<WindowFacts>) {
        if (stickyPasswordWindows.isEmpty() && stickySecureWindows.isEmpty()) return
        val liveIds = windows.mapTo(HashSet(windows.size)) { it.windowId }
        stickyPasswordWindows.removeIf { it !in liveIds }
        stickySecureWindows.removeIf { it !in liveIds }
    }

    private fun isScreenshotBlockingRule(rule: String, isDisplayCapture: Boolean): Boolean = when (rule) {
        RULE_DEVICE_KEYGUARD,
        RULE_AUTH_PASSWORD_FIELD,
        RULE_AUTH_OTP_FIELD,
        RULE_AUTH_SYSTEM_PROMPT,
        RULE_PAYMENT_PACKAGE,
        RULE_PAYMENT_WINDOW,
        RULE_USER_BLOCKLIST,
        RULE_WINDOW_UNKNOWN,
        RULE_FLAG_SECURE,
        -> true
        RULE_SELF_WINDOW -> !isDisplayCapture // own indicator/ball overlay does not block display capture
        RULE_SYSTEM_INSTALLER -> false
        RULE_SYSTEM_SETTINGS -> false
        else -> true
    }

    private fun isActionBlockingRule(rule: String): Boolean = when (rule) {
        RULE_SYSTEM_SETTINGS -> nowMs() > userConfig.settingsAutomationUntilMs
        else -> true
    }

    private fun isGlobalHardBlockRule(rule: String): Boolean = when (rule) {
        RULE_DEVICE_KEYGUARD,
        RULE_AUTH_SYSTEM_PROMPT,
        RULE_PAYMENT_PACKAGE,
        RULE_PAYMENT_WINDOW,
        RULE_FLAG_SECURE,
        -> true
        else -> false
    }

    private fun isSystemAuthWindow(pkg: String?, cls: String?, title: String?): Boolean {
        if (pkg != null && pkg in SYSTEM_AUTH_PACKAGES) return true
        if (cls != null && SYSTEM_AUTH_CLASS_KEYWORDS.any { cls.contains(it) }) return true
        val t = title ?: ""
        if (pkg == "com.android.systemui" && SYSTEM_UI_AUTH_TITLE_KEYWORDS.any { t.contains(it) }) return true
        return false
    }

    private fun isPaymentPackage(pkg: String): Boolean {
        if (pkg in BUILTIN_PAYMENT_PACKAGES) return true
        if (BUILTIN_PAYMENT_PREFIXES.any { pkg.startsWith(it) }) return true
        return false
    }

    private fun isPaymentWindow(
        pkg: String?,
        cls: String?,
        title: String?,
        nodes: List<NodeFacts>,
    ): Boolean {
        if (cls != null && PAYMENT_ACTIVITY_KEYWORDS.any { cls.contains(it) }) {
            return true
        }
        // WeChat payment / wallet screens
        if (pkg == "com.tencent.mm" && cls != null &&
            (cls.contains("wallet") || cls.contains("pay") || cls.contains("remittance") || cls.contains("lucky"))
        ) {
            return true
        }

        val combinedTexts = buildList {
            if (!title.isNullOrBlank()) add(title)
            for (n in nodes) {
                n.text?.takeIf { it.isNotBlank() }?.let { add(MatchText.fold(it)) }
                n.contentDescription?.takeIf { it.isNotBlank() }?.let { add(MatchText.fold(it)) }
                n.hint?.takeIf { it.isNotBlank() }?.let { add(MatchText.fold(it)) }
                n.label?.takeIf { it.isNotBlank() && it != n.hint }?.let { add(MatchText.fold(it)) }
            }
        }
        if (combinedTexts.isEmpty()) return false

        val strongKeywords = PAYMENT_STRONG_KEYWORDS + userConfig.extraStrongKeywords.map { MatchText.fold(it) }
        for (txt in combinedTexts) {
            if (strongKeywords.any { kw -> kw.isNotEmpty() && txt.contains(kw) }) {
                return true
            }
        }

        // Require at least 2 distinct weak keywords so a single mention (e.g. news article with "付款") never false-positives
        val matchedWeak = HashSet<String>()
        for (txt in combinedTexts) {
            for (kw in PAYMENT_WEAK_KEYWORDS) {
                if (txt.contains(kw)) {
                    matchedWeak.add(kw)
                    if (matchedWeak.size >= 2) return true
                }
            }
        }
        return false
    }

    private fun isInstallerOrPermissionPackage(pkg: String, cls: String?): Boolean {
        if (InstallGuard.isKnownInstallerPackage(pkg)) return true
        if (pkg in PERMISSION_CONTROLLER_PACKAGES) return true
        if (cls != null && cls.contains("grantpermissions")) return true
        return false
    }

    private fun isRestrictedSettingsWindow(
        pkg: String,
        cls: String?,
        title: String?,
        nodes: List<NodeFacts>,
    ): Boolean {
        if (pkg !in SETTINGS_PACKAGES) return false
        val hay = buildString {
            if (cls != null) append(cls).append(' ')
            if (title != null) append(title).append(' ')
            for (n in nodes.take(40)) {
                n.text?.let { append(MatchText.fold(it)).append(' ') }
            }
        }
        if (hay.isBlank()) return true // unknown settings page -> conservative protect
        return RESTRICTED_SETTINGS_KEYWORDS.any { hay.contains(it) }
    }

    companion object {
        const val PREFS_NAME = "picocu_sensitive_guard"
        const val KEY_USER_CONFIG = "guard_user_config_json"
        const val REDACTED_PLACEHOLDER = "[REDACTED]"

        private val configJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        private fun decodeConfig(raw: String?): GuardUserConfig? {
            if (raw.isNullOrBlank()) return null
            return runCatching { configJson.decodeFromString<GuardUserConfig>(raw) }.getOrNull()
        }

        private fun loadInitialConfig(
            store: SafetyPrefsStore?,
            fallback: GuardUserConfig,
        ): GuardUserConfig {
            if (store == null) return fallback
            return decodeConfig(store.getString(KEY_USER_CONFIG)) ?: fallback
        }

        fun fromContext(context: Context): SensitiveScreenGuard {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return SensitiveScreenGuard(store = SharedPreferencesSafetyStore(prefs))
        }

        const val RULE_DEVICE_KEYGUARD = "device.keyguard"
        const val RULE_AUTH_PASSWORD_FIELD = "auth.password_field"
        const val RULE_AUTH_OTP_FIELD = "auth.otp_field"
        const val RULE_AUTH_SYSTEM_PROMPT = "auth.system_prompt"
        const val RULE_PAYMENT_PACKAGE = "payment.package"
        const val RULE_PAYMENT_WINDOW = "payment.window"
        const val RULE_SYSTEM_INSTALLER = "system.installer"
        const val RULE_SYSTEM_SETTINGS = "system.settings"
        const val RULE_SELF_WINDOW = "self.window"
        const val RULE_USER_BLOCKLIST = "user.blocklist"
        const val RULE_WINDOW_UNKNOWN = "window.unknown"
        const val RULE_FLAG_SECURE = "window.flag_secure"
        const val RULE_INTERNAL_ERROR = "guard.internal_error"

        /** Verdict for any window absent from the current verdict map (e.g. it appeared mid-dump). */
        val UNVERIFIED_WINDOW: GuardVerdict =
            GuardVerdict.Deny(RULE_WINDOW_UNKNOWN, "Window was not evaluated by the guard; hidden (fail-closed)")

        fun hitsOverlay(points: List<Pair<Float, Float>>, overlayBounds: List<BoundsDto>): Boolean =
            points.any { (x, y) ->
                overlayBounds.any { x >= it.left && x <= it.right && y >= it.top && y <= it.bottom }
            }

        private val SYSTEM_AUTH_PACKAGES = setOf(
            "com.android.keychain",
            "com.android.credentialmanager",
            "com.google.android.gms.auth",
            "com.pico.account",
            "com.picoxr.account",
            "com.bytedance.pico.account",
        )

        private val SYSTEM_AUTH_CLASS_KEYWORDS = setOf(
            "biometricprompt",
            "confirmdevicecredential",
            "chooselockpassword",
            "chooselockpattern",
            "chooselockpin",
            "keyguard",
            "credentialprompt",
            "authdialog",
        )

        private val SYSTEM_UI_AUTH_TITLE_KEYWORDS = setOf(
            "biometric",
            "fingerprint",
            "password",
            "pin",
            "解锁",
            "密码",
            "验证身份",
            "指纹",
            "锁屏",
        )

        private val BUILTIN_PAYMENT_PACKAGES = setOf(
            "com.eg.android.alipaygphone",
            "com.unionpay",
            "com.icbc",
            "com.chinamworld.main",
            "com.chinamworld.bocmbci",
            "com.abchina.ebank",
            "com.cmbchina",
            "cmb.pb",
            "com.bankcomm.bankcomm",
            "com.pingan.paces.ccms",
            "com.paypal.android.p2pmobile",
            "com.google.android.apps.walletnfcrel",
            "com.pico.payment",
            "com.picoxr.payment",
            "com.bytedance.pico.payment",
            "com.bytedance.pay",
            "com.huawei.wallet",
            "com.mipay.wallet",
        )

        private val BUILTIN_PAYMENT_PREFIXES = setOf(
            "com.alipay.",
            "com.unionpay.",
            "com.icbc.",
            "com.cmbchina.",
            "com.picoxr.pay",
            "com.pico.pay",
        )

        private val PAYMENT_ACTIVITY_KEYWORDS = setOf(
            "cashier",
            "payactivity",
            "paymentactivity",
            "checkoutactivity",
            "walletpay",
            "alipaypay",
            "wxpay",
            "bankcard",
            "bindcard",
        )

        private val PAYMENT_STRONG_KEYWORDS = setOf(
            "支付密码",
            "确认付款",
            "立即付款",
            "银行卡密码",
            "交易密码",
            "收银台",
            "cvv",
            "cvc",
            "card security code",
            "pay password",
            "payment password",
            "enter pin",
        )

        private val PAYMENT_WEAK_KEYWORDS = setOf(
            "付款",
            "银行卡",
            "转账",
            "余额",
            "checkout",
            "card number",
            "卡号",
            "安全码",
            "授权扣款",
            "免密支付",
        )

        private val OTP_KEYWORDS = setOf(
            "otp",
            "verification code",
            "verify_code",
            "verifycode",
            "sms_code",
            "smscode",
            "pin_code",
            "auth_code",
            "验证码",
            "动态码",
            "校验码",
            "短信码",
        )

        private val PERMISSION_CONTROLLER_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
        )

        private val SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.picoxr.settings",
            "com.pico.settings",
        )

        private val RESTRICTED_SETTINGS_KEYWORDS = setOf(
            "accessibility",
            "无障碍",
            "unknown sources",
            "安装未知应用",
            "未知来源",
            "developer options",
            "开发者选项",
            "usb debugging",
            "usb 调试",
            "device admin",
            "设备管理器",
        )

        /**
         * Detects both hidden password fields (`isPassword`) AND visible-password input types
         * (`TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`, `TYPE_TEXT_VARIATION_PASSWORD`,
         * `TYPE_TEXT_VARIATION_WEB_PASSWORD`, `TYPE_NUMBER_VARIATION_PASSWORD`).
         */
        fun isPasswordNode(node: NodeFacts): Boolean {
            if (node.isPassword) return true
            return isPasswordInputType(node.inputType)
        }

        fun isPasswordInputType(inputType: Int): Boolean {
            if (inputType == 0) return false
            val cls = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            return when (cls) {
                InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
        }

        fun isOtpNode(node: NodeFacts): Boolean {
            if (!node.editable) return false
            val hay = buildString {
                node.viewId?.let { append(MatchText.fold(it)).append(' ') }
                node.label?.let { append(MatchText.fold(it)).append(' ') }
                node.hint?.let { append(MatchText.fold(it)).append(' ') }
                node.contentDescription?.let { append(MatchText.fold(it)).append(' ') }
            }
            if (hay.isBlank()) return false
            return OTP_KEYWORDS.any { hay.contains(it) }
        }

        fun matchesUserBlocklist(pkgLower: String, blockedPackages: Set<String>): Boolean {
            for (raw in blockedPackages) {
                val pattern = raw.trim().lowercase()
                if (pattern.isEmpty()) continue
                if (pattern.endsWith(".*")) {
                    val prefix = pattern.removeSuffix("*")
                    if (pkgLower.startsWith(prefix)) return true
                } else if (pkgLower == pattern) {
                    return true
                }
            }
            return false
        }

        /**
         * Samples a gesture segment every [stepPx] pixels (default ~24dp/48px) so paths
         * crossing a sensitive window mid-swipe are reliably caught.
         */
        fun sampleLinePoints(
            x1: Float,
            y1: Float,
            x2: Float,
            y2: Float,
            stepPx: Float = 48f,
        ): List<Pair<Float, Float>> {
            val dx = x2 - x1
            val dy = y2 - y1
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            val step = stepPx.coerceAtLeast(8f)
            val steps = kotlin.math.ceil((dist / step).toDouble()).toInt().coerceIn(1, 64)
            val out = ArrayList<Pair<Float, Float>>(steps + 1)
            for (i in 0..steps) {
                val t = i.toFloat() / steps.toFloat()
                out.add((x1 + dx * t) to (y1 + dy * t))
            }
            return out
        }
    }
}

/**
 * Pure-Kotlin sanitizer for exported UI trees and accessibility events.
 * Ensures password/OTP text never leaves the device, sensitive windows are reduced to
 * placeholders, and PicoCU's own overlay/activity windows are stripped from external views.
 */
object TreeSanitizer {
    fun sanitizeTree(
        tree: TreeSnapshotResponse,
        verdicts: Map<Int, GuardVerdict>,
    ): TreeSnapshotResponse {
        val sanitizedWindows = ArrayList<WindowTreeDto>(tree.windows.size)
        var total = 0
        for (wt in tree.windows) {
            val v = verdicts[wt.window.id] ?: SensitiveScreenGuard.UNVERIFIED_WINDOW
            when (v) {
                is GuardVerdict.Deny -> {
                    if (v.ruleId == SensitiveScreenGuard.RULE_SELF_WINDOW) {
                        // Strip PicoCU's own windows completely
                        continue
                    }
                    // Sensitive window -> placeholder only, zero child nodes
                    sanitizedWindows.add(
                        WindowTreeDto(
                            window = wt.window.copy(title = SensitiveScreenGuard.REDACTED_PLACEHOLDER),
                            nodeCount = 0,
                            root = null,
                        ),
                    )
                }
                is GuardVerdict.Mask -> {
                    val sanitizedRoot = wt.root?.let { sanitizeNodeTree(it, maskAllEditable = true) }
                    sanitizedWindows.add(wt.copy(root = sanitizedRoot))
                    total += wt.nodeCount
                }
                GuardVerdict.Allow -> {
                    val sanitizedRoot = wt.root?.let { sanitizeNodeTree(it, maskAllEditable = false) }
                    sanitizedWindows.add(wt.copy(root = sanitizedRoot))
                    total += wt.nodeCount
                }
            }
        }
        return tree.copy(
            totalNodes = total,
            windows = sanitizedWindows,
        )
    }

    private fun sanitizeNodeTree(node: UiNodeDto, maskAllEditable: Boolean): UiNodeDto {
        val isSensitiveNode = node.password ||
            (maskAllEditable && node.editable) ||
            (node.editable && SensitiveScreenGuard.isOtpNode(
                NodeFacts(
                    bounds = node.bounds,
                    isPassword = node.password,
                    editable = node.editable,
                    viewId = node.viewId,
                    hint = node.hint,
                    contentDescription = node.contentDescription,
                ),
            ))
        val newChildren = node.children.map { sanitizeNodeTree(it, maskAllEditable) }
        return if (isSensitiveNode) {
            node.copy(
                text = SensitiveScreenGuard.REDACTED_PLACEHOLDER,
                contentDescription = if (node.contentDescription != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null,
                hint = if (node.hint != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null,
                stateDescription = if (node.stateDescription != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null,
                children = newChildren,
            )
        } else {
            node.copy(children = newChildren)
        }
    }

    fun sanitizeEvent(event: EventDto, verdict: GuardVerdict, isPasswordEvent: Boolean = false): EventDto {
        if (isPasswordEvent || verdict is GuardVerdict.Deny || verdict is GuardVerdict.Mask) {
            return event.copy(
                text = if (event.text != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null,
            )
        }
        return event
    }

    /**
     * Sanitizes window metadata list for `/v1/windows`:
     * - Strips PicoCU's own windows
     * - Redacts `title` on any window classified as Deny or Mask
     */
    fun sanitizeWindows(
        windows: List<WindowSnapshot>,
        verdicts: Map<Int, GuardVerdict>,
        ownPackage: String = DeviceFacts.DEFAULT_OWN_PACKAGE,
    ): List<WindowSnapshot> {
        val out = ArrayList<WindowSnapshot>(windows.size)
        for (w in windows) {
            if (w.packageName.equals(ownPackage, ignoreCase = true)) continue
            val v = verdicts[w.id] ?: SensitiveScreenGuard.UNVERIFIED_WINDOW
            if (v is GuardVerdict.Deny && v.ruleId == SensitiveScreenGuard.RULE_SELF_WINDOW) continue
            val redactedTitle = if (v is GuardVerdict.Deny || v is GuardVerdict.Mask) {
                if (w.title != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null
            } else {
                w.title
            }
            out.add(if (redactedTitle != w.title) w.copy(title = redactedTitle) else w)
        }
        return out
    }

    /**
     * Sanitizes `health.activeWindow` so sensitive window titles (or locked screen windows)
     * never leak via `/v1/health`.
     */
    fun sanitizeActiveWindow(
        active: WindowSnapshot?,
        verdicts: Map<Int, GuardVerdict>,
        device: DeviceFacts,
    ): WindowSnapshot? {
        if (active == null) return null
        if (active.packageName.equals(device.ownPackage, ignoreCase = true)) return null
        if (device.keyguardLocked) {
            return active.copy(
                title = if (active.title != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null,
                packageName = if (active.packageName != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null,
            )
        }
        val v = verdicts[active.id] ?: SensitiveScreenGuard.UNVERIFIED_WINDOW
        if (v is GuardVerdict.Deny && v.ruleId == SensitiveScreenGuard.RULE_SELF_WINDOW) return null
        if (v is GuardVerdict.Deny || v is GuardVerdict.Mask) {
            return active.copy(
                title = if (active.title != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else null,
            )
        }
        return active
    }

    /**
     * Re-sanitizes buffered accessibility events on read against live guard state
     * (catching user blocklist additions, sticky password windows, and live sensitive windows).
     */
    fun sanitizeEventsForRead(
        events: List<EventDto>,
        guard: SensitiveScreenGuard,
        liveVerdicts: Map<Int, GuardVerdict>,
        device: DeviceFacts,
    ): List<EventDto> {
        val out = ArrayList<EventDto>(events.size)
        for (ev in events) {
            if (ev.packageName.equals(device.ownPackage, ignoreCase = true)) {
                continue
            }
            val liveVerdict = liveVerdicts[ev.windowId]
            val syntheticFacts = WindowFacts(
                windowId = ev.windowId,
                packageName = ev.packageName,
                className = ev.className,
                nodes = if (!ev.text.isNullOrBlank()) {
                    listOf(NodeFacts(bounds = BoundsDto(0, 0, 0, 0), text = ev.text))
                } else {
                    emptyList()
                },
            )
            val rule = runCatching { guard.classifyWindow(syntheticFacts, device) }.getOrNull()
            val verdict = when {
                device.keyguardLocked -> GuardVerdict.Deny(SensitiveScreenGuard.RULE_DEVICE_KEYGUARD, "Device locked")
                liveVerdict is GuardVerdict.Deny || liveVerdict is GuardVerdict.Mask -> liveVerdict
                rule != null -> GuardVerdict.Deny(rule, "Sensitive event redacted")
                else -> GuardVerdict.Allow
            }
            out.add(sanitizeEvent(ev, verdict))
        }
        return out
    }
}

/**
 * Collects live Android Accessibility windows & node facts for [SensitiveScreenGuard].
 */
object WindowFactsCollector {
    const val MAX_NODES_PER_WINDOW = 4000
    const val MAX_DEPTH = 50

    fun collectDeviceFacts(
        context: Context,
        overlayBounds: List<BoundsDto> = emptyList(),
    ): DeviceFacts {
        val km = runCatching { context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager }.getOrNull()
        val locked = runCatching { km?.isKeyguardLocked == true }.getOrDefault(false)
        return DeviceFacts(
            keyguardLocked = locked,
            ownPackage = context.packageName ?: DeviceFacts.DEFAULT_OWN_PACKAGE,
            overlayBounds = overlayBounds,
        )
    }

    /**
     * Enumerates accessibility windows across ALL displays via `windowsOnAllDisplays` (API 30+),
     * falling back to `service.windows` when unavailable.
     */
    fun collectAllRawWindows(service: AccessibilityService): List<Pair<Int, AccessibilityWindowInfo>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val byDisplay = runCatching { service.windowsOnAllDisplays }.getOrNull()
            if (byDisplay != null && byDisplay.size() > 0) {
                val out = ArrayList<Pair<Int, AccessibilityWindowInfo>>()
                val seenIds = HashSet<Int>()
                for (i in 0 until byDisplay.size()) {
                    val dispId = byDisplay.keyAt(i)
                    val list = byDisplay.valueAt(i) ?: continue
                    for (w in list) {
                        if (seenIds.add(w.id)) {
                            out.add(dispId to w)
                        }
                    }
                }
                if (out.isNotEmpty()) return out
            }
        }
        val defaultWins = runCatching { service.windows }.getOrNull().orEmpty()
        return defaultWins.map { w ->
            val dispId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) w.displayId else 0
            dispId to w
        }
    }

    fun collectWindows(
        service: AccessibilityService,
        latestClassByWindow: Map<Int, String> = emptyMap(),
    ): List<WindowFacts> {
        val rawWindows = collectAllRawWindows(service)
        if (rawWindows.isNotEmpty()) {
            return rawWindows.map { (dispId, w) -> extractWindowFacts(w, dispId, latestClassByWindow[w.id]) }
        }
        val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull() ?: return emptyList()
        val rect = Rect()
        activeRoot.getBoundsInScreen(rect)
        val nodes = ArrayList<NodeFacts>(32)
        val truncated = collectNodes(activeRoot, nodes)
        return listOf(
            WindowFacts(
                windowId = activeRoot.windowId,
                displayId = 0,
                layer = 0,
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                packageName = activeRoot.packageName?.toString(),
                className = latestClassByWindow[activeRoot.windowId] ?: activeRoot.className?.toString(),
                title = null,
                bounds = BoundsDto(rect.left, rect.top, rect.right, rect.bottom),
                nodes = nodes,
                truncated = truncated,
                synthesized = true,
            ),
        )
    }

    fun extractNodeFacts(node: AccessibilityNodeInfo): NodeFacts {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        return NodeFacts(
            bounds = BoundsDto(rect.left, rect.top, rect.right, rect.bottom),
            isPassword = node.isPassword,
            inputType = node.inputType,
            editable = node.isEditable,
            viewId = node.viewIdResourceName,
            label = node.hintText?.toString(),
            text = node.text?.toString(),
            contentDescription = node.contentDescription?.toString(),
            hint = node.hintText?.toString(),
        )
    }

    private fun extractWindowFacts(w: AccessibilityWindowInfo, displayId: Int, lastClass: String?): WindowFacts {
        val rect = Rect()
        w.getBoundsInScreen(rect)
        val root = runCatching { w.root }.getOrNull()
        val nodes = ArrayList<NodeFacts>(32)
        val truncated = if (root != null) collectNodes(root, nodes) else false
        return WindowFacts(
            windowId = w.id,
            displayId = displayId,
            layer = w.layer,
            type = w.type,
            packageName = root?.packageName?.toString(),
            className = lastClass ?: root?.className?.toString(),
            title = w.title?.toString(),
            bounds = BoundsDto(rect.left, rect.top, rect.right, rect.bottom),
            nodes = nodes,
            truncated = truncated,
        )
    }

    private fun collectNodes(root: AccessibilityNodeInfo, out: MutableList<NodeFacts>): Boolean {
        var truncated = false
        var visited = 1
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            // Match tree traversal: a visible password field can sit below a hidden spatial container.
            if (depth == 0 || node.isVisibleToUser) {
                out.add(extractNodeFacts(node))
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (depth >= MAX_DEPTH || visited >= MAX_NODES_PER_WINDOW) {
                    truncated = true
                    break
                }
                visited++
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                walk(child, depth + 1)
            }
        }
        walk(root, 0)
        return truncated
    }
}
