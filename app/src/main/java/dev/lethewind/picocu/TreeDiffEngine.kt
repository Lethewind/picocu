package dev.lethewind.picocu

import kotlinx.coroutines.delay
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Incremental diff over ALREADY-SANITIZED accessibility trees (`GET /v1/tree?sinceSnapshot=<id>`).
 *
 * - Callers must pass trees that went through [TreeSanitizer.sanitizeTree]. The engine additionally keeps
 *   only 64-bit signatures and ref numbers, never node text, for the last [maxSnapshots] snapshots.
 * - Refs are stable across a diff chain: a node that still exists keeps the `@ref` the client already
 *   holds, and new nodes get numbers never used before in the chain. After any response the client
 *   therefore simply uses the returned `snapshotId` with every ref it still has.
 * - `changed` covers structure too: a parent whose child list changed is reported with its `childRefs`.
 *
 * Not dependent on Android; calls are expected to be serialized by [ActionGate] but are synchronized anyway.
 */
class TreeDiffEngine(private val maxSnapshots: Int = DEFAULT_MAX_SNAPSHOTS) {

    private class StoredNode(val signature: Long, val refNumber: Int)

    private class StoredSnapshot(
        val scope: String,
        val nodes: Map<Long, StoredNode>,
        val windowsSignature: Long,
        val maxRefNumber: Int,
    )

    private class IndexedNode(
        val key: Long,
        val signature: Long,
        val node: UiNodeDto,
        val parentKey: Long?,
        val childKeys: List<Long>,
    )

    sealed interface Outcome {
        /** Snapshot id the client must use from now on (and that refs must be committed under). */
        val snapshotId: Long

        /** Old ref -> stable ref for this dump; empty when refs are unchanged. */
        val refMap: Map<String, String>

        data class Full(
            val tree: TreeSnapshotResponse,
            override val refMap: Map<String, String> = emptyMap(),
        ) : Outcome {
            override val snapshotId: Long get() = tree.snapshotId
        }

        data class Diff(
            val response: TreeDiffResponse,
            override val refMap: Map<String, String>,
        ) : Outcome {
            override val snapshotId: Long get() = response.snapshotId
        }
    }

    private val snapshots = LinkedHashMap<Long, StoredSnapshot>()

    val cachedSnapshotIds: List<Long>
        @Synchronized get() = snapshots.keys.toList()

