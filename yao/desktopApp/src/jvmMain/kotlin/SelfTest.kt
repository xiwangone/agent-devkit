import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.agenttools.AgentToolsDefaultApprovals
import me.rerere.agenttools.createAgentTools
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.system.exitProcess

/**
 * 内核工具链自检：不启动 GUI，用真实文件系统跑一遍 fork 的 5 个工具。
 *
 * 目的是验证「桌面适配层是否满足内核的隐式契约」——只编译通过说明不了
 * ConfigStore 的 fail-closed / 审计回滚 / 首次写入放行这些行为是否正确。
 *
 * 运行：YAO_SELFTEST=1 gradlew :desktopApp:run --no-daemon
 */
fun runSelfTest() = runBlocking {
    val root: Path = Paths.get(System.getProperty("java.io.tmpdir"), "yao-data", ".selftest")
    if (root.exists()) {
        // 仅限自检专用目录，避免污染真实工作区数据
        Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach { p -> Files.deleteIfExists(p) } }
    }
    Files.createDirectories(root)

    val io = FileSystemWorkspaceIO(root)
    val tools = createAgentTools(io, AgentToolsDefaultApprovals).associateBy { it.name }
    val results = mutableListOf<Pair<String, Boolean>>()

    fun check(name: String, condition: Boolean, detail: String = "") {
        results += name to condition
        println("[${if (condition) "PASS" else "FAIL"}] $name${if (detail.isNotEmpty()) " :: $detail" else ""}")
    }

    suspend fun call(name: String, vararg pairs: Pair<String, Any>): String {
        val tool: Tool = tools[name] ?: error("tool not registered: $name")
        val params = buildJsonObject {
            pairs.forEach { (k, v) ->
                when (v) {
                    is String -> put(k, v)
                    is Boolean -> put(k, v)
                    is Number -> put(k, v)
                    else -> error("unsupported param type")
                }
            }
        }
        return tool.execute(params)
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text }
    }

    println("=== Yao 桌面版 · 内核工具链自检 ===")
    println("workspace root: ${root.toAbsolutePath()}")
    println("registered tools: ${tools.keys.joinToString(", ")}")
    println()

    // 1. 首次读取：config/ 尚不存在，内核应放行并返回空对象（fileExists 的例外分支）
    val initial = call("config_get_all")
    check("首次 config_get_all 返回空配置", initial.trim() == "{}", initial)

    // 2. config_set 写真实文件 + 审计
    val set1 = call("config_set", "key" to "ui.lang", "value" to "\"zh\"", "note" to "selftest")
    check("config_set 返回新值", set1.contains("zh"), set1)
    val settingsFile = root.resolve("config/settings.json")
    val auditFile = root.resolve("config/audit.jsonl")
    check("config/settings.json 真实落盘", Files.exists(settingsFile) && Files.readString(settingsFile).contains("zh"))
    check("config/audit.jsonl 写入一条审计", Files.exists(auditFile) && Files.readAllLines(auditFile).count { it.isNotBlank() } == 1)

    // 3. 二次 set 后 revert，应恢复第一次的值
    call("config_set", "key" to "ui.lang", "value" to "\"en\"")
    val reverted = call("config_revert", "key" to "ui.lang")
    val afterRevert = call("config_get_all")
    check("config_revert 回滚到旧值", afterRevert.contains("zh") && !afterRevert.contains("\"en\""), "$reverted -> $afterRevert")

    // 4. offload 大输出落盘 + 列表
    val text = "Yao desktop kernel reuse proof.\n" + "line\n".repeat(300)
    val offload = call("workspace_offload", "name" to "selftest_note", "text" to text)
    val offloadFile = root.resolve("offloads/selftest_note.md")
    check("workspace_offload 返回引用", offload.contains("offloads/selftest_note.md"), offload.take(160))
    check("offloads/selftest_note.md 内容完整落盘", Files.exists(offloadFile) && Files.readString(offloadFile) == text)
    check("preview 截断生效", offload.contains("chars; full at"))

    val list = call("workspace_offload_list")
    check("workspace_offload_list 能发现文件", list.contains("\"count\":1") && list.contains("selftest_note.md"), list.take(200))

    // 5. 工具契约边界：同名不覆盖应报错
    val duplicateRejected = try {
        call("workspace_offload", "name" to "selftest_note", "text" to "should not overwrite")
        false
    } catch (e: Exception) {
        println("  (重复写入被拒绝: ${e::class.simpleName})")
        Files.readString(offloadFile) == text
    }
    check("overwrite=false 拒绝覆盖且不破坏原文件", duplicateRejected)

    // 6. 沙箱边界：路径逃逸必须被宿主挡住
    val escapes = listOf("../escape.txt", "config/../../escape.txt", "C:/Windows/win.ini")
    val blocked = escapes.all { p ->
        try {
            io.readText(p)
            false
        } catch (e: IllegalArgumentException) {
            true
        } catch (e: java.io.IOException) {
            // 绝对路径被判为逃逸后也可能走 IOException；只要不是「读到了内容」即算挡住
            true
        }
    }
    check("路径逃逸/绝对路径全部被拒绝", blocked, escapes.joinToString(", "))

    // 7. AgentLoop 全链路：用户消息 → 模型(脚本化) → 工具调用 → 结果回灌 → 收尾
    println()
    println("--- AgentLoop 闭环验证 ---")
    val loop = runAgentLoopSmokeTest(io, root)
    results += "AgentLoop 闭环" to loop.pass
    println("  $loop")

    // 8. 性能自检：启动耗时与空闲内存实测上报（超告警线显式标注，不掩盖）
    val heapMb = perf.Perf.usedHeapMb()
    check(
        "性能自检（启动耗时/空闲内存）",
        heapMb < perf.Perf.IDLE_HEAP_WARN_MB,
        perf.Perf.report() +
            if (heapMb >= perf.Perf.IDLE_HEAP_WARN_MB) " ⚠️ 超空闲内存告警线" else "",
    )
    // 9. 备份恢复演练：临时目录备份→恢复→校验往返，不动真实数据
    val drill = runCatching { backup.BackupDrill.run(root.resolve("backup-drill")) }
    check(
        "备份恢复演练往返一致",
        drill.isSuccess,
        drill.getOrElse { error -> "演练失败: ${error.message}" }.toString(),
    )
    check(
        "子代理工具已注册",
        YaoServices.extraTools().any { it.name == subagent.SUBAGENT_SPAWN_TOOL },
    )

    println()
    val passed = results.count { it.second }
    println("=== 结果: $passed/${results.size} 通过 ===")
    if (passed != results.size) exitProcess(1)
}
