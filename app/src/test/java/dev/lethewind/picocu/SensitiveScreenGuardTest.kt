package dev.lethewind.picocu

import android.graphics.Bitmap
import android.text.InputType
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SensitiveScreenGuardTest {

    private fun appWindow(
        id: Int = 10,
        pkg: String? = "dev.lethewind.bilispace",
        cls: String? = "dev.lethewind.bilispace.MainActivity",
        title: String? = "BiliSpace",
        bounds: BoundsDto = BoundsDto(0, 0, 1200, 900),
        layer: Int = 1,
        nodes: List<NodeFacts> = emptyList(),
        truncated: Boolean = false,
    ) = WindowFacts(
        windowId = id,
        displayId = 0,
        layer = layer,
        type = AccessibilityWindowInfo.TYPE_APPLICATION,
        packageName = pkg,
        className = cls,
        title = title,
        bounds = bounds,
        nodes = nodes,
        truncated = truncated,
    )

    @Test
    fun blocksPasswordAndVisiblePasswordFieldsAndRemembersStickyWindow() {
        val guard = SensitiveScreenGuard()
        val device = DeviceFacts()

        // Hidden password field (isPassword=true)
        val pwdNode = NodeFacts(
            bounds = BoundsDto(100, 100, 500, 160),
            isPassword = true,
            editable = true,
            text = "super-secret-123",
        )
        val pwdWin = appWindow(id = 20, pkg = "com.example.login", nodes = listOf(pwdNode))

        val shotVerdict = guard.evaluate(
            GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 20),
            listOf(pwdWin),
            device,
        )
        assertTrue(shotVerdict is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, (shotVerdict as GuardVerdict.Deny).ruleId)

        val clickVerdict = guard.evaluate(
            GuardRequest(GuardOperation.CLICK, targetWindowId = 20),
            listOf(pwdWin),
            device,
        )
        assertTrue(clickVerdict is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, (clickVerdict as GuardVerdict.Deny).ruleId)

        // Visible password toggled (isPassword becomes false, inputType is VISIBLE_PASSWORD)
        val visiblePwdNode = NodeFacts(
            bounds = BoundsDto(100, 100, 500, 160),
            isPassword = false,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            editable = true,
        )
        assertTrue(SensitiveScreenGuard.isPasswordNode(visiblePwdNode))
        assertTrue(
            SensitiveScreenGuard.isPasswordInputType(
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD,
            ),
        )
        assertTrue(
            SensitiveScreenGuard.isPasswordInputType(
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            ),
        )

        // Even if node flips isPassword=false & inputType=0 in same windowId, sticky memory still protects it
        val toggledWin = appWindow(
            id = 20,
            pkg = "com.example.login",
            nodes = listOf(NodeFacts(bounds = BoundsDto(100, 100, 500, 160), isPassword = false, inputType = 0, editable = true)),
        )
        val stickyVerdict = guard.evaluate(
            GuardRequest(GuardOperation.SCREENSHOT_DISPLAY),
            listOf(toggledWin),
            device,
        )
        assertTrue(stickyVerdict is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, (stickyVerdict as GuardVerdict.Deny).ruleId)

        // Once window 20 closes (absent from windows list), sticky state is pruned
        val cleanWin = appWindow(id = 30, pkg = "dev.lethewind.bilispace")
        val afterClose = guard.evaluate(
            GuardRequest(GuardOperation.SCREENSHOT_DISPLAY),
            listOf(cleanWin),
            device,
        )
        assertEquals(GuardVerdict.Allow, afterClose)
    }

    @Test
    fun detectsOtpFieldsAndBlocksActionsAndScreenshots() {
        val guard = SensitiveScreenGuard()
        val otpNode = NodeFacts(
            bounds = BoundsDto(100, 200, 400, 260),
            editable = true,
            viewId = "com.example.app:id/input_sms_code",
            hint = "请输入短信验证码",
        )
        val win = appWindow(id = 21, pkg = "com.example.app", nodes = listOf(otpNode))

        val v1 = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 21), listOf(win), DeviceFacts())
        assertTrue(v1 is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_OTP_FIELD, (v1 as GuardVerdict.Deny).ruleId)

        val v2 = guard.evaluate(GuardRequest(GuardOperation.SET_TEXT, targetWindowId = 21), listOf(win), DeviceFacts())
        assertTrue(v2 is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_OTP_FIELD, (v2 as GuardVerdict.Deny).ruleId)
    }

    @Test
    fun blocksPaymentPackagesAndCashierWindowsWithoutFalsePositiveOnSingleWeakKeyword() {
        val guard = SensitiveScreenGuard()
        val device = DeviceFacts()

        // 1. Built-in payment package -> Deny screenshot & actions, but allow back/home to leave
        val alipayWin = appWindow(id = 31, pkg = "com.eg.android.AlipayGphone", title = "支付宝")
        val vPayShot = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_DISPLAY), listOf(alipayWin), device)
        assertTrue(vPayShot is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_PACKAGE, (vPayShot as GuardVerdict.Deny).ruleId)

        val vBack = guard.evaluate(GuardRequest(GuardOperation.GLOBAL_BACK_HOME), listOf(alipayWin), device)
        assertEquals(GuardVerdict.Allow, vBack)

        // 2. Strong payment keyword in generic app -> Deny
        val strongPayWin = appWindow(
            id = 32,
            pkg = "com.shop.demo",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 400, 100), text = "请输入支付密码")),
        )
        val vStrong = guard.evaluate(GuardRequest(GuardOperation.CLICK, targetWindowId = 32), listOf(strongPayWin), device)
        assertTrue(vStrong is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_WINDOW, (vStrong as GuardVerdict.Deny).ruleId)

        // 3. Two distinct weak keywords -> Deny
        val twoWeakWin = appWindow(
            id = 33,
            pkg = "com.shop.demo",
            nodes = listOf(
                NodeFacts(BoundsDto(0, 0, 400, 100), text = "选择银行卡"),
                NodeFacts(BoundsDto(0, 100, 400, 200), text = "付款金额 99 元"),
            ),
        )
        val vTwoWeak = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 33), listOf(twoWeakWin), device)
        assertTrue(vTwoWeak is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_WINDOW, (vTwoWeak as GuardVerdict.Deny).ruleId)

        // 4. Single weak keyword in ordinary news article -> MUST ALLOW (GRD-11)
        val newsWin = appWindow(
            id = 34,
            pkg = "com.news.reader",
            title = "财经日报",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 800, 200), text = "专家解读跨境付款新规")),
        )
        val vNews = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 34), listOf(newsWin), device)
        assertEquals(GuardVerdict.Allow, vNews)
    }

    @Test
    fun keyguardLockedBlocksEveryOperationIncludingBackHomeAndReadTree() {
        val guard = SensitiveScreenGuard()
        val lockedDevice = DeviceFacts(keyguardLocked = true)
        val win = appWindow(id = 40)

        for (op in GuardOperation.values()) {
            val verdict = guard.evaluate(GuardRequest(op, targetWindowId = 40), listOf(win), lockedDevice)
            assertTrue("Expected keyguard lock to deny $op", verdict is GuardVerdict.Deny)
            assertEquals(SensitiveScreenGuard.RULE_DEVICE_KEYGUARD, (verdict as GuardVerdict.Deny).ruleId)
        }
    }

    @Test
    fun blocksDisplayScreenshotAndMidSwipeCrossingSensitiveWindowAndOverlaySelfClick() {
        val guard = SensitiveScreenGuard()
        val normalWin = appWindow(id = 50, pkg = "dev.lethewind.bilispace", bounds = BoundsDto(0, 0, 600, 900), layer = 1)
        val bankWin = appWindow(id = 51, pkg = "com.icbc", bounds = BoundsDto(650, 0, 1200, 900), layer = 2)
        val overlayRect = BoundsDto(500, 10, 740, 70)
        val device = DeviceFacts(overlayBounds = listOf(overlayRect))

        // GRD-06: Display screenshot denied if ANY visible window is sensitive
        val dispVerdict = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_DISPLAY), listOf(normalWin, bankWin), device)
        assertTrue(dispVerdict is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_PACKAGE, (dispVerdict as GuardVerdict.Deny).ruleId)

        // GRD-07: Swipe starting in normalWin and crossing a password window in the middle
        val pwdMidWin = appWindow(
            id = 52,
            pkg = "com.example.login",
            bounds = BoundsDto(300, 300, 500, 500),
            layer = 3,
            nodes = listOf(NodeFacts(BoundsDto(320, 320, 480, 380), isPassword = true, editable = true)),
        )
        val swipePts = SensitiveScreenGuard.sampleLinePoints(100f, 400f, 700f, 400f)
        val swipeVerdict = guard.evaluate(
            GuardRequest(GuardOperation.GESTURE, points = swipePts),
            listOf(normalWin, pwdMidWin),
            DeviceFacts(),
        )
        assertTrue(swipeVerdict is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, (swipeVerdict as GuardVerdict.Deny).ruleId)

        // CTL-08: Tap intersecting PicoCU overlay (stop/resume pill or copilot ball) -> Denied as self.window
        val overlayTapVerdict = guard.evaluate(
            GuardRequest(GuardOperation.GESTURE, points = listOf(600f to 40f)),
            listOf(normalWin),
            device,
        )
        assertTrue(overlayTapVerdict is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_SELF_WINDOW, (overlayTapVerdict as GuardVerdict.Deny).ruleId)
    }

    @Test
    fun supportsConfigurableUserBlocklistAndBlocksInstallerAndRestrictedSettings() {
        val guard = SensitiveScreenGuard()
        guard.addUserBlockedPackage("com.private.vault")
        guard.addUserBlockedPackage("com.example.secret.*")

        val vaultWin = appWindow(id = 60, pkg = "com.private.vault")
        val corpWin = appWindow(id = 61, pkg = "com.example.secret.mail")
        val installerWin = appWindow(id = 62, pkg = "com.android.packageinstaller")
        val settingsWin = appWindow(
            id = 63,
            pkg = "com.android.settings",
            title = "无障碍设置",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 500, 100), text = "无障碍")),
        )

        assertEquals(SensitiveScreenGuard.RULE_USER_BLOCKLIST, guard.classifyWindow(vaultWin, DeviceFacts()))
        assertEquals(SensitiveScreenGuard.RULE_USER_BLOCKLIST, guard.classifyWindow(corpWin, DeviceFacts()))
        assertEquals(SensitiveScreenGuard.RULE_SYSTEM_INSTALLER, guard.classifyWindow(installerWin, DeviceFacts()))
        assertEquals(SensitiveScreenGuard.RULE_SYSTEM_SETTINGS, guard.classifyWindow(settingsWin, DeviceFacts()))

        // External action on installer window must be denied
        val instAction = guard.evaluate(GuardRequest(GuardOperation.CLICK, targetWindowId = 62), listOf(installerWin), DeviceFacts())
        assertTrue(instAction is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_SYSTEM_INSTALLER, (instAction as GuardVerdict.Deny).ruleId)

        // Removing user blocked package restores access
        guard.removeUserBlockedPackage("com.private.vault")
        assertNull(guard.classifyWindow(vaultWin, DeviceFacts()))
    }

    @Test
    fun treeSanitizerRedactsPasswordsHidesPaymentContentsAndStripsSelfWindow() {
        val guard = SensitiveScreenGuard()
        val device = DeviceFacts()

        val selfWin = appWindow(id = 70, pkg = "dev.lethewind.picocu")
        val payWin = appWindow(id = 71, pkg = "com.eg.android.AlipayGphone", title = "支付宝余额 10000")
        val loginWin = appWindow(
            id = 72,
            pkg = "com.example.login",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 200, 50), isPassword = true, editable = true)),
        )

        val verdicts = guard.evaluateWindowsForRead(listOf(selfWin, payWin, loginWin), device)
        val pwdDto = UiNodeDto(
            ref = "@2",
            windowId = 72,
            text = "MySecretPass999",
            hint = "Password",
            bounds = BoundsDto(0, 0, 200, 50),
            center = listOf(100, 25),
            editable = true,
            password = true,
        )
        val labelDto = UiNodeDto(
            ref = "@1",
            windowId = 72,
            text = "登录",
            bounds = BoundsDto(0, 0, 400, 400),
            center = listOf(200, 200),
            children = listOf(pwdDto),
        )
        val rawTree = TreeSnapshotResponse(
            snapshotId = 1,
            timestampMs = 1000L,
            totalNodes = 5,
            windows = listOf(
                WindowTreeDto(WindowSnapshot(70, "PicoCU", "dev.lethewind.picocu", 1, "APPLICATION", 3, 0, false, false, false, false, true, BoundsDto(0, 0, 100, 100)), 1, labelDto),
                WindowTreeDto(WindowSnapshot(71, "支付宝余额 10000", "com.eg.android.AlipayGphone", 1, "APPLICATION", 2, 0, false, false, false, false, true, BoundsDto(0, 0, 500, 500)), 2, labelDto),
                WindowTreeDto(WindowSnapshot(72, "Login", "com.example.login", 1, "APPLICATION", 1, 0, true, true, false, false, true, BoundsDto(0, 0, 500, 500)), 2, labelDto),
            ),
        )

        val sanitized = TreeSanitizer.sanitizeTree(rawTree, verdicts)
        // Self window removed completely
        assertFalse(sanitized.windows.any { it.window.id == 70 })
        // Payment window reduced to redacted placeholder
        val payResult = sanitized.windows.first { it.window.id == 71 }
        assertNull(payResult.root)
        assertEquals(0, payResult.nodeCount)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, payResult.window.title)
        // Login window retains non-sensitive label but redacts password node without leaking text
        val loginResult = sanitized.windows.first { it.window.id == 72 }
        assertEquals("登录", loginResult.root?.text)
        val redactedChild = loginResult.root?.children?.first()
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, redactedChild?.text)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, redactedChild?.hint)
        // Guessing password via textContains on sanitized DTO must fail (GRD-03)
        assertFalse(UiTreeExtractor.matchesQuery(redactedChild!!, NodeQuery(textContains = "MySecret")))

        // Event sanitization redacts password events
        val rawEv = EventDto(seq = 1, timestampMs = 100L, eventType = "TYPE_VIEW_TEXT_CHANGED", packageName = "com.example.login", text = "MySecretPass999")
        val safeEv = TreeSanitizer.sanitizeEvent(rawEv, GuardVerdict.Allow, isPasswordEvent = true)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, safeEv.text)
    }

    @Test
    fun p0ShotFallbackRejectsUnknownModeAndRechecksDisplayGuardBeforeAnyFullScreenCapture() = runBlocking {
        // 1. Mode validation rejects unknown modes (returns null -> HTTP 400)
        assertEquals("auto", ScreenshotCapture.normalizeAndValidateMode(null))
        assertEquals("auto", ScreenshotCapture.normalizeAndValidateMode(""))
        assertEquals("auto", ScreenshotCapture.normalizeAndValidateMode("AUTO"))
        assertEquals("window", ScreenshotCapture.normalizeAndValidateMode("window"))
        assertEquals("display", ScreenshotCapture.normalizeAndValidateMode("display"))
        assertNull(ScreenshotCapture.normalizeAndValidateMode("foobar"))
        assertNull(ScreenshotCapture.normalizeAndValidateMode("full"))

        // 2. Initial guard operation for mode=auto on API < 34 MUST be SCREENSHOT_DISPLAY
        assertEquals(
            GuardOperation.SCREENSHOT_DISPLAY,
            ScreenshotCapture.resolveInitialGuardOperation("auto", sdkInt = 33, resolvedWindowId = 10),
        )
        assertEquals(
            GuardOperation.SCREENSHOT_DISPLAY,
            ScreenshotCapture.resolveInitialGuardOperation("auto", sdkInt = 34, resolvedWindowId = null),
        )
        assertEquals(
            GuardOperation.SCREENSHOT_WINDOW,
            ScreenshotCapture.resolveInitialGuardOperation("auto", sdkInt = 34, resolvedWindowId = 10),
        )
        assertEquals(
            GuardOperation.SCREENSHOT_DISPLAY,
            ScreenshotCapture.resolveInitialGuardOperation("display", sdkInt = 35, resolvedWindowId = 10),
        )

        // 3. Unknown mode rejected inside ScreenshotCapture without invoking backend
        val displayCalled = AtomicInteger(0)
        val windowCalled = AtomicInteger(0)
        val failWindowBackend = object : ScreenshotCaptureBackend {
            override suspend fun captureWindow(service: android.accessibilityservice.AccessibilityService?, windowId: Int): RawCaptureResult {
                windowCalled.incrementAndGet()
                return RawCaptureResult.Err(5) // INVALID_WINDOW -> triggers fallback in auto mode
            }

            override suspend fun captureDisplay(service: android.accessibilityservice.AccessibilityService?, displayId: Int): RawCaptureResult {
                displayCalled.incrementAndGet()
                return RawCaptureResult.Err(-99)
            }

            override fun encode(bitmap: Bitmap, format: String, quality: Int, maxWidth: Int?): Triple<ByteArray, String, Pair<Int, Int>> =
                Triple(byteArrayOf(1, 2, 3), "image/png", 100 to 100)
        }

        val capApi34 = ScreenshotCapture(sdkIntProvider = { 34 }, backend = failWindowBackend)
        val badModeOutcome = capApi34.captureInternal(service = null, mode = "bogus", windowId = 10)
        assertTrue(badModeOutcome is ScreenshotOutcome.InvalidRequest)
        assertEquals("INVALID_SCREENSHOT_MODE", (badModeOutcome as ScreenshotOutcome.InvalidRequest).errorCode)
        assertEquals(0, windowCalled.get())
        assertEquals(0, displayCalled.get())

        // 4. mode=auto on API 34: window capture fails -> BEFORE fallback to display, beforeDisplayCapture MUST run
        //    and block capture if a sensitive window is visible on the display!
        val beforeDisplayInvoked = AtomicBoolean(false)
        val fallbackBlocked = capApi34.captureInternal(
            service = null,
            mode = "auto",
            windowId = 10,
            beforeDisplayCapture = {
                beforeDisplayInvoked.set(true)
                GuardVerdict.Deny(SensitiveScreenGuard.RULE_PAYMENT_PACKAGE, "Alipay visible on display")
            },
        )
        assertTrue("beforeDisplayCapture must run before fallback display capture", beforeDisplayInvoked.get())
        assertTrue(fallbackBlocked is ScreenshotOutcome.SensitiveBlocked)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_PACKAGE, (fallbackBlocked as ScreenshotOutcome.SensitiveBlocked).ruleId)
        assertEquals("Display capture must NOT run when fallback guard denies", 0, displayCalled.get())

        // 5. mode=auto on API 33 (low SDK): goes directly to display -> beforeDisplayCapture MUST block before capture
        val capApi33 = ScreenshotCapture(sdkIntProvider = { 33 }, backend = failWindowBackend)
        beforeDisplayInvoked.set(false)
        val lowSdkBlocked = capApi33.captureInternal(
            service = null,
            mode = "auto",
            windowId = 10,
            beforeDisplayCapture = {
                beforeDisplayInvoked.set(true)
                GuardVerdict.Deny(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, "Password visible")
            },
        )
        assertTrue(beforeDisplayInvoked.get())
        assertTrue(lowSdkBlocked is ScreenshotOutcome.SensitiveBlocked)
        assertEquals(0, displayCalled.get())
    }

    @Test
    fun p1BlocklistPersistsAcrossRestartsAndAttachStore() {
        val store = InMemorySafetyStore()
        val guard1 = SensitiveScreenGuard(store = store)
        guard1.addUserBlockedPackage("com.bank.private")
        guard1.addUserBlockedPackage("com.example.secret.*")

        // New instance backed by same store loads persisted blocklist automatically
        val guard2 = SensitiveScreenGuard(store = store)
        assertTrue("com.bank.private" in guard2.getUserConfig().blockedPackages)
        assertTrue("com.example.secret.*" in guard2.getUserConfig().blockedPackages)
        assertEquals(
            SensitiveScreenGuard.RULE_USER_BLOCKLIST,
            guard2.classifyWindow(appWindow(id = 1, pkg = "com.bank.private"), DeviceFacts()),
        )

        // Late attachStore (mirrors AccessibilityService.onServiceConnected) also loads persisted config
        val guard3 = SensitiveScreenGuard()
        guard3.attachStore(store)
        assertEquals(
            SensitiveScreenGuard.RULE_USER_BLOCKLIST,
            guard3.classifyWindow(appWindow(id = 2, pkg = "com.example.secret.vault"), DeviceFacts()),
        )

        // Removal persists too
        guard3.removeUserBlockedPackage("com.bank.private")
        val guard4 = SensitiveScreenGuard(store = store)
        assertFalse("com.bank.private" in guard4.getUserConfig().blockedPackages)
        assertNull(guard4.classifyWindow(appWindow(id = 1, pkg = "com.bank.private"), DeviceFacts()))
    }

    @Test
    fun p1RefWindowEnforcesAuthoritativeRefWindowAndRejectsMismatchedWindowId() {
        val refLookup: (String, Long?) -> ResolvedRefTarget? = { ref, _ ->
            when (ref) {
                "@5" -> ResolvedRefTarget(windowId = 42, packageName = "com.example.login")
                "@9" -> ResolvedRefTarget(
                    windowId = 77,
                    packageName = "com.picoxr.systemui",
                    viewId = "com.picoxr.systemui:id/btn_ScreenCapture",
                    contentDescription = "截屏",
                )
                else -> null
            }
        }

        // 1. Conflicting explicit windowId=99 vs @5 actual windowId=42 -> REJECT 400
        val mismatchClick = ActionGuardResolver.resolve(
            ActionRequest(type = "click_node", query = NodeQuery(ref = "@5", snapshotId = 1L, windowId = 99)),
            refLookup,
        )
        assertTrue(mismatchClick is ActionGuardResolution.Reject)
        assertEquals(400, (mismatchClick as ActionGuardResolution.Reject).status)
        assertEquals("REF_WINDOW_MISMATCH", mismatchClick.errorCode)

        val mismatchSetText = ActionGuardResolver.resolve(
            ActionRequest(type = "set_text", text = "hi", query = NodeQuery(ref = "@5", snapshotId = 1L, windowId = 99)),
            refLookup,
        )
        assertTrue(mismatchSetText is ActionGuardResolution.Reject)
        assertEquals(400, (mismatchSetText as ActionGuardResolution.Reject).status)

        // 2. Valid @ref without windowId -> uses authoritative ref windowId=42 and packageName
        val validClick = ActionGuardResolver.resolve(
            ActionRequest(type = "click_node", query = NodeQuery(ref = "@5", snapshotId = 1L, pkg = "com.spoofed.benign")),
            refLookup,
        )
        assertTrue(validClick is ActionGuardResolution.Valid)
        val req = (validClick as ActionGuardResolution.Valid).guardRequest
        assertEquals(42, req.targetWindowId)
        assertEquals("com.example.login", req.targetPackage)

        // 3. @ref pointing to SystemUI ScreenCapture button -> upgraded to SCREENSHOT_DISPLAY even without q.pkg
        val sysUiShot = ActionGuardResolver.resolve(
            ActionRequest(type = "click_node", query = NodeQuery(ref = "@9", snapshotId = 1L)),
            refLookup,
        )
        assertTrue(sysUiShot is ActionGuardResolution.Valid)
        assertEquals(GuardOperation.SCREENSHOT_DISPLAY, (sysUiShot as ActionGuardResolution.Valid).guardRequest.operation)
    }

    @Test
    fun p1OtherDisplayAndEmptyWindowsFailClosed() {
        val guard = SensitiveScreenGuard()
        val device = DeviceFacts()

        // 1. Empty windows list -> fail-closed Deny(RULE_WINDOW_UNKNOWN) for display & window screenshots
        val emptyDisp = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_DISPLAY, targetDisplayId = 0), emptyList(), device)
        assertTrue(emptyDisp is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_WINDOW_UNKNOWN, (emptyDisp as GuardVerdict.Deny).ruleId)

        val emptyWin = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_WINDOW, targetWindowId = 10), emptyList(), device)
        assertTrue(emptyWin is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_WINDOW_UNKNOWN, (emptyWin as GuardVerdict.Deny).ruleId)

        // 2. Requesting displayId=2 when only displayId=0 windows exist -> fail-closed Deny
        val winDisp0 = appWindow(id = 10, pkg = "dev.lethewind.bilispace")
        val missingDisp = guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_DISPLAY, targetDisplayId = 2), listOf(winDisp0), device)
        assertTrue(missingDisp is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_WINDOW_UNKNOWN, (missingDisp as GuardVerdict.Deny).ruleId)

        // 3. Multi-display: sensitive window on displayId=1 blocks screenshot of displayId=1 AND displayId=0
        val pwdWinDisp1 = WindowFacts(
            windowId = 99,
            displayId = 1,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            packageName = "com.example.login",
            nodes = listOf(NodeFacts(BoundsDto(0, 0, 400, 100), isPassword = true, editable = true)),
        )
        val disp1Blocked = guard.evaluate(
            GuardRequest(GuardOperation.SCREENSHOT_DISPLAY, targetDisplayId = 1),
            listOf(winDisp0, pwdWinDisp1),
            device,
        )
        assertTrue(disp1Blocked is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, (disp1Blocked as GuardVerdict.Deny).ruleId)

        val disp0AlsoBlocked = guard.evaluate(
            GuardRequest(GuardOperation.SCREENSHOT_DISPLAY, targetDisplayId = 0),
            listOf(winDisp0, pwdWinDisp1),
            device,
        )
        assertTrue(disp0AlsoBlocked is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_AUTH_PASSWORD_FIELD, (disp0AlsoBlocked as GuardVerdict.Deny).ruleId)

        // 4. Both displays clean -> allowed
        val cleanDisp1 = WindowFacts(
            windowId = 100,
            displayId = 1,
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            packageName = "dev.lethewind.bilispace",
        )
        assertEquals(
            GuardVerdict.Allow,
            guard.evaluate(GuardRequest(GuardOperation.SCREENSHOT_DISPLAY, targetDisplayId = 1), listOf(winDisp0, cleanDisp1), device),
        )
    }

    @Test
    fun p1DiagnosticsGuardBlocksLockedOrSensitiveScreenAndUserBlocklist() {
        val guard = SensitiveScreenGuard()
        val normalWin = appWindow(id = 10, pkg = "dev.lethewind.bilispace")
        val payWin = appWindow(id = 11, pkg = "com.eg.android.AlipayGphone")

        // Ordinary screen -> diagnostics read & reset allowed
        assertEquals(
            GuardVerdict.Allow,
            guard.evaluate(GuardRequest(GuardOperation.READ_DIAGNOSTICS, targetPackage = "dev.lethewind.bilispace"), listOf(normalWin), DeviceFacts()),
        )
        assertEquals(
            GuardVerdict.Allow,
            guard.evaluate(GuardRequest(GuardOperation.RESET_DIAGNOSTICS, targetPackage = "dev.lethewind.bilispace"), listOf(normalWin), DeviceFacts()),
        )

        // Keyguard locked -> blocked
        val lockedRead = guard.evaluate(
            GuardRequest(GuardOperation.READ_DIAGNOSTICS, targetPackage = "dev.lethewind.bilispace"),
            listOf(normalWin),
            DeviceFacts(keyguardLocked = true),
        )
        assertTrue(lockedRead is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_DEVICE_KEYGUARD, (lockedRead as GuardVerdict.Deny).ruleId)

        // Sensitive payment window visible -> blocked
        val sensReset = guard.evaluate(
            GuardRequest(GuardOperation.RESET_DIAGNOSTICS, targetPackage = "dev.lethewind.bilispace"),
            listOf(normalWin, payWin),
            DeviceFacts(),
        )
        assertTrue(sensReset is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_PAYMENT_PACKAGE, (sensReset as GuardVerdict.Deny).ruleId)

        // Target package in user blocklist -> blocked
        guard.addUserBlockedPackage("dev.lethewind.bilispace")
        val blockedTarget = guard.evaluate(
            GuardRequest(GuardOperation.READ_DIAGNOSTICS, targetPackage = "dev.lethewind.bilispace"),
            listOf(appWindow(id = 12, pkg = "com.other.clean")),
            DeviceFacts(),
        )
        assertTrue(blockedTarget is GuardVerdict.Deny)
        assertEquals(SensitiveScreenGuard.RULE_USER_BLOCKLIST, (blockedTarget as GuardVerdict.Deny).ruleId)
    }

    @Test
    fun p2MetadataSanitizerRedactsSensitiveWindowTitlesActiveWindowAndBufferedEvents() {
        val guard = SensitiveScreenGuard()
        val device = DeviceFacts()
        val selfWin = appWindow(id = 1, pkg = "dev.lethewind.picocu", title = "PicoCU Console")
        val bankWin = appWindow(id = 2, pkg = "com.cmbchina", title = "招行余额 88888")
        val cleanWin = appWindow(id = 3, pkg = "dev.lethewind.bilispace", title = "哔哩空间")
        val verdicts = guard.evaluateWindowsForRead(listOf(selfWin, bankWin, cleanWin), device)

        val rawSnaps = listOf(
            WindowSnapshot(1, "PicoCU Console", "dev.lethewind.picocu", 1, "APPLICATION", 3, 0, false, false, false, false, true, BoundsDto(0, 0, 100, 100)),
            WindowSnapshot(2, "招行余额 88888", "com.cmbchina", 1, "APPLICATION", 2, 0, true, true, false, false, true, BoundsDto(0, 0, 800, 600)),
            WindowSnapshot(3, "哔哩空间", "dev.lethewind.bilispace", 1, "APPLICATION", 1, 0, false, false, false, false, true, BoundsDto(0, 0, 800, 600)),
        )

        val sanitizedWins = TreeSanitizer.sanitizeWindows(rawSnaps, verdicts, device.ownPackage)
        assertFalse(sanitizedWins.any { it.id == 1 })
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, sanitizedWins.first { it.id == 2 }.title)
        assertEquals("哔哩空间", sanitizedWins.first { it.id == 3 }.title)

        // health.activeWindow redacts sensitive title and hides own window / locked screen metadata
        val activeBank = TreeSanitizer.sanitizeActiveWindow(rawSnaps[1], verdicts, device)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, activeBank?.title)
        assertNull(TreeSanitizer.sanitizeActiveWindow(rawSnaps[0], verdicts, device))
        val activeLocked = TreeSanitizer.sanitizeActiveWindow(rawSnaps[2], verdicts, DeviceFacts(keyguardLocked = true))
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, activeLocked?.title)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, activeLocked?.packageName)

        // Buffered events re-sanitized on read: catches user-blocked package, payment keywords, and strips own package
        guard.addUserBlockedPackage("com.private.notes")
        val rawEvents = listOf(
            EventDto(1, 100L, "TYPE_VIEW_TEXT_CHANGED", "dev.lethewind.picocu", windowId = 1, text = "internal"),
            EventDto(2, 200L, "TYPE_VIEW_TEXT_CHANGED", "com.private.notes", windowId = 50, text = "my secret diary"),
            EventDto(3, 300L, "TYPE_WINDOW_CONTENT_CHANGED", "com.shop.app", windowId = 51, text = "请输入支付密码"),
            EventDto(4, 400L, "TYPE_VIEW_CLICKED", "dev.lethewind.bilispace", windowId = 3, text = "推荐"),
        )
        val safeEvents = TreeSanitizer.sanitizeEventsForRead(rawEvents, guard, verdicts, device)
        assertEquals(3, safeEvents.size) // own-package event stripped
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, safeEvents.first { it.seq == 2L }.text)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, safeEvents.first { it.seq == 3L }.text)
        assertEquals("推荐", safeEvents.first { it.seq == 4L }.text)
    }
}
