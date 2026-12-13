import ui.uiText
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import me.rerere.ai.agent.AgentEvent
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.agent.AgentHooks
import me.rerere.ai.agent.AgentRequest
import me.rerere.ai.agent.StepRequest
import me.rerere.ai.agent.runAgent
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.agenttools.AgentToolsDefaultApprovals
import me.rerere.agenttools.createAgentTools
import java.nio.file.Files
import java.nio.file.Path

/**
 * AgentLoop 闭环验证：不接真实模型，用脚本化 Provider 走完
 * 「用户消息 → 模型请求 → 工具调用 → 工具结果回灌 → 模型收尾」全链路。
 *
 * 目的：证明 fork 的 Agent 引擎（core 里已复用的 ai/agent 那套）在桌面 JVM 上
 * 不只是能编译，而是能按原协议真正跑通，包括 StreamChunk 折叠、工具执行、
 * 结果注入与 Finished(Completed) 收尾。
 */
class ScriptedProvider : Provider<ProviderSetting> {
    var calls = 0
        private set

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = error("generateText is not used in streaming smoke test")

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        calls++
        if (calls == 1) {
            // 第一次：模型决定调用 config_set
            emit(StreamChunk.ToolCallStart(id = "call-1", toolName = "config_set"))
            emit(StreamChunk.ToolCallDelta(id = "call-1", inputDelta = "{\"key\":\"agent.loop\",\"value\":\"\\\"ok\\\"\"}"))
            emit(StreamChunk.ToolCallEnd(id = "call-1"))
            emit(StreamChunk.Finish(finishReason = "tool_calls"))
        } else {
            // 第二次：模型看到工具结果后收尾
            emit(StreamChunk.TextStart(id = "text-1"))
            emit(StreamChunk.TextDelta(id = "text-1", text = "工具调用完成，桌面版 AgentLoop 闭环已跑通。"))
            emit(StreamChunk.TextEnd(id = "text-1"))
            emit(StreamChunk.Finish(finishReason = "stop"))
        }
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> = error("generateImage is not supported in smoke test")
}

private val SMOKE_MODEL = Model(modelId = "mock-model", displayName = "Mock Model")

private object SmokeHooks : AgentHooks {
    override suspend fun prepareStep(messages: List<UIMessage>) =
        StepRequest(messages, TextGenerationParams(model = SMOKE_MODEL))
}

data class AgentLoopSmokeResult(
    val pass: Boolean,
    val detail: String,
)

suspend fun runAgentLoopSmokeTest(io: FileSystemWorkspaceIO, root: Path): AgentLoopSmokeResult {
    val provider = ScriptedProvider()
    val request = AgentRequest(
        provider = provider,
        providerSetting = ProviderSetting.OpenAI(name = "Mock", apiKey = ""),
        messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text(uiText("把 agent.loop 设为 ok"))),
            ),
        ),
        tools = createAgentTools(io, AgentToolsDefaultApprovals),
        stream = true,
        maxSteps = 8,
    )

    val events = runAgent(request, SmokeHooks).toList()
    val finished = events.filterIsInstance<AgentEvent.Finished>().lastOrNull()
    val finalMessage = finished?.message
    val toolParts = finalMessage?.parts?.filterIsInstance<UIMessagePart.Tool>().orEmpty()
    val texts = finalMessage?.parts?.filterIsInstance<UIMessagePart.Text>().orEmpty()
    val settings = root.resolve("config/settings.json")
    val persisted = Files.exists(settings) && Files.readString(settings).contains("agent.loop")

    val checks = listOf(
        "模型请求两次(工具前后各一次)" to (provider.calls == 2),
        "工具调用被折叠进最终消息" to toolParts.any { it.toolName == "config_set" },
        "工具结果已回灌" to toolParts.any { it.isExecuted },
        "工具真的写入了文件系统" to persisted,
        "模型收尾文本到达" to texts.any { it.text.contains("闭环已跑通") },
        "以 Completed 结束" to (finished?.reason is AgentFinishReason.Completed),
    )
    checks.forEach { (name, ok) -> println("[${if (ok) "PASS" else "FAIL"}] AgentLoop: $name") }
    val detail = "requests=${provider.calls}, tools=${toolParts.size}, events=${events.size}, " +
        "reason=${finished?.reason?.let { it::class.simpleName }}"
    return AgentLoopSmokeResult(checks.all { it.second }, detail)
}
