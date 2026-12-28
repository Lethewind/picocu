package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class ActionExecutorAndScrollTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun globalKeyAliasesUseTheSameAndroidActionAndGuard() {
        val aliases = mapOf(
            AccessibilityService.GLOBAL_ACTION_BACK to listOf("back", "KEYCODE_BACK", KeyEvent.KEYCODE_BACK.toString()),
            AccessibilityService.GLOBAL_ACTION_HOME to listOf("home", "keycode_home", KeyEvent.KEYCODE_HOME.toString()),
            AccessibilityService.GLOBAL_ACTION_RECENTS to listOf(
                "recents", "app_switch", "app-switch", "KEYCODE_APP_SWITCH", "KEYCODE_RECENT_APPS",
                KeyEvent.KEYCODE_APP_SWITCH.toString(), KeyEvent.KEYCODE_RECENT_APPS.toString(),
            ),
            AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS to listOf(
                "notifications", "KEYCODE_NOTIFICATION", KeyEvent.KEYCODE_NOTIFICATION.toString(),
            ),
            AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS to listOf("quick_settings", "Quick-Settings", "KEYCODE_QUICK_SETTINGS", "qs"),
            AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT to listOf("take_screenshot", "KEYCODE_TAKE_SCREENSHOT"),
            AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE to listOf("dismiss_notification_shade"),
        )
        for ((action, names) in aliases) {
            val expectedGuard = when (action) {
                AccessibilityService.GLOBAL_ACTION_BACK, AccessibilityService.GLOBAL_ACTION_HOME -> GuardOperation.GLOBAL_BACK_HOME
                AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT -> GuardOperation.SCREENSHOT_DISPLAY
                else -> GuardOperation.GLOBAL_OTHER
            }
            for (name in names) {
                val req = ActionRequest(type = "global", globalAction = name, displayId = 9)
                assertEquals(name, action, GlobalAction.resolve(req)?.id)
                val resolved = ActionGuardResolver.resolve(req) { _, _ -> error("Unexpected node lookup") }
                val guard = (resolved as ActionGuardResolution.Valid).guardRequest
                assertEquals(name, expectedGuard, guard.operation)
                assertEquals(name, if (expectedGuard == GuardOperation.SCREENSHOT_DISPLAY) 9 else null, guard.targetDisplayId)
            }
        }
        assertEquals(GlobalAction.HOME, GlobalAction.resolve(ActionRequest(type = "global", text = " HOME ")))
    }

    @Test
    fun unsupportedHardwareKeysAreRejectedBeforeGlobalDispatch() {
        for (key in listOf("KEYCODE_VOLUME_UP", "26", "KEYCODE_SETTINGS", "KEYCODE_3", "KEYCODE_4", "BUTTON_B", "")) {
            val req = ActionRequest(type = "global", globalAction = key, text = "back")
            assertNull(GlobalAction.resolve(req))
            val rejected = ActionGuardResolver.resolve(req) { _, _ -> null } as ActionGuardResolution.Reject
            assertEquals(400, rejected.status)
            assertEquals("UNSUPPORTED_GLOBAL_ACTION", rejected.errorCode)
            assertTrue(rejected.message.contains("ADB"))
        }
    }

    @Test
    fun setTextWithExplicitSelectorNeverFallsBackToFocusedNodeWhenMissing() {
        val focusedQueried = AtomicBoolean(false)
        val focusedNode = "FOCUSED_SEARCH_BOX"

        // 1. @ref without snapshotId -> MUST fail immediately without touching focused node
        val resMissingSnap = SetTextTargetResolver.resolve(
            query = NodeQuery(ref = "@12"),
            resolveByRef = { ref, snap -> RefLookupResult.Found(ref to "SHOULD_NOT_BE_USED", snap ?: 0L) },
            findBySelector = { null },
            findFocusedInput = {
                focusedQueried.set(true)
                focusedNode
            },
        )
        assertTrue(resMissingSnap is SetTextTargetResolution.Failed)
        assertTrue((resMissingSnap as SetTextTargetResolution.Failed).detail.contains("snapshotId"))
        assertFalse("Focused input MUST NOT be queried when @ref lacks snapshotId", focusedQueried.get())

        // 2. Missing @ref with snapshotId -> MUST fail, never touch focused node
        val resRef = SetTextTargetResolver.resolve(
            query = NodeQuery(ref = "@99", snapshotId = 3L),
            resolveByRef = { ref, _ -> RefLookupResult.NotFound(ref, currentSnapshotId = 3L) },
            findBySelector = { null },
            findFocusedInput = {
                focusedQueried.set(true)
                focusedNode
            },
        )
        assertTrue(resRef is SetTextTargetResolution.Failed)
        assertFalse("Focused input MUST NOT be queried when @ref misses", focusedQueried.get())

        // 2. Missing text/viewId/desc selector -> MUST fail, never touch focused node
        val selectors = listOf(
            NodeQuery(text = "不存在的输入框"),
            NodeQuery(textContains = "不存在"),
            NodeQuery(desc = "missing_desc"),
            NodeQuery(viewId = "et_nonexistent"),
            NodeQuery(className = "EditText"),
            NodeQuery(pkg = "dev.lethewind.bilispace", windowId = 999),
        )
        for (q in selectors) {
            assertTrue("Expected hasExplicitSelector()=true for $q", q.hasExplicitSelector())
            val res = SetTextTargetResolver.resolve(
                query = q,
                resolveByRef = { ref, _ -> RefLookupResult.NotFound(ref, 1L) },
                findBySelector = { null },
                findFocusedInput = {
                    focusedQueried.set(true)
                    focusedNode
                },
            )
            assertTrue("Expected Failed when selector $q misses", res is SetTextTargetResolution.Failed)
            assertFalse("Focused input MUST NOT be queried when selector $q misses", focusedQueried.get())
        }

        // 3. Explicit selector matches -> uses matched node, NOT focused node
        val resMatched = SetTextTargetResolver.resolve(
            query = NodeQuery(viewId = "et_comment"),
            resolveByRef = { ref, _ -> RefLookupResult.NotFound(ref, 1L) },
            findBySelector = { "@7" to "COMMENT_INPUT" },
            findFocusedInput = {
                focusedQueried.set(true)
                focusedNode
            },
        )
        assertTrue(resMatched is SetTextTargetResolution.Matched)
        assertEquals("COMMENT_INPUT", (resMatched as SetTextTargetResolution.Matched).target)
        assertEquals("@7", resMatched.matchedRef)
        assertFalse(focusedQueried.get())
    }

    @Test
    fun setTextWithoutSelectorAllowsFocusedInputFallback() {
        // 1. query == null -> uses focused input
        val resNull = SetTextTargetResolver.resolve(
            query = null,
            resolveByRef = { ref, _ -> RefLookupResult.NotFound(ref, 1L) },
            findBySelector = { null },
            findFocusedInput = { "FOCUSED_EDIT_TEXT" },
        )
        assertTrue(resNull is SetTextTargetResolution.Matched)
        assertEquals("FOCUSED_EDIT_TEXT", (resNull as SetTextTargetResolution.Matched).target)
        assertNull(resNull.matchedRef)

        // 2. Empty NodeQuery() with no selector fields -> also allowed to use focused input
        assertFalse(NodeQuery().hasExplicitSelector())
        val resEmpty = SetTextTargetResolver.resolve(
            query = NodeQuery(),
            resolveByRef = { ref, _ -> RefLookupResult.NotFound(ref, 1L) },
            findBySelector = { null },
            findFocusedInput = { "FOCUSED_EDIT_TEXT" },
        )
        assertTrue(resEmpty is SetTextTargetResolution.Matched)

        // 3. query == null and no focused input -> Failed
        val resNone = SetTextTargetResolver.resolve<String>(
            query = null,
            resolveByRef = { ref, _ -> RefLookupResult.NotFound(ref, 1L) },
            findBySelector = { null },
            findFocusedInput = { null },
        )
        assertTrue(resNone is SetTextTargetResolution.Failed)
    }

    @Test
    fun scrollDirectionTrackerDerivesDirectionsFromDeltasOffsetsAndIndices() {
        val tracker = ScrollDirectionTracker()

        // 1. API 28+ scrollDeltaX / scrollDeltaY
        assertEquals(
            "down",
            tracker.resolveDirection(1, "dev.lethewind.bilispace", "RecyclerView", 0, 120, 0, 120, 0, 5),
        )
        assertEquals(
            "up",
            tracker.resolveDirection(1, "dev.lethewind.bilispace", "RecyclerView", 0, -80, 0, 40, 0, 5),
        )
        assertEquals(
            "right",
            tracker.resolveDirection(1, "dev.lethewind.bilispace", "HorizontalScrollView", 150, 10, 150, 0, -1, -1),
        )
        assertEquals(
            "left",
            tracker.resolveDirection(1, "dev.lethewind.bilispace", "HorizontalScrollView", -90, 5, 60, 0, -1, -1),
        )

        // 2. Fallback to scrollX/scrollY diff when scrollDeltaX==0 && scrollDeltaY==0
        assertEquals(
            "unknown",
            tracker.resolveDirection(2, "dev.lethewind.bilispace", "NestedScrollView", 0, 0, 0, 100, -1, -1),
        )
        assertEquals(
            "down",
            tracker.resolveDirection(2, "dev.lethewind.bilispace", "NestedScrollView", 0, 0, 0, 360, -1, -1),
        )
        assertEquals(
            "up",
            tracker.resolveDirection(2, "dev.lethewind.bilispace", "NestedScrollView", 0, 0, 0, 120, -1, -1),
        )
        assertEquals(
            "right",
            tracker.resolveDirection(2, "dev.lethewind.bilispace", "NestedScrollView", 0, 0, 240, 120, -1, -1),
        )
        assertEquals(
            "left",
            tracker.resolveDirection(2, "dev.lethewind.bilispace", "NestedScrollView", 0, 0, 80, 120, -1, -1),
        )

        // 3. Fallback to fromIndex/toIndex diff when scrollX/scrollY unavailable (-1)
        assertEquals(
            "unknown",
            tracker.resolveDirection(3, "dev.lethewind.bilispace", "LazyColumn", 0, 0, -1, -1, 0, 6),
        )
        assertEquals(
            "down",
            tracker.resolveDirection(3, "dev.lethewind.bilispace", "LazyColumn", 0, 0, -1, -1, 4, 10),
        )
        assertEquals(
            "up",
            tracker.resolveDirection(3, "dev.lethewind.bilispace", "LazyColumn", 0, 0, -1, -1, 1, 7),
        )

        // 4. EventDto serializes and deserializes direction field cleanly
        val ev = EventDto(
            seq = 42,
            timestampMs = 1760000000000L,
            eventType = "TYPE_VIEW_SCROLLED",
            packageName = "dev.lethewind.bilispace",
            className = "androidx.recyclerview.widget.RecyclerView",
            windowId = 1,
            direction = "down",
        )
        val encoded = json.encodeToString(ev)
        assertTrue(encoded.contains("\"direction\":\"down\""))
        val decoded = json.decodeFromString<EventDto>(encoded)
        assertEquals("down", decoded.direction)
    }
}
