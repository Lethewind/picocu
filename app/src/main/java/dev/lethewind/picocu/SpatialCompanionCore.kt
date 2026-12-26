package dev.lethewind.picocu

import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import dev.lethewind.picocu.copilot.CopilotPreset
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.SendPreview
import kotlinx.coroutines.CompletableDeferred
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-Kotlin platform detector distinguishing PICO OS 6.x spatial window environments
 * (where TYPE_ACCESSIBILITY_OVERLAY is routed to SurfaceFlinger Offscreen Hierarchy)
 * from standard Android / emulator environments.
 */
object SpatialPlatformDetector {

    data class PlatformSignals(
        val manufacturer: String? = null,
        val brand: String? = null,
        val model: String? = null,
        val device: String? = null,
        val board: String? = null,
        val sdkInt: Int = 0,
        val spatialBuildPlatform: Boolean = false,
        val hasSpatialContainerManager: Boolean = false,
    )

    fun isPicoSpatialOs(signals: PlatformSignals): Boolean {
        if (signals.spatialBuildPlatform || signals.hasSpatialContainerManager) {
            return true
        }
        val mfg = signals.manufacturer?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val brand = signals.brand?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val isPicoVendor = mfg == "pico" || brand == "pico" || mfg.contains("picoxr") || brand.contains("picoxr")
        return isPicoVendor
    }

    fun isPicoSpatialOs(): Boolean = isPicoSpatialOs(collectRuntimeSignals())

    fun resolveOverlayMode(signals: PlatformSignals): String =
        if (isPicoSpatialOs(signals)) {
            SafetyOverlayController.MODE_SPATIAL_COMPANION
        } else {
            SafetyOverlayController.MODE_ACCESSIBILITY_OVERLAY
        }

    fun collectRuntimeSignals(): PlatformSignals {
        val spatialBuild = runCatching {
            val clazz = Class.forName("com.pico.spatial.foundation.platform.SpatialBuild")
            val method = clazz.getMethod("isSpatialPlatform")
            (method.invoke(null) as? Boolean) == true
        }.getOrDefault(false)

        val hasContainerMgr = runCatching {
            Class.forName("com.spatial.app.SpatialContainerManager")
            true
        }.getOrDefault(false)

        return PlatformSignals(
            manufacturer = runCatching { Build.MANUFACTURER }.getOrNull(),
            brand = runCatching { Build.BRAND }.getOrNull(),
            model = runCatching { Build.MODEL }.getOrNull(),
            device = runCatching { Build.DEVICE }.getOrNull(),
            board = runCatching { Build.BOARD }.getOrNull(),
            sdkInt = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0),
            spatialBuildPlatform = spatialBuild,
            hasSpatialContainerManager = hasContainerMgr,
        )
    }
}

/**
 * Pure-Kotlin target window selector designed for PICO OS 6.4 spatial multi-window sessions.
 *
 * When PicoCU's own spatial companion window (dev.lethewind.picocu) currently holds input focus
 * because the wearer tapped "看眼前窗口" or "提取代码链接", this selector automatically skips
 * PicoCU's own windows and PICO system shells (SystemUI Dock, SpaceLauncher, IME) to lock onto
 * the side-by-side / most recently active third-party application window (e.g. dev.lethewind.bilispace).
 */
object TargetWindowSelector {

    val SYSTEM_SHELL_PACKAGES: Set<String> = setOf(
        "com.picoxr.systemui",
        "com.picoxr.launcher",
        "com.bytedance.pico.inputmethod",
        "com.picoxr.picokeyboard",
        "com.android.systemui",
    )

    fun isOwnPackage(pkg: String?, ownPackage: String = DeviceFacts.DEFAULT_OWN_PACKAGE): Boolean =
        !pkg.isNullOrBlank() && pkg.equals(ownPackage, ignoreCase = true)

    fun isSystemShellPackage(pkg: String?): Boolean {
        val clean = pkg?.trim()?.lowercase(Locale.ROOT) ?: return false
        return clean in SYSTEM_SHELL_PACKAGES
    }

    /**
     * Returns true when [pkg] represents a real third-party / user application window
     * suitable for remembering as the wearer's active companion target.
     */
    fun isTrackableThirdPartyPackage(
        pkg: String?,
        ownPackage: String = DeviceFacts.DEFAULT_OWN_PACKAGE,
    ): Boolean {
        val clean = pkg?.trim()
        if (clean.isNullOrEmpty()) return false
        if (isOwnPackage(clean, ownPackage)) return false
        if (isSystemShellPackage(clean)) return false
        return true
    }

