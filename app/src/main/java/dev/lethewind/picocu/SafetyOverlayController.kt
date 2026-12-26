package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.lethewind.picocu.copilot.CopilotPreset
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.SendPreview
import dev.lethewind.picocu.ui.SpatialActionButton
import dev.lethewind.picocu.ui.SpatialButtonTone
import dev.lethewind.picocu.ui.SpatialColors
import dev.lethewind.picocu.ui.SpatialDimens
import dev.lethewind.picocu.ui.SpatialDrawables
import dev.lethewind.picocu.ui.SpatialStatusPill
import dev.lethewind.picocu.ui.SpatialUiLogic
import dev.lethewind.picocu.ui.SpatialWidgets
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Pure-Kotlin lifecycle gate for [SafetyOverlayController] so synchronous main-thread teardown
 * and post-destroy attach suppression can be directly unit-tested on JVM.
 */
internal class OverlayLifecycleGate(
    private val isMainThread: () -> Boolean,
    private val postToMain: (Runnable) -> Unit,
    private val cancelPendingMainCallbacks: () -> Unit,
) {
    private val destroyed = AtomicBoolean(false)

    val isDestroyed: Boolean
        get() = destroyed.get()

    fun postIfAlive(action: () -> Unit): Boolean {
        if (destroyed.get()) return false
        postToMain(Runnable {
            if (destroyed.get()) return@Runnable
            action()
        })
        return true
    }

    fun destroyAndDetachSync(awaitTimeoutMs: Long = 2_000L, detachAction: () -> Unit): Boolean {
        val firstDestroy = destroyed.compareAndSet(false, true)
        cancelPendingMainCallbacks()
        if (isMainThread()) {
            detachAction()
            return firstDestroy
        }
        val latch = CountDownLatch(1)
        postToMain(Runnable {
            try {
                detachAction()
            } finally {
                latch.countDown()
            }
        })
        runCatching { latch.await(awaitTimeoutMs, TimeUnit.MILLISECONDS) }
        return firstDestroy
    }
}

/**
 * Non-invasive callback slot for plugging a real-time screen-reading companion engine
 * into [SafetyOverlayController]'s floating spatial orb menu.
 */
interface CopilotBallCallbacks {
    fun onAskCurrentWindow()
    fun onExtractToHost()
    fun onOpenPresets()
}

internal enum class CopilotMenuAction {
    ASK_CURRENT_WINDOW,
    EXTRACT_TO_HOST,
    OPEN_PRESETS,
}

internal data class CopilotDispatchResult(
    val handled: Boolean,
    val shouldCloseMenu: Boolean,
    val noticeMessage: String? = null,
)

/**
 * Pure-Kotlin dispatcher for floating copilot quick actions so default (null callback)
 * and custom [CopilotBallCallbacks] behavior can be deterministically unit-tested on JVM.
 */
internal object CopilotBallActionDispatcher {
    fun dispatch(
        action: CopilotMenuAction,
        callbacks: CopilotBallCallbacks?,
    ): CopilotDispatchResult {
        if (callbacks == null) {
            return CopilotDispatchResult(
                handled = false,
                shouldCloseMenu = true,
                noticeMessage = SpatialUiLogic.UNCONFIGURED_COPILOT_NOTICE,
            )
        }
        runCatching {
            when (action) {
                CopilotMenuAction.ASK_CURRENT_WINDOW -> callbacks.onAskCurrentWindow()
                CopilotMenuAction.EXTRACT_TO_HOST -> callbacks.onExtractToHost()
                CopilotMenuAction.OPEN_PRESETS -> callbacks.onOpenPresets()
            }
        }
        return CopilotDispatchResult(
            handled = true,
            shouldCloseMenu = true,
            noticeMessage = null,
        )
    }
}

/**
 * Pure-Kotlin throttler for streaming Copilot answers so high-frequency SSE token deltas
 * do not trigger per-chunk relayout/redraw flicker on the headset overlay.
 *
 * - First chunk and terminal/immediate updates flush synchronously.
 * - Intermediate chunks within [minIntervalMs] are coalesced into a single scheduled flush
 *   delivering the latest accumulated text (zero lost tail).
 * - [reset] cancels any pending scheduled flush on panel detach or teardown.
 */
internal class StreamTextThrottler(
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val scheduleDelayed: (delayMs: Long, action: Runnable) -> Unit,
    private val cancelScheduled: (action: Runnable) -> Unit,
    private val deliver: (status: String, body: String, showOpenConsole: Boolean?) -> Unit,
) {
    private val lock = Any()
    private var lastFlushMs: Long = 0L
    private var pendingStatus: String? = null
    private var pendingBody: String? = null
    private var pendingShowConsole: Boolean? = null
    private var scheduled: Boolean = false

    private val flushRunnable = Runnable {
        val toDeliver = synchronized(lock) {
            scheduled = false
            val st = pendingStatus ?: return@Runnable
            val bd = pendingBody ?: ""
            val sc = pendingShowConsole
            pendingStatus = null
            pendingBody = null
            pendingShowConsole = null
            lastFlushMs = nowMs()
            Triple(st, bd, sc)
        }
        deliver(toDeliver.first, toDeliver.second, toDeliver.third)
    }

    fun submit(status: String, body: String, showOpenConsole: Boolean? = null, immediate: Boolean = false) {
        val now = nowMs()
        var deliverNow = false
        var delayToSchedule = -1L
        synchronized(lock) {
            if (immediate || lastFlushMs == 0L || (now - lastFlushMs) >= minIntervalMs) {
                pendingStatus = null
                pendingBody = null
                pendingShowConsole = null
                if (scheduled) {
                    scheduled = false
                    cancelScheduled(flushRunnable)
                }
                lastFlushMs = now
                deliverNow = true
            } else {
                pendingStatus = status
                pendingBody = body
                pendingShowConsole = showOpenConsole
                if (!scheduled) {
                    scheduled = true
                    delayToSchedule = (minIntervalMs - (now - lastFlushMs)).coerceAtLeast(1L)
                }
            }
        }
        if (deliverNow) {
            deliver(status, body, showOpenConsole)
        } else if (delayToSchedule > 0L) {
            scheduleDelayed(delayToSchedule, flushRunnable)
        }
    }

    fun reset() {
        synchronized(lock) {
            pendingStatus = null
            pendingBody = null
            pendingShowConsole = null
            lastFlushMs = 0L
            if (scheduled) {
                scheduled = false
                cancelScheduled(flushRunnable)
            }
        }
    }

    companion object {
        const val DEFAULT_MIN_INTERVAL_MS: Long = 90L
    }
}

/**
 * Pure-Kotlin formatter for the Copilot send-preview confirmation card so privacy notices
 * (including full-display fallback warning) can be directly verified on JVM.
 */