    /**
     * Records [sanitizedTree] and, when [sinceSnapshot] is a cached baseline taken with the same [scope]
     * (window selection + dump parameters), returns the difference; otherwise returns the full tree.
     *
     * @param currentSnapshotId snapshot id currently committed in the ref store. If nothing changed since
     *   exactly that snapshot, its id is kept so refs the client already holds stay valid as they are.
     */
    @Synchronized
    fun process(
        sanitizedTree: TreeSnapshotResponse,
        scope: String,
        sinceSnapshot: Long?,
        currentSnapshotId: Long,
    ): Outcome {
        val windowsSignature = windowsSignature(sanitizedTree)
        val nodes = index(sanitizedTree)
        if (nodes == null) {
            // Signature collision (practically unreachable): never diff on ambiguous identity
            return Outcome.Full(sanitizedTree)
        }

        val base = sinceSnapshot?.let { snapshots[it] }?.takeIf { it.scope == scope }
        if (base == null) {
            store(sanitizedTree.snapshotId, scope, nodes.values, windowsSignature, 0) { refNumber(it.node.ref) }
            return Outcome.Full(sanitizedTree)
        }

        var nextRef = base.maxRefNumber
        val refNumbers = HashMap<Long, Int>(nodes.size * 2)
        for (n in nodes.values) {
            refNumbers[n.key] = base.nodes[n.key]?.refNumber ?: ++nextRef
        }
        fun refOf(key: Long): String = "@${refNumbers.getValue(key)}"
        val refMap = HashMap<String, String>(nodes.size * 2)
        for (n in nodes.values) refMap[n.node.ref] = refOf(n.key)

        val added = nodes.values.filter { it.key !in base.nodes }
        val changed = nodes.values.filter { n -> base.nodes[n.key]?.let { it.signature != n.signature } == true }
        val removed = base.nodes.entries.filter { it.key !in nodes }.map { "@${it.value.refNumber}" }
        val unchanged = added.isEmpty() && changed.isEmpty() && removed.isEmpty() &&
            windowsSignature == base.windowsSignature

        val snapshotId = if (unchanged && sinceSnapshot == currentSnapshotId) sinceSnapshot else sanitizedTree.snapshotId
        store(snapshotId, scope, nodes.values, windowsSignature, nextRef) { refNumbers.getValue(it.key) }

        val touched = added.size + changed.size
        if (nodes.size >= MIN_NODES_FOR_FULL_FALLBACK && touched > nodes.size * MAX_DELTA_RATIO) {
            return Outcome.Full(remapTree(sanitizedTree, refMap), refMap)
        }

        fun toDelta(n: IndexedNode): NodeDeltaDto = NodeDeltaDto.from(
            node = n.node,
            ref = refOf(n.key),
            parentRef = n.parentKey?.let { refOf(it) },
            childRefs = n.childKeys.map { refOf(it) },
        )
        return Outcome.Diff(
            response = TreeDiffResponse(
                snapshotId = snapshotId,
                baseSnapshotId = sinceSnapshot,
                timestampMs = sanitizedTree.timestampMs,
                totalNodes = sanitizedTree.totalNodes,
                truncated = sanitizedTree.truncated,
                diffMode = if (unchanged) MODE_UNCHANGED else MODE_DELTA,
                unchanged = unchanged,
                added = added.map { toDelta(it) },
                removed = removed,
                changed = changed.map { toDelta(it) },
                windowStates = if (unchanged) emptyList() else sanitizedTree.windows.map { it.window },
            ),
            refMap = refMap,
        )
    }

    @Synchronized
    fun clear() = snapshots.clear()

    private fun store(
        snapshotId: Long,
        scope: String,
        nodes: Collection<IndexedNode>,
        windowsSignature: Long,
        minMaxRef: Int,
        refNumberOf: (IndexedNode) -> Int,
    ) {
        var maxRef = minMaxRef
        val stored = HashMap<Long, StoredNode>(nodes.size * 2)
        for (n in nodes) {
            val number = refNumberOf(n)
            maxRef = maxOf(maxRef, number)
            stored[n.key] = StoredNode(n.signature, number)
        }
        snapshots.remove(snapshotId)
        snapshots[snapshotId] = StoredSnapshot(scope, stored, windowsSignature, maxRef)
        while (snapshots.size > maxSnapshots.coerceAtLeast(1)) {
            snapshots.remove(snapshots.keys.first())
        }
    }

    /** Pre-order index keyed by structural identity; null when two nodes collide on the same key. */
    private fun index(tree: TreeSnapshotResponse): LinkedHashMap<Long, IndexedNode>? {
        val out = LinkedHashMap<Long, IndexedNode>()
        var collided = false

        fun walk(node: UiNodeDto, key: Long, parentKey: Long?) {
            val ordinals = HashMap<String, Int>()
            val childKeys = node.children.map { child ->
                val kind = "${child.className}|${child.viewId}"
                val ordinal = ordinals.merge(kind, 1, Int::plus)!!
                Hash64().add(key).add(kind).add(ordinal.toLong()).value
            }
            if (out.put(key, IndexedNode(key, signature(node, childKeys), node, parentKey, childKeys)) != null) {
                collided = true
            }
            node.children.forEachIndexed { i, child -> walk(child, childKeys[i], key) }
        }

        for (wt in tree.windows) {
            val root = wt.root ?: continue
            walk(root, Hash64().add(wt.window.id.toLong()).add(root.className).add(root.viewId).value, null)
        }
        return if (collided) null else out
    }

