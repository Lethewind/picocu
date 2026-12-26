package dev.lethewind.picocu

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.WindowManager
import android.widget.Toast
import dev.lethewind.picocu.copilot.CopilotOrchestrator
import dev.lethewind.picocu.copilot.CopilotPreset
import dev.lethewind.picocu.copilot.CopilotSessionSnapshot
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.ui.CompanionActions
import dev.lethewind.picocu.ui.CompanionHudView
import dev.lethewind.picocu.ui.CompanionLayoutSpec
import dev.lethewind.picocu.ui.CompanionTranscript
import dev.lethewind.picocu.ui.TargetInfo

/**
 * Compact Spatial Companion Window for PICO OS 6.4 (Android 16 / API 36).
 *
 * Empirically verified on PICO OS 6.x spatial headsets: TYPE_ACCESSIBILITY_OVERLAY (2032) is routed to
 * SurfaceFlinger Offscreen Hierarchy (containerId=0) and omitted from InputDispatcher spatial hit-testing,
 * whereas an independent `singleInstance` + dedicated `taskAffinity` Activity with compact spatial
 * container dimensions receives a real `spatialContainerInfo` (containerId > 0) and floats side-by-side
 * beside apps such as BiliSpace without closing or replacing them.
 *
 * All screen reading / extraction actions triggered here automatically skip `dev.lethewind.picocu`
 * via [TargetWindowSelector] and run the full SensitiveScreenGuard + FLAG_SECURE probe +
 * AsyncCopilotExtractor pipeline on the adjacent third-party window.
 */
class CopilotCompanionActivity : Activity() {

    private lateinit var consoleSecurityPrefs: ConsoleSecurityPreferences
    private lateinit var hud: CompanionHudView
    private val transcript = CompanionTranscript()

    /** Kept locally so expand / collapse still works while the accessibility service is down. */
    private var offlineState = CompanionUiState()

    private var boundEmergencyManager: EmergencyStopManager? = null
    private var boundStore: CopilotCompanionStore? = null
    private var boundOrchestrator: CopilotOrchestrator? = null

