package dev.lethewind.picocu

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeExtractorTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun sampleNode(
        ref: String = "@1",
        text: String? = "推荐",
        desc: String? = null,
        viewId: String? = "dev.lethewind.bilispace:id/tab_home",
        clickable: Boolean = true,
        children: List<UiNodeDto> = emptyList(),
    ) = UiNodeDto(
        ref = ref,
        windowId = 486,
        className = "android.widget.Button",
        shortClass = "Button",
        packageName = "dev.lethewind.bilispace",
        viewId = viewId,
        text = text,
        contentDescription = desc,
        bounds = BoundsDto(100, 50, 220, 110),
        center = listOf(160, 80),
        clickable = clickable,
        children = children,
    )

    @Test
    fun matchesQuerySelectorsAccurately() {
        val n = sampleNode(text = "人工智能趋势", desc = "搜索按钮")
        assertTrue(UiTreeExtractor.matchesQuery(n, NodeQuery(text = "人工智能趋势")))
        assertTrue(UiTreeExtractor.matchesQuery(n, NodeQuery(textContains = "智能")))
        assertTrue(UiTreeExtractor.matchesQuery(n, NodeQuery(desc = "搜索按钮")))
        assertTrue(UiTreeExtractor.matchesQuery(n, NodeQuery(viewId = "tab_home")))
        assertTrue(UiTreeExtractor.matchesQuery(n, NodeQuery(className = "Button")))
        assertFalse(UiTreeExtractor.matchesQuery(n, NodeQuery(text = "其他")))
        assertFalse(UiTreeExtractor.matchesQuery(n, NodeQuery(pkg = "com.other.app")))
    }

    @Test
    fun refSnapshotStoreTracksMonotonicSnapshotIdsAndRejectsStaleOrExpiredRefs() {
        val store = RefSnapshotStore<String>()
        assertEquals(0L, store.lastSnapshotId)

        val snap1 = store.nextSnapshotId()
        assertEquals(1L, snap1)
        store.commit(snap1, mapOf("@1" to "node_a", "@2" to "node_b"))
        assertEquals(1L, store.lastSnapshotId)

        // Valid lookup with and without snapshotId
        val found1 = store.resolve("@1", expectedSnapshotId = 1L)
        assertTrue(found1 is RefLookupResult.Found)
        assertEquals("node_a", (found1 as RefLookupResult.Found).entry)

        val foundNormalized = store.resolve("2")
        assertTrue(foundNormalized is RefLookupResult.Found)
        assertEquals("node_b", (foundNormalized as RefLookupResult.Found).entry)

        // Missing ref -> NotFound
        val missing = store.resolve("@99")
        assertTrue(missing is RefLookupResult.NotFound)
        assertEquals(1L, (missing as RefLookupResult.NotFound).currentSnapshotId)

        // Detached/expired node -> NodeExpired
        val expired = store.resolve("@1", isAlive = { false })
        assertTrue(expired is RefLookupResult.NodeExpired)

        // Commit next snapshot -> old snapshotId becomes StaleSnapshot
        val snap2 = store.nextSnapshotId()
        assertEquals(2L, snap2)
        store.commit(snap2, mapOf("@1" to "node_c"))
        assertEquals(2L, store.lastSnapshotId)

        val stale = store.resolve("@1", expectedSnapshotId = 1L)
        assertTrue(stale is RefLookupResult.StaleSnapshot)
        assertEquals(1L, (stale as RefLookupResult.StaleSnapshot).requestedSnapshotId)
        assertEquals(2L, stale.currentSnapshotId)

        // Ref @2 no longer exists in snapshot 2
        val gone = store.resolve("@2")
        assertTrue(gone is RefLookupResult.NotFound)
    }

    @Test
    fun formatsCompactTreeForLlmConsumption() {
        val child = sampleNode(ref = "@2", text = "搜索", viewId = "dev.lethewind.bilispace:id/btn_search")
        val plain = sampleNode(text = null, viewId = null, clickable = false)
        val root = plain.copy(children = listOf(
            child,
            plain.copy(ref = "@3", stateDescription = "第 3 页"),
            plain.copy(ref = "@4", actions = listOf("expand")),
            plain.copy(ref = "@5"),
        ))
        val win = WindowSnapshot(
            id = 486,
            title = "哔哩空间",
            packageName = "dev.lethewind.bilispace",
            type = 1,
            typeName = "APPLICATION",
            layer = 2,
            displayId = 0,
            active = true,
            focused = true,
            accessibilityFocused = false,
            pictureInPicture = false,
            hasRoot = true,
            bounds = BoundsDto(0, 0, 2640, 1600),
        )
        val resp = TreeSnapshotResponse(
            snapshotId = 7,
            timestampMs = 123456L,
            totalNodes = 5,
            windows = listOf(WindowTreeDto(window = win, nodeCount = 5, root = root)),
        )
        val compact = UiTreeExtractor.formatCompactTree(resp)
        assertTrue(compact.contains("## Window id=486 pkg=dev.lethewind.bilispace title=\"哔哩空间\""))
        assertTrue(compact.contains("[@2 Button text=\"搜索\" id=btn_search (100,50,220,110) click]"))
        assertTrue(compact.contains("[@3 Button state=\"第 3 页\""))
        assertTrue(compact.contains("[@4 Button (100,50,220,110) expand]"))
        assertFalse(compact.contains("[@5 "))
    }

    @Test
    fun roundTripsActionRequestWithChineseTextAndSnapshotId() {
        val req = ActionRequest(
            type = "set_text",
            text = "哔哩哔哩空间测试",
            submit = true,
            query = NodeQuery(ref = "@12", snapshotId = 9L, pkg = "dev.lethewind.bilispace"),
        )
        val encoded = json.encodeToString(req)
        val decoded = json.decodeFromString<ActionRequest>(encoded)
        assertEquals("哔哩哔哩空间测试", decoded.text)
        assertEquals("@12", decoded.query?.ref)
        assertEquals(9L, decoded.query?.snapshotId)
        assertTrue(decoded.submit)
    }

    @Test
    fun p2WaitRefClearsEphemeralRefsRecursively() {
        val child = sampleNode(ref = "@14", text = "子按钮")
        val root = sampleNode(ref = "@13", text = "父容器", children = listOf(child))
        val cleared = UiTreeExtractor.clearEphemeralRefs(root)
        assertEquals("", cleared.ref)
        assertEquals("", cleared.children.first().ref)
        assertEquals("父容器", cleared.text)
        assertEquals("子按钮", cleared.children.first().text)
        assertEquals(486, cleared.windowId)
    }
}