    private fun signature(node: UiNodeDto, childKeys: List<Long>): Long {
        val h = Hash64()
            .add(node.packageName).add(node.text).add(node.contentDescription).add(node.hint).add(node.stateDescription)
            .add(node.bounds.left.toLong()).add(node.bounds.top.toLong())
            .add(node.bounds.right.toLong()).add(node.bounds.bottom.toLong())
        var flags = 0L
        for (flag in listOf(
            node.clickable, node.longClickable, node.scrollable, node.editable, node.checkable, node.checked,
            node.selected, node.focused, node.enabled, node.visible, node.password,
        )) {
            flags = (flags shl 1) or (if (flag) 1L else 0L)
        }
        h.add(flags)
        for (a in node.actions) h.add(a)
        for (k in childKeys) h.add(k)
        return h.value
    }

    private fun windowsSignature(tree: TreeSnapshotResponse): Long {
        val h = Hash64().add(if (tree.truncated) 1L else 0L)
        for (wt in tree.windows) h.add(wt.window.toString()).add(if (wt.root != null) 1L else 0L)
        return h.value
    }

    /** FNV-1a (64-bit) with field separators, so ("ab","c") and ("a","bc") differ. */
    private class Hash64 {
        var value: Long = -0x340d631b7bdddcdbL
            private set

        private fun mix(v: Int) {
            value = (value xor v.toLong()) * 0x100000001b3L
        }

        fun add(s: String?): Hash64 {
            if (s == null) {
                mix(0x1FFFF)
            } else {
                for (ch in s) mix(ch.code)
                mix(0x10000)
            }
            return this
        }

        fun add(l: Long): Hash64 {
            for (shift in 0 until 64 step 16) mix(((l ushr shift) and 0xFFFF).toInt())
            return this
        }
    }

    companion object {
        const val DEFAULT_MAX_SNAPSHOTS = 8
        const val MODE_UNCHANGED = "unchanged"
        const val MODE_DELTA = "delta"

        /** Beyond this share of touched nodes a delta is no smaller than the tree itself. */
        private const val MAX_DELTA_RATIO = 0.6
        private const val MIN_NODES_FOR_FULL_FALLBACK = 20

        private fun refNumber(ref: String): Int = ref.removePrefix("@").toIntOrNull() ?: 0

        fun remapTree(tree: TreeSnapshotResponse, refMap: Map<String, String>): TreeSnapshotResponse {
            if (refMap.isEmpty()) return tree
            return tree.copy(windows = tree.windows.map { wt -> wt.copy(root = wt.root?.let { remapNode(it, refMap) }) })
        }

        private fun remapNode(node: UiNodeDto, refMap: Map<String, String>): UiNodeDto = node.copy(
            ref = refMap[node.ref] ?: node.ref,
            children = node.children.map { remapNode(it, refMap) },
        )

        fun formatCompactDiff(diff: TreeDiffResponse): String = buildString {
            appendLine(
                "# Snapshot ${diff.snapshotId} (base=${diff.baseSnapshotId}, diff=${diff.diffMode}, nodes=${diff.totalNodes}, " +
                    "added=${diff.added.size}, removed=${diff.removed.size}, changed=${diff.changed.size})",
            )
            for (w in diff.windowStates) appendLine(UiTreeExtractor.formatCompactWindow(w))
            if (diff.removed.isNotEmpty()) appendLine("- ${diff.removed.joinToString(" ")}")
            for (n in diff.changed) appendLine("~ ${UiTreeExtractor.formatCompactNode(n.toNode())} parent=${n.parentRef ?: "-"}")
            for (n in diff.added) appendLine("+ ${UiTreeExtractor.formatCompactNode(n.toNode())} parent=${n.parentRef ?: "-"}")
        }

        /**
         * Computes a deterministic SHA-256 hex fingerprint over a sanitized [TreeSnapshotResponse],
         * excluding volatile fields (`snapshotId`, `timestampMs`) so identical UI states yield
         * identical hashes across polls.
         */
        fun computeTreeFingerprint(tree: TreeSnapshotResponse): String {
            val md = MessageDigest.getInstance("SHA-256")
            fun feed(s: String?) {
                if (s == null) {
                    md.update(0x00)
                } else {
                    val bytes = s.toByteArray(StandardCharsets.UTF_8)
                    md.update(0x01)
                    md.update(bytes)
                }
                md.update(0x1F)
            }
            fun feedInt(v: Int) {
                md.update((v ushr 24).toByte())
                md.update((v ushr 16).toByte())
                md.update((v ushr 8).toByte())
                md.update(v.toByte())
            }
            fun feedNode(node: UiNodeDto, depth: Int) {
                feedInt(depth)
                feedInt(node.windowId)
                feed(node.className)
                feed(node.packageName)
                feed(node.viewId)
                feed(node.text)
                feed(node.contentDescription)
                feed(node.hint)
                feed(node.stateDescription)
                feedInt(node.bounds.left)
                feedInt(node.bounds.top)
                feedInt(node.bounds.right)
                feedInt(node.bounds.bottom)
                var flags = 0
                if (node.clickable) flags = flags or 1
                if (node.longClickable) flags = flags or 2
                if (node.scrollable) flags = flags or 4
                if (node.editable) flags = flags or 8
                if (node.checkable) flags = flags or 16
                if (node.checked) flags = flags or 32
                if (node.selected) flags = flags or 64
                if (node.focused) flags = flags or 128
                if (node.enabled) flags = flags or 256
                if (node.visible) flags = flags or 512
                if (node.password) flags = flags or 1024
                feedInt(flags)
                feedInt(node.actions.size)
                for (act in node.actions) feed(act)
                feedInt(node.children.size)
                for (child in node.children) feedNode(child, depth + 1)
            }

            feedInt(if (tree.truncated) 1 else 0)
            feedInt(tree.windows.size)
            for (wt in tree.windows) {
                val w = wt.window
                feedInt(w.id)
                feed(w.packageName)
                feed(w.title)
                feedInt(w.type)
                feedInt(w.layer)
                feedInt(w.displayId)
                feedInt(if (w.active) 1 else 0)
                feedInt(if (w.focused) 1 else 0)
                feedInt(w.bounds.left)
                feedInt(w.bounds.top)
                feedInt(w.bounds.right)
                feedInt(w.bounds.bottom)
                if (wt.root != null) {
                    md.update(0x02)
                    feedNode(wt.root, 0)
                } else {
                    md.update(0x03)
                }
            }
            return LocalHttpServer.bytesToHex(md.digest())
        }
    }
}

