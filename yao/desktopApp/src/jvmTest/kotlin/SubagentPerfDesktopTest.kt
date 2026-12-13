import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import subagent.ConcurrencyGate
import subagent.SubagentManager
import subagent.SubagentRequest
import subagent.SubagentRunner
import subagent.SubagentStatus
import subagent.createSubagentTools
import subagent.resolveSubagentTools
import subagent.summarizeSubagentResults
import ui.TopBarLayout
import ui.contrastRatio
import ui.messageWindowStart
import ui.pageWindow
import ui.topBarLayout
import ui.yaoColorScheme
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubagentPerfDesktopTest {

    private fun tool(name: String) = Tool(
        name = name,
        description = name,
        execute = { listOf(UIMessagePart.Text("ok")) },
    )

    @Test
    fun subagentSchedulingAndSummary(): Unit = runBlocking {
        val manager = SubagentManager(
            maxConcurrent = { 2 },
            runner = SubagentRunner { task, onProgress ->
                onProgress("处理中")
                if (task.title == "坏任务") error("模拟失败")
                "结论：${task.title} 完成"
            },
        )
        val results = manager.spawn(
            listOf(
                SubagentRequest("查日志", "查日志"),
                SubagentRequest("坏任务", "会失败"),
                SubagentRequest("写摘要", "写摘要"),
            ),
        )
        assertEquals(3, results.size)
        assertEquals(SubagentStatus.SUCCEEDED, results[0].status)
        assertEquals(SubagentStatus.FAILED, results[1].status)
        assertTrue(results[1].error.contains("模拟失败"))
        assertEquals(SubagentStatus.SUCCEEDED, results[2].status)
        val summary = summarizeSubagentResults(results)
        assertTrue(summary.contains("2/3 成功"))
        assertTrue(summary.contains("失败原因"))
        assertTrue(summary.contains("结论：查日志 完成"))
        // 状态流登记齐全，界面卡片可订阅
        assertEquals(3, manager.tasks.value.size)
        manager.clearFinished()
        assertEquals(0, manager.tasks.value.size)
    }

    @Test
    fun subagentConcurrencyLimit(): Unit = runBlocking {
        val running = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val manager = SubagentManager(
            maxConcurrent = { 2 },
            runner = SubagentRunner { _, _ ->
                val now = running.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                delay(60)
                running.decrementAndGet()
                "done"
            },
        )
        val results = manager.spawn(
            (1..6).map { SubagentRequest("任务$it", "做事 $it") },
        )
        assertTrue(results.all { it.status == SubagentStatus.SUCCEEDED })
        assertTrue(peak.get() <= 2, "并发峰值 ${peak.get()} 超过上限 2")
        assertEquals(2, peak.get())
    }

    @Test
    fun concurrencyGateQueuesAndCancels(): Unit = runBlocking {
        val gate = ConcurrencyGate { 1 }
        gate.acquire()
        val second = async { gate.acquire(); gate.release(); "second" }
        delay(30)
        assertEquals(1, gate.runningCount())
        gate.release()
        assertEquals("second", second.await())
        assertEquals(0, gate.runningCount())
    }

    @Test
    fun subagentToolSubsetAndApprovalGate(): Unit = runBlocking {
        val available = listOf(
            tool("subagent_spawn"), tool("file_read"), tool("terminal_exec"),
            tool("vault_delete"),
        )
        // 默认子集排除派发工具本身（防递归）
        val defaults = resolveSubagentTools(available, emptyList())
        assertFalse(defaults.any { it.name == "subagent_spawn" })
        assertEquals(3, defaults.size)
        // 显式子集取交集
        val subset = resolveSubagentTools(available, listOf("file_read"))
        assertEquals(listOf("file_read"), subset.map { it.name })
        // 未知工具显式报错，不静默忽略
        assertFailsWith<IllegalArgumentException> {
            resolveSubagentTools(available, listOf("no_such_tool"))
        }
        // 助手停用的工具子代理也拿不到（不能绕过工具开关）
        assertFailsWith<IllegalArgumentException> {
            resolveSubagentTools(available, listOf("terminal_exec")) { it != "terminal_exec" }
        }
        val filtered = resolveSubagentTools(available, emptyList()) {
            it != "terminal_exec"
        }
        assertFalse(filtered.any { it.name == "terminal_exec" })

        // spawn 工具需审批、status 免审；审批判定不被子代理身份改变
        val manager = SubagentManager(
            maxConcurrent = { 1 },
            runner = SubagentRunner { _, _ -> "ok" },
        )
        val tools = createSubagentTools(manager).associateBy { it.name }
        val empty = buildJsonObject { }
        assertTrue(tools.getValue("subagent_spawn").needsApproval(empty))
        assertFalse(tools.getValue("subagent_status").needsApproval(empty))
        // 特殊单次工具即使会话允许+YOLO 仍弹确认（子代理同口径）
        assertEquals(
            approval.ApprovalDecision.PROMPT,
            approval.decideApproval(
                toolName = "vault_delete",
                declaredApproval = true,
                sessionAllowed = true,
                yoloMode = true,
            ),
        )
        // spawn 工具端到端：单 prompt 汇总回主会话
        val output = tools.getValue("subagent_spawn").execute(
            buildJsonObject {
                put("title", "单任务")
                put("prompt", "做一件事")
            },
        ).filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        assertTrue(output.contains("1/1 成功"))
    }

    @Test
    fun subagentRequestValidation(): Unit = runBlocking {
        val manager = SubagentManager(
            maxConcurrent = { 1 },
            runner = SubagentRunner { _, _ -> "ok" },
        )
        assertFailsWith<IllegalArgumentException> { manager.spawn(emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            manager.spawn(listOf(SubagentRequest("空", "  ")))
        }
        assertFailsWith<IllegalArgumentException> {
            manager.spawn((1..9).map { SubagentRequest("t$it", "p$it") })
        }
    }

    @Test
    fun topBarPagingAndMessageWindow() {
        assertEquals(TopBarLayout.FULL, topBarLayout(1200))
        assertEquals(TopBarLayout.COMPACT, topBarLayout(800))
        assertEquals(TopBarLayout.MINIMAL, topBarLayout(600))
        val items = (1..120).toList()
        assertEquals(50, pageWindow(items, 50).size)
        assertEquals(100, pageWindow(items, 100).size)
        assertEquals(120, pageWindow(items, 999).size)
        assertEquals(0, messageWindowStart(150, 200))
        assertEquals(300, messageWindowStart(500, 200))
        assertEquals(100, messageWindowStart(500, 400))
        assertEquals(0, messageWindowStart(0, 200))
    }

    @Test
    fun dialogContainerColorsFollowTheme() {
        val dark = yaoColorScheme(dark = true)
        val light = yaoColorScheme(dark = false)
        // 深色弹窗容器必须是深色（此前未设 surfaceContainer 系列，M3 默认浅紫发白）
        assertTrue(
            contrastRatio(dark.onSurface, dark.surfaceContainerHigh) >= 4.5,
            "深色弹窗文字对比度不足",
        )
        assertTrue(dark.surfaceContainerHigh.red < 0.3f)
        assertTrue(light.surfaceContainerHigh.red > 0.8f)
        assertTrue(
            contrastRatio(light.onSurface, light.surfaceContainerHigh) >= 4.5,
        )
    }

    @Test
    fun settingsConcurrencyClamped() {
        val settings = YaoSettings(subagentMaxConcurrent = 99).validated()
        assertEquals(8, settings.subagentMaxConcurrent)
        assertEquals(
            1,
            YaoSettings(subagentMaxConcurrent = 0).validated().subagentMaxConcurrent,
        )
        assertEquals(3, YaoSettings().validated().subagentMaxConcurrent)
    }
}
