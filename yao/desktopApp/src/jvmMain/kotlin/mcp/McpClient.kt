package mcp

import ui.uiTextFormat

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StdioClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ContentBlock
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * MCP 客户端与连接管理（桌面端）。
 *
 * 传输：stdio 拉起本地子进程走标准输入输出；HTTP 类走 SSE 或
 * Streamable HTTP。连接时才解析凭证引用（env 经 ENV_INJECT 授权门、
 * headers 经 HTTP_HEADER 授权门），真值只进子进程环境 / 请求头，
 * 不写日志、不进工具入参历史。失败一律以错误信封或状态形式可见，
 * 不静默降级、不自动重试掩盖问题。
 */

const val MCP_CONNECT_TIMEOUT_SECONDS = 30
const val MCP_MAX_RESULT_CHARS = 32_000
private const val STDERR_BUFFER_CHARS = 4_000

/** 已发现的 MCP 工具（连接后列出，映射为桌面 Tool 的原料）。 */
data class McpDiscoveredTool(
    val serverId: String,
    val serverName: String,
    val toolName: String,
    val description: String,
    val inputSchema: InputSchema.Obj,
)

enum class McpServerState { CONNECTED, DISCONNECTED, ERROR, DISABLED }

/** 单个服务器的连接状态，供界面与刷新工具展示；error 只含截断后的原因文本。 */
data class McpServerStatus(
    val serverId: String,
    val serverName: String,
    val state: McpServerState,
    val toolCount: Int = 0,
    val error: String? = null,
)

/** 错误信封：与本地工具一致的 `{"error": ...}` 形态，附服务器/工具名便于定位。 */
fun mcpErrorParts(serverName: String, toolName: String?, message: String): List<UIMessagePart> =
    listOf(
        UIMessagePart.Text(
            buildJsonObject {
                put("error", message.take(1_000))
                put("server", serverName)
                if (toolName != null) put("tool", toolName)
            }.toString(),
        ),
    )

/**
 * 把 MCP 工具的 inputSchema 转成桌面 InputSchema：properties 原样保留，
 * `$defs` 里的本地引用内联展开（桌面参数表没有 $defs 位置，
 * 不展开的话引用会悬空）。外部/缺失引用去掉、兄弟字段保留；
 * 递归引用只保留 type 终止展开。enum/default 等字面数据不动。
 */
fun mcpInputSchema(
    properties: JsonObject?,
    required: List<String>?,
    defs: JsonObject?,
): InputSchema.Obj {
    val props = properties ?: JsonObject(emptyMap())
    val root = JsonObject(
        buildMap {
            put("type", JsonPrimitive("object"))
            put("properties", props)
            if (defs != null) put("\$defs", defs)
        },
    )
    return InputSchema.Obj(
        properties = inlineSchemaMap(props, root, emptySet()),
        required = required,
    )
}

fun ToolSchema.toMcpInputSchema(): InputSchema.Obj =
    mcpInputSchema(properties, required, defs)

private val SCHEMA_KEYWORDS = setOf(
    "items", "prefixItems", "additionalItems", "unevaluatedItems", "contains",
    "additionalProperties", "unevaluatedProperties", "propertyNames",
    "allOf", "anyOf", "oneOf", "not", "if", "then", "else", "contentSchema",
)
private val SCHEMA_MAP_KEYWORDS = setOf(
    "properties", "patternProperties", "dependentSchemas", "\$defs", "definitions",
)

private fun inlineSchemaMap(map: JsonObject, root: JsonObject, resolving: Set<String>): JsonObject =
    JsonObject(map.mapValues { (_, value) -> inlineSchema(value, root, resolving) })