sealed interface WaitStablePollOutcome {
    data class Snapshot(val tree: TreeSnapshotResponse) : WaitStablePollOutcome
    data class Stopped(val epoch: Long, val reason: String?) : WaitStablePollOutcome
    data class Denied(val ruleId: String) : WaitStablePollOutcome
}

sealed interface WaitStableResult {
    data class Done(val httpStatus: Int, val response: WaitStableResponse) : WaitStableResult
    data class Stopped(val epoch: Long, val reason: String?) : WaitStableResult
    data class Denied(val ruleId: String) : WaitStableResult
}

/**
 * Pure-Kotlin UI tree stability poller powering `POST /v1/wait_stable`.
 * Polls sanitized tree snapshots until the structural SHA-256 fingerprint remains unchanged
 * for at least [WaitStableRequest.stableMs] (with >=2 consecutive matching polls), or times out.
 */
object WaitStableEngine {
    const val DEFAULT_STABLE_MS: Long = 400L
    const val MIN_STABLE_MS: Long = 50L
    const val MAX_STABLE_MS: Long = 10_000L
    const val MIN_TIMEOUT_MS: Long = 100L
    const val MAX_TIMEOUT_MS: Long = 30_000L
    const val MIN_POLL_MS: Long = 40L
    const val MAX_POLL_MS: Long = 1_000L

    fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * Returns true only when the snapshot contains at least one window and satisfies any
     * explicitly requested [WaitStableRequest.windowId] or [WaitStableRequest.pkg] filter.
     * An empty window list or missing target window must NEVER be considered stable.
     */
    fun isValidStableSnapshot(req: WaitStableRequest, tree: TreeSnapshotResponse): Boolean {
        if (tree.windows.isEmpty()) return false
        if (req.windowId != null && tree.windows.none { it.window.id == req.windowId }) {
            return false
        }
        val targetPkg = req.pkg?.trim()?.takeIf { it.isNotEmpty() }
        if (targetPkg != null && tree.windows.none { it.window.packageName.equals(targetPkg, ignoreCase = true) }) {
            return false
        }
        return true
    }

