package dev.lethewind.picocu

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeDiffEngineTest {
    private val window = WindowSnapshot(
        id = 7, title = "App", packageName = "com.example", type = 1, typeName = "APPLICATION", layer = 1, displayId = 0,
        active = true, focused = true, accessibilityFocused = false, pictureInPicture = false, hasRoot = true,
        bounds = BoundsDto(0, 0, 1000, 1000),
    )

    private fun node(
        ref: Int, text: String? = null, viewId: String? = null, cls: String = "android.widget.TextView",
        editable: Boolean = false, password: Boolean = false, children: List<UiNodeDto> = emptyList(),
    ) = UiNodeDto(
        ref = "@$ref", windowId = 7, className = cls, shortClass = cls.substringAfterLast('.'), packageName = "com.example",
        viewId = viewId, text = text, bounds = BoundsDto(0, 0, 10, 10), center = listOf(5, 5),
        editable = editable, password = password, children = children,
    )

    private fun tree(id: Long, vararg children: UiNodeDto): TreeSnapshotResponse {
        val root = node(children.size + 1, cls = "android.widget.FrameLayout", children = children.toList())
        return TreeSnapshotResponse(
            snapshotId = id, timestampMs = id, totalNodes = children.size + 1,
            windows = listOf(WindowTreeDto(window, children.size + 1, root)),
        )
    }

    private fun diff(o: TreeDiffEngine.Outcome) = (o as TreeDiffEngine.Outcome.Diff).response

    @Test
    fun omittedExpiredOrDifferentlyScopedBaselineReturnsTheTreeUntouched() {
        val engine = TreeDiffEngine()
        val t1 = tree(1, node(1, "a"))
        assertEquals(TreeDiffEngine.Outcome.Full(t1), engine.process(t1, "s", null, 0))
        val t2 = tree(2, node(1, "a"))
        assertEquals(TreeDiffEngine.Outcome.Full(t2), engine.process(t2, "s", 999, 1))
        val t3 = tree(3, node(1, "a"))
        assertEquals(TreeDiffEngine.Outcome.Full(t3), engine.process(t3, "other", 2, 2))

        for (i in 4L..13L) engine.process(tree(i, node(1, "a")), "s", null, i - 1)
        assertEquals((6L..13L).toList(), engine.cachedSnapshotIds)
        assertTrue(engine.process(tree(14, node(1, "a")), "s", 5, 13) is TreeDiffEngine.Outcome.Full)
    }

    @Test
    fun unchangedKeepsTheCurrentSnapshotIdSoHeldRefsStayValid() {
        val engine = TreeDiffEngine()
        engine.process(tree(1, node(1, "a")), "s", null, 0)
        val same = diff(engine.process(tree(2, node(1, "a")), "s", 1, 1))
        assertEquals("unchanged", same.diffMode)
        assertTrue(same.unchanged && same.nodes.isEmpty() && same.added.isEmpty() && same.changed.isEmpty())
        assertEquals(1L, same.snapshotId)

        // Another dump happened in between: ids must stay monotonic
        engine.process(tree(3, node(1, "b")), "s", null, 1)
        assertEquals(4L, diff(engine.process(tree(4, node(1, "a")), "s", 1, 3)).snapshotId)
    }

    @Test
    fun deltaKeepsSurvivingRefsAndNeverReusesRemovedOnes() {
        val engine = TreeDiffEngine()
        engine.process(tree(1, node(1, "title", "id/title"), node(2, "x", "id/x"), node(3, "ok", "id/ok")), "s", null, 0)

        // "x" disappears, so raw numbering shifts: ok @3 -> @2, root @4 -> @3
        val o2 = engine.process(tree(2, node(1, "title2", "id/title"), node(2, "ok", "id/ok")), "s", 1, 1)
        val d2 = diff(o2)
        assertEquals("delta", d2.diffMode)
        assertFalse(d2.unchanged)
        assertEquals(listOf("@2"), d2.removed)
        assertEquals(setOf("@1", "@4"), d2.changed.map { it.ref }.toSet())
        assertEquals("title2", d2.changed.first { it.ref == "@1" }.text)
        assertEquals(listOf("@1", "@3"), d2.changed.first { it.ref == "@4" }.childRefs)
        assertEquals("@3", o2.refMap["@2"])

        val d3 = diff(
            engine.process(tree(3, node(1, "title2", "id/title"), node(2, "ok", "id/ok"), node(3, "new", "id/new")), "s", 2, 2),
        )
        assertEquals(listOf("@5"), d3.added.map { it.ref })
        assertEquals("@4", d3.added.single().parentRef)
        assertTrue(TreeDiffEngine.formatCompactDiff(d3).contains("+ [@5 TextView text=\"new\""))
    }

    @Test
    fun windowMetadataChangeIsNotReportedAsUnchangedAndLargeChangeFallsBackToFull() {
        val engine = TreeDiffEngine()
        val t = tree(1, node(1, "a"))
        engine.process(t, "s", null, 0)
        val retitled = tree(2, node(1, "a")).let { it.copy(windows = listOf(it.windows[0].copy(window = window.copy(title = "B")))) }
        val d = diff(engine.process(retitled, "s", 1, 1))
        assertEquals("delta", d.diffMode)
        assertEquals("B", d.windowStates.single().title)

        engine.process(tree(3, *Array(40) { node(it + 1, "v$it") }), "s", null, 2)
        val big = engine.process(tree(4, *Array(40) { node(it + 1, "w$it") }), "s", 3, 3)
        assertTrue(big is TreeDiffEngine.Outcome.Full)
    }

    @Test
    fun maskedSecretNeverReachesOutputOrInfluencesTheDiff() {
        val engine = TreeDiffEngine()
        val verdicts = mapOf<Int, GuardVerdict>(7 to GuardVerdict.Mask(setOf("auth.password_field"), "m"))
        fun login(id: Long, secret: String) =
            TreeSanitizer.sanitizeTree(tree(id, node(1, secret, "id/pwd", editable = true, password = true)), verdicts)
        engine.process(login(1, "hunter2"), "s", null, 0)
        val d = diff(engine.process(login(2, "hunter2-longer"), "s", 1, 1))
        assertTrue("typing a password must be indistinguishable from no change", d.unchanged)
    }

    @Test
    fun windowsMissingFromVerdictsAreHidden() {
        val out = TreeSanitizer.sanitizeTree(tree(1, node(1, "secret")), emptyMap())
        assertEquals(null, out.windows.single().root)
        assertEquals(SensitiveScreenGuard.REDACTED_PLACEHOLDER, out.windows.single().window.title)
        assertEquals(
            SensitiveScreenGuard.REDACTED_PLACEHOLDER,
            TreeSanitizer.sanitizeWindows(listOf(window), emptyMap()).single().title,
        )
    }

    @Test
    fun diffPayloadIsFarSmallerThanTheTree() {
        val json = Json { encodeDefaults = true }
        val engine = TreeDiffEngine()
        fun page(id: Long, clock: String) = tree(id, *Array(200) { node(it + 1, if (it == 0) clock else "item $it", "id/item") })
        val full = page(1, "10:00")
        engine.process(full, "s", null, 0)
        val fullSize = json.encodeToString(full).length
        val unchanged = json.encodeToString(diff(engine.process(page(2, "10:00"), "s", 1, 1))).length
        val delta = json.encodeToString(diff(engine.process(page(3, "10:01"), "s", 1, 1))).length
        println("tree payload chars: full=$fullSize unchanged=$unchanged delta=$delta")
        assertTrue(unchanged * 100 < fullSize)
        assertTrue(delta * 20 < fullSize)
    }
}
