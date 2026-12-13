package platform

import java.io.File

enum class HostOs { WINDOWS, LINUX, MACOS, OTHER }
enum class DisplaySession { WINDOWS, X11, WAYLAND, HEADLESS, OTHER }

fun hostOs(osName: String = System.getProperty("os.name").orEmpty()): HostOs {
    val os = osName.lowercase()
    return when {
        // darwin 含 win 子串，mac 判定必须在 windows 之前
        os.contains("mac") || os.contains("darwin") -> HostOs.MACOS
        os.contains("windows") -> HostOs.WINDOWS
        os.contains("linux") -> HostOs.LINUX
        else -> HostOs.OTHER
    }
}

/** Linux 显示会话判定：Wayland 优先（XWayland 下两者变量可并存）。 */
fun displaySession(
    os: HostOs = hostOs(),
    env: (String) -> String? = System::getenv,
): DisplaySession = when (os) {
    HostOs.WINDOWS -> DisplaySession.WINDOWS
    HostOs.LINUX -> when {
        !env("WAYLAND_DISPLAY").isNullOrBlank() -> DisplaySession.WAYLAND
        !env("DISPLAY").isNullOrBlank() -> DisplaySession.X11
        else -> DisplaySession.HEADLESS
    }
    else -> DisplaySession.OTHER
}

/** PATH 中查找可执行文件（Linux/通用口径，不带扩展名猜测）。 */
fun findOnPath(
    name: String,
    pathEnv: String? = System.getenv("PATH"),
): String? {
    if (name.contains('/') ) return name.takeIf { File(it).canExecute() }
    return pathEnv.orEmpty().split(File.pathSeparator)
        .filter { it.isNotBlank() }
        .map { File(it, name) }
        .firstOrNull { it.canExecute() }
        ?.path
}

/** 外部命令运行结果（探测类桥共用）。 */
data class CommandResult(val exitCode: Int, val stdout: String, val stderr: String)

/**
 * 跑外部命令并带超时。stdin 写入后关闭；超时强杀并抛错，不挂死。
 * 密钥类 stdin 不进异常消息。
 */
fun runCommand(
    argv: List<String>,
    stdin: String? = null,
    timeoutSeconds: Long = 10,
    env: Map<String, String> = emptyMap(),
): CommandResult {
    val process = ProcessBuilder(argv)
        .redirectErrorStream(false)
        .apply { environment().putAll(env) }
        .start()
    val out = StringBuilder()
    val err = StringBuilder()
    val tOut = Thread {
        process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { out.append(it).append('\n') }
    }.apply { isDaemon = true; start() }
    val tErr = Thread {
        process.errorStream.bufferedReader(Charsets.UTF_8).forEachLine { err.append(it).append('\n') }
    }.apply { isDaemon = true; start() }
    if (stdin != null) {
        Thread {
            runCatching {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(stdin) }
            }
        }.apply { isDaemon = true; start() }
    } else {
        runCatching { process.outputStream.close() }
    }
    val finished = process.waitFor(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
    if (!finished) {
        process.destroyForcibly()
        throw IllegalStateException("命令超时（${timeoutSeconds}s）: ${argv.firstOrNull()}")
    }
    tOut.join(2_000); tErr.join(2_000)
    return CommandResult(process.exitValue(), out.toString(), err.toString())
}