internal object CopilotPreviewFormatter {
    const val FALLBACK_DISPLAY_WARNING: String = "已回退整屏截图（含周边窗口）"

    fun formatPreviewInfo(preview: SendPreview): String {
        val snippet = preview.sanitizedText?.trim()?.take(280).orEmpty()
        return buildString {
            if (preview.screenshotFallbackToDisplay) {
                appendLine("⚠️ 提示：$FALLBACK_DISPLAY_WARNING")
            }
            appendLine("来源窗口：${preview.appLabel ?: preview.packageName ?: "当前前台窗口"}")
            val imgLine = when {
                preview.imageSummary != null && preview.screenshotFallbackToDisplay ->
                    "${preview.imageSummary}（$FALLBACK_DISPLAY_WARNING）"
                preview.imageSummary != null -> preview.imageSummary
                else -> "仅脱敏文本，不含图像"
            }
            appendLine("附带截图：$imgLine")
            appendLine("附带历史：${preview.historyTurnCount} 轮")
            appendLine("提问内容：${preview.prompt.take(120)}")
            if (snippet.isNotEmpty()) {
                appendLine("脱敏文本摘要：")
                append(snippet)
                if ((preview.sanitizedText?.length ?: 0) > 280) append("…")
            }
        }
    }
}

/**
 * Coordinates the two headset-side accessibility overlays without requiring SYSTEM_ALERT_WINDOW:
 * 1. [ControlIndicatorOverlay]: top-edge Spatial Glass capsule with semantic status dot and >=48dp Stop/Resume.
 * 2. [CopilotBallOverlay]: draggable, edge-snapping Spatial Glass floating orb + quick panel
 *    with pre-wired [CopilotBallCallbacks] slots, local status, one-tap emergency stop/resume,
 *    and "block current app" sensitive-guard shortcut.
 *
 * Gracefully degrades if the OS or display environment rejects TYPE_ACCESSIBILITY_OVERLAY.
 */
