package dev.lethewind.picocu

import android.view.accessibility.AccessibilityWindowInfo

/**
 * Labels each window with its role and the coordinate space of its bounds. PICO can report a detached
 * subwindow with bounds that start at (0,0) on the main window's display. A gesture at those coordinates
 * would land on the main window, so only [SPACE_SCREEN] windows accept window-bound gestures.
 *
 * Accessibility metadata does not state the coordinate space. The label is inferred and leans towards refusal.
 */
object WindowClassifier {
    const val ROLE_MAIN = "main"
    const val ROLE_SUBWINDOW = "subwindow"
    const val ROLE_POPUP = "popup"
    const val ROLE_INPUT_METHOD = "input_method"
    const val ROLE_SYSTEM = "system"
    const val ROLE_OVERLAY = "overlay"
    const val ROLE_UNKNOWN = "unknown"
    val ROLES = setOf(
        ROLE_MAIN, ROLE_SUBWINDOW, ROLE_POPUP, ROLE_INPUT_METHOD, ROLE_SYSTEM, ROLE_OVERLAY, ROLE_UNKNOWN,
    )

    const val SPACE_SCREEN = "screen"
    const val SPACE_WINDOW_LOCAL = "window_local"
    const val SPACE_UNKNOWN = "unknown"

    const val ERROR_WINDOW_NOT_FOUND = "WINDOW_NOT_FOUND"
    const val ERROR_COORDINATES_NOT_SCREEN = "WINDOW_COORDINATES_NOT_SCREEN"
    const val ERROR_DISPLAY_MISMATCH = "WINDOW_DISPLAY_MISMATCH"
    const val ERROR_POINT_OUTSIDE = "POINT_OUTSIDE_WINDOW"

    data class GestureError(val code: String, val message: String)

    fun annotate(windows: List<WindowSnapshot>): List<WindowSnapshot> {
        val mainByPackage = windows
            .filter { isApplication(it) && it.packageName != null && it.parentWindowId == null && titleRole(it.title) == null }
            .groupBy { it.packageName }
            .mapValues { (_, group) ->
                group.sortedWith(
                    compareByDescending<WindowSnapshot> { it.bounds.width.toLong() * it.bounds.height }
                        .thenBy { it.layer }
                        .thenBy { it.id },
                ).first()
            }
        return windows.map { w ->
            val main = mainByPackage[w.packageName]
            val role = roleOf(w, main)
            w.copy(role = role, coordinateSpace = spaceOf(w, role, main))
        }
    }

    /** Returns why a gesture must not be sent for [windowId], or null when every point is safely inside it. */
    fun gestureError(
        windows: List<WindowSnapshot>,
        windowId: Int,
        displayId: Int,
        points: List<Pair<Float, Float>>,
    ): GestureError? {
        val w = windows.firstOrNull { it.id == windowId }
            ?: return GestureError(ERROR_WINDOW_NOT_FOUND, "Window $windowId is not present")
        if (w.coordinateSpace != SPACE_SCREEN) {
            return GestureError(
                ERROR_COORDINATES_NOT_SCREEN,
                "Window $windowId (${w.role}) uses ${w.coordinateSpace} coordinates. " +
                    "Use a node action with windowId and a selector instead of a coordinate gesture",
            )
        }
        if (w.displayId != displayId) {
            return GestureError(
                ERROR_DISPLAY_MISMATCH, "Window $windowId is on display ${w.displayId}, not display $displayId",
            )
        }
        val b = w.bounds
        if (points.any { (x, y) -> !(x >= b.left && x < b.right && y >= b.top && y < b.bottom) }) {
            return GestureError(
                ERROR_POINT_OUTSIDE,
                "Gesture leaves window $windowId bounds (${b.left},${b.top},${b.right},${b.bottom})",
            )
        }
        return null
    }

    private fun isApplication(w: WindowSnapshot) = w.type == AccessibilityWindowInfo.TYPE_APPLICATION

    private fun titleRole(title: String?): String? {
        val t = title?.trim()?.lowercase() ?: return null
        return when {
            t.startsWith("popupwindow") || t == "popup" || t == "pop-up window" -> ROLE_POPUP
            t.startsWith("subwindow") -> ROLE_SUBWINDOW
            else -> null
        }
    }

    private fun roleOf(w: WindowSnapshot, main: WindowSnapshot?): String = when (w.type) {
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> ROLE_INPUT_METHOD
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> ROLE_OVERLAY
        AccessibilityWindowInfo.TYPE_APPLICATION -> titleRole(w.title) ?: when {
            w.parentWindowId != null -> ROLE_SUBWINDOW
            main == null -> ROLE_UNKNOWN
            main.id == w.id -> ROLE_MAIN
            else -> ROLE_SUBWINDOW
        }
        else -> ROLE_SYSTEM
    }

    private fun spaceOf(w: WindowSnapshot, role: String, main: WindowSnapshot?): String {
        if (role == ROLE_UNKNOWN) return SPACE_UNKNOWN
        if (role != ROLE_SUBWINDOW && role != ROLE_POPUP) return SPACE_SCREEN
        // An offset origin can only come from screen placement. A zero origin is ambiguous.
        if (w.bounds.left != 0 || w.bounds.top != 0) return SPACE_SCREEN
        if (main == null) return SPACE_UNKNOWN
        // On its own display, (0,0) is that display's real origin. The displayId check covers routing.
        if (main.displayId != w.displayId) return SPACE_SCREEN
        return if (w.bounds == main.bounds) SPACE_UNKNOWN else SPACE_WINDOW_LOCAL
    }
}
