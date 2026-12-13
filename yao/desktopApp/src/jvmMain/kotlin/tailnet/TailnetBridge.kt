package tailnet

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

/**
 * tsnet 内嵌尾网节点桥（子进程路线）。
 *
 * 取舍：Go 桥独立进程 + stdin/stdout JSON 行协议，不做 JNI——
 * 崩溃隔离（桥崩不带崩主进程）、协议可单测、跨平台只换二进制；
 * 代价是多一个进程与行协议编解码。桥源码在仓库 tailnet/ 目录，
 * 预编译二进制不进源码包，用户按说明构建后放 .yao/bin/ 或设路径。
 *
 * 桥职责：tsnet 节点入网后监听尾网端口，转发到本机 Web 服务端口；
 * Web 服务本身仍只绑 127.0.0.1，尾网是唯一新增入口，token 鉴权不变。
 */

@Serializable
data class TailnetCommand(
    val cmd: String,
    val hostname: String = "",
    val authKey: String = "",
    val controlUrl: String = "",
    val stateDir: String = "",
    val listenPort: Int = 0,
    val forwardTo: String = "",
)

@Serializable
data class TailnetEvent(
    val event: String,
    val ips: List<String> = emptyList(),
    val loginUrl: String = "",
    val message: String = "",
    val hostname: String = "",
)

enum class TailnetState { STOPPED, STARTING, NEEDS_LOGIN, RUNNING, FAILED }

data class TailnetStatus(
    val state: TailnetState = TailnetState.STOPPED,
    val ips: List<String> = emptyList(),
    val loginUrl: String = "",
    val message: String = "",
    val restartCount: Int = 0,
) {
    fun accessAddresses(port: Int): List<String> =
        ips.map { ip -> if (ip.contains(":")) "http://[$ip]:$port/" else "http://$ip:$port/" }
}

private val tailnetJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

fun encodeTailnetCommand(command: TailnetCommand): String =
    tailnetJson.encodeToString(TailnetCommand.serializer(), command)

fun decodeTailnetEvent(line: String): TailnetEvent? =
    runCatching { tailnetJson.decodeFromString(TailnetEvent.serializer(), line.trim()) }
        .getOrNull()
        ?.takeIf { it.event.isNotBlank() }

/** 事件 → 状态迁移（纯函数，可单测）。未知事件保持原状态并记录消息。 */
fun applyTailnetEvent(status: TailnetStatus, event: TailnetEvent): TailnetStatus =
    when (event.event) {
        "starting" -> status.copy(state = TailnetState.STARTING, message = event.message)
        "needs_login" -> status.copy(
            state = TailnetState.NEEDS_LOGIN, loginUrl = event.loginUrl,
            message = event.message.ifBlank { "等待浏览器登录授权" },
        )
        "ready" -> status.copy(
            state = TailnetState.RUNNING, ips = event.ips, loginUrl = "",
            message = event.message.ifBlank { "尾网节点已入网" },
        )
        "error" -> status.copy(state = TailnetState.FAILED, message = event.message)
        "stopped" -> status.copy(state = TailnetState.STOPPED, ips = emptyList(), loginUrl = "")
        else -> status.copy(message = event.message.ifBlank { status.message })
    }

/** 桥二进制查找：设置路径 > YAO_TAILNET_BIN > .yao/bin/yao-tailnet[.exe]。 */
fun resolveTailnetBinary(configuredPath: String, yaoDir: Path): Path? {
    val candidates = mutableListOf<Path>()
    if (configuredPath.isNotBlank()) candidates.add(Path.of(configuredPath.trim()))
    System.getenv("YAO_TAILNET_BIN")?.trim()?.ifBlank { null }
        ?.let { candidates.add(Path.of(it)) }
    val exe = if (System.getProperty("os.name").lowercase().contains("windows")) {
        "yao-tailnet.exe"
    } else {
        "yao-tailnet"
    }
    candidates.add(yaoDir.resolve("bin").resolve(exe))
    return candidates.firstOrNull { Files.isRegularFile(it) }
}

const val TAILNET_MAX_RESTARTS = 3

/**
 * 桥进程管理：启动/停止/状态，崩溃显式提示并自动重启（上限
 * [TAILNET_MAX_RESTARTS] 次，退避递增），超限停在 FAILED 不静默重试。
 */
