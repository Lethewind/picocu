package dev.lethewind.picocu

import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowClassifierTest {
    private val app = "com.example.space"

    private fun win(
        id: Int,
        bounds: BoundsDto,
        pkg: String? = app,
        title: String? = null,
        type: Int = AccessibilityWindowInfo.TYPE_APPLICATION,
        layer: Int = 0,
        display: Int = 0,
        active: Boolean = false,
        parent: Int? = null,
    ) = WindowSnapshot(
        id = id, title = title, packageName = pkg, type = type, typeName = "T$type", layer = layer, displayId = display,
        active = active, focused = active, accessibilityFocused = false, pictureInPicture = false, hasRoot = true,
        bounds = bounds, parentWindowId = parent,
    )

    private val main = win(1, BoundsDto(0, 0, 2640, 1600), active = true)
    private val side = win(2, BoundsDto(0, 0, 900, 1600), layer = 1)

    private fun classify(vararg windows: WindowSnapshot) =
        WindowClassifier.annotate(windows.toList()).associate { it.id to (it.role to it.coordinateSpace) }

    @Test
    fun separatesMainFromLocalSubwindowInAnyOrder() {
        val expected = mapOf(1 to ("main" to "screen"), 2 to ("subwindow" to "window_local"))
        assertEquals(expected, classify(main, side))
        assertEquals(expected, classify(side, main))
    }

    @Test
    fun ambiguousMetadataIsNeverReportedAsScreen() {
        assertEquals("subwindow" to "unknown", classify(main, side.copy(bounds = main.bounds))[2])
        assertEquals("popup" to "unknown", classify(side.copy(title = "PopupWindow:1a2b"))[2])
        assertEquals("unknown" to "unknown", classify(main.copy(packageName = null))[1])
    }

    @Test
    fun recognizesPlacedPopupsOtherDisplaysParentsAndSystemWindows() {
        val placed = BoundsDto(300, 200, 700, 500)
        assertEquals("popup" to "screen", classify(main, side.copy(title = "Pop-Up Window", bounds = placed))[2])
        assertEquals("subwindow" to "screen", classify(main, side.copy(displayId = 3))[2])
        // A child larger than its parent is still not the main window.
        val child = win(4, BoundsDto(0, 0, 3000, 2000), parent = 1)
        assertEquals("main" to "screen", classify(main, child)[1])
        assertEquals("subwindow" to "window_local", classify(main, child)[4])
        assertEquals("input_method" to "screen", classify(win(5, placed, type = AccessibilityWindowInfo.TYPE_INPUT_METHOD))[5])
        assertEquals("system" to "screen", classify(win(6, placed, type = AccessibilityWindowInfo.TYPE_SYSTEM))[6])
        assertEquals("main" to "screen", classify(main, win(7, side.bounds, pkg = "com.example.other"))[7])
    }

    @Test
    fun gestureChecksRejectLocalStaleWrongDisplayAndOutsidePoints() {
        val windows = WindowClassifier.annotate(listOf(main, side))
        fun code(id: Int, display: Int, vararg points: Pair<Float, Float>) =
            WindowClassifier.gestureError(windows, id, display, points.toList())?.code
        assertNull(code(1, 0, 0f to 0f, 2639f to 1599f))
        assertEquals("WINDOW_COORDINATES_NOT_SCREEN", code(2, 0, 10f to 10f))
        assertEquals("WINDOW_NOT_FOUND", code(3, 0, 10f to 10f))
        assertEquals("WINDOW_DISPLAY_MISMATCH", code(1, 1, 10f to 10f))
        assertEquals("POINT_OUTSIDE_WINDOW", code(1, 0, 10f to 10f, 2640f to 10f))
        assertEquals("POINT_OUTSIDE_WINDOW", code(1, 0, Float.NaN to 10f))
    }

    @Test
    fun treeSelectionFiltersByExactWindowAndRole() {
        val windows = WindowClassifier.annotate(listOf(main, side)).map { it to "root" }
        fun ids(windowId: Int? = null, pkg: String? = null, all: Boolean = false, role: String? = null) =
            UiTreeExtractor.pickWindows(windows, windowId, pkg, all, role).map { it.first.id }
        assertEquals(listOf(1), ids())
        assertEquals(listOf(2), ids(windowId = 2))
        assertEquals(listOf(2), ids(windowId = 2, all = true))
        assertEquals(emptyList<Int>(), ids(windowId = 99, all = true))
        assertEquals(listOf(2), ids(role = "subwindow"))
        assertEquals(listOf(2), ids(role = "subwindow", pkg = app))
        assertEquals(emptyList<Int>(), ids(windowId = 1, role = "subwindow"))
        assertEquals(listOf(1, 2), ids(pkg = app))
    }

    @Test
    fun jsonAndCompactOutputExposeWindowIdentityAndWarnAboutLocalCoordinates() {
        val (m, s) = WindowClassifier.annotate(listOf(main, side))
        val json = Json { encodeDefaults = true }
        val obj = json.parseToJsonElement(json.encodeToString(s)).jsonObject
        assertEquals("2", obj.getValue("windowId").jsonPrimitive.content)
        for (key in listOf("id", "type", "typeName", "layer", "bounds", "focused", "active", "packageName", "role", "coordinateSpace")) {
            assertTrue(key, key in obj)
        }
        val warning = "not confirmed screen coordinates"
        assertFalse(UiTreeExtractor.formatCompactWindow(m).contains(warning))
        val compact = UiTreeExtractor.formatCompactWindow(s)
        assertTrue(compact.contains("role=subwindow,coords=window_local"))
        assertTrue(compact.contains(warning) && compact.contains("windowId=2"))
    }
}
