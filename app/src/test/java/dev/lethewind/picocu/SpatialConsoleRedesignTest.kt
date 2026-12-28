package dev.lethewind.picocu

import android.view.accessibility.AccessibilityWindowInfo
import dev.lethewind.picocu.copilot.CopilotPreset
import dev.lethewind.picocu.copilot.CopilotPresets
import dev.lethewind.picocu.copilot.ExtractedItem
import dev.lethewind.picocu.copilot.ExtractedItemKind
import dev.lethewind.picocu.copilot.SendPreview
import dev.lethewind.picocu.ui.AnswerSegment
import dev.lethewind.picocu.ui.CompanionLayoutSpec
import dev.lethewind.picocu.ui.CompanionPresenter
import dev.lethewind.picocu.ui.CompanionScene
import dev.lethewind.picocu.ui.CompanionTranscript
import dev.lethewind.picocu.ui.ConsoleFacts
import dev.lethewind.picocu.ui.ConsolePresenter
import dev.lethewind.picocu.ui.ConsoleSection
import dev.lethewind.picocu.ui.SpatialColors
import dev.lethewind.picocu.ui.SpatialUiLogic
import dev.lethewind.picocu.ui.StatusTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.pow

/** Contracts for the landscape control center and the companion HUD. */
class SpatialConsoleRedesignTest {

    private val online = ConsoleFacts(serviceConnected = true, lanEnabled = true, lanRunning = true)

    // Layout

    @Test
    fun flowPackingWrapsInsteadOfOverflowing() {
        assertEquals(emptyList<IntRange>(), SpatialUiLogic.packRows(emptyList(), 100, 8))
        assertEquals(listOf(0..2), SpatialUiLogic.packRows(listOf(30, 30, 24), 100, 8))
        assertEquals(listOf(0..1, 2..2), SpatialUiLogic.packRows(listOf(30, 30, 25), 100, 8))
        // An oversized item never drags a neighbour off screen with it
        assertEquals(listOf(0..0, 1..1, 2..2), SpatialUiLogic.packRows(listOf(20, 140, 20), 100, 8))

        for (available in 60..400 step 7) {
            val widths = listOf(52, 60, 44, 58, 39)
            val rows = SpatialUiLogic.packRows(widths, available, 6)
            assertEquals(widths.indices.toList(), rows.flatten())
            for (row in rows) {
                val natural = row.map { widths[it] }
                val stretched = SpatialUiLogic.stretchRow(natural, available, 6)
                assertEquals("Row must fill exactly", available, stretched.sum() + 6 * (row.count() - 1))
                assertTrue("No label may be squeezed", stretched.zip(natural).all { (s, n) -> s >= n })
            }
        }
    }

    @Test
    fun companionLayoutAdaptsToRealAndMinimumWindowSizes() {
        // 420x560 nominal is about 336x448 effective on the headset
        for ((w, h) in listOf(420 to 560, 336 to 448)) {
            val spec = CompanionLayoutSpec.resolve(w, h)
            assertTrue(spec.showActionTiles && spec.showTargetRow && spec.showChipsWithContent)
        }
        val minimum = CompanionLayoutSpec.resolve(272, 224)
        assertFalse(minimum.showActionTiles || minimum.showTargetRow || minimum.showChipsWithContent)
        assertFalse("Icons would crowd the labels at the effective default width", CompanionLayoutSpec.resolve(336, 448).showChipIcons)
    }

    // Status copy