class TailnetBridge(
    private val yaoDir: Path,
    private val onStatus: (TailnetStatus) -> Unit = {},
    private val processStarter: (List<String>) -> Process = { command ->
        ProcessBuilder(command).redirectErrorStream(false).start()
    },
) {
    @Volatile
    var status: TailnetStatus = TailnetStatus()
        private set

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var lastStart: TailnetCommand? = null
    private var binary: Path? = null
    @Volatile
    private var stopping = false

    @Synchronized
    fun start(binaryPath: Path, command: TailnetCommand) {
        check(process == null) { "尾网节点已在运行或启动中" }
        require(Files.isRegularFile(binaryPath)) {
            "尾网桥二进制不存在: $binaryPath（按 tailnet/README.md 构建后放入 .yao/bin/）"
        }
        binary = binaryPath
        lastStart = command
        stopping = false
        update(TailnetStatus(state = TailnetState.STARTING, message = "尾网节点启动中…"))
        launch()
    }

    private fun launch() {
        val bin = binary ?: return
        val command = lastStart ?: return
        val proc = processStarter(listOf(bin.toAbsolutePath().toString()))
        process = proc
        writer = proc.outputStream.bufferedWriter()
        send(command)
        thread(name = "yao-tailnet-reader", isDaemon = true) {
            readLoop(proc)
        }
        thread(name = "yao-tailnet-stderr", isDaemon = true) {
            runCatching {
                proc.errorStream.bufferedReader().forEachLine { line ->
                    applog.AppLog.i("tailnet") { line }
                }
            }.onFailure { error ->
                applog.AppLog.w("tailnet") { "尾网桥 stderr 读取中断: ${error.message}" }
            }
        }
    }

    private fun readLoop(proc: Process) {
        val reader: BufferedReader = proc.inputStream.bufferedReader()
        runCatching {
            reader.forEachLine { line ->
                decodeTailnetEvent(line)?.let { event ->
                    synchronized(this) { update(applyTailnetEvent(status, event)) }
                }
            }
        }.onFailure { error ->
            applog.AppLog.w("tailnet") { "尾网桥事件读取中断: ${error.message}" }
        }
        val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
        synchronized(this) {
            if (process === proc) {
                process = null
                writer = null
            }
            if (stopping) {
                update(status.copy(state = TailnetState.STOPPED, ips = emptyList()))
                return
            }
            // 崩溃：显式提示 + 有限自动重启。
            if (status.restartCount < TAILNET_MAX_RESTARTS) {
                val next = status.restartCount + 1
                update(
                    status.copy(
                        state = TailnetState.STARTING,
                        restartCount = next,
                        message = "尾网桥进程退出（exit=$exitCode），自动重启 $next/$TAILNET_MAX_RESTARTS…",
                    ),
                )
                thread(name = "yao-tailnet-restart", isDaemon = true) {
                    Thread.sleep(1_000L * next)
                    synchronized(this@TailnetBridge) {
                        if (!stopping && process == null) launch()
                    }
                }
            } else {
                update(
                    status.copy(
                        state = TailnetState.FAILED,
                        message = "尾网桥进程退出（exit=$exitCode），已达自动重启上限" +
                            "（$TAILNET_MAX_RESTARTS 次），请检查桥二进制与日志后手动启动",
                    ),
                )
            }
        }
    }

    @Synchronized
    fun requestStatus() {
        send(TailnetCommand(cmd = "status"))
    }

    @Synchronized
    fun stop() {
        stopping = true
        send(TailnetCommand(cmd = "stop"))
        val proc = process
        process = null
        writer = null
        if (proc != null) {
            thread(name = "yao-tailnet-stop", isDaemon = true) {
                if (!proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }
        update(TailnetStatus(state = TailnetState.STOPPED, message = "尾网节点已停止"))
    }

    private fun send(command: TailnetCommand) {
        // 指令发送失败不静默：状态谎报已启动/已停止比报错更糟。
        val currentWriter = writer
        if (currentWriter == null) {
            if (command.cmd != "stop") {
                applog.AppLog.w("tailnet") { "尾网桥未运行，指令 ${command.cmd} 未发送" }
            }
            return
        }
        runCatching {
            currentWriter.apply {
                write(encodeTailnetCommand(command))
                newLine()
                flush()
            }
        }.onFailure { error ->
            applog.AppLog.w("tailnet") { "尾网桥指令 ${command.cmd} 发送失败: ${error.message}" }
            yao.UserWarnings.postOnce(
                "tailnet-send-${command.cmd}",
                "⚠️ 尾网桥指令发送失败（${command.cmd}）: ${error.message}",
            )
        }
    }

    private fun update(next: TailnetStatus) {
        status = next
        onStatus(next)
    }
}

/** 桥状态目录：.yao/tailnet（节点密钥与状态，只存本机）。 */
fun tailnetStateDir(yaoDir: Path): File =
    yaoDir.resolve("tailnet").toFile().apply { mkdirs() }
