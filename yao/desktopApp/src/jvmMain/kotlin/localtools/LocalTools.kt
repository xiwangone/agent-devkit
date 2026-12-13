package localtools

import FileSystemWorkspaceIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * 本地终端与文件工具（桌面原生）：命令在工作区目录以本地 shell 执行，
 * 文件操作走工作区路径 jail。防线口径：路径校验 + 写/危险操作审批，
 * 受限模式为可选开关（默认关），开启后拦截网络命令与工作区外写入。
 */

enum class CommandClass { READ_ONLY, NEEDS_APPROVAL }

/** 只读命令白名单（首词命中且无 shell 复合语法才免审）。 */
private val READ_ONLY_COMMANDS = setOf(
    "ls", "dir", "pwd", "cd", "echo", "cat", "type", "head", "tail", "wc",
    "grep", "rg", "findstr", "where", "which", "whoami", "hostname", "date",
    "git", "java", "kotlin", "gradle", "node", "python", "python3", "pwsh",
    "powershell", "cmd", "env", "printenv", "set", "ver", "uname", "df", "du",
    "ps", "tasklist", "get-childitem", "get-content", "get-location",
    "select-string", "measure-object", "test-path", "get-command",
)

/** 只读白名单里仍可能写文件的子命令/参数，命中即升级审批。 */
private val WRITE_HINTS = listOf(
    "git commit", "git push", "git checkout", "git reset", "git clean",
    "git stash", "git merge", "git rebase", "git pull", "git clone",
    "git add", "git rm", "git mv", "git branch -d", "git tag ",
    "--output", "-o ", "out-file", "set-content", "add-content",
    "new-item", "remove-item", "move-item", "copy-item", "rename-item",
    "install", "uninstall", "publish", "deploy",
)

/** 受限模式拦截的网络命令首词。 */
private val NETWORK_COMMANDS = setOf(
    "curl", "wget", "ssh", "scp", "sftp", "ftp", "telnet", "nc", "ncat",
    "ping", "nslookup", "dig", "host", "tracert", "traceroute", "netstat",
    "invoke-webrequest", "invoke-restmethod", "iwr", "irm", "aria2c",
    "git clone", "git pull", "git push", "git fetch",
)

/**
 * 命令分级：只读免审，其余审批。
 * 免审条件（全部满足）：单条简单命令（无 ; | & > < ` $( 换行等复合语法）、
 * 首词在只读白名单、无写文件提示。拿不准一律审批，不猜。
 */
fun classifyCommand(command: String): CommandClass {
    val cmd = command.trim()
    if (cmd.isEmpty()) return CommandClass.NEEDS_APPROVAL
    if (cmd.any { it in ";|&><`\n\r" } || cmd.contains("\$(") || cmd.contains("&&") || cmd.contains("||")) {
        return CommandClass.NEEDS_APPROVAL
    }
    val lower = cmd.lowercase()
    if (WRITE_HINTS.any { lower.contains(it) }) return CommandClass.NEEDS_APPROVAL
    val first = lower.split(Regex("\\s+")).firstOrNull()?.trim('"', '\'') ?: return CommandClass.NEEDS_APPROVAL
    val base = first.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".exe")
    return if (base in READ_ONLY_COMMANDS) CommandClass.READ_ONLY else CommandClass.NEEDS_APPROVAL
}

/**
 * 受限模式检查：返回拦截原因，null = 放行。
 * 拦三类：网络命令、引用工作区外绝对路径、.. 逃逸段与重定向到根外。
 */
fun restrictedViolation(command: String, workspaceRoot: Path): String? {
    val lower = command.trim().lowercase()
    val first = lower.split(Regex("\\s+")).firstOrNull()?.trim('"', '\'') ?: return "空命令"
    val base = first.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".exe")
    if (base in NETWORK_COMMANDS || NETWORK_COMMANDS.any { lower == it || lower.startsWith("$it ") }) {
        return "受限模式拦截网络命令: $base"
    }
    val rootText = workspaceRoot.toAbsolutePath().normalize().toString().replace('\\', '/').lowercase()
    // 绝对路径引用（POSIX / UNC / 盘符）必须落在工作区内
    val absPattern = Regex("""(?<![\w.:/-])(/[^\s'"]+|[a-zA-Z]:[\\/][^\s'"]+|\\\\[^\s'"]+)""")
    for (match in absPattern.findAll(command)) {
        val candidate = match.value.replace('\\', '/').lowercase().trimEnd('/', '.', ',', ';')
        if (candidate == "/dev/null" || candidate == "nul") continue
        if (!candidate.startsWith(rootText)) {
            return "受限模式拦截工作区外路径: ${match.value}"
        }
    }
    if (Regex("""(?<![\w.])\.\.(?![\w.])""").containsMatchIn(command)) {
        return "受限模式拦截 .. 路径段"
    }
    if (lower.contains("cd /") || lower.contains("cd \\") || Regex("""cd\s+[a-z]:""").containsMatchIn(lower)) {
        return "受限模式拦截切换到工作区外目录"
    }
    return null
}

