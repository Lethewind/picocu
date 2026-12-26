package dev.lethewind.picocu

import kotlin.math.abs

/**
 * Pure-Kotlin tracker that derives scroll direction (`up`, `down`, `left`, `right`, `unknown`)
 * from Android `TYPE_VIEW_SCROLLED` accessibility event metrics:
 * 1. Primary: `scrollDeltaX` / `scrollDeltaY` (API 28+)
 * 2. Fallback: difference between current and previous `(scrollX, scrollY)` for the same view key
 * 3. Secondary fallback: difference between current and previous `(fromIndex, toIndex)` for list containers
 */
class ScrollDirectionTracker(
    private val maxTrackedViews: Int = 64,
) {
    private data class ScrollState(
        val scrollX: Int,
        val scrollY: Int,
        val fromIndex: Int,
        val toIndex: Int,
    )

    private val lock = Any()
    private val history = object : LinkedHashMap<String, ScrollState>(maxTrackedViews, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ScrollState>?): Boolean =
            size > maxTrackedViews
    }

    fun resolveDirection(
        windowId: Int,
        packageName: String?,
        className: String?,
        scrollDeltaX: Int,
        scrollDeltaY: Int,
        scrollX: Int,
        scrollY: Int,
        fromIndex: Int,
        toIndex: Int,
    ): String {
        val key = "$windowId|${packageName.orEmpty()}|${className.orEmpty()}"
        val prev: ScrollState?
        synchronized(lock) {
            prev = history[key]
            history[key] = ScrollState(
                scrollX = scrollX,
                scrollY = scrollY,
                fromIndex = fromIndex,
                toIndex = toIndex,
            )
        }

        // 1. Direct API 28+ scroll deltas
        if (scrollDeltaX != 0 || scrollDeltaY != 0) {
            return directionFromDelta(scrollDeltaX, scrollDeltaY)
        }

        // 2. Offset difference against previous scroll position of the same view
        if (prev != null) {
            val dx = if (scrollX >= 0 && prev.scrollX >= 0) scrollX - prev.scrollX else 0
            val dy = if (scrollY >= 0 && prev.scrollY >= 0) scrollY - prev.scrollY else 0
            if (dx != 0 || dy != 0) {
                return directionFromDelta(dx, dy)
            }

            // 3. List item index difference (RecyclerView / ListView / LazyColumn)
            val dFrom = if (fromIndex >= 0 && prev.fromIndex >= 0) fromIndex - prev.fromIndex else 0
            val dTo = if (toIndex >= 0 && prev.toIndex >= 0) toIndex - prev.toIndex else 0
            val idxDelta = if (dFrom != 0) dFrom else dTo
            if (idxDelta > 0) return DIR_DOWN
            if (idxDelta < 0) return DIR_UP
        }

        return DIR_UNKNOWN
    }

    fun clear() {
        synchronized(lock) {
            history.clear()
        }
    }

    companion object {
        const val DIR_UP = "up"
        const val DIR_DOWN = "down"
        const val DIR_LEFT = "left"
        const val DIR_RIGHT = "right"
        const val DIR_UNKNOWN = "unknown"

        fun directionFromDelta(dx: Int, dy: Int): String {
            if (dx == 0 && dy == 0) return DIR_UNKNOWN
            return if (abs(dy) >= abs(dx)) {
                if (dy > 0) DIR_DOWN else DIR_UP
            } else {
                if (dx > 0) DIR_RIGHT else DIR_LEFT
            }
        }
    }
}
