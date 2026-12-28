package dev.lethewind.picocu

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.provider.Settings
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import dev.lethewind.picocu.copilot.BackendConfig
import dev.lethewind.picocu.copilot.BackendType
import dev.lethewind.picocu.copilot.CopilotConfigRepository
import dev.lethewind.picocu.copilot.CopilotSessionSnapshot
import dev.lethewind.picocu.copilot.McpBridgeBackend
import dev.lethewind.picocu.ui.Capability
import dev.lethewind.picocu.ui.ConsoleActions
import dev.lethewind.picocu.ui.ConsoleFacts
import dev.lethewind.picocu.ui.ConsolePresenter
import dev.lethewind.picocu.ui.ConsoleSection
import dev.lethewind.picocu.ui.ConsoleView
import dev.lethewind.picocu.ui.SelfTestResult
import dev.lethewind.picocu.ui.SpatialUiLogic
import dev.lethewind.picocu.ui.StatusTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * PicoCU spatial control center. Owns service wiring and side effects; [ConsoleView] owns layout.
 * Nothing handed to the view contains a raw token, secret or private address.
 */
class MainActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var lanAuthManager: LanAuthManager
    private lateinit var localSensitiveGuard: SensitiveScreenGuard
    private lateinit var localCopilotConfigRepo: CopilotConfigRepository
    private lateinit var consoleSecurityPrefs: ConsoleSecurityPreferences
    private lateinit var console: ConsoleView

    private var selectedCopilotType: BackendType = BackendType.OPENAI_COMPATIBLE
    private var allowPlaintextLanHttp: Boolean = false

    private var boundEmergencyManager: EmergencyStopManager? = null
    private val liveSafetyListener: (SafetySnapshot) -> Unit = {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                refreshStatus()
            }
        }
    }

    private val consoleActions = object : ConsoleActions {
        override fun onSectionSelected(section: ConsoleSection) = Unit
        override fun onRefresh() {
            bindLiveSafetyListener()
            refreshStatus()
            showFeedback("状态已刷新", StatusTone.INFO)
        }
        override fun onOpenAccessibilitySettings() = openAccessibilitySettings()
        override fun onOpenInstallSettings() = openUnknownSourcesSettings()
        override fun onToggleEmergencyStop() = toggleEmergencyStop()
        override fun onToggleCompanion() = toggleCopilotBall()
        override fun onToggleConsoleSecure() = toggleConsoleFlagSecure()
        override fun onToggleLan() = toggleLanEnabled()
        override fun onCopyToken() = copyLanToken()
        override fun onRotateToken() = rotateLanToken()
        override fun onRunSelfTest() = runSelfScreenshotTest()
        override fun onSelectBackend(index: Int) = selectCopilotBackendType(BACKEND_TYPES[index])
        override fun onTogglePlaintextLan() {
            allowPlaintextLanHttp = !allowPlaintextLanHttp
            console.copilot.setPlaintextLan(allowPlaintextLanHttp)
        }
        override fun onSaveBackend() = saveCopilotConfig()
        override fun onProbeBackend() = probeCopilotBackend()
        override fun onClearBackend() = clearCopilotConfig()
        override fun onAddBlockEntry() = addBlocklistEntry()
        override fun onRemoveBlockEntry(pattern: String) = removeBlocklistEntry(pattern)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consoleSecurityPrefs = ConsoleSecurityPreferences.fromContext(this)
        // Optional console FLAG_SECURE (default OFF for headset screen recording / casting;
        // secrets are zero-echo & immediately cleared, and remote self.window guard remains active).
        applyConsoleSecureFlag(consoleSecurityPrefs.isConsoleFlagSecureEnabled())
        lanAuthManager = LanAuthManager.fromContext(this)
        lanAuthManager.getOrCreateToken()
        localSensitiveGuard = SensitiveScreenGuard.fromContext(this)
        localCopilotConfigRepo = CopilotConfigRepository.fromContext(this)

        installConsole(SpatialUiLogic.resolveLayoutMode(resolveScreenWidthDp()))
        if (savedInstanceState?.containsKey(STATE_SECTION) == true) {
            restoreDraft(savedInstanceState)
        } else {
            loadBackendIntoForm(activeCopilotConfigRepo().activeBackendConfig())
        }
    }

    /**
     * Builds the shell for [mode]. Spatial containers can report a configuration width that differs
     * from the real window, so the measured width gets the final say.
     */
    private fun installConsole(mode: SpatialUiLogic.DashboardLayoutMode) {
        val view = ConsoleView(this, mode, "v${BuildConfig.VERSION_NAME} · API ${Build.VERSION.SDK_INT}", consoleActions)
        console = view
        view.copilot.baseUrlInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        view.copilot.secretInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        view.security.blocklistInput.apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
            setOnEditorActionListener { _, actionId, _ ->
                (actionId == EditorInfo.IME_ACTION_DONE).also { if (it) addBlocklistEntry() }
            }
        }
        view.addOnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
            val measured = SpatialUiLogic.resolveLayoutMode(((right - left) / resources.displayMetrics.density).toInt())
            if (right > left && measured != view.layoutMode && v === console) {
                v.post { if (v === console && !isDestroyed) rebuildConsole(measured) }
            }
        }
        setContentView(view)
    }

    private fun rebuildConsole(mode: SpatialUiLogic.DashboardLayoutMode) {
        val draft = Bundle().also(::saveDraft)
        installConsole(mode)
        restoreDraft(draft)
        refreshStatus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        saveDraft(outState)
    }

    /** Drafts survive window resizing. The secret field is deliberately left out. */
    private fun saveDraft(out: Bundle) {
        out.putString(STATE_SECTION, console.section.name)
        out.putString(STATE_BASE_URL, console.copilot.baseUrlInput.text?.toString())
        out.putString(STATE_MODEL, console.copilot.modelInput.text?.toString())
        out.putString(STATE_BLOCK_ENTRY, console.security.blocklistInput.text?.toString())
        out.putString(STATE_BACKEND, selectedCopilotType.name)
        out.putBoolean(STATE_PLAINTEXT, allowPlaintextLanHttp)
    }

    private fun restoreDraft(state: Bundle) {
        console.select(ConsoleSection.fromName(state.getString(STATE_SECTION)), animate = false)
        selectCopilotBackendType(BACKEND_TYPES.firstOrNull { it.name == state.getString(STATE_BACKEND) } ?: BackendType.OPENAI_COMPATIBLE)
        allowPlaintextLanHttp = state.getBoolean(STATE_PLAINTEXT)
        console.copilot.setPlaintextLan(allowPlaintextLanHttp)
        console.copilot.baseUrlInput.setText(state.getString(STATE_BASE_URL).orEmpty())
        console.copilot.modelInput.setText(state.getString(STATE_MODEL).orEmpty())
        console.security.blocklistInput.setText(state.getString(STATE_BLOCK_ENTRY).orEmpty())
        updateBaseUrlHint()
    }

    private fun loadBackendIntoForm(config: BackendConfig?) {
        selectCopilotBackendType(config?.type ?: BackendType.OPENAI_COMPATIBLE)
        allowPlaintextLanHttp = config?.allowPlaintextLan ?: false
        console.copilot.setPlaintextLan(allowPlaintextLanHttp)
        // A saved private-network address is never echoed; leaving the field blank keeps it.
        console.copilot.baseUrlInput.setText(config?.baseUrl?.takeUnless(SpatialUiLogic::containsPrivateHost).orEmpty())
        console.copilot.modelInput.setText(config?.model ?: config?.toolName ?: "")
    }

    /** The stored private address that a blank URL field stands for, if the backend type still matches. */
    private fun hiddenPrivateBaseUrl(): String? = activeCopilotConfigRepo().activeBackendConfig()
        ?.takeIf { it.type == selectedCopilotType }
        ?.baseUrl
        ?.takeIf(SpatialUiLogic::containsPrivateHost)

    private fun updateBaseUrlHint() {
        console.copilot.baseUrlInput.hint =
            if (hiddenPrivateBaseUrl() != null) "已保存内网地址，留空则保留" else "Base URL，以 https:// 开头"
    }

    override fun onResume() {
        super.onResume()
        bindLiveSafetyListener()
        refreshStatus()
    }

    override fun onPause() {
        unbindLiveSafetyListener()
        super.onPause()
    }

    override fun onDestroy() {
        unbindLiveSafetyListener()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun bindLiveSafetyListener() {
        unbindLiveSafetyListener()
        val mgr = PicoAccessibilityService.activeInstance?.emergencyStopManager ?: return
        mgr.addListener(liveSafetyListener)
        boundEmergencyManager = mgr
    }

    private fun unbindLiveSafetyListener() {
        boundEmergencyManager?.removeListener(liveSafetyListener)
        boundEmergencyManager = null
    }

    private fun openAccessibilitySettings() {
        runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .onFailure {
                showFeedback("无法直接跳转无障碍设置：${it.message}", StatusTone.WARNING)
            }
    }

    private fun openUnknownSourcesSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(intent) }
            .onFailure {
                showFeedback("无法直接打开未知来源设置：${it.message}", StatusTone.WARNING)
            }
    }

    private fun toggleEmergencyStop() {
        val svc = PicoAccessibilityService.activeInstance
        if (svc == null) {
            showFeedback("请先开启无障碍服务「PicoCU 空间测试助手」。", StatusTone.WARNING)
            return
        }
        if (svc.emergencyStopManager.isStopped) {
            svc.emergencyStopManager.resume("MAIN_ACTIVITY", "LOCAL_HEADSET_UI")
            showFeedback("已恢复遥控，外部请求重新放行。", StatusTone.ACTIVE)
        } else {
            svc.emergencyStopManager.emergencyStop(
                StopReason.MAIN_ACTIVITY,
                "Triggered from PicoCU MainActivity",
            )
            showFeedback("已急停锁定，所有外部操作已阻断。", StatusTone.DANGER)
        }
        refreshStatus()
    }

    private fun toggleCopilotBall() {
        val svc = PicoAccessibilityService.activeInstance
        if (svc == null) {
            showFeedback("请先开启无障碍服务，再打开随行助手。", StatusTone.WARNING)
            return
        }
        val next = !svc.overlayController.copilotBallVisible
        svc.overlayController.setCopilotBallVisible(next)
        val isSpatial = svc.overlayController.isSpatialCompanionMode
        showFeedback(
            when {
                isSpatial && next -> "已打开伴随窗，可停放在其他应用旁边。"
                isSpatial && !next -> "已关闭伴随窗。"
                next -> "已显示悬浮球，可拖动停靠。"
                else -> "已隐藏悬浮球。"
            },
            StatusTone.INFO,
        )
        refreshStatus()
    }

    private fun applyConsoleSecureFlag(enabled: Boolean) {
        if (enabled) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun toggleConsoleFlagSecure() {
        val next = !consoleSecurityPrefs.isConsoleFlagSecureEnabled()
        consoleSecurityPrefs.setConsoleFlagSecureEnabled(next)
        applyConsoleSecureFlag(next)
        showFeedback(
            if (next) {
                "已开启控制台防截屏，录屏与投屏将看不到此窗口。"
            } else {
                "已关闭控制台防截屏。密钥仍不回显，发送预览仍禁止截屏。"
            },
            if (next) StatusTone.WARNING else StatusTone.INFO,
        )
        refreshStatus()
    }

    private fun toggleLanEnabled() {
        val next = !lanAuthManager.isLanEnabled()
        val svc = PicoAccessibilityService.activeInstance
        if (svc != null) {
            svc.setLanEnabled(next)
        } else {
            lanAuthManager.setLanEnabled(next)
        }
        showFeedback(
            if (next) {
                "已开启局域网直连，端口 :${LanAuthManager.LAN_PORT}。"
            } else {
                "已关闭局域网直连，仅保留本机通道 :${LocalHttpServer.DEFAULT_PORT}。"
            },
            if (next) StatusTone.ACTIVE else StatusTone.NEUTRAL,
        )
        refreshStatus()
    }

    private fun copyLanToken() {
        val token = PicoAccessibilityService.activeInstance?.lanAuthManager?.getOrCreateToken()
            ?: lanAuthManager.getOrCreateToken()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = ClipData.newPlainText("PicoCU LAN Token", token)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        cm?.setPrimaryClip(clip)
        showFeedback(
            "已复制访问凭据 ${SpatialUiLogic.maskTokenPreview(token)}，并标记为敏感内容。",
            StatusTone.INFO,
        )
    }

    private fun rotateLanToken() {
        val svc = PicoAccessibilityService.activeInstance
        val newToken = svc?.rotateLanToken() ?: lanAuthManager.rotateToken()
        showFeedback(
            "已轮换为 ${SpatialUiLogic.maskTokenPreview(newToken)}，请在电脑端更新凭据。",
            StatusTone.WARNING,
        )
        refreshStatus()
    }

    private fun activeSensitiveGuard(): SensitiveScreenGuard =
        PicoAccessibilityService.activeInstance?.sensitiveScreenGuard ?: localSensitiveGuard

    private fun activeCopilotConfigRepo(): CopilotConfigRepository =
        PicoAccessibilityService.activeInstance?.copilotConfigRepo ?: localCopilotConfigRepo

    private fun selectCopilotBackendType(type: BackendType) {
        selectedCopilotType = type
        console.copilot.setBackendSelection(
            BACKEND_TYPES.indexOf(type),
            when (type) {
                BackendType.OPENAI_COMPATIBLE -> "Model 名称，必填"
                BackendType.WEBHOOK -> "备注名，可不填"
                BackendType.MCP_HTTP -> "工具名，默认 ${McpBridgeBackend.DEFAULT_TOOL_NAME}"
            },
        )
        updateBaseUrlHint()
    }

    private fun saveCopilotConfig() {
        val baseUrl = console.copilot.baseUrlInput.text?.toString().orEmpty().trim()
            .ifEmpty { hiddenPrivateBaseUrl().orEmpty() }
        val modelOrTool = console.copilot.modelInput.text?.toString().orEmpty().trim()
        val secretRaw = console.copilot.secretInput.text?.toString().orEmpty()
        val type = selectedCopilotType
        val allowLan = allowPlaintextLanHttp
        val repo = activeCopilotConfigRepo()

        console.copilot.setResult("正在校验地址并加密保存…")
        uiScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    repo.saveBackend(
                        type = type,
                        baseUrl = baseUrl,
                        modelOrToolName = modelOrTool.ifEmpty { null },
                        allowPlaintextLan = allowLan,
                        secretPlaintext = secretRaw.ifBlank { null },
                    )
                }
                when (result) {
                    is CopilotConfigRepository.SaveResult.Saved -> {
                        PicoAccessibilityService.activeInstance?.onCopilotConfigChanged()
                        val secNote = when {
                            result.secretUpdated -> "密钥已由 Android Keystore 加密保存。"
                            result.secretCleared -> "后端地址已变更，旧密钥已清除，请填写新密钥。"
                            else -> "配置已更新。"
                        }
                        loadBackendIntoForm(result.config)
                        console.copilot.setResult("已保存：${result.config.displayName} · $secNote")
                        showFeedback("随行助手配置已保存（${CopilotConfigRepository.typeLabel(result.config.type)}）。", StatusTone.ACTIVE)
                    }
                    is CopilotConfigRepository.SaveResult.Invalid -> {
                        console.copilot.setResult("校验未通过：${result.reason}")
                        showFeedback("保存失败：${result.reason}", StatusTone.WARNING)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val errName = t.javaClass.simpleName
                console.copilot.setResult("保存失败，密钥库或存储异常（$errName），请重试。")
                showFeedback("保存失败：$errName", StatusTone.DANGER)
            } finally {
                // Clear plaintext secret input immediately regardless of outcome
                console.copilot.secretInput.setText("")
                refreshStatus()
            }
        }
    }

    private fun probeCopilotBackend() {
        val repo = activeCopilotConfigRepo()
        console.copilot.setResult("正在测试连通性，不会上传屏幕内容…")
        uiScope.launch {
            try {
                val probe = withContext(Dispatchers.IO) {
                    repo.probeActiveBackend()
                }
                if (probe.ok) {
                    val codePart = probe.statusCode?.let { "HTTP $it · " } ?: ""
                    console.copilot.setResult("连通性正常 · ${codePart}延迟 ${probe.latencyMs} ms${probe.detail?.let { " · $it" } ?: ""}")
                    showFeedback("后端连通正常，延迟 ${probe.latencyMs} ms。", StatusTone.ACTIVE)
                } else {
                    val errCode = probe.errorCode?.name ?: "ERROR"
                    val codePart = probe.statusCode?.let { "HTTP $it · " } ?: ""
                    console.copilot.setResult("连通性失败 ($errCode) · ${codePart}${probe.detail ?: "请检查地址、网络与密钥"}")
                    showFeedback("后端连通失败：$errCode", StatusTone.DANGER)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                console.copilot.setResult("连通性测试异常：${t.javaClass.simpleName}")
                showFeedback("连通性测试异常：${t.javaClass.simpleName}", StatusTone.DANGER)
            } finally {
                refreshStatus()
            }
        }
    }

    private fun clearCopilotConfig() {
        val repo = activeCopilotConfigRepo()
        runCatching { repo.clearConfig() }
        if (repo !== localCopilotConfigRepo) {
            runCatching { localCopilotConfigRepo.clearConfig() }
        }
        PicoAccessibilityService.activeInstance?.onCopilotConfigChanged()
        console.copilot.baseUrlInput.setText("")
        console.copilot.modelInput.setText("")
        console.copilot.secretInput.setText("")
        allowPlaintextLanHttp = false
        selectCopilotBackendType(BackendType.OPENAI_COMPATIBLE)
        console.copilot.setPlaintextLan(allowPlaintextLanHttp)
        console.copilot.setResult("已清空后端配置与加密密钥。")
        showFeedback("已清空后端配置与加密密钥。", StatusTone.NEUTRAL)
        refreshStatus()
    }

    private fun addBlocklistEntry() {
        val raw = console.security.blocklistInput.text?.toString().orEmpty()
        when (val validation = SpatialUiLogic.validateBlocklistPattern(raw, packageName)) {
            is SpatialUiLogic.BlocklistValidation.Invalid -> {
                showFeedback(validation.reason, StatusTone.WARNING)
            }
            is SpatialUiLogic.BlocklistValidation.Valid -> {
                val guard = activeSensitiveGuard()
                guard.addUserBlockedPackage(validation.normalized)
                if (guard !== localSensitiveGuard) {
                    // Keep fallback instance synchronized in case service disconnects later
                    localSensitiveGuard.addUserBlockedPackage(validation.normalized)
                }
                console.security.blocklistInput.setText("")
                showFeedback("已将「${validation.normalized}」加入屏蔽名单。", StatusTone.ACTIVE)
                refreshStatus()
            }
        }
    }

    private fun removeBlocklistEntry(pattern: String) {
        val guard = activeSensitiveGuard()
        guard.removeUserBlockedPackage(pattern)
        if (guard !== localSensitiveGuard) {
            localSensitiveGuard.removeUserBlockedPackage(pattern)
        }
        showFeedback("已从屏蔽名单移除「$pattern」。", StatusTone.NEUTRAL)
        refreshStatus()
    }

    private fun refreshStatus() {
        val svc = PicoAccessibilityService.activeInstance
        val consoleSecure = consoleSecurityPrefs.isConsoleFlagSecureEnabled()
        applyConsoleSecureFlag(consoleSecure)
        console.render(collectFacts(svc, consoleSecure))
    }

    /** Reduces live service state to display facts; the token is masked and addresses become a count here. */
    private fun collectFacts(svc: PicoAccessibilityService?, consoleSecure: Boolean): ConsoleFacts {
        val rawToken = svc?.lanAuthManager?.getOrCreateToken() ?: lanAuthManager.getOrCreateToken()
        val repo = activeCopilotConfigRepo()
        val activeBackend = repo.activeBackendConfig()
        val copilotSnapshot = svc?.copilotOrchestrator?.currentSessionSnapshot()
        val copilotCaps = if (activeBackend != null) {
            listOf(
                Capability("多模态看图", activeBackend.supportsImage),
                Capability("流式输出", activeBackend.supportsStreaming),
                Capability("多轮记忆", true),
            )
        } else {
            emptyList()
        }
        val base = ConsoleFacts(
            lanEnabled = lanAuthManager.isLanEnabled(),
            privateInterfaceCount = LanAuthManager.getLocalRfc1918Addresses().size,
            maskedToken = SpatialUiLogic.maskTokenPreview(rawToken),
            canInstallPackages = runCatching { packageManager.canRequestPackageInstalls() }.getOrDefault(false),
            backendTypeLabel = activeBackend?.let { CopilotConfigRepository.typeLabel(it.type) },
            hasSecret = repo.hasStoredSecret(),
            outboxCount = svc?.clipboardOutbox?.pendingCount() ?: 0,
            copilotHistoryTurns = copilotSnapshot?.turns?.size ?: 0,
            copilotMaxHistoryTurns = copilotSnapshot?.maxTurns ?: CopilotSessionSnapshot.DEFAULT_MAX_HISTORY_TURNS,
            copilotCapabilities = copilotCaps,
            consoleSecure = consoleSecure,
            blockedPatterns = SpatialUiLogic.sortBlocklist(activeSensitiveGuard().getUserConfig().blockedPackages),
        )
        if (svc == null) {
            return base.copy(
                spatialMode = SpatialPlatformDetector.isPicoSpatialOs(),
                capabilities = listOf(
                    Capability("本机通道", false),
                    Capability("诊断桥", false),
                    Capability("局域网", false),
                    Capability("窗口截屏", Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
                    Capability("全屏截屏", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R),
                    Capability("手势注入", false),
                ),
            )
        }
        val health = svc.getHealth()
        val safety = svc.getSafetyStatus()
        val (rows, folded) = ConsolePresenter.windowRows(svc.treeExtractor.getWindows(svc), packageName)
        return base.copy(
            serviceConnected = health.serviceConnected,
            windowReadDegraded = health.healthStatus == "degraded",
            controlState = safety.controlState,
            emergencyStopped = safety.emergencyStopped,
            epoch = safety.epoch,
            sensitiveRuleId = if (safety.sensitiveBlocked) safety.sensitiveRuleId ?: "sensitive" else null,
            lanRunning = svc.isLanRunning,
            visibleWindowCount = health.windowCount,
            windows = rows,
            foldedWindowCount = folded,
            spatialMode = safety.overlayMode == SafetyOverlayController.MODE_SPATIAL_COMPANION,
            companionOpen = safety.copilotBallVisible,
            capabilities = listOf(
                Capability("本机通道", true),
                Capability("诊断桥", true),
                Capability("局域网", health.lanEnabled),
                Capability("自动发现", svc.isDiscoveryRunning || svc.isNsdRegistered),
                Capability("窗口截屏", health.canTakeWindowScreenshot),
                Capability("全屏截屏", health.canTakeDisplayScreenshot),
                Capability("手势注入", health.canPerformGestures),
            ),
        )
    }

    private fun runSelfScreenshotTest() {
        val svc = PicoAccessibilityService.activeInstance
        if (svc == null) {
            showFeedback("请先开启无障碍服务「PicoCU 空间测试助手」。", StatusTone.WARNING)
            return
        }
        showSelfTest(SelfTestResult("采集中", "正在截屏自测…", "正在截屏自测…", StatusTone.INFO))

        uiScope.launch {
            val activeWin = svc.treeExtractor.selectTargetWindow(svc)
            val outcome = withContext(Dispatchers.IO) {
                svc.screenshotCapture.capture(
                    service = svc,
                    mode = "auto",
                    windowId = activeWin?.id,
                    format = "png",
                )
            }
            when (outcome) {
                is ScreenshotOutcome.Success -> {
                    val p = outcome.payload
                    val kb = (p.bytes.size / 1024).coerceAtLeast(1)
                    val size = "${p.width}×${p.height}"
                    showSelfTest(
                        SelfTestResult(
                            mode = p.modeUsed,
                            detail = "自测通过，窗口 #${p.windowId ?: "-"}" + (p.fallbackNote?.let { "\n回退说明：$it" } ?: ""),
                            summary = "自测通过 · $size · ${p.durationMs} ms",
                            tone = StatusTone.ACTIVE,
                            resolution = size,
                            duration = "${p.durationMs} ms",
                            bytes = "$kb KB",
                        ),
                    )
                    showFeedback("截屏自测通过，耗时 ${p.durationMs} ms。", StatusTone.ACTIVE)
                }
                is ScreenshotOutcome.SensitiveBlocked -> {
                    showSelfTest(
                        SelfTestResult("已拦截", "敏感页护栏拦截了本次自测（${outcome.ruleId}）：${outcome.error}", "自测被敏感页护栏拦截", StatusTone.WARNING),
                    )
                    showFeedback("敏感页护栏拦截了本次自测（${outcome.ruleId}）。", StatusTone.WARNING)
                }
                is ScreenshotOutcome.InvalidRequest -> {
                    showSelfTest(
                        SelfTestResult("参数无效", "自测参数无效（${outcome.errorCode}）：${outcome.error}", "自测参数无效", StatusTone.WARNING),
                    )
                    showFeedback("截屏自测参数无效：${outcome.errorCode}", StatusTone.WARNING)
                }
                is ScreenshotOutcome.Failure -> {
                    showSelfTest(
                        SelfTestResult("失败", "自测失败（code=${outcome.code}）：${outcome.error}", "自测失败（code=${outcome.code}）", StatusTone.DANGER),
                    )
                    showFeedback("截屏自测失败（code=${outcome.code}）。", StatusTone.DANGER)
                }
            }
            refreshStatus()
        }
    }

    private fun showSelfTest(result: SelfTestResult) {
        console.diagnostics.setSelfTest(result)
        console.overview.setSelfTestSummary(result.summary)
    }

    private fun showFeedback(message: String, tone: StatusTone) {
        console.showToast(SpatialUiLogic.redactPrivateHosts(message), tone)
    }

    private fun resolveScreenWidthDp(): Int {
        val cfgDp = resources.configuration.screenWidthDp
        if (cfgDp > 0) return cfgDp
        val dm = resources.displayMetrics
        return if (dm.density > 0f) (dm.widthPixels / dm.density).toInt() else 0
    }

    private companion object {
        /** Order matches the segmented control in the copilot page. */
        val BACKEND_TYPES = listOf(BackendType.OPENAI_COMPATIBLE, BackendType.WEBHOOK, BackendType.MCP_HTTP)

        const val STATE_SECTION = "console.section"
        const val STATE_BASE_URL = "console.copilot.base_url"
        const val STATE_MODEL = "console.copilot.model"
        const val STATE_BACKEND = "console.copilot.backend"
        const val STATE_PLAINTEXT = "console.copilot.plaintext_lan"
        const val STATE_BLOCK_ENTRY = "console.security.block_entry"
    }
}
