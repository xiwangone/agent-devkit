import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import providers.ProviderIconStore
import ui.ToolIconGroup
import ui.ToolRenderCategory
import ui.foldedToolBody
import ui.resolveProviderIcon
import ui.toolCardNeedsFold
import ui.toolCardSummary
import ui.toolIconGroup
import ui.toolRenderCategory
import web.RotatingAuditSink

class IconsRenderAuditDesktopTest {

    @Test
    fun toolIconGroupsAndDangerOverride() {
        assertEquals(ToolIconGroup.COMMS, toolIconGroup("ssh_exec"))
        assertEquals(ToolIconGroup.FILE, toolIconGroup("file_read"))
        assertEquals(ToolIconGroup.TERMINAL, toolIconGroup("terminal_exec"))
        assertEquals(ToolIconGroup.ACTION, toolIconGroup("computer_screenshot"))
        assertEquals(ToolIconGroup.TIME, toolIconGroup("workflow_create"))
        assertEquals(ToolIconGroup.MEDIA, toolIconGroup("image_generate"))
        assertEquals(ToolIconGroup.SYSTEM, toolIconGroup("vault_list"))
        // 删除/停用/结束一律危险红，覆盖所属组
        assertEquals(ToolIconGroup.DANGER, toolIconGroup("vault_delete"))
        assertEquals(ToolIconGroup.DANGER, toolIconGroup("workflow_delete"))
        assertEquals(ToolIconGroup.DANGER, toolIconGroup("llama_stop"))
        assertEquals(ToolIconGroup.DANGER, toolIconGroup("computer_input"))
        // 8 组配色互不相同
        assertEquals(8, ToolIconGroup.entries.map { it.tint }.toSet().size)
    }

    @Test
    fun providerIconPriorityOverrideNameEndpointInitial() {
        // 覆盖表优先于名称匹配
        val overridden = resolveProviderIcon(
            "OpenAI", "https://api.openai.com/v1", mapOf("openai" to "claude"),
        )
        assertEquals("override", overridden.source)
        assertEquals("Cl", overridden.initials)
        // 自定义字形覆盖
        assertEquals("自定", resolveProviderIcon("随便", overrides = mapOf("随便" to "自定义")).initials)
        // 名称优先于端点
        val byName = resolveProviderIcon("我的 Claude", "https://api.openai.com/v1")
        assertEquals("name", byName.source)
        assertEquals("claude", byName.brand?.key)
        // 名称认不出时端点兜底
        val byEndpoint = resolveProviderIcon("中转站", "https://api.deepseek.com/v1")
        assertEquals("endpoint", byEndpoint.source)
        assertEquals("deepseek", byEndpoint.brand?.key)
        // 都认不出回首字母
        val initial = resolveProviderIcon("foobar", "https://example.com")
        assertEquals("initial", initial.source)
        assertEquals("F", initial.initials)
    }

    @Test
    fun providerIconStoreRoundTripAndClear() {
        val dir = Files.createTempDirectory("yao-icon-test")
        val store = ProviderIconStore(dir.resolve("provider-icons.json"))
        store.update("OpenAI", "claude")
        assertEquals(mapOf("OpenAI" to "claude"), store.load())
        // 同名不同大小写覆盖同一条
        store.update("openai", "gemini")
        assertEquals(mapOf("openai" to "gemini"), store.load())
        // 空值清除
        store.update("OpenAI", "")
        assertTrue(store.load().isEmpty())
        // 损坏文件备份后回退空表
        Files.writeString(dir.resolve("provider-icons.json"), "{坏了")
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun rendererRegistrationCoversAllTools() {
        val tools = loadAgentTools().map { it.name }
        assertTrue(tools.isNotEmpty())
        assertTrue("update_provider_icon" in tools)
        val generic = tools.filter { toolRenderCategory(it) == ToolRenderCategory.GENERIC }
        assertTrue(generic.isEmpty(), "未注册专用渲染类别的工具: $generic")
        // 主要类别摘要抽取
        assertEquals(
            "a/b.txt",
            toolCardSummary("file_read", buildJsonObject { put("path", "a/b.txt") }),
        )
        assertEquals(
            "ls -la",
            toolCardSummary("terminal_exec", buildJsonObject { put("command", "ls -la") }),
        )
        assertEquals(
            "kotlin 协程",
            toolCardSummary("web_search", buildJsonObject { put("query", "kotlin 协程") }),
        )
        assertEquals("", toolCardSummary("vault_list", buildJsonObject { }))
    }

    @Test
    fun toolCardFolding() {
        assertFalse(toolCardNeedsFold("短"))
        assertTrue(toolCardNeedsFold("x".repeat(801)))
        assertTrue(toolCardNeedsFold((1..13).joinToString("\n") { "line$it" }))
        assertTrue(foldedToolBody("x".repeat(2000)).length <= 800)
    }

    @Test
    fun auditRotationBySizeAndKeep() {
        val dir = Files.createTempDirectory("yao-audit-test")
        val file = dir.resolve("web-audit.log")
        val sink = RotatingAuditSink(file, maxBytes = 100, keep = 2, label = "测试")
        repeat(30) { sink("line-$it " + "x".repeat(20)) }
        assertTrue(Files.exists(file))
        assertTrue(Files.exists(dir.resolve("web-audit.log.1")))
        assertTrue(Files.exists(dir.resolve("web-audit.log.2")))
        assertFalse(Files.exists(dir.resolve("web-audit.log.3")))
        // 最新行在当前文件
        assertTrue(Files.readString(file).contains("line-29"))
        // keep=0 不保留历史
        val file2 = dir.resolve("debug-audit.log")
        val sink2 = RotatingAuditSink(file2, maxBytes = 50, keep = 0, label = "测试")
        repeat(10) { sink2("y".repeat(30)) }
        assertFalse(Files.exists(dir.resolve("debug-audit.log.1")))
    }

    @Test
    fun auditRotationFailureIsExplicit() {
        val dir = Files.createTempDirectory("yao-audit-fail")
        // 父路径是文件，建目录必失败
        val blocker = dir.resolve("blocker")
        Files.writeString(blocker, "x")
        val failures = mutableListOf<String>()
        val sink = RotatingAuditSink(
            blocker.resolve("web-audit.log"), maxBytes = 100, keep = 1, label = "测试",
            onFailure = { failures += it },
        )
        sink("hello")
        assertTrue(failures.isNotEmpty(), "轮转/写入失败必须显式提示")
    }

    @Test
    fun auditSettingsClamp() {
        val settings = YaoSettings(auditLogMaxKb = -5, auditLogKeep = 99).validated()
        assertEquals(0, settings.auditLogMaxKb)
        assertEquals(20, settings.auditLogKeep)
    }
}
