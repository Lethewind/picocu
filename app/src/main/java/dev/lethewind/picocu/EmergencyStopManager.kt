package dev.lethewind.picocu

import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Persistence abstraction for emergency-stop lock state so it survives service restarts
 * and can be directly unit-tested on JVM without Android framework dependencies.
 */
interface SafetyPrefsStore {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getLong(key: String, defaultValue: Long): Long
    fun putLong(key: String, value: Long)

    /**
     * Writes all [values] (Boolean / Long / String / null = remove) as one batch and returns only
     * once the batch is durable. Returns false when the backing storage reported a write failure.
     */
    fun commitBatch(values: Map<String, Any?>): Boolean {
        for ((key, value) in values) {
            when (value) {
                null -> putString(key, null)
                is Boolean -> putBoolean(key, value)
                is Long -> putLong(key, value)
                is String -> putString(key, value)
                else -> throw IllegalArgumentException("Unsupported value type for '$key'")
            }
        }
        return true
    }
}

class SharedPreferencesSafetyStore(
    private val prefs: SharedPreferences,
) : SafetyPrefsStore {
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    /** Single editor + synchronous commit(): the batch is atomic and on disk before returning. */
    override fun commitBatch(values: Map<String, Any?>): Boolean {
        val editor = prefs.edit()
        for ((key, value) in values) {
            when (value) {
                null -> editor.remove(key)
                is Boolean -> editor.putBoolean(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                else -> throw IllegalArgumentException("Unsupported value type for '$key'")
            }
        }
        return editor.commit()
    }
}

class InMemorySafetyStore : SafetyPrefsStore {
    private val booleans = HashMap<String, Boolean>()
    private val strings = HashMap<String, String>()
    private val longs = HashMap<String, Long>()

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        booleans[key] ?: defaultValue

    override fun putBoolean(key: String, value: Boolean) {
        booleans[key] = value
    }

    override fun getString(key: String): String? = strings[key]

    override fun putString(key: String, value: String?) {
        if (value == null) strings.remove(key) else strings[key] = value
    }

    override fun getLong(key: String, defaultValue: Long): Long =
        longs[key] ?: defaultValue

    override fun putLong(key: String, value: Long) {
        longs[key] = value
    }
}

enum class ControlState {
    IDLE,
    OBSERVING,
    CONTROLLING,
    LINGERING,
    EMERGENCY_STOPPED,
}

enum class StopReason {
    OVERLAY_BUTTON,
    HARDWARE_KEY,
    MAIN_ACTIVITY,
    REMOTE_REQUEST,
    COPILOT_BALL,
}

data class SafetySnapshot(
    val state: ControlState,
    val emergencyStopped: Boolean,
    val epoch: Long,
    val stopReason: String? = null,
    val stopDetail: String? = null,
    val stoppedAtMs: Long = 0L,
    val resumedBy: String? = null,
    val resumeChannel: String? = null,
    val resumedAtMs: Long = 0L,
    val activeOperation: String? = null,
    val lastSource: String? = null,
)

/**
 * Independent emergency-stop & remote-control session state machine.
 *
 * State transitions:
 *   IDLE -> OBSERVING / CONTROLLING (when external remote control enters)
 *   OBSERVING / CONTROLLING -> LINGERING (on completion, stays armed for 1500ms)
 *   LINGERING -> OBSERVING / CONTROLLING (new operation within linger window)
 *   LINGERING -> IDLE (after linger window expires)
 *   ANY -> EMERGENCY_STOPPED (one-tap local stop, hardware key, or remote stop)
 *   EMERGENCY_STOPPED -> IDLE (ONLY via explicit local wearer resume)
 *
 * Persists EMERGENCY_STOPPED into [SafetyPrefsStore] so restarting AccessibilityService
 * cannot bypass an active emergency stop lock.
 */
class EmergencyStopManager(
    private val store: SafetyPrefsStore = InMemorySafetyStore(),
    private val lingerMs: Long = DEFAULT_LINGER_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val onCancelInFlight: (() -> Unit)? = null,
) {
    private val lock = Any()
    private val epochCounter = AtomicLong(store.getLong(KEY_EPOCH, 0L))
    private val activeJobRef = AtomicReference<Job?>(null)
    private var lingerJob: Job? = null

    private val listeners = CopyOnWriteArrayList<(SafetySnapshot) -> Unit>()

    @Volatile
    private var state: ControlState = if (store.getBoolean(KEY_STOPPED, false)) {
        ControlState.EMERGENCY_STOPPED
    } else {
        ControlState.IDLE
    }

    @Volatile
    private var stopReason: String? = if (state == ControlState.EMERGENCY_STOPPED) {
        store.getString(KEY_STOP_REASON) ?: StopReason.OVERLAY_BUTTON.name
    } else {
        null
    }

    @Volatile
    private var stopDetail: String? = if (state == ControlState.EMERGENCY_STOPPED) {
        store.getString(KEY_STOP_DETAIL)
    } else {
        null
    }

    @Volatile
    private var stoppedAtMs: Long = if (state == ControlState.EMERGENCY_STOPPED) {
        store.getLong(KEY_STOPPED_AT_MS, 0L)
    } else {
        0L
    }

    @Volatile
    private var resumedBy: String? = store.getString(KEY_RESUMED_BY)

    @Volatile
    private var resumeChannel: String? = store.getString(KEY_RESUME_CHANNEL)

    @Volatile
    private var resumedAtMs: Long = store.getLong(KEY_RESUMED_AT_MS, 0L)

    @Volatile
    private var activeOperation: String? = null

    @Volatile
    private var lastSource: String? = null

    val isStopped: Boolean
        get() = state == ControlState.EMERGENCY_STOPPED

    val isEngaged: Boolean
        get() = state == ControlState.OBSERVING ||
            state == ControlState.CONTROLLING ||
            state == ControlState.LINGERING

    val currentEpoch: Long
        get() = epochCounter.get()

    fun addListener(listener: (SafetySnapshot) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (SafetySnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun snapshot(): SafetySnapshot = synchronized(lock) {
        SafetySnapshot(
            state = state,
            emergencyStopped = state == ControlState.EMERGENCY_STOPPED,
            epoch = epochCounter.get(),
            stopReason = stopReason,
            stopDetail = stopDetail,
            stoppedAtMs = stoppedAtMs,
            resumedBy = resumedBy,
            resumeChannel = resumeChannel,
            resumedAtMs = resumedAtMs,
            activeOperation = activeOperation,
            lastSource = lastSource,
        )
    }

    /**
     * Attempts to enter an active remote session. Returns the current epoch if allowed,
     * or null if currently locked in [ControlState.EMERGENCY_STOPPED].
     */
    fun beginOperation(
        operationName: String,
        isWriteControl: Boolean,
        source: String,
        job: Job? = null,
    ): Long? {
        val snap: SafetySnapshot
        val epoch: Long
        synchronized(lock) {
            if (state == ControlState.EMERGENCY_STOPPED) {
                return null
            }
            lingerJob?.cancel()
            lingerJob = null
            state = if (isWriteControl) ControlState.CONTROLLING else ControlState.OBSERVING
            activeOperation = operationName
            lastSource = source
            if (job != null) {
                activeJobRef.set(job)
            }
            epoch = epochCounter.get()
            snap = snapshot()
        }
        notifyListeners(snap)
        return epoch
    }

    /**
     * Marks an active operation finished and transitions to [ControlState.LINGERING]
     * unless emergency-stopped in the meantime.
     */
    fun finishOperation(expectedEpoch: Long, job: Job? = null) {
        val snap: SafetySnapshot?
        synchronized(lock) {
            if (job != null) {
                activeJobRef.compareAndSet(job, null)
            } else {
                activeJobRef.set(null)
            }
            if (state == ControlState.EMERGENCY_STOPPED || epochCounter.get() != expectedEpoch) {
                return
            }
            activeOperation = null
            if (lingerMs <= 0L) {
                state = ControlState.IDLE
            } else {
                state = ControlState.LINGERING
                lingerJob?.cancel()
                val capturedEpoch = expectedEpoch
                lingerJob = scope.launch {
                    delay(lingerMs)
                    expireLinger(capturedEpoch)
                }
            }
            snap = snapshot()
        }
        if (snap != null) {
            notifyListeners(snap)
        }
    }

    private fun expireLinger(expectedEpoch: Long) {
        val snap: SafetySnapshot?
        synchronized(lock) {
            if (state != ControlState.LINGERING || epochCounter.get() != expectedEpoch) {
                return
            }
            state = ControlState.IDLE
            lingerJob = null
            snap = snapshot()
        }
        if (snap != null) {
            notifyListeners(snap)
        }
    }

    /**
     * Immediately triggers emergency stop:
     * 1. Locks state to EMERGENCY_STOPPED and increments epoch (invalidating queued requests)
     * 2. Cancels any active coroutine job & notifies gesture cancellation callback (never waits on disk)
     * 3. Synchronously commits the stop lock to private storage before returning, so killing the
     *    process right after a stop cannot lose the lock
     * 4. Notifies UI listeners (indicator bar / floating ball / activity)
     */
    fun emergencyStop(reason: StopReason, detail: String? = null): SafetySnapshot {
        val jobToCancel: Job?
        val snap: SafetySnapshot
        val newEpoch: Long
        val ts = nowMs()
        synchronized(lock) {
            newEpoch = epochCounter.incrementAndGet()
            state = ControlState.EMERGENCY_STOPPED
            stopReason = reason.name
            stopDetail = detail
            stoppedAtMs = ts
            activeOperation = null
            lingerJob?.cancel()
            lingerJob = null
            jobToCancel = activeJobRef.getAndSet(null)
            snap = snapshot()
        }

        jobToCancel?.cancel(CancellationException("Emergency stopped: ${reason.name}"))
        runCatching { onCancelInFlight?.invoke() }

        synchronized(lock) {
            // Skip only if a newer stop/resume already persisted its own (newer) state
            if (state == ControlState.EMERGENCY_STOPPED && epochCounter.get() == newEpoch) {
                persistDurably(
                    mapOf(
                        KEY_STOPPED to true,
                        KEY_EPOCH to newEpoch,
                        KEY_STOP_REASON to reason.name,
                        KEY_STOP_DETAIL to detail,
                        KEY_STOPPED_AT_MS to ts,
                    ),
                )
            }
        }
        notifyListeners(snap)
        return snap
    }

    /**
     * Explicitly resumes remote control after an emergency stop.
     * Must ONLY be invoked by local wearer interaction (overlay/MainActivity) or loopback-only endpoint.
     */
    fun resume(
        resumedBy: String = "LOCAL_WEARER",
        resumeChannel: String = "LOCAL_HEADSET_UI",
    ): SafetySnapshot {
        val snap: SafetySnapshot
        synchronized(lock) {
            val ts = nowMs()
            lingerJob?.cancel()
            lingerJob = null
            state = ControlState.IDLE
            stopReason = null
            stopDetail = null
            stoppedAtMs = 0L
            this.resumedBy = resumedBy
            this.resumeChannel = resumeChannel
            this.resumedAtMs = ts
            activeOperation = null
            lastSource = resumedBy

            persistDurably(
                mapOf(
                    KEY_STOPPED to false,
                    KEY_EPOCH to epochCounter.get(),
                    KEY_STOP_REASON to null,
                    KEY_STOP_DETAIL to null,
                    KEY_STOPPED_AT_MS to 0L,
                    KEY_RESUMED_BY to resumedBy,
                    KEY_RESUME_CHANNEL to resumeChannel,
                    KEY_RESUMED_AT_MS to ts,
                ),
            )
            snap = snapshot()
        }
        notifyListeners(snap)
        return snap
    }

    /** Storage failure must never undo the in-memory lock; retry once, then keep the in-memory state. */
    private fun persistDurably(values: Map<String, Any?>) {
        repeat(2) {
            if (runCatching { store.commitBatch(values) }.getOrDefault(false)) return
        }
    }

    private fun notifyListeners(snapshot: SafetySnapshot) {
        for (l in listeners) {
            runCatching { l(snapshot) }
        }
    }

    companion object {
        const val PREFS_NAME = "picocu_safety_state"
        const val DEFAULT_LINGER_MS = 1_500L

        private const val KEY_STOPPED = "emergency_stopped"
        private const val KEY_EPOCH = "safety_epoch"
        private const val KEY_STOP_REASON = "stop_reason"
        private const val KEY_STOP_DETAIL = "stop_detail"
        private const val KEY_STOPPED_AT_MS = "stopped_at_ms"
        private const val KEY_RESUMED_BY = "resumed_by"
        private const val KEY_RESUME_CHANNEL = "resume_channel"
        private const val KEY_RESUMED_AT_MS = "resumed_at_ms"

        fun fromContext(
            context: Context,
            onCancelInFlight: (() -> Unit)? = null,
        ): EmergencyStopManager {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return EmergencyStopManager(
                store = SharedPreferencesSafetyStore(prefs),
                onCancelInFlight = onCancelInFlight,
            )
        }
    }
}

enum class KeyDecision {
    PASS,
    CONSUME,
    STOP_AND_CONSUME,
}

/**
 * Pure-Kotlin hardware key detector for emergency stop:
 * - While remote control is engaged (OBSERVING / CONTROLLING / LINGERING):
 *   - Pressing VOLUME_UP or VOLUME_DOWN triggers immediate STOP_AND_CONSUME
 *   - Double-pressing BACK within 600ms triggers STOP_AND_CONSUME (first press passes normally)
 * - Programmatic `global back` calls suppress the detector for 400ms so automation never stops itself
 * - When IDLE or already EMERGENCY_STOPPED, all keys pass untouched.
 */
class EmergencyKeyDetector(
    private val doubleBackWindowMs: Long = 600L,
    private val programmaticBackSuppressMs: Long = 400L,
) {
    private var lastBackDownMs: Long = -1L
    private var suppressBackStartMs: Long = -1L
    private var suppressBackUntilMs: Long = -1L
    private var consumingVolumeKeyCode: Int? = null

    /**
     * Records a programmatic `global back` dispatch using the same monotonic uptime clock
     * as `KeyEvent.getEventTime()` (`SystemClock.uptimeMillis()`).
     */
    @Synchronized
    fun recordProgrammaticBack(nowMs: Long) {
        suppressBackStartMs = (nowMs - BACK_CLOCK_TOLERANCE_MS).coerceAtLeast(0L)
        suppressBackUntilMs = nowMs + programmaticBackSuppressMs
        lastBackDownMs = -1L
    }

    @Synchronized
    fun onKey(
        keyCode: Int,
        action: Int,
        eventTimeMs: Long,
        repeatCount: Int,
        isEngaged: Boolean,
    ): KeyDecision {
        // Finish consuming the matching ACTION_UP of a volume key that just triggered stop
        if (action == KeyEvent.ACTION_UP && consumingVolumeKeyCode == keyCode) {
            consumingVolumeKeyCode = null
            return KeyDecision.CONSUME
        }

        if (!isEngaged) {
            lastBackDownMs = -1L
            return KeyDecision.PASS
        }

        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return if (action == KeyEvent.ACTION_DOWN) {
                consumingVolumeKeyCode = keyCode
                if (repeatCount == 0) KeyDecision.STOP_AND_CONSUME else KeyDecision.CONSUME
            } else {
                KeyDecision.CONSUME
            }
        }

        if (keyCode == KeyEvent.KEYCODE_BACK && action == KeyEvent.ACTION_DOWN && repeatCount == 0) {
            if (suppressBackUntilMs >= 0L) {
                if (eventTimeMs in suppressBackStartMs..suppressBackUntilMs) {
                    return KeyDecision.PASS
                }
                if (eventTimeMs > suppressBackUntilMs) {
                    suppressBackStartMs = -1L
                    suppressBackUntilMs = -1L
                }
            }
            val prev = lastBackDownMs
            if (prev >= 0L && (eventTimeMs - prev) in 0L..doubleBackWindowMs) {
                lastBackDownMs = -1L
                return KeyDecision.STOP_AND_CONSUME
            }
            lastBackDownMs = eventTimeMs
            return KeyDecision.PASS
        }

        return KeyDecision.PASS
    }

    companion object {
        private const val BACK_CLOCK_TOLERANCE_MS = 50L
    }
}

sealed interface GateResult<out T> {
    data class Done<T>(val value: T) : GateResult<T>
    data class Stopped(val epoch: Long, val reason: String?) : GateResult<Nothing>
    data class Denied(val ruleId: String, val reason: String) : GateResult<Nothing>
}

/**
 * Serialized execution throat unifying [EmergencyStopManager] and [SensitiveScreenGuard].
 * Guarantees:
 * - Emergency-stopped state immediately rejects requests (pre-lock AND post-lock epoch check)
 * - Concurrent operations do not interleave
 * - Sensitive window guard runs before (and optionally after) execution
 * - CancellationException is always propagated cleanly
 */
class ActionGate(
    private val emergencyStopManager: EmergencyStopManager,
    private val sensitiveScreenGuard: SensitiveScreenGuard,
) {
    private val executionMutex = Mutex()

    suspend fun <T> run(
        operationName: String,
        isWriteControl: Boolean,
        source: String,
        guardRequest: GuardRequest,
        windowsProvider: () -> List<WindowFacts>,
        deviceProvider: () -> DeviceFacts,
        recheckGuardAfter: Boolean = false,
        requiredEpoch: Long? = null,
        block: suspend () -> T,
    ): GateResult<T> {
        val preSnap = emergencyStopManager.snapshot()
        // requiredEpoch lets a multi-step caller stay aborted even if a stop was already resumed in between
        val expectedEpoch = requiredEpoch ?: preSnap.epoch
        if (preSnap.emergencyStopped || preSnap.epoch != expectedEpoch) {
            return GateResult.Stopped(preSnap.epoch, preSnap.stopReason)
        }

        return executionMutex.withLock {
            // Re-check after acquiring lock so queued operations never execute after a stop
            val lockedSnap = emergencyStopManager.snapshot()
            if (lockedSnap.emergencyStopped || lockedSnap.epoch != expectedEpoch) {
                return@withLock GateResult.Stopped(lockedSnap.epoch, lockedSnap.stopReason)
            }

            // Pre-execution sensitive screen guard evaluation (fail-closed if provider throws)
            val preVerdict = try {
                sensitiveScreenGuard.evaluate(guardRequest, windowsProvider(), deviceProvider())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                GuardVerdict.Deny(SensitiveScreenGuard.RULE_INTERNAL_ERROR, "Guard fact collection error (fail-closed)")
            }
            if (preVerdict is GuardVerdict.Deny) {
                return@withLock GateResult.Denied(preVerdict.ruleId, preVerdict.reason)
            }

            // Isolate block() inside a LAZY child Job under supervisorScope so it is registered
            // in EmergencyStopManager.activeJobRef BEFORE a single instruction of block() runs.
            // Eliminates the race where emergencyStop() fires after async dispatch but before registration.
            supervisorScope {
                val opDeferred = async(start = CoroutineStart.LAZY) { block() }
                val activeEpoch = emergencyStopManager.beginOperation(
                    operationName = operationName,
                    isWriteControl = isWriteControl,
                    source = source,
                    job = opDeferred,
                )
                if (activeEpoch == null) {
                    opDeferred.cancel()
                    val s = emergencyStopManager.snapshot()
                    return@supervisorScope GateResult.Stopped(s.epoch, s.stopReason)
                }

                opDeferred.start()
                try {
                    val result = opDeferred.await()

                    if (emergencyStopManager.isStopped || emergencyStopManager.currentEpoch != activeEpoch) {
                        val s = emergencyStopManager.snapshot()
                        return@supervisorScope GateResult.Stopped(s.epoch, s.stopReason)
                    }

                    if (recheckGuardAfter) {
                        val postVerdict = try {
                            sensitiveScreenGuard.evaluate(guardRequest, windowsProvider(), deviceProvider())
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            GuardVerdict.Deny(
                                SensitiveScreenGuard.RULE_INTERNAL_ERROR,
                                "Post-execution guard fact collection error (fail-closed)",
                            )
                        }
                        if (postVerdict is GuardVerdict.Deny) {
                            return@supervisorScope GateResult.Denied(postVerdict.ruleId, postVerdict.reason)
                        }
                    }

                    GateResult.Done(result)
                } catch (ce: CancellationException) {
                    if (emergencyStopManager.isStopped) {
                        val s = emergencyStopManager.snapshot()
                        GateResult.Stopped(s.epoch, s.stopReason)
                    } else {
                        throw ce
                    }
                } finally {
                    emergencyStopManager.finishOperation(activeEpoch, opDeferred)
                }
            }
        }
    }
}
