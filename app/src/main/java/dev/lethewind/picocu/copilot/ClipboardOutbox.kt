package dev.lethewind.picocu.copilot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Semaphore

@Serializable
data class OutboxItemDto(
    val seq: Long,
    val id: String,
    val kind: String,
    val text: String,
    val host: String? = null,
    val createdAtMs: Long,
)

@Serializable
data class OutboxPollResponse(
    val ok: Boolean = true,
    val items: List<OutboxItemDto>,
    val next: Long,
    @SerialName("instance_id")
    val instanceId: String = "",
)

@Serializable
data class OutboxAckRequest(
    val ids: List<String> = emptyList(),
    val clientId: String? = null,
)

@Serializable
data class OutboxAckResponse(
    val ok: Boolean = true,
    val ackedIds: List<String>,
    val remaining: Int,
)

enum class OutboxDeliveryState {
    QUEUED,
    DELIVERED,
    EXPIRED,
    UNKNOWN,
}

sealed interface EnqueueResult {
    data class Queued(val item: OutboxItemDto) : EnqueueResult
    data class Rejected(val reason: String) : EnqueueResult
}

/**
 * Pure in-memory outbox for pushing extracted links/code from headset to an authenticated host client
 * via long-polling (`GET /v1/clipboard/outbox` + `POST /v1/clipboard/ack`).
 *
 * Guarantees (§5.7):
 * - Max item size: 64 KiB UTF-8.
 * - Max queued items: 20 (oldest evicted if exceeded).
 * - TTL: 10 minutes; purely in-memory, never persisted to disk.
 * - Per-`targetClientId` isolation: client B cannot see or ack items addressed to client A.
 * - URLs restricted to `http` / `https` with standalone `host`.
 * - Delivery state becomes [OutboxDeliveryState.DELIVERED] ("已到电脑") ONLY after host `ack()`.
 */