    @Test
    fun everyStatusPillLabelFitsWithoutTruncation() {
        val facts = buildList {
            for (connected in listOf(true, false)) for (stopped in listOf(true, false))
                for (lan in listOf(true, false)) for (running in listOf(true, false))
                    for (rule in listOf(null, "window.flag_secure")) for (backend in listOf(null, "OpenAI 兼容"))
                        add(ConsoleFacts(connected, emergencyStopped = stopped, lanEnabled = lan, lanRunning = running, sensitiveRuleId = rule, backendTypeLabel = backend))
        }
        val labels = facts.flatMap {
            ConsolePresenter.heroSignals(it) + ConsolePresenter.serviceStatus(it) + ConsolePresenter.lanStatus(it) +
                ConsolePresenter.safetyStatus(it) + ConsolePresenter.copilotStatus(it)
        } + ControlState.entries.map(CompanionPresenter::safetyLabel) + CompanionPresenter.safetyLabel(null) +
            CompanionPresenter.privacyLabel(true) + CompanionPresenter.privacyLabel(false)

        for (label in labels.toSet()) {
            assertTrue("'${label.text}' is too long for a pill", label.text.length in 2..6)
            assertFalse("'${label.text}' must not be pre-truncated", label.text.contains("…") || label.text.contains("..."))
        }
        assertEquals("在线运行中", ConsolePresenter.serviceStatus(online).text)
        assertTrue(ConsoleSection.entries.all { it.shortTitle.length == 2 && it.title.length <= 5 })
    }

    @Test
    fun warmColorsAreReservedForDegradedAndStoppedStates() {
        val healthy = ConsolePresenter.heroSignals(online) + ConsolePresenter.serviceStatus(online) + ConsolePresenter.lanStatus(online)
        assertTrue(healthy.none { it.tone == StatusTone.WARNING || it.tone == StatusTone.DANGER })
        val stopped = online.copy(emergencyStopped = true)
        assertEquals(StatusTone.DANGER, ConsolePresenter.serviceStatus(stopped).tone)
        assertEquals("恢复遥控", ConsolePresenter.emergencyAction(stopped))
        assertEquals("一键急停", ConsolePresenter.emergencyAction(online))
        assertEquals(StatusTone.DANGER, ConsolePresenter.lanStatus(online.copy(lanRunning = false)).tone)
    }

    @Test
    fun textTokensStayReadableOnObsidianBackground() {
        val background = SpatialColors.BG_ELEVATED // lightest canvas stop, the worst case
        for (ink in listOf(
            SpatialColors.TEXT_PRIMARY, SpatialColors.TEXT_SECONDARY, SpatialColors.TEXT_MUTED,
            SpatialColors.ONLINE, SpatialColors.ACCENT_PRIMARY, SpatialColors.WARNING, SpatialColors.DANGER,
        )) {
            assertTrue("%08X".format(ink), contrast(ink, background) >= 4.5)
        }
        assertTrue(contrast(SpatialColors.TEXT_ON_SOLID, SpatialColors.ACCENT_BUTTON) >= 7.0)
    }

    // Window stack

    @Test
    fun windowStackBecomesStructuredRowsOrderedFrontToBack() {
        val windows = listOf(
            window(226, "dev.lethewind.bilispace", "哔哩空间", layer = 1, w = 2640, h = 1600),
            window(235, "com.picoxr.systemui", "SpatialSystemUI", layer = 6, w = 1480, h = 956, active = true, focused = true),
            window(518, "dev.lethewind.picocu", "PicoCU", layer = 2, w = 1960, h = 1280),
            window(517, "com.picoxr.systemui", null, layer = 5, w = 600, h = 208, hasRoot = false),
        )
        val (rows, folded) = ConsolePresenter.windowRows(windows, "dev.lethewind.picocu")
        assertEquals(listOf(235, 517, 518, 226), rows.map { it.id })
        assertEquals(0, folded)
        assertEquals(listOf("ACTIVE", "FOCUSED"), rows[0].badges.map { it.text })
        assertEquals("1480×956", rows[0].size)
        assertEquals("systemui", rows[1].title)
        assertEquals(listOf("不可读"), rows[1].badges.map { it.text })
        assertTrue(rows[2].isOwn)

        val many = (1..12).map { window(it, "com.example.app$it", "App $it", layer = it) }
        val (top, rest) = ConsolePresenter.windowRows(many, "dev.lethewind.picocu")
        assertEquals(ConsolePresenter.MAX_WINDOW_ROWS, top.size)
        assertEquals(12 - ConsolePresenter.MAX_WINDOW_ROWS, rest)
    }

    // Privacy

