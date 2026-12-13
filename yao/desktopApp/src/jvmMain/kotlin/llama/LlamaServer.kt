package llama

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * llama-server 子进程生命周期：启动 / 健康检查 / 停止。
 *
 * 失败一律显式抛错并附日志尾部（进程提前退出、健康检查超时、端口被占
 * 都会在日志里留下原因），不静默重试、不留僵尸进程：超时或失败时
 * 主动终止刚拉起的子进程。应用退出时经 shutdown hook 终止子进程，
 * 避免本地模型进程残留占用内存与端口。
 */

enum class LlamaServerState { STOPPED, STARTING, RUNNING, FAILED }

data class LlamaServerStatus(
    val state: LlamaServerState,
    val baseUrl: String,
    val modelId: String,
    val pid: Long? = null,
    val message: String = "",
    val logTail: String = "",
)

/** 子进程句柄抽象，便于单测注入假进程验证生命周期分支。 */
interface LlamaProcessHandle {
    val pid: Long?
    fun isAlive(): Boolean
    fun exitCodeOrNull(): Int?
    fun destroy()
    fun destroyForcibly()
    fun waitFor(timeoutMs: Long): Boolean
}

private class RealProcessHandle(private val process: Process) : LlamaProcessHandle {
    override val pid: Long? get() = process.pid()
    override fun isAlive(): Boolean = process.isAlive
    override fun exitCodeOrNull(): Int? =
        if (process.isAlive) null else runCatching { process.exitValue() }.getOrNull()

    override fun destroy() = process.destroy()
    override fun destroyForcibly() {
        process.destroyForcibly()
    }

    override fun waitFor(timeoutMs: Long): Boolean =
        runCatching { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
}

/** 构造 llama-server 命令行（纯函数，单测覆盖参数形态）。 */
fun buildLlamaServerCommand(config: LlamaConfig, binary: Path): List<String> {
    val valid = config.validated()
    val command = mutableListOf(
        binary.toString(),
        "-m", valid.modelPath,
        "--alias", valid.modelId,
        "--host", valid.host,
        "--port", valid.port.toString(),
        "-c", valid.contextSize.toString(),
        "-ngl", valid.gpuLayers.toString(),
        "--parallel", valid.parallel.toString(),
    )
    if (valid.threads > 0) {
        command += listOf("-t", valid.threads.toString())
    }
    if (valid.useJinja) command += "--jinja"
    if (valid.restrictCors) {
        command += listOf("--cors-origins", "localhost", "--no-cors-credentials")
    }
    command += valid.extraArgs
    return command
}

/** 健康检查：GET /health 返回 200 才算就绪（模型加载中 llama-server 回 503）。 */
fun probeLlamaHealth(config: LlamaConfig, timeoutMs: Long = 2000): Boolean =
    runCatching {
        val client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(timeoutMs))
            .build()
        val request = HttpRequest.newBuilder(URI.create(config.healthUrl))
            .timeout(Duration.ofMillis(timeoutMs))
            .GET()
            .build()
        client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200
    }.getOrDefault(false)

