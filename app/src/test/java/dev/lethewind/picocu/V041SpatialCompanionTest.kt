package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityWindowInfo
import dev.lethewind.picocu.copilot.ClipboardOutbox
import dev.lethewind.picocu.copilot.CopilotPresets
import dev.lethewind.picocu.copilot.EnqueueResult
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.ExtractedItemKind
import dev.lethewind.picocu.copilot.PreviewConfirmation
import dev.lethewind.picocu.copilot.ScreenExtractor
import dev.lethewind.picocu.copilot.SendPreview
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit test suite for PicoCU v0.4.1 PICO OS 6.4 Spatial Companion Window,
 * self-excluding side-by-side target selection, optional MainActivity FLAG_SECURE,
 * and companion extract/stop/preview flows.
 */
class V041SpatialCompanionTest {

    private fun win(
        id: Int,
        pkg: String,
        title: String? = null,
        active: Boolean = false,
        focused: Boolean = false,
        layer: Int = 1,
        type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
        hasRoot: Boolean = true,
        width: Int = 1200,
        height: Int = 800,
    ): WindowSnapshot = WindowSnapshot(
        id = id,
        title = title,
        packageName = pkg,
        type = type,
        typeName = if (type == AccessibilityWindowInfo.TYPE_APPLICATION) "APPLICATION" else "OTHER",
        layer = layer,
        displayId = 0,
        active = active,
        focused = focused,
        accessibilityFocused = false,
        pictureInPicture = false,
        hasRoot = hasRoot,
        bounds = BoundsDto(0, 0, width, height),
    )

    @Test
    fun platformDetectorSelectsSpatialCompanionOnPicoOsAndOverlayOnStandardAndroid() {
        // 1. PICO OS 6.x spatial headset (vendor / capability detection)
        val picoHeadset = SpatialPlatformDetector.PlatformSignals(
            manufacturer = "Pico",
            brand = "Pico",
            model = "PICO XR",
            device = "pico_xr",
            board = "pico_xr",
            sdkInt = 36,
            spatialBuildPlatform = false,
            hasSpatialContainerManager = false,
        )
        assertTrue(SpatialPlatformDetector.isPicoSpatialOs(picoHeadset))
        assertEquals(
            SafetyOverlayController.MODE_SPATIAL_COMPANION,
            SpatialPlatformDetector.resolveOverlayMode(picoHeadset),
        )

        // 2. Spatial framework class present on classpath
        val viaSpatialContainer = SpatialPlatformDetector.PlatformSignals(
            manufacturer = "Unknown",
            hasSpatialContainerManager = true,
        )
        assertTrue(SpatialPlatformDetector.isPicoSpatialOs(viaSpatialContainer))
        assertEquals(
            SafetyOverlayController.MODE_SPATIAL_COMPANION,
            SpatialPlatformDetector.resolveOverlayMode(viaSpatialContainer),
        )

        // 3. SpatialBuild.isSpatialPlatform() == true
        val viaSpatialBuild = SpatialPlatformDetector.PlatformSignals(
            manufacturer = "Unknown",
            spatialBuildPlatform = true,
        )
        assertTrue(SpatialPlatformDetector.isPicoSpatialOs(viaSpatialBuild))

        // 4. Standard Android emulator / phone -> retains TYPE_ACCESSIBILITY_OVERLAY fallback
        val emulator = SpatialPlatformDetector.PlatformSignals(
            manufacturer = "Google",
            brand = "google",
            model = "sdk_gphone64_x86_64",
            device = "emu64xa",
            board = "goldfish_x86_64",
            sdkInt = 35,
            spatialBuildPlatform = false,
            hasSpatialContainerManager = false,
        )
        assertFalse(SpatialPlatformDetector.isPicoSpatialOs(emulator))
        assertEquals(
            SafetyOverlayController.MODE_ACCESSIBILITY_OVERLAY,
            SpatialPlatformDetector.resolveOverlayMode(emulator),
        )
    }