    fun selectTargetWindow(
        windows: List<WindowSnapshot>,
        windowId: Int? = null,
        pkg: String? = null,
        ownPackage: String = DeviceFacts.DEFAULT_OWN_PACKAGE,
        recentTargetWindowId: Int? = null,
        recentTargetPackage: String? = null,
        excludeOwnWindow: Boolean = false,
    ): WindowSnapshot? {
        if (windows.isEmpty()) return null

        // Explicit windowId lookup
        if (windowId != null) {
            val match = windows.firstOrNull { it.id == windowId }
            if (excludeOwnWindow && match != null && isOwnPackage(match.packageName, ownPackage)) {
                return null
            }
            return match
        }

        // Explicit package lookup
        if (!pkg.isNullOrBlank()) {
            if (excludeOwnWindow && isOwnPackage(pkg, ownPackage)) {
                return null
            }
            return windows.firstOrNull { it.packageName == pkg && it.hasRoot }
                ?: windows.firstOrNull { it.packageName == pkg }
        }

        val candidates = if (excludeOwnWindow) {
            windows.filterNot { isOwnPackage(it.packageName, ownPackage) }
        } else {
            windows
        }
        if (candidates.isEmpty()) return null

        fun isAppWindowWithRoot(w: WindowSnapshot): Boolean =
            w.type == AccessibilityWindowInfo.TYPE_APPLICATION && w.hasRoot

        fun isThirdPartyApp(w: WindowSnapshot): Boolean =
            isAppWindowWithRoot(w) && isTrackableThirdPartyPackage(w.packageName, ownPackage)

        // 1. Active third-party application window (ideal when overlay is non-focusable)
        candidates.firstOrNull { it.active && isThirdPartyApp(it) }?.let { return it }

        // 2. Focused third-party application window
        candidates.firstOrNull { it.focused && isThirdPartyApp(it) }?.let { return it }

        // 3. Most recently active/interacted third-party window (crucial when companion window holds focus!)
        if (recentTargetWindowId != null) {
            candidates.firstOrNull { it.id == recentTargetWindowId && isThirdPartyApp(it) }?.let { return it }
        }
        if (!recentTargetPackage.isNullOrBlank() && isTrackableThirdPartyPackage(recentTargetPackage, ownPackage)) {
            candidates.filter { it.packageName == recentTargetPackage && isAppWindowWithRoot(it) }
                .maxWithOrNull(compareBy<WindowSnapshot> { it.layer }.thenBy { it.bounds.width.toLong() * it.bounds.height.toLong() })
                ?.let { return it }
        }

        // 4. Any side-by-side visible third-party application window (prefer higher layer & larger surface area)
        candidates.filter { isThirdPartyApp(it) }
            .maxWithOrNull(compareBy<WindowSnapshot> { it.layer }.thenBy { it.bounds.width.toLong() * it.bounds.height.toLong() })
            ?.let { return it }

        // 5. Fallback to non-own application windows (e.g. launcher when no third-party app is open,
        // still skipping tiny SystemUI caption bars / overlays)
        candidates.firstOrNull {
            isAppWindowWithRoot(it) && !isOwnPackage(it.packageName, ownPackage) &&
                it.packageName != "com.picoxr.systemui"
        }?.let { return it }

        candidates.firstOrNull {
            isAppWindowWithRoot(it) && !isOwnPackage(it.packageName, ownPackage)
        }?.let { return it }

        if (excludeOwnWindow) {
            return null
        }

        // Legacy fallback for generic /v1/windows callers when only own window exists
        return candidates.firstOrNull {
            it.hasRoot && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
        } ?: candidates.firstOrNull()
    }
}

/**
 * Persisted toggle for MainActivity's optional FLAG_SECURE setting.
 * Defaults to false so headset wearers can cast/record the Spatial Glass Console UI
 * (secrets are already zero-echo and cleared immediately on save).
 * Remote self.window guards and sensitive preview card FLAG_SECURE remain enforced unconditionally.
 */
class ConsoleSecurityPreferences(
    private val store: SafetyPrefsStore,
) {
    fun isConsoleFlagSecureEnabled(): Boolean =
        store.getString(KEY_CONSOLE_FLAG_SECURE)?.equals("true", ignoreCase = true) == true

    fun setConsoleFlagSecureEnabled(enabled: Boolean): Boolean {
        store.putString(KEY_CONSOLE_FLAG_SECURE, if (enabled) "true" else "false")
        return enabled
    }

    companion object {
        const val PREFS_NAME = "picocu_console_security"
        const val KEY_CONSOLE_FLAG_SECURE = "console_flag_secure_enabled"
        const val DEFAULT_CONSOLE_FLAG_SECURE = false

        fun fromContext(context: Context): ConsoleSecurityPreferences =
            ConsoleSecurityPreferences(
                SharedPreferencesSafetyStore(
                    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
                ),
            )
    }
}