class LlamaServerManager(
    private val configProvider: () -> LlamaConfig,
    private val logFile: Path,
    private val processStarter: (List<String>, Path) -> LlamaProcessHandle = { command, log ->
        Files.createDirectories(log.parent)
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()))
            .start()
        RealProcessHandle(process)
    },
    private val healthProbe: (LlamaConfig) -> Boolean = { probeLlamaHealth(it) },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var handle: LlamaProcessHandle? = null
    private var state: LlamaServerState = LlamaServerState.STOPPED
    private var lastMessage: String = ""
    private var hookInstalled = false

    @Synchronized
    fun status(): LlamaServerStatus {
        val config = configProvider().validated()
        val current = handle
        val effective = when {
            state == LlamaServerState.RUNNING && current?.isAlive() != true ->
                LlamaServerState.FAILED
            else -> state
        }
        if (effective == LlamaServerState.FAILED && state == LlamaServerState.RUNNING) {
            state = LlamaServerState.FAILED
            lastMessage = "llama-server 进程已退出（退出码 ${current?.exitCodeOrNull() ?: "未知"}），" +
                "请看日志尾部排查后重新启动"
        }
        return LlamaServerStatus(
            state = effective,
            baseUrl = config.baseUrl,
            modelId = config.modelId,
            pid = current?.takeIf { it.isAlive() }?.pid,
            message = lastMessage,
            logTail = logTail(),
        )
    }

    /** 当前是否健康可用（进程在且 /health 200）。 */
    fun isHealthy(): Boolean {
        val config = configProvider().validated()
        return synchronized(this) { handle?.isAlive() == true } && healthProbe(config)
    }

    /**
     * 启动子进程并等健康检查通过后才返回 RUNNING。
     * 已在运行且健康时幂等返回；已在运行但不健康时显式报错，
     * 不静默杀掉重拉（先 llama_stop 再 start，避免掩盖问题）。
     */
    @Synchronized
    fun start(): LlamaServerStatus {
        val config = configProvider().validated()
        val current = handle
        if (current?.isAlive() == true) {
            if (healthProbe(config)) {
                state = LlamaServerState.RUNNING
                lastMessage = "llama-server 已在运行，未重复启动"
                return status()
            }
            throw IllegalStateException(
                "llama-server 进程在运行（pid ${current.pid ?: "未知"}）但健康检查未通过" +
                    "（${config.healthUrl}）。请先 llama_stop 后再启动；日志尾部:\n${logTail()}"
            )
        }
        val binary = config.validatedForStart()
        val command = buildLlamaServerCommand(config, binary)
        state = LlamaServerState.STARTING
        lastMessage = "正在启动 llama-server，等待模型加载"
        val started = try {
            processStarter(command, logFile)
        } catch (e: Exception) {
            state = LlamaServerState.FAILED
            lastMessage = "llama-server 启动失败: ${e.message ?: e.javaClass.simpleName}"
            throw IllegalStateException(lastMessage, e)
        }
        handle = started
        installShutdownHook()
        val deadline = clockMs() + config.startupTimeoutSec * 1000L
        while (true) {
            if (!started.isAlive()) {
                state = LlamaServerState.FAILED
                lastMessage = "llama-server 启动后退出（退出码 ${started.exitCodeOrNull() ?: "未知"}）"
                throw IllegalStateException("$lastMessage。日志尾部:\n${logTail()}")
            }
            if (healthProbe(config)) {
                state = LlamaServerState.RUNNING
                lastMessage = "llama-server 已就绪: ${config.baseUrl}（模型 ${config.modelId}）"
                return status()
            }
            if (clockMs() >= deadline) {
                terminate(started)
                handle = null
                state = LlamaServerState.FAILED
                lastMessage = "llama-server 在 ${config.startupTimeoutSec} 秒内未通过健康检查" +
                    "（${config.healthUrl}），已终止子进程；" +
                    "大模型加载慢可调大 startupTimeoutSec。日志尾部:\n${logTail()}"
                throw IllegalStateException(lastMessage)
            }
            sleeper(500)
        }
    }

    /** 停止子进程：先温和终止，5 秒未退再强制终止；未运行时幂等返回。 */
    @Synchronized
    fun stop(): LlamaServerStatus {
        val current = handle
        if (current == null || !current.isAlive()) {
            handle = null
            state = LlamaServerState.STOPPED
            lastMessage = "llama-server 未在运行，无需停止"
            return status()
        }
        terminate(current)
        handle = null
        state = LlamaServerState.STOPPED
        lastMessage = "llama-server 已停止"
        return status()
    }

    private fun terminate(target: LlamaProcessHandle) {
        target.destroy()
        if (!target.waitFor(5000)) {
            target.destroyForcibly()
            target.waitFor(5000)
        }
    }

    private fun installShutdownHook() {
        if (hookInstalled) return
        hookInstalled = true
        runCatching {
            Runtime.getRuntime().addShutdownHook(Thread {
                runCatching { handle?.destroy() }
            })
        }
    }

    /** 日志尾部（最多 40 行 / 4000 字符），供状态与报错展示。 */
    fun logTail(maxLines: Int = 40, maxChars: Int = 4000): String {
        if (!Files.isRegularFile(logFile)) return ""
        return runCatching {
            val lines = Files.readAllLines(logFile)
            lines.takeLast(maxLines).joinToString("\n").takeLast(maxChars)
        }.getOrDefault("")
    }
}