    @Test
    fun targetWindowSelectorSkipsFocusedCompanionWindowAndLocksSideBySideThirdPartyApp() {
        // Real PICO OS 6.4 multi-window topology:
        // Companion window (dev.lethewind.picocu) holds focus because wearer just tapped "看眼前窗口"
        // while BiliSpace, SystemUI Dock, SpaceLauncher, and Caption bar coexist in XR space.
        val windows = listOf(
            win(id = 301, pkg = "dev.lethewind.picocu", title = "PicoCU 随行助手", active = true, focused = true, layer = 5, width = 840, height = 1120),
            win(id = 224, pkg = "com.picoxr.systemui", title = null, active = false, focused = false, layer = 4, width = 600, height = 208),
            win(id = 11, pkg = "com.picoxr.systemui", title = "SpatialSystemUI", active = false, focused = false, layer = 3, width = 2856, height = 296),
            win(id = 1, pkg = "com.picoxr.launcher", title = "SpaceLauncher", active = false, focused = false, layer = 2, width = 2560, height = 1440),
            win(id = 226, pkg = "dev.lethewind.bilispace", title = "哔哩空间", active = false, focused = false, layer = 1, width = 2640, height = 1600),
        )

        val selected = TargetWindowSelector.selectTargetWindow(
            windows = windows,
            ownPackage = "dev.lethewind.picocu",
            excludeOwnWindow = true,
        )
        assertNotNull("Must find side-by-side BiliSpace window", selected)
        assertEquals(226, selected!!.id)
        assertEquals("dev.lethewind.bilispace", selected.packageName)

        // With two third-party apps open side-by-side, recentTargetWindowId deterministically selects the recently used app
        val multiThirdParty = windows + win(
            id = 240,
            pkg = "com.example.docs",
            title = "Docs",
            active = false,
            focused = false,
            layer = 3,
            width = 2400,
            height = 1500,
        )
        val pickedRecentById = TargetWindowSelector.selectTargetWindow(
            windows = multiThirdParty,
            ownPackage = "dev.lethewind.picocu",
            recentTargetWindowId = 226,
            recentTargetPackage = "dev.lethewind.bilispace",
            excludeOwnWindow = true,
        )
        assertEquals(226, pickedRecentById?.id)
        assertEquals("dev.lethewind.bilispace", pickedRecentById?.packageName)

        // When recent windowId changed (recreated activity) but package matches, recentTargetPackage still wins
        val pickedRecentByPkg = TargetWindowSelector.selectTargetWindow(
            windows = multiThirdParty,
            ownPackage = "dev.lethewind.picocu",
            recentTargetWindowId = 999,
            recentTargetPackage = "dev.lethewind.bilispace",
            excludeOwnWindow = true,
        )
        assertEquals(226, pickedRecentByPkg?.id)

        // When ONLY PicoCU own window is open: excludeOwnWindow=true returns null (never self-targets)
        val onlyOwn = listOf(
            win(id = 301, pkg = "dev.lethewind.picocu", title = "PicoCU 随行助手", active = true, focused = true),
        )
        assertNull(
            "Copilot target selection must never fall back to dev.lethewind.picocu",
            TargetWindowSelector.selectTargetWindow(onlyOwn, excludeOwnWindow = true),
        )
        assertEquals(
            301,
            TargetWindowSelector.selectTargetWindow(onlyOwn, excludeOwnWindow = false)?.id,
        )

        // Explicit windowId/pkg pointing at own window with excludeOwnWindow=true is also rejected
        assertNull(TargetWindowSelector.selectTargetWindow(windows, windowId = 301, excludeOwnWindow = true))
        assertNull(TargetWindowSelector.selectTargetWindow(windows, pkg = "dev.lethewind.picocu", excludeOwnWindow = true))
    }