/**
 * 本地 shell 探测：Windows 优先 pwsh，其次 powershell、cmd；
 * Linux 尊重 $SHELL（bash/zsh/fish/sh），否则 bash > zsh > fish > sh；
 * macOS 尊重 $SHELL，否则 zsh（系统默认）> bash > fish > sh。
 */
fun detectShell(osName: String, pathLookup: (String) -> Boolean): List<String> =
    detectShellWithEnv(osName, System.getenv("SHELL"), pathLookup)

fun detectShellWithEnv(
    osName: String,
    shellEnv: String?,
    pathLookup: (String) -> Boolean,
): List<String> {
    val os = osName.lowercase()
    if (os.contains("windows")) {
        return when {
            pathLookup("pwsh") -> listOf("pwsh", "-NoProfile", "-NonInteractive", "-Command")
            pathLookup("powershell") -> listOf("powershell", "-NoProfile", "-NonInteractive", "-Command")
            else -> listOf("cmd", "/c")
        }
    }
    fun argv(name: String): List<String> = when (name) {
        "fish" -> listOf("fish", "-c")
        "sh" -> listOf("sh", "-c")
        else -> listOf(name, "-lc")
    }
    val preferred = shellEnv?.substringAfterLast('/')?.trim()?.lowercase()
    if (preferred in setOf("bash", "zsh", "fish", "sh") && pathLookup(preferred!!)) {
        return argv(preferred)
    }
    val order = if (os.contains("mac") || os.contains("darwin")) {
        listOf("zsh", "bash", "fish", "sh")
    } else {
        listOf("bash", "zsh", "fish", "sh")
    }
    for (name in order) {
        if (pathLookup(name)) return argv(name)
    }
    return listOf("sh", "-c")
}

private fun onPath(name: String): Boolean {
    val pathEnv = System.getenv("PATH") ?: return false
    val exts = if (System.getProperty("os.name").orEmpty().lowercase().contains("windows")) {
        listOf(".exe", ".cmd", ".bat", "")
    } else {
        listOf("")
    }
    return pathEnv.split(File.pathSeparator).any { dir ->
        exts.any { ext -> isExecutableOrAlias(File(dir, name + ext), name) }
    }
}

/**
 * 可执行判定：普通文件看 canExecute；pwsh 的 App Execution Alias
 * （WindowsApps 下 0 字节占位）canExecute 为 false 但实际可启动，
 * 存在即认，避免误回退到 PowerShell 5.1。
 */
fun isExecutableOrAlias(file: File, name: String): Boolean =
    file.canExecute() ||
        (name == "pwsh" && file.isFile &&
            file.parentFile?.name.equals("WindowsApps", ignoreCase = true))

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

