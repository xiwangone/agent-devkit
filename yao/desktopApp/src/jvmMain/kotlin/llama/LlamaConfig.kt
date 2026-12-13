package llama

import FileSystemWorkspaceIO
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import providers.ProviderBook
import yao.CorruptFileBackup
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.uuid.Uuid

/**
 * 本地 llama.cpp（GGUF）桌面配置，存工作区 `.yao/llama.json`。
 *
 * 落地形态为子进程 `llama-server`（评估见同目录 README-llama.md）：
 * 二进制与模型文件均由用户自备并在此填路径，本应用不内置下载大模型，
 * 只在报错与状态里给出官方下载地址提示。服务只绑回环地址、无 API key，
 * 因此 host 不允许填非回环地址，避免本地模型被局域网直接调用。
 * 作为提供商时注册为 OpenAI 兼容条目，复用既有流式生成链路。
 */

/** 注册进提供商列表时使用的固定名称，幂等合并以此识别既有条目。 */
const val LLAMA_PROVIDER_NAME = "Local · llama.cpp"

/** llama-server 官方预编译包下载页（提示用，不自动下载）。 */
const val LLAMA_RELEASES_URL = "https://github.com/ggml-org/llama.cpp/releases"

/** GGUF 模型文件常见获取处（提示用，模型许可由用户自行确认）。 */
const val LLAMA_MODEL_HINT_URL = "https://huggingface.co/models?library=gguf"

@Serializable
data class LlamaConfig(
    /** llama-server 可执行文件路径；填裸名时按 PATH 查找。 */
    val serverBinaryPath: String = "llama-server",
    /** GGUF 模型文件路径（用户自备）；留空表示尚未配置，启动时显式报错。 */
    val modelPath: String = "",
    /** API 里暴露的模型名（--alias）；留空按模型文件名推导。 */
    val modelAlias: String = "",
    /** 只允许回环地址，校验时拒绝其他值。 */
    val host: String = "127.0.0.1",
    val port: Int = 18080,
    /** 上下文长度（-c）。 */
    val contextSize: Int = 4096,
    /** GPU 卸载层数（-ngl）；0 为纯 CPU。 */
    val gpuLayers: Int = 0,
    /** 生成线程数（-t）；0 表示不下发、由 llama-server 自行决定。 */
    val threads: Int = 0,
    /** 并行槽位（--parallel）。 */
    val parallel: Int = 1,
    /** 使用 Jinja 聊天模板（工具调用依赖它）；旧版二进制不支持时可关。 */
    val useJinja: Boolean = true,
    /** 限制 CORS 为同源（--cors-origins localhost）；旧版二进制不支持时可关。 */
    val restrictCors: Boolean = true,
    /** 启动后等待 /health 就绪的超时秒数；大模型加载慢可调大。 */
    val startupTimeoutSec: Int = 120,
    /**
     * 透传给 llama-server 的额外参数（如 --flash-attn）。
     * 禁止覆盖 host/port/model/alias/api-key，这些由本配置统一管理。
     */
    val extraArgs: List<String> = emptyList(),
) {
    /** 保存 / 启动前校验；不合法抛 IllegalArgumentException，消息可直接展示。 */
    fun validated(): LlamaConfig {
        require(serverBinaryPath.isNotBlank()) { "llama-server 路径不能为空" }
        val normalizedHost = when (host.trim().lowercase()) {
            "127.0.0.1", "localhost" -> "127.0.0.1"
            "::1" -> "::1"
            else -> throw IllegalArgumentException(
                "llama-server 只允许绑回环地址（127.0.0.1 / localhost / ::1），" +
                    "当前值: $host。服务无 API key，绑非回环会把本地模型暴露给局域网"
            )
        }
        require(port in 1024..65535) { "llama-server 端口须在 1024..65535，当前值: $port" }
        require(contextSize in 512..1_048_576) {
            "上下文长度须在 512..1048576，当前值: $contextSize"
        }
        require(gpuLayers in 0..999) { "GPU 层数须在 0..999，当前值: $gpuLayers" }
        require(threads in 0..256) { "线程数须在 0..256（0 为自动），当前值: $threads" }
        require(parallel in 1..16) { "并行槽位须在 1..16，当前值: $parallel" }
        require(startupTimeoutSec in 5..1800) {
            "启动超时须在 5..1800 秒，当前值: $startupTimeoutSec"
        }
        require(modelAlias.isBlank() || modelAlias.none { it.isWhitespace() || it == ',' }) {
            "模型别名不能含空白或逗号: $modelAlias"
        }
        val forbidden = setOf(
            "--host", "--port", "-m", "--model", "-a", "--alias",
            "--api-key", "--api-key-file", "-hf", "--hf-repo",
        )
        for (arg in extraArgs) {
            require(arg.isNotBlank() && arg.none { it == '\n' || it == '\r' }) {
                "extraArgs 含空白或换行参数，已拒绝: ${arg.take(40)}"
            }
            val name = arg.substringBefore('=')
            require(name !in forbidden) {
                "extraArgs 不得覆盖 $name，该项由 llama 配置统一管理"
            }
        }
        return copy(
            serverBinaryPath = serverBinaryPath.trim(),
            modelPath = modelPath.trim(),
            modelAlias = modelAlias.trim(),
            host = normalizedHost,
        )
    }

    /** OpenAI 兼容基地址，注册提供商与本地客户端共用。 */
    val baseUrl: String
        get() = if (host == "::1") "http://[::1]:$port/v1" else "http://$host:$port/v1"

    /** 健康检查地址（llama-server 的 /health 在 /v1 之外）。 */
    val healthUrl: String
        get() = if (host == "::1") "http://[::1]:$port/health" else "http://$host:$port/health"

    /** API 模型名：别名优先，否则取模型文件名去 .gguf 后缀。 */
    val modelId: String
        get() {
            if (modelAlias.isNotBlank()) return modelAlias
            val fileName = modelPath.replace('\\', '/').substringAfterLast('/')
            return fileName.removeSuffix(".gguf").removeSuffix(".GGUF")
                .ifBlank { "local-model" }
        }

    /**
     * 启动前文件校验：二进制与模型任一缺失都显式报错并给出获取提示，
     * 不静默降级、不自动下载。返回解析后的二进制绝对路径。
     */
    fun validatedForStart(
        pathEnv: String? = System.getenv("PATH"),
        isWindows: Boolean = System.getProperty("os.name").orEmpty().contains("win", true),
    ): Path {
        val config = validated()
        if (config.modelPath.isBlank()) {
            throw IllegalStateException(
                "尚未配置 GGUF 模型路径：请先用 llama_configure 填 modelPath" +
                    "（模型文件需自备，可从 $LLAMA_MODEL_HINT_URL 下载 GGUF 量化模型）"
            )
        }
        val model = Path.of(config.modelPath)
        if (!Files.isRegularFile(model)) {
            throw IllegalStateException(
                "GGUF 模型文件不存在: ${config.modelPath}。" +
                    "请确认路径，或从 $LLAMA_MODEL_HINT_URL 下载后重新配置"
            )
        }
        if (!config.modelPath.lowercase().endsWith(".gguf")) {
            throw IllegalStateException(
                "模型文件不是 .gguf 后缀，llama-server 无法加载: ${config.modelPath}"
            )
        }
        return resolveServerBinary(config.serverBinaryPath, pathEnv, isWindows)
            ?: throw IllegalStateException(
                "找不到 llama-server 可执行文件: ${config.serverBinaryPath}。" +
                    "请从 $LLAMA_RELEASES_URL 下载对应平台预编译包，解压后把" +
                    " llama-server 路径填入 llama 配置（或将其目录加入 PATH）"
            )
    }

    /** 注册为 OpenAI 兼容提供商条目；无密钥（回环服务），模型能力不虚报。 */
    fun toProviderSetting(existingId: Uuid? = null): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(
            id = existingId ?: Uuid.random(),
            enabled = true,
            name = LLAMA_PROVIDER_NAME,
            baseUrl = baseUrl,
            apiKey = "",
            models = listOf(
                Model(
                    modelId = modelId,
                    displayName = modelId,
                    contextLength = contextSize,
                )
            ),
        )
}

