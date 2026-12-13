package llama

import FileSystemWorkspaceIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import providers.ProviderBook
import java.nio.file.Files
import java.nio.file.Path

/**
 * 本地 llama.cpp 工具集：status 免审，configure / start / stop / chat 需审批
 * （写配置、拉起子进程、占用本地算力都应经用户确认）。
 *
 * start 成功后把 OpenAI 兼容条目幂等注册进提供商配置（经注入的读写回调），
 * 但不自动切换当前选中提供商；注册失败显式写进结果，不掩盖服务已启动的事实。
 * 二进制与模型缺失时结果里带官方下载提示，不自动下载大模型。
 */
fun createLlamaTools(
    store: LlamaConfigStore,
    manager: LlamaServerManager,
    client: LlamaClient,
    loadProviderBook: () -> ProviderBook,
    saveProviderBook: (ProviderBook) -> Unit,
): List<Tool> = listOf(
    Tool(
        name = "llama_status",
        description = "查看本地 llama.cpp 配置与运行状态：二进制/模型路径是否存在、" +
            "子进程状态、健康检查、是否已注册为提供商。缺失时给出下载提示。",
        parameters = { schema(emptyMap(), emptyList()) },
        execute = {
            guarded {
                val config = store.load()
                val status = manager.status()
                val binary = resolveServerBinary(config.serverBinaryPath)
                val modelExists = config.modelPath.isNotBlank() &&
                    Files.isRegularFile(Path.of(config.modelPath))
                val registered = runCatching {
                    loadProviderBook().providers.any { it.name == LLAMA_PROVIDER_NAME }
                }.getOrNull()
                textResult(buildJsonObject {
                    put("state", status.state.name)
                    put("healthy", manager.isHealthy())
                    put("baseUrl", config.baseUrl)
                    put("modelId", config.modelId)
                    status.pid?.let { put("pid", it) }
                    if (status.message.isNotBlank()) put("message", status.message)
                    put("serverBinaryPath", config.serverBinaryPath)
                    put("serverBinaryResolved", binary?.toString() ?: "")
                    put("modelPath", config.modelPath)
                    put("modelExists", modelExists)
                    put("providerName", LLAMA_PROVIDER_NAME)
                    put("providerRegistered", registered ?: false)
                    if (binary == null) {
                        put("binaryHint", "未找到 llama-server，请从 $LLAMA_RELEASES_URL " +
                            "下载对应平台预编译包，解压后用 llama_configure 填路径")
                    }
                    if (!modelExists) {
                        put("modelHint", "GGUF 模型未就绪，请自备模型文件" +
                            "（可从 $LLAMA_MODEL_HINT_URL 下载）后用 llama_configure 填 modelPath")
                    }
                    if (status.logTail.isNotBlank()) put("logTail", status.logTail)
                })
            }
        },
    ),
    Tool(
        name = "llama_configure",
        description = "更新本地 llama.cpp 配置（只改传入字段）：serverBinaryPath、modelPath（GGUF）、" +
            "modelAlias、port、contextSize、gpuLayers、threads、parallel、useJinja、" +
            "restrictCors、startupTimeoutSec。模型路径填了但文件不存在时拒绝保存并显式报错。",
        parameters = {
            schema(
                mapOf(
                    "serverBinaryPath" to stringProp("llama-server 可执行文件路径，裸名按 PATH 查找"),
                    "modelPath" to stringProp("GGUF 模型文件绝对路径"),
                    "modelAlias" to stringProp("API 模型名，留空按文件名推导"),
                    "port" to intProp("回环监听端口 1024..65535，默认 18080"),
                    "contextSize" to intProp("上下文长度，默认 4096"),
                    "gpuLayers" to intProp("GPU 卸载层数，0 为纯 CPU"),
                    "threads" to intProp("生成线程数，0 为自动"),
                    "parallel" to intProp("并行槽位，默认 1"),
                    "useJinja" to boolProp("使用 Jinja 聊天模板，默认 true"),
                    "restrictCors" to boolProp("限制 CORS 为同源，默认 true"),
                    "startupTimeoutSec" to intProp("启动健康检查超时秒数，默认 120"),
                ),
                emptyList(),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val current = store.load()
                val updated = current.copy(
                    serverBinaryPath = obj.str("serverBinaryPath") ?: current.serverBinaryPath,
                    modelPath = obj.str("modelPath") ?: current.modelPath,
                    modelAlias = obj.str("modelAlias") ?: current.modelAlias,
                    port = obj.int("port") ?: current.port,
                    contextSize = obj.int("contextSize") ?: current.contextSize,
                    gpuLayers = obj.int("gpuLayers") ?: current.gpuLayers,
                    threads = obj.int("threads") ?: current.threads,
                    parallel = obj.int("parallel") ?: current.parallel,
                    useJinja = obj.bool("useJinja") ?: current.useJinja,
                    restrictCors = obj.bool("restrictCors") ?: current.restrictCors,
                    startupTimeoutSec = obj.int("startupTimeoutSec") ?: current.startupTimeoutSec,
                ).validated()
                if (updated.modelPath.isNotBlank() &&
                    !Files.isRegularFile(Path.of(updated.modelPath))
                ) {
                    return@guarded errorResult(
                        "GGUF 模型文件不存在，未保存配置: ${updated.modelPath}。" +
                            "请确认路径，或从 $LLAMA_MODEL_HINT_URL 下载后重试"
                    )
                }
                if (updated.modelPath.isNotBlank() &&
                    !updated.modelPath.lowercase().endsWith(".gguf")
                ) {
                    return@guarded errorResult(
                        "模型文件不是 .gguf 后缀，未保存配置: ${updated.modelPath}"
                    )
                }
                store.save(updated)
                textResult(buildJsonObject {
                    put("saved", true)
                    put("baseUrl", updated.baseUrl)
                    put("modelId", updated.modelId)
                    put("modelPath", updated.modelPath)
                    put("serverBinaryResolved",
                        resolveServerBinary(updated.serverBinaryPath)?.toString() ?: "")
                    put("note", "配置已保存；服务运行中改配置需 llama_stop 后重新 llama_start 才生效")
                })
            }
        },
    ),
    Tool(
        name = "llama_start",
        description = "启动本地 llama-server 子进程并等健康检查通过，随后把 OpenAI 兼容条目" +
            "「$LLAMA_PROVIDER_NAME」注册进提供商配置（不自动切换当前选中提供商）。" +
            "二进制或模型缺失、启动失败时显式报错并附日志尾部。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { true },
        execute = {
            guarded {
                val status = withContext(Dispatchers.IO) { manager.start() }
                val config = store.load()
                var registrationNote: String
                try {
                    val book = loadProviderBook()
                    saveProviderBook(ensureLlamaProvider(book, config))
                    registrationNote = "已注册提供商「$LLAMA_PROVIDER_NAME」" +
                        "（${config.baseUrl}，模型 ${config.modelId}）；" +
                        "未自动切换当前选中提供商，请在提供商列表里手动选择后聊天"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    registrationNote = "服务已启动，但注册提供商失败: " +
                        "${e.message ?: e.javaClass.simpleName}。" +
                        "可手动新增 OpenAI 兼容提供商指向 ${config.baseUrl}"
                }
                textResult(buildJsonObject {
                    put("state", status.state.name)
                    put("baseUrl", status.baseUrl)
                    put("modelId", status.modelId)
                    status.pid?.let { put("pid", it) }
                    put("message", status.message)
                    put("providerRegistration", registrationNote)
                })
            }
        },
    ),
    Tool(
        name = "llama_stop",
        description = "停止本地 llama-server 子进程（温和终止，超时强制终止）。未运行时幂等返回。",
        parameters = { schema(emptyMap(), emptyList()) },
        needsApproval = { true },
        execute = {
            guarded {
                val status = withContext(Dispatchers.IO) { manager.stop() }
                textResult(buildJsonObject {
                    put("state", status.state.name)
                    put("message", status.message)
                })
            }
        },
    ),
    Tool(
        name = "llama_chat",
        description = "直接向本地 llama-server 流式生成一轮回复（不经当前选中提供商），" +
            "用于验证本地模型。服务未启动时显式报错，请先 llama_start。",
        parameters = {
            schema(
                mapOf(
                    "prompt" to stringProp("用户提示词"),
                    "system" to stringProp("可选系统提示词"),
                    "temperature" to buildJsonObject {
                        put("type", "number"); put("description", "采样温度 0..2，可选")
                    },
                    "maxTokens" to intProp("最大生成 token 数，可选"),
                ),
                listOf("prompt"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val prompt = obj.str("prompt")?.takeIf { it.isNotBlank() }
                    ?: return@guarded errorResult("prompt 不能为空")
                val messages = buildList {
                    obj.str("system")?.takeIf { it.isNotBlank() }
                        ?.let { add(LlamaChatMessage("system", it)) }
                    add(LlamaChatMessage("user", prompt))
                }
                var chunks = 0
                val text = withContext(Dispatchers.IO) {
                    client.streamChat(
                        messages,
                        temperature = obj.double("temperature"),
                        maxTokens = obj.int("maxTokens"),
                    ) { chunks++ }
                }
                textResult(buildJsonObject {
                    put("modelId", store.load().modelId)
                    put("streamChunks", chunks)
                    put("text", text)
                })
            }
        },
    ),
)

/**
 * llama 桌面装配：配置与日志都在工作区 .yao 目录下。
 * YaoServices 只需一行注册调用本对象的 [tools]。
 */
object LlamaServices {
    private val yaoDir: Path by lazy {
        FileSystemWorkspaceIO.defaultRoot().resolve(".yao").also {
            Files.createDirectories(it)
        }
    }

    val store: LlamaConfigStore by lazy { LlamaConfigStore(yaoDir.resolve("llama.json")) }

    val manager: LlamaServerManager by lazy {
        LlamaServerManager(
            configProvider = { store.load() },
            logFile = yaoDir.resolve("llama-server.log"),
        )
    }

    val client: LlamaClient by lazy { LlamaClient(configProvider = { store.load() }) }

    fun tools(
        loadProviderBook: () -> ProviderBook,
        saveProviderBook: (ProviderBook) -> Unit,
    ): List<Tool> = createLlamaTools(store, manager, client, loadProviderBook, saveProviderBook)
}

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun intProp(description: String): JsonObject = buildJsonObject {
    put("type", "integer")
    put("description", description)
}

private fun boolProp(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

private fun schema(props: Map<String, JsonObject>, required: List<String>): InputSchema.Obj =
    InputSchema.Obj(
        properties = JsonObject(props),
        required = required,
    )

private fun JsonElement.obj(): JsonObject = (this as? JsonObject) ?: JsonObject(emptyMap())

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.double(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull

private fun JsonObject.bool(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

private fun textResult(payload: JsonObject): List<UIMessagePart> =
    listOf(UIMessagePart.Text(payload.toString()))

private fun errorResult(message: String): List<UIMessagePart> =
    textResult(buildJsonObject { put("error", message) })

private suspend fun guarded(block: suspend () -> List<UIMessagePart>): List<UIMessagePart> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        errorResult(e.message ?: e.javaClass.simpleName)
    }