    private val safetyListener: (SafetySnapshot) -> Unit = { snap ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                hud.renderSafety(snap.state)
                refreshTargetBanner()
            }
        }
    }

    private val sessionListener: (CopilotSessionSnapshot) -> Unit = { snap ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                val latest = boundOrchestrator?.currentSessionSnapshot() ?: snap
                transcript.onSessionSnapshot(latest)
                renderCompanionState(currentState())
            }
        }
    }

    private val storeListener: (CompanionUiState) -> Unit = { uiState ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                if (uiState.closeRequested) {
                    boundStore?.clearCloseRequest()
                    finish()
                } else {
                    renderCompanionState(uiState)
                }
            }
        }
    }

    private val hudActions = object : CompanionActions {
        override fun onToggleExpanded() {
            val store = boundStore
            if (store != null) {
                store.toggleExpanded()
            } else {
                offlineState = offlineState.copy(expanded = !offlineState.expanded)
                renderDisconnectedState()
            }
        }

        override fun onOpenConsole() = openConsole()

        override fun onClose() {
            val svc = PicoAccessibilityService.activeInstance
            if (svc != null) {
                svc.overlayController.setCopilotBallVisible(false)
            } else {
                finish()
            }
        }

        override fun onAskWindow() = withService { it.triggerCopilotAskCurrentWindow() }
        override fun onExplainPage() = withService { it.triggerCopilotExplainPage() }
        override fun onExtract() = withService { it.triggerCopilotExtractToHost() }
        override fun onOpenPresets() = withService { it.triggerCopilotOpenPresets() }

        override fun onAskCustom(question: String): Boolean {
            val svc = PicoAccessibilityService.activeInstance
            if (svc == null) {
                reportDisconnected()
                return false
            }
            return svc.triggerCopilotAskCustom(question)
        }

        override fun onToggleBlockTarget() = withService {
            it.triggerCopilotToggleBlockCurrentApp()
            refreshTargetBanner()
        }

        override fun onStopOrResume() = withService { it.triggerCopilotStopOrResume() }

        override fun onStopAnswer() {
            boundStore?.invokeClosePanel()
        }

        override fun onClearConversation() {
            boundStore?.invokeClosePanel()
            PicoAccessibilityService.activeInstance?.triggerCopilotClearConversation()
            transcript.clear()
            boundOrchestrator?.currentSessionSnapshot()?.let { transcript.onSessionSnapshot(it) }
            renderCompanionState(currentState())
        }

        override fun onConfigureBackend() {
            boundStore?.invokeOpenConsole() ?: openConsole()
        }

        override fun onPreviewDecision(approved: Boolean, remember: Boolean) {
            boundStore?.submitPreviewDecision(
                if (approved) PreviewConfirmation.Approved(rememberForSession = remember) else PreviewConfirmation.Cancelled,
            )
        }

        override fun onSelectPreset(preset: CopilotPreset) {
            boundStore?.selectPreset(preset)
        }

        override fun onPushItem(item: ExtractedItem) {
            boundStore?.selectExtractItem(item)
        }

        override fun onCopy(text: String) = copySensitive(text)

        override fun onDismissPanel() {
            boundStore?.invokeClosePanel()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consoleSecurityPrefs = ConsoleSecurityPreferences.fromContext(this)
        val cfg = resources.configuration
        installHud(CompanionLayoutSpec.resolve(cfg.screenWidthDp, cfg.screenHeightDp))
        bindToService()
        handleIntentAction(intent)
    }

    /**
     * The manifest handles size changes in place, so the HUD re-resolves its layout from the
     * measured window. That also covers spatial containers whose configuration size is off.
     */
    private fun installHud(spec: CompanionLayoutSpec) {
        val view = CompanionHudView(this, spec, hudActions)
        hud = view
        view.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            val density = resources.displayMetrics.density
            val measured = CompanionLayoutSpec.resolve(((r - l) / density).toInt(), ((b - t) / density).toInt())
            if (r > l && b > t && measured != view.spec && view === hud) {
                view.post {
                    if (view === hud && !isDestroyed) {
                        val draft = hud.draft
                        installHud(measured)
                        hud.draft = draft
                        renderAll()
                    }
                }
            }
        }
        setContentView(view)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        bindToService()
        handleIntentAction(intent)
    }

    override fun onResume() {
        super.onResume()
        bindToService()
        PicoAccessibilityService.activeInstance?.overlayController?.onCompanionAttachedChanged(true)
        renderAll()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The wearer may have switched the neighbouring app since the last look.
        if (hasFocus) refreshTargetBanner()
    }

    override fun onDestroy() {
        val svc = PicoAccessibilityService.activeInstance
        unbindFromService()
        svc?.overlayController?.onCompanionAttachedChanged(false)
        super.onDestroy()
    }

    private fun bindToService() {
        val svc = PicoAccessibilityService.activeInstance ?: return
        val mgr = svc.emergencyStopManager
        val store = svc.overlayController.companionStore
        if (boundEmergencyManager !== mgr) {
            boundEmergencyManager?.removeListener(safetyListener)
            mgr.addListener(safetyListener)
            boundEmergencyManager = mgr
        }
        if (boundStore !== store) {
            boundStore?.removeListener(storeListener)
            store.clearCloseRequest()
            store.markCompanionAttached(true)
            store.addListener(storeListener)
            boundStore = store
        }
        val orch = svc.copilotOrchestrator
        if (boundOrchestrator !== orch) {
            boundOrchestrator?.removeSnapshotListener(sessionListener)
            orch.addSnapshotListener(sessionListener)
            boundOrchestrator = orch
            transcript.onSessionSnapshot(orch.currentSessionSnapshot())
        }
        svc.overlayController.onCompanionAttachedChanged(true)
    }

    private fun unbindFromService() {
        boundEmergencyManager?.removeListener(safetyListener)
        boundEmergencyManager = null
        boundStore?.removeListener(storeListener)
        boundStore?.markCompanionAttached(false)
        boundStore = null
        boundOrchestrator?.removeSnapshotListener(sessionListener)
        boundOrchestrator = null
    }

    private fun handleIntentAction(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_CLOSE, false) == true) {
            finish()
        }
    }

    private fun applySecureFlagPolicy(uiState: CompanionUiState) {
        val shouldSecure = CompanionSecureFlagPolicy.shouldApplyFlagSecure(
            state = uiState,
            consoleFlagSecureEnabled = consoleSecurityPrefs.isConsoleFlagSecureEnabled(),
        )
        if (shouldSecure) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun renderAll() {
        val svc = PicoAccessibilityService.activeInstance
        if (svc == null) {
            renderDisconnectedState()
            return
        }
        hud.renderSafety(svc.emergencyStopManager.snapshot().state)
        refreshTargetBanner()
        transcript.onSessionSnapshot(svc.copilotOrchestrator.currentSessionSnapshot())
        renderCompanionState(svc.overlayController.companionStore.snapshot())
    }

    private fun refreshTargetBanner() {
        val svc = PicoAccessibilityService.activeInstance ?: return
        val target = svc.selectCopilotTargetWindow()
        val blockedSet = svc.sensitiveScreenGuard.getUserConfig().blockedPackages
        val blocked = target?.packageName != null && target.packageName in blockedSet
        svc.overlayController.companionStore.updateTargetInfo(
            windowId = target?.id,
            packageName = target?.packageName,
            title = target?.title,
            blocked = blocked,
        )
        hud.renderTarget(
            TargetInfo(
                name = target?.let { t ->
                    t.title?.takeIf { it.isNotBlank() } ?: t.packageName ?: "窗口 #${t.id}"
                },
                packageName = target?.packageName,
                size = target?.let { "${it.bounds.width}×${it.bounds.height}" },
                blocked = blocked,
            ),
        )
    }

    private fun currentState(): CompanionUiState = boundStore?.snapshot() ?: offlineState

    private fun renderDisconnectedState() {
        hud.renderSafety(null)
        hud.renderTarget(TargetInfo(null, null, null, blocked = false))
        renderCompanionState(offlineState)
    }

    private fun renderCompanionState(uiState: CompanionUiState) {
        // Must run before any preview text reaches the view tree.
        applySecureFlagPolicy(uiState)
        transcript.onState(uiState)
        hud.render(uiState, transcript.turns)
    }

    private fun withService(block: (PicoAccessibilityService) -> Unit) {
        val svc = PicoAccessibilityService.activeInstance
        if (svc == null) reportDisconnected() else block(svc)
    }

    private fun reportDisconnected() {
        renderDisconnectedState()
        toast("请先在控制台开启无障碍服务")
    }

    private fun openConsole() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }
    }

    /** Answers and extracted text come from someone's screen, so previews of the clip are suppressed. */
    private fun copySensitive(text: String) {
        val clip = ClipData.newPlainText("PicoCU", text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(clip)
        toast("已复制")
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_CLOSE = "picocu.companion.close"

        fun createLaunchIntent(context: Context): Intent =
            Intent(context, CopilotCompanionActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
            }
    }
}
