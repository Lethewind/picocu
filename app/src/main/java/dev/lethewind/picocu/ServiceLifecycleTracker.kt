package dev.lethewind.picocu

import kotlinx.serialization.Serializable

/** Process-local diagnostics. Only counts, epoch milliseconds and fixed reason codes are retained. */
@Serializable
data class ServiceLifecycle(
    val lastServiceConnectedAtMs: Long? = null,
    val lastInterruptAtMs: Long? = null,
    val lastUnbindAtMs: Long? = null,
    val lastDestroyAtMs: Long? = null,
    val bindCount: Int = 0,
    val bindingAbnormal: Boolean = true,
    val lastWindowCount: Int? = null,
    val lastAnomalyReason: String? = null,
)

/** Android callbacks and HTTP requests can overlap. A previous binding must not update a new one. */
internal class ServiceLifecycleTracker(private val now: () -> Long = System::currentTimeMillis) {
    private var state = ServiceLifecycle()

    @Synchronized
    fun onServiceConnected(): Int {
        state = state.copy(
            lastServiceConnectedAtMs = now(),
            bindCount = state.bindCount + 1,
            bindingAbnormal = false,
        )
        return state.bindCount
    }

    @Synchronized
    fun onInterrupt(binding: Int) {
        // Interrupting accessibility feedback does not imply that the service was unbound.
        if (binding == state.bindCount) state = state.copy(lastInterruptAtMs = now())
    }

    @Synchronized
    fun onUnbind(binding: Int) {
        if (binding != state.bindCount) return
        state = state.copy(lastUnbindAtMs = now(), bindingAbnormal = true, lastAnomalyReason = "SERVICE_UNBOUND")
    }

    @Synchronized
    fun onDestroy(binding: Int) {
        if (binding != state.bindCount) return
        state = state.copy(lastDestroyAtMs = now(), bindingAbnormal = true, lastAnomalyReason = "SERVICE_DESTROYED")
    }

    @Synchronized
    fun isBound(binding: Int): Boolean = binding == state.bindCount && !state.bindingAbnormal

    @Synchronized
    fun recordWindows(binding: Int, count: Int?): ServiceLifecycle {
        if (binding != state.bindCount) return state.copy(bindingAbnormal = true)
        if (state.bindingAbnormal) return state
        state = state.copy(
            lastWindowCount = count ?: state.lastWindowCount,
            lastAnomalyReason = when (count) {
                null -> "WINDOW_QUERY_FAILED"
                0 -> "ACCESSIBILITY_WINDOWS_EMPTY"
                else -> state.lastAnomalyReason
            },
        )
        return state
    }
}