private fun inlineSchema(schema: JsonElement, root: JsonObject, resolving: Set<String>): JsonElement {
    if (schema !is JsonObject) return schema
    val ref = (schema["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val siblings = (if (ref == null) schema else JsonObject(schema - "\$ref")).mapValues { (key, value) ->
        when {
            key in SCHEMA_KEYWORDS && value is JsonArray ->
                JsonArray(value.map { inlineSchema(it, root, resolving) })
            key in SCHEMA_KEYWORDS -> inlineSchema(value, root, resolving)
            key in SCHEMA_MAP_KEYWORDS && value is JsonObject ->
                inlineSchemaMap(value, root, resolving)
            else -> value
        }
    }
    if (ref == null) return JsonObject(siblings)
    val target = resolveLocalPointer(root, ref) as? JsonObject
    val expanded: Map<String, JsonElement> = when {
        target == null -> emptyMap()
        ref in resolving -> target.filterKeys { it == "type" }
        else -> (inlineSchema(target, root, resolving + ref) as? JsonObject).orEmpty()
    }
    return JsonObject(expanded + siblings)
}

private fun resolveLocalPointer(root: JsonObject, ref: String): JsonElement? {
    if (ref == "#") return root
    if (!ref.startsWith("#/")) return null
    val tokens = ref.removePrefix("#/").split('/')
        .map { it.replace("~1", "/").replace("~0", "~") }
    val initial: JsonElement? = root
    return tokens.fold(initial) { node, token ->
        when (node) {
            is JsonObject -> node[token]
            is JsonArray -> token.toIntOrNull()?.let(node::getOrNull)
            else -> null
        }
    }
}

/**
 * MCP 调用结果转消息部件：文本原样（总量截断），图片转 data: URL，
 * 其余内容块序列化为 JSON 文本；isError 时在最前面加错误信封，
 * 原始内容仍保留给模型判断。空结果也给可见文本，不静默。
 */
fun mcpResultToParts(
    serverName: String,
    toolName: String,
    result: CallToolResult,
): List<UIMessagePart> {
    val parts = mutableListOf<UIMessagePart>()
    if (result.isError == true) {
        parts += mcpErrorParts(serverName, toolName, "MCP 工具返回错误")
    }
    var remaining = MCP_MAX_RESULT_CHARS
    for (block in result.content) {
        when (block) {
            is TextContent -> {
                if (remaining <= 0) continue
                val text = block.text.take(remaining)
                remaining -= text.length
                parts += UIMessagePart.Text(
                    if (text.length < block.text.length) uiTextFormat("{0}\n…（结果过长已截断）", text) else text,
                )
            }
            is ImageContent ->
                parts += UIMessagePart.Image(url = "data:${block.mimeType};base64,${block.data}")
            else -> {
                if (remaining <= 0) continue
                val text = runCatching {
                    Json.encodeToString(ContentBlock.serializer(), block)
                }.getOrElse { block.toString() }.take(remaining)
                remaining -= text.length
                parts += UIMessagePart.Text(text)
            }
        }
    }
    if (result.content.isEmpty() && result.structuredContent != null) {
        parts += UIMessagePart.Text(result.structuredContent.toString().take(MCP_MAX_RESULT_CHARS))
    }
    if (parts.isEmpty()) {
        parts += UIMessagePart.Text(
            buildJsonObject {
                put("server", serverName)
                put("tool", toolName)
                put("result", "（无返回内容）")
            }.toString(),
        )
    }
    return parts
}

/**
 * Windows 上 npx / uvx 一类命令是 .cmd 垫片，ProcessBuilder 按裸名
 * 找不到：裸名且无扩展名时依次探 .cmd/.exe/.bat。探不到保持原名，
 * 启动失败时错误可见。其余平台原样返回。
 */
fun resolveStdioCommand(
    command: String,
    osName: String,
    pathLookup: (String) -> Boolean,
): String {
    if (!osName.lowercase().contains("windows")) return command
    if (command.contains('/') || command.contains('\\') || command.contains('.')) return command
    return listOf("$command.cmd", "$command.exe", "$command.bat", command)
        .firstOrNull(pathLookup) ?: command
}

private fun onPath(name: String): Boolean {
    val pathEnv = System.getenv("PATH") ?: return false
    return pathEnv.split(File.pathSeparator).any { dir -> File(dir, name).canExecute() }
}

/** 单个服务器的一次连接：SDK Client + （stdio 时的）子进程。 */
internal class McpConnection(
    val config: McpServerConfig,
    private val client: Client,
    private val process: Process?,
    private val stderrTail: () -> String,
) {
    @Volatile
    var closed: Boolean = false
        private set

    fun markClosed() {
        closed = true
    }

    suspend fun listTools(): List<McpDiscoveredTool> {
        val result = client.listTools(
            options = RequestOptions(timeout = MCP_CONNECT_TIMEOUT_SECONDS.seconds),
        )
        return result.tools.map { tool ->
            McpDiscoveredTool(
                serverId = config.id,
                serverName = config.name,
                toolName = tool.name,
                description = tool.description.orEmpty(),
                inputSchema = tool.inputSchema.toMcpInputSchema(),
            )
        }
    }

    suspend fun callTool(toolName: String, arguments: JsonObject): CallToolResult =
        client.callTool(
            request = CallToolRequest(
                params = CallToolRequestParams(name = toolName, arguments = arguments),
            ),
            options = RequestOptions(timeout = config.timeoutSeconds.seconds),
        )

    suspend fun close() {
        closed = true
        runCatching { client.close() }
        process?.let { proc ->
            proc.descendants().forEach { it.destroy() }
            proc.destroy()
            withContext(Dispatchers.IO) {
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.descendants().forEach { it.destroyForcibly() }
                    proc.destroyForcibly()
                }
            }
        }
    }

    fun stderrExcerpt(): String = stderrTail().trim().takeLast(500)
}

