package dev.lethewind.picocu

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.atomic.AtomicLong

data class RefEntry(
    val ref: String,
    val snapshotId: Long,
    val windowId: Int,
    val node: AccessibilityNodeInfo,
    val dto: UiNodeDto,
)

sealed class RefLookupResult<out T> {
    data class Found<T>(val entry: T, val snapshotId: Long) : RefLookupResult<T>()
    data class NotFound(val ref: String, val currentSnapshotId: Long) : RefLookupResult<Nothing>()
    data class StaleSnapshot(
        val ref: String,
        val requestedSnapshotId: Long,
        val currentSnapshotId: Long,
    ) : RefLookupResult<Nothing>()
    data class NodeExpired(val ref: String, val currentSnapshotId: Long) : RefLookupResult<Nothing>()
}

/**
 * Pure-Kotlin atomic snapshot store for @ref handles with monotonically increasing snapshotId.
 * Separated so snapshot versioning & staleness rules can be directly unit-tested on JVM.
 */
class RefSnapshotStore<T> {
    private data class Snapshot<T>(
        val snapshotId: Long,
        val refs: Map<String, T>,
    )

    private val snapshotCounter = AtomicLong(0L)

    @Volatile
    private var current: Snapshot<T> = Snapshot(0L, emptyMap())

    val lastSnapshotId: Long
        get() = current.snapshotId

    fun nextSnapshotId(): Long = snapshotCounter.incrementAndGet()

    fun commit(snapshotId: Long, refs: Map<String, T>) {
        current = Snapshot(snapshotId, HashMap(refs))
    }

    fun values(): Collection<T> = current.refs.values

    /** Swaps the entry behind [ref] if [snapshotId] is still the current snapshot. */
    fun replace(ref: String, snapshotId: Long, entry: T) {
        val snap = current
        if (snap.snapshotId != snapshotId || ref !in snap.refs) return
        current = Snapshot(snapshotId, HashMap(snap.refs).apply { put(ref, entry) })
    }

    fun resolve(
        ref: String,
        expectedSnapshotId: Long? = null,
        isAlive: (T) -> Boolean = { true },
    ): RefLookupResult<T> {
        val normalized = normalizeRef(ref)
        val snap = current
        if (expectedSnapshotId != null && expectedSnapshotId != snap.snapshotId) {
            return RefLookupResult.StaleSnapshot(
                ref = normalized,
                requestedSnapshotId = expectedSnapshotId,
                currentSnapshotId = snap.snapshotId,
            )
        }
        val entry = snap.refs[normalized]
            ?: return RefLookupResult.NotFound(ref = normalized, currentSnapshotId = snap.snapshotId)
        if (!isAlive(entry)) {
            return RefLookupResult.NodeExpired(ref = normalized, currentSnapshotId = snap.snapshotId)
        }
        return RefLookupResult.Found(entry = entry, snapshotId = snap.snapshotId)
    }

    companion object {
        fun normalizeRef(ref: String): String =
            if (ref.startsWith("@")) ref.trim() else "@${ref.trim()}"
    }
}

/**
 * Exact identity used to re-bind an expired `@ref`. Matching is strict equality on every field;
 * a class name alone, or a redacted label, is not an identity.
 */
data class RefFingerprint(
    val packageName: String?,
    val viewId: String?,
    val className: String?,
    val text: String?,
    val contentDescription: String?,
) {
    val isIdentifying: Boolean
        get() {
            val labels = listOf(viewId, text, contentDescription)
            return labels.any { !it.isNullOrBlank() } && labels.none { it == SensitiveScreenGuard.REDACTED_PLACEHOLDER }
        }

    /** Returns the single exact match, or null for zero, multiple, or an unidentifying fingerprint. */
    fun <T> findUnique(candidates: Iterable<Pair<RefFingerprint, T>>): T? {
        if (!isIdentifying) return null
        var found: Pair<RefFingerprint, T>? = null
        for (c in candidates) {
            if (c.first != this) continue
            if (found != null) return null
            found = c
        }
        return found?.second
    }
}

/** A dumped tree whose refs are not yet visible to clients; see [UiTreeExtractor.commitTree]. */
class CapturedTree internal constructor(
    val response: TreeSnapshotResponse,
    internal val refs: Map<String, RefEntry>,
)