    @Test
    fun mainActivityFlagSecurePreferenceDefaultsOffPersistsToggleAndKeepsGuardsIntact() {
        val backingStore = InMemorySafetyStore()
        val prefs = ConsoleSecurityPreferences(backingStore)

        // 1. Defaults to false so headset wearers can record/cast the Spatial Glass Console UI
        assertFalse(
            "MainActivity FLAG_SECURE must default to false",
            prefs.isConsoleFlagSecureEnabled(),
        )

        // 2. Enabling persists immediately across fresh ConsoleSecurityPreferences instances
        assertTrue(prefs.setConsoleFlagSecureEnabled(true))
        assertTrue(ConsoleSecurityPreferences(backingStore).isConsoleFlagSecureEnabled())

        // 3. Disabling clears immediately
        assertFalse(prefs.setConsoleFlagSecureEnabled(false))
        assertFalse(ConsoleSecurityPreferences(backingStore).isConsoleFlagSecureEnabled())

        // 4. CompanionSecureFlagPolicy: sensitive preview card ALWAYS forces FLAG_SECURE even when console switch is off!
        val idleState = CompanionUiState(panelMode = CompanionPanelMode.IDLE)
        val previewState = CompanionUiState(panelMode = CompanionPanelMode.PREVIEW_CONFIRM)
        val resultState = CompanionUiState(panelMode = CompanionPanelMode.STREAMING_RESULT)

        assertFalse(CompanionSecureFlagPolicy.shouldApplyFlagSecure(idleState, consoleFlagSecureEnabled = false))
        assertFalse(CompanionSecureFlagPolicy.shouldApplyFlagSecure(resultState, consoleFlagSecureEnabled = false))
        assertTrue(
            "Sensitive preview confirmation card MUST enforce FLAG_SECURE even when console FLAG_SECURE is off",
            CompanionSecureFlagPolicy.shouldApplyFlagSecure(previewState, consoleFlagSecureEnabled = false),
        )
        assertTrue(CompanionSecureFlagPolicy.shouldApplyFlagSecure(idleState, consoleFlagSecureEnabled = true))

        // 5. Remote self.window SensitiveScreenGuard remains strictly enforced regardless of console FLAG_SECURE toggle
        val guard = SensitiveScreenGuard(store = InMemorySafetyStore())
        val ownWin = WindowFacts(windowId = 50, packageName = DeviceFacts.DEFAULT_OWN_PACKAGE, title = "PicoCU")
        val verdict = guard.evaluate(
            GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 50, targetPackage = DeviceFacts.DEFAULT_OWN_PACKAGE),
            listOf(ownWin),
            DeviceFacts(),
        )
        assertTrue("Remote self.window guard must remain Deny", verdict is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_SELF_WINDOW, (verdict as GuardVerdict.Deny).ruleId)