    @Test
    fun privateAddressesAreRedactedFromAnyDisplayedText() {
        for (ip in listOf("192.168.0.0", "10.0.0.0", "172.16.0.0", "172.31.255.255", "169.254.0.0", "fd12:3456::1", "fe80::1")) {
            val shown = SpatialUiLogic.redactPrivateHosts("后端 ($ip) 已保存")
            assertFalse("$ip leaked", shown.contains(ip))
            assertTrue(SpatialUiLogic.containsPrivateHost("http://$ip:8080/v1"))
        }
        for (safe in listOf("https://api.example.com/v1", "203.0.113.8", "172.32.0.1", "v0.4.1", "1480×956", "198.51.100.10")) {
            assertEquals(safe, SpatialUiLogic.redactPrivateHosts(safe))
            assertFalse(SpatialUiLogic.containsPrivateHost(safe))
        }
        val (rows, _) = ConsolePresenter.windowRows(listOf(window(1, "com.browser", "http://192.168.0.0/admin")), "own")
        assertEquals("http://内网地址/admin", rows.single().title)
        assertEquals("内网地址:3000", CompanionPresenter.linkLabel("http://user:pw@10.0.0.0:3000/x?token=1"))
    }

    @Test
    fun sensitiveClipboardAndDraftContractsHoldInBothActivities() {
        val main = source("MainActivity.kt")
        val companion = source("CopilotCompanionActivity.kt")
        for (src in listOf(main, companion)) {
            assertTrue(src.contains("putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)"))
        }
        val saveDraft = main.substringAfter("private fun saveDraft").substringBefore("private fun restoreDraft")
        assertFalse("Secrets must never enter saved instance state", saveDraft.contains("secretInput"))
        assertTrue(main.contains("maskedToken = SpatialUiLogic.maskTokenPreview(rawToken)"))

        val render = companion.substringAfter("private fun renderCompanionState").substringBefore("private fun withService")
        assertTrue(
            "FLAG_SECURE policy must be applied before preview content is rendered",
            render.indexOf("applySecureFlagPolicy(uiState)") in 0 until render.indexOf("hud.render("),
        )
    }

    // Companion state machine

    @Test
    fun companionScenesFollowStoreLifecycle() {
        val store = CopilotCompanionStore().apply { markCompanionAttached(true) }
        fun scene(hasTurns: Boolean = false) = CompanionPresenter.scene(store.snapshot(), hasTurns)

        assertEquals(CompanionScene.QUICK_PANEL, scene())
        store.toggleExpanded()
        assertEquals(CompanionScene.WELCOME, scene())
        assertEquals(CompanionScene.CONVERSATION, scene(hasTurns = true))

        store.beginPreviewConfirmation(SendPreview(1, "com.app", "App", "id", "后端", "text", null, "问题"))
        assertEquals(CompanionScene.PREVIEW, scene(hasTurns = true))
        assertTrue(CompanionSecureFlagPolicy.shouldApplyFlagSecure(store.snapshot(), consoleFlagSecureEnabled = false))
        store.toggleExpanded()
        assertEquals("Collapsing hides a pending preview", CompanionScene.QUICK_PANEL, scene())
        assertTrue(CompanionSecureFlagPolicy.shouldApplyFlagSecure(store.snapshot(), consoleFlagSecureEnabled = false))

        store.showExtract(listOf(ExtractedItem(ExtractedItemKind.CODE, "val x = 1")), onSelectItem = { "已加入外发队列" })
        assertEquals(CompanionScene.EXTRACT, scene())
        assertEquals("共 1 条，可复制或发到电脑", CompanionPresenter.extractStatus(store.snapshot()))
        store.selectExtractItem(store.snapshot().extractedItems.single())
        assertEquals("已加入外发队列", CompanionPresenter.extractStatus(store.snapshot()))

        store.showPresets(CopilotPresets.DEFAULTS, onSelectPreset = {})
        assertEquals(CompanionScene.PRESETS, scene())
    }

    @Test
    fun customQuestionRunsThroughPresetPipeline() {
        val store = CopilotCompanionStore().apply { markCompanionAttached(true) }
        val asked = AtomicReference<CopilotPreset?>(null)
        store.showPresets(CopilotPresets.DEFAULTS, onSelectPreset = { asked.set(it) })
        store.selectPreset(CopilotPreset(id = "custom_question", title = "这段报错怎么修？", prompt = "这段报错怎么修？"))
        assertEquals("这段报错怎么修？", asked.get()?.prompt)
        assertFalse("Custom questions may never trigger actions", asked.get()!!.allowActions)
    }

