package llama

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * 本地 llama-server 的 OpenAI 兼容流式客户端（工具 llama_chat 用）。
 *
 * 正常聊天走提供商注册后的既有链路（OpenAI 兼容形态，含工具调用与
 * 流式渲染）；这里提供一条独立的最小流式通道，便于在未切换提供商时
 * 直接验证本地模型生成。服务未启动 / 不可达 / 返回错误时显式抛错，
 * 不返回空文本冒充生成结果。
 */

data class LlamaChatMessage(val role: String, val content: String)

/** 构造 /v1/chat/completions 请求体（纯函数，单测覆盖参数形态）。 */
fun buildLlamaChatRequest(
    config: LlamaConfig,
    messages: List<LlamaChatMessage>,
    stream: Boolean = true,
    temperature: Double? = null,
    maxTokens: Int? = null,
): String {
    val valid = config.validated()
    require(messages.isNotEmpty()) { "消息列表不能为空" }
    for (message in messages) {
        require(message.role in setOf("system", "user", "assistant")) {
            "未知消息角色: ${message.role}（可选 system / user / assistant）"
        }
        require(message.content.isNotBlank()) { "消息内容不能为空" }
    }
    if (temperature != null) {
        require(temperature in 0.0..2.0) { "temperature 须在 0..2，当前值: $temperature" }
    }
    if (maxTokens != null) {
        require(maxTokens in 1..1_000_000) { "maxTokens 须为正数，当前值: $maxTokens" }
    }
    return buildJsonObject {
        put("model", valid.modelId)
        put("stream", stream)
        put("messages", buildJsonArray {
            for (message in messages) {
                add(buildJsonObject {
                    put("role", message.role)
                    put("content", message.content)
                })
            }
        })
        if (temperature != null) put("temperature", temperature)
        if (maxTokens != null) put("max_tokens", maxTokens)
    }.toString()
}

private val sseJson = Json { ignoreUnknownKeys = true }

/** SSE 行是否为流结束标记。 */
fun isLlamaStreamDone(line: String): Boolean =
    line.trim().removePrefix("data:").trim() == "[DONE]"

/**
 * 解析一行 SSE `data:` 事件，返回增量文本；无增量（角色帧、结束帧、
 * 空行、注释行）返回 null。服务端在流中下发 error 对象时显式抛错。
 */
fun parseLlamaStreamDelta(line: String): String? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("data:")) return null
    val payload = trimmed.removePrefix("data:").trim()
    if (payload.isEmpty() || payload == "[DONE]") return null
    val root = runCatching { sseJson.parseToJsonElement(payload).jsonObject }
        .getOrElse {
            throw IllegalStateException("llama-server 流式响应不是合法 JSON: ${payload.take(200)}")
        }
    root["error"]?.let { error ->
        val message = (error as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
            ?: error.toString().take(200)
        throw IllegalStateException("llama-server 生成失败: $message")
    }
    val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
    val delta = choice["delta"]?.jsonObject ?: choice["message"]?.jsonObject ?: return null
    return delta["content"]?.jsonPrimitive?.contentOrNull
}

class LlamaClient(
    private val configProvider: () -> LlamaConfig,
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
) {
    /**
     * 流式生成：每个增量文本回调 [onDelta]，返回完整文本。
     * 生成为空（模型直接结束）时显式抛错，不把空结果当成功。
     */
    fun streamChat(
        messages: List<LlamaChatMessage>,
        temperature: Double? = null,
        maxTokens: Int? = null,
        onDelta: (String) -> Unit = {},
    ): String {
        val config = configProvider().validated()
        val body = buildLlamaChatRequest(config, messages, stream = true, temperature, maxTokens)
        val request = HttpRequest.newBuilder(URI.create("${config.baseUrl}/chat/completions"))
            .timeout(Duration.ofMinutes(30))
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofLines())
        } catch (e: ConnectException) {
            throw IllegalStateException(
                "连不上 llama-server（${config.baseUrl}）：服务可能未启动，" +
                    "请先 llama_start；若已启动请核对端口配置", e,
            )
        }
        if (response.statusCode() != 200) {
            val detail = runCatching {
                response.body().limit(20).toList().joinToString("\n").take(500)
            }.getOrDefault("")
            throw IllegalStateException(
                "llama-server 返回 HTTP ${response.statusCode()}" +
                    if (detail.isBlank()) "" else ": $detail"
            )
        }
        val full = StringBuilder()
        response.body().forEach { line ->
            if (isLlamaStreamDone(line)) return@forEach
            val delta = parseLlamaStreamDelta(line) ?: return@forEach
            if (delta.isNotEmpty()) {
                full.append(delta)
                onDelta(delta)
            }
        }
        if (full.isEmpty()) {
            throw IllegalStateException(
                "llama-server 流式生成返回空文本（模型 ${config.modelId}），" +
                    "请检查模型文件与提示词，或看 llama_status 的日志尾部"
            )
        }
        return full.toString()
    }
}