class SafetyOverlayController(
    private val service: AccessibilityService,
    private val emergencyStopManager: EmergencyStopManager,
    private val sensitiveScreenGuard: SensitiveScreenGuard,
    private val currentTargetPackageProvider: () -> String?,
    private val useSpatialCompanionMode: Boolean = SpatialPlatformDetector.isPicoSpatialOs(),
) {
    val companionStore: CopilotCompanionStore = CopilotCompanionStore()

    val isSpatialCompanionMode: Boolean
        get() = useSpatialCompanionMode
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycleGate = OverlayLifecycleGate(
        isMainThread = { Looper.myLooper() == Looper.getMainLooper() },
        postToMain = { r -> mainHandler.post(r) },
        cancelPendingMainCallbacks = { mainHandler.removeCallbacksAndMessages(null) },
    )
    private val windowManager: WindowManager? by lazy {
        runCatching { service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager }.getOrNull()
    }

    private var indicatorView: View? = null
    private var indicatorDot: View? = null
    private var indicatorLabel: TextView? = null
    private var indicatorActionBtn: SpatialActionButton? = null
    private var indicatorLp: WindowManager.LayoutParams? = null

    private var ballView: View? = null
    private var ballDot: TextView? = null
    private var ballLp: WindowManager.LayoutParams? = null
    private var ballSnapAnimator: ValueAnimator? = null
    private var ballHovered: Boolean = false
    private var ballDragging: Boolean = false

    private var menuView: View? = null
    private var menuStatePill: SpatialStatusPill? = null
    private var menuStatusText: TextView? = null
    private var menuStopResumeBtn: SpatialActionButton? = null
    private var menuBlockAppBtn: SpatialActionButton? = null
    private var menuLp: WindowManager.LayoutParams? = null

    private var copilotPanelView: View? = null
    private var copilotPanelLp: WindowManager.LayoutParams? = null
    private var copilotResultStatusTv: TextView? = null
    private var copilotResultBodyTv: TextView? = null
    private var copilotResultOpenConsoleBtn: SpatialActionButton? = null
    private val pendingPreviewConfirmation = AtomicReference<CompletableDeferred<PreviewConfirmation>?>(null)
    private val streamThrottler = StreamTextThrottler(
        scheduleDelayed = { delayMs, runnable -> mainHandler.postDelayed(runnable, delayMs) },
        cancelScheduled = { runnable -> mainHandler.removeCallbacks(runnable) },
        deliver = { status, body, showOpenConsole ->
            if (!lifecycleGate.isDestroyed) {
                if (useSpatialCompanionMode) {
                    companionStore.updateResult(status, body, showOpenConsole)
                } else {
                    copilotResultStatusTv?.text = status
                    copilotResultBodyTv?.text = body
                    if (showOpenConsole != null) {
                        copilotResultOpenConsoleBtn?.visibility = if (showOpenConsole) View.VISIBLE else View.GONE
                    }
                }
            }
        },
    )

    @Volatile
    var copilotCallbacks: CopilotBallCallbacks? = null

    @Volatile
    var indicatorAttached: Boolean = false
        private set

    @Volatile
    var copilotBallVisible: Boolean = true
        private set

    @Volatile
    var overlayMode: String = MODE_UNINITIALIZED
        private set

    @Volatile
    private var menuExpanded: Boolean = false

    @Volatile
    private var lastSnapshot: SafetySnapshot = emergencyStopManager.snapshot()

    val isDestroyed: Boolean
        get() = lifecycleGate.isDestroyed

    private val listener: (SafetySnapshot) -> Unit = { snap ->
        lastSnapshot = snap
        lifecycleGate.postIfAlive { renderSnapshot(snap) }
    }

    fun start() {
        if (lifecycleGate.isDestroyed) return
        emergencyStopManager.addListener(listener)
        if (useSpatialCompanionMode) {
            overlayMode = MODE_SPATIAL_COMPANION
            copilotBallVisible = companionStore.companionAttached
            indicatorAttached = companionStore.companionAttached
            return
        }
        lifecycleGate.postIfAlive {
            ensureBallAttached()
            renderSnapshot(emergencyStopManager.snapshot())
        }
    }

    fun stop() {
        emergencyStopManager.removeListener(listener)
        streamThrottler.reset()
        cancelPendingPreviewConfirmation()
        if (useSpatialCompanionMode) {
            companionStore.requestClose()
            companionStore.markCompanionAttached(false)
            copilotBallVisible = false
            indicatorAttached = false
        }
        lifecycleGate.destroyAndDetachSync {
            detachCopilotPanel()
            detachMenu()
            detachBall()
            detachIndicator()
        }
    }

    fun onCompanionAttachedChanged(attached: Boolean) {
        if (!useSpatialCompanionMode) return
        companionStore.markCompanionAttached(attached)
        indicatorAttached = attached
        if (!attached) {
            copilotBallVisible = false
        } else {
            copilotBallVisible = true
            overlayMode = MODE_SPATIAL_COMPANION
        }
    }

    private fun launchSpatialCompanionActivity(): Boolean {
        companionStore.clearCloseRequest()
        return runCatching {
            service.startActivity(CopilotCompanionActivity.createLaunchIntent(service))
            true
        }.onFailure { t ->
            Log.w(TAG, "Failed to launch CopilotCompanionActivity: ${t.message}")
        }.getOrDefault(false)
    }

    /**
     * Re-clamps floating ball, quick menu, and copilot panel bounds when screen resolution,
     * display density, or orientation changes so no overlay drifts off-screen.
     */
    fun onConfigurationChanged() {
        if (lifecycleGate.isDestroyed) return
        lifecycleGate.postIfAlive {
            val wm = windowManager ?: return@postIfAlive
            val dm = service.resources.displayMetrics
            val ballSizePx = dp(BALL_SIZE_DP)
            val bView = ballView
            val bLp = ballLp
            if (bView != null && bLp != null && bView.isAttachedToWindow) {
                ballSnapAnimator?.cancel()
                val clamped = SpatialUiLogic.clampBallPositionOnResize(
                    ballLeftX = bLp.x,
                    ballTopY = bLp.y,
                    newScreenWidthPx = dm.widthPixels,
                    newScreenHeightPx = dm.heightPixels,
                    ballSizePx = ballSizePx,
                    edgeMarginPx = dp(EDGE_MARGIN_DP),
                    topMarginPx = dp(TOP_MARGIN_DP),
                    bottomMarginPx = dp(BOTTOM_MARGIN_DP),
                )
                bLp.x = clamped.x
                bLp.y = clamped.y
                runCatching { wm.updateViewLayout(bView, bLp) }
            }

            val mView = menuView
            val mLp = menuLp
            if (mView != null && mLp != null && mView.isAttachedToWindow) {
                val pos = SpatialUiLogic.computeMenuPosition(
                    ballLeftX = ballLp?.x ?: (dm.widthPixels - ballSizePx - dp(EDGE_MARGIN_DP)),
                    ballTopY = ballLp?.y ?: dp(180),
                    ballSizePx = ballSizePx,
                    menuWidthPx = dp(MENU_WIDTH_DP),
                    estimatedMenuHeightPx = dp(460),
                    screenWidthPx = dm.widthPixels,
                    screenHeightPx = dm.heightPixels,
                    gapPx = dp(12),
                    edgeMarginPx = dp(EDGE_MARGIN_DP),
                    topMarginPx = dp(TOP_MARGIN_DP),
                )
                mLp.x = pos.x
                mLp.y = pos.y
                runCatching { wm.updateViewLayout(mView, mLp) }
            }

            val pView = copilotPanelView
            val pLp = copilotPanelLp
            if (pView != null && pLp != null && pView.isAttachedToWindow) {
                pLp.width = dp(COPILOT_PANEL_WIDTH_DP)
                    .coerceAtMost((dm.widthPixels - dp(EDGE_MARGIN_DP * 2)).coerceAtLeast(dp(260)))
                runCatching { wm.updateViewLayout(pView, pLp) }
            }
        }
    }

    fun setCopilotBallVisible(visible: Boolean) {
        if (lifecycleGate.isDestroyed) return
        if (useSpatialCompanionMode) {
            overlayMode = MODE_SPATIAL_COMPANION
            if (visible) {
                val launched = launchSpatialCompanionActivity()
                copilotBallVisible = launched || companionStore.companionAttached
                if (launched) {
                    indicatorAttached = true
                }
            } else {
                copilotBallVisible = false
                indicatorAttached = false
                companionStore.requestClose()
            }
            return
        }
        copilotBallVisible = visible
        lifecycleGate.postIfAlive {
            if (visible) {
                ensureBallAttached()
                renderSnapshot(lastSnapshot)
            } else {
                detachCopilotPanel()
                detachMenu()
                detachBall()
            }
        }
    }

    /**
     * Returns current on-screen bounds of all attached PicoCU overlay windows so
     * [SensitiveScreenGuard] rejects any external coordinate gesture intersecting them.
     */
    fun getActiveOverlayBounds(): List<BoundsDto> {
        val out = ArrayList<BoundsDto>(4)
        collectViewBounds(indicatorView, out)
        collectViewBounds(ballView, out)
        collectViewBounds(menuView, out)
        collectViewBounds(copilotPanelView, out)
        return out
    }

    /**
     * Alias of [getActiveOverlayBounds] for callers inspecting active overlay regions.
     */
    fun getOverlayRegions(): List<BoundsDto> = getActiveOverlayBounds()

    private fun collectViewBounds(v: View?, out: MutableList<BoundsDto>) {
        if (v == null || !v.isAttachedToWindow || v.visibility != View.VISIBLE) return
        val loc = IntArray(2)
        runCatching {
            v.getLocationOnScreen(loc)
            if (v.width > 0 && v.height > 0) {
                out.add(BoundsDto(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height))
            }
        }
    }

    private fun renderSnapshot(snap: SafetySnapshot) {
        if (lifecycleGate.isDestroyed) return
        if (useSpatialCompanionMode) {
            overlayMode = MODE_SPATIAL_COMPANION
            indicatorAttached = companionStore.companionAttached
            return
        }
        val showIndicator = snap.state != ControlState.IDLE
        if (showIndicator) {
            ensureIndicatorAttached()
            updateIndicatorContent(snap)
        } else {
            detachIndicator()
        }

        if (copilotBallVisible) {
            ensureBallAttached()
            updateBallAppearance(snap)
        }
        if (menuExpanded) {
            updateMenuContent(snap)
        }
    }

    private fun ensureIndicatorAttached() {
        if (lifecycleGate.isDestroyed) return
        if (indicatorView != null && indicatorAttached) return
        val wm = windowManager
        if (wm == null) {
            overlayMode = MODE_DEGRADED
            return
        }
        val pill = buildIndicatorView()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(14)
            title = "PicoCU Control Indicator"
        }

        val added = runCatching {
            wm.addView(pill, lp)
            true
        }.onFailure { t ->
            Log.w(TAG, "ControlIndicatorOverlay addView failed; degrading safely: ${t.message}")
        }.getOrDefault(false)

        if (added) {
            indicatorView = pill
            indicatorLp = lp
            indicatorAttached = true
            overlayMode = MODE_ACCESSIBILITY_OVERLAY
        } else {
            indicatorAttached = false
            overlayMode = MODE_DEGRADED
        }
    }

    private fun detachIndicator() {
        val v = indicatorView ?: return
        indicatorView = null
        indicatorLp = null
        indicatorAttached = false
        runCatching { windowManager?.removeViewImmediate(v) }
    }

    private fun buildIndicatorView(): View {
        val root = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SpatialDrawables.glassCard(
                context = service,
                fillColor = SpatialColors.GLASS_OVERLAY_PILL,
                strokeColor = SpatialColors.BORDER_ACCENT,
                radiusDp = SpatialDimens.PILL_RADIUS_DP,
            )
            setPadding(dp(16), dp(6), dp(8), dp(6))
            minimumHeight = dp(56)
        }

        val dot = View(service).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                marginEnd = dp(10)
            }
            background = SpatialDrawables.statusDot(service, SpatialColors.ACCENT_PRIMARY)
        }
        indicatorDot = dot
        root.addView(dot)

        val label = TextView(service).apply {
            text = "AI 正在查看"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(SpatialColors.TEXT_PRIMARY)
            setPadding(0, 0, dp(14), 0)
        }
        indicatorLabel = label
        root.addView(label)

        val btn = SpatialActionButton(
            context = service,
            label = "停止",
            tone = SpatialButtonTone.DANGER,
            radiusDp = 24,
        ) {
            if (emergencyStopManager.isStopped) {
                emergencyStopManager.resume("OVERLAY_INDICATOR", "LOCAL_HEADSET_UI")
            } else {
                emergencyStopManager.emergencyStop(
                    StopReason.OVERLAY_BUTTON,
                    "Headset wearer tapped stop on control indicator",
                )
            }
        }.apply {
            minWidth = dp(68)
            minHeight = dp(SpatialDimens.MIN_TOUCH_TARGET_DP)
            contentDescription = "立即停止 AI 遥控"
        }
        indicatorActionBtn = btn
        root.addView(btn)
        return root
    }

    private fun updateIndicatorContent(snap: SafetySnapshot) {
        val style = when (snap.state) {
            ControlState.OBSERVING -> IndicatorStyle(
                dotColor = SpatialColors.ACCENT_PRIMARY,
                borderColor = SpatialColors.BORDER_ACCENT,
                text = "AI 正在查看",
                btnText = "停止",
                btnTone = SpatialButtonTone.DANGER,
                cd = "AI 正在查看，点击停止",
            )
            ControlState.CONTROLLING -> IndicatorStyle(
                dotColor = SpatialColors.WARNING,
                borderColor = SpatialColors.BORDER_WARNING,
                text = "AI 正在操作",
                btnText = "停止",
                btnTone = SpatialButtonTone.DANGER,
                cd = "AI 正在操作，点击停止",
            )
            ControlState.LINGERING -> IndicatorStyle(
                dotColor = SpatialColors.TEXT_MUTED,
                borderColor = SpatialColors.BORDER_GLASS,
                text = "AI 已完成",
                btnText = "停止",
                btnTone = SpatialButtonTone.DANGER,
                cd = "AI 已完成，点击停止",
            )
            ControlState.EMERGENCY_STOPPED -> IndicatorStyle(
                dotColor = SpatialColors.DANGER,
                borderColor = SpatialColors.BORDER_DANGER,
                text = "AI 已急停",
                btnText = "恢复",
                btnTone = SpatialButtonTone.SUCCESS,
                cd = "AI 已停止，点击恢复",
            )
            ControlState.IDLE -> IndicatorStyle(
                dotColor = SpatialColors.ONLINE,
                borderColor = SpatialColors.BORDER_ONLINE,
                text = "待机中",
                btnText = "停止",
                btnTone = SpatialButtonTone.SECONDARY,
                cd = "PicoCU 待机中",
            )
        }
        indicatorView?.background = SpatialDrawables.glassCard(
            context = service,
            fillColor = SpatialColors.GLASS_OVERLAY_PILL,
            strokeColor = style.borderColor,
            radiusDp = SpatialDimens.PILL_RADIUS_DP,
        )
        indicatorDot?.background = SpatialDrawables.statusDot(service, style.dotColor)
        indicatorLabel?.text = style.text
        indicatorActionBtn?.update(style.btnText, style.btnTone)
        indicatorActionBtn?.contentDescription = style.cd
        indicatorView?.contentDescription = style.cd
    }

    private fun ensureBallAttached() {
        if (lifecycleGate.isDestroyed) return
        if (!copilotBallVisible || ballView != null) return
        val wm = windowManager
        if (wm == null) {
            overlayMode = MODE_DEGRADED
            return
        }
        val ball = buildCopilotBallView()
        val ballSizePx = dp(BALL_SIZE_DP)
        val dm = service.resources.displayMetrics
        val initialX = (dm.widthPixels - ballSizePx - dp(EDGE_MARGIN_DP)).coerceAtLeast(dp(EDGE_MARGIN_DP))
        val initialY = dp(180).coerceAtMost((dm.heightPixels - ballSizePx - dp(BOTTOM_MARGIN_DP)).coerceAtLeast(dp(TOP_MARGIN_DP)))

        val lp = WindowManager.LayoutParams(
            ballSizePx,
            ballSizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
            title = "PicoCU Copilot Ball"
        }

        val added = runCatching {
            wm.addView(ball, lp)
            true
        }.onFailure { t ->
            Log.w(TAG, "CopilotBallOverlay addView failed; degrading safely: ${t.message}")
        }.getOrDefault(false)

        if (added) {
            ballView = ball
            ballLp = lp
            if (overlayMode != MODE_ACCESSIBILITY_OVERLAY) {
                overlayMode = MODE_ACCESSIBILITY_OVERLAY
            }
        } else {
            overlayMode = MODE_DEGRADED
        }
    }

    private fun detachBall() {
        ballSnapAnimator?.cancel()
        ballSnapAnimator = null
        ballHovered = false
        ballDragging = false
        val v = ballView ?: return
        ballView = null
        ballDot = null
        ballLp = null
        runCatching { windowManager?.removeViewImmediate(v) }
    }

    private fun buildCopilotBallView(): View {
        val tv = TextView(service).apply {
            text = "CU"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(SpatialColors.TEXT_PRIMARY)
            alpha = 0.68f
            background = SpatialDrawables.floatingOrb(service, SpatialColors.ACCENT_PRIMARY, highlighted = false)
            contentDescription = "PicoCU 随行伴看悬浮球，单击打开空间快捷菜单，拖拽可贴边吸附"
        }
        ballDot = tv

        // Raycast hover highlight for PICO OS spatial pointer
        tv.setOnHoverListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER -> {
                    ballHovered = true
                    updateBallAppearance(lastSnapshot)
                    v.animate().scaleX(1.07f).scaleY(1.07f).setDuration(110L).start()
                    true
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    ballHovered = false
                    updateBallAppearance(lastSnapshot)
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    true
                }
                else -> false
            }
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        tv.setOnTouchListener { _, ev ->
            val lp = ballLp ?: return@setOnTouchListener false
            val dm = service.resources.displayMetrics
            val ballSizePx = dp(BALL_SIZE_DP)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ballSnapAnimator?.cancel()
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    ballDragging = false
                    tv.alpha = 1f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).toInt()
                    val dy = (ev.rawY - downRawY).toInt()
                    if (!moved && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                        moved = true
                        ballDragging = true
                        if (menuExpanded) {
                            detachMenu()
                        }
                        updateBallAppearance(lastSnapshot)
                    }
                    if (moved) {
                        val maxX = (dm.widthPixels - ballSizePx).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - ballSizePx).coerceAtLeast(0)
                        lp.x = (startX + dx).coerceIn(0, maxX)
                        lp.y = (startY + dy).coerceIn(dp(TOP_MARGIN_DP), maxY)
                        runCatching { windowManager?.updateViewLayout(tv, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasMoved = moved
                    ballDragging = false
                    if (!wasMoved && ev.actionMasked == MotionEvent.ACTION_UP) {
                        toggleMenu()
                    } else if (wasMoved) {
                        snapBallToNearestEdge(tv, lp)
                    }
                    updateBallAppearance(lastSnapshot)
                    true
                }
                else -> false
            }
        }
        return tv
    }

    private fun snapBallToNearestEdge(ball: View, lp: WindowManager.LayoutParams) {
        if (lifecycleGate.isDestroyed) return
        val dm = service.resources.displayMetrics
        val target = SpatialUiLogic.computeSnapTarget(
            ballLeftX = lp.x,
            ballTopY = lp.y,
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels,
            ballSizePx = dp(BALL_SIZE_DP),
            edgeMarginPx = dp(EDGE_MARGIN_DP),
            topMarginPx = dp(TOP_MARGIN_DP),
            bottomMarginPx = dp(BOTTOM_MARGIN_DP),
        )
        val fromX = lp.x
        val fromY = lp.y
        ballSnapAnimator?.cancel()
        ballSnapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (lifecycleGate.isDestroyed || !ball.isAttachedToWindow) {
                    anim.cancel()
                    return@addUpdateListener
                }
                val t = anim.animatedValue as Float
                lp.x = (fromX + (target.targetX - fromX) * t).toInt()
                lp.y = (fromY + (target.targetY - fromY) * t).toInt()
                runCatching { windowManager?.updateViewLayout(ball, lp) }
            }
            start()
        }
    }

    private fun updateBallAppearance(snap: SafetySnapshot) {
        val (accentColor, idleAlpha, label) = when (snap.state) {
            ControlState.EMERGENCY_STOPPED -> Triple(SpatialColors.DANGER, 0.96f, "停")
            ControlState.CONTROLLING -> Triple(SpatialColors.WARNING, 0.92f, "控")
            ControlState.OBSERVING -> Triple(SpatialColors.ACCENT_PRIMARY, 0.88f, "看")
            ControlState.LINGERING -> Triple(SpatialColors.TEXT_MUTED, 0.78f, "CU")
            ControlState.IDLE -> Triple(SpatialColors.ONLINE, 0.68f, "CU")
        }
        val highlighted = ballHovered || ballDragging || menuExpanded
        ballDot?.background = SpatialDrawables.floatingOrb(service, accentColor, highlighted = highlighted)
        ballDot?.alpha = if (highlighted) 1.0f else idleAlpha
        ballDot?.text = label
    }

    private fun toggleMenu() {
        if (menuExpanded) {
            detachMenu()
        } else {
            attachMenu()
        }
        updateBallAppearance(lastSnapshot)
    }

    private fun attachMenu() {
        if (lifecycleGate.isDestroyed) return
        if (menuView != null) return
        val wm = windowManager ?: return
        val panel = buildMenuView()

        val dm = service.resources.displayMetrics
        val menuWidthPx = dp(MENU_WIDTH_DP)
        val ballSizePx = dp(BALL_SIZE_DP)
        val pos = SpatialUiLogic.computeMenuPosition(
            ballLeftX = ballLp?.x ?: (dm.widthPixels - ballSizePx - dp(EDGE_MARGIN_DP)),
            ballTopY = ballLp?.y ?: dp(180),
            ballSizePx = ballSizePx,
            menuWidthPx = menuWidthPx,
            estimatedMenuHeightPx = dp(460),
            screenWidthPx = dm.widthPixels,
            screenHeightPx = dm.heightPixels,
            gapPx = dp(12),
            edgeMarginPx = dp(EDGE_MARGIN_DP),
            topMarginPx = dp(TOP_MARGIN_DP),
        )

        val lp = WindowManager.LayoutParams(
            menuWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = pos.x
            y = pos.y
            title = "PicoCU Copilot Menu"
        }
        val added = runCatching {
            wm.addView(panel, lp)
            true
        }.getOrDefault(false)
        if (added) {
            menuView = panel
            menuLp = lp
            menuExpanded = true
            updateMenuContent(lastSnapshot)
        }
    }

    private fun detachMenu() {
        val v = menuView ?: return
        menuView = null
        menuStatePill = null
        menuStatusText = null
        menuStopResumeBtn = null
        menuBlockAppBtn = null
        menuLp = null
        menuExpanded = false
        runCatching { windowManager?.removeViewImmediate(v) }
    }

    private fun handleCopilotMenuAction(action: CopilotMenuAction) {
        val result = CopilotBallActionDispatcher.dispatch(action, copilotCallbacks)
        if (result.shouldCloseMenu) {
            detachMenu()
            updateBallAppearance(lastSnapshot)
        }
        val notice = result.noticeMessage
        if (!notice.isNullOrBlank()) {
            runCatching {
                Toast.makeText(service, notice, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildMenuView(): View {
        val container = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = SpatialDrawables.glassCard(
                context = service,
                fillColor = SpatialColors.GLASS_OVERLAY_MENU,
                strokeColor = SpatialColors.BORDER_GLASS,
                radiusDp = SpatialDimens.CARD_RADIUS_DP,
            )
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Header row: title + semantic status pill
        val headerRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
        }
        headerRow.addView(TextView(service).apply {
            text = "PicoCU 随行助手"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(SpatialColors.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        })
        val pill = SpatialStatusPill(service)
        menuStatePill = pill
        headerRow.addView(pill)
        container.addView(headerRow)

        val statusTv = TextView(service).apply {
            textSize = 12f
            setTextColor(SpatialColors.TEXT_SECONDARY)
            background = SpatialDrawables.glassSubsurface(service, radiusDp = 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(12)
            }
        }
        menuStatusText = statusTv
        container.addView(statusTv)

        // Companion quick actions (wired via CopilotBallCallbacks slot)
        container.addView(TextView(service).apply {
            text = "随行伴看快捷入口"
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(SpatialColors.TEXT_MUTED)
            setPadding(dp(2), 0, 0, dp(6))
        })

        container.addView(makeMenuButton("看眼前窗口", SpatialButtonTone.PRIMARY) {
            handleCopilotMenuAction(CopilotMenuAction.ASK_CURRENT_WINDOW)
        })
        container.addView(makeMenuButton("提取代码 / 链接", SpatialButtonTone.SECONDARY) {
            handleCopilotMenuAction(CopilotMenuAction.EXTRACT_TO_HOST)
        })
        container.addView(makeMenuButton("预设快捷提问", SpatialButtonTone.SECONDARY) {
            handleCopilotMenuAction(CopilotMenuAction.OPEN_PRESETS)
        })

        container.addView(SpatialWidgets.glassDivider(service, verticalMarginDp = 10))

        // Safety & system actions
        val stopResumeBtn = makeMenuButton("一键急停", SpatialButtonTone.DANGER) {
            if (emergencyStopManager.isStopped) {
                emergencyStopManager.resume("COPILOT_BALL", "LOCAL_HEADSET_UI")
            } else {
                emergencyStopManager.emergencyStop(
                    StopReason.COPILOT_BALL,
                    "Triggered from floating copilot ball menu",
                )
            }
            updateMenuContent(emergencyStopManager.snapshot())
        }
        menuStopResumeBtn = stopResumeBtn
        container.addView(stopResumeBtn)

        val blockBtn = makeMenuButton("屏蔽当前应用", SpatialButtonTone.WARNING) {
            val pkg = currentTargetPackageProvider()?.trim()
            if (!pkg.isNullOrEmpty() && pkg != service.packageName) {
                val cfg = sensitiveScreenGuard.getUserConfig()
                if (pkg in cfg.blockedPackages) {
                    sensitiveScreenGuard.removeUserBlockedPackage(pkg)
                } else {
                    sensitiveScreenGuard.addUserBlockedPackage(pkg)
                }
                updateMenuContent(emergencyStopManager.snapshot())
            }
        }
        menuBlockAppBtn = blockBtn
        container.addView(blockBtn)

        val footerRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(2)
            }
        }
        val openConsoleBtn = SpatialActionButton(service, "打开控制台", SpatialButtonTone.SECONDARY, radiusDp = 12) {
            detachMenu()
            updateBallAppearance(lastSnapshot)
            val intent = Intent(service, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { service.startActivity(intent) }
        }.apply {
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginEnd = dp(8)
            }
        }
        val closeBtn = SpatialActionButton(service, "收起", SpatialButtonTone.GHOST, radiusDp = 12) {
            detachMenu()
            updateBallAppearance(lastSnapshot)
        }.apply {
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f)
        }
        footerRow.addView(openConsoleBtn)
        footerRow.addView(closeBtn)
        container.addView(footerRow)

        return container
    }

    private fun updateMenuContent(snap: SafetySnapshot) {
        val currentPkg = currentTargetPackageProvider()
        val blockedSet = sensitiveScreenGuard.getUserConfig().blockedPackages
        val isBlocked = currentPkg != null && currentPkg in blockedSet
        val backendTag = if (copilotCallbacks != null) "伴看引擎已挂载" else "本地安全伴看（后端未配置）"

        when (snap.state) {
            ControlState.EMERGENCY_STOPPED -> menuStatePill?.setStatus(
                "已急停",
                SpatialColors.DANGER,
                SpatialColors.DANGER_SOFT,
                SpatialColors.BORDER_DANGER,
            )
            ControlState.CONTROLLING -> menuStatePill?.setStatus(
                "操作中",
                SpatialColors.WARNING,
                SpatialColors.WARNING_SOFT,
                SpatialColors.BORDER_WARNING,
            )
            ControlState.OBSERVING -> menuStatePill?.setStatus(
                "查看中",
                SpatialColors.ACCENT_PRIMARY,
                SpatialColors.ACCENT_SOFT,
                SpatialColors.BORDER_ACCENT,
            )
            else -> menuStatePill?.setStatus(
                "就绪",
                SpatialColors.ONLINE,
                SpatialColors.ONLINE_SOFT,
                SpatialColors.BORDER_ONLINE,
            )
        }

        menuStatusText?.text = buildString {
            appendLine("窗口：${currentPkg ?: "无前台应用"} ${if (isBlocked) "[已屏蔽]" else ""}")
            append("代际 #${snap.epoch} · $backendTag")
        }

        menuStopResumeBtn?.update(
            if (snap.emergencyStopped) "恢复遥控" else "一键急停",
            if (snap.emergencyStopped) SpatialButtonTone.SUCCESS else SpatialButtonTone.DANGER,
        )
        menuBlockAppBtn?.update(
            if (isBlocked) "解除当前应用屏蔽" else "屏蔽当前应用",
            if (isBlocked) SpatialButtonTone.SECONDARY else SpatialButtonTone.WARNING,
        )
    }

    fun dismissCopilotPanel() {
        cancelPendingPreviewConfirmation()
        if (useSpatialCompanionMode) {
            streamThrottler.reset()
            companionStore.resetToIdle()
            return
        }
        lifecycleGate.postIfAlive {
            detachCopilotPanel()
        }
    }

    /**
     * Displays a lightweight Spatial Glass preview confirmation card before sending any screen
     * context to an external Copilot backend. Fails closed ([PreviewConfirmation.Cancelled])
     * if the overlay/companion window is unavailable, dismissed, or torn down.
     */
    suspend fun requestSendPreviewConfirmation(preview: SendPreview): PreviewConfirmation {
        if (lifecycleGate.isDestroyed) return PreviewConfirmation.Cancelled
        if (useSpatialCompanionMode) {
            val deferred = companionStore.beginPreviewConfirmation(preview)
            if (!companionStore.companionAttached) {
                val launched = launchSpatialCompanionActivity()
                if (!launched) {
                    companionStore.cancelPendingPreview()
                    return PreviewConfirmation.Cancelled
                }
                copilotBallVisible = true
            }
            return try {
                deferred.await()
            } finally {
                companionStore.cancelPendingPreview()
            }
        }
        val deferred = CompletableDeferred<PreviewConfirmation>()
        pendingPreviewConfirmation.getAndSet(deferred)?.complete(PreviewConfirmation.Cancelled)
        val posted = lifecycleGate.postIfAlive {
            val panel = buildCopilotPreviewCard(preview) { decision ->
                if (pendingPreviewConfirmation.compareAndSet(deferred, null)) {
                    deferred.complete(decision)
                }
                detachCopilotPanel()
            }
            if (!attachCopilotPanel(panel, "PicoCU Copilot Preview")) {
                if (pendingPreviewConfirmation.compareAndSet(deferred, null)) {
                    deferred.complete(PreviewConfirmation.Cancelled)
                }
            }
        }
        if (!posted) {
            if (pendingPreviewConfirmation.compareAndSet(deferred, null)) {
                deferred.complete(PreviewConfirmation.Cancelled)
            }
            return PreviewConfirmation.Cancelled
        }
        return try {
            deferred.await()
        } finally {
            if (pendingPreviewConfirmation.compareAndSet(deferred, null)) {
                lifecycleGate.postIfAlive { detachCopilotPanel() }
            }
        }
    }

    fun showCopilotResultCard(
        title: String,
        status: String,
        body: String,
        showOpenConsole: Boolean = false,
        onOpenConsole: (() -> Unit)? = null,
        onEmergencyStop: (() -> Unit)? = null,
        onClose: (() -> Unit)? = null,
    ) {
        if (lifecycleGate.isDestroyed) return
        if (useSpatialCompanionMode) {
            streamThrottler.reset()
            companionStore.showResult(
                title = title,
                status = status,
                body = body,
                showOpenConsole = showOpenConsole,
                onOpenConsole = onOpenConsole,
                onEmergencyStop = onEmergencyStop,
                onClose = onClose,
            )
            if (!companionStore.companionAttached) {
                if (launchSpatialCompanionActivity()) {
                    copilotBallVisible = true
                }
            }
            return
        }
        lifecycleGate.postIfAlive {
            val panel = buildCopilotResultCard(
                title = title,
                status = status,
                body = body,
                showOpenConsole = showOpenConsole,
                onOpenConsole = onOpenConsole,
                onEmergencyStop = onEmergencyStop,
                onClose = onClose,
            )
            attachCopilotPanel(panel, "PicoCU Copilot Result")
        }
    }

    fun updateCopilotResultCard(
        status: String,
        body: String,
        showOpenConsole: Boolean? = null,
        immediate: Boolean = false,
    ) {
        if (lifecycleGate.isDestroyed) return
        lifecycleGate.postIfAlive {
            streamThrottler.submit(
                status = status,
                body = body,
                showOpenConsole = showOpenConsole,
                immediate = immediate,
            )
        }
    }

    fun showCopilotExtractCard(
        items: List<ExtractedItem>,
        onSelectItem: (ExtractedItem) -> String,
        onClose: (() -> Unit)? = null,
    ) {
        if (lifecycleGate.isDestroyed) return
        if (useSpatialCompanionMode) {
            streamThrottler.reset()
            companionStore.showExtract(items, onSelectItem, onClose)
            if (!companionStore.companionAttached) {
                if (launchSpatialCompanionActivity()) {
                    copilotBallVisible = true
                }
            }
            return
        }
        lifecycleGate.postIfAlive {
            val panel = buildCopilotExtractCard(items, onSelectItem, onClose)
            attachCopilotPanel(panel, "PicoCU Copilot Extract")
        }
    }

    fun showCopilotPresetsCard(
        presets: List<CopilotPreset>,
        onSelectPreset: (CopilotPreset) -> Unit,
        onClose: (() -> Unit)? = null,
    ) {
        if (lifecycleGate.isDestroyed) return
        if (useSpatialCompanionMode) {
            streamThrottler.reset()
            companionStore.showPresets(presets, onSelectPreset, onClose)
            if (!companionStore.companionAttached) {
                if (launchSpatialCompanionActivity()) {
                    copilotBallVisible = true
                }
            }
            return
        }
        lifecycleGate.postIfAlive {
            val panel = buildCopilotPresetsCard(presets, onSelectPreset, onClose)
            attachCopilotPanel(panel, "PicoCU Copilot Presets")
        }
    }

    private fun cancelPendingPreviewConfirmation() {
        pendingPreviewConfirmation.getAndSet(null)?.complete(PreviewConfirmation.Cancelled)
        companionStore.cancelPendingPreview()
    }

    private fun attachCopilotPanel(panel: View, windowTitle: String): Boolean {
        if (lifecycleGate.isDestroyed) return false
        detachCopilotPanel(cancelPreview = false)
        val wm = windowManager ?: return false
        val dm = service.resources.displayMetrics
        val panelWidthPx = dp(COPILOT_PANEL_WIDTH_DP).coerceAtMost((dm.widthPixels - dp(EDGE_MARGIN_DP * 2)).coerceAtLeast(dp(260)))
        val lp = WindowManager.LayoutParams(
            panelWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            COPILOT_PANEL_WINDOW_FLAGS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(78)
            title = windowTitle
        }
        val added = runCatching {
            wm.addView(panel, lp)
            true
        }.onFailure { t ->
            Log.w(TAG, "Copilot panel addView failed: ${t.message}")
        }.getOrDefault(false)
        if (added) {
            copilotPanelView = panel
            copilotPanelLp = lp
        }
        return added
    }

    private fun detachCopilotPanel(cancelPreview: Boolean = true) {
        streamThrottler.reset()
        if (cancelPreview) {
            cancelPendingPreviewConfirmation()
        }
        copilotResultStatusTv = null
        copilotResultBodyTv = null
        copilotResultOpenConsoleBtn = null
        val v = copilotPanelView ?: return
        copilotPanelView = null
        copilotPanelLp = null
        runCatching { windowManager?.removeViewImmediate(v) }
    }

    private fun buildCopilotCardContainer(title: String, subtitle: String? = null): LinearLayout {
        val container = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = SpatialDrawables.glassCard(
                context = service,
                fillColor = SpatialColors.GLASS_OVERLAY_MENU,
                strokeColor = SpatialColors.BORDER_ACCENT,
                radiusDp = SpatialDimens.CARD_RADIUS_DP,
            )
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        container.addView(TextView(service).apply {
            text = title
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(SpatialColors.TEXT_PRIMARY)
        })
        if (!subtitle.isNullOrBlank()) {
            container.addView(TextView(service).apply {
                text = subtitle
                textSize = 12f
                setTextColor(SpatialColors.TEXT_MUTED)
                setPadding(0, dp(3), 0, dp(8))
            })
        }
        return container
    }

    private fun buildCopilotPreviewCard(
        preview: SendPreview,
        onDecision: (PreviewConfirmation) -> Unit,
    ): View {
        val container = buildCopilotCardContainer(
            title = "发送前隐私预览确认",
            subtitle = "目标后端：${preview.backendDisplayName}",
        )
        val infoText = CopilotPreviewFormatter.formatPreviewInfo(preview)
        val scroll = ScrollView(service).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(160),
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(12)
            }
            background = SpatialDrawables.glassSubsurface(service, radiusDp = 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        scroll.addView(TextView(service).apply {
            text = infoText
            textSize = 12f
            setTextColor(SpatialColors.TEXT_SECONDARY)
        })
        container.addView(scroll)

        container.addView(makeMenuButton("确认发送", SpatialButtonTone.PRIMARY) {
            onDecision(PreviewConfirmation.Approved(rememberForSession = false))
        })
        if (!preview.packageName.isNullOrBlank()) {
            container.addView(makeMenuButton("发送并在本应用免确认 5 分钟", SpatialButtonTone.SECONDARY) {
                onDecision(PreviewConfirmation.Approved(rememberForSession = true))
            })
        }
        container.addView(makeMenuButton("取消", SpatialButtonTone.GHOST) {
            onDecision(PreviewConfirmation.Cancelled)
        })
        return container
    }

    private fun buildCopilotResultCard(
        title: String,
        status: String,
        body: String,
        showOpenConsole: Boolean,
        onOpenConsole: (() -> Unit)?,
        onEmergencyStop: (() -> Unit)?,
        onClose: (() -> Unit)?,
    ): View {
        val container = buildCopilotCardContainer(title)
        val statusTv = TextView(service).apply {
            text = status
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(SpatialColors.ACCENT_PRIMARY)
            setPadding(0, dp(4), 0, dp(8))
        }
        copilotResultStatusTv = statusTv
        container.addView(statusTv)

        val scroll = ScrollView(service).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(210),
            ).apply {
                bottomMargin = dp(12)
            }
            background = SpatialDrawables.glassSubsurface(service, radiusDp = 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val bodyTv = TextView(service).apply {
            text = body
            textSize = 13f
            setTextColor(SpatialColors.TEXT_PRIMARY)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        copilotResultBodyTv = bodyTv
        scroll.addView(bodyTv)
        container.addView(scroll)

        val openConsoleBtn = makeMenuButton("打开控制台配置", SpatialButtonTone.PRIMARY) {
            detachCopilotPanel()
            if (onOpenConsole != null) {
                onOpenConsole()
            } else {
                val intent = Intent(service, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { service.startActivity(intent) }
            }
        }.apply {
            visibility = if (showOpenConsole) View.VISIBLE else View.GONE
        }
        copilotResultOpenConsoleBtn = openConsoleBtn
        container.addView(openConsoleBtn)

        val btnRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val stopBtn = SpatialActionButton(service, "急停", SpatialButtonTone.DANGER, radiusDp = 12) {
            onEmergencyStop?.invoke()
            detachCopilotPanel()
        }.apply {
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val closeBtn = SpatialActionButton(service, "关闭", SpatialButtonTone.SECONDARY, radiusDp = 12) {
            onClose?.invoke()
            detachCopilotPanel()
        }.apply {
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnRow.addView(stopBtn)
        btnRow.addView(closeBtn)
        container.addView(btnRow)
        return container
    }

    private fun buildCopilotExtractCard(
        items: List<ExtractedItem>,
        onSelectItem: (ExtractedItem) -> String,
        onClose: (() -> Unit)?,
    ): View {
        val container = buildCopilotCardContainer(
            title = "提取当前窗口代码 / 链接",
            subtitle = "点击条目将通过安全外发队列推向已鉴权电脑（不自动打开或执行）",
        )
        val feedbackTv = TextView(service).apply {
            text = if (items.isEmpty()) "当前脱敏窗口树中未检测到 HTTP/HTTPS 链接、代码或报错堆栈。" else "共提取 ${items.size} 条候选内容："
            textSize = 12f
            setTextColor(SpatialColors.ACCENT_PRIMARY)
            setPadding(0, 0, 0, dp(8))
        }
        container.addView(feedbackTv)

        if (items.isNotEmpty()) {
            val scroll = ScrollView(service).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(220),
                ).apply {
                    bottomMargin = dp(10)
                }
            }
            val listCol = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
            }
            for (item in items.take(12)) {
                val badge = when (item.kind.wireName) {
                    "url" -> "链接 · ${item.host ?: ""}"
                    "error_trace" -> "报错堆栈"
                    else -> "代码片段"
                }
                val preview = item.text.replace('\n', ' ').trim().take(54)
                listCol.addView(
                    makeMenuButton("[$badge] $preview", SpatialButtonTone.SECONDARY) {
                        val msg = onSelectItem(item)
                        feedbackTv.text = msg
                    },
                )
            }
            scroll.addView(listCol)
            container.addView(scroll)
        }

        container.addView(makeMenuButton("关闭", SpatialButtonTone.GHOST) {
            onClose?.invoke()
            detachCopilotPanel()
        })
        return container
    }

    private fun buildCopilotPresetsCard(
        presets: List<CopilotPreset>,
        onSelectPreset: (CopilotPreset) -> Unit,
        onClose: (() -> Unit)?,
    ): View {
        val container = buildCopilotCardContainer(
            title = "随行助手预设提问",
            subtitle = "选择一项即可对当前脱敏窗口发起流式问答（发送前仍经敏感页护栏与预览确认）",
        )
        for (preset in presets.take(8)) {
            container.addView(
                makeMenuButton(preset.title, SpatialButtonTone.PRIMARY) {
                    detachCopilotPanel()
                    onSelectPreset(preset)
                },
            )
        }
        container.addView(makeMenuButton("关闭", SpatialButtonTone.GHOST) {
            onClose?.invoke()
            detachCopilotPanel()
        })
        return container
    }

    private fun makeMenuButton(
        label: String,
        tone: SpatialButtonTone,
        onClick: () -> Unit,
    ): SpatialActionButton = SpatialActionButton(
        context = service,
        label = label,
        tone = tone,
        radiusDp = 12,
        onClick = onClick,
    ).apply {
        textSize = 13.5f
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            bottomMargin = dp(8)
        }
    }

    private fun dp(v: Int): Int = SpatialDrawables.dp(service, v)

    private data class IndicatorStyle(
        val dotColor: Int,
        val borderColor: Int,
        val text: String,
        val btnText: String,
        val btnTone: SpatialButtonTone,
        val cd: String,
    )

    companion object {
        private const val TAG = "PicoCU-Overlay"
        private const val BALL_SIZE_DP = 56
        private const val MENU_WIDTH_DP = 304
        private const val COPILOT_PANEL_WIDTH_DP = 420
        private const val EDGE_MARGIN_DP = 14
        private const val TOP_MARGIN_DP = 64
        private const val BOTTOM_MARGIN_DP = 24

        const val MODE_UNINITIALIZED = "uninitialized"
        const val MODE_SPATIAL_COMPANION = "spatial_companion"
        const val MODE_ACCESSIBILITY_OVERLAY = "accessibility_overlay"
        const val MODE_DEGRADED = "degraded_unavailable"

        /** Copilot floating cards (preview/result/extract/presets) always carry FLAG_SECURE. */
        const val COPILOT_PANEL_WINDOW_FLAGS: Int =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SECURE
    }
}