private fun stringProp(description: String): JsonObject = buildJsonObject {
    put("type", "string")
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

const val MAX_TERMINAL_OUTPUT_CHARS = 32_000
const val MAX_SEARCH_RESULTS = 200

/**
 * 终端工具。env 注入只接受凭证库引用（值形如 `$$凭证名`），
 * 经 [envResolver] 解析后进子进程环境，不回显、不进历史明文。
 */
fun createTerminalTool(
    io: FileSystemWorkspaceIO,
    restrictedMode: () -> Boolean,
    envResolver: (name: String) -> String?,
    fileResolver: (name: String, suffix: String) -> vault.InjectedCredentialFile? = { _, _ -> null },
    terminalConfig: () -> TerminalConfig = { TerminalConfig() },
): Tool = Tool(
    name = "terminal_exec",
    description = "在工作区目录以本地 shell 执行命令（Windows 自动探测 pwsh/powershell/cmd）。" +
        "只读命令免审，其余需用户审批。env 的值只能填凭证库引用 \$\$凭证名。" +
        "fileEnv 把凭证写成临时文件（权限仅当前用户、命令结束即删），环境变量值为文件路径；" +
        "命令里也可用 {{file:凭证名}} 占位符引用该路径。文件内容永不回显。",
    parameters = {
        schema(
            mapOf(
                "command" to stringProp("要执行的命令"),
                "timeoutSeconds" to buildJsonObject {
                    put("type", "integer"); put("description", "超时秒数，默认 60，上限 600")
                },
                "env" to buildJsonObject {
                    put("type", "object")
                    put("description", "环境变量注入，值只能是 \$\$凭证名 引用")
                },
                "fileEnv" to buildJsonObject {
                    put("type", "object")
                    put(
                        "description",
                        "文件注入：键=环境变量名，值=\$\$凭证名 或 {ref:\$\$凭证名,suffix:.pem}；" +
                            "变量值为临时文件路径，命令结束即删",
                    )
                },
            ),
            listOf("command"),
        )
    },
    needsApproval = { input ->
        val obj = input.obj()
        val command = obj.str("command").orEmpty()
        // 带凭证注入（env/fileEnv）一律审批（会话级），只读白名单不覆盖。
        val hasInject = (obj["env"] as? JsonObject)?.isNotEmpty() == true ||
            (obj["fileEnv"] as? JsonObject)?.isNotEmpty() == true
        hasInject || classifyCommand(command) != CommandClass.READ_ONLY
    },
    execute = { input ->
        guarded {
            val obj = input.obj()
            val command = obj.str("command")?.takeIf { it.isNotBlank() }
                ?: return@guarded errorResult("command 不能为空")
            if (restrictedMode()) {
                restrictedViolation(command, io.rootPath)?.let {
                    return@guarded errorResult(it)
                }
            }
            val timeout = (obj.int("timeoutSeconds") ?: 60).coerceIn(1, 600)
            val env = mutableMapOf<String, String>()
            (obj["env"] as? JsonObject)?.forEach { (name, value) ->
                val ref = (value as? JsonPrimitive)?.contentOrNull
                    ?: return@guarded errorResult("env.$name 必须是字符串引用")
                if (!ref.startsWith("\$\$")) {
                    return@guarded errorResult("env.$name 只接受凭证库引用 \$\$凭证名，不接受明文")
                }
                val resolved = envResolver(ref.removePrefix("\$\$"))
                    ?: return@guarded errorResult("凭证未授权或不存在: ${ref.removePrefix("\$\$")}")
                env[name] = resolved
            }
            // 文件注入：临时文件句柄在命令结束/超时/异常后统一关闭删除。
            val injected = mutableListOf<vault.InjectedCredentialFile>()
            try {
                var effectiveCommand = command
                (obj["fileEnv"] as? JsonObject)?.forEach { (name, value) ->
                    val (ref, suffix) = when (value) {
                        is JsonPrimitive -> (value.contentOrNull ?: "") to ""
                        is JsonObject -> (value.str("ref") ?: "") to (value.str("suffix") ?: "")
                        else -> return@guarded errorResult("fileEnv.$name 必须是 \$\$凭证名 或 {ref,suffix}")
                    }
                    if (!ref.startsWith("\$\$")) {
                        return@guarded errorResult("fileEnv.$name 只接受凭证库引用 \$\$凭证名，不接受明文")
                    }
                    val credName = ref.removePrefix("\$\$")
                    val handle = fileResolver(credName, suffix)
                        ?: return@guarded errorResult("凭证未授权或不存在: $credName")
                    injected += handle
                    env[name] = handle.path.toString()
                    effectiveCommand = effectiveCommand.replace(
                        "{{file:$credName}}", handle.path.toString(),
                    )
                }
                val resolved = resolveTerminal(
                    terminalConfig(), io.rootPath,
                    System.getProperty("os.name").orEmpty(), ::onPath, envResolver,
                )
                val mergedEnv = resolved.env + env
                val result = withContext(Dispatchers.IO) {
                    runShell(resolved.argv, effectiveCommand, resolved.cwd.toFile(), mergedEnv, timeout)
                }
                textResult(buildJsonObject {
                    put("exitCode", result.exitCode)
                    put("timedOut", result.timedOut)
                    resolved.warning?.let { put("terminalWarning", it) }
                    // 注入值被命令回显时遮罩；临时文件内容同样不回显
                    // （文件内容终端层不可见，靠命令自身不打印 + 此处 env 值遮罩）。
                    put("output", vault.CredentialFileInjector.maskValues(result.output, mergedEnv.values))
                    if (result.truncated) put("truncated", true)
                })
            } finally {
                injected.forEach { file ->
                    runCatching { file.close() }
                        .onFailure { error ->
                            yao.UserWarnings.post(
                                "⚠️ 凭证临时文件关闭失败，请手动清理: ${error.message}",
                            )
                        }
                }
            }
        }
    },
)

data class ShellResult(val exitCode: Int, val output: String, val timedOut: Boolean, val truncated: Boolean)

fun runShell(
    shell: List<String>,
    command: String,
    cwd: File,
    env: Map<String, String>,
    timeoutSeconds: Int,
): ShellResult {
    val builder = ProcessBuilder(shell + command)
        .directory(cwd)
        .redirectErrorStream(true)
    builder.environment().putAll(env)
    val process = builder.start()
    // 输出边读边截断，避免命令狂刷输出把内存吃满
    val buffer = StringBuilder()
    var truncated = false
    val reader = Thread {
        process.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            synchronized(buffer) {
                if (buffer.length < MAX_TERMINAL_OUTPUT_CHARS) {
                    buffer.append(line).append('\n')
                } else {
                    truncated = true
                }
            }
        }
    }.apply { isDaemon = true; start() }
    val finished = process.waitFor(timeoutSeconds.toLong(), TimeUnit.SECONDS)
    if (!finished) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }
    reader.join(2_000)
    val output = synchronized(buffer) { buffer.toString() }
    return ShellResult(
        exitCode = if (finished) process.exitValue() else -1,
        output = output.take(MAX_TERMINAL_OUTPUT_CHARS),
        timedOut = !finished,
        truncated = truncated || output.length > MAX_TERMINAL_OUTPUT_CHARS,
    )
}