        // 6. Verify MainActivity applies FLAG_SECURE via toggle helper (both addFlags & clearFlags)
        val mainSource = locateProjectFile("app/src/main/java/dev/lethewind/picocu/MainActivity.kt")
            .readText(StandardCharsets.UTF_8)
        assertTrue(mainSource.contains("ConsoleSecurityPreferences"))
        assertTrue(mainSource.contains("window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)"))
        assertTrue(mainSource.contains("window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)"))
        assertTrue(mainSource.contains("toggleConsoleFlagSecure"))
    }

    @Test
    fun companionStorePreviewExtractStreamingExpandCollapseAndEmergencyStopLifecycle() = runBlocking {
        val store = CopilotCompanionStore()
        store.markCompanionAttached(true)
        assertTrue(store.companionAttached)
        assertFalse(store.snapshot().expanded)

        // Expand / collapse toggle
        assertTrue(store.toggleExpanded())
        assertTrue(store.snapshot().expanded)
        assertFalse(store.toggleExpanded())
        assertFalse(store.snapshot().expanded)

        // Privacy preview confirmation: approve path
        val preview = SendPreview(
            windowId = 226,
            backendId = "openai-primary",
            backendDisplayName = "My OpenAI",
            packageName = "dev.lethewind.bilispace",
            appLabel = "哔哩空间",
            prompt = "解释当前页面",
            sanitizedText = "热榜视频标题",
            imageSummary = "image/jpeg (1280x720, 42000 bytes)",
        )
        val deferred1 = store.beginPreviewConfirmation(preview)
        assertEquals(CompanionPanelMode.PREVIEW_CONFIRM, store.snapshot().panelMode)
        assertTrue(store.snapshot().expanded)
        store.submitPreviewDecision(PreviewConfirmation.Approved(rememberForSession = true))
        val decision1 = deferred1.await()
        assertEquals(PreviewConfirmation.Approved(rememberForSession = true), decision1)
        assertEquals(CompanionPanelMode.IDLE, store.snapshot().panelMode)

        // Fail-closed: closing / detaching companion while preview is pending MUST cancel
        val deferred2 = store.beginPreviewConfirmation(preview)
        store.requestClose()
        assertEquals(PreviewConfirmation.Cancelled, deferred2.await())
        assertTrue(store.snapshot().closeRequested)
        store.clearCloseRequest()
        assertFalse(store.snapshot().closeRequested)

        // Streaming result & emergency stop callback
        val stopFired = AtomicBoolean(false)
        store.showResult(
            title = "看眼前窗口",
            status = "流式回答中…",
            body = "第一段",
            onEmergencyStop = { stopFired.set(true) },
        )
        assertEquals(CompanionPanelMode.STREAMING_RESULT, store.snapshot().panelMode)
        store.updateResult(status = "回答完成", body = "第一段 + 完整回答")
        assertEquals("回答完成", store.snapshot().statusText)
        assertEquals("第一段 + 完整回答", store.snapshot().bodyText)
        store.invokeEmergencyStop()
        assertTrue(stopFired.get())

        // Presets selection callback
        val chosenPreset = AtomicReference<String?>(null)
        store.showPresets(CopilotPresets.DEFAULTS, onSelectPreset = { chosenPreset.set(it.id) })
        assertEquals(CompanionPanelMode.PRESETS, store.snapshot().panelMode)
        store.selectPreset(CopilotPresets.EXPLAIN_PAGE)
        assertEquals(CopilotPresets.EXPLAIN_PAGE.id, chosenPreset.get())
        assertEquals(CompanionPanelMode.IDLE, store.snapshot().panelMode)
    }

    @Test
    fun companionFocusedExtractEndToEndSkipsSelfProbesFlagSecureAndEnqueuesToOutbox() = runBlocking {
        val store = CopilotCompanionStore().apply { markCompanionAttached(true) }
        val outbox = ClipboardOutbox()
        val emergencyStop = EmergencyStopManager(lingerMs = 0L)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val nextProbeResult = AtomicReference<RawCaptureResult>(RawCaptureResult.Ok(fakeBitmap()))

        val screenshotCapture = ScreenshotCapture(
            sdkIntProvider = { 36 },
            backend = object : ScreenshotCaptureBackend {
                override suspend fun captureWindow(service: AccessibilityService?, windowId: Int): RawCaptureResult =
                    nextProbeResult.get()
                override suspend fun captureDisplay(service: AccessibilityService?, displayId: Int): RawCaptureResult =
                    RawCaptureResult.Err(-99)
                override fun encode(bitmap: Bitmap, format: String, quality: Int, maxWidth: Int?): Triple<ByteArray, String, Pair<Int, Int>> =
                    Triple(byteArrayOf(1, 2, 3, 4), "image/jpeg", 64 to 36)
            },
        )

        val windows = listOf(
            win(id = 400, pkg = "dev.lethewind.picocu", title = "PicoCU 随行助手", active = true, focused = true, layer = 5),
            win(id = 226, pkg = "dev.lethewind.bilispace", title = "哔哩空间", active = false, focused = false, layer = 1),
        )
        val bilispaceTree = TreeSnapshotResponse(
            snapshotId = 12L,
            timestampMs = 1000L,
            totalNodes = 2,
            windows = listOf(
                WindowTreeDto(
                    window = windows[1],
                    nodeCount = 2,
                    root = UiNodeDto(
                        ref = "@1",
                        windowId = 226,
                        packageName = "dev.lethewind.bilispace",
                        text = "查看文档 https://developer.picoxr.com/docs/spatial",
                        bounds = BoundsDto(0, 0, 1000, 200),
                        center = listOf(500, 100),
                    ),
                ),
            ),
        )

        try {
            val extractor = AsyncCopilotExtractor(scope, Dispatchers.Unconfined)

            // 1. Companion holds focus -> skips dev.lethewind.picocu -> probes window 226 -> extracts URL -> enqueues to outbox
            val selectedWin = TargetWindowSelector.selectTargetWindow(windows, excludeOwnWindow = true)
            assertEquals(226, selectedWin?.id)

            extractor.start(
                onLoading = { store.showResult("提取代码 / 链接", "扫描中…", "后台扫描中") },
                collectWork = {
                    CopilotCaptureMapper.extractWithProtectedWindowProbe(
                        windowId = selectedWin!!.id,
                        guardVerdict = GuardVerdict.Allow,
                        runWindowProbe = { winId -> screenshotCapture.captureInternal(null, mode = "window", windowId = winId) },
                        extractItems = { ScreenExtractor.extractFromTree(bilispaceTree) },
                    )
                },
                onGuardDenied = { rule, _ -> throw AssertionError("Unexpected deny: $rule") },
                onResult = { items ->
                    store.showExtract(items, onSelectItem = { item ->
                        val res = outbox.enqueue("host-1", item.kind.wireName, item.text, item.host)
                        assertTrue(res is EnqueueResult.Queued)
                        "已入队 #${(res as EnqueueResult.Queued).item.seq}"
                    })
                },
                onError = { throw it },
            ).join()

            assertEquals(CompanionPanelMode.EXTRACT_ITEMS, store.snapshot().panelMode)
            assertEquals(1, store.snapshot().extractedItems.size)
            assertEquals(ExtractedItemKind.URL, store.snapshot().extractedItems[0].kind)
            assertEquals("https://developer.picoxr.com/docs/spatial", store.snapshot().extractedItems[0].text)

            val feedback = store.selectExtractItem(store.snapshot().extractedItems[0])
            assertTrue(feedback?.contains("已入队 #1") == true)
            assertEquals(1, outbox.pendingCount())

            // 2. If adjacent window turns FLAG_SECURE -> extraction MUST be blocked with window.flag_secure
            nextProbeResult.set(RawCaptureResult.Err(ScreenshotCapture.ERROR_SECURE_WINDOW))
            val deniedRule = AtomicReference<String?>(null)
            extractor.start(
                onLoading = { },
                collectWork = {
                    CopilotCaptureMapper.extractWithProtectedWindowProbe(
                        windowId = selectedWin!!.id,
                        guardVerdict = GuardVerdict.Allow,
                        runWindowProbe = { winId -> screenshotCapture.captureInternal(null, mode = "window", windowId = winId) },
                        extractItems = { throw AssertionError("FLAG_SECURE must block extraction") },
                    )
                },
                onGuardDenied = { rule, _ ->
                    deniedRule.set(rule)
                    store.showResult("提取代码 / 链接", "敏感页护栏已拦截 ($rule)", "禁止提取")
                },
                onResult = { throw AssertionError("Must not deliver results on FLAG_SECURE") },
                onError = { throw it },
            ).join()
            assertEquals("window.flag_secure", deniedRule.get())
            assertTrue(store.snapshot().statusText.contains("window.flag_secure"))

            // 3. Emergency stop closes/locks cleanly
            emergencyStop.emergencyStop(StopReason.COPILOT_BALL, "Triggered from companion")
            assertTrue(emergencyStop.isStopped)
            assertEquals(ControlState.EMERGENCY_STOPPED, emergencyStop.snapshot().state)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun manifestAndGradleDeclareCompactSpatialCompanionActivityAndVersion041() {
        val manifest = locateProjectFile("app/src/main/AndroidManifest.xml").readText(StandardCharsets.UTF_8)
        assertTrue(manifest.contains("""android:name=".CopilotCompanionActivity""""))
        assertTrue(manifest.contains("""android:exported="false""""))
        assertTrue(manifest.contains("""android:launchMode="singleInstance""""))
        assertTrue(manifest.contains("""android:taskAffinity="dev.lethewind.picocu.companion""""))
        assertTrue(manifest.contains("""android:resizeableActivity="true""""))
        assertTrue(manifest.contains("""android:defaultWidth="420dp""""))
        assertTrue(manifest.contains("""android:defaultHeight="560dp""""))
        assertTrue(manifest.contains("""android:name="pico.spatial.windowcontainer.defaultsize""""))
        assertTrue(manifest.contains("""android:value="420x560x0""""))
        assertTrue(manifest.contains("""android:name="pico.spatial.windowcontainer.defaultsize.unit""""))

        val gradle = locateProjectFile("app/build.gradle").readText(StandardCharsets.UTF_8)
        assertTrue("versionCode must be bumped to 8", gradle.contains("versionCode 8"))
        assertTrue("versionName must be bumped to 0.5.0", gradle.contains("""versionName "0.5.0""""))
    }

    private fun fakeBitmap(): Bitmap {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        return unsafe.allocateInstance(Bitmap::class.java) as Bitmap
    }

    private fun locateProjectFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("../..", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate project file '$relativePath' from cwd=${File(".").absolutePath}")
    }
}