class ClipboardOutbox(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val maxItemBytes: Int = MAX_ITEM_BYTES,
    private val maxItems: Int = MAX_ITEMS,
    private val ttlMs: Long = TTL_MS,
    val instanceId: String = UUID.randomUUID().toString(),
    val maxConcurrentPolls: Int = DEFAULT_MAX_CONCURRENT_POLLS,
) {
    private data class StoredEntry(
        val targetClientId: String,
        val dto: OutboxItemDto,
    )

    private val lock = Any()
    private val pollSemaphore = Semaphore(maxConcurrentPolls.coerceAtLeast(1), true)
    private var nextSeq: Long = 0L
    private val entries = ArrayDeque<StoredEntry>()
    private val states = LinkedHashMap<String, OutboxDeliveryState>()
    private val waiters = HashMap<String, MutableList<CompletableDeferred<Unit>>>()

    fun tryAcquirePollSlot(): Boolean = pollSemaphore.tryAcquire()

    fun releasePollSlot() {
        pollSemaphore.release()
    }

    fun enqueue(
        targetClientId: String,
        kind: String,
        text: String,
        host: String? = null,
    ): EnqueueResult {
        val cleanClient = targetClientId.trim()
        if (cleanClient.isEmpty()) {
            return EnqueueResult.Rejected("targetClientId must not be empty")
        }
        val cleanKind = kind.trim().lowercase()
        if (cleanKind.isEmpty()) {
            return EnqueueResult.Rejected("kind must not be empty")
        }
        if (text.isEmpty()) {
            return EnqueueResult.Rejected("text must not be empty")
        }

        val byteLen = text.toByteArray(StandardCharsets.UTF_8).size
        if (byteLen > maxItemBytes) {
            return EnqueueResult.Rejected("Item size ($byteLen bytes) exceeds limit of $maxItemBytes bytes")
        }

        var resolvedHost = host?.trim()?.ifEmpty { null }
        if (cleanKind == ExtractedItemKind.URL.wireName) {
            val parsedHost = ScreenExtractor.parseAllowedHttpHost(text)
                ?: return EnqueueResult.Rejected("Only http:// and https:// URLs are allowed in clipboard outbox")
            resolvedHost = parsedHost
        }

        val toNotify: List<CompletableDeferred<Unit>>
        val dto: OutboxItemDto
        synchronized(lock) {
            val now = nowMs()
            pruneExpiredLocked(now)

            while (entries.size >= maxItems) {
                val evicted = entries.removeFirst()
                if (states[evicted.dto.id] == OutboxDeliveryState.QUEUED) {
                    states[evicted.dto.id] = OutboxDeliveryState.EXPIRED
                }
            }

            nextSeq += 1L
            dto = OutboxItemDto(
                seq = nextSeq,
                id = idGenerator(),
                kind = cleanKind,
                text = text,
                host = resolvedHost,
                createdAtMs = now,
            )
            entries.addLast(StoredEntry(targetClientId = cleanClient, dto = dto))
            states[dto.id] = OutboxDeliveryState.QUEUED
            trimStateHistoryLocked()
            toNotify = waiters.remove(cleanClient)?.toList().orEmpty()
        }

        for (w in toNotify) {
            w.complete(Unit)
        }
        return EnqueueResult.Queued(dto)
    }

    suspend fun poll(
        clientId: String,
        afterSeq: Long = 0L,
        waitMs: Long = DEFAULT_WAIT_MS,
        clientInstanceId: String? = null,
    ): OutboxPollResponse {
        val cleanClient = clientId.trim()
        if (cleanClient.isEmpty()) {
            return OutboxPollResponse(ok = true, items = emptyList(), next = afterSeq, instanceId = instanceId)
        }
        val cleanClientInst = clientInstanceId?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveAfter = if (cleanClientInst != null && cleanClientInst != instanceId) {
            // Service restarted since client's previous cursor: reset cursor to 0 so no items are skipped.
            0L
        } else {
            afterSeq.coerceAtLeast(0L)
        }
        val boundedWaitMs = waitMs.coerceIn(0L, MAX_WAIT_MS)

        val immediate = snapshotForClient(cleanClient, effectiveAfter)
        if (immediate.items.isNotEmpty() || boundedWaitMs <= 0L) {
            return immediate
        }

        val signal = CompletableDeferred<Unit>()
        synchronized(lock) {
            val recheck = snapshotForClientLocked(cleanClient, effectiveAfter, nowMs())
            if (recheck.items.isNotEmpty()) {
                return recheck
            }
            waiters.getOrPut(cleanClient) { mutableListOf() }.add(signal)
        }

        try {
            withTimeoutOrNull(boundedWaitMs) {
                signal.await()
            }
        } finally {
            synchronized(lock) {
                waiters[cleanClient]?.remove(signal)
                if (waiters[cleanClient]?.isEmpty() == true) {
                    waiters.remove(cleanClient)
                }
            }
        }
        return snapshotForClient(cleanClient, effectiveAfter)
    }

    fun ack(clientId: String, ids: List<String>): OutboxAckResponse {
        val cleanClient = clientId.trim()
        if (cleanClient.isEmpty() || ids.isEmpty()) {
            return OutboxAckResponse(ok = true, ackedIds = emptyList(), remaining = pendingCount(cleanClient))
        }
        val idSet = ids.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        synchronized(lock) {
            pruneExpiredLocked(nowMs())
            val acked = mutableListOf<String>()
            val iter = entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.targetClientId == cleanClient && entry.dto.id in idSet) {
                    iter.remove()
                    states[entry.dto.id] = OutboxDeliveryState.DELIVERED
                    acked.add(entry.dto.id)
                }
            }
            val remaining = entries.count { it.targetClientId == cleanClient }
            return OutboxAckResponse(ok = true, ackedIds = acked, remaining = remaining)
        }
    }

    fun getDeliveryState(itemId: String): OutboxDeliveryState = synchronized(lock) {
        pruneExpiredLocked(nowMs())
        states[itemId] ?: OutboxDeliveryState.UNKNOWN
    }

    fun pendingCount(clientId: String? = null): Int = synchronized(lock) {
        pruneExpiredLocked(nowMs())
        if (clientId == null) {
            entries.size
        } else {
            entries.count { it.targetClientId == clientId.trim() }
        }
    }

    private fun snapshotForClient(clientId: String, afterSeq: Long): OutboxPollResponse = synchronized(lock) {
        snapshotForClientLocked(clientId, afterSeq, nowMs())
    }

    private fun snapshotForClientLocked(clientId: String, afterSeq: Long, now: Long): OutboxPollResponse {
        pruneExpiredLocked(now)
        val matched = entries
            .asSequence()
            .filter { it.targetClientId == clientId && it.dto.seq > afterSeq }
            .map { it.dto }
            .toList()
        val next = matched.maxOfOrNull { it.seq }?.coerceAtLeast(afterSeq) ?: afterSeq
        return OutboxPollResponse(ok = true, items = matched, next = next, instanceId = instanceId)
    }

    private fun pruneExpiredLocked(now: Long) {
        val iter = entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (now - entry.dto.createdAtMs >= ttlMs) {
                iter.remove()
                if (states[entry.dto.id] == OutboxDeliveryState.QUEUED) {
                    states[entry.dto.id] = OutboxDeliveryState.EXPIRED
                }
            }
        }
    }

    private fun trimStateHistoryLocked() {
        while (states.size > MAX_STATE_HISTORY) {
            val oldestKey = states.keys.firstOrNull() ?: break
            states.remove(oldestKey)
        }
    }

    companion object {
        const val DEFAULT_CLIENT_ID: String = "default"
        const val MAX_ITEM_BYTES: Int = 64 * 1024 // 64 KiB
        const val MAX_ITEMS: Int = 20
        const val TTL_MS: Long = 10 * 60 * 1000L // 10 minutes
        const val DEFAULT_WAIT_MS: Long = 25_000L
        const val MAX_WAIT_MS: Long = 30_000L
        const val DEFAULT_MAX_CONCURRENT_POLLS: Int = 2
        private const val MAX_STATE_HISTORY: Int = 200
    }
}