enum class CompanionPanelMode {
    IDLE,
    PREVIEW_CONFIRM,
    STREAMING_RESULT,
    EXTRACT_ITEMS,
    PRESETS,
}

data class CompanionUiState(
    val panelMode: CompanionPanelMode = CompanionPanelMode.IDLE,
    val expanded: Boolean = false,
    val targetWindowId: Int? = null,
    val targetPackage: String? = null,
    val targetTitle: String? = null,
    val targetBlocked: Boolean = false,
    val title: String = "PicoCU 随行助手",
    val statusText: String = "就绪 · 点选快捷操作即可分析旁边窗口",
    val bodyText: String = "",
    val showOpenConsole: Boolean = false,
    val preview: SendPreview? = null,
    val extractedItems: List<ExtractedItem> = emptyList(),
    val extractFeedback: String? = null,
    val presets: List<CopilotPreset> = emptyList(),
    val closeRequested: Boolean = false,
)

/**
 * Enforces FLAG_SECURE on sensitive preview cards inside [CopilotCompanionActivity]
 * regardless of whether the user disabled global console FLAG_SECURE for screen recording.
 */
object CompanionSecureFlagPolicy {
    fun shouldApplyFlagSecure(state: CompanionUiState, consoleFlagSecureEnabled: Boolean): Boolean =
        consoleFlagSecureEnabled || state.panelMode == CompanionPanelMode.PREVIEW_CONFIRM
}

/**
 * Pure-Kotlin reactive state store connecting [SafetyOverlayController] / [PicoAccessibilityService]
 * with the PICO OS 6.4 compact spatial window [CopilotCompanionActivity].
 */
class CopilotCompanionStore {

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(CompanionUiState) -> Unit>()
    private val pendingPreview = AtomicReference<CompletableDeferred<PreviewConfirmation>?>(null)

    @Volatile
    private var state: CompanionUiState = CompanionUiState()

    @Volatile
    var companionAttached: Boolean = false
        private set

    @Volatile
    private var onOpenConsoleHandler: (() -> Unit)? = null

    @Volatile
    private var onEmergencyStopHandler: (() -> Unit)? = null

    @Volatile
    private var onClosePanelHandler: (() -> Unit)? = null

    @Volatile
    private var onSelectExtractItemHandler: ((ExtractedItem) -> String)? = null

    @Volatile
    private var onSelectPresetHandler: ((CopilotPreset) -> Unit)? = null

    fun snapshot(): CompanionUiState = state

    fun addListener(listener: (CompanionUiState) -> Unit) {
        listeners.addIfAbsent(listener)
        listener(state)
    }

    fun removeListener(listener: (CompanionUiState) -> Unit) {
        listeners.remove(listener)
    }

    fun markCompanionAttached(attached: Boolean) {
        companionAttached = attached
        if (!attached) {
            cancelPendingPreview()
        }
    }

    fun updateTargetInfo(windowId: Int?, packageName: String?, title: String?, blocked: Boolean) {
        updateState { cur ->
            if (
                cur.targetWindowId == windowId &&
                cur.targetPackage == packageName &&
                cur.targetTitle == title &&
                cur.targetBlocked == blocked
            ) {
                cur
            } else {
                cur.copy(
                    targetWindowId = windowId,
                    targetPackage = packageName,
                    targetTitle = title,
                    targetBlocked = blocked,
                )
            }
        }
    }

    fun setExpanded(expanded: Boolean) {
        updateState { it.copy(expanded = expanded) }
    }

    fun toggleExpanded(): Boolean {
        var next = false
        updateState { cur ->
            next = !cur.expanded
            cur.copy(expanded = next)
        }
        return next
    }

    fun clearCloseRequest() {
        updateState { if (it.closeRequested) it.copy(closeRequested = false) else it }
    }

    fun requestClose() {
        cancelPendingPreview()
        updateState {
            it.copy(
                panelMode = CompanionPanelMode.IDLE,
                preview = null,
                closeRequested = true,
            )
        }
    }

    fun resetToIdle() {
        cancelPendingPreview()
        onClosePanelHandler = null
        onSelectExtractItemHandler = null
        onSelectPresetHandler = null
        updateState {
            it.copy(
                panelMode = CompanionPanelMode.IDLE,
                title = "PicoCU 随行助手",
                statusText = "就绪 · 点选快捷操作即可分析旁边窗口",
                bodyText = "",
                showOpenConsole = false,
                preview = null,
                extractedItems = emptyList(),
                extractFeedback = null,
                presets = emptyList(),
            )
        }
    }