/**
 * MCP 连接管理器：按配置连接启用中的服务器、缓存工具清单、转发调用。
 * 工具清单是缓存快照，配置变更后调 [refresh] 重新发现；调用时若连接
 * 不在（冷启动、被对端关掉）会按当前配置惰性重连一次，失败回错误信封。
 */
class McpManager(
    private val store: McpStore,
    private val resolver: McpCredentialResolver,
    private val workspaceRoot: () -> Path,
) {
    private val lifecycleMutex = Mutex()
    private val connections = mutableMapOf<String, McpConnection>()
    private val statuses = mutableMapOf<String, McpServerStatus>()

    @Volatile
    private var cachedTools: List<McpDiscoveredTool> = emptyList()

    private val httpClient: HttpClient by lazy {
        HttpClient(OkHttp) {
            engine {
                preconfigured = OkHttpClient.Builder()
                    .connectTimeout(20, TimeUnit.SECONDS)
                    // SSE 长连接读超时要够长；单次调用超时由请求级 timeout 控制。
                    .readTimeout(10, TimeUnit.MINUTES)
                    .writeTimeout(120, TimeUnit.SECONDS)
                    .build()
            }
            install(ContentNegotiation) {
                json(
                    Json {
                        prettyPrint = true
                        isLenient = true
                        ignoreUnknownKeys = true
                    },
                )
            }
            install(SSE)
        }
    }

    /** 当前缓存的工具清单（最近一次 refresh 的结果）。 */
    fun discoveredTools(): List<McpDiscoveredTool> = cachedTools

    /** 当前状态快照（按服务器名排序）。 */
    fun statuses(): List<McpServerStatus> =
        synchronized(statuses) { statuses.values.sortedBy { it.serverName } }

    private fun setStatus(status: McpServerStatus) {
        synchronized(statuses) { statuses[status.serverId] = status }
    }

    /**
     * 按当前配置刷新全部服务器：启用中的连接并列工具，停用的断开，
     * 已删除的断开并清状态。单个服务器失败只记它自己的 ERROR 状态，
     * 不拖垮其余服务器；返回刷新后的状态列表。
     */
    suspend fun refresh(): List<McpServerStatus> = lifecycleMutex.withLock {
        val book = store.load()
        val knownIds = book.servers.map { it.id }.toSet()
        // 已删除的服务器：断开并清状态/缓存
        (connections.keys - knownIds).toList().forEach { id ->
            connections.remove(id)?.close()
            synchronized(statuses) { statuses.remove(id) }
        }
        val discovered = mutableListOf<McpDiscoveredTool>()
        for (config in book.servers) {
            if (!config.enabled) {
                connections.remove(config.id)?.close()
                setStatus(McpServerStatus(config.id, config.name, McpServerState.DISABLED))
                continue
            }
            try {
                val connection = ensureConnectedLocked(config)
                val tools = withTimeoutOrNull(MCP_CONNECT_TIMEOUT_SECONDS * 1_000L) {
                    connection.listTools()
                } ?: throw IllegalStateException(
                    "列工具超时（${MCP_CONNECT_TIMEOUT_SECONDS}s）: ${config.name}",
                )
                discovered += tools
                setStatus(
                    McpServerStatus(
                        config.id, config.name, McpServerState.CONNECTED, toolCount = tools.size,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connections.remove(config.id)?.close()
                setStatus(
                    McpServerStatus(
                        config.id, config.name, McpServerState.ERROR,
                        error = (e.message ?: e.javaClass.simpleName).take(300),
                    ),
                )
            }
        }
        cachedTools = discovered.sortedWith(compareBy({ it.serverName }, { it.toolName }))
        statuses()
    }

    /** 断开单个服务器并清掉它的缓存工具（停用/删除后调用）。 */
    suspend fun disconnect(serverId: String) = lifecycleMutex.withLock {
        connections.remove(serverId)?.close()
        cachedTools = cachedTools.filter { it.serverId != serverId }
        synchronized(statuses) { statuses.remove(serverId) }
    }

    /** 断开全部连接并关 HTTP 客户端（应用退出时调用）。 */
    suspend fun closeAll() = lifecycleMutex.withLock {
        connections.values.toList().forEach { it.close() }
        connections.clear()
        cachedTools = emptyList()
        synchronized(statuses) { statuses.clear() }
        runCatching { httpClient.close() }
    }

    /**
     * 转发一次工具调用。连接不在时按当前配置惰性连接并刷新该服务器
     * 的工具缓存；一切失败（未启用、未授权、连接失败、超时、对端报错）
     * 都回错误信封，不抛给上层、不静默。
     */
    suspend fun call(
        serverId: String,
        toolName: String,
        arguments: JsonObject,
    ): List<UIMessagePart> {
        val config = store.load().servers.firstOrNull { it.id == serverId }
            ?: return mcpErrorParts(serverId, toolName, "MCP 服务器配置不存在（可能已被删除）")
        if (!config.enabled) {
            return mcpErrorParts(config.name, toolName, "MCP 服务器已停用: ${config.name}")
        }
        val connection = try {
            lifecycleMutex.withLock { ensureConnectedLocked(config) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            setStatus(
                McpServerStatus(
                    config.id, config.name, McpServerState.ERROR,
                    error = (e.message ?: e.javaClass.simpleName).take(300),
                ),
            )
            return mcpErrorParts(
                config.name, toolName,
                "连接 MCP 服务器失败: ${e.message ?: e.javaClass.simpleName}",
            )
        }
        return try {
            val result = withTimeoutOrNull(config.timeoutSeconds * 1_000L) {
                connection.callTool(toolName, arguments)
            } ?: return mcpErrorParts(
                config.name, toolName,
                "MCP 工具调用超时（${config.timeoutSeconds}s）: $toolName",
            )
            mcpResultToParts(config.name, toolName, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mcpErrorParts(
                config.name, toolName,
                "MCP 工具调用失败: ${e.message ?: e.javaClass.simpleName}",
            )
        }
    }

    /** 调用方须持有 [lifecycleMutex]。配置变了或连接已关则重连。 */
    private suspend fun ensureConnectedLocked(config: McpServerConfig): McpConnection {
        val existing = connections[config.id]
        if (existing != null && !existing.closed && existing.config == config) {
            return existing
        }
        existing?.close()
        connections.remove(config.id)
        val connection = connect(config)
        connections[config.id] = connection
        return connection
    }

    private suspend fun connect(config: McpServerConfig): McpConnection {
        var process: Process? = null
        val stderr = StringBuilder()
        val transport: AbstractTransport = when (config.transport) {
            McpTransport.STDIO -> {
                val root = workspaceRoot()
                val cwd = when {
                    config.cwd.isBlank() -> root
                    Path.of(config.cwd).isAbsolute -> Path.of(config.cwd)
                    else -> root.resolve(config.cwd).normalize()
                }
                require(Files.isDirectory(cwd)) { "MCP 服务器工作目录不存在: $cwd" }
                val command = resolveStdioCommand(
                    config.command,
                    System.getProperty("os.name").orEmpty(),
                    ::onPath,
                )
                val builder = ProcessBuilder(listOf(command) + config.resolveArgs(resolver))
                    .directory(cwd.toFile())
                    .redirectErrorStream(false)
                builder.environment().putAll(config.resolveEnv(resolver))
                val proc = withContext(Dispatchers.IO) { builder.start() }
                process = proc
                // stderr 单独排空进有界缓冲：不排空子进程会堵死；
                // 内容只在连接失败时截尾进错误信息，不写日志。
                Thread {
                    runCatching {
                        proc.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                            synchronized(stderr) {
                                stderr.append(line).append('\n')
                                if (stderr.length > STDERR_BUFFER_CHARS) {
                                    stderr.delete(0, stderr.length - STDERR_BUFFER_CHARS)
                                }
                            }
                        }
                    }.onFailure { error ->
                        applog.AppLog.w("MCP") { "MCP 子进程 stderr 读取中断: ${error.message}" }
                    }
                }.apply { isDaemon = true; start() }
                StdioClientTransport(
                    proc.inputStream.asSource().buffered(),
                    proc.outputStream.asSink().buffered(),
                )
            }
            McpTransport.HTTP_SSE -> {
                val resolvedHeaders = config.resolveHeaders(resolver)
                SseClientTransport(
                    urlString = config.url,
                    client = httpClient,
                    requestBuilder = {
                        headers.appendAll(
                            StringValues.build {
                                resolvedHeaders.forEach { (name, value) -> append(name, value) }
                            },
                        )
                    },
                )
            }
            McpTransport.STREAMABLE_HTTP -> {
                val resolvedHeaders = config.resolveHeaders(resolver)
                StreamableHttpClientTransport(
                    url = config.url,
                    client = httpClient,
                    requestBuilder = {
                        headers.appendAll(
                            StringValues.build {
                                resolvedHeaders.forEach { (name, value) -> append(name, value) }
                            },
                        )
                    },
                )
            }
        }
        val client = Client(
            clientInfo = Implementation(name = "Yao", version = "0.4.0"),
        )
        val connection = McpConnection(config, client, process) {
            synchronized(stderr) { stderr.toString() }
        }
        transport.onClose { connection.markClosed() }
        try {
            val connected = withTimeoutOrNull(MCP_CONNECT_TIMEOUT_SECONDS * 1_000L) {
                client.connect(transport)
                true
            }
            if (connected == null) {
                throw IllegalStateException(
                    "连接 MCP 服务器超时（${MCP_CONNECT_TIMEOUT_SECONDS}s）: ${config.name}",
                )
            }
        } catch (e: CancellationException) {
            connection.close()
            throw e
        } catch (e: Exception) {
            val tail = connection.stderrExcerpt()
            connection.close()
            val base = e.message ?: e.javaClass.simpleName
            throw IllegalStateException(
                if (tail.isNotBlank()) "$base（子进程 stderr 尾部: $tail）" else base,
                e,
            )
        }
        return connection
    }
}