    suspend fun awaitStable(
        req: WaitStableRequest,
        pollTree: suspend () -> WaitStablePollOutcome,
        nowMs: () -> Long = { monotonicNowMs() },
        sleepFn: (suspend (Long) -> Unit)? = null,
        stopEpochProvider: (() -> Long)? = null,
        onCommitFinal: (suspend () -> WaitStablePollOutcome)? = null,
    ): WaitStableResult {
        val stableTargetMs = req.stableMs.coerceIn(MIN_STABLE_MS, MAX_STABLE_MS)
        val timeoutMs = req.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS).coerceAtLeast(stableTargetMs)
        val pollMs = req.pollMs.coerceIn(MIN_POLL_MS, MAX_POLL_MS)
        val format = req.format.trim().lowercase()

        val initialStopEpoch = stopEpochProvider?.invoke()
        fun checkEpochStopped(): WaitStableResult.Stopped? {
            val epochFn = stopEpochProvider ?: return null
            val initEpoch = initialStopEpoch ?: return null
            val currentEpoch = epochFn()
            if (currentEpoch != initEpoch) {
                return WaitStableResult.Stopped(
                    epoch = currentEpoch,
                    reason = "Emergency stop epoch changed during wait_stable (initial=$initEpoch, current=$currentEpoch)",
                )
            }
            return null
        }

        val startMs = nowMs()
        var polls = 0
        var lastHash: String? = null
        var stableSinceMs = startMs
        var consecutiveMatches = 0
        var lastInvalidReason: String? = null