/** 文件工具集：read/list/search 免审，write/edit 审批；全部走工作区 jail。 */
fun createFileTools(io: FileSystemWorkspaceIO): List<Tool> = listOf(
    Tool(
        name = "file_read",
        description = "读取工作区内文本文件，可按行偏移/行数截取。",
        parameters = {
            schema(
                mapOf(
                    "path" to stringProp("相对工作区的路径"),
                    "offset" to buildJsonObject { put("type", "integer"); put("description", "起始行（0 起）") },
                    "limit" to buildJsonObject { put("type", "integer"); put("description", "最多行数，默认 500") },
                ),
                listOf("path"),
            )
        },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val path = obj.str("path") ?: return@guarded errorResult("path 不能为空")
                val target = io.resolveToolPath(path)
                if (!Files.isRegularFile(target)) return@guarded errorResult("文件不存在: $path")
                val size = Files.size(target)
                if (size > FileSystemWorkspaceIO.MAX_READ_BYTES) {
                    return@guarded errorResult("文件过大: $path ($size bytes)")
                }
                val lines = Files.readAllLines(target, Charsets.UTF_8)
                val offset = (obj.int("offset") ?: 0).coerceAtLeast(0)
                val limit = (obj.int("limit") ?: 500).coerceIn(1, 2000)
                val slice = lines.drop(offset).take(limit)
                textResult(buildJsonObject {
                    put("path", path)
                    put("totalLines", lines.size)
                    put("offset", offset)
                    put("content", slice.joinToString("\n"))
                })
            }
        },
    ),
    Tool(
        name = "file_write",
        description = "写入工作区内文本文件（覆盖），父目录自动创建。需审批。",
        parameters = {
            schema(
                mapOf(
                    "path" to stringProp("相对工作区的路径"),
                    "content" to stringProp("文件内容"),
                ),
                listOf("path", "content"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val path = obj.str("path") ?: return@guarded errorResult("path 不能为空")
                val content = obj.str("content") ?: return@guarded errorResult("content 不能为空")
                io.writeText(path, content, overwrite = true)
                textResult(buildJsonObject {
                    put("path", path)
                    put("bytes", content.toByteArray(Charsets.UTF_8).size)
                })
            }
        },
    ),
    Tool(
        name = "file_edit",
        description = "把文件里唯一出现的 oldText 替换为 newText。需审批。",
        parameters = {
            schema(
                mapOf(
                    "path" to stringProp("相对工作区的路径"),
                    "oldText" to stringProp("要替换的原文（须唯一出现）"),
                    "newText" to stringProp("替换后的文本"),
                ),
                listOf("path", "oldText", "newText"),
            )
        },
        needsApproval = { true },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val path = obj.str("path") ?: return@guarded errorResult("path 不能为空")
                val oldText = obj.str("oldText")?.takeIf { it.isNotEmpty() }
                    ?: return@guarded errorResult("oldText 不能为空")
                val newText = obj.str("newText") ?: return@guarded errorResult("newText 不能为空")
                val current = io.readText(path)
                val occurrences = current.split(oldText).size - 1
                if (occurrences == 0) return@guarded errorResult("oldText 未在文件中找到")
                if (occurrences > 1) return@guarded errorResult("oldText 出现 $occurrences 次，不唯一，拒绝替换")
                io.writeText(path, current.replace(oldText, newText), overwrite = true)
                textResult(buildJsonObject { put("path", path); put("replaced", 1) })
            }
        },
    ),
    Tool(
        name = "file_list",
        description = "列工作区内目录（默认根目录）。",
        parameters = {
            schema(mapOf("path" to stringProp("相对工作区的目录，空 = 根目录")), emptyList())
        },
        execute = { input ->
            guarded {
                val path = input.obj().str("path").orEmpty()
                val dir = io.resolveToolPath(path, allowRoot = true)
                if (!dir.isDirectory()) return@guarded errorResult("目录不存在: $path")
                val entries = Files.list(dir).use { stream ->
                    stream.map { child ->
                        buildJsonObject {
                            put("name", child.name)
                            put("isDirectory", child.isDirectory())
                            put("sizeBytes", runCatching { Files.size(child) }.getOrDefault(0L))
                        }
                    }.toList()
                }.sortedBy { it["name"]?.jsonPrimitive?.contentOrNull.orEmpty() }
                textResult(buildJsonObject {
                    put("path", path)
                    put("entries", JsonArray(entries))
                })
            }
        },
    ),
    Tool(
        name = "file_search",
        description = "在工作区内按文本搜索（ripgrep 可用则用，否则内置扫描），返回命中文件:行。",
        parameters = {
            schema(
                mapOf(
                    "query" to stringProp("要搜索的文本"),
                    "path" to stringProp("限定子目录，空 = 全工作区"),
                ),
                listOf("query"),
            )
        },
        execute = { input ->
            guarded {
                val obj = input.obj()
                val query = obj.str("query")?.takeIf { it.isNotBlank() }
                    ?: return@guarded errorResult("query 不能为空")
                val base = io.resolveToolPath(obj.str("path").orEmpty(), allowRoot = true)
                val hits = withContext(Dispatchers.IO) { searchInWorkspace(io.rootPath, base, query) }
                textResult(buildJsonObject {
                    put("query", query)
                    put("hits", buildJsonArray { hits.forEach { add(JsonPrimitive(it)) } })
                    if (hits.size >= MAX_SEARCH_RESULTS) put("truncated", true)
                })
            }
        },
    ),
)

