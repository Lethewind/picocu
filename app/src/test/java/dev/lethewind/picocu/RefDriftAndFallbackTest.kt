package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the real extractor / executor code against fake accessibility nodes. */
class RefDriftAndFallbackTest {
    private class FakeNode(
        val label: String?,
        val id: String? = null,
        val kids: MutableList<FakeNode> = mutableListOf(),
        var alive: Boolean = true,
        val shown: Boolean = true,
        val emptyBounds: Boolean = false,
        val canClick: Boolean = true,
        val canLongClick: Boolean = false,
        val hint: String? = null,
        val passwordField: Boolean = false,
    ) : AccessibilityNodeInfo() {
        var clicks = 0
        override fun refresh() = alive
        override fun getPackageName(): CharSequence = "com.example"
        override fun getClassName(): CharSequence = "android.widget.TextView"
        override fun getText(): CharSequence? = label
        override fun getContentDescription(): CharSequence? = null
        override fun getHintText(): CharSequence? = hint
        override fun getViewIdResourceName(): String? = id
        override fun getChildCount() = kids.size
        override fun getChild(index: Int): AccessibilityNodeInfo = kids[index]
        override fun getParent(): AccessibilityNodeInfo? = null
        override fun getWindowId() = 5
        override fun getInputType() = 0
        override fun getActionList(): List<AccessibilityAction> = emptyList()
        override fun getBoundsInScreen(outBounds: Rect) {
            outBounds.left = 0
            outBounds.top = 0
            outBounds.right = if (emptyBounds) 0 else 100
            outBounds.bottom = if (emptyBounds) 0 else 100
        }
        override fun performAction(action: Int): Boolean = false.also { clicks++ }
        override fun isVisibleToUser() = shown
        override fun isPassword() = passwordField
        override fun isEditable() = false
        override fun isClickable() = canClick
        override fun isLongClickable() = canLongClick
        override fun isScrollable() = false
        override fun isCheckable() = false
        override fun isChecked() = false
        override fun isSelected() = false
        override fun isFocused() = false
        override fun isEnabled() = true
    }

    private class FakeService(var root: FakeNode) : AccessibilityService() {
        override fun getWindows(): List<AccessibilityWindowInfo> = emptyList()
        override fun getRootInActiveWindow(): AccessibilityNodeInfo = root
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    private val allow = mapOf<Int, GuardVerdict>(5 to GuardVerdict.Allow)

    @Test
    fun hiddenSpatialContainersPromoteVisibleControlsAndKeepRefsUsable() {
        val button = FakeNode("阅读", "id/read")
        val hidden = FakeNode("hidden", shown = false, emptyBounds = true, kids = mutableListOf(
            FakeNode("hidden leaf", shown = false),
            FakeNode(null, shown = false, kids = mutableListOf(button)),
            FakeNode(null, canClick = false, canLongClick = true),
            FakeNode(null, canClick = false, hint = "搜索"),
            FakeNode(null, canClick = false),
        ))
        val service = FakeService(FakeNode("root", emptyBounds = true, kids = mutableListOf(hidden)))
        val extractor = UiTreeExtractor()
        for (all in listOf(false, true)) {
            val tree = extractor.dumpTree(service, allWindows = all, windowVerdicts = allow)
            val root = tree.windows.single().root!!
            assertEquals(5, tree.totalNodes)
            assertEquals("阅读", root.children.first().text)
            val compact = UiTreeExtractor.formatCompactTree(tree)
            assertTrue(compact.contains("阅读"))
            assertTrue(compact.contains("longClick"))
            assertTrue(compact.contains("搜索"))
            assertFalse(compact.contains("hidden"))
            assertSame(button, extractor.resolveRef(root.children.first().ref, tree.snapshotId)?.node)
            assertSame(button, extractor.findNode(service, NodeQuery(viewId = "read"), allow)?.node)
            val query = NodeQuery(text = "hidden leaf")
            assertNull(extractor.findNode(service, query, allow))
            assertNotNull(extractor.findNode(service, query, allow, visibleOnly = false))
            assertEquals(tree.snapshotId, extractor.lastSnapshotId)
        }
        val interactive = extractor.dumpTree(service, interactiveOnly = true, windowVerdicts = allow)
        assertEquals(4, interactive.totalNodes)
        val full = extractor.dumpTree(service, visibleOnly = false, windowVerdicts = allow)
        assertEquals(8, full.totalNodes)
        assertFalse(full.windows.single().root!!.children.single().visible)
    }