        while (true) {
            checkEpochStopped()?.let { return it }
            when (val outcome = pollTree()) {
                is WaitStablePollOutcome.Stopped -> return WaitStableResult.Stopped(outcome.epoch, outcome.reason)
                is WaitStablePollOutcome.Denied -> return WaitStableResult.Denied(outcome.ruleId)
                is WaitStablePollOutcome.Snapshot -> {
                    checkEpochStopped()?.let { return it }
                    val now = nowMs()
                    val tree = outcome.tree
                    polls++
                    var justCommittedTree: TreeSnapshotResponse? = null
                    if (!isValidStableSnapshot(req, tree)) {
                        lastHash = null
                        stableSinceMs = now
                        consecutiveMatches = 0
                        lastInvalidReason = if (tree.windows.isEmpty()) {
                            "empty window list"
                        } else {
                            "target window not found"
                        }
                    } else {
                        lastInvalidReason = null
                        val hash = TreeDiffEngine.computeTreeFingerprint(tree)
                        if (hash == lastHash) {
                            consecutiveMatches++
                            val stableDuration = (now - stableSinceMs).coerceAtLeast(0L)
                            if (consecutiveMatches >= 2 && stableDuration >= stableTargetMs) {
                                checkEpochStopped()?.let { return it }
                                val finalTree = if (onCommitFinal != null) {
                                    when (val commitOutcome = onCommitFinal()) {
                                        is WaitStablePollOutcome.Stopped ->
                                            return WaitStableResult.Stopped(commitOutcome.epoch, commitOutcome.reason)
                                        is WaitStablePollOutcome.Denied ->
                                            return WaitStableResult.Denied(commitOutcome.ruleId)
                                        is WaitStablePollOutcome.Snapshot -> commitOutcome.tree
                                    }
                                } else {
                                    tree
                                }
                                checkEpochStopped()?.let { return it }
                                if (onCommitFinal != null) {
                                    justCommittedTree = finalTree
                                }
                                if (isValidStableSnapshot(req, finalTree)) {
                                    val finalHash = TreeDiffEngine.computeTreeFingerprint(finalTree)
                                    if (onCommitFinal == null || finalHash == hash) {
                                        val elapsed = (nowMs() - startMs).coerceAtLeast(0L)
                                        val compact = if (req.includeTree && (format == "compact" || format == "text")) {
                                            UiTreeExtractor.formatCompactTree(finalTree)
                                        } else {
                                            null
                                        }
                                        val jsonTree = if (req.includeTree && format == "json") finalTree else null
                                        return WaitStableResult.Done(
                                            httpStatus = 200,
                                            response = WaitStableResponse(
                                                ok = true,
                                                stable = true,
                                                elapsedMs = elapsed,
                                                stableMs = stableDuration,
                                                polls = polls,
                                                treeHash = finalHash,
                                                snapshotId = finalTree.snapshotId,
                                                totalNodes = finalTree.totalNodes,
                                                compactTree = compact,
                                                tree = jsonTree,
                                                detail = "UI tree stabilized for ${stableDuration}ms after $polls polls",
                                            ),
                                        )
                                    } else {
                                        // Tree drifted between stability poll and final commit; do NOT report stable.
                                        lastHash = finalHash
                                        stableSinceMs = nowMs()
                                        consecutiveMatches = 1
                                        lastInvalidReason = null
                                    }
                                } else {
                                    lastHash = null
                                    stableSinceMs = nowMs()
                                    consecutiveMatches = 0
                                    lastInvalidReason = "target window disappeared before final commit"
                                }
                            }
                        } else {
                            lastHash = hash
                            stableSinceMs = now
                            consecutiveMatches = 1
                        }
                    }

                    val nowAfterEval = nowMs()
                    val elapsed = (nowAfterEval - startMs).coerceAtLeast(0L)
                    if (elapsed >= timeoutMs) {
                        checkEpochStopped()?.let { return it }
                        val (timeoutTree, timeoutSnapshotId) = when {
                            justCommittedTree != null -> justCommittedTree to justCommittedTree.snapshotId
                            onCommitFinal != null -> {
                                val committed = when (val commitOutcome = onCommitFinal()) {
                                    is WaitStablePollOutcome.Stopped ->
                                        return WaitStableResult.Stopped(commitOutcome.epoch, commitOutcome.reason)
                                    is WaitStablePollOutcome.Denied ->
                                        return WaitStableResult.Denied(commitOutcome.ruleId)
                                    is WaitStablePollOutcome.Snapshot -> commitOutcome.tree
                                }
                                checkEpochStopped()?.let { return it }
                                committed to committed.snapshotId
                            }
                            else -> UiTreeExtractor.clearEphemeralRefs(tree) to null
                        }
                        val timeoutHash = if (isValidStableSnapshot(req, timeoutTree)) {
                            TreeDiffEngine.computeTreeFingerprint(timeoutTree)
                        } else {
                            lastHash
                        }
                        val finalElapsed = (nowMs() - startMs).coerceAtLeast(0L)
                        val compact = if (req.includeTree && (format == "compact" || format == "text")) {
                            UiTreeExtractor.formatCompactTree(timeoutTree)
                        } else {
                            null
                        }
                        val jsonTree = if (req.includeTree && format == "json") timeoutTree else null
                        val detailMsg = if (lastInvalidReason != null) {
                            "UI tree did not stabilize ($lastInvalidReason) within ${timeoutMs}ms"
                        } else {
                            "UI tree did not stabilize for ${stableTargetMs}ms within ${timeoutMs}ms"
                        }
                        return WaitStableResult.Done(
                            httpStatus = 408,
                            response = WaitStableResponse(
                                ok = false,
                                stable = false,
                                elapsedMs = finalElapsed,
                                stableMs = if (lastHash != null) (nowAfterEval - stableSinceMs).coerceAtLeast(0L) else 0L,
                                polls = polls,
                                treeHash = timeoutHash,
                                snapshotId = timeoutSnapshotId,
                                totalNodes = timeoutTree.totalNodes,
                                compactTree = compact,
                                tree = jsonTree,
                                detail = detailMsg,
                                errorCode = "WAIT_STABLE_TIMEOUT",
                            ),
                        )
                    }
                    val remaining = (timeoutMs - elapsed).coerceAtLeast(1L)
                    val waitMs = minOf(pollMs, remaining)
                    if (sleepFn != null) sleepFn(waitMs) else delay(waitMs)
                    checkEpochStopped()?.let { return it }
                }
            }
        }
    }
}