    @Test
    fun transcriptKeepsFinishedAnswersAndMarksInterruptedOnes() {
        val store = CopilotCompanionStore()
        val transcript = CompanionTranscript(maxTurns = 2)
        store.addListener { transcript.onState(it) }

        store.showResult("看眼前窗口", "流式回答中…", "第一")
        assertTrue(transcript.turns.single().inProgress)
        store.updateResult("回答完成", "第一段完整")
        assertEquals("第一段完整", transcript.turns.single().body)
        assertFalse(transcript.turns.single().inProgress)

        store.resetToIdle()
        store.showResult("解释当前页面", "流式回答中…", "半截")
        store.resetToIdle()
        assertEquals(listOf("回答完成", "已停止"), transcript.turns.map { it.status })

        // A scan placeholder is not an answer
        store.showResult("提取代码 / 链接", "正在后台扫描窗口内容…", "扫描中")
        store.showExtract(emptyList(), onSelectItem = { "" })
        assertEquals(2, transcript.turns.size)

        store.showResult("看眼前窗口", "回答完成", "第三")
        store.resetToIdle()
        assertEquals(listOf("解释当前页面", "看眼前窗口"), transcript.turns.map { it.question })
        transcript.clear()
        assertTrue(transcript.turns.isEmpty())
    }

    @Test
    fun answersSplitIntoCopyableCodeAndLinks() {
        val body = "说明\n```bash\nls -la\n```\n见 https://a.example.com/x。再见 https://a.example.com/x\n```\n未闭合"
        assertEquals(
            listOf(
                AnswerSegment.Text("说明"),
                AnswerSegment.Code("bash", "ls -la"),
                AnswerSegment.Text("见 https://a.example.com/x。再见 https://a.example.com/x"),
                AnswerSegment.Code("", "未闭合"),
            ),
            CompanionPresenter.segments(body),
        )
        assertEquals(listOf("https://a.example.com/x"), CompanionPresenter.links(body))
        assertTrue(CompanionPresenter.segments("").isEmpty())
    }

    // Manifest

    @Test
    fun manifestDeclaresLandscapeResizableConsole() {
        val manifest = file("app/src/main/AndroidManifest.xml").readText()
        val main = manifest.substringAfter("android:name=\".MainActivity\"").substringBefore("</activity>")
        for (expected in listOf(
            "android:resizeableActivity=\"true\"", "android:defaultWidth=\"980dp\"", "android:defaultHeight=\"640dp\"",
            "android:minWidth=", "android:minHeight=", "android:value=\"980x640x0\"",
        )) {
            assertTrue("Missing $expected", main.contains(expected))
        }
    }

    private fun window(
        id: Int,
        pkg: String,
        title: String?,
        layer: Int = 1,
        w: Int = 800,
        h: Int = 600,
        active: Boolean = false,
        focused: Boolean = false,
        hasRoot: Boolean = true,
    ) = WindowSnapshot(
        id = id, title = title, packageName = pkg, type = AccessibilityWindowInfo.TYPE_APPLICATION,
        typeName = "APPLICATION", layer = layer, displayId = 0, active = active, focused = focused,
        accessibilityFocused = false, pictureInPicture = false, hasRoot = hasRoot, bounds = BoundsDto(0, 0, w, h),
    )

    private fun contrast(a: Int, b: Int): Double {
        fun luminance(c: Int): Double {
            fun channel(shift: Int): Double {
                val v = ((c shr shift) and 0xFF) / 255.0
                return if (v <= 0.03928) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
        }
        val (hi, lo) = listOf(luminance(a), luminance(b)).sortedDescending()
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun source(name: String): String = file("app/src/main/java/dev/lethewind/picocu/$name").readText()

    private fun file(path: String): File =
        listOf(File(path), File("..", path)).firstOrNull { it.isFile } ?: error("Missing $path")
}