class UiTreeExtractor {
    private val refStore = RefSnapshotStore<RefEntry>()

    val lastSnapshotId: Long
        get() = refStore.lastSnapshotId

    fun resolveRefDetailed(ref: String, expectedSnapshotId: Long? = null): RefLookupResult<RefEntry> {
        return refStore.resolve(
            ref = ref,
            expectedSnapshotId = expectedSnapshotId,
            isAlive = { entry -> runCatching { entry.node.refresh() }.getOrDefault(false) },
        )
    }

    /** Entry recorded for [ref] even if its node has expired; for guard metadata only, never for acting. */
    fun peekRef(ref: String, expectedSnapshotId: Long? = null): RefEntry? =
        (refStore.resolve(ref, expectedSnapshotId) as? RefLookupResult.Found)?.entry

    /**
     * Re-binds an expired `@ref` to its unique exact match inside the SAME, still-open window.
     * [isTargetAllowed] must re-run the sensitive-screen guard on the match. Returns null (caller reports
     * STALE_REF) when the window is gone or changed package, the scan was cut short, or the match is
     * missing or ambiguous.
     */
    fun relocateExpiredRef(
        service: AccessibilityService,
        ref: String,
        snapshotId: Long,
        windowRoot: (windowId: Int) -> AccessibilityNodeInfo? = { id ->
            WindowFactsCollector.collectAllRawWindows(service).firstOrNull { it.second.id == id }
                ?.let { (_, w) -> runCatching { w.root }.getOrNull() }
        },
        isTargetAllowed: (windowId: Int, node: AccessibilityNodeInfo) -> Boolean,
    ): RefEntry? {
        val stale = peekRef(ref, snapshotId) ?: return null
        val wanted = with(stale.dto) { RefFingerprint(packageName, viewId, className, text, contentDescription) }
        if (!wanted.isIdentifying) return null
        val root = windowRoot(stale.windowId) ?: return null

        val candidates = ArrayList<Pair<RefFingerprint, AccessibilityNodeInfo>>()
        var visited = 0
        var complete = true
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > RELOCATE_MAX_DEPTH || ++visited > RELOCATE_MAX_NODES) {
                complete = false
                return
            }
            if (depth > 0 && !node.isVisibleToUser) return
            candidates.add(
                RefFingerprint(
                    packageName = node.packageName?.toString(),
                    viewId = node.viewIdResourceName,
                    className = node.className?.toString(),
                    text = node.text?.toString(),
                    contentDescription = node.contentDescription?.toString(),
                ) to node,
            )
            for (i in 0 until node.childCount) {
                val child = runCatching { node.getChild(i) }.getOrNull()
                if (child == null) {
                    // An unreadable subtree could hide a second match
                    complete = false
                    continue
                }
                walk(child, depth + 1)
                if (visited > RELOCATE_MAX_NODES) return
            }
        }
        walk(root, 0)
        if (!complete) return null

        val match = wanted.findUnique(candidates) ?: return null
        if (!isTargetAllowed(stale.windowId, match)) return null
        val rebound = stale.copy(node = match)
        refStore.replace(stale.ref, snapshotId, rebound)
        return rebound
    }

    fun resolveRef(ref: String, expectedSnapshotId: Long? = null): RefEntry? {
        return when (val res = resolveRefDetailed(ref, expectedSnapshotId)) {
            is RefLookupResult.Found -> res.entry
            else -> null
        }
    }

    fun getWindows(service: AccessibilityService): List<WindowSnapshot> {
        val rawWindows = WindowFactsCollector.collectAllRawWindows(service)
        if (rawWindows.isNotEmpty()) {
            return rawWindows
                .sortedWith(
                    compareByDescending<Pair<Int, AccessibilityWindowInfo>> { it.second.isActive }
                        .thenByDescending { it.second.isFocused }
                        .thenByDescending { it.second.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                        .thenByDescending { it.second.layer }
                )
                .map { (dispId, w) -> toWindowSnapshot(w, dispId) }
        }
        val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull() ?: return emptyList()
        val rect = Rect()
        activeRoot.getBoundsInScreen(rect)
        return listOf(
            WindowSnapshot(
                id = activeRoot.windowId,
                title = null,
                packageName = activeRoot.packageName?.toString(),
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                typeName = "APPLICATION",
                layer = 0,
                displayId = 0,
                active = true,
                focused = true,
                accessibilityFocused = false,
                pictureInPicture = false,
                hasRoot = true,
                bounds = rect.toBoundsDto(),
            )
        )
    }

    fun selectTargetWindow(
        service: AccessibilityService,
        windowId: Int? = null,
        pkg: String? = null,
        recentTargetWindowId: Int? = null,
        recentTargetPackage: String? = null,
        excludeOwnWindow: Boolean = false,
    ): WindowSnapshot? {
        val wins = getWindows(service)
        return TargetWindowSelector.selectTargetWindow(
            windows = wins,
            windowId = windowId,
            pkg = pkg,
            ownPackage = service.packageName ?: DeviceFacts.DEFAULT_OWN_PACKAGE,
            recentTargetWindowId = recentTargetWindowId,
            recentTargetPackage = recentTargetPackage,
            excludeOwnWindow = excludeOwnWindow,
        )
    }

    fun dumpTree(
        service: AccessibilityService,
        windowId: Int? = null,
        pkg: String? = null,
        allWindows: Boolean = false,
        maxDepth: Int = 30,
        maxNodes: Int = 800,
        visibleOnly: Boolean = true,
        interactiveOnly: Boolean = false,
        windowVerdicts: Map<Int, GuardVerdict> = emptyMap(),
        commitToRefStore: Boolean = true,
    ): TreeSnapshotResponse {
        return dumpTreeWithRefs(
            service = service,
            windowId = windowId,
            pkg = pkg,
            allWindows = allWindows,
            maxDepth = maxDepth,
            maxNodes = maxNodes,
            visibleOnly = visibleOnly,
            interactiveOnly = interactiveOnly,
            windowVerdicts = windowVerdicts,
            commitToRefStore = commitToRefStore,
        ).first
    }

    /**
     * Dumps a tree under a fresh snapshot id WITHOUT publishing its refs, so [TreeDiffEngine] can first
     * decide which refs and snapshot id the client will see. Must be followed by [commitTree].
     */
    fun captureTree(
        service: AccessibilityService,
        windowId: Int?,
        pkg: String?,
        allWindows: Boolean,
        maxDepth: Int,
        maxNodes: Int,
        visibleOnly: Boolean,
        interactiveOnly: Boolean,
        windowVerdicts: Map<Int, GuardVerdict>,
    ): CapturedTree {
        val (resp, refs) = dumpTreeWithRefs(
            service = service,
            windowId = windowId,
            pkg = pkg,
            allWindows = allWindows,
            maxDepth = maxDepth,
            maxNodes = maxNodes,
            visibleOnly = visibleOnly,
            interactiveOnly = interactiveOnly,
            windowVerdicts = windowVerdicts,
            commitToRefStore = false,
            snapshotId = refStore.nextSnapshotId(),
        )
        return CapturedTree(resp, refs)
    }

    fun commitTree(captured: CapturedTree, snapshotId: Long, refMap: Map<String, String>) {
        val remappedDtos = HashMap<String, UiNodeDto>()
        fun collect(node: UiNodeDto) {
            remappedDtos[node.ref] = node
            node.children.forEach { collect(it) }
        }
        TreeDiffEngine.remapTree(captured.response, refMap).windows.forEach { wt -> wt.root?.let { collect(it) } }
        val published = HashMap<String, RefEntry>(captured.refs.size * 2)
        for ((oldRef, entry) in captured.refs) {
            val ref = refMap[oldRef] ?: oldRef
            published[ref] = entry.copy(ref = ref, snapshotId = snapshotId, dto = remappedDtos[ref] ?: entry.dto)
        }
        refStore.commit(snapshotId, published)
    }

    private fun dumpTreeWithRefs(
        service: AccessibilityService,
        windowId: Int? = null,
        pkg: String? = null,
        allWindows: Boolean = false,
        maxDepth: Int = 30,
        maxNodes: Int = 800,
        visibleOnly: Boolean = true,
        interactiveOnly: Boolean = false,
        windowVerdicts: Map<Int, GuardVerdict> = emptyMap(),
        commitToRefStore: Boolean = true,
        snapshotId: Long? = null,
    ): Pair<TreeSnapshotResponse, Map<String, RefEntry>> {
        val isCommittedOrPendingCommit = commitToRefStore || snapshotId != null
        val snapId = snapshotId ?: if (commitToRefStore) refStore.nextSnapshotId() else 0L
        val newRefs = LinkedHashMap<String, RefEntry>()
        var refSeq = 0
        var totalNodes = 0
        var truncated = false

        val rawWindows = WindowFactsCollector.collectAllRawWindows(service)
        val selectedRaw: List<Pair<WindowSnapshot, AccessibilityNodeInfo?>> = if (rawWindows.isNotEmpty()) {
            val mapped = rawWindows.map { (dispId, w) -> toWindowSnapshot(w, dispId) to runCatching { w.root }.getOrNull() }
                .sortedWith(
                    compareByDescending<Pair<WindowSnapshot, AccessibilityNodeInfo?>> { it.first.active }
                        .thenByDescending { it.first.focused }
                        .thenByDescending { it.first.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                        .thenByDescending { it.first.layer }
                )
            when {
                allWindows -> mapped.filter { it.second != null }
                windowId != null -> mapped.filter { it.first.id == windowId }
                !pkg.isNullOrBlank() -> mapped.filter { it.first.packageName == pkg }
                else -> {
                    val picked = mapped.firstOrNull {
                        it.first.active && it.first.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                            it.second != null && it.first.packageName != "com.picoxr.systemui"
                    } ?: mapped.firstOrNull {
                        it.first.focused && it.second != null
                    } ?: mapped.firstOrNull {
                        it.first.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                            it.second != null && it.first.packageName != "com.picoxr.systemui"
                    } ?: mapped.firstOrNull { it.second != null }
                    listOfNotNull(picked)
                }
            }
        } else {
            val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
            if (activeRoot != null) {
                val rect = Rect()
                activeRoot.getBoundsInScreen(rect)
                val snap = WindowSnapshot(
                    id = activeRoot.windowId,
                    title = null,
                    packageName = activeRoot.packageName?.toString(),
                    type = AccessibilityWindowInfo.TYPE_APPLICATION,
                    typeName = "APPLICATION",
                    layer = 0,
                    displayId = 0,
                    active = true,
                    focused = true,
                    accessibilityFocused = false,
                    pictureInPicture = false,
                    hasRoot = true,
                    bounds = rect.toBoundsDto(),
                )
                listOf(snap to activeRoot)
            } else {
                emptyList()
            }
        }

        val windowTrees = ArrayList<WindowTreeDto>(selectedRaw.size)
        for ((winSnap, rootNode) in selectedRaw) {
            // A window missing from the verdict map appeared after the guard ran: hide it, never trust it
            val verdict = windowVerdicts[winSnap.id] ?: SensitiveScreenGuard.UNVERIFIED_WINDOW
            if (verdict is GuardVerdict.Deny) {
                if (verdict.ruleId == SensitiveScreenGuard.RULE_SELF_WINDOW) {
                    continue
                }
                windowTrees.add(
                    WindowTreeDto(
                        window = winSnap.copy(title = SensitiveScreenGuard.REDACTED_PLACEHOLDER),
                        nodeCount = 0,
                        root = null,
                    ),
                )
                continue
            }
            if (rootNode == null) {
                windowTrees.add(WindowTreeDto(window = winSnap, nodeCount = 0, root = null))
                continue
            }
            val maskAllEditable = verdict is GuardVerdict.Mask
            var winNodes = 0
            fun walk(node: AccessibilityNodeInfo, depth: Int): UiNodeDto? {
                if (depth > maxDepth) {
                    truncated = true
                    return null
                }
                if (totalNodes >= maxNodes) {
                    truncated = true
                    return null
                }
                if (visibleOnly && !node.isVisibleToUser && depth > 0) {
                    return null
                }

                val children = ArrayList<UiNodeDto>()
                val childCount = node.childCount
                for (i in 0 until childCount) {
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    val childDto = walk(child, depth + 1)
                    if (childDto != null) {
                        children.add(childDto)
                    }
                    if (totalNodes >= maxNodes) {
                        truncated = true
                        break
                    }
                }

                val isInteresting = !interactiveOnly || isNodeInteresting(node) || children.isNotEmpty() || depth == 0
                if (!isInteresting) return null

                val ref = "@${++refSeq}"
                val dto = toNodeDto(node, ref, winSnap.id, children, maskAllEditable = maskAllEditable)
                newRefs[ref] = RefEntry(
                    ref = ref,
                    snapshotId = snapId,
                    windowId = winSnap.id,
                    node = node,
                    dto = dto,
                )
                totalNodes++
                winNodes++
                return dto
            }

            val rootDto = walk(rootNode, 0)
            windowTrees.add(WindowTreeDto(window = winSnap, nodeCount = winNodes, root = rootDto))
        }

        // Only explicit tree dumps commit to the global @ref snapshot store;
        // internal selector lookups (wait, click_node by selector, _pico_xr_shot) MUST NOT clobber it.
        if (commitToRefStore) {
            refStore.commit(snapId, newRefs)
        }

        val rawResp = TreeSnapshotResponse(
            ok = true,
            snapshotId = snapId,
            timestampMs = System.currentTimeMillis(),
            totalNodes = totalNodes,
            truncated = truncated,
            windows = windowTrees,
        )
        // Non-committed dumps (except captureTree, which passes an explicit snapshotId for commitTree)
        // MUST NOT leak uncommitted @ref handles or stale snapshotIds to callers.
        val resp = if (isCommittedOrPendingCommit) rawResp else clearEphemeralRefs(rawResp)
        return resp to newRefs
    }

    fun findNode(
        service: AccessibilityService,
        query: NodeQuery,
        windowVerdicts: Map<Int, GuardVerdict> = emptyMap(),
    ): RefEntry? {
        if (!query.ref.isNullOrBlank()) {
            return resolveRef(query.ref, query.snapshotId)
        }

        // Non-destructive scan: searches live UI tree WITHOUT overwriting global @ref snapshot store!
        val (_, ephemeralRefs) = dumpTreeWithRefs(
            service = service,
            windowId = query.windowId,
            pkg = query.pkg,
            allWindows = query.windowId == null && query.pkg == null,
            maxDepth = 30,
            maxNodes = 1200,
            visibleOnly = true,
            interactiveOnly = false,
            windowVerdicts = windowVerdicts,
            commitToRefStore = false,
        )

        val matches = ephemeralRefs.values
            .sortedBy { it.ref.removePrefix("@").toIntOrNull() ?: Int.MAX_VALUE }
            .filter { entry -> matchesQuery(entry.dto, query) }

        if (matches.isEmpty()) return null
        val idx = query.index.coerceIn(0, matches.lastIndex)
        val matched = matches[idx]
        // Clear ephemeral (uncommitted) @ref strings so callers like /v1/wait never receive
        // bogus @ref handles that are not registered in the global refStore.
        return matched.copy(ref = "", dto = clearEphemeralRefs(matched.dto))
    }

    companion object {
        fun clearEphemeralRefs(dto: UiNodeDto): UiNodeDto = dto.copy(
            ref = "",
            children = dto.children.map { clearEphemeralRefs(it) },
        )

        fun clearEphemeralRefs(tree: TreeSnapshotResponse): TreeSnapshotResponse = tree.copy(
            snapshotId = 0L,
            windows = tree.windows.map { wt ->
                wt.copy(root = wt.root?.let { clearEphemeralRefs(it) })
            },
        )
        fun matchesQuery(dto: UiNodeDto, q: NodeQuery): Boolean {
            if (q.windowId != null && dto.windowId != q.windowId) return false
            if (!q.pkg.isNullOrBlank() && dto.packageName != q.pkg) return false
            if (!q.text.isNullOrBlank() && dto.text != q.text) return false
            if (!q.textContains.isNullOrBlank() && (dto.text == null || !dto.text.contains(q.textContains, ignoreCase = true))) return false
            if (!q.desc.isNullOrBlank() && dto.contentDescription != q.desc) return false
            if (!q.descContains.isNullOrBlank() && (dto.contentDescription == null || !dto.contentDescription.contains(q.descContains, ignoreCase = true))) return false
            if (!q.viewId.isNullOrBlank() && (dto.viewId == null || !dto.viewId.endsWith(q.viewId))) return false
            if (!q.className.isNullOrBlank() &&
                dto.className != q.className &&
                dto.shortClass != q.className
            ) return false
            return true
        }

        fun formatCompactTree(resp: TreeSnapshotResponse): String = buildString {
            val snapHeader = if (resp.snapshotId > 0L) "Snapshot ${resp.snapshotId}" else "Snapshot uncommitted"
            appendLine("# $snapHeader (nodes=${resp.totalNodes}, truncated=${resp.truncated})")
            for (wt in resp.windows) {
                val w = wt.window
                val flags = buildList {
                    if (w.active) add("active")
                    if (w.focused) add("focused")
                    add("layer=${w.layer}")
                    add("display=${w.displayId}")
                }.joinToString(",")
                appendLine(
                    "## Window id=${w.id} pkg=${w.packageName ?: "?"} title=${quoteOrNull(w.title)} " +
                        "bounds=(${w.bounds.left},${w.bounds.top},${w.bounds.right},${w.bounds.bottom}) [$flags]"
                )
                fun emit(node: UiNodeDto, indent: Int) {
                    val hasLabel = !node.text.isNullOrBlank() ||
                        !node.contentDescription.isNullOrBlank() ||
                        !node.viewId.isNullOrBlank() ||
                        node.clickable || node.editable || node.scrollable || node.checkable
                    if (hasLabel || indent == 0) {
                        repeat(indent.coerceAtMost(12)) { append("  ") }
                        appendLine(formatCompactNode(node))
                    }
                    val nextIndent = if (hasLabel || indent == 0) indent + 1 else indent
                    for (c in node.children) {
                        emit(c, nextIndent)
                    }
                }
                wt.root?.let { emit(it, 0) }
            }
        }

        fun formatCompactNode(node: UiNodeDto): String = buildString {
            if (node.ref.isNotEmpty()) {
                append("[${node.ref} ${node.shortClass ?: "Node"}")
            } else {
                append("[${node.shortClass ?: "Node"}")
            }
            if (!node.text.isNullOrBlank()) append(" text=${quoteOrNull(truncate(node.text, 80))}")
            if (!node.contentDescription.isNullOrBlank()) append(" desc=${quoteOrNull(truncate(node.contentDescription, 80))}")
            if (!node.viewId.isNullOrBlank()) append(" id=${node.viewId.substringAfterLast('/')}")
            append(" (${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom})")
            val attrs = buildList {
                if (node.clickable) add("click")
                if (node.longClickable) add("longClick")
                if (node.editable) add("edit")
                if (node.scrollable) add("scroll")
                if (node.checked) add("checked")
                if (node.selected) add("selected")
                if (node.focused) add("focused")
                if (!node.enabled) add("disabled")
            }
            if (attrs.isNotEmpty()) append(" ${attrs.joinToString(",")}")
            append("]")
        }

        private const val RELOCATE_MAX_DEPTH = 80
        private const val RELOCATE_MAX_NODES = 3000

        private fun isNodeInteresting(node: AccessibilityNodeInfo): Boolean {
            return node.isClickable ||
                node.isLongClickable ||
                node.isEditable ||
                node.isScrollable ||
                node.isCheckable ||
                !node.text.isNullOrBlank() ||
                !node.contentDescription.isNullOrBlank() ||
                !node.viewIdResourceName.isNullOrBlank()
        }

        private fun toWindowSnapshot(w: AccessibilityWindowInfo, displayId: Int = if (Build.VERSION.SDK_INT >= 30) w.displayId else 0): WindowSnapshot {
            val rect = Rect()
            w.getBoundsInScreen(rect)
            val root = runCatching { w.root }.getOrNull()
            val pkg = root?.packageName?.toString()
            return WindowSnapshot(
                id = w.id,
                title = w.title?.toString(),
                packageName = pkg,
                type = w.type,
                typeName = windowTypeName(w.type),
                layer = w.layer,
                displayId = displayId,
                active = w.isActive,
                focused = w.isFocused,
                accessibilityFocused = w.isAccessibilityFocused,
                pictureInPicture = w.isInPictureInPictureMode,
                hasRoot = root != null,
                bounds = rect.toBoundsDto(),
            )
        }

        private fun toNodeDto(
            node: AccessibilityNodeInfo,
            ref: String,
            windowId: Int,
            children: List<UiNodeDto>,
            maskAllEditable: Boolean = false,
        ): UiNodeDto {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val bounds = rect.toBoundsDto()
            val fullClass = node.className?.toString()
            val shortClass = fullClass?.substringAfterLast('.')
            val actions = node.actionList.mapNotNull { actionName(it.id) }.distinct()
            val stateDesc = if (Build.VERSION.SDK_INT >= 30) node.stateDescription?.toString() else null
            val rawText = node.text?.toString()
            val rawDesc = node.contentDescription?.toString()
            val rawHint = node.hintText?.toString()

            val isSensitive = node.isPassword ||
                SensitiveScreenGuard.isPasswordInputType(node.inputType) ||
                (maskAllEditable && node.isEditable) ||
                (node.isEditable && SensitiveScreenGuard.isOtpNode(
                    NodeFacts(
                        bounds = bounds,
                        isPassword = node.isPassword,
                        inputType = node.inputType,
                        editable = node.isEditable,
                        viewId = node.viewIdResourceName,
                        contentDescription = rawDesc,
                        hint = rawHint,
                    ),
                ))

            return UiNodeDto(
                ref = ref,
                windowId = windowId,
                className = fullClass,
                shortClass = shortClass,
                packageName = node.packageName?.toString(),
                viewId = node.viewIdResourceName,
                text = if (isSensitive) SensitiveScreenGuard.REDACTED_PLACEHOLDER else rawText,
                contentDescription = if (isSensitive && rawDesc != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else rawDesc,
                hint = if (isSensitive && rawHint != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else rawHint,
                stateDescription = if (isSensitive && stateDesc != null) SensitiveScreenGuard.REDACTED_PLACEHOLDER else stateDesc,
                bounds = bounds,
                center = listOf(bounds.centerX, bounds.centerY),
                clickable = node.isClickable,
                longClickable = node.isLongClickable,
                scrollable = node.isScrollable,
                editable = node.isEditable,
                checkable = node.isCheckable,
                checked = node.isChecked,
                selected = node.isSelected,
                focused = node.isFocused,
                enabled = node.isEnabled,
                visible = node.isVisibleToUser,
                password = node.isPassword || SensitiveScreenGuard.isPasswordInputType(node.inputType),
                actions = actions,
                children = children,
            )
        }

        private fun Rect.toBoundsDto(): BoundsDto = BoundsDto(left, top, right, bottom)

        private fun windowTypeName(type: Int): String = when (type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> "APPLICATION"
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "INPUT_METHOD"
            AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "ACCESSIBILITY_OVERLAY"
            AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "SPLIT_SCREEN_DIVIDER"
            else -> "TYPE_$type"
        }

        private fun actionName(id: Int): String? = when (id) {
            AccessibilityNodeInfo.ACTION_CLICK -> "click"
            AccessibilityNodeInfo.ACTION_LONG_CLICK -> "long_click"
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> "scroll_forward"
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> "scroll_backward"
            AccessibilityNodeInfo.ACTION_SET_TEXT -> "set_text"
            AccessibilityNodeInfo.ACTION_FOCUS -> "focus"
            AccessibilityNodeInfo.ACTION_SELECT -> "select"
            AccessibilityNodeInfo.ACTION_EXPAND -> "expand"
            AccessibilityNodeInfo.ACTION_COLLAPSE -> "collapse"
            AccessibilityNodeInfo.ACTION_DISMISS -> "dismiss"
            else -> null
        }

        private fun truncate(s: String, max: Int): String =
            if (s.length <= max) s else s.take(max - 1) + "…"

        private fun quoteOrNull(s: String?): String {
            if (s == null) return "null"
            val clean = s.replace("\n", "\\n").replace("\r", "").replace("\"", "\\\"")
            return "\"$clean\""
        }
    }
}
