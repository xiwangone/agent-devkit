import ui.uiText
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import providers.selected
import providers.selectedModel
import me.rerere.agenttools.AgentToolsDefaultApprovals
import me.rerere.agenttools.createAgentTools
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.system.exitProcess

/**
 * 真实网关端到端验证：用户消息 → 真实模型 → 工具调用 → 文件系统落盘 → 结果回灌 → 收尾。
 *
 * 运行：YAO_LIVE_TEST=1 gradlew :desktopApp:run --no-daemon
 * 凭证走 YAO_API_KEY_FILE / YAO_API_KEY，绝不写进源码或日志。
 */
fun runLiveTest() = runBlocking {
    val root: Path = Paths.get(System.getProperty("java.io.tmpdir"), "yao-data", ".livetest")
    if (root.exists()) {
        Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach { p -> Files.deleteIfExists(p) } }
    }
    Files.createDirectories(root)
    val io = FileSystemWorkspaceIO(root)

    val book = YaoServices.providerBook()
    val setting = book.selected()
        ?: error("尚未配置提供商")
    val request = AgentRequest(
        provider = YaoServices.providerManagerFor(setting).getProviderByType(setting),
        providerSetting = setting,
        messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Text(
                        uiText("You must call the config_set tool to set key \"yao.live\" to the JSON string \"ok\". ") +
                            uiText("After the tool result returns, reply with one short sentence confirming it.")
                    ),
                ),
            ),
        ),
        tools = createAgentTools(io, AgentToolsDefaultApprovals),
        stream = true,
        maxSteps = 6,
    )

    println("=== Yao 桌面版 · 真实网关闭环验证 ===")
    println("baseUrl: ${YaoConfig.baseUrl}  model: ${YaoConfig.modelId}")
    println("workspace: ${root.toAbsolutePath()}")

    val events = withTimeoutOrNull(240_000) { runAgent(request, LiveHooks).toList() }
        ?: run {
            println("[FAIL] 真实网关闭环超时（240s），显式失败不挂死")
            exitProcess(1)
        }
    val finished = events.filterIsInstance<AgentEvent.Finished>().lastOrNull()
    val message = finished?.message
    val toolParts = message?.parts?.filterIsInstance<UIMessagePart.Tool>().orEmpty()
    val texts = message?.parts?.filterIsInstance<UIMessagePart.Text>().orEmpty()
    val settings = root.resolve("config/settings.json")
    val persisted = Files.exists(settings) && Files.readString(settings).contains("yao.live")

    println("events=${events.size}  toolParts=${toolParts.size}  reason=${finished?.reason?.let { it::class.simpleName }}")
    toolParts.forEach { println("  tool: ${it.toolName} input=${it.input} executed=${it.isExecuted}") }
    println("final text: ${texts.joinToString(" ") { it.text }.take(300)}")

    val checks = listOf(
        "真实模型发起了工具调用" to toolParts.isNotEmpty(),
        "工具结果已回灌" to toolParts.any { it.isExecuted },
        "工具真的写入 config/settings.json" to persisted,
        "模型收尾文本到达" to texts.any { it.text.isNotBlank() },
        "以 Completed 结束" to (finished?.reason is AgentFinishReason.Completed),
    )
    checks.forEach { (name, ok) -> println("[${if (ok) "PASS" else "FAIL"}] $name") }
    val passed = checks.count { it.second }
    println("=== 结果: $passed/${checks.size} 通过 ===")
    if (passed != checks.size) exitProcess(1)
}

private object LiveHooks : AgentHooks {
    override suspend fun prepareStep(messages: List<UIMessage>) =
        StepRequest(messages, TextGenerationParams(model = providers.defaultChatModel(YaoConfig.modelId)))
}