/**
 * 解析 llama-server 路径：含路径分隔符时按文件校验；裸名时查 PATH
 * （Windows 补 .exe）。找不到返回 null，由调用方显式报错。
 */
fun resolveServerBinary(
    binaryPath: String,
    pathEnv: String? = System.getenv("PATH"),
    isWindows: Boolean = System.getProperty("os.name").orEmpty().contains("win", true),
): Path? {
    val trimmed = binaryPath.trim()
    if (trimmed.isEmpty()) return null
    val names = if (isWindows && !trimmed.lowercase().endsWith(".exe")) {
        listOf(trimmed, "$trimmed.exe")
    } else {
        listOf(trimmed)
    }
    if (trimmed.contains('/') || trimmed.contains('\\')) {
        return names.map { Path.of(it) }
            .firstOrNull { Files.isRegularFile(it) && (isWindows || Files.isExecutable(it)) }
            ?.toAbsolutePath()
    }
    val dirs = pathEnv.orEmpty().split(java.io.File.pathSeparator).filter { it.isNotBlank() }
    for (dir in dirs) {
        for (name in names) {
            val candidate = Path.of(dir, name)
            if (Files.isRegularFile(candidate) && (isWindows || Files.isExecutable(candidate))) {
                return candidate.toAbsolutePath()
            }
        }
    }
    return null
}

/**
 * 把本地 llama 条目幂等合并进提供商配置：按固定名称或相同基地址识别
 * 既有条目并原地更新（保留其 id），没有则追加。不改当前选中项，
 * 避免启动本地模型时静默切换用户正在用的提供商。
 */
fun ensureLlamaProvider(book: ProviderBook, config: LlamaConfig): ProviderBook {
    val valid = config.validated()
    val existing = book.providers.firstOrNull { it.name == LLAMA_PROVIDER_NAME }
        ?: book.providers.firstOrNull {
            it is ProviderSetting.OpenAI && it.baseUrl.trimEnd('/') == valid.baseUrl
        }
    val setting = valid.toProviderSetting(existing?.id)
    val providers = if (existing == null) {
        book.providers + setting
    } else {
        book.providers.map { if (it.id == existing.id) setting else it }
    }
    return book.copy(providers = providers)
}

/** llama 配置读写：工作区根下 .yao/llama.json，原子替换写入。 */
class LlamaConfigStore(private val file: Path) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /** 文件不存在返回默认配置；损坏时备份原件并显式提示，再回退默认。 */
    @Synchronized
    fun load(): LlamaConfig {
        if (!Files.exists(file)) return LlamaConfig()
        return runCatching {
            json.decodeFromString<LlamaConfig>(Files.readString(file)).validated()
        }.getOrElse { error ->
            CorruptFileBackup.backupAndWarn(file, LABEL, cause = error)
            LlamaConfig()
        }
    }

    @Synchronized
    fun save(config: LlamaConfig) {
        val valid = config.validated()
        load()
        CorruptFileBackup.guardOverwrite(file, LABEL)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".llama.json.tmp")
        Files.writeString(tmp, json.encodeToString(LlamaConfig.serializer(), valid))
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val LABEL = "llama 配置"

        fun default(): LlamaConfigStore =
            LlamaConfigStore(FileSystemWorkspaceIO.defaultRoot().resolve(".yao/llama.json"))
    }
}
