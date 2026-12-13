package localtools

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * 默认终端自定义：shell 选择、启动参数、工作目录、环境变量。
 * 探测不到所选 shell 时显式回退自动探测并给出提示，不静默换 shell。
 */
data class TerminalConfig(
    val shell: String = "auto",
    val wslDistro: String = "",
    val args: String = "",
    val cwd: String = "",
    val envText: String = "",
)

data class ResolvedTerminal(
    val argv: List<String>,
    val cwd: Path,
    val env: Map<String, String>,
    /** 非空表示发生了回退/降级，调用方须显式提示用户。 */
    val warning: String? = null,
)

val TERMINAL_SHELL_CHOICES = listOf(
    "auto", "pwsh", "powershell", "cmd", "gitbash", "wsl", "bash", "zsh", "fish", "sh",
)

/** 解析 KEY=VALUE 每行一条的环境变量文本；坏行显式报错不静默跳过。 */
fun parseTerminalEnv(text: String): Map<String, String> {
    val out = linkedMapOf<String, String>()
    text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        .forEach { line ->
            val eq = line.indexOf('=')
            require(eq > 0) { "终端环境变量格式不正确（应为 KEY=VALUE）: $line" }
            val key = line.substring(0, eq).trim()
            require(key.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) {
                "终端环境变量名不合法: $key"
            }
            out[key] = line.substring(eq + 1).trim()
        }
    return out
}

/** 启动参数按空格拆分，支持双引号包裹含空格的参数。 */
fun splitTerminalArgs(args: String): List<String> {
    val out = mutableListOf<String>()
    val current = StringBuilder()
    var inQuote = false
    for (ch in args.trim()) {
        when {
            ch == '"' -> inQuote = !inQuote
            ch.isWhitespace() && !inQuote -> {
                if (current.isNotEmpty()) { out += current.toString(); current.clear() }
            }
            else -> current.append(ch)
        }
    }
    require(!inQuote) { "终端启动参数引号未闭合: $args" }
    if (current.isNotEmpty()) out += current.toString()
    return out
}

private fun shellArgv(name: String, config: TerminalConfig): List<String>? = when (name) {
    "pwsh" -> listOf("pwsh", "-NoProfile", "-NonInteractive", "-Command")
    "powershell" -> listOf("powershell", "-NoProfile", "-NonInteractive", "-Command")
    "cmd" -> listOf("cmd", "/c")
    "gitbash" -> listOf("bash", "-lc")
    "wsl" -> buildList {
        add("wsl")
        if (config.wslDistro.isNotBlank()) { add("-d"); add(config.wslDistro) }
        add("--"); add("bash"); add("-lc")
    }
    "bash", "zsh" -> listOf(name, "-lc")
    "fish", "sh" -> listOf(name, "-c")
    else -> null
}

private fun probeName(name: String): String = when (name) {
    "gitbash" -> "bash"
    else -> name
}

/**
 * 解析有效终端：所选 shell 探测不到回退自动探测并带 warning；
 * 工作目录不存在回退工作区根并带 warning；env 里的 $$凭证名 经
 * [envResolver] 解析，解析不到显式报错。
 */
fun resolveTerminal(
    config: TerminalConfig,
    workspaceRoot: Path,
    osName: String,
    pathLookup: (String) -> Boolean,
    envResolver: (String) -> String? = { null },
): ResolvedTerminal {
    val warnings = mutableListOf<String>()
    val chosen = config.shell.trim().lowercase().ifBlank { "auto" }
    val argv: List<String> = when {
        chosen == "auto" -> detectShell(osName, pathLookup)
        shellArgv(chosen, config) != null && pathLookup(probeName(chosen)) ->
            shellArgv(chosen, config)!!
        shellArgv(chosen, config) != null -> {
            val fallback = detectShell(osName, pathLookup)
            warnings += "所选终端 $chosen 未探测到，已回退为 ${fallback.first()}；" +
                "请安装或在设置里改选。"
            fallback
        }
        else -> {
            // 自定义路径：文件存在且可执行才用，否则回退并提示。
            val file = File(config.shell.trim())
            if (file.isFile && file.canExecute()) {
                listOf(file.absolutePath, "-lc")
            } else {
                val fallback = detectShell(osName, pathLookup)
                warnings += "自定义终端路径不可用：${config.shell}，已回退为 ${fallback.first()}。"
                fallback
            }
        }
    }
    val withArgs = if (config.args.isBlank()) {
        argv
    } else {
        // 启动参数插在命令参数之前（argv 末尾是 -Command/-c/-lc//c 这类开关）。
        argv.dropLast(1) + splitTerminalArgs(config.args) + argv.takeLast(1)
    }
    val cwd: Path = when {
        config.cwd.isBlank() -> workspaceRoot
        else -> {
            val raw = Path.of(config.cwd)
            val resolved = if (raw.isAbsolute) raw else workspaceRoot.resolve(raw)
            val normalized = resolved.normalize()
            if (Files.isDirectory(normalized)) {
                normalized
            } else {
                warnings += "终端工作目录不存在：$normalized，已回退工作区根。"
                workspaceRoot
            }
        }
    }
    val env = parseTerminalEnv(config.envText).mapValues { (key, value) ->
        if (value.startsWith("$$")) {
            envResolver(value.removePrefix("$$"))
                ?: throw IllegalArgumentException(
                    "终端环境变量 $key 的凭证未授权或不存在: ${value.removePrefix("$$")}",
                )
        } else {
            value
        }
    }
    return ResolvedTerminal(
        argv = withArgs,
        cwd = cwd,
        env = env,
        warning = warnings.takeIf { it.isNotEmpty() }?.joinToString(" "),
    )
}

/** 校验终端配置文本项（设置保存前调用）；不合法抛带可读消息的异常。 */
fun validateTerminalConfig(config: TerminalConfig) {
    parseTerminalEnv(config.envText)
    splitTerminalArgs(config.args)
    require(config.wslDistro.isBlank() ||
        config.wslDistro.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) {
        "WSL 发行版名不合法: ${config.wslDistro}"
    }
}
