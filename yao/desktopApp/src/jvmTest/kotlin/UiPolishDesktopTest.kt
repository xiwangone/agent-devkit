import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import ui.ModelCapabilityBadge
import ui.ACCENT_SWATCHES
import ui.THEME_PRESETS
import ui.ToolBadgeStatus
import ui.approvalRisk
import ui.contrastRatio
import ui.draftFor
import ui.filterAndSortSessions
import ui.formatDurationMs
import ui.interruptedLabel
import ui.modelCapabilityBadges
import ui.modelMatchesQuery
import ui.parseRecentModelKey
import ui.pushRecentModel
import ui.pushToast
import ui.parseHexColor
import ui.putDraft
import ui.readableApprovalParams
import ui.reasoningCharCount
import ui.sessionExportFileName
import ui.sessionExportMarkdown
import ui.toggleSessionPinned
import ui.toolBadgeStatus
import ui.toolOutputIsError
import ui.yaoColorScheme
import ui.yaoStatusColors
import ui.themeColorScheme
import ui.ToastItem
import ui.ToastKind
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UiPolishDesktopTest {

    @Test
    fun toolBadgeStatusMappingAlignsAndroidCaliber() {
        // 已拒绝 / 已中断为终态，优先于已执行判定
        assertEquals(
            ToolBadgeStatus.DENIED,
            toolBadgeStatus(ToolApprovalState.Denied("no"), true, "{}", live = false),
        )
        assertEquals(
            ToolBadgeStatus.INTERRUPTED,
            toolBadgeStatus(ToolApprovalState.Interrupted(), true, "{}", live = false),
        )
        assertEquals("已中断", interruptedLabel(null))
        assertEquals("已打断", interruptedLabel(123L))
        assertEquals(
            ToolBadgeStatus.PENDING_APPROVAL,
            toolBadgeStatus(ToolApprovalState.Pending, false, "", live = true),
        )
        assertEquals(
            ToolBadgeStatus.RUNNING,
            toolBadgeStatus(ToolApprovalState.Auto, false, "", live = true),
        )
        assertEquals(
            ToolBadgeStatus.SUCCESS,
            toolBadgeStatus(ToolApprovalState.Approved(), true, "done", live = false),
        )
        assertEquals(
            ToolBadgeStatus.FAILED,
            toolBadgeStatus(
                ToolApprovalState.Auto, true,
                """{"error":"boom","message":"x"}""", live = false,
            ),
        )
        assertTrue(toolOutputIsError("""{"error":"boom"}"""))
        assertFalse(toolOutputIsError("""{"error":""}"""))
        assertFalse(toolOutputIsError("plain output"))
        assertEquals("350ms", formatDurationMs(350))
        assertEquals("1.5s", formatDurationMs(1500))
        assertEquals("2m5s", formatDurationMs(125_000))
        assertEquals(null, formatDurationMs(null))
    }

    @Test
    fun designTokensContrastMeetsReadableThreshold() {
        for (dark in listOf(false, true)) {
            val scheme = yaoColorScheme(dark)
            assertTrue(
                contrastRatio(scheme.onBackground, scheme.background) >= 4.5,
                "onBackground/background dark=$dark",
            )
            assertTrue(
                contrastRatio(scheme.onSurface, scheme.surface) >= 4.5,
                "onSurface/surface dark=$dark",
            )
            assertTrue(
                contrastRatio(scheme.onSurfaceVariant, scheme.surface) >= 4.5,
                "onSurfaceVariant/surface dark=$dark",
            )
            val status = yaoStatusColors(dark)
            assertTrue(contrastRatio(status.failure, status.failureContainer) >= 4.5)
            assertTrue(contrastRatio(status.warning, status.warningContainer) >= 4.5)
            assertTrue(contrastRatio(status.success, status.successContainer) >= 4.5)
            assertTrue(contrastRatio(status.info, status.infoContainer) >= 4.5)
            assertTrue(contrastRatio(status.neutral, status.neutralContainer) >= 4.5)
        }
    }

    @Test
    fun themeAccentPaletteAndPresetsRemainReadable() {
        assertEquals(ACCENT_SWATCHES.size, ACCENT_SWATCHES.distinct().size)
        ACCENT_SWATCHES.forEach { hex ->
            assertTrue(parseHexColor(hex) != null, "invalid accent swatch: $hex")
        }
        THEME_PRESETS.forEach { theme ->
            val preview = themeColorScheme(theme)
            assertTrue(
                contrastRatio(preview.onBackground, preview.background) >= 4.5,
                "theme background contrast: ${theme.name}",
            )
            ACCENT_SWATCHES.forEach { accent ->
                val scheme = themeColorScheme(theme, accent)
                assertTrue(
                    contrastRatio(scheme.onPrimary, scheme.primary) >= 4.5,
                    "theme accent contrast: ${theme.name} $accent",
                )
            }
        }
    }

    @Test
    fun draftSavePerSessionRoundTripAndCaps() {
        var drafts = putDraft(emptyMap(), "s1", "草稿一")
        drafts = putDraft(drafts, "s2", "草稿二")
        assertEquals("草稿一", draftFor(drafts, "s1"))
        assertEquals("草稿二", draftFor(drafts, "s2"))
        // 空草稿清除该会话条目，不影响其他会话
        drafts = putDraft(drafts, "s1", "")
        assertEquals("", draftFor(drafts, "s1"))
        assertEquals("草稿二", draftFor(drafts, "s2"))
        // 单条封顶
        val capped = putDraft(emptyMap(), "s1", "x".repeat(30_000))
        assertEquals(20_000, draftFor(capped, "s1").length)
        // 设置落盘往返（含草稿与最近模型），旧字段不回归
        val dir = Files.createTempDirectory("yao-draft-test")
        val store = YaoSettingsStore(dir.resolve("settings.json"))
        store.save(
            YaoSettings(
                drafts = mapOf("s1" to "未发送的话"),
                recentModels = listOf("p1|m1"),
            ),
        )
        val loaded = store.load()
        assertEquals("未发送的话", loaded.drafts["s1"])
        assertEquals(listOf("p1|m1"), loaded.recentModels)
    }

    @Test
    fun sessionSearchAndPinSort() {
        val old = ChatSession(
            id = "old", title = "旧会话", updatedAt = 100,
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text("聊聊部署")),
                ),
            ),
        )
        val pinnedOld = ChatSession(id = "pin", title = "置顶旧", updatedAt = 50, pinned = true)
        val fresh = ChatSession(id = "new", title = "新会话", updatedAt = 200)
        val sessions = listOf(old, pinnedOld, fresh)
        // 置顶在前，其余按更新时间倒序
        assertEquals(
            listOf("pin", "new", "old"),
            filterAndSortSessions(sessions, "").map { it.id },
        )
        // 搜索命中正文与标题
        assertEquals(listOf("old"), filterAndSortSessions(sessions, "部署").map { it.id })
        assertEquals(listOf("pin"), filterAndSortSessions(sessions, "置顶").map { it.id })
        assertTrue(filterAndSortSessions(sessions, "不存在的词").isEmpty())
        // 置顶切换不改原列表
        val toggled = toggleSessionPinned(sessions, "new")
        assertTrue(toggled.first { it.id == "new" }.pinned)
        assertFalse(sessions.first { it.id == "new" }.pinned)
        assertEquals(
            listOf("new", "pin", "old"),
            filterAndSortSessions(toggled, "").map { it.id },
        )
    }

    @Test
    fun modelCapabilityBadgesAndSearchAndRecent() {
        val visionTool = Model(
            modelId = "vision-1", displayName = "Vision One",
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.TOOL),
        )
        assertEquals(
            listOf(ModelCapabilityBadge.TOOL, ModelCapabilityBadge.VISION),
            modelCapabilityBadges(visionTool),
        )
        val reasoningOnly = Model(
            modelId = "think-1",
            abilities = listOf(ModelAbility.REASONING),
        )
        assertEquals(
            listOf(ModelCapabilityBadge.REASONING),
            modelCapabilityBadges(reasoningOnly),
        )
        // abilities 为空按运行时补齐口径：工具+推理
        assertEquals(
            listOf(ModelCapabilityBadge.TOOL, ModelCapabilityBadge.REASONING),
            modelCapabilityBadges(Model(modelId = "plain-1")),
        )
        assertTrue(modelMatchesQuery(visionTool, "vision"))
        assertTrue(modelMatchesQuery(visionTool, "Vision One"))
        assertFalse(modelMatchesQuery(visionTool, "vision missing"))
        assertTrue(modelMatchesQuery(visionTool, "  "))
        var recent = pushRecentModel(emptyList(), "p1", "m1")
        recent = pushRecentModel(recent, "p2", "a/b:c")
        recent = pushRecentModel(recent, "p1", "m1")
        assertEquals(listOf("p1|m1", "p2|a/b:c"), recent)
        assertEquals("p2" to "a/b:c", parseRecentModelKey("p2|a/b:c"))
        assertEquals(null, parseRecentModelKey("broken"))
    }

    @Test
    fun approvalParamsReadableAndRiskAndReasoningCount() {
        val readable = readableApprovalParams(
            """{"path":"/tmp/a.txt","count":3,"nested":{"x":1},"long":"${"y".repeat(300)}"}""",
        )
        assertTrue(readable.contains("path：/tmp/a.txt"))
        assertTrue(readable.contains("count：3"))
        assertTrue(readable.contains("nested：{x=1}"))
        assertTrue(readable.contains("共 300 字"))
        assertEquals("（无参数）", readableApprovalParams("{}"))
        assertEquals("（无参数）", readableApprovalParams(""))
        assertTrue(approvalRisk(specialSingle = true).label.contains("高风险"))
        assertTrue(approvalRisk(specialSingle = false).label.contains("常规"))
        assertEquals(4, reasoningCharCount("想 一 想\n好"))
    }

    @Test
    fun sessionExportMarkdownAndToastCap() {
        val session = ChatSession(
            id = "s1", title = "部署/讨论", updatedAt = 0,
            messages = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text("怎么部署")),
                ),
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Reasoning("秘密思考"),
                        UIMessagePart.Text("这样部署"),
                    ),
                ),
            ),
        )
        val markdown = sessionExportMarkdown(session)
        assertTrue(markdown.contains("# 部署/讨论"))
        assertTrue(markdown.contains("怎么部署"))
        assertTrue(markdown.contains("这样部署"))
        assertFalse(markdown.contains("秘密思考"))
        assertEquals("部署-讨论-42.md", sessionExportFileName(session, 42))
        var toasts = emptyList<ToastItem>()
        repeat(6) { i ->
            toasts = pushToast(toasts, ToastItem(i.toLong(), "t$i", ToastKind.INFO))
        }
        assertEquals(4, toasts.size)
        assertEquals("t5", toasts.last().text)
    }
}