    @Test
    fun hiddenNodesRespectDepthVisitAndOutputLimits() {
        val deep = FakeNode("hidden", shown = false, kids = mutableListOf(FakeNode("deep")))
        val root = FakeNode("root", kids = mutableListOf(deep, FakeNode("next")))
        val service = FakeService(root)
        val extractor = UiTreeExtractor()
        val shallow = extractor.dumpTree(service, maxDepth = 1, windowVerdicts = allow)
        assertTrue(shallow.truncated)
        assertEquals("next", shallow.windows.single().root!!.children.single().text)
        val limited = extractor.dumpTree(service, maxNodes = 2, windowVerdicts = allow)
        assertTrue(limited.truncated)
        assertEquals(2, limited.totalNodes)
        assertEquals("deep", limited.windows.single().root!!.children.single().text)
        root.kids.clear()
        repeat(WindowFactsCollector.MAX_NODES_PER_WINDOW) { root.kids.add(FakeNode(null, shown = false)) }
        val bounded = extractor.dumpTree(service, windowVerdicts = allow)
        assertTrue(bounded.truncated)
        assertEquals(1, bounded.totalNodes)
        assertTrue(WindowFactsCollector.collectWindows(service).single().truncated)
    }

    @Test
    fun visiblePasswordBelowHiddenContainerStillMasksSensitiveInputs() {
        val hidden = FakeNode(null, shown = false, kids = mutableListOf(FakeNode("secret", passwordField = true)))
        val service = FakeService(FakeNode("root", kids = mutableListOf(hidden)))
        val windows = WindowFactsCollector.collectWindows(service)
        assertTrue(windows.single().nodes.any { it.isPassword })
        val verdicts = SensitiveScreenGuard().evaluateWindowsForRead(windows, DeviceFacts())
        assertTrue(verdicts[5] is GuardVerdict.Mask)
        val tree = UiTreeExtractor().dumpTree(service, windowVerdicts = verdicts)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, tree.windows.single().root!!.children.single().text)
        assertFalse(UiTreeExtractor.formatCompactTree(tree).contains("secret"))
    }

    @Test
    fun windowAbsentFromVerdictsIsHiddenAtTreeBuildTime() {
        val service = FakeService(FakeNode("root", kids = mutableListOf(FakeNode("secret"))))
        val hidden = UiTreeExtractor().dumpTree(service, windowVerdicts = mapOf(99 to GuardVerdict.Allow))
        assertNull(hidden.windows.single().root)
        assertEquals(0, hidden.totalNodes)
        assertEquals(2, UiTreeExtractor().dumpTree(service, windowVerdicts = allow).totalNodes)
    }

    @Test
    fun emptyWindowListNeverAuthorizesScreenshotsButStillGuardsActions() {
        val facts = WindowFactsCollector.collectWindows(FakeService(FakeNode("支付密码")))
        assertTrue(facts.single().synthesized)
        val guard = SensitiveScreenGuard()
        val harmless = WindowFactsCollector.collectWindows(FakeService(FakeNode("hello")))
        for (op in listOf(GuardOperation.SCREENSHOT_DISPLAY, GuardOperation.SCREENSHOT_WINDOW)) {
            val v = guard.evaluate(GuardRequest(op, targetWindowId = 5, targetDisplayId = 0), harmless, DeviceFacts())
            assertEquals(SensitiveScreenGuard.RULE_WINDOW_UNKNOWN, (v as GuardVerdict.Deny).ruleId)
        }
        assertTrue(guard.evaluate(GuardRequest(GuardOperation.CLICK), facts, DeviceFacts()).isDenied)
        assertFalse(guard.evaluate(GuardRequest(GuardOperation.CLICK), harmless, DeviceFacts()).isDenied)
    }

    @Test
    fun expiredRefRebindsOnlyToAUniqueAllowedMatchInTheSameWindow() {
        val target = FakeNode("确定", "id/ok")
        val service = FakeService(FakeNode("root", kids = mutableListOf(target)))
        val x = UiTreeExtractor()
        val snap = x.dumpTree(service, windowVerdicts = allow).snapshotId
        target.alive = false
        assertTrue(x.resolveRefDetailed("@1", snap) is RefLookupResult.NodeExpired)

        fun relocate(root: FakeNode?, allowed: Boolean = true) =
            x.relocateExpiredRef(service, "@1", snap, { if (it == 5) root else null }) { _, _ -> allowed }
        val fresh = FakeNode("确定", "id/ok")
        assertNull("window gone", relocate(null))
        assertNull("not found", relocate(FakeNode("root", kids = mutableListOf(FakeNode("确定 ", "id/ok")))))
        assertNull("ambiguous", relocate(FakeNode("root", kids = mutableListOf(fresh, FakeNode("确定", "id/ok")))))
        assertNull("guard refused", relocate(FakeNode("root", kids = mutableListOf(fresh)), allowed = false))
        assertTrue(x.resolveRefDetailed("@1", snap) is RefLookupResult.NodeExpired)

        val hidden = FakeNode(null, shown = false, kids = mutableListOf(fresh))
        assertSame(fresh, relocate(FakeNode("root", kids = mutableListOf(hidden)))?.node)
        assertTrue("rebound ref is live again", x.resolveRefDetailed("@1", snap) is RefLookupResult.Found)
    }