    fun beginPreviewConfirmation(preview: SendPreview): CompletableDeferred<PreviewConfirmation> {
        val deferred = CompletableDeferred<PreviewConfirmation>()
        pendingPreview.getAndSet(deferred)?.complete(PreviewConfirmation.Cancelled)
        updateState {
            it.copy(
                panelMode = CompanionPanelMode.PREVIEW_CONFIRM,
                expanded = true,
                title = "发送前隐私预览确认",
                statusText = "目标后端：${preview.backendDisplayName}",
                preview = preview,
                closeRequested = false,
            )
        }
        return deferred
    }

    fun submitPreviewDecision(decision: PreviewConfirmation) {
        pendingPreview.getAndSet(null)?.complete(decision)
        updateState {
            if (it.panelMode == CompanionPanelMode.PREVIEW_CONFIRM) {
                it.copy(
                    panelMode = CompanionPanelMode.IDLE,
                    preview = null,
                    statusText = if (decision is PreviewConfirmation.Approved) "已确认发送，等待响应…" else "已取消发送",
                )
            } else {
                it
            }
        }
    }

    fun cancelPendingPreview() {
        pendingPreview.getAndSet(null)?.complete(PreviewConfirmation.Cancelled)
    }

    fun showResult(
        title: String,
        status: String,
        body: String,
        showOpenConsole: Boolean = false,
        onOpenConsole: (() -> Unit)? = null,
        onEmergencyStop: (() -> Unit)? = null,
        onClose: (() -> Unit)? = null,
    ) {
        cancelPendingPreview()
        onOpenConsoleHandler = onOpenConsole
        onEmergencyStopHandler = onEmergencyStop
        onClosePanelHandler = onClose
        updateState {
            it.copy(
                panelMode = CompanionPanelMode.STREAMING_RESULT,
                expanded = true,
                title = title,
                statusText = status,
                bodyText = body,
                showOpenConsole = showOpenConsole,
                preview = null,
                closeRequested = false,
            )
        }
    }

    fun updateResult(status: String, body: String, showOpenConsole: Boolean? = null) {
        updateState { cur ->
            cur.copy(
                panelMode = CompanionPanelMode.STREAMING_RESULT,
                expanded = true,
                statusText = status,
                bodyText = body,
                showOpenConsole = showOpenConsole ?: cur.showOpenConsole,
            )
        }
    }

    fun showExtract(
        items: List<ExtractedItem>,
        onSelectItem: (ExtractedItem) -> String,
        onClose: (() -> Unit)? = null,
    ) {
        cancelPendingPreview()
        onSelectExtractItemHandler = onSelectItem
        onClosePanelHandler = onClose
        val summary = if (items.isEmpty()) {
            "当前脱敏窗口树中未检测到 HTTP/HTTPS 链接、代码或报错堆栈。"
        } else {
            "共提取 ${items.size} 条候选内容，点击条目推向已鉴权电脑剪贴板："
        }
        updateState {
            it.copy(
                panelMode = CompanionPanelMode.EXTRACT_ITEMS,
                expanded = true,
                title = "提取代码 / 链接",
                statusText = summary,
                extractedItems = items,
                extractFeedback = summary,
                preview = null,
                closeRequested = false,
            )
        }
    }

    fun selectExtractItem(item: ExtractedItem): String? {
        val msg = onSelectExtractItemHandler?.invoke(item) ?: return null
        updateState { it.copy(extractFeedback = msg, statusText = msg) }
        return msg
    }

    fun showPresets(
        presets: List<CopilotPreset>,
        onSelectPreset: (CopilotPreset) -> Unit,
        onClose: (() -> Unit)? = null,
    ) {
        cancelPendingPreview()
        onSelectPresetHandler = onSelectPreset
        onClosePanelHandler = onClose
        updateState {
            it.copy(
                panelMode = CompanionPanelMode.PRESETS,
                expanded = true,
                title = "随行助手预设提问",
                statusText = "选择一项即可对旁边窗口发起脱敏流式问答",
                presets = presets,
                preview = null,
                closeRequested = false,
            )
        }
    }

    fun selectPreset(preset: CopilotPreset) {
        val handler = onSelectPresetHandler
        resetToIdle()
        handler?.invoke(preset)
    }

    fun invokeOpenConsole() {
        onOpenConsoleHandler?.invoke()
    }

    fun invokeEmergencyStop() {
        onEmergencyStopHandler?.invoke()
    }

    fun invokeClosePanel() {
        val cb = onClosePanelHandler
        resetToIdle()
        cb?.invoke()
    }

    private fun updateState(transform: (CompanionUiState) -> CompanionUiState) {
        val next = synchronized(lock) {
            val updated = transform(state)
            state = updated
            updated
        }
        for (l in listeners) {
            runCatching { l(next) }
        }
    }
}