private fun searchInWorkspace(root: Path, base: Path, query: String): List<String> {
    if (onPath("rg")) {
        val result = runCatching {
            runShell(
                listOf("rg", "--no-heading", "--line-number", "--max-count", "5", "--fixed-strings", "--"),
                query,
                base.toFile(),
                emptyMap(),
                30,
            )
        }.getOrNull()
        // rg 的 argv 形态与 shell 不同，这里只在成功且有输出时采用
        if (result != null && result.output.isNotBlank()) {
            return result.output.lineSequence()
                .filter { it.isNotBlank() }
                .take(MAX_SEARCH_RESULTS)
                .toList()
        }
    }
    val hits = mutableListOf<String>()
    Files.walk(base).use { stream ->
        stream.filter { Files.isRegularFile(it) && !Files.isSymbolicLink(it) }
            .filter { path -> root.relativize(path).none { it.name == ".yao" || it.name == ".git" } }
            .forEach { path ->
                if (hits.size >= MAX_SEARCH_RESULTS) return@forEach
                if (runCatching { Files.size(path) }.getOrDefault(Long.MAX_VALUE) > 2L * 1024 * 1024) {
                    return@forEach
                }
                val lines = runCatching { Files.readAllLines(path, Charsets.UTF_8) }.getOrNull()
                    ?: return@forEach
                lines.forEachIndexed { index, line ->
                    if (hits.size < MAX_SEARCH_RESULTS && line.contains(query)) {
                        hits += "${root.relativize(path)}:${index + 1}: ${line.trim().take(200)}"
                    }
                }
            }
    }
    return hits
}