    @Test
    fun classNameAloneOrRedactedLabelIsNotAnIdentity() {
        val bare = RefFingerprint("p", null, "TextView", null, null)
        assertNull(bare.findUnique(listOf(bare to 1)))
        val masked = RefFingerprint("p", "id/pwd", "EditText", SensitiveScreenGuard.REDACTED_PLACEHOLDER, null)
        assertNull(masked.findUnique(listOf(masked to 1)))
        val ok = RefFingerprint("p", "id/a", "TextView", null, null)
        assertNotNull(ok.findUnique(listOf(ok to 1, bare to 2)))
    }

    @Test
    fun coordinateFallbackIsRefusedOverOwnOverlayAndStaleRefIsReported() = runBlocking {
        val button = FakeNode("Go", "id/go")
        val service = FakeService(FakeNode("root", kids = mutableListOf(button)))
        val x = UiTreeExtractor()
        val overlay = listOf(BoundsDto(40, 40, 60, 60))
        val executor = ActionExecutor(
            treeExtractor = x,
            windowVerdictsProvider = { allow },
            tapGuard = { px, py, _ ->
                if (SensitiveScreenGuard.hitsOverlay(listOf(px to py), overlay)) SensitiveScreenGuard.RULE_SELF_WINDOW else null
            },
            reboundTargetGuard = { _, _, _ -> null },
        )
        val r = executor.execute(service, ActionRequest("click_node", query = NodeQuery(text = "Go")))
        assertFalse(r.ok)
        assertEquals(SensitiveScreenGuard.RULE_SELF_WINDOW, r.blockedRuleId)
        assertFalse(r.usedFallbackTap)
        assertEquals(1, button.clicks)

        val snap = x.dumpTree(service, windowVerdicts = allow).snapshotId
        button.alive = false
        val stale = executor.execute(service, ActionRequest("click_node", query = NodeQuery(ref = "@1", snapshotId = snap)))
        assertEquals("STALE_REF", stale.errorCode)
        assertFalse(stale.refRefreshed)
    }

    @Test
    fun windowBoundGesturesAreCheckedAgainstTheLiveWindow() = runBlocking {
        val service = FakeService(FakeNode("root"))
        val executor = ActionExecutor(
            treeExtractor = UiTreeExtractor(), tapGuard = { _, _, _ -> null }, reboundTargetGuard = { _, _, _ -> null },
        )
        suspend fun code(req: ActionRequest) = executor.execute(service, req).errorCode
        assertEquals("WINDOW_NOT_FOUND", code(ActionRequest("tap", x = 10f, y = 10f, windowId = 9)))
        assertEquals("POINT_OUTSIDE_WINDOW", code(ActionRequest("tap", x = 100f, y = 10f, windowId = 5)))
        assertEquals("WINDOW_DISPLAY_MISMATCH", code(ActionRequest("tap", x = 10f, y = 10f, displayId = 2, windowId = 5)))
        assertEquals("POINT_OUTSIDE_WINDOW", code(ActionRequest("swipe", x1 = 5f, y1 = 5f, x2 = 5f, y2 = 500f, windowId = 5)))
        assertEquals("POINT_OUTSIDE_WINDOW", code(ActionRequest("pinch", cx = 50f, cy = 50f, windowId = 5)))
    }

    @Test
    fun axProofRequiresRealStateChange() {
        assertTrue(AxProof.forSetText("你好", "你好", isSensitive = false, isShowingHint = false).verified)
        assertFalse(AxProof.forSetText("你好", "你好", isSensitive = true, isShowingHint = false).verified)
        assertFalse(AxProof.forSetText("abc", "ab", isSensitive = false, isShowingHint = false).verified)
        assertTrue(AxProof.forSetText("", "Search", isSensitive = false, isShowingHint = true).verified)
        val off = AxProof.ToggleState(checkable = true, checked = false, selected = false)
        assertTrue(AxProof.forClick(off, off.copy(checked = true))!!.verified)
        assertTrue(AxProof.forClick(off, off.copy(selected = true))!!.verified)
        assertNull(AxProof.forClick(off, off))
        assertNull(AxProof.forClick(off.copy(checkable = false), off.copy(checkable = false, checked = true)))
    }
}
